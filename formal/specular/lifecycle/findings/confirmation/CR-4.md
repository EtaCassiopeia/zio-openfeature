# CR-4

Status: REPRODUCED
Run: zof-lifecycle-1

CR-4 reproduces at Level 0: a domain instance built while the API's owner is shutting down is never retired. After the owner's `api.shutdown()` it keeps reporting `Ready` for good. Once the app builds a new owner on the same process-global API, its reads are answered by the new owner's provider, which it was never given.

- **Source**: Code Review
- **Novelty**: NEW. I searched `EtaCassiopeia/zio-openfeature` issues and PRs in all states, including recently merged PRs up to #1095 (2026-12-07). Nothing reports this. The closest is #652/#688, the original fix for existing siblings.
- **Location**: `core/src/main/scala/zio/openfeature/internal/ApiInstances.scala:179`, plus the owner paths at `FeatureFlagsFactories.scala:75-82` and `FeatureFlagsLive.scala:1119-1121,1156-1157`
- **Severity**: Medium

## Description
Before tearing the API down, the owner calls `ApiInstances.retireSiblings`, which reads the API's set of instances once. The owner then waits for each sibling's swap lock and for its own before calling `api.shutdown()`. Builds can still add instances to that set during the wait (`ApiInstances.register`), and nothing reads it again. So an instance built in that window is never retired.

`api.shutdown()` stops that instance's provider and replaces the SDK's registry, but the instance stays `Ready`. Its typed reads fail with `ProviderNotReady`, because in SDK 1.23.0 a fresh registry starts `NOT_READY` (I checked the bytecode). That also means the "served the default with no error" consequence described in #652 and `ApiInstances`' scaladoc does not happen in this case. Once the API's default slot is bound again, the instance's reads are served by that provider.

The documented outcome is `NotReady` with typed reads refused, which is exactly what the sibling that was in the owner's set shows.

The rest of the mechanism checks out. Only owners reach `api.shutdown()`; a non-owner's `shutdown` and scope close never tear the API down (confirmed by code audit and control test 4). Every instance that was in the owner's set is retired before the teardown.

## Trigger scenario
1. Owner O is built with `FeatureFlags.fromProvider(pO)` on the global API (it owns the API by default).
2. Sibling S1 is built with `fromProvider(pS1, FeatureFlagsConfig.default.withDomain(a))`.
3. O starts `setProvider(pSlow)`, and `pSlow.initialize()` is slow.
4. O's scope closes, or `shutdown` is called on O. The owner retires S1 (S1 goes `NotReady`), then waits for its own swap lock.
5. S2 is built with `fromProvider(pS2, …withDomain(b))` and reaches `Ready`.
6. The swap ends and the owner runs `api.shutdown()`. pS2 is shut down, but S2 is never retired.

A sibling's slow swap opens the same window as the owner's own.

## Developer intent
- `docs/providers.md` ("Sharing the SDK"), `docs/upgrading.md:413` and the #652 CHANGELOG entry all say every other instance on the API ends `NotReady` with typed reads failing.
- `ApiInstances.scala:8-10` gives the purpose of the set: no retired instance may still report `Ready`.
- `FeatureFlagsLive.scala:1117-1118` explains why retirement runs before the owner takes its own lock: so two owners can't deadlock each other.
- No test builds a sibling during the owner's teardown.

