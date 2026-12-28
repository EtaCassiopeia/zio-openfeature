package dev.openfeature.sdk

import scala.util.Try

/** Access to the package-private provider state manager, so a registration whose initialization failed can be retried.
  *
  * The SDK reuses the state manager of a provider that is already registered and initializes it only while it is
  * `NOT_READY`. A failed `initialize()` leaves it `ERROR` and still bound, so registering the same provider again never
  * calls `initialize()`: it replays the error. The failure does clear the manager's initialized flag, though, so the
  * manager's own `initialize` runs the provider's `initialize()` again — without shutting it down first, which some
  * providers (an Optimizely provider that owns its client) cannot come back from.
  *
  * Compile-time checked rather than reflective, like [[EventProviderAccess]]: an SDK upgrade that changes these members
  * fails compilation here.
  */
object ProviderStateAccess {

  /** Run `provider`'s initialization again through its state manager in `domain`'s slot (the default slot when `domain`
    * is null), when that manager is `ERROR`. When it is `FATAL`, which the specification makes final, throw a
    * `FatalError` at once: the SDK replays no event for that state, so a client built on it would otherwise wait out
    * its whole init timeout. A no-op when the slot holds another provider or any other state, and when the provider
    * initialized successfully once (an `ERROR` it raised at run time is its own to recover from: the manager skips a
    * second initialization). Throws what `initialize()` throws, and blocks for as long as it runs.
    *
    * A provider shut down since its last `initialize()` started (`shutDownSinceInit`) is initialized again whatever the
    * manager reports, since a `READY` it records then is the shut-down provider's: the manager is reset through its
    * `shutdown()`, run inside `resetQuietly`, and initialized afresh. The caller says the same of a provider whose
    * `initialize()` returned with it in `ERROR`, which the manager takes for a success. `refuseReset` runs first, under
    * the same lock, and a failure it returns is thrown instead, with the manager left as it is.
    *
    * Concurrent retries of one manager are serialized: the manager keeps reporting `ERROR` while a retry runs, so a
    * second caller would otherwise skip it and register against that stale `ERROR`. The SDK emits no `PROVIDER_READY`
    * for a retry made this way; a client registered afterwards learns the state from the SDK's replay.
    */
  def retryFailedInit(api: OpenFeatureAPI, domain: String, provider: FeatureProvider): Unit =
    retryFailedInit(api, domain, provider, () => false, () => None, reset => reset())

  def retryFailedInit(
    api: OpenFeatureAPI,
    domain: String,
    provider: FeatureProvider,
    shutDownSinceInit: () => Boolean,
    refuseReset: () => Option[Throwable],
    resetQuietly: (() => Unit) => Unit
  ): Unit = {
    val manager = api.getFeatureProviderStateManager(domain)
    if (manager.getProvider eq provider) {
      if (manager.getState == ProviderState.FATAL)
        throw new exceptions.FatalError("Provider is in a fatal state and is not initialized again")
      manager.synchronized {
        if (shutDownSinceInit()) {
          refuseReset().foreach(throw _)
          resetQuietly(() => manager.shutdown())
          manager.initialize(api.getEvaluationContext, domain)
        } else if (manager.getState == ProviderState.ERROR) {
          manager.initialize(api.getEvaluationContext, domain)
        }
      }
    }
  }

  /** Bind `provider` in `domain`'s slot (the default slot when `domain` is null), as `setProvider` does, resetting a
    * stale attachment on the way. The SDK clears a provider's attachment only when the registration that replaced it
    * initializes (`shutDownOld`'s detach); one whose registration ended otherwise (replaced by another failure, by a
    * user's binding, or with its API's shutdown) stays attached to that dead registration, and the SDK, which attaches
    * a provider only when no slot of this API holds it, then refuses it as already attached. Only that refusal is
    * reclaimed, by detaching and binding once more: any other `IllegalStateException` (the provider live in another
    * API, the API shutting down) propagates untouched, as does a second refusal. For a provider with no metadata yet (a
    * `MultiProvider` that has never initialized) the SDK cannot word that refusal and throws a `NullPointerException`
    * instead, which is reclaimed the same way when the provider has no metadata and is attached.
    *
    * `mayBind` runs first, under the lock, and refuses the binding by throwing, before anything is bound. `bound` runs
    * after it with the slot's state and whether the binding replaced a provider of the slot's own. `mayReclaim` runs on
    * the refusal, before the reset, and refuses the reset by throwing: a dead registration may still have work queued
    * on the provider (its `initialize()`, or the SDK's shutdown of it once its replacement initializes), which would
    * reach the provider once bound again.
    *
    * Under the API's write lock, which `setProvider` takes too (reentrant), so no other registration comes between the
    * refused call and the retry. The refused call bound nothing: it recorded this API's claim on the provider, which
    * the retry finds already made.
    */
  def bindReclaiming(
    api: OpenFeatureAPI,
    domain: String,
    provider: FeatureProvider,
    mayReclaim: () => Unit,
    mayBind: () => Unit = () => (),
    bound: (ProviderState, Boolean, AnyRef) => Unit = (_, _, _) => ()
  ): Unit = {
    val held = api.lock.writeLockAutoCloseable()
    try {
      mayBind()
      val replacing = replacesProvider(api, domain)
      bindOrReclaim(api, domain, provider, mayReclaim)
      val manager = api.getFeatureProviderStateManager(domain)
      bound(manager.getState, replacing, manager)
    } finally held.close()
  }

