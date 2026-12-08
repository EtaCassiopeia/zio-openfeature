# CR-6

Status: REPRODUCED
Run: zof-registry-1

CR-6: confirmed. A failed retry of one domain shuts down a provider another domain is holding for its own retry

- **Source**: Code Review
- **Novelty**: NEW. I searched upstream issues and recent PRs, including #1092 (merged), #1105, #1080, #917, #962, #1026, #1088, #800, #964, #1034, #801 and #630. None covers this; the closest ones involve different mechanisms.
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala:334 (`releaseReplacedFailure`). The decision is made at `FeatureFlagsLive.scala:562-566`, using `ApiInstances.heldByAnother` (`ApiInstances.scala:44-45`).
- **Severity**: Medium. **Status**: REPRODUCED. Part (a) is a real defect; part (b) is not.

## Description

**(a)** A domain `d` fails on provider `X` and is then retried with another provider `Q`. If `Q` fails too, `releaseReplacedFailure` shuts `X` down. It does this through the old failed client's `shutDownFailedBuild` → `shutDownFailedRegistration`.

The only check before the shutdown is `ApiInstances.heldByAnother`. That check asks the live instances (`serves`) whether they use `X`; it never asks the API's slots. Another client may also have built on `X` and failed: a second domain `e`, or the default client. That client is closed, but its slot still holds `X`, left there on purpose so `e` can retry. Because the closed client no longer counts, `X.shutdown()` runs while slot `e` still holds it.

When `e` retries later, `X.initialize()` runs again after that shutdown. A provider that can't restart is then broken for good. The repo's own factory-built `OptimizelyFeatureProvider` is such a provider, and it is the very case the registry names as its reason for leaving failed providers running.

**(b)** No defect. For an unbound named domain, the slot reads fall back to the default slot:
- Every `boundInAnySlot` caller also checks the default slot itself.
- `serves` and `slotHolds` read an unbound slot only before the instance's own bind, or after `api.shutdown()`. There the fallback can only cause a provider to be treated as held, which suppresses a shutdown.

The one path where the fallback changes behaviour ran in test 4 and harmed nothing.

## Trigger scenario

1. Create the registry with `FeatureFlagRegistry.fromProvider(X)` in any init mode except Async. `X`'s backend is down, so `X.initialize()` fails.
2. `getClient("d")` builds on `X`, because `d` has no provider of its own. The build fails, `lastFailed(d) = X`, and slot `d` holds `X` in ERROR.
3. `getClient("e")` (or `defaultClient`) also builds on `X` and fails. `e`'s client is closed, and slot `e` keeps `X` for `e`'s retry.
4. `setProvider("d", Q)`, then `getClient("d")`. `Q` fails too, so `releaseReplacedFailure(d, Q)` runs. `heldByAnother` returns false, and `X.shutdown()` runs.
5. `X`'s backend recovers. `getClient("e")` finds slot `e` still in ERROR and calls `X.initialize()` again. The Optimizely provider throws `IllegalStateException`, on this retry and on every later one.

## Developer intent

- `FeatureFlagRegistry.scala:323-326`: "A failed provider is left running, so that a later `getClient` can initialize it again: a provider that owns its client cannot come back from a shutdown."
- `FeatureFlagRegistry.scala:279-282`: "…only the retry's initialize() holds it then: the SDK shuts it down if that call returns, and the release below runs if the build fails." This is the assumption that breaks: slot `e` holds `X` too.
  - The SDK's `shutDownOld` notices that and leaves `X` running; the control run shows 0 shutdowns.
  - The library's release does not notice it.
- `ApiInstances.scala:39-43`: a closed instance no longer counts because "its slot keeps the registration, which the API's shutdown reaches." That argues the provider can't leak; it doesn't say the provider may be shut down.
- Issues #917 and #1026: "a provider that owns its client (Optimizely) cannot come back from a shutdown"; "a slot that still holds q keeps it for the registry's retry of that domain."
- Tests already in the repo assert this: two `RegistryFaultSpec` cases check `downs == 0` for a failed provider kept for retry.

## Reproduction result

The reproduction uses only the public API, with sequential calls and no timing tricks. The providers are the testkit's `FaultyProvider` and a real `OptimizelyProvider.make(...)` reading a local WireMock datafile endpoint, which returns 503 during the outage and the datafile after it.

