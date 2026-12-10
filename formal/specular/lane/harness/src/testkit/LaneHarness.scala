package zio.openfeature.testkit

import java.util.UUID
import java.util.concurrent.{
  CompletableFuture,
  ConcurrentHashMap,
  CopyOnWriteArrayList,
  CountDownLatch,
  TimeUnit,
  TimeoutException
}
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters._

import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EventDetails,
  EventProvider,
  FeatureProvider,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails
}
import zio._
import zio.openfeature.{FeatureFlagsLive, ProviderStatus}
import zio.openfeature.internal.{FeatureFlagsFactories, InitDeadline, LifecycleProbe, ManagedProvider}
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.internal.ProviderStatusMachine.Signal

/** The lane harness (formal/specular lane model, Phase 2.5): what the lane scenarios share.
  *
  * A run records, into one `TraceProbe` sequence, the library's existing `LifecycleProbe` points and four records the
  * test makes itself through `TraceProbe.environment` (no new instrumentation in main code):
  *
  *   - `ProviderEmit:<PROVIDER_EVENT>[:fatal]` (provider = the emitting test provider), just before it emits;
  *   - `SlotSeen:<STATE>`, from API-level handlers on the instance's API: `client.getProviderState` of the instance's
  *     domain, read on the SDK's handler pool. The SDK runs these for every emission of an attached provider
  *     (OpenFeatureAPI.runHandlersForProvider), so each emission that reaches the API leaves one;
  *   - `EvalOutcome:ok|fail`, the breaker's evaluation outcome (LaneExtrasTraceSpec);
  *   - `ClockAdvance`, after the breaker's clock passed its reset timeout (LaneExtrasTraceSpec).
  *
  * Timing is driven by latches on what the probe and the handlers saw, by holds at probe points, and by a deadline the
  * test fires; never by sleeping. Every wait is bounded (`WaitBound`), so a run that does not reach its cue ends with a
  * `false` in its outcome instead of hanging.
  */
