package zio.openfeature.internal

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import dev.openfeature.sdk.OpenFeatureAPI

/** The orphan list on its own: a settle claims its entry once, a swap that installs the provider again waits for a
  * settle under way, and one entry settling leaves the others for `resolveAll`.
  */
object OrphanedProvidersSpec extends ZIOSpecDefault {

  private def wrapperOf(provider: Gated): ManagedProvider = ManagedProvider(provider)

  /** `previous` registered in `slot` and settled; then `incoming` registered there, its `initialize()` still running,
    * recorded as the registration that replaced `previous`.
    */
  private def orphan(
    api: OpenFeatureAPI,
    orphans: OrphanedProviders,
    slot: String,
    previous: Gated,
    incoming: Gated,
    settled: UIO[Unit] = ZIO.unit
  ) =
    for {
      _ <- ProviderRegistration
        .register(api, Some(slot), Bound.Managed(wrapperOf(previous)))
        .flatMap(_.settle(5.seconds))
      registration <- ProviderRegistration.register(api, Some(slot), Bound.Managed(wrapperOf(incoming)))
      _            <- orphans.record(Bound.Managed(wrapperOf(previous)), "previous", "incoming", registration, settled)
    } yield ()

  private def resolvedFor(provider: Gated): LifecycleProbe.Point => Boolean = {
    case LifecycleProbe.Point.OrphanResolved(previous, _) => previous eq wrapperOf(provider)
    case _                                                => false
  }

  def spec = suite("OrphanedProvidersSpec")(
    test("a settle under way is waited for by a swap that installs its provider again") {
      val api      = OpenFeatureAPI.createIsolated()
      val previous = new Gated(open = true)
      val incoming = new Gated()
      for {
        hold <- Hold(resolvedFor(previous))
        orphans = OrphanedProviders(api, new Holds(List(hold)))
        _       <- orphan(api, orphans, "s", previous, incoming)
        _       <- ZIO.succeed(incoming.gate.countDown())
        _       <- hold.reached.await
        waiting <- orphans.awaitSettling(wrapperOf(previous)).fork
        _       <- suspendedOrDone(waiting)
        before  <- waiting.poll
        _       <- hold.go
        _       <- waiting.join
      } yield assertTrue(before.isEmpty)
    },
    test("an entry is still listed when its settled callback runs") {
      val api      = OpenFeatureAPI.createIsolated()
      val previous = new Gated(open = true)
      val incoming = new Gated(failure = Some("boom"))
      val orphans  = OrphanedProviders(api)
      for {
        listed <- Promise.make[Nothing, List[dev.openfeature.sdk.FeatureProvider]]
        _      <- orphan(
          api,
          orphans,
          "s",
          previous,
          incoming,
          ZIO.succeed(orphans.pendingShutdowns).flatMap(listed.succeed).unit
        )
        _     <- ZIO.succeed(incoming.gate.countDown())
        seen  <- listed.await
        after <- ZIO.succeed(orphans.pendingShutdowns).repeatUntil(_.isEmpty).timeout(10.seconds)
      } yield assertTrue(seen.exists(_ eq wrapperOf(previous)), after.isDefined)
    },
    test("a wait for a settle ends only once its entry has left both the record and the list") {
      val api      = OpenFeatureAPI.createIsolated()
      val previous = new Gated(open = true)
      val incoming = new Gated(failure = Some("boom"))
      val orphans  = OrphanedProviders(api)
      for {
        reached <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        _       <- orphan(api, orphans, "s", previous, incoming, reached.succeed(()) *> release.await)
        _       <- ZIO.succeed(incoming.gate.countDown())
        _       <- reached.await
        waiting <- orphans.awaitSettling(wrapperOf(previous)).fork
        _       <- suspendedOrDone(waiting)
        before  <- waiting.poll
        _       <- release.succeed(())
        _       <- waiting.join
        listed  <- ZIO.succeed(orphans.pendingShutdowns)
      } yield assertTrue(before.isEmpty, listed.isEmpty)
    },
    test("resolveAll during a settle already under way does not settle that entry again") {
      val api      = OpenFeatureAPI.createIsolated()
      val previous = new Gated(open = true)
      val incoming = new Gated()
      for {
        hold <- Hold(resolvedFor(previous))
        probe   = new Holds(List(hold))
        orphans = OrphanedProviders(api, probe)
        _         <- orphan(api, orphans, "s", previous, incoming)
        _         <- ZIO.succeed(incoming.gate.countDown())
        _         <- hold.reached.await
        resolving <- orphans.resolveAll.fork
        _         <- suspendedOrDone(resolving)
        _         <- hold.go
        _         <- resolving.join
        hits      <- ZIO.succeed(probe.count("OrphanResolved"))
        count     <- ZIO.succeed(previous.shutdowns.get())
      } yield assertTrue(hits == 1, count <= 1)
    },
    test("one entry settling leaves the others for resolveAll to shut down") {
      val api       = OpenFeatureAPI.createIsolated()
      val previous1 = new Gated(open = true)
      val previous2 = new Gated(open = true)
      val failing   = new Gated(failure = Some("boom"))
      val pending   = new Gated()
      for {
        dropped <- Promise.make[Nothing, Unit]
        probe = new LifecycleProbe {
          def at(p: LifecycleProbe.Point): UIO[Unit] = p match {
            case LifecycleProbe.Point.OrphanDropped(prev, _) if prev eq wrapperOf(previous1) => dropped.succeed(()).unit
            case _                                                                           => ZIO.unit
          }
        }
        orphans = OrphanedProviders(api, probe)
        _      <- orphan(api, orphans, "s1", previous1, failing)
        _      <- orphan(api, orphans, "s2", previous2, pending)
        _      <- ZIO.succeed(failing.gate.countDown())
        _      <- dropped.await
        _      <- orphans.resolveAll
        first  <- ZIO.succeed(previous1.shutdowns.get())
        second <- ZIO.succeed(previous2.shutdowns.get())
        _      <- ZIO.succeed(pending.gate.countDown())
      } yield assertTrue(first == 1, second == 1)
    }
  ) @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
