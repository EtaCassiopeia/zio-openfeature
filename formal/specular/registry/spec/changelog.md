# Spec Validation Changelog

Phase 0 (2026-12-08): every input exists (`base.tla`/`base.cfg`, `MC.tla`/`MC.cfg`, `Trace.tla`/`Trace.cfg`, the three
`MC_hunt_retry_rebind_*.cfg`, `instrumentation-spec.md`, `harness/INSTRUMENTATION.md`, `harness/trace-coverage.md`,
112 labels files in `traces/` and 29 reject fixtures in `traces/selftest/reject/`). `Trace.cfg` checks `TraceMatched`
as a `POSTCONDITION`, not under `PROPERTIES`: `TraceMatched` reads TLC registers that only the last state of a matching
behaviour sets, so as a temporal property it is false in the initial state. The postcondition has the meaning the
workflow asks for: a trace whose labels no behaviour consumes in full fails with "Postcondition TraceMatched ... is
false" (the reject fixtures and `trace-fixtures/reject-provider-shut-down-twice.labels.ndjson` confirm it). It is
kept as it is.

## Round 1 - Trace Validation

Baseline (`run_trace_validation_parallel`, `Trace.tla` + `Trace.cfg`, 112 labels files): 104 accepted, 8 not.
- 4 stop on `QueuedShutdownSparesRebound` (S1a, S1a', S1b, S1c: Code Defect traces, D-1).
- 4 rejected at `End` or `AfterClose` (S2 x2, S3 x2: abstraction gaps, D-2 and D-3).
- `scenario-s1d-release` is accepted, but for the wrong reason (a false negative): the harness labels the retry's
  init timeout as a failure, and the model clears the queued shutdown of the released provider.
- [fix] SwapDone, Complete, SwapFail, InitSettle, SdkShutOld: the model ran the SDK's `shutDownOld` inside the outcome
  that triggers it. In the code the swap (or build, or rollback) returns once the SDK has written READY, and the SDK's
  task runs `shutDownOld` later, on its own thread. Each of these actions now takes `defer`, which puts the providers
  it would shut into `queued`. The new `SdkShutOld(q)` is that late task: it shuts `q` down if its registration is
  still the one the task was keyed by, whatever slot holds `q` now. `ApiShuts` includes `queued`, and the API's
  shutdown clears it. `UserBind` leaves out a provider in `queued`: that is the user's own binding, outside what the
  library promises. (Trace: scenario-s2-registry-5894f228.labels.ndjson, scenario-s2-shared-7c81d0fb.labels.ndjson)
- [fix] OwnerClose, ApiReuse, StaleClose: the model never reopened an API after `OwnerClose`. In the code,
  `OpenFeatureAPI.shutdown()` resets the API for reuse, and an owner shut down explicitly runs its scope finalizer
  again when its scope closes (`FeatureFlagsFactories.scopeFinalizer` does not check whether it already ran).
  - `OwnerClose(explicit)` marks the owner `stale`.
  - `ApiReuse` reopens the API; the instances of the earlier API become `gone` and hold no domain.
  - `StaleClose(i)` is the stale owner's scope close: it retires every instance, and if the API is open it shuts it
    down again. `staleTore` records when that close hits an open API that serves anything.
  (Trace: scenario-s3-stale-owner-f3e72502.labels.ndjson, scenario-s3-stale-owner-owns-0fcbbb7a.labels.ndjson)
- [fix] BuildTimeout, Create, ReleaseReplaced, BuildFail: `BuildTimeout` excluded a registry retry with another
  provider (`~\E q : replaced[q] = p`), but the code's watchdog times such a retry out too. The rule is dropped.
  - `viaRetry` holds the providers a retry replaced whose SDK shutdown waits on the retry's call. A provider in it is
    not refused by the library, which has no record of the wait (`TrackedWait` covers only the tracked ones).
  - `ReleaseReplaced` releases only a provider left behind, whatever the retry's phase. It keeps the queued shutdown
    while that call still runs.
  - `Create`'s retry branch reads every earlier instance on the domain as `evicted` or `gone`.
  The run whose labels hid the defect, the baseline's false negative, is now a `QueuedShutdownSparesRebound`
  violation. (Trace: scenario-s1d-release-8f65882f.labels.ndjson)
- [fix-harness] all labels: the supplied `trace_labels.py` stays byte-identical in `formal/registry/`.
  `harness/trace_labels_ext.py` is a copy that reads the same probe points for the labels above. `convert.py` and
  `spec/trace_to_labels.py` use it. `RegistryTrace.tla` gains a disjunct per new label, and `Trace.tla` maps
  `SdkShutOld` to base.tla's history update.
  - `SwapDone`/`Complete` carry `defer` when the old provider, held by no slot, is not shut down by the outcome.
  - A later `ProviderShutDown` of that provider is `SdkShutOld`.
  - An owner's `ShutdownStart` is `OwnerClose(explicit)`; the stale owner's `ScopeClose` is `StaleClose`; a binding
    after an explicit close is `ApiReuse`.
  - A registry build's watchdog failure with its `initialize()` still running is `BuildTimeout`.
  - The test's records of what it read at a call's return become `Check` + `CreateRefused`, `Evict`, `SwapRefused`
    and `Lookup`: a refused build (`BuildRefused`), the registry's map without the refused build's promise
    (`Evicted`), a refused swap (`SwapRefused`), and the memoized client returned (`Lookup`).
  - An `Evict` the labeler places with no record carries `inferred`, and covers nothing.
  (Trace: all labels files)
- [fix-harness] BuildTimeout: `shut` was the watchdog's decision (`FailDecided`). In the second recording of the
  timeout scenario, the failed build's release closed its scope first and interrupted the watchdog: the decided
  shutdown never ran, and the API's close shut `q` down on the SDK's thread. The label now carries the decision as
  `decided`, checked against `LibraryShuts` as before, and as `shut` what the run shows: 1 when the provider's next
  `ProviderShutDown` is on a library thread. The model already takes `BuildTimeout(i, FALSE)` ("the wait for readiness
  runs out first"). (Trace: scenario-r1-build-timeout-dbf11e5b.labels.ndjson [shut],
  scenario-r1-build-timeout-31d6d0c1.labels.ndjson [lost])
- [fix-harness] ApiReuse: the labeler dropped a user's `api.setProvider` made after an owner's explicit shutdown (only a
  library build marked the reuse). The stale owner's close of the reused API was therefore accepted: a false negative.
  A `UserBind` on the closed API now marks the reuse too. (Trace:
  scenario-r1-stale-user-provider-c2a4285a.labels.ndjson)
- [fix-harness] validation:
  - `harness/validate_traces.py` takes the config from `TRACE_CFG`.
  - `spec/TraceAccept.cfg` is `Trace.cfg` without the two invariants the defect runs break.
  - `harness/run.sh` step 4 checks every violating run again under `TraceAccept.cfg`, where each must be accepted to
    its end, so the model takes the whole run and only the invariant fails.
  - The self-test reject fixture `supplied-reject-instance-binds-after-the-owner-closed` is now read as a reuse of the
    API (`ApiReuse`). It is still rejected, at `UnretiredSibling`: the stale owner's close does not retire the
    instance built on the reused API.
- [fix-harness] coverage: three new scenarios in `harness/src/RegistryScenarioTraceSpec.scala`, recorded at cc27e9c,
  cover what no run took:
  - `scenario-r1-refused`: a build and a swap refused with `ShutdownQueued`, the refused promise's eviction, and a
    memoized lookup.
  - `scenario-r1-build-timeout`: a registry build's init deadline, `TestClock`.
  - `scenario-r1-reuse`: an API reused after the owner's explicit shutdown, whose new owner closes first.
  `harness/coverage.py` counts Round 1's actions, the `event only` actions (`Lookup`, `SwapRefused`), and ignores
  inferred labels. Real coverage: 25/25.
- [bug] Complete: a registry retry's late `initialize()` lets the SDK shut down the provider it replaced, while
  another domain serves it again under a new registration (D-1, #1088; S1a, S1a', S1b, S1c). `QueuedShutdownSparesRebound`
  is violated in each run. Fixed on main after the checked-out commit by a566340 (#1092). (Trace:
  scenario-s1a-build-7ac42434.labels.ndjson, scenario-s1a-default-14876488.labels.ndjson,
  scenario-s1b-swap-b6696cdf.labels.ndjson, scenario-s1c-rollback-c75eb729.labels.ndjson)
- [bug] InitSettle: the same through a retry that timed out (D-1, S1d). The release shuts the replaced provider down,
  a build binds it again, and the retry's late `initialize()` shuts it down a second time while d2 serves it. (Trace:
  scenario-s1d-release-8f65882f.labels.ndjson)
- [bug] SdkShutOld: a swap returns before the SDK runs its `shutDownOld`, and the claim on the provider it moved off is
  released. A registry build, or a sibling's swap, binds that provider again under a new registration, and the SDK's
  late task shuts it down while that slot serves it (D-2, #1099). (Trace: scenario-s2-registry-5894f228.labels.ndjson,
  scenario-s2-shared-7c81d0fb.labels.ndjson)
- [bug] StaleClose: an owner shut down explicitly tears the reused API down again when its scope closes. It retires
  instance B, built on the API afterwards, and shuts B's provider down, whether or not B owns the API (D-3, new).
  Invariant `StaleCloseSparesReusedApi` added. (Trace: scenario-s3-stale-owner-f3e72502.labels.ndjson,
  scenario-s3-stale-owner-owns-0fcbbb7a.labels.ndjson)

Result of the round's trace validation (`bash harness/run.sh` with `SKIP_RECORD=1`; `harness/validation/`):
- 118 labels files: 107 accepted and 11 stopped on an invariant. Those 11 are the defect runs above plus the two
  runs below. Under `TraceAccept.cfg` all 11 are accepted to their end.
- All 29 reject fixtures are rejected.
- Real coverage is 25/25, or 23/25 without event-only actions.

## Round 1 - Model Checking

`MC.cfg` with `StaleCloseSparesReusedApi` added (also to `base.cfg`). Each run: `start_background.sh`, `-t 30 -w auto
-m 7G -M 5G`, output in `spec/output/MC_r1_run<N>.out`, counterexamples in `spec/output/counterexamples/`. After each
Case C, the next run disables that property and keeps the rest (`MC_r1_cont.cfg`, which lists them).
- [bug] SwapStart: `SwapNeverBindsQueuedUnheld` at depth 7 (run 1), D-2 by a swap back. An instance swaps p1 to p2,
  and the swap returns before the SDK runs `shutDownOld` of p1. The same instance swaps back to p1, which no slot
  holds, and gets a new registration. The claim never refuses its own instance (`swappedOffByAnother(..., except)`),
  and was released when the swap returned. Confirmed in the code: x is initialized again and shut down by the SDK
  while slot `a` serves it, `Ready`. (Trace: scenario-r1-swap-back-6a858a26.labels.ndjson, `QueuedShutdownSparesRebound`
  after 8 labels)
- [bug] Create: `BuildNeverBindsQueuedUnheld` at depth 9 (run 2), D-2's build path, as in scenario-s2-registry.
- [bug] SdkShutOld: `QueuedShutdownSparesRebound` at depth 8 (run 3), run 1's swap back followed by the SDK's late
  `shutDownOld`. This is the user-visible consequence of D-2.
- [bug] StaleClose: `StaleCloseSparesReusedApi` at depth 8 (run 4). D-3 with the user's own provider: after the owner's
  explicit shutdown the user binds a provider on the API, and the owner's scope close shuts it down. Confirmed in the
  code: `users.shutdowns` goes from 0 to 1 at A's scope close, and slot `u` is `NOT_READY`. (Trace:
  scenario-r1-stale-user-provider-c2a4285a.labels.ndjson, `StaleCloseSparesReusedApi` after 7 labels)
