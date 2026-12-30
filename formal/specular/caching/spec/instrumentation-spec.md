# Instrumentation spec: `CachingProvider` (`base.tla` / `Trace.tla`)

The target guidance forbids new instrumentation in main code, and none is needed: every record below comes from the test
side. Each of the 30 actions that have code has a record of its own.

The recorder is `harness/src/.../CachingTraceRecorder.scala`. `harness/INSTRUMENTATION.md` says how it gets at each place, and
`harness/trace-coverage.md` what its traces cover. An earlier recorder made the fixtures in `trace-fixtures/`; its sources
are in `trace-fixtures/recorder/`. It left some steps silent and some fields out (Section 2.4).

Short names for files, as in `base.tla`: CP `CachingProvider.scala`, DC `DelegateEventChannel.scala`, BR
`EventProviderBridge.scala`, OE `OrderedEmitter.scala`, ZC zio-cache 0.2.8 `Cache.scala`, RT ZIO 2.1.27 `Runtime.scala`, EP
SDK 1.23.0 `EventProvider.java`. Lines are at 85046bc.

## 1. Trace event schema

### 1.1 Lines

NDJSON, one object a line. The first line gives the run's settings:

```json
{"tag":"config","scenario":"ordinary","expires":true,"full":true}
```

| Setting | Default | Meaning |
|---|---|---|
| `full` | false | every step but `Expire` has a record, and every record has all the fields of its row in `Trace.tla`'s `Shown`. The harness's traces are full; a record without one of its fields stops TLC with an error |
| `expires` | false | the ttl is short enough for an entry to expire during the run: `Expire` may happen |
| `evicts` | false | for traces that are not full: `Evict` may happen without a record |
| `attached` | false | the wrapper was initialized before the recording began. The harness records `initialize()` instead |

Every other line is a record:

```json
{"tag":"trace","event":"CGet","tid":"e2","start":18,"end":19,"saw":"pending","of":"e1","ns":"3581500-3587667"}
```

| Field | Type | Meaning |
|---|---|---|
| `event` | string | the action's name in `base.tla`, or a check (Section 2.3) |
| `tid` | string | the logical thread (Section 1.2) |
| `start`, `end` | int | the interval the step lies in, as dense ranks of `System.nanoTime()` over the whole run, from 1 |
| `ns` | string | the two readings, in nanoseconds from the first one of the run. For people; `Trace.tla` does not use it |

A thread's records must be in the file in the order it took the steps: write the file sorted by `end`, then by the order
of recording.

### 1.2 Logical threads

A `tid` is one sequential piece of work, whatever JVM threads it runs on. A joiner's evaluation continues on a ZIO
worker thread once the lookup it waited for has ended, and a callback runs on any thread of the delegate's emitter pool.

| `tid` | One per |
|---|---|
| `e1`, `e2`, ... | evaluation of the one flag key with the one context |
| `em1`, `em2`, ... | callback of the delegate's emitter; the number is the emission's |
| `delegate` | the delegate's changes and `emit()` calls (one emitting thread) |
| `lane` | the wrapper's lane |
| `cache` | zio-cache's evictions, which it does one at a time |
| `d1`, ... | direct `invalidateAll` call |
| `s1`, ... | `shutdown()` call |
| `i1`, ... | `initialize()` call |
| `probe` | the test's looks at the state |

### 1.3 Fields and the state they are compared with

An entry of zio-cache's map is written as `{"st":"absent","of":"none"}`, `{"st":"pending","of":"e1"}` (whose lookup runs) or
`{"st":"complete","of":"e1"}` (who evaluated it).

