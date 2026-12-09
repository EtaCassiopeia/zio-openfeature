package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ManagedProvider
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI}
import dev.openfeature.sdk.exceptions.GeneralError
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** The SDK's `shutDownOld` of a replaced provider is keyed by the state manager that provider had when it was replaced,
  * and runs on the SDK's thread once the replacing provider's `initialize()` has returned and its READY is written. A
  * provider bound again before that call lands, under a new state manager, would be shut down by it while it serves, so
  * installing it again is refused until the call has landed. Each test that races it holds the SDK's thread with a
  * provider latch, binds the replaced provider again, then lets the SDK go on.
  */
object LateSdkShutdownSpec extends ZIOSpecDefault {

  // Records its lifecycle calls in order: a shutdown after its latest initialize() closed the registration serving it.
  final class Recording(name: String) extends Gated(open = true) {
    private val ops                                         = new AtomicReference[List[String]](Nil)
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = { record("init"); super.initialize(ctx) }
    override def shutdown(): Unit                           = { record("shutdown"); super.shutdown() }
    def shutDownSinceInit: Boolean                          = ops.get().headOption.contains("shutdown")
    def inits: Int                                          = ops.get().count(_ == "init")
    private def record(op: String): Unit                    = ops.updateAndGet(op :: _): Unit
  }

