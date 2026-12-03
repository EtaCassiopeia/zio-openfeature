package zio.openfeature

import dev.openfeature.sdk.OpenFeatureAPI
import zio._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ManagedProvider}
import zio.openfeature.testkit.ScriptedInitDeadline
import zio.test._

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

/** The SDK binds a provider before its executor calls `initialize()`. A call it has been handed but has not started is
  * still one that will enter: nothing may start a second call on the provider before it, as a rollback or a binding
  * would. A shutdown that reaches the provider first cancels it, so the provider is not initialized after its shutdown.
  * Each call is held at the wrapper's door (`InitEntering`), before the wrapper counts it.
  */
object QueuedInitSpec extends ZIOSpecDefault {
  import EvictedInitBuildSpec.Gated

  /** Holds the first `initialize()` the SDK calls on the wrapper, before the wrapper counts it. */
  final class Door {
    val reached               = new CountDownLatch(1)
    val release               = new CountDownLatch(1)
    private val first         = new AtomicBoolean(true)
    val probe: LifecycleProbe = new LifecycleProbe {
      def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
        case LifecycleProbe.Point.InitEntering if first.compareAndSet(true, false) =>
          ZIO.succeed { reached.countDown(); release.await(30, TimeUnit.SECONDS) }.unit
        case _ => ZIO.unit
      }
    }
    def awaitReached: Task[Boolean] = ZIO.attemptBlocking(reached.await(30, TimeUnit.SECONDS))
    def open: UIO[Unit]             = ZIO.succeed(release.countDown())
  }

  private def open(name: String): Gated = { val g = new Gated(name, fails = false); g.gate.countDown(); g }

  private def owner(
    api: OpenFeatureAPI,
    dl: ScriptedInitDeadline,
    o: Gated = open("o"),
    probe: LifecycleProbe = LifecycleProbe.none
  ) =
    FeatureFlagsFactories.build(
      o,
      domain = Some("d1"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(api),
      initTimeout = 60.seconds,
      probe = probe,
      initDeadline = dl
    )

  // Times the swap to `p` out while its initialize() waits at the door, unstarted.
  private def timedOutUnstarted(ff: FeatureFlagsLive, p: Gated, door: Door, dl: ScriptedInitDeadline) =
    for {
      swap  <- ff.setProvider(p).either.fork
      _     <- door.awaitReached
      _     <- ZIO.succeed(dl.armed.contains(p)).repeatUntil(identity).timeout(30.seconds)
      _     <- ZIO.succeed(dl.fire(p))
      timed <- swap.join
    } yield timed

  def spec = suite("QueuedInit")(
    test("a failed swap does not roll back onto a provider whose timed-out swap's initialize() has not started") {
      val api  = OpenFeatureAPI.createIsolated()
      val o    = open("o")
      val p    = open("p")
      val q    = new Gated("q", fails = true); q.gate.countDown()
      val door = new Door
      // Held strongly: the wrapper cache is weak, and a wrapper made later would have no door.
      val wrapper = ManagedProvider(p, door.probe)
      ZIO.scoped {
        for {
          dl     <- ZIO.succeed(new ScriptedInitDeadline)
          ff     <- owner(api, dl, o)
          timed  <- timedOutUnstarted(ff, p, door, dl)
          failed <- ff.setProvider(q).either
          // q's failure settles p as its orphan and shuts p down while p's call is still held at the door.
          shut <- ZIO.succeed(p.shutdowns.get()).repeatUntil(_ > 0).timeout(10.seconds)
          _    <- door.open
          // The held call then enters, finds itself cancelled, and fails without reaching p.
          settled <- ZIO.succeed(wrapper.initUnfinished).repeatUntil(!_).timeout(10.seconds)
          // p's call failed, so the SDK shuts nothing down for it: o, which p replaced, is shut down as p's orphan.
          oShut <- ZIO.succeed(o.shutdowns.get()).repeatUntil(_ > 0).timeout(10.seconds)
          // Read here, not in the assertion, which is evaluated once the scope has closed and shut everything down.
          seen <- ZIO.succeed((p.inits.get(), wrapper.initsStarted, p.shutdowns.get()))
        } yield assertTrue(
          ManagedProvider.existing(p).contains(wrapper),
          timed.isLeft,
          failed.isLeft,
          shut.contains(1),
          settled.isDefined,
          oShut.contains(1),
          seen == ((0, 0L, 1))
        )
      }
    },
    test("a provider held at the end of its orphan settle can be installed again") {
      val api     = OpenFeatureAPI.createIsolated()
      val o       = open("o")
      val p       = open("p")
      val q       = new Gated("q", fails = true); q.gate.countDown()
      val door    = new Door
      val wrapper = ManagedProvider(p, door.probe)
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          // Holds the settle of p's entry once it has shut p down and dropped its record, before the entry leaves the list.
          hold = new LifecycleProbe {
            def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
              case LifecycleProbe.Point.OrphanDropped(previous, _) if previous eq wrapper =>
                reached.succeed(()) *> release.await
              case _ => ZIO.unit
            }
          }
          dl <- ZIO.succeed(new ScriptedInitDeadline)
          ff <- owner(api, dl, o, hold)
          // Added after the owner, so it runs before the owner's close, which waits for the held settle.
          _       <- ZIO.addFinalizer(release.succeed(()))
          timed   <- timedOutUnstarted(ff, p, door, dl)
          failed  <- ff.setProvider(q).either
          held    <- reached.await.timeout(10.seconds)
          shut    <- ZIO.succeed(p.shutdowns.get())
          _       <- door.open
          settled <- ZIO.succeed(wrapper.initUnfinished).repeatUntil(!_).timeout(10.seconds)
          // The swap waits for the held settle rather than refusing over its entry.
          again   <- ff.setProvider(p).either.fork
          _       <- SharedApiFixtures.suspendedOrDone(again)
          pending <- again.poll
          _       <- release.succeed(())
          ended   <- again.join.timeout(10.seconds)
        } yield assertTrue(
          held.isDefined,
          pending.isEmpty,
          timed.isLeft,
          failed.isLeft,
          shut == 1,
          settled.isDefined,
          ended.exists(_.isRight)
        )
      }
    },
    test("a swap that succeeds past a provider whose initialize() has not started cancels that call") {
      val api     = OpenFeatureAPI.createIsolated()
      val p       = open("p")
      val r       = open("r")
      val door    = new Door
      val wrapper = ManagedProvider(p, door.probe)
      ZIO.scoped {
        for {
          dl    <- ZIO.succeed(new ScriptedInitDeadline)
          ff    <- owner(api, dl)
          timed <- timedOutUnstarted(ff, p, door, dl)
          moved <- ff.setProvider(r).either
          // r initialized, so the SDK shuts p, the provider r replaced, down on its executor while p's call is held.
          shut    <- ZIO.succeed(p.shutdowns.get()).repeatUntil(_ > 0).timeout(10.seconds)
          _       <- door.open
          settled <- ZIO.succeed(wrapper.initUnfinished).repeatUntil(!_).timeout(10.seconds)
          status  <- ff.providerStatus
          seen    <- ZIO.succeed((p.inits.get(), wrapper.initsStarted, p.shutdowns.get()))
        } yield assertTrue(
          timed.isLeft,
          moved.isRight,
          shut.contains(1),
          settled.isDefined,
          seen == ((0, 0L, 1)),
          status == ProviderStatus.Ready
        )
      }
    },
    test("a queued call that starts takes over the in-flight count, and one that ended leaves nothing unfinished") {
      val api     = OpenFeatureAPI.createIsolated()
      val p       = new Gated("p", fails = false); p.gate.countDown()
      val door    = new Door
      val wrapper = ManagedProvider(p, door.probe)
      ZIO.scoped {
        for {
          dl   <- ZIO.succeed(new ScriptedInitDeadline)
          ff   <- owner(api, dl)
          swap <- ff.setProvider(p).either.fork
          _    <- door.awaitReached
          // The SDK's executor can reach the door before the binding thread marks the call it handed over.
          _       <- ZIO.succeed(wrapper.initQueued).repeatUntil(identity).timeout(10.seconds)
          queued  <- ZIO.succeed((wrapper.initQueued, wrapper.initUnfinished, wrapper.initsInFlightAnywhere))
          _       <- door.open
          swapped <- swap.join
          after   <- ZIO.succeed((wrapper.initQueued, wrapper.initUnfinished))
        } yield assertTrue(queued == ((true, true, 0)), swapped.isRight, after == ((false, false)))
      }
    },
    test("a binding that reuses a registration already initialized marks no call queued") {
      val api     = OpenFeatureAPI.createIsolated()
      val p       = new Gated("p", fails = false); p.gate.countDown()
      val wrapper = ManagedProvider(p)
      ZIO.scoped {
        for {
          dl <- ZIO.succeed(new ScriptedInitDeadline)
          ff <- owner(api, dl)
          _  <- ff.setProvider(p)
          // A second domain of the API reuses p's READY registration: the SDK starts no call.
          _      <- ZIO.scoped(SharedApiFixtures.syncBuild(api, p, Some("d2"), 10.seconds).flatMap(_.providerStatus))
          marked <- ZIO.succeed((wrapper.initQueued, wrapper.initUnfinished, p.inits.get()))
        } yield assertTrue(marked == ((false, false, 1)))
      }
    },
    test("a swap to a provider whose timed-out swap's initialize() has not started is refused") {
      val api     = OpenFeatureAPI.createIsolated()
      val p       = new Gated("p", fails = false); p.gate.countDown()
      val r       = new Gated("r", fails = false); r.gate.countDown()
      val door    = new Door
      val wrapper = ManagedProvider(p, door.probe)
      ZIO.scoped {
        for {
          dl    <- ZIO.succeed(new ScriptedInitDeadline)
          ff    <- owner(api, dl)
          timed <- timedOutUnstarted(ff, p, door, dl)
          moved <- ff.setProvider(r).either
          back  <- ff.setProvider(p).either
          shut  <- ZIO.succeed(p.shutdowns.get()).repeatUntil(_ > 0).timeout(10.seconds)
          // Cancelled but not yet entered, the call still counts as unfinished: a swap back is still refused.
          again   <- ff.setProvider(p).either
          _       <- door.open
          settled <- ZIO.succeed(wrapper.initUnfinished).repeatUntil(!_).timeout(10.seconds)
          inits   <- ZIO.succeed(p.inits.get())
        } yield assertTrue(
          timed.isLeft,
          moved.isRight,
          back.left.exists(_.toString.contains("still initializing")),
          shut.isDefined,
          again.left.exists(_.toString.contains("still initializing")),
          settled.isDefined,
          // r's initialization made the SDK shut p down before p's held call entered, which cancelled that call.
          inits == 0
        )
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
