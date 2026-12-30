package zio.openfeature.extras

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  ProviderEvent => JavaProviderEvent,
  EventProvider,
  FeatureProvider,
  Metadata,
  ProviderEvaluation,
  ProviderEventDetails,
  ProviderState,
  TrackingEventDetails,
  Value
}
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError}
import zio._
import zio.openfeature.FeatureFlagError
import zio.openfeature.internal.{OrderedEmitter, ProviderCalls, ProviderWrapper, StatusAfterInit, Timeouts}
import java.util.concurrent.{CompletableFuture, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

/** Policy for how the circuit breaker reacts to `STALE` provider state. */
sealed trait StalePolicy extends Product with Serializable
object StalePolicy {
  case object Open     extends StalePolicy
  case object Ignore   extends StalePolicy
  case object HalfOpen extends StalePolicy
}

/** Configuration for the circuit breaker provider.
  *
  * `CircuitBreakerProvider.make`, `CircuitBreakerProvider.scoped` and `CircuitBreakerProvider.apply` reject a config
  * that breaks the bounds given for each field below.
  *
  * @param failureThreshold
  *   Number of consecutive failures before the circuit opens. Must be `>= 1`.
  * @param resetTimeout
  *   How long the circuit stays open before transitioning to half-open. Must be `> 0`. `Duration.Infinity` is a real
  *   mode, not an accident: the circuit never half-opens by elapsed time, and recovers only when the delegate emits
  *   `PROVIDER_READY` (or, for a circuit a state poll opened, when a later poll reports `READY`).
  * @param evaluationTimeout
  *   Maximum time to wait for a single delegate evaluation call, and for a poll of its `getState()`. Timed-out calls
  *   count as infrastructure failures. Set this higher than your provider's typical response time but low enough to
  *   fail fast during outages, and below the callers' own deadlines: an interrupted call is not counted, so a hanging
  *   provider that every caller gives up on sooner never opens the circuit. `Duration.Infinity` disables the timeout
  *   and evaluates the delegate on the calling thread, which lets the members of a wrapped `MultiProvider` chain see
  *   the caller's client metadata in their provider hooks. Any finite value needs the delegate on another thread, where
  *   that context is out of reach. The call that meets a hung `getState()` can wait twice this long, once for the poll
  *   and once for its evaluation. Without a timeout a hanging delegate blocks the caller and is never counted as a
  *   failure. When the hanging call is the half-open probe it also holds the probe slot: every other call is rejected
  *   as `half-open, probe in progress` and `getState` reports `STALE` until it returns. The takeover that frees a dead
  *   probe's slot needs a finite `evaluationTimeout`, since without one a slow probe cannot be told from a dead one and
  *   a live probe is never stolen. Must be `> 0` (`Duration.Infinity` is legal).
  * @param halfOpenMaxCalls
  *   Number of successful probes in half-open state required to close the circuit. Must be `>= 1`.
  * @param stalePolicy
  *   How to react when the delegate provider is in STALE state. `HalfOpen` lets the next call probe a circuit the
  *   delegate's own signal opened; on a closed circuit, or one that failures opened, it changes nothing.
  * @param stateCheckInterval
  *   Minimum time between the end of one poll of the delegate's `getState()` and the next, on the evaluation path. The
  *   state-driven trip mechanism only needs periodic freshness; polling on every evaluation puts delegate-defined work
  *   (locks, computed state) on the hot path. `Duration.Zero` checks on every evaluation, except while another call's
  *   poll runs: one poll runs at a time, and other calls go on without waiting. The call that polls waits for the
  *   answer for at most `evaluationTimeout`; one that comes later counts all the same, unless an event of the
  *   delegate's or an `initialize()` came first. While a `getState()` hangs no other poll starts, so the delegate's
  *   state is not watched. With `evaluationTimeout = Duration.Infinity` nothing limits a poll. A circuit that failures
  *   opened is not polled. Failure-count tripping is unaffected and reacts to every evaluation outcome immediately.
  *   Must be `>= 0`; `Duration.Infinity` polls only once per `initialize()`, not counting a poll whose answer was
  *   dropped.
  */
final class CircuitBreakerProviderConfig private (
  val failureThreshold: Int,
  val resetTimeout: Duration,
  val evaluationTimeout: Duration,
  val halfOpenMaxCalls: Int,
  val stalePolicy: StalePolicy,
  val stateCheckInterval: Duration
) {
  private def copy(
    failureThreshold: Int = failureThreshold,
    resetTimeout: Duration = resetTimeout,
    evaluationTimeout: Duration = evaluationTimeout,
    halfOpenMaxCalls: Int = halfOpenMaxCalls,
    stalePolicy: StalePolicy = stalePolicy,
    stateCheckInterval: Duration = stateCheckInterval
  ): CircuitBreakerProviderConfig =
    new CircuitBreakerProviderConfig(
      failureThreshold,
      resetTimeout,
      evaluationTimeout,
      halfOpenMaxCalls,
      stalePolicy,
      stateCheckInterval
    )

  def withFailureThreshold(n: Int): CircuitBreakerProviderConfig         = copy(failureThreshold = n)
  def withResetTimeout(d: Duration): CircuitBreakerProviderConfig        = copy(resetTimeout = d)
  def withEvaluationTimeout(d: Duration): CircuitBreakerProviderConfig   = copy(evaluationTimeout = d)
  def withHalfOpenMaxCalls(n: Int): CircuitBreakerProviderConfig         = copy(halfOpenMaxCalls = n)
  def withStalePolicy(policy: StalePolicy): CircuitBreakerProviderConfig = copy(stalePolicy = policy)
  def withStateCheckInterval(d: Duration): CircuitBreakerProviderConfig  = copy(stateCheckInterval = d)

  private[extras] def toCircuitBreakerConfig: CircuitBreakerConfig =
    CircuitBreakerConfig.default
      .withFailureThreshold(failureThreshold)
      .withResetTimeout(resetTimeout)
      .withHalfOpenMaxCalls(halfOpenMaxCalls)
      // A probe should never be considered wedged before the evaluation it runs could itself time out; add a
      // margin so a legitimately slow probe is not stolen out from under itself. With no evaluation timeout this is
      // infinite and there is no takeover, for the same reason: a slow probe cannot be told from a dead one.
      .withProbeTimeout(evaluationTimeout.min(Duration.Infinity) + CircuitBreakerProvider.ProbeTimeoutMargin)

  override def toString: String =
    "CircuitBreakerProviderConfig(" +
      s"failureThreshold=$failureThreshold, resetTimeout=$resetTimeout, evaluationTimeout=$evaluationTimeout, " +
      s"halfOpenMaxCalls=$halfOpenMaxCalls, stalePolicy=$stalePolicy, stateCheckInterval=$stateCheckInterval)"
}

object CircuitBreakerProviderConfig {

  /** The `CircuitBreaker.Default*` and `CircuitBreakerProvider.Default*` values, and [[StalePolicy.Open]]. */
  val default: CircuitBreakerProviderConfig = new CircuitBreakerProviderConfig(
    CircuitBreaker.DefaultFailureThreshold,
    CircuitBreaker.DefaultResetTimeout,
    CircuitBreakerProvider.DefaultEvaluationTimeout,
    CircuitBreaker.DefaultHalfOpenMaxCalls,
    StalePolicy.Open,
    CircuitBreakerProvider.DefaultStateCheckInterval
  )
}

/** A provider wrapper that implements the circuit breaker pattern for fast failover.
  *
  * When the delegate provider fails repeatedly or reports an unhealthy state, the circuit opens and all evaluations
  * fail immediately (< 1ms) without asking the delegate for a flag. This enables fast failover when composed with
  * `MultiProvider` and `FirstSuccessfulStrategy`. Once per `stateCheckInterval` one call may first wait for the
  * delegate's `getState()`, for at most `evaluationTimeout`.
  *
  * State transitions happen via three mechanisms:
  *   - '''Failure-count''': after `failureThreshold` consecutive evaluation failures, the circuit opens.
  *   - '''State-driven''': before an evaluation (rate-limited by `stateCheckInterval`), the delegate's `getState()` is
  *     checked. If `ERROR` or `FATAL`, the circuit opens immediately without waiting for failures; a later polled
  *     `READY` closes only a circuit a poll opened, since a delegate that reports health by event usually polls as the
  *     SDK's `READY` default. A poll that opens the circuit emits `PROVIDER_STALE`, and one that closes it emits
  *     `PROVIDER_READY`. A poll's answer is dropped if the delegate sent `READY`, `STALE` or `ERROR`, or an
  *     `initialize()` started, after the poll did.
  *   - '''Event-driven''': events emitted by the delegate feed the breaker directly — `PROVIDER_ERROR` trips it,
  *     `PROVIDER_READY` resets an externally-opened circuit, `PROVIDER_STALE` applies `stalePolicy`. Delegate events
  *     are also re-emitted through this wrapper so downstream subscribers still see them, with two exceptions: a
  *     `PROVIDER_READY` while the circuit stays open, where the probe that closes it emits the `READY` instead, and an
  *     event that only repeats what a poll has just announced. The wrapper takes ownership of the delegate's event
  *     channel on `initialize`; do not register the same delegate instance directly with an `OpenFeatureAPI` while it
  *     is wrapped. This mechanism requires an `EventProvider` delegate — see below.
  *
  * '''Plain providers''': the delegate is a `FeatureProvider`, so a provider that does not extend `EventProvider` can
  * be wrapped too. Only the event-driven mechanism needs the richer type, and it degrades cleanly: nothing is attached,
  * no delegate events arrive, and the breaker relies on the failure-count and state-driven mechanisms exactly as it
  * already does for an `EventProvider` that never emits. Every other part of the delegate's surface — all six
  * resolvers, both `initialize` overloads, `isDomainScoped`, `getProviderHooks`, `track`, `shutdown`, `getMetadata` and
  * `getState` — is `FeatureProvider` surface and is forwarded unchanged. The delegate is held as given, with no adapter
  * interposed, so no hand-mirrored forwarding layer exists to fall behind the SDK.
  *
  * In open state, after `resetTimeout` elapses, the circuit transitions to half-open and allows a single probe
  * evaluation through. On success the circuit closes; on failure it re-opens.
  *
  * '''Initialization''': an `initialize()` that returns is a fresh start of the circuit. It closes a circuit that
  * anything opened earlier, and the outcome of a call admitted before counts for nothing. The circuit is open after it
  * only if the delegate has sent `ERROR` (or `STALE` under [[StalePolicy.Open]]) since the call began and no `READY`
  * after that, or if its `getState()` then reads unhealthy or throws. The library is then told `ERROR` or `FATAL` for
  * the delegate's own `ERROR`, and `STALE` otherwise. The Java SDK used on its own asks for no status.
  *
  * '''Error classification''': Only infrastructure errors (timeouts, connection failures, `GeneralError`,
  * `ProviderNotReadyError`, `FatalError`) count toward the failure threshold. Application-level errors
  * (`FlagNotFoundError`, `TypeMismatchError`, `ParseError`, `TargetingKeyMissingError`, `InvalidContextError`) indicate
  * the provider is reachable — they reset the failure counter and pass through without tripping the circuit. A delegate
  * that returns an evaluation carrying an error code, instead of throwing, is classified by that code in the same way,
  * and the evaluation is returned unchanged.
  *
  * '''Interrupted callers''': an interrupt of the calling thread is not the delegate's failure. It changes neither the
  * failure count nor the circuit, and a probe it cuts short leaves its slot free for the next call. The caller's
  * interrupt flag stays set unless the delegate clears it.
  *   - With a finite `evaluationTimeout` the caller gets a `GeneralError` at once, the delegate's thread is
  *     interrupted, and a caller that is already interrupted does not reach the delegate.
  *   - With `Duration.Infinity` the delegate runs on the caller's thread and the caller gets what it answers. An answer
  *     counts as usual. A failure is not counted if the thread was interrupted before or after the call, or if the
  *     delegate threw `InterruptedException`, which sets the flag again. So a delegate that swallows an interrupt and
  *     reports an ordinary failure is still counted, unless the flag was set before the call, and one that throws
  *     `InterruptedException` for reasons of its own never opens the circuit.
  */
final class CircuitBreakerProvider private (
  val underlying: FeatureProvider,
  val config: CircuitBreakerProviderConfig,
  private[extras] val breaker: CircuitBreaker,
  private val runtime: Runtime[Any]
) extends EventProvider
    with StatusAfterInit
    with ProviderWrapper {

  override private[openfeature] def wrapped: List[FeatureProvider] = List(underlying)

  // No name while the wrapped provider has none, as a MultiProvider before it has initialized, or a wrapper around one:
  // null, which the library reads as a name still to come, rather than a throw or a name built around "null".
  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata {
    override def getName: String =
      Option(underlying.getMetadata).flatMap(m => Option(m.getName)).map(n => s"CircuitBreakerProvider($n)").orNull
  }

  @scala.annotation.nowarn("msg=deprecated")
  override def getState: ProviderState = breaker.currentState match {
    case CircuitState.Closed =>
      try delegateState()
      catch { case _: Exception => ProviderState.ERROR }
    // A circuit the delegate's STALE opened reports the delegate's health, not the rejection: STALE is evaluable for
    // the SDK, so a stack that is serving last-known data does not fail a build the way an ERROR would.
    case CircuitState.Open(_, _, true) => ProviderState.STALE
    case _: CircuitState.Open          => ProviderState.ERROR
    case _: CircuitState.HalfOpen      => ProviderState.STALE
  }

  override private[openfeature] def statusAfterInit: Option[StatusAfterInit.Status] =
    if (started && !shutdownRan.get()) Some(currentStatus) else None

  // Always, so that the library holds back what is sent during initialize() until that call has returned.
  override private[openfeature] def statesStatus: Boolean = true

  // Asked while the caller holds a lock: reads the circuit, volatile fields and a wrapped chain's own record only.
  private def currentStatus: StatusAfterInit.Status = {
    val ofDelegate = StatusAfterInit.of(underlying)
    breaker.currentState match {
      case CircuitState.Closed => ofDelegate.getOrElse(StatusAfterInit.Status(ProviderState.READY, null, None))
      case circuit             => ofDelegate.filter(_.state != ProviderState.READY).getOrElse(statusOf(circuit))
    }
  }

  private def statusOf(circuit: CircuitState): StatusAfterInit.Status = {
    // What the delegate sent speaks only for a circuit it opened, not for one a poll or failures opened later.
    val reported = circuit match {
      case CircuitState.Open(_, OpenReason.External, _) => heard.flatMap(report => Option(report.details))
      case _                                            => None
    }
    val (state, cause) = circuit match {
      case CircuitState.Open(_, reason, stale) =>
        val state =
          if (reason != OpenReason.External || stale) ProviderState.STALE
          else if (reported.exists(_.getErrorCode == ErrorCode.PROVIDER_FATAL)) ProviderState.FATAL
          else ProviderState.ERROR
        (state, s"Circuit breaker open due to ${openCause(reason, stale)}")
      case _ => (ProviderState.STALE, "Circuit breaker half-open")
    }
    val details = reported.getOrElse(ProviderEventDetails.builder().message(cause).build())
    StatusAfterInit.Status(state, details, Option(details.getMessage))
  }

  import CircuitBreakerProvider.{Heard, Poll}

  private val channel = new DelegateEventChannel(underlying, this, onDelegateEvent)

  // Every emission of this wrapper, forwarded or its own, goes through one lane, so the SDK applies them in the order
  // they were decided here.
  private val lane: OrderedEmitter = channel.lane

  private[extras] def laneRunning: Boolean = lane.isRunning

  // Forward delegate emissions upward (the delegate is never registered with an API, so without this its
  // events go nowhere) and feed them into the breaker so an unhealthy delegate is detected as soon as it
  // says so, not only via polling or evaluation failures.
  // Every transition that emits decides and enqueues under this lock, so the lane's enqueue order is the order the
  // decisions were made in; a state poll also applies its answer under it, so that no event falls in between. Taken
  // after the channel's lock and before the lane's own monitor, never the other way round, and never held across a wait
  // or a call to the delegate.
  // The end of an initialize() asks a wrapped chain for its status while holding it, which takes the chain's lock. No
  // chain holds its lock while it calls into a wrapper, except to ask for a status, which does not take this lock: so
  // locks are taken from the outer provider in.
  private val emissionLock = new Object

  // The status a state poll announced, until another status is sent; null for none. Guarded by emissionLock.
  private var announcedByPoll: JavaProviderEvent = null

  // Both since the last initialize() began, and written under emissionLock. The ERROR or STALE event of the delegate
  // that still stands: none once it reports READY.
  @volatile private var heard: Option[Heard] = None
  // The last status sent, except a STALE of the delegate's that left the circuit closed.
  private var sent: Option[JavaProviderEvent] = None
  // Guarded by emissionLock. While an initialize() runs polls announce nothing: its end sends the status it leads to.
  private var initializing = false
  // An initialize() has returned, and no other one has begun since.
  @volatile private var started = false

  private val poll = new AtomicReference[Poll](Poll.Idle(None))

  private def onDelegateEvent(event: JavaProviderEvent, details: ProviderEventDetails): Unit =
    emissionLock.synchronized {
      if (event != JavaProviderEvent.PROVIDER_CONFIGURATION_CHANGED) supersede(poll.get())
      val forward = event match {
        case JavaProviderEvent.PROVIDER_ERROR =>
          heard = Some(Heard(stale = false, details))
          breaker.trip()
          true
        // A READY the breaker cannot honour (failures keep the circuit open) is held: the probe that closes the circuit
        // emits the READY subscribers get.
        case JavaProviderEvent.PROVIDER_READY =>
          heard = None
          breaker.reset()
          breaker.isClosed
        case JavaProviderEvent.PROVIDER_STALE =>
          config.stalePolicy match {
            case StalePolicy.Open =>
              // An ERROR that still stands says more than this STALE.
              if (heard.forall(_.stale)) heard = Some(Heard(stale = true, details))
              breaker.trip(OpenReason.External, stale = true)
            case StalePolicy.HalfOpen => breaker.transitionToHalfOpen()
            case StalePolicy.Ignore   => ()
          }
          true
        case _ => true
      }
      // The status a poll has just announced is not sent a second time.
      if (forward) {
        if (announcedByPoll == event) announcedByPoll = null
        else send(event, details)
      }
    }

  private def doInitialize(runDelegateInit: => Unit): Unit = {
    // Single-use: the lane and the SDK emitter `super.shutdown()` stops are not replaced, so a wrapper shut down once
    // refuses a new initialize(). Before the `try`: a refusal does not trip the breaker. Checked and attached under one
    // lock, so a shutdown cannot fall between them and leave the delegate's channel held for a closed lane.
    lifecycleLock.synchronized {
      if (shutdownRan.get()) throw new FatalError("CircuitBreakerProvider was shut down; create a new instance")
      started = false
      // Reset in the step that supersedes the earlier statuses, so that none of them counts as reported in this call.
      // Refused, the delegate's channel leaves this initialize() where it is: polls announce again.
      try
        channel.attachWith { supersedeEarlier =>
          emissionLock.synchronized {
            supersedeEarlier()
            restartPolling()
            heard = None
            sent = None
            initializing = true
          }
        }
      catch {
        case e: Throwable =>
          emissionLock.synchronized { initializing = false }
          throw e
      }
    }
    try {
      runDelegateInit
      settleCircuit()
    } catch {
      // An External trip: a failed initialize is not undone by the next getState() poll, which for most providers is
      // the SDK's READY default. It recovers through the reset-timeout probe or an event READY.
      case e: Exception =>
        emissionLock.synchronized {
          // A poll another call started meanwhile is older than the failure.
          supersede(poll.get())
          breaker.trip()
          // Sent before the failure and possibly delivered after it, that READY would hide the open circuit.
          if (sent.contains(JavaProviderEvent.PROVIDER_READY)) send(JavaProviderEvent.PROVIDER_ERROR, failureDetails(e))
        }
        throw e
    } finally
      // The SDK writes the status itself once initialize() ends, so the next event is sent whatever a poll announced.
      emissionLock.synchronized {
        announcedByPoll = null
        initializing = false
      }
  }

  private def failureDetails(e: Exception): ProviderEventDetails = e match {
    case fatal: FatalError =>
      ProviderEventDetails.builder().message(fatal.getMessage).errorCode(ErrorCode.PROVIDER_FATAL).build()
    case other => ProviderEventDetails.builder().message(other.getMessage).build()
  }

  // An initialize() that returned is a fresh start of the circuit: closed, unless the delegate has reported a problem
  // since the call began, or its state is unhealthy now.
  private def settleCircuit(): Unit = {
    emissionLock.synchronized {
      restartPolling() // a poll that started before this must not move the new circuit
      (heard, breaker.currentState) match {
        case (None, _) => breaker.restart()
        case (Some(report), CircuitState.Open(_, reason, stale))
            if reason != OpenReason.External || stale != report.stale =>
          // Failures, or something from before the call, opened it, and the delegate has reported a problem too: open for
          // the delegate's reason, which its next READY can undo.
          breaker.restart()
          breaker.trip(OpenReason.External, report.stale)
        case _ => ()
      }
    }
    pollNow()
    // The status is asked and sent in one step, so that no event falls in between.
    emissionLock.synchronized {
      val status = currentStatus
      val event  = status.state match {
        case ProviderState.READY => JavaProviderEvent.PROVIDER_READY
        case ProviderState.STALE => JavaProviderEvent.PROVIDER_STALE
        case _                   => JavaProviderEvent.PROVIDER_ERROR
      }
      // Also when READY and something else was sent during the call, which may be delivered after the SDK's READY.
      if (sent.getOrElse(JavaProviderEvent.PROVIDER_READY) != event)
        send(event, Option(status.details).getOrElse(ProviderEventDetails.builder().build()))
      initializing = false
      started = true
    }
  }

  override def initialize(context: OFEvaluationContext): Unit =
    doInitialize(underlying.initialize(context))

  override def initialize(context: OFEvaluationContext, domain: String): Unit =
    doInitialize(underlying.initialize(context, domain))

  override def isDomainScoped(): Boolean = underlying.isDomainScoped()

  private val shutdownRan   = new AtomicBoolean(false)
  private val lifecycleLock = new Object

  // `super.shutdown()` (EventProvider's) last: it is what stops this wrapper's own event emitter. It waits up to
  // a few seconds for in-flight emissions to drain. Idempotent: a wrapper that is both scoped and registered
  // with `FeatureFlags` is shut down by the SDK and by the scope finalizer, and the delegate must see only the first.
  override def shutdown(): Unit =
    if (lifecycleLock.synchronized(shutdownRan.compareAndSet(false, true) && { channel.detach(); true })) {
      lane.close()
      try underlying.shutdown()
      finally super.shutdown()
    }

  // Forward the delegate's provider hooks and tracking so wrapping a provider in a circuit breaker doesn't silently
  // drop its telemetry/validation hooks or discard `track` events. `track` is fire-and-forget, so it passes through
  // without consulting the circuit.
  override def getProviderHooks = underlying.getProviderHooks

  override def track(eventName: String, context: OFEvaluationContext, details: TrackingEventDetails): Unit =
    underlying.track(eventName, context, details)

  override def getBooleanEvaluation(
    key: String,
    defaultValue: java.lang.Boolean,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] =
    protect(() => underlying.getBooleanEvaluation(key, defaultValue, context))

  override def getStringEvaluation(
    key: String,
    defaultValue: String,
    context: OFEvaluationContext
  ): ProviderEvaluation[String] =
    protect(() => underlying.getStringEvaluation(key, defaultValue, context))

  override def getIntegerEvaluation(
    key: String,
    defaultValue: java.lang.Integer,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Integer] =
    protect(() => underlying.getIntegerEvaluation(key, defaultValue, context))

  override def getDoubleEvaluation(
    key: String,
    defaultValue: java.lang.Double,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Double] =
    protect(() => underlying.getDoubleEvaluation(key, defaultValue, context))

  override def getLongEvaluation(
    key: String,
    defaultValue: java.lang.Long,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Long] =
    protect(() => underlying.getLongEvaluation(key, defaultValue, context))

  override def getObjectEvaluation(
    key: String,
    defaultValue: Value,
    context: OFEvaluationContext
  ): ProviderEvaluation[Value] =
    protect(() => underlying.getObjectEvaluation(key, defaultValue, context))

  // --- Provider-specific logic ---

  // Note: checkDelegateState and acquire are separate calls, so there is a
  // small race window between them under concurrent access. This is an accepted
  // tradeoff — the consequence is at most one extra call leaking through, which
  // is acceptable for a best-effort circuit breaker.
  private def protect[A](evaluate: () => ProviderEvaluation[A]): ProviderEvaluation[A] = {
    // The wait would end at once, and the delegate, on another thread, cannot see the flag. Checked first, so that
    // neither a state poll nor the probe slot is used up.
    if (!onCallersThread && Thread.currentThread().isInterrupted) throw interruptedCaller()
    checkDelegateState()
    // Interrupted while it waited for the poll, the caller must not take a probe slot.
    if (!onCallersThread && Thread.currentThread().isInterrupted) throw interruptedCaller()

    breaker.acquire() match {
      case Some(permit) => executeWithTimeout(permit, evaluate)
      case None         =>
        val detail = breaker.currentState match {
          case CircuitState.Open(sinceNanos, reason, stale) =>
            val ago = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(breaker.ticker.nanos() - sinceNanos)
            s"open for ${ago}ms due to ${openCause(reason, stale)}, resets after ${config.resetTimeout.min(Duration.Infinity).toMillis}ms"
          case CircuitState.HalfOpen(_, _, _) => "half-open, probe in progress"
          case CircuitState.Closed            => "closed"
        }
        throw new GeneralError(s"Circuit breaker rejected: $detail")
    }
  }

  private def openCause(reason: OpenReason, stale: Boolean): String = reason match {
    case OpenReason.Failures          => "consecutive failures"
    case OpenReason.External if stale => "delegate reported STALE"
    case OpenReason.External          => "delegate reported unhealthy state"
    case OpenReason.Polled if stale   => "delegate state poll reported STALE"
    case OpenReason.Polled            => "delegate state poll reported unhealthy"
  }

  // With no timeout to enforce the delegate stays on the calling thread: the SDK's MultiProvider hands hook context to
  // its resolvers through a thread-local, which another thread cannot see. `>=`, as `Duration.Finite` matches.
  private val onCallersThread: Boolean = config.evaluationTimeout >= Duration.Infinity

  private def interruptedCaller(): GeneralError = new GeneralError("Evaluation was interrupted")

  // Every outcome is recorded against the permit the call was admitted under, so a slow call admitted in an earlier
  // circuit state cannot close, re-open or free the probe slot of the current one.
  private def executeWithTimeout[A](
    permit: CircuitBreaker.Permit,
    evaluate: () => ProviderEvaluation[A]
  ): ProviderEvaluation[A] = {
    // On the caller's thread only the flag, before or after the call, tells an interrupted call from a failed one. With
    // a timeout the caller's interrupt ends `await` instead, and every other end of the call is the delegate's.
    val interruptedBefore         = Thread.currentThread().isInterrupted
    def callersInterrupt: Boolean =
      onCallersThread && (interruptedBefore || Thread.currentThread().isInterrupted)
    def failed(): Unit = if (callersInterrupt) breaker.release(permit) else countFailure(permit)

    try {
      val exit   = if (onCallersThread) onThisThread(evaluate) else await(timed(evaluate))
      val result = Unsafe.unsafe(implicit u => exit.getOrThrowFiberFailure())
      // A provider may report failure by returning an error code instead of throwing (the contrib OFREP resolver does
      // for network errors), so a returned evaluation is classified exactly like a thrown error. It is passed
      // back unchanged either way.
      classify(result.getErrorCode) match {
        case Outcome.Success   => emissionLock.synchronized(if (breaker.recordSuccess(permit)) emitReady())
        case Outcome.Reachable => breaker.recordReachable(permit)
        case Outcome.Failure   => failed()
      }
      result
    } catch {
      // Only `await` throws it bare: the caller gave up, so nothing was learned about the delegate.
      case _: InterruptedException =>
        breaker.release(permit)
        throw interruptedCaller()
      case e: Throwable if isApplicationError(e) =>
        // Application-level errors (flag not found, type mismatch, etc.) prove the provider is reachable
        // but are not real successes. `recordReachable` resets the failure counter in Closed state and
        // frees the probe slot in Half-Open, without advancing toward closing the circuit on app errors alone.
        breaker.recordReachable(permit)
        throw FiberFailures.unwrap(e)
      // Record the failure before re-throwing: a probe dying with e.g. OOM after winning the half-open CAS must
      // re-open the circuit, not leave it wedged "half-open, probe in progress".
      case e: VirtualMachineError => countFailure(permit); throw e
      case e: LinkageError        => failed(); throw e
      case e: Throwable           =>
        failed()
        val unwrapped = FiberFailures.unwrap(e)
        val error     = new GeneralError(s"Circuit breaker: delegate failed: ${unwrapped.getMessage}")
        error.initCause(ProviderCalls.unwrap(unwrapped))
        throw error
    }
  }

  private def countFailure(permit: CircuitBreaker.Permit): Unit =
    emissionLock.synchronized(if (breaker.recordFailure(permit)) emitStale("Circuit breaker opened"))

  // Called directly rather than on a fiber, which would read and clear the caller's interrupt flag.
  private def onThisThread[A](evaluate: () => A): Exit[Throwable, A] = {
    val exit = Exit.attempt(ProviderCalls.guard(evaluate()))
    exit match {
      // Throwing it cleared the flag.
      case Exit.Failure(cause) if cause.failureOption.exists(_.isInstanceOf[InterruptedException]) =>
        Thread.currentThread().interrupt()
      case _ => ()
    }
    exit
  }

  private def timed[A](evaluate: () => A): Task[A] =
    Timeouts.failAfter(
      ZIO
        // attemptBlockingInterrupt (not attemptBlocking) so the timeout delivers Thread.interrupt to the
        // blocking-pool thread instead of leaking it while the delegate call runs on unbounded.
        .attemptBlockingInterrupt(ProviderCalls.guard(evaluate()))
        .disconnect, // detach so timeout completes without waiting for the blocking call
      config.evaluationTimeout,
      new java.util.concurrent.TimeoutException("Evaluation timed out")
    )

  // The caller waits on its own thread. Its interrupt ends the wait at once and is passed on to the call, which the
  // caller does not wait for. Interruptible, since a runtime captured in an uninterruptible region is not.
  private def await[A](call: Task[A]): Exit[Throwable, A] =
    Unsafe.unsafe { implicit u =>
      val fiber = runtime.unsafe.fork(call.interruptible)
      val done  = new CompletableFuture[Exit[Throwable, A]]
      fiber.unsafe.addObserver { exit =>
        val _ = done.complete(exit)
      }
      try scala.concurrent.blocking(done.get())
      catch {
        case e: InterruptedException =>
          val _ = runtime.unsafe.fork(fiber.interruptFork)
          Thread.currentThread().interrupt()
          throw e
      }
    }

  // --- Error classification ---

  private val applicationErrorCodes: Set[dev.openfeature.sdk.ErrorCode] = Set(
    dev.openfeature.sdk.ErrorCode.FLAG_NOT_FOUND,
    dev.openfeature.sdk.ErrorCode.TYPE_MISMATCH,
    dev.openfeature.sdk.ErrorCode.PARSE_ERROR,
    dev.openfeature.sdk.ErrorCode.TARGETING_KEY_MISSING,
    dev.openfeature.sdk.ErrorCode.INVALID_CONTEXT
  )

  sealed private trait Outcome
  private object Outcome {
    case object Success   extends Outcome
    case object Reachable extends Outcome
    case object Failure   extends Outcome
  }

  // One table for returned and thrown errors. Fails closed: any code that is not a known application error counts as
  // an infrastructure failure.
  private def classify(code: dev.openfeature.sdk.ErrorCode): Outcome =
    if (code == null) Outcome.Success
    else if (applicationErrorCodes.contains(code)) Outcome.Reachable
    else Outcome.Failure

  private def isApplicationError(e: Throwable): Boolean =
    FiberFailures.unwrap(e) match {
      case ofe: dev.openfeature.sdk.exceptions.OpenFeatureError => classify(ofe.getErrorCode) == Outcome.Reachable
      case _                                                    => false
    }

  // --- Delegate state integration ---

  // Uses the deprecated FeatureProvider.getState() because it is the only way
  // for a provider wrapper to query the delegate's state. The deprecation targets
  // application code (which should use Client.getProviderState() instead), not
  // provider-to-provider communication. EventProvider.attach() — the event-based
  // alternative — is package-private in the Java SDK and inaccessible from here.
  // This call is isolated in a single method so it can be updated if the SDK
  // provides a replacement API for provider wrappers in the future.
  @scala.annotation.nowarn("msg=deprecated")
  private def delegateState(): ProviderState =
    try ProviderCalls.guard(underlying.getState)
    catch {
      case e: VirtualMachineError => throw e
      // The SDK's client catches `Exception` only, so an error would reach the application from every poll.
      case e: Error => throw new GeneralError(s"getState() failed: $e", e)
    }

  private def openedByFailures: Boolean = breaker.currentState match {
    case CircuitState.Open(_, OpenReason.Failures, _) => true
    case _                                            => false
  }

  private def isDue(idle: Poll.Idle): Boolean = {
    val interval = config.stateCheckInterval.min(Duration.Infinity).toNanos
    interval <= 0L || idle.endedAt.forall(ended => breaker.ticker.nanos() - ended >= interval)
  }

  // Rate-limits polling on the evaluation hot path, one poll at a time: a caller that finds one running goes on.
  // No answer changes a circuit that failures opened, so it is not polled.
  private def checkDelegateState(): Unit = poll.get() match {
    case idle: Poll.Idle if isDue(idle) && !openedByFailures =>
      val running = new Poll.Running(idle)
      if (poll.compareAndSet(idle, running)) awaitPoll(running)
    case _ => ()
  }

  private def supersede(current: Poll): Unit = current match {
    case running: Poll.Running => running.superseded = true
    case _: Poll.Idle          => ()
  }

  // A poll still running is older than this initialize(), and so is what any poll announced before it.
  private def restartPolling(): Unit = emissionLock.synchronized {
    supersede(poll.getAndSet(Poll.Idle(None)))
    announcedByPoll = null
  }

  // Its answer is announced only when it comes after initialize(), whose end sends the status it leads to.
  private def pollNow(): Unit = {
    val running = new Poll.Running(Poll.Idle(None))
    emissionLock.synchronized(supersede(poll.getAndSet(running)))
    awaitPoll(running)
  }

  // With a timeout to enforce the poll runs on another thread, and its caller waits no longer than that. The poll is
  // never interrupted: its answer is for every caller, and counts when it comes late.
  private def awaitPoll(running: Poll.Running): Unit =
    if (onCallersThread) runPoll(running)
    else {
      val ended = new CompletableFuture[Unit]
      val call  = ZIO.attemptBlocking(
        try runPoll(running)
        finally { val _ = ended.complete(()) }
      )
      val _ = Unsafe.unsafe(implicit u => runtime.unsafe.fork(call))
      try scala.concurrent.blocking(ended.get(config.evaluationTimeout.toNanos, TimeUnit.NANOSECONDS))
      catch {
        case _: TimeoutException     => ()
        case _: InterruptedException => Thread.currentThread().interrupt()
      }
    }

  // A poll that is superseded, or that says nothing about the delegate, leaves the next read due to poll.
  private def runPoll(running: Poll.Running): Unit = {
    var counted = false
    try
      polledState().foreach { state =>
        counted = emissionLock.synchronized {
          val current = !running.superseded
          if (current) applyPolled(state)
          current
        }
      }
    finally {
      val next = if (counted) Poll.Idle(Some(breaker.ticker.nanos())) else running.from
      val _    = poll.compareAndSet(running, next)
    }
  }

  // None when the poll says nothing about the delegate; Some(None) when getState() threw.
  private def polledState(): Option[Option[ProviderState]] =
    try Some(Some(delegateState()))
    catch {
      // The caller's interrupt, not the delegate's state. Throwing it cleared the flag.
      case _: InterruptedException if onCallersThread =>
        Thread.currentThread().interrupt()
        None
      // On a thread of the poll's own it is the delegate's.
      case _: InterruptedException => Some(None)
      // A poll that fails on a caller's interrupted thread says nothing about the delegate either.
      case scala.util.control.NonFatal(_) =>
        if (onCallersThread && Thread.currentThread().isInterrupted) None else Some(None)
    }

  // A poll trips with OpenReason.Polled, and a polled READY clears only such a trip: since SDK 1.22 `getState()`
  // defaults to READY, so a delegate that reports health only by event would otherwise have its event-driven trip
  // undone by the next poll. Called under emissionLock.
  private def applyPolled(state: Option[ProviderState]): Unit = state match {
    case None | Some(ProviderState.ERROR) | Some(ProviderState.FATAL) =>
      if (breaker.open(OpenReason.Polled, stale = false)) sendPolledUnhealthy()
    case Some(ProviderState.STALE) =>
      val moved = config.stalePolicy match {
        case StalePolicy.Open     => breaker.open(OpenReason.Polled, stale = true)
        case StalePolicy.HalfOpen => breaker.halfOpen()
        case StalePolicy.Ignore   => false
      }
      if (moved) sendPolledUnhealthy()
    case Some(ProviderState.READY) =>
      if (breaker.close(OpenReason.Polled))
        sendPolled(JavaProviderEvent.PROVIDER_READY, "A state poll reported the provider ready")
    case Some(_) => ()
  }

  // --- Event emission ---

  // Every event leaves through here. Called under emissionLock.
  private def send(event: JavaProviderEvent, details: ProviderEventDetails, byPoll: Boolean = false): Unit = {
    if (event == JavaProviderEvent.PROVIDER_STALE && breaker.isClosed) sent = None
    else if (event != JavaProviderEvent.PROVIDER_CONFIGURATION_CHANGED) sent = Some(event)
    if (event != JavaProviderEvent.PROVIDER_CONFIGURATION_CHANGED) announcedByPoll = if (byPoll) event else null
    channel.enqueue(event, details)
  }

  private def sendPolled(event: JavaProviderEvent, message: String): Unit =
    if (!initializing && announcedByPoll != event)
      send(event, ProviderEventDetails.builder().message(message).build(), byPoll = true)

  // STALE also for a polled ERROR: polls run on reads, and ERROR would turn readers away from a circuit that only a
  // read can close.
  private def sendPolledUnhealthy(): Unit =
    sendPolled(JavaProviderEvent.PROVIDER_STALE, "A state poll reported the provider unhealthy")

  private def emitReady(): Unit =
    send(JavaProviderEvent.PROVIDER_READY, ProviderEventDetails.builder().build())

  private def emitStale(message: String): Unit =
    send(JavaProviderEvent.PROVIDER_STALE, ProviderEventDetails.builder().message(message).build())
}

object CircuitBreakerProvider {

  val DefaultEvaluationTimeout: Duration  = 500.millis
  val DefaultStateCheckInterval: Duration = 1.second

  // Added to the evaluation timeout to get the probe timeout: a probe is never considered wedged before the evaluation
  // it runs could itself time out.
  private[extras] val ProbeTimeoutMargin: Duration = 1.second

  /** Upper bound on the scope finalizer's `shutdown()`: the delegate's own shutdown may block, and a pathological one
    * must not hang scope teardown.
    */
  private[extras] val ShutdownTimeout: Duration = 10.seconds

  // The delegate's ERROR, or its STALE when `stale`.
  final private case class Heard(stale: Boolean, details: ProviderEventDetails)

  // The state poll: none running, or one. Outside the class, as 2.13 cannot match on a type nested in it.
  sealed private trait Poll
  private object Poll {
    final case class Idle(endedAt: Option[Long]) extends Poll

    // `superseded` is guarded by the instance's emissionLock.
    final class Running(val from: Idle) extends Poll { var superseded = false }
  }

  /** Wrap `underlying` in a circuit breaker.
    *
    * Fails with `InvalidConfiguration` naming every field of `config` that breaks the bounds documented on
    * [[CircuitBreakerProviderConfig]]. The caller owns the wrapper's lifecycle: use `scoped` to have it shut down when
    * a `Scope` closes.
    */
  def make(
    underlying: FeatureProvider,
    config: CircuitBreakerProviderConfig = CircuitBreakerProviderConfig.default
  ): IO[FeatureFlagError.InvalidConfiguration, CircuitBreakerProvider] =
    make(underlying, config, Ticker.system)

  private[extras] def make(
    underlying: FeatureProvider,
    config: CircuitBreakerProviderConfig,
    ticker: Ticker
  ): IO[FeatureFlagError.InvalidConfiguration, CircuitBreakerProvider] =
    ZIO.fromEither(ConfigValidation.circuitBreakerProvider(config)) *>
      ZIO.runtime[Any].map { rt =>
        val breaker = CircuitBreaker(config.toCircuitBreakerConfig, ticker)
        new CircuitBreakerProvider(underlying, config, breaker, rt)
      }

  /** `make` with scope-managed shutdown: when the surrounding `Scope` closes, the wrapper is shut down (bounded by a
    * timeout; a failure is logged and ignored), which shuts down `underlying` too. Safe to combine with registering the
    * wrapper with `FeatureFlags`: `shutdown()` is idempotent, so the delegate is shut down once. Use
    * `ZLayer.scoped(CircuitBreakerProvider.scoped(provider, config))` for a layer.
    */
  def scoped(
    underlying: FeatureProvider,
    config: CircuitBreakerProviderConfig = CircuitBreakerProviderConfig.default
  ): ZIO[Scope, FeatureFlagError.InvalidConfiguration, CircuitBreakerProvider] =
    ZIO.acquireRelease(make(underlying, config))(p =>
      WrapperRelease.release("CircuitBreakerProvider", ShutdownTimeout)(p.shutdown())
    )

  /** Unsafe constructor for code without a ZIO runtime at hand; prefer `make` or `scoped`.
    *
    * @throws IllegalArgumentException
    *   if `config` breaks the bounds documented on [[CircuitBreakerProviderConfig]]
    */
  def apply(
    underlying: FeatureProvider,
    config: CircuitBreakerProviderConfig = CircuitBreakerProviderConfig.default
  ): CircuitBreakerProvider =
    apply(underlying, config, Ticker.system)

  // Uses Runtime.default intentionally — this constructor exists for test helpers and Java-side
  // construction where a ZIO runtime is not available. Production code should use `make`, which
  // captures the application runtime via ZIO.runtime[Any] and avoids spawning an extra thread pool.
  private[extras] def apply(
    underlying: FeatureProvider,
    config: CircuitBreakerProviderConfig,
    ticker: Ticker
  ): CircuitBreakerProvider = {
    val _       = ConfigValidation.orThrow(ConfigValidation.circuitBreakerProvider(config))
    val rt      = Runtime.default
    val breaker = CircuitBreaker(config.toCircuitBreakerConfig, ticker)
    new CircuitBreakerProvider(underlying, config, breaker, rt)
  }
}