  // initialize() waits for `gate`. Once it has returned, the next getMetadata() on that thread, the SDK writing READY
  // (before it runs shutDownOld of the provider this one replaced), stops until `resume` opens.
  final class StallsAfterInit(open: Boolean) extends Gated(open = open) {
    val stalled                        = new CountDownLatch(1)
    val resume                         = new CountDownLatch(1)
    private val initThread             = new AtomicReference[Thread](null)
    override def getMetadata: Metadata = {
      if (initThread.compareAndSet(Thread.currentThread(), null)) { stalled.countDown(); resume.await() }
      super.getMetadata
    }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      super.initialize(ctx); initThread.set(Thread.currentThread())
    }
  }

  // initialize() waits for `release` through the SDK's interrupt, as a blocking client may; shutdown() does not open it.
  // With `fails`, it then throws.
  final class HungInit(name: String, fails: Boolean = false) extends Gated(open = true) {
    val release                                             = new CountDownLatch(1)
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      var done = false
      while (!done) try { release.await(); done = true }
      catch { case _: InterruptedException => () }
      if (fails) throw new GeneralError(s"$name failed after the close")
    }
  }

  // An owning instance on `api`, serving `a`, swaps to `hung`, which times out; the scope then closes, shutting `a` down
  // as the timed-out swap's orphan while `hung.initialize()` is still blocked. The close waits the SDK's own 3s for it.
  private def closedWithHungSwap(api: OpenFeatureAPI, a: Recording, hung: HungInit) =
    ZIO.scoped(syncBuild(api, a, Some("a"), 300.millis, owns = true).flatMap(_.setProvider(hung).exit))

  private def owed(p: FeatureProvider): Boolean = ManagedProvider.existing(p).exists(_.sdkShutDownOwed)

  private def holds(api: OpenFeatureAPI, slot: String, provider: FeatureProvider): Boolean =
    ManagedProvider.existing(provider).exists(api.getProvider(slot) eq _)

  private def eventually(condition: => Boolean, within: Duration): UIO[Boolean] =
    Live.live(ZIO.succeed(condition).repeatUntil(identity).timeout(within).map(_.isDefined))

  // Bound in the instance's `slot` and shut down since its latest initialize(): what the instance then reports.
  private def closedWhileServed(ff: FeatureFlagsLive, api: OpenFeatureAPI, slot: String, p: Recording) =
    ff.providerStatus.map { status =>
      if (holds(api, slot, p) && p.shutDownSinceInit)
        Some(
          s"bound and shut down after its latest initialize(), status $status, ${p.shutdowns.get()} shutdown() calls"
        )
      else None
    }

  def spec = suite("LateSdkShutdownSpec")(
    test("a provider swapped back in after the bounded wait is not shut down by the SDK's late shutdown of it") {
      val api = OpenFeatureAPI.createIsolated()
      val a   = new Recording("a")
      val b   = new StallsAfterInit(open = true)
      ZIO.scoped {
        for {
          _    <- ZIO.addFinalizer(ZIO.succeed(b.resume.countDown()))
          ff   <- syncBuild(api, a, Some("a"), 10.seconds, owns = true)
          _    <- ff.setProvider(b)
          held <- ZIO.succeed(b.stalled.getCount == 0)
          // Waits SdkShutDownWait (3s, wall clock) for a shutdown the SDK has not queued yet.
          _      <- ff.setProvider(a).exit
          _      <- ZIO.succeed(b.resume.countDown())
          landed <- eventually(a.shutdowns.get() > 0, 5.seconds)
          closed <- closedWhileServed(ff, api, "a", a)
        } yield assertTrue(held, landed, closed.isEmpty)
      }
    },
    test(
      "a timed-out swap's previous provider the watcher shut down is not installed again ahead of the SDK's shutdown"
    ) {
      val api      = OpenFeatureAPI.createIsolated()
      val previous = new Recording("previous")
      val incoming = new StallsAfterInit(open = false)
      ZIO.scoped {
        for {
          _        <- ZIO.addFinalizer(ZIO.succeed { incoming.gate.countDown(); incoming.resume.countDown() })
          ff       <- syncBuild(api, previous, Some("a"), 300.millis, owns = true)
          timedOut <- ff.setProvider(incoming).exit
          _        <- ZIO.succeed(incoming.gate.countDown())
          // The watcher waits SdkShutDownWait (3s, wall clock) for the SDK's shutdown, then shuts previous down itself.
          watcher <- eventually(previous.shutdowns.get() == 1, 10.seconds)
          back    <- ff.setProvider(previous).exit
          _       <- ZIO.succeed(incoming.resume.countDown())
          _       <- eventually(previous.shutdowns.get() > 1, 2.seconds)
          closed  <- closedWhileServed(ff, api, "a", previous)
        } yield assertTrue(timedOut.isFailure, watcher, back.isFailure, closed.isEmpty)
      }
    },
    test("once the SDK's late shutdown has landed, the provider swapped back in installs and serves") {
      val api = OpenFeatureAPI.createIsolated()
      val a   = new Recording("a")
      val b   = new StallsAfterInit(open = true)
      ZIO.scoped {
        for {
          _         <- ZIO.addFinalizer(ZIO.succeed(b.resume.countDown()))
          ff        <- syncBuild(api, a, Some("a"), 10.seconds, owns = true)
          _         <- ff.setProvider(b)
          refused   <- ff.setProvider(a).exit
          meanwhile <- ff.providerStatus.zip(ff.boolean("flag", default = true).either)
          onB       <- ZIO.succeed(holds(api, "a", b))
          _         <- ZIO.succeed(b.resume.countDown())
          landed    <- eventually(a.shutdowns.get() == 1, 5.seconds)
          retried   <- ff.setProvider(a).exit
          status    <- ff.providerStatus
          read      <- ff.boolean("flag", default = true).either
          // Read inside the scope: its close shuts the API, and `a` with it, down.
          served <- ZIO.succeed((a.inits, a.shutDownSinceInit, holds(api, "a", a)))
        } yield assertTrue(
          refused.isFailure,
          meanwhile._1 == ProviderStatus.Ready,
          meanwhile._2 == Right(true),
          onB,
          landed,
          retried.isSuccess,
          served == (2, false, true),
          status == ProviderStatus.Ready,
          read == Right(true)
        )
      }
    },
    test("a provider swapped back in right after a swap whose SDK shutdown runs at once is installed without refusal") {
      val api = OpenFeatureAPI.createIsolated()
      val a   = new Recording("a")
      val b   = new Recording("b")
      ZIO.scoped {
        for {
          ff     <- syncBuild(api, a, Some("a"), 10.seconds, owns = true)
          _      <- ff.setProvider(b)
          back   <- ff.setProvider(a).exit
          _      <- eventually(b.shutdowns.get() == 1, 5.seconds)
          closed <- closedWhileServed(ff, api, "a", a)
          // Read inside the scope: its close shuts the API, and `a` with it, down.
          served <- ZIO.succeed((a.inits, a.shutdowns.get(), holds(api, "a", a)))
        } yield assertTrue(back.isSuccess, served == (2, 1, true), closed.isEmpty)
      }
    },
    test(
      "a provider a closed instance left to its hung swap is not built on another API until the SDK's shutdown runs"
    ) {
      val first  = OpenFeatureAPI.createIsolated()
      val second = OpenFeatureAPI.createIsolated()
      val a      = new Recording("a")
      val hung   = new HungInit("hung")
      for {
        _          <- ZIO.addFinalizer(ZIO.succeed(hung.release.countDown()))
        timedOut   <- closedWithHungSwap(first, a, hung)
        afterClose <- ZIO.succeed(a.shutdowns.get())
        // Waits SdkShutDownWait (3s, wall clock) for the shutdown the SDK still owes `a`, then refuses.
        early <- ZIO.scoped(syncBuild(second, a, Some("b"), 10.seconds, owns = true)).either
        _     <- ZIO.succeed(hung.release.countDown())
        // The SDK's late call lands on the wrapper the close already shut down: a no-op on `a`.
        cleared <- eventually(!owed(a), 5.seconds)
        _       <- Live.live(ZIO.sleep(200.millis))
        later   <- ZIO.scoped {
          for {
            ff     <- syncBuild(second, a, Some("b"), 10.seconds, owns = true)
            closed <- closedWhileServed(ff, second, "b", a)
            status <- ff.providerStatus
          } yield (closed, status, a.shutdowns.get())
        }.either
        logs <- ZTestLogger.logOutput.map(_.map(_.message()).filter(_.contains("'hung'")))
      } yield assertTrue(
        timedOut.isFailure,
        afterClose == 1,
        early.left.exists(_.getMessage.contains("still shutting down")),
        cleared,
        later == Right((None, ProviderStatus.Ready, 1)),
        logs.exists(_.contains("has not finished initializing")),
        !logs.exists(_.contains("failed to initialize"))
      )
    },
    test("a provider a closed instance left to a hung swap that then fails is built on another API without waiting") {
      val first  = OpenFeatureAPI.createIsolated()
      val second = OpenFeatureAPI.createIsolated()
      val a      = new Recording("a")
      val hung   = new HungInit("failing", fails = true)
      for {
        _         <- ZIO.addFinalizer(ZIO.succeed(hung.release.countDown()))
        timedOut  <- closedWithHungSwap(first, a, hung)
        stillOwed <- ZIO.succeed(owed(a))
        _         <- ZIO.succeed(hung.release.countDown())
        // The SDK skips shutDownOld when the replacing initialize() throws, so the mark is withdrawn instead.
        cleared <- eventually(!owed(a), 5.seconds)
        built   <- ZIO.scoped {
          syncBuild(second, a, Some("b"), 10.seconds, owns = true).flatMap(ff =>
            ff.providerStatus.zip(closedWhileServed(ff, second, "b", a))
          )
        }.timed
      } yield assertTrue(
        timedOut.isFailure,
        stillOwed,
        cleared,
        built._2 == (ProviderStatus.Ready, None),
        built._1 < 3.seconds
      )
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
