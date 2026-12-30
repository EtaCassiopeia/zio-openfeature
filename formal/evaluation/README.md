# Evaluation model

Two TLA+ models of the evaluation path of one `FeatureFlagsLive`. `Evaluation.tla` has its evaluations with
transactions, forked fibers, hook stages and the hooks and contexts an evaluation is given, for one flag key.
`TimedCall.tla` has the timed provider call: its race with the timer, the caller's interruption and the count of
abandoned calls. The two share only the call's outcome, which `Evaluation.tla` takes as one step.

```sh
../fetch-tools.sh   # the jars CI pins
for c in Cache Kinds Interrupts Fibers Stages; do   # CachePR instead of Cache on a pull request
  java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config $c.cfg Evaluation.tla
done
java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config TimedCall.cfg TimedCall.tla
python3 mutants.py tla2tools.jar
```

## Configs

| Config | What it is for | Bounds |
|:--|:--|:--|
| `Cache` | The transaction cache under concurrent reads | 3 fibers (2 symmetric), 1 transaction, 3 reads, 1 flag change, 2 defects |
| `CachePR` | `Cache` with one defect, checked instead of it on a pull request | as `Cache`, 1 defect |
| `Kinds` | One key read as two types, error-coded answers | 2 fibers, 2 kinds, 3 reads, 1 flag change, 1 defect |
| `Interrupts` | The caller's interruption | 2 fibers, 3 reads, 1 defect, 1 interruption |
| `Fibers` | Fork, join, nested blocks, a scoped context, an override | 3 fibers, 2 transactions (1 with an override), 1 scoped context, 2 reads, 1 flag change |
| `Stages` | The hook stages and what is registered meanwhile | 2 fibers, 1 read, 2 hooks, every outcome, 2 defects, 1 interruption, 2 changes |
| `TimedCall` | The count of abandoned calls, and `BoundedWait` | 3 calls, 1 uninterruptible, cap 1 |

`Cache` and `CachePR` use `SYMMETRY`; the liveness property never does.

## Constants

| Constant | Meaning |
|:--|:--|
| `Fibers`, `Roots` | The fibers, and those that exist from the start. The others are forked |
| `Txs`, `OvTxs` | The transactions, and those opened with an override of the key |
| `Kinds` | The resolvers a read can ask for. A cached value answers reads of its own kind |
| `NHooks` | Registered hooks, at most 2: one at the API level and one at the client level |
| `Outcomes` | What the provider call can give: `ok`, `coded` (an error code), `noAnswer` (not ready, timeout, a throw), `undecodable`, `died` |
| `MaxReads`, `MaxFlag` | Evaluations started, and changes of the provider's value |
| `MaxDefects`, `MaxIntr` | Hooks that die, and interruptions of a caller |
| `MaxCtx`, `MaxOps` | `withContext` blocks, and changes to the registered hooks, contexts and flag types (the teardown is one) |
| `Calls`, `Uninterruptible`, `Cap` | `TimedCall`: the calls, those whose caller is uninterruptible, and `maxAbandonedCalls` |

## Variables

| Variable | The code |
|:--|:--|
| `prov` | The provider's current answer |
| `st`, `ent` | Per transaction, whether its block runs and `TransactionState.evaluated`: the key's entries with their reader counts |
| `txRef`, `ctxRef` | `transactionRef` and `fiberContextRef` |
| `inh`, `frames`, `life` | What a fiber was forked with, the blocks it is inside, and whether it runs |
| `ev` | A fiber's evaluation: where it is, what it read, its outcome and which hooks each stage ran |
| `tiers`, `levels` | `hookTiers` and `contextLevels` |
| `supports`, `down` | Each hook's `supportedFlagTypes`, and how far the teardown is |
| `served`, `kept`, `late`, `misnest` | History, for the invariants |
| `caller`, `state`, `fiber`, `hung`, `count`, `killed` | `TimedCall`: the caller, `TimedCall.State`, the call's fiber, the provider, `abandonedCalls`, and a pending interrupt |

## Actions and the code

| `Evaluation.tla` | Code |
|:--|:--|
| `OpenTx` | `transactionEither`: a new `TransactionState` under `locally`, or `NestedPolicy.Reuse`. `Fail` changes nothing |
| `OpenCtx`, `Close` | `withContext`; the end of a block, however it ends, with `TransactionState.close` |
| `Fork`, `Join`, `EndFiber` | The `FiberRef`s: a child gets the values, a join keeps the joiner's (`FeatureFlagsState.make`) |
| `Start` | `Evaluator.effectiveContext`: `contextLevels` in one read, then the fiber's ref |
| `Select` | `HookPipeline.runWithHooks`: `hookTiers` in one read, `FeatureHook.supporting` once |
| `Before`, `After`, `Finally` | The stages, each one step that picks the hook that dies. A dying `after` also runs `withdraw` and the `error` stage |
| `ErrorDies` | A hook dies in `error`: the others still run and the outcome stays |
| `Lookup` | `openTransaction`, then `getOverride` or `getCachedEvaluation` |
| `Claim` | `TransactionState.claim`. A withdrawn entry sends a cache hit back to `Lookup` and a recording read back to `Record` |
| `Call` | The readiness gate, the provider call and the decode |
| `Record` | `TransactionState.record` |
| `Done` | The caller gets its outcome |
| `Interrupt` | The caller's interruption; only `finallyAfter` still runs |
| `ChangeFlag` | The provider's flag changes |
| `MoveHook`, `SetLevel`, `FlipType` | A hook added or removed, a global or client context set, a hook changing its `supportedFlagTypes` |
| `TearDownHooks`, `TearDownLevels` | `shutdown()` clearing both pairs |

