package zio.openfeature.testkit

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

import scala.jdk.CollectionConverters.*

import zio.*
import zio.openfeature.*
import zio.openfeature.internal.{ErrorCodeConverter, EvaluationProbe}
import zio.openfeature.internal.EvaluationProbe.Point

/** Records one run of the evaluation pipeline as ndjson, in the envelope of the instrumentation spec (Sec. 1.1):
  * `{"seq":<n>,"point":"<name>","arg":"",<"field":"value">...}`, plus `"tag"` (`"trace"` for a run line, `"config"` for
  * a setup line) and `"ts"` (the wall clock, epoch nanoseconds, from `Instant.now`). `seq` is the total order the trace
  * spec replays; it is taken when the line is recorded, so a line recorded after another in real time comes after it in
  * the file.
  *
  * The recorder is the instance's `EvaluationProbe` (FeatureFlagsFactories.build's `evaluationProbe`): every point the
  * library reaches becomes one line on the fiber that reached it, tagged with that fiber's name (`tag`, a FiberRef the
  * call fiber of a timed evaluation inherits from its caller). It is not TraceProbe: it writes only this pipeline's
  * points, and it can hold a fiber at a point.
  *
  * A hold is armed for the next time one fiber reaches one point. The fiber records the line with `"hold":"true"`,
  * signals `reached`, and waits until the test resumes it (`resume`, which first records `Resume`). The wait is
  * interruptible unless the point is inside an uninterruptible region (instrumentation-spec Sec. 3.4).
  */
final private[testkit] class PipelineTraceRecorder(val tag: FiberRef[String]) extends EvaluationProbe:
  import PipelineTraceRecorder.*

  private val seq   = new AtomicLong(0L)
  private val lines = new ConcurrentLinkedQueue[(Long, String)]()
  private val armed = new ConcurrentHashMap[(String, String), Hold]()

  def at(point: Point): UIO[Unit] =
    tag.get.flatMap { fiber =>
      ZIO.suspendSucceed {
        val hold = armed.remove((fiber, point.name))
        if hold == null then ZIO.succeed(record("trace", Some(fiber), point.name, Nil))
        else
          record("trace", Some(fiber), point.name, List("hold" -> "true"))
          hold.reached.succeed(()) *> hold.released.await
      }
    }

  /** Hold `fiber` the next time it reaches `point`. */
  def hold(fiber: String, point: Point): UIO[Hold] =
    for
      reached  <- Promise.make[Nothing, Unit]
      released <- Promise.make[Nothing, Unit]
      h = Hold(fiber, point, reached, released)
      previous <- ZIO.succeed(armed.putIfAbsent((fiber, point.name), h))
      _        <- ZIO.when(previous != null)(ZIO.dieMessage(s"a hold for $fiber at ${point.name} is already armed"))
    yield h

  /** Complete a hold, after recording `Resume` (the held fiber, the point). */
  def resume(h: Hold): UIO[Unit] =
    lineAs(h.fiber, "Resume", "at" -> h.point.name) *> h.released.succeed(()).unit

  /** A setup line (`"tag":"config"`, no fiber). */
  def setup(point: String, fields: (String, String)*): UIO[Unit] =
    ZIO.succeed(record("config", None, point, fields))

  /** A run line on the current fiber. */
  def line(point: String, fields: (String, String)*): UIO[Unit] =
    tag.get.flatMap(fiber => ZIO.succeed(record("trace", Some(fiber), point, fields)))

  /** A run line with an explicit fiber field (`Resume` names the held fiber). */
  def lineAs(fiber: String, point: String, fields: (String, String)*): UIO[Unit] =
    ZIO.succeed(record("trace", Some(fiber), point, fields))

  /** The lines recorded so far, in `seq` order. */
  def snapshot: UIO[List[String]] =
    ZIO.succeed(lines.asScala.toList.sortBy(_._1).map(_._2))

  /** The run lines recorded so far, parsed back into (point, fields), in `seq` order. */
  def runLines: UIO[List[(String, Map[String, String])]] =
    snapshot.map(_.map(parse).filter(_._2.get("tag").contains("trace")))

  def write(path: Path): UIO[Int] =
    snapshot.flatMap { ls =>
      ZIO.attemptBlocking {
        Files.createDirectories(path.getParent)
        Files.write(path, ls.mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8))
        ls.size
      }.orDie
    }

  private def record(kind: String, fiber: Option[String], point: String, fields: Seq[(String, String)]): Unit =
    val n         = seq.getAndIncrement()
    val now       = Instant.now()
    val ts        = now.getEpochSecond * 1000000000L + now.getNano
    val envelope  = s"""{"seq":$n,"point":${quote(point)},"arg":"","tag":${quote(kind)},"ts":${quote(ts.toString)}"""
    val fiberPart = fiber.fold("")(f => s""","fiber":${quote(f)}""")
    val rest      = fields.map((k, v) => s",${quote(k)}:${quote(v)}").mkString
    lines.add((n, envelope + fiberPart + rest + "}")): Unit

