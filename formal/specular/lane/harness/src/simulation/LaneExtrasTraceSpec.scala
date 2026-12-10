package zio.openfeature.extras

import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

import dev.openfeature.sdk.{
  EvaluationContext,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  Value
}
import zio._
import zio.test._
import zio.openfeature.ProviderStatus
import zio.openfeature.testkit.{FaultyProvider, TestFeatureProvider, TraceProbe}
import zio.openfeature.testkit.LaneHarness._

/** Phase 2.5 harness scenarios for the lane model's extras wrappers (spec/instrumentation-spec.md Sec. 3.3, S3 and S4):
  * x wrapped by a `CachingProvider` or a `CircuitBreakerProvider` ("X" in the model), re-emitting x's events through
  * the wrapper's own lane. Built and recorded as LaneScenarioTraceSpec's runs are (LaneHarness).
  */
object LaneExtrasTraceSpec extends ZIOSpecDefault {

  /** Runs of a race that needs luck: each is a separate trace. */
  private val Repeats = 4

  /** The breaker's clock: the test moves it past the reset timeout (no `TestClock` reaches a `Ticker`). */
  final private class ManualTicker extends Ticker {
    private val now                 = new AtomicLong(0L)
    def nanos(): Long               = now.get()
    def advance(by: Duration): Unit = now.addAndGet(by.toNanos): Unit
  }

  /** x's flags, behind the breaker. An evaluation the test arms records its outcome (`EvalOutcome`) on the evaluating
    * thread just before it answers or throws: the breaker's decision on that outcome (recordSuccess / recordFailure and
    * the READY / STALE it emits) follows on the same thread, so the record comes before any effect of the outcome.
    * Unarmed evaluations answer and record nothing.
    */
  final private class RecordingFlags(trace: Option[TraceProbe]) extends FeatureProvider {
    private val next = new AtomicReference[Option[Boolean]](None)

    def arm(ok: Boolean): Unit = next.set(Some(ok))

    override def getMetadata: Metadata = new Metadata { override def getName: String = "x-flags" }

    private def answer[A](value: A): ProviderEvaluation[A] =
      next.getAndSet(None) match {
        case Some(false) =>
          recordNow(trace, "EvalOutcome:fail")
          throw new RuntimeException("x: unavailable")
        case Some(true) =>
          recordNow(trace, "EvalOutcome:ok")
          ProviderEvaluation.builder[A]().value(value).reason("STATIC").build()
        case None => ProviderEvaluation.builder[A]().value(value).reason("STATIC").build()
      }

    override def getBooleanEvaluation(
      key: String,
      defaultValue: java.lang.Boolean,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = answer(java.lang.Boolean.TRUE)

    override def getStringEvaluation(
      key: String,
      defaultValue: String,
      ctx: EvaluationContext
    ): ProviderEvaluation[String] = answer("on")

    override def getIntegerEvaluation(
      key: String,
      defaultValue: java.lang.Integer,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Integer] = answer(java.lang.Integer.valueOf(1))

    override def getDoubleEvaluation(
      key: String,
      defaultValue: java.lang.Double,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Double] = answer(java.lang.Double.valueOf(1.0))

    override def getObjectEvaluation(
      key: String,
      defaultValue: Value,
      ctx: EvaluationContext
    ): ProviderEvaluation[Value] =
      answer(new Value("on"))
  }

  /** One failure opens the circuit; one successful probe closes it; no polling of x's state after the first. */
  private val breakerConfig =
    CircuitBreakerProviderConfig.default
      .withFailureThreshold(1)
      .withResetTimeout(1.minute)
      .withHalfOpenMaxCalls(1)
      .withEvaluationTimeout(Duration.Infinity)
      .withStateCheckInterval(1.day)

  private def evaluate(breaker: CircuitBreakerProvider): Task[Boolean] =
    ZIO.attemptBlocking(breaker.getBooleanEvaluation("flag", false, new ImmutableContext()).getValue.booleanValue)

  def spec = suite("LaneExtrasTraceSpec")(
    test("S3 / D-1: x behind a CachingProvider; swapped off to y and back, then x reports ERROR") {
      for {
        x     <- TestFeatureProvider.makeNamed("x", Map("flag" -> true))
        y     <- TestFeatureProvider.makeNamed("y", Map("flag" -> false))
        cache <- CachingProvider.make(x)
        out   <- scenario("s3-cache-swap-back") { (trace, probe) =>
          for {
            inst <- build(cache, trace, probe)
            p0 = probe.mark
            swapped <- inst.ff.setProvider(y).either
            xDown   <- probe.shutdownReturned(p0, cache)
            p1 = probe.mark
            back  <- inst.ff.setProvider(cache).either
            yDown <- probe.shutdownReturned(p1, y)
            s0 = inst.slots.mark
            // Awaited: the cache's callback has run its enqueue by the time this returns. An enqueue on a lane that is
            // not closed starts it, so a lane that is not running afterwards took the event as a closed lane: dropped.
            _ <- emit(trace, x, OFProviderEvent.PROVIDER_ERROR)
            running = cache.laneRunning
            // A label after the emission (the slot read here), so a behaviour can place the cache's callback before it.
            slot   <- inst.slots.recordCurrent
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[S3] swapped ${swapped.isRight}, cache shut down $xDown, installed again ${back.isRight}, y shut " +
                s"down $yDown; after x's ERROR: cache lane running $running, slot $slot, handlers saw " +
                s"${inst.slots.log.since(s0)}, status $status"
            )
          } yield (swapped.isRight, xDown, back.isRight, yDown)
        }
        (swapped, xDown, back, yDown) = out
      } yield assertTrue(swapped, xDown, back, yDown)
    },
    test("S4 / D-4: x behind a CircuitBreakerProvider reports READY while a failing evaluation opens the circuit") {
      ZIO
        .foreach((1 to Repeats).toList)(k => breakerRun(k))
        .map(runs => assertTrue(runs.forall(identity)))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(10.minutes)

  /** S4: x's READY and a failing evaluation race (the breaker decides READY's forwarding before its enqueue, with no
    * lock between, D-4); then the reset timeout passes and a probe closes the circuit, which emits READY.
    */
  private def breakerRun(k: Int): ZIO[Any, Any, Boolean] =
    scenario(s"s4-breaker-$k") { (trace, probe) =>
      val flags  = new RecordingFlags(trace)
      val ticker = new ManualTicker
      for {
        x       <- FaultyProvider.wrap(flags, name = "x")
        breaker <- CircuitBreakerProvider.make(x, breakerConfig, ticker)
        inst    <- build(breaker, trace, probe)
        p0 = probe.mark
        ready  <- emit(trace, x, OFProviderEvent.PROVIDER_READY).fork
        _      <- ZIO.succeed(flags.arm(ok = false))
        failed <- evaluate(breaker).either
        _      <- ready.join
        stale  <- probe.statusWritten(p0, ProviderStatus.Stale)
        _      <- ZIO.succeed(ticker.advance(2.minutes)) *> record(trace, "ClockAdvance")
        p1 = probe.mark
        _      <- ZIO.succeed(flags.arm(ok = true))
        probed <- evaluate(breaker).either
        closed <- probe.statusWritten(p1, ProviderStatus.Ready)
        status <- inst.ff.providerStatus
        _      <- ZIO.debug(
          s"[S4 #$k] evaluation failed ${failed.isLeft}, Stale written $stale; probe answered ${probed.isRight}, " +
            s"Ready written $closed; circuit ${breaker.breaker.currentState}, status $status, slot " +
            s"${inst.slots.current}"
        )
      } yield failed.isLeft && probed.isRight
    }
}
