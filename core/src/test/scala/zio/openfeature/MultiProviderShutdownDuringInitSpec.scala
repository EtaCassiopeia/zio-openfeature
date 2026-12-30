package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  SdkPackageChild
}

/** A chain whose `shutdown()` ran while its `initialize()` was still running ends as a chain that is shut down: it does
  * not report READY, is not served, and holds none of its members' event channels.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderShutdownDuringInitSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("shutdown-during-init")

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    recording.chain(members: _*)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  // Whether the overtaken call returns or throws is left open.
  private def initialize(chain: FeatureProvider): UIO[Either[Throwable, Unit]] =
    ZIO.attemptBlocking(chain.initialize(new ImmutableContext())).either

  private def canAttach(member: FeatureProvider): Boolean =
    scala.util.Try(EventProviderAccess.attach(member, (_, _) => ())).isSuccess

  def spec = suite("MultiProviderShutdownDuringInitSpec")(
    test("a chain shut down while a member initializes does not end READY") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = new SdkPackageChild("member", onInitialize = () => { entered.countDown(); answer.await() })
      val chain   = chainOf(member)
      ZIO.scoped {
        for {
          _       <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
          init    <- initialize(chain).fork
          reached <- await(entered)
          _       <- ZIO.attemptBlocking(chain.shutdown())
          _       <- ZIO.succeed(answer.countDown())
          _       <- init.join
        } yield assertTrue(reached, chain.getState == ProviderState.NOT_READY)
      }
    },
    test("a build retried after its init timeout is not served a chain whose member is shut down") {
      val api = OpenFeatureAPI.createIsolated()
      // Its initialize() returns normally once shutdown() has been called.
      val slow  = new Counting()
      val chain = FeatureFlags.multiProvider(List(slow))
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed(slow.gate.countDown()))
          first <- ZIO.scoped(syncBuild(api, chain, Some("retried"), 300.millis)).either
          // The first build's initialize() has ended: the SDK has written the slot's state.
          _ <- ZIO
            .succeed(api.getClient("retried").getProviderState)
            .repeatUntil(_ != ProviderState.NOT_READY)
            .timeout(10.seconds)
          second <- ZIO.scoped(syncBuild(api, chain, Some("retried"), 10.seconds).flatMap(_.providerStatus)).either
        } yield assertTrue(
          first.isLeft,
          slow.shutdowns.get() >= 1,
          // Refused, or initialized again.
          second.isLeft || slow.inits.get() == 2
        )
      }
    },
    test("a chain shut down while it attaches its members releases every one of them") {
      val armed  = new AtomicBoolean(false)
      val parked = new CountDownLatch(1)
      val resume = new CountDownLatch(1)
      // Something else holds its channel, so the SDK reads its name to word the refusal: the attach loop stops there.
      val taken = new SdkPackageChild("taken") {
        override def getMetadata: Metadata = {
          if (armed.compareAndSet(true, false)) {
            parked.countDown()
            resume.await(10, TimeUnit.SECONDS)
          }
          super.getMetadata
        }
      }
      val next = new SdkPackageChild("next")
      // Not recorded: the model has no channel that something else holds.
      val chain =
        new LongAwareMultiProvider(List[FeatureProvider](taken, next).asJava, MultiProviderStrategy.FirstMatch)
      EventProviderAccess.attach(taken, (_, _) => ())
      armed.set(true)
      ZIO.scoped {
        for {
          _       <- ZIO.addFinalizer(ZIO.succeed(resume.countDown()))
          init    <- initialize(chain).fork
          reached <- await(parked)
          _       <- ZIO.attemptBlocking(chain.shutdown())
          _       <- ZIO.succeed(resume.countDown())
          _       <- init.join
        } yield assertTrue(reached, canAttach(next))
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
