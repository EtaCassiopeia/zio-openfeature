package zio.openfeature

import zio._
import zio.stream._
import zio.openfeature.FeatureFlagError.{EvaluationError, LifecycleError, TransactionError}
import zio.openfeature.internal.{
  ApiInstances,
  ContextLevels,
  EventBridge,
  Evaluator,
  EvaluationProbe,
  FallbackLogLimiter,
  FeatureFlagsFactories,
  FeatureFlagsState,
  HookPipeline,
  HookTiers,
  InitDeadline,
  LifecycleEffect,
  LifecycleInput,
  LifecycleProbe,
  LifecycleState,
  Lock,
  Quiescence,
  Timeouts,
  Refusal,
  Bound,
  ManagedProvider,
  OrphanedProviders,
  ProviderCalls,
  ProviderName,
  ProviderNames,
  ProviderRegistration,
  TrackingConverter
}
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.internal.ProviderStatusMachine.Signal
import dev.openfeature.sdk.{
  Client => OFClient,
  FeatureProvider => OFFeatureProvider,
  EventDetails,
  EventProviderAccess,
  OpenFeatureAPI,
  ProviderEvent => JavaProviderEvent,
  ProviderState => JavaProviderState,
  ProviderStateAccess
}

final private[openfeature] class FeatureFlagsLive(
  client: OFClient,
  // The provider the instance is built with; the lifecycle record holds the installed one from then on.
  initialProvider: OFFeatureProvider,
  // AtomicReference (not Ref): the event bridge reads the name synchronously from Java SDK threads on
  // every event; a Ref would force a runtime.unsafe.run round-trip per event.
  providerNameRef: java.util.concurrent.atomic.AtomicReference[ProviderName],
  domain: Option[String],
  version: Option[String],
  state: FeatureFlagsState,
  api: OpenFeatureAPI,
  // True when this instance solely owns `api` (the sole-owner factories that also register the api-shutdown scope
  // finalizer). When false — a registry/domain client sharing an api (and possibly a provider) with sibling clients —
  // `shutdown` must NOT touch the shared api or provider; both belong to whatever owns the api's lifecycle.
  ownsApi: Boolean,
  swapLock: Semaphore,
  fallbackLogLimiter: FallbackLogLimiter,
  onReady: Option[java.util.concurrent.CountDownLatch] = None,
  evaluationTimeout: Option[Duration] = Some(FeatureFlags.DefaultEvaluationTimeout),
  // Pull-based ambient context, consulted per evaluation and per `track` in `effectiveContext`.
  contextSource: ContextSource = ContextSource.empty,
  // Bounds a hot swap's provider initialization, and its rollback re-registration, exactly as it bounds the build.
  initTimeout: Duration = FeatureFlags.DefaultInitTimeout,
  // Cap on provider calls abandoned by the evaluation timeout and still running; see `withTimeout`.
  maxAbandonedCalls: Int = FeatureFlags.DefaultMaxAbandonedCalls,
  // Previous providers a timed-out swap left registered nowhere; an owning instance shuts them down once settled.
  orphans: OrphanedProviders,
  // Named lifecycle points a test can hold a fiber at; a no-op in production.
  probe: LifecycleProbe = LifecycleProbe.none,
  // Named evaluation points a test can hold a fiber at; a no-op in production.
  evaluationProbe: EvaluationProbe = EvaluationProbe.none,
  // Arms the bound on a swap's, and a rollback's, wait for initialize(): a JDK timer in production.
  initDeadline: InitDeadline = InitDeadline.default
) extends FeatureFlags
    with FeatureFlagsAdmin {

  // The total tier's served-default breadcrumb, under this instance's `FallbackLogging` policy. Lives here, not
  // in `FeatureFlagsState`: the trait's `totalResolution` reaches state only through this hook.
  override protected def logFallback[A](
    key: String,
    resolution: FlagResolution[A],
    defect: Option[Cause[Nothing]]
  ): UIO[Unit] =
    fallbackLogLimiter.log(key, resolution, defect)

  // The collaborators this instance delegates to. It keeps lifecycle and state: construction, the provider
  // swap, shutdown and status.
  private val eventBridge = new EventBridge(client, initialProvider, providerNameRef, state, onReady, swapLock, probe)

  private val hookPipeline =
    new HookPipeline(state, providerNameRef, domain, version, fallbackLogLimiter.logHookDefect, evaluationProbe)
  private val evaluator = new Evaluator(
    client,
    state,
    contextSource,
    evaluationTimeout,
    maxAbandonedCalls,
    fallbackLogLimiter,
    hookPipeline,
    eventBridge.swapGeneration,
    eventBridge.swapInProgress,
    evaluationProbe
  )

  /** Abandoned provider calls still running — for tests. */
  private[openfeature] def abandonedCallCount: Int = evaluator.abandonedCallCount

  /** The lifecycle record as of its last step, for a test that checks the model's invariants against it. */
  private[openfeature] def lifecycleSnapshot: LifecycleState = lifecycle.snapshot

  /** The provider the SDK routes this instance's evaluations to: the one its slot binds now. */
  private[openfeature] def sdkBound: OFFeatureProvider = domain.fold(api.getProvider())(d => api.getProvider(d))

  /** Whether this instance owns its API, and the provider a failure under it marked, for a model replay. */
  private[openfeature] def replayView: (Boolean, Option[OFFeatureProvider]) = (ownsApi, failedRegistration.get())

  /** The previous providers this instance's orphan list will shut down unless the SDK does, for a model replay. */
  private[openfeature] def replayOrphans: List[OFFeatureProvider] = orphans.pendingShutdowns

  /** This instance's end state, for a test's end-state check: no abandoned call still counted; once closed or shut
    * down, the bridge detached, no orphan left, and a wrapper shut down in its cycle with its lane stopped; once shut
    * down, the status `NotReady`. On a live instance the orphans are checked only while no swap or shutdown holds the
    * lock, since one may have an orphan legitimately pending.
    */
  private[openfeature] def endState: Quiescence.Observed =
    new Quiescence.Observed {
      def label: String = s"FeatureFlags(${domain.getOrElse("default")}, '${providerNameRef.get().render}')"

      def violations: UIO[Chunk[String]] =
        providerStatus.map { status =>
          val record = lifecycle.snapshot
          FeatureFlagsLive.endStateViolations(
            record,
            status,
            abandonedCallCount,
            eventBridge.bridgeAttached,
            FeatureFlagsLive.wrappersOf(record).map { w =>
              FeatureFlagsLive.WrapperEnd(ProviderNames.of(w), w.shutDownInCycle, w.laneRunning)
            }
          )
        }
    }

  /** Set the status as a provider report would, through the lifecycle step: the testkit's `setStatus`. Fails with the
    * refusal on a shut-down or closed instance, and while a swap's gate is up. Publishes no provider event.
    */
  private[openfeature] def overrideStatus(status: ProviderStatus): IO[Refusal, Unit] =
    lifecycle.run(LifecycleInput.Override(status)).flatMap { outcome =>
      ZIO.foreachDiscard(outcome.effects) {
        case LifecycleEffect.Refuse(refusal) => ZIO.fail(refusal)
        case _                               => ZIO.unit
      }
    }

  private def lifecycle        = eventBridge.lifecycle
  private def bridgeDeregister = eventBridge.bridgeDeregister

  private def applySignal(signal: Signal): UIO[Option[ProviderStatus]] = eventBridge.applySignal(signal)

  /** The layer's scope closed, under `swapLock`: the API is torn down, so no swap may start. */
  private[openfeature] def markClosed: UIO[Unit] = lifecycle.run(LifecycleInput.ScopeClose).unit

  private val apiTornDownRef = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Whether the API was torn down with this instance on it, by this instance as its owner or by another owner. The SDK
    * leaves the API usable, so what is on it since then was built or bound by someone else, and this instance has only
    * its own orphans left to settle. Never reset.
    */
  private[openfeature] def apiTornDown: Boolean = apiTornDownRef.get()

  /** Record that an owner's teardown of this instance's API has returned, or was given up on after its timeout; see
    * [[ApiInstances.markTornDown]].
    */
  private[openfeature] def markApiTornDown(): Unit = apiTornDownRef.set(true)

  /** Whether this instance was shut down, or retired by its API's owner. A build checks it as it binds, under the API's
    * write lock, which the owner's API shutdown takes too: a binding that finds it `false` lands before that shutdown.
    */
  private[openfeature] def isShutDown: Boolean = lifecycle.snapshot.shutDown

  /** A build whose provider failed to initialize: the status is `Error`, or `Fatal`, as the provider's own error would
    * make it.
    */
  private[openfeature] def markInitFailed(fatal: Boolean): UIO[Unit] = applySignal(Signal.EventError(fatal)).unit

  private def effectiveContext(invocation: EvaluationContext): UIO[EvaluationContext] =
    evaluator.effectiveContext(invocation)

  private def toJavaContext(context: EvaluationContext): dev.openfeature.sdk.EvaluationContext =
    evaluator.toJavaContext(context)

  private[openfeature] def onReadyEvent(details: EventDetails): UIO[Unit] = eventBridge.onReadyEvent(details)

  private[openfeature] def onErrorEvent(details: EventDetails): UIO[Unit] = eventBridge.onErrorEvent(details)

  private[openfeature] def onStaleEvent(details: EventDetails): UIO[Unit] = eventBridge.onStaleEvent(details)

  private[openfeature] def onConfigurationChangedEvent(details: EventDetails): UIO[Unit] =
    eventBridge.onConfigurationChangedEvent(details)

  private[openfeature] def onSdkEvent(event: JavaProviderEvent, details: EventDetails): UIO[Unit] =
    eventBridge.onSdkEvent(event, details)

  private[openfeature] def startEventBridge: ZIO[Scope, Nothing, Unit] = eventBridge.startEventBridge

  /** Record what `provider` reads as, having initialized; only a `Pending` name of the installed provider changes. */
  private[openfeature] def recordProviderName(provider: OFFeatureProvider, name: ProviderName): UIO[Unit] =
    lifecycle.run(LifecycleInput.NameRead(provider, name)).unit

  /** Remove the bridge's SDK handlers now, rather than at scope close: a failed build must leave none behind. The
    * registry builds into its own long-lived scope, so its finalizer alone would keep a failed client's handlers.
    */
  private[openfeature] def stopEventBridge: UIO[Unit] =
    // `removeHandler` for a handler that is absent is a no-op, and this runs on a failure path whose own error must
    // win, so a throw here is logged rather than raised.
    ZIO
      .attempt(bridgeDeregister.get()())
      .catchAllCause(c => ZIO.logWarningCause("event bridge: removing handlers after a failed build failed", c))

  // The one evaluation entry point: every per-type method on the trait is defined through it.

  override def valueDetails[A: FlagType](
    key: String,
    default: A,
    ctx: EvaluationContext,
    options: EvaluationOptions
  ): IO[EvaluationError, FlagResolution[A]] =
    evaluator.evaluateWithDetails(key, default, ctx, options)

  // The total tier serves a provider's error-coded answer itself, with its variant, flag metadata and message, rather
  // than a resolution rebuilt from the typed tier's failure.
  override private[openfeature] def resolutionForTotal[A: FlagType](
    key: String,
    default: A,
    ctx: EvaluationContext,
    options: EvaluationOptions
  )(typed: => IO[EvaluationError, FlagResolution[A]]): IO[EvaluationError, FlagResolution[A]] =
    evaluator.evaluateResolution(key, default, ctx, options)

  override def setGlobalContext(ctx: EvaluationContext): UIO[Unit] =
    state.contextLevels.update(_.copy(global = ctx))

  override def globalContext: UIO[EvaluationContext] =
    state.contextLevels.get.map(_.global)

  override def setClientContext(ctx: EvaluationContext): UIO[Unit] =
    state.contextLevels.update(_.copy(client = ctx))

  override def clientContext: UIO[EvaluationContext] =
    state.contextLevels.get.map(_.client)

  override def withContext[R, E, A](ctx: EvaluationContext)(zio: ZIO[R, E, A]): ZIO[R, E, A] =
    state.fiberContextRef.get.flatMap { current =>
      state.fiberContextRef.locally(current.merge(ctx))(zio)
    }

  override def transactionEither[R, E, A](
    overrides: Map[String, Any],
    context: EvaluationContext,
    cacheEvaluations: Boolean,
    nested: NestedPolicy
  )(zio: ZIO[R, E, A]): ZIO[R, Either[E, TransactionError], TransactionResult[A]] =
    // Errors are tagged at their source: `Left` is the caller's own `E` from `zio`, `Right` is a transaction-machinery
    // error. This is the only place the two can be told apart — once merged into a single channel (as `transaction`
    // does on Scala 3) an `E` that happens to equal a `TransactionError` is indistinguishable from a machinery error.
    state.openTransaction.flatMap {
      case Some(enclosing) =>
        nested match {
          case NestedPolicy.Fail =>
            ZIO.fail(Right(FeatureFlagError.NestedTransactionNotAllowed): Either[E, TransactionError])
          case NestedPolicy.Reuse =>
            // No new state and no `locally`: the body runs under the enclosing state as-is, which is what makes the
            // inner `overrides`/`context`/`cacheEvaluations` genuinely ignored rather than half-applied. The result
            // is the enclosing transaction as of the body's completion — the inner call opened nothing of its own.
            zio.mapError(Left(_): Either[E, TransactionError]).flatMap(enclosing.toResult)
        }
      case None =>
        // Not nested: `nested` is irrelevant and this is exactly the plain, non-nested path.
        for {
          txState <- TransactionState.make(overrides, context, cacheEvaluations)
          result  <- state.transactionRef
            .locally(Some(txState))(zio)
            .ensuring(txState.close)
            .mapError(Left(_): Either[E, TransactionError])
          txResult <- txState.toResult(result)
        } yield txResult
    }

  override def inTransaction: UIO[Boolean] =
    state.openTransaction.map(_.isDefined)

  override def currentEvaluatedFlags: UIO[Map[String, zio.openfeature.FlagEvaluation[_]]] =
    transactionEvaluations.map {
      case Some(flags) => flags
      case None        => Map.empty
    }

  // One read of the transaction: it can end between two.
  override def transactionEvaluations: UIO[Option[Map[String, zio.openfeature.FlagEvaluation[_]]]] =
    state.transactionRef.get.flatMap {
      case Some(ts) => ts.openEvaluations
      case None     => Exit.succeed(None)
    }

  override def events: ZStream[Any, Nothing, ProviderEvent] =
    ZStream.fromHub(state.eventHub)

  override def subscribeEvents: ZIO[Scope, Nothing, ZStream[Any, Nothing, ProviderEvent]] =
    ZStream.fromHubScoped(state.eventHub)

  override def providerStatus: UIO[ProviderStatus] =
    state.statusRef.get

  /** A failed swap whose registration threw before the SDK bound the new provider (an `attach` or a global registration
    * refused it, or `register` did because another registration's `initialize()` of it has started) changed nothing in
    * the SDK: nothing is re-registered, and the previous provider keeps the state the SDK has for it. The status goes
    * back to `before`, its value before the swap, with no readiness recorded; the SDK's state for the slot is applied
    * after the gate drops, as an event (`reconcileRegistration`). A provider still initializing therefore keeps
    * NotReady (an async build) or Error (a timed-out swap's provider) with the init watchdog armed. True when that was
    * the case and it is handled.
    */
  private def failedBeforeBinding(
    oldProvider: OFFeatureProvider,
    oldName: ProviderName,
    before: ProviderStatus
  ): UIO[Boolean] =
    ZIO.attemptBlocking(domain.fold(api.getProvider())(d => api.getProvider(d))).orDie.flatMap { bound =>
      if (!(bound eq oldProvider)) ZIO.succeed(false)
      else
        lifecycle.run(LifecycleInput.Reinstall(oldProvider, oldName)) *>
          applySignal(Signal.SwapFailed) *>
          probe.at(Point.SwapRollback) *>
          applySignal(Signal.RollbackUnbound(before)).as(true)
    }

  /** Re-register `oldProvider` with the SDK iff the failed swap left the SDK routing to `newProvider`, returning that
    * registration, whose initialization the caller waits on.
    *
    * The Java SDK binds the new provider's state manager into the domain/default slot before calling its `initialize()`
    * and does not revert that binding when init throws, so after a failed swap the SDK client still routes evaluations
    * to the failed provider while our refs have already rolled back to the old one. Re-registering the old provider
    * reconciles the two — and, on success, triggers the SDK's own `shutDownOld` of the failed provider.
    *
    * Caveat: re-registration starts a fresh state manager for the old provider, so the SDK calls its `initialize()`
    * again (an Optimizely poller restarts, an OFREP client re-fetches, ...) — unless the old provider is still bound to
    * another domain of a shared API, whose READY manager is reused and skips re-init. An event the old provider reports
    * meanwhile does not skip it: the wrapper holds its events until that `initialize()` has entered. A state it
    * reported before the re-registration, still on its way to the SDK, is dropped: the re-initialization supersedes it.
    * It is never called for an old provider whose `initialize()` has not returned, or has not started yet on the SDK's
    * executor (a timed-out swap's, or the async build's): that would run two of its `initialize()` calls at once. It
    * refuses one whose `shutdown()` is still running after `SdkShutDownWait` (the async build's init watchdog shuts the
    * provider down while it stays bound): initialized again, it would be closed when that call returns, while serving.
    */
  private def restoreSdkRegistration(
    oldProvider: Bound,
    newProvider: Bound
  ): Task[Option[ProviderRegistration.Registration]] =
    ZIO.attemptBlocking(domain.fold(api.getProvider())(d => api.getProvider(d))).flatMap { bound =>
      // A concurrent sibling swap (shared-api topology) won the slot: leave it alone and report no restore, so status
      // stays Error rather than us fighting the winner. The refs stay rolled back to oldProvider — a benign skew in
      // this rare topology, deliberately not reconciled here.
      if (bound ne newProvider.sdk) ZIO.none
      else {
        // A failed swap leaves the old provider attached to its evicted registration. The library's wrapper is reset
        // by the binding (ProviderStateAccess.bindReclaiming); a provider of the user's, bound as it is, is reset here,
        // and only on the SDK's "already attached" refusal: any other failure propagates.
        awaitShutDownReturned(oldProvider) *>
          refuseIfShutDownUndecided(oldProvider) *>
          ProviderRegistration
            .register(api, domain, oldProvider, reclaimForeign = true, claimant = this, replacing = newProvider.managed)
            .tap(_ => probe.at(Point.RollbackBind))
            .asSome
      }
    }

  // A sibling slot's swap moved off the provider while this slot held it, moments ago: the SDK may still be deciding to
  // shut its old registration down, and will if nothing holds it. Bound again now, it would be closed once serving.
  private def refuseIfShutDownUndecided(provider: Bound): Task[Unit] =
    ZIO.foreachDiscard(provider.managed) { m =>
      ZIO
        .attemptBlocking(
          m.sdkShutDownUndecided(OrphanedProviders.SdkShutDownWait) &&
            !ProviderStateAccess.boundIn(api, null, m) && !ApiInstances.boundInAnySlot(api, m)
        )
        .flatMap(undecided => ZIO.when(undecided)(ZIO.fail(new ProviderRegistration.ShutdownUndecided(m))))
    }

  // The wait swaps and builds make for a `shutdown()` of the provider still running, bounded, then refused if it runs on.
  private def awaitShutDownReturned(provider: Bound): Task[Unit] =
    ZIO.foreachDiscard(provider.managed.filter(_.shutDownRunning)) { m =>
      m.awaitShutDownReturned(OrphanedProviders.SdkShutDownWait) *>
        ZIO.when(m.shutDownRunning)(ZIO.fail(ManagedProvider.stillShuttingDown(m)))
    }

  /** A failed swap's rollback: register `oldProvider` again and wait for it.
    *
    * It returned: the SDK shuts the failed provider down, unless another slot holds it (`decideFailedSwap`). It did not
    * return in time, or a sibling swap on a shared API took the slot first: that call still holds the failed provider,
    * which the SDK shuts down once it returns, so shutting it down here too would use up the wait a later swap makes
    * for that shutdown. An instance that owns its API watches the call instead, for when it throws or never finishes;
    * one that shares its API leaves the provider to the SDK, as it leaves a timed-out swap's, so if the call then
    * throws nothing shuts it down. It threw after binding: the failed provider is unbound and no SDK shutdown is
    * coming, so it is shut down here. The registration was refused before it bound, the previous provider's
    * `shutdown()` was still running after the bounded wait, or a sibling slot's swap had moved off the previous
    * provider within `SdkShutDownWait` while no slot holds it (the SDK may still shut it down): the slot keeps the
    * failed provider, which is installed again (`refused`), and the previous provider is released (`releasePrevious`).
    */
  private def rollBack(oldProvider: Bound, oldName: String, incoming: Bound, incomingName: ProviderName): UIO[Unit] = {
    val newName = incomingName.render
    // Losing the slot to a sibling swap ends the wait, not the call: the SDK still shuts the failed provider down when it
    // returns. An instance that owns its API has no sibling: for it a lost slot means the API is going down, the call
    // may never run, and nothing is left to wait for.
    def stillHolds(e: Throwable) = e match {
      case _: java.util.concurrent.TimeoutException       => true
      case _: ProviderRegistration.RegistrationSuperseded => !ownsApi
      case _                                              => false
    }
    def failed(e: Throwable, what: String) =
      ZIO.logErrorCause(s"setProvider rollback: $what; status remains Error", Cause.fail(e))
    def unrestored(e: Throwable) =
      failed(
        e,
        s"failed to re-register previous provider '$oldName'; evaluations may still route to the failed provider " +
          "until a later setProvider succeeds"
      ) *> cleanupUnboundFailedProvider(incoming) *>
        // No slot holds the previous provider now, and the SDK shuts it down only if the failed one initialized: an
        // instance that shares its API leaves it to the API's owner.
        ZIO.succeed(if (!ownsApi) oldProvider.managed.foreach(ApiInstances.leaveBehind(api, _)))

    // Refused before it bound: the slot still binds the failed provider. The instance installs that one again, so the
    // refs and the SDK's routing agree and a later swap or the close shuts it down, and releases the previous one,
    // which no slot of this instance holds now.
    def refused(e: Throwable) =
      ZIO.suspendSucceed {
        if (!slotHolds(incoming.sdk)) unrestored(e)
        else
          failed(
            e,
            s"failed to re-register previous provider '$oldName'; the failed provider '$newName' stays installed " +
              "until a later setProvider succeeds"
          ) *> probe.at(Point.RollbackRefused) *>
            lifecycle.run(LifecycleInput.Reinstall(incoming.sdk, incomingName)) *>
            ZIO.succeed(failedRegistration.set(None)) *> releasePrevious(oldProvider, e)
      }

    restoreSdkRegistration(oldProvider, incoming).foldZIO(
      refused,
      {
        case Some(restored) =>
          restored
            .settle(initTimeout, initDeadline)
            .foldZIO(
              {
                case e if stillHolds(e) =>
                  replacedBy(restored, incoming) *>
                    ZIO.when(incoming.managed.isDefined)(recordOrphan(incoming, newName, oldName, Some(restored))) *>
                    failed(
                      e,
                      s"previous provider '$oldName' did not settle in its slot within $initTimeout; it holds the " +
                        s"failed provider '$newName', which is shut down once it settles"
                    )
                case e => unrestored(e)
              },
              settled =>
                lifecycle.run(LifecycleInput.Replaced(restored, incoming)) *>
                  applySignal(Signal.RollbackSucceeded(settled)).unit
            )
        // A concurrent sibling swap already won the slot (see restoreSdkRegistration): leave status Error and log a
        // breadcrumb, don't fight the winner.
        // No slot of this instance holds the previous provider then either: one that shares its API leaves it to the
        // API's owner, as when the re-registration fails.
        case None =>
          ZIO.logInfo(
            "setProvider rollback: slot no longer bound to the failed provider (concurrent swap?); " +
              s"leaving status Error for '$oldName'"
          ) *> ZIO.succeed(if (!ownsApi) oldProvider.managed.foreach(ApiInstances.leaveBehind(api, _)))
      }
    )
  }

  /** The previous provider of a rollback refused before it bound: an instance that owns its API shuts the library's
    * wrapper down itself, bounded, unless a slot it can see still holds it; one that shares its API leaves it to the
    * API's owner. A provider of the user's is theirs and the SDK's. A refusal that names another registration of it
    * leaves it to that one, and the owner does not shut it down: the SDK's queued shutdown of it, an initialize() of it
    * still running, or a domain-scoped binding of it under another domain, whose slot the API's shutdown reaches.
    */
  private def releasePrevious(oldProvider: Bound, refusal: Throwable): UIO[Unit] =
    oldProvider.managed match {
      case None                      => ZIO.unit
      case Some(wrapper) if !ownsApi => ZIO.succeed(ApiInstances.leaveBehind(api, wrapper))
      case Some(wrapper)
          if heldElsewhere(refusal) || slotHolds(wrapper) || ProviderStateAccess.boundIn(api, null, wrapper) ||
            ApiInstances.boundInAnySlot(api, wrapper) =>
        ZIO.unit
      case Some(wrapper) =>
        ProviderRegistration.boundedProviderShutdown(wrapper, "setProvider (rollback refused)") *>
          ZIO
            .attemptBlocking {
              EventProviderAccess.deregisterGlobalProvider(api, wrapper)
              EventProviderAccess.detach(wrapper)
            }
            .tapErrorCause(c =>
              ZIO.logWarningCause("setProvider (rollback refused): deregistering its events failed", c)
            )
            .ignore
    }

  private def heldElsewhere(refusal: Throwable): Boolean = refusal match {
    case _: ProviderRegistration.ShutdownQueued | _: ProviderRegistration.StillInitializing => true
    case _: IllegalArgumentException                                                        => true
    case _                                                                                  => false
  }

  private def failedOnRollback(incoming: Bound): UIO[Boolean] =
    shutDownFailedRegistration(
      incoming,
      "setProvider (rollback)",
      ProviderRegistration.failedProviderShutdownTimeout(initTimeout)
    )

  /** Best-effort teardown of the failed new provider when rollback itself failed and left it unbound. On a successful
    * rollback the SDK's `shutDownOld` or `decideFailedSwap` does this, and a rollback that timed out leaves it to that
    * call too; this covers only the rollback-failure path. If the failed provider is somehow still bound, do nothing.
    * The provider is released from the API only when it is shut down here: otherwise another instance is still using
    * it.
    */
  private def cleanupUnboundFailedProvider(incoming: Bound): UIO[Unit] =
    ZIO
      .attemptBlocking(domain.fold(api.getProvider())(d => api.getProvider(d)))
      .flatMap { bound =>
        ZIO.when(bound ne incoming.sdk)(failedOnRollback(incoming).flatMap { shutDown =>
          ZIO.when(shutDown)(
            // Detached as well, as OrphanedProviders and ApiInstances.releaseLeftBehind do: nothing binds it again
            // otherwise, and a later binding of it would find it still attached.
            ZIO
              .attemptBlocking {
                EventProviderAccess.deregisterGlobalProvider(api, incoming.sdk)
                EventProviderAccess.detach(incoming.sdk)
              }
              .tapErrorCause(c =>
                ZIO.logWarningCause("setProvider (rollback failed): deregistering its events failed", c)
              )
              .ignore
          )
        })
      }
      .unit
      // Log if even the best-effort teardown's own precondition read fails, so a leaked provider/thread from this
      // doubly-rare path leaves a breadcrumb instead of vanishing silently.
      .tapErrorCause(c => ZIO.logWarningCause("cleanupUnboundFailedProvider: best-effort teardown failed", c))
      .ignore

  // The registration that failed under this instance, until the next swap starts. Set before a failure looks at its
  // siblings, so of two instances failing together at least one sees the other out and does the shutdown.
  private val failedRegistration = new java.util.concurrent.atomic.AtomicReference[Option[OFFeatureProvider]](None)

  /** Whether this instance is live, has not failed on `provider`, and its slot holds it. A domain not bound yet reads
    * the default slot, as the SDK resolves it.
    */
  private[openfeature] def serves(provider: OFFeatureProvider): Boolean = {
    val record = lifecycle.snapshot
    !record.closed && !record.shutDown && !failedRegistration.get().exists(_ eq provider) && slotHolds(provider)
  }

  /** Whether a registration of this instance that replaced `provider` is still initializing, so the SDK's shutdown of
    * `provider` is queued: a swap's or rollback's, or a timed-out one's not yet settled, of the library's wrapper or of
    * a provider the user registered. Only until that `initialize()` returns: the SDK runs the shutdown after that, and
    * for the library's wrapper its owed mark covers the gap ([[ApiInstances.shutdownQueued]]).
    */
  private[openfeature] def queuesShutdownOf(provider: OFFeatureProvider): Boolean = {
    val record = lifecycle.snapshot
    record.replaced.exists { case (holder, previous) => (previous eq provider) && holder.initializing } ||
    record.orphans.exists(_._1 eq provider) ||
    foreignReplaced.get().exists { case (holder, previous) => (previous eq provider) && holder.initializing }
  }

  // The user's providers a timed-out swap or rollback of this instance replaced, each with the registration still
  // initializing whose return makes the SDK shut it down. The lifecycle record keeps only the library's wrappers.
  private val foreignReplaced =
    new java.util.concurrent.atomic.AtomicReference[List[(ProviderRegistration.Registration, OFFeatureProvider)]](Nil)

  /** `holder`, still initializing, replaced `previous`: the SDK shuts `previous` down once that call returns. */
  private def replacedBy(holder: ProviderRegistration.Registration, previous: Bound): UIO[Unit] =
    lifecycle.run(LifecycleInput.Replaced(holder, previous)) *> ZIO.succeed(previous match {
      case Bound.Foreign(provider) =>
        foreignReplaced.updateAndGet(entries => (holder -> provider) :: entries.filter(_._1.initializing)): Unit
      case Bound.Managed(_) => ()
    })

  /** Whether this instance's slot holds `provider`, whatever state the instance is in. */
  private[openfeature] def slotHolds(provider: OFFeatureProvider): Boolean =
    ProviderStateAccess.boundIn(api, domain.orNull, provider)

  /** Shut down a registration that failed under this instance, when that is the library's to do: a wrapper it
    * registered and no other live instance is bound to. A provider the user registered with the API is theirs and the
    * SDK's, and a wrapper a sibling is bound to is the sibling's too; either stays in its slot until the slot lets go
    * of it or the API shuts down.
    */
  private[openfeature] def shutDownFailedRegistration(
    registration: Bound,
    label: String,
    timeout: Duration = ProviderRegistration.DefaultShutdownTimeout
  ): UIO[Boolean] = decideFailedShutdown(registration, label, timeout, sparedWhileSlotted = false)

  // With `sparedWhileSlotted`, a wrapper any slot still holds is left as well: that slot keeps it for its own retry,
  // and the SDK or the API's shutdown reaches it later.
  private def decideFailedShutdown(
    registration: Bound,
    label: String,
    timeout: Duration,
    sparedWhileSlotted: Boolean
  ): UIO[Boolean] =
    markFailed(registration.sdk) *> ZIO.suspendSucceed {
      // A provider's metadata may throw, and this runs on a path already reporting a failure.
      def nameOf(provider: OFFeatureProvider): UIO[String] =
        ZIO.attempt(ProviderNames.of(provider)).orElseSucceed(FeatureFlags.UnknownProviderName)
      // The siblings are read and the decision recorded as one step, before acting on it.
      val decide = probe.step(ZIO.succeed(registration match {
        case Bound.Foreign(_)                                                         => false
        case Bound.Managed(wrapper) if ApiInstances.heldByAnother(api, this, wrapper) => false
        case Bound.Managed(wrapper)
            if sparedWhileSlotted &&
              (ProviderStateAccess.boundIn(api, null, wrapper) || ApiInstances.boundInAnySlot(api, wrapper)) =>
          false
        case Bound.Managed(_) => true
      }))(shut => Point.FailDecided(registration.sdk, shut))
      decide.flatMap { shut =>
        registration match {
          case Bound.Foreign(provider) =>
            nameOf(provider)
              .flatMap(name =>
                ZIO.logWarning(
                  s"$label: leaving provider '$name' running: it is registered with the API outside this instance, " +
                    "so its shutdown is the SDK's, when its slot lets go of it or the API shuts down"
                )
              )
              .as(false)
          case Bound.Managed(wrapper) if !shut =>
            nameOf(wrapper)
              .flatMap(name => ZIO.logDebug(s"$label: another instance or slot holds '$name'; leaving it"))
              .as(false)
          case Bound.Managed(wrapper) =>
            ProviderRegistration.boundedProviderShutdown(wrapper, label, timeout).as(true)
        }
      }
    }

  // Marks this instance failed on `provider` for its siblings, and records it as one step with the mark.
  private def markFailed(provider: OFFeatureProvider): UIO[Unit] =
    probe.step(ZIO.succeed(failedRegistration.set(Some(provider))))(_ => Point.FailedRegistration(provider))

  /** Release the registration this instance was built with, whose initialization failed, once its caller knows nothing
    * else will: the async build hands the instance out before its provider is ready, so the build's own failure path
    * never runs. As there, the bridge's handlers are removed first, and `shutDownFailedRegistration` decides what to
    * leave alone. It releases a provider a registry retry replaced, so it leaves that provider while any slot still
    * holds it, as the SDK's `shutDownOld` does.
    */
  private[openfeature] def shutDownFailedBuild(label: String, timeout: Duration): UIO[Boolean] =
    stopEventBridge *>
      decideFailedShutdown(Bound.ofRegistered(initialProvider), label, timeout, sparedWhileSlotted = true)

  /** Async-init watchdog escalation. Only when the machine actually transitions (the provider never became usable — the
    * `everReady` gate) does it publish a terminal Error event with code PROVIDER_FATAL, release the onReady latch, and
    * shut the provider down if that is the library's to do, in that order: a provider stuck in `initialize()` often
    * cannot shut down either, and the event and the latch must not wait on it. A provider that was ever Ready is left
    * running, and so is one that has initialized: a chain that came up in `ERROR` recovers with its member. Not one
    * that this instance's slot still waits for: a provider that had initialized before, for another instance, and hangs
    * now.
    */
  private[openfeature] def escalateInitTimeout(provider: OFFeatureProvider, initTimeout: Duration): UIO[Unit] = {
    // Both: another API's slot may run the call, and this slot reads NOT_READY a moment longer than its own runs.
    def slotWaits(wrapper: ManagedProvider): Boolean =
      wrapper.initUnfinished && scala.util.Try(client.getProviderState).toOption.contains(JavaProviderState.NOT_READY)
    ZIO
      .unless(ManagedProvider.existing(provider).exists(w => w.initializedInCycle && !slotWaits(w)))(
        probe.at(Point.ApplySignal(Signal.InitTimeout)) *>
          lifecycle.run(LifecycleInput.WatchdogFired(provider, initTimeout)).flatMap(o => runEffects(o.effects))
      )
      .unit
  }

  /** Run what a lifecycle step asked for, after the step, outside its lock. */
  private def runEffects(effects: Chunk[LifecycleEffect]): UIO[Unit] =
    ZIO.foreachDiscard(effects) {
      case LifecycleEffect.Refuse(_) | LifecycleEffect.AwaitSdkShutDown(_) => ZIO.unit
      case LifecycleEffect.EscalateInitTimeout(provider, initTimeout)      =>
        val msg = s"Provider initialization exceeded $initTimeout"
        state.eventHub
          .publish(
            ProviderEvent.Error(
              new java.util.concurrent.TimeoutException(msg),
              ProviderMetadata(providerNameRef.get().render),
              Some(ErrorCode.ProviderFatal),
              Some(msg)
            )
          )
          .unit *>
          ZIO.succeed(onReady.foreach(_.countDown())) *>
          // The instance holds the wrapper of each provider it registered.
          shutDownFailedRegistration(Bound.ofRegistered(provider), "init watchdog")
    }

  /** Seed the initial status once the sync build has verified the provider, recording ever-readiness for the machine.
    *
    * The seed is the SDK's state for this instance's slot, as every event's status is (`verified`, the provider's own
    * state, only when the slot reads neither READY nor STALE), and it applies only while the status is still the
    * initial `NotReady`. The bridge is attached before the provider initializes, so an event it has applied already
    * read the slot at least as late. A provider that reports STALE from inside `initialize()` races the SDK's own READY
    * when `initialize()` returns, and the slot keeps whichever lands last; the provider's own state can disagree with
    * it, and seeding that over an applied event would leave the status disagreeing with the SDK for good. An instance
    * the API's owner retired while its build waited is not seeded: it keeps the `NotReady` of a shut-down instance.
    */
  private[openfeature] def seedStatus(verified: ProviderStatus): UIO[Unit] =
    ZIO
      .attempt(client.getProviderState)
      .map {
        case JavaProviderState.READY => ProviderStatus.Ready
        case JavaProviderState.STALE => ProviderStatus.Stale
        case _                       => verified
      }
      .catchAllCause(c =>
        ZIO.logWarningCause("build: could not read the SDK state; seeding the provider's own", c).as(verified)
      )
      .flatMap { seed =>
        lifecycle.run(LifecycleInput.Seed(seed)).unit
      }

  /** Every status transition, current first. Test observability only: lets a spec prove a status was never entered. */
  private[openfeature] def statusChanges: ZStream[Any, Nothing, ProviderStatus] = state.statusRef.changes

  override def awaitReady(within: Duration): UIO[ProviderStatus] =
    // `.changes` emits the current status first (so an already-Ready provider returns immediately) then every
    // subsequent transition — no polling. `runHead` completes on the first evaluable-or-Fatal status. On timeout
    // (`None`) or an exhausted stream we return the then-current status, so every path yields a real status.
    // A shut-down instance never becomes evaluable again, so ShuttingDown and the terminal NotReady stop the wait too
    // — otherwise `awaitReady()` on a shut-down instance would wait forever.
    Timeouts
      .within(
        state.statusRef.changes
          .filter(s =>
            s.canEvaluate || s == ProviderStatus.Fatal || s == ProviderStatus.ShuttingDown || lifecycle.snapshot.shutDown
          )
          .runHead,
        within
      )
      .flatMap {
        case Some(Some(status)) => ZIO.succeed(status)
        case _                  => state.statusRef.get
      }

  override def providerMetadata: UIO[ProviderMetadata] =
    ZIO.succeed(ProviderMetadata(providerNameRef.get().render))

  override def clientMetadata: UIO[ClientMetadata] =
    ZIO.succeed(ClientMetadata(domain, version))

  override def onProviderReady(handler: ProviderMetadata => UIO[Unit]): UIO[UIO[Unit]] =
    eventBridge.onProviderReady(handler)

  override def onProviderError(handler: (Throwable, ProviderMetadata) => UIO[Unit]): UIO[UIO[Unit]] =
    eventBridge.onProviderError(handler)

  override def onProviderStale(handler: (String, ProviderMetadata) => UIO[Unit]): UIO[UIO[Unit]] =
    eventBridge.onProviderStale(handler)

  override def onConfigurationChanged(handler: (Set[String], ProviderMetadata) => UIO[Unit]): UIO[UIO[Unit]] =
    eventBridge.onConfigurationChanged(handler)

  override def on(eventType: ProviderEventType, handler: ProviderEvent => UIO[Unit]): UIO[UIO[Unit]] =
    eventBridge.on(eventType, handler)

  override def addHook(hook: FeatureHook): UIO[Unit] =
    state.hookTiers.update(t => t.copy(client = t.client :+ hook))

  override def addHooks(hooks: List[FeatureHook]): UIO[Unit] =
    state.hookTiers.update(t => t.copy(client = t.client ++ hooks))

  override def clearHooks: UIO[Unit] =
    state.hookTiers.update(_.copy(client = Nil))

  override def hooks: UIO[List[FeatureHook]] =
    state.hookTiers.get.map(_.client)

  override def addZioApiHook(hook: FeatureHook): UIO[Unit] =
    state.hookTiers.update(t => t.copy(api = t.api :+ hook))

  override def addZioApiHooks(hooks: List[FeatureHook]): UIO[Unit] =
    state.hookTiers.update(t => t.copy(api = t.api ++ hooks))

  override def clearZioApiHooks: UIO[Unit] =
    state.hookTiers.update(_.copy(api = Nil))

  override def zioApiHooks: UIO[List[FeatureHook]] =
    state.hookTiers.get.map(_.api)

  override def addApiHook(hook: dev.openfeature.sdk.Hook[_]): UIO[Unit] =
    ZIO.succeed(api.addHooks(hook))

  override def clearApiHooks: UIO[Unit] =
    ZIO.succeed(api.clearHooks()) <*
      ZIO
        .logWarning(
          "clearApiHooks called from a Shared instance; API-level hooks of every sibling client were cleared"
        )
        .when(!ownsApi)
        .unit

  // Provider hot-swap

  // Note: we reuse the existing `client` object because the Java SDK's Client
  // delegates to the provider registered with the API at evaluation time,
  // not the provider that was active when the client was created.
  override def setProvider(newProvider: OFFeatureProvider): IO[LifecycleError, Unit] =
    swapLock.withPermit(
      refuseSwap(newProvider) *> wrap(newProvider).flatMap { incoming =>
        ZIO.ifZIO(slotHolds(incoming))(skipSwap(newProvider), runSwap(incoming, newProvider))
      }
    )

  /** Whether the slot already binds `incoming` the way the SDK matches a provider it holds (identity for a
    * domain-scoped provider, `equals` otherwise). The SDK then reuses that registration: no `initialize()`, no
    * shutdown, nothing changes, so a swap would only flap the status and fail evaluations while it waits. Read from the
    * SDK, not from the record, so an instance whose shared slot a sibling rebound still reclaims it.
    */
  private def slotHolds(incoming: Bound): UIO[Boolean] =
    ZIO.succeed(Bound.alreadyBound(domain.fold(api.getProvider())(d => api.getProvider(d)), incoming))

  private def skipSwap(newProvider: OFFeatureProvider): UIO[Unit] =
    probe.at(Point.SwapSkipped) *>
      ZIO.attempt(ProviderNames.of(newProvider)).orElseSucceed(FeatureFlags.UnknownProviderName).flatMap { name =>
        ZIO.logDebug(s"setProvider: '$name' is already the bound provider; nothing to change")
      }

  /** A swap off the provider the SDK binds in this slot claims it for the swap's length, and is refused, before
    * anything changes, while the SDK has a shutdown of it queued: another instance's swap in flight is moving off it,
    * or a registration that replaced it is still initializing. The SDK keys that shutdown by the provider's state
    * manager and runs it once the replacing provider initializes: a second swap off it would queue another (a raw
    * provider has no wrapper to absorb it), and a rollback binding it again under a new manager would be shut down
    * while it serves. A swap to a provider another swap is moving off, held by no slot, is refused the same way, and
    * again under the API's lock as it binds ([[ProviderRegistration.bind]]).
    */
  private def runSwap(incoming: Bound, newProvider: OFFeatureProvider): IO[LifecycleError, Unit] =
    // The claim and its release are one step: an interrupt between them would leave the claim for good. The swap
    // itself is uninterruptible anyway.
    ZIO.uninterruptible(ZIO.suspendSucceed {
      val off                                                = sdkBound
      val release                                            = ZIO.succeed(ApiInstances.releaseSwapOff(api, this, off))
      def refuse(error: ProviderRegistration.ShutdownQueued) =
        ZIO.fail(FeatureFlagError.ProviderInitializationFailed(error))
      ProviderRegistration.unheldWithShutdownQueued(api, incoming.sdk, this) match {
        case Some(error)                                                => refuse(error)
        case None if !ApiInstances.claimSwapOff(api, this, domain, off) =>
          refuse(ProviderRegistration.ShutdownQueued.swapOff(off))
        // Checked once claimed: a sibling's timed-out swap records the shutdown it left queued before it drops its claim.
        case None if ApiInstances.shutdownQueued(api, off) =>
          release *> refuse(ProviderRegistration.ShutdownQueued.swapOff(off))
        case None => swapClaimed(incoming, newProvider).ensuring(release)
      }
    })

  private def swapClaimed(incoming: Bound, newProvider: OFFeatureProvider): IO[LifecycleError, Unit] = {
    val swap = for {
      _ <- probe.at(Point.SwapStart(newProvider))
      // Read before `initialize()`, as the build reads it: a wrapper around a MultiProvider, which has no metadata
      // until it has initialized, may throw. The name is read again once the provider has initialized.
      incomingName <- ZIO.attempt(ProviderNames.beforeInit(newProvider)).orElseSucceed(ProviderName.Pending)
      newName = incomingName.render
      _ <- probe.at(Point.ApplySignal(Signal.SwapStarted))
      // One step, before the SDK changes: the gate goes up before the NotReady transition, so no bridge event (a
      // queued READY from the OLD provider) drives the status mid-swap; the generation moves, so an evaluation that
      // read the old one and then reaches the new provider does not trust its answer; and the new provider is
      // installed under its name, which the bridge's identity guard and the PROVIDER_READY of its initialization
      // read. The previous provider and status are kept for the rollback.
      _       <- ZIO.succeed(failedRegistration.set(None))
      started <- lifecycle.runWith(st =>
        (LifecycleInput.SwapStart(incoming.sdk, incomingName), (st.installed, st.name, st.status))
      )
      ((previous, previousName, before), _) = started
      oldName                               = previousName.render
      // The instance holds the wrapper of each provider it registered.
      oldProvider = Bound.ofRegistered(previous)
      // 3. Register the new provider's wrapper with the Java SDK (which shuts the old one down once the new one has
      //    initialized), and await its initialization, bounded by initTimeout. Non-blocking registration plus a
      //    bounded wait: `setProviderAndWait` would hold the SDK's API write lock across `initialize()`, so a
      //    hanging provider would wedge this swap, the rollback below and `api.shutdown()`.
      _            <- probe.at(Point.SwapBind)
      registration <- ProviderRegistration
        .register(
          api,
          domain,
          incoming,
          shareInFlight = false,
          claimant = this,
          replacing = oldProvider.managed.filter(_ ne incoming.sdk)
        )
        .tap(_ => probe.at(Point.SdkBind))
        .either
      settled <- ZIO
        .fromEither(registration)
        .flatMap(_.settle(initTimeout, initDeadline))
        .mapError(e => FeatureFlagError.ProviderInitializationFailed(e))
        .tapError {
          // A timed-out swap is NOT rolled back. The new provider's `initialize()` is still running on the SDK's
          // executor, and if it completes later the SDK shuts down the provider that slot held before it — via that
          // provider's original state manager, which a re-registration would not reuse. Re-registering the old
          // instance now would therefore get it shut down and detached under us while we report Ready. Leave the
          // new provider bound (refs keep pointing at it) with status Error: a late READY recovers to Ready through
          // the event bridge, and a later setProvider works because no API lock is held.
          case FeatureFlagError.ProviderInitializationFailed(_: java.util.concurrent.TimeoutException) =>
            probe.at(Point.SwapTimeout) *>
              applySignal(Signal.SwapFailed) *>
              ZIO.logWarning(
                s"setProvider: '$newName' did not finish initializing within $initTimeout; status is Error and the " +
                  s"previous provider '$oldName' was not restored (it is shut down once '$newName' settles)"
              ) *>
              ZIO.foreachDiscard(registration.toOption)(replacedBy(_, oldProvider)) *>
              recordOrphan(oldProvider, oldName, newName, registration.toOption)
          case failure =>
            ZIO.when(registration.isRight && !wasSuperseded(failure))(
              markFailed(incoming.sdk)
            ) *>
              failedBeforeBinding(oldProvider.sdk, previousName, before).flatMap { handled =>
                if (handled) ZIO.unit
                else if (oldProvider.initializing)
                  // The previous provider was installed by a timed-out swap and its initialize() is still running.
                  // It never served, and registering it again would call initialize() on it a second time while the
                  // first call runs. Nothing to roll back to: the failed provider stays bound with status Error, and
                  // the previous provider is the one it replaced, shut down as such.
                  applySignal(Signal.SwapFailed) *>
                    ZIO.logWarning(
                      s"setProvider: '$newName' failed to initialize while '$oldName' is still initializing; " +
                        s"'$oldName' is not initialized again and is shut down; " +
                        "status is Error until a later setProvider succeeds"
                    ) *>
                    recordOrphan(oldProvider, oldName, newName, registration.toOption)
                else {
                  // Roll back refs FIRST so the identity guard again reflects the previous provider and record the
                  // failure via the machine, THEN reconcile the SDK client routing: the SDK binds the new provider
                  // before init and does not revert on a failed init, so evaluations would keep hitting the failed
                  // provider while our refs point back at the old one. Re-registering the old provider restores
                  // routing; on success we restore Ready (the previous provider is serving again), on failure we log
                  // loudly and leave status Error.
                  lifecycle.run(LifecycleInput.Reinstall(oldProvider.sdk, previousName)) *>
                    applySignal(Signal.SwapFailed) *>
                    probe.at(Point.SwapRollback) *>
                    rollBack(oldProvider, oldName, incoming, incomingName)
                }
              }
        }
      // Its return makes the SDK shut the previous provider down, on the SDK's executor: a swap to that provider waits.
      _ <- ZIO.foreachDiscard(registration.toOption)(r => lifecycle.run(LifecycleInput.Replaced(r, oldProvider)))
      // It has initialized, so its name is final; before the outcome, which makes it evaluable.
      _ <- eventBridge.readName(incoming.sdk)
      // 4. Apply the outcome via the machine: the state the SDK reports for the new provider once it initialized,
      //    Error or Fatal too when it reported one before the wait read the outcome. The bridge's own events for it
      //    were dropped while the gate was up; the re-read below picks up any later state.
      _ <- applySignal(Signal.SwapSucceeded(settled))
    } yield ()
    // The swap runs to its outcome even if the caller is interrupted: an interrupt mid-registration would skip
    // both the success signal and the rollback, leaving status NotReady with the refs on a provider that may or may not
    // end up bound. The region is bounded — registration and rollback each wait at most `initTimeout` — and
    // waiting for `swapLock` above stays interruptible.
    // The gate must drop on every exit (success, failure, interruption) or bridge events would be suppressed forever.
    // The re-read of the slot after it is part of the protected region too: an interrupt of the caller, held back until
    // the swap's outcome, would otherwise skip it and leave a state the SDK reached while the gate was up unapplied.
    swap
      .ensuring(probe.at(Point.GateDown) *> lifecycle.run(LifecycleInput.GateDown))
      .tapBoth(
        {
          // A state the SDK reached for the new provider between the timeout and the gate dropping was suppressed: a
          // late READY, or a FATAL it reported. Pick it up now, as after every other outcome.
          case FeatureFlagError.ProviderInitializationFailed(_: java.util.concurrent.TimeoutException) =>
            probe.at(Point.SwapReconcile) *> probe.at(Point.LateReady) *> reconcileRegistration(incoming.sdk) *>
              replayInitTimeout
          // A failed swap ends on the provider it rolled back to, or on the failed one when there was nothing to roll
          // back to. A state the SDK reached for it while the gate was up (a FATAL from its re-initialization, an
          // event during the rollback's wait) was dropped; take it now.
          case _ =>
            probe.at(Point.SwapReconcile) *>
              lifecycle.read.flatMap(st => reconcileRegistration(st.installed)) *> replayInitTimeout *>
              decideFailedSwap(incoming)
        },
        // A state the SDK reached for the new provider while the gate was up was dropped; take it now.
        _ => probe.at(Point.SwapReconcile) *> reconcileRegistration(incoming.sdk) *> replayInitTimeout
      )
      .uninterruptible
      .ensuring(probe.at(Point.SwapDone))
  }

  private def wasSuperseded(failure: LifecycleError): Boolean = failure match {
    case FeatureFlagError.ProviderInitializationFailed(_: ProviderRegistration.RegistrationSuperseded) => true
    case _                                                                                             => false
  }

  /** The SDK skips a provider another slot still holds, and a sibling that failed on it may have deferred to this
    * instance, so a swap that failed and moved off it decides here, with the gate down: a shutdown that hangs must not
    * hold up the evaluations of the provider it went back to. One initializing again is being retried by whoever holds
    * that slot. Asked of the slots, not the instances: the sibling that deferred may have been collected since, and its
    * slot still holds the provider.
    */
  private def decideFailedSwap(incoming: Bound): UIO[Unit] =
    ZIO.suspendSucceed {
      val provider = incoming.sdk
      val decides  = failedRegistration.get().exists(_ eq provider) && !slotHolds(provider) && !incoming.initializing &&
        (ProviderStateAccess.boundIn(api, null, provider) || ApiInstances.boundInAnySlot(api, provider))
      ZIO.when(decides)(failedOnRollback(incoming)).unit
    }

  /** The wrapper this library registers for `provider`. One that cannot be made — an `EventProvider` attached to
    * something else, which the SDK's own registration would refuse too — refuses the swap before it starts.
    */
  private def wrap(provider: OFFeatureProvider): IO[LifecycleError, Bound] =
    ZIO.attempt(Bound.of(api, domain, provider, probe)).mapError(e => FeatureFlagError.ProviderInitializationFailed(e))

  /** Admits a swap through the lifecycle step, before any SDK change or probe point: refused on a shut-down instance,
    * which has no event bridge or hub left and so is never revived, and on one whose layer scope has closed, whose API
    * is torn down; then for a provider whose earlier registration is unsettled. Run under the swap lock, which
    * `shutdown` and the scope finalizer hold when they close the instance.
    *
    * A provider never wrapped has no earlier registration to refuse it over. A provider that a timed-out swap or
    * rollback replaced is held by that pending initialization, which shuts it down if it succeeds; a settle of that
    * entry already under way is waited for, after which the entry is gone from the record.
    */
  private def refuseSwap(newProvider: OFFeatureProvider): IO[LifecycleError, Unit] = {
    val managed = ManagedProvider.existing(newProvider)
    for {
      _       <- ZIO.foreachDiscard(managed)(orphans.awaitSettling)
      outcome <- lifecycle.run(
        LifecycleInput.Admit(
          newProvider,
          managed,
          _.initUnfinished,
          _.initializing,
          _.released(_),
          m => m.shutDownRunning || m.sdkShutDownOwed
        )
      )
      _ <- ZIO.foreachDiscard(outcome.effects) {
        case LifecycleEffect.Refuse(refusal) => ZIO.fail(refused(refusal))
        // Bounded, by the same bound the orphan watcher uses. The swap then proceeds only when nothing is owed: a slot
        // held the provider when it was replaced, so the SDK skips its shutdown. A shutdown that reached the provider
        // and is still running is refused, and so is one the SDK queued when no slot held it and has not run yet:
        // either would close the provider once installed. Interruptible, and before the swap changes anything. A
        // provider another registration is still replacing, held by no slot, is refused at once: nothing it waits for
        // here ends before that registration's initialize() does.
        case LifecycleEffect.AwaitSdkShutDown(provider) =>
          val wait = OrphanedProviders.SdkShutDownWait
          ZIO.foreachDiscard(
            ProviderRegistration.unheldWithShutdownQueued(api, provider, this, untilSdkShutdown = false)
          )(e => ZIO.fail(FeatureFlagError.ProviderInitializationFailed(e))) *>
            probe.at(Point.AwaitSdkShutDown) *>
            (provider.awaitShutDown(wait) <&> provider.awaitSdkShutDownOwed(wait)) *>
            lifecycle
              .run(
                LifecycleInput.SdkShutDownAwaited(provider, provider.shutDownRunning || provider.sdkShutDownOwed)
              )
              .flatMap { awaited =>
                ZIO.foreachDiscard(awaited.effects) {
                  case LifecycleEffect.Refuse(refusal) => ZIO.fail(refused(refusal))
                  case _                               => ZIO.unit
                }
              }
        case _ => ZIO.unit
      }
      // The same for every provider inside the incoming one, whose shutdown its earlier wrapper still has to run.
      _ <- FeatureFlagsFactories
        .awaitInnerShutDownToBind(api, newProvider, this)
        .mapError(e => FeatureFlagError.ProviderInitializationFailed(e))
    } yield ()
  }

  private def refused(refusal: Refusal): LifecycleError = {
    def failed(message: String) = FeatureFlagError.ProviderInitializationFailed(new IllegalStateException(message))
    refusal match {
      case Refusal.Closed                      => FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)
      case Refusal.StillInitializing(provider) =>
        failed(
          s"'${ProviderNames.of(provider)}' is still initializing from an earlier registration and cannot be installed again " +
            "until that initialize() returns"
        )
      case Refusal.StillShuttingDown(provider) =>
        FeatureFlagError.ProviderInitializationFailed(ManagedProvider.stillShuttingDown(provider))
      case Refusal.PendingOrphan(provider, incoming) =>
        failed(
          s"'${ProviderNames.of(provider)}' cannot be installed again until '$incoming', which replaced it in a swap or rollback " +
            "that timed out, finishes initializing"
        )
      case Refusal.HeldBy(provider, holder) =>
        failed(
          s"'${ProviderNames.of(provider)}' cannot be installed again until '${ProviderNames.of(holder)}', which replaced it, finishes " +
            "initializing"
        )
      // Only a switch is refused this way, and the switch returns the refusal to its caller, not this error.
      case Refusal.NotInstalled(provider) =>
        failed(s"'${ProviderNames.of(provider)}' is no longer the installed provider")
      // Only a status override is refused this way, and the testkit reports it as a defect.
      case Refusal.SwapInFlight =>
        failed("a setProvider is in flight, and its swap owns the status until it ends")
    }
  }

  /** After a timed-out swap or rollback the SDK holds `previous` only in `incoming`'s pending initialization, and shuts
    * it down only if that succeeds; [[orphans]] covers the other outcomes. A non-owning instance does not settle it, as
    * it settles no provider of its shared API: another client may be serving it. It leaves a wrapper of the library's
    * to the API's owner instead, whose close shuts it down if nothing else has by then ([[ApiInstances.leaveBehind]]).
    */
  private def recordOrphan(
    previous: Bound,
    previousName: String,
    incomingName: String,
    incoming: Option[ProviderRegistration.Registration]
  ): UIO[Unit] =
    incoming match {
      case Some(registration) if registration.provider ne previous.sdk =>
        if (!ownsApi) ZIO.succeed(previous.managed.foreach(ApiInstances.leaveBehind(api, _)))
        else
          // The probe point comes before the entry is published: its watcher can settle it at once, when the watched
          // initialize() has already ended, and a recording must not show that settle before the entry.
          lifecycle.run(LifecycleInput.OrphanRecorded(previous.sdk, incomingName)) *>
            probe.at(Point.OrphanRecorded) *>
            orphans.record(
              previous,
              previousName,
              incomingName,
              registration,
              lifecycle.run(LifecycleInput.OrphanSettled(previous.sdk)).unit
            )
      case Some(_) => ZIO.unit
      case None    =>
        ZIO
          .logWarning(
            s"setProvider: '$incomingName' was never registered; '$previousName' is not tracked and is not shut " +
              "down by this instance"
          )
          .when(ownsApi)
          .unit
    }

  /** `fromAcquireAsync`'s swap: point the registered switchable [[ManagedProvider]] at `next`, an already-initialized
    * provider, without going through the SDK — so status never leaves `Ready` and the SDK never refuses an evaluation.
    * Serialized with [[setProvider]] by `swapLock`. Returns the step's refusal, changing nothing, when it refuses the
    * switch: `Closed` when the instance shut down or closed, `NotInstalled` when a user `setProvider` installed another
    * provider first; the caller then owns `next`. On `Right` the replaced delegate has been shut down (bounded).
    * Uninterruptible: a failure means `switchTo` threw and the switch still holds the replaced delegate, so the caller
    * may discard `next`.
    */
  private[openfeature] def switchProvider(
    switch: ManagedProvider,
    next: OFFeatureProvider
  ): Task[Either[Refusal, Unit]] =
    swapLock
      .withPermit {
        val name = ProviderNames.afterInit(next)
        // The replaced delegate stops reporting first, and what it reported reaches the slot (bounded): the SDK stamps an
        // event with the switch's name of the moment, so an event emitted after the flip would pass the identity guard
        // as `next`'s, and a fatal one would be final. Then the step renames, before the flip, so the guard drops a
        // handler of the replaced delegate's that is still to run.
        awaitLane(switch.mute(), "the replaced fallback's last events") *>
          lifecycle.runWith(st => (LifecycleInput.Switch(switch, name), st.name)).flatMap { case (oldName, outcome) =>
            // The step's only effect is its refusal.
            outcome.effects.collectFirst { case LifecycleEffect.Refuse(r) => r } match {
              case Some(refusal) => ZIO.succeed(switch.unmute()) *> ZIO.left(refusal)
              case None          =>
                ZIO
                  .attempt(switch.switchTo(next))
                  .tapError(_ =>
                    lifecycle.run(LifecycleInput.Reinstall(switch, oldName)) *> ZIO.succeed(switch.unmute())
                  )
                  .flatMap(switched => takeSwitchedState(switch, switched).as(Right(switched.replaced)))
            }
          }
      }
      .flatMap {
        case Right(old) =>
          ProviderRegistration.boundedProviderShutdown(old, "fromAcquireAsync (replaced fallback)").as(Right(()))
        case Left(refusal) => ZIO.left(refusal)
      }
      // The replaced delegate's shutdown too: an interrupt there (the layer's release) would fail the swap after the
      // flip, and the caller would then discard `next`, which now serves. The shutdown is bounded.
      .uninterruptible

  /** After a switch, the stack's state replaces what the fallback reported: once the slot has applied the fallback's
    * last reports and the state the switch announced (bounded, like the lane's own close), the status takes the slot's
    * state as a swap's would. Also when the switch announced none: the slot reads READY then, and a status the fallback
    * left on `Fatal` still leaves it. Under `swapLock`, as a swap's status is.
    */
  private def takeSwitchedState(switch: ManagedProvider, switched: ManagedProvider.Switched): UIO[Unit] =
    awaitLane(
      switched.delivered,
      switched.announced.fold("the replaced fallback's last events")(s => s"the switched provider's $s")
    ) *> eventBridge.applySwitched(switch.lastErrorMessage.getOrElse("")).unit

  // Waits for the wrapper's event lane to reach a point, at most as long as the lane's own close waits.
  private def awaitLane(reached: java.util.concurrent.CompletableFuture[Unit], what: => String): UIO[Unit] =
    ZIO
      .fromCompletableFuture(
        reached.thenApply[AnyRef](_ => null).orTimeout(3L, java.util.concurrent.TimeUnit.SECONDS)
      )
      .unit
      .catchAll(_ => ZIO.logWarning(s"the SDK did not apply $what within 3s; the status takes the slot as it reads"))

  /** The API's evaluation context, which the SDK passes to `initialize()`; `fromAcquireAsync` initializes its composed
    * stack itself and passes the same.
    */
  private[openfeature] def apiEvaluationContext: dev.openfeature.sdk.EvaluationContext = api.getEvaluationContext

  // An init-watchdog deadline that fell inside a swap, which drops it: replayed when the swap ends on that provider.
  private def replayInitTimeout: UIO[Unit] =
    lifecycle.run(LifecycleInput.ReplayDeferred).flatMap(o => runEffects(o.effects))

  /** Take the SDK's state for this instance's slot once `provider` is registered there. A registration that reuses an
    * existing one — the same provider already initialized, or failed, for another domain — sends no lifecycle event, so
    * without this the status would wait out the init timeout, and the watchdog would then shut down a provider other
    * domains are serving. A fresh registration is still `NOT_READY` here and is left to its events. The binding and the
    * slot are read inside the serialized step that applies their state, as a bridge event's slot is, so whichever of
    * this and a bridge event applies last reads the slot's final state.
    */
  private[openfeature] def reconcileRegistration(provider: OFFeatureProvider): UIO[Unit] = {
    // `==`, as the SDK matches a provider to its existing registration. Both reads are lock-free in the SDK.
    def slotSignal(): Option[Signal] =
      if (domain.fold(api.getProvider())(d => api.getProvider(d)) == provider)
        EventBridge.signalForSlot(client.getProviderState)
      else None
    // The probe's label only: the step reads again, and applies what it reads then.
    val hint = ZIO.attempt(slotSignal()).orElseSucceed(None)
    hint.flatMap(ZIO.foreachDiscard(_)(s => probe.at(Point.ApplySignal(s)))) *>
      lifecycle
        .runWith { _ =>
          try {
            val signal = slotSignal()
            (signal.fold[LifecycleInput](LifecycleInput.Idle)(LifecycleInput.Status(_)), (signal, None))
          } catch { case scala.util.control.NonFatal(e) => (LifecycleInput.Idle, (None, Some(e))) }
        }
        .flatMap { case ((signal, unreadable), outcome) =>
          ZIO.foreachDiscard(unreadable)(e =>
            ZIO.logWarningCause("could not read the SDK state of a new registration", Cause.die(e))
          ) *>
            ZIO.foreachDiscard(outcome.transitioned)(next => probe.at(Point.StatusWritten(next))) *>
            // Status only: the onReady latch counts READY deliveries, which come from the bridge.
            ZIO
              .succeed(onReady.foreach(_.countDown()))
              .when(signal.contains(Signal.EventError(true)) && outcome.transitioned.contains(ProviderStatus.Fatal))
              .unit
        } *>
      // A state taken here may be the READY no event brings: a reused registration's, or one dropped under a swap's gate.
      eventBridge.settlePendingName
  }

  // Shutdown API (spec 1.6.1, 1.6.2)

  // An instance that owns its API retires the others on it first: their provider goes with the API. Before taking its
  // own swap lock, and a retirement never retires anything itself, so two owners of one API cannot wait on each other.
  // The API is marked as being torn down from before that retirement until its shutdown: a build meanwhile is refused.
  // The API is torn down once for all the owners on it, by the first of them to shut down or close: checked before the
  // API is marked, so a later call does not refuse builds on the reused API, and again once it is marked, as another
  // teardown may have finished in between. An owner whose API was torn down by another still settles its own orphans.
  override def shutdown: UIO[Unit] =
    ZIO.suspendSucceed {
      if (ownsApi && !apiTornDown)
        ApiInstances.whileTearingDown(api)(
          ZIO.unless(apiTornDown)(probe.at(Point.RetireSiblings) *> ApiInstances.retireSiblings(api, this)) *>
            teardown(ownsTeardown = true)
        )
      else teardown(ownsTeardown = ownsApi)
    }

  /** The teardown of an instance that does not own its API, called when the instance that does tears it down: the
    * instance's own state goes, and its status ends `NotReady` as after its own `shutdown`.
    */
  private[openfeature] def retire: UIO[Unit] = teardown(ownsTeardown = false)

  private def teardown(ownsTeardown: Boolean): UIO[Unit] =
    // ShuttingDown rejects evaluations for the duration of the teardown (checkProviderStatus); the terminal state
    // after teardown is NotReady. The machine keeps both terminal: while ShuttingDown no bridge event transitions,
    // and ShutdownCompleted makes the final NotReady stick against a late event from the dying provider.
    // Uninterruptible: an interrupt halfway would leave ShuttingDown for good, with the API half torn down. The
    // region is bounded — the API shutdown waits at most its own timeout.
    // Serialized with swaps by `swapLock`: a swap's outcome signals are never gated, so one that settled after the
    // teardown would move the status out of the final NotReady. A shutdown during a swap therefore waits for it to
    // settle (each swap is bounded by `initTimeout`); waiting for the permit stays interruptible, as in `setProvider`.
    swapLock.withPermit(ZIO.suspendSucceed {
      // Read under the lock: the teardown this one waited for may have been this instance's own.
      val tearDownApi = ownsTeardown && !apiTornDown
      (probe.at(Point.ShutdownStart) *>
        applySignal(Signal.ShutdownStarted) *>
        // Deregister the bridge handlers BEFORE tearing down the API so no emitter thread races the teardown (the scope
        // finalizer also calls this — the SDK's removeHandler is idempotent). It takes the SDK's lock, so off the core pool.
        ZIO.attemptBlocking(bridgeDeregister.get()()).ignore *>
        state.hookTiers.set(HookTiers.empty) *>
        state.contextLevels.set(ContextLevels.empty) *>
        state.eventHub.shutdown *>
        // Only tear down the provider/API when this instance solely owns the API (the sole-owner factories). A
        // non-owning instance — a registry/domain client that shares its API, and possibly its provider, with sibling
        // clients — must NOT shut the API or the provider: both belong to whatever owns the API (e.g. the registry,
        // which shuts every registered provider exactly once when its own scope closes). Shutting the API here would
        // kill sibling clients; shutting the provider directly would kill siblings that share it (the
        // registry falls back to one shared default provider) and double-shut a provider the API still has registered.
        // A non-owning `shutdown` therefore releases only this instance's own state (status/hooks/contexts/event hub,
        // torn down above); retire such clients via whatever owns the API (e.g. the registry).
        ZIO.when(tearDownApi)(
          ProviderRegistration.boundedApiShutdown(api) *> orphans.resolveAll *> ApiInstances.releaseLeftBehind(api)
        ) *>
        ZIO.when(ownsTeardown && !tearDownApi)(orphans.resolveAll) *>
        ZIO.succeed(if (tearDownApi) ApiInstances.markTornDown(api)) *>
        probe.at(Point.ShutdownDone) *>
        applySignal(Signal.ShutdownCompleted).unit).uninterruptible
    })

  // Tracking API

  override def track(eventName: String): IO[EvaluationError, Unit] =
    trackImpl(eventName, EvaluationContext.empty, None)

  override def track(eventName: String, context: EvaluationContext): IO[EvaluationError, Unit] =
    trackImpl(eventName, context, None)

  override def track(eventName: String, details: TrackingEventDetails): IO[EvaluationError, Unit] =
    trackImpl(eventName, EvaluationContext.empty, Some(details))

  override def track(
    eventName: String,
    context: EvaluationContext,
    details: TrackingEventDetails
  ): IO[EvaluationError, Unit] =
    trackImpl(eventName, context, Some(details))

  private def trackImpl(
    eventName: String,
    context: EvaluationContext,
    details: Option[TrackingEventDetails]
  ): IO[EvaluationError, Unit] =
    // Convert before anything is recorded or sent: an attribute the SDK cannot represent is a caller mistake, so it
    // fails here as InvalidContext rather than inside the SDK call, where `classify` would blame the provider.
    ZIO
      .foreach(details)(d =>
        ZIO.fromEither(TrackingConverter.toOpenFeature(d)).mapError(FeatureFlagError.InvalidContext(_))
      )
      .flatMap { ofDetails =>
        effectiveContext(context).flatMap { merged =>
          ProviderCalls
            .blocking {
              val ofContext = toJavaContext(merged)
              ofDetails match {
                case Some(d) => client.track(eventName, ofContext, d)
                case None    => client.track(eventName, ofContext)
              }
            }
            .mapError(e => FeatureFlagError.classify(e, eventName))
        }
      }
}

