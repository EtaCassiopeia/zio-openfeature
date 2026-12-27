# MC-1

Status: REPRODUCED
Run: zof-evaluation-1

MC-1 is a real bug. In the pinned code, two fibers of one transaction that read the same not-yet-cached key are served different values, and the transaction's result keeps only whichever recorded last. I reproduced it through the public API alone: the control passed, all five trigger tests reproduced the bug, and that held on 4 of 4 full runs (three on JDK 21.0.5, one on 17.0.13).

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: High
- **Location**: core/src/main/scala/zio/openfeature/internal/Evaluator.scala:162
- **Reproduction test**: `repro/test_bugMC-1_tx_concurrent_miss.sh`, which runs `repro/test_bugMC-1_tx_concurrent_miss.scala`. Level 0 was enough to trigger it; Level 1 tests replay the exact counterexample order deterministically.

## Description
Inside a transaction, reading a key that is not cached yet takes three separate steps:
1. Look up the cache (`Evaluator.scala:162`).
2. Call the provider (`Evaluator.scala:229`).
3. Record the answer (`Evaluator.scala:231`). `TransactionState.record` is a plain `Ref.update` that replaces any existing entry (`Transaction.scala:79`).

Nothing reserves the key before the provider call, and nothing re-checks the cache before recording or answering.

Fibers forked inside the block share the same transaction state (`FeatureFlagsState.scala:33`), and the docs present this as normal use (`docs/transactions.md:111-114`). So two fibers reading the same uncached key both miss, both call the provider, and both record; the second record replaces the first.

If the flag changes between the two calls, or the two reads use different contexts (the cache is keyed by flag key only), the fibers get different values. Every later read in the block, including the first fiber's own, gets the last writer's value. The returned `TransactionResult` (`FeatureFlagsLive.scala:267`) holds only that value.

## Trigger scenario
The counterexample `s1_txcache_bfs1.log` (37 states), which the Level 1 probe test reproduces step for step:
1. P opens transaction T1 and forks A and B.
2. A misses the cache, calls the provider, and has `v1` in hand but has not recorded it (states 5-17).
3. The flag changes to `v2` (state 20).
4. B looks up the cache and misses, because A has not recorded yet (states 18-24).
5. A records `v1` (state 25).
6. B's provider call returns `v2`, and B records it, replacing `v1` (states 26-34).
7. A is served `v1` and B is served `v2` (states 36-37).

The second counterexample, `s1_txcache_r2.log`, ends with the result holding `v2` while A was served `v1`. The recorded real trace `traces/tx_concurrent_miss.ndjson` shows the opening fiber's own two reads returning `v1`, then `v2`.

Two Level 0 shapes trigger it with no hooks, probes or latches:
- **Different contexts:** `ZIO.foreachPar` over two users, each read wrapped in `withContext`, against a provider with a targeting rule and 200 ms latency.
- **Flag change:** the block forks a background read, keeps working while the flag is updated, then reads the flag itself; the provider has 1 s latency.

## Developer intent
- **The contract:**
  - `docs/transactions.md:3-4`: "cache each flag so every read sees the same value".
  - `:57-60`: "The block sees one value per flag even if the flag changes meanwhile".
  - `:67`: "a second read with a different context gets the cached value".
  - `:111-114`: forked fibers use the transaction's cache.
- **The documented use:** the doc example `Transactions.scala:125-131` runs `ZIO.foreachPar` inside a transaction.
- **Nothing accepts the divergence:**
  - No comment, commit or test does.
  - Every cache test is sequential.
  - The two forked-fiber tests only check that a forked fiber inherits the transaction.
- **Tracker search** (`EtaCassiopeia/zio-openfeature`): I searched issues and PRs in every state, the 40 most recently merged PRs through #1153, and the excluded ranges.
  - Nothing reports this mechanism.
  - #1082, the request for this modeling run, lists it only as a hypothesis to check and says "Nothing is broken". That is awareness, not a filed report.
  - Upstream `main` has no commit to `Evaluator.scala` or `Transaction.scala` since 2026-12-01, so it is unfixed.

## Reproduction result
Command: `bash repro/test_bugMC-1_tx_concurrent_miss.sh`, with `JAVA_HOME` set to JDK 21.0.5. It runs `timeout 1200 sbt -batch "testkit/testOnly zio.openfeature.testkit.TxConcurrentMissReproSpec"` in the worktree at `91bf199`, then removes the copied spec, leaving the worktree clean. From `repro/MC-1.log`:

