# Instrumentation spec: `DeferredProvider`, `HoconProvider`, `DelegateEventChannel` (`base.tla` / `Trace.tla`)

What a recorded run has to contain for `Trace.tla`, and where each record is taken. `Trace.tla` compares every field listed
here (its operator `Shown`).

**Which code carries the records.** The target guidance allows a private copy of main code to be instrumented.
`DeferredProvider` and `HoconProvider` need one: the methods of `AtomicReference` are final, so nothing outside the class can
see an access to `stateRef`, `configRef` or `state`. `DelegateEventChannel` is recorded unmodified. A finding counts only on
unmodified code; Section 3.5 says how to hold each one there.

**Status.** The rules below were tried with a throwaway recorder on the real SDK, ZIO and Typesafe Config: 47 runs, recorded
four times over, and 6 more under `FeatureFlags`. All were accepted, and every event of Section 2 occurred. That recorder is
not part of the suite.

Short names for files, as in `base.tla`. Lines are at f5621196, Java SDK 1.23.0, Typesafe Config 1.4.10 and ZIO 2.1.27.

| | File | | File |
|---|---|---|---|
| DP | `extras/.../extras/DeferredProvider.scala` | SM | `FeatureProviderStateManager.java` |
| HP | `extras/.../extras/HoconProvider.scala` | PR | `ProviderRepository.java` |
| DC | `extras/.../extras/DelegateEventChannel.scala` | API | `OpenFeatureAPI.java` |
| EPB | `extras/.../sdk/EventProviderBridge.scala` | CL | `OpenFeatureClient.java` |
| EPA | `core/.../sdk/EventProviderAccess.scala` | EP | `EventProvider.java` |
| CF | Typesafe Config, `ConfigFactory.java` | CI | Typesafe Config, `impl/ConfigImpl.java` |

## 1. Trace event schema

### 1.1 Lines

NDJSON, one object a line, one file a run, in `traces/` (`../out/traces/`, written by `../harness/run.sh`). The first line gives the run's settings, every other line is a record:

```json
{"tag":"config","component":"deferred","sharedManager":true}
{"tag":"trace","event":"Claim","tid":"a","start":5,"end":6,"won":true,"ns":"2910125-2911292"}
```

| Setting | Default | Meaning |
|---|---|---|
| `component` | none, required | `deferred`, `hocon` or `channel`: a trace is about one class |
| `sharedManager` | false | `deferred` only. True: all domains share one state manager of the SDK, as two domains of one API do. False: one each, as for two chains or two wrappers over the instance |
| `silent` | `[]` | the library steps that this trace has no records of (Section 2.6) |

| Field | Type | Meaning |
|---|---|---|
| `event` | string | the action's name in `base.tla`, or a look (`Saw...`, Section 2.5) |
| `tid` | string | the logical thread (Section 1.2) |
| `start`, `end` | int | the interval the step lies in, as dense ranks of `System.nanoTime()` over the whole run, from 1. Equal readings get equal ranks |
| `ns` | string | optional: the two readings. For people; `Trace.tla` ignores it |

A record that lacks a field, or has one that `Trace.tla` does not compare, stops TLC with a line that begins with `"TRACE:`
and shows the record.

### 1.2 Logical threads

A `tid` is one sequential piece of work, whatever JVM threads it runs on. The names are free, except `none` and `shared`.

| `tid`, for example | One per |
|---|---|
| `a`, `b` | domain: the start of the instance for it, by the SDK's init task or by a test that calls `initialize()` itself |
| `s1` | call of the instance's `shutdown()`, whoever makes it |
| `e1` | evaluation (`deferred` and `hocon`) |
| `r1` in `deferred` | reader of the provider itself. It makes at most two `Read`s; use a new name for the next two |
| `h1` | run of one domain's READY handlers |
| `pool` | the SDK's shutdown, for `Interrupt` |
| `r1`, `r2` in `hocon` | call of `reload()` |
| `o1` | other call of `ConfigFactory.load()` |
| `writer` | whoever changes the file or a property |
| `call1` | call of `attach()` or `detach()`; the channel is in `ch` |
| `m1` | event the delegate emits: its `EmitRead`, then its `CallbackStart` |
| `probe` | the test's looks |

A start is named by the domain that `initialize(ctx, domain)` receives (DP:102), not by its JVM thread: a chain calls its
members on threads of its own and passes its domain on (`LongAwareMultiProvider.scala:201-230`).

### 1.3 Fields and the state they are compared with