| Field | On | Type | `base.tla` |
|---|---|---|---|
| `pv` | `Change` | int | `pv'` |
| `n` | `DelegateEmit`, `Ev*`, `LaneSend` | int | the emission's index in `em`; on `LaneSend`, the last of `sent'` |
| `kind` | `DelegateEmit`, `EvReceive`, `LaneSend` | `config`, `ready`, `error`, `stale` | `em[n].kind` |
| `says` | `DelegateEmit` | int | `em'[n].says` (config only): the delegate's version at the call |
| `from`, `upto` | `*Bump` | int | `epoch'` is above `from` and at most `upto`: `currentGeneration` before the step and right before the clear |
| `accepted` | `EvEnqueue` | bool | `laneQ' # laneQ` |
| `gen`, `upto` | `CStart` | int | `ck'[c]` lies between them; the harness gives the epoch in the key for both |
| `saw`, `of` | `CGet` | `absent`, `pending`, `old`, `complete`; string | the entry under `ck[c]`, `old` being an expired one, and whose it is |
| `removed` | `CExpired` | bool | the entry read is still there |
| `res`, `pv`, `by` | `CEval`, `CRetryEval`, `CWrite`, `CAwait`, `CTail` | `ok`, `soft`, `fail`; int; string | `got[c]`: the outcome, its version, and who evaluated it |
| `was` | `CWrite`, `CTail`, `CInterrupted`, `CRetry`, `Evict` | entry | `map[k]` before the step. On a `CTail` only if it `drops` |
| `drops` | `CTail` | bool | `got[c].res # "ok"`: it called `cache.invalidate` |
| `gen` | `Evict` | int | the epoch whose entry goes |
| `res`, `pv`, `ran` | `EvalEnd` | as above, or `interrupted`; int; bool | `got[c]`, and `ran[c]`: the result is not labelled `CACHED` |
| `first`, `released`, `ran` | `StopEnter` | bool | this call does the work; it detached the channel (`attached' # attached`); `shutdownRan'` |
| `open` | `StopLaneClose` | bool | `laneOpen'` |
| `queue` | `StopDrain`, `Queue` | list of int | `laneQ` |
| `down` | `StopDelegate*`, `InitDelegateEnter` | bool | `dshut = "done"`: the provider's emitter has terminated |
| `down` | `StopSuper` | bool | true: the wrapper's own emitter has terminated |
| `refused`, `took` | `InitAttach` | bool | `ipc'[i] = "refused"`; it attached the channel (`attached' # attached`) |
| `ready` | `InitDelegate*` | bool | `dinit = "done"`: the provider's state is `READY` |
| `refused` | `InitEnd` | bool | `ipc[i] = "refused"` |
| `gen`, `held` | `Probe` | int, bool | `epoch`, and whether the key is held under it |
| `gen`, `is` | `Entry` | int, entry | `map[gen]` |
| `attached` | `Channel` | bool | `attached` |

`soft` is a result with the `DEFAULT` reason or an error code. The provider answers `<res>@<version>`, so every result says
which version it came from.

## 2. Action-to-code mapping

### 2.1 Where the records come from

| Place | What it is |
|---|---|
| map | the `ConcurrentHashMap` in which zio-cache keeps its entries, replaced by a subclass that records |
| fibers | a ZIO `Supervisor` in the runtime that `make` captures (CP:445) |
| provider | a subclass of the SDK's `InMemoryProvider`, the delegate |
| lane | an executor around the lane's own |
| handler | the wrapper's event handler (`EventProviderBridge.attach`) |
| driver | the test's own calls |

`CachingProvider.apply` captures `Runtime.default`, so its fibers cannot be supervised. It runs the same `make`.

### 2.2 Step records

The record is taken as one step of the action of the same name, somewhere in its interval. "Last" is the end of the thread's
previous record.

