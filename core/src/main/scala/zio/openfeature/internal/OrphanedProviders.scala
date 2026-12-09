package zio.openfeature.internal

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider => OFFeatureProvider,
  OpenFeatureAPI,
  ProviderStateAccess
}
import zio._

/** Providers that a timed-out swap or rollback left registered nowhere, until the registration that replaced them
  * settles.
  *
  * The SDK binds a new provider to the slot before its `initialize()` runs, and shuts the provider it replaced down
  * only once that `initialize()` returns normally. A swap that times out leaves the previous provider held by nothing
  * but that pending call, and a rollback that times out leaves the failed provider the same way: if the call later
  * fails, or never finishes, nothing shuts the replaced provider down, and the API's own shutdown cannot reach it. Each
  * entry awaits the new registration's `initialize()` outcome, which the registered [[ManagedProvider]] reports
  * directly, and settles once:
  *   - it returned: the SDK then shuts the previous provider down (`shutDownOld`, on its own executor), which the
  *     wrapper signals ([[ManagedProvider.shutDownSignal]]); one the SDK has not shut down within its own executor
  *     bound is shut down here, so a wedged SDK thread does not keep its resources. The SDK's call is still certain to
  *     come (it is keyed by the state manager the provider had, which no slot holds any more), so the provider stays
  *     marked as owed it and installing it again is refused until it lands. A foreign previous provider is left to the
  *     SDK.
  *   - it threw: the previous provider is shut down here. A call the SDK had not started when the provider it
  *     initializes was shut down fails this way too, without reaching that provider.
  *   - neither when the owner shuts down or its scope closes: the previous provider is shut down here. An
  *     `initialize()` that ignores the SDK's interrupt and succeeds after that gets it shut down by the SDK as well.
  *     That call is a no-op on the wrapper only while no new cycle has started, so the provider stays marked as owed
  *     it: installing it again, in any instance on any API, is refused until the call lands or the `initialize()`
  *     throws.
  *
  * A previous provider a slot the library can see held when the entry was recorded, or holds when it settles, the
  * default one or an instance's, is left alone in all of these: a sibling instance serves the library's wrapper from
  * that slot, or the user registered the provider there, and its shutdown is the SDK's, with the API or when that slot
  * lets go of it. If that slot's replacement then fails, nothing shuts it down, as for any provider the SDK replaces
  * with one that fails.
  *
  * Only an instance that owns its API records entries: a provider of a shared API may serve sibling clients.
  */
