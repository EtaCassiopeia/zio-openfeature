# Instrumentation spec: the multi-provider chain (`base.tla`, `Trace.tla`)

The guidance allows no new instrumentation in main code. Every record therefore comes from test code: the thread that calls
the chain, the members, and a recorder attached to the chain. Most of the chain's own steps show there as well, because the
chain, the SDK or the JDK runs test code right after them (2.3). Where a run does not record them, `Trace.tla` treats them as
*silent* steps and checks what they wrote at the next record.

A plain `:115` is a line of `core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala` at commit
`eefde76b`. `.java` files are the SDK's 1.23.0 sources, except `AbstractExecutorService.java`, which is JDK 21's.
`D-n` is a row of the brief's defect ledger.

Two recorders follow this document:

- `../harness/` has a record for every action with code. The logs in `../out/traces/` are its work (`../harness/run.sh`;
  `traces/` elsewhere in this document).
  `../harness/INSTRUMENTATION.md` names the line that writes each record.
- `trace-fixtures/` holds the logs that `Trace.tla` was tested with: runs of the real chain, altered runs that must be
  rejected, the program that recorded them (`TraceRuns.java`) and a checker (`check.py`). They have the records of 2.1 and 2.2
  only, and so check the silent steps.

## 1. Trace event schema

### 1.1 Envelope

One JSON object per line, in the format of `core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala`:

```json
{"seq":7,"point":"MemberInitEnter","arg":"1","state":"NOT_READY", ...}
```

| Field | Content |
|:--|:--|
| `seq` | number, increasing over the whole run |
| `point` | name of the record |
| `arg` | what the record is about: a member, a thread or an evaluation; `""` if nothing |
| `tag` | `trace` |
| `ts` | time of the record |
| `by` | the thread that wrote it |
| `code` | the line of the chain or the SDK that led to it, if one is on the stack |

`Trace.tla` does not read the last four. They are for whoever has to explain a rejected log; the fixtures lack them.

Every value except `seq` is a string: numbers as `"1"`, booleans as `"true"` and `"false"`.

A *member* is named by its instance number, which is the first position in the chain's list that holds the instance. In the
list `a, a, c` the members are `1` and `3`.

### 1.2 Header

The log starts with the setting of the run, which `Trace.cfg` substitutes for the constants of `base.tla`.

1. One `Member` record per position, in list order, with `arg` = position:

   | Field | Values | Constant |
   |:--|:--|:--|
   | `member` | instance number | `MemberAt` |
   | `kind` | `events` if the instance extends `EventProvider`, else `silent` | `EventMember` |
   | `holder` | `other` if something else already holds its event channel, else `free` | `HeldElsewhere` |
   | `attach` | `throws` if its `attach` throws something other than `IllegalStateException`, else `returns` | `AttachThrows` |

2. One `Begin` record, taken before the first call to the chain:

   | Field | Values | Constant |
   |:--|:--|:--|
   | `pool` | min(processors the JVM sees, positions) (`MultiProvider.java:48`, `:141`) | `PoolSize` |
   | `strategy` | `firstMatch`, `firstSuccessful` | `Strategy` |
   | `internals` | `read` if the records carry the chain's private fields (1.3), else `unread` | – |
   | `outcomes` | `named` if an absorbed `shutdown()`, a cancelled `initialize()` and the read of what was captured have records of their own (2.4); otherwise left out | – |
   | `steps` | `recorded` if the chain's own steps have records (2.3); otherwise `silent`, or left out | – |

`Owner`, `Eval`, `ThreadOf` and `DirectEval` are taken from the records that follow.

### 1.3 State fields

`Begin` and every later record carry the state *after* the recorded step. `ValidatePostState` compares all of it.

| Field | Read from | Variable |
|:--|:--|:--|
| `state` | `chain.getState` (:139) | `chainState` |
| `running` | private field `running` (:73) | `running` |
| `shutDown` | private field `shutDown` (:75) | `shutDown` |
| `child<i>`, for each position | private field `childStates` (:71) | `childStates[i]` |
| `attached<i>`, for each position | private field `attachedTo` (:74) | `attachedTo[i]` |
| `holder<m>`, for each member that sends events | the SDK's private field `attachment` (`EventProvider.java:48`): `free` if empty, `chain` if it holds the callback the chain passed to `attach`, else `other` | `channel[m]` |
| `up<m>`, for each member | the member's own flag: true when its `initialize()` ends normally, false when its `shutdown()` ends | `up[m]` |

