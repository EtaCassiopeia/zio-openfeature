package zio.openfeature.internal

import java.util.{ArrayList, Collections, HashMap}
import java.util.concurrent.{Callable, CountDownLatch, ExecutionException, Executors, Future}
import java.util.function.{BiFunction, Function => JFunction}

import dev.openfeature.sdk.{
  Awaitable,
  ClientMetadata,
  ErrorCode => OFErrorCode,
  EventProviderAccess,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider => OFFeatureProvider,
  FlagEvaluationDetails,
  FlagValueType,
  Hook => OFHook,
  HookContext => OFHookContext,
  Metadata => OFMetadata,
  MultiProviderHookExecutor,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  TrackingEventDetails => OFTrackingEventDetails
}
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError, OpenFeatureError}
import dev.openfeature.sdk.multiprovider.{MultiProvider, MultiProviderMetadata, Strategy => SdkStrategy}
import zio.{Runtime, Unsafe}
import zio.openfeature.MultiProviderStrategy
import zio.openfeature.internal.LifecycleProbe.Point

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._
import scala.util.Try

/** The SDK's `MultiProvider` with a `getLongEvaluation` that runs the strategy over each child's own long getter.
  *
  * The SDK's `MultiProvider` (1.23.0) overrides the boolean, string, integer, double and object getters but not the
  * long one, so a long read falls to the interface default, which goes through `getDoubleEvaluation`: each child's
  * double getter, inexact past 2^53 and a `TYPE_MISMATCH` for integer values in every provider this library ships.
  *
  * This subclass adds the missing getter with public SDK API only, mirroring what the SDK does for the other five
  * types: a provider hook records the caller's client metadata and hints in a thread-local (`before`) and clears it
  * (`finallyAfter`), and each child is evaluated through `MultiProviderHookExecutor`, so the child's own provider hooks
  * run and see `FlagValueType.LONG` and the caller's client. It also forwards `track` to every child, which the SDK's
  * `MultiProvider` drops.
  *
  * It also does what the specification's Multi-Provider appendix asks of a multi-provider's status, which the SDK's
  * `MultiProvider` (1.23.0) does not: it never attaches to its children, so their events went nowhere. Each child that
  * is an `EventProvider` is attached while the chain is initialized; its status is tracked the way the SDK tracks a
  * provider's (`NOT_READY`, then `READY` once its own `initialize()` succeeds, then whatever its events say), and the
  * chain's own status is the worst of them, by the appendix's precedence `FATAL` > `NOT_READY` > `ERROR` > `STALE` >
  * `READY`. So a chain can come up in another status than `READY`, which it states in [[statusAfterInit]]. A child's
  * status event is re-emitted, with that child's details, only when it changes the chain's status; a configuration
  * change is re-emitted either way, unless the chain was shut down since. `getState` reports the chain's status. A
  * chain shut down and initialized again, as a retry of a failed initialization does, keeps forwarding its children's
  * events. Its children shut down at the same time, so one whose `shutdown()` never returns keeps none of the others
  * from shutting down.
  *
  * It calls its children's `initialize()` itself, as the SDK's `MultiProvider` would, because it has to know where each
  * call is: a child that has not started when the chain is shut down is not initialized any more, and one that comes up
  * after that is shut down by the chain's next `shutdown()`. Unlike the SDK's, its `initialize()` fails with a member's
  * own exception, a fatal one before any other.
  *
  * `probe` records the steps of `initialize()`, `shutdown()` and the event paths for a test (`formal/multiprovider`);
  * production passes [[LifecycleProbe.none]]. Most points are reached while the chain holds its lock, so that the order
  * of the records is the order of the steps: a probe may only record there, never hold the thread or call the chain.
  */
