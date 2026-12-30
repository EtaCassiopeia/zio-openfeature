# Instrumentation guide: `CachingProvider`

For whoever has to change what the harness records. What each record means to the model is in `spec/instrumentation-spec.md`;
what the traces cover is in `trace-coverage.md`.

## 1. Run it

From the repository root:

```
export TLA_JARS=/path/to/Specular/lib
bash formal/specular/caching/harness/run.sh                     # records all traces again, checks them, counts the coverage (about 75 s)
python3 -I formal/specular/caching/harness/coverage.py             # only checks and counts what is in out/traces/ (about 30 s)
python3 -I formal/specular/caching/harness/negative_controls.py    # shows that Trace.tla compares each counted field (about 60 s)
```

On a busy machine the two checks have taken three to four times as long.

`run.sh` puts the harness into the source tree, builds, runs the scenarios, replaces the traces in `out/traces/` and takes the harness
out again. If a scenario fails, `out/traces/` stays as it is. It needs a JDK 21, `sbt` and Python 3; the heads of `run.sh` and
`tlc.py` list the variables that override what they find by themselves.

Change the code under `harness/src`, not the copy in the source tree: the next run overwrites and removes that copy.

One scenario, while you work on it (JDK 21):

```
bash formal/specular/caching/harness/apply.sh
ZOF_CACHING_TRACE_DIR=/tmp/caching sbt \
  'set extras / Test / javaOptions += "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED"' \
  "extras/testOnly zio.openfeature.extras.CachingTraceSpec -- -t shared-default"
bash formal/specular/caching/harness/clean.sh
```

Then check it with TLC, as in `spec/instrumentation-spec.md`, Section 3.1.

**Do not add `PROPERTIES TraceMatched` to `Trace.cfg`.** Records of different threads overlap, so a trace has many possible
orders, and accepting it takes one that is a behaviour of `base.tla`. The temporal form asks that of every order. The orders
that did not happen end early, so it would reject good traces. `Trace.cfg` checks `POSTCONDITION TraceMatched` instead, with
one worker. `negative_controls.py` shows that this is not vacuous.

## 2. The code

Main code is not changed, as the guidance asks. `apply.sh` adds three test files to the extras module:

| File, under `extras/src/test/scala/` | Content |
|:--|:--|
| `zio/openfeature/extras/CachingTraceSpec.scala` | The 31 scenarios. Ignored unless `ZOF_CACHING_TRACE_DIR` is set |
| `zio/openfeature/extras/CachingTraceRecorder.scala` | One run: builds the wrapper, records it, holds its steps, writes the file |
| `dev/openfeature/sdk/WatchedInMemoryProvider.scala` | The SDK's `InMemoryProvider` with `attach` and `detach` in view. They are package-private, hence the package |

A scenario writes its trace only if its own assertions hold. They compile on Scala 3.3.9 and 2.13.18 without a warning.

## 3. Where the recorder stands

It takes a place where the real parts meet, and passes every call on.

| Place in the recorder | Stands for | How it gets there | Records |
|:--|:--|:--|:--|
| `map` | The `ConcurrentHashMap` zio-cache keeps its entries in | Put into the cache's `cacheState.map` by reflection, before the first evaluation | `CStart`, `CGet`, `CExpired`, `CWrite`, `CRetry`, `Evict`, `*Bump`, `*Clear`, `Entry`, and the removals in `CTail` and `CInterrupted` |
| `fibers` | No part of the code: a ZIO `Supervisor` of the wrapper's fibers | In the runtime that `CachingProvider.make` captures (CP:445) | `CAwait`, `CTail`, `CInterrupted`, from the fiber's own exit |
| `delegate` | The provider under the wrapper: the SDK's `InMemoryProvider` | A subclass | `CEval`, `CRetryEval`, `Change`, `DelegateEmit`, `EmitDropped`, `EvReceive`, `InitAttach`, `InitDelegate*`, `StopEnter`, `StopDelegate*`, `Channel` |
| `WatchedExecutor` | The executor of the wrapper's lane | Put around the lane's own by reflection, right before each callback runs | `EvEnqueue`, `StopLaneClose`, `StopDrain`, `Queue` |
| The handler | The SDK's handlers of the wrapper | `EventProviderBridge.attach` | `LaneSend` |
| `entrance`, `invalidate`, `init`, `stop`, `probe` | The application | They call the wrapper | `EvalEnd`, `InitStart`, `InitEnd`, `StopStart`, `StopEnd`, `StopSuper`, `Probe`; `StopEnter` and `InitAttach` where the delegate sees nothing |

