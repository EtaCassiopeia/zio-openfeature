package zio.openfeature.internal

import zio._
import zio.stream.SubscriptionRef
import zio.openfeature._

final case class FeatureFlagsState(
  contextLevels: Ref[ContextLevels],
  fiberContextRef: FiberRef[EvaluationContext],
  transactionRef: FiberRef[Option[TransactionState]],
  hookTiers: Ref[HookTiers],
  eventHub: Hub[ProviderEvent],
  // SubscriptionRef (not plain Ref) so status transitions are observable as a stream: every writer (event bridge,
  // setProvider, watchdog, shutdown) already goes through this ref, so `.changes` sees all of them with no extra
  // wiring. `awaitReady` consumes `.changes`; the ref still behaves as a Ref for all existing set/get/modify callers.
  statusRef: SubscriptionRef[ProviderStatus]
) {

  /** The transaction this fiber is in. A fiber forked in a transaction keeps the ref's value after the block has
    * returned, so an ended transaction counts as none.
    */
  private[openfeature] def openTransaction: UIO[Option[TransactionState]] =
    transactionRef.get.flatMap {
      case Some(ts) => ts.isOpen.map(open => if (open) Some(ts) else None)
      case None     => ZIO.none
    }
}

/** The global and the client context, as of one moment. */
final private[openfeature] case class ContextLevels(global: EvaluationContext, client: EvaluationContext)

private[openfeature] object ContextLevels {
  val empty: ContextLevels = ContextLevels(EvaluationContext.empty, EvaluationContext.empty)
}

/** The ZIO hooks registered at the API and at the client level, as of one moment. */
final private[openfeature] case class HookTiers(api: List[FeatureHook], client: List[FeatureHook])

private[openfeature] object HookTiers {
  val empty: HookTiers = HookTiers(Nil, Nil)
}

object FeatureFlagsState {

  /** Capacity of the provider-event hub. Sliding: a consumer that falls this far behind loses the oldest events rather
    * than blocking the provider's event thread.
    */
  private[openfeature] val EventHubCapacity: Int = 256

  /** A `FiberRef` join that keeps the joining fiber's value. ZIO's default takes the joined fiber's, which would put
    * the joiner in that fiber's transaction or scoped context.
    */
  private def keepOwn[A]: (A, A) => A = (own, _) => own

  def make: URIO[Scope, FeatureFlagsState] =
    for {
      contextLevels  <- Ref.make(ContextLevels.empty)
      fiberCtxRef    <- FiberRef.make(EvaluationContext.empty, join = keepOwn[EvaluationContext])
      transactionRef <- FiberRef.make(Option.empty[TransactionState], join = keepOwn[Option[TransactionState]])
      hookTiers      <- Ref.make(HookTiers.empty)
      // Sliding (not dropping): on overflow the OLDEST event is discarded, so the newest is always delivered.
      // `ConfigurationChanged.changedFlags` isn't reconstructible from status, and a re-reading consumer only needs
      // the latest change; dropping the *newest* on a burst (as `Hub.dropping` does) could hide the final change.
      eventHub <- ZIO.acquireRelease(Hub.sliding[ProviderEvent](EventHubCapacity))(
        _.shutdown
      ) // ends `events` consumers on scope close
      statusRef <- SubscriptionRef.make[ProviderStatus](ProviderStatus.NotReady)
    } yield FeatureFlagsState(
      contextLevels,
      fiberCtxRef,
      transactionRef,
      hookTiers,
      eventHub,
      statusRef
    )
}
