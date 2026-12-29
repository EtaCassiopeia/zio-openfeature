package zio.openfeature.extras

import dev.openfeature.sdk.{
  Awaitable,
  EvaluationContext => OFEvaluationContext,
  EventProviderBridge,
  ImmutableContext,
  Metadata,
  ProviderEvaluation,
  ProviderEvent,
  ProviderEventDetails,
  Value,
  WatchedDelegate
}
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.jdk.CollectionConverters._
import zio._

/** Records runs of the real CachingProvider for Trace.tla, from the test side only.
  *
  * What it hooks: the ZIO runtime the wrapper captures (a Supervisor told of every operation, and a Clock), the
  * delegate double, the wrapper's own handlers, and the driver's calls. Line numbers are CachingProvider.scala's at
  * 85046bc.
  */
object CachingRecorder {
  private val Read      = "CachingProvider.scala:309" // cache.get: its first operation reads the map
  private val Lookup    = "CachingProvider.scala:454" // the cache's own operations, and the lookup
  private val Failed    = "CachingProvider.scala:312" // onError's invalidate
  private val NotKept   = "CachingProvider.scala:317" // tap's invalidate
  private val Retry     = "CachingProvider.scala:329"
  private val BumpClear = "CachingProvider.scala:391"

  final class Recorder {
    private case class Rec(tid: String, event: String, start: Long, end: Long, fields: Seq[(String, Any)], n: Long)
    private val seq  = new AtomicLong(0L)
    private val recs = new ConcurrentLinkedQueue[Rec]()
    def now(): Long  = java.lang.System.nanoTime()

    def add(tid: String, event: String, start: Long, end: Long, fields: (String, Any)*): Unit = {
      recs.add(Rec(tid, event, start, end, fields, seq.incrementAndGet())); ()
    }
    def at(tid: String, event: String, fields: (String, Any)*): Unit = {
      val t = now(); add(tid, event, t, t, fields *)
    }
    def around[A](tid: String, event: String)(body: => A)(fields: A => Seq[(String, Any)]): A = {
      val s = now(); val a = body; add(tid, event, s, now(), fields(a) *); a
    }

    /** One JSON object a line; times become dense ranks, from 1. */
    def write(path: String, config: String): Unit = {
      val all          = recs.asScala.toList
      val ranks        = all.flatMap(r => List(r.start, r.end)).distinct.sorted.zipWithIndex.toMap
      def json(v: Any) = v match { case s: String => s""""$s""""; case other => other.toString }
      val lines        = all.sortBy(r => (r.end, r.n)).map { r => // a thread's records, in the order it took the steps
        val fs = Seq(
          "tag"   -> "trace",
          "event" -> r.event,
          "tid"   -> r.tid,
          "start" -> (ranks(r.start) + 1),
          "end"   -> (ranks(r.end) + 1)
        ) ++ r.fields
        fs.map { case (k, v) => s""""$k":${json(v)}""" }.mkString("{", ",", "}")
      }
      java.nio.file.Files.write(java.nio.file.Paths.get(path), (config :: lines).asJava); ()
    }
  }

  final class Run(ttl: Duration, maxEntries: Int = 100) {
    val rec                                      = new Recorder
    val version                                  = new AtomicInteger(0)
    private val current                          = new ThreadLocal[String] // whose call this thread is making
    @volatile var plan: String => String         = _ => "ok"               // each evaluation's result: ok, soft or fail
    @volatile var hold: (String, String) => Unit = (_, _) => ()            // (who, step): called just before that step
    @volatile var onSent: Int => Unit            = _ => ()

    /** One fiber of the wrapper's: who it runs for, and where it is. */
    final private class Life(val who: String) {
      var phase = "begin"; var since = 0L; var asked = List.empty[Long]; var removing = 0L
    }
    private val lives    = new ConcurrentHashMap[Fiber.Runtime[?, ?], Life]()
    private val onThread = new ThreadLocal[Life]
    private val answers  = new ConcurrentHashMap[String, (String, Int)]() // exception or value text -> (res, pv)
    private val retrying = ConcurrentHashMap.newKeySet[String]()

