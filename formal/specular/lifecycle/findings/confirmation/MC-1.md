# MC-1

Status: REPRODUCED
Run: zof-lifecycle-1

## MC-1: a swap back admitted after Admit's 3 s bound elapses is shut down by the SDK's late `shutDownOld`

The finding reproduces in the real library on JDK 21: 4 of 4 tests passed, each repeated 3 times. It needed only a provider call that hangs (Level 1). It is a known, accepted trade-off upstream, still unfixed.

- **Source**: MC
- **Novelty**: KNOWN (cite: https://github.com/EtaCassiopeia/zio-openfeature/issues/728, https://github.com/EtaCassiopeia/zio-openfeature/issues/890; fix-status: unfixed)
- **Location**: core/src/main/scala/zio/openfeature/internal/LifecycleState.scala:309

## Description
`setProvider` (`FeatureFlagsLive.scala:740-745`) can install a provider whose earlier registration this instance replaced. That happens on a swap back, or when re-installing after a rollback. In that case `refuseSwap` (`FeatureFlagsLive.scala:944-976`) runs `Admit`, which asks for `AwaitSdkShutDown` (`LifecycleState.scala:360-369`). It then waits `SdkShutDownWait` = 3 s (`OrphanedProviders.scala:192`) on `ManagedProvider.awaitShutDown` (`ManagedProvider.scala:201-211`), a wall-clock wait.

If the 3 s pass with no shutdown *running*, `SdkShutDownAwaited(provider, stillRunning = false)` (`LifecycleState.scala:309-312`) drops the `Replaced` entry and admits the swap. This treats a **late** SDK `shutDownOld` like a **skipped** one, but the late call still runs:
- In SDK 1.23.0, `shutDownOld(oldManager)` checks whether the old state manager is still registered, by manager identity.
- The provider, now bound again, has a **new** manager, so the old manager is unregistered and the queued task calls `provider.shutdown()`.
- The wrapper was never shut down, so the re-install keeps the same wrapper cycle (`startCycle`, `ManagedProvider.scala:328-336`).
- The late call therefore passes the once-per-cycle guard (`:233`). It reaches the delegate now serving, closes its lane and detaches its events (`:254-256`).

One correction to the finding's summary: the provider is *not* in a new wrapper cycle. The consequence is the same.

What the user sees:
- `setProvider` returns `Right` and the status is Ready.
- Every evaluation then fails with `ProviderError "provider is shut down"`, the status stays Ready, and nothing is logged.
- A later PROVIDER_ERROR event from that provider is ignored.
- Calling `setProvider` with the same provider again is a no-op.

## Trigger scenario
**Swap-back shape:**
1. The instance serves A (wrapper WA, SDK manager MA).
2. `setProvider(B)`: B initializes and the SDK writes READY, so the swap succeeds and records `Replaced(regB, WA)` (`FeatureFlagsLive.scala:871`). The SDK provider thread has not yet reached `shutDownOld(MA)`. For example, it is still inside B's `getMetadata()`, which `FeatureProviderStateManager.setState` calls right after the READY write. It could also be held by the API read lock in `emitReady`, or by a starved executor.
3. `setProvider(A)`: `Admit` → `AwaitSdkShutDown(WA)`. The 3 s pass with no shutdown running, so the swap is admitted. A is bound under a new manager MA', initialized again and reported Ready.
4. The SDK thread resumes. `shutDownOld(MA)` finds MA unregistered and calls `WA.shutdown()`, which calls `A.shutdown()` while A is bound and serving.

**Rollback shape** (the counterexample `hunt_admit_elapsed_bfs1.out`): `p0 → p1` fails and rolls back, recording `Replaced(restored, incoming)` (`FeatureFlagsLive.scala:419`). `setProvider(p1)` is then called again, and p1 is shut down while bound (`BoundNotShutDown`, then `ServedNotShutDown`).

## Developer intent
The wait exists to prevent exactly this outcome. The code comment at `FeatureFlagsLive.scala:960-963` gives a reason for proceeding when it times out: the SDK may have *skipped* the shutdown (the provider is still in another slot), or its executor may be wedged. The maintainers accepted that trade-off knowingly:
- **#728, decision 1:** "If the bound elapses … the swap proceeds, as today." Refusing was rejected because a skipped shutdown would be "refused forever".
- **#890** (fixed by #931 only for the case where the shutdown is already running): "What remains: a shutdown queued on a wedged executor that starts only after the re-install still closes the provider … It stays documented as #728's accepted case." The same issue calls this end state harmful.
- **`formal/lifecycle/README.md:28-30`:** time is not modelled, so the case where the bound elapses is outside the base model.
- **`docs/providers.md:354-361`:** documents the 3 s wait and the still-running refusal. It does **not** warn that a shutdown starting after the wait closes the re-installed provider.
- **Tests:** none cover a shutdown that has not yet started when the bound elapses.

So the behaviour is known and accepted, but it is undocumented for users and its consequence is silent and permanent.

## Reproduction result
- **Level:** escalation Level 1, timing only. A user-supplied provider holds the SDK provider thread in its own `getMetadata()` during `setState`, which is a provider call that hangs. There is no library change, no probe and no mocked peer.
- **Scenario:** a testkit spec that builds instances through `FeatureFlagsFactories.build`, at source `a566340` with SDK 1.23.0 on JDK 21.0.5.
- **Command:** `bash .specular-output/repro/test_bugMC-1_admit_elapsed_late_shutdown.sh`
- **Log:** `repro/MC-1.log`

```
[MC-1 swap-back L1] held=true heldThread='openfeature-provider-thread-1' first=true victimShutdownsBeforeReinstall=0 reinstall=Right(()) after 3014ms victimShutdownsAtReinstall=0 boundAfterReinstall=true statusAfterReinstall=Ready valueAfterReinstall=Right(true)
[MC-1 swap-back L1] victim shutdown() calls: AtShutdown(true,Ready,openfeature-provider-thread-3,true)
[MC-1 swap-back L1] after late shutdown: status=Ready value=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)) delegateClosed=true statusAfterErrorEvent=Ready ops=Initialize,Initialize,Shutdown
[MC-1 swap-back L1] setProvider(victim) again: Right(()) value=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)) status=Ready ops=Initialize,Initialize,Shutdown
[MC-1 rollback L1] held=true heldThread='openfeature-provider-thread-1' first=false victimShutdownsBeforeReinstall=0 reinstall=Right(()) after 3004ms victimShutdownsAtReinstall=0 boundAfterReinstall=true statusAfterReinstall=Ready valueAfterReinstall=Right(true)
[MC-1 rollback L1] victim shutdown() calls: AtShutdown(true,Ready,openfeature-provider-thread-3,true)
[MC-1 rollback L1] after late shutdown: status=Ready value=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)) delegateClosed=true statusAfterErrorEvent=Ready ops=Initialize,Initialize,Shutdown
[MC-1 rollback L1] setProvider(victim) again: Right(()) value=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)) status=Ready ops=Initialize,Initialize,Shutdown
```

Level 0 controls (no hold): the SDK's shutdown lands first, and the re-install serves correctly.
```
[MC-1 swap-back L0] victim shutdown() calls: AtShutdown(false,NotReady,openfeature-provider-thread-2,true)
[MC-1 swap-back L0] after late shutdown: status=Ready value=Right(true) delegateClosed=false statusAfterErrorEvent=Error ops=Initialize,Shutdown,Initialize
[MC-1 rollback L0] victim shutdown() calls: AtShutdown(false,Error,openfeature-provider-thread-2,true)
[MC-1 rollback L0] after late shutdown: status=Ready value=Right(true) delegateClosed=false statusAfterErrorEvent=Error ops=Initialize,Shutdown,Initialize
```
```
  + L0 control, swap back: the SDK's shutdown of A lands first, and the swap back installs A afresh - repeated: 3
  + L1, swap back: admitted after the 3 s wait with A's shutdown still queued; it then closes A while bound and Ready - repeated: 3
  + L0 control, rollback shape: the SDK's shutdown of F lands first, and the swap to F installs it afresh - repeated: 3
  + L1, rollback shape: the swap to F is admitted after the wait; the rollback's late shutDownOld closes F while bound and Ready - repeated: 3
4 tests passed. 0 tests failed. 0 tests ignored.
[success] Total time: 86 s (0:01:26.0), completed Dec 8, 2026, 1:52:12 a.m.
```

In the Level 1 runs, the only `shutdown()` of the victim comes from the SDK's `shutdownProvider` task (`sdkTask=true`). At that moment the victim is bound and Ready, which is `BoundNotShutDown` and `ServedNotShutDown`.

## Recommendation
- **Fix:** when the wait elapses with the shutdown not yet started, refuse the swap with a typed, retryable error like `StillShuttingDown`, and keep the `Replaced` entry. Proceed only when the provider is still bound in another slot of that API (`ApiInstances.boundInAnySlot`, `ApiInstances.scala:119-125`); that is the skipped-shutdown case the bound was added for.
- **What to decide:** that helper sees only the slots the library knows about. A provider an application bound directly on some other domain would be refused again on each retry. The choice is between that refusal and the current silent dead provider.
- **At minimum:** document the case in `docs/providers.md`, and add a Level 1 regression test like these specs.

**Checklist (before REPRODUCED):**
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 1 alone: a provider call holding the SDK thread, which is timing only.
2. **If Level 2 or 3 was used, how is the state reachable?** Neither was used. Both shapes are driven entirely through real `setProvider` calls, and the rollback shape matches counterexample `bfs1`.
3. **Which real consumer observes the wrong outcome?**
   - `FeatureFlags.boolean` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:98`) returns `ProviderError "provider is shut down"`.
   - `providerStatus` (`FeatureFlagsLive.scala:292`) reports Ready.
   - The status no longer follows provider events (`events`, `FeatureFlagsLive.scala:286`).
   - `setProvider` (`FeatureFlagsLive.scala:740-745`) returned `Right`, and calling it again is a no-op.
4. **Is the bad state permanent, resolved or masked?** Permanent: nothing in the instance recovers or masks it. Only swapping to a different provider might, and that was not tested.

The registry proposal `confirmation/MC-1/issue.json` passed `specular findings validate` (`valid: true`). Notes are in `investigation.md` and `reproduction.md` alongside it, and the worktree was left clean.
