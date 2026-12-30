package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext, OpenFeatureAPI, ProviderEventDetails, ProviderState}
import java.util.concurrent.atomic.AtomicInteger
import zio._
import zio.openfeature.{FeatureFlags, FeatureFlagsAdmin, FeatureFlagsConfig, ProviderStatus}
import zio.test._

/** A breaker whose provider initializes without throwing but reports an error has an open circuit from the start, and
  * is not reported as Ready.
  */
object CircuitBreakerUnhealthyStartSpec extends ZIOSpecDefault {

  final private class Unhealthy extends CachingInvalidationRaceSpec.GatedProvider {
    override def getState: ProviderState = ProviderState.ERROR
  }

  // Sends its ERROR while it still has some starting to do.
  final private class ReportsWhileStarting extends CachingInvalidationRaceSpec.GatedProvider {
    override def initialize(ctx: EvaluationContext): Unit = {
      emitProviderError(ProviderEventDetails.builder().message("down").build()).await()
      Thread.sleep(100)
    }
  }

  final private class Healthy extends CachingInvalidationRaceSpec.GatedProvider {
    val shutdowns                 = new AtomicInteger(0)
    override def shutdown(): Unit = { val _ = shutdowns.incrementAndGet() }
  }

  private def served(provider: CachingInvalidationRaceSpec.GatedProvider) =
    FeatureFlags.fromProvider(
      provider,
      FeatureFlagsConfig.default,
      statusRef = None,
      apiOverride = Some(OpenFeatureAPI.createIsolated())
    )

  private def asynchronousBuild(name: String)(unhealthy: => CachingInvalidationRaceSpec.GatedProvider) =
    test(s"an asynchronous build: $name") {
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromProvider(
              CircuitBreakerProvider(unhealthy),
              FeatureFlagsConfig.default.withAsyncInit,
              statusRef = None,
              apiOverride = Some(OpenFeatureAPI.createIsolated())
            )
            .build
          flags = env.get[FeatureFlags]
          _      <- flags.providerStatus.repeatUntil(_ != ProviderStatus.NotReady).timeout(5.seconds)
          _      <- ZIO.sleep(300.millis)
          status <- flags.providerStatus
          read   <- flags.boolean("flag", false).either
        } yield assertTrue(read.isLeft, status != ProviderStatus.Ready)
      }
    }

  def spec = suite("CircuitBreakerUnhealthyStartSpec")(
    asynchronousBuild("the provider's getState is ERROR")(new Unhealthy),
    asynchronousBuild("the provider sends an ERROR while it starts")(new ReportsWhileStarting),
    test("a swap: either it fails and the previous provider keeps serving, or the status shows the problem") {
      val previous = new Healthy
      ZIO.scoped {
        for {
          env <- served(previous).build
          flags = env.get[FeatureFlags]
          swap <- env.get[FeatureFlagsAdmin].setProvider(CircuitBreakerProvider(new Unhealthy)).either
          _    <- ZIO.sleep(300.millis)
          kept = previous.shutdowns.get() == 0
          status <- flags.providerStatus
          read   <- flags.boolean("flag", false).either
        } yield assertTrue((swap.isLeft && kept && read.isRight) || status != ProviderStatus.Ready)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