    private def told(exit: Exit[Any, Any]): (String, Int) = exit match {
      case Exit.Success(r: ProviderEvaluation[?]) => answers.get(r.getValue.toString)
      case Exit.Failure(c) if c.isInterrupted     => ("interrupted", 0)
      case Exit.Failure(c)                        =>
        answers.get(c.squashWith { case t: Throwable => t; case o => new RuntimeException(o.toString) }.getMessage)
      case other => sys.error(s"unexpected $other")
    }

    private object supervisor extends Supervisor[Unit] {
      def value(implicit trace: Trace): UIO[Unit] = ZIO.unit

      def onStart[R, E, A](
        env: ZEnvironment[R],
        effect: ZIO[R, E, A],
        parent: Option[Fiber.Runtime[Any, Any]],
        fiber: Fiber.Runtime[E, A]
      )(implicit unsafe: Unsafe): Unit = {
        val who = current.get()
        if (who != null) {
          val l = new Life(who); l.since = rec.now(); lives.put(fiber, l)
          if (retrying.contains(who)) l.phase = "retry"
          else if (who.startsWith("e") && !who.startsWith("em"))
            rec.add(
              who,
              "CStart",
              startedAt.get(),
              l.since,
              "gen"  -> genBefore.get(),
              "upto" -> wrapper.currentGeneration
            )
        }
      }
      override def onResume[E, A](fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit = {
        val l = lives.get(fiber)
        if (l != null) { onThread.set(l); if (l.phase == "await") awaited(l) }
      }
      override def onSuspend[E, A](fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit = onThread.remove()

      /** The joined lookup's outcome is in hand, or the wait was interrupted (known when the fiber ends). */
      private def awaited(l: Life): Unit = {
        val t = rec.now(); l.asked = List(l.since, t); l.since = t; l.phase = "tail";
      }

      override def onEffect[E, A](fiber: Fiber.Runtime[E, A], op: ZIO[?, ?, ?])(implicit unsafe: Unsafe): Unit = {
        val l = lives.get(fiber)
        if (l != null) {
          val where            = op.trace.toString
          def is(line: String) = where.contains(line)
          val sync             = op.isInstanceOf[ZIO.Sync[?]]
          l.phase match {
            case "begin" if is(Read)      => hold(l.who, "CGet"); l.since = rec.now(); l.phase = "get"
            case "begin" if is(BumpClear) => hold(l.who, s"${prefix(l.who)}Bump"); l.since = rec.now(); l.phase = "bump"
            case "bump" if sync           =>
              rec.add(l.who, s"${prefix(l.who)}Bump", l.since, rec.now(), number(l.who) *)
              hold(l.who, s"${prefix(l.who)}Clear"); l.since = rec.now(); l.phase = "clear"
            case "get" =>
              val t = rec.now()
              // The clock was asked about each complete entry read; all but a hit's last were expired and dropped.
              val saw     = if (is(Lookup)) "absent" else if (is(Read)) "pending" else "complete"
              val expired = if (saw == "complete") l.asked.drop(1).reverse else l.asked.reverse
              val last    = expired.foldLeft(l.since) { (from, a) =>
                rec.add(l.who, "CGet", from, a, "saw" -> "old"); rec.add(l.who, "CExpired", a, t); a
              }
              rec.add(l.who, "CGet", last, if (saw == "complete") l.asked.head else t, "saw" -> saw)
              l.since = t;
              l.phase = saw match {
                case "absent" => "lookup"; case "pending" => "await"; case _ => l.asked = Nil; "tail"
              }
              if (saw == "pending") hold(l.who, "CAwait")
            case "await" if where.isEmpty => awaited(l) // the lookup had ended: no need to wait
            case "write" => rec.add(l.who, "CWrite", l.since, rec.now()); l.since = rec.now(); l.phase = "tail"
            case "retry" if sync && is(Retry) => hold(l.who, "CRetry"); l.removing = rec.now()
            case _                            => ()
          }
          if (l.phase == "tail" && sync && (is(Failed) || is(NotKept))) { hold(l.who, "CTail"); l.removing = rec.now() }
        }
      }
      def onEnd[R, E, A](value: Exit[E, A], fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit = {
        val l = lives.remove(fiber)
        if (l != null) {
          val t = rec.now()
          l.phase match {
            case "clear" => rec.add(l.who, s"${prefix(l.who)}Clear", l.since, t, number(l.who) *)
            case "retry" => rec.add(l.who, "CRetry", l.removing, t)
            case "tail"  =>
              val (res, v) = told(value)
              if (res == "interrupted") rec.add(l.who, "CInterrupted", l.removing, t)
              else {
                if (l.asked.nonEmpty) rec.add(l.who, "CAwait", l.asked.head, l.asked.last)
                rec.add(l.who, "CTail", if (l.removing > 0) l.removing else l.since, t, "res" -> res, "pv" -> v)
                if (res == "fail" && l.asked.nonEmpty) { retrying.add(l.who); () }
              }
            case _ => ()
          }
        }
      }
    }
    private def prefix(who: String) = if (who.startsWith("em")) "Ev" else if (who.startsWith("s")) "Stop" else "Direct"
    private def number(who: String) = if (who.startsWith("em")) Seq("n" -> who.drop(2).toInt) else Nil

    private val clock = new Clock {
      private val real                                                               = Clock.ClockLive
      def currentTime(unit: => java.util.concurrent.TimeUnit)(implicit trace: Trace) = real.currentTime(unit)
      def currentTime(unit: => java.time.temporal.ChronoUnit)(implicit trace: Trace, d: DummyImplicit) =
        real.currentTime(unit)
      def currentDateTime(implicit trace: Trace)              = real.currentDateTime
      def instant(implicit trace: Trace)                      = real.instant
      def javaClock(implicit trace: Trace)                    = real.javaClock
      def localDateTime(implicit trace: Trace)                = real.localDateTime
      def nanoTime(implicit trace: Trace)                     = real.nanoTime
      def scheduler(implicit trace: Trace)                    = real.scheduler
      def sleep(duration: => Duration)(implicit trace: Trace) = real.sleep(duration)
      override val unsafe: UnsafeAPI                          = new UnsafeAPI {
        def currentTime(unit: java.util.concurrent.TimeUnit)(implicit unsafe: Unsafe) = real.unsafe.currentTime(unit)
        def currentTime(unit: java.time.temporal.ChronoUnit)(implicit unsafe: Unsafe) = real.unsafe.currentTime(unit)
        def currentDateTime()(implicit unsafe: Unsafe)                                = real.unsafe.currentDateTime()
        def localDateTime()(implicit unsafe: Unsafe)                                  = real.unsafe.localDateTime()
        def nanoTime()(implicit unsafe: Unsafe)                                       = real.unsafe.nanoTime()
        // zio-cache asks about each complete entry it reads (Cache.scala:292) and right before a write-back (:280)
        def instant()(implicit unsafe: Unsafe) = {
          val l = onThread.get()
          if (l != null) l.phase match {
            case "get"    => l.asked = rec.now() :: l.asked
            case "lookup" => hold(l.who, "CWrite"); l.since = rec.now(); l.asked = Nil; l.phase = "write"
            case _        => ()
          }
          real.unsafe.instant()
        }
      }
    }

    object delegate extends WatchedDelegate {
      override def getMetadata: Metadata = () => "delegate"
      override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] = {
        val who      = current.get()
        val (res, v) =
          if (who == null) ("ok", version.get()) // another flag, evaluated only to fill the cache
          else {
            val event = if (retrying.contains(who)) "CRetryEval" else "CEval"
            hold(who, event)
            rec.around(who, event)((plan(who), version.get()))(p => Seq("res" -> p._1, "pv" -> p._2))
          }
        hold(who, "answer")
        val text = s"$res@$v"; answers.put(text, (res, v))
        if (res == "fail") throw new RuntimeException(text)
        ProviderEvaluation
          .builder[String]()
          .value(text)
          .reason(if (res == "soft") "DEFAULT" else "STATIC")
          .build()
          .asInstanceOf[ProviderEvaluation[String]]
      }
      override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = ???
      override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) = ???
      override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext)   = ???
      override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext)              = ???

