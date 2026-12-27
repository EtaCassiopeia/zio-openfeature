# Instrumentation spec: the evaluation pipeline

Target: zio-openfeature at 91bf199, one `FeatureFlagsLive` instance (modeling-brief.md section 1). Trace spec: `Trace.tla` / `Trace.cfg` over `base.tla`.

Main code gets no new instrumentation. Every line comes from test code:

| Source | What writes it |
|---|---|
| The 12 `EvaluationProbe` points | A test-side recorder implementing `zio.openfeature.internal.EvaluationProbe`, passed as `evaluationProbe` to `FeatureFlagsFactories.build` (`internal/FeatureFlagsFactories.scala:243-260`) on `OpenFeatureAPI.createIsolated()` (`apiOverride`). It is a new class in the test sources of package `zio.openfeature`, since `EvaluationProbe` is `private[openfeature]`. It writes TraceProbe's line format and does not reuse `TraceProbe`. |
| Hook stage calls | A test-side trace hook (`FeatureHook`, `Hook.scala:146-163`), one instance per hook id. |
| API calls | The test fiber that makes the call. |
| The environment | The test: FaultyProvider scripts and release, flag changes, TestClock, interrupts, and its reads of `abandonedCallCount` and `FaultyProvider.entered`. |

Steps the model has and the probe cannot see stay silent in the trace spec. They are listed as observability findings in section 3.1 and are not instrumented.

## Section 1: Trace event schema

### 1.1 Envelope

One run is one file, `traces/<name>.ndjson`, sibling to `spec/`. `Trace.tla` reads `IOEnv.JSON`, or `../traces/trace.ndjson` when that is unset. Each line has TraceProbe's shape (`core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala:124-127`):

```
{"seq":<n>,"point":"<name>","arg":"",<"field":"value">...}
```