| Event | Code | Interval | Place |
|---|---|---|---|
| `Change` | the provider's flag store | from before `updateFlag` until it announces the change | provider |
| `DelegateEmit` | EP:97-125; the attachment is read at :99 | around `emit()` | provider |
| `EvReceive` | EP:117, CP:185 | the instant the callback begins | provider |
| `EvBump` | CP:186, :391 (`incrementAndGet`) | from last to `map.clear()` | map |
| `EvClear` | CP:391 (`cache.invalidateAll`), ZC:263 | around `map.clear()` | map |
| `EvEnqueue` | CP:187, OE:55-59 | from last until the executor has taken the task, or until the callback returns | lane, provider |
| `LaneSend` | OE:57, :111-113 | the instant the handler is called | handler |
| `CStart` | CP:300-306; the epoch is read at :304 | from the call to `map.get` | map |
| `CGet` | CP:309, ZC:184-229 | around `map.get`, or `putIfAbsent` if that found nothing | map |
| `CExpired` | ZC:210-212 | around `map.remove(key, value)` | map |
| `CEval` | CP:453, :305, ZC:271 | from the provider's method to its read of the flag | provider |
| `CWrite` | ZC:280-284 | around `map.put` | map |
| `CAwait` | ZC:204-207 | from `CGet` until the fiber resumes | fibers |
| `CTail` | CP:312, :317 | around `map.remove(key)`; from last to the fiber's end if there is none | map, fibers |
| `CInterrupted` | CP:312 after RT:142-146 | around `map.remove(key)` in a fiber that ends interrupted | map, fibers |
| `CRetry` | CP:329 | around `map.remove(key)` | map |
| `CRetryEval` | CP:330 | as `CEval` | provider |
| `Evict` | ZC:294-328 (`trackAccess`) | around `map.remove(key)` | map |
| `DirectBump`, `DirectClear` | CP:389-391 | as `EvBump`, `EvClear` | map |
| `StopEnter` | CP:217, DC:36-42 | around the detach. Without one: from last to the next thing the call does, or to its return | provider, lane, driver |
| `StopLaneClose` | CP:218, OE:77-86 | from last until the executor is shut down | lane |
| `StopDrain` | OE:88 | around the executor's `awaitTermination` | lane |
| `StopBump`, `StopClear` | CP:219, :391 | as `EvBump`, `EvClear` | map |
| `StopDelegateEnter`, `StopDelegateReturn` | CP:220 | when the provider's `shutdown()` is entered; from then until the SDK's has returned | provider |
| `StopSuper` | CP:221, EP:78-89 | from last until `shutdown()` returns | driver |
| `InitAttach` | CP:193-196, DC:25-33 | around the attach. Without one: from last until the provider's `initialize()` is entered, or the call throws | provider, driver |
| `InitDelegateEnter`, `InitDelegateReturn` | CP:200, :205 | when the provider's `initialize()` is entered; from then until the SDK's has returned | provider |

### 2.3 Check records

No step: a condition on the state at that point.

| Event | Where | Condition |
|---|---|---|
| `EvalEnd` | the evaluation returned or threw | the caller has returned, with this `res`, `pv` and `ran`. An interrupted one: it had joined another's lookup and did not evaluate. Its fiber's own step may still be to come |
| `EmitDropped` | `emit()` returned `Awaitable.FINISHED` | the channel is detached |
| `StopStart`, `StopEnd` | around `shutdown()` | not entered yet; returned |
| `InitStart`, `InitEnd` | around `initialize()` | not entered yet; returned, or refused |
| `Probe` | `currentGeneration` and `probe(...)` (CP:400-413), read while nothing else runs | the epoch, and the key held or not |
| `Entry` | zio-cache's map, after a clear and at the end of a run | the entry under one epoch |
| `Channel` | the SDK's attachment, after an attach or a detach and at the end | attached or not |
| `Queue` | the queue of the lane's executor, after a callback and at the end | the events the lane holds. Its thread may have taken the next one and not yet handed it on |

### 2.4 Silent actions, and the coverage count

In a full trace only `Expire` is silent (ZC:291-292). `Trace.tla` takes it when a record that can be next needs it: a `CGet`
that saw an `old` entry, or a `Probe` that found the key gone.

In the older recordings of `trace-fixtures/` these are silent as well: `StopLaneClose`, `StopDrain`, `StopSuper`, `Evict`, the
`StopEnter` of a later call or of a wrapper that was never attached, and the `InitAttach` that is refused or finds the channel
taken.

For the coverage count, 33 actions less three leaves 30:

| Left out | Why |
|---|---|
| `Expire` | time passes |
| `Done` | model bookkeeping |
| `Change` | the delegate's configuration changes, outside the wrapper, zio-cache and the SDK |

