# Instrumentation spec: `CircuitBreakerProvider` (`base.tla` / `Trace.tla`)

The guidance forbids new instrumentation in main code. Every record below comes from the test side or, in a watched run, from a
debugger on the unmodified classes. What no test can see without the debugger is written down as an observability finding
(Section 2.4).

The harness is in `../harness/`, and its `INSTRUMENTATION.md` says where each point is and how to change it. The recorder in
`trace-fixtures/recorder/` is an earlier one, which made only the recordings in `trace-fixtures/`. These have neither the fields
with an asterisk below nor `attached`, `shutdownRan`, `laneOpen`, `Evaluating` and the `status` of `LaneDeliver`. Their `start` and
`end` are readings of one counter, and the `how` of their `Return` is not compared.

File names are shortened as in `base.tla`: CB `CircuitBreaker.scala`, CBP `CircuitBreakerProvider.scala`, DC
`DelegateEventChannel.scala`, OE `OrderedEmitter.scala`, PSA `ProviderStateAccess.scala`, EP and SM the SDK's
`EventProvider.java` and `FeatureProviderStateManager.java` (1.23.0). Lines are at 85046bc.

## 1. Trace event schema

### 1.1 Lines

NDJSON, one object a line. The first gives the configuration of the run:

```json
{"tag":"config","note":"D-3: ...","watched":true,"failureThreshold":2,"halfOpenMaxCalls":1,"stalePolicy":"Open","resetTicks":4,"probeTicks":12,"intervalTicks":2,"evalTimeout":true,"tick":"500 ms","recorded":"2026-12-28T10:52:40.205984Z","java":"21.0.5+11-LTS"}
```

| Setting | Meaning |
|---|---|
| `watched` | whether the run had the debugger, so that every step of the wrapper's code has a record |
| `failureThreshold`, `halfOpenMaxCalls`, `stalePolicy` | as configured; the policy is `Open`, `HalfOpen` or `Ignore` |
| `resetTicks`, `probeTicks`, `intervalTicks` | `resetTimeout`, `CircuitBreakerConfig.probeTimeout` (CBP:102) and `stateCheckInterval` in ticks of the test's clock; -1 is infinite |
| `evalTimeout` | whether `evaluationTimeout` is finite. It runs on ZIO's clock, so its length is not compared: an `EvaluateTimeout` record says when it struck |
| `tick`, `note`, `recorded`, `java` | for people |

Every duration has to be a whole number of ticks. Every other line is a record:

```json
{"tag":"trace","event":"AcquireRead","tid":"c1","start":79,"end":80,"read":{"circuit":{"kind":"Open","probing":false,"reason":"Failures","stale":false,"successes":0},"since":0,"failures":2,"epoch":1},"at":4,"takes":true,"startNanos":"3574989697311583","endNanos":"3574989701703000"}
```

| Field | Meaning |
|---|---|
| `event` | the action's name in `base.tla`, or a check (Section 2.3) |
| `tid` | the logical thread (Section 1.2) |
| `start`, `end` | the step happened between these two readings of `System.nanoTime`. TLC has 32-bit integers, so the readings of the whole run are numbered in their order; equal ones have the same number |
| `startNanos`, `endNanos` | the readings themselves. Not compared |

A logical thread's records are in the file in the order it made them. `Trace.tla` takes the order between threads from the
intervals only. Two records of one thread may overlap.

### 1.2 Logical threads

| `tid` | One per |
|---|---|
| `c1`, `c2`, ... | caller, one call after another. The evaluation on ZIO's blocking thread belongs to its caller |
| `e1`, `e2`, ... | `emit()` of the delegate, with the callback it leads to |
| `lane` | the wrapper's lane |
| `init` | the thread that calls `initialize()`. `base.tla` knows it by this name (`Boot`) |
| `s1`, `s2`, ... | `shutdown()` call |
| `clock`, `delegate` | the test's `Ticker`; the delegate's health |
| `orphan 1 of c2` | an evaluation that goes on after its timeout, numbered in the run |
| `test` | the test's own looks at the state |

`Trace.tla` reads the callers, callbacks and stoppers of a run from the `tid`s of `Protect`, `DelegateEmit` and `StopEnter`.

### 1.3 Fields and the state they are compared with

An asterisk marks what only watched runs have. A field in brackets is there on some records of its event only.

