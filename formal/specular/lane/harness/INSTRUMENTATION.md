# Lane harness: instrumentation guide

This guide is for adjusting the lane harness when trace validation (Phase 3) needs a change. The model is `spec/base.tla`, checked through `spec/Trace.tla`. The mapping it implements is `spec/instrumentation-spec.md`.

There is no instrumentation in main code, and none may be added: the target guidance forbids it. Traces come from two sources:

- The library's existing `LifecycleProbe` points, recorded by the test-side `TraceProbe`.
- Four kinds of record the scenarios make themselves through `TraceProbe.environment`: `ProviderEmit`, `SlotSeen`, `EvalOutcome`, `ClockAdvance`.

Everything the harness adds is test code. `harness/apply.sh` copies it into the source tree, and `harness/clean.sh` removes the copies.

Paths below are relative to the source tree at `ed72250`, with the harness applied. Line numbers are those of the applied (scalafmt-formatted) files.

## Files

| Harness file | Applied to | What it holds |
|---|---|---|
| `src/testkit/LaneHarness.scala` | `testkit/src/test/scala/zio/openfeature/testkit/` | builders, the run's probe (`LaneProbe`), holds, `HeldDetails`, `SlotWatch`, `LatchedDeadline`, `emit`, `record` |
| `src/testkit/LaneScenarioTraceSpec.scala` | same | swap, S1, S2, S5, S6, timeout, S7, S8 |
| `src/simulation/LaneExtrasTraceSpec.scala` | `simulation/src/test/scala/zio/openfeature/extras/` | S3 (CachingProvider) and S4 (CircuitBreakerProvider). It sits in `extras` for the breaker's package-private `Ticker` |
| `convert.py` | (not applied) | raw recordings to `Trace.tla` labels (instrumentation-spec 1.3) |
| `validate_traces.py` | (not applied) | TLC on each trace, the explanation, End/Keep finding checks, the forced-action phase |
| `coverage.py` | (not applied) | writes `out/trace-coverage.md` and `out/coverage.json` from `out/validation/` (`trace-coverage.md` here is the archived run's) |
| `coverage/TraceCov.tla`, `TraceCovWithout.tla` | (not applied) | step tagging and the forced-action check |
| `coverage/RollbackRefusedReach*.{tla,cfg}` | (not applied) | the reachability probe behind `LibRollbackRefused`'s "not covered" |

The recorder itself is existing test code and is used unchanged: `core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala`, together with `TraceRecording.scala`.

| What | Where |
|---|---|
| the library's points | `at`, :27-28 |
| harness records | `environment`, :50-61 |
| `Begin` | `begin`, :70-80 |
| one line per record, sequence number taken at the record | `record`, :124-129 |
| output, sorted by `seq` | `write`, :114-122 |
| fields per point | `identityFields`, :178-204, and `argument`, :206-218 |
| recording and holding at the same points | `alongside`, :147-157 |

`TraceRecording.recorded` writes `<name>-<8 hex>.ndjson` once the run's scope has closed, but only when `ZOF_TRACE=1`. The directory is `ZOF_TRACE_DIR`, or `target/traces` if that is unset.

## Record points

### Library points (main code, unchanged)

| Point | Location | In `Trace.tla` |
|---|---|---|
| `SwapStart` | FeatureFlagsLive.scala:802 | check |
| `ApplySignal(SwapStarted)` | FeatureFlagsLive.scala:807 | order |
| `SwapBind` | FeatureFlagsLive.scala:825 | check |
| `SdkBind` | FeatureFlagsLive.scala:835 | check |
| `SwapTimeout` | FeatureFlagsLive.scala:849 | labelled (`LibSettleTimeout`) |
| `SwapRollback` | FeatureFlagsLive.scala:884 (also :313, refused before binding: out of model) | check |
| `RollbackBind` | FeatureFlagsLive.scala:349 | check |
| `RollbackRefused` | FeatureFlagsLive.scala:406 | labelled (`LibRollbackRefused`; unreachable in the model, see below) |
| `ApplySignal(InitTimeout)` | FeatureFlagsLive.scala:618 | order |
| `GateDown` / `SwapReconcile` / `SwapDone` | FeatureFlagsLive.scala:906 / :912, :918, :923 / :926 | check |
| `SwapSkipped`, `AwaitSdkShutDown` | FeatureFlagsLive.scala:768, :990 | order |
| `DeliverEvent` | EventBridge.scala:225, on the SDK handler thread, before the identity check | labelled (`BridgeCheck`) |
| `ApplySignal` | EventBridge.scala:69 (settles, reconcile), :89 (a handler's own signal) | `SwapFailed` of a failed init is labelled (`LibSettleFail`). `SwapFailed` after `SwapTimeout`, `SwapSucceeded` and `RollbackSucceeded` are checks. Event signals are recorded applies (instrumentation-spec 2.4) |
| `StatusWritten` | EventBridge.scala:73 | check |
| `InitEntering` | ManagedProvider.scala:266, :271 | labelled (`SdkInitCheck`) |
| `InitEntered` | ManagedProvider.scala:374 | check |
| `InitOutcome` | ManagedProvider.scala:380 (:362, a cancelled call) | labelled (`SdkInitReturnOk`/`Fail`) |
| `InitReturned` | ManagedProvider.scala:366, :390 | order |
| `ProviderShutDown` | ManagedProvider.scala:312, before `target.shutdown()` | labelled (`SdkShutRun`) |
| `ShutdownReturned` | ManagedProvider.scala:316 | labelled (`EndCycleTarget`) |
| `AcquireComposed`, `AcquireStackInit` | FeatureFlagsFactories.scala:744, :753-754 | order |
| `AcquireSwitched` | FeatureFlagsFactories.scala:760 | check |

### Harness records (test code)

| Label | Location | Thread | Notes |
|---|---|---|---|
| `ProviderEmit:<EVENT>[:fatal]` | LaneHarness.scala:301 (`emit`) | a blocking fiber | Recorded before `EventProvider.emit`; `provider` is the emitter |
| `ProviderEmit:PROVIDER_ERROR` (S8) | LaneScenarioTraceSpec.scala:288-289, :435-436 | the SDK's task thread | A one-shot `probe.onceAt` at x's `ProviderShutDown`. x's `shutdown()` then emits (`FaultyProvider` `Fault.Emit`), so the record comes before the emission on the same thread |
| `SlotSeen:<STATE>` | LaneHarness.scala:218 | the SDK handler pool | `SlotWatch` installs API-level handlers on the instance's API (:223-225) that read `client.getProviderState` of the instance's domain. The SDK runs them after its write, for each emission of an attached provider |
| `SlotSeen:<STATE>` (trailing) | LaneHarness.scala:246 (`recordCurrent`); used at LaneExtrasTraceSpec.scala:124 | the test fiber | A check at a point the test picks, after an emission that reaches no handler (S3), so that a label follows it |
| `EvalOutcome:ok` / `:fail` | LaneExtrasTraceSpec.scala:54 / :51 (`RecordingFlags`) | the evaluating thread | Recorded before the armed evaluation answers or throws. The breaker's decision follows on that thread, so the record comes before any effect of the outcome |
| `ClockAdvance` | LaneExtrasTraceSpec.scala:160 | the test fiber | Recorded after `ManualTicker.advance`, the breaker's `Ticker`. `TestClock` does not reach a `Ticker`; this stands in for instrumentation-spec 2.2's `TestClock.adjust` |
| `Begin` | LaneHarness.scala:324-327 (`begin`) | the test fiber | `TraceProbe.begin` runs once the build's own `ApplySignal(EventReady)` was reached, so the run starts quiet (base.tla `Init`) |

### How the probe reaches an instance

`LaneHarness.build` (:333-359) builds through `FeatureFlagsFactories.build` on `OpenFeatureAPI.createIsolated()`, with `probe = TraceProbe.alongside(laneProbe, trace)` (:351) and a `LatchedDeadline`. That is the sync build the public factories reach: `FeatureFlags.fromProvider` goes to `FeatureFlagsFactories.fromProvider`, which calls `build` under `InitMode.Sync`, the default (FeatureFlagsFactories.scala:384-399). The harness calls it directly because no public signature takes a probe or a deadline. base.tla's `Init` is that build's result, a quiet READY instance. The async build (`buildAsync`) is not used.

S2's `buildAcquire` (LaneScenarioTraceSpec.scala:494-515) uses `FeatureFlagsFactories.fromAcquireAsync(..., probe)` (:508), which is the public `fromAcquireAsync` with a probe (FeatureFlagsFactories.scala:801-810). That factory reaches no API but the process-global one, so S2 runs there, on a domain of its own, with `ApiOwnership.Shared`.

`alongside` records first, then runs the `LaneProbe`. A held point's record is therefore already in the trace while its thread is parked.

## Timing (no sleeps)

- **`LaneProbe.holdAt(pred)`** (LaneHarness.scala:158) parks the first thread that reaches a matching point until the test releases it. The scenarios use it at:
  - `SwapBind`, `SdkBind`, `InitEntered`
  - `ApplySignal(EventError(true))`
  - `GateDown` and the reconcile's `ApplySignal` (the first `ApplySignal` after `SwapReconcile`)
  - `SwapRollback`
  - `AcquireComposed`
- **`HeldDetails`** (LaneHarness.scala:129-147) is event details whose first `getMessage` call parks.
  - ManagedProvider's callback reads a PROVIDER_ERROR's message (ManagedProvider.scala:425). That read comes after the identity check (:422) and before the enqueue on the cycle's lane (:428-429), on the emitter's thread.
  - The hold sits inside the callback, with no probe point there. Only ERROR can be held this way.
  - Used by S1 callback, S2 held and S8 held.
- **`LatchedDeadline`** (:252-269) is the swap's init deadline, fired by the test (`fire`).
- **`probe.onceAt`** (:167-170) runs one action at a point, on that point's thread.
- **Bounds.**
  - Every latch wait is bounded by `WaitBound` and moves on with `false`.
  - Holds are bounded by `HoldBound` and are released at scope close.
  - Each run is bounded by `TestBound`.

## Scenarios

| Test | Trace prefix | Cue |
|---|---|---|
| LaneScenarioTraceSpec.scala:37 | `lane-swap` | Plain swap; y's STALE, ERROR, READY applied in turn |
| :62 | `lane-s1-held-swapbind` | Hold `SwapBind`; x emits STALE |
| :90 | `lane-s1-held-sdkbind` | Hold `SdkBind` and `InitEntered`; x emits ERROR. After x's shutdown, x emits READY |
| :129 | `lane-s1-held-callback` | x's ERROR held in a's callback (`HeldDetails`), released after the bind while y's init is held |
| :167 | `lane-s5-held-fatal` | Hold `ApplySignal(EventError(true))` across a whole swap |
| :193 | `lane-s6-held-reconcile` | Hold `GateDown`, then the reconcile's `ApplySignal`, while y's ERROR is applied |
| :236 | `lane-swap-timeout` | y's `initialize()` hangs (`Fault.HangUntilReleased`); the deadline is fired |
| :267 | `lane-init-stale-hang` | y's `initialize()` hangs; y emits STALE from its own thread; the swap settles on it; then the release |
| :299 | `lane-init-stale-inside` | y emits STALE from inside its `initialize()` (`Fault.Emit`, `ProviderEmit` recorded at `InitEntered`), then hangs; then the release |
| :340 | `lane-init-returned-held` | Hold `InitReturned` (the SDK's init task, before FPSM writes READY); y emits STALE; then the release |
| :372, `rollback` :494 | `lane-s7-rollback-<k>` | y's init throws. At the `SwapRollback` hold, x emits STALE without waiting. The deadline fires only if x's re-init never entered |
| :377, `oldCycle` :527 | `lane-s8-old-cycle-<k>` | x emits ERROR inside its `shutdown()`, then x is installed again |
| :382 | `lane-s8-held-old-cycle` | Same, with the ERROR held in a's callback until x is installed again |
| :419 | `lane-s2-switch-stale-before` | x's STALE applied, then `acquire`'s gate opens; after the switch, c's READY |
| :447, `straggler` :562 | `lane-s2-switch-straggler-<k>` | Hold `AcquireComposed`; x emits STALE as it is released; then c's READY |
| :452 | `lane-s2-switch-held` | x's ERROR held in a's callback across the switch and c's READY |
| LaneExtrasTraceSpec.scala:104 | `lane-s3-cache-swap-back` | `CachingProvider(x)`: swap off, swap back, x's ERROR, trailing `SlotSeen` |
| :136, `breakerRun` :146 | `lane-s4-breaker-<k>` | `CircuitBreakerProvider(x)`: x's READY forked against a failing evaluation; clock advanced; a probe evaluation |

Each test prints one `[<scenario>]` line of what it observed (`ZIO.debug`); the run's `harness/test-output.log` kept them (a rerun writes `out/test-output.log`), and its `harness/test-output-init.log` kept the init-window runs (`lane-init-*`), which were added in Round 2 of the validation (`spec/changelog.md`) and recorded on their own with `-t "init window"`. A test asserts that its run reached the trigger path, not whether a finding shows.

## How to add a field to a record

- **Library point.**
  - The point's payload is main code and stays as it is.
  - Its JSON fields come from `TraceProbe.identityFields` / `argument` (test code, :178-218). A new field there must be derivable from the payload.
  - Then map it in `convert.py`: in `convert()`, the `if action == ...` chain (:126-164), and add the key to `KEEP` (:31). Read it in `Trace.tla` (`Step.<field>`, guarded by `Has("<field>")` where it can be absent).
- **Harness record.**
  - `environment` takes only `provider` and `domain`. Put anything else in the step string as `Name:arg1:arg2`, as `ProviderEmit:PROVIDER_ERROR:fatal` does.
  - `convert()` splits on `:` (:119). Give the action's branch its arguments, then add to `KEEP` and read it in `Trace.tla` as above.

## How to add a new record (event type)

1. Record it from the scenario.
   - On a ZIO fiber: `record(trace, "Name[:args]", provider)` (LaneHarness.scala:274).
   - On an SDK or provider thread: `recordNow(...)` (:278).
   - At a library point's thread: `probe.onceAt(pred)(record(...))`.

   A new `LifecycleProbe` point is not an option.
2. Add `Name` to `convert.py`'s `KNOWN` (:34-41) and give it a branch in `convert()`.
3. Add it to `Trace.tla`'s `KnownActions` (:133). Give it a placement (instrumentation-spec 2.1):
   - a labelled step, in `LabelledStep` (:190) with its `ValidatePostState` (:195);
   - a check, in `CheckOnly` (:223);
   - order only, in `OrderOnly` (:128).

   An unknown label rejects the trace (`TRACE: unknown label`).

## How to move a capture point

Where the scenario-side records sit, and why:

- **`ProviderEmit`**: before `provider.emit` (LaneHarness.scala:301). `DelegateEmit` must precede the silent delegate task that follows it. A record after `emitted.await()` would come after the callback has already enqueued.
- **`SlotSeen`**: inside the API handler (:216-220), which the SDK runs after its write. A read elsewhere is only a check at that position; `recordCurrent` is one.
- **`EvalOutcome`**: before the answer or throw (LaneExtrasTraceSpec.scala:48-55). The breaker's `recordSuccess`/`recordFailure` and the READY/STALE it emits follow on the same thread. Moving the record after the call would let the breaker's enqueue precede it.
- **`ClockAdvance`**: after `ticker.advance` (:160). `CBTimeout` is labelled, so its record must follow the change it validates.
- **Holds**: a hold parks after its point's record (`alongside`). To stop a thread before a step, pick a point recorded before that step. To hold inside ManagedProvider's callback, use `HeldDetails`; there is no point there.

Library points cannot move. When a record is not at its step, `Trace.tla` uses a check or a recorded apply (instrumentation-spec 2.1) rather than a moved record.

## Rebuild and re-run

All commands run from the repository root, with `TLA_JARS` set; `H` is `formal/specular/lane/harness`. Everything they write goes to `formal/specular/lane/out/` (git-ignored).

```sh
bash $H/run.sh            # apply, record both suites (ZOF_TRACE=1), convert, validate, count
bash $H/run.sh record     # apply and record only: out/traces/raw/*.ndjson, out/test-output.log
bash $H/run.sh check      # convert, validate, count over out/traces/raw
python3 $H/validate_traces.py formal/specular/lane/out/traces/<run>.ndjson   # one trace (writes out/validation/<run>.json)
python3 $H/validate_traces.py --forced-only         # re-run the forced-action phase only
python3 $H/coverage.py                              # rewrite out/trace-coverage.md
bash $H/clean.sh                                    # remove the applied specs from the source tree
```

- **Notes on `run.sh`.**
  - `record` and the default mode first delete `out/traces/*.ndjson`, `out/traces/raw/*.ndjson` and `out/validation/*.json` (and `*.log`).
  - `run.sh` runs `testkit/testOnly zio.openfeature.testkit.LaneScenarioTraceSpec` and `simulation/testOnly zio.openfeature.extras.LaneExtrasTraceSpec` under sbt.
- **Re-recording one scenario.**
  1. Apply with `bash $H/apply.sh`.
  2. Delete that scenario's old file from `out/traces/raw`.
  3. Run sbt with `ZOF_TRACE=1 ZOF_TRACE_DIR="$PWD/formal/specular/lane/out/traces/raw"` and `"<module>/testOnly <suite> -- -t \"<part of the test name>\""`. The other recordings stay.
  4. Run `bash $H/run.sh check`.
- **Running sbt.**
  - `check` needs only python3 and java, so the recording can run separately (`run.sh record`).
  - `validate_traces.py -j N` sets how many TLC runs go at once; the default is half the cores.
- **One trace by hand.** From `formal/specular/lane/spec/`: `JSON=$PWD/../out/traces/<run>.ndjson java -cp $TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar tlc2.TLC -config Trace.cfg -workers 1 Trace.tla`.
  - `-workers 1` is required: the postcondition reads worker 0's register.
- **Formatting.** After editing a spec, run `sbt testkit/Test/scalafmt simulation/Test/scalafmt` and copy the formatted files back into `harness/src`, so the two copies stay identical.

## Coverage method

### Forced actions

An action counts as covered only when an accepted trace **forces** it. `coverage/TraceCovWithout.tla` restricts `Trace.tla`'s relation (through `TraceCov.tla`'s tags) to steps that are not an instance of `Forbidden`:

- `CovNotDone` violated: some behaviour avoids the action and still consumes every label, so the trace does not force it.
- "No error has been found": every explanation takes the action.

`validate_traces.py` tries up to 6 candidate traces per action, smallest search first, and writes `validation/forced.json`. In the current recording, each of the 32 actions some explanation takes was forced by the first trace tried. `trace-coverage.md` counts only the 12 of them whose label is their own: a silent step is forced but inferred, and an inferred event covers nothing (harness-generation `references/trace-coverage.md`).

The method was checked with controls (`validate_traces.forces(run, action)`):

| Trace | Forbidden | Result | Expected |
|---|---|---|---|
| `lane-swap` | `LibSkipOp` (no code step) | not forced | not forced |
| `lane-swap` | `NoSuchAction` | not forced | not forced: the check is not vacuous |
| `lane-swap` | `CBEnqueue` (no breaker in the run) | not forced | not forced |
| `lane-s3-cache-swap-back` | `EmitterRun` | not forced | not forced |
| `lane-s2-switch-straggler-1` | `BridgeApply` | not forced | open: its applies may stay pending |
| `lane-swap` | `SdkShutRun` | forced | forced |
| `lane-s3-cache-swap-back` | `EndCycleXDrain` | forced | forced |

### `LibRollbackRefused` reachability

`coverage/RollbackRefusedReach.tla` states `NoRefusal == ~(lpc = "rollback" /\ Owed(prev))`: no failed swap's rollback finds the SDK still owing the previous wrapper a shutdown. That condition is `LibRollbackRefused`'s guard. The probe uses `MC.cfg`'s bounds (both delegates emit READY and ERROR, one init failure, one timeout). Run it from `harness/coverage`:

```sh
java -XX:+UseParallelGC -Xmx6G -DTLA-Library=$PWD/../../spec \
  -cp $TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar tlc2.TLC \
  -workers 6 -config RollbackRefusedReach-<Cfg>.cfg RollbackRefusedReach.tla
```

| Configuration | Result |
|---|---|
| `ScriptSwap` | no error: 533,242 distinct states, depth 35 |
| `ScriptSwapBack` | no error: 4,674,665 distinct states, depth 48 |
| `CacheSwapBack` (x behind a CachingProvider) | no error: 1,944,337 distinct states, depth 50 |

The code refuses a rollback in two cases:

- the previous provider's `shutdown()` is still running after `SdkShutDownWait` (FeatureFlagsLive.scala:346, :355-359, :398-409), which on a single instance only the async build's init watchdog causes (:328-331);
- the registration is refused before it binds.

Neither state is in base.tla, so a run driven there would be rejected at its first out-of-model label (instrumentation-spec 3.7).

## Known rejections

None in the current recording: all 30 traces are accepted by the Round 2 spec.

**READY placement (instrumentation-spec 3.7): fixed in the model in Round 2.**

- **The gap.** The SDK writes the slot READY once the wrapper's `initialize()` has returned to it. That is after `InitReturned`: SDK 1.23.0's `FeatureProviderStateManager.initialize` calls `setState(READY)` after the call returns. Until Round 2, base.tla's `SdkInitReturnOk` wrote it at `InitOutcome`, which ManagedProvider records once the delegate's `initialize()` has returned and before its own call returns (ManagedProvider.scala:380, :390).
- **The rejection it caused.** A `SlotSeen` that reads NOT_READY (or a state the provider emitted) between a re-initialization's `InitOutcome(ok)` and its `InitReturned` is legal in the code but was not in the model. In two earlier recordings it rejected S7 #2 and #4, each time at that `SlotSeen` (`TRACE REJECTED`: 20 or 21 of 35 or 36 labels matched, next label `SlotSeen`). `lane-init-returned-held` holds the SDK's init task at `InitReturned` and was rejected the same way by the Round 1 spec (19 of 25, next `SlotSeen`).
- **The fix (Round 2, `spec/changelog.md`).** `SdkInitReturnOk`/`SdkInitReturnFail` record the attempt's outcome only, and a new silent step `SdkInitPublish` makes FPSM's READY/ERROR write, runs afterInit/afterError's handlers and `shutDownOld`. Trace.tla treats it as silent, between `InitReturned` and the next `SlotSeen`/`DeliverEvent`.

**Settle on a STALE during `initialize()`: fixed in the model in Round 2.** `settleManaged` completes on the first of the attempt's `stale`, its outcome, or a rebind (ProviderRegistration.scala:216-240); the Round 1 model settled on the outcome alone, and rejected `lane-init-stale-hang` and `lane-init-stale-inside` at 11 of 25 labels (next `ApplySignal`, the swap's `SwapSucceeded`). base.tla now tags a STALE enqueued while the attempt is entered (ManagedProvider.scala:427-429) and completes `stale` at its delivery.

## Validation gaps the verdicts inherit

- **`SlotSeen` is a check at its position, not one record per emission.**
  - The harness leaves one `SlotSeen` per emission that reaches the API, but `Trace.tla` does not require it.
  - An explanation can therefore deliver an emission without its `SlotSeen`. End verdicts of *consistent* can rest on that: S7's `NoLostWrite`, S8's unheld runs.
  - Requiring a `SlotSeen` per handler run, through a pending-handler set like `DeliverEvent`'s, would close it.
- **The bridge's identity check sits between `DeliverEvent` and the handler's `ApplySignal`; the model checks at `DeliverEvent`.**
  - A rename inside that gap leaves the model's handler admitted and pending, never applied. S2's switch is such a rename.
  - This does not reject, but it is not what the code did.
- **The refused rollback's two renames (FeatureFlagsLive.scala:882, :407) are not modelled.** They are not reached: `LibRollbackRefused` is unreachable, as shown above.
