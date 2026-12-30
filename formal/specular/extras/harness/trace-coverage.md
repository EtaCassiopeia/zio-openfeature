Real coverage: 49/49 (100.0%); 36/49 without event-only actions

Written by `harness/coverage.py` from 71 recorded runs with 1986 records, 71 of them accepted by `spec/Trace.tla` from the
first record to the last. Only accepted runs count.

The traces themselves are not kept: `traces/<name>.ndjson` below is what `harness/run.sh` writes to `out/traces/`.
D-n numbers are rows of the run's modeling brief, and MC-n numbers here are the brief's, not the findings'.

- **covered**: the action's own code ran, and every variable it writes that the code shows was read there and compared.
- **event only**: everything it writes is in the list of unobservable fields below, so its real event alone covers it. Some of
  these records carry a reading all the same, and `Trace.tla` compares that too; the table says which.
- `configRef.set`, `state.set` and the channel's `attached.set(true)` are recorded with the value that `set` was given: read
  back, the cell may already hold another thread's. A look (`Saw...`) reads the cell right after.
- `EvalState` compares whether the client refused, which tells `NOT_READY` and `FATAL` from the rest; `EvalAnswer` tells those
  two apart. `READY` and `ERROR` are not told apart, because the client treats them alike.
- The delegate, `construct()`, the emitter and the READY handlers stand in for the user's and the vendor's code. They cover
  nothing themselves. Their failures are exceptions that reach the class at its own call of them.

