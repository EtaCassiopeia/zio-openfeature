package zio.openfeature.optimizely.trace

import zio._
import zio.test._

/** Records the traces of run.sh, one file per test. Without `ZOF_TRACE_DIR` nothing runs. */
object TraceScenariosSpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment with Scope, Any] =
    suite("Trace scenarios")(
      suite("ordinary runs")(OrdinaryRuns.all: _*),
      suite("a shutdown overtakes initialize()")(ShutdownOvertakes.all: _*),
      suite("a shutdown before each step")(ShutdownAtEachStep.all: _*),
      suite("two cycles share the atomics")(CyclesMeet.all: _*),
      suite("failed starts")(FailedStarts.all: _*),
      suite("events and the change gate")(EventOrder.all: _*),
      suite("fetches and closing")(FetchAndClose.all: _*),
      suite("races")(Races.all: _*)
    ) @@ TestAspect.timeout(90.seconds) @@ TestAspect.withLiveClock @@ TestAspect.parallelN(6) @@
      TestAspect.ifEnvSet("ZOF_TRACE_DIR")
}
