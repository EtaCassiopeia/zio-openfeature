# Target-Specific Modeling Guidance: zio-openfeature, the multi-provider chain

## Required

### Goal

- Model the chain's status, event forwarding, initialize/shutdown cycles and strategy results while its members, its
  owner and its callers act concurrently. Find interleavings that break the contract its documentation states, and
  confirm any that the code really violates.
- No model in `formal/` covers this class. This is a fresh model, not a bring-your-own-model run. The code is plain JVM
  concurrency, not ZIO: a monitor (`lock`), `AtomicBoolean`s, a `ThreadLocal`, daemon threads, and callbacks on SDK and
  member threads.

### Scope

Paths are under `core/src/main/scala/zio/openfeature/`, at the pinned SHA.

- In scope:
  - `internal/LongAwareMultiProvider.scala`, all of it:
    - `initialize` (:81-119): resets `shutDown` outside `lock` (:82), sets every status to `NOT_READY` under `lock`,
      attaches to each member it is not already attached to (:89-104, undone at :105-109 only when attaching throws),
      runs `super.initialize`, then under `lock` sets every status to `READY` and `running = true` (:115-118).
    - `shutdown` (:128-136): once per initialization (a CAS on `shutDown`); clears `running` and the chain's state,
      detaches, then shuts the members down.
    - `shutDownMembers` (:224-260): each member instance on a daemon thread of its own, an instance listed twice shut
      down twice in turn; an interrupt of the caller is passed on once and the caller still waits for all; the first
      failure is rethrown with the others suppressed.
    - `onChildEvent` (:152-182): on the member's emitter thread; updates the statuses under `lock`, emits outside it;
      drops events while the chain is not running.
    - The aggregate (`aggregateOf`, `eventFor` in the companion): the worst status, `FATAL` > `NOT_READY` > `ERROR` >
      `STALE` > `READY`.
    - The long path: a `ThreadLocal` set by a provider hook (:184-199) and read on the calling thread before the
      strategy runs (:273-306).
  - `MultiProviderStrategy.scala`: `toSdk` (:55-69) and the documented fall-through rules (:71-90).
- Environment, modelled as actors:
  - The SDK's `MultiProvider.initialize` (1.23.0): it initializes the members in parallel on a fixed pool with
    `invokeAll`, and calls `shutdown()`, which is this class's override, when a member fails. Check in the SDK jar
    whether another member can still be initializing at that point.
  - The SDK's strategies: members in order, on the caller's thread.
  - The owner, which may call `shutdown()` at any point: `ManagedProvider.shutdown` cancels only an `initialize` that is
    queued and not yet entered, so a chain whose initialization ran past its bound can be shut down during it. The owner
    may initialize the chain again, with or without a shutdown in between.
  - Member events, through `core/src/main/scala/dev/openfeature/sdk/EventProviderAccess.scala`.
- Boundaries/exclusions:
  - `ManagedProvider`, `EventBridge` and `ProviderStatusMachine` belong to `formal/lifecycle`; `FeatureFlagsFactories`
    and `fromAcquireAsync` to `formal/acquire`; `OrderedEmitter` to `formal/lane`. Do not model them.
  - The members' internals and the SDK's `MultiProviderHookExecutor` are out of scope.
  - Do not report SDK bugs (OpenFeature Java SDK 1.23.0 is the environment). Already filed, do not report again: #602,
    #941, #984, #1063, #1096-#1111, #1123-#1142, #1147, #1148, #1156-#1169.

### Priority Questions

