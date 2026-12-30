# Findings of the caching run

Run `zof-caching-1` (#1084): bring-your-own-model from `formal/caching`, source at `85046bc`, guidance
`../../guidance/caching.md`. `MC.cfg` found no violation (complete search, 2,073,269 distinct states, depth 30) and all
31 recorded traces are accepted. Of the 12 entries, ten reproduced against the library with no change to main code and
two are false positives. The ten, with one more bug described inside a rejected entry, come down to nine defects: seven
are tracked by an issue, two are not filed.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | An interrupted waiter drops another caller's running lookup | #1212 |
| MC-2 | model check | Callers that shared a failed or `DEFAULT` result drop the next caller's lookup | #1212 |
| in CR-1 | code review | A `DEFAULT` or error answer to an interrupted caller stays cached and is served to the next one | #1213 |
| CR-4 | code review | `shutdown()` on an interrupted thread never reaches the wrapped provider | #1214 |
| CR-6 | code review | The same cause, met when `api.shutdown()` runs on an interrupted thread | #1214 |
| MC-3 | model check | A second `shutdown()` returns while the first is still running | #1215 |
| CR-D-7 | code review | Interrupting a waiter of a scoped wrapper has no effect until the other caller's provider call ends | #1216 |
| CR-D-8 | code review | An interrupted waiter throws a raw `InterruptedException` and loses its thread's interrupt flag | #1217 |
| CR-D-6 | code review | A very long finite `ttl` fails every evaluation, and a joined caller waits forever | #1218 |
| MC-4 | model check | An answer cached while `shutdown()` runs is served after it | not filed |
| CR-D-4 | code review | A `shutdown()` between the wrapper's check and the provider's `initialize()` leaves the provider up | not filed |

The findings that are not filed:

| Finding | Reason |
|---------|--------|
| MC-4 | Minor: it takes a client that still reaches the wrapper after its shutdown. The only invalidation comes before the wrapped provider's shutdown (`CachingProvider.scala:219`); calling the provider directly and storing nothing once `shutdownRan` is set would fix it, and fits the fix for #1214 or #1215 |
| CR-D-4 | A new path to #1141, noted there. The guidance asked for such a path as a line, not as a finding |

False positives:

| Finding | Reason |
|---------|--------|
| CR-1 | Expiry and eviction racing lookups, write-backs and invalidations: the invalidation epoch is part of the cache key, so a removed entry costs at most an extra provider call |
| CR-3 | Provider events passing through the wrapper: the invalidation finishes before the event is queued, the lane keeps the order, and nothing is re-emitted after `shutdown()` has returned |

## The bug inside CR-1

CR-1 has no confirmation report, so the bug behind #1213 is recorded here. When a caller's thread is interrupted during
its delegate call and the delegate still answers `DEFAULT` or an error code with the interrupt flag set, the caller is
told "Evaluation was interrupted", but the lookup counts as a success, so `onError` (`CachingProvider.scala:312`) does
not remove it. ZIO then ends the fiber on the interrupt before the cleanup in `.tap` (`:317`) runs. The next caller is
served the default as `CACHED` without the delegate being asked. Expiry and eviction play no part.

Porting the model behind these into `formal/caching` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification. It is the final one; a few confirmation reports state a
  different severity, given before classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/caching` files. It modified none of them; it
  wrote its own model beside `Caching.tla` (`../spec/`). It also lists three statements in `formal/caching/README.md`
  that did not hold.
- `confirmation/<id>.md`: each reproduced finding's confirmation report: trigger scenario, reproduction result,
  recommendation.
- `tlc/`: TLC output of the regression run (`MC_bfs.out` with `../spec/MC.cfg`), the hunts (`<config>_bfs.out` with
  `../spec/<config>.cfg`; `_c<n>` configs are a hunt's continuations), `base_bfs.out` (`../spec/base.cfg`) and the
  refinement check (`RefinesCaching_bfs.out`). The reports cite these as `output/<name>.log`.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`, `modeling-brief*.md`); those are not kept. The reproduction tests become regression tests in the
fixes for the issues above.
