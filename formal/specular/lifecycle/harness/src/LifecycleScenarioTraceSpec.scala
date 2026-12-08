package zio.openfeature.testkit

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature._
import zio.openfeature.internal.{EvaluationProbe, FeatureFlagsFactories, LifecycleProbe}
import zio.openfeature.internal.LifecycleProbe.Point
import dev.openfeature.sdk.{EvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI, ProviderEvaluation, Value}

// Phase 2.5 harness scenarios for the lifecycle model's supplement (instrumentation-spec.md, Sec. 6). Each test records
// one run (ZOF_TRACE=1) of one instance built through FeatureFlagsFactories, and asserts that the run reached the
// scenario's trigger path: what the code does there is for the trace check and the model to judge, not this spec.
// Timeouts are scripted (ScriptedInitDeadline) or held at probe points; the only real wait is the library's own
// SdkShutDownWait (3 s, OrphanedProviders.scala:192), a JDK timer the test cannot drive, which Scenarios 1, 2 and 3/D-2
// spend once each, as ProviderHotSwapSpec's bounded-wait test does. What a run records beyond the library's probe points
// is the test's own reading of the code, through TraceProbe.environment (instrumentation-spec.md, Sec. 3.3 and 3.4): a
// setProvider it saw refused, and the evaluations an EvaluationProbe numbers.
object LifecycleScenarioTraceSpec extends ZIOSpecDefault {

  // Long: the scripted deadline times the waits out, and the wait for the SDK's READY write after initialize() returns
  // keeps this bound on its own clock (ScriptedInitDeadline's note).
  private val InitTimeout = 20.seconds
  private val TestBound   = 60.seconds
  private val HoldBound   = 30.seconds

  /** The scenario's own probe, run after the trace records each point (TraceProbe.alongside). */
  final private class ScenarioProbe extends LifecycleProbe {
    private val holdNextReturn = new AtomicBoolean(false)
    private val returnRelease  = new CountDownLatch(1)
    val returnHeld             = new CountDownLatch(1)
    val waits                  = new AtomicInteger(0)
    val dropped                = new CountDownLatch(1)

    /** Hold the next `initialize()` return a wrapper reports (InitReturned): its outcome is complete, and the SDK has
      * neither written READY nor queued the shutdown of the provider the registration replaced.
      */
    def holdNextInitReturn(): Unit = holdNextReturn.set(true)
    def releaseInitReturn(): Unit  = returnRelease.countDown()

    def at(point: Point): UIO[Unit] = point match {
      case Point.InitReturned if holdNextReturn.compareAndSet(true, false) =>
        ZIO.succeed(returnHeld.countDown()) *>
          ZIO.succeedBlocking(returnRelease.await(HoldBound.toMillis, TimeUnit.MILLISECONDS)).unit
      case Point.AwaitSdkShutDown => ZIO.succeed(waits.incrementAndGet()).unit
      case _: Point.OrphanDropped => ZIO.succeed(dropped.countDown())
      case _                      => ZIO.unit
    }
  }

  /** `delegate`, except that once armed, the first `getMetadata()` the SDK makes while it writes a state
    * (`FeatureProviderStateManager.setState`, which logs the provider's name after the write in SDK 1.23.0) parks until
    * released. Armed before a swap to it: the SDK's thread has written READY, so the swap settles, and has neither run
    * the READY handlers nor queued the shutdown of the provider the registration replaced (`shutDownOld`).
    */
  final private class StallOnReadyWrite(delegate: FeatureProvider) extends FeatureProvider {
    private val armed    = new AtomicBoolean(false)
    private val released = new CountDownLatch(1)
    val parked           = new CountDownLatch(1)

    def arm(): Unit     = armed.set(true)
    def release(): Unit = released.countDown()

    private def inStateWrite: Boolean =
      Thread.currentThread.getStackTrace.exists(f =>
        f.getClassName == "dev.openfeature.sdk.FeatureProviderStateManager" && f.getMethodName == "setState"
      )

    override def getMetadata: Metadata = {
      if (armed.get && inStateWrite && armed.compareAndSet(true, false)) {
        parked.countDown()
        released.await(HoldBound.toMillis, TimeUnit.MILLISECONDS): Unit
      }
      delegate.getMetadata
    }

