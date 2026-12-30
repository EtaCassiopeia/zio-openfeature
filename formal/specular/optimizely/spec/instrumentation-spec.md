# Instrumentation spec: the Optimizely provider (`base.tla` / `Trace.tla`)

What a run of the real provider has to record so that `Trace.tla` can replay it, and where in the code each record comes from.

The private copy of the repository may be instrumented, main code included. The SDK jars stay as they are: what happens inside them is seen through their extension points, their log lines and the values they hold. A finding counts only when it reproduces on unmodified code; `../analysis-evidence/` has probes that do this for most rows of the defect ledger, and a way to hold a thread at a source line without changing the bytecode.

| Short name | File |
|---|---|
| P, F | `OptimizelyFeatureProvider.scala`, `OptimizelyProvider.scala` in `optimizely/src/main/scala/zio/openfeature/optimizely/`, at f5621196 |
| O | `optimizely/src/main/java/com/optimizely/ab/ObservingOptimizelyHttpClient.java` |
| SM, EP, PR | `FeatureProviderStateManager`, `EventProvider`, `ProviderRepository` of the OpenFeature Java SDK 1.23.0 |
| OZ, PPCM, BEP, NM, NC, SU | `Optimizely`, `PollingProjectConfigManager`, `BatchEventProcessor`, `NotificationManager`, `NotificationCenter`, `SafetyUtils` of Optimizely `core-api` 4.7.0 |
| HPCM, AEH | `HttpProjectConfigManager`, `AsyncEventHandler` of `core-httpclient-impl` 4.7.0 |

*Factory-built* and *caller-managed* are used as in `base.tla`: the first comes from `make`, `scoped` or `layer` and closes its client, the second from `fromOptimizelyClient`.

## 1. Trace event schema

### 1.1 Lines

NDJSON. One line gives the configuration of the run, every other line is a record:

```json
{"tag":"config","owning":true,"watch":true,"overlapInits":false,"queueCap":2,"note":"D-3: shutdown() during the wait"}
{"tag":"trace","event":"SdkInitialize","tid":"i1","start":1,"end":2,"state":{"sdkState":"NOT_READY"},"read":3}
{"tag":"trace","event":"InitializeCasFresh","tid":"i1","start":4,"end":5,"args":{"won":true},"state":{"lifecycle":"Initialized"},"read":6}
{"tag":"trace","event":"InitializeReadLatch","tid":"i1","start":7,"end":8,"args":{"latch":"latch0"}}
```

| Setting | Meaning |
|---|---|
| `owning` | the provider is factory-built |
| `watch` | it has a staleness watchdog, which means factory-built with a `pollingInterval` (F:310-321) |
| `overlapInits` | an `initialize()` starts before an earlier `initialize()` or `shutdown()` is over |
| `queueCap` | capacity of the event queue: 1000 (BEP:52, :248), or that of a smaller queue the run passes in |
| `note` | for people |

| Field of a record | Meaning |
|---|---|
| `event` | the name of the action in `base.tla`, or `Observe` |
| `tid` | the logical thread (1.2) |
| `start`, `end` | the step happened between these two readings of `System.nanoTime` |
| `args` | what the step itself read or returned (1.4). Left out when the event has none |
| `state`, `read` | the look: fields of 1.3 that the same thread reads right after `end`, and the clock reading after the last of them. Left out when the event has none |

- TLC has 32-bit integers. Replace all readings of a run by their rank, equal readings by an equal rank.
- Per thread, the lines are in the order of its steps, `start` ≤ `end` ≤ `read`, and no record ends before the previous one's look was over. A record may start before the previous one has ended: steps inside one SDK call share the interval of the call.
- Other fields of a record are ignored. Keep the readings themselves there, as strings (`"startNanos":"3574989697311583"`); 3.6 needs them.
- `Trace.tla` refuses a trace with an unknown event, a missing or unknown argument, a missing or unknown `state` field, a `tid` of the wrong kind, or times that go back. More `state` fields than 2.2-2.6 ask for are welcome, and compared.

### 1.2 Threads

| `tid` | One per | First record |
|---|---|---|
| `i1`, `i2`, ... | registration that leads to a call of `initialize()`. The same name stands for the latch and the handler that this call creates | `SdkInitialize` |
| `d1`, `d2`, ... | call of `shutdown()`, whoever makes it | `ShutdownStoreLifecycle` |
| `e1`, ... | evaluation | `DecideReadState` |
| `t1`, ... | call of `track()` | `TrackReadState` |
| `poller` | the datafile manager's polling thread (PPCM:205), with the handlers it runs | |
| `watchdog` | the thread of the executor made at P:281 | |
| `consumer` | the event processor's loop (BEP:139-183) | |
| any other name | thread of the SDK's emitter pool (EP:109); the test | |

