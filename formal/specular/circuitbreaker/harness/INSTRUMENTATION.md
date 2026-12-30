# Adjusting the instrumentation

How to change what the traces record, for the case that validation asks for it. What each record means and what `Trace.tla`
compares it with is in `spec/instrumentation-spec.md`.

**Main code is not instrumented.** The guidance forbids it, so everything here is test code. `apply.sh` copies `harness/src/`
into `extras/src/test/scala/` of the source tree, and the line numbers below are the same in both places. Change the files in
`harness/src/`: applying again overwrites the copies.

| File in `harness/src/` | What it does |
|---|---|
| `zio/openfeature/extras/BreakerTrace.scala` | the recorder, one object per run: builds the real `CircuitBreakerProvider`, gives it a `Ticker` and a delegate, puts itself around the lane's executor and the SDK's receivers, writes the file |
| `zio/openfeature/extras/BreakerWatch.scala` | the debugger (JDI), which sees what no test can see |
| `zio/openfeature/extras/BreakerScenarios.scala` | the 40 runs |
| `zio/openfeature/extras/BreakerTraceSpec.scala` | the zio-test spec: one test, and one trace, per run |
| `dev/openfeature/sdk/EventReceivers.scala` | reaches two package-private fields of the SDK |

## Run it again

From the repository root, with `TLA_JARS` naming the directory of `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
bash formal/specular/circuitbreaker/harness/run.sh                            # applies, builds, records every scenario into out/traces/
bash formal/specular/circuitbreaker/harness/run.sh takeover                   # only those whose name or note contains this
python3 formal/specular/circuitbreaker/harness/trace_coverage.py              # validates every trace and writes trace-coverage.md
python3 formal/specular/circuitbreaker/harness/trace_coverage.py --fields     # alters each compared field once: TLC has to reject every copy
python3 formal/specular/circuitbreaker/spec/basecheck.py "$TLA_JARS/tla2tools.jar" traces    # the 37 fixtures: run it after each change of Trace.tla
bash formal/specular/circuitbreaker/harness/clean.sh                          # takes the harness out of the source tree
```

`run.sh` takes JDK 21 from `BREAKER_JDK` or SDKMAN. A scenario states the facts it is there for; one that misses them fails and
leaves no trace. One trace by hand, or with Specular's `run_trace_validation` on `Trace.tla` and `Trace.cfg`:

```sh
cd formal/specular/circuitbreaker/spec && JSON=$PWD/../out/traces/takeover.ndjson \
  java -DTLA-Library=../../../circuitbreaker -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" tlc2.TLC -config Trace.cfg Trace.tla
```

`Trace.cfg` checks `TraceMatched` as a `POSTCONDITION`. Leave it so. As a `PROPERTIES` entry it would reject good traces, because
orders of overlapping records that did not happen end early (instrumentation-spec 3.1).

## Two kinds of run

- **Watched**: the scenario runs in a JVM of its own under the debugger, on the unmodified classes. Every step of the wrapper's
  code has a record, and `Trace.tla` infers none. Coverage is counted from these.
- **Free-running** (`burst`, `first-calls`, `start-and-stop`, `contended-1` to `-4`, `stopped`): in the test's own JVM at full
  speed. The `compareAndSet`s, the reads that do not go on to the `Ticker` and the taking of `emissionLock` have no record there.
  `SilentStep` in `Trace.tla` puts them in.

The first line of a trace says which it is (`watched`). In 26 of the watched runs the scenario puts the threads in order. In the
other six (`burst-watched`, `first-calls-watched`, `start-and-stop-watched`, `contended-watched-1` and `-2`, `stopped-watched`) and
in the free-running ones nothing does, so they differ each time.

## Where each point is

BT is `BreakerTrace.scala`, BW `BreakerWatch.scala`. CB, CBP and OE are `CircuitBreaker.scala`, `CircuitBreakerProvider.scala` and
`OrderedEmitter.scala` at 85046bc. An arrow leads from the debugger's stop to what it calls in the recorder.

