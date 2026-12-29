package zio.openfeature.extras

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  ProviderEvent => JavaProviderEvent,
  EventProvider,
  FeatureProvider,
  Metadata,
  ProviderEvaluation,
  ProviderEventDetails,
  ProviderState,
  TrackingEventDetails,
  Value
}
import dev.openfeature.sdk.exceptions.FatalError
import zio._
import zio.cache.{Cache, CacheStats, Lookup}
import zio.openfeature.FeatureFlagError
import zio.openfeature.internal.{OrderedEmitter, ProviderCalls, ProviderWrapper, StatusAfterInit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters._

/** Configuration for the caching provider.
  *
  * `CachingProvider.make`, `CachingProvider.scoped` and `CachingProvider.apply` reject a config that breaks the bounds
  * given for each field below.
  *
  * @param maxEntries
  *   Maximum number of cached entries before LRU eviction. Must be `>= 1`.
  * @param ttl
  *   Time-to-live for cached entries. Must be `> 0`; `Duration.Infinity` means entries never expire.
  * @param contextKeys
  *   If set, only these context attributes and the targeting key make up the cache key. Use this when contexts contain
  *   per-request fields, such as a request id, that would defeat caching. For example,
  *   `withContextKeys(Set("plan", "region"))` caches per user, plan and region. If unset (default), the whole context
  *   is used. `openfeature.variableKey` is always part of the key: it chooses which Optimizely variable a read returns.
  * @param keyByTargetingKey
  *   Whether the targeting key is part of the cache key, with or without `contextKeys`. Default true; see
  *   [[withoutTargetingKey]]. When false, `contextKeys` must not list `"targetingKey"`.
  */
final class CachingConfig private (
  val maxEntries: Int,
  val ttl: Duration,
  val contextKeys: Option[Set[String]],
  val keyByTargetingKey: Boolean
) {
  private def copy(
    maxEntries: Int = maxEntries,
    ttl: Duration = ttl,
    contextKeys: Option[Set[String]] = contextKeys,
    keyByTargetingKey: Boolean = keyByTargetingKey
  ): CachingConfig = new CachingConfig(maxEntries, ttl, contextKeys, keyByTargetingKey)

  def withMaxEntries(n: Int): CachingConfig = copy(maxEntries = n)
  def withTtl(d: Duration): CachingConfig   = copy(ttl = d)

  /** Only these context attributes and the targeting key make up the cache key; see the `contextKeys` note above. */
  def withContextKeys(keys: Set[String]): CachingConfig = copy(contextKeys = Some(keys))

  /** Leave the targeting key out of the cache key, so all users share an entry. Only for flags that don't vary by user,
    * or for traffic whose targeting key is random per request. A flag that does vary by user then returns the first
    * user's answer to everyone until the entry expires. Building a provider fails if `contextKeys` lists
    * `"targetingKey"` too.
    */
  def withoutTargetingKey: CachingConfig = copy(keyByTargetingKey = false)

  override def toString: String =
    s"CachingConfig(maxEntries=$maxEntries, ttl=$ttl, contextKeys=$contextKeys, keyByTargetingKey=$keyByTargetingKey)"
}

object CachingConfig {

  /** [[CachingProvider.DefaultMaxEntries]] entries, a [[CachingProvider.DefaultTtl]] ttl, and the full context hashed.
    */
  val default: CachingConfig =
    new CachingConfig(CachingProvider.DefaultMaxEntries, CachingProvider.DefaultTtl, None, keyByTargetingKey = true)
}

/** A cache key combining the flag key, evaluation type, and a fingerprint of the evaluation context. Uses a string
  * fingerprint instead of a hash to avoid collisions that could serve wrong flag values to different users.
  *
  * The key also carries the evaluation thunk for cache misses. zio-cache's `Lookup` is fixed at construction, so the
  * only race-free way to hand it the delegate call for *this* evaluation is through the key itself. The thunk is
  * deliberately excluded from `equals`/`hashCode` — logical identity is (flagKey, flagType, contextFingerprint), and
  * concurrent callers with the same logical key deduplicate onto whichever thunk triggers the lookup.
  */
final private[extras] class CacheKey(
  val flagKey: String,
  val flagType: String,
  val contextFingerprint: String,
  // Invalidation epoch: zio-cache writes a finished lookup back unconditionally, so a lookup in flight across
  // an invalidation would repopulate the cleared map. Keying by epoch strands that write under a key no later read uses.
  val generation: Long,
  val evaluate: () => ProviderEvaluation[Any]
) {
  override def equals(other: Any): Boolean = other match {
    case that: CacheKey =>
      flagKey == that.flagKey && flagType == that.flagType && contextFingerprint == that.contextFingerprint &&
      generation == that.generation
    case _ => false
  }
  override def hashCode: Int    = (flagKey, flagType, contextFingerprint, generation).hashCode()
  override def toString: String = s"CacheKey($flagKey, $flagType, $contextFingerprint, gen=$generation)"
}

/** A decorator provider that wraps any existing provider and adds evaluation caching backed by `zio-cache`.
  *
  * Benefits from `zio-cache`:
  *   - Concurrent lookup deduplication — if N fibers evaluate the same flag simultaneously, the underlying provider is
  *     called exactly once
  *   - TTL-based expiration
  *   - LRU eviction when max capacity is reached
  *
  * Cached evaluations return `CACHED` as the resolution reason.
  *
  * A miss evaluates the delegate on the calling thread, so the members of a wrapped `MultiProvider` chain see the
  * caller's client metadata in their provider hooks. A hit runs no chain member, and so none of their hooks.
  *
  * Events emitted by the wrapped provider are forwarded through this wrapper (so `FeatureFlags.events` subscribers
  * still see them), and a `PROVIDER_CONFIGURATION_CHANGED` emission automatically invalidates the cache. The wrapper
  * takes ownership of the delegate's event channel on `initialize`; do not register the same delegate instance directly
  * with an `OpenFeatureAPI` while it is wrapped. This requires an `EventProvider` delegate — see below.
  *
  * '''Plain providers''': the delegate is a `FeatureProvider`, so a provider that does not extend `EventProvider` can
  * be wrapped too. Only the event integration needs the richer type; everything else — all six resolvers, both
  * `initialize` overloads, `isDomainScoped`, `getProviderHooks`, `track`, `shutdown`, `getMetadata` and `getState` — is
  * `FeatureProvider` surface and is forwarded unchanged. The delegate is held as given, with no adapter interposed.
  *
  * '''Know what you lose''': a plain delegate cannot emit `PROVIDER_CONFIGURATION_CHANGED`, so the automatic
  * invalidation above never fires for one. TTL expiry (and `shutdown`) become the only ways an entry is dropped — a
  * flag changed at the provider can therefore keep being served from cache for up to `ttl`. Size `ttl` for how stale
  * you can afford to be, rather than relying on the provider to tell you.
  *
  * Failures are never served from cache: a delegate exception (and any evaluation that resolves with an error code)
  * invalidates its entry, so the next evaluation retries the delegate instead of replaying a transient error for the
  * remainder of the TTL. `DEFAULT`-reason results are likewise not retained — a `DEFAULT` resolution echoes the
  * caller's own default value, which the cache key does not capture, so caching it would serve one call site's default
  * to another. A caller that joined another caller's in-flight evaluation is not handed its failure either (one a
  * timeout's thread interrupt caused, say): unless its own thread is interrupted, it evaluates the delegate once more
  * itself, on the calling thread and past the cache, so the result is not kept. A failure of that second evaluation is
  * its answer.
  *
  * Caveat: because concurrent lookups deduplicate by cache key (which excludes the default value), N simultaneous
  * callers evaluating the same absent flag with DIFFERENT defaults all await the single in-flight evaluation and so
  * share whichever default won the race. The non-retention above eliminates the sequential leak (across the TTL); the
  * concurrent-window sharing is inherent to dedup and cannot be prevented without keying on the default.
  */
final class CachingProvider private (
  val underlying: FeatureProvider,
  val config: CachingConfig,
  private val cache: Cache[CacheKey, Throwable, ProviderEvaluation[Any]],
  private val runtime: Runtime[Any]
) extends EventProvider
    with StatusAfterInit
    with ProviderWrapper {

  override private[openfeature] def wrapped: List[FeatureProvider] = List(underlying)

  // No name while the wrapped provider has none, as a MultiProvider before it has initialized, or a wrapper around one:
  // null, which the library reads as a name still to come, rather than a throw or a name built around "null".
  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata {
    override def getName: String =
      Option(underlying.getMetadata).flatMap(m => Option(m.getName)).map(n => s"CachingProvider($n)").orNull
  }

  @scala.annotation.nowarn("msg=deprecated")
  override def getState: ProviderState = underlying.getState

  override private[openfeature] def statusAfterInit: Option[StatusAfterInit.Status] = StatusAfterInit.of(underlying)

  override private[openfeature] def statesStatus: Boolean = StatusAfterInit.isStatedBy(underlying)

  // Forward the delegate's provider hooks and tracking so wrapping a provider in caching doesn't silently drop its
  // telemetry/validation hooks or discard `track` events (spec: a decorator must not swallow these).
  override def getProviderHooks = underlying.getProviderHooks

  override def track(eventName: String, context: OFEvaluationContext, details: TrackingEventDetails): Unit =
    underlying.track(eventName, context, details)

  private val generation = new java.util.concurrent.atomic.AtomicLong(0L)

  // Forwards go through one lane, so the SDK applies them in the order the delegate handed them over.
  private val lane = new OrderedEmitter(this)

  private[extras] def laneRunning: Boolean = lane.isRunning

  private val channel = new DelegateEventChannel(underlying, onDelegateEvent)

  // Forward delegate emissions upward (the delegate is never registered with an API, so without this its
  // events go nowhere) and invalidate the cache on configuration changes so stale values aren't served
  // for the remainder of the TTL.
  private def onDelegateEvent(event: JavaProviderEvent, details: ProviderEventDetails): Unit = {
    if (event == JavaProviderEvent.PROVIDER_CONFIGURATION_CHANGED) invalidateAllNow()
    lane.enqueue(event, details)
  }

  // Single-use: the lane and the SDK emitter `super.shutdown()` stops are not replaced, so a wrapper shut down once
  // refuses a new initialize() rather than serve without its delegate's events. Checked and attached under one lock,
  // so a shutdown cannot fall between them and leave the delegate's channel held for a closed lane.
  private def attachDelegate(): Unit = lifecycleLock.synchronized {
    if (shutdownRan.get()) throw new FatalError("CachingProvider was shut down; create a new instance")
    channel.attach()
  }

  override def initialize(context: OFEvaluationContext): Unit = {
    attachDelegate()
    underlying.initialize(context)
  }

  override def initialize(context: OFEvaluationContext, domain: String): Unit = {
    attachDelegate()
    underlying.initialize(context, domain)
  }

  override def isDomainScoped(): Boolean = underlying.isDomainScoped()

  private val shutdownRan   = new AtomicBoolean(false)
  private val lifecycleLock = new Object

  // `super.shutdown()` (EventProvider's) last: it is what stops this wrapper's own event emitter. It waits up to
  // a few seconds for in-flight emissions to drain. Idempotent: a wrapper that is both scoped and registered
  // with `FeatureFlags` is shut down by the SDK and by the scope finalizer, and the delegate must see only the first.
  override def shutdown(): Unit =
    if (lifecycleLock.synchronized(shutdownRan.compareAndSet(false, true) && { channel.detach(); true })) {
      lane.close()
      invalidateAllNow()
      try underlying.shutdown()
      finally super.shutdown()
    }

  // Length-prefix each field so user-supplied strings cannot synthesize separator collisions
  // (e.g., a value containing "|" or "," produces a different fingerprint than the corresponding split).
  private def lp(s: String): String = s"${s.length}:$s"

  private def contextFingerprint(ctx: OFEvaluationContext): String =
    if (ctx == null) "null"
    else {
      // "n" is not a length-prefixed string, so a missing key differs from an empty one, which the SDK treats as a key.
      val tk = Option(ctx.getTargetingKey).filter(_ => config.keyByTargetingKey).fold("n")(lp)
      val entries: List[(String, AnyRef)] = (config.contextKeys, Option(ctx.asUnmodifiableMap())) match {
        case (Some(keys), Some(m)) =>
          m.asScala.toList
            .filter { case (k, _) => keys.contains(k) || CachingProvider.AlwaysKeyed.contains(k) }
            .sortBy(_._1)
        case (None, Some(m)) => m.asScala.toList.sortBy(_._1)
        case (_, None)       => Nil
      }
      // The SDK also exposes the targeting key as an attribute, so leaving it out takes both forms.
      val keyed =
        if (config.keyByTargetingKey) entries else entries.filterNot(_._1 == CachingProvider.TargetingKeyAttribute)
      val attrs = keyed.map { case (k, v) => s"${lp(k)}=${lp(valueFingerprint(v))}" }.mkString(",")
      s"$tk|$attrs"
    }

  // Type-tagged and recursive: a provider may target on an attribute's type (`"30"` is not `30`) or on a list's or a
  // structure's shape, so two values that merely print alike must not share a key. Every nested part is length-prefixed
  // for the same reason as the fields above.
  private def valueFingerprint(v: AnyRef): String = v match {
    case null         => "n"
    case value: Value =>
      if (value.isNull) "n"
      else if (value.isList) "L" + value.asList.asScala.map(e => lp(valueFingerprint(e))).mkString
      else if (value.isStructure)
        "S" + value.asStructure.asUnmodifiableMap.asScala.toList
          .sortBy(_._1)
          .map { case (k, e) =>
            lp(k) + lp(valueFingerprint(e))
          }
          .mkString
      else valueFingerprint(value.asObject)
    case b: java.lang.Boolean => s"b$b"
    case s: String            => s"s$s"
    case i: java.lang.Integer => s"i$i"
    case l: java.lang.Long    => s"l$l"
    case d: java.lang.Double  => s"d$d"
    case t: java.time.Instant => s"t$t"
    case other                => s"o${other.getClass.getName}:$other"
  }

  // The OpenFeature `DEFAULT` reason string, compared against `ProviderEvaluation.getReason` (a raw String).
  private val DefaultReason: String = dev.openfeature.sdk.Reason.DEFAULT.toString

  private def withCachedReason[A](eval: ProviderEvaluation[A]): ProviderEvaluation[A] = {
    // Builder calls are split across statements (not chained) because the SDK's SuperBuilder-style
    // self-type confuses Scala 2.13's existential resolution past the second fluent call.
    val builder = ProviderEvaluation.builder[A]()
    builder.value(eval.getValue)
    builder.variant(eval.getVariant)
    builder.reason("CACHED")
    builder.errorCode(eval.getErrorCode)
    builder.errorMessage(eval.getErrorMessage)
    builder.flagMetadata(eval.getFlagMetadata)
    builder.build().asInstanceOf[ProviderEvaluation[A]]
  }

  private def cached[A](
    key: String,
    flagType: String,
    context: OFEvaluationContext,
    evaluate: => ProviderEvaluation[A]
  ): ProviderEvaluation[A] = {
    // `ran` is flipped inside the lookup thunk, which zio-cache invokes ONLY on a miss (a hit returns the stored value
    // without calling it). Reading it after `get` tells us hit-vs-miss atomically — no separate `cache.contains` that
    // could disagree with `get` if the entry expires between the two, and one cache operation per evaluation instead of
    // two.
    val ran = new AtomicBoolean(false)
    val ck  = new CacheKey(
      key,
      flagType,
      contextFingerprint(context),
      generation.get(),
      () => { ran.set(true); evaluate.asInstanceOf[ProviderEvaluation[Any]] }
    )
    val lookup =
      cache
        .get(ck)
        // zio-cache stores the completed lookup Exit, failures included. Without this invalidation a
        // single transient delegate exception would be replayed for the rest of the TTL.
        .onError(_ => cache.invalidate(ck))
        // Don't retain error results (errorCode set) OR DEFAULT-reason results: a DEFAULT resolution means the flag
        // was absent and the delegate echoed THIS caller's default value, which the cache key does not include —
        // keeping it would serve one call site's default to another (under a CACHED label) for the whole TTL. Both
        // are still returned to this caller, but re-evaluated next time.
        .tap(r => ZIO.when(r.getErrorCode != null || r.getReason == DefaultReason)(cache.invalidate(ck)))
    def run[B](effect: Task[B]): Exit[Throwable, B] =
      Unsafe.unsafe(implicit u => runtime.unsafe.run(effect))
    // zio-cache hands every caller that joined an in-flight lookup that lookup's outcome, failures included — among
    // them an `InterruptedException` from a thread a timeout interrupted (a circuit breaker's), which was never this
    // caller's. A failure this caller did not produce (`ran` still false) is retried once with its own evaluation,
    // unless this thread is itself interrupted; a failure of its own lookup, or of the retry, is its answer. The retry
    // calls the delegate directly, on this thread: a joiner resumes on a ZIO executor once the lookup it waited on
    // completes, and through the cache it could be answered by another caller's lookup, whose failure is no more its
    // own. Its result is not kept, so the next caller misses.
    val outcome = run(lookup) match {
      case Exit.Failure(_) if !ran.get() && !Thread.currentThread().isInterrupted =>
        val _ = run(cache.invalidate(ck))
        Exit.attempt(ck.evaluate())
      case first => first
    }
    outcome match {
      case Exit.Success(value) =>
        val r = value.asInstanceOf[ProviderEvaluation[A]]
        if (ran.get()) r else withCachedReason(r)
      // Rethrow the original error as an `OpenFeatureError` (an `Exception`) rather than letting
      // `getOrThrowFiberFailure` raise a `zio.FiberFailure` (a `Throwable`) that would escape the SDK's
      // `catch (Exception)` and be thrown into application code (spec: evaluation must never throw).
      case Exit.Failure(cause) => throw FiberFailures.toOpenFeatureError(cause)
    }
  }

  override def getBooleanEvaluation(
    key: String,
    defaultValue: java.lang.Boolean,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] =
    cached(key, "boolean", context, underlying.getBooleanEvaluation(key, defaultValue, context))

  override def getStringEvaluation(
    key: String,
    defaultValue: String,
    context: OFEvaluationContext
  ): ProviderEvaluation[String] =
    cached(key, "string", context, underlying.getStringEvaluation(key, defaultValue, context))

  override def getIntegerEvaluation(
    key: String,
    defaultValue: java.lang.Integer,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Integer] =
    cached(key, "integer", context, underlying.getIntegerEvaluation(key, defaultValue, context))

  override def getDoubleEvaluation(
    key: String,
    defaultValue: java.lang.Double,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Double] =
    cached(key, "double", context, underlying.getDoubleEvaluation(key, defaultValue, context))

  override def getLongEvaluation(
    key: String,
    defaultValue: java.lang.Long,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Long] =
    cached(key, "long", context, underlying.getLongEvaluation(key, defaultValue, context))

  override def getObjectEvaluation(
    key: String,
    defaultValue: Value,
    context: OFEvaluationContext
  ): ProviderEvaluation[Value] =
    cached(key, "object", context, underlying.getObjectEvaluation(key, defaultValue, context))

  /** Invalidate all cached entries. Call this when the underlying provider's configuration changes. A lookup already in
    * flight when this runs still answers its own caller, but its result is not kept.
    */
  def invalidateAll: UIO[Unit] =
    // Bump the epoch BEFORE clearing: any evaluation that starts after this point builds a new-epoch key and misses.
    ZIO.succeed(generation.incrementAndGet()) *> cache.invalidateAll

  private def invalidateAllNow(): Unit =
    Unsafe.unsafe { implicit u =>
      runtime.unsafe.run(invalidateAll).getOrThrowFiberFailure()
    }

  // What the model replay (CachingReplaySpec) compares: the epoch, and whether an entry, pending or complete, is held
  // for an evaluation's key under epoch `gen`, with zio-cache's hit and miss counts.
  private[extras] def currentGeneration: Long = generation.get()

  private[extras] def probe(
    key: String,
    flagType: String,
    context: OFEvaluationContext,
    gen: Long
  ): (Boolean, CacheStats) = {
    val ck =
      new CacheKey(key, flagType, contextFingerprint(context), gen, () => sys.error("a probe is never evaluated"))
    Unsafe.unsafe { implicit u =>
      runtime.unsafe.run(cache.contains(ck) <*> cache.cacheStats).getOrThrowFiberFailure()
    }
  }
}

object CachingProvider {

  // Provider-steering attributes: they choose what a read returns, not who asks, so they are part of the key whatever
  // `contextKeys` says. `openfeature.variableKey` is read by `OptimizelyFeatureProvider` (its `VariableKeyAttribute`).
  private[extras] val AlwaysKeyed: Set[String] = Set("openfeature.variableKey")

  /** The name the SDK gives the targeting key among a context's attributes. */
  private[extras] val TargetingKeyAttribute: String = "targetingKey"

  val DefaultMaxEntries: Int = 1000
  val DefaultTtl: Duration   = 5.minutes

  /** Upper bound on the scope finalizer's `shutdown()`: the delegate's own shutdown may block, and a pathological one
    * must not hang scope teardown.
    */
  private[extras] val ShutdownTimeout: Duration = 10.seconds

  /** Create a CachingProvider wrapping the given provider.
    *
    * Uses `zio-cache` for concurrent lookup deduplication, TTL expiration, and LRU eviction. Fails with
    * `InvalidConfiguration` naming every field of `config` that breaks the bounds documented on [[CachingConfig]]. The
    * caller owns the wrapper's lifecycle: use `scoped` to have it shut down when a `Scope` closes.
    */
  def make(
    underlying: FeatureProvider,
    config: CachingConfig = CachingConfig.default
  ): IO[FeatureFlagError.InvalidConfiguration, CachingProvider] =
    for {
      _     <- ZIO.fromEither(ConfigValidation.caching(config))
      rt    <- ZIO.runtime[Any]
      cache <- Cache.make(
        config.maxEntries,
        config.ttl,
        // The key carries the delegate call for this evaluation; zio-cache deduplicates concurrent
        // lookups for the same logical key, so the delegate runs once per miss. The lookup stays on the
        // calling thread (no blocking-pool hop): the SDK's MultiProvider hands hook context to its
        // resolvers through a thread-local, which another thread cannot see.
        Lookup[CacheKey, Any, Throwable, ProviderEvaluation[Any]](ck => ZIO.attempt(ProviderCalls.guard(ck.evaluate())))
      )
    } yield new CachingProvider(underlying, config, cache, rt)

  /** `make` with scope-managed shutdown: when the surrounding `Scope` closes, the wrapper is shut down (bounded by a
    * timeout; a failure is logged and ignored), which shuts down `underlying` too. Safe to combine with registering the
    * wrapper with `FeatureFlags`: `shutdown()` is idempotent, so the delegate is shut down once. Use
    * `ZLayer.scoped(CachingProvider.scoped(provider, config))` for a layer.
    */
  def scoped(
    underlying: FeatureProvider,
    config: CachingConfig = CachingConfig.default
  ): ZIO[Scope, FeatureFlagError.InvalidConfiguration, CachingProvider] =
    ZIO.acquireRelease(make(underlying, config))(p =>
      WrapperRelease.release("CachingProvider", ShutdownTimeout)(p.shutdown())
    )

  /** Create a CachingProvider (convenience, requires ZIO runtime); prefer `make` or `scoped`.
    *
    * @throws IllegalArgumentException
    *   if `config` breaks the bounds documented on [[CachingConfig]]
    */
  def apply(underlying: FeatureProvider, config: CachingConfig = CachingConfig.default): CachingProvider = {
    val _  = ConfigValidation.orThrow(ConfigValidation.caching(config))
    val rt = Runtime.default
    Unsafe.unsafe { implicit u =>
      rt.unsafe.run(make(underlying, config)).getOrThrowFiberFailure()
    }
  }
}