| Field | On | Values | `base.tla` |
|---|---|---|---|
| `at` | `CheckDelegateState`, [`SignalRead`], [`AcquireRead`], [`RecordRead`] | ticks | the clock when the thread read it (Section 3.7), and that the code reads it there at all |
| `last` * | `CheckDelegateState` | ticks, -1 for never | `checkAge` |
| `now` * | [`CheckDelegateStateCas`] that won | ticks | `checkAge'` |
| `read` * | `SignalRead`, `AcquireRead`, `RecordRead`, `IsClosed` | what `stateRef.get` returned: the fields of `State` | `st`, compared whole, and `age` |
| `won` * | `CheckDelegateStateCas`, `SignalCas`, `AcquireCas`, `RecordCas` | bool | whether the `compareAndSet` succeeds: `gate[t]`, `Wins(t)` |
| `to` * | [`SignalCas`], [`AcquireCas`], [`RecordCas`] that won | what it stored: the fields of `State` | `st'`, compared whole, and `age'` |
| `via` * | `SignalRead`, `RecordRead` | the method of `CircuitBreaker` | `op[t]`; `result[c].outcome` |
| `permit` * | `RecordRead` | the epoch it was asked about | `permit[c].epoch` |
| `locked` * | `SignalRead`, `SignalCas`, `RecordRead`, `RecordCas`, `OnDelegateEvent`, `IsClosed` | bool | the thread holds `lock` |
| `takes` | [`AcquireRead`], with `at` | bool | `pc'[c] = "acquireCas"`: it goes on to the `compareAndSet` |
| `answer` | `DoCheckDelegateState` | `READY`, `STALE`, `ERROR`, `THROWS`, `OTHER` | the parameter, and `dst` for the first three; `FATAL` is written `ERROR`, `NOT_READY` and `null` as `OTHER` |
| `outcome` | `EvaluateReturn` | `success`, `reachable`, `failure` | `result'[c]` |
| `goesOn` | `EvaluateTimeout` | bool | `orphan'` |
| `of` | `OrphanReturn` | caller | who leaves `orphan` |
| `kind` | `DelegateEmit`, `LaneDeliver`; `OnDelegateEvent` *, `EmitOwn` *, `Forward` * | `READY`, `STALE`, `ERROR`, `CONFIG` | `ev'[e].kind`; `Head(laneQ).kind`; `ev[t].kind` |
| `accepted` | `EmitOwn`, `Forward` | bool | `laneQ' # laneQ` |
| `health`, `n` | `DelegateTurns`, `Tick` | as `answer`'s first three; ticks | `dst'`; every age |
| `refused`, `ok` | `InitBegin`, `InitDelegateReturn` | bool | `pc'["init"]`, the parameter |
| `status` | `InitReturn`, `LaneDeliver`, [`InitBegin`] when refused | status | `slot'` |
| `attached` | `StopEnter`, [`InitBegin`] | bool | `attached'` |
| `first`, `shutdownRan` | `StopEnter` | bool | this call does the work; `shutdownRan'` |
| `laneOpen` | `StopLaneClose` | bool | `laneOpen'` |
| `circuit`, `failures`, `epoch` | `State` | see below, int, int | `st`, compared whole |
| `since` | `State` | ticks | the time in the circuit, against `age` |
| `is` | `Status` | status | `slot` |
| `n` | `Evaluating` | int | the callers at "evaluating" and `orphan`, counted |

A circuit is written with all its fields: `{"kind":"HalfOpen","probing":true,"reason":"none","stale":false,"successes":0}`.
`kind` is `Closed`, `Open` or `HalfOpen`, `reason` is `Failures`, `External` or `Polled` when open.

A status is the `ProviderState` the SDK reports.

## 2. Action-to-code mapping

### 2.1 Where the records come from

| Place | What it is |
|---|---|
| ticker | the `Ticker` given to the test's constructor (`private[extras]`, CBP:510-519). The stack tells which method reads it |
| delegate | an `EventProvider` of the test: entry and exit of `getState()`, the evaluation, `initialize()` and `shutdown()`; `emit()` |
| executor | an `ExecutorService` put around the lane's own by reflection (`State.Running.ex`, OE:102-104) |
| callback | the wrapper's attachment on the delegate, wrapped in the package `dev.openfeature.sdk` (EP:116-118) |
| listener | the SDK's `EventProviderListener` on the wrapper, wrapped in the same way (EP:113-115) |
| driver | the test's own calls |
| debugger | `BreakerWatch`, in watched runs only: it stops the thread at `get` and `compareAndSet` of `stateRef` and of `lastStateCheckAt`, at the lane's `enqueue`, at the entry of `protect`, after the `monitorenter` of `onDelegateEvent`, and where `initialize()` calls the delegate's. The recorder then runs on the stopped thread |

