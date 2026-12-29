# Multi-provider chain model

`MultiProvider.tla` is a TLA+ model of one multi-provider chain (`core/.../internal/LongAwareMultiProvider.scala`):
overlapping `initialize()` and `shutdown()` calls, the members' own `initialize()` and `shutdown()`, their status
events, and the chain's status and re-emission, over repeated cycles of one instance: after a failure, after a
shutdown and while running.

```sh
../fetch-tools.sh   # the jars CI pins
for c in Calls Faults Cycles Shutdowns OwnerWaits Events EventOrder Hangs; do
  java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -workers auto -config $c.cfg MultiProvider.tla
done
python3 mutants.py tla2tools.jar
```

Run them without `-deadlock`: the check is what says every call ends if the members' calls do. A behaviour that stops
anywhere but in `Done` is reported.

## Configs

Each searches its bounds completely. Several small ones, because a bug here needs two or three things to overlap, not
all of them.

| Config | Members | `initialize()` | `shutdown()` | Events | Faults | What it is for |
|:--|--:|--:|--:|:--|:--|:--|
| `Calls.cfg`, `Reentrant` | 2 | 2 | 2 | - | - | Overlapping calls |
| `Faults.cfg` | 2 | 2 | 1 | - | 1 failure, 1 interrupt | A start that fails |
| `Cycles.cfg` | 1 | 3 | 2 | - | 1 failure | Repeated cycles |
| `Shutdowns.cfg`, `Reentrant` | 2 | 1 | 3 | - | 1 failure, 1 interrupt | Overlapping `shutdown()` calls |
| `OwnerWaits.cfg` | 2 | 2 | 1 | - | 1 failure, 1 interrupt | `ReadyMeansMembersUp` |
| `Events.cfg` | 2 | 2 | 1 | 1 of `STALE`, `ERROR`, `CONFIG` | - | Two members' status |
| `EventOrder.cfg` | 1 | 2 | 2 | 2 of `STALE`, `READY`, `CONFIG` | 1 failure, 1 interrupt | The order of one lane |
| `Hangs.cfg`, liveness | 3, one hangs | 1 | 1 | - | 1 failure, 1 interrupt | `EveryMemberShutdownStarts` |

No config has two members with both events and a fault, or more calls than the table shows.

## Constants

| Constant | Meaning |
|:--|:--|
| `N` | Members, each listed once |
| `MaxInits`, `MaxShuts` | Calls of the chain's `initialize()` and `shutdown()` |
| `MaxEvents`, `Kinds` | Events the members report, all together, and of which kinds |
| `MaxFails` | Member `initialize()` calls that throw, and starts that fail before a member is called |
| `MaxInterrupts` | Interrupts of an `initialize()` that waits for its members |
| `OwnerWaits` | An `initialize()` starts only when no `shutdown()` of the chain is running |
| `Reentrant` | A member's `shutdown()` may call the chain's |
| `Hangs` | Members whose `shutdown()` never returns |

## Actions and the code

One action is one block on `lock`, or one step outside it that another thread can observe.

| Action | Code |
|:--|:--|
| `Begin` | `beginCycle`: a new `Cycle`, or one more call of the running one |
| `LanesSkip`, `LanesTake`, `LanesClosed` | `closeRetiredLanes`, holding its monitor, in one step when no retired lane has anything left. An `initialize()` goes on to attach; a round of member shutdowns is over |
| `AttachAim` | `attachMember`: the block that picks the cycle the callback will belong to |
| `AttachTake` | `EventProviderAccess.attach`, outside `lock` |
| `AttachRecord` | The block after it: recorded in `attachedTo`, or detached and tried again when that cycle is over |
| `AttachSkip` | Nothing to do (the cycle ended, or the member is recorded), or the SDK refuses a channel something holds |
| `MemberStart` | `initializeMember`: the check before `member.initialize`, started or refused (`ShutDownBeforeInitialize`) |
| `MemberUp`, `MemberFails` | `member.initialize` returns or throws |
| `MemberNoted` | The block after it: `upSince`, and the member's status from its first return in the cycle |
| `StartFails`, `InitFails`, `InitInterrupted` | The `catch` of `initialize`: its `claim` of its own cycle |
| `InitDone` | The last block of `initialize`: running with the aggregate, or `ShutDownDuringInitialize` |
| `ShutCall` | `shutdown()` and its `claim`; from a member's own `shutdown()` it does nothing |
| `ShutAgain`, `ShutReturn` | The block in `settle`: claim the members that came up since, or return once no round of this cycle or an earlier one runs |
| `MemberShutEnter`, `MemberShutReturn` | `shutDownMember`: the member's turn and its `shutdown()` |
| `Report` | The SDK picks the callback when a member reports an event |
| `Callback` | `onChildEvent` |
| `LaneCheck` | `emitFrom`, the check under `lock` on the lane's thread |
| `Deliver` | The emission reaches the chain's owner |