`running`, `shutDown`, `child<i>` and `attached<i>` need reflection. They are compared if `Begin` says `"internals":"read"`,
and then every record has to have them. Read them if at all possible: they are the only direct check of the silent steps.
Section 3.2 says how.

The records of an evaluation can also carry `captured`: the evaluation whose client metadata the chain's private field
`captured` (:184) holds for the thread, or `none`. It is `captured[ThreadOf[e]]` of the model. The field belongs to a thread,
so no other record can have it.

### 1.4 Event fields

| Field | On | Content |
|:--|:--|:--|
| `caller` | `ShutUnrecord`, `ShutDetach`, `ShutSkip`, `ShutStart`, `MemberShut*` | the thread that called `shutdown()`: the current thread's name up to the first `/` (:241) |
| `error` | `ShutReturn`, `ShutAbsorbed` | number of the member whose failure the call threw, `""` if it returned |
| `interrupted` | `ShutReturn`, `ShutAbsorbed` | the calling thread's interrupt flag |
| `kind` | `MemberEmit` | `READY`, `STALE`, `ERROR`, `FATAL` (a `PROVIDER_ERROR` with the code `PROVIDER_FATAL`), `CONFIG` |
| `n` | `MemberEmit`, `Child*`, `EmitHandled`, `Deliver` | counts the member's events from 1 |
| `event` | `Deliver` | `READY`, `STALE`, `ERROR`, `CONFIG` |
| `fatal` | `Deliver` | whether the details carry the code `PROVIDER_FATAL` |
| `thread` | `EvalCapture`, `EvalDirect` | the evaluating thread |
| `member` | `EvalAsk` | the member asked |
| `meta` | `EvalAsk` | whose client metadata the member's own hook saw: the evaluation's name, or `fallback` for the SDK's default (:330-332) |
| `answer` | `EvalAnswer` | `value`, `notFound` (the code), `notFoundThrown` (the exception), `error`, `thrown` |
| `result`, `at` | `EvalFinally`, `EvalReturn` | `value`, `error`, `thrown`, `notFound` or `general`; the position whose answer it is, `"0"` for the last two |

The chain re-emits an event with the details of the member's event (:156, :179). So a member puts its number and `n` into the
details' message, and `Deliver` takes `arg` and `n` from there.

## 2. Action-to-code mapping

The model has 50 actions. 28 are the beginning or the end of a call, an event or an evaluation, which the test takes part in
(2.1). 21 are steps the chain takes on its own (2.3). One, `OtherRelease`, has a record but no code in the chain (2.5).

### 2.1 Calls, events and evaluations

"Under the lock" means the recorder's lock (3.1). Every record is also taken under it. The fixtures record `InitInterrupt`,
`ShutInterrupt`, `EvalCapture` and `EvalDirect` earlier than this table says: just before the interrupt, or before the
evaluation starts. `Trace.tla` accepts both.

**The initializing thread**

| Action | Code | Record | Trigger point | Notes |
|:--|:--|:--|:--|:--|
| `InitCall` | entry of `initialize` (:81) | `InitCall` | before the call, on the calling thread | the gap up to :82 is D-4's |
| `InitAttach` | :90, :94-97; `EventProvider.java:57-61` | `InitAttach`, `arg` = member | in the member's `attach`, after `super.attach` has returned, under the lock | silent for a member that is not an `EventProvider`: the call is a no-op (`EventProviderAccess.scala:38`) |
| `InitAttachHeld` | :98; `EventProvider.java:61-62` | `InitAttachHeld`, `arg` = member | the same place, `super.attach` has thrown `IllegalStateException` | |
| `InitAttachThrow` | :105-109 | `InitAttachThrow`, `arg` = member | the same place, `super.attach` has thrown anything else | the SDK's own `attach` throws a `NullPointerException` if the channel is held and the member has no name yet (`EventProvider.java:62`, D-11). The fixtures script an exception |
| `InitUndoDetach` | :107, :147-148; `EventProvider.java:69-71` | `InitUndoDetach`, `arg` = member | in the member's `detach`, after `super.detach`, under the lock; only on the initializing thread between `InitAttachThrow` and `InitThrow` | the same `detach` otherwise gives `ShutDetach` |
| `InitInterrupted` | `AbstractExecutorService.java:251-252`, `:257-259` | `InitInterrupt` | on the initializing thread, when it cancels the first member's call (`AbstractExecutorService.java:313`), before `InitCancel` | 3.3 says how it shows, 3.5 when a test may interrupt |
| `InitReturn` | :119 | `InitReturn` | after the call has returned | |
| `InitThrow` | :108, or `MultiProvider.java:166` | `InitThrow` | after the call has thrown | |

