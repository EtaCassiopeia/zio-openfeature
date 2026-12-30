package zio.openfeature.extras.trace

import zio.Scope
import zio.test._

/** Records the runs of `harness/run.sh`. One scenario at a time: some of them use the whole JVM's configuration. */
object TraceSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment with Scope, Any] =
    suite("traces")(
      DeferredScenarios.all,
      FlagsScenarios.all,
      HoconScenarios.all,
      ChannelScenarios.all
    ) @@ TestAspect.sequential
}
