package zio.openfeature.extras

import dev.openfeature.sdk.{
  Awaitable,
  EventProvider,
  EventProviderBridge,
  FeatureProvider,
  ProviderEvent,
  ProviderEventDetails
}
import zio.openfeature.internal.OrderedEmitter

/** A wrapper's hold on its delegate's event channel, and the lane its events leave on, shared by `CachingProvider` and
  * `CircuitBreakerProvider`.
  *
  * Empty for a delegate that is not an `EventProvider`, so "attached to something that cannot emit" is unrepresentable.
  * `attach` records the attachment only once it has succeeded, and `detach` releases only an attachment this channel
  * made: the SDK's `detach` is unconditional, so detaching after a failed `attach` (the delegate already belonged to
  * another wrapper) would cut that other wrapper off.
  *
  * The delegate is attached again at each `attach`: the SDK picks an event's callback when the delegate reports it, so
  * only the callback can tell that a `READY`, `STALE` or `ERROR` was reported before the last `initialize()`. Such a
  * status is dropped, both when it arrives and when it leaves the lane. A configuration change is still true
  * afterwards, and goes through.
  *
  * Locks: this channel's lock is taken before anything `onEvent` locks, and before the lane's monitor. Nothing waits
  * while holding it, and `enqueue` does not take it, so a wrapper may enqueue while it holds a lock of its own.
  */
final private[extras] class DelegateEventChannel(
  delegate: FeatureProvider,
  wrapper: EventProvider,
  onEvent: (ProviderEvent, ProviderEventDetails) => Unit
) {

  private val eventDelegate: Option[EventProvider] = delegate match {
    case ev: EventProvider => Some(ev)
    case _                 => None
  }

  private val lock     = new Object
  private var attached = false // guarded by `lock`
  // Stands for the last attach(). Replaced under `lock`, read without it by `enqueue`.
  @volatile private var epoch: AnyRef = new AnyRef

  /** Every emission of the wrapper goes through this one lane, so the SDK applies them in the order they were sent. */
  val lane: OrderedEmitter =
    new OrderedEmitter((event, details, reportedIn) => emitIfCurrent(reportedIn, event, details))

  /** Whether the delegate can send events at all. */
  def hearsDelegate: Boolean = eventDelegate.isDefined

  /** Take the delegate's event channel, anew if this channel holds it already. Throws if another owner holds it. */
  def attach(): Unit = attachWith(supersede => supersede())

  /** [[attach]] for a wrapper that remembers something about its statuses: `locked` gets the step that supersedes every
    * status reported or sent before, must run it, and resets what it remembers together with it, under whatever lock
    * guards that.
    */
  def attachWith(locked: (() => Unit) => Unit): Unit = lock.synchronized {
    val entered = new AnyRef
    locked(() => epoch = entered)
    detach()
    eventDelegate.foreach { ev =>
      EventProviderBridge.attach(ev, (event, details) => receive(entered, event, details))
      attached = true
    }
  }

  /** Release the delegate's event channel if this channel took it. */
  def detach(): Unit = lock.synchronized {
    if (attached) {
      attached = false
      eventDelegate.foreach(ev => scala.util.Try(EventProviderBridge.detach(ev)): Unit)
    }
  }

  /** Send `event` as the wrapper's own, after every emission sent before it. */
  def enqueue(event: ProviderEvent, details: ProviderEventDetails): Unit =
    lane.enqueue(event, details, () => (), epoch)

  // Checked and handed on in one step, so that no attach() falls in between.
  private def receive(reportedIn: AnyRef, event: ProviderEvent, details: ProviderEventDetails): Unit =
    if (isStatus(event)) lock.synchronized(if (reportedIn eq epoch) onEvent(event, details))
    else onEvent(event, details)

  private def emitIfCurrent(reportedIn: AnyRef, event: ProviderEvent, details: ProviderEventDetails): Awaitable =
    lock.synchronized {
      if (isStatus(event) && (reportedIn ne epoch)) Awaitable.FINISHED else wrapper.emit(event, details)
    }

  private def isStatus(event: ProviderEvent): Boolean = event != ProviderEvent.PROVIDER_CONFIGURATION_CHANGED
}
