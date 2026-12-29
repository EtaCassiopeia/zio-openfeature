package zio.openfeature.testkit

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.test._
import zio.openfeature._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ManagedProvider, ProviderRegistration}
import zio.openfeature.internal.LifecycleProbe.Point
import dev.openfeature.sdk.{EvaluationContext, FeatureProvider, Metadata, OpenFeatureAPI, ProviderEvaluation, Value}

/** Recorded runs of the lifecycle model's optional branches (formal/lifecycle, `Branches`): the SDK's queued shutdown
  * of a provider arriving late, the orphan watcher's own wait elapsing, a rollback whose own wait times out or whose
  * registration is refused before it binds, a hung `shutdown()` that returns late, a sibling instance's swap leaving
  * the SDK's shutdown of a provider queued, the API's owner retiring this instance and tearing the API down, and a
  * synchronous build retired while it waits. Each test records one run (`ZOF_TRACE=1`) of an instance built through
  * `FeatureFlagsFactories`, asserts what the library does on that branch, and leaves its order to
  * `formal/lifecycle/validate.py`. Timeouts are scripted (`ScriptedInitDeadline`) or held at probe points; the only
  * real waits are the library's own bounded wait for the SDK's shutdown (three seconds, a JDK timer the test clock
  * cannot move). A `setProvider` the test sees refused is recorded once it has returned (`TraceProbe.environment`), as
  * the check the model makes there.
  */
object LifecycleBranchesSpec extends ZIOSpecDefault {

  // Long: the scripted deadline times the waits out, and the wait for the SDK's READY write after initialize() returns
  // keeps this bound on its own clock.
  private val InitTimeout = 20.seconds
  private val TestBound   = 60.seconds
  private val HoldBound   = 30.seconds

  /** The test's own probe, run after the trace records each point. */
  final private class ScenarioProbe extends LifecycleProbe {
    private val holdNextReturn = new AtomicBoolean(false)
    private val returnRelease  = new CountDownLatch(1)
    val returnHeld             = new CountDownLatch(1)
    private val holdNextStart  = new AtomicBoolean(false)
    private val startRelease   = new CountDownLatch(1)
    val startHeld              = new CountDownLatch(1)
    val dropped                = new CountDownLatch(1)

    /** Hold the next `initialize()` return a wrapper reports (InitReturned), on the SDK's thread: its outcome is
      * complete, and the SDK has neither written READY nor queued the shutdown of the provider it replaced.
      */
    def holdNextInitReturn(): Unit = holdNextReturn.set(true)
    def releaseInitReturn(): Unit  = returnRelease.countDown()

    /** Hold the next swap once it has started, past its admission and before it binds. */
    def holdNextSwapStart(): Unit = holdNextStart.set(true)
    def releaseSwapStart(): Unit  = startRelease.countDown()

    def release(): Unit = { returnRelease.countDown(); startRelease.countDown() }

    def at(point: Point): UIO[Unit] = point match {
      case Point.InitReturned if holdNextReturn.compareAndSet(true, false) =>
        ZIO.succeed(returnHeld.countDown()) *>
          ZIO.succeedBlocking(returnRelease.await(HoldBound.toMillis, TimeUnit.MILLISECONDS)).unit
      case _: Point.SwapStart if holdNextStart.compareAndSet(true, false) =>
        ZIO.succeed(startHeld.countDown()) *>
          ZIO.succeedBlocking(startRelease.await(HoldBound.toMillis, TimeUnit.MILLISECONDS)).unit
      case _: Point.OrphanDropped => ZIO.succeed(dropped.countDown())
      case _                      => ZIO.unit
    }
  }

  /** `delegate`, except that once armed, the first `getMetadata()` made on a thread whose stack has `method` of `cls`
    * in it runs `named` first.
    */
  abstract private class NamedIn(delegate: FeatureProvider, cls: String, method: String) extends FeatureProvider {
    private val armed = new AtomicBoolean(false)

    protected def named(): Unit

    def arm(): Unit = armed.set(true)

    private def inFrame: Boolean =
      Thread.currentThread.getStackTrace.exists(f => f.getClassName.startsWith(cls) && f.getMethodName == method)

