package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{LifecycleProbe, ManagedProvider, ProviderRegistration}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import scala.jdk.CollectionConverters._

/** The SDK queues the shutdown of the provider a swap replaces at the binding, keyed by that provider's state manager,
  * and runs it once the new provider's `initialize()` returns. A provider bound again meanwhile under a new state
  * manager, or swapped off a second time, would be shut down while a slot serves it, or twice. Each interleaving is
  * forced by a provider latch, never by a sleep.
  */
object QueuedShutdownSpec extends ZIOSpecDefault {

  private def named(name: String, failure: Option[String] = None): Counting =
    new Counting(failure) {
      override def getMetadata: Metadata = new Metadata { override def getName: String = name }
    }

  private def holds(api: OpenFeatureAPI, slot: String, provider: FeatureProvider): Boolean = {
    val sdk = ManagedProvider.existing(provider).getOrElse(provider)
    api.getProvider(slot) eq sdk
  }

  private def entered(provider: Counting): UIO[Boolean] =
    Live.live(ZIO.succeed(provider.inits.get()).repeatUntil(_ > 0).timeout(5.seconds).map(_.isDefined))

  // Shutdowns once the SDK's executor has had time to run what it queued.
  private def settled(provider: Gated): UIO[Int] =
    Live.live(ZIO.sleep(300.millis) *> ZIO.succeed(provider.shutdowns.get()))

  // A swap reports the refusal as its typed error.
  private def queued(exit: Exit[Throwable, Any]): Boolean =
    exit.causeOption.flatMap(_.failureOption).exists {
      case FeatureFlagError.ProviderInitializationFailed(_: ProviderRegistration.ShutdownQueued) => true
      case _                                                                                     => false
    }

  // A build releases its claim as its provider's initialize() returns, on the SDK's thread, which can come after the
  // build's own outcome reaches the test: until then a swap is refused as queued, and retried as the refusal says.
  private def onceReleased[E <: Throwable, A](swap: IO[E, A]): UIO[Exit[E, A]] =
    swap
      .retry(Schedule.recurWhile[E](e => queued(Exit.fail(e))) && Schedule.spaced(10.millis) && Schedule.recurs(300))
      .withClock(Clock.ClockLive)
      .exit

  // A build fails with the refusal itself.
  private def buildQueued(exit: Exit[Throwable, Any]): Boolean =
    exit.causeOption.flatMap(_.failureOption).exists(_.isInstanceOf[ProviderRegistration.ShutdownQueued])

  // A build retried as the refusal says while it is refused as queued: a build's claim is released on the SDK's thread.
  private def buildOnceReleased(api: OpenFeatureAPI, provider: FeatureProvider, domain: Option[String]) =
    ZIO
      .scoped(syncBuild(api, provider, domain, 10.seconds).flatMap(_.providerStatus))
      .retry(
        Schedule.recurWhile[Throwable](e => buildQueued(Exit.fail(e))) && Schedule.spaced(10.millis) &&
          Schedule.recurs(300)
      )
      .withClock(Clock.ClockLive)
      .exit

  // Slot d1 serves `shared`; a retry of d1 with `retry` replaces it, and while that retry's initialize() runs, a build
  // on `shared` in `domain`, which no slot holds any more, is refused. Once the retry's call has failed, it goes through.
  private def buildOnReplacedWhileRetryInitializes(domain: Option[String]) = {
    val api    = OpenFeatureAPI.createIsolated()
    val shared = named("shared")
    val retry  = named("retry", Some("boom"))
    ZIO.scoped {
      for {
        _       <- ZIO.succeed(shared.gate.countDown())
        _       <- syncBuild(api, shared, Some("d1"), 10.seconds)
        build   <- building(api, retry, "d1")
        refused <- ZIO.scoped(syncBuild(api, shared, domain, 10.seconds)).exit
        during  <- ZIO.succeed((shared.shutdowns.get(), shared.inits.get()))
        _       <- ZIO.succeed(retry.gate.countDown())
        built   <- build.join
        retried <- buildOnceReleased(api, shared, domain)
      } yield assertTrue(
        buildQueued(refused),
        during == (0, 1),
        built.isFailure,
        retried == Exit.succeed(ProviderStatus.Ready)
      )
    }
  }

