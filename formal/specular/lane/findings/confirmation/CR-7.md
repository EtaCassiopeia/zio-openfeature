# CR-7

Status: REPRODUCED
Run: zof-lane-1

- **Source**: Code Review
- **Novelty**: NEW. I searched the EtaCassiopeia/zio-openfeature tracker and its PRs, including #1096–#1111 and PRs merged through #1133 on 2026-12-09, plus `git log -S bindReclaiming`. Nothing reports this mechanism.
- **Location**: core/src/main/scala/zio/openfeature/internal/OrderedEmitter.scala:86

CR-7 reproduces, but only one of its two parts is a defect:

- **The stale ERROR after the re-init is real.** After a failed swap rolls back, the instance reports `Error` for a provider whose re-initialization succeeded, and stays `Error` until that provider emits again.
- **Effect 1, the "lost write", is not a defect.** The event goes to a manager no slot holds, as the finding says. But the re-init decides the state, and the instance correctly ends `Ready`.

## Description
The wrapper forwards the user provider's events onto a single-thread lane (`ManagedProvider.scala:419-430`). The lane calls the wrapper's `EventProvider.emit` only when it reaches each event (`OrderedEmitter.scala:85-87`). The SDK writes an emission to whatever state manager the provider points at at that moment (`EventProvider.java:98-99`).

On rollback, `ProviderStateAccess.bindReclaiming` (`:56-115`) builds a manager in its refused first bind (mA2), detaches, then builds and binds a fresh one (mA3). The SDK then calls `a.initialize()` again, which writes READY. Where a queued event of a lands depends on when the lane reaches it:

- **During the failed swap or between the two binds:** it goes to the evicted manager mA1 or to mA2. No slot holds either, but its handlers run for the restored slot. That is effect 1.
- **After the re-init returned:** it goes to mA3, over its READY. Nothing orders the lane against the SDK's init write. The swap's gate-down reconcile (`FeatureFlagsLive.scala:906-920`, `:1120-1131`) has already read READY, and nothing reads the slot again later.

Without the lane, the SDK would have written that event to the manager current when a reported it. The lane's late capture is what moves the stale event onto the restored registration.

## Trigger scenario
1. Build an instance on an `EventProvider` a. The test uses the same `build` call that `fromProvider(a, default.withDomain(d).withIsolatedApi)` makes, and keeps the isolated API handle so it can read SDK state.
2. Call `setProvider(b)`. b's `initialize()` blocks on a latch in the test's own provider, then throws.
3. While b initializes, a sends a burst of `PROVIDER_CONFIGURATION_CHANGED` without waiting, then `PROVIDER_ERROR`.
4. The swap fails and rolls back. `a.initialize()` returns normally within about 1 ms.
5. a's lane is still working through the burst. It writes the ERROR to the restored manager 15–680 ms later, over the READY.

Any lane lag longer than the rebind plus the re-init does the same. A previous provider that is still live re-initializes quickly, so the window is easy to hit: a burst of 500 events triggered it 3 of 3 times.

## Developer intent
- **Brief S7 and ledger D-7:** effect 1 is judged "not a defect … the init's outcome supersedes the event". The variant is described there ("leaves the restored slot in the state a reported before its re-initialization") but no invariant checks it. By the brief's own reasoning, the re-init should supersede the earlier event; in the variant it does not.
- **#623:** says "an ERROR/FATAL after init is the installed provider's status … the status follows the SDK". That covers events a provider reports *after* its init. Here a reported the error *before* its re-init, and the library's lane wrote it into the SDK afterwards.
- **`OrderedEmitter` doc:** promises only that the lane keeps enqueue order. It says nothing about the SDK's init write or re-targeting a later registration.
- **Tests:** existing ones cover an event reported during the re-init (STALE) and one reported after init. None covers one reported before the re-init and applied after it.
- **Q2:** effect 1's write does not break it. The event was reported while b held the slot, so dropping it is the outcome the re-init calls for.

## Reproduction result
**Escalation level 0/1.**
- **Variant:**
  - Uses public entry points only, plus the latch in b's own `initialize()`.
  - The lane lag comes from real `emit` traffic.
  - No library or SDK code was changed, and nothing sleeps to create the race.
- **Effect 1:** a latch in a's own `getMetadata()` holds the rollback between its two binds.
- **SDK internals:** read only, never written.

Commands:
- `bash repro/test_bugCR-7_rollback_lane_event_across_reclaim.sh` copies the spec into the worktree's test sources and runs `sbt "core/testOnly zio.openfeature.Cr7RollbackLaneSpec"`.
- `CR7_BACKLOG=500 … .sh -t variant` re-runs the variant with a smaller backlog.