    override def getMetadata: Metadata = {
      if (armed.get && inFrame && armed.compareAndSet(true, false)) named()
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
    ): ProviderEvaluation[Value] = delegate.getObjectEvaluation(key, defaultValue, ctx)
  }

  /** Parks that `getMetadata()` until released. */
  final private class StallIn(delegate: FeatureProvider, cls: String, method: String)
      extends NamedIn(delegate, cls, method) {
    private val released = new CountDownLatch(1)
    val parked           = new CountDownLatch(1)

    def release(): Unit = released.countDown()

    override protected def named(): Unit = {
      parked.countDown()
      released.await(HoldBound.toMillis, TimeUnit.MILLISECONDS): Unit
    }
  }

  /** Has no name to give when the SDK refuses to attach it a second time (`EventProvider.attach` words the refusal with
    * it): the registration then fails before it binds, with an error that is not reclaimed as a stale attachment.
    */
  final private class NamelessOnReattach(delegate: FeatureProvider)
      extends NamedIn(delegate, "dev.openfeature.sdk.EventProvider", "attach") {
    val asked                            = new CountDownLatch(1)
    override protected def named(): Unit = {
      asked.countDown()
      throw new UnsupportedOperationException("no name")
    }
  }

  /** Parks the SDK while it writes READY for `delegate` (`FeatureProviderStateManager.setState` logs the provider's
    * name after the write): the swap to it settles, and the SDK has not yet queued the shutdown of the provider it
    * replaced.
    */
  private def stallOnReadyWrite(delegate: FeatureProvider) =
    new StallIn(delegate, "dev.openfeature.sdk.FeatureProviderStateManager", "setState")

  /** Parks the build once its provider has initialized, where it reads the provider's final name, before it seeds the
    * status.
    */
  private def stallBeforeSeed(delegate: FeatureProvider) =
    new StallIn(delegate, "zio.openfeature.internal.ProviderNames", "afterInit")