A primed variable is the state after the step. A config is written `{"fv":1,"fc":"value","pv":0}`: version and content of
the file, version of the override. No config is `{"fv":0,"fc":"none","pv":0}`.

| Field | On | Values | `base.tla` |
|---|---|---|---|
| `manager` | `Bind` | `shared` or the domain | `slot'[d]` |
| `state` | `InitCheck` | `NOT_READY`, `READY`, `ERROR`, `FATAL` | `mState[slot[d]]` |
| `state` | `StoreReady`, `StoreFailed` | the same | `mState'[slot[d]]` |
| `domain`, `state` | `SawManager` | domain, SDK state | `mState[slot[d]]` |
| `was` | `InitGuard` | bool | `mInited[slot[d]]` |
| `inited` | `ClearInited` | bool | `mInited'[slot[d]]` |
| `won` | `Claim`, `Publish` | bool | `st` was `NotStarted`; `st` was `Constructing` |
| `shutdown` | `LosingRead` | bool | `st = "Shutdown"` |
| `cell` | `ConstructThrow`, `DelegateFails`, `SawCell` | `NotStarted`, `Constructing`, `Active`, `Shutdown` | `st'`; for the look, `st` |
| `was` | `ShutdownSwap` | the same | `st` |
| `mode` | `StartDelegate` | `returns`, `throws`, `untilReleased`, `untilShutdown` | `dStartMode'` |
| `mode` | `TeardownStart`, `ShutdownDelegateStart` | `returns`, `throws`, `blocks` | `dStopMode'` |
| `calls` | the same two, `SawDelegate` | int | `dShutdowns'`; for the look, `dShutdowns` |
| `threw` | `TeardownEnd` | bool | `dStopMode # "returns"` |
| `threw` | `ShutdownDelegateEnd`, `ShutdownReturn` | bool | `sResult'[s] = "threw"` |
| `thread` | `Interrupt` | `tid` of a start or a shutdown | that call is blocked (`cPc`, `sPc`) |
| `domain`, `state`, `serves` | `ReadyHandlers` | domain, SDK state, bool | `slot`, `mState`, `st = "Active"`; together they give `readyRan'` |
| `domain`, `refused` | `EvalState` | domain, bool | `ev'[e].mgr` is `NOT_READY` or `FATAL` |
| `hooks` | `EvalHooks` | `delegate`, `empty` | `ev'[e].hooks` |
| `answer` | `EvalAnswer`, `EvalDirect`, `EvalDelegate` | `notReady`, `fatal`, `delegate` | `ev'[e].answer`; `delegate` also when the step goes on to the delegate |
| `call`, `ready` | `Read` | `getState`, `isDomainScoped`, `track`, `getProviderHooks`, `getEvaluation`; bool | the action's argument; `st = "Active"`, which gives `seen'` |
| `outcome` | `SawOutcome` | `ok`, `fatal`, `error` | `outcome[d]` |
| `v`, `c` | `ChangeFile`, `ReadFile` | int, content (Section 3.4) | `file'`; `parsed'[r]` |
| `pv` | `ChangeProperty`, `CopyProps`, `ReadOverrides`, `SawPublished` | int | `prop'`; `copy'[r]`; `over'[r]`; `snap.pv` |
| `found` | `EnterCache` | config, or no config if it has to load | `result'[r]` |
| `adopted` | `LastCheck` | bool | `cacheTok' # cacheTok` |
| `put` | `PutAndLeave` | config | `cacheLoad'` |
| `cfg` | `Install`, `SawConfig`, `SawLoaded` | config | `cfg'`; `cfg`; `result[r]` |
| `state` | `StoreStateReady`, `StoreStateError`, `SawState` | `READY`, `ERROR` | `pstate'`; for the look, `pstate` |
| `ok` | `ReturnFromReload` | bool | `rOutcome[r] = "ok"` |
| `present` | `EvalPresent` | bool | `hev'[e].pc = "second"` |
| `code`, `v` | `EvalRead`, `SawAnswer` | `VALUE`, `TYPE_MISMATCH`, `GENERAL`, and on the look `FLAG_NOT_FOUND`; int, 0 unless `VALUE` | `hev'[e].answer`; for the look, `hev[e].answer` |
| `ch` | all of `channel` but `EmitRead` and `SawAttachment` | channel | the action's argument; on `CallbackStart`, `em[e].to.ch` |
| `result` | `AttachTake` | `took`, `refused`, `noop` | `aPc'[ch]` goes on; else `aLast'[ch]` |
| `flag` | `AttachMark`, `SawFlag` | bool | `attached'[ch]`; for the look, `attached[ch]` |
| `was` | `DetachClear` | bool | `attached[ch]` |
| `holder` | `DetachRelease` | channel or `none` | any but `ch`: `attachment'` is empty, and another channel may have taken it before the reading |
| `holder` | `SawAttachment` | channel or `none` | `attachment.ch` |
| `to` | `EmitRead` | channel or `none` | `em'[e].to.ch` |

