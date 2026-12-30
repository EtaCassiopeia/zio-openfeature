package zio.openfeature.extras

import dev.openfeature.sdk.ProviderEvent._
import dev.openfeature.sdk.exceptions.{FlagNotFoundError, GeneralError}
import dev.openfeature.sdk.{ErrorCode, ProviderState}
import zio._

import java.nio.file.{Path, Paths}
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.{CountDownLatch, FutureTask, ThreadLocalRandom, TimeUnit}

/** The runs `BreakerTraceSpec` records. Each states the facts it is there for, so a run that misses its path fails and
  * leaves no trace.
  */
object BreakerScenarios {
  import BreakerTrace.eventually

  /** @param watched
    *   run in a JVM of its own under the debugger of `BreakerWatch`
    */
  final case class Scenario(name: String, note: String, watched: Boolean, config: CircuitBreakerProviderConfig)(
    play: BreakerTrace => Unit
  ) {
    def record(file: Path): Unit = {
      val run = new BreakerTrace(note, config, Tick, watched)
      play(run)
      run.write(file)
    }
  }

  private val Tick = 500.millis

  // Two failures open the circuit; four ticks later it admits a probe. The evaluation timeout is real time, and long
  // enough for a thread that a debugger stops.
  private val small = CircuitBreakerProviderConfig.default
    .withFailureThreshold(2)
    .withResetTimeout(2.seconds)
    .withEvaluationTimeout(5.seconds)

  private def watched(name: String, note: String, config: CircuitBreakerProviderConfig = small)(
    play: BreakerTrace => Unit
  ) = Scenario(name, note, watched = true, config)(play)

  private def must(what: String)(fact: Boolean): Unit = if (!fact) throw new AssertionError(s"not so: $what")

  private def down: Nothing        = throw new GeneralError("down")
  private def unknownFlag: Nothing = throw new FlagNotFoundError("no such flag")

  /** `body` on a thread of its own. `end` waits for it, and throws what it threw. */
  final private class Running(body: => Unit) {
    private val task   = new FutureTask[Unit](() => body)
    val thread: Thread = {
      val t = new Thread(task)
      t.setDaemon(true)
      t.start()
      t
    }
    def end(): Unit = task.get(BreakerTrace.Patience, TimeUnit.SECONDS)
  }

  final private class Calls(run: BreakerTrace) {
    def value(tid: String): Unit                     = ends(tid, "value")
    def fails(tid: String): Unit                     = ends(tid, "failed")
    def rejected(tid: String): Unit                  = ends(tid, "rejected")
    private def ends(tid: String, how: String): Unit = {
      val got = run.call(tid)
      must(s"the call of $tid is $how, not $got")(got == how)
    }

    /** Two failures of a healthy circuit open it, and STALE says so. */
    def open(): Unit = {
      run.delegate.answer = _ => down
      fails("c1")
      fails("c1")
      reports("STALE")
      must("failures opened the circuit")(run.circuit match {
        case CircuitState.Open(_, OpenReason.Failures, false) => true
        case _                                                => false
      })
    }

    /** Once the lane is empty the SDK reports `status`. */
    def reports(status: String): Unit = {
      run.settle()
      must(s"the status is $status, not ${run.status}")(run.status == status)
    }
  }

  private def openFor(run: BreakerTrace, reason: OpenReason, stale: Boolean = false): Boolean = run.circuit match {
    case CircuitState.Open(_, r, s) => r == reason && s == stale
    case _                          => false
  }

  // --- What the wrapper does with nobody in the way ---

