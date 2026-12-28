package zio.openfeature

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  Value
}
import zio._
import zio.openfeature.internal.{EvaluationProbe, FeatureFlagsFactories, ProviderEvaluations}
import zio.test._
import zio.test.TestAspect.{sequential, withLiveClock}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** A hook's stages stay paired when its `supportedFlagTypes` changes while an evaluation runs: `finallyAfter` runs
  * "always, last" (docs/hooks.md, "Writing a hook") for a hook whose `before` ran, and no stage runs for one that sat
  * out.
  */
object HookTypeFilterStabilitySpec extends ZIOSpecDefault {

  private class FlagProvider extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "Filter" }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](true, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** Records its stages; the types it supports are whatever `types` holds when asked. */
  final private class SwitchableHook(types: AtomicReference[Set[FlagValueType]], ran: Ref[List[String]])
      extends FeatureHook {
    override def supportedFlagTypes: Set[FlagValueType] = types.get()

    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      ran.update(_ :+ "before").as(None)
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ "after")
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ "finallyAfter")
  }

  /** The stages a hook runs in one boolean evaluation, when its types change from `initially` to `later` after the
    * `before` stage.
    */
  private def stagesOf(initially: Set[FlagValueType], later: Set[FlagValueType])(
    register: FeatureHook => FeatureHook
  ): Task[List[String]] =
    ZIO.scoped {
      val types  = new AtomicReference(initially)
      val change = new EvaluationProbe {
        def at(point: EvaluationProbe.Point): UIO[Unit] =
          ZIO.succeed(types.set(later)).when(point == EvaluationProbe.Point.TransactionLookup).unit
      }
      for {
        ran <- Ref.make(List.empty[String])
        ff  <- FeatureFlagsFactories.build(
          new FlagProvider,
          domain = Some(s"type-filter-${java.util.UUID.randomUUID()}"),
          version = None,
          initialHooks = List(register(new SwitchableHook(types, ran))),
          statusRef = None,
          addShutdownFinalizer = true,
          apiOverride = Some(OpenFeatureAPI.createIsolated()),
          evaluationProbe = change
        )
        _      <- ff.boolean("flag", false).mapError(e => new RuntimeException(e.message))
        stages <- ran.get
      } yield stages
    }

  private val none: Set[FlagValueType]    = Set.empty
  private val boolean: Set[FlagValueType] = Set(FlagValueType.Boolean)

  /** The three ways to register `hook`: directly, in a composite, and in a composite inside a composite. */
  private val places: List[FeatureHook => FeatureHook] = List(
    hook => hook,
    hook => FeatureHook.compose(List(hook)),
    hook => FeatureHook.compose(List(FeatureHook.compose(List(hook))))
  )

  /** Records its stages and how often it was asked for its types, which `types` answers by that count, from 1. */
  final private class CountingHook(types: Int => Set[FlagValueType], ran: Ref[List[String]]) extends FeatureHook {
    val asked = new AtomicInteger(0)

    override def supportedFlagTypes: Set[FlagValueType] = types(asked.incrementAndGet())

    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      ran.update(_ :+ "before").as(None)
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ "after")
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ "finallyAfter")
  }

  private def named(name: String, ran: Ref[List[String]]): FeatureHook = new FeatureHook {
    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      ran.update(_ :+ s"$name.before").as(None)
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ s"$name.after")
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
      ran.update(_ :+ s"$name.error")
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      ran.update(_ :+ s"$name.finallyAfter")
  }

  /** One typed boolean evaluation with `hooks`: how it ended, and how often the provider was called. */
  private def evaluate(hooks: List[FeatureHook]): Task[(Exit[FeatureFlagError, Boolean], Int)] =
    ZIO.scoped {
      val calls    = new AtomicInteger(0)
      val provider = new FlagProvider {
        override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
          val _ = calls.incrementAndGet()
          super.getBooleanEvaluation(k, d, c)
        }
      }
      for {
        ff <- FeatureFlagsFactories.build(
          provider,
          domain = Some(s"type-filter-${java.util.UUID.randomUUID()}"),
          version = None,
          initialHooks = hooks,
          statusRef = None,
          addShutdownFinalizer = true,
          apiOverride = Some(OpenFeatureAPI.createIsolated())
        )
        exit <- ff.boolean("flag", false).exit
      } yield (exit, calls.get())
    }

  /** What a hook between `a` and `z` that cannot say which types it supports leaves behind, in each of: registered
    * directly, between them in one composite, and nested in that composite.
    */
  private def brokenBetween(broken: FeatureHook) = {
    val registrations: List[(FeatureHook, FeatureHook) => List[FeatureHook]] = List(
      (a, z) => List(a, broken, z),
      (a, z) => List(FeatureHook.compose(List(a, broken, z))),
      (a, z) => List(FeatureHook.compose(List(a, FeatureHook.compose(List(broken)), z)))
    )
    ZIO.foreach(registrations) { register =>
      for {
        ran      <- Ref.make(List.empty[String])
        since    <- ZTestLogger.logOutput.map(_.length)
        outcome  <- evaluate(register(named("a", ran), named("z", ran)))
        stages   <- ran.get
        warnings <- ZTestLogger.logOutput.map(_.drop(since).count(_.message().startsWith("A hook's ")))
        defects = outcome._1.causeOption.toList.flatMap(_.defects)
      } yield (stages, defects, outcome._2, warnings)
    }
  }

  private val stagesAroundBroken: List[String] =
    List("a.before", "z.error", "a.error", "z.finallyAfter", "a.finallyAfter")

  def spec = suite("HookTypeFilterStabilitySpec")(
    test("a hook whose before ran gets after and finallyAfter when it drops the flag's type meanwhile") {
      for {
        stages <- stagesOf(initially = boolean, later = none)(identity)
      } yield assertTrue(stages == List("before", "after", "finallyAfter"))
    },
    test("a composed hook whose before did not run gets no later stage when it adds the flag's type meanwhile") {
      for {
        stages <- stagesOf(initially = none, later = boolean)(hook => FeatureHook.compose(List(hook)))
      } yield assertTrue(stages == List.empty[String])
    },
    test("a hook is asked for its types once per evaluation, however it is registered") {
      for {
        asked <- ZIO.foreach(places) { register =>
          for {
            ran <- Ref.make(List.empty[String])
            hook = new CountingHook(_ => boolean, ran)
            _ <- evaluate(List(register(hook)))
          } yield hook.asked.get()
        }
      } yield assertTrue(asked == List(1, 1, 1))
    },
    test("a hook that supports the type only the first time it is asked runs all its stages") {
      for {
        stages <- ZIO.foreach(places) { register =>
          for {
            ran <- Ref.make(List.empty[String])
            hook = new CountingHook(n => if (n == 1) boolean else none, ran)
            _      <- evaluate(List(register(hook)))
            stages <- ran.get
          } yield stages
        }
      } yield assertTrue(
        stages == List(
          List("before", "after", "finallyAfter"),
          List("before", "after", "finallyAfter"),
          List("before", "after", "finallyAfter")
        )
      )
    },
    test("a supportedFlagTypes that throws is a defect in that hook's before, reported once") {
      val broken = new FeatureHook {
        override def supportedFlagTypes: Set[FlagValueType] = throw new RuntimeException("broken types")
      }
      for {
        observed <- brokenBetween(broken)
        stages   = observed.map(_._1)
        messages = observed.map(_._2.map(_.getMessage))
        calls    = observed.map(_._3)
        warnings = observed.map(_._4)
      } yield assertTrue(
        stages == List(stagesAroundBroken, stagesAroundBroken, stagesAroundBroken),
        messages == List(List("broken types"), List("broken types"), List("broken types")),
        calls == List(0, 0, 0),
        warnings == List(0, 0, 0)
      )
    },
    test("a supportedFlagTypes that returns null is a defect in that hook's before, reported once") {
      val broken = new FeatureHook {
        override def supportedFlagTypes: Set[FlagValueType] = null
      }
      for {
        observed <- brokenBetween(broken)
        stages   = observed.map(_._1)
        kinds    = observed.map(_._2.map(_.getClass.getSimpleName))
        calls    = observed.map(_._3)
        warnings = observed.map(_._4)
      } yield assertTrue(
        stages == List(stagesAroundBroken, stagesAroundBroken, stagesAroundBroken),
        kinds == List(List("NullPointerException"), List("NullPointerException"), List("NullPointerException")),
        calls == List(0, 0, 0),
        warnings == List(0, 0, 0)
      )
    }
  ) @@ sequential @@ withLiveClock @@ TestAspect.timeout(60.seconds)
}
