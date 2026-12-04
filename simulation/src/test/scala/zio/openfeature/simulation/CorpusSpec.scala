package zio.openfeature.simulation

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import zio._
import zio.test._

/** What a failing generated plan leaves behind for CI to upload: the plan and why it failed, the latest and the first.
  */
object CorpusSpec extends ZIOSpecDefault {

  private val freshDir: UIO[Path] = ZIO.attemptBlocking(Files.createTempDirectory("corpus-spec")).orDie

  private def read(dir: Path, file: String): UIO[Option[String]] =
    ZIO.attemptBlocking {
      val p = dir.resolve(file)
      if (Files.exists(p)) Some(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)) else None
    }.orDie

  private def files(dir: Path): UIO[Set[String]] =
    ZIO.attemptBlocking {
      if (!Files.exists(dir)) Set.empty[String]
      else
        scala.util.Using.resource(Files.list(dir))(s => s.toArray.map(_.asInstanceOf[Path].getFileName.toString).toSet)
    }.orDie

  def spec = suite("Corpus")(
    test("a failing plan fails the check and writes the plan and its reason, latest and first") {
      for {
        dir    <- freshDir
        result <- Corpus.checkedIn(Some(dir), "Sim", 7)(ZIO.fail("leaf L0 shut down twice"))
        names  <- files(dir)
        plan   <- read(dir, "Sim.json")
        why    <- read(dir, "Sim.txt")
        first  <- read(dir, "Sim-first.json")
        whyFst <- read(dir, "Sim-first.txt")
      } yield assertTrue(
        result.isFailure,
        names == Set("Sim.json", "Sim.txt", "Sim-first.json", "Sim-first.txt"),
        plan.contains("7\n"),
        why.contains("leaf L0 shut down twice\n"),
        first.contains("7\n"),
        whyFst.contains("leaf L0 shut down twice\n")
      )
    },
    test("a later failing plan, as shrinking finds, replaces the latest pair and keeps the first") {
      for {
        dir    <- freshDir
        _      <- Corpus.checkedIn(Some(dir), "Sim", 70)(ZIO.fail("the first reason"))
        _      <- Corpus.checkedIn(Some(dir), "Sim", 7)(ZIO.fail("the shrunk reason"))
        plan   <- read(dir, "Sim.json")
        why    <- read(dir, "Sim.txt")
        first  <- read(dir, "Sim-first.json")
        whyFst <- read(dir, "Sim-first.txt")
      } yield assertTrue(
        plan.contains("7\n"),
        why.contains("the shrunk reason\n"),
        first.contains("70\n"),
        whyFst.contains("the first reason\n")
      )
    },
    test("each spec keeps its own first failing plan") {
      for {
        dir   <- freshDir
        _     <- Corpus.checkedIn(Some(dir), "One", 1)(ZIO.fail("one"))
        _     <- Corpus.checkedIn(Some(dir), "Two", 2)(ZIO.fail("two"))
        first <- read(dir, "Two-first.json")
      } yield assertTrue(first.contains("2\n"))
    },
    test("the first failing plan of a spec is logged once, with its reason, and later ones are not") {
      for {
        dir  <- freshDir
        _    <- Corpus.checkedIn(Some(dir), "Logged", 70)(ZIO.fail("the first reason"))
        _    <- Corpus.checkedIn(Some(dir), "Logged", 7)(ZIO.fail("the shrunk reason"))
        logs <- ZTestLogger.logOutput
        // Level and text only: a log entry's own rendering, in a failure report, overflows the stack.
        mine = logs.map(e => (e.logLevel, e.message())).filter(_._2.startsWith("Logged: a generated plan failed"))
      } yield assertTrue(
        mine.size == 1,
        mine.head._1 == LogLevel.Warning,
        mine.head._2.contains("The plan: 70\n"),
        mine.head._2.contains("the first reason"),
        !mine.head._2.contains("the shrunk reason")
      )
    },
    test("a passing plan passes the check and writes nothing") {
      for {
        dir    <- freshDir
        result <- Corpus.checkedIn(Some(dir), "Sim", 7)(ZIO.unit)
        names  <- files(dir)
      } yield assertTrue(result.isSuccess, names.isEmpty)
    },
    test("with no failures directory a failing plan still fails the check") {
      Corpus.checkedIn(None, "Sim", 7)(ZIO.fail("no directory")).map(result => assertTrue(result.isFailure))
    }
  )
}
