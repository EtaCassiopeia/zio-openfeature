package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.LateSdkShutdownSpec.HungInit
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ApiInstances
import zio.openfeature.internal.LifecycleProbe.Point
import dev.openfeature.sdk.{Metadata, OpenFeatureAPI}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

/** Several instances may own one API. The first of them to shut down or close tears it down for all of them; what is
  * built on the API after that belongs to someone else, so the others' own shutdown or scope close leaves it alone, and
  * settles only what is still theirs: the providers their timed-out swaps replaced. A build that was already under way
  * when the API was torn down binds nothing on it afterwards.
  */
object RetiredOwnerCloseSpec extends ZIOSpecDefault {

  final private case class Built(instance: FeatureFlagsLive, scope: Scope.Closeable) {
    def close: UIO[Unit] = scope.close(Exit.unit)
  }

  private def inOwnScope(build: ZIO[Scope, Throwable, FeatureFlagsLive]): Task[Built] =
    for {
      scope <- Scope.make
      ff    <- scope.extend[Any](build)
    } yield Built(ff, scope)

  private def owner(
    api: OpenFeatureAPI,
    domain: Option[String],
    provider: Gated = new Gated(open = true),
    initTimeout: Duration = 5.seconds
  ): Task[Built] = inOwnScope(syncBuild(api, provider, domain, initTimeout, owns = true))

  // Builds a newcomer on `api`, runs `stale` and requires that the newcomer still serves, its provider untouched, and
  // that its own close still tears the API down.
  private def survives(api: OpenFeatureAPI)(stale: UIO[Unit]) = {
    val provider = new Gated(open = true)
    for {
      c      <- owner(api, None, provider)
      before <- c.instance.providerStatus
      _      <- stale
      after  <- c.instance.providerStatus
      read   <- c.instance.boolean("flag", default = false).either
      shuts  <- ZIO.succeed(provider.shutdowns.get)
      _      <- c.close
      closed <- ZIO.succeed(provider.shutdowns.get)
    } yield assertTrue(
      before == ProviderStatus.Ready,
      after == ProviderStatus.Ready,
      read == Right(false),
      shuts == 0,
      closed == 1
    )
  }

  // B, an owner, swaps off `replaced` to a provider whose initialize() hangs, and times out; A then tears the API down.
  // Until B's own teardown `replaced` is still running and cannot be installed; `resolve` must shut it down, once.
  private def orphanSettledBy(resolve: Built => UIO[Unit]) = {
    val api      = OpenFeatureAPI.createIsolated()
    val replaced = new Gated(open = true)
    val hung     = new HungInit("hung")
    val serving  = new Gated(open = true)
    (for {
      a         <- owner(api, None)
      b         <- owner(api, Some("b"), replaced, 500.millis)
      swap      <- b.instance.setProvider(hung).either
      _         <- a.instance.shutdown
      c         <- owner(api, None, serving)
      pending   <- ZIO.succeed(b.instance.replayOrphans.size)
      running   <- ZIO.succeed(replaced.shutdowns.get)
      installed <- c.instance.setProvider(replaced).either
      _         <- resolve(b)
      settled   <- ZIO.succeed(b.instance.replayOrphans.size)
      shut      <- ZIO.succeed(replaced.shutdowns.get)
      status    <- c.instance.providerStatus
      served    <- ZIO.succeed(serving.shutdowns.get)
      _         <- ZIO.succeed(hung.release.countDown())
      _         <- c.close *> b.close *> a.close
    } yield assertTrue(
      swap.isLeft,
      pending == 1,
      running == 0,
      installed.left.exists(_.getMessage.contains("cannot be installed again until")),
      settled == 0,
      shut == 1,
      status == ProviderStatus.Ready,
      served == 0
    )).ensuring(ZIO.succeed(hung.release.countDown()))
  }

