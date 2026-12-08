# Target-Specific Modeling Guidance: zio-openfeature, registry and shared API

## Required

### Goal

- Find scenarios and invariants of the registry and shared-API topologies (several `FeatureFlagsLive` instances on one
  `OpenFeatureAPI`, one owner) that the existing model `formal/registry/Registry.tla` does not cover, and confirm any
  that the code really violates.

### Scope

- In scope: the files listed in `formal/registry/code-paths`:
  - `core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala`
  - `core/src/main/scala/zio/openfeature/internal/ApiInstances.scala`
  - `core/src/main/scala/zio/openfeature/internal/ProviderRegistration.scala`
  - `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala`: only the parts the registry and shared API use
    (build, ownership, swap start and outcome as seen from another instance, shutdown and teardown)
  - `core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala`: the shared-API and registry builds
- Boundaries/exclusions:
  - One instance's swap protocol (the gate, the rollback's own registration, the orphan watcher, the bridge) is
    `formal/lifecycle`'s, already covered by a separate run. Treat it as given; look at what happens *between*
    instances and domains.
  - The OpenFeature Java SDK 1.23.0 is the environment, not the system under test. Model what it does
    (`ProviderRepository`: one state manager per provider across slots, the binding's captured old manager, the
    `shutDownOld` task on its executor, `shutdown()` of the API) but do not report SDK bugs as findings.
  - Do not report these, which are by design:
    - A failed swap whose previous provider has an `initialize()` in flight for another binding: the code skips the
      rollback on purpose and stays on the failed provider (`SwapFailNoRollback` in the lifecycle model).
    - The SDK's late `shutDownOld` after the API's shutdown cleared the slots (pinned by `SdkLateShutdownCanarySpec`,
      documented in `docs/providers.md`).
    - Two shared-API layers on one domain: a documented misuse that `FeatureFlagsFactories.warnIfSlotBound` warns about.

### Priority Questions

1. Across domains of one registry, can a build, a retry of a failed build, a swap, a failed swap's rollback and a
   client's close interleave so that a provider one slot still serves is shut down, or shut down twice?
   Expected behavior: `RegisteredNotShutDown` and `SharedShutDownOnce` hold; a conflicting call is refused with a
   retryable error and changes nothing.
2. With several layers on one shared API, can a non-owner's swap, failure or close shut down a provider the owner or a
   sibling still serves, or can a non-owner tear the API down?
   Expected behavior: `OneOwner`, `LiveSiblingKeepsProvider`, and only the owner tears the API down.
3. Which of the model's guards (`Create`, `SwapStart`, `SwapTimeout`, `BuildTimeout`, `UserBind`) exclude a shape the
   code can actually reach, and does the code behave correctly in it?
   Expected behavior: every excluded shape is either refused by the code or handled correctly.
4. Do the SDK's queued `shutDownOld` tasks, decided by state manager and not by provider, ever reach a provider that
   is bound again under a new manager by any path (build, retry, swap, rollback, user binding)?
   Expected behavior: no provider a slot serves is shut down.

### Must-cover Interactions

- `FeatureFlagRegistry` ↔ `FeatureFlagsFactories`: one client per domain under the registry's semaphore, a failed
  build, its eviction and its retry with the same or another provider.
- `ProviderRegistration` ↔ `ApiInstances`: the swap-off claims, `shutdownQueued`, `unheldWithShutdownQueued`, the
  owner's and non-owners' records.
- `FeatureFlagsLive` (one instance's swap start, failure, rollback, timeout and close) ↔ another instance or domain on
  the same API.
- The SDK's `ProviderRepository` binding and its executor tasks racing the library's fibers.
- Consider: timeouts at every bounded wait, `initialize()` and `shutdown()` that throw, hang or return late, fiber
  interruption of the caller.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in `build.sbt`.
- Every wait the library does is bounded by a timeout; a provider call may hang forever.
- Build and test with JDK 21 and sbt; `sbt core/Test/compile testkit/Test/compile` passes at the pinned commit.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/registry`)

- `Registry.tla` with its configs: `Registry.cfg` (two instances, two providers, two swaps; seconds),
  `Concurrent.cfg` (three providers, about 900k states, under a minute), `Builds.cfg` (three instances, no swaps).
- Trace validation: `RegistryTrace.tla` with `validate.py`, `trace_labels.py`, `preconditions.py`; `trace-map.md` maps
  actions to code and probe points; recorded fixtures in `traces/accept` and `traces/reject`.
- Recording traces: `ZOF_TRACE=1 ZOF_TRACE_DIR=<dir> sbt "core/testOnly zio.openfeature.ProviderOwnershipShutdownSpec
  zio.openfeature.FeatureFlagRegistrySpec" "testkit/testOnly zio.openfeature.testkit.RegistryFaultSpec
  zio.openfeature.testkit.BoundDomainSpec"` (README, "Trace validation"). TLC 1.8.0 and the CommunityModules `Json`.
- Generated behaviours and replay: `Generate.tla`, `Generate.cfg.in`, `generate.py`, `RegistryReplaySpec`,
  `replay-map.md`; `mbt-regressions/` are committed behaviours; `Targets.tla` and `targets.py` aim the generator.
  `Generate.tla` deliberately keeps some shapes out of the generator: each exclusion is a candidate place to look.
- Mutants: `mutants.py` (model), `codemutants.py` (code), `simmutants.py` (simulation).
- The shared-API simulation `simulation/.../SharedApiSimulationSpec` and `RegistrySimulationSpec`.

### Constraints

- Reuse the existing probes (`LifecycleProbe`, `TraceProbe`, `RegistryRecording`); add no new instrumentation to main
  code.
- Write new scenarios as specs that build instances through `FeatureFlagRegistry` / `FeatureFlagsFactories`, as the
  existing specs do; `SharedApiFixtures` has gated and counting providers.
- Drive timeouts with scripted init deadlines, `TestClock` or probe holds, not real sleeps.

### Suggested Starting Points

- `formal/registry/README.md`: "The SDK's queued shutdown" and "What is outside the model".
- `core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala`: `buildClient` and the retry of a failed domain.
- `core/src/main/scala/zio/openfeature/internal/ProviderRegistration.scala`: `bind`, `unheldWithShutdownQueued`.
- `core/src/main/scala/zio/openfeature/internal/ApiInstances.scala`: claims and `shutdownQueued`.
