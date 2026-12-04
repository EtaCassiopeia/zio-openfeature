package zio.openfeature.simulation

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.ConcurrentHashMap

import scala.jdk.CollectionConverters._

import zio._
import zio.test._

/** The regression corpus: plans checked in under `resources/regressions/<dir>/`, replayed before the generated cases,
  * and the place a failing run writes its plan for CI to upload.
  */
object Corpus {

  /** The (file name, text) of every `.json` entry of a corpus directory on the test classpath. An empty or missing
    * directory is an error, so a broken resource path cannot pass vacuously.
    */
  def load(dir: String): Either[String, List[(String, String)]] =
    Option(getClass.getResource(s"/regressions/$dir")).toRight(s"corpus directory regressions/$dir not found").flatMap {
      url =>
        val files = scala.util.Using.resource(Files.list(Paths.get(url.toURI)))(_.iterator.asScala.toList)
        val jsons = files.filter(_.getFileName.toString.endsWith(".json")).sortBy(_.getFileName.toString)
        if (jsons.isEmpty) Left(s"corpus directory regressions/$dir holds no .json entry")
        else
          jsons.foldRight[Either[String, List[(String, String)]]](Right(Nil)) { (p, acc) =>
            for {
              rest <- acc
              text <- scala.util
                .Try(new String(Files.readAllBytes(p), StandardCharsets.UTF_8))
                .toEither
                .left
                .map(e => s"cannot read ${p.getFileName}: $e")
            } yield (p.getFileName.toString -> text.trim) :: rest
          }
    }

  /** Where a failing run writes its plan: the `zof.simulation.failures` system property, set by the build. */
  def failuresDir: Option[Path] = sys.props.get("zof.simulation.failures").map(Paths.get(_))

  /** Runs one generated plan and records it if it fails: the property test's body, shared by the simulation specs. The
    * result fails with the plan, in the corpus format, as its label.
    */
  def checked[R, A: PlanCodec](spec: String, plan: A)(run: ZIO[R, String, Unit]): URIO[R, TestResult] =
    checkedIn(failuresDir, spec, plan)(run)

  private[simulation] def checkedIn[R, A: PlanCodec](dir: Option[Path], spec: String, plan: A)(
    run: ZIO[R, String, Unit]
  ): URIO[R, TestResult] =
    run.either.flatMap { r =>
      val json = PlanCodec.write(plan)
      ZIO
        .foreachDiscard(r.left.toOption)(reason => recordIn(dir, spec, json, reason))
        .as(
          assertTrue(r == Right(())) ?? s"corpus entry ($spec): $json"
        )
    }

  // The specs whose first failing plan this JVM has kept, per failures directory.
  private val firstKept = ConcurrentHashMap.newKeySet[(Option[Path], String)]()

  /** Records a failing plan and why it failed.
    *
    *   - `<spec>.json` and `<spec>.txt`, the plan and its reason, are overwritten by each failing plan: shrinking
    *     writes them last, so they hold the smallest failing plan found, even when a timeout cuts shrinking short;
    *   - the first failing plan of a spec in this JVM is also kept as `<spec>-first.json` and `<spec>-first.txt`, and
    *     logged once with its reason, since a timeout during shrinking loses the failure's own report.
    *
    * Best effort: a write that fails is logged and never fails the property.
    */
  private[simulation] def recordIn(dir: Option[Path], spec: String, json: String, reason: String): UIO[Unit] = {
    val first = firstKept.add(dir -> spec)
    val files = List(s"$spec.json" -> json, s"$spec.txt" -> reason) ++
      (if (first) List(s"$spec-first.json" -> json, s"$spec-first.txt" -> reason) else Nil)
    ZIO.when(first)(
      ZIO.logWarning(s"$spec: a generated plan failed; shrinking it now. The plan: $json\nWhy:\n${reason.take(4000)}")
    ) *>
      ZIO.foreachDiscard(dir) { d =>
        ZIO
          .attemptBlocking {
            Files.createDirectories(d)
            files.foreach { case (file, text) =>
              Files.write(d.resolve(file), (text + "\n").getBytes(StandardCharsets.UTF_8))
            }
          }
          .catchAll(e => ZIO.logWarning(s"could not record the failing plan to $d: $e"))
      }
  }

  /** Runs every entry of a corpus directory through `run`; the result lists the failing entries with their traces (and
    * a directory that cannot be loaded), so an empty list means every entry passed.
    */
  def replay[R, A: PlanCodec](dir: String)(run: A => ZIO[R, String, Unit]): URIO[R, List[String]] =
    load(dir) match {
      case Left(e)        => ZIO.succeed(List(e))
      case Right(entries) =>
        ZIO
          .foreach(entries) { case (name, text) =>
            PlanCodec.read[A](text) match {
              case Left(e)     => ZIO.succeed(Some(s"$name: cannot decode: $e"))
              case Right(plan) =>
                Stats.replaying.locally(true)(run(plan)).either.map(_.left.toOption.map(t => s"$name:\n$t"))
            }
          }
          .map(_.flatten)
    }
}
