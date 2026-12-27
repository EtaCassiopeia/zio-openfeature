# Evaluation-pipeline trace harness

This guide explains how the traces in `out/traces/` are produced, where each line comes
from, and how to change them. The harness adds no code to the library. It records through the library's own
`EvaluationProbe` extension point, passed as `FeatureFlagsFactories.build(..., evaluationProbe = recorder)`. Around
the probe it uses user hooks, the testkit's `FaultyProvider` and the test's own API calls.

## One totally ordered log

modeling-brief.md 1.2 files the system under Category B ("Concurrent / Runtime"). The harness still uses the
**single-file approach with no timebox**:

- `Trace.tla` replays one totally ordered log: a cursor `l` over `TraceLog`, plus silent steps between lines. It has no
  interval or partial-order machinery, so a per-thread timebox trace could not be replayed without a different trace
  spec.
- Every ordering a scenario depends on is forced:
  - probe holds park a fiber at a point after its line is written;
  - promises sequence the fibers;
  - `TestClock` fires the timeout.
  The order of the lines is therefore the order of the steps, and no race is left for an interval to resolve.
- The recorder takes no lock. A line's position is one `AtomicLong` increment (`seq`), and lines go to a
  `ConcurrentLinkedQueue`. The probe runs between the library's steps, which is where `EvaluationProbe` was designed
  to run, and never inside a critical section.
- The races the model splits finer than any probe point cannot be shown by placing probes without adding main-code
  instrumentation. These are the two hook-list reads (OBS-1), the context reads (OBS-2) and `abandon`'s two CASes
  (OBS-4). The stress runs reach them by repetition instead (see "Stress runs").

Also:
- There is no network.
- The steps the traces order are ZIO effects of a microsecond or more.
- The probe exists for this use, and recording through it changes no observable behaviour.
- The library is not a lock-free structure.

## Files