## 2. Action-to-code mapping

One entry per action of `base.tla`, and one event type per action, of the same name.

### 2.1 Where the records come from

| Place | What it is |
|---|---|
| copy | the private copy of the class, with a record around each access to its cells and after each call it makes. Nothing else in it changes |
| delegate | the test's delegate; it records when its `initialize()`, `shutdown()` and getter are entered |
| manager | a subclass of the SDK's own state manager (Section 3.3) |
| handler | the test's `onProviderReady` handler of a domain |
| client | the test around one evaluation. It writes the evaluation's records once the call has returned, because `refused` is known only then |
| properties | the JVM's system properties, replaced by a subclass whose `entrySet()` records |
| strategy | the class named by the property `config.strategy` |
| cache | the map inside Typesafe Config's cache, replaced by a subclass that records |
| emitter | the test's delegate of a channel: an `EventProvider` that overrides the package-private `attach` and `detach` |
| driver | the test's own calls |

In the tables, "last" is the end of the thread's previous record, or the start of its call if it has none. "Around X" is a
reading right before X and one right after it.

### 2.2 `DeferredProvider` (28 actions)

| Event | Code | Record: interval | Place | Fields, and notes |
|---|---|---|---|---|
| `Bind` | PR:167-186 | from the call of `setProvider` until it returns, or until the start's first record if that is earlier | driver | `manager`: compare the manager objects of the domains (`getFeatureProviderStateManager`, package-private). Stands first for its `tid` |
| `InitCheck` | PR:257 | around `getState()` | manager | `state`: what it returned |
| `InitGuard` | SM:26-28 | from the manager's `initialize` to the start of the provider's; if that is not called, to the manager's return | manager, copy | `was`: the provider was not called. A reading of the flag beforehand can be outdated |
| `Claim` | DP:67 | around the `compareAndSet` | copy | `won` |
| `LosingRead` | DP:85 | around the `get` | copy | `shutdown` |
| `ConstructEnd` | DP:71 | the instant after `construct()` returned | copy | none |
| `ConstructThrow` | DP:72 | around the `set` | copy | `cell`, read back right after |
| `StartDelegate` | DP:75, DP:99-103 | from last to the entry of the delegate's `initialize()` | delegate | `mode`: how this delegate is set to behave |
| `DelegateUp` | DP:75 | the instant after the call returned | copy | none |
| `DelegateFails` | DP:76-78 | around the `set` | copy | `cell`, read back right after |
| `Publish` | DP:83 | around the `compareAndSet` | copy | `won` |
| `TeardownStart` | DP:79, DP:84, DP:91 | from last to the entry of the delegate's `shutdown()` | delegate | `mode`; `calls`: its own counter, this call included |
| `TeardownEnd` | DP:91-92 | the instant after that call returned or threw | copy | `threw` |
| `StoreReady` | SM:31 | from last to the return of the manager's `initialize` | manager | `state`, read then |
| `StoreFailed` | SM:32-37, SM:41 | from last until the manager's `initialize` throws | manager | `state`, read then |
| `ClearInited` | SM:38, SM:42 | the same interval | manager | `inited`: false. Read it by reflection only if no other init task uses this manager: its `InitGuard` may set it again |
| `ReadyHandlers` | PR:259, API:303-308, API:524-549 | inside the handler, around its two readings | handler | `domain`; `state`: that domain's manager, read first; `serves`: the instance's own `getState` is READY. One record per domain whose handlers ran, also while the manager still says NOT_READY; without a handler, no record |
| `ShutdownSwap` | DP:114 | around the `getAndSet` | copy | `was`: the state it returned |
| `ShutdownDelegateStart` | DP:115 | from last to the entry of the delegate's `shutdown()` | delegate | `mode`, `calls` |
| `ShutdownDelegateEnd` | DP:115 | the instant after that call returned or threw | copy | `threw` |
| `ShutdownReturn` | DP:119 | the instant the body ends, either way | copy | `threw` |
| `Interrupt` | PR:380-382 | from the call of `api.shutdown()` until the blocked call throws `InterruptedException` | delegate | `thread`: whose call that was. Takes the SDK's 3 s |
| `EvalState` | CL:184-187 | from the client call to the entry of `getProviderHooks()` | client | `domain`; `refused`: the provider's getter was never called |
| `EvalHooks` | CL:192, DP:128 | around the `get` | copy | `hooks` |
| `EvalAnswer` | CL:204-213, DP:137 | around the `get`; after a refusal, from last until the client call returned | copy, client | `answer`: `delegate` if the cell held `Active`; after a refusal `fatal` for PROVIDER_FATAL, else `notReady` |
| `EvalDirect` | DP:137 | around the `get` | copy | `answer`. For a getter that the test calls on the instance, as a chain or a wrapper does |
| `EvalDelegate` | DP:138 | around the delegate's getter | delegate | `answer`: what the caller got |
| `Read` | DP:57, DP:108, DP:122, DP:128, DP:137 | around the `get` | copy | `call`; `ready`: the cell held `Active` |

