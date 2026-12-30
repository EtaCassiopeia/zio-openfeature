# Adjusting the trace harness

For whoever validates `spec/Trace.tla` and has to change what the traces record. What a record must contain is in `spec/instrumentation-spec.md`. This file says where each record is made and how to change that.

All commands run in `formal/specular/optimizely/`, with `TLA_JARS` naming the folder that has `tla2tools.jar` and `CommunityModules-deps.jar`. Files:

| Name | File |
|---|---|
| P+ | `../../../optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala` after `apply.sh` |
| F+ | `OptimizelyProvider.scala` in the same directory after `apply.sh` |
| O+ | `../../../optimizely/src/main/java/com/optimizely/ab/ObservingOptimizelyHttpClient.java` after `apply.sh` |
| R | `harness/src/main/java/zio/openfeature/optimizely/trace/Recorder.java`: takes the readings, keeps one log per logical thread, writes the lines |
| K | `SdkParts.java` next to R: wrappers around parts of the Optimizely SDK |
| L | `harness/src/main/java/dev/openfeature/sdk/TracedListener.java`: wrapper around the OpenFeature SDK's listener |
| C | `harness/src/test/java/com/optimizely/ab/RecordingHttpClient.java`: the datafile client of a run without a watchdog |
| T | `harness/src/test/scala/zio/openfeature/optimizely/trace/`: the scenarios. `Run.scala` drives the provider, `Service.scala` is the WireMock service |

P, F and O without the plus are the original files. The specification and the comments in the harness use their line numbers, and also SM, NC, BEP, OZ, PPCM, HPCM as in the table at the top of `instrumentation-spec.md`.

## Rebuild and run again

```sh
bash harness/run.sh                         # instrument, build, run every scenario, collect out/traces/, undo
AUDIT=1 bash harness/run.sh                 # the same, then replay every trace and rewrite trace-coverage.md
ONLY=revision_returns bash harness/run.sh   # only the scenarios whose name contains the text
KEEP=1 bash harness/run.sh                  # leave the private copy instrumented; harness/clean.sh undoes it
TRACES=/tmp/try bash harness/run.sh         # collect there and leave out/traces/ alone; audit.py reads TRACES too

python3 harness/audit.py                              # replay every trace, rewrite trace-coverage.md and audit.json
python3 harness/audit.py one out/traces/lifecycle.ndjson  # replay one trace and print what TLC says
python3 harness/audit.py falsify                      # see that TLC still rejects a wrong value in every field
```

- **Edits of P+, F+ or O+**: `bash harness/apply.sh`, edit the file under `../../../`, `bash harness/patches/update.sh` (writes the edit into the patch), then `run.sh`.
- **Edits of the harness's own files** (R, K, L, C, T): only under `harness/src/`. `apply.sh` copies them over what is in `../../../`.
- `run.sh` finds JDK 21 by itself. It needs `sbt` and loopback ports.
- `audit.py` needs Java, and `tla2tools.jar` with `CommunityModules-deps.jar` in `$TLA_JARS`.
- With everything compiled, `run.sh` takes about 20 s here, `audit.py` 10 s and `audit.py falsify` 20 s.
- After every change run `audit.py` and `audit.py falsify`. The first one also checks that each run still breaks the property it is there for.

A finding counts only when it reproduces on unmodified code. `run.sh` takes the instrumentation out again, also after a failure; check with `git -C ../../.. status --short`, which prints nothing then.

## A trace is not accepted

`audit.py one` prints one of these:

- `TRACE REFUSED: <why>`: the form is wrong. An event or field that `Trace.tla` does not know, a missing field, or times that go back on one thread.
- `TRACE REJECTED: records consumed N of M - next {<<thread, event>>, ...}`: no order of the steps is a behaviour of `base.tla`. The pairs are the records that were next in the order that got furthest. Usually one of them is the record that does not fit.
- `Error: ...`: TLC stopped for another reason, for example at `Invariant TypeOK is violated` after a change of `base.tla`.

Then:

