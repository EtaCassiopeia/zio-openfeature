package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.LifecycleProbe.Point
import dev.openfeature.sdk.OpenFeatureAPI

/** An owner's explicit `shutdown` tears its API down, and the SDK leaves that API reusable. What is built on it
  * afterwards, as the docs advise ("build a new layer instead"), or bound on it directly, belongs to whoever built or
  * bound it: the owner's later scope close, or a second shutdown, has nothing left to tear down. The owner is built in
  * a scope of its own, so a test decides the order of its shutdown, its scope close and the newcomer's build.
  */
object ScopeCloseAfterShutdownSpec extends ZIOSpecDefault {

  // An owner built in a scope of its own, shut down explicitly; its scope stays open.
  private def shutDownOwner(api: OpenFeatureAPI): ZIO[Any, Throwable, Scope.Closeable] =
    for {
      scope <- Scope.make
      owner <- scope.extend[Any](syncBuild(api, new Gated(open = true), None, 5.seconds, owns = true))
      _     <- owner.shutdown
    } yield scope

  // Builds a newcomer on `api`, runs the owner's `stale` teardown and requires that the newcomer still serves.
  private def survives(api: OpenFeatureAPI, domain: Option[String], owns: Boolean)(stale: UIO[Unit]) = {
    val provider = new Gated(open = true)
    for {
      scopeB    <- Scope.make
      b         <- scopeB.extend[Any](syncBuild(api, provider, domain, 5.seconds, owns = owns))
      before    <- b.providerStatus
      _         <- stale
      after     <- b.providerStatus
      read      <- b.boolean("flag", default = false).either
      shutdowns <- ZIO.succeed(provider.shutdowns.get)
      _         <- scopeB.close(Exit.unit)
    } yield assertTrue(
      before == ProviderStatus.Ready,
      after == ProviderStatus.Ready,
      read == Right(false),
      shutdowns == 0
    )
  }

  private def survivesStaleClose(domain: Option[String], owns: Boolean) = {
    val api = OpenFeatureAPI.createIsolated()
    shutDownOwner(api).flatMap(ownerA => survives(api, domain, owns)(ownerA.close(Exit.unit)))
  }

  private def survivesStaleShutdown(domain: Option[String], owns: Boolean) = {
    val api = OpenFeatureAPI.createIsolated()
    for {
      a      <- ZIO.scoped(syncBuild(api, new Gated(open = true), None, 5.seconds, owns = true))
      result <- survives(api, domain, owns)(a.shutdown)
      status <- a.providerStatus
    } yield result && assertTrue(status == ProviderStatus.NotReady)
  }

  // `second` starts while the owner's shutdown holds its lock with the API still up, and waits for that lock. The user
  // binds a provider once the API is down and before `second` gets the lock.
  private def overlapping(second: (FeatureFlagsLive, Scope.Closeable) => UIO[Unit]) = {
    val api      = OpenFeatureAPI.createIsolated()
    val provider = new Gated(open = true)
    for {
      start <- Hold(_ == Point.ShutdownStart)
      done  <- Hold(_ == Point.ShutdownDone)
      scope <- Scope.make
      a     <- scope.extend[Any](
        probedBuild(api, new Gated(open = true), "owner", new Holds(List(start, done)), owns = true)
      )
      down    <- a.shutdown.fork
      _       <- start.reached.await
      waiter  <- second(a, scope).fork
      _       <- suspendedOrDone(waiter)
      waiting <- waiter.poll.map(_.isEmpty)
      _       <- start.go *> done.reached.await
      _       <- ZIO.attemptBlocking(api.setProviderAndWait(provider))
      _       <- done.go *> down.join *> waiter.join
      shutdowns = provider.shutdowns.get
      _ <- scope.close(Exit.unit)
      _ <- ZIO.attemptBlocking(api.shutdown())
    } yield assertTrue(waiting, shutdowns == 0)
  }

  def spec = suite("ScopeCloseAfterShutdownSpec")(
    test("a new owner built after the owner's shutdown keeps serving when the old owner's scope closes") {
      survivesStaleClose(domain = None, owns = true)
    },
    test("a domain client built after the owner's shutdown keeps serving when the old owner's scope closes") {
      survivesStaleClose(domain = Some("checkout"), owns = false)
    },
    test("a provider the user binds after the owner's shutdown is not shut down when the old owner's scope closes") {
      for {
        api    <- ZIO.succeed(OpenFeatureAPI.createIsolated())
        ownerA <- shutDownOwner(api)
        provider = new Gated(open = true)
        _ <- ZIO.attemptBlocking(api.setProviderAndWait(provider))
        _ <- ownerA.close(Exit.unit)
        shutdowns = provider.shutdowns.get
        bound <- ZIO.attempt(api.getProvider() eq provider)
        _     <- ZIO.attemptBlocking(api.shutdown())
      } yield assertTrue(shutdowns == 0, bound)
    },
    test("a layer built after the owner's scope closed is not torn down by a later shutdown of the closed owner") {
      survivesStaleShutdown(domain = None, owns = true)
    },
    test("a domain client built after the owner's scope closed is not retired by a later shutdown of that owner") {
      survivesStaleShutdown(domain = Some("checkout"), owns = false)
    },
    test("a second shutdown of an owner does not tear down a layer built after the first") {
      val api = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          a      <- syncBuild(api, new Gated(open = true), None, 5.seconds, owns = true)
          _      <- a.shutdown
          result <- survives(api, None, owns = true)(a.shutdown)
        } yield result
      }
    },
    test("a build while a shut-down owner's scope closes is not refused") {
      val api = OpenFeatureAPI.createIsolated()
      for {
        held   <- Hold(_ == Point.ScopeClose)
        scopeA <- Scope.make
        a      <- scopeA.extend[Any](
          probedBuild(api, new Gated(open = true), "owner", new Holds(List(held)), owns = true)
        )
        _      <- a.shutdown
        close  <- scopeA.close(Exit.unit).fork
        _      <- held.reached.await
        scopeB <- Scope.make
        built  <- scopeB.extend[Any](syncBuild(api, new Gated(open = true), None, 5.seconds, owns = true)).either
        _      <- held.go *> close.join
        status <- ZIO.foreach(built.toOption)(_.providerStatus)
        _      <- scopeB.close(Exit.unit)
      } yield assertTrue(built.isRight, status.contains(ProviderStatus.Ready))
    },
    test("a scope close waiting for the owner's running shutdown does not tear the API down a second time") {
      overlapping((_, scope) => scope.close(Exit.unit))
    },
    test("a shutdown waiting for the owner's running shutdown does not tear the API down a second time") {
      overlapping((owner, _) => owner.shutdown)
    },
    test("an owner's shutdown interrupted while it retires the others still tears the API down at scope close") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Gated(open = true)
      ZIO.scoped {
        for {
          held     <- Hold(_ == Point.RetireSiblings)
          scope    <- Scope.make
          a        <- scope.extend[Any](probedBuild(api, provider, "owner", new Holds(List(held)), owns = true))
          sibling  <- syncBuild(api, new Gated(open = true), Some("sibling"), 5.seconds)
          before   <- sibling.providerStatus
          down     <- a.shutdown.fork
          _        <- held.reached.await
          _        <- down.interrupt
          untorn   <- ZIO.succeed(provider.shutdowns.get)
          _        <- scope.close(Exit.unit)
          after    <- sibling.providerStatus
          tornDown <- ZIO.succeed(provider.shutdowns.get)
        } yield assertTrue(
          before == ProviderStatus.Ready,
          untorn == 0,
          after == ProviderStatus.NotReady,
          tornDown == 1
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
