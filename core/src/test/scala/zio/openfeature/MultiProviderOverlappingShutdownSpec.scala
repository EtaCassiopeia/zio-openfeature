package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{FeatureProvider, ImmutableContext, SdkPackageChild}

/** Every `shutdown()` of a chain returns once every member's `shutdown()` has returned, also one that finds another
  * call already shutting the members down.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderOverlappingShutdownSpec extends ZIOSpecDefault {

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  // It has returned from the call it runs, or waits in it.
  private def returnedOrWaiting(thread: Thread): UIO[Boolean] =
    ZIO
      .succeed(thread.getState)
      .repeatUntil(s => s != Thread.State.NEW && s != Thread.State.RUNNABLE)
      .timeout(10.seconds)
      .map(_.isDefined)

  def spec = suite("MultiProviderOverlappingShutdownSpec")(
    test("a second shutdown() does not return while a member is still shutting down") {
      val entered       = new CountDownLatch(1)
      val release       = new CountDownLatch(1)
      val memberDown    = new AtomicBoolean(false)
      val returnedEarly = new AtomicBoolean(false)
      val member        = new SdkPackageChild(
        "member",
        onShutdown = () => { entered.countDown(); release.await(); memberDown.set(true) }
      )
      val chain =
        new LongAwareMultiProvider(List[FeatureProvider](member).asJava, MultiProviderStrategy.FirstMatch)
      val second = new Thread(() => { chain.shutdown(); returnedEarly.set(!memberDown.get()) })
      ZIO.scoped {
        for {
          _       <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          _       <- ZIO.attemptBlocking(chain.initialize(new ImmutableContext()))
          first   <- ZIO.attemptBlocking(chain.shutdown()).fork
          reached <- await(entered)
          _       <- ZIO.succeed(second.start())
          settled <- returnedOrWaiting(second)
          _       <- ZIO.succeed(release.countDown())
          _       <- first.join
          _       <- ZIO.attemptBlocking(second.join(10000))
        } yield assertTrue(reached, settled, !second.isAlive, !returnedEarly.get())
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
