package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{LifecycleProbe, ManagedProvider}
import zio.openfeature.internal.ProviderRegistration.ShutdownQueued
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI}
import dev.openfeature.sdk.exceptions.GeneralError
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

/** The branches of `formal/registry` the other recorded suites do not reach: an SDK shutdown of a replaced provider
  * that runs after the call that replaced it returned, a registry retry that times out, and an API built on again after
  * its owner tore it down. One more run fixes an order the other suites reach only by chance: the SDK's shutdown of a
  * replaced provider before the swap returns. Each test is one recorded run. The SDK's thread is held by a provider
  * latch and the init watchdog fired with the `TestClock`; the waits on the live clock are bounded polls for a step the
  * SDK takes on its own thread.
  */
object RegistryBranchesSpec extends ZIOSpecDefault {

  // Long: only the test that fires the watchdog lets it pass.
  private val InitTimeout = 20.seconds

  private def named(provider: String): Metadata = new Metadata { override def getName: String = provider }

  final private class Named(name: String) extends Counting(open = true) {
    override def getMetadata: Metadata = named(name)
  }

  // Its first initialize() fails; a later one succeeds.
  final private class FailsOnce(name: String) extends Counting(open = true) {
    override def getMetadata: Metadata                      = named(name)
    override def initialize(ctx: OFEvaluationContext): Unit =
      if (inits.incrementAndGet() == 1) throw new GeneralError(s"$name: initialize failed")
  }

  // initialize() runs until the test lets it return; shutdown() does not end it.
  final private class Hanging(name: String) extends Counting(open = true) {
    val returns                                             = new CountDownLatch(1)
    override def getMetadata: Metadata                      = named(name)
    override def initialize(ctx: OFEvaluationContext): Unit = {
      inits.incrementAndGet()
      returns.await(30, TimeUnit.SECONDS): Unit
    }
  }

  // Once its initialize() number `call` has returned, the SDK's thread stops where it logs READY, already stored: it has
  // not yet shut down the provider this one replaced. `resume` lets it go on. A recorded run's probe reads the name on
  // that thread too, before READY, hence the check of the caller.
  final private class HoldsReady(name: String, call: Int = 1) extends Counting(open = true) {
    val held                           = new CountDownLatch(1)
    val resume                         = new CountDownLatch(1)
    private val initThread             = new AtomicReference[Thread](null)
    override def getMetadata: Metadata = {
      if (loggingReady && initThread.compareAndSet(Thread.currentThread(), null)) {
        held.countDown()
        resume.await(30, TimeUnit.SECONDS): Unit
      }
      named(name)
    }
    private def loggingReady: Boolean =
      Thread
        .currentThread()
        .getStackTrace
        .exists(f => f.getMethodName == "setState" && f.getClassName.endsWith("FeatureProviderStateManager"))
    override def initialize(ctx: OFEvaluationContext): Unit = {
      super.initialize(ctx)
      if (inits.get() == call) initThread.set(Thread.currentThread())
    }
  }

  private def eventually(cond: => Boolean): UIO[Boolean] =
    Live.live((ZIO.succeed(cond) <* ZIO.sleep(5.millis)).repeatUntil(identity).timeout(10.seconds)).map(_.isDefined)

  // The shutdowns of `provider` once it was shut down, read again a little later, so a second one shows.
  private def settledShutdowns(provider: Counting): UIO[Int] =
    eventually(provider.shutdowns.get() > 0) *> Live.live(ZIO.sleep(200.millis)) *> ZIO.succeed(
      provider.shutdowns.get()
    )

  private def holds(api: OpenFeatureAPI, domain: String, provider: FeatureProvider): Boolean =
    ManagedProvider.existing(provider).exists(api.getProvider(domain) eq _)

  private def registry: ZIO[Scope, Throwable, FeatureFlagRegistry] =
    RegistryRecording.registryProbe.flatMap(probe =>
      FeatureFlagRegistry
        .fromProvider(new Named("default"), FeatureFlagsConfig.default.withInitTimeout(InitTimeout), probe)
        .build
        .map(_.get[FeatureFlagRegistry])
    )

  private def refusal(result: Either[Throwable, Any]): Option[Throwable] = result.left.toOption.map {
    case FeatureFlagError.ProviderInitializationFailed(cause) => cause
    case other                                                => other
  }

  // Refused because the SDK has yet to run the shutdown of `provider` it queued, not for any other failure.
  private def owedShutdown(result: Either[Throwable, Any], provider: FeatureProvider): Boolean =
    refusal(result).exists(_.getMessage == ManagedProvider.stillShuttingDown(provider).getMessage)

  // Registered after the builds, so it runs before their teardown.
  private def resumeAtEnd(provider: HoldsReady) = ZIO.addFinalizer(ZIO.succeed(provider.resume.countDown()))

