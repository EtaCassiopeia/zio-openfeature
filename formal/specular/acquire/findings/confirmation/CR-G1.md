# CR-G1

Status: REPRODUCED
Run: zof-acquire-1

CR-G1 reproduces. When the real provider's `shutdown()` never returns, the default stack never calls `shutdown()` on the fresh fallback, even though the library initialized it and owns it, so anything its `initialize()` started keeps running after the layer is released. Every other hang in G1 is either bounded or a documented limit. The repro ran 7/7 green, using only the public API with latches and no change to main code. `issue.json` passed `specular findings validate`, and the report is also saved as `confirmation/CR-G1/confirmation.md`.

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:133
- **Severity**: Low (proposed; the finding was filed as Medium)
- **Reproduction test**: `repro/test_bugCR-G1_hang_bounds.scala`, run by `repro/test_bugCR-G1_hang_bounds.sh`; output in `repro/CR-G1.log`. Level 0/1.

## Description
The default compose builds `LongAwareMultiProvider(List(real, freshFallback))` (FeatureFlags.scala:1045-1047).

- **Sequential member shutdown.** The chain's `shutdown()` (LongAwareMultiProvider.scala:126-134) calls `onEveryChild(_.shutdown())` (:133), which shuts the members down one after another on the calling thread (:214-215). It guards against a member that throws, but not against one that never returns.
- **What happens when `real.shutdown()` hangs.** The fresh fallback's `shutdown()` never runs.
  - The code says the fresh fallback is "owned from the moment it exists" (FeatureFlagsFactories.scala:705).
  - Every library caller bounds its wait and then lets go of the stack:
    - `shutDownOwned` gives up after 15 s (FeatureFlagsFactories.scala:575-576, called from :681 and :807).
    - `api.shutdown()` returns after the SDK's own 3 s wait.
    - On one path there is no wait at all.
  - Nothing calls the fallback's `shutdown()` after that.

The rest of G1 holds, and tests A1-A4 confirm it:

| Hang | Outcome |
|:--|:--|
| Blocking `acquire` or `verify` | Abandoned at once; it keeps its provider and `Scope` until the call returns. Documented at FeatureFlags.scala:1095-1098. |
| Asynchronous `acquire` or `verify` | Interrupted within 1 s. |
| Stack `initialize()` | Bounded by `initTimeout`. |
| Library `shutdown()` waits | Bounded: 15 s, and the SDK's 3 s. |
| `compose` | The only unbounded wait in the release, and documented (FeatureFlags.scala:1104; AcquireConfig.scala:15-16). |

## Trigger scenario
Setup: public `FeatureFlags.fromAcquireAsync` with the default compose. The fallback is `ZIO.succeed(new Watching(..))`, whose `initialize()` starts a watcher thread and whose `shutdown()` stops it. The real provider's `shutdown()` never returns, which is the G1 premise.

1. **B1: discard after `initTimeout`.**
   - The real provider's `initialize()` holds its monitor while waiting on a dead backend, and its `shutdown()` is `synchronized`.
   - After 300 ms the swap fails with `ProviderSwapFailed`.
   - `discardOwned` (:681) calls `stack.shutdown()`, which blocks in `real.shutdown()`.
   - After 15 s the library logs a timeout and reports `Failed`. `fb1.shutdown()` is never called.
2. **B2: a member's `initialize()` throws.**
   - The SDK's `MultiProvider.initialize` calls the chain's `shutdown()` itself (LongAwareMultiProvider.scala:120), and that call blocks in `real.shutdown()`.
   - The library's later `stack.shutdown()` returns at once, because the chain is already marked shut down (:127). Nothing is logged.
   - `fb1.shutdown()` is never called.
3. **B3: release after a successful swap.**
   - The real provider is `Live`, and its poller thread holds the monitor.
   - At release, `api.shutdown()` goes through `ManagedProvider.shutdown` (ManagedProvider.scala:247) and blocks in `real.shutdown()`.
   - The release finishes in 3013 ms with nothing logged. `fb1.shutdown()` is never called.