Short names of files are those of `spec/instrumentation-spec.md`: DP `DeferredProvider.scala`, HP `HoconProvider.scala`, DC
`DelegateEventChannel.scala`, at f5621196; SM, PR, API, CL, EP the SDK's `FeatureProviderStateManager`, `ProviderRepository`,
`OpenFeatureAPI`, `OpenFeatureClient`, `EventProvider`, 1.23.0; CF, CI Typesafe Config's `ConfigFactory` and `ConfigImpl`, 1.4.10.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|---|---|---|---|
| Bind | covered | The SDK's `setProvider` gives the domain its state manager (PR:167-186). Compared: `manager` (a, b, shared) (`traces/deferred-flags-two-chains-start-fails.ndjson`, `traces/deferred-late-domain.ndjson`; 29 traces) | |
| InitCheck | event only | The SDK's init task asks the manager for its state (PR:257). Decides only where the task goes on. Writes only `cPc`. Compared all the same: `state`, what the check read (`traces/deferred-late-domain.ndjson`, `traces/deferred-late-domain-start-failed.ndjson`; 25 traces) | |
| InitGuard | covered | The manager's `getAndSet(true)` (SM:26). Compared: `was` (false, true) (`traces/deferred-hand-over-1.ndjson`; 25 traces) | |
| Claim | covered | The `compareAndSet` that starts a construction (DP:67), from up to three threads at once. Compared: `won` (false, true); and `SawCell.cell` (`traces/deferred-direct-calls.ndjson`; 39 traces) | |
| LosingRead | covered | The read of a start that did not get the claim (DP:85). Compared: `shutdown` (false, true) (`traces/deferred-direct-calls.ndjson`; 16 traces) | |
| ConstructEnd | event only | `construct()` returned (DP:71). Only the thread itself knows the delegate then. Writes only `cPc`, `dPhase` (`traces/deferred-direct-calls.ndjson`; 34 traces) | |
| ConstructThrow | covered | `construct()` threw at DP:71, by itself or because the SDK interrupted it, and the class stored `Shutdown` (DP:72). Compared: `cell` (Shutdown); and `StoreFailed.state` (`traces/deferred-interrupted-construct.ndjson`; 2 traces) | |
| StartDelegate | event only | The class called the delegate's `initialize()` (DP:75, DP:99-103). Writes only `cPc`, `dPhase`, `dStartMode`, `startedLate`. Compared all the same: `mode`, but that is how the test's delegate was set (`traces/deferred-direct-calls.ndjson`, `traces/deferred-evaluation-in-delegate.ndjson`, `traces/deferred-flags-one-domain-start-fails.ndjson`; 34 traces) | |
| DelegateUp | event only | That call returned (DP:75). Writes only `cPc`, `dPhase` (`traces/deferred-direct-calls.ndjson`; 24 traces) | |
| DelegateFails | covered | That call threw, by itself or because the SDK interrupted it, and the class stored `Shutdown` (DP:76-78). Compared: `cell` (Shutdown); and `StoreFailed.state` (`traces/deferred-flags-one-domain-start-fails.ndjson`; 8 traces) | |
| Publish | covered | The `compareAndSet` that publishes the delegate (DP:83). Compared: `won` (false, true); and `SawCell.cell` (`traces/deferred-direct-calls.ndjson`, `traces/deferred-evaluation-in-delegate.ndjson`; 24 traces) | |
| TeardownStart | event only | The start that failed or was overtaken called the delegate's `shutdown()` (DP:91). Writes only `cPc`, `dShutdowns`, `dStop`, `dStopMode`. Compared all the same: `calls`, but that is the test delegate's own count (`traces/deferred-direct-calls.ndjson`, `traces/deferred-interrupted-teardown.ndjson`, `traces/deferred-late-domain-start-failed.ndjson`; 16 traces) | |
| TeardownEnd | event only | That call returned or threw (DP:91-92). Writes only `cPc`, `dStop`. Compared all the same: `threw` (`traces/deferred-direct-calls.ndjson`, `traces/deferred-interrupted-teardown.ndjson`; 15 traces) | |
| StoreReady | covered | The SDK's manager stored how the start ended (SM:31). Compared: `state` (READY) (`traces/deferred-evaluation-in-delegate.ndjson`; 15 traces) | |
| StoreFailed | covered | The same for a start that threw (SM:32-37, SM:41). Compared: `state` (ERROR, FATAL) (`traces/deferred-flags-one-domain-start-fails.ndjson`, `traces/deferred-shutdown-before-publish.ndjson`; 14 traces) | |
| ClearInited | covered | The manager took its guard back (SM:38, SM:42). Read by reflection. Compared: `inited` (false) (`traces/deferred-interrupted-construct.ndjson`; 12 traces) | |
| ReadyHandlers | event only | The SDK ran the domain's `onProviderReady` handler (PR:259, API:524-549). Writes only `cPc`, `readyRan`. Compared all the same: `state` and `serves`, what the handler met (`traces/deferred-hand-over-1.ndjson`; 15 traces) | |
| ShutdownSwap | covered | The `getAndSet` of `shutdown()` (DP:114). Compared: `was` (Active, Constructing, NotStarted, Shutdown); and `SawCell.cell` (`traces/deferred-late-domain.ndjson`, `traces/deferred-direct-calls.ndjson`, `traces/deferred-shutdown-first.ndjson`; 34 traces) | |
| ShutdownDelegateStart | event only | `shutdown()` called the delegate's (DP:115). Writes only `dShutdowns`, `dStop`, `dStopMode`, `sPc`. Compared all the same: `calls`, but that is the test delegate's own count (`traces/deferred-evaluation-in-delegate.ndjson`, `traces/deferred-interrupted-shutdown.ndjson`, `traces/deferred-replaced.ndjson`; 14 traces) | |
| ShutdownDelegateEnd | covered | That call returned or threw (DP:115). Compared: `threw` (false, true) (`traces/deferred-evaluation-in-delegate.ndjson`, `traces/deferred-interrupted-shutdown.ndjson`; 14 traces) | |
| ShutdownReturn | covered | `shutdown()` returned or threw (DP:119). Compared: `threw` (false, true) (`traces/deferred-direct-calls.ndjson`, `traces/deferred-interrupted-shutdown.ndjson`; 34 traces) | |
| Interrupt | event only | `api.shutdown()` waited 3 s and interrupted the SDK's threads (PR:380-382): an `InterruptedException` in the blocked call. Writes only `interrupted`. Compared all the same: `thread`, whose call it ended (`traces/deferred-interrupted-construct.ndjson`, `traces/deferred-interrupted-shutdown.ndjson`; 4 traces) | |
| EvalState | covered | The SDK's client read the manager's state (CL:184-187). Compared: `domain`, `refused` (false, true) (`traces/deferred-hand-over-2.ndjson`; 22 traces) | |
| EvalHooks | covered | `getProviderHooks` read the cell (CL:192, DP:128). The delegate's hook ran if and only if it was given. Compared: `hooks` (delegate, empty) (`traces/deferred-flags-one-domain-start-returns.ndjson`; 22 traces) | |
| EvalAnswer | covered | The client refused (CL:205-210), or the getter read the cell (DP:137). Compared: `answer` (delegate, fatal, notReady) (`traces/deferred-flags-one-domain-start-returns.ndjson`, `traces/deferred-shutdown-before-publish.ndjson`; 22 traces) | |
| EvalDirect | covered | A getter called on the instance read the cell (DP:137). Compared: `answer` (delegate, notReady) (`traces/deferred-evaluation-in-delegate.ndjson`; 18 traces) | |
| EvalDelegate | covered | The delegate's getter answered (DP:138): what the caller got. Compared: `answer` (delegate) (`traces/deferred-evaluation-in-delegate.ndjson`; 10 traces) | |
| Read | covered | Each of the five methods that answer from the cell (DP:57, 108, 122, 128, 137). Compared: `call` (getEvaluation, getProviderHooks, getState, isDomainScoped, track), `ready` (false, true) (`traces/deferred-hand-over-1.ndjson`; 15 traces) | |
| CopyProps | covered | Typesafe Config copied the system properties (CI:300-314). Compared: `pv` (`traces/hocon-abandoned.ndjson`; 21 traces) | |
| PublishProps | covered | It published the copy (CI:341), read back by reflection right after. Compared: `SawPublished.pv` (`traces/hocon-abandoned.ndjson`; 21 traces) | |
| EnterCache | covered | A load got the lock of the library's cache and asked for `load` (CF:259-261, CI:50-64). Compared: `found`; and `ReturnFromReload.ok` (`traces/hocon-bad-block.ndjson`; 20 traces) | |
| ReadFile | covered | The library parsed the application's file (CF:264); broken files really fail to parse. Compared: `c` (absent, badBlock, broken, null, retyped, scalarParent, value), `v`; and `ReturnFromReload.ok` (`traces/hocon-bad-block.ndjson`, `traces/hocon-error-after-success.ndjson`, `traces/hocon-key-null-between-reads.ndjson`; 20 traces) | |
| ReadOverrides | covered | The load took the published properties as overrides (CF:217). Compared: `pv` (`traces/hocon-abandoned.ndjson`; 20 traces) | |
| LastCheck | covered | The last access to the cache before the result (CI:434-442): whether a newer copy had emptied it. Compared: `adopted` (false, true) (`traces/hocon-abandoned.ndjson`, `traces/hocon-joins-running-load.ndjson`; 20 traces) | |
| PutAndLeave | covered | The load put its result into the cache and returned it (CI:74-77). Compared: `put`; and `ReturnFromReload.ok`, `SawLoaded.cfg` (`traces/hocon-bad-block.ndjson`; 19 traces) | |
| Install | covered | `configRef.set` (HP:221). Compared: `cfg`; and `SawConfig.cfg` (`traces/hocon-bad-block.ndjson`; 18 traces) | |
| StoreStateReady | covered | `state.set(READY)` (HP:221). Compared: `state` (READY); and `SawState.state` (`traces/hocon-bad-block.ndjson`; 18 traces) | |
| StoreStateError | covered | `state.set(ERROR)` after a load that threw (HP:220). Compared: `state` (ERROR); and `SawState.state` (`traces/hocon-bad-block.ndjson`; 5 traces) | |
| ReturnFromReload | event only | The caller of `reload()` has its result (HP:222-223). Writes only `lastReturn`, `rPc`. Compared all the same: `ok`, how the load of an earlier step ended (`traces/hocon-bad-block.ndjson`; 20 traces) | |
| AbandonReload | event only | The fiber of a `reload()` was interrupted during the load (HP:218-222), and its caller got the interruption. Writes only `rOutcome`, `rPc`. The record is written only if the fiber's exit is an interruption: its name is the value (`traces/hocon-abandoned.ndjson`; 1 trace) | |
| EvalPresent | covered | The first read of `configRef` and `hasPath` (HP:98-100). Compared: `present` (false, true); and `SawAnswer.code` (`traces/hocon-key-null-between-reads.ndjson`; 19 traces) | |
| EvalRead | covered | The second read of `configRef` and the typed read of the flag (HP:65, 124). Compared: `code` (GENERAL, TYPE_MISMATCH, VALUE), `v` (`traces/hocon-abandoned.ndjson`, `traces/hocon-key-null-between-reads.ndjson`, `traces/hocon-key-retyped-between-reads.ndjson`; 19 traces) | |
| AttachTake | covered | The channel looked at its flag, and the delegate's `attach` did its `compareAndSet` or refused (DC:27-29, EP:57-64). Compared: `ch`, `result` (noop, refused, took); and `SawAttachment.holder` (`traces/channel-one-wins.ndjson`; 9 traces) | |
| AttachMark | covered | The channel set its flag (DC:30). Read by reflection right after. Compared: `ch`, `flag` (true); and `SawFlag.flag` (`traces/channel-one-wins.ndjson`; 11 traces) | |
| DetachClear | covered | The channel's `getAndSet(false)` (DC:38-39): it went on to the delegate or not. Compared: `ch`, `was` (false, true); and `SawFlag.flag` (`traces/channel-one-wins.ndjson`; 10 traces) | |
| DetachRelease | covered | The delegate's `detach` (EP:69-71). Read by reflection before the channel's monitor is left. Compared: `ch`, `holder` (`traces/channel-race-5.ndjson`; 8 traces) | |
| DetachReturn | event only | `detach()` returned (DC:40-42). Writes only `detachedUpTo`, `monitor`, `xPc` (`traces/channel-one-wins.ndjson`; 10 traces) | |
| EmitRead | covered | The SDK's `emit` read the attachment (EP:97-109). Compared: `to` (`traces/channel-attached-again.ndjson`, `traces/channel-one-wins.ndjson`; 11 traces) | |
| CallbackStart | event only | The emitter's thread called the channel's `onEvent` (EP:109-118). Writes only `em.late`, `em.pc`. Compared all the same: `ch`, whose callback ran (`traces/channel-one-wins.ndjson`; 10 traces) | |
| ChangeFile | excluded | | The scenario replaces the application's file, as an editor would. No code of the classes or their libraries runs |
| ChangeProperty | excluded | | The scenario sets a system property, as other code of the application would |
| Done | excluded | | Bookkeeping of the model: lets a run whose calls have all ended stop |