| File | What it is |
|------|------------|
| `harness/src/PipelineTraceRecorder.scala` | The recorder (an `EvaluationProbe`), fiber tags, probe holds, `TraceHook` (the user hook that writes the `Hook*` lines) |
| `harness/src/EvaluationPipelineTraceSpec.scala` | The scenarios: 36 deterministic ones and 3 stress runs, one trace file each |
| `harness/apply.sh`, `harness/clean.sh` | Copy both files into `testkit/src/test/scala-3/zio/openfeature/testkit/`, and remove the copies |
| `harness/run.sh` | Apply, build, record, validate, count coverage, report line counts |
| `harness/validate_traces.py` | Runs TLC on every trace with `spec/Trace.cfg`; for each accepted trace, dumps the accepting behaviour with `harness/coverage/TraceCov.tla` |
| `harness/coverage/TraceCov.tla`, `.cfg` | Trace.tla's step relation, with each step labelled by the actions of `Next` it satisfies (coverage only, never a verdict) |
| `harness/coverage.py` | Writes `out/trace-coverage.md` from `out/validation/` and `out/stress/` (`harness/trace-coverage.md` is the archived run's) |
| `out/validation/` | The last run's verdicts (`summary.tsv`), one `<run>.json` per trace, and the TLC log of each rejected trace |
| `out/stress/` | The stress runs' outcomes: attempts made, hit or not, and what the hit showed |

## Rebuild and re-run

From the repository root:

```sh
export TLA_JARS=/path/to/Specular/lib
bash formal/specular/evaluation/harness/run.sh
bash formal/specular/evaluation/harness/clean.sh
```

- **Defaults:** `ZOF_SOURCE` defaults to this repository. Output goes to `formal/specular/evaluation/out/`.
- **Needs:** `TLA_JARS`, a JDK 17 or newer, `sbt` and `python3`.
- **Exit status:** the script exits non-zero when the test run fails or a trace is rejected. Since validation Round 1
  (`spec/changelog.md`) the spec accepts every trace; see "Traces the current spec rejects".

To iterate on a single scenario, from the repository root:

```sh
E=$PWD/formal/specular/evaluation
bash $E/harness/apply.sh
ZOF_PIPELINE_TRACE_DIR=$E/out/traces \
  sbt "testkit/testOnly zio.openfeature.testkit.EvaluationPipelineTraceSpec -- -t timed_timeout_hung"
cd $E/spec && JSON=$E/out/traces/timed_timeout_hung.ndjson \
  java -DTLA-Library=$PWD -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" tlc2.TLC \
  -workers 1 -noGenerateSpecTE -metadir "${TMPDIR:-/tmp}/zof-tlc" -config Trace.cfg Trace.tla
```

These are the flags `validate_traces.py` passes. `-noGenerateSpecTE` and `-metadir` keep TLC's files out of `spec/`.

Edit `harness/src/*.scala`, not the copies, then re-apply. To format, run `sbt testkit/Test/scalafmt` after applying
and copy the two files back.

## Where each line comes from

The applied files are verbatim copies, so the line numbers below hold in both places.

**Library points.** These are emitted by the library itself; the main code is unchanged.
`PipelineTraceRecorder.at` (PipelineTraceRecorder.scala:38) writes the line for each one.

| Line | Library call site |
|------|-------------------|
| `ContextMerged` | Evaluator.scala:493 |
| `BeforeHooks` | HookPipeline.scala:69 |
| `TransactionLookup` | Evaluator.scala:132 |
| `StatusGate` | Evaluator.scala:106 |
| `CallStarting` | Evaluator.scala:274. Runs on the disconnected call fiber D, which inherits the caller's tag |
| `CallForked` | Evaluator.scala:279 for a timed call, on D, inside `.uninterruptible`; Evaluator.scala:303 for an untimed call, on the caller |
| `CallReturned` | Evaluator.scala:247 |
| `Decoded` | Evaluator.scala:418 |
| `GateRechecked` | Evaluator.scala:107 |
| `AfterHooks` | HookPipeline.scala:122 |
| `ErrorHooks` | HookPipeline.scala:103 (typed failure) and :111 (coded resolution) |
| `FinallyAfter` | HookPipeline.scala:146 |

**Hook lines.** `TraceHook` (PipelineTraceRecorder.scala:147) writes these when the pipeline calls the hook:

| Line | Method | What it records |
|------|--------|-----------------|
| `HookBefore` | `before`, :171 | `g`/`c`/`s` from `HookContext.evaluationContext` |
| `HookAfter` | `after`, :179 | The value |
| `HookError` | `error`, :182 | The wire code |
| `HookFinally` | `finallyAfter`, :185 | `dnone`, or `dvalue` and `dcode` |

All four go through `stageCall`, :159, which also kills the hook when `dieAt` scheduled a death. The line then
carries `"dies":"true"`.

**Program lines.** The scenario fiber writes these around the API call it makes. The methods are in
EvaluationPipelineTraceSpec.scala:

| Line | Method | When it is written |
|------|--------|--------------------|
| `EvalStart`/`EvalEnd` | `Run.eval`, :99 | `EvalEnd` is written in the call's `onExit`, so it also sees interrupts and defects |
| `TxBegin`/`TxEnd`/`TxRejected` | `Run.tx`, :144 | `TxBegin` is the body's first effect. `TxEnd` carries the returned result's entries |
| `CtxBegin`/`CtxEnd` | `Run.ctx`, :162 | |
| `Fork` | :166 | Just before `.fork`; the child tags itself |
| `Join` | :169 | |
| `Await` | :172 | |
| `Observe` | :178 | |
| `AddApiHook`/`AddHook`/`ClearApiHooks`/`ClearHooks` | :185-188 | |
| `SetGlobal`/`SetClient` | :189-192 | |
| `Teardown` | :207 | After `ff.shutdown` returns |

**Environment lines.** The driver fiber `X` (the test fiber) writes these:

| Line | Method |
|------|--------|
| `Resume` | `Run.resume`, :211, which calls `PipelineTraceRecorder.resume`, :60 |
| `Interrupt` | :213, written just before `interruptFork` |
| `FlagChange` | :216, after `TestFeatureProvider.setFlag` |
| `Release` | :219, just before `FaultyProvider.release` |
| `ClockAdjust` | :221, just before `TestClock.adjust(1s)` |
| `Script` | :229 |
| `Abandoned` | :236, a read of `abandonedCallCount` |
| `Entered` | :241, a read of `FaultyProvider.entered` |

**Setup lines.** `writeSetup` (:264) writes them before the program runs.

**Line format.**
`{"seq":n,"point":P,"arg":"","tag":"trace"|"config","ts":"<epoch ns>","fiber":F,...}`
- This is TraceProbe's envelope, with `tag` and `ts` added.
- Every value is a string; Trace.tla's `Num` parses `0..64`.
- A held point carries `"hold":"true"`.
- `ts` is `Instant.now` in epoch nanoseconds.
- `write` (PipelineTraceRecorder.scala:83) writes the lines sorted by `seq`.

## Changing what is recorded

- **A field on a library point.** `at` records only the point and the fiber tag. Add a reading in `at` from state the
  test can reach (a `Ref` handed to the recorder, the `FeatureFlagsLive` instance). Nothing inside the library can be
  read without changing main code.
- **A field on a hook line.** Add a `"name" -> value` pair to the `fields` list of the `TraceHook` method.
- **A field on a program or environment line.** Pass another pair to `rec.line` in the `Run` method that wraps the call.
- **A new event.** Add a `Run` method that calls `rec.line("<Point>", fields*)` at the call it observes. Then add a
  wrapper to Trace.tla's `LineStep`; that is a spec change.
- **Moving a capture point.**
  - Program lines are written either as the body's first effect (`TxBegin`, `CtxBegin`: inside the scope) or once the
    call has returned (`*> rec.line`). `EvalEnd` sits in `onExit`.
  - A library point can only be where the library calls the probe. Moving one is a main-code change.

## Driving the order

- **Holds.** `rec.hold(fiber, point)` arms a hold for the next time the fiber tagged `fiber` reaches `point`.
  - The line is written with `"hold":"true"`, and then the fiber waits on a promise.
  - `Run.resume` waits until the hold is reached, writes `Resume` (with the held fiber's tag and `at`), and completes
    the promise.
  - A hold at `CallStarting` is interruptible. A hold at the timed `CallForked` or at `FinallyAfter` is inside an
    uninterruptible region.
- **Tags.** The tag is a `FiberRef[String]` with identity fork and a join that keeps the parent's value. The call fiber
  D therefore carries its caller's name, as Trace.tla expects.
- **Time.** `ClockAdjust` precedes `TestClock.adjust(1s)`. `adjust` first waits until every fiber under the test's
  supervisor is suspended (zio-test 2.1.27 TestClock.scala:307-367):
  - A fiber waiting at a hold counts as suspended.
  - A call parked in the provider stays Running, because `ZIO.attemptBlocking` holds a thread (ProviderCalls.scala:43-44).
  - So a timeout over a hung call starts its caller with `startOffClock` (:91), which runs it outside the test's
    supervisor, and waits for the timer's sleep with `awaitTimer` (:226). `timed_timeout_hung` and `cap_reject` use
    this.
- **Counts.** `Abandoned` and `Entered` re-read their count, yielding between reads with no sleep, until it equals the
  expected value or a bound is reached. The line records what was read.
- **The builder fiber.** The instance is built on a fiber of its own, then awaited rather than joined (`instance`, :293);
  see F-2.

## Where the harness departs from instrumentation-spec.md

1. **`Teardown` is written after `ff.shutdown` returns.** The scope's finalizer would run only after the program, and
   `ff.shutdown` is the one step that clears hooks and contexts (instrumentation-spec 3.2).
2. **Extra envelope fields.** Lines carry `tag` and `ts` in addition to TraceProbe's fields.
3. **`Fault.Throw` uses a Java `Error`.** The scripted throw is an `AssertionError`, a real throw at the provider's call
   site. The evaluation fails with GENERAL, which `HookError` and `EvalEnd` show; Trace.tla's `throw` outcome expects
   exactly that. `provider_coded_not_ready` (added in validation Round 1) throws the SDK's `ProviderNotReadyError`
   instead, an `Exception` the SDK's client catches and reports as the details' error code. Its `Script` lines name the
   fault `ThrowNotReady`, which Trace.tla's `Outcome` maps to the leaf outcome `codedNR` (PROVIDER_NOT_READY, promoted
   at `Decoded`).
4. **A Reuse block's `TxEnd` has no `tx` field.** The body returns the enclosing transaction's result.
5. **Holds are armed per (fiber tag, point), for the next occurrence only.**
6. **Context and hook labels are inputs.** They are the values the test passes (`g1`, `cP`, ...). The readings come
   from the code at later lines: `HookBefore`'s `g`/`c`/`s`, `EvalEnd`'s value and code, and the entries in `TxEnd` and
   `Observe`.
7. **The stress runs write two lines at once.** `moveApiHookToClient` (:197) and `setBoth` (:201) make two API calls
   back to back. Both lines are written once both calls have returned, so the driver does nothing else between the two
   changes. The trace then shows the two changes as adjacent steps. Where they fall among the other fiber's lines is
   decided by when the lines were written, and TLC checks that placement against what the hooks read.

## Observability findings

OBS-1 to OBS-9 (instrumentation-spec.md 3.1) all hold at this commit, and each shows in the traces as stated there. The
coverage report lists, for each silent action, where it runs silently.

OBS-8 is visible in `interrupt_call_forked_untimed`: `Entered 0` after an interrupt at the untimed `CallForked`.

OBS-9 has no trace. Its window lies between D's CAS and `.uninterruptible`, and no point sits there.

One limit is not about the probe. `TestClock.adjust` cannot drive a timeout over a provider call parked on a
supervised fiber (see "Time" above).

## Trace-spec gaps (for the validation phase)

- **F-1. ResumeLine finds the call fiber's hold through the caller's evaluation.**
  - `ResumeLine` (Trace.tla:573-581) applies a `Resume` at `CallForked` to D only while `ev[f].timed` holds.
    `FinishEval` resets that flag.
  - In the code, a timeout or an interrupt ends the caller's evaluation while D is still held. A `Resume` after that is
    applied to the caller's hold, so D never resumes in the model.
  - Evidence: `timed_timeout_late`, rejected at its `Abandoned 0`.
  - The deterministic scenarios hold the caller (at `CallReturned` or `FinallyAfter`) until D has been resumed.
  - Resolved in validation Round 1: a `Resume` at `CallForked` goes to D whenever D is held there (`hd[f]`), and
    `timed_timeout_late` is accepted.
- **F-2. The fiber that builds the instance owns an entry of the library's FiberRefs.**
  - `FeatureFlagsState` creates its two FiberRefs, `fiberContextRef` and `transactionRef`, with `FiberRef.make`
    (FeatureFlagsState.scala:32-33). In zio 2.1.27 that is
    `acquireRelease(succeed(ref).tap(_.update(identity)))(_.delete)` (FiberRef.scala:626-629).
  - So the building fiber holds an entry `(id, initial, 0)`, and every fiber forked from it inherits that entry.
  - With the entry present, `locally`'s restore is `setFiberRef(old)` rather than `resetFiberRef` (zio
    `setAndRestoreRefs`, FiberRef.scala:560-575). A later join then finds a common ancestor and leaves the joiner
    unchanged.
  - The model starts every fiber with no entry (base.tla `Init`, ZioFiberRefs.tla). With the builder as an ancestor of
    the program fibers, `tx_join_after_block` was rejected at the `HookBefore` after `Join C2`: the code gave `s = e`,
    and the model predicted `s = cP`, the leak.
  - Built on a separate fiber, the code leaks exactly as the model says (`s = cP`), and the trace is accepted.
  - The model therefore describes programs whose fibers do not descend from the builder. An application that builds
    the instance on its main fiber and forks from there behaves differently, and that bears on D-3 and D-4.
