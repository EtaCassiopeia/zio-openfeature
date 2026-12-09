# CR-4

Status: REPRODUCED
Run: zof-registry-1

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:344

## Description
CR-4 is real, but only on one of the paths it names: a non-owner's **rollback**. The non-owner's other paths are fine:
- **Scope close and teardown** never touch a provider or the API (`ZIO.when(ownsApi)` at `internal/FeatureFlagsFactories.scala:75` and `:80`; `ZIO.when(tearDownApi)` at `FeatureFlagsLive.scala:1156`).
- **Failure decisions** leave a provider another instance serves (`heldByAnother` at `FeatureFlagsLive.scala:564`; `decideFailedSwap` at `:921-926`).
- **Timed-out swaps and rollbacks** leave the provider to the owner (`ApiInstances.leaveBehind`).

**The defect.** When a swap fails, the rollback re-registers the previous provider (`restoreSdkRegistration`, `FeatureFlagsLive.scala:344-345`). That moves the slot off the failed provider, and SDK 1.23.0 queues `shutDownOld` for it until the previous provider's `initialize()` returns. During that re-initialization the library has no record of the queued shutdown:
- **No claim:** `runSwap` claims only the provider bound when the swap started (`:773-779`). The rollback claims nothing.
- **No record:** `Replaced(restored, incoming)` is written only after `settle` returns (`:419`) or times out (`:409`).
- **No refusal:** `queuesShutdownOf` (`:523-528`) and `ApiInstances.shutdownQueued` read false. So `unheldWithShutdownQueued` (`internal/ProviderRegistration.scala:386-400`) and `refuseReclaim` (`:430-432`) let another instance bind it.

In that window, any of these can install the failed provider under a new SDK state manager, where it initializes READY:
- a live sibling's `setProvider`;
- the owner's `setProvider`;
- a sibling layer built on it.

When the rollback's `initialize()` returns, the SDK shuts the provider down and detaches its events under whoever now serves it. This is a library defect, not an SDK one: the library's guards exist to absorb this SDK behaviour, and this path bypasses them. None of the by-design exclusions apply: there is a rollback, the API stays up, and the domains are distinct.

## Trigger scenario
1. On the shared `OpenFeatureAPI.getInstance()`: an owner `FeatureFlags.fromProvider(owner)`, plus non-owners N (`withDomain("n")` on `old`) and S (`withDomain("s")`).
2. `N.setProvider(flaky)`. `flaky.initialize()` throws, so N rolls back. `old` is re-registered under a new manager and initializes again (slowly; any real network re-init does this).
3. During that re-init, `S.setProvider(flaky)` succeeds and S is Ready on flaky. The owner's `setProvider(flaky)` or a new layer built on flaky behave the same way.
4. `old.initialize()` returns. N's swap fails with `ProviderInitializationFailed`, and the SDK shuts flaky down.
5. S stays `Ready` on a closed provider: evaluations fail and `*OrDefault` reads return defaults. Retrying `S.setProvider(flaky)` is skipped because the slot already holds it (`FeatureFlagsLive.scala:743`).

## Developer intent
- `queuesShutdownOf` doc (`FeatureFlagsLive.scala:519-522`): "a registration of this instance that replaced `provider` is still initializing, so the SDK's shutdown of `provider` is queued: **a swap's or rollback's**".
- `unheldWithShutdownQueued` doc (`ProviderRegistration.scala:378-382`): refuse the binding when "a registration that replaced it, still initializing, holds it … held by none, the binding gets a new manager, and the shutdown closes the provider under it."
- `refuseReclaim` comment (`:428-429`) and the `ShutdownQueued` doc (`:58-62`) say the same.
- CHANGELOG #1014 (`CHANGELOG.md:91-99`): a build or swap of a provider whose shutdown is queued "now fails at once with a retryable `ProviderInitializationFailed` (cause `ShutdownQueued`)".