### 2.2 Step records

The record is one step of the action of the same name, somewhere in its interval. "Last" is the end of the thread's previous
record. The first table has the records of every run. In a watched one `Protect` is recorded at the entry of `protect`. The
debugger also stops the thread before each read of `stateRef` and `lastStateCheckAt`, so `CheckDelegateState`, `SignalRead`, `AcquireRead` and `RecordRead` begin there instead of at
last, and every one of those reads has a record. `EmitOwn` and `Forward` begin before `enqueue`, and also have a record when the
lane is closed.

| Event | Code | Interval | Place |
|---|---|---|---|
| `Protect` | CBP:319 | the instant before the call | driver |
| `CheckDelegateState` | CBP:452-453 | from last to the read of the ticker | ticker |
| `DoCheckDelegateState` | CBP:439, :463 | around the delegate's `getState()` | delegate |
| `SignalRead` | CB:310, read again for :318 | from last to `trip`'s read of the ticker. Only for a trip of a circuit that is not open | ticker |
| `AcquireRead` | CB:153, :173, :179, :160 | from last to the last read of the ticker in `probeFrom` or `acquire`. Only for a circuit that is not closed | ticker |
| `EvaluateStart` | CBP:352-366 | from last to the entry of the delegate's `get*Evaluation` | delegate |
| `EvaluateReturn` | CBP:371-396 | from the end of the delegate's evaluation to the next thing the call does | delegate; ticker, executor or driver |
| `EvaluateTimeout`, `EvaluateInterrupted` | CBP:358-359, :366 | from the delegate's entry to the next thing the call does | the same; the cause of the `GeneralError` tells which |
| `OrphanReturn` | CBP:357 | around the end of the delegate's evaluation | delegate |
| `RecordRead` | CB:192, :290 | from the end of the evaluation to `recordFailure`'s read of the ticker. Only when it opens the circuit | ticker |
| `EmitOwn` | CBP:372, :375, :392, OE:57 | from last until the executor has taken the task | executor |
| `DelegateEmit` | EP:97-125 | around `emit()` | delegate |
| `Forward` | CBP:219, OE:57 | from last until the executor has taken the task | executor |
| `LaneDeliver` | OE:111-113, SM:54-66 | around the state manager's `onEmit` | listener |
| `InitBegin` | CBP:226-229 | from the registration to the delegate's `initialize()` | driver, delegate |
| `InitDelegateEnter`, `InitDelegateReturn` | CBP:231, :236 | the entry; from there to its end | delegate |
| `InitReturn` | SM:31, :36, :41 | from last until the registration returns | driver |
| `StopEnter`, `StopLaneClose` | CBP:257, OE:78-86 | both from the call until the executor is shut down. A later call: until it returns | executor, driver |
| `StopDrain` | OE:88 | from last until `awaitTermination` returns true | executor |
| `StopDelegateEnter`, `StopDelegateReturn` | CBP:259 | the entry of the delegate's `shutdown()`; from there to its end | delegate |
| `StopSuper` | CBP:260 | from last until the call returns | driver |
| `DelegateTurns`, `Tick` | none | around the change | driver |

Only in watched runs, all from the debugger:

| Event | Code | Interval |
|---|---|---|
| `CheckDelegateStateCas` | CBP:454 | around the `compareAndSet` |
| `SignalCas` | CB:313, :315, :318, :337, :353 | around the `compareAndSet` |
| `AcquireCas` | CB:161 | around the `compareAndSet` |
| `RecordCas` | CB:217, :222, :225, :254, :258, :285, :288 | around the `compareAndSet` |
| `OnDelegateEvent` | CBP:204 | from last until the thread has `emissionLock` |
| `IsClosed` | CB:366 | around `get` |

### 2.3 Check records

No step: a condition on the state at that point.

| Event | Where | Condition |
|---|---|---|
| `State` | `breaker.stateRef.get()`: when an evaluation starts, after a call and a callback, and from `test` | the circuit, its time, the failure count and the epoch are `st`'s and `age`'s |
| `Status` | `client.getProviderState` | `slot` |
| `Evaluating` | the delegate, asked by `test` | the evaluations it has are the callers' and the abandoned ones |
| `Return` | the call has returned | the caller is idle |
| `CallbackEnd` | the callback has returned | the emitter is idle |
| `EmitDropped` | `emit()` returned `Awaitable.FINISHED`, or refused the event because the delegate has been stopped | the channel is detached |
| `StopEnd` | `shutdown()` has returned | the call has returned |

