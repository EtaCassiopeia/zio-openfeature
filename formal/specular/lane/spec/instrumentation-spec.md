# Instrumentation spec: the event lane at the lifecycle boundary (`base.tla` / `Trace.tla`)

The target guidance forbids new instrumentation in main code. Traces come from two sources:

- **Existing `LifecycleProbe` points**, recorded by the test-side `TraceProbe`
  (core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala). One `AtomicLong` numbers every record (:21,
  :124-128), so a run's records form one sequence.
- **Records the harness makes in test code** with `TraceProbe.environment(step, domain, provider)` (:50-63), in the
  same sequence:
  - a testkit provider about to emit;
  - a test-side API handler reading the slot;
  - the breaker's evaluation outcomes;
  - the `TestClock` steps.

The lane thread, the SDK's emitter task and the delegate's emitter task have no probe point. Their steps are
**silent** in `Trace.tla`, pinned by the records around them (Section 3.1).

## 1. Trace event schema

### 1.1 What TraceProbe writes

`TraceProbe.write` writes one line per record, sorted by `seq` (:112-122):

```json
{"seq": 12, "point": "<Point name or harness step>", "arg": "<argument>", "<identity field>": "..."}
```

| Field | Present on | Content |
|---|---|---|
| `point` | all | `Point.name`, or the step string passed to `environment` |
| `arg` | `ApplySignal`, `StatusWritten`, `DeliverEvent`, `ProviderShutDown`, `ShutdownReturned`, `InitOutcome`, `AcquireSwitched`, ... (:206-218) | `signal.toString`, `status.toString`, the event's name, the call number, `"<call> <ok>"`, `"true"`/`"false"` |
| `provider`, `providerInstance` | `SwapStart`, `InitOutcome`, `ProviderShutDown`, `Begin`, `environment(provider = ...)`, ... (:178-204) | `ProviderNames.of(p)` (the metadata name) and the unwrapped provider's identity hash |
| `provider` | `DeliverEvent` | the provider name the SDK stamped on the event (`EventDetails.getProviderName`, EventBridge.scala:223-225) |
| `caller` | `ProviderShutDown` | the thread that ran `shutdown()` |

Some points carry no provider: `InitEntering`, `InitEntered`, `InitReturned`, `SdkBind`, `SwapRollback`,
`RollbackBind`, `ShutdownReturned`.

### 1.2 What `Trace.tla` reads (converted labels)

One JSON object per line, in `seq` order:

| Field | Type | Meaning |
|---|---|---|
| `action` | string | the label (Section 2), always present |
| `seq` | int | kept from the record; `Trace.tla` does not read it |
| `provider` | string | a role: `x` (a's delegate), `y` (b's delegate), `c` (the acquired stack), `X` (the extras wrapper around x) |
| `event` | string | `PROVIDER_READY`, `PROVIDER_ERROR`, `PROVIDER_STALE` |
| `fatal` | bool | on `ProviderEmit` of a `PROVIDER_ERROR` whose details carry `ErrorCode.PROVIDER_FATAL`; absent means false |
| `signal` | string | `ApplySignal`: `EventReady`, `EventStale`, `EventError(false)`, `EventError(true)`, `SwapStarted`, `SwapSucceeded`, `RollbackSucceeded`, `SwapFailed`, `InitTimeout` |
| `settled` | string | for `SwapSucceeded` and `RollbackSucceeded`: `Ready`, `Stale`, `Error`, `Fatal` |
| `status` | string | `StatusWritten`: `NotReady`, `Ready`, `Error`, `Stale`, `Fatal` |
| `ok` | bool | `InitOutcome`, `ShutdownReturned`, `AcquireSwitched`, `EvalOutcome` |
| `state` | string | `SlotSeen`: `READY`, `ERROR`, `STALE`, `FATAL`, `NOT_READY` |
| `xkind` | string | `Begin`: `none`, `cache` or `breaker` (what wraps x) |

### 1.3 The converter (Phase 2.5, test code)

Steps, in order:

1. **Window.** Keep the lines from the run's `Begin` through the last line before the instance's teardown. Teardown
   starts at the first of: `ShutdownStart`, `ScopeClose`, `RetireSiblings`, `ApiShutdown`, `AcquireReleaseOwned`,
   `AcquireReleaseInterrupted`, or an `ApplySignal` whose `arg` is `ShutdownStarted`. The model has no teardown.
   The harness should also write the trace only once the run is quiet: the SDK's queued shutdown of the replaced
   provider has returned (its `ShutdownReturned`), waited for with a probe latch.
