package zio.openfeature.extras

import java.util.concurrent.{CountDownLatch, TimeUnit}

import com.typesafe.config.ConfigFactory
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  Metadata,
  Value
}
import zio._
import zio.openfeature.{
  AcquireState,
  AcquireStatus,
  FeatureFlagRegistry,
  FeatureFlags,
  FeatureFlagsAdmin,
  FeatureFlagsConfig
}
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

import scala.annotation.tailrec

/** A provider that comes back inside a new wrapper, or a used chain, is not installed while the `shutdown()` of the old
  * one has yet to close it, whether it is swapped, built or acquired.
  */
object RewrappedWrapperShutdownSpec extends ZIOSpecDefault {

  // Answers `answer` while it is up. Its shutdown() holds until `release`, whatever interrupts arrive, then closes it.
  final private class Closing(answer: Boolean = true) extends FeatureProvider {
    val closing              = new CountDownLatch(1)
    val release              = new CountDownLatch(1)
    val closed               = new CountDownLatch(1)
    @volatile private var up = false

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "closing" }
    override def initialize(ctx: OFEvaluationContext): Unit = up = true

    override def shutdown(): Unit = {
      closing.countDown()
      hold()
      up = false
      closed.countDown()
    }

    @tailrec
    private def hold(): Unit = {
      val interrupted =
        try { release.await(20, TimeUnit.SECONDS); false }
        catch { case _: InterruptedException => true }
      if (interrupted) hold()
    }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      if (up) ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.valueOf(answer), "STATIC")
      else ProviderEvaluations.error[java.lang.Boolean](d, OFErrorCode.GENERAL, "closed")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  // Its initialize() holds until `gate`.
  final private class Hanging extends FeatureProvider {
    val gate = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "hanging" }
    override def initialize(ctx: OFEvaluationContext): Unit = gate.await(20, TimeUnit.SECONDS): Unit
    override def shutdown(): Unit                           = gate.countDown()

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  // One that shuts down at once.
  private def quick(answer: Boolean = true): Closing = {
    val provider = new Closing(answer)
    provider.release.countDown()
    provider
  }

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  // A provider signals `closed` inside its shutdown(), so the library may see that call return a little later.
  private def onceReturned[E, A](install: IO[E, A]): IO[E, A] =
    install.retry(Schedule.spaced(20.millis) && Schedule.recurs(250))

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  private def releasedAtEnd(provider: Closing): ZIO[Scope, Nothing, Unit] =
    ZIO.addFinalizer(ZIO.succeed(provider.release.countDown())).unit

  private def instance(provider: FeatureProvider, config: FeatureFlagsConfig = isolated) =
    FeatureFlags
      .fromProvider(provider, config)
      .build
      .map(env => (env.get[FeatureFlags], env.get[FeatureFlagsAdmin]))

  // Install `first`, swap away from it, and, while the shutdown() it leads to is held, swap to `again`, twice: then
  // once more after the shutdown() has returned.
  private def swapBack(provider: Closing, first: FeatureProvider, again: FeatureProvider) =
    ZIO.scoped {
      for {
        built <- instance(first)
        (ff, admin) = built
        _       <- releasedAtEnd(provider)
        _       <- admin.setProvider(quick())
        closing <- await(provider.closing)
        held    <- admin.setProvider(again).either
        _       <- ZIO.succeed(provider.release.countDown())
        closed  <- await(provider.closed)
        later   <- onceReturned(admin.setProvider(again)).either
        read    <- ff.boolean("flag", false).either
      } yield assertTrue(closing, held.isLeft, closed, later.isRight, read == Right(true))
    }

  private def settled(status: AcquireStatus): UIO[Option[Option[AcquireState]]] =
    status.changes.filter(_ != AcquireState.Constructing).runHead.timeout(10.seconds)

  private def acquiring(provider: FeatureProvider) =
    FeatureFlags
      .fromAcquireAsync(ZIO.succeed(provider), ZIO.succeed(quick(answer = false)), isolated)
      .build
      .map(env => (env.get[FeatureFlags], env.get[FeatureFlagsAdmin], env.get[AcquireStatus]))

  def spec = suite("RewrappedWrapperShutdownSpec")(
    test("a swap back inside a new CachingProvider waits for the old one's shutdown()") {
      val provider = new Closing
      swapBack(provider, CachingProvider(provider), CachingProvider(provider))
    },
    test("a swap back inside a new CircuitBreakerProvider waits for the old one's shutdown()") {
      val provider = new Closing
      swapBack(provider, CircuitBreakerProvider(provider), CircuitBreakerProvider(provider))
    },
    test("a swap back inside a new IntegerWideningLongProvider waits for the old one's shutdown()") {
      val provider = new Closing
      swapBack(provider, IntegerWideningLongProvider(provider), IntegerWideningLongProvider(provider))
    },
    test("a swap back to a used chain inside a new CachingProvider waits for the chain's shutdown()") {
      val provider = new Closing
      val chain    = FeatureFlags.multiProvider(List(provider))
      swapBack(provider, chain, CachingProvider(chain))
    },
    test("a registry client on a new CachingProvider is refused while the old shutdown() runs, and built after it") {
      val provider = new Closing
      ZIO.scoped {
        for {
          built <- instance(CachingProvider(provider))
          (_, admin) = built
          _       <- releasedAtEnd(provider)
          _       <- admin.setProvider(quick())
          closing <- await(provider.closing)
          env     <- FeatureFlagRegistry.fromProvider(CachingProvider(provider)).build
          registry = env.get[FeatureFlagRegistry]
          held   <- registry.getClient("d").either
          _      <- ZIO.succeed(provider.release.countDown())
          closed <- await(provider.closed)
          later  <- onceReturned(registry.getClient("d"))
          read   <- later.boolean("flag", false).either
        } yield assertTrue(closing, held.isLeft, closed, read == Right(true))
      }
    },
    test("a layer built again in a new chain is refused while the released one's shutdown() runs, and built after it") {
      val provider = new Closing
      def chain    = FeatureFlags.multiProvider(List(provider))
      ZIO.scoped {
        for {
          first   <- ZIO.scoped(instance(chain).unit).fork
          _       <- releasedAtEnd(provider)
          closing <- await(provider.closing)
          held    <- ZIO.scoped(instance(chain).unit).either
          _       <- ZIO.succeed(provider.release.countDown())
          closed  <- await(provider.closed)
          _       <- first.join
          read    <- ZIO.scoped(instance(chain).flatMap(_._1.boolean("flag", false).either))
        } yield assertTrue(closing, held.isLeft, closed, read == Right(true))
      }
    },
    test("fromAcquireAsync given a used chain goes Live only once the chain's shutdown() has returned") {
      val provider = new Closing
      val chain    = FeatureFlags.multiProvider(List(provider))
      ZIO.scoped {
        for {
          built <- instance(chain)
          (_, admin) = built
          _        <- releasedAtEnd(provider)
          _        <- admin.setProvider(quick())
          closing  <- await(provider.closing)
          acquired <- acquiring(chain)
          (ff, _, status) = acquired
          // Long enough for a switch that did not wait.
          _       <- ZIO.sleep(500.millis)
          waiting <- status.get
          _       <- ZIO.succeed(provider.release.countDown())
          closed  <- await(provider.closed)
          outcome <- settled(status)
          read    <- ff.boolean("flag", false).either
        } yield assertTrue(
          closing,
          waiting == AcquireState.Constructing,
          closed,
          outcome == Some(Some(AcquireState.Live)),
          read == Right(true)
        )
      }
    },
    test("a provider fromAcquireAsync served comes back in a new chain only once its shutdown() has returned") {
      val provider = new Closing
      ZIO.scoped {
        for {
          acquired <- acquiring(provider)
          (ff, admin, status) = acquired
          _       <- releasedAtEnd(provider)
          outcome <- settled(status)
          _       <- admin.setProvider(quick())
          closing <- await(provider.closing)
          held    <- admin.setProvider(FeatureFlags.multiProvider(List(provider))).either
          _       <- ZIO.succeed(provider.release.countDown())
          closed  <- await(provider.closed)
          later   <- onceReturned(admin.setProvider(FeatureFlags.multiProvider(List(provider)))).either
          read    <- ff.boolean("flag", false).either
        } yield assertTrue(
          outcome == Some(Some(AcquireState.Live)),
          closing,
          held.isLeft,
          closed,
          later.isRight,
          read == Right(true)
        )
      }
    },
    test("after a timed-out swap, only a provider with a shutdown() holds back a chain that shares it") {
      val provider = quick()
      val hocon    = HoconProvider.fromConfig(ConfigFactory.empty())
      val hanging  = new Hanging
      ZIO.scoped {
        for {
          built <- instance(
            FeatureFlags.multiProvider(List(provider, hocon)),
            isolated.withInitTimeout(1.second)
          )
          (ff, admin) = built
          _        <- ZIO.addFinalizer(ZIO.succeed(hanging.gate.countDown()))
          timedOut <- admin.setProvider(hanging).either
          held     <- admin.setProvider(FeatureFlags.multiProvider(List(provider))).either
          shared   <- admin.setProvider(FeatureFlags.multiProvider(List(quick(), hocon))).either
          _        <- ZIO.succeed(hanging.gate.countDown())
          closed   <- await(provider.closed)
          later    <- onceReturned(admin.setProvider(FeatureFlags.multiProvider(List(provider)))).either
          read     <- ff.boolean("flag", false).either
        } yield assertTrue(
          timedOut.isLeft,
          held.isLeft,
          shared.isRight,
          closed,
          later.isRight,
          read == Right(true)
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