- [bug] SwapFail: `RollbackNeverBindsQueuedUnheld` at depth 12 (run 5), downstream of run 2's D-2 build rebind
  (step 8). That instance then swaps to p2 and rolls back to p1. With two providers, the swap's failure needs p2's
  `initialize()` to fail while the default slot holds p2 READY. The code cannot do that: a reused registration settles
  without failing (`ProviderRegistration.settle`, `fromReused`). This is the readiness abstraction the supplied README
  documents ("a failure on a provider already ready"). The same rollback is reachable with a third provider whose own
  `initialize()` fails, which `MC_hunt_deferred_rebind.cfg` checks. Classified with D-2, no spec change.
- Run 6 (`MC_r1_cont.cfg`, the five properties above off): exhaustive, 2,115,874 states generated, 673,682 distinct,
  depth 22, no violation. Every other invariant and property holds.

No spec change in this round's model checking: converged (Phase 3).

`harness/trace-coverage.md` was rewritten for this spec: real coverage 25/25, or 23/25 without event-only actions.
`brief-coverage.md` and `harness/INSTRUMENTATION.md` were brought up to date.

## Bug Hunting

New hunt configs for the Round 1 scenarios, with constraints in `MC.tla`:
- `MC_hunt_deferred_rebind.cfg`: S2, D-2 (`HuntDeferred`).
- `MC_hunt_stale_owner.cfg`: S3, D-3 (`HuntStale`).
- `MC_hunt_retry_timeout.cfg`: S1d, D-1 (`HuntRetryTimeout`).

