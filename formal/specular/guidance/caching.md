# Target-Specific Modeling Guidance: zio-openfeature, the caching provider

## Required

### Goal

- Find scenarios and invariants of `CachingProvider` that the existing model `formal/caching/Caching.tla` does not
  cover, and confirm any that the code really violates.
- The model leaves out time, eviction, `shutdown`, direct `invalidateAll` and, apart from the
  `CONFIGURATION_CHANGED` that drives invalidation, the delegate's events. Those timed cases and the event path are what
  this run is for.

### Scope

Paths are under `extras/src/main/scala/zio/openfeature/extras/`, at the pinned SHA.

- In scope:
  - `CachingProvider.scala` (the file listed in `formal/caching/code-paths`), over zio-cache 0.2.8: `cached`
    (:289-342), `invalidateAll` (:389-396), `onDelegateEvent` (:185-188), `attachDelegate` and `initialize`
    (:193-206), `shutdown` (:216-222).
  - Its use of `DelegateEventChannel.scala`.
- Boundaries/exclusions:
  - The lane's internals (`core/.../internal/OrderedEmitter.scala`) belong to `formal/lane`. Do not re-model them:
    assume its `SlotOrderFollowsReceipt` and `NoDrop`. The wrapper's use of the lane is in scope.
  - The lifecycle and registry models (`formal/lifecycle`, `formal/registry`) own what happens around a registered
    provider. Do not model them.
  - zio-cache 0.2.8 and OpenFeature Java SDK 1.23.0 are the environment. Model what they do; do not report their bugs.
  - Documented limits, do not report: what `formal/caching/witness.py` keeps reachable (`InFlightNeverStale`,
    `MapNeverHoldsBad`, `NoStrandedWrite`), and concurrent callers of one absent flag sharing the winner's default
    (the class scaladoc).
  - Already filed and fixed, do not report again: #449, #566, #586, #647, #824, #984, #1141. A new path to one of them
    is worth a line, not a finding.

### Priority Questions

1. TTL expiry races a lookup in flight, that lookup's write-back and an invalidation.
   Expected behavior: expiry only makes a later read miss. `NoStaleAfterInvalidate`, `NoCachedFailure` and
   `JoinersGetARun` (`formal/caching/README.md`, "What it checks") hold with expiry as an extra removal at any step.
2. Capacity eviction happens in the same races.
   Expected behavior: the same.
3. A `CONFIGURATION_CHANGED` and other delegate events pass through the wrapper (:185-188).
   Expected behavior: the invalidation completes before the re-emitted event reaches handlers; `READY`, `ERROR` and
   `STALE` are re-emitted in received order; nothing is re-emitted once `shutdown` has returned.
4. `shutdown`, or a direct `invalidateAll`, races lookups.
   Expected behavior: the same three invariants.

### Must-cover Interactions

- Callers ↔ zio-cache's lookup, write-back, expiry and eviction ↔ invalidation.
- The delegate's event thread ↔ `invalidateAll` ↔ the lane's re-emission ↔ `shutdown`.

### Assumptions

- OpenFeature Java SDK 1.23.0 and zio-cache 0.2.8, as pinned in the build. JDK 21.
- The delegate may throw, answer with an error code or `DEFAULT`, or take arbitrarily long, and may emit from its own
  threads.

## Optional

### Bring-your-own-model inventory (`--byom` points at `formal/caching`)

- `Caching.tla` (PlusCal with its translation checked in; run `pcal.trans` after editing the algorithm) and
  `Caching.cfg`. TLC's deadlock check stays on.
- `witness.py` (documented limits stay reachable), `mutants.py` (model mutants) and `cachingcheck.py`.
- Replay: `Generate.tla`, `Generate.cfg.in` and `formal/generate.py`; `CachingReplaySpec`
  (`extras/src/test/scala/zio/openfeature/extras/`), `replay-map.md`, `targets.py`, `mbt-regressions/` and
  `codemutants.py`. The replay command is in `README.md`, "The replay through the code" (:127-130); it needs TLC 1.8
  and the community modules.
- There are no recorded traces. The replay drives the code with the model's own walks, so it is not trace validation:
  traces recorded from the code are new work.

### Constraints

- Drive TTL with a short real `ttl`, as `CachingProviderSpec` does (:516-521).
- Write new scenarios as specs in `extras/src/test/scala/zio/openfeature/extras/`.
- Add no new instrumentation to main code. If the model needs a step the tests cannot see, report it as an
  observability finding.

### Suggested Starting Points

- `formal/caching/README.md`: "What is outside the model" and "The replay through the code" (what the replay fuses).
- The specs that own the behaviour, where a confirmed finding becomes a failing test: `CachingProviderSpec`,
  `CachingInvalidationRaceSpec` (its `GatedProvider` holds delegate calls), `CachingInvalidationStalenessSpec`,
  `CachingJoinedLookupSpec`; for the event path `WrapperEmissionOrderSpec`, `WrapperEventChannelSpec`,
  `WrapperReleaseSpec`.