## Variables

| Variables | Code |
|:--|:--|
| `cur`, `ended` | `current`'s number, and the cycles that were shut down (`Cycle.ended`, `shutDowns`, `Cycle.after`) |
| `running`, `state`, `mem`, `ret`, `initing`, `upSince` | The current cycle's `running`, `state`, `members`, `returned`, `initializing` and `upSince` |
| `att`, `chan` | `attachedTo`, and the cycle the callback on each member's channel belongs to |
| `ipc`, `icyc`, `iat`, `tgt`, `task` | Each `initialize()` call: where it is, its cycle, the member it is attaching, the cycle it attaches for, its members' calls |
| `spc`, `scyc`, `sends`, `sby` | Each `shutdown()` call: where it is, its cycle, whether it ended it, the member thread it came from |
| `rst`, `rcyc`, `thr` | The round of member shutdowns (`Closing`) each call runs, and its threads |
| `retired`, `closed`, `mon`, `taking` | The lanes still to close, those closed, the holder of `closingLanes` and what it closes |
| `lane`, `emit` | What each cycle's lane has queued, and the emission on its way |
| `evq`, `sent` | A member's event whose callback has not run, and how many were reported |
| `owner` | The status the chain's owner was told last |
| `up`, `slot`, `over`, `viol` | History for the invariants: the members that are up, the status each would have outside a chain, the last cycle that is over for the owner, what has gone wrong |

`InitDone` and `shutdown()` set `owner` directly: the chain emits nothing there, the library asks for the status
(`statusAfterInit`) once `initialize` returns.

## Invariants

| Invariant | What it says | From |
|:--|:--|:--|
| `NotReadyAfterShutdown` | Once the current cycle has ended, the chain is not running and reads `NOT_READY` | #1189 |
| `OvertakenInitFails` | An `initialize()` whose cycle was ended does not return normally | #1189 |
| `RecordedMeansHeld` | A channel recorded as the chain's carries a callback of the current cycle, which has not ended | #1189, #1195 |
| `ChannelsReleased` | With the cycle ended and no call still attaching, no member is attached | #1189 |
| `AttachedWhileRunning` | A running chain holds every member's channel, once no call is still attaching | #1189, #1195 |
| `NoInitAfterShutdown` | No member's `initialize()` starts for a cycle that has ended | #1190 |
| `LeftUpIsKnown` | When all is quiet after a shutdown, a member that is up is marked, so the next `shutdown()` reaches it | #1190 |
| `OnlyOwnFailureEnds` | A failed `initialize()` ends no cycle but its own | #1190 |
| `OneShutdownAtATime` | Two calls of one member's `shutdown()` never overlap | #1190 |
| `FailedInitHasShutDown` | When all is quiet and the chain is not running, its cycle has been shut down | #1186 |
| `ShutdownReturnsAfterMembers` | No `shutdown()` returns while a member is still to be shut down, or shutting down, for its cycle or an earlier one | #1191 |
| `NoCrossCycleEvent` | A status counts only in the cycle it was reported in | #1195 |
| `OwnerSeesStatus` | Running, with nothing queued or on its way: the owner's last status is the chain's | #1193 |
| `NoStaleEmission` | Nothing leaves a lane once its cycle has ended, and no status once a new cycle has begun | #1193 |
| `NoLateDelivery` | Nothing of a cycle reaches the owner after a `shutdown()` of it has returned, or once a later `initialize()` attaches | #1193 |
| `ConfigKept` | Only a shutdown loses a configuration change: not the chain's start, nor a new `initialize()` | #1193, #1194, #1195 |
| `MemberStatusFollowsEvents` | From its `initialize()`'s first return in the cycle, a member's status is `READY` and then what it reports | #1194 |
| `AggregateMatches` | A running chain's status is the worst of its members' | #1194 |
| `ReadyMeansMembersUp` | Quiet and running: every member is up. Only with `OwnerWaits` | #1192 |
| `TypeOK` | The variables' types | |

`Hangs.cfg` adds `EveryMemberShutdownStarts`: a member whose `shutdown()` never returns keeps no other member's from
starting.

**The chain alone does not make an `initialize()` under a running `shutdown()` safe.** The chain does not wait there;
the library's swaps and builds do (#1192). So `ReadyMeansMembersUp` holds only with `OwnerWaits`, and `mutants.py`
checks that it fails without it.

