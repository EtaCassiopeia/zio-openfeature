# CR-D-33

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-33: `OpenFeatureAPI.shutdown()` cuts the Optimizely provider's close after 3 s, although `closeTimeout` allows up to 4 s for each of its two waits

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: High. Events are lost for good and the loss is visible outside the process, but it is bounded. It needs `closeTimeout` above the 3 s default and more than 3 s of queued sending.
- **Location**: `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyProvider.scala:151` (contract `:151-154`, limit `:176`, validation `:627-631`). The close itself is at `OptimizelyFeatureProvider.scala:264-267`.
- **Reproduction test**: `repro/test_bugCR-D-33_api_shutdown_cuts_close.sh`, with its spec `.scala` and captured output `.log`. Escalation level 0.

## Description

The module accepts a `closeTimeout` of up to 4 s. It documents that shutdown waits that long for queued events, and then again for requests in flight.

`OptimizelyFeatureProvider.shutdown()` runs that close on the calling thread. `OpenFeatureAPI.shutdown()` waits only 3 s and then interrupts that thread. The interrupted close discards the queued batches and aborts the requests in flight.

So a `closeTimeout` above 3 s has no effect on any path that stops through the API. That includes a layer wired like the docs' quick start.

## Trigger scenario

1. A provider with `closeTimeout` 4 s serves an instance that owns its API (the default without a domain), or is registered on an `OpenFeatureAPI` directly.
2. Event batches queue up behind the SDK's two senders. The test queues 22 batches at 300 ms each, about 3.4 s of work.
3. The application stops: it releases the `FeatureFlags` layer or the registry, or calls `FeatureFlagsAdmin.shutdown` or `OpenFeatureAPI.shutdown()`.
4. At 3 s the OpenFeature SDK interrupts the close (`ProviderRepository.java:382`), and the queue is discarded (`AsyncEventHandler.java:210-214`).

No race is involved; the backlog only has to take more than 3 s to send.

## Developer intent

- **The promise:** `docs/optimizely.md:132` says "on shutdown, the wait for the queue and again for in-flight requests; positive, at most 4 s". Line 134 says "Events still queued when `closeTimeout` runs out are dropped."
- **Where 4 s comes from:** issue #453 and PR #520 derive it only from the provider's own 10 s shutdown bound. Neither mentions the SDK's 3 s.
- **The 3 s is known elsewhere:** `FeatureFlagsFactories.scala:697` describes it, but only for `fromAcquireAsync` resources. Nothing says the close is interrupted or that events are lost.
- **Tests:** none sends events and then shuts the API down.
- **Known reports:** I found none of this defect in the project's issues, pull requests or archived findings, nor in the two SDK repositories.

## Reproduction result

**PASS**: the defect was present in 3 of 3 runs on unmodified `f5621196`, JDK 21.

Command: `repro/test_bugCR-D-33_api_shutdown_cuts_close.sh 3`

Each test asserts that no event is lost, as the docs promise. Header, run 3 summary and final line:

```
# 2026-12-30T20:53:28Z  f5621196ce3d0a6a8e4ec08432adf559a6006c52  openjdk version "21.0.5" 2024-10-15 LTS
# changes to the checkout: none
SUMMARY stopped by                                                         closeTimeout  latency  batches received  recounted at the end
SUMMARY provider.shutdown()                                                         4 s   300 ms        22 of 22             22
SUMMARY OptimizelyProvider.scoped, with a domain layer                              4 s   300 ms        22 of 22             22
SUMMARY OpenFeatureAPI.setProvider, replacing it                                    4 s   300 ms        22 of 22             22
SUMMARY provider.shutdown(), slow endpoint                                          4 s  1700 ms         6 of 6               6
SUMMARY OpenFeatureAPI.shutdown()                                                   4 s   300 ms        20 of 22             20
SUMMARY FeatureFlags layer released, wired as in the docs quick start               4 s   300 ms        20 of 22             20
SUMMARY OptimizelyProvider.scoped, with a layer that owns the API                   4 s   300 ms        20 of 22             20
SUMMARY FeatureFlagsAdmin.shutdown                                                  4 s   300 ms        20 of 22             20
SUMMARY FeatureFlagRegistry released                                                4 s   300 ms        20 of 22             20
SUMMARY OpenFeatureAPI.shutdown(), slow endpoint                                    4 s  1700 ms         4 of 6               4
SUMMARY FeatureFlags layer released, as in the docs, slow endpoint                  4 s  1700 ms         4 of 6               4
SUMMARY provider.shutdown() on a thread interrupted after 3 s                       4 s   300 ms        20 of 22             20
SUMMARY provider.shutdown(), default closeTimeout                                   3 s   300 ms        20 of 22             20
SUMMARY OpenFeatureAPI.shutdown(), default closeTimeout                             3 s   300 ms        20 of 22             20
6 tests passed. 7 tests failed. 0 tests ignored.
# the defect was present in 3 of 3 runs
```

