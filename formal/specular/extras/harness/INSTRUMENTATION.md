# Adjusting the instrumentation

How to change what the traces record, for the case that validation asks for it. What each record means, which line of the
unmodified code it stands for and what `Trace.tla` compares it with is in `spec/instrumentation-spec.md`.

`apply.sh` puts two things into the source tree:

- `harness/patches/instrumentation.patch`: the records in `DeferredProvider.scala` and `HoconProvider.scala`.
  `DelegateEventChannel.scala` stays as it is.
- every file under `harness/src/`, to the same path. Change them there: applying again overwrites the copies.

| File under `harness/src/extras/src/` | Short | What it does |
|---|---|---|
| `main/scala/zio/openfeature/extras/trace/Recording.scala` | R | `Recording` is one run, `Work` one logical thread, `Gate` a place where a thread is held |
| `main/scala/zio/openfeature/extras/trace/DeferredTrace.scala` | DT | what the patched `DeferredProvider` calls |
| `main/scala/zio/openfeature/extras/trace/HoconTrace.scala` | HT | what the patched `HoconProvider` calls, and how a config is described |
| `test/scala/dev/openfeature/sdk/RecordingManager.scala` | RM | the SDK's state manager with records; `SdkInternals`: what is read by reflection |
| `test/scala/dev/openfeature/sdk/RecordingEmitter.scala` | RE | the delegate of a channel |
| `test/scala/zio/openfeature/extras/trace/TestDelegate.scala` | TD | the delegate of a `DeferredProvider` |
| `.../trace/DeferredWorld.scala`, `DeferredScenarios.scala` | DW | the calls of the deferred scenarios; the scenarios |
| `.../trace/FlagsScenarios.scala` | FS | the same under `FeatureFlags` |
| `.../trace/ConfigLibrary.scala` | LIB | Typesafe Config's steps, and the files that the scenarios write |
| `.../trace/HoconScenarios.scala` | HS | the calls of the HOCON scenarios, and the scenarios |
| `.../trace/ChannelScenarios.scala` | CS | the same for the channel |
| `.../trace/Scenario.scala`, `TraceSpec.scala`, `OlderPropertiesSpec.scala` | | how a scenario is run; the two specs |

DP and HP are `DeferredProvider.scala` and `HoconProvider.scala` **after `apply.sh`**. `instrumentation-spec.md` and
`trace-coverage.md` give the lines of the unmodified files.

## Run it again

From the repository root, with a JDK 21 (`ZOF_JAVA_HOME`):

```sh
export TLA_JARS=/path/to/Specular/lib
bash formal/specular/extras/harness/run.sh                  # applies, builds, records the 71 scenarios, checks them, cleans up
KEEP_APPLIED=1 bash formal/specular/extras/harness/run.sh   # the same, but the source tree stays instrumented
python3 -I formal/specular/extras/harness/tlc.py formal/specular/extras/out/traces/NAME.ndjson   # single traces and what they break
python3 -I formal/specular/extras/harness/coverage.py       # checks all traces and writes out/trace-coverage.md
python3 -I formal/specular/extras/harness/negative_controls.py   # alters each compared field: TLC has to reject a copy
bash formal/specular/extras/harness/clean.sh                # takes the harness out of the source tree
```

One scenario, with a JDK 21, in a source tree that is applied (`bash formal/specular/extras/harness/apply.sh`):

```sh
mkdir -p /tmp/one/traces
ZOF_TRACE_RAW=/tmp/one/raw sbt 'extras/testOnly zio.openfeature.extras.trace.TraceSpec -- -t hocon-older-installed-last'
python3 formal/specular/extras/harness/merge.py /tmp/one/raw /tmp/one/traces
```

`hocon-older-properties-last` is in `OlderPropertiesSpec` and needs `-Dconfig.trace=loads`; `run.sh` shows how. With that setting
Typesafe Config prints every system property, so keep that spec's replacement of `System.err` as it is.

`Trace.cfg` checks `TraceMatched` as a `POSTCONDITION`. Leave it so: as a `PROPERTIES` entry it would reject good traces.

## How a record is made

- A `Work` is a logical thread: the `tid` of its records, and its `Role`. `recording.as(tid, role) { ... }` runs a block as one,
  and `Work.current` is that of the calling JVM thread. A thread without one records nothing.
- `work.put(event, start, end, fields)` writes a record. `since(event)` takes the time from the thread's last record until now,
  `instant(event)` the moment.
