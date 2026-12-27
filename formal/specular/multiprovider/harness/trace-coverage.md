Real coverage: 46/49 (93.9%); 18/49 without event-only actions

Counted by `python3 harness/coverage.py`, which fails if the line above or a status below says anything else. It takes
about 20 seconds and needs no build. The 44 traces of the run, not kept here, were all accepted in full by `spec/Trace.tla`;
`harness/run.sh` records them again into `out/traces/`, which is what `traces/` stands for below.

`:115` is a line of `LongAwareMultiProvider.scala` at `eefde76b`, `.java` files are the SDK's 1.23.0 sources and the JDK's.

**The denominator** is 49 of the 50 actions of `spec/base.tla`. `OtherRelease` has no code in the chain, the SDK or the JDK.

**Where the events come from.** The guidance allows no new instrumentation in main code, so nothing is emitted inside the
chain. The harness records on the acting thread wherever the chain, the SDK or the JDK runs test code: a member's method, the
callback attached to the chain, and what the JDK calls when a thread is created or interrupted or an exception is rethrown.
There are two exceptions:

- **Three steps are read off the stopped thread**: `InitReset`, `InitAllDone` and `ShutFlag`. No test code runs between them
  and the chain's own lock. The test holds that lock, waits until the JVM reports the thread as blocked on it, and records
  there. At that moment the thread has taken the step and nothing after it. They count: the chain's code ran, the JVM says
  where the thread stands, and the state is the chain's own. Without them the coverage would be 43/49 (87.8%).
- **Three steps can only be deduced**: `InitKeep`, `InitUndoSkip` and `ShutSkip`. They have records, which `Trace.tla` checks,
  but they do not count. With them the coverage would be 49/49.

**What `covered` means here.** The action writes fields that the records carry, read from the chain, the SDK or the member at
that moment. For each action and field (24 pairs) `coverage.py` takes a record that shows the change, takes the change out
again, and requires that `Trace.tla` rejects the trace at exactly that record. An `event only` action writes none of these
fields.

**Concurrency.** About a third of all pairs of calls on different threads overlap in time, and every trace has some that do.

