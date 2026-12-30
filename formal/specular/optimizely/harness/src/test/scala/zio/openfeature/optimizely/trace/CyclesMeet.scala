package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ProviderState
import zio.openfeature.optimizely.trace.Run.CallerManaged
import zio.test._

/** Scenario 2 of the modeling brief: two cycles of a caller-managed provider share one set of atomics. */
object CyclesMeet {

  private val Overlapping = CallerManaged.copy(overlapInits = true)

  private val insideIsValid =
    Scenario(
      "cycles_meet_in_isvalid",
      "D-12: the first initialize() waits inside isValid, shutdown(), the next initialize(), the datafile",
      Overlapping
    )(_.fails()) { run =>
      val i1 = run.registerInBackground().insideIsValid()
      run.replace()
      run.awaitShutdown("d1")
      val i2 = run.registerInBackground().insideIsValid()
      // The first call stores its revision and READY in the second cycle, before the second call does.
      val storeRevision = run.hold("i2", "InitializeStoreRevision")
      run.service.serves("r1")
      val first = i1.ended()
      storeRevision.release()
      val second = i2.ended()
      run.awaitPolls(2)
      run.service.serves("r2")
      run.awaitAny("HandlerEmit")
      run.shutdown().result(): Unit
      run.breaks("CycleIsolation")
      run.finish()
      assertTrue(first.isEmpty, second.isEmpty, run.arg("i1", "InitializeCheckWaited", "saw") == "Initialized")
    }

  private val handleIsOverwritten =
    Scenario(
      "old_call_overwrites_handle",
      "D-12: the first initialize() stores its handler's id after the next one did",
      Overlapping
    )(_.serves("r1")) { run =>
      val storeHandle = run.hold("i1", "InitializeStoreHandle")
      val i1          = run.registerInBackground()
      storeHandle.reached()
      run.replace()
      run.awaitShutdown("d1")
      val second = run.registerInBackground().ended()
      storeHandle.release()
      val first = i1.ended()
      run.awaitPolls(2)
      run.service.serves("r2")
      run.awaitAny("HandlerEmit", times = 2)
      run.shutdown().result(): Unit
      run.breaksAtRest("HandlerRemovedOnce")
      run.breaks("CycleIsolation")
      run.finish()
      assertTrue(first.isEmpty, second.isEmpty, run.arg("d2", "ShutdownTakeHandle", "took") == "i1")
    }

  /** The first cycle is READY. Its `shutdown()` is held before `step` until the next cycle is READY. */
  private def lateShutdown(name: String, note: String, step: String) =
    Scenario(name, note, Overlapping)(_.serves("r1")) { run =>
      val first = run.register().ended()
      val rest  = run.hold("d1", step)
      run.replace()
      rest.reached()
      val second = run.register().ended()
      rest.release()
      run.awaitShutdown("d1")
      run.observe("lifecycle", "stateRef", "notificationHandle", "handlers")
      run.breaks("CycleIsolation")
      run.finish()
      assertTrue(
        first.isEmpty,
        second.isEmpty,
        run.provider.getState == ProviderState.NOT_READY
      )
    }

  private val latchIsReleased = lateShutdown(
    "old_shutdown_releases_latch",
    "D-13: the rest of shutdown(), from its read of the latch, runs in the next cycle",
    "ShutdownReadLatch"
  )

  private val handlerIsRemoved = lateShutdown(
    "old_shutdown_removes_handler",
    "D-13: shutdown() removes the handler of the next cycle",
    "ShutdownTakeHandle"
  )

  private val readyIsOverwritten = lateShutdown(
    "old_shutdown_stores_not_ready",
    "D-13: shutdown() stores NOT_READY over the next cycle's READY",
    "ShutdownStoreState"
  )

  private val handlerCrosses =
    Scenario(
      "old_handler_in_new_cycle",
      "D-14: a handler of the first cycle announces its change in the second one",
      CallerManaged
    )(_.serves("r1")) { run =>
      val first = run.register().ended()
      run.awaitPolls(2)
      val readCurrent = run.hold("poller", "HandlerReadCurrent")
      run.service.serves("r2")
      readCurrent.reached()
      run.replace()
      run.awaitShutdown("d1")
      // It waits at P:136 for the notification to end.
      val i2 = run.register()
      run.awaitStep("i2", "InitializeClearRevision")
      readCurrent.release()
      val second = i2.ended()
      run.breaks("NoCrossEvent")
      run.finish()
      assertTrue(first.isEmpty, second.isEmpty, run.events("poller").count(_ == "HandlerEmit") == 1)
    }

  private val latchIsShared =
    Scenario(
      "old_call_takes_new_latch",
      "found by the model: a handler of the first cycle opens the latch of the second one",
      Overlapping
    )(_.fails()) { run =>
      val readLatch  = run.hold("i1", "InitializeReadLatch")
      val addHandler = run.hold("i2", "InitializeAddHandlerLock")
      val i1         = run.registerInBackground()
      readLatch.reached()
      run.replace()
      run.awaitShutdown("d1")
      val i2 = run.registerInBackground()
      addHandler.reached()
      // The first call reads the latch that the second one has just made, and its handler is the first to run.
      readLatch.release()
      i1.insideIsValid(): Unit
      addHandler.release()
      i2.insideIsValid(): Unit
      // Both calls leave isValid with the datafile, and would open the same latch while the handler does.
      val openLatch = List("i1", "i2").map(run.hold(_, "InitializeOpenLatch"))
      run.service.serves("r1")
      run.awaitAny("HandlerOpenLatch")
      openLatch.foreach(_.release())
      val failures = List(i1.ended(), i2.ended())
      run.breaks("LatchIsolation")
      run.finish()
      assertTrue(failures.forall(_.isEmpty), run.arg("i1", "InitializeReadLatch", "latch") == "i2")
    }

  val all: List[Spec[Any, Throwable]] = List(
    insideIsValid,
    handleIsOverwritten,
    latchIsReleased,
    handlerIsRemoved,
    readyIsOverwritten,
    handlerCrosses,
    latchIsShared
  )
}
