# Instrumentation Spec: zio-openfeature provider lifecycle (BYOM)

This spec maps the code's existing lifecycle probe points to the trace labels and model actions that `Trace.tla`
checks. It is the input to the harness phase (Phase 2.5).

All `file:line` references are relative to `source/`. `FFL` is
`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala`, and `X` stands for
`core/src/main/scala/zio/openfeature/internal/X.scala`.

## 1. Principle: no new main-code instrumentation

The target already records every lifecycle step a test run passes. The guidance forbids new main-code
instrumentation, so the harness reuses what exists:

| Piece | Where | What it does |
|---|---|---|
| `LifecycleProbe` | `LifecycleProbe.scala` (main) | Named points (`LifecycleProbe.Point`) at each step of the swap, the bridge, the watcher, `ManagedProvider`'s `initialize()`/`shutdown()`, shutdown and the scope close. Production uses `LifecycleProbe.none`. |
| `TraceProbe` | `core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala` | A recording probe. Each point becomes one ndjson line `{"seq", "point", "arg", "providerInstance", "provider", "watchInstance", "watch", "caller"}`. It is gated by `ZOF_TRACE=1` and writes to `ZOF_TRACE_DIR`, by default `target/traces` (`TraceProbe.scala:134-138`). |
| `TraceRecording.recorded(name)` | `core/src/test/scala/zio/openfeature/testkit/TraceRecording.scala` | Runs one scenario in its own scope and writes `<name>-<id>.ndjson`. The body builds **one** instance through `FeatureFlagsFactories` with `probe = TraceRecording.probe(trace)` and calls `begin` once the instance is built. |
| `trace_labels.py` | `formal/lifecycle/trace_labels.py` (supplied, unchanged) | Turns a run's points into the model's action labels. Its docstring (lines 1-87) is the authoritative mapping for the supplied labels. |

New scenarios go in testkit specs, built through `FeatureFlagsFactories.build` / `buildAsync`. Both take `probe` and
`initDeadline` (`FeatureFlagsFactories:212-228, 418-433`).

## 2. Pipeline

```
test run (ZOF_TRACE=1)  ->  <run>.ndjson            raw probe points, one file per run
                        ->  <run>.labels.ndjson     trace_labels.labels(read(run)) + the supplement's fields (Sec. 4)
                        ->  Trace.tla / Trace.cfg   JSON=<run>.labels.ndjson
```

Recording an existing suite, from the repository root:

```sh
ZOF_TRACE=1 ZOF_TRACE_DIR=$PWD/formal/specular/lifecycle/out/traces/raw sbt "testkit/testOnly zio.openfeature.testkit.LifecycleInterleavingSpec zio.openfeature.testkit.ChoreographyReplaySpec"
```

The other suites that record are `LifecycleModelSpec`, `LifecycleFaultSpec`, `OrphanedProviderSpec`,
`ProviderNameSpec`, and `ConcurrentSimulationSpec` in the simulation module (`formal/lifecycle/README.md:301-316`).

Validating one labels file, from `formal/specular/lifecycle/spec/`, with the TLC jars in the current directory:

```sh
JSON=/abs/path/run.labels.ndjson java -XX:+UseParallelGC -DTLA-Library=../../../lifecycle -cp tla2tools.jar:CommunityModules-deps.jar \
  tlc2.TLC -workers 1 -config Trace.cfg Trace.tla
```

The Specular trace-validation tool runs the same command, with `env JSON=<trace>` and one worker.

## 3. Probe point -> label -> model action

### 3.1 Supplied mapping (unchanged)

`trace_labels.py` produces these labels. `Trace.tla` enables each one only as the trace's next label (`TrLib`).

