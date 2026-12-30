# Brief coverage

Where the requested scope and `../modeling-brief.md` (§ 2, § 5, § 6.1) show up in the specification.

- `s1_overtake` stands for `MC_hunt_s1_overtake.cfg`, and so on. "Enabled in" was read from the cfg files.
- The results come from TLC runs of these files, exhaustive where a property holds. A number after a violated property is the length of its counterexample in states, with the property checked alone. With several workers TLC does not always find the shortest one.
- They are results about the model. Nothing was run against the code in this phase. `../analysis-evidence/` has the probes of the code analysis.

## 1. Requested scope

| In scope | In the model |
|---|---|
| The six atomics of `OptimizelyFeatureProvider` | `stateRef`, `lifecycle`, `notificationHandle`, `initLatchRef`, `initialRevisionRef`, `watchdogRef`: one variable each |
| `initialize`, `failInitialize` | `SdkInitialize...`, `Initialize...`, `StartWatchdog...`, `AbortForShutdown...`, `FailInitialize...`: one action per shared access |
| `shutdown` | `Shutdown...`, `Close...` |
| Notification handler and change gate | `HandlerOpenLatch`, `HandlerReadCaptured`, `HandlerReadCurrent`, `HandlerEmit` |
| Watchdog; `stopWatchdog` only calls `shutdownNow` | `watchdog`, `Tick...`. A running tick goes on after the executor is shut |
| State gate in `decide`; `track` | `Decide...`, `Track...` |
| `buildClient`, `make` | one `NotificationCenter` for the client and its manager, event queue and consumer, the owned resources and their close order |
| `releaseProvider`, `scoped`, `layer` | a second caller of `shutdown()`, in `s7_close` |
| `fromOptimizelyClient` | `Owning = FALSE` |
| `ObservingOptimizelyHttpClient` | the fetch clock `overdue`, which every answer below 400 restarts |

| Interaction of the provider with | Actions | Configurations |
|---|---|---|
| the poller, through the `NotificationCenter` | `Execute...`, `SetConfig...`, `SendBegin`, `Handler...`, `SendNext`, and the registration and removal of handlers | all but `s7_...` |
| the watchdog's executor | `StartWatchdog...`, `...StopWatchdog...`, `Tick...` | `MC.cfg`, `s1_overtake`, `s3_retry`, `s4_events`, `s6_...` |
| the SDK's event emission | `Submit`, `Deliver`, `sdkState` | `MC.cfg`, `s2_cycles_events`, `s4_events`, `s5_...`, `s6_service`, `s6_baseline` |
| `FeatureFlags` | assumed: when a call may start (`InitMayStart`), and the retry and the reset of the SDK's copy of the state (`SdkInitialize`) | all |

| Remote service | Actions |
|---|---|
| slow | `InitializeAwaitTimeout`, `SdkBlockingTimeout`; `PollAborted` for a fetch in flight at the close |
| failing | `ExecuteFailed`. It changes nothing, so `MC.tla` leaves it out; the deadline passes without it |
| stale | `ExecuteNotModified`; `ExecuteUsable` with the served revision or an earlier one |
| malformed | `ExecuteUnusable`, with or without a `Last-Modified` |

## 2. Scenarios (brief § 2)