  // A build forked to bind `provider` and wait for its initialize(): resumes once that call has started or the build
  // has ended, whichever comes first.
  private def building(api: OpenFeatureAPI, provider: Counting, domain: String) =
    ZIO.scoped(syncBuild(api, provider, Some(domain), 10.seconds)).exit.fork.flatMap { fiber =>
      Live
        .live(
          (fiber.poll.map(_.isDefined) <*> ZIO.succeed(provider.inits.get() > 0))
            .repeatUntil { case (done, started) => done || started }
            .timeout(5.seconds)
        )
        .someOrElseZIO(ZIO.dieMessage(s"the build on $domain neither ended nor started initialize() within 5s"))
        .as(fiber)
    }

  // The user binds `raw` under two domains; an instance on each. The first one's swap off it times out, so the SDK shuts
  // `raw` down once that swap's provider returns, and the second one's swap off it must wait for that.
  private def rawLeftWaiting(timedOutOwns: Boolean) = {
    val api  = OpenFeatureAPI.createIsolated()
    val raw  = named("raw")
    val slow = named("slow")
    val next = named("next")
    val own  = named("own")
    ZIO.scoped {
      for {
        _ <- ZIO.succeed { raw.gate.countDown(); next.gate.countDown(); own.gate.countDown() }
        _ <- ZIO.attemptBlocking { api.setProviderAndWait("a", raw); api.setProviderAndWait("b", raw) }
        _ <- ZIO.unless(timedOutOwns)(syncBuild(api, own, None, 10.seconds, owns = true))
        a <- syncBuild(api, raw, Some("a"), 300.millis, owns = timedOutOwns)
        b <- syncBuild(api, raw, Some("b"), 10.seconds)
        // Times out with slow's initialize() still running: the SDK shuts raw down if that call returns.
        timedOut <- a.setProvider(slow).exit
        refused  <- b.setProvider(next).exit
        _        <- ZIO.succeed(slow.gate.countDown())
        early    <- settled(raw)
        retried  <- b.setProvider(next).exit
        count    <- settled(raw)
      } yield assertTrue(timedOut.isFailure, queued(refused), early == 0, retried.isSuccess, count == 1)
    }
  }

  // Records its initialize() and shutdown() calls in order.
  final private class Logged(name: String) extends Gated(open = true) {
    val calls                                               = new ConcurrentLinkedQueue[String]()
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = { calls.add("initialize"); super.initialize(ctx) }
    override def shutdown(): Unit                           = { calls.add("shutdown"); super.shutdown() }
    def list: List[String]                                  = calls.asScala.toList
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

  // A swap to x refused while its shutdown is queued, or one that waits for it: x is never closed while a slot serves it.
  private val shutDownBeforeServed = Set(
    "refused" -> List("initialize", "shutdown"),
    "swapped" -> List("initialize", "shutdown", "initialize")
  )