**The members' `initialize()`**

| Action | Code | Record | Trigger point | Notes |
|:--|:--|:--|:--|:--|
| `MemberInitEnter` | `MultiProvider.java:145-146` | `MemberInitEnter`, `arg` = member | first statement of the member's `initialize` | |
| `MemberInitReturn`, `CancelledInitReturn` | `MultiProvider.java:147` | the same names, `arg` = member | last statement; set `up` and record in one step under the lock | cancelled: the call has been interrupted. 2.4 if the recorder does not find out |
| `MemberInitThrow`, `CancelledInitThrow` | `MultiProvider.java:146`, `:157` | the same names, `arg` = member | before the exception leaves | the same |

**`shutdown()`**

| Action | Code | Record | Trigger point | Notes |
|:--|:--|:--|:--|:--|
| `ShutCall` | entry of `shutdown` (:128) | `ShutCall`, `arg` = thread | before the owner's call | the initializing thread's own call is silent |
| `ShutDetach` | :134, :147-148; `EventProvider.java:69-71` | `ShutDetach`, `arg` = member, `caller` | in the member's `detach`, after `super.detach`, under the lock | silent for a member that is not an `EventProvider` |
| `MemberShutEnter` | :240, or :231 with one distinct member | `MemberShutEnter`, `arg` = member, `caller` | first statement of the member's `shutdown` | |
| `MemberShutReturn`, `MemberShutThrow` | :240, or :231 | the same names, `arg` = member, `caller` | last statement, before an exception leaves; clear `up` and record in one step under the lock | |
| `ShutInterrupt` | :249-255 | `ShutInterrupt`, `arg` = thread | on the waiting caller's thread, when it passes the interrupt on to a member's thread (:253) | 3.3 says how it shows, 3.5 when a test may interrupt |
| `ShutReturn`, `ShutAbsorbed` | :248-258, or :129 | the same names, `arg` = thread, `error`, `interrupted` | after the owner's call has returned or thrown | absorbed: the call has asked no member for anything. 2.4 if the recorder does not look |

**Events**

| Action | Code | Record | Trigger point | Notes |
|:--|:--|:--|:--|:--|
| `MemberEmit` | `EventProvider.java:97-109` | `MemberEmit`, `arg` = member, `kind`, `n` | before `emit`, holding the lock across both | `emit` only submits a task, so it cannot block |
| `Deliver` | `EventProvider.java:109-117` on the chain's emitter | `Deliver`, `arg` = member, `n`, `event`, `fatal` | in the callback attached to the chain | attach it with `EventProviderAccess.attach(chain, ...)` before `Begin` |

**Evaluations of a long flag**

| Action | Code | Record | Trigger point | Notes |
|:--|:--|:--|:--|:--|
| `EvalCapture` | :187-193 | `EvalCapture`, `arg` = evaluation, `thread` | when the client calls the getter, right after the chain's `before` hook | give each evaluation a client with its own domain. What is registered with the SDK is a provider that records this and passes the hooks and getters on to the chain |
| `EvalDirect` | :280-282, nothing captured | `EvalDirect`, `arg` = evaluation, `thread` | at the strategy's first call, as `EvalRead` (2.3) | a direct call of `getLongEvaluation` |
| `EvalAsk` | :293-303; `FirstMatchStrategy.java:43-46`, `FirstSuccessfulStrategy.java:34-37` | `EvalAsk`, `arg` = evaluation, `member`, `meta` | first statement of the member's getter | the member's `before` hook has run on this thread; keep what it saw in a `ThreadLocal` |
| `EvalAnswer` | `FirstMatchStrategy.java:48-61`, `FirstSuccessfulStrategy.java:38-47` | `EvalAnswer`, `arg` = evaluation, `answer` | before the getter returns or throws | |
| `EvalFinally` | :194-198 | `EvalFinally`, `arg` = evaluation, `result`, `at` | after the client's evaluation has returned | the member at position k answers with the value k, or puts k into its error or exception message, which gives `at` |

