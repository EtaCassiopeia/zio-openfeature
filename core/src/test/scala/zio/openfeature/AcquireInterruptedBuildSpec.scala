package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, Value}

// The library owns the first fallback from the moment `fallback` returns it: an interrupt of the layer's build before
// the switch is bound still shuts it down, once.
object AcquireInterruptedBuildSpec extends ZIOSpecDefault {

  /** Counts `shutdown()`. The first `getMetadata` read, the build's read of the switch's name before it binds the
    * switch, signals `nameRead` and waits for `nameGate`.
    */
  private class Fallback(name: String) extends FeatureProvider {
    val shutdowns   = new AtomicInteger(0)
    val nameRead    = new CountDownLatch(1)
    val nameGate    = new CountDownLatch(1)
    val initEntered = new CountDownLatch(1)
    val initGate    = new CountDownLatch(0)

    override def initialize(ctx: OFEvaluationContext): Unit = {
      initEntered.countDown()
      val _ = initGate.await(bound.toMillis, TimeUnit.MILLISECONDS)
    }

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = {
      nameRead.countDown()
      val _ = nameGate.await(bound.toMillis, TimeUnit.MILLISECONDS)
      new Metadata { def getName: String = name }
    }
    override def shutdown(): Unit = { val _ = shutdowns.incrementAndGet() }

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

  private val bound = 10.seconds

  private val unavailable: RIO[Scope, FeatureProvider] = ZIO.fail(new RuntimeException("real provider unavailable"))

  private val noRetry = AcquireConfig.default.withConstructionRetry(Schedule.stop)

  private def awaitLatch(latch: CountDownLatch, what: String): Task[Unit] =
    ZIO.attemptBlocking(latch.await(bound.toMillis, TimeUnit.MILLISECONDS)).flatMap { ok =>
      ZIO.unless(ok)(ZIO.fail(new RuntimeException(s"timed out waiting for $what"))).unit
    }

  /** `read`, once it reads `expected` or the bound passes, then a short settle so a second call is seen too. */
  private def settled(read: => Int, expected: Int): UIO[Int] =
    ZIO.succeed(read).repeatUntil(_ == expected).timeout(bound) *> ZIO.sleep(200.millis) *> ZIO.succeed(read)

  /** Builds the layer on its own fiber and interrupts the build while it reads the first fallback's name. */
  private def interruptBeforeBind(fb: Fallback, config: FeatureFlagsConfig): Task[(Boolean, Int)] =
    for {
      fiber <- ZIO
        .scoped(FeatureFlags.fromAcquireAsync(unavailable, ZIO.succeed(fb), config, noRetry).build.unit)
        .fork
      _         <- awaitLatch(fb.nameRead, "the build to read the switch's name")
      _         <- fiber.interruptFork
      _         <- ZIO.succeed(fb.nameGate.countDown())
      exit      <- fiber.await
      shutdowns <- settled(fb.shutdowns.get(), 1)
    } yield (exit.isInterrupted, shutdowns)

  // Its name is read at once; initialize() waits for `initGate`.
  private class BlockingInit(name: String) extends Fallback(name) {
    nameGate.countDown()
    override val initGate = new CountDownLatch(1)
  }

  /** Builds the layer on its own fiber and interrupts the build once the switch, bound, is in `initialize()`. */
  private def interruptAfterBind(fb: BlockingInit, config: FeatureFlagsConfig): Task[Boolean] =
    for {
      fiber <- ZIO
        .scoped(FeatureFlags.fromAcquireAsync(unavailable, ZIO.succeed(fb), config, noRetry).build.unit)
        .fork
      _    <- awaitLatch(fb.initEntered, "the switch's initialize()")
      _    <- fiber.interruptFork
      _    <- ZIO.succeed(fb.initGate.countDown())
      exit <- fiber.await
    } yield exit.isInterrupted

  def spec = suite("AcquireInterruptedBuildSpec")(
    test("an interrupt before the switch is bound shuts the first fallback down, on an instance owning its API") {
      val fb = new Fallback("fb-owning")
      interruptBeforeBind(fb, FeatureFlagsConfig.default.withIsolatedApi).map { case (interrupted, shutdowns) =>
        assertTrue(interrupted, shutdowns == 1)
      }
    },
    test("an interrupt before the switch is bound shuts the first fallback down, on an instance sharing its API") {
      val fb = new Fallback("fb-sharing")
      interruptBeforeBind(fb, FeatureFlagsConfig.default.withDomain("interrupted-build-before-bind")).map {
        case (interrupted, shutdowns) => assertTrue(interrupted, shutdowns == 1)
      }
    },
    test("an interrupt while an uninterruptible fallback runs shuts that fallback down once it returns") {
      val fb      = new Fallback("fb-uninterruptible")
      val running = new CountDownLatch(1)
      val gate    = new CountDownLatch(1)
      fb.nameGate.countDown()
      val made = ZIO.uninterruptible(
        ZIO.attemptBlocking { running.countDown(); gate.await(bound.toMillis, TimeUnit.MILLISECONDS) }.orDie.as(fb)
      )
      for {
        fiber <- ZIO
          .scoped(
            FeatureFlags
              .fromAcquireAsync(unavailable, made, FeatureFlagsConfig.default.withIsolatedApi, noRetry)
              .build
              .unit
          )
          .fork
        _         <- awaitLatch(running, "the fallback to start")
        _         <- fiber.interruptFork
        _         <- ZIO.succeed(gate.countDown())
        exit      <- fiber.await
        shutdowns <- settled(fb.shutdowns.get(), 1)
      } yield assertTrue(exit.isInterrupted, shutdowns == 1)
    },
    test("an interrupt after the switch is bound, on an instance owning its API, shuts the fallback down once") {
      val fb = new BlockingInit("fb-bound-owning")
      for {
        interrupted <- interruptAfterBind(fb, FeatureFlagsConfig.default.withIsolatedApi)
        shutdowns   <- settled(fb.shutdowns.get(), 1)
      } yield assertTrue(interrupted, shutdowns == 1)
    },
    test("an interrupt after the switch is bound, on an instance sharing its API, leaves the fallback to that API") {
      val fb     = new BlockingInit("fb-bound-sharing")
      val domain = s"interrupted-build-after-bind-${java.util.UUID.randomUUID()}"
      for {
        interrupted <- interruptAfterBind(fb, FeatureFlagsConfig.default.withDomain(domain))
        left        <- ZIO.sleep(200.millis) *> ZIO.succeed(fb.shutdowns.get())
        api  = dev.openfeature.sdk.OpenFeatureAPI.getInstance()
        held = api.getProvider(domain) ne null
        _     <- ZIO.attemptBlocking(api.setProviderAndWait(domain, new dev.openfeature.sdk.NoOpProvider()))
        after <- settled(fb.shutdowns.get(), 1)
      } yield assertTrue(interrupted, left == 0, held, after == 1)
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
}
