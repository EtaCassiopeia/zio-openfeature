package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.LateSdkShutdownSpec.{Recording, StallsAfterInit}
import zio.openfeature.internal.ManagedProvider
import dev.openfeature.sdk.{FeatureProvider, OpenFeatureAPI}

/** A build that binds a slot already serving a provider replaces it: the SDK shuts the replaced provider down on its
  * own thread once the new one's `initialize()` has returned and its READY is written. The build's claim on the
  * replaced provider ends when that `initialize()` returns, so until the SDK's call lands nothing else may install the
  * replaced provider under a new registration: the late shutdown would close it while it serves. The SDK's thread is
  * held after the new provider's `initialize()` by a provider latch, never by a sleep.
  */
object BuildReplacedLateShutdownSpec extends ZIOSpecDefault {

  private def holds(api: OpenFeatureAPI, slot: String, provider: FeatureProvider): Boolean =
    ManagedProvider.existing(provider).exists(api.getProvider(slot) eq _)

  private def eventually(condition: => Boolean, within: Duration): UIO[Boolean] =
    Live.live(ZIO.succeed(condition).repeatUntil(identity).timeout(within).map(_.isDefined))

  // Slot d1 serves `replaced`; a build of `incoming` on d1 replaces it and stalls the SDK after incoming's
  // initialize(). `install` then puts `replaced` in another slot, and the SDK goes on.
  private def installWhileShutdownQueued(install: (OpenFeatureAPI, Recording) => ZIO[Scope, Throwable, Any]) = {
    val api      = OpenFeatureAPI.createIsolated()
    val replaced = new Recording("replaced")
    val incoming = new StallsAfterInit(open = true)
    ZIO.scoped {
      for {
        _         <- ZIO.addFinalizer(ZIO.succeed(incoming.resume.countDown()))
        _         <- syncBuild(api, replaced, Some("d1"), 10.seconds)
        build     <- ZIO.scoped(syncBuild(api, incoming, Some("d1"), 10.seconds).flatMap(_.providerStatus)).fork
        stalled   <- Live.live(ZIO.attemptBlocking(incoming.stalled.await(5, java.util.concurrent.TimeUnit.SECONDS)))
        installed <- install(api, replaced).exit
        _         <- ZIO.succeed(incoming.resume.countDown())
        _         <- build.join
        landed    <- eventually(replaced.shutdowns.get() > 0, 5.seconds)
        served    <- ZIO.succeed(holds(api, "c", replaced))
        closed = served && replaced.shutDownSinceInit
      } yield assertTrue(stalled, landed, !closed)
    }
  }

  def spec = suite("BuildReplacedLateShutdownSpec")(
    test("a build on the provider another build replaced is not shut down by the SDK's late shutdown of it") {
      installWhileShutdownQueued((api, replaced) => syncBuild(api, replaced, Some("c"), 10.seconds))
    },
    test("a swap to the provider a build replaced is not shut down by the SDK's late shutdown of it") {
      installWhileShutdownQueued { (api, replaced) =>
        syncBuild(api, new Counting(open = true), Some("c"), 10.seconds).flatMap(_.setProvider(replaced))
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