final private[openfeature] class OrphanedProviders(api: OpenFeatureAPI, probe: LifecycleProbe = LifecycleProbe.none) {
  import OrphanedProviders.Entry

  // An entry leaves the list once it is settled, so a settle still in progress can be waited for. It leaves only after
  // its `settled` has run, so the instance's record never holds an entry the list has dropped.
  private val entries = new AtomicReference[List[Entry]](Nil)

  /** The previous providers the entries will shut down unless the SDK does (no slot the library could see held them
    * when recorded), for a model replay.
    */
  def pendingShutdowns: List[OFFeatureProvider] = entries.get().filterNot(_.heldWhenRecorded).map(_.previous.sdk)

  // Completed by `resolveAll`: cuts short a settle's wait for the SDK's own shutdown, which runs uninterruptibly.
  private val closing = new java.util.concurrent.CompletableFuture[AnyRef]()

  /** Watch `incoming`, the registration of the provider that replaced `previous` in a swap or rollback that timed out.
    * `settled` runs once the entry has settled, before the entry leaves the list and before a wait for it ends.
    */
  def record(
    previous: Bound,
    previousName: String,
    incomingName: String,
    incoming: ProviderRegistration.Registration,
    settled: UIO[Unit]
  ): UIO[Unit] =
    for {
      done <- Promise.make[Nothing, Unit]
      entry = new Entry(
        previous,
        previousName,
        incomingName,
        incoming,
        done,
        settled,
        heldByVisibleSlot(previous)
      )
      _ <- ZIO.succeed(entries.updateAndGet(entry :: _))
      // A watcher that starts after a resolve has claimed the entry settles nothing.
      // Settling is uninterruptible, so a resolve that interrupts the watcher waits for a settle already under way. The
      // wait itself must stay interruptible whatever region the caller is in, since a fork inherits it: a rollback records
      // from inside the swap's uninterruptible region, and the call may never run, so only a resolve can end this wait.
      fiber <- incoming.initOutcome.interruptible.exit
        .flatMap(outcome => settle(entry, if (outcome.isInterrupted) None else Some(outcome.isSuccess)).uninterruptible)
        .forkDaemon
      _ <- ZIO.succeed(entry.watcher.set(Some(fiber)))
    } yield ()

  /** Waits for a settle of an entry for `provider` already under way, so a swap that installs it again sees that entry
    * gone rather than refusing over it.
    */
  def awaitSettling(provider: ManagedProvider): UIO[Unit] =
    ZIO.foreachDiscard(entries.get.filter(e => (e.previous.sdk eq provider) && e.claimed.get()))(_.done.await)

  /** Settle every entry now: those whose new provider has not initialized get their previous provider shut down.
    *
    * Every caller (`shutdown`, the scope finalizer) holds `swapLock`, as does every `record`, so interrupting the
    * watcher already waits out a settle it has started: that settle is uninterruptible, and `interrupt` returns once
    * the fiber has ended. Either the watcher settled the entry or the `settle` below claims it. The final `done.await`
    * covers a settle racing from outside the lock; no caller does that today, but one added outside the lock relies on
    * it.
    */
  def resolveAll: UIO[Unit] =
    ZIO.succeed(closing.complete(null)) *>
      ZIO.foreachDiscard(entries.get)(entry =>
        ZIO.foreachDiscard(entry.watcher.get)(_.interrupt) *> settle(entry, observed = None) *> entry.done.await
      )

  /** `observed`: how the watcher saw the incoming `initialize()` end, returned (`Some(true)`) or threw (`Some(false)`),
    * or `None` when it was cut short by a forced resolve. How the call actually stands, as its wrapper reports it, wins
    * over that: a watcher interrupted by a resolve has not seen the call end, and a call that ended before the resolve
    * has.
    */
  private def settle(entry: Entry, observed: Option[Boolean]): UIO[Unit] =
    ZIO
      .succeed(entry.claimed.compareAndSet(false, true))
      .flatMap { won =>
        val initialized = entry.incoming.initReturnedNormally.orElse(observed)
        ZIO.when(won)(
          probe.at(
            LifecycleProbe.Point.OrphanResolved(entry.previous.sdk, entry.incoming.provider)
          ) *> (if (entry.heldWhenRecorded || heldByVisibleSlot(entry.previous))
                  ZIO.logDebug(
                    s"setProvider: leaving '${entry.previousName}': a slot of the API holds it, or did when it was replaced"
                  )
                else
                  initialized match {
                    case Some(true) =>
                      entry.previous.managed match {
                        // A foreign previous provider's shutdown is the SDK's, trusted as before.
                        case None    => ZIO.unit
                        case Some(m) =>
                          // The SDK shuts it down right after the incoming `initialize()` returns, on its executor.
                          m.awaitShutDown(OrphanedProviders.SdkShutDownWait, closing) *>
                            ZIO.unless(m.shutDownInCycle)(
                              ZIO.logWarning(
                                s"'${entry.incomingName}' initialized but the OpenFeature SDK has not run its queued " +
                                  s"shutdown of '${entry.previousName}' within ${OrphanedProviders.SdkShutDownWait.toSeconds}s; " +
                                  s"shutting it down here. Installing '${entry.previousName}' again fails until the SDK's shutdown runs"
                              ) *> shutDown(entry)
                            )
                      }
                    case Some(false) =>
                      ZIO.logWarning(
                        s"setProvider: '${entry.incomingName}' failed to initialize; shutting down '${entry.previousName}', " +
                          "the provider it replaced, which the OpenFeature SDK no longer holds. The status stays Error until " +
                          "a later setProvider succeeds"
                      ) *> shutDown(entry)
                    case None =>
                      ZIO.logWarning(
                        s"shutting down the previous provider '${entry.previousName}': '${entry.incomingName}' replaced it " +
                          "in a swap or rollback that timed out and has not finished initializing"
                      ) *> shutDown(entry)
                  }).ensuring(
            // `settled` drops the instance's record of the entry before the entry leaves the list: a swap that finds no
            // settle of it to wait for then finds no record to refuse it over either. Until then a swap of the provider
            // waits for `done`, so none starts before the drop is recorded.
            entry.settled *>
              probe.at(
                LifecycleProbe.Point.OrphanDropped(entry.previous.sdk, entry.incoming.provider)
              ) *>
              ZIO.succeed(entries.updateAndGet(_.filterNot(_ eq entry))) *> entry.done.succeed(())
          )
        )
      }
      .unit

  // A slot that holds it keeps its registration, which the SDK shuts down when that slot lets go of it or with the API:
  // a wrapper an instance on another slot serves, or one the user registered. Only the library binds a wrapper, and
  // only in the slot of an instance built on this API, so for one these are every slot that can hold it.
  private def heldByVisibleSlot(previous: Bound): Boolean =
    ProviderStateAccess.boundIn(api, null, previous.sdk) || ApiInstances.boundInAnySlot(api, previous.sdk)

  // What the SDK's own `shutDownOld` does: release it from the global registry, shut it down and detach its events,
  // which also lets it be registered again. The wrapper reaches the provider's `shutdown()` once per cycle.
  private def shutDown(entry: Entry): UIO[Unit] =
    ProviderRegistration.boundedProviderShutdown(
      entry.previous.sdk,
      "setProvider (provider a timed-out swap or rollback left behind)"
    ) *>
      ZIO
        .attemptBlocking {
          EventProviderAccess.deregisterGlobalProvider(api, entry.previous.sdk)
          EventProviderAccess.detach(entry.previous.sdk)
        }
        .catchAllCause(c =>
          ZIO.logWarningCause(
            s"setProvider: releasing '${entry.previousName}' from the OpenFeature API failed; registering it again " +
              "may fail with 'already attached'",
            c
          )
        )
}

private[openfeature] object OrphanedProviders {

  // How long the SDK's own shutdown of a replaced provider is waited for: its executor's bound.
  private[openfeature] val SdkShutDownWait = 3.seconds

  def apply(api: OpenFeatureAPI, probe: LifecycleProbe = LifecycleProbe.none): OrphanedProviders =
    new OrphanedProviders(api, probe)

  final private class Entry(
    val previous: Bound,
    val previousName: String,
    val incomingName: String,
    val incoming: ProviderRegistration.Registration,
    val done: Promise[Nothing, Unit],
    val settled: UIO[Unit],
    // Read when recorded: a slot that lets go of it later, or the API's shutdown, leaves its shutdown to the SDK.
    val heldWhenRecorded: Boolean
  ) {
    val claimed = new AtomicBoolean(false)
    val watcher = new AtomicReference[Option[Fiber.Runtime[Nothing, Unit]]](None)
  }
}
