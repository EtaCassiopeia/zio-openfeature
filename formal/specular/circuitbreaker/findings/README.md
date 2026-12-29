# Findings of the circuit breaker run

Run `zof-circuitbreaker-1` (#1084): bring-your-own-model from `formal/circuitbreaker`, source at `85046bc`, guidance
`../../guidance/circuitbreaker.md`. `MC.cfg` found no violation (complete search, 2,260,884 distinct states, depth 82)
and all 40 recorded traces are accepted; they cover all 31 actions. Of the 12 entries, nine reproduced against the
library with no change to main code, two are false positives and one was dropped. The nine come down to seven defects,
each tracked by an issue.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A circuit that a state poll closes is not announced, so the status stays `Stale` or `Error` | #1233 |
| MC-2 | model check | The provider's `READY` is lost when a poll opens the circuit between `reset()` and `isClosed` | #1233 |
| MC-3 | model check | A circuit that a state poll opens is not announced: `Ready` while every read is rejected | #1233 |
| MC-4 | model check | `initialize()` returns normally with the circuit open: `Ready` while every read is rejected | #1234 |
| CR-D-7 | code review | A `getState()` that hangs blocks the read that polls, even with the circuit open | #1235 |
| CR-D-8 | code review | A `LinkageError` or `StackOverflowError` from `getState()` reaches the application | #1236 |
| MC-5 | model check | An interrupted caller counts as a failure of the provider | #1221 |
| MC-6 | model check | A circuit opened by a failed `initialize()` stays open after a successful one | #1229 |
| MC-7 | model check | A second `shutdown()` returns while the first is still running | #1215 |

Not defects:

| Finding | Reason |
|---------|--------|
| CR-1 | False positive. After `probeTimeout` two probes can be inside the provider at once: that is the documented takeover, and only the current probe's outcome counts |
| CR-4 | False positive. None of the wrapper's own events was doubled, lost or sent out of order |
| CR-D-9 | Dropped: already described by #1224 |

Read from the code while checking CR-4, and not reproduced: a provider that sends `READY` just before its
`initialize()` fails could leave the status `Ready` over an open circuit.

Porting the model behind these into `formal/circuitbreaker` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/circuitbreaker` files. It modified none of
  them; it wrote its own model beside `CircuitBreaker.tla` (`../spec/`).
- `confirmation/<id>.md`: each reproduced finding's confirmation report. The `confirmation/` evidence, `repro/` tests
  and candidate patches they cite are not kept.
- `tlc/`: TLC output of the regression run (`MC_run2.out` with `../spec/MC.cfg`), the hunts (`<config>_bfs.out` with
  `../spec/<config>.cfg`), `base_bfs.out` (`../spec/base.cfg`) and the three refinement checks
  (`RefinesCircuitBreaker*_bfs.out`). The reports cite these as `output/<name>.out`. The wider searches they also cite
  (`_wide*`, `_rest*`, `MC_run1*`) are not kept.
