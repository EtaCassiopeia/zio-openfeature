# MC-2

Status: REPRODUCED
Run: zof-optimizely-1

## Description

`initialize()` removes its update handler and moves the lifecycle to `Failed` only through `failInitialize`. Any other exception leaves the lifecycle at `Initialized`. Every later `initialize()` then returns at `:131` without doing anything. The Java SDK treats that as success and reports `READY`, while every evaluation fails with `PROVIDER_NOT_READY`.

The run narrows the finding in three ways:
- **The sync build is not silent.** `fromProvider` with the default `InitMode.Sync` checks the provider's own state (`FeatureFlagsFactories.scala:31-37, 415`) and fails the build. The async build, the registry and the plain SDK have no such check.
- **The interrupt must come from the application's own call.** The library never interrupts a thread inside `initialize()`.
- **The `initWait` overflow is already fixed on `main`** (#1246). The other two triggers still reproduce with `main`'s version of the class.

**Severity:** the finding says High; I suggest Medium. The outage is total and permanent for that provider, but it needs an interrupted warm-up or a closed client, and the default sync build reports it.

## Trigger scenario

1. The first `initialize()` throws something `failInitialize` did not raise:
   - an interrupt during the wait at `:176`, for example `ZIO.attemptBlockingInterrupt(provider.initialize(ctx)).timeout(1.second)`;
   - `isValid` at `:174` on a client its owner has closed;
   - an `initWait` too long for `toMillis`.
2. The same instance is initialized again without a `shutdown()`. Either the registry's `getClient` retries it, or the application passes it to `fromProviderAsync`.
3. The call returns normally and the status becomes `Ready`, even once the datafile service is healthy.

## Developer intent

- **Scaladoc `:38-41`:** a later `initialize()` "cleanly re-attempts … instead of silently no-op'ing and leaving every evaluation `PROVIDER_NOT_READY`".
- **Comment `:110-112`:** a silent no-op "would leave every subsequent evaluation failing with PROVIDER_NOT_READY far from the cause".
- **`docs/providers.md:339-340`:** "The next `getClient` runs the provider's `initialize()` again".
- **Calling `initialize` directly is documented use:** `docs/providers.md:285` says to "initialize inside `acquire` a provider that only answers afterwards".

`OptimizelyLifecycleRaceSpec:78` tests the retry only after a datafile timeout.

## Reproduction result

**PASS at Level 0**, on unmodified f5621196, in 5 of 5 runs. Every trigger has a control that differs only in how the first call fails.

Test: `repro/test_bugMC-2_silent_retry.sh` (with the matching `.scala`). Command: `timeout 60 bash repro/test_bugMC-2_silent_retry.sh`. Full output is in `repro/test_bugMC-2_silent_retry.log`. This excerpt leaves out some scenarios and the library's fallback warnings:

```
=== sdk-interrupt
  2.42s  1st initialize(), by setProviderAndWait: threw InterruptedException(null) from OptimizelyFeatureProvider.scala:176
  2.43s     SDK state=ERROR; lifecycle=Initialized, provider state=NOT_READY, handler id=1
  3.91s  service healthy again: the provider's poller has fetched the datafile 3 times
  3.91s  2nd initialize(), by the registry's retry: returned normally after 1 ms
  3.91s     SDK state=READY; lifecycle=Initialized, provider state=NOT_READY, handler id=1
  3.91s  evaluation through the SDK client: value=false, errorCode=PROVIDER_NOT_READY
  6.99s  over the next 3 s (6 more datafiles fetched): 0 of 12 evaluations served
  7.00s  3rd initialize(): returned normally; lifecycle=Initialized, provider state=NOT_READY, handler id=1
  7.02s  a new provider on the same service: SDK state=READY, value=true, errorCode=null
  7.03s  shutdown(), then initialize(): IllegalStateException(OptimizelyFeatureProvider was shut down and its Optimizely client closed; create a new instance via OptimizelyProvider.make) from OptimizelyFeatureProvider.scala:118

=== async-interrupt
  2.91s  warm-up: gave up after 1 s
  2.91s     initialize() threw InterruptedException(null) from OptimizelyFeatureProvider.scala:176; lifecycle=Initialized, provider state=NOT_READY, handler id=1
  4.15s  service healthy again: the provider's poller has fetched the datafile 3 times
  4.21s  fromProvider, initMode=Async: built; lifecycle=Initialized, provider state=NOT_READY, handler id=1
  4.27s     providerStatus=Ready; boolean -> ProviderNotReady(NotReady), booleanOrDefault -> false
  7.40s     3 s later (6 more datafiles fetched): 0 of 12 evaluations served, providerStatus=Ready

=== registry-closed
  1.46s  for reference, initialize() on a closed client throws IllegalStateException(Connection pool shut down) from OptimizelyFeatureProvider.scala:174
  2.03s  1st getClient: failed with IllegalStateException(Provider entered an error state during initialization)
  2.04s  2nd getClient: returned a client
  2.13s     providerStatus=Ready; boolean -> ProviderNotReady(NotReady), booleanOrDefault -> false
  5.23s  3rd getClient: returned that same client

=== sync-interrupt
  4.12s  fromProvider, initMode=Sync: the build failed with IllegalStateException(Provider in NOT_READY state after initialization)

=== async-control
  2.72s     initialize() threw RuntimeException(Optimizely datafile did not load within PT1S; ...) from OptimizelyFeatureProvider.scala:248; lifecycle=Failed, provider state=ERROR, handler id=-1
  4.24s     providerStatus=Ready; boolean -> true, booleanOrDefault -> true
  7.39s     3 s later (6 more datafiles fetched): 12 of 12 evaluations served, providerStatus=Ready

silent retries: 4 of 4 triggers; controls that came up: 4 of 4; sync build after an interrupt: LoudRetry
MC-2 REPRODUCED by 4 of 4 triggers
```

**This is the counterexample's bug:**
- `sdk-interrupt` follows `run1` state 11 and `NoFalseReady` states 12-17: interrupt with the lifecycle still `Initialized` and the handler registered, SDK `ERROR`, a second call that returns, SDK `READY`.
- `registry-closed` follows `RetryAfterClosedClient`.

**Same test with a different provider class:**

| Provider class | Silent retries | Controls that came up |
|---|---|---|
| Unmodified f5621196 | 4 of 4 | 4 of 4 |
| `main` at 67081ace | 3 of 4 | 4 of 4 |
| With the fix below | 0 of 4 | 4 of 4 |

**Checklist**
1. **Level 0 or 1 alone?** Yes, Level 0. Three triggers use only public calls, plus the test HTTP client passed to `make`. `sdk-interrupt` calls the library's own retry function (`ProviderStateAccess.retryFailedInit`) directly, because the registry's API is private.
2. **Level 2 or 3 used?** No. No state was injected and no source was changed; private fields were only read for the log.
3. **Who observes the wrong outcome?**
   - `FeatureFlagRegistry.scala:377` accepts `Ready`, so `getClient` returns and caches a client that cannot evaluate anything.
   - `FeatureFlags.awaitReady` (`FeatureFlags.scala:470-476`), documented for `/ready` probes, reports ready.
   - Evaluation callers get `ProviderNotReady`, or the default `false` where the flag is `true`.
4. **Permanent?** Yes. It outlasted six polls of a healthy service, a third `initialize()` and the init watchdog. `READY` is only set at `:192`, past the early return, or by a watchdog that starts after `READY`. Only `shutdown()` ends it, and a factory-built provider then refuses to start.

## Recommendation

Run everything after the lifecycle transition inside one `try`. On any `Throwable`, do the cleanup now in `failInitialize`, then rethrow the original exception. `failInitialize` should then only throw. If the cleanup stayed there too, it would run twice, and the second pass would overwrite `ERROR` with `NOT_READY`.

The patch is `confirmation/MC-2/fix/fix.diff`. With it, the retry after an interrupt comes up and serves, and the retry on a closed client fails with an error. Four of the module's lifecycle specs pass with it (20 tests). I did not run the rest, because some build providers with the default event settings, which can send to Optimizely.

- **Tests to add** in `OptimizelyLifecycleRaceSpec`: a retry after an interrupted wait, and a second `initialize()` on a closed client.
- **Optional:** give the async build and the registry the same provider-state check as the sync build, so a similar gap would fail visibly.

`confirmation/MC-2/issue.json` is written and validates.
