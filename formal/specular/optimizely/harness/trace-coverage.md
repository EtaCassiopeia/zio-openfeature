Real coverage: 94/95 (98.9%); 85/95 without event-only actions

The traces are not kept: `traces/<name>.ndjson` below is what `harness/run.sh` writes to `out/traces/`. D-n numbers are
rows of the run's modeling brief.

Counted by `harness/audit.py` from the 84 traces in `traces/` that `spec/Trace.tla` accepts from the first record to the last. P is `OptimizelyFeatureProvider.scala` at the commit in `patches/BASE`.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|---|---|---|---|
| AbortForShutdownRemove | covered | real `initialize()`, called by the Java SDK; compares `removed`, `handlers` (`traces/shutdown_before_handle.ndjson` and 4 more) | |
| AbortForShutdownStoreState | covered | real `initialize()`, called by the Java SDK; compares `stateRef` (`traces/shutdown_before_handle.ndjson` and 13 more) | |
| AbortForShutdownTakeHandle | covered | real `initialize()`, called by the Java SDK; compares `took`, `notificationHandle` (`traces/shutdown_before_handle.ndjson` and 13 more) | |
| FailInitializeCasFailed | covered | real `initialize()`, called by the Java SDK; compares `won`, `lifecycle` (`traces/sweep_FailInitializeTakeHandle.ndjson` and 8 more) | |
| FailInitializeRemove | covered | real `initialize()`, called by the Java SDK; compares `removed`, `handlers` (`traces/failure_meets_shutdown.ndjson` and 6 more) | |
| FailInitializeStopWatchdogShut | not covered | | The code cannot get there. A watchdog exists only after P:203, and every call of `failInitialize` (P:150, P:184, P:210) comes before that line in the same `initialize()`. An earlier cycle leaves no watchdog either: only a factory-built provider has one, and it is single-use. Tried: a whole `shutdown()` before every step of `initialize()` and `failInitialize` (`traces/sweep_*.ndjson`), retries after failures; two exhaustive runs of the model did not reach it either |
| FailInitializeStopWatchdogTake | covered | real `initialize()`, called by the Java SDK; compares `had`, `watchdogRef` (`traces/sweep_FailInitializeTakeHandle.ndjson` and 8 more) | |
| FailInitializeStoreError | covered | real `initialize()`, called by the Java SDK; compares `stateRef` (`traces/sweep_FailInitializeTakeHandle.ndjson` and 8 more) | |
| FailInitializeStoreNotReady | covered | real `initialize()`, called by the Java SDK; compares `stateRef` (`traces/sweep_FailInitializeTakeHandle.ndjson` and 4 more) | |
| FailInitializeTakeHandle | covered | real `initialize()`, called by the Java SDK; compares `took`, `notificationHandle` (`traces/sweep_FailInitializeTakeHandle.ndjson` and 8 more) | |
| InitializeAddHandlerLock | event only | real `initialize()`, called by the Java SDK; it writes nothing that can be read (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeAddHandlerPut | covered | real `initialize()`, called by the Java SDK; compares `handlers` (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeAwaitReleased | event only | real `initialize()`, called by the Java SDK; it writes nothing that can be read (`traces/shutdown_during_isvalid.ndjson` and 68 more) | |
| InitializeAwaitTimeout | event only | real `initialize()`, called by the Java SDK; it writes nothing that can be read (`traces/sweep_FailInitializeTakeHandle.ndjson` and 8 more) | |
| InitializeCallIsValid | covered | real `initialize()`, called by the Java SDK; compares `threw` (`traces/owner_closes_client.ndjson` and 62 more) | |
| InitializeCasFailed | covered | real `initialize()`, called by the Java SDK; compares `won`, `lifecycle` (`traces/owner_closes_client.ndjson` and 5 more) | |
| InitializeCasFresh | covered | real `initialize()`, called by the Java SDK; compares `won`, `lifecycle` (`traces/owner_closes_client.ndjson` and 83 more) | |
| InitializeCasShutDown | covered | real `initialize()`, called by the Java SDK; compares `won`, `lifecycle` (`traces/old_shutdown_releases_latch.ndjson` and 12 more) | |
| InitializeCheckDatafile | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/abort_removes_handler.ndjson` and 57 more) | |
| InitializeCheckReady | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/interrupted_isvalid.ndjson` and 58 more) | |
| InitializeCheckRegistered | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeCheckWaited | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/shutdown_during_isvalid.ndjson` and 75 more) | |
| InitializeCheckWatchdog | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/initialize_stops_watchdog.ndjson` and 35 more) | |
| InitializeClearRevision | covered | real `initialize()`, called by the Java SDK; compares `initialRevisionRef` (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeIsValidAnswer | covered | real `initialize()`, called by the Java SDK; compares `valid`, `configLatch` (`traces/shutdown_during_isvalid.ndjson` and 59 more) | |
| InitializeNewLatch | covered | real `initialize()`, called by the Java SDK; compares `initLatchRef` (`traces/blocking_timeout.ndjson` and 14 more) | |
| InitializeOpenLatch | covered | real `initialize()`, called by the Java SDK; compares `latch`, `latchOpen` (`traces/shutdown_during_isvalid.ndjson` and 27 more) | |
| InitializeReadLatch | covered | real `initialize()`, called by the Java SDK; compares `latch` (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeReadLifecycle | covered | real `initialize()`, called by the Java SDK; compares `saw` (`traces/owner_closes_client.ndjson` and 20 more) | |
| InitializeReadRevision | covered | real `initialize()`, called by the Java SDK; compares `revision` (`traces/interrupted_isvalid.ndjson` and 58 more) | |
| InitializeResetClock | covered | real `initialize()`, called by the Java SDK; compares `overdue` (`traces/initialize_stops_watchdog.ndjson` and 36 more) | |
| InitializeStopWatchdogShut | covered | real `initialize()`, called by the Java SDK; compares `watchdogShut` (`traces/initialize_stops_watchdog.ndjson` and 2 more) | |
| InitializeStopWatchdogTake | covered | real `initialize()`, called by the Java SDK; compares `had`, `watchdogRef` (`traces/initialize_stops_watchdog.ndjson` and 3 more) | |
| InitializeStoreHandle | covered | real `initialize()`, called by the Java SDK; compares `notificationHandle` (`traces/owner_closes_client.ndjson` and 82 more) | |
| InitializeStoreReady | covered | real `initialize()`, called by the Java SDK; compares `stateRef` (`traces/interrupted_isvalid.ndjson` and 58 more) | |
| InitializeStoreRevision | covered | real `initialize()`, called by the Java SDK; compares `initialRevisionRef` (`traces/interrupted_isvalid.ndjson` and 58 more) | |
| InitializeUndoReady | covered | real `initialize()`, called by the Java SDK; compares `stateRef` (`traces/ready_after_shutdown_caller.ndjson` and 4 more) | |
| InterruptInitialize | event only | real `initialize()`, called by the Java SDK; it writes nothing that can be read (`traces/interrupted_isvalid.ndjson` and 4 more) | |
| SdkBlockingTimeout | covered | real `initialize()`, called by the Java SDK; `configLatch` is compared at the thread's next record (`traces/interrupted_twice.ndjson` and 4 more) | |
| SdkInitialize | covered | real `initialize()`, called by the Java SDK; compares `sdkState` (`traces/owner_closes_client.ndjson` and 83 more) | |
| SdkInitializeReturned | covered | real `initialize()`, called by the Java SDK; compares `sdkState` (`traces/owner_closes_client.ndjson` and 74 more) | |
| SdkInitializeThrew | covered | real `initialize()`, called by the Java SDK; compares `outcome`, `sdkState` (`traces/owner_closes_client.ndjson` and 15 more) | |
| StartWatchdogPublish | covered | real `initialize()`, called by the Java SDK; compares `won`, `watchdogRef` (`traces/initialize_stops_watchdog.ndjson` and 36 more) | |
| StartWatchdogSchedule | covered | real `initialize()`, called by the Java SDK; compares `threw`, `watchdogShut` (`traces/initialize_stops_watchdog.ndjson` and 36 more) | |
| CloseClearListeners | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `handlers` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseCmabClient | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `closed` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseConfigManager | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `closed` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseEventExecutor | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `closed` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseEventHandler | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `closed` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseEventProcessorPutStop | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `eventQueue` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| CloseEventProcessorStopped | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `consumer`, `closed` (`traces/sweep_InitializeCasFresh.ndjson` and 62 more) | |
| CloseEventProcessorTimeout | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `closed` (`traces/close_times_out.ndjson`) | |
| ShutdownOpenLatch | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `latch`, `latchOpen` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ShutdownReadLatch | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `latch` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ShutdownRemove | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `removed`, `handlers` (`traces/shutdown_during_isvalid.ndjson` and 70 more) | |
| ShutdownStopWatchdogShut | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `watchdogShut` (`traces/shutdown_before_schedule.ndjson` and 33 more) | |
| ShutdownStopWatchdogTake | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `had`, `watchdogRef` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ShutdownStoreLifecycle | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `lifecycle` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ShutdownStoreState | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `stateRef` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ShutdownTakeHandle | covered | real `shutdown()`, called by the Java SDK, the scope's finalizer or the test; compares `took`, `notificationHandle` (`traces/sweep_InitializeCasFresh.ndjson` and 82 more) | |
| ExecuteFailed | covered | the SDK's polling thread against WireMock; compares `rejectedStored` (`traces/shutdown_before_handle.ndjson` and 27 more) | |
| ExecuteNotModified | covered | the SDK's polling thread against WireMock; compares `rejectedStored`, `overdue` (`traces/owner_closes_client.ndjson` and 47 more) | |
| ExecuteUnusable | covered | the SDK's polling thread against WireMock; compares `stored`, `rejectedStored`, `overdue` (`traces/page_ends_stale.ndjson` and 4 more) | |
| ExecuteUsable | covered | the SDK's polling thread against WireMock; compares `revision`, `rejectedStored`, `overdue` (`traces/owner_closes_client.ndjson` and 72 more) | |
| HandlerEmit | event only | the SDK's polling thread against WireMock; it writes nothing that can be read (`traces/change_before_ready.ndjson` and 15 more) | |
| HandlerOpenLatch | covered | the SDK's polling thread against WireMock; compares `handler`, `latch`, `latchOpen` (`traces/interrupted_isvalid.ndjson` and 52 more) | |
| HandlerReadCaptured | covered | the SDK's polling thread against WireMock; compares `captured` (`traces/interrupted_isvalid.ndjson` and 52 more) | |
| HandlerReadCurrent | covered | the SDK's polling thread against WireMock; compares `current` (`traces/interrupted_isvalid.ndjson` and 52 more) | |
| PollAborted | event only | the SDK's polling thread against WireMock; it writes nothing that can be read (`traces/poll_aborted.ndjson`) | |
| SendBegin | covered | the SDK's polling thread against WireMock; compares `next` (`traces/owner_closes_client.ndjson` and 72 more) | |
| SendNext | covered | the SDK's polling thread against WireMock; compares `next` (`traces/interrupted_isvalid.ndjson` and 52 more) | |
| SetConfigOptimizely | covered | the SDK's polling thread against WireMock; compares `projectConfig`, `optimizelyConfig`, `configLatch` (`traces/owner_closes_client.ndjson` and 72 more) | |
| SetConfigProject | covered | the SDK's polling thread against WireMock; `projectConfig` is compared at the thread's next record (`traces/owner_closes_client.ndjson` and 72 more) | |
| TickCasReady | covered | the provider's own scheduled executor; compares `won`, `stateRef` (`traces/old_datafile_at_start.ndjson` and 14 more) | |
| TickCasStale | covered | the provider's own scheduled executor; compares `won`, `stateRef` (`traces/tick_undoes_stale.ndjson` and 9 more) | |
| TickCheckReady | covered | the provider's own scheduled executor; compares `saw` (`traces/tick_undoes_ready.ndjson` and 6 more) | |
| TickCheckStale | covered | the provider's own scheduled executor; compares `saw` (`traces/tick_undoes_stale.ndjson` and 9 more) | |
| TickEmitReady | event only | the provider's own scheduled executor; it writes nothing that can be read (`traces/page_ends_stale.ndjson` and 5 more) | |
| TickEmitStale | event only | the provider's own scheduled executor; it writes nothing that can be read (`traces/stale_after_shutdown.ndjson` and 8 more) | |
| TickReadClock | covered | the provider's own scheduled executor; compares `overdue` (`traces/old_datafile_at_start.ndjson` and 14 more) | |
| TickReadLifecycle | event only | the provider's own scheduled executor; it writes nothing that can be read (`traces/old_datafile_at_start.ndjson` and 14 more) | |
| TickUndoReady | covered | the provider's own scheduled executor; compares `won`, `stateRef` (`traces/tick_undoes_ready.ndjson`) | |
| TickUndoStale | covered | the provider's own scheduled executor; compares `won`, `stateRef` (`traces/tick_undoes_stale.ndjson`) | |
| Deliver | covered | the SDK's emitter pool; compares `type`, `reg`, `sdkState` (`traces/change_before_ready.ndjson` and 21 more) | |
| DecideDecide | covered | real evaluation of a flag; compares `outcome` (`traces/no_watchdog.ndjson` and 16 more) | |
| DecideImpression | covered | real evaluation of a flag; compares `eventQueue` (`traces/no_watchdog.ndjson` and 15 more) | |
| DecideIsValid | covered | real evaluation of a flag; compares `valid` (`traces/no_watchdog.ndjson` and 17 more) | |
| DecideReadState | covered | real evaluation of a flag; compares `saw` (`traces/interrupted_start.ndjson` and 20 more) | |
| TrackEvent | covered | real `track()`; compares `threw` (`traces/conversion_lost.ndjson` and 10 more) | |
| TrackOffer | covered | real `track()`; compares `eventQueue` (`traces/conversion_lost.ndjson` and 10 more) | |
| TrackReadConfig | covered | real `track()`; compares `threw` (`traces/track_on_closed_client.ndjson` and 11 more) | |
| TrackReadState | covered | real `track()`; compares `saw` (`traces/race_start_and_shutdown_2.ndjson` and 13 more) | |
| ConsumeItem | covered | the consumer thread of the SDK's `BatchEventProcessor`; compares `item`, `eventQueue`, `consumer` (`traces/sweep_InitializeCasFresh.ndjson` and 63 more) | |
| ConsumerInterrupted | covered | the consumer thread of the SDK's `BatchEventProcessor`; compares `consumer` (`traces/close_times_out.ndjson`) | |
| OwnerClosesClient | covered | the test closes the real client, as its owner would; compares `handlers`, `closed` (`traces/owner_closes_client.ndjson` and 1 more) | |
| DeadlinePasses | excluded | | The passing of `staleAfter`; no code counterpart. `Trace.tla` takes it in a silent step |

## Unobservable Fields

| Field | Why it has no code counterpart |
|---|---|
| `cycle`, `removals`, `announced`, `usableSinceStale`, `alarms`, `iCycle`, `iAfterDown`, `iDownAfterLook`, `dCycle` | History that only the invariants use |
| `reallyOverdue`, `clockAhead`, `kReallyOverdue` | What the staleness clock ought to say. The code has only the clock itself (`overdue`, compared) |
| Program counters (`ipc`, `dpc`, ...) | The position in the code; the names of the events stand for them |
| `pool` | The SDK's emitter pool has no queue to look into. An event is compared when it leaves (`Deliver`) |
| `queued` and `lost` in `tResult` | The model's judgement of a conversion. What the code shows, `eventQueue` and `consumer`, is compared |

## Bug-Relevant Paths

Every trace here breaks the property in every order of its steps that fits the clock readings.

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|---|---|---|
| Scenario 1 | `traces/shutdown_during_wait.ndjson`, `traces/shutdown_before_handle.ndjson`, `traces/retry_loses_to_shutdown.ndjson` (breaks `OvertakenInitThrows`, `NoFalseReady`) |  |
| Scenario 2 | `traces/cycles_meet_in_isvalid.ndjson`, `traces/old_shutdown_releases_latch.ndjson` (breaks `CycleIsolation`) |  |
| Scenario 3 | `traces/interrupted_start.ndjson`, `traces/owner_closes_client.ndjson` (breaks `RetryNotSilent`, `NoFalseReady`) |  |
| Scenario 4 | `traces/change_after_shutdown.ndjson`, `traces/stale_after_shutdown.ndjson` (breaks `NoEventAfterShutdown`) |  |
| Scenario 5 | `traces/revision_returns.ndjson`, `traces/no_change_announced.ndjson` (breaks `EveryServedChangeAnnounced`) |  |
| Scenario 6 | `traces/page_keeps_ready.ndjson`, `traces/old_datafile_at_start.ndjson` (breaks `StalenessHonest`) |  |
| Scenario 7 | `traces/second_shutdown_stuck.ndjson` (breaks `NoStuckClose`) |  |
| D-1 | `traces/revision_returns.ndjson` (breaks `EveryServedChangeAnnounced`) |  |
| D-2 | `traces/page_keeps_ready.ndjson` (breaks `StalenessHonest`) |  |
| D-2, recovery | `traces/page_ends_stale.ndjson` (breaks `RecoveryHonest`) |  |
| D-3 | `traces/shutdown_during_wait.ndjson`, `traces/abort_removes_handler.ndjson`, `traces/shutdown_before_handle.ndjson`, `traces/retry_loses_to_shutdown.ndjson` (breaks `OvertakenInitThrows`, `NoFalseReady`) |  |
| D-4 | `traces/shutdown_before_schedule.ndjson` (breaks `NoRejectedExecution`) |  |
| D-5 | `traces/shutdown_before_isvalid.ndjson` (breaks `NoClosedClientError`) |  |
| D-6 | `traces/ready_after_shutdown.ndjson`, `traces/ready_after_shutdown_caller.ndjson` (breaks `NeverReadyAfterShutdown`) |  |
| D-7 | `traces/interrupted_start.ndjson`, `traces/owner_closes_client.ndjson` (breaks `RetryNotSilent`, `NoFalseReady`) |  |
| D-8 | `traces/stale_after_shutdown.ndjson`, `traces/recovery_after_shutdown.ndjson` (breaks `NoEventAfterShutdown`) |  |
| D-9 | `traces/change_after_shutdown.ndjson` (breaks `NoEventAfterShutdown`) |  |
| D-10 | `traces/delivery_after_shutdown.ndjson` (breaks `NoDeliveryAfterShutdown`) |  |
| D-11 | `traces/deliveries_out_of_order.ndjson` (breaks `SdkStateFollows`) |  |
| D-12 | `traces/cycles_meet_in_isvalid.ndjson`, `traces/old_call_overwrites_handle.ndjson` (breaks `CycleIsolation`) |  |
| D-13 | `traces/old_shutdown_releases_latch.ndjson`, `traces/old_shutdown_removes_handler.ndjson`, `traces/old_shutdown_stores_not_ready.ndjson` (breaks `CycleIsolation`) |  |
| D-14 | `traces/old_handler_in_new_cycle.ndjson` (breaks `NoCrossEvent`) |  |
| D-16 | `traces/shutdown_during_isvalid.ndjson` (breaks `WaitReleasedByShutdown`) |  |
| D-17, lost conversion | `traces/conversion_lost.ndjson` (breaks `TrackNotLost`) |  |
| D-17, raw exception | `traces/track_on_closed_client.ndjson` (breaks `TrackDocumentedError`) |  |
| D-18 | `traces/evaluation_on_closed_client.ndjson` (breaks `EvaluationAnswer`) |  |
| D-19 | `traces/second_shutdown_stuck.ndjson` (breaks `NoStuckClose`) |  |
| D-24 | `traces/old_datafile_at_start.ndjson` (breaks `StalenessHonest`) |  |
| D-31 | `traces/change_before_ready.ndjson` (breaks `ChangeNotBeforeReady`) |  |
| Found by the model: a handler opens the next cycle's latch | `traces/old_call_takes_new_latch.ndjson` (breaks `LatchIsolation`) |  |
| Found by the model: no later change is announced | `traces/no_change_announced.ndjson`, `traces/interrupted_twice.ndjson` (breaks `EveryServedChangeAnnounced`) |  |
| Found by the model: a handler is never removed | `traces/handler_never_removed.ndjson`, `traces/two_handlers.ndjson` (breaks `HandlerRemovedOnce`) |  |

## Trace Quality

- Records of different threads overlap in 81 of 84 traces. The largest shares of overlapping pairs: 25% (`shutdown_during_wait`), 21% (`abort_removes_handler`), 14% (`shutdown_before_handle`), 12% (`shutdown_during_isvalid`), 12% (`retry_loses_to_shutdown`).
- 121 `compareAndSet` calls lost their race or found another state (`won` is false).
- `StalenessHonest` is shown by the clock readings, not by TLC: in `page_keeps_ready` a tick finds nothing overdue 652 ms after `staleAfter` had passed since the last usable answer; in `old_datafile_at_start` a tick finds nothing overdue 411 ms after `staleAfter` had passed since the last usable answer.