`DP:128` and `DP:137` belong to an evaluation or to a reader. A thread-local in the recorder says which, and calls of the SDK
or of core that belong to neither leave no record.

### 2.3 `HoconProvider` (16 actions)

| Event | Code | Record: interval | Place | Fields, and notes |
|---|---|---|---|---|
| `ChangeFile` | environment | around the atomic move of the new file | driver | `v`, `c` |
| `ChangeProperty` | environment | around `System.setProperty` | driver | `pv` |
| `CopyProps` | HP:235, CI:300-314 | inside `entrySet()`, around the original call; the thread holds the monitor then | properties | `pv`: the override at that moment |
| `PublishProps` | CI:341 | from last until `invalidateCaches()` returned | copy (HP:235 split in two) | none. Follow it with `SawPublished` |
| `EnterCache` | CF:259-261, CI:50-64, CI:77 | from last to `get("load")` | cache | `found` |
| `ReadFile` | CF:264 | around `parseApplicationConfig` | strategy | `v`, `c`. For a file that does not parse, `broken` and the version found in its text |
| `ReadOverrides` | CF:217, CF:440-446 | from last to the next access to the map | cache | `pv` of the config that is put in the end |
| `LastCheck` | CF:218, CI:434-442, CI:57-61 | from the end of the access before to the last `get` before `put("load")` | cache | `adopted`: the map was cleared since `EnterCache` |
| `PutAndLeave` | CI:74 | around `put("load", ...)` | cache | `put` |
| `Install` | HP:221 | around `configRef.set` | copy | `cfg`: what `set` was given |
| `StoreStateReady` | HP:221 | around `state.set` | copy | `state`: what `set` was given |
| `StoreStateError` | HP:220 | around `state.set` | copy | `state`: what `set` was given |
| `ReturnFromReload` | HP:222-223 | the instant the caller has the result | driver | `ok` |
| `AbandonReload` | HP:218-222 | from last until the caller sees that the fiber was interrupted | driver | none |
| `EvalPresent` | HP:98-100, HP:38 | around `configRef.get` | copy | `present`: what `hasPath` returned |
| `EvalRead` | HP:65, HP:124, HP:134, HP:174, HP:38 | around `configRef.get` | copy | `code`, `v`: the value, `TYPE_MISMATCH` for `WrongType`, `GENERAL` for `Missing` and `Null` |

- `ReadOverrides`, `LastCheck` and `PutAndLeave` are all written at `put("load")`, when their fields are known.
- `reload()` may move to a ZIO worker. The copy takes the `tid` when `reload()` is called and sets it again around the load
  and each store.
- A value read back after `set` may be another reload's. Such readings are the looks `SawConfig` and `SawState`.

### 2.4 `DelegateEventChannel` (7 actions)

| Event | Code | Record: interval | Place | Fields, and notes |
|---|---|---|---|---|
| `AttachTake` | DC:27-29, EPB:24-25, EPA:61-73, EP:57-64 | around the delegate's `attach`; if that is not called, around the whole call | emitter, driver | `ch`; `result`: `took`, `refused` (it threw), or `noop` (not called) |
| `AttachMark` | DC:30-32 | from last until `attach()` returned | driver | `ch`; `flag`: true, what `set` wrote. A later reading may see a `detach()` |
| `DetachClear` | DC:38-39 | from the call of `detach()` to the entry of the delegate's; if that is not called, to the return | emitter, driver | `ch`; `was`: the delegate's `detach` was called |
| `DetachRelease` | DC:39, EPB:28, EP:69-71 | around the delegate's `detach` | emitter | `ch`; `holder`: whose the attachment is right after, read before the monitor is left |
| `DetachReturn` | DC:40-42 | from last until `detach()` returned | driver | `ch`. Not an instant: the step also leaves the monitor, and another call may enter before the caller reads the clock |
| `EmitRead` | EP:97-109 | around `emit()` | driver | `to`: the channel whose callback got the event, `none` if it was dropped. Put an id into the event's message and wait for the `Awaitable` |
| `CallbackStart` | EP:109-118, EPA:65-66 | the instant `onEvent` begins | the channel's `onEvent` | `ch` |

