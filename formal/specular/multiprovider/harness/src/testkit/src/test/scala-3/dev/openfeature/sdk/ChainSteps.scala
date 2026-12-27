package dev.openfeature.sdk

import java.nio.channels.ClosedByInterruptException
import java.nio.channels.spi.AbstractInterruptibleChannel
import java.util.concurrent.CountDownLatch

import scala.collection.mutable

/** Records the steps the chain takes between two calls to its members, without any code inside the chain.
  *
  * The chain itself runs test code right after most of its steps, on the thread that took them: it calls a member, asks
  * for a member's name, starts a thread, reads a failed member's exception or interrupts a blocked one. Every public
  * method here is such a moment, and records what its thread has done since the last one. The step's line of code is
  * over by then, so the record shows what the step left.
  *
  * That is exact as long as no other thread changes the chain or records anything between the step and its record. So
  * steps are only recorded (`enabled`) in runs whose other threads the test holds meanwhile, and whose members are
  * distinct and all send events: only then does every position of the attach and detach loops show.
  *
  * The caller holds the run's lock.
  */
final private[sdk] class ChainSteps(trace: ChainTrace, fields: ChainFields, positions: Int, val enabled: Boolean):
  import ChainSteps.*

  private var init   = new Initialization
  private val shuts  = mutable.Map.empty[String, Shutdown]
  private val handed = new ThreadLocal[Sent]
  // Keeps the threads that delivered an event, so that the next re-emission has to start a new one and shows.
  private val over = new CountDownLatch(1)

  private def step(point: String, arg: Any, fields: (String, Any)*): Unit =
    if enabled then trace.record(point, arg, fields*)

  private def undoing: Boolean                  = caller == Own && init.undoing
  private def shutdownBy(who: String): Shutdown = shuts.getOrElseUpdate(who, new Shutdown)

  // --- initialize, on the initializing thread (:81-119)

  def initializeCalled(): Unit =
    init = new Initialization
    shuts.remove(Own): Unit

  /** The attach loop has come to `position` (:96). */
  def attaching(position: Int): Unit =
    attachedUpTo(position - 1)
    init.reached = position

  def attached(position: Int): Unit =
    init.unshown = Some(position)
    init.toUndo = init.toUndo :+ position

  def attachThrew(): Unit = init.undoing = true

  /** What the loop has done up to `position`: a position that was not asked to attach is still attached (:90). */
  private def attachedUpTo(position: Int): Unit =
    if !init.cleared then step("InitClear", "")
    init.cleared = true
    init.unshown.foreach(step("InitRecord", _))
    init.unshown = None
    (init.reached + 1 to position).foreach(step("InitKeep", _))
    init.reached = init.reached.max(position)

  /** The SDK has found the exception of a failed member (`MultiProvider.java:157`), and shuts the chain down next.
    * `invokeAll` meets the same exception while it still waits for the others; that is not it.
    */
  def failureRead(): Unit =
    if caller == Own && !init.failed && Origin.current.isFrom(Origin.SdkMultiProvider) then
      init.failed = true
      step("InitSomeFailed", "")

  /** The JDK cancels the running `initialize()` of the member at `position` (`AbstractExecutorService.java:313`). */
  def cancelling(position: Int): Unit = if caller == Own then
    if !init.cancelling then trace.record("InitInterrupt", "")
    init.cancelling = true
    step("InitCancel", position)

  def initializeReturned(): Unit = step("InitFinal", "")

  /** A position still to undo at the end is one that a `shutdown()` had detached before (:148). */
  def initializeThrew(): Unit = if init.undoing then init.toUndo.foreach(step("InitUndoSkip", _))

  // --- shutdown(), on the thread that called it (:128-136, :224-260)

  def shutdownCalled(): Unit = shuts.remove(caller): Unit

  /** The chain has unrecorded the member and is about to release its channel (:148). */
  def detaching(member: Int): Unit =
    if undoing then step("InitUndoUnrecord", member)
    else
      shutdownBy(caller).detached = member
      step("ShutUnrecord", member, "caller" -> caller)

  def detached(member: Int): Unit =
    if undoing then
      init.toUndo = init.toUndo.dropWhile(_ <= member)
      trace.record("InitUndoDetach", member)
    else trace.record("ShutDetach", member, "caller" -> caller)

  /** The detach loop is over and the chain shuts `member` down next (:238). The positions after the last one detached
    * were found unrecorded; if that is all of them, the statuses have not changed since they were cleared (:130-133).
    */
  private def shuttingDown(member: Int): Unit =
    val shutdown = shutdownBy(caller)
    if shutdown.next == 0 then
      if shutdown.detached == 0 then step("ShutClear", caller)
      (shutdown.detached + 1 to positions).foreach(step("ShutSkip", _, "caller" -> caller))
    shutdown.next = member

  def memberShutDown(): Unit = shutdownBy(caller).reachedMember = true

  /** The caller of `shutdown()` passes its interrupt on to a member's thread (:253). */
  def interrupting(by: String): Unit =
    val shutdown = shutdownBy(by)
    if caller == by && Origin.current.isThrough("shutDownMembers") && !shutdown.interrupted then
      shutdown.interrupted = true
      trace.record("ShutInterrupt", by)

  /** Whether the call that `caller` has just returned from did nothing (:129): it asked no member for anything. */
  def absorbed: Boolean =
    val shutdown = shutdownBy(caller)
    !shutdown.reachedMember && shutdown.next == 0 && shutdown.detached == 0

  // --- both

  /** Something has asked `member` for its name. */
  def named(member: Int): Unit =
    val origin = Origin.current
    if origin.isFrom(Origin.SdkMultiProvider) then attachedUpTo(positions) // MultiProvider.java:149, after the loop
    else if origin.isThrough("shutDownMembers") then shuttingDown(member)

  /** The current thread starts another one. */
  private def startingThread(): Unit =
    val origin = Origin.current
    if origin.isThrough("onChildEvent") then // the chain's emitter takes a re-emission (:156, :179)
      val event = handed.get()
      event.shown = true
      val n = "n" -> event.n
      step(if event.kind == Kind.Config then "ChildConfig" else "ChildApply", event.member, n)
      step("ChildEmit", event.member, n)
    else if origin.isThrough("shutDownMembers") then // :239
      step("ShutStart", shutdownBy(caller).next, "caller" -> caller)
    else if origin.isThroughFile(Origin.SdkMultiProvider) then // the pool takes its first task (MultiProvider.java:154)
      if !init.submitted then step("InitPoolStart", "")
      init.submitted = true

  /** From now on [[startingThread]] runs on the current thread whenever that starts another one. */
  def watchThisThread(): Unit = if enabled then ThreadStarts.set(() => trace.locked(startingThread()))

  // --- events

  /** Runs the chain's callback for `event`, on the member's emitter thread (:152-182). */
  def handling(event: Sent)(callback: => Unit): Unit =
    watchThisThread()
    handed.set(event)
    try callback
    finally handed.remove()
    trace.locked {
      if !event.shown then step(if fields.isRunning then "ChildApply" else "ChildDrop", event.member, "n" -> event.n)
    }

  def keepThread(): Unit     = if enabled then over.await()
  def releaseThreads(): Unit = over.countDown()
