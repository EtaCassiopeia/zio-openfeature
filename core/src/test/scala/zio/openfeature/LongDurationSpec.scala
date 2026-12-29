package zio.openfeature

import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI, Value}
import zio._
import zio.openfeature.internal.{Bound, ProviderEvaluations, ProviderRegistration}
import zio.openfeature.internal.ProviderRegistration.Settled
import zio.test._
import java.util.concurrent.CountDownLatch

/** A duration longer than `Duration.Infinity` means the same as `Duration.Infinity`. */
object LongDurationSpec extends ZIOSpecDefault {

  private val durations: List[Duration] =
    List(Duration.Infinity, Duration.Infinity.plusNanos(1), Long.MaxValue.millis, Long.MaxValue.seconds)

  /** Answers `true` to every boolean, after some milliseconds: an immediate answer can beat a timer that fails at once.
    * Its `initialize()` takes some too, so it is not ready at once.
    */
  private class Slow(gate: Option[CountDownLatch] = None) extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "slow" }
    override def initialize(ctx: OFEvaluationContext): Unit = gate match {
      case Some(g) => g.await()
      case None    => Thread.sleep(100)
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      Thread.sleep(50)
      ProviderEvaluations.of(java.lang.Boolean.TRUE, "STATIC")
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
  }

  private def layer(config: FeatureFlagsConfig) =
    FeatureFlags.fromProvider(new Slow(), config, statusRef = None, apiOverride = Some(OpenFeatureAPI.createIsolated()))

  private def built(config: FeatureFlagsConfig) = layer(config).build

  // What `check` gives for each of the durations, as exits, so that one failure does not hide the others.
  private def forEach[R, E, A](check: Duration => ZIO[R, E, A]): URIO[R, List[Exit[E, A]]] =
    ZIO.foreach(durations)(d => check(d).exit)

  private def all[A](value: A): List[Exit[Nothing, A]] = List.fill(4)(Exit.succeed(value))

  private def configured(d: Duration): ZIO[Any, Throwable, (Boolean, Boolean)] =
    ZIO.scoped {
      for {
        env <- built(FeatureFlagsConfig.default.withEvaluationTimeout(d))
        flags = env.get[FeatureFlags]
        total <- flags.booleanOrDefault("flag", false)
        typed <- flags.boolean("flag", false)
      } yield (total, typed)
    }

  private def perCall(d: Duration): ZIO[Any, Throwable, Boolean] =
    ZIO.scoped {
      built(FeatureFlagsConfig.default).flatMap(
        _.get[FeatureFlags]
          .booleanOrDefault("flag", false, EvaluationContext.empty, EvaluationOptions.empty.withTimeout(d))
      )
    }

  private def swapped(d: Duration): ZIO[Any, Throwable, Boolean] =
    ZIO.scoped {
      for {
        env   <- built(FeatureFlagsConfig.default.withInitTimeout(d))
        _     <- env.get[FeatureFlagsAdmin].setProvider(new Slow())
        value <- env.get[FeatureFlags].booleanOrDefault("flag", false)
      } yield value
    }

  private def asyncBuilt(d: Duration): ZIO[Any, Throwable, ProviderStatus] =
    ZIO.scoped {
      built(FeatureFlagsConfig.default.withAsyncInit.withInitTimeout(d)).flatMap(_.get[FeatureFlags].awaitReady())
    }

  private def registry(config: FeatureFlagsConfig): ZIO[Any, Throwable, (Boolean, Boolean)] =
    ZIO.scoped {
      for {
        env    <- FeatureFlagRegistry.fromProvider(new Slow(), config).build
        client <- env.get[FeatureFlagRegistry].getClient("long-duration")
        _      <- client.awaitReady()
        first  <- client.booleanOrDefault("flag", false)
        _      <- env.get[FeatureFlagRegistry].setProvider("long-duration", new Slow())
        _      <- client.awaitReady()
        second <- client.booleanOrDefault("flag", false)
      } yield (first, second)
    }

  private def foreign(d: Duration): ZIO[Any, Throwable, Settled] =
    ZIO.scoped {
      for {
        api <- ZIO.acquireRelease(ZIO.succeed(OpenFeatureAPI.createIsolated()))(a =>
          ZIO.attemptBlocking(a.shutdown()).orDie
        )
        gate     <- ZIO.acquireRelease(ZIO.succeed(new CountDownLatch(1)))(g => ZIO.succeed(g.countDown()))
        provider <- ZIO.succeed(new Slow(Some(gate)))
        _        <- ZIO.succeed(api.setProvider("long-duration", provider))
        fiber    <- ProviderRegistration
          .registerAndAwait(api, Some("long-duration"), Bound.Foreign(provider), d)
          .fork
        _       <- ZIO.succeed(gate.countDown())
        settled <- fiber.join
      } yield settled
    }

  private def awaited(d: Duration): ZIO[Any, Throwable, ProviderStatus] =
    ZIO.scoped {
      built(FeatureFlagsConfig.default.withAsyncInit).flatMap(_.get[FeatureFlags].awaitReady(d))
    }

  private def acquired(d: Duration): ZIO[Any, Nothing, Option[AcquireState]] =
    ZIO.scoped {
      FeatureFlags
        .fromAcquireAsync(
          ZIO.attemptBlocking { Thread.sleep(50); (new Slow()): FeatureProvider },
          ZIO.succeed((new Slow()): FeatureProvider),
          FeatureFlagsConfig.default.withDomain("long-construction"),
          AcquireConfig.default.withConstructionTimeout(d)
        )
        .build
        .flatMap(_.get[AcquireStatus].changes.filter(_ != AcquireState.Constructing).runHead)
    }

  def spec = suite("LongDurationSpec")(
    test("evaluationTimeout: the provider's answer is served") {
      forEach(configured).map(r => assertTrue(r == all((true, true))))
    } @@ TestAspect.withLiveClock,
    test("evaluationTimeout on the test clock: the provider's answer is served") {
      forEach(configured).map(r => assertTrue(r == all((true, true))))
    },
    test("a call's own timeout: the provider's answer is served") {
      forEach(perCall).map(r => assertTrue(r == all(true)))
    } @@ TestAspect.withLiveClock,
    test("a call's own timeout on the test clock: the provider's answer is served") {
      forEach(perCall).map(r => assertTrue(r == all(true)))
    },
    test("initTimeout: a sync build and a swap succeed") {
      forEach(swapped).map(r => assertTrue(r == all(true)))
    } @@ TestAspect.withLiveClock,
    test("initTimeout: an async build becomes ready") {
      forEach(asyncBuilt).map(r => assertTrue(r == all[ProviderStatus](ProviderStatus.Ready)))
    } @@ TestAspect.withLiveClock,
    test("initTimeout: a registry's clients are served, built in sync mode") {
      forEach(d => registry(FeatureFlagsConfig.default.withInitTimeout(d)))
        .map(r => assertTrue(r == all((true, true))))
    } @@ TestAspect.withLiveClock,
    test("initTimeout: a registry's clients are served, built in async mode") {
      forEach(d => registry(FeatureFlagsConfig.default.withAsyncInit.withInitTimeout(d)))
        .map(r => assertTrue(r == all((true, true))))
    } @@ TestAspect.withLiveClock,
    test("initTimeout: a provider registered outside the library settles") {
      forEach(foreign).map(r => assertTrue(r == all[Settled](Settled.Ready)))
    } @@ TestAspect.withLiveClock,
    test("awaitReady: waits for a provider that is not ready at once") {
      forEach(awaited).map(r => assertTrue(r == all[ProviderStatus](ProviderStatus.Ready)))
    } @@ TestAspect.withLiveClock,
    test("constructionTimeout: a construction that is not instant goes live") {
      forEach(acquired).map(r => assertTrue(r == all[Option[AcquireState]](Some(AcquireState.Live))))
    } @@ TestAspect.withLiveClock
  ) @@ TestAspect.timeout(2.minutes)
}
