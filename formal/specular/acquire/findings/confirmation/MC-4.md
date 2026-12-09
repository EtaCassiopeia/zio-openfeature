# MC-4

Status: REPRODUCED
Run: zof-acquire-1

I confirmed MC-4 at Level 0, using only the public API: on an instance that owns its API, the layer release closes `acquire`'s Scope about 3 s in, while a slower provider `shutdown()` is still running. It happened on every bug path in all 4 runs, and a control shutdown of under 3 s closed in the right order every time.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:808

## Description
After the switch, `owned` is cleared (`FeatureFlagsFactories.scala:728`), so the release relies on the API's shutdown to shut the serving stack down.
- `scopeFinalizer` calls `boundedApiShutdown` (`:80-81`, `ProviderRegistration.scala:616-624`), which returns as soon as `api.shutdown()` returns.
- In SDK 1.23.0 (I checked the bytecode with `javap`), `ProviderRepository.completeShutdown` submits each provider's `shutdown()` to its executor. It then waits `awaitTermination(3, SECONDS)`, calls `shutdownNow()` and returns, finished or not.
- The acquisition finalizer (`:805-811`) then closes `acquire`'s Scope straight away (`:808`).

A provider whose `shutdown()` takes more than 3 s has its resources closed under it. That breaks the promise in `FeatureFlags.scala:1088-1094` and `1106-1109`, `docs/providers.md:218`, and formal/acquire's `ShutDownBeforeResources`. The library allows 15 s (`DefaultShutdownTimeout`) for a provider it shuts down itself. `ManagedProvider.awaitShutDownReturned` exists, but nothing on this path calls it.

## Trigger scenario
1. Build an owning `FeatureFlags.fromAcquireAsync(acquire, fallback, config)` layer: `withIsolatedApi`, or the default config on the global API.
2. `acquire` opens an HTTP-client-like resource in its Scope, as the scaladoc suggests.
3. The provider's `shutdown()` waits about 5 s for its in-flight batch with `CompletableFuture.join()`, which ignores interrupts. It then posts its final batch through the client.
4. Wait for `Live`, then release the layer. The release goes on at about 3 s and the Scope closes. At about 5 s the provider's flush fails on the closed client.

The two other triggers named in the finding behave the same way:
- **G6:** `FeatureFlagsAdmin.shutdown`, then the release.
- **D-6:** a user `setProvider` after `Live`, then the release. Here `setProvider` returned after 14 ms while the old stack's `shutdown()` had only just started.

