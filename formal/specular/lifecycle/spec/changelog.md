# Spec Validation Changelog: zio-openfeature provider lifecycle

Spec under validation: `base.tla` (extends the supplied `Lifecycle.tla`, unchanged), `MC.tla`, `Trace.tla`
(extends the supplied `TraceValidation.tla`, unchanged).

## Round 0 - Initialization

- [note] Trace.cfg: acceptance is `POSTCONDITION TraceMatched`, not `PROPERTIES TraceMatched`. Kept on purpose: the
  trace check is existential (the SDK's steps are free, as in the supplied `TraceValidation.tla`'s `TraceNotDone`), and a
  universal `<>(i = Len(Trace))` rejects accepted fixtures on dead branches (modeling-brief-harness.md Sec. 3). The
  postcondition is false unless some behaviour consumed every label (TLC register 42), so a trace that is not consumed
  is rejected, which is what the rule protects against. Checked on a reject fixture
  (`supplement/reject__swap-back-before-the-sdk-shutdown-without-admit-elapsed`): "TRACE REJECTED: labels matched 5
  of 13", postcondition false.
- [note] `ValidatePostState` is not a stub: every library label compares the fields its action writes
  (instrumentation-spec.md Sec. 5).

## Round 1 - Trace Validation

- [note] All 565 labels files accepted on the spec as delivered (`run_trace_validation_parallel`, 3 batches).
- [note] Coverage recount on the delivered spec: 21/31 actions (67.7%), below the 90% target, and Scenario rows with
  no trace reaching their trigger: S4/D-3's two-instance run was not converted (Trace.tla followed one instance), a
  late `ShutdownReturned` outside a teardown was free (`running` never compared), the owner's teardown of a live
  non-owner had no run, and evaluations had none (`MaxEvals = 0`). Phase 1 step 6: scenarios and labels added below.
- [fix-harness] ShutdownReturnsLate: the late return of a shutdown a StillShuttingDown refusal waited on was a free
  step, so `running` was never compared; the converter now emits a `ShutdownReturnsLate` label (a return outside a
  teardown, of a call made outside one, with a refusal of the same provider in between) and `ValidatePostState`
  checks `~running'[p]` (Trace: scenario-still-shutting-down-cf5dc69e.labels.ndjson)
- [fix-harness] SwapRefused: a refused `setProvider` left no record. S2 and the owner's-teardown scenario now record
  `SwapRefusedStillShuttingDown(p)` / `SwapRefusedClosed(p)` through `TraceProbe.environment` (test code), and
  `Trace.tla` checks the refusal's guard without a step (`AdmitGuards(p) /\ running[p]`, or `shutDown \/ closed`)
  (Trace: scenario-still-shutting-down-cf5dc69e.labels.ndjson, scenario-owner-teardown-4b744b00.labels.ndjson)
- [fix-harness] SiblingMovesOff, SdkShutDownSibling: S4/D-3's two-instance run is now projected onto the instance
  whose build binds the Begin line's provider; the sibling's successful swap off `x` (registered later by this
  instance) becomes `SiblingMovesOff(x)` and the SDK's executor's shutdown of `x` `SdkShutDownSibling(x)`, with
  `sibPending` and `shuts` compared (instrumentation-spec Sec. 3.3) (Trace: scenario-siblings-02036fdc.labels.ndjson)
