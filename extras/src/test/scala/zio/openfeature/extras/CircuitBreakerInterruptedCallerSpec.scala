package zio.openfeature.extras

import zio.openfeature.{FeatureFlagError, FeatureFlags, ProviderStatus}
import zio.openfeature.internal.ProviderEvaluations

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvaluation,
  ProviderState,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import dev.openfeature.sdk.multiprovider.{FirstSuccessfulStrategy, MultiProvider}
import zio._
import zio.test._
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}

/** An interrupt is the caller's, not the provider's: it does not count towards opening the circuit, and the caller's
  * interrupt flag is still set afterwards.
  */
object CircuitBreakerInterruptedCallerSpec extends ZIOSpecDefault {

  private val ctx = new ImmutableContext("user-1")

  /** The key picks the behaviour; any other key answers `true` at once. */
  final private class Controlled(name: String = "controlled") extends FeatureProvider {
    val calls       = new AtomicInteger(0)
    val hangs       = new AtomicInteger(0)
    val gate        = new CountDownLatch(1)
    val entered     = new CountDownLatch(1)
    val interrupted = new CountDownLatch(1)

    @volatile var onPoll: () => ProviderState = () => ProviderState.READY

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = {
      val providerName = name
      new Metadata { override def getName: String = providerName }
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState = onPoll()

    private def answer: ProviderEvaluation[java.lang.Boolean] =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")

    // Bounded, so a call nothing ends fails its test instead of hanging the run.
    private def hang(): ProviderEvaluation[java.lang.Boolean] = {
      entered.countDown()
      try { val _ = gate.await(20, TimeUnit.SECONDS) }
      catch {
        case e: InterruptedException =>
          interrupted.countDown()
          throw e
      }
      answer
    }

    override def getBooleanEvaluation(
      k: String,
      d: java.lang.Boolean,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = {
      val _ = calls.incrementAndGet()
      k match {
        case "hang"            => hang()
        case "hang-once"       => if (hangs.getAndIncrement() == 0) hang() else answer
        case "fail"            => throw new RuntimeException("boom")
        case "interrupted"     => throw new InterruptedException("the provider's own")
        case "code"            => ProviderEvaluations.error[java.lang.Boolean](d, ErrorCode.GENERAL, "backend error")
        case "clear-then-fail" =>
          val _ = Thread.interrupted()
          throw new RuntimeException("boom")
        case "oom"   => throw new OutOfMemoryError("planted")
        case "check" =>
          if (Thread.interrupted()) throw new InterruptedException()
          answer
        case _ => answer
      }
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
  }

  /** Counts `done` down once a boolean evaluation of `inner` has returned or thrown. */
  final private class Recorded(inner: FeatureProvider, done: CountDownLatch) extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = inner.getMetadata

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      try inner.getBooleanEvaluation(k, d, c)
      finally done.countDown()
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = inner.getStringEvaluation(k, d, c)
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      inner.getIntegerEvaluation(k, d, c)
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      inner.getDoubleEvaluation(k, d, c)
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = inner.getObjectEvaluation(k, d, c)
  }

  private class ManualTicker extends Ticker {
    private val now                = new AtomicLong(0L)
    def advance(d: Duration): Unit = { val _ = now.addAndGet(d.toNanos) }
    override def nanos(): Long     = now.get()
  }

  // What a read gave its caller, and whether the thread's interrupt flag was set afterwards. Reading it clears it.
  final private case class Read(result: Either[Throwable, String], flagSet: Boolean)

  private def read(provider: FeatureProvider, key: String): Read = {
    val result =
      try Right(provider.getBooleanEvaluation(key, false, ctx).getReason)
      catch { case e: Throwable => Left(e) }
    Read(result, Thread.interrupted())
  }

  private def interruptedRead(provider: FeatureProvider, key: String): Read = {
    Thread.currentThread().interrupt()
    read(provider, key)
  }

  private def onItsOwnThread(provider: FeatureProvider, key: String): (Thread, AtomicReference[Option[Read]]) = {
    val result = new AtomicReference[Option[Read]](None)
    val caller = new Thread(() => result.set(Some(read(provider, key))))
    caller.start()
    (caller, result)
  }

  // Interrupts the caller once the delegate holds its call. None when the caller did not come back.
  private def interruptedWhileWaiting(provider: FeatureProvider, delegate: Controlled, key: String): Option[Read] = {
    val (caller, result) = onItsOwnThread(provider, key)
    val entered          = delegate.entered.await(10, TimeUnit.SECONDS)
    caller.interrupt()
    caller.join(10000)
    if (entered) result.get() else None
  }

  private def interruptedError(r: Read): Boolean =
    r.result.left.toOption.exists {
      case e: GeneralError => e.getMessage == "Evaluation was interrupted"
      case _               => false
    }

  private def failures(breaker: CircuitBreakerProvider): Int = breaker.breaker.stateRef.get().consecutiveFailures

  private type Build =
    (FeatureProvider, CircuitBreakerProviderConfig) => ZIO[
      Scope,
      FeatureFlagError.InvalidConfiguration,
      CircuitBreakerProvider
    ]

  private def shutDown(breaker: CircuitBreakerProvider): URIO[Scope, Any] =
    ZIO.addFinalizer(ZIO.succeed(breaker.shutdown()))

  private val viaApply: Build  = (p, c) => ZIO.succeed(CircuitBreakerProvider(p, c)).tap(shutDown)
  private val viaMake: Build   = (p, c) => CircuitBreakerProvider.make(p, c).tap(shutDown)
  private val viaScoped: Build = (p, c) => CircuitBreakerProvider.scoped(p, c)

  // Built in an uninterruptible region, so the captured runtime is uninterruptible.
  private val viaUninterruptible: Build = (p, c) => CircuitBreakerProvider.make(p, c).uninterruptible.tap(shutDown)

  private val builds: List[(String, Build)] = List(
    "apply"                 -> viaApply,
    "make"                  -> viaMake,
    "make, uninterruptible" -> viaUninterruptible,
    "scoped"                -> viaScoped
  )

  private val bounded   = CircuitBreakerProviderConfig.default.withEvaluationTimeout(30.seconds)
  private val unbounded = CircuitBreakerProviderConfig.default.withEvaluationTimeout(Duration.Infinity)

  private val controlled: URIO[Scope, Controlled] =
    ZIO.acquireRelease(ZIO.succeed(new Controlled))(p => ZIO.succeed(p.gate.countDown()))

  private def withBreaker[A](build: Build, config: CircuitBreakerProviderConfig)(
    run: (CircuitBreakerProvider, Controlled) => A
  ) =
    ZIO.scoped {
      for {
        delegate <- controlled
        breaker  <- build(delegate, config)
        result   <- ZIO.attemptBlocking(run(breaker, delegate))
      } yield result
    }

  private def probeInterrupted(build: Build, config: CircuitBreakerProviderConfig) =
    withBreaker(build, config.withHalfOpenMaxCalls(2)) { (breaker, delegate) =>
      breaker.breaker.trip()
      breaker.breaker.transitionToHalfOpen()
      val first   = read(breaker, "ok")
      val probe   = interruptedWhileWaiting(breaker, delegate, "hang")
      val between = breaker.breaker.currentState
      val next    = read(breaker, "ok")
      (first, probe, between, next, breaker.breaker.isClosed)
    }.map { case (first, probe, between, next, closed) =>
      assertTrue(
        first.result == Right("STATIC"),
        probe.exists(_.result.isLeft),
        probe.exists(_.flagSet),
        between == CircuitState.HalfOpen(1, probing = false, 0L),
        next.result == Right("STATIC"),
        closed
      )
    }

  private def finiteTimeout(name: String, build: Build) =
    suite(s"finite timeout, built with $name")(
      test("an already interrupted caller gets the error without a provider call") {
        withBreaker(build, bounded) { (breaker, delegate) =>
          val _ = read(breaker, "fail")
          val r = interruptedRead(breaker, "ok")
          (r, delegate.calls.get(), failures(breaker))
        }.map { case (r, calls, count) =>
          assertTrue(interruptedError(r), r.flagSet, calls == 1, count == 1)
        }
      },
      test("a waiting caller is released at once and the provider's thread is interrupted") {
        withBreaker(build, bounded) { (breaker, delegate) =>
          val _ = read(breaker, "fail")
          val r = interruptedWhileWaiting(breaker, delegate, "hang")
          (r, delegate.interrupted.await(10, TimeUnit.SECONDS), failures(breaker))
        }.map { case (r, providerInterrupted, count) =>
          assertTrue(r.exists(interruptedError), r.exists(_.flagSet), providerInterrupted, count == 1)
        }
      },
      test("an interrupted probe leaves the circuit half-open with a free slot") {
        probeInterrupted(build, bounded)
      }
    )

  private def noTimeout(name: String, build: Build) =
    suite(s"no timeout, built with $name")(
      test("an answer on an interrupted thread counts") {
        withBreaker(build, unbounded) { (breaker, _) =>
          val _ = read(breaker, "fail")
          val r = interruptedRead(breaker, "ok")
          (r, failures(breaker))
        }.map { case (r, count) =>
          assertTrue(r.result == Right("STATIC"), r.flagSet, count == 0)
        }
      },
      test("an InterruptedException, an error code and a failure after the flag was cleared do not count") {
        withBreaker(build, unbounded) { (breaker, _) =>
          val _       = read(breaker, "fail")
          val own     = read(breaker, "interrupted")
          val before  = interruptedRead(breaker, "interrupted")
          val code    = interruptedRead(breaker, "code")
          val cleared = interruptedRead(breaker, "clear-then-fail")
          (own, before, code, cleared, failures(breaker))
        }.map { case (own, before, code, cleared, count) =>
          assertTrue(own.result.isLeft, own.flagSet, before.result.isLeft, before.flagSet) &&
          assertTrue(code.result.isRight, code.flagSet, cleared.result.isLeft, !cleared.flagSet, count == 1)
        }
      },
      test("a call interrupted while the provider answers does not count") {
        withBreaker(build, unbounded) { (breaker, delegate) =>
          val _ = read(breaker, "fail")
          val r = interruptedWhileWaiting(breaker, delegate, "hang")
          (r, failures(breaker))
        }.map { case (r, count) =>
          assertTrue(r.exists(_.result.isLeft), r.exists(_.flagSet), count == 1)
        }
      },
      test("an interrupted probe leaves the circuit half-open with a free slot") {
        probeInterrupted(build, unbounded)
      }
    )

  private val guards = suite("what still opens the circuit")(
    test("the breaker's own timeout") {
      withBreaker(viaMake, bounded.withEvaluationTimeout(100.millis).withFailureThreshold(1)) { (breaker, _) =>
        val r = read(breaker, "hang")
        (r, breaker.breaker.isOpen)
      }.map { case (r, open) => assertTrue(r.result.isLeft, open) }
    },
    test("a provider's own InterruptedException with a finite timeout") {
      withBreaker(viaMake, bounded.withFailureThreshold(1)) { (breaker, _) =>
        val r = read(breaker, "interrupted")
        (r, breaker.breaker.isOpen)
      }.map { case (r, open) => assertTrue(r.result.isLeft, !r.flagSet, open) }
    },
    test("an ordinary failure, with a finite timeout and without") {
      ZIO
        .foreach(List(bounded, unbounded)) { config =>
          withBreaker(viaMake, config.withFailureThreshold(1)) { (breaker, _) =>
            val _ = read(breaker, "fail")
            breaker.breaker.isOpen
          }
        }
        .map(open => assertTrue(open == List(true, true)))
    },
    test("an OutOfMemoryError without a timeout, which reaches the caller and is reported") {
      ZIO.scoped {
        for {
          delegate <- controlled
          breaker = CircuitBreakerProvider(delegate, unbounded.withFailureThreshold(1))
          env <- FeatureFlags.fromProvider(breaker).build
          ff = env.get[FeatureFlags]
          r      <- ZIO.attemptBlocking(read(breaker, "oom"))
          status <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Stale).timeout(10.seconds)
        } yield assertTrue(
          r.result.left.toOption.exists(_.isInstanceOf[OutOfMemoryError]),
          breaker.breaker.isOpen,
          status == Some(ProviderStatus.Stale)
        )
      }
    }
  )

