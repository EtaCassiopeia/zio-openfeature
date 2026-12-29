package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  FeatureProvider,
  ImmutableContext,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  SdkPackageChild
}

/** What a member reports once its own `initialize()` has returned counts in the chain's status, also when another
  * member is still initializing.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderEventDuringInitSpec extends ZIOSpecDefault {

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  /** The chain's state once it has initialized, after a member that was up sent `event` while another was not. */
  private def stateAfter(event: OFProviderEvent, details: ProviderEventDetails): Task[ProviderState] = {
    val startedOn = new AtomicReference[Thread](null)
    val started   = new CountDownLatch(1)
    val entered   = new CountDownLatch(1)
    val answer    = new CountDownLatch(1)
    val up        =
      new SdkPackageChild("up", onInitialize = () => { startedOn.set(Thread.currentThread()); started.countDown() })
    val slow  = new SdkPackageChild("slow", onInitialize = () => { entered.countDown(); answer.await() })
    val chain =
      new LongAwareMultiProvider(List[FeatureProvider](up, slow).asJava, MultiProviderStrategy.FirstMatch)
    ZIO.scoped {
      for {
        _    <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
        init <- ZIO.attemptBlocking(chain.initialize(new ImmutableContext())).fork
        _    <- await(started) *> await(entered)
        // Its thread waits for work, or in the slow member's initialize(): `up`'s own call has returned.
        _     <- ZIO.succeed(startedOn.get().getState).repeatUntil(_ == Thread.State.WAITING).timeout(10.seconds)
        _     <- ZIO.attemptBlocking(up.emit(event, details).await())
        _     <- ZIO.succeed(answer.countDown())
        _     <- init.join
        state <- ZIO.succeed(chain.getState)
      } yield state
    }
  }

  def spec = suite("MultiProviderEventDuringInitSpec")(
    test("a STALE from a member that is up is not lost while another member initializes") {
      stateAfter(OFProviderEvent.PROVIDER_STALE, ProviderEventDetails.builder().build())
        .map(state => assertTrue(state == ProviderState.STALE))
    },
    test("an ERROR from a member that is up is not lost while another member initializes") {
      stateAfter(OFProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build())
        .map(state => assertTrue(state == ProviderState.ERROR))
    },
    test("a FATAL from a member that is up is not lost while another member initializes") {
      stateAfter(
        OFProviderEvent.PROVIDER_ERROR,
        ProviderEventDetails.builder().errorCode(OFErrorCode.PROVIDER_FATAL).build()
      ).map(state => assertTrue(state == ProviderState.FATAL))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