## Unobservable Fields

| Field | Why it has no code counterpart |
|---|---|
| `cPc`, `sPc`, `ev.pc`, `rPc`, `hev.pc`, `aPc`, `xPc`, `em.pc` | Where a thread is. The classes keep no such field; the record that comes next shows it |
| `dPhase`, `dStop` | How far the calls into the delegate are. The same |
| `dStartMode`, `dStopMode` | How the test's delegate is set to behave: an input |
| `dShutdowns` | No code counts these calls. `calls` is compared, but the test's delegate does that counting |
| `interrupted` | The SDK interrupts its threads and keeps no note of it |
| `claimer`, `overtaken`, `startedLate`, `readyRan`, `ev.late`, `since`, `installers`, `newestInstalled`, `lastStore`, `lastReturn`, `hev.allowed`, `detachedUpTo`, `em.late` | History that an invariant needs. `base.tla` derives it from the steps |
| `attachNo`, `aCalls`, `xCalls`, `attachment.n` | Numbers that tell the calls and attachments of one channel apart |
| `cacheLock`, `monitor` | Who is inside a `synchronized` block: the JVM has no field for it |
| `snap.by`, `cacheTok` | The identity of an object inside Typesafe Config (CI:58). `adopted` shows when two of them differed |

## Bug-Relevant Paths

