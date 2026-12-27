# MC-8

Status: REPRODUCED
Run: zof-evaluation-1

MC-8 is reproduced. Inside a transaction, when an `after` hook dies, the caller gets the default with ERROR/GENERAL, but the transaction keeps the provider's clean value. It reports that value in `TransactionResult` and serves it to the next read as `Cached`. The repro uses only the public API (Level 0) and passed 7 of 7 tests in each of 3 runs.

# MC-8: the transaction records a provider value its caller was never served

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/Evaluator.scala:229-231

## Description
Inside a transaction, the first read of a key is recorded by `evaluateAndCache` (`Evaluator.scala:229-231`). That code runs inside the `evaluate` call at `HookPipeline.scala:91`, so the record is made before any `after` or `error` hook runs.

If an `after` hook then dies, `HookPipeline.scala:122-135` runs `error` and gives `finallyAfter` the default with ERROR/GENERAL. It then re-raises the defect. The total tier (`FeatureFlags.scala:330-341`) serves that default; the typed tier dies. Nothing updates the transaction's record. Two things follow:
- `transactionEvaluations`, `TransactionResult.evaluatedFlags` and `toValueMap` show the provider's value with no error code, for a read whose caller got the default.
- The next read of that key in the block is a cache hit. It returns that value as `Cached` even though no earlier read returned it, and keeps returning it after the flag changes at the provider.

Override reads are recorded the same way (`Evaluator.scala:151-152`), and the repro confirms the same symptom there.

## Trigger scenario
1. Open `transactionEither { … }` with the default `cacheEvaluations = true`.
2. In the block, or in a fiber forked inside it (fiber A in the counterexample), call `resolveOrDefault[String]("k1", "dflt")` with any hook whose `after` throws.
   - The provider answers `v1` cleanly.
   - `v1` is recorded.
   - `after` dies, and the caller gets `dflt` with ERROR/GENERAL.
3. When the block ends, the record and `TransactionResult` say `k1 = v1`, clean, reason `Static`. This violates RecordMatchesServed (`s4_txrecord_bfs1.log`) and, with two after-hook failures, ResultMatchesServed (`s4_txrecord_r2.log`).
4. Variant: a second read of `k1` without the failing hook, after the flag changed to `v2`, returns `v1` labelled `Cached`. So the block saw `dflt` and then `v1`, and the provider's current `v2` is hidden.

The real-run trace `traces/tx_after_defect_cache.ndjson` shows the typed-tier version of the same thing.

## Developer intent
- **Transactions doc:** `docs/transactions.md:3-4, :16, :57-60` promise "the block sees one value per flag", with cached reads "keeping the first read's variant and flag metadata". Lines `:84-85` say a read that got an error code is recorded "with your default as `value` and the error on `resolution` … for an audit, check `resolution.errorCode`".
- **Hooks doc and code comments:** `docs/hooks.md:103-106`, `Hook.scala:137-140` and `HookPipeline.scala:118-121` all say an after-hook failure replaces the resolution. `finallyAfter` receives "the default value with reason `ERROR` and code `GENERAL` … what the total tier serves — rather than the resolution `after` rejected". The transaction keeps, and later serves, the very resolution `after` rejected.
- **Tests and history:**
  - `TypedTierErrorPromotionSpec:211-287` pins "recorded with the code, never served from the cache", but only for provider error codes.
  - `EvaluationInterruptionSpec:183-185` accepts recording before the hooks only for an interruption, where the caller gets nothing.
  - No test or doc covers an after-hook failure inside a transaction. PR #425, which introduced the replacement, says "Only hooks observe the change".
- **Prior reports:** none found. I searched issues and PRs, open and closed, including recently merged ones, and checked the already-filed ranges.

## Reproduction result
Level 0: only the public API.
- **Setup:** the instance comes from `FeatureFlags.fromProvider(..., FeatureFlagsConfig.default.withIsolatedApi.withHooks(...))` over a plain SDK `EventProvider`. The failing hooks are ordinary user `FeatureHook`s.
- **Calls:** `transactionEither`, `resolveOrDefault`, `stringDetails`, `EvaluationOptions.withHook`, `transactionEvaluations`.
- **Not used:** probes, state injection, or any library change.
- **Command:** `JAVA_HOME=…/21.0.5-tem bash repro/test_bugMC-8_after_defect_tx_record.sh` (runs `sbt -batch "core/testOnly zio.openfeature.Mc8AfterDefectTxRecordSpec"` in the worktree at 91bf199).
- **Result:** 7/7 tests passed in each of 3 runs (`repro/MC-8.log`, `MC-8.run2.log`, `MC-8.run3.log`).

