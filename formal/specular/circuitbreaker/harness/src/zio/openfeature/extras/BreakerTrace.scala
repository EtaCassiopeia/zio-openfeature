package zio.openfeature.extras

import dev.openfeature.sdk.exceptions.{GeneralError, OpenFeatureError}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, Value => OFValue, _}
import zio._
import zio.openfeature.internal.ProviderEvaluations

import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}
import java.util.concurrent.{
  AbstractExecutorService,
  ConcurrentHashMap,
  ConcurrentLinkedQueue,
  CountDownLatch,
  ExecutorService,
  RejectedExecutionException,
  TimeUnit,
  TimeoutException
}
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Try

/** Records one run of the real `CircuitBreakerProvider` for the trace spec `Trace.tla`, with nothing added to main
  * code. It stands at what the wrapper is given or uses: the `Ticker`, the delegate, the executor of its lane, the
  * receivers of the SDK's events. In a `watched` run a debugger (`BreakerWatch`) adds the steps none of these can see:
  * the breaker's reads and compareAndSets, and the taking of `emissionLock`.
  *
  * A record belongs to a logical thread, a [[Track]], and says that a step happened between two readings of
  * `System.nanoTime`. Every other field is read from the wrapper, the breaker or the SDK.
  */
final class BreakerTrace(
  note: String,
  val config: CircuitBreakerProviderConfig,
  tick: Duration,
  watched: Boolean
) {
  import BreakerTrace._

  // --- The records ---

  final class Record(var event: String, var start: Long, var end: Long) {
    val fields = mutable.LinkedHashMap.empty[String, Any]

    /** Whether no later read of the ticker belongs to this read of the state. `acquire` reads the ticker twice when it
      * takes the slot.
      */
    def closed: Boolean = fields.contains("at") && !fields.get("takes").contains(false)
  }

  /** One logical thread. Its records are written by whichever JVM thread runs it at the time. */
  final class Track(val tid: String) {
    val records                      = mutable.ArrayBuffer.empty[Record]
    private var last                 = 0L
    private var evaluation           = Option.empty[Evaluation]
    private[extras] var handing      = Option.empty[ProviderEvent] // the event the thread has at `enqueue`
    private[extras] var initializing = false
    @volatile private[extras] var runner: Thread = _ // the JVM thread that runs it, or ran it last
    tracks.add(this)

    /** The next step starts now. */
    def begin(): Unit = synchronized { last = now() }

    /** A step that happened between the last record, or `begin`, and `end`. */
    def step(event: String, end: Long, fields: (String, Any)*): Record = synchronized {
      val r = new Record(event, last, end)
      r.fields ++= fields
      last = end
      records += r
      r
    }

    def step(event: String, fields: (String, Any)*): Record = step(event, now(), fields: _*)

    /** `stateRef` as it is now. Not with `get`, where the debugger stops. */
    def state(): Unit = {
      begin()
      val s = stateRef.getAcquire
      step("State", shape(s): _*): Unit
    }

    /** A read of the ticker. It belongs to the read of the state before it. Without a debugger that read left no
      * record, so this one also stands for it, from `since` on.
      */
    def ticked(event: String, since: Option[Long], fields: (String, Any)*): Unit = synchronized {
      val r = records.lastOption.filter(r => r.event == event && !r.closed).getOrElse {
        val made = step(event)
        since.foreach(made.start = _)
        made
      }
      r.end = now()
      last = r.end
      r.fields ++= fields
    }

    // An evaluation

    def entered(): Evaluation = synchronized {
      step("EvaluateStart")
      val e = new Evaluation(this, last)
      evaluation = Some(e)
      state()
      e
    }

    /** The caller has gone on, so its evaluation is over for it. Returns the time since when, if this shows it. */
    def over(): Option[Long] = synchronized {
      evaluation.filter(_.record == null).map { e =>
        e.goesOn = e.left == 0L
        e.record = step("")
        e.record.start = if (e.goesOn) e.entered else e.left
        e.record.start
      }
    }

    /** The call has returned, and what the caller got says how its evaluation ended. */
    def returned(event: String, fields: (String, Any)*): Unit = synchronized {
      over()
      evaluation.foreach { e =>
        e.record.event = event
        e.record.fields ++= fields
        if (event != "EvaluateReturn") e.record.start = e.entered
        if (event == "EvaluateTimeout") {
          e.record.fields += "goesOn" -> e.goesOn
          if (e.goesOn) orphans.add(e)
        }
      }
      evaluation = None
      step("Return")
      state()
    }

    /** The lane's executor took the event the thread handed it, or the lane was closed. */
    def handed(accepted: Boolean): Unit = {
      val kind = handing.map(e => "kind" -> kindOf(e))
      handing = None
      step(handingStep, kind.toSeq :+ ("accepted" -> accepted): _*): Unit
    }
    def handingStep: String = if (tid.startsWith("c")) "EmitOwn" else "Forward"

    /** `initialize()` has passed its check and holds the delegate's channel. After a shutdown() that has come since,
      * `attached` would show that step and not this one.
      */
    def initBegun(): Unit = if (!initializing) {
      initializing = true
      val channel = lifecycleLock.synchronized(if (shutdownRan.get()) Nil else Seq("attached" -> attached.get()))
      step("InitBegin", ("refused" -> false) +: channel: _*): Unit
    }
  }

  /** One call of the delegate's method that evaluates a flag. */
  final class Evaluation(val caller: Track, val entered: Long) {
    @volatile var left  = 0L    // when the delegate was done with it, from here ...
    @volatile var ended = 0L    // ... to here
    var goesOn          = false // the delegate was not done when the caller went on
    var record: Record  = _

    /** The delegate is done. `left` is set last: whoever finds it set comes after `leaving`. */
    def leave(leaving: => Unit): Unit = {
      val at = now()
      leaving
      ended = now()
      left = at
    }
    def orphaned: Record = {
      val r = new Record("OrphanReturn", left, ended)
      r.fields += "of" -> caller.tid
      r
    }
  }

  private val tracks  = new ConcurrentLinkedQueue[Track]
  private val orphans = new ConcurrentLinkedQueue[Evaluation]
  private val current = new ThreadLocal[Track]
  private val callers = new ConcurrentHashMap[String, Track]

  private lazy val boot = new Track("init")
  private lazy val lane = new Track("lane")
  private lazy val test = new Track("test")

  private def as[A](t: Track)(body: => A): A = {
    val was = current.get()
    current.set(t)
    t.runner = Thread.currentThread()
    try body
    finally current.set(was)
  }

  // --- What the wrapper is given ---

  /** The breaker's clock, in ticks. */
  object ticker extends Ticker {
    private val ticks      = new AtomicLong
    private lazy val track = new Track("clock")

    override def nanos(): Long = {
      val reader = Option(current.get()).flatMap(t => methodBelow(readers).map(t -> _))
      reader.foreach { case (t, method) => pause(t, s"nanos in $method") }
      val at = ticks.get()
      reader.foreach {
        case (t, "checkDelegateState")               => t.ticked("CheckDelegateState", None, "at" -> at)
        case (t, method @ ("probeFrom" | "acquire")) =>
          t.ticked("AcquireRead", None, "at" -> at, "takes" -> (method == "acquire"))
        case (t, "trip")          => t.ticked("SignalRead", None, "at" -> at)
        case (t, "recordFailure") => t.ticked("RecordRead", t.over(), "at" -> at)
        case _                    => () // protect's, for the message of a rejection
      }
      at * tick.toNanos
    }

    def advance(d: Duration): Unit = track.synchronized {
      val n = ticksIn(d)
      track.begin()
      ticks.addAndGet(n)
      track.step("Tick", "n" -> n): Unit
    }
  }

  object delegate extends EventProvider {
    @volatile var health                                                  = ProviderState.READY
    @volatile var poll: () => ProviderState                               = () => health // or it throws, or NOT_READY
    @volatile var answer: String => ProviderEvaluation[java.lang.Boolean] = _ => good
    @volatile var onInit: () => Unit                                      = () => ()
    @volatile var onShutdown: () => Unit                                  = () => ()

    private lazy val track = new Track("delegate")
    private val emissions  = new ConcurrentHashMap[String, Track]
    private val fired      = new AtomicInteger

    def good: ProviderEvaluation[java.lang.Boolean] =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    def returns(code: ErrorCode): ProviderEvaluation[java.lang.Boolean] =
      ProviderEvaluations.error[java.lang.Boolean](java.lang.Boolean.FALSE, code, "as told")

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "traced" }

    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState = {
      val t = Option(current.get())
      t.foreach(_.begin())
      val answer = Try(poll())
      t.foreach(_.step("DoCheckDelegateState", "answer" -> answer.fold(_ => "THROWS", answerOf)))
      answer.get
    }

    /** The delegate's health changes to another one, and `getState()` with it. */
    def turns(to: ProviderState): Unit = track.synchronized {
      track.begin()
      health = to
      track.step("DelegateTurns", "health" -> answerOf(to)): Unit
    }

    override def initialize(ctx: OFEvaluationContext): Unit = {
      current.set(boot) // for a registration whose initialize() runs on a thread of the SDK
      boot.initBegun()
      if (!listening.getAndSet(true)) EventReceivers.wrapListener(cb) { (e, apply) =>
        arrives(lane, "LaneDeliver")
        apply()
        lane.step("LaneDeliver", "kind" -> kindOf(e), "status" -> status): Unit
      }
      // Nothing is attached if a shutdown() came between initialize()'s check and this call. The lock keeps one from
      // coming now: it would find the attachment gone for a moment, or have it put back.
      lifecycleLock.synchronized {
        if (attached.get()) EventReceivers.wrapAttachment(this) { (d, apply) =>
          val e = emissions.get(d.getMessage)
          as(e) {
            e.state()
            try apply()
            finally {
              e.step("CallbackEnd")
              e.state()
            }
          }
        }
      }
      boot.step("InitDelegateEnter")
      val done = Try(onInit())
      boot.step("InitDelegateReturn", "ok" -> done.isSuccess)
      done.get
    }

    override def shutdown(): Unit = {
      val t = current.get()
      t.step("StopDelegateEnter")
      val done = Try(onShutdown())
      super.shutdown()
      t.step("StopDelegateReturn")
      done.get
    }

    /** `emit()` by the delegate. The callback it leads to waits until this is on record. */
    def fire(e: ProviderEvent): Awaitable = {
      val t = new Track(s"e${fired.incrementAndGet()}")
      emissions.put(t.tid, t)
      t.synchronized {
        t.begin()
        // A delegate that has been stopped since `emit()` found the wrapper attached refuses the event.
        val done =
          try emit(e, ProviderEventDetails.builder().message(t.tid).build())
          catch { case _: RejectedExecutionException => Awaitable.FINISHED }
        if (done eq Awaitable.FINISHED) t.step("EmitDropped") else t.step("DelegateEmit", "kind" -> kindOf(e))
        done
      }
    }

    private val busy = new AtomicInteger

    /** How many evaluations the delegate is busy with, those a timeout has abandoned included. */
    def evaluating: Int = busy.get()

    /** Whether every callback of an event has returned. */
    def settled: Boolean = emissions.values.asScala.forall { t =>
      t.synchronized(t.records.exists(r => r.event == "CallbackEnd" || r.event == "EmitDropped"))
    }

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: OFEvaluationContext) = {
      busy.incrementAndGet()
      val e = callers.get(ctx.getTargetingKey).entered()
      try answer(ctx.getTargetingKey)
      finally e.leave(busy.decrementAndGet(): Unit)
    }
    override def getStringEvaluation(key: String, default: String, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getObjectEvaluation(key: String, default: OFValue, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
  }

  // --- The wrapper, and what is read from inside it ---

  val cb: CircuitBreakerProvider = CircuitBreakerProvider(delegate, config, ticker)
  private val api                = OpenFeatureAPI.createIsolated()
  private val client             = api.getClient()
  private val listening          = new AtomicBoolean(false)

  private val stateRef      = cb.breaker.stateRef
  private val gate          = inside(cb, "lastStateCheckAt").asInstanceOf[AtomicLong]
  private val shutdownRan   = inside(cb, "shutdownRan").asInstanceOf[AtomicBoolean]
  private val attached      = inside(inside(cb, "channel"), "attached").asInstanceOf[AtomicBoolean]
  private val emissionLock  = inside(cb, "emissionLock")
  private val lifecycleLock = inside(cb, "lifecycleLock")
  private val emitter       = inside(cb, "lane")

  private def laneOpen: Boolean = emitter.synchronized(!inside(emitter, "state").getClass.getName.contains("Closed"))
  def status: String            = client.getProviderState.toString

  // The lane's executor, started early and put inside one that records who hands it an event.
  private val laneThread: ExecutorService = {
    val start = emitter.getClass.getDeclaredMethods.find(_.getName.endsWith("executor")).get
    start.setAccessible(true)
    val real    = start.invoke(emitter).asInstanceOf[Option[ExecutorService]].get
    val running = inside(emitter, "state")
    val ex      = running.getClass.getDeclaredField("ex")
    ex.setAccessible(true)
    ex.set(
      running,
      new AbstractExecutorService {
        override def execute(task: Runnable): Unit = {
          val t = current.get()
          t.over()
          val accepted = Try(real.execute(task))
          t.handed(accepted.isSuccess)
          accepted.get
        }
        override def shutdown(): Unit = {
          // The flag is set, the channel detached and the lane closed: all of it since the call began.
          val t     = current.get()
          val enter = t.step("StopEnter", stopped(first = true): _*)
          t.step("StopLaneClose", "laneOpen" -> laneOpen).start = enter.start
          real.shutdown()
        }
        override def awaitTermination(n: Long, unit: TimeUnit): Boolean = {
          val done = real.awaitTermination(n, unit)
          if (done) current.get().step("StopDrain")
          done
        }
        override def shutdownNow(): java.util.List[Runnable] = real.shutdownNow()
        override def isShutdown: Boolean                     = real.isShutdown
        override def isTerminated: Boolean                   = real.isTerminated
      }
    )
    real
  }

  private def stopped(first: Boolean) =
    Seq("first" -> first, "shutdownRan" -> shutdownRan.get(), "attached" -> attached.get())

  if (watched) watch(stateRef, gate, emitter)

  // --- What a scenario does ---

  /** `initialize()` through the SDK. `again` repeats a failed one, as the library's registry does. `async` leaves it to
    * a thread of the SDK's, which holds no lock of the API meanwhile, and waits for the READY the SDK ends it with.
    * What it throws is dropped here, because the status tells the scenario.
    */
  def init(again: Boolean = false, async: Boolean = false): Unit = {
    val ready = new CountDownLatch(1)
    if (async) api.onProviderReady(_ => ready.countDown())
    boot.begin()
    boot.initializing = false
    as(boot) {
      Try {
        if (again) ProviderStateAccess.retryFailedInit(api, null, cb)
        else if (async) api.setProvider(cb)
        else api.setProviderAndWait(cb)
      }: Unit
    }
    if (async && !ready.await(Patience, TimeUnit.SECONDS)) sys.error("initialize() has not returned")
    if (boot.initializing) boot.step("InitReturn", "status" -> status)
    else boot.step("InitBegin", "refused"                   -> true, "attached" -> attached.get(), "status" -> status)
    look()
  }

  /** One evaluation by the caller `tid`, on this thread. Answers how it ended: "value", "failed" or "rejected". */
  def call(tid: String): String = {
    val t = callers.computeIfAbsent(tid, new Track(_))
    t.begin()
    as(t) {
      if (!watched) t.step("Protect")
      try {
        val r = cb.getBooleanEvaluation("flag", false, new ImmutableContext(tid))
        t.returned("EvaluateReturn", "outcome" -> outcomeOf(r.getErrorCode))
        "value"
      } catch {
        case e: GeneralError if e.getMessage.startsWith("Circuit breaker rejected") => t.returned(""); "rejected"
        case e: OpenFeatureError                                                    =>
          e.getCause match {
            case _: TimeoutException     => t.returned("EvaluateTimeout")
            case _: InterruptedException => t.returned("EvaluateInterrupted")
            case _                       => t.returned("EvaluateReturn", "outcome" -> outcomeOf(e.getErrorCode))
          }
          "failed"
      }
    }
  }

  /** A `shutdown()` call by the thread `tid`, on this thread. */
  def shutdown(tid: String): Unit = {
    val t = new Track(tid)
    t.begin()
    as(t)(cb.shutdown())
    if (t.records.isEmpty) t.step("StopEnter", stopped(first = false): _*) else t.step("StopSuper")
    t.step("StopEnd"): Unit
  }

  def circuit: CircuitState = stateRef.getAcquire.circuit
  def epoch: Long           = stateRef.getAcquire.epoch

  /** The circuit, the status the SDK reports and how many evaluations the delegate has, as they are now. */
  def look(): Unit = {
    test.state()
    test.begin()
    test.step("Status", "is" -> status)
    test.begin()
    test.step("Evaluating", "n" -> delegate.evaluating): Unit
  }

  /** Waits until everything the lane has taken so far is delivered, then looks. */
  def settle(): Unit = {
    laneThread.submit((() => ()): Runnable).get(Patience, TimeUnit.SECONDS)
    look()
  }

  /** Whether the thread `tid` waits to enter a `synchronized` block. */
  def blocked(tid: String): Boolean =
    tracks.asScala.exists(t => t.tid == tid && t.runner != null && t.runner.getState == Thread.State.BLOCKED)

  /** Whether `shutdown()` has closed the lane. */
  def laneClosed: Boolean = !laneOpen

  /** Stops the thread `tid` before its next `step`: in a watched run, or the lane in any. "nanos in `m`" stops it, in
    * any run, before the method `m` of the breaker reads the ticker.
    */
  def hold(tid: String, step: String): Hold = {
    val h = new Hold(s"$tid at $step")
    holds.put((tid, step), h)
    h
  }
  private val holds                                 = new ConcurrentHashMap[(String, String), Hold]
  private def pause(t: Track, before: String): Unit = Option(holds.remove((t.tid, before))).foreach(_.stop())

  // --- What the debugger calls, on the thread it has stopped (BreakerWatch) ---

  /** The debugger waits for this call, and from then on stops the threads that use these three. */
  private def watch(state: AtomicReference[CircuitBreakerState], gate: AtomicLong, lane: AnyRef): Unit =
    assert(state != null && gate != null && lane != null)

  private def arrives(t: Track, step: String): Unit = {
    if (step.startsWith("Record")) t.over()
    pause(t, step)
    t.begin()
  }
  private def arrives(step: String): Unit = Option(current.get()).foreach(arrives(_, step))

  private[extras] def atProtect(): Unit     = Option(current.get()).foreach(_.step("Protect"))
  private[extras] def beforeRead(): Unit    = operation().foreach(o => arrives(readBy(o)))
  private[extras] def beforeSwap(): Unit    = operation().foreach(o => arrives(swapBy(o)))
  private[extras] def beforeGate(): Unit    = arrives("CheckDelegateState")
  private[extras] def beforeGateCas(): Unit = arrives("CheckDelegateStateCas")

  /** `stateRef.get()` returned `s`. `permit` is what `current` was asked about. */
  private[extras] def read(s: CircuitBreakerState, permit: Option[CircuitBreaker.Permit]): Unit = {
    val end = now()
    for {
      t <- Option(current.get())
      o <- operation()
    } {
      val via    = if (o == "isClosed" || o == "acquire") Nil else Seq("via" -> o)
      val locked = if (o == "acquire") Nil else Seq("locked" -> Thread.holdsLock(emissionLock))
      val under  = Option(permit).flatten.map(p => "permit" -> p.epoch).toSeq
      t.step(readBy(o), end, (("read" -> shape(s).to(mutable.LinkedHashMap)) +: via) ++ under ++ locked: _*)
    }
  }

  /** `stateRef.compareAndSet(_, next)` returned `won`. */
  private[extras] def swapped(next: CircuitBreakerState, won: Boolean): Unit = {
    val end = now()
    for {
      t <- Option(current.get())
      o <- operation()
    } {
      val to     = if (won) Seq("to" -> shape(next).to(mutable.LinkedHashMap)) else Nil
      val locked = if (o == "acquire") Nil else Seq("locked" -> Thread.holdsLock(emissionLock))
      t.step(swapBy(o), end, (("won" -> won) +: to) ++ locked: _*)
    }
  }

  /** `lastStateCheckAt.get()` returned `last`. */
  private[extras] def gateRead(last: Long): Unit = {
    val end = now()
    Option(current.get()).foreach(_.step("CheckDelegateState", end, "last" -> checkedAt(last)))
  }

  /** `lastStateCheckAt.compareAndSet(_, next)` returned `won`. */
  private[extras] def gateSwapped(next: Long, won: Boolean): Unit = {
    val end    = now()
    val stored = if (won) Seq("now" -> checkedAt(next)) else Nil
    Option(current.get()).foreach(_.step("CheckDelegateStateCas", end, ("won" -> won) +: stored: _*))
  }

  /** `onDelegateEvent` has just taken `emissionLock`. */
  private[extras] def locked(event: ProviderEvent): Unit = {
    val end = now()
    val has = Thread.holdsLock(emissionLock)
    Option(current.get()).foreach(_.step("OnDelegateEvent", end, "kind" -> kindOf(event), "locked" -> has))
  }

  private[extras] def beforeEnqueue(event: ProviderEvent): Unit = Option(current.get()).foreach { t =>
    arrives(t, t.handingStep)
    t.handing = Some(event)
  }

  /** `enqueue` has returned. An event the executor never saw met a closed lane. */
  private[extras] def enqueued(): Unit =
    Option(current.get()).filter(_.handing.isDefined).foreach(_.handed(accepted = false))

  /** `initialize()` is about to call the delegate's, after its own checks. */
  private[extras] def beforeInitialize(): Unit = {
    current.set(boot)
    boot.initBegun()
    arrives(boot, "InitDelegateEnter")
  }

  // --- The file ---

  private def ticksIn(d: Duration): Long =
    if (d == Duration.Infinity) -1L
    else {
      require(d.toNanos % tick.toNanos == 0, s"$d is not a whole number of ticks of $tick")
      d.toNanos / tick.toNanos
    }

  private def checkedAt(nanos: Long): Long = if (nanos == Long.MinValue) -1L else nanos / tick.toNanos

  private def shape(s: CircuitBreakerState): Seq[(String, Any)] = {
    def circuit(
      kind: String,
      probing: Boolean = false,
      reason: String = "none",
      stale: Boolean = false,
      good: Int = 0
    ) =
      mutable.LinkedHashMap[String, Any](
        "kind"      -> kind,
        "probing"   -> probing,
        "reason"    -> reason,
        "stale"     -> stale,
        "successes" -> good
      )
    val (shown, since) = s.circuit match {
      case CircuitState.Closed                   => (circuit("Closed"), 0L)
      case CircuitState.Open(at, reason, stale)  => (circuit("Open", reason = reason.toString, stale = stale), at)
      case CircuitState.HalfOpen(n, probing, at) => (circuit("HalfOpen", probing = probing, good = n), at)
    }
    Seq("circuit" -> shown, "since" -> since / tick.toNanos, "failures" -> s.consecutiveFailures, "epoch" -> s.epoch)
  }

  /** Writes the run, one record a line. `start` and `end` number the readings of the clock in their order, because TLC
    * has 32-bit integers; the readings themselves are kept beside them.
    */
  def write(file: Path): Unit = {
    orphans.asScala.zipWithIndex.foreach { case (e, i) =>
      if (e.left != 0L) new Track(s"orphan ${i + 1} of ${e.caller.tid}").records += e.orphaned
    }
    val rows = tracks.asScala.toSeq.flatMap(t => t.synchronized(t.records.toSeq).map(t.tid -> _))
    require(rows.forall(_._2.event.nonEmpty), "an evaluation is over, and how it ended is not known")
    val rank = rows.flatMap { case (_, r) => Seq(r.start, r.end) }.distinct.sorted.zipWithIndex.toMap
    val head = mutable.LinkedHashMap[String, Any](
      "tag"              -> "config",
      "note"             -> note,
      "watched"          -> watched,
      "failureThreshold" -> config.failureThreshold,
      "halfOpenMaxCalls" -> config.halfOpenMaxCalls,
      "stalePolicy"      -> config.stalePolicy.toString,
      "resetTicks"       -> ticksIn(config.resetTimeout),
      "probeTicks"       -> ticksIn(config.toCircuitBreakerConfig.probeTimeout),
      "intervalTicks"    -> ticksIn(config.stateCheckInterval),
      "evalTimeout"      -> (config.evaluationTimeout != Duration.Infinity),
      "tick"             -> s"${tick.toMillis} ms",
      "recorded"         -> java.time.Instant.now().toString,
      "java"             -> java.lang.System.getProperty("java.runtime.version")
    )
    // A thread's records in its own order. Between threads the order in the file is only for the reader.
    val sorted = rows.groupBy(_._1).values.toSeq.flatMap { own =>
      own.scanLeft(("", new Record("", 0L, 0L), 0L)) { case ((_, _, top), (tid, r)) => (tid, r, top max r.end) }.tail
    }
    val lines = sorted.sortBy(_._3).map { case (tid, r, _) =>
      mutable.LinkedHashMap[String, Any](
        "tag"   -> "trace",
        "event" -> r.event,
        "tid"   -> tid,
        "start" -> (rank(r.start) + 1),
        "end"   -> (rank(r.end) + 1)
      ) ++= r.fields ++= Seq("startNanos" -> r.start.toString, "endNanos" -> r.end.toString)
    }
    Files.write(file, (head +: lines).map(json).mkString("", "\n", "\n").getBytes("UTF-8")): Unit
  }
}

