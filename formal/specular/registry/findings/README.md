# Findings of the registry run

Run `zof-registry-1`: Specular 1.6.0, bring-your-own-model from `formal/registry`, source at `cc27e9c`, guidance
`../../guidance/registry.md`. All six findings reproduced against the library through its public API with no change to
main code.

The run was pinned to `cc27e9c`, the parent of #1088's fix (#1092, `a566340`), and was not told about #1088. It found
that bug on its own (MC-1), and its reproduction showed the fix refuses all five paths.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A registry retry with another provider leaves the replaced provider's shutdown queued; a build, `defaultClient`, a sibling's swap or a rollback binds it again, and the SDK shuts it down while it serves | #1088 (fixed on main; regression tests #1112) |
| MC-2 | model check | After a swap returns, a binding of its old provider before the SDK runs `shutDownOld` is shut down while it serves | #1099 (sibling swap, registry build), #1096 (swap back), #1108 (rollback) |
| MC-3 | model check | An owner shut down explicitly tears the reused API down again when its scope closes | #1106 |
| CR-4 | code review | A non-owner's failed swap rolls back while another instance installs the failed provider; the SDK's queued shutdown closes it under that instance | #1107 |
| CR-5 | code review | A timed-out registry retry waiting on the state manager initializes the provider again after the registry's close shut it down, and leaves it running | #1109 |
| CR-6 | code review | A failed retry's release shuts down a provider another domain's failed build still holds for its own retry | #1111 |
| CR-5 control | code review | Side observation in CR-5's control test: a replacement provider the init watchdog shut down is later served as `Ready` | #1110 |

The branches and invariants behind these are ported into `formal/registry` (#1113). The generated `spec/` and the
scenario spec they came from were deleted with the port; `4e204652` is the last commit that has them.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/registry` files. It widened its own copies
  of `Registry.tla`, `RegistryTrace.tla` and `Generate.tla` and forked the labeler; the supplied directory is unchanged.
- `confirmation/<id>.md`: each finding's confirmation report: trigger scenario, reproduction result, recommendation.
- `tlc/`: TLC output of the regression runs of `MC.cfg` (`MC_r1_run<n>.out`: each run disables the properties the
  previous ones broke; run 6 is `cont/MC_r1_cont.cfg`, with no error) and of each hunt (`hunt_<name>_bfs1.out` with
  `spec/MC_hunt_<name>.cfg`, then `_bfs<n>.out` for each rerun with the broken property disabled, the last of which is
  `spec/cont/MC_hunt_<name>_cont.cfg`).

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`);
those directories are not kept. The reproduction tests become regression tests in the fixes for the issues above.
