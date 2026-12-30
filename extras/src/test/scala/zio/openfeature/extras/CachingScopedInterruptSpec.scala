package zio.openfeature.extras

import dev.openfeature.sdk.ImmutableContext
import java.util.concurrent.TimeUnit
import zio._
import zio.test._

/** One interrupt releases a thread that waits for another caller's call, for a `scoped` wrapper as for the others. */
object CachingScopedInterruptSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  def spec = suite("CachingScopedInterruptSpec")(
    test("an interrupted waiter returns while the call it joined is still running") {
      val delegate = new CachingInvalidationRaceSpec.GatedProvider
      ZIO.scoped {
        CachingProvider.scoped(delegate).flatMap { cache =>
          ZIO
            .attemptBlocking {
              delegate.arm()
              val a       = call(cache.getBooleanEvaluation("flag", false, ctx))
              val aCalled = delegate.entered.await(5, TimeUnit.SECONDS)
              val b       = call(cache.getBooleanEvaluation("flag", false, ctx))
              val bJoined = await(cache.probe("flag", "boolean", ctx).hits >= 1 && b.parked)
              b.thread.interrupt()
              b.thread.join(3000)
              val released = !b.thread.isAlive
              delegate.gate.countDown()
              assertTrue(aCalled, bJoined, released, a.result.isDefined)
            }
            .ensuring(ZIO.succeed(delegate.gate.countDown()))
        }
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