The path wired like the quick start, run 1:

```
15:53:58.250 [openfeature-provider-thread-2] INFO AsyncEventHandler - event handler shutting down. Attempting to dispatch previously submitted events
15:54:01.260 [zio-default-blocking-1] WARN ProviderRepository - Task executor did not terminate before the timeout period had elapsed
15:54:01.261 [openfeature-provider-thread-2] INFO AsyncEventHandler - event handler shutdown complete
15:54:01.261 [optimizely-event-dispatcher-thread-1] ERROR AsyncEventHandler - event dispatch failed
java.net.SocketException: Socket closed
15:54:01.261 [optimizely-event-dispatcher-thread-2] ERROR AsyncEventHandler - event dispatch failed
java.net.SocketException: Socket closed
OBSERVED FeatureFlags layer released, wired as in the docs quick start [closeTimeout 4 s, 22 batches, 300 ms each]: endpoint received 20 of 22 batches, 20 conversions lost (user-0201 to user-0220); requests answered 18, aborted 2, never sent 2; stopped in 3021 ms; event handler closed in 3011 ms on openfeature-provider-thread-2, interrupted=true
```

- **What shows the bug:** the seven rows that stop through the API with `closeTimeout` 4 s, plus `interrupted=true` and `never sent 2` in the `OBSERVED` line.
- **Expected:** all batches arrive, as in the four control rows. The same backlog closes in about 3.4 s when nothing interrupts it, which is inside the 4 s.
- **Cause:** interrupting a plain `provider.shutdown()` after 3 s, without the OpenFeature SDK involved, loses the same batches.
- **Quiet loss:** on these paths no log line says events were dropped.
- **Fix control:** in a separate clone I let the close finish despite the interrupt. All seven API paths then delivered everything (`confirmation/CR-D-33/fix-control.patch` and `.log`).

**Limits**
- With the default 3 s, the same queued batches are lost either way, as documented. The only difference is that the API path aborts the two requests in flight.
- Aborted requests had already reached the endpoint, so I did not count them as lost. Whether Optimizely's own endpoint counts them is untested.
- Events went to a loopback WireMock through the module's test seam, using the SDK's real `AsyncEventHandler` with the same `closeTimeout`.

**Checklist**
1. Did Level 0 or 1 alone trigger it? **Yes**, Level 0: public API calls and an endpoint with ordinary latency.
2. Level 2/3 call sequence: not applicable; no state was injected and no code patched.
3. Who observes the wrong outcome? The event endpoint never receives 2 of 22 batches. The in-repo caller is the layer's scope close, `core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:88`, through `ProviderRegistration.scala:729-737`. It completes normally, as if the events had been flushed.
4. Permanent or masked? **Permanent.** The recount at the end of each run is unchanged, nothing resends the events, and the second `shutdown()` that `scoped` makes finds the queue already gone.

## Recommendation

1. **Let the close run to its own bound.** Run `optimizely.close()` and the owned resources on a separate thread, wait through interrupts, then restore the interrupt flag. This is what the fix control tested.
2. **Make the owning teardowns wait for it.** Step 1 alone is not enough: in the slow-endpoint control the layer returned after 3017 ms while the close ran until 5133 ms on a daemon thread. An application exiting then would still lose events.
   - The places are `FeatureFlagsFactories.scala:88`, `FeatureFlagsLive.scala:1302` and `FeatureFlagRegistry.scala:114`.
   - `ManagedProvider.awaitShutDownReturned` already does this wait for `fromAcquireAsync`. I have not tested this step.
3. **Document the remaining case.** A direct `OpenFeatureAPI.shutdown()` will still return after 3 s.
4. **Add a spec** that queues events and stops through the API.

A smaller alternative is to cap `closeTimeout` so both waits fit within 3 s and correct the scaladoc and docs. That shortens the flush for applications that shut the provider down directly.

`confirmation/CR-D-33/issue.json` passes `specular findings validate`, and the worktree is unchanged.
