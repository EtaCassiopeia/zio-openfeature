package zio.openfeature.extras

import zio.openfeature.{FeatureFlags, FeatureFlagsConfig, MultiProviderStrategy, ProviderStatus}
import zio.openfeature.internal.{OrderedEmitter, ProviderEvaluations}

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProviderBridge,
  FeatureProvider => OFFeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState
}
import zio._
import zio.test._
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}

/** What CircuitBreakerProvider sends when a poll of the provider's `getState()` moves the circuit, and which of a
  * poll's answers it keeps.
  */
object CircuitBreakerStatePollSpec extends ZIOSpecDefault {

  import ProviderEvent.{PROVIDER_ERROR => Error, PROVIDER_READY => Ready, PROVIDER_STALE => Stale}

  /** A poll that has read its answer and not yet returned it. */
  final private class Hold(val answer: ProviderState) {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    def awaitEntered(): Boolean = entered.await(10, TimeUnit.SECONDS)
  }

  final private class Delegate(name: String = "polled") extends CachingInvalidationRaceSpec.GatedProvider {
    @volatile var answer: () => ProviderState = () => ProviderState.READY
    @volatile var code: ErrorCode             = null
    @volatile var onInitialize: () => Unit    = () => ()
    val polls                                 = new AtomicInteger(0)
    private val held                          = new AtomicReference[Option[Hold]](None)

    def reports(state: ProviderState): Unit = answer = () => state

    def holdNextPoll(state: ProviderState): Hold = {
      val hold = new Hold(state)
      held.set(Some(hold))
      hold
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = {
      val providerName = name
      new Metadata { override def getName: String = providerName }
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState = {
      polls.incrementAndGet()
      held.getAndSet(None) match {
        case Some(hold) =>
          hold.entered.countDown()
          val _ = hold.release.await(10, TimeUnit.SECONDS)
          hold.answer
        case None => answer()
      }
    }

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: OFEvaluationContext) =
      if (code == null) ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
      else ProviderEvaluations.error[java.lang.Boolean](default, code, "scripted")

    override def initialize(ctx: OFEvaluationContext): Unit = onInitialize()

    private def details = ProviderEventDetails.builder().build()

    def ready(): Unit  = { emitProviderReady(details).await(); () }
    def error(): Unit  = { emitProviderError(details).await(); () }
    def stale(): Unit  = { emitProviderStale(details).await(); () }
    def marker(): Unit = { emitProviderConfigurationChanged(details).await(); () }

    /** Emits `READY` without waiting for the wrapper to have taken it. */
    def startReady(): dev.openfeature.sdk.Awaitable = emitProviderReady(details)
  }

  private class ManualTicker extends Ticker {
    private val now                = new AtomicLong(0L)
    def advance(d: Duration): Unit = { val _ = now.addAndGet(d.toNanos) }
    override def nanos(): Long     = now.get()
  }

  private val ctx = new ImmutableContext("user-1")

  private val everyRead = CircuitBreakerProviderConfig.default
    .withFailureThreshold(1)
    .withEvaluationTimeout(Duration.Infinity)
    .withStateCheckInterval(Duration.Zero)

  private val hourly = everyRead.withStateCheckInterval(1.hour)

  private val bounded = everyRead.withEvaluationTimeout(500.millis)

  // How long the body took, with what it returned.
  private def timed[A](body: => A): (A, Duration) = {
    val start  = java.lang.System.nanoTime()
    val result = body
    (result, Duration.fromNanos(java.lang.System.nanoTime() - start))
  }

  private def evaluate(cb: CircuitBreakerProvider): Boolean =
    scala.util.Try(cb.getBooleanEvaluation("flag", false, ctx)).isSuccess

  /** A wrapper and everything it sends, configuration changes left out. */
  final private class Recorded(config: CircuitBreakerProviderConfig) {
    val delegate        = new Delegate
    val ticker          = new ManualTicker
    val cb              = CircuitBreakerProvider(delegate, config, ticker)
    private val events  = new ConcurrentLinkedQueue[ProviderEvent]()
    private val markers = new Semaphore(0)

    EventProviderBridge.attach(
      cb,
      (event, _) =>
        if (event == ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) markers.release()
        else { val _ = events.add(event) }
    )

    def initialize(): Unit = cb.initialize(ctx)

