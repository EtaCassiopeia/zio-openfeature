package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.{ErrorCode, ProviderState}
import zio.openfeature.optimizely.trace.Run.FactoryBuilt
import zio.test._

import java.time.Duration.ofMillis

/** Scenarios 6 and 7 of the modeling brief: what counts as a successful fetch, and a provider that serves while it
  * closes or is closed twice.
  */
object FetchAndClose {

  private val Impatient = FactoryBuilt.copy(staleAfter = ofMillis(300))

  private val pageKeepsReady =
    Scenario(
      "page_keeps_ready",
      "D-2: half a datafile, then an HTML page with 200 and 304s after it; the provider stays READY",
      Impatient
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      run.service.servesHalf()
      run.awaitAny("ExecuteUnusable", times = 2)
      run.service.servesPage()
      run.awaitPolls(8)
      val state = run.provider.getState
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        state == ProviderState.READY,
        run.arg("poller", "ExecuteNotModified", "rejectedStored") == "true",
        !run.events("watchdog").contains("TickEmitStale")
      )
    }

  private val pageEndsStale =
    Scenario("page_ends_stale", "D-2: the provider is STALE, and an HTML page makes it READY", Impatient)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      run.service.fails()
      run.awaitAny("TickEmitStale")
      run.service.servesPage()
      run.awaitAny("TickEmitReady")
      run.breaks("RecoveryHonest")
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private val oldDatafileAtStart =
    Scenario(
      "old_datafile_at_start",
      "D-24: the service has failed for longer than staleAfter when initialize() starts",
      FactoryBuilt.copy(staleAfter = ofMillis(400))
    )(_.serves("r1")) { run =>
      run.awaitPolls(2)
      run.service.fails()
      run.awaitAny("ExecuteFailed", times = 7)
      val failure = run.register().ended()
      run.awaitAny("TickReadClock")
      val state = run.provider.getState
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(failure.isEmpty, state == ProviderState.READY)
    }

  private val conversionIsLost =
    Scenario("conversion_lost", "D-17: track() while shutdown() closes the event handler", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val close   = run.hold("d1", "CloseEventHandler")
      val down    = run.shutdown()
      close.reached()
      val conversion = run.track().result()
      close.release()
      down.result(): Unit
      run.breaks("TrackNotLost")
      run.finish()
      assertTrue(failure.isEmpty, conversion.isRight, run.arg("t1", "TrackReadState", "saw") == "READY")
    }

  private val trackOnClosedClient =
    Scenario(
      "track_on_closed_client",
      "D-17: a whole shutdown() right after track() has passed the state gate",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      val config  = run.hold("t1", "TrackReadConfig")
      val track   = run.track()
      config.reached()
      run.shutdown().result(): Unit
      config.release()
      val conversion = track.result()
      run.breaks("TrackDocumentedError")
      run.finish()
      assertTrue(failure.isEmpty, conversion.swap.exists(_.getMessage.contains("Connection pool shut down")))
    }

  private val evaluationOnClosedClient =
    Scenario(
      "evaluation_on_closed_client",
      "D-18: a whole shutdown() right before an evaluation asks for its decision",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val failure    = run.register().ended()
      val decide     = run.hold("e1", "DecideDecide")
      val evaluation = run.evaluate()
      decide.reached()
      run.shutdown().result(): Unit
      decide.release()
      val answer = evaluation.result()
      run.breaks("EvaluationAnswer")
      run.finish()
      assertTrue(
        failure.isEmpty,
        answer.map(_.getErrorCode) == Right(ErrorCode.GENERAL),
        answer.exists(_.getErrorMessage.contains("Connection pool shut down"))
      )
    }

  private val secondShutdownIsStuck =
    Scenario(
      "second_shutdown_stuck",
      "D-19: the SDK shuts down, evaluations fill the queue, the scope's finalizer gives up after 10 s",
      FactoryBuilt.copy(queueCapacity = 2)
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      val close   = run.hold("d1", "CloseEventHandler")
      run.replace()
      close.reached()
      val answers = List.fill(3)(run.evaluate().result())
      val started = System.nanoTime()
      run.release().result(): Unit
      val seconds = (System.nanoTime() - started) / 1000000000L
      close.release()
      run.awaitShutdown("d1")
      run.breaks("NoStuckClose")
      run.finish()
      assertTrue(
        failure.isEmpty,
        answers.forall(_.map(_.getValue) == Right("lifecycle-on")),
        seconds >= 10L,
        run.events("d2").last == "ShutdownTakeHandle"
      )
    }

  private val closeTimesOut =
    Scenario(
      "close_times_out",
      "the event endpoint does not answer, so the consumer outlives closeTimeout and is interrupted",
      FactoryBuilt.copy(batchSize = 1, closeTimeout = ofMillis(400), synchronousDispatch = true)
    ) { service =>
      service.serves("r1")
      service.hangsOnEvents()
    } { run =>
      val failure = run.register().ended()
      run.evaluate().result(): Unit
      run.awaitAny("ConsumeItem")
      run.shutdown().result(): Unit
      run.awaitAny("ConsumerInterrupted")
      run.finish()
      assertTrue(failure.isEmpty, run.events("d1").contains("CloseEventProcessorTimeout"))
    }

  private val pollIsAborted =
    Scenario("poll_aborted", "shutdown() while the body of a new datafile arrives slowly", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      run.awaitPolls(2)
      run.service.dribbles("r2", millis = 8000)
      run.until("the head of the answer is there")(run.arg("poller", "ExecuteUsable", "revision") == "r2")
      run.shutdown().result(): Unit
      run.awaitAny("PollAborted")
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private val secondStartIsSilent =
    Scenario(
      "second_start_does_nothing",
      "the provider is registered again before the SDK's shutdown() of the first registration has begun",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val first    = run.register().ended()
      val shutdown = run.hold("d1", "ShutdownStoreLifecycle")
      run.replace()
      shutdown.reached()
      val second = run.register().ended()
      shutdown.release()
      run.awaitShutdown("d1")
      run.finish()
      assertTrue(
        first.isEmpty,
        second.isEmpty,
        run.events("i2").contains("InitializeCasFailed"),
        run.provider.getState == ProviderState.NOT_READY
      )
    }

  private val closedTwice =
    Scenario(
      "finalizer_meets_sdk",
      "the SDK and the scope's finalizer shut down at the same moment, with evaluations; no thread is held",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val failure = run.register().ended()
      run.together(
        () => run.replace(),
        () => run.finalizer(),
        () => run.evaluation(),
        () => run.evaluation(),
        () => run.conversion()
      ): Unit
      run.awaitShutdown("d1")
      run.awaitShutdown("d2")
      run.finish()
      assertTrue(failure.isEmpty, run.provider.getState == ProviderState.NOT_READY)
    }

  val all: List[Spec[Any, Throwable]] = List(
    pageKeepsReady,
    pageEndsStale,
    oldDatafileAtStart,
    conversionIsLost,
    trackOnClosedClient,
    evaluationOnClosedClient,
    secondShutdownIsStuck,
    closeTimesOut,
    pollIsAborted,
    secondStartIsSilent,
    closedTwice
  )
}
