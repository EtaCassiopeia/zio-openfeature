# Instrumentation spec: provider acquisition (`base.tla`, `Trace.tla`)

This file covers what a `fromAcquireAsync` run must record for `Trace.tla` to check it, and how those records become
the action labels `Trace.tla` reads. The supplied protocol stays as it is. `formal/acquire/trace-map.md` and
`trace_labels.py` define the supplied actions, and this file adds labels for the new actions in `base.tla`.

**Main code needs no changes.** Every point used below already exists in `LifecycleProbe`
(`core/src/main/scala/zio/openfeature/internal/LifecycleProbe.scala`) and is recorded at the line given. Everything new
is test-side: recording helpers, the fresh fallback's observations, and the converter.

References use the brief's abbreviations (FFF, FFL, MP, PR, LS). Line numbers are at `15b2e35`.

## 1. What a run writes

When `ZOF_TRACE=1`, `testkit/TraceProbe.scala` writes one JSON line per point reached.
`AcquireRecording.recorded(name)` writes the run to `$ZOF_TRACE_DIR/acquire/<name>-<id>.ndjson` (the default directory is
`target/traces`).

```
{"seq": <n>, "point": "<name>", "arg": "<payload>", <identity fields>}
```

| Field | Meaning |
|:--|:--|
| `seq` | Taken when the point is reached (`AtomicLong`). Several threads record, so readers sort by it |
| `point` | `Point.name` (the case name), or `Begin`/`End`, or a test-side step written through `TraceProbe.environment` |
| `arg` | `AcquireAbandoned`: `interrupted`. `AcquireStackInit`, `AcquireSwitched`: `ok`. `ProviderShutDown`: the call number. `ShutdownReturned`: `"<call> <ok>"`. Otherwise `""` |
| `attempt` | The attempt's `Scope` identity (hex identity hash), on the `Acquire*` points that name an attempt |
| `provider`, `providerInstance` | A provider's name and the identity of the unwrapped provider: `AcquireAccepted`, `AcquireRejected`, `AcquireLateArrival`, `AcquireComposed`, `AcquireReleaseOwned`, `ProviderShutDown`, `SwapStart` |
| `caller` | `ProviderShutDown`: the thread running `shutdown()`. This is the SDK executor for its queued shutdown and for the API's teardown, otherwise the library's thread |
| `instance` | Set only on lines from another instance's probe (`trace.forInstance(tag)`) |

`Begin` (`beginAcquire`) carries `owning` and `userShuts`. `End` (`endAcquire`) carries:
- `shuts`: `"<instance>:<count>,..."`
- `stack`
- `closed` and `shutAfterClose`, where `""` means not observed

### 1.1 Test-side additions the new labels need (harness phase, test code only)

| Addition | Where | Meaning |
|:--|:--|:--|
| A test `LifecycleProbe` composed with the trace, `TraceProbe.alongside(testProbe, trace)` | `AcquireRecording.Run` (today it uses `LifecycleProbe.none`, `TraceRecording.probe`) | Probe holds. The test probe runs after the line is recorded, so it can block a fiber at a chosen point |
| `run.environment(step)` and `run.forInstance(tag)` | `AcquireRecording.Run` | Write test-side steps, and give a second instance on the same API a tagged probe |
| `FreshFallbackClosed` line | Written from the fresh fallback's Scope finalizer: the second provider the test's `fallback` effect makes (the first is the first fallback, FFF:814; the second is built by the fiber, FFF:708), as `Fallbacks.fresh` already tells them apart | The layer's release has started (#6), or the fiber added the finalizer to a release map that had already exited, so it ran at once |
| `OwnerTornDown` line | Written by the test once the owner's `shutdown()` or scope close has returned | Ends the owner's teardown window (§3.2) |
| `End.fbShuts`, `End.fbClosed`, `End.fbShutAfterClose` | `endAcquire` and `AcquireRecording.Run.end` | The fresh fallback's `shutdown()` count; whether its Scope finalizer ran; whether one of its shutdowns returned after that |
| `<name>.shutdown` on the trail when `shutdown()` **returns** | Counting providers whose `shutdown()` blocks | Matches `ShutdownReturned`, the moment the model takes a shutdown. `AcquireOwnershipSpec.Counting` records on entry, which is the same thing when `shutdown()` does not block |

