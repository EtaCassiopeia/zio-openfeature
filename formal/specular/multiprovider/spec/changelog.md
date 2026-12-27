# Changelog: validation of the multi-provider chain's model

Target commit `eefde76bf9763156f7d21403e4ce62bcc88513c2`, OpenFeature Java SDK 1.23.0, JDK 21. Started 2026-12-27.

## Round 1 - Trace Validation
- No fix needed: `Trace.tla` accepts all 44 recorded traces (1,781 records) with `PROPERTIES TraceMatched` active and the chain's state compared at every record.
- The control logs behave as expected: 22 `accept-*` logs are accepted and 10 `reject-*` logs are rejected at the line they were broken at (`trace-fixtures/check.py`, 32 of 32).
- Coverage recounted on this spec: 46/49 actions (93.9%), the same as `harness/trace-coverage.md` says. Every model-checking row of the ledger (D-1 to D-10, D-19) and Scenario 5 has a trace on its trigger path.
- Variable-assignment analysis reports one item, `OwnShutdownCall`. It is a helper of `InitSomeFailed` and `InitCancel`, which assign the remaining variables: no defect.

## Round 1 - Model Checking
- No violation: `MC.cfg` was searched to the end (45,060,388 distinct states, depth 68, empty queue, 8 min 1 s; `output/MC_round1.out`). No change to the spec or an invariant, so the model converged in this round.

## Bug Hunting - configurations
- [fix] MC_hunt_q5_first_match.cfg, MC_hunt_q5_first_successful.cfg: the comment promises "a member's failure" but `MaxInitFail` was 0. Raised to 1. `FailedInitHasShutDown` and `ShutdownReturnsAfterMembers` moved to the list of properties that are off there, because a failing member lets the findings of Scenarios 1 and 2 violate them.
- [fix] The same two files: with a failing member `NoAttachmentAfterShutdown` is violated as well (17 states), by the same absorbed call as in MC_hunt_s2_second_call.cfg (17 states). Listed as off there, with its Scenario.
- [fix] MC.tla: 11 definitions added at the end, nothing changed. A hunt reports a shortest counterexample, which is not always the case a finding is about, so each of these asks for that case. `hunt.py --questions` runs them.
- [fix] `NoLateStatusAfterRetry`, one of them, first held for lack of a case: `InitCall` forgets the shutdowns that have ended, so its premise was never true. Restated and moved to MC_hunt_s4_retry.cfg, it is violated (49 states).
- [fix] `NoErasedShutdown`, another one, now also asks that every member is up, so that its counterexample shows a shutdown() without any trace (28 states).
- Every configuration was searched to the end, except MC_hunt_everything_simulate.cfg: no violation in 30 min of breadth-first search (88,318,668 distinct states, depth 24, 58,683,863 still queued) and none in 30 min of simulation (181,798,259 states, 702,848 behaviours).

## Bug Hunting - findings
All are Case C: each step of the counterexample was compared with the code, and a recorded run of the unmodified chain violates the same property.
- [bug] InitFinal: a chain shut down during `initialize` is set to `READY` by the final block and absorbs every later shutdown() (MC-1, D-1; MC_hunt_s1_before_final.cfg, 29 states)
- [bug] MemberInitReturn, MemberInitEnter: a member comes up after its shutdown() and stays up, also when `initialize` throws; a queued one even starts after it (MC-2, D-2 and D-3; MC_hunt_s1_members_start.cfg, 30 states)
- [bug] InitReset: a shutdown() between the call and :82 is absorbed by the old cycle's flag or erased (MC-3, D-4; MC_hunt_s1_before_reset.cfg, 45 states)
- [bug] InitRecord: the detach pass misses attachments that are not recorded yet, and the shut-down chain keeps them (MC-4, D-5; MC_hunt_s1_attaching_fail.cfg, 28 states)
- [bug] ShutAbsorbed: a second shutdown() returns while members are still shutting down (MC-5, D-6; MC_hunt_s2_second_call.cfg, 24 states)
- [bug] MemberShutReturn: the previous cycle's shutdown() takes down members of the new cycle (MC-6, D-19; MC_hunt_s2_new_cycle.cfg, 28 states, or 45 with a full earlier cycle before it)
- [bug] ChildEmit, Deliver: two re-emissions arrive in reverse, and the owner keeps a wrong status (MC-7, D-7; MC_hunt_s3_one_member.cfg, 24 states)
- [bug] ChildEmit, Deliver: a re-emission arrives after shutdown() or in the next cycle (MC-8, D-10; MC_hunt_s3_late_delivery.cfg, 34 states)
- [bug] ChildDrop: a member's `ERROR` or `FATAL` is dropped while another member initializes (MC-9, D-8; MC_hunt_s4_during_init.cfg, 18 states)
- [bug] ChildApply: an event of the previous cycle counts in the new one (MC-10, D-9; MC_hunt_s4_rollback.cfg, 30 states)

## Result
Converged in 1 round. Bug hunting: 10 bugs found.