- A field may be a function, `"cfg" -> (() => ...)`. It is called when the run is over, so describing a config costs the run nothing.
- `merge.py` puts the threads' lists together, turns the clock readings into ranks and numbers the calls that have no name of
  their own (`s1`, `h1`, `call1`). It drops nothing.

## Where each point is

An arrow leads from the call in the class to the line that writes the record.

### `DeferredProvider`

| Event | Recorded at | Interval |
|---|---|---|
| `Bind` | DW:41, called at DW:184 and by `FlagsWorld.bind` | around `setProvider`, or the build of `FeatureFlags`; `merge.py` cuts it at the domain's next record |
| `InitCheck` | RM:36; for a late domain RM:28 | around the manager's `getState` |
| `InitGuard` | DP:107 → DT:22 (`was` false), RM:42 (`was` true) | from the call of the manager's `initialize` until the provider is called, or until it returns without |
| `Claim`, `Publish` | DP:69, DP:87 → DT:35 | around the `compareAndSet` |
| `LosingRead` | DP:89 → DT:45 | around the `get` |
| `ConstructEnd`, `DelegateUp` | DP:73, DP:79 → DT:52 | the moment after the call has returned |
| `ConstructThrow`, `DelegateFails` | DP:75, DP:82 → DT:62 | around the `set` |
| `StartDelegate` | TD:56 | from the thread's last record until the delegate's `initialize` is entered |
| `TeardownStart`, `ShutdownDelegateStart` | TD:69 | from the thread's last record until the delegate's `shutdown` is entered |
| `TeardownEnd`, `ShutdownDelegateEnd` | DP:95, DP:119 → DT:69, DT:70 | the moment after that call has ended |
| `ShutdownSwap` | DP:118 → DT:81 | around the `getAndSet` |
| `ShutdownReturn` | DP:117 → DT:75 → DT:69, DT:70 | the moment after the body has ended |
| `StoreReady` | RM:43; under `FeatureFlags` FS:47 | from the thread's last record until the manager's `initialize` has returned, or the scenario has seen the state |
| `StoreFailed`, `ClearInited` | RM:48, RM:49; under `FeatureFlags` FS:47, and no `ClearInited` | the same, until it has thrown |
| `ReadyHandlers` | DW:64 | around the handler's two reads: the manager's state, then the instance's |
| `Interrupt` | TD:48 | from the call of `api.shutdown()` until the `InterruptedException` |
| `EvalState` | DW:92 | from the client's call until its next read |
| `EvalHooks` | DP:133 → DT:96, written at DW:93 | around the `get` |
| `EvalAnswer` | DP:142 → DT:97, written at DW:96; refused by the client: DW:95 | around the `get`; from the read of the hooks until the client has returned |
| `EvalDirect` | DP:142 → DT:97, written at DW:105 | around the `get` |
| `EvalDelegate` | TD:104, written at DW:114 | around the delegate's getter |
| `Read` | DP:59, :112, :127, :133, :142 → DT:95 | around the `get` |
| `SawCell` | DT:107, after a `Claim` or `Publish` that won and after each `ShutdownSwap`; DW:142 | around the `get` |
| `SawManager`, `SawDelegate` | DW:139, DW:141 | around the read |
| `SawCall`, `SawOutcome` | DW:203, DW:207 | the moment before and after a direct `initialize()` |

### `HoconProvider`

| Event | Recorded at | Interval |
|---|---|---|
| `ChangeFile` | HS:28, from LIB:61 | around the atomic move of the new file |
| `ChangeProperty` | HS:33, from LIB:69 | around `System.setProperty` |
| `CopyProps` | LIB:83 | inside the library's `entrySet()`, under the monitor of the properties |
| `PublishProps` | HP:249 → HT:52 | from the thread's last record until `invalidateCaches()` has returned |
| `EnterCache` | LIB:103 | from the thread's last record until the first `get` under the cache's lock |
| `ReadFile` | LIB:156, LIB:161 | around the parsing |
| `ReadOverrides` | LIB:127 | from the thread's last record until the first access to the cache after the parsing |
| `LastCheck` | LIB:128 | from the last access but one until the last one before the `put` |
| `PutAndLeave` | LIB:131 | around the `put` |
| `Install` | HP:229 → HT:69 → HT:77 | around `configRef.set` |
| `StoreStateReady`, `StoreStateError` | HP:230, HP:224 → HT:70 → HT:77 | around `state.set` |
| `ReturnFromReload` | HS:42 | the moment after the effect has ended |
| `AbandonReload` | HS:53 | from the thread's last record until the fiber's exit is known |
| `EvalPresent` | HP:100 → HT:25 | around `configRef.get()`, HP:39 → HT:14 |
| `EvalRead` | HP:51 → HT:33 | the same, for the second read |
| `SawLoaded` | HP:250 → HT:64, HT:63 (threw); another load HS:59 | the moment after `ConfigFactory.load()` has ended |
| `SawPublished` | HT:55, HS:78 | around the read |
| `SawConfig`, `SawState` | HP:231, HP:225 → HT:83, HT:86; HS:74, HS:73 | around the `get` |
| `SawAnswer` | HS:67, HS:68 | the moment after the SDK's client has returned |