  // The status of `domain`'s client, built once whatever still refuses its provider has let go of it.
  private def clientOnceReleased(reg: FeatureFlagRegistry, domain: String) =
    Live.live(
      reg.getClient(domain).retry(Schedule.spaced(20.millis) && Schedule.recurs(250)).flatMap(_.providerStatus).either
    )

  // An owner is shut down explicitly, and a layer is built on its API while the owner's scope is still open.
  private def reusedAfterShutdown(laterOwns: Boolean) = {
    val api   = OpenFeatureAPI.createIsolated()
    val later = new Named("later")
    for {
      outer <- Scope.make
      built <- ZIO.scoped {
        for {
          owner <- syncBuild(api, new Named("owned"), None, InitTimeout, owns = true)
          _     <- owner.shutdown
          layer <- outer.extend[Any](syncBuild(api, later, Some("b"), InitTimeout, owns = laterOwns))
        } yield layer
      }
      after  <- built.providerStatus
      served <- ZIO.succeed((holds(api, "b", later), later.shutdowns.get()))
      _      <- outer.close(Exit.unit)
    } yield assertTrue(after == ProviderStatus.Ready, served == (true, 0))
  }

  def spec = suite("RegistryBranchesSpec")(
    test("the SDK shuts the replaced provider down before a swap to a provider a sibling serves returns") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = new Named("x")
      val y   = new Named("y")
      ZIO.scoped {
        for {
          bound   <- Hold(_ == LifecycleProbe.Point.SdkBind)
          a       <- probedBuild(api, x, "a", new Holds(List(bound)))
          b       <- syncBuild(api, y, Some("b"), InitTimeout)
          swap    <- a.setProvider(y).fork
          _       <- bound.reached.await
          shut    <- eventually(x.shutdowns.get() == 1)
          running <- swap.poll.map(_.isEmpty)
          _       <- bound.go
          swapped <- swap.await
          onA     <- a.providerStatus
          onB     <- b.providerStatus
        } yield assertTrue(
          shut,
          running,
          swapped.isSuccess,
          onA == ProviderStatus.Ready,
          onB == ProviderStatus.Ready,
          x.shutdowns.get() == 1,
          y.shutdowns.get() == 0
        )
      }
    } @@ TestAspect.withLiveClock,
    test("a sibling's swap to the provider an ended swap moved off is refused until the SDK has shut it down") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = new Named("x")
      val y   = new HoldsReady("y")
      ZIO.scoped {
        for {
          a       <- syncBuild(api, x, Some("a"), InitTimeout, owns = true)
          b       <- syncBuild(api, new Named("z"), Some("b"), InitTimeout)
          _       <- resumeAtEnd(y)
          _       <- a.setProvider(y)
          held    <- eventually(y.held.getCount == 0).map(_ -> x.shutdowns.get())
          refused <- b.setProvider(x).either
          onZ     <- ZIO.succeed(!holds(api, "b", x))
          _       <- ZIO.succeed(y.resume.countDown())
          shut    <- settledShutdowns(x)
          retried <- b.setProvider(x).exit
          status  <- b.providerStatus
          count   <- ZIO.succeed(x.shutdowns.get())
        } yield assertTrue(
          held == (true, 0),
          owedShutdown(refused, x),
          onZ,
          shut == 1,
          retried.isSuccess,
          status == ProviderStatus.Ready,
          count == 1
        )
      }
    } @@ TestAspect.withLiveClock,
    test("a registry build of the provider a client's ended swap moved off is refused until the SDK has shut it down") {
      val x = new Named("x")
      val y = new HoldsReady("y")
      ZIO.scoped {
        for {
          reg     <- registry
          _       <- resumeAtEnd(y)
          _       <- reg.setProvider("d1", x)
          _       <- reg.getClient("d1")
          _       <- reg.setProvider("d1", y)
          held    <- eventually(y.held.getCount == 0).map(_ -> x.shutdowns.get())
          _       <- reg.setProvider("d2", x)
          refused <- reg.getClient("d2").either
          _       <- ZIO.succeed(y.resume.countDown())
          shut    <- settledShutdowns(x)
          status  <- clientOnceReleased(reg, "d2")
          count   <- ZIO.succeed(x.shutdowns.get())
        } yield assertTrue(
          held == (true, 0),
          owedShutdown(refused, x),
          shut == 1,
          status == Right(ProviderStatus.Ready),
          count == 1
        )
      }
    } @@ TestAspect.withLiveClock,
    test("a sibling's swap to the provider a rollback moved off is refused until the SDK has shut it down") {
      val api = OpenFeatureAPI.createIsolated()
      // The rollback initializes it again: the SDK's thread stops after that second call.
      val x      = new HoldsReady("x", call = 2)
      val failed = new FailsOnce("failed")
      ZIO.scoped {
        for {
          a       <- syncBuild(api, x, Some("a"), InitTimeout, owns = true)
          b       <- syncBuild(api, new Named("z"), Some("b"), InitTimeout)
          _       <- resumeAtEnd(x)
          swapped <- a.setProvider(failed).exit
          back    <- a.providerStatus
          held    <- eventually(x.held.getCount == 0).map(_ -> failed.shutdowns.get())
          refused <- b.setProvider(failed).either
          _       <- ZIO.succeed(x.resume.countDown())
          shut    <- settledShutdowns(failed)
          retried <- b.setProvider(failed).exit
          status  <- b.providerStatus
          count   <- ZIO.succeed(failed.shutdowns.get())
        } yield assertTrue(
          swapped.isFailure,
          back == ProviderStatus.Ready,
          held == (true, 0),
          owedShutdown(refused, failed),
          shut == 1,
          retried.isSuccess,
          status == ProviderStatus.Ready,
          count == 1
        )
      }
    } @@ TestAspect.withLiveClock,
    test("a registry build of the provider a successful retry replaced is refused until the SDK has shut it down") {
      val p = new FailsOnce("p")
      val q = new HoldsReady("q")
      ZIO.scoped {
        for {
          reg     <- registry
          _       <- resumeAtEnd(q)
          _       <- reg.setProvider("d1", p)
          first   <- reg.getClient("d1").either
          _       <- reg.setProvider("d1", q)
          retry   <- reg.getClient("d1").flatMap(_.providerStatus).either.fork
          held    <- eventually(q.held.getCount == 0)
          _       <- reg.setProvider("d2", p)
          refused <- reg.getClient("d2").either
          before  <- ZIO.succeed(p.shutdowns.get())
          _       <- ZIO.succeed(q.resume.countDown())
          retried <- retry.join
          shut    <- settledShutdowns(p)
          status  <- clientOnceReleased(reg, "d2")
          count   <- ZIO.succeed(p.shutdowns.get())
        } yield assertTrue(
          first.isLeft,
          held,
          owedShutdown(refused, p),
          before == 0,
          retried == Right(ProviderStatus.Ready),
          shut == 1,
          status == Right(ProviderStatus.Ready),
          count == 1
        )
      }
    } @@ TestAspect.withLiveClock,
    test("a build of the provider a timed-out registry retry replaced is refused while that retry's call runs") {
      val p = new FailsOnce("p")
      val q = new Hanging("q")
      ZIO.scoped {
        for {
          reg   <- registry
          _     <- ZIO.addFinalizer(ZIO.succeed(q.returns.countDown()))
          _     <- reg.setProvider("d1", p)
          first <- reg.getClient("d1").either
          _     <- reg.setProvider("d1", q)
          retry <- reg.getClient("d1").either.fork
          began <- eventually(q.inits.get() == 1)
          // The watchdog is forked once the build has bound q, which its initialize() may precede.
          _ <- Live.live(
            (TestClock.adjust(InitTimeout) *> retry.poll <* ZIO.sleep(5.millis))
              .repeatUntil(_.isDefined)
              .timeout(30.seconds)
          )
          timedOut <- retry.join
          _        <- reg.setProvider("d2", p)
          refused  <- reg.getClient("d2").either
          _        <- ZIO.succeed(q.returns.countDown())
          status   <- clientOnceReleased(reg, "d2")
          count    <- settledShutdowns(p)
        } yield assertTrue(
          first.isLeft,
          began,
          timedOut.isLeft,
          refusal(refused).exists(_.isInstanceOf[ShutdownQueued]),
          status == Right(ProviderStatus.Ready),
          count == 1
        )
      }
    },
    test("a layer built on an API after its owner's shutdown keeps serving when that owner's scope closes") {
      reusedAfterShutdown(laterOwns = false)
    } @@ TestAspect.withLiveClock,
    test("a layer that owns the API it reuses keeps serving when the earlier owner's scope closes") {
      reusedAfterShutdown(laterOwns = true)
    } @@ TestAspect.withLiveClock,
    test("a provider the user bound on an API after its owner's shutdown outlives that owner's scope close") {
      val api   = OpenFeatureAPI.createIsolated()
      val users = new Named("users")
      for {
        _ <- ZIO.scoped {
          syncBuild(api, new Named("owned"), None, InitTimeout, owns = true).flatMap(_.shutdown) *>
            ZIO.attemptBlocking(api.setProviderAndWait("u", users)) *>
            RegistryRecording.environment("UserBind", Some("u"), Some(users))
        }
        served <- ZIO.succeed((api.getProvider("u") eq users, users.shutdowns.get()))
        _      <- RegistryRecording.environment("UserApiShutdown") *> ZIO.attemptBlocking(api.shutdown())
      } yield assertTrue(served == (true, 0))
    } @@ TestAspect.withLiveClock
  ) @@ RegistryRecording.eachTest("RegistryBranchesSpec") @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