`State` is what makes the check strong. The epoch counts the transitions, so a trace with a transition too many or too few is
rejected, silent ones included.

### 2.4 Silent steps: the observability finding

Without a debugger these steps leave nothing that a test can see. In a free-running run `Trace.tla` takes them between the
records of their thread, when a later record needs them. In a watched run it takes none of them but `InitAgain`, which is no code
of the wrapper's.

| Step | Code | What a trace shows of it |
|---|---|---|
| `CheckDelegateStateCas` | CBP:454 | a `DoCheckDelegateState` follows, or not |
| `SignalRead`, but for a trip of a circuit that is not open | CB:310, :334, :350 | the next `State` |
| `SignalCas` | CB:313, :315, :318, :337, :353 | the epoch of the next `State`; a second `SignalRead` if a trip lost |
| `AcquireRead` of a closed circuit | CB:153-155 | an `EvaluateStart` without an `AcquireRead` |
| `AcquireCas` | CB:161 | an `EvaluateStart`, or a second `AcquireRead` if it lost |
| `RecordRead` that does not open the circuit | CB:192 | the next `State` |
| `RecordCas` | CB:217, :222, :225, :254, :258, :285, :288 | the failure count or the epoch of the next `State`; an `EmitOwn` |
| `OnDelegateEvent`: taking `emissionLock` | CBP:204 | the `Forward` or the `CallbackEnd` |
| `IsClosed` | CBP:209, CB:366 | a `Forward` follows, or not |
| `Forward` on a closed lane | OE:97-100 | a `CallbackEnd` without a `Forward` |
| `InitAgain` | PSA:52-53 | a second `InitBegin` |

Why they cannot be seen:

1. **Every `compareAndSet` on the breaker's state.** `stateRef` is a `private[extras] val` holding an `AtomicReference`, whose
   `get` and `compareAndSet` are final, so a test can read it but not put a recording one in its place.
2. **A close by a poll.** It emits no event, writes no log and reads no ticker. Only a snapshot of `stateRef` before and after
   shows it. An operator cannot see it either, which is D-1.
3. **The gap between `reset()` and `isClosed`** (CBP:209), where D-2 happens. Neither reads the ticker, so no test can hold a
   thread there. `HoldAtIsClosed.java` does it with a debugger, on the unmodified classes.
4. **The gap between `lifecycleLock` and the delegate's `initialize()`** (CBP:229-231), where the new path to #1141 is.

A hook in main code would close all four, for example a `private[extras]` function called after each transition. The guidance
excludes that for this run.

The harness sees these steps with a debugger, on the unmodified classes and in a JVM started for it. That fills the traces, but it
does not answer the finding: neither the library's own tests nor whoever operates it can see them.

### 2.5 For the coverage count

`base.tla` has 35 actions. Left out are the four with no code behind them:

| Left out | Why |
|---|---|
| `Tick` | time passes |
| `DelegateTurns` | the delegate's health changes, outside the wrapper |
| `InitAgain` | the caller's thread gets ready for a second `initialize()`; the call itself is the next `InitBegin` |
| `Done` | model bookkeeping |

The 31 that remain all have records in the watched runs, made while the code took the step. `../harness/trace-coverage.md` counts
only those. A step that `Trace.tla` puts in covers nothing, so the free-running runs add no action to the count: they are there for
the orders that no debugger slows down.

### 2.6 Variables that are not compared

- Ghosts: `probes`, `staleAllowed`, `outdated`, `lateOutcome`, `interruptCounted`, `liveTaken`, `openedBy`, `heard`, `owed`,
  `decided`, `disorder`, `emitted`, `ended`, `before`, `sent`, `sentLate`, `initLate`. `base.tla` derives them from the steps.
- Where a thread is: `pc`. The record's event says it.
- `callAge`: ZIO's timeout keeps the evaluation's age, and `EvaluateTimeout` says when it struck.
- `dinit` and `dshut`: where the delegate is in its own `initialize()` and `shutdown()`. The records are those calls.
- `permit.kind`, `result.by` and `ev.id`, which the code's values do not have.

What a thread holds between two steps is compared where the code uses it: `snap` as `read`, `stamp` as `at` and `since`, `gate` as
`won`, `op` and `result` as `via`, `ev` as `kind`, `permit` as `permit`. `lock` is compared as `locked`, and `laneQ` as `accepted` and
`kind`. A free-running run has less: only `at`, `takes`, `outcome` and `accepted` of these.

