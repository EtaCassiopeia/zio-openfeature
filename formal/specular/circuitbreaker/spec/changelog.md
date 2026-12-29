# Changelog

Spec validation of the zio-openfeature circuit breaker. Source: commit 85046bc. `CB` is `CircuitBreaker.scala`, `CBP` is
`CircuitBreakerProvider.scala`.

## Round 1 - Trace Validation

No fix was needed: `run_trace_validation_parallel` accepts all 40 traces, and neither the spec, the harness nor a trace was
changed.

- Acceptance check: `Trace.cfg` checks `TraceMatched` as a POSTCONDITION, not as `PROPERTIES`, and stays that way. The trace
  spec is Category B: a trace is accepted when some order of its overlapping records is a behaviour of the spec. The temporal
  form, `<>(every record consumed)`, asks that of every order. Tried on a copy, it rejects traces that are good
  (`accept-ordinary`, `accept-contended-9`, `burst`).
- The postcondition does not pass by default: all 14 `trace-fixtures/reject-*` (a real recording with one fact altered) are
  rejected, and so are 97 of 97 copies of the traces with one compared field changed (`trace_coverage.py --fields`). The tool
  reports a rejected trace as `error` with "TRACE REJECTED: records consumed k of n", not as `trace_mismatch`.
- The recordings of D-1 to D-6 end in a state that breaks the invariant of each (7 of 7), and three ordinary recordings break
  none of them.
- Coverage recounted on this spec: 31/31 actions, 24/31 without event-only ones. `harness/trace-coverage.md` came out
  identical.

## Round 1 - Model Checking

No fix was needed. `MC.cfg`, breadth first, finished with no violation: 2,260,884 distinct states, depth 82
(`output/MC_run2.out`). `output/MC_run1.out` is the first run, from before the change to an invariant recorded under Bug Hunting,
with the same verdict.

- Without `VIEW` (4,803,424 distinct states) and without `SYMMETRY` (4,220,574) the first run holds as well, so neither reduction
  hides a violation (`output/MC_run1_without_view.out`, `output/MC_run1_without_symmetry.out`).
- `base.cfg` holds, and so do the three `RefinesCircuitBreaker*.cfg`: the breaker inside the wrapper still implements the
  supplied `CircuitBreaker.tla` (`output/base_bfs.out`, `output/RefinesCircuitBreaker*_bfs.out`).
- `basecheck.py`: 22 of 22 faults put into the specs are caught, each by the check meant for it, and all 16 witnesses are reached:
  the steps that the holding configurations rely on do happen.

Neither phase changed the spec, so it converged in this round.

## Bug Hunting

- [fix-inv] HealthyStaysClosed: its text says "has answered every call in time", but its premise left out evaluations that time
  out and go on running (`goesOn`). The configurations with that fault allow one such call against a threshold of two, which hid
  it. With two (`output/MC_hunt_s1_probe_races_wide.out`) two timeouts open the circuit, as documented. Added
  `fc.goesOn = 0` (Case A). `MC.cfg`, `base.cfg`, every hunt configuration and the mutants, witnesses and fixes of `basecheck.py`
  were run again afterwards with the same verdicts; `output/MC_run2.out` and `output/*_bfs.out` are those runs.
- [bug] DoCheckDelegateState, READY: a poll closes a circuit whose opening was announced and emits nothing; the status stays
  STALE (Bug 1, D-1).
- [bug] IsClosed: a poll's trip between `reset()` and `isClosed` makes the wrapper hold the delegate's READY for good (Bug 2, D-2).
- [bug] DoCheckDelegateState, ERROR: a poll opens the circuit and emits nothing; the status stays READY (Bug 3, D-3).
- [bug] InitReturn: `initialize()` returns normally with the circuit open, and the SDK records READY (Bug 4, D-3 at startup).
  Separate from Bug 3 because announcing every transition does not repair it.
- [bug] EvaluateInterrupted: an interrupted caller is recorded as a failure of the delegate (Bug 5, D-4).
- [bug] InitDelegateReturn: a successful `initialize()` leaves the trip of an earlier failed one in place (Bug 6, D-5).
- [bug] StopEnter: a second `shutdown()` returns while the first is still running (Bug 7, D-6).
- [known] InitDelegateEnter: the delegate's `initialize()` can still run after its `shutdown()`, a new path to #1141. A line in the
  report, not a finding.

How the configurations were searched:

- All 25 `MC_hunt_*.cfg` breadth first and to the end, so none needed a simulation run. Eight safety configurations hold. In the 13
  that do not, the known violation was switched off and the search repeated until nothing was left
  (`output/MC_hunt_*_rest<k>.out`): that gave one more violation, `ReadySentWhenClosed` in `MC_hunt_s3_silent_open.cfg`, the
  variant in Bug 3.
- The logs of those 13 and of the variant come from a single worker, so that running them again gives the same counterexample,
  state by state. With two workers TLC can report another one of the same length.
- Liveness last: three hold, `StatusRecovers` is violated (Bug 1), and stays so with one more turn of the delegate, with one more
  call per tick, and with a longer lane and one wrong answer (`output/MC_hunt_s3_silent_close_live_*.out`).
- Beyond what the workflow asks, six of the eight that hold were searched for a few minutes with wider bounds
  (`output/MC_hunt_*_wide.cfg`). `s1_takeover` finished and holds; the others were cut off without a violation, after 3.2 to 14.4
  million distinct states each (`output/MC_hunt_*_wide.out`, and `_wide2.out` for the three repeated with the corrected invariant).

## Result

Converged in 1 round. Bug hunting: 7 bugs found.
