# MC-7

Status: REPRODUCED
Run: zof-evaluation-1

# MC-7: confirmed. One dying `error` or `finallyAfter` hook stops the rest of that stage

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/Hook.scala:228 (`compose.finallyAfter`; `compose.error` is :223)
- **Severity**: High (as filed)
- **Reproduction test**: `repro/test_bugMC-7_hook_stage_skip.scala`, run by `repro/test_bugMC-7_hook_stage_skip.sh`. Output is in `repro/MC-7.log` (JDK 21.0.5); `repro/MC-7.jdk17.log` (JDK 17.0.13) is identical. All 8 tests passed: 5 bug tests and 3 controls.
- **Records**: `confirmation/MC-7/investigation.md`, `confirmation/MC-7/confirmation.md`, and `confirmation/MC-7/issue.json` (passes `specular findings validate`).

## Description
`FeatureHook.compose` runs the `error` and `finallyAfter` stages with `ZIO.foreachDiscard`, going through the hooks in reverse order (`Hook.scala:223-226`, `:228-231`). Each hook is called directly, with nothing catching its failure. The first hook whose stage dies ends the loop. Every hook registered before it never runs that stage: an API hook loses it to a client or invocation hook.

`HookPipeline.runHookPipeline` sends every `error` stage (`HookPipeline.scala:79`, `:103`, `:111`, `:131`) and the single outer `finallyAfter` (`:143-148`) through this composite. A `finallyAfter` defect also turns an evaluation the provider answered into a defect (ledger D-9): the typed tier dies, and the total tier serves the default instead of the answer.

## Trigger scenario
- **Counterexample `s4_routing_bfs1` (FinallyOncePerHook).** Hooks are h1 (API) and h2 (client).
  - The evaluation enters the hook stage, and no `before` hook has run yet (state 6).
  - It is interrupted there (state 7) and moves on to `finallyAfter` (states 8-9).
  - `h2.finallyAfter` dies (state 10), and the run ends with h1's `finallyAfter` never run (state 11).
  - In the code, the interrupt lands while the evaluation is held at `probe.at(BeforeHooks)` (`HookPipeline.scala:69`). The outer `onExit` (`:143`) then runs `compose.finallyAfter`, where h2 throws and the loop stops.
- **Residual run `s4_routing_r2` (ErrorReachesAll).** `h1.before` dies, which routes to the `error` stage (`HookPipeline.scala:76-83`). There `h2.error` dies, so `h1.error` never runs.
- **Plain public-API version, no interruption needed.**
  - Register an API hook with `FeatureFlagsAdmin.addZioApiHook` and a client hook with `FeatureFlagsConfig.withHook`, then call `string` or `stringOrDefault`.
  - If the client hook throws in `finallyAfter`, the API hook's `finallyAfter` is skipped.
  - If it throws in `error` (for example on a `FLAG_NOT_FOUND` answer), the API hook's `error` is skipped.
  - When that API hook is the built-in `FeatureHook.metrics`, the failed evaluation is never counted.

## Developer intent
- **Skipping is documented only for `before` and `after`.** `Hook.scala:137-139`, `docs/hooks.md:101` and `docs/spec-compliance.md:61` say a defect skips the rest of the stage only for those two. Spec §4.4.6 requires that skip.
- **`finallyAfter` is promised to run always.**
  - `docs/hooks.md:21`: "always, last".
  - `Hook.scala:139` and `HookPipeline.scala:61`: it runs on every exit.
  - Testkit `EvaluationInterruptionSpec.scala:14-18`: it runs "once if the hook stage was entered".
- **The spec requires the remaining hooks to run.** The project targets OpenFeature spec v0.9.0, and I fetched it from `open-feature/spec@v0.9.0`.
  - §4.4.3: "If a `finally` hook abnormally terminates, evaluation MUST proceed, including the execution of any remaining `finally` hooks."
  - §4.4.4 says the same for `error` hooks.
  - The project documents its other deviations from the spec but none from §4.4.3 or §4.4.4.
- **The "defects propagate" contract covers the evaluation's outcome, not other hooks.** That contract (`Hook.scala:130-132`) says what happens to the evaluation. PRs #206, #284 and #426 never addressed what happens to the other hooks in a dying stage.
- **Existing tests.** `HookDefectSpec.scala:108-119` runs exactly this case but checks only `safe.before`. No test pins the skip as intended.
- **Prior reports.** I searched upstream issues and PRs in all states, including recently merged and closed ones, and found none for this mechanism. #246/#284 and #422/#426 are different mechanisms, already fixed.

## Reproduction result
I ran `bash repro/test_bugMC-7_hook_stage_skip.sh` with JDK 21. It runs `sbt 'set core / Test / unmanagedSources / includeFilter := "MC7HookStageSkipSpec.scala"' 'core/testOnly zio.openfeature.MC7HookStageSkipSpec'` on the worktree at commit `91bf199`. The filter only limits test compilation to this one spec; no main code is changed. Output below with ANSI codes and logged stack traces removed:

