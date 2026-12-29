package zio.openfeature.extras

import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import scala.util.{Random, Try}
import zio._
import zio.openfeature.extras.CachingTraceRecorder.Outcome
import zio.test._

/** Runs of the real [[CachingProvider]] recorded for `Trace.tla`, one `<scenario>.ndjson` each in
  * `ZOF_CACHING_TRACE_DIR`; ignored without it. A run whose assertions fail writes no trace.
  *
  * A [[CachingTraceRecorder.Gate]] stops one logical thread right before one of its steps, so a race happens the same
  * way every time. The `contended` runs have none.
  */
object CachingTraceSpec extends ZIOSpecDefault {
  private val Dir = "ZOF_CACHING_TRACE_DIR"

  private def scenario(name: String, ttl: Duration = 5.minutes, maxEntries: Int = 100)(
    run: CachingTraceRecorder => TestResult
  ) =
    test(name) {
      ZIO.attemptBlocking {
        val r      = new CachingTraceRecorder(ttl, maxEntries)
        val result = run(r)
        if (result.isSuccess) r.write(Paths.get(java.lang.System.getenv(Dir), s"$name.ndjson"), name)
        result
      }
    }

  private def ran(pv: Int)    = Outcome("ok", pv, ran = true)
  private def cached(pv: Int) = Outcome("ok", pv, ran = false)

  // Short enough to wait for, long enough that nothing else in a run takes as long.
  private val ShortTtl        = 150.millis
  private def waitTtl(): Unit = Thread.sleep(ShortTtl.toMillis + 20)

