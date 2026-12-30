package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext, ImmutableContext, OpenFeatureAPI, ProviderEventDetails}
import zio._
import zio.openfeature.{FeatureFlagRegistry, FeatureFlags, FeatureFlagsAdmin, FeatureFlagsConfig, ProviderStatus}
import zio.test._

/** A successful `initialize()` closes a circuit that an earlier `ERROR` or a failed `initialize()` opened: the client
  * then reports `Ready`, so its reads have to reach the provider.
  */
object CircuitBreakerReinitializeSpec extends ZIOSpecDefault {

  // Its first `failures` calls of `initialize()` throw.
  private class Delegate(failures: Int) extends CachingInvalidationRaceSpec.GatedProvider {
    private var left = failures

    override def initialize(ctx: EvaluationContext): Unit =
      if (left > 0) {
        left -= 1
        throw new RuntimeException("cannot start yet")
      }

    def reportError(): Unit = emitProviderError(ProviderEventDetails.builder().message("down").build()).await()
  }

  def spec = suite("CircuitBreakerReinitializeSpec")(
    test("after a failed initialize()") {
      ZIO
        .attemptBlocking {
          val breaker = CircuitBreakerProvider(new Delegate(failures = 1))
          val first   = scala.util.Try(breaker.initialize(new ImmutableContext()))
          breaker.initialize(new ImmutableContext())
          (first.isFailure, breaker.getBooleanEvaluation("flag", false, new ImmutableContext()).getReason)
        }
        .map { case (failed, reason) => assertTrue(failed, reason == "STATIC") }
    },
    test("a registry's retry of a client") {
      ZIO.scoped {
        for {
          env <- FeatureFlagRegistry
            .fromProvider(CircuitBreakerProvider(new Delegate(failures = 1)))
            .build
          registry = env.get[FeatureFlagRegistry]
          first  <- registry.getClient("orders").either
          client <- registry.getClient("orders")
          status <- client.providerStatus
          read   <- client.boolean("flag", false).either
        } yield assertTrue(first.isLeft, status == ProviderStatus.Ready, read.isRight)
      }
    },
    test("a rollback after a failed swap") {
      val delegate = new Delegate(failures = 0)
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromProvider(
              CircuitBreakerProvider(delegate),
              FeatureFlagsConfig.default,
              statusRef = None,
              apiOverride = Some(OpenFeatureAPI.createIsolated())
            )
            .build
          flags = env.get[FeatureFlags]
          _      <- ZIO.attemptBlocking(delegate.reportError())
          before <- flags.providerStatus.repeatUntil(_ == ProviderStatus.Error)
          swap   <- env.get[FeatureFlagsAdmin].setProvider(new Delegate(failures = 1)).either
          after  <- flags.providerStatus
          read   <- flags.boolean("flag", false).either
        } yield assertTrue(before == ProviderStatus.Error, swap.isLeft, after == ProviderStatus.Ready, read.isRight)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
