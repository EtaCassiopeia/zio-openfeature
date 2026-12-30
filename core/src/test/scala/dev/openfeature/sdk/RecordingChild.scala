package dev.openfeature.sdk

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}

/** An `SdkPackageChild` that keeps every callback attached to it, so a test can deliver an event through one it no
  * longer holds. `onAttached` gets the number of the attachment, from 1, and runs before `attach` returns;
  * `afterDetach` runs once the channel is free.
  */
class RecordingChild(
  name: String,
  onInitialize: () => Unit = () => (),
  onAttached: Int => Unit = _ => (),
  afterDetach: () => Unit = () => ()
) extends SdkPackageChild(name, onInitialize = onInitialize) {

  private val callbacks =
    new CopyOnWriteArrayList[TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails]]()
  private val detached = new AtomicInteger(0)

  def attachments: Int = callbacks.size
  def detaches: Int    = detached.get()

  /** Runs attachment number `attachment`, from 1, on the calling thread. */
  def deliver(attachment: Int, event: ProviderEvent, message: String): Unit =
    callbacks.get(attachment - 1).accept(this, event, ProviderEventDetails.builder().message(message).build())

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit = {
    super.attach(onEmit, lock)
    callbacks.add(onEmit): Unit
    onAttached(callbacks.size)
  }

  override private[sdk] def detach(): Unit = {
    super.detach()
    detached.incrementAndGet(): Unit
    afterDetach()
  }
}