```
java:   openjdk version "21.0.5" 2024-10-15 LTS
MC-7 [compose] hooks=[h1, h2], h2 dies in error and finallyAfter; stage log=Vector(h2.error, h2.finallyAfter); error exit defects=List(h2.error threw); finallyAfter exit defects=List(h2.finallyAfter threw)
  + MC-7 root cause: FeatureHook.compose stops its error and finallyAfter loops at the first dying hook
MC-7 [finallyAfter] hooks=[gauge (API), h2 (client)], h2.finallyAfter throws; first evaluation stage log=Vector(gauge.before, h2.before, h2.after, h2.finallyAfter); typed tier exit=failure defects=List(h2.finallyAfter threw); total tier served=dflt (provider answered v1); gauge after 3 evaluations, in scope=3, after the instance closed=3
  + MC-7 BUG finallyAfter (Level 0): a client hook dying in finallyAfter skips the API hook's finallyAfter; its gauge never comes back down and the answered evaluation dies
MC-7 [control finallyAfter] stage log=Vector(gauge.before, h2.before, h2.after, h2.finallyAfter, gauge.finallyAfter); typed=Success(v1); total=v1; gauge after 3 evaluations=0
MC-7 [counterexample] hooks=[h1 (API), h2 (client)]; probe points=ContextMerged,BeforeHooks,FinallyAfter; stage log=Vector(h2.finallyAfter); interrupted=true; defects=List(h2.finallyAfter threw)
  + MC-7 BUG finallyAfter (Level 1, the counterexample s4_routing_bfs1): interrupted at BeforeHooks, h2.finallyAfter dies, h1.finallyAfter never runs
MC-7 [control counterexample] stage log=Vector(h2.finallyAfter, h1.finallyAfter); interrupted=true
MC-7 [error residual] hooks=[h1 (API, before throws), h2 (client, error throws)]; stage log=Vector(h1.before, h2.error, h2.finallyAfter, h1.finallyAfter); defects=List(h1.before threw, h2.error threw)
  + MC-7 BUG error (Level 0, the residual run s4_routing_r2): h1.before dies, h2.error dies, h1.error never runs
MC-7 [error metrics] hooks=[metrics (API, built-in), h2 (client, error throws)]; FLAG_NOT_FOUND evaluation served=dflt; h2 stage log=Vector(h2.before, h2.error, h2.finallyAfter); metrics recorded=Vector()
MC-7 [control error metrics] served=dflt; metrics recorded=Vector((missing,false))
8 tests passed. 0 tests failed. 0 tests ignored.
== exit status: 0
```

What each line shows, compared with the expected behaviour:
- **`[finallyAfter]`**: the stage log has no `gauge.finallyAfter`. The gauge reads 3 after three evaluations and stays 3 after the instance closed. The provider answered `v1`, but the total tier served `dflt`. The control shows the expected result: `gauge.finallyAfter` runs, the gauge returns to 0, and both tiers return `v1`.
- **`[counterexample]`**: the stage log is `Vector(h2.finallyAfter)`. h2's `finallyAfter` ran once and h1's never did, which is exactly states 10-11 of the counterexample. The control without the throw runs both.
- **`[error residual]`**: there is no `h1.error`, matching `s4_routing_r2`. §4.4.4 expects it to run.
- **`[error metrics]`**: the built-in metrics hook records nothing; the control records `(missing,false)`.
- The logged stack traces run through `Hook.scala:231` and `Hook.scala:226`, the cited loops.

## Checklist
1. **Level 0 or Level 1 alone? Yes.**
   - The `finallyAfter` skip and both `error`-path skips reproduce at Level 0. They use only the public API (`fromProvider`, `withHook(s)`, `addZioApiHook`, `string`, `stringOrDefault`) and plain user hooks that throw.
   - The exact counterexample reproduces at Level 1. That only holds the evaluation at the library's own `EvaluationProbe` point `BeforeHooks` and interrupts it.
2. **Level 2 or 3?** Not used. There is no state injection and no source patch.
3. **Who sees the wrong outcome?**
   - The built-in `FeatureHook.metrics` (`core/src/main/scala/zio/openfeature/Hook.scala:394-395`, reached through `HookPipeline.scala:111` and `Hook.scala:223`) never gets its `error` call, so the failure is never counted.
   - An API-tier user hook never gets its `finallyAfter` (`HookPipeline.scala:146` and `Hook.scala:228`): the gauge in the test is never decremented.
   - The total-tier caller gets the default instead of the provider's `v1` (`FeatureFlags.scala:163`, `:360`). That part follows the documented "defects propagate" contract, so it supports the finding but isn't the core claim.
4. **Permanent? Yes.** Nothing re-runs a skipped stage. The gauge stays at 3 after the instance's scope closed, and the metrics count is lost. No mask.

## Recommendation
- **Fix.** In `FeatureHook.compose` (`Hook.scala:223-231`), call each hook's `error` and `finallyAfter` separately, keep each result (`.exit`), and carry on to the next hook. The maintainers need to choose what happens once every hook has run:
  - **Re-raise the combined defect.** This keeps the documented "hook defects propagate" contract. A `finallyAfter` defect still fails an evaluation the provider answered.
  - **Catch and log each defect.** This is what §4.4.3's note suggests. The evaluation keeps the provider's answer, but the documented contract changes for these two stages.
- **Keep `before` and `after` as they are.** §4.4.6 requires them to stop at the first failing hook.
- **Tests.** Make `HookDefectSpec.scala:108-119` also check `safe.finallyAfter` and `safe.error`. Add two-hook tests for each of these stages to `HookErrorRoutingSpec`.
- **Docs.** Add a §4.4.3/§4.4.4 row to `docs/spec-compliance.md`, and say in `docs/hooks.md` "Failing hooks" what an `error` or `finallyAfter` defect does.
