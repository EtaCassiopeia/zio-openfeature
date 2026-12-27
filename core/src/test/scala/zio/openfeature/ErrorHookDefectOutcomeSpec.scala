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
import java.util.concurrent.{CountDownLatch, TimeUnit}
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.stream.SubscriptionRef
import zio.test._
import zio.test.TestAspect.{sequential, withLiveClock}

/** A defect in the `error` stage does not hide how the evaluation went: `finallyAfter` gets `Some(resolution)` if the
  * provider answered, the same one the total tier serves for a value that does not decode (docs/hooks.md, "Writing a
  * hook" and "Order and outcomes"), and the typed tier fails with the evaluation's own error.
  */
object ErrorHookDefectOutcomeSpec extends ZIOSpecDefault {

  /** "slow" answers only once `release` opens, "throws" and "asserts" throw, "missing" is not found, "fine" is "red"
    * and every other key is "purple".
    */
  private class FlagProvider(release: CountDownLatch) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "Outcome" }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](true, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      k match {
        case "missing" => ProviderEvaluations.error[String](d, OFErrorCode.FLAG_NOT_FOUND, "not found")
        case "throws"  => throw new RuntimeException("provider threw")
        case "asserts" => throw new AssertionError("provider asserted")
        case "slow"    =>
          val _ = release.await(30, TimeUnit.SECONDS)
          ProviderEvaluations.of[String]("red", "STATIC")
        case "fine" => ProviderEvaluations.of[String]("red", "STATIC")
        case _      => ProviderEvaluations.of[String]("purple", "STATIC")
      }
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** Decodes "red" only, so the provider's "purple" is a `TypeMismatch`. */
  implicit private val colour: FlagType[String] = FlagType.from[String](
    "String",
    "red",
    {
      case "red" => Right("red")
      case other => Left(s"unknown colour $other")
    }
  )

  /** Dies in `error`, and records what `finallyAfter` received. */
  private def errorDies(received: Ref[Option[Option[FlagResolution[_]]]]): FeatureHook = new FeatureHook {
    override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
      ZIO.die(new RuntimeException("defect in error"))
    override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
      received.set(Some(details))
  }

  private def buildFF(
    hooks: List[FeatureHook],
    release: CountDownLatch,
    statusRef: Option[SubscriptionRef[ProviderStatus]]
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlags.build(
      new FlagProvider(release),
      domain = Some(s"error-defect-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = hooks,
      statusRef = statusRef,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated())
    )

  private def buildFF(hook: FeatureHook): ZIO[Scope, Throwable, FeatureFlagsLive] =
    buildFF(List(hook), new CountDownLatch(0), None)

  final private case class Case(
    name: String,
    key: String,
    extraHooks: List[FeatureHook] = Nil,
    options: EvaluationOptions = EvaluationOptions.empty,
    notReady: Boolean = false
  )

  /** What one typed and one total evaluation ended with, and what `finallyAfter` received in each. */
  final private case class Observed(
    failures: List[(String, String)],
    defects: List[String],
    served: FlagResolution[String],
    typedDetails: Option[Option[FlagResolution[_]]],
    totalDetails: Option[Option[FlagResolution[_]]]
  )

  private def observe(scenario: Case, errorStage: UIO[Unit]): Task[Observed] =
    ZIO.scoped {
      for {
        received  <- Ref.make(Option.empty[Option[FlagResolution[_]]])
        release   <- ZIO.succeed(new CountDownLatch(1))
        statusRef <- SubscriptionRef.make[ProviderStatus](ProviderStatus.NotReady)
        recording = new FeatureHook {
          override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] = errorStage
          override def finallyAfter(
            ctx: HookContext,
            details: Option[FlagResolution[_]],
            hints: HookHints
          ): UIO[Unit] =
            received.set(Some(details))
        }
        ff <- buildFF(recording :: scenario.extraHooks, release, Some(statusRef).filter(_ => scenario.notReady))
        // Added after the build, so it runs before the shutdown and no abandoned call outlives the test
        _ <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
        // Only once Ready, or the provider's own READY could overwrite the status set here
        _            <- (ff.awaitReady() *> statusRef.set(ProviderStatus.NotReady)).when(scenario.notReady)
        exit         <- ff.value[String](scenario.key, "red", EvaluationContext.empty, scenario.options).exit
        typedDetails <- received.getAndSet(None)
        served       <- ff.resolveOrDefault[String](scenario.key, "red", EvaluationContext.empty, scenario.options)
        totalDetails <- received.get
      } yield Observed(
        exit.causeOption.toList.flatMap(_.failures).map(e => (e.getClass.getSimpleName, e.message)),
        exit.causeOption.toList.flatMap(_.defects).map(_.getMessage),
        served,
        typedDetails,
        totalDetails
      )
    }

  private val beforeDies: FeatureHook = new FeatureHook {
    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      ZIO.die(new RuntimeException("defect in before"))
  }

  private val afterDies: FeatureHook = new FeatureHook {
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
      ZIO.die(new RuntimeException("defect in after"))
  }

  /** The same evaluation with an `error` hook that succeeds and with one that dies ends the same way: the typed
    * failures and defects given here, `code` on the total tier, and `details` for the code `finallyAfter` received.
    */
  private def unchanged(
    scenario: Case,
    failures: List[String],
    defects: List[String],
    code: ErrorCode,
    details: Option[ErrorCode]
  ) =
    test(s"a dying error hook changes nothing: ${scenario.name}") {
      for {
        succeeded <- observe(scenario, ZIO.unit)
        died      <- observe(scenario, ZIO.die(new RuntimeException("defect in error")))
        finallyCodes = List(died.typedDetails, died.totalDetails).map(_.map(_.flatMap(_.errorCode)))
      } yield assertTrue(
        died == succeeded,
        died.failures.map(_._1) == failures,
        died.defects == defects,
        died.served.errorCode == Some(code),
        finallyCodes == List(Some(details), Some(details))
      )
    }

  def spec = suite("ErrorHookDefectOutcomeSpec")(
    test("finallyAfter receives a resolution when the provider answered with an error code and an error hook died") {
      ZIO.scoped {
        for {
          received <- Ref.make(Option.empty[Option[FlagResolution[_]]])
          ff       <- buildFF(errorDies(received))
          _        <- ff.stringOrDefault("missing", "default")
          got      <- received.get
          finallyRan  = got.isDefined
          gotAnAnswer = got.exists(_.isDefined)
        } yield assertTrue(finallyRan, gotAnAnswer)
      }
    },
    test(
      "finallyAfter receives the error code the total tier serves when a value does not decode and an error hook died"
    ) {
      ZIO.scoped {
        for {
          received <- Ref.make(Option.empty[Option[FlagResolution[_]]])
          ff       <- buildFF(errorDies(received))
          served   <- ff.resolveOrDefault[String]("colour", "red")
          got      <- received.get
          finallyCode = got.flatten.flatMap(_.errorCode)
          servedCode  = served.errorCode
        } yield assertTrue(finallyCode.isDefined, finallyCode == servedCode)
      }
    },
    test("the typed tier fails with the evaluation's own error when an error hook dies") {
      ZIO.scoped {
        for {
          received <- Ref.make(Option.empty[Option[FlagResolution[_]]])
          ff       <- buildFF(errorDies(received))
          decoded  <- ff.value[String]("colour", "red").exit
          missing  <- ff.string("missing", "default").exit
          failures = List(decoded, missing).map(_.causeOption.toList.flatMap(_.failures).map(_.getClass.getSimpleName))
          defects  = List(decoded, missing).flatMap(_.causeOption.toList.flatMap(_.defects))
        } yield assertTrue(failures == List(List("TypeMismatch"), List("FlagNotFound")), defects.isEmpty)
      }
    },
    unchanged(
      Case("flag not found", "missing"),
      failures = List("FlagNotFound"),
      defects = Nil,
      code = ErrorCode.FlagNotFound,
      details = Some(ErrorCode.FlagNotFound)
    ),
    unchanged(
      Case("a value that does not decode", "colour"),
      failures = List("TypeMismatch"),
      defects = Nil,
      code = ErrorCode.TypeMismatch,
      details = Some(ErrorCode.TypeMismatch)
    ),
    unchanged(
      Case("provider not ready", "fine", notReady = true),
      failures = List("ProviderNotReady"),
      defects = Nil,
      code = ErrorCode.ProviderNotReady,
      details = None
    ),
    unchanged(
      Case("a timeout", "slow", options = EvaluationOptions.empty.withTimeout(100.millis)),
      failures = List("ProviderError"),
      defects = Nil,
      code = ErrorCode.General,
      details = None
    ),
    unchanged(
      Case("an exception from the provider", "throws"),
      failures = List("ProviderError"),
      defects = Nil,
      code = ErrorCode.General,
      details = Some(ErrorCode.General)
    ),
    unchanged(
      Case("an AssertionError from the provider", "asserts"),
      failures = List("ProviderError"),
      defects = Nil,
      code = ErrorCode.General,
      details = None
    ),
    unchanged(
      Case("a before hook that died first", "fine", extraHooks = List(beforeDies)),
      failures = Nil,
      defects = List("defect in before"),
      code = ErrorCode.General,
      details = None
    ),
    unchanged(
      Case("an after hook that died first", "fine", extraHooks = List(afterDies)),
      failures = Nil,
      defects = List("defect in after"),
      code = ErrorCode.General,
      details = Some(ErrorCode.General)
    )
  ) @@ sequential @@ withLiveClock @@ TestAspect.timeout(60.seconds)
}
