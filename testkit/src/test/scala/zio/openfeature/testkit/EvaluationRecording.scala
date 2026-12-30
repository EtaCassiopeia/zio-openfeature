package zio.openfeature.testkit

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.{ConcurrentLinkedQueue, RejectedExecutionException, TimeoutException}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}

import scala.jdk.CollectionConverters._

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  Metadata,
  ProviderEvaluation,
  Value
}
import zio._
import zio.openfeature._
import zio.openfeature.internal.{ErrorCodeConverter, EvaluationProbe, ProviderWrapper}
import zio.openfeature.internal.EvaluationProbe.Point

/** Records one run of an instance's evaluations for `formal/evaluation/validate.py`: the probe's points, the stage
  * calls of its hooks, the provider's entry and return, and what the test does and reads, under `evaluation/` in the
  * trace directory when `ZOF_TRACE=1`. The models are of one flag, `key`: only the reads made through
  * [[Run.evaluation]] are recorded. A line is written after its step's effect, except the ones saying what is about to
  * happen.
  */
private[openfeature] object EvaluationRecording {

  sealed trait Stage extends Product with Serializable
  object Stage {
    case object Before  extends Stage
    case object After   extends Stage
    case object Error   extends Stage
    case object Finally extends Stage
  }

  /** What a read gave its caller, as far as the run saw it. */
  final case class Answer(value: Any, code: Option[ErrorCode] = None, cached: Option[Boolean] = None)

  /** A fiber held at a point until [[resume]]. */
  final class Hold private[EvaluationRecording] (
    val reached: Promise[Nothing, Unit],
    released: Promise[Nothing, Unit]
  ) {
    def resume: UIO[Unit] = released.succeed(()).unit

    private[EvaluationRecording] def park: UIO[Unit] = reached.succeed(()) *> released.await
  }

  private def code(c: ErrorCode): String = ErrorCodeConverter.toJava(c).name()

  // The specs' defaults are all labelled alike: a run has one default. A wrapper type is labelled by what it wraps.
  private def label(value: Any): String = value match {
    case "default" | false                 => "dflt"
    case p: Product if p.productArity == 1 => label(p.productElement(0))
    case other                             => String.valueOf(other)
  }

  private def escape(s: String): String = s.flatMap {
    case '"'          => "\\\""
    case '\\'         => "\\\\"
    case c if c < ' ' => f"\\u${c.toInt}%04x"
    case c            => c.toString
  }

  final class Run private[EvaluationRecording] (
    val key: String,
    fiber: FiberRef[String],
    call: FiberRef[String]
  ) extends EvaluationProbe {

    private val seq        = new AtomicLong(0)
    private val records    = new ConcurrentLinkedQueue[(Long, String)]()
    private val calls      = new AtomicInteger(0)
    private val holds      = new AtomicReference(Map.empty[(String, Point), Hold])
    private val lock       = new Object
    private val inProvider = scala.collection.mutable.LinkedHashSet.empty[String] // guarded by `lock`

    private def record(point: String, fields: Seq[(String, String)]): Unit = {
      val n    = seq.getAndIncrement()
      val rest = fields.map { case (k, v) => s""","$k":"${escape(v)}"""" }.mkString
      records.add(n -> s"""{"seq":$n,"point":"$point"$rest}""")
      ()
    }

    /** A step of the current fiber. */
    private def event(point: String, fields: (String, String)*): UIO[Unit] =
      fiber.get.flatMap(f => ZIO.succeed(record(point, ("fiber" -> f) +: fields)))

    /** A step of the current fiber's evaluation; nothing outside one. */
    private def line(point: String, fields: (String, String)*): UIO[Unit] =
      call.get.flatMap(c => if (c.isEmpty) ZIO.unit else event(point, ("call" -> c) +: fields: _*))

    // ---- probe and holds ----

    def at(point: Point): UIO[Unit] =
      call.get.flatMap { c =>
        if (c.isEmpty) ZIO.unit
        else
          line(point.name) *> fiber.get.flatMap { f =>
            val held = holds.getAndUpdate(_ - (f -> point)).get(f -> point)
            ZIO.foreachDiscard(held)(_.park)
          }
      }

    /** Records each point, then runs `probe`. */
    def around(probe: EvaluationProbe): EvaluationProbe = {
      val outer = this
      new EvaluationProbe {
        def at(point: Point): UIO[Unit] = outer.at(point) *> probe.at(point)
      }
    }

    /** Hold the next arrival of the evaluation on fiber `name` at `point`. */
    def hold(name: String, point: Point): UIO[Hold] =
      for {
        reached  <- Promise.make[Nothing, Unit]
        released <- Promise.make[Nothing, Unit]
        h = new Hold(reached, released)
        _ <- ZIO.succeed(holds.updateAndGet(_ + ((name -> point) -> h)))
      } yield h

    // ---- the start of a run and its end ----

    /** `cap` is `maxAbandonedCalls`; `api` and `client` say which tiers start with a hook. */
    def setup(cap: Int, api: Boolean, client: Boolean): UIO[Unit] =
      event("Setup", "cap" -> cap.toString) *>
        ZIO.foreachDiscard(List("hook1" -> api, "hook2" -> client).filterNot(_._2)) { case (target, _) =>
          change(target, "on" -> "false")(ZIO.unit)
        }

    /** The run is over: once no call is in the provider and `abandoned`, the instance's count, is back to zero. */
    def end(abandoned: => Int): UIO[Unit] =
      ZIO.attemptBlockingInterrupt {
        lock.synchronized {
          while (inProvider.nonEmpty) lock.wait()
        }
      }.orDie *>
        ZIO
          .succeed(abandoned)
          .repeatUntil(_ == 0)
          .timeout(5.seconds)
          .flatMap(_ => ZIO.succeed(abandoned).flatMap(n => event("End", "n" -> n.toString)))

    private[EvaluationRecording] def lines: List[String] = records.asScala.toList.sortBy(_._1).map(_._2)

    // ---- reads ----

    /** One read of `key`: `read` is given the context that names it, `answer` says what it gave. `timed` is whether the
      * call has a timeout, `unint` whether the caller reads uninterruptibly; `kind` is the resolver, "S" or "B".
      */
    def evaluation[E <: FeatureFlagError, A](kind: String, timed: Boolean, unint: Boolean = false)(
      read: EvaluationContext => IO[E, A]
    )(answer: A => Answer): IO[E, A] =
      ZIO.succeed(s"c${calls.incrementAndGet()}").flatMap { id =>
        val context = EvaluationContext.empty.withAttribute("call", AttributeValue.StringValue(id))
        val effect  = read(context)
        call.locally(id) {
          line("EvalStart", "kind" -> kind, "timed" -> timed.toString, "unint" -> unint.toString) *>
            (if (unint) effect.uninterruptible else effect)
              .onExit(exit => line("EvalEnd", ended(exit, answer): _*))
        }
      }

    private def ended[E <: FeatureFlagError, A](exit: Exit[E, A], answer: A => Answer): List[(String, String)] =
      exit match {
        case Exit.Success(a) =>
          val got = answer(a)
          List(
            "exit"   -> "success",
            "value"  -> label(got.value),
            "code"   -> got.code.fold("")(code),
            "cached" -> got.cached.fold("")(_.toString)
          )
        case Exit.Failure(cause) =>
          cause.failureOption match {
            case Some(e) =>
              val why = e match {
                case FeatureFlagError.ProviderError(_: TimeoutException)           => "timeout"
                case FeatureFlagError.ProviderError(_: RejectedExecutionException) => "rejected"
                case _                                                             => ""
              }
              List("exit" -> "failure", "code" -> code(FeatureFlagError.toErrorCode(e)), "why" -> why)
            case None if cause.dieOption.isDefined => List("exit" -> "die")
            case None                              => List("exit" -> "interrupt")
          }
      }

    // ---- hooks ----

    /** A hook that records the stages of the recorded reads and then runs `inner`'s. */
    def hook(name: String, inner: FeatureHook = FeatureHook.noop): Hook = new Hook(name, inner)

    final class Hook private[Run] (val name: String, inner: FeatureHook) extends FeatureHook {
      private val dying = new AtomicReference(Set.empty[Stage])
      private val types = new AtomicReference(Option.empty[Set[FlagValueType]])
      private val seen  = new AtomicReference(Vector.empty[(String, String, String)])

      override def supportedFlagTypes: Set[FlagValueType] = types.get().getOrElse(inner.supportedFlagTypes)

      /** The next run of `stage` dies. */
      def dieAt(stage: Stage): UIO[Unit] = ZIO.succeed { dying.updateAndGet(_ + stage); () }

      /** The global, client and scoped context names each `before` of a recorded read saw. */
      def befores: UIO[Vector[(String, String, String)]] = ZIO.succeed(seen.get())

      /** Take this set of flag types from now on. */
      def supports(taken: Set[FlagValueType]): UIO[Unit] =
        change(if (name == "h1") "type1" else "type2")(ZIO.succeed(types.set(Some(taken))))

      private def stage(point: String, at: Stage, fields: (String, String)*)(run: UIO[Unit]): UIO[Unit] =
        ZIO.succeed(dying.getAndUpdate(_ - at).contains(at)).flatMap { dies =>
          line(point, Seq("hook" -> name, "dies" -> dies.toString) ++ fields: _*) *>
            (if (dies) ZIO.die(new RuntimeException(s"hook $name died in ${at.productPrefix}")) else run)
        }

      override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] = {
        val context                             = ctx.evaluationContext
        def of(attribute: String, none: String) = context.getString(attribute).getOrElse(none)
        val g                                   = of("g", "g0")
        val c                                   = of("c", "c0")
        val s                                   = of("s", "")
        call.get.flatMap(id => ZIO.when(id.nonEmpty)(ZIO.succeed(seen.updateAndGet(_ :+ ((g, c, s)))))) *>
          stage("HookBefore", Stage.Before, "g" -> g, "c" -> c, "s" -> s)(ZIO.unit) *>
          inner.before(ctx, hints)
      }

      override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
        stage("HookAfter", Stage.After, "value" -> label(details.value))(inner.after(ctx, details, hints))

      override def error(ctx: HookContext, error: FeatureFlagError, hints: HookHints): UIO[Unit] =
        stage("HookError", Stage.Error, "code" -> code(FeatureFlagError.toErrorCode(error)))(
          inner.error(ctx, error, hints)
        )

      override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
        stage(
          "HookFinally",
          Stage.Finally,
          "present" -> details.isDefined.toString,
          "value"   -> details.fold("dflt")(d => label(d.value)),
          "code"    -> details.flatMap(_.errorCode).fold("")(code)
        )(inner.finallyAfter(ctx, details, hints))
    }

    // ---- the provider ----

    /** `delegate`, recording the entry and the return of each recorded read's call. */
    def provider(delegate: FeatureProvider): FeatureProvider = new RecordingProvider(delegate)

    final private class RecordingProvider(delegate: FeatureProvider) extends FeatureProvider with ProviderWrapper {
      override private[openfeature] def wrapped: List[FeatureProvider] = List(delegate)

      private def around[A](ctx: OFEvaluationContext)(body: => A): A =
        Option(ctx).flatMap(c => Option(c.getValue("call"))).map(_.asString) match {
          case None     => body
          case Some(id) =>
            lock.synchronized {
              record("ProviderEnter", Seq("call" -> id))
              inProvider += id
            }
            try body
            finally
              lock.synchronized {
                record("ProviderReturn", Seq("call" -> id))
                inProvider -= id
                lock.notifyAll()
              }
        }

      @scala.annotation.nowarn("msg=deprecated")
      override def getMetadata: Metadata = delegate.getMetadata

      override def getProviderHooks                                               = delegate.getProviderHooks
      override def initialize(context: OFEvaluationContext): Unit                 = delegate.initialize(context)
      override def initialize(context: OFEvaluationContext, domain: String): Unit =
        delegate.initialize(context, domain)
      override def shutdown(): Unit = delegate.shutdown()

      override def getBooleanEvaluation(
        k: String,
        d: java.lang.Boolean,
        c: OFEvaluationContext
      ): ProviderEvaluation[java.lang.Boolean] = around(c)(delegate.getBooleanEvaluation(k, d, c))

      override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
        around(c)(delegate.getStringEvaluation(k, d, c))

      override def getIntegerEvaluation(
        k: String,
        d: java.lang.Integer,
        c: OFEvaluationContext
      ): ProviderEvaluation[java.lang.Integer] = around(c)(delegate.getIntegerEvaluation(k, d, c))

      override def getDoubleEvaluation(
        k: String,
        d: java.lang.Double,
        c: OFEvaluationContext
      ): ProviderEvaluation[java.lang.Double] = around(c)(delegate.getDoubleEvaluation(k, d, c))

      override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
        around(c)(delegate.getObjectEvaluation(k, d, c))
    }

    /** Record that the calls now in the provider are let go, then let them go. */
    def release(letGo: UIO[Unit]): UIO[Unit] =
      ZIO.succeed(lock.synchronized(inProvider.toList.foreach(id => record("Release", Seq("call" -> id))))) *> letGo

    // ---- blocks and fibers ----

    /** `transactionEither` around `body`; `None` when the nesting was refused. */
    def transaction[A](ff: FeatureFlags, overrides: Map[String, Any] = Map.empty, reuse: Boolean = false)(
      body: UIO[A]
    ): UIO[Option[A]] =
      ff.inTransaction.flatMap { enclosing =>
        val nested: NestedPolicy = if (reuse) NestedPolicy.Reuse else NestedPolicy.Fail
        ff.transactionEither[Any, Nothing, A](overrides, EvaluationContext.empty, cacheEvaluations = true, nested)(
          event(
            "TxBegin",
            "reuse" -> (enclosing && reuse).toString,
            "ov"    -> overrides.contains(key).toString
          ) *> body.ensuring(event("TxBodyEnd"))
        ).foldZIO(
          {
            case Right(FeatureFlagError.NestedTransactionNotAllowed) => event("TxRejected").as(Option.empty[A])
            case other                                               => ZIO.dieMessage(s"transaction failed: $other")
          },
          result => event("TxEnd", entry(result.evaluatedFlags): _*).as(Some(result.result))
        )
      }

    private def entry(flags: Map[String, FlagEvaluation[_]]): List[(String, String)] =
      flags.get(key) match {
        case None    => List("present" -> "false", "coded" -> "false", "value" -> "dflt")
        case Some(e) =>
          List(
            "present" -> "true",
            "coded"   -> e.resolution.errorCode.isDefined.toString,
            "value"   -> label(e.value)
          )
      }

    /** `inTransaction` and the entries so far, read back. */
    def observe(ff: FeatureFlags): UIO[Option[Map[String, FlagEvaluation[_]]]] =
      for {
        inside <- ff.inTransaction
        flags  <- ff.transactionEvaluations
        _      <- event("Observe", ("intx" -> inside.toString) +: entry(flags.getOrElse(Map.empty)): _*)
      } yield flags

    def withContext[A](ff: FeatureFlags, name: String)(body: UIO[A]): UIO[A] =
      ff.withContext(EvaluationContext.empty.withAttribute("s", AttributeValue.StringValue(name)))(
        event("CtxBegin", "ctx" -> name) *> body.ensuring(event("CtxBodyEnd"))
      ) <* event("CtxEnd")

    private def named[E, A](name: String)(body: IO[E, A]): IO[E, A] =
      fiber.set(name) *> body.ensuring(event("FiberEnd"))

    /** A fiber of the run's own: it starts with nothing of this fiber's transaction or context. */
    def root[E, A](name: String)(body: IO[E, A]): UIO[Fiber.Runtime[E, A]] = named(name)(body).fork

    /** A fiber forked from the current one. */
    def fork[E, A](child: String)(body: IO[E, A]): UIO[Fiber.Runtime[E, A]] =
      event("Fork", "child" -> child) *> named(child)(body).fork

    def join[E, A](child: String, running: Fiber[E, A]): IO[E, A] = running.join <* event("Join", "child" -> child)

    // ---- what other code does ----

    /** A change made while reads may be under way, between the line that announces it and the one saying it is done. */
    def change(target: String, fields: (String, String)*)(effect: UIO[Unit]): UIO[Unit] =
      event("SetBegin", ("target" -> target) +: fields: _*) *> effect *>
        event("SetEnd", ("target" -> target) +: fields: _*)

    def interrupting(target: String)(effect: UIO[Any]): UIO[Unit] =
      event("Interrupt", "target" -> target) *> effect.unit

    /** The timer of the timed read on fiber `target`, the current one or the next to start, may fire from here on. */
    def timerDue(target: String): UIO[Unit] = event("TimerDue", "target" -> target)

    /** `count`, recorded. */
    def abandoned(count: => Int): UIO[Int] =
      ZIO.succeed(count).tap(n => event("Abandoned", "n" -> n.toString))
  }

  /** Run `body`, then write the run as `<name>-<id>`. A run whose body fails is not written. */
  def recorded[R, E, A](name: String, key: String)(body: Run => ZIO[R, E, A]): ZIO[R, E, A] =
    ZIO.scoped[R] {
      for {
        fiber <- FiberRef.make[String]("P", join = (parent: String, _: String) => parent)
        call  <- FiberRef.make[String]("", join = (parent: String, _: String) => parent)
        run = new Run(key, fiber, call)
        a <- body(run)
        _ <- ZIO.when(TraceProbe.enabled)(write(name, run.lines))
      } yield a
    }

  private def write(name: String, lines: List[String]): UIO[Unit] = {
    val file = name.replaceAll("[^A-Za-z0-9_-]+", "-")
    val dir  = TraceProbe.directory.resolve("evaluation")
    ZIO
      .attemptBlocking {
        Files.createDirectories(dir)
        val id = java.util.UUID.randomUUID().toString.take(8)
        Files.write(dir.resolve(s"$file-$id.ndjson"), lines.asJava, StandardCharsets.UTF_8)
        ()
      }
      .catchAllCause(c => ZIO.logWarningCause(s"could not write the evaluation trace '$name'", c))
  }
}
