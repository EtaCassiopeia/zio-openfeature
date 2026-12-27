package zio.openfeature.testkit

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.UUID

import dev.openfeature.sdk.OpenFeatureAPI
import zio.*
import zio.openfeature.*
import zio.openfeature.internal.FeatureFlagsFactories
import zio.openfeature.internal.EvaluationProbe.Point
import zio.test.*

/** Phase 2.5 trace harness for the evaluation-pipeline model (`formal/specular/evaluation/spec/Trace.tla`).
  *
  * Each test is one scenario: one FeatureFlags instance built through `FeatureFlagsFactories.build` on an isolated
  * OpenFeature API, over the testkit's `FaultyProvider` (delegating to a `TestFeatureProvider` holding `v1` for every
  * present key), with a [[PipelineTraceRecorder]] as its `evaluationProbe` and [[TraceHook]]s as its hooks. The model's
  * fibers are real fibers tagged with their names; the test fiber is `X`, the driver, which writes the environment
  * lines (`Resume`, `Interrupt`, `FlagChange`, `Release`, `ClockAdjust`, `Script`, `Abandoned`, `Entered`) and, where
  * the setup lists it as a fiber, its own API calls. Every ordering between fibers the trace spec depends on is forced
  * with probe holds, promises or `TestClock` (instrumentation-spec Sec. 3.5); nothing sleeps in real time.
  *
  * With `ZOF_PIPELINE_TRACE_DIR` set, each scenario writes `<dir>/<scenario>.ndjson`. No library code is changed: the
  * library's own `EvaluationProbe` points are the only probe; what they cannot see is listed in INSTRUMENTATION.md.
  */
