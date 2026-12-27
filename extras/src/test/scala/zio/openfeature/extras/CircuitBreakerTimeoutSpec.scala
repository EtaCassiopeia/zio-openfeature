package zio.openfeature.extras
import zio.openfeature.internal.ProviderEvaluations

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import zio._
import zio.openfeature.FeatureFlagError
import zio.test._
import java.util.concurrent.{CountDownLatch, TimeUnit, TimeoutException}

/** The breaker's evaluation timeout bounds a call however the breaker was built. */
object CircuitBreakerTimeoutSpec extends ZIOSpecDefault {

  /** `hang` waits on `gate`, `fail` throws; any other key answers `true` at once. */
  final private class GatedProvider extends FeatureProvider {
    val gate = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "gated" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      if (k == "fail") throw new RuntimeException("boom")
      // Bounded, so a call nothing bounds fails its test instead of hanging the run.
      if (k == "hang") { val _ = gate.await(20, TimeUnit.SECONDS) }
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

  private val gated: URIO[Scope, GatedProvider] =
    ZIO.acquireRelease(ZIO.succeed(new GatedProvider))(p => ZIO.succeed(p.gate.countDown()))

  private type Build =
    (FeatureProvider, CircuitBreakerProviderConfig) => ZIO[
      Scope,
      FeatureFlagError.InvalidConfiguration,
      CircuitBreakerProvider
    ]

  private val viaScoped: Build = (p, c) => CircuitBreakerProvider.scoped(p, c)

  private val viaMake: Build = (p, c) =>
    CircuitBreakerProvider.make(p, c).tap(b => ZIO.addFinalizer(ZIO.succeed(b.shutdown())))

  private val Prompt = 10.seconds

  // Evaluates `key` through a breaker built by `build`: the value or what was thrown, and how long it took.
  private def evaluate(build: Build, timeout: Duration, key: String) =
    ZIO.scoped {
      for {
        p       <- gated
        breaker <- build(p, CircuitBreakerProviderConfig.default.withEvaluationTimeout(timeout))
        start   <- Clock.nanoTime
        result  <- ZIO
          .attemptBlocking(breaker.getBooleanEvaluation(key, false, new ImmutableContext()).getValue.booleanValue())
          .either
        end <- Clock.nanoTime
      } yield (result, Duration.fromNanos(end - start))
    }

  private def cases(name: String, build: Build) =
    suite(s"built with $name")(
      test("answers a healthy call without waiting for the evaluation timeout") {
        evaluate(build, 30.seconds, "ok").map { case (result, took) =>
          assertTrue(result == Right(true), took < Prompt)
        }
      },
      test("fails a failing call without waiting for the evaluation timeout") {
        evaluate(build, 30.seconds, "fail").map { case (result, took) =>
          assertTrue(
            result.left.toOption.exists {
              case e: GeneralError => e.getCause.getMessage == "boom"
              case _               => false
            },
            took < Prompt
          )
        }
      },
      test("fails a hung call at the evaluation timeout") {
        evaluate(build, 200.millis, "hang").map { case (result, took) =>
          assertTrue(
            result.left.toOption.exists {
              case e: GeneralError => e.getCause.isInstanceOf[TimeoutException]
              case _               => false
            },
            took < Prompt
          )
        }
      }
    )

  def spec = suite("CircuitBreakerTimeoutSpec")(
    cases("scoped", viaScoped),
    cases("make", viaMake)
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(1.minute) @@ TestAspect.sequential
}