object BreakerTrace {

  /** Seconds a scenario waits for something before it gives up. */
  val Patience: Long = 10

  /** A thread's stop before a step. */
  final class Hold(what: String) {
    private val here                 = new CountDownLatch(1)
    private val go                   = new CountDownLatch(1)
    private[extras] def stop(): Unit = {
      here.countDown()
      go.await()
    }

    /** Waits until the thread is there. */
    def await(): Unit   = if (!here.await(Patience, TimeUnit.SECONDS)) sys.error(s"$what: never got there")
    def release(): Unit = go.countDown()
  }

  def eventually(what: String)(condition: => Boolean): Unit = {
    val end = now() + TimeUnit.SECONDS.toNanos(Patience)
    while (!condition) {
      if (now() > end) sys.error(s"gave up waiting until $what")
      Thread.sleep(1)
    }
  }

  private def now(): Long = java.lang.System.nanoTime()

  /** A private field of a class of the library, whatever prefix the compiler gave its name. */
  private def inside(owner: AnyRef, name: String): AnyRef = {
    val f = owner.getClass.getDeclaredFields
      .find(f => f.getName == name || f.getName.endsWith("$$" + name))
      .getOrElse(sys.error(s"${owner.getClass.getName} has no field $name"))
    f.setAccessible(true)
    f.get(owner)
  }