  private val ordinary = watched(
    "ordinary",
    "outcomes returned and thrown, an opening, a rejection, a READY held, a failed, a neutral and a good probe, " +
      "every kind of event, shutdown"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    reports("READY")
    value("c1")
    delegate.answer = _ => unknownFlag
    fails("c1")
    delegate.answer = _ => delegate.returns(ErrorCode.GENERAL)
    value("c1") // a failure
    delegate.answer = _ => delegate.returns(ErrorCode.FLAG_NOT_FOUND)
    value("c1") // clears it
    delegate.answer = _ => delegate.returns(ErrorCode.GENERAL)
    value("c1")
    delegate.answer = _ => delegate.good
    value("c1") // clears it too
    open()
    rejected("c1")
    delegate.fire(PROVIDER_READY).await()
    reports("STALE") // the READY was held
    ticker.advance(2.seconds)
    fails("c1")
    reports("STALE")
    ticker.advance(2.seconds)
    delegate.answer = _ => unknownFlag
    fails("c1")
    must("the slot is free")(circuit == CircuitState.HalfOpen(0, probing = false, 0L))
    delegate.answer = _ => delegate.good
    value("c1")
    reports("READY")
    delegate.fire(PROVIDER_CONFIGURATION_CHANGED).await()
    delegate.fire(PROVIDER_ERROR).await()
    reports("ERROR")
    rejected("c1")
    delegate.fire(PROVIDER_READY).await()
    reports("READY")
    value("c1")
    delegate.fire(PROVIDER_STALE).await()
    reports("STALE")
    must("the delegate's STALE opened the circuit")(openFor(r, OpenReason.External, stale = true))
    rejected("c1")
    shutdown("s1")
    delegate.fire(PROVIDER_ERROR).await()
    look()
  }

  private val polls = watched(
    "polls",
    "getState() says STALE, throws, says FATAL and NOT_READY; an event takes over what a poll opened",
    small.withResetTimeout(60.seconds)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    def next(answer: => ProviderState): Unit = {
      delegate.poll = () => answer
      ticker.advance(1.second)
    }
    def turned(to: ProviderState): Unit = {
      delegate.turns(to)
      next(delegate.health)
    }
    init()
    turned(ProviderState.STALE)
    rejected("c1")
    must("the poll opened it, as stale")(openFor(r, OpenReason.Polled, stale = true))
    delegate.fire(PROVIDER_STALE).await()
    must("the event took it over")(openFor(r, OpenReason.External, stale = true))
    next(down)
    rejected("c1")
    must("it is no longer merely stale")(openFor(r, OpenReason.External))
    turned(ProviderState.READY)
    rejected("c1") // a polled READY does not undo an event
    delegate.fire(PROVIDER_READY).await()
    reports("READY")
    next(down)
    rejected("c1")
    must("the poll opened it")(openFor(r, OpenReason.Polled))
    next(delegate.health)
    value("c1")
    turned(ProviderState.FATAL)
    rejected("c1")
    next(ProviderState.NOT_READY)
    rejected("c1")
    must("NOT_READY changed nothing")(openFor(r, OpenReason.Polled))
    delegate.fire(PROVIDER_ERROR).await()
    must("the event took it over")(openFor(r, OpenReason.External))
    reports("ERROR")
  }

  private val staleHalfOpens = watched(
    "stale-half-opens",
    "StalePolicy.HalfOpen: STALE, polled and by event, half-opens a circuit the delegate's own signal opened",
    small.withStalePolicy(StalePolicy.HalfOpen).withResetTimeout(60.seconds)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    delegate.turns(ProviderState.STALE)
    ticker.advance(1.second)
    value("c1") // nothing to half-open
    delegate.turns(ProviderState.ERROR)
    ticker.advance(1.second)
    rejected("c1")
    delegate.turns(ProviderState.STALE)
    ticker.advance(1.second)
    value("c1") // the probe
    reports("READY")
    delegate.fire(PROVIDER_ERROR).await()
    reports("ERROR")
    delegate.fire(PROVIDER_STALE).await()
    must("the event half-opened it")(circuit == CircuitState.HalfOpen(0, probing = false, 0L))
    reports("STALE")
    value("c1")
    reports("READY")
    delegate.fire(PROVIDER_STALE).await()
    must("a closed circuit stays closed")(circuit == CircuitState.Closed)
    reports("STALE")
  }