Before the harness existed this list had `Evict` in place of `Change`. An eviction is code of zio-cache, which runs on the
evaluating thread and can be seen; a change of the configuration is not code of anything under test.

### 2.5 Variables that are not compared

- Ghosts: `received`, `sentLate`, `top`, `invalidatedAt`, `dropped`, `floor`, `newest`, `late`, `initLate`, `dcov`,
  `scov`, `em[e].covers` and `em[e].after`. `base.tla` derives them from the steps.
- Where a thread or a call is: `cpc`, `dpc`, `spc`, `ipc`, `em[e].st`, and "running" in `dinit` and `dshut`. The record itself
  says so.
- `promise` and `joined` are inside zio-cache. A joiner's `CGet` says whom it waits for, its `CAwait` what the promise held.

## 3. Special considerations

### 3.1 Acceptance

A trace is accepted when some order of the overlapping records is a behaviour of `base.tla`. `Trace.cfg` checks that with
`POSTCONDITION TraceMatched`, on one worker. Do not add a temporal `<>(all consumed)`: orders that did not happen end
early, so it would reject accepted traces.

```sh
JSON=$PWD/../out/traces/ordinary.ndjson java -cp tla2tools.jar:CommunityModules-deps.jar tlc2.TLC -config Trace.cfg Trace.tla
```

- Accepted: `Model checking completed. No error has been found.`
- Rejected: `TRACE REJECTED: records consumed <k> of <n>`, and the postcondition is reported false. Specular's
  `run_trace_validation` returns `status: "success"` for the first and `status: "error"` for the second, with that line
  in `raw_output`; both were checked.
- To see where a rejected trace stuck, copy `Trace.cfg`, set `Stuck = <k>`, and add `INVARIANT NotStuck`. TLC then
  shows a state that consumed `k` records.
- An event `Trace.tla` does not know, or a full trace's record without one of its fields, is named in the output.

`python3 harness/coverage.py` does this for all of `traces/`.

### 3.2 Rules for the recorder

They are in `harness/INSTRUMENTATION.md`, Section 5.

### 3.3 Holding a step

A gate stops a logical thread right before one of its steps, which makes each race deterministic.

| Finding | Hold | Then |
|---|---|---|
| D-1 | the owner inside the delegate, after it has its answer | interrupt the joiner's thread; evaluate twice more; let the owner go |
| D-2 | the joiner at its `CTail` | a third caller misses and is held inside the delegate; let the joiner go; evaluate again |
| D-3 | the wrapper's handler, on the first of two events | `shutdown()` on one thread, then a second `shutdown()` |
| D-4 | the delegate's `initialize()`, before its first statement | `shutdown()` to its end; let it go |
| D-5 | the delegate's `shutdown()` | evaluate; let it go; evaluate again |

For D-4 the hold stands for a pause of the initializing thread between CP:199 and the delegate's first instruction. The
wrapper has no hook there.

### 3.4 Scenarios recorded

In `extras/src/test/scala/zio/openfeature/extras/CachingTraceSpec.scala`, which `harness/run.sh` puts there for the run. Names
are those of the traces.

| Scenario (brief) | Held | Not held |
|---|---|---|
| All together | `ordinary` | `contended-1` to `-4` |
| S1 expiry and eviction | `expired-read-race`, `expiry-and-invalidation`, `evicted-pending`, `evicted-complete` | `contended-expiry-*`, `contended-eviction-*` |
| S2 removals by callers that did not run the lookup | `interrupted-joiner`, `breaker-timeout` (D-1), `shared-default`, `shared-failure` (D-2), `joined-failure` | `contended-interrupt-*` |
| S3 events | `events`, `overlapping-callbacks`, `event-after-close` | `contended-*` |
| S4 `shutdown()` and `invalidateAll` against lookups | `lookup-across-shutdown`, `cached-across-shutdown` (D-5) | `contended-shutdown-*` |
| S5 a second `shutdown()` | `second-shutdown` (D-3), `initialized-twice` | `contended-shutdown-*` |
| S6 `initialize()` against `shutdown()` | `late-init` (D-4), `initialized-twice`, `never-initialized` | `contended-shutdown-*` |

