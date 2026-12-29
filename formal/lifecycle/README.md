# Provider lifecycle model

`Lifecycle.tla` is a TLA+ model of how `FeatureFlagsLive` swaps, watches and shuts down providers, with the OpenFeature
Java SDK (1.23.0) as its environment. TLC, the TLA+ model checker, explores every order the actions in it can happen in,
for a small configuration, and checks a set of invariants in every state it reaches.

```sh
curl -sSLo tla2tools.jar https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config Lifecycle.cfg Lifecycle.tla
```

`-deadlock` turns off TLC's deadlock check: a state with no action enabled is not an error here. The full configuration (`Lifecycle.cfg`) has the initial
provider and three others, three swaps of any of them (a provider may be installed again, `P0` included) and two
provider events, from either start (the sync build's ready provider, or the async build's still initializing). The
three others are interchangeable, so TLC checks one ordering of them (`SYMMETRY ProviderSymmetry`): about 174 million
distinct states, about 40 minutes on a laptop and over an hour on a CI runner, so it runs on main and on demand. Pull
requests check `LifecyclePR.cfg`, the same with one provider event: about 34 million distinct states, about 15 minutes. Each registration of a provider counts its own `initialize()` outcome and
shutdowns, so `ShutDownAtMostOnce` and `ClosedCleanly` are per registration. Each start is checked for an instance
that owns its API and for one that shares it (`owns`): only an owner records orphans and tears the API down.