`Trace.tla` takes the calls of a run from these first records and the revisions from `ExecuteUsable`. `none` and `latch0` are reserved.

### 1.3 `state`: what a look shows

| Field | Read from | Values |
|---|---|---|
| `stateRef` | P:84 | `NOT_READY`, `READY`, `STALE`, `ERROR` |
| `lifecycle` | P:85 | `Fresh`, `Initialized`, `ShutDown`, `Failed` |
| `notificationHandle` | P:86 | the call whose handler has this id; `none` for -1 |
| `initLatchRef` | P:88 | `latch0` for the constructor's latch, else the call that made it (P:121, P:127) |
| `initialRevisionRef` | P:93 | revision; `none` for null |
| `watchdogRef` | P:96 | true if it holds an executor |
| `watchdogShut` | `isShutdown` of the executor made at P:281 | bool |
| `latchOpen`, `latchClosed` | `getCount` of the latches | list of the latches seen open, seen closed |
| `handlers` | NM:38 of the manager for `UpdateConfigNotification` | list of calls, in the order of registration |
| `projectConfig` | the datafile manager's `getCachedConfig()` (PPCM:109) | revision; `none` for null |
| `optimizelyConfig` | the datafile manager's `getOptimizelyConfig()` (PPCM:182) | the same |
| `configLatch` | PPCM:60 | true if its count is 0 |
| `eventQueue` | BEP:61 | list of `event` and `stop` |
| `consumer` | `isDone` of the future at BEP:95 | `running`, `ended` |
| `closed` | the closed part itself (3.3) | list of the parts seen closed: `eventProcessor`, `eventHandler`, `configManager`, `eventExecutor`, `cmabClient` |
| `overdue` | P:307-308 computed again | bool. Only with a watchdog |
| `sdkState` | SM:12 of the registration's own state manager | as `stateRef` |

### 1.4 `args`: what a step read or returned

| Argument | Values | Meaning |
|---|---|---|
| `won` | bool | what `compareAndSet` returned |
| `saw` | lifecycle; a revision in `InitializeCheckDatafile`; a state in `DecideReadState` and `TrackReadState` | what the read returned |
| `latch` | latch | the one that was read or counted down |
| `threw` | bool | the call ended with an exception |
| `valid` | bool | what `isValid` returned. In `DecideIsValid` an exception counts as false (P:483) |
| `revision` | revision; `none` | what `currentRevision()` returned, or the revision in the answer of the service |
| `had` | bool | `getAndSet(null)` returned an executor |
| `took` | call; `none` | what `getAndSet(-1)` returned |
| `removed` | bool | what `removeNotificationListener` returned (NC:214) |
| `outcome` of `SdkInitializeThrew` | `threwFailed` (P:248), `threwShutDown` (P:117), `threwRejected` (`RejectedExecutionException`, P:287), `threwClosedClient` (the `IllegalStateException` of the closed HTTP client, P:174 or P:188), `threwInterrupted` (`InterruptedException`, P:176) | the exception that left `initialize()`. The model has no others. An `ArithmeticException` from `initWait.toMillis` (P:176) is known as D-7; anything else would be a finding |
| `outcome` of `DecideDecide` | `value`, `general` | a decision, or a failed `Try` (P:485-486) |
| `rejectedStored` | bool | the request's `If-Modified-Since` is the `Last-Modified` of a datafile that the SDK rejected (HPCM:178-180) |
| `stored` | bool | the answer is a 2xx with a `Last-Modified` (HPCM:110-116) |
| `next` | call; `none` | the handler that runs next |
| `handler` | call | whose handler runs |
| `captured`, `current` | revision; `none` | the two reads of P:144 |
| `overdue` | bool | how the comparison at P:308 ended |
| `type` | `CHANGED`, `STALE`, `READY` | the event |
| `reg` | call | the registration whose listener got the event |
| `item` | `event`, `stop` | what the consumer took from the queue |

## 2. Action-to-code mapping

The event has the name of the action, and there is one event per action. `Observe` is no action: the test looks at any `state` fields, for example while a thread is held.

"Around" means: `start` right before the access, `end` right after it. "Last" is the moment the thread's previous record was complete.

### 2.1 Where the records come from

