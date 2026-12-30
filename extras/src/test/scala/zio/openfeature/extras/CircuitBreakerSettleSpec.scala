package zio.openfeature.extras

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProviderBridge,
  FeatureProvider => OFFeatureProvider,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState
}
import dev.openfeature.sdk.exceptions.FatalError
import zio._
import zio.openfeature.{
  AcquireState,
  AcquireStatus,
  FeatureFlagRegistry,
  FeatureFlags,
  FeatureFlagsAdmin,
  FeatureFlagsConfig,
  MultiProviderStrategy,
  ProviderStatus
}
import zio.openfeature.internal.{ProviderEvaluations, StatusAfterInit}
import zio.test._
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

/** The circuit and the status once `initialize()` has returned: a fresh start, open only for what the provider has
  * reported since the call began or says of itself afterwards, and reported as such.
  */
object CircuitBreakerSettleSpec extends ZIOSpecDefault {

  import ProviderEvent.{PROVIDER_ERROR => Error, PROVIDER_READY => Ready, PROVIDER_STALE => Stale}

  /** An evaluation that has started and not yet answered. */
  final private class Hold(val code: ErrorCode) {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    def awaitEntered(): Boolean = entered.await(10, TimeUnit.SECONDS)
  }

  final private class Delegate(name: String = "settled") extends CachingInvalidationRaceSpec.GatedProvider {
    @volatile var state: () => ProviderState = () => ProviderState.READY
    @volatile var code: ErrorCode            = null
    @volatile var onInitialize: () => Unit   = () => ()
    val shutdowns                            = new AtomicInteger(0)
    private val held                         = new AtomicReference[Option[Hold]](None)

    def reports(s: ProviderState): Unit = state = () => s

    def holdNextCall(answer: ErrorCode): Hold = {
      val hold = new Hold(answer)
      held.set(Some(hold))
      hold
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = {
      val providerName = name
      new Metadata { override def getName: String = providerName }
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState                    = state()
    override def initialize(ctx: OFEvaluationContext): Unit = onInitialize()
    override def shutdown(): Unit                           = { val _ = shutdowns.incrementAndGet() }

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: OFEvaluationContext) = {
      val answer = held.getAndSet(None) match {
        case Some(hold) =>
          hold.entered.countDown()
          val _ = hold.release.await(10, TimeUnit.SECONDS)
          hold.code
        case None => code
      }
      if (answer == null) ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
      else ProviderEvaluations.error[java.lang.Boolean](default, answer, "scripted")
    }

    private def details = ProviderEventDetails.builder().message("down").build()

    def error(): Unit  = { emitProviderError(details).await(); () }
    def stale(): Unit  = { emitProviderStale(details).await(); () }
    def ready(): Unit  = { emitProviderReady(details).await(); () }
    def marker(): Unit = { emitProviderConfigurationChanged(details).await(); () }

    def fatal(): Unit = {
      emitProviderError(
        ProviderEventDetails.builder().message("refused").errorCode(ErrorCode.PROVIDER_FATAL).build()
      ).await()
      ()
    }

    def startReady(): dev.openfeature.sdk.Awaitable = emitProviderReady(details)
  }

  final private class ManualTicker extends Ticker {
    private val now                = new AtomicLong(0L)
    def advance(d: Duration): Unit = { val _ = now.addAndGet(d.toNanos) }
    override def nanos(): Long     = now.get()
  }

  private val ctx = new ImmutableContext("user-1")

  private val everyRead = CircuitBreakerProviderConfig.default
    .withFailureThreshold(1)
    .withEvaluationTimeout(Duration.Infinity)
    .withStateCheckInterval(Duration.Zero)

  private def evaluate(cb: CircuitBreakerProvider): Boolean =
    scala.util.Try(cb.getBooleanEvaluation("flag", false, ctx)).isSuccess

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(cb: CircuitBreakerProvider): ProviderState = cb.getState

  private def daemon(name: String)(body: => Unit): Thread = {
    val thread = new Thread(() => body, name)
    thread.setDaemon(true)
    thread.start()
    thread
  }

  /** A wrapper and everything it sends, with the error code of each, configuration changes left out. */
  final private class Recorded(config: CircuitBreakerProviderConfig) {
    val delegate        = new Delegate
    val ticker          = new ManualTicker
    val cb              = CircuitBreakerProvider(delegate, config, ticker)
    private val events  = new ConcurrentLinkedQueue[(ProviderEvent, ErrorCode)]()
    private val markers = new Semaphore(0)