The API owner in shared-API runs has to be a library instance that owns the same API, built with
`trace.forInstance("owner")`. Two ways to build it:
- the probe-taking overload (FFF:779), with an `Owned` config;
- the registry, whose constructors take `probe: Option[String] => LifecycleProbe` (`FeatureFlagRegistry.scala:82, 139`).

The test calling `api.shutdown()` itself does not count as the owner (§5).

## 2. What `Trace.tla` reads (labels)

Each line is one JSON object. The common fields are the same as `trace_labels.py`'s:

| Field | Value |
|:--|:--|
| `action` | The label |
| `attempt` | 1-based, numbered in the order attempts start; 0 for a step that belongs to no attempt |
| `owned` | `"none"`, `"real"` or `"stack"` on `FixRelease3`; `""` elsewhere |
| `owning`, `userShuts` | From `Begin` |
| `attempts` | `MaxAttempts`: the number of attempts started, at least 1 |

New optional fields. An absent field is not checked, and `-1` means "not observed".

| Field | On | Meaning |
|:--|:--|:--|
| `stack` | `FixRelease2`, `SdkShutDownRuns`, `UserShutdown`, `OwnerTearsDown` | 1 when a shutdown of the composed stack returned within the step; 0 when none did |
| `retired` | `OwnerTearsDown` | 1 when this instance was retired in the owner's teardown |
| `fbShuts`, `fbClosed`, `fbShutAfterClose` | `End` | The fresh fallback's observations from §1.1. `Trace.tla` reads `fbShutAfterClose` as `AnyFbShutAfterClose`: `fb.shutAfterClose` together with the documented non-owning exceptions, the owner's late shutdown (`ghost.fbLateOwnerShut`) and, since RR-001, the SDK's after a user swap (`ghost.fbLateSdkShut`) |

`End` keeps the supplied fields (`shuts`, `abShuts`, `stack`, `resource`, `closed`, `shutAfterClose`). When a run is
labelled with the split rejection labels (§3.2), the rejected provider belongs to `ab[k]`, so its shutdown count goes in
`abShuts[k]` rather than in `shuts`.

As in the supplied protocol, events carry no per-event state snapshot. The post-state each step is checked against
comes from its label's fields and from what `End` observed:

| Field | TLA+ (`Trace.tla`) |
|:--|:--|
| `owning`, `userShuts`, `attempts` | The constants `Owning`, `UserShuts`, `MaxAttempts` (the driver writes them into the config) |
| `attempt` | `att` for an attempt-stage step (`InProgress`); otherwise the index `a` of `ab[a]` and `rej[a]` |
| `owned` (`FixRelease3`) | `owned`, before the step |
| `stack` (on a step) | `stackShut' /\ ~stackShut` |
| `retired` | `instDown' = "retired" /\ instDown = "no"` |
| `End.shuts` | `shutdowns` |
| `End.abShuts[a]` | `ab[a].shuts` |
| `End.stack` | `stackShut` (1 or 0) |
| `End.closed` (attempt `resource`) | `ClosedOf(resource)`: `closed` for the accepted attempt, `ab[a].scopeClosed` otherwise |
| `End.shutAfterClose` | `ShutAfterCloseOf(resource)`: `AnyShutAfterClose` (`usedClosed \/ ghost.lateOwnerShut \/ ghost.lateSdkShut`) for the accepted attempt, `ab[a].shutAfterClose` otherwise. The observable is the same as before RR-001: a non-owning instance's shutdown by the SDK after a user swap moved from `usedClosed` to `ghost.lateSdkShut` |
| `End.fbShuts` | `fb.shuts` |
| `End.fbClosed` | `fb.scope = "closed"` |
| `End.fbShutAfterClose` | `AnyFbShutAfterClose`: `fb.shutAfterClose \/ ghost.fbLateOwnerShut \/ ghost.fbLateSdkShut` |