  /** The innermost method of the breaker or its wrapper on this thread's stack that is one of `names`. */
  private def methodBelow(names: String => Boolean): Option[String] =
    StackWalker
      .getInstance()
      .walk[Option[String]](
        _.iterator().asScala.filter(f => watchedClasses(f.getClassName)).map(_.getMethodName).find(names)
      )
  private val watchedClasses =
    Set("zio.openfeature.extras.CircuitBreaker", "zio.openfeature.extras.CircuitBreakerProvider")

  /** The methods that read the ticker. */
  private val readers = Set("checkDelegateState", "probeFrom", "acquire", "recordFailure", "trip", "protect")

  /** The breaker's operations whose reads and compareAndSets are steps of base.tla. */
  private val operations = Map(
    "acquire"              -> "Acquire",
    "recordSuccess"        -> "Record",
    "recordReachable"      -> "Record",
    "recordFailure"        -> "Record",
    "trip"                 -> "Signal",
    "reset"                -> "Signal",
    "resetIfOpenedBy"      -> "Signal",
    "transitionToHalfOpen" -> "Signal",
    "isClosed"             -> "IsClosed"
  )

  /** The operation this thread is in. None in `currentState`: it is read for the status and for a rejection's message.
    */
  private def operation(): Option[String] =
    methodBelow(m => m == "currentState" || operations.contains(m)).filter(operations.contains)
  private def readBy(operation: String) = if (operation == "isClosed") "IsClosed" else operations(operation) + "Read"
  private def swapBy(operation: String) = operations(operation) + "Cas"

