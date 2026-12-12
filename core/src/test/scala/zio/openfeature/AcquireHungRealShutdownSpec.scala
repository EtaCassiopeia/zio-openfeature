package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}

import scala.jdk.CollectionConverters._

// The default compose's stack holds the real provider and the fresh fallback. A real provider whose `shutdown()` never
// returns must not keep the fresh fallback, which the library owns, from being shut down.
object AcquireHungRealShutdownSpec extends ZIOSpecDefault {

  /** Records `initialize()` and `shutdown()` calls on latches. With `backend`, `shutdown()` waits for it, ignoring
    * interrupts, as a provider waiting on a backend that never acknowledges the close does.
    */
  final private class TestProvider(name: String, backend: Option[CountDownLatch] = None) extends EventProvider {
    val initialized     = new CountDownLatch(1)
    val shutdownEntered = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = initialized.countDown()
    override def shutdown(): Unit                           = {
      shutdownEntered.countDown()
      backend.foreach(awaitIgnoringInterrupts)
      super.shutdown()
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(name, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  private def awaitIgnoringInterrupts(latch: CountDownLatch): Unit = {
    var done = false
    while (!done)
      try {
        latch.await()
        done = true
      } catch { case _: InterruptedException => () }
  }

  /** A fresh fallback per run: the first is the first fallback, the second the fresh one the composed stack holds. */
  final private class Fallbacks {
    private val created                      = new java.util.concurrent.ConcurrentLinkedQueue[TestProvider]()
    val effect: URIO[Scope, FeatureProvider] = ZIO.succeed {
      val fb = new TestProvider(s"fb${created.size}")
      created.add(fb)
      fb
    }
    def fresh: Option[TestProvider] = created.asScala.drop(1).headOption
  }

  private val bound = 10.seconds

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  private val noRetry = AcquireConfig.default.withConstructionRetry(Schedule.stop)

  /** Whether `latch` opens within the bound. */
  private def opens(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(bound.toMillis, TimeUnit.MILLISECONDS)).orDie

  def spec = suite("AcquireHungRealShutdownSpec")(
    test("a layer release shuts the fresh fallback down though the real provider's shutdown never returns") {
      val backend   = new CountDownLatch(1)
      val real      = new TestProvider("real", Some(backend))
      val fallbacks = new Fallbacks
      val layer     = FeatureFlags.fromAcquireAsync(ZIO.succeed(real), fallbacks.effect, isolated, noRetry)
      (for {
        served <- ZIO.scoped(layer.build.flatMap { env =>
          env
            .get[AcquireStatus]
            .changes
            .filter(_ == AcquireState.Live)
            .runHead
            .timeoutFail(new RuntimeException("not Live"))(bound) *>
            env.get[FeatureFlags].string("any", "default")
        })
        realShutdown  <- opens(real.shutdownEntered)
        freshInit     <- ZIO.succeed(fallbacks.fresh.exists(_.initialized.getCount == 0))
        freshShutdown <- ZIO.foreach(fallbacks.fresh)(fb => opens(fb.shutdownEntered))
      } yield assertTrue(
        served == "real",
        realShutdown,
        freshInit,
        freshShutdown.contains(true)
      )).ensuring(ZIO.succeed(backend.countDown()))
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