- **F-3. A call fiber interrupted while held at the timed `CallForked` still calls the provider.**
  - In the code, the point is inside `(probe.at(CallForked) *> effect).uninterruptible` (Evaluator.scala:279).
  - When the timer wins the race, zio's `disconnect` sends D the interrupt with `fiber.interruptAsFork` and does not
    wait for D. Because D is inside the uninterruptible region, the interrupt takes effect only after the provider
    returns.
  - In Trace.tla, once the hold is resumed:
    - `SilentCallFiber` (Trace.tla:227-230) lets `DTakeInterrupt` run, because its guard only excludes
      `hd = "CallForked"`.
    - The base `DEnter` requires `~(dIntr /\ ~dUnint)` (base.tla:856-862).
    - So the model takes the interrupt at `PreRegion` and never enters the provider.
  - Evidence: `timed_timeout`, rejected at `Entered 1`.
  - Secondary effect: `DTakeInterrupt` leaves `markD = "CallForked"`, so the fiber's next timed call enters the provider
    silently before its own `CallForked` line. A held variant of `cap_reject` (since replaced) was rejected for this
    reason.
  - A fix: treat a D past its `CallForked` line as inside the region. Allow no `DTakeInterrupt` while
    `markD = "CallForked"`, and let the entry ignore `dIntr` there.
  - Resolved in validation Round 1, in base.tla: `DEnterRegion` (the `CallForked` point, `PreRegion` -> `InRegion`,
    takes no interrupt) and `DEnter` (`InRegion` -> `InProvider`) replace the single entry step, and `markD` is gone.
    `timed_timeout` is accepted.
  - `timed_timeout_hung` reaches the same path, timeout over a Running call, counted and then released, with the call
    parked in the provider instead of held, and it is accepted.