Every trace named here is held in place with latches or gates, so it takes the same path each time. "Breaks" means in every
order of the records that `Trace.tla` accepts, and `coverage.py` fails if that changes. D-13 to D-19 are `CR` rows and not in the
model.

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|---|---|---|
| Scenario 1 | An evaluation is held between its two reads while a `reload()` installs another config. The last one is the harmless case. `traces/hocon-key-removed-between-reads.ndjson` breaks `AnswerFromOneConfig`, `NoMissingAsGeneral`; `traces/hocon-key-null-between-reads.ndjson` breaks `AnswerFromOneConfig`, `NoMissingAsGeneral`; `traces/hocon-parent-scalar-between-reads.ndjson` breaks `AnswerFromOneConfig`; `traces/hocon-key-retyped-between-reads.ndjson` | |
| Scenario 2 | Two `reload()`s overlap at each of the steps that D-3 to D-6 are about. `traces/hocon-older-installed-last.ndjson` breaks `ConfigNeverOlder`; `traces/hocon-joins-running-load.ndjson` breaks `ReloadSeesFileChange`, `ReloadSeesPropertyChange`; `traces/hocon-older-properties-last.ndjson` breaks `ReloadSeesPropertyChange`; `traces/hocon-error-after-success.ndjson` breaks `LastReturnedSuccessIsReady`; `traces/hocon-failure-stored-last.ndjson` breaks `NoOlderFailureOverSuccess` | |
| Scenario 3 | A second registration during the construction, and after it, where it is harmless. `traces/deferred-second-registration-start-returns.ndjson` breaks `HooksMatchAnswer`, `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing`; `traces/deferred-second-registration-start-fails.ndjson` breaks `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing`, `SettledReadyServes`; `traces/deferred-late-registration.ndjson`; `traces/deferred-late-domain.ndjson` | |
| Scenario 4 | `shutdown()` at every step of a start and during an evaluation (MC-14), and calls that block. `traces/deferred-shutdown-first.ndjson`; `traces/deferred-shutdown-during-construct.ndjson` breaks `NoInitAfterShutdown`; `traces/deferred-shutdown-during-start.ndjson`; `traces/deferred-shutdown-before-publish.ndjson`; `traces/deferred-shutdown-after-publish.ndjson`; `traces/deferred-evaluation-in-delegate.ndjson`; `traces/deferred-start-waits-for-shutdown.ndjson` ends inside the call (`EveryCallEnded`); `traces/deferred-teardown-blocks.ndjson` ends inside the call (`EveryCallEnded`) | |
| Scenario 5 | An event that is under way when `detach()` returns; two channels that attach at once (MC-17). `traces/channel-event-outlives-detach.ndjson` breaks `NoEventAfterDetach`; `traces/channel-one-wins.ndjson`; `traces/channel-attached-again.ndjson` | |
| D-1 | The evaluation answers GENERAL. `traces/hocon-key-removed-between-reads.ndjson` breaks `AnswerFromOneConfig`, `NoMissingAsGeneral`; `traces/hocon-key-null-between-reads.ndjson` breaks `AnswerFromOneConfig`, `NoMissingAsGeneral` | |
| D-2 | It answers TYPE_MISMATCH, which neither config gives. `traces/hocon-parent-scalar-between-reads.ndjson` breaks `AnswerFromOneConfig` | |
| D-3 | Both `reload()`s succeed, version 2 is served, and then version 1. `traces/hocon-older-installed-last.ndjson` breaks `ConfigNeverOlder` | |
| D-4 | The second `reload()` succeeds with the old file and the old override. `traces/hocon-joins-running-load.ndjson` breaks `ReloadSeesFileChange`, `ReloadSeesPropertyChange` | |
| D-5 | The second `reload()` succeeds with the old override. `traces/hocon-older-properties-last.ndjson` breaks `ReloadSeesPropertyChange` | |
| D-6 | `getState` is ERROR although a `reload()` has succeeded. In the first trace that one returns last, and the other one failed on a newer file. In the second the file was repaired and loaded before the older failure stored ERROR. `traces/hocon-error-after-success.ndjson` breaks `LastReturnedSuccessIsReady`; `traces/hocon-failure-stored-last.ndjson` breaks `NoOlderFailureOverSuccess` | |
| D-7 | The second domain is READY and its handlers run while the instance does not serve. In the first trace the delegate also answers without its hooks (MC-8), and in the second READY stays after the start has failed. The last two are the same under `FeatureFlags`. `traces/deferred-second-registration-start-returns.ndjson` breaks `HooksMatchAnswer`, `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing`; `traces/deferred-second-registration-start-fails.ndjson` breaks `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing`, `SettledReadyServes`; `traces/deferred-flags-two-chains-start-returns.ndjson` breaks `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing`; `traces/deferred-flags-two-chains-start-fails.ndjson` breaks `ReadyHandlersOnlyWhenServing`, `ReadyImpliesServing` | |
| D-8 | `shutdown()` has returned, nobody has told the delegate, and `initialize()` does not end. `traces/deferred-start-waits-for-shutdown.ndjson` ends inside the call (`EveryCallEnded`) | |
| D-9 | The delegate's `initialize()` begins after `shutdown()` has returned. `traces/deferred-shutdown-during-construct.ndjson` breaks `NoInitAfterShutdown` | |
| D-10 | The overtaken `initialize()` ends with the failure of `construct()` or of the delegate, and in the last two with the SDK's real interrupt. `traces/deferred-shutdown-during-construct-construct-fails.ndjson` breaks `OvertakenInitIsFatal`; `traces/deferred-shutdown-during-start-start-fails.ndjson` breaks `OvertakenInitIsFatal`; `traces/deferred-interrupted-construct.ndjson` breaks `OvertakenInitIsFatal`; `traces/deferred-interrupted-start.ndjson` breaks `OvertakenInitIsFatal` | |
| D-11 | The start has failed and the delegate's `shutdown()` blocks: the SDK still says NOT_READY. `traces/deferred-teardown-blocks.ndjson` ends inside the call (`EveryCallEnded`) | |
| D-12 | `onEvent` begins after `detach()` has returned. `traces/channel-event-outlives-detach.ndjson` breaks `NoEventAfterDetach` | |

