package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{ManagedProvider, ProviderRegistration}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, Metadata, OpenFeatureAPI}
import dev.openfeature.sdk.exceptions.GeneralError
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/** A failed swap's rollback binds the previous provider again, which moves the slot off the provider that failed: the
  * SDK queues that provider's shutdown until the previous one's `initialize()` returns. Another instance must not
  * install the failed provider meanwhile: it would get it under a new registration, which that queued shutdown then
  * closes while it serves. The previous provider's re-initialization is held by a latch, never by a sleep.
  */
object RollbackQueuedShutdownSpec extends ZIOSpecDefault {

  // Records its initialize() and shutdown() calls in order; its first initialize() fails.
  final private class FailsFirst extends Gated(open = true) {
    val calls                                               = new ConcurrentLinkedQueue[String]()
    private val inits                                       = new AtomicInteger(0)
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "flaky" }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      calls.add("initialize")
      if (inits.incrementAndGet() == 1) throw new GeneralError("flaky: first initialize() fails")
    }
    override def shutdown(): Unit = { calls.add("shutdown"); super.shutdown() }
  }

  // Its first initialize() returns at once; any later one waits for `reinit`.
  final private class SlowToReinitialize extends Counting(open = true) {
    val reinit                                              = new CountDownLatch(1)
    override def initialize(ctx: OFEvaluationContext): Unit =
      if (inits.incrementAndGet() > 1) reinit.await()
  }

  private def reinitializing(provider: SlowToReinitialize): UIO[Boolean] =
    ZIO.succeed(provider.inits.get()).repeatUntil(_ > 1).timeout(5.seconds).map(_.isDefined)

  // Either refusal of a provider the SDK still owes a shutdown; which gate answers first depends on timing. Compared by
  // message, so the SDK's own "already attached" refusal does not count.
  private def refusedWhileQueued(flaky: FailsFirst, exit: Exit[Throwable, Any]): Boolean = {
    val stillShuttingDown = ManagedProvider.existing(flaky).map(ManagedProvider.stillShuttingDown(_).getMessage)
    def refusal(e: Throwable): Boolean = e match {
      case _: ProviderRegistration.ShutdownQueued => true
      case e: IllegalStateException               => stillShuttingDown.contains(e.getMessage)
      case _                                      => false
    }
    exit.causeOption.flatMap(_.failureOption).exists {
      case FeatureFlagError.ProviderInitializationFailed(cause) => refusal(cause)
      case e                                                    => refusal(e)
    }
  }

  // Installing the failed provider is refused, by either refusal, while its shutdown is queued, or waits for that
  // shutdown and then initializes it afresh: it is never closed after the initialize() that installed it.
  private val shutDownBeforeServed = Set(
    "refused"   -> List("initialize", "shutdown"),
    "installed" -> List("initialize", "shutdown", "initialize")
  )

  // An owner on its own slot, and a non-owner on `previous` whose swap to `flaky` fails and rolls back. While the
  // rollback re-initializes `previous`, `install` puts `flaky` on another slot; `after` runs once the shutdown landed.
  private def installDuringRollback(
    install: (OpenFeatureAPI, FailsFirst) => ZIO[Scope, Throwable, Any],
    after: FailsFirst => ZIO[Scope, Throwable, TestResult] = _ => ZIO.succeed(assertCompletes)
  ) = {
    val api      = OpenFeatureAPI.createIsolated()
    val previous = new SlowToReinitialize
    val flaky    = new FailsFirst
    ZIO.scoped {
      for {
        _         <- syncBuild(api, new Counting(open = true), Some("a"), 10.seconds, owns = true)
        n         <- syncBuild(api, previous, Some("n"), 10.seconds)
        rolling   <- n.setProvider(flaky).exit.fork
        inWindow  <- reinitializing(previous)
        installed <- install(api, flaky).exit
        _         <- ZIO.succeed(previous.reinit.countDown())
        rolled    <- rolling.join
        _         <- shutdownsAfterSettling(flaky)
        calls     <- ZIO.succeed(flaky.calls.asScala.toList)
        outcome =
          if (installed.isSuccess) "installed"
          else if (refusedWhileQueued(flaky, installed)) "refused"
          else installed.causeOption.flatMap(_.failureOption).fold("died")(_.toString)
        later <- after(flaky)
      } yield assertTrue(inWindow, rolled.isFailure) && assert(outcome -> calls)(
        Assertion.isOneOf(shutDownBeforeServed)
      ) && later
    }
  }

  def spec = suite("RollbackQueuedShutdownSpec")(
    test("a sibling's swap to the provider a failed swap is rolling back from is refused or waits for its shutdown") {
      installDuringRollback { (api, flaky) =>
        syncBuild(api, new Counting(open = true), Some("s"), 10.seconds).flatMap(_.setProvider(flaky))
      }
    },
    test("a build on the provider a failed swap is rolling back from is refused or waits for its shutdown") {
      installDuringRollback((api, flaky) => syncBuild(api, flaky, Some("c"), 10.seconds))
    },
    test("a sibling refused during the rollback can install the provider once its shutdown has run") {
      for {
        built  <- Promise.make[Nothing, FeatureFlagsLive]
        result <- installDuringRollback(
          (api, flaky) =>
            syncBuild(api, new Counting(open = true), Some("s"), 10.seconds)
              .tap(built.succeed(_))
              .flatMap(_.setProvider(flaky)),
          flaky =>
            for {
              sibling <- built.await
              retried <- sibling.setProvider(flaky).exit
              read    <- sibling.boolean("flag", default = false).either
              last    <- ZIO.succeed(flaky.calls.asScala.toList.lastOption)
            } yield assertTrue(retried.isSuccess, read == Right(false), last.contains("initialize"))
        )
      } yield result
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
