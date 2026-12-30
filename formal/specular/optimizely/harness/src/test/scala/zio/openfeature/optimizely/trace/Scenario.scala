package zio.openfeature.optimizely.trace

import zio.ZIO
import zio.test.{Spec, TestResult, test}

object Scenario {

  /** One real run, recorded to `<name>.ndjson`. `service` says what the first requests of the poller get. */
  def apply(name: String, note: String, config: Run.Config)(service: Service => Unit)(
    body: Run => TestResult
  ): Spec[Any, Throwable] =
    test(s"$name: $note")(ZIO.attemptBlocking(Run(name, note, config)(service) { run =>
      val result = body(run)
      // zio-test evaluates an assertion when it is asked for the result, which must be before the run is taken down.
      result.isSuccess: Unit
      result
    }))
}
