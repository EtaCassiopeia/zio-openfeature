package zio.openfeature.internal

import dev.openfeature.sdk.ImmutableContext
import zio._
import zio.openfeature.EvictedInitBuildSpec.Gated
import zio.test._

import java.util.concurrent.{CountDownLatch, TimeUnit}

/** A shutdown that reaches the wrapper while the SDK holds an `initialize()` it was handed but has not started cancels
  * that call: when it enters, it fails without reaching the provider, so the provider is never initialized after its
  * shutdown. A call that entered first runs to its end, and a call no binding handed the SDK is not affected.
  */
object QueuedCallCancelSpec extends ZIOSpecDefault {

  private def open(name: String): Gated = { val g = new Gated(name, fails = false); g.gate.countDown(); g }

  // What a binding does before it hands the SDK the call: arm the attempt, then mark it submitted.
  private def handToSdk(wrapper: ManagedProvider): UIO[Unit] =
    ZIO.succeed(wrapper.submitted(wrapper.arm().attempt, replacing = false))

  private def initialize(wrapper: ManagedProvider): Task[Unit] =
    ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))

  /** Holds the first call that enters, after the wrapper has counted it, until `release`. */
  final private class Entered {
    val reached               = new CountDownLatch(1)
    val release               = new CountDownLatch(1)
    val probe: LifecycleProbe = new LifecycleProbe {
      def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
        case LifecycleProbe.Point.InitEntered if reached.getCount > 0 =>
          ZIO.attemptBlocking { reached.countDown(); release.await(30, TimeUnit.SECONDS) }.orDie.unit
        case _ => ZIO.unit
      }
    }
  }

  /** Records the name of every initialization point the wrapper passes. */
  final private class Recorded {
    val points                = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val probe: LifecycleProbe = new LifecycleProbe {
      def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
        case LifecycleProbe.Point.InitEntering   => ZIO.succeed(points.add("InitEntering")).unit
        case LifecycleProbe.Point.InitEntered    => ZIO.succeed(points.add("InitEntered")).unit
        case o: LifecycleProbe.Point.InitOutcome => ZIO.succeed(points.add(s"InitOutcome(ok=${o.ok})")).unit
        case LifecycleProbe.Point.InitReturned   => ZIO.succeed(points.add("InitReturned")).unit
        case _                                   => ZIO.unit
      }
    }
  }

  def spec = suite("QueuedCallCancel")(
    test("a shutdown cancels a call handed to the SDK that has not entered") {
      val p       = open("p")
      val wrapper = ManagedProvider(p)
      for {
        _        <- handToSdk(wrapper)
        queued   <- ZIO.succeed(wrapper.initQueued)
        _        <- ZIO.succeed(wrapper.shutdown())
        thrown   <- initialize(wrapper).flip
        outcome  <- wrapper.initOutcome.flip
        counters <- ZIO.succeed(
          (wrapper.initQueued, wrapper.initsInFlightAnywhere, wrapper.initsStarted, wrapper.initsEnded)
        )
      } yield assertTrue(
        queued,
        thrown.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize],
        outcome.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize],
        p.inits.get() == 0,
        p.shutdowns.get() == 1,
        counters == ((false, 0, 0L, 0L))
      )
    },
    test("a cancelled call records a failed outcome and never records that it entered") {
      val p        = open("p")
      val recorded = new Recorded
      val wrapper  = ManagedProvider(p, recorded.probe)
      for {
        _      <- handToSdk(wrapper)
        _      <- ZIO.succeed(wrapper.shutdown())
        _      <- initialize(wrapper).flip
        points <- ZIO.succeed(recorded.points.toArray.toList.map(_.toString))
      } yield assertTrue(points == List("InitEntering", "InitOutcome(ok=false)", "InitReturned"))
    },
    test("a wrapper shut down in an earlier cycle still cancels a call handed to the SDK after it") {
      val p       = open("p")
      val wrapper = ManagedProvider(p)
      for {
        _      <- ZIO.succeed(wrapper.shutdown())
        _      <- handToSdk(wrapper)
        _      <- ZIO.succeed(wrapper.shutdown())
        thrown <- initialize(wrapper).flip
      } yield assertTrue(
        thrown.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize],
        p.inits.get() == 0,
        p.shutdowns.get() == 1
      )
    },
    test("a call no binding handed to the SDK is not cancelled by an earlier shutdown") {
      val p       = open("p")
      val wrapper = ManagedProvider(p)
      for {
        _ <- ZIO.succeed(wrapper.shutdown())
        _ <- initialize(wrapper)
      } yield assertTrue(p.inits.get() == 1, p.shutdowns.get() == 1, wrapper.initsEnded == 1L)
    },
    test("a call that entered before the shutdown runs to its end") {
      val p       = open("p")
      val entered = new Entered
      val wrapper = ManagedProvider(p, entered.probe)
      for {
        _       <- handToSdk(wrapper)
        call    <- initialize(wrapper).fork
        reached <- ZIO.attemptBlocking(entered.reached.await(30, TimeUnit.SECONDS))
        _       <- ZIO.succeed(wrapper.shutdown())
        _       <- ZIO.succeed(entered.release.countDown())
        ended   <- call.join.either
      } yield assertTrue(
        reached,
        ended.isRight,
        p.inits.get() == 1,
        p.shutdowns.get() == 1,
        wrapper.initsEnded == 1L
      )
    },
    test("after a cancelled call, the next call handed to the SDK initializes the provider") {
      val p       = open("p")
      val wrapper = ManagedProvider(p)
      for {
        _       <- handToSdk(wrapper)
        _       <- ZIO.succeed(wrapper.shutdown())
        _       <- initialize(wrapper).flip
        before  <- ZIO.succeed(Bound.Managed(wrapper).nameReadable)
        _       <- handToSdk(wrapper)
        _       <- initialize(wrapper)
        outcome <- wrapper.initOutcome.either
        after   <- ZIO.succeed(Bound.Managed(wrapper).nameReadable)
      } yield assertTrue(
        !before,
        after,
        outcome.isRight,
        p.inits.get() == 1,
        wrapper.initsStarted == 1L,
        wrapper.initsEnded == 1L
      )
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
