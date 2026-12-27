# MC-3

Status: REPRODUCED
Run: zof-evaluation-1

MC-3 is a real bug, reproduced at Level 0 (public API only, normal operations): a fiber forked inside a transaction keeps that transaction after the block has returned.

- **Source**: MC
- **Novelty**: NEW. I searched the upstream tracker (EtaCassiopeia/zio-openfeature), issues and PRs in all states, including merges through #1153 on 2026-12-22.
  - #436 / PR #480 is the same shape at a different site: event-handler fibers the library forks itself, fixed there by `EventBridge.detached`. It does not cover fibers that user code forks.
  - #1082 is this run's modeling-task issue. It raises the scenario as a question and says "Nothing is broken"; it is not a bug report.
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:266
- **Reproduction test**: `repro/test_bugMC-3_fork_outlives_tx.scala`, run by `repro/test_bugMC-3_fork_outlives_tx.sh`. Escalation level 0.
- **Persistent record**: `confirmation/MC-3/issue.json` (`specular findings validate` reports `"valid": true`). The Phase 1 record is in `confirmation/MC-3/investigation.md`.

## Description
- **Root cause**:
  - `transactionRef` is `FiberRef.make[Option[TransactionState]](None)` (`internal/FeatureFlagsState.scala:33`). By default, every fork copies the parent's value.
  - `transactionEither` runs the block under `state.transactionRef.locally(Some(txState))(zio)` and then takes the result with `txState.toResult` (`FeatureFlagsLive.scala:264-268`).
  - `locally` resets only the fiber that opened the transaction.
- **Effect**: a fiber forked inside the block keeps `Some(txState)` for its whole life, and `TransactionState` has no "closed" state. After the block returns, every place that reads the ref still sees the transaction:
  - flag evaluation (`Evaluator.scala:132-133`);
  - the nested-transaction check (`FeatureFlagsLive.scala:251-260`);
  - `inTransaction` and `transactionEvaluations` (`:271-284`);
  - the context merge (`Evaluator.scala:70-71`). I did not test this one separately.
- **What that fiber gets wrong**:
  - It is served the finished transaction's overrides, and its cached values even after the provider has changed.
  - Its reads are recorded into a transaction whose `TransactionResult` was already returned, so they appear in no result.
  - It reports `inTransaction = true` and `transactionEvaluations = Some(...)`.
  - Its own `transaction(...)` fails with `NestedTransactionNotAllowed`. Under `NestedPolicy.Reuse` it runs inside the finished transaction and ignores its own overrides.

This contradicts `docs/architecture.md:54`, which gives a transaction's scope as "the transaction block", and the outside-a-transaction column of `docs/transactions.md:126-130`.

## Trigger scenario
1. Fiber P runs `transaction(overrides = Map("k1" -> "ov"))`. Inside the block it reads k2 (`v2` from the provider; recorded and cached).
2. Still inside the block, P forks C, which waits on a `Promise`.
3. The block returns T1 with `evaluatedFlags = {k2}`. On P, `inTransaction` is false.
4. The provider changes k2 to `v2-new`, then P releases C.
5. C, now running after the block, reads flags, checks the transaction state, and opens its own transaction.

A realistic version: a request handler wrapped in a per-request transaction (the middleware use `docs/transactions.md:100-101` describes) starts a background job with `forkDaemon`.

This matches the counterexample `spec/output/s2_txscope_bfs1.log`: State 2 P opens T1, State 5 P forks C, State 8 T1's block closes, and State 14 shows C using T1's override after that (`lateUses = {[f |-> "C", tx |-> "T1", use |-> "override"]}`). It also matches the real-run trace `traces/tx_fork_outlives_block.ndjson`, seq 6-20.