2. **Drop the evaluation pipeline's points.** These are outside the lane model: `CallStarting`, `CallForked`,
   `CallReturned`, `BeforeHooks`, `AfterHooks`, `ErrorHooks`, `FinallyAfter`, `Decoded`, `ContextMerged`,
   `TransactionLookup`, `StatusGate`, `GateRechecked`.
3. **Rename.** `point` becomes `action`. Harness steps are written as `Name:arg1:arg2` and are split on `:`
   (Section 2.5).
4. **Map `arg` per point:**
   - `ApplySignal` gives `signal`. For `SwapSucceeded(<settled>)` and `RollbackSucceeded(<settled>)`, `signal` is the
     head and `settled` is the head of the inner value (`Error(msg,false)` becomes `Error`).
   - `StatusWritten` gives `status`. `DeliverEvent` gives `event`.
   - `InitOutcome` and `AcquireSwitched` give `ok` (boolean). `ShutdownReturned` (`"<call> <ok>"`) gives `ok`.
5. **Roles.** The converter is given the run's provider names for x, y and c. `CachingProvider(<x>)` and
   `CircuitBreakerProvider(<x>)` map to `X` (CachingProvider.scala:157-159, CircuitBreakerProvider.scala:170-172). An
   MP reports its current delegate's name (ManagedProvider.scala:444), so `DeliverEvent`, `InitOutcome`,
   `ProviderShutDown` and `SwapStart` all map through the same table.
6. **Fill the missing provider.** Give `ShutdownReturned` the `provider` of the `ProviderShutDown` with the same call
   number.
7. **`Begin`.** Add `xkind` from the converter's arguments; `TraceProbe.begin` has no such field.

## 2. Action-to-code mapping

Paths are relative to the analyzed commit `ed72250`.

### 2.1 Placement rule

A record is not always at its step. `ApplySignal` is recorded before its serialized step, and a test hold there can
delay that step for a whole swap. `SdkBind` is recorded after the register call returned, when the SDK's init task
may already have entered `initialize()`. `SwapReconcile` comes before the slot read, and `AcquireSwitched` after the
switch. `Trace.tla` therefore uses three placements:

- **Labelled.** Used when the record is next to its step on that step's own thread. The model step happens at the
  record, and `ValidatePostState` checks the record's fields against the state the step leaves.
- **Check.** Used for every other record. There is no step, only a condition on the state at the record's position.
  The step it brackets is silent, and the checks on either side pin the window it ran in.
- **Recorded apply.** An `ApplySignal` of an event signal, from a handler or from the reconcile, is noted (`hrec`,
  `rrec`). Its serialized step then runs silently later. The `StatusWritten` after it checks the result.

### 2.2 Labelled steps

