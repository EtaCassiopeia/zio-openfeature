Real coverage: 25/25 (100.0%); 23/25 without event-only actions

Spec: `spec/Registry.tla` after Round 1 of spec validation (`spec/changelog.md`), checked through `spec/Trace.tla` (`RegistryTrace.tla` over `base.tla`). The denominator is its 26 actions less `UserBind`, which has no library code.

Traces: 96 raw runs recorded at `cc27e9c` in `traces/raw/registry/`. 80 come from the suites that already record registry runs (`ProviderOwnershipShutdownSpec`, `FeatureFlagRegistrySpec`, `RegistryFaultSpec`, `BoundDomainSpec`). The other 16 come from `RegistryScenarioTraceSpec` (`harness/src/`): 10 from harness generation and 6 added in Round 1 (the `R1:` tests). The supplied labeler (`formal/registry/trace_labels.py`, unchanged) runs under Round 1's extension (`harness/trace_labels_ext.py`). Together they convert 90 runs into `traces/<run>.labels.ndjson` and mark 6 as not modelled (listed below). `spec/Trace.tla` with `spec/Trace.cfg` validates each labels file in its own TLC run (`harness/validate_traces.py`, results in `harness/validation/`).

Verdicts on the 90 fresh runs:
- 79 are accepted.
- 11 stop on one of the two finding invariants. These are the defect runs of D-1, D-2 and D-3 (Bug-Relevant Paths).
- None is rejected.

Each of the 11 is then validated again under `spec/TraceAccept.cfg`, which is `Trace.cfg` without the two finding invariants. All 11 are accepted to their last label (`harness/validation/accept/`), so every step those runs took is a behaviour of the model.

The 28 supplied accept fixtures (`formal/registry/traces/accept/`) are accepted too. They were recorded at an earlier commit, so they are listed but not counted. Self-test: all 29 supplied reject fixtures are rejected (`harness/validation/selftest/`).

The counts come from `harness/coverage.py` over `harness/validation/*.json` and the labels files (table in `harness/validation/coverage.txt`). `bash harness/run.sh` reruns everything, and `SKIP_RECORD=1` skips the sbt step.

What "compared" means here. The supplied check is label-driven, and acceptance is existential (`RegistryTrace.tla`). Each label enables only its action. The action's parameters are read from the code's own record and constrain what the action writes:

- `domain` gives `domainOf'`.
- `provider` gives `bound'[d]`, `builtOn'` and `prior'`.
- `own` gives `owner'`.
- `shut` is the run's failure, rollback, release and timeout decisions (`Agrees`). On `BuildTimeout`, `shut` says whether the decided shutdown ran. `decided` is the watchdog's decision (`FailDecided`), checked against `LibraryShuts` (`TimeoutDecided`).
- `defer` (on `Complete`, `SwapDone`, `SwapFail` and `InitSettle`) says the outcome returned before the SDK's thread shut down the provider it replaced. That shutdown is then `queued'` until the `SdkShutOld` step taken at it.
- `explicit` on `OwnerClose` is the owner's own `shutdown()` with its scope still open (`stale'`).
- `recorded` is a timed-out swap's orphan record (`OrphanDecided`).
- `ok` gives `InitSettle`'s outcome.
- The owner at `OwnerClose`.
- `End` checks every provider's shutdown count against the model's `total`, with `late` for shutdowns after the API's own.

Other written fields are not read from the code. They are listed under Unobservable Fields, or below it as validation gaps.

Some events are recorded by the test, not by a probe point. The guidance adds no instrumentation to main code. Four Round 1 events have no probe point there, so `scenario-r1-refused` records them with `RegistryRecording.environment`, from what the real call returned or from the registry's own state:
- `Lookup`: the second `getClient("d1")` returned the same client instance.
- `BuildRefused`: `getClient("d2")` failed.
- `Evicted`: the registry's map no longer holds d2's promise, read through `FeatureFlagRegistryLive.replayView`.
- `SwapRefused`: `setProvider("d3", x)` failed.