The SDK's `shutDownOld` skips the previous provider only while its old registration is still bound. A provider
installed again gets a new registration, so the SDK shuts it down anyway once the registration that replaced it
returns; in one slot the skip needs the same provider set again, which the model does not take (#711). So `SdkInitOk`
always queues the previous provider's shutdown, `SdkShutDownOld` runs it later as the SDK's executor does, and two
guards keep it off a provider that serves again (`BoundNotShutDown`): the step's `HeldBy` refusal while the registration
that replaced it initializes, and `~oldPending[p]` once it has returned. `Admit` waits for that shutdown, bounded, and
when the bound elapses with the call still owed (`ManagedProvider.sdkShutDownOwed`) it refuses the swap
(`StillShuttingDown`), whoever else shut the provider down meanwhile. So the guard is exact: the swap starts only once
the SDK's call has run. `Admit` reads both from one record and the swap holds its lock from there on, so neither can
turn false between the check and the start.

Behind the constant `Branches`, the model also takes the branches a single slot with instant waits leaves out. Every
cfg above sets `Branches = {}`, which leaves their state spaces as they were but for `Shutdowns.cfg`'s, a little smaller
since a swap back to a provider whose shutdown hangs is refused, as the code refuses it; two more cfgs turn them on, on
`Shutdowns.cfg`'s bounds. The trace check turns them all on, and `LifecycleBranchesSpec` records a run of each
("Trace validation"):

| Branch | Actions | Checked by |
|:--|:--|:--|
| `watcherElapsed`: the orphan watcher's bounded wait for the SDK's shutdown elapses, and it shuts the provider down itself; the SDK's late call then meets the ended cycle | `OrphanResolvedWaitElapsed`, `SdkShutDownOldAbsorbed` | `Branches.cfg` |
| `rollbackTimeout`: a rollback's own wait times out, and the restored provider's `initialize()` runs on | `SwapRollbackTimeout` | `Branches.cfg` |
| `lateReturn`: a `shutdown()` that hung returns after all (a hung call stays `running` until then) | `ShutdownReturnsLate` | `Branches.cfg` |
| `sibling`: a sibling instance on the API swaps off a provider, and the SDK's shutdown of it is queued for the sibling's slot | `SiblingMovesOff`, `SdkShutDownSibling` | `Siblings.cfg` |
| `ownerTearDown`: the API's owner retires this instance and tears the API down | `SiblingOwnerTearDown` | `Siblings.cfg` |
| `build`: behaviours start inside a synchronous build, which the owner may retire before it seeds the status | `InitBuilding`, `BuildSeed` | `Siblings.cfg` |

A shutdown that reaches a provider and hangs keeps it `running` (`ManagedProvider.shutDownRunning`), so a swap back to
it is refused (`StillShuttingDown`) in every cfg whose providers may hang, and the rollback refuses it too. The init
watchdog, the only path that shuts down a provider while it stays bound, is outside the model, so there the rollback's
refusal is unreachable (`RollbackDuringHungShutdownSpec` pins it).

## What it checks

| Invariant | Meaning |
|:--|:--|
| `TypeInv` | Every variable has its type. |
| `FinalNotReady` | Once shutdown has completed, the status stays `NotReady` (a later shutdown call shows `ShuttingDown` while it runs). |
| `NotReadyDuringSwap` | While a swap is in flight the status is `NotReady`, whatever events arrive, until the swap has its outcome. |
| `OutcomeFollowsSettled` | A successful swap's outcome is the status of the state the SDK reported for the new provider, until the swap reads the slot again. |
| `GateDownWhenIdle` | The swap gate is down whenever no swap holds the lock. |
| `OneLockHolder` | A swap and a shutdown never run at once. |
| `NoConcurrentInit` | No provider has `initialize()` entered while an earlier call runs. |
| `ShutDownAtMostOnce` | No registration of a provider is shut down twice. |
| `BoundNotShutDown` | While the instance is live, the provider bound to its slot has not been shut down. |
| `BoundNotShuttingDown` | While the instance is live, no `shutdown()` of the provider bound to its slot is still running, from this registration or an earlier one. |
| `StatusFollowsSdk` | Outside a swap or shutdown, once the installed provider's events are delivered, the status is the one the SDK's state for it implies (or `Fatal`, which no event leaves), and the slot binds the installed provider. |
| `InstalledIsBound` | Outside a swap and a shutdown, the provider the instance reports, and shuts down at its close, is the one its slot binds. |
| `ClosedCleanly` | When the scope of an instance that owns its API closes, nothing is pending and the last registration of every provider the instance registered was shut down exactly once. (One that shares its API leaves its providers to the API's owner.) |

`mutants.py` puts each fixed lifecycle bug back into the model and checks that one of these invariants catches it:

| Bug put back | Caught by |
|:--|:--|
| A failed swap rolls back onto a provider still initializing (#619) | `NoConcurrentInit` |
| Shutdown does not wait for a swap in flight (#565) | `NotReadyDuringSwap` |
| `STALE` moves the status only from `Ready` (#613) | `StatusFollowsSdk` |
| A swap into a `STALE` provider ends `Ready` (#617) | `OutcomeFollowsSettled` |
| A timed-out swap forgets the provider it replaced (#564) | `ClosedCleanly` |
| The status follows the event type, not the SDK's state (#601) | `StatusFollowsSdk` |
| A swap does not read the SDK's state once its gate drops (#619) | `StatusFollowsSdk` |
| A swap reads an `ERROR` reported right after `initialize()` returned as a failed initialization (#623) | `BoundNotShutDown` |
| A rollback reads such an `ERROR` from the restored provider as a failed rollback (#623) | `ShutDownAtMostOnce` |
| The watcher of a timed-out swap's provider reads such an `ERROR` as a failed initialization (#623) | `ShutDownAtMostOnce` |
| A swap after shutdown is not refused (#631) | `FinalNotReady` |
| A failed swap that never bound its provider reads a still-initializing provider as `Ready` (#634) | `StatusFollowsSdk` |
| The async build does not record its provider as initializing (#635) | `NoConcurrentInit` |
| The scope close does not wait for a swap in flight (#636) | `ClosedCleanly` |
| A swap after the scope close is not refused (#665) | `ClosedCleanly` |
| A rollback refused before it binds keeps the previous provider installed (#1011) | `InstalledIsBound` |
| A rollback refused before it binds leaves the previous provider running (#1011) | `ClosedCleanly` |
| A provider still initializing is installed again (#669) | `NoConcurrentInit` |
| A provider a timed-out swap still holds is installed again | `BoundNotShutDown` |
| A provider a registration still initializing replaced is installed again (an instance sharing its API records no orphans) | `BoundNotShutDown` |
| A provider whose queued shutdown has not run is installed again: `Admit`'s wait elapses at its bound and the swap proceeds (#728, #1096) | `BoundNotShutDown` |
| The swap gate never goes up | `NotReadyDuringSwap` |
| The swap body is interruptible: an interrupt of the caller skips the outcome and the rollback | `StatusFollowsSdk` |
| The re-read of the slot after the outcome is interruptible (#717) | `StatusFollowsSdk` |
| An interrupted swap does not drop its gate | `GateDownWhenIdle` |

And each bug in an optional branch's guards, on the cfg that turns the branch on:

| Bug put back | Cfg | Caught by |
|:--|:--|:--|
| The watcher's own shutdown counts as the SDK's: a swap back no longer waits for the SDK's call still queued (#1097) | `Branches.cfg` | `TearDownOnce` (bound and still owed the call), one step before `BoundNotShutDown` |
| A provider whose `shutdown()` still runs is installed again (#890) | `Branches.cfg` | `BoundNotShuttingDown` |
| The bind does not read a sibling's queued shutdown (#1099) | `Siblings.cfg` | `BoundNotShutDown` |
| Neither the swap nor the bind reads a sibling's queued shutdown (#1099) | `Siblings.cfg` | `BoundNotShutDown` |
| A build the API's owner retired while it waited is seeded (#1100) | `Siblings.cfg` | `FinalNotReady` |

The swap's own refusal of a sibling's queued shutdown is no mutant on its own: the bind refuses the same swap later, and
removing only the earlier refusal changes no state an invariant reads. No recorded run reaches it either: the sibling
run is refused at admission, by the shutdown the SDK owes the provider (`SwapRefusedStillShuttingDown`), before the
swap's own check. `witness.py` also requires each branch reachable on its cfg: a never-predicate per branch
(`NoWatcherSelfShutdown`, `NoRollbackTimeout`, `NoLateReturn`, `NoStillShuttingDownRefusal`, `NoSiblingQueuedAtBind`,
`NoOwnerTearDown`, `NoRetiredBuild`) that TLC must report violated.

The re-read that `SwapReconcile` makes would also correct a swap whose outcome reads the wrong status, as the code's
does. So the #617 mutant is caught by `OutcomeFollowsSettled`, which checks the outcome before that re-read.

## Proved for all sizes

TLC checks every invariant above, but only at `Lifecycle.cfg`'s bounds, and a bug that needs a fourth swap is beyond it.
`LifecycleProofs.tla` proves three of them with [TLAPS](https://proofs.tlapl.us/) for **any** number of providers, swaps,
events and evaluations, for all constants satisfying `ConstantsOK`:

```sh
tlapm --cleanfp LifecycleProofs.tla
```

| Invariant | Checked by |
|:--|:--|
| `TypeInv`, `OneLockHolder`, `GateDownWhenIdle` | **proved** for all sizes, and model-checked |
| every other invariant | model-checked at `Lifecycle.cfg`'s bounds |

`IndInv`, the conjunction of the three, is inductive: `NextInd` proves that every action preserves it. The `Formal
model` workflow's `proofs` job runs the prover on every pull request that changes the model, in a few minutes, and
fails on any unproved obligation. It runs with `--stretch 5`, since the largest steps outrun the default prover
timeouts on a CI runner; a local failure on `Deliver`, `OrphanResolved` or the teardown steps may need the same. The `SwapRollback` case of `NextType` is bounded by Z3's `rlimit` instead (`SMTT("r100")`): Zenon and Isabelle can't prove it, so a Z3 that missed its wall-clock limit on a slow runner failed the job with no code change. Its outcome no longer depends on load, so a model change that outgrows the budget fails on every run; then raise `N`. `N` counts differently per Z3 build: this step needs `r2` on a native Z3 5.3.3 and `r25` on the build CI pins, so check a new value against that build (it runs under `docker run --platform linux/amd64`). A change to `lock`, `gate` or `swap`, or a new action, must update the proofs.

`ConstantsOK` states what the proofs assume of the constants, and TLC checks it too. One clause is easy to miss:
`None \notin SwapRec`. The prover does not know `None` is a model value, so without it a new swap might equal `None`.
`TypeInv` includes `IsFiniteSet(orphans)`, since the teardown counts orphans.

The proofs have teeth, checked by hand on the mutated model:

| Bug put in | `tlapm` |
|:--|:--|
| An interrupted swap leaves its gate up | 2 obligations fail (`GateDownWhenIdle`) |
| The swap's re-read ends the swap but keeps the lock | 1 obligation fails (`OneLockHolder`) |
| Shutdown does not wait for a swap in flight; no swap gate | all proved: neither breaks these three, and TLC catches them through `NotReadyDuringSwap` |

On Apple Silicon, the arm64 TLAPS tarball bundles an x86_64 `z3` that cannot run without Rosetta. The SMT backend then
fails silently, and obligations it would have proved show as failed. Replace `lib/tlapm/backends/bin/z3` with a native
build.

## Evaluation

`Evaluator.gated` makes a lifecycle decision of its own. It reads `swapGeneration`, checks the status, calls the
provider, and then re-checks. The check fails an evaluation on `NotReady`, `Fatal` and `ShuttingDown`, and on any
status while a swap is in flight (`swapInProgress`, the gate). After the call, the answer is returned only if the generation has not moved and no swap is in flight
(`swapInProgress`). Otherwise the evaluation fails with `ProviderNotReady(NotReady)`. The SDK resolves the slot's
provider per call, so without the re-check a provider the swap has already replaced or rejected could answer.

The model has `MaxEvals` evaluations running alongside the lifecycle, as `EvalRead`, `EvalCheck`, `EvalCall` and
`EvalReturn`. The generation is `Gen == swaps`, since only `SwapStart` moves either. `Evaluation.cfg` has one
evaluation on small bounds (two providers besides `P0`, two swaps, one event): 17.2 million distinct states, about two
minutes, on every pull request. Every other configuration has `MaxEvals = 0`, so its state space is unchanged.

**The rollback window.** A failed swap's rollback installs the previous provider again and writes status `Error`
before it registers that provider with the SDK, so for a moment the check reads `Error` while the slot still binds the
failed provider. `SwapRollback` takes all of that in one step, so the model gives the window to the evaluation instead:
while `RollingBack` holds (`SwapRollback`'s own guard), `EvalCheck` may read `Error` as well as `status`
(`CheckedStatus`). Without the gate in the check, an evaluation started there is answered by the failed provider, and
the answer is returned if it comes back after the swap ends. `NotReadyDuringSwap` still reads `NotReady` in this
window, since the lifecycle's status variable does not take the code's transient `Error`. No lifecycle action, proof
obligation, generated trace or replay changes.

The issue that added this stated the contract as: *an answer returned to a caller was produced by a provider that was
installed, with no swap started or in flight, for the whole window between the generation read and the re-check.*
Two invariants carry it:

| Invariant | Meaning | The half it carries |
|:--|:--|:--|
| `NoRejectedAnswer` | A returned answer came from the provider installed when it returned. | No swap started in the window: one that started and ended inside it leaves a different provider installed. |
| `NoAnswerDuringSwap` | No answer is returned while a swap is in flight. | No swap in flight. |

The contract's "installed at the generation read" is dropped on purpose. An evaluation can read the generation while a
swap is in flight that is then refused before binding. `SwapRollbackUnbound` puts the status back to `Ready`, the
check passes, and the provider the rollback kept answers. That answer is correct, and the stricter wording would
refuse it.

`mutants.py` puts in three evaluation bugs:

| Evaluation bug | Caught by |
|:--|:--|
| The answer is returned without the re-check | `NoAnswerDuringSwap` or `NoRejectedAnswer`: it breaks both, and TLC's workers report whichever they reach first |
| The check lets an evaluation through while a swap runs: one started in a failed swap's rollback is answered by the failed provider | `NoRejectedAnswer` |
| The re-check reads only the gate: a swap that starts and ends inside the window leaves the replaced provider's answer | `NoRejectedAnswer` |

**Where the generation moves does not matter.** Moving its increment to the SDK registration, or to the gate's drop, is
caught by nothing, and rightly so. The gate is up from `SwapStart` until after the swap's re-read, which covers every
moment a new provider can be bound before its outcome. The generation's job is a swap that starts and ends inside one
evaluation's window, and for that it only has to move while the gate is up. `ProviderHotSwapSpec` "an evaluation whose
provider call spans a whole swap is not served by the provider the swap replaced" pins that job in the code. Nor
does a re-check that reads only the generation, now that the check reads the gate: an evaluation that passed the check
started with the gate down, so a gate up at its re-check means a swap started since, which moved the generation.

**`SwapStart` stays one step.** The code's swap start writes the gate, then the status, then the generation, under the
swap lock and before the registration. An evaluation that reads the new generation finds the gate already up. One
that reads the old generation with the status already `NotReady` is refused at its check. So taking the three writes
in one step loses no outcome.
Only that step writes the generation's mirror: it is written outside the step's critical section, so a write from every
step could land late and move it back, a reordering this one step cannot show.

Trace validation records no evaluations (`MaxEvals = 0`): the recorded runs check the lifecycle only.

## Actions and the code

Each action is named after the lifecycle probe point (`core/.../internal/LifecycleProbe.scala`) at the same step, where
there is one.

| Action | Code |
|:--|:--|
| `SwapStart` | `FeatureFlagsLive.setProvider`: lock taken, `LifecycleInput.Admit` (the guards, a `Refuse` before any probe point), then `LifecycleInput.SwapStart` (gate up, `SwapStarted`, generation, `installed`) |
| `SdkBind` | `ProviderRegistration.registerThenAwait`: the SDK binds the new provider and starts `initialize()` |
| `SdkBindFail` | the SDK's registration throwing before it binds (`EventProvider.attach` or `registerGlobalProvider` refusing the provider), or `ProviderRegistration.register` refusing a swap because another registration's `initialize()` of the provider has started since the swap was admitted and the slot does not hold it yet (`StillInitializing`). The model allows any swap in phase `bind` to be refused; trace validation allows the refusal only when the run has not named the swap's provider before its `SwapStart` (`Refusable` in `TraceValidation.tla`): the provider may be attached elsewhere, or initializing in another registration, which a run cannot show. An `initialize()` of the provider that this run started would have refused the `SwapStart` itself. The guard stays out of `Lifecycle.tla`: the model would have to track providers attached elsewhere, a fact only the trace side observes |
| `SdkInitOk`, `SdkInitFail` | the SDK's `FeatureProviderStateManager.initialize` returning or throwing; after a success, the SDK's `PROVIDER_READY` (`ran`) and `ProviderRepository.shutDownOld`, which queues the previous provider's shutdown |
| `SdkShutDownOld` | that shutdown running on the SDK's executor (`ProviderRepository.shutdownProvider`), through `CallShutdown`: the wrapper reaches the provider's `shutdown()` once per cycle and records `ProviderShutDown`, then `ShutdownReturned(ok)` if it returns; a throw is logged by the SDK, a hang is the executor's |
| `SwapDone` | `setProvider`: `Replaced`, `SwapSucceeded(settled)`; `Registration.settle` deciding by the wrapper's `initialize()` outcome |
| `SwapTimeout` | `setProvider`, timeout branch: `SwapFailed`, `Replaced`, `OrphanRecorded` (`recordOrphan`) |
| `SwapFailNoRollback` | `setProvider`, failure branch when the previous provider's `initialize()` still runs: `SwapFailed`, `OrphanRecorded` |
| `SwapRollback` | `setProvider`, failure branch, `rollBack`: `restoreSdkRegistration` (probe point `RollbackBind`), then `Replaced` and `RollbackSucceeded(settled)`; or `cleanupUnboundFailedProvider` when `initialize()` threw, which is `CallShutdown` of the failed provider through `boundedProviderShutdown` (a throw is logged, a hang abandoned at the bound). Not while a `shutdown()` of the previous provider still runs: that is `SwapRollbackRefused` |
| `SwapRollbackTimeout` | `setProvider`, failure branch, `rollBack`: the restored registration's wait times out (`stillHolds`): `Replaced` (`replacedBy`) and, for an owner, `OrphanRecorded` of the failed provider against the restored registration (`recordOrphan`); the restored provider's `initialize()` runs on. Only with `rollbackTimeout` |
| `SwapRollbackRefused` | `setProvider`, failure branch, `rollBack`: `restoreSdkRegistration` refused before it binds (the SDK's domain-scoped binding check, a repository shutting down, a stale attachment whose registration still has work queued, the previous provider's `shutdown()` still running after the bounded wait, which makes the action reachable for a single instance), with the slot still binding the failed provider: probe point `RollbackRefused`, `Reinstall` of the failed provider, and `releasePrevious`, which is `CallShutdown` of the previous provider through `boundedProviderShutdown` for an instance that owns its API, or `ApiInstances.leaveBehind` for one that shares it |
| `SwapRollbackUnbound` | `setProvider`, failure branch: `failedBeforeBinding`, `RollbackUnbound(before)` |
| `SwapReconcile` | `setProvider`, after every outcome: `GateDown`, probe point `SwapReconcile` (and `LateReady` after a timeout), then `reconcileRegistration`, which reads the binding and the slot and applies their state in one lifecycle step, as the model's action does, and the replay of a deferred watchdog deadline; inside the swap's uninterruptible region, with the lock held |
| `CallerInterrupt` | an interrupt of `setProvider`'s caller, which takes effect only in the phases in `Interruptible`: none, since the swap body and the re-read run uninterruptibly (`runSwap`'s `.uninterruptible`) |
| `Die` | none: a provider that stops working without reporting it. Only with `AllowDeath` (`Witness.cfg`) |
| `EvalRead`, `EvalCheck`, `EvalCall`, `EvalReturn` | `Evaluator.gated`: the `swapGeneration` read, `checkProviderStatus` (the status, and the gate), the provider call through the SDK client, and the re-check (probe point `GateRechecked`) |
| `Emit`, `EmitStaleWhileStarting` | a provider's `emit`; the SDK's `FeatureProviderStateManager.onEmit` |
| `Deliver` | `EventBridge.onSdkEvent` and `applySdkSignal` |
| `OrphanResolved` | `OrphanedProviders.settle` on the registration's outcome, after its bounded wait for the SDK's shutdown when `initialize()` returned; otherwise `CallShutdown` of the previous provider through `boundedProviderShutdown`; then `OrphanSettled` |
| `OrphanResolvedWaitElapsed` | `OrphanedProviders.settle` when that bounded wait elapses with the SDK's shutdown still queued (`shutDownInCycle` false): `CallShutdown` of the previous provider through `boundedProviderShutdown`, then `OrphanSettled`; the provider stays owed the SDK's call. Only with `watcherElapsed` |
| `SdkShutDownOldAbsorbed` | the SDK's executor running a queued shutdown on a provider whose cycle the watcher already ended: the wrapper's `shutdown()` returns without reaching it (once per cycle) and records nothing. Only with `watcherElapsed`: without it nothing else shuts a provider down while the SDK owes it the call, so `SdkShutDownOld` keeps the call reaching it, and a fault that put such a shutdown in shows as `TearDownOnce` |
| `ShutdownReturnsLate` | a `shutdown()` that hung returning; the wrapper completes `lastEnded`. Only with `lateReturn` |
| `SiblingMovesOff`, `SdkShutDownSibling` | a sibling instance's swap off a provider ending, which leaves the SDK's `shutDownOld` of it queued for the sibling's slot, and that shutdown running on the SDK's executor. Only with `sibling` |
| `SiblingOwnerTearDown` | the API's owner shutting down or closing: `ApiInstances.retireSiblings` (`FeatureFlagsLive.retire`, `ShutdownStarted` and `ShutdownCompleted` under this instance's swap lock), then `boundedApiShutdown`. Only with `ownerTearDown` |
| `BuildSeed` | the synchronous build's `seedStatus` once `initialize()` returned: `LifecycleInput.Seed`, refused for an instance retired meanwhile. Only with `build`, from `InitBuilding` |
| `ShutdownStart`, `ShutdownDone` | `FeatureFlagsLive.shutdown`; the teardown's `CallShutdowns` is `boundedApiShutdown` (the SDK shuts the bound provider down and runs the shutdowns it queued) and `orphans.resolveAll` (`boundedProviderShutdown` of each unreleased entry's provider) |
| `ScopeClose` | the API scope finalizer in `FeatureFlagsFactories`: takes the swap lock, marks the instance closed, then `boundedApiShutdown`, `orphans.resolveAll`, the same `CallShutdowns` as `ShutdownDone` |

## The library's variables and the code

The library's variables are held by `LifecycleState` (`core/.../internal/LifecycleState.scala`), mostly under the same
names; the rows below say where one is held elsewhere. Every library action is one or more steps of
`LifecycleStep.step`, which `LifecycleStepSpec` tests per action. The event hub is not modelled:
`Lifecycle.whenAdmitted`, which publishes a provider's event, shares the steps' semaphore but runs no step and writes no
record.

| Variable | `LifecycleState` field |
|:--|:--|
| `status` | `status` (stored in the instance's `statusRef`, which the testkit may share) |
| `installed` | `installed` |
| `lock` | `lock` (the swap lock serializes the sequences; the field records which holds it) |
| `gate` | `gate`, mirrored to `swapInProgress` for the evaluator |
| `swap` | `swap` (without `phase` and `settled`: the swap's for-comprehension is the phase) |
| `pending` | not a field: whether the previous provider's `initialize()` still runs (its wrapper's count), read in `setProvider`'s failure branch |
| `prevOf` with `inits`, and `oldPending` (SDK variables) | `replaced`, the registrations with the provider each replaced, until the SDK has nothing left to do to it; the `HeldBy` refusal and the bounded wait before `Admit` read it |
| `orphans` | `orphans`; `OrphanedProviders` keeps the watcher of each entry |
| `shutDown`, `closed` | `shutDown`, `closed` |
| `owns` | `ownsApi`, fixed at construction |
| `bridgeOn` | the bridge's registered handlers (`EventBridge`), not lifecycle state |
| `swaps` (as `Gen`) | `generation`, mirrored to `swapGeneration` for the evaluator once the step has published the status |
| not a model variable | `name`, what the instance knows of the installed provider's name, mirrored to `providerNameRef` inside the step for the event bridge and the hook pipeline |
| `evals` | not library state: each evaluation's progress through `Evaluator.gated` |

## Preconditions

An action's precondition is either **enforced**, a guard the code has, or **assumed**, something the environment is
taken never to do; a **bound** only keeps the state space finite. TLC proves the invariants under both, so an assumed precondition on an action a user can trigger
would hide a bug: each one below is enforced, or names the issue or the documented limit behind it. The SDK's and the provider's
own actions (`SdkBind`, `SdkInitOk`, `Emit`, `Deliver`, ...) model what those do and are not listed.

| Action | Precondition | Kind | Code, and what checks it |
|:---|:---|:---|:---|
| `SwapStart` | `lock = "free"` | enforced | `setProvider` runs under `swapLock`; fixture `reject/swap-inside-a-swap` |
| `SwapStart` | `~shutDown` | enforced | `LifecycleStep.admit` (`shutDown`); fixture `reject/swap-after-shutdown`, `FeatureFlagsShutdownSpec`, mutant "a swap after shutdown is not refused" |
| `SwapStart` | `~closed` | enforced | `LifecycleStep.admit` (`closed`, set by the scope finalizer's `ScopeClose` of every build, owning its API or not); `LifecycleTeardownSpec`, mutant "a swap after the scope close is not refused" (a run recorded after `ScopeClose` is not validated) |
| `SwapStart` | `~Settling` | assumed | a provider that reports `STALE` from inside `initialize()` is taken at its word, a documented limit (see below) |
| `SwapStart` | `inits[p] = 0` | enforced | `LifecycleStep.admit`, `StillInitializing`: a provider whose earlier `initialize()` has not returned is refused, however many swaps happened since, and installed again once that call returned; `ProviderHotSwapSpec`, three tests "... is refused while its initialize() runs ...", mutant "a provider still initializing is installed again" (recorded runs carry no provider identity, so no trace fixture can show this one) |
| `SwapStart` | `~\E q \in All : prevOf[q] = p /\ inits[q] > 0` | enforced | `LifecycleStep.admit`, `HeldBy` (the record's `replaced`): a provider that a registration still initializing replaced is refused until that `initialize()` returns, since its return makes the SDK shut the replaced provider down; the only such guard of an instance that shares its API; `ProviderHotSwapSpec` "an instance that shares its API refuses the provider a timed-out swap replaced until that swap's provider returns", mutant "a provider a registration still initializing replaced is installed again", and "after a rollback that timed out, the failed provider is refused until the restored provider returns" for the rollback case, which the model does not take (no trace fixture: recorded runs carry no provider identity) |
| `SwapStart` | `~oldPending[p]` | enforced | `LifecycleEffect.AwaitSdkShutDown`, which `Admit` asks for and `FeatureFlagsLive.refuseSwap` runs (probe point `AwaitSdkShutDown`): a provider a registration replaced, once that registration's `initialize()` returned, waits for the shutdown the SDK queued on its executor, which would otherwise reach its new cycle. The wait gives up after `OrphanedProviders.SdkShutDownWait`, and the swap is then refused (`StillShuttingDown`) while the SDK still owes the shutdown (`ManagedProvider.sdkShutDownOwed`), whoever else shut the provider down meanwhile; it proceeds only for a provider another slot of a shared API held when it was replaced, whose shutdown the SDK skips (`LateSdkShutdownSpec`). `ProviderHotSwapSpec`, the same two tests, "a provider a successful swap replaced waits ...", "a failed provider a successful rollback replaced waits ...", "the wait for the SDK's shutdown is bounded ...", mutant "a provider whose queued shutdown has not run is installed again" (no trace fixture, for the same reason) |
| `SwapStart` | `~\E o \in orphans : o.prev = p` | enforced | `LifecycleStep.admit`, `PendingOrphan` (the record's `orphans`; an instance that owns its API): the provider a timed-out swap replaced is refused until that swap's provider settles, since settling may shut it down; `ProviderHotSwapSpec` "the provider a timed-out swap replaced is refused until the swap's provider settles", mutant "a provider a timed-out swap still holds is installed again" (no trace fixture, for the same reason) |
| `SwapStart` | `p # bound` | enforced | `setProvider` returns at once, without a swap, when the slot already binds the provider by the SDK's own matching rule (`Bound.alreadyBound`, probe point `SwapSkipped`), since the SDK would reuse that registration and change nothing; `ProviderHotSwapSpec` "installing the bound provider changes nothing". No trace fixture: recorded runs carry no provider identity. No mutant: dropping the guard makes the model run an `initialize()` the SDK does not run, which no invariant observes |
| `SwapStart` | `~running[p]` | enforced | `LifecycleStep.admit` asks for the wait while a `shutdown()` of the provider still runs (`Admit`'s `shuttingDown`, `ManagedProvider.shutDownRunning`), and the swap is refused (`StillShuttingDown`) if it is still running at the bound; mutant "a provider whose shutdown is still running is installed again" (`Branches.cfg`), `LifecycleBranchesSpec` "a swap back while the SDK's shutdown() of the provider hangs is refused ...", fixture `reject/swap-back-admitted-while-its-shutdown-hangs` |
| `SwapStart` | `~sibPending[p]` | enforced | `ApiInstances.shutdownQueued`: a swap to a provider a sibling slot's swap moved off while the SDK's shutdown of it is still queued is refused; mutant "no check reads a sibling's queued shutdown" (`Siblings.cfg`), `QueuedShutdownSpec`, fixture `reject/swap-started-to-a-provider-a-sibling-left-queued` (the trace check catches this guard alone, which no mutant can: with it gone the bind still refuses the swap, so no invariant breaks) |
| `SwapStart` | `~building` | enforced | structural: a synchronous build returns its instance only after it seeded the status, so no swap, shutdown or scope close of it starts before `BuildSeed` |
| `SwapStart` | `swaps < MaxSwaps` | bound | the swap budget that keeps the state space finite; not a property of the code |
| `CallerInterrupt` | `swap.phase \in Interruptible`, which is empty | enforced | `runSwap`: the swap body and the re-read of the slot after it are one `.uninterruptible` region, so an interrupt of the caller waits for the swap to finish; `SetProviderInterruptSpec` "interrupted during a swap that times out, a READY dropped while the gate was up is still applied", fixture `reject/swap-without-reconcile`, mutants "the swap body is interruptible" and "the reconcile is interruptible". An interrupt while the caller waits for the lock changes no state, so it has no action |
| `ShutdownStart` | `lock = "free"` | enforced | `shutdown` runs under `swapLock`; fixtures `reject/shutdown-inside-a-swap` and `reject/recorded-shutdown-without-the-lock` |
| `ShutdownDone` | `lock = "shutdown"` | enforced | structural: the second half of `shutdown`, in the same permit as `ShutdownStart`, so no run shows one without the other |
| `ShutdownDone`, `ScopeClose` | `~Settling` (in `TearDown`) | assumed | the teardown waits for a provider that reported `STALE` from inside `initialize()` to finish starting; the code tears down regardless. The same documented limit as `SwapStart`'s |
| `ScopeClose` | `lock = "free"` | enforced | `scopeFinalizer` takes `swapLock`; fixture `reject/swap-without-outcome`, `LifecycleTeardownSpec`, mutant "the scope close does not wait for a swap in flight" |
| `ScopeClose` | `~closed` | assumed | a scope closes once; not an action a user can repeat |
| `ShutdownStart`, `ScopeClose` | `~building` | enforced | structural, as `SwapStart`'s |
| `SdkBind` | `~sibPending[swap.new]` | enforced | the bind-time refusal (`ProviderRegistration`'s `refuseSwappedOff`), for a swap admitted before the sibling moved off the provider; mutant "the bind does not read a sibling's queued shutdown" (`Siblings.cfg`), fixture `reject/bind-admitted-while-a-sibling-left-it-queued` |
| `SwapRollback`, `SwapRollbackTimeout` | `~running[swap.prev]` | enforced | `restoreSdkRegistration` refuses a previous provider whose `shutdown()` still runs after the bounded wait, which is `SwapRollbackRefused`; unreachable in the model (nothing shuts a provider down while it stays bound but the init watchdog, outside it), so `RollbackDuringHungShutdownSpec` pins it |
| `BuildSeed` | `~shutDown /\ ~closed` (in the status it writes) | enforced | `LifecycleStep`'s `Seed`, which leaves the status of a retired or closed instance alone; mutant "a build retired while it waits is seeded" (`Siblings.cfg`), fixture `reject/build-retired-before-its-seed-seeded-ready` |
| `SdkBindFail` | `~Step.seenBefore \/ sibPending[swap.new]` (in `TraceValidation.tla`, not the model) | enforced | the registration refuses a provider that is attached elsewhere or initializing in another registration; a run shows neither for a provider it has already named, so only an unnamed one may be refused, or one a sibling's swap left the SDK's shutdown of queued (the bind-time refusal); fixture `reject/refused-swap-back-to-a-settled-provider`, `accept/refused-swap-to-a-provider-the-run-has-not-named` |
| `Init` | `InitWith`, `InitAsync`, or `InitBuilding` with `build` | the starts | the sync build hands over a `READY` provider, the async build one still initializing (recorded as pending); an async provider whose `initialize()` threw is `InitAsync` followed by `SdkInitFail`; `InitBuilding` is the sync build before it seeds |

`preconditions.py` checks that each fixture in the table is the run its precondition rules out: it deletes the
precondition and validates the fixture again, which must then be accepted. The `traces` job runs it with the
checker's self-test.

`LifecycleInterleavingSpec` pairs every primary with every competitor except two kinds the docs give no outcome for:
interrupting a provider-event primary (the interrupt has no lifecycle step to land in), and releasing hangs beside a
primary whose provider does not hang.

## Checked on the live record

The concurrent simulation (`ConcurrentSimulationSpec`) also checks the model's safety invariants against the running
instance's own record, `LifecycleState`, read through `FeatureFlagsLive.lifecycleSnapshot` (`ModelInvariants` in the
simulation module). Every lifecycle step publishes one whole record, so a read is always the state between two steps,
whichever thread reads it. The checks run at every lifecycle probe point the simulation's perturber sees and after
every command; a violation fails the run with its plan and schedule seed. This needs no trace that maps onto the model,
so a run the trace check skips is still checked here.

| Invariant | On the live record | Where |
|:--|:--|:--|
| `GateDownWhenIdle` | `lock != Swap => !gate` | always |
| `OneLockHolder` | `(lock == Swap) == swap.isDefined` | always |
| `FinalNotReady` | `shutDown => status == (if lock == Shutdown then ShuttingDown else NotReady)` | always |
| `BoundNotShutDown` | while neither shut down nor closed and no sequence holds the lock, the installed wrapper is not shut down in its cycle. Not under the shutdown lock, because the code tears down before it sets `shutDown`, which the model's `ShutdownDone` does in one action; not under the swap lock, because `installed` is then already the incoming provider, which the model's `bound` is not until the SDK binds it | while the lock is free |
| `NotReadyDuringSwap` | with a swap in flight, the status is `NotReady`: the code keeps no swap phase, so only on the swap's own fiber at `SwapBind`, `SdkBind`, `SwapTimeout`, and the `ApplySignal` of its outcome (`SwapSucceeded` or `SwapFailed`), just before that outcome is applied | at those points |
| `StatusFollowsSdk` | not checked: the SDK slot and the record cannot be read together, and "no undelivered event" is not observable | trace validation and replay |
| `OutcomeFollowsSettled` | not observable: the code keeps no `settled` | trace validation and replay |
| `ShutDownAtMostOnce`, `TearDownOnce`, `ClosedCleanly` | the simulation's end checks (each leaf shut down exactly once, the end state; a stack a rollback registered again after its `initialize()` failed, at least once and at most once per `initialize()`) | end of run |

`codemutants.py` puts a bug into the code for each of `GateDownWhenIdle`, `OneLockHolder`, `BoundNotShutDown` and
`NotReadyDuringSwap`, and requires the simulation to fail naming that invariant; it recompiles core per mutant, so CI
runs it on main and on demand. `InstalledIsBound`'s bug needs a rollback the SDK refuses before it binds, which no
provider the simulation generates causes, so `LifecycleBranchesSpec` forces that rollback, checks the invariant after it,
and must fail for that bug instead. `FinalNotReady` is checked on every run, including those with a mid-run shutdown
(`shutdownAfterSwap`), but its bug, a late event moving a shut-down instance's status, cannot be reached there: a
shutdown stops the event bridge before it tears down, and ShuttingDown is sticky until then, so no event moves the
status after it. With a mid-run shutdown, the
live checks do catch a shutdown that does not wait for a swap in flight (`OneLockHolder` and `GateDownWhenIdle`).

## Trace validation

The model is only worth what it says about the code, so runs of the code are checked against it. With `ZOF_TRACE=1`,
`LifecycleModelSpec`, `LifecycleInterleavingSpec`, `LifecycleFaultSpec`, `OrphanedProviderSpec`, `ProviderNameSpec`,
`ChoreographyReplaySpec` and `LifecycleBranchesSpec` record every lifecycle probe point each run passes, one ndjson file per run (`TraceProbe` and `TraceRecording` in
core's tests, which testkit's tests depend on; `ZOF_TRACE_DIR` sets the directory, `target/traces` by default). A run
records only when it builds through `FeatureFlagsFactories`, which takes the probe: runs that build
through a public factory (`fromProvider`, `fromAcquireAsync`), or whose build fails, record nothing. A run of several
instances on one API tags each line with its instance (`TraceProbe.forInstance`) and is checked as the instance its
`Begin` names sees it (below). `LifecycleBranchesSpec` records the optional branches: a swap back refused while the
SDK's shutdown of the provider is late, and again after the watcher shut it down itself; a rollback whose own wait
times out, as owner and as non-owner; a rollback refused before it binds; a hung `shutdown()` that refuses a swap back and returns late; a swap refused,
at its start and at its bind, because a sibling's swap left the SDK's shutdown of its provider queued; the API's owner
retiring a live non-owner and tearing the API down; and a synchronous build the owner retires before it seeds. Its
runs set up each case with holds at probe points and provider latches, and record each `setProvider` they see refused
(`SwapRefused<why>`, through `TraceProbe.environment`) once it has returned.
The concurrent simulation (`ConcurrentSimulationSpec`, in the simulation module) records too: every plan's run, under
its seeded schedule perturbation, written as `concurrent-<schedule seed>-<id>.ndjson` with the plan beside it
(`.plan.json`), which replays a rejected run through the simulation's regression corpus. Its runs reach swaps,
rollbacks, events racing swaps, throwing shutdowns at scope close, explicit shutdowns mid-run, and timed-out swaps
whose stalled `initialize()` settles later (`SwapTimeout`, `OrphanResolved`, `SwapFailNoRollback`), many times over;
they do not reach `Watchdog`, which the suites above do.

**Action coverage.** `TraceValidation.tla` keeps a history variable, `took`, that each step sets to the model action
it takes (`Lib` for a library step, `Env` for an SDK step, `""` for the trace's own `InitOutcome` and `ShutDownOld`
records), and its `VIEW TView` leaves `took` out of the fingerprint, so the search is no larger. The behaviour TLC
prints for an accepted run therefore names every step, the SDK's included, which TLC's own state headers do not (they
all read `TraceStep`). A run is credited only with the steps it forces: its library steps (its labels), an
`initialize()` outcome when it pins outcomes, a queued shutdown when it pins those, and a refused binding. Where a run
leaves an SDK step free, several behaviours can match it and which one TLC prints depends on its workers, so taking the
step there is no evidence; the provider's own events (`Emit`, `EmitStaleWhileStarting`) are never pinned, so
`UNCREDITED` leaves them out of the verdict. `validate.py --actions` fails when any other action of `LifecycleNext` is
taken by no accepted run, unless `UNREACHABLE` lists it with a reason; an entry a run does take fails too, so the list
cannot go stale. An undecided run counts for nothing, and the report says so when a check with one fails. CI saves the suites' accepted runs' actions (`--save-taken`) and counts them in with the simulation's
(`--with-taken`), so one verdict spans both, and writes the report to the job summary with the acquire and registry
models' coverage.

What fails the build and what is only reported: `action_coverage` in `formal/tracecheck.py` fails when an action is
taken by no accepted run, when an action listed as unreachable is taken after all, when either list names something
that is not an action of `LifecycleNext`, and when no run was accepted. The number of accepted runs taking each action
is only reported. The two lists, in `validate.py`:

| List | Action | Why |
|:--|:--|:--|
| `UNREACHABLE` | `Die` | The trace check's constants set `AllowDeath = FALSE`: a silent death leaves no probe point to pin it to. |
| `UNREACHABLE` | `CallerInterrupt` | `Interruptible` is empty: the swap runs uninterruptibly, so an interrupt has no step to land in. |
| `UNCREDITED` | `Emit` | A provider's event, which TLC's search places wherever a delivery or reconcile can read it. |
| `UNCREDITED` | `EmitStaleWhileStarting` | A provider's `STALE` while it starts, placed by the search, never recorded. |
| `UNCREDITED` | `SdkShutDownOldAbsorbed` | A queued SDK shutdown that meets a cycle the watcher ended leaves no record (the wrapper records a cycle's first call only), so the search places it, in a pinned run too. |

The trace check's constants turn every optional branch on (`Branches`, all six): a run takes a branch's step only at
its label, except two the code records nothing for, which are free where a later label reads them: the absorbed SDK
shutdown above, and a hung `shutdown()` returning in a run that records no `ShutdownReturnsLate`.
So a swap admitted while its provider's shutdown hangs is rejected only in a run that records the hang;
`LifecycleBranchesSpec` asserts the refusal itself. A run with two instances is projected onto the instance under
test, and the projection follows the other instance's successful swap only: its rollback, which also leaves the failed
provider's shutdown queued, sets no `sibPending`, and no recorded run takes it.

An `UNREACHABLE` entry that a run starts taking fails until it is removed. An `UNCREDITED` action is left out of the
verdict either way. A new action of `LifecycleNext` fails the check until a run takes it or a list says why none can.

The report is the `recorded-traces` job's summary in the `Formal model` workflow, under "Lifecycle model: actions the
recorded runs take", on a pull request that runs the workflow (one touching `formal/` or the code a model maps), on
`main` and nightly (03:17 UTC). The nightly run records the concurrent simulation at ten times the budget from a
rotating seed. When the job fails, the traces are kept as the `lifecycle-traces` artifact for 14 days. To run it locally, with the jars fetched as in `docs/development.md` ("Probe choreographies"), from the
repository root:

```sh
ZOF_TRACE=1 ZOF_TRACE_DIR=$PWD/traces sbt "testkit/testOnly zio.openfeature.testkit.LifecycleInterleavingSpec zio.openfeature.testkit.ChoreographyReplaySpec"
cd formal/lifecycle
python3 validate.py tla2tools.jar CommunityModules-deps.jar --actions ../../traces
```

Two suites alone leave some actions untaken, so this fails and names them (`SdkBindFail`, `SwapRollbackRefused`,
`SwapRollbackUnbound`). The full verdict needs every suite CI records and the simulation's runs, counted in with
`--save-taken` and `--with-taken` as `.github/workflows/formal.yml` does.
`trace_labels.py` turns a run into the library actions above, with what the run recorded about each (a provider
named only once it has initialized, such as a multi-provider, is `unknown` at `SwapStart`; its `InitOutcome` names it,
fixture `accept/recorded-stale-from-a-provider-named-once-it-initialized`): a delivered
event's type, whether a swap or its rollback ended `STALE`, whether the rollback succeeded. `TraceValidation.tla` then
lets TLC search for a behaviour of `Lifecycle` that takes exactly those library steps in that order, with the SDK's
steps (an `initialize()` returning or throwing, a provider emitting) free, except the two kinds a run records. The
registered wrapper's `InitEntered` and `InitReturned` points mark the SDK's steps and are not labelled; its `InitOutcome`
point is, recorded just before the outcome is published to whoever waits on it: `SdkInitOk` and `SdkInitFail` then take
only the outcomes the run recorded, so a `SwapStart` of a provider whose `initialize()` has not ended, or of one
replaced while the replacing `initialize()` runs, is rejected rather than rescued by an outcome placed just before it.
Likewise a `ProviderShutDown` outside a teardown on the SDK's executor is labelled `ShutDownOld`, and `SdkShutDownOld`
takes only those, so a `SwapStart` of a provider the SDK has queued a shutdown for is rejected unless the run saw that
shutdown first. Init outcomes are pinned in every run whose recorder says on `Begin` that it records them all (`pins`), and queued
shutdowns in a run that records some, since the wrapper records only a provider's first `shutdown()` of a cycle; an
older recording leaves both free. Its `ProviderShutDown` and `ShutdownReturned(ok)` points
are counted on the teardown they fall in (how many providers the teardown shut down, how many of those calls threw,
how many returned at all), and `TearDown` may shut down no more providers, and no more of each behaviour, than the
run counted (the SDK's executor can run a queued shutdown inside the teardown that the model placed before it, when
the watcher's bound elapsed, so the run may count one more); the build's `BuildBind` with `owns` true, or an `OrphanRecorded`
point, marks the run's instance as owning its API, the topology whose teardown the counts constrain (an owned run that
records no orphan is checked against the owning topology too: `reject/owned-scope-close-shuts-nothing`); the shutdown
points outside a teardown that are not the SDK's queued shutdown (an orphan's settle, a rollback's cleanup) stay free. A run is accepted when such a behaviour
exists. The check is of the order of the library's steps and what was recorded about them, and of the status
two kinds of step leave: `StatusWritten` (recorded by `EventBridge` once per transition it writes, with the new status; `SwapStart`'s `NotReady` goes through the swap's own step and records none)
gives `SwapReconcile` the status the swap ends on, which the model's `SwapReconcile` must write (skipped when the swap
wrote none, or when an event was delivered between its `SwapReconcile` and `SwapDone`, which the code writes after the
step the model compares), and `Deliver` the status written right after it (when one delivery alone is waiting for its
write, and not for `Fatal`). A delivery inside a swap after `GateDown`, from the provider the slot binds, is a `Deliver`
too: the code's gate is down there, the model's drops it and the reconcile reads the state the event reported. Such a
step reads the SDK's state, which an emit not delivered yet may have set (the SDK sets the state in the emit task and
runs the handlers on a separate pool, so a later emit can overtake an earlier event's handler), so the model may emit
first: for a `Deliver` its own kind, even while one is pending, and for either step a kind the run delivers later
(fixtures `accept/recorded-delivery-reads-a-later-emit`, `reject/delivery-writes-a-state-no-later-emit-set`). A wider
rule would let the model emit whatever status a wrong run recorded. A delivery from the bound provider while a swap's
gate is up is dropped by the gate, so it is no `Deliver`, but the state it set is still the SDK's when the swap's
`SwapReconcile` reads it: that label carries the kinds the gate dropped (`dropped`), the model may emit one of them
before the reconcile, and `MaxEvents` counts them with the deliveries (fixtures
`accept/recorded-emit-dropped-under-the-gate-read-by-the-reconcile`, `reject/reconcile-error-without-a-dropped-emit`).
The statuses the other steps leave are not compared, which `LifecycleModelSpec`'s own oracle does. A trace TLC cannot decide in time is reported as
undecided without failing the run, and a run that checks no trace at all fails. A TLC that cannot run, or whose output
says neither way, is a tool error, never a rejection, and fails the run and both halves of the self-test
(`test_validate.py` checks this without the TLC jars).

```sh
curl -sSLo tla2tools-1.8.0.jar https://github.com/tlaplus/tlaplus/releases/download/v1.8.0/tla2tools.jar
curl -sSLo CommunityModules-deps.jar https://github.com/tlaplus/CommunityModules/releases/download/202610262215/CommunityModules-deps.jar
python3 validate.py tla2tools-1.8.0.jar CommunityModules-deps.jar --selftest traces
python3 validate.py tla2tools-1.8.0.jar CommunityModules-deps.jar ../../testkit/target/traces
```

Reading the traces needs the community modules' `Json`, which needs TLC 1.8.0; the model check itself stays on 1.7.4.
`--selftest` checks the checker: the runs under `traces/accept` must be accepted and those under `traces/reject`
rejected, among them a run recorded with shutdown's lock removed from `FeatureFlagsLive`. The `Formal model` workflow
runs the self-test, and records these suites and validates every run (its `recorded-traces` job), on every pull
request as well as on `main`, nightly and on demand.

| Probe point | Library action |
|:--|:--|
| `SwapStart(provider)` | `SwapStart`, naming the provider it installs |
| `SdkBind`, `SwapTimeout`, `SwapRollback`, `SwapReconcile` | the action of the same name |
| `ApplySignal(SwapSucceeded(settled))` | `SwapDone`, pinned to the settled state |
| `OrphanRecorded` in a swap with no other outcome | `SwapFailNoRollback` |
| `ApplySignal(SwapFailed)` in a swap that ends with no timeout, rollback or recorded orphan (an instance that does not own its API records none) | `SwapFailNoRollback`, before the `SwapReconcile` |
| `Begin` with `arg` `pending` (the initial provider's `initialize()` had not settled when the run began) | not an action: the run starts from `InitAsync` instead of the sync build's `InitWith` |
| `DeliverEvent` outside a swap, before any shutdown | `Deliver` |
| `OrphanDropped(previous, watch)` outside a shutdown, inside a swap too (a failed swap settles an earlier swap's entry before it ends) | `OrphanResolved`, naming the entry's provider and the one it watches |
| `InitOutcome(provider, ok)` | `InitOutcome`, which `SdkInitOk` (`ok`) or `SdkInitFail` uses up |
| `ProviderShutDown` outside a teardown, whose `caller` is the SDK's executor (`openfeature-provider-thread-*`) | `ShutDownOld`, which `SdkShutDownOld` uses up |
| `ShutdownStart`, `ShutdownDone`, `ScopeClose` | the action of the same name |
| `SwapRollback` whose rollback bound again (`RollbackBind`), then an `OrphanRecorded` in the same swap (an owner), or the swap's `SwapReconcile` with no `RollbackSucceeded`, `RollbackRefused` or `InitOutcome` of the restored provider between (a non-owner) | `SwapRollbackTimeout`; that `OrphanRecorded` is part of the step |
| `OrphanDropped` of an entry whose previous provider was shut down off the SDK's executor after its claim, while the watched provider's last `InitOutcome` was ok | `OrphanResolvedWaitElapsed` instead of `OrphanResolved` |
| The test's `SwapRefusedStillShuttingDown`, `SwapRefusedShutdownQueued` or `SwapRefusedClosed` | `SwapRefused`: no step, a check that the state refuses the swap there (`Refused` in `TraceValidation.tla`) |
| `ShutdownReturned` outside a teardown, of a call a `StillShuttingDown` refusal of its provider waited on | `ShutdownReturnsLate`, naming the provider |
| `Begin` with `arg` `building`, which the test records before a synchronous build (`TraceProbe.beginBuilding`), and the test's `BuildReturned` | the run starts from `InitBuilding`; `BuildReturned` is `BuildSeed`, pinned to the status the build returned the instance in |
| A sibling's swap off `x` ending (its `SwapDone` after `SwapSucceeded`), `x` named by this instance later and not bound by it | `SiblingMovesOff`, naming `x` |
| The SDK's executor shutting down such an `x` | `SdkShutDownSibling`, naming `x` |
| The owner's `RetireSiblings` while this instance is live, through the end of the owner's teardown | `SiblingOwnerTearDown`, with the status the retirement wrote last and the teardown's counts over this instance's providers |

A run of several instances is first projected onto the one whose build binds the `Begin` provider (`project` in
`trace_labels.py`): its own lines, the test's, and the wrapper lines of the providers it registered; a sibling's lines
become the three sibling labels above or nothing. The fixtures under `traces/accept` include one run per branch label,
and those under `traces/reject` the behaviours the branches' guards rule out: a swap back admitted before the SDK's
late shutdown, or while a hung `shutdown()` still runs; a swap started to, or bound to, a provider a sibling's swap
left queued; and a retired build seeded `Ready`. A swap back admitted after the watcher's own shutdown has no reject
fixture: the SDK's later call to the ended cycle leaves no record, so a run that installed the provider first reads
the same as one that waited.

Points carry the provider objects, not names, so that production, whose probe is a no-op, builds nothing: `TraceProbe`
derives the identity. Each line gains `provider` (the name) and `providerInstance` (the identity hash, which tells apart
providers that share a name) on `Begin`, `SwapStart`, `InitOutcome`, `ProviderShutDown` and `OrphanResolved` and
`OrphanDropped` (their previous provider), `watch` and `watchInstance` on `OrphanResolved` and `OrphanDropped`, `caller` (the thread name, which tells the SDK's executor from the
library) on `ProviderShutDown`, and `provider` (the event's provider name) on `DeliverEvent`. `GateDown` marks the swap
having its outcome with the generation gate about to drop; it is not labelled. `trace_labels.py` names each instance
`q0` (the `Begin` line's), `q1`, ... by first appearance, and `TraceValidation.tla` makes a `SwapStart` or
`OrphanResolved`, `InitOutcome` or `ShutDownOld` match only those providers. A run without identity fields lets each `SwapStart` install a provider
already installed or one canonical uninstalled one (`Candidates` in `TraceValidation.tla`): uninstalled providers have no
state the model reads before `SdkBind`, so this is the symmetry reduction without TLC's `SYMMETRY`, which permuted every state over all orderings of
the providers and set the pace on a long trace.

`OrphanResolved` is recorded at the claim, before the settle's wait for the SDK's shutdown, so the entry's step is taken
from `OrphanDropped`, when it leaves the record (and next the list, which a swap of its provider waits for); the claim is no action. The other points belong to one of those steps, except `SwapSkipped`, a `setProvider` of the bound provider, which is no
action, and `AwaitSdkShutDown`, the wait `SwapStart`'s guard stands for. A run that reaches `Watchdog`, which the
model leaves out, or records an orphan after a rollback that did not time out, is skipped. The SDK's
other steps are free.

### Model-based replay

Trace validation checks the order of a run's library steps; it does not compare states, and it checks only the runs
the suites produce. The replay checks the other direction, with states. `Generate.tla` is `Lifecycle` with every
disjunct of `LifecycleNext` labelled by a ghost variable `act` (the action and its parameters), and `generate.py` runs
TLC in generation mode on it (`-generate`, TLC 1.8): random behaviours of 20 states, written as one ndjson file each,
with every variable of the model after every step. Shutdown and the scope close are held back to the last levels
unless nothing else is enabled, so the sample is not spent in the shut-down state; that only removes choices, so every
behaviour is a behaviour of `Lifecycle`. `generate.py` fails if an action of `LifecycleNext` has no label, and if an
action is never generated, except `CallerInterrupt` (`Interruptible` is empty: the swap body is uninterruptible) and
`Die` (`AllowDeath` is `FALSE`: it sets only a ghost the library never reads), each only while that reason holds.

`LifecycleReplaySpec` (core's tests) folds each behaviour through `LifecycleStep.step`, with no fibers, SDK or timing.
Each library action becomes the inputs the code sends for it, by [replay-map.md](replay-map.md); the SDK's actions
send no input and only change the SDK variables the next input reads. After every step the record's library
variables (`status`, `installed`, `lock`, `gate`, `swap`, `replaced` as `prevOf` with `inits` and `oldPending`,
`orphans`, `shutDown`, `closed`) must equal the model's, a library action's inputs must produce no `Refuse`, no wait
and no `EscalateInitTimeout`, and at every state the step must refuse a swap or a switch, or ask for the wait on a
queued shutdown, exactly where the model's guards the code has say so. Not
compared: `bridgeOn` and `owns` (not fields of the record), `pending` (no field; the action label carries the branch),
and the SDK's variables. The spec also fails if any library action, or any of the cases it counts (a shared API, a
failed rollback, a second shutdown, a provider installed again, each refusal, and so on; the list is in
`replay-map.md`), never occurs in the set. It checks its own teeth: a step whose `SwapStart` leaves the gate down and
a bridge that follows the event's type instead of the SDK's state must each fail the replay, and a second suite that
needs no generated behaviours replays one hand-written behaviour under six planted bugs, each of which must fail it.

```sh
python3 generate.py tla2tools-1.8.0.jar CommunityModules-deps.jar /tmp/behaviours --num 2000 --depth 20 --seed 7
cd ../.. && sbt "-Dzof.lifecycle.behaviours=/tmp/behaviours" "core/testOnly zio.openfeature.LifecycleReplaySpec"
```

`zof.lifecycle.behaviours` (a system property, or the `ZOF_LIFECYCLE_BEHAVIOURS` environment variable) takes files or
directories, comma-separated; without it the suite is ignored, unless `ZOF_LIFECYCLE_BEHAVIOURS_REQUIRED` is set, when
it fails (the `traces` job sets it). The `traces` job runs both on every pull request and
push, 2000 behaviours from a fixed seed, and nightly 20000 from the run's id as the seed; a behaviour the nightly run
fails on is checked in under `mbt-regressions/`, which every run replays too. Writing the replay found one fold in the
model and one gap in the code: after a rollback whose registration failed, the model set the status to the state the
provider settled in while the code leaves the failed swap's `Error` until the reconcile reads it (the model now does
the same); and after a timed-out swap the code's reconcile picked up only a late `READY` or `STALE`, not a `FATAL` the
provider reported under the gate, which `StatusFollowsSdk` requires (the code now reads the slot as after every other
outcome).

### Choreographies: a model behaviour forced on the real runtime

A race TLC finds in the model, or a mutant of it, is a list of actions in one order. `choreography.py` turns such a
behaviour into a script that forces the same order on a real instance, SDK threads included, with no simulated
scheduler: several lifecycle probe points are held at once and let go one at a time. `Choreography` in testkit's tests
is the probe and the runner; `LifecycleInterleavingSpec`'s probe is its one-hold case.

```sh
python3 choreography.py mutant tla2tools.jar CommunityModules-deps.jar "no swap gate" NotReadyDuringSwap no-swap-gate \
  --where 'swap # None /\ bound = swap.new'
python3 choreography.py reach tla2tools.jar CommunityModules-deps.jar 'swap = None /\ status = "Stale"' my-behaviour
python3 choreography.py all        # convert the committed behaviours again, after a change to the table
python3 -m unittest test_choreography
```

`mutant` plants one of `mutants.py`'s bugs and takes TLC's counterexample to the invariant; `reach` takes the shortest
behaviour of the model as it is that reaches a state. Both start from the one initial state the replay builds, a
synchronous instance that owns its API, and run TLC on `Generate.tla`, whose `act` names the action behind each state.
The behaviour is written to `choreographies/<name>.ndjson` and the script to
`testkit/src/test/resources/choreographies/<name>.json`. `test_choreography.py` converts every committed behaviour
again and compares, so no script is edited by hand.

A script is three kinds of step:

| Step | Model actions | What it does |
|:--|:--|:--|
| `drive` | `SwapStart(p)`, `Emit(p, e)`, the return of a provider's `initialize()` (`SdkInitOk`) | The test acts: it starts `setProvider`, has a provider emit, or lets a hanging `initialize()` return. |
| `release` | `SdkBind`, `SwapDone`, `SwapTimeout`, `SwapReconcile`, `SdkInitOk`, `SdkShutDownOld`, `Deliver` | The library or the SDK is parked at a probe point, and the step lets it go. It first waits, bounded, until the point is parked. |
| `await` | every action above | The step is over once its next point is parked: the swap at `SwapBind`, `SdkBind` or `GateDown`, an event at the bridge. |

The points in the script's `holds` are held at every visit, so the code takes none of those steps before the script
does. A point not parked within the bound ends the run with the step's index, the points parked then and every point
reached so far. A delivered event has no probe point after its status write, so a short `settle` follows it.

An action the replay cannot take is refused by name, with the reason (`REFUSED` in `choreography.py`): a failing
`initialize()` or registration and the rollbacks that follow one, an orphan's settle, a teardown, and the two actions
the generator never takes. `test_choreography.py` fails when `Generate.tla` gains an action neither table has, or
`trace_labels.py` a label that maps to none.

`ChoreographyReplaySpec` (testkit) runs every committed script, and records its runs for the trace check like the
other suites. A script from a `mutant` names the invariant its schedule broke in the model, which the code must keep
while the holds are in place. A script from `reach` carries the model's last status and installed provider, which the
instance must end in: that is what checks the table against the code.

The committed regression is the pair the model's mutant `no swap gate` and `codemutants.py`'s "bridge events move the
status during a swap" make. `codemutants.py` requires the replay to turn red for that mutant with
`model invariant: NotReadyDuringSwap`: one forced run, where the simulation has to find the schedule. TLC's shortest
counterexample (`no-swap-gate-before-bind`) is an event of the provider being replaced, delivered before the SDK binds
the new one. The code drops that event for a second reason the model does not have, that it is not from the installed
provider, so the schedule passes on the mutated code too. `no-swap-gate` is the shortest counterexample once the new
provider is bound, its own `READY` delivered while the swap still waits, and that one fails on the mutated code.

## What is outside the model

- **A shared instance's scope close.** `ScopeClose` models the owning topology, which tears the API down. An
  instance that shares its API also sets `closed` and drops its bridge when its scope closes, under the swap lock, but
  leaves the API and its providers to the API's owner (`LifecycleTeardownSpec`).
- **A provider that reports a state from inside its own `initialize()`.** The library reads whether `initialize()`
  returned from the SDK's own `PROVIDER_READY`, which a provider can also send, so such a report is taken at its word
  (see `docs/providers.md`, "Replace the provider at runtime"). The model allows only a `STALE` reported that way
  (`EmitStaleWhileStarting`), and holds such a provider to finishing its start: a provider that reports `READY` or
  `STALE` while starting and then fails, or is interrupted, leaves the provider it replaced unshut, and a rollback onto
  it would call `initialize()` again.
- **A queued call against a running one.** The model counts an `initialize()` from the binding that hands it to the
  SDK (`inits`), and does not tell a call the SDK has not started from one that runs. A shutdown that reaches the
  provider before its queued call starts cancels that call, which then fails without reaching the provider: the code
  takes `CallShutdown(p)` and then `SdkInitFail(p)`, both of which the model has (`QueuedCallCancelSpec`,
  `QueuedInitSpec`). A shutdown does not say which registration it is for, so one the SDK decided for an earlier
  registration and runs after a new binding handed the SDK a call cancels that call too; the model, with one
  registration per provider at a time, has no such interleaving.
- **The watcher's two-tick wait.** The orphan watcher acts on an `ERROR` only when it persists across two ticks, which
  gives the SDK's `PROVIDER_READY` time to arrive; the model reads whether `initialize()` returned directly.
- **Time.** A timeout is an action enabled while `initialize()` runs; how long anything takes is not modelled. `SdkInitOk`
  returns from `initialize()` and writes the slot in one step: for the library, "returned but not yet written" is the same
  observation as "still running", with the same timeout and the same recovery by the late `READY`. The bounded waits
  that elapse with the SDK's call still queued are branches (`watcherElapsed`, `rollbackTimeout`), as is a hung
  `shutdown()` returning late (`lateReturn`).
- **Several instances on one API.** The model is one instance, owning its API or sharing it (`owns`), with two of its
  siblings' steps as branches: a sibling's swap off a provider this instance never registered, whose queued shutdown
  it must not bind into (`sibling`), and the owner's retirement and teardown of a non-owner, during its build too
  (`ownerTearDown`, `build`). The registry and the shared-API topology, with their ownership rules, are
  `formal/registry` (`Registry.tla`), a coarser model composed with this one by assumption: this one checks each
  instance's swap protocol, that one who tears the API down, which provider is shut down by whom and how often, and
  one client per domain. Left to it, or to the specs: several APIs on one provider, whose late SDK shutdown the build
  gate refuses (`LateSdkShutdownSpec`); the owner's teardown against builds starting meanwhile (`formal/registry`);
  a registration two slots share, whose shutdown a sibling's swap queues while this instance's failed swap rolls back
  onto it (`SharedRollbackLateShutdownSpec`). `fromAcquireAsync` on a shared API is an instance like any other there;
  its switch is not an SDK registration.
- **The async build's init watchdog.** The async start is in (`InitAsync`); its watchdog is not, and
  `LifecycleInterleavingSpec` covers it. It is the only path that shuts down the installed provider while that
  provider stays bound, so it is also what makes the rollback's refusal of a provider whose `shutdown()` still runs
  reachable (`RollbackDuringHungShutdownSpec`); bringing it in would mean restating `BoundNotShutDown` around a
  registration the watchdog ended.
- **A queued SDK shutdown absorbed by an ended cycle.** `SdkShutDownOldAbsorbed` changes only `oldPending`, and no
  probe point records it: the wrapper's `shutdown()` returns without reaching the provider. Trace validation leaves it
  free and does not require a recorded run to reach it.

## Failures and crashes

### Represented in the model

| Failure | How the model represents it |
|:--|:--|
| `initialize()` throws | `SdkInitFail(p)`: the SDK state becomes `ERROR` and an `ERROR` event is queued; the swap then takes `SwapRollback` or `SwapFailNoRollback` |
| `initialize()` hangs | `inits[p]` stays above 0, and `SwapTimeout` is enabled for as long as it runs, so the timeout fires at every possible point; `TearDown` interrupts every `initialize()` still running |
| `initialize()` hangs, then throws | `SwapTimeout`, then `SdkInitFail`; `OrphanResolved` reads `ERROR` from a provider whose `initialize()` never returned, and shuts the replaced provider down |
| The registration is refused before binding | `SdkBindFail`, then `SwapRollbackUnbound` |
| The rollback's provider fails too | `SwapRollback(ok, r, early)` with `ok = FALSE` and `r` in `{"ERROR", "FATAL"}` |
| The rollback's wait times out | `SwapRollbackTimeout` (`rollbackTimeout`): the restored provider stays installed and initializing, status `Error`, and an owner watches the failed provider against it |
| The orphan watcher's bounded wait for the SDK's shutdown elapses | `OrphanResolvedWaitElapsed` (`watcherElapsed`): the watcher shuts the provider down itself, and the SDK's late call meets the ended cycle (`SdkShutDownOldAbsorbed`) |
| The rollback's registration is refused before it binds, or the previous provider's `shutdown()` still runs after the bounded wait | `SwapRollbackRefused`: the failed provider stays bound and is installed again; the previous provider, bound nowhere, is shut down once by an instance that owns its API |
| A provider reports a failure at runtime | `Emit(p, "ERROR")` or `Emit(p, "FATAL")`; `Fatal` is sticky (`Apply`), and `StatusFollowsSdk` allows for it |
| Events arrive late, in any order, or never | `events` is a set, and nothing forces `Deliver` |
| Shutdown or scope close while work is in flight | Both wait for the swap lock; `TearDown` shuts down the bound provider, the providers whose shutdown the SDK had queued, and the predecessors of the orphans not released |
| A provider's `shutdown()` throws or hangs | `shutBehaviour[p]`, fixed when the provider is registered (`Behaviours`): every shutdown site goes through `CallShutdowns`, which counts the call and records `shutOutcome[p]` as `ok`, `threw` or `timedOut` (the bound elapsed; time is not modelled, so in the same step). Nothing reads the outcome: the library logs a throw and abandons a hang at its bound, as `boundedProviderShutdown` and `boundedApiShutdown` do, so every invariant holds for every mix, `NoRetryAfterFailure` says no failed call is repeated (today `ShutDownAtMostOnce` implies it; it names the policy for the failed case), and `ShutdownEnds` holds under `FairSpec`. A behaviour per registration multiplies the state space, so `Lifecycle.cfg`, `LifecyclePR.cfg` and `Evaluation.cfg` keep `Behaviours = {"ok"}`; `Shutdowns.cfg` (the liveness bounds, about 23 million distinct states, a few minutes) checks every invariant with the full set on every pull request, `Branches.cfg` (the same bounds, providers that return or hang, and the fault branches: about 16 million, a few minutes) checks them with the branches on, `Witness.cfg` uses the liveness bounds too, and `ShutdownsLiveness.cfg` (one swap, providers that return or hang) checks `ShutdownEnds` under `FairSpec` against a hung shutdown, which liveness checking cannot afford on `Liveness.cfg`'s bounds. A `Bound.Foreign` provider, registered with the API outside the instance, is outside this model, which is one instance owning its API; the library shuts one down only when a timed-out swap left it in no slot it can see (`OrphanedProviders`) |
| A provider dies silently: its evaluations fail or hang, and it emits nothing | `Die(p)`, only with `AllowDeath`: the ghost `dead[p]` is set and nothing else changes, and nothing in the library reads it. Represented, and undetectable by design: see "Silent death" below |
| The caller of `setProvider` is interrupted | `CallerInterrupt`, enabled only in the swap phases in `Interruptible`, which is empty: the swap body and the re-read after it run uninterruptibly ([design record](../../docs/design/lifecycle.md), #433, #434), and the mutants that make either interruptible are caught. An interrupt while waiting for the lock changes no state; `shutdown` and the scope close are uninterruptible once they hold it (#435) |

### Left out, and what checks it instead

| Failure | Why it is out | Checked by |
|:--|:--|:--|
| A defect in the library: a bridge handler throws, the SDK's executor dies | The library's own actions are assumed to complete | the property and interleaving suites |
| The process crashes | Nothing is durable, and a restart is a fresh `Init`. `ClosedCleanly` cannot hold when no finalizer runs. | not applicable |
| A provider reports a state from inside `initialize()` and then fails | See "What is outside the model" | `LifecycleInterleavingSpec` |

### Silent death

A provider can stop working without saying so. Its SDK state stays `READY`, and the instance's status follows the SDK,
so it reports `Ready` for a dead provider. The library learns a provider's health only from the SDK's state and events,
and the model's evaluations never feed back into the status. `Die(p)` states the gap in the model instead of leaving it to prose:

- `AllowDeath` gates it. It is `FALSE` in `Lifecycle.cfg`, `Liveness.cfg` and the trace-validation configurations, so
  their state spaces are unchanged.
- A dead provider emits nothing more (`Emit` and `EmitStaleWhileStarting` require `~dead[p]`), or `Die` would only be an
  early `ERROR`. A new registration of it, by a swap's `SdkBind` or a rollback, starts a new `initialize()` and clears
  `dead[p]`.
- `Witness.cfg` sets `AllowDeath = TRUE`. `witness.py` checks it twice: without `SilentDeathUndetected`, every invariant
  must hold while providers may die; with it, TLC must report `SilentDeathUndetected` violated, and nothing else. That
  invariant asserts the instance never reports `Ready`, idle and live, with a dead provider installed. CI runs it on
  every pull request, in about five seconds. If a change makes the state unreachable, because the library learns
  health from evaluations, the check fails and this section must change with it.

What handles a silent death in practice: the evaluation error handling, which returns the default with an error
reason; `CircuitBreakerProvider` in `extras`, which opens on repeated evaluation failures and reports `STALE`; and the
provider fault tests on the real OFREP and Optimizely providers.

### Recovery

The invariants show that nothing wrong happens. `FairSpec` adds what makes things happen, and `Liveness.cfg` checks
that the system recovers under it. The fairness assumptions, in plain words:

- **The library's own steps.** A swap in flight takes its next step. The timeout eventually fires while a new provider's
  `initialize()` runs, which is the code's bounded wait. A started shutdown completes, and a watch that has resolved is
  acted on.
- **The SDK.** It eventually delivers, or drops, every pending event.
- **Providers get no fairness.** An `initialize()` may hang forever, and a provider may never report a state. The one
  exception is the assumption the model already makes: a provider that reported `STALE` from inside `initialize()`
  finishes starting.
- **Users get none either.** Nothing forces a swap, a shutdown or the scope close to start.

| Property | Meaning |
|:--|:--|
| `SwapEnds` | Every swap reaches its outcome and lets go of the lock, even against a provider that never returns. |
| `ShutdownEnds` | A started shutdown completes. |
| `EventsDrain` | The bridge sees, or the SDK drops, every pending event. |
| `StatusCatchesUp` | Once the instance stays idle and live, its status ends up as the SDK's state for the installed provider implies, and stays so. Without it, `StatusFollowsSdk` held vacuously on a behaviour where an event was never delivered. |
| `OrphansSettleOrTearDown` | An orphan whose watch has resolved is settled, unless a teardown settles it first. One watching a provider that never settles keeps its entry until a teardown, which nothing forces. |

`Liveness.cfg` has two providers besides `P0`, two swaps and one provider event. It uses no `SYMMETRY`, since TLC's
liveness checking is unsound under symmetry. It takes about 1.5 minutes on 10 cores (834K distinct states), so the
`Formal model` workflow runs it on every pull request. Three swaps and two events had not finished after more than two
hours, so the bounds stay small. `mutants.py` puts in three progress bugs, and TLC must report
the named property violated:

| Progress bug | Caught by |
|:--|:--|
| A swap waits for a hanging `initialize()` without a timeout | `SwapEnds` |
| Shutdown waits for the orphans to settle | `ShutdownEnds` |
| A resolved orphan is never settled | `OrphansSettleOrTearDown` |

## When the lifecycle code changes

The `Formal model` workflow runs TLC on every pull request that touches the files above or this directory, and the
mutants on `main` and on demand. A pull request that changes a file in `code-paths` without changing this directory
states why in its description, with a line `formal/lifecycle: unaffected because <reason>` (the bare
`formal: unaffected because` also counts here).