    override def initialize(ctx: EvaluationContext): Unit = delegate.initialize(ctx)
    override def shutdown(): Unit                         = delegate.shutdown()

    override def getBooleanEvaluation(
      key: String,
      defaultValue: java.lang.Boolean,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = delegate.getBooleanEvaluation(key, defaultValue, ctx)
    override def getStringEvaluation(
      key: String,
      defaultValue: String,
      ctx: EvaluationContext
    ): ProviderEvaluation[String] = delegate.getStringEvaluation(key, defaultValue, ctx)
    override def getIntegerEvaluation(
      key: String,
      defaultValue: java.lang.Integer,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Integer] = delegate.getIntegerEvaluation(key, defaultValue, ctx)
    override def getDoubleEvaluation(
      key: String,
      defaultValue: java.lang.Double,
      ctx: EvaluationContext
    ): ProviderEvaluation[java.lang.Double] = delegate.getDoubleEvaluation(key, defaultValue, ctx)
    override def getObjectEvaluation(
      key: String,
      defaultValue: Value,
      ctx: EvaluationContext
    ): ProviderEvaluation[Value] =
      delegate.getObjectEvaluation(key, defaultValue, ctx)
  }

  /** Records the evaluations a test numbers (`slot`: 1, 2, ...; 0 records nothing) into the run, for the trace check's
    * evaluation labels: at StatusGate, the generation `gated` has just read, as the instance's record holds it; at
    * CallForked, the provider the SDK's slot binds; at GateRechecked, the provider the record installs and whether a
    * swap is in flight; then, once the call returns (`evaluate`), whether the evaluation answered or failed. An
    * instance without hooks skips the hook pipeline, so its AfterHooks and ErrorHooks points are never reached. One
    * slot may be held at StatusGate, after its record, until released.
    */
  final private class EvalRecorder(trace: Option[TraceProbe], slot: FiberRef[Int]) extends EvaluationProbe {
    val instance            = new AtomicReference[FeatureFlagsLive](null)
    private val holdSlot    = new AtomicInteger(0)
    private val gateRelease = new CountDownLatch(1)
    val gateHeld            = new CountDownLatch(1)

    def holdAtGate(k: Int): Unit = holdSlot.set(k)
    def releaseGate(): Unit      = gateRelease.countDown()

    private def record(step: String, k: Int, fields: String, provider: Option[FeatureProvider] = None): UIO[Unit] =
      ZIO.foreachDiscard(trace)(_.environment(step, domain = Some(s"eval=$k$fields"), provider = provider))

    def at(point: EvaluationProbe.Point): UIO[Unit] =
      slot.get.flatMap { k =>
        val ff = instance.get
        if (k == 0 || ff == null) ZIO.unit
        else
          point match {
            case EvaluationProbe.Point.StatusGate =>
              record("EvalRead", k, s" gen=${ff.lifecycleSnapshot.generation}") *>
                ZIO
                  .when(holdSlot.compareAndSet(k, 0))(
                    ZIO.succeed(gateHeld.countDown()) *>
                      ZIO.succeedBlocking(gateRelease.await(HoldBound.toMillis, TimeUnit.MILLISECONDS))
                  )
                  .unit
            case EvaluationProbe.Point.CallForked    => record("EvalCallForked", k, "", Some(ff.sdkBound))
            case EvaluationProbe.Point.GateRechecked =>
              val now = ff.lifecycleSnapshot
              record("EvalRechecked", k, s" swap=${now.swap.isDefined}", Some(now.installed))
            case _ => ZIO.unit
          }
      }

    /** Evaluation `k` of `flag` on `ff`, and its outcome, recorded as the caller receives it. */
    def evaluate(k: Int, ff: FeatureFlagsLive): UIO[Either[FeatureFlagError, Boolean]] =
      slot
        .locally(k)(ff.boolean("flag", false).either)
        .tap(result => record(if (result.isRight) "EvalAnswered" else "EvalFailed", k, ""))
  }

