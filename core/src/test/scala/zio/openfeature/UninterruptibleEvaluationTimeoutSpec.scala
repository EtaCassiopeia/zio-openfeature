package zio.openfeature

import zio._
import zio.test._
import zio.test.TestAspect.{sequential, timeout, withLiveClock}
import zio.openfeature.internal.ProviderEvaluations
import zio.openfeature.testsupport.Quiescence
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI, Value}

import java.util.concurrent.{CountDownLatch, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger

/** The evaluation timeout bounds the provider call wherever the flag is read, including the regions ZIO runs
  * uninterruptibly: an `acquire`, a finalizer, a hook's `finallyAfter`. The same holds for `awaitReady` and for
  * `fromAcquireAsync`'s construction timeout.
  */
object UninterruptibleEvaluationTimeoutSpec extends ZIOSpecDefault {

  /** `block` waits on `gate`; any other key answers `true` at once. */
  final private class GatedProvider extends FeatureProvider {
    val gate    = new CountDownLatch(1)
    val entered = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "gated" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      if (k == "block") {
        entered.countDown()
        gate.await()
      }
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

  // Released on scope close, so no test leaves a thread parked on the gate.
  private val gated: URIO[Scope, GatedProvider] =
    ZIO.acquireRelease(ZIO.succeed(new GatedProvider))(p => ZIO.succeed(p.gate.countDown()))

  private def build(p: FeatureProvider, timeout: Duration): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlags.build(
      p,
      domain = Some(s"uninterruptible-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated()),
      evaluationTimeout = Some(timeout)
    )

  private type Read = Either[FeatureFlagError, Boolean]

  private def timedOut(r: Read): Boolean = r match {
    case Left(FeatureFlagError.ProviderError(_: TimeoutException)) => true
    case _                                                         => false
  }

  /** Runs `read` while the provider holds `block`: its result, or `None` if it was still waiting after 5 seconds, 50
    * times the evaluation timeout; and the abandoned calls counted then. The provider is released before returning.
    */
  private def whileHeld(p: GatedProvider, ff: FeatureFlagsLive)(read: UIO[Read]): UIO[(Option[Read], Int)] =
    for {
      fiber  <- read.forkDaemon
      _      <- ZIO.attemptBlocking(p.entered.await(10, TimeUnit.SECONDS)).orDie
      result <- fiber.join.timeout(5.seconds)
      count = ff.abandonedCallCount
      _ <- ZIO.succeed(p.gate.countDown())
      _ <- fiber.await
    } yield (result, count)

  def spec = suite("UninterruptibleEvaluationTimeoutSpec")(
    suite("with a provider that does not answer")(
      test("a read in an uninterruptible region fails at the evaluation timeout, and its call counts as abandoned") {
        ZIO.scoped {
          for {
            p    <- gated
            ff   <- build(p, 100.millis)
            seen <- whileHeld(p, ff)(ff.boolean("block", default = false).either.uninterruptible)
            result = seen._1
            count  = seen._2
          } yield assertTrue(result.exists(timedOut), count == 1)
        }
      },
      test("a read in the acquire of a resource fails at the evaluation timeout") {
        ZIO.scoped {
          for {
            p    <- gated
            ff   <- build(p, 100.millis)
            seen <- whileHeld(p, ff)(
              ZIO.scoped(ZIO.acquireRelease(ff.boolean("block", default = false).either)(_ => ZIO.unit))
            )
            result = seen._1
          } yield assertTrue(result.exists(timedOut))
        }
      },
      test("a read in a hook's `finallyAfter` does not hold up the evaluation the hook runs for") {
        ZIO.scoped {
          for {
            p  <- gated
            ff <- build(p, 100.millis)
            _  <- ff.addHook(new FeatureHook {
              override def finallyAfter(
                ctx: HookContext,
                details: Option[FlagResolution[_]],
                hints: HookHints
              ): UIO[Unit] =
                ZIO.when(ctx.flagKey == "fast")(ff.boolean("block", default = false).either).unit
            })
            seen <- whileHeld(p, ff)(ff.boolean("fast", default = false).either)
            result = seen._1
          } yield assertTrue(result.contains(Right(true)))
        }
      },
      test("`fromAcquireAsync` built uninterruptibly times out a hung `acquire`, retries, and releases without it") {
        val hung     = new CountDownLatch(1)
        val attempts = new AtomicInteger(0)
        (for {
          p <- gated
          acquire = ZIO.attemptBlocking {
            attempts.incrementAndGet()
            // Bounded, so an attempt nothing bounds fails the test instead of hanging the run.
            val _ = hung.await(20, TimeUnit.SECONDS)
            p: FeatureProvider
          }
          layer = FeatureFlags.fromAcquireAsync(
            acquire,
            ZIO.succeed(new GatedProvider),
            FeatureFlagsConfig.default.withIsolatedApi,
            AcquireConfig.default.withConstructionRetry(Schedule.recurs(1)).withConstructionTimeout(1.second)
          )
          run <- ZIO.scoped {
            for {
              env    <- layer.build.uninterruptible
              failed <- env
                .get[AcquireStatus]
                .changes
                .collect { case AcquireState.Failed(e) => e }
                .runHead
                .timeout(10.seconds)
              start <- Clock.nanoTime
            } yield (failed.flatten, start)
          }
          end <- Clock.nanoTime
          (failure, start) = run
        } yield assertTrue(
          failure.exists(_.isInstanceOf[TimeoutException]),
          attempts.get == 2,
          Duration.fromNanos(end - start) < 10.seconds
        )).ensuring(ZIO.succeed(hung.countDown()))
      }
    ) @@ withLiveClock,
    // On the test clock, so the evaluation timeout never passes unless the test moves it.
    test("a read the provider answers at once returns without waiting for the evaluation timeout to pass") {
      ZIO.scoped {
        for {
          p      <- gated
          ff     <- build(p, 1.second)
          fiber  <- ff.boolean("fast", default = false).either.uninterruptible.forkDaemon
          result <- Live.live(fiber.join.timeout(5.seconds))
          _      <- TestClock.adjust(1.second)
          _      <- fiber.await
        } yield assertTrue(result.contains(Right(true)))
      }
    },
    test("`awaitReady` on a ready provider returns at once from an uninterruptible region") {
      ZIO.scoped {
        for {
          p      <- gated
          ff     <- build(p, 1.second)
          _      <- ff.awaitReady(4.seconds)
          fiber  <- ff.awaitReady(4.seconds).uninterruptible.forkDaemon
          result <- Live.live(fiber.join.timeout(5.seconds))
          _      <- TestClock.adjust(4.seconds)
          _      <- fiber.await
        } yield assertTrue(result.contains(ProviderStatus.Ready))
      }
    }
  ) @@ timeout(1.minute) @@ sequential @@ Quiescence.aspect
}