    // The marker takes the same way as every other event, so nothing sent before it is still to come.
    def sent(): List[ProviderEvent] = {
      delegate.marker()
      require(markers.tryAcquire(10, TimeUnit.SECONDS), "the marker never arrived")
      events.toArray.toList.map(_.asInstanceOf[ProviderEvent])
    }
  }

  private def recorded(config: CircuitBreakerProviderConfig = everyRead): Recorded = {
    val r = new Recorded(config)
    r.initialize()
    r
  }

  private def announcedOnce(name: String)(answer: () => ProviderState) =
    test(name) {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.answer = answer
        val down   = List.fill(3)(evaluate(r.cb))
        val opened = r.sent()
        r.delegate.reports(ProviderState.READY)
        val up  = List.fill(3)(evaluate(r.cb))
        val all = r.sent()
        assertTrue(
          down == List(false, false, false),
          opened == List(Stale),
          up == List(true, true, true),
          all == List(Stale, Ready)
        )
      }
    }

  /** The wrapper's ordered lane. Its monitor is the one lock every emission takes on its way in. */
  private def laneOf(cb: CircuitBreakerProvider): AnyRef = {
    val field = classOf[CircuitBreakerProvider].getDeclaredFields
      .find(_.getType == classOf[OrderedEmitter])
      .getOrElse(throw new AssertionError("no lane on CircuitBreakerProvider"))
    field.setAccessible(true)
    field.get(cb)
  }

  private def daemon(name: String)(body: => Unit): Thread = {
    val thread = new Thread(() => body, name)
    thread.setDaemon(true)
    thread.start()
    thread
  }

  private def blockedOn(lock: AnyRef): Boolean = {
    val id = java.lang.System.identityHashCode(lock)
    java.lang.management.ManagementFactory.getThreadMXBean
      .dumpAllThreads(false, false)
      .exists(t =>
        t.getThreadState == Thread.State.BLOCKED && Option(t.getLockInfo).exists(_.getIdentityHashCode == id)
      )
  }

  private def eventually(condition: => Boolean): Boolean = {
    val deadline = java.lang.System.nanoTime() + 5.seconds.toNanos
    var met      = condition
    while (!met && java.lang.System.nanoTime() < deadline) {
      Thread.`yield`()
      met = condition
    }
    met
  }

