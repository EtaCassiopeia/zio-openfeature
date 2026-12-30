package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ProviderState
import zio.openfeature.optimizely.trace.Run.{CallerManaged, FactoryBuilt}
import zio.test._

import java.time.Duration.ofMillis

/** Scenarios 4 and 5 of the modeling brief: events are not tied to the lifecycle nor kept in order, and the change gate
  * remembers only the first revision.
  */
object EventOrder {

  private val Impatient = FactoryBuilt.copy(staleAfter = ofMillis(300))

  private val staleAfterShutdown =
    Scenario("stale_after_shutdown", "D-8: a whole shutdown() right before a tick emits STALE", Impatient)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val emit    = run.hold("watchdog", "TickEmitStale")
      run.service.fails()
      emit.reached()
      run.shutdown().result(): Unit
      emit.release()
      run.awaitAny("Deliver")
      run.breaks("NoEventAfterShutdown", "NoDeliveryAfterShutdown")
      run.finish()
      assertTrue(failure.isEmpty, run.arg(null, "Deliver", "type") == "STALE")
    }

  private val recoveryAfterShutdown =
    Scenario("recovery_after_shutdown", "D-8: a whole shutdown() right before a tick emits READY", Impatient)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val emit    = run.hold("watchdog", "TickEmitReady")
      run.service.fails()
      run.awaitAny("TickEmitStale")
      run.service.serves("r1")
      emit.reached()
      run.shutdown().result(): Unit
      emit.release()
      run.awaitAny("Deliver", times = 2)
      run.breaks("NoEventAfterShutdown", "NoDeliveryAfterShutdown")
      run.finish()
      assertTrue(failure.isEmpty)
    }

  /** `shutdown()` begins while a tick is between its change of the state and its look at the lifecycle. */
  private def undoneTick(name: String, note: String, check: String, undo: String)(meanwhile: Run => Unit) =
    Scenario(name, note, Impatient)(_.serves("r1")) { run =>
      val failure    = run.register().ended()
      val checkState = run.hold("watchdog", check)
      val storeState = run.hold("d1", "ShutdownStoreState")
      run.service.fails()
      meanwhile(run)
      checkState.reached()
      val down = run.shutdown()
      storeState.reached()
      checkState.release()
      run.awaitStep("watchdog", undo)
      storeState.release()
      down.result(): Unit
      run.finish()
      assertTrue(failure.isEmpty, run.arg("watchdog", undo, "won") == "true")
    }

  private val staleIsUndone =
    undoneTick("tick_undoes_stale", "a tick meets shutdown() and takes STALE back", "TickCheckStale", "TickUndoStale")(
      _ => ()
    )

  private val readyIsUndone =
    undoneTick("tick_undoes_ready", "a tick meets shutdown() and takes READY back", "TickCheckReady", "TickUndoReady") {
      run =>
        run.awaitAny("TickEmitStale")
        run.service.serves("r1")
    }

  private val changeAfterShutdown =
    Scenario("change_after_shutdown", "D-9: a whole shutdown() right before the handler emits", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val emit    = run.hold("poller", "HandlerEmit")
      run.service.serves("r2")
      emit.reached()
      run.shutdown().result(): Unit
      emit.release()
      run.awaitAny("Deliver")
      run.breaks("NoEventAfterShutdown", "NoDeliveryAfterShutdown")
      run.finish()
      assertTrue(failure.isEmpty, run.arg(null, "Deliver", "type") == "CHANGED")
    }

  private val deliveryAfterShutdown =
    Scenario("delivery_after_shutdown", "D-10: a whole shutdown() while an event waits in the pool", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val deliver = run.holdAny("Deliver")
      run.service.serves("r2")
      deliver.reached()
      run.release().result(): Unit
      deliver.release()
      run.breaks("NoDeliveryAfterShutdown")
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private val deliveriesOutOfOrder =
    Scenario("deliveries_out_of_order", "D-11: READY overtakes STALE in the SDK's pool", Impatient)(
      _.serves("r1")
    ) { run =>
      val failure = run.register().ended()
      val stale   = run.holdAny("Deliver")
      run.service.fails()
      stale.reached()
      run.service.serves("r1")
      run.awaitAny("TickEmitReady")
      run.awaitAny("Deliver")
      stale.release()
      run.breaksAtRest("SdkStateFollows")
      run.observe("stateRef")
      val states = (run.provider.getState, run.sdkState)
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(failure.isEmpty, states == ((ProviderState.READY, ProviderState.STALE)))
    }

  private val changeBeforeReady =
    Scenario("change_before_ready", "D-31: the revision changes right before initialize() stores READY", FactoryBuilt)(
      _.serves("r1")
    ) { run =>
      val storeReady = run.hold("i1", "InitializeStoreReady")
      val i1         = run.registerInBackground()
      storeReady.reached()
      run.service.serves("r2")
      run.awaitAny("Deliver")
      storeReady.release()
      val failure = i1.ended()
      run.breaks("ChangeNotBeforeReady")
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(failure.isEmpty)
    }

  private val revisionReturns =
    Scenario("revision_returns", "D-1: r1, r2, r1: the way back is not announced", FactoryBuilt)(_.serves("r1")) {
      run =>
        val failure = run.register().ended()
        run.awaitPolls(2)
        run.service.serves("r2")
        run.awaitAny("HandlerEmit")
        run.awaitPolls(2)
        val before = run.events("poller").count(_ == "HandlerReadCurrent")
        run.service.serves("r1")
        run.awaitStep("poller", "HandlerReadCurrent", times = before + 1)
        run.breaksAtRest("EveryServedChangeAnnounced")
        val answer = run.evaluate().result()
        run.shutdown().result(): Unit
        run.finish()
        assertTrue(
          failure.isEmpty,
          answer.isRight,
          run.arg("poller", "HandlerReadCurrent", "current") == "r1",
          run.events("poller").count(_ == "HandlerEmit") == 1
        )
    }

  private val noChangeIsAnnounced =
    Scenario(
      "no_change_announced",
      "found by the model: READY without a revision, so that no later change is announced",
      CallerManaged.copy(blockingTimeout = ofMillis(300))
    )(_.fails()) { run =>
      // The poller has set the datafile and not yet the OptimizelyConfig that names its revision (PPCM:135-137).
      val setOptimizelyConfig = run.hold("poller", "SetConfigOptimizely")
      run.service.serves("r1", Service.DatafileWithTwins)
      setOptimizelyConfig.reached()
      val failure = run.register().ended()
      setOptimizelyConfig.release()
      run.awaitPolls(2)
      run.service.serves("r2")
      run.awaitStep("poller", "HandlerReadCurrent", times = 2)
      run.service.serves("r3")
      run.awaitStep("poller", "HandlerReadCurrent", times = 3)
      run.breaksAtRest("EveryServedChangeAnnounced")
      run.shutdown().result(): Unit
      run.finish()
      assertTrue(
        failure.isEmpty,
        run.arg("i1", "InitializeReadRevision", "revision") == "none",
        !run.events("poller").contains("HandlerEmit")
      )
    }

  val all: List[Spec[Any, Throwable]] = List(
    staleAfterShutdown,
    recoveryAfterShutdown,
    staleIsUndone,
    readyIsUndone,
    changeAfterShutdown,
    deliveryAfterShutdown,
    deliveriesOutOfOrder,
    changeBeforeReady,
    revisionReturns,
    noChangeIsAnnounced
  )
}
