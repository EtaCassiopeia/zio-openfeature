# MultiProvider.tla actions and the probe points

Each recorded step, the code that records it (`LongAwareMultiProvider.scala`) and the action of the model it is matched
with. Members are numbered from 0 in a point and from 1 in the model; a point carries its cycle's number. A point
recorded inside `lock` also carries the chain's status, which must be the model's after the step.

| Probe point | Recorded | Action |
|:--|:--|:--|
| `ChainBegin(cycle, joined)` | in `beginCycle`'s block | `Begin` |
| `ChainAttached(cycle, member, kept)` | in the block after the attach | `AttachRecord` |
| `ChainNotAttached(cycle, member, refused = false)` | in the block that finds nothing to do | `AttachSkip` |
| `ChainNotAttached(cycle, member, refused = true)` | under `lock`, after the SDK refused | `AttachSkip`, which may be taken before its record |
| `ChainMemberStart(cycle, member, refused)` | in the check before `member.initialize` | `MemberStart`; a call an interrupt cancelled may record a refusal of a cycle already over, and takes no step |
| `ChainMemberReturned(cycle, member, ok)` | when `member.initialize` returned or threw | `MemberUp`, `MemberFails`; `MemberUp` may be taken ahead of its record, before the `shutdown()` that followed it returns |
| `ChainMemberNoted(cycle, member)` | in the block after it | `MemberNoted` |
| `ChainInitEnd(cycle, ok)` | in the last block of `initialize` | `InitDone` |
| `ChainClaim(cycle, ends, members, failed = true, interrupted)` | with the `claim` in the `catch` of `initialize` | `StartFails`, `InitFails`, or `InitInterrupted` when `interrupted` |
| `ChainClaim(..., failed = false, again = false)` | with the `claim` of `shutdown()` | `ShutCall` |
| `ChainClaim(..., again = true)` | in `settle`, when there is a round | `ShutAgain` |
| `ChainShutdownReturned(cycle)` | in the block of `settle` that decides to return | `ShutReturn` |
| `ChainMemberShutdown(cycle, member, returned)` | under the member's turn, before and after `member.shutdown` | `MemberShutEnter`, `MemberShutReturn` |
| `ChainLanesClosed(cycle, round)` | at the end of `closeRetiredLanes` | `LanesSkip`, or `LanesClosed` |
| `ChainEvent(cycle, member, kind)` | in `onChildEvent`'s block | `Callback` |
| `ChainEmit(cycle, kind, due)` | in `emitFrom`'s block | `LaneCheck` |
| `Deliver(kind)` | by the test's owner, when its callback returns | `Deliver` |
| (none) | | `AttachAim`, `AttachTake`, `LanesTake`, `Report` (of the kind of the member's next `ChainEvent`) |

`Begin` and `End` are written by `ChainRecording`, not by the chain. A count or a flag of `End` that the test did not
observe is not checked.
