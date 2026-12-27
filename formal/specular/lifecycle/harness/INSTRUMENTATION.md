# Instrumentation guide (Phase 2.5 harness, zio-openfeature lifecycle)

How traces are produced, where each point is, and how to change what they capture.

The model is ported into `formal/lifecycle` and the scenarios into `LifecycleBranchesSpec` (testkit), so `spec/` and
`harness/src/`, which this guide and the scripts use, are deleted. Run them from a checkout of `eefde76b`.

## What is instrumented, and what is not

No main code is changed. The target already records every lifecycle step through `LifecycleProbe` (main code,
`core/src/main/scala/zio/openfeature/internal/LifecycleProbe.scala`, a no-op in production). The harness reuses the
supplied recording pieces unchanged:

| Piece | Where | Role |
|---|---|---|
| `TraceProbe` | `core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala` | One ndjson line per point: `seq`, `point`, `arg`, provider name and identity (`provider`, `providerInstance`, `watch`, `watchInstance`), `caller` thread for a shutdown, `instance` tag in multi-instance runs (`forInstance`) |
| `TraceRecording` | `core/src/test/scala/zio/openfeature/testkit/TraceRecording.scala` | Runs one scenario in its own scope, then writes `<name>-<id8>.ndjson` to `ZOF_TRACE_DIR` (only with `ZOF_TRACE=1`, and only if the body succeeds) |
| `trace_labels.py` | supplied `formal/lifecycle/` | Turns a run's points into `Trace.tla` labels |

What the harness adds (all outside main code):

