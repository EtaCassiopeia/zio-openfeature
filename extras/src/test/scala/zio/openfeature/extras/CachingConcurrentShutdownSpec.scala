package zio.openfeature.extras

import java.util.concurrent.{CountDownLatch, TimeUnit}
import zio._
import zio.test._

/** No `shutdown()` call returns before the delegate's shutdown has ended, whichever caller started it. A scope
  * finalizer closes the resources the delegate uses as soon as its own call returns.
  */
object CachingConcurrentShutdownSpec extends ZIOSpecDefault {

  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    val stopping = new CountDownLatch(1)
    val release  = new CountDownLatch(1)

    override def shutdown(): Unit = {
      stopping.countDown()
      val _ = release.await(10, TimeUnit.SECONDS)
    }
  }

  private def shutdownOnThread(cache: CachingProvider): CountDownLatch = {
    val returned = new CountDownLatch(1)
    val thread   = new Thread(() =>
      try cache.shutdown()
      finally returned.countDown()
    )
    thread.setDaemon(true)
    thread.start()
    returned
  }

  def spec = suite("CachingConcurrentShutdownSpec")(
    test("a second shutdown() waits for the one that is shutting the delegate down") {
      val delegate = new Delegate
      val cache    = CachingProvider(delegate)
      ZIO
        .attemptBlocking {
          val first   = shutdownOnThread(cache)
          val started = delegate.stopping.await(5, TimeUnit.SECONDS)
          val second  = shutdownOnThread(cache)
          val early   = second.await(1, TimeUnit.SECONDS)
          delegate.release.countDown()
          val firstDone  = first.await(5, TimeUnit.SECONDS)
          val secondDone = second.await(5, TimeUnit.SECONDS)
          assertTrue(started, !early, firstDone, secondDone)
        }
        .ensuring(ZIO.succeed(delegate.release.countDown()))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