| Scenario | cfg | Provider | Bounds | State space |
|---|---|---|---|---|
| Baseline | `MC.cfg` | factory-built | 2 `initialize()`, 1 `shutdown()`, 1 evaluation, 2 revisions, 1 passed deadline, 1 passed `initWait` | 20,547,459 |
| 1. A shutdown overtakes `initialize()` | `s1_overtake` | factory-built | 2 `initialize()`, 1 `shutdown()`, 1 revision, 1 passed `initWait` | 32,645 |
| | `s1_overtake_caller` | caller-managed | the same, and 1 passed blocking timeout of the SDK | 52,027 |
| 2. Two cycles share one set of atomics | `s2_cycles` | caller-managed | the same, and the two `initialize()` may overlap | 5,978,727 |
| | `s2_cycles_events` | caller-managed | 2 overlapping `initialize()`, 1 `shutdown()`, 2 revisions | 14,604,345 |
| 3. A failure that `failInitialize` does not handle | `s3_retry` | factory-built | 2 `initialize()`, no `shutdown()`, 1 interrupt, 1 passed `initWait` | 1,518 |
| | `s3_retry_caller` | caller-managed | 2 `initialize()`, 1 `shutdown()`, 1 interrupt, 1 close by the owner, both timeouts | 586,898 |
| 4. Events are not tied to the lifecycle, nor kept in order | `s4_events` | factory-built | 1 `initialize()`, 1 `shutdown()`, 2 revisions, 1 passed deadline | 260,177 |
| 5. The change gate remembers only the first revision | `s5_gate` | factory-built | 1 `initialize()`, 4 publications of 3 revisions in any order | 9,513 |
| | `s5_gate_caller` | caller-managed | the same, and 1 passed blocking timeout | 18,179 |
| 6. What counts as a successful fetch | `s6_service` | factory-built, starts READY | 1 evaluation, 2 unusable answers, 2 passed deadlines | 473,934 |
| | `s6_baseline` | factory-built | 1 `initialize()`, 1 evaluation, 2 passed deadlines, no unusable answer | 240,978 |
| | `s6_stale_live`, `s6_stale_failed_live`, `s6_recover_live` | factory-built, starts READY | § 4 | 23,836 each |
| 7. Serving while closing, and closing twice | `s7_close` | factory-built, starts READY | 2 `shutdown()`, 2 evaluations, 1 `track()`, queue of 2 | 100,420 |
| | `s7_close_live` | factory-built, starts READY | the same without `track()`; § 4 | 43,955 |

The brief's five configurations (§ 3.1) are `main` = `MC.cfg`, `s1_...`, `s3_...`, `s4_events`; `cycles` = `s2_...`; `revisions` = `s5_...`; `service` = `s6_...`; `close` = `s7_...`.

The bounds are the guidance's, except for the second `shutdown()` in `s7_...`, which question 7 asks for. No run had to be cut short: with ten workers `MC.cfg` takes 6.5 minutes and every other file less than 4, so simulation was not needed.

## 3. Safety invariants (brief § 5)

All are defined in `base.tla`. `MC.tla` extends it and adds `MCTypeOK`, which includes the counters.

