package zio.openfeature.extras

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import zio._
import zio.test._

/** `shutdown()` reaches the delegate when the calling thread is interrupted, as the SDK's shutdown threads are once its
  * time limit has passed, and leaves the thread's interrupt flag set.
  */
object CachingInterruptedShutdownSpec extends ZIOSpecDefault {

  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    val shutdowns = new AtomicInteger(0)

    override def shutdown(): Unit = {
      val _ = shutdowns.incrementAndGet()
    }
  }

  private def interruptedShutdown = {
    val delegate = new Delegate
    val cache    = CachingProvider(delegate)
    ZIO.attemptBlocking {
      val flagKept = new AtomicBoolean(false)
      val thread   = new Thread(() => {
        Thread.currentThread().interrupt()
        try cache.shutdown()
        catch { case _: Throwable => () }
        flagKept.set(Thread.currentThread().isInterrupted)
      })
      thread.setDaemon(true)
      thread.start()
      thread.join(10000)
      (!thread.isAlive, delegate.shutdowns.get(), flagKept.get())
    }
  }

  def spec = suite("CachingInterruptedShutdownSpec")(
    test("shutdown() on an interrupted thread shuts the delegate down") {
      interruptedShutdown.map { case (ended, shutdowns, _) => assertTrue(ended, shutdowns == 1) }
    },
    test("shutdown() on an interrupted thread keeps the interrupt flag") {
      interruptedShutdown.map { case (ended, _, flagKept) => assertTrue(ended, flagKept) }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
