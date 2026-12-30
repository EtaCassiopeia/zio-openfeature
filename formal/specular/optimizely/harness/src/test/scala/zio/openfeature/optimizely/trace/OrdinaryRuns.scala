package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ErrorCode
import zio.openfeature.optimizely.trace.Run.{CallerManaged, FactoryBuilt}
import zio.test._

import java.time.Duration.ofMillis

/** The paths that work, and the documented failures. No thread is held here. */
object OrdinaryRuns {

  private val lifecycle =
    Scenario("lifecycle", "slow first datafile, a change, evaluations, a conversion, shutdown", FactoryBuilt)(
      _.serves("r1", delayMillis = 150)
    ) { run =>
      val failure = run.register().ended()
      val first   = run.evaluate().result()
      run.service.serves("r2")
      run.awaitAny("HandlerEmit")
      val conversion = run.track().result()
      val second     = run.evaluate().result()
      run.shutdown().result(): Unit
      val afterwards = run.evaluate().result()
      run.finish()
      assertTrue(
        failure.isEmpty,
        first.map(_.getValue) == Right("lifecycle-on"),
        conversion.isRight,
        second.map(_.getValue) == Right("lifecycle-on"),
        afterwards.map(_.getErrorCode) == Right(ErrorCode.PROVIDER_NOT_READY)
      )
    }

  private val datafileFirst =
    Scenario("datafile_first", "the datafile is there before the registration; the SDK shuts down", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      run.awaitPolls(2)
      val failure = run.registerInBackground().ended()
      val answer  = run.evaluate().result()
      run.replace()
      run.awaitShutdown("d1")
      run.finish()
      assertTrue(
        failure.isEmpty,
        answer.map(_.getValue) == Right("lifecycle-on"),
        run.events("i1").contains("InitializeOpenLatch")
      )
    }

  private val noWatchdog =
    Scenario("no_watchdog", "no poll interval, hence no watchdog; the scope closes", FactoryBuilt.copy(polling = None))(
      _.serves("r1", delayMillis = 100)
    ) { run =>
      val failure = run.register().ended()
      val answer  = run.evaluate().result()
      run.release().result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        answer.map(_.getValue) == Right("lifecycle-on"),
        run.arg("d1", "ShutdownStopWatchdogTake", "had") == "false"
      )
    }

  private val staleAndBack =
    Scenario(
      "stale_and_back",
      "the service answers 500, drops connections and hangs, then recovers",
      FactoryBuilt.copy(staleAfter = ofMillis(600), requestTimeout = ofMillis(250))
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      run.service.fails()
      run.awaitPolls(2)
      run.service.resets()
      run.awaitPolls(2)
      run.service.hangs()
      run.awaitAny("TickEmitStale")
      val whileStale = run.evaluate().result()
      run.track().result(): Unit
      run.service.serves("r1")
      run.awaitAny("TickEmitReady")
      val afterwards = run.evaluate().result()
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        whileStale.map(_.getValue) == Right("lifecycle-on"),
        afterwards.map(_.getValue) == Right("lifecycle-on"),
        run.arg("watchdog", "TickCasStale", "won") != null
      )
    }

  private val startTimesOut =
    Scenario(
      "start_times_out",
      "no datafile within initWait, twice; the third start succeeds",
      FactoryBuilt.copy(initWait = ofMillis(1000))
    )(_.fails(503)) { run =>
      val first  = run.register().ended()
      val second = run.retry().ended()
      run.service.serves("r1")
      val third  = run.retry().ended()
      val answer = run.evaluate().result()
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        first.exists(_.getMessage.contains("did not load")),
        second.exists(_.getMessage.contains("did not load")),
        third.isEmpty,
        answer.map(_.getValue) == Right("lifecycle-on")
      )
    }

  private val singleUse =
    Scenario("single_use", "a factory-built provider is registered again after its shutdown", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val first = run.register().ended()
      run.replace()
      run.awaitShutdown("d1")
      val second = run.register().ended()
      run.finish()
      assertTrue(first.isEmpty, second.exists(_.getMessage.startsWith("OptimizelyFeatureProvider was shut down")))
    }

  private val twoCycles =
    Scenario("two_cycles", "a caller-managed client outlives two registrations", CallerManaged)(
      _.serves("r1", delayMillis = 100)
    ) { run =>
      val first = run.register().ended()
      run.service.serves("r2")
      run.awaitAny("HandlerEmit")
      run.replace()
      run.awaitShutdown("d1")
      val second = run.register().ended()
      run.service.serves("r3")
      run.awaitAny("HandlerEmit", times = 2)
      run.shutdown().result(): Unit
      run.ownerCloses()
      run.finish()
      assertTrue(first.isEmpty, second.isEmpty, run.events("i2").contains("InitializeNewLatch"))
    }

  private val blockingTimeout =
    Scenario(
      "blocking_timeout",
      "caller-managed: the SDK's own wait and initWait pass without a datafile; the retry succeeds",
      CallerManaged.copy(blockingTimeout = ofMillis(300), initWait = ofMillis(300))
    )(_.fails()) { run =>
      val first = run.register().ended()
      run.service.serves("r1")
      run.awaitAny("SendBegin")
      val second = run.retry().ended()
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        first.exists(_.getMessage.contains("did not load")),
        run.events("i1").contains("SdkBlockingTimeout"),
        second.isEmpty
      )
    }

  val all: List[Spec[Any, Throwable]] =
    List(lifecycle, datafileFirst, noWatchdog, staleAndBack, startTimesOut, singleUse, twoCycles, blockingTimeout)
}