  private val staleIgnored = watched(
    "stale-ignored",
    "StalePolicy.Ignore: STALE, polled and by event, leaves the circuit alone",
    small.withStalePolicy(StalePolicy.Ignore)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    delegate.turns(ProviderState.STALE)
    ticker.advance(1.second)
    value("c1")
    delegate.fire(PROVIDER_STALE).await()
    reports("STALE")
    value("c1")
    must("the circuit never moved")(epoch == 0)
    delegate.fire(PROVIDER_READY).await()
    reports("READY")
  }

  private val halfOpenCalls = watched(
    "half-open-calls",
    "halfOpenMaxCalls = 2: a good probe, a neutral one and another good one close the circuit; then the second one fails",
    small.withFailureThreshold(1).withHalfOpenMaxCalls(2)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    def failure(): Unit = {
      delegate.answer = _ => down
      fails("c1")
      reports("STALE")
    }
    init()
    failure()
    ticker.advance(2.seconds)
    delegate.answer = _ => delegate.good
    value("c1")
    delegate.answer = _ => unknownFlag
    fails("c2")
    must("one of two")(circuit == CircuitState.HalfOpen(1, probing = false, 0L))
    delegate.answer = _ => delegate.good
    value("c1")
    reports("READY")
    failure()
    ticker.advance(2.seconds)
    delegate.answer = _ => delegate.good
    value("c1")
    failure()
    must("failures opened it")(openFor(r, OpenReason.Failures))
  }

  private val noDeadlines = watched(
    "no-deadlines",
    "infinite evaluation and reset timeouts, a poll before every call: evaluations on the caller's thread, no probe ever",
    small.withEvaluationTimeout(Duration.Infinity).withResetTimeout(Duration.Infinity).withStateCheckInterval(0.seconds)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    val caller = Thread.currentThread()
    init()
    delegate.answer = _ => { must("the caller evaluates")(Thread.currentThread() eq caller); delegate.good }
    value("c1")
    open()
    ticker.advance(1.hour)
    rejected("c1")
    delegate.turns(ProviderState.ERROR)
    rejected("c1")
    must("a poll does not take over what failures opened")(openFor(r, OpenReason.Failures))
  }

  private val onePoll = watched(
    "one-poll",
    "an infinite stateCheckInterval: only initialize() polls",
    small.withStateCheckInterval(Duration.Infinity)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    delegate.turns(ProviderState.ERROR)
    ticker.advance(1.hour)
    value("c1")
    must("nobody asked")(circuit == CircuitState.Closed)
  }

  // --- S1: the half-open probe in real time ---

  private val takeover = watched(
    "takeover",
    "a probe that failed is held before its compareAndSet for longer than probeTimeout: the next caller takes the " +
      "slot, and the late outcome does nothing",
    small.withEvaluationTimeout(2.seconds)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    val late  = hold("c1", "RecordCas")
    val first = new Running(fails("c1"))
    late.await()
    ticker.advance(2500.millis)
    rejected("c3") // the slot is taken
    ticker.advance(500.millis)
    delegate.answer = _ => delegate.good
    val second = new Running(value("c2"))
    eventually("the slot is taken over")(epoch == 3)
    look()
    late.release()
    first.end()
    second.end()
    reports("READY")
  }

  private val abandonedProbe = watched(
    "abandoned-probe",
    "a probe times out in a delegate that ignores the interrupt; its slot is taken over before the timeout is " +
      "recorded, and the delegate answers later still",
    small.withEvaluationTimeout(500.millis)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    val go = new CountDownLatch(1)
    delegate.answer = tid => {
      if (tid == "c1") ignoringInterrupts(go)
      delegate.good
    }
    val late  = hold("c1", "RecordCas")
    val first = new Running(fails("c1"))
    late.await()
    ticker.advance(1500.millis)
    val second = new Running(value("c2"))
    eventually("the slot is taken over")(epoch == 3)
    go.countDown()
    eventually("the abandoned evaluation is over")(delegate.evaluating == 0)
    look()
    late.release()
    first.end()
    second.end()
    reports("READY")
  }