In each case the library code the action models ran in that call. A label the labeler places without such a record is marked `inferred` and covers nothing. This applies to `Evict` at a retry's `RegistryInsert` in the other runs.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|--------|--------|------------------------|-----------------------|
| Lookup | event only | `traces/scenario-r1-refused-1f3d4ae7.labels.ndjson`. The memoized `getClient` path (`memoizedClient`, `FeatureFlagRegistry.scala:212`) returns d1's client again; the test records `Lookup` after checking `again eq c1`. A stutter (`UNCHANGED vars`): it writes no field. 1 accepted fresh run | |
| Check | covered | Every build. A registry build records `RegistryInsert`, then `BuildBind`. The label is taken at `BuildBind` with its `domain` (`domainOf'`), because the semaphore is held from the lookup to the insert (trace-map.md). For a refused build it is taken at the `BuildRefused` record. 79 accepted fresh runs | |
| Create | covered | `BuildBind` after `ProviderRegistration.bind`, with `provider`, `domain` and `owns` (`bound'`, `builtOn'`, `owner'`). Sync shared-API builds (`SharedApiFixtures.syncBuild`) and registry builds (`buildAsync`). 79 accepted fresh runs | |
| CreateRefused | covered | `traces/scenario-r1-refused-1f3d4ae7.labels.ndjson`. d1's swap to `y` is in flight (`y.initialize()` gated), so `x` is a provider a swap in flight moves off and no other slot holds. d2's registry build of `x` is refused, and `getClient("d2")` fails. The test records `BuildRefused(d2, x)`, and the labeler takes `Check` and `CreateRefused` from it. The model leaves `bound`, `registered` and the shutdown counts unchanged, and `End` agrees. 1 accepted fresh run | |
| Complete | covered | `RegistryComplete` (registry builds). A sync build's success is placed before the instance's first step that needs it open (trace-map.md). `defer` comes from where the SDK thread's shutdown of the provider the retry replaced falls. 66 accepted fresh runs | |
| BuildFail | covered | `ScopeClose` of a registry build whose wait for readiness failed. Either the provider's `initialize()` throws at its real call site (the scenarios' `flaky` providers, FeatureFlagRegistrySpec, RegistryFaultSpec) or the registry's `awaitReady` runs out. 10 accepted fresh runs | |
| BuildTimeout | covered | `traces/scenario-r1-build-timeout-dbf11e5b.labels.ndjson` and `-31d6d0c1`. A registry build's provider `q` is still in `initialize()` at the init deadline (TestClock). The async build's watchdog marks the failure and decides (`FailedRegistration`, `FailDecided`, `decided` checked). The failed build's release closes its child scope, which can interrupt the watchdog before the decided shutdown, so `shut` is the observed outcome. The race gives two recordings, both kept: in `-dbf11e5b` the watchdog shut `q` down; in `-31d6d0c1` the shutdown was lost and the registry's close shut `q` down. `q`'s call settles later (`InitSettle`). Also in `scenario-s1d-release`, a retry (VIOLATION). 2 accepted fresh runs | |
| Evict | covered | `traces/scenario-r1-refused-1f3d4ae7.labels.ndjson`. After d2's refused build, `runBuild`'s typed-failure branch (`lock.withPermit(remove *> promise.fail(err))`) has removed d2's promise; the test reads the map (`replayView`) and records `Evicted(d2)`. Elsewhere `Evict` stays inferred at the domain's next `RegistryInsert` and counts for nothing. 1 accepted fresh run | |
| ReleaseReplaced | covered | A retry with another provider that fails too. `FailedRegistration`/`FailDecided` of the previous attempt's provider under its tag, with `shut` checked against the model (`ReleaseDecided`). `traces/registry-feb365ae.labels.ndjson`; also `scenario-s1d-release` (VIOLATION). 1 accepted fresh run | |
| SwapStart | covered | `SdkBind` in a swap, with the `SwapStart` point's provider (`bound'[d]`, `prior'`). Through `FeatureFlagsLive.setProvider` and `FeatureFlagRegistry.setProvider`. 25 accepted fresh runs | |
| SwapRefused | event only | `traces/scenario-r1-refused-1f3d4ae7.labels.ndjson`. d3's swap to `x`, which d1's swap in flight is moving off, is refused by `runSwap`'s claim check (`swappedOffByAnother`) before the `SwapStart` point, and `setProvider("d3", x)` fails; the test records `SwapRefused(d3, x)`. `UNCHANGED vars`: it writes no field. 1 accepted fresh run | |
| SwapDone | covered | `ApplySignal(SwapSucceeded)`, with `defer`. 5 accepted fresh runs (`scenario-r1-refused`, `scenario-s5-share-refused`, ownership and registry runs) | |
| SwapOldShut | covered | `ProviderShutDown` of a swap's old provider before its outcome, while a sibling holds the swap's provider. 1 accepted fresh run: `traces/ownership-b41f4615.labels.ndjson` | |
| SwapFailMark | covered | The first `FailedRegistration` in a swap: the incoming `initialize()` throws at its real call site. 6 accepted fresh runs | |
| SwapFail | covered | The `SwapDone` point after a mark, with the rollback's `shut` decision checked (`SwapDecided`) and `defer`. 6 accepted fresh runs | |
| SwapTimeout | covered | The `SwapTimeout` point, with `recorded` (an `OrphanRecorded` follows) checked against ownership (`OrphanDecided`). Real init timeouts in ProviderOwnershipShutdownSpec. 15 accepted fresh runs | |
| InitSettle | covered | `InitOutcome` (provider, `ok`) of a timed-out swap's or build's provider, recorded by the wrapper on the SDK's thread, with `defer`. 16 accepted fresh runs | |
| SdkShutOld | covered | `ProviderShutDown` on an `openfeature-provider-thread-*` caller of a provider an outcome left queued (`defer` 1). 2 accepted fresh runs: `traces/registry-b3030a2a.labels.ndjson` and `traces/scenario-s5-share-refused-f3efb4a8.labels.ndjson`; also the D-2 runs (VIOLATION) | |
| UserBind | excluded | Taken in 16 accepted runs (the test's own `api.setProvider`, recorded by `RegistryRecording.environment`) | The user's API call: behaviour of the environment, not library code |
| FailMark | covered | `FailedRegistration` outside a swap: the async build's watchdog (`escalateInitTimeout`, `FeatureFlagsLive.scala:606`) or a failed registration. 17 accepted fresh runs | |
| FailDecide | covered | `FailDecided` with `shut` checked (`Agrees`, `LibraryShuts`). 17 accepted fresh runs | |
| CloseInstance | covered | `ShutdownDone`/`ScopeClose` of a non-owner. 50 accepted fresh runs | |
| OwnerClose | covered | `ShutdownStart`/`ScopeClose` of the owner, with `owner = Step.instance` and `explicit` checked. Its `RetireSiblings` and the retirements after it are part of the step. 20 accepted fresh runs | |
| RegistryClose | covered | `ApiShutdown`, the registry's finalizer (`retireAll`, `boundedApiShutdown`, `releaseLeftBehind`). 32 accepted fresh runs | |
| ApiReuse | covered | `traces/scenario-r1-reuse-e41f13a9.labels.ndjson`. Owner A shuts down explicitly, and B is built on the same API with `owns = true`: a `BuildBind` of a new tag after an explicit `OwnerClose`. A `UserBind` on the closed API takes the same step. Also the D-3 runs (VIOLATION). 1 accepted fresh run | |
| StaleClose | covered | The scope close (`ScopeClose`, `FeatureFlagsFactories.scala:66-84`) of an owner that shut down explicitly. `traces/scenario-r1-reuse-e41f13a9.labels.ndjson` (B's scope closed first, so A's close has nothing left to tear down), `ownership-ab69598c` and `ownership-dc74bd8a` (no reuse). Also the D-3 runs (VIOLATION). 3 accepted fresh runs | |

## Unobservable Fields

| Field | Why it has no code counterpart |
|-------|--------------------------------|
| `swaps` | Bound on the number of swaps (MaxSwaps): model-only |
| `everBound` | History of providers ever bound, read only by `UserBind`'s guard |
| `by` | Audit of who ran a provider's last shutdown, read only by invariants |
| `swappedOff`, `abandoned` | Ghosts (declared as such in Registry.tla), read only by guards and invariants |
| `staleTore` | Ghost (Round 1): a stale owner's close tore down an API in use again. Read only by `StaleCloseSparesReusedApi` |
| `rebound`, `sdkHits` | base.tla's history variables for `QueuedShutdownSparesRebound` |
| `i`, `total`, `absorbed` | Trace-module bookkeeping: the cursor, the shutdown counts compared at `End`, and absorbed failures |

The following fields are observable, but no label compares them field by field. They are the remaining validation gaps, not a coverage claim:

- `registered` (which providers have a live SDK state manager), `replaced` (whose `shutDownOld` the SDK holds) and `viaRetry` (which of those a registry retry replaced). The SDK's identity-keyed managers are not recorded. The library keeps no record of a retry's replacement either, so `viaRetry` has no record to read.
- `queued`. It is set through `defer` and cleared at the `SdkShutOld` step. Both are taken from the order of the outcome and the SDK thread's `ProviderShutDown`, but the set itself is not compared.
- `stale`. It is set through `explicit` and consumed by `StaleClose`, but the set is not compared.
- `lock` (the registry's semaphore), `phase` (an instance's checking, building or evicted state), `failedOn`, `deciding`. These are implied by label order only.
- `pending`, `orphans`, `leftBehind`. These are compared only through decisions (`recorded`, `shut`, `decided`) and `InitSettle`'s outcome. The probe's `OrphanRecorded`, `OrphanResolved` and `LeaveBehind` records are read by the labeler but not compared to the sets.
- `shuts`. Compared as totals at `End`. A queued shutdown is also located at its `SdkShutOld` step. Any other shutdown in the wrong registration with the right count is accepted.
- A provider the user bound directly. It is not wrapped, so no probe records its `initialize()` or `shutdown()`. `scenario-r1-stale-user-provider` reads the provider's own counter.
- A client's status (`StatusWritten`) and the SDK slot each domain reads (`api.getProvider`). Neither is in the model. The scenario tests print both.

## Bug-Relevant Paths

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|------------------------|-------------------------------------|----------------|
| S1a / D-1 (a build of another domain) | `traces/scenario-s1a-build-7ac42434.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 10 labels, at the retry's `Complete(i2)` | |
| S1a' / D-1 (`defaultClient`) | `traces/scenario-s1a-default-14876488.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 10 labels | |
| S1b / D-1 (a sibling's swap) | `traces/scenario-s1b-swap-b6696cdf.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 12 labels | |
| S1c / D-1 (a failed swap's rollback) | `traces/scenario-s1c-rollback-c75eb729.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 17 labels. This is the brief's realistic order (`p` fails, is initialized again by d1's retry, and is shared by d2) | |
| S1d / D-1 (the retry times out, the release shuts `p`, `p` is bound again) | `traces/scenario-s1d-release-8f65882f.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 12 labels. This was a false negative at harness generation (labelled `FailMark`/`FailDecide`). Round 1 labels the watchdog's path as `BuildTimeout` with the call pending until `InitSettle`. The model now follows a retry after a timeout (`viaRetry`), and the SDK's late shutdown of `p` while d2 serves it is caught | |
| S2 / D-2 (registry build in the window) | `traces/scenario-s2-registry-5894f228.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 9 labels. Rejected at harness generation, when the model ran `shutDownOld` inside `SwapDone`. Round 1 queues it (`defer`, `SdkShutOld`) | |
| S2 / D-2 (shared API, a sibling's swap in the window) | `traces/scenario-s2-shared-7c81d0fb.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 12 labels | |
| D-2 (the same instance swaps back; MC.cfg run 1) | `traces/scenario-r1-swap-back-6a858a26.labels.ndjson`: VIOLATION of `QueuedShutdownSparesRebound` after 8 labels. The code initializes `x` again, and the SDK shuts it down while slot `a` serves it (`Ready`) | |
| D-2 (a rollback onto the queued provider; MC.cfg run 5) | No run. The model's paths need either a third provider whose `initialize()` fails after the rebind, or a reused registration that fails. `ProviderRegistration.settle` (`fromReused`) rules out the second | The swap-back and the build rebind runs above already show the defect. The rollback variant is confirmed in the model only (`MC_hunt_deferred_rebind.cfg`, bfs2) |
| S3 / D-3 (stale owner, later non-owner) | `traces/scenario-s3-stale-owner-f3e72502.labels.ndjson`: VIOLATION of `StaleCloseSparesReusedApi` after 9 labels. Rejected at harness generation, when the model never reopened an API. Round 1 adds `OwnerClose(explicit)`, `ApiReuse` and `StaleClose` | |
| S3 / D-3 (the later instance owns the API) | `traces/scenario-s3-stale-owner-owns-0fcbbb7a.labels.ndjson`: VIOLATION of `StaleCloseSparesReusedApi` after 9 labels | |
| D-3 (the user's own provider; MC.cfg run 4) | `traces/scenario-r1-stale-user-provider-c2a4285a.labels.ndjson`: VIOLATION of `StaleCloseSparesReusedApi` after 7 labels. The test prints `users.shutdowns` 0 before A's scope closes and 1 after, and slot `u` `NOT_READY` | |
| S4 (non-owner paths) | Accepted ownership runs, for example `traces/ownership-9b8ce8aa.labels.ndjson` and `traces/ownership-cc1d5087.labels.ndjson`. Each is a non-owner's timed-out swap: `SwapTimeout` with `recorded = 0`, its old wrapper left behind for the owner. Also the `CloseInstance` and `FailDecide` runs counted above | |
| S5 (guards): `CreateRefused`, `SwapRefused`, `BuildTimeout`, `Lookup` | `scenario-r1-refused` and `scenario-r1-build-timeout` (Actions above): ACCEPTED | |
| S5 (guards), SwapTimeout `SlotsOf(p) = {d}` | `traces/scenario-s5-share-refused-f3efb4a8.labels.ndjson`: ACCEPTED. A sibling builds the provider a swap is replacing while that call runs. The code refuses it (`StillInitializing`, `refuseSharingAcrossReplacement`, `ProviderRegistration.scala:418`). The model's `CreateRefused` covers only the refusals of a provider a swap in flight moves off, and of a `pending` one, so this refusal leaves no label | |
| S5 (guards), the S1 gap in `Create`, `SwapStart` and the rollback | The S1a, a', b and c rows | |
| MC.cfg (Round 1: holds once the five D-2/D-3 properties are off) | Every accepted fresh run is a behaviour of the model under `Trace.cfg`'s invariants, and the 11 defect runs under `TraceAccept.cfg` | |
| S6 (observations) | | Design questions, not trigger paths: `releaseReplacedFailure` with another domain's failed slot, and unbound named domains. No run drives them on purpose |

Repeatability: at harness generation, a second full recording gave the same verdict for each of the 10 scenario runs, at the same label. In Round 1, `scenario-r1-build-timeout` has two outcomes (the race in its `BuildTimeout` row), and both recordings are kept. Each other Round 1 test keeps one recording. An earlier recording of `scenario-r1-reuse` had the same probe points. The earlier recording of `scenario-r1-refused` was replaced because the test did not yet record `Lookup` and `Evicted`.

What the scenario runs show. Each test asserts only that it reached its trigger path and prints what it observed (sbt log, `[scenario-...]` lines):

- S1a, a', b, c: `p`'s first `initialize()` fails, and d1 is evicted. d1's retry with `q` binds while `q.initialize()` is held. `p` is then bound again under a new state manager (`p.inits = 2`, or 3 in S1c), by d2's build, `defaultClient`, d2's swap or d1's rollback. When `q` returns, the SDK's queued `shutDownOld` shuts `p` down (`p.shutdowns` 0, then 1). The slot keeps serving `p`, and the client reports `Ready`.
- S1d: the retry with `q` times out through the async build's watchdog (TestClock). The watchdog shuts `q` down while its `initialize()` keeps running, and the registry releases `p` (1 shutdown). d2's build binds `p` again (a new wrapper cycle, `p.inits = 2`). When `q`'s `initialize()` returns, the SDK's queued `shutDownOld` shuts `p` down a second time while d2 serves it and reports `Ready`.
- S2 (registry and shared API): the incoming provider's `getMetadata()` parks inside the SDK's READY write, so the swap returns before `shutDownOld`. A registry build (or the sibling's swap) then binds `x` again and is not refused (`x.inits = 2`). After the release, `x` is shut down while d2 (or B) serves it and reports `Ready`.
- R1 swap back: as in S2, but the instance that swapped `x` out swaps back to it. Its own claim never refuses it (`swappedOffByAnother(..., except)`), and the claim was released when the swap returned. `x` is initialized again and then shut down while `a` serves it (`Ready`).
- S3: owner A shuts down explicitly. B is built on the same API while A's scope is open. When A's scope closes, B goes from `Ready` to `NotReady`, and its provider is shut down. This happens whether or not B owns the API.
- R1 stale user provider: as in S3, with the user's own `api.setProviderAndWait("u", users)` in place of B. A's scope close shuts `users` down (0, then 1), and slot `u` is `NOT_READY`.
- R1 reuse: B owns the reused API, and its scope closes before A's. B is `Ready`, and A's later close has nothing of B's left to shut down (accepted).
- R1 refused: d2's build and d3's swap onto `x`, which d1's swap in flight moves off, both fail. d2's promise is evicted, and `x` is shut down once, by the SDK after d1's swap.
- R1 build timeout: the build fails at the deadline. `q.shutdowns` is 1 in both recordings: by the watchdog in one, and by the registry's close in the other.
- S5: the sibling's build is refused with `StillInitializing`, and the swap succeeds. `y` is initialized once.

Not modelled by the labeler (no labels file; `harness/validation/conversion.tsv`):
- `ownership-0698cdb8`: a retry of a failed registration.
- `ownership-2fabb3b3`, `ownership-95c97bb1` and `ownership-e0b19ec7`: a provider the user bound under a domain no instance is on.
- `ownership-b021b0eb`: two shared-API layers on one domain, by design per the guidance.
- `ownership-e8ee25ac`: the user bound a provider the library had bound as its wrapper.

Round 1's extension leaves these classifications as the supplied labeler makes them.
