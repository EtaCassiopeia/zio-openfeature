# Changelog: CachingProvider specification

## Round 1 - Trace Validation
- No fix needed: 31 of 31 traces pass on the spec as Phase 2.5 left it, and no trace, comparison or field was dropped or loosened.
- Coverage recounted with `harness/coverage.py`: 31/31 traces accepted, 30/30 actions reached (25/30 without the event-only actions), every trigger path of the audit reached. `harness/trace-coverage.md` already describes this spec, so it is unchanged.
- Negative controls (`harness/negative_controls.py`): 69 altered traces for 73 facts, all rejected.
- Acceptance is checked as `POSTCONDITION TraceMatched`, not as the workflow's `PROPERTIES TraceMatched`. The records of these traces are intervals that overlap, so a trace admits orders that never happened, and only some of them reach its end. The temporal form demands that every order does. Tried on a scratch copy of the spec, it holds for 26 traces and rejects 5 good ones (`contended-1`, `contended-3`, `contended-expiry-1`, `contended-interrupt-1`, `contended-shutdown-2`). The 69 rejected controls show that the postcondition is not vacuous.

## Round 1 - Model Checking
- No fix needed: `MC.cfg` with deadlock checking on finds no violation. The search is exhaustive: 2,073,269 distinct states, depth 30 (`output/MC_bfs.log`).

## Round 1 - Convergence
- Converged: every trace and `MC.cfg` pass in the same round, and `base.tla`, `MC.tla` and `Trace.tla` are as Phase 2.5 left them.

## Bug Hunting
- Every hunt config was searched breadth-first. Each search that did not stop at a violation covered its whole state space, so no simulation was needed.
- [bug] CInterrupted: the `onError` of an interrupted waiter removes another caller's running lookup (`SingleFlight`, `CachedReadsNeverGoBack`; D-1, Bug 1).
- [bug] CTail, CRetry: every caller that shared a failed or `DEFAULT` result removes whatever entry the key holds by then (`SingleFlight`, `CachedReadsNeverGoBack`; D-2, Bug 2).
- [bug] StopEnter: a second `shutdown()` returns while the first still runs (`ShutdownWaits`, `NothingReemittedAfterShutdown`; D-3, Bug 3).
- [bug] StopClear: nothing drops what is cached after the only invalidation of `shutdown()` (`NoCacheAcrossShutdown`; D-5, Bug 4).
- InitDelegateEnter: `initialize()` reaches the provider after a whole `shutdown()` (`NoInitAfterShutdown`; D-4). A new path to #1141, which the guidance wants as a line and not as a finding: in the report, not counted.
- Added `MC_hunt_s2_shared_failure_c2.cfg`: the hunt for D-2 had no continuation with both invariants off. It holds.
- Added `MC_hunt_combined.cfg`: three evaluations with an event, a `shutdown()`, an expiry, an eviction, an interrupt and a bad result together, a gap that `brief-coverage.md` named. It holds in 57,254,566 states.
- `basecheck.py`: expects the two new configs, checks that both liveness properties can break, and checks a candidate fix for each bug on the model. The one recommended for Bugs 1 and 2 leaves a narrow gap, which the report describes. Its pattern for a violated liveness property did not match the wording of this TLC version. No earlier verdict was affected, because both properties hold.

## Result
Converged in 1 round. Bug hunting: 4 bugs found.