end ChainSteps

private[sdk] object ChainSteps:
  /** The thread that initializes the chain. */
  val Own = "own"

  /** The thread that called `shutdown()`: the chain names the threads it starts there after it (:241). */
  def caller: String = Thread.currentThread().getName.takeWhile(_ != '/')

  final private class Initialization:
    var cleared    = false             // InitClear is recorded
    var reached    = 0                 // the last position the attach loop is known to have come to
    var unshown    = Option.empty[Int] // attached, and not yet known to be recorded in `attachedTo`
    var toUndo     = List.empty[Int]   // attached by this call and not detached since
    var undoing    = false             // an attach has thrown
    var submitted  = false             // the pool has started
    var failed     = false
    var cancelling = false

  final private class Shutdown:
    var detached      = 0     // the last position detached
    var next          = 0     // the member it shuts down next
    var reachedMember = false // a member's shutdown() was entered
    var interrupted   = false

  /** Runs `() => Unit` on the thread that set it whenever that thread starts another: the JDK asks a thread for the
    * values its child inherits while it creates the child.
    */
  private object ThreadStarts extends InheritableThreadLocal[() => Unit]:
    override def childValue(started: () => Unit): () => Unit =
      if started != null then started()
      null
end ChainSteps

/** An event a member has sent. `n` counts the member's events from 1. */
final private[sdk] class Sent(val member: Int, val n: Int, val kind: Kind):
  /** Whether what the chain did with it is recorded. */
  @volatile var shown = false

/** What a member can send, by its name in the trace. */
enum Kind(private[sdk] val event: ProviderEvent, private[sdk] val code: Option[ErrorCode] = None):
  case Ready  extends Kind(ProviderEvent.PROVIDER_READY)
  case Stale  extends Kind(ProviderEvent.PROVIDER_STALE)
  case Error  extends Kind(ProviderEvent.PROVIDER_ERROR)
  case Fatal  extends Kind(ProviderEvent.PROVIDER_ERROR, Some(ErrorCode.PROVIDER_FATAL))
  case Config extends Kind(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)

  private[sdk] def name: String = toString.toUpperCase

/** Runs a member's call so that whoever interrupts it notices on their own thread: the JDK closes the interruptible
  * channel of a blocked thread from the interrupting one.
  */
final private[sdk] class InterruptibleCall(onInterrupt: () => Unit) extends AbstractInterruptibleChannel:
  private val noticed = new CountDownLatch(1)

  def isInterrupted: Boolean = noticed.getCount == 0

  override protected def implCloseChannel(): Unit =
    onInterrupt()
    noticed.countDown()

  /** Runs `body`, and once more if it is interrupted and `persistent`. An interrupt wakes the call before the
    * interrupting thread gets to `onInterrupt`, so the call waits for that.
    */
  def run(persistent: Boolean)(body: => Unit): Unit =
    begin()
    try
      try body
      catch
        case e: InterruptedException =>
          noticed.await()
          if persistent then body else throw e
    finally
      try end(true)
      catch case _: ClosedByInterruptException => ()
