# Instrumentation Spec: registry and shared-API topologies (`base.tla`, `Trace.tla`)

This document adapts the supplied `trace-map.md` (`formal/registry/trace-map.md` at `cc27e9c`, unchanged) to Specular's
format. The instrumentation already exists in the code. Every probe point below is emitted by the main code at
`cc27e9c`, and the test-side recorder writes it. **No new instrumentation is needed, or allowed** (guidance
constraint: reuse `LifecycleProbe`, `TraceProbe` and `RegistryRecording`, and add nothing to main code). Paths are
relative to `core/src/main/scala/zio/openfeature/`.

## 1. Trace Event Schema

A run's trace passes through two layers. Only the second is what `Trace.tla` reads.

### 1.1 Probe records (what a run writes)

One NDJSON file per run. `TraceProbe` writes it when a test runs with `ZOF_TRACE=1 ZOF_TRACE_DIR=<dir>`, through
`RegistryRecording` (test side). Every instance on the API records into one sequence.

| Field | Meaning |
|---|---|
| `seq` | position in the run's one sequence (the recorder serializes all instances) |
| `point` | the `LifecycleProbe.Point` name (Sec. 2) |
| `instance` | the recording instance's tag (`TraceProbe.forInstance`): a registry client is `domain:<name>`, and the registry itself records `ApiShutdown` untagged. A provider's wrapper records with the probe of the instance that wrapped it first |
| `arg` | the point's single argument, as a string (for example `InitOutcome`'s `ok`) |
| `provider`, `providerInstance` | the provider's name and identity, for points about a provider |
| `domain`, `owns`, `async` | `BuildBind`'s binding: the slot, whether the instance owns the API, and whether the build is async |

