# MC-5

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-5: a chain's second `shutdown()` returns while members are still shutting down

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium (the finding says High). It breaks a documented order on the default `fromAcquireAsync` path, and the loss is permanent and unlogged. But it needs a failed `initialize()`, a slow `shutdown()`, and a timeout or release in that window. The provider was never in service, so it usually has little to flush.
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:129
- **Reproduction test**: `repro/test_bugMC-5_second_shutdown_returns_early.scala`, run by the `.sh` of the same name, output in the `.log`. Level 0 is enough; Level 1 (latches in the test's own back end and members) makes the timing exact.

## Description

`shutdown()` uses a compare-and-set to record that a shutdown has begun, but nothing records that it has ended. A call that loses the compare-and-set returns at once, while the winner is still waiting for the members.

When a member fails to initialize, the SDK makes the first call on the initializing thread, and the library may make the second meanwhile. `fromAcquireAsync` then closes `acquire`'s `Scope` (`FeatureFlagsFactories.scala:765`, `:921`) while the real provider is still using it.

## Trigger scenario

1. An application builds `fromAcquireAsync(acquire, fallback)`. `acquire` opens an HTTP client in its `Scope`.
2. The real provider's `initialize()` throws because its back end answers 503. The SDK calls the chain's `shutdown()`, and the provider starts sending what it still holds.
3. During that, `initTimeout` passes or the application releases the layer.
4. The library's own `shutdown()` call returns at once, and the library closes the client. The provider's remaining requests fail.

## Developer intent

The code breaks its documented contract:
- **Chain:** `docs/providers.md:194-196` says it "returns once every member's `shutdown()` has returned". The comment at `LongAwareMultiProvider.scala:219-223` says a caller "must not close them under a member still shutting down".
- **`acquire`'s `Scope`:** it "closes after the provider's `shutdown()` has returned, waiting up to 15 s" (`FeatureFlags.scala:1117-1118`).
- **The flag:** its comment (`:121-122`) has the owner's call come after the SDK's. The existing double-shutdown test is sequential.
- **Precedent:** #1130 fixed the same consequence from another cause: "A final flush through an HTTP client `acquire` opened fails on the closed client, and nothing retries it."

I searched issues and pull requests in any state, including those merged on 2026-12-27, and the Java SDK's tracker. None reports this mechanism. #1125 mentions the no-op second call only as background; #1124, #1129 and #1130 have other causes. `LongAwareMultiProvider.scala` is unchanged on upstream `main`.

This breaks the `InitFails` assumption in `formal/acquire/README.md:41`. In this window the failing chain has started shutting itself down but has not finished.

## Reproduction result

**PASS, bug triggered.** Command: `bash repro/test_bugMC-5_second_shutdown_returns_early.sh`, on unmodified `eefde76`, JDK 21, public API only. The last three runs all gave the same result:

```
spec exit status 1; contract tests failed: 9 of 9 (passed: 0), control tests passed: 7 of 7
the defect is there
```

Level 0, every setting at its default, layer released during `shutdown()`:

```
      3 ms  real.initialize() throws (HTTP 503)                [pool-207-thread-1]
      3 ms  real.shutdown() begins                             [zio-default-blocking-1/multi-provider-shutdown-real]
      4 ms  back end: batch 1 arrived                          [pool-206-thread-1]
      4 ms  the application releases the layer                 [ZScheduler-Worker-5]
      6 ms  the Scope closes the HTTP client                   [zio-default-blocking-2]
    315 ms  real: batch 2 LOST, java.io.IOException: closed    [zio-default-blocking-1/multi-provider-shutdown-real]
    315 ms  the layer's release has returned                   [zio-default-blocking-2]
    315 ms  real: batch 3 LOST, java.io.IOException: closed    [zio-default-blocking-1/multi-provider-shutdown-real]
    315 ms  real: batch 4 LOST, java.io.IOException: closed    [zio-default-blocking-1/multi-provider-shutdown-real]
    315 ms  real: batch 5 LOST, java.io.IOException: closed    [zio-default-blocking-1/multi-provider-shutdown-real]
    315 ms  real.shutdown() returns                            [zio-default-blocking-1/multi-provider-shutdown-real]
  the back end received List(1) of List(1, 2, 3, 4, 5)
```

Level 0, `initTimeout` of 1 s (batches 1 to 3 omitted):

```
    153 ms  real.shutdown() begins                             [zio-default-blocking-2/multi-provider-shutdown-real]
   1086 ms  back end: batch 4 arrived                          [pool-204-thread-1]
   1138 ms  the Scope closes the HTTP client                   [zio-default-blocking-3]
   1397 ms  real: batch 5 LOST, java.io.IOException: closed    [zio-default-blocking-2/multi-provider-shutdown-real]
   1397 ms  real.shutdown() returns                            [zio-default-blocking-2/multi-provider-shutdown-real]
```

The bug is the line "the Scope closes the HTTP client" coming before "real.shutdown() returns". Without the chain, the same timeout run delivers all five batches and closes the client afterwards.

| Other path | Result |
|:--|:--|
| Layer released, nothing in the `Scope` | The release returns after 3 ms; the provider's `shutdown()` returns 1.5 s later |
| Blocking `fromProvider(chain)`, API shared by domain | The build fails at `initTimeout`; batches 2 and 3 are lost |
| Blocking `fromProvider(chain)`, its own API | Hidden if the chain is down within 3 s after `initTimeout`, because `api.shutdown()` waits that long; a longer shutdown loses its requests |

**Match with the counterexamples:** both violate the same property at the same line.
- **Cited trace (state 24, the failing chain's own call is absorbed):** in 200 races, the SDK's call returned early in 199 or 200 of them. The test cannot see whether the SDK had already collected the failure (state 14) when the owner called; those steps are on separate threads and independent.
- **`OwnerWaitsForMembers` and D-6 (the owner's call is absorbed):** this is what happens in every library-level run above.

**Root cause check:** in a scratch clone I made the losing call wait. All 16 tests then passed, as did the existing core (1684) and testkit (582) suites.

## Recommendation

- **Fix:** make the losing call wait for the winner, through interrupts, on a latch created per initialization. The tested patch is `confirmation/MC-5/fix-check.patch`. The library's own calls are already bounded at 15 s.
- **Check first:** with this fix, a member whose `shutdown()` calls the chain's `shutdown()` would wait for itself. Today that call returns.
- **Tests:** add an overlapping-call test to `LongAwareMultiProviderSpec`, and a failed-`initialize()` test with a slow `shutdown()` to `AcquireOwnershipSpec`, for both the timeout and the release.
- **Model:** let `formal/acquire` take a timeout or a release while a failing chain is still shutting down.

## Checklist

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0 did, with default settings and no latches.
2. **Injected state?** None; Levels 2 and 3 were not used.
3. **Who observes the wrong outcome?** `fromAcquireAsync` closes the `Scope` too early at `FeatureFlagsFactories.scala:765` and `:921`. The real provider's requests then fail with `IOException: closed`, and its back end never gets them. A blocking `fromProvider` build has the same problem. I did not run the async-init watchdog or the registry.
4. **Permanent or masked?** Permanent: the client stays closed and nothing resends. `awaitSwitchShutDown` does not cover the composed stack. The only mask is the 3 s one in the table, and it never applies to `fromAcquireAsync`.
