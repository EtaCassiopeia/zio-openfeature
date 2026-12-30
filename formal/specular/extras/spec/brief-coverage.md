# Coverage of the modeling brief

Where the suite has what the guidance and the brief (`../modeling-brief.md`) ask for. The cfg columns are read from the cfg
files. The results come from runs of all 33 of them (`MC.cfg`, `base.cfg`, 31 hunts); each run ended as the head of its cfg
says. Spec validation added `s2_other_load_c1` and `s2_other_load_c2` and revised the invariant for D-6 (`changelog.md`).

`s1_two_reads_c1` is short for `MC_hunt_s1_two_reads_c1.cfg`, and `s3_second_init*` for every hunt whose name begins that way.
*Holds* always means a complete run without a violation. D-n are the rows of the brief's Section 6.2.

## 1. Requested scope

| In scope | Module | Actions |
|:--|:--|:--|
| `DeferredProvider`, the SDK's init path around it, the delegate behind it | `Deferred.tla` | 28 |
| `HoconProvider`, Typesafe Config's cache, evaluations | `Hocon.tla` | 16 |
| `DelegateEventChannel`, the delegate's attachment and its emitter | `Channel.tla` | 7 |

The classes share no state, so a behaviour of `base.tla` is about one of them (`component`).

**The priority questions**

| Question | How the model asks it | Answer |
|:--|:--|:--|
| 1. `shutdown()` against a running `initialize()` | `ShutdownSwap` can fall between any two steps of the start, and between the two steps of an evaluation that found `Active` (`EvalAnswer`, `EvalDelegate`) | The delegate is never shut down twice, and once every call has ended a delegate that was built has been shut down. No evaluation that begins after `shutdown()` returned reaches it. An overtaken `initialize()` throws `FatalError` if `construct()` and the delegate's `initialize()` return (`s4_shutdown_overtakes_c3`), not if one of them throws (D-10). A start that waits for its own shutdown is never told to stop (D-8), a delegate can be started after the shutdown (D-9), and a failed start can stay unreported (D-11) |
| 2. A second `initialize()` during construction | `SharedManager`: one SDK state manager for both registrations, as for two domains of one API; or one each, as for two chains, two wrappers, or an instance that is bound again | One each: the domain reports READY and runs its READY handlers while evaluations answer PROVIDER_NOT_READY (D-7). Shared: the second call never reaches the class, and the contract holds. The READY handlers that then run early are the SDK's and do not count, as in the brief |
| 3. Reads during the hand-over | `Read`: two reads in a row by one thread, of `getState`, `isDomainScoped`, `track`, `getProviderHooks` or a getter. `EvalState`, `EvalHooks`, `EvalAnswer`: the order in which the SDK's client reads | On the provider itself every pair agrees, unless a `shutdown()` began in between. Through a registration as in D-7 an answer can come without the delegate's hooks |
| 4. An evaluation during a `reload()` | `EvalPresent` and `EvalRead`, one for each read of `configRef`; seven kinds of file content | GENERAL (D-1), or a TYPE_MISMATCH that neither config gives (D-2). Both need an install that takes the flag away between the two reads; without one, every answer comes from one config, for a flag that is added, retyped or changed (`s1_two_reads_c3`) |
| 5. Two overlapping `reload()` calls | each step of a load through the shared cache, the two stores and the return are steps of their own | An older file can replace a newer one (D-3), and a `reload()` can miss a change made before it began (D-4, D-5). A `reload()` that failed on an older file can leave ERROR over a newer config that was loaded and installed (D-6). The state always agrees with the last store |
| 6. Attach, detach, emission | the delegate's attachment and the channel's flag are two cells; an emission reads in one step and delivers in another | Exactly one channel wins, and a loser never clears the winner's attachment, also when channels attach again. `onEvent` can begin after `detach()` returned (D-12) |

**The interactions that must be covered**

| Interaction | In the model |
|:--|:--|
| `DeferredProvider` ↔ the SDK's init executor ↔ the delegate, as through `FeatureFlags.fromProviderAsync` | `Bind` to `ReadyHandlers`: a step for each access to a shared cell, and one each for the start and the end of a call into the delegate. Core's wrapper passes the same calls on and has no variables of its own; `instrumentation-spec.md` 3.3 says how to record a run through `FeatureFlags` |
| `HoconProvider.reload` ↔ evaluations on SDK threads | `CopyProps` to `ReturnFromReload`, interleaved with `EvalPresent` and `EvalRead` |
| `DelegateEventChannel` ↔ `EventProviderBridge` ↔ the delegate's emitter thread | `AttachTake` to `DetachReturn`, interleaved with `EmitRead` and `CallbackStart` |

