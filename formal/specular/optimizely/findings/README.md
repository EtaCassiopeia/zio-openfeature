# Findings of the Optimizely run

Run `zof-optimizely-1` (#1086): a fresh model of `OptimizelyFeatureProvider` and `OptimizelyProvider`, source at
`f5621196`, guidance `../../guidance/optimizely.md`. `MC.cfg` found no violation (complete search, 20,547,459 distinct
states, depth 98) and all 84 recorded traces are accepted. They cover 94 of the model's 95 actions, nine of them only
as an event without a check on the state; the code cannot reach the last one. Of the 34 entries, 29 reproduced against
the library with no change to main code, four are masked and one was dropped. The 29 are tracked by nineteen issues.

Each issue has a spec that fails on `main` at `6cb1d01c`. MC-9 and the race of MC-23 have no test of their own, since
nothing lets a test hold the code at those points.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | `initialize()` returns normally after a shutdown, so the SDK reports `READY` over a closed provider | #1281 |
| MC-2 | model check | After an unexpected exception from `initialize()`, every retry does nothing and the SDK reports `READY` | #1282 |
| MC-3 | model check | A change back to the revision captured at `READY` is not announced | #1286 |
| MC-4 | model check | An answer without a usable datafile counts as a successful fetch | #1289 |
| MC-5 | model check | A second `shutdown()` blocks forever once evaluations have filled the event queue | #1291 |
| MC-6 | model check | `track()` during the close loses the conversion or throws a raw `IllegalStateException` | #1292 |
| MC-7 | model check | An evaluation during the close can answer `GENERAL` instead of `PROVIDER_NOT_READY` | #1292 |
| MC-9 | model check | A shutdown while the watchdog starts makes `initialize()` throw a raw `RejectedExecutionException` | #1281 |
| MC-10 | model check | A shutdown just before the `isValid` check makes `initialize()` throw "Connection pool shut down" | #1281 |
| MC-11 | model check | With a caller-managed client, `shutdown()` does not end the wait inside `isValid` | #1284 |
| MC-12 | model check | The watchdog can emit `STALE` or `READY` after `shutdown()` has returned | #1287 |
| MC-13 | model check | The datafile handler can emit `CONFIGURATION_CHANGED` after `shutdown()` has returned | #1287 |
| MC-14 | model check | An event emitted before `shutdown()` returns can be delivered after it | #1287 |
| MC-15 | model check | Events delivered out of order leave the SDK at `STALE` over a provider that is `READY` | #1288 |
| MC-17 | model check | `READY` restarts the staleness clock, so `STALE` comes late for an old datafile | #1290 |
| MC-18 | model check | If `READY` captures no revision, no later change is ever announced | #1286 |
| MC-19 | model check | An overtaken `initialize()` carries on inside the next cycle of a caller-managed provider | #1283 |
| MC-20 | model check | The rest of an old `shutdown()` leaves the next cycle's running provider `NOT_READY` | #1283 |
| MC-21 | model check | A handler of an earlier cycle can emit a change in the next cycle | #1283 |
| MC-23 | model check | A handler stays registered for good when a retry after an interrupted start meets `shutdown()` | #1283 |
| CR-D-20 | code review | `shutdown()` on an interrupted thread drops queued conversions and leaves SDK threads behind | #1293 |
| CR-D-21 | code review | A fatal error during the close escapes `shutdown()` and leaves a `READY` provider that keeps polling | #1294 |
| CR-D-22 | code review | A client build that fails after the poller has started leaves the poller running | #1296 |
| CR-D-23 | code review | Turning the watchdog on switches off the eviction of idle datafile connections | #1297 |
| CR-D-26 | code review | `fromOptimizelyClient` hears of no datafile when client and manager have separate `NotificationCenter`s | #1285 |
| CR-D-29 | code review | An evaluation on an interrupted thread clears the caller's interrupt flag | #1298 |
| CR-D-30 | code review | A first datafile that the SDK rejects is reported as one that did not load | #1299 |
| CR-D-33 | code review | `OpenFeatureAPI.shutdown()` cuts the close after 3 s, although `closeTimeout` allows longer | #1295 |
| CR-D-34 | code review | An interrupted `make` leaves a datafile poller that nobody can stop | #1296 |
| MC-8 | model check | `READY` can be visible for about 10 µs after `shutdown()` has returned (masked) | not filed |
| MC-16 | model check | `CONFIGURATION_CHANGED` can reach the client before `PROVIDER_READY` (masked) | not filed |
| MC-22 | model check | A handler of an earlier cycle can release the next cycle's wait (masked) | not filed |
| CR-D-27 | code review | `getState` stays `ERROR` while a retry after a failed start waits for the datafile (masked) | not filed |
| CR-D-28 | code review | A very long duration setting overflows (dropped) | not filed |

The entries that are not filed:

| Finding | Reason |
|---------|--------|
| MC-8 | Masked: a re-check restores `NOT_READY`, and the SDK refuses evaluations until `initialize()` has returned. Noted in #1281, whose fix should close it |
| MC-16 | Masked: `READY` follows, and every read from then on serves the new revision. Noted in #1288 |
| MC-22 | Masked: both cycles share one client, and validity is checked again before `READY`. Noted in #1283 |
| CR-D-27 | Masked: evaluations answer the same in `ERROR` and `NOT_READY`, and a circuit breaker is already open, is not asked, or closes again at its next poll |
| CR-D-28 | Dropped: already reported (#1224) and fixed on `main` by #1246, after the source this run read |

## Files

- `summary.md`: the run's result, validation limits and phase runtimes. The run was interrupted once, so its total
  leaves out the first phase.
- `bug-severity.md`: the run's severity classification. It is the final one; some confirmation reports state a
  different severity, given before classification.
- `confirmation/<id>.md`: the confirmation report of each reproduced or masked finding: trigger scenario, reproduction
  result, recommendation. CR-D-28 has none; the reason above is all that is kept of it.
- `tlc/`: TLC output of the regression runs and of the hunts (`<config>__<property>.out`). `../spec/changelog.md` says
  what each round changed, and `../spec/cfg/` holds the configurations of the extra runs.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`, `modeling-brief.md`); those are not kept. The specs in the issues become regression tests in the
fixes.