| Spec action (base.tla) | Label | Code location | Fields | ValidatePostState |
|---|---|---|---|---|
| `DelegateEmit(d, e)` | `ProviderEmit` (harness) | before `TestFeatureProvider.emitEvent` (TestFeatureProvider.scala:391) or a `FaultyProvider` `Fault.Emit`, on the emitting thread | `provider`, `event`, `fatal` | `emits'[d] = emits[d] + 1` |
| `SdkInitCheck` (init branch) | `InitEntering` | ManagedProvider.scala:266, :271: first statement of the wrapper's `initialize()`, called by the SDK's init task after its `NOT_READY` check (ProviderRepository.java:257) | none | `irun' /= irun` |
| `SdkInitReturnOk` / `SdkInitReturnFail` | `InitOutcome` | ManagedProvider.scala:380 (after the delegate's `initialize()`); :362 (a cancelled call, refused) | `provider`, `ok` | `attempt'[w]` is `ok` / `err` |
| `SdkShutRun` (a cycle's first call) | `ProviderShutDown` | ManagedProvider.scala:312, after `endCycle` captured the cycle, before `target.shutdown()` | `provider` | `down'[w]` |
| `EndCycleTarget` | `ShutdownReturned` | ManagedProvider.scala:316, after `target.shutdown()` returned | `provider` (converter), `ok` | `ecyc'[w] ∈ {close, xdrain}` |
| `BridgeCheck` | `DeliverEvent` | EventBridge.scala:225 (`onSdkEvent`), on the SDK handler thread, before the identity check | `event`, `provider` | the match: a pending handler of that event and provider |
| `LibSettleTimeout` (a swap's) | `SwapTimeout` | FeatureFlagsLive.scala:849 | none | `status' = Error`, `lpc' = gatedown` (no rollback, :842-856) |
| `LibSettleFail` (a swap's) | `ApplySignal` `SwapFailed` | FeatureFlagsLive.scala:883 (via EventBridge.scala:69), the settle having failed | `signal` | `status' = Error` |
| `LibRollbackRefused` | `RollbackRefused` | FeatureFlagsLive.scala:406 | none | `lpc' = gatedown`, `prev' = none` |
| `CBEvalFail` / `CBProbeOk` | `EvalOutcome` (harness) | after an evaluation through the breaker returned (CircuitBreakerProvider.scala:350-379) | `ok` | `evals' = evals + 1` |
| `CBTimeout` | `ClockAdvance` (harness) | after `TestClock.adjust` past the breaker's reset timeout | none | `brk' = half` |

### 2.3 Check labels

| Label | Code location | Condition at its position |
|---|---|---|
| `SwapStart` | FeatureFlagsLive.scala:802 | `lpc = idle`, and the script's next swap installs the label's provider |
| `ApplySignal` `SwapStarted` | :807, before the gate step at :814 | order only (`LibSwapStart` is silent up to `SwapBind`) |
| `SwapBind` | :825, before the register call | `lpc = bind`, not a rollback (the gate step ran) |
| `SdkBind` | :835, after the register call returned | `lpc = settle`, not a rollback; the slot holds the installed wrapper |
| `SwapRollback` | :884, before the rollback's admission (:346, :398-409) | `lpc = rollback` |
| `RollbackBind` | :349, after the rollback's register call returned | `lpc = settle`, a rollback; the slot holds the installed wrapper |
| `ApplySignal` `SwapSucceeded` / `RollbackSucceeded` | :896 / :431. The settle read the slot before the record | `lpc = gatedown`, the matching rollback flag, `status = settled` |
| `ApplySignal` `SwapFailed` after `SwapTimeout` | :850 | `lpc = gatedown`, `status = Error` |
| `ApplySignal` `InitTimeout` | :618, the async build's watchdog; a no-op on an instance that was Ready | order only |
| `GateDown` | :906, before the gate step | `lpc = gatedown`, gate up |
| `SwapReconcile` | :912, :918, :923, after the gate step, before the slot read | `lpc = recread`, gate down |
| `SwapDone` | :926, the swap's very end | `lpc = idle` |
| `AcquireSwitched` | FeatureFlagsFactories.scala:760, after `switchProvider` returned | `ok`, `lpc = idle`, a's delegate is c, the switch is done |
| `InitEntered` | ManagedProvider.scala:374 | some attempt entered |
| `StatusWritten` | EventBridge.scala:73, after the transition | `status` equals the label's |
| `SlotSeen` (harness) | a test-side API handler (`api.onProviderReady/Error/Stale`) reading `client.getProviderState` | the slot's state equals the label's |

Order-only labels: `Begin`, `InitReturned`, `LateReady`, `SwapSkipped`, `AwaitSdkShutDown`, `Watchdog`,
`AcquireAttemptStart`, `AcquireAccepted`, `AcquireComposed`, `AcquireStackInit`, `OrphanRecorded`,
`OrphanResolved`, `OrphanDropped`, `FailedRegistration`, `FailDecided`, `RegistryInsert`, `RegistryComplete`.

Any other label, or an `ApplySignal` whose signal is not listed above (`RollbackUnbound`, `ShutdownStarted`,
`ShutdownCompleted`), is reported as `TRACE: unknown label` and rejects the trace.

### 2.4 Recorded applies

| Label | Code location | Noted when | Its silent step |
|---|---|---|---|
| `ApplySignal` of an event signal, from a handler | EventBridge.scala:89 (`applySdkSignal`), :69 | a handler that passed its identity check has that signal as its own (`OwnSig`) | `BridgeApply(h)`: the signal the slot implies, read inside the step; a FATAL as sent; dropped while the gate is up |
| `ApplySignal` of an event signal, from the reconcile | FeatureFlagsLive.scala:1127-1140, via EventBridge.scala:69 | `lpc = recapply`, and the state the reconcile read implies that signal | `LibReconcileApply`: applies the state read earlier; no re-read |

### 2.5 Harness records

Each is recorded with `trace.environment(step, provider = ...)`, written before the converter splits on `:`.

| Step string | When | Converted to |
|---|---|---|
| `ProviderEmit:<PROVIDER_EVENT>[:fatal]`, with `provider = Some(p)` | just before the testkit provider emits | `ProviderEmit`, `provider`, `event`, `fatal` |
| `SlotSeen:<STATE>` | in a test-side API handler, `client.getProviderState.name` | `SlotSeen`, `state` |
| `EvalOutcome:ok` / `EvalOutcome:fail` | after a breaker evaluation returned | `EvalOutcome`, `ok` |
| `ClockAdvance` | after `TestClock.adjust` | `ClockAdvance` |

### 2.6 Silent steps and model-only variables

Most silent steps do have code; the guidance only forbids giving them records of their own. For the trace-coverage
count in Phase 2.5:

- count a step bracketed by check labels as covered when both of its brackets appear in a trace;
- count the lane-internal steps (`DelegateTask`, `MPEnqueue`, `CBEnqueue`, `LaneEmit`, `EmitterRun`) as covered when
  a `ProviderEmit` and the matching `DeliverEvent` or `SlotSeen` appear (the trace forces them to run);
- count a recorded apply's step when its `ApplySignal` and the `StatusWritten` that follows appear;
- leave `LibSkipOp` and `Done` out: they are model bookkeeping.

| Action | Why silent |
|---|---|
| `DelegateTask`, `MPEnqueue`, `CBEnqueue` | the delegate's emitter task and the wrappers' callbacks: no probe point there, and none may be added |
| `LaneEmit`, `EmitterRun` | the lane thread and the SDK's emitter task (EventProvider.java:97-125) |
| `SdkInitCheck` (skip branch) | the SDK skips `initialize()` (ProviderRepository.java:257): no library code runs |
| `SdkShutRun` on a cycle already shut down | `endCycle` records nothing for it (ManagedProvider.scala:300) |
| `EndCycleXDrain`, `EndCycleClose`, `EndCycleDetach` | inside `endCycle` after `ShutdownReturned` |
| `LibSwapStart` | between `SwapStart` and `SwapBind` |
| `LibBind`, `LibReclaim` | between `SwapBind`/`SwapRollback` and `SdkBind`/`RollbackBind` |
| `LibRollback` | between `SwapRollback` and `RollbackBind` (a refusal is `RollbackRefused`) |
| `LibSettleOk` | before `ApplySignal` `SwapSucceeded`/`RollbackSucceeded` |
| `LibSettleFail`, `LibSettleTimeout` of a rollback | these record nothing (:419-427) |
| `LibGateDown` | between `GateDown` and `SwapReconcile` |
| `LibReconcileRead` | between `SwapReconcile` and the reconcile's `ApplySignal` |
| `LibReconcileApply` | after the reconcile's `ApplySignal`, or with nothing to apply (no record) |
| `LibSwitchName`, `LibSwitchTo` | before `AcquireSwitched` |
| `LibSkipOp` | model bookkeeping |
| `BridgeApply` | after its `ApplySignal` (Section 2.4) |
| `Done` | stuttering at the end |

Model-only variables are not compared:

- the ghosts `dropB`, `skipInit`, `lostW`, `strag`, `swDone`, `oldCycW`, `fatalOf`, `mlast`;
- the counters and ids `nm`, `nl`, lane ids, `ecap`, `si`, `rb`, `prev`.

## 3. Special considerations

### 3.1 What still pins the silent steps

The lane's work between a `ProviderEmit` and that event's `DeliverEvent` is silent: the delegate's task, the
callback, the enqueue, the lane's capture and the SDK's write. TLC places these steps wherever later labels need
them. Three things keep the search honest:

- the per-trace budgets (`MaxEmit` is the trace's emission count per provider; `MaxEval`);
- `DeliverEvent`, which matches only a pending handler of that event and provider;
- `SlotSeen` and `StatusWritten`, which check the slot and the status at their positions.

**The harness task for Phase 2.5** is the new work the guidance names: recording lane emissions and slot writes.

1. Register one API-level handler per event type in the test (`api.onProviderReady`, `onProviderError`,
   `onProviderStale`), each recording `SlotSeen` with `client.getProviderState`. The SDK runs these handlers after
   its write for every attached emission (OpenFeatureAPI.java:524-549), so each lane emission that reaches the API
   leaves one `SlotSeen`.
2. Record `ProviderEmit` around the testkit providers' emissions.
3. Pass the instance a `TraceProbe.alongside(testProbe, Some(trace))` probe, so holds and records share the points.

### 3.2 Threads

Records come from these threads, ordered by `TraceProbe`'s global counter:

| Thread | Records |
|---|---|
| provider threads | `ProviderEmit` |
| the SDK's task executor | `InitEntering`, `InitEntered`, `InitOutcome`, `InitReturned`, `ProviderShutDown`, `ShutdownReturned` |
| the handler pool | `DeliverEvent`, handler `ApplySignal`, `StatusWritten`, `SlotSeen` |
| the swap fiber | `SwapStart` ... `SwapDone`, the reconcile's `ApplySignal` |
| the test fiber | `EvalOutcome`, `ClockAdvance` |

The placement rule (2.1) absorbs the gap between a record and its step wherever a step on another thread can fall
into that gap.

### 3.3 Scenarios to drive

The guidance requires public factories and testkit providers, with timing driven by latches, probe holds and
`TestClock`, never sleeps.

| Scenario | Build | Cue |
|---|---|---|
| S1 swap (Q1) | `FeatureFlags.fromProvider(x)`, then `setProvider(y)`; x and y are `TestFeatureProvider`s | `x.emitEvent` during the swap, held at `SwapBind` by a probe hold; `SlotSeen` shows which events reached b's manager |
| S2 switch | `fromAcquireAsync` with fallback x and an acquired stack c | D-3: `x.emitEvent(STALE)` before the acquire completes. D-2: x's STALE while the probe holds `AcquireComposed`, then `c.emitEvent(READY)`; the race needs repetition |
| S3 extras | x wrapped by `CachingProvider`: build, `setProvider(y)`, wait for x's `ShutdownReturned`, `setProvider(x-cache)` | `x.emitEvent(ERROR)` after the swap back: `SlotSeen` stays READY and the status stays Ready (D-1) |
| S4 breaker | x wrapped by `CircuitBreakerProvider` | `x.emitEvent(READY)` while failing evaluations run (`FaultyProvider` script); repetition, since nothing can hold between the decision and the enqueue |
| S5 stale fatal | x emits a fatal `PROVIDER_ERROR` | hold at `ApplySignal(EventError(true))` across a whole `setProvider(y)`, then release (deterministic). Fixture: `accept-d5-held-fatal` |
| S6 reconcile | `setProvider(y)` | hold at the reconcile's `ApplySignal` (the first `ApplySignal` after `SwapReconcile`); then `y.emitEvent(ERROR)` and its `StatusWritten(Error)`; release (deterministic). Fixture: `accept-d6-held-reconcile` |
| S7 rollback / init skip | `setProvider(y)` with y's `initialize()` throwing (`FaultyProvider`), while x's lane holds an event | x emits during the failed swap; repetition for the init-check race. Evidence: no `InitEntering` after `RollbackBind`, then `SlotSeen(READY)` |
| S8 old cycle | `setProvider(y)`, the SDK's queued shutdown of x (x emits inside `shutdown()` via `Fault.Emit`), then `setProvider(x)` | the emission's delivery must stall across the re-admission. No gate exists in the delegate's emitter, so this needs repetition |

### 3.4 Bootstrap

`base.tla`'s `Init` is a running instance with a installed and READY. The harness calls `TraceProbe.begin` after the
build, and the converter starts at `Begin`. The build's own records (`BuildBind`, the initial `InitEntering`, ...)
come before it.

### 3.5 Running

Run from `spec/` with one worker; the postcondition reads worker 0's register:

```sh
JSON=$PWD/trace-fixtures/accept-swap-ok.ndjson java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC \
  -config Trace.cfg -workers 1 Trace.tla
```

- `Trace.tla` needs `CommunityModules-deps.jar` on the classpath for `Json` and `IOUtils`.
- With no `JSON` set, it reads `../traces/trace.ndjson`.
- The output is `No error has been found` (accepted) or `TRACE REJECTED: labels matched <k> of <n>; next label <a>`
  with a false postcondition.

Fixtures in `spec/trace-fixtures`, checked with TLC in Phase 2 (2026-12-09):

| Fixture | Exercises | Result |
|---|---|---|
| `accept-swap-ok` | the SDK enters y's init before the swap fiber records `SdkBind`; init READY handler under the gate; the SDK's queued shutdown of x | accepted (62 states) |
| `accept-swap-timeout` | `SwapTimeout`, no rollback; late READY recovers to Ready | accepted (52) |
| `accept-swap-fail-rollback` | failed init, `SwapRollback`, `RollbackBind` through the reclaim, `RollbackSucceeded`, the SDK's shutdown of y | accepted (224) |
| `accept-emit-after-swap` | the lane path: `ProviderEmit` to the write, the handler and `SlotSeen` | accepted (141) |
| `accept-d5-held-fatal` | a handler held at its `ApplySignal` across a whole swap | accepted (169) |
| `accept-d6-held-reconcile` | the reconcile held at its `ApplySignal` while a newer state is applied | accepted (119) |
| `reject-swapdone-before-gatedown` | `SwapDone` before the gate dropped | rejected: matched 11 of 15, next `SwapDone` |
| `reject-ready-before-init` | y's READY delivered before its init returned, with no emission in the run | rejected: matched 15 of 19 |

### 3.6 Confirming a finding from a trace

The test asserts the observable outcome: for D-5, status `Fatal` with y installed; for D-6, status `Ready` with
`getProviderState` `ERROR`. The accepted trace shows the model explains the run. To see that the matched run ends in
the finding's bad state, add the end invariant to a copy of `Trace.cfg`'s `INVARIANT` line:

| Operator | Finding | Result on the fixtures |
|---|---|---|
| `EndNoStaleFatal` | D-5 | violated on `accept-d5-held-fatal`; holds on `accept-swap-ok` and `accept-d6-held-reconcile` |
| `EndStatusFollowsSlot` | D-6 | violated on `accept-d6-held-reconcile`; holds on `accept-swap-ok`, `accept-emit-after-swap` and `accept-d5-held-fatal` |

Both observables are pinned by labels: status by `StatusWritten`; slot by `SlotSeen`; the installed wrapper by
`SwapStart`; the FATAL's source by `ProviderEmit`.

The other findings' ghosts are derived from silent steps. For them a violated end invariant shows the run is
consistent with the finding, not that it forces it. The test's own assertion is the evidence there:

- D-7: no `InitEntering` after the bind, and `SlotSeen(READY)` while the swap times out;
- D-1: `SlotSeen` stays READY after x's ERROR.

### 3.7 Out of the model (a trace that reaches these is rejected, or matches only loosely)

- **Paths with no model step:**
  - a registration refused before it bound (`failedBeforeBinding`, FeatureFlagsLive.scala:303-315: `SwapRollback`
    then `ApplySignal` `RollbackUnbound`);
  - a rollback whose re-registration fails (`unrestored`, :385-393: the library shuts the failed provider down with
    no SDK shutdown owed);
  - a failed `fromAcquireAsync` (`AcquireVerifyFailed`, `AcquireRejected`, `AcquireFailed`, `AcquireAbandoned`,
    `AcquireLateArrival`, `AcquireSwitched(false)`);
  - a sibling instance on the same API (`decideFailedSwap` with another slot holding the provider, `Registry*`
    beyond order);
  - the instance's own shutdown (cut by the converter).
- **Gaps the placement rule does not close:**
  - The identity check falls between `DeliverEvent` and the handler's `ApplySignal`. The model checks at
    `DeliverEvent`, so a swap's or a rollback's name change inside that gap can be mismatched.
  - The refused rollback renames back to the previous provider at :882 and again to the failed one at :407. The
    model renames only when the rollback is admitted. A handler checked in between is admitted by the code; the
    model drops it, leaving it pending, which does not reject.
  - The SDK writes READY after `InitReturned`, while the model writes it at `InitOutcome`.

  All three are narrow and need a hold to hit on purpose.
