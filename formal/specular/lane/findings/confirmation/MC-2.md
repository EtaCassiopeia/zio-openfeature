# MC-2

Status: REPRODUCED
Run: zof-lane-1

MC-2 is **REPRODUCED** at Level 0, using only the public API. A `CachingProvider` or `CircuitBreakerProvider` that is installed again after the SDK shut it down silently drops every event from its delegate. The status stays `Ready` while the delegate reports ERROR, and the delegate is never shut down again.

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:191

Status REPRODUCED · Severity High · Test `repro/test_bugMC-2_wrapper_swapback_drops_events.scala`, run by `repro/test_bugMC-2_wrapper_swapback_drops_events.sh` · Counterexample `spec/output/MC_hunt_s3_extras_reinit_bfs1.out` (`NoDropWhileBound`)

## Description
Both wrappers' `shutdown()` runs once per instance, guarded by `shutdownRan` (`CachingProvider.scala:203-215`, `CircuitBreakerProvider.scala:237-248`). That run:
- closes the wrapper's `OrderedEmitter` lane for good;
- calls `EventProvider.shutdown()`, which stops the wrapper's SDK emitter. In SDK 1.23.0 that executor is `private final` and never re-created (I checked the bytecode with `javap`).

`initialize()` (`CachingProvider.scala:191-199`, `CircuitBreakerProvider.scala:216-233`) re-attaches the delegate. It neither refuses the call nor reopens the lane or the emitter, and `OrderedEmitter.enqueue` does nothing once the lane is closed (`OrderedEmitter.scala:45-49`, `:72-81`).

The core accepts installing a replaced provider instance again, and `ManagedProvider` starts a fresh cycle for it (`ManagedProvider.scala:28-31`, `:396-403`). So once a wrapper is installed again:
- every delegate event is dropped;
- `providerStatus` stays `Ready` while the delegate reports ERROR;
- `onProviderError` and `on(ConfigurationChanged)` handlers never run;
- a breaker rejects every evaluation while the status reads `Ready`;
- the wrapper's next `shutdown()` does nothing, so the delegate, now initialized twice, is shut down only once.

## Trigger scenario
1. `FeatureFlags.fromProvider(cache)`, with `cache = CachingProvider(x)` and x a delegate that can restart. x reports ERROR, then READY, and the status follows both (counterexample state 1).
2. `FeatureFlagsAdmin.setProvider(b)`. The SDK runs its queued shutdown of the cache: the lane closes, the emitter stops, x is detached and shut down (states 2–11).
3. `setProvider(cache)` again. The library accepts this swap back once that shutdown has run, re-attaches and re-initializes x, and the status is `Ready` (states 12–18).
4. x reports ERROR. It reaches `cache.onDelegateEvent`, then the closed lane drops it (states 19–20).
5. `setProvider(c)`. `cache.shutdown()` does nothing, so x is shut down once after two initializations.

The same happens when a new `FeatureFlags` instance is built on the same wrapper after the first instance closed (reproduced below), and with `CircuitBreakerProvider`.

## Developer intent
- **Re-installing is treated as supported by the core:**
  - `ManagedProvider.scala:28-31`: a provider registered again "initializes and shuts down afresh".
  - `docs/providers.md:348-366`: "Call it again once the shutdown has run".
  - `ProviderHotSwapSpec.scala:1238-1269` and `:2027-2049` test that a re-installed provider serves again and its events still flow.
- **Only `DeferredProvider` is documented as not restartable** (`docs/extras.md:232`), and it refuses loudly with `FatalError` (`DeferredProvider.scala:85`, `:96-97`). These two wrappers accept the call and fail silently.
- **`shutdownRan` was added to stop a double shutdown, not to make the wrappers single-use.** PR #517: "a wrapper closed by both its scope and the SDK does not shut its delegate down twice."
- **The developers know about the one-shot behavior and call it by design, but nobody filed it:**
  - #997 triage F6: "arguably a usability trap … documented ("install a new instance") … Noting it, not filing it."
  - #1003 and `docs/development.md:159` keep caches and breakers out of the swap-back simulation.
  - PR #958 (merged 2026-11-18) fixed the same mechanism in `LongAwareMultiProvider` and left these wrappers out: "one-shot by design".
- The "install a new instance" sentence (`docs/providers.md:307-308`) is about re-installing the provider the slot already holds, not about a swap back.
- **Novelty search:** I searched issues and PRs, open and closed, including recent merges, and checked #1096–#1102, #1106–#1111, #1084, #450 and #941/#958. None reports this defect. The #997 note and PR #958 remark are awareness, not filed reports, which is why Novelty is NEW.

## Reproduction result
PASS at Level 0, on `ed72250` with main sources unmodified, JDK 21.0.5 and SDK 1.23.0. The only non-public reads are `laneRunning` and `currentGeneration`, used read-only to show where the event is dropped.

