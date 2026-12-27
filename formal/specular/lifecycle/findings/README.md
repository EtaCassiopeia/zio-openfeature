# Findings of the lifecycle run

Run `zof-lifecycle-1` (#1079): Specular 1.6.0, bring-your-own-model from `formal/lifecycle`, source at `a566340`,
guidance `../../guidance/lifecycle.md`. All seven findings reproduced against the library through its public API with
no change to main code.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A provider swapped back in after Admit's bounded wait is shut down by the SDK's late shutdown | #1096 |
| MC-4 | model check | The orphan watcher's own shutdown lets a swap back skip Admit's wait; the SDK's queued shutdown closes the reinstalled provider | #1097 |
| CR-3 | code review | A closed instance's late SDK shutdown closes the same provider object after a new instance installed it | #1098 |
| MC-5 | model check | A swap to a provider a sibling's ended swap moved off is shut down by the SDK's queued shutdown | #1099 |
| CR-D-4 | code review | A non-owning instance retired while its build is still initializing is handed out as Ready | #1100 |
| CR-4 | code review | A non-owning instance built while the owner waits to tear the API down is never retired | #1101 |
| CR-2 | code review | A failed swap's rollback rebinds a provider whose `shutdown()` is still running | #1102 |

The branches and invariants behind these are ported into `formal/lifecycle` (#1103). The generated `spec/` and the
scenario spec they came from were deleted with the port; `eefde76b` is the last commit that has them.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/lifecycle` files (nothing was modified).
- `confirmation/<id>.md`: each finding's confirmation report: trigger scenario, reproduction result, recommendation.
- `tlc/`: TLC output of the round that checked `MC.cfg` (`MC_round1_bfs.out`), the witness check, each hunt
  (`hunt_<name>_bfs1.out`, then `_cont<n>.out` for each continuation with the broken invariant disabled) and the
  liveness premise checks. The configs were `spec/MC_hunt_*.cfg` and `spec/cont/`.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`); those
directories are not kept. The reproduction tests become regression tests in the fixes for the issues above.