      override def initialize(c: OFEvaluationContext): Unit = {
        val who = current.get(); hold(who, "InitDelegateEnter")
        rec.at(who, "InitDelegateEnter"); hold(who, "InitDelegateReturn"); rec.at(who, "InitDelegateReturn")
      }
      override def shutdown(): Unit = {
        val who = current.get(); hold(who, "StopDelegateEnter")
        rec.at(who, "StopDelegateEnter"); hold(who, "StopDelegateReturn"); super.shutdown();
        rec.at(who, "StopDelegateReturn")
      }
      protected def attaching(attach: () => Unit): Unit = {
        hold(current.get(), "InitAttach"); rec.around(current.get(), "InitAttach")(attach())(_ => Nil)
      }
      protected def detaching(detach: () => Unit): Unit = {
        hold(current.get(), "StopEnter"); rec.around(current.get(), "StopEnter")(detach())(_ => Nil)
      }
      protected def callback(d: ProviderEventDetails, run: () => Unit): Unit = {
        val n                   = d.getMessage.toInt; val who = s"em$n"
        hold(who, "EvReceive"); rec.at(who, "EvReceive", "n" -> n)
        current.set(who); val s = rec.now()
        try run()
        finally current.remove()
        rec.add(who, "EvEnqueue", s, rec.now(), "n" -> n)
      }
    }

