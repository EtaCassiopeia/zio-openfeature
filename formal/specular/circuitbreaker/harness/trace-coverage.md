Real coverage: 31/31 (100.0%); 24/31 without event-only actions

Written by `python3 formal/specular/circuitbreaker/harness/trace_coverage.py` from the 40 traces in `traces/`. `Trace.tla` accepts all of them, from the first record to the last. An action counts only from the 32 watched runs: there a debugger stops the unmodified classes where no test can stand, and the trace spec infers no step of the code. `--fields` checks that each compared field is compared: TLC has to reject a copy in which it was changed.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|---|---|---|---|
| `Protect` | event only | debugger: entry of `protect` (CBP:319). 169 records, in `contended-watched-2`, `contended-watched-1` and 28 more | writes only `pc` |
| `CheckDelegateState` | covered | debugger: `lastStateCheckAt.get` returns (CBP:452); the `Ticker` (CBP:453). Compared: `last`, `at`. 194 records, in `contended-watched-2`, `contended-watched-1` and 28 more |  |
| `CheckDelegateStateCas` | covered | debugger: `lastStateCheckAt.compareAndSet` returns (CBP:454). Compared: `won`, `now`. 97 records, in `polls`, `burst-watched` and 28 more |  |
| `DoCheckDelegateState` | covered | delegate: around its `getState()` (CBP:439). Compared: `answer`. 84 records, in `polls`, `no-deadlines` and 29 more |  |
| `SignalRead` | covered | debugger: `stateRef.get` returns (CB:310, :334, :350); the `Ticker` (CB:318). Compared: `read`, `via`, `locked`, `at`. 106 records, in `polls`, `lost-swaps` and 29 more |  |
| `SignalCas` | covered | debugger: `stateRef.compareAndSet` returns (CB:313, :315, :318, :337, :353). Compared: `won`, `locked`, `to`. 41 records, in `polls`, `lost-swaps` and 17 more |  |
| `AcquireRead` | covered | debugger: `stateRef.get` returns (CB:153); the `Ticker` (CB:173, :179, :160). Compared: `read`, `at`, `takes`. 178 records, in `contended-watched-2`, `contended-watched-1` and 28 more |  |
| `AcquireCas` | covered | debugger: `stateRef.compareAndSet` returns (CB:161). Compared: `won`, `to`. 34 records, in `burst-watched`, `half-open-calls` and 13 more |  |
| `EvaluateStart` | event only | delegate: entry of its `getBooleanEvaluation` (CBP:356, :363). 103 records, in `ordinary`, `contended-watched-1` and 25 more | writes only `pc` |
| `EvaluateReturn` | covered | delegate and caller: how the call ended (CBP:371-384); then `via` of `RecordRead`. Compared: `outcome`. 97 records, in `ordinary`, `contended-watched-1` and 24 more |  |
| `EvaluateTimeout` | covered | caller: the cause is ZIO's timeout (CBP:352-360); delegate: still busy or not. Compared: `goesOn`. 3 records, in `timed-out`, `abandoned-probe` |  |
| `EvaluateInterrupted` | covered | caller: its thread was interrupted (CBP:366), and the cause says so; then `recordFailure`, seen as `via` of `RecordRead`. Compared: `RecordRead.via`. 3 records, in `interrupted` |  |
| `OrphanReturn` | covered | delegate: the end of an evaluation that had timed out. Compared: `of`. 2 records, in `abandoned-probe`, `timed-out` |  |
| `RecordRead` | covered | debugger: `stateRef.get` returns (CB:192); the `Ticker` (CB:290). Compared: `read`, `via`, `permit`, `locked`, `at`. 107 records, in `ordinary`, `contended-watched-1` and 25 more |  |
| `RecordCas` | covered | debugger: `stateRef.compareAndSet` returns (CB:217, :222, :225, :254, :258, :285, :288). Compared: `won`, `locked`, `to`. 60 records, in `ordinary`, `half-open-calls` and 16 more |  |
| `EmitOwn` | covered | debugger: `enqueue` (CBP:478, :481); the lane's executor (OE:57). Compared: `kind`, `accepted`. 32 records, in `half-open-calls`, `ordinary` and 14 more |  |
| `DelegateEmit` | covered | delegate: around its `emit()`. Compared: `kind`. 25 records, in `ordinary`, `polls` and 10 more |  |
| `OnDelegateEvent` | covered | debugger: after the `monitorenter` of `onDelegateEvent` (CBP:204). Compared: `kind`, `locked`. 25 records, in `ordinary`, `polls` and 10 more |  |
| `IsClosed` | covered | debugger: `stateRef.get` returns (CB:366). Compared: `read`, `locked`. 7 records, in `ordinary`, `held-ready` and 4 more |  |
| `Forward` | covered | debugger: `enqueue` (CBP:219); the lane's executor (OE:57). Compared: `kind`, `accepted`. 23 records, in `ordinary`, `polls` and 10 more |  |
| `LaneDeliver` | covered | listener: around the SDK's `onEmit` for the wrapper, on the lane's emission (OE:112). Compared: `kind`, `status`. 53 records, in `ordinary`, `stale-half-opens` and 20 more |  |
| `InitBegin` | covered | delegate: entry of its `initialize()`, or the caller when refused (CBP:226-229). Compared: `refused`, `attached`, `status`. 33 records, in `reinitialized`, `abandoned-probe` and 30 more |  |
| `InitDelegateEnter` | event only | delegate: entry of its `initialize()` (CBP:231). 32 records, in `reinitialized`, `abandoned-probe` and 29 more | `dinit` is the delegate's call itself |
| `InitDelegateReturn` | covered | delegate: end of its `initialize()` (CBP:231, :236). Compared: `ok`. 32 records, in `reinitialized`, `abandoned-probe` and 29 more |  |
| `InitReturn` | covered | caller: the registration has returned. Compared: `status`. 32 records, in `reinitialized`, `abandoned-probe` and 29 more |  |
| `StopEnter` | covered | the lane's executor is shut down, or the call has returned (CBP:257). Compared: `first`, `shutdownRan`, `attached`. 11 records, in `late-delivery`, `second-shutdown` and 5 more |  |
| `StopLaneClose` | covered | the lane's executor is shut down (CBP:258, OE:78-86). Compared: `laneOpen`. 7 records, in `late-delivery`, `ordinary` and 5 more |  |
| `StopDrain` | event only | the lane's executor has terminated (OE:88). 7 records, in `late-delivery`, `ordinary` and 5 more | writes only `pc` |
| `StopDelegateEnter` | event only | delegate: entry of its `shutdown()` (CBP:259). 7 records, in `late-delivery`, `ordinary` and 5 more | `dshut` is the delegate's call itself |
| `StopDelegateReturn` | event only | delegate: end of its `shutdown()` (CBP:259). 6 records, in `late-delivery`, `ordinary` and 4 more | `dshut` is the delegate's call itself |
| `StopSuper` | event only | caller: `shutdown()` has returned (CBP:260). 6 records, in `late-delivery`, `ordinary` and 4 more | writes only `pc` |
| `Tick` | excluded | | Time passes |
| `DelegateTurns` | excluded | | The delegate's health changes, outside the wrapper |
| `InitAgain` | excluded | | The caller's thread gets ready for a second `initialize()`; the call itself is the next `InitBegin` |
| `Done` | excluded | | Bookkeeping of the model |

