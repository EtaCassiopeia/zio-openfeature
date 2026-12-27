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
import zio.openfeature.Interleavings.atEveryStep
import zio.openfeature.internal.ProviderEvaluations
import zio.test._
import zio.test.TestAspect.{sequential, withLiveClock}

/** One evaluation runs the API and client hooks as they were registered together at one moment, wherever a concurrent
  * registration change lands (docs/hooks.md, "Registering hooks": both levels apply to every evaluation of the
  * instance).
  */
object HookTierSnapshotSpec extends ZIOSpecDefault {

  private class FlagProvider extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "Tiers" }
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

  private def recorder(name: String, ran: Ref[List[String]]): FeatureHook = new FeatureHook {
    override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
      ran.update(_ :+ name).as(None)
  }

  private def buildFF =
    FeatureFlags.build(
      new FlagProvider,
      domain = Some(s"hook-tiers-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated())
    )

  // Untimed, so the whole evaluation runs on the supervised fiber.
  private def evaluate(ff: FeatureFlags, ran: Ref[List[String]]): Task[List[String]] =
    ff.boolean("flag", false, EvaluationContext.empty, EvaluationOptions.empty.withoutTimeout)
      .mapError(e => new RuntimeException(e.message)) *> ran.getAndSet(Nil)

  def spec = suite("HookTierSnapshotSpec")(
    test("a hook moved from the client level to the API level, registered throughout, runs in every evaluation") {
      ZIO.scoped {
        for {
          ran <- Ref.make(List.empty[String])
          ff  <- buildFF
          audit = recorder("audit", ran)
          other = recorder("other", ran)
          runs <- atEveryStep(
            reset = ff.clearZioApiHooks *> ff.clearHooks *> ff.addHook(audit) *> ff.addHook(other),
            write = ff.addZioApiHook(audit) *> ff.clearHooks
          )(evaluate(ff, ran))
          withoutAudit = runs.count(!_.contains("audit"))
        } yield assertTrue(
          runs.contains(List("audit", "other")),
          runs.contains(List("audit")),
          withoutAudit == 0
        )
      }
    },
    test("a hook moved from the API level to the client level, registered at most once, runs at most once") {
      ZIO.scoped {
        for {
          ran <- Ref.make(List.empty[String])
          ff  <- buildFF
          moved = recorder("moved", ran)
          other = recorder("other", ran)
          runs <- atEveryStep(
            reset = ff.clearZioApiHooks *> ff.clearHooks *> ff.addZioApiHook(moved) *> ff.addHook(other),
            write = ff.clearZioApiHooks *> ff.addHook(moved)
          )(evaluate(ff, ran))
          registered      = Set(List("moved", "other"), List("other"), List("other", "moved"))
          neverRegistered = runs.toSet -- registered
        } yield assertTrue(
          runs.contains(List("moved", "other")),
          runs.contains(List("other", "moved")),
          neverRegistered == Set.empty[List[String]]
        )
      }
    },
    test("shutdown clears the hooks of both levels") {
      ZIO.scoped {
        for {
          ran    <- Ref.make(List.empty[String])
          ff     <- buildFF
          _      <- ff.addZioApiHook(recorder("api", ran)) *> ff.addHook(recorder("client", ran))
          _      <- ff.shutdown
          api    <- ff.zioApiHooks
          client <- ff.hooks
        } yield assertTrue(api.isEmpty, client.isEmpty)
      }
    }
  ) @@ sequential @@ withLiveClock @@ TestAspect.timeout(60.seconds)
}