  private def build(
    provider: FeatureProvider,
    probe: LifecycleProbe,
    deadline: ScriptedInitDeadline,
    api: OpenFeatureAPI,
    owns: Boolean,
    tag: String
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlagsFactories.build(
      provider,
      domain = Some(s"lifecycle-branches-$tag-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = owns,
      apiOverride = Some(api),
      initTimeout = InitTimeout,
      probe = probe,
      initDeadline = deadline
    )

  /** The run's one instance, on an API of its own, recording from here on. A non-owner's API is shut down after the
    * instance's scope closes, as a host that owns it would.
    */
  private def single(
    provider: FeatureProvider,
    trace: Option[TraceProbe],
    probe: ScenarioProbe,
    deadline: ScriptedInitDeadline,
    owns: Boolean = true
  ): ZIO[Scope, Throwable, FeatureFlagsLive] = {
    val api = OpenFeatureAPI.createIsolated()
    ZIO.unless(owns)(ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)) *>
      build(provider, TraceProbe.alongside(probe, trace), deadline, api, owns, "single")
        .tap(_ => ZIO.foreachDiscard(trace)(_.begin(provider)))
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

  /** Runs one test in its own scope, recorded as `branches-<name>`. */
  private def scenario[A](name: String)(
    body: (Option[TraceProbe], ScenarioProbe, ScriptedInitDeadline) => ZIO[Scope, Any, A]
  ): ZIO[Any, Any, A] =
    TraceRecording
      .recorded(s"branches-$name") { trace =>
        val probe = new ScenarioProbe
        ZIO.addFinalizer(ZIO.succeed(probe.release())) *> body(trace, probe, new ScriptedInitDeadline)
      }
      .timeoutFail(s"$name did not complete within $TestBound")(TestBound)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.succeedBlocking(latch.await(10, TimeUnit.SECONDS))

  private def shutdowns(p: FaultyProvider[_]): UIO[Int] = p.calls(Op.Shutdown).map(_.size)

  /** A shutdown count once it has reached 1 and held for 300 ms: a second shutdown just after the first is counted. */
  private def shutdownsSettled(p: FaultyProvider[_]): UIO[Int] =
    settled(shutdowns(p))(_ >= 1) *> ZIO.sleep(300.millis) *> shutdowns(p)

  /** Polls `read` until `ok` holds or 5 seconds pass. */
  private def settled[A](read: UIO[A])(ok: A => Boolean): UIO[A] = {
    def loop(left: Int): UIO[A] =
      read.flatMap(a => if (ok(a) || left == 0) ZIO.succeed(a) else ZIO.sleep(50.millis) *> loop(left - 1))
    loop(100)
  }

  /** The SDK no longer owes `p` the shutdown it queued for it. */
  private def notOwed(p: FeatureProvider): UIO[Boolean] =
    settled(ZIO.succeed(!ManagedProvider.existing(p).exists(_.sdkShutDownOwed)))(identity)

  /** Times `provider`'s open registration wait out once the library has armed it. */
  private def fireWhenArmed(deadline: ScriptedInitDeadline, provider: FeatureProvider): UIO[Boolean] = {
    def loop(left: Int): UIO[Boolean] =
      ZIO.succeed(deadline.fire(provider)).flatMap { fired =>
        if (fired || left == 0) ZIO.succeed(fired) else ZIO.sleep(20.millis) *> loop(left - 1)
      }
    loop(500)
  }

  private def cause(result: Either[FeatureFlagError, Unit]): Option[Throwable] = result.left.toOption.collect {
    case FeatureFlagError.ProviderInitializationFailed(e) => e
  }

  private def stillShuttingDown(result: Either[FeatureFlagError, Unit]): Boolean =
    cause(result).exists(e =>
      e.isInstanceOf[IllegalStateException] && Option(e.getMessage).exists(_.contains("is still shutting down"))
    )

  private def shutdownQueued(result: Either[FeatureFlagError, Unit]): Boolean =
    cause(result).exists(_.isInstanceOf[ProviderRegistration.ShutdownQueued])

  /** Why a swap was refused before it changed anything, as the trace records it: a shutdown of the provider still runs
    * or is owed (`StillShuttingDown`), or the SDK queued one another registration decides (`ShutdownQueued`).
    */
  private def queuedRefusal(result: Either[FeatureFlagError, Unit]): Option[String] =
    if (stillShuttingDown(result)) Some("StillShuttingDown")
    else if (shutdownQueued(result)) Some("ShutdownQueued")
    else None

  /** Records a `setProvider(provider)` the test saw refused, as `refusal`. */
  private def refused(trace: Option[TraceProbe], refusal: String, provider: FeatureProvider): UIO[Unit] =
    ZIO.foreachDiscard(trace)(_.environment(s"SwapRefused$refusal", provider = Some(provider)))

  def spec = suite("LifecycleBranchesSpec")(
    test(
      "a swap back while the SDK's queued shutdown of the provider is late is refused, and installs once it has run"
    ) {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        faulty   <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        incoming = stallOnReadyWrite(faulty)
        result <- scenario("sdk-shutdown-late") { (trace, probe, deadline) =>
          for {
            ff      <- single(previous, trace, probe, deadline)
            _       <- ZIO.addFinalizer(ZIO.succeed(incoming.release()))
            _       <- ZIO.succeed(incoming.arm())
            first   <- ff.setProvider(incoming).either
            stalled <- await(incoming.parked)
            // Waits the bounded three seconds for the SDK's shutdown, which it has not queued yet.
            early <- ff.setProvider(previous).either
            _     <- ZIO.when(stillShuttingDown(early))(refused(trace, "StillShuttingDown", previous))
            _     <- ZIO.succeed(incoming.release())
            ran   <- shutdownsSettled(previous)
            _     <- notOwed(previous)
            back  <- ff.setProvider(previous).either
            st    <- ff.providerStatus
          } yield (first.isRight, stalled, stillShuttingDown(early), ran, back.isRight, st)
        }
        (swapped, stalled, refusedEarly, ran, back, status) = result
      } yield assertTrue(swapped, stalled, refusedEarly, ran == 1, back, status == ProviderStatus.Ready)
    },
    test("after the watcher shuts the previous provider down itself, a swap back waits for the SDK's call to it") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("watcher-wait-elapsed") { (trace, probe, deadline) =>
          for {
            ff       <- single(previous, trace, probe, deadline)
            _        <- ZIO.addFinalizer(incoming.release)
            swap     <- ff.setProvider(incoming).either.fork
            _        <- incoming.awaitEntered(Op.Initialize)
            fired    <- fireWhenArmed(deadline, incoming)
            timedOut <- swap.join
            _        <- ZIO.succeed(probe.holdNextInitReturn())
            _        <- incoming.release
            held     <- await(probe.returnHeld)
            // The watcher waits the bounded three seconds for the SDK's shutdown of `previous`, which the held thread
            // has not queued, then shuts it down itself and drops the entry.
            dropped <- await(probe.dropped)
            own     <- shutdowns(previous)
            early   <- ff.setProvider(previous).either
            _       <- ZIO.when(stillShuttingDown(early))(refused(trace, "StillShuttingDown", previous))
            _       <- ZIO.succeed(probe.releaseInitReturn())
            // The SDK's call lands on the cycle the watcher ended: it no longer reaches the provider.
            cleared <- notOwed(previous)
            back    <- ff.setProvider(previous).either
            st      <- ff.providerStatus
          } yield (fired, timedOut.isLeft, held, dropped, own, stillShuttingDown(early), cleared, back.isRight, st)
        }
        (fired, timedOut, held, dropped, own, refusedEarly, cleared, back, status) = result
      } yield assertTrue(
        fired,
        timedOut,
        held,
        dropped,
        own == 1,
        refusedEarly,
        cleared,
        back,
        status == ProviderStatus.Ready
      )
    },
    test("a rollback whose own wait times out leaves the failed provider to the watcher, which settles it") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.Throw(new RuntimeException("incoming: cannot start")))
        // The build's initialize() of `previous` returns; the rollback's hangs until released.
        _      <- previous.script(Op.Initialize, Fault.Succeed, Fault.HangUntilReleased, Fault.Succeed)
        result <- scenario("rollback-timeout") { (trace, probe, deadline) =>
          for {
            ff       <- single(previous, trace, probe, deadline)
            _        <- ZIO.addFinalizer(previous.release)
            swap     <- ff.setProvider(incoming).either.fork
            _        <- previous.awaitEntered(Op.Initialize, 2)
            fired    <- fireWhenArmed(deadline, previous)
            failed   <- swap.join
            status   <- ff.providerStatus
            _        <- previous.release
            resolved <- await(probe.dropped)
            shut     <- shutdownsSettled(incoming)
          } yield (fired, failed.isLeft, status, resolved, shut)
        }
        (fired, failed, status, resolved, shut) = result
      } yield assertTrue(fired, failed, status == ProviderStatus.Error, resolved, shut == 1)
    },
    test("a rollback whose own wait times out on an API the instance does not own leaves it in Error") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- incoming.script(Op.Initialize, Fault.Throw(new RuntimeException("incoming: cannot start")))
        _        <- previous.script(Op.Initialize, Fault.Succeed, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("rollback-timeout-non-owner") { (trace, probe, deadline) =>
          for {
            ff     <- single(previous, trace, probe, deadline, owns = false)
            _      <- ZIO.addFinalizer(previous.release)
            swap   <- ff.setProvider(incoming).either.fork
            _      <- previous.awaitEntered(Op.Initialize, 2)
            fired  <- fireWhenArmed(deadline, previous)
            failed <- swap.join
            status <- ff.providerStatus
            _      <- previous.release
          } yield (fired, failed.isLeft, status)
        }
        (fired, failed, status) = result
      } yield assertTrue(fired, failed, status == ProviderStatus.Error)
    },
    test("a rollback refused before it binds keeps the failed provider installed and shuts the previous one down") {
      for {
        faulty   <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        next     <- FaultyProvider.make(Map("flag" -> true), name = "next")
        _        <- incoming.script(Op.Initialize, Fault.Throw(new RuntimeException("incoming: cannot start")))
        previous = new NamelessOnReattach(faulty)
        result <- scenario("rollback-refused") { (trace, probe, deadline) =>
          for {
            ff     <- single(previous, trace, probe, deadline)
            _      <- ZIO.succeed(previous.arm())
            failed <- ff.setProvider(incoming).either
            asked  <- await(previous.asked)
            status <- ff.providerStatus
            bound = ff.lifecycleSnapshot.installed eq ff.sdkBound
            shut  <- shutdownsSettled(faulty)
            inits <- faulty.calls(Op.Initialize).map(_.size)
            kept  <- shutdowns(incoming)
            later <- ff.setProvider(next).either
            st    <- ff.providerStatus
          } yield (failed.isLeft, asked, status, bound, shut, inits, kept, later.isRight, st)
        }
        (failed, asked, status, bound, shut, inits, kept, later, after) = result
        // Labelled as the simulation names its checks: `formal/lifecycle/codemutants.py` looks for it.
      } yield (assertTrue(bound) ?? "model invariant: InstalledIsBound") && assertTrue(
        failed,
        asked,
        status == ProviderStatus.Error,
        shut == 1,
        inits == 1,
        kept == 0,
        later,
        after == ProviderStatus.Ready
      )
    },
    test("a swap back while the SDK's shutdown() of the provider hangs is refused, and installs once it returns") {
      for {
        previous <- FaultyProvider.make(Map("flag" -> true), name = "previous")
        incoming <- FaultyProvider.make(Map("flag" -> false), name = "incoming")
        _        <- previous.script(Op.Shutdown, Fault.HangUntilReleased, Fault.Succeed)
        result   <- scenario("shutdown-returns-late") { (trace, probe, deadline) =>
          for {
            ff    <- single(previous, trace, probe, deadline)
            _     <- ZIO.addFinalizer(previous.release)
            first <- ff.setProvider(incoming).either
            _     <- previous.awaitEntered(Op.Shutdown)
            early <- ff.setProvider(previous).either
            _     <- ZIO.when(stillShuttingDown(early))(refused(trace, "StillShuttingDown", previous))
            _     <- previous.release
            ran   <- shutdownsSettled(previous)
            back  <- ff.setProvider(previous).either
            st    <- ff.providerStatus
          } yield (first.isRight, stillShuttingDown(early), ran, back.isRight, st)
        }
        (swapped, refusedEarly, ran, back, status) = result
      } yield assertTrue(swapped, refusedEarly, ran == 1, back, status == ProviderStatus.Ready)
    },
    test("a swap to a provider a sibling's ended swap left queued is refused before it starts") {
      for {
        a0     <- FaultyProvider.make(Map("flag" -> false), name = "a0")
        x      <- FaultyProvider.make(Map("flag" -> true), name = "x")
        faulty <- FaultyProvider.make(Map("flag" -> false), name = "b1")
        b1 = stallOnReadyWrite(faulty)
        result <- scenario("sibling-queued-at-start") { (trace, _, _) =>
          val api = OpenFeatureAPI.createIsolated()
          for {
            ffA     <- build(a0, tagged(trace, "A", LifecycleProbe.none), new ScriptedInitDeadline, api, true, "A")
            ffB     <- build(x, tagged(trace, "B", LifecycleProbe.none), new ScriptedInitDeadline, api, false, "B")
            _       <- ZIO.foreachDiscard(trace)(_.begin(a0))
            _       <- ZIO.addFinalizer(ZIO.succeed(b1.release()))
            _       <- ZIO.succeed(b1.arm())
            offB    <- ffB.setProvider(b1).either
            stalled <- await(b1.parked)
            // Waits the bounded three seconds for the shutdown the SDK owes x, then refuses.
            toX <- ffA.setProvider(x).either
            _   <- ZIO.foreachDiscard(queuedRefusal(toX))(refused(trace, _, x))
            _   <- ZIO.succeed(b1.release())
            ran <- shutdownsSettled(x)
            st  <- ffA.providerStatus
          } yield (offB.isRight, stalled, queuedRefusal(toX).isDefined, ran, st)
        }
        (offB, stalled, queued, ran, status) = result
      } yield assertTrue(offB, stalled, queued, ran == 1, status == ProviderStatus.Ready)
    },
    test(
      "a swap that started while a sibling still held its provider is refused at the bind once that sibling moved off"
    ) {
      for {
        a0     <- FaultyProvider.make(Map("flag" -> false), name = "a0")
        x      <- FaultyProvider.make(Map("flag" -> true), name = "x")
        faulty <- FaultyProvider.make(Map("flag" -> false), name = "b1")
        b1 = stallOnReadyWrite(faulty)
        result <- scenario("sibling-queued-at-bind") { (trace, probe, _) =>
          val api = OpenFeatureAPI.createIsolated()
          for {
            ffA <- build(a0, tagged(trace, "A", probe), new ScriptedInitDeadline, api, true, "A")
            ffB <- build(x, tagged(trace, "B", LifecycleProbe.none), new ScriptedInitDeadline, api, false, "B")
            _   <- ZIO.foreachDiscard(trace)(_.begin(a0))
            _   <- ZIO.addFinalizer(ZIO.succeed(b1.release()))
            _   <- ZIO.succeed(probe.holdNextSwapStart())
            toX <- ffA.setProvider(x).either.fork
            // A's swap to x passed its admission while B's slot holds x, and waits before its bind.
            started <- await(probe.startHeld)
            _       <- ZIO.succeed(b1.arm())
            offB    <- ffB.setProvider(b1).either
            stalled <- await(b1.parked)
            _       <- ZIO.succeed(probe.releaseSwapStart())
            result  <- toX.join
            _       <- ZIO.succeed(b1.release())
            ran     <- shutdownsSettled(x)
            st      <- ffA.providerStatus
          } yield (started, offB.isRight, stalled, shutdownQueued(result), ran, st)
        }
        (started, offB, stalled, queued, ran, status) = result
      } yield assertTrue(started, offB, stalled, queued, ran == 1, status == ProviderStatus.Ready)
    },
    test("the API's owner retires a live non-owner and tears the API down; its next setProvider is refused") {
      for {
        b0     <- FaultyProvider.make(Map("flag" -> true), name = "b0")
        b1     <- FaultyProvider.make(Map("flag" -> false), name = "b1")
        a0     <- FaultyProvider.make(Map("flag" -> true), name = "a0")
        result <- scenario("owner-tears-down") { (trace, _, _) =>
          val api = OpenFeatureAPI.createIsolated()
          for {
            ffB     <- build(b0, tagged(trace, "B", LifecycleProbe.none), new ScriptedInitDeadline, api, false, "B")
            _       <- ZIO.foreachDiscard(trace)(_.begin(b0))
            swapped <- ffB.setProvider(b1).either
            oldShut <- shutdownsSettled(b0)
            _       <- ZIO.scoped(
              build(a0, tagged(trace, "A", LifecycleProbe.none), new ScriptedInitDeadline, api, true, "A")
            )
            st     <- ffB.providerStatus
            shutB1 <- shutdownsSettled(b1)
            again  <- ffB.setProvider(b0).either
            closed = again == Left(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady))
            _ <- ZIO.when(closed)(refused(trace, "Closed", b0))
          } yield (swapped.isRight, oldShut, st, shutB1, closed)
        }
        (swapped, oldShut, status, shutB1, closed) = result
      } yield assertTrue(swapped, oldShut == 1, status == ProviderStatus.NotReady, shutB1 == 1, closed)
    },
    test("a non-owner whose synchronous build the owner retires before it seeds ends NotReady") {
      for {
        a0     <- FaultyProvider.make(Map("flag" -> true), name = "a0")
        faulty <- FaultyProvider.make(Map("flag" -> true), name = "b0")
        b0 = stallBeforeSeed(faulty)
        result <- scenario("build-retired-before-seed") { (trace, _, _) =>
          val api = OpenFeatureAPI.createIsolated()
          for {
            owner <- Scope.make
            _     <- ZIO.addFinalizer(owner.close(Exit.unit))
            _     <- owner.extend(
              build(a0, tagged(trace, "A", LifecycleProbe.none), new ScriptedInitDeadline, api, true, "A")
            )
            _      <- ZIO.addFinalizer(ZIO.succeed(b0.release()))
            _      <- ZIO.succeed(b0.arm())
            _      <- ZIO.foreachDiscard(trace)(_.beginBuilding(b0))
            ffB    <- build(b0, tagged(trace, "B", LifecycleProbe.none), new ScriptedInitDeadline, api, false, "B").fork
            parked <- await(b0.parked)
            // The owner retires B, whose provider has initialized, and tears the API down; then B's build goes on.
            _     <- owner.close(Exit.unit)
            _     <- ZIO.succeed(b0.release())
            built <- ffB.join
            st    <- built.providerStatus
            _     <- ZIO.foreachDiscard(trace)(_.buildReturned(st))
            shut  <- shutdowns(faulty)
          } yield (parked, st, shut)
        }
        (parked, status, shut) = result
      } yield assertTrue(parked, status == ProviderStatus.NotReady, shut == 1)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(5.minutes)
}
