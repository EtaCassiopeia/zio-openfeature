# MC-4

Status: REPRODUCED
Run: zof-lifecycle-1

I confirmed MC-4: it reproduces in the real code through the public `setProvider` API, with only timing help (Level 1) and no change to main code. The full report is in `confirmation/MC-4/confirmation.md`. `confirmation/MC-4/issue.json` passes `specular findings ... validate` (`"valid": true`).

# MC-4 — The orphan watcher's own shutdown releases a provider whose SDK shutdown is still queued; a reinstall is shut down while serving (D-2)

- **Source**: MC
- **Novelty**: NEW. No issue, PR or advisory in `EtaCassiopeia/zio-openfeature` reports this mechanism. I searched issues and PRs, merged ones included, up to 2026-12-08. The closest are adjacent mechanisms at other sites: #728/#775, #890/#930, #1014/#1030, #1055/#1058, #1057/#1062 and #1088/#1092. #1079 is this run's tracking issue. Upstream `main` is 3 commits ahead of the checked-out `a566340` (#1093, #1094, #1095), and none of them touches the affected files, so the defect is unfixed on `main`.
- **Location**: core/src/main/scala/zio/openfeature/internal/OrphanedProviders.scala:129

## Description
This applies to an instance that owns its API. After a swap times out, the orphan watcher waits at most `SdkShutDownWait` (3 s) for the SDK's `shutDownOld` of the previous provider, counted from when the incoming provider's `initialize()` returns. If that wait runs out, the watcher shuts the provider down itself (`OrphanedProviders.scala:129-134`). It logs that the SDK "did not shut it down (the slot was bound again meanwhile)".

When the SDK is only late, its `shutDownOld` is still queued. The watcher's shutdown ends the wrapper's cycle. `Registration.released` counts any finished shutdown of the cycle (`ProviderRegistration.scala:192-193`), so `Admit` lets a swap back through with no `AwaitSdkShutDown` wait (`LifecycleState.scala:360-369`).

The reinstall gets a new SDK state manager and a new wrapper cycle. The SDK's queued `shutDownOld` is keyed by the old state manager, not by the provider. It then shuts the provider down and detaches its events while the instance serves it with status `Ready`.

`Admit`'s own wait is also capped at 3 s, and the swap goes ahead when no shutdown has started by then (`FeatureFlagsLive.scala:960-963`). The code documents that as a deliberate trade-off. This defect is different: the watcher's shutdown removes the wait altogether.