| Invariant | Enabled in | Brief expects | Result |
|---|---|---|---|
| TypeOK | all 17 files, as `MCTypeOK` | holds | holds |
| EndsNotReady | `MC.cfg`, `s1_overtake`, `s1_overtake_caller`, `s2_cycles`, `s2_cycles_events`, `s3_retry_caller`, `s4_events`, `s7_close` | holds | holds |
| NeverReadyAfterShutdown | `s1_overtake`, `s1_overtake_caller`, `s7_close` | fails | violated in `s1_overtake` (36), `s1_overtake_caller` (29) |
| HandlerRemovedOnce | `MC.cfg`, `s1_overtake`, `s1_overtake_caller`, `s2_cycles`, `s2_cycles_events`, `s3_retry`, `s3_retry_caller`, `s4_events`, `s5_gate`, `s5_gate_caller`, `s7_close` | holds in `main`, fails in `cycles` | violated in `s2_cycles` (40) and, **not expected**, in `s3_retry_caller` (41); § 8 |
| NoWatchdogLeak | `MC.cfg`, `s1_overtake`, `s3_retry`, `s4_events` | holds | holds |
| LaterInitThrows | `MC.cfg`, `s1_overtake` | holds | holds |
| OvertakenInitThrows | `s1_overtake`, `s1_overtake_caller` | fails | violated in both (13) |
| NoFalseReady | `s1_overtake`, `s1_overtake_caller`, `s3_retry`, `s3_retry_caller`, `s5_gate`, `s5_gate_caller`, `s6_baseline` | fails | violated in `s1_overtake`, `s1_overtake_caller`, `s3_retry_caller` (14 each), `s3_retry` (17) |
| NoRawException | `s1_overtake`, `s1_overtake_caller`, `s2_cycles`, `s2_cycles_events`, `s5_gate`, `s5_gate_caller`, `s6_baseline`; in part in `s3_retry`, `s3_retry_caller` | fails | violated in `s1_overtake` (27) |
| WaitReleasedByShutdown | `s1_overtake`, `s1_overtake_caller`, `s4_events` | fails for caller-managed clients | violated in `s1_overtake_caller` (13) |
| RetryNotSilent | `s1_overtake`, `s1_overtake_caller`, `s3_retry`, `s3_retry_caller`, `s4_events`, `s5_gate`, `s5_gate_caller` | fails | violated in `s3_retry`, `s3_retry_caller` (11 each) |
| LatchIsolation | `MC.cfg`, `s1_overtake`, `s1_overtake_caller`, `s2_cycles`, `s3_retry`, `s3_retry_caller` | holds | **not expected:** violated in `s2_cycles` (18); § 8 |
| CycleIsolation | `s1_overtake`, `s2_cycles`, `s3_retry`, `s4_events`; its part `NoCrossEvent` in `s2_cycles_events` | fails | violated in `s2_cycles` (9), `NoCrossEvent` in `s2_cycles_events` (35) |
| NoEventAfterShutdown | `s4_events` | fails | violated (44) |
| NoDeliveryAfterShutdown | `s4_events` | fails | violated (45) |
| SdkStateFollows | `s1_overtake`, `s1_overtake_caller`, `s3_retry`, `s3_retry_caller`, `s4_events`, `s5_gate`, `s5_gate_caller` | fails | violated in `s4_events` (42) |
| ChangeNotBeforeReady | `s4_events`, `s6_service` | fails | violated in `s4_events` (30) |
| EveryServedChangeAnnounced | `s1_overtake`, `s1_overtake_caller`, `s3_retry`, `s3_retry_caller`, `s4_events`, `s5_gate`, `s5_gate_caller`, `s6_service`, `s6_baseline` | fails | violated in `s5_gate` (40), `s5_gate_caller` (38) |
| StalenessHonest | `s6_service`, `s6_baseline` | fails | violated in `s6_service` (6), `s6_baseline` (29) |
| RecoveryHonest | `s4_events`, `s6_service`, `s6_baseline` | fails | violated in `s6_service` (11) |
| StaleServes | `MC.cfg`, `s6_service`, `s6_baseline` | holds | holds |
| EvaluationAnswer | `s6_service`, `s6_baseline`, `s7_close` | GENERAL occurs; never throws | violated in `s7_close` (14). "Never throws" is not checked by TLC: both SDK calls are inside a `Try` (P:483, P:485), so the model has no such outcome |
| TrackHonest | `s7_close` | fails | violated (12) |
| CloseOrder | `MC.cfg`, `s1_overtake`, `s4_events`, `s7_close` | holds | holds |

Where a property is violated in one file, it holds in the others that enable it. A hunting file comments out a property that another file reports if it would end the run before the target; the comment names that other file.

Added to the brief's list:

- `NoStuckClose`: `ShutdownTerminates` as a safety property. Violated in `s7_close` (22).
- `ServingHasDatafile`, `ClockOrder`, `OneWatchdog`, `PublishOrder`, `HandlersHaveCycles`: consistency of the model itself. They hold in every file that has what they are about.
- The parts of `NoRawException`, `CycleIsolation` and `TrackHonest`, which tell the ledger's rows apart (§ 6).

## 4. Liveness properties (brief § 5)

| Property | Defined in | cfg | Fairness | Brief expects | Result |
|---|---|---|---|---|---|
| ShutdownTerminates | `base.tla` | `s7_close_live` | `LiveSpecClose`: weak fairness of each caller's steps P:254-268 with their timed waits, and of the consumer loop | fails with two callers under traffic | violated. Holds without evaluations |
| StaleEventually | `MC.tla` | `s6_stale_live` | `LiveSpecService`: weak fairness of the tick, the poller, the answers of the service, and the passing of the deadline | fails for unusable answers | violated |
| | | `s6_stale_failed_live` | the same | holds for failed fetches | holds |
| RecoversEventually | `MC.tla` | `s6_recover_live` | the same | holds | holds |