1. Look at these records: `args` is what the step itself read or returned, `state` what the thread saw right after it.
2. To learn which value does not fit, change it in a copy of the trace outside `out/traces/` and replay the copy with `audit.py one`.
3. Find out who is wrong. If the trace ended while a thread was inside a step, another thread may have seen what that step did, and its record is missing (see "Ends at rest" below). If the step happened outside `[start, end]`, move the capture point. Otherwise the model does not do what the code does.
4. If that is not enough, record more: `run.observe("stateRef", "handlers")` in the scenario while the threads are held, or one more field on a record.

## Where each record is made

`step`, `run`, `runIf`, `attempt`, `countDown` (R:371-438) surround one operation: they take `start`, run it, take `end`, and read the fields named last in the call. An arrow leads from the line in the provider to the place that adds the record.

### `initialize()`

| Event | Original line | Now at | Call |
|---|---|---|---|
| `SdkInitialize` | P:106 | P+:125 → R:556 | `initializing` |
| `InitializeCasFresh` | P:114 | P+:135-140 | `step` |
| `InitializeReadLifecycle` | P:115 | P+:141 | `step` |
| `InitializeCasShutDown` | P:120 | P+:147-152 | `step` |
| `InitializeCasFailed` | P:124 | P+:158-163 | `step` |
| `InitializeNewLatch` | P:121, P:127 | P+:278, called at P+:154 and P+:167 | `run` |
| `InitializeReadLatch` | P:133 | P+:173 | `step` |
| `InitializeClearRevision` | P:134 | P+:175 | `run` |
| `InitializeAddHandlerLock`, `InitializeAddHandlerPut` | P:136 | P+:178 → R:580, R:581 | `addHandler` |
| `InitializeStoreHandle` | P:154 | P+:209 | `run` |
| `InitializeCheckRegistered` | P:160 | P+:215 | `step` |
| `InitializeCheckDatafile` | P:174 | P+:231 | `step` |
| `InitializeCallIsValid`, `SdkBlockingTimeout`, `InitializeIsValidAnswer`, `InterruptInitialize` | P:174, P:188 | P+:230, P+:247 → R:586-609 | `isValid` |
| `InitializeOpenLatch` | P:174 | P+:233 | `countDown` |
| `InitializeAwaitReleased`, `InitializeAwaitTimeout`, `InterruptInitialize` | P:176 | P+:235 → R:612-626 | `await` |
| `InitializeCheckWaited` | P:179 | P+:238 | `step` |
| `InitializeReadRevision`, `SdkBlockingTimeout` | P:191 | P+:250 → R:629-642 | `readRevision` |
| `InitializeStoreRevision` | P:191 | P+:251 | `run` |
| `InitializeStoreReady` | P:192 | P+:252 | `run` |
| `InitializeCheckReady` | P:196 | P+:256 | `step` |
| `InitializeUndoReady` | P:196 | P+:257 | `run` |
| `InitializeResetClock` | P:202 | P+:263 | `run` |
| `StartWatchdogPublish` | P:284 | P+:364 | `step` |
| `StartWatchdogSchedule` | P:287 | P+:368-378 | `attempt` |
| `InitializeCheckWatchdog` | P:207 | P+:268 | `step` |
| `InitializeStopWatchdogTake`, `InitializeStopWatchdogShut` | P:293, P:294 | P+:269 → P+:385-390, P+:391 | `step`, `run` |
| `AbortForShutdownTakeHandle`, `AbortForShutdownRemove` | P:225, P:227 | P+:290 → P+:297, P+:300-305 | `step` |
| `AbortForShutdownStoreState` | P:230 | P+:291 | `run` |
| `FailInitializeStopWatchdogTake`, `FailInitializeStopWatchdogShut` | P:293, P:294 | P+:316 → P+:385-390, P+:391 | `step`, `run` |
| `FailInitializeTakeHandle`, `FailInitializeRemove` | P:240, P:242 | P+:317 → P+:297, P+:300-305 | `step` |
| `FailInitializeStoreError` | P:246 | P+:319 | `run` |
| `FailInitializeCasFailed` | P:247 | P+:321-326 | `step` |
| `FailInitializeStoreNotReady` | P:247 | P+:327 | `run` |
| `SdkInitializeReturned`, `SdkInitializeThrew` | SM:31-44 | R:516, R:517 (`Registration.ended`), called by `Run.scala` when the registration has returned, or at the SDK's log line (R:1015) when it runs in the background | |

