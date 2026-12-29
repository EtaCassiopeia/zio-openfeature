package dev.openfeature.sdk

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}

import java.util.concurrent.atomic.AtomicReference

/** Puts a recorder around the two package-private receivers of a provider's events, for `BreakerTrace`. */
object EventReceivers {
  private type OnEmit = TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails]

  private def field(c: Class[_], name: String) = {
    val f = c.getDeclaredField(name)
    f.setAccessible(true)
    f
  }

  /** The SDK's state manager, which sets the status a client reports. */
  def wrapListener(p: EventProvider)(around: (ProviderEvent, () => Unit) => Unit): Unit = {
    val real = field(classOf[EventProvider], "eventProviderListener").get(p).asInstanceOf[EventProviderListener]
    p.setEventProviderListener(new EventProviderListener {
      override def onEmit(e: ProviderEvent, d: ProviderEventDetails): Unit = around(e, () => real.onEmit(e, d))
    })
  }

  /** The callback a wrapper has attached to its delegate `p`. */
  def wrapAttachment(p: EventProvider)(around: (ProviderEventDetails, () => Unit) => Unit): Unit = {
    val held = field(classOf[EventProvider], "attachment").get(p).asInstanceOf[AtomicReference[AnyRef]].get()
    val real = field(held.getClass, "onEmit").get(held).asInstanceOf[OnEmit]
    val lock = field(held.getClass, "lock").get(held).asInstanceOf[AutoCloseableReentrantReadWriteLock]
    p.detach()
    p.attach(
      new OnEmit {
        override def accept(q: EventProvider, e: ProviderEvent, d: ProviderEventDetails): Unit =
          around(d, () => real.accept(q, e, d))
      },
      lock
    )
  }
}
