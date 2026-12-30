# BYOM modification report: zio-openfeature, the circuit breaker

- **Supplied:** `formal/circuitbreaker` at commit `85046bc` (21 files), and `formal/generate.py` beside it. The directory is
  clean in git and identical to the one in the run's source checkout.
- **Workspace:** the run's `.specular-output/`, compared after confirmation and classification finished. Paths below are
  relative to it.
- **Method:** SHA-256 of every supplied file against its copies in the workspace, plus the run's briefs, changelog and logs.
  This comparison is not a mechanically complete patch.

**Nothing supplied was modified**, neither at its original path nor in the workspace. No main code was changed either.

## Supplied assets reused without modification

A full copy is in `byom/formal/`. Ten of the files are also in `spec/`.

| Files | Use in this run |
|---|---|
| `CircuitBreaker.tla` | Still the model of the breaker itself. `spec/base.tla` takes from it what an outcome or a signal makes of a state, and `spec/RefinesCircuitBreaker.tla` checks the new model against it |
| `CircuitBreaker.cfg`, `Signals.cfg`, `Liveness.cfg`, `witness.py`, `mutants.py` | Rerun on scratch copies with TLC 2026.12.06. The brief reports that all three configurations hold, 7 of 7 races stay reachable and 11 of 11 mutants are caught. The logs were not kept, so these results rest on the brief |
| `breakercheck.py` | Used by those two scripts. The new `spec/basecheck.py` also imports its `edit` function |
| `Generate.tla`, `Generate.cfg.in`, `generate.py`, `targets.py`, `replay-map.md`, `mbt-regressions/` | Kept for the existing replay. The replay drives the class with the model's own walks, so it could not serve as trace validation. The set is complete only under `byom/formal/` |
| `README.md`, `code-paths` | Read for the scope, the properties and what the supplied model leaves out |

## Supplied assets modified in the workspace

None. The one correction made during validation was to an invariant that Specular had added, `HealthyStaysClosed` in
`spec/MC.tla`. The source checkouts used for confirmation have `formal/` unchanged as well.

## Verification assets added by Specular

The supplied README names five things outside its model. The new model covers three of them: real time, the provider wrapper,
and the returned booleans `didOpen` and `didClose`. The permit-less API and overflow stay outside.

| Added | Why |
|---|---|
| `spec/base.tla`, `base.cfg` | Model the breaker inside `CircuitBreakerProvider`: durations, the evaluation and its timeout, the poll of the delegate's state, the delegate's events, the wrapper's own emissions, `initialize()` and `shutdown()` |
| `spec/MC.tla`, `MC.cfg`, 25 `MC_hunt_*.cfg` | Bound the environment and its faults for TLC. Each hunt configuration looks for violations in one scenario. The new ones they found became MC-1 to MC-7 in `confirmed-bugs.md` |
| `spec/RefinesCircuitBreaker.tla`, three configurations | Check that the breaker's steps in the new model are steps of the supplied one. All three hold, and three planted faults are caught |
| `spec/Trace.tla`, `Trace.cfg`, `instrumentation-spec.md`, `trace-fixtures/` | No trace validation was supplied. The fixtures are 13 recordings to accept and 14 altered ones to reject |
| `harness/`, `traces/` | Record the real class from tests and a debugger, because main code was not to be instrumented. All 40 recordings are accepted. They cover all 31 actions that `harness/trace-coverage.md` counts, seven of them only as an event with no data to compare |
| `spec/basecheck.py` | Does for the new model what `witness.py` and `mutants.py` do for the supplied one |
| `modeling-brief*.md`, the other records in `spec/`, `confirmation/`, `repro/`, `confirmed-bugs.md`, `bug-severity.md` | Analysis, logs, findings and their evidence |

The harness's five test files are still in the source checkout, untracked, under `extras/src/test/scala/`.
`bash harness/clean.sh` removes them.

## Relationships that could not be determined reliably

- **The new model and the supplied one.** `base.tla` takes only constant operators from `CircuitBreaker.tla`. It writes the
  read, `compareAndSet` and admission steps anew, because it has durations where the supplied model has "deadline has passed"
  flags. The tie between the two is therefore the refinement check, which runs with at most two callers, two calls and two
  signals. `base.tla`'s header and `spec/brief-coverage.md` claim it for every step, but it does not cover:
  - **Stale policies other than `Open`.** All three configurations use `Open`, so the supplied model's `ToHalfOpen` signal was
    never compared. The new model explores that policy only by itself (`MC_hunt_s4_events_halfopen.cfg`, which holds).
  - **Steps left out of the check:** `shutdown()`, the lane's deliveries, evaluations that go on after their timeout, changes
    of the delegate's health, and configuration events. From reading them, none changes the breaker's variables.
  - **Old clock readings.** States where a thread holds a reading already past a deadline are excluded (`FreshStamps`), because
    one step there would be two in the supplied model.
- **Probes that die.** The supplied model lets an evaluation end without recording an outcome. The new model has no such step,
  so it does not replace the supplied model for that case.
- **`SlotFreed`.** The five supplied properties appear in `base.tla` under the same names, restated over its variables. Within
  the limits above, the refinement check ties the four safety properties to the originals. It has no fairness, so it says
  nothing about `SlotFreed`. The two versions also differ in what could hold the slot: a probe that died in the supplied model,
  a delegate that does not answer or a thread that sleeps in the new one.
- **`compareAndSet`.** Both models compare values, and the code compares references. The two differ when the closed circuit's
  failure count changes and then returns to the value a thread had read. The brief judges this harmless, because the code reads
  again and decides the same. The supplied README's "CAS equality" paragraph does not mention the case.
- **The replay.** It was not revalidated as a whole, because no new walks were generated. Only the confirmation of MC-6 ran it,
  with the seven checked-in behaviours: 7 of 8 tests pass, and the eighth checks coverage, which needs the walks. No document
  relates the labels in `replay-map.md` to the event names in the traces. The nearest link is the program-counter mapping in
  `RefinesCircuitBreaker.tla`.
- **What counts as supplied.** `generate.py` lies outside the supplied directory and is counted because the run's guidance names
  it. The guidance also lists `CircuitBreakerReplaySpec` and `CircuitBreakerLincheckSpec`. This report treats those two as
  target source; both are unchanged.
