# Validation changelog: zio-openfeature, the Optimizely provider

Every change to the specification, the configurations or the harness made while validating, in order. P, F and O are the source files named at the top of `base.tla`; D-n are rows of `../modeling-brief.md` § 6.2.

## Round 1 - Trace Validation

- 84 of 84 traces accepted against the unchanged specification; every kind of wrong record tried by `harness/audit.py falsify` is refused (129 of 129).
- [fix-harness] `harness/audit.py:308`: the trace named for an action in `trace-coverage.md` depended on set order when two traces had the same length. Ties are now broken by name. No trace, count or verdict changes.

## Round 1 - Model Checking

- `MC.cfg`: no violation. 20,547,459 distinct states, depth 98, search complete in 4 min 39 s (`output/MC_run1.out`).
- No change to `base.tla`, `MC.tla`, `Trace.tla` or a configuration was needed, so round 1 converged and bug hunting began. Hunting led to one change of the specification, which made a second round necessary:
- [fix-spec] SdkBlockingTimeout: the guard `~Owning` is removed (Case B). It left out that the SDK's blocking timeout can also pass in a factory-built provider: inside P:188, when `blockingTimeout` is shorter than the time that the SDK needs for `PollingProjectConfigManager:136`. Every positive value is a valid setting (`docs/optimizely.md:202`). Found while checking the root cause of bug 18 against the code.

## Round 2 - Trace Validation

- 84 of 84 traces accepted (5,607 records), 129 of 129 wrong records refused, 94 of 95 actions covered. `harness/trace-coverage.md` describes this specification.

## Round 2 - Model Checking

- `MC.cfg`: no violation. 20,547,459 distinct states, depth 98, search complete in 5 min 3 s (`output/MC_run2.out`), the same numbers as in round 1.
- Ten of the twelve complete safety searches of the hunting configurations were repeated, with the same numbers of states. The two large ones, `s2_cycles` and `s2_cycles_events`, were not: their client is caller-managed, so the removed guard was always true there.
- No further change was needed: round 2 converges.

## Bug Hunting

- All 16 `MC_hunt_*.cfg` were run by BFS, and every search finished: no simulation was needed. After a violation the search went on with that property switched off. Details are in `bug-report.md`.
- [bug] SdkInitializeReturned: `initialize()` returns normally after a shutdown, so the SDK reports READY over a closed provider (Bug 1, D-3, `NoFalseReady`)
- [bug] InterruptInitialize: After an unexpected exception from `initialize()`, every retry does nothing and the SDK reports READY (Bug 2, D-7, `RetryNotSilent`)
- [bug] HandlerReadCurrent: A change back to the revision captured at READY is not announced (Bug 3, D-1, `EveryServedChangeAnnounced`)
- [bug] ExecuteUnusable: An answer without a usable datafile counts as a successful fetch, so the provider stays READY or leaves STALE (Bug 4, D-2, `StalenessHonest`)
- [bug] CloseEventProcessorPutStop: A second `shutdown()` blocks forever while evaluations go on (Bug 5, D-19, `ShutdownTerminates`)
- [bug] TrackOffer, TrackReadConfig: `track()` during the close loses the conversion silently or throws a raw `IllegalStateException` (Bug 6, D-17, `TrackHonest`)
- [bug] DecideDecide: An evaluation during the close can answer GENERAL instead of PROVIDER_NOT_READY (Bug 7, D-18, `EvaluationAnswer`)
- [bug] InitializeStoreReady: READY can be visible after `shutdown()` has returned (Bug 8, D-6, `NeverReadyAfterShutdown`)
- [bug] StartWatchdogSchedule: A shutdown while the watchdog starts makes `initialize()` throw a raw `RejectedExecutionException` (Bug 9, D-4, `NoRejectedExecution`)
- [bug] InitializeCallIsValid: A shutdown just before the `isValid` check makes `initialize()` throw a raw "Connection pool shut down" (Bug 10, D-5, `NoClosedClientError`)
- [bug] ShutdownOpenLatch: With a caller-managed client, `shutdown()` does not end the wait inside `isValid` (Bug 11, D-16, `WaitReleasedByShutdown`)
- [bug] TickEmitStale, TickEmitReady: The watchdog can emit STALE or READY after `shutdown()` has returned (Bug 12, D-8, `NoEventAfterShutdown`)
- [bug] HandlerEmit: The datafile handler can emit CONFIGURATION_CHANGED after `shutdown()` has returned (Bug 13, D-9, `NoEventAfterShutdown`)
- [bug] Deliver: An event emitted before `shutdown()` returns can be delivered after it (Bug 14, D-10, `NoDeliveryAfterShutdown`)
- [bug] Deliver: Events can be delivered out of order and leave the SDK at STALE over a provider that is READY (Bug 15, D-11, `SdkStateFollows`)
- [bug] Deliver: CONFIGURATION_CHANGED can reach the client before PROVIDER_READY (Bug 16, D-31, `ChangeNotBeforeReady`)
- [bug] InitializeResetClock: READY restarts the staleness clock, so STALE comes late for an old datafile (Bug 17, D-24, `StalenessHonest`)
- [bug] InitializeReadRevision: If READY captures no revision, no later change is ever announced (Bug 18, not in the ledger, `EveryServedChangeAnnounced`)
- [bug] AbortForShutdownTakeHandle: An overtaken `initialize()` carries on inside the next cycle of a caller-managed provider (Bug 19, D-12, `HandlerRemovedOnce`)
- [bug] ShutdownStoreState: The rest of an old `shutdown()` ends the next cycle and leaves a running provider NOT_READY (Bug 20, D-13, `CycleIsolation`)
- [bug] HandlerEmit: A handler of an earlier cycle can emit a change in the next cycle (Bug 21, D-14, `NoCrossEvent`)
- [bug] InitializeReadLatch: A handler of an earlier cycle can release the next cycle's wait (Bug 22, not in the ledger, `LatchIsolation`)
- [bug] InitializeStoreHandle: A handler stays registered for good when a retry after an interrupted start meets `shutdown()` (Bug 23, not in the ledger, `HandlerRemovedOnce`)
- New file `MCRows.tla`: filters that ask about one way of breaking a property, so that each way gets a counterexample of its own, and one constraint, `DeadlineBeforeStart`. It extends `MC.tla` and changes no step of the model.
- Two more complete searches back the answers to questions 2, 3 and 4 in `bug-report.md`, both without a violation: `output/MC__CycleIsolation_NeverStaleAfterShutdown.out` (bounds of `MC.cfg`, 20,547,459 states) and `output/MC_hunt_s4_events__NeverStaleAfterShutdown.out` (260,177 states).
- New files in `output/cfg/`: the configurations of the extra runs. Their first lines name the source file, the properties and every changed bound.
- Comments and notes only: `MC_hunt_s5_gate.cfg` (what `MaxBlockingTimeout = 1` would show); `brief-coverage.md` § 2 (`s7_close_live` has 43,955 states, not 37,100) and § 8 (the three new bugs have been driven on the instrumented code); `instrumentation-spec.md` § 3.5 (bug 18 also affects factory-built providers).

## Result

Converged in 2 rounds. Bug hunting: 23 bugs found.