Output excerpt:
```
[MC-8] [CE] A read#1, what the caller got:            value=dflt reason=Error errorCode=General variant=none
[MC-8] [CE] transactionEvaluations right after read#1: FlagEvaluation(value=v1, wasOverridden=false, resolution=[value=v1 reason=Static errorCode=none variant=variant-v1])
[MC-8] [CE] A read#2, what the caller got:            value=dflt reason=Error errorCode=General variant=none
[MC-8] [CE] TransactionResult.getEvaluation(k1):      FlagEvaluation(value=v1, wasOverridden=false, resolution=[value=v1 reason=Static errorCode=none variant=variant-v1])
[MC-8] [CE] TransactionResult.toValueMap:            Map(k1 -> v1)
[MC-8] [CE] provider string calls:                  1 (read#2 was a cache hit)
[MC-8] [CE] hook stages:  h1.after(value=v1, reason=Static, dies=true) | h1.error(ProviderError) | h1.finallyAfter(value=dflt, code=General) | h1.after(value=v1, reason=Cached, dies=true) | h1.error(ProviderError) | h1.finallyAfter(value=dflt, code=General)
[MC-8] [CE] BUG RecordMatchesServed: the record holds Some(v1) with no error code; read#1 was served dflt/Some(General)
[MC-8] [CE] BUG ResultMatchesServed: the audit says 'k1: the block was served v1'; both reads were served dflt/dflt with GENERAL
[MC-8] [HIT] read#1 (invocation hook's after dies): value=dflt reason=Error errorCode=General variant=none
[MC-8] [HIT] provider now answers k1 = v2
[MC-8] [HIT] read#2 (no dying hook):                value=v1 reason=Cached errorCode=none variant=variant-v1
[MC-8] [TYPED] read#1 exit:                        failure(die=Some(h1: metrics backend unavailable))
[MC-8] [TYPED] read#2:                             value=v1 reason=Cached errorCode=none variant=variant-v1
[MC-8] [OVR] read served:                       value=dflt reason=Error errorCode=General variant=none
[MC-8] [OVR] TransactionResult.getEvaluation(k1): FlagEvaluation(value=ov, wasOverridden=true, resolution=[value=ov reason=Cached errorCode=none variant=none])
[MC-8] [CTRL-code] OK: the audit says 'k1: the block was served the default dflt (FlagNotFound)', and read#2 re-asked the provider (calls=2)
[MC-8] [CTRL-notx] read#1: value=dflt reason=Error errorCode=General variant=none | read#2: value=v2 reason=Static errorCode=none variant=variant-v2 | calls=2
7 tests passed. 0 tests failed. 0 tests ignored.
== exit status: 0
```

The bug shows on the `[CE]` and `[HIT]` lines. The record says `v1` clean where the controls show what correct looks like:
- **Error-coded read (`[CTRL-code]`):** recorded as `dflt` with its error code.
- **Outside a transaction (`[CTRL-notx]`):** read #2 asks the provider and gets `v2`.

The read sequence matches the counterexample: P forks A inside T1, A reads `k1` on the total tier with client hook h1, the cache misses, `v1` is recorded, the after hook fails, and the caller ends with `dflt/GENERAL`. It goes through the same code path as the finding.

**Checklist**
1. **Level 0 or 1 alone?** Yes, Level 0 (public API, no timing help).
2. **Level 2/3 used?** No, so this item does not apply.
3. **Real consumer:**
   - Code reading the `TransactionResult` returned by `transactionEither` (`FeatureFlagsLive.scala:264-268`, built at `Transaction.scala:99-106`), or `transactionEvaluations` (`FeatureFlagsLive.scala:280-284`), as an audit. Following `docs/transactions.md:84-85`, it concludes the block was served `v1`.
   - The block's own next read, through the cache-hit path at `Evaluator.scala:162-187`. It gets `v1` as `Cached`, a value no earlier read returned, instead of the provider's current `v2`.
4. **Permanent?** Yes. `TransactionResult` is the transaction's final output and nothing revises it. The cache entry lasts for the rest of the block. A hook that fails on every read hides only the stale cache hit; the record mismatch still shows in test 1.

## Recommendation
Make the record follow what the caller was actually served. Two options:

1. **Record after the hooks (preferred).** Move `txState.record` out of `evaluate` (`Evaluator.scala:229-231`, and the override record at `:151-152`) to where the hooks' outcome is known.
   - On an after-hook failure, record the same default/GENERAL resolution that `HookPipeline.scala:126-129` hands `finallyAfter`.
   - That resolution carries an error code, so `getCachedEvaluation` (`Transaction.scala:92-94`) will never serve it, which is what `docs/transactions.md:68` and `:84-85` describe.
   - Keep the interruption case pinned in `EvaluationInterruptionSpec:183-185` explicit.
2. **Keep the early record and overwrite it.** On the after-hook failure branch, a callback that `Evaluator` passes into `runWithHooks` replaces the recorded resolution with the default/GENERAL one.

Add regression tests next to the transaction block in `TypedTierErrorPromotionSpec`. They should cover a total-tier read, an override read and a forked fiber, each showing the record is default/GENERAL, it is never served from the cache, and the next read goes back to the provider.

Files are in `.specular-output`:
- `repro/test_bugMC-8_after_defect_tx_record.scala`
- `repro/test_bugMC-8_after_defect_tx_record.sh`
- `repro/MC-8.log`
- `repro/MC-8.run2.log`
- `repro/MC-8.run3.log`
- `confirmation/MC-8/investigation.md`
- `confirmation/MC-8/confirmation.md`
- `confirmation/MC-8/issue.json` (passes `specular findings validate`)
