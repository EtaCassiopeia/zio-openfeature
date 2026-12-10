# Findings of the lane run

Run `zof-lane-1`: Specular 1.6.0, bring-your-own-model from `formal/lane`, source at `ed72250`, guidance
`../../guidance/lane.md`. All ten findings reproduced against the library with no change to main code. MC-3, MC-4,
MC-5, MC-8, MC-7's full reordering and MC-1's swap route needed controlled thread timing; the others reproduced through
the public API alone.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A provider event written before the SDK's init check makes the SDK skip `initialize()` and shut down the provider the binding replaced; the attempt never settles, and re-installing the affected providers is refused for good | #1136 |
| MC-2 | model check | A `CachingProvider` or `CircuitBreakerProvider` installed again after its one-shot shutdown drops every delegate event | #1141 |
| MC-3 | model check | A FATAL that passed the bridge's provider check before a swap or rollback is applied after it, so the healthy new provider goes Fatal | #1137 |
| MC-4 | model check | An event an old cycle's callback enqueues after a swap back lands on the new registration and leaves a healthy provider in Error | #1138 |
| MC-5 | model check | The reconcile at the end of a swap applies a stale slot read over a newer event | #1139 |
| MC-6 | model check | `fromAcquireAsync`'s switch keeps the fallback's STALE, ERROR or FATAL for the healthy stack | #1134 |
| MC-7 | model check | A fallback event that passed the identity check before `switchTo` is applied after the stack's events, under the stack's name | #1135 |
| MC-8 | model check | `CircuitBreakerProvider` enqueues the delegate's READY and its own STALE out of decision order: Ready while the circuit is open | #1142 |
| CR-7 | code review | After a failed swap rolls back, an ERROR the restored provider queued before its re-init lands after it and leaves a stale Error over READY | #1140 |
| CR-gap-3 | code review | Two delegate emissions issued back to back can reach the breaker in either order, leaving it Open while the status reads Ready | #1142 (with MC-8: same cause) |

Not reproduced:

| Finding | Disposition | Reason |
|---------|-------------|--------|
| CR-1 | false positive | A replaced provider's queued or late emissions reach only its own state manager and are neutralised by the bridge's identity guard |
| CR-9 | false positive | No deadlock: the one lane/API-lock wait cycle breaks within the 3 s bounds, leaving a documented lane cut-off and a documentation correction |
| CR-gap-1 | dropped | A new path to #1110, with the finding's own sibling paths behaving correctly |
| CR-gap-2 | false positive | The 3 s close cut-off is a documented limit that drops nothing owed to a slot; only a README and model correction for SDK 1.23.0's route remains |

Porting the boundary model behind these into `formal/lane` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification.
- `byom-modification-report.md`: what the run did with the supplied `formal/lane` files. It modified none of them; it
  wrote its boundary model as a new module beside `Lane.tla` (`../spec/`).
- `confirmation/<id>.md`: each reproduced finding's confirmation report: trigger scenario, reproduction result,
  recommendation.
- `tlc/`: TLC output of the regression runs (`MC_round<n>_bfs.out` with `../spec/MC.cfg`), each hunt
  (`MC_hunt_<s>_bfs1.out` with `../spec/MC_hunt_<s>.cfg`, then the later `_bfs<n>.out` with its continuations
  `../spec/cont/MC_hunt_<s>_c<n>.cfg`),
  the follow-ups (`MC_followup_<s>_bfs.out`) and the filtered continuations (`MCX_*.out` with `../spec/MCX_*.cfg` over
  `MCX.tla`).

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`); those are not kept. The reproduction tests become regression tests in the fixes for the issues
above.
