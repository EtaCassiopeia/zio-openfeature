package zio.openfeature

import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  Value
}
import java.util.concurrent.CountDownLatch
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.stream.SubscriptionRef
import zio.test._
import zio.test.TestAspect.{sequential, timeout, withLiveClock}

/** The metrics hooks report each evaluation once, and as a failure whenever the `error` stage ran.
  *
  * `after` runs in reverse registration order, so a metrics hook registered last has already seen a clean answer when a
  * hook registered before it dies, and `error` then runs for every hook.
  */
object MetricsHookSingleReportSpec extends ZIOSpecDefault {

  /** Answers boolean flags with `true`: "missing" is not found, "throws" throws, and "blocked" waits for `release`. */
  final private class FlagProvider(entered: CountDownLatch, release: CountDownLatch) extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "flags" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      if (k == "throws") throw new RuntimeException("thrown by the provider")
      if (k == "blocked") {
        entered.countDown()
        release.await()
      }
      if (k == "missing") ProviderEvaluations.error[java.lang.Boolean](d, OFErrorCode.FLAG_NOT_FOUND, "not found")
      else ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of[String]("v", "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  final private case class Strict(raw: String)

  implicit private val strictType: FlagType[Strict] = new FlagType[Strict] {
    def typeName: String                           = "Strict"
    override def wire: WireType                    = WireType.String
    def defaultValue: Strict                       = Strict("")
    def decode(value: Any): Either[String, Strict] = Left("does not decode")
    override def encode(value: Strict): Any        = value.raw
  }

  private def build(
    hooks: List[FeatureHook],
    statusRef: Option[SubscriptionRef[ProviderStatus]] = None,
    evaluationTimeout: Duration = 5.seconds,
    entered: CountDownLatch = new CountDownLatch(1),
    release: CountDownLatch = new CountDownLatch(1)
  ): ZIO[Scope, Throwable, FeatureFlags] =
    FeatureFlags
      .build(
        new FlagProvider(entered, release),
        domain = Some(s"metrics-once-${java.util.UUID.randomUUID()}"),
        version = None,
        initialHooks = hooks,
        statusRef = statusRef,
        addShutdownFinalizer = true,
        apiOverride = Some(OpenFeatureAPI.createIsolated()),
        evaluationTimeout = Some(evaluationTimeout)
      )
      // Frees a call still blocked in the provider before the instance shuts down.
      .tap(_ => ZIO.addFinalizer(ZIO.succeed(release.countDown())))

  private def acting(
    onBefore: UIO[Unit] = ZIO.unit,
    onAfter: UIO[Unit] = ZIO.unit,
    onError: UIO[Unit] = ZIO.unit,
    onFinally: UIO[Unit] = ZIO.unit
  ): FeatureHook = new FeatureHook {
    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      onBefore.as(None)
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] = onAfter
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit]         = onError
    override def finallyAfter(c: HookContext, d: Option[FlagResolution[_]], h: HookHints): UIO[Unit] = onFinally
  }

  private def defect(stage: String): UIO[Nothing] = ZIO.die(new RuntimeException(s"defect in $stage"))

  private val afterDies: FeatureHook = acting(onAfter = defect("after"))

  private def recording(reports: Ref[List[Boolean]]): FeatureHook =
    FeatureHook.metrics((_, _, success) => reports.update(_ :+ success))

  /** What the metrics hook reported for one typed read of `key`, with the other hooks placed by `hooks`. */
  private def reportsOf(key: String = "flag")(hooks: FeatureHook => List[FeatureHook]): Task[List[Boolean]] =
    ZIO.scoped {
      for {
        reports <- Ref.make(List.empty[Boolean])
        ff      <- build(hooks(recording(reports)))
        _       <- ff.boolean(key, default = false).exit
        seen    <- reports.get
      } yield seen
    }

  /** Interrupts a typed read of `key` once a hook has run the effect it was handed, which then never returns. */
  private def reportsWhenInterrupted(key: String = "flag")(
    hooks: (FeatureHook, UIO[Unit]) => List[FeatureHook]
  ): Task[(Boolean, List[Boolean])] =
    ZIO.scoped {
      for {
        reports <- Ref.make(List.empty[Boolean])
        entered <- Promise.make[Nothing, Unit]
        ff      <- build(hooks(recording(reports), entered.succeed(()) *> ZIO.never))
        fiber   <- ff.boolean(key, default = false).fork
        _       <- entered.await
        exit    <- fiber.interrupt
        seen    <- reports.get
      } yield (exit.isInterrupted, seen)
    }

  /** As above, for a `finallyAfter`, which runs uninterruptibly and is released after the interrupt is sent. */
  private def reportsWhenInterruptedInFinally(
    hooks: (FeatureHook, UIO[Unit]) => List[FeatureHook]
  ): Task[(Boolean, List[Boolean])] =
    ZIO.scoped {
      for {
        reports <- Ref.make(List.empty[Boolean])
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        ff      <- build(hooks(recording(reports), entered.succeed(()) *> release.await))
        fiber   <- ff.boolean("flag", default = false).fork
        _       <- entered.await
        _       <- ZIO.fiberId.flatMap(id => fiber.interruptAsFork(id))
        _       <- release.succeed(())
        exit    <- fiber.await
        seen    <- reports.get
      } yield (exit.isInterrupted, seen)
    }

  private val endings = suite("every ending")(
    test("a clean answer is one success") {
      reportsOf()(m => List(m)).map(seen => assertTrue(seen == List(true)))
    },
    test("an error code is one failure") {
      reportsOf("missing")(m => List(m)).map(seen => assertTrue(seen == List(false)))
    },
    test("a value that does not decode is one failure") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          ff      <- build(List(recording(reports)))
          result  <- ff.value[Strict]("flag", Strict("")).either
          seen    <- reports.get
        } yield assertTrue(result.isLeft, seen == List(false))
      }
    },
    test("a provider that is not ready is one failure") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          status  <- SubscriptionRef.make[ProviderStatus](ProviderStatus.NotReady)
          ff      <- build(List(recording(reports)), statusRef = Some(status))
          // Only once Ready, or the provider's own READY could overwrite the status set here
          _      <- ff.awaitReady() *> status.set(ProviderStatus.NotReady)
          result <- ff.boolean("flag", default = false).either
          seen   <- reports.get
        } yield assertTrue(result.isLeft, seen == List(false))
      }
    },
    test("a timeout is one failure") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          ff      <- build(List(recording(reports)), evaluationTimeout = 200.millis)
          result  <- ff.boolean("blocked", default = false).either
          seen    <- reports.get
        } yield assertTrue(result.isLeft, seen == List(false))
      }
    },
    test("a provider that throws is one failure") {
      reportsOf("throws")(m => List(m)).map(seen => assertTrue(seen == List(false)))
    },
    test("a later hook's `before` that dies is one failure") {
      reportsOf()(m => List(m, acting(onBefore = defect("before")))).map(seen => assertTrue(seen == List(false)))
    },
    test("an earlier hook's `before` that dies is one failure with a zero duration") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[(Boolean, Duration)])
          metrics = FeatureHook.metrics((_, duration, success) => reports.update(_ :+ ((success, duration))))
          ff   <- build(List(acting(onBefore = defect("before")), metrics))
          _    <- ff.boolean("flag", default = false).exit
          seen <- reports.get
        } yield assertTrue(seen == List((false, Duration.Zero)))
      }
    },
    test("the metrics hook reports an evaluation once, as a failure, when an earlier hook dies in `after`") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          ff      <- build(List(afterDies, recording(reports)))
          served  <- ff.booleanOrDefault("flag", default = false)
          seen    <- reports.get
        } yield assertTrue(!served, seen == List(false))
      }
    },
    test("the detailed metrics hook calls only `onError` when an earlier hook dies in `after`") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[String])
          metrics = FeatureHook.metricsDetailed(
            onSuccess = (_, _, _) => reports.update(_ :+ "onSuccess"),
            onError = (_, _, _) => reports.update(_ :+ "onError")
          )
          ff     <- build(List(afterDies, metrics))
          result <- ff.boolean("flag", default = false).sandbox.either
          seen   <- reports.get
        } yield assertTrue(result.left.exists(_.isDie), seen == List("onError"))
      }
    },
    test("a later hook's `after` that dies is one failure") {
      reportsOf()(m => List(m, afterDies)).map(seen => assertTrue(seen == List(false)))
    },
    test("an earlier `after` and then a later `error` that die leave one failure") {
      reportsOf()(m => List(afterDies, m, acting(onError = defect("error")))).map(seen =>
        assertTrue(seen == List(false))
      )
    },
    test("an evaluation interrupted in `before` is not reported") {
      reportsWhenInterrupted()((m, block) => List(m, acting(onBefore = block)))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation interrupted in the provider call is not reported") {
      val entered = new CountDownLatch(1)
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          ff      <- build(List(recording(reports)), entered = entered)
          fiber   <- ff.boolean("blocked", default = false).fork
          _       <- ZIO.attemptBlocking(entered.await())
          exit    <- fiber.interrupt
          seen    <- reports.get
        } yield assertTrue(exit.isInterrupted, seen.isEmpty)
      }
    },
    test("an evaluation interrupted in an earlier hook's `after` is not reported") {
      reportsWhenInterrupted()((m, block) => List(acting(onAfter = block), m))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation interrupted in a later hook's `after` is not reported") {
      reportsWhenInterrupted()((m, block) => List(m, acting(onAfter = block)))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation whose answer was rejected, then interrupted in a later `error`, is not reported") {
      reportsWhenInterrupted()((m, block) => List(afterDies, m, acting(onError = block)))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation interrupted in an earlier hook's `error` was already reported as a failure") {
      reportsWhenInterrupted("missing")((m, block) => List(acting(onError = block), m))
        .map(result => assertTrue(result == ((true, List(false)))))
    },
    test("an evaluation interrupted in a later hook's `error` is not reported") {
      reportsWhenInterrupted("missing")((m, block) => List(m, acting(onError = block)))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation interrupted in a later hook's `finallyAfter` is not reported") {
      reportsWhenInterruptedInFinally((m, block) => List(m, acting(onFinally = block)))
        .map(result => assertTrue(result == ((true, Nil))))
    },
    test("an evaluation interrupted in an earlier hook's `finallyAfter` was already reported as a success") {
      reportsWhenInterruptedInFinally((m, block) => List(acting(onFinally = block), m))
        .map(result => assertTrue(result == ((true, List(true)))))
    }
  )

  private val callbacks = suite("callbacks")(
    test("a callback that dies on a success is called once, and both tiers keep the provider's value") {
      ZIO.scoped {
        for {
          calls   <- Ref.make(List.empty[Boolean])
          cleanup <- Ref.make(0)
          metrics = FeatureHook.metrics((_, _, success) => calls.update(_ :+ success) *> defect("the metrics callback"))
          ff    <- build(List(acting(onFinally = cleanup.update(_ + 1)), metrics))
          typed <- ff.boolean("flag", default = false).exit
          total <- ff.booleanOrDefault("flag", default = false)
          seen  <- calls.get
          ran   <- cleanup.get
        } yield assertTrue(typed == Exit.succeed(true), total, seen == List(true, true), ran == 2)
      }
    },
    test("a callback that dies on a failure is called once, and both tiers keep the evaluation's outcome") {
      ZIO.scoped {
        for {
          calls   <- Ref.make(List.empty[Boolean])
          cleanup <- Ref.make(0)
          metrics = FeatureHook.metrics((_, _, success) => calls.update(_ :+ success) *> defect("the metrics callback"))
          ff    <- build(List(acting(onFinally = cleanup.update(_ + 1)), metrics))
          typed <- ff.boolean("missing", default = false).exit
          total <- ff.booleanOrDefault("missing", default = true)
          seen  <- calls.get
          ran   <- cleanup.get
        } yield assertTrue(
          typed.causeOption.map(_.failures) == Some(List(FeatureFlagError.FlagNotFound("missing"))),
          typed.causeOption.map(_.defects) == Some(Nil),
          total,
          seen == List(false, false),
          ran == 2
        )
      }
    },
    test("a callback that throws instead of returning an effect leaves the provider's value") {
      ZIO.scoped {
        for {
          cleanup <- Ref.make(0)
          metrics = FeatureHook.metrics((_, _, _) => throw new RuntimeException("thrown by the metrics callback"))
          ff    <- build(List(acting(onFinally = cleanup.update(_ + 1)), metrics))
          typed <- ff.boolean("flag", default = false).exit
          ran   <- cleanup.get
        } yield assertTrue(typed == Exit.succeed(true), ran == 1)
      }
    },
    test("an interrupt cuts a slow success callback short, and an earlier hook's `finallyAfter` still runs") {
      ZIO.scoped {
        for {
          entered <- Promise.make[Nothing, Unit]
          cut     <- Ref.make(false)
          cleanup <- Ref.make(0)
          metrics = FeatureHook.metrics((_, _, _) => (entered.succeed(()) *> ZIO.never).onInterrupt(cut.set(true)))
          ff    <- build(List(acting(onFinally = cleanup.update(_ + 1)), metrics))
          fiber <- ff.boolean("flag", default = false).fork
          _     <- entered.await
          exit  <- fiber.interrupt
          was   <- cut.get
          ran   <- cleanup.get
        } yield assertTrue(exit.isInterrupted, was, ran == 1)
      }
    },
    test("a success callback is not cut short when the caller is uninterruptible") {
      ZIO.scoped {
        for {
          entered   <- Promise.make[Nothing, Unit]
          release   <- Promise.make[Nothing, Unit]
          completed <- Ref.make(false)
          metrics = FeatureHook.metrics((_, _, _) => entered.succeed(()) *> release.await *> completed.set(true))
          ff    <- build(List(metrics))
          fiber <- ff.boolean("flag", default = false).uninterruptible.fork
          _     <- entered.await
          _     <- ZIO.fiberId.flatMap(id => fiber.interruptAsFork(id))
          _     <- release.succeed(())
          _     <- fiber.await
          done  <- completed.get
        } yield assertTrue(done)
      }
    }
  )

  private val sharing = suite("sharing")(
    test("a metrics hook inside a registered composite reports a rejected answer once") {
      reportsOf()(m => List(FeatureHook.compose(List(afterDies, m)))).map(seen => assertTrue(seen == List(false)))
    },
    test("two metrics hooks that a wrapper drives on one context both report the success") {
      for {
        reports <- Ref.make(List.empty[String])
        first   = FeatureHook.metrics((_, _, success) => reports.update(_ :+ s"first $success"))
        second  = FeatureHook.metrics((_, _, success) => reports.update(_ :+ s"second $success"))
        wrapper = new FeatureHook {
          override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
            first.before(ctx, hints) *> second.before(ctx, hints)
          override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
            first.after(ctx, details, hints) *> second.after(ctx, details, hints)
          override def finallyAfter(c: HookContext, d: Option[FlagResolution[_]], h: HookHints): UIO[Unit] =
            first.finallyAfter(c, d, h) *> second.finallyAfter(c, d, h)
        }
        seen <- ZIO.scoped(build(List(wrapper)).flatMap(_.boolean("flag", default = false))) *> reports.get
      } yield assertTrue(seen == List("first true", "second true"))
    },
    test("200 parallel evaluations through one hook give 200 reports") {
      ZIO.scoped {
        for {
          reports <- Ref.make(List.empty[Boolean])
          ff      <- build(List(recording(reports)))
          _       <- ZIO.foreachParDiscard(1 to 200)(_ => ff.boolean("flag", default = false))
          seen    <- reports.get
        } yield assertTrue(seen == List.fill(200)(true))
      }
    }
  )

  // On the test clock: each hook moves time itself, so the expected duration is exact.
  private val duration = test("a success's duration stops at the hook's own `after`") {
    ZIO.scoped {
      for {
        reports <- Ref.make(List.empty[(Boolean, Duration)])
        metrics = FeatureHook.metrics((_, d, success) => reports.update(_ :+ ((success, d))))
        earlier = acting(onAfter = TestClock.adjust(1.second))
        later   = acting(onAfter = TestClock.adjust(250.millis), onFinally = TestClock.adjust(2.seconds))
        ff   <- build(List(earlier, metrics, later))
        _    <- ff.boolean("flag", default = false)
        seen <- reports.get
      } yield assertTrue(seen == List((true, 250.millis)))
    }
  }

  def spec = suite("MetricsHookSingleReportSpec")(
    suite("on the live clock")(endings, callbacks, sharing) @@ withLiveClock,
    duration
  ) @@ timeout(1.minute) @@ sequential
}