| Probe point(s) | Label | `Trace.tla` action |
|---|---|---|
| `SwapStart(provider)` (after `AwaitSdkShutDown`, if any) | `SwapStart` (names `provider`) | see 3.2 |
| `SdkBind` | `SdkBind` | `Kept(SdkBind)` |
| `ApplySignal(SwapSucceeded(_))` | `SwapDone` (`state`) | `Kept(SwapDone)` |
| `SwapTimeout` | `SwapTimeout` | `Kept(SwapTimeout)` |
| `SwapReconcile` | `SwapReconcile` (`status`, `dropped`) | `Kept(SwapReconcile)` |
| `SwapRollback` | `SwapRollback` (`ok`, `state`), or `SwapRollbackUnbound` (no `SdkBind`; `seenBefore`) | `Kept(SwapRollback(ok, r, early))`, `Kept(SwapRollbackUnbound)` |
| `RollbackRefused` after `SwapRollback` | `SwapRollbackRefused` | `Kept(SwapRollbackRefused)` |
| `OrphanRecorded` with no timeout or rollback in the swap; `ApplySignal(SwapFailed)` with no other outcome | `SwapFailNoRollback` | `Kept(SwapFailNoRollback)` |
| `DeliverEvent` (outside a swap; or after `GateDown`) | `Deliver` (`event`, `status`) | `Kept(DeliverToBridge(ev))` |
| `OrphanDropped` (the claim `OrphanResolved` is no step) | `OrphanResolved` (`provider`, `watch`) | see 3.2 |
| `InitOutcome(provider, ok)` | `InitOutcome` (a record) | pins `SdkInitOk` / `SdkInitFail` (`owed`) |
| `ProviderShutDown` on the SDK's executor, outside a teardown | `ShutDownOld` (a record) | pins the reaching `SdkShutDownOld` (`called`) |
| `ShutdownStart`, `ShutdownDone`, `ScopeClose` | themselves (`shuts`, `threw`, `returned`) | `Kept(ShutdownStart)`, `ExtShutdownDone`, `ExtScopeClose` |

Not steps: `StatusWritten` (read as `status`), `GateDown`, the `SwapDone` point, `LateReady`, `SwapSkipped`,
`AwaitSdkShutDown` (the wait behind `SwapStart`'s guard), `InitEntering`/`InitEntered`/`InitReturned` (SDK steps,
left free), and `Watchdog` (not modelled). Runs that use something the model does not cover get `None`.

### 3.2 Supplement: new labels, fields and actions

| Probe evidence | Label / field | `Trace.tla` action | Scenario |
|---|---|---|---|
| `SwapStart(p)` with no pending SDK shutdown of `p`, or none still running | `SwapStart` | `Kept(SwapStart(p) /\ ~running[p])` | baseline |
| `SwapStart(p)` while `p`'s cycle was already shut down by the library and the SDK's shutdown is still queued (no `AwaitSdkShutDown`: `released`, `LifecycleState:363-371`) | `SwapStart` | `SwapStartReleased(p)` (the model chooses it; no field) | 3 (D-2) |
| `AwaitSdkShutDown`, then `SwapStart(p)`, with **no** `ProviderShutDown` of `p`'s instance on the SDK's executor between them (the wait elapsed, `FFL:960-975`) | `SwapStart` with `"admit": "elapsed"` | `SwapStartAdmitElapsed(p)` | 1 (D-1) |
| `SwapRollback`, `RollbackBind`, then `OrphanRecorded` in the same swap (owner). A non-owner shows the swap's `SwapReconcile` with no `InitOutcome` of the restored provider since `RollbackBind`. `trace_labels.py:270-271` returns `None` for these runs. | `SwapRollbackTimeout`, replacing that swap's `SwapRollback` label; the swap's `OrphanRecorded` yields no label | `SwapRollbackTimeout` | 3 |
| Between an entry's `OrphanResolved` claim and its `OrphanDropped`, a `ProviderShutDown` of `previous` on the library's thread, although the watched provider's `InitOutcome` was `ok = true` (the watcher's wait elapsed, `OrphanedProviders:123-136`) | `OrphanResolved` with `"selfShut": true` | `Kept(OrphanResolvedWaitElapsed(o))` (or the plain one) | 3 (D-2) |
| An SDK shutdown absorbed by a cycle already shut down: **no record** (the wrapper records a cycle's first call only, `ManagedProvider:232-233`) | none | `SdkShutDownOldAbsorbed(p)`, free before `SwapStart`, `SwapRefused`, `OrphanResolved`, `ShutdownDone`, `ScopeClose` and `SiblingOwnerTearDown` | 1, 3 |
| The test's record of a `setProvider` it saw refused: `SwapRefusedStillShuttingDown(p)` or `SwapRefusedClosed(p)` (`TraceProbe.environment`, after the call returned) | `SwapRefused` with `provider` and `"refusal"` | no step; checked: `AdmitGuards(p) /\ running[p]` (StillShuttingDown) or `shutDown \/ closed` (Closed) | 2, 4 |
| `ShutdownReturned(call, ok)` outside a teardown, for a call (its `ProviderShutDown`, outside a teardown) that a StillShuttingDown refusal of the same provider waited on | `ShutdownReturnsLate` with `provider` | `ShutdownReturnsLate(p)`; in a run without such a label, free before a `SwapStart` label | 2 |

Fields absent from a label (an older conversion) take their defaults: `admit` is `""` and `selfShut` is `FALSE`
(`Trace.tla` `Field`). The supplied labels therefore validate exactly as before.

### 3.3 Supplement (Phase 3): several instances on one API, projected

A run of several instances on one API (`TraceProbe.forInstance`, lines tagged `instance`) is converted for the instance
whose build binds the Begin line's provider (`trace_labels_ext.project`). Kept: that instance's lines, the test's
(untagged), and the wrapper lines of the providers it registered (a wrapper records with the probe of the instance that
first wrapped it): an `InitOutcome` when the provider's latest registration is this instance's, every `ProviderShutDown`
and its `ShutdownReturned`. A sibling's own lines are dropped, except:

| Sibling evidence | Label | `Trace.tla` action | Scenario |
|---|---|---|---|
| The sibling's swap off `x` succeeded (its `ApplySignal(SwapSucceeded)`, then its `SwapDone` point), `x` not registered by this instance yet but later, and not the provider it binds | `SiblingMovesOff` with `provider` | `SiblingMovesOff(x)`; checked `sibPending'[x]` | 4 (D-3) |
| The SDK's executor's `ProviderShutDown` of such an `x` | `SdkShutDownSibling` with `provider` | `SdkShutDownSibling(x)`; checked `~sibPending'[x]`, `shuts'[x] = shuts[x] + 1` | 4 (D-3) |
| The API's owner's `RetireSiblings` while this instance is live; this instance's `ShutdownStart`..`ShutdownDone` and its providers' shutdowns until the owner's API teardown ends (the first line of this instance or the test after the owner's close) | `SiblingOwnerTearDown` with the last status written, `shuts`, `threw`, `returned` | `SiblingOwnerTearDown`; checked `WroteStatus`, `shutDown'`, `TornDownPost(TRUE)` | 4 (owner's teardown) |

