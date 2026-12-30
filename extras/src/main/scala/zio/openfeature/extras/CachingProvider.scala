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
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError}
import zio._
import zio.openfeature.FeatureFlagError
import zio.openfeature.internal.{ProviderWrapper, StatusAfterInit}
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
  *   Time-to-live for cached entries. Must be `> 0`; `Duration.Infinity`, or anything longer, means entries never
  *   expire.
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

/** A decorator provider that wraps any existing provider and adds evaluation caching.
  *
  *   - Concurrent callers for one key share one provider call
  *   - TTL-based expiration
  *   - The least recently read entry is evicted when the cache is full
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
  * Failures are never served from cache: a delegate exception, and any evaluation that resolves with an error code,
  * leaves no entry, so the next evaluation retries the delegate instead of replaying a transient error for the
  * remainder of the TTL. `DEFAULT`-reason results are likewise not retained — a `DEFAULT` resolution echoes the
  * caller's own default value, which the cache key does not capture, so caching it would serve one call site's default
  * to another. A caller that shared another caller's call is not handed its failure either (one a timeout's thread
  * interrupt caused, say): unless its own thread is interrupted, it evaluates the delegate once more itself, on its own
  * thread and past the cache, so the result is not kept. A failure of that second evaluation is its answer.
  *
  * Because concurrent callers share a call by cache key, which excludes the default value, N simultaneous callers
  * evaluating the same absent flag with DIFFERENT defaults all get the default of the caller that made the call, with
  * reason `DEFAULT`. The non-retention above eliminates the sequential leak (across the TTL); the concurrent-window
  * sharing cannot be prevented without keying on the default.
  *
  * '''Interrupts''': the delegate is called on the calling thread, which keeps its interrupt flag, so an interrupted
  * caller gets what the delegate answers, and a cached value is served to it as to any other. Only a caller that waits
  * for another caller's call is ended by an interrupt: it fails with a `GeneralError` and its flag stays set, while the
  * call it waited for goes on.
  *
  * '''Hung calls''': a call that does not return stays shared until it does. `invalidateAll`, a configuration change or
  * eviction frees its key for new callers. To bound the call itself, wrap the delegate in a `CircuitBreakerProvider`
  * inside the cache.
  */