### `DelegateEventChannel`

| Event | Recorded at | Interval |
|---|---|---|
| `AttachTake` | RE:40, RE:38 (refused), CS:40 (noop) | around the delegate's `attach`; noop: the whole call |
| `AttachMark` | CS:42 | from the call's last record until `attach()` has returned |
| `DetachClear` | RE:47 (`was` true), CS:50 (`was` false) | from the start of the call until the delegate's `detach` is entered; false: the whole call |
| `DetachRelease` | RE:51 | around the delegate's `detach` |
| `DetachReturn` | CS:51 | from the call's last record until `detach()` has returned |
| `EmitRead` | CS:65 | around the SDK's `emit` |
| `CallbackStart` | CS:27 | the moment at which `onEvent` begins |
| `SawFlag`, `SawAttachment` | CS:45, CS:71; CS:70 | around the read |

## What is not captured in full

No lock covers the state of any of the three classes, so a snapshot of all of it beside a step would show another moment. A
record has only what its step read or wrote, and a look (`Saw...`) is an atomic read of one cell with an interval of its own.

| Where | What is missing | Why |
|---|---|---|
| `Install`, `StoreStateReady`, `StoreStateError`, `AttachMark` | the cell after the step | The field is the value that `set` was given. Read back, the cell may hold another thread's; the look that follows reads it |
| `ConstructEnd`, `DelegateUp`, `PublishProps`, `AbandonReload` | any field | The step changes nothing that can be read. `SawPublished` follows `PublishProps` |
| `EvalState` | which state the client read | It is read inside the client. `refused` tells `NOT_READY` and `FATAL` from the rest, `EvalAnswer` those two apart; `READY` and `ERROR` stay alike |
| `ReadOverrides` | when the overrides were read | `pv` comes from the config that the load has made of them |
| `StoreFailed`, `ClearInited` | an interval for each | Both happen inside the SDK's `initialize`, so they share one. They are recorded in the order of the SDK's code |
| `StartDelegate`, `TeardownStart`, `ShutdownDelegateStart` | anything of the class's | `mode` and `calls` are the test delegate's own, and no coverage is claimed for them |
| `deferred-flags-*` | `InitCheck`, `InitGuard`, `ClearInited`, named as `silent` | Core registers a wrapper of its own, so the SDK makes the state manager itself |
| `deferred-claims-*`, `deferred-contended-*`, `deferred-direct-calls` | `Bind`, `InitCheck`, `InitGuard`, named as `silent` | `initialize()` is called without the SDK. `SawCall` and `SawOutcome` frame the call |
| `InitCheck` of a domain that finds its manager past NOT_READY | whose check it was | The SDK's task ends without another call, so `RecordingManager.late` has to name the domain (`SdkWorld.bindLate`), and no other start may run then |

## Add a field

1. **Recorder.** Add `"name" -> value` to the `put`, `since` or `instant` of its event. A value is a boolean, a number, a string,
   a `Seq` of such pairs for an object, or a function that gives one of these. Read it from the class, the SDK or the library; do
   not keep it in the recorder.
2. **`Trace.tla`.** Add the name to its event in `Shown`, and compare it in `DeferredStep`, `HoconStep`, `ChannelStep` or `Look`.
   A record that lacks a field of `Shown`, or has one that is not there, stops TLC, which prints the record.
3. **`coverage.py`.** In `ACTIONS`, name the field under the variable that the action writes. If the values are strings, list them
   in `VALUES` of `negative_controls.py`, which then shows whether the field is compared.

## Add an event