### `shutdown()`

| Event | Original line | Now at | Call |
|---|---|---|---|
| `ShutdownStoreLifecycle` | P:254 | P+:336 | `run` |
| `ShutdownReadLatch` | P:256 | P+:338 | `step` |
| `ShutdownOpenLatch` | P:256 | P+:339 | `countDown` |
| `ShutdownStopWatchdogTake`, `ShutdownStopWatchdogShut` | P:293, P:294 | P+:340 → P+:385-390, P+:391 | `step`, `run` |
| `ShutdownTakeHandle`, `ShutdownRemove` | P:258, P:261 | P+:341 → P+:297, P+:300-305 | `step` |
| `CloseEventProcessorPutStop` | BEP:104 | K:142 → R:914 | `puttingStop` |
| `CloseEventProcessorStopped` | BEP:106 | K:185 → R:955, added at R:979 | `awaitingConsumer`, `closeEventHandler` |
| `CloseEventProcessorTimeout` | BEP:106 | K:185 → R:960, added at R:980 | the same |
| `CloseEventHandler` | BEP:114 | K:215 → R:981 → R:670 | `closeEventHandler` |
| `CloseConfigManager` | HPCM:156-168 | O+:66, C:33 → R:690 | `closeConfigManager` |
| `CloseClearListeners` | NC:229 | K:91 → R:697 | `clearListeners` |
| `CloseEventExecutor`, `CloseCmabClient` | F:297 | F+:300, F+:301 → R:676 → R:670 | `owned` |
| `ShutdownStoreState` | P:268 | P+:346 | `run` |

### The poller and the handler it runs

| Event | Original line | Now at | Call |
|---|---|---|---|
| `ExecuteUsable`, `ExecuteNotModified`, `ExecuteUnusable`, `ExecuteFailed` | O:55-63 | O+:61, C:28 → R:747, R:745, R:752, R:733 and R:739 | `fetch` |
| `PollAborted` | HPCM:140 | log line → R:1027 | `logged` |
| `SetConfigProject` | PPCM:135 | log line → R:1019, added at R:779 or R:1022 | `logged`, `sending` |
| `SetConfigOptimizely` | PPCM:136 | K:85 → R:780 | `sending` |
| `SendBegin`, `SendNext` | NM:72-83 | K:85, P+:187 → R:801 and R:788 | `sending`, `handling` |
| `HandlerOpenLatch` | P:143 | P+:190 | `countDown` |
| `HandlerReadCaptured` | P:144 | P+:191 | `step` |
| `HandlerReadCurrent` | P:144 | P+:192 | `step` |
| `HandlerEmit` | P:145 | P+:194-197 | `run` |

### The watchdog

| Event | Original line | Now at | Call |
|---|---|---|---|
| `TickReadLifecycle` | P:306 | P+:403 | `runIf` |
| `TickReadClock` | P:307-308 | P+:404 | `step` |
| `TickCasStale` | P:310 | P+:406 → P+:423 | `step` |
| `TickCheckStale` | P:311 | P+:407 | `step` |
| `TickEmitStale` | P:312 | P+:408 | `run` |
| `TickUndoStale` | P:314 | P+:410 → P+:423 | `step` |
| `TickCasReady` | P:318 | P+:414 → P+:423 | `step` |
| `TickCheckReady` | P:319 | P+:415 | `step` |
| `TickEmitReady` | P:320 | P+:416 | `run` |
| `TickUndoReady` | P:321 | P+:417 → P+:423 | `step` |

### Events, evaluations, `track()`, the consumer, the test

