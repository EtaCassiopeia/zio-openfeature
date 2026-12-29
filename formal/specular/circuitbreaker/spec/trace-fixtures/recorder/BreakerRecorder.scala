package dev.openfeature.sdk {

  import java.util.concurrent.atomic.AtomicReference
  import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}

  /** Puts a recorder around the two package-private receivers of a provider's events. */
  object EventReceivers {
    private type OnEmit = TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails]
    private def field(c: Class[_], name: String) = { val f = c.getDeclaredField(name); f.setAccessible(true); f }

    /** The SDK's state manager, which sets the status a client reports (EventProvider.java:113-115). */
    def wrapListener(p: EventProvider)(around: (ProviderEvent, () => Unit) => Unit): Unit = {
      val real = field(classOf[EventProvider], "eventProviderListener").get(p).asInstanceOf[EventProviderListener]
      p.setEventProviderListener(new EventProviderListener {
        override def onEmit(e: ProviderEvent, d: ProviderEventDetails): Unit = around(e, () => real.onEmit(e, d))
      })
    }

    /** The wrapper's callback on its delegate (EventProvider.java:116-118). */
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
}

package zio.openfeature.extras {

  import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, _}
  import dev.openfeature.sdk.exceptions.{FlagNotFoundError, GeneralError}
  import java.nio.file.{Files, Path, Paths}
  import java.util.concurrent.{AbstractExecutorService, ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch, ExecutorService, TimeUnit}
  import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
  import scala.collection.mutable
  import scala.jdk.CollectionConverters._
  import scala.util.{Random, Try}
  import zio._
  import zio.openfeature.internal.{OrderedEmitter, ProviderEvaluations}

  /** Records runs of the real `CircuitBreakerProvider` for `Trace.tla`, from the test side only: a `Ticker`, a delegate, an
    * executor around the lane's own and the two receivers of the SDK's events. `instrumentation-spec.md` says what each
    * record means. It compiles in `extras/src/test/scala`; `main` writes every scenario into the directory it is given.
    */
  class Run(name: String, config: CircuitBreakerProviderConfig, tick: Duration, note: String) {

    private val seq     = new AtomicInteger
    private def now()   = seq.incrementAndGet()
    private val tracks  = new ConcurrentLinkedQueue[Track]
    private val current = new ThreadLocal[Track]

    final class Rec(val event: String, var start: Int, var end: Int) { val fields = mutable.LinkedHashMap.empty[String, Any] }

    /** One logical thread. Its records are written by whichever JVM thread runs it at the time. */
    final class Track(val tid: String) {
      val records             = mutable.ArrayBuffer.empty[Rec]
      private var last        = 0
      private var acquiring   = Option.empty[Rec]
      private var evaluation  = Option.empty[Rec] // its event is known once the call has ended
      @volatile var answered  = Option.empty[Int]
      tracks.add(this)

      def step(event: String, fields: (String, Any)*): Rec = synchronized {
        val r = new Rec(event, last, now())
        r.fields ++= fields
        last = r.end
        acquiring = None
        records += r
        r
      }
      def begin(): Unit = synchronized { last = now() }
      def state(): Unit = synchronized {
        val from = now()
        val s    = cb.breaker.stateRef.get()
        val (circuit, since) = s.circuit match {
          case CircuitState.Closed                    => (shape("Closed"), 0L)
          case CircuitState.Open(at, reason, stale)   => (shape("Open", reason = reason.toString, stale = stale), at)
          case CircuitState.HalfOpen(n, probing, at)  => (shape("HalfOpen", probing = probing, successes = n), at)
        }
        step("State", "circuit" -> circuit, "since" -> since / tick.toNanos, "failures" -> s.consecutiveFailures, "epoch" -> s.epoch).start = from
      }
      private def shape(kind: String, probing: Boolean = false, reason: String = "none", stale: Boolean = false, successes: Int = 0) =
        mutable.LinkedHashMap[String, Any]("kind" -> kind, "probing" -> probing, "reason" -> reason, "stale" -> stale, "successes" -> successes)

      /** A read of the ticker, by the method that made it. */
      def read(site: String, at: Long): Unit = synchronized {
        site match {
          case "checkDelegateState" => step("CheckDelegateState", "at" -> at): Unit
          case "probeFrom"          => acquiring = Some(step("AcquireRead", "at" -> at, "takes" -> false))
          case "acquire"            =>
            val r = acquiring.getOrElse(step("AcquireRead"))
            r.end = now(); last = r.end; acquiring = None
            r.fields ++= Seq("at" -> at, "takes" -> true)
          case "recordFailure"      =>
            // The first read of stateRef came before this one of the ticker, at any time since the evaluation ended.
            val since = evaluation.filter(_.end == 0).map(r => answered.getOrElse(r.start))
            evaluated()
            val r = step("RecordRead", "at" -> at)
            since.foreach(from => r.start = from)
          case "trip"               => step("SignalRead", "at" -> at): Unit
          case _                    => () // protect's, for the message of a rejection
        }
      }
      def entered(): Unit   = synchronized { step("EvaluateStart"); answered = None; evaluation = Some(new Rec("", last, 0)); state() }
      /** The evaluation is over for this call. */
      def evaluated(): Unit = synchronized {
        evaluation.filter(_.end == 0).foreach { r => r.end = now(); last = r.end; acquiring = None; records += r }
      }
      def returned(how: String, event: String, fields: (String, Any)*): Unit = synchronized {
        evaluated()
        evaluation.foreach { r =>
          val named = new Rec(event, if (event == "EvaluateReturn") answered.getOrElse(r.start) else r.start, r.end)
          named.fields ++= fields
          records(records.indexOf(r)) = named
        }
        evaluation = None
        step("Return", "how" -> how)
        state()
      }
    }

    /** The breaker's clock, in ticks. `onRead` lets a scenario hold a thread between a read of the circuit and its CAS. */
    @volatile var onRead: (String, String) => Unit = (_, _) => ()
    object ticker extends Ticker {
      private val ticks = new AtomicLong
      private val sites = Set("checkDelegateState", "probeFrom", "acquire", "recordFailure", "trip", "protect")
      override def nanos(): Long = {
        val at    = ticks.get()
        val track = current.get()
        if (track != null) {
          val site = StackWalker.getInstance().walk[String](_.map[String](_.getMethodName).filter(sites.contains(_)).findFirst().orElse(""))
          track.read(site, at)
          onRead(track.tid, site)
        }
        at * tick.toNanos
      }
      private lazy val track = new Track("clock")
      def advance(d: Duration): Unit = track.synchronized { track.begin(); val n = d.toNanos / tick.toNanos; ticks.addAndGet(n); track.step("Tick", "n" -> n): Unit }
    }

    object delegate extends EventProvider {
      @volatile var health                                   = ProviderState.READY
      @volatile var answer: String => ProviderEvaluation[java.lang.Boolean] = _ => good
      @volatile var onInit: () => Unit                       = () => ()
      @volatile var onShutdown: () => Unit                   = () => ()
      private lazy val track                                 = new Track("delegate")
      private val emissions                                  = new ConcurrentHashMap[String, Track]
      def good = ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")

      @scala.annotation.nowarn("msg=deprecated")
      override def getMetadata: Metadata = new Metadata { override def getName: String = "watched" }
      @scala.annotation.nowarn("msg=deprecated")
      override def getState: ProviderState = {
        val t = current.get()
        if (t != null) t.begin()
        val h = health
        if (t != null) t.step("DoCheckDelegateState", "answer" -> h.toString)
        h
      }
      def turns(h: ProviderState): Unit = { track.begin(); health = h; track.step("DelegateTurns", "health" -> h.toString); () }

      override def initialize(ctx: OFEvaluationContext): Unit = {
        val t = boot
        current.set(t)
        t.step("InitBegin", "refused" -> false)
        if (!wired) {
          wired = true
          EventReceivers.wrapListener(cb) { (e, apply) => lane.begin(); apply(); lane.step("LaneDeliver", "kind" -> kind(e)): Unit }
        }
        EventReceivers.wrapAttachment(this) { (d, apply) =>
          val e = emissions.get(d.getMessage)
          current.set(e); e.begin(); e.state()
          try apply() finally { e.step("CallbackEnd"); e.state(); current.remove() }
        }
        t.step("InitDelegateEnter")
        try { onInit(); t.step("InitDelegateReturn", "ok" -> true): Unit }
        catch { case e: Throwable => t.step("InitDelegateReturn", "ok" -> false); throw e }
      }
      override def shutdown(): Unit = {
        val t = current.get()
        t.step("StopDelegateEnter")
        try { onShutdown(); super.shutdown() } finally t.step("StopDelegateReturn")
      }
      def fire(e: ProviderEvent): Awaitable = {
        val t = new Track(s"e${emissions.size + 1}")
        emissions.put(t.tid, t)
        t.synchronized {
          t.begin()
          val a = emit(e, ProviderEventDetails.builder().message(t.tid).build())
          if (a eq Awaitable.FINISHED) t.step("EmitDropped") else t.step("DelegateEmit", "kind" -> kind(e))
          a
        }
      }
      override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
        val t = callers.get(c.getTargetingKey)
        t.entered()
        val mine = new Object
        running.put(t.tid, mine)
        try { val r = answer(t.tid); r }
        finally {
          val at = now()
          // A call that has timed out is over; what ends now is only what it left running.
          t.synchronized(if (running.get(t.tid) eq mine) t.answered = Some(at) else orphaned(t.tid, at))
        }
      }
      override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext)             = ProviderEvaluations.of(d, "DEFAULT")
      override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
      override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext)   = ProviderEvaluations.of(d, "DEFAULT")
      override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext)              = ProviderEvaluations.of(d, "DEFAULT")
    }
    private def kind(e: ProviderEvent) = e match {
      case ProviderEvent.PROVIDER_READY => "READY"
      case ProviderEvent.PROVIDER_STALE => "STALE"
      case ProviderEvent.PROVIDER_ERROR => "ERROR"
      case _                            => "CONFIG"
    }

    val cb: CircuitBreakerProvider = CircuitBreakerProvider(delegate, config, ticker)
    private val api                = OpenFeatureAPI.createIsolated()
    private val client             = api.getClient()
    private val callers            = new ConcurrentHashMap[String, Track]
    private val running            = new ConcurrentHashMap[String, AnyRef]
    private lazy val lane          = new Track("lane")
    private lazy val boot          = new Track("init")
    private lazy val test          = new Track("test")
    @volatile private var wired    = false

    // The lane's executor, started early and put inside one that records who hands it an emission.
    locally {
      val emitter = { val f = classOf[CircuitBreakerProvider].getDeclaredField("lane"); f.setAccessible(true); f.get(cb) }
      val start   = classOf[OrderedEmitter].getDeclaredMethods.find(m => m.getName.endsWith("executor")).get
      start.setAccessible(true)
      val real    = start.invoke(emitter).asInstanceOf[Option[ExecutorService]].get
      val state   = classOf[OrderedEmitter].getDeclaredFields.find(_.getName.endsWith("state")).get
      state.setAccessible(true)
      val running = state.get(emitter)
      val ex      = running.getClass.getDeclaredField("ex")
      ex.setAccessible(true)
      ex.set(running, new AbstractExecutorService {
        override def execute(task: Runnable): Unit = {
          val t        = current.get()
          val own      = t.tid.startsWith("c")
          if (own) t.evaluated()
          val accepted = Try(real.execute(task))
          t.step(if (own) "EmitOwn" else "Forward", "accepted" -> accepted.isSuccess)
          accepted.get
        }
        override def shutdown(): Unit = {
          // The wrapper's flag is set, its channel detached and the lane closed: all of it since the call began.
          val t     = current.get()
          val enter = t.step("StopEnter", "first" -> true)
          t.step("StopLaneClose").start = enter.start
          real.shutdown()
        }
        override def awaitTermination(n: Long, u: TimeUnit): Boolean = { val done = real.awaitTermination(n, u); if (done) current.get().step("StopDrain"); done }
        override def shutdownNow()  = real.shutdownNow()
        override def isShutdown     = real.isShutdown
        override def isTerminated   = real.isTerminated
      })
    }

    private def as[A](t: Track)(body: => A): A = { val was = current.get(); current.set(t); try body finally current.set(was) }

    /** `initialize()` through the SDK; `again` as the library's registry repeats it. */
    def init(again: Boolean = false): Unit = {
      boot.begin()
      val ok = Try(if (again) ProviderStateAccess.retryFailedInit(api, null, cb) else api.setProviderAndWait(cb))
      boot.step("InitReturn", "status" -> (if (ok.isSuccess) "READY" else "ERROR"))
      current.remove()
      look()
    }

    /** One evaluation by the caller `tid`, on this thread. */
    def call(tid: String): String = {
      val t = callers.computeIfAbsent(tid, new Track(_))
      t.begin()
      t.step("Protect")
      as(t) {
        try {
          val r       = cb.getBooleanEvaluation("flag", false, new ImmutableContext(tid))
          val outcome = if (r.getErrorCode == null) "success" else if (r.getErrorCode == ErrorCode.FLAG_NOT_FOUND) "reachable" else "failure"
          t.returned("value", "EvaluateReturn", "outcome" -> outcome)
          "value"
        } catch {
          case e: GeneralError if e.getMessage.startsWith("Circuit breaker rejected") => t.returned("rejected", ""); "rejected"
          case e: GeneralError                                                         =>
            t.synchronized {
              e.getCause match {
                case _: java.util.concurrent.TimeoutException => running.remove(tid); t.returned("failed", "EvaluateTimeout", "goesOn" -> goesOn(tid))
                case _: InterruptedException                  => running.remove(tid); t.returned("failed", "EvaluateInterrupted")
                case _                                        => t.returned("failed", "EvaluateReturn", "outcome" -> "failure")
              }
            }
            "failed"
          case _: FlagNotFoundError => t.returned("failed", "EvaluateReturn", "outcome" -> "reachable"); "failed"
        }
      }
    }
    /** Callers whose evaluation ignores the interrupt of a timeout. */
    @volatile var stubborn                       = Set.empty[String]
    private def goesOn(tid: String)              = stubborn(tid)
    private def orphaned(tid: String, from: Int) = if (stubborn(tid)) {
      val t = new Track(s"orphan of $tid"); t.begin(); t.step("OrphanReturn", "of" -> tid).start = from
    }

    def shutdown(tid: String): Unit = {
      val t = new Track(tid)
      t.begin()
      as(t)(cb.shutdown())
      if (t.records.isEmpty) t.step("StopEnter", "first" -> false) else t.step("StopSuper")
      t.step("StopEnd"): Unit
    }

    /** The circuit and the status the SDK reports, as they are now. */
    def look(): Unit = {
      test.begin(); test.state()
      test.begin(); val s = client.getProviderState; test.step("Status", "is" -> s.toString): Unit
    }
    /** Waits until the SDK reports `s`, then looks. */
    def awaitStatus(s: ProviderState): Unit = {
      val end = java.lang.System.nanoTime() + 3000000000L
      while (client.getProviderState != s && java.lang.System.nanoTime() < end) Thread.sleep(1)
      Thread.sleep(20); look()
    }

    private def json(v: Any): String = v match {
      case s: String              => "\"" + s + "\""
      case m: mutable.Map[_, _]   => m.map { case (k, x) => s""""$k":${json(x)}""" }.mkString("{", ",", "}")
      case x                      => x.toString
    }
    private def ticks(d: Duration): Long = if (d == Duration.Infinity) -1L else d.toNanos / tick.toNanos

    def write(dir: Path): Unit = {
      val head = mutable.LinkedHashMap[String, Any]("tag" -> "config", "note" -> note, "failureThreshold" -> config.failureThreshold,
        "halfOpenMaxCalls" -> config.halfOpenMaxCalls, "stalePolicy" -> config.stalePolicy.toString, "resetTicks" -> ticks(config.resetTimeout),
        "probeTicks" -> ticks(config.toCircuitBreakerConfig.probeTimeout), "intervalTicks" -> ticks(config.stateCheckInterval),
        "evalTimeout" -> (config.evaluationTimeout != Duration.Infinity), "tick" -> s"${tick.toMillis} ms")
      // Per thread in its own order; between threads by end, which is only for the reader.
      val rows = tracks.asScala.toSeq.flatMap { t => var top = 0; t.records.toSeq.map { r => top = top max r.end; (top, t.tid, r) } }.sortBy(_._1)
      val body = rows.map { case (_, tid, r) =>
        json(mutable.LinkedHashMap[String, Any]("tag" -> "trace", "event" -> r.event, "tid" -> tid, "start" -> r.start, "end" -> r.end) ++= r.fields)
      }
      Files.write(dir.resolve(s"accept-$name.ndjson"), (json(head) +: body).mkString("", "\n", "\n").getBytes("UTF-8")): Unit
      println(s"$name: ${body.size} records")
    }
  }

  object BreakerRecorder {
    import ProviderEvent._

    private val base = CircuitBreakerProviderConfig.default
    // Half-second ticks and the defaults, but for a resetTimeout of 4 ticks and a threshold of 2.
    private val small = base.withFailureThreshold(2).withResetTimeout(2.seconds)
    private val half  = 500.millis
    private def fail  = throw new GeneralError("down")

    private def thread(body: => Unit): Thread = { val t = new Thread(() => body); t.setDaemon(true); t.start(); t }
    private def eventually(cond: => Boolean): Unit = {
      val end = java.lang.System.nanoTime() + 3000000000L
      while (!cond) { if (java.lang.System.nanoTime() > end) sys.error("gave up waiting"); Thread.sleep(1) }
    }

    def ordinary(): Run = {
      val r = new Run("ordinary", small, half, "values, an application error, failures that open the circuit, a rejection, a READY held, a failed and a good probe, events")
      import r._
      init()
      call("c1")
      delegate.answer = _ => throw new FlagNotFoundError("no such flag"); call("c1")
      delegate.answer = _ => fail; call("c1"); call("c1")
      awaitStatus(ProviderState.STALE)
      call("c1")
      delegate.fire(PROVIDER_READY).await()                         // held: failures opened the circuit
      ticker.advance(2.seconds); call("c1")
      delegate.answer = _ => delegate.good
      ticker.advance(2.seconds); call("c1")
      awaitStatus(ProviderState.READY)
      delegate.fire(PROVIDER_CONFIGURATION_CHANGED).await()
      delegate.fire(PROVIDER_ERROR).await(); awaitStatus(ProviderState.ERROR); call("c1")
      delegate.fire(PROVIDER_READY).await(); awaitStatus(ProviderState.READY); call("c1")
      delegate.fire(PROVIDER_STALE).await(); awaitStatus(ProviderState.STALE); call("c1")
      shutdown("s1")
      delegate.fire(PROVIDER_ERROR).await()
      r
    }

    def silentClose(): Run = {
      val r = new Run("silent-close", small, half, "D-1: a poll re-opens the half-open circuit, the next closes it, and the status stays STALE")
      import r._
      init()
      delegate.turns(ProviderState.ERROR); delegate.answer = _ => fail
      ticker.advance(half); call("c1"); call("c1")
      awaitStatus(ProviderState.STALE)
      ticker.advance(1500.millis); call("c2")                       // rejected; its poll finds the failures' circuit
      val inside = new CountDownLatch(1); val go = new CountDownLatch(1)
      delegate.answer = _ => { inside.countDown(); go.await(); fail }
      ticker.advance(half)
      val probe = thread(call("c1"): Unit); inside.await()          // the probe
      ticker.advance(half); call("c2")                              // its poll says ERROR
      go.countDown(); probe.join()
      delegate.turns(ProviderState.READY); delegate.answer = _ => delegate.good
      ticker.advance(1.second); call("c2"); call("c1")
      Thread.sleep(50); look()
      r
    }

    /** Only under `HoldAtIsClosed.java`, which holds the callback of the READY between its reset() and its isClosed. */
    def heldReady(): Run = {
      val r = new Run("held-ready", small, half, "D-2: a poll trips the breaker between a READY event's reset() and its isClosed; the next poll closes it, and no READY is sent")
      import r._
      init(); call("c1")
      delegate.turns(ProviderState.ERROR); delegate.fire(PROVIDER_ERROR).await(); awaitStatus(ProviderState.ERROR)
      ticker.advance(1.second)
      val ready = delegate.fire(PROVIDER_READY)
      eventually(cb.breaker.currentState == CircuitState.Closed)
      call("c1")                                                    // its poll still says ERROR
      ready.await()
      delegate.turns(ProviderState.READY)
      ticker.advance(1.second); call("c1"); call("c1")
      Thread.sleep(50); look()
      r
    }

    def silentOpen(): Run = {
      val r = new Run("silent-open", small, half, "D-3: a poll opens the circuit and the status stays READY")
      import r._
      init(); call("c1")
      delegate.turns(ProviderState.ERROR); ticker.advance(1.second); call("c1"); call("c2")
      Thread.sleep(50); look()
      r
    }

    def silentOpenInit(): Run = {
      val r = new Run("silent-open-init", small, half, "D-3: the poll at the end of initialize() opens the circuit, and the SDK records READY")
      import r._
      delegate.turns(ProviderState.ERROR); init(); call("c1"); look()
      r
    }

    def interrupted(): Run = {
      val r = new Run("interrupted", small, half, "D-4: two interrupted callers of a healthy provider open the circuit")
      import r._
      init()
      for (c <- Seq("c1", "c2")) {
        val inside = new CountDownLatch(1)
        delegate.answer = _ => { inside.countDown(); Thread.sleep(400); delegate.good }
        val t = thread(call(c): Unit); inside.await(); t.interrupt(); t.join()
      }
      awaitStatus(ProviderState.STALE); call("c1")
      r
    }

    def reinitialized(): Run = {
      val r = new Run("reinitialized", small, half, "D-5: initialize() fails, is repeated and succeeds; the circuit stays open")
      import r._
      delegate.onInit = () => fail; init()
      delegate.onInit = () => (); init(again = true)
      call("c1"); look()
      r
    }

    def secondShutdown(): Run = {
      val r = new Run("second-shutdown", small, half, "D-6: a second shutdown() returns while the provider's is running")
      import r._
      init(); call("c1")
      val inside = new CountDownLatch(1)
      delegate.onShutdown = () => { inside.countDown(); Thread.sleep(60000) }
      thread(shutdown("s1")); inside.await()
      shutdown("s2")
      r
    }

    def takeover(): Run = {
      val r = new Run("takeover", small, half, "a probe held before its compareAndSet for longer than probeTimeout: the next caller takes the slot, and the old outcome does nothing")
      import r._
      init()
      delegate.answer = _ => fail; call("c1"); call("c1"); awaitStatus(ProviderState.STALE)
      ticker.advance(2.seconds)
      val held = new CountDownLatch(1); val go = new CountDownLatch(1)
      onRead = (tid, site) => if (tid == "c1" && site == "recordFailure") { held.countDown(); go.await() }
      val probe = thread(call("c1"): Unit); held.await()
      // The probe's thread holds emissionLock, so the second probe can take the slot but not close the circuit yet.
      ticker.advance(1.second); call("c3")
      ticker.advance(half)
      delegate.answer = _ => delegate.good
      val second = thread(call("c2"): Unit)
      eventually(cb.breaker.stateRef.get().epoch >= 3)
      Thread.sleep(50); look(); go.countDown(); probe.join(); second.join()
      awaitStatus(ProviderState.READY)
      r
    }

    def timedOut(): Run = {
      val r = new Run("timed-out", small.withEvaluationTimeout(100.millis), 100.millis, "calls that time out: one ends at the interrupt, one goes on and answers later, to no effect")
      import r._
      init()
      delegate.answer = _ => { Thread.sleep(2000); delegate.good }; call("c1")
      val go = new CountDownLatch(1)
      stubborn = Set("c2")
      delegate.answer = _ => { var on = true; while (on) try { go.await(); on = false } catch { case _: InterruptedException => () }; delegate.good }
      call("c2"); awaitStatus(ProviderState.STALE)
      delegate.answer = _ => delegate.good
      ticker.advance(2.seconds); call("c1"); awaitStatus(ProviderState.READY)
      go.countDown(); Thread.sleep(50); look()
      r
    }

    /** Free-running callers, a clock, a delegate whose health turns and which says so by event. */
    def contended(seed: Int, callers: Int, calls: Int): Run = {
      val r = new Run(s"contended-$seed", small, half, s"$callers callers with $calls calls each, polls, events and the clock, all at once")
      import r._
      val rnd = new Random(seed)
      init()
      delegate.answer = _ => if (delegate.health == ProviderState.ERROR) fail else if (Random.nextInt(6) == 0) throw new FlagNotFoundError("x") else delegate.good
      val go = new CountDownLatch(1)
      val threads = (1 to callers).map(i => thread { go.await(); (1 to calls).foreach { _ => call(s"c$i"); Thread.sleep(Random.nextInt(2).toLong) } }) :+
        thread { go.await(); (1 to calls * 2).foreach { _ => ticker.advance(half); Thread.sleep(1) } } :+
        thread {
          go.await()
          (1 to 2).foreach { i =>
            val h = if (i % 2 == 1) ProviderState.ERROR else ProviderState.READY
            delegate.turns(h); if (rnd.nextBoolean()) delegate.fire(if (i % 2 == 1) PROVIDER_ERROR else PROVIDER_READY).await()
            Thread.sleep(calls.toLong / 2)
          }
        }
      go.countDown(); threads.foreach(_.join())
      Thread.sleep(50); look()
      r
    }

    def main(args: Array[String]): Unit = {
      val dir  = Paths.get(args(0))
      val runs = Seq[(String, () => Run)]("ordinary" -> (() => ordinary()), "silent-close" -> (() => silentClose()), "silent-open" -> (() => silentOpen()),
        "silent-open-init" -> (() => silentOpenInit()), "interrupted" -> (() => interrupted()), "reinitialized" -> (() => reinitialized()),
        "second-shutdown" -> (() => secondShutdown()), "takeover" -> (() => takeover()), "timed-out" -> (() => timedOut()),
        "contended-1" -> (() => contended(1, 3, 6)), "contended-2" -> (() => contended(2, 3, 6)), "contended-3" -> (() => contended(3, 4, 5)))
      args.tail.toList match {
        case List("held-ready")            => heldReady().write(dir)
        case List("contended", n)          => (1 to n.toInt).foreach(i => contended(i, 2 + i % 4, 8).write(dir))
        case names                         => runs.filter(x => names.isEmpty || names.contains(x._1)).foreach { case (_, f) => f().write(dir) }
      }
      java.lang.System.exit(0)
    }
  }
}