  private val probeQueue = watched(
    "probe-queue",
    "three callers read the same open circuit; one takes the slot, one loses the swap and is rejected, and one " +
      "loses it and finds the slot free again"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    val inside = new CountDownLatch(1)
    val go     = new CountDownLatch(1)
    delegate.answer = tid => {
      if (tid == "c2") { inside.countDown(); go.await(); unknownFlag }
      delegate.good
    }
    val holds  = Seq("c2", "c3", "c4").map(c => c -> hold(c, "AcquireCas")).toMap
    val second = new Running(fails("c2"))
    val third  = new Running(rejected("c3"))
    val fourth = new Running(value("c4"))
    holds.values.foreach(_.await())
    holds("c2").release()
    inside.await()
    holds("c3").release()
    third.end()
    go.countDown()
    second.end()
    must("the slot is free")(circuit == CircuitState.HalfOpen(0, probing = false, 0L))
    holds("c4").release()
    fourth.end()
    reports("READY")
  }

  private val lateClock = watched(
    "late-clock",
    "a caller reads the open circuit, and another one a probe in its slot; the circuit closes and the deadline passes " +
      "before they read the clock, so their compareAndSets lose, and they decide again"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    // resetTimeout. A READY closes the circuit.
    delegate.fire(PROVIDER_ERROR).await()
    val first  = hold("c1", "nanos in probeFrom")
    val caller = new Running(value("c1"))
    first.await()
    delegate.fire(PROVIDER_READY).await()
    ticker.advance(2.seconds)
    first.release()
    caller.end()
    must("nobody took the slot")(epoch == 2)
    // probeTimeout. The probe itself closes it.
    open()
    ticker.advance(2.seconds)
    val inside = new CountDownLatch(1)
    val go     = new CountDownLatch(1)
    delegate.answer = tid => {
      if (tid == "c1") { inside.countDown(); go.await() }
      delegate.good
    }
    val probe = new Running(value("c1"))
    inside.await()
    val second = hold("c2", "nanos in probeFrom")
    val other  = new Running(value("c2"))
    second.await()
    go.countDown()
    probe.end()
    val closed = epoch
    ticker.advance(6.seconds)
    second.release()
    other.end()
    must("nobody took it over")(epoch == closed)
    reports("READY")
  }

  private val lostSwaps = watched(
    "lost-swaps",
    "the poll's gate, an outcome and an event each lose their compareAndSet to a poll"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    // The gate: the loser goes on without a poll.
    ticker.advance(1.second)
    val gate = hold("c1", "CheckDelegateStateCas")
    val late = new Running(value("c1"))
    gate.await()
    value("c2")
    gate.release()
    late.end()
    // An outcome: the poll has opened the circuit meanwhile, so the failure is of an earlier epoch.
    delegate.turns(ProviderState.ERROR)
    delegate.answer = _ => down
    val outcome = hold("c1", "RecordCas")
    val failing = new Running(fails("c1"))
    outcome.await()
    ticker.advance(1.second)
    rejected("c2")
    outcome.release()
    failing.end()
    must("the poll opened it")(openFor(r, OpenReason.Polled))
    delegate.answer = _ => delegate.good
    delegate.turns(ProviderState.READY)
    ticker.advance(1.second)
    value("c2")
    // An event: it finds the circuit open by a poll, and takes it over.
    delegate.turns(ProviderState.ERROR)
    val event = hold("e1", "SignalCas")
    val error = delegate.fire(PROVIDER_ERROR)
    event.await()
    ticker.advance(1.second)
    rejected("c2")
    must("the poll opened it")(openFor(r, OpenReason.Polled))
    event.release()
    error.await()
    must("the event took it over")(openFor(r, OpenReason.External))
    reports("ERROR")
  }

