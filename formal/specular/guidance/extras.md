# Target-Specific Modeling Guidance: zio-openfeature, the deferred and file-backed extras providers

## Required

### Goal

- Find interleavings in `DeferredProvider`, `HoconProvider` and `DelegateEventChannel` that break the contracts below,
  confirm any the code really violates, and show for each class whether a lasting hand-written model is worth having.
- No model in `formal/` covers these classes. This is a fresh model, not a bring-your-own-model run.

### Scope

All paths are under `extras/src/main/scala/zio/openfeature/extras/`, at the pinned SHA.

- In scope:
  - `DeferredProvider.scala`, all of it: one `AtomicReference[State]` (`NotStarted`, `Constructing`, `Active`,
    `Shutdown`); `doInitialize` builds and initializes the delegate outside the reference, then publishes it with a CAS.
  - `HoconProvider.scala`: `configRef` and `state` are two separate stores (`reload`); an evaluation reads `configRef`
    through `config` more than once (`present`, then `typedRead` or `exactNumber`); `apply(path)` reloads through the
    JVM-global `ConfigFactory.invalidateCaches()`.
  - `DelegateEventChannel.scala`: `attach` and `detach`, with concurrent emission by the delegate.
- Boundaries/exclusions:
  - `EnvVarProvider` and `IntegerWideningLongProvider` hold no shared state: out of scope.
  - `CachingProvider`, `CircuitBreaker` and `CircuitBreakerProvider`, including how they forward a delegate's events, are
    covered by `formal/caching` and `formal/circuitbreaker`: out of scope.
  - `FiberFailures`, `WrapperRelease`, `ConfigValidation`, and everything in core (`formal/lifecycle` and others).
  - Do not report SDK bugs (OpenFeature Java SDK 1.23.0 is the environment). Already filed, do not report again:
    #1212-#1218, #1221-#1224, #1229, #1233-#1236.
  - Documented limits are not findings: `DeferredProvider` forwards no events; a failed `reload()` keeps the old config,
    reports ERROR and sends no event (`docs/extras.md`).

### Priority Questions

1. `shutdown()` lands during construction, during the delegate's `initialize`, or between its success and the CAS; or an
   evaluation has read `Active` when `shutdown` tears the delegate down.
   Expected behavior: the delegate is shut down exactly once; the overtaken `initialize` throws `FatalError`; no
   evaluation that starts after `shutdown()` returned reaches the delegate.
2. Two domains bind one instance, and the second `initialize` arrives while the first is still `Constructing` (it returns
   normally).
   Expected behavior: no domain reports READY, or runs READY handlers, while evaluations through it still answer
   PROVIDER_NOT_READY.
3. Evaluations, `getState`, `track`, `isDomainScoped` and `getProviderHooks` run during the hand-over.
   Expected behavior: each answers either as not ready (or does nothing) or as the delegate. `getState` is never READY
   while evaluations answer not ready.
4. A HOCON evaluation runs while a `reload()` adds, removes or retypes its key.
   Expected behavior: the answer comes wholly from one config (the old value, the new value or FLAG_NOT_FOUND), never
   GENERAL caused by `ConfigException.Missing`.
5. Two `reload()` calls overlap, one failing and one succeeding, or two succeeding with different files.
   Expected behavior: if the reload that finishes last succeeded, `getState` is READY, and `configRef` is never older than
   a config that an earlier-finishing reload already installed.
6. Two channels attach the same delegate at once; `attach` races `detach`; the delegate emits during `detach`.
   Expected behavior: exactly one attachment wins; a loser's `detach` never removes the winner's; no new `onEvent` call
   starts after `detach()` returned.

### Must-cover Interactions

- `DeferredProvider` ↔ the SDK's init executor (through `FeatureFlags.fromProviderAsync`, as in
  `extras/src/test/scala/zio/openfeature/extras/DeferredProviderSpec.scala`) ↔ the delegate.
- `HoconProvider.reload` ↔ evaluations on SDK threads.
- `DelegateEventChannel` ↔ `EventProviderBridge` ↔ the delegate's emitter thread.

### Assumptions

- OpenFeature Java SDK 1.23.0, ZIO 2.1.27 and Typesafe Config 1.4.10, as pinned in the build. JDK 21.
- `construct` and the delegate's calls may block or throw. Time is not modelled.

## Optional

### Constraints

- Harness specs live in `extras/src/test`. Hold threads with latches or testkit's `FaultyProvider` (`HangUntilReleased`,
  `awaitEntered`, `Fault.Emit`), not with sleeps.
- Specs that go through the SDK use `OpenFeatureAPI.createIsolated()`.
- Drive `reload()` through `HoconProvider("feature-flags")` with the `config.file` system property pointing at a temp file;
  rewrite the file between reloads, keep the spec `TestAspect.sequential`, and restore the property afterwards.
- The private copy may be instrumented, main code included. A finding counts only when it reproduces on unmodified code.
- Model-check bounds: at most 2 evaluators, 2 domains, 2 reloads and 1 shutdown. Switch to simulation if exhaustive
  checking is still running after 30 minutes.