Labels map one-to-one onto actions. A point can stand for different actions depending on what came before it: for
example, `AcquireRejected` becomes `VerifyFails`, `RejectReleased`, `RejectReleasedLate` or `LateArrive`. The
converter decides by the rules in §3, as the supplied one does.

`spec/label-smoke/` holds hand-written label files that use every new label. `accept/` has 8 behaviours `base.tla`
allows, and `reject/` has 8 steps it forbids. `trace_selftest.py --labels` checks them: all 16 get the expected
verdict. For six of the rejected files, the minimal fix is accepted, which shows each is rejected for its stated
reason. The other two rejected files are paired with `compose-throws` and `release-during-rejection-release`.

## 3. Actions and the code

**When points are recorded.** Every point is recorded after its step's effect (`trace-map.md`), with three exceptions:
- `AcquireVerifyFailed` (FFF:619): after `verify` failed, before the rejection's release.
- `ScopeClose` (FFF:78): after `markClosed`, before the API's shutdown.
- `ProviderShutDown` (MP:245): before the delegate's `shutdown()` call. Its step is the matching `ShutdownReturned`
  (MP:249).

Test-side lines are written once their step has happened.

### 3.1 Supplied actions (unchanged; `trace-map.md`, lines at `15b2e35`)

| Action | Code | Point |
|:--|:--|:--|
| (numbers the attempts) | `acquireAttempt`, `Scope.make` | `AcquireAttemptStart` FFF:598 |
| `AttemptOk` | `owned`, `candidate` set | `AcquireAccepted` FFF:664 |
| `VerifyFails` | `verify` failed, the attempt's fiber released the provider, and the schedule is spent | `AcquireVerifyFailed` FFF:619, then `AcquireRejected` FFF:620 |
| `Timeout` | `Timeouts.failAfter` fired; the attempt's `onError` marks it abandoned | `AcquireAbandoned(attempt, false)` FFF:655, 660 |
| `AcquireFails` | `acquire` failed; its scope closed | `AcquireFailed` FFF:633, then `AcquireAbandoned` |
| `LateArrive(a)` | An abandoned attempt's constructor or `verify` returned | `AcquireLateArrival` FFF:611, 640, 656, or `AcquireRejected` without `AcquireVerifyFailed` |
| `LateFail(a)` | An abandoned attempt's constructor failed | `AcquireFailed` after `AcquireAbandoned` |
| `Compose` | `compose`, `owned := stack` | `AcquireComposed` FFF:713 |
| `InitOk` | `boundedInitialize`, `verifyProviderState` | `AcquireStackInit(true)` FFF:723 |
| `InitFails` | `discardOwned` | `AcquireStackInit(false)` FFF:722, then `AcquireDiscarded` FFF:683 |
| `SwitchOk` | `switchProvider` returned true | `AcquireSwitched(true)` FFF:729 |
| `SwitchRefused` | `switchProvider` refused; discard | `AcquireSwitched(false)`, then `AcquireDiscarded` |
| `FixRelease1` | #5 interrupts the fiber; #4 runs once the fiber has ended | `AcquireReleaseInterrupted` FFF:836, or `AcquireAbandoned(attempt, true)` |
| `FixRelease2` | #3 `scopeFinalizer`: `markClosed`, then (owning) the API's shutdown | `ScopeClose` FFF:78. Recorded after `markClosed` and **before** the API's shutdown |
| `FixRelease3` | #1: `shutDownOwned`, then the candidate's close | `AcquireReleaseOwned` FFF:809 |
| `End` | The test's observations after the release | `End` (`AcquireRecording`) |

Refinement of `FixRelease2`: still emitted at `ScopeClose`.
- **Owning instance whose stack serves:** set `stack = 1` when the stack's `ShutdownReturned` falls between `ScopeClose`
  and `AcquireReleaseOwned`. If it comes after, see `ApiShutdownElapsed`.
- **Otherwise** (non-owning, or nothing serving): no field.

The stack's shutdown counts here only when it goes through the switch. The switch is the `ManagedProvider` built at
FFF:817 with this run's probe, and its `shutdown()` records `ProviderShutDown(call, target, caller)` (MP:245) and
`ShutdownReturned(call, ok)` (MP:249) for its current delegate. A discard or `FixRelease3` shuts the stack down directly,
which records no `ProviderShutDown`. The supplied mapping already covers those.

