# Registry and shared-API model

`Registry.tla` is a TLA+ model of one `OpenFeatureAPI` shared by several `FeatureFlagsLive` instances on several
domains: the registry topology (`FeatureFlagRegistry`, one client per domain, the registry owning the API) and the
shared-API topology (several layers on one API, one of them owning it). It checks the ownership rules the design
record lists (`docs/design/lifecycle.md`, #652): who tears the API down, which provider is shut down by whom and how
often, one client per domain under the registry's semaphore, and that a provider bound to a second domain is one
registration the library never shuts down.

```sh
../fetch-tools.sh   # the jars CI pins
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config Registry.cfg Registry.tla
python3 mutants.py tla2tools.jar
```

`Registry.cfg` has two instances, three domains (the default slot and two more, so a build can reuse a provider from a
slot that is neither its own nor the default), two providers and two swaps, with every optional branch on: 412102
distinct states, a few seconds. CI runs it, and the mutants, in the `tlc` job of `formal.yml` on every pull request
that touches the model or the code it maps. `-deadlock` turns off TLC's deadlock check, as for the lifecycle model: a
registry whose clients have all closed, or an API torn down, has no action enabled and is not an error.

The constant `Branches` turns three branches on, each off when it is left out:

- `deferred`: the SDK runs a shutdown it decided later than the outcome that decided it (`defer`, `SdkShutOld`);
- `reuse`: an API an owner tore down is built on again (`ApiReuse`);
- `retryTimeout`: a registry retry with another provider may time out (`BuildTimeout`).

`Registry.cfg` turns all three on, `Builds.cfg` `retryTimeout`, whose rebinding needs a third instance,
the generator (`Generate.cfg.in`) `reuse` and `retryTimeout`, and `Concurrent.cfg` none. The trace check turns all
three on.

## Composition with the lifecycle model

The model is coarse on purpose. Each instance's swap protocol (the gate, the outcome, the rollback, the orphans, the
bridge) is abstracted to a phase, `absent`, `checking`, `building`, `open` or `closed` (and, for a registry build that
failed, `failed`, then `evicted`), and a swap to its steps
(`SwapStart`, then `SwapDone`, or `SwapFailMark` and `SwapFail`, or `SwapTimeout` and, later, `InitSettle`). That protocol is checked for one instance by `formal/lifecycle`, whose
per-instance invariants hold for each instance here by that check; this model adds what one instance cannot show: the
API's single owner, the SDK's one state manager per provider across slots, the registry's one promise per domain,
and who shuts down the provider a timed-out swap replaced, of an instance that owns its API or of a registry's client.
The two models compose by assumption, not by TLC: nothing here re-checks a swap's internals, and nothing there has a
second instance.

## Actions and the code

