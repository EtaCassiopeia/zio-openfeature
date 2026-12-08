# MC-1

Status: REPRODUCED
Run: zof-registry-1

MC-1 is a real bug at cc27e9c and I reproduced it end to end through the public `FeatureFlagRegistry` API, on all five paths. It is already known upstream (issue #1088) and fixed in a566340 (PR #1092), merged on 2026-12-07; the checked-out cc27e9c is that fix's parent.

- **Source**: MC
- **Novelty**: KNOWN (cite: https://github.com/EtaCassiopeia/zio-openfeature/issues/1088; fix-status: fixed)
- **Status**: REPRODUCED
- **Severity**: High
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala:283

## Description
When a registry build of provider P fails, a later retry of that domain with another provider Q binds Q over P (`FeatureFlagRegistry.scala:279-289`). The OpenFeature SDK 1.23.0 then queues P's shutdown until Q's `initialize()` returns. It decides that shutdown by P's old state manager, not by P itself (`ProviderRepository.shutDownOld` / `isStateManagerRegistered`, confirmed from the jar's bytecode).

The library neither claims P nor records the queued shutdown:
- `ApiInstances.shutdownQueued` (`ApiInstances.scala:56`) only asks `FeatureFlagsLive.queuesShutdownOf` (`FeatureFlagsLive.scala:523-528`), which only knows about swaps and rollbacks.
- So `unheldWithShutdownQueued` (`ProviderRegistration.scala:386-400`) and `refuseReclaim` (`ProviderRegistration.scala:430-432`) let P be bound again while no slot holds it: by another domain's build, `defaultClient`, a sibling's swap, or a failed swap's rollback. P gets a new state manager.

When Q's `initialize()` returns (or returns late after a timed-out retry), the SDK shuts P down while a slot is serving it. The client still reports `Ready`.

## Trigger scenario
The S1a′ test follows the counterexample `hunt_retry_rebind_build_bfs1.out` in the same order, with the registry's default provider P:
1. `getClient("d1")` builds P. P's first `initialize()` fails (backend briefly unreachable), so the build fails and is evicted. P stays bound to d1.
2. `setProvider("d1", Q)`, then `getClient("d1")` retries d1 with Q. Q replaces P in d1, and Q's backend is slow to answer.
3. `defaultClient` builds P on the default slot. Nothing refuses it; it becomes `Ready` and serves `true`.
4. Q's `initialize()` returns. The SDK shuts P down while the default slot binds it, which violates `QueuedShutdownSparesRebound`.

The other four paths also trigger:
- **S1a:** `getClient("d2")` binds P.
- **S1b:** an existing d2 client is swapped to P.
- **S1c:** a failed swap rolls back to P. This is the path issue #1088 describes.
- **S1d:** the retry times out and P is released, then `getClient("d2")` binds P again before Q's late `initialize()` returns.

## Developer intent
- The `ShutdownQueued` ScalaDoc (`ProviderRegistration.scala:58-64`) says such a re-binding "would have it shut down while a slot serves it… Retry once that registration settles".
- `formal/registry/README.md:135-152` says "a build, a swap or the user binding such a provider again… The library refuses each before it changes anything", and `docs/providers.md:112-120` says the same.
- Issue #1088 (bug, concurrency) was closed by #1092, which makes "a build that replaces a provider in its slot claim that provider… as a swap does" for every binding path.
- The `warnIfSlotBound` WARN in the log comes from the registry's own retry. This is not the excluded misuse of two shared-API layers on one domain: there is one registry and one client per domain.

## Reproduction result
Command: `bash .specular-output/repro/test_bugMC-1_registry_retry_rebind.sh`. It runs `sbt "core/testOnly zio.openfeature.BugMC1RetryRebindSpec"` on JDK 21.0.5 under a 45-minute timeout. Each test asserts the anomaly, so a passing test means the bug was triggered. Earlier runs on JDK 17 gave the same results.

Output at cc27e9c (verbatim; `…` marks where a long line is cut):
```
[MC-1 S1a' +2s] defaultClient again=ok same memoized client=true status=Some(Ready) eval=Some(Left(ProviderError(zio.openfeature.internal.ProviderReportedError: p: client is closed))) p.inits=2 p.shutdowns=1 default slot still binds p=true
[MC-1 S1a'] re-binding=defaultClient=ok | p.shutdowns before=0 after=1 | slot still binds p=true | client status before=Some(Ready) after=Some(Ready) | eval(new-checkout, default=false) before=Some(Right(true)) after=Some(Left(ProviderError(zio.openfeature.internal.ProviderReportedError: p: client is closed))) | first(d1)=FAILED(ProviderInitializationFailed(java.lang.IllegalStateException: Provider entered an error state during initialization)) retry(d1, q)=ok p.inits=2 p.shutdown() callers=[#1 on 'openfeature-provider-thread-3': zof.BugMC1RetryRebindSpec$Backend.shutdown <- zof.internal.ManagedProvider.shutdown$$anonfun$1 <- zof.internal.ManagedProvider.shutdown <- sdk.ProviderRepository.lambda$shutdownProvider$3] => BUG TRIGGERED: p shut down while its slot serves it and the client reports Ready
[MC-1 S1a] re-binding=getClient(d2)=ok | p.shutdowns before=0 after=1 | slot still binds p=true | client status before=Some(Ready) after=Some(Ready) | … => BUG TRIGGERED: …
[MC-1 S1b] re-binding=swap(d2 -> p)=ok | p.shutdowns before=0 after=1 | slot still binds p=true | client status before=Some(Ready) after=Some(Ready) | … => BUG TRIGGERED: …
[MC-1 S1c] re-binding=swap(d1 -> f) with rollback=FAILED(…f: backend unreachable (attempt 1))) | p.shutdowns before=0 after=1 | slot still binds p=true | client status before=Some(Ready) after=Some(Ready) | … => BUG TRIGGERED: …
[MC-1 S1d] re-binding=getClient(d2)=ok | p.shutdowns before=1 after=2 | slot still binds p=true | client status before=Some(Ready) after=Some(Ready) | … => BUG TRIGGERED: …
5 tests passed. 0 tests failed. 0 tests ignored.
```

These lines show the bug:
- **`p.shutdowns before=0 after=1 | slot still binds p=true`:** P is shut down while its slot binds it.
- **Where the shutdown comes from:** the caller frame is `ProviderRepository.lambda$shutdownProvider$3` on an SDK executor thread. In SDK 1.23.0 that is reached only from `shutDownOld` and from the API's own shutdown, and the registry that owns the API was still open.
- **What callers see:** the status stays `Ready` while evaluation goes from `Right(true)` to `ProviderError("p: client is closed")`.

Correct behaviour would be a retryable `ProviderInitializationFailed(ShutdownQueued)` refusal, or P not being shut down while served.

**Negative control:** the same spec on a566340, which differs from cc27e9c only by adding the claim in `ApiInstances` and `ProviderRegistration`. All five paths are refused with `ShutdownQueued`, or in S1c the retry is refused and the rollback keeps P:
```
[MC-1 S1a'] re-binding=defaultClient=FAILED(ProviderInitializationFailed(zio.openfeature.internal.ProviderRegistration$ShutdownQueued: 'p' cannot be installed while another registration is replacing it and no slot holds it: … retry once it ends)) | p.shutdowns before=0 after=1 | slot still binds p=false | … => not triggered
[MC-1 S1a' +2s] defaultClient again=ok same memoized client=false status=Some(Ready) eval=Some(Right(true)) p.inits=2 p.shutdowns=1 default slot still binds p=true
0 tests passed. 5 tests failed. 0 tests ignored.
```

## Recommendation
Take upstream a566340 (#1092). A build that replaces a provider in its slot claims it through `ApiInstances.claimSwapOff`, under the API's lock, with the binding's armed attempt as claimant. The claim is released when the binding throws, immediately when the bound state is not `NOT_READY`, or otherwise when that `initialize()` ends. Bindings that overlap the claim are refused with the retryable `ShutdownQueued`. This repro confirms the fix removes all five paths, and that a retry after the refusal succeeds. The registry-level sequences in the repro spec could be kept as regression tests: the fix's own new `QueuedShutdownSpec` tests build through `FeatureFlagsFactories` on a shared API rather than through the registry.

## Checklist
1. **Did Level 0 or Level 1 alone trigger it?** Yes. S1a′, S1a, S1b and S1c are Level 0: public registry API only, with providers whose `initialize()` fails once or is slow. S1d adds Level 1: it advances the test clock to fire the init watchdog. The test reads the registry's private API only to observe which provider a slot binds.
2. **State injection or source patch?** Not used. The main sources are unchanged; the only untracked files in the worktree are the copied spec and the harness's earlier `RegistryScenarioTraceSpec.scala`.
3. **Which consumer sees a wrong outcome?** The `FeatureFlags` client handed out by `FeatureFlagRegistry.defaultClient` (`FeatureFlagRegistry.scala:155`). Its `providerStatus` (`FeatureFlags.scala:464`) reports `Ready` while `boolean` (`FeatureFlags.scala:98`) fails. The d2, sibling and rolled-back d1 clients behave the same on the other paths.
4. **Is the bad state permanent?** Yes. Two seconds later `defaultClient` returns the same memoized client, still `Ready` and still failing, and P has not been initialized again. The only safeguard nearby, `ManagedProvider` cancelling a not-yet-started `initialize()`, does not apply once the re-bound registration has initialized.

Files are in `.specular-output`:
- `repro/test_bugMC-1_registry_retry_rebind.scala`
- `repro/test_bugMC-1_registry_retry_rebind.sh`
- `repro/test_bugMC-1_registry_retry_rebind.log`
- `repro/test_bugMC-1_registry_retry_rebind.control-a566340.log`
- `confirmation/MC-1/investigation.md`
- `confirmation/MC-1/confirmation.md`
- `confirmation/MC-1/issue.json` (passes `specular findings validate`)
