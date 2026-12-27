# MC-5

Status: REPRODUCED
Run: zof-evaluation-1

MC-5 reproduced. Through public APIs and real concurrent fibers only (Level 0), evaluations ran hook lists that were never registered, in all three orderings and on both evaluation paths tried. A deterministic replay of the counterexample's exact interleaving gives the same result, and so does the library's own built-in `FeatureHook.metrics`.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/HookPipeline.scala:27
- **Status**: REPRODUCED · **Severity**: Medium

On novelty: I searched the upstream tracker (`EtaCassiopeia/zio-openfeature`) for the mechanism's terms and read the 40 most recent PRs and 30 most recent issues, up to #1155 on 2026-12-22. Upstream `main` still has the two separate reads, unchanged since 2026-11-03. The only related item, #1082, is the request for this modelling run. It lists the separate reads as a scenario to check ("Nothing is broken"), which is a question, not a report.

## Description
`HookPipeline.runWithHooks` reads the ZIO API hook tier and the client hook tier with two separate `Ref.get`s (`HookPipeline.scala:27-28`). The two Refs are independent (`FeatureFlagsState.scala:34-35`), and each public mutator writes only one of them (`FeatureFlagsLive.scala:743-762`). If another fiber writes the API tier and then the client tier while an evaluation is between its two reads, the evaluation runs a list made of the API tier as it was before the writes plus the client tier as it is after them (:34). No registered state ever had that list, and every stage of the evaluation uses it.

## Trigger scenario
Counterexample `spec/output/s3_snapshot_r2.log`:
1. Start: `api=[h1]`, `client=[h2]`.
2. Fiber E1 starts a total-tier evaluation of `k1` and reads the API tier: `[h1]`.
3. Fiber X calls `clearZioApiHooks` (`api=[]`), then `addHook(h1)` (`client=[h2,h1]`).
4. E1 reads the client tier, `[h2,h1]`, and runs `[h1,h2,h1]`.

In every registered state h1 appears at most once, yet it runs twice in `before`, `after` and `finallyAfter`. The same read produces the other two orderings:
- **Skip:** `addZioApiHook(g)` then `clearHooks`. g is registered the whole time but runs in no stage.
- **Order:** `addZioApiHook(A)` then `addHook(C)`. C runs without A, although A was added first.

I also exercised teardown. It clears client hooks before API hooks (`FeatureFlagsLive.scala:1243-1244`), so a straddling evaluation sees teardown's own intermediate state `(api=[A], client=[])`. That happens even if the two reads were atomic, so I don't count it as part of this defect.

## Developer intent
- `docs/hooks.md` says each tier applies to "every evaluation of this instance" and that `FeatureHook.metrics` "calls you once per evaluation".
- `FeatureFlagsAdmin.scala:51` says an API hook "Runs before client-level hooks on every evaluation."
- #167 / #171 (`e41ca60`) treated provider hooks firing twice per evaluation as a bug, and `ProviderHookDuplicationSpec` asserts "exactly once per evaluation". That same commit introduced `zioApiHooksRef` as a second Ref.
- PR #116 says "these Refs are independent so any order is correct": consistency between the two Refs was never considered.
- No test mutates hooks while evaluations run, and no document allows a hook list taken from two different moments.

## Reproduction result
I ran `bash repro/test_bugMC-5_torn_hook_tiers.sh 2>&1 | tee repro/MC-5.log`. The script runs `sbt -batch "core/testOnly zio.openfeature.TornHookTiersReproSpec"` in the worktree at `91bf199`, on JDK 21.0.5 with a live clock. Escalation level reached: **0**.