private[openfeature] object FeatureFlagsLive {

  /** What the end-state check reads of a wrapper the instance registered. */
  /** What the end-state check reads of a wrapper. The name is the provider's own metadata, read only for a wrapper the
    * check reports, so a live instance's check never calls into the provider.
    */
  final private[openfeature] class WrapperEnd(
    nameOf: => String,
    val shutDownInCycle: Boolean,
    val laneRunning: Boolean
  ) {
    lazy val name: String = nameOf
  }

  private[openfeature] object WrapperEnd {
    def apply(name: => String, shutDownInCycle: Boolean, laneRunning: Boolean): WrapperEnd =
      new WrapperEnd(name, shutDownInCycle, laneRunning)
  }

  /** The wrappers an instance in `record` registered: the installed provider's, and both sides of each replaced
    * registration, once each.
    */
  private[openfeature] def wrappersOf(record: LifecycleState): List[ManagedProvider] =
    (record.installed :: record.replaced.flatMap { case (h, p) => List(h, p) }).collect { case m: ManagedProvider =>
      m
    }.distinct

  /** The end-state check's verdict on an instance in `record` with `status`: what [[FeatureFlagsLive.endState]]
    * reports. Empty when nothing is wrong.
    */
  private[openfeature] def endStateViolations(
    record: LifecycleState,
    status: ProviderStatus,
    abandoned: Int,
    bridgeAttached: Boolean,
    wrappers: List[WrapperEnd]
  ): Chunk[String] = {
    val ended = record.closed || record.shutDown
    Chunk.fromIterable(
      List(
        Option.when(abandoned != 0)(s"$abandoned abandoned provider calls still counted"),
        Option.when(ended && bridgeAttached)("the event bridge is still attached to the client"),
        Option.when((ended || record.lock == Lock.Free) && record.orphans.nonEmpty)(
          s"orphans left: ${record.orphans.map(_._2).mkString(", ")}"
        ),
        Option.when(record.shutDown && status != ProviderStatus.NotReady)(s"shut down with status $status")
      ).flatten ++
        (if (ended) wrappers.filter(w => w.shutDownInCycle && w.laneRunning).map { w =>
           s"the event lane of '${w.name}' still runs after its shutdown"
         }
         else Nil)
    )
  }
}
