package zio.openfeature.extras

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

/** A duration longer than `Duration.Infinity` means the same as `Duration.Infinity`. */
object LongDurationSpec extends ZIOSpecDefault {

  private val durations: List[Duration] =
    List(Duration.Infinity, Duration.Infinity.plusNanos(1), Long.MaxValue.millis, Long.MaxValue.seconds)

  private val ctx = new ImmutableContext("user-1")

  /** `fail` throws; any other key answers `true`. Records the thread of the last answered call. */
  final private class Delegate extends FeatureProvider {
    @volatile var servedOn: Thread = null

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "delegate" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      if (k == "fail") throw new RuntimeException("boom")
      servedOn = Thread.currentThread()
      ProviderEvaluations.of(java.lang.Boolean.TRUE, "STATIC")
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
  }

  final private class ManualTicker extends Ticker {
    @volatile var now: Long    = 0L
    override def nanos(): Long = now
  }

  private def built(config: CircuitBreakerProviderConfig, delegate: Delegate = new Delegate) =
    ZIO.acquireRelease(CircuitBreakerProvider.make(delegate, config))(b => ZIO.succeed(b.shutdown()))

  // What `check` gives for each of the durations, as exits, so that one failure does not hide the others.
  private def forEach[R, E, A](check: Duration => ZIO[R, E, A]): URIO[R, List[Exit[E, A]]] =
    ZIO.foreach(durations)(d => check(d).exit)

  private def all[A](value: A): List[Exit[Nothing, A]] = List.fill(4)(Exit.succeed(value))

  def spec = suite("LongDurationSpec")(
    test("resetTimeout: an open circuit rejects") {
      forEach { d =>
        ZIO.attempt {
          val breaker =
            CircuitBreaker(CircuitBreakerConfig.default.withFailureThreshold(1).withResetTimeout(d), Ticker.system)
          breaker.recordFailure()
          breaker.tryAcquire
        }
      }.map(r => assertTrue(r == all[GateResult](GateResult.Rejected)))
    },
    test("resetTimeout: the provider rejects with its message") {
      forEach { d =>
        ZIO.scoped {
          built(CircuitBreakerProviderConfig.default.withFailureThreshold(1).withResetTimeout(d)).flatMap { b =>
            ZIO.attemptBlocking(b.getBooleanEvaluation("fail", false, ctx)).either *>
              ZIO.attemptBlocking(b.getBooleanEvaluation("flag", false, ctx)).either.map {
                case Left(e: GeneralError) =>
                  val message = e.getMessage
                  message.startsWith("Circuit breaker rejected: open for ") &&
                  message.endsWith("ms due to consecutive failures, resets after 9223372036854ms")
                case _ => false
              }
          }
        }
      }.map(r => assertTrue(r == all(true)))
    },
    test("probeTimeout: a second caller is rejected during a probe") {
      // The last one is just below the limit.
      ZIO
        .foreach(durations :+ Duration.Infinity.minusNanos(1)) { d =>
          ZIO.attempt {
            val ticker = new ManualTicker
            val config = CircuitBreakerConfig.default
              .withFailureThreshold(1)
              .withResetTimeout(1.second)
              .withProbeTimeout(d)
            val breaker = CircuitBreaker(config, ticker)
            breaker.recordFailure()
            ticker.now = 2000000000L
            val probe = breaker.tryAcquire
            ticker.now = 3600000000000L
            (probe, breaker.tryAcquire)
          }.exit
        }
        .map { r =>
          val expected: (GateResult, GateResult) = (GateResult.Allowed, GateResult.Rejected)
          assertTrue(r == List.fill(5)(Exit.succeed(expected)))
        }
    },
    test("evaluationTimeout: the wrapper evaluates on the caller's thread and has an infinite probeTimeout") {
      forEach { d =>
        ZIO.scoped {
          val delegate = new Delegate
          built(CircuitBreakerProviderConfig.default.withEvaluationTimeout(d), delegate).flatMap { b =>
            ZIO.attemptBlocking {
              val value = b.getBooleanEvaluation("flag", false, ctx).getValue.booleanValue()
              (value, delegate.servedOn eq Thread.currentThread(), b.config.toCircuitBreakerConfig.probeTimeout)
            }
          }
        }
      }.map(r => assertTrue(r == all((true, true, Duration.Infinity))))
    },
    test("evaluationTimeout just below the limit: the probeTimeout is one second longer, up to the limit") {
      val below = CircuitBreakerProviderConfig.default
        .withEvaluationTimeout(Duration.Infinity.minusSeconds(2))
        .toCircuitBreakerConfig
        .probeTimeout
      val atLimit = CircuitBreakerProviderConfig.default
        .withEvaluationTimeout(Duration.Infinity.minusNanos(1))
        .toCircuitBreakerConfig
        .probeTimeout
      assertTrue(below == Duration.Infinity.minusSeconds(1), atLimit == Duration.Infinity)
    },
    test("stateCheckInterval: evaluations succeed") {
      forEach { d =>
        ZIO.scoped {
          built(CircuitBreakerProviderConfig.default.withStateCheckInterval(d)).flatMap { b =>
            ZIO.attemptBlocking(
              List.fill(2)(b.getBooleanEvaluation("flag", false, ctx).getValue.booleanValue())
            )
          }
        }
      }.map(r => assertTrue(r == all(List(true, true))))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(1.minute)
}