1. **A step of the two patched classes.** Add a method to `DeferredTrace` or `HoconTrace` that takes the operation by name and runs
   it once, call it around the operation in the instrumented source tree, and make the patch again. Pattern: `losingRead`,
   DP:89 → DT:41. From the repository root:
   ```sh
   git --no-pager diff -- extras/src/main/scala/zio/openfeature/extras/{Deferred,Hocon}Provider.scala \
     > formal/specular/extras/harness/patches/instrumentation.patch
   ```
2. **A step of the SDK or of Typesafe Config.** Record it where the library calls something that the test has given it: the state
   manager (RM), the delegate (TD, RE), the properties, the parsing strategy or the cache's map (LIB). Pattern: `CopyProps`, LIB:78.
3. **`Trace.tla`.** The event's fields in `Shown` (`{}` for none), and a case: in the step operator of the class if it is an action
   of `base.tla`, in `Look` if it only states what a cell showed. If its thread has no other record, its `tid` also has to be in
   `Given`. An event that is not in `Shown` stops TLC, which names it.
4. **`coverage.py`.** A row in `ACTIONS` if it is an action. The script stops when its tables do not fit the spec, and says where.

## Move a capture point

The second and third argument of `put` are the readings before and after the operation. To show a value after the operation
instead of before it, move the read of the value and leave the readings where they are.

- The interval has to contain the step. One that is too long only gives TLC more orders to try. One that is too short rejects good
  traces, and only in runs that race: record `deferred-claims`, `hocon-reloads`, `channel-race` and the `contended` ones several
  times after such a change.
- Read a value outside the interval, as the present ones are: `put(event, a, now(), "won" -> won)` takes the second reading before it
  looks at the fields.
- A scenario can hold a thread at an event, right after its record. Moving or renaming the event moves that place too:
  `grep -rn 'run.hold(' harness/src` lists them.

## Add a scenario

In `DeferredScenarios`, `FlagsScenarios`, `HoconScenarios` or `ChannelScenarios`: `Scenario("component-name") { run => ... }`, and
its name in `all`. The block returns the line with the settings, `config` of its world; the traces' names begin with the component.

- `run.hold(tid, event)` stops a thread right after that record. `awaitHeld()` waits until it is there, `letGo()` lets it go. The
  other places are `HoconTrace.BeforeLoad`, `OverridesRead` and `PropsCopied`, and `TestDelegate.InGetter`. The `Eval...` records of
  a `DeferredProvider` are written when the evaluation is over, so they are no place for a hold; a hook of the API can stop it
  between its two reads (`secondRegistration`). Calls of `shutdown()`, `attach()` and `detach()` have no name to hold them by.
- `together(...)` lets threads begin at the same reading of the clock. `Scenario.busiest` repeats a run and keeps the one that
  overlaps most.
- `need(what)(fact)` states what the run is for: one that does not show it fails and leaves nothing. End with `look()`.
- In `coverage.py`, a scenario that holds its threads has to break exactly the invariants that `BREAKS` gives for it, none if it is
  not there. One that does not hold them has to match `FREE`. One that ends inside a call has to be in `OPEN`. Add it to `PATHS` if
  it reaches a path of the brief.
- `base.tla` has one instance, one flag, one interrupt, and either one state manager for all domains or one for each. Section 3.8 of
  `instrumentation-spec.md` lists what else the code allows and `Trace.tla` rejects.

## When a trace is rejected

TLC prints `TRACE REJECTED: records consumed <k> of <n>`. To see where, let it stop there. From `formal/specular/extras`, with `TLA_JARS`
set to the folder that has the two jars:

```sh
sed 's/Stuck = 0/Stuck = <k>/' spec/Trace.cfg > /tmp/Stuck.cfg && echo 'INVARIANT NotStuck' >> /tmp/Stuck.cfg
(cd spec && JSON=$PWD/../out/traces/NAME.ndjson java -cp $TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar \
  tlc2.TLC -noGenerateSpecTE -metadir /tmp/states -config /tmp/Stuck.cfg Trace.tla)
```

The last state shown has consumed `k` records, and `cur` has the number of each thread's next record among those of its `tid`.
One of those does not fit the state.

`start` and `end` only number the clock's readings in their order; `ns` has the readings, in nanoseconds from the first one.
`TRACE: ...` instead of a rejection means that the file itself does not fit the format. `Invariant TraceInvariants is violated`
means that the run broke a rule that the code should keep: that is no matter of the harness.

The runs whose threads are not held (`FREE` in `coverage.py`) differ from one recording to the next, and so do the invariants
that they break. A rejection that comes back only sometimes is most likely an interval that is too short.
