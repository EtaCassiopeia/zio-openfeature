package zio.openfeature

import java.lang.ref.WeakReference
import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  OpenFeatureAPI
}

/** A provider whose earlier `shutdown()` is still running is not installed under it when it comes back inside a new
  * chain: as for the provider itself, the swap waits or is refused, and one that succeeds serves a provider that is up.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object RewrappedProviderShutdownSpec extends ZIOSpecDefault {

  // Answers while it is up. Its shutdown() holds until `release`, then closes it.
  final private class Closing extends Gated(open = true) {
    val closing              = new CountDownLatch(1)
    val release              = new CountDownLatch(1)
    val closed               = new CountDownLatch(1)
    @volatile private var up = false

    override def initialize(ctx: OFEvaluationContext): Unit = up = true

    override def shutdown(): Unit = {
      closing.countDown()
      release.await(20, TimeUnit.SECONDS): Unit
      up = false
      closed.countDown()
    }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      if (up) ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
      else ProviderEvaluations.error[java.lang.Boolean](d, OFErrorCode.GENERAL, "closed")
  }

  // Its initialize() returns only once `gate` is opened, whatever its shutdown() does.
  final private class Stuck extends Gated() {
    override def shutdown(): Unit = shutdowns.incrementAndGet(): Unit
  }

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  // In an effect of its own, so that nothing but the returned reference is left to the test.
  private def installInChain(ff: FeatureFlagsLive): IO[Any, WeakReference[Closing]] =
    ZIO.suspendSucceed {
      val provider = new Closing
      provider.release.countDown()
      ff.setProvider(FeatureFlags.multiProvider(List(provider))).as(new WeakReference(provider))
    }

  // Swaps on each try: the record of a replaced provider is dropped by the first swap after its shutdown() has run.
  private def collected(ff: FeatureFlagsLive, reference: WeakReference[Closing]): UIO[Boolean] =
    (ff.setProvider(new Gated(open = true)).ignore *>
      ZIO.attemptBlocking { java.lang.System.gc(); reference.get() == null }.orDie)
      .delay(50.millis)
      .repeatUntil(identity)
      .timeout(10.seconds)
      .map(_.getOrElse(false))

  def spec = suite("RewrappedProviderShutdownSpec")(
    test("a swap back to a provider inside a new chain is not closed by the shutdown() of the old one") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Closing
      ZIO.scoped {
        for {
          ff      <- syncBuild(api, FeatureFlags.multiProvider(List(provider)), None, 10.seconds, owns = true)
          _       <- ZIO.addFinalizer(ZIO.succeed(provider.release.countDown()))
          _       <- ff.setProvider(new Gated(open = true))
          closing <- await(provider.closing)
          back    <- ff.setProvider(FeatureFlags.multiProvider(List(provider))).either
          _       <- ZIO.succeed(provider.release.countDown())
          closed  <- await(provider.closed)
          read    <- ff.boolean("flag", false).either
        } yield assertTrue(closing, closed, back.isLeft || read == Right(true))
      }
    },
    test("one provider in two live chains on two domains is accepted, and so is a swap of one of them") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Closing
      provider.release.countDown()
      ZIO.scoped {
        for {
          first <- syncBuild(api, FeatureFlags.multiProvider(List(provider)), Some("a"), 10.seconds)
          _     <- syncBuild(api, FeatureFlags.multiProvider(List(provider)), Some("b"), 10.seconds)
          swap  <- first.setProvider(FeatureFlags.multiProvider(List(provider))).either
        } yield assertTrue(swap.isRight)
      }
    },
    test("a member whose shutdown() has returned is installed while another member's still runs") {
      val api   = OpenFeatureAPI.createIsolated()
      val quick = new Closing
      val hung  = new Closing
      quick.release.countDown()
      ZIO.scoped {
        for {
          ff      <- syncBuild(api, FeatureFlags.multiProvider(List(quick, hung)), None, 10.seconds, owns = true)
          _       <- ZIO.addFinalizer(ZIO.succeed(hung.release.countDown()))
          _       <- ff.setProvider(new Gated(open = true))
          closing <- await(hung.closing)
          closed  <- await(quick.closed)
          back    <- ff.setProvider(FeatureFlags.multiProvider(List(quick))).either
          read    <- ff.boolean("flag", false).either
          held    <- ff.setProvider(FeatureFlags.multiProvider(List(hung))).either
        } yield assertTrue(closing, closed, back.isRight, read == Right(true), held.isLeft)
      }
    },
    test("a failed swap to a new chain around the serving provider rolls back to a provider that is up") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Closing
      provider.release.countDown()
      val failing = new Gated(failure = Some("boom"), open = true)
      ZIO.scoped {
        for {
          ff   <- syncBuild(api, FeatureFlags.multiProvider(List(provider)), None, 10.seconds, owns = true)
          swap <- ff.setProvider(FeatureFlags.multiProvider(List(provider, failing))).either
          read <- ff.boolean("flag", false).either
        } yield assertTrue(swap.isLeft, read == Right(true))
      }
    },
    test("a chain that already serves is not refused over a member it shares with a replaced chain") {
      val api     = OpenFeatureAPI.createIsolated()
      val shared  = new Gated(open = true)
      val serving = FeatureFlags.multiProvider(List(new Gated(open = true), shared))
      val stuck   = new Stuck
      ZIO.scoped {
        for {
          first <- syncBuild(
            api,
            FeatureFlags.multiProvider(List(new Gated(open = true), shared)),
            Some("a"),
            1.second,
            owns = true
          )
          second <- syncBuild(api, serving, Some("b"), 10.seconds)
          _      <- ZIO.addFinalizer(ZIO.succeed(stuck.gate.countDown()))
          swap   <- first.setProvider(stuck).either
          fresh  <- second.setProvider(FeatureFlags.multiProvider(List(shared))).either
          same   <- second.setProvider(serving).either
          third  <- syncBuild(api, serving, Some("c"), 10.seconds).either
        } yield assertTrue(swap.isLeft, fresh.isLeft, same.isRight, third.isRight)
      }
    },
    test("a fromAcquireAsync layer starts on a fallback whose earlier shutdown() still runs") {
      val provider                               = new Closing
      val acquire: RIO[Scope, FeatureProvider]   = ZIO.never
      val fallback: URIO[Scope, FeatureProvider] = ZIO.succeed(provider)
      val config                                 = FeatureFlagsConfig.default.withIsolatedApi
      ZIO.scoped {
        for {
          ff <- syncBuild(
            OpenFeatureAPI.createIsolated(),
            FeatureFlags.multiProvider(List(provider)),
            None,
            10.seconds,
            owns = true
          )
          _       <- ZIO.addFinalizer(ZIO.succeed(provider.release.countDown()))
          _       <- ff.setProvider(new Gated(open = true))
          closing <- await(provider.closing)
          layer   <- FeatureFlags.fromAcquireAsync(acquire, fallback, config).build.exit
          _       <- ZIO.succeed(provider.release.countDown())
        } yield assertTrue(closing, layer.isSuccess)
      }
    },
    test("a provider that was replaced in its chain and released is collected") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          ff        <- syncBuild(api, new Gated(open = true), None, 10.seconds, owns = true)
          reference <- installInChain(ff).mapError(e => new RuntimeException(e.toString))
          gone      <- collected(ff, reference)
        } yield assertTrue(gone)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