## Trigger scenario
1. An instance that owns its API serves `previous`.
2. `setProvider(incoming)` times out because `incoming.initialize()` takes longer than `initTimeout`. `recordOrphan` then starts watching on behalf of `previous` (`FeatureFlagsLive.scala:829-837`, `:1013-1043`).
3. `incoming.initialize()` returns. The SDK thread still has to do three things, in order (`ProviderRepository.java:257-286` in SDK 1.23.0, from the class file's line table):
   - `setState(READY)`, which calls the provider's `getMetadata()`;
   - `emitReady`, under the API read lock;
   - `shutDownOld`.

   That thread runs more than 3 s late.
4. The watcher's wait runs out with `shutDownInCycle` false. It shuts `previous` down itself and drops its entry.
5. `setProvider(previous)`:
   - `refuseSwap` waits for the watcher to settle, then calls `Admit`.
   - No refusal applies, and `released` is true, so no wait is requested.
   - `previous` is bound under a new state manager, initialized again and served `Ready`.
6. The SDK thread resumes and `isStateManagerRegistered(oldManager)` is false:
   - it calls `deregisterGlobalProvider` and `shutdownProvider`;
   - `previous.shutdown()` reaches the wrapper's new cycle (`ManagedProvider.scala:227-260`), which closes its lane and detaches its events.

This is the order of the continuation counterexample `cont1`. The order of the shortest counterexample `bfs1`, state 10, is also reachable. There the late shutdown lands between the swap back binding `previous` and its `initialize()` starting, and the #1055 cancel guard refuses the swap back. That failure is temporary: a retry works.

## Developer intent
- **`OrphanedProviders.scala:22-25`:** the comment says a provider the SDK has not shut down within its bound has been skipped "because the slot was rebound meanwhile". In the repro the slot was never rebound, so the watcher's log message gives the wrong cause.
- **`CHANGELOG.md:570-577` (#728):** "A provider replaced by a swap or rollback is no longer shut down while serving again … The re-install now waits for that shutdown, for up to three seconds." The watcher's shutdown bypasses exactly that wait.
- **`QueuedShutdownSpec` header:** a provider "bound again meanwhile under a new state manager … would be shut down while a slot serves it".
- **`FeatureFlagsLive.scala:960-963` and `formal/lifecycle/README.md:24-33`:** they name only two causes for a shutdown that never arrives, a skipped shutdown and a wedged executor. "Time is not modelled." Neither the watcher nor `released` tells a late SDK thread apart from those two.
- **`ReinstallDuringHungShutdownSpec`:** it defines the consequences checked for this class of bug: status, evaluation value, whether the delegate is closed, and whether events still arrive. The repro checks the same things.

## Reproduction result
Command: `MC4_REPEAT=3 bash repro/test_bugMC-4_watcher_elapsed.sh`, run on JDK 21.0.5, sbt 1.13.1 and checkout `a566340`. The runner copies the testkit spec into the checkout, runs it, and removes it again.

Result: `5 tests passed. 0 tests failed.` in each of the 3 runs (49 s, 44 s, 44 s). The log is `repro/test_bugMC-4_watcher_elapsed.log`, and the worktree is clean afterwards.

| Level | How the SDK thread is made late | Triggered? |
|---|---|---|
| L0 control | Not at all: public API only, real 2 s `initTimeout` | No. The SDK shuts `previous` down promptly and the swap back serves correctly. |
| L1a | The existing `LifecycleProbe` holds `InitReturned` | Yes |
| L1b | No hold: incoming's `getMetadata()` takes 8 s once | Yes. The late shutdown lands about 4.97 s after the swap back started, beyond `Admit`'s 3 s bound. |
| L1c | As L1b, with a 4.5 s stall | Yes |
| Levels 2 and 3 | — | Not needed |

L1c separates this defect from `Admit`'s own 3 s cap. The late shutdown arrives 1493 ms after the swap back started (1493, 1495 and 1493 ms in the three runs). That is inside the 3 s wait `Admit` skipped, so the watcher's accounting alone causes the harm; the test asserts this.

Output of the final run. Lines are verbatim, except that zio-logging lines are shown as `[log <time>] <message>`, and the SLF4J notice and the `[info]` lines are dropped:
```
+ BugMC4WatcherElapsedSpec
  [log 07:03:31.624] setProvider: 'incoming' did not finish initializing within PT2S; status is Error and the previous provider 'previous' was not restored (it is shut down once 'incoming' settles)
===== [MC-4 L0 control]
first swap: Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT2S))
value before any swap: Right(true)
previous' shutdown() calls before the swap back: 1
swap back: Right(()) in 5 ms, AwaitSdkShutDown waits: 0
after swap back: status Ready, value Right(true)
previous shut down again after the swap back started: no (SdkShutDownWait 3000 ms)
after the SDK's late shutDownOld: status Ready, value Right(true), delegate closed false
slot binds previous: true, SDK slot state: READY
status after previous emits PROVIDER_ERROR: Error
setProvider(previous) again: Right(()); then status Error, value Right(true)
previous' lifecycle calls (op, thread): (Initialize,openfeature-provider-thread-1), (Shutdown,openfeature-provider-thread-1), (Initialize,openfeature-provider-thread-1)
=====
  + L0 control: the SDK's shutDownOld is prompt; the watcher leaves it, and the swap back serves previous
  [log 07:03:37.779] setProvider: 'incoming' did not finish initializing within PT20S; status is Error and the previous provider 'previous' was not restored (it is shut down once 'incoming' settles)
  [log 07:03:40.790] shutting down the previous provider 'previous': 'incoming' initialized, but the OpenFeature SDK did not shut it down (the slot was bound again meanwhile)
===== [MC-4 L1a probe hold]
first swap: Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT20S))
value before any swap: Right(true)
previous' shutdown() calls before the swap back: 1
swap back: Right(()) in 2 ms, AwaitSdkShutDown waits: 0
after swap back: status Ready, value Right(true)
previous shut down again after the swap back started: after 4 ms (SdkShutDownWait 3000 ms)
after the SDK's late shutDownOld: status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)), delegate closed true
slot binds previous: true, SDK slot state: READY
status after previous emits PROVIDER_ERROR: Ready
setProvider(previous) again: Right(()); then status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down))
previous' lifecycle calls (op, thread): (Initialize,openfeature-provider-thread-1), (Shutdown,zio-default-blocking-1), (Initialize,openfeature-provider-thread-1), (Shutdown,openfeature-provider-thread-3)
=====
  + L1a (LifecycleProbe holds the SDK thread at InitReturned): previous is shut down while it serves Ready
  [log 07:03:45.903] setProvider: 'incoming' did not finish initializing within PT2S; status is Error and the previous provider 'previous' was not restored (it is shut down once 'incoming' settles)
  [log 07:03:48.916] shutting down the previous provider 'previous': 'incoming' initialized, but the OpenFeature SDK did not shut it down (the slot was bound again meanwhile)
===== [MC-4 L1b slow provider getMetadata]
first swap: Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT2S))
value before any swap: Right(true)
previous' shutdown() calls before the swap back: 1
swap back: Right(()) in 2 ms, AwaitSdkShutDown waits: 0
after swap back: status Ready, value Right(true)
previous shut down again after the swap back started: after 4965 ms (SdkShutDownWait 3000 ms)
after the SDK's late shutDownOld: status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)), delegate closed true
slot binds previous: true, SDK slot state: READY
status after previous emits PROVIDER_ERROR: Ready
setProvider(previous) again: Right(()); then status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down))
previous' lifecycle calls (op, thread): (Initialize,openfeature-provider-thread-1), (Shutdown,zio-default-blocking-2), (Initialize,openfeature-provider-thread-1), (Shutdown,openfeature-provider-thread-3)
=====
  + L1b (incoming's getMetadata() is slow on the SDK's state write): previous is shut down while it serves Ready
  [log 07:03:58.981] setProvider: 'incoming' did not finish initializing within PT2S; status is Error and the previous provider 'previous' was not restored (it is shut down once 'incoming' settles)
  [log 07:04:01.990] shutting down the previous provider 'previous': 'incoming' initialized, but the OpenFeature SDK did not shut it down (the slot was bound again meanwhile)
===== [MC-4 L1c 4.5 s getMetadata stall]
first swap: Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT2S))
value before any swap: Right(true)
previous' shutdown() calls before the swap back: 1
swap back: Right(()) in 1 ms, AwaitSdkShutDown waits: 0
after swap back: status Ready, value Right(true)
previous shut down again after the swap back started: after 1493 ms (SdkShutDownWait 3000 ms)
after the SDK's late shutDownOld: status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down)), delegate closed true
slot binds previous: true, SDK slot state: READY
status after previous emits PROVIDER_ERROR: Ready
setProvider(previous) again: Right(()); then status Ready, value Left(ProviderError(zio.openfeature.internal.ProviderReportedError: provider is shut down))
previous' lifecycle calls (op, thread): (Initialize,openfeature-provider-thread-1), (Shutdown,zio-default-blocking-2), (Initialize,openfeature-provider-thread-1), (Shutdown,openfeature-provider-thread-3)
=====
  + L1c (4.5 s getMetadata stall): the late shutDownOld lands inside the wait Admit skipped, and still shuts previous down
  [log 07:04:06.542] setProvider: 'incoming' did not finish initializing within PT20S; status is Error and the previous provider 'previous' was not restored (it is shut down once 'incoming' settles)
  [log 07:04:09.552] shutting down the previous provider 'previous': 'incoming' initialized, but the OpenFeature SDK did not shut it down (the slot was bound again meanwhile)
===== [MC-4 BFS order]
first swap: Left(ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT20S)), watcher dropped its entry: true, swap back's init held: true
swap back: Left(ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: 'previous' was shut down before its initialize() started))
after it: status Ready, value Right(false), previous' lifecycle calls (Initialize,openfeature-provider-thread-1), (Shutdown,zio-default-blocking-3)
retry: Right(()); after it: status Ready, value Right(true), slot binds previous true
previous' lifecycle calls (Initialize,openfeature-provider-thread-1), (Shutdown,zio-default-blocking-3), (Initialize,openfeature-provider-thread-3), delegate closed false
=====
  + BFS order: the late shutDownOld lands between the swap back's binding and its initialize()
5 tests passed. 0 tests failed. 0 tests ignored.
Executed in 43 s 481 ms
[success] Total time: 44 s, completed Dec 8, 2026, 2:04:12 a.m.
```

In L1a, L1b and L1c, the output shows the defect step by step:
- The watcher shuts `previous` down itself (`Shutdown,zio-default-blocking-N`), although the slot was never rebound.
- The swap back takes 1–2 ms with 0 waits.
- The SDK's late shutdown (`Shutdown,openfeature-provider-thread-3`) reaches `previous` after it was initialized again.
- The status stays `Ready` while every evaluation fails and the delegate is closed.
- `PROVIDER_ERROR` no longer changes the status.
- Installing `previous` again is skipped.

The L0 control shows the correct behaviour on the same code: one SDK shutdown, then `Initialize`, value `Right(true)`, and `PROVIDER_ERROR` moves the status to `Error`.

## Recommendation
- **Decide "skipped" from SDK state, not from a timeout.** The SDK skips the shutdown only when the old state manager is registered again (`isStateManagerRegistered`). The library already reads SDK internals through `ProviderStateAccess`, so at bind time it can capture that manager and check it:
  - If the manager is not registered, the SDK's shutdown will certainly come. Wait for it (cut short only by `resolveAll` or the API's shutdown), and never shut the provider down in the watcher.
  - If it is registered, a slot holds the provider, and `heldByVisibleSlot` already leaves it alone.
- **Tighten `released`.** It should require the shutdown that the registration's return queued, not any finished shutdown of the cycle. One way is to keep an "SDK shutdown still owed" mark when the watcher shut the provider down itself. A swap back then waits or is refused, as #728 intended.
- **Reuse the same check in `refuseSwap`.** Its capped `AwaitSdkShutDown` (`FeatureFlagsLive.scala:960-963`) could then keep waiting, or refuse, when the SDK's shutdown is certain but late, instead of going ahead after 3 s. L1b's 8 s stall shows that case.
- **Sturdier option:** a per-registration proxy, so a stale `shutDownOld` reaches only a dead registration's proxy and never the wrapper a new registration serves.
- **Follow-up:** add L1c as a regression spec, and let the model's `OrphanResolved` take the "wait ran out" branch while `oldPending` holds.

## Checklist
1. **Did Level 0/1 alone trigger it?** Yes, Level 1 alone. L1a uses the library's existing `LifecycleProbe` hold. L1b and L1c use no library hold at all, just a slow provider `getMetadata()` on the SDK thread. Level 0, with no delay, does not trigger it; the control passes.
2. **Level 2/3 evidence:** not used. For mapping only: L1a, L1b and L1c follow `cont1` states 5→7→8–10→11→12–13, and the BFS test follows `bfs1` state 10.
3. **Which consumer sees the wrong outcome:**
   - `FeatureFlags.boolean` and the other typed methods go through `FeatureFlagsLive.valueDetails` → `evaluator.evaluateWithDetails` (`FeatureFlagsLive.scala:207-213`). They return `Left(ProviderError(provider is shut down))` while `providerStatus` is `Ready`.
   - The event bridge no longer gets the provider's events.
   - `setProvider(previous)` is skipped by `slotHolds` (`FeatureFlagsLive.scala:743`).
4. **Is the bad state permanent, masked or resolved?** It is permanent until a swap to a different provider. Nothing masks it: the status stays `Ready`, a reinstall is skipped, and the detached events mean no recovery signal arrives. Only the BFS order is temporary, because the #1055 guard refuses that swap and a retry works.

Files are in `.specular-output/`:
- `confirmation/MC-4/`: `confirmation.md`, `investigation.md` and `issue.json` (validated)
- `repro/`:
  - `test_bugMC-4_watcher_elapsed.scala`
  - `test_bugMC-4_watcher_elapsed.sh`
  - `test_bugMC-4_watcher_elapsed.log`