- **F-4 (minor). Trace.tla does not filter lines on `tag`.** `RawLog` keeps every line, and `TraceLog` drops only the
  Setup points. Any other line rejects the trace, so the harness writes only the points the spec defines.

## Traces the current spec rejects

None since validation Round 1 (`spec/changelog.md`). Before it, three were kept on purpose:

| Trace | Why it was rejected | Now |
|-------|---------------------|-----|
| `timed_timeout` | F-3 | Accepted (DEnterRegion/DEnter split) |
| `timed_timeout_late` | F-1 | Accepted (ResumeLine follows `hd`) |
| `stress_torn_hooks` | OBS-1: Trace.tla applied both hook-list reads right after `ContextMerged` | Accepted: the silent reads wait for the step at which the refs give the list the evaluation shows |

## Stress runs

| Stress run | Hits when | Trace |
|------------|-----------|-------|
| `stress_torn_hooks` (D-5) | h1's `before` runs other than once in one evaluation (`ran != 1`) | Accepted. The hit is not D-5: h1 ran 0 times, P read both tiers between X's clear and X's add, a state that existed. D-5's torn read is h1 running twice (the API list read before the clear, the client list after the add); the check also counts 0 runs |
| `stress_torn_context` (D-6) | The before hook sees `g0` with `c1` | Accepted. Trace.tla applies the global read at `EvalStart` and the client read at `ContextMerged`, and the driver's lines fell between them |
| `stress_uncounted_call` (D-13) | The call fiber's CAS lands between `abandon`'s two CASes, so the call runs uncounted | Each attempt resumes the held call fiber after a different number of yields following the interrupt |

How the runs work:
- Each run repeats one attempt on a fresh instance: at most 5000 attempts, within 60 s of wall time, with no sleep.
- The run stops at the first attempt that shows the interleaving, and only that attempt's trace is written.
- The outcome goes to `out/stress/<name>.json`.
- The runs are not deterministic. A rerun may hit at another attempt or not at all, and then no trace is written for
  that run; `trace-coverage.md` reports which happened.
- In the run that produced the run's `traces/` (`bash harness/run.sh`, 48 s end to end):
  - `stress_torn_hooks` hit at attempt 32.
  - `stress_torn_context` hit at attempt 2564.
  - `stress_uncounted_call` did not hit in 5000 attempts.

  An earlier run hit at attempts 12 and 3590, and also missed D-13.
