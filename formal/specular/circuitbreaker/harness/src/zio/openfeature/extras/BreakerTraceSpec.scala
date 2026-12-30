package zio.openfeature.extras

import zio._
import zio.test._

import java.nio.file.{Files, Path, Paths}

/** Records each run of `BreakerScenarios` for trace validation: one file a scenario, in the directory that the
  * environment variable ZOF_BREAKER_TRACES names, or in a temporary one.
  */
object BreakerTraceSpec extends ZIOSpecDefault {
  import BreakerScenarios.Scenario

  private val directory: Path =
    sys.env.get("ZOF_BREAKER_TRACES").fold(Files.createTempDirectory("breaker-traces"))(Paths.get(_))

  private def recording(s: Scenario)(record: Path => TestResult) = test(s"${s.name}: ${s.note}") {
    ZIO.attemptBlocking {
      val file = directory.resolve(s"${s.name}.ndjson")
      Files.deleteIfExists(file) // a run that fails leaves none
      record(file) && assertTrue(Files.size(file) > 0)
    }
  }

  private val (watched, free) = BreakerScenarios.all.partition(_.watched)

  override def spec = suite("BreakerTraceSpec")(
    suite("under a debugger, each in a JVM of its own")(
      watched.map { s =>
        recording(s) { file =>
          val run = BreakerWatch.run(BreakerScenarios.getClass.getName.stripSuffix("$"), Seq(s.name, file.toString), 60)
          assertTrue(run.exit == 0, run.problems.isEmpty) ?? run.output
        }
      }: _*
    ) @@ TestAspect.parallelN(4),
    suite("free-running")(
      free.map(s => recording(s) { file => s.record(file); assertCompletes }): _*
    ) @@ TestAspect.sequential
  ) @@ TestAspect.sequential
}