    EventProviderBridge.attach(
      cb,
      (event, details) =>
        if (event == ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) markers.release()
        else { val _ = events.add((event, details.getErrorCode)) }
    )

    def initialize(): Unit = cb.initialize(ctx)

    def initializeFails(): Boolean = scala.util.Try(initialize()).isFailure

    // The marker takes the same way as every other event, so nothing sent before it is still to come.
    def sentWithCodes(): List[(ProviderEvent, ErrorCode)] = {
      delegate.marker()
      require(markers.tryAcquire(10, TimeUnit.SECONDS), "the marker never arrived")
      events.toArray.toList.map(_.asInstanceOf[(ProviderEvent, ErrorCode)])
    }

    def sent(): List[ProviderEvent] = sentWithCodes().map(_._1)
  }

  private def initialized(config: CircuitBreakerProviderConfig = everyRead): Recorded = {
    val r = new Recorded(config)
    r.initialize()
    r
  }

  /** One way a circuit opens. A polled one leaves the provider's state in `ERROR`. */
  final private case class Opening(name: String, open: Recorded => Unit)

  private val openings = List(
    Opening(
      "a failed initialize()",
      r => {
        r.delegate.onInitialize = () => throw new RuntimeException("cannot start")
        val _ = r.initializeFails()
        r.delegate.onInitialize = () => ()
      }
    ),
    Opening("an ERROR event", r => { r.initialize(); r.delegate.error() }),
    Opening("a STALE event", r => { r.initialize(); r.delegate.stale() }),
    Opening(
      "a poll",
      r => {
        r.initialize()
        r.delegate.reports(ProviderState.ERROR)
        val _ = evaluate(r.cb)
      }
    ),
    Opening(
      "failed evaluations",
      r => {
        r.initialize()
        r.delegate.code = ErrorCode.GENERAL
        val _ = evaluate(r.cb)
        r.delegate.code = null
      }
    )
  )

  private def opened(opening: Opening): Recorded = {
    val r = new Recorded(everyRead)
    opening.open(r)
    require(r.cb.breaker.isOpen, s"${opening.name} did not open the circuit")
    r
  }

  private def startsAgain(r: Recorded): Unit = {
    r.delegate.reports(ProviderState.READY)
    r.initialize()
  }

  private def forEveryOpening(row: String)(check: Opening => TestResult) =
    suite(row)(openings.map(o => test(o.name)(ZIO.attemptBlocking(check(o)))): _*)

  private def openAfter(name: String)(during: Delegate => Unit)(expected: ProviderState) =
    test(name) {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.onInitialize = () => during(r.delegate)
        r.initialize()
        val open = r.cb.breaker.isOpen
        val read = evaluate(r.cb)
        assertTrue(open, !read, stateOf(r.cb) == expected)
      }
    }

  private def closedAfter(name: String, config: CircuitBreakerProviderConfig)(during: Delegate => Unit) =
    test(name) {
      ZIO.attemptBlocking {
        val r = new Recorded(config)
        r.delegate.onInitialize = () => during(r.delegate)
        r.initialize()
        assertTrue(r.cb.breaker.isClosed, evaluate(r.cb))
      }
    }

  private def statement(cb: CircuitBreakerProvider): Option[(ProviderState, Option[String])] =
    StatusAfterInit.of(cb).map(s => (s.state, s.message))