| Place | What it is |
|---|---|
| provider | the private copy of P with the recorder around its lines. Where one line does two things, split it: P:144, P:174, P:191, P:196, P:207, P:247, P:256 |
| driver | the test's own calls: registration, evaluation, `track()`, `Observe`, the owner's close |
| listener | a wrapper around the `EventProviderListener` that the registration has set (SM:17), put in with the package-private `setEventProviderListener` (EP:30) from a helper in package `dev.openfeature.sdk`. Put in a new one for every call, at the entry of `initialize()` and before the `end` of `SdkInitialize`, around the state manager itself and not around the wrapper before it: a retry keeps its state manager, and `reg` has to tell the calls apart |
| center | a subclass of `NotificationCenter` in place of the one made at F:459, or given to the client by the test. It overrides `send` (NC:271) and `clearAllNotificationListeners` (NC:229). `send` gets other notifications too (BEP:231, OZ:433, OZ:1387); only `UpdateConfigNotification` is recorded |
| log | an SLF4J provider of the harness that calls the recorder on the logging thread. The module's test class path has the SLF4J API without a provider. Needed are PPCM:130, :132, :162, :167 and HPCM:140 |
| datafile client | with a watchdog, `execute` and an added `close` in O. Without one, a subclass of `OptimizelyHttpClient` in package `com.optimizely.ab`, passed to `make` (F:245) or to the test's own manager |
| processor | a wrapper around the `BatchEventProcessor` at F:543: an `EventProcessor` that is `AutoCloseable` too, or OZ:204 does not close it (SU:34-45). It records `process` |
| queue | a subclass of `ArrayBlockingQueue`, given to `withEventQueue` (BEP:273) at F:534. It records `put`, `poll` and `take` |
| executor | at F:533, a `ThreadPoolExecutor` with one thread whose `newTaskFor` returns a `FutureTask` with hooks in `get(timeout)` and `done()` |
| event handler | a wrapper around the SDK's `AsyncEventHandler`, passed to `make` with `OptimizelyEvents.Batched`. Its HTTP client leads to WireMock (`RedirectingHttpClient.toLocalhost`, as in `OptimizelyEventDispatchSpec`), and it needs a close timeout, because the default is forever. The wrapper has to be `AutoCloseable`, and is the place to block `dispatchEvent` or to hold `close()` |
| owned resources | wrappers around the list at F:297 |

### 2.2 `initialize()`

`tid` is the call. The place is the provider, unless the interval names another one.

| Event | Code | Interval | `args` | `state` | Notes |
|---|---|---|---|---|---|
| `SdkInitialize` | PR:257, SM:14-18, SM:30, P:106 | driver: from right before the registration to the entry of `initialize()` | | `sdkState` | `NOT_READY`, or `ERROR` when the library repeats a failed start (3.2) |
| `InitializeCasFresh` | P:114 | around the first `compareAndSet` | `won` | `lifecycle` | |
| `InitializeReadLifecycle` | P:115 | around the read | `saw` | | only after a lost P:114. The refusal at P:116-119 is not a step; `SdkInitializeThrew` shows it |
| `InitializeCasShutDown` | P:120 | around | `won` | `lifecycle` | caller-managed, after `saw` = `ShutDown`. If it is lost, the call returns at P:131 |
| `InitializeCasFailed` | P:124 | around | `won` | `lifecycle` | after any other `saw`. If it is lost, the call returns at P:131 |
| `InitializeNewLatch` | P:121, P:127 | around the `set` | | `initLatchRef` | name the latch before the `set` |
| `InitializeReadLatch` | P:133 | around | `latch` | | |
| `InitializeClearRevision` | P:134 | around | | `initialRevisionRef` | |
| `InitializeAddHandlerLock` | P:136 → OZ:1713 → NM:53-63 | the call at P:136 | | | shares its interval with the next one |
| `InitializeAddHandlerPut` | P:136 → NM:65-66 | the call at P:136 | | `handlers` | name the handler object before the call, and its id before P:154. P:150-153 cannot be reached: every call registers a new object |
| `InitializeStoreHandle` | P:154 | around | | `notificationHandle` | |
| `InitializeCheckRegistered` | P:160 | around | `saw` | | P:169 belongs to this step. It has no effect on a manager that runs or was closed |
| `InitializeCheckDatafile` | P:174 | around `getCachedConfig` | `saw` | | factory-built only |
| `InitializeCallIsValid` | P:174 (caller-managed) and P:188 → OZ:192-194 → PPCM:157-158 | the call of `isValid` | `threw` | | always recorded. If it threw, this is the only record of the call |
| `SdkBlockingTimeout` | PPCM:161-163, inside P:174, P:188 or P:191 | the same call, or that of `currentRevision()` | | | log: only if this thread logged PPCM:162 during the call. Stands before the record of the answer |
| `InitializeIsValidAnswer` | PPCM:160, :170 | the same call | `valid` | `configLatch` | |
| `InterruptInitialize` | P:176; PPCM:166-170 | around the `await` that threw `InterruptedException`; or the call of `isValid`, in place of the answer, if this thread logged PPCM:167 | `valid`, only for `isValid` | | |
| `InitializeOpenLatch` | P:174 | around `countDown` | `latch` | `latchOpen` | |
| `InitializeAwaitReleased` | P:176 | around the `await` that returned true | | | |
| `InitializeAwaitTimeout` | P:176 | around the `await` that returned false | | | |
| `InitializeCheckWaited` | P:179 | around | `saw` | | P:183 belongs to it |
| `InitializeReadRevision` | P:191 → P:219-221 → OZ:1247-1254 | around `currentRevision()` | `revision` | | add `configLatch` when the call had a `SdkBlockingTimeout` |
| `InitializeStoreRevision` | P:191 | around the `set` | | `initialRevisionRef` | |
| `InitializeStoreReady` | P:192 | around | | `stateRef` | |
| `InitializeCheckReady` | P:196 | around the read | `saw` | | |
| `InitializeUndoReady` | P:196 | around the `set` | | `stateRef` | |
| `InitializeResetClock` | P:202 | around | | `overdue` | |
| `StartWatchdogPublish` | P:281-284 | around the `compareAndSet` | `won` | `watchdogRef` | |
| `StartWatchdogSchedule` | P:287 | around | `threw` | `watchdogShut` | |
| `InitializeCheckWatchdog` | P:207 | around the read | `saw` | | |
| `InitializeStopWatchdogTake` | P:207 → P:293 | around | `had` | `watchdogRef` | `stopWatchdog` has three callers; the event is named after the caller |
| `InitializeStopWatchdogShut` | P:207 → P:294 | around | | `watchdogShut` | only if `had` |
| `AbortForShutdownTakeHandle` | P:225, from P:161 and P:180 | around | `took` | `notificationHandle` | |
| `AbortForShutdownRemove` | P:227 → NC:214 | around | `removed` | `handlers` | only if `took` is a call |
| `AbortForShutdownStoreState` | P:230 | around | | `stateRef` | the return at P:162 or P:181 belongs to it |
| `FailInitializeStopWatchdogTake` | P:239 → P:293, from P:184 and P:210 | around | `had` | `watchdogRef` | |
| `FailInitializeStopWatchdogShut` | P:239 → P:294 | around | | `watchdogShut` | cannot be reached (2.7) |
| `FailInitializeTakeHandle` | P:240 | around | `took` | `notificationHandle` | |
| `FailInitializeRemove` | P:242 → NC:214 | around | `removed` | `handlers` | only if `took` is a call |
| `FailInitializeStoreError` | P:246 | around | | `stateRef` | |
| `FailInitializeCasFailed` | P:247 | around the `compareAndSet` | `won` | `lifecycle` | |
| `FailInitializeStoreNotReady` | P:247 | around the `set` | | `stateRef` | only if the one before was lost |
| `SdkInitializeReturned` | SM:31 | driver: from last to the return of the registration | | `sdkState` | |
| `SdkInitializeThrew` | SM:32-44 | driver: from last to the exception of the registration | `outcome` | `sdkState` | take the exception where it leaves `initialize()`; PR:262-274 wraps it |