  // A provider of the user's whose name, once `armed`, holds the first reader. A build on its slot reads that name
  // after it has registered on the API and before it binds.
  final private class HoldsNameReader extends Gated(open = true) {
    val armed                          = new AtomicBoolean(false)
    val reached                        = new CountDownLatch(1)
    val release                        = new CountDownLatch(1)
    override def getMetadata: Metadata = {
      if (armed.compareAndSet(true, false)) { reached.countDown(); release.await() }
      super.getMetadata
    }
  }

  private def refusedAsTornDown(built: Either[Throwable, Any]): Boolean =
    built.left.exists(e => e.isInstanceOf[IllegalStateException] && e.getMessage.contains("being shut down"))

  // A build stopped between its registration on the API and its binding: it reads the name of `users`, bound in slot b.
  private def stoppedBeforeBinding(api: OpenFeatureAPI, users: HoldsNameReader)(
    late: ZIO[Scope, Throwable, FeatureFlagsLive]
  ): Task[(Fiber[Nothing, Either[Throwable, FeatureFlagsLive]], Scope.Closeable)] =
    for {
      _       <- ZIO.attemptBlocking(api.setProviderAndWait("b", users))
      _       <- ZIO.succeed(users.armed.set(true))
      scope   <- Scope.make
      build   <- ZIO.blocking(scope.extend[Any](late)).either.fork
      stopped <- ZIO.attemptBlocking(users.reached.await(10, TimeUnit.SECONDS))
      _       <- ZIO.fail(new AssertionError("the build never read the slot's name")).unless(stopped)
    } yield (build, scope)

  // `late` stops there while A tears the API down and C is built on the slot `late` is about to bind, with a provider
  // of its own or, with `sameProvider`, the one `late` is building with.
  private def refusedAfterTeardown(
    late: (OpenFeatureAPI, Counting) => ZIO[Scope, Throwable, FeatureFlagsLive],
    sameProvider: Boolean = false
  ) = {
    val api      = OpenFeatureAPI.createIsolated()
    val users    = new HoldsNameReader
    val provider = new Counting(open = true)
    val serving  = if (sameProvider) provider else new Gated(open = true)
    (for {
      a       <- owner(api, None)
      stopped <- stoppedBeforeBinding(api, users)(late(api, provider))
      (build, scope) = stopped
      _      <- a.instance.shutdown
      c      <- owner(api, Some("b"), serving)
      _      <- ZIO.succeed(users.release.countDown())
      built  <- build.join
      _      <- scope.close(Exit.unit)
      status <- c.instance.providerStatus
      _      <- ZIO.sleep(200.millis)
      inits  <- ZIO.succeed(provider.inits.get)
      shuts  <- ZIO.succeed(provider.shutdowns.get)
      served <- ZIO.succeed(serving.shutdowns.get)
      _      <- c.close *> a.close
    } yield assertTrue(
      refusedAsTornDown(built),
      inits == (if (sameProvider) 1 else 0),
      shuts == 0,
      status == ProviderStatus.Ready,
      served == 0
    )).ensuring(ZIO.succeed(users.release.countDown()))
  }

