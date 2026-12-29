# Provider lifecycle: design record

How the provider lifecycle (`setProvider`, shutdown, the scope close, provider events, the init watchdog) is built,
why, what was tried before, and where it is going. [Lifecycle and events](../lifecycle.md) says what the lifecycle
does; this page says why it is built the way it is. It is kept current: a change to the lifecycle's design updates it.

## The problem the lifecycle solves

The OpenFeature Java SDK holds the provider. It binds a new provider to a slot before calling its `initialize()`,
runs that call on its own executor, shuts the replaced provider down only once the call returns, dispatches a
provider's events on a cached pool with no order between them, and reuses an existing registration when the same
provider is bound to a second domain. `FeatureFlags` has to turn that into a status an application can rely on, a
swap that either installs the new provider or leaves the old one serving, and a shutdown after which nothing moves.
Most of it happens on threads the library does not own.

## How it got here

Each row is a change to the design, the issues that forced it, and what it taught. Fixes that did not change the
design are not listed.

| Change | Issues | What it taught |
|:--|:--|:--|
| One swap lock serializes `setProvider` calls | #102 | Two swaps at once corrupt the status; one holder at a time. |
| Register without waiting, then wait with a bound; no rollback on a timeout | #433, #434 | `setProviderAndWait` holds the SDK's write lock across `initialize()`, so a hanging provider wedges every later swap and the API shutdown. A started swap runs to its outcome even if its caller is interrupted. |
| The instance's resources have one owner: the hub closes with the scope, `awaitReady` ends on shutdown | #435 | Teardown is one uninterruptible path. |
| `fromAcquireAsync` registers a wrapper that switches its delegate, never a second SDK registration | #512 | The library can register its own object. The SDK refuses evaluations while a slot is `NOT_READY`, so a swap that goes through the SDK always has a window. |
| `fromAcquireAsync` has one owner for what `acquire` returns: a reference set in the step that creates the provider, released by one finalizer registered before `build` | #813 | A step-by-step `onError` misses an interrupt between steps, and a user finalizer cannot tell whether its provider is serving. An interrupt also discards what a blocking call returns, so an abandoned attempt is interrupted only once it is suspended. |
| The event bridge attaches before the provider is registered, or right after the bind when the slot is served by another provider | #531 | A `READY` dispatched during registration is otherwise missed or doubled. |
| Every SDK and provider call on a lifecycle path is bounded, enforced by a source guard | #561, #744 | A provider that cannot shut down must not hang the scope. The bound is `Timeouts.boundedFinalizer`, which every module's release uses: a plain `timeout` in a finalizer cannot abandon an uninterruptible call. |
| The status follows the SDK's state for the slot, read when the event is handled, not the event's type | #563, #601, #613, #617, #634 | Events have no order; the slot does. Status is a function of the slot plus the two sticky terminals, `Fatal` and shutdown. |
| Shutdown and the scope close take the swap lock | #565, #636 | A swap that settles after the final `NotReady` moves the status out of it. |
| A timed-out swap's previous provider is tracked until the new one settles | #564 | The SDK shuts the replaced provider down only if `initialize()` returns; on a timeout nothing else will. |
| A replaced provider is installed again only once the SDK's shutdown of it has run (bounded), not when the holder's `initialize()` returns; a timed-out rollback's failed provider is an orphan of the rollback's registration on an instance that owns its API, and is left to the SDK on a shared one | #728 | The SDK shuts the replaced provider down on its executor, after the return that the library observes; a guard keyed on the return has a window the SDK's own `shutDownOld` fills. |
| A re-install or a build whose provider's own `shutdown()` is still running when the bounded wait ends is refused, not installed | #890, #930 | Installed, the provider was closed by that call's return while the status read `Ready`. A shutdown the SDK skipped never reaches the wrapper, so it is still waited out and the swap proceeds. A build never goes through admission, so it checks the same wrapper signal before it binds; the signal does not reset when an `initialize()` enters. |
| Probe points and the interleaving grid; the TLA+ model, its mutants and trace validation; enforced and assumed preconditions told apart | #576, #582, #655 | Random timing finds races slowly and cannot replay them. The model's "assumed" preconditions were exactly the entry paths not yet under the lock. |
| A shutdown cancels an `initialize()` the SDK was handed and has not started | #1055 | Both the orphan settle and the SDK's own shutdown of a replaced provider can reach it before its queued call; that call then initialized it after its shutdown, and nothing shut it down again. |
| A provider whose `initialize()` may still run is remembered, so no path initializes it again | #619, #635, #669 | The SDK runs `initialize()` on its executor and never says when it returns. Four structures ended up answering the same question. |
| The wait listens for the SDK's own `READY` to tell "failed" from "initialized, then reported an error"; a second handler for nameless providers; a reuse heuristic | #623, #629, #630 | An `ERROR` state has two causes the slot cannot tell apart. Each heuristic stood in for one unavailable fact: whether `initialize()` returned. |
| Refusals after shutdown and after the scope close, checked under the swap lock | #631, #665, #671 | A refusal checked outside the lock, or set by only one of the owners, is a revival. |
| Evaluations carry a swap generation and distrust an answer made across a swap | #658 | The SDK resolves the slot's provider per call, so an evaluation can be answered by a provider the swap has already rejected. |
| An API has one owner, which retires every instance on it | #652 | Layers sharing the global API clobbered each other's slot. |
| A failure shuts a provider down only when it is the library's own wrapper and no other live instance that has not failed on it is bound to it | #796 | The guard asked how the wait ended, not who registered the provider. The SDK shares one state manager between slots, so "the library's wrapper" is not enough either; it does not list an API's slots, so the instances are what is asked. An instance marks its own failure before it asks, or two failing together each defer to the other and nothing shuts the provider down. A failed swap marks itself too, and its rollback decides as well, since the SDK skips a provider another slot holds (#800). |
| **Managed registrations and one lifecycle state** (#696) | #696, #697, #698, #699 | See below. |

The pattern in the second half of the table: each fix added one more fact and one more check at the point where the
previous fix stopped. By the end, "is this provider still initializing" had four answers, the registration wait had
four heuristics, and the refusal chain had four flags set by three owners. A catalogue of the 31 lifecycle issues from
#433 to #693 sorts 11 as misreadings of the SDK's state or events, 5 as orderings among the library's own actions, 4 as
missing refusals, 3 as bookkeeping leaks, 1 as an evaluation race and 7 as other. Three properties would have covered
24 of them: the status as a pure function of the SDK's slot state plus the two sticky terminals; one tracked record per
registered provider from bind to its single shutdown; one owner for every lifecycle action, including evaluation
versioning.

## The design

The library never learned directly whether a provider's `initialize()` returned, whether the SDK called its
`shutdown()`, or in what order it emitted its events. The SDK calls `initialize(ctx, domain)` and `shutdown()` on
whatever object is registered, and `EventProvider.emit` returns an `Awaitable`; so the library registers its own
object and observes all three.

**`ManagedProvider`** is what the library registers with the SDK: one per user provider, delegating every
`FeatureProvider` member. It counts `initialize()` calls in flight per binding and completes a promise when the call
returns or throws, with the real exception; it delegates `shutdown()` once per initialization cycle, so a provider is
shut down at most once by construction; a shutdown that reaches it while the SDK holds an `initialize()` it has not
started cancels that call, which then fails without reaching the provider, so a provider is never initialized after
its shutdown; and it forwards its delegate's events through one ordered lane, a thread that
emits and awaits each event in turn, so the slot's state writes follow the order in which the wrapper received them. The
lane holds the events from a binding until the `initialize()` that binding handed the SDK has entered: the SDK runs that
call only if the new registration is still `NOT_READY` when its task starts, and an event delivered first would move it
off `NOT_READY`. Events held for a call a shutdown cancelled are dropped. The SDK's own `READY` and `ERROR` for an initialization still go
through its pool and are not ordered with the wrapper's emissions. The registration's outcome does not depend on those
events, but `settle` waits, until the init deadline, for the SDK to write the slot's state after `initialize()` returns,
and an async start becomes `Ready` only from the SDK's `READY` event, read against the slot.

**`Registration`** binds and then awaits that promise, bounded by `initTimeout`. One read of the manager's state right
after the bind tells a fresh initialization from one already running for the same binding and from a reused
registration that ran none. The `READY` watch, the error observer and the grace windows are gone. What is left of the
slot poll is the short read for the SDK's write after `initialize()` returns, bounded by the init deadline, and the poll
of a provider you registered yourself. A timed-out swap's previous provider is settled by the same promise.

A provider the user already registered with the API, in the target slot or the default one, is the exception: wrapping
it would run its `initialize()` again, or fail on an `EventProvider` the SDK holds. The library binds that registration
as it is (`Bound.Foreign`), settles on the state the SDK reports for it, and gives it none of the wrapper's guarantees.

**`LifecycleState`** is one record holding the model's library variables (status, installed provider, lock, gate, swap
in flight, orphans, shut down, closed; `formal/lifecycle/README.md` maps each), the registrations still initializing
with what each replaced, plus
ever-readiness, a deferred init deadline and the generation; and **`step`** is one pure function from a state and an
input to the next state, the status it moved to and the effects to run. Every refusal is decided in `step`, so no entry
path can skip it. The swap lock stays as the serializer of the multi-step sequences.

