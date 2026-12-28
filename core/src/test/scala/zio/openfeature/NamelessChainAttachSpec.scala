package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{ManagedProvider, ProviderEvaluations}
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProviderAccess,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  ProviderStateAccess,
  SdkPackageChild
}
import dev.openfeature.sdk.exceptions.GeneralError
import dev.openfeature.sdk.multiprovider.MultiProvider
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.jdk.CollectionConverters._

/** A multi-provider chain has no metadata until it has initialized once. An event channel something else already holds
  * is handled for such a chain as it is for any other provider.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object NamelessChainAttachSpec extends ZIOSpecDefault {

  /** `initialize()` fails the first time and succeeds after that. Answers `true` for every boolean flag. */
  final private class UpOnSecondTry extends Counting(open = true) {
    override def initialize(ctx: OFEvaluationContext): Unit = {
      super.initialize(ctx)
      if (inits.get() == 1) throw new GeneralError("backend is down")
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
  }

  /** The first `initialize()` waits for `release`; later ones return at once. */
  final private class BlocksFirstInit extends Gated(open = true) {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val inits   = new AtomicInteger(0)

    override def initialize(ctx: OFEvaluationContext): Unit =
      if (inits.incrementAndGet() == 1) {
        entered.countDown()
        release.await(30, TimeUnit.SECONDS)
        ()
      }
  }

  /** `initialize()` fails while `down` is set. */
  final private class Switchable extends Gated(open = true) {
    val down = new AtomicBoolean(true)

    override def initialize(ctx: OFEvaluationContext): Unit =
      if (down.get()) throw new GeneralError("backend is down")
  }

  private val config = FeatureFlagsConfig.default.withIsolatedApi.withInitTimeout(5.seconds)

  private def buildOnce(provider: FeatureProvider): UIO[Either[Throwable, Unit]] =
    ZIO.scoped(FeatureFlags.fromProvider(provider, config).build.unit).either

  private def handBuilt(member: FeatureProvider): MultiProvider =
    new MultiProvider(List(member).asJava)

  // A chain that has a name before it has initialized.
  private def named(member: FeatureProvider): MultiProvider =
    new MultiProvider(List(member).asJava) {
      @scala.annotation.nowarn("msg=deprecated")
      override def getMetadata: Metadata = new Metadata { override def getName: String = "named" }
    }

  private def rebuilds(chain: FeatureProvider, inits: AtomicInteger): Task[TestResult] =
    for {
      first <- buildOnce(chain)
      // Held strongly: a collected wrapper would take its stale attachment with it and hide the refusal.
      wrapper = ManagedProvider.existing(chain)
      second <- buildOnce(chain)
    } yield assertTrue(first.isLeft, wrapper.isDefined, second == Right(()), inits.get() == 2)

  /** The user registers the chain, which fails to start; an instance is built on it, and its swap to another failing
    * provider rolls back to the chain once the chain's member is up.
    */
  private def rollsBackTo(make: FeatureProvider => FeatureProvider): Task[TestResult] = {
    val member = new Switchable
    val chain  = make(member)
    val api    = OpenFeatureAPI.createIsolated()
    ZIO.scoped {
      for {
        _      <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
        _      <- ZIO.attemptBlocking(api.setProvider("d", chain))
        failed <- ZIO
          .succeed(ProviderStateAccess.stateReader(api, "d", chain).map(read => read()))
          .repeatUntil(_.contains(ProviderState.ERROR))
          .timeout(5.seconds)
        ff     <- asyncBuild(api, chain, "d", 10.seconds)
        error  <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(5.seconds)
        _      <- ZIO.succeed(member.down.set(false))
        swap   <- ff.setProvider(new Gated(Some("boom"), open = true)).either
        status <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Ready).timeout(5.seconds)
        bound  <- ZIO.succeed(api.getProvider("d") eq chain)
      } yield assertTrue(failed.isDefined, error.isDefined, swap.isLeft, status.isDefined, bound)
    }
  }

  /** A binding that fails with a `NullPointerException` of the provider's own: whether it came out as it was, and how
    * often the channel was reclaimed.
    */
  private def bindFailingWith(npe: NullPointerException, provider: FeatureProvider): (Boolean, Int) = {
    val reclaims = new AtomicInteger(0)
    val thrown   =
      try {
        ProviderStateAccess
          .bindReclaiming(OpenFeatureAPI.createIsolated(), "d", provider, () => reclaims.incrementAndGet(): Unit)
        false
      } catch { case e: Throwable => e eq npe }
    (thrown, reclaims.get())
  }

  def spec = suite("NamelessChainAttachSpec")(
    test("another NullPointerException from a provider with no metadata yet, whose channel is free, is not reclaimed") {
      val npe      = new NullPointerException("the provider's own")
      val provider = new SdkPackageChild("nameless") {
        override def getMetadata: Metadata     = null
        override def isDomainScoped(): Boolean = throw npe
      }
      assertTrue(bindFailingWith(npe, provider) == ((true, 0)))
    },
    test("another NullPointerException from a named provider whose channel is taken is not reclaimed") {
      val npe      = new NullPointerException("the provider's own")
      val provider = new SdkPackageChild("named") {
        override def isDomainScoped(): Boolean = throw npe
      }
      EventProviderAccess.attach(provider, (_, _) => ())
      val outcome = bindFailingWith(npe, provider)
      val held    = EventProviderAccess.attached(provider)
      assertTrue(outcome == ((true, 0)), held)
    },
    test("a nested chain listed twice does not fail the chain") {
      val nested = FeatureFlags.multiProvider(List[FeatureProvider](new Gated(open = true)))
      val outer  = FeatureFlags.multiProvider(List(nested, nested))
      ZIO
        .scoped(syncBuild(OpenFeatureAPI.createIsolated(), outer, None, 5.seconds, owns = true).unit)
        .either
        .map(built => assertTrue(built == Right(())))
    },
    test("a chain whose first build failed can be built again") {
      val member = new UpOnSecondTry
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      for {
        first <- buildOnce(chain)
        // Held strongly: a collected wrapper would take its stale attachment with it and hide the refusal.
        wrapper = ManagedProvider.existing(chain)
        second <- buildOnce(chain)
      } yield assertTrue(first.isLeft, wrapper.isDefined, second == Right(()), member.inits.get() == 2)
    },
    test("a hand-built MultiProvider whose first build failed can be built again") {
      val member = new UpOnSecondTry
      rebuilds(handBuilt(member), member.inits)
    },
    test("a chain built again is Ready, named multiprovider, and serves its member's value") {
      val member = new UpOnSecondTry
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      for {
        first <- buildOnce(chain)
        wrapper = ManagedProvider.existing(chain)
        seen <- ZIO.scoped {
          for {
            env <- FeatureFlags.fromProvider(chain, config).build
            ff = env.get[FeatureFlags]
            name   <- ff.providerMetadata.map(_.name).repeatUntil(_ == "multiprovider").timeout(5.seconds)
            status <- ff.providerStatus
            value  <- ff.boolean("flag", false)
          } yield (status, name, value)
        }
      } yield assertTrue(
        first.isLeft,
        wrapper.isDefined,
        seen._1 == ProviderStatus.Ready,
        seen._2 == Some("multiprovider"),
        seen._3,
        member.inits.get() == 2
      )
    },
    test("on a shared API, a failed chain replaced by another failure can be built in another domain") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new UpOnSecondTry
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      ZIO.scoped {
        for {
          _     <- syncBuild(api, new Gated(open = true), None, 5.seconds, owns = true)
          first <- ZIO.scoped(syncBuild(api, chain, Some("d1"), 5.seconds).unit).either
          wrapper = ManagedProvider.existing(chain)
          replaced <- ZIO
            .scoped(syncBuild(api, new Gated(Some("boom"), open = true), Some("d1"), 5.seconds).unit)
            .either
          again <- ZIO.scoped(syncBuild(api, chain, Some("d2"), 5.seconds).unit).either
        } yield assertTrue(
          first.isLeft,
          wrapper.isDefined,
          replaced.isLeft,
          again == Right(()),
          member.inits.get() == 2
        )
      }
    },
    test("a nested chain still initializing on another API does not fail the outer chain") {
      val member = new BlocksFirstInit
      val nested = FeatureFlags.multiProvider(List[FeatureProvider](member))
      val outer  = FeatureFlags.multiProvider(List(nested))
      val other  = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          _ <- ZIO.addFinalizer(
            ZIO.succeed(member.release.countDown()) *> ZIO.attemptBlocking(other.shutdown()).ignore
          )
          _       <- ZIO.attemptBlocking(other.setProvider(nested))
          entered <- ZIO.attemptBlocking(member.entered.await(5, TimeUnit.SECONDS))
          built   <- ZIO
            .scoped(syncBuild(OpenFeatureAPI.createIsolated(), outer, None, 5.seconds, owns = true).unit)
            .either
        } yield assertTrue(entered, built == Right(()), member.inits.get() == 2)
      }
    },
    test("a build on a chain registered with another API is refused with an IllegalStateException") {
      val chain = FeatureFlags.multiProvider(List[FeatureProvider](new Gated(Some("down"), open = true)))
      val other = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.attemptBlocking(other.shutdown()).ignore)
          _     <- ZIO.attemptBlocking(other.setProvider(chain))
          built <- buildOnce(chain)
        } yield assertTrue(built.left.exists(_.isInstanceOf[IllegalStateException]))
      }
    },
    test("a failed swap rolls back to a chain the user registered") {
      rollsBackTo(member => FeatureFlags.multiProvider(List(member)))
    },
    test("a failed swap rolls back to a hand-built MultiProvider the user registered") {
      rollsBackTo(member => handBuilt(member))
    },
    test("a failed swap rolls back to a named chain the user registered") {
      rollsBackTo(member => named(member))
    },
    test("a chain that has never initialized and holds an attachment reads as attached") {
      val chain = FeatureFlags.multiProvider(List[FeatureProvider](new Gated(open = true)))
      ZIO
        .attempt {
          EventProviderAccess.attach(chain, (_, _) => ())
          EventProviderAccess.attached(chain)
        }
        .map(attached => assertTrue(attached))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