    private val runtime = Unsafe.unsafe { implicit u =>
      Runtime.unsafe.fromLayer(Runtime.addSupervisor(supervisor) ++ Runtime.enableOpSupervision)
    }
    private def unsafely[A](z: Task[A]): A = Unsafe.unsafe(implicit u => runtime.unsafe.run(z).getOrThrowFiberFailure())

    val wrapper: CachingProvider =
      unsafely(
        ZIO.withClock(clock)(
          CachingProvider.make(delegate, CachingConfig.default.withTtl(ttl).withMaxEntries(maxEntries))
        )
      )
    EventProviderBridge.attach(
      wrapper,
      (_, d) => { onSent(d.getMessage.toInt); rec.at("lane", "LaneSend", "n" -> d.getMessage.toInt) }
    )

    private val startedAt                         = new ThreadLocal[Long]; private val genBefore = new ThreadLocal[Long]
    private val ctx                               = new ImmutableContext("user-1")
    private def as[A](who: String)(body: => A): A = {
      current.set(who);
      try body
      finally current.remove()
    }

    def ask(id: String): Unit = as(id) {
      startedAt.set(rec.now()); genBefore.set(wrapper.currentGeneration)
      try {
        val r        = wrapper.getStringEvaluation("flag", "default", ctx)
        val (res, v) = answers.get(r.getValue)
        rec.at(id, "EvalEnd", "res" -> res, "pv" -> v, "ran" -> (r.getReason != "CACHED"))
      } catch {
        case _: InterruptedException => rec.at(id, "EvalEnd", "res" -> "interrupted", "pv" -> 0, "ran" -> false)
        case e: Exception => rec.at(id, "EvalEnd", "res" -> "fail", "pv" -> answers.get(e.getMessage)._2, "ran" -> true)
      }
    }
    def thread(name: String)(body: => Unit): Thread = {
      val t = new Thread(() => body, name); t.setDaemon(true); t.start(); t
    }
    def on(id: String): Thread = thread(id)(ask(id))
    def ran(id: String): Unit  = on(id).join(3000)

    /** Evaluates `n` other flags, unrecorded: with a small `maxEntries` they push this one out. */
    def others(n: Int): Unit    = (1 to n).foreach(i => wrapper.getStringEvaluation(s"other-$i", "default", ctx))
    def parked(t: Thread): Unit = {
      while (t.getState != Thread.State.WAITING && t.getState != Thread.State.TIMED_WAITING) Thread.onSpinWait();
      Thread.sleep(20)
    }

    private val emitted = new AtomicInteger(0)
    def change(): Unit  = { rec.around("delegate", "Change")(version.incrementAndGet())(v => Seq("pv" -> v)); () }
    def emit(kind: String): Awaitable = {
      val event = kind match {
        case "config" => ProviderEvent.PROVIDER_CONFIGURATION_CHANGED
        case "ready"  => ProviderEvent.PROVIDER_READY
        case "error"  => ProviderEvent.PROVIDER_ERROR
        case _        => ProviderEvent.PROVIDER_STALE
      }
      val n = emitted.incrementAndGet(); val v = version.get()
      rec.around("delegate", "DelegateEmit")(
        delegate.emit(event, ProviderEventDetails.builder().message(n.toString).build())
      )(_ => Seq("n" -> n, "kind" -> kind, "says" -> (if (kind == "config") v else 0)))
    }
    def invalidate(id: String): Unit = as(id)(unsafely(wrapper.invalidateAll))
    def probe(): Unit                = {
      val gen = wrapper.currentGeneration
      rec.around("probe", "Probe")(wrapper.probe("flag", "string", ctx, gen)._1)(held =>
        Seq("gen" -> gen, "held" -> held)
      );
      ()
    }
    def init(id: String): Unit = as(id) {
      rec.at(id, "InitStart"); val refused = scala.util.Try(wrapper.initialize(ctx)).isFailure;
      rec.at(id, "InitEnd", "refused" -> refused)
    }
    def stop(id: String): Unit = as(id) { rec.at(id, "StopStart"); wrapper.shutdown(); rec.at(id, "StopEnd") }
  }

