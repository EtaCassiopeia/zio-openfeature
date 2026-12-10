# Target-Specific Modeling Guidance: zio-openfeature, the event lane

## Required

### Goal

- Find scenarios and invariants of the event lane (`OrderedEmitter`) that the existing model `formal/lane/Lane.tla`
  does not cover, and confirm any that the code really violates.
- The model is small. The question that matters most is its boundary with the provider lifecycle: the order and the
  delivery of events across a provider swap, a failed swap's rollback, a shutdown and a sibling instance on the same API.

### Scope

- In scope: `formal/lane/code-paths`, that is `core/src/main/scala/zio/openfeature/internal/OrderedEmitter.scala`, and
  its callers' use of it: `ManagedProvider`, `CachingProvider`, `CircuitBreakerProvider` (the re-emission of events),
  and where `FeatureFlagsLive` reads the provider status and events (the status a client reports after a swap).
- Boundaries/exclusions:
  - One instance's swap protocol is `formal/lifecycle`'s and was covered by a separate run. Treat it as given, except
    where events cross it.
  - The OpenFeature Java SDK 1.23.0 (its emitter pools and API lock) is the environment, not the system under test. Do
    not report SDK bugs.
  - Documented limits, do not report: a lane cut off by `setProviderAndWait`'s `shutDownOld` (the library never calls
    it), and a slow lane cut off at the 3 s close bound (README, "What is outside the model").
  - Already filed, do not report again: #1096-#1102 and #1106-#1111. A new path to one of them is worth a line, not a
    finding.

### Priority Questions

1. Across a swap from provider a to b, can an event a emitted before the swap be applied to the slot after b's
   events, so that the client's status or a status-changed handler reflects a instead of b?
   Expected behavior: once the swap has ended, the slot's state reflects only b's events.
2. Can a failed swap's rollback, a retired instance or a shutdown leave the lane of a wrapper still delivering to a slot
   that no longer holds it, or drop the event that would move a client out of `Error` or `Stale`?
   Expected behavior: no stale delivery changes a slot another provider holds; no event that changes the slot's state
   is dropped while the lane's wrapper is bound.
3. Can the lane deadlock with the SDK's API lock through any library call, including through the caching and circuit
   breaker wrappers' re-emission?
   Expected behavior: the lane never waits while holding a lock, and nothing waits on the lane while holding one.
4. Is the model's environment faithful to SDK 1.23.0's emitter (pools, lock order, `shutDownOld` closing the lane)?

### Must-cover Interactions

- `OrderedEmitter` ↔ the SDK's emitter task and its API read/write lock.
- Re-emission through `ManagedProvider`, `CachingProvider` and `CircuitBreakerProvider` ↔ a swap and its rollback.
- The lane's `close()` and its 3 s bound ↔ a shutdown and an owner's teardown.
- Consider: a provider that emits from inside `initialize()`, from its own threads, or after `shutdown()`.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in the build.
- Every wait the library does is bounded; a provider call may hang forever.
- JDK 21.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/lane`)

- `Lane.tla` (PlusCal, with its translation checked in), `Lane.cfg`, `Witness.cfg`; `witness.py` (documented limits
  stay reachable) and `mutants.py`; `lanecheck.py`.
- There is no trace validation for this model yet; a harness that records the lane's emissions and the slot's writes
  is new work.

### Constraints

- Reuse the existing probes (`LifecycleProbe`, `TraceProbe`); add no new instrumentation to main code.
- Write new scenarios as specs that build instances through the public factories, with providers that emit events on
  cue (the testkit has scripted and gated providers).
- Drive timing with latches, probe holds or `TestClock`, not real sleeps.

### Suggested Starting Points

- `formal/lane/README.md`: "What is outside the model" and the witness and mutant tables.
- The class comment of `OrderedEmitter`.
