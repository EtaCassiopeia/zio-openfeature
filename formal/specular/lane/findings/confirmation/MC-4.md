# MC-4

Status: REPRODUCED
Run: zof-lane-1

I confirmed MC-4: a cycle-0 error, delivered after the swap back, turns a healthy provider's status to Error, and it stays Error. All 6 tests in the reproduction pass, and `issue.json` validates.

# MC-4: an old cycle's late event callback writes into the new registration after a swap back

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/ManagedProvider.scala:423-430
- **Status**: REPRODUCED (escalation Level 1, timing assistance only)
- **Severity**: Medium
- **Reproduction test**: `repro/test_bugMC-4_old_cycle_event_on_new_lane.scala`, run by `repro/test_bugMC-4_old_cycle_event_on_new_lane.sh`; log `repro/MC-4.run.log`
- **Persistent record**: `confirmation/MC-4/issue.json` (passes `specular findings … validate`: `"valid": true`); full write-up in `confirmation/MC-4/confirmation.md`

## Description

`ManagedProvider` passes its delegate's events through one callback per cycle (`attachEvents`, ManagedProvider.scala:419-432). The callback is not tied to the cycle it was attached in:
- Its only guard is `current.get() eq provider` (:423). That is always true for a wrapper made by `ManagedProvider.apply`, which cannot switch (:108).
- It reads `currentLane` (`lane.get()`, :405) at the moment it enqueues (:429-430).

SDK 1.23.0's `EventProvider.emit` captures the attachment when the provider calls `emit`. It then runs the callback later on the provider's own emitter pool. `endCycle` closes the cycle's lane and detaches the delegate (:321-323). That stops later emissions, but not a task already submitted.

After a swap back to the same provider, `startCycle` (:396-403) installs a new lane. An old-cycle callback that reads `currentLane` after that point enqueues the old cycle's event on the new lane, and the SDK writes it into the new registration. A healthy provider's instance goes from Ready to Error and stays there, and `onProviderError` handlers receive the previous cycle's error.

## Trigger scenario

Real API only. The counterexample states from `MC_hunt_s8_old_cycle_bfs1.out` are in brackets.

1. **Build.** `FeatureFlags.fromProvider(x, config)` builds the instance. x is an `EventProvider` whose `shutdown()` does not call `EventProvider.shutdown()`, like the testkit's own `TestFeatureProvider` (TestFeatureProvider.scala:159-164). So the SDK never drains x's emitter. Wrapper `a` is in cycle 0 with lane 0. [1]
2. **Error during the swap.** The application calls `FeatureFlagsAdmin.setProvider(y)`. While y initializes, x emits `PROVIDER_ERROR` (for example, its connection drops). The emitter task captures cycle 0's attachment and passes the provider check. Its thread is then descheduled before it reads the lane. [2-6]
3. **Old cycle ends.** y's `initialize()` returns and the SDK shuts `a` down: `x.shutdown()` runs, lane 0 closes, and x is detached. The swap settles Ready. [7-16]
4. **Swap back.** The application calls `setProvider(x)`. `ManagedProvider(x)` returns the same cached wrapper `a` (:579-591). `a.initialize()` starts cycle 1 with a new lane and re-attaches x. The swap back settles Ready. [17-19]
5. **Late write.** x's emitter thread resumes. The callback reads `currentLane`, which is now cycle 1's lane, and enqueues the cycle-0 ERROR. The SDK writes ERROR into the new registration. `EventBridge` then moves the instance from Ready to Error (EventBridge.scala:88-100, ProviderStatusMachine.scala:94-100). [20-22]

Two other emission points go through the same callback and the same `currentLane` read:
- D-8's trigger emits from inside `x.shutdown()`. It is reproduced below.
- The second counterexample, `MCX_hunt_s12_swapback_stale.out`, emits after `shutdown()` returned and before the detach.

**The natural window is narrow.** It runs from `emit` to the lane read: the emitter task's scheduling delay plus a few statements. For the bug to occur, that window has to last past the old cycle's end and the start of the swap back's `initialize()`. None of the 40 Level 0 runs hit it; the Level 1 hold widens it deterministically.