- `seq` is a JSON number, taken with `AtomicLong.getAndIncrement` when the line is recorded (TraceProbe.scala:125). The file is written sorted by `seq` (TraceProbe.scala:118), so it is one total order.
- `arg` is always `""`.
- Every other field is a string: booleans are `"true"`/`"false"` and numbers are decimal strings (`Trace.tla`'s `Num`). An absent optional field takes its default: `hold`, `dies`, `timed`, `unint` and `start` are false, and `code` is not compared.
- Every run line carries `"fiber"`, the writer's tag (1.2).

### 1.2 Fiber tag

The test keeps a `FiberRef[String]`, `fiber`, and sets it as the first effect of each logical fiber it starts (`P`, `A`, `X`, `E1`, ...). Forks copy FiberRefs (zio `FiberRefs.scala:105-135`), so two kinds of fiber inherit the evaluating fiber's tag:
- the race children `raceFibersWith` starts (zio `ZIO.scala:1459-1461`);
- the call fiber `D`, which L starts with `forkDaemon` (zio `ZIO.scala:493-501`).

So `CallStarting`, and `CallForked` on a timed evaluation, carry the caller's tag. `Trace.tla` routes them to the call fiber `cl[f]`; it decides which thread a line belongs to from the point and from where each thread is: D right before its region (`DEnterRegion` enabled), or the caller at the untimed call (`UntimedCallForked` enabled). It no longer reads the evaluation's `timed`, which `FinishEval` resets while an abandoned D may still be held (validation Round 1, F-1). The recorder reads the tag with `fiber.get` before it records: `at` is `fiber.get.flatMap(t => ZIO.succeed(record(...)))`.

### 1.3 Setup lines

The setup lines come first, before any run line. They give `Trace.cfg`'s constants (`Trace.tla` `Tr*`):

| point | fields | constant |
|---|---|---|
| `SetupFiber` | `fiber`, `start` ("true": running at the start; otherwise started by a `Fork` line) | `Fibers`, `StartAlive` |
| `SetupHook` | `hook`, then `"Str":"true"` and/or `"Bool":"true"`: its `supportedFlagTypes` (`Hook.scala:151`, `:205`) | `Hooks`, `HookTypes` |
| `SetupApiHook` | `hook`, `pos` (1-based): `zioApiHooksRef` when the run starts | `InitApiHooks` |
| `SetupClientHook` | `hook`, `pos`: `hooksRef` when the run starts (`build`'s `initialHooks` go here, `FeatureFlagsFactories.scala:162`) | `InitClientHooks` |
| `SetupKey` | `key`, `ty` (the type the delegate holds it as), `present` (whether the delegate holds it) | `Keys`, `FlagTy`, `TrPresent` |
| `SetupTx` | `tx`, and `"<key>":"<type>"` for each override the transaction is opened with | `TxIds`, `TxOverrides` |
| `Setup` | `cache` (`cacheEvaluations`, Transaction.scala:69), `maxAbandoned` (`maxAbandonedCalls`) | `CacheOn`, `MaxAbandoned` |

### 1.4 Labels

The model compares labels, not values, so the harness uses these:

| Model | Harness |
|---|---|
| provider values `v1`, `v2` | String flags whose values are the strings `"v1"`, `"v2"`. Every key starts at `v1` (`base.tla` `Init`). |
| `dflt` | the default passed to every evaluation |
| `ov` | every transaction override's value |
| global context `g0`/`g1`, client `c0`/`c1`, scoped `e`/`cP`/`cC` | contexts with one attribute each: `"g"` (global), `"c"` (client), `"s"` (scoped, the `withContext` argument), whose value is the label. An empty context has none, and the trace hook writes `g0`, `c0` or `e` for a missing attribute. A nested `withContext` merges with the outer one and its own `"s"` wins, so the merged context carries the inner label. |
| hooks `h1`, `h2` | trace hook instances with those ids |
| types `Str`, `Bool` | `getString*` and `getBoolean*`. A Boolean read of a String flag is the cross-type read: the delegate answers TYPE_MISMATCH. |
| transactions `T1`, `T2` | a name the test gives each `transaction(...)` call |

### 1.5 State fields

These are the model variables a line checks, and the implementation state behind them.

| Model variable | Implementation | Compared at |
|---|---|---|
| `ev[f].snapG`, `snapC`, `scoped` | the merged context's `g`/`c`/`s` (`Evaluator.scala:66-70`), seen by `before` in `HookContext.evaluationContext` (`Hook.scala:82-90`) | `HookBefore` |
| `ev[f].hooks` (order, filtering) | the composed list (`HookPipeline.scala:34`, `Hook.scala:205`) | each hook line's `hook` against the stage's index |
| `ev[f].eres.val` | the `FlagResolution` given to `after` | `HookAfter` |
| the error's code | `FeatureFlagError.toErrorCode` (`FeatureFlagError.scala:138-153`) of what `error` is given | `HookError` |
| `ev[f].fdetails` | `finallyAfter`'s `details` (`HookPipeline.scala:145`) | `HookFinally` |
| `ev[f].final` | what the API call returned | `EvalEnd` |
| `txRef[f]` | `transactionRef` / `inTransaction` (`FeatureFlagsLive.scala:271-272`) | `TxBegin`, `Observe` |
| `ctxRef[f]` | `fiberContextRef` | `CtxBegin` |
| `cache[t]` | `TransactionState.evaluated` (`Transaction.scala:67`), through `transactionEvaluations` (`FeatureFlagsLive.scala:280-284`) | `Observe` |
| `result[t]` | the `TransactionResult` the call returned (`Transaction.scala:99-106`) | `TxEnd` |
| `apiHooks`, `clientHooks`, `globalCtx`, `clientCtx`, `provVal` | the refs, and the delegate's flags | the mutator's line (its argument) |
| `abandoned` | `Evaluator.abandonedCallCount` (`Evaluator.scala:34`) | `Abandoned` |
| `tCalls` (trace only) | `FaultyProvider.entered(op)` (`FaultyProvider.scala:190`) | `Entered` |
| `alive[c]` | the child's exit | `Await` |

## Section 2: Action-to-code mapping

Paths are relative to `core/src/main/scala/zio/openfeature/` unless stated; `zio:` cites ZIO 2.1.27. The Line column gives the line that `Trace.tla`'s wrapper consumes. "silent" means no line: the step runs as soon as it is enabled, after the fiber's previous line, or after the `Resume` that ends a hold on it.

Trigger points:
- A probe line is recorded when `at` is called, before its hold (if any).
- A line the test writes "at the call" is recorded immediately before the call.
- An "after" line is recorded once the call has returned.
- A body line is the first effect inside the body.

### 2.1 Program steps (FeatureFlags API calls)

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `StartEval` | `Evaluator.scala:479-504`; `:66` global read | at the call | `EvalStart` | `key`, `ty`, `tier` (`typed`: `get<T>`/`get<T>Details`; `total`: `get<T>OrDefault`), `timed` (`EvaluationOptions.timeout`, `:487-491`), `unint` (the call is wrapped in `.uninterruptible`) | The `:66` read happens at this line. |
| `FinishEval` | return to the program | `.onExit` of the API call, on the evaluating fiber | `EvalEnd` | `exit` (`success`/`failure`/`die`/`interrupt`); `value` on success; `code` on failure (`toErrorCode`) and on a success of the `Details` API (`errorCode`) | An interrupted caller writes it too: `onExit` runs. |
| `TxOpenFresh` | `FeatureFlagsLive.scala:242-269` (`:251` read, `:265` make, `:266` locally) | body line | `TxBegin` | `tx`, `policy` (`Fail`/`Reuse`) | Checks `transactionRef` holds `tx`. |
| `TxOpenReuse` | `FeatureFlagsLive.scala:256-260` | body line | `TxBegin` | `tx` (the name the test gives the inner call; not compared), `policy` = `Reuse` | The body runs under the enclosing state. |
| `TxOpenNestedFail` | `FeatureFlagsLive.scala:252-255` | after (the call failed with `NestedTransactionNotAllowed`) | `TxRejected` | `tx` | The body never runs. |
| `TxRestore` | `FeatureFlagsLive.scala:266`; zio `FiberRef.scala:560-575` | silent | none | | Fiber-local (OBS-7). |
| `TxResult` | `FeatureFlagsLive.scala:267`; `Transaction.scala:99-106` | silent (right after the body ends) | checked at `TxEnd` | | Snapshot kept in `tres`. |
| `TxCloseReuse` | `FeatureFlagsLive.scala:260` | silent | checked at `TxEnd` | | |
| (check) | the returned result | after | `TxEnd` | `tx`; per key `"<key>"`: the value or `"none"`, and `"<key>.coded"`: whether the entry has an error code | Compared with the snapshot of `TxResult`/`TxCloseReuse`. |
| `CtxOpen` | `FeatureFlagsLive.scala:237-240` (`:239`) | body line | `CtxBegin` | `ctx` (the label) | Checks `fiberContextRef`. |
| `CtxClose` | `FeatureFlagsLive.scala:239`; zio `FiberRef.scala:560-575` | after `withContext` returns | `CtxEnd` | | Fiber-local. |
| `ForkChild` | zio `FiberRefs.scala:105-135` | immediately before `.fork` | `Fork` | `child` | |
| `JoinChild` | zio `Fiber.scala:212-213`; `FiberRefs.scala:181-245` | after `join` returns | `Join` | `child` | Join only children that cannot be interrupted (base.tla `JoinChild`). |
| `AwaitChild` | `Fiber#await` | after it returns | `Await` | `child`, `exit` | Checks the child's end (interrupted or not). |
| `ObserveTx` | `FeatureFlagsLive.scala:271-284` | after both return | `Observe` | `inTx`, plus per key `"<key>"` / `"<key>.coded"` from `transactionEvaluations` | |
| `AddZioApiHook` | `FeatureFlagsLive.scala:755-756` | after | `AddApiHook` | `hook` | |
| `AddHook` | `FeatureFlagsLive.scala:743-744` | after | `AddHook` | `hook` | |
| `ClearZioApiHooks` | `FeatureFlagsLive.scala:761-762` | after | `ClearApiHooks` | | |
| `ClearHooks` | `FeatureFlagsLive.scala:749-750` | after | `ClearHooks` | | |
| `SetGlobalContext` | `FeatureFlagsLive.scala:225-226` | after | `SetGlobal` | `ctx` | |
| `SetClientContext` | `FeatureFlagsLive.scala:231-232` | after | `SetClient` | `ctx` | |
| `Teardown` | `FeatureFlagsLive.scala:1228-1261` (`:1239`, clears `:1243-1246`) | after the FeatureFlags scope's close returns | `Teardown` | | One step, as the guidance asks (3.2). |
| `EndFiber` | none | silent | none | | Model bookkeeping. |

### 2.2 The evaluation pipeline (caller fiber)

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `ReadClientContext` | `Evaluator.scala:67-70`, then `:493` | probe | `ContextMerged` | `hold` | The client read is applied at this line (OBS-2). |
| `ReadApiHooks` | `HookPipeline.scala:27` | silent | none | | OBS-1 |
| `ReadClientHooks` | `HookPipeline.scala:28`, `:34`, `:46` | silent | none | | OBS-1. The list is checked by the hook lines. |
| `EnterHookStage` | `HookPipeline.scala:68-69` | probe | `BeforeHooks` | `hold` | |
| `BeforeHook` | `Hook.scala:208-216`; `HookPipeline.scala:90-91` | the trace hook's `before`, at its start | `HookBefore` | `hook`, `g`, `c`, `s` | The hook at the stage index must be `hook`. |
| `BeforeHookDefect` | `HookPipeline.scala:75-79` | same, with `"dies":"true"`, then `ZIO.die` | `HookBefore` | as above | The error stage that follows has no `ErrorHooks` point (OBS-5). |
| `TransactionLookup` | `Evaluator.scala:132-134` | probe | `TransactionLookup` | `hold` | |
| `ServeOverride` | `Evaluator.scala:146-152`; `Transaction.scala:76-80` | silent | none | | OBS-3; told apart from a hit by the override map |
| `OverrideTypeMismatch` | `Evaluator.scala:154-156` | silent | none | | |
| `CacheHit` | `Evaluator.scala:159-187`; `Transaction.scala:92-94` | silent | none | | OBS-3. No `StatusGate` follows. |
| `CacheHitNotServable` | `Evaluator.scala:188-191` | silent | none | | |
| `CacheMiss` | `Evaluator.scala:193-194`, `:221-232` | silent | none | | `StatusGate` follows. |
| `GateStatusPass` / `GateStatusReject` | `Evaluator.scala:106`, `:79-95` (`:83-84`) | probe, then the check as a silent step | `StatusGate` | `hold` | The point is a marker. The status is read after it, or after its `Resume`. |
| `GateStatusFlake` | `Evaluator.scala:80-94` | none | none | | The gate is assumed: no line produces it (3.2). |
| `CallReturnedFailure` / `CallReturnedUndecodable` / `CallReturnedAnswer` | `Evaluator.scala:247`, `:323`, `:325-332` | probe | `CallReturned` | `hold` | The model's state picks the branch. |
| `DecodedPromoteNotReady` / `DecodedResolution` | `Evaluator.scala:417-424` | probe | `Decoded` | `hold` | |
| `GateRecheckPass` | `Evaluator.scala:107-116` | probe | `GateRechecked` | `hold` | |
| `GateRecheckFlake` | `Evaluator.scala:108-113` | none | none | | Assumed gate (3.2). |
| `TxRecord` | `Evaluator.scala:228-231`; `Transaction.scala:76-80` | silent | none | | OBS-3; checked through `Observe`/`TxEnd` |

### 2.3 The untimed call (`Evaluator.scala:303`)

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `UntimedCallForked` | `Evaluator.scala:303` | probe on the caller | `CallForked` | `hold` | |
| `UntimedEnter(f, o)` | `internal/ProviderCalls.scala:43-44`; zio `ZIO.scala:4480-4505` | silent | none | | `o` is the head of FaultyProvider's script for the op (`FaultyProvider.scala:244-249`), mapped by `Trace.tla` `Outcome`. |
| `UntimedReturn` | `internal/ProviderCalls.scala:43-44` | silent | none | | The provider's value is read here: `provVal` at that step. |
| `UntimedRelease` | `FaultyProvider.release` (`FaultyProvider.scala:226-231`) | the test, immediately before `release` | `Release` | | Every call hung so far wakes (silent). |

### 2.4 The timed call (`Evaluator.scala:251-302`)

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `CapReject` / `CapPassStartRace` | `Evaluator.scala:253-256`, `:264`, `:270-294`, `:306-311`; `internal/Timeouts.scala:15-16` | silent | none | | |
| `LForkD`, `LInterruptedAtStart`, `LJoinDone`, `LInterrupted` | zio `ZIO.scala:493-501`, `:1435-1484` | silent | none | | Race child L |
| `DInterruptedAtStart` | `Evaluator.scala:258-261` | silent | none | | |
| `DCallStarting` | `Evaluator.scala:274`, `:285` | probe on D | `CallStarting` | `hold` | |
| `DCasRunning` / `DCasSkipped` | `Evaluator.scala:278`, `:280` | silent | none | | OBS-4, OBS-6 |
| `DTakeInterrupt` | zio `internal/FiberRuntime.scala:318-345`, `:1110` | silent | none | | Also runs during a hold at `CallStarting` (3.4). |
| `DEnterRegion` | `Evaluator.scala:279` | probe on D: the first effect inside `(probe.at(CallForked) *> effect).uninterruptible` | `CallForked` | `hold` | `PreRegion` -> `InRegion`; takes no interrupt from here on (split from `DEnter` in validation Round 1, F-3). |
| `DEnter(f, o)` | `Evaluator.scala:279` | silent, right after D's `CallForked` (or its `Resume`) | none | | `InRegion` -> `InProvider`, whatever interrupt is pending. `o` comes from the script, as for `UntimedEnter`. |
| `DReturn` | `internal/ProviderCalls.scala:43-44` | silent | none | | |
| `DRelease` | `FaultyProvider.release` | immediately before `release` | `Release` | | |
| `DFin` | `Evaluator.scala:285-290` | silent | none | | OBS-6. The count is checked by `Abandoned`. |
| `TimerFire` | `internal/Timeouts.scala:16` | the test, immediately before `TestClock.adjust` | `ClockAdjust` | | Every timer sleeping at the line fires (silent). |
| `RaceLeftWins`, `RaceReturnLeft`, `RaceRightWins`, `RaceReturnRight` | zio `ZIO.scala:1399-1404`; `Evaluator.scala:295-297` | silent | none | | |
| `AbandonCas1` / `AbandonCas2` | `Evaluator.scala:265-269` | silent | none | | OBS-4 |
| `TakeInterruptInRace` | `Evaluator.scala:300` | silent | none | | |

### 2.5 Routing and hook stages (`HookPipeline.scala:86-147`)

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `ReturnWithoutHooks` | `HookPipeline.scala:46` | silent | none | | |
| `TypedFailureTypeMismatch` / `TypedFailureOther` | `HookPipeline.scala:93-102` | silent | none | | Sets the slot, before the probe |
| `ErrorProbe` | `HookPipeline.scala:103` | probe | `ErrorHooks` | `hold` | |
| `CodedResolution` | `HookPipeline.scala:108-116` (`:111`) | probe | `ErrorHooks` | `hold` | |
| `CleanResolution` | `HookPipeline.scala:117-122` (`:122`) | probe | `AfterHooks` | `hold` | |
| `AfterHook` / `AfterHookDefect` | `Hook.scala:218-221` | the trace hook's `after`, at its start | `HookAfter` | `hook`, `value`, `dies` | |
| `AfterDefectHandler` | `HookPipeline.scala:123-131` | silent | none | | OBS-5 |
| `ErrorHook` / `ErrorHookDefect` | `Hook.scala:223-226` | the trace hook's `error` | `HookError` | `hook`, `code`, `dies` | |
| `FinallyProbe` | `HookPipeline.scala:143-147` | probe (in the uninterruptible `onExit`) | `FinallyAfter` | `hold` | |
| `FinallyHook` / `FinallyHookDefect` | `Hook.scala:228-231`; zio `ZIO.scala:1123-1139` | the trace hook's `finallyAfter` | `HookFinally` | `hook`; `dnone` ("true" for `None`), else `dvalue` and `dcode` (the resolution's `errorCode`; absent for none); `dies` | |
| `Serve` | `Evaluator.scala:461-473`; `FeatureFlags.scala:312-360` | silent | checked at `EvalEnd` | | |

### 2.6 Interruption and environment

| Spec action | Code | Trigger | Line | Fields | Notes |
|---|---|---|---|---|---|
| `InjectInterrupt` | `Fiber#interruptFork` | the test, immediately before the call | `Interrupt` | `target` | The target must be parked (3.6). |
| `TakeInterrupt` | zio `internal/FiberRuntime.scala:318-345` | silent | none | | Ends a hold. |
| `ChangeFlag` | `TestFeatureProvider.setFlag` (testkit) | the test, once `setFlag` has returned | `FlagChange` | `key`, `value` | No call may be in the provider meanwhile (3.3). |
| (FaultyProvider script) | `FaultyProvider.script(op, faults*)` (`FaultyProvider.scala:178-183`) | after | `Script`, one line per fault | `op` (`EvaluateString`/`EvaluateBoolean`), `pos` (1-based), `fault` (`Succeed`, `Throw`, `ThrowNotReady`, `HangUntilReleased`, `WrongBox`) | `pos` 1 starts a new script. |
| (hold) | the recorder's hold at a point | the test, immediately before completing it | `Resume` | `at` (the point) | |
| (observation) | `Evaluator.abandonedCallCount` (`Evaluator.scala:34`) | after the read | `Abandoned` | `n` | |
| (observation) | `FaultyProvider.entered(op)` (`FaultyProvider.scala:190`) | after the read | `Entered` | `op`, `n` | Checks the provider-entry count, so whether a call reached the provider. |

### 2.7 Line to wrapper

`EvalStart`→`EvalStartLine`, `EvalEnd`→`EvalEndLine`, `TxBegin`→`TxBeginLine`, `TxRejected`→`TxRejectedLine`, `TxEnd`→`TxEndLine`, `CtxBegin`→`CtxBeginLine`, `CtxEnd`→`CtxEndLine`, `Fork`→`ForkLine`, `Join`→`JoinLine`, `Await`→`AwaitLine`, `Observe`→`ObserveLine`, `AddApiHook`→`AddApiHookLine`, `AddHook`→`AddHookLine`, `ClearApiHooks`→`ClearApiHooksLine`, `ClearHooks`→`ClearHooksLine`, `SetGlobal`→`SetGlobalLine`, `SetClient`→`SetClientLine`, `Teardown`→`TeardownLine`, `ContextMerged`→`ContextMergedLine`, `BeforeHooks`→`BeforeHooksLine`, `TransactionLookup`→`TransactionLookupLine`, `StatusGate`→`StatusGateLine`, `CallStarting`→`CallStartingLine`, `CallForked`→`CallForkedLine`, `CallReturned`→`CallReturnedLine`, `Decoded`→`DecodedLine`, `GateRechecked`→`GateRecheckedLine`, `AfterHooks`→`AfterHooksLine`, `ErrorHooks`→`ErrorHooksLine`, `FinallyAfter`→`FinallyAfterLine`, `HookBefore`→`HookBeforeLine`, `HookAfter`→`HookAfterLine`, `HookError`→`HookErrorLine`, `HookFinally`→`HookFinallyLine`, `Resume`→`ResumeLine`, `Interrupt`→`InterruptLine`, `FlagChange`→`FlagChangeLine`, `Release`→`ReleaseLine`, `ClockAdjust`→`ClockAdjustLine`, `Script`→`ScriptLine`, `Abandoned`→`AbandonedLine`, `Entered`→`EnteredLine`.

### 2.8 Actions with no code counterpart

Trace coverage leaves these out of its count:
- `ChangeFlag`: the provider's value changing. The testkit's delegate stands for the provider (docs/transactions.md:59-60).
- `InjectInterrupt`: an interrupt from outside the library.
- `TimerFire`: the passing of time (TestClock).
- `UntimedRelease`, `DRelease`: the provider's hang ending (FaultyProvider).
- The outcome choice inside `UntimedEnter` and `DEnter`: the provider.
- `GateStatusFlake` and `GateRecheckFlake`: the assumed gate, which no run can produce here.
- Hook defects: user hooks dying, written by the trace hook as `dies`.
- `EndFiber` and `Terminated`: model bookkeeping.

### 2.9 Variables and fields only in the model

These stay out of the post-state comparison:
- whole variables: `legitTx`, `legitCtx`, `servedLog`, `recLog`, `lateUses`, `nestLog`, `blockState`, `scopes`, `pi`;
- in `ev[f]`: `seenCtx`, `seenHooks`, `tornCtx`, `tornHooks`, `composed`, `route`, `slot`, `cz`, `errStarted`, `intrPending`, `interrupted`, the four defect flags, `answered`, `passedRecheck`, `recorded`, `recVal`, `callStarted`, `entered`, `uout`, `uhung`, `callRes`, `txMiss`;
- in `cl[f]`: `call`, `cpc`, `cmode`, `win`, `lState`, `lIntr`, `timer`, `dpc`, `dIntr`, `dUnint`, `out`, `hung`, `dExit`, `started`, `entered`, `abDone`.

`abandoned` is compared, through `Abandoned`. `ran` is compared through the hook lines, one stage call at a time.

## Section 3: Special considerations

### 3.1 Observability findings

These are steps the model needs and the probe cannot see (modeling-brief.md 1.4). They are reported here and not instrumented. Each is a silent step in `Trace.tla`.

- **OBS-1.** The two hook-list reads (`HookPipeline.scala:27-28`) lie between `ContextMerged` and `BeforeHooks`, with no point between them. A torn hook read (D-5) cannot be forced with holds; it needs a stress test, and the trace spec applies both reads together.
- **OBS-2.** The context reads (`Evaluator.scala:66-70`) all come before `ContextMerged`. The global read is applied at `EvalStart` and the client read at `ContextMerged`, so a torn read (D-6) shows only if the actor's line falls between those two lines. Otherwise it needs a stress test.
- **OBS-3.** The cache lookup and the record have no point. A hit or miss shows as `StatusGate` following `TransactionLookup` or not. The record falls between `GateRechecked` and the next point. D-1 is still reproducible by holding two fibers at `StatusGate`.
- **OBS-4.** `abandon`'s two CASes run in one `ZIO.succeed` (`Evaluator.scala:265-269`): no hold can place D's CAS between them. D-13 needs a stress test or the model's counterexample plus code review.
- **OBS-5.** The error stage after a `before` or `after` defect has no `ErrorHooks` point (`HookPipeline.scala:78-79`, `:130-131`). Only the hook lines show it.
- **OBS-6.** The per-call state (`Evaluator.scala:264`) cannot be read; only `abandonedCallCount` can.
- **OBS-7.** FiberRef fork, join and `locally` are invisible to the probe. The test's own `Fork`, `Join`, `TxBegin`/`TxEnd`, `CtxBegin`/`CtxEnd` and `Observe` lines carry them.
- **OBS-8 (new).** On the untimed path, `CallForked` (`Evaluator.scala:303`) is reached before `ZIO.blocking` shifts and yields (zio `ZIO.scala:4480-4505`). A caller interrupted there (a hold at `CallForked` then `Interrupt`) never enters the provider, although the point says the call "is about to run and counted as running" (`EvaluationProbe.scala:40-42`). No point marks the provider entry. `Entered` shows it.
- **OBS-9 (new).** On the timed path, after D's successful CAS NotStarted→Running (`Evaluator.scala:278`), D crosses an interruptible boundary before `.uninterruptible` (`:279`): `suspendSucceed` is `FlatMap(unit, thunk)` (zio `ZIO.scala:4935-4936`). An interrupt there leaves the call Running/Abandoned with the provider never entered and `CallForked` never written. The comment at `:275-277` ("Running means the provider is called") does not hold for that window. The counter stays balanced (the finalizer still runs).

### 3.2 Modeling choices the harness must respect

- **The gate is assumed** (guidance). It either answers or fails ProviderNotReady, and no swap runs. `GateStatusFlake` and `GateRecheckFlake` never appear in a trace. A run that swaps providers is out of scope.
- **Teardown is one step** (guidance). Its four clears are applied at the `Teardown` line. Hold the evaluations while the scope closes: an evaluation that reads hooks, contexts or the status in the middle of the close can be rejected.
- **One timed call per fiber at a time** (base.tla `CapPassStartRace`). A fiber's next timed evaluation must not start while its previous call fiber is still in the provider.
- **Interrupts reach only callers with no open `transaction`/`withContext` scope** (base.tla `InjectInterrupt`).
- **`join` only children that cannot be interrupted.** Use `await` for the others (base.tla `JoinChild`).
- **A join changes the joiner's FiberRefs at the `Join` line, with no point.** In the join-after-the-block run (`MC_hunt_s2_join.cfg`), the parent's scoped context after `Join` shows only in a later evaluation: register one hook so that evaluation writes `HookBefore` with `s`, as the `before` hook sees it in `HookContext.evaluationContext` (`Hook.scala:82-90`). Give the child's own `withContext` a label of its own (for example `cC`).

### 3.3 Atomicity and ordering

- **Probe lines are points.** Each is taken inside the probe call, on the fiber at that step.
- **The test's API-call lines** are written at the call. The trace spec applies the call's effect at its line, after every silent step pending in the model. So a fiber that reads a ref the call changes must not run freely across the call: hold it at a point and resume it after the line.
- **`FlagChange`:** change flags only while no evaluation is inside the provider, between `CallForked` and `CallReturned`. The provider's value is read when its call returns (`UntimedReturn`/`DReturn`). The test cannot make `setFlag` and the delegate's read atomic without wrapping the delegate.
- **`Release`:** write the line before `FaultyProvider.release`. Every call hung so far wakes. A call that enters later parks again (`FaultyProvider.scala:226-231`).
- **`Interrupt`:** write the line before `fiber.interruptFork`.

### 3.4 Holds

The recorder holds at the points the test configures, per fiber and point:
- It writes the line with `"hold":"true"`, then awaits a `Promise`.
- The test completes the promise after writing `Resume` (`fiber`, `at`).
- While a fiber is held, the trace spec runs none of its silent steps.

Interrupts during a hold:
- Interrupting a held fiber ends the hold: the await is interruptible. No `Resume` is needed, and a later `Resume` is accepted.
- A hold at `FinallyAfter` sits inside the stage's uninterruptible `onExit`.
- A hold at a timed `CallForked` sits inside `.uninterruptible`, so an interrupt waits there.
- A hold at `CallStarting` is interruptible: D takes the interrupt before its CAS.

### 3.5 Deterministic replay

`Trace.cfg` checks `PROPERTIES TraceMatched`. Any dead branch fails it. This was checked with a two-branch spec: TLC reports the property violated when one branch dies and the other consumes everything. So `Trace.tla` replays deterministically:
- silent steps run before the next line;
- each line has one wrapper;
- the provider's outcomes come from the scripts.

Every ordering between fibers that matters must therefore be forced in the test with holds, latches or TestClock (the guidance's harness rule). A race left to the scheduler may be rejected without the run being wrong: a fiber that is not held runs its silent steps right after its line. Two synthetic runs were replayed this way:
- an untimed read in a block followed by a cache hit after a hold;
- a timed call that times out on a hung provider, then a release.

Both were accepted as single chains of 49 and 34 states. A copy of each with one value changed was rejected at the changed line.

### 3.6 Interrupt targets

Interrupt only a fiber that is parked at a hold, blocked in a hung call, or waiting in the race. The trace spec applies the interrupt at the `Interrupt` line. A target running freely could take more steps before the interrupt lands.

### 3.7 Time

- Use `TestClock` only.
- Write `ClockAdjust` before `TestClock.adjust(d)`, with `d` at least the evaluation timeout. Every timer sleeping at that line fires.
- Do not use `Fault.Delay`: it sleeps in real time.

### 3.8 Provider faults

Script lines mirror `faulty.script(op, faults*)`. Faults map to model outcomes (`Trace.tla` `Outcome`):

| Fault | Outcome |
|---|---|
| `Succeed` | `val`, or `notFound` for a key the delegate does not hold |
| `Throw` | `throw` (an `AssertionError`, which escapes the SDK's client) |
| `ThrowNotReady` (`Throw(ProviderNotReadyError)`) | `codedNR`: the client catches the `Exception` and codes the details PROVIDER_NOT_READY, promoted at `Decoded` |
| `HangUntilReleased` | `hang`, then `val` once released, so hang only on keys the delegate holds |
| `Answer(WrongBox)` | `undec` |

An op with no script delegates. Each call takes the head of the script and the last entry repeats (`FaultyProvider.scala:244-249`).

### 3.9 Bootstrap

`TraceInit` is `base.tla` `Init`:
- the provider is ready;
- every key holds `v1`;
- both contexts are empty;
- the hook lists are the `SetupApiHook`/`SetupClientHook` lines;
- no transaction is open;
- `abandoned` = 0.

Hooks the test adds before the run are setup, not program lines.

### 3.10 Serialization

- Field values are strings, as TraceProbe writes them.
- The per-key fields of `TxEnd` and `Observe` use the flag key as the field name. `"<key>"` carries the value, or `"none"` for no entry; `"<key>.coded"` is `"true"` when the entry carries an error code.
- `EvalEnd`'s `code` is compared only when present. The total tier returns a value only.
