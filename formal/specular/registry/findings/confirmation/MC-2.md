# MC-2

Status: REPRODUCED
Run: zof-registry-1

MC-2 is confirmed. After an instance's swap off provider x returns, x can be bound again before the SDK runs the shutdown it queued for x. That late shutdown then closes x while a slot serves it. The instance keeps reporting `Ready`, every evaluation fails, and nothing repairs it.

- **Source**: MC
- **Novelty**: KNOWN (cite: https://github.com/EtaCassiopeia/zio-openfeature/issues/1099, https://github.com/EtaCassiopeia/zio-openfeature/issues/1096; fix-status: unfixed)
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:523
- **Severity**: High
- **Reproduction test**: `repro/test_bugMC-2_queued_shutdown_rebound.scala`, run by `repro/test_bugMC-2_queued_shutdown_rebound.sh`. The final log is `repro/test_bugMC-2_queued_shutdown_rebound.log`.
- **Escalation reached**:
  - Level 0 (no timing help) for the sibling swap: 6 hits in 600 runs.
  - Level 1 (timing in the test's own provider only) for all four paths.

## Description

A swap from x to y returns as soon as the SDK has stored READY for y. The SDK's task still has to run `afterInit` and then `shutDownOld` on x's old state manager. SDK 1.23.0 skips that shutdown only if that exact manager object is still registered: it compares by identity.

By the time the swap returns, the library has stopped protecting x:
- `runSwap` has released its claim on x (`FeatureFlagsLive.scala:784`).
- `queuesShutdownOf` (`FeatureFlagsLive.scala:523-528`) no longer reports x. It reads `holder.initializing` (`ProviderRegistration.scala:177`), and the wrapper clears that when y's `initialize()` returns, which is before READY is stored.

So nothing refuses a new binding of x:
- `unheldWithShutdownQueued` (`ProviderRegistration.scala:386-400`) and its re-check under the API lock pass.
- `refuseReclaim` (`:430-432`) passes.
- A build's `awaitEarlierShutDown` passes, because it only waits for a shutdown that is already running.
- The same instance's swap back waits at `Admit` for 3 s, then proceeds (`LifecycleState.scala:364-369`, `FeatureFlagsLive.scala:964-972`).

x is bound under a new state manager, and the late `shutDownOld` then calls x's `shutdown()`. The wrapper does not absorb it, because it is the first shutdown of x's cycle (`ManagedProvider.scala:227-260`). The shutdown reaches the provider, closes it and detaches its events.

## Trigger scenario

Each path first lets one swap off x return before the SDK's task has run `shutDownOld(x)`. All four use only the public API.

1. **Registry build (S2-registry):** `FeatureFlagRegistry` serves d1 on x. `setProvider("d1", y)` returns, then `setProvider("d2", x)` and `getClient("d2")` build d2 on x.
2. **Sibling swap on a shared API (S2-shared, #1099):** instance A (owner, domain `a`) serves x and instance B (domain `b`) serves z, on one `OpenFeatureAPI`. `A.setProvider(y)` returns, then `B.setProvider(x)` succeeds. This is the retry the docs tell users to make: `docs/providers.md:118` and `FeatureFlagsAdmin.scala:94` ("Retry once that swap ends.").
3. **Same instance's swap back (counterexample `MC_r1_run3.out`, #1096):** d1 swaps x→y and then back to x. In code this only works if the SDK's task is more than 3 s late, because of the bounded wait at `Admit`. I took the counterexample's shape from the finding's description; I did not open the model files.
4. **Failed swap's rollback:** A and B both serve x. `A.setProvider(y)` returns. `B.setProvider(f)` with a failing `f` rolls B back to x under a new manager.

None of these is a by-design exclusion. The instances are on different domains, and the provider being rolled back to has no `initialize()` in flight, so this is not the `SwapFailNoRollback` case.

The window opens whenever the SDK thread is held up after storing READY:
- It calls the provider's `getMetadata()` up to three times in `setState` to log the change.
- `emitReady` then takes the API read lock.
- The thread may simply be descheduled.

## Developer intent

- **Documented contract:** a provider a slot serves is never shut down by a queued shutdown.
  - The `ShutdownQueued` doc (`ProviderRegistration.scala:58-64`) says such a binding "would have it shut down while a slot serves it ... Retry once that registration settles".
  - The `runSwap` ScalaDoc (`FeatureFlagsLive.scala:761-768`) says the same.
  - `FeatureFlagsLive.scala:870` says "a swap to that provider waits".
  - `AwaitSdkShutDown` (`LifecycleState.scala:202-206`) and `docs/providers.md:111-126` describe the same rules.
  - The target guidance's Priority Question 4 expects that "no provider a slot serves is shut down".
- **Git history:** the `holder.initializing` check comes from 98a2d31 and e71c9ad, and the bounded wait from 3a33cef. Both assume the SDK's shutdown follows `initialize()` with no gap.
- **Upstream tracker:**
  - #1099 (open, labelled `ready`) covers this mechanism at these sites. The maintainer reproduced it on `main` (e63ff5cc), and the approved fix plan includes the build path.
  - #1096 (open) covers the swap back.
  - The commits merged after cc27e9c (#1092–#1095, #1105) leave `queuesShutdownOf` and `ApiInstances.shutdownQueued` unchanged.
- **Not an SDK bug:** the SDK tracks queued shutdowns by state manager, as the library's own docs say (`docs/providers.md:112-113`).

## Reproduction result

**Setup:** `repro/test_bugMC-2_queued_shutdown_rebound.sh` installs the spec in the worktree and runs `core/testOnly zio.openfeature.MC2QueuedShutdownReboundSpec`.
- sbt 1.13.1 on JDK 21.0.5, worktree at cc27e9c.
- No main code changed.

**Run 2 output**, verbatim from the log with ANSI codes and three SLF4J warnings removed. Each test's name prints after its output.

```
+ MC2QueuedShutdownReboundSpec
  + Level 0: no timing help, the calls back to back
[L0 sibling swap] 300 runs in 10241 ms: 298 x ok: the SDK shut x down first, x initialized again; 1 x BUG: x shut down while its slot serves it; 1 x rebind failed: ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: 'x223'
[L0 sibling swap]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 2 (shared API): B swaps to x right after A's swap off x returned
[L0 registry build] 300 runs in 11437 ms: 300 x ok: the SDK shut x down first, x initialized again
    + trigger 1 (registry): a build of d2 on x right after d1's swap off x returned
[L0 swap back] 100 runs in 4163 ms: 100 x ok: the SDK shut x down first, x initialized again
    + trigger 3 (counterexample): d1 swaps x -> y and straight back to x
  + Level 1: the swap target's getMetadata() takes 1 ms (no latch)
[L1 1ms sibling swap] 100 runs in 4231 ms: 100 x BUG: x shut down while its slot serves it
[L1 1ms sibling swap]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[L1 1ms sibling swap]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[L1 1ms sibling swap]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 2 (shared API)
[L1 1ms registry build] 100 runs in 4859 ms: 100 x BUG: x shut down while its slot serves it
[L1 1ms registry build]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[L1 1ms registry build]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[L1 1ms registry build]   a BUG run, as its consumer sees it: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 1 (registry)
  + Level 1: the SDK's thread parked after it stored READY (deterministic)
[T1 registry build] d1 on x: boolean(flag)=Right(true); swap(d1: x->y)=Right(()); SDK thread parked before shutDownOld(x)=true; x.calls at the swap's return=List(initialize)
[T1 registry build] getClient(d2) on x -> ok (built)
[T1 registry build] x bound again, SDK thread still parked:  x.calls=[initialize,initialize] slotServesX=true status=Ready boolean(flag)=true
[T1 registry build] SDK thread released, late shutDownOld ran: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T1 registry build] two seconds later:                    x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T1 registry build] setProvider(x) again -> ok (no-op); x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 1 (S2 registry): a registry build binds x after d1's swap off x returned; the late shutDownOld closes it
[T2 sibling swap] swap(a: x->y)=Right(()); SDK thread parked before shutDownOld(x)=true; x.calls at the swap's return=List(initialize)
[T2 sibling swap] swap(b: z->x) -> Right(())
[T2 sibling swap] x bound again, SDK thread still parked:  x.calls=[initialize,initialize] slotServesX=true status=Ready boolean(flag)=true
[T2 sibling swap] SDK thread released, late shutDownOld ran: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T2 sibling swap] two seconds later:                    x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T2 sibling swap] setProvider(x) again -> ok (no-op); x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 2 (S2 shared API, #1099): a sibling's swap binds x after the owner's swap off x returned
[T3 swap back] swap(d1: x->y)=Right(()); SDK thread parked before shutDownOld(x)=true; x.calls at the swap's return=List(initialize)
[T3 swap back] swap(d1: y->x) -> Right(()) after 3015 ms (Admit's bounded wait for the SDK's shutdown of x, then it binds x under a new state manager)
[T3 swap back] x bound again, SDK thread still parked:  x.calls=[initialize,initialize] slotServesX=true status=Ready boolean(flag)=true
[T3 swap back] SDK thread released, late shutDownOld ran: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T3 swap back] two seconds later:                    x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T3 swap back] setProvider(x) again -> ok (no-op); x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 3 (counterexample MC_r1_run3, #1096): d1's client swaps x -> y and back to x before shutDownOld
[T4 rollback] a and b share x (x.calls=List(initialize)); swap(a: x->y)=Right(()); SDK thread parked before shutDownOld(x)=true; x.calls at the swap's return=List(initialize)
[T4 rollback] swap(b: x->f) -> Left(ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: f: initialize failed)) (rolled back to x: slotServesX=true)
[T4 rollback] x bound again, SDK thread still parked:  x.calls=[initialize,initialize] slotServesX=true status=Ready boolean(flag)=true
[T4 rollback] SDK thread released, late shutDownOld ran: x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T4 rollback] two seconds later:                    x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
[T4 rollback] setProvider(x) again -> ok (no-op); x.calls=[initialize,initialize,shutdown] slotServesX=true status=Ready boolean(flag)=FAILED(ProviderNotReady(NotReady))
    + trigger 4 (rollback): a failed swap's rollback binds x after a sibling's swap off x returned
9 tests passed. 0 tests failed. 0 tests ignored.

Executed in 46 s 232 ms
```

**Run 1** (same spec without trigger 4, `repro/test_bugMC-2_queued_shutdown_rebound.run1.log`):
- **Level 0 sibling swap:** 290 ok, 5 BUG, 5 swaps failed with the wrapper's "shut down before its initialize() started" error. That is the same race caught late, and the caller gets a `GeneralError` instead of the retryable `ShutdownQueued` refusal.
- **Level 0 registry build:** 299 ok, 0 BUG, 1 build failed with an error state.
- **Level 0 swap back:** 100 ok.
- **Level 1 (1 ms `getMetadata()`):** 100/100 BUG for each path.
- **T1–T3:** same output as run 2, except T3's wait took 3012 ms.

**How to read the output:** the bug is the run of lines where:
- x was shut down after its latest `initialize()`;
- the slot still serves it;
- status is `Ready`;
- `boolean(flag)` fails where it returned `true` a moment earlier;
- the state is unchanged 2 s later.

The correct outcome would be either:
- a `ShutdownQueued` refusal that changes nothing (`[initialize,shutdown]`), or
- waiting for the shutdown and initializing x again (`[initialize,shutdown,initialize]`, the `ok` outcome above).

The `ProviderNotReady` error type comes from the test provider, which throws it once shut down. Any real provider fails in its own way after its `shutdown()` has released its resources.

## Recommendation

Follow the plan approved on #1099, after #1096:
- **Mark owed shutdowns on the wrapper.** Set an "SDK shutdown owed" mark when a registration replaces a wrapper that no slot holds, and clear it on the SDK's next `shutdown()` of it. Read it in `ApiInstances.shutdownQueued`, which every check above already calls. A rebinding then fails with `ShutdownQueued` until `shutDownOld` has actually run.
- **Same-instance swap back:** after the bounded wait, if no slot holds the provider, refuse with a retryable error or keep waiting. Don't proceed.
- **Docs:** for providers the user registered themselves, document that they must not be re-installed right after a swap moved off them. Reword `docs/providers.md:118` and `FeatureFlagsAdmin.scala:94` to say "retry once the SDK has run the shutdown it queued".
- **Regression tests:** reuse T1–T4. After the fix they should show the rebinding refused or delayed, and evaluations still answering.

## Checklist

1. **Level 0 or Level 1 alone? Yes.**
   - Level 0: the sibling swap failed with no timing help, 1/300 in run 2 and 5/300 in run 1.
   - Level 1: all four paths failed with timing in the swap target's own provider only. Either its `getMetadata()` takes 1 ms (100/100), or it parks the SDK thread once after READY is stored (deterministic).
2. **Level 2/3:** not used. There is no state injection and no source patch. Every step is a public call, e.g. T2: build A on x and B on z on one API; `a.setProvider(y)` returns `Right(())`; `b.setProvider(x)` returns `Right(())`.
3. **Which consumer sees a wrong outcome?** The application's client of the instance serving x. `FeatureFlags.boolean` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:98`) fails with `ProviderNotReady`, while `providerStatus` (`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:292`) reports `Ready`. The provider itself also has its `shutdown()` called while it serves.
4. **Permanent or resolved/masked?** Permanent, nothing masks it.
   - The state is unchanged 2 s later in all four deterministic tests.
   - `setProvider(x)` again is a no-op, because the slot already holds x (`slotHolds`/`skipSwap`, `FeatureFlagsLive.scala:743,752-759`).
   - No event reaches the instance: the slot's new manager stays READY and x's events were detached.
   - Only a swap to a different provider ends it.

**Files written:**
- `confirmation/MC-2/investigation.md`: the investigation notes.
- `confirmation/MC-2/confirmation.md`: this verdict.
- `confirmation/MC-2/issue.json`: `specular findings … validate` reports `"valid": true`.
- The repro spec, runner and both logs under `repro/`.
