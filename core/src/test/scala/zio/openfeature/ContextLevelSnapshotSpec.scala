package zio.openfeature

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  TrackingEventDetails => OFTrackingEventDetails,
  Value
}
import zio._
import zio.openfeature.Interleavings.atEveryStep
import zio.openfeature.internal.ProviderEvaluations
import zio.test._
import zio.test.TestAspect.{sequential, withLiveClock}

import java.util.concurrent.atomic.AtomicReference

/** The context the provider sees merges a global and a client context that were set together at one moment, wherever a
  * concurrent change of the two lands.
  */
object ContextLevelSnapshotSpec extends ZIOSpecDefault {

  private class FlagProvider(seen: AtomicReference[String]) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "Levels" }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      record(c)
      ProviderEvaluations.of[java.lang.Boolean](true, "STATIC")
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
    override def track(name: String, c: OFEvaluationContext, details: OFTrackingEventDetails): Unit = record(c)

    private def record(c: OFEvaluationContext): Unit =
      seen.set(s"global ${c.getValue("global").asString} + client ${c.getValue("client").asString}")
  }

  private def buildFF(seen: AtomicReference[String]) =
    FeatureFlags.build(
      new FlagProvider(seen),
      domain = Some(s"context-levels-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated())
    )

  private def setLevels(ff: FeatureFlags, version: String): UIO[Unit] =
    ff.setGlobalContext(EvaluationContext.empty.withAttribute("global", version)) *>
      ff.setClientContext(EvaluationContext.empty.withAttribute("client", version))

  // The levels change from v1 to v2, global first, so the client level is never ahead of the global one.
  private val held = Set("global v1 + client v1", "global v2 + client v1", "global v2 + client v2")

  private def seenWhileChanging(call: FeatureFlags => IO[FeatureFlagError, Any]): Task[Set[String]] =
    ZIO.scoped {
      val seen = new AtomicReference("")
      buildFF(seen).flatMap { ff =>
        atEveryStep(reset = setLevels(ff, "v1"), write = setLevels(ff, "v2"))(
          call(ff).mapError(e => new RuntimeException(e.message)) *> ZIO.succeed(seen.getAndSet(""))
        ).map(_.toSet)
      }
    }

  def spec = suite("ContextLevelSnapshotSpec")(
    test("an evaluation sees a global and a client context that the instance held together") {
      // Untimed, so the whole evaluation runs on the supervised fiber.
      val untimed = EvaluationOptions.empty.withoutTimeout
      for {
        seen <- seenWhileChanging(_.boolean("flag", false, EvaluationContext.empty, untimed))
        neverHeld = seen -- held
      } yield assertTrue(
        seen.contains("global v1 + client v1"),
        seen.contains("global v2 + client v2"),
        neverHeld == Set.empty[String]
      )
    },
    test("a tracking event carries a global and a client context that the instance held together") {
      for {
        seen <- seenWhileChanging(_.track("checkout"))
        neverHeld = seen -- held
      } yield assertTrue(
        seen.contains("global v1 + client v1"),
        seen.contains("global v2 + client v2"),
        neverHeld == Set.empty[String]
      )
    },
    test("setting one context level leaves the other") {
      val global1 = EvaluationContext.empty.withAttribute("global", "v1")
      val client1 = EvaluationContext.empty.withAttribute("client", "v1")
      val global2 = EvaluationContext.empty.withAttribute("global", "v2")
      val client2 = EvaluationContext.empty.withAttribute("client", "v2")
      ZIO.scoped {
        for {
          ff           <- buildFF(new AtomicReference(""))
          _            <- ff.setGlobalContext(global1) *> ff.setClientContext(client1)
          _            <- ff.setGlobalContext(global2)
          keptClient   <- ff.clientContext
          _            <- ff.setClientContext(client2)
          keptGlobal   <- ff.globalContext
          latestClient <- ff.clientContext
        } yield assertTrue(keptClient == client1, keptGlobal == global2, latestClient == client2)
      }
    },
    test("shutdown clears both context levels") {
      ZIO.scoped {
        for {
          ff     <- buildFF(new AtomicReference(""))
          _      <- setLevels(ff, "v1")
          _      <- ff.shutdown
          global <- ff.globalContext
          client <- ff.clientContext
        } yield assertTrue(global == EvaluationContext.empty, client == EvaluationContext.empty)
      }
    }
  ) @@ sequential @@ withLiveClock @@ TestAspect.timeout(60.seconds)
}
