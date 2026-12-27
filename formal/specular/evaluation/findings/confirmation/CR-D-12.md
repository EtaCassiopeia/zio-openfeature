# CR-D-12

Status: REPRODUCED
Run: zof-evaluation-1

# CR-D-12: A codec that throws during evaluation skips the `error` hook stage

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/HookPipeline.scala:91-103
- **Reproduction test**: `repro/test_bugCR-D-12_codec_defect_skips_error_stage.scala` (with a `.sh` runner), Level 0
- **Persistent record**: `confirmation/CR-D-12/issue.json` (validated)

## Description
If a `FlagType`'s `decode` or `encode` throws during an evaluation, the `error` hook stage never runs. `runHookPipeline` attaches that stage with `tapBoth`, whose failure handler in ZIO 2.1.27 only sees typed failures. A throw is a defect, so it bypasses the handler.

Defects in the `before` and `after` stages each have their own branch that runs `error` (`:76-83`, `:122-138`). `evaluate` has none.

The built-in `metrics`, `metricsDetailed` and `logging` hooks report failures only from `error`, so they miss the evaluation on both tiers. `*OrDefault` callers still get their default, which makes the failure easy to overlook.

The finding needs two corrections:
- **`finallyAfter` getting `None`:** this is wrong only where the provider had answered, which is 3 of the 6 throw sites. For the others, `docs/hooks.md:21` promises `None`.
- **Other sources:** a user codec is not the only one left. A `null` attribute value also dies inside `evaluate` (`ContextConverter.scala:50`), though that is misuse of `null`.

## Trigger scenario
1. An application defines `FlagType.mapped[Percent, Int]("Percent", Percent(0))(Percent(_), _.n)`, where `Percent` requires 0 to 100. It also registers `FeatureHook.metrics`.
2. Someone changes the flag in the provider from 50 to 150.
3. Every read now throws in `decode`. `*OrDefault` callers get `Percent(0)`, typed callers die, and the metrics callback is never called.

`mapped` takes a plain `B => A`, so throwing is the only way that function can reject a value. The test also covers:
- decoding an object answer
- decoding a transaction cache hit (`Evaluator.scala:174`)
- decoding a transaction override (`Evaluator.scala:208`)
- encoding a recorded answer (`Transaction.scala:78`)
- encoding the caller's default

## Developer intent
**For the finding**
- Comments in the same function say a defect "is abnormal execution" that runs `error` (`HookPipeline.scala:71-72`, `:118-119`).
- `docs/evaluating.md:180-181` says: "A defect absorbed by the total tier is a bug, so it is logged with its cause even under `Off`. Hooks and metrics see every evaluation whatever the policy."
- The gap looks like a wrong assumption. `TotalEvaluationDefectSpec.scala:9-10` says the real pipeline "can never produce a defect".

**Against it**
- `decode` returns an `Either`, so a hand-written instance that throws breaks its own signature.
- `FallbackLogLimiter.scala:11-12` calls the log line "the only place it surfaces", so its author knew hooks don't see these defects.
- I found nothing saying that hooks should miss them, or that a codec must not throw.