## 3. Special considerations

### 3.1 Acceptance

A trace is accepted when some order of the overlapping records is a behaviour of `base.tla`. `Trace.cfg` checks that with
`POSTCONDITION TraceMatched`, on one worker. Do not add a temporal `<>(all consumed)`: orders that did not happen end early, so
it would reject accepted traces.

```sh
JSON=$PWD/../traces/takeover.ndjson java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC -config Trace.cfg Trace.tla
```

- Accepted: `Model checking completed. No error has been found.`
- Rejected: `TRACE REJECTED: records consumed <k> of <n>`, and the postcondition is reported false. Specular's
  `run_trace_validation` answers `status: "success"` for the first and `status: "error"` for the second, with that line in
  `raw_output`. Both were tried.
- To see where a rejected trace stuck, copy `Trace.cfg`, set `Stuck = <k>` and add `INVARIANT NotStuck`. TLC then shows a state
  that consumed `k` records.
- An event `Trace.tla` does not know is named in the output, and the trace is rejected. A record without all its fields stops
  TLC.
- `JSON` must be an absolute path or relative to where TLC runs. Without it the file is `../traces/trace.ndjson`.

`Trace.cfg` checks the invariants that hold on every run. The Scenario invariants are left out, because the code breaks them.

### 3.2 The recorder

`../harness/src/` has it (`BreakerTrace.scala`), the debugger (`BreakerWatch.scala`), the runs (`BreakerScenarios.scala`) and the
spec that records them. `../harness/run.sh` does all of it.

Rules it follows, which a change has to keep:

- An interval must contain the step. A read of the ticker comes **after** the read of `stateRef` that led to it, so without a
  debugger its record starts at the thread's previous record. A start that is too late, or an end that is too early, gives false
  rejections, and only in runs that race.
- The lane's executor must be in place before the first emission: start the lane early and wrap it.
- The callback's wrapper has to be put on after every `attach`, so at each entry of the delegate's `initialize()`, and under
  `lifecycleLock`. Otherwise a `shutdown()` at that moment finds nothing to detach, or has its detachment undone.
- A field that another thread can change after the step must not be read later than the step. `attached` of `InitBegin` is left out
  when a `shutdown()` has come in between.
- The ticker is also read for the text of a rejection (CBP:327). That read is no step.
- After a timeout, the evaluation's end belongs to `orphan <n> of <caller>`, not to the caller, who may be in its next call.

The recorder of the fixtures is needed only to make those again. `BreakerRecorder.scala` belongs in `extras/src/test/scala`, and its
`main` takes a directory and the names of the scenarios. `HoldAtIsClosed.java` runs it under a debugger for `held-ready`, and
`alter.py <directory>` makes the `reject-*` files from the `accept-*` ones:

```sh
java HoldAtIsClosed.java "<absolute class path>" "zio.openfeature.extras.BreakerRecorder <directory> held-ready"
```

### 3.3 Holding a step

| Finding | Hold | Then |
|---|---|---|
| D-1 | a probe inside the delegate | another caller polls ERROR; let the probe fail; the delegate recovers; a call polls READY |
| D-2 | the emitter's thread at `isClosed` | a call polls ERROR; let go; the delegate recovers; a call polls READY |
| D-3 | nothing | `getState()` says ERROR, and a call polls; at startup, before `initialize()` |
| D-3 | nothing | the delegate emits ERROR inside its `initialize()` |
| D-3 | a probe that has closed the circuit, before it enqueues its READY | a call polls ERROR; let go |
| D-4 | the evaluation inside the delegate | interrupt the caller's thread; `failureThreshold` times |
| D-5 | nothing | `initialize()` throws; repeat it with `ProviderStateAccess.retryFailedInit` |
| D-6 | the delegate's `shutdown()` | call `shutdown()` again |
| D-6 | the lane before a delivery | call `shutdown()` twice; let go once the second call has returned |
| path to #1141 | `initialize()` before it calls the delegate's | call `shutdown()`; let go |

The recorder's `hold(tid, step)` does the holding. In a watched run it can stop a thread before any read or `compareAndSet` of
`stateRef` and `lastStateCheckAt`, before `EmitOwn`, `Forward` and `InitDelegateEnter`, and in any run the lane before a
`LaneDeliver`. `takeover` stops a failed probe before its `compareAndSet`, which also holds `emissionLock` meanwhile.
`hold(tid, "nanos in probeFrom")` stops a caller between its read of the circuit and its read of the ticker.

