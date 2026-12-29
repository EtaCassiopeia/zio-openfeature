package zio.openfeature

import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.test._
import dev.openfeature.sdk.{FeatureProvider, SdkPackageChild}
import dev.openfeature.sdk.exceptions.FatalError

object ChainFatalInitSpec extends ZIOSpecDefault {

  private def initsAfterThreeGets(wrap: FeatureProvider => FeatureProvider): UIO[(Int, List[String])] = {
    val inits  = new AtomicInteger(0)
    val member = new SdkPackageChild(
      "member",
      onInitialize = () => { inits.incrementAndGet(); throw new FatalError("bad credentials") }
    )
    ZIO.scoped {
      for {
        registry <- FeatureFlagRegistry.fromProvider(wrap(member)).build.map(_.get[FeatureFlagRegistry]).orDie
        outcomes <- ZIO.foreach(List(1, 2, 3))(_ => registry.getClient("d").either)
      } yield (inits.get(), outcomes.map(_.toString))
    }
  }

  def spec = suite("ChainFatalInitSpec")(
    test("a fatal single provider is initialized once") {
      initsAfterThreeGets(identity).map(r => assertTrue(r._1 == 1))
    },
    test("a chain with a fatal member is initialized once") {
      initsAfterThreeGets(p => FeatureFlags.multiProvider(List(p))).map(r => assertTrue(r._1 == 1))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
