# MC-4

Status: REPRODUCED
Run: zof-evaluation-1

MC-4 is a real bug, reproduced through the public API with no source changes, in 3 of 3 runs on JDK 21.0.5.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsState.scala:32
- **Severity**: Medium
- **Reproduction test**: `repro/test_bugMC-4_join_imports_tx_and_context.scala`, run by `repro/test_bugMC-4_join_imports_tx_and_context.sh`. Level 0.

## Description
`FeatureFlagsState.make` creates `fiberContextRef` (`FeatureFlagsState.scala:32`) and `transactionRef` (`:33`) with `FiberRef.make`'s default join. In ZIO 2.1.27 that join takes the child's value (zio `FiberRef.scala:369-374`, `FiberRefs.joinAs` `:181-245`). The joiner keeps its own value only when it wrote the child's latest entry itself (`FiberRefs.scala:197`). That causes three leaks:
- A fiber that joins a fiber it did not fork takes that fiber's transaction (overrides, cache, evaluation record) and its scoped context.
- A joiner that was in no transaction stays in the other transaction after that block has ended.
- R-1: a forking parent with no inherited entry gets its scoped context back if, after its `withContext` block, it joins a child that ran its own `withContext`.

All three contradict the docs:
- `docs/transactions.md:113-114`: "Other fibers are not affected."
- `docs/context.md:60`: the scoped context applies to "the block".
- `docs/architecture.md:58`: requests "never see each other's targeting or overrides".

## Trigger scenario
Counterexample `s2_txscope_r2`, through the public API:
1. P opens transaction T1 (`k1 -> ov-P`), enters `withContext(alice)` and forks C, which reads k1 and finishes.
2. F opens its own transaction T2 (`k1 -> ov-F`), gets C's handle through a `Promise`, and runs `C.join` (state 17).
3. F then reads k1 and k2.

In an application the handle could come through a `Ref`, a `Queue` or an in-flight-request map.

- **D-4:** F is in no transaction and joins C after T1 has ended.
- **R-1 (`s2_join_bfs1`)**, on a registry client:
  1. P opens T1, enters `withContext(alice)`, and forks C1 and C2. C2 runs its own `withContext(carol)`. Both finish inside the blocks.
  2. P leaves both blocks and joins C1 and C2.

  Registry fibers hold no inherited entry, because `getClient` builds the client on a fiber forked into the registry's own scope (`FeatureFlagRegistry.scala:221-224`).

