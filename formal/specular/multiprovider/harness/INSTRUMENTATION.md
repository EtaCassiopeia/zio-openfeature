# Instrumentation guide: the multi-provider chain

For whoever has to change what the harness records. What each record means is in `spec/instrumentation-spec.md`, what the
traces cover in `trace-coverage.md`.

## 1. Run it

From the repository root:

```
export TLA_JARS=/path/to/Specular/lib
bash formal/specular/multiprovider/harness/run.sh         # records all traces again, checks them, counts the coverage (about 30 s)
python3 -I formal/specular/multiprovider/harness/coverage.py   # only checks and counts what is in out/traces/ (about 20 s)
```

`run.sh` puts the harness into the source tree, builds, runs the scenarios, replaces `out/traces/*.ndjson` and takes the harness
out again. If a scenario fails, `out/traces/` stays as it is. Change the code under `harness/src`, not the copy in the source tree:
the next run overwrites and removes that copy. It needs a JDK 21, `sbt` and Python 3; the head of `run.sh` lists the variables
that override what it finds by itself.

One scenario, while you work on it (JDK 21):

```
bash formal/specular/multiprovider/harness/apply.sh
ZOF_TRACE_DIR=/tmp/chain sbt "testkit/testOnly zio.openfeature.testkit.MultiProviderTraceSpec -- -t d7-swapped"
cd formal/specular/multiprovider/spec
JSON=/tmp/chain/d7-swapped.ndjson java -XX:+UseParallelGC -cp <tla2tools.jar>:<CommunityModules-deps.jar> \
    tlc2.TLC -noGenerateSpecTE -metadir /tmp/chain-states -config Trace.cfg Trace.tla
bash ../harness/clean.sh
```

`d3-pool1` needs a JVM that sees one processor. Put `set testkit / Test / javaOptions += "-XX:ActiveProcessorCount=1"` before
the `testOnly`; this scenario is then the only one.

## 2. The code

Main code is not changed: the guidance allows no new instrumentation there. `apply.sh` adds six test files to the testkit
module, under `testkit/src/test/scala-3/` (`harness/src` has the same paths, so the line numbers below hold in both places).

| File | Content |
|:--|:--|
| `dev/openfeature/sdk/ChainTrace.scala` | The trace and its lock. `Origin`: the line of code a record came from. `ChainFields`: the chain's private fields |
| `dev/openfeature/sdk/ChainMembers.scala` | The members. Their methods record, and stop at the moments a scenario wants to hold (`Moment`) |
| `dev/openfeature/sdk/ChainSteps.scala` | The chain's own steps, seen from the calls that follow them |
| `dev/openfeature/sdk/ChainEvaluations.scala` | Evaluations of a long flag |
| `dev/openfeature/sdk/ChainRun.scala` | One run: builds the chain, calls it on named threads, holds them, writes the file |
| `zio/openfeature/testkit/MultiProviderTraceSpec.scala` | The scenarios |

The first five are in the SDK's package because `attach` and `detach` are private to it.

## 3. Where each record is written

`:115` is a line of `LongAwareMultiProvider.scala`. "Next call" means: the record is written when the chain, the SDK or the JDK
next runs test code on that thread, so the step is over by then (section 4).

