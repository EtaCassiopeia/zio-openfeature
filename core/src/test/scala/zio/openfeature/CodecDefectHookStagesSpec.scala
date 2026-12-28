package zio.openfeature

import zio._
import zio.stream.SubscriptionRef
import zio.test._
import zio.test.TestAspect.{sequential, timeout, withLiveClock}
import zio.openfeature.internal.{Codecs, ProviderEvaluations}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI, Value}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** An evaluation that fails because its `FlagType` threw runs the hook stages of any other failed evaluation. */
object CodecDefectHookStagesSpec extends ZIOSpecDefault {

  /** Answers every integer flag with 150. */
  final private class IntProvider extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "int" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Integer.valueOf(150), "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
  }

  /** The nth integer call answers 149 + n and the nth object call "v<n>", so a test can tell which call served a read.
    * An integer call waits for `release`, after opening `entered`.
    */
  final private class CountingProvider(release: CountDownLatch = new CountDownLatch(0)) extends FeatureProvider {
    val intCalls    = new AtomicInteger(0)
    val objectCalls = new AtomicInteger(0)
    val entered     = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "counting" }

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) = {
      val call = intCalls.incrementAndGet()
      entered.countDown()
      val _ = release.await(30, TimeUnit.SECONDS)
      ProviderEvaluations.of(java.lang.Integer.valueOf(149 + call), "STATIC")
    }
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(new Value(s"v${objectCalls.incrementAndGet()}"), "STATIC")
  }

  /** Rejects a value outside 0 to 100 the only way a constructor can, by throwing; `mapped` has no other way either. */
  final private case class Percent(value: Int) {
    require(value >= 0 && value <= 100, s"a percentage is 0 to 100, got $value")
  }

  private val throwsOnDecode: FlagType[Percent] =
    FlagType.mapped[Percent, Int]("Percent", Percent(0))(Percent(_), _.value)

  private val throwsOnEncode: FlagType[Percent] =
    FlagType.mapped[Percent, Int]("Percent", Percent(0))(
      _ => Percent(1),
      p => throw new IllegalStateException(s"no encoding for $p")
    )

  /** Reads the provider's 150 as `Percent(50)`, and throws when asked to encode anything but the default. */
  private val unencodable: FlagType[Percent] =
    FlagType.mapped[Percent, Int]("Percent", Percent(0))(
      i => Percent(i - 100),
      p => if (p.value == 0) 100 else throw new IllegalStateException(s"no encoding for $p")
    )

  private val objectThrowsOnDecode: FlagType[String] =
    FlagType.from[String]("Boxed", "d", _ => throw new IllegalStateException("no decoding"), s => s)

  private val objectThrowsOnEncode: FlagType[String] =
    FlagType.from[String]("Boxed", "d", v => Right(v.toString), _ => throw new IllegalStateException("no encoding"))

  private val objectUnencodable: FlagType[String] =
    FlagType.from[String](
      "Boxed",
      "d",
      v => Right(v.toString),
      s => if (s == "d") s else throw new IllegalStateException("no encoding")
    )

  /** Takes any wire value, so whatever the cache hands it comes back out. */
  private val objectAnything: FlagType[String] =
    FlagType.from[String]("Anything", "d", v => Right(v.toString))

  final private case class Final(value: Any, errorCode: Option[ErrorCode])

  private def recorder(stages: Ref[List[String]], finals: Ref[List[Option[Final]]]): FeatureHook = new FeatureHook {
    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      stages.update(_ :+ "before").as(None)
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
      stages.update(_ :+ "after")
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
      stages.update(_ :+ "error")
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] = {
      val received = details.map(d => Final(d.value, d.errorCode))
      stages.update(_ :+ "finallyAfter") *> finals.update(_ :+ received)
    }
  }

  private def errorRecorder(errors: Ref[List[FeatureFlagError]]): FeatureHook = new FeatureHook {
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
      errors.update(_ :+ err)
  }

  private def buildOn(
    provider: FeatureProvider,
    hooks: List[FeatureHook],
    statusRef: Option[SubscriptionRef[ProviderStatus]] = None
  ) =
    FeatureFlags.build(
      provider,
      domain = Some(s"codec-defect-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = hooks,
      statusRef = statusRef,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated()),
      evaluationTimeout = Some(30.seconds)
    )

  private def build(hook: FeatureHook): ZIO[Scope, Throwable, FeatureFlags] =
    buildOn(new IntProvider, List(hook))

  private def rollout(codec: FlagType[Percent]): FlagDef[Percent] = {
    implicit val flagType: FlagType[Percent] = codec
    FlagDef("rollout", Percent(0))
  }

  private def read[A](ff: FeatureFlags, codec: FlagType[A], default: A): IO[FeatureFlagError.EvaluationError, A] = {
    implicit val flagType: FlagType[A] = codec
    ff.value[A]("rollout", default)
  }

  private def stagesOf(codec: FlagType[Percent]): Task[List[String]] =
    ZIO.scoped {
      for {
        stages <- Ref.make[List[String]](Nil)
        finals <- Ref.make[List[Option[Final]]](Nil)
        ff     <- build(recorder(stages, finals))
        _      <- ff.value(rollout(codec)).exit
        seen   <- stages.get
      } yield seen
    }

  /** What one typed and then one total evaluation ended with, and what their hooks received. */
  final private case class Observed(
    failures: List[FeatureFlagError],
    defects: List[String],
    served: Any,
    code: Option[ErrorCode],
    stages: List[String],
    errors: List[FeatureFlagError],
    finals: List[Option[Final]],
    intCalls: Int,
    objectCalls: Int
  )

  private def observe[A](
    codec: FlagType[A],
    default: A,
    ctx: EvaluationContext = EvaluationContext.empty,
    notReady: Boolean = false
  ): Task[Observed] =
    ZIO.scoped {
      implicit val flagType: FlagType[A] = codec
      val provider                       = new CountingProvider
      for {
        stages    <- Ref.make[List[String]](Nil)
        finals    <- Ref.make[List[Option[Final]]](Nil)
        errors    <- Ref.make[List[FeatureFlagError]](Nil)
        statusRef <- SubscriptionRef.make[ProviderStatus](ProviderStatus.NotReady)
        hooks = List(recorder(stages, finals), errorRecorder(errors))
        ff <- buildOn(provider, hooks, Some(statusRef).filter(_ => notReady))
        // Only once Ready, or the provider's own READY could overwrite the status set here
        _        <- (ff.awaitReady() *> statusRef.set(ProviderStatus.NotReady)).when(notReady)
        exit     <- ff.value[A]("rollout", default, ctx).exit
        served   <- ff.resolveOrDefault[A]("rollout", default, ctx)
        seen     <- stages.get
        received <- errors.get
        details  <- finals.get
      } yield Observed(
        exit.causeOption.toList.flatMap(_.failures),
        exit.causeOption.toList.flatMap(_.defects).map(_.getClass.getSimpleName),
        served.value,
        served.errorCode,
        seen,
        received,
        details,
        provider.intCalls.get(),
        provider.objectCalls.get()
      )
    }

  private val failedStages: List[String] = List("before", "error", "finallyAfter", "before", "error", "finallyAfter")

  private def mismatch(expected: String, detail: String): FeatureFlagError.EvaluationError =
    FeatureFlagError.TypeMismatch("rollout", expected, detail)

  /** The typed read failed with `failure` and the total one with `later`. */
  private def rejected(seen: Observed, failure: FeatureFlagError, later: FeatureFlagError, default: Any): TestResult =
    assertTrue(
      seen.failures == List(failure),
      seen.defects == Nil,
      seen.served == default,
      seen.code == Some(ErrorCode.TypeMismatch),
      seen.stages == failedStages,
      seen.errors == List(failure, later),
      seen.finals == List(
        Some(Final(default, Some(ErrorCode.TypeMismatch))),
        Some(Final(default, Some(ErrorCode.TypeMismatch)))
      )
    )

  private def rejected(seen: Observed, failure: FeatureFlagError, default: Any): TestResult =
    rejected(seen, failure, failure, default)

  /** A defect that is not the codec rejecting a value: the typed tier dies, and hooks get the total tier's answer. */
  private def died(seen: Observed, defect: String) =
    assertTrue(
      seen.failures == Nil,
      seen.defects == List(defect),
      seen.served == Percent(0),
      seen.code == Some(ErrorCode.General),
      seen.stages == failedStages,
      seen.errors.map {
        case FeatureFlagError.ProviderError(t) => t.getClass.getSimpleName
        case other                             => other.toString
      } == List(defect, defect),
      seen.finals == List(
        Some(Final(Percent(0), Some(ErrorCode.General))),
        Some(Final(Percent(0), Some(ErrorCode.General)))
      )
    )

  private def throwing(t: Throwable): FlagType[Int] =
    FlagType.from[Int]("Throwing", 0, _ => throw t, _ => throw t)

  // Caught here, in plain code: a fatal error that reached a fiber would exit the JVM.
  private def escaped(run: () => Any): Option[Throwable] =
    try {
      val _ = run()
      None
    } catch { case t: Throwable => Some(t) }

  def spec = suite("CodecDefectHookStagesSpec")(
    test("a `decode` that throws runs `error`, then `finallyAfter`") {
      stagesOf(throwsOnDecode).map(seen => assertTrue(seen == List("before", "error", "finallyAfter")))
    },
    test("an `encode` that throws on the caller's default runs `error`, then `finallyAfter`") {
      stagesOf(throwsOnEncode).map(seen => assertTrue(seen == List("before", "error", "finallyAfter")))
    },
    test("the metrics hook reports an evaluation whose `decode` throws once, as a failure") {
      ZIO.scoped {
        for {
          reports <- Ref.make[List[Boolean]](Nil)
          ff      <- build(FeatureHook.metrics((_, _, success) => reports.update(_ :+ success)))
          served  <- ff.resolveOrDefault(rollout(throwsOnDecode))
          seen    <- reports.get
        } yield assertTrue(served.value == Percent(0), seen == List(false))
      }
    },
    test("when the provider answered and `decode` throws, `finallyAfter` receives what the total tier serves") {
      ZIO.scoped {
        for {
          stages <- Ref.make[List[String]](Nil)
          finals <- Ref.make[List[Option[Final]]](Nil)
          ff     <- build(recorder(stages, finals))
          served <- ff.resolveOrDefault(rollout(throwsOnDecode))
          seen   <- finals.get
          expected = Final(served.value, served.errorCode)
        } yield assertTrue(seen == List(Some(expected)))
      }
    },
    test("a scalar `decode` that throws is a `TypeMismatch`") {
      observe(throwsOnDecode, Percent(0)).map { seen =>
        rejected(
          seen,
          mismatch(
            "Percent",
            "decode threw IllegalArgumentException: requirement failed: a percentage is 0 to 100, got 150"
          ),
          mismatch(
            "Percent",
            "decode threw IllegalArgumentException: requirement failed: a percentage is 0 to 100, got 151"
          ),
          Percent(0)
        ) && assertTrue(seen.intCalls == 2)
      }
    },
    test("a scalar `encode` that throws is a `TypeMismatch`, and the provider is not called") {
      observe(throwsOnEncode, Percent(0)).map { seen =>
        rejected(
          seen,
          mismatch("Percent", "encode threw IllegalStateException: no encoding for Percent(0)"),
          Percent(0)
        ) && assertTrue(seen.intCalls == 0)
      }
    },
    test("an object-path `decode` that throws is a `TypeMismatch`") {
      observe(objectThrowsOnDecode, "d").map { seen =>
        rejected(seen, mismatch("Boxed", "decode threw IllegalStateException: no decoding"), "d") &&
        assertTrue(seen.objectCalls == 2)
      }
    },
    test("an object-path `encode` that throws is a `TypeMismatch`, and the provider is not called") {
      observe(objectThrowsOnEncode, "d").map { seen =>
        rejected(seen, mismatch("Boxed", "encode threw IllegalStateException: no encoding"), "d") &&
        assertTrue(seen.objectCalls == 0)
      }
    },
    test("an `Option` of a type whose `encode` throws, with a `None` default, is a `TypeMismatch`") {
      implicit val element: FlagType[Percent] = throwsOnEncode
      observe(FlagType[Option[Percent]], Option.empty[Percent]).map { seen =>
        assertTrue(
          seen.failures.collect { case e: FeatureFlagError.TypeMismatch => e.detail } ==
            List("encode threw IllegalStateException: no encoding for Percent(0)"),
          seen.defects == Nil,
          seen.served == None,
          seen.code == Some(ErrorCode.TypeMismatch),
          seen.intCalls == 0
        )
      }
    },
    test("an `encode` that throws while the provider is not ready leaves the evaluation `ProviderNotReady`") {
      observe(throwsOnEncode, Percent(0), notReady = true).map { seen =>
        assertTrue(
          seen.failures == List(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)),
          seen.defects == Nil,
          seen.served == Percent(0),
          seen.code == Some(ErrorCode.ProviderNotReady),
          seen.stages == failedStages,
          seen.finals == List(None, None),
          seen.intCalls == 0
        )
      }
    },
    test("a `decode` that throws a linkage error dies, after `error` and `finallyAfter`") {
      val linkage = FlagType.mapped[Percent, Int]("Percent", Percent(0))(
        _ => throw new ExceptionInInitializerError("companion failed"),
        _.value
      )
      observe(linkage, Percent(0)).map(seen => died(seen, "ExceptionInInitializerError"))
    },
    test("a `null` context attribute dies, after `error` and `finallyAfter`") {
      val ctx = EvaluationContext(None, Map[String, AttributeValue]("broken" -> null))
      observe(throwsOnDecode, Percent(0), ctx).map(seen => died(seen, "MatchError") && assertTrue(seen.intCalls == 0))
    },
    test("an evaluation interrupted during the provider call runs `finallyAfter` and not `error`") {
      ZIO.scoped {
        val release  = new CountDownLatch(1)
        val provider = new CountingProvider(release)
        for {
          stages <- Ref.make[List[String]](Nil)
          finals <- Ref.make[List[Option[Final]]](Nil)
          ff     <- buildOn(provider, List(recorder(stages, finals)))
          // Added after the build, so it runs before the shutdown and no abandoned call outlives the test
          _       <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          fiber   <- ff.value(rollout(throwsOnDecode)).fork
          entered <- ZIO.attemptBlocking(provider.entered.await(30, TimeUnit.SECONDS))
          exit    <- fiber.interrupt
          seen    <- stages.get
          details <- finals.get
        } yield assertTrue(entered, exit.isInterrupted, seen == List("before", "finallyAfter"), details == List(None))
      }
    },
    test("in a transaction, a value whose `encode` throws is returned, and a re-read asks the provider again") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff <- buildOn(provider, Nil)
          tx <- ff.transactionEither() {
            read(ff, unencodable, Percent(0)).zip(read(ff, unencodable, Percent(0)))
          }
        } yield assertTrue(
          tx.result == ((Percent(50), Percent(51))),
          provider.intCalls.get() == 2,
          tx.toValueMap("rollout") == Percent(50)
        )
      }
    },
    test("in a transaction, a value that was not encoded is not served to a read of the same key as another type") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff <- buildOn(provider, Nil)
          tx <- ff.transactionEither() {
            read(ff, unencodable, Percent(0))
              .zip(ff.int("rollout", 0))
              .zip(ff.double("rollout", 0.5))
              .zip(ff.int("rollout", 0))
          }
        } yield {
          val (percent, first, asDouble, second) = tx.result
          assertTrue(
            percent == Percent(50),
            first == 151,
            asDouble == 0.5,
            second == 152,
            provider.intCalls.get() == 3
          )
        }
      }
    },
    test("in a transaction, a value that was not encoded never reaches the `decode` of an object read") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff <- buildOn(provider, Nil)
          tx <- ff.transactionEither() {
            read(ff, objectUnencodable, "d")
              .zip(read(ff, objectUnencodable, "d"))
              .zip(read(ff, objectAnything, "d"))
          }
        } yield assertTrue(tx.result == (("v1", "v2", "v3")), provider.objectCalls.get() == 3)
      }
    },
    test("in a transaction, an override whose value cannot be encoded is served") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff <- buildOn(provider, Nil)
          tx <- ff.transactionEither(overrides = Map[String, Any]("rollout" -> 142)) {
            read(ff, unencodable, Percent(0)).zip(read(ff, unencodable, Percent(0)))
          }
        } yield assertTrue(
          tx.result == ((Percent(42), Percent(42))),
          tx.wasOverridden("rollout"),
          provider.intCalls.get() == 0
        )
      }
    },
    test("in a transaction, an override whose `decode` throws is an `OverrideTypeMismatch`") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff     <- buildOn(provider, Nil)
          result <- ff
            .transactionEither(overrides = Map[String, Any]("rollout" -> 150)) {
              read(ff, throwsOnDecode, Percent(0))
            }
            .either
        } yield {
          val detail = result.left.toOption.flatMap(_.left.toOption).collect {
            case e: FeatureFlagError.OverrideTypeMismatch => e.detail
          }
          assertTrue(
            detail.exists(
              _.startsWith(
                "Integer (decode threw IllegalArgumentException: requirement failed: a percentage is 0 to 100, got 150"
              )
            ),
            provider.intCalls.get() == 0
          )
        }
      }
    },
    test("in a transaction, a cached value whose `decode` throws is asked for again, and is a `TypeMismatch`") {
      ZIO.scoped {
        val provider = new CountingProvider
        for {
          ff <- buildOn(provider, Nil)
          tx <- ff.transactionEither() {
            ff.int("rollout", 0).zip(read(ff, throwsOnDecode, Percent(0)).either)
          }
        } yield assertTrue(
          tx.result == (
            (
              150,
              Left(
                mismatch(
                  "Percent",
                  "decode threw IllegalArgumentException: requirement failed: a percentage is 0 to 100, got 151"
                )
              )
            )
          ),
          provider.intCalls.get() == 2
        )
      }
    },
    test("a codec's `OutOfMemoryError`, `StackOverflowError` and `InterruptedException` are not caught") {
      val outOfMemory = new OutOfMemoryError("thrown by a test codec")
      val overflow    = new StackOverflowError("thrown by a test codec")
      val interrupted = new InterruptedException("thrown by a test codec")
      val thrown      = List[Throwable](outOfMemory, overflow, interrupted)
      val decoded     = thrown.map(t => escaped(() => Codecs.decode(throwing(t), 1)))
      val encoded     = thrown.map(t => escaped(() => Codecs.encode(throwing(t), 1)))
      assertTrue(
        decoded == List(Some(outOfMemory), Some(overflow), Some(interrupted)),
        encoded == List(Some(outOfMemory), Some(overflow), Some(interrupted))
      )
    }
  ) @@ timeout(1.minute) @@ withLiveClock @@ sequential
}
