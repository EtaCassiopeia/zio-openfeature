package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{ManagedProvider, ProviderRegistration}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, OpenFeatureAPI, ProviderState}
import dev.openfeature.sdk.exceptions.GeneralError
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/** A `getClient` retry of a failed provider that times out leaves its `initialize()` running, and a second timed-out
  * retry waits behind it. Closing the registry shuts the provider down: neither retry, whose caller is gone, may
  * initialize it after that. The provider's calls are driven by its gate, which `shutdown()` opens; the test waits for
  * each retry to start, and for the retry threads to end, by their state. The retries' timeouts run on the live clock:
  * a retry timed out before its blocking call starts never makes that call, so the timeout must not fire first.
  */
object RegistryRetryAfterCloseSpec extends ZIOSpecDefault {

  // initialize() #1 is refused; #2 hangs until shutdown() and then fails; any later one succeeds.
  final class RefusedThenHangs extends Gated {
    val inits                                               = new AtomicInteger(0)
    override def initialize(ctx: OFEvaluationContext): Unit = inits.incrementAndGet() match {
      case 1 => throw new GeneralError("connection refused")
      case 2 => gate.await(); throw new GeneralError("connect timed out")
      case _ => ()
    }
  }

  // Threads inside the SDK accessor a retry runs, in one of `states`.
  private def retryThreads(states: Thread.State*): UIO[Int] =
    ZIO.succeed(Thread.getAllStackTraces.asScala.count { case (thread, frames) =>
      states.contains(thread.getState) && frames.exists(f =>
        f.getClassName.startsWith("dev.openfeature.sdk.ProviderStateAccess") && f.getMethodName == "retryFailedInit"
      )
    })

  private def until(label: String)(cond: UIO[Boolean]): IO[String, Unit] =
    cond.repeat(Schedule.spaced(5.millis) *> Schedule.recurUntil[Boolean](identity)).unit.timeoutFail(label)(30.seconds)

  // A client call whose retry has started by the time its timeout cuts it off.
  private def timedOutRetry[E, A](call: IO[E, A])(started: UIO[Boolean]) =
    call.either.fork.flatMap(fiber => until("retry not started")(started) *> fiber.join)

  private def registry(scope: Scope, default: Gated) =
    RegistryRecording.registryProbe.flatMap(probe =>
      scope.extend[Any](
        FeatureFlagRegistry
          .fromProvider(default, FeatureFlagsConfig.default.withInitTimeout(250.millis), probe)
          .build
          .map(_.get[FeatureFlagRegistry])
      )
    )

  def spec = suite("RegistryRetryAfterCloseSpec")(
    test("a timed-out retry waiting behind another does not initialize the provider after the registry closed") {
      val provider = new RefusedThenHangs
      for {
        scope  <- Scope.make
        reg    <- registry(scope, new Gated(open = true))
        _      <- reg.setProvider("payments", provider)
        first  <- reg.getClient("payments").either
        second <- timedOutRetry(reg.getClient("payments"))(ZIO.succeed(provider.inits.get == 2)) // runs initialize() #2
        third <- timedOutRetry(reg.getClient("payments"))(retryThreads(Thread.State.BLOCKED).map(_ == 1)) // parked
        _     <- scope.close(Exit.unit)
        _     <- until("retries still running")(retryThreads(Thread.State.values.toSeq: _*).map(_ == 0))
      } yield assertTrue(
        first.isLeft,
        second.isLeft,
        third.isLeft,
        provider.shutdowns.get == 1,
        provider.inits.get == 2 // never initialized after its shutdown
      )
    },
    test(
      "a timed-out default-client retry waiting behind another does not initialize the provider after the registry closed"
    ) {
      val provider = new RefusedThenHangs
      for {
        scope  <- Scope.make
        reg    <- registry(scope, provider)
        first  <- reg.defaultClient.either
        second <- timedOutRetry(reg.defaultClient)(ZIO.succeed(provider.inits.get == 2))
        third  <- timedOutRetry(reg.defaultClient)(retryThreads(Thread.State.BLOCKED).map(_ == 1))
        _      <- scope.close(Exit.unit)
        _      <- until("retries still running")(retryThreads(Thread.State.values.toSeq: _*).map(_ == 0))
      } yield assertTrue(
        first.isLeft,
        second.isLeft,
        third.isLeft,
        provider.shutdowns.get == 1,
        provider.inits.get == 2
      )
    },
    test("a retry that starts while its registry closes fails without initializing the provider") {
      val provider = new Counting(failure = Some("refused"), open = true)
      val api      = OpenFeatureAPI.createIsolated()
      val wrapper  = ManagedProvider(provider)
      for {
        _ <- ZIO.attemptBlocking(api.setProvider("x", wrapper))
        _ <- until("slot not ERROR")(ZIO.succeed(api.getClient("x").getProviderState == ProviderState.ERROR))
        before = provider.inits.get
        retry <- ProviderRegistration.retryFailedInitialization(api, Some("x"), provider, 5.seconds, () => true).either
        _     <- ZIO.attemptBlocking(api.shutdown())
      } yield assertTrue(
        before == 1,
        retry.left.exists(e => e.isInstanceOf[IllegalStateException] && e.getMessage.contains("closing")),
        provider.inits.get == 1
      )
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
}
