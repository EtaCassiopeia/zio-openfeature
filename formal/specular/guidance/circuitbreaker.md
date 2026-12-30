# Target-Specific Modeling Guidance: zio-openfeature, the circuit breaker

## Required

### Goal

- Find scenarios and invariants of the circuit breaker that the existing model
  `formal/circuitbreaker/CircuitBreaker.tla` does not cover, and confirm any that the code really violates.
- The model knows only whether a deadline has passed, and does not model the provider wrapper. Real-time races and the
  wrapper's event path are what this run is for.

### Scope

Paths are under `extras/src/main/scala/zio/openfeature/extras/`, at the pinned SHA.

- In scope (the files listed in `formal/circuitbreaker/code-paths`):
  - `CircuitBreaker.scala`: `acquire` and `probeFrom` (:152-181), the permit-taking record methods (:207-298), `trip`,
    `resetIf` and `transitionToHalfOpen` (:307-360).
  - `CircuitBreakerProvider.scala`: `getState` (:176-185), `onDelegateEvent` (:203-220), `doInitialize` (:222-243),
    `shutdown` (:256-261), `protect` and `executeWithTimeout` (:319-399), error classification (:403-431), the
    delegate state poll (:448-473) and the wrapper's own emissions (:477-481).
  - `DelegateEventChannel.scala`, as the wrapper uses it.
- Boundaries/exclusions:
  - The lane's internals (`core/.../internal/OrderedEmitter.scala`) belong to `formal/lane`. Do not re-model them:
    assume its `SlotOrderFollowsReceipt` and `NoDrop`. The wrapper's use of the lane is in scope.
  - The permit-less API (`recordSuccess()`, `recordReachable()`, `recordFailure()` without a permit).
  - OpenFeature Java SDK 1.23.0 is the environment. Model what it does; do not report its bugs.
  - Documented limits, do not report: `evaluationTimeout = Duration.Infinity` leaves a hung probe holding the slot
    (`README.md`, "What is outside the model"), and the window between the state poll and `acquire` that can let one
    extra call through (comment at :315-318).
  - Already filed and fixed, do not report again: #984, #1141, #1142, #1148. A new path to one of them is worth a line,
    not a finding.
  - Already filed, fix not in this checkout, do not report again: #1166 (an evaluation in an uninterruptible region, as
    through `CircuitBreakerProvider.scoped`, waits out its whole timeout).

### Priority Questions

1. The half-open probe races `resetTimeout` and the `probeTimeout` takeover, in real time.
   Expected behavior: `AtMostOneProbe`, `StaleOutcomeIgnored` and, for a finite `probeTimeout`, `SlotFreed`
   (`formal/circuitbreaker/README.md`, "What it checks").
2. The wrapper's evaluation timeout and error classification apply to a probe.
   Expected behavior: a timed-out or failed probe's outcome counts once, and only within its permit's epoch.
3. Delegate events pass through the wrapper (:203-220).
   Expected behavior:
   - `ERROR` trips the circuit;
   - `READY` resets it, and is forwarded only when the circuit is closed;
   - `STALE` follows `StalePolicy`;
   - an `Open(External)` circuit is closed by an event `READY`, never by a polled one (`ReasonRespected`),
     and `StaleFlag` holds;
   - forwarded events keep their received order, and none is forwarded once `shutdown` has returned.
4. The booleans `didOpen` and `didClose` drive the wrapper's own emissions.
   Expected behavior: one emission for each transition they report (`STALE` for an opening, `READY` for a closing), in
   the order the transitions were decided, also against forwarded events.

### Must-cover Interactions

- Evaluating callers ↔ the breaker's compare-and-set ↔ the delegate's events ↔ the state poll.
- A call abandoned by the evaluation timeout ↔ its late completion ↔ a takeover of the probe slot.
- `emissionLock` and the lane ↔ `shutdown`.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in the build. JDK 21.
- The delegate may throw, return an error code, hang, ignore interruption, emit from its own threads, and answer
  `getState()` with anything or throw from it.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/circuitbreaker`)

- `CircuitBreaker.tla` (PlusCal with its translation checked in; translate with TLC 1.7.4, `README.md`:19-21) and its
  configs `CircuitBreaker.cfg`, `Signals.cfg` and `Liveness.cfg`. TLC runs with `-deadlock`.
- `witness.py` (races stay reachable), `mutants.py` (model mutants) and `breakercheck.py`.
- Replay: `Generate.tla`, `Generate.cfg.in` and `formal/generate.py`; `CircuitBreakerReplaySpec`
  (`extras/src/test/scala/zio/openfeature/extras/`), `replay-map.md`, `targets.py` and `mbt-regressions/`;
  `CircuitBreakerLincheckSpec` checks linearizability, which the replay assumes. The replay command is in `README.md`,
  "Replay against the code" (:122-128); it needs TLC 1.8 and the community modules.
- There are no recorded traces. The replay drives the class with the model's own walks, so it is not trace validation:
  traces recorded from the code are new work.

### Constraints

- Drive the breaker's deadlines through `Ticker`, as `CircuitBreakerReplaySpec` does (`FakeTicker`); the
  `Ticker`-taking `make` is `private[extras]`. The evaluation timeout does not use `Ticker`: it runs on ZIO's clock.
- Write new scenarios as specs in `extras/src/test/scala/zio/openfeature/extras/`.
- Add no new instrumentation to main code. If the model needs a step the tests cannot see, report it as an
  observability finding.

### Suggested Starting Points

- `formal/circuitbreaker/README.md`: "What is outside the model" and the witness and mutant tables.
- The specs that own the behaviour, where a confirmed finding becomes a failing test: `CircuitBreakerSpec`,
  `CircuitBreakerProviderSpec`, `CircuitBreakerEpochSpec`, `BreakerStaleReportingSpec`, `BreakerEmissionOrderSpec`,
  `CircuitBreakerTripSourceSpec`, `CircuitBreakerReturnedErrorSpec`; for the event path `WrapperEmissionOrderSpec`,
  `WrapperEventChannelSpec`, `WrapperReleaseSpec`.