**Bounds.** No cfg has more than 2 evaluators, 2 domains, 2 reloads and 1 shutdown. Every run is exhaustive. The largest,
`MC.cfg`, has 1,038,968 distinct states and takes less than a minute, so simulation is not needed.

## 2. Scenarios (brief, Section 2)

| Scenario | Hunts that end in a violation | Hunts that hold |
|:--|:--|:--|
| 1. One HOCON evaluation reads two configs | `s1_two_reads`, `s1_two_reads_c1` | `s1_two_reads_c2`: nothing else is wrong with one `reload()` at a time. `s1_two_reads_c3`: without D-1 and D-2 every answer comes from one config |
| 2. A reload's read, the cache and the install are separate steps | `s2_overlapping_reloads`, `s2_overlapping_reloads_c1`, `s2_overlapping_reloads_c2`, `s2_property`, `s2_property_c1`, `s2_other_load` | `s2_overlapping_reloads_c3`: past D-3 to D-6. `s2_property_c2`: without D-4 and D-5 no change is missed. `s2_other_load_c1`, `s2_other_load_c2`: the same two questions beside a load that is not a `reload()` |
| 3. A second `initialize()` during construction reports success | `s3_second_init`, `s3_second_init_c1`, `s3_second_init_c2`, `s3_second_init_c3` | `s3_shared_manager`: the other topology, with a `shutdown()` at any moment |
| 4. `shutdown()` overtakes construction or the delegate's start | `s4_shutdown_overtakes`, `s4_shutdown_overtakes_c1`, `s4_shutdown_overtakes_c2`, `s4_stuck`, `s4_delegate_never_stopped_live`, `s4_failed_start_unreported_live` | `s4_shutdown_overtakes_c3`: without D-10. `s4_stuck_c1`: an interrupt frees every call. `s4_delegate_never_stopped_c1_live`, `s4_failed_start_unreported_c1_live`: without the call that blocks |
| 5. An emission outlives `detach()` | `s5_late_event` | `s5_late_event_c1`: past D-12, with channels that attach again |

No Scenario is merged into another one's hunt. `s3_shared_manager` also serves Scenario 4: it is the run past D-9 and D-10.

## 3. Invariants (brief, Section 5)

`MC.tla` extends `base.tla`, so a cfg names the invariants directly. Two columns say where each is switched on: where it is
violated, and where a complete run holds. Hunts that have it on and stop at another violation first are not listed. An
invariant is on only where its premise can come true, for example where an evaluation has ended or a `shutdown()` has returned;
this was checked for every entry of every cfg.

Every prediction of the brief ("expected to hold", "expected to fail") came out as written.

### 3.1 Safety

| Invariant | Defined | Violated in | Holds in |
|:--|:--|:--|:--|
| `TypeOK` | `base.tla:38` | — | every run that ends without a violation |
| `AtMostOneShutdown` | `Deferred.tla:466` | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `BuiltDelegateDownAtRest` | `Deferred.tla:469` | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `NoEvaluationAfterShutdown` | `Deferred.tla:477` | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3` |
| `HandOverConsistent` | `Deferred.tla:480` | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3` |
| `ReadyImpliesServing` | `Deferred.tla:483` | `s3_second_init` | with a shared manager: `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `ReadyHandlersOnlyWhenServing` | `Deferred.tla:492` | `s3_second_init_c1` | with a shared manager: `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `HooksMatchAnswer` | `Deferred.tla:495` | `s3_second_init_c3` | with a shared manager: `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3` |
| `OvertakenInitIsFatal` | `Deferred.tla:499` | `s4_shutdown_overtakes`, `s4_shutdown_overtakes_c2` | if neither call throws: `s4_shutdown_overtakes_c3` |
| `NoInitAfterShutdown` | `Deferred.tla:502` | `s4_shutdown_overtakes_c1` | — |
| `AnswerFromOneConfig` | `Hocon.tla:323` | `s1_two_reads_c1` | if the flag stays between the reads: `s1_two_reads_c3` |
| `NoMissingAsGeneral` | `Hocon.tla:326` | `s1_two_reads` | if the flag stays between the reads: `s1_two_reads_c3` |
| `ConfigNeverOlder` | `Hocon.tla:329` | `s2_overlapping_reloads_c1` | with one `reload()`: `base.cfg`, `s1_two_reads_c2`, `s2_other_load_c1`, `s2_other_load_c2` |
| `ReloadSeesChange` | `Hocon.tla:335` | `s2_overlapping_reloads`, `s2_property`, `s2_property_c1`, `s2_other_load` | with one load: `s1_two_reads_c2`; without D-4 and D-5: `s2_property_c2`, `s2_other_load_c2` |
| `LastReturnedSuccessIsReady` | `Hocon.tla:340` | not applicable: in no cfg, because no implementation can meet it | `NoOlderFailureOverSuccess` (3.3) and `LastStoredSuccessIsReady` take its place |
| `LastStoredSuccessIsReady` | `Hocon.tla:344` | — | `MC.cfg`, `base.cfg`, `s1_two_reads_c2`, `s1_two_reads_c3`, `s2_overlapping_reloads_c3`, `s2_property_c2`, `s2_other_load_c1`, `s2_other_load_c2` |
| `FailedReloadKeepsConfig` | `Hocon.tla:354` | — | `MC.cfg`, `base.cfg`, `s1_two_reads_c2`, `s1_two_reads_c3`, `s2_overlapping_reloads_c3`, `s2_property_c2`, `s2_other_load_c1`, `s2_other_load_c2` |
| `OneOwner` | `Channel.tla:167` | — | `MC.cfg`, `base.cfg`, `s5_late_event_c1` |
| `LoserNeverDetachesWinner` | `Channel.tla:170` | — | `MC.cfg`, `base.cfg`, `s5_late_event_c1` |
| `NoEventAfterDetach` | `Channel.tla:179` | `s5_late_event` | — |

