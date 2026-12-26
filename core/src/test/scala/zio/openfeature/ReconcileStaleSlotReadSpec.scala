package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderEventDetails,
  ProviderState,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import zio._
import zio.stream.SubscriptionRef
import zio.test._
import zio.openfeature.internal.{LifecycleProbe, ProviderEvaluations}

/** The re-read of the SDK slot that ends every `setProvider` (success, timeout, rollback) must not apply a state older
  * than an event the bridge has already applied: once nothing is in flight, the status follows the slot.
  */
object ReconcileStaleSlotReadSpec extends ZIOSpecDefault {

  import LifecycleProbe.Point

  /** Reports on cue. `initialize()` can wait for a gate and then fail. */
  final class Cue(name: String, gate: Option[CountDownLatch] = None, failure: Option[String] = None)
      extends EventProvider {
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      gate.foreach(_.await(10, TimeUnit.SECONDS))
      failure.foreach(msg => throw new GeneralError(msg))
    }
    override def shutdown(): Unit = ()

    def reportError(): Unit = emitProviderError(ProviderEventDetails.builder().message(s"$name: lost").build()).await()

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** One stop, taken by the first matching hit once armed. */
  final class Stop(
    matches: (Point, Boolean) => Boolean,
    reached: Promise[Nothing, Unit],
    gate: Promise[Nothing, Unit]
  ) {
    private val armed = new AtomicBoolean(false)
    private val used  = new AtomicBoolean(false)

    def arm: UIO[Unit]                                     = ZIO.succeed(armed.set(true))
    def take(p: Point, onReconcileFiber: Boolean): Boolean =
      armed.get() && matches(p, onReconcileFiber) && used.compareAndSet(false, true)
    def park: UIO[Unit]         = reached.succeed(()) *> gate.await
    def awaitReached: UIO[Unit] = reached.await
    def release: UIO[Unit]      = gate.succeed(()).unit
  }

  object Stop {
    def at(point: Point): UIO[Stop] = make((p, _) => p == point)

    /** The reconcile's apply: the first signal applied on the swap's fiber once it has reached `SwapReconcile`. */
    val reconcileApply: UIO[Stop] = make {
      case (_: Point.ApplySignal, true) => true
      case _                            => false
    }

    private def make(matches: (Point, Boolean) => Boolean): UIO[Stop] =
      Promise.make[Nothing, Unit].zipWith(Promise.make[Nothing, Unit])(new Stop(matches, _, _))
  }

  /** Stops at the stops; tells the reconcile's own signal from the bridge's by the fiber that reached `SwapReconcile`.
    */
  final class Stops(stops: List[Stop]) extends LifecycleProbe {
    private val reconcileFiber = new AtomicReference[Option[FiberId]](None)

    def at(p: Point): UIO[Unit] =
      ZIO.fiberIdWith { fid =>
        ZIO
          .succeed {
            if (p == Point.SwapReconcile) reconcileFiber.set(Some(fid))
            val onReconcileFiber = reconcileFiber.get().contains(fid)
            stops.find(_.take(p, onReconcileFiber))
          }
          .flatMap(ZIO.foreachDiscard(_)(_.park))
      }
  }

  /** The instance's events as a subscriber sees them: each is published after the bridge's status step for it. */
  final class Seen(ref: SubscriptionRef[Chunk[(String, ProviderEventType)]]) {
    def count(provider: String, kind: ProviderEventType): UIO[Int] =
      ref.get.map(_.count(_ == ((provider, kind))))
    def awaitCount(provider: String, kind: ProviderEventType, n: Int): UIO[Unit] =
      ref.changes.filter(_.count(_ == ((provider, kind))) >= n).runHead.timeout(10.seconds).unit
  }

  private def subscribe(ff: FeatureFlags): ZIO[Scope, Nothing, Seen] =
    for {
      ref    <- SubscriptionRef.make(Chunk.empty[(String, ProviderEventType)])
      stream <- ff.subscribeEvents
      _      <- stream.foreach(e => ref.update(_ :+ ((e.metadata.name, e.eventType)))).forkScoped
    } yield new Seen(ref)

  private val Domain = "reconcile"

  private def blocking(f: => Unit): UIO[Unit] = ZIO.attemptBlocking(f).orDie

  private def statusAndSlot(ff: FeatureFlags, api: OpenFeatureAPI): UIO[(ProviderStatus, ProviderState)] =
    ff.providerStatus.zip(ZIO.succeed(api.getClient(Domain).getProviderState))

  private def slotBecomes(api: OpenFeatureAPI, state: ProviderState): UIO[Unit] =
    ZIO.succeed(api.getClient(Domain).getProviderState).repeatUntil(_ == state).timeout(10.seconds).unit

  private def build(api: OpenFeatureAPI, x: Cue, probe: Stops, initTimeout: Duration = 10.seconds) =
    SharedApiFixtures.probedBuild(api, x, Domain, probe, owns = true, initTimeout = initTimeout)