| Event | Original line | Now at | Call |
|---|---|---|---|
| `Deliver` | EP:114 | L:35 → R:995 | `deliver` |
| `DecideReadState` | P:478 | P+:593 | `step` |
| `DecideIsValid` | P:483 | P+:598 | `step` |
| `DecideDecide` | P:485-486 | P+:601-605 → R:850, or R:883 where the SDK hands over the impression | `deciding`, `processing` |
| `DecideImpression` | BEP:118 | K:112 → R:885 | `processing` |
| `TrackReadState` | P:461 | P+:566 | `step` |
| `TrackReadConfig` | P:466 | P+:572-573 | `attempt` |
| `TrackEvent` | P:468-470 | P+:578-582 → R:870, or R:883 where the SDK hands over the conversion | `converting`, `processing` |
| `TrackOffer` | BEP:118 | K:112 → R:885 | `processing` |
| `ConsumeItem` | BEP:152-173 | K:147, K:152 → R:936; for `stop` K:195 → R:945 | `consuming`, `consumerDone` |
| `ConsumerInterrupted` | BEP:175 | K:195 → R:946 | `consumerDone` |
| `OwnerClosesClient` | OZ:203 | `Run.ownerCloses` → R:1058 | `ownerCloses` |
| `Observe` | | `Run.observe` → R:1050 | `observe` |

`removeHandler` and `stopWatchdog` serve three callers each and name the event after the caller (`s"${caller}TakeHandle"`), so a search for the full name of such an event finds nothing in P+.

### Where a `state` field is read

| Field | Reader |
|---|---|
| `stateRef`, `lifecycle`, `notificationHandle`, `initLatchRef`, `initialRevisionRef`, `watchdogRef` | P+:109-114 |
| `overdue` | F+:276, with the comparison of P:307-308 at P+:704 |
| `watchdogShut` | R:307, for the executor named at P+:360 |
| `latchOpen`, `latchClosed` | R:328, over the latches named at P+:108 and P+:278 |
| `handlers` | K:76 |
| `projectConfig`, `optimizelyConfig`, `configLatch` | R:706-709, for the manager named at F+:505 or in `Run.callerManaged` |
| `eventQueue` | K:102 |
| `consumer` | K:169 |
| `closed` | the parts named with `part`: K:55, K:65, K:106, K:163, R:710 |
| `sdkState` | L:30, put in at R:554 |

## Add a field to an event

**What the step itself read or returned** belongs in `args`.

1. `step` records one argument: the name is its second parameter, the value what the operation returns. For a second one, write a method in R as `fetch` (R:715) is: `gate`, `begin()`, the operation, `finish()`, and `add(log, event, start, end, args("name1", value1, "name2", value2), look...)`.
2. `Trace.tla`: add the name to the third parameter of the event's `Group` in `Schema`, and compare it in the event's case of `MatchInitialize`, `MatchShutdown`, `MatchPoller`, `MatchTick`, `MatchDecide`, `MatchTrack` or `MatchEvent`.

**What the thread sees right after the step** belongs in `state`.

1. If the field is in the table above, name it at the end of the event's call, and that is all: `trace.run("ShutdownStoreState", () => stateRef.set(...), "stateRef", "lifecycle")`. A record may show more than `Schema` asks for, and all of it is compared.
2. A new field needs a reader next to P+:109: `trace.show("managerRunning", () => Boolean.box(...))`. Booleans, numbers and strings are written as they are, `null` as `none`, everything else as its `toString`, unless `named` (R:1167) knows better.
3. `Trace.tla`: add the new field to `StateFields` and a case for it to `ValidatePostState`. To make a field mandatory for an event, add it to the fourth parameter of its `Group`; a record without it is refused then.
4. `audit.py`: if its values are neither booleans nor calls, revisions or `none`, list them in `POOLS`, from which `falsify` takes its wrong values.

## Add an event