  // --- S2: what counts as an outcome of the delegate ---

  private val timedOut = watched(
    "timed-out",
    "calls that time out: one evaluation ends at the interrupt, one goes on and answers later, to no effect",
    small.withEvaluationTimeout(500.millis)
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    value("c1")
    delegate.answer = _ => { Thread.sleep(60000); delegate.good }
    fails("c1")
    eventually("the interrupt has ended the evaluation")(delegate.evaluating == 0)
    val go = new CountDownLatch(1)
    delegate.answer = _ => { ignoringInterrupts(go); delegate.good }
    fails("c2")
    reports("STALE")
    delegate.answer = _ => delegate.good
    ticker.advance(2.seconds)
    value("c1")
    reports("READY")
    val before = epoch
    go.countDown()
    eventually("the abandoned evaluation is over")(delegate.evaluating == 0)
    look()
    must("it changed nothing")(epoch == before)
  }

  private val interrupted = watched(
    "interrupted",
    "D-4: two callers of a healthy delegate are interrupted, and the circuit opens; an interrupted probe re-opens it"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    def interrupt(tid: String): Unit = {
      val inside = new CountDownLatch(1)
      delegate.answer = _ => { inside.countDown(); Thread.sleep(200); delegate.good }
      val calling = new Running(fails(tid))
      inside.await()
      calling.thread.interrupt()
      calling.end()
      eventually("the evaluation is over")(delegate.evaluating == 0)
    }
    init()
    interrupt("c1")
    interrupt("c2")
    reports("STALE")
    must("interrupts opened the circuit")(openFor(r, OpenReason.Failures))
    rejected("c1")
    ticker.advance(2.seconds)
    interrupt("c1")
    must("the interrupted probe re-opened it")(openFor(r, OpenReason.Failures))
  }

  // --- S3: the reported status against transitions that emit nothing ---

  private val silentClose = watched(
    "silent-close",
    "D-1: a poll re-opens the half-open circuit, the next one closes it, and the status stays STALE"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    val inside = new CountDownLatch(1)
    val go     = new CountDownLatch(1)
    delegate.answer = _ => { inside.countDown(); go.await(); down }
    val probe = new Running(fails("c1"))
    inside.await()
    delegate.turns(ProviderState.ERROR)
    ticker.advance(1.second)
    rejected("c2") // its poll re-opens the circuit
    go.countDown()
    probe.end()
    must("a poll opened it")(openFor(r, OpenReason.Polled))
    delegate.turns(ProviderState.READY)
    delegate.answer = _ => delegate.good
    ticker.advance(1.second)
    value("c2")
    value("c1")
    must("the circuit is closed")(circuit == CircuitState.Closed)
    reports("STALE")
  }

  private val heldReady = watched(
    "held-ready",
    "D-2: a poll trips the breaker between a READY event's reset() and its isClosed; the next poll closes it, and no " +
      "READY is ever sent"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    value("c1")
    delegate.turns(ProviderState.ERROR)
    delegate.fire(PROVIDER_ERROR).await()
    reports("ERROR")
    ticker.advance(1.second)
    val gap   = hold("e2", "IsClosed")
    val ready = delegate.fire(PROVIDER_READY)
    gap.await()
    must("the READY closed the circuit")(circuit == CircuitState.Closed)
    rejected("c1") // its poll still says ERROR
    gap.release()
    ready.await()
    delegate.turns(ProviderState.READY)
    ticker.advance(1.second)
    value("c1")
    value("c1")
    must("the circuit is closed")(circuit == CircuitState.Closed)
    reports("ERROR")
  }

  private val silentOpen = watched("silent-open", "D-3: a poll opens the circuit, and the status stays READY") { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    value("c1")
    delegate.turns(ProviderState.ERROR)
    ticker.advance(1.second)
    rejected("c1")
    rejected("c2")
    reports("READY")
  }