A pre-Begin `ProviderShutDown` marker keeps `trace_labels.py`'s `recorded` flag when the projection keeps none.

### 3.4 Supplement (Phase 3): evaluations

The test's `EvaluationProbe` (`FeatureFlagsFactories.build` `evaluationProbe`, no main-code change) records the
evaluations it numbers through `TraceProbe.environment`, the slot and readings in the `domain` field:

| Record (`domain`) | Read at | Label | Checked |
|---|---|---|---|
| `EvalRead` (`eval=k gen=g`) | `StatusGate`, after `gated` read the generation; `g` from `lifecycleSnapshot.generation` | `EvalRead` | `evals'[k].phase = "read"`, `evals'[k].gen0 = g` |
| `EvalCallForked` (`eval=k`, `provider`) | `CallForked`, past the status check; `provider` is `sdkBound` | `EvalCheck` (`checked`), then `EvalCall` | the phase; `evals'[k].by` is `provider` |
| `EvalRechecked` (`eval=k swap=b`, `provider`) | `GateRechecked`; `provider` is `lifecycleSnapshot.installed`, `b` whether a swap is in flight | none (read by the next) | |
| `EvalAnswered` / `EvalFailed` (`eval=k`) | the call's return to the test | `EvalReturn` (`returned` / `refused`) after an `EvalCallForked`, else `EvalCheck` (`refused`) | the phase; for `returned`, `instRet` and `swapRet` against `EvalRechecked` |

An instance without hooks skips the hook pipeline, so `AfterHooks` and `ErrorHooks` are never reached; the outcome is
recorded when the call returns. The scenario's providers always answer, so a failure after `CallForked` is the
re-check's refusal. `Trace.cfg` takes `MaxEvals` from the labels (`TrEvals`).

**The converter is Phase 2.5's job; this phase only specifies it.** It should be a wrapper module, for example
`trace_labels_ext.py` in the harness directory, that leaves `trace_labels.py` unchanged:
1. Pre-pass over the records. Find rollback-timeout swaps, remove their `OrphanRecorded` record, and mark their
   `SwapRollback`.
2. Call `trace_labels.labels(records)`.
3. Post-pass over the labels, in label order:
   - rename the marked swap's `SwapRollback` label to `SwapRollbackTimeout`;
   - set `admit` and `selfShut` from the record windows described in the table above.