Every run drives the real `CircuitBreakerProvider`: registered with the SDK, called through its `getBooleanEvaluation` and `shutdown()`, and through what its delegate says and emits. The delegate, the `Ticker` and the callers are the test's; they cover nothing themselves. The faults are real ones: the delegate throws or blocks, the evaluation timeout strikes, the caller's thread is interrupted.

## Unobservable Fields

| Field | Why it has no code counterpart |
|---|---|
| `probes`, `staleAllowed`, `outdated`, `lateOutcome`, `interruptCounted`, `liveTaken`, `openedBy`, `heard`, `owed`, `decided`, `disorder`, `emitted`, `ended`, `before`, `sent`, `sentLate`, `initLate` | Ghosts: records that only the invariants use |
| `pc` | A thread's place in the code. The record's event says where it is |
| `callAge` | The evaluation's age is kept by ZIO's timeout, not by the wrapper. `EvaluateTimeout` says when it struck |
| `dinit`, `dshut` | Where the delegate is in its own `initialize()` and `shutdown()`. The records are those calls |
| `permit.kind`, `result.by`, `ev.id` | Parts of the model's records that the code's values do not have: a permit is an epoch, an outcome is the method called, an event has no number |

What a thread holds between two steps is compared where the code uses it: `snap` as `read`, `stamp` as `at` and `since`, `gate` as `won`, `op` and `result` as `via`, `ev` as `kind`, `permit` as `permit`.

