# Evaluation and TimedCall actions and the code

A run records lines: the `EvaluationProbe` points, the stage calls of the test's hooks, the test provider's entry and
return, and what the test does and reads. `trace_labels.py` turns them into labels and its docstring gives the format.
`EvaluationTrace.tla` and `TimedCallTrace.tla` each take their own labels of one run; a call is one step in the first
and many in the second.

An action marked *silent* has no point of its own: TLC places it wherever the lines around it allow. A name in the
third column is a reject fixture (under `traces/reject/`) that shows a wrong outcome around it is refused.

## `Evaluation.tla`

| Action | Code | What a run records, or why it is silent |
|:--|:--|:--|
| `Start` | a resolver is called | *Silent*, after the test's `EvalStart` line: `cache-hit-across-kinds` |
| `Select` | `Evaluator` reads the hooks, merges the contexts and snapshots them | *Silent*, after `ContextMerged`: `hooks-read-before-the-contexts` |
| `Before` | the `before` hooks | `BeforeHooks`, then each hook's `HookBefore` line: the hooks that ran, the context and the levels they saw |
| `Lookup` | the transaction's override or cached evaluation | *Silent*, after `TransactionLookup`, which is before the read: `cache-read-before-the-lookup` |
| `Claim` | the second cache read of a read that reaches the record | *Silent*: no point. `answer-cached-before-it-arrived` |
| `Call` | the provider call | *Silent* here: `served-a-value-the-provider-never-had`. `TimedCall.tla` has its steps |
| `Record` | the transaction record | *Silent*, after `GateRechecked`: `answer-cached-before-it-arrived` |
| `After` | the `after` hooks | `AfterHooks`, then each hook's `HookAfter` line with the value it was given |
| (the error stage) | the `error` hooks | `ErrorHooks`, then `HookError` lines: a check, the model takes the stage within the step before it |
| `ErrorDies` | a dying `error` hook replaces the failure | a `HookError` line that dies |
| `Finally` | `finallyAfter` | `FinallyAfter`, then each hook's `HookFinally` line with the details it was given |
| `Done` | the resolver returns | `EvalEnd`: the exit, the value, the error code, whether the reason was `Cached` |
| `OpenTx`, `OpenCtx` | `transaction`, `withContext` | the first line inside the block; a refused nesting is `Rejected` |
| `Close` | the block's finalizers | *Silent*, after the body's last line: `closed-before-the-body-ended` |
| `Fork`, `Join`, `EndFiber` | the test's fibers | the test's lines |
| `Interrupt` | an interruption of the caller | *Silent*, after the test's `Interrupt` line: `interrupted-read-nobody-interrupted` |
| `ChangeFlag`, `MoveHook`, `SetLevel`, `FlipType` | what other code changes while a read runs | *Silent*, between the test's `SetBegin` and `SetEnd`: `new-value-before-the-change`, `hooks-gone-before-the-change`, `context-set-without-a-write`, `type-refused-before-the-change` |
| `TearDownHooks`, `TearDownLevels` | the two steps of the layer's finalizer on the registrations | *Silent*, between the lines of the teardown: `hooks-cleared-before-the-teardown`, `hooks-run-after-the-teardown` |

The test's `Observe` line (`inTransaction` and the entries so far) and the closing line of a block
(`transactionEvaluations` or the result's flags) are checks on the transaction, not actions.

## `TimedCall.tla`

| Action | Code (`TimedCall`, `Timeouts.failAfter`) | What a run records, or why it is silent |
|:--|:--|:--|
| `Begin` | `TimedCall.run` past the cap check | *Silent*, after `StatusGate` |
| `StartCall` | the forked call fiber's compare-and-set | *Silent*, after `CallStarting`, which is before it: `forked-without-starting` |
| `Cut` | an interruption between `start()` and the uninterruptible region | *Silent*: the code has no point there |
| `NeverRuns` | the call fiber interrupted before its first instruction | *Silent*: no code of the call runs |
| `Enter`, `Return` | the provider method | the test provider's `ProviderEnter` and `ProviderReturn` |
| `Release` | a hung provider is let go | the test's `Release` line |
| `End`, `Decrement`, `Answer` | the call fiber ends, the counter's decrement, the caller takes the result | *Silent*: no points. `abandoned-call-not-counted`, `value-served-by-a-timed-out-call` |
| `Timeout` | the timer fires | *Silent*, after the test's `TimerDue` line: `timeout-without-its-timer` |
| `Interrupt` | an interruption of the caller | *Silent*, after the `Interrupt` line: `caller-gone-before-its-interrupt` |
| `Abandon`, `Increment` | `TimedCall.abandon` | *Silent*: no points. `returned-call-counted-again`, `answered-call-counted` |

`CallStarting`, `CallForked`, `CallReturned`, `Abandoned` (the test's reading of `abandonedCallCount`) and `EvalEnd`
are checks on these.

## Runs the models do not cover

`trace_labels.py` reports these as skipped rather than rejected, and `validate.py` counts them: two hooks dying in one
`finallyAfter`, a second hook in one tier, a `Reuse` two blocks deep, and an interruption during the `error` or
`finallyAfter` stage.

## Coverage

`validate.py --coverage` fails when an action is taken by no accepted run. Two are not counted, because no run can be
made to take them: `NeverRuns` and `Cut` of `TimedCall.tla`, whose interruptions fall where the code has no point.
