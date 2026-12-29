package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.RollbackQueuedEventSpec.HeldErrorDetails
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  FeatureProvider,
  ImmutableContext,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderState,
  SdkPackageChild
}

/** A status a member reported before the chain was initialized again is superseded by that initialization, however late
  * the member's emitter delivers it.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderOldCycleEventSpec extends ZIOSpecDefault {

  private def chainOf(member: FeatureProvider): LongAwareMultiProvider =
    new LongAwareMultiProvider(List(member).asJava, MultiProviderStrategy.FirstMatch)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  // The chain reads the error's code before it applies the event, and `error` holds that read: the event is on its way.
  private def report(member: SdkPackageChild, error: HeldErrorDetails): Task[Unit] =
    ZIO.attemptBlocking(member.emit(OFProviderEvent.PROVIDER_ERROR, error).await())

  private def initialize(chain: LongAwareMultiProvider): Task[Unit] =
    ZIO.attemptBlocking(chain.initialize(new ImmutableContext()))

  // Whether the event was on its way before `between` ran, and the state it left.
  private def stateAfter(between: LongAwareMultiProvider => Unit): Task[(Boolean, ProviderState)] = {
    val member = new SdkPackageChild("member")
    val chain  = chainOf(member)
    val error  = new HeldErrorDetails("connection lost")
    ZIO.scoped {
      for {
        _       <- ZIO.addFinalizer(ZIO.succeed(error.release.countDown()))
        _       <- initialize(chain)
        sent    <- report(member, error).fork
        reached <- await(error.reached)
        _       <- ZIO.attemptBlocking(between(chain))
        _       <- initialize(chain)
        _       <- ZIO.succeed(error.release.countDown())
        _       <- sent.join
        state   <- ZIO.succeed(chain.getState)
      } yield (reached, state)
    }
  }

  def spec = suite("MultiProviderOldCycleEventSpec")(
    test("an ERROR reported before the chain is initialized again does not change its new state") {
      stateAfter(_ => ()).map(after => assertTrue(after == ((true, ProviderState.READY))))
    },
    test("an ERROR reported before a shutdown() does not change the state of the next initialization") {
      stateAfter(_.shutdown()).map(after => assertTrue(after == ((true, ProviderState.READY))))
    },
    test("an ERROR reported before a failed swap leaves the restored chain Ready") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new SdkPackageChild("member")
      val error  = new HeldErrorDetails("connection lost")
      ZIO.scoped {
        for {
          ff       <- syncBuild(api, chainOf(member), None, 10.seconds, owns = true)
          _        <- ZIO.addFinalizer(ZIO.succeed(error.release.countDown()))
          sent     <- report(member, error).fork
          reached  <- await(error.reached)
          swap     <- ff.setProvider(new Gated(failure = Some("cannot start"), open = true)).either
          restored <- ff.providerStatus
          _        <- ZIO.succeed(error.release.countDown())
          _        <- sent.join
          // No event tells that nothing came, so the good outcome settles for a bounded time.
          wrong <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(2.seconds)
        } yield assertTrue(reached, swap.isLeft, restored == ProviderStatus.Ready, wrong.isEmpty)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