Each record is made at these lines of `CachingTraceRecorder.scala`. They are the same after `apply.sh`, which copies the file as
it is. Once the file has changed, `grep -n '"CGet"'` finds a record; `*Bump` and `*Clear` are written `${a.kind}Bump` and
`${a.kind}Clear`.

| Thread | Records and lines |
|:--|:--|
| Evaluations | `CStart` :125, `CGet` :118, `CExpired` :148, `CEval` and `CRetryEval` :316, `CWrite` :159, `CAwait` :246, `CTail` :249, `CInterrupted` :242, `CRetry` :178, `EvalEnd` :557 |
| zio-cache | `Evict` :170 |
| The delegate, its callbacks, the lane | `Change` :328, `DelegateEmit` :339, `EmitDropped` :335, `EvReceive` :353, `EvEnqueue` :461 (:355 if the lane did not take it), `LaneSend` :536 |
| Whoever invalidates | `*Bump` :188, `*Clear` :192 |
| `shutdown()` | `StopStart` :643, `StopEnter` :495 (:646 in a later call), `StopLaneClose` :471 and `StopDrain` :482 (:503 and :504 if the lane never ran), `StopDelegateEnter` :397, `StopDelegateReturn` :400, `StopSuper` :645, `StopEnd` :647 |
| `initialize()` | `InitStart` :630, `InitAttach` :364 (:382 if attached before, :635 if refused), `InitDelegateEnter` :385, `InitDelegateReturn` :388, `InitEnd` :636 |
| Looks at the state | `Probe` :655, `Entry` :208, `Channel` :407, `Queue` :510 |

Whose record it is: a thread-local (`current`) names the logical thread whose work a JVM thread is doing. A joiner's fiber
goes on on a ZIO thread, so `fibers` keeps the evaluation of each fiber, and `evaluations` that of each cache key.

## 4. What the fields are read from

Everything but `n` and the names of threads is read from the objects of the code:

| Field | Read from |
|:--|:--|
| `gen`, `upto` (`CStart`) | The key that the wrapper has built. `Probe`, `*Bump`: `currentGeneration` |
| `saw`, `of`, `was`, `is` | The entry in zio-cache's map. Whose it is: the key in a pending entry, or the outcome in a complete one, by object identity |
| `removed`, `drops` | What `map.remove(key, value)` returned; whether `map.remove(key)` was called |
| `res`, `pv`, `by` | The object the SDK's provider returned or threw, wherever it turns up again. `res` is its reason, error code or exception. `pv` is the version in the flag it had found |
| `pv` (`Change`), `says` | The provider's flag store |
| `accepted`, `open`, `queue` | The lane's executor, its state and its queue |
| `attached`, `down`, `ready` | The SDK's attachment, whether an emitter has terminated, the provider's state |
| `ran` (`StopEnter`) | `shutdownRan` |
| `first`, `released`, `took`, `refused` | What the call went on to do, or that it threw |
| `kind` | The event object |

Three fields mean nothing on some records and are not compared there: `was` of a `CTail` without `drops`, `pv` of an
interrupted `EvalEnd`, and `says` of an event that is not a config event.

## 5. Rules that keep a trace true

- **One clock**, `System.nanoTime()`. A record's interval starts before the step and ends after it. Where nothing marks the
  start, it is the end of the thread's previous record (`last`). `ns` keeps the readings; `start` and `end` are their ranks.
- **One buffer per logical thread.** They are merged when the run is over, so recording adds no order between threads.
- **An answer is an object.** Two evaluations that got equal values are still told apart (`Ref` compares by identity).
- **The lane starts a little early.** The lane creates its executor at its first event (OE:97-106). The recorder does that
  right before a callback runs instead of inside it, to have something to stand around. The model has no such step.
- **`StopLaneClose` ends once the executor is shut down.** The lane sets its state first (OE:80), so a gate at that step
  holds the call between the two.
- **An eviction is told by its caller.** zio-cache removes a key in `trackAccess` for an eviction and in `invalidate` for
  `cache.invalidate`. `evicting` looks at the stack.
- **Interrupt joiners only.** For the model an interrupted owner is a provider call that fails, and no scenario records one.
  `joins` tells whether an evaluation has joined another's lookup.

## 6. Holding a step