### 3.2 `base.tla`'s new actions

| Action | Code and trigger | Point and rule |
|:--|:--|:--|
| `VerifyRejects(a)` | `verify` fails without being interrupted, on the attempt's daemon. The release (`shutDownOwned`, then the Scope's close) starts (FFF:617-621) | `AcquireVerifyFailed(a)` FFF:619, recorded before the release |
| `RejectReleased(a)` | That release completes with the attempt still in progress. The attempt fails with `verify`'s error: retry (FFF:838) or construction fails (FFF:750-767) | `AcquireRejected(a)` FFF:620 after `AcquireVerifyFailed(a)`, with no `AcquireAbandoned(a)` between them |
| `TimeoutDuringRelease(a)` | `constructionTimeout` fires during the release. `abandonable` does not wait for a daemon that is not interruptible (FFF:554). The handler records the abandonment (FFF:659-660), and the next attempt or the failure goes ahead | `AcquireAbandoned(a, false)` between `AcquireVerifyFailed(a)` and `AcquireRejected(a)` |
| `InterruptDuringRelease(a)` | The layer release's #5 interrupt lands during that release | `AcquireAbandoned(a, true)` between them. The `AcquireReleaseInterrupted` that follows is part of this step, as with the supplied converter's `release_taken` |
| `RejectReleasedLate(a)` | The daemon finishes the release after its attempt has moved on | `AcquireRejected(a)` after `AcquireAbandoned(a)`, where `AcquireVerifyFailed(a)` came before that abandonment |
| `ComposeThrows` | `compose` threw. The fresh fallback is shut down (FFF:711), and the failure's discard shuts the real provider down and closes the candidate (FFF:761 → 673-685) | `AcquireDiscarded` FFF:683 with no `AcquireComposed`. The supplied converter reports this as "a compose that threw" |
| `ReleaseBegins` | #6: the fresh fallback's finalizers, which the fiber registered on the layer's Scope through `restore(fallback)` (FFF:708, 849) | `FreshFallbackClosed`. Map it to `ReleaseBegins` wherever it falls, including before `AcquireComposed`: there the fiber added the finalizer after the release started, and `Compose` then finds `relBegun`. Without the line, `Trace.tla` takes `ReleaseBegins` silently just before the release's first recorded step |
| `UserSwapAway` | A user `setProvider` on this instance. The lifecycle's `SwapStart` (FFL:803) installs the new provider, then the SDK binds it, all under `swapLock` | `SwapBind` FFL:813 on this instance's probe. The swap holds `swapLock` from `SwapStart` (FFL:790) on, so no flip can land inside it. A `setProvider` refused before `SwapStart` takes no step |
| `SdkShutDownRuns` | The SDK runs its queued shutdown of the replaced switch on its executor (FFL:870-871). The switch shuts down its current delegate (MP:227-260) | `ShutdownReturned(call)` whose `ProviderShutDown(call, …)` was recorded by this instance's switch after its `SwapBind`, and which falls outside any `FixRelease2`, `UserShutdown` or `OwnerTearsDown` window. `stack = 1` when that `ProviderShutDown`'s `providerInstance` is `AcquireComposed`'s, else 0 (the switch still delegated to the first fallback) |
| `ApiShutdownElapsed` | `api.shutdown()` returns after the SDK's `awaitTermination(3 s)` and `shutdownNow()` while the stack's shutdown is still running (D-6) | At `ScopeClose` of an owning instance, when the stack's `ProviderShutDown` comes after `ScopeClose` but its `ShutdownReturned` comes after `AcquireReleaseOwned`, or never. Emit `SdkShutDownRuns` (`stack = 1`) at that `ShutdownReturned` |
| `UserShutdown` | `ff.shutdown()` (FFL:1119-1160), under `swapLock`. Owning: `RetireSiblings` (FFL:1120), then the API's shutdown | `ShutdownStart` FFL:1138 to `ShutdownDone` FFL:1159 of this instance, before its `ScopeClose` and outside an owner's window. Emit at `ShutdownDone`, with `stack` = whether the stack's `ShutdownReturned` falls inside the window. A teardown after this instance's `ScopeClose` takes no step |
| `OwnerTearsDown` | The owner's `shutdown()` or scope close: `RetireSiblings` (FFL:1120 / FFF:75), then `retire`, which is this instance's teardown (FFL:1126), then the API's shutdown | Window: the owner's `RetireSiblings` (with `instance` = `owner`) to `OwnerTornDown`. Emit at `OwnerTornDown`, with `retired` = whether this instance's `ShutdownStart`/`ShutdownDone` falls inside the window, and `stack` = whether the stack's `ShutdownReturned` does. Leave `retired` out when one of this instance's release points (`ScopeClose`, `AcquireReleaseOwned`) also falls inside the window: the model takes the teardown as one step |