Check it against `trace-fixtures/supplement/`: each file there is a hand-written labels file for one new path, with a
rejected twin. It must produce the same labels from the recordings of the scenarios in Sec. 6.

## 4. Variables: validated, pinned, or model-only

| Variable | Status in trace validation |
|---|---|
| `status`, `installed`, `lock`, `gate`, `swap`, `pending`, `orphans`, `bound`, `shutDown`, `closed` | Library state. The labels' fields are checked against them (Sec. 5). |
| `sdk`, `inits`, `ran`, `events`, `emitted` | The SDK's state. Pinned by `InitOutcome` records when the run records them (`PinInits`), otherwise free. |
| `oldPending`, `shuts`, `shutOutcome`, `shutBehaviour` | The SDK's queued shutdowns and the calls that reached a provider. `ShutDownOld` records pin the reaching calls (`PinShuts`). Teardown labels bound the counts (`TornDownPost`). |
| `running` | `ManagedProvider.shutDownRunning`. Checked where the run reads it: `SwapRefused` (StillShuttingDown: `running[p]`) and `ShutdownReturnsLate` (`~running'[p]`). Elsewhere a hang shows only as a `ProviderShutDown` with no `ShutdownReturned`. `Behaviours` gains `"hangs"` from a teardown label's counts or a `SwapRefused` / `ShutdownReturnsLate` label (`TrBehaviours`). |
| `sibPending` | A sibling's queued SDK shutdown of a provider this instance registers later: checked at `SiblingMovesOff` and `SdkShutDownSibling` in a projected two-instance run (Sec. 3.3), otherwise at its initial value. |
| `apiTornBy` | Model-only (ghost), read only by `OnlyOwnerTearsDown` and `RetiredBeforeTearDown`. |
| `faults` | `MC.tla` only. |
| `owns` | Fixed by the first label's `owner` (`TInit`). |
| `evals` | The evaluations a run records (Sec. 3.4), one slot each; `MaxEvals` from the labels. |
| `prevOf`, `twoInits`, `dead`, `swaps` | Model bookkeeping; `AllowDeath = FALSE`. |

## 5. Validated fields (`ValidatePostState`)

Every library step (`TrLib`) conjoins `ValidatePostState`, which checks what the run recorded against the state the
model's step produces:

