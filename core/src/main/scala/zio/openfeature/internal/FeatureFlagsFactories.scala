package zio.openfeature.internal

import zio._
import zio.stream.SubscriptionRef
import zio.openfeature._
import zio.openfeature.FeatureFlags.{DefaultEvaluationTimeout, DefaultInitTimeout, DefaultMaxAbandonedCalls}
import dev.openfeature.sdk.{
  FeatureProvider => OFFeatureProvider,
  NoOpProvider,
  OpenFeatureAPI,
  ProviderState,
  ProviderStateAccess
}
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError}
import java.util.concurrent.TimeoutException

/** The bodies of the [[FeatureFlags]] factories. `object FeatureFlags` keeps every signature, its ScalaDoc and its
  * default arguments, and forwards here.
  */
private[openfeature] object FeatureFlagsFactories {

  /** Verify the provider reached a usable state after sync initialization. Anything outside `READY` / `STALE` causes
    * the layer build to fail so misconfiguration surfaces at startup, not at first evaluation. Returns the ZIO-level
    * `ProviderStatus` that should be reflected for a usable state.
    */
  /** The state a provider reports through its own (deprecated) `getState`: what a provider whose `initialize()` this
    * library ran itself, outside the SDK, is checked by, and what the build also refuses to serve when it is not
    * `READY` or `STALE`.
    */
  @scala.annotation.nowarn("msg=deprecated")
  private def verifyProviderState(provider: OFFeatureProvider): ZIO[Any, Throwable, ProviderStatus] =
    ZIO.attempt(ProviderCalls.guard(provider.getState)).mapError(ProviderCalls.unwrap).flatMap {
      case ProviderState.READY => ZIO.succeed(ProviderStatus.Ready)
      case ProviderState.STALE => ZIO.succeed(ProviderStatus.Stale)
      case bad @ (ProviderState.ERROR | ProviderState.FATAL | ProviderState.NOT_READY) =>
        ZIO.fail(new IllegalStateException(s"Provider in $bad state after initialization"))
    }

  /** The build serves only a provider that settled `READY` or `STALE`. One that initialized and then reported an error
    * fails the build with that error's message, as one whose `initialize()` threw does: the build has nothing to fall
    * back to, and that path shuts down a registration of the library's own.
    */
  private def verifyInitState(settled: ProviderRegistration.Settled): IO[Throwable, ProviderStatus] = settled match {
    case ProviderRegistration.Settled.Ready              => ZIO.succeed(ProviderStatus.Ready)
    case ProviderRegistration.Settled.Stale              => ZIO.succeed(ProviderStatus.Stale)
    case ProviderRegistration.Settled.Error(msg, reused) =>
      ZIO.fail(new GeneralError(failedMessage(msg, reused, "ERROR")))
    case ProviderRegistration.Settled.Fatal(msg, reused) =>
      ZIO.fail(new FatalError(failedMessage(msg, reused, "FATAL")))
  }

  private def failedMessage(msg: String, reused: Boolean, state: String): String =
    if (reused) s"$msg; it was left running for the domain it serves"
    else if (msg.isEmpty) s"Provider entered $state during initialization"
    else msg

  private def isReused(settled: ProviderRegistration.Settled): Boolean = settled match {
    case ProviderRegistration.Settled.Error(_, reused) => reused
    case ProviderRegistration.Settled.Fatal(_, reused) => reused
    case _                                             => false
  }

  /** The instance both builds return, constructed before its provider is registered so its event bridge can be attached
    * first. The SDK client does not need a registered provider: it resolves the slot's provider per call.
    */
  /** The scope finalizer of every instance. It takes the swap lock, as `shutdown` does, so a swap in flight (and any
    * queued ahead of it) finishes first and a timed-out one records its orphan before `resolveAll`; it marks the
    * instance closed, so a later `setProvider` is refused. An instance that owns its API then tears it down, which
    * settles or interrupts a timed-out swap's pending initialization, and resolves the orphans; one that shares its API
    * leaves the API, and every provider on it, to the API's owner. An owning build that bound nothing, because it was
    * `refused` over another owner's teardown or failed before it registered, leaves the API alone too. An owner whose
    * API was already torn down, by its own `shutdown` or by another owner, only marks itself closed and resolves its
    * orphans: what is on the API since then is not its own.
    */
  private def scopeFinalizer(
    ownsApi: Boolean,
    api: OpenFeatureAPI,
    orphans: OrphanedProviders,
    probe: LifecycleProbe,
    swapLock: Semaphore,
    self: java.util.concurrent.atomic.AtomicReference[FeatureFlagsLive],
    refused: java.util.concurrent.atomic.AtomicBoolean
  ): UIO[Unit] =
    ZIO.suspendSucceed {
      // Read again at each step: a `shutdown` running at the same time may tear the API down in between.
      def tearsDown   = ownsApi && !refused.get() && Option(self.get()).exists(!_.apiTornDown)
      val apiShutdown =
        ProviderRegistration.boundedApiShutdown(api) *> orphans.resolveAll *> ApiInstances.releaseLeftBehind(api)
      def teardown =
        // An owner retires the other instances on the API first, as `shutdown` does, and before this one's lock.
        ZIO.when(tearsDown)(
          probe.at(LifecycleProbe.Point.RetireSiblings) *> ApiInstances.retireSiblings(api, self.get())
        ) *>
          swapLock.withPermit(
            ZIO.suspendSucceed(ZIO.foreachDiscard(Option(self.get()))(_.markClosed)) *>
              probe.at(LifecycleProbe.Point.ScopeClose) *>
              ZIO.suspendSucceed {
                if (tearsDown) apiShutdown *> ZIO.succeed(ApiInstances.markTornDown(api))
                else ZIO.when(ownsApi)(orphans.resolveAll).unit
              }
          )
      if (tearsDown) ApiInstances.whileTearingDown(api)(teardown) else teardown
    }

  // Record the instance on its API, or fail the build while the API's owner is tearing that API down: the owner's
  // retirement has already taken its snapshot, so the instance would serve on an API about to be shut down.
  private def registerOrRefuse(
    api: OpenFeatureAPI,
    ff: FeatureFlagsLive,
    domain: Option[String],
    self: java.util.concurrent.atomic.AtomicReference[FeatureFlagsLive],
    refused: java.util.concurrent.atomic.AtomicBoolean
  ): Task[Unit] =
    ZIO.suspendSucceed {
      self.set(ff)
      if (ApiInstances.registerUnlessTornDown(api, ff, domain)) ZIO.unit
      else { refused.set(true); ZIO.fail(new ApiInstances.RefusedWhileTornDown) }
    }

  // Checked as the build binds, under the API's write lock: one retired since it registered would bind its provider on
  // an API already torn down, where a later layer may be serving.
  private def refuseRetired(ff: FeatureFlagsLive, refused: java.util.concurrent.atomic.AtomicBoolean): () => Unit =
    () => if (ff.isShutDown) { refused.set(true); throw new ApiInstances.RefusedWhileTornDown }

  /** Warn when the slot this build binds already holds another provider: the SDK shuts that one down once the new one
    * is ready, under whichever instance was using it. Never fails the build.
    */
  private def warnIfSlotBound(api: OpenFeatureAPI, domain: Option[String], provider: OFFeatureProvider): UIO[Unit] =
    ZIO
      .attempt {
        val default = api.getProvider()
        // The SDK answers an unbound domain with the default slot's provider.
        val bound = domain.fold(default)(d => api.getProvider(d)) match {
          case p if domain.isDefined && (p eq default) => null
          case p                                       => p
        }
        Option(bound).filter(b => !(b eq provider) && !b.isInstanceOf[NoOpProvider]).map { b =>
          val slot = domain.fold("the default slot")(d => s"domain '$d'")
          s"$slot of this OpenFeatureAPI already holds provider '${ProviderNames.of(b)}'; binding " +
            s"'${ProviderNames.of(provider)}' makes the SDK " +
            "shut it down once the new one is ready, under whatever was using it. Use FeatureFlagsConfig.withIsolatedApi, " +
            "a domain, or FeatureFlagRegistry to keep instances apart."
        }
      }
      .flatMap(ZIO.foreachDiscard(_)(ZIO.logWarning(_)))
      .catchAll(e => ZIO.logDebug(s"Could not read the slot's provider before binding: ${e.getMessage}"))

  private def makeInstance(
    provider: OFFeatureProvider,
    api: OpenFeatureAPI,
    domain: Option[String],
    version: Option[String],
    initialHooks: List[FeatureHook],
    statusRef: Option[SubscriptionRef[ProviderStatus]],
    ownsApi: Boolean,
    onReady: Option[java.util.concurrent.CountDownLatch],
    evaluationTimeout: Option[Duration],
    contextSource: ContextSource,
    fallbackLogging: FallbackLogging,
    initTimeout: Duration,
    maxAbandonedCalls: Int,
    unreadableNameIsUnknown: Boolean,
    orphans: OrphanedProviders,
    probe: LifecycleProbe,
    swapLock: Semaphore,
    evaluationProbe: EvaluationProbe,
    initDeadline: InitDeadline
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    for {
      client <- ZIO.attempt(api.getClient(domain.orNull, version.orNull))
      // Read before `initialize()`, where a name may not exist yet: a MultiProvider has no metadata until it has
      // initialized, and a wrapper around one throws reading it. `ZIO.attempt` makes a throw a typed failure, never a
      // defect that would strand the registry's build fiber with its promise unsettled. The sync build tolerates it
      // (`unreadableNameIsUnknown`) and reads the name again, strictly, once the provider has initialized.
      read = ZIO.attempt(ProviderNames.beforeInit(provider))
      providerName <- if (unreadableNameIsUnknown) read.orElseSucceed(ProviderName.Pending) else read
      baseState    <- FeatureFlagsState.make
      state = statusRef.fold(baseState)(ref => baseState.copy(statusRef = ref))
      _                  <- state.hookTiers.update(_.copy(client = initialHooks))
      fallbackLogLimiter <- FallbackLogLimiter.make(fallbackLogging)
      ff = new FeatureFlagsLive(
        client,
        provider,
        new java.util.concurrent.atomic.AtomicReference(providerName),
        domain,
        version,
        state,
        api,
        // Owns the api iff we also register the api-shutdown scope finalizer — keeps explicit `shutdown` and scope-close
        // teardown consistent, so a shared-api (registry/domain) client never shuts the whole api.
        ownsApi = ownsApi,
        swapLock,
        fallbackLogLimiter,
        onReady,
        evaluationTimeout,
        contextSource,
        initTimeout,
        maxAbandonedCalls,
        orphans = orphans,
        probe = probe,
        evaluationProbe = evaluationProbe,
        initDeadline = initDeadline
      )
      _ <- Quiescence.register(ff.endState)
    } yield ff

  /** Whether the event bridge can be attached before `provider` is registered.
    *
    * The SDK reaches a client handler with a provider's PROVIDER_READY two ways: the emission after `initialize()`
    * returns, and a replay when the handler is added while the slot's provider is already READY (`addHandler`). The
    * replay and the emission both run on a cached thread pool, so a bridge attached after initialization got one or two
    * READYs in any order — and a second one, applied as recovery, overwrote a status set in between. Attached before
    * registration, the bridge gets exactly one: the post-init emission, or, for a provider already initialized in this
    * slot (a registry client reusing the default provider, where no `initialize()` runs), the replay.
    *
    * That holds while the slot is unserved (`NOT_READY`) or served by `provider` itself. Before registration, an
    * unbound domain is served by the default provider; if that is a different provider in a READY/STALE/ERROR state,
    * attaching early would replay that provider's state as ours. Then the bridge is attached right after the slot is
    * bound to `provider` instead, where nothing can be replayed unless `provider` has already finished initializing.
    */
  private def attachesBeforeRegistration(
    api: OpenFeatureAPI,
    domain: Option[String],
    provider: OFFeatureProvider
  ): Task[Boolean] =
    ZIO.attempt {
      val serving = domain.fold(api.getProvider())(d => api.getProvider(d))
      // A client reads the state of whatever provider currently serves its slot.
      val state = domain.fold(api.getClient())(d => api.getClient(d)).getProviderState
      // `==` (equals), as the SDK matches a provider to an existing registration.
      serving == provider || state == ProviderState.NOT_READY
    }

  /** Record the name of a provider after a sync init: it may only exist once `initialize()` has run, and a provider
    * that has none by now has none. Only a `Pending` name is replaced.
    */
  private def refreshProviderName(provider: OFFeatureProvider, ff: FeatureFlagsLive): Task[Unit] =
    ZIO.attempt(ProviderNames.afterInit(provider)).flatMap(ff.recordProviderName(provider, _))

  /** A build never goes through a swap's admission, so it checks the same signal itself, before anything is bound: a
    * `shutdown()` of this provider still running (another API replaced or closed it) would close it once initialized
    * here. So would a shutdown the OpenFeature SDK still owes it from an earlier registration, on any API: the SDK runs
    * that call once the provider that replaced it has initialized, even after the library shut it down itself. Waits
    * for both as a swap does, then refuses if either still holds. A shutdown that waits on a registration of this API
    * still initializing is refused at once, as the binding would refuse it: that call may take far longer. Then the
    * same holds for every provider inside `provider` ([[awaitInnerShutDownToBind]]).
    */
  private[openfeature] def awaitEarlierShutDown(api: OpenFeatureAPI, provider: OFFeatureProvider): Task[Unit] = {
    def pending(managed: ManagedProvider) = managed.shutDownRunning || managed.sdkShutDownOwed
    ZIO.foreachDiscard(ManagedProvider.existing(provider).filter(pending)) { managed =>
      val wait = OrphanedProviders.SdkShutDownWait
      ZIO.foreachDiscard(ProviderRegistration.unheldWithShutdownQueued(api, managed, null, untilSdkShutdown = false))(
        ZIO.fail(_)
      ) *>
        (managed.awaitShutDownReturned(wait) <&> managed.awaitSdkShutDownOwed(wait)) *>
        ZIO.when(pending(managed))(ZIO.fail(ManagedProvider.stillShuttingDown(managed))).unit
    } *> awaitInnerShutDownToBind(api, provider, null)
  }

  /** [[awaitInnerShutDown]] before `provider` is bound on `api`, as long as a swap waits; `claimant` is the swapping
    * instance, or `null`. Not for a provider that already serves on `api`: the binding reuses its registration, so
    * refusing it would protect nothing. Nor for the first fallback of a `fromAcquireAsync` layer, which has nothing
    * else to start on: a warning says that its earlier `shutdown()` may still close it.
    */
  private[openfeature] def awaitInnerShutDownToBind(
    api: OpenFeatureAPI,
    provider: OFFeatureProvider,
    claimant: AnyRef
  ): Task[Unit] =
    ManagedProvider.existing(provider) match {
      case Some(managed) if managed.switchable =>
        ZIO.attempt(ManagedProvider.closing(provider)).flatMap { found =>
          ZIO.foreachDiscard(found.headOption) { case (_, inner) =>
            ZIO.logWarning(s"${ManagedProvider.stillShuttingDown(inner).getMessage}. The fallback starts all the same.")
          }
        }
      case Some(managed) if serves(api, managed) => ZIO.unit
      case _                                     =>
        awaitInnerShutDown(provider, OrphanedProviders.SdkShutDownWait, replacementPending(api, claimant))
    }

  private def serves(api: OpenFeatureAPI, managed: ManagedProvider): Boolean =
    managed.initializedInCycle &&
      (ProviderStateAccess.boundIn(api, null, managed) || ApiInstances.boundInAnySlot(api, managed))

  /** Whether the registration that replaced `outer`, or another instance's swap off it, is still under way on `api`, so
    * the shutdown it queued will not run before that ends. `claimant` is the swapping instance, or `null`.
    */
  private def replacementPending(api: OpenFeatureAPI, claimant: AnyRef)(outer: ManagedProvider): Boolean =
    ProviderRegistration.unheldWithShutdownQueued(api, outer, claimant, untilSdkShutdown = false).isDefined

  /** Waits until no wrapper has a shutdown pending that reaches `provider` or a provider inside it
    * ([[ManagedProvider.closing]]), at most `within`, then fails naming that provider; at once when `refusedAtOnce`
    * holds for such a wrapper. Polls, since a chain's members come free one by one. On a wall clock, like every wait on
    * the SDK.
    */
  private[openfeature] def awaitInnerShutDown(
    provider: OFFeatureProvider,
    within: Duration,
    refusedAtOnce: ManagedProvider => Boolean
  ): Task[Unit] =
    ZIO.suspendSucceed {
      val start                                        = java.lang.System.nanoTime()
      def refuse(inner: OFFeatureProvider): Task[Unit] = ZIO.fail(ManagedProvider.stillShuttingDown(inner))
      def loop: Task[Unit]                             =
        ZIO.attempt(ManagedProvider.closing(provider)).flatMap {
          case Nil                  => ZIO.unit
          case found @ (first :: _) =>
            ZIO.attempt(found.find { case (outer, _) => refusedAtOnce(outer) }).flatMap {
              case Some((_, inner))                                              => refuse(inner)
              case None if java.lang.System.nanoTime() - start >= within.toNanos => refuse(first._2)
              case None                                                          =>
                ZIO.withClock(Clock.ClockLive)(ZIO.sleep(InnerShutDownPollInterval)) *> loop
            }
        }
      loop
    }

  private val InnerShutDownPollInterval = 10.millis

  /** Shared initialization logic for all factory methods. */
  def build(
    provider: OFFeatureProvider,
    domain: Option[String],
    version: Option[String],
    initialHooks: List[FeatureHook],
    statusRef: Option[SubscriptionRef[ProviderStatus]],
    addShutdownFinalizer: Boolean,
    apiOverride: Option[OpenFeatureAPI] = None,
    evaluationTimeout: Option[Duration] = Some(DefaultEvaluationTimeout),
    initTimeout: Duration = DefaultInitTimeout,
    onReady: Option[java.util.concurrent.CountDownLatch] = None,
    contextSource: ContextSource = ContextSource.empty,
    fallbackLogging: FallbackLogging = FallbackLogging.Default,
    maxAbandonedCalls: Int = DefaultMaxAbandonedCalls,
    probe: LifecycleProbe = LifecycleProbe.none,
    evaluationProbe: EvaluationProbe = EvaluationProbe.none,
    initDeadline: InitDeadline = InitDeadline.default
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    for {
      api <- ZIO.succeed(apiOverride.getOrElse(OpenFeatureAPI.getInstance()))
      _   <- awaitEarlierShutDown(api, provider)
      // The SDK registers the library's wrapper, which observes the provider's initialization, shutdown and events; or
      // the provider itself, when this API already holds it.
      bound <- ZIO.attempt(Bound.of(api, domain, provider, probe))
      managed = bound.sdk
      // Register the API shutdown finalizer BEFORE initiating provider registration. If init times out,
      // the provider reports a bad state, or getClient fails, the scope close still tears down whatever
      // the registration managed to bind.
      orphans = OrphanedProviders(api, probe)
      // Created before the finalizer, which takes the lock and sets the flag (see `scopeFinalizer`).
      swapLock <- Semaphore.make(1)
      self    = new java.util.concurrent.atomic.AtomicReference[FeatureFlagsLive](null)
      refused = new java.util.concurrent.atomic.AtomicBoolean(false)
      // Every build, owning its API or not: the close marks the instance closed (see `scopeFinalizer`).
      _  <- ZIO.addFinalizer(scopeFinalizer(addShutdownFinalizer, api, orphans, probe, swapLock, self, refused))
      ff <- makeInstance(
        managed,
        api,
        domain,
        version,
        initialHooks,
        statusRef,
        addShutdownFinalizer,
        onReady,
        evaluationTimeout,
        contextSource,
        fallbackLogging,
        initTimeout,
        maxAbandonedCalls,
        unreadableNameIsUnknown = true,
        orphans,
        probe,
        swapLock,
        evaluationProbe,
        initDeadline
      )
      // Known to the instance that later tears this API down, which then retires this one; and the slot checked
      // before it is bound. Refused, before anything is bound, while the API's owner is tearing it down.
      _ <- registerOrRefuse(api, ff, domain, self, refused)
      _ <- warnIfSlotBound(api, domain, managed)
      // The bridge is attached before the provider initializes, so exactly one PROVIDER_READY reaches it. See
      // `attachesBeforeRegistration`.
      early <- attachesBeforeRegistration(api, domain, managed)
      _     <- ZIO.when(early)(ff.startEventBridge)
      // Non-blocking registration plus a bounded wait: `setProviderAndWait` would hold the SDK's API write
      // lock across `initialize()`, so after a timeout the finalizer's `api.shutdown()` would block on that lock for
      // as long as `initialize()` hangs. On any init failure a registration of the library's own is shut down
      // (best-effort, bounded, since a provider stuck in `initialize()` often cannot shut down either) so it doesn't
      // keep threads/connections alive — this also covers the domain/registry paths where no API finalizer is
      // registered, and `shutDownFailedRegistration` decides what to leave alone — and the bridge's
      // handlers are removed so a failed build leaves none behind. The status records the failure first: the wait ends
      // when `initialize()` throws, before the provider's own ERROR, or the SDK's, reaches the bridge.
      failedBuild = (failure: Throwable) =>
        ff.markInitFailed(fatal = failure.isInstanceOf[FatalError]) *> ff.stopEventBridge *> (failure match {
          // Refused before it bound: the registration still initializing the provider decides its shutdown, or nothing
          // was ever started.
          case _: ProviderRegistration.StillInitializing | _: ProviderRegistration.ShutdownQueued |
              _: ApiInstances.RefusedWhileTornDown =>
            ZIO.unit
          case _ =>
            ff.shutDownFailedRegistration(
              bound,
              "build (failed initialization)",
              ProviderRegistration.failedProviderShutdownTimeout(initTimeout)
            )
        })
      settled <- ProviderRegistration
        .registerThenAwait(api, domain, bound, initTimeout, initDeadline, refuseRetired(ff, refused))(
          probe.at(LifecycleProbe.Point.BuildBind(managed, domain, addShutdownFinalizer, async = false)) *>
            ZIO.unless(early)(ff.startEventBridge).unit
        )
        .tapError(failedBuild)
      // A provider reused from another domain of this API is serving there: the build fails without shutting it down.
      verified <- ((verifyInitState(settled) <* verifyProviderState(managed)) <*
        // A provider whose metadata name only exists once it has initialized (the SDK's MultiProvider) is still
        // `Pending`; now that it has, its name is final.
        refreshProviderName(managed, ff))
        .tapError(e => if (isReused(settled)) ff.stopEventBridge else failedBuild(e))
      // Only seed status when the caller didn't hand us a shared ref (testkit shares one). Routed through
      // `seedStatus` so the machine's `everReady` flag records a Ready/Stale seed.
      _ <- statusRef.fold(ff.seedStatus(verified))(_ => ZIO.unit)
    } yield ff

  // How a `FeatureFlagsConfig` reads on every config-driven path (`fromProvider`, `fromAcquireAsync`), in one place.

  private[openfeature] def evaluationTimeoutOf(config: FeatureFlagsConfig): Option[Duration] =
    config.evaluationTimeout match {
      case EvaluationTimeout.Default  => Some(DefaultEvaluationTimeout)
      case EvaluationTimeout.Disabled => None
      case EvaluationTimeout.After(d) => Some(d)
    }

  private[openfeature] def ownsApiOf(config: FeatureFlagsConfig): Boolean = config.apiOwnership match {
    case ApiOwnership.Auto     => config.domain.isEmpty
    case ApiOwnership.Owned    => true
    case ApiOwnership.Shared   => false
    case ApiOwnership.Isolated => true
  }

  // An isolated instance gets a private API of its own, unless the package-private override names one.
  private def apiOverrideOf(config: FeatureFlagsConfig, apiOverride: Option[OpenFeatureAPI]): Option[OpenFeatureAPI] =
    config.apiOwnership match {
      case ApiOwnership.Isolated => apiOverride.orElse(Some(OpenFeatureAPI.createIsolated()))
      case _                     => apiOverride
    }

  // One instance as both services: `scopedEnvironment` rather than `scoped`, since a layer emits two services only through
  // an explicit ZEnvironment.
  private def bothServices(
    instance: ZIO[Scope, Throwable, FeatureFlagsLive]
  ): ZLayer[Any, Throwable, FeatureFlags with FeatureFlagsAdmin] =
    ZLayer.scopedEnvironment(instance.map(ff => ZEnvironment[FeatureFlags](ff).add[FeatureFlagsAdmin](ff)))

  def fromProvider(
    provider: OFFeatureProvider,
    config: FeatureFlagsConfig,
    statusRef: Option[SubscriptionRef[ProviderStatus]],
    apiOverride: Option[OpenFeatureAPI] = None,
    onReady: Option[java.util.concurrent.CountDownLatch] = None,
    probe: LifecycleProbe = LifecycleProbe.none
  ): ZLayer[Any, Throwable, FeatureFlags with FeatureFlagsAdmin] =
    bothServices {
      val evalTimeout = evaluationTimeoutOf(config)
      val resolvedApi = apiOverrideOf(config, apiOverride)
      val ownsApi     = ownsApiOf(config)
      config.initMode match {
        case InitMode.Sync =>
          build(
            provider,
            config.domain,
            config.version,
            config.initialHooks,
            statusRef = statusRef,
            addShutdownFinalizer = ownsApi,
            apiOverride = resolvedApi,
            evaluationTimeout = evalTimeout,
            initTimeout = config.initTimeout,
            onReady = onReady,
            contextSource = config.contextSource,
            fallbackLogging = config.fallbackLogging,
            maxAbandonedCalls = config.maxAbandonedCalls,
            probe = probe
          )
        case InitMode.Async =>
          buildAsync(
            provider,
            config.domain,
            config.version,
            config.initialHooks,
            statusRef = statusRef,
            addShutdownFinalizer = ownsApi,
            apiOverride = resolvedApi,
            onReady = onReady,
            evaluationTimeout = evalTimeout,
            initTimeout = config.initTimeout,
            contextSource = config.contextSource,
            fallbackLogging = config.fallbackLogging,
            maxAbandonedCalls = config.maxAbandonedCalls,
            probe = probe
          )
      }
    }

  /** Create a FeatureFlags layer with a named domain/client and a shared status ref. */
  def fromProviderWithDomain(
    provider: OFFeatureProvider,
    domain: String,
    statusRef: SubscriptionRef[ProviderStatus],
    api: Option[OpenFeatureAPI] = None,
    onReady: Option[java.util.concurrent.CountDownLatch] = None
  ): ZLayer[Any, Throwable, FeatureFlags with FeatureFlagsAdmin] =
    bothServices(
      build(
        provider,
        domain = Some(domain),
        version = None,
        initialHooks = Nil,
        statusRef = Some(statusRef),
        addShutdownFinalizer = false,
        apiOverride = api,
        onReady = onReady
      )
    )

  /** Shared initialization logic for async factory methods.
    *
    * Uses `setProvider` (non-blocking) instead of `setProviderAndWait`. The provider initializes in the background;
    * evaluations fail with `ProviderNotReady` until the event bridge receives a `PROVIDER_READY` event. The bridge is
    * attached before the provider is registered, so that event cannot be missed and arrives exactly once.
    */
  def buildAsync(
    provider: OFFeatureProvider,
    domain: Option[String],
    version: Option[String],
    initialHooks: List[FeatureHook],
    statusRef: Option[SubscriptionRef[ProviderStatus]],
    addShutdownFinalizer: Boolean,
    apiOverride: Option[OpenFeatureAPI] = None,
    onReady: Option[java.util.concurrent.CountDownLatch] = None,
    evaluationTimeout: Option[Duration] = Some(DefaultEvaluationTimeout),
    initTimeout: Duration = DefaultInitTimeout,
    contextSource: ContextSource = ContextSource.empty,
    fallbackLogging: FallbackLogging = FallbackLogging.Default,
    maxAbandonedCalls: Int = DefaultMaxAbandonedCalls,
    probe: LifecycleProbe = LifecycleProbe.none,
    initDeadline: InitDeadline = InitDeadline.default
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    for {
      api <- ZIO.succeed(apiOverride.getOrElse(OpenFeatureAPI.getInstance()))
      _   <- awaitEarlierShutDown(api, provider)
      // The SDK registers the library's wrapper, which observes the provider's initialization, shutdown and events; or
      // the provider itself, when this API already holds it.
      bound <- ZIO.attempt(Bound.of(api, domain, provider, probe))
      managed = bound.sdk
      // Register the API shutdown finalizer BEFORE the provider, so a failure later in the build still tears down the
      // registered provider when the scope closes.
      orphans = OrphanedProviders(api, probe)
      // Created before the finalizer, which takes the lock and sets the flag (see `scopeFinalizer`).
      swapLock <- Semaphore.make(1)
      self    = new java.util.concurrent.atomic.AtomicReference[FeatureFlagsLive](null)
      refused = new java.util.concurrent.atomic.AtomicBoolean(false)
      // Every build, owning its API or not: the close marks the instance closed (see `scopeFinalizer`).
      _  <- ZIO.addFinalizer(scopeFinalizer(addShutdownFinalizer, api, orphans, probe, swapLock, self, refused))
      ff <- makeInstance(
        managed,
        api,
        domain,
        version,
        initialHooks,
        statusRef,
        addShutdownFinalizer,
        onReady,
        evaluationTimeout,
        contextSource,
        fallbackLogging,
        initTimeout,
        maxAbandonedCalls,
        unreadableNameIsUnknown = false,
        orphans,
        probe,
        swapLock,
        EvaluationProbe.none,
        initDeadline
      )
      // Known to the instance that later tears this API down, which then retires this one; and the slot checked
      // before it is bound. Refused, before anything is bound, while the API's owner is tearing it down.
      _ <- registerOrRefuse(api, ff, domain, self, refused)
      _ <- warnIfSlotBound(api, domain, managed)
      // As in the sync build: attach the bridge before the provider initializes, so exactly one PROVIDER_READY
      // reaches it — the post-init emission, or the SDK's replay for a provider that is already ready.
      early <- attachesBeforeRegistration(api, domain, managed)
      _     <- ZIO.when(early)(ff.startEventBridge)
      // `ZIO.attempt` (not `ZIO.succeed`) so a synchronous throw from registration — a null provider, or a provider
      // whose `getMetadata` throws while the SDK reads its name — surfaces in the typed Throwable channel instead of
      // becoming a defect. As a defect it would escape `buildClient`'s `mapError` and the registry's build fiber would
      // die with its promise never settled, hanging every `getClient` for that domain forever. `ZIO.attempt` (not
      // `attemptBlocking`): `setProvider` is the non-blocking registration call — it submits `initialize()` to the
      // SDK's background executor and returns after cheap bookkeeping, so there is no blocking I/O to move off the
      // compute pool. (The sync `build` path uses `attemptBlocking` because `ProviderRegistration` blocks a thread
      // polling for the init outcome.)
      _ <- ZIO
        .attempt(ProviderRegistration.bind(api, domain, bound, mayBind = refuseRetired(ff, refused)))
        .tapError(_ => ff.stopEventBridge)
      _ <- probe.at(LifecycleProbe.Point.BuildBind(managed, domain, addShutdownFinalizer, async = true))
      _ <- ZIO.unless(early)(ff.startEventBridge)
      _ <- ff.reconcileRegistration(managed)
      // Init watchdog: after initTimeout, escalate to Fatal ONLY if the provider never became usable
      // (`everReady` gate inside the machine): publish the Error event, release the onReady latch, then shut the
      // provider down, bounded. A provider that was Ready and later dipped to a transient Error is left running. The
      // fiber is forked into the layer's Scope, so it is also interrupted when the layer is released.
      _ <- (ZIO.sleep(initTimeout) *> probe.at(LifecycleProbe.Point.Watchdog) *>
        ff.escalateInitTimeout(managed, initTimeout)).forkScoped
    } yield ff

  /** Create a FeatureFlags layer with a named domain and shared status ref (non-blocking). */
  def fromProviderWithDomainAsync(
    provider: OFFeatureProvider,
    domain: String,
    statusRef: SubscriptionRef[ProviderStatus],
    api: Option[OpenFeatureAPI] = None,
    onReady: Option[java.util.concurrent.CountDownLatch] = None
  ): ZLayer[Any, Throwable, FeatureFlags with FeatureFlagsAdmin] =
    bothServices(
      buildAsync(
        provider,
        domain = Some(domain),
        version = None,
        initialHooks = Nil,
        statusRef = Some(statusRef),
        addShutdownFinalizer = false,
        apiOverride = api,
        onReady = onReady
      )
    )

  // What has become of the provider one attempt's `acquire` returns. It can arrive, or finish `verify`, after the
  // attempt was abandoned. `AcquireFailed` and `Rejected` are a call that returned a failure, its release left to the
  // attempt's caller: the scope still open, and the provider still up.
  sealed private trait Arrival
  private object Arrival {
    case object Waiting                                                         extends Arrival
    final case class Verifying(real: OFFeatureProvider)                         extends Arrival
    final case class Arrived(real: OFFeatureProvider)                           extends Arrival
    final case class AcquireFailed(cause: Cause[Throwable])                     extends Arrival
    final case class Rejected(real: OFFeatureProvider, cause: Cause[Throwable]) extends Arrival
    case object Abandoned                                                       extends Arrival
  }

  /** `effect.disconnect`, so the per-attempt timeout returns promptly even when `acquire` is a blocking
    * `attemptBlocking(new Provider(...))`, except that the interrupt waits for a blocking call to return. Interrupting
    * during the call discards the value it returns, and that value is a provider nobody could then shut down. A fiber
    * suspended where an interrupt lands holds no such value, so it is interrupted at once. The caller waits for that,
    * but only up to a bound: a suspended fiber can be waiting for a child stuck in a blocking call, and a hung attempt
    * must not hang the timeout or the layer's release. A call that has returned leaves its release to the caller, so it
    * is not cut short by that bound; one that returns in the few steps before it records so still reads as running, and
    * releases on its own fiber, as a blocking call that returns late does.
    */
  private def abandonable[A](effect: Task[A]): Task[A] =
    ZIO.uninterruptibleMask { restore =>
      // The caller waits on a promise, not on `fiber.join`: interrupting a join sends the fiber a message, and until the
      // fiber has processed it `status` reads `Running`, so a fiber suspended in `verify` would look like one in a
      // blocking call, and be left to release its candidate after the outcome is reported.
      Promise.make[Throwable, A].flatMap { done =>
        restore(effect).intoPromise(done).forkDaemon.flatMap { fiber =>
          restore(done.await).onInterrupt(
            fiber.status.flatMap {
              case status: Fiber.Status.Suspended if RuntimeFlags.interruption(status.runtimeFlags) =>
                ZIO
                  .withClock(Clock.ClockLive)(
                    Timeouts.boundedFinalizer(fiber.interrupt, AbandonWait)(
                      ZIO.logWarning(s"fromAcquireAsync: an abandoned attempt did not stop within $AbandonWait")
                    )
                  )
                  .unit
              case _ => interruptOnceSuspended(fiber).forkDaemon.unit
            }
          )
        }
      }
    }

  // `status` reads `Running` throughout a blocking call, and an uninterruptible region keeps a queued interrupt until it
  // ends, when it would discard the region's value. The clock is the live one, so that a test clock doesn't hold this
  // up. A fiber looping forever without suspending is left to loop, as it would be in an uninterruptible region.
  private def interruptOnceSuspended(fiber: Fiber.Runtime[Any, Any]): UIO[Unit] =
    fiber.status.flatMap {
      case Fiber.Status.Done                                                                => ZIO.unit
      case status: Fiber.Status.Suspended if RuntimeFlags.interruption(status.runtimeFlags) => fiber.interrupt.unit
      case _                                                                                =>
        ZIO.withClock(Clock.ClockLive)(ZIO.sleep(AbandonPoll)) *> interruptOnceSuspended(fiber)
    }

  private val AbandonPoll = 100.millis
  private val AbandonWait = 1.second

  // The SDK's `api.shutdown()` stops waiting for a provider's `shutdown()` after 3 s, and the resources of the providers
  // the switch delegates to must outlive that call: wait for one still running, up to the library's shutdown bound.
  private def awaitSwitchShutDown(switch: ManagedProvider): UIO[Unit] = {
    val bound = ProviderRegistration.DefaultShutdownTimeout
    switch.awaitShutDownReturned(bound) *>
      ZIO
        .when(switch.shutDownRunning)(
          ZIO.logWarning(
            s"fromAcquireAsync: the provider's shutdown() is still running after $bound; closing its resources without waiting for it"
          )
        )
        .unit
  }

  private def shutDownOwned(provider: OFFeatureProvider): UIO[Unit] =
    ProviderRegistration.boundedProviderShutdown(provider, "fromAcquireAsync (not in service)")

  /** One attempt = acquire, then verify the candidate, inside a scope of its own (not a child of the layer's). The
    * scope exists so a REJECTED candidate is released right away instead of lingering until layer close. Whatever
    * `acquire` returned is the library's to shut down from the moment it arrives, before the scope closes: `arrival`
    * holds it until the attempt is accepted. A call that has returned, `acquire` failing or `verify` rejecting, leaves
    * its release to the attempt's caller, which releases before the attempt's outcome leaves here, whatever timeout or
    * layer release lands meanwhile. Only an attempt abandoned while `acquire` or `verify` still runs leaves both to its
    * own fiber, because that call may be using the provider and what the scope holds. The caller's release is bounded
    * only by the provider shutdown's bound and the scope's own finalizers. The attempt fails with the call's own error,
    * unless the caller was interrupted or the call was only interrupted by the abandonment. The mask keeps "shut down
    * and close on failure" and "take ownership on success" from being skipped by an interrupt landing between them;
    * `restore` keeps the attempt itself interruptible.
    */
  private def acquireAttempt(
    acquire: RIO[Scope, OFFeatureProvider],
    verify: OFFeatureProvider => Task[Unit],
    constructionTimeout: Duration,
    owned: Ref[Option[OFFeatureProvider]],
    candidate: Ref[Option[Scope.Closeable]],
    probe: LifecycleProbe
  ): Task[OFFeatureProvider] =
    ZIO.uninterruptibleMask { restore =>
      for {
        scope   <- Scope.make
        _       <- probe.at(LifecycleProbe.Point.AcquireAttemptStart(scope))
        arrival <- Ref.make[Arrival](Arrival.Waiting)
        // A finalizer of the attempt's scope that dies is logged, and does not become the attempt's outcome.
        close = (cause: Cause[Any]) =>
          scope
            .close(Exit.failCause(cause))
            .catchAllCause(c => ZIO.logWarningCause("fromAcquireAsync: closing an attempt's scope failed", c))
        release = (real: OFFeatureProvider, cause: Cause[Any]) => shutDownOwned(real) *> close(cause)
        // `verify`, then settled by this fiber, as a constructor's return is: a provider whose attempt was abandoned
        // meanwhile is released here, once `verify` no longer uses it; one `verify` rejects, or whose `verify` was
        // interrupted, is left to the caller.
        verified = (inner: ZIO.InterruptibilityRestorer, real: OFFeatureProvider) =>
          inner(verify(real)).exit.flatMap { exit =>
            arrival.modify {
              case Arrival.Abandoned =>
                (
                  release(real, exit.causeOption.getOrElse(Cause.empty)) *>
                    probe.at(LifecycleProbe.Point.AcquireLateArrival(scope, real)) *> ZIO.interrupt,
                  Arrival.Abandoned
                )
              case _ =>
                exit match {
                  case Exit.Success(_)     => (ZIO.succeed(real), Arrival.Arrived(real))
                  case Exit.Failure(cause) =>
                    (
                      ZIO.unless(cause.isInterrupted)(probe.at(LifecycleProbe.Point.AcquireVerifyFailed(scope))) *>
                        ZIO.failCause(cause),
                      Arrival.Rejected(real, cause)
                    )
                }
            }.flatten
          }
        real <- restore(
          Timeouts.failAfter(
            abandonable(
              ZIO.uninterruptibleMask { inner =>
                inner(scope.extend[Any](acquire))
                  .onError(cause =>
                    arrival.modify {
                      case Arrival.Abandoned =>
                        (
                          close(cause).ensuring(probe.at(LifecycleProbe.Point.AcquireFailed(scope))),
                          Arrival.Abandoned
                        )
                      case _ => (ZIO.unit, Arrival.AcquireFailed(cause))
                    }.flatten
                  )
                  .flatMap { real =>
                    arrival.modify {
                      case Arrival.Abandoned =>
                        (
                          release(real, Cause.empty) *>
                            probe.at(LifecycleProbe.Point.AcquireLateArrival(scope, real)) *> ZIO.interrupt,
                          Arrival.Abandoned
                        )
                      case _ => (verified(inner, real), Arrival.Verifying(real))
                    }.flatten
                  }
              }
            ),
            constructionTimeout,
            new TimeoutException(s"Provider construction exceeded $constructionTimeout")
          )
        ).catchAllCause { outer =>
          // The call's own error, unless the caller was interrupted (a release is not an outcome) or the call only
          // was, by the abandonment: the caller's timeout then.
          def reported(own: Cause[Throwable]): Cause[Throwable] =
            if (outer.isInterrupted || own.isInterruptedOnly) outer else own
          val abandoned = probe.at(LifecycleProbe.Point.AcquireAbandoned(scope, outer.isInterrupted))
          arrival.modify {
            case Arrival.Arrived(real) =>
              (
                abandoned *> release(real, outer) *> probe.at(LifecycleProbe.Point.AcquireLateArrival(scope, real)) *>
                  ZIO.refailCause(outer),
                Arrival.Abandoned
              )
            case Arrival.Rejected(real, own) =>
              (
                release(real, own) *> probe.at(LifecycleProbe.Point.AcquireRejected(scope, real)) *> abandoned *>
                  ZIO.refailCause(reported(own)),
                Arrival.Abandoned
              )
            case Arrival.AcquireFailed(own) =>
              (
                close(own) *> probe.at(LifecycleProbe.Point.AcquireFailed(scope)) *> abandoned *>
                  ZIO.refailCause(reported(own)),
                Arrival.Abandoned
              )
            case _ => (abandoned *> ZIO.refailCause(outer), Arrival.Abandoned)
          }.flatten
        }
        _ <- owned.set(Some(real)) *> candidate.set(Some(scope))
        _ <- probe.at(LifecycleProbe.Point.AcquireAccepted(scope, real))
      } yield real
    }

  /** A provider that does not make it into service is dead: shut it down (a composed stack reaches the real provider
    * and the fresh fallback), then release the fresh fallback's scope and the candidate now rather than at layer close.
    * With nothing owned there is nothing to discard: construction never got that far, or the provider is serving and
    * its scopes have to outlive it.
    */
  private def discardOwned(
    owned: Ref[Option[OFFeatureProvider]],
    freshScope: Ref[Option[Scope.Closeable]],
    candidate: Ref[Option[Scope.Closeable]],
    probe: LifecycleProbe
  )(cause: Cause[Any]): UIO[Unit] =
    owned
      .getAndSet(None)
      .flatMap(ZIO.foreachDiscard(_) { provider =>
        (shutDownOwned(provider) *> closeScopes(freshScope, candidate, Exit.failCause(cause)))
          .ensuring(probe.at(LifecycleProbe.Point.AcquireDiscarded))
      })
      .uninterruptible

  // The fresh fallback's scope, then the candidate's: the reverse of the order they were made in. Each closes once,
  // and the candidate closes even when a finalizer of the fresh fallback's scope dies.
  private def closeScopes(
    freshScope: Ref[Option[Scope.Closeable]],
    candidate: Ref[Option[Scope.Closeable]],
    exit: Exit[Any, Any]
  ): UIO[Unit] =
    freshScope
      .getAndSet(None)
      .flatMap(ZIO.foreachDiscard(_)(_.close(exit)))
      .ensuring(candidate.getAndSet(None).flatMap(ZIO.foreachDiscard(_)(_.close(exit))))

  /** Background construction + swap. The fiber is `forkScoped`, so an in-flight attempt is interrupted on release. A
    * terminal construction/verification/swap failure is caught, reported, and left on the fallback — nothing escapes to
    * the (already-built) layer.
    */
  private def constructAndSwitch(
    attempt: Task[OFFeatureProvider],
    fallback: URIO[Scope, OFFeatureProvider],
    compose: (OFFeatureProvider, OFFeatureProvider) => OFFeatureProvider,
    ff: FeatureFlagsLive,
    switch: ManagedProvider,
    domain: Option[String],
    state: SubscriptionRef[AcquireState],
    owned: Ref[Option[OFFeatureProvider]],
    freshScope: Ref[Option[Scope.Closeable]],
    initTimeout: Duration,
    onSwapped: UIO[Unit],
    probe: LifecycleProbe
  ): ZIO[Scope, Throwable, Unit] =
    for {
      real <- attempt
      // The fresh fallback is owned from the moment it exists: the stack holds it, or a compose that threw leaves
      // it to be shut down here. `compose` is synchronous, so a release waits for it. Its resources live in a scope of
      // its own, not the layer's, which would close them before the stack holding it is shut down; that scope closes
      // after the fallback's shutdown, here, in discardOwned, or with the candidate at layer release.
      composed <- ZIO.uninterruptibleMask { restore =>
        Scope.make
          .tap(scope => freshScope.set(Some(scope)))
          .flatMap(scope => restore(scope.extend[Any](fallback)))
          .flatMap { freshFallback =>
            ZIO
              .succeed(compose(real, freshFallback))
              .tapErrorCause(cause =>
                shutDownOwned(freshFallback) *>
                  freshScope.getAndSet(None).flatMap(ZIO.foreachDiscard(_)(_.close(Exit.failCause(cause))))
              )
              .tap(stack => owned.set(Some(stack)))
              .tap(stack => probe.at(LifecycleProbe.Point.AcquireComposed(stack)))
          }
      }
      // Initialize the composed stack ourselves, where the SDK's `setProvider` used to, bounded the same way. The
      // fallback keeps serving throughout; a shutdown of the stack is best-effort against an init still running. First
      // wait out an earlier shutdown() of anything inside it: longer than a swap does, and never refused at once, since
      // a refusal here is final.
      _ <- awaitInnerShutDown(composed, initTimeout, _ => false)
        .zipRight(ProviderRegistration.boundedInitialize(composed, ff.apiEvaluationContext, domain, initTimeout))
        .zipRight(verifyProviderState(composed))
        .tapBoth(
          _ => probe.at(LifecycleProbe.Point.AcquireStackInit(ok = false)),
          _ => probe.at(LifecycleProbe.Point.AcquireStackInit(ok = true))
        )
        .mapError(e => ProviderSwapFailed(FeatureFlagError.ProviderInitializationFailed(e)))
      switched <- ff
        .switchProvider(switch, composed)
        .tap(result => owned.set(None).when(result.isRight))
        .tap(result => probe.at(LifecycleProbe.Point.AcquireSwitched(result.isRight)))
        .uninterruptible
      // A refusal leaves the stack owned, for the caller's discard; its cause is the one the step gave.
      _ <- switched match {
        case Right(())            => ZIO.unit
        case Left(Refusal.Closed) =>
          ZIO.fail(ProviderSwapFailed(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)))
        case Left(Refusal.NotInstalled(_)) =>
          ZIO.fail(
            new IllegalStateException("provider replaced by setProvider before the acquired provider was swapped in")
          )
        case Left(other) =>
          ZIO.fail(
            ProviderSwapFailed(
              FeatureFlagError.ProviderInitializationFailed(new IllegalStateException(s"switch refused: $other"))
            )
          )
      }
      // State flips before the callback so a probe reading `AcquireStatus.get` from inside it already sees Live.
      _ <- state.set(AcquireState.Live) *> onSwapped
    } yield ()

  /** Same ordering on the failure side: Failed is observable before `onConstructionError` runs. Failed is terminal —
    * the schedule is exhausted (or the swap failed) and nothing restarts construction. The whole Cause is handled, not
    * just typed failures: a defect (say `acquire = ZIO.succeed(new Provider(...))` whose constructor throws) would
    * otherwise kill the fiber with the state stuck at Constructing and no callback — a probe waiting for the outcome
    * would hang. A defect is still re-raised after being recorded, so it keeps whatever visibility an unhandled fiber
    * defect had before; interruption (layer release) is not an outcome, and the release's finalizer takes care of what
    * is owned.
    */
  private def recordConstructionOutcome(
    cause: Cause[Throwable],
    discard: Cause[Any] => UIO[Unit],
    state: SubscriptionRef[AcquireState],
    onConstructionError: Throwable => UIO[Unit]
  ): Task[Unit] = {
    val e      = cause.squashWith(identity)
    val record =
      if (cause.isInterruptedOnly) ZIO.unit
      else
        // A finalizer that dies must not keep the failure from being recorded.
        discard(cause).catchAllCause(c => ZIO.logWarningCause("fromAcquireAsync: discarding a provider failed", c)) *>
          state.get.flatMap {
            case AcquireState.Constructing => state.set(AcquireState.Failed(e)) *> onConstructionError(e)
            case _                         => ZIO.unit // a defect in `onSwapped` must not retract Live
          }
    record *> ZIO.when(cause.isDie || cause.isInterrupted)(ZIO.refailCause(cause)).unit
  }

  /** `config.initMode` does not apply: the fallback is installed at once and the real provider always arrives later. */
  def fromAcquireAsync(
    acquire: RIO[Scope, OFFeatureProvider],
    fallback: URIO[Scope, OFFeatureProvider],
    config: FeatureFlagsConfig,
    acquireConfig: AcquireConfig
  ): URLayer[Any, FeatureFlags with FeatureFlagsAdmin with AcquireStatus] =
    fromAcquireAsync(acquire, fallback, config, acquireConfig, LifecycleProbe.none)

  /** `fromAcquireAsync`, passing the hand-off's steps, and the instance's lifecycle steps, to `probe`. */
  private[openfeature] def fromAcquireAsync(
    acquire: RIO[Scope, OFFeatureProvider],
    fallback: URIO[Scope, OFFeatureProvider],
    config: FeatureFlagsConfig,
    acquireConfig: AcquireConfig,
    probe: LifecycleProbe
  ): URLayer[Any, FeatureFlags with FeatureFlagsAdmin with AcquireStatus] = {
    val compose             = acquireConfig.compose
    val constructionRetry   = acquireConfig.constructionRetry
    val constructionTimeout = acquireConfig.constructionTimeout
    val onConstructionError = acquireConfig.onConstructionError
    val verify              = acquireConfig.verify
    val onSwapped           = acquireConfig.onSwapped
    val initTimeout         = config.initTimeout
    val maxAbandonedCalls   = config.maxAbandonedCalls
    require(maxAbandonedCalls >= 1, s"maxAbandonedCalls must be at least 1, got $maxAbandonedCalls")
    // `scopedEnvironment` rather than `scoped`: the layer emits two services, and only an explicit ZEnvironment can
    // carry an intersection.
    ZLayer.scopedEnvironment {
      for {
        // What the library must shut down and is not serving, and the scopes of the fresh fallback and of the provider
        // `acquire` returned. One finalizer releases them, registered before `build` so it runs after the fiber's
        // interrupt, the API's shutdown and any `shutdown()` of the switch still running: a serving provider stops
        // before its resources go away, and the fiber cannot swap in a provider whose resources are gone.
        owned      <- Ref.make(Option.empty[OFFeatureProvider])
        freshScope <- Ref.make(Option.empty[Scope.Closeable])
        candidate  <- Ref.make(Option.empty[Scope.Closeable])
        _          <- ZIO.addFinalizerExit { exit =>
          owned.getAndSet(None).flatMap { held =>
            (ZIO.foreachDiscard(held)(shutDownOwned) *> closeScopes(freshScope, candidate, exit))
              .ensuring(probe.at(LifecycleProbe.Point.AcquireReleaseOwned(held)))
          }
        }
        state <- SubscriptionRef.make[AcquireState](AcquireState.Constructing)
        apiOverride = apiOverrideOf(config, None)
        // Build immediately on a fresh fallback. An in-memory fallback whose init fails is a programming bug, not a
        // recoverable condition, so a failed build is a defect (`orDie`) — this is what makes the layer a `URLayer`.
        // The library owns the first fallback from the moment `fallback` returns it, and the SDK takes it over once the
        // switch is bound: a build that fails or is interrupted before that shuts it down.
        built <- ZIO.uninterruptibleMask { restore =>
          restore(fallback).flatMap { firstFallback =>
            // The one provider the SDK ever sees on this path: it delegates to the fallback until the real provider
            // is initialized, then is flipped to the composed stack. No SDK swap, so no NotReady window.
            val switch = ManagedProvider.switchable(firstFallback, probe)
            // Registered before `build`, so it runs after the API's shutdown and before the fallbacks' and the
            // candidate's scopes close.
            ZIO.addFinalizer(awaitSwitchShutDown(switch)) *> restore(
              build(
                switch,
                domain = config.domain,
                version = config.version,
                initialHooks = config.initialHooks,
                statusRef = None,
                addShutdownFinalizer = ownsApiOf(config),
                apiOverride = apiOverride,
                evaluationTimeout = evaluationTimeoutOf(config),
                initTimeout = initTimeout,
                contextSource = config.contextSource,
                fallbackLogging = config.fallbackLogging,
                maxAbandonedCalls = maxAbandonedCalls,
                probe = probe
              )
            ).onExit {
              case Exit.Success(_) => ZIO.unit
              case Exit.Failure(_) =>
                val api = apiOverride.getOrElse(OpenFeatureAPI.getInstance())
                ZIO.unless(Bound.heldByApi(api, config.domain, switch))(shutDownOwned(switch)).unit
            }.map(ff => (switch, ff))
          }
        }.orDie
        (switch, ff) = built
        attempt      = acquireAttempt(acquire, verify, constructionTimeout, owned, candidate, probe)
        // Runs once the release has interrupted the fiber below, and the fiber has ended.
        _ <- ZIO.addFinalizer(probe.at(LifecycleProbe.Point.AcquireReleaseInterrupted))
        _ <- constructAndSwitch(
          attempt.retry(constructionRetry),
          fallback,
          compose,
          ff,
          switch,
          config.domain,
          state,
          owned,
          freshScope,
          initTimeout,
          onSwapped,
          probe
        ).catchAllCause(
          recordConstructionOutcome(_, discardOwned(owned, freshScope, candidate, probe), state, onConstructionError)
        ).forkScoped
      } yield ZEnvironment[FeatureFlags](ff).add[FeatureFlagsAdmin](ff).add[AcquireStatus](AcquireStatus.fromRef(state))
    }
  }
}
