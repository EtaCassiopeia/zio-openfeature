# Findings of the evaluation run

Run `zof-evaluation-1` (#1082): a fresh model of the evaluation pipeline, source at `91bf199`, guidance
`../../guidance/evaluation.md`. `MC.cfg` found no violation (complete search, 2,123,302 distinct states, depth 58) and
all 38 recorded traces are accepted. All fourteen findings reproduced against the library with no change to main code.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | Two fibers of one transaction that read the same uncached key are served different values, and the result keeps only the last one | #1156 |
| MC-2 | model check | A cross-type read replaces the cached entry, so a later read of the original type can see a different value | #1157 |
| MC-3 | model check | A fiber forked inside a transaction keeps the transaction after the block has returned | #1158 |
| MC-4 | model check | Joining a fiber imports another fiber's transaction and scoped context | #1159 |
| MC-5 | model check | The two hook tiers are read separately, so an evaluation can run a hook list that was never registered | #1160 |
| MC-6 | model check | The effective context can merge a global and a client context that never coexisted | #1161 |
| MC-7 | model check | A dying `finallyAfter` or `error` hook skips the remaining hooks of that stage | #1162 |
| MC-8 | model check | The transaction records, and can later serve, a provider value that its caller was never served | #1163 |
| MC-9 | model check | A dying `error` hook replaces the original typed failure or error-coded resolution | #1164 |
| MC-10 | model check | An interrupted caller can leave a running abandoned provider call uncounted | #1165 |
| MC-11 | model check | A timed evaluation in an uninterruptible region is not bounded by its timeout, and a hung provider hangs the caller | #1166 |
| CR-D-7 | code review | A hook whose `supportedFlagTypes` changes during an evaluation can run `before` without `finallyAfter`, or the reverse | #1167 |
| CR-D-8 | code review | `FeatureHook.metrics` counts one evaluation as a success and as a failure when an earlier hook dies in `after` | #1168 |
| CR-D-12 | code review | A defect thrown inside `evaluate` skips the `error` stage and leaves `finallyAfter` with no details | #1169 |

None of the fourteen was rejected or dropped. These hypotheses and properties of the model did not give a finding of
their own:

| Hypothesis or property | Disposition | Reason |
|------------------------|-------------|--------|
| `Fail`/`Reuse` for forked siblings inside the block | holds | `Fail` fails before the body and `Reuse` runs every sibling under the enclosing transaction; after the block, MC-3 applies |
| One hook snapshot per evaluation | holds | Each evaluation runs every stage over the list it composed |
| Interruption contract, timed path | holds | Holds, with one increment and one decrement per counted call |
| Combined interruption baseline | no further violation | MC-10 is the only one. The breadth-first search stopped at 30 minutes without being exhaustive and was followed by simulation; MC-1 under interruption is not reached at these depths |
| Interruption contract, untimed path | not a bug | An interrupt after the untimed `CallForked` stops the call before the provider, so nothing is called or counted; the invariant was narrowed |
| `after`/`error` at most once per hook | violated by design | After an `after` defect every hook gets `error` (spec 4.4.5). The library's consequence for `FeatureHook.metrics` is CR-D-8 |
| Bounded wait, interruptible caller | holds | The timer fires and the caller abandons the call |

The ledger ids `D-n` in the reports are the same defects: each of D-1 to D-6, D-9 to D-11, D-13 and D-14 is one of
MC-1 to MC-11, and D-7, D-8 and D-12 are the three code-review findings.

Porting the model behind these into `formal/evaluation` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes. Its "Run coverage" section calls the phases
  skipped; their outputs are in this directory, `../spec/` and `../harness/`.
- `bug-severity.md`: the run's severity classification. It is the final one; a few confirmation reports state a
  different severity, given before classification.
- `confirmation/<id>.md`: each finding's confirmation report: trigger scenario, reproduction result, recommendation.
- `tlc/`: TLC output of the regression run (`MC_round1_bfs.out` with `../spec/MC.cfg`), of each hunt's first run
  (`<s>_bfs1.out` with `../spec/MC_hunt_<s>.cfg`) and of the later runs (`<s>_r<n>.out` with `../spec/cont/<s>_r<n>.cfg`;
  `mc11_interrupt_r2*.out` with `../spec/cont/mc11_r2.cfg`). The `*_premise.out` files go with
  `../spec/cont/MC_premise_*.cfg`. `s4_routing_r3_R2_untimed_interrupt.out` is the counterexample that narrowed the
  interruption invariant.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`, `bug-report.md`); those are not kept. The reproduction tests become regression tests in the fixes
for the issues above.
