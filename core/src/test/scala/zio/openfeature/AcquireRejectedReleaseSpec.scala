package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}

import scala.jdk.CollectionConverters._

// A candidate `verify` rejects is released before the attempt's outcome leaves it: the next attempt, the terminal
// failure and the layer's release all come after its `shutdown()` and the close of `acquire`'s scope, even when that
// `shutdown()` is slow and a timeout or a release lands while it runs.
object AcquireRejectedReleaseSpec extends ZIOSpecDefault {

  private type Trail = ConcurrentLinkedQueue[String]

  /** A provider whose `shutdown()` takes until `gate` opens, up to `slowShutdown`, and records both ends on `trail`. */
  private class SlowShutdown(name: String, trail: Trail, gate: CountDownLatch) extends EventProvider {
    val shutdownEntered = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = {
      trail.add(s"$name.shutdown.begin")
      shutdownEntered.countDown()
      try gate.await(slowShutdown.toMillis, TimeUnit.MILLISECONDS)
      catch { case _: InterruptedException => Thread.currentThread().interrupt() }
      trail.add(s"$name.shutdown.end")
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

  private val slowShutdown = 3.seconds
  private val bound        = 10.seconds

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  private val fallback: URIO[Scope, FeatureProvider] =
    ZIO.succeed(new SlowShutdown("fb", new Trail, new CountDownLatch(0)))

  private def rejecting(rejected: FeatureProvider): FeatureProvider => Task[Unit] =
    p => ZIO.when(p eq rejected)(ZIO.fail(new RuntimeException("verify rejects p1"))).unit

  /** `provider`, with a resource in `acquire`'s scope that records its close on `trail`. */
  private def withResource(trail: Trail, provider: FeatureProvider): RIO[Scope, FeatureProvider] =
    ZIO.acquireRelease(ZIO.unit)(_ => ZIO.succeed(trail.add("r1.closed"))).as(provider)

  private def awaitLatch(latch: CountDownLatch, what: String): Task[Unit] =
    ZIO.attemptBlocking(latch.await(bound.toMillis, TimeUnit.MILLISECONDS)).flatMap { ok =>
      ZIO.unless(ok)(ZIO.fail(new RuntimeException(s"timed out waiting for $what"))).unit
    }

  private def awaitOutcome(env: ZEnvironment[AcquireStatus]): Task[AcquireState] =
    env
      .get[AcquireStatus]
      .changes
      .filter(_ != AcquireState.Constructing)
      .runHead
      .someOrFail(new RuntimeException("acquire state stream ended"))
      .timeoutFail(new RuntimeException("no acquire outcome"))(bound)

  private val released = List("p1.shutdown.begin", "p1.shutdown.end", "r1.closed")

  def spec = suite("AcquireRejectedReleaseSpec")(
    test("a timeout during a rejected candidate's slow shutdown: the next attempt starts after its release") {
      val trail    = new Trail
      val gate     = new CountDownLatch(1)
      val p1       = new SlowShutdown("p1", trail, gate)
      val p2       = new SlowShutdown("p2", new Trail, new CountDownLatch(0))
      val attempts = new AtomicInteger(0)
      val atRetry  = new AtomicReference[List[String]](Nil)
      val acquire  = ZIO.suspendSucceed {
        if (attempts.incrementAndGet() == 1) withResource(trail, p1)
        else ZIO.succeed { atRetry.set(trail.asScala.toList); gate.countDown(); p2: FeatureProvider }
      }
      val config = AcquireConfig.default
        .withConstructionRetry(Schedule.recurs(1))
        .withConstructionTimeout(500.millis)
        .withVerify(rejecting(p1))
      (for {
        state <- ZIO.scoped(
          FeatureFlags.fromAcquireAsync(acquire, fallback, isolated, config).build.flatMap(awaitOutcome)
        )
      } yield assertTrue(state == AcquireState.Live, atRetry.get() == released)).ensuring(ZIO.succeed(gate.countDown()))
    },
    test(
      "a timeout during a rejected candidate's slow shutdown: onConstructionError gets verify's error after its release"
    ) {
      val trail    = new Trail
      val gate     = new CountDownLatch(1)
      val p1       = new SlowShutdown("p1", trail, gate)
      val reported = new CountDownLatch(1)
      val error    = new AtomicReference[Throwable]()
      val atError  = new AtomicReference[List[String]](Nil)
      val config   = AcquireConfig.default
        .withConstructionRetry(Schedule.stop)
        .withConstructionTimeout(500.millis)
        .withVerify(rejecting(p1))
        .withOnConstructionError { e =>
          ZIO.succeed { error.set(e); atError.set(trail.asScala.toList); gate.countDown(); reported.countDown() }
        }
      (for {
        _ <- ZIO.scoped(
          FeatureFlags
            .fromAcquireAsync(withResource(trail, p1), fallback, isolated, config)
            .build
            .flatMap(_ => awaitLatch(reported, "onConstructionError"))
        )
        message      = Option(error.get()).map(_.getMessage)
        trailAtError = atError.get()
      } yield assertTrue(message.contains("verify rejects p1"), trailAtError == released))
        .ensuring(ZIO.succeed(gate.countDown()))
    },
    test("a layer release during a rejected candidate's slow shutdown returns after its release") {
      val trail  = new Trail
      val gate   = new CountDownLatch(1)
      val p1     = new SlowShutdown("p1", trail, gate)
      val config = AcquireConfig.default
        .withConstructionRetry(Schedule.stop)
        .withConstructionTimeout(30.seconds)
        .withVerify(rejecting(p1))
      (for {
        scope <- Scope.make
        _ <- scope.extend[Any](FeatureFlags.fromAcquireAsync(withResource(trail, p1), fallback, isolated, config).build)
        _ <- awaitLatch(p1.shutdownEntered, "the rejected candidate's shutdown")
        _ <- scope.close(Exit.unit)
        atRelease <- ZIO.succeed(trail.asScala.toList)
      } yield assertTrue(atRelease == released)).ensuring(ZIO.succeed(gate.countDown()))
    },
    test("a timeout during a failed acquire's slow scope close: the next attempt starts after the close") {
      val trail     = new Trail
      val attempts  = new AtomicInteger(0)
      val atRetry   = new AtomicReference[List[String]](Nil)
      val p2        = new SlowShutdown("p2", new Trail, new CountDownLatch(0))
      val slowClose =
        ZIO.acquireRelease(ZIO.unit)(_ =>
          ZIO.succeed(trail.add("r1.closed.begin")) *> ZIO.sleep(2.seconds) *> ZIO.succeed(trail.add("r1.closed.end"))
        )
      val acquire = ZIO.suspendSucceed {
        if (attempts.incrementAndGet() == 1) slowClose *> ZIO.fail(new RuntimeException("acquire fails"))
        else ZIO.succeed { atRetry.set(trail.asScala.toList); p2: FeatureProvider }
      }
      val config = AcquireConfig.default.withConstructionRetry(Schedule.recurs(1)).withConstructionTimeout(500.millis)
      for {
        state <- ZIO.scoped(
          FeatureFlags.fromAcquireAsync(acquire, fallback, isolated, config).build.flatMap(awaitOutcome)
        )
      } yield assertTrue(state == AcquireState.Live, atRetry.get() == List("r1.closed.begin", "r1.closed.end"))
    },
    test("a timeout during an asynchronous verify, with a slow shutdown: the next attempt starts after its release") {
      val trail    = new Trail
      val p1       = new SlowShutdown("p1", trail, new CountDownLatch(1))
      val p2       = new SlowShutdown("p2", new Trail, new CountDownLatch(0))
      val attempts = new AtomicInteger(0)
      val atRetry  = new AtomicReference[List[String]](Nil)
      val acquire  = ZIO.suspendSucceed {
        if (attempts.incrementAndGet() == 1) withResource(trail, p1)
        else ZIO.succeed { atRetry.set(trail.asScala.toList); p2: FeatureProvider }
      }
      val config = AcquireConfig.default
        .withConstructionRetry(Schedule.recurs(1))
        .withConstructionTimeout(500.millis)
        .withVerify(p => if (p eq p1) ZIO.never else ZIO.unit)
      for {
        state <- ZIO.scoped(
          FeatureFlags.fromAcquireAsync(acquire, fallback, isolated, config).build.flatMap(awaitOutcome)
        )
      } yield assertTrue(state == AcquireState.Live, atRetry.get() == released)
    },
    test("a layer release during a rejected candidate's slow shutdown records no outcome") {
      val trail  = new Trail
      val gate   = new CountDownLatch(1)
      val p1     = new SlowShutdown("p1", trail, gate)
      val called = new java.util.concurrent.atomic.AtomicBoolean(false)
      val config = AcquireConfig.default
        .withConstructionRetry(Schedule.stop)
        .withConstructionTimeout(30.seconds)
        .withVerify(rejecting(p1))
        .withOnConstructionError(_ => ZIO.succeed(called.set(true)))
      (for {
        scope <- Scope.make
        env   <- scope.extend[Any](
          FeatureFlags.fromAcquireAsync(withResource(trail, p1), fallback, isolated, config).build
        )
        _     <- awaitLatch(p1.shutdownEntered, "the rejected candidate's shutdown")
        _     <- scope.close(Exit.unit)
        state <- env.get[AcquireStatus].get
      } yield assertTrue(state == AcquireState.Constructing, !called.get())).ensuring(ZIO.succeed(gate.countDown()))
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(120.seconds)
}