**Split rejection labels.** Emit the supplied `VerifyFails` when all of these hold:
- `AcquireVerifyFailed(a)` and `AcquireRejected(a)` are adjacent among attempt `a`'s points;
- no `AcquireAbandoned(a)` lies between them;
- no attempt starts afterwards.

Otherwise emit `VerifyRejects` followed by one of `RejectReleased`, `TimeoutDuringRelease` or
`InterruptDuringRelease`, then `RejectReleasedLate` if it applies. Both encodings are behaviours of `base.tla`. Using
the first wherever it applies keeps the supplied fixtures' labels exactly as the supplied converter produces them.

## 4. Actions with no code counterpart, and model-only state

This action is left out of trace-coverage counts:

| Action | Why it has no event of its own |
|:--|:--|
| `ExtDone` | Model bookkeeping: stutters once the release is over |

Corrected in Phase 2.5 (`harness/trace-coverage.md`): this list first named two more actions, which have code
counterparts and stay in the denominator.

| Action | Its code, and the event a run carries |
|:--|:--|
| `ApiShutdownElapsed` | Not just the passing of time. It is the release's #3 (`scopeFinalizer`, FFF:66-84) returning while the stack's `shutdown()` still runs, because the SDK's `api.shutdown()` gave up after `awaitTermination(3 s)` and `shutdownNow()`. Its event is the code's `ScopeClose` (FFF:78). The converter labels it `ApiShutdownElapsed` instead of `FixRelease2` from the order of code-emitted points: the stack's `ProviderShutDown` (MP:245) after it, and that call's `ShutdownReturned` (MP:249) after `AcquireReleaseOwned` (FFF:809), which runs only once #3 has returned. It is counted only from runs where those points show it (`api-wait-elapses`) |
| `ReleaseBegins` | #6 of the layer's release: ZIO's `releaseAll` running the fresh fallback's finalizers, which the fiber registered on the layer's Scope (FFF:708, 849). There is no main-code point. The fresh fallback's own finalizer writes `FreshFallbackClosed` while that release runs it, and only those runs count. The step `Trace.tla` infers silently in other runs (`SilentReleaseBegins`, just before `FixRelease1` or `InterruptDuringRelease`) covers nothing |

The state the model keeps, and how much of it the code records:

| Model | In the code | How a run shows it |
|:--|:--|:--|
| `relBegun` | The layer `ReleaseMap` is `Exited` (ZIO `Scope.scala:265-293`) | `FreshFallbackClosed`, or not at all (taken silently) |
| `fb.scope`, `fb.shuts`, `fb.shutAfterClose` | The fresh fallback's Scope and `shutdown()` calls | `End.fbClosed`, `End.fbShuts`, `End.fbShutAfterClose` |
| `rej[a] = "releasing"` | The daemon between FFF:619 and FFF:620 | The interval between `AcquireVerifyFailed(a)` and `AcquireRejected(a)` |
| `sdkPending` | A shutdown queued or running on the SDK executor | From `SwapBind` (or `ApiShutdownElapsed`) to the matching `ShutdownReturned` |
| `swappedAway`, `instDown`, `apiDown` | `LifecycleState` (LS:293-306, 384) and the API | Taken from the steps above. Only their effect on acquisition is modelled |
| `ghost` | Nothing | Read by invariants and by `End` only |
| `att` | The attempt's `Scope` | The order of `AcquireAttemptStart` |