  def spec = suite("QueuedShutdownSpec")(
    test(
      "a swap to a provider a sibling's ended swap moved off, before the SDK has shut it down, is refused or waits for it"
    ) {
      val api  = OpenFeatureAPI.createIsolated()
      val own  = named("own")
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          _     <- ZIO.succeed(own.gate.countDown())
          a     <- syncBuild(api, own, Some("a"), 10.seconds, owns = true)
          b     <- syncBuild(api, x, Some("b"), 10.seconds)
          moved <- b.setProvider(next).exit
          // b's swap has ended; the SDK's shutdown of x is still queued behind the parked thread.
          _       <- ZIO.attemptBlocking(next.parked.await())
          toX     <- a.setProvider(x).exit.fork
          _       <- suspendedOrDone(toX)
          _       <- ZIO.succeed(next.resume.countDown())
          swapped <- toX.join
          _       <- shutdownsAfterSettling(x)
          calls   <- ZIO.succeed(x.list)
          kept    <- ZIO.succeed(holds(api, "a", own))
          outcome =
            if (swapped.isSuccess) "swapped"
            else if (queued(swapped) && kept) "refused"
            else swapped.causeOption.flatMap(_.failureOption).fold("died")(_.toString)
        } yield assertTrue(moved.isSuccess) && assert(outcome -> calls)(Assertion.isOneOf(shutDownBeforeServed))
      }
    },
    test(
      "a swap to a provider that passed its checks while a sibling's slot held it is refused as it binds once that " +
        "sibling's ended swap left its shutdown queued"
    ) {
      val api  = OpenFeatureAPI.createIsolated()
      val own  = named("own")
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _       <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          _       <- ZIO.succeed(own.gate.countDown())
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          a       <- probedBuild(api, own, "a", holdAt(LifecycleProbe.Point.SwapBind, reached, release), owns = true)
          b       <- syncBuild(api, x, Some("b"), 10.seconds)
          // Slot b still holds x: a's swap to it is let through, and waits at its binding.
          toX          <- a.setProvider(x).exit.fork
          _            <- reached.await
          moved        <- b.setProvider(next).exit
          _            <- ZIO.attemptBlocking(next.parked.await())
          _            <- release.succeed(())
          refused      <- toX.join
          kept         <- ZIO.succeed(holds(api, "a", own))
          _            <- ZIO.succeed(next.resume.countDown())
          _            <- shutdownsAfterSettling(x)
          afterRefusal <- ZIO.succeed(x.list)
          // Waits for the shutdown, if it has not landed yet, then installs x again.
          retried <- a.setProvider(x).exit
          calls   <- ZIO.succeed(x.list)
          read    <- a.boolean("flag", default = true).either
        } yield assertTrue(
          moved.isSuccess,
          queued(refused),
          kept,
          afterRefusal == List("initialize", "shutdown"),
          retried.isSuccess,
          calls == List("initialize", "shutdown", "initialize"),
          read == Right(true)
        )
      }
    },
    test("a build on a provider a sibling's ended swap moved off waits for the SDK's shutdown of it before binding") {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Logged("x")
      val next = new ParksSdkAfterReady("next")
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed(next.resume.countDown()))
          b     <- syncBuild(api, x, Some("b"), 10.seconds, owns = true)
          moved <- b.setProvider(next).exit
          _     <- ZIO.attemptBlocking(next.parked.await())
          build <- ZIO.scoped(syncBuild(api, x, Some("c"), 10.seconds).flatMap(_.providerStatus)).exit.fork
          _     <- suspendedOrDone(build)
          _     <- ZIO.succeed(next.resume.countDown())
          built <- build.join
          calls <- ZIO.succeed(x.list)
        } yield assertTrue(
          moved.isSuccess,
          built == Exit.succeed(ProviderStatus.Ready),
          calls.take(3) == List("initialize", "shutdown", "initialize")
        )
      }
    },
    test(
      "a swap off a provider a sibling's in-flight swap is replacing is refused, and the sibling's rollback keeps it"
    ) {
      val api     = OpenFeatureAPI.createIsolated()
      val shared  = named("shared", None)
      val failing = named("failing", Some("boom"))
      val next    = named("next")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed(shared.gate.countDown())
          a       <- syncBuild(api, shared, Some("a"), 10.seconds, owns = true)
          b       <- syncBuild(api, shared, Some("b"), 10.seconds)
          rolling <- b.setProvider(failing).exit.fork
          _       <- entered(failing)
          second  <- a.setProvider(next).exit
          _       <- ZIO.succeed(failing.gate.countDown())
          _       <- rolling.join
          _       <- ZIO.succeed(next.gate.countDown())
          count   <- settled(shared)
          keptA   <- ZIO.succeed(holds(api, "a", shared))
          keptB   <- ZIO.succeed(holds(api, "b", shared))
          nexts   <- ZIO.succeed(next.inits.get())
        } yield assertTrue(queued(second), count == 0, keptA, keptB, nexts == 0)
      }
    },
    test("the second of two concurrent swaps off one shared provider succeeds when retried after the first settles") {
      val api    = OpenFeatureAPI.createIsolated()
      val shared = named("shared")
      val first  = named("first")
      val next   = named("next")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { shared.gate.countDown(); next.gate.countDown() }
          a       <- syncBuild(api, shared, Some("a"), 10.seconds, owns = true)
          b       <- syncBuild(api, shared, Some("b"), 10.seconds)
          swap    <- b.setProvider(first).exit.fork
          _       <- entered(first)
          refused <- a.setProvider(next).exit
          _       <- ZIO.succeed(first.gate.countDown())
          swapped <- swap.join
          retried <- a.setProvider(next).exit
          count   <- settled(shared)
          serving <- ZIO.succeed(holds(api, "a", next) && holds(api, "b", first))
        } yield assertTrue(queued(refused), swapped.isSuccess, retried.isSuccess, count == 1, serving)
      }
    },
    test("a swap off a raw provider a timed-out swap left waiting is refused, and the provider is shut down once") {
      rawLeftWaiting(timedOutOwns = true)
    },
    test("the same when the timed-out swap was made by an instance that does not own the API") {
      rawLeftWaiting(timedOutOwns = false)
    },
    test("a build on a provider whose shutdown is queued, held by no slot, is refused and starts no initialize()") {
      val api  = OpenFeatureAPI.createIsolated()
      val old  = named("old")
      val next = named("next")
      ZIO.scoped {
        for {
          _     <- ZIO.succeed(old.gate.countDown())
          a     <- syncBuild(api, old, Some("a"), 10.seconds, owns = true)
          swap  <- a.setProvider(next).exit.fork
          _     <- entered(next)
          built <- ZIO.scoped(syncBuild(api, old, Some("c"), 10.seconds)).exit
          _     <- ZIO.succeed(next.gate.countDown())
          _     <- swap.join
          inits <- ZIO.succeed(old.inits.get())
          count <- settled(old)
        } yield assertTrue(buildQueued(built), inits == 1, count == 1)
      }
    },
    test("a swap to a provider a sibling's in-flight swap is replacing, held by no slot, is refused") {
      val api   = OpenFeatureAPI.createIsolated()
      val old   = named("old")
      val next  = named("next")
      val other = named("other")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { old.gate.countDown(); other.gate.countDown() }
          a       <- syncBuild(api, old, Some("a"), 10.seconds, owns = true)
          b       <- syncBuild(api, other, Some("b"), 10.seconds)
          swap    <- a.setProvider(next).exit.fork
          _       <- entered(next)
          refused <- b.setProvider(old).exit
          _       <- ZIO.succeed(next.gate.countDown())
          _       <- swap.join
          inits   <- ZIO.succeed(old.inits.get())
          count   <- settled(old)
          kept    <- ZIO.succeed(holds(api, "b", other))
        } yield assertTrue(queued(refused), inits == 1, count == 1, kept)
      }
    },
    test("a swap that passed its early check is refused as it binds once another swap has moved the last slot off") {
      val api   = OpenFeatureAPI.createIsolated()
      val old   = named("old")
      val next  = named("next")
      val other = named("other")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { old.gate.countDown(); other.gate.countDown() }
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          a       <- syncBuild(api, old, Some("a"), 10.seconds, owns = true)
          b       <- probedBuild(api, other, "b", holdAt(LifecycleProbe.Point.SwapBind, reached, release))
          // Slot a still holds old: b's swap to it is let through, and waits at its binding.
          toOld   <- b.setProvider(old).exit.fork
          _       <- reached.await
          swap    <- a.setProvider(next).exit.fork
          _       <- entered(next)
          _       <- release.succeed(())
          refused <- toOld.join
          kept    <- ZIO.succeed(holds(api, "b", other))
          _       <- ZIO.succeed(next.gate.countDown())
          _       <- swap.join
          inits   <- ZIO.succeed(old.inits.get())
          count   <- settled(old)
        } yield assertTrue(queued(refused), kept, inits == 1, count == 1)
      }
    },
    test("a swap off the default slot's provider claims it as a named slot's does") {
      val api     = OpenFeatureAPI.createIsolated()
      val shared  = named("shared")
      val failing = named("failing", Some("boom"))
      val next    = named("next")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { shared.gate.countDown(); next.gate.countDown() }
          a       <- syncBuild(api, shared, None, 10.seconds, owns = true)
          b       <- syncBuild(api, shared, Some("b"), 10.seconds)
          rolling <- a.setProvider(failing).exit.fork
          _       <- entered(failing)
          refused <- b.setProvider(next).exit
          _       <- ZIO.succeed(failing.gate.countDown())
          rolled  <- rolling.join
          count   <- settled(shared)
          wrapper = ManagedProvider.existing(shared).orNull
          kept <- ZIO.succeed((api.getProvider() eq wrapper) && holds(api, "b", shared))
        } yield assertTrue(queued(refused), rolled.isFailure, count == 0, kept)
      }
    },
    test(
      "a build replacing a provider another slot's swap in flight is moving off is refused, and the rollback keeps it"
    ) {
      val api     = OpenFeatureAPI.createIsolated()
      val shared  = named("shared")
      val failing = named("failing", Some("boom"))
      val retry   = named("retry")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed(shared.gate.countDown())
          a       <- syncBuild(api, shared, None, 10.seconds, owns = true)
          _       <- syncBuild(api, shared, Some("d1"), 10.seconds)
          rolling <- a.setProvider(failing).exit.fork
          _       <- entered(failing)
          build   <- building(api, retry, "d1")
          _       <- ZIO.succeed(failing.gate.countDown())
          rolled  <- rolling.join
          _       <- ZIO.succeed(retry.gate.countDown())
          built   <- build.join
          count   <- settled(shared)
          wrapper = ManagedProvider.existing(shared).orNull
          kept  <- ZIO.succeed((api.getProvider() eq wrapper) && holds(api, "d1", shared))
          inits <- ZIO.succeed(retry.inits.get())
        } yield assertTrue(rolled.isFailure, buildQueued(built), count == 0, kept, inits == 0)
      }
    },
    test("a swap off a provider a build replaced in another slot is refused until that build's provider initializes") {
      val api    = OpenFeatureAPI.createIsolated()
      val shared = named("shared")
      val retry  = named("retry")
      val next   = named("next")
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { shared.gate.countDown(); next.gate.countDown() }
          a       <- syncBuild(api, shared, None, 10.seconds, owns = true)
          _       <- syncBuild(api, shared, Some("d1"), 10.seconds)
          build   <- building(api, retry, "d1")
          refused <- a.setProvider(next).exit
          kept    <- ZIO.succeed(api.getProvider() eq ManagedProvider.existing(shared).orNull)
          _       <- ZIO.succeed(retry.gate.countDown())
          built   <- build.join
          retried <- onceReleased(a.setProvider(next))
          count   <- settled(shared)
        } yield assertTrue(queued(refused), kept, built.isSuccess, retried.isSuccess, count == 1)
      }
    },
    test("a swap to a provider a build replaced, held by no slot, is refused until that build's initialize() fails") {
      val api    = OpenFeatureAPI.createIsolated()
      val shared = named("shared")
      val other  = named("other")
      val retry  = named("retry", Some("boom"))
      ZIO.scoped {
        for {
          _       <- ZIO.succeed { shared.gate.countDown(); other.gate.countDown() }
          a       <- syncBuild(api, other, None, 10.seconds, owns = true)
          _       <- syncBuild(api, shared, Some("d1"), 10.seconds)
          build   <- building(api, retry, "d1")
          refused <- a.setProvider(shared).exit
          kept    <- ZIO.succeed(api.getProvider() eq ManagedProvider.existing(other).orNull)
          _       <- ZIO.succeed(retry.gate.countDown())
          built   <- build.join
          retried <- onceReleased(a.setProvider(shared))
          count   <- settled(shared)
        } yield assertTrue(queued(refused), kept, built.isFailure, retried.isSuccess, count == 0)
      }
    },
    test("a default client built on a provider a retry replaced is refused until that retry's initialize() fails") {
      buildOnReplacedWhileRetryInitializes(domain = None)
    },
    test("a client of another domain built on a provider a retry replaced is refused until the retry's call fails") {
      buildOnReplacedWhileRetryInitializes(domain = Some("d2"))
    },
    test("a build on a provider a timed-out retry replaced is refused until that retry's initialize() fails") {
      val api    = OpenFeatureAPI.createIsolated()
      val shared = named("shared")
      val retry  = named("retry", Some("boom"))
      ZIO.scoped {
        for {
          _        <- ZIO.succeed(shared.gate.countDown())
          _        <- syncBuild(api, shared, Some("d1"), 10.seconds)
          timedOut <- ZIO.scoped(syncBuild(api, retry, Some("d1"), 300.millis)).exit
          started  <- entered(retry)
          refused  <- ZIO.scoped(syncBuild(api, shared, Some("d2"), 10.seconds)).exit
          during   <- ZIO.succeed((shared.shutdowns.get(), shared.inits.get()))
          _        <- ZIO.succeed(retry.gate.countDown())
          retried  <- buildOnceReleased(api, shared, Some("d2"))
        } yield assertTrue(
          timedOut.isFailure,
          started,
          buildQueued(refused),
          during == (0, 1),
          retried == Exit.succeed(ProviderStatus.Ready)
        )
      }
    },
    test("a build replacing a provider with one that is already ready leaves no claim on it") {
      val api    = OpenFeatureAPI.createIsolated()
      val shared = named("shared")
      val ready  = named("ready")
      val next   = named("next")
      ZIO.scoped {
        for {
          _     <- ZIO.succeed { shared.gate.countDown(); ready.gate.countDown(); next.gate.countDown() }
          a     <- syncBuild(api, shared, None, 10.seconds, owns = true)
          _     <- syncBuild(api, shared, Some("d1"), 10.seconds)
          _     <- syncBuild(api, ready, Some("e"), 10.seconds)
          _     <- syncBuild(api, ready, Some("d1"), 10.seconds)
          moved <- a.setProvider(next).exit
        } yield assertTrue(moved.isSuccess)
      }
    },
    test("a failed swap's rollback binds the provider its own swap moved off, and leaves no claim behind") {
      val api     = OpenFeatureAPI.createIsolated()
      val old     = named("old")
      val failing = named("failing", Some("boom"))
      val next    = named("next")
      ZIO.scoped {
        for {
          _      <- ZIO.succeed { old.gate.countDown(); failing.gate.countDown(); next.gate.countDown() }
          a      <- syncBuild(api, old, Some("a"), 10.seconds, owns = true)
          failed <- a.setProvider(failing).exit
          back   <- ZIO.succeed(holds(api, "a", old))
          b      <- syncBuild(api, old, Some("b"), 10.seconds)
          // Swapping off old from another slot finds no claim of a's left.
          moved <- b.setProvider(next).exit
          count <- settled(old)
        } yield assertTrue(failed.isFailure, back, moved.isSuccess, count == 0)
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
