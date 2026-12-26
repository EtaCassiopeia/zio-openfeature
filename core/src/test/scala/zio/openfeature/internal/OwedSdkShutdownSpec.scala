package zio.openfeature.internal

import zio._
import zio.openfeature.EvictedInitBuildSpec.Gated
import zio.test._

import dev.openfeature.sdk.NoOpProvider
import java.util.concurrent.{CompletableFuture, CountDownLatch, TimeUnit}

/** The shutdown the SDK owes a wrapper once a registration replaced it in a slot no other slot held it in: the mark
  * clears on the next `shutdown()` the wrapper receives, a call that finds it already shut down included, when the
  * replacing call fails, since the SDK then skips the shutdown, or when the binding that set it is withdrawn. The
  * library's own shutdown of the wrapper leaves it.
  */
object OwedSdkShutdownSpec extends ZIOSpecDefault {

  private def wrapper(): ManagedProvider = {
    val g = new Gated("owed", fails = false); g.gate.countDown(); ManagedProvider(g)
  }

  def spec = suite("OwedSdkShutdownSpec")(
    test("a shared replacement is undecided while its call runs, then for the window after it returns, then not") {
      val w    = wrapper()
      val call = new CompletableFuture[Unit]()
      w.noteSharedReplacement(call)
      val running = w.sdkShutDownUndecided(1.second)
      call.complete(())
      val justReturned = w.sdkShutDownUndecided(1.second)
      val past         = w.sdkShutDownUndecided(Duration.Zero)
      assertTrue(running, justReturned, !past)
    },
    test("a shared replacement whose call fails, or whose binding is withdrawn, is not undecided") {
      val w         = wrapper()
      val failing   = new CompletableFuture[Unit]()
      val withdrawn = new CompletableFuture[Unit]()
      w.noteSharedReplacement(failing)
      w.noteSharedReplacement(withdrawn)
      failing.completeExceptionally(new RuntimeException("boom"))
      w.withdrawSharedReplacement(withdrawn)
      val already = new CompletableFuture[Unit]()
      already.completeExceptionally(new RuntimeException("before"))
      w.noteSharedReplacement(already)
      assertTrue(!w.sdkShutDownUndecided(1.minute))
    },
    test("no shutdown() clears a shared replacement: another decision may still be pending; only the window ends it") {
      val w    = wrapper()
      val call = new CompletableFuture[Unit]()
      w.noteSharedReplacement(call)
      w.shutDownByLibrary()
      val afterLibrary = w.sdkShutDownUndecided(1.minute)
      w.shutdown()
      val afterSdk = w.sdkShutDownUndecided(1.minute)
      call.complete(())
      assertTrue(afterLibrary, afterSdk, !w.sdkShutDownUndecided(Duration.Zero))
    },
    test("a shared replacement whose binding reused a registration is decided at once, so its window ends") {
      val w    = wrapper()
      val call = new CompletableFuture[Unit]()
      w.noteSharedReplacement(call)
      val pending = w.sdkShutDownUndecided(Duration.Zero)
      w.sharedReplacementDecided(call)
      assertTrue(pending, !w.sdkShutDownUndecided(Duration.Zero), w.sdkShutDownUndecided(1.minute))
    },
    test("the next shutdown() clears it, including one that finds the wrapper already shut down") {
      val w = wrapper()
      w.shutdown()
      w.oweSdkShutDown(new CompletableFuture[Unit]())
      val owed = w.sdkShutDownOwed
      w.shutdown()
      assertTrue(owed, !w.sdkShutDownOwed)
    },
    test("the library's own shutdown ends the cycle and leaves it owed") {
      val w = wrapper()
      w.oweSdkShutDown(new CompletableFuture[Unit]())
      w.shutDownByLibrary()
      val owedAfterLibrary = w.sdkShutDownOwed
      w.shutdown()
      assertTrue(owedAfterLibrary, w.shutDownInCycle, !w.sdkShutDownOwed)
    },
    test("the replacing call failing clears it; returning normally does not") {
      val w        = wrapper()
      val failing  = new CompletableFuture[Unit]()
      val returned = new CompletableFuture[Unit]()
      w.oweSdkShutDown(failing)
      w.oweSdkShutDown(returned)
      failing.completeExceptionally(new RuntimeException("boom"))
      val afterFailure = w.sdkShutDownOwed
      returned.complete(())
      assertTrue(afterFailure, w.sdkShutDownOwed)
    },
    test("it stays owed until the SDK's shutdown() has returned") {
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val w       = ManagedProvider(new NoOpProvider {
        override def shutdown(): Unit = { entered.countDown(); release.await(10, TimeUnit.SECONDS): Unit }
      })
      w.oweSdkShutDown(new CompletableFuture[Unit]())
      val sdk = new Thread(() => w.shutdown())
      sdk.start()
      entered.await(10, TimeUnit.SECONDS)
      val during = w.sdkShutDownOwed
      release.countDown()
      sdk.join(10000)
      assertTrue(during, !w.sdkShutDownOwed)
    },
    test("a reader woken by the replacing call's failure finds nothing owed") {
      val w    = wrapper()
      val call = new CompletableFuture[Unit]()
      w.oweSdkShutDown(call)
      // A dependent added later runs first, as a swap awaiting the call does, before the mark's own cleanup.
      val seen = new CompletableFuture[Boolean]()
      call.whenComplete((_, _) => seen.complete(w.sdkShutDownOwed): Unit)
      call.completeExceptionally(new RuntimeException("init failed"))
      assertTrue(!seen.get(), !w.sdkShutDownOwed)
    },
    test("nothing is owed behind a call that already failed") {
      val w      = wrapper()
      val failed = new CompletableFuture[Unit]()
      failed.completeExceptionally(new RuntimeException("boom"))
      w.oweSdkShutDown(failed)
      assertTrue(!w.sdkShutDownOwed)
    },
    test("withdrawing the binding's entry clears it") {
      val w    = wrapper()
      val call = new CompletableFuture[Unit]()
      w.oweSdkShutDown(call)
      w.withdrawSdkShutDown(call)
      assertTrue(!w.sdkShutDownOwed)
    },
    test("the wait ends when the shutdown arrives, and at the bound otherwise") {
      val cleared = wrapper()
      val pending = wrapper()
      cleared.oweSdkShutDown(new CompletableFuture[Unit]())
      pending.oweSdkShutDown(new CompletableFuture[Unit]())
      for {
        waiting <- cleared.awaitSdkShutDownOwed(30.seconds).fork
        _       <- ZIO.succeed(cleared.shutdown())
        _       <- waiting.join.timeoutFail("the wait did not end")(10.seconds)
        bounded <- pending.awaitSdkShutDownOwed(200.millis).timed.map(_._1)
      } yield assertTrue(!cleared.sdkShutDownOwed, pending.sdkShutDownOwed, bounded < 10.seconds)
    } @@ TestAspect.withLiveClock,
    test("a wrapper no slot holds reads as queued while it is owed, and not once the SDK's shutdown has run") {
      val api = dev.openfeature.sdk.OpenFeatureAPI.createIsolated()
      val w   = wrapper()
      val raw = new Gated("raw", fails = false)
      w.oweSdkShutDown(new CompletableFuture[Unit]())
      val owed = (
        ApiInstances.shutdownQueued(api, w),
        ProviderRegistration.unheldWithShutdownQueued(api, w, null).isDefined,
        ProviderRegistration.unheldWithShutdownQueued(api, w, null, untilSdkShutdown = false).isDefined
      )
      w.shutdown()
      val cleared = (ApiInstances.shutdownQueued(api, w), ProviderRegistration.unheldWithShutdownQueued(api, w, null))
      assertTrue(
        owed == (true, true, false),
        cleared == (false, None),
        !ApiInstances.shutdownQueued(api, raw)
      )
    }
  )
}