### 2.3 `shutdown()`

`tid` is the call. A caller-managed provider goes from P:258-263 straight to `ShutdownStoreState`.

| Event | Code | Interval | `args` | `state` | Notes |
|---|---|---|---|---|---|
| `ShutdownStoreLifecycle` | P:254 | around | | `lifecycle` | |
| `ShutdownReadLatch` | P:256 | around `initLatchRef.get` | `latch` | | |
| `ShutdownOpenLatch` | P:256 | around `countDown` | `latch` | `latchOpen` | |
| `ShutdownStopWatchdogTake` | P:257 → P:293 | around | `had` | `watchdogRef` | |
| `ShutdownStopWatchdogShut` | P:257 → P:294 | around | | `watchdogShut` | only if `had` |
| `ShutdownTakeHandle` | P:258 | around | `took` | `notificationHandle` | |
| `ShutdownRemove` | P:261 → NC:214 | around | `removed` | `handlers` | only if `took` is a call |
| `CloseEventProcessorPutStop` | P:265 → OZ:204 → BEP:104 | queue: around `put` | | `eventQueue` | a `put` that never ends leaves no record |
| `CloseEventProcessorStopped` | BEP:106, :113 | executor, event handler: from before `get` to the entry of the event handler's `close` | | `consumer`, `closed` | `get` returned. Shows `eventProcessor` |
| `CloseEventProcessorTimeout` | BEP:106, :110-113 | the same | | `closed` | `get` threw `TimeoutException`. Shows `eventProcessor` |
| `CloseEventHandler` | BEP:114 → SU:34-45 → AEH:191-229 | event handler: around `close` | | `closed` | shows `eventHandler` |
| `CloseConfigManager` | OZ:206 → HPCM:156-168 | datafile client: from last to the end of its `close` | | `closed` | shows `configManager`. Starts at last, because HPCM:159 (PPCM:226, :238) interrupts a fetch before the client closes |
| `CloseClearListeners` | OZ:207 → NC:229-233 | center: around | | `handlers` | |
| `CloseEventExecutor` | P:266, F:297, F:300-301 | owned resources: around the first `close` | | `closed` | shows `eventExecutor` |
| `CloseCmabClient` | P:266, F:297 | owned resources: around the second `close` | | `closed` | shows `cmabClient`. An injected event handler has an HTTP client of its own; the default one shares this one (F:521-531) |
| `ShutdownStoreState` | P:268 | around | | `stateRef` | the return belongs to it |