  private val silentOpenInit = watched(
    "silent-open-init",
    "D-3: the poll at the end of initialize() opens the circuit, and the SDK records READY"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    delegate.turns(ProviderState.ERROR)
    init()
    rejected("c1")
    reports("READY")
  }

  private val errorDuringInit = watched(
    "error-during-init",
    "D-3: the delegate emits ERROR while it initializes; the SDK then records READY over it, and the circuit is open"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    delegate.onInit = () => {
      delegate.fire(PROVIDER_ERROR).await()
      eventually("the SDK has applied it")(status == "ERROR")
    }
    init(async = true)
    must("the event opened it")(openFor(r, OpenReason.External))
    rejected("c1")
    reports("READY")
  }

  private val lateReady = watched(
    "late-ready",
    "D-3: a poll trips the breaker between a probe's closing and the enqueue of its READY, which is sent all the same"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    delegate.answer = _ => delegate.good
    val gap   = hold("c1", "EmitOwn")
    val probe = new Running(value("c1"))
    gap.await()
    must("the probe closed the circuit")(circuit == CircuitState.Closed)
    delegate.turns(ProviderState.ERROR)
    ticker.advance(1.second)
    rejected("c2")
    gap.release()
    probe.end()
    must("the poll opened it")(openFor(r, OpenReason.Polled))
    reports("READY")
  }

  // --- S4: the order of emissions ---

  private val lockQueue = watched(
    "lock-queue",
    "an ERROR and a CONFIG event wait for emissionLock while a probe that has closed the circuit is about to announce it"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    open()
    ticker.advance(2.seconds)
    delegate.answer = _ => delegate.good
    val gap   = hold("c1", "EmitOwn")
    val probe = new Running(value("c1"))
    gap.await()
    val events = Seq(delegate.fire(PROVIDER_ERROR), delegate.fire(PROVIDER_CONFIGURATION_CHANGED))
    eventually("both callbacks wait for the lock")(blocked("e1") && blocked("e2"))
    must("neither has touched the circuit")(circuit == CircuitState.Closed)
    gap.release()
    probe.end()
    events.foreach(_.await())
    must("the event opened it")(openFor(r, OpenReason.External))
    reports("ERROR")
  }

  // --- S5: a second initialize() ---

  private val reinitialized = watched(
    "reinitialized",
    "D-5: initialize() fails, is repeated and succeeds; the circuit stays open"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    delegate.onInit = () => down
    init()
    must("the SDK reports the failure")(status == "ERROR")
    delegate.onInit = () => ()
    init(again = true)
    rejected("c1")
    reports("READY")
    must("the first initialize() opened it")(openFor(r, OpenReason.External))
  }

  // --- S6: shutdown() ---

  private val secondShutdown = watched(
    "second-shutdown",
    "D-6: a second shutdown() returns while the first is still inside the delegate's"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    value("c1")
    val inside = new CountDownLatch(1)
    delegate.onShutdown = () => { inside.countDown(); Thread.sleep(60000) }
    val first = new Running(shutdown("s1"))
    inside.await()
    shutdown("s2")
    must("the first is still in there")(first.thread.isAlive)
  }

  private val lateDelivery = watched(
    "late-delivery",
    "D-6: an event reaches the SDK after a second shutdown() has returned; one more finds the lane closed"
  ) { r =>
    import r._
    val calls = new Calls(r)
    import calls._
    init()
    value("c1")
    val closing  = hold("e2", "Forward")
    val delivery = hold("lane", "LaneDeliver")
    delegate.fire(PROVIDER_STALE).await()
    delivery.await()
    val dropped = delegate.fire(PROVIDER_CONFIGURATION_CHANGED)
    closing.await()
    val first = new Running(shutdown("s1"))
    eventually("the lane is closed")(laneClosed)
    closing.release()
    dropped.await()
    shutdown("s2")
    must("nothing is delivered yet")(status == "READY")
    look()
    delivery.release()
    first.end()
    must("it was delivered late")(status == "STALE")
    look()
  }