## Bug-Relevant Paths

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|---|---|---|
| Scenario 1 | A probe held for longer than `probeTimeout` loses its slot to the next caller, and its late outcome does nothing. `traces/takeover.ndjson` |  |
| Scenario 1 | The same for a probe the timeout has abandoned; the delegate answers later still. `traces/abandoned-probe.ndjson` |  |
| Scenario 1 | Callers that read the same open circuit race for the one slot. `traces/probe-queue.ndjson`, `traces/burst-watched.ndjson` |  |
| Scenario 1 | `resetTimeout`, then `probeTimeout`, passes between a caller's read of the circuit and its read of the clock, and the circuit closes meanwhile. `traces/late-clock.ndjson` |  |
| Scenario 2 | A call times out: the delegate stops at the interrupt, or goes on and answers to no effect. `traces/timed-out.ndjson` |  |
| Scenario 2, D-4 | A caller's thread is interrupted. `traces/interrupted.ndjson`, which ends in a state that breaks `EndInterruptedNeverCounts` |  |
| Scenario 3, D-1 | A poll re-opens the half-open circuit, and the next one closes it. `traces/silent-close.ndjson`, which ends in a state that breaks `EndClosedIsReported` |  |
| Scenario 3, D-2 | A poll trips the breaker between a READY event's `reset()` and its `isClosed`. `traces/held-ready.ndjson`, which ends in a state that breaks `EndClosedIsReported` |  |
| Scenario 3, D-3 | A poll opens the circuit in service or at the end of `initialize()`, an ERROR comes while the delegate initializes, or a poll falls between a closing and its READY. `traces/silent-open.ndjson`, `traces/silent-open-init.ndjson`, `traces/error-during-init.ndjson`, `traces/late-ready.ndjson`, which end in a state that breaks `EndOpenIsReported` |  |
| Scenario 4 | Events of the delegate wait for `emissionLock` while the breaker's own emission is on its way. `traces/lock-queue.ndjson` |  |
| Scenario 5, D-5 | `initialize()` fails, is repeated and succeeds. `traces/reinitialized.ndjson`, which ends in a state that breaks `EndInitClosesItsOwnTrip` |  |
| Scenario 6, D-6 | A second `shutdown()` returns while the first is inside the delegate's. `traces/second-shutdown.ndjson`, which ends in a state that breaks `EndShutdownWaits` |  |
| Scenario 6, D-6 | An event is delivered after a second `shutdown()` has returned. `traces/late-delivery.ndjson`, which ends in a state that breaks `EndNothingForwardedLate` |  |
| Scenario 6, path to #1141 | `shutdown()` falls between `initialize()`'s check and its call of the delegate's. `traces/shutdown-during-init.ndjson` |  |
| Scenario 6 | `shutdown()` from two threads while `initialize()` and the first calls run. `traces/start-and-stop.ndjson`, `traces/start-and-stop-watched.ndjson` |  |
| Callers, `compareAndSet`, events and polls | An outcome, an event and the gate each lose their `compareAndSet` to a poll. `traces/lost-swaps.ndjson` |  |
| `emissionLock` and the lane against `shutdown()` | An event finds the lane closed. `traces/late-delivery.ndjson` |  |
| `emissionLock` and the lane against `shutdown()` | `shutdown()` from two threads in the middle of calls, polls and events. `traces/stopped.ndjson`, `traces/stopped-watched.ndjson` |  |

D-7, D-8 and D-9 are `CR` rows: a bound that is missing, an `Error` that passes through and a duration that overflows. The model has no step for them.

## Overlap

The runs in which nothing orders the threads. The harness guide asks for a trace in which 20% of the pairs of records of different threads overlap; the busiest here is `first-calls` with 17.4%. A record covers one step of a call, so even calls that run side by side for all their time overlap in about two pairs of every seven, and the records before and after them in none. What the overlap asks of TLC shows in the states: a trace whose order is fixed has one more than records.

| Trace | Overlapping pairs | Records that overlap another thread | Records, states | Lost `compareAndSet`s | Ends in a state that breaks |
|---|---|---|---|---|---|
| `burst` | 10.5% | 62% | 56, 18947 | not recorded |  |
| `burst-watched` | 6.1% | 68% | 73, 590 | 5 `AcquireCas`, 5 `CheckDelegateStateCas` |  |
| `contended-1` | 1.0% | 38% | 104, 189 | not recorded | `EndOpenIsReported` |
| `contended-2` | 1.4% | 49% | 115, 383 | not recorded |  |
| `contended-3` | 2.0% | 61% | 132, 2217 | not recorded |  |
| `contended-4` | 1.9% | 49% | 132, 1930 | not recorded |  |
| `contended-watched-1` | 1.3% | 71% | 160, 342 | 1 `RecordCas` | `EndOpenIsReported` |
| `contended-watched-2` | 1.5% | 70% | 189, 590 | 2 `CheckDelegateStateCas`, 1 `SignalCas` | `EndOpenIsReported` |
| `first-calls` | 17.4% | 89% | 56, 104976 | not recorded | `EndOpenIsReported` |
| `first-calls-watched` | 9.1% | 88% | 66, 765 | 5 `CheckDelegateStateCas` | `EndOpenIsReported` |
| `start-and-stop` | 10.3% | 75% | 44, 1243 | not recorded |  |
| `start-and-stop-watched` | 7.4% | 84% | 51, 189 | 3 `CheckDelegateStateCas` |  |
| `stopped` | 1.8% | 61% | 127, 420 | not recorded |  |
| `stopped-watched` | 1.0% | 57% | 189, 437 | 1 `CheckDelegateStateCas` |  |

No thread was held in these runs, so what the last column shows has come about by itself.