  def spec = suite("CachingTraceSpec")(
    scenario("ordinary", ttl = ShortTtl) { r =>
      r.init("i1")
      val miss = r.ask("e1")
      val hit  = r.ask("e2")
      waitTtl()
      val lookup = r.gate("e3", "CEval")
      val owner  = r.start("e3") { r.ask("e3"); () }
      lookup.reached()
      val joiner = r.start("e4") { r.ask("e4"); () }
      r.joined("e4")
      r.probe()
      lookup.open(); owner.join(); joiner.join()
      r.change().await()
      r.look()
      val fresh = r.ask("e5")
      r.invalidate("d1")
      r.look()
      r.stop("s1")
      val after = r.ask("e6")
      r.look()
      assertTrue(
        miss == ran(0),
        hit == cached(0),
        r.outcome("e3") == ran(0),
        r.outcome("e4") == cached(0),
        fresh == ran(1),
        after == ran(1)
      )
    },
    // S1: expiry and eviction in the races of the supplied model
    scenario("expired-read-race", ttl = ShortTtl) { r =>
      r.init("i1")
      r.ask("e1")
      waitTtl()
      val slow   = r.gate("e2", "CExpired") // has read the expired entry, and is about to remove it
      val reader = r.start("e2") { r.ask("e2"); () }
      slow.reached()
      val fast = r.ask("e3")
      slow.open(); reader.join() // finds e3's entry there, leaves it, and reads again
      waitTtl()
      val answer = r.gate("e4", "answer")
      val owner  = r.start("e4") { r.ask("e4"); () }
      answer.reached()
      val joiner = r.start("e5") { r.ask("e5"); () }
      r.joined("e5")
      waitTtl() // a pending entry does not expire
      r.probe()
      answer.open(); owner.join(); joiner.join()
      val hit = r.ask("e6")
      r.look()
      assertTrue(
        fast == ran(0),
        r.outcome("e2") == cached(0),
        r.outcome("e4") == ran(0),
        r.outcome("e5") == cached(0),
        hit == cached(0)
      )
    },
    scenario("expiry-and-invalidation", ttl = ShortTtl) { r =>
      r.init("i1")
      r.ask("e1")
      val get    = r.gate("e2", "CGet") // has its key, of the epoch before the bump
      val old    = r.gate("e2", "answer")
      val reader = r.start("e2") { r.ask("e2"); () }
      get.reached()
      waitTtl()
      val clear        = r.gate("d1", "DirectClear")
      val invalidation = r.start("d1")(r.invalidate("d1"))
      clear.reached()
      get.open(); old.reached() // drops the expired entry and looks up under the old epoch
      clear.open(); invalidation.join()
      val next = r.ask("e3")
      old.open(); reader.join() // its result is written under the old epoch, where no later evaluation looks
      val hit = r.ask("e4")
      r.look()
      assertTrue(r.outcome("e2") == ran(0), next == ran(0), hit == cached(0))
    },
    scenario("evicted-pending", maxEntries = 1) { r =>
      r.init("i1")
      val answer = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      answer.reached()
      r.others(3)
      val held     = r.probe()
      val announce = r.gate("delegate", "DelegateEmit")
      val change   = r.start("change") { r.change().await(); () }
      announce.reached() // the configuration has changed, and the provider has not said so yet
      val beside = r.ask("e2")
      val hit    = r.ask("e3")
      answer.open(); owner.join()
      val back = r.ask("e4") // zio-cache writes back whatever the map holds: e1's older answer replaces e2's
      announce.open(); change.join()
      val fresh = r.ask("e5")
      r.look()
      assertTrue(!held, beside == ran(1), hit == cached(1), back == cached(0), fresh == ran(1))
    },
    scenario("evicted-complete", maxEntries = 1) { r =>
      r.init("i1")
      r.ask("e1")
      r.others(1)
      val again = r.ask("e2")
      r.rule = id => if (id == "e3") "soft" else "ok"
      r.invalidate("d1")
      val drop  = r.gate("e3", "CTail") // its DEFAULT result is in the map, and it is about to remove it
      val owner = r.start("e3") { r.ask("e3"); () }
      drop.reached()
      r.others(1)
      drop.open(); owner.join()
      val next = r.ask("e4")
      r.look()
      assertTrue(again == ran(0), r.outcome("e3") == Outcome("soft", 0, ran = true), next == ran(0))
    },
    scenario("joined-failure") { r =>
      r.init("i1")
      r.rule = id => if (id == "e2") "ok" else "fail"
      val lookup = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      lookup.reached()
      val joiners = Seq("e2", "e3").map(id => r.start(id) { r.ask(id); () })
      Seq("e2", "e3").foreach(r.joined)
      lookup.open(); owner.join(); joiners.foreach(_.join())
      val held = r.probe() // a second evaluation's result is not kept
      r.rule = _ => "ok"
      val next = r.ask("e4")
      r.look()
      assertTrue(
        r.outcome("e1") == Outcome("fail", 0, ran = true),
        r.outcome("e2") == ran(0),
        r.outcome("e3") == Outcome("fail", 0, ran = true),
        !held,
        next == ran(0)
      )
    },
    // S2: an entry removed by a caller that did not run its lookup
    scenario("interrupted-joiner") { r => // D-1
      r.init("i1")
      val answer = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      answer.reached()
      val joiner = r.start("e2") { r.ask("e2"); () }
      r.joined("e2")
      val before = r.probe()
      joiner.interrupt(); joiner.join()
      val held     = r.probe() // e1's lookup still runs, and its entry is gone
      val announce = r.gate("delegate", "DelegateEmit")
      val change   = r.start("change") { r.change().await(); () }
      announce.reached()
      val beside = r.ask("e3")
      val hit    = r.ask("e4")
      answer.open(); owner.join()
      val back = r.ask("e5")
      announce.open(); change.join()
      r.look()
      assertTrue(
        r.outcome("e2").res == "interrupted",
        before,
        !held,
        beside == ran(1),
        hit == cached(1),
        back == cached(0)
      )
    },
    scenario("breaker-timeout") { r => // D-1, by the evaluation timeout of a circuit breaker around the cache
      r.init("i1")
      val breaker = CircuitBreakerProvider(
        r.entrance,
        CircuitBreakerProviderConfig.default.withFailureThreshold(5).withEvaluationTimeout(200.millis)
      )
      val answer = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      answer.reached()
      val timedOut = r.ask("e2", through = breaker)
      r.settled("e2") // the timeout goes on interrupting the thread, so the call may return before its fiber ends
      val held   = r.probe()
      val beside = r.ask("e3")
      answer.open(); owner.join()
      r.look()
      assertTrue(timedOut.res == "interrupted", !held, beside == ran(0), r.outcome("e1") == ran(0))
    },
    scenario("shared-default") { r => // D-2
      r.init("i1")
      r.rule = id => if (id == "e1") "soft" else "ok"
      val lookup = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      lookup.reached()
      val drop   = r.gate("e2", "CTail")
      val joiner = r.start("e2") { r.ask("e2"); () }
      r.joined("e2")
      lookup.open(); owner.join(); drop.reached() // e2 holds e1's DEFAULT result, and is about to remove its entry
      val answer = r.gate("e3", "answer")
      val next   = r.start("e3") { r.ask("e3"); () }
      answer.reached()
      val before = r.probe()
      drop.open(); joiner.join()
      val held     = r.probe() // e3's lookup still runs, and its entry is gone
      val announce = r.gate("delegate", "DelegateEmit")
      val change   = r.start("change") { r.change().await(); () }
      announce.reached()
      val beside = r.ask("e4")
      val hit    = r.ask("e5")
      answer.open(); next.join()
      val back = r.ask("e6")
      announce.open(); change.join()
      r.look()
      assertTrue(
        r.outcome("e2") == Outcome("soft", 0, ran = false),
        before,
        !held,
        beside == ran(1),
        hit == cached(1),
        back == cached(0)
      )
    },
    scenario("shared-failure") { r => // D-2: a joiner of a failed lookup removes the entry twice
      r.init("i1")
      r.rule = id => if (id == "e1") "fail" else "ok"
      val lookup = r.gate("e1", "answer")
      val owner  = r.start("e1") { r.ask("e1"); () }
      lookup.reached()
      val drop   = r.gate("e2", "CTail")
      val retry  = r.gate("e2", "CRetry")
      val joiner = r.start("e2") { r.ask("e2"); () }
      r.joined("e2")
      lookup.open(); owner.join(); drop.reached()
      val answers = Seq("e3", "e4").map(id => id -> r.gate(id, "answer")).toMap
      val third   = r.start("e3") { r.ask("e3"); () }
      answers("e3").reached()
      drop.open(); retry.reached()
      val fourth = r.start("e4") { r.ask("e4"); () }
      answers("e4").reached() // beside e3's lookup
      retry.open(); joiner.join()
      val fifth = r.ask("e5") // beside both
      answers.values.foreach(_.open()); third.join(); fourth.join()
      r.look()
      assertTrue(
        r.outcome("e2") == ran(0),
        r.outcome("e3") == ran(0),
        r.outcome("e4") == ran(0),
        fifth == ran(0)
      )
    },
    // S3: the delegate's events
    scenario("events") { r =>
      r.init("i1")
      r.ask("e1")
      r.onEvent = n => if (n == 1 || n == 3) { r.ask(s"e${n + 1}"); () } // from the wrapper's own handler
      r.change().await()
      r.emit("ready").await()
      r.emit("error").await()
      r.emit("stale").await()
      r.stop("s1") // returns once the lane has delivered all of them
      r.look()
      assertTrue(r.outcome("e2") == ran(1), r.outcome("e4") == cached(1))
    },
    scenario("overlapping-callbacks") { r =>
      r.init("i1")
      r.ask("e1")
      val clears = Seq("em1", "em3").map(id => id -> r.gate(id, "EvClear")).toMap
      val first  = r.change()
      clears("em1").reached() // has bumped the epoch
      r.emit("error").await() // overtakes it
      val between = r.ask("e2") // under the new epoch, which the clear to come empties too
      clears("em1").open(); first.await()
      val again  = r.ask("e3")
      val second = r.change()
      clears("em3").reached()
      r.change().await()
      val newest = r.ask("e4")
      clears("em3").open(); second.await()
      r.look()
      assertTrue(between == ran(1), again == ran(1), newest == ran(3))
    },
    scenario("event-after-close") { r =>
      r.init("i1")
      r.emit("ready").await()
      val enqueue = r.gate("em2", "EvEnqueue") // has found the lane open
      val receive = r.gate("em3", "EvReceive") // has not begun, though the delegate read its channel
      val stale   = r.emit("stale")
      enqueue.reached()
      val config = r.change()
      receive.reached()
      val stopping = r.gate("s1", "StopDelegateReturn")
      val shutdown = r.start("s1")(r.stop("s1"))
      stopping.reached()
      enqueue.open(); receive.open(); stale.await(); config.await()
      r.change() // the channel is released: nobody is told
      stopping.open(); shutdown.join()
      r.look()
      assertCompletes
    },
    // S4: shutdown() and invalidateAll against lookups
    scenario("lookup-across-shutdown") { r =>
      r.init("i1")
      val answers = Seq("e1", "e2").map(id => id -> r.gate(id, "answer")).toMap
      val first   = r.start("e1") { r.ask("e1"); () }
      answers("e1").reached()
      r.invalidate("d1")
      val second = r.start("e2") { r.ask("e2"); () }
      answers("e2").reached()
      r.stop("s1")
      val third = r.ask("e3")
      answers.values.foreach(_.open()); first.join(); second.join()
      val hit = r.ask("e4")
      r.look()
      assertTrue(r.outcome("e1") == ran(0), r.outcome("e2") == ran(0), third == ran(0), hit == cached(0))
    },
    scenario("cached-across-shutdown") { r => // D-5
      r.init("i1")
      val stopping = r.gate("s1", "StopDelegateReturn")
      val shutdown = r.start("s1")(r.stop("s1"))
      stopping.reached()
      val during = r.ask("e1")
      stopping.open(); shutdown.join()
      val after = r.ask("e2")
      r.look()
      assertTrue(during == ran(0), after == cached(0))
    },
    // S5: a second shutdown()
    scenario("second-shutdown") { r => // D-3
      val inHandler                = new CountDownLatch(1)
      val handled                  = new CountDownLatch(1)
      @volatile var secondReturned = false
      @volatile var lateEvent      = false
      r.onEvent = {
        case 1 => inHandler.countDown(); CachingTraceRecorder.await(handled, "the handler was never let go")
        case _ => lateEvent = secondReturned
      }
      r.init("i1")
      r.emit("stale").await()
      r.emit("error").await()
      CachingTraceRecorder.await(inHandler, "no event reached the handler")
      val drain    = r.gate("s1", "StopDrain")
      val shutdown = r.start("s1")(r.stop("s1"))
      drain.reached(); drain.open()
      r.stop("s2")
      secondReturned = true
      handled.countDown(); shutdown.join()
      r.look()
      assertTrue(lateEvent)
    },
    // S6: initialize() against shutdown()
    scenario("late-init") { r => // D-4
      val enter = r.gate("i1", "InitDelegateEnter")
      val init  = r.start("i1") { r.init("i1"); () }
      enter.reached()
      r.stop("s1")
      enter.open(); init.join()
      r.look()
      assertCompletes
    },
    scenario("initialized-twice") { r =>
      val first  = r.init("i1")
      val second = r.init("i2")
      val miss   = r.ask("e1")
      r.stop("s1")
      r.stop("s2")
      val refused = r.init("i3")
      r.look()
      assertTrue(first, second, miss == ran(0), !refused)
    },
    scenario("never-initialized") { r =>
      r.change()
      r.stop("s1")
      val refused = r.init("i1")
      r.look()
      assertTrue(!refused)
    },
    // Nothing held: what the threads happen to do
    suite("contended")(
      contended("contended-1", seed = 1, threads = 4, each = 4, pauses = true),
      contended("contended-2", seed = 2, threads = 4, each = 4, pauses = true),
      contended("contended-3", seed = 3, threads = 4, each = 5, pauses = false),
      contended("contended-4", seed = 4, threads = 4, each = 5, pauses = false),
      contended("contended-expiry-1", seed = 5, threads = 3, each = 5, pauses = true, ttl = 3.millis),
      contended("contended-expiry-2", seed = 6, threads = 3, each = 5, pauses = true, ttl = 3.millis),
      contended("contended-eviction-1", seed = 7, threads = 3, each = 5, pauses = true, maxEntries = 1),
      contended("contended-eviction-2", seed = 8, threads = 3, each = 5, pauses = true, maxEntries = 1),
      contended("contended-shutdown-1", seed = 9, threads = 3, each = 4, pauses = true, shutdown = true),
      contended("contended-shutdown-2", seed = 10, threads = 3, each = 4, pauses = true, shutdown = true),
      interrupted("contended-interrupt-1", seed = 11),
      interrupted("contended-interrupt-2", seed = 12)
    )
  ) @@ TestAspect.ifEnvSet(Dir) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)

  /** Threads evaluate while the delegate changes twice and reports, the application invalidates, other flags fill a
    * small cache, and, with `shutdown`, two calls shut the wrapper down and one initializes it again. One evaluation
    * gets a `DEFAULT` result and one a failure.
    */
  private def contended(
    name: String,
    seed: Int,
    threads: Int,
    each: Int,
    pauses: Boolean,
    ttl: Duration = 5.minutes,
    maxEntries: Int = 100,
    shutdown: Boolean = false
  ) = scenario(name, ttl, maxEntries) { r =>
    val random                       = new Random(seed)
    val ids                          = random.shuffle((1 to threads * each).map(i => s"e$i").toList)
    val odd                          = Map(ids(0) -> "soft", ids(1) -> "fail")
    def sometimes(millis: Int): Unit = if (pauses) Thread.sleep(random.synchronized(random.nextInt(millis + 1)).toLong)
    r.rule = id => odd.getOrElse(id, "ok")
    r.pause = step => if (step == "CEval" || step == "answer") sometimes(1)
    r.init("i1")
    val go                                = new CountDownLatch(1)
    def work(name: String)(body: => Unit) = r.start(name) { CachingTraceRecorder.await(go, "no start"); body }
    val callers                           = (0 until threads).map(t =>
      work(s"caller-$t")((1 to each).foreach { i => r.ask(s"e${t * each + i}"); sometimes(1) })
    )
    val others = Seq(
      work("delegate") {
        sometimes(2); r.change().await(); sometimes(2); r.emit("stale").await(); sometimes(2); r.change().await(); ()
      },
      work("d1") { sometimes(4); r.invalidate("d1") },
      work("others")(if (maxEntries == 1) (1 to 6).foreach { _ => r.others(2); sometimes(1) }),
      work("s1")(if (shutdown) { sometimes(5); r.stop("s1") }),
      work("s2")(if (shutdown) { sometimes(5); r.stop("s2") }),
      work("i2")(if (shutdown) { sometimes(5); r.init("i2"); () })
    )
    go.countDown()
    (callers ++ others).foreach(_.join())
    r.look()
    assertTrue(ids.forall(id => Try(r.outcome(id)).isSuccess))
  }

  /** Slow lookups, and callers that give up a while after they have joined one. Only a joiner is interrupted: the model
    * has no interrupted owner.
    */
  private def interrupted(name: String, seed: Int) = scenario(name) { r =>
    val random                  = new Random(seed)
    def upTo(millis: Int): Unit = Thread.sleep(random.synchronized(random.nextInt(millis + 1)).toLong)
    r.pause = step => if (step == "answer") Thread.sleep(3)
    r.init("i1")
    val owners = (0 until 2).map(t => r.start(s"caller-$t")((1 to 4).foreach { i => r.ask(s"e${t * 4 + i}"); upTo(1) }))
    val events = r.start("delegate")((1 to 3).foreach { _ => upTo(5); r.change().await() })
    val impatient = (9 to 14).map { i =>
      upTo(3)
      val caller = r.start(s"e$i") { r.ask(s"e$i"); () }
      r.start(s"timeout-$i")(if (r.joins(s"e$i")) { upTo(3); caller.interrupt() }) -> caller
    }
    (owners :+ events).foreach(_.join())
    impatient.foreach { case (timeout, caller) => timeout.join(); caller.join() }
    r.look()
    assertCompletes
  }
}
