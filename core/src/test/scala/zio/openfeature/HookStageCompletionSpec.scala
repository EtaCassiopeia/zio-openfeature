package zio.openfeature

import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  Value
}
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._
import zio.test.TestAspect.{sequential, withLiveClock}

/** A defect in one hook's `error` or `finallyAfter` does not keep the other hooks from running that stage:
  * `finallyAfter` runs "always, last" and `error` whenever the evaluation failed (docs/hooks.md, "Writing a hook"; spec
  * §4.4.3 and §4.4.4). The defect is logged and the evaluation keeps its own outcome; interruption still propagates.
  */
object HookStageCompletionSpec extends ZIOSpecDefault {

  private class FlagProvider extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "Completion" }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](true, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      if (k == "missing") ProviderEvaluations.error[String](d, OFErrorCode.FLAG_NOT_FOUND, "not found")
      else ProviderEvaluations.of[String]("served", "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  private def defect(message: String): UIO[Nothing] = ZIO.die(new RuntimeException(message))

  /** Records its `error` and `finallyAfter` as "name.stage", and dies in the stage named by `diesIn`. */
  private def recorder(name: String, ran: Ref[List[String]], diesIn: String = ""): FeatureHook = new FeatureHook {
    private def stage(stage: String): UIO[Unit] =
      ran.update(_ :+ s"$name.$stage") *>
        ZIO.when(stage == diesIn)(defect(s"defect in $name.$stage")).unit

    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] = stage("error")
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      stage("finallyAfter")
  }

  /** Records "name.stage" and then runs `andThen` in the stage named by `in`; only records in the other one. */
  private def acting(name: String, ran: Ref[List[String]], in: String)(andThen: UIO[Unit]): FeatureHook =
    new FeatureHook {
      private def stage(stage: String): UIO[Unit] =
        ran.update(_ :+ s"$name.$stage") *> (if (stage == in) andThen else ZIO.unit)

      override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] = stage("error")
      override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
        stage("finallyAfter")
    }

  private def buildFF(
    hooks: List[FeatureHook],
    fallbackLogging: FallbackLogging = FallbackLogging.Default
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlags.build(
      new FlagProvider,
      domain = Some(s"hook-completion-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = hooks,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated()),
      fallbackLogging = fallbackLogging
    )

  /** The stages run by an API hook and a client hook, the latter dying in `diesIn`, in one evaluation of `flag`. */
  private def stagesOf(flag: String, diesIn: String): Task[List[String]] =
    ZIO.scoped {
      for {
        ran    <- Ref.make(List.empty[String])
        ff     <- buildFF(List(recorder("client", ran, diesIn)))
        _      <- ff.addZioApiHook(recorder("api", ran))
        _      <- ff.string(flag, "default").exit
        stages <- ran.get
      } yield stages
    }

  // The test logger accumulates across tests in the same runtime, so every test measures from its own baseline.
  private def baseline: UIO[Int] = ZTestLogger.logOutput.map(_.length)

  /** The defects of each warning about a hook logged since `since`, one list per line, in the order of the cause. */
  private def hookWarnings(since: Int): UIO[List[List[String]]] =
    ZTestLogger.logOutput.map(
      _.drop(since)
        .filter(e => e.logLevel == LogLevel.Warning && e.message().startsWith("A hook's "))
        .map(_.cause.defects.map(_.getMessage))
        .toList
    )

  private val clientDiesInFinally: FeatureHook = new FeatureHook {
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      defect("defect in finallyAfter")
  }

  private val clientDiesInError: FeatureHook = new FeatureHook {
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
      defect("defect in error")
  }

  private val allStages = List("client.error", "api.error", "client.finallyAfter", "api.finallyAfter")

  def spec = suite("HookStageCompletionSpec")(
    test("an API hook's finallyAfter runs when a client hook's finallyAfter dies") {
      for {
        stages <- stagesOf("flag", diesIn = "finallyAfter")
      } yield assertTrue(stages == List("client.finallyAfter", "api.finallyAfter"))
    },
    test("an API hook's error stage runs when a client hook's error stage dies") {
      for {
        stages <- stagesOf("missing", diesIn = "error")
      } yield assertTrue(stages == List("client.error", "api.error", "client.finallyAfter", "api.finallyAfter"))
    },
    test("a clean typed evaluation keeps the provider's value when finallyAfter dies") {
      ZIO.scoped {
        for {
          ff    <- buildFF(List(clientDiesInFinally))
          value <- ff.string("flag", "default")
        } yield assertTrue(value == "served")
      }
    },
    test("a clean total evaluation keeps the provider's value when finallyAfter dies") {
      ZIO.scoped {
        for {
          ff  <- buildFF(List(clientDiesInFinally))
          res <- ff.resolveOrDefault[String]("flag", "default")
        } yield assertTrue(res.value == "served", res.errorCode.isEmpty, res.reason == ResolutionReason.Static)
      }
    },
    test("a typed evaluation fails with the flag's error, and no defect, when error dies") {
      ZIO.scoped {
        for {
          ff   <- buildFF(List(clientDiesInError))
          exit <- ff.string("missing", "default").exit
        } yield assertTrue(
          exit.causeOption.map(_.failures) == Some(List(FeatureFlagError.FlagNotFound("missing"))),
          exit.causeOption.map(_.defects) == Some(Nil)
        )
      }
    },
    test("a total evaluation keeps the flag's error code when error dies") {
      ZIO.scoped {
        for {
          ff  <- buildFF(List(clientDiesInError))
          res <- ff.resolveOrDefault[String]("missing", "default")
        } yield assertTrue(res.value == "default", res.errorCode == Some(ErrorCode.FlagNotFound))
      }
    },
    test("a stage that throws before returning an effect does not stop the other hooks") {
      val throwing = new FeatureHook {
        override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
          throw new RuntimeException("thrown in error")
        override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
          throw new RuntimeException("thrown in finallyAfter")
      }
      ZIO.scoped {
        for {
          ran    <- Ref.make(List.empty[String])
          ff     <- buildFF(List(throwing))
          _      <- ff.addZioApiHook(recorder("api", ran))
          base   <- baseline
          exit   <- ff.string("missing", "default").exit
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(
          stages == List("api.error", "api.finallyAfter"),
          exit.causeOption.map(_.defects) == Some(Nil),
          logged == List(List("thrown in error"), List("thrown in finallyAfter"))
        )
      }
    },
    test("a composite with two dying hooks runs every hook and logs their defects on one line, in run order") {
      ZIO.scoped {
        for {
          ran <- Ref.make(List.empty[String])
          composite = FeatureHook.compose(
            List(
              recorder("first", ran),
              recorder("second", ran, "finallyAfter"),
              recorder("third", ran, "finallyAfter"),
              recorder("fourth", ran)
            )
          )
          ff     <- buildFF(List(recorder("before", ran), composite, recorder("after", ran)))
          base   <- baseline
          _      <- ff.string("flag", "default")
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(
          stages == List(
            "after.finallyAfter",
            "fourth.finallyAfter",
            "third.finallyAfter",
            "second.finallyAfter",
            "first.finallyAfter",
            "before.finallyAfter"
          ),
          logged == List(List("defect in third.finallyAfter", "defect in second.finallyAfter"))
        )
      }
    },
    test("a finallyAfter that dies on every evaluation of a flag is logged once per window") {
      ZIO.scoped {
        for {
          ff     <- buildFF(List(clientDiesInFinally))
          base   <- baseline
          _      <- ZIO.foreachDiscard(1 to 100)(_ => ff.string("flag", "default"))
          logged <- hookWarnings(base)
        } yield assertTrue(logged == List(List("defect in finallyAfter")))
      }
    },
    test("FallbackLogging.Off still logs a hook defect, at the bounded rate") {
      ZIO.scoped {
        for {
          ff     <- buildFF(List(clientDiesInFinally), FallbackLogging.Off)
          base   <- baseline
          _      <- ZIO.foreachDiscard(1 to 100)(_ => ff.string("flag", "default"))
          logged <- hookWarnings(base)
        } yield assertTrue(logged == List(List("defect in finallyAfter")))
      }
    },
    test("a finallyAfter that ends in interruption interrupts the evaluation after the other hooks ran") {
      ZIO.scoped {
        for {
          ran    <- Ref.make(List.empty[String])
          ff     <- buildFF(List(acting("client", ran, "finallyAfter")(ZIO.interrupt)))
          _      <- ff.addZioApiHook(recorder("api", ran))
          base   <- baseline
          exit   <- ff.string("flag", "default").fork.flatMap(_.await)
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(
          exit.isInterrupted,
          stages == List("client.finallyAfter", "api.finallyAfter"),
          logged.isEmpty
        )
      }
    },
    test("an error stage that ends in interruption interrupts the evaluation after the other hooks ran") {
      ZIO.scoped {
        for {
          ran    <- Ref.make(List.empty[String])
          ff     <- buildFF(List(acting("client", ran, "error")(ZIO.interrupt)))
          _      <- ff.addZioApiHook(recorder("api", ran))
          base   <- baseline
          exit   <- ff.string("missing", "default").fork.flatMap(_.await)
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(exit.isInterrupted, stages == allStages, logged.isEmpty)
      }
    },
    test("an evaluation interrupted during error stops that stage and still runs finallyAfter") {
      ZIO.scoped {
        for {
          ran     <- Ref.make(List.empty[String])
          entered <- Promise.make[Nothing, Unit]
          ff      <- buildFF(List(acting("client", ran, "error")(entered.succeed(()) *> ZIO.never)))
          _       <- ff.addZioApiHook(recorder("api", ran))
          fiber   <- ff.string("missing", "default").fork
          _       <- entered.await
          exit    <- fiber.interrupt
          stages  <- ran.get
        } yield assertTrue(
          exit.isInterrupted,
          stages == List("client.error", "client.finallyAfter", "api.finallyAfter")
        )
      }
    },
    test("an evaluation interrupted during finallyAfter completes the stage and still ends interrupted") {
      ZIO.scoped {
        for {
          ran     <- Ref.make(List.empty[String])
          entered <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          client = acting("client", ran, "finallyAfter")(entered.succeed(()) *> release.await)
          ff     <- buildFF(List(client))
          _      <- ff.addZioApiHook(recorder("api", ran, "finallyAfter"))
          base   <- baseline
          fiber  <- ff.string("flag", "default").fork
          _      <- entered.await
          _      <- ZIO.fiberId.flatMap(id => fiber.interruptAsFork(id))
          _      <- release.succeed(())
          exit   <- fiber.await
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(
          exit.isInterrupted,
          stages == List("client.finallyAfter", "api.finallyAfter"),
          logged == List(List("defect in api.finallyAfter"))
        )
      }
    },
    test("an error stage whose cause holds a defect and an interruption counts as a defect") {
      val both: UIO[Nothing] = ZIO.failCause(
        Cause.die(new RuntimeException("defect in a branch")) && Cause.interrupt(FiberId.None)
      )
      ZIO.scoped {
        for {
          ran    <- Ref.make(List.empty[String])
          ff     <- buildFF(List(acting("client", ran, "error")(both)))
          _      <- ff.addZioApiHook(recorder("api", ran))
          base   <- baseline
          exit   <- ff.string("missing", "default").exit
          stages <- ran.get
          logged <- hookWarnings(base)
        } yield assertTrue(
          exit.causeOption.map(_.failures) == Some(List(FeatureFlagError.FlagNotFound("missing"))),
          exit.causeOption.map(_.isInterrupted) == Some(false),
          stages == allStages,
          logged == List(List("defect in a branch"))
        )
      }
    }
  ) @@ sequential @@ withLiveClock @@ TestAspect.timeout(60.seconds)
}