  /** Holds one step of one caller: `reached` when it gets there, `go` to let it on. */
  final class Gate(who: String, step: String) {
    private val at                                    = new CountDownLatch(1); private val open = new CountDownLatch(1)
    val hold: PartialFunction[(String, String), Unit] = { case (`who`, `step`) => at.countDown(); open.await() }
    def reached(): Unit                               =
      if (!at.await(3, java.util.concurrent.TimeUnit.SECONDS)) sys.error(s"$who never reached $step")
    def go(): Unit = open.countDown()
  }
  private def gates(r: Run)(gs: Gate*): Unit = {
    val f = gs.map(_.hold).reduce(_ orElse _); r.hold = (w, s) => f.applyOrElse((w, s), (_: (String, String)) => ())
  }
  private def config(expires: Boolean = false, evicts: Boolean = false) =
    s"""{"tag":"config","expires":$expires,"evicts":$evicts}"""

  /** Misses, a hit, a join, an expired read, a change with its event, another event, shutdown, an evaluation after it.
    */
  def ordinary(out: String): Unit = {
    val r = new Run(60.millis); val g = new Gate("e3", "CEval"); gates(r)(g)
    r.init("i1"); r.ran("e1"); r.ran("e2"); Thread.sleep(80)
    val a = r.on("e3"); g.reached(); val b = r.on("e4"); r.parked(b); r.probe(); g.go(); a.join(); b.join()
    r.change(); r.emit("config").await(); r.probe(); r.emit("error").await()
    val e = r.on("e5"); val f = r.on("e6"); e.join(); f.join(); r.invalidate("d1"); r.probe()
    r.stop("s1"); r.ran("e7"); r.init("i2")
    r.rec.write(out, config(expires = true))
  }

  /** Two callers join a lookup that fails: each retries past the cache. */
  def joinedFailure(out: String): Unit = {
    val r = new Run(5.minutes); val g = new Gate("e1", "CEval"); gates(r)(g)
    r.plan = id => if (id == "e1" || id == "e3") "fail" else "ok"
    val a = r.on("e1"); g.reached(); val b = r.on("e2"); val c = r.on("e3"); r.parked(b); r.parked(c); g.go()
    a.join(); b.join(); c.join(); r.probe(); r.ran("e4"); r.probe()
    r.rec.write(out, config())
  }

  /** zio-cache's own limit: a full cache evicts the entry of a lookup in flight, and the next caller looks up beside
    * it.
    */
  def evictedPending(out: String): Unit = {
    val r = new Run(5.minutes, maxEntries = 1); val g = new Gate("e1", "answer"); gates(r)(g)
    val a = r.on("e1"); g.reached(); r.probe(); r.others(3); r.probe(); r.change(); r.ran("e2"); r.ran("e3"); g.go();
    a.join()
    r.ran("e4"); r.probe()
    r.rec.write(out, config(evicts = true))
  }

  /** D-2: the joiner of a DEFAULT lookup is held where it is about to remove the entry. */
  def sharedDefault(out: String): Unit = {
    val r  = new Run(5.minutes); val g1 = new Gate("e1", "CEval"); val g2 = new Gate("e2", "CTail");
    val g3 = new Gate("e3", "answer")
    gates(r)(g1, g2, g3); r.plan = id => if (id == "e1") "soft" else "ok"
    val a = r.on("e1"); g1.reached(); val b = r.on("e2"); r.parked(b); g1.go(); a.join(); g2.reached()
    val c = r.on("e3"); g3.reached(); r.probe(); r.change(); g2.go(); b.join(); r.probe()
    r.ran("e4"); r.ran("e5"); g3.go(); c.join(); r.ran("e6"); r.probe()
    r.rec.write(out, config())
  }