### 2.2 Records of no action

`Trace.tla` checks these against the state and takes no step.

| Record | `arg` | When | What is checked |
|:--|:--|:--|:--|
| `Begin` | `""` | see 1.2 | the initial state |
| `Observe` | `""` | whenever a test wants to look | the state fields |
| `EmitHandled` | member, with `n` | the awaitable that the member's `emit` returned has woken up | the chain's callback for that event has ended |
| `EvalReturn` | evaluation, with `result`, `at` | after a direct `getLongEvaluation` | the result |
| `Quiet` | `""` | at the end of the run | nothing is in progress or queued: a re-emission that got lost shows here. 3.5 says when to record it |

### 2.3 The chain's own steps

No code of the test runs inside these steps, but it can still see most of them:

- **After the step** (15): the chain, the SDK or the JDK calls test code next, on the thread that took the step. The record is
  written there. This is exact as long as no other thread changes the chain or writes a record in between (3.1).
- **At the lock** (3): the next thing the thread does is wait for the chain's lock. The test holds that lock, waits until the
  JVM reports the thread as blocked on it, and writes the record.
- **Deduced** (3): the step calls nothing. The record says that the loop went on without asking for this position.

| Action | Code | Recorded | Visible afterwards as |
|:--|:--|:--|:--|
| `InitReset` | :82 | at the lock, :83 | `shutDown` |
| `InitClear` | :83-87 | at the first `attach` (:96), or at the SDK's first `getMetadata` (`MultiProvider.java:149`) if no member is asked to attach | `running`, `child<i>`, `state` |
| `InitKeep` | :90 | deduced, at the same calls | no attach record for a position with `attached<i>` = true |
| `InitRecord` | :99-102 | at the next `attach`, or at the SDK's first `getMetadata` | `attached<i>` |
| `InitUndoUnrecord` | :107, :148 | in the member's `detach`, before `super.detach`, on the initializing thread after `InitAttachThrow` | `attached<i>` |
| `InitUndoSkip` | :107, :148 | deduced, when the call has thrown | `attached<i>`; no `InitUndoDetach` |
| `InitPoolStart` | :111; `MultiProvider.java:141-154` | when the pool creates its first thread | the first `MemberInitEnter` |
| `InitAllDone` | `MultiProvider.java:154-158` | at the lock, :115 | `running` after the final block |
| `InitSomeFailed` | `MultiProvider.java:154-162` | when the failed member's exception is asked for its text (`MultiProvider.java:157`) | `shutDown`, then `ShutDetach` by the initializing thread |
| `InitCancel` | `AbstractExecutorService.java:311-314` | when the initializing thread interrupts the member's call | a member's `initialize()` that never starts |
| `InitFinal` | :115-118 | when the call has returned | `running`, `child<i>`, `state` |
| `ShutFlag` | :129 | at the lock, :130 | `shutDown` |
| `ShutClear` | :130-133 | at the first `getMetadata` after the detach loop (:238), if nothing was detached | `running`, `state` |
| `ShutUnrecord` | :134, :148 | in the member's `detach`, before `super.detach` | `attached<i>` |
| `ShutSkip` | :134, :148 | deduced, at the first `getMetadata` after the loop (:238), for the positions after the last one detached | no `ShutDetach` |
| `ShutStart` | :237-246, :231 | when the chain creates the member's thread (:239); not with one distinct member (:231) | `MemberShutEnter` |
| `ChildDrop` | :155, :167 | when the callback has returned without emitting, and `running` is false | `EmitHandled` with nothing changed |
| `ChildConfig` | :154-155 | when the chain's emitter creates a thread for the event (:156) | `Deliver` |
| `ChildApply` | :160-177 | the same at :179; when the callback has returned without emitting, and `running` is true | `child<i>`, `state` |
| `ChildEmit` | :156, :178-181 | right after `ChildConfig` or `ChildApply`, at the same moment | `Deliver`, `EmitHandled` |
| `EvalRead` | :280-282 | at the strategy's first call, the first member's `getMetadata` (`FirstMatchStrategy.java:44`, `FirstSuccessfulStrategy.java:35`) | `meta` |

**For the coverage count**: 49 actions have code, and the harness has a record for each. 43 are written by the acting thread
and 3 at the lock. The 3 deduced ones cover nothing. That is 46 of 49 (93.9%); `../harness/trace-coverage.md` has the details.

