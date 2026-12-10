# MC-5

Status: REPRODUCED
Run: zof-lane-1

MC-5 is reproduced. On the real code, the post-swap reconcile overwrites a newer event with an older slot read, so once things are quiet the status contradicts the SDK. It reproduces at all three places the reconcile runs: successful swap, timed-out swap and rollback.

- **Source**: MC
- **Novelty**: NEW. Prior-report search of issues and recently merged/closed PRs (including #601, #717, #746, #948 and today's #1116–#1133) found nothing matching; re-checked just now.
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:1120

## Description
Every `setProvider` exit runs `reconcileRegistration` after the swap gate drops: success at `:923`, timeout at `:912`, failure or rollback at `:919`.

- It reads the SDK's slot inside `ZIO.attemptBlocking` (`:1122-1126`).
- It applies the signal that state implies in a later, separate step (`applySignal` → `EventBridge.scala:68-70` → `lifecycle.run`), without re-reading the slot.
- The bridge's own path, `applySdkSignal` (`EventBridge.scala:88-100`), does the read inside that step; the reconcile does not.

If a newer event writes the slot and the bridge applies it between the reconcile's read and its write, the older read wins. The status machine allows this in both directions (`ProviderStatusMachine.scala:86-100`), so the instance can end up:
- **`Error` while the SDK reports `READY`**: the counterexample, S6.
- **`Ready` while the SDK reports `ERROR`**: the mirror, after a successful swap, a timed-out swap or a rollback.

Nothing re-syncs; only the provider's next event or the next swap corrects it. Evaluations are unaffected.

## Trigger scenario
S6, the counterexample (`MC_followup_s6_d6_bfs.out`), through the public `setProvider`:
1. Provider `x` is serving and `Ready`; call `setProvider(y)`.
2. `y.initialize()` returns and the library has seen it, but the SDK has not yet marked `y` `READY`. `ProviderRegistration.scala:265-266` says this gap can be stretched on a starved host.
3. `y` reports `ERROR`, so the slot becomes `ERROR`; the handler does nothing while the swap is in progress.
4. The swap settles on `ERROR` (status `Error`) and the gate drops.
5. The reconcile reads `ERROR`.
6. The SDK marks `y` `READY` and sends `PROVIDER_READY`; the bridge reads `READY` and sets the status to `Ready`.
7. The reconcile applies its stale `EventError(false)`: the status becomes `Error` while the slot is `READY`.

The mirror works the same way in reverse: the reconcile reads `READY`, the provider then reports `ERROR` (status `Error`), and the stale `EventReady` leaves `Ready` over `ERROR`.

## Developer intent
- **#601 (owner's triage):** "Read the state inside `statusRef.modifyZIO` … so a stale read cannot be applied after a later handler's write. This generalizes what … `reconcileRegistration` already do[es]". The rule names the reconcile, but only the bridge path was converted.
- **`applySdkSignal` scaladoc (`EventBridge.scala:75-87`):** "whichever handler applies last reads the slot's final state … the status follows the slot."
- **`docs/lifecycle.md:28-37`, `docs/design/lifecycle.md:30`, and `StatusCatchesUp` in the repo's `formal/lifecycle` model** say the same. That model treats the reconcile as one atomic step (#746), so it cannot see this window.
- **`FeatureFlagsLive.scala:1113-1114`:** "applied twice, which the machine absorbs". That holds only when the state is the same.

## Reproduction result
Run with `bash .specular-output/repro/test_bugMC-5_reconcile_stale_slot_read.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.BugMC5ReconcileStaleSlotReadSpec"` in the worktree on JDK 21.0.5 at `ed72250`. The test is `repro/test_bugMC-5_reconcile_stale_slot_read.scala`; the full log is `repro/MC-5.log`.

```
openjdk version "21.0.5" 2024-10-15 LTS
[MC-5] L0 RESULT: 4000 swaps in 6s, 0 persistent status/slot mismatches, 0 swaps returned an error, 0 swaps whose events were not all on the hub within 300ms
[MC-5] L0b RESULT: 4000 swaps in 15s, 0 persistent status/slot mismatches, 0 swaps returned an error, 0 swaps whose events were not all on the hub within 300ms
[MC-5] L1 S6 RESULT: status=Error slot=READY observed=Observed(Error,READY,Error,Right(true),true,false,Error,READY) recoveredBy(next event)=Ready
[MC-5] L1 S6 control RESULT: status=Ready slot=READY observed=Observed(Ready,READY,Ready,Right(true),false,true,Ready,READY)
[MC-5] L1 success-path RESULT: status=Ready slot=ERROR observed=Observed(Ready,ERROR,Ready,Right(true),false,true,Ready,ERROR) recoveredBy(next event)=Error
[MC-5] L1 timed-out-swap RESULT: status=Ready slot=ERROR swap=Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT1S)) observed=Observed(Ready,ERROR,Ready,Right(true),false,true,Ready,ERROR)
[MC-5] L1 rollback RESULT: status=Ready slot=ERROR swap=Left(ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: y: cannot start)) observed=Observed(Ready,ERROR,Ready,Right(true),false,true,Ready,ERROR)
7 tests passed. 0 tests failed. 0 tests ignored.
```
Each `Observed(...)` lists, in order: the status, the SDK slot, what `awaitReady(1s)` returned, the flag evaluation, whether an error handler registered after the swap ran at once, whether a ready handler did, then the status and slot after another quiet second.

S6 probe trace (excerpt):
```
  16  InitReturned  [... on openfeature-provider-thread-2]
  17       ^ held at 'SDK thread after y.initialize() returned'
  22  StatusWritten(Error)  [zio-fiber-36053 on zio-default-blocking-4]
  27  ApplySignal(EventError(false))  [zio-fiber-36053 on zio-default-blocking-4] <reconcile fiber>
  28       ^ held at 'reconcile apply'
  33  StatusWritten(Ready)  [zio-fiber-36064 on openfeature-event-handler-thread-1]
  37  StatusWritten(Error)  [zio-fiber-36053 on ZScheduler-Worker-5] <reconcile fiber>
  39  ## setProvider(y) returned Right(()): status=Error slot=READY
```
Line 33 writes the newer `Ready`; line 37 is the reconcile's stale `Error` overwriting it. The control order ends `Ready` over `READY`, as it should.

How far each level got:
- **Level 0** (public API only, no probe): 4,000 swaps in the final run plus 18,000 in earlier runs on JDK 17, with no hits.
- **Level 0b** (same trigger under CPU contention): 4,000 swaps, no hits. The trace explains why: the reconcile's read and write run back to back on one thread, so the window is microseconds wide.
- **Level 1** (the library's own `LifecycleProbe` holds, timing only): reproduces every case deterministically.
- Levels 2 and 3 were not used.

**Checklist:**
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 1. It used the public `setProvider`, real SDK events and the library's own probe holds; nothing was injected and no source was patched.
2. **Injected pre-condition?** Not applicable. The holds only delay threads at the SDK's READY write (the window the code comments on at `ProviderRegistration.scala:265-266`) and in the reconcile's read-to-write gap. These match counterexample states 4–19.
3. **Which consumer sees a wrong outcome?** All observed in the run, not argued:
   - `providerStatus` (`FeatureFlagsLive.scala:292`) returns the wrong state.
   - `awaitReady` (`FeatureFlagsLive.scala:670`), documented as the `/ready` probe, returned `Error` after its full wait while the SDK said `READY`. In the mirror cases it returned `Ready` at once over a failed provider.
   - Immediate handler delivery (`EventBridge.scala:387-410`) is reversed: an error handler registered after the swap runs at once on a `READY` provider and a ready handler does not; the mirror flips this.
4. **Permanent or masked?** It lasts until the provider's next event or the next swap. It was unchanged after a quiet second and only the provider's next event fixed it. A provider that never emits again stays wrong indefinitely, so this is not MASKED.

## Recommendation
- Do the reconcile's slot read inside the lifecycle step, as `applySdkSignal` does: inside `lifecycle.runWith`, apply `EventBridge.signalForSlot(state)` only if the slot still binds the provider, otherwise do nothing.
- Run the FATAL `onReady` countdown off the transition that step returns.
- Drop the `attemptBlocking` hop.
- Fix the comment at `:1113-1114`.
- Keep the four Level 1 cases as regression tests, asserting that the status matches the slot once quiet.

Unrelated to the bug: the Level 0 stress run piled up idle SDK emitter threads, one per swap. These come from the SDK's cached pool, which ends idle threads after 60 s, so this is not a library leak; the test now waits for them to drain between runs.

Files are in `.specular-output/`:
- repro/test_bugMC-5_reconcile_stale_slot_read.scala
- repro/test_bugMC-5_reconcile_stale_slot_read.sh
- repro/MC-5.log
- confirmation/MC-5/report.md
- confirmation/MC-5/issue.json (passes `specular findings validate`)