private[testkit] object PipelineTraceRecorder:

  final case class Hold(fiber: String, point: Point, reached: Promise[Nothing, Unit], released: Promise[Nothing, Unit])

  /** A recorder whose tag FiberRef keeps the joiner's own name on a join (the library's refs join as they do). */
  def make: URIO[Scope, PipelineTraceRecorder] =
    FiberRef.make[String]("-", join = (parent, _) => parent).map(new PipelineTraceRecorder(_))

  /** The wire name of a code (`ErrorCodeConverter.toJava`): `TYPE_MISMATCH`, `FLAG_NOT_FOUND`, `GENERAL`, ... */
  def wire(code: ErrorCode): String = ErrorCodeConverter.toJava(code).name()

  /** What `toErrorCode` gives a failure, by wire name. */
  def codeOf(error: FeatureFlagError): String = wire(FeatureFlagError.toErrorCode(error))

  /** The value labels of the instrumentation spec (Sec. 1.4): the caller's default is `dflt`, any other value itself.
    */
  def label(value: Any, default: Any): String =
    if value == default then "dflt" else String.valueOf(value)

  private def quote(s: String): String =
    val escaped = s.flatMap {
      case '"'          => "\\\""
      case '\\'         => "\\\\"
      case c if c < ' ' => f"\\u${c.toInt}%04x"
      case c            => c.toString
    }
    "\"" + escaped + "\""

  /** Reads back a line this recorder wrote (flat object, string values except `seq`). */
  def parse(line: String): (String, Map[String, String]) =
    val pairs = """"([^"\\]*(?:\\.[^"\\]*)*)":("((?:[^"\\]|\\.)*)"|-?\d+)""".r
      .findAllMatchIn(line)
      .map(m => m.group(1) -> Option(m.group(3)).getOrElse(m.group(2)))
      .toMap
    (pairs.getOrElse("point", ""), pairs)

/** The stage calls a [[TraceHook]] can die in. */
private[testkit] enum Stage:
  case Before, After, Error, Finally

/** A user hook that records each stage call it receives (instrumentation-spec Sec. 2.5), on the evaluating fiber, with
  * what the library handed it: `HookBefore` the merged context's `g`/`c`/`s` attributes (absent: `g0`, `c0`, `e`);
  * `HookAfter` the resolution's value; `HookError` the code of the error it is given (`toErrorCode`); `HookFinally` the
  * details (`dnone`, or `dvalue` and the resolution's `dcode`). A stage armed with [[dieAt]] dies (`ZIO.die`) on its
  * next call, after recording `"dies":"true"`: a real defect raised in a real hook, at the library's call site.
  */
final private[testkit] class TraceHook(val id: String, val types: Set[FlagValueType], rec: PipelineTraceRecorder)
    extends FeatureHook:
  import PipelineTraceRecorder.*

  private val dying = new AtomicReference[Set[Stage]](Set.empty)

  /** The next call of each stage given dies (once each). */
  def dieAt(stages: Stage*): UIO[Unit] = ZIO.succeed(dying.set(stages.toSet))

  private def takeDeath(stage: Stage): Boolean =
    dying.getAndUpdate(_ - stage).contains(stage)

  private def stageCall[A](stage: Stage, point: String, fields: List[(String, String)], ok: A): UIO[A] =
    ZIO.suspendSucceed {
      val dies = takeDeath(stage)
      rec.line(point, (("hook" -> id) :: fields) :+ ("dies" -> dies.toString)*) *>
        (if dies then ZIO.die(new HookDefect(id, stage)) else ZIO.succeed(ok))
    }

  private def attr(ctx: HookContext, key: String, absent: String): String =
    ctx.evaluationContext.getString(key).getOrElse(absent)

  override def supportedFlagTypes: Set[FlagValueType] = types

  override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
    stageCall(
      Stage.Before,
      "HookBefore",
      List("g" -> attr(ctx, "g", "g0"), "c" -> attr(ctx, "c", "c0"), "s" -> attr(ctx, "s", "e")),
      Option.empty[EvaluationContext]
    )

  override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
    stageCall(Stage.After, "HookAfter", List("value" -> label(details.value, ctx.defaultValue)), ())

  override def error(ctx: HookContext, error: FeatureFlagError, hints: HookHints): UIO[Unit] =
    stageCall(Stage.Error, "HookError", List("code" -> codeOf(error)), ())

  override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[?]], hints: HookHints): UIO[Unit] =
    val fields = details match
      case None    => List("dnone" -> "true")
      case Some(r) => ("dvalue" -> label(r.value, ctx.defaultValue)) :: r.errorCode.map(c => "dcode" -> wire(c)).toList
    stageCall(Stage.Finally, "HookFinally", fields, ())

/** The defect a [[TraceHook]] raises. */
final private[testkit] class HookDefect(hook: String, stage: Stage) extends RuntimeException(s"$hook dies in $stage")
