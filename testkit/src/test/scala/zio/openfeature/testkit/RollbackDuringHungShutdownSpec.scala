package zio.openfeature.testkit

import zio._
import zio.test._
import zio.openfeature._
import zio.openfeature.testkit.ReinstallDuringHungShutdownSpec.ClosableProvider

// An async build whose provider never initializes is shut down by the init watchdog while it stays bound, off the swap
// lock. A swap that fails during that shutdown() rolls back to the provider: like a re-install, the rollback must not
// initialize it again while the shutdown() runs, or the instance reports Ready on a provider that call then closes.
object RollbackDuringHungShutdownSpec extends ZIOSpecDefault {

  // The one real wait: the watchdog fires after it on the live clock. The swap's waits on the SDK are wall-clock
  // waits, which a TestClock cannot move.
  private val initTimeout = 1.second

  final case class Outcome(
    swap: Either[FeatureFlagError, Unit],
    status: ProviderStatus,
    value: Either[FeatureFlagError, Boolean],
    ops: Chunk[Op]
  )

  private def pollUntil[A](read: UIO[A])(done: A => Boolean): UIO[A] =
    read.flatMap(a => if (done(a)) ZIO.succeed(a) else ZIO.sleep(5.millis) *> pollUntil(read)(done))

  // A latch, not a sleep: recorded calls are completed calls.
  private def awaitShutdownReturned(p: FaultyProvider[_]): IO[String, Unit] =
    pollUntil(p.calls(Op.Shutdown))(_.nonEmpty).unit.timeoutFail("shutdown() did not return")(10.seconds)

  // A's first initialize() throws; the watchdog then shuts it down, parked until released. A swap to B, whose
  // initialize() throws, rolls back to A: before A's shutdown() returns, or after when `releaseFirst`.
  private def failedSwapDuringWatchdogShutdown(releaseFirst: Boolean): ZIO[Any, Any, Outcome] =
    ZIO.scoped {
      for {
        a   <- FaultyProvider.wrapScoped(new ClosableProvider, name = "a")
        _   <- a.script(Op.Initialize, Fault.Throw(new IllegalStateException("backend unreachable")), Fault.Succeed)
        _   <- a.script(Op.Shutdown, Fault.HangUntilReleased, Fault.Succeed)
        b   <- FaultyProvider.scoped(Map("x" -> false), name = "b")
        _   <- b.script(Op.Initialize, Fault.Throw(new IllegalStateException("b failed")))
        env <- FeatureFlags
          .fromProvider(a, FeatureFlagsConfig.default.withAsyncInit.withInitTimeout(initTimeout).withIsolatedApi)
          .build
        (ff, admin) = (env.get[FeatureFlags], env.get[FeatureFlagsAdmin])
        _      <- a.awaitEntered(Op.Initialize)
        _      <- a.awaitEntered(Op.Shutdown)
        _      <- ZIO.when(releaseFirst)(a.release *> awaitShutdownReturned(a))
        swap   <- admin.setProvider(b).either
        _      <- a.release *> awaitShutdownReturned(a)
        status <- ff.providerStatus
        value  <- ff.boolean("x", false).either
        ops    <- a.calls.map(_.map(_.op).filter(op => op == Op.Initialize || op == Op.Shutdown))
      } yield Outcome(swap, status, value, ops)
    }

  def spec = suite("RollbackDuringHungShutdownSpec")(
    test("control: a rollback after the watchdog's shutdown() returned initializes the provider again and serves") {
      failedSwapDuringWatchdogShutdown(releaseFirst = true).map { o =>
        assertTrue(
          o.swap.isLeft,
          o.ops == Chunk(Op.Initialize, Op.Shutdown, Op.Initialize),
          o.status == ProviderStatus.Ready,
          o.value == Right(true)
        )
      }
    },
    test("a rollback during the watchdog's shutdown() does not initialize the provider that call then closes") {
      failedSwapDuringWatchdogShutdown(releaseFirst = false).map { o =>
        assertTrue(
          o.swap.isLeft,
          // No initialize() of a while its shutdown() runs.
          o.ops == Chunk(Op.Initialize, Op.Shutdown),
          // Never Ready on a provider that cannot serve.
          o.status != ProviderStatus.Ready || o.value.isRight
        )
      }
    },
    test(
      "a refused rollback leaves the failed provider in Error, and the previous provider serves once installed again"
    ) {
      ZIO.scoped {
        for {
          a   <- FaultyProvider.wrapScoped(new ClosableProvider, name = "a")
          _   <- a.script(Op.Initialize, Fault.Throw(new IllegalStateException("backend unreachable")), Fault.Succeed)
          _   <- a.script(Op.Shutdown, Fault.HangUntilReleased, Fault.Succeed)
          b   <- FaultyProvider.scoped(Map("x" -> false), name = "b")
          _   <- b.script(Op.Initialize, Fault.Throw(new IllegalStateException("b failed")))
          env <- FeatureFlags
            .fromProvider(a, FeatureFlagsConfig.default.withAsyncInit.withInitTimeout(initTimeout).withIsolatedApi)
            .build
          (ff, admin) = (env.get[FeatureFlags], env.get[FeatureFlagsAdmin])
          _     <- a.awaitEntered(Op.Initialize)
          _     <- a.awaitEntered(Op.Shutdown)
          timed <- admin.setProvider(b).either.timed
          (took, swap) = timed
          afterRefusal <- ff.providerStatus
          _            <- a.release *> awaitShutdownReturned(a)
          again        <- admin.setProvider(a).either
          status       <- ff.providerStatus
          value        <- ff.boolean("x", false).either
          ops          <- a.calls.map(_.map(_.op).filter(op => op == Op.Initialize || op == Op.Shutdown))
        } yield assertTrue(
          swap.isLeft,
          // Bounded by the wait for the running shutdown(), not hung on it.
          took < 10.seconds,
          afterRefusal == ProviderStatus.Error,
          again.isRight,
          ops == Chunk(Op.Initialize, Op.Shutdown, Op.Initialize),
          status == ProviderStatus.Ready,
          value == Right(true)
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