1. The owner's `shutdown()` races `initialize`: before the reset of `shutDown` (:82), while attaching (:89-104), during
   `super.initialize`, or before the final block (:115).
   Expected behavior: once a shutdown has returned and no later `initialize` has started, `getState` is not `READY`, the
   chain re-emits nothing and holds no attachment, and each member is shut down at most once per initialization. That is
   the assumption `formal/acquire/README.md` makes for `InitFails` ("a failing chain has already shut itself down, and
   `LongAwareMultiProvider.shutdown` absorbs the second call"); say whether the run confirms or breaks it.
2. Members initialize, fail or shut down at different times, including one failing while another still initializes.
   Expected behavior: after `initialize` returns or throws, each attachment it made is either held by a running chain or
   released; a member whose `shutdown()` ran before its own `initialize` returned is not left initialized for good. Also
   say whether a member's `ERROR` or `FATAL` emitted during initialization is lost for good: it is overwritten (:116)
   on purpose (:112-114), while the scaladoc (:45-46) says a status is afterwards "whatever its events say".
3. Member events during the chain's own `initialize` and `shutdown`, and from two members at once.
   Expected behavior: once events stop, the last status event the chain emitted matches `getState`. The order between
   two members' changes is documented as best-effort (:150-151): say whether a final mismatch is covered by that
   sentence or goes beyond it.
4. The aggregate against the members' statuses.
   Expected behavior: `getState` equals the aggregate of the member statuses whenever the chain is running, including a
   member listed twice, one whose event channel something else holds (:91-98), and one that is not an `EventProvider`.
5. A strategy's result when a member throws, hangs or is shut down partway through an evaluation, with concurrent
   evaluations on the long path.
   Expected behavior: the result is the strategy table in `docs/providers.md` ("Ask several providers in order") applied
   to the members' answers in order; no answer is attributed to the wrong member; each long evaluation's member hooks
   see their own caller's client metadata and hints.
6. Initializing again, after a shutdown (a retry) and without one (a rollback registering the chain again).
   Expected behavior: members stay attached, events are forwarded again, and the members are shut down again.
7. The members' concurrent shutdown (:224-260): a member whose `shutdown()` hangs or throws, an interrupt of the caller,
   and an `initialize` starting while an earlier shutdown's member threads still run.
   Expected behavior: every member's `shutdown()` is started whatever the others do; the call returns only once all have
   returned; no member is initialized again by a new cycle and then shut down by the previous one, unless the caller
   broke the contract by not waiting. Say which callers in the library can do that.

### Must-cover Interactions

- Chain ↔ the SDK's initialization pool ↔ member emitters ↔ the owner's `shutdown` ↔ callers' strategy runs.
- An `initialize` cycle ↔ the previous cycle's shutdown.

### Assumptions

- OpenFeature Java SDK 1.23.0, as pinned in the build. JDK 21.
- Members return eventually unless a scenario scripts them to hang.

## Optional

### Constraints

- Drive the chain directly: `FeatureFlags.multiProvider(members, strategy)` over testkit `FaultyProvider` members
  (`HangUntilReleased`, `HangUntilShutdown`, `Throw`, `Emit`), on threads the test controls. Use `FeatureFlags.build` on
  `OpenFeatureAPI.createIsolated()` only for a status scenario that has to be seen end to end, as
  `testkit/src/test/scala/zio/openfeature/testkit/MultiProviderEventsSpec.scala` does.
- Traces: ndjson with a sequence number, in the format of
  `core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala`: each member's `initialize` and `shutdown` (entered,
  returned), each `emit`, every event the chain re-emits (a recorder attached to the chain through
  `EventProviderAccess.attach`), and `getState` after each step.
- Add no new instrumentation to main code. If the model needs a step the tests cannot see, report it as an
  observability finding.
- Drive timing with latches, not real sleeps.
- Model-check bounds: 2 to 3 members, at most 2 events per member, at most 1 re-initialization, at most 2 concurrent
  evaluations, 1 owner `shutdown`. Switch to simulation if exhaustive checking is still running after 30 minutes.

### Suggested Starting Points

- The specs that own the behaviour, where a confirmed finding becomes a failing test: core `LongAwareMultiProviderSpec`
  (attachment, events, long path), `MultiProviderStrategySpec`, `MultiProviderStrategyPropertySpec`,
  `MultiProviderHookSpec`, `AcquireOwnershipSpec` (the chain under `fromAcquireAsync`), and testkit
  `MultiProviderEventsSpec` (status through `FeatureFlags`).
- `docs/spec-compliance.md` ("Multi-Provider status and events (Appendix A)"), `docs/providers.md` ("Ask several
  providers in order"), and the class scaladoc (:31-52).