An earlier version of this section said that at most 28 could be covered, and that the other 21 needed a probe inside the
chain, the SDK or the JDK. That was wrong. It counted only the calls of 2.1 as places where test code runs. The calls to
`getMetadata`, the start of a thread, an exception's text and an interrupt are such places too.

### 2.4 Exceptions to one record per action

- **If the header does not say `outcomes: named`**, `MemberInitReturn` and `MemberInitThrow` also stand for the two
  `CancelledInit…` actions, and `ShutReturn` also for `ShutAbsorbed`. `Trace.tla` tries both. `EvalRead` is silent then.
- **If it does not say `steps: recorded`**, all steps of 2.3 except `EvalRead` are silent.
- **If it does**, these may still be silent: `InitReset`, `InitAllDone` and `ShutFlag`, which only a scenario that stops the
  thread there can record; `ShutClear`, which cannot be told apart from the first `ShutUnrecord` once a member is detached;
  `ShutSkip` and `InitUndoSkip` of a position before one that is detached; `ShutStart` with one distinct member. If any other
  of these records is missing, the log is rejected.
- The end of the SDK's own `shutdown()` after a failed `initialize` is always silent (`MultiProvider.java:162`). So are the
  attachment and the release of a member that is not an `EventProvider`.
- An owner's absorbed call can have returned before a new `initialize` resets the flag, while its record comes later.
  `Trace.tla` lets the call end silently in that one case (`SShutAbsorbed`).

### 2.5 Without a counterpart in the chain's code

**Actions**

| Action | Why |
|:--|:--|
| `OtherRelease` | Whatever else held a member's channel lets it go. Record `OtherRelease` (`arg` = member) after its `detach`, under the lock |
| `Done` (`MC.tla`), `Stuck` (`Trace.tla`) | Bookkeeping of the checks |

**Variables that exist only in the model**, to be left out of any post-state comparison: `cycle`, `overtaken`, `shutCalled`,
`shutCycle`, `shutEntered`, `shutEnded`, `lastReported`, `refused`, `viol`, `begun`, `sent`; the `cycle` inside queued events
and `orphans`; in `Trace.tla` also `l`, `absorbed`, `steps`.

**Variables that are a thread's position, a local variable, a task inside an executor, or outside the chain.** They cannot be
read, so they are checked through the records:

| Variable | Checked by |
|:--|:--|
| `initPc`, `initAt`, `attachedNow`, `initOut`, `shutPc`, `shutAt`, `thr`, `evalPc`, `stack` | a record is accepted only at its place in the program |
| `task`, `orphans` | `MemberInit*` |
| `failed`, `interrupted` | `error` and `interrupted` of `ShutReturn` |
| `memberQueue`, `applying`, `chainQueue` | `Child*`, `EmitHandled`, `Deliver`, `Quiet` |
| `captured` | the field `captured` of an evaluation's records (1.3), and `meta` of `EvalAsk` |
| `evalMeta` | `meta` of `EvalAsk` |
| `ownerStatus`, the status of whoever registers the chain, which nobody does here | `event` and `fatal` of `Deliver` |
| `answers`, `result` | `EvalAnswer`; `result` and `at` |

## 3. Special considerations

### 3.1 One sequence, one lock

`Trace.tla` reads the log with one cursor and not, as is usual for concurrent code, with an interval per thread. This is sound
only if the recorder keeps these rules:

- One lock per run. A record takes its number and reads the state under it.
- An effect that cannot block happens under the same lock as its record: `attach`, `detach`, `emit`, `interrupt()`, and a
  member's change of `up`.
- A call that can block (`initialize`, `shutdown()`, a getter) has a record before and another one after it, and never runs
  under the lock.
- A step of 2.3 is recorded a moment after it is taken. So a run says `steps: recorded` only if, at each of these moments, all
  other threads are held or have nothing to do that changes the chain or writes a record. The free-running runs do not. Nor
  does a chain with a member that is listed twice or sends no events, because some of its positions never show.

### 3.2 Reading the chain's fields

Take the private `lock` (:70) by reflection and hold it while reading. No status can change then.

`shutDown` and `attachedTo` change outside that lock. `shutDown` can be read at any point: whoever changes it needs the lock
for its next step (:83, :130).

