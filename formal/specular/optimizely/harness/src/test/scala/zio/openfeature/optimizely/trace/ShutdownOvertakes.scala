package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ProviderState
import zio.openfeature.optimizely.trace.Run.{CallerManaged, FactoryBuilt}
import zio.test._

import java.time.Duration.ofMillis
import java.util.concurrent.RejectedExecutionException

/** Scenario 1 of the modeling brief: a shutdown overtakes `initialize()`. */
object ShutdownOvertakes {

  private val duringWait =
    Scenario("shutdown_during_wait", "D-3: the scope closes while initialize() waits for a datafile", FactoryBuilt)(
      _.fails()
    ) { run =>
      val i1 = run.register().waiting()
      run.release().result(): Unit
      val failure = i1.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(failure.isEmpty, run.events("i1").contains("AbortForShutdownStoreState"))
    }

  private val abortRemovesHandler =
    Scenario(
      "abort_removes_handler",
      "D-3: the overtaken initialize() removes its handler before shutdown() looks for it",
      FactoryBuilt
    )(_.fails()) { run =>
      val takeHandle = run.hold("d1", "ShutdownTakeHandle")
      val i1         = run.register().waiting()
      val down       = run.shutdown()
      takeHandle.reached()
      val failure = i1.ended()
      takeHandle.release()
      down.result(): Unit
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(
        failure.isEmpty,
        run.arg("i1", "AbortForShutdownRemove", "removed") == "true",
        run.arg("d1", "ShutdownTakeHandle", "took") == "none"
      )
    }

  private val beforeHandleIsStored =
    Scenario(
      "shutdown_before_handle",
      "D-3: a whole shutdown() between the registration of the handler and the store of its id",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val storeHandle = run.hold("i1", "InitializeStoreHandle")
      val i1          = run.register()
      storeHandle.reached()
      run.shutdown().result(): Unit
      storeHandle.release()
      val failure = i1.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(failure.isEmpty, run.arg("i1", "InitializeCheckRegistered", "saw") == "ShutDown")
    }

  private val retryLoses =
    Scenario(
      "retry_loses_to_shutdown",
      "D-3: shutdown() wins the race for the lifecycle transition of a retry",
      FactoryBuilt.copy(initWait = ofMillis(300))
    )(_.fails()) { run =>
      val first      = run.register().ended()
      val transition = run.hold("i2", "InitializeCasFailed")
      val i2         = run.retry()
      transition.reached()
      run.shutdown().result(): Unit
      transition.release()
      val second = i2.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(first.isDefined, second.isEmpty, run.arg("i2", "InitializeCasFailed", "won") == "false")
    }

  private val beforeSchedule =
    Scenario(
      "shutdown_before_schedule",
      "D-4: a whole shutdown() between the publication of the watchdog and its first schedule",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val schedule = run.hold("i1", "StartWatchdogSchedule")
      val i1       = run.register()
      schedule.reached()
      run.shutdown().result(): Unit
      schedule.release()
      val failure = i1.ended()
      run.breaks("NoRejectedExecution")
      run.finish()
      assertTrue(failure.exists(_.isInstanceOf[RejectedExecutionException]))
    }

  private val beforeIsValid =
    Scenario(
      "shutdown_before_isvalid",
      "D-5: a whole shutdown() between the lifecycle check after the wait and isValid",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val isValid = run.hold("i1", "InitializeCallIsValid")
      val i1      = run.register()
      isValid.reached()
      run.shutdown().result(): Unit
      isValid.release()
      val failure = i1.ended()
      run.breaks("NoClosedClientError")
      run.finish()
      assertTrue(failure.exists(_.getMessage.contains("Connection pool shut down")))
    }

  private val readyIsStored =
    Scenario(
      "ready_after_shutdown",
      "D-6: a whole shutdown() right before initialize() stores READY; an evaluation passes the state gate",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val storeReady = run.hold("i1", "InitializeStoreReady")
      val checkReady = run.hold("i1", "InitializeCheckReady")
      val i1         = run.register()
      storeReady.reached()
      run.shutdown().result(): Unit
      storeReady.release()
      checkReady.reached()
      run.observe("lifecycle", "stateRef")
      run.breaksNow("NeverReadyAfterShutdown")
      val state = run.provider.getState
      run.evaluate().result(): Unit
      checkReady.release()
      val failure = i1.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(
        state == ProviderState.READY,
        run.arg("e1", "DecideReadState", "saw") == "READY",
        failure.isEmpty,
        run.events("i1").contains("InitializeUndoReady")
      )
    }

  private val watchdogIsStopped =
    Scenario(
      "initialize_stops_watchdog",
      "shutdown() begins before initialize() looks at the lifecycle for the last time",
      FactoryBuilt
    )(_.serves("r1")) { run =>
      val checkWatchdog = run.hold("i1", "InitializeCheckWatchdog")
      val takeWatchdog  = run.hold("d1", "ShutdownStopWatchdogTake")
      val i1            = run.register()
      checkWatchdog.reached()
      val down = run.shutdown()
      takeWatchdog.reached()
      checkWatchdog.release()
      val failure = i1.ended()
      takeWatchdog.release()
      down.result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        run.events("i1").contains("InitializeStopWatchdogShut"),
        run.arg("d1", "ShutdownStopWatchdogTake", "had") == "false"
      )
    }

  private val insideIsValid =
    Scenario(
      "shutdown_during_isvalid",
      "D-16: caller-managed, shutdown() while initialize() waits inside isValid",
      CallerManaged
    )(_.fails()) { run =>
      val i1 = run.register().insideIsValid()
      run.shutdown().result(): Unit
      run.breaksAtRest("WaitReleasedByShutdown")
      // The call would otherwise wait for the SDK's 10 seconds.
      run.service.serves("r1")
      val failure = i1.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private val readyIsStoredByCaller =
    Scenario(
      "ready_after_shutdown_caller",
      "D-6: caller-managed, a whole shutdown() already before the second isValid",
      CallerManaged
    )(_.serves("r1")) { run =>
      val beforeWait = run.hold("i1", "InitializeAwait")
      val checkReady = run.hold("i1", "InitializeCheckReady")
      val i1         = run.register()
      beforeWait.reached()
      val isValid = run.hold("i1", "InitializeCallIsValid")
      beforeWait.release()
      isValid.reached()
      run.shutdown().result(): Unit
      isValid.release()
      checkReady.reached()
      run.breaksNow("NeverReadyAfterShutdown")
      val state = run.provider.getState
      checkReady.release()
      val failure = i1.ended()
      run.breaks("OvertakenInitThrows", "NoFalseReady")
      run.finish()
      assertTrue(state == ProviderState.READY, failure.isEmpty)
    }

  val all: List[Spec[Any, Throwable]] = List(
    duringWait,
    abortRemovesHandler,
    beforeHandleIsStored,
    retryLoses,
    beforeSchedule,
    beforeIsValid,
    readyIsStored,
    readyIsStoredByCaller,
    watchdogIsStopped,
    insideIsValid
  )
}