### 3.2 Liveness

| Property | Defined | Violated in | Holds in |
|:--|:--|:--|:--|
| `BuiltDelegateEventuallyShutDown` | `Deferred.tla:505` | `s4_delegate_never_stopped_live` | if every start ends on its own: `s4_delegate_never_stopped_c1_live` |
| `FailedStartIsReported` | `Deferred.tla:509` | `s4_failed_start_unreported_live` | if the delegate's `shutdown()` ends: `s4_failed_start_unreported_c1_live` |

All four use `LiveSpec` (`MC.tla`), which adds `DeferredFairness` (`Deferred.tla:422`). As the brief asks:

- **Eventually run:** every step of an init thread, which includes the return of `construct()` and the return of a delegate's
  `initialize()` once its own `shutdown()` was called; and the steps of a `shutdown()` that has begun.
- **May never happen:** that a registration, a `shutdown()` or an evaluation begins, that `construct()` throws, that something
  outside releases a blocked start, that a blocked `shutdown()` of the delegate ends, and an interrupt.

### 3.3 Added to the brief's list

| Property | Defined | Why | Violated in | Holds in |
|:--|:--|:--|:--|:--|
| `SettledReadyServes` | `Deferred.tla:486` | the second question of MC-7: a false READY that lasts | `s3_second_init_c2` | `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `NoOlderFailureOverSuccess` | `Hocon.tla:350` | what an implementation can meet of the state half of question 5 (MC-6), added during validation | `s2_overlapping_reloads_c2` | with one `reload()` at a time: `output/extra/extra_locked_reloads.cfg` |
| `ExactlyOneWins` | `Channel.tla:173` | question 6 asks for it, and `OneOwner` also holds when nobody wins | — | `MC.cfg`, `base.cfg`, `s5_late_event_c1` |
| `OneConstruction` | `Deferred.tla:454` | structure: `construct()` runs once | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `ActiveIsServing` | `Deferred.tla:457` | structure: only a started delegate is in the cell | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `ShutdownIsFinal` | `Deferred.tla:460` | structure: `Shutdown` is never left | — | `MC.cfg`, `base.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3`, `s4_stuck_c1` |
| `CacheLockHeld` | `Hocon.tla:312` | structure: the library's lock | — | `MC.cfg`, `base.cfg`, `s1_two_reads_c2`, `s1_two_reads_c3`, `s2_overlapping_reloads_c3`, `s2_property_c2`, `s2_other_load_c1`, `s2_other_load_c2` |
| `ServedConfigIsWhole` | `Hocon.tla:315` | structure: no half-loaded config is served | — | `MC.cfg`, `base.cfg`, `s1_two_reads_c2`, `s1_two_reads_c3`, `s2_overlapping_reloads_c3`, `s2_property_c2`, `s2_other_load_c1`, `s2_other_load_c2` |
| `ChannelMonitorHeld` | `Channel.tla:155` | structure: the channel's monitor | — | `MC.cfg`, `base.cfg`, `s5_late_event_c1` |
| `DetachedMeansGone` | `Channel.tla:161` | an event emitted after `detach()` returned does not reach the channel | — | `MC.cfg`, `base.cfg`, `s5_late_event_c1` |

## 4. Findings (brief, Section 6.1)

| ID | Trigger, in steps of the model | Violated | Hunt |
|:--|:--|:--|:--|
| MC-1 (D-1) | between `EvalPresent` and `EvalRead`, `Install` of a config in which the flag is `null` or absent | `NoMissingAsGeneral`, and in the same state `AnswerFromOneConfig` | `s1_two_reads` |
| MC-2 (D-2) | the same, with a scalar in place of the flag's parent | `AnswerFromOneConfig` | `s1_two_reads_c1` |
| MC-3 (D-3) | one `reload()` has parsed the old file; the file changes; the other one loads it and installs; the first installs | `ConfigNeverOlder` | `s2_overlapping_reloads_c1` |
| MC-4 (D-4) | a load has read the old source; the source changes; a `reload()` publishes its copy of the properties; the running load adopts that copy in `LastCheck` and stores its old result under it | `ReloadSeesChange` | `s2_overlapping_reloads` (the file), `s2_property_c1` (a property), `s2_other_load` (the running load is the application's) |
| MC-5 (D-5) | one `reload()` copies the properties; one of them changes; the other copies and publishes; the first publishes its older copy; the second loads | `ReloadSeesChange` | `s2_property` |
| MC-6 (D-6) | one `reload()` fails on a broken file; the file is repaired; the other one loads it, installs it and stores READY; the first stores ERROR | `NoOlderFailureOverSuccess` | `s2_overlapping_reloads_c2` |
| MC-7 (D-7) | with a manager each, `LosingRead` finds `Constructing` and returns; `StoreReady`; `ReadyHandlers`; then the first start may fail | `ReadyImpliesServing`; `ReadyHandlersOnlyWhenServing`; `SettledReadyServes` | `s3_second_init`; `s3_second_init_c1`; `s3_second_init_c2` |
| MC-8 (D-7) | through that domain, `EvalHooks` before and `EvalAnswer` after `Publish` | `HooksMatchAnswer` | `s3_second_init_c3` |
| MC-9 (D-8) | `ShutdownSwap` while the delegate is in a start that only its own shutdown ends (`"untilShutdown"`) | `BuiltDelegateEventuallyShutDown`; as a safety question, a deadlock | `s4_delegate_never_stopped_live`; `s4_stuck` |
| MC-10 (D-9) | `ShutdownSwap` and `ShutdownReturn`, then `StartDelegate` | `NoInitAfterShutdown` | `s4_shutdown_overtakes_c1` |
| MC-11 (D-10) | `ShutdownSwap`, then `ConstructThrow` or `DelegateFails` | `OvertakenInitIsFatal` | `s4_shutdown_overtakes`; `s4_shutdown_overtakes_c2` |
| MC-12 (D-11) | the start failed or was overtaken, and the delegate's `shutdown()` blocks after `TeardownStart` (`"blocks"`) | `FailedStartIsReported` | `s4_failed_start_unreported_live` |
| MC-13 (D-12) | `EmitRead`, a whole `detach()`, `CallbackStart` | `NoEventAfterDetach` | `s5_late_event` |
| MC-14 | `ShutdownSwap` at every step of the start | none: `AtMostOneShutdown`, `BuiltDelegateDownAtRest` and `NoEvaluationAfterShutdown` hold | `MC.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3` |
| MC-15 | two reads at any two moments of the hand-over | none: `HandOverConsistent` holds | `MC.cfg`, `s3_shared_manager`, `s4_shutdown_overtakes_c3` |
| MC-16 | a `reload()` that succeeds overlaps one that fails | none: `LastStoredSuccessIsReady` and `FailedReloadKeepsConfig` hold | `MC.cfg`, `s2_overlapping_reloads_c3`, `s2_property_c2` |
| MC-17 | two `attach()` calls at once, with `detach()` and emissions in between | none: `OneOwner`, `LoserNeverDetachesWinner` and `ExactlyOneWins` hold | `MC.cfg`, `s5_late_event_c1` |

`s4_stuck_c1` checks the first two invariants of MC-14 with a start that waits for its own shutdown and a shutdown that blocks.

How the results depend on the brief's open questions:

- **"Finishes last"**: by the last store the contract holds. By the last return no implementation can meet it, because a call
  can always return after another one's later store; a lock does not change that (`output/extra/extra_locked_last_return.cfg`),
  so `LastReturnedSuccessIsReady` is in no cfg. What an implementation can meet is that an older failure does not stand over a
  newer success. The class breaks that (MC-6), and a lock would mend it.
- **TYPE_MISMATCH for a flag that really was retyped** counts as the new config's own answer.
- **D-9** is a defect only if "once construction completes" (`DeferredProvider.scala:30-31`) leaves out the delegate's
  `initialize()`. D-8 is one in either reading.
- **`getState`** in question 3 is the provider's own, not the state the SDK reports.

`instrumentation-spec.md` 3.5 has a schedule for each of D-1 to D-12 on the unmodified classes.

## 5. For the decision per class (brief, end of Section 3.1)

The rule of #1085: a hand-written model is worth having if (a) a reproduced finding's fix depends on the order in which two or
more of the class's shared variables are written, or (b) the generated model checks an invariant over two or more shared
variables, written from two or more threads, that no spec asserts.

| Class | What the model shows | Points to |
|:--|:--|:--|
| `HoconProvider` | `ReloadSeesChange` spans the published copy of the properties, the cached load and `configRef`, which overlapping calls all write, and no spec asserts it. It fails in four hunts. A lock around `reload()`, tried in a copy of the model, removes D-3, D-5, D-6, and D-4 between two reloads (`output/extra/extra_locked_reloads.cfg`). It leaves D-4 against another load, D-1 and D-2. `NoOlderFailureOverSuccess` spans the class's own two cells, `configRef` and `state` | (b) is met. A fix needs more than a lock, and the model can check it |
| `DeferredProvider` | The class has one cell, changed by CAS and swap, so no invariant is over two of its variables; `ReadyImpliesServing` also reads the SDK's state. The shutdown contracts over the cell hold. Each of D-7 to D-11 takes one schedule that a latch can force | a single cell: Lincheck, and one test with a latch per finding |
| `DelegateEventChannel` | `OneOwner` and `LoserNeverDetachesWinner` span the flag and the SDK's attachment, and hold, also when channels attach again. No spec asserts them for calls that overlap. `NoEventAfterDetach` fails, without an effect today | (b) is met by the letter. Open until #1223 has decided what the class stores |

## 6. Names that differ from the brief

| Brief | Model |
|:--|:--|
| `Publish(r)`, `StoreReady(r)`, `StoreError(r)`, `Return(r)` of Module B | `PublishProps`, `StoreStateReady`, `StoreStateError`, `ReturnFromReload` (Module A has a `Publish` and a `StoreReady` too) |
| `OtherLoad` | the steps `CopyProps` to `PutAndLeave` for a loader in `Others` |
| `ReadState`, `ReadScoped`, `Track` | `Read(r, call)` |
| the direct path of a chain or a wrapper | `EvalDirect`, then `EvalDelegate` |
| clearing `inited` as a second step of `StoreFailed` | `ClearInited` |
| cancellation by interrupt; an abandoned `reload()` (Section 3.3) | `Interrupt`, `AbandonReload` |
| `ePc`, `seenState`, `seenHooks`, `answer`, `reached`, and `startedLate` for an evaluation | the fields of `ev`; the model's `startedLate` is about the delegate's `initialize()` |
| `first`, `during` | `hev[e].allowed`: what each config installed during the evaluation answers on its own |
| `shutdownReturned` | `StopReturned`, read from `sPc` |
| `dStopPhase`, `startedAt`, `emission`, `detachReturned`, `attachmentNo` | `dStop`, `since`, `em`, `detachedUpTo`, `attachNo` with `attachment.n` |
| `ReloadSeesChange` | the same, as `ReloadSeesFileChange` and `ReloadSeesPropertyChange` together |

## 7. Left out

- **D-13 to D-19.** Their verification is `CR`: file errors, class loaders, executors, stack overflows, error codes, a second
  `shutdown()` and the SDK's treatment of `Error` are each settled by a test. D-18 would need two shutdowns, and the bounds
  allow one.
- **What the brief's Section 3.2 excludes,** among it the events of a deferred delegate, which are a documented limit.
- **What the owners of a channel do with a late event.** They drop it today, so `s5_late_event` shows a late call and no harm.
- **Time.** The 3 seconds of `api.shutdown()` are "at some later step" (`Interrupt`).

## 8. Running the cfgs

`base.cfg` belongs to `base.tla`, every other cfg here to `MC.tla`:

```sh
java -cp tla2tools.jar tlc2.TLC -noGenerateSpecTE -metadir <scratch dir> -config MC_hunt_s4_stuck.cfg MC.tla
```

- Leave TLC's deadlock check on: for `s4_stuck*` it is the check. A run whose calls have all ended may stop (`Done`), so a
  deadlock is a call that is stuck.
- The `_live` cfgs are the exception. Run them with `-deadlock`, which switches the check off.
- `_c1`, `_c2`, `_c3` go on past what the hunts before them found. They switch the invariant off, or leave the cause out with
  another constant or an action constraint; the head of the cfg says which.
