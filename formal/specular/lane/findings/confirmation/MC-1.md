# MC-1

Status: REPRODUCED
Run: zof-lane-1

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/ManagedProvider.scala:419

Reproduced on both routes. The rollback route triggered with the public API alone (Level 0) in 3 of 150 runs, and again in 6 of 400. The swap route needed Level 1 timing help, where it reproduces every time. A control run with the same timing help but no event behaves correctly. Invariant `InitNotSkipped`; counterexamples `spec/output/MC_hunt_s7_rollback_bfs1.out` (swap route) and `spec/output/MC_hunt_s1_swap_bfs1.out` (rollback route). Tested on source `ed72250`, OpenFeature Java SDK 1.23.0, JDK 21.0.5, with main code unmodified.

## Description

A `ManagedProvider` wrapper passes its provider's events on to the SDK from the moment the wrapper is built (`ManagedProvider.scala:95`). Events go through the wrapper's lane (`:419-430`) and then the wrapper's own `emit` (`OrderedEmitter.scala:85-87`). Nothing checks whether a registration's `initialize()` is still waiting to run.

In the SDK, the event lands on the state manager the latest binding created. The SDK's init task calls `initialize()` only if that manager is still NOT_READY when the task runs, and then runs `shutDownOld` either way.

So an event the provider emits from its own thread, landing between a binding and that check, has two effects:
- the SDK skips `initialize()`;
- the SDK shuts down the provider that the binding replaced.

The binding can be a `setProvider` swap or a failed swap's rollback.

The library marks the attempt as submitted right after the binding (`ProviderRegistration.scala:414-423`). It assumes "a registration it binds in NOT_READY always leads to one" (`ManagedProvider.scala:129-131`). Since nothing ever enters the attempt:
- the settle waits out the whole init timeout (`ProviderRegistration.scala:213-239`);
- `initUnfinished` (`ManagedProvider.scala:140`, read by `Bound.initializing`) stays true for good.

**Rollback route:**
- The rollback stalls for the init timeout and logs "did not settle" (`FeatureFlagsLive.scala:411-427`).
- The next failed swap does not roll back to the provider that was serving (`FeatureFlagsLive.scala:863-874`). That provider is shut down, the instance goes to Error, and evaluations fail.
- Installing that provider, or the failed one, is refused for good (`LifecycleState.scala:352`, `:355`).

**Swap route:**
- The new provider serves without ever being initialized.
- The reconcile at `FeatureFlagsLive.scala:909-913` sets the status to Ready while every evaluation fails.
- The SDK has already shut the previous provider down. Installing it again is refused for good ("PendingOrphan").
- After a later failed swap, installing the new provider again is refused too ("StillInitializing").

## Trigger scenario

**Rollback route (Level 0, public API only):**
1. `FeatureFlags.fromProvider(x, FeatureFlagsConfig.default.withInitTimeout(1.second).withIsolatedApi)` builds an instance serving `x`. `x` reports its health (STALE/READY) from its own thread, as streaming and polling providers do.
2. `setProvider(y)` is called and `y.initialize()` throws. The rollback binds `x` again on a new state manager (NOT_READY), and the SDK queues `x.initialize()`.
3. One of `x`'s health events goes through the lane and reaches that manager before the SDK's task checks it.
4. The SDK skips `x.initialize()` and calls `y.shutdown()`. The rollback logs "previous provider 'x' did not settle in its slot within PT1S". From then on `x`'s wrapper reads `initUnfinished=true`.
5. A later failing `setProvider(z)` does not roll back. `x` is shut down, the status is Error, and evaluations fail. `setProvider(x)` is refused: "'x' is still initializing …".

