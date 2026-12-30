package dev.openfeature.sdk

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}

/** A delegate whose event channel can be watched: the SDK's `attach` and `detach` are package-private, so a subclass in
  * this package can override them.
  */
abstract class WatchedDelegate extends EventProvider {
  protected def attaching(attach: () => Unit): Unit
  protected def detaching(detach: () => Unit): Unit
  protected def callback(details: ProviderEventDetails, run: () => Unit): Unit

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit = {
    val watched = new TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails] {
      override def accept(p: EventProvider, e: ProviderEvent, d: ProviderEventDetails): Unit =
        callback(d, () => onEmit.accept(p, e, d))
    }
    attaching(() => super.attach(watched, lock))
  }
  override private[sdk] def detach(): Unit = detaching(() => super.detach())
}
