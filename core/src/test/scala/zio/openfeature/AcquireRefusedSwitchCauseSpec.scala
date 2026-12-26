package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}

// A switch the instance refuses because it was shut down or retired while the composed stack initialized fails
// construction with a cause that names that, not a `setProvider` nobody called.
object AcquireRefusedSwitchCauseSpec extends ZIOSpecDefault {

  private class Plain(name: String) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { def getName: String = name }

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

  /** `initialize()` lasts until `gate` opens, as a first remote fetch does. */
  private class SlowInit(name: String) extends Plain(name) {
    val gate        = new CountDownLatch(1)
    val initStarted = new CountDownLatch(1)
    val shutdowns   = new java.util.concurrent.atomic.AtomicInteger(0)

    override def shutdown(): Unit = { shutdowns.incrementAndGet(); super.shutdown() }

    override def initialize(ctx: OFEvaluationContext): Unit = {
      initStarted.countDown()
      val _ = gate.await(bound.toMillis, TimeUnit.MILLISECONDS)
    }
  }

  private val bound = 10.seconds

  private val fallback: URIO[Scope, FeatureProvider] = ZIO.succeed(new Plain("fb"))

  private def awaitLatch(latch: CountDownLatch, what: String): Task[Unit] =
    ZIO.attemptBlocking(latch.await(bound.toMillis, TimeUnit.MILLISECONDS)).flatMap { ok =>
      ZIO.unless(ok)(ZIO.fail(new RuntimeException(s"timed out waiting for $what"))).unit
    }

  private def configWith(reported: Promise[Nothing, Throwable]): AcquireConfig =
    AcquireConfig.default
      .withConstructionRetry(Schedule.stop)
      .withOnConstructionError(e => reported.succeed(e).unit)

  private def awaitReported(reported: Promise[Nothing, Throwable]): Task[Throwable] =
    reported.await.timeoutFail(new RuntimeException("onConstructionError did not run"))(bound)

  /** Builds an acquisition instance whose stack's `initialize()` is held, runs `interfere` while it is held, lets the
    * initialize return and yields what `onConstructionError` received and the final `AcquireState`.
    */
  private def refusedAfter(config: FeatureFlagsConfig, name: String)(
    interfere: ZEnvironment[FeatureFlagsAdmin] => Task[Unit]
  ): Task[(Throwable, AcquireState, Int)] = {
    val real = new SlowInit(name)
    (for {
      reported <- Promise.make[Nothing, Throwable]
      outcome  <- ZIO.scoped {
        for {
          env   <- FeatureFlags.fromAcquireAsync(ZIO.succeed(real), fallback, config, configWith(reported)).build
          _     <- awaitLatch(real.initStarted, "the stack's initialize()")
          _     <- interfere(env)
          _     <- ZIO.succeed(real.gate.countDown())
          error <- awaitReported(reported)
          state <- env.get[AcquireStatus].get
        } yield (error, state, real.shutdowns.get())
      }
    } yield outcome).ensuring(ZIO.succeed(real.gate.countDown()))
  }

  // The acquired provider is discarded, exactly once, by the time the failure is reported.
  private def blamesNoSetProvider(outcome: (Throwable, AcquireState, Int)) = {
    val (error, state, shutdowns) = outcome
    assertTrue(
      shutdowns == 1,
      state == AcquireState.Failed(error),
      error == ProviderSwapFailed(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)),
      !String.valueOf(error.getMessage).contains("setProvider")
    )
  }

  def spec = suite("AcquireRefusedSwitchCauseSpec")(
    test("the instance's own shutdown during the stack's initialize is not reported as a setProvider") {
      refusedAfter(FeatureFlagsConfig.default.withIsolatedApi, "real-own-shutdown")(_.get[FeatureFlagsAdmin].shutdown)
        .map(blamesNoSetProvider)
    },
    test("the API owner's shutdown retiring the instance is not reported as a setProvider") {
      ZIO
        .scoped {
          FeatureFlags.fromProvider(new Plain("owner")).build.flatMap { owner =>
            refusedAfter(FeatureFlagsConfig.default.withDomain("refused-switch-owner-shutdown"), "real-owner-shutdown")(
              _ => owner.get[FeatureFlagsAdmin].shutdown
            )
          }
        }
        .map(blamesNoSetProvider)
    },
    test("the API owner's layer release retiring the instance is not reported as a setProvider") {
      for {
        ownerScope <- Scope.make
        _          <- ownerScope.extend(FeatureFlags.fromProvider(new Plain("owner")).build)
        outcome    <- refusedAfter(
          FeatureFlagsConfig.default.withDomain("refused-switch-owner-release"),
          "real-owner-release"
        )(_ => ownerScope.close(Exit.unit))
          .ensuring(ownerScope.close(Exit.unit))
      } yield blamesNoSetProvider(outcome)
    },
    test("a user setProvider before the switch is still reported as one") {
      refusedAfter(FeatureFlagsConfig.default.withIsolatedApi, "real-set-provider")(
        _.get[FeatureFlagsAdmin].setProvider(new Plain("other"))
      ).map { case (error, state, shutdowns) =>
        assertTrue(
          shutdowns == 1,
          state == AcquireState.Failed(error),
          error.getMessage == "provider replaced by setProvider before the acquired provider was swapped in"
        )
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
}