  private val refused = watched("refused", "initialize() after shutdown() is refused, and the SDK reports FATAL") { r =>
    import r._
    shutdown("s1")
    init()
    must("the SDK reports the refusal")(status == "FATAL")
  }

  private val shutdownDuringInit = watched(
    "shutdown-during-init",
    "shutdown() between initialize()'s check and its call of the delegate's: the delegate starts after it was stopped"
  ) { r =>
    import r._
    val gap     = hold("init", "InitDelegateEnter")
    val booting = new Running(init())
    gap.await()
    shutdown("s1")
    var late = false
    delegate.onInit = () => late = true
    gap.release()
    booting.end()
    must("the delegate was initialized all the same")(late && status == "READY")
  }

  // --- Everything at once ---

  /** Callers, the clock and a delegate whose health turns and which says so by event, with nothing to order them. If it
    * `stops`, two threads shut the wrapper down in the middle.
    */
  private def crowd(
    name: String,
    callers: Int,
    calls: Int,
    watched: Boolean,
    config: CircuitBreakerProviderConfig,
    pause: Int,
    stops: Boolean = false
  ) = Scenario(
    name,
    s"$callers callers with $calls calls each, polls, events and the clock, all at once" +
      (if (stops) ", and two shutdown() calls in the middle" else ""),
    watched,
    config
  ) { r =>
    import r._
    def chance(oneIn: Int) = ThreadLocalRandom.current().nextInt(oneIn) == 0
    def rest(): Unit       = Thread.sleep(ThreadLocalRandom.current().nextLong(pause.toLong))
    init()
    delegate.answer = _ => {
      if (chance(3)) rest()
      if (delegate.health == ProviderState.ERROR && !chance(4)) down
      else if (chance(6)) unknownFlag
      else delegate.good
    }
    val go                = new CountDownLatch(1)
    val half              = new CountDownLatch(callers * calls / 2)
    @volatile var calling = true
    val threads           = (1 to callers).map { i =>
      new Running({ go.await(); (1 to calls).foreach { _ => half.countDown(); call(s"c$i"); rest() } })
    }
    val stopping = if (stops) Seq("s1", "s2").map(s => new Running({ half.await(); shutdown(s) })) else Nil
    val time     = new Running({
      go.await()
      while (calling) { ticker.advance(Tick); Thread.sleep(pause.toLong) }
    })
    val health = new Running({
      go.await()
      while (calling) {
        val (turned, event) =
          if (delegate.health == ProviderState.READY) (ProviderState.ERROR, PROVIDER_ERROR)
          else (ProviderState.READY, PROVIDER_READY)
        delegate.turns(turned)
        if (chance(2)) delegate.fire(event)
        Thread.sleep(pause.toLong * 4)
      }
    })
    go.countDown()
    (threads ++ stopping).foreach(_.end())
    calling = false
    time.end()
    health.end()
    eventually("the callbacks are done")(delegate.settled)
    if (stops) look() else settle()
  }

  /** Lets all of these go at one moment, each on a thread of its own, and waits for them. */
  private def atOnce(bodies: Seq[() => Unit]): Unit = {
    val ready        = new CountDownLatch(bodies.size)
    @volatile var go = false
    val threads      = bodies.map { body =>
      new Running({
        ready.countDown()
        while (!go) Thread.onSpinWait()
        body()
      })
    }
    ready.await()
    go = true
    threads.foreach(_.end())
  }

  private def burst(name: String, callers: Int, watched: Boolean) =
    Scenario(name, s"$callers callers at once for one probe slot, and a poll that says ERROR", watched, small) { r =>
      import r._
      delegate.turns(ProviderState.ERROR)
      init()
      ticker.advance(2.seconds)
      atOnce((1 to callers).map(i => () => call(s"c$i"): Unit))
      settle()
    }