| Event | Recorded at | Code | Interval |
|---|---|---|---|
| `Protect` | BW:160 → BT:499; free-running BT:423 | CBP:319 | up to the entry |
| `CheckDelegateState` | BW:152 → BT:502, :533; `at` BT:201 | CBP:452, :453 | from before `get` until the ticker is read |
| `CheckDelegateStateCas` | BW:153 → BT:503, :539 | CBP:454 | around the `compareAndSet` |
| `DoCheckDelegateState` | BT:239 | CBP:439 | around the delegate's `getState()` |
| `SignalRead` | BW:145 → BT:500, :506; `at` BT:204 | CB:310, :334, :350; :318 | from before `get` until the ticker is read, if it is |
| `SignalCas` | BW:148 → BT:501, :520 | CB:313, :315, :318, :337, :353 | around the `compareAndSet` |
| `AcquireRead` | BW:145 → BT:500, :506; `at` BT:203 | CB:153; :173, :179, :160 | from before `get` until the last read of the ticker |
| `AcquireCas` | BW:148 → BT:501, :520 | CB:161 | around the `compareAndSet` |
| `RecordRead` | BW:145 → BT:500, :506; `at` BT:205 | CB:192; :290 | from before `get` until the ticker is read, if it is |
| `RecordCas` | BW:148 → BT:501, :520 | CB:217, :222, :225, :254, :258, :285, :288 | around the `compareAndSet` |
| `IsClosed` | BW:145 → BT:500, :506 | CB:366 | around `get` |
| `EvaluateStart` | BT:317 → :99 | CBP:356, :363 | up to the entry of the delegate's evaluation |
| `EvaluateReturn` | BT:107, :117; `outcome` :426, :434 | CBP:371-384 | from the end of the delegate's evaluation to the call's next record |
| `EvaluateTimeout`, `EvaluateInterrupted` | BT:107, :117; :432, :433 | CBP:352-366 | from the entry of the delegate's evaluation to the call's next record |
| `OrphanReturn` | BT:159 → :165 | CBP:357 | around the end of an evaluation that had timed out |
| `EmitOwn`, `Forward` | BW:158 → BT:552, :558; executor BT:362 → :134 | CBP:478, :481; :219; OE:57 | from before `enqueue` until the executor has the task, or `enqueue` returns without |
| `DelegateEmit` | BT:293 | none: the delegate's `emit()` | around it |
| `OnDelegateEvent` | BW:161 → BT:546 | CBP:204 | from the thread's last record until it holds `emissionLock` |
| `LaneDeliver` | BT:257 | OE:112 | around the SDK's `onEmit` |
| `InitBegin` | BT:144, called at :256, or BW:167 → BT:562; refused BT:414 | CBP:226-229 | from the registration to the call of the delegate's |
| `InitDelegateEnter`, `InitDelegateReturn` | BT:277, :279 | CBP:231, :236 | up to its entry; from there to its end |
| `InitReturn` | BT:413 | the registration's end | from the last record |
| `StopEnter`, `StopLaneClose` | BT:372, :373; a later call :446 | CBP:257, :258; OE:78-86 | both from the call until the executor is shut down |
| `StopDrain` | BT:378 | OE:88 | until the executor has terminated |
| `StopDelegateEnter`, `StopDelegateReturn` | BT:285, :288 | CBP:259 | up to the entry of the delegate's `shutdown()`; from there to its end |
| `StopSuper` | BT:446 | CBP:260 | until the call has returned |
| `Tick`, `DelegateTurns` | BT:211, :248 | none: the test's clock, the delegate's health | around the change |
| `State` | BT:76, called at :102, :130, :268, :272, :455 | `stateRef` | around one read of it |
| `Status`, `Evaluating` | BT:457, :459 | `client.getProviderState`; the delegate | around the read |
| `Return`, `CallbackEnd`, `StopEnd`, `EmitDropped` | BT:129, :271, :447, :302 | the call, the callback, `shutdown()`, `emit()` | when it has returned |

## What is not captured in full

No lock covers the wrapper's state, so a snapshot of all of it beside a step would show another moment. A record has only what
the step itself read or wrote. The `State` records are atomic reads of their own, and their `epoch` counts every transition.

| Where | What is missing | Why |
|---|---|---|
| free-running runs | `CheckDelegateStateCas`, `SignalCas`, `AcquireCas`, `RecordCas`, `OnDelegateEvent`, `IsClosed`; the reads without a read of the ticker; `last`, `read`, `via`, `permit`, `locked` and the rest of `ShownWatched` | `AtomicReference.get` and `compareAndSet` are final, and nothing else happens there that a test could stand at |
| `Protect`, `EvaluateStart`, `InitDelegateEnter`, `StopDrain`, `StopDelegateEnter`, `StopDelegateReturn`, `StopSuper` | any field | the step changes only where the thread is, or it is the delegate's call itself |
| `StopEnter`, `StopLaneClose` | which came first | both are seen when the lane's executor is shut down |
| `InitBegin` after which a `shutdown()` came before the record was made | `attached` | it would show the later step |
| `EvaluateInterrupted` | the outcome | it is in the next record: `via` of `RecordRead` says `recordFailure` |
| `AcquireRead` of a caller that then loses the slot | which of its two reads of the ticker `at` is | it is the last one, for `probeStartNanos`; the first one decided |

## Add a field