  def spec = suite("RetiredOwnerCloseSpec")(
    test("a retired owner's scope close leaves a layer built after the API's teardown alone") {
      val api = OpenFeatureAPI.createIsolated()
      for {
        a      <- owner(api, None)
        b      <- owner(api, Some("b"))
        _      <- a.instance.shutdown
        result <- survives(api)(b.close)
        _      <- a.close
      } yield result
    },
    test("a retired owner's shutdown leaves a layer built after the API's teardown alone") {
      val api = OpenFeatureAPI.createIsolated()
      for {
        a      <- owner(api, None)
        b      <- owner(api, Some("b"))
        _      <- a.instance.shutdown
        result <- survives(api)(b.instance.shutdown)
        status <- b.instance.providerStatus
        _      <- b.close *> a.close
      } yield result && assertTrue(status == ProviderStatus.NotReady)
    },
    test("a teardown by one owner's scope close counts for every other owner, however many there are") {
      val api = OpenFeatureAPI.createIsolated()
      for {
        a      <- owner(api, None)
        b      <- owner(api, Some("b"))
        d      <- owner(api, Some("d"))
        _      <- b.close
        result <- survives(api)(a.instance.shutdown *> d.close *> a.close)
      } yield result
    },
    test("a retired owner's scope close shuts down the provider its timed-out swap replaced, and nothing else") {
      orphanSettledBy(_.close)
    },
    test("a retired owner's shutdown shuts down the provider its timed-out swap replaced, and nothing else") {
      orphanSettledBy(_.instance.shutdown)
    },
    test("a provider a retired owner's swap replaced, settled and installed again by a new layer, is left alone") {
      val api      = OpenFeatureAPI.createIsolated()
      val replaced = new Gated(open = true)
      val hung     = new HungInit("hung")
      (for {
        a       <- owner(api, None)
        b       <- owner(api, Some("b"), replaced, 500.millis)
        swap    <- b.instance.setProvider(hung).either
        _       <- a.instance.shutdown
        _       <- ZIO.succeed(hung.release.countDown())
        settled <- ZIO.succeed(b.instance.replayOrphans.isEmpty).repeatUntil(identity).timeout(20.seconds)
        shut    <- ZIO.succeed(replaced.shutdowns.get)
        c       <- owner(api, None, replaced)
        _       <- b.close
        status  <- c.instance.providerStatus
        after   <- ZIO.succeed(replaced.shutdowns.get)
        _       <- c.close *> a.close
      } yield assertTrue(
        swap.isLeft,
        settled.contains(true),
        status == ProviderStatus.Ready,
        shut == 1,
        after == 1
      )).ensuring(ZIO.succeed(hung.release.countDown()))
    },
    test("an owner's build that would bind after the API's teardown is refused") {
      refusedAfterTeardown((api, provider) => syncBuild(api, provider, Some("b"), 5.seconds, owns = true))
    },
    test("a build that does not own the API and would bind after its teardown is refused") {
      refusedAfterTeardown((api, provider) => syncBuild(api, provider, Some("b"), 5.seconds))
    },
    test("an async build that would bind after the API's teardown is refused") {
      refusedAfterTeardown((api, provider) => asyncBuild(api, provider, "b", 5.seconds))
    },
    test("a late build refused on a slot that a new layer already bound to the same provider leaves it serving") {
      refusedAfterTeardown(
        (api, provider) => syncBuild(api, provider, Some("b"), 5.seconds, owns = true),
        sameProvider = true
      )
    },
    test("an owner's scope close waiting for another owner's teardown does not tear the API down a second time") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Gated(open = true)
      for {
        start    <- Hold(_ == Point.ShutdownStart)
        done     <- Hold(_ == Point.ShutdownDone)
        retiring <- Hold(_ == Point.RetireSiblings)
        result   <- (for {
          a <- inOwnScope(
            probedBuild(api, new Gated(open = true), "a", new Holds(List(start, done)), owns = true)
          )
          b    <- inOwnScope(probedBuild(api, new Gated(open = true), "b", new Holds(List(retiring)), owns = true))
          down <- a.instance.shutdown.fork
          _    <- start.reached.await
          // B has decided to tear the API down, before A has.
          close <- b.close.fork
          _     <- retiring.reached.await *> retiring.go
          _     <- start.go *> done.reached.await
          _     <- ZIO.attemptBlocking(api.setProviderAndWait(provider))
          _     <- done.go *> down.join *> close.join
          shuts <- ZIO.succeed(provider.shutdowns.get)
          _     <- a.close
          _     <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(shuts == 0)).ensuring(start.go *> done.go *> retiring.go)
      } yield result
    },
    test("a retired owner leaves the provider a new non-owner's timed-out swap replaced to the API's new owner") {
      val api      = OpenFeatureAPI.createIsolated()
      val replaced = new Gated(open = true)
      val hung     = new HungInit("hung")
      (for {
        a      <- owner(api, None)
        b      <- owner(api, Some("b"))
        _      <- a.instance.shutdown
        c      <- owner(api, None)
        n      <- inOwnScope(syncBuild(api, replaced, Some("n"), 500.millis))
        swap   <- n.instance.setProvider(hung).either
        left   <- ZIO.succeed(ApiInstances.leftBehindRunning(api).size)
        _      <- b.instance.shutdown *> b.close
        before <- ZIO.succeed(replaced.shutdowns.get)
        _      <- c.close
        after  <- ZIO.succeed(replaced.shutdowns.get)
        _      <- n.close *> a.close
      } yield assertTrue(swap.isLeft, left == 1, before == 0, after == 1))
        .ensuring(ZIO.succeed(hung.release.countDown()))
    },
    test("an owner's build refused after an interrupted teardown leaves the API to the owner still serving on it") {
      val api      = OpenFeatureAPI.createIsolated()
      val users    = new HoldsNameReader
      val incoming = new Gated()
      (for {
        retired <- Hold(_ == Point.ShutdownDone)
        a       <- owner(api, None, initTimeout = 20.seconds)
        stopped <- stoppedBeforeBinding(api, users)(
          probedBuild(api, new Gated(open = true), "b", new Holds(List(retired)), owns = true)
        )
        (build, scope) = stopped
        swap <- a.instance.setProvider(incoming).either.fork
        _    <- a.instance.providerStatus.repeatUntil(_ != ProviderStatus.Ready).timeout(5.seconds)
        // Retires the build, then waits for A's own swap.
        down    <- a.instance.shutdown.fork
        _       <- retired.reached.await *> retired.go
        _       <- down.interrupt
        _       <- ZIO.succeed(incoming.gate.countDown())
        swapped <- swap.join
        _       <- ZIO.succeed(users.release.countDown())
        built   <- build.join
        _       <- scope.close(Exit.unit)
        status  <- a.instance.providerStatus
        shuts   <- ZIO.succeed(incoming.shutdowns.get)
        _       <- a.close
      } yield assertTrue(
        refusedAsTornDown(built),
        swapped.isRight,
        status == ProviderStatus.Ready,
        shuts == 0
      )).ensuring(ZIO.succeed { users.release.countDown(); incoming.gate.countDown() })
    },
    test("an owner's build that fails before it registers leaves the API to the owner serving on it") {
      val api      = OpenFeatureAPI.createIsolated()
      val provider = new Gated(open = true)
      val nameless = new Gated(open = true) {
        override def getMetadata: Metadata = throw new RuntimeException("no name")
      }
      for {
        a      <- owner(api, None, provider)
        built  <- ZIO.scoped(asyncBuild(api, nameless, "b", 5.seconds, owns = true)).either
        status <- a.instance.providerStatus
        shuts  <- ZIO.succeed(provider.shutdowns.get)
        _      <- a.close
      } yield assertTrue(built.isLeft, status == ProviderStatus.Ready, shuts == 0)
    },
    test("an owner retired by a teardown that was then interrupted still tears the API down at its scope close") {
      val api      = OpenFeatureAPI.createIsolated()
      val incoming = new Gated()
      (for {
        a       <- owner(api, None, initTimeout = 20.seconds)
        b       <- owner(api, Some("b"))
        swap    <- a.instance.setProvider(incoming).either.fork
        _       <- a.instance.providerStatus.repeatUntil(_ != ProviderStatus.Ready).timeout(5.seconds)
        down    <- a.instance.shutdown.fork
        retired <- b.instance.providerStatus.repeatUntil(_ == ProviderStatus.NotReady).timeout(5.seconds)
        _       <- down.interrupt
        _       <- ZIO.succeed(incoming.gate.countDown())
        swapped <- swap.join
        untorn  <- ZIO.succeed(incoming.shutdowns.get)
        _       <- b.close
        torn    <- ZIO.succeed(incoming.shutdowns.get)
        _       <- a.close
      } yield assertTrue(retired.isDefined, swapped.isRight, untorn == 0, torn == 1))
        .ensuring(ZIO.succeed(incoming.gate.countDown()))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(90.seconds)
}