object EvaluationPipelineTraceSpec extends ZIOSpecDefault:

  private val TraceDir: Option[Path] =
    sys.env.get("ZOF_PIPELINE_TRACE_DIR").filter(_.nonEmpty).map(Paths.get(_))

  /** Where a stress run writes its outcome (`<name>.json`): attempts made, and what the hit attempt showed. */
  private val StressDir: Option[Path] =
    sys.env.get("ZOF_PIPELINE_STRESS_DIR").filter(_.nonEmpty).map(Paths.get(_))

  /** The defaults every read passes; both are labelled `dflt`. */
  private val StrDefault  = "dflt"
  private val BoolDefault = false

  /** The per-call timeout of a timed evaluation; `ClockAdjust` moves the TestClock by exactly this much. */
  private val Timeout = 1.second

  private val StrBool = Set(FlagValueType.String, FlagValueType.Boolean)
  private val StrOnly = Set(FlagValueType.String)

  /** How many times a wait for a count re-reads it, yielding between reads (no real sleep). */
  private val SettleBudget = 2000000

  private enum Ty:
    case Str, Bool

  private enum Tier:
    case Typed, Total, Details

  /** A scenario's setup lines (instrumentation-spec Sec. 1.3). `overrides` are (transaction, key) pairs, each a `Str`
    * override of value `ov`.
    */
  final private case class World(
    name: String,
    fibers: List[(String, Boolean)] = List("P" -> true),
    hooks: List[(String, Set[FlagValueType])] = Nil,
    apiHooks: List[String] = Nil,
    clientHooks: List[String] = Nil,
    keys: List[(String, Boolean)] = List("k1" -> true),
    overrides: List[(String, String)] = Nil,
    maxAbandoned: Int = 8
  )

  /** The scenario's instance and the steps a program is made of. */
  final private class Run(
    val rec: PipelineTraceRecorder,
    val ff: FeatureFlagsLive,
    val provider: FaultyProvider[TestFeatureProvider],
    val hooks: Map[String, TraceHook],
    keys: List[String]
  ):
    import PipelineTraceRecorder.{codeOf, label, wire}

    // ---- the model's start fibers ----

    /** A start fiber's program, on a fiber of its own tagged `name`. */
    def start(name: String)(program: UIO[Any]): UIO[Fiber.Runtime[Nothing, Any]] =
      (rec.tag.set(name) *> program).fork

    /** [[start]], outside the test's fiber supervisor. `TestClock.adjust` first waits until every supervised fiber is
      * suspended (zio-test 2.1.27 TestClock.scala:307-367), and a call parked in the provider stays Running for as long
      * as it is parked (`ZIO.attemptBlocking`, ProviderCalls.scala:43-44), so a timeout over a hung call cannot be
      * driven on a supervised fiber. Off the supervisor, the order comes from the hang, [[awaitTimer]] and a probe
      * hold.
      */
    def startOffClock(name: String)(program: UIO[Any]): UIO[Fiber.Runtime[Nothing, Any]] =
      FiberRef.currentSupervisor.locally(Supervisor.none)(start(name)(program))

    // ---- program steps (instrumentation-spec Sec. 2.1), on the current fiber ----

    /** One evaluation: `EvalStart` at the call, `EvalEnd` in the call's `onExit`. Its exit is returned, so the program
      * goes on after a failure; an interrupted fiber stops at its next step.
      */
    def eval(
      key: String,
      ty: Ty = Ty.Str,
      tier: Tier = Tier.Typed,
      timed: Boolean = false,
      unint: Boolean = false
    ): UIO[Exit[FeatureFlagError, (Any, Option[String])]] =
      val options = if timed then EvaluationOptions.empty.withTimeout(Timeout) else EvaluationOptions.empty
      val ctx     = EvaluationContext.empty
      val call: IO[FeatureFlagError, (Any, Option[String])] = (ty, tier) match
        case (Ty.Str, Tier.Typed)   => ff.string(key, StrDefault, ctx, options).map(v => (v, None))
        case (Ty.Str, Tier.Total)   => ff.stringOrDefault(key, StrDefault, ctx, options).map(v => (v, None))
        case (Ty.Str, Tier.Details) =>
          ff.stringDetails(key, StrDefault, ctx, options).map(r => (r.value, Some(r.errorCode.fold("none")(wire))))
        case (Ty.Bool, Tier.Typed)   => ff.boolean(key, BoolDefault, ctx, options).map(v => (v, None))
        case (Ty.Bool, Tier.Total)   => ff.booleanOrDefault(key, BoolDefault, ctx, options).map(v => (v, None))
        case (Ty.Bool, Tier.Details) =>
          ff.booleanDetails(key, BoolDefault, ctx, options).map(r => (r.value, Some(r.errorCode.fold("none")(wire))))
      val default: Any = if ty == Ty.Str then StrDefault else BoolDefault
      val begin        = rec.line(
        "EvalStart",
        "key"   -> key,
        "ty"    -> ty.toString,
        "tier"  -> (if tier == Tier.Total then "total" else "typed"),
        "timed" -> timed.toString,
        "unint" -> unint.toString
      )
      begin *> (if unint then call.uninterruptible else call)
        .onExit(exit => rec.line("EvalEnd", endFields(exit, default)*))
        .exit

    private def endFields(exit: Exit[FeatureFlagError, (Any, Option[String])], default: Any): List[(String, String)] =
      exit match
        case Exit.Success((value, code)) =>
          List("exit" -> "success", "value" -> label(value, default)) ++ code.map("code" -> _)
        case Exit.Failure(cause) =>
          cause.failureOption match
            case Some(e)                           => List("exit" -> "failure", "code" -> codeOf(e))
            case None if cause.dieOption.isDefined => List("exit" -> "die")
            case None                              => List("exit" -> "interrupt")

    /** `transactionEither`: `TxBegin` as the body's first effect, then `TxEnd` with the returned result's entries, or
      * `TxRejected` when it fails with NestedTransactionNotAllowed. A Reuse inside a transaction returns the enclosing
      * transaction's result, so its `TxEnd` names no transaction.
      */
    def tx(name: String, overrides: Map[String, Any] = Map.empty, nested: NestedPolicy = NestedPolicy.Fail)(
      body: UIO[Any]
    ): UIO[Unit] =
      ff.inTransaction.flatMap { enclosing =>
        ff.transactionEither(overrides, EvaluationContext.empty, cacheEvaluations = true, nested)(
          rec.line("TxBegin", "tx" -> name, "policy" -> nested.toString) *> body
        ).foldZIO(
          {
            case Right(FeatureFlagError.NestedTransactionNotAllowed) => rec.line("TxRejected", "tx" -> name)
            case other => ZIO.dieMessage(s"transaction $name failed: $other")
          },
          result =>
            val named = if enclosing && nested == NestedPolicy.Reuse then Nil else List("tx" -> name)
            rec.line("TxEnd", named ++ entries(result.evaluatedFlags)*)
        )
      }

    /** `withContext` with the label as the `s` attribute: `CtxBegin` as the body's first effect, `CtxEnd` after. */
    def ctx[A](name: String)(body: UIO[A]): UIO[A] =
      ff.withContext(context("s", name))(rec.line("CtxBegin", "ctx" -> name) *> body) <* rec.line("CtxEnd")

    /** `Fork` immediately before `.fork`; the child tags itself. */
    def fork[A](child: String)(body: UIO[A]): UIO[Fiber.Runtime[Nothing, A]] =
      rec.line("Fork", "child" -> child) *> (rec.tag.set(child) *> body).fork

    def join[A](child: String, fiber: Fiber[Nothing, A]): UIO[A] =
      fiber.join <* rec.line("Join", "child" -> child)

    def await(child: String, fiber: Fiber[Nothing, Any]): UIO[Unit] =
      fiber.await.flatMap(exit =>
        rec.line("Await", "child" -> child, "exit" -> (if exit.isInterrupted then "interrupt" else "success"))
      )

    /** `inTransaction` and `transactionEvaluations`, read back. */
    def observe: UIO[Unit] =
      for
        inTx <- ff.inTransaction
        evs  <- ff.transactionEvaluations
        _    <- rec.line("Observe", ("inTx" -> inTx.toString) :: evs.fold(List.empty[(String, String)])(entries)*)
      yield ()

    def addApiHook(id: String): UIO[Unit]  = ff.addZioApiHook(hooks(id)) *> rec.line("AddApiHook", "hook" -> id)
    def addHook(id: String): UIO[Unit]     = ff.addHook(hooks(id)) *> rec.line("AddHook", "hook" -> id)
    def clearApiHooks: UIO[Unit]           = ff.clearZioApiHooks *> rec.line("ClearApiHooks")
    def clearHooks: UIO[Unit]              = ff.clearHooks *> rec.line("ClearHooks")
    def setGlobal(name: String): UIO[Unit] =
      ff.setGlobalContext(context("g", name)) *> rec.line("SetGlobal", "ctx" -> name)
    def setClient(name: String): UIO[Unit] =
      ff.setClientContext(context("c", name)) *> rec.line("SetClient", "ctx" -> name)

    /** Stress runs only (D-5): the API tier cleared and `id` added to the client tier back to back, the two lines
      * written once both calls have returned, so that nothing runs between the two changes.
      */
    def moveApiHookToClient(id: String): UIO[Unit] =
      ff.clearZioApiHooks *> ff.addHook(hooks(id)) *> rec.line("ClearApiHooks") *> rec.line("AddHook", "hook" -> id)

    /** Stress runs only (D-6): both contexts set back to back, the two lines written once both calls have returned. */
    def setBoth(global: String, client: String): UIO[Unit] =
      ff.setGlobalContext(context("g", global)) *> ff.setClientContext(context("c", client)) *>
        rec.line("SetGlobal", "ctx" -> global) *> rec.line("SetClient", "ctx" -> client)

    /** The instance's teardown (`shutdown`), one step: the line once it has returned (instrumentation-spec Sec. 3.2).
      */
    def teardown: UIO[Unit] = ff.shutdown *> rec.line("Teardown")

    // ---- the environment (instrumentation-spec Sec. 2.6), written by the driver ----

    def resume(h: PipelineTraceRecorder.Hold): UIO[Unit] = h.reached.await *> rec.resume(h)

    def interrupt(target: String, fiber: Fiber[Any, Any]): UIO[Unit] =
      rec.line("Interrupt", "target" -> target) *> fiber.interruptFork

    def flagChange(key: String, value: String): UIO[Unit] =
      provider.delegate.setFlag(key, value) *> rec.line("FlagChange", "key" -> key, "value" -> value)

    def release: UIO[Unit] = rec.line("Release") *> provider.release

    def clockAdjust: UIO[Unit] = rec.line("ClockAdjust") *> TestClock.adjust(Timeout)

    /** Waits (bounded) until the TestClock holds a sleep ending `Timeout` from now: the timer of a timed call
      * (internal/Timeouts.scala:16) has started. Needed before [[clockAdjust]] when the caller is off the supervisor.
      */
    def awaitTimer: UIO[Unit] =
      Clock.instant.flatMap(now => settle(TestClock.sleeps.map(_.contains(now.plus(Timeout)))))

    def script(op: Op, faults: (Fault, String)*): UIO[Unit] =
      provider.script(op, faults.map(_._1)*) *>
        ZIO.foreachDiscard(faults.zipWithIndex)((f, i) =>
          rec.line("Script", "op" -> op.toString, "pos" -> (i + 1).toString, "fault" -> f._2)
        )

    /** Waits (bounded) until `abandonedCallCount` is `expect`, then records what it reads. */
    def abandoned(expect: Int): UIO[Unit] =
      settle(ZIO.succeed(ff.abandonedCallCount == expect)) *>
        ZIO.succeed(ff.abandonedCallCount).flatMap(n => rec.line("Abandoned", "n" -> n.toString))

    /** Waits (bounded by `budget` re-reads) until `entered(op)` is `expect`, then records what it reads. */
    def entered(op: Op, expect: Int, budget: Int = SettleBudget): UIO[Unit] =
      settle(provider.entered(op).map(_ == expect), budget) *>
        provider.entered(op).flatMap(n => rec.line("Entered", "op" -> op.toString, "n" -> n.toString))

    private def settle(done: UIO[Boolean], budget: Int = SettleBudget): UIO[Unit] =
      done.flatMap(ok => if ok || budget <= 0 then ZIO.unit else ZIO.yieldNow *> settle(done, budget - 1))

    private def context(attribute: String, name: String): EvaluationContext =
      EvaluationContext.empty.withAttribute(attribute, AttributeValue.StringValue(name))

    /** A transaction's entries, one field per key (instrumentation-spec Sec. 3.10). */
    private def entries(flags: Map[String, FlagEvaluation[?]]): List[(String, String)] =
      keys.flatMap { k =>
        flags.get(k) match
          case None    => List(k -> "none")
          case Some(e) =>
            List(k -> entryLabel(e.value), s"$k.coded" -> e.resolution.errorCode.isDefined.toString)
      }

    private def entryLabel(value: Any): String = value match
      case StrDefault | BoolDefault => "dflt"
      case other                    => String.valueOf(other)

  private def writeSetup(rec: PipelineTraceRecorder, w: World): UIO[Unit] =
    for
      _ <- ZIO.foreachDiscard(w.fibers)((f, s) => rec.setup("SetupFiber", "fiber" -> f, "start" -> s.toString))
      _ <- ZIO.foreachDiscard(w.hooks)((h, types) =>
        rec.setup(
          "SetupHook",
          "hook" -> h,
          "Str"  -> types.contains(FlagValueType.String).toString,
          "Bool" -> types.contains(FlagValueType.Boolean).toString
        )
      )
      _ <- ZIO.foreachDiscard(w.apiHooks.zipWithIndex)((h, i) =>
        rec.setup("SetupApiHook", "hook" -> h, "pos" -> (i + 1).toString)
      )
      _ <- ZIO.foreachDiscard(w.clientHooks.zipWithIndex)((h, i) =>
        rec.setup("SetupClientHook", "hook" -> h, "pos" -> (i + 1).toString)
      )
      _ <- ZIO.foreachDiscard(w.keys)((k, present) =>
        rec.setup("SetupKey", "key" -> k, "ty" -> "Str", "present" -> present.toString)
      )
      _ <- ZIO.foreachDiscard(w.overrides.groupBy(_._1).toList)((tx, ks) =>
        rec.setup("SetupTx", ("tx" -> tx) :: ks.map((_, k) => k -> "Str")*)
      )
      _ <- rec.setup("Setup", "cache" -> "true", "maxAbandoned" -> w.maxAbandoned.toString)
    yield ()

  /** One instance: build it, write the setup, run `program` with the test fiber as `X`; the trace is written (inside
    * the instance's scope) when `keep` holds for the program's result. The result and the number of run lines.
    */
  private def instance[A](w: World)(program: Run => UIO[A])(keep: A => Boolean): UIO[(A, Int)] =
    ZIO.scoped {
      for
        rec      <- PipelineTraceRecorder.make
        provider <- FaultyProvider.scoped(w.keys.collect { case (k, true) => k -> ("v1": Any) }.toMap, name = w.name)
        hooks = w.hooks.map((id, types) => id -> TraceHook(id, types, rec)).toMap
        // Built on a fiber of its own, awaited (not joined): FiberRef.make writes the library's FiberRefs on the
        // fiber that builds the instance (zio FiberRef.scala:629), and the model's fibers start with no entry for
        // them (base.tla Init). Fibers forked from the builder would inherit its entry (INSTRUMENTATION.md, F-2).
        ff <- FeatureFlagsFactories
          .build(
            provider,
            domain = Some(s"pipeline-trace-${UUID.randomUUID()}"),
            version = None,
            initialHooks = w.clientHooks.map(hooks),
            statusRef = None,
            addShutdownFinalizer = true,
            apiOverride = Some(OpenFeatureAPI.createIsolated()),
            evaluationTimeout = None,
            maxAbandonedCalls = w.maxAbandoned,
            evaluationProbe = rec
          )
          .orDie
          .fork
          .flatMap(_.await)
          .flatMap(exit => exit)
        _     <- ZIO.foreachDiscard(w.apiHooks)(id => ff.addZioApiHook(hooks(id)))
        _     <- writeSetup(rec, w)
        _     <- rec.tag.set("X")
        a     <- program(Run(rec, ff, provider, hooks, w.keys.map(_._1)))
        lines <- rec.runLines
        _     <- ZIO.when(keep(a))(ZIO.foreachDiscard(TraceDir)(dir => rec.write(dir.resolve(s"${w.name}.ndjson"))))
      yield (a, lines.size)
    }

  /** One scenario: one instance, its trace always written. */
  private def scenario(w: World)(program: Run => UIO[Any]) =
    test(w.name)(instance(w)(program)(_ => true).map((_, n) => assertTrue(n > 0)))

  /** A stress run, for an interleaving no hold can force (OBS-1, OBS-2, OBS-4): `attempt` on a fresh instance, again
    * and again (at most `attempts` times, for at most `budget` of wall time; no sleep), until it reports what shows
    * that the interleaving happened. Only that attempt's trace is written; the outcome goes to `StressDir`.
    */
  private def stress(w: World, attempts: Int = 5000, budget: Duration = 60.seconds)(
    attempt: (Run, Int) => UIO[Option[String]]
  ) =
    test(w.name) {
      val deadline                                 = java.lang.System.nanoTime() + budget.toNanos
      def loop(i: Int): UIO[(Int, Option[String])] =
        instance(w)(r => attempt(r, i))(_.isDefined).flatMap {
          case (Some(what), _)                                              => ZIO.succeed((i, Some(what)))
          case _ if i >= attempts || java.lang.System.nanoTime() > deadline => ZIO.succeed((i, None))
          case _                                                            => loop(i + 1)
        }
      loop(1).flatMap { (made, hit) =>
        val outcome =
          s"""{"scenario":"${w.name}","attempts":$made,"hit":${hit.isDefined},"shows":"${hit.getOrElse("")}"}"""
        ZIO
          .foreachDiscard(StressDir)(dir =>
            ZIO.attemptBlocking {
              Files.createDirectories(dir)
              Files.write(dir.resolve(s"${w.name}.json"), (outcome + "\n").getBytes(StandardCharsets.UTF_8))
            }.orDie
          )
          .as(assertTrue(made > 0))
      }
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Scenario 1: the transaction cache
  // ---------------------------------------------------------------------------------------------------------------

  /** D-1: two fibers of one transaction miss on k1 together (both held at StatusGate before either records); the
    * provider's value changes between their calls; the later record replaces the earlier, and P's next read is a hit on
    * the value it was not served.
    */
  private val txConcurrentMiss =
    scenario(World("tx_concurrent_miss", fibers = List("P" -> true, "A" -> false))) { r =>
      for
        aHeld <- r.rec.hold("A", Point.StatusGate)
        pHeld <- r.rec.hold("P", Point.StatusGate)
        pRead <- Promise.make[Nothing, Unit]
        p     <- r.start("P") {
          r.tx("T1") {
            for
              a <- r.fork("A")(r.eval("k1"))
              _ <- aHeld.reached.await
              _ <- r.eval("k1")
              _ <- pRead.succeed(())
              _ <- r.join("A", a)
              _ <- r.eval("k1")
              _ <- r.observe
            yield ()
          }
        }
        _ <- r.resume(pHeld)
        _ <- pRead.await
        _ <- r.flagChange("k1", "v2")
        _ <- r.resume(aHeld)
        _ <- p.await
      yield ()
    }

  /** D-2: a String read, a Boolean read of the same key (served from no entry: TYPE_MISMATCH, recorded), the provider
    * changes, and the next String read misses and is served the new value.
    */
  private val txCrossTypeRead =
    scenario(World("tx_crosstype_read", hooks = List("h1" -> StrBool), clientHooks = List("h1"))) { r =>
      r.start("P") {
        r.tx("T1") {
          r.eval("k1") *> r.eval("k1", Ty.Bool) *> r.flagChange("k1", "v2") *> r.eval("k1") *> r.observe
        }
      }.flatMap(_.await)
    }

  /** Overrides: a String read served the override, a Boolean read of it (OverrideTypeMismatch), and an absent key read
    * twice (FLAG_NOT_FOUND each time: an entry with an error code is never served).
    */
  private val txOverride =
    scenario(
      World(
        "tx_override",
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1"),
        keys = List("k1" -> true, "k2" -> false),
        overrides = List("T1" -> "k1")
      )
    ) { r =>
      r.start("P") {
        r.tx("T1", overrides = Map("k1" -> "ov")) {
          r.eval("k1") *> r.eval("k1", Ty.Bool) *> r.eval("k2") *> r.eval("k2", tier = Tier.Total) *> r.observe
        }
      }.flatMap(_.await)
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Scenario 2: transaction and context scope across fibers
  // ---------------------------------------------------------------------------------------------------------------

  /** D-3: a child forked in the block runs after the block closed: it still observes the transaction, records into it,
    * and cannot open one of its own (nested Fail).
    */
  private val txForkOutlivesBlock =
    scenario(World("tx_fork_outlives_block", fibers = List("P" -> true, "C" -> false))) { r =>
      for
        closed <- Promise.make[Nothing, Unit]
        child  <- Promise.make[Nothing, Fiber.Runtime[Nothing, Unit]]
        p      <- r.start("P") {
          for
            _ <- r.tx("T1") {
              r.fork("C") {
                closed.await *> r.observe *> r.eval("k1") *> r.observe *> r.tx("T2")(ZIO.unit)
              }.flatMap(child.succeed)
            }
            _ <- closed.succeed(())
            c <- child.await
            _ <- r.await("C", c)
            _ <- r.observe
          yield ()
        }
        _ <- p.await
      yield ()
    }

  /** D-4: F, in a transaction of its own, joins P's child C after P's blocks closed: F's next read runs in P's
    * transaction and context.
    */
  private val txForeignJoin =
    scenario(
      World(
        "tx_foreign_join",
        fibers = List("P" -> true, "C" -> false, "F" -> true),
        hooks = List("h1" -> StrOnly),
        clientHooks = List("h1"),
        overrides = List("T1" -> "k1")
      )
    ) { r =>
      for
        child <- Promise.make[Nothing, Fiber.Runtime[Nothing, Unit]]
        cDone <- Promise.make[Nothing, Unit]
        pDone <- Promise.make[Nothing, Unit]
        p     <- r.start("P") {
          r.tx("T1", overrides = Map("k1" -> "ov")) {
            r.ctx("cP") {
              r.fork("C")(r.eval("k1") *> cDone.succeed(()).unit).flatMap(child.succeed) *> cDone.await
            }
          } *> pDone.succeed(())
        }
        f <- r.start("F") {
          r.tx("T2") {
            pDone.await *> child.await.flatMap(c => r.join("C", c)) *> r.eval("k1") *> r.observe
          }
        }
        _ <- p.await
        _ <- f.await
      yield ()
    }

  /** The join after the blocks (MC_hunt_s2_join.cfg): P awaits both children inside its blocks, closes them, then joins
    * them; C2 opened a context of its own. P's later read shows what the joins brought back.
    */
  private val txJoinAfterBlock =
    scenario(
      World(
        "tx_join_after_block",
        fibers = List("P" -> true, "C1" -> false, "C2" -> false),
        hooks = List("h1" -> StrOnly),
        clientHooks = List("h1")
      )
    ) { r =>
      r.start("P") {
        for
          c1Done <- Promise.make[Nothing, Unit]
          kids   <- Ref.make(Option.empty[(Fiber.Runtime[Nothing, Unit], Fiber.Runtime[Nothing, Unit])])
          _      <- r.tx("T1") {
            r.ctx("cP") {
              for
                c1 <- r.fork("C1")(r.eval("k1") *> c1Done.succeed(()).unit)
                c2 <- r.fork("C2")(c1Done.await *> r.ctx("cC")(r.eval("k1")).unit)
                _  <- r.await("C1", c1)
                _  <- r.await("C2", c2)
                _  <- kids.set(Some((c1, c2)))
              yield ()
            }
          }
          pair <- kids.get.someOrElseZIO(ZIO.dieMessage("no children"))
          _    <- r.join("C1", pair._1)
          _    <- r.observe
          _    <- r.join("C2", pair._2)
          _    <- r.eval("k1")
          _    <- r.observe
        yield ()
      }.flatMap(_.await)
    }

  /** Nested policies: Reuse runs in the enclosing transaction (a hit, then a miss recorded there) and returns its
    * result; Fail is rejected.
    */
  private val txNestedPolicies =
    scenario(
      World(
        "tx_nested_policies",
        hooks = List("h1" -> StrOnly),
        apiHooks = List("h1"),
        keys = List("k1" -> true, "k2" -> true)
      )
    ) { r =>
      r.start("P") {
        r.tx("T1") {
          r.eval("k1") *>
            r.tx("T2", nested = NestedPolicy.Reuse)(r.eval("k1") *> r.eval("k2")) *>
            r.tx("T3")(ZIO.unit) *>
            r.observe
        }
      }.flatMap(_.await)
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Scenario 3: hook and context snapshots, teardown
  // ---------------------------------------------------------------------------------------------------------------

  /** The hook lists an evaluation runs are the ones it read: a hook added while P is held after the reads is not run;
    * the API hooks cleared while P is held before them are not; the type filter drops a String-only hook from a Boolean
    * read.
    */
  private val hookSnapshot =
    scenario(
      World(
        "hook_snapshot",
        fibers = List("P" -> true, "X" -> true),
        hooks = List("h1" -> StrBool, "h2" -> StrOnly),
        apiHooks = List("h1")
      )
    ) { r =>
      for
        atBefore <- r.rec.hold("P", Point.BeforeHooks)
        merged   <- Promise.make[Nothing, PipelineTraceRecorder.Hold]
        done4    <- Promise.make[Nothing, Unit]
        go5      <- Promise.make[Nothing, Unit]
        done5    <- Promise.make[Nothing, Unit]
        go6      <- Promise.make[Nothing, Unit]
        p        <- r.start("P") {
          for
            _ <- r.eval("k1")
            _ <- r.eval("k1")
            _ <- r.eval("k1", Ty.Bool)
            h <- r.rec.hold("P", Point.ContextMerged)
            _ <- merged.succeed(h)
            _ <- r.eval("k1")
            _ <- done4.succeed(())
            _ <- go5.await
            _ <- r.eval("k1")
            _ <- done5.succeed(())
            _ <- go6.await
            _ <- r.eval("k1")
          yield ()
        }
        _ <- atBefore.reached.await
        _ <- r.addHook("h2")
        _ <- r.resume(atBefore)
        h <- merged.await
        _ <- h.reached.await
        _ <- r.clearApiHooks
        _ <- r.resume(h)
        _ <- done4.await
        _ <- r.clearHooks
        _ <- go5.succeed(())
        _ <- done5.await
        _ <- r.addApiHook("h2")
        _ <- go6.succeed(())
        _ <- p.await
      yield ()
    }

  /** The context layers a `before` hook sees (global, client, fiber-local), and a global set while P is held after its
    * context reads, which P does not see (OBS-2: the reads themselves have no point).
    */
  private val contextLayers =
    scenario(
      World(
        "context_layers",
        fibers = List("P" -> true, "X" -> true),
        hooks = List("h1" -> StrOnly),
        clientHooks = List("h1")
      )
    ) { r =>
      for
        set1  <- Promise.make[Nothing, Unit]
        held  <- Promise.make[Nothing, PipelineTraceRecorder.Hold]
        done2 <- Promise.make[Nothing, Unit]
        set3  <- Promise.make[Nothing, Unit]
        p     <- r.start("P") {
          for
            _ <- set1.await
            _ <- r.ctx("cP")(r.ctx("cC")(r.eval("k1")))
            h <- r.rec.hold("P", Point.ContextMerged)
            _ <- held.succeed(h)
            _ <- r.eval("k1")
            _ <- done2.succeed(())
            _ <- set3.await
            _ <- r.eval("k1")
          yield ()
        }
        _ <- r.setGlobal("g1")
        _ <- r.setClient("c1")
        _ <- set1.succeed(())
        h <- held.await
        _ <- h.reached.await
        _ <- r.setGlobal("g2")
        _ <- r.resume(h)
        _ <- done2.await
        _ <- r.setClient("c2")
        _ <- set3.succeed(())
        _ <- p.await
      yield ()
    }

  /** The teardown while an evaluation is held at StatusGate: the held evaluation is rejected with its own hooks; later
    * evaluations run with the cleared lists and contexts; an override is still served after the teardown.
    */
  private val teardownInFlight =
    scenario(
      World(
        "teardown_in_flight",
        fibers = List("P" -> true, "X" -> true),
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1"),
        overrides = List("T1" -> "k1")
      )
    ) { r =>
      for
        ready <- Promise.make[Nothing, Unit]
        gate  <- r.rec.hold("P", Point.StatusGate)
        done2 <- Promise.make[Nothing, Unit]
        added <- Promise.make[Nothing, Unit]
        p     <- r.start("P") {
          for
            _ <- ready.await
            _ <- r.eval("k1")
            _ <- r.eval("k1")
            _ <- done2.succeed(())
            _ <- added.await
            _ <- r.eval("k1", tier = Tier.Total)
            _ <- r.tx("T1", overrides = Map("k1" -> "ov"))(r.eval("k1"))
          yield ()
        }
        _ <- r.setGlobal("g1")
        _ <- r.setClient("c1")
        _ <- ready.succeed(())
        _ <- gate.reached.await
        _ <- r.teardown
        _ <- r.resume(gate)
        _ <- done2.await
        _ <- r.addHook("h1")
        _ <- added.succeed(())
        _ <- p.await
      yield ()
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Scenario 4: stage routing, defects, interruption
  // ---------------------------------------------------------------------------------------------------------------

  /** A real defect in each stage of a real hook: before (D-9's neighbour: the error stage over every hook), after (the
    * total tier serves the default), error on the coded route (D-11b) and on the typed route (D-11a, a provider that
    * throws), finallyAfter (D-9: the outer hook's finallyAfter never runs).
    */
  private val hookDefects =
    scenario(
      World("hook_defects", hooks = List("h1" -> StrBool, "h2" -> StrBool), clientHooks = List("h1", "h2"))
    ) { r =>
      val h1 = r.hooks("h1")
      val h2 = r.hooks("h2")
      r.start("P") {
        for
          _ <- h1.dieAt(Stage.Before) *> r.eval("k1")
          _ <- h2.dieAt(Stage.After) *> r.eval("k1", tier = Tier.Total)
          _ <- h2.dieAt(Stage.Error) *> r.eval("k1", Ty.Bool)
          _ <- h2.dieAt(Stage.Finally) *> r.eval("k1")
          _ <- r.script(Op.EvaluateString, Fault.Throw(new AssertionError("scripted provider failure")) -> "Throw")
          _ <- h2.dieAt(Stage.Error) *> r.eval("k1")
        yield ()
      }.flatMap(_.await)
    }

  /** D-10: in a transaction, a clean read whose after hook dies; the entry recorded before the stage stays, and the
    * next read is a hit on it.
    */
  private val txAfterDefectCache =
    scenario(World("tx_after_defect_cache", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      r.start("P") {
        r.tx("T1") {
          r.hooks("h1").dieAt(Stage.After) *> r.eval("k1") *> r.eval("k1") *> r.observe
        }
      }.flatMap(_.await)
    }

  /** One interrupt of C, held at `point`, inside P's transaction. `resumeAfter`: the hold is in an uninterruptible
    * region, so the interrupt waits and the hold is resumed after it. `after` runs once P is done (the counts).
    */
  private def interruptAt(
    name: String,
    point: Point,
    ty: Ty = Ty.Str,
    timed: Boolean = false,
    resumeAfter: Boolean = false
  )(after: (Run, PipelineTraceRecorder.Hold) => UIO[Any]) =
    scenario(
      World(
        s"interrupt_$name",
        fibers = List("P" -> true, "C" -> false),
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1")
      )
    ) { r =>
      for
        held  <- r.rec.hold("C", point)
        child <- Promise.make[Nothing, Fiber.Runtime[Nothing, Any]]
        p     <- r.start("P") {
          r.tx("T1") {
            for
              c <- r.fork("C")(r.eval("k1", ty, timed = timed))
              _ <- child.succeed(c)
              _ <- r.await("C", c)
              _ <- r.observe
            yield ()
          }
        }
        c <- child.await
        _ <- held.reached.await
        _ <- r.interrupt("C", c)
        _ <- ZIO.when(resumeAfter)(r.resume(held))
        _ <- p.await
        _ <- after(r, held)
      yield ()
    }

  private val noCounts: (Run, PipelineTraceRecorder.Hold) => UIO[Any] = (_, _) => ZIO.unit

  private val interrupts = List(
    interruptAt("context_merged", Point.ContextMerged)(noCounts),
    interruptAt("before_hooks", Point.BeforeHooks)(noCounts),
    interruptAt("transaction_lookup", Point.TransactionLookup)(noCounts),
    interruptAt("status_gate", Point.StatusGate)(noCounts),
    // OBS-8: the untimed CallForked comes before ZIO.blocking's yield, so the interrupted call never enters.
    interruptAt("call_forked_untimed", Point.CallForked)((r, _) => r.entered(Op.EvaluateString, 0)),
    interruptAt("call_returned", Point.CallReturned)(noCounts),
    interruptAt("decoded", Point.Decoded)(noCounts),
    interruptAt("gate_rechecked", Point.GateRechecked)(noCounts),
    interruptAt("after_hooks", Point.AfterHooks)(noCounts),
    interruptAt("error_hooks", Point.ErrorHooks, ty = Ty.Bool)(noCounts),
    interruptAt("finally_after", Point.FinallyAfter, resumeAfter = true)(noCounts),
    // D-13's region: the caller is interrupted while its call fiber is held before its CAS (an interruptible hold).
    interruptAt("call_starting_timed", Point.CallStarting, timed = true)((r, _) =>
      r.entered(Op.EvaluateString, 0) *> r.abandoned(0)
    )
  )

  /** The call is Running when the caller is interrupted: counted, then released by the call fiber's finalizer. The
    * caller is held at FinallyAfter (uninterruptible) until the call fiber has been resumed (F-1).
    */
  private val interruptCallForkedTimed =
    scenario(
      World(
        "interrupt_call_forked_timed",
        fibers = List("P" -> true, "C" -> false),
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1")
      )
    ) { r =>
      for
        forked    <- r.rec.hold("C", Point.CallForked)
        finalized <- r.rec.hold("C", Point.FinallyAfter)
        child     <- Promise.make[Nothing, Fiber.Runtime[Nothing, Any]]
        p         <- r.start("P") {
          r.tx("T1") {
            for
              c <- r.fork("C")(r.eval("k1", timed = true))
              _ <- child.succeed(c)
              _ <- r.await("C", c)
              _ <- r.observe
            yield ()
          }
        }
        c <- child.await
        _ <- forked.reached.await
        _ <- r.interrupt("C", c)
        _ <- finalized.reached.await
        _ <- r.abandoned(1)
        _ <- r.resume(forked)
        _ <- r.abandoned(0)
        _ <- r.entered(Op.EvaluateString, 1)
        _ <- r.resume(finalized)
        _ <- p.await
      yield ()
    }

  /** D-13's trigger path in the order holds can force: the caller is interrupted while its call fiber is held before
    * its CAS (CallStarting); the abandon finds the call NotStarted and skips it, and the call fiber, resumed while the
    * caller is held at FinallyAfter, finds it Skipped and never calls the provider. D-13 itself needs the call fiber's
    * CAS between the abandon's two CASes, which have no point between them (OBS-4): see [[stressUncountedCall]].
    */
  private val interruptCallStartingResumed =
    scenario(
      World(
        "interrupt_call_starting_resumed",
        fibers = List("P" -> true, "C" -> false),
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1")
      )
    ) { r =>
      for
        starting  <- r.rec.hold("C", Point.CallStarting)
        finalized <- r.rec.hold("C", Point.FinallyAfter)
        child     <- Promise.make[Nothing, Fiber.Runtime[Nothing, Any]]
        p         <- r.start("P") {
          r.tx("T1") {
            for
              c <- r.fork("C")(r.eval("k1", timed = true))
              _ <- child.succeed(c)
              _ <- r.await("C", c)
              _ <- r.observe
            yield ()
          }
        }
        c <- child.await
        _ <- starting.reached.await
        _ <- r.interrupt("C", c)
        _ <- finalized.reached.await
        _ <- r.resume(starting)
        _ <- r.entered(Op.EvaluateString, 0)
        _ <- r.abandoned(0)
        _ <- r.resume(finalized)
        _ <- p.await
      yield ()
    }

  /** The caller interrupted while it waits in the race on a call hung in the provider. */
  private val interruptInRace =
    scenario(
      World(
        "interrupt_in_race_hung",
        fibers = List("P" -> true, "C" -> false),
        hooks = List("h1" -> StrBool),
        clientHooks = List("h1")
      )
    ) { r =>
      for
        _     <- r.script(Op.EvaluateString, Fault.HangUntilReleased -> "HangUntilReleased", Fault.Succeed -> "Succeed")
        child <- Promise.make[Nothing, Fiber.Runtime[Nothing, Any]]
        p     <- r.start("P") {
          r.tx("T1") {
            for
              c <- r.fork("C")(r.eval("k1", timed = true))
              _ <- child.succeed(c)
              _ <- r.await("C", c)
              _ <- r.observe
            yield ()
          }
        }
        c <- child.await
        _ <- r.provider.awaitEntered(Op.EvaluateString, 1)
        _ <- r.entered(Op.EvaluateString, 1)
        _ <- r.interrupt("C", c)
        _ <- p.await
        _ <- r.abandoned(1)
        _ <- r.release
        _ <- r.abandoned(0)
      yield ()
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Scenario 5: the timed call
  // ---------------------------------------------------------------------------------------------------------------

  /** The timeout fires while the call fiber is held at CallForked (Running, inside `.uninterruptible`): the caller
    * fails, the call is counted, and the finalizer releases the count once the provider returns. The caller is held at
    * CallReturned until then (F-1). Evidence for F-3: the race's interrupt reaches the held call fiber, which still
    * calls the provider (Evaluator.scala:279); the current Trace.tla makes it take the interrupt instead.
    */
  private val timedTimeout =
    scenario(World("timed_timeout", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        forked   <- r.rec.hold("P", Point.CallForked)
        returned <- r.rec.hold("P", Point.CallReturned)
        p        <- r.start("P")(r.eval("k1", timed = true))
        _        <- forked.reached.await
        _        <- r.clockAdjust
        _        <- returned.reached.await
        _        <- r.abandoned(1)
        _        <- r.resume(forked)
        _        <- r.abandoned(0)
        _        <- r.entered(Op.EvaluateString, 1)
        _        <- r.resume(returned)
        _        <- p.await
      yield ()
    }

  /** [[timedTimeout]] in the order a timeout gives: the call fiber is resumed after the caller's evaluation has ended.
    * Evidence for F-1: Trace.tla's ResumeLine picks the call fiber's hold through `ev[f].timed`, reset by FinishEval.
    */
  private val timedTimeoutLate =
    scenario(World("timed_timeout_late", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        forked <- r.rec.hold("P", Point.CallForked)
        p      <- r.start("P")(r.eval("k1", timed = true))
        _      <- forked.reached.await
        _      <- r.clockAdjust
        _      <- p.await
        _      <- r.abandoned(1)
        _      <- r.resume(forked)
        _      <- r.abandoned(0)
        _      <- r.entered(Op.EvaluateString, 1)
      yield ()
    }

  /** The timeout fires while the call is parked in the provider (Running, inside `.uninterruptible`): the caller fails
    * and counts the call; once released, the provider returns and the call fiber's finalizer releases the count. The
    * caller is off the supervisor (the parked call is Running) and held at CallReturned until the count is back to 0.
    */
  private val timedTimeoutHung =
    scenario(World("timed_timeout_hung", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        _        <- r.script(Op.EvaluateString, Fault.HangUntilReleased -> "HangUntilReleased")
        returned <- r.rec.hold("P", Point.CallReturned)
        p        <- r.startOffClock("P")(r.eval("k1", timed = true))
        _        <- r.provider.awaitEntered(Op.EvaluateString, 1)
        _        <- r.entered(Op.EvaluateString, 1)
        _        <- r.awaitTimer
        _        <- r.clockAdjust
        _        <- returned.reached.await
        _        <- r.abandoned(1)
        _        <- r.release
        _        <- r.abandoned(0)
        _        <- r.resume(returned)
        _        <- p.await
      yield ()
    }

  /** D-14, answered: a timed evaluation inside `.uninterruptible` whose provider answers at once still waits for its
    * timer (the race cannot interrupt it), and is served once the clock passes the timeout.
    */
  private val timedUnintAnswer =
    scenario(World("timed_unint_answer", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        forked <- r.rec.hold("P", Point.CallForked)
        p      <- r.start("P")(r.eval("k1", timed = true, unint = true))
        _      <- r.resume(forked)
        _      <- r.clockAdjust
        _      <- p.await
        _      <- r.entered(Op.EvaluateString, 1)
        _      <- r.abandoned(0)
      yield ()
    }

  /** D-14, timed out: the timer fires while the call fiber is held, the race child cannot be interrupted, and the
    * caller fails only once the provider has answered (nothing is counted: the call finished first).
    */
  private val timedUnintTimeout =
    scenario(World("timed_unint_timeout", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        forked <- r.rec.hold("P", Point.CallForked)
        p      <- r.start("P")(r.eval("k1", timed = true, unint = true))
        _      <- forked.reached.await
        _      <- r.clockAdjust
        _      <- r.resume(forked)
        _      <- p.await
        _      <- r.abandoned(0)
        _      <- r.entered(Op.EvaluateString, 1)
      yield ()
    }

  /** The abandoned-call cap (1): a call timed out while parked in the provider (counted, still Running) rejects the
    * next timed call; once released and returned, the count is back to 0 and a timed call runs again.
    */
  private val capReject =
    scenario(World("cap_reject", hooks = List("h1" -> StrOnly), clientHooks = List("h1"), maxAbandoned = 1)) { r =>
      for
        _     <- r.script(Op.EvaluateString, Fault.HangUntilReleased -> "HangUntilReleased", Fault.Succeed -> "Succeed")
        first <- Promise.make[Nothing, Unit]
        go2   <- Promise.make[Nothing, Unit]
        second <- Promise.make[Nothing, Unit]
        go3    <- Promise.make[Nothing, Unit]
        p      <- r.startOffClock("P") {
          r.eval("k1", timed = true) *> first.succeed(()) *> go2.await *>
            r.eval("k1", timed = true) *> second.succeed(()) *> go3.await *>
            r.eval("k1", timed = true)
        }
        _ <- r.provider.awaitEntered(Op.EvaluateString, 1)
        _ <- r.entered(Op.EvaluateString, 1)
        _ <- r.awaitTimer
        _ <- r.clockAdjust
        _ <- first.await
        _ <- r.abandoned(1)
        _ <- go2.succeed(())
        _ <- second.await
        _ <- r.release
        _ <- r.abandoned(0)
        _ <- go3.succeed(())
        _ <- p.await
        _ <- r.entered(Op.EvaluateString, 2)
      yield ()
    }

  /** Provider faults at the real call site: a throw (an Error, which the SDK does not catch), an undecodable answer
    * (WrongBox), then answers, timed and untimed.
    */
  private val providerFaults =
    scenario(World("provider_faults", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        _ <- r.script(
          Op.EvaluateString,
          Fault.Throw(new AssertionError("scripted provider failure")) -> "Throw",
          Fault.Answer(AnswerShape.WrongBox)                           -> "WrongBox",
          Fault.Succeed                                                -> "Succeed"
        )
        p <- r.start("P") {
          r.eval("k1") *> r.eval("k1", timed = true) *> r.eval("k1", timed = true) *>
            r.eval("k1", tier = Tier.Total)
        }
        _ <- p.await
        _ <- r.entered(Op.EvaluateString, 4)
      yield ()
    }

  /** A provider answer coded PROVIDER_NOT_READY, which the library promotes to `ProviderNotReady` at `Decoded`
    * (Evaluator.scala:417-420). The provider throws the SDK's `ProviderNotReadyError`, an `Exception` the SDK's client
    * catches and reports as the details' error code (unlike the `AssertionError` of `provider_faults`, which escapes
    * it). Untimed on the typed tier, timed on the total tier, and inside a transaction, where the failure records
    * nothing and the next read reaches the provider again.
    */
  private val providerCodedNotReady =
    scenario(World("provider_coded_not_ready", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      val notReady = Fault.Throw(new dev.openfeature.sdk.exceptions.ProviderNotReadyError("scripted not ready"))
      for
        _ <- r.script(
          Op.EvaluateString,
          notReady      -> "ThrowNotReady",
          notReady      -> "ThrowNotReady",
          notReady      -> "ThrowNotReady",
          Fault.Succeed -> "Succeed"
        )
        p <- r.start("P") {
          r.eval("k1") *> r.eval("k1", tier = Tier.Total, timed = true) *>
            r.tx("T1")(r.eval("k1") *> r.eval("k1") *> r.observe)
        }
        _ <- p.await
        _ <- r.entered(Op.EvaluateString, 4)
      yield ()
    }

  /** An untimed call hung in the provider until released. */
  private val providerHang =
    scenario(World("provider_hang", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { r =>
      for
        _ <- r.script(Op.EvaluateString, Fault.HangUntilReleased -> "HangUntilReleased", Fault.Succeed -> "Succeed")
        p <- r.start("P")(r.eval("k1") *> r.eval("k1", tier = Tier.Details))
        _ <- r.provider.awaitEntered(Op.EvaluateString, 1)
        _ <- r.entered(Op.EvaluateString, 1)
        _ <- r.release
        _ <- p.await
        _ <- r.entered(Op.EvaluateString, 2)
      yield ()
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Stress runs: interleavings between two steps with no point between them
  // ---------------------------------------------------------------------------------------------------------------

  /** D-5 (OBS-1): P evaluates while X moves h1 from the API tier to the client tier, two calls back to back. The
    * interleaving: both changes between P's two hook-list reads (HookPipeline.scala:27-28), so h1 runs twice in one
    * evaluation. The check (`ran != 1`) also counts 0 runs, which is P reading both tiers between X's two calls: a
    * state that existed, not D-5 (INSTRUMENTATION.md, "Stress runs"). Trace.tla accepts such a hit.
    */
  private val stressTornHooks =
    stress(
      World(
        "stress_torn_hooks",
        fibers = List("P" -> true, "X" -> true),
        hooks = List("h1" -> StrBool),
        apiHooks = List("h1")
      )
    ) { (r, i) =>
      for
        go    <- Promise.make[Nothing, Unit]
        p     <- r.start("P")(go.await *> r.eval("k1"))
        _     <- go.succeed(())
        _     <- ZIO.yieldNow.repeatN(i % 64)
        _     <- r.moveApiHookToClient("h1")
        _     <- p.await
        lines <- r.rec.runLines
        ran = lines.count(_._2.get("point").contains("HookBefore"))
      yield Option.when(ran != 1)(s"h1's before ran $ran times in one evaluation")
    }

  /** D-6 (OBS-2): P evaluates while X sets both contexts back to back. The interleaving: both sets between P's global
    * and client reads (Evaluator.scala:66-67), so the before hook sees `g0` with `c1`, a pair that never existed.
    */
  private val stressTornContext =
    stress(
      World(
        "stress_torn_context",
        fibers = List("P" -> true, "X" -> true),
        hooks = List("h1" -> StrOnly),
        clientHooks = List("h1")
      )
    ) { (r, i) =>
      for
        go    <- Promise.make[Nothing, Unit]
        p     <- r.start("P")(go.await *> r.eval("k1"))
        _     <- go.succeed(())
        _     <- ZIO.yieldNow.repeatN(i % 32)
        _     <- r.setBoth("g1", "c1")
        _     <- p.await
        lines <- r.rec.runLines
        seen = lines.collectFirst { case (_, l) if l.get("point").contains("HookBefore") => (l("g"), l("c")) }
      yield seen.collect { case ("g0", "c1") => "the before hook saw g0 with c1" }
    }

  /** D-13 (OBS-4): the caller is interrupted while its call fiber is held at CallStarting, and the call fiber is
    * resumed after a varying number of yields. The interleaving: the call fiber's CAS (Evaluator.scala:278) between the
    * abandon's two CASes (:266, :268), so the call runs, hung in the provider, and is not counted.
    */
  private val stressUncountedCall =
    stress(World("stress_uncounted_call", hooks = List("h1" -> StrOnly), clientHooks = List("h1"))) { (r, i) =>
      for
        _        <- r.script(Op.EvaluateString, Fault.HangUntilReleased -> "HangUntilReleased")
        starting <- r.rec.hold("P", Point.CallStarting)
        p        <- r.start("P")(r.eval("k1", timed = true))
        _        <- starting.reached.await
        _        <- r.interrupt("P", p)
        _        <- ZIO.yieldNow.repeatN(i % 32)
        _        <- r.resume(starting)
        _        <- p.await
        // Once P is done, both CASes of its abandon are: a call fiber that won the CAS enters the provider at once.
        _       <- r.entered(Op.EvaluateString, 1, budget = 5000)
        entered <- r.provider.entered(Op.EvaluateString)
        counted = r.ff.abandonedCallCount
        _ <- r.abandoned(counted)
        _ <- r.release
        _ <- r.abandoned(0)
      yield Option.when(entered == 1 && counted == 0)("the call entered the provider and was not counted")
    }

  def spec =
    suite("EvaluationPipelineTraceSpec")(
      (List(
        txConcurrentMiss,
        txCrossTypeRead,
        txOverride,
        txForkOutlivesBlock,
        txForeignJoin,
        txJoinAfterBlock,
        txNestedPolicies,
        hookSnapshot,
        contextLayers,
        teardownInFlight,
        hookDefects,
        txAfterDefectCache,
        interruptInRace,
        interruptCallForkedTimed,
        interruptCallStartingResumed,
        timedTimeout,
        timedTimeoutLate,
        timedTimeoutHung,
        timedUnintAnswer,
        timedUnintTimeout,
        capReject,
        providerFaults,
        providerCodedNotReady,
        providerHang
      ) ++ interrupts ++ List(stressTornHooks, stressTornContext, stressUncountedCall))*
    ) @@ TestAspect.sequential @@ TestAspect.timeout(90.seconds)