## Overlap

The runs in which the threads are not held. The target is that 20% of the pairs of records of different logical threads
overlap. The `contended` runs are for that: nothing but threads that begin at the same reading of the clock, after the JVM has
compiled the code. The others also show what comes before and after, which cannot overlap. A lost `compareAndSet` is a `Claim` or
`Publish` that failed, or an `attach()` that was refused. What these runs break differs from one recording to the next.

| Trace | Overlapping pairs | Records | Lost `compareAndSet`s | States | Breaks |
|---|---|---|---|---|---|
| `hocon-contended-2` | 37.3% | 25 | 0 | 298 |  |
| `hocon-contended-1` | 34.6% | 26 | 0 | 280 |  |
| `deferred-contended-3` | 31.1% | 17 | 2 | 1298 |  |
| `channel-contended-2` | 30.5% | 12 | 1 | 39 |  |
| `channel-contended-1` | 25.8% | 9 | 1 | 19 |  |
| `deferred-contended-1` | 20.5% | 19 | 1 | 371 |  |
| `deferred-contended-2` | 18.8% | 23 | 2 | 381 |  |
| `channel-race-4` | 8.7% | 21 | 1 | 42 |  |
| `channel-race-5` | 8.2% | 21 | 1 | 25 |  |
| `hocon-reloads-2` | 6.0% | 46 | 0 | 172 |  |
| `deferred-claims-2` | 5.6% | 30 | 3 | 923 | `NoInitAfterShutdown` in some orders |
| `hocon-reloads-4` | 5.5% | 46 | 0 | 113 |  |
| `deferred-claims-6` | 5.4% | 30 | 3 | 532 |  |
| `hocon-reloads-6` | 5.2% | 42 | 0 | 134 |  |
| `channel-race-2` | 5.1% | 21 | 1 | 24 |  |
| `hocon-reloads-8` | 5.0% | 46 | 0 | 181 |  |
| `hocon-reloads-7` | 4.4% | 47 | 0 | 155 |  |
| `hocon-reloads-1` | 4.2% | 46 | 0 | 123 |  |
| `deferred-claims-4` | 3.2% | 24 | 3 | 1128 |  |
| `channel-race-3` | 3.1% | 21 | 1 | 27 |  |
| `hocon-reloads-3` | 2.8% | 46 | 0 | 115 | `ReloadSeesFileChange` in some orders |
| `deferred-hand-over-2` | 2.8% | 55 | 0 | 118 |  |
| `channel-race-6` | 2.6% | 21 | 1 | 22 |  |
| `deferred-hand-over-3` | 2.5% | 55 | 0 | 103 |  |
| `hocon-reloads-5` | 2.5% | 41 | 0 | 78 |  |
| `deferred-claims-5` | 2.0% | 31 | 2 | 249 |  |
| `channel-race-1` | 1.9% | 19 | 1 | 22 |  |
| `deferred-hand-over-4` | 1.5% | 54 | 0 | 76 |  |
| `deferred-claims-3` | 1.2% | 31 | 2 | 162 |  |
| `deferred-hand-over-1` | 1.1% | 57 | 0 | 68 |  |
| `deferred-claims-1` | 1.0% | 31 | 2 | 121 |  |
