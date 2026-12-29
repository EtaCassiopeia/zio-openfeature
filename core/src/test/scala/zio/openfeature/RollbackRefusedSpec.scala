package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{LifecycleProbe, ManagedProvider, ProviderRegistration}
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProviderAccess,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  SdkExecutorAccess
}
import dev.openfeature.sdk.exceptions.GeneralError
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/** A failed swap must not roll back to a provider whose shutdown the SDK has queued for an earlier registration of it:
  * the rollback would bind it under a new registration, and that shutdown would then close it while the slot serves it.
  * The rollback is refused instead, and the slot keeps the provider that failed. Every order is forced by a latch.
  */
object RollbackRefusedSpec extends ZIOSpecDefault {

  // Records its initialize() and shutdown() calls in order. The first `failures` calls of initialize() throw.
  final private class Logged(name: String, failures: Int = 0) extends Counting(open = true) {
    private val log                                         = new ConcurrentLinkedQueue[String]()
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      log.add("initialize")
      if (inits.incrementAndGet() <= failures) throw new GeneralError(s"$name: initialize failed")
    }
    override def shutdown(): Unit = { log.add("shutdown"); super.shutdown() }
    def calls: List[String]       = log.asScala.toList
  }

  final private class Failing extends Counting(Some("boom")) {
    override def getMetadata: Metadata = new Metadata { override def getName: String = "failing" }
  }

  private def eventually(cond: => Boolean): UIO[Boolean] =
    (ZIO.succeed(cond) <* ZIO.sleep(2.millis)).repeatUntil(identity).timeout(10.seconds).map(_.isDefined)

  private def holds(api: OpenFeatureAPI, slot: String, provider: FeatureProvider): Boolean =
    api.getProvider(slot) eq ManagedProvider.existing(provider).getOrElse(provider)

  // The provider's calls once the SDK's shutdown of it has arrived.
  private def callsOnceShutDown(provider: Logged): UIO[List[String]] =
    eventually(provider.shutdowns.get() > 0) *> ZIO.succeed(provider.calls)

  // Why rollbacks were refused, past the first `since` log entries: setProvider fails with the new provider's failure,
  // and the refusal is only logged.
  private def refusals(since: Int): UIO[List[Throwable]] =
    ZTestLogger.logOutput.map(
      _.drop(since)
        .filter(_.message().startsWith("setProvider rollback:"))
        .flatMap(_.cause.failures)
        .collect { case e: Throwable => e }
        .toList
    )

  private def queued(refusals: List[Throwable]): Boolean =
    refusals.size == 1 && refusals.forall(_.isInstanceOf[ProviderRegistration.ShutdownQueued])

  def spec = suite("RollbackRefusedSpec")(
    test("a rollback to a provider a sibling's rollback left to a shutdown that has not run yet is refused") {
      val api      = OpenFeatureAPI.createIsolated()
      val shutdown = new SdkExecutorAccess.ShutdownHold(api)
      val first    = new Logged("first")
      val x        = new Logged("x", failures = 1)
      val failing  = new Failing
      ZIO.scoped {
        for {
          since  <- ZTestLogger.logOutput.map(_.length)
          failed <- Hold(_ == LifecycleProbe.Point.SwapRollback)
          a      <- syncBuild(api, first, Some("a"), 10.seconds, owns = true)
          b      <- probedBuild(api, new Logged("own"), "b", new Holds(List(failed)))
          // x fails under b, which has yet to roll back: a's swap to x joins the registration b's slot still holds.
          toX     <- b.setProvider(x).exit.fork
          _       <- failed.reached.await
          joined  <- a.setProvider(x).exit
          left    <- eventually(first.shutdowns.get() == 1)
          swap    <- a.setProvider(failing).exit.fork
          entered <- eventually(failing.inits.get() == 1)
          _       <- ZIO.addFinalizer(ZIO.succeed(shutdown.resume())) *> ZIO.succeed(shutdown.arm())
          // b rolls back off x, which no slot holds now: the SDK queues its shutdown, and lets go of it.
          _       <- failed.go
          rolled  <- toX.join
          owed    <- eventually(shutdown.reached && !ManagedProvider.existing(x).exists(EventProviderAccess.attached))
          _       <- ZIO.succeed(failing.gate.countDown())
          swapped <- swap.join
          kept    <- ZIO.succeed(holds(api, "a", failing))
          status  <- a.providerStatus
          why     <- refusals(since)
          _       <- ZIO.succeed(shutdown.resume())
          calls   <- callsOnceShutDown(x)
          closed  <- ZIO.succeed(holds(api, "a", x) && x.calls.lastOption.contains("shutdown"))
          // The refusal is not final: once the shutdown has run, x can be installed again.
          retried <- a.setProvider(x).exit
          after   <- ZIO.succeed((holds(api, "a", x), x.calls))
          ready   <- a.providerStatus
        } yield assertTrue(joined.isSuccess, left, entered, rolled.isFailure, owed, swapped.isFailure) &&
          assertTrue(!closed, calls == List("initialize", "shutdown")) &&
          assertTrue(kept, status == ProviderStatus.Error, queued(why)) &&
          assertTrue(
            retried.isSuccess,
            after == (true, List("initialize", "shutdown", "initialize")),
            ready == ProviderStatus.Ready
          )
      }
    },
    test("a rollback to a provider the user registered is refused while another swap in its slot is moving off it") {
      val api     = OpenFeatureAPI.createIsolated()
      val x       = new Logged("x")
      val failing = new Failing
      val next    = new Counting()
      ZIO.scoped {
        for {
          since <- ZTestLogger.logOutput.map(_.length)
          bind  <- Hold(_ == LifecycleProbe.Point.SwapBind)
          _     <- syncBuild(api, new Logged("own"), None, 10.seconds, owns = true)
          _     <- ZIO.attemptBlocking(api.setProviderAndWait("d", x))
          a     <- probedBuild(api, x, "d", new Holds(List(bind)))
          b     <- syncBuild(api, x, Some("d"), 10.seconds)
          // Both swaps start from x. b's binds first, so the SDK shuts x down once next has initialized.
          swap    <- a.setProvider(failing).exit.fork
          _       <- bind.reached.await
          other   <- b.setProvider(next).exit.fork
          entered <- eventually(next.inits.get() == 1)
          _       <- ZIO.succeed(failing.gate.countDown())
          _       <- bind.go
          swapped <- swap.join
          kept    <- ZIO.succeed(holds(api, "d", failing))
          status  <- a.providerStatus
          why     <- refusals(since)
          _       <- ZIO.succeed(next.gate.countDown())
          _       <- other.join
          calls   <- callsOnceShutDown(x)
          closed  <- ZIO.succeed(holds(api, "d", x) && x.calls.lastOption.contains("shutdown"))
        } yield assertTrue(entered, swapped.isFailure) &&
          assertTrue(!closed, calls == List("initialize", "shutdown")) &&
          assertTrue(kept, status == ProviderStatus.Error, queued(why))
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