| `TimedCall.tla` | Code (`Evaluator.evaluateFromClient`, `TimedCall`, `Timeouts`) |
|:--|:--|
| `Begin` | The cap check, then the fork of the call |
| `StartCall`, `Enter`, `Cut`, `NeverRuns` | `start()`, the provider call, an interrupt between the two, an interrupt before the fiber runs |
| `Return`, `Release` | The provider answers |
| `End`, `Decrement` | `end()`: the state, then the count |
| `Answer` | The caller gets the answer |
| `Timeout`, `Interrupt` | The timer fires; the caller is interrupted |
| `Abandon`, `Increment` | `abandon()`: the state, then the count |

## Invariants

| Property | What it says |
|:--|:--|
| `OneValuePerKind` | The reads of a transaction that were answered agree, per kind |
| `ServedIsRecorded` | A value a read was served stays in the transaction |
| `RecordedIsServed` | A value in the transaction is one a read was served, or one an interrupted read, or a read whose `after` died once the block had ended, left |
| `ClosedIsFrozen` | An ended transaction does not change |
| `NoUseAfterBlock` | No read is given an ended transaction |
| `NestingRespected` | A nested block opens no transaction of its own |
| `FiberIsolation` | A fiber's refs hold its innermost block's values, or those it was forked with: a join changes neither |
| `HooksHeldTogether`, `ContextsHeldTogether` | The pair an evaluation uses was registered as a pair at some moment since it started |
| `OneHookList` | `finallyAfter` runs once on each hook picked for the evaluation |
| `ErrorReachesAll` | Unless the evaluation succeeds or is interrupted, `error` reaches every picked hook |
| `AfterOnlyWhenClean` | `after` runs only for an answer without an error code |
| `OutcomeKept` | A dying `error` or `finallyAfter` hook does not change the outcome |
| `DetailsMatchServed` | `finallyAfter` is handed what the caller gets, or nothing when there was no answer |
| `CountedWhileAbandoned` | A provider call whose caller has left is counted as abandoned |
| `NoDrift`, `CountIsAbandoned` | The count is the abandoned calls still running, and ends at zero |
| `SkippedNeverCalled` | A call skipped by its caller never reaches the provider |
| `BoundedWait` | Liveness: a waiting caller is answered or leaves, although the provider may never answer |

A transaction with an override is left out of `OneValuePerKind`, `ServedIsRecorded` and `RecordedIsServed`: there the
latest override read decides what is shown.

`mutants.py` puts each bug the design excludes back into a model and requires the property named for it to fail, so no
property holds for nothing. Its last case is not a bug: it requires that an uninterruptible caller waiting on a hung
call is reachable, without which `BoundedWait` would say little.

## Left out

- Provider swaps, beyond a call the readiness gate fails (`formal/lifecycle`) and the event lane (`formal/lane`).
- `cacheEvaluations = false`.
- Numeric reads, which share one cache entry, and a cached value that does not decode as the type a later read asks for.
- An override of the wrong type, and the transaction's own context and the `ContextSource`.
- Invocation hooks, a hook whose `supportedFlagTypes` throws, and Java SDK hooks.
- An interruption of the `error` stage.

## What ties this to the code

`EvaluationTrace.tla` and `TimedCallTrace.tla` check recorded runs of the library against the two models.
`EvaluationBranchesSpec` and `EvaluationInterruptionSpec` in testkit drive the branches with the evaluation probe,
recording hooks and a recording provider; with `ZOF_TRACE=1` each run writes its lines under
`ZOF_TRACE_DIR/evaluation`. `trace_labels.py` turns them into labels and `validate.py` has TLC search for a behaviour of
each model that takes them in order; `--coverage` also fails when an action is taken by no accepted run.
`trace-map.md` says which line records each action and which actions are silent.
The fixtures named `recorded-…` under `traces/accept` are runs of those specs, and together take every counted action. The
others are written from the models.

```sh
python3 validate.py tla2tools.jar CommunityModules-deps.jar --selftest traces   # the fixtures, both ways
python3 preconditions.py tla2tools.jar CommunityModules-deps.jar               # each guard has a reject fixture
ZOF_TRACE=1 ZOF_TRACE_DIR=/abs/dir sbt "testkit/testOnly *EvaluationBranchesSpec *EvaluationInterruptionSpec"
python3 validate.py tla2tools.jar CommunityModules-deps.jar /abs/dir/evaluation --coverage
```

The `evaluation-traces` job of the `Formal model` workflow runs these on the pull requests that change a path in that
workflow's filter. `code-paths` lists the code the models describe: a pull request that changes one of those files
without changing this directory states why in its description, with a line `formal/evaluation: unaffected because
<reason>`, which the `model-or-reason` job checks.