private[openfeature] object LaneHarness {

  /** The library's bound on a registration's wait. Long: the deadline the test fires (`LatchedDeadline`) is what ends a
    * wait in these runs; this one only bounds the wait for the SDK's READY write after `initialize()` returned.
    */
  val InitTimeout: Duration = 20.seconds

  /** The longest any wait on a latch lasts before the run moves on with `false`. */
  val WaitBound: Duration = 20.seconds

  /** The longest a hold parks its thread. Every hold is released by the test, or at the scope's close. */
  val HoldBound: Duration = 60.seconds

  /** One run, from build to teardown. */
  val TestBound: Duration = 2.minutes

  /** A point the instance reached, and the provider a shutdown call is about (`ProviderShutDown`'s target, and the same
    * call's `ShutdownReturned`).
    */
  final case class Seen(point: Point, about: Option[FeatureProvider])

  /** An append-only log that several threads add to and the test waits on. */
  final class Log[A] {
    private val entries = ArrayBuffer.empty[A]

    def add(a: A): Unit = synchronized {
      entries += a
      notifyAll()
    }

    def mark: Int = synchronized(entries.size)

    def since(from: Int): List[A] = synchronized(entries.drop(from).toList)

    /** True once `n` entries from `from` on satisfy `pred`; false when `WaitBound` passed first. */
    def await(from: Int, n: Int = 1)(pred: A => Boolean): UIO[Boolean] =
      ZIO.attemptBlockingInterrupt {
        val deadline = java.lang.System.nanoTime() + WaitBound.toNanos
        synchronized {
          def count   = entries.iterator.drop(from).count(pred)
          var left    = deadline - java.lang.System.nanoTime()
          var reached = count >= n
          while (!reached && left > 0) {
            wait(math.max(1L, TimeUnit.NANOSECONDS.toMillis(left)))
            left = deadline - java.lang.System.nanoTime()
            reached = count >= n
          }
          reached
        }
      }.orDie
  }

  /** A one-shot hold at the first point `matches` accepts: the thread that reaches it parks until released. */
  final class Hold private[LaneHarness] (matches: Point => Boolean) {
    private val armed    = new AtomicBoolean(true)
    private val reached  = new CountDownLatch(1)
    private val released = new CountDownLatch(1)

    private[LaneHarness] def take(point: Point): Boolean =
      armed.get && matches(point) && armed.compareAndSet(true, false)

    private[LaneHarness] def park: UIO[Unit] =
      ZIO.succeed(reached.countDown()) *>
        ZIO.succeedBlocking(released.await(HoldBound.toMillis, TimeUnit.MILLISECONDS)).unit

    private[LaneHarness] def releaseNow(): Unit = released.countDown()

    /** True once a thread parked here. */
    def awaitReached: UIO[Boolean] = ZIO.succeedBlocking(reached.await(WaitBound.toMillis, TimeUnit.MILLISECONDS))

    def release: UIO[Unit] = ZIO.succeed(released.countDown())
  }

  /** Event details whose first `getMessage` call parks its thread until released: a hold inside a wrapper's delegate
    * callback, with no probe point there. ManagedProvider's callback reads a PROVIDER_ERROR's message after its
    * identity check (`current eq provider`) and before it enqueues the event on the cycle's lane
    * (ManagedProvider.scala:421-430), on the emitting provider's own emitter thread; nothing reads the details before
    * it (EventProvider.emit hands them to the attachment as they are, EventProviderAccess.attach forwards them). Later
    * calls return at once.
    */
  final class HeldDetails(message: String) extends ProviderEventDetails(ProviderEventDetails.builder()) {
    setMessage(message)
    private val first    = new AtomicBoolean(true)
    private val reached  = new CountDownLatch(1)
    private val released = new CountDownLatch(1)

    override def getMessage: String = {
      if (first.compareAndSet(true, false)) {
        reached.countDown()
        val _ = released.await(HoldBound.toMillis, TimeUnit.MILLISECONDS)
      }
      super.getMessage
    }

    /** True once the callback is parked in its first `getMessage`. */
    def awaitReached: UIO[Boolean] = ZIO.succeedBlocking(reached.await(WaitBound.toMillis, TimeUnit.MILLISECONDS))

    def release: UIO[Unit] = ZIO.succeed(released.countDown())
  }

  /** The run's own probe, run after the trace recorded each point (`TraceProbe.alongside`): it logs what the instance
    * reached for the test's waits, parks the thread at an armed hold, and runs one-shot records at a point.
    */
  final class LaneProbe extends LifecycleProbe {
    val log                   = new Log[Seen]
    private val shutdownCalls = new ConcurrentHashMap[Long, FeatureProvider]()
    private val holds         = new CopyOnWriteArrayList[Hold]()
    private val once          = new CopyOnWriteArrayList[(AtomicBoolean, Point => Boolean, UIO[Unit])]()

    def holdAt(matches: Point => Boolean): Hold = {
      val hold = new Hold(matches)
      holds.add(hold)
      hold
    }

    /** Run `effect` once, at the first point `matches` accepts, on that point's thread, before anything the point leads
      * to.
      */
    def onceAt(matches: Point => Boolean)(effect: UIO[Unit]): Unit = {
      once.add((new AtomicBoolean(true), matches, effect))
      ()
    }

    def releaseAll(): Unit = holds.asScala.foreach(_.releaseNow())

    def at(point: Point): UIO[Unit] =
      ZIO.suspendSucceed {
        val about = point match {
          case Point.ProviderShutDown(call, target, _) =>
            shutdownCalls.put(call, target)
            Some(target)
          case Point.ShutdownReturned(call, _) => Option(shutdownCalls.get(call))
          case _                               => None
        }
        val actions = once.asScala.toList.collect {
          case (pending, matches, effect) if pending.get && matches(point) && pending.compareAndSet(true, false) =>
            effect
        }
        log.add(Seen(point, about))
        ZIO.collectAllDiscard(actions) *> holds.asScala.find(_.take(point)).fold(ZIO.unit)(_.park)
      }

    def mark: Int = log.mark

    def await(from: Int, n: Int = 1)(pred: PartialFunction[Seen, Boolean]): UIO[Boolean] =
      log.await(from, n)(seen => pred.applyOrElse(seen, (_: Seen) => false))

    /** `provider`'s `shutdown()`, reached by some cycle's end after `from`, has returned. */
    def shutdownReturned(from: Int, provider: FeatureProvider): UIO[Boolean] =
      await(from) { case Seen(Point.ShutdownReturned(_, _), Some(target)) => target eq provider }

    /** The status machine moved to `status` after `from`. */
    def statusWritten(from: Int, status: ProviderStatus): UIO[Boolean] =
      await(from) { case Seen(Point.StatusWritten(written), _) => written == status }

    /** Whether a point `pred` accepts was reached after `from`, so far. */
    def reachedSince(from: Int)(pred: PartialFunction[Point, Boolean]): Boolean =
      log.since(from).exists(seen => pred.applyOrElse(seen.point, (_: Point) => false))
  }

  /** API-level handlers that read the instance's slot (`client.getProviderState`) on every READY, ERROR and STALE the
    * API dispatches, and record it as `SlotSeen:<STATE>`.
    */
  final class SlotWatch private[LaneHarness] (api: OpenFeatureAPI, domain: String, trace: Option[TraceProbe]) {
    val log            = new Log[String]
    private val client = api.getClient(domain)

    private val handler: Consumer[EventDetails] = (_: EventDetails) => {
      val state = client.getProviderState.name
      recordNow(trace, s"SlotSeen:$state")
      log.add(state)
    }

    private[LaneHarness] def install(): SlotWatch = {
      api.onProviderReady(handler)
      api.onProviderError(handler)
      api.onProviderStale(handler)
      this
    }

    private[LaneHarness] def remove(): Unit = {
      api.removeHandler(OFProviderEvent.PROVIDER_READY, handler)
      api.removeHandler(OFProviderEvent.PROVIDER_ERROR, handler)
      api.removeHandler(OFProviderEvent.PROVIDER_STALE, handler)
      ()
    }

    def mark: Int = log.mark

    def await(from: Int, n: Int = 1)(pred: String => Boolean): UIO[Boolean] = log.await(from, n)(pred)

    /** The slot's state now. */
    def current: String = client.getProviderState.name

    /** Read the slot now, on the calling thread, and record it as `SlotSeen`: a check at a point the test chooses. Used
      * after an emission that reaches no handler, so that a label follows it.
      */
    def recordCurrent: UIO[String] = ZIO.succeed(current).tap(state => record(trace, s"SlotSeen:$state"))
  }

  /** An `InitDeadline` the test fires, with a latch on each arm, so a swap times out after its wait is armed and at the
    * moment the test chooses. Keyed by the provider the test gave the library (the wrapper's delegate).
    */
  final class LatchedDeadline extends InitDeadline {
    private val waiting = new ConcurrentHashMap[FeatureProvider, CompletableFuture[Unit]]()
    val arms            = new Log[FeatureProvider]

    def arm(outcome: CompletableFuture[Unit], provider: ManagedProvider, timeout: Duration): CompletableFuture[Unit] = {
      val key = provider.delegate
      waiting.put(key, outcome)
      outcome.whenComplete((_: Unit, _: Throwable) => waiting.remove(key, outcome): Unit): Unit
      arms.add(key)
      outcome
    }

    def awaitArmed(provider: FeatureProvider, from: Int): UIO[Boolean] = arms.await(from)(_ eq provider)

    /** Time `provider`'s open wait out. False when none is open. */
    def fire(provider: FeatureProvider): Boolean =
      Option(waiting.get(provider)).exists(_.completeExceptionally(new TimeoutException("init deadline fired")))
  }

  final case class Instance(ff: FeatureFlagsLive, slots: SlotWatch)

  /** A record the test makes, in the run's sequence. */
  def record(trace: Option[TraceProbe], step: String, provider: Option[FeatureProvider] = None): UIO[Unit] =
    ZIO.foreachDiscard(trace)(_.environment(step, provider = provider))

  /** [[record]], from a thread outside ZIO (an SDK handler, a provider call). */
  def recordNow(trace: Option[TraceProbe], step: String, provider: Option[FeatureProvider] = None): Unit =
    trace.foreach { t =>
      Unsafe.unsafe(implicit u =>
        Runtime.default.unsafe.run(t.environment(step, provider = provider)).getOrThrowFiberFailure()
      )
    }

  /** Record `ProviderEmit`, then emit `event` from `provider`; `await` waits for the provider's emitter task, which has
    * then handed the event to whatever the provider is attached to (a wrapper's callback). `held` replaces the details
    * (a [[HeldDetails]]); with it the emitter task returns only once the hold is released.
    */
  def emit(
    trace: Option[TraceProbe],
    provider: EventProvider,
    event: OFProviderEvent,
    fatal: Boolean = false,
    await: Boolean = true,
    held: Option[HeldDetails] = None
  ): UIO[Unit] = {
    val details: ProviderEventDetails = held.getOrElse {
      if (fatal) ProviderEventDetails.builder().errorCode(OFErrorCode.PROVIDER_FATAL).message("fatal, on cue").build()
      else ProviderEventDetails.builder().message(s"${event.name}, on cue").build()
    }
    record(trace, s"ProviderEmit:${event.name}" + (if (fatal) ":fatal" else ""), Some(provider)) *>
      ZIO.attemptBlocking {
        val emitted = provider.emit(event, details)
        if (await) emitted.await()
      }.orDie
  }

  /** Runs one scenario in its own scope, recorded as `lane-<name>-<id>` when `ZOF_TRACE=1`. */
  def scenario[A](name: String)(body: (Option[TraceProbe], LaneProbe) => ZIO[Scope, Any, A]): ZIO[Any, Any, A] =
    TraceRecording
      .recorded(s"lane-$name") { trace =>
        val probe = new LaneProbe
        ZIO.addFinalizer(ZIO.succeed(probe.releaseAll())) *> body(trace, probe)
      }
      .timeoutFail(s"$name did not complete within $TestBound")(TestBound)

  /** The API handlers that record `SlotSeen` for `domain`'s slot, removed when the scope closes. */
  def watchSlot(api: OpenFeatureAPI, domain: String, trace: Option[TraceProbe]): URIO[Scope, SlotWatch] =
    ZIO.acquireRelease(ZIO.succeed(new SlotWatch(api, domain, trace).install()))(w => ZIO.succeed(w.remove()))

  /** Records `Begin` once the build's own PROVIDER_READY has been applied. It reaches the bridge on the SDK's handler
    * pool after the build returned; base.tla's `Init` is an instance with no event in flight.
    */
  def begin(trace: Option[TraceProbe], probe: LaneProbe, initial: FeatureProvider): UIO[Boolean] =
    probe
      .await(0) { case Seen(Point.ApplySignal(Signal.EventReady), _) => true }
      .tap(_ => ZIO.foreachDiscard(trace)(_.begin(initial)))

  /** Builds the run's instance on an API of its own, which it owns, through `FeatureFlagsFactories.build`: the sync
    * build the public `FeatureFlags.fromProvider` reaches, here given a probe and a deadline, which no public signature
    * takes. Records `Begin` once it is quiet.
    */
  def build(
    provider: FeatureProvider,
    trace: Option[TraceProbe],
    probe: LaneProbe,
    deadline: InitDeadline = new LatchedDeadline
  ): ZIO[Scope, Throwable, Instance] = {
    val api    = OpenFeatureAPI.createIsolated()
    val domain = s"lane-${UUID.randomUUID()}"
    for {
      ff <- FeatureFlagsFactories.build(
        provider,
        domain = Some(domain),
        version = None,
        initialHooks = Nil,
        statusRef = None,
        addShutdownFinalizer = true,
        apiOverride = Some(api),
        initTimeout = InitTimeout,
        probe = TraceProbe.alongside(probe, trace),
        initDeadline = deadline
      )
      // Closed before the instance: a hold still parked would hold up its teardown.
      _     <- ZIO.addFinalizer(ZIO.succeed(probe.releaseAll()))
      slots <- watchSlot(api, domain, trace)
      _     <- begin(trace, probe, provider)
    } yield Instance(ff, slots)
  }
}