1. `base.tla`: the action, where `Next` reaches it, and its program counter in the list of its thread (`InitPcs` and the others), which `TypeOK` checks. `Trace.tla`: a `Group` line in `Schema` and a case in the matching `Match...`. The event has the name of the action.
2. Record it where the code takes the step:

   | The code | In P+ |
   |---|---|
   | reads or swaps something | `trace.step[Lifecycle]("Name", "saw", () => lifecycle.get())` |
   | writes something | `trace.run("Name", () => stateRef.set(state), "stateRef")` |
   | may throw | `trace.attempt[T]("Name", () => operation)`, which records `threw` |
   | counts a latch down | `trace.countDown("Name", latch)` |
   | matters only if it is true | `trace.runIf("Name", () => condition)` |

   Inside the SDKs there are the methods that K, L and C override, and the log: every message of the SDKs arrives at `logged` (R:1006) on the thread that logged it.
3. Record only what a step of that thread is. If the line does two things that another thread can come between, split it into two calls, as P+:191-192 does with P:144.
4. Reach it with a scenario. `audit.py` finds the action in `base.tla` by itself and lists it in `trace-coverage.md`. Only if the fields are shown by the thread's next record does it need an entry in `SEEN_LATER`, and in `CLOSES` if it closes a part of the client.

## Move a capture point

The interval is taken around the operation in the call, and the look right after it. Nothing else may stand between `begin()` and `finish()`: a wider interval fits more orders, and then a trace may be accepted although the model has the order wrong.

- **To another line**: move the call together with its operation.
- **An earlier start**, when the beginning of the operation cannot be hooked: use `log.last`, the end of the thread's previous record, in place of `begin()`. Example: `closeConfigManager` (R:680).
- **An end in another place than the start**: set `log.open` and `log.openedAt` where the step starts, and call `add` where it ends. Example: `deciding` (R:842) and `processing` (R:876).
- **A later look**: name the field in the call of the thread's next event, and move it in `Schema`.
- **A look before the step** does not exist in this format. Make the step return what it found, which gives an argument.

## Add a scenario

Put it in one of the groups in T; a new group goes into `TraceScenariosSpec.scala`. The name becomes `out/traces/<name>.ndjson` and must be unique.

```scala
Scenario(
  "stale_after_shutdown",
  "D-8: a whole shutdown() right before a tick emits STALE",
  FactoryBuilt.copy(staleAfter = ofMillis(300))           // or CallerManaged; Run.Config has the settings
)(_.serves("r1")) { run =>                                // what the first polls get
  val failure = run.register().ended()                    // setProviderAndWait on a thread of its own
  val emit    = run.hold("watchdog", "TickEmitStale")     // holds the thread before the step's first reading
  run.service.fails()
  emit.reached()
  run.shutdown().result(): Unit
  emit.release()
  run.awaitAny("Deliver")
  run.breaks("NoEventAfterShutdown", "NoDeliveryAfterShutdown")   // audit.py checks this claim
  run.finish()                                            // waits until nothing is under way, writes the trace
  assertTrue(failure.isEmpty, run.arg(null, "Deliver", "type") == "STALE")
}
```

- **Threads**: `i1`, `i2` in the order of the registrations, `d1`, `d2` of the `shutdown()` calls, `e1`, `t1`, `poller`, `watchdog`, `consumer`.
- **Holds**: `run.hold(thread, event)`, or `run.holdAny(event)` for whichever thread comes first. Each works once. Every event from `step`, `run`, `runIf`, `attempt` and `countDown` can be held. The others: `InitializeAddHandlerLock`, `InitializeCallIsValid`, `InitializeAwait` (the wait at P:176), `InitializeReadRevision`, `Execute` (any request), `SendBegin`, `DecideDecide`, `TrackEvent`, `CloseEventProcessorPutStop`, `CloseEventProcessorStopped`, `CloseEventHandler`, `CloseEventExecutor`, `CloseCmabClient`, `ConsumeItem`, `Deliver`, and `SetConfigOptimizely` if the datafile is `Service.DatafileWithTwins`.
- **What the run breaks**: `breaks` if the complete trace shows it, `breaksNow` if only a trace that ends at this moment does. A property that is new here goes into `PROPERTIES` in `audit.py`, a new row of the ledger into `ROWS`.