### 2.4 The poller

`tid` is `poller`. `overdue` belongs to the `state` of the first three only with a watchdog.

| Event | Code | Interval | `args` | `state` | Notes |
|---|---|---|---|---|---|
| `ExecuteUsable` | O:55-63, HPCM:110-117, :133-138 | datafile client: from right before the request until `execute` returns, with the observer run | `revision`, `rejectedStored` | `overdue` | a 200 whose datafile the SDK accepts. If it is the served revision again, this is the only record of the poll |
| `ExecuteNotModified` | O:55-63, HPCM:105-108 | the same | `rejectedStored` | `overdue` | a 304 |
| `ExecuteUnusable` | O:55-63, HPCM:110-119, :139-140 | the same | `stored`, `rejectedStored` | `overdue` | any other answer below 400, one whose body breaks off included |
| `ExecuteFailed` | O:57-59, HPCM:118-119, :139-140 | datafile client: around `execute` | `rejectedStored` | | a status from 400, or no answer |
| `PollAborted` | PPCM:226, :238, HPCM:161, :139-140 | log: from last to HPCM:140 | | | only after an `ExecuteUsable` with a new revision whose body the close cut off |
| `SetConfigProject` | PPCM:135 | log, center: from PPCM:130 or :132 to the entry of `send` | | | shares its interval with the next one |
| `SetConfigOptimizely` | PPCM:136-137 | the same | | `projectConfig`, `optimizelyConfig`, `configLatch` | look at the entry of `send` |
| `SendBegin` | PPCM:145 → NC:271 → NM:72-76 | center: from the entry of `send` to the entry of the first handler, or to the end of `send` | `next` | | |
| `HandlerOpenLatch` | P:143 | around | `handler`, `latch` | `latchOpen` | |
| `HandlerReadCaptured` | P:144 | around `initialRevisionRef.get` | `captured` | | |
| `HandlerReadCurrent` | P:144 → P:219-221 | around `currentRevision()` | `current` | | the comparison P:611-612 belongs to it |
| `HandlerEmit` | P:145 → EP:97-109 | around | | | |
| `SendNext` | NM:74-83 | center: from the end of the handler to the entry of the next one, or to the end of `send` | `next` | | also when `send` ends with the iterator's exception |

### 2.5 The watchdog

`tid` is `watchdog`, the place is the provider. A tick that finds the lifecycle changed at P:306 does nothing and leaves no record.

| Event | Code | Interval | `args` | `state` |
|---|---|---|---|---|
| `TickReadLifecycle` | P:306 | around | | |
| `TickReadClock` | P:307-308 | around both lines | `overdue` | |
| `TickCasStale` | P:310 | around | `won` | `stateRef` |
| `TickCheckStale` | P:311 | around | `saw` | |
| `TickEmitStale` | P:312 → EP:97-109 | around | | |
| `TickUndoStale` | P:314 | around | `won` | `stateRef` |
| `TickCasReady` | P:318 | around | `won` | `stateRef` |
| `TickCheckReady` | P:319 | around | `saw` | |
| `TickEmitReady` | P:320 → EP:97-109 | around | | |
| `TickUndoReady` | P:321 | around | `won` | `stateRef` |

### 2.6 Events, evaluations, `track()`, the consumer, the owner

| Event | `tid` | Code | Interval | `args` | `state` | Notes |
|---|---|---|---|---|---|---|
| `Deliver` | pool thread | EP:113-114, SM:54-66 | listener: around the state manager's `onEmit` | `type`, `reg` | `sdkState` | the copy of registration `reg` |
| `DecideReadState` | evaluation | P:478 | around | `saw` | | the only record unless `READY` or `STALE` (P:481) |
| `DecideIsValid` | evaluation | P:483 → OZ:192 | around the `Try` | `valid` | | the last record if false |
| `DecideDecide` | evaluation | P:485-486 → OZ:1571, :1467 | from before the call to the entry of `process`, or to the end of the `Try` | `outcome` | | |
| `DecideImpression` | evaluation | BEP:118-129 | processor: around `process` | | `eventQueue` | |
| `TrackReadState` | call | P:461-464 | around the read | `saw` | | the only record unless `READY` or `STALE` |
| `TrackReadConfig` | call | P:466 | around `getProjectConfig` | `threw` | | the last record if true |
| `TrackEvent` | call | P:468-470 → OZ:397 | from before the call to the entry of `process`, or to the exception | `threw` | | the last record if true |
| `TrackOffer` | call | OZ:424 → BEP:118-129 | processor: around `process` | | `eventQueue` | |
| `ConsumeItem` | `consumer` | BEP:152-173 | queue: around `poll` or `take`. For `stop` it ends at the task's `done()` | `item` | `eventQueue`, `consumer` | a `poll` that returns nothing has no record |
| `ConsumerInterrupted` | `consumer` | BEP:175-176 | executor: from last to `done()` | | `consumer` | |
| `OwnerClosesClient` | the test | OZ:203-212 | driver: around the test's `close()` of the client | | `handlers`, `closed` | caller-managed only. Shows `configManager` |

