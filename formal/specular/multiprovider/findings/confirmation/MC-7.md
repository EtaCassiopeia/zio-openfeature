# MC-7

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-7: Status changes are re-emitted in any order, which leaves the owner with a wrong status

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:178
- **Reproduction test**: `repro/test_bugMC-7_reordered_status.sh` (source `.scala`, output `.log`), Level 0

## Description

`onChildEvent` changes the chain's status under a lock (:166-177), then re-emits the change after releasing it (:178-181). It uses `EventProvider.emit`, which submits each event as its own task to a cached thread pool. Two re-emissions can therefore reach the owner in reverse, even if the member awaited each event.

The owner's status then contradicts the chain's `getState` until the chain's status changes again.

I rate it Medium, not High. The wrong status lasts, but the two changes must come almost at the same moment, and a wrong status alone doesn't refuse evaluations. The same defect in the wrappers (#700) was also triaged as medium.

## Trigger scenario

1. A chain built with `FeatureFlags.multiProvider(List(member))` is registered with `FeatureFlags.fromProvider`.
2. The member runs `emit(ERROR).await()`. The chain sets its state to `ERROR` and submits task T1. The await returns at that point, before the owner has the event.
3. The member runs `emit(READY).await()`. The chain sets its state to `READY` and submits T2.
4. T2 runs before T1. The owner queues events in arrival order (ManagedProvider.scala:644-659), so its last event is `ERROR`.
5. The chain reports `READY` and the owner reports `Error`. If the member reports `READY` again, the chain drops it as no change (:171).

## Developer intent

**The "best-effort" comment does not cover this.** The comment at :150-151 says "the order between two children's changes is best-effort". Here one member is enough, and the final status contradicts `getState`, not just the order between two members.

The project states the opposite contract in several places:
- **docs/lifecycle.md:153-157** tells authors whose events must arrive in order to "await each emission". It makes no exception for members of a chain.
- **docs/extras.md:22-23** says the wrappers' events "reach the provider status in the order the wrapper sent them". That fails for a breaker inside a chain.
- **EventBridge.scala:101-102** says two emissions "write the slot in either order unless the provider awaits each one (the extras wrappers do)". The chain does not await.
- **#700** (fixed by #709) treated the same mechanism in `CachingProvider` and `CircuitBreakerProvider` as a bug. `WrapperEmissionOrderSpec` pins that fix but does not include a chain.

**Novelty.** I found no issue or PR that reports this. The closest text is the triage note on closed issue #602:

> A child's own `emitterExecutor` is a cached pool, so two events from one child can reach `onChildEvent` out of order […] The aggregation lock serializes application, not emission order

That describes a swap in the member's pool, before the lock, and awaiting each event prevents it. MC-7 is a swap in the chain's own pool, one step later. If you read the note's second sentence as covering the chain too, this would be a known, unfixed limitation. `LongAwareMultiProvider.scala` is unchanged on `main`.

## Reproduction result

**PASS at Level 0**: public API only, real threads, no timing help, no state injection, library unmodified (`eefde76`, 0 uncommitted changes). SDK 1.23.0, JDK 21.0.5.

`bash repro/test_bugMC-7_reordered_status.sh` exited 0 after 45 s:

```
== chain-error-ready
  round 2014: sent PROVIDER_ERROR, then PROVIDER_READY, each awaited; the owner was told of both
    providerStatus = Error, the chain's own getState = READY
    readiness probe = false; awaitReady(1.second) = Error after 1.1 s; handlers added now that were called: onProviderError
    5.0 s later: providerStatus = Error, the chain's own getState = READY
    after the member reported PROVIDER_READY three more times: providerStatus = Error
  RESULT PROVIDER_ERROR then PROVIDER_READY: 86707 rounds, 54 ended with the wrong status, 54 of these stayed wrong
== chain-ready-error
    providerStatus = Ready, the chain's own getState = ERROR
    readiness probe = true; awaitReady(1.second) = Ready after 0.1 s; handlers added now that were called: onProviderReady
  RESULT PROVIDER_READY then PROVIDER_ERROR: 75716 rounds, 58 ended with the wrong status, 58 of these stayed wrong
== breaker-above-chain
    refused 89 evaluations in a row, for 5.0 s; the last one asked: Left(ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 5012ms due to delegate reported unhealthy state, resets after 30000ms))
    the chain itself, asked now: value = true, getState = READY
```

Expected: once the owner has been told of both events, its status is that of the second.

| Scenario | Rounds | Wrong | Stayed wrong |
|:--|--:|--:|--:|
| One member, four event pairs | 303,491 | 183 | 183 |
| Two members (a `STALE`, then b `ERROR`) | 46,382 | 80 | 80 |
| Breaker inside a chain (the documented stack) | 85,141 | 100 | 100 |
| Breaker around a chain | 76,092 | 141 | 141 |
| **Controls without a chain** (provider alone, breaker alone) | 292,460 | **0** | 0 |

- **Deterministic version (Level 1):** the `held` scenario makes the `ERROR` details slow to read, which gives the same wrong status every time. Without a chain, the same setup keeps the order.
- **Counterexample match:** states 18-24 are these steps: apply and emit `STALE`, apply and emit `READY`, deliver `READY`, deliver `STALE`. In the model the member sends `STALE` while still initializing; in the runs it sends it afterwards.
- **Cause check:** I made only the recommended change in a separate copy (`confirmation/MC-7/fixed`). It gave 0 wrong in 272,510 chain rounds.

**Likelihood** (10 processors, share of `ERROR`/`READY` pairs that ended wrong):

| Time between the two events | Wrong |
|:--|--:|
| Back to back, warm JVM | 28 of 40,566 |
| Back to back, first pair in a new JVM | 8 of 150 |
| 10 µs to 1 ms | 0 of 133,610 |
| 10 µs to 1 ms, all processors busy | 1 of 88,224 |

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Was Level 2 or 3 used?** No.
3. **Who observes a wrong outcome?** All of these were run, not argued:
   - `providerStatus` (FeatureFlagsLive.scala:302-303) and the documented readiness probe built on it (examples/docs/src/main/scala-3/snippets/Optimizely.scala:98-101). The probe says "not ready" for a healthy chain and "ready" for one in `ERROR`.
   - `awaitReady` (FeatureFlagsLive.scala:712-730) and the `onProvider*` handlers.
   - A `CircuitBreakerProvider` around the chain (CircuitBreakerProvider.scala:203-206), which refuses every evaluation.
4. **Is it permanent?** It lasts until the chain's status next changes, or a swap or rebuild. It held for the 5 s watched and through three repeated reports, and the code has no reconciliation. The exception is a breaker around the chain, which recovered through its own reset after 30.0 s and 531 refusals.

## Recommendation

Send the chain's re-emissions through one `OrderedEmitter`, as the wrappers do, and enqueue inside the lock that changes `chainState`. A closed lane stays closed, so `shutdown()` must leave a new one for a chain that is initialized again. The patch is `confirmation/MC-7/fix.patch` (one file). With it, the 210 tests I ran from the specs that cover chains and event order pass; I did not run the full suite.

Awaiting inside `onChildEvent` is not enough: it orders one member that awaits, but not two members.

For a regression test, use the deterministic `held` approach. Adding a chain to `WrapperEmissionOrderSpec` would catch this only about one time in nine, at its 200 rounds and the rate measured here.
