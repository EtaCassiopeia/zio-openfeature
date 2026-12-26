package zio.openfeature.extras

import zio.openfeature.internal.{OrderedEmitter, ProviderEvaluations}
import zio.openfeature.{FeatureFlags, FeatureFlagsAdmin, ProviderEventType, ProviderStatus}

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  ImmutableContext,
  Metadata,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError
import dev.openfeature.sdk.internal.TriConsumer
import zio._
import zio.test._
import java.lang.management.ManagementFactory
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

// The status a CircuitBreakerProvider reports must follow its circuit: whatever it emits last describes the circuit as
// it is, even when an emission decided earlier reaches the wrapper's lane after one decided later. Each test parks the
// first emission at the lane, runs the later one on a thread of its own, and checks that it waits before deciding.
object BreakerEmissionOrderSpec extends ZIOSpecDefault {

  final private class Delegate extends EventProvider {
    val failing = new AtomicBoolean(false)
    // Returns an evaluation with an error code instead of throwing.
    val returnsError = new AtomicBoolean(false)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "delegate" }
    override def initialize(ctx: OFEvaluationContext): Unit = ()

    override def getBooleanEvaluation(
      k: String,
      d: java.lang.Boolean,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] =
      if (failing.get()) throw new GeneralError("connection reset")
      else if (returnsError.get())
        ProviderEvaluations.error[java.lang.Boolean](d, dev.openfeature.sdk.ErrorCode.GENERAL, "backend error")
      else ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(
      k: String,
      d: java.lang.Integer,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Integer] = ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(
      k: String,
      d: java.lang.Double,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Double] = ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of(d, "STATIC")

    private def details(message: String) = ProviderEventDetails.builder().message(message).build()

    def ready(): dev.openfeature.sdk.Awaitable = emitProviderReady(details("reconnected"))

    /** Runs the callback the wrapper attached on the calling thread, as the SDK's emitter thread runs it. */
    def errorOnThisThread(): Unit = {
      val field = classOf[EventProvider].getDeclaredField("attachment")
      field.setAccessible(true)
      val attachment = field.get(this).asInstanceOf[AtomicReference[AnyRef]].get()
      val onEmit     = attachment.getClass.getDeclaredField("onEmit")
      onEmit.setAccessible(true)
      onEmit
        .get(attachment)
        .asInstanceOf[TriConsumer[EventProvider, OFProviderEvent, ProviderEventDetails]]
        .accept(this, OFProviderEvent.PROVIDER_ERROR, details("health check failed"))
    }

