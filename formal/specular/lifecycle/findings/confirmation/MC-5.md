# MC-5

Status: REPRODUCED
Run: zof-lifecycle-1

MC-5 is reproduced: when two instances share one OpenFeature API, instance A can serve a provider that has already been shut down while it keeps reporting `Ready`. Plain public-API calls trigger it occasionally (5 of 500 runs), a provider whose `getMetadata()` takes 1 ms triggers it every time, and holding the SDK thread makes it deterministic.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:525

The counterexamples are `spec/output/hunt_siblings_bfs1.out` (BoundNotShutDown) and `hunt_siblings_cont1.out` (ServedNotShutDown), with config `spec/MC_hunt_siblings.cfg` and ledger entry D-3. Source is at `a566340`. The behaviour of OpenFeature Java SDK 1.23.0 is treated as given environment, not reported.

## Description
When instance B swaps its slot off provider `x`, the SDK queues a shutdown of `x`'s old state manager on its executor thread. That thread first stores READY for B's new provider, then calls that provider's `getMetadata()` for a log line, then runs `afterInit`, and only then runs `shutDownOld`. `shutDownOld` matches state managers by identity, so it shuts `x` down even if `x` has since been bound again under a new manager.

The library is meant to refuse any binding that would meet this queued shutdown. For a provider no slot holds, `unheldWithShutdownQueued` (`ProviderRegistration.scala:480-494`) refuses in only two cases, and both end too early:
- **B's swap claim exists.** The claim is released when B's swap returns (`FeatureFlagsLive.scala:774, 784`).
- **`queuesShutdownOf` says a shutdown is queued** (`FeatureFlagsLive.scala:523-528`). It tests `holder.initializing`, which turns false as soon as the wrapper completes the init outcome (`ManagedProvider.scala:319`). That is before READY is stored and before `shutDownOld` runs.

B's swap returns once READY is written. From then until the SDK thread reaches `shutDownOld`, none of the guards refuses a binding of `x`:
- `unheldWithShutdownQueued` passes, both in `runSwap` (`FeatureFlagsLive.scala:777`) and under the API lock (`ProviderRegistration.scala:469-470`).
- `refuseReclaim` (`ProviderRegistration.scala:524-526`) uses the same test, so it passes too.
- `Admit` only looks at the swapping instance's own record (`LifecycleState.scala:361-368`).

So instance A's `setProvider(x)` binds `x` under a new manager and initializes it. Then the late `shutDownOld` calls `x.shutdown()`. Because A's `initialize()` did not start a new wrapper cycle, the shutdown reaches the delegate A is now serving and detaches its events (`ManagedProvider.scala:256`).

The library already has the right test: `Registration.released(previous)` (`ProviderRegistration.scala:192-193`) checks that the SDK's shutdown of the previous provider has finished. `Admit` uses it, but only for the instance's own record, which was the per-instance fix in #728.

There is a second symptom from the same window. If the late shutdown lands before A's `initialize()` of `x` has started, A's swap fails with `GeneralError: 'x' was shut down before its initialize() started` instead of the retryable `ShutdownQueued`.

The closest prior report is #1014 / PR #1030. It closed this window only while B's swap is still running, and documented one leftover case: a user-registered provider swapped off two slots in quick succession can be shut down twice. Nothing in issues or PRs (searched through #1095, 2026-12-07) reports a swap *to* the provider after B's swap returned. `specular findings lookup` found no prior record.

## Trigger scenario
This matches `hunt_siblings_cont1.out` states 1-8.

1. Instances A and B share one `OpenFeatureAPI`. This can be two `FeatureFlagRegistry` domains, or two domain-scoped `FeatureFlags.fromProvider` layers on the process-global API. B serves `x` (wrapped by the library); A serves `a0`.
2. B calls `setProvider(b1)`. The SDK queues `initialize(b1)` → READY → `afterInit` → `shutDownOld(M_x)` on its executor thread T.
3. `b1.initialize()` returns, so B's registration is no longer `initializing`. T stores READY.
4. B's swap succeeds and releases its claim on `x`. B's `setProvider` returns.
5. A calls `setProvider(x)`, as the docs advise ("Retry once that swap ends"). Every guard passes, `x` is bound under a new manager `M'_x`, and A reports Ready.
6. T runs `shutDownOld(M_x)`, which calls `x.shutdown()` while A serves `x`.