final class CachingProvider private (
  val underlying: FeatureProvider,
  val config: CachingConfig,
  private val answers: AnswerCache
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

  private val channel = new DelegateEventChannel(underlying, this, onDelegateEvent)

  // Forwards go through one lane, so the SDK applies them in the order the delegate handed them over.
  private val lane = channel.lane

  private[extras] def laneRunning: Boolean = lane.isRunning

  // Forward delegate emissions upward (the delegate is never registered with an API, so without this its
  // events go nowhere) and invalidate the cache on configuration changes so stale values aren't served
  // for the remainder of the TTL.
  private def onDelegateEvent(event: JavaProviderEvent, details: ProviderEventDetails): Unit = {
    if (event == JavaProviderEvent.PROVIDER_CONFIGURATION_CHANGED) answers.clear()
    channel.enqueue(event, details)
  }

  // Single-use: the lane and the SDK emitter `super.shutdown()` stops are not replaced, so a wrapper shut down once
  // refuses a new initialize() rather than serve without its delegate's events. Checked and attached under one lock,
  // so a shutdown cannot fall between them and leave the delegate's channel held for a closed lane.
  private def attachDelegate(): Unit = lifecycleLock.synchronized {
    if (shutdownRan.get()) throw new FatalError("CachingProvider was shut down; create a new instance")
    channel.attach()
  }

  private def initializeDelegate(call: => Unit): Unit = {
    attachDelegate()
    // A configuration change reported while the channel was being taken again, here or further in, reached nobody.
    try call
    finally if (channel.hearsDelegate) answers.clear()
  }

  override def initialize(context: OFEvaluationContext): Unit =
    initializeDelegate(underlying.initialize(context))

  override def initialize(context: OFEvaluationContext, domain: String): Unit =
    initializeDelegate(underlying.initialize(context, domain))

  override def isDomainScoped(): Boolean = underlying.isDomainScoped()

  private val shutdownRan   = new AtomicBoolean(false)
  private val lifecycleLock = new Object

  // `super.shutdown()` (EventProvider's) last: it is what stops this wrapper's own event emitter. It waits up to
  // a few seconds for in-flight emissions to drain. Idempotent: a wrapper that is both scoped and registered
  // with `FeatureFlags` is shut down by the SDK and by the scope finalizer, and the delegate must see only the first.
  override def shutdown(): Unit =
    if (lifecycleLock.synchronized(shutdownRan.compareAndSet(false, true) && { channel.detach(); true })) {
      lane.close()
      try underlying.shutdown()
      finally
        // After the delegate's shutdown, so that nothing it answered before it was down is served from here on.
        try answers.clear()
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
    def call: ProviderEvaluation[Any] = evaluate.asInstanceOf[ProviderEvaluation[Any]]
    answers.get(CacheKey(key, flagType, contextFingerprint(context)))(call) match {
      case AnswerCache.Called(answer) => answerOrThrow[A](answer)
      // Another caller's failure was never this caller's: an `InterruptedException` from a thread a timeout
      // interrupted, say. Evaluate once more, past the cache, so that nothing else can answer instead.
      case AnswerCache.Shared(answer) if AnswerCache.isFailure(answer) && !Thread.currentThread().isInterrupted =>
        answerOrThrow[A](AnswerCache.attempt(call))
      case AnswerCache.Shared(answer) =>
        val shared = answerOrThrow[A](answer)
        if (AnswerCache.isKept(answer)) withCachedReason(shared) else shared
      case AnswerCache.Interrupted => throw new GeneralError("Evaluation was interrupted")
    }
  }

  // A failure is thrown as an `OpenFeatureError` (an `Exception`), so that the SDK's `catch (Exception)` turns it into
  // the default value rather than letting anything else reach application code (spec: evaluation must never throw).
  private def answerOrThrow[A](answer: AnswerCache.Answer): ProviderEvaluation[A] = answer match {
    case Right(value) => value.asInstanceOf[ProviderEvaluation[A]]
    case Left(error)  =>
      // The `OpenFeatureError` does not carry the interrupt, so the thread's flag has to.
      if (error.isInstanceOf[InterruptedException]) Thread.currentThread().interrupt()
      throw FiberFailures.toOpenFeatureError(Cause.fail(error))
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

  /** Invalidate all cached entries. Call this when the underlying provider's configuration changes. A call already in
    * flight when this runs still answers its own caller and those waiting for it, but its result is not kept.
    */
  def invalidateAll: UIO[Unit] = ZIO.succeed(answers.clear())

  // What the specs and the model replay (CachingReplaySpec) look at.
  private[extras] def probe(key: String, flagType: String, context: OFEvaluationContext): AnswerCache.Stats =
    answers.stats(CacheKey(key, flagType, contextFingerprint(context)))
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
    * The `ttl` is measured with the `Clock` this effect runs with. Fails with `InvalidConfiguration` naming every field
    * of `config` that breaks the bounds documented on [[CachingConfig]]. The caller owns the wrapper's lifecycle: use
    * `scoped` to have it shut down when a `Scope` closes.
    */
  def make(
    underlying: FeatureProvider,
    config: CachingConfig = CachingConfig.default
  ): IO[FeatureFlagError.InvalidConfiguration, CachingProvider] =
    for {
      _     <- ZIO.fromEither(ConfigValidation.caching(config))
      clock <- ZIO.clockWith(clock => ZIO.succeed(clock))
    } yield create(underlying, config, clock)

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

  /** Create a CachingProvider outside a ZIO effect, with the live clock; prefer `make` or `scoped`.
    *
    * @throws IllegalArgumentException
    *   if `config` breaks the bounds documented on [[CachingConfig]]
    */
  def apply(underlying: FeatureProvider, config: CachingConfig = CachingConfig.default): CachingProvider = {
    val _ = ConfigValidation.orThrow(ConfigValidation.caching(config))
    create(underlying, config, Clock.ClockLive)
  }

  private def create(underlying: FeatureProvider, config: CachingConfig, clock: Clock): CachingProvider =
    new CachingProvider(underlying, config, new AnswerCache(config.maxEntries, config.ttl, clock))
}
