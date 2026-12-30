# Target-Specific Modeling Guidance: zio-openfeature, the Optimizely provider

## Required

### Goal

- Find interleavings and remote-service behaviours that break the Optimizely provider's lifecycle and event contract
  (the state diagram in `docs/optimizely.md`), confirm any the code really violates, and show whether a lasting
  hand-written model is worth having.
- No model in `formal/` covers this module. This is a fresh model, not a bring-your-own-model run.

### Scope

All Scala paths are under `optimizely/src/main/scala/zio/openfeature/optimizely/`, at the pinned SHA.

- In scope:
  - `OptimizelyFeatureProvider.scala`: the independent atomics `lifecycle`, `stateRef`, `notificationHandle`,
    `initLatchRef`, `initialRevisionRef` and `watchdogRef`; `initialize`, `failInitialize`, `shutdown`; the poller's
    notification handler and its config-change gate (`shouldEmitConfigChange` compares with the revision captured at
    READY, not with the last one it emitted for); the staleness watchdog (`stopWatchdog` only calls `shutdownNow`); the
    state gate in `decide`; `track`.
  - `OptimizelyProvider.scala`: `buildClient`, `make` (the close order of the owned resources), `releaseProvider`,
    `scoped`/`layer`, `fromOptimizelyClient`.
  - `optimizely/src/main/java/com/optimizely/ab/ObservingOptimizelyHttpClient.java` (any status below 400 is a success).
- Boundaries/exclusions:
  - `ContextTransformer`, the typed decision mapping in `OptimizelyFeatureProvider` apart from `decide`'s state gate,
    validation in `OptimizelyProvider`, and CMAB decisions: out of scope.
  - The Optimizely Java SDK and the OpenFeature Java SDK are the environment: do not report their bugs, only what this
    module does with their behaviour.
  - The instance around the provider (`FeatureFlagsLive`) is covered by `formal/lifecycle`: assumed.

### Priority Questions

1. The datafile goes A (initial), B, A.
   Expected behavior: every change of the served revision after READY emits PROVIDER_CONFIGURATION_CHANGED, the change
   back to A included.
2. A watchdog tick or a datafile notification races `shutdown()`.
   Expected behavior: no STALE, READY or CONFIGURATION_CHANGED event after `shutdown()` returned, and the state ends
   NOT_READY.
3. `shutdown()` lands at each step of `initialize` and of `failInitialize`.
   Expected behavior: never READY or STALE after the shutdown; the handler is removed exactly once; no watchdog executor is
   left running; a later `initialize` on a factory-built provider throws.
4. A retry after a failed start, or a second `initialize` of a caller-managed provider after its `shutdown()`, meets
   `shutdown()` and late notifications from the previous cycle.
   Expected behavior: a notification from an earlier cycle neither releases the new cycle's wait nor emits.
5. The remote service is slow, failing, stale or malformed (see Assumptions).
   Expected behavior: READY to STALE after `staleAfter` without a successful fetch, and STALE to READY on recovery. A 200
   whose datafile the SDK rejects must not hold the provider at READY forever.
6. Evaluations and `track` race the READY/STALE changes and `shutdown`.
   Expected behavior: an evaluation answers from a valid datafile or with PROVIDER_NOT_READY, and never throws. STALE still
   serves.
7. The scope finalizer and the SDK shut the same provider down at the same time.
   Expected behavior: the owned resources close in order, nothing escapes, and both finish within 10 seconds.

### Must-cover Interactions

- `OptimizelyFeatureProvider` ↔ the `HttpProjectConfigManager` poller, through the shared `NotificationCenter` ↔ the
  watchdog executor ↔ the SDK's event emission ↔ `FeatureFlags`.

### Assumptions

- OpenFeature Java SDK 1.23.0 and Optimizely `core-api` 4.7.0, as pinned in the build. JDK 21.
- Time is abstract: a deadline has either passed or not.
- The remote service may be:
  - slow: a first fetch slower than `initWait`, the poller's blocking timeout or the request timeout, a response sent slowly,
    a fetch still in flight at shutdown;
  - failing: 403, 404, 5xx, connection reset, connection refused;
  - stale: 304s, an unchanged revision, a revision that moves backwards;
  - malformed: a 200 with an unparseable or invalid datafile.

## Optional

### Constraints

- Network: in-process WireMock only, through `LoopbackWireMock`. Always `withDatafileUrl(<wiremock>)`,
  `TestHttpClient.failFast`, and `OptimizelyEvents.Disabled` or an injected event handler (the default `Batched` sends to
  Optimizely's servers). Never use a real CDN, SDK key or secret. Do not use the Rift-based `providerFaultTests` module.
- Harness specs live in `optimizely/src/test`; the `OptimizelyTestSupport` helpers and the `private[optimizely]` seams for
  an HTTP client and an event handler already exist.
- The private copy may be instrumented, main code included. A finding counts only when it reproduces on unmodified code.
- Model-check bounds: at most 2 evaluators, 1 or 2 initialize cycles, 1 shutdown and 3 revisions. Switch to simulation if
  exhaustive checking is still running after 30 minutes.