**Prior reports:** I searched all 1155 issues and PRs, including closed and merged ones, with their comments. None reports this as a bug, and upstream has not changed the file since 2026-11-03. The closest are [#632](https://github.com/EtaCassiopeia/zio-openfeature/issues/632) and [#659](https://github.com/EtaCassiopeia/zio-openfeature/issues/659). Both are provider-value bugs that were fixed elsewhere and mention the skipped stage as a consequence.

**`NEW` is a judgement call.** #632's triage comment does describe the `tapBoth` gap. If you count that as a prior report, the novelty becomes `KNOWN` (unfixed) and the verdict `DROPPED`.

## Reproduction result
**PASS at Level 0.** The test uses only the public API, the SDK's own `InMemoryProvider` and unmodified sources at `91bf199`. Run from `.specular-output`:

```
timeout 500 repro/test_bugCR-D-12_codec_defect_skips_error_stage.sh > repro/CR-D-12.log 2>&1
```

Excerpts from `repro/CR-D-12.log`:

```
source: 91bf199bad40bdc3ef1d346d8cbdd57f82cbeb2c, 0 local changes; build: unmodified
...
  the same bad value (150), rejected with a Left
      caller          was served (SafePercent(0), Error, TypeMismatch)
      hook stages     before -> error(TypeMismatch) -> finallyAfter(SafePercent(0), Error, TypeMismatch)
      metrics calls   1 (success = false), metricsDetailed 1, logging error lines 1
...
  decode of the provider's answer (scalar): the flag is 150, Percent requires 0 to 100 [typed tier]
      caller          DIED with java.lang.IllegalArgumentException: requirement failed: a percentage is 0 to 100, got 150
      hook stages     before -> finallyAfter(None)
      metrics calls   0, metricsDetailed 0, logging error lines 0
      thrown under    ClientEvaluator.scala:108 <- Evaluator.scala:325
  decode of the provider's answer (scalar): the flag is 150, Percent requires 0 to 100 [total tier]
      caller          was served (Percent(0), Error, General)
      hook stages     before -> finallyAfter(None)
      metrics calls   0, metricsDetailed 0, logging error lines 0
      thrown under    ClientEvaluator.scala:108 <- Evaluator.scala:325
...
== A live flag is changed from 50 to 150: 500 reads before, 500 after
  codec returns Left:        callers served the default 500 times; metrics saw success 500, failure 500: failure rate 50.0%
  codec throws:              callers served the default 500 times; metrics saw success 500, failure 0: failure rate 0.0%

== Result
  evaluations that failed because a codec threw                         12 of 12
  ... whose `error` stage never ran                                     12 of 12
  ... that metrics, metricsDetailed and logging all missed              12 of 12
  ... `finallyAfter` got None although the provider had answered        6 of 6
  controls hold: true
  BUG REPRODUCED
exit code: 0
```

- **Lines that show the bug:** `before -> finallyAfter(None)` with 0 metrics calls, and `failure 0` after 500 failed reads.
- **Expected:** what the `Left` control shows for the same value, which is `error` running and one failure reported per read.
- **Controls:** all eight hold, including a provider that throws, a timeout, hook defects and interruption.
- **Repeatability:** 20 further runs gave identical output.
- **Cause check:** the same test against a copy of `HookPipeline.scala` with the missing branch added gives 0 of 12 (`repro/CR-D-12-control.log`).
- **Existing specs:** 16 hook-related specs (195 tests) pass on both the original and the patched build, so none of them covers this gap.

**Not covered**
- I built with the Scala 3.3.9 compiler directly, not with sbt.
- Scala 2.13 was not built.
- The full spec tree was not compiled; only those 16 specs ran.

## Recommendation
Give `evaluate` the same branch the `after` stage has. On a defect:
1. Set the `ERROR`/`GENERAL` details for `finallyAfter`.
2. Run `error` with `ProviderError(defect)`.
3. Re-fail with the original cause.

Typed failures and interruption should pass through unchanged. This is the change tested in the cause check (`confirmation/CR-D-12/notes/patch_pipeline.py`). Add throwing `decode` and `encode` cases on both tiers to `HookErrorRoutingSpec`, and correct the comment in `TotalEvaluationDefectSpec`.

A separate option is to turn a codec throw into `TypeMismatch`, in line with the policy stated in #360. That would also stop typed callers from dying, but it changes what they see and would not cover other throws. I have not tested it.

## Checklist
1. **Level 0 or Level 1 alone?** Yes, Level 0. The reproducing cases need no timing help.
2. **Injected pre-condition?** Not applicable: no state injection or source patch was used to trigger it.
3. **Who observes the wrong outcome?** `FeatureHook.metrics` (`Hook.scala:394-395`), and through it the application's callback: 500 failed reads, 0 reported. `metricsDetailed` (`:422`) and `logging` (`:254`) miss them too.
4. **Permanent or masked?** Permanent. Counts were read after the instance had closed, and nothing replays the stage. The total tier logs the defect, by default at most once per flag per minute, but that line never reaches a hook.