| Action | Code |
|:--|:--|
| `Lookup(i, d)` | `FeatureFlagRegistryLive.memoizedClient`: the promise for `d` is in `clients` (or `defaultRef`), so the caller awaits it. The registry keeps a client's promise until the registry closes, so a client shut down on its own is what later callers get; a failed build's until `Evict` |
| `Check(i, d)` | `memoizedClient`: `lock.withPermit`, no promise for `d` (none yet, or a failed build's evicted: a retry, which is another instance): insert one. The semaphore is held from the lookup to the insert, which is what makes two callers of one domain one build. The insert and the fork of the build are one uninterruptible section, so no step ends between `Check` and `Create`: an interrupt of the caller lands while it waits for the semaphore, before `Check`, or on the promise, after `Create`, and is a stutter in both places |
| `Create(i, p, own)` | the build, outside the semaphore: `buildClient` picks the domain's provider (`providers(d)`, or the default provider), `ProviderRegistration.register` binds it to the slot. The SDK reuses the state manager of a provider it has registered (`ProviderRepository.isStateManagerRegistered`), so a second domain holds the same wrapper, still `Bound.Managed` and guarded by `ApiInstances.heldByAnother`; only a provider the user registered, in the target or default slot, is `Bound.Foreign` (`Bound.of`, `ProviderStateAccess.boundIn`). `own`: `FeatureFlagsLive.ownsApi`, true for the sole-owner factories, false for a registry client (`addShutdownFinalizer = false`) and for a layer on a shared API. A retry finds the slot holding the failed build's provider, left running for it: the same provider is initialized again first (`ProviderRegistration.retryFailedInitialization`) and bound as before; another one replaces it in the slot (`replaced`), and the replaced one keeps its registration until the SDK or the library ends it. Refused, as the next row has it, of a provider the SDK has still to shut down (`queued`), and while the owner tears the API down (`tearingDown`, `ApiInstances.registerUnlessTornDown`) |
| `CreateRefused(i, p)` | the build's binding refused before it binds (`ProviderRegistration.bind`'s `refuseUnheld`, under the API's lock): `p`'s `initialize()` from a timed-out build or swap still runs (`pending`) and no slot holds it, so the SDK would start a second call. The build fails with `ProviderInitializationFailed(StillInitializing)` and nothing bound, and a registry evicts its promise; a binding into a slot that shares the running call is outside the model. Or `ShutdownQueued` (`refuseSwappedOff`, `claimReplaced`): `p` has a shutdown queued and no slot holds it (`SwappedOffUnheld`, `ReplacedUnheld`), or a retry with another provider would move its slot off one a swap or a retry in flight is moving off (`MovingOff`). Or `p` is one the SDK has decided to shut down and not yet has (`queued`, `ManagedProvider.sdkShutDownOwed`). Or the API's owner is tearing it down (`tearingDown`): the build fails with an `IllegalStateException` before it registers. See *The SDK's queued shutdown* below |
| `Complete(i, defer)` | `runBuild`: `lock.withPermit(... promise.succeed(client))`. Its provider initialized, so the SDK's `shutDownOld` shuts down a provider it replaced in the slot that no slot holds any more, now or, with `defer`, later (`SdkShutOld`) |
| `BuildFail(i)` | `buildClient`: `awaitReady` failed; `releaseReplacedFailure` ran first (`ReleaseReplaced`, its guard here), then the failed client is kept in `lastFailed` and its child scope closes. Its provider is left running and in its slot, unmarked, so a retry can initialize it again |
| `BuildTimeout(i, shut)` | a registry build whose provider is still initializing at `initTimeout`: the async build's watchdog marks the client Fatal and shuts the provider down (`shut`, `escalateInitTimeout`), or `awaitReady` runs out first and shuts nothing. The build fails, its provider left in its slot, and its `initialize()` keeps running (`pending`). With `retryTimeout` the build may be a retry with another provider: the provider it replaced then waits on the call that still runs, and binding it is refused until that call settles (`Waiting`). The code's next retry of that domain with the same provider is outside the model (*What is outside the model*) |
| `Evict(i)` | `runBuild`'s typed-failure branch: `lock.withPermit(remove *> promise.fail(err))` |
| `ReleaseReplaced(i)` | `releaseReplacedFailure`: a retry with another provider failed too, so the domain's previous failed client (`lastFailed`) runs `shutDownFailedBuild` on its own provider, which the retry replaced, deciding as a failed build does, and only once no slot holds it (`ReleaseShuts`): another domain or the default client may keep it for its own retry, as the SDK's `shutDownOld` does. The SDK would shut it down only on the replacing provider's success. The registry's close releases it too (`leftBehind`), so this step only makes the release prompt |
| `SwapStart(i, p)` | `FeatureFlagsLive.setProvider`, or `FeatureFlagRegistry.setProvider(d, p)` on the domain's client; one swap per instance, as each instance holds its own swap lock: swaps of different instances, and so of different domains of a registry, overlap. The SDK binds `p` before its `initialize()` runs, so a sibling built on `p` from here shares the attempt. A swap that reaches its binding after a sibling's `initialize()` of `p` has started is refused (`ProviderRegistration.StillInitializing`), and one whose SDK task the sibling's task overtakes still shares it. Refused of a provider the SDK has still to shut down (`queued`) |
| `SwapRefused(i, p)` | `FeatureFlagsLive.runSwap`'s claim check, before anything changes: the swap fails with `ShutdownQueued` and nothing moves. A retry with another provider still building holds a claim on the provider it replaced as a swap does. See *The SDK's queued shutdown* below |
| `SwapDone(i, defer)` | the swap succeeded. The SDK's `shutDownOld` shuts the replaced provider down only when no slot holds its state manager any more; one another slot still holds keeps it. With `defer` the swap returns first and that shutdown is still to come (`SdkShutOld`) |
| `SwapOldShut(i)` | a sibling's binding of the swap's provider shares its registration and its `initialize()` started first: the swap's SDK task finds the call under way, returns at once, and shuts the replaced provider down (`shutDownOld`) when no slot holds it, before the swap's outcome. A rollback then registers it again, as a new registration. Only before the outcome: one after a rollback would shut down a provider the rollback had just registered again |
| `SwapFailMark(i)` | `runSwap`, the failure branch, setting `failedRegistration`: the instance no longer counts as using `p` (a timed-out swap is not marked: `SwapTimeout`) |
| `SwapFail(i, defer)` | the swap's rollback: the slot gets its provider back. With no other slot on `p` the SDK shuts it down (`formal/lifecycle` has which of the two does); with one, the SDK skips it and `rollBack`, through `ApiInstances.boundElsewhere`, decides as a failed build does. A rollback that fails too (`cleanupUnboundFailedProvider`) makes the same decision and is not a separate action. With `defer` the SDK's shutdown of `p` comes later (`SdkShutOld`). Not to a provider the SDK has still to shut down: `RollbackRefused` |
| `RollbackRefused(i)` | `rollBack`, refused as it binds (`refuseSwappedOff`, probe point `RollbackRefused`): a sibling's failed swap to the old provider rolled back off it, and the SDK has decided its shutdown and not yet run it, with no slot holding it. The slot keeps the failed provider, installed again (`LifecycleInput.Reinstall`), and the old one is left to the SDK; an instance not owning the API leaves it to the owner's close too (`releasePrevious`) |
| `SwapTimeout(i)` | `runSwap`'s timeout branch: no rollback, the new provider stays bound with its `initialize()` running (`pending`), status `Error`. The previous provider `q` is held only by that call, whose success makes the SDK shut it down (`shutDownOld`, `replaced`). An instance that owns its API records `q` (`recordOrphan`, `OrphanedProviders.record`); the orphan list will shut it down (`orphans`) unless a slot the library can see held it when it was recorded (`heldWhenRecorded`): one the user registered, or the library's wrapper a sibling serves. An instance that does not own its API, a registry client or not, records nothing and leaves `q`, the library's wrapper, to the API's owner (`ApiInstances.leaveBehind`, `leftBehind`), whose close releases it if it is still running then. A later build or swap of either provider is refused until the call settles (`refuseSwap`; `Waiting` here) |
| `InitSettle(p, ok, defer)` | the timed-out swap's provider's `initialize()` settles, and `OrphanedProviders.settle` with it. Returned: the SDK shuts down each provider waiting on it that no slot holds; an orphan of the library's wrapper the SDK skipped, the orphan list shuts down after its wait, unless a slot the library can see holds it (`heldByVisibleSlot`), which is the only reason the SDK skips one here. Threw: the orphan list shuts each orphan down unless a slot the library can see holds one by now (`heldByVisibleSlot`); a user's provider nothing holds is theirs (`abandoned`, `docs/providers.md`); a non-owner's wrapper waits for the close of the API's owner, an instance or the registry (`leftBehind`). With `defer` the SDK's shutdowns come later (`SdkShutOld`) |
| `SdkShutOld(q)` | the SDK's `shutDownOld` task of `q`, decided at an earlier outcome, runs on its executor: `q`'s old state manager is in no slot, so it shuts `q` down whatever holds it by now. A wrapper the library shut down meanwhile absorbs it |
| `UserBind(d, p)` | the user's own `api.setProvider`, outside the library: an instance built on that provider later holds it as `Bound.Foreign`. Also of one of theirs that only a timed-out swap's pending `initialize()` holds, in a slot the library can see: the orphan list then leaves it. If that call then returns, the SDK's queued shutdown closes it under the new binding, which the model does not follow (unsupported, *The SDK's queued shutdown*) |
| `FailMark(i)` | the start of `FeatureFlagsLive.shutDownFailedRegistration`, setting `failedRegistration`: from a build's `failedBuild` (`FeatureFlagsFactories`), after a wait that timed out or a provider that failed, or an async build's init deadline (`escalateInitTimeout`), where the instance stays open, `Fatal`. That the provider never became ready is the lifecycle model's `everReady`, so a deadline may fire on any open instance. An owner's failed build goes through `OwnerClose`, on its scope close |
| `FailDecide(i)` | the rest of it: `LibraryShuts` is `Bound.Managed` and not `ApiInstances.heldByAnother`, whose `serves` skips an instance that failed on the provider. A build's failure then closes its scope; a retry is another instance here |
| `CloseInstance(i)` | a non-owner's `shutdown` or scope close: `FeatureFlagsLive.teardown(ownsTeardown = false)`, its own state only (the long comment there) |
| `OwnerRetire` | the first half of the owner's `shutdown` or scope close: `ApiInstances.whileTearingDown` marks the API, so a build that registers from here is refused, and `ApiInstances.retireSiblings` retires every other instance on it (`FeatureFlagsLive.retire`) |
| `OwnerClose` | the second half: `ProviderRegistration.boundedApiShutdown`, the SDK's `shutdown`, which shuts every registered provider down once and runs what it had still queued, then `OrphanedProviders.resolveAll`, which shuts down each orphan whose replacement has not settled, then `ApiInstances.releaseLeftBehind`, which shuts down each wrapper a non-owner's timed-out swap replaced that is still running: one whose replacement failed. It works from the instances the first half found, and marks every one of them as torn down (`ApiInstances.markTornDown`) |
| `RegistryClose` | the registry's layer finalizer, which owns the API with no instance in the owner's role: `ApiInstances.retireAll(api) *> boundedApiShutdown(api)`; every live client, a building one included, is retired, then the API's shutdown shuts every provider its slots hold down once. A provider a retry replaced is no longer in a slot: the SDK's shutdown skips it, so one nobody released leaks (`SharedShutDownOnce`). A timed-out swap's provider's `initialize()` task outlives the API's shutdown and shuts the provider waiting on it down on success (`ApiShuts`). Then `ApiInstances.releaseLeftBehind` shuts down each wrapper a client's timed-out swap, or a retry with another provider, replaced that is still running: one whose replacement failed, or whose build the close interrupted (`buildClient` leaves the domain's last failed wrapper there when a retry with another provider starts) |
| `ApiReuse` | a layer is built, or the user binds a provider, on an API an owner tore down: `OpenFeatureAPI.shutdown()` resets it with a new `ProviderRepository`. The instances of the earlier API are `gone`. Only while one of them has a close still to come: after that, a reuse changes nothing the model checks |
| `StaleClose(i)` | the scope close, or a later `shutdown`, of an instance whose API was torn down, by itself or by another owner: `FeatureFlagsLive.apiTornDown` is set, so it retires nobody and leaves the API alone |

## The variables and the code

| Variable | Code |
|:--|:--|
| `phase[i]` | whether `i`'s promise is in the registry's map and whether its build returned; `closed` is `FeatureFlagsLive.teardown` having run |
| `domainOf[i]` | the instance's `domain`; the default slot's client, whose `domain` is `None` in the code, has `Default` here |
| `owner` | the instance with `ownsApi`; `None` once it tore the API down, or when none owns it (the registry: see `OwnerClose`) |
| `apiOpen` | the API has not been shut down |
| `lock` | the registry's `Semaphore(1)`: who holds it |
| `swapping` | the instances whose `setProvider` is in flight. Each instance holds its own swap lock, so swaps on different instances of one API overlap; one instance's swaps never do |
| `bound[d]` | the SDK slot: `api.getProvider(d)` |
| `registered` | the providers with a state manager: `ProviderRepository.isStateManagerRegistered`. One exception: a wrapper a failure shut down leaves it, though the SDK keeps its manager in the slot, because the wrapper absorbs the SDK's later `shutdown()`. So here it means a registration with a shutdown still to come, and `ForeignNeverShutByLibrary` says nothing about these paths: the two invariants below do |
| `shuts[p]`, `by[p]` | ghosts: how many times `p`'s `shutdown()` ran in its current registration, and whether the SDK or the library ran it last. A provider registered again after a shutdown is a new registration, and its count starts over, as `shuts` does at `SdkBind` in the lifecycle model |
| `everBound` | ghost: the providers some slot held at some point |
| `userOwned` | the registered providers the user bound outside the library: the instance's `Bound.Foreign` |
| `failedOn[i]` | `FeatureFlagsLive.failedRegistration`: the provider a failure under `i` marked, until a swap starts |
| `deciding` | ghost: the instances between marking a failure and deciding about the shutdown |
| `prior[i]` | the provider `i`'s swap in flight replaced: what `runSwap` keeps for the rollback |
| `swappedOff` | ghost: the providers a swap that succeeded or timed out, or a registry retry with another provider, moved off a slot |
| `builtOn[i]` | the provider `i`'s build bound (`buildClient`'s `provider`) |
| `replaced[q]` | the provider whose binding after a failed registry build, or in a swap that timed out, replaced `q` in its slot, until its `initialize()` settles or `q` is released: the SDK's `shutDownOld` of `q` pending on that call |
| `pending` | the providers a timed-out swap left initializing: the `initialize()` an orphan's watcher awaits (`Registration.initOutcome`) |
| `orphans` | the owner's `OrphanedProviders` entries that the list will shut down: those not `heldWhenRecorded` |
| `leftBehind` | `ApiInstances.leftBehind` for the API: only the library's wrappers are left there (`leaveBehind`) |
| `abandoned` | ghost: providers the user registered that the SDK let go when their replacement failed to initialize, with no slot holding them: the user's to shut down, as `docs/providers.md` says |
| `queued` | the providers whose shutdown the SDK decided and has not yet run: `shutDownOld` tasks on its executor, which `ManagedProvider.oweSdkShutDown` records for the library's own wrappers |
| `tearingDown` | the mark of `ApiInstances.whileTearingDown`, from the retirement of the siblings to the API's shutdown |
| `stale` | the instances an API's teardown left with a `shutdown` or scope close still to come: `FeatureFlagsLive.apiTornDown` |

