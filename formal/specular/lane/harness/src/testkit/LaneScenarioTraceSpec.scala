package zio.openfeature.testkit

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

import dev.openfeature.sdk.{FeatureProvider, OpenFeatureAPI, ProviderEvent => OFProviderEvent, ProviderEventDetails}
import zio._
import zio.test._
import zio.openfeature._
import zio.openfeature.internal.FeatureFlagsFactories
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.internal.ProviderStatusMachine.Signal

/** Phase 2.5 harness scenarios for the lane model (spec/base.tla, spec/instrumentation-spec.md Sec. 3.3): the event
  * lane at the provider lifecycle's boundary. Each run builds one instance and records it (ZOF_TRACE=1) with the
  * existing probes; the test drives the providers' emissions on cue and asserts that the run reached the scenario's
  * trigger path. What the code does there is for the trace check and the model to judge, so a test passes whether or
  * not a finding shows; each prints what it observed.
  *
  * Providers are named for their role in the model: "x" (the installed provider, a's delegate), "y" (the swap's
  * provider, b's), "c" (the provider fromAcquireAsync acquires). The converter maps names to roles.
  */
object LaneScenarioTraceSpec extends ZIOSpecDefault {
  import LaneHarness._

  /** Runs of a race that needs luck: each is a separate trace. */
  private val Repeats = 4

  private def named(name: String, flag: Boolean): UIO[TestFeatureProvider] =
    TestFeatureProvider.makeNamed(name, Map("flag" -> flag))

  private val Ready = OFProviderEvent.PROVIDER_READY
  private val Error = OFProviderEvent.PROVIDER_ERROR
  private val Stale = OFProviderEvent.PROVIDER_STALE