### 2.7 Actions without code, and events that compare nothing

There are 96 actions and 95 events.

- **No code counterpart**: `DeadlinePasses`, the passing of `staleAfter`. `Trace.tla` takes it in a silent step right before a `TickReadClock` that found the clock overdue.
- **Code that cannot be reached**: `FailInitializeStopWatchdogShut`. A watchdog exists only after READY, and no path leads from there to `failInitialize`; two exhaustive runs of the model did not reach it either. It has code, so it stays in the count.
- **Event only**, because what the action writes cannot be seen: `InitializeAddHandlerLock`, `InitializeAwaitReleased`, `InitializeAwaitTimeout`, `InterruptInitialize`, `PollAborted`, `HandlerEmit`, `TickReadLifecycle`, `TickEmitStale`, `TickEmitReady`. The event's name tells what `await` returned.
- **Seen one record later**: `SdkBlockingTimeout` and `SetConfigProject`. The SDK leaves no room for a look, and the thread's next record shows what they wrote.

### 2.8 Variables that are not compared

- Exist only in the model: `cycle`, `removals`, `announced`, `usableSinceStale`, `alarms`, `reallyOverdue`, `clockAhead`, `iCycle`, `iAfterDown`, `iDownAfterLook`, `dCycle`, `kReallyOverdue`, and the program counters.
- `pool`: the emitter pool has no queue to look into (EP:27-28). An event is compared when it leaves, by `type` and `reg` of `Deliver`.
- `queued` and `lost` in `tResult` are the model's judgement. What the code shows is `eventQueue` and `consumer`.

Everything else is compared, the local variables of a call through `args`, `rejectedStored` through the next `Execute...` record.

## 3. Special considerations

### 3.1 Validating a trace

```sh
JSON=<absolute path of the trace> java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC -config Trace.cfg Trace.tla
```

One worker, which is the default. Without `JSON` the file is `../out/traces/trace.ndjson`.

| Result | Output |
|---|---|
| accepted | `Model checking completed. No error has been found.` |
| rejected: the records have the right form, and no order of them is a behaviour of `base.tla` | `TRACE REJECTED: records consumed`, how many of how many, and which threads and events were next; then `Temporal property TraceMatched was violated` |
| refused: the records do not have the form of this document | `TRACE REFUSED:` and why, then a false assumption |

`run_trace_validation` reports an accepted trace as `success`. It does not know this wording of a violated property, so it reports the other two as `error`, never as `trace_mismatch`. Search its `raw_output` for `TRACE REJECTED` and `TRACE REFUSED`: TLC can spread the message over several lines, and prints a whole behaviour after a rejection.

A rejected trace names the threads that could not go on in the order that got furthest. `Observe` records narrow it down.

### 3.2 What a run has to look like

`Trace.tla` starts with a provider that was just constructed over a datafile manager without a datafile.

**Construction**
- Put the recorder in place first. The manager polls from F:499 on.
- Never seed a datafile (`readyClient`, `withDatafile`).
- Factory-built: `make` (F:245) with `OptimizelyEvents.Batched` and an injected event handler. `Disabled`, or the constructor with `closeOnShutdown = true`, has no event processor and does not fit.
- Caller-managed: `fromOptimizelyClient`, or the constructor when `initWait` has to be short, over a client from `wiredClient(deferStart = true)`. Without `deferStart` the construction waits for a datafile, and a timeout there opens the SDK's latch.
- No other handler for `UpdateConfigNotification` on the same center.

**Registration**
- Register with the Java SDK itself: `OpenFeatureAPI.createIsolated`, then `setProviderAndWait`, each call on a thread of its own. `FeatureFlags` registers a wrapper (`ManagedProvider`), and the SDK's copy of the state is then the wrapper's.
- A new cycle: bind another provider in the slot, which makes the SDK shut this one down on an executor (PR:261, :277-318), then register this one again. That gives it a fresh copy of the state. The SDK reuses the copy of a provider that is still registered (PR:171-180), and a provider belongs to one API instance at a time (`OpenFeatureAPI:389-401`). Done while the first registration still initializes, this makes two calls overlap (`overlapInits`).
- A retry after a failed start: `ProviderStateAccess.retryFailedInit(api, domain, provider)`. The copy stays, and `SdkInitialize` shows `ERROR`.

