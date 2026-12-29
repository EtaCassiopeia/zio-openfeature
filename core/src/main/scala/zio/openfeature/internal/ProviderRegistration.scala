package zio.openfeature.internal

import java.util.concurrent.{CompletableFuture, TimeoutException}

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider => OFFeatureProvider,
  NoOpProvider,
  OpenFeatureAPI,
  ProviderState,
  ProviderStateAccess
}
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError, OpenFeatureError}
import zio._

/** Registers a [[ManagedProvider]] and waits, bounded, for its initialization outcome — without holding the SDK's API
  * write lock across `initialize()`.
  *
  * `setProviderAndWait` holds that lock for the whole of `initialize()`, so a hanging provider wedges every later
  * `setProvider`, rollback re-registration and `api.shutdown()` behind it, and a timeout around it cannot release the
  * lock. The non-blocking `setProvider` holds the lock only for the registration bookkeeping and runs `initialize()` on
  * the SDK's own executor. The wrapper reports that call's outcome directly ([[ManagedProvider.initOutcome]]), so the
  * wait awaits it instead of polling the slot; its deadline is wall-clock, so construction stays bounded inside
  * zio-test suites whose TestClock is frozen.
  *
  * Before it binds, a registration arms the wrapper's next attempt ([[ManagedProvider.arm]]): the `initialize()` its
  * binding leads to, or the one already running for the provider's registration in this API, which the SDK shares
  * between slots. Right after the binding it is classified once: a slot not `NOT_READY` that no `initialize()` entered
  * the attempt for is a reused registration, settled on that state — [[Settled.Error]] or [[Settled.Fatal]] with
  * `reused` when it is `ERROR` or `FATAL`. A provider that initialized and then reported an error settles as
  * [[Settled.Error]] or [[Settled.Fatal]]: the registration succeeded, in that status.
  *
  * A failed `initialize()` fails the wait with a `GeneralError` carrying the provider's message and exception, or a
  * `FatalError` when the provider threw an OpenFeature error with code `PROVIDER_FATAL`, as the SDK's own state does.
  */