  def spec = suite("LaneScenarioTraceSpec")(
    test("swap: x to y and the SDK's queued shutdown of x; then y's STALE, ERROR and READY, each applied in turn") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("swap") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0 = probe.mark
            swapped <- inst.ff.setProvider(y).either
            xDown   <- probe.shutdownReturned(p0, x)
            applied <- ZIO.foreach(
              List(Stale -> ProviderStatus.Stale, Error -> ProviderStatus.Error, Ready -> ProviderStatus.Ready)
            ) { case (event, status) =>
              val p = probe.mark
              emit(trace, y, event) *> probe.statusWritten(p, status)
            }
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[swap] swapped ${swapped.isRight}, x shut down $xDown, y's events applied $applied, status $status"
            )
          } yield (swapped.isRight, xDown, applied, status)
        }
        (swapped, xDown, applied, status) = out
      } yield assertTrue(swapped, xDown, applied.forall(identity), status == ProviderStatus.Ready)
    },
    test("S1 / Q1: x emits while the swap to y is held before its bind") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("s1-held-swapbind") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0   = probe.mark
            hold = probe.holdAt(_ == Point.SwapBind)
            swap <- inst.ff.setProvider(y).either.fork
            held <- hold.awaitReached
            s0 = inst.slots.mark
            _       <- emit(trace, x, Stale)
            seen    <- inst.slots.await(s0)(_ => true)
            handled <- probe.await(p0) { case Seen(Point.DeliverEvent("PROVIDER_STALE", _), _) => true }
            _       <- hold.release
            swapped <- swap.join
            xDown   <- probe.shutdownReturned(p0, x)
            status  <- inst.ff.providerStatus
            _       <- ZIO.debug(
              s"[S1 SwapBind] held $held, slot seen ${inst.slots.log.since(s0)} (handled $handled), swapped " +
                s"${swapped.isRight}, x shut down $xDown, status $status, slot ${inst.slots.current}"
            )
          } yield (held, seen, swapped.isRight, xDown, status)
        }
        (held, seen, swapped, xDown, status) = out
      } yield assertTrue(held, seen, swapped, xDown, status == ProviderStatus.Ready)
    },
    test("S1 / Q1: x emits while the swap to y is held after its bind and y initializes, and again after x's shutdown") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("s1-held-sdkbind") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0 = probe.mark
            // The swap held after its register call returned, and y's initialize() held on the SDK's init task, which
            // would otherwise return and have the SDK detach a and shut x down before x emits: the slot holds b's
            // manager, NOT_READY, and a is still attached.
            hold     = probe.holdAt(_ == Point.SdkBind)
            initHold = probe.holdAt(_ == Point.InitEntered)
            swap    <- inst.ff.setProvider(y).either.fork
            held    <- hold.awaitReached
            entered <- initHold.awaitReached
            s0 = inst.slots.mark
            p1 = probe.mark
            _       <- emit(trace, x, Error)
            seen    <- inst.slots.await(s0)(_ => true)
            _       <- initHold.release
            _       <- hold.release
            swapped <- swap.join
            xDown   <- probe.shutdownReturned(p0, x)
            delivered = probe.reachedSince(p1) { case Point.DeliverEvent("PROVIDER_ERROR", _) => true }
            // After its shutdown x is detached: the emission reaches no slot.
            s1     <- ZIO.succeed(inst.slots.mark)
            _      <- emit(trace, x, Ready)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[S1 SdkBind] held $held, y's init entered $entered, slot seen ${inst.slots.log.since(s0)} ($seen), " +
                s"x's ERROR delivered to the instance $delivered, swapped ${swapped.isRight}, x shut down $xDown, " +
                s"after it ${inst.slots.log.since(s1)}, status $status, slot ${inst.slots.current}"
            )
          } yield (held, entered, seen, swapped.isRight, xDown, status)
        }
        (held, entered, seen, swapped, xDown, status) = out
      } yield assertTrue(held, entered, seen, swapped, xDown, status == ProviderStatus.Ready)
    },
    test("S1 / Q1: x's ERROR, past a's callback check, held across the swap's bind and released while y initializes") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("s1-held-callback") { (trace, probe) =>
          val held = new HeldDetails("x: failing, held in a's callback")
          for {
            inst <- build(x, trace, probe)
            _    <- ZIO.addFinalizer(held.release)
            p0 = probe.mark
            // y's initialize() on the SDK's init task: the bind has replaced a's registration, and a is still attached
            // (the SDK detaches a once y's initialization has returned).
            initHold = probe.holdAt(_ == Point.InitEntered)
            emitted <- emit(trace, x, Error, held = Some(held)).fork
            reached <- held.awaitReached
            swap    <- inst.ff.setProvider(y).either.fork
            entered <- initHold.awaitReached
            s0 = inst.slots.mark
            p1 = probe.mark
            _ <- held.release
            _ <- emitted.join
            // a's lane emits x's ERROR while a is still attached: the SDK runs the API's handlers for it.
            seen    <- inst.slots.await(s0)(_ => true)
            _       <- initHold.release
            swapped <- swap.join
            xDown   <- probe.shutdownReturned(p0, x)
            delivered = probe.reachedSince(p1) { case Point.DeliverEvent("PROVIDER_ERROR", _) => true }
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[S1 callback] held $reached, y's init entered $entered, slot seen ${inst.slots.log.since(s0)} " +
                s"($seen), x's ERROR delivered to the instance $delivered, swapped ${swapped.isRight}, x shut down " +
                s"$xDown, status $status, slot ${inst.slots.current}"
            )
          } yield (reached, entered, seen, swapped.isRight, xDown)
        }
        (reached, entered, seen, swapped, xDown) = out
      } yield assertTrue(reached, entered, seen, swapped, xDown)
    },
    test("S5 / D-5: x's fatal error, its handler held at its ApplySignal across a whole swap to y") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("s5-held-fatal") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0   = probe.mark
            hold = probe.holdAt { case Point.ApplySignal(Signal.EventError(true)) => true; case _ => false }
            _       <- emit(trace, x, Error, fatal = true)
            held    <- hold.awaitReached
            swapped <- inst.ff.setProvider(y).either
            xDown   <- probe.shutdownReturned(p0, x)
            p1 = probe.mark
            _      <- hold.release
            fatal  <- probe.statusWritten(p1, ProviderStatus.Fatal)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[S5] held $held, swapped ${swapped.isRight}, x shut down $xDown, Fatal written after the release " +
                s"$fatal, status $status with y installed, slot ${inst.slots.current}"
            )
          } yield (held, swapped.isRight, xDown)
        }
        (held, swapped, xDown) = out
      } yield assertTrue(held, swapped, xDown)
    },
    test("S6 / D-6: the swap's reconcile held at its ApplySignal while y reports ERROR") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("s6-held-reconcile") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0 = probe.mark
            // Held at GateDown until y's initialization READY has been handled, so the next ApplySignal after
            // SwapReconcile is the reconcile's own.
            gateDown       = probe.holdAt(_ == Point.GateDown)
            afterReconcile = new AtomicBoolean(false)
            reconcile      = probe.holdAt {
              case Point.SwapReconcile  => afterReconcile.set(true); false
              case Point.ApplySignal(_) => afterReconcile.get
              case _                    => false
            }
            swap       <- inst.ff.setProvider(y).either.fork
            atGateDown <- gateDown.awaitReached
            initReady  <- probe.await(p0) { case Seen(Point.ApplySignal(Signal.EventReady), _) =>
              true
            }
            _    <- gateDown.release
            held <- reconcile.awaitReached
            p1 = probe.mark
            _      <- emit(trace, y, Error)
            errors <- probe.statusWritten(p1, ProviderStatus.Error)
            p2 = probe.mark
            _          <- reconcile.release
            swapped    <- swap.join
            readyAgain <- probe.statusWritten(p2, ProviderStatus.Ready)
            xDown      <- probe.shutdownReturned(p0, x)
            status     <- inst.ff.providerStatus
            _          <- ZIO.debug(
              s"[S6] held at GateDown $atGateDown (init READY handled $initReady), reconcile held $held, Error " +
                s"written $errors, swapped ${swapped.isRight}, Ready written after the release $readyAgain, x shut " +
                s"down $xDown, status $status, slot ${inst.slots.current}"
            )
          } yield (atGateDown, held, errors, swapped.isRight, xDown)
        }
        (atGateDown, held, errors, swapped, xDown) = out
      } yield assertTrue(atGateDown, held, errors, swapped, xDown)
    },
    test("timeout: the swap to y times out while y's initialize() runs; y's late READY then recovers the status") {
      for {
        x   <- named("x", flag = true)
        y   <- FaultyProvider.make(Map("flag" -> false), name = "y")
        _   <- y.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        out <- scenario("swap-timeout") { (trace, probe) =>
          val deadline = new LatchedDeadline
          for {
            inst <- build(x, trace, probe, deadline)
            _    <- ZIO.addFinalizer(y.release)
            p0 = probe.mark
            a0 = deadline.arms.mark
            swap  <- inst.ff.setProvider(y).either.fork
            _     <- y.awaitEntered(Op.Initialize)
            armed <- deadline.awaitArmed(y, a0)
            fired = deadline.fire(y)
            timedOut <- swap.join
            p1 = probe.mark
            _      <- y.release
            ready  <- probe.statusWritten(p1, ProviderStatus.Ready)
            xDown  <- probe.shutdownReturned(p0, x)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[timeout] armed $armed, fired $fired, swap timed out ${timedOut.isLeft}, late READY applied $ready, " +
                s"x shut down $xDown, status $status"
            )
          } yield (fired, timedOut.isLeft, ready, xDown)
        }
        (fired, timedOut, ready, xDown) = out
      } yield assertTrue(fired, timedOut, ready, xDown)
    },
    test("init window: y emits STALE from its own thread while its initialize() hangs; then initialize() returns") {
      for {
        x   <- named("x", flag = true)
        y   <- FaultyProvider.make(Map("flag" -> false), name = "y")
        _   <- y.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        out <- scenario("init-stale-hang") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            _    <- ZIO.addFinalizer(y.release)
            p0 = probe.mark
            swap <- inst.ff.setProvider(y).either.fork
            _    <- y.awaitEntered(Op.Initialize)
            s0 = inst.slots.mark
            _ <- emit(trace, y, Stale)
            // ManagedProvider ties a STALE emitted during an entered attempt to it (ManagedProvider.scala:427-429).
            seen    <- inst.slots.await(s0)(_ == "STALE")
            swapped <- swap.join
            p1 = probe.mark
            _      <- y.release
            ready  <- probe.statusWritten(p1, ProviderStatus.Ready)
            xDown  <- probe.shutdownReturned(p0, x)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[init-stale-hang] slot seen ${inst.slots.log.since(s0)} ($seen), swap ended while y's initialize() " +
                s"hung: $swapped; after the release Ready written $ready, x shut down $xDown, status $status, slot " +
                s"${inst.slots.current}"
            )
          } yield (seen, swapped.isRight, ready, xDown)
        }
        (seen, swapped, ready, xDown) = out
      } yield assertTrue(seen, swapped, ready, xDown)
    },
    test("init window: y emits STALE from inside its initialize(), which then hangs; then initialize() returns") {
      for {
        x <- named("x", flag = true)
        y <- FaultyProvider.make(Map("flag" -> false), name = "y")
        _ <- y.script(
          Op.Initialize,
          Fault.Emit(
            Stale,
            ProviderEventDetails.builder().message("y: stale while starting").build(),
            Fault.HangUntilReleased
          ),
          Fault.Succeed
        )
        out <- scenario("init-stale-inside") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            _    <- ZIO.addFinalizer(y.release)
            // Recorded on the SDK's init task once y's attempt is entered, just before y's initialize() emits.
            _ <- ZIO.succeed(
              probe.onceAt(_ == Point.InitEntered)(record(trace, s"ProviderEmit:${Stale.name}", Some(y)))
            )
            p0 = probe.mark
            s0 = inst.slots.mark
            swap    <- inst.ff.setProvider(y).either.fork
            seen    <- inst.slots.await(s0)(_ == "STALE")
            swapped <- swap.join
            p1 = probe.mark
            _      <- y.release
            ready  <- probe.statusWritten(p1, ProviderStatus.Ready)
            xDown  <- probe.shutdownReturned(p0, x)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[init-stale-inside] slot seen ${inst.slots.log.since(s0)} ($seen), swap ended while y's " +
                s"initialize() hung: $swapped; after the release Ready written $ready, x shut down $xDown, status " +
                s"$status, slot ${inst.slots.current}"
            )
          } yield (seen, swapped.isRight, ready, xDown)
        }
        (seen, swapped, ready, xDown) = out
      } yield assertTrue(seen, swapped, ready, xDown)
    },
    test("init window: y emits STALE after its initialize() returned, before the SDK writes READY for it") {
      for {
        x   <- named("x", flag = true)
        y   <- named("y", flag = false)
        out <- scenario("init-returned-held") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            p0 = probe.mark
            // The SDK's init task, held once y's attempt has ended: FeatureProviderStateManager writes READY for y only
            // after the wrapper's initialize() returns, so the slot is still NOT_READY.
            hold = probe.holdAt(_ == Point.InitReturned)
            swap <- inst.ff.setProvider(y).either.fork
            held <- hold.awaitReached
            s0 = inst.slots.mark
            _       <- emit(trace, y, Stale)
            seen    <- inst.slots.await(s0)(_ == "STALE")
            swapped <- swap.join
            p1 = probe.mark
            _      <- hold.release
            ready  <- probe.statusWritten(p1, ProviderStatus.Ready)
            xDown  <- probe.shutdownReturned(p0, x)
            status <- inst.ff.providerStatus
            _      <- ZIO.debug(
              s"[init-returned-held] held $held, slot seen ${inst.slots.log.since(s0)} ($seen), swap ended before " +
                s"the SDK's READY: $swapped; after the release Ready written $ready, x shut down $xDown, status " +
                s"$status, slot ${inst.slots.current}"
            )
          } yield (held, seen, swapped.isRight, ready, xDown)
        }
        (held, seen, swapped, ready, xDown) = out
      } yield assertTrue(held, seen, swapped, ready, xDown)
    },
    test("S7 / D-7: y's initialize() throws; the rollback rebinds x while x's lane carries an event across it") {
      ZIO
        .foreach((1 to Repeats).toList)(k => rollback(k))
        .map(runs => assertTrue(runs.forall(identity)))
    },
    test("S8 / D-8: x emits from inside its shutdown(), then x is installed again") {
      ZIO
        .foreach((1 to Repeats).toList)(k => oldCycle(k))
        .map(runs => assertTrue(runs.forall(identity)))
    },
    test("S8 / D-8: x's ERROR from inside its shutdown(), held in a's callback until x is installed again") {
      val held = new HeldDetails("x: closing, held in a's callback")
      for {
        x   <- FaultyProvider.make(Map("flag" -> true), name = "x")
        _   <- x.script(Op.Shutdown, Fault.Emit(Error, held), Fault.Succeed)
        y   <- named("y", flag = false)
        out <- scenario("s8-held-old-cycle") { (trace, probe) =>
          for {
            inst <- build(x, trace, probe)
            _    <- ZIO.addFinalizer(held.release)
            _    <- ZIO.succeed(
              probe.onceAt { case Point.ProviderShutDown(_, target, _) => target eq x; case _ => false }(
                record(trace, s"ProviderEmit:${Error.name}", Some(x))
              )
            )
            p0      <- ZIO.succeed(probe.mark)
            swapped <- inst.ff.setProvider(y).either
            xDown   <- probe.shutdownReturned(p0, x)
            // x's shutdown() has returned; its ERROR passed a's callback check and waits there, before the enqueue.
            reached <- held.awaitReached
            p1 = probe.mark
            back  <- inst.ff.setProvider(x).either
            yDown <- probe.shutdownReturned(p1, y)
            p2 = probe.mark
            _          <- held.release
            errorAfter <- probe.statusWritten(p2, ProviderStatus.Error)
            status     <- inst.ff.providerStatus
            _          <- ZIO.debug(
              s"[S8 held] swapped ${swapped.isRight}, x shut down $xDown, held $reached, x installed again " +
                s"${back.isRight}, y shut down $yDown, then the old cycle's ERROR: Error written $errorAfter, status " +
                s"$status, slot ${inst.slots.current}"
            )
          } yield (swapped.isRight, xDown, reached, back.isRight, yDown)
        }
        (swapped, xDown, reached, back, yDown) = out
      } yield assertTrue(swapped, xDown, reached, back, yDown)
    },
    test("S2 / D-3: x's STALE reaches the slot before fromAcquireAsync switches to the acquired provider c") {
      for {
        x   <- named("x", flag = true)
        c   <- named("c", flag = false)
        out <- scenario("s2-switch-stale-before") { (trace, probe) =>
          for {
            gate  <- Promise.make[Nothing, Unit]
            built <- buildAcquire(x, c, gate, trace, probe)
            (ff, slots) = built
            p0          = probe.mark
            _        <- emit(trace, x, Stale)
            stale    <- probe.statusWritten(p0, ProviderStatus.Stale)
            _        <- gate.succeed(())
            switched <- probe.await(p0) { case Seen(Point.AcquireSwitched(true), _) => true }
            after    <- ff.providerStatus
            slot = slots.current
            p1   = probe.mark
            _     <- emit(trace, c, Ready)
            ready <- probe.statusWritten(p1, ProviderStatus.Ready)
            _     <- ZIO.debug(
              s"[S2 D-3] x's STALE applied $stale, switched $switched, then status $after with slot $slot " +
                s"(c serving); c's READY applied $ready"
            )
          } yield (stale, switched, ready)
        }
        (stale, switched, ready) = out
      } yield assertTrue(stale, switched, ready)
    },
    test("S2 / D-2: x's STALE emitted as the switch to c is released, then c's READY") {
      ZIO
        .foreach((1 to Repeats).toList)(k => straggler(k))
        .map(runs => assertTrue(runs.forall(identity)))
    },
    test("S2 / D-2: x's ERROR passes a's callback check before the switch to c, and is enqueued after c's READY") {
      for {
        x   <- named("x", flag = true)
        c   <- named("c", flag = false)
        out <- scenario("s2-switch-held") { (trace, probe) =>
          val held = new HeldDetails("x: failing, held in a's callback")
          for {
            gate  <- Promise.make[Nothing, Unit]
            built <- buildAcquire(x, c, gate, trace, probe)
            (ff, slots) = built
            _ <- ZIO.addFinalizer(held.release)
            p0 = probe.mark
            emitted  <- emit(trace, x, Error, held = Some(held)).fork
            reached  <- held.awaitReached
            _        <- gate.succeed(())
            switched <- probe.await(p0) { case Seen(Point.AcquireSwitched(true), _) => true }
            s0 = slots.mark
            p1 = probe.mark
            _        <- emit(trace, c, Ready)
            cSeen    <- slots.await(s0)(_ == "READY")
            cApplied <- probe.await(p1) { case Seen(Point.ApplySignal(Signal.EventReady), _) => true }
            p2 = probe.mark
            _          <- held.release
            _          <- emitted.join
            errorAfter <- probe.statusWritten(p2, ProviderStatus.Error)
            status     <- ff.providerStatus
            _          <- ZIO.debug(
              s"[S2 D-2 held] held $reached, switched $switched, c's READY seen $cSeen and applied $cApplied, then " +
                s"x's ERROR: Error written $errorAfter, status $status, slot ${slots.current}, slot seen " +
                s"${slots.log.since(s0)}"
            )
          } yield (reached, switched, cSeen)
        }
        (reached, switched, cSeen) = out
      } yield assertTrue(reached, switched, cSeen)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(20.minutes)

  /** S7: y's `initialize()` throws, so the swap rolls back to x. Held at SwapRollback, x emits without waiting and the
    * hold is released at once: x's lane may write the manager the rollback binds before the SDK's init task reads it
    * (D-7: the SDK then skips x's `initialize()`, and the rollback's wait never ends unless timed out).
    */
  private def rollback(k: Int): ZIO[Any, Any, Boolean] =
    for {
      x   <- named("x", flag = true)
      y   <- FaultyProvider.make(Map("flag" -> false), name = "y")
      _   <- y.script(Op.Initialize, Fault.Throw(new RuntimeException("y: cannot start")))
      out <- scenario(s"s7-rollback-$k") { (trace, probe) =>
        val deadline = new LatchedDeadline
        for {
          inst <- build(x, trace, probe, deadline)
          hold = probe.holdAt(_ == Point.SwapRollback)
          swap <- inst.ff.setProvider(y).either.fork
          held <- hold.awaitReached
          p1 = probe.mark
          _ <- emit(trace, x, Stale, await = false)
          _ <- hold.release
          // The SDK shuts y down once x's re-initialization returned, or at once when it skipped it.
          yDown <- probe.shutdownReturned(p1, y)
          reinit = probe.reachedSince(p1) { case Point.InitEntering => true }
          fired  = !reinit && deadline.fire(x)
          failed <- swap.join
          status <- inst.ff.providerStatus
          _      <- ZIO.debug(
            s"[S7 #$k] held $held, y shut down $yDown, x initialized again $reinit (deadline fired $fired), " +
              s"swap failed ${failed.isLeft}, status $status, slot ${inst.slots.current}"
          )
        } yield held && yDown && failed.isLeft
      }
    } yield out

  /** S8: x's `shutdown()`, run by the SDK once y has initialized, emits ERROR (the probe records `ProviderEmit` at that
    * call's `ProviderShutDown`, on its thread, just before x's `shutdown()`); then x is installed again. An emission
    * whose delivery stalls past the new cycle's start writes the new slot (D-8).
    */
  private def oldCycle(k: Int): ZIO[Any, Any, Boolean] =
    for {
      x <- FaultyProvider.make(Map("flag" -> true), name = "x")
      _ <- x.script(
        Op.Shutdown,
        Fault.Emit(Error, ProviderEventDetails.builder().message("x: closing").build()),
        Fault.Succeed
      )
      y   <- named("y", flag = false)
      out <- scenario(s"s8-old-cycle-$k") { (trace, probe) =>
        for {
          inst <- build(x, trace, probe)
          _    <- ZIO.succeed(
            probe.onceAt { case Point.ProviderShutDown(_, target, _) => target eq x; case _ => false }(
              record(trace, s"ProviderEmit:${Error.name}", Some(x))
            )
          )
          p0      <- ZIO.succeed(probe.mark)
          swapped <- inst.ff.setProvider(y).either
          xDown   <- probe.shutdownReturned(p0, x)
          p1 = probe.mark
          back   <- inst.ff.setProvider(x).either
          yDown  <- probe.shutdownReturned(p1, y)
          status <- inst.ff.providerStatus
          _      <- ZIO.debug(
            s"[S8 #$k] swapped ${swapped.isRight}, x shut down $xDown, x installed again ${back.isRight}, y shut " +
              s"down $yDown, status $status, slot ${inst.slots.current}"
          )
        } yield swapped.isRight && xDown && back.isRight && yDown
      }
    } yield out

  /** S2 / D-2: held at AcquireComposed, x emits STALE as the hold is released; c emits READY once switched. x's event,
    * past its callback's check before the switch, can reach the lane after c's.
    */
  private def straggler(k: Int): ZIO[Any, Any, Boolean] =
    for {
      x   <- named("x", flag = true)
      c   <- named("c", flag = false)
      out <- scenario(s"s2-switch-straggler-$k") { (trace, probe) =>
        for {
          gate  <- Promise.make[Nothing, Unit]
          built <- buildAcquire(x, c, gate, trace, probe)
          (ff, slots) = built
          hold        = probe.holdAt { case Point.AcquireComposed(_) => true; case _ => false }
          p0          = probe.mark
          _    <- gate.succeed(())
          held <- hold.awaitReached
          s0 = slots.mark
          emitter  <- emit(trace, x, Stale).fork
          _        <- hold.release
          _        <- emitter.join
          switched <- probe.await(p0) { case Seen(Point.AcquireSwitched(true), _) => true }
          p1 = probe.mark
          _       <- emit(trace, c, Ready)
          both    <- slots.await(s0, 2)(_ => true)
          applied <- probe.await(p1) { case Seen(Point.ApplySignal(Signal.EventReady), _) => true }
          // The transitions the bridge has written so far: the status read alone can precede c's READY step.
          written = probe.log.since(p0).collect { case Seen(Point.StatusWritten(s), _) => s }
          _ <- ZIO.debug(
            s"[S2 D-2 #$k] held $held, switched $switched, slot seen ${slots.log.since(s0)} ($both), c's READY " +
              s"applied $applied, status transitions $written, slot ${slots.current}"
          )
        } yield held && switched
      }
    } yield out

  /** A `fromAcquireAsync` instance on fallback `x` whose `acquire` returns `c` once `gate` opens, composed as `c`
    * alone. Built through `FeatureFlagsFactories.fromAcquireAsync`, the public factory's body with a probe. It shares
    * the process-global API (the factory makes no API a test can reach otherwise), on a domain of its own, and leaves
    * the API alone when it closes.
    */
  private def buildAcquire(
    x: TestFeatureProvider,
    c: TestFeatureProvider,
    gate: Promise[Nothing, Unit],
    trace: Option[TraceProbe],
    probe: LaneProbe
  ): ZIO[Scope, Any, (FeatureFlags, SlotWatch)] = {
    val domain        = s"lane-acquire-${UUID.randomUUID()}"
    val config        = FeatureFlagsConfig.default.withDomain(domain).withApiOwnership(ApiOwnership.Shared)
    val acquireConfig = AcquireConfig.default.withCompose((real, _) => real)
    val acquire: RIO[Scope, FeatureProvider]   = gate.await.as(c)
    val fallback: URIO[Scope, FeatureProvider] = ZIO.succeed(x)
    for {
      env <- FeatureFlagsFactories
        .fromAcquireAsync(acquire, fallback, config, acquireConfig, TraceProbe.alongside(probe, trace))
        .build
      _     <- ZIO.addFinalizer(ZIO.succeed(probe.releaseAll()))
      slots <- watchSlot(OpenFeatureAPI.getInstance(), domain, trace)
      _     <- begin(trace, probe, x)
    } yield (env.get[FeatureFlags], slots)
  }
}
