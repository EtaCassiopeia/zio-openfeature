# Spec validation changelog: the event lane at the lifecycle boundary (`base.tla`)

Phase 3 of the zof-lane-1 run (2026-12-09). Inputs: `base.tla`, `MC.tla`/`MC.cfg`, `Trace.tla`/`Trace.cfg`, the
27 recorded traces in `traces/`, `instrumentation-spec.md`, `harness/`.

## Round 0 - Initialization

- [note] Trace.cfg: acceptance is `POSTCONDITION TraceMatched`, not `PROPERTIES TraceMatched`. Kept as it is. The trace
  spec has silent steps, so acceptance is existential (some behaviour consumes every label, as in formal/lifecycle's
  TraceValidation); `TraceMatched` reads TLC register 0 (the furthest label matched) and is false unless the whole
  trace was consumed. As a `PROPERTY` it would be read as a state predicate of the initial state (always false), and
  the temporal `TraceMatchedProp` fails on every dead branch a silent step leaves. Negative control: the fixture
  `reject-swapdone-before-gatedown.ndjson` is rejected ("Postcondition TraceMatched ... is false", 11 of 15 labels
  matched, next `SwapDone`), so an unconsumed trace cannot pass.

## Round 1 - Trace Validation

- [note] All 27 recorded traces accepted (`harness/validate_traces.py -j 5`); the 6 accept fixtures in
  `spec/trace-fixtures/` accepted, the 2 reject fixtures rejected. No spec change.
- [note] Audit (Phase 1, step 6): the must-cover interaction "a provider that emits from inside `initialize()` or from
  its own threads" had no trace reaching it, and no reason was recorded. `harness/INSTRUMENTATION.md` also kept a known
  rejection open (the SDK writes READY after `InitReturned`; base.tla wrote it at `InitOutcome`). Three init-window
  scenarios were added for Round 2 (`LaneScenarioTraceSpec`: `init-stale-hang`, `init-stale-inside`,
  `init-returned-held`), built through the public factories with FaultyProvider and a `LifecycleProbe` hold at
  `InitReturned`. Probes were reused; no main code was touched.

## Round 1 - Model Checking

- [note] MC.cfg: no violation, exhaustive (2,419,091 states, 533,242 distinct, depth 35; `output/MC_round1_bfs.out`).
  No spec change. Not convergence: the Round 1 audit was incomplete (above).

## Round 2 - Trace Validation