Verbatim excerpt from `repro/MC-5.log`:
```
[MC-5][replay][counterexample] paused between the reads: true
    tiers when the evaluation was paused (after its API read): (api=[h1], client=[h2]); before-hooks run so far: 0
    tiers when it was released (before its client read):      (api=[], client=[h2,h1])
    the evaluation ran: before=[h1,h2,h1] after={h1:2,h2:1} error={} finallyAfter={h1:2,h2:1}
[MC-5][replay][control: no step while paused] ... the evaluation ran: before=[h1,h2] after={h1:1,h2:1} ...
[MC-5][replay][control: both steps before the evaluation] ... the evaluation ran: before=[h2,h1] after={h1:1,h2:1} ...
    metrics onEvaluation calls for this one evaluation: 2
[MC-5][L0][ce-double][ProviderPath] fibers=8 seconds=10 evaluations=2145000 actorCycles=34318762 tornEvaluations=79236
      [h1]         x 56143      NEVER REGISTERED
      [h1,h2,h1]   x 23093      NEVER REGISTERED
    torn example 1: before=[h1,h2,h1] after={h1:2,h2:1} error={} finallyAfter={h1:2,h2:1}
[MC-5][L0][ce-double][OverridePath] ... tornEvaluations=2056757   [h1,h2,h1] x 946261 NEVER REGISTERED
[MC-5][L0][skip][ProviderPath] ... tornEvaluations=199185   []  x 199185 NEVER REGISTERED
[MC-5][L0][order][ProviderPath] ... tornEvaluations=66431   [C] x 66431 NEVER REGISTERED
[MC-5][L0][ce-double][1 move/ms] torn evaluations: provider path 6/2617000 over 6484 cycles, override path 4/26642000 over 6578 cycles
8 tests passed. 0 tests failed. 0 tests ignored.
```

What these lines show:
- **Expected:** any single moment's lists give `[h1,h2]`, `[h2]`, `[h2,h1]` or `[]`, so each hook runs at most once. The two controls confirm this.
- **Observed:** `[h1,h2,h1]`, with h1 running twice in every stage.
- **Stress paths:** every evaluation on the provider path was answered by the provider; on the override path, by a transaction override.
- **Lower rate:** even at one hook move per millisecond, both paths hit.
- **Repeat runs:** the logs of two earlier full runs of the test (`repro/MC-5.run3-jdk21-testclock.log`, `repro/MC-5.run1-jdk17.log`) show the same stress results. In the JDK 17 run the replay tests failed only because the first version of the pause never matched.

## Recommendation
Keep both tiers in one Ref, e.g. `Ref[HookTiers(api, client)]`, read once in `runWithHooks`:
- each mutator updates its own field;
- `hooks` and `zioApiHooks` read their field;
- teardown clears both in one `set`, which also removes the intermediate `(api=[A], client=[])` state.

The public API does not change. For a regression test, the stress check in the repro must then find no never-registered list. Separately, as an observability finding: no `EvaluationProbe` point separates the two reads (D-5). The replay had to pause the fiber with ZIO's own op supervision, test-side only.

## Checklist
1. **Did Level 0 alone trigger it? Yes.** The stress tests use only the public API, with real fibers and no probe, hold or sleep inside the library:
   - `FeatureFlags.fromProvider` with `withIsolatedApi`;
   - `addHook` / `clearHooks`, `addZioApiHook` / `clearZioApiHooks`;
   - `booleanOrDefault`, `transactionEither`.

   The replay is timing control only, used to match the trace.
2. **Not applicable:** no state injection or source patch. The replay pauses at counterexample state 4, then makes steps 5–6 with public calls.
3. **Who sees the wrong outcome:** user hooks registered through the public API run twice, not at all, or without a hook added before them. They are called through `FeatureHook.compose` (`Hook.scala:208-231`) from `HookPipeline.scala:69` / `:122` / `:146`. The built-in `FeatureHook.metrics` (`Hook.scala:384-396`) reports one evaluation twice, against `docs/hooks.md`. Not demonstrated, only argued: a skipped `before` hook's added context never reaches the provider.
4. **Permanent or masked?** The bad list lasts one evaluation, but the hook calls it causes are already done (metrics counts, audit entries, logs, context). Nothing deduplicates, detects or corrects them. No safeguard masks it: `compose` explicitly allows a hook to appear twice.

Files are in `.specular-output`:
- `repro/test_bugMC-5_torn_hook_tiers.scala`
- `repro/test_bugMC-5_torn_hook_tiers.sh`
- `repro/MC-5.log`
- `confirmation/MC-5/investigation.md`
- `confirmation/MC-5/confirmation.md`
- `confirmation/MC-5/issue.json` (validated)