Read the flags of `attachedTo` **from the last position to the first**. Each loop writes them in ascending order (:89-104,
:107, :134). So if a flag has already changed when it is read, the ones before it changed earlier and are read as changed too.
The reading then fits the order in which each thread wrote, which is all the check needs. Read in ascending order, the flags
can show a later change without the earlier one. That happens with members without events, because their `attach` and `detach`
never wait for the recorder.

Lock order: the recorder's lock first, then the chain's. The chain calls nothing foreign while it holds its own, so this cannot
deadlock.

### 3.3 The recording member

`EventProvider.attach` and `detach` are package-private, and `FaultyProvider` is final. So a member of the chain is a recording
`EventProvider` in the test package `dev.openfeature.sdk`, as `core/src/test/scala/dev/openfeature/sdk/SdkPackageChild.scala`
is. It can pass `initialize`, `shutdown` and the getters on to a `FaultyProvider`, whose scripts then decide what they do.

- It sends events from its own channel. `Fault.Emit` of the inner provider reaches nobody, because the chain is attached to the
  outer one.
- It must not call `super.shutdown()`. That closes the member's emitter, and a second cycle could send nothing.
- It keeps the callback it was given in `attach`, for `holder<m>`.
- A member without events is a plain `FeatureProvider` with the same records for its lifecycle.

It also makes the steps of 2.3 show:

- Its `getMetadata` tells the recorder who asks. The stack says which line of the chain or the SDK that was.
- The exception with which its `initialize` fails has a `toString` that tells the recorder. The JDK calls it on the thread
  that gets the exception from the pool, to wrap it in an `ExecutionException`.
- Its calls run inside an `AbstractInterruptibleChannel`. The JDK closes that channel on the thread that interrupts the call.
- The threads that call the chain, and the ones that run its callbacks, set an `InheritableThreadLocal`. The JDK calls its
  `childValue` on a thread that creates another one. The recorder keeps the chain's emitter threads busy once they have
  delivered an event, so that every re-emission has to create one.

`testkit`'s tests see `FaultyProvider` as well as `TraceProbe` and `SdkPackageChild`, because they depend on core's tests.

### 3.4 Threads

| Thread | Name |
|:--|:--|
| the one that calls `initialize` | `own`, always |
| the ones that call `shutdown()` | anything else without a `/`, such as `owner` |
| the ones that shut members down | `<caller>/multi-provider-shutdown-<member>` (:241), set by the chain |

`caller` is the name up to the `/`. With one distinct member its `shutdown()` runs on the caller's thread (:231), and the same
rule gives the right name.

### 3.5 What a test may do, and when

- **Send events** only from a member whose `initialize()` has been entered at least once.
- **Build the chain** with `FeatureFlags.multiProvider(members, strategy)`, as the guidance asks. It only calls the constructor
  that `TraceRuns.java` calls itself.
- **One `initialize` at a time.**
- **Interrupt the initializing thread** only while a member's `initialize()` is held at a latch and every member the pool can
  reach has been entered. Otherwise the interrupt can arrive before `invokeAll` waits, or after it has ended, which the model
  does not describe.
- **Interrupt a waiting `shutdown()`** only with more than one distinct member, while a member's `shutdown()` is held.
- **Record `Quiet`** when all calls have returned, every awaited `emit` has woken up, and all expected deliveries have
  arrived. Both recorders look at the emitters' pools for this, because a random run cannot know the number: the harness shuts
  them down and waits for their last task, which also ends the run.

### 3.6 Observability findings

The chain has no `LifecycleProbe` points, as `ManagedProvider` has them. So its steps can only be seen through what follows
them, and for these that is not enough or takes a detour:

| Step | What a test can see of it | Matters to |
|:--|:--|:--|
| The reset of `shutDown` (:82), as opposed to the call | Nothing before the lock (:83). The test has to hold the chain's private lock and look at the blocked thread | D-4 |
| The members' return, as opposed to the final block (:115) | The same | D-1 |
| The compare-and-set that starts a shutdown (:129), as opposed to the call | The same, at :130 | D-6 |
| An absorbed `shutdown()` (:129) | It returns like any other, although the members may still be up. Only what it did *not* ask the members for tells the two apart | D-6 |
| The record of an attachment (:99-102), as opposed to the attachment | Only the next call to a member, or the SDK's first one | D-5 |
| The emission (:156, :179), as opposed to the change of status | Only that the chain's emitter creates a thread. The chain's class is final, so a test cannot override `emit` | D-7, D-10 |
| A position that needs no attach or detach (:90, :148) | Nothing. It can only be deduced | – |