### 3.4 Traces and fixtures

`../traces/` has one trace for each of the 40 runs, 32 of them watched. Two commands check them:

- `python3 ../harness/trace_coverage.py` validates all of them, and counts what they cover in `../harness/trace-coverage.md`.
- `python3 ../harness/trace_coverage.py --fields` alters each compared field in one record, and expects every copy to be rejected.

The runs without an order come out differently each time. The present `Trace.tla` accepts all of 612 repeated recordings of these
40 runs. Of those, 40 were made on JDK 17, 40 on JDK 25 and 40 with Scala 2.13, the rest on JDK 21 with Scala 3. The largest
searches are those of `first-calls` (6 callers and `initialize()` at once), with up to about 106,000 states and 15 s. With 8 callers
`burst` went up to 358,505 states and 66 s, so it has 6.

`python3 basecheck.py <tla2tools.jar> traces` checks the fixtures, and has to pass after any change of `Trace.tla`. It needs
`CommunityModules-deps.jar` beside `tla2tools.jar`.

- 13 recordings, all accepted: `ordinary`, `takeover`, `timed-out`; `silent-close` (D-1), `held-ready` (D-2), `silent-open` and
  `silent-open-init` (D-3), `interrupted` (D-4), `reinitialized` (D-5), `second-shutdown` (D-6); and three free-running ones,
  `contended-6`, `-9` and `-19`.
- 14 copies with one fact altered, all rejected at that fact. The first line of each says which.
- 10 checks of what the recordings of the findings break, and that the others break nothing (Section 3.5).

### 3.5 Confirming a finding from a trace

Add one of these to a copy of `Trace.cfg` as an `INVARIANT`. Its violation means that an accepted order ends in a state that
breaks the Scenario invariant.

| Operator | Finding | Violated on |
|---|---|---|
| `EndClosedIsReported` | D-1, D-2 | `silent-close`, `held-ready` |
| `EndOpenIsReported` | D-3 | `silent-open`, `silent-open-init`, `error-during-init`, `late-ready` |
| `EndInterruptedNeverCounts` | D-4 | `interrupted` |
| `EndInitClosesItsOwnTrip` | D-5 | `reinitialized` |
| `EndShutdownWaits` | D-6 | `second-shutdown` |
| `EndNothingForwardedLate` | D-6 | `late-delivery` |

`ordinary`, `takeover` and `timed-out` break none of them. The runs without an order break some by chance, and the last table of
`trace-coverage.md` says which.

### 3.6 Not recorded

- `initialize(context, domain)` (CBP:245). It goes through the same `doInitialize`.
- The cases for `VirtualMachineError` and `LinkageError` (CBP:387-390). Neither gets there: the fiber wraps a `LinkageError`, and ZIO
  ends the JVM on a `VirtualMachineError` (`modeling-brief-environment.md`, Section 2).
- D-7, D-8 and D-9, which `base.tla` does not model.

### 3.7 Where the code and the specs differ

**The two reads.** `acquire`, `trip`, `recordFailure` and the poll's gate read their state first and the ticker after it (CB:153 and
:173, :310 and :318, :192 and :290, CBP:452 and :453). `base.tla` takes both in one step. In a trace that step is the read of the
state, and `at` may be ahead of the clock there by the ticks begun before the record ended (`ReadsClock`).

In `acquire` the deadline can also pass between the two while the circuit changes. The caller then goes on to a `compareAndSet`,
loses it and decides again, where `base.tla` turns it away. `Trace.tla` has a step for that (`LateForSlot`), and `late-clock` takes it
in every recording: with `resetTimeout`, and with `probeTimeout`. `base.tla` loses no behaviour of the circuit by it. A caller there
that reads once, but later, does the same to the circuit and gets the same answer.

**Runs `Trace.tla` rejects although the code allows them:**

- A lane that does not empty within 3 s (OE:88): there is no `StopDrain` then. `base.tla` assumes `NoDrop`.
- A provider that reports ERROR with the code `PROVIDER_FATAL`: the SDK's status is FATAL then, and `base.tla` has ERROR.
- Two wrappers in one trace, such as nested breakers. Each needs a trace of its own.
- An interrupted evaluation that is still running when `Evaluating` is recorded. `base.tla` counts it as over when its caller goes on.
- A caller that times out again while the delegate still has its earlier evaluation. `base.tla` has one `orphan` for each caller.
- A `DelegateTurns` to the health the delegate already has.
