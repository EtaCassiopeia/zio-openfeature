package dev.openfeature.sdk

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}
import dev.openfeature.sdk.providers.memory.{Flag, InMemoryProvider}

/** The SDK's own in-memory provider, with its event channel in view. `attach` and `detach` are package-private: only a
  * subclass in this package sees a wrapper take the channel, release it, and be called back.
  */
abstract class WatchedInMemoryProvider(flags: java.util.Map[String, Flag[?]]) extends InMemoryProvider(flags) {

  /** Around the wrapper taking the channel. */
  protected def attaching(attach: () => Unit): Unit

  /** Around the wrapper releasing it. */
  protected def detaching(detach: () => Unit): Unit

  /** Around one callback of the wrapper, on a thread of this provider's emitter. */
  protected def receiving(event: ProviderEvent, details: ProviderEventDetails, callback: () => Unit): Unit

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit = {
    val watched = new TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails] {
      override def accept(p: EventProvider, e: ProviderEvent, d: ProviderEventDetails): Unit =
        receiving(e, d, () => onEmit.accept(p, e, d))
    }
    attaching(() => super.attach(watched, lock))
  }

  override private[sdk] def detach(): Unit = detaching(() => super.detach())
}