## Developer intent
**Evidence that this behaviour is unwanted:**
- `docs/architecture.md:53-54` scopes `withContext` to "the fiber and its children" but a transaction to "the transaction block".
- `docs/transactions.md:113-114` says forks "record their reads in it". C's late reads go into no `TransactionResult`.
- `FeatureFlags.scala:425` says `transactionEvaluations` is `None` "when this fiber is not inside a transaction at all".
- `internal/EventBridge.scala:369-372`: "A handler outlives the call that registered it, so it must not carry that call's transaction (whose overrides it would keep applying, and whose finished state it would keep recording into)".
- `CHANGELOG.md:1595-1599` and #436 call this exact behaviour a bug for library-forked handlers. The #436 test plan says: "Finished transaction stays finished … the handler fiber's `inTransaction` is `false`".

**Context, not counter-evidence:**
- `NestedPolicy.scala:3-4` and `CHANGELOG.md:1924-1925` say forks inherit the transaction; that describes forks during the block.
- No test covers a fork still running after the block. `TransactionEvaluationsSpec.scala:122-128` and `TransactionReentrancySpec.scala:184-192` both join their forks inside the block.

## Reproduction result
**Setup**:
- **Public API only**: the spec compiles in package `mc3repro`, outside `zio.openfeature`, so nothing `private[openfeature]` can compile.
- **Instance**: `FeatureFlags.fromProvider(p, FeatureFlagsConfig.default.withIsolatedApi)` over the SDK's `InMemoryProvider`.
- **Ordering**: `Promise` latches only. No probes, failpoints, sleeps or source patch.
- **Versions**: source 91bf199 with no main-code change, JDK 21.0.5, Scala 3.3.9, ZIO 2.1.27.

**Command**: `bash repro/test_bugMC-3_fork_outlives_tx.sh`, with `JAVA_HOME` set to JDK 21. It runs `sbt -batch -Dsbt.supershell=false "core/testOnly mc3repro.ReproMC3ForkOutlivesTransactionSpec"` in the worktree.

Each test passes when the bug is present. Output, from `repro/MC-3.log`:
```
+ MC-3 ReproMC3ForkOutlivesTransactionSpec
[MC-3] control: joined inside the block, the fork read k1 = ov; result lists Set(k1)
  + control: a fiber forked and joined inside the block shares the transaction (docs/transactions.md:113-114)
[MC-3] P: TxBegin T1 = transaction(overrides = Map(k1 -> ov))
[MC-3] P (inside T1): read k2 = v2 from the provider; forked C, which waits for P's signal
[MC-3] P: TxEnd T1, transaction(...) returned. TransactionResult: evaluatedFlags Set(k2)
[MC-3] P (after the block): inTransaction = false
[MC-3] P (after the block): the provider changed k2; a read outside any transaction = v2-new (reason Static)
[MC-3] P: signals C. Everything C does from here on happens after T1's block has returned
[MC-3] C: inTransaction = true                      (docs: false outside a transaction)
[MC-3] C: transactionEvaluations = Some(Set(k2))        (docs: None outside a transaction)
[MC-3] C: k1 = ov (reason Cached)   (provider value v1; ov is T1's override)
[MC-3] C: k2 = v2 (reason Cached)   (provider value now v2-new; v2 is T1's cache)
[MC-3] C: k3 = v3 (reason Static)
[MC-3] C: transactionEvaluations after its reads = Some(Set(k2, k1, k3))
[MC-3]    T1's returned TransactionResult still lists Set(k2): C's reads went into T1 and are in no result
[MC-3] C: transaction(overrides = Map(k1 -> own)) -> failed: NestedTransactionNotAllowed
[MC-3] C: transaction(overrides = Map(k1 -> own), nested = Reuse) -> result ov, evaluatedFlags Set(k2, k1, k3), overridden Set(k1)
[MC-3] P (after joining C): inTransaction = false
  + a fiber forked inside a transaction still runs in it after the block has returned
[MC-3] request: transaction returned, TransactionResult lists Set(kill-switch)
[MC-3] after the request: the kill switch is flipped; a read outside any transaction = true
[MC-3] job: kill-switch before the flip = false, after the flip = false (reason Cached)
[MC-3] job: its own transaction() -> failed: NestedTransactionNotAllowed
[MC-3] job: inTransaction = true
  + consumer: a background job started from a per-request transaction keeps it for its whole life
3 tests passed. 0 tests failed. 0 tests ignored.
[success] Total time: 24 s, completed Dec 22, 2026, 8:14:43 a.m.
== exit status 0
```
Runs 2 and 3 (`repro/MC-3.run2.log`, `repro/MC-3.run3.log`) gave the same result, so it is deterministic.