## Reproduction result
I ran `bash .specular-output/repro/test_bugCR-4_rollback_rebind.sh`. It copies `CR4RollbackRebindSpec` into the worktree and runs `sbt -batch "core/testOnly zio.openfeature.CR4RollbackRebindSpec"` (worktree cc27e9c, JDK 21.0.5, sbt 1.13.1). There are three bug tests and one control; each bug test asserts the wrong end state. The output below is real; only the ZIO stack traces are collapsed to `...`:
```
[CR-4] N's swap to flaky failed; rollback re-initializing old (inits=2): slot n=old; wrapper=true heldBySlot=false shutdownQueued=false unheldWithShutdownQueued=None
[CR-4] S.setProvider(flaky) -> Success(()); S status=Ready; slot s=flaky; S evaluates: value=flaky-value; flaky inits=2 shutdowns=0
[CR-4] old's initialize() returned; N.setProvider(flaky) -> Failure(Fail(ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: flaky: transient failure on its first initialize()),...)); slot n=old
[CR-4] after: flaky shutdowns=1 open=false; slot s=flaky (flaky's wrapper: true); S status=Ready; S evaluates: FAILED: ProviderError(zio.openfeature.internal.ProviderReportedError: flaky: client is closed)
[CR-4] S retries setProvider(flaky) -> Success(()); S status=Ready; S evaluates: FAILED: ProviderError(zio.openfeature.internal.ProviderReportedError: flaky: client is closed); flaky inits=2 (before retry: 2) open=false
[CR-4] [owner] after: N.setProvider -> Failure(...); flaky shutdowns=1 open=false; default slot=flaky (flaky's wrapper: true); owner status=Ready; owner evaluates: FAILED: ProviderError(zio.openfeature.internal.ProviderReportedError: flaky: client is closed)
[CR-4] [build] sibling built on flaky during the rollback: status before=Ready; N -> Failure(...); flaky shutdowns=1 open=false; slot s3=flaky; status after=Ready; evaluates: FAILED: ProviderError(zio.openfeature.internal.ProviderReportedError: flaky: client is closed)
[CR-4] [control] N -> Failure(...); flaky shutdowns after rollback=1; S.setProvider(flaky) -> Success(()); flaky shutdowns later=1 open=true; slot s4=flaky; S status=Ready; S evaluates: value=flaky-value
4 tests passed. 0 tests failed. 0 tests ignored.
```
The same spec on a fresh clone of upstream `main` 15b2e35 also gives 4 passed, so the bug is still there after PR #1092. That log is `repro/test_bugCR-4_rollback_rebind.upstream-main-15b2e35.log`.

**Checklist before REPRODUCED:**
1. **Did Level 0 or 1 alone trigger it?** Yes. It uses only the public API (`fromProvider`/`withDomain`, `FeatureFlagsAdmin.setProvider`, a layer build, evaluations) on the shared API instance. The timing comes from a latch inside the providers' own `initialize()`: no probes, no source patch, and no fake SDK behaviour.
2. **Level 2/3 reachability:** not applicable.
3. **Who sees a wrong outcome:** the sibling's, owner's or new build's evaluations through `FeatureFlagsLive.valueDetails` (`FeatureFlagsLive.scala:207`). They return `ProviderError(... client is closed)` while `providerStatus` reports `Ready`.
4. **Permanent or masked?** Permanent. The events are detached (`ManagedProvider.scala:256` and the SDK's own detach), so no event corrects the status. `decideFailedSwap` leaves the provider alone and retrying the same provider is skipped. Only swapping to a different provider object recovers.

**Prior reports** (upstream EtaCassiopeia/zio-openfeature, issues and PRs in all states): none describes this.
- **#1014 / PR #1030 (fixed):** the reverse direction. There the rollback rebinds a provider whose shutdown *another* swap queued.
- **#1088 / PR #1092 (fixed):** adds `claimReplaced`, but only for builds (`claimant == null`). The rollback passes `claimant = this`, so it is still not covered.
- **#1099 (open):** the window after a swap has returned, which the brief places in MC-2. CR-4 happens before the swap returns, on the incoming provider, which is never claimed or recorded. The control test shows the after-return case kept the provider in these runs.
- **#1102 (open):** a different provider (the previous one, while its own shutdown is still running).
- **#800 / PR #807 (fixed):** the library's own cleanup, which `heldByAnother` now guards.
- **#1096 (open, not landed):** its planned "SDK shutdown owed" mark would also be set from `restoreSdkRegistration`. That might close this bug, but the issue doesn't describe or test this case.

## Recommendation
- **Refuse during the window.** Make other instances' bindings of the failed provider fail with the retryable `ShutdownQueued` until the SDK's queued shutdown has run. Two ways to do that:
  - Claim the failed provider in the rollback, under the API lock at `restoreSdkRegistration`'s bind, using `ApiInstances.claimSwapOff(api, this, domain, incoming.sdk)`. Release the claim only once `shutDownOld` has landed, not when `initialize()` returns, or #1099's gap stays open.
  - Or record `Replaced(restored, incoming)` (plus `foreignReplaced` for a user-registered provider) as soon as `register` returns, paired with #1099's `released` check.
- **If #1096's mark is adopted instead:** set it inside `register` before the bind (`replacing = incoming.managed`), and have both the swap's `Admit` and the build gate (#1098) read it. Otherwise the build variant stays open.
- **Regression tests:** add the three scenarios and the control from `CR4RollbackRebindSpec` (for example to `QueuedShutdownSpec`). Expected outcome: refused or made to wait, and the provider is never closed while a slot serves it.
- **Model:** make the rollback's bind, which queues the failed provider's shutdown, and its settle separate steps, so the S4 invariants can see another binding in between.

Files are in `.specular-output/`:
- `confirmation/CR-4/investigation.md`
- `confirmation/CR-4/issue.json` (`validate` returned `valid: true`; `actions` and `invariants` are empty because I could not read the spec files to link model dependencies)
- `repro/test_bugCR-4_rollback_rebind.{scala,sh,log}` and `repro/test_bugCR-4_rollback_rebind.upstream-main-15b2e35.log`
