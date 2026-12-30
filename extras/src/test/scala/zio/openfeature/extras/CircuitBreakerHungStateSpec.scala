package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext, ImmutableContext, ProviderState}
import java.util.concurrent.CountDownLatch
import zio._
import zio.test._

/** A provider whose `getState()` hangs does not hold up a read: not in an open circuit, which rejects at once, and not
  * for longer than `evaluationTimeout` in a closed one.
  */
object CircuitBreakerHungStateSpec extends ZIOSpecDefault {

  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    val release                          = new CountDownLatch(1)
    @volatile var hangs                  = false
    @volatile var fails                  = false
    override def getState: ProviderState = {
      if (hangs) release.await()
      ProviderState.READY
    }
    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: EvaluationContext) =
      if (fails) throw new RuntimeException("down") else super.getBooleanEvaluation(key, default, ctx)
  }

  private val ctx = new ImmutableContext("user-1")

  // Whether a read has ended, either way, within 3 s while the state hangs.
  private def readEnds(open: Boolean) = ZIO.attemptBlocking {
    val delegate = new Delegate
    val breaker  = CircuitBreakerProvider(
      delegate,
      CircuitBreakerProviderConfig.default
        .withFailureThreshold(1)
        .withStateCheckInterval(Duration.Zero)
        .withEvaluationTimeout(200.millis)
    )
    if (open) {
      delegate.fails = true
      val _ = scala.util.Try(breaker.getBooleanEvaluation("flag", false, ctx))
    }
    delegate.hangs = true
    val reader = new Thread(() => { val _ = scala.util.Try(breaker.getBooleanEvaluation("flag", false, ctx)) })
    reader.setDaemon(true)
    reader.start()
    reader.join(3000)
    val ended = !reader.isAlive
    delegate.release.countDown()
    ended
  }

  def spec = suite("CircuitBreakerHungStateSpec")(
    test("an open circuit rejects at once")(readEnds(open = true).map(ended => assertTrue(ended))),
    test("a closed circuit waits no longer than the timeout")(readEnds(open = false).map(ended => assertTrue(ended)))
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
