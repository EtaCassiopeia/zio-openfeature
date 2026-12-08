# CR-5

Status: REPRODUCED
Run: zof-registry-1

CR-5: a timed-out registry retry parked on the state manager's monitor initializes the provider again after the registry's close shut it down

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/dev/openfeature/sdk/ProviderStateAccess.scala:33

## Description

When the registry retries a failed provider, it runs `ProviderStateAccess.retryFailedInit` as a blocking call it does not wait for (`.disconnect`ed, in `ProviderRegistration.retryFailedInitialization`, ProviderRegistration.scala:560-580, called from `FeatureFlagRegistry.buildClient`, FeatureFlagRegistry.scala:276-278). When the caller times out, the call keeps running on a ZIO blocking thread and nothing tracks it. `retryFailedInit` (ProviderStateAccess.scala:27-36) checks the slot's provider and blocks on `manager.synchronized`. Once inside, it re-checks only `getState == ERROR` before calling `manager.initialize` (line 33).

Take two timed-out retries of the same provider:
- The first is running `initialize()` and holds the monitor.
- The second has already passed the provider check and is waiting on the monitor.

The registry's close (FeatureFlagRegistry.scala:108-111: `retireAll`, then `boundedApiShutdown`, then `releaseLeftBehind`) shuts the provider down while the first call runs, which is intended. It does nothing about the waiting one:
- `ManagedProvider.shutdown()` cancels only a call that a binding handed to the SDK and that has not started (`queued.submitted && !queued.entered`, ManagedProvider.scala:231-232). A retry never sets `submitted`.
- In SDK 1.23.0, `OpenFeatureAPI.shutdown()` calls the provider's `shutdown()` and leaves the state manager alone. When the running call then fails, the manager is `ERROR` again.

The waiting retry then passes the `ERROR` check and calls `initialize()`. `ManagedProvider.observeInit` calls `startCycle()` (ManagedProvider.scala:329-336), which opens a new cycle after the shutdown. So the provider's `initialize()` runs after its `shutdown()`, and after or during the registry's close. If it succeeds, the provider keeps running with no owner:
- the API's provider repository has been replaced;
- the registry's finalizer and `releaseLeftBehind` have already finished;
- the library caches its wrapper only weakly (ManagedProvider.scala:495).

Nothing calls `shutdown()` on it again. The library supports initializing a provider again after a shutdown, so a provider that does this is a normal input.