`childStates`, `running`, `attachedTo` and `shutDown` have no accessor. A test needs reflection to read them.

### 3.7 Driving the findings

All of these are in `TraceRuns.java`, and in the harness under the same names, and ran on the unmodified chain, held by
latches only. "Violated" lists every scenario property that no longer holds at the end of the recorded run
(`check.py --violated`).

| Finding | How the run is held | Fixture `accept-…` | Violated |
|:--|:--|:--|:--|
| D-1, D-2 | Member 1 held in `initialize()`; `shutdown()` returns; release | `d1-members-start` | `NotReadyAfterShutdown`, `MemberNotLeftUp`, `ReadyMeansMembersUp`, `AttachedWhileRunning` |
| D-2, `initialize` fails | Both held; `shutdown()` returns; release; member 2 throws | `d2-one-fails` | `MemberNotLeftUp`, `FailedInitHasShutDown` |
| D-2, interrupt | Member 1 ignores the interrupt of the initializing thread | `init-interrupted` | `MemberNotLeftUp`, `FailedInitHasShutDown` |
| D-3 | JVM with `-XX:ActiveProcessorCount=1`; member 1 held; `shutdown()` returns; release | `d3-pool1` | `NoInitAfterShutdown`, `NotReadyAfterShutdown`, `MemberNotLeftUp`, `AttachedWhileRunning` |
| D-4, second cycle | Record `InitCall`; `shutdown()` returns; only then call `initialize` | `d4-before-reset` | `ReinitShutsDownAgain`, `NotReadyAfterShutdown`, `NoAttachmentAfterShutdown`, `MemberNotLeftUp` |
| D-4, first use | The same on a new chain; member 2 throws | `d4-first-use` | `ShutDownOncePerInit`, `NoInitAfterShutdown` |
| D-5 | Hold in member 1's `attach` after `super.attach`; `shutdown()` returns; release; member 2 throws | `d5-attaching` | `AttachmentHeldOrReleased`, `NoAttachmentAfterShutdown`, `FailedInitHasShutDown`, `NoInitAfterShutdown`, `MemberNotLeftUp` |
| D-5, members succeed | The same without a failure; member 1 sends `ERROR` | `d5-reemits` | `NoReemitAfterShutdown`, `NoDeliveryAfterShutdown`, `NoAttachmentAfterShutdown`, `NotReadyAfterShutdown`, `NoInitAfterShutdown`, `MemberNotLeftUp` |
| D-6 | Member 2 fails; member 1 held in `shutdown()`; the owner's `shutdown()` returns; release | `d6-second-call` | `ShutdownReturnsAfterMembers` |
| D-7 | Member 1 sends `ERROR`, `READY`, each awaited; the callback on the chain holds the first until the second has arrived | `d7-swapped` | `LastEventMatchesState` |
| D-8 | Member 2 held in `initialize()`; member 1, already up, sends `FATAL`; release | `d8-during-init` | `MemberStatusFollowsEvents` |
| D-9 | `setEventProviderListener` on member 1 holds its `ERROR` before the chain's callback; `initialize` again; release | `d9-cross-cycle` | `NoCrossCycleEvent`, `MemberStatusFollowsEvents` |
| D-9, with a shutdown | The same with a `shutdown()` before the second `initialize` | `d9-after-shutdown` | the same two |
| D-10 | The callback on the chain holds a delivery; `shutdown()` returns; release | `d10-late-delivery` | `NoDeliveryAfterShutdown` |
| D-10, next cycle | The same with a second `initialize` instead | `d10-next-cycle` | `LastEventMatchesState` |
| D-19 | The owner's `shutdown()` held in member 1's `detach`; `initialize` returns; release | `d19-new-cycle` | `NoOldShutdownOnNewCycle`, `ReadyMeansMembersUp`, `AttachedWhileRunning` |

Six more runs violate none: `cycle` (events, a shutdown, a second cycle), `attach-throws`, `shutdown-interrupted` (four
positions, one member twice, a throw and an interrupt), `twice-held-silent` (question 4's members), `evaluations` (nested and
on two threads) and `evaluations-first-successful`.