```
java: openjdk version "21.0.5" 2024-10-15 LTS
[MC-1][control-sequential] read1=v1 read2=v1 (reason Cached) result(k1)=Some(v1) providerCalls=1  => contract holds when the reads do not overlap
[MC-1][L0-contexts] sequential block: served=List(on, on) result(k1)=Some(on) providerCalls=1 (documented: one value per flag)
[MC-1][L0-contexts] foreachPar block: served=List(on, off) result(k1)=Some(off) providerCalls=2 entries=1  => TxReadConsistency VIOLATED, ResultMatchesServed VIOLATED
[MC-1][L0-latency] run 1: forked read served=v1, block's own read served=v2, later read=v2, result(k1)=Some(v2), providerCalls=2, provider read=List(v1, v2)
[MC-1][L0-latency] runs where one transaction served two values for k1: 3/3
[MC-1][L1-park] A in provider=true; P read#1=v1 (reason TargetingMatch); A served=v2; P read#2=v2 (reason Cached); result(k1)=Some(v2); providerCalls=2  => the block saw 2 values for k1 (contract: 1)
[MC-1][L1-probe-CE] probe points in order: A:ContextMerged A:BeforeHooks A:TransactionLookup A:StatusGate A:CallForked A:CallReturned A:Decoded A:GateRechecked B:ContextMerged B:BeforeHooks B:TransactionLookup B:StatusGate A:AfterHooks B:CallForked B:CallReturned B:Decoded B:GateRechecked B:AfterHooks B:FinallyAfter A:FinallyAfter A:ContextMerged A:BeforeHooks A:TransactionLookup A:AfterHooks A:FinallyAfter
[MC-1][L1-probe-CE] cache when B missed=None, after A's record=Some(v1), after B's record=Some(v2); A served=v1, B served=v2, A's later read=v2, result(k1)=Some(v2), providerCalls=2  => TxReadConsistency VIOLATED, ResultMatchesServed VIOLATED
[MC-1][L1-probe-interrupt] B served=v2; cache after B=Some(v2); cache after interrupted A's record=Some(v1); A interrupted=true; later read=v1; result(k1)=Some(v1)  => the result holds a value no completed read in the block was served
6 tests passed. 0 tests failed. 0 tests ignored.
exit status: 0
```

All 6 tests passed in every run: three on JDK 21.0.5 (`repro/MC-1.log`, `MC-1.run2.log`, `MC-1.run3.log`) and one on JDK 17.0.13 (`MC-1.jdk17.log`). The latency test diverged 3/3 times in every run. In run 3 the parallel-contexts result kept `on` instead of `off`: which fiber writes last varies, and either way the result disagrees with one fiber.

The correct behaviour is one value per key per transaction, as the sequential control shows. Instead:
- **Parallel contexts:** the reads were served `on` and `off`.
- **Parked call:** the opening fiber's own two reads returned `v1`, then `v2`, the second marked `Cached`.
- **Probe:** the order matches the counterexample, with the cache empty when B missed.
- **Interrupted read:** the result holds a value no completed read was served.

**Checklist:**
1. **Did Level 0 or Level 1 alone trigger it? Yes.** The Level 0 tests use only `FeatureFlags.fromProvider` with an isolated API, `transactionEither`, `fork`/`foreachPar` and `withContext`. The Level 1 tests add timing control only (a provider that parks its first call, and holds through the library's own `EvaluationProbe` hook); no main code changed.
2. **Level 2 or 3 used?** No, not applicable.
3. **Who sees the wrong outcome:**
   - The block's own code gets different values from `FeatureFlags#string` (`FeatureFlags.scala:106-112` → `Evaluator.scala:455`).
   - The caller of `transactionEither`/`transaction` gets a `TransactionResult` (`FeatureFlagsLive.scala:267` → `Transaction.scala:99-106`) whose value for the key was not served to one of the reads.
4. **Permanent or masked? Permanent.** Nothing reconciles the entry. Every later read gets the last writer's value (`A's later read=v2`, `P read#2=v2`), and the result is returned as is. Nothing masks it.

## Recommendation
- **Minimal fix:** in `evaluateAndCache` (`Evaluator.scala:221-232`), replace the unconditional `record` with a `Ref.modify`. If the key already has a usable entry (no error code, readable as this type), keep it and serve it as a `Cached` hit; otherwise store the new answer. The first record then wins, every read gets the same value, and the result matches what was served. With different contexts this gives the documented sequential behaviour. The cost is one wasted provider call per race.
- **Stronger fix:** let only one fiber per key call the provider. The first fiber to miss stores a placeholder in the transaction's map, and concurrent readers wait for its answer. The placeholder must be removed if that fiber fails or is interrupted before recording, so waiters retry instead of hanging.
- **Regression tests:** add the `L1-probe-CE`, `L1-park` and `L0-contexts` scenarios as contract assertions in `TransactionSpec` or `TransactionCachedDetailsSpec`.
- **Alternative:** if divergent values are intended, the docs (`transactions.md:3-4`, `:57-60`, `:111-114`) and the `TransactionResult` contract would need to say so.

The full write-up is `confirmation/MC-1/confirmation-MC-1.md`, and the Phase 1 record is `investigation.md` beside it. `confirmation/MC-1/issue.json` passes `specular findings validate`. No repair request was needed.
