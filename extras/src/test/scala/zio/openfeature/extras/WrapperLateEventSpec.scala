package zio.openfeature.extras

import dev.openfeature.sdk.{
  EmitterThread,
  EvaluationContext,
  FeatureProvider,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails
}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import zio._
import zio.openfeature.{FeatureFlags, FeatureFlagsAdmin, FeatureFlagsConfig, ProviderStatus}
import zio.test._

/** A status the wrapped provider reported before a failed swap does not count once the rollback has initialized the
  * wrapper again, however late it is delivered.
  */
object WrapperLateEventSpec extends ZIOSpecDefault {

  final private class Broken extends CachingInvalidationRaceSpec.GatedProvider {
    override def initialize(ctx: EvaluationContext): Unit = throw new RuntimeException("cannot start")
  }

  private def lateError(name: String)(wrap: FeatureProvider => FeatureProvider) =
    test(s"an ERROR from before the swap is dropped: $name") {
      val delegate = new CachingInvalidationRaceSpec.GatedProvider
      val reached  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val first    = new AtomicBoolean(true)
      EmitterThread.beforeEachEvent(delegate) {
        if (first.getAndSet(false)) {
          reached.countDown()
          val _ = release.await(10, TimeUnit.SECONDS)
        }
      }
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromProvider(
              wrap(delegate),
              FeatureFlagsConfig.default,
              statusRef = None,
              apiOverride = Some(OpenFeatureAPI.createIsolated())
            )
            .build
          flags = env.get[FeatureFlags]
          sent <- ZIO
            .attemptBlocking(
              delegate.emit(ProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build()).await()
            )
            .fork
          held   <- ZIO.attemptBlocking(reached.await(5, TimeUnit.SECONDS))
          swap   <- env.get[FeatureFlagsAdmin].setProvider(new Broken).either
          before <- flags.providerStatus
          _      <- ZIO.succeed(release.countDown())
          _      <- sent.join
          after  <- flags.providerStatus.repeatUntil(_ != ProviderStatus.Ready).timeout(1.second)
        } yield assertTrue(held, swap.isLeft, before == ProviderStatus.Ready, after.isEmpty)
      }
    }

  def spec = suite("WrapperLateEventSpec")(
    lateError("CachingProvider")(CachingProvider(_)),
    lateError("CircuitBreakerProvider")(CircuitBreakerProvider(_))
  ) @@ TestAspect.withLiveClock
}
