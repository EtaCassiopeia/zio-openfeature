Real coverage: 48/85 (56.5%); 40/85 without event-only actions - below the 90% target

Counted from the 38 traces `spec/Trace.cfg` accepts in full, of 38 (`harness/validation/summary.tsv`). Not counted: none. 37 of the 85 actions are not covered. 35 of them have no `EvaluationProbe` point at their code: Trace.tla runs them silently, or they need a window that no hold can open. This task adds no instrumentation to main code (instrumentation-spec.md 3.1, OBS-1 to OBS-9). The other 2 need inputs the task leaves out: `GateStatusFlake` and `GateRecheckFlake` need a provider swap. Without new probe points, coverage cannot pass 50/85 (58.8%), so the 90% target is out of reach. Each uncovered action is listed below with what blocks it; most of them run, silently, in the accepted traces. Recomputed by `python3 -I harness/coverage.py harness/validation harness/trace-coverage.md` (`harness/run.sh` runs it).

Correcting instrumentation-spec.md 2.8: the four hook-defect actions stay in the denominator. The hook dying is the injected fault, but the action is the library's handling of it (HookPipeline.scala, Hook.scala:223-231), real code. `GateStatusFlake` and `GateRecheckFlake` stay too: `Evaluator.gated` (Evaluator.scala:79-116) is their counterpart; only the provider swap that would drive them is out of scope.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|--------|--------|------------------------|-----------------------|
| StartEval | covered | The scenario fiber calls `ff.string`/`stringOrDefault`/`stringDetails`/`boolean*` (Evaluator.scala:479-504); `EvalStart` carries the call; the global read shows as `g` in the next `HookBefore` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+34 more)) |  |
| TxOpenFresh | covered | `transactionEither` opens a fresh state under `locally` (FeatureFlagsLive.scala:262-266); `TxBegin` checks the fiber's `transactionRef`, `Observe`/`TxEnd` read it back (`traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+21 more)) |  |
| TxOpenNestedFail | event only | A nested `transactionEither` with `NestedPolicy.Fail` fails NestedTransactionNotAllowed; `TxRejected` is the error it returned; writes only `lateUses`, `nestLog`, `pi` (`traces/tx_fork_outlives_block.ndjson`, `traces/tx_nested_policies.ndjson`) |  |
| TxOpenReuse | event only | A nested `transactionEither` with `Reuse` runs in the enclosing state (:256-260); `TxBegin` with policy Reuse; writes only `lateUses`, `nestLog`, `pi`, `scopes` (`traces/tx_nested_policies.ndjson`) |  |
| TxRestore | not covered |  | Silent: the `locally` restore at the block's end (FeatureFlagsLive.scala:266) has no point (OBS-7), and this task adds no instrumentation to main code; later `Observe` lines show its effect. Runs, silently, in `traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+21 more) |
| TxResult | covered | `transactionEither` closes and returns `toResult` (:266-267); `TxEnd` compares the returned result's entries, key by key (`traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+21 more)) |  |
| TxCloseReuse | event only | A Reuse body returns the enclosing result (:260); `TxEnd` (no tx) compares its entries; writes only `pi`, `scopes` (`traces/tx_nested_policies.ndjson`) |  |
| CtxOpen | covered | `withContext` (FeatureFlagsLive.scala:237-240); `CtxBegin`, and the scoped context as `s` in later `HookBefore` (`traces/context_layers.ndjson`, `traces/tx_foreign_join.ndjson`, `traces/tx_join_after_block.ndjson`) |  |
| CtxClose | covered | `withContext`'s body returns, `locally` restores; `CtxEnd`, and the restored `s` in later `HookBefore` (`traces/context_layers.ndjson`, `traces/tx_foreign_join.ndjson`, `traces/tx_join_after_block.ndjson`) |  |
| ForkChild | covered | `.fork` of a scenario fiber (FiberRef fork); `Fork`, and the child's inherited state in its own lines (`traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+15 more)) |  |
| JoinChild | covered | `Fiber#join` (FiberRef join); `Join`, and the joiner's transaction and context in its later lines (`traces/tx_concurrent_miss.ndjson`, `traces/tx_foreign_join.ndjson`, `traces/tx_join_after_block.ndjson`) |  |
| AwaitChild | event only | `Fiber#await`; `Await` with the child's exit; writes only `pi` (`traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+13 more)) |  |
| ObserveTx | event only | `inTransaction` and `transactionEvaluations`; `Observe` compares `inTx` and every key's entry; writes only `lateUses`, `pi` (`traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson` (+20 more)) |  |
| AddZioApiHook | covered | `addZioApiHook`; the line once it returned, and the tier in which hooks later evaluations call (`traces/hook_snapshot.ndjson`) |  |
| AddHook | covered | `addHook`; the line once it returned, and the tier in which hooks later evaluations call (`traces/hook_snapshot.ndjson`, `traces/stress_torn_hooks.ndjson`, `traces/teardown_in_flight.ndjson`) |  |
| ClearZioApiHooks | covered | `clearZioApiHooks`; the line once it returned, and the hooks later evaluations call (`traces/hook_snapshot.ndjson`, `traces/stress_torn_hooks.ndjson`) |  |
| ClearHooks | covered | `clearHooks`; the line once it returned, and the hooks later evaluations call (`traces/hook_snapshot.ndjson`) |  |
| SetGlobalContext | covered | `setGlobalContext`; the line once it returned, and `g` in later `HookBefore` (`traces/context_layers.ndjson`, `traces/stress_torn_context.ndjson`, `traces/teardown_in_flight.ndjson`) |  |
| SetClientContext | covered | `setClientContext`; the line once it returned, and `c` in later `HookBefore` (`traces/context_layers.ndjson`, `traces/stress_torn_context.ndjson`, `traces/teardown_in_flight.ndjson`) |  |
| Teardown | covered | `ff.shutdown`; `Teardown` once it returned, then the status (`StatusGate` rejects, PROVIDER_NOT_READY at `EvalEnd`), hooks and contexts in later evaluations (`traces/teardown_in_flight.ndjson`) |  |
| EndFiber | excluded |  | Model bookkeeping: a program fiber with no step left |
| ReadClientContext | covered | `effectiveContext`'s reads (Evaluator.scala:66-70); `ContextMerged`, and the merged context the before hook is given (`g`, `c`, `s`) (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+34 more)) |  |
| ReadApiHooks | not covered |  | Silent: the API-tier read (HookPipeline.scala:27) lies between `ContextMerged` and `BeforeHooks` with no point (OBS-1), and this task adds no instrumentation to main code. Runs, silently, in `traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+33 more) |
| ReadClientHooks | not covered |  | Silent: the client-tier read (HookPipeline.scala:28), as `ReadApiHooks` (OBS-1). Runs, silently, in `traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+33 more) |
| EnterHookStage | covered | The before stage starts (HookPipeline.scala); `BeforeHooks` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+30 more)) |  |
| BeforeHook | covered | The pipeline calls a `TraceHook`'s `before`; `HookBefore` with the context from `HookContext.evaluationContext` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+29 more)) |  |
| TransactionLookup | covered | `getCachedEvaluation` (Evaluator.scala:162); `TransactionLookup` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+32 more)) |  |
| ServeOverride | not covered |  | Silent: the override branch of the transaction path has no point (OBS-3), and this task adds no instrumentation to main code. Runs, silently, in `traces/teardown_in_flight.ndjson`, `traces/tx_foreign_join.ndjson`, `traces/tx_override.ndjson` |
| OverrideTypeMismatch | not covered |  | Silent: as `ServeOverride` (OBS-3). Runs, silently, in `traces/tx_override.ndjson` |
| CacheHit | not covered |  | Silent: the cache lookup's outcome has no point (OBS-3), and this task adds no instrumentation to main code; a hit shows only as the next point. Runs, silently, in `traces/tx_after_defect_cache.ndjson`, `traces/tx_concurrent_miss.ndjson`, `traces/tx_join_after_block.ndjson`, `traces/tx_nested_policies.ndjson` |
| CacheHitNotServable | not covered |  | Silent: as `CacheHit` (OBS-3). Runs, silently, in `traces/tx_crosstype_read.ndjson` |
| CacheMiss | not covered |  | Silent: as `CacheHit` (OBS-3). Runs, silently, in `traces/interrupt_after_hooks.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_forked_untimed.ndjson`, `traces/interrupt_call_returned.ndjson` (+16 more) |
| GateStatusPass | covered | `Evaluator.gated`'s status check (Evaluator.scala:79-95, :106), bound to `StatusGate`; the next point is the call (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+27 more)) |  |
| GateStatusReject | covered | The gate after `ff.shutdown`, bound to `StatusGate`; then `CallReturned` and PROVIDER_NOT_READY at `HookError`/`EvalEnd` (`traces/teardown_in_flight.ndjson`) |  |
| UntimedCallForked | covered | The untimed call (Evaluator.scala:303); `CallForked` on the caller (`traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson`, `traces/interrupt_after_hooks.ndjson` (+18 more)) |  |
| UntimedReturn | not covered |  | Silent: the blocking call's return (ProviderCalls.scala:43-44) has no point, and this task adds no instrumentation to main code; `CallReturned` follows. Runs, silently, in `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson`, `traces/interrupt_after_hooks.ndjson` (+17 more) |
| CapReject | not covered |  | Silent: the cap check (Evaluator.scala:253-256) has no point, and this task adds no instrumentation to main code; `CallReturned` follows with the rejection. Runs, silently, in `traces/cap_reject.ndjson` |
| CapPassStartRace | not covered |  | Silent: the race start (Evaluator.scala:264-294) has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson` (+8 more) |
| RaceLeftWins | not covered |  | Silent: `raceFirst`'s resolution (internal/Timeouts.scala:15-16, zio raceFibersWith) has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/cap_reject.ndjson`, `traces/provider_coded_not_ready.ndjson`, `traces/provider_faults.ndjson`, `traces/timed_unint_answer.ndjson` |
| RaceReturnLeft | not covered |  | Silent: as `RaceLeftWins` (the uninterruptible timer awaited, D-14). Runs, silently, in `traces/timed_unint_answer.ndjson` |
| RaceRightWins | not covered |  | Silent: as `RaceLeftWins`. Runs, silently, in `traces/cap_reject.ndjson`, `traces/timed_timeout.ndjson`, `traces/timed_timeout_hung.ndjson`, `traces/timed_timeout_late.ndjson` (+1 more) |
| RaceReturnRight | not covered |  | Silent: as `RaceLeftWins`. Runs, silently, in `traces/cap_reject.ndjson`, `traces/timed_timeout.ndjson`, `traces/timed_timeout_hung.ndjson`, `traces/timed_timeout_late.ndjson` (+1 more) |
| AbandonCas1 | not covered |  | Silent: `abandon`'s CASes (Evaluator.scala:265-269) run in one `ZIO.succeed` with no point (OBS-4, OBS-6), and this task adds no instrumentation to main code; `Abandoned` reads the count. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson` (+5 more) |
| AbandonCas2 | not covered |  | Silent: as `AbandonCas1` (OBS-4). Runs, silently, in `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson`, `traces/timed_unint_timeout.ndjson` |
| CallReturnedFailure | covered | A real failure at the call site: a scripted `Throw`, a timeout, the cap's rejection, not ready; `CallReturned`, then the code at `HookError`/`EvalEnd` (`traces/cap_reject.ndjson`, `traces/hook_defects.ndjson`, `traces/provider_faults.ndjson`, `traces/timed_timeout.ndjson` (+3 more)) |  |
| CallReturnedUndecodable | covered | A scripted `WrongBox` answer from the provider; `CallReturned`, then TYPE_MISMATCH at `HookError`/`EvalEnd` (`traces/provider_faults.ndjson`) |  |
| CallReturnedAnswer | covered | The TestFeatureProvider delegate answers; `CallReturned`, then `Decoded` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+19 more)) |  |
| DecodedPromoteNotReady | covered | The provider throws the SDK's `ProviderNotReadyError`, which the client reports as PROVIDER_NOT_READY; the library promotes it to `ProviderNotReady` at `Decoded` (Evaluator.scala:417-420); then `ErrorHooks`, `HookError` and `EvalEnd` with PROVIDER_NOT_READY (`traces/provider_coded_not_ready.ndjson`) |  |
| DecodedResolution | covered | Decoding the answer (Evaluator.scala:323-324, :417-424); `Decoded`, and the resolution at `HookAfter`/`HookError`/`EvalEnd` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+18 more)) |  |
| GateRecheckPass | covered | `gated`'s recheck (Evaluator.scala:106-116); `GateRechecked` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+21 more)) |  |
| TxRecord | not covered |  | Silent: the record (Evaluator.scala:229-231) has no point (OBS-3), and this task adds no instrumentation to main code; `Observe`/`TxEnd` show the entry. Runs, silently, in `traces/interrupt_after_hooks.ndjson`, `traces/interrupt_error_hooks.ndjson`, `traces/interrupt_finally_after.ndjson`, `traces/provider_coded_not_ready.ndjson` (+7 more) |
| ReturnWithoutHooks | not covered |  | Silent: an evaluation with no applicable hook skips the stages with no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/hook_snapshot.ndjson`, `traces/stress_torn_hooks.ndjson`, `traces/teardown_in_flight.ndjson`, `traces/tx_concurrent_miss.ndjson` (+1 more) |
| TypedFailureTypeMismatch | not covered |  | Silent: a typed failure with no applicable hook has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/provider_faults.ndjson` |
| TypedFailureOther | not covered |  | Silent: as `TypedFailureTypeMismatch`. Runs, silently, in `traces/cap_reject.ndjson`, `traces/hook_defects.ndjson`, `traces/provider_coded_not_ready.ndjson`, `traces/provider_faults.ndjson` (+6 more) |
| ErrorProbe | covered | A typed failure routed to the error stage (HookPipeline.scala:103); `ErrorHooks`, then `HookError` codes (`traces/cap_reject.ndjson`, `traces/hook_defects.ndjson`, `traces/provider_coded_not_ready.ndjson`, `traces/provider_faults.ndjson` (+6 more)) |  |
| CodedResolution | covered | An error-coded resolution routed to the error stage (:111); `ErrorHooks`, then `HookError` codes (`traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson`, `traces/interrupt_error_hooks.ndjson`, `traces/tx_crosstype_read.ndjson` (+1 more)) |  |
| CleanResolution | covered | A clean resolution routed to the after stage; `AfterHooks`, then `HookAfter` values (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+14 more)) |  |
| ErrorHook | covered | The pipeline calls a `TraceHook`'s `error`; `HookError` with the code it was given (`traces/cap_reject.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson`, `traces/provider_coded_not_ready.ndjson` (+9 more)) |  |
| AfterHook | covered | The pipeline calls a `TraceHook`'s `after`; `HookAfter` with the value it was given (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+13 more)) |  |
| AfterDefectHandler | not covered |  | Silent: the error stage after an `after` defect has no `ErrorHooks` point (HookPipeline.scala:130-131, OBS-5), and this task adds no instrumentation to main code; the hook lines show it. Runs, silently, in `traces/hook_defects.ndjson`, `traces/tx_after_defect_cache.ndjson` |
| FinallyProbe | covered | The finally stage starts; `FinallyAfter` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+30 more)) |  |
| FinallyHook | covered | The pipeline calls a `TraceHook`'s `finallyAfter`; `HookFinally` with the details it was given (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+30 more)) |  |
| Serve | covered | The tier's last step, what the API call returns (Evaluator.scala:461-473, FeatureFlags.scala:312-360); `EvalEnd`, written in the call's `onExit`, compares exit, value and code (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+34 more)) |  |
| FinishEval | covered | The API call returns to the program; `EvalEnd` (`traces/cap_reject.ndjson`, `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson` (+34 more)) |  |
| TakeInterrupt | not covered |  | Silent: the interrupt taking effect inside the pipeline (zio FiberRuntime) has no point, and this task adds no instrumentation to main code; the next point or `EvalEnd` shows it. Runs, silently, in `traces/interrupt_after_hooks.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_call_forked_untimed.ndjson`, `traces/interrupt_call_returned.ndjson` (+7 more) |
| TakeInterruptInRace | not covered |  | Silent: as `TakeInterrupt`, in the race (Evaluator.scala:300). Runs, silently, in `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson`, `traces/interrupt_in_race_hung.ndjson` |
| DInterruptedAtStart | not covered |  | Needs an interrupt to reach the call fiber before its first instruction. No point comes before `CallStarting` and no hold can stop it there, so the window cannot be forced. No accepted trace reaches it |
| DCallStarting | event only | The timed call's disconnected fiber starts (Evaluator.scala:274); `CallStarting` on it (it inherits the caller's tag); writes only `cl.dpc` (`traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson` (+8 more)) |  |
| DTakeInterrupt | not covered |  | Silent: the call fiber taking the interrupt at a step boundary has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/interrupt_call_starting_timed.ndjson` |
| DCasRunning | not covered |  | Silent: the CAS NotStarted -> Running (Evaluator.scala:278) has no point, and this task adds no instrumentation to main code; D's `CallForked` follows it. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/provider_coded_not_ready.ndjson` (+6 more) |
| DCasSkipped | not covered |  | Silent: the failed CAS (:278-280) has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/interrupt_call_starting_resumed.ndjson` |
| DEnterRegion | event only | The call fiber enters `.uninterruptible` (Evaluator.scala:279); the region's first effect is the `CallForked` point, which D writes (with its tag), so the line is this step; writes only `cl.dpc`, `cl.started` (`traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/provider_coded_not_ready.ndjson` (+6 more)) |  |
| DReturn | not covered |  | Silent: the provider's return on the call fiber has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/provider_coded_not_ready.ndjson` (+6 more) |
| DFin | not covered |  | Silent: the call fiber's finalizer (Evaluator.scala:285-290) has no point, and this task adds no instrumentation to main code; `Abandoned` shows its decrement. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson` (+8 more) |
| LForkD | not covered |  | Silent: the race's left child inside zio's `disconnect` (zio ZIO.scala:493-501) has no point, and this task adds no instrumentation to main code. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_call_starting_timed.ndjson` (+8 more) |
| LInterruptedAtStart | not covered |  | Needs the race's left child interrupted before its first step: inside zio's `disconnect`, with no point and no hold before it, so it cannot be forced. No accepted trace reaches it |
| LJoinDone | not covered |  | Silent: as `LForkD`. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/provider_coded_not_ready.ndjson` (+3 more) |
| LInterrupted | not covered |  | Silent: as `LForkD`. Runs, silently, in `traces/cap_reject.ndjson`, `traces/interrupt_call_starting_timed.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/timed_timeout.ndjson` (+2 more) |
| TimerFire | excluded |  | The passing of time (TestClock) |
| UntimedEnter | not covered |  | Silent: the blocking thunk's entry into the provider has no point (OBS-8), and this task adds no instrumentation to main code; `Entered` reads the count. Runs, silently, in `traces/context_layers.ndjson`, `traces/hook_defects.ndjson`, `traces/hook_snapshot.ndjson`, `traces/interrupt_after_hooks.ndjson` (+17 more) |
| DEnter | event only | The call fiber calls the provider inside the region, right after its `CallForked` (Evaluator.scala:279), bound to that line when D is not held there; the scripted outcome shows at `CallReturned`, and `Entered` reads the count; writes only `cl.dpc`, `cl.entered`, `cl.hung`, `cl.out` (`traces/cap_reject.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/provider_coded_not_ready.ndjson`, `traces/provider_faults.ndjson` (+1 more)) |  |
| UntimedRelease | excluded |  | Behaviour of the provider: a hang ending (FaultyProvider.release) |
| DRelease | excluded |  | Behaviour of the provider: a hang ending (FaultyProvider.release) |
| BeforeHookDefect | covered | A `TraceHook` that dies in `before` (`dieAt`), handled by the pipeline; `HookBefore` with `dies`, then the error and finally hooks and `EvalEnd` (`traces/hook_defects.ndjson`) |  |
| AfterHookDefect | covered | A `TraceHook` that dies in `after`; `HookAfter` with `dies`, then the error/finally hooks and `EvalEnd` (`traces/hook_defects.ndjson`, `traces/tx_after_defect_cache.ndjson`) |  |
| ErrorHookDefect | covered | A `TraceHook` that dies in `error`; `HookError` with `dies`, then the finally hooks and `EvalEnd` (`traces/hook_defects.ndjson`) |  |
| FinallyHookDefect | covered | A `TraceHook` that dies in `finallyAfter`; `HookFinally` with `dies`, then `EvalEnd` (`traces/hook_defects.ndjson`) |  |
| GateStatusFlake | not covered |  | Needs the status to change between the gate's read and the call, which takes a provider swap. The guidance keeps swaps out of scope (instrumentation-spec.md 3.2) and Trace.tla has no line for it. No accepted trace reaches it |
| GateRecheckFlake | not covered |  | As `GateStatusFlake`, at the recheck. The `GateRechecked` steps after a PROVIDER_NOT_READY promotion (`provider_coded_not_ready`) satisfy it too, with the same post-state as `GateRecheckPass`; they count for `GateRecheckPass`, the branch the code took. No accepted trace reaches it |
| InjectInterrupt | excluded |  | An interrupt sent from outside the library (the test's Interrupt line) |
| ChangeFlag | excluded |  | Behaviour of the provider: its value for a key changes (the testkit's delegate stands for it) |
| Terminated | excluded |  | Model bookkeeping: stuttering once everything has ended |

## Unobservable Fields

From instrumentation-spec.md 2.9; left out of every post-state comparison.

| Field | Why it has no code counterpart |
|-------|--------------------------------|
| `legitTx` | Which transaction each fiber may legitimately see: bookkeeping for the FiberIsolation invariant |
| `legitCtx` | Which scoped context each fiber may legitimately see: bookkeeping for FiberIsolation |
| `servedLog` | History of served values, for the transaction invariants |
| `recLog` | History of cache records, for RecordMatchesServed |
| `lateUses` | History of transaction uses after their block ended, for NoTxAfterBlock |
| `nestLog` | History of nested opens, for NestedPolicyConformance |
| `blockState` | Whether a transaction's block is open: the code keeps no such flag (the FiberRef holds only the state) |
| `scopes` | The model's stack of open transaction/withContext scopes; in the code it is the fiber's call stack |
| `pi` | The index into the scenario's own program (the test's op list) |
| `ev[f].seenCtx` | Every context the evaluation read: ghost state for NoTornContextRead |
| `ev[f].seenHooks` | Every hook-list pair the evaluation read: ghost state for NoTornHookRead |
| `ev[f].tornCtx` | Set when a context read is torn: ghost flag for D-6's invariant |
| `ev[f].tornHooks` | Set when a hook-list read is torn: ghost flag for D-5's invariant |
| `ev[f].composed` | The composed hook list, a local of HookPipeline.run (HookPipeline.scala:27-34); the hook lines show which hooks it called |
| `ev[f].route` | The stage the outcome is routed to, a local branch in HookPipeline (:86-147); the next point shows it |
| `ev[f].slot` | The finally stage's details slot, a local of HookPipeline; HookFinally shows the details |
| `ev[f].cz` | The ZIO Cause the stage holds, a local of the pipeline; EvalEnd shows the exit |
| `ev[f].errStarted` | Whether the error stage started, a local of the pipeline; ErrorHooks/HookError show it |
| `ev[f].intrPending` | A pending interrupt inside the ZIO runtime, not readable from the program |
| `ev[f].interrupted` | Whether the fiber took an interrupt, runtime state; EvalEnd exit interrupt shows it |
| `ev[f].bdefect` | Defect flag of the before stage (model bookkeeping for the routing invariants) |
| `ev[f].adefect` | Defect flag of the after stage (model bookkeeping) |
| `ev[f].edefect` | Defect flag of the error stage (model bookkeeping) |
| `ev[f].fdefect` | Defect flag of the finally stage (model bookkeeping) |
| `ev[f].answered` | Whether the provider answered, a local of Evaluator; CallReturned/Decoded show it |
| `ev[f].passedRecheck` | Whether the gate recheck passed, a local of Evaluator.gated |
| `ev[f].recorded` | Whether the evaluation recorded into the cache, bookkeeping for recLog |
| `ev[f].recVal` | The recorded value, bookkeeping for recLog |
| `ev[f].callStarted` | Whether the untimed call started, a local of the call site |
| `ev[f].entered` | Whether the untimed call entered the provider; only the count is readable (Entered) |
| `ev[f].uout` | The untimed call's provider outcome, chosen by the provider stand-in |
| `ev[f].uhung` | Whether the untimed call hangs in the provider stand-in |
| `ev[f].callRes` | The call's raw result before decoding, a local of Evaluator (:246-247) |
| `ev[f].txMiss` | Whether the cache lookup missed, a local of getCachedEvaluation (OBS-3) |
| `cl[f].call` | The per-call state AtomicInteger, a local of Evaluator.timed (Evaluator.scala:264; OBS-6) |
| `cl[f].cpc` | Where the caller is inside raceFirst (zio runtime) |
| `cl[f].cmode` | Whether the race ended by timeout or interrupt (zio runtime) |
| `cl[f].win` | Which side of raceFirst finished first (zio runtime) |
| `cl[f].lState` | The race's left child inside zio's disconnect (zio ZIO.scala:493-501) |
| `cl[f].lIntr` | Whether the left child was interrupted (zio runtime) |
| `cl[f].timer` | The timeout's sleeping fiber (zio runtime) |
| `cl[f].dpc` | Where the disconnected call fiber is (zio runtime) |
| `cl[f].dIntr` | Whether the call fiber was interrupted (zio runtime) |
| `cl[f].dUnint` | Whether the call fiber runs uninterruptibly (zio runtime flags) |
| `cl[f].out` | The call's provider outcome, chosen by the provider stand-in |
| `cl[f].hung` | Whether the call hangs in the provider stand-in |
| `cl[f].dExit` | The call fiber's exit, joined inside zio's race |
| `cl[f].started` | Whether the call fiber started the provider call; only the count is readable (Entered) |
| `cl[f].entered` | Whether the call entered the provider; only the count is readable (Entered) |
| `cl[f].abDone` | Whether abandon has run, a local of Evaluator.timed |

## Bug-Relevant Paths

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|------------------------|-------------------------------------|----------------|
| Scenario 1 | `traces/tx_concurrent_miss.ndjson`, `traces/tx_crosstype_read.ndjson`, `traces/tx_override.ndjson`, `traces/tx_after_defect_cache.ndjson`: Transaction cache: two fibers miss together (D-1), cross-type reads (D-2), overrides, a record before an `after` defect (D-10) |  |
| Scenario 2 | `traces/tx_fork_outlives_block.ndjson`, `traces/tx_foreign_join.ndjson`, `traces/tx_join_after_block.ndjson`, `traces/tx_nested_policies.ndjson`: FiberRefs across fork, block end, join and nesting |  |
| Scenario 3 | `traces/hook_snapshot.ndjson`, `traces/context_layers.ndjson`, `traces/teardown_in_flight.ndjson`, `traces/stress_torn_context.ndjson`, `traces/stress_torn_hooks.ndjson`: Hook-list and context snapshots under mutation and teardown; torn reads by stress runs |  |
| Scenario 4 | `traces/hook_defects.ndjson`, `traces/tx_after_defect_cache.ndjson`, `traces/interrupt_context_merged.ndjson`, `traces/interrupt_before_hooks.ndjson`, `traces/interrupt_transaction_lookup.ndjson`, `traces/interrupt_status_gate.ndjson`, `traces/interrupt_call_forked_untimed.ndjson`, `traces/interrupt_call_returned.ndjson`, `traces/interrupt_decoded.ndjson`, `traces/interrupt_gate_rechecked.ndjson`, `traces/interrupt_after_hooks.ndjson`, `traces/interrupt_error_hooks.ndjson`, `traces/interrupt_finally_after.ndjson`, `traces/provider_coded_not_ready.ndjson`: Stage routing: a defect in each stage, one interrupt at each caller point, recording in a transaction, a PROVIDER_NOT_READY answer promoted to a failure (untimed, timed, in a transaction) |  |
| Scenario 5 | `traces/timed_timeout_hung.ndjson`, `traces/cap_reject.ndjson`, `traces/interrupt_call_forked_timed.ndjson`, `traces/interrupt_call_starting_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`, `traces/interrupt_in_race_hung.ndjson`, `traces/timed_unint_answer.ndjson`, `traces/timed_unint_timeout.ndjson`, `traces/provider_faults.ndjson`, `traces/provider_hang.ndjson`, `traces/timed_timeout.ndjson`, `traces/timed_timeout_late.ndjson`: The timed call: timeout over a Running call and the count's release, the cap, interrupts before and after the CAS, D-14; `timed_timeout` and `timed_timeout_late` time out while the call fiber is held at CallForked, inside its uninterruptible region (accepted since the F-3 and F-1 fixes, spec/changelog.md Round 1) |  |
| D-1 | `traces/tx_concurrent_miss.ndjson`: Both fibers held at StatusGate after missing, the provider's value changed between their calls |  |
| D-2 | `traces/tx_crosstype_read.ndjson`: Str then Bool read of k1 in one transaction; the TYPE_MISMATCH answer replaces the entry |  |
| D-3 | `traces/tx_fork_outlives_block.ndjson`: A child forked in the block observes and reads after the block ended |  |
| D-4 | `traces/tx_foreign_join.ndjson`: F joins C, which P forked inside its transaction and context |  |
| D-5 | `traces/stress_torn_hooks.ndjson`: stress run, hit in attempt 32 (h1's before ran 0 times in one evaluation) | The stress hit is not D-5. The accepted trace shows P reading both lists after X's API clear and before X's client add (both tiers empty, h1 runs 0 times): a state that existed, between the move's two calls. The torn read is h1 running twice: the API list read before the clear and the client list after the add, both of X's writes between the two `Ref.get`s (HookPipeline.scala:27-28), which have no point between them (OBS-1). The run's check (`ran != 1`) counts both. Reached in the model only (MC_hunt_s3_snapshot) |
| D-6 | `traces/stress_torn_context.ndjson`: Stress run: the before hook saw `g0` with `c1`, a pair never set |  |
| D-9 | `traces/hook_defects.ndjson`: `finallyAfter` and `error` of the first hook in reverse order die; the other hook's call is skipped |  |
| D-10 | `traces/tx_after_defect_cache.ndjson`: A clean transaction read whose `after` hook dies; the next read hits the recorded entry |  |
| D-11 | `traces/hook_defects.ndjson`: `error` dies on the typed-failure branch (scripted Throw) and on an error-coded resolution (Bool read of a Str flag) |  |
| D-13 | `traces/interrupt_call_starting_timed.ndjson`, `traces/interrupt_call_starting_resumed.ndjson`: the caller is interrupted while its call fiber is held before the CAS | The bug needs the call fiber's CAS (Evaluator.scala:278) between `abandon`'s two CASes (:266, :268), which run in one `ZIO.succeed` with no point between them (OBS-4). Holds cannot place it there, and Trace.tla's silent steps run both CASes before any later line. The stress run `stress_uncounted_call` did not hit it in 5000 attempts (the window is two adjacent CAS instructions) |
| D-14 | `traces/timed_unint_answer.ndjson`, `traces/timed_unint_timeout.ndjson`: A timed evaluation inside `.uninterruptible`: answered, and timed out while the call fiber is held |  |
