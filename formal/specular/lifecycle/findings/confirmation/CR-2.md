# CR-2

Status: REPRODUCED
Run: zof-lifecycle-1

CR-2 is a real bug and I reproduced it. A failed swap's rollback re-binds the previous provider while that provider's `shutdown()` is still running. When the shutdown returns, the instance keeps reporting `Ready` on a closed provider, and every evaluation fails.

- **Source**: Code Review. MC-2's hunt config found no violation; the lifecycle model has no "shutdown running" state and leaves out the async init watchdog (`formal/lifecycle/README.md:30-32, 569-570`).
- **Novelty**: NEW. I searched upstream `EtaCassiopeia/zio-openfeature` issues and PRs, open, closed and merged up to #1095 (2026-12-07). The nearest items are fixed reports on other paths, none on this one: #890/#931 (the swap path), #930/#957 (the build path), #1014/#1088 (a queued SDK shutdown), #637, #634, #1028.
- **Location**: `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:344`, reached from the rollback decision at `FeatureFlagsLive.scala:844-866`.

## Description
The library refuses to install a provider whose `shutdown()` has started and not returned:
- `setProvider` waits up to 3s, then fails with `StillShuttingDown` (`LifecycleState.scala:309-312, 366`; `FeatureFlagsLive.scala:960-972`).
- Builds check the same signal (`FeatureFlagsFactories.scala:201-209`).

A failed swap's rollback is a third way to bind a provider, and it has no such check. The path is `rollBack` → `restoreSdkRegistration` → `ProviderRegistration.register` (`FeatureFlagsLive.scala:331-349, 362-433`).
- No `Admit` runs on it.
- None of its binding checks reads `shutDownRunning` (`refuseReclaim`, `unheldWithShutdownQueued`, `refuseUnheld`, `refuseSharingAcrossReplacement`; `ProviderRegistration.scala:480-526`).
- The rollback's own precondition only checks whether the old provider is still initializing (`:844`).

The async build's init watchdog is one way to get there. It shuts the provider down while it stays bound, bounded at 15s and without holding the swap lock (`FeatureFlagsLive.scala:606-628`). A swap can therefore start during that `shutdown()`.

## Trigger scenario
1. Build with `FeatureFlags.fromProvider(A, FeatureFlagsConfig.default.withAsyncInit.withInitTimeout(1.second).withIsolatedApi)`. A's first `initialize()` throws, so the status is `Error`.
2. After the init timeout, the watchdog moves the status to `Fatal` and calls A's `shutdown()`, which is slow.
3. While it runs, the application calls `setProvider(B)`, and B's `initialize()` throws.
4. The swap rolls back and binds A again. The SDK runs A's `initialize()` during A's own `shutdown()`. It succeeds, the rollback reports `Ready`, and `setProvider(B)` fails.
5. A's `shutdown()` returns and closes A. The instance stays `Ready`, `awaitReady` returns `Ready`, and every evaluation fails with `ProviderError`.

## Developer intent
The code and docs state the rule this path breaks:
- `LifecycleState.scala:221-224`: installed while its shutdown runs, the provider "would be closed when that call returns, while serving".
- `FeatureFlagsLive.scala:961-963` and `FeatureFlagsFactories.scala:201-203`: "A build never goes through a swap's admission, so it checks the same signal itself".
- `docs/providers.md:357-362`: `setProvider` fails "rather than install a provider that call would then close".
- #930 recorded "SETTLED: the build path initializing a provider whose shutdown is still running is incorrect".

No test covers a rollback onto a provider whose shutdown is running.

## Reproduction result
PASS at Level 0 (public API only). The bug triggered in 4 of 4 runs, and both controls passed. Command: `bash repro/test_bugCR-2_rollback_rebinds_shutting_down.sh`, which runs `sbt -batch "testkit/testOnly zio.openfeature.testkit.CR2RollbackDuringShutdownSpec"` on JDK 21 in the CR-2 worktree with no main-code changes.

