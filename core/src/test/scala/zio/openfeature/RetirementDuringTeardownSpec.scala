package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, Metadata, OpenFeatureAPI}

/** The instance that tears its API down retires every other instance on it, then waits for its own lock before it shuts
  * the API down. Other builds on the API do not stop for it: one still waiting on its provider's `initialize()` when
  * the retirement comes must end `NotReady`, as a sibling built before the teardown does. The owner is held by a probe
  * once it has retired the others and before the API's shutdown, never by a sleep.
  */
object RetirementDuringTeardownSpec extends ZIOSpecDefault {

  private def named(name: String, open: Boolean = true, answer: Boolean = false): Gated =
    new Gated(open = open) {
      override def getMetadata: Metadata = new Metadata { override def getName: String = name }
      override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
        ProviderEvaluations.of(java.lang.Boolean.valueOf(answer), "STATIC")
    }

  final private case class Owner(instance: FeatureFlagsLive, scope: Scope.Closeable, held: Hold)

  // An owner on `api` whose teardown stops at `at`, in a scope of its own so the test can close it.
  private def owner(api: OpenFeatureAPI, at: Point): Task[Owner] =
    for {
      held  <- Hold(_ == at)
      scope <- Scope.make
      ff    <- scope.extend(probedBuild(api, named("owner"), "owner", new Holds(List(held)), owns = true))
    } yield Owner(ff, scope, held)

  private val byShutdown: (Point, Owner => UIO[Unit])   = (Point.ShutdownStart, _.instance.shutdown)
  private val byScopeClose: (Point, Owner => UIO[Unit]) = (Point.ScopeClose, _.scope.close(Exit.unit))

  // A sibling's build waiting on its provider's initialize() when the owner retires it; the call returns before the
  // owner shuts the API down.
  private def retiredWhileInitializing(teardown: (Point, Owner => UIO[Unit])) = {
    val api  = OpenFeatureAPI.createIsolated()
    val slow = named("slow", open = false)
    for {
      o       <- owner(api, teardown._1)
      sibling <- siblingBuilding(api, slow, "sibling")
      down    <- teardown._2(o).fork
      _       <- o.held.reached.await
      _       <- ZIO.succeed(slow.gate.countDown())
      status  <- sibling.join.either
      _       <- o.held.go *> down.join *> o.scope.close(Exit.unit)
    } yield assertTrue(status.isLeft || status == Right(ProviderStatus.NotReady))
  }

  def spec = suite("RetirementDuringTeardownSpec")(
    test("a sibling still initializing when the owner's shutdown retires it ends NotReady") {
      ZIO.scoped(retiredWhileInitializing(byShutdown))
    },
    test("a sibling still initializing when the owner's scope close retires it ends NotReady") {
      ZIO.scoped(retiredWhileInitializing(byScopeClose))
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