private[openfeature] object ProviderRegistration {

  /** The slot was rebound to another provider while this registration waited (a concurrent sibling swap). Not an
    * `IllegalStateException`, which a binding reads as the SDK's "already attached" refusal of a stale attachment.
    */
  final class RegistrationSuperseded
      extends RuntimeException("Provider registration was superseded by a concurrent registration")

  /** A binding met another registration's `initialize()` of this provider it must not share: a swap's, whose previous
    * provider the SDK would shut down at once, taking that call as the swap's own; or any binding's, joining a call a
    * swap or rollback handed the SDK, which would have the SDK shut that registration's previous provider down even
    * when the call fails. Not an `IllegalStateException`, which a binding reads as the SDK's "already attached" refusal
    * of a stale attachment.
    */
  final class StillInitializing(provider: OFFeatureProvider)
      extends RuntimeException(
        s"'${ProviderNames.of(provider)}' is still initializing from another registration and cannot be installed " +
          "until that initialize() returns"
      )

  /** A failed swap's rollback to `provider` while the SDK may still be deciding a shutdown of it that a sibling slot's
    * swap queued: bound again now under a new registration, it would be shut down once installed. Not a
    * [[ShutdownQueued]]: no slot holds `provider`, so no other registration is certain to shut it down.
    */
  final class ShutdownUndecided(provider: OFFeatureProvider)
      extends RuntimeException(
        s"'${ProviderNames.of(provider)}' cannot be installed again yet: another slot's swap moved off it moments ago " +
          "while this slot held it, and the OpenFeature SDK may still shut it down; retry shortly"
      )

  /** The SDK has a shutdown of this provider queued, keyed by the state manager it had when a swap or a build replaced
    * it, and runs it once the replacing registration's `initialize()` returns: a binding that gives the provider a new
    * state manager meanwhile, or a second swap off it, would have it shut down while a slot serves it, or twice. Retry
    * once that registration settles. Not an `IllegalStateException`, which a binding reads as the SDK's "already
    * attached" refusal of a stale attachment.
    */
  final class ShutdownQueued(message: String) extends RuntimeException(message)

  object ShutdownQueued {

    /** A binding of a provider a registration that replaced it, still initializing, holds, or whose shutdown the SDK
      * queued then has yet to run.
      */
    def replaced(provider: OFFeatureProvider): ShutdownQueued =
      new ShutdownQueued(
        s"'${ProviderNames.of(provider)}' cannot be installed again until the registration that replaced it, still " +
          "initializing, returns, or until the OpenFeature SDK has run the shutdown it queued then; retry once it has"
      )

    /** A binding of a provider no slot holds that another swap, or a build, in flight is moving off. */
    def swappedOff(provider: OFFeatureProvider): ShutdownQueued =
      new ShutdownQueued(
        s"'${ProviderNames.of(provider)}' cannot be installed while another registration is replacing it and no slot " +
          "holds it: the SDK shuts it down once that registration's provider initializes; retry once it ends and the " +
          "SDK has run that shutdown"
      )

    /** A build's binding that would replace a provider another slot's swap or build in flight is moving off, or that a
      * registration still initializing replaced.
      */
    def replacing(provider: OFFeatureProvider): ShutdownQueued =
      new ShutdownQueued(
        s"'${ProviderNames.of(provider)}' cannot be replaced in this slot while another registration is replacing it: " +
          "the SDK already queued its shutdown, and a rollback to it would install it again under a new registration; " +
          "retry once that registration ends and the SDK has run that shutdown"
      )

    /** A swap off a provider another swap in flight is moving off, or that a registration still initializing replaced.
      */
    def swapOff(provider: OFFeatureProvider): ShutdownQueued =
      new ShutdownQueued(
        s"'${ProviderNames.of(provider)}' cannot be swapped off while another swap is replacing it or a registration " +
          "that replaced it is still initializing: the SDK already queued its shutdown; retry once that one ends and " +
          "the SDK has run that shutdown"
      )
  }

  /** How a registration settled: the provider's `initialize()` returned, and the SDK reports it in this state. Never
    * `NOT_READY`.
    */
  sealed trait Settled extends Product with Serializable
  object Settled {
    case object Ready extends Settled
    case object Stale extends Settled

    /** `initialize()` returned and the provider then reported `ERROR`; or, `reused`, the provider was already
      * registered elsewhere in this API, in `ERROR`, and no initialization ran.
      */
    final case class Error(message: String, reused: Boolean = false) extends Settled

    /** As [[Error]], for `FATAL`. */
    final case class Fatal(message: String, reused: Boolean = false) extends Settled
  }

  /** Cap on the scope-close `api.shutdown()`. The SDK's own shutdown waits a few seconds per executor before forcing
    * them down, so this only trips when a provider's `shutdown()` itself hangs.
    */
  val DefaultShutdownTimeout: Duration = 15.seconds

  /** One registration of `provider` in `domain`'s slot (the default slot for `None`), as the SDK bound it.
    *
    * @param reused
    *   the slot's state when the SDK reused a registration the provider already had elsewhere in this API, settled;
    *   `None` when this registration runs, or waits on, an `initialize()`
    * @param armed
    *   for the library's wrapper, the attempt and shutdown signal taken before the binding
    * @param foreignState
    *   for a foreign provider, the state the SDK holds for its registration; `None` once the slot no longer binds it
    */
  final class Registration private[ProviderRegistration] (
    api: OpenFeatureAPI,
    val bound: Bound,
    val domain: Option[String],
    val reused: Option[ProviderState],
    armed: Option[ManagedProvider.Armed],
    foreignState: () => Option[ProviderState]
  ) {

    /** The object the SDK binds. */
    def provider: OFFeatureProvider = bound.sdk

    /** This registration's `initialize()` outcome. A foreign provider's is read from the SDK's state for it. */
    def initOutcome: Task[Unit] =
      bound match {
        case Bound.Managed(_) =>
          ZIO
            .fromCompletableFuture(
              armed.fold(CompletableFuture.completedFuture(()))(_.attempt.outcome).thenApply[Unit](_ => ())
            )
            .mapError(ProviderCalls.unwrap)
        // Read from the SDK, as for no library-registered provider; slowly, since only an orphan's watcher waits on it.
        case Bound.Foreign(_) =>
          ZIO
            .succeed(foreignState())
            .repeat(
              Schedule.spaced(ForeignWatchPoll) *> Schedule.recurWhile[Option[ProviderState]](
                _.contains(ProviderState.NOT_READY)
              )
            )
            .flatMap {
              case Some(ProviderState.READY | ProviderState.STALE) => ZIO.unit
              case Some(other) => ZIO.fail(new GeneralError(s"Provider reported $other while it initialized"))
              case None        => ZIO.fail(new RegistrationSuperseded)
            }
            .withClock(Clock.ClockLive)
      }

    /** How this registration's own `initialize()` ended: `Some(true)` when it returned normally, `Some(false)` when it
      * threw, `None` until then. A reused registration runs none, and a task the SDK queued goes straight on to
      * `shutDownOld`, as it does after a normal return. Not the wrapper's current attempt, which a later registration
      * may have armed. `None` for a foreign provider, whose outcome no wrapper reports.
      */
    def initReturnedNormally: Option[Boolean] =
      if (reused.isDefined) Some(true)
      else
        armed.map(_.attempt.outcome).collect {
          case outcome if outcome.isDone => !outcome.isCompletedExceptionally
        }

    /** Whether this registration's own `initialize()` has yet to end: read from its outcome alone, so that the moment
      * this turns false [[initReturnedNormally]] says how it ended. False for a foreign provider, whose outcome no
      * wrapper reports.
      */
    def initializing: Boolean = reused.isEmpty && armed.exists(!_.attempt.outcome.isDone)

    /** Whether this registration has nothing left to do to `previous`: its `initialize()` threw, in which case the SDK
      * skips `shutDownOld`, or that shutdown has finished.
      */
    def released(previous: ManagedProvider): Boolean =
      initReturnedNormally.exists(returned => !returned || previous.shutDownFinished)

    /** Wait, bounded by `timeout`, for how the registration settled. Fails with the provider's initialization failure,
      * a `TimeoutException`, or [[RegistrationSuperseded]] when the slot was rebound meanwhile.
      *
      * The wait is one future that completes with the outcome, fails when the SDK shuts the registration down because a
      * later one replaced it, and times out by itself. Nothing in it needs interrupting, so it keeps its deadline
      * inside the swap's uninterruptible region, and the caller's own interrupt cannot cut it short there. `deadline`
      * arms the timeout on that future: a JDK timer by default, or a test's own.
      */
    def settle(timeout: Duration, deadline: InitDeadline = InitDeadline.default): Task[Settled] =
      reused match {
        case Some(state) => ZIO.attempt(checkBound()).as(fromReused(state))
        case None        =>
          bound match {
            case Bound.Managed(m) => settleManaged(m, armed.getOrElse(m.arm()), timeout, deadline)
            case Bound.Foreign(_) => settleForeign(timeout)
          }
      }

    private def settleManaged(
      provider: ManagedProvider,
      armed: ManagedProvider.Armed,
      timeout: Duration,
      deadline: InitDeadline
    ): Task[Settled] = {
      val startedAt = java.lang.System.nanoTime()
      ZIO
        .suspend {
          val outcome = new CompletableFuture[Unit]()
          // A STALE the provider reports while it initializes is what the SDK reports for the slot until that call
          // returns: the registration has settled, Stale.
          armed.attempt.stale.thenRun(() => outcome.complete(()): Unit): Unit
          armed.attempt.outcome.whenComplete { (_: Unit, error: Throwable) =>
            if (error == null) outcome.complete(()): Unit else outcome.completeExceptionally(unwrap(error)): Unit
          }
          armed.shutDown.thenRun { () =>
            if (!isBound) outcome.completeExceptionally(new RegistrationSuperseded): Unit
          }
          ZIO.fromCompletableFuture(deadline.arm(outcome, provider, timeout))
        }
        .mapError(ProviderCalls.unwrap)
        .mapError {
          case _: TimeoutException => new TimeoutException(s"Provider initialization exceeded $timeout")
          case other               => initFailure(other)
        }
        .zipRight(
          ZIO.attemptBlocking(
            fromSlot(awaitWritten(armed.attempt, provider, startedAt, timeout), provider.lastErrorMessage)
          )
        )
    }

    // Only for a provider registered with the API outside the library and not yet initialized there: no wrapper reports
    // its outcome, so the SDK's state for it is read until it leaves NOT_READY, within the deadline. Every provider the
    // library registers settles on its wrapper's outcome instead. Blocking and bounded, so it needs no interruption.
    private def settleForeign(timeout: Duration): Task[Settled] =
      ZIO.attemptBlocking {
        val start = java.lang.System.nanoTime()
        val limit = if (timeout == Duration.Infinity) Long.MaxValue else timeout.toNanos
        var state = foreignState()
        // Compared as an elapsed time, which cannot overflow as a deadline would for a very long timeout.
        while (state.contains(ProviderState.NOT_READY) && java.lang.System.nanoTime() - start < limit) {
          java.util.concurrent.locks.LockSupport.parkNanos(ForeignPoll.toNanos)
          state = foreignState()
        }
        state match {
          case None                          => throw new RegistrationSuperseded
          case Some(ProviderState.NOT_READY) => throw new TimeoutException(s"Provider initialization exceeded $timeout")
          case Some(other)                   => checkBound(); fromSlot(other, None)
        }
      }

    /** The SDK's state for this registration's slot. */
    def slotState: ProviderState = domain.fold(api.getClient())(d => api.getClient(d)).getProviderState

    // The SDK writes READY after `initialize()` returns, on the thread that called it, so a slot read in between is
    // still NOT_READY, and a starved host can stretch those few microseconds past any fixed bound. Until the write,
    // this registration is not published: an evaluation would get PROVIDER_NOT_READY. So the wait shares `timeout` with
    // the one for `initialize()`, and failing it is a timeout like a hung `initialize()`, which the SDK's late READY
    // recovers from. A provider that came up in another status has it announced after that write, and the wait covers
    // that as well.
    private def awaitWritten(
      call: ManagedProvider.Attempt,
      provider: ManagedProvider,
      startedAt: Long,
      timeout: Duration
    ): ProviderState = {
      val limit = if (timeout == Duration.Infinity) Long.MaxValue else timeout.toNanos
      // Read before the state, which then has the announced status.
      def unannounced = call.outcome.isDone && !provider.statusAnnounced.isDone
      var pending     = unannounced
      var state       = boundSlotState()
      while (state == ProviderState.NOT_READY || pending) {
        val elapsed = java.lang.System.nanoTime() - startedAt
        if (elapsed >= limit)
          throw new TimeoutException(
            s"Provider initialization exceeded $timeout: initialize() returned but the SDK has not published the " +
              "registration"
          )
        // The usual wait is microseconds, so it starts short; a long one should not spin.
        java.util.concurrent.locks.LockSupport.parkNanos(Math.min(MaxWritePollNanos, Math.max(20000L, elapsed / 10)))
        pending = unannounced
        state = boundSlotState()
      }
      state
    }

    // A rebind or the API's shutdown ends the wait: this slot's state is no longer this registration's. Read first and
    // check after: checked first, a rebind between the two would pass off the new provider's state as this one's.
    private def boundSlotState(): ProviderState = {
      val state = slotState
      checkBound()
      state
    }

    private def isBound: Boolean = (domain.fold(api.getProvider())(d => api.getProvider(d))) eq provider

    private def checkBound(): Unit = if (!isBound) throw new RegistrationSuperseded
  }

  /** Bind `provider` to `domain`'s slot, unless it holds it already, and classify the registration. Not interruptible:
    * it mutates SDK state.
    *
    * A registration of the library's wrapper whose `initialize()` still runs while no slot of the API holds it fails
    * with [[StillInitializing]] and binds nothing (see [[bind]]). With `shareInFlight` false, so does one whose call
    * another slot shares: a swap needs that, since its previous provider is shut down once the SDK sees the new one
    * initialized, and the SDK takes a call in flight elsewhere for that. `mayBind` is [[bind]]'s.
    */
  def register(
    api: OpenFeatureAPI,
    domain: Option[String],
    bound: Bound,
    shareInFlight: Boolean = true,
    reclaimForeign: Boolean = false,
    claimant: AnyRef = null,
    replacing: Option[ManagedProvider] = None,
    mayBind: () => Unit = () => ()
  ): Task[Registration] =
    ZIO.attemptBlocking {
      val armed = bound.managed.map(_.arm())
      // A slot that already holds it binds nothing, so nothing is shut down: another instance on this slot installed it.
      if (!shareInFlight && armed.exists(_.attempt.entered) && !holdsAlready(api, domain, bound))
        throw new StillInitializing(bound.sdk)
      // The SDK shuts the provider this binding replaces down once the call it leads to returns, unless another slot
      // still holds it: that shutdown is owed from here, so installing it again before it arrives is refused.
      val replaced = for {
        previous <- replacing
        call     <- armed.map(_.attempt.outcome)
        if !holdsAlready(api, domain, bound)
      } yield (previous, call)
      val owed = replaced.filterNot { case (previous, _) => heldOutside(api, domain, previous) }
      owed.foreach { case (previous, call) => previous.oweSdkShutDown(call) }
      // Another slot still holds it: the SDK decides once this call returns whether to shut its registration down, and
      // does if that slot has moved off it by then. A rollback that binds it again meanwhile is refused.
      val shared = replaced.filterNot(owed.contains)
      shared.foreach { case (previous, call) => previous.noteSharedReplacement(call) }
      try bind(api, domain, bound, reclaimForeign, claimant, armed, mayBind)
      catch {
        case e: Throwable =>
          owed.foreach { case (previous, call) => previous.withdrawSdkShutDown(call) }
          shared.foreach { case (previous, call) => previous.withdrawSharedReplacement(call) }
          throw e
      }
      val state  = domain.fold(api.getClient())(d => api.getClient(d)).getProviderState
      val reader = ProviderStateAccess.stateReader(api, domain.orNull, bound.sdk)
      // The SDK's state for the registration, read through its manager; without one the slot was rebound already.
      val foreignState: () => Option[ProviderState] = () => reader.map(_())
      // An `initialize()` this binding led to may already have returned, or thrown, when the slot is read: a slot not
      // NOT_READY is a reuse only when no call entered the armed attempt.
      val reused = bound.managed match {
        case Some(_) if armed.exists(_.attempt.entered) => None
        case _                                          => if (state == ProviderState.NOT_READY) None else Some(state)
      }
      // A reused registration runs no initialize(): the SDK decides the replaced provider's shutdown at once.
      if (reused.nonEmpty) shared.foreach { case (previous, call) => previous.sharedReplacementDecided(call) }
      new Registration(api, bound, domain, reused, armed, foreignState)
    }

  /** Whether a slot of `api` the library can see, other than `domain`'s, holds `provider`: the SDK then keeps the state
    * manager a binding over `domain` replaces registered, and skips its shutdown of `provider`.
    */
  private[internal] def heldOutside(api: OpenFeatureAPI, domain: Option[String], provider: ManagedProvider): Boolean =
    (domain.nonEmpty && ProviderStateAccess.boundIn(api, null, provider)) ||
      ApiInstances.boundInOtherSlot(api, provider, domain)

  /** Bind `bound` to `domain`'s slot, unless it holds that registration already. Throws what the SDK's binding throws.
    * `reclaimForeign` resets a stale attachment of the user's own provider too: a rollback restoring the registration
    * it replaced.
    *
    * The library's wrapper is refused with [[StillInitializing]], under the API's lock and before it binds, while an
    * `initialize()` of it runs and no slot of the API holds it: the SDK would give it a new registration and call
    * `initialize()` again alongside the one running. A slot that holds it shares the running call instead, unless this
    * binding, or the one that handed the SDK that call, replaces a provider in its own slot (a swap's, a rollback's):
    * it is refused the same way, since the SDK would shut that provider down once the call ends, even when it fails.
    *
    * `mayBind` refuses the binding by throwing. It runs before the library's own checks, under the API's write lock
    * when there is something to bind.
    */
  def bind(
    api: OpenFeatureAPI,
    domain: Option[String],
    bound: Bound,
    reclaimForeign: Boolean = false,
    claimant: AnyRef = null,
    armed: Option[ManagedProvider.Armed] = None,
    mayBind: () => Unit = () => ()
  ): Unit =
    if (holdsAlready(api, domain, bound)) mayBind()
    else bindSlot(api, domain, bound, reclaimForeign, claimant, armed, mayBind)

  private def bindSlot(
    api: OpenFeatureAPI,
    domain: Option[String],
    bound: Bound,
    reclaimForeign: Boolean,
    claimant: AnyRef,
    armed: Option[ManagedProvider.Armed],
    mayBind: () => Unit
  ): Unit = {
    val unqueued = () => { mayBind(); refuseSwappedOff(api, bound.sdk, claimant) }
    // Recorded under the API's lock as the last check passes, so a build on another slot sees it before this binding
    // lands; one that then throws leaves the record, which only makes a later binding there claim what it replaces.
    val record = () => ApiInstances.recordBinding(api, domain)
    bound match {
      // The library's wrapper outlives each registration of it: one whose last registration ended without a
      // successful replacement is still attached to it, and is reclaimed here, unless that registration still has
      // work queued on the wrapper.
      case Bound.Managed(wrapper) =>
        // The attempt this binding's initialize() comes into, armed before the binding: one that call has already
        // entered, or ended, reads as not queued.
        val attempt = armed.getOrElse(wrapper.arm()).attempt
        // The provider a build's binding claims, from the claim until the binding hands it over to the attempt.
        var claimed: OFFeatureProvider = null
        def release(): Unit            = if (claimed != null) {
          ApiInstances.releaseSwapOff(api, attempt, claimed)
          claimed = null
        }
        // The claimed provider marked as owed the SDK's shutdown, from the claim until the binding turns out to lead to
        // no initialize() of this attempt. Marked before the binding, as a swap's is: the SDK's thread may run the call,
        // and the shutdown after it, before the binding's own last step.
        var owed: ManagedProvider = null
        def withdraw(): Unit      = if (owed != null) {
          owed.withdrawSdkShutDown(attempt.outcome)
          owed = null
        }
        // Whether this binding holds the wrapper's events back: from its last check until it has recorded its call.
        var holding         = false
        def endHold(): Unit = if (holding) {
          holding = false
          wrapper.releaseEvents()
        }
        try
          ProviderStateAccess.bindReclaiming(
            api,
            domain.orNull,
            bound.sdk,
            () => refuseReclaim(api, wrapper),
            () => {
              unqueued()
              refuseUnheld(api, wrapper)
              refuseSharingAcrossReplacement(api, domain, wrapper)
              // Last, so a binding refused above takes no claim.
              if (claimant == null) claimed = claimReplaced(api, domain, attempt)
              claimed match {
                case managed: ManagedProvider if !heldOutside(api, domain, managed) =>
                  managed.oweSdkShutDown(attempt.outcome)
                  owed = managed
                case _ => ()
              }
              record()
              wrapper.holdEventsForBind()
              holding = true
            },
            // A registration bound NOT_READY leads to an initialize() of the wrapper: counted from here.
            (state, replacing, manager) => {
              wrapper.registered(manager, attempt)
              if (state == ProviderState.NOT_READY) {
                wrapper.submitted(attempt, replacing, manager)
                val previous = claimed
                claimed = null
                if (previous != null)
                  attempt.outcome
                    .whenComplete((_: Unit, _: Throwable) => ApiInstances.releaseSwapOff(api, attempt, previous)): Unit
                owed = null
                endHold()
              } else {
                // Not NOT_READY: a reuse, unless this binding's own initialize() already ran on the SDK's thread. That
                // call still leads to the SDK's shutdown of the provider it replaced, so the mark stays.
                if (attempt.entered) owed = null else withdraw()
                release()
                endHold()
              }
            }
          )
        catch {
          case e: Throwable =>
            withdraw()
            release()
            endHold()
            throw e
        }
      case Bound.Foreign(_) if reclaimForeign =>
        ProviderStateAccess.bindReclaiming(api, domain.orNull, bound.sdk, () => (), () => { unqueued(); record() })
      // The user's own provider: the SDK's binding, as the user would make it. No wrapper reports its initialize(),
      // so a build binding it checks for a claim on the provider it replaces but holds none.
      case Bound.Foreign(_) =>
        ProviderStateAccess.bindGuarded(
          api,
          domain.orNull,
          bound.sdk,
          () => {
            unqueued()
            if (claimant == null) refuseReplacingClaimed(api, domain)
            record()
          }
        )
    }
  }

  // A build's binding that replaces a provider in its own slot moves that slot off it, as a swap does, and the SDK
  // queues the provider's shutdown until the binding's initialize() returns. So it claims the provider as a swap would,
  // and is refused, as a swap is, while another slot's swap or build in flight is moving off it, or a registration that
  // replaced it is still initializing: a rollback to it would bind it again under a new state manager, which a queued
  // shutdown would close while the slot serves it, and a second shutdown would be queued under the same manager. Under
  // the API's lock. The provider claimed, or `null` when the binding replaces none.
  private def claimReplaced(api: OpenFeatureAPI, domain: Option[String], claimant: AnyRef): OFFeatureProvider =
    replacedBy(api, domain).fold[OFFeatureProvider](null) { previous =>
      if (!ApiInstances.claimSwapOff(api, claimant, domain, previous)) throw ShutdownQueued.replacing(previous)
      // Checked once claimed, as a swap checks it: a timed-out swap records the shutdown it left queued before it drops
      // its claim.
      if (ApiInstances.shutdownQueued(api, previous)) {
        ApiInstances.releaseSwapOff(api, claimant, previous)
        throw ShutdownQueued.replacing(previous)
      }
      previous
    }

  private def refuseReplacingClaimed(api: OpenFeatureAPI, domain: Option[String]): Unit =
    replacedBy(api, domain).foreach { previous =>
      if (!ApiInstances.mayClaimSwapOff(api, domain, previous) || ApiInstances.shutdownQueued(api, previous))
        throw ShutdownQueued.replacing(previous)
    }

  // The provider of the slot's own that binding `domain`'s slot now replaces, whose shutdown the SDK queues. A named
  // slot that shares the default slot's manager replaces it too when the library bound it there: the SDK leaves that
  // manager while the default slot holds it, but shuts it down if the default slot moves off it first.
  private def replacedBy(api: OpenFeatureAPI, domain: Option[String]): Option[OFFeatureProvider] =
    domain match {
      case Some(d) if !ProviderStateAccess.replacesProvider(api, d) =>
        Some(api.getProvider(d)).filter(p =>
          ApiInstances.bindingRecorded(api, d) && (p eq api.getProvider()) && !p.isInstanceOf[NoOpProvider]
        )
      case _ =>
        if (ProviderStateAccess.replacesProvider(api, domain.orNull))
          Some(domain.fold(api.getProvider())(api.getProvider))
        else None
    }

  // Under the API's lock, so the swap's own binding, which takes the claim, cannot slip between this check and this
  // binding.
  private def refuseSwappedOff(api: OpenFeatureAPI, provider: OFFeatureProvider, claimant: AnyRef): Unit =
    unheldWithShutdownQueued(api, provider, claimant).foreach(e => throw e)

  /** The refusal of binding `provider` now, if it would meet a shutdown of it the SDK has queued: no slot holds it, and
    * another instance's swap is moving off it, or a registration that replaced it, still initializing, holds it (for
    * the library's wrapper, of the provider it wraps too). The SDK keys that shutdown by the state manager the provider
    * had then: held by a slot, the binding reuses that manager, which the shutdown then finds registered and leaves;
    * held by none, the binding gets a new manager, and the shutdown closes the provider under it. The claim of
    * `claimant` (the swapping instance, or `null`) is its own, so a rollback to the provider its own swap moved off
    * binds. That also covers a wrapper the SDK still owes the shutdown it queued when a registration that has since
    * returned replaced it; with `untilSdkShutdown` false, only a registration still initializing counts, for a caller
    * about to wait, bounded, for that shutdown.
    */
  def unheldWithShutdownQueued(
    api: OpenFeatureAPI,
    provider: OFFeatureProvider,
    claimant: AnyRef
  ): Option[ShutdownQueued] = unheldWithShutdownQueued(api, provider, claimant, untilSdkShutdown = true)

  def unheldWithShutdownQueued(
    api: OpenFeatureAPI,
    provider: OFFeatureProvider,
    claimant: AnyRef,
    untilSdkShutdown: Boolean
  ): Option[ShutdownQueued] = {
    val underlying = provider match {
      case wrapper: ManagedProvider => List(wrapper, wrapper.delegate)
      case raw                      => List(raw)
    }
    if (ProviderStateAccess.boundIn(api, null, provider) || ApiInstances.boundInAnySlot(api, provider)) None
    else if (underlying.exists(ApiInstances.swappedOffByAnother(api, _, claimant)))
      Some(ShutdownQueued.swappedOff(provider))
    else if (
      underlying.exists(p =>
        if (untilSdkShutdown) ApiInstances.shutdownQueued(api, p) else ApiInstances.replacedByInitializing(api, p)
      )
    ) Some(ShutdownQueued.replaced(provider))
    else None
  }

  // The SDK reuses a registration only from a slot that holds the provider; for any binding no slot holds it starts a
  // new call. A wrapper still attached is no evidence of a holder: the SDK's shutDownOld may detach it between this
  // check and the SDK's own, which then attaches it and starts a second call alongside the running one.
  private def refuseUnheld(api: OpenFeatureAPI, wrapper: ManagedProvider): Unit =
    if (
      wrapper.initUnfinished && !ProviderStateAccess.boundIn(api, null, wrapper) &&
      !ApiInstances.boundInAnySlot(api, wrapper)
    ) throw new StillInitializing(wrapper)

  // The SDK runs one task per binding, each with its own slot's previous provider. A task that makes the call and sees
  // it throw keeps that previous provider; a task that finds the call made by another shuts it down, even when the call
  // threw. So a call is not shared across a binding that replaces a provider in its slot, in either order, while it is
  // unfinished: the replacing binding's task may not be the one that makes it, and the replacing registration's
  // previous provider would then be shut down although it failed, or after a rollback has bound it again. Which task
  // entered a call is not observable, so the whole unfinished call is refused, not only a queued one. Under the API's
  // lock.
  private def refuseSharingAcrossReplacement(
    api: OpenFeatureAPI,
    domain: Option[String],
    wrapper: ManagedProvider
  ): Unit =
    if (
      wrapper.replacingInitUnfinished ||
      (wrapper.initUnfinished && ProviderStateAccess.replacesProvider(api, domain.orNull))
    ) throw new StillInitializing(wrapper)

  // A dead registration's `initialize()` still running would run alongside the one this binding starts; the SDK's
  // shutdown of a wrapper, queued until the registration that replaced it initializes and run after that, would close
  // it once bound.
  private def refuseReclaim(api: OpenFeatureAPI, wrapper: ManagedProvider): Unit =
    if (wrapper.initUnfinished) throw new StillInitializing(wrapper)
    else if (ApiInstances.shutdownQueued(api, wrapper)) throw ShutdownQueued.replaced(wrapper)

  /** Whether `domain`'s slot already holds this registration, so binding it again adds nothing. It would add a task on
    * the SDK's executor, with the registration as both new and old: run after a swap rebinds the slot, that task shuts
    * the provider down, and for one still initializing it fires a `PROVIDER_READY` early.
    *
    * The SDK answers an unbound domain with the default slot's provider, so a provider the default slot holds may not
    * be in the domain's slot at all: that one is bound, and while the default slot holds it no task can shut it down.
    * The API's own no-op provider needs the binding too: its manager has never initialized it.
    */
  private def holdsAlready(api: OpenFeatureAPI, domain: Option[String], bound: Bound): Boolean = {
    val default = api.getProvider()
    val slot    = domain.fold(default)(d => api.getProvider(d))
    (domain.isEmpty || (slot ne default)) && !slot.isInstanceOf[NoOpProvider] && Bound.alreadyBound(slot, bound)
  }

  /** Register `provider` and wait for its outcome, succeeding with how it settled; see [[Registration.settle]]. */
  def registerAndAwait(
    api: OpenFeatureAPI,
    domain: Option[String],
    provider: Bound,
    timeout: Duration,
    deadline: InitDeadline = InitDeadline.default
  ): Task[Settled] =
    registerThenAwait(api, domain, provider, timeout, deadline)(ZIO.unit)

  /** [[registerAndAwait]], running `afterRegister` once the slot binds `provider` and before the wait. The build uses
    * it to attach its event bridge to a slot that already holds the new provider. `mayBind` is [[bind]]'s.
    */
  def registerThenAwait[R](
    api: OpenFeatureAPI,
    domain: Option[String],
    provider: Bound,
    timeout: Duration,
    deadline: InitDeadline = InitDeadline.default,
    mayBind: () => Unit = () => ()
  )(afterRegister: ZIO[R, Throwable, Unit]): ZIO[R, Throwable, Settled] =
    register(api, domain, provider, mayBind = mayBind).flatMap(r => afterRegister *> r.settle(timeout, deadline))

  private def fromReused(state: ProviderState): Settled = state match {
    case ProviderState.READY => Settled.Ready
    case ProviderState.STALE => Settled.Stale
    case ProviderState.FATAL =>
      Settled.Fatal(
        s"Provider was already registered in this API in state $state; no initialization ran",
        reused = true
      )
    case other =>
      Settled.Error(
        s"Provider was already registered in this API in state $other; no initialization ran",
        reused = true
      )
  }

  // The longest pause between reads of the slot while waiting for the SDK's write after `initialize()`.
  private val MaxWritePollNanos = 10000000L

  // How often a foreign provider's state is read while the SDK initializes it: by a settle, and by an orphan's watcher.
  private val ForeignPoll      = 10.millis
  private val ForeignWatchPoll = 100.millis

  private def fromSlot(state: ProviderState, message: Option[String]): Settled = state match {
    case ProviderState.STALE => Settled.Stale
    case ProviderState.ERROR => Settled.Error(message.getOrElse("Provider reported ERROR once initialize() returned"))
    case ProviderState.FATAL => Settled.Fatal(message.getOrElse("Provider reported FATAL once initialize() returned"))
    case ProviderState.READY => Settled.Ready
    // Both callers wait for the slot to leave NOT_READY first.
    case ProviderState.NOT_READY => throw new IllegalStateException("A slot still NOT_READY has not settled")
  }

  private def unwrap(error: Throwable): Throwable = error match {
    case c: java.util.concurrent.CompletionException if c.getCause != null => c.getCause
    case other                                                             => other
  }

  private def initFailure(e: Throwable): Throwable = e match {
    case timeout: TimeoutException                                           => timeout
    case superseded: RegistrationSuperseded                                  => superseded
    case of: OpenFeatureError if of.getErrorCode == ErrorCode.PROVIDER_FATAL =>
      new FatalError(Option(of.getMessage).getOrElse("")).initCause(of)
    case other =>
      new GeneralError(Option(other.getMessage).getOrElse(other.getClass.getSimpleName)).initCause(other)
  }

  /** The API-shutdown scope finalizer, bounded by `timeout` through [[Timeouts.boundedFinalizer]]. Scope finalizers run
    * uninterruptibly, so `.interruptible` is what lets the timeout abandon a hung shutdown at all; `.disconnect` lets
    * the blocking call keep running in the background, and its eventual outcome is still logged. The whole thing runs
    * on a daemon fiber: a finalizer running because its fiber was interrupted (the normal application-shutdown path)
    * carries that pending interrupt, which would otherwise fire on entering the interruptible region and skip
    * `api.shutdown()` altogether.
    */
  def boundedApiShutdown(api: OpenFeatureAPI, timeout: Duration = DefaultShutdownTimeout): UIO[Unit] =
    Timeouts
      .boundedFinalizer(
        ZIO
          .attemptBlocking { ApiInstances.forgetBindings(api); api.shutdown() }
          .tapErrorCause(c => ZIO.logWarningCause("OpenFeature API shutdown failed", c)),
        timeout
      )(ZIO.logWarning(s"OpenFeature API shutdown exceeded $timeout; closing the scope without waiting for it"))
      .unit

  /** A single provider's `shutdown()`, bounded and best-effort, with the same daemon-fiber shape as
    * [[boundedApiShutdown]] so it also runs from a finalizer carrying a pending interrupt. A failure or timeout is
    * logged under `label`, never raised: the provider is out of service either way. An abandoned call keeps running, so
    * a later `api.shutdown()` may call the same provider's `shutdown()` while it is still in progress. A wrapper shut
    * down here while it is still bound to its slot (a failed build's, the async init watchdog's) is shut down again by
    * the SDK, at `api.shutdown()` or when a later registration replaces it, and absorbs that second call: the SDK has
    * no way to unbind a provider without that. A provider the user registered has no wrapper to absorb that call, so it
    * comes here only once no slot holds it. A wrapper shut down here keeps any shutdown the SDK still owes it: that
    * call still comes, and installing the wrapper again stays refused until it has.
    */
  def boundedProviderShutdown(
    provider: OFFeatureProvider,
    label: String,
    timeout: Duration = DefaultShutdownTimeout
  ): UIO[Unit] =
    Timeouts
      .boundedFinalizer(
        ProviderCalls
          .blocking(provider match {
            case wrapper: ManagedProvider => wrapper.shutDownByLibrary()
            case other                    => other.shutdown()
          })
          .tapErrorCause(c => ZIO.logWarningCause(s"$label: provider shutdown failed", c)),
        timeout
      )(ZIO.logWarning(s"$label: provider shutdown exceeded $timeout; not waiting for it"))
      .unit

  /** Run `provider`'s initialization again when its registration in `domain`'s slot (the default slot for `None`) is
    * `ERROR` because its last `initialize()` failed, or when the library shut its wrapper down since that call started
    * (the init watchdog does): the SDK would otherwise reuse that registration and never call `initialize()` again.
    * Anything else — another provider in the slot, `FATAL`, a provider that is initializing or initialized once and not
    * shut down since — is left alone. Fails with what `initialize()` throws, with `StillInitializing` while a shut-down
    * provider's earlier `initialize()` has not settled, or a `TimeoutException` after `timeout`.
    *
    * A retry outlives its timeout and may wait behind another, so it is refused rather than run when its provider's
    * wrapper was shut down after the retry began, and fails with an `IllegalStateException` when `closing` reads true:
    * the provider is never initialized again once its owner has let it go.
    */
  def retryFailedInitialization(
    api: OpenFeatureAPI,
    domain: Option[String],
    provider: OFFeatureProvider,
    timeout: Duration,
    closing: () => Boolean
  ): Task[Unit] =
    Timeouts.failAfter(
      ProviderCalls.blocking {
        // The slot's manager holds the provider's wrapper, when the library registered it. The count is read before
        // `closing`: a retry that finds the flag unset counted before the close's shutdown, which then fences it.
        val fenced = ManagedProvider.existing(provider).map(m => (m, m.shutdownsReceived))
        if (closing())
          throw new IllegalStateException("the registry is closing; its providers are not initialized again")
        fenced match {
          case Some((wrapper, seen)) => retryWrapped(api, domain.orNull, wrapper, seen)
          case None                  => ProviderStateAccess.retryFailedInit(api, domain.orNull, provider)
        }
      }.disconnect,
      timeout,
      new TimeoutException(s"Provider initialization exceeded $timeout")
    )

  /** The retry of a wrapper's registration in `domain`'s slot (null: the default slot), decided when the wrapper had
    * received `seen` shutdowns. A registration whose wrapper was shut down since its last `initialize()` started, or
    * whose provider came up in `ERROR` and has not recovered, is reset and initialized again, unless that `shutdown()`
    * or an `initialize()` of the wrapper is still running, or another shutdown has arrived since `seen`: the retry then
    * fails and leaves the registration as it is. Returns once the slot has the status the provider came up with.
    */
  private[openfeature] def retryWrapped(
    api: OpenFeatureAPI,
    domain: String,
    wrapper: ManagedProvider,
    seen: Long
  ): Unit = {
    wrapper.unlessShutDownSince(seen)(
      ProviderStateAccess.retryFailedInit(
        api,
        domain,
        wrapper,
        shutDownSinceInit = () => wrapper.shutDownInCycle || wrapper.cameUpInError,
        refuseReset = () =>
          if (wrapper.shutdownsReceived != seen) Some(new ManagedProvider.ShutDownBeforeInitialize(wrapper.delegate))
          else if (wrapper.shutDownRunning) Some(ManagedProvider.stillShuttingDown(wrapper))
          else if (wrapper.initsInFlightAnywhere > 0) Some(new StillInitializing(wrapper))
          else None,
        resetQuietly = reset => wrapper.resettingRegistration(reset())
      )
    )
    // The slot has the status the provider came up with before a client is built on it.
    wrapper.statusAnnounced.get()
  }

  /** How long a failure path the caller is waiting on gives the failed provider's `shutdown()`: the initialization
    * budget the caller already granted that provider, capped at [[DefaultShutdownTimeout]].
    */
  def failedProviderShutdownTimeout(initTimeout: Duration): Duration =
    initTimeout.min(DefaultShutdownTimeout)

  /** A provider's `initialize()` run by us rather than by the SDK, failing with a `TimeoutException` after `timeout`.
    * `.disconnect` lets the timeout fire although a blocking `initialize()` cannot be interrupted; the call may keep
    * running in the background, and a failure it reports after the timeout is still logged. It makes the call the SDK
    * makes, `initialize(context, domain)`, with a `null` domain for the default slot.
    */
  def boundedInitialize(
    provider: OFFeatureProvider,
    context: OFEvaluationContext,
    domain: Option[String],
    timeout: Duration
  ): Task[Unit] =
    Timeouts.failAfter(
      ProviderCalls
        .blocking(provider.initialize(context, domain.orNull))
        .tapError(e => ZIO.logWarning(s"provider initialize failed: $e"))
        .disconnect,
      timeout,
      new TimeoutException(s"Provider initialization exceeded $timeout")
    )

}