**The init-skip consequence in the summary cannot happen this way.** The new lane exists only after `a.initialize()` has entered `observeInit`, which is after the SDK's `NOT_READY` check. In the counterexample's own ordering, the ERROR lands during the new `initialize()`, and the SDK's READY then overwrites it.

## Developer intent

- **Class comment.** ManagedProvider.scala:31-32 says cycles are isolated: "A shutdown acts only on the cycle it ended, so one that overlaps the next `initialize()` leaves the new cycle's lane and event attachment alone." `endCycle` enforces this on the shutdown side (`generation == cycle`, :323). The event callback has no equivalent check.
- **Run guidance.** Once a swap has ended, the slot should reflect only the installed provider's events, and no stale delivery should change it.
- **Tests.** `ManagedProviderSpec.scala:197-235` checks that a new cycle's events flow, including after an overlapping shutdown. No test covers an old cycle's late event, and none asserts the current behaviour as intended.
- **History.** The callback dates from e540812 (#740) and the cycle machinery from a6f8e2f. These later changes all harden the shutdown/initialize side and none touches the callback:
  - #775, #931, #957, #1033, #1054, #1058, #1118 and #1120.
  - #1131, merged to master after the tested commit ed72250. It only changes when the owed-shutdown mark clears.
- **Tracker.** No issue or PR reports this mechanism. I searched open and closed issues and merged PRs up to #1133 (merged 2026-12-09) for: "old cycle", "swap back", "currentLane", "attachEvents", "emitter callback", "late event", "lane", "attachment" and "generation".
  - #825 is a name-based guard in `EventBridge`. It lets a swap back to the same provider through, and it acts after the SDK has written the slot.
  - #1096 and #1097 are about a different mechanism.

## Reproduction result

**Level reached: 1.** How the test drives it:
- **Entry points.** It uses only public ones: `FeatureFlags.fromProvider` (with `withIsolatedApi`), `FeatureFlagsAdmin.setProvider` for both swaps, and x's own SDK `emit` of an ordinary `PROVIDER_ERROR`. The isolated API goes through the factory's package-private overload only so the test can read the SDK's slot state.
- **The hold.** The event's details object parks the emitter thread on its first `getMessage()` until the test releases it. The callback makes that call at :426, after the provider check (:423) and before the lane read (:429-430). The output confirms the held thread is `openfeature-event-emitter-thread-1` inside `ManagedProvider`'s callback. This is the counterexample's pending enqueue, states 6-19.
- **Nothing else changes.** No main code is modified and no state is injected.

The command ran on worktree HEAD ed72250. It copies the spec in as `MC4OldCycleWriteSpec.scala` and runs `sbt -batch "core/testOnly zio.openfeature.MC4OldCycleWriteSpec"` under an 1800 s timeout:

```
bash repro/test_bugMC-4_old_cycle_event_on_new_lane.sh
```

Output: `repro/MC-4.run.log`, lines 20-62, verbatim except the SLF4J no-provider warnings.

```
+ MC4OldCycleWriteSpec
MC4| ---- L0 (no timing assistance, 20 runs per emission point)
MC4| [L0] emission during the swap a -> y: swap back admitted 20/20; statuses after it = Map(Ready -> 20); not Ready: 0/20
MC4| [L0] emission from x.shutdown(): swap back admitted 20/20; statuses after it = Map(Ready -> 20); not Ready: 0/20
  + L0 black box: an ERROR emitted during the swap a -> y, or from x's shutdown(), then an immediate swap back
MC4| ---- control 1: no old-cycle emission
MC4| [control 1] swap to y: Right(()), swap back to x: Right(()), status=Ready, 1s later status=Ready sdk=READY
  + control: with no old-cycle emission, a swap a -> y -> x stays Ready
MC4| ---- control 2: same emission and hold, released after the old cycle ended and before the swap back
MC4| [control 2] held=true (in callback=true), swap to y: Right(()), old cycle ended=true, callback resumed and returned=true; wrapper: shutDownInCycle=true shutDownRunning=false laneRunning=false lastErrorMessage=x: connection lost while being swapped out (cycle 0)
MC4| [control 2] swap back: Right(()), status=Ready, 1s later status=Ready sdk=READY appErrors=[] wrapper: shutDownInCycle=false shutDownRunning=false laneRunning=false lastErrorMessage=x: connection lost while being swapped out (cycle 0)
  + control: the held old-cycle callback resumed BEFORE the swap back finds its own (closed) lane; x stays Ready
MC4| ---- L1 s8 route: ERROR emitted during the swap a -> y; callback resumes after the swap back settled
MC4| [CE 1] built on x: status=Ready sdk=READY
MC4| [CE 2-4] swap a -> y bound; y.initialize() entered=true sdk=NOT_READY
MC4| [CE 5-6] x emitted ERROR; held=true on thread openfeature-event-emitter-thread-1 inside ManagedProvider's callback=true (after its provider check, before it reads the lane)
MC4| [CE 7-16] swap a -> y: Right(()), status=Ready sdk=READY; old cycle ended=true (x.shutdowns=1); wrapper: shutDownInCycle=true shutDownRunning=false laneRunning=false lastErrorMessage=-
MC4| [CE 17-19] swap back y -> x: Right(()), status=Ready sdk=READY x.inits=2; wrapper (new cycle): shutDownInCycle=false shutDownRunning=false laneRunning=false lastErrorMessage=-
MC4| [CE 20] the held cycle-0 callback resumed and returned=true; wrapper: shutDownInCycle=false shutDownRunning=false laneRunning=true lastErrorMessage=x: connection lost while being swapped out (cycle 0)
MC4| [CE 21-22] status=Error (became Error=true) sdk=ERROR appErrors=[x: x: connection lost while being swapped out (cycle 0)] sdkErrors=[x: x: connection lost while being swapped out (cycle 0) (slot ERROR)]
MC4| [after] 2s later: status=Error sdk=ERROR awaitReady(500ms)=Error canEvaluate=false; x serves: boolean(flag)=Right(true); (x.inits, x.shutdowns, x.emits)=(2,1,1) (the one ERROR, emitted in cycle 0)
  + L1 [MC_hunt_s8_old_cycle_bfs1 route]: x's ERROR from the swap a -> y, its callback resuming after the swap back, turns healthy x to Error
MC4| ---- L1 CE-exact: the callback resumes while the new registration's initialize() is running
MC4| [CE 2-16] held=true in callback=true; swap a -> y: Right(()); old cycle ended=true; wrapper: shutDownInCycle=true shutDownRunning=false laneRunning=false lastErrorMessage=-
MC4| [CE 17-19] swap back: x.initialize() #2 entered=true (cycle 1 started, its lane installed); sdk=NOT_READY; wrapper: shutDownInCycle=false shutDownRunning=false laneRunning=false lastErrorMessage=-
MC4| [CE 20-22] callback resumed=true; while x.initialize() #2 is still running (inits=2, gate closed), the new registration reads ERROR (wrote ERROR=true); sdkErrors=[x: x: connection lost while being swapped out (cycle 0) (slot ERROR)] appErrors=[x: x: connection lost while being swapped out (cycle 0)]
MC4| [after] swap back: Right(()), status=Ready, 1s later status=Ready sdk=READY appErrors=[x: x: connection lost while being swapped out (cycle 0)]
  + L1 [CE exact ordering, states 19-22]: the callback resumes while the swap back's initialize() runs; the new registration reads ERROR
MC4| ---- L1 D-8 trigger: ERROR emitted from x.shutdown(); callback resumes after the swap back settled
MC4| [D-8] swap a -> y: Right(()); x.shutdown() emitted ERROR, held=true in callback=true; old cycle ended=true; wrapper: shutDownInCycle=true shutDownRunning=false laneRunning=false lastErrorMessage=-
MC4| [D-8] swap back: Right(()), status=Ready sdk=READY x.inits=2
MC4| [D-8] callback resumed=true; status became Error=true; 2s later status=Error sdk=ERROR appErrors=[x: x: connection closed by shutdown() (cycle 0)]; x serves: boolean(flag)=Right(true); (x.inits, x.shutdowns, x.emits)=(2,1,1)
  + L1 [D-8 trigger]: x reports ERROR from inside its shutdown(); its callback resuming after the swap back turns healthy x to Error
6 tests passed. 0 tests failed. 0 tests ignored.

Executed in 16 s 765 ms

[info] Completed tests
[success] Total time: 21 s, completed Dec. 9, 2026, 9:56:23 p.m.
sbt exit status: 0
```

What the output shows:
- **Level 0:** 0 of 40 runs left Ready, so the race is real but narrow.
- **Controls:** both stay Ready with no error delivered.
  - Control 2 uses the same emission and hold, released before the swap back. The late callback finds its own closed lane and nothing reaches the slot. That is the expected behaviour.
- **The bug (lines `[CE 17-19]` through `[after]`):**
  - Ready/READY after the swap back.
  - The cycle-0 callback resumes on the new running lane.
  - The instance goes to `status=Error sdk=ERROR`. Both the library's handler (`appErrors`) and the SDK's API handler (`sdkErrors`, slot ERROR) receive the cycle-0 error.
  - It is still Error 2 s later, and `awaitReady` returns Error. Meanwhile x serves `Right(true)` and emitted exactly one event, in cycle 0 (`(2,1,1)`).
- **D-8 trigger:** an ERROR emitted inside `x.shutdown()` gives the same result.
- **CE-exact ordering:** the slot reads ERROR during the new `initialize()` and the handlers fire. The SDK's READY then restores Ready.

**Expected vs actual.** After the swap back, the slot should reflect only x's cycle-1 events and stay Ready, as in control 2. Instead it turns Error and stays Error.

**It matches the counterexample:**
- Same action order.
- Same invariant (`NoOldCycleWrite`: an old-cycle event lands in the new registration's state, `mst[3] = ERROR`).
- Same code path (:423 → :430 → the new lane).

## Recommendation

Bind each callback to the cycle it was attached in:
- **Capture the lane at attach time.** `attachEvents` already runs under `cycleLock`, so capture `val cycleLane = lane.get()` there and enqueue on it instead of `currentLane`. An old-cycle callback then lands on its own closed lane and is dropped, as in control 2.
- **Always attach a fresh callback in `startCycle`.** If the old one is still attached, detach it first. That case arises when a shutdown overlaps the next `initialize()` and `endCycle` skipped its detach. Without this, the old callback would keep serving the new cycle with a closed lane. The overlap cases in ManagedProviderSpec (:197-235) must keep passing.
- **Bind the callback's other cycle-dependent reads the same way:**
  - The `lastError` write (:426). Control 2 shows the cycle-0 message left behind as `lastErrorMessage` in the new cycle.
  - The STALE branch's `attempt` (:427-429), which could otherwise complete the new cycle's init attempt with an old-cycle STALE.
- **Add a regression test modelled on the L1 test.** Hold through `getMessage()`, swap a → y → x, release, and assert Ready with no error handler fired. Cover both emission points: during the swap, and from `shutdown()`.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it? Yes, Level 1 alone.** It uses the public factory, `setProvider` and the provider's own `emit`. The only help is timing: a latch that parks the emitter thread inside the callback (:426). Level 0 did not trigger it in 40 runs.
2. **Is the injected precondition reachable? Not applicable.** No Level 2 or 3 was used. The held interval is the counterexample's pending enqueue (states 6-19), released at state 20.
3. **Which real consumer observes the wrong outcome?**
   - `FeatureFlags.providerStatus` (FeatureFlagsLive.scala:292-293) returns Error for a healthy provider. It gets there via `EventBridge.applySdkSignal` (EventBridge.scala:88-100) and `ProviderStatusMachine`'s `EventError` Ready → Error (:94-100).
   - `awaitReady` returns Error.
   - `FeatureFlagsAdmin.onProviderError` handlers get the stale error through `onErrorEvent`/`publish` (EventBridge.scala:246-260, :187-192).
   - The SDK client's slot state reads ERROR, and the API-level error handlers run.
4. **Is the bad state permanent?**
   - **Post-swap ordering (s8 route and D-8): permanent.** It is still Error 2 s later. Nothing re-reads or corrects it: the swap back has already settled, the slot itself says ERROR, and a healthy provider emits nothing more.
   - **CE-exact ordering: the status is transient**, because READY overwrites it. The error handlers still received the old cycle's error.
   - **No safeguard masks the post-swap case:**
     - The provider check always passes for this wrapper.
     - The detach does not recall a submitted task.
     - Swap-back admission (#1118, #1119, #957) only orders the swap back after the old cycle ends.
     - The SDK's emitter drain skips providers that override `shutdown()`.
     - #825's name guard lets the same provider through.