  private val polls = suite("an interrupted state poll does not open the circuit")(
    List[(String, () => ProviderState)](
      "a wrapped interrupt" -> (() =>
        if (Thread.currentThread().isInterrupted) throw new RuntimeException(new InterruptedException())
        else ProviderState.READY
      ),
      "a bare InterruptedException" -> (() =>
        if (Thread.interrupted()) throw new InterruptedException() else ProviderState.READY
      )
    ).map { case (name, poll) =>
      test(name) {
        withBreaker(viaMake, unbounded.withStateCheckInterval(Duration.Zero)) { (breaker, delegate) =>
          delegate.onPoll = poll
          val r = interruptedRead(breaker, "ok")
          (r, breaker.breaker.isOpen)
        }.map { case (r, open) => assertTrue(r.result == Right("STATIC"), r.flagSet, !open) }
      }
    }: _*
  )

  // Interrupts a probe at a random moment, over and over: whenever it comes, the slot is free once the caller is back.
  private def randomInterrupts(config: CircuitBreakerProviderConfig) =
    withBreaker(viaApply, config.withHalfOpenMaxCalls(Int.MaxValue)) { (breaker, _) =>
      breaker.breaker.trip()
      breaker.breaker.transitionToHalfOpen()
      val random    = new java.util.Random(7L)
      var slotTaken = 0
      var flagLost  = 0
      var lost      = 0
      (1 to 2000).foreach { _ =>
        val (caller, result) = onItsOwnThread(breaker, "check")
        var spins            = random.nextInt(5000)
        while (spins > 0) { Thread.onSpinWait(); spins -= 1 }
        caller.interrupt()
        caller.join(10000)
        result.get() match {
          case Some(r) => if (r.result.isLeft && !r.flagSet) flagLost += 1
          case None    => lost += 1
        }
        breaker.breaker.currentState match {
          case CircuitState.HalfOpen(_, false, _) => ()
          case _                                  => slotTaken += 1
        }
      }
      (slotTaken, flagLost, lost)
    }.map { case (slotTaken, flagLost, lost) => assertTrue(slotTaken == 0, flagLost == 0, lost == 0) }

