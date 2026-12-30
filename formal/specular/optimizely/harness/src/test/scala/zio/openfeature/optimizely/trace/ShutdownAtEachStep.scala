package zio.openfeature.optimizely.trace

import dev.openfeature.sdk.ProviderState
import zio.openfeature.optimizely.trace.Run.FactoryBuilt
import zio.test._

import java.time.Duration.ofMillis

/** A whole `shutdown()` of a factory-built provider right before every step of `initialize()` and `failInitialize`.
  * [[ShutdownOvertakes]] and [[FailedStarts]] have the steps that are missing here.
  */
object ShutdownAtEachStep {

  /** What the overtaken `initialize()` does. */
  sealed private trait Outcome
  private case object Returns                      extends Outcome
  final private case class Throws(message: String) extends Outcome

  private def before(step: String, outcome: Outcome) =
    Scenario(s"sweep_$step", s"a whole shutdown() right before $step", FactoryBuilt)(_.serves("r1")) { run =>
      run.awaitPolls(2)
      overtaken(run, step, outcome)
    }

  private def failing(step: String) =
    Scenario(
      s"sweep_$step",
      s"no datafile within initWait, and a whole shutdown() right before $step",
      FactoryBuilt.copy(initWait = ofMillis(200))
    )(_.fails())(overtaken(_, step, Throws("did not load")))

  private def overtaken(run: Run, step: String, outcome: Outcome): TestResult = {
    val held = run.hold("i1", step)
    val i1   = run.register()
    held.reached()
    run.shutdown().result(): Unit
    held.release()
    val failure = i1.ended()
    if (outcome == Returns) run.breaks("OvertakenInitThrows", "NoFalseReady")
    run.finish()
    val asExpected = outcome match {
      case Returns         => failure.isEmpty
      case Throws(message) => failure.exists(_.getMessage.contains(message))
    }
    assertTrue(asExpected, run.provider.getState == ProviderState.NOT_READY)
  }

  val all: List[Spec[Any, Throwable]] = List(
    before("InitializeCasFresh", Throws("was shut down")),
    before("InitializeReadLatch", Returns),
    before("InitializeClearRevision", Returns),
    before("InitializeAddHandlerLock", Returns),
    before("InitializeCheckRegistered", Returns),
    before("InitializeCheckDatafile", Returns),
    before("InitializeOpenLatch", Returns),
    before("InitializeAwait", Returns),
    before("InitializeCheckWaited", Returns),
    before("InitializeReadRevision", Returns),
    before("InitializeStoreRevision", Returns),
    before("InitializeCheckReady", Returns),
    before("InitializeResetClock", Returns),
    before("StartWatchdogPublish", Returns),
    before("InitializeCheckWatchdog", Returns),
    failing("FailInitializeStopWatchdogTake"),
    failing("FailInitializeTakeHandle"),
    failing("FailInitializeRemove"),
    failing("FailInitializeStoreError")
  )
}
