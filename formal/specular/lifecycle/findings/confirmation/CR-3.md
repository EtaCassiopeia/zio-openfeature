# CR-3

Status: REPRODUCED
Run: zof-lifecycle-1

CR-3's hypothesis as written does not reproduce: the orphan is settled once, the failed provider (F) is shut down once, and the swap lock is released. Auditing the same handover did reproduce a different defect: a second, late shutdown of F, through a path the finding didn't name. I'm reporting that defect under CR-3 because it is the "torn down more than once" outcome the finding predicted, in the same scenario.

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/OrphanedProviders.scala:101

Source: the model-checking runs for this half (`MC_hunt_rollback_timeout.cfg` and the liveness configs) found no violation. The lifecycle model also folds the rollback's wait into `SwapRollback`, so this is code-review-sourced.

Novelty: I searched GitHub issues and PRs (open, closed, merged) and git history, and the persistent-findings lookup returned nothing. The closest reports are related, fixed, and cover other paths:
- **#728 / #775:** the earlier double shutdown on a rollback timeout.
- **#1014 / #1030:** the SDK's queued `shutDownOld` hitting a provider bound again during a swap on the same API. The fix refuses only on that API.
- **#930:** a build on another API racing a shutdown that is already running.

Severity: Medium.

## Description
**The hypothesis does not hold.** I tested every way the handed-over call can end: it returns, throws, or still hangs at close; the API is owned or shared; a shutdown is requested during the rollback's wait. In each case (tests H1–H5):
- one `OrphanResolved` per `OrphanRecorded`;
- F's `shutdown()` runs exactly once;
- the lock is `Free` and the gate is down as soon as `setProvider` returns.

**The defect.** The rollback re-registers the previous provider A with F's SDK registration as the one it replaced. The SDK therefore queues a shutdown of F (`shutDownOld`) for when A's `initialize()` returns. Suppose the owner closes while that call still hangs because it ignores the SDK's interrupt:
1. The close shuts F down and releases it, "which also lets it be registered again" (`OrphanedProviders.scala:168-178`).
2. Later the hung call returns. The closed API's old repository still runs `shutDownOld`. Its executor rejects the task, so the SDK calls the wrapper's `shutdown()` directly.
3. `OrphanedProviders.scala:28-30` says the wrapper turns that call into a no-op. It does, but only within the same initialization cycle.
4. If the same F object was installed in a new instance in the meantime, the late call ends F's new cycle. F is shut down while the new instance serves it, and its events are detached (`ManagedProvider.scala:254-256`).

The new instance keeps reporting `Ready`, but every evaluation fails and F's events no longer reach it. The provider left behind by a plain timed-out swap has the same flaw (R2).

