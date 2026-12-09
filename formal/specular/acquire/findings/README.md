# Findings of the acquire run

Run `zof-acquire-1`: Specular 1.6.0, bring-your-own-model from `formal/acquire`, source at `15b2e35`, guidance
`../../guidance/acquire.md`. All seven findings reproduced against the library through its public API with no change to
main code.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A layer release closes the fresh fallback's `Scope` before the fallback is shut down, while its stack still serves, and before a switch that lands after the release began | #1124 |
| MC-2 | model check | A timeout or layer release during the release of a candidate `verify` rejected does not wait for it: the next attempt, `onConstructionError` or the end of the release runs while the rejected provider's resources are still open | #1129 |
| MC-4 | model check | On an instance that owns its API, a release, `shutdown` or user `setProvider` closes `acquire`'s `Scope` once the SDK's 3 s wait ends, while a longer provider `shutdown()` still runs | #1130 |
| CR-D-4 | code review | A shutdown or retirement of the instance during acquisition leaves `AcquireStatus` `Failed` and gives `onConstructionError` an error that blames a `setProvider` nobody called | #1126 |
| CR-D-5 | code review | The `fromAcquireAsync` scaladoc calls each attempt's `Scope` a child of the layer's; it is a standalone `Scope` | #1128 |
| CR-G1 | code review | With the default compose, a real provider whose `shutdown()` never returns keeps the fresh fallback from ever being shut down | #1125 |
| CR-G4 | code review | An interrupted layer build, between `fallback` returning and the switch's binding, leaves the first fallback without an owner; it is never shut down | #1127 |

Not reproduced:

| Finding | Disposition | Reason |
|---------|-------------|--------|
| MC-3 | false positive | The flagged end state is the documented, tested release behaviour of an instance that does not own its API; the invariant was repaired (RR-001, `../spec/changelog.md`) |
| CR-4 | false positive | Every interleaving of acquisition with `shutdown`, owner teardown, `setProvider` or `api.shutdown()` ends correctly, each provider shut down once; the one wrong output is CR-D-4's message |
| CR-G2 | dropped | A repeat of #652 (fixed by #688), a documented misuse the build warns about |
| CR-G3 | false positive | No single-instance path queues the late shutdown; the only reachable variant needs a second instance on the same slot, which is #1108 |
| CR-G5 | false positive | Nothing is owned during the retry delay, and every earlier attempt releases its provider exactly once |

Porting the branches and invariants behind these into `formal/acquire` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/acquire` files. It modified none of them;
  it extended two test-side recording files in its own copies (`../harness/src/`).
- `confirmation/<id>.md`: each finding's confirmation report: trigger scenario, reproduction result, recommendation.
- `tlc/`: TLC output of the regression runs (`MC_round<n>_bfs.out` with `../spec/MC.cfg`, `MC_shared_round<n>_bfs.out`
  with `MC_shared.cfg`), the witness runs (`MC_witness*_round2.out`) and each hunt (`MC_hunt_<name>_bfs1.out` with
  `../spec/MC_hunt_<name>.cfg`, then `_bfs<n>.out` with `../spec/cont/MC_hunt_<name>.r<n>.cfg`). Round 2 reran
  everything after repair RR-001 (`_round2`); round 1's outputs are kept.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`);
those directories are not kept. The reproduction tests become regression tests in the fixes for the issues above.