Output excerpt (verbatim; `...` marks lines skipped):
```
[CR-2] after the watchdog: status=Fatal, A's shutdown() running (wrapper)=true
[CR-2] setProvider(B) = Left(Provider initialization failed: B: initialize() failed)
[CR-2] after the rollback: status=Ready, A's shutdown() still running=true, boolean(flag)=Right(true)
[CR-2] A's calls so far: A.initialize#1 entered (a shutdown() of A in progress: false) | A.initialize#1 threw (backend unreachable) | A.shutdown#1 entered [zio-default-blocking-2] | A.initialize#2 entered (a shutdown() of A in progress: true) | A.initialize#2 returned
[CR-2] 16s after A's shutdown() returned: status=Ready, awaitReady=Ready, boolean(flag)=Left(ProviderError: Provider error: provider 'A' is shut down), again=Left(ProviderError: Provider error: provider 'A' is shut down)
[CR-2] A: inits=2, shutdowns=1, closed=true
  + bug: the rollback binds A again while the watchdog's shutdown() of A runs; Ready on a closed A for good - repeated: 3
[CR-2] status after the rollback=Ready; 5s later status=Ready, boolean(flag)=Right(true)
  + control: the same swap once A's shutdown() has returned ends Ready on an open A - repeated: 3
[CR-2] setProvider(A) = Left(Provider initialization failed: 'A' is still shutting down from an earlier registration and cannot be installed again until that shutdown() returns)
  + control: setProvider(A) itself, at the same point, is refused as still shutting down
    ...
    probe ProviderShutDown(call=26, A, caller=zio-default-blocking-1)
    A.shutdown#1 entered [zio-default-blocking-1]
    probe SwapStart(B)
    ...
    probe SwapRollback
    probe RollbackBind
    ...
    A.initialize#2 entered (a shutdown() of A in progress: true)
    A.initialize#2 returned
    ...
    probe ApplySignal(RollbackSucceeded(Ready))
    ...
    A.shutdown#1 returned: A is closed
    probe ShutdownReturned(call=26, ok=true)
4 tests passed. 0 tests failed. 0 tests ignored.
```
The expected behaviour shows in the controls. If A's shutdown returns before the swap, the same rollback ends `Ready` on an open A. At the bug's exact moment, `setProvider(A)` itself is refused as still shutting down.

On the first run, two assertions failed because of the test, not the library: `assertTrue` evaluates lazily, after the scope close had shut A down a second time. The second run reads every value inside the scope, and the library behaved the same in both runs.

## Recommendation
- **Fix on the rollback path:** apply the `StillShuttingDown` rule before `restoreSdkRegistration`. If the old provider's shutdown is running, wait for it the way builds do (`awaitShutDownReturned`, 3s). If it is still running after that, don't re-register it; take the existing `refused` path (`FeatureFlagsLive.scala:387-398`), which leaves the failed provider installed with status `Error`.
- **Or fix at the binding:** enforce the rule once, under the API lock, in `refuseReclaim` / `bindSlot` (`ProviderRegistration.scala:524-526`). That covers rollbacks, builds and any future path.
- **Either way:** keep this spec as a regression test, add a line to `docs/providers.md:357-362`, and consider giving the lifecycle model a running-shutdown state and the watchdog's shutdown.

## Checklist
1. Did Level 0 or Level 1 alone trigger it? **Yes.** Only public API calls are used: `fromProvider` with a config, `setProvider`, `boolean`, `providerStatus`, `awaitReady`. The provider's behaviours (an `initialize()` that throws once, a slow `shutdown()`) are in the fault model. The latch only fixes where the call lands inside that `shutdown()`.
2. Not applicable: no state injection, no source patch.
3. The consumers that see a wrong outcome are application code:
   - `FeatureFlags.boolean` (`FeatureFlags.scala:98-104` → `FeatureFlagsLive.scala:207`) fails with `ProviderError`.
   - `providerStatus` and `awaitReady` (`FeatureFlagsLive.scala:292-293, 658`) report `Ready`.
4. **Permanent.** The state was unchanged 16s after A's shutdown returned, which is past every bound in the flow (1s, 3s, 15s). Nothing re-reads A: no event fires, the watchdog has already fired, and no orphan or timer is left. Only a later successful `setProvider` or a shutdown ends it, so it is not masked.

Files are in `.specular-output/`:
- `confirmation/CR-2/investigation.md`
- `confirmation/CR-2/confirmation.md`
- `confirmation/CR-2/issue.json` (passes `specular findings validate`; model actions and invariants are left empty because the model can't express this state)
- `repro/test_bugCR-2_rollback_rebinds_shutting_down.scala`
- `repro/test_bugCR-2_rollback_rebinds_shutting_down.sh`
- `repro/test_bugCR-2_rollback_rebinds_shutting_down.log`