| Label | Checked |
|---|---|
| `SwapStart` | `installed'` is the named provider; `status' = "NotReady"` |
| `SdkBind` | `bound' = swap.new`; `sdk'[swap.new] = "NOT_READY"` |
| `SwapDone` | `swap'.settled = state`; `status' = StatusOf(state)` |
| `SwapTimeout` | `status' = "Error"`; `pending' = swap.new` |
| `SwapFailNoRollback`, `SwapRollbackRefused` | `status' = "Error"` (and, for the refusal, `installed' = swap.new`) |
| `SwapRollback` | `installed' = bound' = swap.prev`; `ok => sdk'[swap.prev] = state` |
| `SwapRollbackTimeout` | `installed' = bound' = pending' = swap.prev`; `status' = "Error"`; `inits'[swap.prev] > 0` |
| `SwapRollbackUnbound` | `installed' = swap.prev` |
| `SwapReconcile` | the recorded `status`, if any (`WroteStatus`); `lock' = "free"`; `~gate'` |
| `Deliver` | the recorded `status`, if any (`WroteStatus`) |
| `OrphanResolved` | exactly one entry leaves `orphans` (and the entry's `provider` and `watch` match) |
| `ShutdownStart` | `status' = "ShuttingDown"`; `lock' = "shutdown"` |
| `ShutdownDone`, `ScopeClose` | the teardown's calls (`shuts'` raised) are no more than `shuts`, and no more of each behaviour than `threw` / `returned` |
| `ShutdownReturnsLate` | `~running'[p]` |
| `SiblingMovesOff`, `SdkShutDownSibling` | `sibPending'[x]`; `~sibPending'[x]` and `shuts'[x] = shuts[x] + 1` |
| `SiblingOwnerTearDown` | the recorded `status` (`WroteStatus`); `shutDown'`; the teardown's counts (`TornDownPost(TRUE)`) |
| `EvalRead`, `EvalCheck`, `EvalCall`, `EvalReturn` | Sec. 3.4 |
| `SwapRefused` (a check, no step) | `AdmitGuards(p) /\ running[p]`, or `shutDown \/ closed` |

## 6. Scenarios for the harness phase (Phase 2.5)

These go in testkit specs built with `FeatureFlagsFactories`. They are driven by probe holds and `InitDeadline`, with
no sleeps in test code.

| Scenario | Drive | Expected labels | Notes |
|---|---|---|---|
| S1 / D-1, Admit elapsed | Swap `q0 -> q1`. Hold `q1`'s SDK thread at `InitReturned`, which comes before the SDK's `shutDownOld(q0)`; the swap still ends. Swap back to `q0`. `AwaitSdkShutDown` elapses after the code's own 3 s bound. Await `SdkBind`, then release the hold. | `SwapStart q1, SdkBind, InitOutcome q1, SwapDone READY, SwapReconcile, SwapStart q0 (admit elapsed), SdkBind, InitOutcome q0, ShutDownOld q0, ...` | `SdkShutDownWait` is a hard-coded JDK timer (`OrphanedProviders:192`, `ManagedProvider:201-211`). TestClock cannot fire it, and there is no injection point without main-code changes, so each run spends about 3 s of real time inside the code's bound. `ProviderHotSwapSpec:1431-1459` does the same. |
| S2, still shutting down | A provider whose `shutdown()` blocks until released. Swap off it, so the SDK's call reaches it and hangs. Swap back: expect the `StillShuttingDown` refusal after the bound. Release, then swap back again. | The refusal is no step: no `SwapStart` label. After the release, a plain `SwapStart`. | The model refuses with `~running[p]`. The trace check cannot pin `running` (Sec. 4). |
| S3, rollback timeout | Swap to a provider whose `initialize()` throws. Script the rollback's `InitDeadline` to time out while the restored provider's `initialize()` is held. Release it, and let the watcher settle. | `..., SwapRollbackTimeout, SwapReconcile, InitOutcome q0, ShutDownOld q1?, OrphanResolved q1/q0, ...` | Fully scriptable: `InitDeadline` is injectable. |
| S3 / D-2, watcher elapsed | Swap `q0 -> q1`, with `q1`'s `InitDeadline` fired (`SwapTimeout`, orphan entry). Let `q1` initialize while its SDK thread is held at `InitReturned`. The watcher waits its 3 s bound and shuts `q0` itself. Swap back to `q0` (released, no wait). Await `SdkBind`, then release the hold. | `..., OrphanResolved q0/q1 (selfShut), SwapStart q0, SdkBind, InitOutcome q0, ShutDownOld q0, ...` | Spends about 3 s of real time inside the code's bound, as S1 does. |
| S4 / D-3, siblings | Two instances on one API. | Not recordable: `TraceRecording` follows one instance, and a second instance on the API makes the run record nothing (`formal/lifecycle/README.md:304-307`). | A coverage gap for trace validation. D-3 is confirmed by MC (`MC_hunt_siblings.cfg`) and by a code-level reproduction in Phase 4. |

## 7. Acceptance semantics (read before running)

- `Trace.cfg` checks `POSTCONDITION TraceMatched`, not `PROPERTIES`. A trace is accepted when **some** behaviour
  consumes every label: `TraceValidation.tla`'s `TraceNotDone` semantics. A temporal property is universal, and the
  SDK's free steps leave dead branches, so `<>(i = Len(Trace))` rejected the accepted fixture
  `accept__recorded-failing-swap` in Phase 2's experiment.
- An accepted trace prints `Model checking completed. No error has been found.` (TLC stops at the first full match).
- A rejected trace prints `TRACE REJECTED: labels matched <k> of <n> ; next label <action>` and
  `Error: Postcondition TraceMatched ... is false`. A tool that only classifies "Temporal properties were violated" as
  a mismatch reports this as a tool error. Read the raw output.
- Use one worker: the postcondition reads worker 0's TLC registers.
- The per-trace bounds (`Providers`, `MaxSwaps`, `MaxEvents`, `Behaviours`) are computed from the trace itself, as
  `validate.py` does (`TrProviders`, `TrSwaps`, `TrDeliveries`, `TrBehaviours`).

Self-test: `trace-fixtures/selftest.sh` runs every fixture and compares the verdict with the `accept__`/`reject__`
prefix. In Phase 2 all 48 matched: 42 supplied (22 accepted, 20 rejected) and 6 supplement (3 and 3). The supplied
`TraceValidation.tla` rejects the 3 supplement accept fixtures; it deadlocks at the new step.
