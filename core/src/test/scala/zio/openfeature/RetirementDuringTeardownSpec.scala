package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, Metadata, OpenFeatureAPI}

/** The instance that tears its API down retires every other instance on it, then waits for its own lock before it shuts
  * the API down. Other builds on the API do not stop for it: one still waiting on its provider's `initialize()` when
  * the retirement comes must end `NotReady`, as a sibling built before the teardown does, and one that starts while the
  * owner waits is refused before it binds anything. The owner is held by a probe once it has retired the others and
  * before the API's shutdown, never by a sleep.
  */
object RetirementDuringTeardownSpec extends ZIOSpecDefault {

  private def named(name: String, open: Boolean = true, answer: Boolean = false): Gated =
    new Gated(open = open) {
      override def getMetadata: Metadata = new Metadata { override def getName: String = name }
      override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
        ProviderEvaluations.of(java.lang.Boolean.valueOf(answer), "STATIC")
    }

  final private case class Owner(instance: FeatureFlagsLive, scope: Scope.Closeable, held: Hold, provider: Gated)

  // An owner on `api` whose teardown stops at `at`, in a scope of its own so the test can close it.
  private def owner(api: OpenFeatureAPI, at: Point): Task[Owner] =
    for {
      held  <- Hold(_ == at)
      scope <- Scope.make
      provider = named("owner")
      ff <- scope.extend(probedBuild(api, provider, "owner", new Holds(List(held)), owns = true))
    } yield Owner(ff, scope, held, provider)

  private val byShutdown: (Point, Owner => UIO[Unit])   = (Point.ShutdownStart, _.instance.shutdown)
  private val byScopeClose: (Point, Owner => UIO[Unit]) = (Point.ScopeClose, _.scope.close(Exit.unit))

  private val refused = Left(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady))

  private def refusedAsTornDown(built: Either[Throwable, Any]): Boolean =
    built.left.exists(e => e.isInstanceOf[IllegalStateException] && e.getMessage.contains("being shut down"))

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

  // `late`, built while the owner, having retired the others, has yet to shut the API down. Forked, so a build that
  // waits for the teardown does not hold the test up.
  private def builtWhileOwnerWaits[A](o: Owner, teardown: Owner => UIO[Unit])(late: ZIO[Scope, Throwable, A]) =
    for {
      down  <- teardown(o).fork
      _     <- o.held.reached.await
      build <- late.either.fork
      _     <- suspendedOrDone(build)
      _     <- o.held.go *> down.join
      built <- build.join
    } yield built

  private def lateSync(api: OpenFeatureAPI) = syncBuild(api, named("late"), Some("late"), 10.seconds)

  def spec = suite("RetirementDuringTeardownSpec")(
    test("a sibling still initializing when the owner's shutdown retires it ends NotReady") {
      ZIO.scoped(retiredWhileInitializing(byShutdown))
    },
    test("a sibling still initializing when the owner's scope close retires it ends NotReady") {
      ZIO.scoped(retiredWhileInitializing(byScopeClose))
    },
    test("a sibling built while the owner's shutdown waits to tear the API down ends NotReady") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          o      <- owner(api, byShutdown._1)
          built  <- builtWhileOwnerWaits(o, byShutdown._2)(lateSync(api))
          status <- ZIO.foreach(built.toOption)(_.providerStatus)
          read   <- ZIO.foreach(built.toOption)(_.boolean("flag", default = false).either)
          _      <- o.scope.close(Exit.unit)
        } yield assertTrue(built.isLeft || (status.contains(ProviderStatus.NotReady) && read.contains(refused)))
      }
    },
    test("a sibling built while the owner's scope close waits ends NotReady, and is not served by the next owner") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          o      <- owner(api, byScopeClose._1)
          built  <- builtWhileOwnerWaits(o, byScopeClose._2)(lateSync(api))
          _      <- syncBuild(api, named("next", answer = true), None, 10.seconds, owns = true)
          status <- ZIO.foreach(built.toOption)(_.providerStatus)
          read   <- ZIO.foreach(built.toOption)(_.boolean("flag", default = false).either)
        } yield assertTrue(built.isLeft || (status.contains(ProviderStatus.NotReady) && read.contains(refused)))
      }
    },
    test("a build while the owner waits to tear the API down is refused before it binds") {
      val api  = OpenFeatureAPI.createIsolated()
      val late = named("late")
      ZIO.scoped {
        for {
          o     <- owner(api, byShutdown._1)
          built <- builtWhileOwnerWaits(o, byShutdown._2)(syncBuild(api, late, Some("late"), 10.seconds))
          bound <- ZIO.succeed(api.getProvider("late").getMetadata.getName)
          _     <- o.scope.close(Exit.unit)
        } yield assertTrue(refusedAsTornDown(built), bound != "late")
      }
    },
    test("an async build while the owner waits to tear the API down is refused") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          o     <- owner(api, byScopeClose._1)
          built <- builtWhileOwnerWaits(o, byScopeClose._2)(asyncBuild(api, named("late"), "late", 10.seconds))
        } yield assertTrue(refusedAsTornDown(built))
      }
    },
    test("an owning build refused during another owner's teardown leaves the API to that owner") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          o         <- owner(api, byShutdown._1)
          down      <- byShutdown._2(o).fork
          _         <- o.held.reached.await
          second    <- ZIO.scoped(syncBuild(api, named("second"), None, 10.seconds, owns = true)).either
          whileHeld <- ZIO.succeed(o.provider.shutdowns.get())
          _         <- o.held.go *> down.join
          after     <- ZIO.succeed(o.provider.shutdowns.get())
          _         <- o.scope.close(Exit.unit)
        } yield assertTrue(refusedAsTornDown(second), whileHeld == 0, after == 1)
      }
    },
    test("a build after an owner's interrupted shutdown is not refused") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          o      <- owner(api, Point.RetireSiblings)
          down   <- o.instance.shutdown.fork
          _      <- o.held.reached.await
          _      <- down.interrupt
          built  <- syncBuild(api, named("after"), Some("after"), 10.seconds).either
          status <- ZIO.foreach(built.toOption)(_.providerStatus)
          _      <- o.scope.close(Exit.unit)
        } yield assertTrue(built.isRight, status.contains(ProviderStatus.Ready))
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