| File | Role |
|---|---|
| `harness/src/LifecycleScenarioTraceSpec.scala` | The scenarios (Phase 2.5: S1/D-1, S2, S3 owner and non-owner, S3/D-2, S4/D-3; Phase 3: S4 owner's teardown, S5, E evaluations), copied into `testkit/src/test/scala/zio/openfeature/testkit/` by `apply.sh` |
| `harness/trace_labels_ext.py` | Wraps `trace_labels.py`: `SwapRollbackTimeout`, `admit: "elapsed"`, `selfShut: true` (instrumentation-spec Sec. 3.2); `SwapRefused`, `ShutdownReturnsLate`, the projection of a multi-instance run and its sibling labels (Sec. 3.3); the evaluation labels (Sec. 3.4) |
| `harness/validate_traces.py`, `harness/coverage/TraceCov.{tla,cfg}` | Verdict per trace (`spec/Trace.cfg`), the accepting behaviour's actions, invariant witnesses |
| `harness/coverage.py` | Writes `trace-coverage.md` |
| `harness/apply.sh`, `harness/clean.sh`, `harness/run.sh` | Apply, undo, run everything |

Deviations from the generic Specular envelope: lines carry no `"tag": "trace"` and no wall-clock timestamp, and
`Trace.tla` reads labels files (`JSON=<run>.labels.ndjson`), not raw lines. Order comes from `seq`, an `AtomicLong`
taken when the point is reached (`TraceProbe.scala:21, 124-128`), so the several threads' records (ZIO fibers, the
SDK's `openfeature-provider-thread-*` executor, the event executor) are totally ordered. Adding timestamps would mean
editing `TraceProbe`, which the guidance asks to reuse as is.

## Where each point is (main code, `source/`; `FFL` = `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala`)

| Point | File:line | Label it feeds |
|---|---|---|
| `SwapStart(p)` | FFL:790 | `SwapStart` |
| `AwaitSdkShutDown` | FFL:965 | no step; with the SDK-thread `ProviderShutDown` records it decides `admit` |
| `SdkBind` | FFL:816 | `SdkBind` |
| `SwapTimeout` | FFL:830 | `SwapTimeout` |
| `SwapRollback` | FFL:313 (rollBack), FFL:865 (the failed-swap branch) | `SwapRollback`, `SwapRollbackUnbound`, `SwapRollbackTimeout` |
| `RollbackBind` | FFL:346 | no step; marks a rollback that bound (timeout detection) |
| `RollbackRefused` | FFL:395 | `SwapRollbackRefused` |
| `OrphanRecorded` | FFL:1026 | `SwapFailNoRollback`, or dropped for a rollback timeout |
| `GateDown` | FFL:887 | no step |
| `SwapReconcile` | FFL:893, 899, 904 (one per outcome) | `SwapReconcile` |
| `SwapDone` | FFL:907 | no step; closes the swap |
| `ShutdownStart`, `ShutdownDone` | FFL:1138, 1159 | themselves |
| `ScopeClose`, `RetireSiblings` | `internal/FeatureFlagsFactories.scala:78, 75` | `ScopeClose`; `RetireSiblings` only in multi-instance runs |
| `BuildBind` | `internal/FeatureFlagsFactories.scala:296` (synchronous build), `:488` (asynchronous build) | `owner` |
| `ApplySignal` | `internal/EventBridge.scala:69, 89` | `SwapDone` (`SwapSucceeded(state)`), rollback outcomes |
| `StatusWritten`, `DeliverEvent` | `internal/EventBridge.scala:73, 225` | `status`, `Deliver` |
| `OrphanResolved`, `OrphanDropped` | `internal/OrphanedProviders.scala:116, 154` | `OrphanResolved` (at the drop); `selfShut` |
| `InitEntering`, `InitEntered` | `internal/ManagedProvider.scala:214, 219; 307` | no step |
| `InitOutcome`, `InitReturned` | `internal/ManagedProvider.scala:295, 313; 299, 323` | `InitOutcome` record (pins `SdkInitOk`/`SdkInitFail`); `InitReturned` is the S3/D-2 hold point |
| `ProviderShutDown`, `ShutdownReturned` | `internal/ManagedProvider.scala:245, 249` | `ShutDownOld` record (SDK thread), teardown counts |

## Test-side drivers in the scenario spec

- `ScenarioProbe` (runs after `TraceProbe` records each point, through `TraceProbe.alongside`): holds the next
  `InitReturned` (the outcome is complete; the SDK has neither written READY nor queued `shutDownOld`), counts
  `AwaitSdkShutDown`, signals `OrphanDropped`.
- `StallOnReadyWrite`: a provider wrapper whose `getMetadata()` parks once, only inside the SDK's
  `FeatureProviderStateManager.setState` (SDK 1.23.0 logs the provider's name after the READY write). READY is written,
  so the swap settles, and the SDK's thread has not yet queued the replaced provider's shutdown. This is how S1 and
  S4/D-3 keep `shutDownOld` queued past the library's 3 s bound. Holding at `InitReturned` instead would keep READY
  unwritten and time the swap out.
- `ScriptedInitDeadline` (core test): times a registration's wait out on demand (`fire(provider)`), so S3 and S3/D-2
  need no real `initTimeout`.
- `FaultyProvider` (testkit main): scripted `initialize()`/`shutdown()` faults (throw, hang until released).
- `EvalRecorder` (an `EvaluationProbe` passed to `FeatureFlagsFactories.build(evaluationProbe = ...)`, test code):
  records the evaluations the test numbers (a `FiberRef` slot) at `StatusGate`, `CallForked` and `GateRechecked`
  through `TraceProbe.environment`, and the outcome when `boolean` returns (`EvalAnswered`/`EvalFailed`). It can hold
  one evaluation at `StatusGate` (scenario E holds the third across a swap).
- Test-side records through `TraceProbe.environment`: `SwapRefusedStillShuttingDown(p)` (S2) and
  `SwapRefusedClosed(p)` (S4 owner's teardown), written after the test saw `setProvider` refused, so the converter
  emits `SwapRefused` checks.
- The only real waits are the library's own `SdkShutDownWait` (3 s, `OrphanedProviders.scala:192`). It runs as
  `CompletableFuture.completeOnTimeout` (`ManagedProvider.scala:188, 209`), a JDK timer that `TestClock` cannot
  drive. S1, S2 and S3/D-2 each wait it out once.

## Adjusting what is captured

- **A new field on an existing label**: derive it in `trace_labels_ext.py`'s post-pass from the records (see `admit`,
  `selfShut`). Then read it in `Trace.tla` with `Field("name", default)` (`Trace.tla:76`), so older labels files keep
  validating. If the records lack the data, `TraceProbe.identityFields`/`argument` (`TraceProbe.scala:176-216`, test
  code) can add a key to an existing point.
- **A new event type**: first try to derive it from existing points in the converter (the rollback timeout is the
  example: `SwapRollback` + `RollbackBind` + `OrphanRecorded`). A genuinely new point means a new
  `LifecycleProbe.Point` case and a `probe.at(...)` call in main code, which this run's guidance forbids. If that is
  allowed later, add the `TraceProbe` mapping, the converter mapping and the `Trace.tla` label together.
- **Moving a capture point**: the probe calls sit where the main code calls `probe.at`/`probe.step` (table above).
  Before moving one in the converter's reading, check the ordering guarantees in `trace_labels.py`'s docstring (for
  example, `InitOutcome` is recorded before the outcome completes, `InitReturned` after).
- **Gaps Phase 3 closed**: `ShutdownReturnsLate` is a label when a StillShuttingDown refusal waited on the call;
  evaluations are recorded by the test's `EvalRecorder`; a two-instance run is projected onto one instance, with
  `SiblingMovesOff`, `SdkShutDownSibling` and `SiblingOwnerTearDown` labels (instrumentation-spec Sec. 3.3, 3.4).
- **Still open**: `SdkShutDownOldAbsorbed` (an absorbed SDK call leaves no record; `ManagedProvider:232-233` records
  a cycle's first call only, so pinning it needs a main-code point). `SwapRollbackRefused` is unreachable through the
  public API (`trace-coverage.md`, S5).

## Rebuild and re-run

```sh
# from formal/specular/lifecycle, with TLA_JARS set
bash harness/run.sh                                  # everything: apply, record, convert, validate, coverage
SUITES=zio.openfeature.testkit.LifecycleScenarioTraceSpec bash harness/run.sh   # the scenarios only
python3 -I harness/trace_labels_ext.py out/traces/raw/<run>.ndjson               # one run's labels
python3 -I harness/trace_labels_ext.py --selftest                                # converter self-check
# one labels file, as Phase 3 runs it (from spec/; Lifecycle.tla and TraceValidation.tla come from formal/lifecycle):
JSON=$PWD/../out/traces/<run>.labels.ndjson java -XX:+UseParallelGC -DTLA-Library=../../../lifecycle \
  -cp $TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar \
  tlc2.TLC -workers 1 -noGenerateSpecTE -config Trace.cfg Trace.tla
bash harness/clean.sh                                # remove the copied spec from the source tree
```

A rejected trace prints `TRACE REJECTED: labels matched k of n ; next label X` and fails the `TraceMatched`
postcondition. Tools that only look for "Temporal properties were violated" misreport this, so read the raw output.
The longest `LifecycleModelSpec` runs (about 50 labels) take several minutes each in TLC. `TLC_TIMEOUT` (default
900 s) bounds each run.
