package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ErrorCode
import zio.openfeature.optimizely.trace.Run.{CallerManaged, FactoryBuilt}
import zio.test._

import java.time.Duration.ofMillis

/** Scenario 3 of the modeling brief: a failed `initialize()` that `failInitialize` does not handle. */
object FailedStarts {

  private val interrupted =
    Scenario("interrupted_start", "D-7: an interrupt while initialize() waits; the retry does nothing", FactoryBuilt)(
      _.fails()
    ) { run =>
      val i1 = run.register().waiting()
      i1.interrupt()
      val first = i1.ended()
      run.breaksAtRest("RetryNotSilent")
      run.service.serves("r1")
      run.awaitAny("HandlerReadCurrent")
      val second = run.retry().ended()
      val answer = run.evaluate().result()
      run.breaks("NoFalseReady")
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        first.exists(_.isInstanceOf[InterruptedException]),
        second.isEmpty,
        answer.map(_.getErrorCode) == Right(ErrorCode.PROVIDER_NOT_READY)
      )
    }

  private val interruptedInsideIsValid =
    Scenario(
      "interrupted_isvalid",
      "caller-managed: the SDK swallows an interrupt inside isValid, and initialize() goes on",
      CallerManaged
    )(_.fails()) { run =>
      val i1 = run.register().insideIsValid()
      i1.interrupt()
      i1.waiting(): Unit
      run.service.serves("r1")
      val failure = i1.ended()
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(failure.isEmpty, run.events("i1").contains("InterruptInitialize"))
    }

  private val interruptedTwice =
    Scenario(
      "interrupted_twice",
      "caller-managed: two interrupts inside isValid; the read of the revision waits for the SDK's timeout",
      CallerManaged.copy(blockingTimeout = ofMillis(700))
    )(_.fails()) { run =>
      val setOptimizelyConfig = run.hold("poller", "SetConfigOptimizely")
      run.service.serves("r1", Service.DatafileWithTwins)
      setOptimizelyConfig.reached()
      val beforeWait = run.hold("i1", "InitializeAwait")
      val i1         = run.register().insideIsValid()
      i1.interrupt()
      beforeWait.reached()
      beforeWait.release()
      run.awaitStep("i1", "InitializeCheckWaited")
      i1.insideIsValid().interrupt()
      val failure = i1.ended()
      setOptimizelyConfig.release()
      run.awaitPolls(2)
      run.service.serves("r2")
      run.awaitStep("poller", "HandlerReadCurrent", times = 2)
      run.breaksAtRest("EveryServedChangeAnnounced")
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        run.events("i1").count(_ == "InterruptInitialize") == 2,
        run.events("i1").contains("SdkBlockingTimeout"),
        run.arg("i1", "InitializeReadRevision", "revision") == "none"
      )
    }

  private val clientIsClosed =
    Scenario(
      "owner_closes_client",
      "D-7: the owner of a caller-managed client closes it before isValid; the retry does nothing",
      CallerManaged
    )(_.serves("r1")) { run =>
      run.awaitPolls(2)
      val isValid = run.hold("i1", "InitializeCallIsValid")
      val i1      = run.register()
      isValid.reached()
      run.ownerCloses()
      isValid.release()
      val first = i1.ended()
      run.breaksNow("RetryNotSilent")
      val second = run.retry().ended()
      run.breaks("NoFalseReady")
      run.finish()
      assertTrue(first.exists(_.getMessage.contains("Connection pool shut down")), second.isEmpty)
    }

  private val meetsShutdown =
    Scenario(
      "failure_meets_shutdown",
      "a whole shutdown() right before failInitialize stores Failed",
      FactoryBuilt.copy(initWait = ofMillis(300))
    )(_.fails()) { run =>
      val transition = run.hold("i1", "FailInitializeCasFailed")
      val i1         = run.register()
      transition.reached()
      run.shutdown().result(): Unit
      transition.release()
      val failure = i1.ended()
      run.finish()
      assertTrue(
        failure.exists(_.getMessage.contains("did not load")),
        run.events("i1").contains("FailInitializeStoreNotReady")
      )
    }

  /** The first call was interrupted at P:176 and left its handler. The retry finds `Initialized`, then `shutdown()`
    * begins, and the retry starts a cycle of its own while that `shutdown()` is held before P:258.
    */
  private def leftHandler(name: String, note: String)(body: (Run, Run#Registering, Run.Held) => TestResult) =
    Scenario(name, note, CallerManaged.copy(blockingTimeout = ofMillis(200), initWait = ofMillis(2000)))(_.fails()) {
      run =>
        val i1 = run.register().waiting()
        i1.interrupt()
        i1.ended(): Unit
        val readLifecycle = run.hold("i2", "InitializeReadLifecycle")
        val takeHandle    = run.hold("d1", "ShutdownTakeHandle")
        val i2            = run.retry()
        readLifecycle.reached()
        run.shutdown(): Unit
        takeHandle.reached()
        readLifecycle.release()
        body(run, i2, takeHandle)
    }

  private val handlerStays =
    leftHandler("handler_never_removed", "found by the model: the next cycle fails, the first handler stays") {
      (run, i2, takeHandle) =>
        val failure = i2.ended()
        takeHandle.release()
        run.awaitShutdown("d1")
        run.breaksAtRest("HandlerRemovedOnce")
        run.finish()
        assertTrue(failure.isDefined, run.arg("d1", "ShutdownTakeHandle", "took") == "none")
    }

  private val twoHandlers =
    leftHandler("two_handlers", "the datafile reaches both handlers; the first one stays and emits after shutdown()") {
      (run, i2, takeHandle) =>
        i2.waiting(): Unit
        run.service.serves("r1")
        val failure = i2.ended()
        takeHandle.release()
        run.awaitShutdown("d1")
        run.shutdown().result(): Unit
        run.breaksAtRest("HandlerRemovedOnce")
        run.service.serves("r2")
        run.awaitAny("HandlerEmit")
        run.breaks("NoEventAfterShutdown")
        run.finish()
        assertTrue(failure.isEmpty, run.arg("d1", "ShutdownTakeHandle", "took") == "i2")
    }

  val all: List[Spec[Any, Throwable]] =
    List(
      interrupted,
      interruptedInsideIsValid,
      interruptedTwice,
      clientIsClosed,
      meetsShutdown,
      handlerStays,
      twoHandlers
    )
}