  /** D-1: the waiting joiner's thread is interrupted while the lookup it joined still runs. */
  def interruptedJoiner(out: String): Unit = {
    val r = new Run(5.minutes); val g      = new Gate("e1", "answer"); gates(r)(g)
    val a = r.on("e1"); g.reached(); val b = r.on("e2"); r.parked(b); r.probe(); b.interrupt(); b.join(); r.probe()
    r.change(); r.ran("e3"); r.ran("e4"); g.go(); a.join(); r.ran("e5")
    r.rec.write(out, config())
  }

  /** D-3: a second shutdown() while the first waits for the lane, whose handler is slow. */
  def secondShutdown(out: String): Unit = {
    val r = new Run(5.minutes); val slow = new CountDownLatch(1); val at = new CountDownLatch(1)
    r.onSent = n => if (n == 1) { at.countDown(); slow.await() }
    r.init("i1"); r.emit("stale").await(); r.emit("error").await(); at.await()
    val first = r.thread("s1")(r.stop("s1")); r.parked(first); r.stop("s2"); slow.countDown(); first.join()
    r.rec.write(out, config())
  }

  /** D-4: the thread that initializes stops between the wrapper's check and the delegate's first instruction. */
  def lateInit(out: String): Unit = {
    val r = new Run(5.minutes); val g = new Gate("i1", "InitDelegateEnter"); gates(r)(g)
    val i = r.thread("i1")(r.init("i1")); g.reached(); r.stop("s1"); g.go(); i.join()
    r.rec.write(out, config())
  }

  /** D-5: an evaluation while the delegate shuts down, and one after shutdown() has returned. */
  def cachedAcrossShutdown(out: String): Unit = {
    val r               = new Run(5.minutes); val g = new Gate("s1", "StopDelegateReturn"); gates(r)(g)
    r.init("i1"); val s = r.thread("s1")(r.stop("s1")); g.reached(); r.ran("e1"); g.go(); s.join(); r.ran("e2");
    r.probe()
    r.rec.write(out, config())
  }

  /** Threads evaluate freely while the delegate changes and emits and the application invalidates; one result is
    * DEFAULT, one a failure.
    */
  def contended(out: String, seed: Int, threads: Int, each: Int, pause: Boolean): Unit = {
    val r   = new Run(5.minutes); val total = threads * each
    val rnd = new scala.util.Random(seed)
    val odd = Map(s"e${rnd.nextInt(total) + 1}" -> "soft", s"e${rnd.nextInt(total) + 1}" -> "fail")
    r.init("i1"); r.plan = id => odd.getOrElse(id, "ok")
    if (pause) r.hold = (_, s) => if (s == "CEval" || s == "answer") Thread.sleep(1)
    val start = new CountDownLatch(1)
    val ts    = (0 until threads).map(t =>
      r.thread(s"t$t") {
        start.await(); (1 to each).foreach { i => r.ask(s"e${t * each + i}"); if (pause) Thread.sleep(1) }
      }
    )
    val d = r.thread("delegate") {
      start.await();
      (1 to 2).foreach { _ => if (pause) Thread.sleep(3); r.change(); r.emit("config").await(); r.probe() }
    }
    val v = r.thread("d1") { start.await(); if (pause) Thread.sleep(5); r.invalidate("d1") }
    start.countDown(); (ts :+ d :+ v).foreach(_.join(3000)); r.stop("s1")
    r.rec.write(out, config())
  }

  def main(args: Array[String]): Unit = {
    val dir = args(0)
    ordinary(s"$dir/ordinary.ndjson"); joinedFailure(s"$dir/joined-failure.ndjson")
    evictedPending(s"$dir/evicted-pending.ndjson"); sharedDefault(s"$dir/shared-default.ndjson")
    interruptedJoiner(s"$dir/interrupted-joiner.ndjson"); secondShutdown(s"$dir/second-shutdown.ndjson")
    lateInit(s"$dir/late-init.ndjson"); cachedAcrossShutdown(s"$dir/cached-across-shutdown.ndjson")
    (1 to 6).foreach(i => contended(s"$dir/contended-$i.ndjson", i, 4, 4, pause = true))
    (7 to 10).foreach(i => contended(s"$dir/contended-$i.ndjson", i, 6, 5, pause = false))
    println("recorded"); java.lang.System.exit(0)
  }
}