## Developer intent
- The scaladoc, `docs/providers.md:218` and the comment at `:799-802` (from b582686, the fix for #813) all say the Scope "closes after the provider's `shutdown()`".
- `formal/acquire/README.md` states the ownership rule. `AcquireOwnershipSpec.scala:139-152` pins it, but only with a `shutdown()` that returns at once.
- The developers know the SDK only waits 3 s (`OrphanedProviders.SdkShutDownWait`, #890/#931). They guard re-installing a provider against it, but not this Scope.
- Nothing documents this as an accepted bounded-wait trade-off, and the 5 s shutdown in the test is well inside the library's own 15 s bound.
- I searched the upstream issues and PRs, open and closed, through #1117 (merged 2026-12-09). Nothing reports this mechanism; #813, #1096–#1098, #1102 and #1106–#1108 are different.

## Reproduction result
**PASS (bug triggered), Level 0.** Unmodified library at `15b2e35`, real SDK 1.23.0, JDK 21.0.5, no probes, failpoints or source patches.

Command: `bash .specular-output/repro/test_bugMC-4_api_wait_scope.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.BugMC4ApiWaitScopeSpec"`. Output from `repro/MC-4.log`:
```
==== MC-4 / layer release, owning isolated API, shutdown() drains 5 s
  AcquireState before release : Live
  string("any-flag") served by: real
  layer release (scope.close) took: 3024 ms
  resource closed at index 2, real.shutdown() returned at index 5 -> closed under the running shutdown(): true
  final batch: FAILED: POST final batch: client is closed
    +    0 ms  layer release: scope.close begins
    +    6 ms  real.shutdown() entered  (thread openfeature-provider-thread-2)
    + 3022 ms  resource.closed  (acquire's Scope finalizer: client.close())
    + 3025 ms  layer release: scope.close returned
    + 5017 ms  real.shutdown() flushed its final batch -> FAILED: POST final batch: client is closed  [the SDK interrupted this thread meanwhile]
    + 5017 ms  real.shutdown() returned
  + BUG (counterexample path): ...
  [CONTROL, 1 s drain] + 1011 ms real.shutdown() returned / + 1014 ms resource.closed -> 202 Accepted
  [G6] + 3018 ms ff.shutdown returned / + 3027 ms resource.closed / + 5014 ms flush FAILED
  [setProvider] + 14 ms setProvider returned / + 3028 ms resource.closed / + 8016 ms flush FAILED
  [default config, global API] + 3013 ms resource.closed / + 5003 ms flush FAILED
5 tests passed. 0 tests failed. 0 tests ignored.
```
- **The defect:** `resource.closed` at +3022 ms comes before `real.shutdown() returned` at +5017 ms. The release took 3024 ms, the SDK's wait rather than the library's 15 s.
- **Expected behaviour:** the control run, where `shutdown()` returns first and the final batch is accepted.
- **Determinism:** I ran `repro/test_bugMC-4_repeat.sh 3` three more times (`repro/MC-4.repeat.log`) and got the same result each time.
- **Match with the counterexample:** the run follows its steps 5→10, ending in `usedClosed`, which is what `ShutDownBeforeResources` forbids. The code path is the one the finding names.

## Recommendation
1. Before `candidate.close` in the acquisition finalizer, wait for the switch's own shutdown with `switch.awaitShutDownReturned(DefaultShutdownTimeout)`. Keep the switch in a `Ref`, because the finalizer is registered before the switch exists.
2. Log a warning if that wait runs out.
3. This returns at once when no shutdown is running, so an instance that shares its API is unaffected. It covers the release, G6 and `setProvider` triggers, because all three go through the switch's `lastEnded` signal.
4. Optionally, shut the stack down directly if the SDK never reached the switch.
5. Add the slow-shutdown case of the existing `AcquireOwnershipSpec` test as a regression test, and port `MCApiShutdownElapsed` into `formal/acquire`.

## Checklist
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0. Public factory, a normal layer release, `FeatureFlagsAdmin.shutdown` and `setProvider` only. The slow `shutdown()` is the provider's own behaviour, not timing help added to the library.
2. **State injection or source patch used?** No, so there is no injected state to justify.
3. **Which consumer sees the wrong outcome?** The provider's own `shutdown()`, run through `ManagedProvider.scala:247` and then `LongAwareMultiProvider.scala:133`. Its final flush fails ("client is closed") because the Scope was closed at `FeatureFlagsFactories.scala:808`.
4. **Permanent or masked?** Permanent. The Scope's finalizers have run and it cannot reopen, and nothing retries the flush. The SDK's `shutdownNow()` interrupt arrived ("the SDK interrupted this thread") and did not stop the `shutdown()`. Nothing else masks it.

`issue.json` passed `specular findings validate` (`"valid": true`). The worktree is clean again; the runner removes the spec it copied in.

Files are in `.specular-output/`:
- `confirmation/MC-4/confirmation.md`
- `confirmation/MC-4/investigation.md`
- `confirmation/MC-4/issue.json`
- `repro/test_bugMC-4_api_wait_scope.scala`
- `repro/test_bugMC-4_api_wait_scope.sh`
- `repro/test_bugMC-4_repeat.sh`
- `repro/MC-4.log`
- `repro/MC-4.repeat.log`
