package zio.openfeature.optimizely.trace

import zio.openfeature.optimizely.trace.Run.{CallerManaged, FactoryBuilt}
import zio.test._

import java.time.Duration.ofMillis
import java.util.concurrent.locks.LockSupport
import scala.util.Random

/** No thread is held here, so nobody knows in advance how the races end. The seed only sets the delays. */
object Races {

  private def pause(random: Random, maxMillis: Int): Unit = Thread.sleep(random.nextInt(maxMillis).toLong)

  /** What an overtaken or a failed `initialize()` may leave behind. */
  private def known(failure: Option[Throwable]): Boolean =
    failure.forall { t =>
      val message = String.valueOf(t.getMessage)
      List("did not load", "invalid configuration", "was shut down", "Connection pool shut down").exists(
        message.contains
      ) ||
      t.isInstanceOf[java.util.concurrent.RejectedExecutionException]
    }

  /** Odd seeds shut down within half a millisecond of the first datafile, even ones at any time around it. */
  private def startAndShutdown(seed: Int) =
    Scenario(
      s"race_start_and_shutdown_$seed",
      "the datafile, initialize() and two shutdown() calls meet",
      FactoryBuilt
    )(_.serves("r1", delayMillis = 60)) { run =>
      val random                    = new Random(seed.toLong)
      def aroundTheDatafile(): Unit =
        if (seed % 2 == 0) pause(random, 120)
        else {
          run.spinUntil("ExecuteUsable")
          LockSupport.parkNanos(random.nextInt(500000).toLong)
        }
      val i1 = run.registerInBackground()
      run.together(
        () => { aroundTheDatafile(); run.provider.shutdown() },
        () => { aroundTheDatafile(); run.finalizer() },
        () => { aroundTheDatafile(); run.evaluation() },
        () => { aroundTheDatafile(); run.conversion() }
      ): Unit
      val failure = i1.ended()
      run.finish()
      assertTrue(known(failure))
    }

  private def callsAndShutdown(seed: Int) =
    Scenario(
      s"race_calls_and_shutdown_$seed",
      "evaluations and conversions of six threads while two threads shut down",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      val calls   = List.fill(4)(() => (1 to 3).foreach(_ => run.evaluation()))
      val tracks  = List.fill(2)(() => (1 to 3).foreach(_ => run.conversion()))
      val downs   = List(() => { Thread.sleep(0L, 200000 * seed); run.provider.shutdown() }, () => run.finalizer())
      run.together(calls ++ tracks ++ downs: _*): Unit
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private def changesAndTicks(seed: Int) =
    Scenario(
      s"race_changes_and_ticks_$seed",
      "revisions, failures and pages come and go under a short staleAfter, with evaluations, until shutdown()",
      FactoryBuilt.copy(polling = Some(ofMillis(50)), staleAfter = ofMillis(150))
    )(_.serves("r1")) { run =>
      val random  = new Random(seed.toLong)
      val failure = run.registerInBackground().ended()
      (2 to 5).foreach { n =>
        run.service.serves(s"r$n")
        run.together(() => run.evaluation(), () => run.conversion()): Unit
        pause(random, 120)
        if (random.nextBoolean()) run.service.fails() else run.service.servesPage()
        run.together(() => run.evaluation(), () => run.evaluation()): Unit
        Thread.sleep(100L + random.nextInt(150))
      }
      run.together(() => run.provider.shutdown(), () => run.evaluation(), () => run.evaluation()): Unit
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private def cycles(seed: Int) =
    Scenario(
      s"race_cycles_$seed",
      "caller-managed: registrations and replacements follow each other while revisions change",
      CallerManaged.copy(polling = Some(ofMillis(50)), overlapInits = true)
    )(_.serves("r1", delayMillis = 30)) { run =>
      val random = new Random(seed.toLong)
      val calls  = (1 to 4).map { n =>
        val call = run.registerInBackground()
        pause(random, 40)
        run.service.serves(s"r${n + 1}")
        run.replace()
        call
      }
      val last     = run.registerInBackground()
      val failures = (calls :+ last).map(_.ended())
      run.finish()
      assertTrue(failures.forall(known))
    }

  /** Three of each kind, or as many as `ZOF_RACE_SEEDS` says. */
  private val seeds = sys.env.get("ZOF_RACE_SEEDS").fold(3)(_.toInt)

  val all: List[Spec[Any, Throwable]] =
    (1 to seeds).toList.flatMap { seed =>
      List(startAndShutdown(seed), callsAndShutdown(seed), changesAndTicks(seed), cycles(seed))
    }
}