### 2.5 Looks

A look takes no step. It is one reading of a shared cell, with an interval around that reading, and may stand anywhere.
Where nothing is held it is the way to show what a cell holds, because a reading taken after a step may already be about
another thread's.

| Event | What is read | Condition |
|---|---|---|
| `SawCell` | `stateRef` (DP:48), by reflection | `cell` |
| `SawManager` | a domain's state in the SDK (SM:12) | `domain`, `state` |
| `SawDelegate` | the delegate's own count of `shutdown()` calls | `calls` |
| `SawOutcome` | how a call of `initialize()` made by the test ended; `tid` is the start | `outcome` |
| `SawConfig`, `SawState` | `configRef` (HP:29), by reflection; `getState` (HP:45) | `cfg`; `state` |
| `SawPublished` | the published copy of the properties, `ConfigImpl$SystemPropertiesHolder.systemProperties` (CI:323) | `pv` |
| `SawLoaded` | what `ConfigFactory.load()` returned, no config if it threw; `tid` is the loader. Last record of a load that is no `reload()` | `cfg` |
| `SawAnswer` | what an evaluation answered; `tid` is the evaluation | `code`, `v` |
| `SawAttachment`, `SawFlag` | the delegate's `attachment` (EP:48) and the channel's `attached` (DC:22), by reflection | `holder`; `ch`, `flag` |
| `SawCall` | nothing: the start or the load that the `tid` stands for begins now | it has done nothing yet |

### 2.6 Steps that may be silent

Only steps inside the libraries, and only if the config line names them. A silent step has no record in the whole trace.

| Steps | Leave them silent when |
|---|---|
| `InitCheck`, `InitGuard`, `ClearInited` | there is no recording manager: under `FeatureFlags` (Section 3.3) |
| the same and `Bind` | the test calls `initialize()` itself. The start then begins with `SawCall` and ends with `SawOutcome`. `sharedManager` has to be false: the guard of a shared one would stop the second call |
| `CopyProps`, `PublishProps`, `EnterCache`, `ReadOverrides`, `LastCheck`, `PutAndLeave` | the library cannot be instrumented. The load begins with `SawCall` and has `SawLoaded` |

Record Typesafe Config's six steps if possible. Left silent, the same runs took up to five times as many states, and more
of them could not tell whether a `reload()` had missed a change (7 of 48, against 1).

### 2.7 Actions without a code counterpart, and the count

| Left out | Why |
|---|---|
| `ChangeFile`, `ChangeProperty` | an editor or the application changes the source; no code of the classes or their libraries runs |
| `Done` | model bookkeeping |

That leaves **49** of 52 actions: 28, 14 and 7. The steps of the SDK and of Typesafe Config count, since their code runs in
the test's JVM, and so does `Interrupt`, which is a real interrupt by the SDK.

These have nothing to compare, and the record only says that the step was taken: `ConstructEnd`, `DelegateUp`,
`PublishProps`, `AbandonReload`, `DetachReturn`.

Runs that together have every event:

| Run | Adds |
|---|---|
| two domains of one API; readers and evaluations across the hand-over; `api.shutdown()` | `Bind` to `Publish`, `StoreReady`, `ReadyHandlers`, `Shutdown*`, `Eval*`, `Read` |
| two chains or wrappers over one instance whose start fails | `LosingRead`, `DelegateFails`, `Teardown*`, `StoreFailed`, `ClearInited` |
| `shutdown()` during a `construct()` that then throws | `ConstructThrow` |
| `api.shutdown()` while the delegate's start waits for its own shutdown | `Interrupt` |
| two calls of `initialize()` by the test itself | `SawCall`, `SawOutcome`, `SawDelegate`, `SawCell` |
| two `reload()`s, another load, changes of the file and of a property, evaluations | all of `hocon` but `AbandonReload`; let one content be `broken` |
| a `reload()` whose fiber is interrupted during the load | `AbandonReload` |
| two channels that attach and detach while the delegate emits | all of `channel` |