## 5. Runs the model does not cover

For these the converter returns a reason instead of labels, the same way the supplied one does.

| Reason | How the converter recognizes it | Why it is out of the model |
|:--|:--|:--|
| An API shutdown without the owner's retire | The stack's `ShutdownReturned` on an SDK thread with no `SwapBind` before it and outside every owning `ScopeClose`, `UserShutdown` or owner window | The test called `api.shutdown()` itself, which is outside the library's ownership rule. `OwnerTearsDown` always retires first |
| `ff.shutdown()`'s API wait elapsed | Owning instance; the stack's `ProviderShutDown` inside this instance's `ShutdownStart`..`ShutdownDone`, and its `ShutdownReturned` after `ShutdownDone` | The same mechanism as D-6 (the SDK's 3 s wait), reached through `ff.shutdown()` instead of the release. `UserShutdown` takes the stack's shutdown inside the step. Coverage gap G6 (`brief-coverage.md`) |
| A swap's rollback reinstalls the switch | `SwapRollback` or `RollbackBind` of this instance | Gap G3 (the lifecycle's protocol; the filed #1096, #1097, #1107, #1108 family) |
| Two acquisition layers on one slot | `BuildBind` lines from two tagged instances for the same `domain` | Gap G2 (registry topology) |
| A verify interrupted with its attempt in progress | As in the supplied converter | Defensive, as the supplied converter notes |

A hung `shutdown()` (gap G1) is not a reason to skip a run. It has a `ProviderShutDown` and no `ShutdownReturned`, so
the converter emits no step for it and sets `End.stack = -1`, because the test counted the call on entry and the model
never took it. `Finished` does not require the SDK's pending shutdown to have run.

## 6. Running and timing

- **Converter.** Write it as a new file, e.g. `spec/trace_labels_ext.py`, that wraps the supplied `trace_labels.py`
  without changing it. It should return the supplied labels unchanged for runs with none of the new points or lines.
  Then `trace_selftest.py` (which imports `labels`) switches to it with a one-line change.
- **Checks:**
  - `python3 -B spec/trace_selftest.py <tla2tools.jar> <CommunityModules-deps.jar> --selftest` runs the supplied
    fixtures through `Trace.tla`. Currently 12/12 accept runs are accepted and 25/25 reject runs rejected.
  - `--labels` runs the label smoke files (16/16 as expected).
  - `<trace dir>` runs recorded runs.
  - Set `TRACE_TLC_WORKERS=1` on small machines.
  - For the trace-validation tools (`run_trace_validation`, `run_trace_validation_parallel`), use `TraceCheck.tla` and
    `TraceCheck.cfg` on the label files in `traces/labels/` (`harness/export_labels.py`). One config serves every run,
    and "No error has been found" means the run is accepted. `harness/check_trace_tool.py` checks that these give the
    same verdicts as `trace_selftest.py` (`harness/INSTRUMENTATION.md`).
- **Ordering.** Lines from several threads are ordered by `seq`. Every point is recorded after its step's effect, with
  two exceptions:
  - `ProviderShutDown` is recorded before the call; the step is its `ShutdownReturned`.
  - `ScopeClose` is recorded before the API's shutdown.

  `End` comes last whatever its `seq`, as in the supplied converter.
- **Timing.** Drive it with latches, probe holds (§1.1) and `TestClock` for `constructionTimeout`, never real sleeps.
  `AcquireOwnershipSpec`'s `beginRelease` and `settled` sleep for 100 ms; new scenarios should replace those sleeps
  with a hold on the point they wait for. Useful holds:
  - at `AcquireVerifyFailed`, to keep the S2 window open;
  - at `AcquireComposed` or `AcquireStackInit`, where the fiber is uninterruptible, so a release reaches #6 first (S1);
  - at `ProviderShutDown`, in a blocking `shutdown()`, for S3.

  Build instances through the factories, as `AcquireOwnershipSpec` does.
