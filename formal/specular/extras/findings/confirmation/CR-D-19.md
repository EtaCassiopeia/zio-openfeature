# CR-D-19

Status: REPRODUCED
Run: zof-extras-1

## Description

`DeferredProvider.doInitialize` rethrows whatever ended the start, unchanged. The Java SDK's init task catches only `OpenFeatureError` and `Exception` (`FeatureProviderStateManager.java:32-44`, `ProviderRepository.java:262-274`). It also discards the task's `Future` (`:191`), so an `Error` disappears there.

| Path | What happens after an `Error` |
|:--|:--|
| Async build | `NotReady` with no event until `initTimeout` (30 s by default), then `Fatal` with "Provider initialization exceeded PT30S". The real cause is never in an event or a log. |
| `FeatureFlagRegistry.getClient`, default mode | Blocks for the whole `initTimeout`; after an exception it fails at once. |
| Java SDK directly | State stays `NOT_READY`, with no event and no log entry. |
| Sync build, runtime `setProvider`, chain member | Reported at once, with the cause. |

**Limits:**
- After `initTimeout` the status is `Fatal`, the same as after an exception.
- No flag value is wrong. The harm is late detection, a false reason, a lost cause and blocked registry callers.

## Trigger scenario

1. An application starts with `FeatureFlags.fromProviderAsync(DeferredProvider("my-vendor")(...))`, as documented in `Extras.scala:73`.
2. A dependency of the vendor's client is missing at run time.
3. The vendor's constructor ends with a `NoClassDefFoundError` within milliseconds.

A failing static initializer, a failed `assert`, `???` and runaway recursion all behave the same way. #431 is a real precedent: Optimizely's client failed with an `ExceptionInInitializerError`.

## Developer intent