The harness adds more ways into the same findings (`d1-before-final`, `d1-hangs-until-shutdown`, `d7-two-members`,
`d19-member-going-down`), runs for the rest of the model (`at-lock`, `one-fails`, `undo-overtaken`, `held-elsewhere`,
`attach-throws-after-silent`, `evaluation-across-cycles`) and twelve free-running ones. The last table of
`../harness/trace-coverage.md` says which property each of them breaks.

For D-4 inside the library, hold the call at `LifecycleProbe.Point.InitEntered` (`ManagedProvider.scala:590`), which is after
the library has counted it and before :82.

### 3.8 How the model compares with the real chain

All fields of 1.3 are compared at every record. The first three rows were recorded with `TraceRuns.java` and checked before
`Trace.tla` learned the records of 2.3. The fixtures are still judged as before.

| Logs | Result |
|:--|:--|
| 22 driven runs (3.7) | all accepted |
| 300 free-running runs: 1 to 3 random members and events, one or two `initialize`, up to three `shutdown()` calls from two threads, nothing held | all accepted |
| 286 altered logs: one record left out, two neighbours swapped, or one field changed | 268 rejected. The other 18 are runs the chain could have made: 4 lack a mere observation, 12 swap two independent steps, 2 change a value that makes no difference. Every changed `state`, `up`, `holder` and private field was noticed |
| 308 logs of the harness: seven recordings of its 44 scenarios | all accepted |
| 24 altered logs of the harness, one for each action and field it changes: the change taken out of the record | all rejected at that record |

So no run of the real chain contradicted the model, and the check is sharp enough to notice nearly any single change.

The free-running runs show the findings without any latch. Of the 300, this many end in a state that violates the property, in
every behaviour of the model that matches the log:

| Property | Runs | Property | Runs |
|:--|--:|:--|--:|
| `NoOldShutdownOnNewCycle` | 166 | `NoInitAfterShutdown` | 11 |
| `ShutdownReturnsAfterMembers` | 88 | `NoAttachmentAfterShutdown` | 10 |
| `NotReadyAfterShutdown` | 54 | `AttachmentHeldOrReleased` | 4 |
| `ReadyMeansMembersUp` | 52 | `NoReemitAfterShutdown`, `NoDeliveryAfterShutdown` | 4 |
| `AttachedWhileRunning` | 45 | `LastEventMatchesState` | 1 |
| `MemberNotLeftUp` | 23 | `MemberStatusFollowsEvents` | 1 |
| `FailedInitHasShutDown` | 11 | | |

These counts say nothing about how often this happens in use. The runs place every call within about a millisecond of the
others, and the owner does not wait for its own `shutdown()` before it initializes, which explains the first row.

### 3.9 Running the check

```
cd spec
JSON=../out/traces/<run>.ndjson java -XX:+UseParallelGC -cp tla2tools.jar:CommunityModules-deps.jar \
     tlc2.TLC -config Trace.cfg Trace.tla
```

- **One worker, breadth first** (TLC's defaults). `Trace.tla` refuses anything else.
- **Accepted**: `Model checking completed. No error has been found.`
- **Rejected**: `Temporal property TraceMatched was violated.` In the last state printed, `l` is the line of the log that no
  behaviour could match. The cause is at that line, or shortly before it if the change has no visible effect at first.
- `run_trace_validation` of the trace tools reports `success` for an accepted log, but `error` instead of `trace_mismatch` for a
  rejected one: it looks for the words "Temporal properties were violated", and this TLC names the property. Read `l` in the raw
  output. After a rejected log it also leaves `Trace_TTrace_*` files in `spec/`; delete them.
- **Regression check** after a change to `base.tla` or `Trace.tla`: `python3 trace-fixtures/check.py`, and
  `python3 ../harness/coverage.py`, which checks all of `../out/traces/` and counts the coverage again.
- **Which findings does a new trace reach?** `python3 trace-fixtures/check.py --violated ../out/traces/*.ndjson`.

`Trace.cfg` enables the four structure invariants and the four contracts expected to hold. The scenario properties are not in
it, because the code as it is violates them.

### 3.10 Start of a run

- `Begin` describes a new chain: `state` is `NOT_READY`, no field is set, and no channel is held except by `other`. A chain that
  has been used before cannot be the start of a log.
- The recorder's callback is attached to the chain before `Begin` and stays attached. The model has no owner that comes or goes.
