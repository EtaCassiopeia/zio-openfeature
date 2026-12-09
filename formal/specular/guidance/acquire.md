# Target-Specific Modeling Guidance: zio-openfeature, provider acquisition

## Required

### Goal

- Find scenarios and invariants of provider acquisition (`fromAcquire`, `fromAcquireAsync` and the shared-API
  acquisition builds) that the existing model `formal/acquire/Acquire.tla` does not cover, and confirm any that the
  code really violates.
- The model is small. The question that matters most is its boundary with the provider lifecycle: acquisition racing a
  swap, a shutdown, a scope close or a sibling instance on the same API.

### Scope

- In scope: `formal/acquire/code-paths`, that is `core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala`
  (the acquire paths: the attempt, verify, the hand-off to the switch, the retry, the release and the scope's close).
  Read `FeatureFlagsLive.scala` and `ProviderRegistration.scala` only where acquisition hands the provider to them.
- Boundaries/exclusions:
  - One instance's swap protocol (the gate, the rollback, the orphan watcher) is `formal/lifecycle`'s, and the
    registry/shared-API topology is `formal/registry`'s. Both were covered by separate runs. Treat them as given, except
    where acquisition overlaps them in time.
  - The OpenFeature Java SDK 1.23.0 is the environment, not the system under test. Do not report SDK bugs.
  - Already filed, do not report again: #1096-#1102 and #1106-#1111 (late or queued SDK shutdowns, rollback windows,
    teardown of siblings, registry retries). A new path to one of them is worth a line, not a finding.

### Priority Questions

1. Can a layer release, a scope close or an interrupt arriving between any two acquisition steps leave a provider
   `acquire` returned either not shut down, or shut down twice, or its `Scope` closed before its shutdown?
   Expected behavior: the ownership rule in `formal/acquire/README.md` holds on every path, including the retry after a
   rejected attempt (outside the model today).
2. Can an acquisition that is still running when the instance swaps, shuts down or is retired (owner teardown) bind a
   provider into a slot afterwards, or hand out an instance that reports Ready while its provider is shut down?
   Expected behavior: the late acquisition is released and its provider shut down; nothing serves it.
3. With several acquisition layers on one shared API, can one layer's release shut down or unbind the provider another
   layer serves?
   Expected behavior: each layer releases only what it acquired.
4. Which behaviours does the model leave out on purpose ("Out of reach" in the README: the retry after a rejected
   attempt, verify inside the accepting step, the retry delay), and is the code correct in them?

### Must-cover Interactions

- `fromAcquireAsync`'s attempt fiber ↔ the layer's release and the attempt's timeout.
- The hand-off from acquisition to the switch ↔ a `setProvider` or `shutdown` on the same instance.
- Acquisition on a shared API ↔ the owner's teardown and a sibling's swap.
- Consider: `acquire`, verify and `compose` that throw, hang or return late; interruption of the caller.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in the build.
- Every wait the library does is bounded; a provider call may hang forever.
- JDK 21.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/acquire`)

- `Acquire.tla` with `Acquire.cfg` and `AcquireShared.cfg`; `mutants.py`.
- Trace validation: `AcquireTrace.tla`, `validate.py`, `trace_labels.py`, `preconditions.py`, `trace-map.md`, recorded
  fixtures in `traces/accept` and `traces/reject`. Recording: `ZOF_TRACE=1 ZOF_TRACE_DIR=<dir>` with
  `core/testOnly zio.openfeature.AcquireOwnershipSpec zio.openfeature.AcquireNoNotReadyWindowSpec` (README).

### Constraints

- Reuse the existing probes (`LifecycleProbe`, `TraceProbe`); add no new instrumentation to main code.
- Write new scenarios as specs that build instances through the public factories, as `AcquireOwnershipSpec` does.
- Drive timing with latches, probe holds or `TestClock`, not real sleeps.

### Suggested Starting Points

- `formal/acquire/README.md`: "Out of reach".
- `core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala`: `fromAcquireAsync` and `abandonable`.
