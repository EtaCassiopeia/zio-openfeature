package zio.openfeature.extras

import dev.openfeature.sdk.{ErrorCode, EvaluationContext, OpenFeatureAPI, ProviderState}
import java.util.concurrent.atomic.AtomicLong
import zio._
import zio.openfeature.{FeatureFlags, FeatureFlagsConfig, ProviderStatus}
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

/** The status follows the circuit when a poll of the provider's state opens or closes it, and not only when failures, a
  * probe or an event do.
  */
object CircuitBreakerPolledStatusSpec extends ZIOSpecDefault {

  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    @volatile var state: ProviderState = ProviderState.READY
    @volatile var code: ErrorCode      = null

    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState = state

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: EvaluationContext) =
      if (code == null) ProviderEvaluations.of[java.lang.Boolean](default, "STATIC")
      else ProviderEvaluations.error[java.lang.Boolean](default, code, "scripted")
  }

  final private class ManualTicker extends Ticker {
    private val now       = new AtomicLong(0L)
    def nanos(): Long     = now.get()
    def pass(d: Duration) = now.addAndGet(d.toNanos)
  }

  private val config =
    CircuitBreakerProviderConfig.default
      .withFailureThreshold(1)
      .withStateCheckInterval(Duration.Zero)
      .withEvaluationTimeout(Duration.Infinity)

  private def reaches(flags: FeatureFlags, status: ProviderStatus): UIO[Boolean] =
    flags.providerStatus.repeatUntil(_ == status).timeout(3.seconds).map(_.isDefined)

  private def served(delegate: Delegate, ticker: Ticker) =
    FeatureFlags
      .fromProvider(
        CircuitBreakerProvider(delegate, config, ticker),
        FeatureFlagsConfig.default,
        statusRef = None,
        apiOverride = Some(OpenFeatureAPI.createIsolated())
      )
      .build
      .map(_.get[FeatureFlags])

  def spec = suite("CircuitBreakerPolledStatusSpec")(
    test("a circuit that a poll opens is not reported as Ready") {
      val delegate = new Delegate
      ZIO.scoped {
        for {
          flags   <- served(delegate, new ManualTicker)
          _       <- ZIO.succeed(delegate.state = ProviderState.ERROR)
          read    <- flags.boolean("flag", false).either
          noticed <- reaches(flags, ProviderStatus.Stale)
        } yield assertTrue(read.isLeft, noticed)
      }
    },
    test("a circuit that a poll closes is reported as Ready again") {
      val delegate = new Delegate
      val ticker   = new ManualTicker
      ZIO.scoped {
        for {
          flags <- served(delegate, ticker)
          // A failure opens the circuit, which is announced.
          _     <- ZIO.succeed(delegate.code = ErrorCode.GENERAL)
          _     <- flags.boolean("flag", false).either
          stale <- reaches(flags, ProviderStatus.Stale)
          // The probe reaches the provider but does not close the circuit.
          _ <- ZIO.succeed { ticker.pass(config.resetTimeout); delegate.code = ErrorCode.FLAG_NOT_FOUND }
          _ <- flags.boolean("flag", false).either
          // One poll opens it again, and the next one closes it.
          _     <- ZIO.succeed { delegate.code = null; delegate.state = ProviderState.ERROR }
          down  <- flags.boolean("flag", false).either
          _     <- ZIO.succeed(delegate.state = ProviderState.READY)
          up    <- flags.boolean("flag", false).either
          ready <- reaches(flags, ProviderStatus.Ready)
        } yield assertTrue(stale, down.isLeft, up.isRight, ready)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
