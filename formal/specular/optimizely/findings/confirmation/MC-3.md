# MC-3

Status: REPRODUCED
Run: zof-optimizely-1

## Description

The datafile update handler emits `PROVIDER_CONFIGURATION_CHANGED` only if the current revision differs from the one stored at READY. Only `initialize` writes that stored revision (:134, :191), and the handler never records what it announced. After revisions A, B, A, the return to A therefore looks like no change and no event goes out.

The Optimizely client does apply and notify the return to A, so the provider itself answers from A straight away. Two consumers stay on B:
- **Listeners** registered with `onConfigurationChanged` keep the values they read under B.
- **`CachingProvider`** is not cleared and keeps answering from B.

**How often it happens:** the finding calls this "the everyday case", which goes too far.
- **Not affected:** a rollback in Optimizely's app. According to Optimizely's documentation it gets a new revision number, and the gate announces new numbers (control 1,2,3 passes). I saw that statement only in search results, because the page now redirects.
- **Affected:** [a self-run datafile host](https://docs.optimizely.com/feature-experimentation/docs/centralized-datafile-service-options) where an earlier file is restored, or a replica that lags behind.

For that reason I would rate it Medium rather than High.

## Trigger scenario

1. The provider becomes READY on revision 1.
2. The host serves revision 2. The change is announced, listeners read again and the cache clears.
3. The host serves revision 1 again. The client applies it, but the provider stays silent.

The sequence 2, 1, 2 (a lagging replica) gives the same result. If the host answers 304 for the restored file, the client stays on revision 2 and there is nothing to announce.

## Developer intent

- **Origin of the gate:** commit `d6fcc3c4` (#313, for #308) added it to suppress the event for the initial load. Its changelog says "only genuine later revisions emit", and a return to the first revision is not mentioned.
- **Existing test:** `OptimizelyLifecycleRaceSpec.scala:193` treats an equal revision as "same datafile". No spec covers A, B, A.
- **Documented contract:** `docs/optimizely.md:144-145` says "A new datafile revision makes the provider emit `ConfigurationChanged` … read again."
- **Prior reports:** none among open and closed issues and pull requests up to #1276 (searched 2026-12-30). Upstream `main` still has the same gate.
- **Closest issue:** [#1086](https://github.com/EtaCassiopeia/zio-openfeature/issues/1086), the plan for this verification run. It describes the gate under "Nothing is broken" and asks whether A, B, A is announced. That is a question, not a defect report.

## Reproduction result

Reproduced at Level 0 on unmodified code at `f5621196`, with the same result in all four runs. The tests assert the documented contract, so a failing test is the defect.

`bash .specular-output/repro/test_bugMC-3_way_back_not_announced.sh`

```
commit:   f5621196ce3d0a6a8e4ec08432adf559a6006c52
main code: 0 files changed
[MC-3] 1,2,3 listener: provider serves alpha, listener holds alpha, 2 of 2 changes announced (30 polls after the change back)
[MC-3] 1,2,3 listener: then revision 9 is announced, 3 of 3 in total
[MC-3] 1,2,3 cache ttl=5 m: provider serves alpha, FeatureFlags answers alpha (TargetingMatch) 30 polls after the change back
[MC-3] 1,2,1 listener: provider serves alpha, listener holds beta, 1 of 2 changes announced (30 polls after the change back)
[MC-3] 1,2,1 listener: then revision 9 is announced, 2 of 3 in total
[MC-3] 1,2,1 cache ttl=5 m: provider serves alpha, FeatureFlags answers beta (Cached) 30 polls after the change back
[MC-3] 1,2,1 cache ttl=106751 d 23 h 47 m 16 s: provider serves alpha, FeatureFlags answers beta (Cached) 30 polls after the change back
[MC-3] 1,2,1 cache ttl=6 s: answered beta for 5929 ms after the provider was back on alpha
[MC-3] 1,2,1 caller-managed client: the client notified revisions [2, 1], the provider announced [2], and serves alpha
[MC-3] 2,1,2 listener: provider serves alpha, listener holds beta, 1 of 2 changes announced (30 polls after the change back)
[MC-3] 2,1,2 listener: then revision 9 is announced, 2 of 3 in total
[MC-3] 2,1,2 cache ttl=5 m: provider serves alpha, FeatureFlags answers beta (Cached) 30 polls after the change back
[MC-3] 2 during init, then 1: revision 2 applied while the read was held in zio.openfeature.optimizely.OptimizelyFeatureProvider.initialize(OptimizelyFeatureProvider.scala:191)
[MC-3] 2 during init, then 1: read at READY beta, provider serves alpha, listener holds beta (30 polls after the change back)
2 tests passed. 8 tests failed. 0 tests ignored.
passed/failed: 2/8, expected 2/8; waits that timed out: 0, expected 0
```

- **What passes and fails:** both 1,2,3 controls pass and the other eight tests fail. The defect shows in each 1,2,1 and 2,1,2 line, where the provider serves `alpha` and the consumer still has `beta`. The `ttl=106751 d …` line is `Duration.Infinity`.
- **Match with the counterexample:** same steps in the same order: 1 stored at READY, 2 announced, then on the return to 1 the handler reads 1 and 1 and does not emit.
- **The race from the finding's note:** the last test covers revision 2 arriving between the read and the store at :191. It holds the return of one SDK call to fix the timing (Level 1). The verdict does not depend on it.

**Checklist**
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0.
2. **Reachable sequence if not:** not applicable.
3. **Who observes the wrong outcome?**
   - Callers of `FeatureFlags` behind `CachingProvider`, whose `onDelegateEvent` never clears (`extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:193-196`).
   - Application handlers registered with `onConfigurationChanged` (`core/src/main/scala/zio/openfeature/internal/EventBridge.scala:473-476`).
4. **Is it permanent or masked?** It is not masked.
   - A listener stays wrong until a different revision is published, because nothing repeats the lost event.
   - The cache stays wrong until the next announced change or the end of its ttl: 5.9 s of a 6 s ttl here, 5 minutes by default, and no time limit with `Duration.Infinity`.

## Recommendation

1. In the handler, store each revision when it is announced, so the gate compares with the last announced one.
2. At :191, store the revision, read it again, and repeat until both agree.

The finding suggests only the first step, and that is not enough: with it alone, the :191 race test still fails (9 passed, 1 failed). With both steps all ten tests pass. The module's 135 existing specs, the format check and a Scala 2.13 compile pass too. The patch is `confirmation/MC-3/candidate-fix.patch`; it is not applied, and the worktree is clean.

Add a v1, v2, v1 case to `OptimizelyConfigChangedEventSpec`. Until this is fixed, anyone restoring an earlier file on their own host can give it a new revision number, which is announced.

`issue.json` is written and passes `specular findings validate`.
