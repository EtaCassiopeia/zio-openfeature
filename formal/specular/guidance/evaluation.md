# Target-Specific Modeling Guidance: zio-openfeature, the evaluation pipeline

## Required

### Goal

- Model the concurrency of the evaluation pipeline within one `FeatureFlagsLive`: the hooks, the transaction state
  that fibers forked inside a transaction share, and the hook and context refs. Find interleavings that break the hook
  contract or the transaction contract, and confirm any that the code really violates.
- No model in `formal/` covers this pipeline. This is a fresh model, not a bring-your-own-model run.

### Scope

All paths are under `core/src/main/scala/zio/openfeature/`, at the pinned SHA.

- In scope:
  - `internal/HookPipeline.scala`, all of it (the two hook lists are read at :27-28; `finallyAfter` is one outer
    `onExit`, :61-68 and :143-148; the defect and error-code routing is :70-140).
  - `Hook.scala:184-231`, `FeatureHook.compose`: `before` runs in order, the other stages in reverse.
  - From `internal/Evaluator.scala`: `effectiveContext` (:64-77), `evaluateFlag` (:120-135),
    `evaluateWithTransaction` (:137-205), `evaluateAndCache` (:221-232), the timeout and abandoned-call cap in
    `evaluateFromClient` (:234-306), and `evaluateWithDetails` / `evaluateResolution` (:455-505).
  - `internal/FeatureFlagsState.scala` (`transactionRef` is a `FiberRef.make` with ZIO's default join, :33).
  - `Transaction.scala:65-107`, `TransactionState` (`record` at :76 is a plain `Ref.update`).
  - From `FeatureFlagsLive.scala`: `withContext` (:237-241), `transactionEither` / `inTransaction` /
    `currentEvaluatedFlags` / `transactionEvaluations` (:242-284), the hook mutators `addHook` / `clearHooks` /
    `addZioApiHook` / `clearZioApiHooks` (:743-766), and teardown's hook and context clears (:1243-1246), taken as one
    environment step.
  - The API docs at `FeatureFlags.scala:397-440` and `core/src/main/scala-3/zio/openfeature/FeatureFlagsTransactions.scala`.
- Boundaries/exclusions:
  - The evaluation gate (`Evaluator.gated`, :103-118, and `checkProviderStatus`) is assumed, not modelled: it either
    answers or fails with `ProviderNotReady`. `formal/lifecycle` already checks it (`Evaluation.cfg`,
    `NoRejectedAnswer`, `NoAnswerDuringSwap`).
  - The swap and shutdown protocol (`formal/lifecycle/code-paths`), the registry's propagation of API hooks
    (`formal/registry`) and `OrderedEmitter` (`formal/lane`) are out of scope.
  - Java SDK hooks and provider hooks run inside the SDK call, outside this pipeline: out of scope.
  - Value decoding (`ValueBridge`, `FlagType`) is out of scope. `ClientEvaluator` is a leaf: the provider call
    answers, answers with an error code, throws, or hangs.
  - Do not report SDK bugs (OpenFeature Java SDK 1.23.0 is the environment). Already filed, do not report again:
    #1096-#1111, #1123-#1142, #1147, #1148.

### Priority Questions

1. Two fibers forked inside one transaction read the same uncached key.
   Expected behavior: every read of a key in one transaction returns the same value (`docs/transactions.md:3-4`).
2. A fiber forked in a transaction records after the block ends, or is joined after it.
   Expected behavior: outside the block `inTransaction` is false, no override is served, and the returned
   `TransactionResult` matches what was recorded inside the block (`docs/architecture.md:51,58`).
3. Hooks are added or cleared (client hooks, ZIO API hooks, a teardown) while evaluations run.
   Expected behavior: each evaluation runs every stage over the hook list it read at its start. A hook whose `before`
   ran gets exactly one of `after` / `error` and exactly one `finallyAfter`. Say whether a torn read of the two lists
   (`HookPipeline.scala:27-28`) is observable.
4. Interruption between hook stages, combined with 1-3.
   Expected behavior: what `EvaluationInterruptionSpec` states (testkit, :14-18) holds for every evaluation, not just
   one.
5. Nested and concurrent transactions: `NestedPolicy.Fail` / `Reuse` across forked sibling fibers.
   Expected behavior: `docs/transactions.md:99-114`.
6. An evaluation overlapping a provider swap or a shutdown, on the hook and transaction side only. Overrides and cache
   hits are served while the provider is not ready (`Evaluator.scala:126-131`), and a teardown clears hooks partway.
   Expected behavior: hooks run on every path (`docs/architecture.md:39`); the gate is assumed.

### Must-cover Interactions

- `HookPipeline` ↔ `Evaluator` ↔ `TransactionState` ↔ the `FeatureFlagsState` refs.
- The hook mutators and teardown's clears ↔ evaluations in flight.
- A transaction's `FiberRef` ↔ fibers forked and joined inside and after the block.

### Assumptions

- OpenFeature Java SDK 1.23.0 and ZIO 2.1.27, as pinned in the build. JDK 21.
- The gate's lifecycle invariants hold.
- A provider call may hang forever; every wait the library does is bounded.

## Optional

### Constraints

- Build instances through `FeatureFlagsFactories.build` with `evaluationProbe` on `OpenFeatureAPI.createIsolated()`, as
  `testkit/src/test/scala/zio/openfeature/testkit/EvaluationInterruptionSpec.scala` does. Hold fibers and act at
  `EvaluationProbe` points (`internal/EvaluationProbe.scala`, 12 points in pipeline order).
- Use the testkit providers (`FaultyProvider`: `HangUntilReleased`, `Throw`, `Delay`) and `RecordingHook` for hook
  stages. Read transaction state through `transactionEvaluations` / `inTransaction`.
- Traces: a test-side recorder implementing `EvaluationProbe` writes one ndjson line per point with a sequence number,
  in `TraceProbe`'s format (`core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala`). Do not reuse `TraceProbe`
  itself, which records lifecycle points only.
- Add no new instrumentation to main code. If the model needs a step the probe cannot see, report it as an
  observability finding.
- Drive timing with latches, probe holds or `TestClock`, not real sleeps.
- Model-check bounds: at most 3 fibers (2 evaluating plus 1 actor), at most 2 hooks per tier, 2 flag keys, 1
  transaction plus 1 nested, at most 1 interruption. Switch to simulation if exhaustive checking is still running after
  30 minutes.

### Suggested Starting Points

- The specs that own the behaviour, where a confirmed finding becomes a failing test: `TransactionSpec`,
  `TransactionEvaluationsSpec` (a forked child at :122), `TransactionCachedDetailsSpec`, `TransactionReentrancySpec`
  (a forked `Reuse` child at :184), `HookOrderPropertySpec`, `HookErrorRoutingSpec`, `HookDefectSpec`,
  `HookStageContextSpec`, `ZioApiHookSpec`, `ApiHookIsolationSpec`, testkit `EvaluationInterruptionSpec`,
  `RollbackEvaluationWindowSpec`, `EvaluationTimeoutSpec`, `ConcurrentEvaluationSpec`, `AbandonedCallCapSpec`.
- `docs/transactions.md`, `docs/hooks.md`, `docs/architecture.md`, `docs/spec-compliance.md:57-62` (hook order across
  API, client and invocation hooks, spec §4.4.1-4.4.2).