## Trigger scenario
R1 uses only the public API:
1. `I1 = FeatureFlags.fromProvider(A, FeatureFlagsConfig.default.withIsolatedApi.withInitTimeout(500.millis))`.
2. `I1.setProvider(F)`. F's `initialize()` throws, so the swap rolls back and re-registers A. A's second `initialize()` blocks past `initTimeout` and ignores the interrupt. F becomes an orphan of A's registration (`FeatureFlagsLive.scala:367-371`, `:408-415`, `:1013-1032`), and `setProvider` fails.
3. I1's scope closes. `boundedApiShutdown` waits 3 s and A's call keeps running. `resolveAll` then shuts F down (#1) and releases it (`FeatureFlagsFactories.scala:81`, `OrphanedProviders.scala:101-105`, `:170-178`).
4. I2 is built with the same F object. `awaitEarlierShutDown` only looks for a shutdown already running, so it lets F through (`FeatureFlagsFactories.scala:205-208`). F initializes, and I2 is `Ready` with `boolean("flag")` returning `Right(true)`.
5. A's hung call returns. The closed API's `shutDownOld` calls the wrapper's `shutdown()` directly, which shuts F down (#2) in I2's cycle and detaches its events.
6. I2 still reports `Ready`, `boolean` now returns `Left(ProviderError(… client closed by shutdown()))`, and F's ERROR event never reaches I2.

R2 is the same with a plain timed-out swap: `setProvider(B)` hangs, I1 closes, I2 is built with A, B's call returns, and A is shut down under I2.

## Developer intent
- **`OrphanedProviders.scala:28-30`** says a late SDK shutdown after the close is something "its wrapper turns into a no-op".
- **`FeatureFlagsLive.scala:823-828`**: the timed-out-swap code avoids re-registering the old provider because the late shutdown "would therefore get it shut down and detached under us while we report Ready". That is exactly the outcome here.
- **`FeatureFlagsFactories.scala:201-203`** guards a build against a shutdown "still running (another API replaced or closed it)". #930 settled that this case is incorrect "since it closes a Ready instance". The guard does not see a shutdown that is queued but not yet running.
- **`ApiInstances.scala:53-57`** (`shutdownQueued`, added by #1030) only checks live instances on the same API.
- **`ManagedProvider.scala:493`** and **`:28-36`**: reusing a provider is expected. It keeps its wrapper and starts a new cycle.
- **Existing tests:** `ProviderHotSwapSpec.scala:1407-1424` and the matching `OrphanedProviderSpec` case never register the orphan again before the hung call returns.

## Reproduction result
Escalation Level 1: public API only, with test providers that implement the SDK's `FeatureProvider`. A latch controls when the hung `initialize()` returns. No library code was changed.

```
bash .specular-output/repro/test_bugCR-3_rollback_timeout_handover.sh
#   copies the spec into worktree/testkit/src/test/scala/zio/openfeature/testkit/ and runs
#   sbt -batch -Dsbt.server.forcestart=false "testkit/testOnly zio.openfeature.testkit.CR3RollbackTimeoutHandoverSpec"
#   JDK 21.0.5, sbt 1.13.1, Scala 3.3.9, worktree a566340; 1500 s timeout. A second run gave identical results.
```
The H tests check that the hypothesis does not occur (they passed: it did not). In the H2–H5 lines, `-> true` means the swap failed as expected.
```
=== CR-3 H1
  setProvider(F) -> Left(ProviderInitializationFailed) after 555 ms
  after the swap: lock=Free gate=false orphans=List(A)
  F shutdowns: while held=0, after release+4s=0/1, after close=1
  end-state violations=Chunk(), shutdown completed=true
=== CR-3 H3
  setProvider(F) -> true; shutdown completed=true; status=NotReady
  F shutdowns: after shutdown=1 after close=1 after the late return=1
=== CR-3 H5
  rollback start entered=true; shutdown done before the swap ended=false
  swap=true shutdown completed=true status=NotReady lock=Free
  + H1 … + H2 … + H3 … + H4 … + H5 … (all pass)
```
R1 and R2 assert the anomaly, so passing means it reproduced. R1-control is the same sequence without the late return:
```
=== CR-3 R1
  first instance: setProvider(F) -> Left(ProviderInitializationFailed); F shutdowns after its close=1
  second instance (F installed again): status=Ready boolean(flag)=Right(true) F shutdowns=1
  after the first API's hung call returned: F shutdowns=2 (2nd one after initialize #2, on the thread of A's initialize #2: true)
  second instance now: status=Ready boolean(flag)=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: F: client closed by shutdown())); after F reported an ERROR: status=Ready
  F:
    F.initialize #1 entered on [openfeature-provider-thread-2]
    F.shutdown #1 after initialize #1 on [zio-default-blocking-1] via no SDK frame (the library's own call)
    F.initialize #2 entered on [openfeature-provider-thread-1]
    F.initialize #2 returned
    F.shutdown #2 after initialize #2 on [openfeature-provider-thread-2] via ProviderRepository.shutdownProvider < ProviderRepository.shutDownOld < ProviderRepository.initializeProvider < ProviderRepository.lambda$prepareAndInitializeProvider$1
  + R1 [defect] rollback flavour: the closed API's late shutDownOld shuts F down while a new instance serves it
=== CR-3 R1-control
  first instance: setProvider(F) -> true; F shutdowns after its close=1
  second instance: status=Ready/Ready boolean(flag)=Right(true)/Right(true) F shutdowns=1; F's ERROR seen=true
  + R1-control: the same sequence without the late return: F serves the new instance and its events arrive
=== CR-3 R2
  first instance: setProvider(B) -> Left(ProviderInitializationFailed); A shutdowns after its close=1
  second instance (A installed again): status=Ready boolean(flag)=Right(true) A shutdowns=1
  after the first API's hung call returned: A shutdowns=2 (2nd one after initialize #2, on the thread of B's initialize #1: true)
  second instance now: status=Ready boolean(flag)=Left(ProviderError(zio.openfeature.internal.ProviderReportedError: A: client closed by shutdown()))
  + R2 [defect] plain timed-out swap flavour: the closed API's late shutDownOld shuts the previous provider down while a new instance serves it
8 tests passed. 0 tests failed. 0 tests ignored.
```
`F.shutdown #2` runs on A's old init thread, with no executor-task frame (the SDK's direct-call fallback). The second instance then says `Ready` while its evaluations fail and its events are lost. The control behaves correctly: still serving, one shutdown, and the ERROR is seen.

**Checklist**
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 1.
2. **Level 2/3 sequence:** not used.
3. **Who sees the wrong outcome:** application code calling `FeatureFlags.boolean` / `providerStatus` on the new instance. The evaluation error surfaces at `core/src/main/scala/zio/openfeature/internal/Evaluator.scala:591`, and the event loss comes from `ManagedProvider.scala:254-256`.
4. **Permanent or masked?** Permanent for that instance. Nothing re-initializes F or re-attaches its events, so it lasts until the application swaps providers or rebuilds the instance. It is not masked.

## Recommendation
1. **Keep the queued SDK shutdown visible across APIs.** When a close settles an orphan before the watched `initialize()` has ended, mark the provider's wrapper (shared per provider across APIs) as "SDK shutdown still queued" until that attempt finishes. `awaitEarlierShutDown` (build) and `Admit` (swap) should treat the mark like a running shutdown: wait the bounded `SdkShutDownWait`, then refuse with the existing `ShutdownQueued` / `StillShuttingDown` error.
2. **Simpler alternative:** delay the deregister/detach in `OrphanedProviders.shutDown` until that attempt ends, so the SDK refuses to bind F elsewhere. The resulting error is less clear.
3. **Docs and tests:** fix the claim at `OrphanedProviders.scala:28-30`. Turn R1/R2 into "refused or waits" regression tests, and keep H1–H5 as guards.

**Side observations (not part of the verdict):**
- On close, the watcher treats its own interruption as a failed `initialize()` (`OrphanedProviders.scala:81-82`). It then logs "'A' failed to initialize … status stays Error" (`:138-142`) while A's call is still running. The shutdown itself is correct; only the log text is wrong.
- `docs/providers.md:349-353` disagrees with `ProviderHotSwapSpec.scala:1381-1406` on whether the failed provider can be set again on a shared API.
- D-2 is a separate candidate and I did not re-examine it.

Files are in `.specular-output`:
- repro/test_bugCR-3_rollback_timeout_handover.scala
- repro/test_bugCR-3_rollback_timeout_handover.sh
- repro/test_bugCR-3_rollback_timeout_handover.log
- repro/test_bugCR-3_rollback_timeout_handover.run2.log
- confirmation/CR-3/investigation.md
- confirmation/CR-3/confirmation.md
- confirmation/CR-3/issue.json (`specular findings … validate` → `"valid": true`)
