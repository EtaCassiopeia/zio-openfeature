# Target-Specific Modeling Guidance: zio-openfeature, provider lifecycle

## Required

### Goal

- Find scenarios and invariants of the provider lifecycle (swap, watch, shutdown) that the existing model
  `formal/lifecycle/Lifecycle.tla` does not cover, and confirm any that the code really violates.
- Decide whether Specular can build and run a trace harness for this Scala 3 / ZIO 2 codebase at all.
  Report the furthest phase reached and, if a phase stops, why. This verdict decides how later runs over the other
  models of this repository are planned.

### Scope

- In scope: the files listed in `formal/lifecycle/code-paths`:
  - `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala`
  - `core/src/main/scala/zio/openfeature/internal/`: `Bound.scala`, `EventBridge.scala`,
    `FeatureFlagsFactories.scala`, `LifecycleState.scala`, `ManagedProvider.scala`, `OrphanedProviders.scala`,
    `ProviderRegistration.scala`, `ProviderStatusMachine.scala`, `Evaluator.scala` (its readiness gating only)
- Boundaries/exclusions:
  - Other models cover these; leave them out: the registry and shared-API ownership (`formal/registry`), the acquire
    path (`formal/acquire`), the event lane (`formal/lane`), the caching and circuit-breaker extras, and flag evaluation
    beyond readiness.
  - The OpenFeature Java SDK 1.23.0 is the environment, not the system under test. Model what it does
    (`ProviderRepository`'s binding, its executor tasks, `shutDownOld`) but do not report SDK bugs as findings.

### Priority Questions

1. When a swap's admission bound (`Admit`) elapses before the swap can start, can the old provider be shut down twice,
   or can a provider that is still bound be shut down?
   Expected behavior: the swap is refused, nothing changes, and `BoundNotShutDown` holds.
2. When the previous provider's shutdown is still running as the bound elapses, can a provider that serves again be shut
   down?
   Expected behavior: the swap fails with `StillShuttingDown`; no provider that serves again is shut down.
3. When a failed swap's rollback times out and hands over to the orphan watcher, can the orphan be settled or torn down
   more than once, or can the swap lock stay held?
   Expected behavior: the orphan is settled once or torn down once, and the lock is released.
4. When a sibling instance shares the same `OpenFeatureAPI`, can one instance's swap, failure or shutdown break another
   instance's invariants, or can a non-owner tear the API down?
   Expected behavior: the per-instance invariants hold for each instance, and only the owner tears the API down.

### Must-cover Interactions

- `FeatureFlagsLive` ↔ `LifecycleState`: swap admission, the swap gate, outcome recording, shutdown.
- `FeatureFlagsLive` ↔ `OrphanedProviders`: a timed-out swap's or rollback's provider handed over, settled or torn down.
- `ProviderRegistration` / `ManagedProvider` ↔ the SDK's `shutDownOld` task on its executor: the SDK shuts the replaced
  provider down once the new one initializes, decided by state manager, not by provider.
- Consider: timeouts at every bounded wait, `initialize()` and `shutdown()` that throw, hang or return late, fiber
  interruption of the caller, and the SDK's own threads racing the library's fibers.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in `build.sbt`.
- Every wait the library does is bounded by a timeout; a provider call may hang forever.
- Build and test with JDK 21 and sbt; `sbt core/Test/compile testkit/Test/compile` passes at the pinned commit.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/lifecycle`)

- `Lifecycle.tla` with its configs:
  - `LifecyclePR.cfg` (pull-request bound, about 34M states) and `Shutdowns.cfg` (shutdowns that throw or hang): use
    these bounds, or simulation, for model checking;
  - `Lifecycle.cfg` is the full bound (about 174M states, about 40 min): do not check at it;
  - `Liveness.cfg` and `ShutdownsLiveness.cfg` are liveness configs; `Witness.cfg` and `Evaluation.cfg` are
    special-purpose.
- `LifecycleProofs.tla`: TLAPS proofs of part of the invariants.
- Trace validation: `TraceValidation.tla` with `validate.py`, `trace_labels.py` and `tracecheck.py` (in `formal/`);
  recorded fixtures in `traces/accept` and `traces/reject`; `trace-map` details in `README.md`.
- Recording traces: `ZOF_TRACE=1 ZOF_TRACE_DIR=<dir> sbt "testkit/testOnly zio.openfeature.testkit.LifecycleInterleavingSpec
  zio.openfeature.testkit.ChoreographyReplaySpec"` (see `README.md`, "Trace validation"). Traces use TLC 1.8.0 and the
  CommunityModules `Json` module.
- Replay: `choreographies/` (scripted multi-point interleavings), `replay-map.md`, and `LifecycleReplaySpec`;
  `generate.py` with `Generate.tla` writes behaviours for the replay; `mbt-regressions/` are committed ones.
- Mutants: `mutants.py` (model) and `codemutants.py` (code).

### Constraints

- Reuse the existing probes (`LifecycleProbe`, `TraceProbe`, `TraceRecording`); add no new instrumentation to main
  code.
- Write new scenarios as testkit specs that build instances through `FeatureFlagsFactories`, as the existing specs do.
- Drive timeouts the way the existing specs do (scripted init deadlines, `TestClock` or the probe holds), not with
  real sleeps.

### Suggested Starting Points

- `formal/lifecycle/README.md`: what the model covers, what it leaves out, and why.
- `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala`: `runSwap`, the rollback and `teardown`.
- `core/src/main/scala/zio/openfeature/internal/LifecycleState.scala`: admission and the swap gate.
- `core/src/main/scala/zio/openfeature/internal/OrphanedProviders.scala`: the orphan watcher.