Points are recorded right after the step's effect, with one exception. A failure's mark and its decision's read of
the siblings (`FailedRegistration`, `FailDecided`) are recorded together with their effect as one step
(`LifecycleProbe.step`, run under the recorder's one lock). So a mark and a sibling's read of it are recorded in the
order they happened.

### 1.2 Labels (what `Trace.tla` reads)

`trace_labels.py` (adopted unchanged) turns a run's probe records into model action labels, one JSON object per line.
Since spec validation Round 1 (`changelog.md`) the labels come from `harness/trace_labels_ext.py`: a copy of the
supplied labeler, which stays byte-identical in `formal/registry/`, that reads the same points for the actions
Round 1 added or labelled (its docstring lists each rule). `trace_to_labels.py` and `harness/convert.py` write them,
keeping the run's constants on every label:

```
python3 -I spec/trace_to_labels.py <run.ndjson> <run.labels.ndjson>   # exit 2: a run the model does not cover (Sec. 3.4)
cd spec && JSON=<run.labels.ndjson> java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC -workers 1 -config Trace.cfg Trace.tla
```

| Field | On labels | Spec use |
|---|---|---|
| `action` | all | the `Registry` action the label enables (`Next1`), or `End` |
| `instance` | per-instance actions | `i<n>`: each registry build attempt, and each layer, is its own model instance |
| `domain` | `Check`, `UserBind`, `Lookup` | `default` or `d<n>` |
| `provider` | `Create`, `CreateRefused`, `SwapStart`, `SwapRefused`, `InitSettle`, `SdkShutOld`, `UserBind` | `p<n>` |
| `own` | `Create` | the build owns the API (`BuildBind.owns`) |
| `ok` | `InitSettle` | the timed-out swap's `initialize()` returned (`InitOutcome`) |
| `shut` | `FailDecide`, `SwapFail`, `ReleaseReplaced`, `BuildTimeout` | the library's decision (1: shut down, 0: left, -1: none recorded), checked against the model's (`Agrees`). On `BuildTimeout`, what came of the watchdog's decision: 1 when the provider's next `ProviderShutDown` is on a library thread (Round 1) |
| `decided` | `BuildTimeout` | the watchdog's decision (`FailDecided`), checked against `LibraryShuts` (`TimeoutDecided`, Round 1) |
| `defer` | `Complete`, `SwapDone`, `SwapFail`, `InitSettle` | the outcome returned before the SDK's task ran `shutDownOld` of the provider it replaced, held by no slot: that shutdown is `queued` until `SdkShutOld` (Round 1) |
| `explicit` | `OwnerClose` | the owner's own `shutdown()`, its scope still open: the owner is `stale` (Round 1) |
| `inferred` | `Evict` | the labeler placed it with no record of the eviction; covers nothing (`harness/coverage.py`) |
| `recorded` | `SwapTimeout` | the timed-out swap recorded its old provider as an orphan, checked against the model's owner (`OrphanDecided`) |
| `shuts`, `late` | `End` | each provider's `shutdown()` calls in the run, and those that landed after the API's own shutdown; checked against `total` (`Ended`); -1 for a provider the user registered |
| `constants` | all | `instances`, `providers`, `domains`, `swaps`: the per-trace bounds, which `Trace.cfg` substitutes through `TrInstances`, `TrDomains`, `TrProviders` and `TrSwaps` |

### 1.3 State validation

The supplied method takes no state snapshot. What a run can observe is the library's decisions and the outcome, and
`RegistryTrace.tla` checks exactly those after each step:

- a failure's, a rollback's or a release's `shut` against `LibraryShuts` or `SwapFail`'s rule, for a registration that
  has not ended;
- a timed-out swap's `recorded` against `owner = i`;
- the run's owner against the model's at `OwnerClose`;
- each provider's `shutdown()` count against `total`, over all its registrations, at `End`.

`Trace.cfg` adds every supplied invariant, `QueuedShutdownSparesRebound` and (Round 1) `StaleCloseSparesReusedApi` on
each reached state. A recorded run that reproduces S1, S2 or S3 is therefore reported as that invariant's violation, not
as an accepted trace. `TraceAccept.cfg` is `Trace.cfg` without those two invariants: each such run must be accepted
there to its end, so the model takes the whole run and only the promise fails (`harness/run.sh`, step 4).

## 2. Action-to-Code Mapping

`FFF` is `internal/FeatureFlagsFactories.scala`, `FFL` is `FeatureFlagsLive.scala` and `FFR` is
`FeatureFlagRegistry.scala`. "Probe" is the point the code emits, and the line that emits it. "Label rule" says how
`trace_labels.py` derives the label; its docstring has the exact rules.

| Spec action | Code | Probe (emitting line) | Trigger | Label rule, fields |
|---|---|---|---|---|
| `Lookup(i, d)` | `FFR.memoizedClient` (`:199`), promise found | none; the test records `Lookup` (`RegistryRecording.environment`) once `getClient` returned the client it got before | at the call's return | `instance` (one of its own, absent throughout), `domain`; event only (Round 1) |
| `Check(i, d)` | `FFR.memoizedClient`, promise inserted under the lock | `RegistryInsert(domain)` (`FFR:217`), bookkeeping only | after insert | taken at the binding (`BuildBind`) with `instance`, `domain`; for a shared-API layer, at its build |
| `Create(i, p, own)` | `FFF.build` (`registerThenAwait`) and `FFF.buildAsync` (`ProviderRegistration.bind`, `FFF:487`); the registry's `buildClient` (`FFR:270-321`) builds async | `BuildBind(provider, domain, owns, async)` (`FFF:296`, `FFF:488`) | after the binding | `instance`, `provider`, `own` |
| `CreateRefused(i, p)` | `refuseUnheld` (StillInitializing) or `refuseSwappedOff` (ShutdownQueued) before binding | none (no `BuildBind`); the test records `BuildRefused` with the provider when the call fails with `ShutdownQueued` | at the call's return | `Check` and `CreateRefused`: `instance`, `domain`, `provider` (Round 1) |
| `Complete(i, defer)` | `FFR.runBuild`, `promise.succeed`; an async build outside a registry returns once bound; a sync build once its wait returns. The SDK's `shutDownOld` of a provider a retry replaced | `RegistryComplete(domain)` (`FFR:256`); `BuildBind` with `async`; for a sync build, none: taken before its first step that needs it open. The replaced provider's `ProviderShutDown` (`ManagedProvider.scala:245`, an SDK thread) is counted into `End` | after `promise.succeed` | `instance` |
| `BuildFail(i)` | `FFR.buildClient`: `awaitReady` failed, `releaseReplacedFailure` ran, `lastFailed.put`, the child scope closes (`FFR:312-318`) | the client's `ScopeClose` (`FFF:78`) while its build runs, or the domain's next `RegistryInsert` | none | `instance` |
| `Evict(i)` | `runBuild`'s typed-failure branch, `lock.withPermit(remove *> promise.fail(err))` | none; the test records `Evicted` when the registry's map (`replayView`) no longer holds a refused build's promise. Otherwise taken at the domain's next `RegistryInsert`, or after a refused build | at the call's return | `instance`; `inferred` without the record |
| `BuildTimeout(i, shut)` | a registry build whose provider is still initializing at the init timeout: the async build's watchdog (`escalateInitTimeout`, `FFL:606`) marks and decides; the failed build's release closes its scope, which may interrupt the watchdog before the decided shutdown | `Watchdog`, then `FailedRegistration` and `FailDecided` of the build's own provider before its `InitOutcome`; the provider's next `ProviderShutDown` (Round 1) | marked and decided as one step each | `instance`, `decided`, `shut` |
| `ReleaseReplaced(i)` | `FFR.releaseReplacedFailure` (`:334-345`) via the previous failed client's `shutDownFailedBuild` / `shutDownFailedRegistration` | `FailedRegistration` (`FFL:590`) and `FailDecided(provider, shut)` (`FFL:566`), under the domain's tag, naming the previous attempt's provider | marked and decided as one recorded step each | `instance`, `shut` |
| `SwapStart(i, p)` | `FFL.runSwap` (`:769`), registration returned; `FFR.setProvider` on a domain's client | `SwapStart(provider)` (`FFL:790`), `SdkBind` (`FFL:816`) | after the binding | `instance`, `provider` |
| `SwapRefused(i, p)` | `runSwap`'s claim check: ShutdownQueued | none (refused before `SwapStart`); the test records `SwapRefused` with the provider when the call fails with `ShutdownQueued` | at the call's return | `instance` (the open one on that domain), `provider`; event only (Round 1) |
| `SwapDone(i, defer)` | `runSwap`'s success outcome; the SDK's `shutDownOld` of the replaced provider | `ApplySignal(SwapSucceeded)`, then `SwapDone` (`FFL:907`); the shutdown counted into `End` | after the outcome | `instance` |
| `SwapOldShut(i)` | the SDK's `shutDownOld` of the swap's old provider, run at once because a sibling's `initialize()` of the new provider is under way | `ProviderShutDown` of the old provider before the swap's outcome, while a sibling holds the new one | on the SDK thread | `instance` |
| `SwapFailMark(i)` | `runSwap`'s failure branch, `failedRegistration` set | `FailedRegistration(provider)` (`FFL:590`), the first in the swap | marked as one step | `instance` |
| `SwapFail(i, defer)` | `rollBack`, then `decideFailedSwap`, or `cleanupUnboundFailedProvider` | `SwapRollback` (`FFL:313`, `:865`), `FailedRegistration`, `FailDecided(provider, shut)`, `SwapDone` | decided as one step | `instance`, `shut` |
| `SwapTimeout(i)` | `runSwap`'s timeout branch (`FFL:830`); `recordOrphan` (`FFL:1013`): an orphan for an owner, `leaveBehind` for a non-owner | `SwapTimeout` (`FFL:830`), `OrphanRecorded` (`FFL:1026`), `SwapDone` | after the branch | `instance`, `recorded` |
| `InitSettle(p, ok, defer)` | the timed-out swap's provider's `initialize()` returns or throws; the SDK's `shutDownOld`, or `OrphanedProviders.settle` | `InitOutcome(provider, ok)` (`ManagedProvider.scala:295`, `:313`); `OrphanResolved` (`OrphanedProviders.scala:116`), `OrphanDropped` (`:154`) | on the SDK thread | `provider`, `ok` |
| `SdkShutOld(q)` (Round 1) | the SDK's `shutDownOld` task, run after the outcome that queued it returned: it shuts `q` down when its registration is no longer the one the task was keyed by | `ProviderShutDown` of a provider a `defer` outcome queued (`ManagedProvider.scala:245`, an SDK thread) | on the SDK thread | `provider` |
| `UserBind(d, p)` | the test's own `api.setProvider` | `UserBind`, written by the test (`RegistryRecording.environment`) | test side | `domain`, `provider` |
| `FailMark(i)` | `shutDownFailedRegistration` (`FFL:552`), `failedRegistration` set: a failed build, or the init watchdog (`escalateInitTimeout`) | `FailedRegistration(provider)` (`FFL:590`) | marked as one step | `instance` |
| `FailDecide(i)` | the rest of `shutDownFailedRegistration`: `Bound.Foreign`, `ApiInstances.heldByAnother`, or the shutdown | `FailDecided(provider, shut)` (`FFL:566`) | decided as one step | `instance`, `shut` |
| `CloseInstance(i)` | a non-owner's `shutdown` (`teardown(false)`, `FFL:1128`) or scope close (`FFF.scopeFinalizer`) | `ShutdownStart` (`FFL:1138`), `ShutdownDone` (`FFL:1159`), `ScopeClose` (`FFF:78`) | after the teardown | `instance` |
| `OwnerClose(explicit)` | the owner's `shutdown` (`FFL:1119-1121`) or scope close (`FFF:66-84`): `retireSiblings`, the API's shutdown, `OrphanedProviders.resolveAll`, `releaseLeftBehind` | `RetireSiblings` (`FFL:1120`, `FFF:75`), then the owner's `ShutdownStart` or `ScopeClose`; the others' teardowns in between are their retirement | after the retirements | `instance` (the owner, checked); `explicit` at `ShutdownStart` |
| `ApiReuse` (Round 1) | `OpenFeatureAPI.shutdown()` resets the API; a layer is built on it again, or the user binds a provider on it | a `BuildBind` of a new tag, or a `UserBind`, after an explicit `OwnerClose` | at that binding | none |
| `StaleClose(i)` (Round 1) | the stale owner's scope close: `FFF.scopeFinalizer` runs `retireSiblings` and the API's shutdown again (no check that `shutdown` already ran) | the stale owner's `RetireSiblings` and `ScopeClose` (`FFF:66-84`); the retired instances' teardowns in between | after the retirements | `instance` |
| `RegistryClose` | the registry's layer finalizer (`FFR:107-110`): `retireAll`, the API's shutdown, `releaseLeftBehind` | `ApiShutdown` (`FFR:109`), at the end of the run (open clients first get `UnretiredSibling`) | at the finalizer | none |
| `End` (RegistryTrace) | the run's end | each provider's `ProviderShutDown` (`ManagedProvider.scala:245`), counted | after the run | `shuts`, `late` |

### Spec actions with no code counterpart

- `UserBind`: the test's environment, not the library.

*Round 1.* `Lookup`, `CreateRefused`, `SwapRefused` and `Evict` are now labelled from what a test reads at the call's
return (rows above), and `BuildTimeout` from the watchdog's points. The list below is how Phase 2.5 left them.

*Corrected in Phase 2.5 (harness/trace-coverage.md).* This list first also named `Lookup`, `BuildTimeout`, `Evict`,
`CreateRefused` and `SwapRefused`. Each of them has a code counterpart: the table above names it. What each lacks is a
recorded event or a label:

- `Lookup` is a stutter with no point.
- `Evict` has no point and is inferred at the next `RegistryInsert`.
- `CreateRefused` and `SwapRefused` record nothing that names their provider or cause.
- `BuildTimeout` is labelled `FailMark`/`FailDecide` or `BuildFail`.

So all five stay in the coverage denominator, as not covered, with the reasons given there. Only `UserBind` is outside
it.

### Model-only variables (not in any event; out of any post-state comparison)

- `Registry.tla` ghosts: `shuts`, `by`, `everBound`, `failedOn`, `deciding`, `prior`, `swappedOff`, `builtOn`,
  `replaced`, `pending`, `orphans`, `leftBehind`, `abandoned`. Each is derived along the labels. `shuts` is compared
  only through `total` at `End`.
  *Phase 2.5 note.* Of these, only `by`, `everBound`, `swappedOff`, `abandoned` (and `swaps`) are model-only. The rest
  have code counterparts that no label compares field by field: `failedOn`/`deciding` (a marked failure),
  `prior`/`builtOn` (a swap's and a build's provider), `replaced` (the SDK's queued `shutDownOld`), `pending` (an
  `initialize()` still running), `orphans` (`OrphanedProviders`), `leftBehind` (`ApiInstances.leaveBehind`), and
  `shuts` (`ProviderShutDown`). harness/trace-coverage.md lists them as validation gaps, not as unobservable.
- Round 1's variables. `staleTore` is a history flag read only by `StaleCloseSparesReusedApi`, model-only. The other
  three have code counterparts that no label compares field by field (validation gaps, harness/trace-coverage.md):
  - `queued` is the SDK's `shutDownOld` tasks still to run.
  - `viaRetry` is a provider whose `shutDownOld` waits on a registry retry's call.
  - `stale` is an owner whose scope finalizer will run the teardown again.
- `base.tla` history variables: `rebound` and `sdkHits`. `Trace.tla` updates them per label (`TrObserve`: `Bind` on
  `Create`, `SwapStart` and `SwapFail`; `SdkRuns` on `Complete` and on `InitSettle` with `ok`; `SdkShot` on
  `SdkShutOld`; `Kept` otherwise). The code has nothing that observes them. Their effect shows only as a
  `ProviderShutDown` that a run counts into `End`.
- `RegistryTrace.tla`'s `total` and `absorbed`.

## 3. Special Considerations

1. **Threads.** Library fibers, the SDK's executor (`initializeProvider`, `shutDownOld`) and provider threads
   interleave. The recorder serializes points under one lock, so `seq` is a total order consistent with each thread's
   program order. The SDK's own steps (a replaced provider's shutdown) are folded into the library's actions and
   counted into `End`.
