package dev.openfeature.sdk

import java.lang.management.ManagementFactory
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.{ExecutorService, TimeUnit}

import zio.{Runtime as _, System as _, *}
import zio.openfeature.{FeatureFlags, MultiProviderStrategy}
import zio.openfeature.testkit.{FaultyProvider, TestFeatureProvider, TraceProbe}

/** One run of the multi-provider chain, on threads the scenario controls, and its trace.
  *
  * The chain is the one `FeatureFlags.multiProvider` builds. Everything in the trace is recorded while it runs: by the
  * threads that call it, by its members, and by a callback attached to it where the SDK would attach its own.
  *
  * A run starts with its members, then [[begin]], and ends with [[quiet]].
  */
final class ChainRun private ():
  private[sdk] val trace                     = new ChainTrace
  private val holds                          = new ConcurrentLinkedQueue[Hold]
  private val beforeDeliveries               = new ConcurrentHashMap[(Int, Int), () => Unit]
  @volatile private var begun: Option[Begun] = None

  final private class Begun(val chain: EventProvider, val members: List[Member], withSteps: Boolean):
    val fields      = new ChainFields(chain)
    val evaluations = new ChainEvaluations(trace, chain, fields)
    val steps       =
      val everyPositionShows = members.distinct == members && members.forall(_.isInstanceOf[EventMember])
      new ChainSteps(trace, fields, members.size, enabled = withSteps && everyPositionShows)

  private def running: Begun = begun.getOrElse(throw new IllegalStateException("the run has not begun"))

  // --- members

  /** A member that sends events. Its number is the first position it gets in the chain.
    *
    * @param ignoresInterrupt
    *   its calls go on after an interrupt
    * @param nameless
    *   it has no name yet, like a chain that has not been initialized. If something else holds its event channel, the
    *   SDK's `attach` fails with a `NullPointerException` instead of saying so (`EventProvider.java:62`)
    */
  def member(
    number: Int,
    ignoresInterrupt: Boolean = false,
    nameless: Boolean = false
  ): URIO[Scope, EventMember] =
    faulty(number).map(new EventMember(number, this, _, ignoresInterrupt, nameless))

  /** A member that is not an `EventProvider`. */
  def silentMember(number: Int): URIO[Scope, SilentMember] = faulty(number).map(new SilentMember(number, this, _))

  private def faulty(number: Int): URIO[Scope, FaultyProvider[Inner]] =
    for
      provider <- TestFeatureProvider.makeNamed(s"member-$number")
      _        <- ZIO.succeed(provider.shutdown()) // it is made READY, and a member starts down
      faulty   <- FaultyProvider.wrapScoped(new Inner(number, this, provider), s"member-$number")
    yield faulty

  // --- the chain

  /** Builds the chain over `members`, in this order. */
  def begin(members: Member*): Task[Unit] = beginWith()(members*)

  /** @param steps
    *   whether to record the chain's own steps too, if its members let them show (see [[ChainSteps]]). A scenario has
    *   to say no if a thread may record anything while another one changes the chain.
    */
  def beginWith(strategy: MultiProviderStrategy.Strategy = MultiProviderStrategy.firstMatch, steps: Boolean = true)(
    members: Member*
  ): Task[Unit] = ZIO.attempt {
    members.zipWithIndex.foreach { (member, i) =>
      require(members.indexOf(member) + 1 == member.id, s"member ${member.id} is first at another position")
      trace.record("Member", i + 1, member.setting*)
    }
    val chain = FeatureFlags.multiProvider(members.toList, strategy) match
      case chain: EventProvider => chain
      case other                => throw new IllegalStateException(s"$other sends no events")
    EventProviderAccess.attach(chain, deliver)
    val run = new Begun(chain, members.toList, steps)
    trace.carrying(() => run.fields.state ++ members.distinct.flatMap(_.state))
    begun = Some(run)
    trace.record(
      "Begin",
      "",
      "pool"      -> members.size.min(Runtime.getRuntime.availableProcessors),
      "strategy"  -> (if strategy == MultiProviderStrategy.firstMatch then "firstMatch" else "firstSuccessful"),
      "internals" -> "read",
      "outcomes"  -> "named",
      "steps"     -> (if run.steps.enabled then "recorded" else "silent")
    )
  }

  /** Calls the chain's `initialize`. `beforeCall` runs between the record of the call and the call. */
  def initializing(beforeCall: => Unit = ()): UIO[Call] = on(ChainSteps.Own) {
    val run = running
    trace.locked {
      run.steps.initializeCalled()
      trace.record("InitCall", "")
    }
    beforeCall
    run.steps.watchThisThread()
    val returned =
      try
        run.chain.initialize(new ImmutableContext())
        true
      catch case _: Throwable => false
    trace.locked {
      if returned then run.steps.initializeReturned() else run.steps.initializeThrew()
      trace.record(if returned then "InitReturn" else "InitThrow", "")
    }
  }

  /** Calls it and waits for its end. */
  def initialize: Task[Unit] = initializing().flatMap(_.ended)

  /** Calls the chain's `shutdown()` on a thread named `owner`. `beforeCall` is as in [[initializing]]. */
  def shuttingDown(owner: String = "owner", beforeCall: => Unit = ()): UIO[Call] = on(owner) {
    val run = running
    trace.locked {
      run.steps.shutdownCalled()
      trace.record("ShutCall", owner)
    }
    beforeCall
    run.steps.watchThisThread()
    val error =
      try
        run.chain.shutdown()
        ""
      catch
        case e: ShutdownFailure => e.member
        case e: Throwable       => e
    trace.locked {
      val point = if run.steps.absorbed then "ShutAbsorbed" else "ShutReturn"
      trace.record(point, owner, "error" -> error, "interrupted" -> Thread.currentThread().isInterrupted)
    }
  }

  /** Calls it and waits for its end. */
  def shutdown: Task[Unit] = shuttingDown().flatMap(_.ended)

  /** Evaluates the flag `name` through an SDK client, on the current thread. */
  def evaluate(name: String): Unit = running.evaluations.throughClient(name)

  /** Evaluates it by a direct call to the chain. */
  def evaluateDirectly(name: String): Unit = running.evaluations.direct(name)

  /** Runs `calls` on a thread of its own. */
  def on(thread: String)(calls: => Unit): UIO[Call] = ZIO.succeed {
    val ended          = new CompletableFuture[Unit]
    val body: Runnable = () =>
      try ended.complete(calls): Unit
      catch case e: Throwable => ended.completeExceptionally(e): Unit
    val started = new Thread(body, thread)
    started.setDaemon(true)
    started.start()
    new Call(started, ended)
  }

  // --- what the scenario waits for, and what it holds

  def hold: UIO[Hold] = ZIO.succeed {
    val hold = new Hold
    holds.add(hold)
    hold
  }

  /** Does `action` before the chain's re-emission of the `n`th event of `member` reaches the owner, on its thread. */
  def beforeDelivery(member: Member, n: Int)(action: => Unit): UIO[Unit] =
    ZIO.succeed(beforeDeliveries.put((member.id, n), () => action)).unit

  /** Waits until `point` has been recorded `times` times in all. */
  def recorded(point: String, times: Int = 1): Task[Unit] =
    awaiting(s"$times records of $point")(trace.count(point) >= times)

  /** Waits until the chain has delivered `n` events in all. */
  def delivered(n: Int): Task[Unit] = recorded("Deliver", n)

  /** Records the state of the chain at a moment the scenario picks. */
  def observe: UIO[Unit] = ZIO.succeed(trace.record("Observe", ""))

  /** Records a step that no code of the test runs after: the chain goes on to a block on its own lock. This holds that
    * lock, lets `call` go from `hold`, and records once the JVM reports the thread waiting for the lock. The thread has
    * then taken the step and nothing else, and its stack says where it stands.
    */
  def atLock(call: Call, hold: Hold)(point: String, arg: Any): Task[Unit] = ZIO.attemptBlocking {
    val lock = running.fields.lock
    trace.locked(lock.synchronized {
      hold.open()
      trace.recordAt(Some(blockedOn(lock, call.thread)), point, arg)
    })
  }

  private def blockedOn(lock: AnyRef, thread: Thread): String =
    val threads = ManagementFactory.getThreadMXBean
    val end     = System.nanoTime + ChainTrace.Patience.toNanos
    Iterator
      .continually(Option(threads.getThreadInfo(thread.threadId, 1)))
      .takeWhile(_ => System.nanoTime < end)
      .flatten
      .filter(_.getThreadState == Thread.State.BLOCKED)
      .find(_.getLockInfo.getIdentityHashCode == System.identityHashCode(lock))
      .map(_.getStackTrace.head)
      .map(at => s"${at.getFileName}:${at.getLineNumber}")
      .getOrElse(throw new IllegalStateException(s"${thread.getName} does not wait for the chain's lock"))

  /** Waits until every event is handled and delivered. The run is over then: the emitters end with their last task. */
  def quiet: Task[Unit] = ZIO.attemptBlocking {
    val run = running
    run.steps.releaseThreads()
    val members = run.members.distinct.collect { case member: EventMember => member }
    (members :+ run.chain).foreach { provider =>
      val emitter = ChainRun.emitterOf(provider)
      emitter.shutdown()
      if !emitter.awaitTermination(ChainTrace.Patience.toSeconds, TimeUnit.SECONDS) then
        throw new IllegalStateException(s"$provider still has events")
    }
    trace.record("Quiet", "")
  }

  /** Writes the trace to `<name>.ndjson` in the directory of [[TraceProbe]]. */
  def write(name: String): Task[Unit] =
    ZIO.attemptBlocking(trace.write(TraceProbe.directory.resolve(s"$name.ndjson")))

  private def close: UIO[Unit] = ZIO.succeed {
    holds.forEach(_.open())
    begun.foreach(_.steps.releaseThreads())
  }

  // --- what the members and the chain call

  private[sdk] def awaiting(what: String)(condition: => Boolean): Task[Unit] =
    ZIO.attemptBlocking(trace.await(what)(condition))

  /** Runs `record` under the run's lock. */
  private[sdk] def stepping(record: ChainSteps => Unit): Unit = trace.locked(begun.foreach(run => record(run.steps)))

  private[sdk] def handling(event: Sent)(callback: => Unit): Unit = running.steps.handling(event)(callback)

  /** Something has asked `member` for its name. */
  private[sdk] def named(member: Int): Unit = begun.foreach { run =>
    if Origin.current.isFrom(Origin.SdkStrategies*) then run.evaluations.strategyRuns()
    else trace.locked(run.steps.named(member))
  }

  private[sdk] def memberHooks: java.util.List[Hook[?]] = running.evaluations.memberHooks

  private[sdk] def asked(member: Member, evaluation: String)(getter: => ProviderEvaluation[java.lang.Long]) =
    running.evaluations.asked(member.id, evaluation)(getter)

  /** The owner's side of the chain's events, on the chain's emitter. A re-emission has the details of the member's own
    * event (:156, :179), whose message says which that was.
    */
  private def deliver(event: ProviderEvent, details: ProviderEventDetails): Unit =
    val Array(member, n) = details.getMessage.split("#"): @unchecked
    Option(beforeDeliveries.get((member.toInt, n.toInt))).foreach(_())
    val shown = event match
      case ProviderEvent.PROVIDER_READY                 => "READY"
      case ProviderEvent.PROVIDER_STALE                 => "STALE"
      case ProviderEvent.PROVIDER_ERROR                 => "ERROR"
      case ProviderEvent.PROVIDER_CONFIGURATION_CHANGED => "CONFIG"
    val fatal = details.getErrorCode == ErrorCode.PROVIDER_FATAL
    trace.record("Deliver", member, "n" -> n, "event" -> shown, "fatal" -> fatal)
    running.steps.keepThread()
