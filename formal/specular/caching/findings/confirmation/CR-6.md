# CR-6

Status: REPRODUCED
Run: zof-caching-1

- **Source**: Code Review
- **Novelty**: NEW
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:219

## Description

`CachingProvider.shutdown()` never shuts its delegate down if the thread running it is interrupted.

- **Cause:** `lane.close()` (:218) and `invalidateAllNow()` (:219) run before the `try` that shuts the delegate down (:220). On an interrupted thread, `invalidateAllNow()` throws `zio.FiberFailure`, so `underlying.shutdown()` is skipped.
- **Why it is permanent:** the wrapper shuts down only once, so a second `shutdown()` does nothing. The SDK catches only `Exception`, so nothing is logged.
- **Who interrupts it:** the SDK. `api.shutdown()` interrupts a provider's `shutdown()` after 3 s, or at once if its own caller is interrupted.
- **Affected:** wrappers from `CachingProvider(p)` and `CachingProvider.make(p)`. `CachingProvider.scoped(p)`, the one the docs' example uses, is not affected.

Otherwise, overlapping the two calls produced only ledger row D-4. I checked all 84 statement orders with four kinds of delegate, plus 200,000 raced rounds.

## Trigger scenario

**1. The application is interrupted (almost every time).**
1. A thread calls `api.setProvider(CachingProvider(p))`.
2. It is interrupted while `p` starts, or later.
3. It calls `api.shutdown()` on its way out, and `p.shutdown()` is never called.

**2. Nobody interrupts anything (rare; needs the overlap with `initialize()`).**
1. `p` emits its first two events while it starts, and `shutdown()` arrives at that moment.
2. The lane's JDK executor is left with a queued task and no thread, so `lane.close()` waits its full 3 s.
3. The SDK's own 3 s limit expires at about the same time, and its interrupt usually hits before the delegate is reached.

Through `FeatureFlags.fromProvider`, only case 2 applies.

## Developer intent

Nothing in the comments, docs or tests accepts a skipped delegate, and several places say the opposite:
- `CachingProvider.scala:213-215`: "the delegate must see only the first" of several `shutdown()` calls.
- `ProviderRegistration.scala:709-712` runs `api.shutdown()` on a daemon fiber so that a pending interrupt cannot "skip `api.shutdown()` altogether."
- `CHANGELOG.md:136-139` (#1127) fixed, as a bug, an interrupt that "left its `shutdown()` uncalled" elsewhere.

**Prior reports:** I found none for this mechanism in 548 issues, 660 pull requests and 13 tracker searches. The nearest are #1141 (a wrapper installed again), #1127 (`fromAcquireAsync`) and #1185 (a lost `Error` in a chain).

## Reproduction result

Reproduced at Level 0. `bash .specular-output/repro/test_bugCR-6_run.sh` runs everything in about 6 minutes; add a part name such as `release` to run one part.

**`release`, case 1.** The delegate should be shut down in every round. The two `CachingProvider` rows ending in 200 show the bug:
```
[CR-6] Level 0, the wrapper alone, shutdown() on an interrupted thread, then once more on another: delegate shutdowns=0; the first threw zio.FiberFailure at CachingProvider.scala:395 <- :394 <- :219
[CR-6] Level 0, Java SDK only: the application is interrupted while p starts and calls api.shutdown()
[CR-6]   bare delegate             200 rounds, initialize() still running in 200, cut off at 3 s: 0, delegate never shut down: 0
[CR-6]   CircuitBreakerProvider(p) 200 rounds, initialize() still running in 200, cut off at 3 s: 0, delegate never shut down: 0
[CR-6]   CachingProvider(p)        200 rounds, initialize() still running in 200, cut off at 3 s: 0, delegate never shut down: 200
[CR-6]   CachingProvider.make(p)   200 rounds, initialize() still running in 200, cut off at 3 s: 0, delegate never shut down: 200
[CR-6]   CachingProvider.scoped(p) 200 rounds, initialize() still running in 200, cut off at 3 s: 0, delegate never shut down: 0
0 tests passed. 3 tests failed. 0 tests ignored.
```

**`natural`, case 2.** Only `api.setProvider(p); api.shutdown()`, with no interrupt. The run before gave 14 and 9; the bare delegate and the breaker gave 0 in 5,000 rounds each.
```
[CR-6] natural: CachingProvider, 60000 rounds: api.shutdown() cut off at 3 s 21 times, the delegate never shut down in 12 of these
```

**`optimizely`, case 1 with this library's own `OptimizelyFeatureProvider`** and a local datafile server. It keeps polling, and its queued impression is lost:
```
[CR-6]   bare delegate             polls in the 3 s after it: 0; after a second shutdown() of the provider: 0; the flag was true, impressions sent: 1 of 1
[CR-6]   CachingProvider(p)        polls in the 3 s after it: 15; after a second shutdown() of the provider: 15; the flag was true, impressions sent: 0 of 1
[CR-6]   impressions sent when the process ended: bare delegate 1, CircuitBreakerProvider(p) 1, CachingProvider(p) 0, CachingProvider.make(p) 0, CachingProvider.scoped(p) 1
```
Impressions are counted by a recorder plugged into the module's internal test seam; the rest is public API.

**`stall`, the library's path** (Level 3, timing only: a debugger holds one thread back). `CachingProvider(p)` lost its delegate in 4 of 4 rounds and `.make` in 3 of 4. I have no run of this path without the debugger.

**`fixed`.** With the repair below, `release`, `stall` and `optimizely` all show 0 delegates left running and every impression sent.

## Recommendation

Move the two steps inside the `try`:
```scala
try {
  lane.close()
  invalidateAllNow()
} finally
  try underlying.shutdown()
  finally super.shutdown()
```

- **Optional:** save the interrupt flag before the cache step and restore it afterwards. `shutdown()` then throws nothing and the delegate still sees the interrupt. I tested this too.
- **Not enough:** `invalidateAll.uninterruptible` alone still loses the delegate.
- **Still open after the fix:** the 3 s wait in case 2, which comes from `OrderedEmitter`.
- **Regression test:** `InitOverlapsShutdownSpec`, uncommitted in the worktree. Its three "left running" tests fail until this is fixed.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0.
2. **Injected state?** None. The Level 3 run only controls timing, on the library's path.
3. **Which real consumer sees a wrong outcome?**
   - The SDK's call at `ProviderRepository.java:311` and the library's at `ManagedProvider.scala:540` never reach the delegate.
   - `OptimizelyFeatureProvider.shutdown()` (`OptimizelyFeatureProvider.scala:251`) is never run, so it keeps polling and loses its queued impression.
4. **Permanent or masked?** Permanent. A second `shutdown()` does nothing. Ending the process stops the polling but does not send the impression.

## Also seen, not findings

- **D-4** showed up again: 41 times in the 200,000 raced rounds.
- **New path to #1141:** if a domain build times out during `initialize()`, a second build on the same provider and domain reports Ready although the delegate's events are lost.
- **#1192** (open) happens as described there.
- **For `formal/lane`:** case 2 drops an event the lane had accepted, which `NoDrop` rules out.
- **Possible overlap with CR-1:** its test file is named `test_bugCR-1_other_interrupted_cleanup.scala`, so it may share this cause. I did not open it.

The full evidence is in `confirmation/CR-6/investigation.md`. `issue.json` is written and passes validation.
