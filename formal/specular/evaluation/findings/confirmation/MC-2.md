# MC-2

Status: REPRODUCED
Run: zof-evaluation-1

I reproduced MC-2 through the public API with no timing help or code changes (Level 0). It is a real defect: inside one transaction, the same flag returned two different values, and the `TransactionResult` handed back to the caller holds only the later one.

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium. The trigger is narrow (one key read as two unrelated types, plus a flag change mid-block), but a documented guarantee breaks with no error and the audit result is wrong.
- **Location**: core/src/main/scala/zio/openfeature/internal/Evaluator.scala:231

## Description
Inside a transaction, reading a key as a type its cached entry can't serve (String vs Boolean, `Evaluator.scala:173-175`) sends the read to `evaluateAndCache` (`:188-191`). That call records the provider's answer over the existing entry without checking it (`:231` → `Transaction.scala:79`; the map is keyed by flag key only).
- The cross-type answer is usually `TYPE_MISMATCH`, and an entry with an error code is never served (`Transaction.scala:93`).
- If the provider converts the value instead, the original type still can't be served from the other type's value (`servableAs`).

Either way, the next read of the original type calls the provider again. This contradicts `docs/transactions.md:57-60`: "The block sees one value per flag even if the flag changes meanwhile."

## Trigger scenario
Inside `ff.transaction()`, with default caching:
1. `string("k1")` gets `v1` from the provider, and it is cached.
2. `boolean("k1")` misses the cache, gets `TYPE_MISMATCH` from the provider, and that answer is recorded over the String entry. On the typed tier the caller handles the error; the total tier just returns the default.
3. The flag changes to `v2` at the provider (anywhere between step 1's answer and step 4's call).
4. `string("k1")` gets `v2` (reason `Static`, not `Cached`).
5. `TransactionResult` reports `k1 = v2`.

This is the counterexample's sequence in `s1_crosstype_bfs1.log`: Str read, `MCChangeFlag`, Bool read with `TYPE_MISMATCH` recorded, Str read gets `v2`. That violates `TxReadConsistency`, and `ResultMatchesServed` in `s1_crosstype_r2.log`. The real-run trace `traces/tx_crosstype_read.ndjson` shows the same.