- With `NoShutdownCalled`, `NeverBadWhileReady` or `NeverGoodWhileStale` as an invariant in place of the property, TLC reports a violation in each file. So none of the results is vacuous.
- No `SYMMETRY`, `VIEW` or `CONSTRAINT`.
- TLC 2026.12.06 says `Temporal property <name> was violated`. `tools/inv_checking_tool` and `tools/trace_debugger` look for the older `Temporal properties were violated`. Read these outcomes from TLC's own output.

## 5. Model-checkable findings (brief § 6.1)

| ID | What makes the trigger reachable | Property | cfg | Result |
|---|---|---|---|---|
| MC-1 | `shutdown()` can land at every step | OvertakenInitThrows, NoFalseReady | `s1_overtake`, `s1_overtake_caller` | Violated. The call returns normally at each of its checks |
| MC-2 | the same | NeverReadyAfterShutdown | `s1_overtake`, `s1_overtake_caller` | Violated for READY. STALE never shows (`s4_events`) |
| MC-3 | the same | NoRawException | `s1_overtake`, `s1_overtake_caller` | Violated by D-4 and D-5, factory-built only. In the model any other raw exception needs a fault of MC-8 |
| MC-4 | the wait at P:176, and the SDK's own at P:174 | WaitReleasedByShutdown | `s1_overtake`, `s1_overtake_caller` | Violated for caller-managed clients, holds for factory-built ones |
| MC-5 | a second `initialize()` after a failure or the shutdown | EndsNotReady, HandlerRemovedOnce, NoWatchdogLeak, LaterInitThrows | `MC.cfg`, `s1_overtake` | Hold |
| MC-6 | `OverlapInits`: the next call may start once a `shutdown()` has begun | CycleIsolation, HandlerRemovedOnce | `s2_cycles`, `s2_cycles_events` | Violated |
| MC-7 | the same | LatchIsolation | `s2_cycles` | **Violated**, although none was expected; § 8 |
| MC-8 | an interrupt at P:176; a client that its owner closes | RetryNotSilent, NoFalseReady | `s3_retry`, `s3_retry_caller` | Violated |
| MC-9 | a change and a passed deadline, next to a `shutdown()` | NoEventAfterShutdown | `s4_events` | Violated by the watchdog and by the handler |
| MC-10 | the pool delivers any event at any time | NoDeliveryAfterShutdown, SdkStateFollows | `s4_events` | Both violated |
| MC-11 | a change between P:191 and the SDK's READY | ChangeNotBeforeReady | `s4_events` | Violated |
| MC-12 | three revisions in any order, also while P:191 captures one | EveryServedChangeAnnounced | `s5_gate`, `s5_gate_caller` | Violated both ways, and in a third one with a caller-managed client; § 8 |
| MC-13 | unusable answers, 304s after a rejected datafile; the restart of the clock at P:202 | StalenessHonest, RecoveryHonest, StaleEventually | `s6_service`, `s6_baseline`, `s6_stale_live` | Violated |
| MC-14 | two evaluations while the client closes | EvaluationAnswer | `s7_close` | Violated, only with GENERAL |
| MC-15 | a `track()` while the client closes | TrackHonest | `s7_close` | Violated: lost conversions, and raw exceptions |
| MC-16 | two callers, two evaluations, a queue of 2 | ShutdownTerminates, NoStuckClose; CloseOrder | `s7_close_live`, `s7_close` | The second caller can wait forever. `CloseOrder` holds |

## 6. Ledger rows with verification `MC`

Several rows share a property, and TLC stops at the first way to break it. So each row was also checked by itself: is there a behaviour in which this very step does the damage? There is one for every row, and for each of its steps where it has several. In brackets, the length of the behaviour up to that step.