**Stability.** Seven recordings in a row, 308 traces in all, were accepted, and every ledger row below was reached each time.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|--------|--------|------------------------|-----------------------|
| InitCall | event only | The owner's thread calls `initialize` (:81), just after the record (every trace) | |
| InitReset | covered | Read off the stopped thread: it has run :82 and is blocked at the lock (:83). `shutDown` goes from true to false (`traces/at-lock.ndjson`) | |
| InitClear | covered | The next call after the block at :83-86: the first member's `attach` (:96), or the SDK's first `getMetadata` (`MultiProvider.java:149`) if no member needs attaching. `running`, `state` and the members' statuses (`traces/d9-cross-cycle.ndjson`, `traces/cycle.ndjson`) | |
| InitKeep | not covered | | The step calls nothing: the flag read at :90 is true, and the loop goes on. The recorder writes the record at the loop's next call, because this position was not asked to attach, which is a deduction and not an event. An event would need an emit inside the loop, in main code. Runs, and is checked, in `traces/d9-cross-cycle.ndjson` |
| InitAttach | covered | The chain calls the member's `attach` (:96), which is the SDK's own. `holder` of the member (every trace) | |
| InitAttachHeld | event only | The SDK's `attach` throws `IllegalStateException` (`EventProvider.java:62`) and the chain goes on (:98): a member listed twice, or one that something else listens to (`traces/twice-held-silent.ndjson`, `traces/held-elsewhere.ndjson`) | |
| InitAttachThrow | event only | The SDK's `attach` fails with a real `NullPointerException` (`EventProvider.java:62`), as in D-11: the member's channel is held and it has no name yet (`traces/attach-throws.ndjson`, `traces/undo-overtaken.ndjson`) | |
| InitRecord | covered | The next call after :100, as for `InitClear`. `attached` of the position (`traces/cycle.ndjson`) | |
| InitUndoUnrecord | covered | The chain calls the member's `detach` as soon as its compare-and-set has won (:148), on the initializing thread after the failed `attach`. `attached` of the position (`traces/attach-throws.ndjson`) | |
| InitUndoSkip | not covered | | As `InitKeep`: the compare-and-set at :148 finds nothing to undo and the loop goes on. Runs, and is checked, in `traces/undo-overtaken.ndjson` |
| InitUndoDetach | covered | The SDK's own `detach` has run (`EventProvider.java:69-71`). `holder` of the member (`traces/attach-throws.ndjson`) | |
| InitPoolStart | event only | The SDK's pool creates its first thread inside `invokeAll` (`MultiProvider.java:154`): the JDK asks the initializing thread for what the new one inherits (`traces/cycle.ndjson`) | |
| InitAllDone | event only | Read off the stopped thread: the SDK's `initialize` has returned to the chain, which is blocked at the lock (:115) (`traces/at-lock.ndjson`) | |
| InitSomeFailed | event only | The JDK rethrows the failed member's exception (`MultiProvider.java:157`) and asks it for its text, on the initializing thread, right before the SDK calls `shutdown()` (`traces/one-fails.ndjson`) | |
| InitInterrupted | event only | The test interrupts the initializing thread in `invokeAll`. Recorded on that thread when it cancels the first member's call (`AbstractExecutorService.java:313`) (`traces/init-interrupted.ndjson`) | |
| InitCancel | event only | The same, for every member's call it cancels (`traces/init-interrupted.ndjson`) | |
| InitFinal | covered | The call has returned (:119). `running`, `state` and the members' statuses (`traces/cycle.ndjson`) | |
| InitReturn | event only | `initialize` has returned to the thread that called it (`traces/cycle.ndjson`) | |
| InitThrow | event only | `initialize` has thrown to it (`traces/one-fails.ndjson`) | |
| MemberInitEnter | event only | The SDK's pool calls the member's `initialize` (`MultiProvider.java:146`), first statement (`traces/cycle.ndjson`) | |
| MemberInitReturn | covered | The member's provider becomes `READY`, in one step with the record. `up` of the member (`traces/cycle.ndjson`) | |
| MemberInitThrow | event only | A fault of `FaultyProvider` ends the pool's call with an exception (`traces/one-fails.ndjson`) | |
| CancelledInitReturn | covered | A call that ignores the interrupt goes on after the chain's `initialize` has thrown. `up` of the member (`traces/init-interrupted.ndjson`) | |
| CancelledInitThrow | event only | The interrupt ends the call with an exception (`traces/init-interrupted.ndjson`) | |
| ShutCall | event only | The owner's thread calls `shutdown()` (:128), just after the record (`traces/cycle.ndjson`) | |
| ShutFlag | covered | Read off the stopped thread: the compare-and-set (:129) has won, and the thread is blocked at the lock (:130). `shutDown` goes from false to true while `running` is still true (`traces/at-lock.ndjson`) | |
| ShutAbsorbed | event only | `shutdown()` has returned to the owner, and the recorder names the outcome: the call asked no member for anything, which only a flag that was already set (:129) can bring about (`traces/d6-second-call.ndjson`, `traces/one-fails.ndjson`, `traces/d4-before-reset.ndjson`) | |
| ShutClear | covered | The next call after the block at :130-133 if no position has an attachment to give up: `getMetadata` of the first member (:238). `running` and `state` (`traces/held-elsewhere.ndjson`) | |
| ShutUnrecord | covered | The chain calls the member's `detach` as soon as its compare-and-set has won (:148). `attached` of the position (`traces/cycle.ndjson`) | |
| ShutSkip | not covered | | As `InitKeep`: the compare-and-set at :148 finds nothing to detach and the loop goes on. Runs, and is checked, in `traces/held-elsewhere.ndjson`, `traces/d5-attaching.ndjson` |
| ShutDetach | covered | The SDK's own `detach` has run (`EventProvider.java:69-71`). `holder` of the member (`traces/cycle.ndjson`) | |
| ShutStart | event only | The chain creates the member's thread (:239): the JDK asks the calling thread for what the new one inherits (`traces/cycle.ndjson`) | |
| MemberShutEnter | event only | The chain calls the member's `shutdown()` (:240, or :231 for a single member), first statement (`traces/cycle.ndjson`) | |
| MemberShutReturn | covered | The member's provider goes down, in one step with the record. `up` of the member (`traces/cycle.ndjson`) | |
| MemberShutThrow | covered | The same, and a fault of `FaultyProvider` ends the call with an exception. `up` of the member (`traces/shutdown-interrupted.ndjson`, `traces/twice-held-silent.ndjson`) | |
| ShutInterrupt | event only | The test interrupts the caller that waits for the members. Recorded on that thread when it passes the interrupt on (:253) (`traces/shutdown-interrupted.ndjson`) | |
| ShutReturn | event only | `shutdown()` has ended. Compared: whose failure it threw (:258) and the thread's interrupt flag (:257) (`traces/shutdown-interrupted.ndjson`) | |
| MemberEmit | event only | The member calls the SDK's `emit` (`EventProvider.java:97`), in one step with the record (`traces/cycle.ndjson`) | |
| ChildDrop | event only | The chain's callback has returned without emitting, and `running` is false (:155, :167) (`traces/d8-during-init.ndjson`) | |
| ChildConfig | event only | The chain re-emits the event (:156): its emitter creates a thread, and the JDK asks the member's emitter thread for what the new one inherits (`traces/cycle.ndjson`) | |
| ChildApply | covered | The same at :179; or, if the chain's status stays the same, the callback has returned and `running` is true. `state` and the member's status (`traces/cycle.ndjson`) | |
| ChildEmit | event only | The same moment as `ChildConfig` and `ChildApply`: `emit` is handing the event to the chain's emitter (:156, :179) (`traces/cycle.ndjson`) | |
| Deliver | event only | The callback attached to the chain gets the event on the chain's emitter (`EventProvider.java:117`). Compared: whose event it is, its kind and the `PROVIDER_FATAL` code (`traces/cycle.ndjson`) | |
| OtherRelease | excluded | | Something outside the chain lets a member's event channel go |
| EvalCapture | covered | A client of the SDK evaluates: the chain's `before` hook (:187-193) has run, and the client goes on to the getter. `captured` for the thread (`traces/evaluations.ndjson`) | |
| EvalRead | event only | The strategy's first call, the first member's `getMetadata` (`FirstMatchStrategy.java:44`, `FirstSuccessfulStrategy.java:35`), right after :280-282. What was read is compared at `EvalAsk` (`traces/evaluations.ndjson`) | |
| EvalDirect | event only | The same without a client, so nothing was captured (`traces/evaluations.ndjson`, `traces/evaluations-first-successful.ndjson`) | |
| EvalAsk | event only | The strategy calls the member's getter (:285). Compared: which member, and whose metadata and hints its own hook has seen (`traces/evaluations.ndjson`) | |
| EvalAnswer | event only | The member's getter ends. What the chain makes of the answers is compared at the end (`traces/evaluations.ndjson`) | |
| EvalFinally | covered | The client's evaluation has returned, after the chain's `finallyAfter` hook (:194-198). `captured` for the thread; also the result and whose answer it is (`traces/evaluations.ndjson`) | |