## Developer intent
The code says the shutdown should reach both members:
- AcquireConfig.scala:15: "Its `shutdown()` has to reach both."
- FeatureFlagsFactories.scala:668-669: "a composed stack reaches the real provider and the fresh fallback".
- FeatureFlags.scala:1084-1085: a failed or timed-out initialization means "the composed stack is shut down".
- LongAwareMultiProvider.scala:212: the intent not to starve other members is explicit, but it is implemented only for a member that throws.

The documented exceptions don't cover this case:
- An abandoned call keeps running (ProviderRegistration.scala:628).
- A shutdown of the stack is "best-effort against an init still running" (FeatureFlagsFactories.scala:716-717). The fallback's own `initialize()` had finished, and in B3 no `initialize()` is running at all.
- The blocking `acquire`/`verify` limit and the `compose` limit are about other calls.

The chain shutdown came from #817 and #958, and neither discusses a member that hangs. No test has a member whose `shutdown()` doesn't return.

Prior reports: I searched the tracker's issues and PRs, including merged and closed ones, up to 2026-12-09. The nearest are #1083 (an open planning issue to model the multi-provider) and #561, #813/#817, #875, #913, #941/#958 and #1063/#1068, which cover other mechanisms. The already-filed #1096-#1102 and #1106-#1111 don't cover this one. The persistent-findings lookup returned nothing.

## Reproduction result
Run on JDK 21.0.5 at `15b2e35`. The main-code diff is empty. sbt start-up lines are elided and ANSI colour codes are stripped.
```
[CR-G1] A1 outcome Failed(java.util.concurrent.TimeoutException: Provider construction exceeded PT0.3S) after 404 ms; release 10 ms; resource still open while the constructor is stuck: true; once it returns: List(real.shutdown, resource.closed)
[CR-G1] A2 release 3 ms; when it returned: List(real.shutdown, resource.closed)
[CR-G1] A3 release returned within 3 s while compose blocks: false; state Constructing; onConstructionError calls 0; after compose returns the release returned: true; real shut down: true
[CR-G1] A4 outcome Failed(zio.openfeature.ProviderSwapFailed: Provider swap failed: ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT0.3S)) after 332 ms; release 3 ms; real shutdowns 1; fresh fallback shut down and its watcher stopped: true; trail List(fb0.initialize, real.initialize, fb1.initialize, real.shutdown, fb1.shutdown, fb0.shutdown)
timestamp=2026-12-09T07:50:41.542488Z level=WARN thread=#zio-fiber-125 message="fromAcquireAsync (not in service): provider shutdown exceeded PT15S; not waiting for it" location=zio.openfeature.internal.ProviderRegistration.boundedProviderShutdown file=ProviderRegistration.scala line=646
[CR-G1] B1 outcome Failed(zio.openfeature.ProviderSwapFailed: Provider swap failed: ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT0.3S)) after 15340 ms; release 4 ms; then, with every library wait over: fresh fallback initialize() calls 1, shutdown() calls 0, watcher alive true; real shutdown() entered 1, returned 0; first fallback shutdowns 1
[CR-G1] B1 trail List(fb0.initialize, real.initialize, fb1.initialize, real.shutdown.entered, fb0.shutdown)
[CR-G1] B1 library warnings: List(fromAcquireAsync (not in service): provider shutdown exceeded PT15S; not waiting for it)
[CR-G1] B1 once the real provider's shutdown() returns, the fresh fallback is shut down: true; trail List(fb0.initialize, real.initialize, fb1.initialize, real.shutdown.entered, fb0.shutdown, real.shutdown, fb1.shutdown)
[CR-G1] B2 outcome Failed(zio.openfeature.ProviderSwapFailed: Provider swap failed: ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT0.3S)) after 319 ms; release 3 ms; then, with every library wait over: fresh fallback initialize() calls 1, shutdown() calls 0, watcher alive true; real shutdown() entered 1, returned 0
[CR-G1] B2 trail List(fb0.initialize, real.initialize, fb1.initialize, real.shutdown.entered, fb0.shutdown)
[CR-G1] B2 library warnings: List()
[CR-G1] B2 once the real provider's shutdown() returns, the fresh fallback is shut down: true; trail List(fb0.initialize, real.initialize, fb1.initialize, real.shutdown.entered, fb0.shutdown, real.shutdown, fb1.shutdown)
[CR-G1] B3 outcome Live; served Right(real); first fallback shutdowns at the swap 1; release 3013 ms; then, with every library wait over: fresh fallback initialize() calls 1, shutdown() calls 0, watcher alive true; real shutdown() entered 1, returned 0
[CR-G1] B3 trail List(fb0.initialize, real.initialize, fb1.initialize, fb0.shutdown, real.shutdown.entered)
[CR-G1] B3 library warnings: List()
[CR-G1] B3 once the real provider's shutdown() returns, the fresh fallback is shut down: true; trail List(fb0.initialize, real.initialize, fb1.initialize, fb0.shutdown, real.shutdown.entered, real.shutdown, fb1.shutdown)
7 tests passed. 0 tests failed. 0 tests ignored.
[runner] exit status 0
```
The final step in B1-B3 opens the backend latch, and only then does `fb1.shutdown` appear. So the hung member is the only thing holding back the fallback's shutdown. A4 is the control: when `shutdown()` returns, both members are shut down.