  private def states(name: String)(prepare: Delegate => Unit)(expected: (ProviderState, Option[String])) =
    test(name) {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.onInitialize = () => prepare(r.delegate)
        r.initialize()
        assertTrue(statement(r.cb) == Some(expected))
      }
    }

  private def served(provider: OFFeatureProvider, config: FeatureFlagsConfig = FeatureFlagsConfig.default) =
    FeatureFlags.fromProvider(provider, config, statusRef = None, apiOverride = Some(OpenFeatureAPI.createIsolated()))

  private def async = FeatureFlagsConfig.default.withAsyncInit

  private def reaches(flags: FeatureFlags, status: ProviderStatus): UIO[Boolean] =
    flags.providerStatus.repeatUntil(_ == status).timeout(5.seconds).map(_.isDefined)

  private def messages(e: Throwable): List[String] =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).map(x => String.valueOf(x.getMessage)).toList

  private def breaker(prepare: Delegate => Unit, name: String = "settled"): (Delegate, CircuitBreakerProvider) = {
    val delegate = new Delegate(name)
    prepare(delegate)
    (delegate, CircuitBreakerProvider(delegate, everyRead))
  }

  private def errorDuringStart(d: Delegate): Unit = d.onInitialize = () => d.error()
  private def polledError(d: Delegate): Unit      = d.reports(ProviderState.ERROR)

  private def chain(member: OFFeatureProvider, strategy: MultiProviderStrategy.Strategy): OFFeatureProvider =
    FeatureFlags.multiProvider(List[OFFeatureProvider](member, new Delegate("fallback")), strategy)

  private val strategies = List(
    "firstMatch"      -> MultiProviderStrategy.FirstMatch,
    "firstSuccessful" -> MultiProviderStrategy.FirstSuccessful
  )

  private def recoversWithoutEvents(state: ProviderState) =
    test(s"a provider only getState() tells about, $state: starts Stale, and is Ready again with it") {
      val delegate = new Delegate
      delegate.reports(state)
      ZIO.scoped {
        for {
          env <- served(
            CircuitBreakerProvider(delegate, everyRead.withResetTimeout(Duration.Infinity)),
            async
          ).build
          flags = env.get[FeatureFlags]
          started <- reaches(flags, ProviderStatus.Stale)
          _       <- ZIO.succeed(delegate.reports(ProviderState.READY))
          read    <- flags.boolean("flag", false).either
          ready   <- reaches(flags, ProviderStatus.Ready)
        } yield assertTrue(started, read == Right(true), ready)
      }
    }

  private def swapTo(prepare: Delegate => Unit, expected: ProviderStatus) = {
    val previous = new Delegate("previous")
    ZIO.scoped {
      for {
        env <- served(previous).build
        flags = env.get[FeatureFlags]
        swap      <- env.get[FeatureFlagsAdmin].setProvider(breaker(prepare)._2).either
        reached   <- reaches(flags, expected)
        shutdowns <- ZIO.succeed(previous.shutdowns.get()).repeatUntil(_ == 1).timeout(5.seconds)
      } yield assertTrue(swap.isRight, reached, shutdowns == Some(1))
    }
  }

  private def rollbackTo(badly: Delegate => Unit, expected: ProviderStatus) = {
    val (delegate, cb) = breaker(_ => ())
    ZIO.scoped {
      for {
        env <- served(cb).build
        flags = env.get[FeatureFlags]
        _ <- ZIO.succeed(badly(delegate))
        failing = new Delegate("failing")
        _       <- ZIO.succeed(failing.onInitialize = () => throw new RuntimeException("cannot start"))
        swap    <- env.get[FeatureFlagsAdmin].setProvider(failing).either
        reached <- reaches(flags, expected)
      } yield assertTrue(swap.isLeft, reached)
    }
  }

  private def registryClient(prepare: Delegate => Unit) = {
    val (delegate, cb) = breaker(prepare)
    ZIO.scoped {
      for {
        env <- FeatureFlagRegistry.fromProvider(cb).build
        registry = env.get[FeatureFlagRegistry]
        first <- registry.getClient("orders").either
        _     <- ZIO.succeed(delegate.onInitialize = () => ())
        again <- registry.getClient("orders").either
      } yield (first, again)
    }
  }

  private def oneRoundWithAFailureDuringTheStart: Task[Boolean] = {
    val (delegate, cb) = breaker(_ => ())
    delegate.onInitialize = () => {
      delegate.code = ErrorCode.GENERAL
      val _ = evaluate(cb)
      delegate.code = null
    }
    ZIO.scoped {
      for {
        env <- served(cb, async).build
        flags = env.get[FeatureFlags]
        seen    <- Promise.make[Nothing, Unit]
        _       <- env.get[FeatureFlagsAdmin].onConfigurationChanged((_, _) => seen.succeed(()).unit)
        _       <- flags.providerStatus.repeatUntil(_ != ProviderStatus.NotReady).timeout(5.seconds)
        _       <- ZIO.attemptBlocking(delegate.marker())
        marked  <- seen.await.timeout(5.seconds)
        settled <- reaches(flags, ProviderStatus.Ready)
      } yield marked.isDefined && settled
    }
  }

  def spec = suite("CircuitBreakerSettleSpec")(
    forEveryOpening("a circuit that was open before is closed") { opening =>
      val r = opened(opening)
      startsAgain(r)
      assertTrue(r.cb.breaker.isClosed, evaluate(r.cb), stateOf(r.cb) == ProviderState.READY)
    },
    forEveryOpening("a running probe no longer counts") { opening =>
      val r = opened(opening)
      r.ticker.advance(everyRead.resetTimeout)
      val hold    = r.delegate.holdNextCall(ErrorCode.GENERAL)
      val reader  = daemon("probe") { val _ = evaluate(r.cb) }
      val entered = hold.awaitEntered()
      val probing = r.cb.breaker.isHalfOpen
      startsAgain(r)
      val closed = r.cb.breaker.isClosed
      hold.release.countDown()
      reader.join(10000)
      assertTrue(entered, probing, closed, r.cb.breaker.isClosed, evaluate(r.cb))
    },
    test("evaluations that fail during the call leave the circuit closed, and the status Ready again") {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.onInitialize = () => {
          r.delegate.code = ErrorCode.GENERAL
          val _ = evaluate(r.cb)
          r.delegate.code = null
        }
        r.initialize()
        val all = r.sent()
        assertTrue(r.cb.breaker.isClosed, evaluate(r.cb), all == List(Stale, Ready))
      }
    },
    test("a call admitted before that fails later does not open the closed circuit") {
      ZIO.attemptBlocking {
        val r       = initialized()
        val hold    = r.delegate.holdNextCall(ErrorCode.GENERAL)
        val reader  = daemon("slow") { val _ = evaluate(r.cb) }
        val entered = hold.awaitEntered()
        r.initialize()
        hold.release.countDown()
        reader.join(10000)
        assertTrue(entered, r.cb.breaker.isClosed, evaluate(r.cb))
      }
    },
    test("a call admitted before that succeeds later does not forget a failure counted since") {
      ZIO.attemptBlocking {
        val r       = initialized(everyRead.withFailureThreshold(2))
        val hold    = r.delegate.holdNextCall(null)
        val reader  = daemon("slow") { val _ = evaluate(r.cb) }
        val entered = hold.awaitEntered()
        r.initialize()
        r.delegate.code = ErrorCode.GENERAL
        val _ = evaluate(r.cb)
        hold.release.countDown()
        reader.join(10000)
        val _ = evaluate(r.cb)
        assertTrue(entered, r.cb.breaker.isOpen)
      }
    },
    suite("a report during the call leaves the circuit open")(
      openAfter("ERROR")(_.error())(ProviderState.ERROR),
      openAfter("STALE under Open")(_.stale())(ProviderState.STALE),
      openAfter("ERROR, then STALE") { d => d.error(); d.stale() }(ProviderState.ERROR)
    ),
    forEveryOpening("an ERROR during the call leaves a circuit that was open before open") { opening =>
      val r = opened(opening)
      r.delegate.onInitialize = () => r.delegate.error()
      startsAgain(r)
      assertTrue(r.cb.breaker.isOpen, !evaluate(r.cb), stateOf(r.cb) == ProviderState.ERROR)
    },
    forEveryOpening("a STALE during the call leaves a circuit that was open before open") { opening =>
      val r = opened(opening)
      r.delegate.onInitialize = () => r.delegate.stale()
      startsAgain(r)
      assertTrue(
        r.cb.breaker.isOpen,
        !evaluate(r.cb),
        stateOf(r.cb) == ProviderState.STALE,
        statement(r.cb) == Some((ProviderState.STALE, Some("down")))
      )
    },
    forEveryOpening("an ERROR, then a READY, during the call close the circuit") { opening =>
      val r = opened(opening)
      r.delegate.onInitialize = () => { r.delegate.error(); r.delegate.ready() }
      startsAgain(r)
      assertTrue(r.cb.breaker.isClosed, evaluate(r.cb))
    },
    test("an ERROR during the call on a circuit that was already open, then the provider's READY, closes it") {
      ZIO.attemptBlocking {
        val r = initialized()
        r.delegate.error()
        r.delegate.onInitialize = () => r.delegate.error()
        r.initialize()
        val open = r.cb.breaker.isOpen
        r.delegate.ready()
        assertTrue(open, r.cb.breaker.isClosed, evaluate(r.cb))
      }
    },
    suite("an unhealthy state after the call opens the circuit")(
      openAfter("ERROR")(_.reports(ProviderState.ERROR))(ProviderState.ERROR),
      openAfter("FATAL")(_.reports(ProviderState.FATAL))(ProviderState.ERROR),
      openAfter("STALE")(_.reports(ProviderState.STALE))(ProviderState.STALE),
      openAfter("getState() throws")(d => d.state = () => throw new RuntimeException("state down"))(ProviderState.ERROR)
    ),
    closedAfter("a STALE event under Ignore leaves the circuit closed", everyRead.withStalePolicy(StalePolicy.Ignore))(
      _.stale()
    ),
    closedAfter(
      "a STALE event under HalfOpen leaves the circuit closed",
      everyRead.withStalePolicy(StalePolicy.HalfOpen)
    )(_.stale()),
    test("the state is read at every initialize(), also just after a poll") {
      ZIO.attemptBlocking {
        val r = initialized(everyRead.withStateCheckInterval(1.hour))
        val _ = evaluate(r.cb)
        r.delegate.reports(ProviderState.ERROR)
        r.initialize()
        assertTrue(r.cb.breaker.isOpen)
      }
    },
    test("polls during the call announce nothing") {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.onInitialize = () => {
          r.delegate.reports(ProviderState.ERROR)
          val _ = evaluate(r.cb)
          r.delegate.reports(ProviderState.READY)
          val _ = evaluate(r.cb)
        }
        r.initialize()
        val all = r.sent()
        assertTrue(all == Nil)
      }
    },
    test("an initialize() on an interrupted thread whose getState() throws leaves the circuit and status agreeing") {
      ZIO.attemptBlocking {
        val r = initialized()
        r.delegate.error()
        r.delegate.state = () => throw new RuntimeException("cut short")
        Thread.currentThread().interrupt()
        r.initialize()
        val kept = Thread.interrupted()
        assertTrue(kept, r.cb.breaker.isClosed, statement(r.cb) == Some((ProviderState.READY, None)))
      }
    },
    suite("the status after the call")(
      states("closed")(_ => ())((ProviderState.READY, None)),
      states("the provider's ERROR")(_.error())((ProviderState.ERROR, Some("down"))),
      states("the provider's FATAL")(_.fatal())((ProviderState.FATAL, Some("refused"))),
      states("the provider's STALE")(_.stale())((ProviderState.STALE, Some("down"))),
      states("a polled ERROR")(_.reports(ProviderState.ERROR))(
        (ProviderState.STALE, Some("Circuit breaker open due to delegate state poll reported unhealthy"))
      ),
      states("a polled STALE")(_.reports(ProviderState.STALE))(
        (ProviderState.STALE, Some("Circuit breaker open due to delegate state poll reported STALE"))
      ),
      test("a poll's own reason, not the message of an ERROR a probe has disproved since") {
        ZIO.attemptBlocking {
          val r = initialized()
          r.delegate.onInitialize = () => r.delegate.error()
          r.initialize()
          r.ticker.advance(everyRead.resetTimeout)
          val probed = evaluate(r.cb)
          r.delegate.reports(ProviderState.ERROR)
          val _ = evaluate(r.cb)
          assertTrue(
            probed,
            statement(r.cb) == Some(
              (ProviderState.STALE, Some("Circuit breaker open due to delegate state poll reported unhealthy"))
            )
          )
        }
      },
      test("none before initialize(), after a failed one, and after shutdown()") {
        ZIO.attemptBlocking {
          val r      = new Recorded(everyRead)
          val before = statement(r.cb)
          r.initialize()
          r.delegate.onInitialize = () => throw new RuntimeException("cannot start")
          val _      = r.initializeFails()
          val failed = statement(r.cb)
          r.delegate.onInitialize = () => ()
          r.initialize()
          r.cb.shutdown()
          assertTrue(before == None, failed == None, statement(r.cb) == None)
        }
      }
    ),
    test("a failure after a READY sent during the call is followed by an ERROR, FATAL for a FatalError") {
      ZIO.attemptBlocking {
        val r = new Recorded(everyRead)
        r.delegate.onInitialize = () => {
          r.delegate.ready()
          throw new FatalError("refused")
        }
        val failed = r.initializeFails()
        val all    = r.sentWithCodes()
        assertTrue(failed, all == List((Ready, null), (Error, ErrorCode.PROVIDER_FATAL)))
      }
    },
    test("a READY just before a failing initialize() never leaves Ready over an open circuit, 300 rounds") {
      ZIO.attemptBlocking {
        val violations = (1 to 300).count { _ =>
          val r       = new Recorded(everyRead)
          val pending = new AtomicReference[dev.openfeature.sdk.Awaitable](null)
          r.delegate.onInitialize = () => {
            pending.set(r.delegate.startReady())
            throw new RuntimeException("cannot start")
          }
          val _ = r.initializeFails()
          pending.get().await()
          val all  = r.sent()
          val over = all.lastOption == Some(Ready) && r.cb.breaker.isOpen
          r.cb.shutdown()
          over
        }
        assertTrue(violations == 0)
      }
    },
    test("3000 calls of initialize() against four reading threads, every second one with an ERROR") {
      ZIO.attemptBlocking {
        val r       = new Recorded(everyRead)
        val done    = new AtomicBoolean(false)
        val readers = (1 to 4).map(i => daemon(s"reader-$i")(while (!done.get()) { val _ = evaluate(r.cb) }))
        val wrong   =
          try
            (1 to 3000).count { i =>
              val failing = i % 2 == 0
              r.delegate.onInitialize = () => if (failing) r.delegate.error()
              r.initialize()
              if (failing) !r.cb.breaker.isOpen else !r.cb.breaker.isClosed
            }
          finally done.set(true)
        readers.foreach(_.join(10000))
        r.cb.shutdown()
        assertTrue(wrong == 0)
      }
    },
    recoversWithoutEvents(ProviderState.ERROR),
    recoversWithoutEvents(ProviderState.FATAL),
    recoversWithoutEvents(ProviderState.STALE),
    test("a synchronous build fails with the provider's message") {
      ZIO.scoped {
        for {
          result <- served(breaker(errorDuringStart)._2).build.either
        } yield assertTrue(result.left.exists(e => messages(e).exists(_.contains("down"))))
      }
    },
    test("a synchronous build fails after a fatal event, and an asynchronous one is Fatal") {
      def fatal(d: Delegate): Unit = d.onInitialize = () => d.fatal()
      ZIO.scoped {
        for {
          sync  <- served(breaker(fatal)._2).build.either
          env   <- served(breaker(fatal)._2, async).build
          flags <- ZIO.succeed(env.get[FeatureFlags])
          state <- reaches(flags, ProviderStatus.Fatal)
        } yield assertTrue(sync.left.exists(e => messages(e).exists(_.contains("refused"))), state)
      }
    },
    test("a FATAL reported after a start in ERROR reaches the status") {
      val (delegate, cb) = breaker(errorDuringStart)
      ZIO.scoped {
        for {
          env <- served(cb, async).build
          flags = env.get[FeatureFlags]
          started <- reaches(flags, ProviderStatus.Error)
          _       <- ZIO.attemptBlocking(delegate.fatal())
          fatal   <- reaches(flags, ProviderStatus.Fatal)
        } yield assertTrue(started, fatal)
      }
    },
    test("a swap to a breaker whose provider sends an ERROR succeeds with Error, and shuts the previous one down") {
      swapTo(errorDuringStart, ProviderStatus.Error)
    },
    test("a swap to a breaker whose provider reads ERROR succeeds with Stale, and shuts the previous one down") {
      swapTo(polledError, ProviderStatus.Stale)
    },
    test("a rollback to a provider that sends an ERROR when it starts again is Error") {
      rollbackTo(errorDuringStart, ProviderStatus.Error)
    },
    test("a rollback to a provider that reads ERROR when it starts again is Stale") {
      rollbackTo(polledError, ProviderStatus.Stale)
    },
    test("a registry's getClient fails after an ERROR event, and the next call initializes again") {
      registryClient(errorDuringStart).map { case (first, again) => assertTrue(first.isLeft, again.isRight) }
    },
    test("a registry's getClient gives a Stale client after a poll") {
      val (_, cb) = breaker(polledError)
      ZIO.scoped {
        for {
          env    <- FeatureFlagRegistry.fromProvider(cb).build
          client <- env.get[FeatureFlagRegistry].getClient("orders")
          status <- reaches(client, ProviderStatus.Stale)
        } yield assertTrue(status)
      }
    },
    test("a cache around the breaker passes the status on") {
      ZIO.scoped {
        for {
          env    <- served(CachingProvider(breaker(polledError)._2), async).build
          status <- reaches(env.get[FeatureFlags], ProviderStatus.Stale)
        } yield assertTrue(status)
      }
    },
    suite("a chain with the breaker as a member")(
      strategies.flatMap { case (name, strategy) =>
        List(
          test(s"$name: a synchronous build over a polled ERROR is Stale") {
            ZIO.scoped {
              for {
                env <- served(chain(breaker(polledError)._2, strategy)).build
                flags = env.get[FeatureFlags]
                status <- reaches(flags, ProviderStatus.Stale)
                read   <- flags.boolean("flag", false).either
              } yield assertTrue(
                status,
                strategy != MultiProviderStrategy.FirstSuccessful || read == Right(true)
              )
            }
          },
          test(s"$name: an asynchronous build over a polled ERROR is Stale") {
            ZIO.scoped {
              served(chain(breaker(polledError)._2, strategy), async).build
                .flatMap(env => reaches(env.get[FeatureFlags], ProviderStatus.Stale))
                .map(status => assertTrue(status))
            }
          },
          test(s"$name: a synchronous build fails after an ERROR event") {
            ZIO.scoped {
              for {
                result <- served(chain(breaker(errorDuringStart)._2, strategy)).build.either
              } yield assertTrue(result.isLeft)
            }
          },
          test(s"$name: an asynchronous build is Error after an ERROR event") {
            ZIO.scoped {
              for {
                env <- served(chain(breaker(errorDuringStart)._2, strategy), async).build
                flags = env.get[FeatureFlags]
                status <- reaches(flags, ProviderStatus.Error)
                read   <- flags.boolean("flag", false).either
              } yield assertTrue(
                status,
                strategy != MultiProviderStrategy.FirstSuccessful || read == Right(true)
              )
            }
          }
        )
      }: _*
    ),
    test("fromAcquireAsync switches to such a breaker with status Stale, and the fallback answers") {
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromAcquireAsync(
              ZIO.succeed(breaker(polledError)._2),
              ZIO.succeed(new Delegate("fallback")),
              FeatureFlagsConfig.default.withIsolatedApi
            )
            .build
          flags = env.get[FeatureFlags]
          live   <- env.get[AcquireStatus].changes.filter(_ != AcquireState.Constructing).runHead.timeout(10.seconds)
          status <- reaches(flags, ProviderStatus.Stale)
          read   <- flags.boolean("flag", false).either
        } yield assertTrue(live.flatten == Some(AcquireState.Live), status, read == Right(true))
      }
    },
    test("with the Java SDK alone a read names the open circuit") {
      ZIO.attemptBlocking {
        val api = OpenFeatureAPI.createIsolated()
        try {
          api.setProviderAndWait(breaker(errorDuringStart)._2)
          val details = api.getClient.getBooleanDetails("flag", java.lang.Boolean.FALSE)
          assertTrue(
            String.valueOf(details.getErrorMessage).contains("Circuit breaker rejected: open for"),
            String.valueOf(details.getErrorMessage).contains("delegate reported unhealthy state")
          )
        } finally api.shutdown()
      }
    },
    test("a STALE sent during a slow initialize() shows once it returns") {
      val (delegate, cb) = breaker(_ => ())
      val sent           = new CountDownLatch(1)
      val release        = new CountDownLatch(1)
      delegate.onInitialize = () => {
        delegate.stale()
        sent.countDown()
        val _ = release.await(10, TimeUnit.SECONDS)
      }
      ZIO.scoped {
        for {
          env <- served(cb, async).build
          flags = env.get[FeatureFlags]
          _      <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          inside <- ZIO.attemptBlocking(sent.await(10, TimeUnit.SECONDS))
          during <- flags.providerStatus
          _      <- ZIO.succeed(release.countDown())
          stale  <- reaches(flags, ProviderStatus.Stale)
        } yield assertTrue(inside, during == ProviderStatus.NotReady, stale)
      }
    },
    test("a failure during the call does not leave Stale over the closed circuit, 200 rounds") {
      ZIO
        .foreach((1 to 200).toList)(_ => oneRoundWithAFailureDuringTheStart)
        .map(rounds => assertTrue(rounds.count(!_) == 0))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
}
