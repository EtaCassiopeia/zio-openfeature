package zio.openfeature.internal

import java.util.{Collections, IdentityHashMap}
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import dev.openfeature.sdk.{
  Awaitable,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  FeatureProvider => OFFeatureProvider,
  Metadata,
  ProviderEvaluation,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  ProviderStateAccess,
  TrackingEventDetails,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import zio._

import scala.jdk.CollectionConverters._

/** The provider the library registers with the SDK in place of the user's: it observes the user's provider directly
  * instead of inferring its lifecycle from the slot.
  *
  *   - '''Initialization''': each `initialize()` is counted per domain while it runs ([[initsInFlight]]) and completes
  *     an [[ManagedProvider.Attempt]] with how it ended. A registration arms the attempt before it binds ([[arm]]) and
  *     waits on that one, so it awaits the call its binding leads to instead of polling the slot for it. Every
  *     registration armed before an `initialize()` enters shares its attempt, whichever domain the SDK runs it for: the
  *     SDK keeps one registration per wrapper and API, and initializes it once.
  *   - '''Shutdown''': `shutdown()` reaches the provider once per cycle; a second call before the next `initialize()`,
  *     such as the SDK's `shutDownOld` followed by `api.shutdown()`, returns without calling it. A cycle starts at the
  *     first `initialize()` after construction or after a shutdown, so a provider the SDK registers again after
  *     shutting it down initializes and shuts down afresh. A shutdown acts only on the cycle it ended, so one that
  *     overlaps the next `initialize()` leaves the new cycle's lane and event attachment alone. A shutdown that finds
  *     an `initialize()` a binding handed the SDK and the SDK has not started cancels it: the call then fails without
  *     reaching the provider. A shutdown cannot tell which registration it is for, so one the SDK decided for an
  *     earlier registration and runs after a new binding handed it a call cancels that call too, and the new
  *     registration fails rather than serve a provider whose shutdown is still to come. A registration that replaces
  *     the wrapper in a slot no other slot holds it in marks the shutdown the SDK then queues as owed
  *     ([[oweSdkShutDown]]), until the next `shutdown()` arrives: installing it again meanwhile is refused, since that
  *     shutdown would close it once installed. The library's own shutdowns of the wrapper go through
  *     [[shutDownByLibrary]] instead, which ends the cycle the same way and leaves that mark alone. Either kind of
  *     shutdown also refuses an `initialize()` the registry's retry decided before it ([[unlessShutDownSince]]), as a
  *     cancelled call is refused.
  *   - '''Events''': a provider that is an `EventProvider` is attached here, not by the SDK, and each event it emits is
  *     re-emitted through an [[OrderedEmitter]], so the slot's state follows the order in which the wrapper received
  *     the events. An event belongs to the cycle, and the delegate, it was attached for, and is dropped once either has
  *     changed: a callback the provider's emitter runs late never reaches a later cycle's registration. A READY, STALE
  *     or ERROR reported before the last `initialize()` entered the wrapper is dropped too, since that call supersedes
  *     it: the events are attached again at each entry, so a callback run late still tells when its event was reported.
  *     A configuration change is delivered. The lane holds them back from a binding's start until the `initialize()` it
  *     hands the SDK has entered or been refused ([[holdEventsForBind]]): an event emitted in between would reach the
  *     state manager the binding made and move it off NOT_READY, and the SDK would then skip that call. A provider that
  *     states the status it came up with ([[StatusAfterInit]]: a multi-provider chain) is announced in it: when its
  *     `initialize()` returns, the lane emits that status once the SDK has written READY for the call, which would
  *     otherwise overwrite it. A status the provider reports from the call's start on waits for that write as well, and
  *     is dropped if the call fails. Not covered: two emissions the provider issues back to back without awaiting them,
  *     which its own emitter pool can swap before they arrive here.
  *
  * Locks: the attachment to the provider carries a lock of its own, so the provider's emitter tasks never take the
  * API's lock; only this wrapper's emissions do, from the lane. The attachment's callback takes `cycleLock` briefly to
  * check its cycle and enqueue, which never blocks; no holder of `cycleLock` waits on a provider's emitter or a lane.
  * The lane holds no lock while it waits; the API's writers (`setProvider`'s registration, handler registration,
  * `api.shutdown()`'s prepare step) never wait on a lane, and `setProviderAndWait`, which the library never calls, only
  * delays it.
  *
  * Equality is identity: one wrapper per provider instance, which every instance and registry binding it reuses.
  *
  * A wrapper made by [[ManagedProvider.switchable]] can also be pointed at another, already-initialized provider
  * ([[switchTo]]) without leaving the slot: `fromAcquireAsync` registers one on its fallback and switches it to the
  * composed stack, so the slot never goes `NOT_READY`.
  */
final private[openfeature] class ManagedProvider private (
  initial: OFFeatureProvider,
  probe: LifecycleProbe,
  val switchable: Boolean
) extends EventProvider {
  import ManagedProvider.{Armed, Attempt}

  private val inFlight  = new ConcurrentHashMap[String, AtomicInteger]()
  private val started   = new java.util.concurrent.atomic.AtomicLong(0L)
  private val ended     = new java.util.concurrent.atomic.AtomicLong(0L)
  private val lastError = new AtomicReference[String](null)
  private val attached  = new AtomicBoolean(false)
  private val cycleLock = new Object
  // Replaced only by switchTo, under cycleLock.
  private val current = new AtomicReference[OFFeatureProvider](initial)
  // The attempt the next initialize() enters, or the running one's.
  private val attempt = new AtomicReference[Attempt](new Attempt)
  // Guarded by cycleLock. How many bindings of this wrapper, one per API at most, have started and not yet recorded what
  // they handed the SDK, and what an emission the lane holds back waits on: it completes once none is held.
  private var bindings                                = 0
  private var eventsReleased: CompletableFuture[Unit] = CompletableFuture.completedFuture(())
  // Guarded by cycleLock. The SDK state managers this wrapper's bindings were handed, by identity, held weakly.
  private val managersSeen = new java.util.WeakHashMap[AnyRef, java.lang.Boolean]()
  // Guarded by cycleLock. The SDK state manager the last binding of this wrapper was handed: its registration, taken by
  // a call that returns before its own binding has recorded it.
  private var registration: AnyRef = null
  // Guarded by cycleLock. Replaced by every initialize() that enters, a cancelled one included: a status reported under
  // an earlier value is superseded.
  private var epoch: AnyRef = new AnyRef
  // Guarded by cycleLock. For a provider that states the status it came up with: its `initialize()` that runs, and the
  // last one of this cycle that returned, until another call enters or the wrapper is bound to another state manager;
  // null for none. What is reported from the call's start on is tagged with the call instead of `epoch`, so that the
  // lane knows which READY it waits for.
  private var running: Attempt = null
  private var settled: Attempt = null
  // Guarded by cycleLock. Completes once the slot has every status that waited for the SDK's READY of the last
  // `initialize()`: the one it came up with, and those reported since.
  private var announced: CompletableFuture[Unit] = CompletableFuture.completedFuture(())
  // Guarded by cycleLock. An initialize() of this cycle has returned normally.
  private var initialized = false
  // Guarded by cycleLock. The ERROR or FATAL the last `initialize()` returned with, until the provider has reported a
  // status that is neither; null for none.
  private var startedIn: ProviderState = null
  // Guarded by cycleLock. Whether the delegate's events are dropped, ahead of a switch away from it.
  private var muted = false
  // Guarded by cycleLock. The state this cycle's forwarded events, or a switch's announcement, move the slot to; null
  // until one does.
  private var slotState: ProviderState = null
  // Replaced under cycleLock. Each attachment's callback captures the lane of the cycle it was attached in.
  private val lane =
    new AtomicReference[OrderedEmitter](new OrderedEmitter((e, d, at) => emitWhenReleased(0L, at, e, d)))
  // Set by unlessShutDownSince around a retry's blocking call; the SDK's manager runs initialize() on that thread.
  private val retryFence = new ThreadLocal[java.lang.Long]()
  // Set by resettingRegistration around the SDK manager's reset, which calls shutdown() on that thread.
  private val resetting = new ThreadLocal[java.lang.Boolean]()
  // Guarded by cycleLock. `shutDowns` is the signal of the cycle in progress, or of the next one once a shutdown ended
  // the last: a shutdown captures its own before replacing it. `received` counts every shutdown, absorbed ones too.
  private var shutDown   = false
  private var generation = 0L
  private var received   = 0L
  private var shutDowns  = new CompletableFuture[Unit]()
  // Guarded by cycleLock. The signal of the cycle the last shutdown ended, which completes once that shutdown has run.
  // Only a shutdown's entry replaces it, so an initialize() entering meanwhile does not hide a shutdown still running.
  private var lastEnded: CompletableFuture[Unit] = CompletableFuture.completedFuture(())
  // Guarded by cycleLock. The `initialize()` outcomes of the registrations that replaced this wrapper in a slot no other
  // slot held it in: the SDK queued a shutdown of it behind each, and has not run it yet. `owedCleared` completes once
  // none is left; it is replaced when the first entry is added after that.
  private var owed: List[CompletableFuture[Unit]]  = Nil
  private var owedCleared: CompletableFuture[Unit] = CompletableFuture.completedFuture(())
  // Guarded by cycleLock. The `initialize()` outcomes of the registrations that replaced this wrapper in a slot while
  // another slot still held it, each with when that call returned (0 while it runs): the SDK decides a shutdown of the
  // wrapper's shared registration behind each, which it skips only while a slot still holds that registration.
  private var undecided: List[(CompletableFuture[Unit], java.util.concurrent.atomic.AtomicLong)] = Nil

  // The key of this wrapper's entry among the live wrappers: held here so the entry lives exactly as long as it does. A
  // switchable wrapper is keyed by itself, so no look-up for a user's provider returns it, and the key does not keep
  // the provider it switched away from reachable.
  private[ManagedProvider] val cacheKey: ManagedProvider.IdentityKey =
    new ManagedProvider.IdentityKey(if (switchable) this else initial)

  attachDelegate()

  /** The provider answering now: the user's, or for a switchable wrapper the one it was last switched to. */
  def delegate: OFFeatureProvider = current.get()

  /** Drops what the delegate reports from now on, ahead of a [[switchTo]] away from it. Completes once the SDK has
    * applied, or dropped, everything it reported before: the SDK stamps an event with this wrapper's name as it emits
    * it, so those events carry the delegate's name and not the next one's. [[unmute]] undoes it when no switch follows.
    */
  def mute(): CompletableFuture[Unit] = cycleLock.synchronized {
    muted = true
    val drained = new CompletableFuture[Unit]()
    lane.get().afterEnqueued(() => drained.complete(()): Unit)
    drained
  }

  def unmute(): Unit = cycleLock.synchronized { muted = false }

  /** Route everything to `next`, which must already be initialized, and return the replaced delegate, which the caller
    * owns and shuts down. `next`'s events are forwarded from now on and the replaced delegate's are dropped and
    * detached. The slot then takes `next`'s state: unless the slot already reads READY from this cycle's `initialize()`
    * and `next` is READY, the wrapper's lane emits `next`'s state after everything the replaced delegate reported, and
    * [[ManagedProvider.Switched]] says which state, if any, and when the SDK has applied all of these. Throws
    * `IllegalStateException`, changing nothing, when `next` is an `EventProvider` already attached elsewhere, when this
    * cycle has been shut down (the shutdown reached the delegate it held), or when the wrapper is not switchable.
    */
  def switchTo(next: OFFeatureProvider): ManagedProvider.Switched =
    cycleLock.synchronized {
      if (!switchable) throw new IllegalStateException("this provider's wrapper is not switchable")
      if (shutDown) throw new IllegalStateException("the provider was shut down; it no longer switches")
      attachEvents(next)
      val old = current.getAndSet(next)
      // The replaced delegate's call no longer decides the status.
      running = null
      startedIn = null
      muted = false
      EventProviderAccess.detach(old)
      // Read after the flip: an event of `next` that passed its callback's check is enqueued after this, so it is newer
      // than the state read here, or the state already reflects it. `next` has been verified initialized, so a throw
      // reads as READY rather than undo a flip already made.
      @scala.annotation.nowarn("msg=deprecated")
      val state =
        try Option(ProviderCalls.guard(next.getState)).getOrElse(ProviderState.READY)
        catch {
          case e: VirtualMachineError => throw e
          case _: Throwable           => ProviderState.READY
        }
      val delivered = new CompletableFuture[Unit]()
      val initOk    = { val o = attempt.get().outcome; o.isDone && !o.isCompletedExceptionally }
      val quiet     = state == ProviderState.READY && initOk && (slotState == null || slotState == ProviderState.READY)
      ManagedProvider.announcement(state).filterNot(_ => quiet) match {
        case Some((event, details)) =>
          slotState = state
          lane.get().enqueue(event, details, () => delivered.complete(()): Unit, reportedNow)
          ManagedProvider.Switched(old, Some(state), delivered)
        case None =>
          // `slotState` is what was enqueued: the slot may still read the state before the replaced delegate's READY.
          lane.get().afterEnqueued(() => delivered.complete(()): Unit)
          ManagedProvider.Switched(old, None, delivered)
      }
    }

  /** How many `initialize()` calls are running for `domain` (the default slot for `None`). */
  def initsInFlight(domain: Option[String]): Int =
    Option(inFlight.get(key(domain))).fold(0)(_.get())

  /** How many `initialize()` calls have started, over every domain, since construction. */
  def initsStarted: Long = started.get()

  /** How many `initialize()` calls have ended, returned or thrown, over every domain, since construction. */
  def initsEnded: Long = ended.get()

  /** How many `initialize()` calls are running over every domain. */
  def initsInFlightAnywhere: Int = inFlight.values().stream().mapToInt(_.get()).sum()

  /** Whether a binding has handed the SDK an `initialize()` of this wrapper that has not entered it yet: the SDK binds
    * first and runs the call on its executor, and a registration it binds in NOT_READY always leads to one, since the
    * wrapper holds its events back until then and nothing else moves that registration's state. A call a shutdown
    * cancelled still reads as queued until it enters and fails. Marked right after the binding, so a shutdown in
    * between finds nothing queued and does not cancel the call.
    */
  def initQueued: Boolean = { val a = attempt.get(); a.submitted && !a.entered }

  /** Whether an `initialize()` of this wrapper runs, or the SDK holds one it is certain to enter: a call counts from
    * the binding that hands it to the SDK. The queued one is read first, and a call is counted in flight before it
    * enters its attempt, so a call read here is either still queued or already counted.
    */
  def initUnfinished: Boolean = initQueued || initsInFlightAnywhere > 0

  /** Whether the `initialize()` a binding would share now is unfinished and was handed to the SDK by a binding that
    * replaced a provider in its own slot. Read under the API's lock, which every binding that hands the SDK a call
    * holds.
    */
  private[internal] def replacingInitUnfinished: Boolean = attempt.get().replacing && initUnfinished

  /** Records that a binding handed the SDK a registration whose `initialize()` comes into `armed`, the attempt the
    * binding armed before it bound, and whether that binding replaced a provider in its own slot. Under the API's lock.
    * Never re-arms: a call that already entered or ended `armed` leaves it entered, so nothing reads as queued that no
    * call will enter. The wrapper holds its events for the call only when `manager`, the SDK's state manager of the
    * slot, is one no binding of it was handed before: the SDK runs no call for a manager that has run one, so a hold
    * for a reused one would never end.
    */
  private[internal] def submitted(
    armed: ManagedProvider.Attempt,
    replacing: Boolean,
    manager: AnyRef = new AnyRef
  ): Unit =
    cycleLock.synchronized {
      armed.submit(replacing)
      if (managersSeen.put(manager, java.lang.Boolean.TRUE) == null) armed.holdEvents()
    }

  /** Records `manager`, the SDK's state manager of the slot a binding of this wrapper just made or reused, as the
    * wrapper's registration, and that `armed`, the attempt the binding armed, runs for it. Under the API's lock, right
    * after the SDK installed it.
    */
  private[internal] def registered(manager: AnyRef, armed: Attempt = null): Unit = cycleLock.synchronized {
    registration = manager
    if (armed != null) armed.manager = manager
    if (settled != null && (settled.manager ne manager)) settled = null
  }

  /** Holds the wrapper's events back from now until the binding about to start has recorded what it handed the SDK
    * ([[submitted]]), and then while that `initialize()` is queued. Under the API's lock, before the binding installs
    * its state manager, so the lane cannot emit to that manager first. Each call is ended by one [[releaseEvents]],
    * after [[submitted]] when the binding handed the SDK a call.
    */
  private[internal] def holdEventsForBind(): Unit =
    cycleLock.synchronized {
      bindings += 1
      if (eventsReleased.isDone) eventsReleased = new CompletableFuture[Unit]()
    }

  /** Ends one hold [[holdEventsForBind]] started; events stay held while the call it handed the SDK is queued. */
  private[internal] def releaseEvents(): Unit =
    cycleLock.synchronized {
      bindings -= 1
      releaseIfFree()
    }

  // Under cycleLock. The attempt of a call a binding handed the SDK that has not entered.
  private def queuedCall: Option[Attempt] = Some(attempt.get()).filter(a => a.submitted && !a.entered)

  // Under cycleLock.
  private def eventsHeld: Boolean = bindings > 0 || queuedCall.exists(a => a.holdsEvents && !a.cancelled)

  // Under cycleLock.
  private def releaseIfFree(): Unit = if (!eventsHeld) eventsReleased.complete(()): Unit

  // The lane's emit step. Checked and emitted under cycleLock, which a binding starts the hold under before it installs
  // its state manager, so an emission either reaches the old manager or waits. It waits holding no lock; nothing that
  // releases it waits on the lane. `emit` itself only hands the emission to the provider's emitter pool. An emission
  // while a cancelled call is queued is dropped: that call's registration never serves, and an emission reaching it
  // would make the SDK skip the call, which would then never enter and read as queued for good. An emission of a cycle
  // a later one has replaced is dropped too: its lane still drains after the next initialize() has entered, and the
  // emission would reach that cycle's registration. A READY, STALE or ERROR the provider reported before the last
  // initialize() entered is dropped as well: that call supersedes it, as it would have, had the SDK received it when
  // reported. A configuration change is still true afterwards, and goes through. A status tagged with the call it
  // follows waits until the SDK has written that call's READY: the SDK gives no signal for it, so the state is read,
  // and nothing but this lane and another initialize() moves it on.
  @scala.annotation.tailrec
  private def emitWhenReleased(
    cycle: Long,
    reportedUnder: AnyRef,
    event: ProviderEvent,
    details: ProviderEventDetails,
    pollNanos: Long = ManagedProvider.MinWritePollNanos
  ): Awaitable = {
    val status = event != ProviderEvent.PROVIDER_CONFIGURATION_CHANGED
    val step   = cycleLock.synchronized {
      if (generation != cycle) ManagedProvider.Emit.Sent(Awaitable.FINISHED)
      else if (eventsHeld) ManagedProvider.Emit.Held(eventsReleased)
      else if (status && isSuperseded(reportedUnder)) ManagedProvider.Emit.Sent(Awaitable.FINISHED)
      else if (queuedCall.exists(_.holdsEvents)) ManagedProvider.Emit.Sent(Awaitable.FINISHED)
      else if (status && awaitsReady(reportedUnder))
        // The provider has been shut down: nobody will serve from the registration again before its next initialize().
        if (shutDown) ManagedProvider.Emit.Sent(Awaitable.FINISHED) else ManagedProvider.Emit.Unwritten
      else ManagedProvider.Emit.Sent(emit(event, details))
    }
    step match {
      case ManagedProvider.Emit.Sent(sent)     => sent
      case ManagedProvider.Emit.Held(released) =>
        released.get()
        emitWhenReleased(cycle, reportedUnder, event, details)
      case ManagedProvider.Emit.Unwritten =>
        java.util.concurrent.locks.LockSupport.parkNanos(pollNanos)
        // How closing the lane ends a wait that outlasts its bound.
        if (Thread.interrupted()) throw new InterruptedException
        emitWhenReleased(
          cycle,
          reportedUnder,
          event,
          details,
          math.min(pollNanos * 2, ManagedProvider.MaxWritePollNanos)
        )
    }
  }

  // Under cycleLock. What an event reported now is tagged with.
  private def reportedNow: AnyRef =
    if (running != null) running else if (settled != null) settled else epoch

  // Under cycleLock. Whether a later initialize() supersedes a status reported under `tag`.
  private def isSuperseded(tag: AnyRef): Boolean = tag match {
    case call: Attempt => (settled ne call) && (running ne call)
    // Reported before the call that runs or has settled started, or before the last initialize() entered.
    case earlier => running != null || settled != null || (epoch ne earlier)
  }

  // Under cycleLock. Whether the SDK has yet to write READY for the call `tag` is. Every status is tagged with the call
  // until then, so the lane moves the slot on only after the write has been seen.
  private def awaitsReady(tag: AnyRef): Boolean = tag match {
    case call: Attempt if running eq call => true
    case call: Attempt if !call.written   =>
      call.written = ProviderStateAccess.stateOf(call.manager).forall(_ == ProviderState.READY)
      !call.written
    case _ => false
  }

  /** What a registration about to bind waits on: the attempt the next `initialize()` enters (the running one's, when
    * one runs), and the signal of the cycle that call belongs to. Taken before the binding, so nothing a later
    * registration arms can replace them.
    */
  private[internal] def arm(): Armed =
    cycleLock.synchronized {
      if (attempt.get().outcome.isDone) attempt.set(new Attempt)
      new Armed(attempt.get(), shutDowns)
    }

  /** Completes once the slot has the status the provider came up with in its last `initialize()`, and what it reported
    * before the SDK's READY for that call was seen; at once when there is nothing to wait for, and when nothing will
    * announce it any more.
    */
  private[internal] def statusAnnounced: CompletableFuture[Unit] = cycleLock.synchronized(announced)

  /** Whether an `initialize()` has returned normally since the provider was last shut down. */
  private[openfeature] def initializedInCycle: Boolean = cycleLock.synchronized(initialized && !shutDown)

  /** Whether the provider's last `initialize()` returned with it in ERROR, and it has not recovered since. */
  private[openfeature] def cameUpInError: Boolean =
    cycleLock.synchronized(startedIn == ProviderState.ERROR && !shutDown)

  /** [[cameUpInError]], or in FATAL. Known before the SDK writes READY for that `initialize()`. */
  private[openfeature] def cameUpFailed: Boolean = cycleLock.synchronized(startedIn != null && !shutDown)

  /** Completes when the current attempt's `initialize()` returns, failing with what it threw; waits for that call when
    * it has not started. Each wait gets its own stage, so interrupting one cancels nothing shared.
    */
  def initOutcome: Task[Unit] = awaitStage(attempt.get().outcome)

  /** The provider's message in the last `PROVIDER_ERROR` it emitted, if any. */
  def lastErrorMessage: Option[String] = Option(lastError.get())

  /** Completes when the provider is shut down in the current cycle, or in the next one once a shutdown has ended the
    * last: what the SDK does to a registration a later one replaced, once that one has initialized.
    */
  def shutDownSignal: Task[Unit] = awaitStage(cycleLock.synchronized(shutDowns))

  /** Whether the provider's `shutdown()` has run since the last `initialize()`. */
  def shutDownInCycle: Boolean = cycleLock.synchronized(shutDown)

  /** Whether a `shutdown()` has reached the provider and not returned, whichever cycle it ended: an `initialize()` that
    * entered meanwhile does not hide it.
    */
  def shutDownRunning: Boolean = cycleLock.synchronized(!lastEnded.isDone)

  /** Whether a `shutdown()` is running, or one the SDK owes will still reach the delegate: an owed call to a wrapper
    * already shut down in its cycle is absorbed. Read in one step, so a shutdown that starts meanwhile is not missed.
    */
  private[internal] def shutDownPending: Boolean =
    cycleLock.synchronized(!lastEnded.isDone || (!shutDown && owed.exists(!_.isCompletedExceptionally)))

  /** Waits for the last `shutdown()` that reached the provider to return, at most `within`; at once if none is running.
    * Unlike [[awaitShutDown]], it does not follow the cycle, so an `initialize()` entering meanwhile does not move what
    * it waits for. On a wall clock, like every wait on the SDK. Interrupting it cancels nothing shared: it waits on a
    * future derived from the call's own, which only ever completes normally.
    */
  private[openfeature] def awaitShutDownReturned(within: Duration): UIO[Unit] =
    ZIO
      .fromCompletableFuture(
        cycleLock
          .synchronized(lastEnded)
          .thenApply[AnyRef](_ => null)
          .completeOnTimeout(null, within.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      )
      .ignore

  /** Records that the SDK queued a shutdown of this wrapper behind the registration whose `initialize()` completes
    * `replacingCall`: the binding of that registration replaced this wrapper in a slot no other slot held it in, so the
    * SDK's `shutDownOld` will reach it once that call returns. The entry clears on the next `shutdown()` the wrapper
    * receives, or when `replacingCall` completes exceptionally, since the SDK skips the shutdown then. Nothing is
    * recorded for a call that already failed.
    */
  private[openfeature] def oweSdkShutDown(replacingCall: CompletableFuture[Unit]): Unit = {
    cycleLock.synchronized {
      if (!replacingCall.isCompletedExceptionally) {
        if (owed.isEmpty) owedCleared = new CompletableFuture[Unit]()
        owed = replacingCall :: owed
      }
    }
    replacingCall.whenComplete((_, failure) => if (failure != null) withdrawSdkShutDown(replacingCall)): Unit
  }

  /** Records that a registration whose `initialize()` completes `replacingCall` replaced this wrapper in a slot while
    * another slot held it: the SDK then decides, once that call returns, whether to shut the wrapper's shared
    * registration down, and shuts it down if no slot holds it by then. The entry is dropped when `replacingCall` fails,
    * since the SDK decides nothing then; otherwise it counts until the window [[sdkShutDownUndecided]] is asked about
    * has passed since the call returned. A `shutdown()` does not clear it: several such decisions can be pending under
    * one registration, and the first to arrive says nothing about the others. Nothing is recorded for a call that
    * already failed.
    */
  private[openfeature] def noteSharedReplacement(replacingCall: CompletableFuture[Unit]): Unit = {
    val returnedAt = new java.util.concurrent.atomic.AtomicLong(0L)
    cycleLock.synchronized {
      // An entry the SDK skipped the shutdown of is never cleared by one; it stops mattering long before a minute.
      val stale = java.lang.System.nanoTime() - 60.seconds.toNanos
      undecided = undecided.filter { case (_, at) => at.get() == 0L || at.get() > stale }
      if (!replacingCall.isCompletedExceptionally) undecided = (replacingCall, returnedAt) :: undecided
    }
    replacingCall.whenComplete { (_, failure) =>
      if (failure != null) withdrawSharedReplacement(replacingCall)
      else returnedAt.compareAndSet(0L, java.lang.System.nanoTime()): Unit
    }: Unit
  }

  /** Marks `replacingCall`'s entry as returned now: its binding reused a registration, so the SDK runs no
    * `initialize()` for it and decides the shutdown at once.
    */
  private[openfeature] def sharedReplacementDecided(replacingCall: CompletableFuture[Unit]): Unit =
    cycleLock.synchronized {
      undecided.find(_._1 eq replacingCall).foreach(_._2.compareAndSet(0L, java.lang.System.nanoTime()): Unit)
    }

  /** Drops the entry [[noteSharedReplacement]] made for `replacingCall`: its binding did not happen. */
  private[openfeature] def withdrawSharedReplacement(replacingCall: CompletableFuture[Unit]): Unit =
    cycleLock.synchronized { undecided = undecided.filterNot(_._1 eq replacingCall) }

  /** Whether the SDK may still be deciding a shutdown of this wrapper's shared registration that a sibling slot's swap
    * queued: a replacing call is still running, or returned less than `within` ago. A slot that binds the wrapper again
    * under a new registration meanwhile would have it shut down once installed. A bound, not a certainty: the SDK
    * thread decides after the call returns and READY is written, so one that stalls longer than `within` there is not
    * covered.
    */
  private[openfeature] def sdkShutDownUndecided(within: Duration): Boolean = {
    val now = java.lang.System.nanoTime()
    cycleLock.synchronized(undecided.exists { case (call, returnedAt) =>
      !call.isCompletedExceptionally && {
        val at = returnedAt.get()
        at == 0L || now - at < within.toNanos
      }
    })
  }

  /** Drops the entry [[oweSdkShutDown]] made for `replacingCall`: its binding did not happen, so the SDK queued
    * nothing.
    */
  private[openfeature] def withdrawSdkShutDown(replacingCall: CompletableFuture[Unit]): Unit =
    cycleLock.synchronized {
      owed = owed.filterNot(_ eq replacingCall)
      if (owed.isEmpty) owedCleared.complete(()): Unit
    }

  /** Whether the SDK still owes this wrapper a shutdown it queued when a registration replaced it: installing it now
    * would let that shutdown close it once installed. A call that has failed owes nothing, even before its entry is
    * dropped: a swap waiting on that call wakes before the entry's cleanup runs, and its rollback reads this.
    */
  private[openfeature] def sdkShutDownOwed: Boolean =
    cycleLock.synchronized(owed.exists(!_.isCompletedExceptionally))

  /** Waits until the SDK owes this wrapper no shutdown, at most `within`; at once if it owes none. On a wall clock,
    * like every wait on the SDK. Interrupting it cancels nothing shared.
    */
  private[openfeature] def awaitSdkShutDownOwed(within: Duration): UIO[Unit] =
    ZIO
      .fromCompletableFuture(
        cycleLock
          .synchronized(owedCleared)
          .thenApply[AnyRef](_ => null)
          .completeOnTimeout(null, within.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      )
      .ignore

  // Completes when this cycle's shutdown has finished, whether it has yet to start, is running or is done.
  private def cycleShutDown: CompletableFuture[Unit] = cycleLock.synchronized(if (shutDown) lastEnded else shutDowns)

  /** Whether this cycle's shutdown has finished: a provider `shutdown()` still running does not count. */
  private[internal] def shutDownFinished: Boolean = cycleShutDown.isDone

  /** Waits for this cycle's shutdown to finish, at most `within` and no longer than `cutShort` stays incomplete. On a
    * wall clock, like every wait on the SDK. Interrupting it cancels nothing shared.
    */
  private[openfeature] def awaitShutDown(
    within: Duration,
    cutShort: CompletableFuture[AnyRef] = new CompletableFuture[AnyRef]()
  ): UIO[Unit] =
    ZIO
      .fromCompletableFuture(
        CompletableFuture
          .anyOf(cycleShutDown, cutShort)
          .completeOnTimeout(null, within.toMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
      )
      .ignore

  override def initialize(context: OFEvaluationContext): Unit = {
    at(LifecycleProbe.Point.InitEntering)
    observeInit(None)(current.get().initialize(context))
  }

  override def initialize(context: OFEvaluationContext, domain: String): Unit = {
    at(LifecycleProbe.Point.InitEntering)
    observeInit(Option(domain))(current.get().initialize(context, domain))
  }

  /** Reaches the provider once per cycle, then stops that cycle's lane and releases the event attachment, unless a new
    * cycle took it over meanwhile. Cancels a call the SDK was handed and has not started, in every cycle, and refuses a
    * retry decided before it: the provider is never initialized after its shutdown.
    */
  override def shutdown(): Unit =
    // Only the SDK reaches the wrapper through here; the library calls shutDownByLibrary. Whichever registration this
    // call is for, it is the shutdown the SDK owed: a no-op call clears it too. Cleared once the cycle's shutdown has
    // returned, not before it starts: a binding that waits on the mark would otherwise find neither it nor a shutdown
    // running, and have its call cancelled by this one.
    if (!java.lang.Boolean.TRUE.equals(resetting.get())) {
      try endCycle()
      finally
        cycleLock.synchronized {
          owed = Nil
          owedCleared.complete(()): Unit
        }
    }

  /** Runs `body`, in which a `shutdown()` on this thread does nothing: the SDK's state manager reaches the wrapper's
    * `shutdown()` when the registry resets the registration of a cycle the library already shut down, and that call is
    * neither a shutdown of the provider nor the one the SDK owes.
    */
  private[openfeature] def resettingRegistration[A](body: => A): A = {
    val outer = resetting.get()
    resetting.set(java.lang.Boolean.TRUE)
    try body
    finally if (outer == null) resetting.remove() else resetting.set(outer)
  }

  /** The library's own shutdown of the wrapper: it ends the cycle as the SDK's `shutdown()` does, but leaves any
    * shutdown the SDK still owes the wrapper owed, so installing it again stays refused until that call arrives.
    */
  private[openfeature] def shutDownByLibrary(): Unit = endCycle()

  /** How many shutdowns the wrapper has received, the library's and the SDK's, including those it absorbed. */
  private[openfeature] def shutdownsReceived: Long = cycleLock.synchronized(received)

  /** Runs `body`, in which an `initialize()` on this thread is refused, as a cancelled call is, if the wrapper has
    * received a shutdown since it had received `seen`: a retry decided before a shutdown never initializes the provider
    * after it.
    */
  private[openfeature] def unlessShutDownSince[A](seen: Long)(body: => A): A = {
    val outer = retryFence.get()
    retryFence.set(seen)
    try body
    finally if (outer == null) retryFence.remove() else retryFence.set(outer)
  }

  private def endCycle(): Unit = {
    val ended = cycleLock.synchronized {
      received += 1
      // A call the SDK was handed but has not started would otherwise initialize the provider after this shutdown, and
      // nothing would shut it down again. A wrapper already shut down cancels it too.
      val queued = attempt.get()
      if (queued.submitted && !queued.entered) queued.cancel()
      // Before the lane closes, so its bounded drain does not wait on the call it cancelled: the held events are dropped.
      releaseIfFree()
      if (shutDown) None
      else {
        shutDown = true
        // The delegate too: switchTo refuses from here until the next cycle, so it is the one this shutdown reaches.
        val cycle = (current.get(), lane.get(), shutDowns, generation)
        lastEnded = shutDowns
        shutDowns = new CompletableFuture[Unit]()
        // Dropped with the rest of the lane if it is still held back.
        announced.complete(()): Unit
        Some(cycle)
      }
    }
    ended.foreach { case (target, cycleLane, signal, cycle) =>
      val call = ManagedProvider.shutdownCalls.incrementAndGet()
      at(LifecycleProbe.Point.ProviderShutDown(call, target, Thread.currentThread().getName))
      try {
        val failure = try { target.shutdown(); None }
        catch { case e: Throwable => Some(e) }
        try at(LifecycleProbe.Point.ShutdownReturned(call, ok = failure.isEmpty))
        finally failure.foreach(throw _)
      } finally
        // Completed whatever the cleanup throws: an uncompleted signal reads as a shutdown() still running for good.
        try {
          cycleLane.close()
          cycleLock.synchronized {
            if (generation == cycle && attached.compareAndSet(true, false)) EventProviderAccess.detach(target)
          }
        } finally signal.complete(()): Unit
    }
  }

  private def observeInit(domain: Option[String])(body: => Unit): Unit = {
    val k = key(domain)
    // Counted before it enters its attempt, so a reader never sees it neither queued nor in flight.
    inFlight.computeIfAbsent(k, _ => new AtomicInteger(0)).incrementAndGet()
    val fence = retryFence.get()
    val claim = cycleLock.synchronized {
      val armed = attempt.get()
      // Decided under the lock a shutdown cancels under: a call either entered first, or finds itself cancelled.
      val decided =
        if (fence != null && fence.longValue != received) Left(None)
        else if (armed.cancelled && !armed.outcome.isDone && armed.enter()) {
          // Its registration never serves: nothing reported so far may move it off ERROR.
          epoch = new AnyRef
          Left(Some(armed))
        } else {
          // Carried to runAttempt, which ends the attempt with it: thrown here, the call would stay counted as running.
          val unattached =
            try { startCycle(); None }
            catch { case e: Throwable => Some(e) }
          // A second initialize() alongside a running one, or one after the last completed, gets an attempt of its own.
          val entered =
            if (!armed.outcome.isDone && armed.enter()) armed
            else {
              val fresh = new Attempt
              fresh.enter(): Unit
              attempt.set(fresh)
              fresh
            }
          settled = null
          startedIn = null
          running = if (StatusAfterInit.isStatedBy(current.get())) entered else null
          Right((entered, unattached))
        }
      // The SDK has read the registration's state by now; events the provider emits from here, inside its initialize()
      // too, reach the slot as they always did.
      releaseIfFree()
      decided
    }
    // A cancelled attempt has one caller: within an API the SDK makes one call per registration, and a second
    // binding is refused while this one is unfinished. A fenced retry has no attempt of its own to complete.
    claim match {
      case Left(cancelled)              => refuseCancelled(k, cancelled)
      case Right((current, unattached)) =>
        runAttempt(k, current) {
          unattached.foreach(e => throw e)
          body
        }
    }
  }

  // A cancelled call starts no cycle and never reaches the provider. It is not counted as started or ended, so the
  // provider does not read as initialized; it fails as a call that threw, which the SDK reports for the registration.
  private def refuseCancelled(k: String, cancelled: Option[Attempt]): Unit = {
    val target  = delegate
    val failure = new ManagedProvider.ShutDownBeforeInitialize(target)
    try at(LifecycleProbe.Point.InitOutcome(target, ok = false))
    finally {
      inFlight.get(k).decrementAndGet()
      cancelled.foreach(_.outcome.completeExceptionally(failure))
      at(LifecycleProbe.Point.InitReturned)
    }
    throw failure
  }

  private def runAttempt(k: String, current: Attempt)(body: => Unit): Unit = {
    started.incrementAndGet()
    val target = delegate
    at(LifecycleProbe.Point.InitEntered)
    val failure =
      try { body; None }
      catch { case e: Throwable => Some(e) }
    // Recorded before the in-flight count drops: a swap's admission reads that count, so a swap admitted once it has
    // dropped finds the outcome already recorded.
    try
      try at(LifecycleProbe.Point.InitOutcome(target, ok = failure.isEmpty))
      finally settle(current, target, ok = failure.isEmpty)
    finally {
      // Before the in-flight count drops, so no reader sees a call neither running nor ended.
      ended.incrementAndGet()
      inFlight.get(k).decrementAndGet()
      failure match {
        case None => current.outcome.complete(())
        // A StackOverflowError is carried: a fiber that reads the outcome would die on it, not fail.
        case Some(e) => current.outcome.completeExceptionally(ProviderCalls.carry(e))
      }
      at(LifecycleProbe.Point.InitReturned)
    }
    failure.foreach(e => throw e)
  }

  // `call` has ended. When it returned normally the SDK is about to write READY for it: a status of the provider's own
  // is read under cycleLock, which orders it against what the provider reports later, as in switchTo, and enqueued to
  // follow that write.
  private def settle(call: Attempt, target: OFFeatureProvider, ok: Boolean): Unit = cycleLock.synchronized {
    if (running eq call) {
      running = null
      call.failed = !ok
    }
    if (ok && !shutDown) {
      initialized = true
      // Another call has entered since, or the wrapper was switched: that one's status counts.
      if ((attempt.get() eq call) && (current.get() eq target))
        StatusAfterInit.of(target).foreach { status =>
          if (call.manager == null) call.manager = registration
          settled = call
          startedIn =
            if (status.state == ProviderState.ERROR || status.state == ProviderState.FATAL) status.state else null
          // Unless the provider has reported that same status itself during the call: it is on the lane already.
          if (status.state != ProviderState.READY && status.state != call.reported)
            ManagedProvider.announcement(status.state).foreach { case (event, details) =>
              status.message.orElse(Some("")).filter(_ => event == ProviderEvent.PROVIDER_ERROR).foreach(lastError.set)
              slotState = status.state
              call.stated = status.state
              enqueueStatus(lane.get(), event, Option(status.details).getOrElse(details), () => ())
            }
        }
    }
  }

  // Under cycleLock. `statusAnnounced` waits for a status the lane holds back until the SDK's READY has been seen.
  private def enqueueStatus(
    on: OrderedEmitter,
    event: ProviderEvent,
    details: ProviderEventDetails,
    delivered: () => Unit
  ): Unit =
    reportedNow match {
      case call: Attempt if !call.written && !shutDown =>
        val earlier = announced
        val done    = new CompletableFuture[Unit]()
        done.thenRun(() => earlier.complete(()): Unit): Unit
        announced = done
        on.enqueue(
          event,
          details,
          () => {
            delivered()
            done.complete(()): Unit
          },
          call
        )
      case tag => on.enqueue(event, details, delivered, tag)
    }

  // Under cycleLock, for every initialize() that enters: a new epoch, and the provider's events attached again for it,
  // so a callback the emitter runs late is told apart. After a shutdown, a new cycle too, with a fresh lane; a shutdown
  // that overlaps this initialize() has not detached the last cycle's callback, and never will. Throws when something
  // else has taken the provider's event channel.
  private def startCycle(): Unit = {
    epoch = new AnyRef
    if (attached.compareAndSet(true, false)) EventProviderAccess.detach(current.get())
    if (shutDown) {
      shutDown = false
      generation += 1
      val cycle = generation
      slotState = null
      initialized = false
      muted = false
      lane.set(new OrderedEmitter((e, d, at) => emitWhenReleased(cycle, at, e, d)))
    }
    attachDelegate()
  }

  /** Whether the current cycle's event lane still runs its thread. */
  private[openfeature] def laneRunning: Boolean = lane.get().isRunning

  private def attachDelegate(): Unit =
    cycleLock.synchronized {
      if (!attached.get()) {
        attachEvents(current.get())
        attached.set(true)
      }
    }

  // Under cycleLock. The callback acts for this cycle and `provider` only: an event the provider's emitter delivers
  // after a new cycle started, or after a switch away from `provider`, is dropped, and so is a status it delivers after
  // a later initialize() entered. Checked and enqueued under cycleLock, so none of these can happen in between; the
  // event's message and error code are read before, so the provider's code never runs under the lock.
  private def attachEvents(provider: OFFeatureProvider): Unit = {
    val boundGeneration = generation
    val boundLane       = lane.get()
    val boundEpoch      = epoch
    EventProviderAccess.attach(
      provider,
      (event, details) => {
        val message =
          if (event == dev.openfeature.sdk.ProviderEvent.PROVIDER_ERROR)
            Some(Option(details).flatMap(d => Option(d.getMessage)).getOrElse(""))
          else None
        // Only a provider that states its own status needs FATAL told from ERROR.
        val fatal = StatusAfterInit.isStatedBy(provider) && ManagedProvider.reportsFatal(event, details)
        cycleLock.synchronized {
          val status     = ManagedProvider.stateAfter(event)
          val superseded = status.isDefined && (epoch ne boundEpoch)
          if (generation == boundGeneration && !muted && (current.get() eq provider) && !superseded) {
            // Recorded before the event reaches the slot, so a wait that reads the slot's ERROR finds its message.
            message.foreach(lastError.set)
            status match {
              case None        => boundLane.enqueue(event, details, () => (), reportedNow)
              case Some(state) =>
                slotState = state
                if (state != ProviderState.ERROR) startedIn = null
                val call     = attempt.get()
                val reported = if (fatal) ProviderState.FATAL else state
                if (running eq call) call.reported = reported
                // The provider's own event for the status its call returned with, which that call's end has sent
                // already.
                val repeated = (settled eq call) && call.stated == reported
                call.stated = null
                // Not when the lane dropped it because the call has failed.
                val delivered: () => Unit =
                  if (state == ProviderState.STALE && call.entered && !call.outcome.isDone)
                    () => { if (!call.failed) call.stale.complete(()): Unit }
                  else () => ()
                if (!repeated) enqueueStatus(boundLane, event, details, delivered)
            }
          }
        }
      }
    )
  }

  private def at(point: => LifecycleProbe.Point): Unit =
    if (!(probe eq LifecycleProbe.none))
      Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(probe.at(point)).getOrThrowFiberFailure())

  private def key(domain: Option[String]): String = domain.getOrElse("")

  private def awaitStage(f: CompletableFuture[Unit]): Task[Unit] =
    ZIO.fromCompletableFuture(f.thenApply[Unit](_ => ())).mapError(ProviderCalls.unwrap)

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = current.get().getMetadata

  @scala.annotation.nowarn("msg=deprecated")
  override def getState: ProviderState = current.get().getState

  override def getProviderHooks = current.get().getProviderHooks

  override def isDomainScoped(): Boolean = current.get().isDomainScoped()

  override def track(eventName: String, context: OFEvaluationContext, details: TrackingEventDetails): Unit =
    current.get().track(eventName, context, details)

  override def getBooleanEvaluation(
    key: String,
    defaultValue: java.lang.Boolean,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] = current.get().getBooleanEvaluation(key, defaultValue, ctx)

  override def getStringEvaluation(
    key: String,
    defaultValue: String,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[String] = current.get().getStringEvaluation(key, defaultValue, ctx)

  override def getIntegerEvaluation(
    key: String,
    defaultValue: java.lang.Integer,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Integer] = current.get().getIntegerEvaluation(key, defaultValue, ctx)

  override def getLongEvaluation(
    key: String,
    defaultValue: java.lang.Long,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Long] = current.get().getLongEvaluation(key, defaultValue, ctx)

  override def getDoubleEvaluation(
    key: String,
    defaultValue: java.lang.Double,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Double] = current.get().getDoubleEvaluation(key, defaultValue, ctx)

  override def getObjectEvaluation(
    key: String,
    defaultValue: Value,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[Value] = current.get().getObjectEvaluation(key, defaultValue, ctx)
}

private[openfeature] object ManagedProvider {

  // Numbers every shutdown() call the wrappers make, for the probe points that bracket one.
  private val shutdownCalls = new java.util.concurrent.atomic.AtomicLong(0L)

  /** One `initialize()` of the wrapper and the registrations waiting on it. */
  final private[internal] class Attempt {

    /** Completes when the call returns, failing with what it threw. */
    val outcome = new CompletableFuture[Unit]()

    /** Completes once a `PROVIDER_STALE` the provider reported during the call has reached the slot: the SDK reports
      * the slot STALE from then, before the call returns.
      */
    val stale = new CompletableFuture[Unit]()

    private val started = new AtomicBoolean(false)

    /** Whether an `initialize()` has entered this attempt. */
    def entered: Boolean = started.get()

    private[ManagedProvider] def enter(): Boolean = started.compareAndSet(false, true)

    private val handed = new java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether a binding handed the SDK a registration whose `initialize()` comes into this attempt. Never cleared: a
      * submitted attempt is entered by that call, or superseded once it has entered or ended.
      */
    def submitted: Boolean = handed.get()

    private val replaced = new AtomicBoolean(false)

    /** Whether a binding that handed the SDK this attempt's call replaced a provider in its own slot. The SDK shuts
      * that provider down from the binding's own task once the call has ended, even when another slot's task made the
      * call and it threw. Never cleared, like [[submitted]].
      */
    def replacing: Boolean = replaced.get()

    private val cancelledFlag = new AtomicBoolean(false)

    /** Whether a shutdown reached the provider after a binding handed the SDK this attempt's call and before the call
      * entered: the call then fails without reaching the provider. Never cleared.
      */
    def cancelled: Boolean = cancelledFlag.get()

    private[ManagedProvider] def cancel(): Unit = cancelledFlag.set(true)

    private val holding = new AtomicBoolean(false)

    /** Whether the wrapper holds its events while this attempt's call is queued: a binding handed it a new manager. */
    def holdsEvents: Boolean = holding.get()

    private[ManagedProvider] def holdEvents(): Unit = holding.set(true)

    // Guarded by the wrapper's cycleLock. The SDK's state manager this call runs for, once known, and whether the SDK
    // has been seen to have written READY to it after the call.
    private[ManagedProvider] var manager: AnyRef  = null
    private[ManagedProvider] var written: Boolean = false

    // Guarded by the wrapper's cycleLock. The last status the provider reported while this call ran, for a provider
    // that states the status it came up with; null for none.
    private[ManagedProvider] var reported: ProviderState = null

    // Guarded by the wrapper's cycleLock. The status sent when this call returned, until the provider reports one; null
    // for none.
    private[ManagedProvider] var stated: ProviderState = null

    // Whether such a provider's call has thrown. Set under cycleLock, read on the lane's thread.
    @volatile private[ManagedProvider] var failed: Boolean = false

    private[internal] def submit(replacing: Boolean): Unit = {
      if (replacing) replaced.set(true)
      handed.set(true)
    }
  }

  /** What the lane's emit step decided: the emission went out, or was dropped; it waits for a binding to record what it
    * handed the SDK; or it waits for the SDK to write READY.
    */
  sealed private trait Emit
  private object Emit {
    final case class Sent(awaitable: Awaitable)              extends Emit
    final case class Held(released: CompletableFuture[Unit]) extends Emit
    case object Unwritten                                    extends Emit
  }

  // The usual wait for the SDK's write is microseconds, so it starts short; a long one should not spin.
  private val MinWritePollNanos = 20000L
  private val MaxWritePollNanos = 5000000L

  /** What [[ManagedProvider.switchTo]] did: the delegate it replaced, which the caller shuts down, and the state it had
    * the wrapper's lane announce for the next delegate, if any; `delivered` completes once the SDK has applied, or
    * dropped, that announcement and everything the replaced delegate reported before it.
    */
  final case class Switched(
    replaced: OFFeatureProvider,
    announced: Option[ProviderState],
    delivered: CompletableFuture[Unit]
  )

  /** The state the SDK's state manager takes for a provider event, as far as a switch needs it: READY, STALE, or ERROR
    * (FATAL too: neither is READY); none for a configuration change. The provider's details are not read.
    */
  private def stateAfter(event: ProviderEvent): Option[ProviderState] = event match {
    case ProviderEvent.PROVIDER_READY => Some(ProviderState.READY)
    case ProviderEvent.PROVIDER_STALE => Some(ProviderState.STALE)
    case ProviderEvent.PROVIDER_ERROR => Some(ProviderState.ERROR)
    case _                            => None
  }

  private def reportsFatal(event: ProviderEvent, details: ProviderEventDetails): Boolean =
    event == ProviderEvent.PROVIDER_ERROR && details != null &&
      details.getErrorCode == dev.openfeature.sdk.ErrorCode.PROVIDER_FATAL

  /** The emission that moves a state manager to `state`; none for NOT_READY, which an initialized provider never reads.
    */
  private def announcement(state: ProviderState): Option[(ProviderEvent, ProviderEventDetails)] =
    state match {
      case ProviderState.READY => Some(ProviderEvent.PROVIDER_READY -> ProviderEventDetails.builder().build())
      case ProviderState.STALE => Some(ProviderEvent.PROVIDER_STALE -> ProviderEventDetails.builder().build())
      case ProviderState.ERROR => Some(ProviderEvent.PROVIDER_ERROR -> ProviderEventDetails.builder().build())
      case ProviderState.FATAL =>
        Some(
          ProviderEvent.PROVIDER_ERROR ->
            ProviderEventDetails.builder().errorCode(dev.openfeature.sdk.ErrorCode.PROVIDER_FATAL).build()
        )
      case _ => None
    }

  /** What a call the SDK was handed fails with when a shutdown reached the provider before the call entered: the call
    * does not reach the provider, so the provider is never initialized after its shutdown.
    */
  final class ShutDownBeforeInitialize(provider: OFFeatureProvider)
      extends GeneralError(
        s"'${scala.util.Try(ProviderNames.of(provider)).getOrElse(zio.openfeature.FeatureFlags.UnknownProviderName)}' " +
          "was shut down before its initialize() started"
      )

  /** What [[ManagedProvider.arm]] hands a registration: its attempt and its cycle's shutdown signal. */
  final private[internal] class Armed(val attempt: Attempt, val shutDown: CompletableFuture[Unit])

  /** The live wrapper of each provider instance, by identity, held weakly: one wrapper per provider in the JVM, so two
    * instances that share an API and register the same provider share its registration as the SDK always did, and a
    * provider registered again after a shutdown keeps its wrapper.
    */
  private val wrappers = new java.util.WeakHashMap[IdentityKey, java.lang.ref.WeakReference[ManagedProvider]]()

  /** A key equal only to a key for the same instance: `WeakHashMap` compares keys with `equals`. The wrapper holds the
    * provider strongly, so the key lives as long as the wrapper does.
    */
  final private[internal] class IdentityKey(val provider: OFFeatureProvider) {
    override def hashCode: Int               = java.lang.System.identityHashCode(provider)
    override def equals(other: Any): Boolean = other match {
      case k: IdentityKey => k.provider eq provider
      case _              => false
    }
  }

  /** The wrapper around `provider`, made on first use; `provider` itself when it already is one. Throws
    * `IllegalStateException` when `provider` is an `EventProvider` already attached elsewhere, as the SDK's
    * registration would. `probe` applies to a wrapper made by this call.
    */
  def apply(provider: OFFeatureProvider, probe: LifecycleProbe = LifecycleProbe.none): ManagedProvider =
    provider match {
      case managed: ManagedProvider => managed
      case other                    =>
        wrappers.synchronized {
          val key = new IdentityKey(other)
          Option(wrappers.get(key)).flatMap(ref => Option(ref.get())).getOrElse {
            val made = new ManagedProvider(other, probe, switchable = false)
            wrappers.put(made.cacheKey, new java.lang.ref.WeakReference(made)): Unit
            made
          }
        }
    }

  /** A wrapper starting on `initial` that [[ManagedProvider.switchTo]] can point elsewhere. Never found by the provider
    * it wraps: what it delegates to changes, so it is nobody's wrapper but its creator's.
    */
  def switchable(initial: OFFeatureProvider, probe: LifecycleProbe = LifecycleProbe.none): ManagedProvider = {
    val made = new ManagedProvider(initial, probe, switchable = true)
    wrappers.synchronized(wrappers.put(made.cacheKey, new java.lang.ref.WeakReference(made))): Unit
    made
  }

  /** The wrappers whose pending shutdown reaches `provider` or a provider inside it, each with the first such provider:
    * installing `provider` now would let that shutdown close it. The wrappers are copied under their lock; what they
    * hold is read outside it.
    */
  private[openfeature] def closing(provider: OFFeatureProvider): List[(ManagedProvider, OFFeatureProvider)] = {
    val live    = wrappers.synchronized(wrappers.values().asScala.toList.flatMap(ref => Option(ref.get())))
    val pending = live.filter(_.shutDownPending)
    if (pending.isEmpty) Nil
    else {
      val incoming = Collections.newSetFromMap(new IdentityHashMap[OFFeatureProvider, java.lang.Boolean]())
      ProviderWrapper.reach(provider)(_.wrapped).foreach(p => incoming.add(p): Unit)
      pending.flatMap { outer =>
        ProviderWrapper.reach(outer)(_.yetToShutDown).find(incoming.contains(_)).map(inner => outer -> inner)
      }
    }
  }

  /** The refusal for installing `provider` while an earlier `shutdown()` of it still runs, or while the SDK has yet to
    * run the shutdown it queued when a registration replaced it: either would close it once installed. One message for
    * a swap and a build alike.
    */
  def stillShuttingDown(provider: OFFeatureProvider): IllegalStateException =
    new IllegalStateException(
      s"'${scala.util.Try(ProviderNames.of(provider)).getOrElse(zio.openfeature.FeatureFlags.UnknownProviderName)}' is still shutting down from an earlier registration, or the OpenFeature SDK has yet to " +
        "run the shutdown it queued then; it cannot be installed again until that shutdown has run, so retry once it has"
    )

  /** The wrapper around `provider` if one exists, without making one. */
  def existing(provider: OFFeatureProvider): Option[ManagedProvider] = provider match {
    case managed: ManagedProvider => Some(managed)
    case other                    =>
      wrappers.synchronized(Option(wrappers.get(new IdentityKey(other))).flatMap(ref => Option(ref.get())))
  }

  /** The provider behind a wrapper (for a switchable one, its current delegate), or `provider` itself. Peels one
    * wrapper only.
    */
  def unwrap(provider: OFFeatureProvider): OFFeatureProvider = provider match {
    case managed: ManagedProvider => managed.delegate
    case other                    => other
  }
}