  /** Whether binding `domain`'s slot (the default slot when `domain` is null) now replaces a provider of its own, which
    * the SDK then shuts down once the new registration's `initialize()` has ended. A named slot the SDK has not bound
    * answers with the default slot's manager: that binding replaces nothing, and neither does one whose manager the
    * default slot shares, since the SDK leaves a manager another slot still holds.
    */
  def replacesProvider(api: OpenFeatureAPI, domain: String): Boolean = {
    val own = api.getFeatureProviderStateManager(domain)
    (domain == null || (own ne api.getFeatureProviderStateManager(null))) && !own.getProvider.isInstanceOf[NoOpProvider]
  }

  /** The SDK's own binding of `provider` to `domain`'s slot (the default slot when `domain` is null), after `mayBind`,
    * both under the API's write lock. `mayBind` refuses the binding by throwing; the SDK's refusals propagate as they
    * are.
    */
  def bindGuarded(api: OpenFeatureAPI, domain: String, provider: FeatureProvider, mayBind: () => Unit): Unit = {
    val held = api.lock.writeLockAutoCloseable()
    try {
      mayBind()
      if (domain == null) api.setProvider(provider) else api.setProvider(domain, provider)
    } finally held.close()
  }

  /** Whether `e` is the SDK's refusal of a provider still attached to an earlier registration. */
  def alreadyAttached(e: Throwable): Boolean =
    e.isInstanceOf[IllegalStateException] && Option(e.getMessage).exists(_.endsWith("is already attached."))

  // The same refusal for a provider with no metadata yet: the SDK fails on the name it words the refusal with.
  private def refusedWithoutName(e: Throwable, provider: FeatureProvider): Boolean =
    e.isInstanceOf[NullPointerException] && Try(provider.getMetadata == null).getOrElse(false) &&
      EventProviderAccess.attached(provider)

  // The binding, and on the SDK's refusal of a provider still attached to a registration that ended, the reset and one
  // more binding. Runs under the API's write lock.
  private def bindOrReclaim(
    api: OpenFeatureAPI,
    domain: String,
    provider: FeatureProvider,
    mayReclaim: () => Unit
  ): Unit = {
    def bind(): Unit = if (domain == null) api.setProvider(provider) else api.setProvider(domain, provider)
    try bind()
    catch {
      case e if alreadyAttached(e) || refusedWithoutName(e, provider) =>
        mayReclaim()
        EventProviderAccess.detach(provider)
        bind()
    }
  }

  /** Whether `domain`'s slot (the default slot when `domain` is null) holds this exact `provider`. */
  def boundIn(api: OpenFeatureAPI, domain: String, provider: FeatureProvider): Boolean =
    api.getFeatureProviderStateManager(domain).getProvider eq provider

  /** The state `manager` holds, when it is one of the SDK's state managers. */
  def stateOf(manager: AnyRef): Option[ProviderState] = manager match {
    case known: FeatureProviderStateManager => Some(known.getState)
    case _                                  => None
  }

  /** A reader for the state of the manager `domain`'s slot (the default slot when `domain` is null) holds for
    * `provider`, or `None` when the slot holds another provider. The reader keeps reporting that manager's state after
    * the slot is bound to another provider: it is the state the SDK goes by, once `provider`'s pending `initialize()`
    * returns, to decide whether to shut down the provider `provider` replaced.
    */
  def stateReader(api: OpenFeatureAPI, domain: String, provider: FeatureProvider): Option[() => ProviderState] = {
    val manager = api.getFeatureProviderStateManager(domain)
    if (manager.getProvider eq provider) Some(() => manager.getState) else None
  }
}