final private[openfeature] class LongAwareMultiProvider(
  providers: java.util.List[OFFeatureProvider],
  strategy: MultiProviderStrategy.Strategy,
  probe: LifecycleProbe
) extends MultiProvider(providers, MultiProviderStrategy.toSdk(strategy))
    with StatusAfterInit
    with ProviderWrapper {

  import LongAwareMultiProvider._

  def this(providers: java.util.List[OFFeatureProvider], strategy: MultiProviderStrategy.Strategy) =
    this(providers, strategy, LifecycleProbe.none)

  // The same defensive copy the super constructor makes; its own copy is private.
  private val children: java.util.List[OFFeatureProvider] =
    Collections.unmodifiableList(new ArrayList[OFFeatureProvider](providers))

  private val chainStrategy: SdkStrategy = MultiProviderStrategy.toSdk(strategy)

  private val hookExecutor = new MultiProviderHookExecutor()

  // Guards `current`, everything in a `Cycle`, `shutDowns`, how many cycles have been shut down, and `attachedTo`: the
  // members, by position, whose event channel this chain holds. Nothing waits, attaches or calls a member while holding
  // it; detaching only clears a reference.
  private val lock       = new Object
  private var shutDowns  = 0
  private var current    = new Cycle(0, children.size, shutDowns, emitFrom)
  private val attachedTo = Array.fill(children.size)(false)

  // The lanes of cycles that are over, still to be closed: guarded by `lock`. They are closed holding `closingLanes`,
  // which is taken without `lock`; nothing waits for a lane while holding `lock`.
  private var retired      = List.empty[OrderedEmitter]
  private val closingLanes = new Object

  // The rounds of member shutdowns still running, in any cycle. Guarded by `lock`.
  private var closings = List.empty[Closing]

  // Held around each `shutdown()` of a member, so that two never overlap: one per member instance, by position. Taken
  // before `lock`, never while holding it.
  private val turns: Array[Object] = {
    val members = children.asScala.toArray
    val own     = members.map(_ => new Object)
    members.map(member => own(members.indexWhere(_ eq member)))
  }

  @volatile private var metadata: OFMetadata = null

  override private[openfeature] def wrapped: List[OFFeatureProvider] = children.asScala.toList

  // Member by member, so that one whose shutdown() hangs does not hold back the others, which are long down.
  override private[openfeature] def yetToShutDown: List[OFFeatureProvider] = lock.synchronized {
    val cycle = current
    children.asScala.toList.zipWithIndex.collect {
      case (child, i) if !cycle.down(i) || cycle.upSince(i) || leftUp(child) => child
    }
  }

  // `null` until the chain has initialized once, as the SDK's is.
  override def getMetadata: OFMetadata = metadata

  override def initialize(ctx: OFEvaluationContext): Unit = initialize(ctx, null)

  // The SDK may initialize the chain again without shutting it down first (a swap's rollback re-registers it).
  override def initialize(ctx: OFEvaluationContext, domain: String): Unit = {
    val cycle = beginCycle()
    try {
      // Before any member can report under this cycle: nothing of an earlier one arrives after that.
      closeRetiredLanes(cycle, round = false)
      attachMembers()
      initializeMembers(cycle, ctx, domain)
    } catch {
      // Whatever the failure, the members are shut down once: not again if a `shutdown()` has ended this cycle, and
      // never those of an initialization that has started since.
      case e: Throwable =>
        // It waits for no other call's round: a member's `shutdown()` may be waiting for this call to return.
        try {
          val closing = lock.synchronized {
            val made = claim(c => (c eq cycle) && !c.ended)
            at(claimed(cycle, made, failed = true, again = false, e.isInstanceOf[InterruptedException]))
            made
          }
          closing.foreach(run)
        } catch { case s: Throwable => if (s ne e) e.addSuppressed(s) }
        throw e
    }
    // The status is what the members have reported since each came up. It is not re-emitted here: the SDK writes READY
    // once this returns, over anything emitted before, so whoever called this asks for the status then. A call that
    // joined a running one and returns after it changes nothing: the owner has been told of every change since.
    val overtaken = lock.synchronized {
      if (!cycle.ended) {
        if (!cycle.running) {
          cycle.running = true
          cycle.state = aggregateOf(cycle.members.toSeq)
        }
        cycle.initializing -= 1
      }
      at(Point.ChainInitEnd(cycle.number, !cycle.ended, current.state))
      cycle.ended
    }
    // Whoever ended the cycle has shut the members down. Returning normally would make the SDK report READY over them.
    if (overtaken) throw new ShutDownDuringInitialize
  }

  // A new cycle attaches to every member again: the SDK picks an event's callback when the member reports it, so only
  // the callback can tell which cycle a late event belongs to. The old channels are released in the same step, so a
  // call that joins the new cycle does not take a member for attached.
  //
  // Overlapping calls with no `shutdown()` between them (a chain listed twice in another, or bound to two APIs) share a
  // cycle, so neither fails because the other started, and one `shutdown()` ends both.
  private def beginCycle(): Cycle = lock.synchronized {
    val joined = !current.ended && current.initializing > 0
    if (!joined) {
      attachedTo.indices.foreach(detach)
      retired = current.lane :: retired
      current = new Cycle(current.number + 1, children.size, shutDowns, emitFrom)
    }
    current.initializing += 1
    at(Point.ChainBegin(current.number, joined, current.state))
    current
  }

  private def attachMembers(): Unit =
    children.asScala.zipWithIndex.foreach { case (child, i) => attachMember(child, i) }

  // For the current cycle, whichever call this is: a newer one may have tried this member already, and been refused
  // because this call held the channel. Nothing is attached once the chain is shut down: nothing would release it.
  @tailrec
  private def attachMember(child: OFFeatureProvider, index: Int): Unit = {
    val target = lock.synchronized {
      val needed = if (current.ended || attachedTo(index)) None else Some(current)
      if (needed.isEmpty) at(Point.ChainNotAttached(current.number, index, refused = false, current.state))
      needed
    }
    target match {
      case None        => ()
      case Some(cycle) =>
        // A member whose event channel something else holds — the fallback `fromAcquireAsync` composes while its
        // switch still serves it, a provider also registered with an API, or a member listed twice — keeps it, and
        // counts here as a member that sends no events.
        val attached =
          try {
            EventProviderAccess.attach(child, (event, details) => onChildEvent(cycle, index, event, details))
            true
          } catch {
            case _: IllegalStateException =>
              lock.synchronized(at(Point.ChainNotAttached(cycle.number, index, refused = true, current.state)))
              false
          }
        val outdated = attached && lock.synchronized {
          val late = (cycle ne current) || cycle.ended
          if (late) EventProviderAccess.detach(child) else attachedTo(index) = true
          at(Point.ChainAttached(cycle.number, index, !late, current.state))
          late
        }
        if (outdated) attachMember(child, index)
    }
  }

  // As the SDK's `initialize` does, every member at once, on a pool of at most `INIT_THREADS_COUNT` threads. Unlike it,
  // a failure is thrown as the member's own exception, so the SDK sees a fatal one for what it is.
  private def initializeMembers(cycle: Cycle, ctx: OFEvaluationContext, domain: String): Unit = {
    val members   = children.asScala.toList
    val originals = new ArrayList[OFMetadata](members.size)
    members.foreach(member => originals.add(member.getMetadata))
    if (members.nonEmpty) {
      val tasks = new ArrayList[Callable[Unit]](members.size)
      members.zipWithIndex.foreach { case (member, index) =>
        tasks.add(() => initializeMember(cycle, member, index, ctx, domain))
      }
      val pool  = Executors.newFixedThreadPool(math.min(MultiProvider.INIT_THREADS_COUNT, members.size))
      val calls =
        try pool.invokeAll(tasks).asScala.toList
        finally pool.shutdown()
      failStart(cycle, calls.flatMap(initializeFailure))
    }
    metadata = MultiProviderMetadata
      .builder()
      .name(MultiProvider.getNAME)
      .originalMetadata(Collections.unmodifiableList(originals))
      .build()
  }

  // What a member's initialize() threw, without the pool's ExecutionException around it: one of the member's own stays.
  // The SDK catches `Exception` around a provider's initialize(), so anything else leaves as the cause of one.
  private def initializeFailure(call: Future[Unit]): Option[Throwable] =
    try { call.get(); None }
    catch {
      case e: ExecutionException =>
        e.getCause match {
          case own: Exception => Some(own)
          case _              => Some(e)
        }
    }

  // The chain's outcome is its worst member's, so a fatal one comes before any other failure. The others are attached
  // to it as suppressed.
  private def failStart(cycle: Cycle, failures: List[Throwable]): Unit =
    if (failures.nonEmpty) {
      val fatal = failures.find(isFatal).orElse(reportedFatal(cycle))
      rethrowFirst(fatal.toList ::: failures)(identity)
    }

  // A member that came up and then reported FATAL: nothing was thrown for it, and another member's failure must not
  // make the chain's outcome any better.
  private def reportedFatal(cycle: Cycle): Option[Throwable] = {
    val report = lock.synchronized {
      cycle.members.indices.find(i => cycle.members(i) == ProviderState.FATAL).map(i => cycle.reports(i))
    }
    report.map(r => new FatalError(r.message.getOrElse("a member of the multi-provider chain reported FATAL")))
  }

  // A member that was waiting for a thread when the chain was shut down is refused: it would come up after its own
  // shutdown().
  private def initializeMember(
    cycle: Cycle,
    member: OFFeatureProvider,
    index: Int,
    ctx: OFEvaluationContext,
    domain: String
  ): Unit = {
    val refused = lock.synchronized {
      at(Point.ChainMemberStart(cycle.number, index, cycle.ended, current.state))
      cycle.ended
    }
    if (refused) throw new ManagedProvider.ShutDownBeforeInitialize(member)
    try member.initialize(ctx, domain)
    catch {
      case e: Throwable =>
        at(Point.ChainMemberReturned(cycle.number, index, ok = false))
        throw e
    }
    at(Point.ChainMemberReturned(cycle.number, index, ok = true))
    lock.synchronized {
      // Marked on the current cycle, not this call's: a member that a newer initialization has taken over is that one's
      // to shut down.
      if (current.ended) {
        current.upSince(index) = true
        current.down(index) = false
      }
      // The member is READY now whatever it reported before, as the SDK has it for a provider on its own. Once: a
      // second return, of a member started twice, must not undo what it has reported since the first.
      if (!cycle.returned(index)) {
        cycle.returned(index) = true
        cycle.members(index) = ProviderState.READY
        if (attachedTo(index))
          StatusAfterInit.of(member).foreach { status =>
            cycle.members(index) = status.state
            cycle.reports(index) = status
          }
      }
      at(Point.ChainMemberNoted(cycle.number, index, current.state))
    }
  }

  // The first call of a cycle shuts every member down. A later one shuts down only the members that have come up since:
  // a member told to stop during its `initialize()` may come up all the same. So may a member of a nested chain, whose
  // own `initialize()` failed, so the nested chain is asked.
  //
  // Every call returns only once no member is still shutting down in its cycle or an earlier one, whichever call told
  // it to: its caller may close what the members use as soon as it returns. It fails with the failures of the members
  // it shut down itself; another call reports the others'.
  //
  // A call from inside a member's own `shutdown()` does nothing: that member is being shut down already, and the call
  // must not end an initialization that has started since, nor wait for the turn its caller holds. Nor does one from
  // inside the shutdown() of a nested chain's member: a call here may already be waiting for that nested chain.
  //
  // It shuts the members down itself rather than through `super.shutdown()`: the SDK's would also close the chain's
  // own event emitter, which nothing reopens, so a chain initialized again could no longer re-emit its members'
  // events. The emitter's threads are daemon threads that exit once idle. The members shut down at the same time, so
  // one whose shutdown() never returns keeps none of the others from shutting down; this returns once all have.
  override def shutdown(): Unit =
    if (!shuttingDown.get().exists(isWithin(_, this))) {
      val (cycle, mine) = lock.synchronized {
        val cycle = current
        val made  = claim(_ => true)
        at(claimed(cycle, made, failed = false, again = false, interrupted = false))
        (cycle, made)
      }
      // The call that ended the cycle does not look for members that came up since: that takes a further `shutdown()`.
      val again = !mine.exists(_.ends)
      rethrowFirst(settle(cycle, mine, again, Nil))(identity)
    }

  // Runs `mine`, waits for every round still running in `cycle` or an earlier one, and starts over while there is
  // anything new. The failures of the rounds it ran itself.
  @tailrec
  private def settle(
    cycle: Cycle,
    mine: Option[Closing],
    again: Boolean,
    failures: List[Throwable]
  ): List[Throwable] = {
    val failed = mine.flatMap { closing =>
      try { run(closing); None }
      catch { case e: Throwable => Some(e) }
    }
    // In one step: a round another call makes in between would be missed.
    val (next, others) = lock.synchronized {
      val next = if (again) claim(c => (c eq cycle) && c.ended) else None
      if (next.isDefined) at(claimed(cycle, next, failed = false, again = true, interrupted = false))
      val others = runningFor(cycle)
      // In the block that decides to return: a round made after it is not one this call waits for.
      if (others.isEmpty) at(Point.ChainShutdownReturned(cycle.number, current.state))
      (next, others)
    }
    if (others.isEmpty) failures ++ failed
    else {
      if (next.isEmpty) awaitAll(cycle, others)
      settle(cycle, next, again, failures ++ failed)
    }
  }

  // Shuts down the members of a round, waits for an event still on its way to the owner, and marks the round done
  // before its maker waits for anyone else's: two calls never wait for each other.
  private def run(closing: Closing): Unit =
    try
      // The members first: an owner stuck in its callback must not delay their shutdown.
      try shutDownMembers(closing)
      finally closeRetiredLanes(closing.cycle, round = true)
    finally {
      lock.synchronized { closings = closings.filterNot(_ eq closing) }
      closing.done.countDown()
    }

  // Waits through interrupts, which it passes on to the members it waits for, and returns with the caller's flag set.
  private def awaitAll(cycle: Cycle, rounds: List[Closing]): Unit = {
    var interrupted = false
    rounds.foreach { closing =>
      while (closing.done.getCount > 0)
        try closing.done.await()
        catch {
          case _: InterruptedException =>
            interrupted = true
            interruptMembers(cycle)
        }
    }
    if (interrupted) Thread.currentThread().interrupt()
  }

  // In every round the caller waits for: one of them may itself be waiting for a member's turn in another.
  private def interruptMembers(cycle: Cycle): Unit =
    lock.synchronized(runningFor(cycle)).foreach(_.interruptMembers())

  // Called holding `lock`. What a `shutdown()` of `cycle` waits for: an earlier cycle's round may still have a member
  // of this one to shut down.
  private def runningFor(cycle: Cycle): List[Closing] = closings.filter(_.cycle.number <= cycle.number)

  // Ends the current cycle if `which` holds for it, and returns the round of members to shut down, if any, which the
  // caller has to `run`. The event channels are released in the same step, so an initialize() that starts after it
  // finds every one of them free.
  private def claim(which: Cycle => Boolean): Option[Closing] = lock.synchronized {
    val cycle                                                 = current
    def round(due: List[Int], ends: Boolean): Option[Closing] = {
      val closing = new Closing(cycle, due, ends)
      closings = closing :: closings
      Some(closing)
    }
    if (!which(cycle)) None
    else if (!cycle.ended) {
      cycle.ended = true
      shutDowns += 1
      cycle.running = false
      cycle.state = ProviderState.NOT_READY
      retired = cycle.lane :: retired
      children.asScala.indices.foreach(detach)
      round(children.asScala.indices.toList, ends = true)
    } else {
      val up = cycle.upSince.indices.filter(i => cycle.upSince(i) || leftUp(children.get(i))).toList
      up.foreach { i =>
        cycle.upSince(i) = false
        cycle.down(i) = false
      }
      if (up.isEmpty) None else round(up, ends = false)
    }
  }

  // Called holding `lock`, right after `claim`.
  private def claimed(
    cycle: Cycle,
    made: Option[Closing],
    failed: Boolean,
    again: Boolean,
    interrupted: Boolean
  ): Point =
    Point.ChainClaim(
      cycle.number,
      made.exists(_.ends),
      made.fold(List.empty[Int])(_.due),
      failed,
      again,
      interrupted,
      current.state
    )

  // An effect run on an interrupted thread fails and clears the flag, so the flag is put back once the probe has run.
  private def at(point: => Point): Unit =
    if (!(probe eq LifecycleProbe.none)) {
      val interrupted = Thread.interrupted()
      try Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(probe.at(point)).getOrThrowFiberFailure())
      finally if (interrupted) Thread.currentThread().interrupt()
    }

  // Whether this chain was shut down and has a member that came up since, or one still shutting down, as after a failed
  // start of its own, which the chain around it then waits for. Not when it has been initialized again: it is then in
  // use, by this owner or another.
  private def hasMemberLeftUp: Boolean = lock.synchronized {
    current.ended && (closings.nonEmpty || current.upSince.indices.exists(i =>
      current.upSince(i) || leftUp(children.get(i))
    ))
  }

  @scala.annotation.nowarn("msg=deprecated")
  override def getState: ProviderState = lock.synchronized(current.state)

  // The SDK's MultiProvider inherits the interface's `false`. A chain with a member that serves one domain serves one
  // domain too: the SDK would otherwise bind it to a second one and never initialize the member for it.
  override def isDomainScoped(): Boolean = children.asScala.exists(_.isDomainScoped())

  override private[openfeature] def statesStatus: Boolean = true

  // With the details of the first member in that status.
  override private[openfeature] def statusAfterInit: Option[StatusAfterInit.Status] = lock.synchronized {
    val cycle = current
    if (!cycle.running) None
    else
      cycle.members.indices
        .find(i => cycle.members(i) == cycle.state)
        .flatMap(i => Option(cycle.reports(i)))
        .orElse(Some(StatusAfterInit.Status(cycle.state, null, None)))
  }

  // Called holding `lock`.
  private def detach(index: Int): Unit =
    if (attachedTo(index)) {
      attachedTo(index) = false
      EventProviderAccess.detach(children.get(index))
    }

  // Enqueued under `lock`, in the step that changes the status, so the owner receives the chain's changes in the order
  // the chain made them, whichever members caused them.
  private def onChildEvent(cycle: Cycle, index: Int, event: OFProviderEvent, details: ProviderEventDetails): Unit =
    event match {
      case OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED =>
        // Also while the chain initializes: nothing repeats a lost change, as the SDK's READY makes up for a lost
        // status. Still true after a new initialization, unless the member was shut down in between and has loaded its
        // flags again. On the current cycle's lane: this event's own cycle may have been replaced, and its lane closed.
        lock.synchronized {
          if (!current.ended && cycle.after == shutDowns) current.lane.enqueue(event, details)
          at(Point.ChainEvent(cycle.number, index, "CONFIG", current.state))
        }
      case status =>
        // Read outside `lock`: the details are the member's.
        val state = status match {
          case OFProviderEvent.PROVIDER_READY                                             => ProviderState.READY
          case OFProviderEvent.PROVIDER_STALE                                             => ProviderState.STALE
          case _ if details != null && details.getErrorCode == OFErrorCode.PROVIDER_FATAL => ProviderState.FATAL
          case _                                                                          => ProviderState.ERROR
        }
        val report = StatusAfterInit.Status(state, details, Option(details).flatMap(d => Option(d.getMessage)))
        lock.synchronized {
          // A status from before the chain was initialized again is superseded by that initialization, and one from
          // before the member's own initialize() returned by that return.
          if ((cycle eq current) && cycle.returned(index)) {
            cycle.members(index) = state
            cycle.reports(index) = report
            val next = aggregateOf(cycle.members.toSeq)
            if (cycle.running && next != cycle.state) {
              cycle.state = next
              eventFor(next).foreach(cycle.lane.enqueue(_, details))
            }
          }
          at(Point.ChainEvent(cycle.number, index, state.toString, current.state))
        }
    }

  // A lane's emit step. Once its cycle is over, what is still queued is dropped, except a configuration change when the
  // chain was initialized again without a shutdown: the owner still has to learn of that one.
  private def emitFrom(cycle: Cycle, event: OFProviderEvent, details: ProviderEventDetails): Awaitable = {
    val due = lock.synchronized {
      val due =
        cycle.after == shutDowns && (event == OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED || (cycle eq current))
      at(Point.ChainEmit(cycle.number, kindOf(event), due, current.state))
      due
    }
    if (due) emit(event, details) else Awaitable.FINISHED
  }

  // Waits for the emission on its way in each lane that is over, up to the lane's own bound. A second `close()` of a
  // lane returns at once, so the monitor is what makes an overlapping call wait as well.
  private def closeRetiredLanes(cycle: Cycle, round: Boolean): Unit = closingLanes.synchronized {
    val lanes = lock.synchronized {
      val all = retired
      retired = Nil
      all
    }
    lanes.foreach(_.close())
    at(Point.ChainLanesClosed(cycle.number, round))
  }

  private val captured = new ThreadLocal[Captured]()

  private val captureHook: OFHook[Object] = new OFHook[Object] {
    override def before(
      ctx: OFHookContext[Object],
      hints: java.util.Map[String, Object]
    ): java.util.Optional[OFEvaluationContext] = {
      captured.set(Captured(ctx.getClientMetadata, snapshot(hints)))
      java.util.Optional.empty[OFEvaluationContext]()
    }
    override def finallyAfter(
      ctx: OFHookContext[Object],
      details: FlagEvaluationDetails[Object],
      hints: java.util.Map[String, Object]
    ): Unit = captured.remove()
  }

  private val hooks: java.util.List[OFHook[_]] = {
    val all = new ArrayList[OFHook[_]](super.getProviderHooks)
    all.add(captureHook)
    Collections.unmodifiableList(all)
  }

  override def getProviderHooks: java.util.List[OFHook[_]] = hooks

  // The SDK's MultiProvider inherits FeatureProvider's no-op `track`, so the event would reach no child. Tracking has no
  // result for a strategy to pick, so every child is offered it.
  override def track(eventName: String, ctx: OFEvaluationContext, details: OFTrackingEventDetails): Unit =
    onEveryChild(_.track(eventName, ctx, details))

  // Runs `call` on every child in order, so one throwing child does not starve the rest; the first failure is rethrown
  // once all have run, carrying the others as suppressed.
  private def onEveryChild(call: OFFeatureProvider => Unit): Unit =
    rethrowFirst(children.asScala.toList.flatMap(child => Try(call(child)).failed.toOption))(identity)

  // The shutdown() of the members of a round, each instance on a daemon thread of its own: an instance listed twice is
  // shut down twice, one call after the other. A member whose thread cannot be started is shut down on the caller's
  // thread. Every failure is collected, and once every call has returned the first in member order is thrown,
  // carrying the others as suppressed. An interrupt of the caller reaches the calls still running, and the caller still
  // waits for them, as it did when they ran on its thread: a caller that closes the members' resources once this
  // returns, after the SDK interrupted its wait, must not close them under a member still shutting down. It returns
  // with its flag set. An interrupt that lands in a member running on the caller's thread is that member's to handle.
  private def shutDownMembers(closing: Closing): Unit = {
    val groups = closing.due.foldLeft(List.empty[(OFFeatureProvider, List[Int])]) { (acc, index) =>
      val child = children.get(index)
      if (acc.exists(_._1 eq child)) acc.map { case (c, is) => if (c eq child) (c, is :+ index) else (c, is) }
      else acc :+ ((child, List(index)))
    }
    val failures = new java.util.concurrent.ConcurrentHashMap[Int, Throwable]()
    // Named after the caller first: a member's shutdown is the caller's, the SDK's or the library's, as it was when it
    // ran on the caller's thread.
    val caller             = Thread.currentThread().getName
    val outer              = shuttingDown.get()
    val (threads, refused) = groups.partitionMap { case (child, indices) =>
      val name =
        try child.getMetadata.getName
        catch { case _: Throwable => "unknown" }
      val calls: Runnable = () => {
        // So that a chain this one is nested in recognises a call from this thread as well.
        shuttingDown.set(outer)
        indices.foreach(i => shutDownMember(closing.cycle, i).foreach(e => failures.put(i, e): Unit))
      }
      try {
        val t = new Thread(calls, s"$caller/multi-provider-shutdown-$name")
        t.setDaemon(true)
        closing.start(t)
        Left(t)
      } catch { case _: Throwable => Right(calls) }
    }
    // At the process's thread limit no thread starts: those members are shut down here, one after the other, once every
    // thread there is has started. One that never returns holds up only the ones after it.
    refused.foreach(_.run())
    var interrupted = false
    threads.foreach { t =>
      while (t.isAlive)
        try t.join()
        catch {
          case _: InterruptedException =>
            interrupted = true
            interruptMembers(closing.cycle)
        }
    }
    if (interrupted) Thread.currentThread().interrupt()
    failShutdown(closing.due.flatMap(i => Option(failures.get(i))))
  }

  // One member's shutdown(), after any other call to it that this chain is making. What it throws, if anything.
  private def shutDownMember(cycle: Cycle, index: Int): Option[Throwable] = turns(index).synchronized {
    // Whatever made the member come up, this call is after it.
    lock.synchronized {
      current.upSince(index) = false
      cycle.down(index) = false
      at(Point.ChainMemberShutdown(cycle.number, index, returned = false, current.state))
    }
    val outer = shuttingDown.get()
    shuttingDown.set(this :: outer)
    try {
      val failure = shutdownFailure(children.get(index))
      // Returned, whether or not it threw.
      lock.synchronized {
        cycle.down(index) = true
        at(Point.ChainMemberShutdown(cycle.number, index, returned = true, current.state))
      }
      failure
    } finally shuttingDown.set(outer)
  }

  // What a member's shutdown() throws, whatever it is: `Try` lets a LinkageError, a VirtualMachineError and an
  // InterruptedException through, which would skip the calls after it and, on a member's own thread, be lost.
  private def shutdownFailure(member: OFFeatureProvider): Option[Throwable] =
    try { member.shutdown(); None }
    catch { case e: Throwable => Some(e) }

  // The SDK catches `Exception` around a provider's shutdown(), so anything else leaves here as the cause of one: as
  // it is, it would replace the reason a chain did not start, and a release would not log it.
  private def failShutdown(failures: List[Throwable]): Unit =
    rethrowFirst(failures) {
      case e: Exception => e
      case e            => new MemberShutdownError(e)
    }

  private def rethrowFirst(failures: List[Throwable])(asThrown: Throwable => Throwable): Unit =
    failures.headOption.foreach { first =>
      val thrown = asThrown(first)
      // Children may rethrow shared or cached instances: a Throwable cannot suppress itself, and one already suppressed
      // by an earlier call must not be added again, or a cached exception's list grows with every event.
      failures.tail
        .filterNot(f => (f eq first) || thrown.getSuppressed.exists(_ eq f))
        .distinct
        .foreach(thrown.addSuppressed)
      throw thrown
    }

  override def getLongEvaluation(
    key: String,
    defaultValue: java.lang.Long,
    ctx: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Long] = {
    // Read on the calling thread, before the strategy runs, as the SDK's own getters do. Nothing captured means a
    // direct provider call with no client: fall back to the metadata and hints the SDK uses on that path.
    val current  = Option(captured.get())
    val metadata = current.fold(fallbackMetadata)(_.metadata)
    val hints    = current.fold(emptyHints)(_.hints)
    val callLong = new BiFunction[OFFeatureProvider, OFEvaluationContext, ProviderEvaluation[java.lang.Long]] {
      def apply(p: OFFeatureProvider, c: OFEvaluationContext): ProviderEvaluation[java.lang.Long] =
        p.getLongEvaluation(key, defaultValue, c)
    }
    chainStrategy.evaluate[java.lang.Long](
      children,
      key,
      defaultValue,
      ctx,
      new JFunction[OFFeatureProvider, ProviderEvaluation[java.lang.Long]] {
        def apply(child: OFFeatureProvider): ProviderEvaluation[java.lang.Long] =
          hookExecutor.execute[java.lang.Long](
            child,
            key,
            defaultValue,
            FlagValueType.LONG,
            ctx,
            metadata,
            hints,
            callLong
          )
      }
    )
  }
}