## Developer intent
- `FeatureFlagsAdmin.scala:91-96` covers "a swap to a provider another swap is moving off that no slot holds… **Retry once that swap ends.**"
- `docs/providers.md:112-122` says that swap is refused because the queued shutdown would close the provider "while it serves", and tells users to "retry once the other swap … has ended".
- `ProviderRegistration.scala:58-64` (`ShutdownQueued`) and the comment at `FeatureFlagsLive.scala:870` ("a swap to that provider waits") say the same.
- `formal/registry/README.md:138-165` states the library refuses every binding that would meet the queued shutdown.
- `formal/lifecycle/README.md:76` records the per-instance version of this window as a fixed bug (#728).

The intent is clear: a provider must never be bound where the queued shutdown will close it while it serves, and a retry after the other swap ends must be safe.

## Reproduction result
**Command:** `bash .specular-output/repro/test_bugMC-5_sibling_queued_shutdown.sh`. It copies `repro/test_bugMC-5_sibling_queued_shutdown.scala` into the worktree, which is at `a566340` with no main-code changes. It then runs `sbt "core/testOnly repro.MC5SiblingQueuedShutdownSpec"` on JDK 21.0.5, using only the public API. Exit status 0; the full log is `repro/MC-5.log`.

**Levels:**
- **Level 0:** public API only, no timing help.
- **Level 1a:** `b1.getMetadata()` takes 1, 10 or 100 ms.
- **Level 1b:** `b1.getMetadata()` waits on a latch when the SDK calls it from `setState`, after READY is stored. This only holds the SDK's own thread at a call it already makes.

Below is the output with sbt noise removed. The Level 1b registry runs 2 and 3 are left out because they print the same lines as run 1, with `x-r2` and `x-r3`.
```
timestamp=2026-12-08T07:20:58.414196Z level=WARN thread=#zio-fiber-11 message="Flag 'flag' fell back to its default false (General: x-326 is shut down)"
  [… same WARN for x-333, x-334, x-335, x-337 …]
[MC-5] Level 0 (no timing help): 500 runs -> (A's swap failed: ProviderInitializationFailed(GeneralError: 'x' was shut down before its initialize() started),2), (HARM: A Ready on a shut-down x (initialize>initialize>shutdown; shutdown by (SDK ProviderRepository.shutdownProvider task=true)),5), (safe: x shut down, then initialized again by A (initialize>shutdown>initialize),493)
[MC-5] Level 1a (b1.getMetadata() sleeps 100 ms): 20 runs -> (HARM: A Ready on a shut-down x (initialize>initialize>shutdown; shutdown by (SDK ProviderRepository.shutdownProvider task=true)),20)
[MC-5] Level 1a (b1.getMetadata() sleeps 10 ms): 50 runs -> (HARM: … ,50)
[MC-5] Level 1a (b1.getMetadata() sleeps 1 ms): 50 runs -> (HARM: A Ready on a shut-down x (initialize>initialize>shutdown; shutdown by (SDK ProviderRepository.shutdownProvider task=true)),50)
[MC-5] Control 1: b1's initialize() entered=true; A's swap a0->x while B's swap is in flight failed: ProviderInitializationFailed(ShutdownQueued: 'x-c1' cannot be installed while another registration is replacing it and no slot holds it: …; retry once it ends); B's swap succeeded; x lifecycle=initialize>shutdown (shut down=true); A status=Ready
[MC-5] Control 2: B's swap x->b1 succeeded; x shut down by the SDK first=true; then A's swap a0->x succeeded; x lifecycle=initialize>shutdown>initialize; x open=true; A status=Ready; A boolean(flag)=Right(true)
[MC-5] Level 1b registry run 1: B's swap x->b1 succeeded; SDK thread parked after READY=true; x lifecycle before A's swap=initialize
[MC-5] Level 1b registry run 1: A's swap a0->x succeeded; A status=Ready; A boolean(flag)=Right(true); x lifecycle at that point=initialize>initialize (SDK thread still parked)
[MC-5] Level 1b registry run 1: after the SDK thread resumed: x shut down=true by openfeature-provider-thread-3 (SDK ProviderRepository.shutdownProvider task=true); x lifecycle=initialize>initialize>shutdown
[MC-5] Level 1b registry run 1: 2s later: A status=Ready; A boolean(flag)=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: x-r1 is shut down)); A booleanOrDefault(flag, false)=false; evaluations x answered while shut down=2; B status=Ready
[MC-5] Level 1b global-API: A's swap a0->x succeeded; A status=Ready; A boolean(flag)=Right(true); x lifecycle at that point=initialize>initialize (SDK thread still parked)
[MC-5] Level 1b global-API: after the SDK thread resumed: x shut down=true by openfeature-provider-thread-3 (SDK ProviderRepository.shutdownProvider task=true); x lifecycle=initialize>initialize>shutdown
[MC-5] Level 1b global-API: 2s later: A status=Ready; A boolean(flag)=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: x-gb3ddf732 is shut down)); A booleanOrDefault(flag, false)=false; evaluations x answered while shut down=2; B status=Ready
[MC-5] Level 1b global-API: 2s later, SDK slot 'mc5-a-b3ddf732': provider=x-gb3ddf732 (ManagedProvider), state=READY
8 tests passed. 0 tests failed. 0 tests ignored.
== exit status: 0
```

**What the output shows:**
- **Level 0:** in 5 of 500 runs, `x` was initialized for A, then shut down by the SDK's own `shutdownProvider` task while A stayed Ready. The library's fallback warnings for `x-326`, `x-333`, `x-334`, `x-335` and `x-337` show the same thing. 2 more runs hit the `GeneralError` symptom.
- **Level 1a:** the harm happened in every run.
- **Level 1b:** the harm happened in 4 of 4 runs, and the SDK slot still reads `READY` 2 s later.
- **What should happen instead:** the two controls show it. Swapping while B's swap is still running is refused with a retryable `ShutdownQueued` (Control 1). Swapping after the SDK's shutdown has run gives a live `x` (Control 2).
- **Earlier runs:** Level 0 hit 0 of 200 in the first run (its log was overwritten) and 7 of 200 in the second (`repro/MC-5.run2.log`).

## Recommendation
1. **Fix the test.** In `queuesShutdownOf` (`FeatureFlagsLive.scala:525`), use `!holder.released(previous)` instead of `holder.initializing` for a wrapped `previous`. That is the same test `Admit` applies at `LifecycleState.scala:362-365`. `ApiInstances.shutdownQueued` feeds `runSwap`, `refuseSwappedOff` and `refuseReclaim`, so this one change covers all three. A swap in the window would then get the retryable `ShutdownQueued`, or the code could wait for the shutdown with a bound, as `AwaitSdkShutDown` does.
   - An alternative is to keep B's claim (`FeatureFlagsLive.scala:774, 784`) until the SDK has finished shutting down `off`.
2. **Handle user-registered providers.** For providers the library does not wrap (`FeatureFlagsLive.scala:527`), there is no signal to wait on. Either keep the protection for a bounded time, or correct `FeatureFlagsAdmin.scala:91-96` and `docs/providers.md:112-126`, which currently promise that retrying is safe.
3. **Keep stale entries from piling up.** Continue pruning released entries (`LifecycleState.scala:362`). Make sure an API that is torn down before `shutDownOld` runs cannot leave a provider refused forever.
4. **Add a regression test.** Add the Level 1b scenario to `QueuedShutdownSpec`: refused or waits, then `x` open and `Right(true)`. Also have the formal replay bind before `drainSdk` (`formal/registry/README.md:446-449`), since draining first hides this window.

## Checklist
1. **Did Level 0 or Level 1 alone trigger it?** Yes. Level 0 alone hit it in 5 of 500 runs (7 of 200 in an earlier run). Level 1a hit it in 50 of 50 runs at 1 ms. Level 1b hit it in 4 of 4.
2. **Level 2 or 3 used?** No, so a reachability argument is not needed. Level 1b only holds the SDK's own thread inside a provider call the SDK makes. The Level 0 hits show the same lifecycle and the same SDK caller.
3. **Who sees the wrong outcome?** Application code reading flags through instance A:
   - `providerStatus` (`FeatureFlagsLive.scala:292`) returns Ready.
   - `boolean` (`FeatureFlags.scala:98`) returns `Left(ProviderError(… is shut down))`.
   - `booleanOrDefault` (`FeatureFlags.scala:165`) returns the default, with only a warning from the library's fallback logger.
4. **Is it permanent?** Yes, until the application swaps again. Two seconds later A is still Ready, the SDK slot is still READY and reads still fail. `x`'s events were detached, and no library path rechecks the provider, so nothing masks or repairs it.

The record is in `confirmation/MC-5/issue.json` (`specular findings validate`: valid). It does not cover the follow-on `TearDownOnce` counterexample (`hunt_siblings_cont2.out`), which I did not reproduce separately.

Files are in `.specular-output`:
- `confirmation/MC-5/report.md`
- `confirmation/MC-5/investigation.md`
- `confirmation/MC-5/issue.json`
- `repro/test_bugMC-5_sibling_queued_shutdown.scala`
- `repro/test_bugMC-5_sibling_queued_shutdown.sh`
- `repro/MC-5.log`