Not an invariant: "a member is shut down again only if it is up". A `shutdown()` that lands between a member's return
and the chain's note of it (`MemberUp`, `MemberNoted`) shuts the member down first and marks it after, so a further
`shutdown()` calls it once more for nothing.

`mutants.py` takes each fix out of the model and requires the one invariant named for it to fail (for the check against
a call from a member's own `shutdown()`, a deadlock; for one thread per member, `EveryMemberShutdownStarts`).

## What ties this to the code

Trace validation. With `ZOF_TRACE=1`, the chain specs record the runs of the chains they build (`ChainRecording`,
through a `private[openfeature]` constructor of `LongAwareMultiProvider` that takes a `LifecycleProbe`): the `Chain*`
probe points and the events the chain's owner received, between a `Begin` line with the chain's members and an `End`
line with what the test observed: the chain's status, the owner's last status, and for members that report it whether
each is up and how often its `shutdown()` was called. `trace_labels.py` turns a run into records (`trace-map.md` is the
map), and `validate.py` has TLC search `MultiProviderTrace.tla` for a behaviour of the model that takes those steps, in
that order, and ends as `End` says. A record names its cycle and member, never the call, so TLC tries each call.
`AttachAim`, `AttachTake`, `LanesTake` and `Report` have no record and are free. The `multiprovider-traces` job of the
`Formal model` workflow records and checks the runs on every pull request.

What makes a rejection mean something:

- `End` is required: a run that leaves a member up, or shuts one down twice, can take the same steps and differ only
  there.
- `preconditions.py` deletes each guard the check rests on, a recorded action's precondition or a check
  `MultiProviderTrace.tla` adds, and requires its reject fixture under `traces/reject`, rejected as the model stands, to
  be accepted without it.
- `validate.py --coverage` fails when an action is taken by no accepted run. `LanesTake` and `LanesClosed` are not
  counted: a close of the lanes is recorded once, when it has ended, so a run that waited also fits a close that came
  after.
- The probe costs nothing in production: with `LifecycleProbe.none` no point is built and the runtime is not entered.

`trace_labels.py` skips, naming the reason, a run the model does not cover: a nested chain, a member listed twice or
stating its own status, a chain something else owns (an API or a wrapper), a `FATAL` report, a chain never initialized,
and a `shutdown()` before the first `initialize()`. It also skips a chain of more than three members, whose run TLC does
not decide in time. The specs also build a plain, unrecorded chain where the test itself holds a member's channel or
makes an attach fail, delivers through a released callback, keeps the owner stuck past the lane's bound or has it call
the chain back, or runs thousands of rounds on one chain.

The fixtures named `recorded-…` under `traces/accept` are runs of the specs, and together take every counted action. The
others are written from the model: they hold orders of steps a spec does not force.

## Left out

| Left out | Why |
|:--|:--|
| Evaluations and strategies | They share no state with the rest |
| `track`, metadata, hooks, what the chain throws | No step depends on them |
| The pool's size | A queued member may wait any length of time, which covers every size |
| The order of one member's events | The SDK's; a member reports its next event once the last callback has run |
| `lock`, as a variable | Each block on it is one action, and nothing waits inside one |
| The 3 s limit of a lane's `close()` | `formal/lane` checks that; here a lane always drains |
| A `shutdown()` before the first `initialize()`, or before the first statement of a later one | The first is a bound. The second acts on the previous cycle, which #1055 accepts |
| A failure of one member's `attach` other than a refusal | The cleanup is that of any failed start (`StartFails`), and the SDK's `attach` can only throw where it refuses |
| Nested chains, a member listed twice, a channel held elsewhere, a member that states its own status | Specs cover them |
| `FATAL` | It ranks above `ERROR` and takes the same steps |
| `down`, `yetToShutDown` | Read by the library around the chain, never by the chain |
| No thread for a member's `shutdown()`, interrupts of `shutdown()` | They change which thread calls a member, or what it sees, not the order of the steps |

What the library does around a registered provider is in `formal/lifecycle` and `formal/registry`; the lane itself is
in `formal/lane`.

## When its code changes

A change to a file in `code-paths` changes this model too, or says in the pull request description why not
(`formal/multiprovider: unaffected because <reason>`). Change the action that describes the step, run the configs and
`mutants.py`, and give a new guard a mutant of its own. A new step needs a probe point, its row in `trace-map.md`, its
record in `MultiProviderTrace.tla` and a reject fixture that `preconditions.py` names. The runs are checked with:

```sh
ZOF_TRACE=1 ZOF_TRACE_DIR="$PWD/traces" sbt "core/testOnly zio.openfeature.*MultiProvider*"
python3 formal/multiprovider/validate.py tla2tools.jar CommunityModules-deps.jar traces/multiprovider --coverage
```
