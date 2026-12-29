package zio.openfeature

import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.ControlThrowable

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures.{asyncBuild, syncBuild}
import dev.openfeature.sdk.{FeatureProvider, ImmutableContext, OpenFeatureAPI, SdkPackageChild}
import dev.openfeature.sdk.exceptions.GeneralError

/** A member whose `shutdown()` ends with an `Error` is reported as one that throws an exception is: the chain's
  * `shutdown()` fails with it, and it never replaces the reason a chain did not start.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object ChainShutdownErrorSpec extends ZIOSpecDefault {

  private def chainOf(members: FeatureProvider*): FeatureProvider = FeatureFlags.multiProvider(members.toList)

  // `Try` would let a LinkageError through.
  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  // The error itself or one that wraps it: either is a report.
  private def reports(failure: Option[Throwable], error: Throwable): Boolean =
    failure.exists(f => Iterator.iterate(f)(_.getCause).takeWhile(_ != null).exists(_ eq error))

  private def started(members: FeatureProvider*): FeatureProvider = {
    val chain = chainOf(members: _*)
    chain.initialize(new ImmutableContext())
    chain
  }

  private def failingShutdown(name: String, error: Throwable): SdkPackageChild =
    new SdkPackageChild(name, onShutdown = () => throw error)

  private def wraps(failure: Option[Throwable], error: Throwable): Boolean =
    failure.exists(f => f.isInstanceOf[Exception] && (f.getCause eq error))

  private def failingToStart(startFailure: Throwable): SdkPackageChild =
    new SdkPackageChild(
      "remote",
      onInitialize = () => throw startFailure,
      onShutdown = () => throw new AssertionError("shut down before it started")
    )

  def spec = suite("ChainShutdownErrorSpec")(
    test("the chain's shutdown fails when a member's shutdown ends with a LinkageError") {
      val error = new NoClassDefFoundError("com/vendor/Exporter")
      val chain = chainOf(new SdkPackageChild("a", onShutdown = () => throw error), new SdkPackageChild("b"))
      chain.initialize(new ImmutableContext())
      val reported = reports(failureOf(chain.shutdown()), error)
      assertTrue(reported)
    },
    test("a member listed twice is shut down twice when its shutdown ends with a LinkageError") {
      val calls = new AtomicInteger(0)
      val twice = new SdkPackageChild(
        "twice",
        onShutdown = () => {
          calls.incrementAndGet()
          throw new NoClassDefFoundError("com/vendor/Exporter")
        }
      )
      val chain = chainOf(twice, new SdkPackageChild("other"), twice)
      chain.initialize(new ImmutableContext())
      failureOf(chain.shutdown())
      assertTrue(calls.get() == 2)
    },
    test("a build reports why the chain did not start, not the Error its cleanup met") {
      val remote = new SdkPackageChild(
        "remote",
        onInitialize = () => throw new GeneralError("invalid credentials"),
        onShutdown = () => throw new AssertionError("shut down before it started")
      )
      ZIO
        .scoped(
          syncBuild(
            OpenFeatureAPI.createIsolated(),
            chainOf(remote, new SdkPackageChild("local")),
            None,
            5.seconds,
            owns = true
          ).unit
        )
        .either
        .map { built =>
          val message = built.left.toOption.flatMap(e => Option(e.getMessage)).getOrElse("")
          assertTrue(message.contains("invalid credentials"))
        }
    },
    test("whatever Error a member's shutdown ends with leaves the chain as the cause of an exception") {
      val errors = List[Throwable](
        new NoClassDefFoundError("com/vendor/Exporter"),
        new StackOverflowError(),
        new OutOfMemoryError("Java heap space"),
        new AssertionError("broken invariant"),
        new NotImplementedError("shutdown"),
        new ControlThrowable {}
      )
      val ofTwo = errors.map { error =>
        val chain = started(failingShutdown("a", error), new SdkPackageChild("b"))
        wraps(failureOf(chain.shutdown()), error)
      }
      val ofOne = errors.map { error =>
        val chain = started(failingShutdown("a", error))
        wraps(failureOf(chain.shutdown()), error)
      }
      assertTrue(
        ofTwo == List(true, true, true, true, true, true),
        ofOne == List(true, true, true, true, true, true)
      )
    },
    test("an InterruptedException from a member is thrown as it is and the caller's flag stays clear") {
      val error: Throwable = new InterruptedException("member gave up")
      val ofTwo            = started(failingShutdown("a", error), new SdkPackageChild("b"))
      val fromTwo          = failureOf(ofTwo.shutdown())
      val flagAfterTwo     = Thread.currentThread().isInterrupted
      val ofOne            = started(failingShutdown("a", error))
      val fromOne          = failureOf(ofOne.shutdown())
      val flagAfterOne     = Thread.currentThread().isInterrupted
      assertTrue(fromTwo.exists(_ eq error), fromOne.exists(_ eq error), !flagAfterTwo, !flagAfterOne)
    },
    test("a chain of one member listed twice calls it twice when the first call throws InterruptedException") {
      val calls = new AtomicInteger(0)
      val twice = new SdkPackageChild(
        "twice",
        onShutdown = () => if (calls.incrementAndGet() == 1) throw new InterruptedException("member gave up")
      )
      val chain = started(twice, twice)
      failureOf(chain.shutdown())
      assertTrue(calls.get() == 2)
    },
    test("a chain inside a chain wraps a member's Error once") {
      val error = new NoClassDefFoundError("com/vendor/Exporter")
      val inner = chainOf(failingShutdown("a", error), new SdkPackageChild("b"))
      val outer = started(inner, new SdkPackageChild("c"))
      assertTrue(wraps(failureOf(outer.shutdown()), error))
    },
    test("one Error thrown by two members is reported once, two different ones with the second suppressed") {
      val shared: Throwable = new AssertionError("shared")
      val first: Throwable  = new AssertionError("first")
      val second: Throwable = new AssertionError("second")
      val same              = started(failingShutdown("a", shared), failingShutdown("b", shared))
      val once              = failureOf(same.shutdown())
      val different         = started(failingShutdown("a", first), failingShutdown("b", second))
      val both              = failureOf(different.shutdown())
      assertTrue(
        wraps(once, shared),
        once.exists(_.getSuppressed.isEmpty),
        wraps(both, first),
        both.exists(_.getSuppressed.toList == List(second))
      )
    },
    test("an async build learns that the chain did not start long before initTimeout") {
      val chain = chainOf(failingToStart(new GeneralError("invalid credentials")), new SdkPackageChild("local"))
      ZIO.scoped {
        for {
          ff     <- asyncBuild(OpenFeatureAPI.createIsolated(), chain, "chain-error", 30.seconds, owns = true)
          status <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(10.seconds)
        } yield assertTrue(status.isDefined)
      }
    },
    test("fromAcquireAsync fails with why the chain did not start") {
      val startFailure = new GeneralError("invalid credentials")
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromAcquireAsync(
              ZIO.succeed(failingToStart(startFailure): FeatureProvider),
              ZIO.succeed(new SdkPackageChild("fallback"): FeatureProvider),
              FeatureFlagsConfig.default.withIsolatedApi
            )
            .build
          state <- env
            .get[AcquireStatus]
            .changes
            .filter(_ != AcquireState.Constructing)
            .runHead
            .timeout(10.seconds)
        } yield assertTrue(state.flatten match {
          case Some(AcquireState.Failed(ProviderSwapFailed(FeatureFlagError.ProviderInitializationFailed(e)))) =>
            reports(Some(e), startFailure)
          case _ => false
        })
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