1. **Recorder.** Add `"name" -> value` to the `step(...)` of its event. A value is a string, a boolean, a number, or a
   `mutable.LinkedHashMap` for an object. Read it from the wrapper, the breaker or the SDK; do not keep it in the recorder. Where
   only the debugger has it, pass it on: `around` in `BreakerWatch` has the method's arguments and result, and `tell` hands them
   to a method of the recorder. Pattern: `last`, BW:152 → BT:533.
2. **`Trace.tla`.** Add the name to `Shown`, or to `ShownWatched` or `ShownUnwatched` if only such runs have it. Leave it out of all
   three if only some records of the event have it. Compare it in `Step` or `Check`; `Agrees(r, "name", value)` does that where it
   is there.
3. **`trace_coverage.py`.** Add it to its action in `ACTIONS`, in brackets if only some records have it. If its values are strings,
   give each a wrong one in `OTHER`. `--fields` then shows whether it is compared.

## Add an event

1. **Where a test can stand**: `track.begin()` before the step, `track.step("Name", ...)` after it, on the thread's own `Track`.
   Pattern: the delegate's `getState`, BT:239.
2. **Where only a debugger can**, in `arm` (BW:108): `around(object, method)(before)(after)` for a method of one object, or
   `stopAt(location, None)` for a place in the code. `tell("name", args...)` calls a `private[extras]` method of the recorder on
   the thread that has stopped. Pattern: the poll's gate, BW:152 → `beforeGate` BT:502 and `gateRead` BT:533.
3. **`Trace.tla`**: the event's fields in `Shown` or `ShownWatched`, and a case in `Step` if it is an action of `base.tla`, or in
   `Check` if it only states what the code showed. An event that is not in `Shown` is named by TLC and the trace is rejected.
4. **`trace_coverage.py`**: a row in `ACTIONS` if it is an action.

A new method of the breaker that reads or swaps `stateRef` needs its name in `operations` (BT:696). If it reads the ticker, it also
needs its name in `readers` (BT:693) and a case in `nanos` (BT:196). Without them its steps have no record.

## Move a capture point

`begin()` sets where the next record starts, `step` where it ends. To capture after a change instead of before it, move the
`step` call and leave `begin` where it is.

- The interval has to contain the step. One that is too long only gives TLC more orders to try. One that is too short rejects good
  traces, and only in runs that race, so check with `contended-watched-1` and `-2` several times.
- A step the debugger records ends at the first line of the recorder's method (`val end = now()`), before anything else is read.
- The breaker reads the ticker after `stateRef`. `ticked` (BT:85) adds that reading to the record of the read before it, so do not
  give the ticker a record of its own.

## Add a scenario

In `BreakerScenarios.scala`: `watched("name", "note", config) { r => ... }`, and its name in `all`. Durations are whole numbers of
ticks of 500 ms.

- `hold(tid, step)` stops a thread before its next step of that name. `await()` waits until it is there, `release()` lets it go.
  In a watched run the step can be any read or `compareAndSet` in the table above, `EmitOwn`, `Forward` or `InitDelegateEnter`; in
  any run it can be `LaneDeliver`. `hold(tid, "nanos in probeFrom")` stops a thread, in any run, between the read of the circuit and
  that of the ticker, and likewise for the other methods in `readers`.
- `new Running(...)` is a thread of its own, and `end()` waits for it and throws what it threw.
- `must` states a fact the run is there for. `look()` records `State`, `Status` and `Evaluating` at once, `reports(status)` when
  the lane is empty.
- `base.tla` is narrower than the code in three places, so a run has to keep to them. An interrupted evaluation is over when its
  caller goes on: wait for `delegate.evaluating == 0` before the next look. `delegate.turns` has to change the health. A caller
  must not time out again while the delegate still has its earlier evaluation.
- If it reaches a path of the brief, give it a row in `PATHS` of `trace_coverage.py`.

## When a trace is rejected

TLC prints `TRACE REJECTED: records consumed <k> of <n>`. To see where, copy `Trace.cfg`, set `Stuck = <k>` and add
`INVARIANT NotStuck`. The last state shown has consumed `k` records, and `cur` numbers the next record of each thread within the
records of its `tid`. One of those does not fit the state.

`start` and `end` only number the clock readings in their order. The readings themselves, of `System.nanoTime`, are in `startNanos`
and `endNanos`.

**One difference from `base.tla` is allowed for in `Trace.tla`.** `acquire`, `trip`, `recordFailure` and the poll's gate read their
state first and the `Ticker` after it. `base.tla` takes both in one step. In a trace the step is the read of the state, and `at` may
be ahead of it by the ticks begun before the record ended (`ReadsClock`). In `acquire` it can also happen that the deadline passes
between the two reads while the circuit changes: the caller then goes on to a `compareAndSet`, loses it and decides again, where
`base.tla` turns it away (`LateForSlot`). `late-clock` shows it every time. `base.tla` needs no change for it: a caller there that
reads once, but later, does the same to the circuit and gets the same answer.