- Command: `repro/test_bugCR-6_release_shared_failed_provider.sh`
- Log: `repro/test_bugCR-6_release_shared_failed_provider.log`, at checkout cc27e9c, exit 0. The assertions encode the defect, so a pass means it reproduced.

```
CR-6 [holder = domain e] BUG RUN (Q fails):
    X.shutdown() calls once d's retry returned: 1
    X initialize/shutdown calls, in order: Initialize:threw(X's backend is down), Shutdown:returned, Initialize:returned
CR-6 [holder = domain e] CONTROL (no retry of d):
    X.shutdown() calls once d's retry returned: 0
CR-6 [holder = domain e] CONTROL (Q starts; the SDK decides):
    d retry with Q: Some(Right(()))
    X.shutdown() calls once d's retry returned: 0
CR-6 [holder = default client] BUG RUN (Q fails):
    X.shutdown() calls once d's retry returned: 1
level=WARN ... message="registry build (failed provider replaced by one that failed too): provider shutdown failed" cause="java.lang.RuntimeException: X.shutdown() reached
 at zio.openfeature.internal.ProviderRegistration.boundedProviderShutdown(ProviderRegistration.scala:549)
CR-6 (b) [default client first, d unbound when it builds]:
    X.shutdown() calls once d's retry returned: 0
    holder retry (flag x): Right(true)
CR-6 [OptimizelyFeatureProvider] BUG RUN (d retried with Q, which fails):
    datafile fetches answered 200 after the outage ended: 0
    e retry (lifecycle_flag): Left(ProviderInitializationFailed(Provider initialization failed: OptimizelyFeatureProvider was shut down and its Optimizely client closed; create a new instance via OptimizelyProvider.make) <- IllegalStateException(...))
    e retry 1s later (lifecycle_flag): Left(ProviderInitializationFailed(... was shut down and its Optimizely client closed ...))
CR-6 [OptimizelyFeatureProvider] CONTROL (no retry of d):
    datafile fetches answered 200 after the outage ended: 7
    e retry (lifecycle_flag): Right(lifecycle-on)
5 tests passed. 0 tests failed. 0 tests ignored.
```

- **On main (a566340):** the same 5/5 result (`repro/...main-a566340.log`).
- **Fix check** (`confirmation/CR-6/fix-check.log`): on a copy of main, I made `releaseReplacedFailure` skip a provider that any slot still holds.
  - The existing registry specs stay green: FeatureFlagRegistrySpec plus RegistryInterruptSpec 34/34, and RegistryFaultSpec 12/12.
  - The CR-6 spec's four defect tests now fail ("0 was not equal to 1", "7 was not equal to 0"), and `e` recovers. So this decision is the cause.

## Recommendation

Before releasing the replaced provider, check whether any slot of the API still holds it, as the SDK's own `shutDownOld` does. The check is `ProviderStateAccess.boundIn(api, null, p) || ApiInstances.boundInAnySlot(api, p)`, applied to the provider and its wrapper; `releasePrevious` and `decideFailedSwap` already use it. Skipping the shutdown can't leak the provider:
- the slot keeps it for its own retry;
- the registry's close shuts down the API, which reaches it;
- whichever later build moves that slot off it releases it.

Add the domain-e, default-client and Optimizely cases as regression tests with the assertions inverted. In `formal/registry`, add an invariant that the library never shuts down a provider any slot holds.

## Checklist

1. **Level 0 or 1 alone?** Yes, Level 0: public API, sequential calls, no injected state, no source patch.
2. **Call sequence for Level 2/3:** not applicable.
3. **Real consumer:** the application calling `FeatureFlagRegistry.getClient("e")` (`FeatureFlagRegistry.scala:147-153`) or `defaultClient` (`:155-161`). After the outage ends it gets `ProviderInitializationFailed(IllegalStateException("OptimizelyFeatureProvider was shut down…"))` instead of a working client.
4. **Permanent or masked?** Permanent, not masked. The Optimizely client is closed, no datafile fetches happen after recovery, and the retry a second later fails the same way. Only `setProvider("e", newProvider)` or a new registry recovers. A provider that can restart sees only an extra shutdown and re-initialize.

Files are in `.specular-output/`:
- `confirmation/CR-6/`: `investigation.md`, `verdict.md`, `fix-check.sh` and `.log`, and `issue.json` (validated, `"valid": true`)
- `repro/`: `test_bugCR-6_release_shared_failed_provider.{scala,sh,log}` and `test_bugCR-6_release_shared_failed_provider.main-a566340.log`