- The comment at `:68-69` says the rethrow is there "so the SDK marks the provider errored". For an `Error` it does not.
- `docs/providers.md:64` promises, for async, "status `Error`, then `Fatal` once `initTimeout` passes". It makes no exception for an `Error`.
- [The owner's comment on #1186](https://github.com/EtaCassiopeia/zio-openfeature/issues/1186#issuecomment-8130466114) (2026-12-27) says an async build on a chain "still learns of an `Error` only at `initTimeout`, because the SDK catches `Exception` there. That holds for any provider whose `initialize()` throws an `Error`, so it is not changed here."
  - The comment doesn't name `DeferredProvider`, and I found nothing filed to track it. I treated it as awareness, not as a report of this defect.
- `DeferredProviderSpec` tests failed starts only with a `RuntimeException`.

## Reproduction result

**Reproduced at Level 0**, on unmodified code at `f5621196`, in all 5 runs (four on JDK 21, one on JDK 17).

Command: `timeout 3m repro/test_bugCR-D-19_start_error_unreported.sh` (about 40 s; exit 0 means reproduced). The BUG tests assert the documented behaviour, so they fail on current code. This is from the final run, with cuts marked `...`:

```
--- CONTROL construct() fails with an exception
      46 ms  the vendor's code ended on openfeature-provider-thread-1: java.lang.IllegalStateException: vendor rejected the key
      64 ms  onProviderError handler: RuntimeException: vendor rejected the key
      65 ms  providerStatus = Error
...
--- BUG construct() ends with an Error
      46 ms  the vendor's code ended on openfeature-provider-thread-1: java.lang.NoClassDefFoundError: vendor/Transport
      63 ms  providerStatus = NotReady
    8013 ms  onProviderError handler: TimeoutException: Provider initialization exceeded PT8S
    8028 ms  providerStatus = Fatal
             SDK log lines naming 'bug-construct': 0; ZIO log lines: 0; uncaught exceptions in this JVM: 0
--- BUG the built provider's initialize() ends with an Error
      32 ms  the vendor's code ended on openfeature-provider-thread-1: java.lang.NoClassDefFoundError: vendor/Transport
      49 ms  providerStatus = NotReady
    7990 ms  onProviderError handler: TimeoutException: Provider initialization exceeded PT8S
...
--- CONTROL a registry's getClient, construct() fails with an exception
81 ms  ProviderInitializationFailed(java.lang.IllegalStateException: Provider entered an error state during initialization)
--- BUG a registry's getClient, construct() ends with an Error
8057 ms  ProviderInitializationFailed(java.lang.IllegalStateException: Provider entered an error state during initialization)
--- BUG registered with the Java SDK itself
construct() ended with java.lang.NoClassDefFoundError: vendor/Transport
30 s later: state = NOT_READY, events = List(), SDK log lines naming it: 0
a healthy provider registered then was announced: true
the failed provider bound to a second domain: events = List(PROVIDER_READY healthy, PROVIDER_READY bug-sdk), its evaluations answer PROVIDER_NOT_READY
--- BUG the documented one-liner, all defaults
   20152 ms  providerStatus = NotReady
   30122 ms  onProviderError handler: TimeoutException: Provider initialization exceeded PT30S
   32159 ms  providerStatus = Fatal
...
================ LaunchDarkly's provider without its server SDK (exit 0)
     525 ms  providerStatus = NotReady
...
   10529 ms  onProviderError handler: launchdarkly: Provider initialization exceeded PT10S
   12581 ms  providerStatus = Fatal
   12588 ms  the reason nobody was given: java.lang.NoClassDefFoundError: com/launchdarkly/sdk/server/interfaces/LDClientInterface
...
SDK log of the spec (88 lines), lines naming the missing class: 0
...
CONTROL: 5 passed, 0 failed of 5
BUG:     0 passed, 6 failed of 6
SCOPE:   0 passed, 1 failed of 1
CR-D-19 REPRODUCED
```

- **Same bug as the finding:** both cited lines are exercised. Changing only those two lines (fix A below) makes all 6 BUG tests pass.
- **False `READY`:** with the Java SDK directly, binding the failed provider to a second domain announces `PROVIDER_READY` while its evaluations answer `PROVIDER_NOT_READY`. From reading `EventBridge.scala:267-278`, clients of this library drop that event; I didn't run that case.
- **Not specific to `DeferredProvider`:** the SCOPE test shows that any provider whose `initialize()` ends with an `Error` loses it under an async build.

**Checklist**

1. Did Level 0 or Level 1 alone trigger it? **Yes**, Level 0. The one-liner and the LaunchDarkly program use no timing help. Some of the other tests hold the vendor's code on a latch inside the test's own provider code.
2. Not applicable: no state injection and no source patch.
3. Who observes the wrong outcome?
   - `FeatureFlagRegistry.awaitReady` (`FeatureFlagRegistry.scala:366`), which keeps `getClient` callers waiting.
   - The application's `onProviderError` handler (`FeatureFlagsLive.scala:761`), which is told of a timeout.
   - Readers of `providerStatus` (`FeatureFlagsLive.scala:318`).
4. Is it permanent? The cause is lost for good. The init watchdog limits the wait but doesn't mask the bug, because it reports a false reason. With the Java SDK directly there is no watchdog.

## Recommendation

Apply both changes. I tried each one alone:

| Change | BUG tests passing | SCOPE test | Existing specs run |
|:--|:--|:--|:--|
| **A**: at `:72` and `:79`, throw an `Exception` as it is and wrap anything else as the cause of a `GeneralError` | 6 of 6 | fails | 5 extras specs, 74 tests, all pass |
| **B**: do the same in core where the library's wrapper rethrows to the SDK (`ManagedProvider.scala:726`) | 5 of 6 (not the direct Java SDK case) | passes | 52 core specs (688 passed, 0 failed, 1 ignored) and the same 5 extras specs |

- A fixes the reported location, including direct use with the Java SDK. B covers every other provider started through the library.
- B fits the #1186 decision that a chain throws "the original error, unwrapped", because it changes only what the wrapper hands to the SDK.
- Add `DeferredProviderSpec` cases where `construct()` and the delegate's `initialize()` end with a `NoClassDefFoundError`. An async build should reach `Error` and pass the cause to `onProviderError`.
- I didn't run the full suites, Scala 2.13, scalafmt, or A and B together.

The patches are `notes/fix-a.diff` and `notes/fix-b.diff` in `confirmation/CR-D-19/`, next to `investigation.md` and `issue.json` (which validates). The full output is in `repro/test_bugCR-D-19_start_error_unreported.log`.