## Reproduction result
Command: `bash repro/test_bugCR-4_late_sibling_escapes_retirement.sh`. It runs `sbt -batch "core/testOnly zio.openfeature.CR4LateSiblingSpec"` under JDK 21 in the worktree at a566340. I ran it twice and the output was identical both times. Each test passes only when the bug is triggered. Excerpt:
```
[CR-4] owner close still waiting when the late sibling was built: true
[CR-4] late sibling string read before the owner's teardown: Right(late-sibling)
[CR-4] CONTROL early sibling (in the owner's set) status after the owner's close: NotReady
[CR-4] CONTROL early sibling typed read: Left(ProviderNotReady(NotReady))
[CR-4] late sibling status after the owner's close: Ready
[CR-4] late sibling typed read: Left(ProviderNotReady(NotReady))
[CR-4] late sibling's provider shut down by the API teardown: true
[CR-4] late sibling status 3s later: Ready
[CR-4] late sibling awaitReady(1s) (elapsed, status): (PT0.026006542S,Ready)
[CR-4] after a new owner is built: late sibling string read: Right(new-owner)
[CR-4] after a new owner is built: late sibling status: Ready
[CR-4] after a new owner is built: CONTROL early sibling string read: Left(ProviderNotReady(NotReady))
  + owner's scope close during its own slow swap: a sibling built in the wait stays Ready for good
[CR-4] late sibling status after the owner's shutdown: Ready
[CR-4] late sibling status after the owner's scope close: NotReady
  + owner's explicit shutdown during its own slow swap: the late sibling stays Ready until the owner's scope closes
  + owner's scope close while a sibling's swap is slow: a sibling built in the wait is never retired
  + control: a non-owner's shutdown and scope close leave the API and the owner serving; only the owner tears it down
4 tests passed. 0 tests failed. 0 tests ignored.
```
The bug lines are "late sibling status … Ready", "provider shut down … true" and "Right(new-owner)". The expected behaviour is what the CONTROL lines show.

To confirm the root cause, I temporarily added a second retirement pass right before `api.shutdown()`, then reverted it. With that change, the late sibling ended `NotReady` and stayed refused after a new owner was built: three tests failed, the control passed, and the revert left no main-code changes.

My first draft wrongly expected the late sibling to be served a default value with no error. That run is kept as `.run1-jdk17-first-draft.log`, and the spec was corrected to assert what actually happens.

## Recommendation
- Block registration while an owner tears its API down. `ApiInstances` would mark the API as closing when `retireSiblings`/`retireAll` starts, under the lock `register` already takes. A build arriving while the mark is set either fails with a clear error or waits for `api.shutdown()` and then binds on the fresh API. The mark is cleared once `api.shutdown()` returns.
- A plain second retirement pass inside the owner's own lock, like the one in my fix control, can deadlock two owners retiring each other. If that approach is preferred, it has to retire only newcomers without holding the owner's lock, or rely on the block above.
- Add the three trigger variants as regression tests in `FeatureFlagsShutdownSpec`.

## Checklist
1. **Level 0 or 1 alone?** Yes. Public API only, on the global API with default ownership: no probe, no injected state, no source patch. The only timing control is a provider whose `initialize()` is slow.
2. Not applicable: no Level 2 or 3 was used. The fix-control patch was only a root-cause check, not the trigger.
3. **Who sees the wrong outcome?**
   - `providerStatus` (`FeatureFlagsLive.scala:292`) and `awaitReady` (`:658`) report `Ready` for an instance whose provider has been shut down.
   - Evaluations through `Evaluator.checkProviderStatus` (`Evaluator.scala:79-95`) return another provider's values (`Right(new-owner)`).
4. **Permanent or later fixed?**
   - On the scope-close path it is permanent: still `Ready` 3 s later, and nothing in the library retires it afterwards.
   - On the explicit-`shutdown` path, the owner's later scope close does retire it (`FeatureFlagsFactories.scala:75`). The wrong state lasts until then, which can be the rest of the app's life.

The `FeatureFlagRegistry` path was not exercised. Its builds are interrupted before its API-shutdown finalizer runs, so it does not look exposed.

Files are in `.specular-output`:
- repro/test_bugCR-4_late_sibling_escapes_retirement.scala
- repro/test_bugCR-4_late_sibling_escapes_retirement.sh
- repro/test_bugCR-4_late_sibling_escapes_retirement.log
- repro/test_bugCR-4_late_sibling_escapes_retirement.run2.log
- repro/test_bugCR-4_late_sibling_escapes_retirement.fixcontrol.sh
- repro/test_bugCR-4_late_sibling_escapes_retirement.fixcontrol.log
- confirmation/CR-4/investigation.md
- confirmation/CR-4/verdict.md
- confirmation/CR-4/issue.json (validated with `specular findings validate`)