### 2.8 What exists only in the model

- Where a thread or a call is: `cPc`, `sPc`, `ev[e].pc`, `rPc`, `hev[e].pc`, `aPc`, `xPc`, `em[e].pc`, `dPhase`, `dStop`,
  `interrupted`. The records themselves say so.
- History: `claimer`, `overtaken`, `startedLate`, `readyRan`, `ev[e].late`, `since`, `installers`, `newestInstalled`,
  `lastStore`, `lastReturn`, `hev[e].allowed`, `attachNo`, `aCalls`, `xCalls`, `detachedUpTo`, `em[e].late`, and `attachment.n`.
  `base.tla` derives them from the steps.
- Locks: `cacheLock` and `monitor`.
- Identities: `snap.by` and `cacheTok` stand for the object that CI:58 compares. `adopted` shows when they differed.
- `component`, and the modes as arguments of an action.

## 3. Special considerations

### 3.1 Acceptance

A trace is accepted when some order of the overlapping records is a behaviour of `base.tla`. `Trace.cfg` checks that with
`POSTCONDITION TraceMatched`, on one worker. Do not add the temporal form, `PROPERTIES TraceMatched`: it asks the same of
every order, and orders that did not happen end early, so it rejects good traces whose intervals overlap.

```sh
JSON=$PWD/../out/traces/overtaken.ndjson java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC -config Trace.cfg Trace.tla
```

- Accepted: `Model checking completed. No error has been found.`
- Rejected: `<<"TRACE REJECTED: records consumed", <k>, "of", <n>>>`, and the postcondition is reported false.
- Malformed: `"TRACE: ..."`, and an assumption is reported false.
- To see where a rejected trace stuck, copy `Trace.cfg`, set `Stuck = <k>` and add `INVARIANT NotStuck`. TLC then shows a
  state that consumed `k` records.

Specular's `run_trace_validation` reports `status: "success"` for the first and `status: "error"` for the others.

### 3.2 Rules for the recorder

1. One recorder per run, closed when the run is written. A call left hanging by one run and released later otherwise writes
   into the next run's trace, which is then rejected at its first records.
2. The records of one `tid` stand in the file in the order of its steps. The order between threads does not matter.
3. Every field is what the code showed. Where the tables say "what `set` was given", that is the reading.
4. An interval has to contain the step. When in doubt make it wider: that can cost certainty, but never rejects a good run.
5. A trace may stop in the middle of a call. That is how D-8 and D-11 are shown.
6. Register READY handlers before the bind, and ignore events of another provider's name.
7. An evaluation through the client names a domain that is bound.

### 3.3 State that is hard to reach

**Accesses that need a record in the private copy.** DP:57, 67, 71, 72, 75, 78, 83, 85, 91-92, 108, 114, 115, 119, 122,
128, 137. HP:38, 50, 99, 218, 220, 221, 235.

**The test JVM.** The project's tests run in a forked JVM (`build.sbt:207`) with one flat class loader, so classes of the
test may be put into `dev.openfeature.sdk` and see its package-private members, and `config.strategy` finds a class of the
test. The forked JVM does not inherit the build's system properties: `-Dconfig.trace=loads` has to go through
`Test / javaOptions`, as at `build.sbt:360-365`.

**The SDK's state manager.** Without a manager for the provider the SDK creates one itself (PR:175). To record its steps:

1. Subclass the package-private `FeatureProviderStateManager`; override `getState()` and `initialize(ctx, domain)`.
2. Before the bind, put the object into `ProviderRepository.stateManagers` under a name of its own (reflection:
   `OpenFeatureAPI.providerRepository`, then `stateManagers`). `setProvider` finds and uses it (PR:171).
3. Remove that name right after the bind. While it is there the SDK takes the manager for registered (PR:294-298) and never
   shuts a replaced provider down.

`getState()` does not know the domain: keep the reading in a thread-local and write it when `initialize(ctx, domain)` follows.
Nothing follows if the state was not NOT_READY, so bind such a domain while no other start is running. The client calls
`getState()` too (CL:187), on a thread that has a `tid` already. With an existing manager the SDK skips
`registerGlobalProvider` and the attachment of an `EventProvider` (PR:173-178), which changes nothing for this class.

**Under `FeatureFlags`.** What is registered there is core's wrapper, an `EventProvider`, so the SDK has to create its manager
itself. Leave `InitCheck`, `InitGuard` and `ClearInited` silent.