## Developer intent
- The docs promise per-fiber isolation (quoted above).
- `EventBridge.scala:368-375` (`detached`, the fix for upstream #436 / PR #480) says a handler "must not carry that call's transaction ... or its fiber-local context". That fix covers forking only; the join side was never handled.
- Upstream #1082 ("Nothing is broken") only lists the default join as something to model. It is not a bug report.
- The existing tests (`TransactionEvaluationsSpec:122-127`, `TransactionReentrancySpec:184-188`) only cover a parent joining inside its own block. That case is unaffected.
- I searched the issue tracker and PRs (open, closed and merged, up to #1155 on 2026-12-22, including the do-not-refile range). No prior report covers this; the one related report, #436 (forking into handler fibers), was fixed by PR #480. `specular findings lookup` returned nothing.

## Reproduction result
Command: `RUNS=3 bash repro/test_bugMC-4_join_imports_tx_and_context.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.MC4JoinImportReproSpec"` three times (JDK 21.0.5, Scala 3.3.9, commit 91bf199). The test provider answers every flag with `key@targetingKey`, so each value shows which targeting key it was evaluated with ("-" means none). Excerpt from run 1 of `repro/test_bugMC-4_join_imports_tx_and_context.log` (the full log has every line):
```
[MC-4] --- foreign join, registry client: no inherited FiberRef entry
[MC-4] F before the join: transactionEvaluations = Some(Map())  (F is in its own T2)
[MC-4] F reads k1 = ov-P  EXPECTED ov-F (T2's override)
[MC-4] F reads k2 = k2@alice  EXPECTED k2@- (F's own targeting)
[MC-4] F's own TransactionResult(T2).evaluatedFlags = Map()  EXPECTED Map(k1 -> ov-F, k2 -> k2@-)
[MC-4] P's TransactionResult(T1).evaluatedFlags = Map(k1 -> ov-P, k2 -> k2@alice)  EXPECTED Map(k1 -> ov-P) (only C's read)
  + BUG (CE s2_txscope_r2, registry client: no inherited FiberRef entry): F joins C, forked by P, and is served P's transaction and targeting
  + BUG (CE s2_txscope_r2, built on the test fiber: inherited FiberRef entry): F joins C, forked by P, and is served P's transaction and targeting
[MC-4] F reads k2 = k2@alice  EXPECTED k2@bob (F's own targeting)
  + BUG (CE variant, registry client): F inside its own withContext(bob) is evaluated as alice after the join
[MC-4] --- CONTROL: F awaits C instead of joining it, registry client
[MC-4] F reads k1 = ov-F  EXPECTED ov-F (T2's override)
[MC-4] F's own TransactionResult(T2).evaluatedFlags = Map(k1 -> ov-F, k2 -> k2@bob)  EXPECTED Map(k1 -> ov-F, k2 -> k2@bob)
  + CONTROL (registry client): the same interleaving with C.await instead of C.join leaks nothing
[MC-4] F inTransaction before the join = false, after = true  EXPECTED false
[MC-4] F reads k1 = ov-P  EXPECTED k1@- (provider; T1's block is over)
[MC-4] F opens its own transaction: FAILED Right(NestedTransactionNotAllowed)  EXPECTED ok mine
[MC-4] F inTransaction later = true  EXPECTED false
  + BUG (D-4, registry client: no inherited FiberRef entry): F, in no transaction, joins C after T1 ended and stays inside T1
  + BUG (D-4, built on the test fiber: inherited FiberRef entry): F, in no transaction, joins C after T1 ended and stays inside T1
[MC-4] P reads k2 after the blocks, before joining = k2@-  EXPECTED k2@-
[MC-4] P reads k2 after joining C1, C2 = k2@alice  EXPECTED k2@- (withContext applies to the block only)
  + BUG (R-1, CE s2_join_bfs1, registry client): the forking parent gets its scoped context back by joining
  + CONTROL (R-1, built on the test fiber): with an inherited entry the forking parent's join leaks nothing
8 tests passed. 0 tests failed. 0 tests ignored.
```
- **Runs:** all three runs printed `8 tests passed. 0 tests failed.` and exited 0. An earlier run on JDK 17 and a final run after the checks below gave the same result.
- **Lines that show the bug:**
  - `F reads k1 = ov-P` and `k2@alice`: F gets another request's override and targeting.
  - F's own result is an empty `Map()`, while P's result contains F's read.
  - In D-4, F stays inside a finished transaction (`inTransaction later = true`, then `NestedTransactionNotAllowed`).
  - In R-1, P is evaluated as alice after its block.
- **Root-cause check (separate from the repro):** I temporarily changed only `FeatureFlagsState.scala:32-33` to a join that keeps the joiner's value. Result: `2 tests passed. 6 tests failed.` Every leak disappeared, both controls still passed, and the file was restored (0 changed files). Output in `confirmation/MC-4/rootcause_check.log`.

## Recommendation
Change the two refs so a join keeps the joiner's value. Forked fibers still inherit as documented:
```scala
fiberCtxRef    <- FiberRef.make(EvaluationContext.empty, join = (parent: EvaluationContext, _: EvaluationContext) => parent)
transactionRef <- FiberRef.make[Option[TransactionState]](None, join = (parent: Option[TransactionState], _: Option[TransactionState]) => parent)
```
ZIO uses the same join for its own `forkScopeOverride`. With this change in place temporarily, the existing transaction, context and `EventBridge*` specs still pass (152 tests, 0 failed). Add the repro's three shapes as regression tests, and state in `docs/transactions.md` and `docs/context.md` that joining a fiber does not carry over its transaction or scoped context.

## Checklist
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0: the public evaluation API plus ZIO's `fork`/`join`/`Promise`, with no sleeps and no source change. The registry variant uses only public API.
2. **State injection or source patch?** Neither was needed. The only source change was the root-cause check above, which removed the symptom rather than creating it.
3. **Which caller sees a wrong outcome?**
   - The application's own reads through `FeatureFlags.string` (`FeatureFlags.scala:106-112`): `Evaluator.evaluateFlag` (`internal/Evaluator.scala:132-133`) serves T1's override.
   - The provider is called with P's targeting through `Evaluator.effectiveContext` (`internal/Evaluator.scala:69-70`).
   - The `TransactionResult` returned by `transactionEither` (`FeatureFlagsLive.scala:266-267`) is wrong for both F and P.
   - In D-4, F's own `transactionEither` is refused (`FeatureFlagsLive.scala:252-255`).
4. **Permanent or later fixed?** Permanent:
   - Returned values and transaction results cannot be corrected afterwards.
   - The imported context, the D-4 transaction and the R-1 context stay for the fiber's lifetime.
   - F's own T2 block restores F's transaction only at its end, after the wrong reads have already been returned.
   - Nothing masks it.

`issue.json` passes `specular findings validate`. Phase 1 notes are in `confirmation/MC-4/investigation.md` and the full write-up in `confirmation/MC-4/confirmation.md`.