  /** Builds the run's instance on an API of its own, recording into `trace` from here on. A non-owner's API is shut
    * down after the instance's scope closes, as a host that owns it would.
    */
  private def build(
    provider: FeatureProvider,
    trace: Option[TraceProbe],
    probe: ScenarioProbe,
    deadline: ScriptedInitDeadline,
    owns: Boolean = true,
    evaluationProbe: EvaluationProbe = EvaluationProbe.none
  ): ZIO[Scope, Throwable, FeatureFlagsLive] = {
    val api = OpenFeatureAPI.createIsolated()
    ZIO.unless(owns)(ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)) *>
      FeatureFlagsFactories
        .build(
          provider,
          domain = Some(s"lifecycle-scenario-${java.util.UUID.randomUUID()}"),
          version = None,
          initialHooks = Nil,
          statusRef = None,
          addShutdownFinalizer = owns,
          apiOverride = Some(api),
          initTimeout = InitTimeout,
          probe = TraceProbe.alongside(probe, trace),
          evaluationProbe = evaluationProbe,
          initDeadline = deadline
        )
        .tap(_ => ZIO.foreachDiscard(trace)(_.begin(provider)))
  }

  /** One of several instances on `api`, its points recorded into `trace` tagged with `tag`. */
  private def onApi(
    api: OpenFeatureAPI,
    trace: Option[TraceProbe],
    provider: FeatureProvider,
    tag: String,
    owns: Boolean,
    deadline: ScriptedInitDeadline = new ScriptedInitDeadline
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlagsFactories.build(
      provider,
      domain = Some(s"lifecycle-scenario-$tag-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = owns,
      apiOverride = Some(api),
      initTimeout = InitTimeout,
      probe = tagged(trace, tag, LifecycleProbe.none),
      initDeadline = deadline
    )

  /** Runs one scenario in its own scope, recorded as `scenario-<name>`. */
  private def scenario[A](name: String)(
    body: (Option[TraceProbe], ScenarioProbe, ScriptedInitDeadline) => ZIO[Scope, Any, A]
  ): ZIO[Any, Any, A] =
    TraceRecording
      .recorded(s"scenario-$name") { trace =>
        val probe = new ScenarioProbe
        ZIO.addFinalizer(ZIO.succeed(probe.releaseInitReturn())) *> body(trace, probe, new ScriptedInitDeadline)
      }
      .timeoutFail(s"$name did not complete within $TestBound")(TestBound)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.succeedBlocking(latch.await(10, TimeUnit.SECONDS))

  private def shutdowns(p: FaultyProvider[_]): UIO[Int] = p.calls(Op.Shutdown).map(_.size)

  /** Polls `read` until `ok` holds or 5 seconds pass, then waits a little longer so a second, unwanted change shows. */
  private def settled[A](read: UIO[A])(ok: A => Boolean): UIO[A] = {
    def loop(left: Int): UIO[A] =
      read.flatMap(a => if (ok(a) || left == 0) ZIO.succeed(a) else ZIO.sleep(50.millis) *> loop(left - 1))
    loop(100) *> ZIO.sleep(300.millis) *> read
  }

  /** Times `provider`'s open registration wait out once the library has armed it. */
  private def fireWhenArmed(deadline: ScriptedInitDeadline, provider: FeatureProvider): UIO[Boolean] = {
    def loop(left: Int): UIO[Boolean] =
      ZIO.succeed(deadline.fire(provider)).flatMap { fired =>
        if (fired || left == 0) ZIO.succeed(fired) else ZIO.sleep(20.millis) *> loop(left - 1)
      }
    loop(500)
  }

  /** `probe` for one of several instances on one API, its points recorded into `trace` tagged with `tag`. */
  private def tagged(trace: Option[TraceProbe], tag: String, probe: LifecycleProbe): LifecycleProbe =
    trace.fold(probe) { t =>
      val recorder = t.forInstance(tag)
      new LifecycleProbe {
        def at(point: Point): UIO[Unit]                                 = recorder.at(point) *> probe.at(point)
        override def step[A](effect: UIO[A])(point: A => Point): UIO[A] =
          recorder.step(effect)(point).tap(a => probe.at(point(a)))
      }
    }

  private def stillShuttingDown(result: Either[FeatureFlagError, Unit]): Boolean = result match {
    case Left(FeatureFlagError.ProviderInitializationFailed(e: IllegalStateException)) =>
      e.getMessage.contains("is still shutting down from an earlier registration")
    case _ => false
  }

  private def shutdownQueued(result: Either[FeatureFlagError, Unit]): Boolean = result match {
    case Left(FeatureFlagError.ProviderInitializationFailed(e)) =>
      e.getMessage.contains("the SDK already queued its shutdown")
    case _ => false
  }

  private def notReady[A](result: Either[FeatureFlagError, A]): Boolean = result match {
    case Left(FeatureFlagError.ProviderNotReady(_)) => true
    case _                                          => false
  }

  def spec = suite("LifecycleScenarioTraceSpec")(
    test("S1 / D-1: a swap back is admitted after its wait for the SDK's shutdown of the provider elapsed") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        faulty   <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        incoming = new StallOnReadyWrite(faulty)
        result <- scenario("admit-elapsed") { (trace, probe, deadline) =>
          for {
            ff      <- build(previous, trace, probe, deadline)
            _       <- ZIO.addFinalizer(ZIO.succeed(incoming.release()))
            _       <- ZIO.succeed(incoming.arm())
            first   <- ff.setProvider(incoming).either
            stalled <- await(incoming.parked)
            before  <- shutdowns(previous)
            start   <- Clock.nanoTime
            back    <- ff.setProvider(previous).either
            end     <- Clock.nanoTime
            _       <- ZIO.succeed(incoming.release())
            // The SDK's thread now queues the shutdown of the registration the first swap replaced.
            late   <- settled(shutdowns(previous))(_ >= 1)
            status <- ff.providerStatus
            _      <- ZIO.debug(
              s"[S1] swap back ${back.isRight} after ${(end - start) / 1000000} ms, waits=${probe.waits.get}, " +
                s"previous shut down ${late}x after the release, status $status"
            )
          } yield (first.isRight, stalled, before, back.isRight, (end - start) / 1000000, probe.waits.get)
        }
        (swapped, stalled, before, back, waitedMs, waits) = result
      } yield assertTrue(swapped, stalled, before == 0, back, waits >= 1, waitedMs >= 2500L)
    },
    test(
      "S2: a swap back while the SDK's shutdown of the provider still runs is refused, and admitted once it returns"
    ) {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- previous.script(Op.Shutdown, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("still-shutting-down") { (trace, probe, deadline) =>
          for {
            ff      <- build(previous, trace, probe, deadline)
            _       <- ZIO.addFinalizer(previous.release)
            first   <- ff.setProvider(incoming).either
            _       <- previous.awaitEntered(Op.Shutdown)
            refused <- ff.setProvider(previous).either
            // The refusal is the library's answer to the call, recorded once the call returned (no probe point marks it).
            _ <- ZIO.foreachDiscard(trace)(t =>
              ZIO.when(stillShuttingDown(refused))(
                t.environment("SwapRefusedStillShuttingDown", provider = Some(previous))
              )
            )
            _        <- previous.release
            returned <- settled(shutdowns(previous))(_ >= 1)
            back     <- ff.setProvider(previous).either
            status   <- ff.providerStatus
            _        <- ZIO.debug(
              s"[S2] refused=${refused.left.toOption}, waits=${probe.waits.get}, back ${back.isRight}, status $status"
            )
          } yield (first.isRight, stillShuttingDown(refused), returned, back.isRight, status)
        }
        (swapped, refused, returned, back, status) = result
      } yield assertTrue(swapped, refused, returned == 1, back, status == ProviderStatus.Ready)
    },
    test("S3: a rollback whose own wait times out leaves the failed provider to the watcher, which settles it") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.Throw(new RuntimeException("incoming: cannot start")))
        // The build's start of `previous` returns; the rollback's start of it hangs until released.
        _      <- previous.script(Op.Initialize, Fault.Succeed, Fault.HangUntilReleased, Fault.Succeed)
        result <- scenario("rollback-timeout") { (trace, probe, deadline) =>
          for {
            ff       <- build(previous, trace, probe, deadline)
            _        <- ZIO.addFinalizer(previous.release)
            swap     <- ff.setProvider(incoming).either.fork
            _        <- previous.awaitEntered(Op.Initialize, 2)
            fired    <- fireWhenArmed(deadline, previous)
            failed   <- swap.join
            status   <- ff.providerStatus
            _        <- previous.release
            resolved <- await(probe.dropped)
            shut     <- settled(shutdowns(incoming))(_ >= 1)
            _        <- ZIO.debug(
              s"[S3] rollback timed out=$fired, swap failed ${failed.isLeft}, status $status, " +
                s"entry settled $resolved, incoming shut down ${shut}x"
            )
          } yield (fired, failed.isLeft, status, resolved)
        }
        (fired, failed, status, resolved) = result
      } yield assertTrue(fired, failed, status == ProviderStatus.Error, resolved)
    },
    test("S3, non-owner: a rollback whose own wait times out on an API the instance does not own") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.Throw(new RuntimeException("incoming: cannot start")))
        _        <- previous.script(Op.Initialize, Fault.Succeed, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("rollback-timeout-non-owner") { (trace, probe, deadline) =>
          for {
            ff     <- build(previous, trace, probe, deadline, owns = false)
            _      <- ZIO.addFinalizer(previous.release)
            swap   <- ff.setProvider(incoming).either.fork
            _      <- previous.awaitEntered(Op.Initialize, 2)
            fired  <- fireWhenArmed(deadline, previous)
            failed <- swap.join
            status <- ff.providerStatus
            _      <- previous.release
            shut   <- settled(shutdowns(incoming))(_ >= 1)
            _      <- ZIO.debug(
              s"[S3n] rollback timed out=$fired, swap failed ${failed.isLeft}, status $status, " +
                s"incoming shut down ${shut}x"
            )
          } yield (fired, failed.isLeft, status)
        }
        (fired, failed, status) = result
      } yield assertTrue(fired, failed, status == ProviderStatus.Error)
    },
    test("S3 / D-2: the watcher's own wait elapses, it shuts the previous provider down, which is installed again") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("watcher-elapsed") { (trace, probe, deadline) =>
          for {
            ff       <- build(previous, trace, probe, deadline)
            _        <- ZIO.addFinalizer(incoming.release)
            swap     <- ff.setProvider(incoming).either.fork
            _        <- incoming.awaitEntered(Op.Initialize)
            fired    <- fireWhenArmed(deadline, incoming)
            timedOut <- swap.join
            _        <- ZIO.succeed(probe.holdNextInitReturn())
            _        <- incoming.release
            held     <- await(probe.returnHeld)
            // The watcher waits SdkShutDownWait for the SDK's shutdown of `previous`, which the held thread
            // has not queued, then shuts `previous` down itself and drops the entry.
            dropped  <- await(probe.dropped)
            selfShut <- shutdowns(previous)
            back     <- ff.setProvider(previous).either
            _        <- ZIO.succeed(probe.releaseInitReturn())
            late     <- settled(shutdowns(previous))(_ >= 2)
            status   <- ff.providerStatus
            _        <- ZIO.debug(
              s"[D-2] timed out ${timedOut.isLeft}, watcher dropped=$dropped after shutting previous " +
                s"down ${selfShut}x, swap back ${back.isRight}, previous shut down ${late}x in all, status $status"
            )
          } yield (fired, timedOut.isLeft, held, dropped, selfShut, back.isRight)
        }
        (fired, timedOut, held, dropped, selfShut, back) = result
      } yield assertTrue(fired, timedOut, held, dropped, selfShut == 1, back)
    },
    test("S4 / D-3: this instance swaps to a provider a sibling swapped off while the SDK's shutdown of it is queued") {
      // Two instances on one API, recorded into one run with each line tagged by instance (TraceProbe.forInstance, the
      // registry model's format). The lifecycle trace check follows one instance, so this run is not converted for it:
      // it is the real execution that reaches D-3's trigger path, for the code-level reproduction.
      for {
        a0     <- FaultyProvider.make(Map("flag" -> false), name = "a0")
        x      <- FaultyProvider.make(Map("flag" -> true), name = "x")
        faulty <- FaultyProvider.make(Map("flag" -> false), name = "b1")
        b1 = new StallOnReadyWrite(faulty)
        result <- TraceRecording
          .recorded("scenario-siblings") { trace =>
            val api                                                       = OpenFeatureAPI.createIsolated()
            def on(provider: FeatureProvider, tag: String, owns: Boolean) =
              FeatureFlagsFactories.build(
                provider,
                domain = Some(s"lifecycle-scenario-$tag-${java.util.UUID.randomUUID()}"),
                version = None,
                initialHooks = Nil,
                statusRef = None,
                addShutdownFinalizer = owns,
                apiOverride = Some(api),
                initTimeout = InitTimeout,
                probe = tagged(trace, tag, LifecycleProbe.none),
                initDeadline = new ScriptedInitDeadline
              )
            for {
              ffA     <- on(a0, "A", owns = true)
              ffB     <- on(x, "B", owns = false)
              _       <- ZIO.foreachDiscard(trace)(_.begin(a0))
              _       <- ZIO.addFinalizer(ZIO.succeed(b1.release()))
              _       <- ZIO.succeed(b1.arm())
              offB    <- ffB.setProvider(b1).either
              stalled <- await(b1.parked)
              before  <- shutdowns(x)
              toX     <- ffA.setProvider(x).either
              _       <- ZIO.succeed(b1.release())
              late    <- settled(shutdowns(x))(_ >= 1)
              statusA <- ffA.providerStatus
              _       <- ZIO.debug(
                s"[D-3] sibling swapped off x ${offB.isRight}, stalled=$stalled, this instance's swap to x " +
                  s"${toX.left.toOption.fold("succeeded")(e => s"failed: $e")}, x shut down ${before}x " +
                  s"before and ${late}x after the release, status $statusA"
              )
            } yield (offB.isRight, stalled, before)
          }
          .timeoutFail(s"siblings did not complete within $TestBound")(TestBound)
        (swappedOff, stalled, before) = result
      } yield assertTrue(swappedOff, stalled, before == 0)
    },
    test("S4, owner's teardown: the API's owner retires a live non-owner, then tears the API down") {
      // Recorded for the non-owner B, whose Begin the run carries: the owner A lives in a scope of its own, whose close
      // retires B (RetireSiblings, B's teardown) and then shuts the API down, b1 with it.
      for {
        b0     <- FaultyProvider.make(Map("flag" -> true), name = "b0")
        b1     <- FaultyProvider.make(Map("flag" -> false), name = "b1")
        a0     <- FaultyProvider.make(Map("flag" -> true), name = "a0")
        result <- TraceRecording
          .recorded("scenario-owner-teardown") { trace =>
            val api = OpenFeatureAPI.createIsolated()
            for {
              ffB     <- onApi(api, trace, b0, "B", owns = false)
              _       <- ZIO.foreachDiscard(trace)(_.begin(b0))
              swapped <- ffB.setProvider(b1).either
              oldShut <- settled(shutdowns(b0))(_ >= 1)
              _       <- ZIO.scoped(onApi(api, trace, a0, "A", owns = true).unit)
              statusB <- ffB.providerStatus
              shutB1  <- shutdowns(b1)
              again   <- ffB.setProvider(b0).either
              _       <- ZIO.foreachDiscard(trace)(t =>
                ZIO.when(again.isLeft)(t.environment("SwapRefusedClosed", provider = Some(b0)))
              )
              _ <- ZIO.debug(
                s"[S4t] B swapped ${swapped.isRight}, b0 shut down ${oldShut}x; after the owner's close B is " +
                  s"$statusB, b1 shut down ${shutB1}x, B's next swap ${again.left.toOption
                      .fold("succeeded")(e => s"refused: $e")}"
              )
            } yield (swapped.isRight, oldShut, statusB, shutB1, again.isLeft)
          }
          .timeoutFail(s"owner-teardown did not complete within $TestBound")(TestBound)
        (swapped, oldShut, statusB, shutB1, refused) = result
      } yield assertTrue(swapped, oldShut == 1, statusB == ProviderStatus.NotReady, shutB1 == 1, refused)
    },
    test(
      "S5: swapping off a provider whose SDK shutdown a sibling's timed-out swap queued is refused before it starts"
    ) {
      // The route to SwapRollbackRefused through ShutdownQueued (runSwap's ApiInstances.shutdownQueued check): two
      // instances that do not own their API share `shared` in two slots, and B's swap off it times out with the
      // incoming initialize() still running, so the SDK's shutdown of `shared` stays queued (B's record keeps the
      // replacement). A swap of A off `shared` would fail and roll back to it, but the library refuses the swap itself
      // before it starts (ShutdownQueued, no SwapStart), so the rollback's registration is never refused for this
      // reason. Recorded for A.
      for {
        shared  <- FaultyProvider.make(Map("flag" -> true), name = "shared")
        hanging <- FaultyProvider.make(Map("flag" -> false), name = "hanging")
        failing <- FaultyProvider.make(Map("flag" -> false), name = "failing")
        _       <- hanging.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        _       <- failing.script(Op.Initialize, Fault.Throw(new RuntimeException("failing: cannot start")))
        result  <- TraceRecording
          .recorded("scenario-swap-off-queued") { trace =>
            val api       = OpenFeatureAPI.createIsolated()
            val deadlineB = new ScriptedInitDeadline
            for {
              // The host's API shutdown, last; before it, the hanging initialize() is let go.
              _   <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
              _   <- ZIO.addFinalizer(hanging.release)
              ffB <- onApi(api, trace, shared, "B", owns = false, deadlineB)
              out <- ZIO.scoped {
                for {
                  ffA      <- onApi(api, trace, shared, "A", owns = false)
                  _        <- ZIO.foreachDiscard(trace)(_.begin(shared))
                  swapB    <- ffB.setProvider(hanging).either.fork
                  _        <- hanging.awaitEntered(Op.Initialize)
                  fired    <- fireWhenArmed(deadlineB, hanging)
                  timedOut <- swapB.join
                  swapA    <- ffA.setProvider(failing).either
                  statusA  <- ffA.providerStatus
                  inits    <- failing.calls(Op.Initialize).map(_.size)
                  _        <- ZIO.debug(
                    s"[S5] B's swap timed out=$fired (${timedOut.isLeft}), A's swap " +
                      s"${swapA.left.toOption.fold("succeeded")(e => s"failed: $e")}, A is $statusA, " +
                      s"failing initialized ${inits}x"
                  )
                } yield (fired, timedOut.isLeft, shutdownQueued(swapA), statusA, inits)
              }
            } yield out
          }
          .timeoutFail(s"swap-off-queued did not complete within $TestBound")(TestBound)
        (fired, timedOut, queued, statusA, inits) = result
      } yield assertTrue(fired, timedOut, queued, statusA == ProviderStatus.Ready, inits == 0)
    },
    test("E: evaluations gated by readiness: answered, refused during a swap, refused once a swap moved past them") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        third    <- FaultyProvider.make(Map("flag" -> true), name = "third")
        _        <- incoming.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("eval-gating") { (trace, probe, deadline) =>
          for {
            slot <- FiberRef.make(0)
            evals = new EvalRecorder(trace, slot)
            ff <- build(previous, trace, probe, deadline, evaluationProbe = evals)
            _  <- ZIO.succeed(evals.instance.set(ff))
            _  <- ZIO.addFinalizer(incoming.release *> ZIO.succeed(evals.releaseGate()))
            // 1: no swap: checked, called, answered by the bound provider.
            e1 <- evals.evaluate(1, ff)
            // 2: while a swap waits for the incoming provider's initialize(): refused at the status check.
            swap  <- ff.setProvider(incoming).either.fork
            _     <- incoming.awaitEntered(Op.Initialize)
            e2    <- evals.evaluate(2, ff)
            _     <- incoming.release
            first <- swap.join
            // 3: held after its generation read while a whole swap runs: checked, called, refused at the re-check.
            _      <- ZIO.succeed(evals.holdAtGate(3))
            e3f    <- evals.evaluate(3, ff).fork
            held   <- await(evals.gateHeld)
            second <- ff.setProvider(third).either
            _      <- ZIO.succeed(evals.releaseGate())
            e3     <- e3f.join
            _      <- ZIO.debug(s"[E] e1=$e1 e2=$e2 swap ${first.isRight} held=$held swap ${second.isRight} e3=$e3")
          } yield (e1, e2, first.isRight, held, second.isRight, e3)
        }
        (e1, e2, first, held, second, e3) = result
      } yield assertTrue(e1 == Right(true), notReady(e2), first, held, second, notReady(e3))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
}