Full run (backlog 60000):
```
[CR-7] effect 1 (between binds): hook held=true writeLocked=true; mA1=@146c08a8 mB=@537df753 mA2=@5d145a24 (state NOT_READY) restored mA3=@4c1687a7
[CR-7]   ERROR emission waiting for the lock=true; swap=Left(ProviderInitializationFailed); mA2 now ERROR; mA3 READY; a.initialize() calls=2
[CR-7]   final status=Ready slot=READY; Error events from a published to observers=1; all events=Ready(a),Error(a)
[CR-7] control: ERROR written to evicted mA1=@2954d387: true; swap=Left(ProviderInitializationFailed); restored mA3=@6eade82b READY; a.initialize() calls=2; final status=Ready slot=READY
[CR-7] variant run 1: backlog=60000, swap=Left(ProviderInitializationFailed)
[CR-7]   a.initialize() calls=2; ERROR handed to a's lane -0.69 ms; re-init entered 0.91 ms, returned 0.91 ms; ERROR still queued when b was released=true
[CR-7]   at swap end: status=Ready slot=READY; ERROR reached the SDK's handlers 682.74 ms (slot then ERROR)
[CR-7]     slot 0.93 ms: manager @35c34e74 READY
[CR-7]     slot 682.73 ms: manager @35c34e74 ERROR
[CR-7]   3 s later: status=Error slot=ERROR; evaluation served=true
[CR-7]     slot 414.23 ms: manager @020f2364 ERROR
[CR-7]   3 s later: status=Error slot=ERROR; evaluation served=true
[CR-7]     slot 394.11 ms: manager @6e3fcb13 ERROR
[CR-7]   3 s later: status=Error slot=ERROR; evaluation served=true
  + variant: an ERROR a reported before the re-init, still queued on its lane, ends the slot and status Error
3 tests passed. 0 tests failed. 0 tests ignored.
```
Variant with backlog 500, 3 of 3 runs:
```
[CR-7]   a.initialize() calls=2; ERROR handed to a's lane -0.71 ms; re-init entered 5.55 ms, returned 5.55 ms; ERROR still queued when b was released=true
[CR-7]     slot 5.57 ms: manager @00244518 READY
[CR-7]     slot 27.85 ms: manager @00244518 ERROR
[CR-7]   3 s later: status=Error slot=ERROR; evaluation served=true
  …(runs 2–3: READY 1.29/0.40 ms → ERROR 19.38/14.85 ms; 3 s later status=Error slot=ERROR)
1 tests passed. 0 tests failed. 0 tests ignored.
```

How the output shows the defect, against the expected result:
- **Defect:** the ERROR was handed to the lane before the re-init started. The restored manager then went READY → ERROR, and the status was still `Error` 3 s later.
- **Expected:** the control. The same ERROR applied before the rollback ends `Ready`/`READY`.
- **Effect 1:** the write landed on mA2, which no slot holds, and the instance ended Ready, so the lost write itself is harmless. Its only visible trace is that subscribers get `Error(a)` after `Ready(a)` while the status is Ready. That comes from the same late capture.

**Checklist**
1. **Did Level 0 or Level 1 alone trigger it?** Yes: 3 of 3 runs at backlog 60000, and 3 of 3 at backlog 500.
2. **Injected precondition:** none. The real-API sequence is:
   - build the instance on a;
   - `setProvider(b)`, where b's init blocks and then throws;
   - `a.emit(CONFIGURATION_CHANGED)` × N, then `a.emit(PROVIDER_ERROR).await()`;
   - the rollback re-initializes a.
3. **Who observes the wrong outcome:**
   - `FeatureFlags.providerStatus` returns `Error` (`FeatureFlagsLive.scala:292`, driven by `EventBridge.scala:88-97`).
   - The SDK client's `getProviderState` returns ERROR (`OpenFeatureClient.java:80-81`).
   - `onProviderError` handlers fire.
   - Evaluations still serve, because `Error` doesn't block them (`Evaluator.scala:93-94`).
4. **Permanent, or later resolved or masked?** It persists, and no safeguard masks it.
   - The reconcile runs only when a swap ends, and it ran before the stale write.
   - Nothing in `FeatureFlagsLive`, `EventBridge` or `ProviderStatusMachine` re-reads the slot on a timer.
   - The status stays Error until a emits again. A provider whose init just succeeded has no reason to emit READY.

## Recommendation
Tie each forwarded event to the registration that was current when the provider reported it:
- Give the wrapper a registration counter, bumped in `bindReclaiming`'s `bound` callback (`ProviderRegistration.scala:415-423`), and record it when the event is enqueued.
- On the lane, drop ERROR, STALE and READY events from an older registration. Configuration changes alter no state and can still be delivered.
- Do the check and the `emit` together under the API read lock, released before the `await`, so the lane still holds no lock while it waits.

This matches what the SDK does without the lane, and it also removes effect 1's late handler run. As a regression test, use the variant: assert `Ready` and READY once the lane has drained.

**Not tested here:**
- A queued STALE would end the provider `Stale`.
- A FATAL error would end it `Fatal`, which is final and blocks evaluations (`Evaluator.scala:81`).

**Out of scope:** the init-skip window is MC-1. I found no other defect in this mechanism.

`issue.json` passes `specular findings validate`. The only change to the worktree is the copied test file `core/src/test/scala/zio/openfeature/Cr7RollbackLaneSpec.scala`; main sources are untouched.

Files are in `.specular-output/`:
- confirmation/CR-7/report.md
- confirmation/CR-7/issue.json
- repro/test_bugCR-7_rollback_lane_event_across_reclaim.scala
- repro/test_bugCR-7_rollback_lane_event_across_reclaim.sh
- repro/test_bugCR-7_rollback_lane_event_across_reclaim.log
- repro/test_bugCR-7_rollback_lane_event_across_reclaim.backlog500.log