private[openfeature] object LongAwareMultiProvider {

  final private case class Captured(metadata: ClientMetadata, hints: java.util.Map[String, Object])

  final private class MemberShutdownError(error: Throwable)
      extends RuntimeException(s"a member's shutdown() threw ${error.getClass.getName}", error)

  /** What a chain's `initialize()` fails with when a `shutdown()` ended it although every member returned. Not fatal:
    * the chain can be initialized again.
    */
  final class ShutDownDuringInitialize
      extends GeneralError("the multi-provider chain was shut down while its initialize() was running")

  /** One initialization of a chain and what follows it, up to the next. All of it is guarded by the chain's `lock`.
    * Members are indexed by position: two may be equal but distinct. `after` is how many of the chain's cycles had been
    * shut down when this one started.
    */
  final private class Cycle(
    val number: Int,
    size: Int,
    val after: Int,
    emit: (Cycle, OFProviderEvent, ProviderEventDetails) => Awaitable
  ) {
    // The events this cycle sends the chain's owner, in order.
    val lane = new OrderedEmitter((event, details, _) => emit(this, event, details))
    // Shut down: no member's initialize() starts after it.
    var ended = false
    // The initialize() calls of this cycle that have not succeeded yet.
    var initializing = 0
    // Every member initialized, and not shut down. Members' status events are re-emitted only then.
    var running                       = false
    var state: ProviderState          = ProviderState.NOT_READY
    val members: Array[ProviderState] = Array.fill[ProviderState](size)(ProviderState.NOT_READY)
    // Whether the member's initialize() has returned, and the last status it reported since; `null` before one.
    val returned: Array[Boolean]               = Array.fill(size)(false)
    val reports: Array[StatusAfterInit.Status] = Array.fill[StatusAfterInit.Status](size)(null)
    // initialize() succeeded after the chain was shut down, and nothing has shut the member down since.
    val upSince: Array[Boolean] = Array.fill(size)(false)
    // The member's shutdown() has returned, and no other has been due since.
    val down: Array[Boolean] = Array.fill(size)(false)
  }

  /** One round of member shutdowns in `cycle`: the members at `due`. `ends` when the call that made it ended the cycle.
    */
  final private class Closing(val cycle: Cycle, val due: List[Int], val ends: Boolean) {
    val done = new CountDownLatch(1)

    private var threads     = List.empty[Thread]
    private var interrupted = false

    // A thread started after the interrupt gets it too.
    def start(thread: Thread): Unit = synchronized {
      thread.start()
      threads = thread :: threads
      if (interrupted) thread.interrupt()
    }

    // Once, whoever asks: the SDK interrupts all its threads together, and a second interrupt would cut short what a
    // member does after the first.
    def interruptMembers(): Unit = synchronized {
      if (!interrupted) threads.filter(_.isAlive).foreach(_.interrupt())
      interrupted = true
    }
  }

  // The chains whose member is being shut down on this thread, innermost first.
  private val shuttingDown: ThreadLocal[List[LongAwareMultiProvider]] =
    ThreadLocal.withInitial[List[LongAwareMultiProvider]](() => Nil)

  // The SDK's own test for a failure that is final.
  private def isFatal(failure: Throwable): Boolean = failure match {
    case e: OpenFeatureError => e.getErrorCode == OFErrorCode.PROVIDER_FATAL
    case _                   => false
  }

  // Called holding an outer chain's `lock`; a chain's members are fixed when it is built, so the order never reverses.
  private def leftUp(member: OFFeatureProvider): Boolean = member match {
    case nested: LongAwareMultiProvider => nested.hasMemberLeftUp
    case _                              => false
  }

  // Whether `chain` is `outer`, or nested in it at any depth.
  private def isWithin(chain: LongAwareMultiProvider, outer: LongAwareMultiProvider): Boolean =
    (chain eq outer) || outer.children.asScala.exists {
      case nested: LongAwareMultiProvider => isWithin(chain, nested)
      case _                              => false
    }

  private val emptyHints: java.util.Map[String, Object] = Collections.emptyMap[String, Object]()

  /** The chain's status for its children's: the worst, by the appendix's precedence. No children: READY. */
  private[internal] def aggregateOf(states: Seq[ProviderState]): ProviderState =
    Seq(ProviderState.FATAL, ProviderState.NOT_READY, ProviderState.ERROR, ProviderState.STALE)
      .find(states.contains)
      .getOrElse(ProviderState.READY)

  private def kindOf(event: OFProviderEvent): String = event match {
    case OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED => "CONFIG"
    case OFProviderEvent.PROVIDER_READY                 => "READY"
    case OFProviderEvent.PROVIDER_STALE                 => "STALE"
    case _                                              => "ERROR"
  }

  // A FATAL is reported as an ERROR event; the triggering child's details carry the PROVIDER_FATAL code.
  private def eventFor(state: ProviderState): Option[OFProviderEvent] = state match {
    case ProviderState.READY                       => Some(OFProviderEvent.PROVIDER_READY)
    case ProviderState.STALE                       => Some(OFProviderEvent.PROVIDER_STALE)
    case ProviderState.ERROR | ProviderState.FATAL => Some(OFProviderEvent.PROVIDER_ERROR)
    case _                                         => None
  }

  // The SDK's MultiProvider hands its children a client whose domain is its own name when nothing was captured.
  private val fallbackMetadata: ClientMetadata = new ClientMetadata {
    def getDomain: String = MultiProvider.getNAME
  }

  // An immutable copy that tolerates null keys and values, which `Map.copyOf` rejects.
  private def snapshot(hints: java.util.Map[String, Object]): java.util.Map[String, Object] =
    if (hints == null || hints.isEmpty) emptyHints
    else Collections.unmodifiableMap(new HashMap[String, Object](hints))
}
