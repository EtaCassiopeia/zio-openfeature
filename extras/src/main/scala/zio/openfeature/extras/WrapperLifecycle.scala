package zio.openfeature.extras

import dev.openfeature.sdk.exceptions.FatalError
import java.util.concurrent.CountDownLatch
import zio.openfeature.internal.ShuttingDown

/** A wrapper's single use, shared by `CachingProvider` and `CircuitBreakerProvider`: its event lane and SDK emitter are
  * not replaced, so once shut down it refuses a new `initialize()`.
  *
  * No `shutdown()` returns before the first one has ended, since its caller may then close what the delegate still
  * uses. The wait holds no lock and has no bound of its own: the callers have theirs.
  */
final private[extras] class WrapperLifecycle(name: String, channel: DelegateEventChannel) {

  private val lock  = new Object
  private val ended = new CountDownLatch(1)

  // Written holding `lock`. Volatile: also read by callers that must not take it.
  @volatile private var requested = false

  /** Whether `shutdown()` has been called, whether or not it has ended. */
  def shutdownStarted: Boolean = requested

  /** Takes the delegate's event channel, unless the wrapper was shut down. `locked` is passed on to
    * [[DelegateEventChannel.attach]]; `refused` runs if that throws. All of it is one step against a concurrent
    * `shutdown()`, which cannot leave the channel held for a closed lane.
    */
  def attach(locked: (() => Unit) => Unit = supersede => supersede(), refused: => Unit = ()): Unit = lock.synchronized {
    if (requested) throw new FatalError(s"$name was shut down; create a new instance")
    try channel.attach(locked)
    catch {
      case e: Throwable =>
        refused
        throw e
    }
  }

  /** The first call releases the delegate's event channel and runs `steps`; the others wait for it to end, and return
    * normally whether or not it failed. A call from inside `steps` returns at once, also through the threads of a
    * multi-provider chain.
    */
  def shutdown(steps: => Unit): Unit =
    if (!ShuttingDown.contains(this)) {
      val first = lock.synchronized {
        val f = !requested
        requested = true
        f
      }
      if (first)
        try
          ShuttingDown.within(this) {
            channel.detach()
            steps
          }
        finally ended.countDown()
      else awaitEnd()
    }

  // Waits through interrupts and returns with the flag set.
  private def awaitEnd(): Unit = {
    var interrupted = false
    while (ended.getCount > 0)
      try ended.await()
      catch { case _: InterruptedException => interrupted = true }
    if (interrupted) Thread.currentThread().interrupt()
  }
}
