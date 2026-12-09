# Changelog: spec validation (provider acquisition, `base.tla`)

## Round 0 - Initialization
- [fix-harness] Trace.cfg: had no `PROPERTIES TraceMatched` (it held the supplied protocol's `INVARIANT TraceNotDone`, which the supplied drivers write into a config of their own and never read from this file). Trace.cfg now checks `TraceMatched` under `TraceFairSpec` (new in Trace.tla: weak fairness on `TraceStep`), with the run's constants read from its first label (`RunOwning`, `RunUserShuts`, `RunMaxAttempts`, moved from TraceCheck.tla to Trace.tla). Without fairness the property fails on every run by stuttering, which is why the earlier phase had left it out. Every run is now validated in two forms that must agree: Trace.cfg ("every behaviour that follows the labels takes all of them") and TraceCheck.cfg (`POSTCONDITION TraceAccepted`, "some behaviour takes all of them"). Checked: a recorded run is accepted, `label-smoke/reject/retry-before-rejection-released` is rejected with `TraceMatched` violated after label 1.

## Round 1 - Trace Validation
- No fix needed. 61/61 recorded runs (`traces/labels/`) pass with `TraceCheck.cfg` (`TraceAccepted`) and 61/61 with `Trace.cfg` (`TraceMatched` under `TraceFairSpec`). `harness/run.sh check`: supplied fixtures 12 accepted / 25 rejected as expected, label smoke 8/8 and 8/8, converter check, `check_trace_tool.py --property` 114/114 label files agree across all three acceptance forms, negative controls 18/18. Coverage unchanged: 26/26 (100%), every Scenario and MC ledger row reached by an accepted run (`harness/trace-coverage.md`).

## Round 1 - Model Checking
- No violation. `MC.cfg` (owning) and its non-owning twin `MC_shared.cfg`, BFS with deadlock checking on, each exhaustive: 1319 states generated, 608 distinct, depth 12, no invariant violated and no deadlock (`output/MC_round1_bfs.out`, `output/MC_shared_round1_bfs.out`). No spec change.

## Convergence
- Converged in round 1: trace validation and model checking both pass with no spec modification. `harness/trace-coverage.md` describes this spec (26/26).

## Bug Hunting
All seven hunting configs ran BFS with deadlock checking on, and every run exhausted its state space, so no simulation follow-up was needed. A violated invariant was disabled in a derived config (`cont/`, written by `harness/derive_cfg.py`) and the run repeated until no violation was left. No spec change was made during hunting.
- [bug] ReleaseBegins / ComposeThrows / ExtSwitchOk: the fresh fallback's finalizers are registered on the layer Scope by the forked construction fiber (FFF:708, 849), so the release runs them first. Its Scope closes before it is shut down (`FreshFallbackShutDownBeforeResources`, 4 states), while an owning instance's stack still serves (`ServingKeepsFallbackResources`, 6 states), and before an uninterruptible switch that lands after the release began (`NoSwitchToClosedResources`, 6 states). `MC_hunt_fresh_fallback.cfg` and `MC_hunt_fresh_fallback_shared.cfg` (Case C, D-1)
- [bug] VerifyRejects / TimeoutDuringRelease / InterruptDuringRelease: a candidate rejected by `verify` is released on the attempt's daemon, uninterruptibly. A timeout or the layer's interrupt landing during that release does not wait for it (FFF:554), so the next attempt starts (`RejectedReleasedBeforeRetry`, 3 states), `Failed` and `onConstructionError` follow (`RejectedReleasedBeforeOutcome`, 4 states), or the layer's release ends (`RejectedReleasedBeforeRelease`, 6 states) with the provider still shutting down and its Scope open. `MC_hunt_rejected_release.cfg` (Case C, D-2)
- [bug] UserSwapAway / SdkShutDownRuns: on a non-owning instance, a user `setProvider` makes the SDK shut the replaced switch, and so the acquired stack, down on its executor. The release waits for nothing (`owned` was cleared at FFF:728, and the non-owning scope finalizer only marks the instance closed), so `acquire`'s Scope closes before that shutdown reaches the provider (`ShutDownBeforeResources`, 11 states). `MC_hunt_user_swap_shared.cfg` (Case C, D-3). **Withdrawn in round 2 (RR-001):** the documented non-owning exception, not a bug; see Round 2 - Repair RR-001.
- [bug] ApiShutdownElapsed / SdkShutDownRuns: on an owning instance, the release's `api.shutdown()` returns after the SDK's `awaitTermination(3 s)` with the stack's shutdown still running, and the acquisition finalizer then closes `acquire`'s Scope under it (`ShutDownBeforeResources`, 10 states). `MC_hunt_api_wait.cfg` (Case C, D-6)
- No violation: `MC_hunt_shutdown_retire.cfg` (2862 distinct states, depth 14) and `MC_hunt_shutdown_retire_shared.cfg` (2778 distinct states, depth 14). An instance shut down, retired or swapped away during construction refuses the switch and releases what was acquired (Q2, Q3).

Round 1 result: converged in 1 round, 4 bugs found. Superseded by round 2 below.

## Round 2 - Repair RR-001 (MC-3, non-owning instance, SDK shutdown after a user `setProvider`)
- [fix-inv] ShutDownBeforeResources / StackShutBy (Case A, RR-001). On a non-owning instance, the invariant required `acquire`'s Scope (and the fresh fallback's) to close only after every shutdown that reaches the swapped-in stack, including the SDK's task after a user `setProvider`. The contract promises that order only when the instance owns the API. A swapped-in provider on a non-owning instance "stays bound to that API, so the API's owner shuts it down, and its `Scope` still closes at layer release" (FF:1092-1094). The same is stated in FFA:120-125 and FFL:1008-1012, 1148-1155. AcquireOwnershipSpec.scala:153-165 asserts that trail, and the RR's control test D shows the same one.
  - `StackShutBy` now records who shut the stack down:
    - `"ordered"`: an owning instance's SDK task (`SdkShutDownRuns`) or `ff.shutdown()` (`UserShutdown`). Counted in `usedClosed` / `fb.shutAfterClose` as before. The library's own shutdowns and the release's API shutdown go through `Acquire`'s `LibShut`, which is unchanged.
    - `"owner"`: the API owner's teardown, as before (`ghost.lateOwnerShut`).
    - `"sdk"`: new. The SDK's task after a user swap on a non-owning instance, recorded in `ghost.lateSdkShut` / `ghost.fbLateSdkShut` instead.
  - Acquire.tla is unchanged. Every shutdown the library performs still counts, on both kinds of instance.
  - Trace.tla's observed `shutAfterClose` is the disjunction of all three (`AnyShutAfterClose`, `AnyFbShutAfterClose`), so the observable is unchanged.
  - New witnesses: `NoLateSdkShutDown` (MC_witness_shared.cfg) and `NoSwapShutAfterClose` (MC_witness.cfg).
  - Still a falsifiable oracle in `MC_hunt_user_swap_shared.cfg`, and no other enabled invariant subsumes it there:
    - Mutant M1 (the discard closes `acquire`'s Scope first) violates it at 5 states.
    - Mutant M2 (the acquisition finalizer closes before `shutDownOwned`) violates it at 6 states.
    - Every other invariant the config enables holds on both mutants, exhaustively (`F4_M1_others_on_mutant.out`,
      `F4_M2_others_on_mutant.out`).
    - F1: the RR's shape on an owning instance still violates `NoSwapShutAfterClose`, 11 states.
    - The RR's own path, rerun (`check-rr-path/`): states 1-10 are identical, and state 11 records `ghost.lateSdkShut` with `usedClosed` FALSE (`check-rr-path/compare_with_MC-3.txt`). All these files are under `output/repair-RR-001/`.

## Round 2 - Trace Validation
- No fix needed. Recorded runs: 61/61 pass with `TraceCheck.cfg` and 61/61 with `Trace.cfg`.
- `harness/run.sh check`:
  - supplied fixtures: 12 accepted / 25 rejected, as expected;
  - label smoke: 8/8 and 8/8;
  - converter: 98/98;
  - `TraceCheck.cfg`: 114/114 label files;
  - `check_trace_tool.py --property`: 114/114 agree across the three acceptance forms;
  - negative controls: 18/18;
  - coverage: 26/26 (100%).
- `user-swap-after-live-shared` (End `shutAfterClose` 1) is accepted. Its two controls (End `shutAfterClose` 1→0, `SdkShutDownRuns.stack` 1→0) are rejected.
- Logs: `output/repair-RR-001/harness_check.log` and `check_trace_tool_property.log`.

## Round 2 - Model Checking
- No violation. `MC.cfg` and `MC_shared.cfg`, BFS with deadlock checking on, each exhaustive: 1319 states generated, 608 distinct, depth 12 (`output/MC_round2_bfs.out`, `output/MC_shared_round2_bfs.out`). No further spec change.
- Witnesses: every branch was reached in `output/MC_witness_round2.out` and `output/MC_witness_shared_round2.out`.

## Convergence (round 2)
- Converged in round 2 after the RR-001 repair. `harness/trace-coverage.md` describes this spec (26/26).

## Bug Hunting (round 2)
Every config ran BFS with 1 worker and deadlock checking on. A violated invariant was disabled in the existing derived config (`cont/`) and the run repeated, and each config's last run was exhaustive. Outputs: `output/*_round2_bfsN.out`. The round-1 outputs are kept.
- [bug] MC-1 is unchanged. Same paths, apart from the two new ghost fields:
  - `MC_hunt_fresh_fallback.cfg`: `FreshFallbackShutDownBeforeResources` (4 states), `ServingKeepsFallbackResources` (6), `NoSwitchToClosedResources` (6).
  - `MC_hunt_fresh_fallback_shared.cfg`: `FreshFallbackShutDownBeforeResources` (4), `NoSwitchToClosedResources` (6).
- [bug] MC-2 is unchanged. `MC_hunt_rejected_release.cfg`: `RejectedReleasedBeforeRetry` (3 states), `RejectedReleasedBeforeOutcome` (4), `RejectedReleasedBeforeRelease` (6).
  - bfs2 now ends attempt 1 by abandonment rather than failure. This is search order (1 worker instead of 4): the pre-repair spec gives the same path with 1 worker (`output/repair-RR-001/searchorder-MC-2/compare.txt`). Not caused by the repair, and the config is owning, where `StackShutBy` is unchanged.
- [bug] MC-4 is unchanged. `MC_hunt_api_wait.cfg`: `ShutDownBeforeResources` (10 states). The same path as round 1, owning, after the API's 3 s wait elapsed.
- No violation: `MC_hunt_user_swap_shared.cfg` (4947 states generated, 1866 distinct, depth 14). MC-3's path is now the documented exception.
- No violation:
  - `MC_hunt_shutdown_retire.cfg`: 2862 distinct states, depth 14.
  - `MC_hunt_shutdown_retire_shared.cfg`: 2778 distinct states, depth 14.
  - the last derived run of each bug config.

## Result
Converged in 2 rounds. Bug hunting: 3 bugs found (MC-1, MC-2, MC-4). MC-3 was withdrawn by RR-001: the documented non-owning exception (FF:1092-1094).