**Service**
- WireMock on the loopback address, through `LoopbackWireMock`. Give every 200 a `Last-Modified` of its own, unless the run needs an answer without one.
- The recorder has to name the event when `execute` returns, before the body is parsed. Let the stub add response headers with the kind of the answer and its revision.
- Record `Execute...` on the polling thread only. On a closed client every read of the datafile sends a request through the same HTTP client on the reader's own thread (PPCM:173).
- No record for a request that begins after the datafile client was closed. A 304 only to a request with `If-Modified-Since`.

**Evaluations and `track()`**
- An existing flag, a targeting key, and an event of the datafile (`purchase` in `datafiles/track.json`). The test datafiles have `sendFlagDecisions`, so every decision queues one impression.
- Leave them out of caller-managed runs, whose clients have no event processor.

**Time**
- `staleAfter` must not pass between P:202 and the SDK's return, nor while a second, no-op `initialize()` is on its way back to the SDK. The model assumes this.
- Every tick leaves at least three records. The check interval is `min(pollingInterval, staleAfter / 2)` (F:315); 50 ms or more keeps traces short.

**Faults**
- Interrupt the initializing thread at P:176, or inside `isValid` while no datafile has loaded. With the flag set, `await` throws even on an open latch, which the model leaves out. No interrupts during `shutdown()`.
- For `CloseEventProcessorTimeout`, block `dispatchEvent` on a batch that was flushed because it was full (`batchSize` 1). On the last flush the stop signal has left the queue already, while the consumer has not ended.
- `OwnerClosesClient` is one step in the model and several in the code. Keep registrations and removals of handlers away from it.

End the recording when every call has returned and every event was delivered, unless a thread is stuck by design (D-19).

### 3.3 State that is hard to read

| Field | How |
|---|---|
| `closed`: `configManager`, `cmabClient`, `eventHandler` | whether the Apache connection pool of that `OptimizelyHttpClient` is shut: `getHttpClient()` (package-private, helper in `com.optimizely.ab`), then by reflection `InternalHttpClient.connManager` and `PoolingHttpClientConnectionManager.isShutDown`. The clients are `HPCM.httpClient` (public, :66), the one made at F:503, and `AEH.httpClient` (public, :71) |
| `closed`: `eventProcessor` | `isStarted` is false (BEP:72, reflection). The field is not volatile: read it on the closing thread, after BEP:113 |
| `closed`: `eventExecutor` | `isShutdown` of the executor made at F:533 |
| `handlers` | the private map NM:38, by reflection, copied under `synchronized (map)`. The manager comes from `getNotificationManager(UpdateConfigNotification.class)` (NC:107) |
| `optimizelyConfig` | ask the datafile manager. The client's own `getOptimizelyConfig()` first waits for the datafile (OZ:1248) |
| `sdkState` | the state manager is package-private: helper in `dev.openfeature.sdk`, `getState()` (SM:92) |
| names of latches, handlers, ids | three maps of the recorder, filled before the object can be seen by another thread. The constructor's latch is `latch0` |

### 3.4 Threads and intervals

- The initializing calls, the `shutdown()` calls, the poller, the watchdog, the emitter pool, the consumer and the evaluations all interleave. Every thread writes its own buffer, and nothing else is shared. A lock in the recorder would hide the races that the runs are for.
- A look comes right after the step, on the same thread, and before the thread's next step. Another thread may write in between; `Trace.tla` allows for that.
- These records share the interval of one SDK call, and only the last of them has a look: `InitializeAddHandlerLock` and `InitializeAddHandlerPut`; `InitializeCallIsValid`, `SdkBlockingTimeout` and `InitializeIsValidAnswer`; `SdkBlockingTimeout` and `InitializeReadRevision`; `SetConfigProject` and `SetConfigOptimizely`.
- To force an order, hold the thread before `start` is taken. If it is held inside an interval, the record still fits, but it also fits orders in which the step came early.
- A run in which nothing overlaps checks one order only. Record some runs without holding any thread.

### 3.5 Paths to drive

One trace per row reaches what the hunting configurations found. "Before P:287" means between the thread's previous record and that step.