| Row | cfg | Reached at |
|---|---|---|
| D-1 | `s5_gate` | return to the captured revision (41); a change during the capture, then back (40) |
| D-2 | `s6_service` | READY kept by an unusable answer, by a 304 after a rejected datafile (6 each); STALE lifted by either (11 each) |
| D-3 | `s1_overtake` | P:131 (23), P:160 (10), P:179 (13), P:196 (24), P:207 (29). In `s1_overtake_caller` all but P:207, since it has no watchdog |
| D-4 | `s1_overtake` | P:287 (30) |
| D-5 | `s1_overtake` | P:188 (27) |
| D-6 | `s1_overtake`, `s1_overtake_caller` | P:192 to P:196 (36, 29) |
| D-7 | `s3_retry_caller` | interrupt at P:176 (13); closed client at P:174 (11), at P:188 (18). `s3_retry` has the interrupt for a factory-built provider (11). The third trigger, an `initWait` that does not fit `toMillis`, has the effect of the interrupt and no step of its own |
| D-8 | `s4_events` | P:312 (49), P:320 (56) |
| D-9 | `s4_events` | P:145 (44) |
| D-10 | `s4_events` | submitted before `shutdown()` returned, delivered after it (45) |
| D-11 | `s4_events` | two deliveries in the wrong order (42) |
| D-12 | `s2_cycles` | P:134 (29), P:154 (13), P:174 (21), P:191 (26), P:192 (27), P:196 (29), P:225 (25), P:230 (32), P:240 (31), P:246 (23), P:247 (24) |
| D-13 | `s2_cycles` | P:256 (9), P:258 (16), P:268 (28) |
| D-14 | `s2_cycles_events` | P:145 by a handler whose own call is over (38), without overlapping calls too. The shortest counterexample (35) reaches the same effect through D-12 |
| D-16 | `s1_overtake_caller` | the wait inside P:174 (13). That a slow service alone holds this wait beyond `initWait` is real time, and not in the model |
| D-17 | `s7_close` | conversion accepted and lost (12); raw exception (13) |
| D-18 | `s7_close` | P:485 (14) |
| D-19 | `s7_close`, `s7_close_live` | the stop signal of the second caller (22) |
| D-24 | `s6_baseline` | P:202 (29) |
| D-31 | `s4_events` | a change delivered before READY (30) |

Rows with verification `CR` are not part of this audit; § 9 lists them.

## 7. Priority questions of the guidance

| Question | Where | Result in the model |
|---|---|---|
| 1. Datafile A, B, A | `EveryServedChangeAnnounced` in `s5_gate`, `s5_gate_caller` | Violated: the change back to A is not announced (D-1) |
| 2. A tick or a notification races `shutdown()` | `NoEventAfterShutdown`, `NoDeliveryAfterShutdown` in `s4_events`; `EndsNotReady` in every safety file with a `shutdown()` | Events can come after the return (D-8, D-9, D-10). The state ends NOT_READY |
| 3. `shutdown()` at each step of `initialize` and `failInitialize` | `NeverReadyAfterShutdown`, `HandlerRemovedOnce`, `NoWatchdogLeak`, `LaterInitThrows` in `s1_overtake` and, but for the first, in `MC.cfg` | READY can show for a moment (D-6), STALE cannot. The handler is removed exactly once, no watchdog stays, a later `initialize()` throws |
| 4. A retry or a second cycle meets `shutdown()` and late notifications | `LatchIsolation`, `CycleIsolation` in `s2_cycles`, `NoCrossEvent` in `s2_cycles_events`, all of them in `s1_overtake` and `s3_retry` | Factory-built: holds, also in the bounds of `MC.cfg`, where a late handler does run in the second cycle and changes can be announced there. Caller-managed: a late notification can emit in the new cycle (D-14) and, if the calls overlap, release its wait (§ 8) |
| 5. Slow, failing, stale, malformed service | `s6_service`, `s6_baseline`, the three `s6_..._live` | STALE comes when fetches fail, and goes when they work again. Unusable answers below 400 keep READY forever (D-2), and READY restarts the clock over an old datafile (D-24) |
| 6. Evaluations and `track` race state changes and `shutdown` | `EvaluationAnswer`, `TrackHonest` in `s7_close`; `StaleServes`, `EvaluationAnswer` in `s6_service`, `s6_baseline` | STALE serves. While the client closes, an evaluation can answer GENERAL (D-18) and `track()` can lose its conversion or throw a raw exception (D-17) |
| 7. Finalizer and SDK shut the same provider down | `CloseOrder`, `NoStuckClose` in `s7_close`; `ShutdownTerminates` in `s7_close_live` | The resources close in order. Under traffic the second caller can wait forever (D-19). What escapes, and the 10 seconds, are not in the model (§ 9) |

