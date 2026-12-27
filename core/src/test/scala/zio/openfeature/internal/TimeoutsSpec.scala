package zio.openfeature.internal

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.openfeature.testsupport.LeakCheck
import zio.test._

object TimeoutsSpec extends ZIOSpecDefault {

  private val Bound = 100.millis

  private def elapsedOf[R, E, A](effect: ZIO[R, E, A]): ZIO[R, E, (A, Duration)] =
    for {
      start <- Clock.nanoTime
      a     <- effect
      end   <- Clock.nanoTime
    } yield (a, Duration.fromNanos(end - start))

  // A scope whose finalizer runs `effect` through `boundedFinalizer`, closed at once: the time the close took.
  private def closeTime[A](effect: Task[A], bound: Duration, onTimeout: UIO[Any] = ZIO.unit): UIO[Duration] =
    elapsedOf(ZIO.scoped(ZIO.addFinalizer(Timeouts.boundedFinalizer(effect, bound)(onTimeout)))).map(_._2)

  /** Where a timeout is called from. `run` runs the whole check there. */
  sealed private trait Region {
    def name: String
    def status: InterruptStatus
    def run[A](check: UIO[A]): UIO[A]
  }

  private object Interruptible extends Region {
    val name                          = "an interruptible region"
    val status: InterruptStatus       = InterruptStatus.Interruptible
    def run[A](check: UIO[A]): UIO[A] = check
  }

  private object Uninterruptible extends Region {
    val name                          = "an uninterruptible region"
    val status: InterruptStatus       = InterruptStatus.Uninterruptible
    def run[A](check: UIO[A]): UIO[A] = check.uninterruptible
  }

  private object InterruptedFinalizer extends Region {
    val name                          = "a finalizer of an interrupted fiber"
    val status: InterruptStatus       = InterruptStatus.Uninterruptible
    def run[A](check: UIO[A]): UIO[A] =
      for {
        result  <- Promise.make[Nothing, A]
        started <- Promise.make[Nothing, Unit]
        fiber   <- (started.succeed(()) *> ZIO.never).ensuring(check.intoPromise(result)).fork
        _       <- started.await
        _       <- fiber.interrupt
        a       <- result.await
      } yield a
  }

  private val Regions: List[Region] = List(Interruptible, Uninterruptible, InterruptedFinalizer)

  private val LongBound = 30.seconds
  private val Prompt    = 10.seconds

  private val boom     = new RuntimeException("boom")
  private val timedOut = new RuntimeException("timed out")

  // The outcome of `effect` under a 30-second bound, and how long it took to come back.
  private def bounded(region: Region, effect: IO[Throwable, Int]): UIO[(Exit[Throwable, Int], Duration)] =
    region.run(elapsedOf(Timeouts.failAfter(effect, LongBound, timedOut).exit))

  private def regionSuite(region: Region) =
    suite(s"called from ${region.name}")(
      test("a success comes back unchanged, before the bound") {
        bounded(region, ZIO.succeed(42)).map { case (exit, took) =>
          assertTrue(exit == Exit.succeed(42), took < Prompt)
        }
      },
      test("a failure comes back unchanged, before the bound") {
        bounded(region, ZIO.fail(boom)).map { case (exit, took) =>
          assertTrue(
            exit.causeOption.flatMap(_.failureOption).contains(boom),
            exit.causeOption.flatMap(_.dieOption).isEmpty,
            took < Prompt
          )
        }
      },
      test("a defect comes back unchanged, before the bound") {
        bounded(region, ZIO.die(boom)).map { case (exit, took) =>
          assertTrue(
            exit.causeOption.flatMap(_.dieOption).contains(boom),
            exit.causeOption.flatMap(_.failureOption).isEmpty,
            took < Prompt
          )
        }
      },
      test("an interruption comes back unchanged, before the bound") {
        bounded(region, ZIO.interrupt).map { case (exit, took) =>
          assertTrue(exit.causeOption.exists(_.isInterruptedOnly), took < Prompt)
        }
      },
      test("a hung blocking call is left behind at the bound, and nothing is left once it returns") {
        val latch = new CountDownLatch(1)
        (for {
          baseline <- LeakCheck.snapshot
          result   <- region.run(
            elapsedOf(
              Timeouts
                .failAfter(ZIO.attemptBlocking(latch.await(20, TimeUnit.SECONDS)).disconnect, Bound, timedOut)
                .exit
            )
          )
          _     <- ZIO.succeed(latch.countDown())
          leaks <- LeakCheck.awaitNoLeaks(baseline, 5.seconds)
          (exit, took) = result
        } yield assertTrue(
          exit.causeOption.flatMap(_.failureOption).contains(timedOut),
          took < Prompt,
          leaks.isEmpty
        ))
          .ensuring(ZIO.succeed(latch.countDown()))
      },
      test("the call sees the caller's fiber refs, and the caller keeps its interruptibility") {
        region.run(
          ZIO.scoped {
            for {
              ref    <- FiberRef.make("initial")
              kept   <- FiberRef.make("initial", join = (parent: String, _: String) => parent)
              _      <- ref.set("caller") *> kept.set("caller")
              before <- ZIO.checkInterruptible(s => ZIO.succeed(s))
              seen   <- Timeouts
                .failAfter(ref.get.zip(kept.get) <* ref.set("call") <* kept.set("call"), LongBound, timedOut)
                .either
              after     <- ZIO.checkInterruptible(s => ZIO.succeed(s))
              changed   <- ref.get
              unchanged <- kept.get
            } yield assertTrue(
              seen == Right(("caller", "caller")),
              changed == "call",
              unchanged == "caller",
              before == region.status,
              after == region.status
            )
          }
        )
      },
      test("within returns a value before the bound") {
        region.run(elapsedOf(Timeouts.within(ZIO.succeed(42), LongBound))).map { case (value, took) =>
          assertTrue(value.contains(42), took < Prompt)
        }
      },
      test("within is None at the bound, with the effect interrupted") {
        region.run(
          for {
            release     <- Promise.make[Nothing, Unit]
            interrupted <- Promise.make[Nothing, Unit]
            // Ends the wait if the effect cannot be interrupted, so that the test fails instead of hanging.
            safety <- (ZIO.sleep(20.seconds) *> release.succeed(())).interruptible.forkDaemon
            result <- elapsedOf(
              Timeouts.within(release.await.as(1).onInterrupt(interrupted.succeed(())), Bound)
            )
            wasInterrupted <- interrupted.isDone
            _              <- safety.interrupt
            (value, took) = result
          } yield assertTrue(value.isEmpty, wasInterrupted, took < Prompt)
        )
      }
    )