- `FeatureFlagsFactories.fromProviderWithDomainAsync(provider, domain, ref, Some(api))` runs the same asynchronous build as
  `fromProviderAsync`, and leaves the API in the test's hands. It is package-private to `zio.openfeature`.
- `StoreReady` or `StoreFailed` then runs from last until `getProviderState` of the domain's client is first seen changed.
- Evaluate through `api.getClient(domain)`. An evaluation through `FeatureFlags` changes threads.
- For two registrations give each domain a chain of its own, `FeatureFlags.multiProvider(List(instance))`.
- Closing the layer does not shut down an API it was given. Call `api.shutdown()`.

**Typesafe Config.**

- `System.setProperties(p)`, with `p` a subclass of `Properties` that has taken over all entries.
- The cache: field `cache` of the object in `ConfigImpl$LoaderCacheHolder.cache`, a `HashMap`. It is used only inside the
  library's lock, so the recording subclass needs none.
- `config.strategy`: a class with a public constructor without arguments that calls `DefaultConfigLoadingStrategy`. The
  library reads the property at every load (CF:1241-1246).

### 3.4 Initial state, and the HOCON files

| Component | Before the first record |
|---|---|
| `deferred` | a new instance, bound to nothing |
| `hocon` | file version 0 with content `value`, no override (`pv` 0), `ConfigFactory.invalidateCaches()`, and only then `HoconProvider(path)`: version 0 is in the cache and in `configRef`, as `HoconInit` has it |
| `channel` | a new delegate that is registered with no API; no `attach()` yet |

A file carries its version, so that every config read later says which one it came from. With `N` as version and flag value:

| `c` | The file |
|---|---|
| `value` | `feature-flags { version = N, group { flag = N } }` |
| `retyped` | the flag is a text that is no number |
| `null` | `flag = null` |
| `absent` | the block has only its version |
| `scalarParent` | `group = 5` |
| `badBlock` | `feature-flags = N`. Not while the override is set: the property makes an object that hides the number |
| `broken` | the file does not parse, but its text has `version = N` |

The override is the system property `feature-flags.override = <pv>`. Replace the file by an atomic move. One flag per trace,
read with one getter. `config.file` names the file; tests of this kind run in sequence and restore both properties.

### 3.5 Holding a step on unmodified code

A hold makes a race deterministic. Each of these was tried on the unmodified classes, with the result in the last column.
They replace the list in `analysis-report.md` Section 9, which had no place for D-3, D-5 and D-6.

| Finding | Hold | Then | Seen |
|---|---|---|---|
| D-1 | the evaluation between its two reads: put into `configRef` a `java.lang.reflect.Proxy` for `Config` that passes every call on and waits after `hasPath` | remove the key, `reload()`, let go | GENERAL; asked again, FLAG_NOT_FOUND |
| D-2 | the same | make the parent a scalar, `reload()`, let go | TYPE_MISMATCH; asked again, FLAG_NOT_FOUND |
| D-3 | r1 before its stores: a ZIO `Supervisor` whose `onEffect` waits at the effect whose `trace` names `HoconProvider.scala:221` | change the file, run r2 to its end, let r1 go | both succeed and `getState` is READY, but the older file is served |
| D-4 | r1 in its load: with `-Dconfig.trace=loads` and `System.err` replaced, its `println` waits at r1's first line with `reference.conf` | change the file and the property, start r2, wait until its thread is BLOCKED, let r1 go | r2 succeeds and serves the old file and the old override, and so does `ConfigFactory.load()` |
| D-5 | r1 between its copy and its publication: the trace line `Loading config from properties`. r2 between its publication and its load: a `Thread` that overrides `getContextClassLoader()` | hold r1, change the property, start r2, let r1 end, let r2 go | r2 succeeds and serves the old override |
| D-6 | r1 after its stores and before its caller has the result: the supervisor's `onEnd` | break the file, run r2 to its end, let r1 go | r1 returns last and succeeds, `getState` is ERROR. This is the newer failure, and no defect |
| D-6, older failure | break the file; r1 after its load has failed and before it stores ERROR: as for D-3, at the effect of `HoconProvider.scala:220` | repair the file, run r2 to its end, let r1 go | not tried here, only recorded on the instrumented copy (`hocon-failure-stored-last`): the repaired file is served in state ERROR |
| D-7 | a latch in `construct()` | bind the second chain or wrapper; evaluate through it; let the start succeed or fail | READY, and its handlers ran, while it answers PROVIDER_NOT_READY; after a failed start it stays READY. `FeatureFlags` over two of its own chains reports `Ready` too |
| D-7, hooks (MC-8) | the same, and an evaluation in the `before` stage of a hook of the API (CL:202), which is between the provider's hooks (CL:192) and its getter (CL:213) | let the start end, then the hook | the delegate answered and its hook did not run |
| D-8 | the delegate's `initialize()` until its own `shutdown()`; testkit has `HangUntilShutdown` | call `shutdown()` | it returns, the delegate's is not called, `initialize()` does not end |
| D-9 | a latch in `construct()` | run `shutdown()` to its end, let go | the delegate is started once after that |
| D-10 | the same; then `construct()` or the delegate's `initialize()` throws. Or D-8 with `api.shutdown()`, which interrupts after 3 s | let go | that exception and not `FatalError` |
| D-11 | the delegate's `shutdown()`, after a start that failed | wait | the SDK still says NOT_READY and sent no error event |
| D-12 | an `EventProviderListener` that waits (EP:113-118); its setter is package-private | emit, run `detach()` to its end, let go | `onEvent` begins after `detach()` returned |