  private val nested = suite("nested")(
    test("a breaker inside another counts nothing when the outer one's timeout interrupts it") {
      ZIO.scoped {
        for {
          delegate <- controlled
          inner    <- viaApply(delegate, bounded)
          done = new CountDownLatch(1)
          outer <- viaApply(new Recorded(inner, done), bounded.withEvaluationTimeout(1.second))
          r     <- ZIO.attemptBlocking(read(outer, "hang"))
          ended <- ZIO.attemptBlocking(done.await(10, TimeUnit.SECONDS))
        } yield assertTrue(r.result.isLeft, ended, failures(outer) == 1, failures(inner) == 0)
      }
    },
    test("in a firstSuccessful chain an interrupted caller is answered by the next member") {
      withBreaker(viaApply, bounded) { (breaker, delegate) =>
        val fallback = new Controlled("fallback")
        val chain    = new MultiProvider(
          java.util.Arrays.asList[FeatureProvider](breaker, fallback),
          new FirstSuccessfulStrategy()
        )
        val r = interruptedRead(chain, "ok")
        (r, delegate.calls.get(), fallback.calls.get())
      }.map { case (r, primary, fallback) =>
        assertTrue(r.result == Right("STATIC"), r.flagSet, primary == 0, fallback == 1)
      }
    },
    test("inside a CachingProvider a caller that joined an interrupted lookup calls the breaker itself") {
      withBreaker(viaApply, bounded) { (breaker, delegate) =>
        val cache                = CachingProvider(breaker)
        val (owner, ownerRead)   = onItsOwnThread(cache, "hang-once")
        val entered              = delegate.entered.await(10, TimeUnit.SECONDS)
        val (joiner, joinerRead) = onItsOwnThread(cache, "hang-once")
        val deadline             = java.lang.System.nanoTime() + 10.seconds.toNanos
        while (joiner.getState != Thread.State.WAITING && java.lang.System.nanoTime() < deadline) Thread.onSpinWait()
        owner.interrupt()
        owner.join(10000)
        joiner.join(10000)
        (entered, ownerRead.get(), joinerRead.get(), failures(breaker))
      }.map { case (entered, owner, joiner, count) =>
        assertTrue(
          entered,
          owner.exists(_.result.left.toOption.exists(_.getMessage.contains("Evaluation was interrupted"))),
          joiner.exists(_.result == Right("STATIC")),
          count == 0
        )
      }
    },
    test("through FeatureFlags an interrupted probe stays Stale and the next one reports Ready") {
      ZIO.scoped {
        for {
          delegate <- controlled
          ticker  = new ManualTicker
          breaker = CircuitBreakerProvider(delegate, bounded.withFailureThreshold(1), ticker)
          env <- FeatureFlags.fromProvider(breaker).build
          ff = env.get[FeatureFlags]
          _     <- ZIO.attemptBlocking(read(breaker, "fail"))
          stale <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Stale).timeout(10.seconds)
          _     <- ZIO.succeed(ticker.advance(1.minute))
          probe <- ZIO.attemptBlocking(interruptedWhileWaiting(breaker, delegate, "hang"))
          after <- ff.providerStatus
          value <- ff.boolean("ok", default = false)
          ready <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Ready).timeout(10.seconds)
        } yield assertTrue(
          stale == Some(ProviderStatus.Stale),
          probe.exists(interruptedError),
          after == ProviderStatus.Stale,
          value,
          ready == Some(ProviderStatus.Ready)
        )
      }
    }
  )

  // Reads on an interrupted thread, as often as it takes to open the circuit; whether the flag was set after each read.
  private def interruptedReads(breaker: CircuitBreakerProvider): Seq[Boolean] =
    (1 to breaker.config.failureThreshold).map { _ =>
      Thread.currentThread().interrupt()
      try { val _ = breaker.getBooleanEvaluation("flag", false, ctx) }
      catch { case _: Exception => () }
      Thread.interrupted()
    }

  private def wrappers =
    List("default timeout" -> CircuitBreakerProvider.DefaultEvaluationTimeout, "no timeout" -> Duration.Infinity)
      .map { case (name, timeout) =>
        name -> CircuitBreakerProvider(
          new CachingInvalidationRaceSpec.GatedProvider,
          CircuitBreakerProviderConfig.default.withEvaluationTimeout(timeout)
        )
      }

  def spec = suite("CircuitBreakerInterruptedCallerSpec")(
    suite("interrupted callers of a healthy provider do not open the circuit")(
      wrappers.map { case (name, breaker) =>
        test(name) {
          ZIO
            .attemptBlocking {
              val _ = interruptedReads(breaker)
              breaker.getBooleanEvaluation("flag", false, ctx).getReason
            }
            .map(reason => assertTrue(reason == "STATIC"))
        }
      }: _*
    ),
    suite("a read on an interrupted thread keeps the interrupt flag")(
      wrappers.map { case (name, breaker) =>
        test(name)(ZIO.attemptBlocking(interruptedReads(breaker)).map(kept => assertTrue(kept.forall(identity))))
      }: _*
    ),
    suite("by timeout and constructor")(builds.flatMap { case (name, build) =>
      List(finiteTimeout(name, build), noTimeout(name, build))
    }: _*),
    guards,
    polls,
    suite("interrupts at random moments of a probe")(
      test("finite timeout")(randomInterrupts(bounded)),
      test("no timeout")(randomInterrupts(unbounded))
    ),
    nested
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