  def spec = suite("ReconcileStaleSlotReadSpec")(
    test("a READY the bridge applied after the reconcile read ERROR leaves the instance Ready") {
      val api = OpenFeatureAPI.createIsolated()
      val y   = new Cue("y")
      ZIO.scoped {
        for {
          initReturned <- Stop.at(Point.InitReturned)
          gateDown     <- Stop.at(Point.GateDown)
          apply        <- Stop.reconcileApply
          stops = List(initReturned, gateDown, apply)
          _    <- ZIO.addFinalizer(ZIO.foreachDiscard(stops)(_.release))
          ff   <- build(api, new Cue("x"), new Stops(stops))
          seen <- subscribe(ff)
          _    <- initReturned.arm *> gateDown.arm
          swap <- ff.setProvider(y).either.fork
          // y's initialize() has returned; the SDK has not yet marked it READY. y reports an error meanwhile.
          _ <- initReturned.awaitReached
          _ <- blocking(y.reportError())
          _ <- seen.awaitCount("y", ProviderEventType.Error, 1)
          // The swap settles on that error; the reconcile reads ERROR and stops before applying it.
          _ <- gateDown.awaitReached
          _ <- apply.arm *> gateDown.release
          _ <- apply.awaitReached
          // The SDK marks y READY and the bridge applies it.
          readies <- seen.count("y", ProviderEventType.Ready)
          _       <- initReturned.release
          _       <- seen.awaitCount("y", ProviderEventType.Ready, readies + 1)
          _       <- apply.release
          result  <- swap.join
          end     <- statusAndSlot(ff, api)
        } yield assertTrue(result.isRight, end == ((ProviderStatus.Ready, ProviderState.READY)))
      }
    },
    test("an ERROR the bridge applied after a successful swap's reconcile read READY leaves the instance Error") {
      val api = OpenFeatureAPI.createIsolated()
      val y   = new Cue("y")
      ZIO.scoped {
        for {
          gateDown <- Stop.at(Point.GateDown)
          apply    <- Stop.reconcileApply
          stops = List(gateDown, apply)
          _    <- ZIO.addFinalizer(ZIO.foreachDiscard(stops)(_.release))
          ff   <- build(api, new Cue("x"), new Stops(stops))
          seen <- subscribe(ff)
          _    <- gateDown.arm
          swap <- ff.setProvider(y).either.fork
          _    <- gateDown.awaitReached
          _    <- apply.arm *> gateDown.release
          // The reconcile has read READY and stops before applying it; y then reports an error.
          _      <- apply.awaitReached
          _      <- blocking(y.reportError())
          _      <- seen.awaitCount("y", ProviderEventType.Error, 1)
          _      <- apply.release
          result <- swap.join
          end    <- statusAndSlot(ff, api)
        } yield assertTrue(result.isRight, end == ((ProviderStatus.Error, ProviderState.ERROR)))
      }
    },
    test(
      "an ERROR the bridge applied after a timed-out swap's reconcile read the late READY leaves the instance Error"
    ) {
      val api  = OpenFeatureAPI.createIsolated()
      val gate = new CountDownLatch(1)
      val y    = new Cue("y", gate = Some(gate))
      ZIO.scoped {
        for {
          timedOut <- Stop.at(Point.SwapTimeout)
          apply    <- Stop.reconcileApply
          stops = List(timedOut, apply)
          _    <- ZIO.addFinalizer(ZIO.foreachDiscard(stops)(_.release) *> ZIO.succeed(gate.countDown()))
          ff   <- build(api, new Cue("x"), new Stops(stops), initTimeout = 1.second)
          seen <- subscribe(ff)
          _    <- timedOut.arm
          swap <- ff.setProvider(y).either.fork
          // The init timeout has fired; y's initialize() returns late and the SDK marks it READY.
          _      <- timedOut.awaitReached
          _      <- ZIO.succeed(gate.countDown())
          _      <- seen.awaitCount("y", ProviderEventType.Ready, 1)
          _      <- apply.arm *> timedOut.release
          _      <- apply.awaitReached
          _      <- blocking(y.reportError())
          _      <- seen.awaitCount("y", ProviderEventType.Error, 1)
          _      <- apply.release
          result <- swap.join
          end    <- statusAndSlot(ff, api)
        } yield assertTrue(result.isLeft, end == ((ProviderStatus.Error, ProviderState.ERROR)))
      }
    },
    test("an ERROR the bridge applied after a rollback's reconcile read READY leaves the instance Error") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = new Cue("x")
      ZIO.scoped {
        for {
          gateDown <- Stop.at(Point.GateDown)
          apply    <- Stop.reconcileApply
          stops = List(gateDown, apply)
          _    <- ZIO.addFinalizer(ZIO.foreachDiscard(stops)(_.release))
          ff   <- build(api, x, new Stops(stops))
          seen <- subscribe(ff)
          _    <- gateDown.arm
          swap <- ff.setProvider(new Cue("y", failure = Some("y: cannot start"))).either.fork
          // y fails; the swap rolls back to x, which initializes again.
          _      <- gateDown.awaitReached
          _      <- slotBecomes(api, ProviderState.READY)
          _      <- apply.arm *> gateDown.release
          _      <- apply.awaitReached
          _      <- blocking(x.reportError())
          _      <- seen.awaitCount("x", ProviderEventType.Error, 1)
          _      <- apply.release
          result <- swap.join
          end    <- statusAndSlot(ff, api)
        } yield assertTrue(result.isLeft, end == ((ProviderStatus.Error, ProviderState.ERROR)))
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