**Lines that show the bug, with the correct behaviour:**

| Output line | Correct behaviour |
|---|---|
| `C: inTransaction = true` | `false` |
| `C: transactionEvaluations = Some(Set(k2))` | `None` |
| `C: k1 = ov (reason Cached)` | provider value `v1` |
| `C: k2 = v2 (reason Cached)` | provider value `v2-new` |
| C's reads recorded: `Some(Set(k2, k1, k3))` | T1's returned result lists only `Set(k2)`; late reads should not be recorded into it |
| C's own `transaction(...)` → `NestedTransactionNotAllowed` | opens a fresh transaction |
| C's `Reuse` transaction → `result ov` | `own` |
| job: kill switch after the flip = `false (reason Cached)` | `true` |
| job: its own `transaction()` → `NestedTransactionNotAllowed` | succeeds |

**Controls behave as documented**: P is out of the transaction after the block, and a read outside any transaction sees `v2-new` / `true`. A fork joined inside the block shares the transaction.

**Not reproduced**: joining C after the block does not put P back into T1, because ZIO's join skips a ref the child never wrote. The "joined after the block" variant therefore does not affect the fiber that opened the transaction.

### Checklist
1. **Level 0 or 1 alone? Yes.** Public API, normal operations, `Promise` latches.
2. **Level 2/3 used?** No.
3. **Which consumer sees a wrong outcome?** Application code running in a fiber forked inside a transaction. In the repro it is `backgroundJob` in `test_bugMC-3_fork_outlives_tx.scala`: after the flip its kill-switch read returns the stale `false`, and its own unit-of-work transaction fails. The public API sites that return the wrong outcome:
   - `FeatureFlagsLive.scala:251-255` returns `NestedTransactionNotAllowed`;
   - flag evaluation (`Evaluator.scala:132-133`) serves the override (`:146-153`) and the stale cache (`:162-187`);
   - `inTransaction` and `transactionEvaluations` (`FeatureFlagsLive.scala:271-272`, `:280-284`) report the finished transaction.
4. **Permanent or masked? Permanent** for the forked fiber's whole life.
   - Nothing resets its copy: `EventBridge.detached` only wraps fibers the library forks itself.
   - The configuration-changed event that `updateFlag` emits did not clear the cache.
   - The returned `TransactionResult` never gains the late reads.
   - No guard or sync step hides any of this, so it is not MASKED.

## Recommendation
**Main fix**: mark the transaction closed when its block exits, and treat a closed transaction as no transaction everywhere the ref is read.
- One way: keep the evaluations in a single `Ref[Option[Map[...]]]` where `None` means closed. Close it in the `locally` release (`FeatureFlagsLive.scala:264-268`), and take the `TransactionResult` in the same atomic step. A record that arrives during the close then either lands in the result or is rejected.
- Treat a closed state as `None` in all of these:
  - `evaluateFlag` (`Evaluator.scala:132-135`) and `effectiveContext` (`:70-71`);
  - the nested-transaction check (`FeatureFlagsLive.scala:251`);
  - `inTransaction`, `currentEvaluatedFlags` and `transactionEvaluations` (`:271-284`).
- A fork that outlives the block then evaluates normally, can open its own transaction, and answers `inTransaction = false`. Forks during the block keep the documented sharing; the control test pins that.

**Rejected alternative**: resetting the ref on every fork, as `EventBridge.detached` does, would need every user fork wrapped. That is a workaround users would have to adopt, not a fix.

**Follow-up**:
- Add to `docs/transactions.md:111-114` that a fork belongs to the transaction only until its block returns.
- Turn the repro's main test, with its assertions inverted, into a regression test in `TransactionEvaluationsSpec` or `TransactionReentrancySpec`.