## Recommendation
1. **Start every member's `shutdown()` independently** in `LongAwareMultiProvider.shutdown`, then wait for all of them and collect failures as `onEveryChild` does now. The callers already bound that wait. Reversing the order isn't a fix, because it just starves the real provider instead.
   - A narrower option covers only the acquire path: `constructAndSwitch` also shuts `freshFallback` down with `boundedProviderShutdown`. It needs a once-only guard so a late `real.shutdown()` return doesn't shut the fallback down twice.
2. **Add tests** to AcquireOwnershipSpec with a member whose `shutdown()` never returns, on the discard, init-failure and release paths. B1-B3 can be adapted.
3. **If the sequential order is kept, document it.**
4. **The same loop is in `FeatureFlags.multiProvider`** (FeatureFlags.scala:952-957).

**Severity: Low.**
- It needs both a hung real shutdown and a fallback that holds lifecycle resources.
- At most one fresh fallback leaks per layer build.
- An in-memory fallback loses nothing durable.

## Checklist
1. **Level 0/1 alone? Yes.** Only the public API: `fromAcquireAsync`, the config builders and a real `Scope` close. The providers are plain `EventProvider` subclasses that hang only as G1 assumes. Latches drive the timing. There is no injection and no change to main code.
2. **Level 2/3 sequence:** not applicable.
3. **Which consumer sees the wrong outcome?** The fresh fallback.
   - The stack initialized it (FeatureFlagsFactories.scala:718-719), but its `shutdown()` is never called and its watcher stays alive. B1-B3 each print `shutdown() calls 0, watcher alive true`.
   - The callers that rely on the shutdown reaching it are `discardOwned` (FeatureFlagsFactories.scala:681, in B1 and B2), `ManagedProvider.shutdown` (ManagedProvider.scala:247, in B3) and the owned finalizer (FeatureFlagsFactories.scala:807, the same path but not run in these tests).
4. **Permanent? Yes, under G1.**
   - `owned` is cleared (FeatureFlagsFactories.scala:679, 728 and 806), the stack's owner has already shut it down once, and no `Scope` finalizer covers a fallback built with `ZIO.succeed`.
   - It ends only if `real.shutdown()` returns.
   - No library safeguard masks it.