## 8. What the model adds to the brief

Items 1 to 3 have since been driven on the instrumented code (`instrumentation-spec.md` 3.5): traces `old_call_takes_new_latch`, `no_change_announced` and `interrupted_twice`, `handler_never_removed` and `two_handlers`. They are bugs 22, 18 and 23 of `bug-report.md`, and none of them has been reproduced on unmodified code yet. Items 4 and 5 are statements about the model.

1. **A notification of an earlier cycle can release the new cycle's wait** (`LatchIsolation`, `s2_cycles`). The brief expected this to hold. A caller-managed `initialize()` that stops between P:114 and P:133 reads `initLatchRef` after the next cycle has replaced it, so its handler opens the new cycle's latch. It takes two overlapping calls, which the library never makes. The effect is small: both cycles share the client whose datafile did arrive.
2. **After a badly timed first load, no change is ever announced** (`EveryServedChangeAnnounced`, `s5_gate_caller`). Once the SDK's blocking timeout has passed, `isValid` no longer waits. If `initialize()` then runs P:174 to P:191 while the poller is between `PollingProjectConfigManager:135` and `:136`, the datafile is there but its revision still reads null. P:191 captures null, and P:144 suppresses every later change, not only the way back of D-1. A factory-built provider is affected too when `blockingTimeout` is shorter than the time the SDK needs for `:136`: P:174 opens the latch from the cache, and the timeout then passes inside P:188 (`output/MC_hunt_s5_gate__NullNeverCaptured_blocking_timeout.out`). The model had left this case out until the validation (`changelog.md`).
3. **A handler can stay registered for good without overlapping calls** (`HandlerRemovedOnce`, `s3_retry_caller`). D-7 leaves the handler of the interrupted call behind. If a `shutdown()` begins while the retry is under way, the retry can start a new cycle and overwrite the handle at P:154 before P:258 takes it. Nothing removes the first handler any more.
4. **`SdkStateFollows` has a second cause.** A registration that finds the provider running returns at P:131, and the SDK then writes READY over a STALE that came in the meantime. Found with an extra property (`ReturnMeansReady` in `MCRows.tla`, `output/MC_hunt_s4_events__ReturnMeansReady_two_calls.out`). The library keeps one wrapper per provider (`ManagedProvider.scala:1054-1058`), so this takes the Java SDK used directly.
5. **`CycleIsolation` holds for factory-built providers**: in `s1_overtake`, `s3_retry` and `s4_events`, and with the bounds of `MC.cfg` (20,547,459 states). One reason is the lock of the `NotificationCenter`: the next `initialize()` waits at P:136 until a running notification is over.

## 9. Not in the model

| What | Why | Where instead |
|---|---|---|
| `ContextTransformer`, the typed decision mapping, validation, CMAB decisions | excluded by the guidance | |
| `FeatureFlagsLive` and its wrapper around the provider | assumed | `formal/lifecycle`, `formal/lane` |
| The inside of both SDKs, HTTP | environment: five kinds of answer are enough | probe `fetches` |
| Real durations: the 10 seconds of question 7, overflow (D-28) | a deadline has passed or not | probe `concurrentShutdown` measured at most 8.0 s; D-28 as `CR` |
| Interrupts and fatal errors during `shutdown()` (D-20, D-21, D-33): the "nothing escapes" of question 7 | depends on the SDK's exception handling | `CR` |
| Construction (D-22, D-34) | no shared state yet | `CR` |
| Connection eviction (D-23), the interrupt flag of an evaluating thread (D-29), the text of an error (D-30) | one thread, no shared state | `CR` |
| Separate `NotificationCenter`s (D-26) | wiring | `CR` |
| ERROR while a retry waits (D-27) | the model follows the code, not the diagram | `CR` |
| Several providers on one SDK key | they share nothing that this module uses | |
| Evaluations and `track()` on a caller-managed client | the same gate, over a client that the provider does not close | |

## 10. Running the hunting files

Each file enables all its targets, so its first run stops at the property with the shortest counterexample. Comment out the one that was reported and run again for the next. The file lists what to expect.