| Record | Written at | When |
|:--|:--|:--|
| `Member`, `Begin` | `ChainRun.scala:74`, `:83` | The header, before the first call |
| `InitCall` | `ChainRun.scala:99` | Before the call of `initialize` |
| `InitReset`, `InitAllDone`, `ShutFlag` | `ChainRun.scala:190`; `MultiProviderTraceSpec.scala:457`, `:459`, `:463` | By the test, while the thread is blocked at the lock (:83, :115, :130) |
| `InitClear` | `ChainSteps.scala:56` | Next call after :86: a member's `attach`, or `getMetadata` (`MultiProvider.java:149`) |
| `InitAttach`, `InitAttachHeld`, `InitAttachThrow` | `ChainMembers.scala:190`, `:182`, `:186` | In the member's `attach`, after the SDK's own has returned or thrown |
| `InitRecord`, `InitKeep` | `ChainSteps.scala:58`, `:60` | Next call after :100; for a position that was not asked to attach, the same moment |
| `InitUndoUnrecord`, `InitUndoDetach` | `ChainSteps.scala:88`, `:96` | In the member's `detach`, before and after the SDK's own, if `attach` has thrown |
| `InitUndoSkip` | `ChainSteps.scala:80` | When `initialize` has thrown, for the positions it did not detach |
| `InitPoolStart` | `ChainSteps.scala:143` | The SDK's pool creates its first thread (`MultiProvider.java:154`) |
| `InitSomeFailed` | `ChainSteps.scala:69` | The JDK asks the failed member's exception for its text (`MultiProvider.java:157`) |
| `InitInterrupt`, `InitCancel` | `ChainSteps.scala:73`, `:75` | The initializing thread interrupts a member's call |
| `InitFinal` | `ChainSteps.scala:77` | `initialize` has returned |
| `InitReturn`, `InitThrow` | `ChainRun.scala:110` | Right after that |
| `MemberInitEnter` | `ChainMembers.scala:74` | First statement of the member's `initialize` |
| `MemberInitReturn`, `CancelledInitReturn` | `ChainMembers.scala:251` | With the change of the provider's status |
| `MemberInitThrow`, `CancelledInitThrow` | `ChainMembers.scala:82` | Before the exception leaves the member |
| `ShutCall` | `ChainRun.scala:122` | Before the owner's call of `shutdown()` |
| `ShutClear`, `ShutSkip` | `ChainSteps.scala:105`, `:106` | The first `getMetadata` after the detach loop (:238), if there was nothing to detach; for the positions that were not asked to detach |
| `ShutUnrecord`, `ShutDetach` | `ChainSteps.scala:91`, `:97` | In the member's `detach`, before and after the SDK's own |
| `ShutStart` | `ChainSteps.scala:141` | The chain creates a member's thread (:239) |
| `MemberShutEnter` | `ChainMembers.scala:91` | First statement of the member's `shutdown()` |
| `MemberShutReturn`, `MemberShutThrow` | `ChainMembers.scala:259` | With the change of the provider's status |
| `ShutInterrupt` | `ChainSteps.scala:116` | The waiting caller interrupts a member's thread (:253) |
| `ShutReturn`, `ShutAbsorbed` | `ChainRun.scala:135` | The owner's call has ended |
| `MemberEmit` | `ChainMembers.scala:212` | Before `emit`, under the same lock |
| `ChildConfig`, `ChildApply`, `ChildEmit` | `ChainSteps.scala:138`, `:138`, `:139` | The chain's emitter creates a thread for the event (:156, :179) |
| `ChildDrop`, `ChildApply` | `ChainSteps.scala:158` | The chain's callback has returned without emitting |
| `EmitHandled` | `ChainMembers.scala:229` | The awaitable of `emit` has woken up |
| `Deliver` | `ChainRun.scala:263` | In the callback attached to the chain |
| `OtherRelease` | `ChainMembers.scala:167` | After the member's own `detach` |
| `EvalCapture` | `ChainEvaluations.scala:94` | The SDK's client calls the getter, after the chain's `before` hook |
| `EvalRead`, `EvalDirect` | `ChainEvaluations.scala:59`, `:58` | The strategy asks for the first member's name |
| `EvalAsk`, `EvalAnswer` | `ChainEvaluations.scala:66`, `:69` | In the member's getter, first and last |
| `EvalFinally`, `EvalReturn` | `ChainEvaluations.scala:47` | The evaluation has returned |
| `Observe`, `Quiet` | `ChainRun.scala:180`, `:218` | When the scenario asks for it; at the end |

## 4. Rules that keep a trace true

1. **One lock per run** (`ChainTrace.locked`) gives the sequence number and covers the reading of the state. Lock order: this
   one first, then the chain's.
2. **A step that cannot block happens under that lock, together with its record**: `run.trace.locked { step; record }`.
3. **A call that can block is never made under it.** It has one record before and one after.
4. **The chain's own steps are recorded a moment late**, at the next call. That is exact only if no other thread changes the
   chain or writes a record in between. A scenario that cannot promise this begins with `run.beginWith(steps = false)`: the
   header then says `"steps":"silent"`, and `Trace.tla` works these steps out. The free runs do so. So does every chain with a
   member listed twice or one that sends no events, because not all positions show there; the recorder notices that itself.
