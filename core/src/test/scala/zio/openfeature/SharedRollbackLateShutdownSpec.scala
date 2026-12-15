package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ManagedProvider
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, Metadata, OpenFeatureAPI}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import scala.jdk.CollectionConverters._

/** Two instances share one registration of a provider. One swaps off it: the SDK queues a shutdown of that
  * registration, which it skips while the other's slot still holds it. If the other instance's slot moves off it before
  * the SDK runs that shutdown, and its failed swap's rollback binds the provider again under a new registration, the
  * shutdown no longer finds the old registration held and closes the provider the rollback installed. The SDK's thread
  * is parked by a provider latch, never by a sleep.
  */
object SharedRollbackLateShutdownSpec extends ZIOSpecDefault {

  // Records its initialize() and shutdown() calls in order.
  final private class Logged(name: String) extends Gated(open = true) {
    val calls                                               = new ConcurrentLinkedQueue[String]()
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = { calls.add("initialize"); super.initialize(ctx) }
    override def shutdown(): Unit                           = { calls.add("shutdown"); super.shutdown() }
  }

  // Parks the SDK's thread once it has stored READY for this provider, before it shuts down the provider this one
  // replaced: the thread that ran initialize() then reads getMetadata() to log the transition.
  final private class ParksSdkAfterReady(name: String) extends Gated(open = true) {
    val parked                         = new CountDownLatch(1)
    val resume                         = new CountDownLatch(1)
    @volatile private var sdk: Thread  = null
    override def getMetadata: Metadata = {
      if ((Thread.currentThread() eq sdk) && parked.getCount > 0) { parked.countDown(); resume.await() }
      new Metadata { override def getName: String = name }
    }
    override def initialize(ctx: OFEvaluationContext): Unit = { sdk = Thread.currentThread(); super.initialize(ctx) }
  }

  private def holds(api: OpenFeatureAPI, slot: String, provider: Logged): Boolean =
    ManagedProvider.existing(provider).exists(api.getProvider(slot) eq _)

  // The slot serves the provider, and its last call was a shutdown().
  private def closedWhileServed(is: Assertion[Boolean]): Assertion[(Boolean, List[String])] =
    Assertion.hasField(
      "closedWhileServed",
      { case (served, calls) => served && calls.lastOption.contains("shutdown") },
      is
    )

  def spec = suite("SharedRollbackLateShutdownSpec")(
    test(
      "a failed swap's rollback to a provider a sibling's ended swap moved off is not closed by that swap's shutdown"
    ) {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          a     <- syncBuild(api, x, Some("a"), 10.seconds, owns = true)
          b     <- syncBuild(api, x, Some("b"), 10.seconds)
          moved <- a.setProvider(next).exit
          // a's swap has ended; the SDK's shutdown of x's registration, which b's slot holds, waits on the parked thread.
          _      <- ZIO.attemptBlocking(next.parked.await())
          failed <- b.setProvider(new Gated(Some("boom"), open = true)).exit
          _      <- ZIO.succeed(next.resume.countDown())
          _      <- shutdownsAfterSettling(x)
          calls  <- ZIO.succeed(x.calls.asScala.toList)
          served <- ZIO.succeed(holds(api, "b", x))
          status <- b.providerStatus
        } yield assertTrue(moved.isSuccess, failed.isFailure) && assert(served -> calls)(
          closedWhileServed(Assertion.isFalse)
        ) &&
          // The rollback is refused: b stays on the failed provider, and x is shut down once, by the SDK's late call.
          assertTrue(!served, status == ProviderStatus.Error, calls == List("initialize", "shutdown"))
      }
    },
    test("an instance that owns its API and whose rollback is refused shuts the provider down itself, once") {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _      <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          b      <- syncBuild(api, x, Some("b"), 10.seconds, owns = true)
          a      <- syncBuild(api, x, Some("a"), 10.seconds)
          moved  <- a.setProvider(next).exit
          _      <- ZIO.attemptBlocking(next.parked.await())
          failed <- b.setProvider(new Gated(Some("boom"), open = true)).exit
          _      <- ZIO.succeed(next.resume.countDown())
          _      <- shutdownsAfterSettling(x)
          calls  <- ZIO.succeed(x.calls.asScala.toList)
          status <- b.providerStatus
          held   <- ZIO.succeed(holds(api, "b", x))
        } yield assertTrue(
          moved.isSuccess,
          failed.isFailure,
          !held,
          status == ProviderStatus.Error,
          calls == List("initialize", "shutdown")
        )
      }
    },
    test("a rollback after the window has passed binds the provider again") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = new Logged("x")
      ZIO.scoped {
        for {
          a      <- syncBuild(api, x, Some("a"), 10.seconds, owns = true)
          b      <- syncBuild(api, x, Some("b"), 10.seconds)
          moved  <- a.setProvider(new Gated(open = true)).exit
          _      <- ZIO.sleep(zio.openfeature.internal.OrphanedProviders.SdkShutDownWait + 500.millis)
          failed <- b.setProvider(new Gated(Some("boom"), open = true)).exit
          _      <- shutdownsAfterSettling(x)
          calls  <- ZIO.succeed(x.calls.asScala.toList)
          status <- b.providerStatus
          flag   <- b.boolean("flag", false).either
          held   <- ZIO.succeed(holds(api, "b", x))
        } yield assertTrue(
          moved.isSuccess,
          failed.isFailure,
          held,
          status == ProviderStatus.Ready,
          flag.isRight,
          calls == List("initialize", "initialize")
        )
      }
    },
    test("a sibling's swap to a provider already serving elsewhere does not refuse rollbacks past the window") {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Logged("x")
      val next = new Logged("next")
      ZIO.scoped {
        for {
          a      <- syncBuild(api, x, Some("a"), 10.seconds, owns = true)
          b      <- syncBuild(api, x, Some("b"), 10.seconds)
          _      <- syncBuild(api, next, Some("c"), 10.seconds)
          moved  <- a.setProvider(next).exit
          _      <- ZIO.sleep(zio.openfeature.internal.OrphanedProviders.SdkShutDownWait + 500.millis)
          failed <- b.setProvider(new Gated(Some("boom"), open = true)).exit
          held   <- ZIO.succeed(holds(api, "b", x))
          status <- b.providerStatus
        } yield assertTrue(moved.isSuccess, failed.isFailure, held, status == ProviderStatus.Ready)
      }
    },
    test("a rollback while a third slot still holds the provider is not refused, and the provider is not shut down") {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _      <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          a      <- syncBuild(api, x, Some("a"), 10.seconds, owns = true)
          b      <- syncBuild(api, x, Some("b"), 10.seconds)
          _      <- syncBuild(api, x, Some("c"), 10.seconds)
          moved  <- a.setProvider(next).exit
          _      <- ZIO.attemptBlocking(next.parked.await())
          failed <- b.setProvider(new Gated(Some("boom"), open = true)).exit
          _      <- ZIO.succeed(next.resume.countDown())
          _      <- shutdownsAfterSettling(x)
          calls  <- ZIO.succeed(x.calls.asScala.toList)
          status <- b.providerStatus
          held   <- ZIO.succeed(holds(api, "b", x))
        } yield assertTrue(
          moved.isSuccess,
          failed.isFailure,
          held,
          status == ProviderStatus.Ready,
          calls == List("initialize")
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