| Row | Hold | Meanwhile, or then | Property |
|---|---|---|---|
| D-1 | nothing | after READY on r1 the service gives r2, then r1 | `EveryServedChangeAnnounced` |
| D-2 | nothing | after READY only unusable answers for longer than `staleAfter`, one with a `Last-Modified` and 304s after it. For the recovery, failures until STALE and then an unusable answer | `StalenessHonest`, `RecoveryHonest` |
| D-3 | nothing | `shutdown()` while `initialize()` waits at P:176 | `OvertakenInitThrows`, `NoFalseReady` |
| D-4 | `initialize()` before P:287 | `shutdown()` | `NoRejectedExecution` |
| D-5 | `initialize()` before P:188 | `shutdown()` until the datafile client is closed | `NoClosedClientError` |
| D-6 | `initialize()` before P:192, caller-managed already before P:188 | a whole `shutdown()`; then hold before P:196 and look at the state | `NeverReadyAfterShutdown` |
| D-7 | nothing | interrupt at P:176, or the owner closes the client before P:174 or P:188; then the retry | `RetryNotSilent`, `NoFalseReady` |
| D-8 | the tick before P:312 or P:320 | a whole `shutdown()` | `NoEventAfterShutdown` |
| D-9 | the handler before P:145 | a whole `shutdown()` | `NoEventAfterShutdown` |
| D-10 | the pool thread before the listener | a whole `shutdown()` | `NoDeliveryAfterShutdown` |
| D-11 | the first of two deliveries | the second one | `SdkStateFollows` |
| D-12 | the first `initialize()` inside `isValid` at P:174 (no datafile yet), or before P:154 | `shutdown()`, then the next `initialize()` | `CycleIsolation` |
| D-13 | `shutdown()` before P:256, P:258 or P:268 | the next `initialize()` | `CycleIsolation` |
| D-14 | the handler between the two reads of P:144 | `shutdown()`, then the next `initialize()`, which waits at P:136 until the notification is over: let the handler go on then | `NoCrossEvent` |
| D-16 | nothing | caller-managed, no datafile: `shutdown()` during P:174 | `WaitReleasedByShutdown` |
| D-17 | `shutdown()` in the event handler's `close`; or `track()` before P:466 | `track()`; or `shutdown()` until the datafile client is closed | `TrackNotLost`; `TrackDocumentedError` |
| D-18 | an evaluation before P:485 | `shutdown()` until the datafile client is closed | `EvaluationAnswer` |
| D-19 | the first `shutdown()` in the event handler's `close`, with a small queue | evaluations until the queue is full; then the second `shutdown()` | `NoStuckClose` |
| D-24 | nothing | the first datafile, then failures for longer than `staleAfter`, then `initialize()` | `StalenessHonest` |
| D-31 | `initialize()` before P:192 | a new revision | `ChangeNotBeforeReady` |

Model checking found three more, which the ledger does not have (`brief-coverage.md`). All three are shown here with a caller-managed client. The second one also affects a factory-built provider with a very short `blockingTimeout`:

| Finding | Hold | Meanwhile, or then | Property |
|---|---|---|---|
| a handler opens the next cycle's latch | the first `initialize()` before P:133 | `shutdown()` stores `ShutDown`; the second `initialize()` stores its latch at P:121. The first one goes on, reads that latch and registers its handler; the first datafile arrives | `LatchIsolation` |
| no later change is announced | the poller at PPCM:136, for the first datafile, with a debugger (`HoldAt`) | the SDK's blocking timeout passes inside P:174, and `initialize()` reaches READY with `none` captured at P:191. Then changes | `EveryServedChangeAnnounced` |
| a handler is never removed | the second `initialize()` before P:115, then `shutdown()` before P:258 | the first call was interrupted at P:176 and left its handler. The second one meets `ShutDown`, starts a cycle, overwrites the handle at P:154, and fails | `HandlerRemovedOnce` |

### 3.6 Showing that a run breaks a property

`Trace.tla` accepts these runs, because the model breaks the property as the code does. This module says whether a recorded run really breaks it. Check it with `Trace.cfg` and one more line, `INVARIANT Shown`:

```tla
---- MODULE Shown ----
EXTENDS Trace
Shown == ThreadsWithEvents = {} => ~OvertakenInitThrows
====
```

If TLC completes without an error, every order that fits the records breaks the property. If it reports `Shown`, some order does not, and the intervals are too wide (3.4). This was tried on synthetic traces for `OvertakenInitThrows`, `NoEventAfterShutdown`, `NeverReadyAfterShutdown`, `WaitReleasedByShutdown` and `RetryNotSilent`.

- Broken for good, so any complete trace will do: `OvertakenInitThrows`, `NoFalseReady`, `NoRawException` and its parts, `LatchIsolation`, `CycleIsolation` and its parts, `NoEventAfterShutdown`, `NoDeliveryAfterShutdown`, `ChangeNotBeforeReady`, `RecoveryHonest`, `EvaluationAnswer`, `TrackHonest` and its parts.
- Broken for a while: `NeverReadyAfterShutdown`, `WaitReleasedByShutdown` and `NoStuckClose` while a thread is held or stuck; `RetryNotSilent`, `HandlerRemovedOnce`, `SdkStateFollows` and `EveryServedChangeAnnounced` at rest, before the next call. Check a copy of the trace that ends there: keep the records whose step and look were over, at a moment when every thread is held or at rest.
- `StalenessHonest` cannot be shown this way, because a trace says nothing about how much time passed. The clock readings do: a tick that begins more than `staleAfter` after the last usable answer leaves READY behind.