## Unobservable Fields

| Field | Why it has no code counterpart |
|-------|--------------------------------|
| `cycle`, `overtaken`, `shutCalled`, `shutCycle`, `shutEntered`, `shutEnded`, `lastReported`, `refused`, `viol`, `begun`, the `cycle` inside queued events and `orphans` | History that only the properties and the model's guards read |
| `initPc`, `initAt`, `shutPc`, `shutAt`, `thr`, `evalPc`, `stack` | Where a thread stands. Nothing in the code holds that; a record is accepted only at its place in the program |
| `sent` | Numbers a member's events. The harness gives them their numbers, which the records of the event repeat |

These have a counterpart, but only in a local variable, in an object of the JDK's that nobody else can reach, or outside the
chain. They cannot be read at the step that writes them, and are compared where they show:

| Field | Its counterpart | Compared |
|-------|-----------------|----------|
| `attachedNow` | the list at :87 | by the order of `InitUndoUnrecord`, `InitUndoDetach` and `InitUndoSkip` |
| `initOut` | how the call ends | by which of `InitReturn` and `InitThrow` follows |
| `task`, `orphans` | the futures of `invokeAll` (`MultiProvider.java:154`) | by the members' `MemberInit…` and `CancelledInit…` records, which the pool's threads write |
| `failed` | the map at :233 | `error` of `ShutReturn` |
| `interrupted` | the variable at :247 | `interrupted` of `ShutReturn` |
| `memberQueue`, `applying`, `chainQueue` | tasks of the two emitters, and `changedTo` (:166) | by `Child…`, `EmitHandled`, `Deliver`, and by `Quiet`, which needs all three to be empty |
| `ownerStatus` | the status of whoever registers the chain. The guidance asks to drive the chain directly, so nobody does here | `event` and `fatal` of `Deliver`, which it follows from |
| `evalMeta` | the values at :280-282 | `meta` of `EvalAsk` |
| `answers`, `result` | what the getters return | `answer`, `result` and `at` |