The status lives in the status ref, which the testkit shares (its `setStatus` goes through `step` while an instance is attached, and writes the ref only when none is); the rest of the record lives beside
it, and every step runs under the status ref's `modifyZIO`, whose semaphore makes both writes one step. The gate and the provider name, which SDK threads and the evaluator
read synchronously, are written in the same step; a swap's start writes the generation right after its step has
published the status, so a reader that sees the new generation also sees the swap's `NotReady`; the effects run after it, never under the semaphore.

What stays: the probe points, the interleaving grid, the model and trace validation, which now check observed `inits`,
`ran` and `shuts` rather than assumed ones; the evaluation path and its generation check; the two-tier status rule.

### Options weighed

| Option | What it fixes | Why not |
|:--|:--|:--|
| An actor with a mailbox: one consumer fiber, commands for swap, shutdown, event, outcome | Orders the library's own actions; one owner for the state | It does not order the SDK's pool, where most misreadings came from. Evaluations stay outside the mailbox. Long work still forks and reports back, so the in-flight records remain. A priority lane reintroduces reordering. It would rewrite the harness and the code at once. |
| Poll and wake, in the style of Rust futures | Re-derives decisions from the current state on every wake-up | ZIO is already that runtime. Its rule is kept: apply the SDK's state read at handling time, not the event's type. |
| Keep the design and keep patching | Nothing structural | Each fix adds a flag or a grace window; the grace windows cap latency and stay flaky under load. |

