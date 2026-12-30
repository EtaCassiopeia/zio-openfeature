package zio.openfeature.extras

import dev.openfeature.sdk.ImmutableContext
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import zio._
import zio.test._

/** Any positive `ttl` the config accepts works, including one too long to add to the current instant: it behaves as
  * `Duration.Infinity`.
  */
object CachingUnboundedTtlSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  private def answeredThenCached(ttl: Duration) = {
    val config = CachingConfig.default.withTtl(ttl)
    val cache  = CachingProvider(new CachingInvalidationRaceSpec.GatedProvider, config)
    ZIO.attemptBlocking {
      val first  = cache.getBooleanEvaluation("flag", false, ctx).getReason
      val second = cache.getBooleanEvaluation("flag", false, ctx).getReason
      assertTrue(first == "STATIC", second == "CACHED", cache.config.ttl == ttl)
    }
  }

  def spec = suite("CachingUnboundedTtlSpec")(
    test("ChronoUnit.FOREVER") {
      answeredThenCached(ChronoUnit.FOREVER.getDuration)
    },
    test("Long.MaxValue seconds") {
      answeredThenCached(Long.MaxValue.seconds)
    },
    test("as many seconds as the last Instant") {
      answeredThenCached(Instant.MAX.getEpochSecond.seconds)
    },
    test("a ttl that fits an Instant only when the wrapper is built") {
      val ttl = java.time.Duration.between(Instant.EPOCH, Instant.MAX)
      for {
        cache <- CachingProvider.make(
          new CachingInvalidationRaceSpec.GatedProvider,
          CachingConfig.default.withTtl(ttl)
        )
        _       <- TestClock.adjust(1.day)
        reasons <- ZIO.attemptBlocking(
          (
            cache.getBooleanEvaluation("flag", false, ctx).getReason,
            cache.getBooleanEvaluation("flag", false, ctx).getReason
          )
        )
      } yield assertTrue(reasons == (("STATIC", "CACHED")))
    },
    test("a caller that shares another caller's call is answered") {
      val delegate = new CachingInvalidationRaceSpec.GatedProvider
      val cache    = CachingProvider(delegate, CachingConfig.default.withTtl(ChronoUnit.FOREVER.getDuration))
      ZIO
        .attemptBlocking {
          delegate.arm()
          val a       = call(cache.getBooleanEvaluation("flag", false, ctx))
          val aCalled = delegate.entered.await(5, TimeUnit.SECONDS)
          val b       = call(cache.getBooleanEvaluation("flag", false, ctx))
          val bJoined = await(cache.probe("flag", "boolean", ctx).hits >= 1 && b.parked)
          delegate.gate.countDown()
          assertTrue(aCalled, bJoined, a.value.isDefined, b.value.isDefined)
        }
        .ensuring(ZIO.succeed(delegate.gate.countDown()))
    }
  ) @@ TestAspect.timeout(30.seconds)
}