## Developer intent
- **What the docs promise:** `docs/transactions.md:3-4` and `:57-60` promise one value per flag for the whole block. `:66-71` says a cross-type read "go[es] to the provider" and an error-coded answer is "recorded but never served". Nothing says the cross-type read replaces the cached value or sends later same-type reads back to the provider.
- **Code comment:** the one at `Transaction.scala:85-91` was written for #388, a key whose only read failed. It doesn't cover a key that already holds a served value.
- **History:** `f86ea1c` (#681, fixing #639) added `servableAs`, which is what routes this read to the provider. Neither that issue nor the commit mentions the overwrite.
- **Existing tests:** `TransactionCrossTypeReadSpec:69-79` and `TransactionCustomTypeSpec:202-213` stop after the cross-type read. No test reads the original type again.
- **Prior reports:** none. I searched upstream `EtaCassiopeia/zio-openfeature` issues (all states, 11 keyword queries, plus the already-filed #1096-1111, #1123-1142, #1147, #1148) and PRs (the latest 60, through #1155 merged 2026-12-22, plus keyword searches). No commit after the pinned SHA touches `Transaction.scala`, `Evaluator.scala` or `docs/transactions.md`. #639 is the opposite problem: a cross-type value wrongly served from the cache.

## Reproduction result
**PASS: triggered at Level 0, the same in all three runs.**
- The specs sit in package `specular.repro.mc2`, outside `zio.openfeature`, so nothing `private[openfeature]` can compile there.
- Instances come from `FeatureFlags.fromProvider(p, FeatureFlagsConfig.default.withIsolatedApi)`.
- Providers are the OpenFeature SDK's own `InMemoryProvider` (changed with its public `updateFlag`) and the repo's `HoconProvider` (changed with its public `reload()`).
- Each case is a single sequence on one fiber, with no timing dependence.

Command (worktree at 91bf199, JDK 21.0.5):
```
bash repro/test_bugMC-2_crosstype_read.sh
# → (cd worktree && timeout 3000 sbt -batch ... "core/testOnly specular.repro.mc2.BugMC2CrossTypeReadSpec" "extras/testOnly specular.repro.mc2.BugMC2CrossTypeReadHoconSpec")
```
Output (verbatim from `repro/MC-2.log`):
```
[MC-2][control String,String] read1 String=v1 [reason=Static] | flag -> v2 | read2 String=v1 [reason=Cached] | TransactionResult(k1)=v1 [reason=Static] | after the block String=v2
[MC-2][control Int,Long,Int] read1 Int=7 [reason=Static] | read2 Long=7 [reason=Cached] | flag -> 8 | read3 Int=7 [reason=Cached] | TransactionResult(n)=7 [reason=Static] | after the block Int=8
[MC-2][BUG typed] read1 String=v1 [reason=Static] | read2 Boolean=Left(TypeMismatch(k1,Boolean,flag k1 is not of expected type)) | flag -> v2 | read3 String=v2 [reason=Static] (documented: v1 [reason=Cached]) | TransactionResult(k1)=v2 [reason=Static]
[MC-2][BUG total] read1 String=v1 [reason=Static] | flag -> v2 | read2 Boolean=false [reason=Error, errorCode=TypeMismatch] | read3 String=v2 [reason=Static] (documented: v1 [reason=Cached]) | TransactionResult(k1)=v2 [reason=Static]
[MC-2][BUG reverse] read1 Boolean=true [reason=Static] | read2 String=Left(TypeMismatch(k1,String,flag k1 is not of expected type)) | flag -> false | read3 Boolean=false [reason=Static] (documented: true [reason=Cached]) | TransactionResult(k1)=false [reason=Static]
5 tests passed. 0 tests failed. 0 tests ignored.
[MC-2][hocon control Boolean,Boolean] read1 Boolean=true [reason=Static] | config -> false | read2 Boolean=true [reason=Cached] | TransactionResult(k1)=true [reason=Static] | after the block Boolean=false
[MC-2][hocon BUG no error code] read1 Boolean=true [reason=Static] | read2 String=true [reason=Static] | config -> false | read3 Boolean=false [reason=Static] (documented: true [reason=Cached]) | TransactionResult(k1)=false [reason=Static]
2 tests passed. 0 tests failed. 0 tests ignored.
== exit status 0
```
- **Where the bug shows:** in the four `BUG` lines, `read3` returns the provider's new value with `reason=Static`, and `TransactionResult` holds only that value.
- **What correct looks like:** the controls use the same provider and the same flag change. The re-read keeps the first value with `reason=Cached`, and the flag really did change outside the block.
- **No error code needed:** the `HoconProvider` case shows the overwrite happens even when the cross-type answer succeeds. So the root cause is the unconditional `record` at `:231`, not only the error-code filter.

Checklist:
1. Level 0 alone triggered it: **yes**.
2. Not applicable; no state injection or source change was used.
3. Two real callers see a wrong outcome:
   - The transaction block's reads (`FeatureFlags.stringDetails`/`string`/`resolveOrDefault`/`booleanDetails`, `FeatureFlags.scala:34-140,216-230` → `FeatureFlagsLive.scala:207-223`) are served `v2` where the docs promise `v1`.
   - The caller of `FeatureFlags.transaction` (`FeatureFlagsTransactions.scala:15-22` → `FeatureFlagsLive.scala:264-268` → `Transaction.scala:99-106`) gets a `TransactionResult` that reports only `v2`.
4. **Permanent.** Nothing restores the first value, and the result built when the block ends keeps the later one. The observations were taken after the block closed. No safeguard masks it.

## Recommendation
When a read missed only because of its type, it shouldn't replace an entry that same-type reads can still use. In the `Left(reason)` branch (`Evaluator.scala:188-191`), still call the provider, but only record when the key has no entry or only an error-coded one (for example, a `TransactionState.record` variant that keeps an entry with no `errorCode`). The cache and `TransactionResult` then both keep the first value served.

The cost is that a cross-type `TYPE_MISMATCH` stops showing in `evaluatedFlags` once the key has a served value. If that audit detail matters, store the cross-type answer next to the entry (one per type) instead of over it. Add regression tests for the four BUG cases, and add a line to the "Caching details" section of `docs/transactions.md`.

Files are in `.specular-output/`:
- `repro/test_bugMC-2_crosstype_read.sh` (runner)
- `repro/test_bugMC-2_crosstype_read.scala` (core spec)
- `repro/test_bugMC-2_crosstype_read_hocon.scala` (HOCON spec)
- `repro/MC-2.log`, `repro/MC-2.run1.log`, `repro/MC-2.run2.log`
- `confirmation/MC-2/investigation.md`
- `confirmation/MC-2/confirmation.md`
- `confirmation/MC-2/issue.json` (`specular findings validate` reports `"valid": true`)

The worktree was left clean.