    def marker(): Task[Unit] =
      ZIO.attemptBlocking(emitProviderConfigurationChanged(details("marker")).await())
  }

  private class ManualTicker extends Ticker {
    private val now                = new AtomicReference[Long](0L)
    def advance(d: Duration): Unit = { now.updateAndGet(_ + d.toNanos); () }
    override def nanos(): Long     = now.get()
  }

  private val ctx = new ImmutableContext()

  // One failure opens the circuit.
  private val config = CircuitBreakerProviderConfig.default.withFailureThreshold(1)

  /** The wrapper's ordered lane. Its monitor is the one lock every emission takes on its way in. */
  private def laneOf(cb: CircuitBreakerProvider): AnyRef = {
    val field = classOf[CircuitBreakerProvider].getDeclaredFields
      .find(_.getType == classOf[OrderedEmitter])
      .getOrElse(throw new AssertionError("no lane on CircuitBreakerProvider"))
    field.setAccessible(true)
    field.get(cb)
  }

  private def someThreadBlockedOn(lock: AnyRef): UIO[Boolean] = {
    val id = java.lang.System.identityHashCode(lock)
    ZIO
      .succeed(
        ManagementFactory.getThreadMXBean
          .dumpAllThreads(false, false)
          .exists(t =>
            t.getThreadState == Thread.State.BLOCKED && Option(t.getLockInfo).exists(_.getIdentityHashCode == id)
          )
      )
      .repeatUntil(identity)
      .timeout(5.seconds)
      .map(_.isDefined)
  }

  /** Holds the lane's monitor on its own thread until `release`: an emission decided elsewhere waits at the lane. */
  final private class LaneHold(lane: AnyRef) {
    private val held   = new CountDownLatch(1)
    private val go     = new CountDownLatch(1)
    private val done   = new CountDownLatch(1)
    private val thread = new Thread(
      () => {
        lane.synchronized {
          held.countDown()
          val _ = go.await(10, TimeUnit.SECONDS)
        }
        done.countDown()
      },
      "lane-hold"
    )
    thread.setDaemon(true)

    def start: Task[Unit]   = ZIO.attemptBlocking { thread.start(); held.await(5, TimeUnit.SECONDS) }.unit
    def release: Task[Unit] = ZIO.attemptBlocking { go.countDown(); done.await(10, TimeUnit.SECONDS) }.unit
  }

  /** The later emission, on a thread of its own; `blocked` once it waits for a monitor. */
  final private class Other(f: => Unit) {
    private val done   = new CountDownLatch(1)
    val thread: Thread = new Thread(
      () => {
        try f
        catch { case _: Throwable => () }
        done.countDown()
      },
      "other"
    )
    thread.setDaemon(true)
    def start: UIO[Unit]      = ZIO.succeed(thread.start())
    def blocked: UIO[Boolean] =
      ZIO.succeed(thread.getState == Thread.State.BLOCKED).repeatUntil(identity).timeout(5.seconds).map(_.isDefined)
    def join: Task[Unit] = ZIO.attemptBlocking(done.await(10, TimeUnit.SECONDS)).unit
  }

  final private case class Settled(
    status: ProviderStatus,
    awaitReady: ProviderStatus,
    evaluation: Either[String, Boolean]
  )

  /** The SDK runs each event's handlers as separate tasks on an unordered pool, so the marker's handler can run before
    * the status write of an emission accepted ahead of it. Reads the status until it has held for `quiet`; a status
    * that keeps changing fails the test at `limit`.
    */
  private def quiescentStatus(ff: FeatureFlags): Task[ProviderStatus] = {
    val interval                                                      = 20.millis
    val quiet                                                         = 100.millis
    def loop(last: ProviderStatus, since: Long): Task[ProviderStatus] =
      ZIO.sleep(interval) *> ff.providerStatus.zip(Clock.nanoTime).flatMap { case (now, at) =>
        if (now != last) loop(now, at)
        else if (at - since >= quiet.toNanos) ZIO.succeed(now)
        else loop(last, since)
      }
    ff.providerStatus
      .zip(Clock.nanoTime)
      .flatMap { case (first, at) => loop(first, at) }
      .timeoutFail(new AssertionError("the status never settled after the marker"))(5.seconds)
  }

  /** Waits until every emission the lane accepted so far is applied, then reads the instance. */
  private def settle(delegate: Delegate, ff: FeatureFlags, admin: FeatureFlagsAdmin): Task[Settled] =
    for {
      seen   <- Promise.make[Nothing, Unit]
      off    <- admin.on(ProviderEventType.ConfigurationChanged, _ => seen.succeed(()).unit)
      _      <- delegate.marker()
      _      <- seen.await.timeoutFail(new AssertionError("the marker never reached the instance"))(5.seconds)
      _      <- off
      status <- quiescentStatus(ff)
      gate   <- ff.awaitReady(1.second)
      eval   <- ff.boolean("flag", default = false).mapError(_.toString).either
    } yield Settled(status, gate, eval)

  private def rejected(e: Either[String, Boolean]): Boolean = e.fold(_.contains("Circuit breaker rejected"), _ => false)

  final private case class Race(parked: Boolean, blocked: Boolean, before: CircuitState, circuit: CircuitState)

  /** Parks `first` at the lane, then runs `later` on its own thread until it blocks, reads the circuit, and lets both
    * go. `first` returns what to await for it to be done.
    */
  private def race(cb: CircuitBreakerProvider)(first: Task[Task[Unit]])(later: => Unit): Task[Race] = {
    val hold = new LaneHold(laneOf(cb))
    for {
      _      <- hold.start
      done   <- first
      parked <- someThreadBlockedOn(laneOf(cb))
      other = new Other(later)
      _       <- other.start
      blocked <- other.blocked
      before  <- ZIO.succeed(cb.breaker.currentState)
      _       <- hold.release
      _       <- other.join
      _       <- done
      circuit <- ZIO.succeed(cb.breaker.currentState)
    } yield Race(parked, blocked, before, circuit)
  }

  private def readyAt(delegate: Delegate): Task[Task[Unit]] =
    ZIO.succeed(delegate.ready()).map(a => ZIO.attemptBlocking(a.await()))

  def spec = suite("BreakerEmissionOrderSpec")(
    test("a delegate READY decided on a closed circuit does not override the STALE of a failure that opened it") {
      val delegate = new Delegate
      val cb       = CircuitBreakerProvider(delegate, config)
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(cb).build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          r <- race(cb)(readyAt(delegate)) {
            delegate.failing.set(true)
            val _ = scala.util.Try(cb.getBooleanEvaluation("flag", false, ctx))
          }
          s <- settle(delegate, ff, admin)
        } yield assertTrue(
          r.parked,
          r.blocked,
          r.before == CircuitState.Closed,
          r.circuit.isInstanceOf[CircuitState.Open]
        ) &&
          assertTrue(rejected(s.evaluation), s.status == ProviderStatus.Stale, s.awaitReady == ProviderStatus.Stale)
      }
    },
    test("a delegate READY decided before a returned error opened the circuit does not override its STALE") {
      val delegate = new Delegate
      val cb       = CircuitBreakerProvider(delegate, config)
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(cb).build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          r <- race(cb)(readyAt(delegate)) {
            delegate.returnsError.set(true)
            val _ = scala.util.Try(cb.getBooleanEvaluation("flag", false, ctx))
          }
          _ <- ZIO.succeed(delegate.returnsError.set(false))
          s <- settle(delegate, ff, admin)
        } yield assertTrue(
          r.parked,
          r.blocked,
          r.before == CircuitState.Closed,
          r.circuit.isInstanceOf[CircuitState.Open]
        ) &&
          assertTrue(s.status == ProviderStatus.Stale)
      }
    },
    test("a delegate READY decided before its ERROR does not leave the status Ready over the open circuit") {
      val delegate = new Delegate
      val cb       = CircuitBreakerProvider(delegate, config)
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(cb).build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          r <- race(cb)(readyAt(delegate))(delegate.errorOnThisThread())
          s <- settle(delegate, ff, admin)
        } yield assertTrue(
          r.parked,
          r.blocked,
          r.before == CircuitState.Closed,
          r.circuit.isInstanceOf[CircuitState.Open]
        ) &&
          assertTrue(rejected(s.evaluation), s.status == ProviderStatus.Error)
      }
    },
    test("a delegate ERROR racing the half-open probe's READY does not leave the status Ready over the open circuit") {
      val delegate = new Delegate
      val ticker   = new ManualTicker
      val cb       = CircuitBreakerProvider(delegate, config, ticker)
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(cb).build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          // A failure opens the circuit; once resetTimeout has passed the next call is the probe.
          _     <- ZIO.succeed(delegate.failing.set(true))
          _     <- ff.boolean("flag", default = false).either
          _     <- settle(delegate, ff, admin)
          _     <- ZIO.succeed { delegate.failing.set(false); ticker.advance(config.resetTimeout + 1.second) }
          probe <- Promise.make[Nothing, Either[Any, Boolean]]
          r     <- race(cb)(
            // The probe succeeds and closes the circuit; its READY waits at the lane.
            ff.boolean("flag", default = false).either.flatMap(probe.succeed).fork.as(probe.await.unit)
          )(delegate.errorOnThisThread())
          probed <- probe.await
          s      <- settle(delegate, ff, admin)
        } yield assertTrue(r.parked, r.blocked, r.before == CircuitState.Closed, probed == Right(true)) &&
          assertTrue(
            r.circuit.isInstanceOf[CircuitState.Open],
            rejected(s.evaluation),
            s.status == ProviderStatus.Error
          )
      }
    },
    test("a delegate ERROR parked at the lane and a probe that succeeds leave the status agreeing with the circuit") {
      val delegate = new Delegate
      val ticker   = new ManualTicker
      val cb       = CircuitBreakerProvider(delegate, config, ticker)
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(cb).build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          _ <- ZIO.succeed(delegate.failing.set(true))
          _ <- ff.boolean("flag", default = false).either
          _ <- settle(delegate, ff, admin)
          _ <- ZIO.succeed { delegate.failing.set(false); ticker.advance(config.resetTimeout + 1.second) }
          r <- race(cb)(
            ZIO
              .attemptBlocking(new Thread(() => delegate.errorOnThisThread(), "delegate-error"))
              .tap(t => ZIO.succeed(t.start()))
              .map(t => ZIO.attemptBlocking(t.join(10000)))
          ) {
            val _ = scala.util.Try(cb.getBooleanEvaluation("flag", false, ctx))
          }
          s <- settle(delegate, ff, admin)
        } yield assertTrue(
          r.parked,
          r.blocked, // The probe took its permit (half-open) but waits before recording its success.
          r.before != CircuitState.Closed
        ) &&
          assertTrue(
            (r.circuit == CircuitState.Closed && s.status == ProviderStatus.Ready) ||
              (r.circuit.isInstanceOf[CircuitState.Open] && s.status == ProviderStatus.Error)
          )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