  def spec = suite("CircuitBreakerStatePollSpec")(
    suite("a circuit a poll opens is announced once, and once more when a poll closes it")(
      announcedOnce("ERROR")(() => ProviderState.ERROR),
      announcedOnce("FATAL")(() => ProviderState.FATAL),
      announcedOnce("STALE")(() => ProviderState.STALE),
      announcedOnce("an exception")(() => throw new RuntimeException("state down")),
      announcedOnce("a LinkageError")(() => throw new NoClassDefFoundError("missing"))
    ),
    test("the provider's ERROR and READY after a poll's STALE are passed on") {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.reports(ProviderState.ERROR)
        val _ = evaluate(r.cb)
        r.delegate.error()
        r.delegate.ready()
        val all = r.sent()
        assertTrue(all == List(Stale, Error, Ready))
      }
    },
    test("the provider's first READY after a poll's is not sent again, the second is") {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.reports(ProviderState.ERROR)
        val _ = evaluate(r.cb)
        r.delegate.reports(ProviderState.READY)
        val _ = evaluate(r.cb)
        r.delegate.ready()
        val first = r.sent()
        r.delegate.ready()
        val all = r.sent()
        assertTrue(first == List(Stale, Ready), all == List(Stale, Ready, Ready))
      }
    },
    test("the provider's first STALE after a poll's is not sent again, the second is") {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.reports(ProviderState.ERROR)
        val _ = evaluate(r.cb)
        r.delegate.stale()
        val first = r.sent()
        r.delegate.stale()
        val all = r.sent()
        assertTrue(first == List(Stale), all == List(Stale, Stale))
      }
    },
    test("a poll that agrees with the provider's ERROR sends nothing") {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.error()
        r.delegate.reports(ProviderState.ERROR)
        val read = evaluate(r.cb)
        val all  = r.sent()
        assertTrue(!read, all == List(Error))
      }
    },
    test("a polled STALE that lets the next call probe under HalfOpen is announced") {
      ZIO.attemptBlocking {
        val r = recorded(everyRead.withStalePolicy(StalePolicy.HalfOpen))
        r.delegate.error()
        r.delegate.reports(ProviderState.STALE)
        r.delegate.code = ErrorCode.FLAG_NOT_FOUND
        val _   = List.fill(2)(evaluate(r.cb))
        val all = r.sent()
        assertTrue(r.cb.breaker.isHalfOpen, all == List(Error, Stale))
      }
    },
    test("a polled STALE under Ignore sends nothing") {
      ZIO.attemptBlocking {
        val r = recorded(everyRead.withStalePolicy(StalePolicy.Ignore))
        r.delegate.reports(ProviderState.STALE)
        val read = evaluate(r.cb)
        val all  = r.sent()
        assertTrue(read, all == Nil)
      }
    },
    test("a circuit failures opened is not polled") {
      ZIO.attemptBlocking {
        val r = recorded()
        r.delegate.code = ErrorCode.GENERAL
        val _      = evaluate(r.cb)
        val before = r.delegate.polls.get()
        val _      = List.fill(3)(evaluate(r.cb))
        assertTrue(r.cb.breaker.isOpen, r.delegate.polls.get() == before)
      }
    },
    test("a poll that fails on an interrupted thread leaves the next call to poll") {
      ZIO.attemptBlocking {
        val r = recorded(hourly)
        r.ticker.advance(2.hours)
        r.delegate.answer = () => throw new RuntimeException("cut short")
        Thread.currentThread().interrupt()
        val _    = evaluate(r.cb)
        val kept = Thread.interrupted()
        r.delegate.reports(ProviderState.ERROR)
        val read = evaluate(r.cb)
        val all  = r.sent()
        assertTrue(kept, !read, all == List(Stale))
      }
    },
    test("an answer older than the provider's READY does not open the circuit, and the next call polls again") {
      val r = recorded(hourly)
      r.ticker.advance(2.hours)
      val hold = r.delegate.holdNextPoll(ProviderState.ERROR)
      for {
        read    <- ZIO.attemptBlocking(evaluate(r.cb)).fork
        entered <- ZIO.attemptBlocking(hold.awaitEntered())
        _       <- ZIO.attemptBlocking(r.delegate.ready())
        _       <- ZIO.succeed(hold.release.countDown())
        served  <- read.join
        before = r.delegate.polls.get()
        _    <- ZIO.attemptBlocking(evaluate(r.cb))
        sent <- ZIO.attemptBlocking(r.sent())
      } yield assertTrue(entered, served, r.delegate.polls.get() == before + 1, sent == List(Ready))
    },
    test("an answer older than an initialize() does not open the circuit") {
      val r = recorded(hourly)
      r.ticker.advance(2.hours)
      val hold = r.delegate.holdNextPoll(ProviderState.ERROR)
      for {
        read    <- ZIO.attemptBlocking(evaluate(r.cb)).fork
        entered <- ZIO.attemptBlocking(hold.awaitEntered())
        _       <- ZIO.attemptBlocking(r.initialize())
        _       <- ZIO.succeed(hold.release.countDown())
        served  <- read.join
        sent    <- ZIO.attemptBlocking(r.sent())
      } yield assertTrue(entered, served, r.cb.breaker.isClosed, sent == Nil)
    },
    test("an answer older than the failure of an initialize() does not half-open the circuit") {
      val r        = recorded(hourly.withStalePolicy(StalePolicy.HalfOpen))
      val starting = new CountDownLatch(1)
      val fail     = new CountDownLatch(1)
      r.delegate.onInitialize = () => {
        starting.countDown()
        val _ = fail.await(10, TimeUnit.SECONDS)
        throw new RuntimeException("cannot start")
      }
      for {
        init    <- ZIO.attemptBlocking(r.initialize()).either.fork
        inside  <- ZIO.attemptBlocking(starting.await(10, TimeUnit.SECONDS))
        hold    <- ZIO.succeed(r.delegate.holdNextPoll(ProviderState.STALE))
        read    <- ZIO.attemptBlocking(evaluate(r.cb)).fork
        entered <- ZIO.attemptBlocking(hold.awaitEntered())
        _       <- ZIO.succeed(fail.countDown())
        failed  <- init.join
        _       <- ZIO.succeed(hold.release.countDown())
        _       <- read.join
        sent    <- ZIO.attemptBlocking(r.sent())
      } yield assertTrue(inside, entered, failed.isLeft, r.cb.breaker.isOpen, sent == Nil)
    },
    test("an answer older than a READY held for a probe does not open the half-open circuit") {
      val r = recorded()
      r.delegate.error()
      r.ticker.advance(everyRead.resetTimeout)
      r.delegate.code = ErrorCode.FLAG_NOT_FOUND
      val _    = evaluate(r.cb)
      val hold = r.delegate.holdNextPoll(ProviderState.ERROR)
      for {
        read    <- ZIO.attemptBlocking(evaluate(r.cb)).fork
        entered <- ZIO.attemptBlocking(hold.awaitEntered())
        _       <- ZIO.attemptBlocking(r.delegate.ready())
        _       <- ZIO.succeed(hold.release.countDown())
        _       <- read.join
        halfOpen = r.cb.breaker.isHalfOpen
        _      <- ZIO.succeed(r.delegate.code = null)
        probed <- ZIO.attemptBlocking(evaluate(r.cb))
        sent   <- ZIO.attemptBlocking(r.sent())
      } yield assertTrue(entered, halfOpen, probed, r.cb.breaker.isClosed, sent == List(Error, Ready))
    },
    test("a poll waits while an event is being decided") {
      ZIO.attemptBlocking {
        val r    = recorded()
        val lane = laneOf(r.cb)
        val held = new CountDownLatch(1)
        val go   = new CountDownLatch(1)
        val _    = daemon("lane-hold") {
          lane.synchronized {
            held.countDown()
            val _ = go.await(10, TimeUnit.SECONDS)
          }
        }
        val holding = held.await(5, TimeUnit.SECONDS)
        val emitted = r.delegate.startReady()
        val parked  = eventually(blockedOn(lane))
        r.delegate.reports(ProviderState.ERROR)
        val reader  = daemon("reader") { val _ = evaluate(r.cb) }
        val waiting = eventually(reader.getState == Thread.State.BLOCKED)
        val closed  = r.cb.breaker.isClosed
        go.countDown()
        reader.join(10000)
        emitted.await()
        val all = r.sent()
        assertTrue(holding, parked, waiting, closed, all == List(Ready, Stale))
      }
    },
    test("the provider's first event after an initialize() is sent whatever the poll inside it said") {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.reports(ProviderState.ERROR)
        r.initialize()
        val opened = r.sent()
        r.delegate.stale()
        val all = r.sent()
        assertTrue(opened == List(Stale), all == List(Stale, Stale))
      }
    },
    suite("a getState() that hangs")(
      test("holds only the call that polls, for the timeout, and is not called again") {
        ZIO.attemptBlocking {
          val r                = recorded(bounded)
          val before           = r.delegate.polls.get()
          val hold             = r.delegate.holdNextPoll(ProviderState.READY)
          val (first, waited)  = timed(evaluate(r.cb))
          val (others, passed) = timed(List.fill(20)(evaluate(r.cb)))
          val polled           = r.delegate.polls.get() - before
          hold.release.countDown()
          assertTrue(
            first,
            waited >= bounded.evaluationTimeout,
            others.forall(identity),
            passed < 5.seconds,
            polled == 1
          )
        }
      },
      test("opens the circuit with an ERROR that comes after the timeout, announced once") {
        ZIO.attemptBlocking {
          val r      = recorded(bounded)
          val hold   = r.delegate.holdNextPoll(ProviderState.ERROR)
          val served = evaluate(r.cb)
          val closed = r.cb.breaker.isClosed
          r.delegate.reports(ProviderState.ERROR)
          hold.release.countDown()
          val opened = eventually(r.cb.breaker.isOpen)
          val after  = List.fill(3)(evaluate(r.cb))
          val all    = r.sent()
          assertTrue(served, closed, opened, after == List(false, false, false), all == List(Stale))
        }
      },
      test("leaves a circuit a poll opened to its probe, and the other calls are rejected at once") {
        ZIO.attemptBlocking {
          val r = recorded(bounded)
          r.delegate.reports(ProviderState.ERROR)
          val opened             = !evaluate(r.cb)
          val hold               = r.delegate.holdNextPoll(ProviderState.ERROR)
          val held               = evaluate(r.cb)
          val (rejected, passed) = timed(List.fill(20)(evaluate(r.cb)))
          r.ticker.advance(bounded.resetTimeout)
          val probed = evaluate(r.cb)
          val closed = r.cb.breaker.isClosed
          val all    = r.sent()
          hold.release.countDown()
          assertTrue(
            opened,
            !held,
            rejected.forall(!_),
            passed < 5.seconds,
            probed,
            closed,
            all == List(Stale, Ready)
          )
        }
      },
      test("holds an initialize() for the timeout, which polls afresh, and its late answer is announced") {
        ZIO.attemptBlocking {
          val r           = recorded(bounded)
          val older       = r.delegate.holdNextPoll(ProviderState.READY)
          val _           = evaluate(r.cb)
          val before      = r.delegate.polls.get()
          val own         = r.delegate.holdNextPoll(ProviderState.ERROR)
          val (_, waited) = timed(r.initialize())
          val polled      = r.delegate.polls.get() - before
          val closed      = r.cb.breaker.isClosed
          own.release.countDown()
          val opened = eventually(r.cb.breaker.isOpen)
          val all    = r.sent()
          older.release.countDown()
          assertTrue(waited < 5.seconds, polled == 1, closed, opened, all == List(Stale))
        }
      },
      test("does not hold a shutdown()") {
        ZIO.attemptBlocking {
          val r           = recorded(bounded)
          val hold        = r.delegate.holdNextPoll(ProviderState.ERROR)
          val _           = evaluate(r.cb)
          val (_, waited) = timed(r.cb.shutdown())
          hold.release.countDown()
          assertTrue(waited < 5.seconds)
        }
      },
      test("lets an interrupted caller go at once, and its answer still counts") {
        ZIO.attemptBlocking {
          val r       = recorded(bounded.withEvaluationTimeout(1.minute))
          val hold    = r.delegate.holdNextPoll(ProviderState.ERROR)
          val outcome = new AtomicReference[Option[(String, Boolean)]](None)
          val reader  = daemon("reader") {
            val message =
              scala.util.Try(r.cb.getBooleanEvaluation("flag", false, ctx)).fold(_.getMessage, _ => "served")
            outcome.set(Some((message, Thread.currentThread().isInterrupted)))
          }
          val entered = hold.awaitEntered()
          reader.interrupt()
          reader.join(5000)
          val seen = outcome.get()
          hold.release.countDown()
          val opened = eventually(r.cb.breaker.isOpen)
          assertTrue(entered, seen == Some(("Evaluation was interrupted", true)), opened)
        }
      }
    ),
    test("an InterruptedException of the provider's own opens the circuit when the poll has a thread of its own") {
      ZIO.attemptBlocking {
        val r = recorded(bounded)
        r.delegate.answer = () => throw new InterruptedException("the provider's own")
        val read = evaluate(r.cb)
        val flag = Thread.interrupted()
        val all  = r.sent()
        assertTrue(!read, !flag, all == List(Stale))
      }
    },
    test(
      "without a timeout the caller's thread polls, and an OutOfMemoryError reaches it and does not end the polling"
    ) {
      ZIO.attemptBlocking {
        val r      = recorded()
        val poller = new AtomicReference[Option[Thread]](None)
        r.delegate.answer = () => {
          poller.set(Some(Thread.currentThread()))
          throw new OutOfMemoryError("scripted")
        }
        val thrown =
          try { val _ = r.cb.getBooleanEvaluation("flag", false, ctx); "none" }
          catch { case e: OutOfMemoryError => e.getMessage }
        r.delegate.reports(ProviderState.ERROR)
        val read = evaluate(r.cb)
        assertTrue(poller.get().contains(Thread.currentThread()), thrown == "scripted", !read, r.cb.breaker.isOpen)
      }
    },
    test("a chain with a serving fallback reads Stale when a poll opens a member's circuit") {
      val delegate = new Delegate("primary")
      val breaker  = CircuitBreakerProvider(delegate, everyRead)
      val chain    = FeatureFlags.multiProvider(
        List[OFFeatureProvider](breaker, new Delegate("fallback")),
        MultiProviderStrategy.FirstSuccessful
      )
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(chain, FeatureFlagsConfig.default.withIsolatedApi).build
          ff = env.get[FeatureFlags]
          _      <- ZIO.succeed(delegate.reports(ProviderState.ERROR))
          value  <- ff.boolean("flag", default = false)
          status <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Stale).timeout(5.seconds)
        } yield assertTrue(value, breaker.breaker.isOpen, status == Some(ProviderStatus.Stale))
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