  private def firstCalls(name: String, callers: Int, watched: Boolean) =
    Scenario(
      name,
      s"initialize() and $callers callers at once, and a first poll that opens the circuit",
      watched,
      small
    ) { r =>
      import r._
      delegate.turns(ProviderState.ERROR)
      atOnce((() => init()) +: (1 to callers).map(i => () => call(s"c$i"): Unit))
      settle()
    }

  /** @param within
    *   in this time, which should be about what `initialize()` takes, both calls of shutdown() come
    */
  private def startAndStop(name: String, callers: Int, watched: Boolean, within: Duration) =
    Scenario(
      name,
      s"initialize() and $callers callers at once, two shutdown() calls in the midst of it, and a first poll that " +
        "opens the circuit",
      watched,
      small
    ) { r =>
      import r._
      delegate.turns(ProviderState.ERROR)
      val stops = Seq("s1", "s2").map { s => () =>
        LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(within.toNanos))
        shutdown(s)
      }
      atOnce((() => init()) +: (stops ++ (1 to callers).map(i => () => call(s"c$i"): Unit)))
      look()
    }

  // In the test's own JVM at full speed, where the compareAndSets have no record; and slower, where they have.
  private val crowds = Seq(
    burst("burst", 6, watched = false),
    burst("burst-watched", 6, watched = true),
    firstCalls("first-calls", 6, watched = false),
    firstCalls("first-calls-watched", 5, watched = true),
    startAndStop("start-and-stop", 3, watched = false, within = 1.millisecond),
    startAndStop("start-and-stop-watched", 3, watched = true, within = 50.millis),
    crowd("contended-1", 2, 8, watched = false, small.withEvaluationTimeout(500.millis), pause = 2),
    crowd("contended-2", 3, 6, watched = false, small.withEvaluationTimeout(500.millis), pause = 2),
    crowd("contended-3", 4, 5, watched = false, small.withEvaluationTimeout(500.millis), pause = 2),
    crowd("contended-4", 5, 4, watched = false, small.withEvaluationTimeout(500.millis), pause = 2),
    crowd("contended-watched-1", 3, 6, watched = true, small.withEvaluationTimeout(1.second), pause = 20),
    crowd("contended-watched-2", 4, 5, watched = true, small.withEvaluationTimeout(1.second), pause = 20),
    crowd("stopped", 3, 6, watched = false, small.withEvaluationTimeout(500.millis), pause = 2, stops = true),
    crowd("stopped-watched", 3, 6, watched = true, small.withEvaluationTimeout(1.second), pause = 20, stops = true)
  )

  val all: Seq[Scenario] = Seq(
    ordinary,
    polls,
    staleHalfOpens,
    staleIgnored,
    halfOpenCalls,
    noDeadlines,
    onePoll,
    takeover,
    abandonedProbe,
    probeQueue,
    lateClock,
    lostSwaps,
    timedOut,
    interrupted,
    silentClose,
    heldReady,
    silentOpen,
    silentOpenInit,
    errorDuringInit,
    lateReady,
    lockQueue,
    reinitialized,
    secondShutdown,
    lateDelivery,
    refused,
    shutdownDuringInit
  ) ++ crowds

  private def ignoringInterrupts(until: CountDownLatch): Unit = {
    var waiting = true
    while (waiting)
      try {
        until.await()
        waiting = false
      } catch { case _: InterruptedException => () }
  }

  /** Records one scenario, in the JVM the debugger watches: its name and the file. */
  def main(args: Array[String]): Unit = {
    val exit =
      try {
        all.find(_.name == args(0)).get.record(Paths.get(args(1)))
        0
      } catch {
        case e: Throwable =>
          e.printStackTrace()
          1
      }
    java.lang.Runtime.getRuntime.halt(exit) // whatever a scenario has left waiting
  }
}