## Bug-Relevant Paths

`coverage.py` checks, for each ledger row, that the property named below no longer holds at the end of the trace, in every
behaviour of the model that matches it. The rows not listed (D-11 to D-18) are for code review and have no property.

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|------------------------|-------------------------------------|----------------|
| Scenario 1: an `initialize` overtaken by a `shutdown()` | The rows D-1 to D-5; `traces/undo-overtaken.ndjson` (the call that is overtaken undoes its attachments) | |
| D-1 | `traces/d1-members-start.ndjson` (during the members' `initialize()`), `traces/d1-before-final.ndjson` (after it, before :115), `traces/d1-hangs-until-shutdown.ndjson`: `NotReadyAfterShutdown` | |
| D-2 | `traces/d1-members-start.ndjson`; `traces/d2-one-fails.ndjson` (`initialize` fails); `traces/init-interrupted.ndjson` (the initializing thread is interrupted): `MemberNotLeftUp` | |
| D-3 | `traces/d3-pool1.ndjson`, in a JVM that sees one processor: `NoInitAfterShutdown` | |
| D-4 | `traces/d4-before-reset.ndjson` (second cycle): `ReinitShutsDownAgain`. `traces/d4-first-use.ndjson`: `ShutDownOncePerInit` | |
| D-5 | `traces/d5-attaching.ndjson` (`initialize` fails): `AttachmentHeldOrReleased`. `traces/d5-reemits.ndjson`: `NoReemitAfterShutdown` | |
| Scenario 2: a `shutdown()` counts as done before the members are down | The rows D-6 and D-19 | |
| D-6 | `traces/d6-second-call.ndjson`: `ShutdownReturnsAfterMembers` | |
| D-19 | `traces/d19-new-cycle.ndjson` (the old call is detaching): `NoOldShutdownOnNewCycle`, `AttachedWhileRunning`. `traces/d19-member-going-down.ndjson` (it waits for a member): `NoOldShutdownOnNewCycle`, `ReadyMeansMembersUp` | |
| Scenario 3: a status change and its re-emission are two steps | The rows D-7 and D-10 | |
| D-7 | `traces/d7-swapped.ndjson` (one member that awaits each event), `traces/d7-two-members.ndjson` (one event each): `LastEventMatchesState` | |
| D-10 | `traces/d10-late-delivery.ndjson`: `NoDeliveryAfterShutdown`. `traces/d10-next-cycle.ndjson`: `LastEventMatchesState` | |
| Scenario 4: member events at the edge of an initialization | The rows D-8 and D-9 | |
| D-8 | `traces/d8-during-init.ndjson`: `MemberStatusFollowsEvents` | |
| D-9 | `traces/d9-cross-cycle.ndjson` (no `shutdown()` in between), `traces/d9-after-shutdown.ndjson`: `NoCrossCycleEvent` | |
| Scenario 5: members shut down on threads of their own | `traces/shutdown-interrupted.ndjson`: a member listed twice hangs, another throws, the caller is interrupted, and the chain is initialized again. As the brief expects, no property is violated | |
| MC-11: evaluations and events during a `shutdown()` or a new cycle | `traces/evaluation-across-cycles.ndjson`, `traces/free-1.ndjson` to `traces/free-12.ndjson`. The contracts expected to hold are invariants of `Trace.cfg`, so they hold in every accepted trace | |