`r.gate("e2", "CTail")` stops logical thread `e2` right before that step. `reached()` waits for it to get there, `open()`
lets it go. Both give up after 10 s and fail the scenario. The steps are the names of the records, and `answer`: inside the
delegate, once it has read its configuration and before it returns. Without a gate, `pause` runs at each step; the
`contended` scenarios sleep there now and then.

Two limits: the lane gives up on a handler after 3 s (OE:88), and then the recorder fails the run; and a held thread must not
hold a lock that another one needs.

## 7. Add a scenario

1. Write it in `CachingTraceSpec`, with assertions on what the evaluations returned. Name evaluations `e1`, `e2`, ..., direct
   invalidations `d1`, ..., `shutdown()` calls `s1`, ... and `initialize()` calls `i1`, ...
2. If it is there for a path, add the path's steps to `PATHS` in `coverage.py` and its row to `trace-coverage.md`. The script
   compares the two.
3. Keep it short. The search grows with how many records overlap, not with their number. The largest here (4 threads, 5
   evaluations each, no pauses) take up to about 3,100 states and 10 to 25 s.

## 8. Change a record

`add(event, start, end, "field" -> value, ...)` on a logical thread makes a record, and `at(event, ...)` one of an instant.
Values are integers, booleans, strings, lists, and entries of the map.

- **Another field.** Add `"field" -> value` to the call. Read the value from an object of the code, on the same thread and
  inside the interval. In `Trace.tla`, add the name to the event's row in `Shown`, so that a record without it is refused, and
  compare it in `Step` or `Check`. In `coverage.py`, add it to `COMPARED`; or to `GUARDS` or `CHECKS` of
  `negative_controls.py`, if it is not something the action writes. A field with a string value also needs two values in
  `other` there.
- **Another event.** If the step is a call that the recorder passes on, copy `CExpired` (:143-150): hold, read the clock, make
  the real call, record up to now. If nothing marks where it begins, copy `StopSuper` (:645), which starts at `last`, the end of
  the thread's previous record. In `Trace.tla` it needs its row in `Shown`, and a line in `Step` and its name in `StepEvents`,
  or the same in `Check` and `CheckEvents`. A new action of `base.tla` needs an entry in `COMPARED`: `coverage.py` fails if an
  action writes a variable that nothing accounts for.
- **Another capture point.** The step has to lie between `start` and `end`. To begin earlier, pass `last` for `start`; to end
  later, read `now()` later. To read a field before the step instead of after it, move the reading in front of the real call,
  and compare it in `Trace.tla` with the variable without its prime. A thread's records are added in the order of its steps;
  `add` fails the run with `out of order` if one ends before the record in front of it.

Afterwards run `run.sh`, and `negative_controls.py`, which shows that `Trace.tla` really compares the new field.

## 9. A trace is rejected

TLC prints `TRACE REJECTED: records consumed <k> of <n>`. To see the state it got stuck in, copy `Trace.cfg`, set
`Stuck = <k>` and add `INVARIANT NotStuck`. Then find out which of these it is:

- **The model lacks something the code does.** Change `base.tla`, not the recorder.
- **The recorder's interval is too narrow**, or it names the wrong thread. Look at `ns`.
- **The run did something the trace model leaves out**: `spec/instrumentation-spec.md`, Section 3.9.

`breaker-timeout` was such a case. ZIO's `attemptBlockingInterrupt`, which the breaker uses for its timeout, goes on
interrupting the thread every few milliseconds until the call ends (ZIO 2.1.27 `ZIOPlatformSpecific.scala`:66-96). That cuts
short the wait of `Runtime.run` for the interrupted fiber (`Runtime.scala`:145). So the call can return before its fiber has
removed the entry: 7 ms before, in the run where this was seen. `base.tla` allowed it already. `Trace.tla` had asked for the
fiber's end before the caller's `EvalEnd`, and does not any more. For D-1 it means that the entry can also vanish after the
timed-out caller has its answer. The scenario waits for the fiber with `settled`.

## 10. Observability findings

They are in `spec/instrumentation-spec.md`, Section 3.8: evictions, whose entry a removal takes, the lane's close and wait,
and the window of D-4. The recorder gets at the first three by reflection on private fields, so it breaks when those change:
zio-cache's `cacheState.map`, the wrapper's `cache`, `lane` and `shutdownRan`, the lane's `state` and `executor()`, and the
SDK's `attachment`, `emitterExecutor` and `flags`. A renamed one fails the run at once with `NoSuchFieldException`.