- `config.trace` is read once, when the JVM first uses the library (CI:446-478). A `config.strategy` that waits after its
  parse holds the file half of D-4 without it.
- The line `Loading config from properties` contains every system property. Do not write it to a log.
- The supervisor needs `Runtime.enableOpSupervision`, and has to be in a package below `zio` because `ZIO.trace` is private to
  it. Tried with Scala 3 only.
- D-2 and D-12 also occurred in recorded runs where nothing was held, once each in 50 to 60 of them.

### 3.6 Confirming a finding from a trace

Those invariants of `base.tla` that the code breaks are not in `Trace.cfg`, so a run that shows a finding is accepted. Add
`INVARIANT ShowBroken` to a copy of `Trace.cfg`: it always holds, and prints for each accepted order the invariants it broke.
A finding is shown when they are in every line. For calls that never end add `INVARIANT EveryCallEnded`; its violation is the
finding.

| Finding | `ShowBroken` prints | `EveryCallEnded` |
|---|---|---|
| D-1 | `NoMissingAsGeneral`, `AnswerFromOneConfig` | holds |
| D-2 | `AnswerFromOneConfig` | holds |
| D-3 | `ConfigNeverOlder` | holds |
| D-4 | `ReloadSeesFileChange`; for the property `ReloadSeesPropertyChange` | holds |
| D-5 | `ReloadSeesPropertyChange` | holds |
| D-6 | `NoOlderFailureOverSuccess`; for the newer failure `LastReturnedSuccessIsReady`, which is no defect | holds |
| D-7 | `ReadyImpliesServing`, `ReadyHandlersOnlyWhenServing`; after a failed start also `SettledReadyServes`; for MC-8 `HooksMatchAnswer` | holds |
| D-8, D-11 | nothing | **violated** |
| D-9 | `NoInitAfterShutdown` | holds |
| D-10 | `OvertakenInitIsFatal` | holds |
| D-12 | `NoEventAfterDetach` | holds |

Recordings of all twelve gave these results. Two notes:

- A run that shows D-10 through a failing delegate shows D-9 as well, if `shutdown()` returned during `construct()`.
- `SettledReadyServes` is about the time before any `shutdown()`. Under `FeatureFlags` the instance is shut down as soon as its
  chain's start has failed, so some orders of such a run do not break it. `ReadyImpliesServing` is broken in all of them.

An accepted order without the names is possible when records overlap that decide the question: a change of the file and the
start of the `reload()` that should see it, or an emission and a second `attach()` of the same channel. Hold a step, or keep
those two apart.

### 3.7 Size of a trace

The recorded runs took 9 to 260 states, two to three seconds each with the start of the JVM. The search grows with how many
records overlap, not with their number. Six threads without holds were the most that was tried.

### 3.8 What the traces cannot show

Runs that `Trace.tla` rejects although the code allows them:

- a delegate that throws `FatalError` itself: the SDK then stores FATAL, the model says ERROR;
- a delegate in the cell whose `getState` is not READY;
- a READY handler whose two readings lie on both sides of a `shutdown()`, so that no one state has both;
- a `reload()` on a thread with another context class loader (D-14), or evaluations of more than one flag;
- a second `Interrupt`.

Wrong records that it accepts, found by altering one field of a record in 53 real traces (352 of 370 copies were rejected):

- with a shared manager, a handler run or an `EvalState` that names the other domain;
- the `mode` of a call that was interrupted or that the trace ends in;
- a `SawFlag` that names the other channel when both flags are equal, and a `holder` that could have attached by then.