The constraints of the three S1 hunts now include `S1Only`, which keeps them off D-2 and D-3. Every hunt checks
`StaleCloseSparesReusedApi`. Each `MC_hunt_*_cont.cfg` reruns its hunt with the property already violated turned off.
BFS runs with a 30-minute budget, output in `spec/output/hunt_<name>_bfs<N>.out`. Every final run exhausted its state
space, so none needed a simulation follow-up.

- Hunt constraints, no spec change:
  - `HuntStale` now has `RetryOnNamedDomain` and the rebind filters. Its bfs2 had retried on the default slot, which a
    registry never does.
  - The bind action properties are off where a constraint filters the binding, because TLC checks an action property
    on a step the constraint excludes (stale bfs3).
  - `RebindAfterRetryTimeout` replaced `NoRetryComplete`, because TLC checks invariants on a successor state the
    constraint excludes (retry-timeout bfs1).
- [bug] Create, SwapStart, SwapFail: `QueuedShutdownSparesRebound` in each S1 hunt, D-1. Build hunt at depth 10, swap
  hunt at depth 12, rollback hunt at depth 14, retry-timeout hunt at depth 11 (S1d, through `BuildTimeout`). The
  `_cont` reruns are exhaustive with no other violation:
  - build: 1,951,586 states generated, depth 18;
  - swap: 41,617,754, depth 23;
  - rollback: 41,241,410, depth 23;
  - retry timeout: 1,932,338, depth 18.
- [bug] SwapStart, SwapFail: `SwapNeverBindsQueuedUnheld` at depth 7 and `RollbackNeverBindsQueuedUnheld` at depth 12,
  in the deferred hunt, D-2. The rollback here binds back after a third provider's `initialize()` fails, so it does
  not lean on the readiness abstraction as `MC.cfg`'s run 5 did. `_cont` is exhaustive with no other violation:
  9,329,235 states generated, depth 23.
- [bug] StaleClose: `StaleCloseSparesReusedApi` at depth 8 in the stale-owner hunt, D-3 with the user's provider
  (`hunt_stale_owner_bfs5.out`, the final cfg). `_cont` is exhaustive with no other violation: 16,142,399 states
  generated, depth 25.

## Result

Converged in 1 round. Round 1's trace validation changed the spec, and its model checking needed no spec change.

Bug hunting: 3 bugs found, each also shown by a real run at `cc27e9c`:
- D-1: #1088, fixed upstream by `a566340` (#1092), the commit after `cc27e9c`.
- D-2: #1099, open.
- D-3: new.

See `bug-report.md` and `findings.json`.