## What it checks

| Invariant | Claim |
|:--|:--|
| `OneOwner` | at most one instance owns the API, and the owner is checking, building or open until it tears the API down |
| `SharedShutDownOnce` | no registration is shut down twice, and once the API is gone every provider that was bound was shut down exactly once, but one of the user's the SDK let go (`abandoned`) |
| `RegisteredNotShutDown` | while the API is open, a provider with a state manager has not been shut down: its state manager is the API's, and only the API's shutdown, or the SDK's `shutDownOld` when the last slot lets go of it, shuts it down |
| `ForeignNeverShutByLibrary` | a shutdown the library ran never left a provider registered: a failure's shutdown, a rollback's included, ends the wrapper's registration |
| `UserProviderNeverShutByLibrary` | no failure path shuts down a provider the user registered and the API still holds |
| `LiveSiblingKeepsProvider` | a failure under one instance never shuts down a wrapper a live sibling that has not failed on it is bound to |
| `FailedWrapperNotAbandoned` | failures do not each defer to the other: a wrapper every holder has failed on and decided about has been shut down, unless a swap may still return to it, or a successful one, or a registry retry with another provider, moved off it, where the slot keeps it for the API's owner, or for the registry's retry of that domain and its close |
| `OneInstancePerDomain` | at most one promise per domain at a time (an evicted one is gone): concurrent `getClient` calls on one domain yield one client |
| `ClosedNonOwnerKeepsSlot` | the slot of a closed non-owner keeps its provider until the owner closes the API |
| `ClosedApiServesNone` | once the API is gone, no instance is live: an owner's or the registry's close retires them all |
| `SiblingsUnaffected` (an action property) | a non-owner's close changes no slot and no sibling's phase |
| `OnlyFailedBuildsEvicted` (an action property) | only a failed build's promise is evicted: a client a caller got, or a build still running, keeps its promise |
| `ReplacedReleaseSparesSlotted` (an action property) | a provider released because a registry retry replaced it in its slot is never one another slot still holds (#1111) |
| `OneInitializeAtATime` (an action property) | no provider whose `initialize()` still runs is registered anew: the SDK starts a call for a new registration only, so no binding starts a second call alongside the running one |
| `SwapOffNotQueued` | no swap in flight moves off a provider whose shutdown is queued behind another registration's `initialize()`. `Complete` and `InitSettle` shut a replaced provider down by whether a slot holds it, which matches the SDK's test of its state manager only while nothing binds it again under a new one; a failed swap's rollback would |
| `QueuedNotServed` | a provider the SDK has still to shut down is held by no slot: the late shutdown never closes one that serves. Of the library's wrappers; a user's own provider, see *The SDK's queued shutdown* |
| `BuildNeverBindsQueuedUnheld`, `SwapNeverBindsQueuedUnheld`, `RollbackNeverBindsQueuedUnheld` (action properties) | the library's rule at each binding: none binds one of its wrappers with a shutdown queued that no slot holds |
| `StaleCloseSparesReusedApi` (an action property) | the late close of an instance whose API was torn down changes no slot, no instance's phase and no provider on the API |

Four of these restate a guard of the action they are about, so they hold by construction and only catch an edit that
drops the guard, as the mutants do: `BuildNeverBindsQueuedUnheld`, `SwapNeverBindsQueuedUnheld`, the `queued` part of
`RollbackNeverBindsQueuedUnheld`, and `StaleCloseSparesReusedApi`. `QueuedNotServed` states the outcome those guards are
for.

`Registry.cfg` (two instances, two providers, two swaps, every optional branch) and `Concurrent.cfg` (a third provider, no optional branch, about 1.3M states) check them all on every run of the `tlc` job. `Builds.cfg` adds a third instance and allows one swap (about 4.3M states, a minute): a build that timed out, the retry that replaced it and a third build on its provider, the shape `OneInitializeAtATime` is for; and a retry with another provider overlapping a swap off the provider it replaces, the shape `SwapOffNotQueued` is for. Two instances reach neither. It checks every invariant too, `FailedWrapperNotAbandoned` included: a registry retry with another provider moves off the provider it replaces, as a swap does, so a failed provider the registry keeps in another slot for a retry is not counted as abandoned. Swaps of different instances overlap in both: the model once allowed one swap per API, and recorded runs of instances swapping at once were rejected until it allowed one per instance.

## Mutants

`mutants.py` puts each ownership bug into the model and requires each property named for it to catch it, checking
them one at a time: a mutant usually breaks several, and in one run TLC reports whichever its workers reach first.

| Mutant | Caught by |
|:--|:--|
| A non-owner tears the API down (#652: layers sharing the global API clobbered each other's slot) | `ClosedNonOwnerKeepsSlot`, `SiblingsUnaffected` |
| A domain client shuts its provider down directly (the double shutdown `FeatureFlagsLive.teardown`'s comment warns about) | `RegisteredNotShutDown`, `ForeignNeverShutByLibrary`, `SharedShutDownOnce` |
| A non-owner's close retires its siblings | `SiblingsUnaffected` |
| `getClient` looks the domain up and inserts its promise without the semaphore | `OneInstancePerDomain` |
| The library shuts a provider a live sibling holds down on a rollback (#728, #800) | `LiveSiblingKeepsProvider` |
| A rollback leaves a failed sibling's wrapper to the SDK, which skips it (#800) | `FailedWrapperNotAbandoned` |
| A failed build or an init deadline shuts down a provider the user registered (#796) | `UserProviderNeverShutByLibrary` |
| A failed build or an init deadline shuts down a wrapper a live sibling is bound to (#796) | `LiveSiblingKeepsProvider` |
| A failure defers to a sibling that has failed on the provider too, so with no owner nothing shuts it down | `FailedWrapperNotAbandoned` |
| The registry closes without retiring its clients | `ClosedApiServesNone` |
| The registry's close shuts every provider ever bound, a double shutdown | `SharedShutDownOnce` |
| The registry closes during a swap | `SharedShutDownOnce` |
| A live client's promise is evicted | `OnlyFailedBuildsEvicted` |
| A retry's failed replacement releases a provider another domain's slot holds for its own retry (#1111; three instances) | `ReplacedReleaseSparesSlotted` |
| A registry closed while a retry with another provider initializes leaves the provider the retry replaced running (`buildClient` leaves nothing behind) | `SharedShutDownOnce` |
| A registry client's timed-out swap whose provider then fails leaves the provider it replaced running (`releaseLeftBehind` dropped, the code before it) | `SharedShutDownOnce` |
| A non-owner's timed-out swap on an API an instance owns whose provider then fails leaves the provider it replaced running (`releaseLeftBehind` dropped from the owner's close) | `SharedShutDownOnce` |
| An owner's timed-out swap records no orphan | `SharedShutDownOnce` |
| The orphan list shuts down a provider of the user's that a slot the library can see holds | `UserProviderNeverShutByLibrary`, `RegisteredNotShutDown` |
| A build binds a provider still initializing that no slot holds (`refuseUnheld` dropped), at `Builds.cfg`'s three instances | `OneInitializeAtATime` |
| A retry with another provider takes no claim on the provider it replaces (`claimReplaced` dropped), at three instances and one swap | `SwapOffNotQueued` |
| A swap off a provider a retry with another provider replaced is let through, at three instances and one swap | `SwapOffNotQueued` |
| A swap binds a provider the SDK has still to shut down (#1096, #1099) | `SwapNeverBindsQueuedUnheld`, `QueuedNotServed` |
| A build binds a provider the SDK has still to shut down (#1099, #1107) | `BuildNeverBindsQueuedUnheld`, `QueuedNotServed` |
| A rollback binds a provider the SDK has still to shut down | `RollbackNeverBindsQueuedUnheld`, `QueuedNotServed` |
| A build registers between the owner's retirement of its siblings and its API shutdown (#1101) | `ClosedApiServesNone` |
| The close of an instance whose API was torn down tears the reused API down again (#1106, #1147) | `StaleCloseSparesReusedApi` |

## The SDK's queued shutdown

The SDK decides the shutdown of the provider a swap replaces at the end of the swap, as `SwapDone` does, but by the
provider's **state manager**, not by the provider. A swap captures the slot's old manager as it binds, and once the new
provider initializes it shuts that provider down if the manager is no longer registered (`ProviderRepository`'s
`shutDownOld` and `isStateManagerRegistered`, SDK 1.23.0). A binding of a provider no slot holds gets a new manager.
So:

- a rollback that binds again a provider a sibling's swap in flight moved the last slot off gets a new manager, and the
  sibling's queued shutdown closes the provider while it serves;
- two swaps off one provider from two slots both queue a shutdown under the same manager: a provider the user bound,
  with no library wrapper to absorb it, is shut down twice;
- a build, a swap or the user binding such a provider again meets the same queued shutdown;
- a registry retry with another provider replaces the failed build's provider in its slot, and the SDK queues that
  provider's shutdown behind the retry's `initialize()` the same way: a swap off it from another slot, in either
  order, would leave its rollback binding the provider again under a new manager, which the retry's queued shutdown
  then closes while the other slot serves it.

The library refuses each before it changes anything, with `ProviderInitializationFailed(ShutdownQueued)`, retryable
once the other swap or call settles. A swap claims the provider its slot moves off for its whole length
(`ApiInstances.claimSwapOff`). A swap off a provider another instance's swap claimed from another slot, or one a
timed-out swap's pending `initialize()` replaced, is refused (`SwapStart`'s guards, `SwapRefused`). A build or a swap
of a claimed provider no slot holds is refused too, and again under the API's lock as it binds
(`ProviderRegistration.refuseSwappedOff`), so the claimant's own binding cannot slip in between. A rollback to the
provider its own swap claimed binds. A build's binding that replaces a provider in its own slot claims it the same way,
for its attempt's `initialize()` (`ProviderRegistration.claimReplaced`), and is refused while another slot's swap or
build is moving off it, or a timed-out swap's pending call replaced it (`MovingOff`). A named slot the library bound to
the default slot's provider shares its manager, and a binding there claims it too: the SDK leaves that manager while
the default slot holds it, but not once the default slot moves off it. So a claim never refuses the rollback, and
`SwapOffNotQueued` states it. The user's own binding is outside the library: `UserBind` assumes it never binds
one a swap in flight is moving off, and `docs/providers.md` calls binding again one a timed-out swap left waiting
unsupported, as the SDK closes it if that call returns.

The shutdown itself runs later still. The SDK writes the new provider's READY, which is what a swap or a build waits
for, before it runs `shutDownOld`, so the call that replaced a provider can return, and its claim end, with that
shutdown still to come (`defer`, `queued`, `SdkShutOld`). Whatever left the shutdown behind, a swap, a rollback of the
provider it failed on, or a retry with another provider, the library marks its wrapper as owed one
(`ManagedProvider.oweSdkShutDown`) until it has run, and refuses to bind it meanwhile when no slot holds it: a swap and
a build in `SwapStart` and `Create`, and a rollback in `RollbackRefused`, which leaves the slot on the failed provider.
That rollback takes two swaps that cross: `b`'s swap to `x` fails and has yet to roll back, `a` swaps to `x` and joins
that registration, `a` starts a swap to a provider that will fail, `b` rolls back, which queues `x`'s shutdown as no slot
holds it, and `a`'s swap fails before that shutdown has started. `RollbackRefusedSpec` forces this order, and
`QueuedNotServed` states the outcome.

The mark is on the library's wrapper. For a provider the user registered there is none (`ApiInstances.shutdownQueued`),
so nothing refuses it in that window: a swap or a build that binds it, or that same rollback, is closed by the SDK's
late shutdown while it serves. The model leaves each out and says nothing about those runs: `RollbackRefused` by
`old \notin userOwned`, `SwapStart` and `Create` because no slot holds the provider any more. The trace check does not
see them either: it takes a user's provider as shut down at the outcome. While the other swap is still in flight, its
claim does refuse a rollback to a provider the user registered (`RollbackRefusedSpec`).

## What is outside the model

- **The per-instance swap protocol**: `formal/lifecycle`. A swap here is start and outcome, or a timeout and the
  settling of the call it left running; its gate, its rollback's own registration and a timed-out rollback's orphan are
  there.
- **Around a timed-out swap.** `SwapTimeout` and `InitSettle` cover what the recorded runs do: an owner's timed-out
  swap off its own wrapper or off a provider the user registered, settled by a failure or by the owner's close, and a
  non-owner's, a registry client's or not, released at the close of the API's owner. Left out, each by a guard:
  - *A swap's provider another slot shares, and a build or swap of a provider still initializing that a slot holds, or
    waiting on that call* (`SwapTimeout`, `Create`, `SwapStart`): the SDK shares one `initialize()` across those slots,
    which the abstraction to `pending` does not follow; `setProvider` refuses most of them anyway. A build of one no
    slot holds is refused (`CreateRefused`).
  - *A registry build's timeout on a provider another instance was built on, swapped to or failed on* (`BuildTimeout`):
    the model does not track readiness, so it could not tell that provider's call from one already returned.
  - *A second timed-out swap off a provider a first one left waiting*, from another slot (`SwapTimeout`:
    `replaced[q] = None`): the provider then waits on two `initialize()` calls, where `replaced` holds one.
  - *A swap off a timed-out swap's provider while it initializes*, and an init deadline on it (`SwapStart`,
    `FailMark`): the lifecycle model's (`SwapFailNoRollback`). Likewise a failed swap's rollback to a provider whose
    `initialize()` another binding has in flight (`SwapFail`): the code skips that rollback and stays on the failed
    provider.
  - *The user binding again a provider of theirs a timed-out swap left waiting* (`UserBind`), when that call then
    returns: the SDK's queued shutdown closes it under the new binding, which `InitSettle` does not follow. Unsupported
    (*The SDK's queued shutdown*); `Generate.tla` keeps every such binding out, and trace validation sees the call
    fail.
- **The SDK's late shutdown decision** (#1019). A swap off a provider another domain slot still holds queues the SDK's
  `shutDownOld` on its executor; run after the API's shutdown has cleared the domain slots, it shuts that provider
  down a second time. The library's wrapper absorbs it, a provider the user bound does not. The model counts the
  SDK's intended single shutdown (`ShutApi`), and the replay waits for the SDK's executor before `OwnerClose` and
  `RegistryClose` (`drainSdk`, `replay-map.md`). `SdkLateShutdownCanarySpec` pins the SDK's behaviour, so an SDK that
  fixes it turns that spec red, and the drain and the caveat in `docs/providers.md` can go. Likewise while the API is
  open: the SDK decides by the slots of the moment its task runs, and the model by those of the outcome (`ends`), so a
  provider another slot still held at the outcome and has left by then is not in `queued`, and whatever binds it in
  between is closed by that task. The library refuses a rollback to it for `OrphanedProviders.SdkShutDownWait`
  (`ShutdownUndecided`, #1108; `SharedRollbackLateShutdownSpec`), but not a swap or a build, from a third slot too, nor
  a rollback after that wait. Worth another look only if the SDK decides by the provider rather than its state manager.
- **Two owners of one API.** `Create` allows one (`own => owner = None`). The library lets two layers each own an API,
  and tears it down once for both: the first one's teardown marks the other (`ApiInstances.markTornDown`).
  `RetiredOwnerCloseSpec` covers it.
- **A build retired between its registration and its binding.** `Create` is both in one step. The library refuses the
  binding under the API's lock once the instance is retired; `RetiredOwnerCloseSpec` covers it, and the labeler rejects
  a run that binds after its instance's teardown.
- **A registry retry with the same provider after a timed-out build.** The code's retry
  (`retryFailedInitialization`) resets a registration whose provider the watchdog shut down and initializes it again,
  and fails while that `initialize()` or `shutdown()` still runs. In the model a retry only gets a new registration
  (`Register`); whether the wrapper itself starts a new cycle is below it. `RegistryRetryAfterWatchdogSpec` pins it.
- **A call a registry's close abandoned.** A retry waiting on the state manager must not initialize a provider the
  close has shut down (#1109). That order is inside `ManagedProvider`'s cycle, and the model has one step for each
  provider's call. `RegistryRetryAfterCloseSpec` pins it.
- **A provider the user bound under a domain no instance is on.** The library cannot see that slot, so it wraps the
  provider and initializes it again (`Bound.of`, `docs/providers.md`), and a failure shuts it down. `Create` and
  `SwapStart` exclude it. Upstream `OpenFeatureAPI` has no accessor for a provider's domains.
- **The registry's provider map.** `setProvider(d, p)` on a domain without a client records `p` for the build to pick
  up; the model lets `Create` choose any provider, which covers the map and the default fallback alike.
- **`fromAcquireAsync`.** Its switch is not an SDK registration (`docs/design/lifecycle.md`); on a shared API it is an
  instance like any other here.
- **Time**, as in the lifecycle model.
- **What the recorded runs cannot reach** (see Trace validation, and `trace-map.md` for the labeler's reasons):
  - *A provider the user bound under a domain no instance is on.* The library wraps it and binds the wrapper, so the
    SDK holds two registrations of one provider, raw and wrapper; the probe keys a provider by its raw identity, so the
    two registrations' shutdowns cannot be told apart, and `Create` and `SwapStart` exclude it (`docs/providers.md`).
  - *The user bound a provider the library had bound as its wrapper.* The same two registrations, the other way round.
  - *Two shared-API layers on one domain.* A documented misuse (`FeatureFlagsFactories.warnIfSlotBound` warns): the second
    build replaces the first's provider in the slot. Covering it would need `Create` to replace a slot's provider
    outside a registry retry, and a flag telling the two topologies apart; `OneInstancePerDomain` states the one
    instance per domain the registry guarantees.
  - *A retry of a failed registration.* The test's own `ProviderRegistration.retryFailedInitialization` of a provider
    the library already shut down (a failed build's decision), raced against a swap's reconcile. It is no step of the
    library's: a new `initialize()` cycle of an ended registration, outside any binding, which only the lifecycle
    model's reconcile tells apart.
  - *A registry's retry after a failure's decision closed its build*, and *a failure's decision interrupted by the
    registry's close*: `trace-map.md`.

## Trace validation

The runs of `ProviderOwnershipShutdownSpec`, `FeatureFlagRegistrySpec` and `RegistryBranchesSpec` (core, the last one
written for the optional branches), `RegistryFaultSpec` and `BoundDomainSpec` (testkit) are checked against the model: every instance on the API records its probe points into one
sequence, tagged with the instance (`RegistryRecording`, `TraceProbe.forInstance`), and the test records its own steps
on the API. `trace_labels.py` turns a run into the model's actions (`trace-map.md` maps each to the code and its probe
point), and TLC searches `RegistryTrace.tla` for a behaviour of the model that takes them, deciding each failure as the
run did, and ending with as many shutdowns of each provider as the run counted. The model's constants are the run's:
its instances, domains, providers and swaps.

```sh
ZOF_TRACE=1 ZOF_TRACE_DIR=$PWD/traces sbt "core/testOnly zio.openfeature.ProviderOwnershipShutdownSpec \
  zio.openfeature.FeatureFlagRegistrySpec zio.openfeature.RegistryBranchesSpec" "testkit/testOnly zio.openfeature.testkit.RegistryFaultSpec \
  zio.openfeature.testkit.BoundDomainSpec"
python3 validate.py tla2tools.jar CommunityModules-deps.jar traces/registry --reached
python3 validate.py tla2tools.jar CommunityModules-deps.jar --selftest traces
python3 preconditions.py tla2tools.jar CommunityModules-deps.jar
```

It needs the community modules' `Json`, as `formal/lifecycle`'s check does. `--reached` fails when an action
is taken by no accepted run, but for `Lookup` (unprobed: the memoized `getClient`) and the refusals (`CreateRefused`,
`SwapRefused`, `RollbackRefused`), which the labeler does not read. The selftest requires each fixture
under `traces/accept` accepted and each under `traces/reject` rejected, and `preconditions.py` that deleting each guard
the check rests on lets its reject fixture through. A run the model does not cover is skipped, and `validate.py` counts
the skips per spec and reason (`trace-map.md` lists them). CI runs all of it in the `registry-traces` job of
`formal.yml`.

The shared-API simulation (`simulation/.../SharedApiSimulationSpec`) is recorded too: two or three instances on one API
under the schedule perturber, the first owning it, one maybe built on another's provider, with swaps, failed swaps,
non-owner and owner closes. Each generated plan is one run (`RegistryRecording.recorded`), written with its plan beside
it (`<run>.plan.json`) for the simulation's corpus (`regressions/shared/`). So is the registry simulation
(`RegistrySimulationSpec`), the other topology: one `FeatureFlagRegistry` whose domains' providers fail their first
one or two `initialize()` calls, so a later `getClient` retries the same provider, or every one, so a retry builds the
replacement the run names, while workers race `getClient` before each evaluation and a swapper swaps each client (`regressions/registry/`).
The job records both at the base budget on pull requests and main and at ten times it nightly, and checks them without
`--reached`: the suites above take every action. A registry run with a stalled build is not modelled when the
watchdog failed that build and a retry follows ("a registry retry after a failure under its build"), about a third of
the registry simulation's runs.

`Lookup` and the refusals are its only exceptions. The check fails on any other action no accepted run takes,
and reports nothing more than that. The report is the `registry-traces` job's summary in the `Formal model` workflow,
under "Registry model: actions the recorded runs take", on a pull request that runs the workflow, on `main` and
nightly. When the job fails, the traces are kept as the `registry-traces` artifact for 14 days.

```sh
ZOF_TRACE=1 ZOF_TRACE_DIR=$PWD/traces/simulation sbt "simulation/testOnly zio.openfeature.simulation.SharedApiSimulationSpec \
  zio.openfeature.simulation.RegistrySimulationSpec"
python3 validate.py tla2tools.jar CommunityModules-deps.jar traces/simulation/registry
```

### Checked on live state

The shared-API simulation also checks the model's invariants on the live state of the instances it drives, after every
command and at every lifecycle probe point (`RegistryInvariants` in the simulation module, each predicate unit-tested
on hand-built state in `RegistryInvariantsSpec`). Some plans bind an instance's stack with the API themselves first
(`userBound`), so the build reuses it as it is. A shutdown's author, the model's `by[p]`, is the thread it ran on: the
SDK's executor (`openfeature-provider-thread-*`) or the library, the rule the labelers use.

| Invariant | Checked as | Or why not here |
|---|---|---|
| `OneOwner` | at most one instance owns the API, and while it is open its owner is live | |
| `SharedShutDownOnce` | no leaf shut down twice at any probe point; every stack a slot ever held shut down exactly once at the end (the spec's own check) | |
| `RegisteredNotShutDown` | while the API is open, the stack each slot holds, read from the API, has no leaf shut down (the spec's own check) | |
| `ForeignNeverShutByLibrary` | while the API is open, no stack a slot holds has a library shutdown | |
| `UserProviderNeverShutByLibrary` | no stack the user bound has a library shutdown, ever | the documented exception, an owner's timed-out swap off it whose provider then failed, needs a stalled `initialize()`, which the shared-API plans do not have |
| `LiveSiblingKeepsProvider` | a live instance's slot stack, unless its last failure marked it (`replayView`), has no library shutdown | |
| `FailedWrapperNotAbandoned` | | covered at the end by `SharedShutDownOnce`: a wrapper left running is a stack not shut down once |
| `OneInstancePerDomain` | registry simulation: every `getClient(d)` that succeeds returns the same instance (`eq`) | one instance per domain by construction in the shared-API simulation |
| `ClosedNonOwnerKeepsSlot` | while the API is open, a closed non-owner's slot still holds a provider of the run | |
| `ClosedApiServesNone` | once the owner's close returned, every instance reports `NotReady` or `ShuttingDown` (a retired instance passes through it as its own scope closes) | |
| `SiblingsUnaffected` | across a non-owner's close, each sibling with no swap in flight or started keeps its slot's provider, by identity, and is not retired to `NotReady` | |
| `OnlyFailedBuildsEvicted` | registry simulation: once a `getClient(d)` succeeded, the registry holds a promise for `d` while it is open (`replayView`), at each domain's probe points and after every command; that a failed build's promise is evicted shows as the retry that rebuilds it | the close itself, which clears every promise |

A user-bound instance makes no swap and no instance shares its stack: a swap off a provider the user bound queues the
SDK's own shutdown of it, which can land after the owner's teardown already shut it down (the SDK's race above, #1019),
and a provider a slot
the library can see holds cannot be bound under a second domain. Instances on one stack swap concurrently: the second
swap off it while the first is in flight is refused (`ShutdownQueued`), and never touches its stack.
The registry simulation checks `OneInstancePerDomain`, `OnlyFailedBuildsEvicted`, `RegisteredNotShutDown` and
`SharedShutDownOnce` (a provider a retry replaced included) on its own state, and `OneInitializeAtATime`: no leaf ever
runs two `initialize()` calls at once (`SimLeaf.concurrentInits`). One kind of domain stalls its first build past the
init timeout, short in such a run, so the watchdog fails it with the call still running; once the replacement the
run names serves, no slot holds the stalled leaf, and a build of it on another domain must be refused before it binds.
Each domain's stacks are its own: the plans put no provider in two slots, which the shared-API simulation drives.

`simmutants.py` puts back each bug these checks exist for and requires the simulation to name the invariant: the
owner's close not retiring its siblings (`ClosedApiServesNone`), a non-owner's close shutting its slot's provider down
(`ForeignNeverShutByLibrary` or `RegisteredNotShutDown`), and one emptying its slot (`ClosedNonOwnerKeepsSlot`), in the
shared-API simulation; and the registry evicting a client whose build succeeded (`OnlyFailedBuildsEvicted`), and a
build binding a provider still initializing that no slot holds (`OneInitializeAtATime`), in the registry simulation. Each is a core recompile, so it runs on main and on demand. A retry with another provider not leaving the
failed one for the registry's close matters only when the registry closes while that retry still builds, which needs a
stalled `initialize()`: the replay's `retry-left-behind-released` target catches it instead. Dropping the orphan list's sibling check needs a timed-out swap,
which these plans do not have; the replay's targets catch it (`codemutants.py`).

```sh
python3 simmutants.py
```

## Generated behaviours

`Generate.tla` walks the model at random for a replay through the real code, the other direction of the trace
check: each step labelled by the ghost `act`, every state written as one line of ndjson. It restricts `Next` to what
one replay can drive, so every behaviour it writes is still a behaviour of the model:

- **One topology per behaviour.** `registry` is one `FeatureFlagRegistry`: its API is private, so no instance owns it,
  no user binds a provider and there is no owner close; its default slot is built from the provider the registry was
  constructed with. `shared` is instances built on one shared API: no promise map, so no `Lookup`, `BuildFail`,
  `Evict`, `ReleaseReplaced` or `RegistryClose`. `FailMark`, a failure under a shared API's build, and the
  `FailDecide` after it, are the shared topology's.
- **One `initialize()` per provider at a time.** No build or swap binds a provider whose call is in flight, and only a
  call the instance started can fail under it. A binding starts a call when no slot holds the provider, which leaves
  the SDK no registration of it to reuse, and for a registry retry on the slot that holds its own failed provider
  (`StartsCall`); a binding of one another slot holds reuses that registration, whatever its state. `ready` is a
  registration a slot still holds whose `initialize()` returned. No build starts a call on a provider a swap in flight
  binds either: the code's swap ended on the registration it found. The ghosts `inFlight` and `ready` track this.
- **Any provider binds again**, whatever ended its last registration: the library resets the stale attachment of its
  wrapper as it binds it (`ProviderStateAccess.bindReclaiming`). What `BindOk` still leaves out is where the model
  abstracts the SDK: a provider another slot holds whose shutdown the library's wrapper absorbed (that registration is
  reused, which `registered` does not follow); a build onto a registration another slot holds that is not ready (the
  build reads its ERROR); and a build or swap binding a provider a retry's binding replaced while that retry builds:
  held by no slot, the library refuses it (`ReplacedUnheld`), and the binding a slot's registration lets through is
  not driven. One a swap in flight is moving off, or a timed-out swap left waiting, `Registry.tla` refuses itself (*The
  SDK's queued shutdown*). A refused build is generated only as a retry with another provider off a provider a swap in
  flight is moving off, while that swap waits on its call or its rollback (`RetryRefused`); not as a build of a
  provider a swap is moving off, held by no slot. Nor is a build that starts a call
  on such a provider (a registry retry on the slot still holding it): the code's rollback then skips a provider whose
  `initialize()` is in flight, which is the lifecycle model's `SwapFailNoRollback`. The same two hold for a rollback
  (`SwapFail`): none goes back to a provider whose `initialize()` another binding has in flight, which the code skips.
  None goes back to one a retry's binding replaced either, but `Registry.tla`'s claims keep that out themselves
  (`SwapOffNotQueued`), not the generator.
  `SwapRefused` is generated only while the claiming swap waits on its call: one that reused a registration already
  initialized has returned in the code, its claim released, though the model keeps it swapping until `SwapDone`.
  For the same absorption, a failure's decision that may shut a provider down waits while a swap in flight would roll
  back to it.
- **A registry build times out by its watchdog only** (`BuildTimeout` with `shut`): the replay fires the async build's
  init watchdog through the clock the build runs on. The other wait, for readiness, polls the live clock, so a timeout
  that shuts nothing down is left to `Builds.cfg` and the registry simulation. The failed build's release can also
  interrupt the watchdog before its shutdown, which the replay cannot prevent: it then replays the behaviour afresh, a
  few times at most. The provider it leaves initializing, with
  no slot holding it once a retry replaces it, is then refused to another build (`CreateRefused`).
- **An API built on again** (`ApiReuse`), only with no `initialize()` left to settle and an instance still to build.
  Closes come last otherwise, which would leave nothing to build, so an owner may also retire the others before
  `CloseFrom`, once nothing is in flight and no close of an earlier retirement is still to come.
- **Timed-out swaps** (`AllowTimeouts` is true): the replay fires the swap's deadline through `ScriptedInitDeadline`,
  and settles the late `initialize()` when the behaviour takes `InitSettle`.
- **Steps the code takes in one go stay adjacent** (the ghost `then`). A failed build is evicted next, and a release
  of the provider a retry replaced is followed by that retry's failed build: there is no probe point between them for
  a replay to stop at. A swap whose provider another slot shares, already initialized, is followed by the SDK's
  shutdown of the provider it replaced (`SwapOldShut`), which the SDK runs in the binding; a registry retry on a
  provider already ready is completed at once, the SDK shutting the provider it replaced down in the binding; a retry
  that times out releases the provider it replaced, and only then is evicted. A
  `Check` is likewise followed by its `Create`, and is taken only when `Create`'s guards admit
  a provider for that slot. Otherwise the semaphore would stay held for good, with nothing left to complete, fail or
  close: the registry builds its default slot from one provider, which a swap may have mid-`initialize()`. The
  invariants `ThenEnabled` (the step held to can be taken) and `LockProgresses` (a held semaphore is released by the
  next step) check this as TLC walks.
- **Closes come last**, from level `CloseFrom`, but for that early retirement. Then `Done` repeats, so every behaviour
  has `Depth` states.

The ghost `total` counts each provider's shutdowns over all its registrations, with `RegistryTrace.tla`'s `Counted`
rule (`shuts` restarts when a provider registers again), for the replay to compare with the code's own count.

```sh
python3 generate.py tla2tools.jar CommunityModules-deps.jar behaviours/registry --topology registry --num 2000 --depth 30
python3 generate.py tla2tools.jar CommunityModules-deps.jar behaviours/shared --topology shared --num 2000 --depth 30
python3 -m unittest test_generate
```

`generate.py` (the driver is `formal/generate.py`) fails when a behaviour is missing or short, when an action of
`Next` has no label in `Generate.tla`, or when an action is never generated, except those its topology leaves out by
design (`by_design`), each only while its reason still holds in `Generate.tla`, `Generate.cfg.in` and `Registry.tla`.
It then checks the shape of what TLC wrote, from the model's own variables rather than the ghosts that drive the
restrictions (`check_shape`): `total` counts every shutdown, each adjacent pair above is adjacent, no `Lookup`
repeats, the registry's default slot is built from its one provider, and no action the topology leaves out occurs. CI generates
2000 behaviours per topology from a fixed seed on every run, and 20000 from a rotating seed nightly, in the `traces`
job of `formal.yml`.

## Replay

`core/src/test/scala/zio/openfeature/RegistryReplaySpec.scala` drives each generated behaviour through the real
`FeatureFlagRegistry`, `FeatureFlagsLive` and SDK, and compares the code's state with the model's at every settled
state (no swap, decision or semaphore in flight, no step held to). Each behaviour gets fresh scripted providers: every
`initialize()` waits for the replay to settle it, ok or failing, and every `shutdown()` is counted. Every split the
model makes inside one code path is a hold at an existing probe point (`RegistryInsert`, `FailedRegistration`,
`ScopeClose`, `ShutdownStart`), so no production probe point was added. A registry build's init deadline is fired
through the clock its `getClient` runs on (`BuildClock`). A swap's deadline is fired through the injected `InitDeadline`
(`ScriptedInitDeadline`), which the registry and every build take; production passes the default JDK timer.
Read-only seams give it the state it compares: `FeatureFlagsLive.replayView` and `replayOrphans`, the registry's
`replayView`, and `ApiInstances.leftBehindRunning`. [`replay-map.md`](replay-map.md) maps each action to the step that drives it, and
lists the variables compared and skipped.

```sh
ZOF_REGISTRY_BEHAVIOURS=behaviours/registry,behaviours/shared sbt "core/testOnly zio.openfeature.RegistryReplaySpec"
```

A behaviour's topology is the nearest path segment naming it (`registry` or `shared`). Without behaviours the
generated suite is ignored, unless `ZOF_REGISTRY_BEHAVIOURS_REQUIRED` is set, as CI does. `ZOF_REGISTRY_MISMATCHES=<file>`
writes every mismatch, where the failure shows ten. `ZOF_REGISTRY_BEHAVIOURS_MAX` replays at most that many per
location. The replay takes about 250 ms a behaviour, over both topologies (measured 2026-12-29), and logs its rate
(`registry replay timing`). CI replays each topology in a step of its own, under the test's own 30-minute timeout: all
2000 per topology on a pull request (about 8 minutes each), and 5000 of the nightly 20000 (about 21). The replay's own checks run on every build: a behaviour per
topology (`core/src/test/resources/registry-replay`) replays clean, an unknown action fails, and a planted bug per
compared field makes a behaviour fail.

### Targets and code mutants

Random walks reach some shapes only by luck, or rarely: the leaks TLC found, and the guards of a reused API and of a
retry that timed out. `Targets.tla` states each as "this step never happens" on `GSpec`. `targets.py` writes TLC's
counterexample to each, a labelled behaviour of a few states, to
[`mbt-regressions/<topology>/`](mbt-regressions/README.md), which every replay reads after the generated set.
`codemutants.py` undoes each fix or guard in core and requires the replay to turn red, among all the behaviours and
among the targets alone. It runs on push and on demand: each mutant is a recompile and a replay, without the replay's own
checks, of the targets and 150 generated behaviours per location, since a mismatch waits out the replay's deadline and
a mutant mismatches up to a quarter of the set.

```sh
python3 targets.py tla2tools.jar CommunityModules-deps.jar mbt-regressions
python3 codemutants.py behaviours/registry,behaviours/shared,formal/registry/mbt-regressions/registry,formal/registry/mbt-regressions/shared
```

A counterexample from checking `Registry.tla` has no `act` labels to replay. Its shape becomes a statement in
`Targets.tla` instead, and `targets.py` fails by name when `GSpec` cannot reach it
([`mbt-regressions/README.md`](mbt-regressions/README.md)).

### Outside the replay

- **The SDK's late shutdown of a replaced provider** (`Branches` without `deferred`: `SdkShutOld`, `RollbackRefused`,
  and `defer` on the outcomes). The replay drains the SDK's executor after each swap, so that shutdown always runs on
  time here. To hold it back, the replay would have to park the SDK's thread at READY, and each build or swap refused
  meanwhile would wait the library's real 3 s (`SdkShutDownWait`): about 1000 s more for 2000 `registry` behaviours.
  `RollbackRefused` would still not occur, since the generator allows one `initialize()` per provider at a time.
  `Registry.cfg` checks the branch, `RegistryBranchesSpec` forces each order but `RollbackRefused`, and
  `RollbackRefusedSpec` forces that one.
- **Shared `initialize()` calls:** a build joining a swap's call in flight, or a failure on a provider already ready
  (the shapes of #728/#800). Trace validation and `SharedApiSwapRaceSpec` cover them.
- **`FailMark` on an open instance** (an async build's init deadline): the model does not track whether a provider ever
  became ready, so a deadline may fire on any open instance there.
- **A swap's SDK task that runs late.** A swap's `shutDownOld` runs on the SDK's executor after the swap ended; when a
  later swap has moved the last slot off that provider by then, it shuts the provider down although its decision on
  time was to leave it. The library cannot see that task, so the replay waits for the SDK's executor after each swap
  ends (`drainSdk`), as before a close, and compares the library.
- **The registrations a library-absorbed wrapper leaves for the SDK to reuse**, above: the model's `registered` does not
  follow them.

## When its code changes

`code-paths` lists the code this model describes. A pull request that changes one of those files without changing this
directory states why in its description, with a line `formal/registry: unaffected because <reason>`; the `Formal model`
workflow's `model-or-reason` job checks it.