2. **Supplement scenarios in runs.** S1 shows in a run as follows:
   - a build or swap of `P` (`BuildBind` or `SwapStart` naming `P`) after a retry's `BuildBind` of `Q` on the domain
     that held `P`, and before `Q`'s `RegistryComplete`;
   - then `P`'s `ProviderShutDown` on an SDK thread while that build's or swap's slot holds `P`.

   `Trace.tla` accepts the steps (they are `Registry` behaviours) and reports `QueuedShutdownSparesRebound` violated
   at the retry's `Complete`. An S1 run has to gate `Q`'s `initialize()` (for example the gated providers of
   `SharedApiFixtures`), so that the third binding lands inside the window. It drives timeouts with scripted init
   deadlines or `TestClock`, not sleeps (guidance).
3. **Round 1 scenarios in runs.**
   - S2 (D-2): the incoming provider's `getMetadata()` parks inside the SDK's READY write (`StallOnReadyWrite`), so
     the swap returns before `shutDownOld`. A binding of the old provider (a build, a sibling's swap, the instance's
     own swap back) then lands in the window. Its `ProviderShutDown` on the SDK thread is `SdkShutOld` while a slot
     holds it, reported as `QueuedShutdownSparesRebound` violated.
   - S3 (D-3): the owner's `shutdown()` (`ShutdownStart`) and then its scope's `ScopeClose`, with a layer, or the
     user's provider, bound on the API in between, reported as `StaleCloseSparesReusedApi` violated. A provider the
     user registered itself has no probe: its shutdown shows in no record, and `End` does not count it (-1).
   - A registry build's init deadline: the watchdog's decided shutdown may be cut off by the failed build's release
     (`BuildTimeout`'s `shut` 0 with `decided` 1); the API's close then shuts the provider down.
4. **Late SDK work.** A replaced provider's shutdown may land after the API's own shutdown. The run counts it under
   `late`, and `Ended` allows it. That shutdown racing a close is by design (`SdkLateShutdownCanarySpec`). The
   supplied replay waits for the SDK's executor (`drainSdk`) before a close.
5. **Runs the model does not cover** (`trace_labels.py` returns a reason, and `trace_to_labels.py` exits 2; see
   `trace-map.md` "Runs the model does not cover"):
   - a timed-out swap to a user's provider;
   - a second timed-out swap off a waiting provider;
   - a registry retry after a failure under its build;
   - a decision interrupted by the registry's close;
   - a user's retry of a failed registration;
   - two shared-API layers on one domain;
   - user bindings under domains no instance is on;
   - the user binding a library wrapper;
   - an owner's failed build;
   - a superseded swap.
6. **Acceptance.** Acceptance is existential (Sec. 1.2): `POSTCONDITION TraceMatched` over TLC registers, with one
   worker. Phase 2 checked it against every supplied fixture: all 28 in `traces/accept` were accepted and all 31 in
   `traces/reject` were rejected, matching `validate.py`.