The actor idea is kept where it is sound: an ordered inbox per provider at the one boundary where order was lost, the
provider's own emissions.

### Decisions and known limits

- `api.getProvider()` on an API the library owns returns the wrapper. `getMetadata` delegates, so names are unchanged.
  `fromAcquireAsync` already behaved this way.
- A provider already attached to another API fails at build time, not at registration.
- The lane orders the slot's state writes from the wrapper down. Two things it cannot order: two emissions a
  provider issues back to back without awaiting, which the SDK's cached emitter pool can swap before any wrapper
  sees them (a provider that needs order awaits its own emissions), and the handler bodies, which the SDK runs on
  its executor, so the bridge keeps reading the slot when a handler runs and the order in which `events` publishes
  them is as documented. The extras wrappers get the same lane (#700), and a multi-provider chain one per
  initialization (#1193). The lane's ordering and its lock argument
  are checked by a TLA+ model, `formal/lane` (#725). It also keeps both limits reachable as witnesses: the unawaited
  swap, and what calling `setProviderAndWait` would do (a cut-off emission, or a deadlock).
- A hanging `initialize()` is still not interruptible; the timeout semantics are unchanged.
- Two equal but distinct provider instances on one API are two registrations.
- Two models check the lifecycle: `formal/lifecycle` is one instance's swap protocol, event bridge, orphans and
  teardown; `formal/registry` is one API with several instances on several domains, where the ownership rules
  live (one owner tears the API down, a non-owner's close touches nothing shared, every registered provider is
  shut down once, one client per domain, a `Bound.Foreign` provider or a wrapper a live sibling is bound to is never
  shut down by a failure under another instance). They
  compose by assumption, not by TLC: neither re-checks the other's claims.

## Status

| Phase | Issue | State |
|:--|:--|:--|
| 1. `ManagedProvider` and the promise-based `Registration`; event-driven orphans | #697 | done |
| 2. `LifecycleState` and `step` | #698 | done |
| 3. `SwitchableProvider` merged into `ManagedProvider`; one wrapper per registry provider | #699 | done |

The three phases are done. `fromAcquireAsync` registers a switchable `ManagedProvider` on its fallback and points it at
the composed stack once that is initialized. The switch is not an SDK registration; `step` admits it only while the
switch is the installed provider and the instance is open. A switchable wrapper is never cached, since what it
delegates to changes. Every other wrapper is cached by provider identity, so a provider bound to several domains of a
registry is one registration, initialized once and shut down once.

## Where code runs off a fiber

A probe point parks the thread that reaches it, so the points a test can hold are bounded by where the code runs. This
is the map for choosing them: what runs outside a ZIO fiber, and which `LifecycleProbe` point, if any, reaches it. The
library is named by symbol, so the list survives edits. The SDK is cited by file and line at the pinned version, 1.23.0
(`openFeatureSdkVersion` in the build).

**The library**

| Where | What runs there | Probe point that reaches it |
|:--|:--|:--|
| `OrderedEmitter`'s thread (`zio-openfeature-emitter`, one per wrapper's lane, and one per initialization of a multi-provider chain) | `EventProvider.emit(...).await()`, one emission at a time | None on the lane itself. The emission's delivery reaches `DeliverEvent` on the SDK's handler thread. |
| `ProviderRegistration`'s `settleForeign` | A poll of the SDK's state for a provider bound outside the library, every 10 ms on `System.nanoTime`, inside `ZIO.attemptBlocking` | None: it can only be reached by timing. |
| `ProviderRegistration`'s `awaitWritten` | The wait for the SDK's `READY` write after `initialize()` returns, polled on `System.nanoTime` | `InitReturned`: the SDK writes `READY` once `initialize()` returns, so holding that point keeps the slot `NOT_READY` and this wait polling. |
| `InitDeadline.default` | `CompletableFuture.orTimeout`, a JDK timer no `TestClock` fires | `SwapTimeout`, after it fires. A test fires it on demand with its own `InitDeadline` (`ScriptedInitDeadline`), which `FeatureFlagsFactories.build`, `buildAsync` and `FeatureFlagRegistry.fromProvider` take. |
| `EventBridge.runHandler` | `runtime.unsafe.run` of the bridge's effect on the SDK's event-handler thread | `DeliverEvent`, then `ApplySignal` and `StatusWritten`. Holding one holds the SDK's handler task. |
| `ManagedProvider`'s probe calls | `Runtime.default.unsafe.run(probe.at(...))` on the thread that calls the wrapper: the SDK's provider thread, or ZIO's blocking pool when the library shuts a provider down or retries a failed `initialize()` itself. Only when the probe is not `LifecycleProbe.none` | `InitEntering`, `InitEntered`, `InitReturned`, `InitOutcome`, `ProviderShutDown`, `ShutdownReturned`. Holding one parks that thread: hold `ProviderShutDown` with a `caller` prefix to pick which. |
| Every `ZIO.attemptBlocking` | SDK calls on ZIO's blocking pool: `setProvider` under the API's write lock, `api.shutdown()`, slot reads, and provider calls through `ProviderCalls` | Around them, not inside: `SwapBind` before a swap's registration and `SdkBind` after it, `BuildBind` for a build, `ShutdownStart` and `ShutdownDone` around the teardown. An evaluation's provider call has no lifecycle point. |
| `LongAwareMultiProvider`'s `captured` thread-local | A provider hook's `before` records the caller, the long getter reads it, `finallyAfter` clears it. It relies on the SDK running all three on the evaluating thread | None. |

**The SDK**

| Where (1.23.0) | What runs there | Probe point that reaches it |
|:--|:--|:--|
| Provider pool, `ProviderRepository.java:29-30` (`openfeature-provider-thread`) | `initialize()` (submitted at `:191`) and `shutdown()` of a replaced provider (`:309`). `shutdown()` of the API waits up to 3 s for it (`:378-385`) | The wrapper's `InitEntering` to `InitOutcome`, and `ProviderShutDown` with `caller` starting `openfeature-provider-thread-`, then `ShutdownReturned` |
| Event-handler pool, `EventSupport.java:31-32` (`openfeature-event-handler-thread`) | Every event handler (`:131`) | `DeliverEvent` and the bridge's points after it |
| Emitter pool, `EventProvider.java:27-28` (`openfeature-event-emitter-thread`), one per `EventProvider` instance | Each `emit` (`:109`), under the API's read lock, which then wakes the emission's `Awaitable` | None. Hold `DeliverEvent` for the handler it hands the event to. |
| Multi-provider init pool, `LongAwareMultiProvider.initializeMembers` (a hand-built `MultiProvider` makes its own, `multiprovider/MultiProvider.java:141`) | The children's `initialize()` calls, a pool local to `initialize` | None inside. The chain's own wrapper brackets the call with `InitEntered` and `InitOutcome`. |
| `Awaitable.await`, `Awaitable.java:27` | The wait for an emission to be handled. Only `OrderedEmitter`'s lane waits on it, and it ignores interrupts | None |
| The API lock, `OpenFeatureAPI.java:51` | A read-write lock: write for `setProvider` and `shutdown`, read for each emission | None inside. `SwapBind` and `SdkBind` bracket the write-locked registration. |
| `registerStateManagerLock`, `ProviderRepository.java:31` | Taken by registration (`:167`), the shutdown of a replaced provider (`:278`) and the API's teardown (`:352`) | None |

An entry marked "none" is reachable only by timing: by the concurrent simulation's schedule perturbation, or by a
test that controls the SDK object itself.

## Changing the lifecycle

A change to the lifecycle code goes with the model: a pull request that touches a file in `formal/lifecycle/code-paths`
either changes `formal/lifecycle` or says why not (`formal/lifecycle: unaffected because ...`). The same rule holds for
every model in `formal/`, each with its own `code-paths` ([Development](../development.md)). The model relies on the
run-to-completion guarantees in the rows for #433/#434 and #435: its actions are atomic, so a change that makes a swap
or the teardown interruptible must model the interruption (`formal/lifecycle/README.md`, "Failures and crashes"). A new step gets a probe point
and a row in the interleaving grid's reach table; a fixed bug gets a mutant. A change to the design gets a row in the
table above. [Development](../development.md) has the commands.
