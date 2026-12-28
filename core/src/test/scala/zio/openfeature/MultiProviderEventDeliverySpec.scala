package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  SdkPackageChild
}

/** What a chain re-emits reaches its owner in the order the chain's status changed, and not after the `shutdown()` or
  * the next `initialize()` that ended the cycle it belongs to has returned.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderEventDeliverySpec extends ZIOSpecDefault {

  private def chainOf(member: FeatureProvider): LongAwareMultiProvider =
    new LongAwareMultiProvider(List(member).asJava, MultiProviderStrategy.FirstMatch)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  private def within(limit: Duration)(condition: => Boolean): UIO[Boolean] =
    ZIO.succeed(condition).repeatUntil(identity).timeout(limit).map(_.isDefined)

  private def send(member: SdkPackageChild, event: OFProviderEvent): Task[Unit] =
    ZIO.attemptBlocking(member.emit(event, ProviderEventDetails.builder().build()).await())

  /** Whether the chain's owner received a status change after `ends`, which ends the cycle it was reported in, had
    * returned. The owner's callback is held until `ends` has returned, or for a second if it waits for the delivery.
    */
  private def receivedAfter(ends: LongAwareMultiProvider => Unit): Task[Option[Boolean]] = {
    val member   = new SdkPackageChild("member")
    val chain    = chainOf(member)
    val held     = new CountDownLatch(1)
    val release  = new CountDownLatch(1)
    val returned = new AtomicBoolean(false)
    val late     = new AtomicReference[Option[Boolean]](None)
    ZIO.scoped {
      for {
        _ <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
        _ <- ZIO.attemptBlocking {
          EventProviderAccess.attach(
            chain,
            (_, _) => {
              held.countDown()
              release.await(10, TimeUnit.SECONDS)
              late.set(Some(returned.get()))
            }
          )
          chain.initialize(new ImmutableContext())
        }
        _     <- send(member, OFProviderEvent.PROVIDER_STALE).fork
        _     <- await(held)
        ended <- ZIO.attemptBlocking { ends(chain); returned.set(true) }.fork
        _     <- within(1.second)(returned.get())
        _     <- ZIO.succeed(release.countDown())
        _     <- within(10.seconds)(late.get().isDefined)
        _     <- ended.join
      } yield late.get()
    }
  }

  def spec = suite("MultiProviderEventDeliverySpec")(
    test("two status changes reach the owner in the order the chain made them") {
      val member   = new SdkPackageChild("member")
      val chain    = chainOf(member)
      val first    = new AtomicBoolean(true)
      val held     = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val received = new ConcurrentLinkedQueue[OFProviderEvent]()
      ZIO.scoped {
        for {
          _ <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          _ <- ZIO.attemptBlocking {
            EventProviderAccess.attach(
              chain,
              (event, _) => {
                if (first.compareAndSet(true, false)) {
                  held.countDown()
                  release.await(10, TimeUnit.SECONDS)
                }
                received.add(event)
                ()
              }
            )
            chain.initialize(new ImmutableContext())
          }
          error   <- send(member, OFProviderEvent.PROVIDER_ERROR).fork
          reached <- await(held)
          ready   <- send(member, OFProviderEvent.PROVIDER_READY).fork
          // An ordered chain keeps the READY behind the ERROR, so there this waits its second out.
          _   <- within(1.second)(received.contains(OFProviderEvent.PROVIDER_READY))
          _   <- ZIO.succeed(release.countDown())
          _   <- error.join *> ready.join
          all <- within(10.seconds)(received.size == 2)
        } yield assertTrue(
          reached,
          all,
          received.asScala.toList == List(OFProviderEvent.PROVIDER_ERROR, OFProviderEvent.PROVIDER_READY)
        )
      }
    },
    test("a status change is not delivered after the chain's next initialize() has returned") {
      receivedAfter(_.initialize(new ImmutableContext())).map(late => assertTrue(late == Some(false)))
    },
    test("a status change is not delivered after the chain's shutdown() has returned") {
      receivedAfter(_.shutdown()).map(late => assertTrue(late == Some(false)))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