Command: the `.sh` runner, which calls `timeout 45m sbt -batch … "extras/testOnly zio.openfeature.extras.ReproMC2WrapperSwapBackSpec"`. Run 1 (6/6 passed, `repro/MC-2.run1.log`) and run 2 (8/8 passed, `repro/MC-2.run2.log`) agree. The run-2 excerpt with the bug lines:
```
[MC-2] ---- control: new CachingProvider instance on swap back ----
[MC-2] cycle 2: delegate ERROR reached status Error after 3 ms; status then: Error
[MC-2] onProviderError handler runs (cycle 1 + cycle 2): 2
[MC-2] cycle 2: delegate CONFIGURATION_CHANGED reached an on(ConfigurationChanged) handler after 3 ms; cache epoch bumped by it (event reached the wrapper): true
[MC-2] delegate initialize() calls: 2; delegate shutdown() calls after the swap off the swapped-back stack: 2
[MC-2] ---- BUG: same CachingProvider instance swapped back ----
[MC-2] cycle 1: delegate ERROR reached status Error after 3 ms; READY reached status Ready after 3 ms
[MC-2] swap back accepted: Right(()); status after swap back: Ready
[MC-2] cycle 2: delegate ERROR reached status Error after NOT DELIVERED within 5000 ms; status then: Ready
[MC-2] onProviderError handler runs (cycle 1 + cycle 2): 1
[MC-2] wrapper lane running after the cycle-2 ERROR: false
[MC-2] cycle 2: delegate CONFIGURATION_CHANGED reached an on(ConfigurationChanged) handler after NOT DELIVERED within 5000 ms; cache epoch bumped by it (event reached the wrapper): true
[MC-2] delegate initialize() calls: 2; delegate shutdown() calls after the swap off the swapped-back stack: 1
[MC-2] ---- BUG: same CircuitBreakerProvider instance swapped back ----
[MC-2] cycle 2: delegate ERROR reached status Error after NOT DELIVERED within 5000 ms; status then: Ready
[MC-2] evaluation of 'flag' after the cycle-2 ERROR: Left(ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 5002ms due to delegate reported unhealthy state, resets after 30000ms))
[MC-2] delegate initialize() calls: 2; delegate shutdown() calls after the swap off the swapped-back stack: 1
[MC-2] ---- BUG: same CachingProvider(TestFeatureProvider) swapped back ----
[MC-2] cycle 2: delegate ERROR reached status Error after NOT DELIVERED within 5000 ms; status then: Ready
[MC-2] ---- control: rebuild on the same bare delegate ----
[MC-2] rebuild: status of the second instance: Ready; delegate ERROR reached status Error after 0 ms; status then: Error
[MC-2] rebuild: delegate initialize() calls: 2; shutdown() calls after both instances closed: 2
[MC-2] ---- BUG: rebuild on the same CachingProvider instance ----
[MC-2] rebuild: status of the second instance: Ready; delegate ERROR reached status Error after NOT DELIVERED within 5000 ms; status then: Ready
[MC-2] rebuild: delegate initialize() calls: 2; shutdown() calls after both instances closed: 1
8 tests passed. 0 tests failed. 0 tests ignored.
```
**Expected (the controls):** the ERROR reaches the status within 0–4 ms, the error handler runs twice, the ConfigurationChanged handler runs, and the delegate is shut down twice.

**Observed (same wrapper instance):** nothing is delivered within 5000 ms, the status stays `Ready`, the error handler runs once, and the delegate is shut down once. In that run the cache's invalidation epoch was still bumped and the breaker still tripped, so the event did reach the wrapper and was dropped at its closed lane.

## Recommendation
A shut-down wrapper should either refuse re-initialization or support it; silently accepting it is the bug.

**Recommended (minimal, matches the stated "one-shot by design" and `DeferredProvider`):**
- Check `shutdownRan` at the top of both `CachingProvider.initialize` overloads and of `CircuitBreakerProvider.doInitialize`, before `channel.attach()` and before the delegate is initialized.
- Throw `FatalError` ("… was shut down; build a new instance"). A swap back then fails with `ProviderInitializationFailed` and rolls back, and a rebuild fails its build.
- Document the limit at `docs/extras.md:232` and in the constructors list at `docs/extras.md:27-32`.

**Alternative, if wrapped stacks should be swappable back:** make the wrappers restartable the way the core is.
- Use a new lane per cycle, as `ManagedProvider.startCycle` does.
- Reset `shutdownRan` per cycle.
- Stop calling `super.shutdown()`, as `LongAwareMultiProvider` did in #958.

That alternative reverses #450's tested promise that shutdown stops each wrapper's own emitter (`WrapperEventChannelSpec.scala:106-111`), and it requires widening the swap-back simulation's reusable set.

## Checklist
1. Level 0 or 1 alone triggered it: **yes** (Level 0, public API).
2. Not applicable; no state injection or source patch was used.
3. Real consumers that see a wrong outcome:
   - `FeatureFlags.providerStatus` (`FeatureFlagsLive.scala:292-293`) reports `Ready` while the delegate reports ERROR.
   - `onProviderError` handlers (`FeatureFlagsLive.scala:699`) and `on(ConfigurationChanged)` subscribers never run; the event bridge (`EventBridge.scala:317-320` → `:241`, `:246-260`) is never reached.
   - With the breaker, the status reads `Ready` while every evaluation is rejected.
   - The delegate's second shutdown never happens.
4. **Permanent** for the wrapper instance's lifetime, with no mask:
   - the closed lane never reopens (`OrderedEmitter.scala:72-81`) and `lane` is a `val`;
   - the SDK emitter field is final and already shut down, and `shutdownRan` never resets;
   - the status only moves on SDK events and lifecycle signals, never by polling;
   - the status stayed `Ready` for 5 s against 0–4 ms delivery in the controls.

Other files in the finding folder: `investigation.md`, `confirmation.md` (full write-up with the complete run-2 output) and `issue.json` (passes `specular findings validate`). The spec file is also copied into the worktree as `extras/src/test/scala/zio/openfeature/extras/ReproMC2WrapperSwapBackSpec.scala`, so the runner can re-run it.
