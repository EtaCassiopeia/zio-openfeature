package dev.openfeature.sdk

/** Accessor for the Java SDK's package-private `EventProvider.attach`/`detach`.
  *
  * Provider wrappers (CachingProvider, CircuitBreakerProvider) hold a delegate that is never registered with an
  * `OpenFeatureAPI`, so events the delegate emits would otherwise go nowhere — the SDK only attaches to the provider it
  * registers (the wrapper). This object lives in the `dev.openfeature.sdk` package (the same package-shim pattern as
  * core's `EventProviderAccess`) to reach the package-private attach hook and forward delegate emissions to the
  * wrapper.
  *
  * A delegate supports exactly one attachment; wrapping a provider takes ownership of its event channel. Registering
  * the same delegate instance directly with an API while it is wrapped is unsupported (the SDK's own attach would
  * fail).
  *
  * Phase 2 watch-point: re-verify this bridge still applies once the OpenFeature Java SDK ships the spec-v0.9.0
  * provider-event marker — it may change how event attachment/emission works.
  */
object EventProviderBridge {

  /** Forward every event emitted by `delegate` to `onEvent`. Runs on the delegate's emitter executor. Throws
    * `IllegalStateException` if the delegate is already attached, as core's `EventProviderAccess.attach`, which this
    * uses, does.
    */
  def attach(delegate: EventProvider, onEvent: (ProviderEvent, ProviderEventDetails) => Unit): Unit =
    EventProviderAccess.attach(delegate, onEvent)

  /** Remove the attachment installed by [[attach]]. */
  def detach(delegate: EventProvider): Unit = delegate.detach()
}