5. **Nothing waits for time.** Scenarios hold threads with `run.hold`, `Moment`s and the scripts of `FaultyProvider`, and wait
   for records (`run.recorded`, `run.delivered`). Only the free runs spin for up to a millisecond, to spread the threads; no
   result depends on it.

The recorder is one file behind one lock, although the chain is a concurrent object
(Category B). The guidance fixes the format, which has a single sequence number. The lock cannot close the windows that matter,
because the scenarios hold them open. It may hide a race in the free runs; it cannot make one up.

## 5. What is captured

| Level | Records | Fields |
|:--|:--|:--|
| Full | `Begin` and all that follow | `state`, `running`, `shutDown`; `child<i>`, `attached<i>` per position; `up<m>` per member, `holder<m>` per member that sends events |
| Specialized | the ones of evaluations | also `captured`: it belongs to the evaluating thread, so another thread cannot read it |
| None | `Member` | the setting of one position |

There is no weak level: `Trace.tla` compares every state field at every record (`ValidatePostState`, `CapturedMatches`).
`tag`, `ts`, `by` and `code` are for readers; `code` is the line of the chain or the SDK that led to the record.

## 6. Change it

**Add a field to one record.** Pass it at the call: `record("Deliver", member, "n" -> n, "myField" -> value)`. Compare it in the
wrapper of `Trace.tla` (`TDeliver`): `Step.myField = ...`. Every value is a string.

**Add a state field to all records.** Add it to `ChainFields.state` (`ChainTrace.scala`; the chain) or to `state` of the member
(`ChainMembers.scala`). Compare it in `ValidatePostState`. If it stands for a variable of `base.tla`, add the pair to `FIELD_OF`
in `coverage.py`.

**Add a record.** Call `trace.record("MyAction", arg)` on the thread that takes the step, under rule 2 or 3. `MemberEmit` is a
pattern for a step with its record, `MemberInitEnter` and `MemberInitReturn` for a call that blocks. For a step of the chain
itself, find the next test code it runs and add a method to `ChainSteps`, as `detaching` does. Then in `Trace.tla`:

- add `TMyAction == Is("MyAction") /\ MyAction /\ Consume` and put it into `TraceStep`;
- if the action was silent until now, use `Unrecorded` instead of `Silent` in its `S…` wrapper. It is then silent only in runs
  whose steps are not recorded.

`coverage.py` finds the record by the action's name; if the two differ, add it to `ACTION_OF`.

**Move a capture point.** Between before and after a call that blocks: move the `record` across the call. For a step under the
lock, change the order inside the `locked` block; the state in the record changes with it. `reach(Moment…)` marks where a
scenario can hold the thread: a record placed after it is written only when the hold is released.

**Add a scenario.** Copy one from `MultiProviderTraceSpec`: `ofTwo("name") { (run, a, b) => … }`. It writes `name.ndjson`. If it
stands for a row of the ledger, add it to `PATHS` in `coverage.py`.

Afterwards run `harness/run.sh` and correct the first line and the statuses of `trace-coverage.md` if `coverage.py` says
so. After a change to `Trace.tla`, also run `python3 spec/trace-fixtures/check.py`: 32 of 32 as expected.

## 7. A trace is rejected

TLC reports `Temporal property TraceMatched was violated`. `l` in the last state it prints is the line of the trace that no
behaviour could match; `code` and `by` in that line say where the record came from. Look for these first:

- **A step's record came too late** (rule 4): the line before it belongs to another thread. Hold that thread in the scenario
  until the record is written (`run.recorded("…")`), or record the scenario with `steps = false`.
- **Line numbers have moved.** `Origin` recognises callers by file and method, not by line, so a change of the main code moves
  only `code`. A renamed method (`shutDownMembers`, `onChildEvent`) or field (`lock`, `running`, `childStates`, `attachedTo`,
  `shutDown`, `captured`) breaks the recorder: see `ChainSteps.scala` and `ChainFields`.
- **An SDK or JDK update** can move the calls the recorder relies on (section 3). A step that no longer shows is reported as a
  rejected trace, because `Trace.tla` does not accept a missing record as silent.

## 8. Observability findings

`spec/instrumentation-spec.md`, 3.6, lists the steps that a test cannot see, or can see only by a detour.
