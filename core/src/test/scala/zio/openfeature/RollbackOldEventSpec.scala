package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import dev.openfeature.sdk.{OpenFeatureAPI, ProviderEvent => OFProviderEvent, ProviderEventDetails, SdkPackageChild}

/** A status a provider reported before a failed swap is superseded by the rollback's initialization of it, however late
  * the provider's emitter delivers it. One no initialization followed, or reported from that call on, counts.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object RollbackOldEventSpec extends ZIOSpecDefault {

  // The wrapper reads the message before it enqueues the event, and this holds that read: the event is on its way.
  final private[openfeature] class HeldMessage extends ProviderEventDetails(ProviderEventDetails.builder()) {
    val reached                     = new CountDownLatch(1)
    val release                     = new CountDownLatch(1)
    private val armed               = new AtomicBoolean(true)
    override def getMessage: String = {
      if (armed.compareAndSet(true, false)) {
        reached.countDown()
        release.await(10, TimeUnit.SECONDS)
      }
      "connection lost"
    }
  }

  private def await(latch: CountDownLatch): Task[Boolean] = ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS))

  private def failingSwap(ff: FeatureFlagsLive) =
    ff.setProvider(new Gated(failure = Some("cannot start"), open = true)).either

  def spec = suite("RollbackOldEventSpec")(
    test("an ERROR reported before a failed swap leaves the restored provider Ready") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new SdkPackageChild("previous")
      val error    = new HeldMessage
      ZIO.scoped {
        for {
          ff       <- syncBuild(api, provider, None, 10.seconds, owns = true)
          _        <- ZIO.addFinalizer(ZIO.succeed(error.release.countDown()))
          sent     <- ZIO.attemptBlocking(provider.emit(OFProviderEvent.PROVIDER_ERROR, error).await()).fork
          reached  <- await(error.reached)
          swap     <- failingSwap(ff)
          restored <- ff.providerStatus
          _        <- ZIO.succeed(error.release.countDown())
          _        <- sent.join
          // No event tells that nothing came, so the good outcome settles for a bounded time.
          wrong <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(2.seconds)
        } yield assertTrue(reached, swap.isLeft, restored == ProviderStatus.Ready, wrong.isEmpty)
      }
    },
    test("an ERROR reported before a failed swap counts when the rollback runs no initialize()") {
      val api      = OpenFeatureAPI.createIsolated()
      val inits    = new AtomicInteger(0)
      val provider = new SdkPackageChild("shared", onInitialize = () => { inits.incrementAndGet(); () })
      val error    = new HeldMessage
      ZIO.scoped {
        for {
          ff      <- syncBuild(api, provider, None, 10.seconds, owns = true)
          _       <- syncBuild(api, provider, Some("other"), 10.seconds)
          _       <- ZIO.addFinalizer(ZIO.succeed(error.release.countDown()))
          sent    <- ZIO.attemptBlocking(provider.emit(OFProviderEvent.PROVIDER_ERROR, error).await()).fork
          reached <- await(error.reached)
          swap    <- failingSwap(ff)
          _       <- ZIO.succeed(error.release.countDown())
          _       <- sent.join
          status  <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(10.seconds)
        } yield assertTrue(reached, swap.isLeft, inits.get() == 1, status == Some(ProviderStatus.Error))
      }
    },
    test("an ERROR reported inside the rollback's initialize() counts, however late it is delivered") {
      val api                       = OpenFeatureAPI.createIsolated()
      val inits                     = new AtomicInteger(0)
      val error                     = new HeldMessage
      var provider: SdkPackageChild = null
      provider = new SdkPackageChild(
        "previous",
        // Not awaited: the delivery is held.
        onInitialize =
          () => if (inits.incrementAndGet() == 2) { provider.emit(OFProviderEvent.PROVIDER_ERROR, error); () }
      )
      ZIO.scoped {
        for {
          ff       <- syncBuild(api, provider, None, 10.seconds, owns = true)
          _        <- ZIO.addFinalizer(ZIO.succeed(error.release.countDown()))
          swap     <- failingSwap(ff)
          reached  <- await(error.reached)
          restored <- ff.providerStatus
          _        <- ZIO.succeed(error.release.countDown())
          status   <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(10.seconds)
        } yield assertTrue(
          reached,
          swap.isLeft,
          inits.get() == 2,
          restored == ProviderStatus.Ready,
          status == Some(ProviderStatus.Error)
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