Outcome for each row of the finding:
- **(a)** As written, with one timed-out retry and then the close, the provider is shut down while a call is running. That is by design (#1055), and control T1 shows nothing initializes it afterwards. The defect is in the same mechanism once a second retry is waiting on the monitor (T2, T2b).
- **(b)** Absorbed, as the finding says. `releaseReplacedFailure` shuts p down once, and the SDK's later `shutDownOld` reaches p's wrapper in the same cycle and is absorbed. In control T3, p's `shutdown()` count is 1 after q's timeout, after q's late return and after the close.
- **(c)** Checked in the code only: the SDK's `shutDownOld` skips a manager that another slot still registers, and the wrapper reaches the provider once per cycle. The S1/S2 combinations belong to MC-1/MC-2.
- **(d)** Not examined, as the finding states. `refuseUnheld` and `refuseSharingAcrossReplacement` (ProviderRegistration.scala:405-426) refuse a build that would share a call across a replacement.

## Trigger scenario

Setup: public API only (`FeatureFlagRegistry.fromProvider`, `setProvider`, `getClient` and the registry's scope), `initTimeout = 500 ms`, domain `payments`, and one user provider `p` for a flaky backend.

1. `getClient`: `p.initialize()` #1 throws (connection refused). The call returns `ProviderInitializationFailed`. The slot keeps p with an `ERROR` manager, and p is deliberately left running so it can be retried (FeatureFlagRegistry.scala:323-326).
2. `getClient`: retry R1 takes the monitor and runs `initialize()` #2, which hangs on a connection that never answers. After 500 ms the call returns `ProviderInitializationFailed(TimeoutException)`, but `initialize()` #2 keeps running.
3. `getClient`: retry R2 blocks on the monitor. After 500 ms it also returns `ProviderInitializationFailed(TimeoutException)`. Its thread stays `BLOCKED` at ProviderStateAccess.scala:33.
4. The registry's scope closes. `api.shutdown()` calls `p.shutdown()` #1 while #2 is still running.
5. `initialize()` #2 fails, and the manager is `ERROR` again:
   - in T2, on its own connect timeout;
   - in T2b, because `shutdown()` closed its connection. No timing help is needed after the close.
6. R2 enters, sees `ERROR` and runs `initialize()` #3. It succeeds, p starts its poller thread, and `shutdown()` is never called again.

In production this is a backend outage. The backend first refuses connections and then hangs them, while the application keeps calling `getClient` and each call times out. Then the application shuts down or is redeployed. Every `getClient` made during the hang adds one more waiting retry.

## Developer intent

- docs/providers.md:293-294: "Closing the scope shuts down the API and every provider."
- ManagedProvider.scala:223-226: "...the provider is never initialized after its shutdown."
- **#1055 / #1058:** #1055 (closed by #1058, merged 2026-12-01) treated "the provider ends up initialized with nothing left to shut it down" as a bug. The fix covers calls queued by a binding and is keyed on `submitted`. The registry retry reaches the same outcome another way and is not covered. #1055 also says a shutdown during a *running* call is intended ("a hung `initialize()` needs it"), which is why T1 is the control.
- docs/providers.md:285-288: "A retry that times out leaves that `initialize()` running, and later attempts fail until it returns." Later attempts are documented to *fail*. Nothing says they still run `initialize()` afterwards, least of all after the close.
- ProviderStateAccess.scala:23-25: retries are serialized for callers that are still waiting, not for callers that have given up.
- #962: "A provider the registry bound and then abandoned should be shut down once."

Prior reports: I searched all 485 issues and 620 PRs on 2026-12-08, including PRs merged or closed through #1105. Nothing reports this mechanism. The closest are #1055/#1058 (a call queued by a binding, at another site), #962/#978 (a close during a retry with another provider) and #1092 (row (b)). The persistent-findings lookup returned nothing.

## Reproduction result

**Level 1.** The test uses the public API only, and latches in the user's provider decide when its calls return. No library code is changed and no library state is injected. The init timeout runs on the live clock because the registry's `awaitReady` polls the live clock by design (FeatureFlagRegistry.scala:346-350). The 2 s waits only give time to observe.

Commands. The spec `repro/test_bugCR-5_registry_retry_after_close.scala` is copied into the worktree's `core/src/test` at cc27e9c, run, and removed again:
- `JAVA_HOME=<jdk> repro/test_bugCR-5_registry_retry_after_close.sh` runs `sbt -batch "core/testOnly zio.openfeature.CR5RegistryRetryAfterCloseSpec"`.
- `.../test_bugCR-5_registry_retry_after_close.repeat.sh` runs the two defect tests (`-t BUG`) five times in one sbt session.

| JDK | Full spec (T2, T2b, T1, T3, T4) | T2 + T2b, 5 runs |
|---|---|---|
| 21.0.5 | `5 tests passed. 0 tests failed. 0 tests ignored.` | 5/5 `2 tests passed. 0 tests failed.`, both `BUG TRIGGERED` lines each time |
| 17.0.13 | `5 tests passed. 0 tests failed. 0 tests ignored.` | 5/5, same |

One earlier JDK 21 repeat ran a version of the spec that also asserted the wrapper was in a live cycle. That check failed once because the weakly cached wrapper had already been garbage-collected; the defect assertions held in that run. The log is kept as `.repeat.jdk21-two-state-wrapper-check.log`. The check now reports live, shut down or collected, and asserts only "not shut down".

T2, the defect (JDK 21.0.5):
```
[CR-5] getClient #2 -> ProviderInitializationFailed(TimeoutException: Provider initialization exceeded PT0.5S)
[CR-5] getClient #3 -> ProviderInitializationFailed(TimeoutException: Provider initialization exceeded PT0.5S)
[CR-5]   thread 'zio-default-blocking-2' BLOCKED at app//dev.openfeature.sdk.ProviderStateAccess$.retryFailedInit(ProviderStateAccess.scala:33)
[CR-5]   thread 'zio-default-blocking-1' TIMED_WAITING at app//dev.openfeature.sdk.ProviderStateAccess$.retryFailedInit(ProviderStateAccess.scala:33)
[CR-5]   flaky: initialize() #2 entered on thread 'zio-default-blocking-1' -- shutdowns so far: 0, registry closed: false
[CR-5]   flaky: shutdown() #1 on thread 'openfeature-provider-thread-2' -- initialize() calls running: 1, registry closed: false
[CR-5]   flaky: --- the registry's scope has closed: its finalizer ran api.shutdown() and returned ---
[CR-5]   flaky: initialize() #2 throws: its own connect timeout
[CR-5]   flaky: initialize() #3 entered on thread 'zio-default-blocking-2' -- shutdowns so far: 1, registry closed: true
[CR-5]   flaky: initialize() #3 returns normally: the provider started its thread 'flaky-poller'
[CR-5]   at dev.openfeature.sdk.FeatureProviderStateManager.initialize(FeatureProviderStateManager.java:30)
[CR-5]   at dev.openfeature.sdk.ProviderStateAccess$.retryFailedInit(ProviderStateAccess.scala:33)
[CR-5]   at zio.openfeature.internal.ProviderRegistration$.retryFailedInitialization$$anonfun$1(ProviderRegistration.scala:574)
[CR-5] at close: initialize() calls = 2, shutdown() calls = 1
[CR-5] 2 s after the late call: initialize() calls = 3, shutdown() calls = 1, poller thread alive = true, library wrapper: no longer reachable (collected: nothing references it), retry threads left = 0
[CR-5] BUG TRIGGERED: after the registry closed and after its shutdown(), the provider was initialized again by the parked registry retry and is left running with no owner (nothing will ever call shutdown() on it)
```

T2b, where the close's own `shutdown()` ends the hung call:
```
[CR-5]   flaky-aborted: initialize() #2 throws: shutdown() closed the connection it was waiting on
[CR-5]   flaky-aborted: initialize() #3 entered on thread 'zio-default-blocking-2' -- shutdowns so far: 1, registry closed: false
[CR-5]   flaky-aborted: initialize() #3 returns normally: the provider started its thread 'flaky-aborted-poller'
[CR-5] 2 s after the registry closed: initialize() calls = 3, shutdown() calls = 1, poller thread alive = true, library wrapper: in a live (not shut down) cycle
```

T1 control, which is the expected behaviour (one retry, then the close):
```
[CR-5] initialize() calls = 2, shutdown() calls = 1, initialize() running at shutdown = 1, poller alive = false
```

The defect shows in three places: `initialize() #3 ... shutdowns so far: 1, registry closed: true`, the counts 2 s later, and the late call's frames through `retryFailedInit:33` from `retryFailedInitialization`. The correct outcome is T1's.

**Checklist**
1. **Level 0/1 alone: yes.** Level 1: public API, with a user provider held by latches, which is timing help only. T2b needs no timing help after the close.
2. Not applicable; no Level 2 or 3 was used.
3. **Who sees the wrong outcome:** the application that closes the registry's scope. The finalizer at FeatureFlagRegistry.scala:108-111 returns under the docs/providers.md:293-294 contract, and then the provider is initialized again and runs its own thread. In the test, this is the T2 scope, checked after it returns.
4. **Permanent.** The API's repository was replaced, the finalizer and `releaseLeftBehind` have finished, and the wrapper is only weakly cached (already collected on JDK 21). Nothing calls `shutdown()` again: the count was still 1 two seconds later, with the poller alive.

## Recommendation

- **Main fix:** make a registry retry cancellable, as #1058 did for calls queued by a binding. Before `retryFailedInitialization` blocks on the monitor, it should register its call with the wrapper as a pending attempt. `ManagedProvider.shutdown()` then cancels it if it has not started, and the waiting retry skips.
- **Cheap extra guard:** inside the monitor in `retryFailedInit`, re-check that the slot still holds the same manager (`api.getFeatureProviderStateManager(domain) eq manager`). This fails after `api.shutdown()`. It leaves a window between the check and `initialize()`, so it adds to the main fix rather than replacing it.
- **Regression tests:** add T2 and T2b. After the close, `initialize()` should stay at 2 and no provider thread should be left.

## Separate defect (different mechanism; not part of this verdict)

T4 shows a different problem. In a registry retry with another provider q, q's `initialize()` takes longer than `initTimeout` and then succeeds:
- The async build's init watchdog shuts q down while its `initialize()` is still running (FeatureFlagsFactories.scala:491-496, then `escalateInitTimeout`, FeatureFlagsLive.scala:606). The probe recorded `init watchdog fired` and `failure decided for 'second': shut it down = true`.
- The registry keeps q as the domain's last failed provider, which is meant to be left running (FeatureFlagRegistry.scala:323-326).
- The next `getClient` returns a client with status `Ready` that serves q (`answered by 'second'`), although q was shut down and never initialized again.

This goes against the intent at FeatureFlagRegistry.scala:266-269. T4 passed in all four full runs. It needs its own confirmation. It may overlap findings I was not allowed to open, and it is not in this verdict or in `issue.json`.

## Artifacts

`confirmation/CR-5/issue.json` validates (`"valid": true`). The report is also saved as `confirmation/CR-5/confirmation.md`, next to `investigation.md`. The test, scripts and five logs are in `repro/test_bugCR-5_registry_retry_after_close.*`. The worktree is left clean.
