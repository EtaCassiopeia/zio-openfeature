# CR-D-8

Status: REPRODUCED
Run: zof-evaluation-1

# CR-D-8: the metrics hooks count one evaluation twice when an earlier-registered hook dies in `after`

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium (as filed). The error is visible to users but limited to telemetry, and it needs a bug in another hook plus a particular registration order.
- **Location**: core/src/main/scala/zio/openfeature/Hook.scala:391-395 (same shape in `metricsDetailed`, :419-423; triggered from core/src/main/scala/zio/openfeature/internal/HookPipeline.scala:129-131)
- **Reproduction test**: `repro/test_bugCR-D-8_metrics_double_count.scala`, run by the `.sh` next to it; Level 0

## Description

`FeatureHook.metrics` reports a success from `after` and a failure from `error`, and keeps no record of having already reported. When another hook dies in `after`, the pipeline runs `error` over every applicable hook, including a metrics hook whose `after` has already run. One evaluation is then counted as both a success and a failure, although the caller got the default or the defect.

The pipeline itself is correct: OpenFeature 4.4.5 requires `error` to run here. The defect is in the two metrics hooks, which break their own contract in `docs/hooks.md:73-74`: "calls you once per evaluation … `success` is false whenever the `error` stage ran".

## Trigger scenario

1. The application registers hook X, then the metrics hook (later in API → client → invocation order).
2. X has an ordinary bug in `after`. The repro uses a cast that throws on a Boolean flag, which the scaladoc at `Hook.scala:71-75` warns about.
3. A flag resolves cleanly. `after` runs in reverse order, so the metrics hook reports `success=true`, then X throws.
4. The pipeline runs `error` over all hooks, and the metrics hook reports `success=false`.

In the opposite order the metrics hook reports once. The docs' own registration example uses that safe order.

## Developer intent

- **The "once" contract is deliberate.** PR #823, which corrected misleading docs, added the sentence about `success`.
- **The same symptom was already treated as a bug.** Issue #246 reported a `FLAG_NOT_FOUND` "counted as both a success and a failure". PR #284 fixed it, and `HookErrorRoutingSpec.scala:340-350` pins it. That was the error-code path, which is still correct.
- **This path came later.** PR #425 (for #422) added the `error` run after an `after` defect. Neither mentions the metrics hooks, and no test covers the combination. The change is in the tags v1.2.0 to v2.2.1; I read that from the tags and did not run those releases.
- **A hook that throws is a supported case**, described in `docs/hooks.md:103-106`.
- **No prior report exists.** I searched every upstream issue, PR and comment. Upstream `main` at 9435c98 has the same hook code and docs, so it is not fixed.

## Reproduction result

**Level 0:** the test uses only the public API, from outside the library's package, with the SDK's own `InMemoryProvider`. Three runs gave identical observations.

Command: `JAVA_HOME=<JDK 21> timeout 300 bash repro/test_bugCR-D-8_metrics_double_count.sh` (output in `repro/CR-D-8.log`)

```
== source 91bf199bad40bdc3ef1d346d8cbdd57f82cbeb2c, 0 modified files under core/src/main
== OpenJDK Runtime Environment Temurin-21.0.5+11 (build 21.0.5+11-LTS)
[...]
[both client hooks (config)] caller got false; callback calls: [new-ui success=true | new-ui success=false]
    - both client hooks (config)
      ✗ There was a difference
        Expected
        Vector("new-ui success=false")
        Diff -expected +obtained
        Vector(
          0 = "new-ui success=false" → "new-ui success=true",
          1 = "new-ui success=false"
        )
[...]
[100 evaluations] 100 served the default; success=100 failure=100 total=200
[...]
[documented callback] new-ui took 0 ms (success = true)
[documented callback] new-ui took 0 ms (success = false)
[...]
[no failing hook] caller got true; callback calls: [new-ui success=true]
[metrics registered before the failing hook] caller got false; callback calls: [new-ui success=false]
[the docs' registration: metrics as a ZIO API hook] caller got false; callback calls: [new-ui success=false]
[a hook dies in `before`] caller got false; callback calls: [new-ui success=false]
[error-code answer (#246, fixed)] caller got false; callback calls: [missing success=false]
[recommended fix: report from finallyAfter] caller got false; callback calls: [new-ui success=false]
[recommended fix, no failing hook] caller got true; callback calls: [new-ui success=true]
7 tests passed. 10 tests failed. 0 tests ignored.
```

- **What shows the bug:** each `callback calls` line with two entries is one evaluation reported twice. Expected is one call with `success=false`.
- **Effect on counters:** 100 failed evaluations are counted as 200, half of them successes.
- **Coverage:** the 10 failing tests cover client, API and invocation hooks, `compose`, both tiers, a transaction override and `metricsDetailed`. All 7 controls pass.
- **Existing specs:** `HookErrorRoutingSpec`, `HookOrderPropertySpec`, `HookSpec` and `CoreApiTidySpec` all pass at this SHA, so the suite does not catch this.

**Checklist**
1. Level 0 or 1 alone triggered it: **yes** (Level 0).
2. State injection or source patch: not used.
3. Who sees the wrong outcome: the application's callback, called at `Hook.scala:392` and again at `:395`. The documented callback (`examples/docs/src/main/scala-3/snippets/Hooks.scala:48-50`), copied into the test, logs both lines for one evaluation.
4. Permanent: **yes**. The calls were read after the instance's scope had closed, and nothing retracts a report. I found no safeguard that masks it.

**Build route:** not sbt. The script compiles this worktree's `core/src/main` directly with the Scala 3.3.9 compiler and the build's dependency versions.

## Recommendation

Fix the two metrics hooks, not the pipeline. Record the outcome and elapsed time in `HookData` during `after` and `error`, then report once from `finallyAfter`. Report a success only when `finallyAfter` received details.

I checked this shape with a hook written against the public API. It reports once here, once in the normal case, and nothing when interrupted. It also fixes a related gap: today, an evaluation interrupted during another hook's `after` has already been reported as a success, although the docs say it reports nothing.

- **Trade-off:** if a hook registered after the metrics hook dies in `finallyAfter`, nothing is reported; today that evaluation is reported.
- **Tests to update:** five in `HookSpec` and one in `CoreApiTidySpec` call the stages by hand and would also need to call `finallyAfter`.
- **Smaller alternative:** skipping `error` once `after` has reported gives one call, but with `success=true` for a failed evaluation, which still breaks the documented contract.
- **Regression test:** add it next to `HookErrorRoutingSpec.scala:340-350`.
- **Workaround until fixed:** register the metrics hook before any hook that might throw.

`issue.json` is written and passes validation. The supporting notes are in `investigation.md` and `fix_edge_cases.scala`/`.log`.