- [fix-harness] SiblingOwnerTearDown: new scenario "S4, owner's teardown": a non-owner is live when the API's owner
  closes; the owner's `RetireSiblings` and the non-owner's retirement become one `SiblingOwnerTearDown` label with
  the status written and the teardown's counts (`WroteStatus`, `shutDown'`, `TornDownPost(TRUE)`); the non-owner's
  next `setProvider` is refused Closed (Trace: scenario-owner-teardown-4b744b00.labels.ndjson)
- [fix-harness] EvalRead, EvalCheck, EvalCall, EvalReturn: recorded runs carried no evaluations. New scenario "E"
  records them through a test `EvaluationProbe` (`FeatureFlagsFactories.build(evaluationProbe = ...)`, no main-code
  change): answered, refused at the status check during a swap, and refused at the re-check after a swap moved past
  an evaluation held at `StatusGate`. `Trace.cfg` and `TraceCov.cfg` take `MaxEvals <- TrEvals` (the labels' highest
  slot) instead of `MaxEvals = 0` (Trace: scenario-eval-gating-0825430b.labels.ndjson)
- [fix] TrShutNext: the SDK's deferred `SdkShutDownOld` (free) could not run before a `SwapRefused` check or a
  `SiblingOwnerTearDown` label, so the S2 and owner's-teardown runs were rejected ("labels matched k of n"); both
  labels are added to the set a queued SDK shutdown may precede, as `SwapStart`, `ShutdownDone` and `ScopeClose` were
  (Trace: scenario-still-shutting-down-cf5dc69e.labels.ndjson, scenario-owner-teardown-4b744b00.labels.ndjson)
- [note] S5 (tried, for SwapRollbackRefused): a sibling's timed-out swap queues the SDK's shutdown of the provider
  this instance would roll back to. The refusal comes at swap start (`ShutdownQueued`, `runSwap`'s check of the
  provider it swaps off, `ApiInstances.shutdownQueued`, FFL:782-783), before any bind, so no rollback is refused. With FFL:844-855 excluding
  StillInitializing, `claimSwapOff` refusing another slot and ClaimedElsewhere needing another API, SwapRollbackRefused
  is unreachable through the public API; the reason is recorded in trace-coverage.md
  (Trace: scenario-swap-off-queued-30181588.labels.ndjson)
- [note] The 9 scenario runs were re-recorded with the extended spec (all 9 tests pass); they replace the 6 Phase 2.5
  scenario recordings. The 560 other labels files are byte-identical under the new converter.
- [bug] SwapStartAdmitElapsed: the trace shows the code breaking a promise. S1/D-1's run is accepted only by
  behaviours that break BoundNotShutDown and ServedNotShutDown: the swap back is admitted after Admit's 3 s wait elapsed
  with the SDK's `shutDownOld` still queued, and the late call shuts the reinstalled provider down while the instance
  reports Ready. Both invariants are already in the spec and enabled in MC_hunt_admit_elapsed.cfg, so none is added
  (Trace: scenario-admit-elapsed-9d9d5ff5.labels.ndjson)
- [bug] OrphanResolvedWaitElapsed, SwapStartReleased: the trace shows the code breaking a promise. S3/D-2's run is
  accepted only by behaviours that break BoundNotShutDown and ServedNotShutDown: the watcher's wait elapses, it shuts
  the previous provider down itself, a swap reinstalls it with no wait, and the SDK's queued call shuts it down again
  while it serves. Invariants already enabled in MC_hunt_watcher_elapsed.cfg
  (Trace: scenario-watcher-elapsed-911c663e.labels.ndjson)
- [bug] SiblingMovesOff, SdkShutDownSibling: the trace shows the code breaking a promise. S4/D-3's run, projected onto
  the owner, is accepted only by behaviours that break BoundNotShutDown and ServedNotShutDown: a sibling's queued SDK
  shutdown of x reaches x after this instance's swap to it succeeded. Invariants already enabled in
  MC_hunt_siblings.cfg (Trace: scenario-siblings-02036fdc.labels.ndjson)
- [note] Phase 1 end: all 569 labels files accepted (`run_trace_validation_parallel`, 3 batches of 190/190/189, and
  `harness/validate_traces.py`); the reject fixture is still rejected ("labels matched 5 of 13"). No regression.
  Coverage recount: 29/31 actions (93.5%); not covered, with reasons: SdkShutDownOldAbsorbed (no record without a
  main-code point) and SwapRollbackRefused (unreachable through the public API). Every Scenario and MC ledger row has
  an accepted trace reaching its trigger path (harness/trace-coverage.md). `base.tla` unchanged; Trace.tla, Trace.cfg
  and the harness changed.
- [note] After hunting, `harness/src/LifecycleScenarioTraceSpec.scala` was reformatted with the repository's scalafmt
  (layout only; `testkit/Test/scalafmtCheck` passes and its 9 tests pass again, run without recording). The recorded
  scenario traces come from the same code. The source tree is restored to a clean `a566340` (`harness/clean.sh`);
  `harness/run.sh` re-applies the spec.

## Round 1 - Model Checking

- [note] MC.cfg (every supplement fault bounded to 0, Shutdowns.cfg-sized bounds): no violation. BFS exhaustive,
  877,076 distinct states, depth 23, 7 s, 10 workers (`spec/output/MC_round1_bfs.out`). No spec or invariant change.
- [note] Convergence: Phase 2 changed nothing, and Phase 1's changes (Trace.tla, Trace.cfg, harness) precede this
  Phase 2 run; `base.tla`/`MC.tla` are unchanged since Round 0. Converged in Round 1; harness/trace-coverage.md
  describes this spec.

## Result

Converged in 1 round. Bug hunting: 3 bugs found: MC-1/D-1 (MC_hunt_admit_elapsed.cfg), MC-4/D-2
(MC_hunt_watcher_elapsed.cfg) and MC-5/D-3 (MC_hunt_siblings.cfg), each `BoundNotShutDown` then `ServedNotShutDown`,
and each also reproduced by a recorded run. MC_hunt_still_shutting_down.cfg and MC_hunt_rollback_timeout.cfg hold
(exhaustive). The liveness configs hold over complete state spaces with reachable premises, and MC_witness.cfg reaches
every new branch. No spec change during hunting (`spec/bug-report.md`, `spec/findings.json`, outputs in `spec/output/`).