  def spec = suite("TimeoutsSpec")(
    suite("failAfter and within")(Regions.map(regionSuite): _*),
    suite("boundedFinalizer")(
      test("a shutdown that never returns does not hang the scope close past the bound, and leaves nothing behind") {
        val latch = new CountDownLatch(1)
        for {
          baseline <- LeakCheck.snapshot
          timedOut <- Promise.make[Nothing, Unit]
          took     <- closeTime(ZIO.attemptBlocking(latch.await()), Bound, timedOut.succeed(()))
          signal   <- timedOut.isDone
          _        <- ZIO.succeed(latch.countDown())
          leaks    <- LeakCheck.awaitNoLeaks(baseline, 5.seconds)
        } yield assertTrue(took < 2.seconds, signal, leaks.isEmpty)
      },
      test("a fast shutdown does not wait for the bound") {
        val ran = new AtomicBoolean(false)
        for {
          took <- closeTime(ZIO.attemptBlocking(ran.set(true)), 10.seconds)
        } yield assertTrue(took < 5.seconds, ran.get)
      },
      test("its value is returned, a failure is None, and a timeout is None after the callback") {
        val latch = new CountDownLatch(1)
        for {
          value    <- Timeouts.boundedFinalizer(ZIO.succeed(42), Bound)(ZIO.unit).uninterruptible
          failed   <- Timeouts.boundedFinalizer(ZIO.fail(new RuntimeException("boom")), Bound)(ZIO.unit).uninterruptible
          timedOut <- Ref.make(false)
          expired  <- Timeouts
            .boundedFinalizer(ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)), Bound)(timedOut.set(true))
            .uninterruptible
          signal <- timedOut.get
          _      <- ZIO.succeed(latch.countDown())
        } yield assertTrue(value.contains(42), failed.isEmpty, expired.isEmpty, signal)
      },
      test("it runs even from a finalizer whose fiber was interrupted") {
        val ran = new AtomicBoolean(false)
        for {
          started <- Promise.make[Nothing, Unit]
          fiber   <- ZIO
            .scoped(
              ZIO.addFinalizer(Timeouts.boundedFinalizer(ZIO.attemptBlocking(ran.set(true)), 5.seconds)(ZIO.unit)) *>
                started.succeed(()) *> ZIO.never
            )
            .fork
          _ <- started.await
          _ <- fiber.interrupt
        } yield assertTrue(ran.get)
      }
    ),
    suite("failAfter")(
      test("interrupted mid-wait, it leaves no timer fiber behind") {
        for {
          baseline <- LeakCheck.snapshot
          started  <- Promise.make[Nothing, Unit]
          fiber    <- Timeouts
            .failAfter(started.succeed(()) *> ZIO.never, 30.seconds, new RuntimeException("timed out"))
            .fork
          _     <- started.await
          _     <- fiber.interrupt
          leaks <- LeakCheck.awaitNoLeaks(baseline, 5.seconds)
        } yield assertTrue(leaks.isEmpty)
      }
    )
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ TestAspect.sequential
}