## What is recorded only in part, and why

`Trace.tla` has one `ValidatePostState`, without weaker variants. It compares whatever a record shows, and `Schema` says what it has to show.

| What | Level | Reason |
|---|---|---|
| Every record | shows the fields that its step wrote, not the whole state | The provider has no lock under which its six atomics and the SDKs' state could be read together. Reading all of it after every step would also slow the threads down between two steps and hide the races |
| `InitializeAddHandlerLock`, `InitializeAwaitReleased`, `InitializeAwaitTimeout`, `InterruptInitialize`, `PollAborted`, `HandlerEmit`, `TickReadLifecycle`, `TickEmitStale`, `TickEmitReady` | event only | What they write exists only in the model, or in the SDK's emitter pool, which has no queue to look into |
| `SdkBlockingTimeout`, `SetConfigProject` | shown by the thread's next record | They happen inside one call of the SDK, which leaves no room for a look |
| `closed`, `latchOpen` | what was seen closed or open must be so in the model, not the other way round | The list is read one by one, while another thread may close or open more. `audit.py` therefore asks each record to show the part or the latch of its own step |
| `sdkState` | compared for the latest registration | `base.tla` keeps only that copy |
| `rejectedStored` | from the request's own `If-Modified-Since` and the recorder's list of the `Last-Modified` values whose datafile the SDK rejected | The SDK does not say why it stored a header |
| `revision` of `ExecuteUsable` | from the response header `X-Trace-Revision` | The event has to be named before the SDK reads the body |
| `CloseEventProcessorPutStop` | no record if the `put` never ends | That is D-19 (`second_shutdown_stuck`) |
| `FeatureFlags` | not driven | It registers a wrapper around the provider, and the SDK's copy of the state is then the wrapper's. It is covered by `formal/lifecycle` |

## What the patch changes besides the records

- Lines that do two things are split, in the order in which the code does them: P:144, P:174, P:191, P:196, P:207, P:247, P:256.
- The three copies of "remove the handler" (P:225-229, P:240-244, P:258-263) are one method, `removeHandler`.
- The comparison of P:307-308 is a method, `overdue` (P+:704), because the look needs it too.
- The first request of the poller waits until the recorder knows the manager (R:757), which it learns in the next statement (F+:505).
- The notification center, the event queue and the consumer's executor are subclasses that report what happens to them. The queue is an `ArrayBlockingQueue` as the SDK's own is, with the same capacity of 1000 unless the scenario asks for less.

Without a scenario the recorder is off (`Recorder.current()`), and the calls only run their operation. The module's own specs pass on the instrumented copy.

They cannot serve as scenarios themselves. `Trace.tla` starts from a provider that was just constructed over a datafile manager without a datafile, with a live event processor, and registered with the SDK itself. The specs seed a datafile, disable the events, call `initialize()` directly, register through `FeatureFlags`, or start no provider.

## What to watch out for

- **Ends at rest**: a recording must not end while a thread is inside a step. `finish()` waits for every call, and like `breaksNow` until every event was delivered and the poller and the watchdog are between two tasks (`Recorder.atRest`). Release their holds before.
- **The first poll starts at construction**, before the scenario's body. To hold it, let the service fail first (`_.fails()`), install the hold, then call `run.service.serves(...)`.
- **`staleAfter`** must not pass between `InitializeResetClock` and the SDK's return. The model assumes that.
- **Holds** give up after 40 s and fail the scenario. Every other wait gives up after 20 s, the test after 90 s.
- **Load**: a scenario that relies on one thread being faster than another fails now and then on a busy machine. Force the order with a hold.
- **`races`** hold nothing, so each run records other orders. `TRACES=/tmp/races ZOF_RACE_SEEDS=40 ONLY=race_ AUDIT=1 bash harness/run.sh` records more of them and replays them.