**Swap route (Level 1, the SDK's executor thread starts late):**
1. The instance serves `a`. `setProvider(b)` binds `b` and the SDK queues `b.initialize()`.
2. `b` emits PROVIDER_READY from its own thread, and the slot becomes READY.
3. The SDK skips `b.initialize()` and calls `a.shutdown()`.
4. `setProvider(b)` times out.
5. The status becomes Ready while evaluations fail with `ProviderNotReady`.
6. `setProvider(a)` is refused. After a later failed `setProvider(c)`, `setProvider(b)` is refused too.

Both runs match the counterexamples: S7 states 2-9 for the swap route, S1 states 9-15 for the rollback route.

## Developer intent

- `ManagedProvider.scala:129-131` says a registration bound in NOT_READY "always leads to one" `initialize()`.
- `ManagedProvider.scala:518-521` says a submitted attempt "is entered by that call". `Bound.scala:14-18` says the queued call is "certain to enter".
- The `setProvider` contract in `FeatureFlagsAdmin.scala:72-105` says:
  - if the new provider's `initialize()` fails, "the previous provider is registered again";
  - a timed-out swap recovers "if it finishes initializing later";
  - re-installing the previous provider is refused only "until the new provider has settled".
- The comment at `FeatureFlagsLive.scala:842-843` reads "The new provider's `initialize()` is still running on the SDK's executor".
- `FeatureFlagsLive.scala:325-327` says a rollback re-registration makes the SDK call `initialize()` again.
- This is not one of the documented limits.

## Reproduction result

- **Test:** `repro/test_bugMC-1_init_skipped_by_lane_event.scala`
- **Runner:** `repro/test_bugMC-1_init_skipped_by_lane_event.sh`
- **Command:** `sbt -batch ++3.3.9 "core/testOnly zio.openfeature.repro.MC1InitSkippedByLaneEventSpec"`. The full log is `repro/MC-1.log`.
- **Rerun:** the same command with `-- -t "L0 rollback"` and `MC1_ITERATIONS=400`; log in `repro/MC-1.L0-rollback.log`.

Levels:
- **L0:** public factories and `setProvider` only; providers report health about every 50 µs from their own thread.
- **L1a:** L0 under CPU overload.
- **L1b:** two timing aids, no logic changes:
  - The SDK provider executor's next new thread waits on a latch before starting. This uses the executor's thread factory and keep-alive setting, reached by reflection.
  - The swap waits at the library's own test hooks (`SdkBind`, `SwapRollback`, `RollbackBind`).

| Level | Swap route | Rollback route |
|---|---|---|
| L0 | 0/150 | **3/150**, then **6/400** with the follow-on effects |
| L1a | 0/150 | 0/150 |
| L1b | **reproduced every run** | **reproduced every run** |

My first L1b-only run failed the control because of a bug in my test: it read the counters after the later steps. After fixing that, all 7 tests pass.

```
[L0 swap] 0/150 runs skipped initialize()
[L0 rollback] 3/150 runs skipped initialize()
[L0 rollback]   hit #82 swap x->y (fails, rolls back) took 1017 ms: Left(ProviderInitializationFailed(GeneralError: y: cannot connect)); x.initialize() calls=1, y.shutdown() calls=1, status=Stale, x wrapper: initsStarted=1, initUnfinished=true
[L1a swap] 0/150 runs skipped initialize()
[L1a rollback] 0/150 runs skipped initialize()
[L1b control] setProvider(b) took 4 ms -> Right(()); b.initialize() calls=1; a.shutdown() calls=1; status=Ready; slot=READY; eval(flag)=Right(FlagResolution(true,Some(on),Static,FlagMetadata(Map()),flag,None,None)); b wrapper: initsStarted=1, initUnfinished=false
[L1b control] setProvider(c) (c's initialize() throws) -> Left(ProviderInitializationFailed(GeneralError: c: cannot connect)); status=Ready; slot=READY; slot holds c=a; b.initialize() calls=1; b.shutdown() calls=1
[L1b swap] idle=true sdkThread=Some(openfeature-provider-thread-3) heldAtSdkBind=true slotAtSdkBind=NOT_READY b reported READY=true slot READY before the SDK task ran=Some(true) a shut down=true
[L1b swap] setProvider(b) took 2017 ms -> Left(ProviderInitializationFailed(TimeoutException: Provider initialization exceeded PT2S)); b.initialize() calls=0; a.shutdown() calls=1; status=Ready; slot=READY; eval(flag)=Left(ProviderNotReady(NotReady)); b wrapper: initsStarted=0, initUnfinished=true
[L1b swap] after 6s more: b.initialize() calls=0, b wrapper: initsStarted=0, initUnfinished=true, status=Ready, slot=READY, eval(flag)=Left(ProviderNotReady(NotReady))
[L1b swap] setProvider(a) -> Left(ProviderInitializationFailed(IllegalStateException: 'a' cannot be installed again until 'b', which replaced it in a swap or rollback that timed out, finishes initializing))
[L1b swap] setProvider(b) -> Left(ProviderInitializationFailed(IllegalStateException: 'b' is still initializing from an earlier registration and cannot be installed again until that initialize() returns)); status=Error; b wrapper: initsStarted=0, initUnfinished=true
[L1b rollback] heldAtSwapRollback=true idle=true sdkThread=Some(openfeature-provider-thread-4) heldAtRollbackBind=true slotAtRollbackBind=NOT_READY slot READY before the SDK task ran=true y shut down by the SDK=true
[L1b rollback] setProvider(y) took 2008 ms -> Left(ProviderInitializationFailed(GeneralError: y: cannot connect)); x.initialize() calls=1; y.shutdown() calls=1; status=Ready; slot=READY; eval(flag)=Right(FlagResolution(true,Some(on),Static,FlagMetadata(Map()),flag,None,None)); x wrapper: initsStarted=1, initUnfinished=true
[L1b rollback] setProvider(z) (z's initialize() throws) -> Left(ProviderInitializationFailed(GeneralError: z: cannot connect)); status=Error; slot=ERROR; slot holds z; x.initialize() calls=1; x.shutdown() calls=1
[L1b rollback] setProvider(x) -> Left(ProviderInitializationFailed(IllegalStateException: 'x' is still initializing from an earlier registration and cannot be installed again until that initialize() returns))
[L1b rollback] library log ERROR: setProvider rollback: previous provider 'x' did not settle in its slot within PT2S; it holds the failed provider 'y', which is shut down once it settles; status remains Error
7 tests passed. 0 tests failed. 0 tests ignored.
== L0 rollback rerun (MC1_ITERATIONS=400) ==
[L0 rollback] 6/400 runs skipped initialize()
[L0 rollback]   hit #204 swap x->y (fails, rolls back) took 1002 ms: Left(ProviderInitializationFailed(GeneralError: y: cannot connect)); x.initialize() calls=1, y.shutdown() calls=1, status=Ready, x wrapper: initsStarted=1, initUnfinished=true; then setProvider(z) (z's initialize() throws) -> Left(ProviderInitializationFailed(GeneralError: z: cannot connect)), status=Error, eval(flag)=Left(ProviderNotReady(NotReady)), x.shutdown() calls=1; then setProvider(x) -> Left(ProviderInitializationFailed(IllegalStateException: 'x' is still initializing from an earlier registration and cannot be installed again until that initialize() returns))
```

The skipped call shows as `x.initialize() calls=1` with `y.shutdown() calls=1`, or `b.initialize() calls=0` with `a.shutdown() calls=1`. In both cases `initUnfinished=true` with `initsStarted` unchanged, and it stays that way 3 init timeouts later. The correct behaviour is in the `[L1b control]` lines: the swap succeeds in 4 ms, and a later failed swap rolls back to `a`.

**Checklist**
1. **Did L0 or L1 alone trigger it?** Yes. L0 alone triggered the rollback route (3/150 and 6/400, with the full chain of effects). L1 timing alone triggered both routes every time.
2. **L2/L3:** not used.
3. **Who sees a wrong outcome:**
   - Callers of `setProvider` (`FeatureFlagsLive.scala:752`) see:
     - the rollback stalls and does not settle (`:411-427`);
     - the next failed swap does not roll back, and the serving provider is shut down (`:863-874`);
     - `setProvider` of those providers is refused for good (`LifecycleState.scala:352`, `:355`, via `FeatureFlagsLive.scala:1007-1021`).
   - On the swap route, `providerStatus` (`FeatureFlagsLive.scala:292`) reports Ready while `booleanDetails` fails with `ProviderNotReady`.
4. **Permanent or masked?** Permanent:
   - The attempt is never entered.
   - The orphan watcher waits until the instance shuts down (`OrphanedProviders.scala:85-87`).
   - A shutdown's cancel still leaves the attempt reading as queued (`ManagedProvider.scala:129-131`).
   - The refusals still hold after later swaps.
   - The reconcile does not hide the problem: it makes the status read Ready while evaluations fail.

   I did not test whether the same provider object is also refused on other instances, through its JVM-wide wrapper (`ManagedProvider.scala:558-562`).

## Recommendation

- **Close the window.** Hold a wrapper's events in its lane, in order, while its current registration's `initialize()` is queued but not yet entered. Release them once the call enters, or the attempt is cancelled or replaced.
  - The hold must be in place before the binding builds the new state manager, because `emit` captures the listener when it is called.
  - In practice: mark the attempt before `bindReclaiming`, and have the lane check that mark before it calls `emit`.
- **Detect a skipped call as a backstop.** The signs: the manager left NOT_READY, the attempt was never entered, and `shutDownOld` ran. Then:
  - resolve the attempt as skipped and report it, instead of waiting out the timeout;
  - on the swap route, fail and roll back a provider that was never initialized, rather than let it serve with status Ready.
- **Add regression tests** from the L1b scenarios.

The finding record is in `confirmation/MC-1/issue.json` (passes `specular findings validate`). Everything is in `.specular-output/`:
- `confirmation/MC-1/confirmation.md` (this report)
- `confirmation/MC-1/investigation.md`
- `repro/MC-1.log`
- `repro/MC-1.L0-rollback.log`
- `repro/MC-1.excerpt.txt`