- [note] The three new traces were rejected by the Round 1 spec: `lane-init-stale-hang-00ca9ac3.ndjson` and
  `lane-init-stale-inside-ec17f6dd.ndjson` at 11 of 25 labels (next `ApplySignal`: the swap's `SwapSucceeded`), and
  `lane-init-returned-held-076cfb93.ndjson` at 19 of 25 (next `SlotSeen`).
- [fix] SdkInitReturnOk/SdkInitReturnFail, new SdkInitPublish: the model wrote the slot's READY/ERROR, ran
  afterInit/afterError and queued `shutDownOld` at the step where the wrapper's `initialize()` returned. SDK 1.23.0's
  FeatureProviderStateManager.initialize calls `setState(READY)` only after the call returns, and the init task's
  `afterInit` follows. The return now records the attempt's outcome and leaves `ipub`. `SdkInitPublish` later does the
  FPSM write, the handlers and `shutDownOld`. `Owed` counts a published-but-not-yet-run `shutDownOld`, and `Quiet`
  requires `ipub = {}` (Trace: lane-init-returned-held-076cfb93.ndjson).
- [fix] MPEnqueue/EmitterRun/LibSettleOk/LibSettleTimeout: the settle completed only on the attempt's outcome. In the
  code a STALE the provider reports while its attempt is entered is enqueued with a callback that completes the
  attempt's `stale` (ManagedProvider.scala:427-429), and `settleManaged` completes on the first of stale, outcome or
  superseded. Events now carry `k` (the attempt's manager id when tagged at enqueue). The emitter task's delivery sets
  `stl[w]`, and `LibSettleOk` accepts `attempt = "ok" \/ stl[w]`. `LibSettleTimeout` also covers awaitWritten's bound
  (attempt settled, slot still NOT_READY). `LibBind`/`LibReclaim` reset `stl` (Traces:
  lane-init-stale-hang-00ca9ac3.ndjson, lane-init-stale-inside-ec17f6dd.ndjson).
- [note] After the fixes all 30 traces were accepted, and the fixtures behaved as before (6 accept, 2 reject). No trace
  was dropped and no comparison loosened. `harness/trace-coverage.md` was recounted on this spec: 12/33 under the
  reference's rule, where an inferred silent step covers nothing. Each of the 20 forced silent actions records why it
  has no record of its own (no probe point, and the run forbids new main-code instrumentation).

## Round 2 - Model Checking

- [note] MC.cfg: no violation, exhaustive (3,107,025 states, 675,963 distinct, depth 37; `output/MC_round2_bfs.out`).
  No spec change in this phase. base.tla and Trace.tla are unchanged since the fixes above. Both phases pass on the
  same spec, and the coverage audit describes it: converged in Round 2.

## Bug Hunting

- [note] Ran every `MC_hunt_*` config (S1-S9) plus three added for the must-cover interactions: S10 (init window),
  S11 (rollback with a STALE settle) and S12 (swap back with STALE/ERROR around the shutdown). Each ran BFS to
  exhaustion once the analysed invariants were disabled (`_cN` continuations, `MC_followup_*`) or filtered
  (`MCX_*`), so no simulation follow-up was needed. All output is in `output/`, and TLC's trace dumps are in
  `output/ttrace/`.
- [note] No spec change during hunting: `base.tla`, `MC.tla` and `MC.cfg` are as converged. `MCX.tla` extends `MC`
  with two history ghosts, used only by filtered invariants: `dropMP` for `NoDropWhileBoundNotD1` and `lastSW` for
  `StatusFollowsSlotWhenQuietNotD6`. A positive control (`MCX_control_s2_switch.cfg`) shows the D-6 filter still
  fires on another mechanism.
- [bug] SdkInitCheck: InitNotSkipped, D-7 / MC-1 (Case C). A lane emission reaches a freshly bound manager before the
  SDK's init task checks NOT_READY. The source is either the new provider's own pre-init event (swap route) or the
  previous provider's event queued during a failed swap and written after the rollback's `bindReclaiming`
  (rollback route). The SDK then skips `initialize()`, the attempt never enters, the settle times out, and the
  provider is refused with `StillInitializing` for good (output/MC_hunt_s7_rollback_bfs1.out,
  output/MC_hunt_s1_swap_bfs1.out; also S6, S9, S10, S11, S12).
- [bug] EnqueueOn/LaneEmit: NoDropWhileBound, D-1 / MC-2 (Case C). A CachingProvider or CircuitBreakerProvider
  installed again after its one-shot `shutdown()` re-attaches its delegate, but its lane is closed. Every delegate
  event is dropped while it is bound, and the delegate is never shut down again (output/MC_hunt_s3_extras_reinit_bfs1.out;
  also output/MC_hunt_s9_lock_chain_bfs2.out).
- [bug] BridgeApply: NoStaleFatal, D-5 / MC-3 (Case C). A's FATAL handler passes the identity guard, then applies
  after a whole swap. Fatal bypasses the in-step slot read, so the healthy new provider goes Fatal (sticky)
  (output/MC_hunt_s5_stale_fatal_bfs1.out).
- [bug] EmitterRun: NoOldCycleWrite, D-8 / MC-4 (Case C). An event the old cycle's callback received is enqueued on
  `currentLane` after a swap back started a new cycle, and lands on the new registration
  (output/MC_hunt_s8_old_cycle_bfs1.out). A new route was also found: the delegate emits after its `shutdown()`
  returned, while still attached (output/MCX_hunt_s12_swapback_stale.out).
- [bug] LibReconcileApply: StatusFollowsSlotWhenQuiet, D-6 / MC-5 (Case C). The post-swap reconcile reads the slot,
  and a newer write and its handler land before the reconcile applies that stale read. This happens after a
  successful swap, a rollback, a timed-out swap and a swap back (output/MC_followup_s6_d6_bfs.out,
  output/MC_hunt_s1_swap_bfs2.out, output/MC_hunt_s7_rollback_bfs2.out, output/MC_hunt_s8_old_cycle_bfs2.out).
- [bug] LibSwitchTo: SwitchCarriesNoOldState, D-3 / MC-6 (Case C). After `fromAcquireAsync`'s switch, the slot keeps
  the fallback's STALE/ERROR for the healthy stack. The status either keeps it too or reads Ready against it
  (output/MC_hunt_s2_switch_bfs1.out, output/MC_hunt_s2_switch_bfs2.out).
- [bug] EmitterRun: NoStragglerAfterSwitch, D-2 / MC-7 (Case C). A fallback emission whose `current eq provider`
  check passed before `switchTo` is enqueued after the stack's events. It carries the stack's name, so it passes the
  identity guard (output/MC_followup_s2_d2_bfs.out).
- [bug] CBEvalFail/CBEnqueue: BreakerAgrees, D-4 / MC-8 (Case C). The breaker's decision and its enqueue are not
  atomic. A delegate READY decided while the circuit was closed is enqueued after the STALE of the failure that
  opened it, which leaves status Ready with the circuit open (output/MC_hunt_s4_breaker_bfs1.out).
- [note] Priority questions:
  - Q1: no inversion of a's pre-swap event after b's. WritesOnlyOwnManager and SlotReflectsBound hold in the
    exhaustive MC_followup_s1_q1 and MCX_hunt_s1_swap.
  - Q3: no deadlock, and NoLaneWaitUnderWriteLock holds. S9 ran with deadlock checking: MC_followup_s9_q3,
    MC_hunt_s9_lock_chain_c2 and MCX_hunt_s9_lock_chain are exhaustive.
  - Q2: Bugs 1, 2, 4 and 5.
  - Q4: the Round 2 fidelity fixes.
- [note] Not reported, already documented: a provider that reports STALE inside `initialize()` and then throws.
  The swap settles Stale and succeeds, the SDK skips `shutDownOld`, and the previous provider is never shut down.
  formal/lifecycle/README.md:548-553 lists this as outside its model. Also not reported: SDK 1.23.0 behaviour, the
  3 s close bound, `setProviderAndWait`, and filed issues #1096-#1102 and #1106-#1111 (no new path to them found).
  Details are in `bug-report.md`; the same findings are in `findings.json` (MC-1 to MC-8).

## Result
Converged in 2 rounds. Bug hunting: 8 bugs found.