end ChainRun

object ChainRun:
  /** A run whose threads are all let go when the scope ends. */
  def make: URIO[Scope, ChainRun] = ZIO.acquireRelease(ZIO.succeed(new ChainRun))(_.close)

  /** The pool that runs the callbacks for a provider's events (`EventProvider.java:27`). */
  private def emitterOf(provider: EventProvider): ExecutorService =
    val field = classOf[EventProvider].getDeclaredField("emitterExecutor")
    field.setAccessible(true)
    field.get(provider).asInstanceOf[ExecutorService]
end ChainRun

/** Stops the thread that comes to it until the scenario lets it go. */
final class Hold private[sdk]:
  private val arrived = new CountDownLatch(1)
  private val opened  = new CountDownLatch(1)

  /** Stops the current thread. Once the hold is released it stops nobody any more. */
  def pause(): Unit =
    arrived.countDown()
    opened.await()

  /** Waits until a thread has stopped here. */
  def reached: Task[Unit] =
    ZIO
      .attemptBlockingInterrupt(arrived.await(ChainTrace.Patience.toSeconds, TimeUnit.SECONDS))
      .filterOrFail(identity)(
        new IllegalStateException("no thread came to the hold")
      )
      .unit

  private[sdk] def open(): Unit = opened.countDown()

  def release: UIO[Unit] = ZIO.succeed(open())

/** Calls that run on a thread of their own. */
final class Call private[sdk] (private[sdk] val thread: Thread, end: CompletableFuture[Unit]):
  /** Waits for their end. */
  def ended: Task[Unit] = ZIO.fromCompletableFuture(end)

  def interrupt: UIO[Unit] = ZIO.succeed(thread.interrupt())