  private def kindOf(e: ProviderEvent): String = e match {
    case ProviderEvent.PROVIDER_READY                 => "READY"
    case ProviderEvent.PROVIDER_STALE                 => "STALE"
    case ProviderEvent.PROVIDER_ERROR                 => "ERROR"
    case ProviderEvent.PROVIDER_CONFIGURATION_CHANGED => "CONFIG"
  }

  private def answerOf(s: ProviderState): String = s match {
    case ProviderState.READY | ProviderState.STALE | ProviderState.ERROR => s.toString
    case ProviderState.FATAL                                             => "ERROR"
    case _                                                               => "OTHER"
  }

  private val ofTheApplication = Set(
    ErrorCode.FLAG_NOT_FOUND,
    ErrorCode.TYPE_MISMATCH,
    ErrorCode.PARSE_ERROR,
    ErrorCode.TARGETING_KEY_MISSING,
    ErrorCode.INVALID_CONTEXT
  )
  private def outcomeOf(code: ErrorCode): String =
    if (code == null) "success" else if (ofTheApplication(code)) "reachable" else "failure"

  private def json(v: Any): String = v match {
    case s: String            => "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    case m: mutable.Map[_, _] => m.map { case (k, x) => s""""$k":${json(x)}""" }.mkString("{", ",", "}")
    case x                    => x.toString
  }
}