### 3.5 Fixtures

`python3 basecheck.py <tla2tools.jar> traces` checks the older recordings in `trace-fixtures/`. It needs `java` on the path and
`CommunityModules-deps.jar` beside `tla2tools.jar`.

- Ten recordings of the real code, all accepted. Each file's first line says what it holds.
- Eleven copies with one fact altered, all rejected: `reject-stale-after-event`, `reject-hit-reported-as-miss`,
  `reject-second-lookup`, `reject-clear-before-bump`, `reject-events-swapped`, `reject-init-after-shutdown`,
  `reject-joiner-keeps-failure`, `reject-joiner-keeps-entry`, `reject-interrupt-keeps-entry`,
  `reject-delivery-after-first-shutdown`, `reject-unknown-event`.

`python3 harness/negative_controls.py` does the second for the harness's traces, for every compared field.

### 3.6 Size of a trace

The search grows with how many records overlap, not with the trace's length. The deterministic scenarios take under 100
states; 4 threads with 5 evaluations each and no pauses took up to about 3,100. In Phase 2, runs of 6 threads with 5
evaluations each and no pauses took between 1,474 and 52,413. Stay at 6 threads or fewer.

### 3.7 Confirming a finding from a trace

Add one of these to a copy of `Trace.cfg` as an `INVARIANT`. Its violation means that an accepted order ends in a state that
breaks the invariant.

| Operator | Finding | Violated on |
|---|---|---|
| `EndReadsNeverGoBack` | D-1, D-2 | `interrupted-joiner`, `shared-default` |
| `EndNothingReemittedLate` | D-3 | `second-shutdown` |
| `EndNoLateInit` | D-4 | `late-init` |
| `EndNoCacheAcrossShutdown` | D-5 | `cached-across-shutdown` |

`ShowBroken` says more. It always holds, and prints for each accepted order which Scenario invariants it broke on the way.
`coverage.py` uses it: on these traces, and on `breaker-timeout` and `shared-failure`, every accepted order breaks the same
ones, so the finding does not depend on how TLC orders the overlapping records. Those invariants are not among `Trace.cfg`'s,
so such a run is accepted. D-1 and D-5 also happen in runs with nothing held (`harness/trace-coverage.md`).

### 3.8 Observability findings

What a test cannot see through the wrapper's own API. The recorder gets at the first three by reflection.

1. **Evictions.** zio-cache reports none, and the wrapper has no metric for size or evictions. From outside, only `probe`
   shows that an entry is gone, and not why.
2. **Whose entry a removal takes.** `cache.invalidate` returns nothing, so neither the wrapper nor its user can tell that it
   dropped another caller's running lookup. That is what D-1 and D-2 consist of.
3. **The lane's close and its wait.** `laneRunning` (CP:178) is true both while the lane is open and while it drains
   (OE:41-45). It shows that the wait has ended, not that the close has begun.
4. **The window of D-4** has no hook inside the wrapper (Section 3.3).

### 3.9 Runs `Trace.tla` rejects although the code allows them

- A joiner whose thread is interrupted just as the joined lookup fails: it returns that failure without evaluating again
  (CP:328), and the model always evaluates again.
- More than one flag key or context in one trace.
- `emit()` calls from several delegate threads, unless `n` follows the order in which each read the attachment.

Two kinds of run have not been recorded:

- An interrupted owner. For the model that is a failed evaluation, if the delegate throws for it.
- An interrupted joiner of a `scoped` wrapper. Its fiber cannot be interrupted, so it stays until the owner ends (D-7), which
  `base.tla` does not model.

An interrupted joiner that returns before its fiber has removed the entry is accepted. A circuit breaker's timeout does that:
ZIO's `attemptBlockingInterrupt` goes on interrupting the thread, which cuts short the wait at RT:145. So is one whose
interrupt comes once the joined lookup has already ended.
