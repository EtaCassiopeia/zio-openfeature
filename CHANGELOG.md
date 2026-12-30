# Changelog

All notable changes to **zio-openfeature** are documented in this file.

The format follows [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **The lifecycle model's trace check fails when the recorded runs stop reaching one of its actions** (#1047,
  test-only). `TraceValidation.tla` keeps a history variable that names the model action each step takes, the SDK's
  steps included, which TLC's own output does not. `validate.py --actions` credits a run with the steps it forces and
  fails on an action no accepted run takes, or on a stale entry in its list of unreachable ones. CI counts the suites' runs and the simulation's together and
  writes each model's coverage to the job summary. Its first run found that no recorded run reached a swap the SDK
  refuses to bind; `LifecycleFaultSpec` now records one.
- **The multi-provider chain has a TLA+ model** (#1200, test-only). `formal/multiprovider` covers overlapping
  `initialize()` and `shutdown()` calls, the members' own calls and status events and the chain's re-emission, over
  repeated cycles. CI checks its configs and, with `mutants.py`, that each fix taken back out is caught, on every pull
  request. It replaces the generated model under `formal/specular/multiprovider/spec/`. The runs the chain's specs
  record are checked against it, and must take its actions.
- **A race the lifecycle model finds can be replayed on the real runtime** (#1049, test-only). A choreography holds
  several lifecycle probe points at once and lets them go in a scripted order, so a schedule that needs two or three
  steps in one order reproduces in a single run, SDK threads included. `formal/lifecycle/choreography.py` writes the
  script from a TLC behaviour and refuses, by name, an action it cannot script. The counterexample of the model with
  its swap gate removed is committed as a regression: it fails on the code with the same bug planted, naming
  `NotReadyDuringSwap`, and `codemutants.py` requires that.
- **The registry model's replay drives a reused API and a registry retry that times out** (#1178).
  The generated behaviours now turn on the `reuse` and `retryTimeout` branches of `formal/registry`, and
  `RegistryReplaySpec` drives them through the real code. Three targeted behaviours and three code mutants keep the
  guards behind them: the API's shutdown forgetting what its slots held, a late scope close leaving a torn-down API
  alone, and a retry that timed out releasing the failed provider it replaced. The SDK's late shutdown of a replaced
  provider stays outside the replay (`formal/registry/README.md` says why). It found a defect of #1194, never released:
  an async or registry build of a provider that had initialized before, and hangs when it is initialized again, was
  never failed at `initTimeout`.
- **Development docs for choreographies, model coverage and where code runs off a fiber** (#1050, docs and tests
  only). `docs/development.md` explains how to turn a TLC behaviour into a choreography, how to write one by hand
  (`ChoreographyByHandSpec`, included from a compiled test), and why the repository does not use a deterministic
  runtime. The formal READMEs say what the coverage check fails on, what it only reports, the allowed exceptions with
  their reasons, and where the nightly report is. `docs/design/lifecycle.md` maps where the library and the SDK (at
  1.23.0) run code outside a ZIO fiber, and which probe point reaches each place. The choreography runner's
  `InitReturns` now waits until the SDK has entered the provider's `initialize()` before releasing it, so a release can
  no longer be lost to the SDK's pool.
- **The evaluation path has its own TLA+ models** (#1179, test-only). `formal/evaluation` checks one instance's
  evaluations with transactions, forked fibers, `NestedPolicy`, hook stages and the hooks and contexts they are given,
  and the timed provider call with its abandoned-call count. `mutants.py` puts each fixed evaluation bug back and
  requires a property to fail. The `Formal model` workflow runs them on every pull request. `EvaluationTrace.tla` and
  `TimedCallTrace.tla` check the runs `EvaluationBranchesSpec` and `EvaluationInterruptionSpec` record, which must take
  every action of both models but two no run can force; the scenarios of the archived evaluation run are now those
  specs.
- **The lifecycle model takes the branches the fixes from its last bug hunt live in** (#1103, test-only).
  `formal/lifecycle/Lifecycle.tla` gains, behind a new constant `Branches`, the orphan watcher's bounded wait elapsing
  with the SDK's shutdown still queued, a rollback whose own wait times out, a hung `shutdown()` that keeps running
  until it returns late, a sibling instance's queued shutdown of a provider this instance swaps to, the API owner's
  retirement of a non-owner, during its synchronous build too. A new invariant, `BoundNotShuttingDown`, says a live
  instance's bound provider has no `shutdown()` still running. `Branches.cfg` and `Siblings.cfg` check every invariant
  with the branches on, on every pull request; `witness.py` requires each branch reachable, and `mutants.py` puts each
  fix's guard back out and requires its invariant to fail. The existing cfgs set `Branches = {}`; `Shutdowns.cfg`
  shrinks, since a swap back to a provider whose `shutdown()` hung is now refused as the code refuses it. The trace
  check turns every branch on: a new recorded suite, `LifecycleBranchesSpec`, runs each branch through the code, its
  runs of two instances on one API are checked as the instance under test sees them, and a `setProvider` a run saw
  refused is checked against the guard that refuses it. New reject fixtures show each new guard's run.
- **A test for a rollback refused because the previous provider's shutdown is queued** (#1207, test-only). No test
  failed when a rollback stopped refusing such a provider, which the SDK then closes while it serves.
  `RollbackRefusedSpec` forces both orders: a provider the library wraps, owed the SDK's shutdown, and a provider the
  user registered, which another swap is moving off.
- **The registry model takes the branches the fixes from its last bug hunt live in** (#1113, test-only).
  `formal/registry/Registry.tla` gains, behind a new constant `Branches`, the SDK running the shutdown of a replaced
  provider later than the swap or build that replaced it, an API built on again after its owner tore it down, with the
  late close of an instance of the earlier one, and a registry retry with another provider that times out. The owner's
  close is two steps, so a build that lands between them is refused as the code refuses it. New properties say that no
  slot holds a provider the SDK has still to shut down, that no build, swap or rollback binds one, and that a late
  close leaves the reused API alone. `mutants.py` puts each fix's guard back out and requires a property to fail.
  `Registry.cfg` checks all three branches on every pull request. A new recorded suite, `RegistryBranchesSpec`, runs
  them through the code.

### Changed

- **ZIO 2.1.28** (from 2.1.27).
- **`zio-openfeature-extras` no longer depends on zio-cache** (#1222). `CachingProvider` has a small cache of its own,
  and no public signature changes. An application that uses zio-cache and got it only through this module has to declare
  it. **Behaviour change:** an `OutOfMemoryError` from a provider inside `CachingProvider` now reaches a caller that uses
  the Java SDK directly, instead of ending the JVM; through `FeatureFlags` it stays fatal.

### Fixed

- **A provider a build replaced is no longer installed elsewhere before the SDK has shut it down** (#1150). A build
  that binds a slot already serving a provider makes the SDK shut that provider down once the new one has
  initialized. Another domain's build of it, or a swap to it, in that window now waits for that shutdown, or is
  refused, as it already was for a provider a swap replaced (#1096).
- **A failed swap's rollback no longer serves a provider a sibling's swap had just moved off, only to see it closed**
  (#1108). When two instances shared a provider and one swapped off it, the SDK decided that provider's shutdown
  late, on its own thread. If the other instance's swap then failed and rolled back to the provider, the late
  shutdown closed it while it served. Such a rollback is now refused for three seconds after the sibling's swap,
  while no slot holds the provider: the instance stays on the failed provider with status `Error`.
- **An owner that was shut down no longer tears its reused API down again when its scope closes** (#1106). The scope
  close repeated the teardown, so a layer built on the API after the shutdown, as the docs advise, went `NotReady` for
  good, and a provider bound on it directly was shut down. An owner now tears its API down once, by its shutdown or its
  scope close, whichever comes first.
- **A duration longer than `Duration.Infinity` (about 292 years) now means the same as `Duration.Infinity`** (#1224),
  in core, the circuit breaker, OFREP and Optimizely. Such a value, written to mean "never", used to fail with
  `ArithmeticException: long overflow` where it was used: `booleanOrDefault` could serve the default for a huge
  `evaluationTimeout`, and a huge OFREP `requestTimeout` could leave requests waiting. A config still reads back what
  it was given.
- **A `CircuitBreakerProvider` announces a circuit that a state poll opens or closes** (#1233). It sends
  `PROVIDER_STALE` when a poll opens the circuit, also for a polled `ERROR` or `FATAL`, and `PROVIDER_READY` when a poll
  closes it; before, the status could stay `Ready` over a circuit that rejected every read, or stay `Stale` or `Error`
  after it had closed. The poll at the end of `initialize()` announces nothing over a chain, whose own status the client
  gets. The provider's next event with the status a poll has just announced is not passed on. A poll's
  answer that is older than an event or an `initialize()` is dropped. One poll runs at a time, so
  `stateCheckInterval = Duration.Zero` no longer polls on a call made while another call's poll runs, and a circuit that
  failures opened is not polled.
- **A provider's `getState()` that hangs no longer holds up a read through `CircuitBreakerProvider`** (#1235). With a
  finite `evaluationTimeout` the state poll runs on another thread, and the call that polls waits for it no longer than
  that; the other calls do not wait. An answer that comes later still counts. `initialize()` waits no longer for its own
  poll either. `getState()` therefore no longer sees the caller's thread-locals, as an evaluation does not. With
  `Duration.Infinity` the caller's thread still polls, without a limit.
- **Joining another request's fiber no longer takes over its transaction or scoped context** (#1159). A fiber that
  joined a fiber forked in another request's transaction or `withContext` block was then evaluated with that request's
  targeting and overrides, recorded its reads there, or stayed in a transaction that nothing ended. With a registry
  client, joining a forked child after its `withContext` block had ended did the same. **Behaviour change:** `join` and
  `inheritAll` no longer move a fiber into the joined fiber's transaction or context.
- **A `CircuitBreakerProvider` no longer reports Ready while its circuit is open** (#1142). The breaker decided what
  to emit in one step and handed the emission to its ordered lane in another, so under a concurrent call or delegate
  event an emission decided earlier could reach the lane later: a READY decided on a closed circuit could land after
  the STALE or ERROR that opened it. Each emitting transition now decides and enqueues under one lock.
- **A `CircuitBreakerProvider` starts afresh on `initialize()`, and says which status it came up with** (#1229,
  #1234). A circuit that a failed `initialize()`, an `ERROR` or `STALE` event, a state poll or failed evaluations had
  opened stayed open after a successful `initialize()`, so a provider that was `Ready` rejected every read. It now
  closes, unless the provider has reported a problem since the call began or reads unhealthy afterwards, and then the
  status says so: it was `Ready` over an open circuit. An asynchronous build or a `setProvider` to such a breaker now
  starts `Error` or `Fatal` after the provider's `ERROR` event and `Stale` after a state poll; a registry's `getClient`
  fails after an `ERROR` event; and a synchronous build of a chain with a member whose provider sent `ERROR` while it
  started now fails.
- **Installing a shut-down `CachingProvider` or `CircuitBreakerProvider` again now fails with `FatalError`** (#1141).
  Such a wrapper's event lane and emitter were already closed, so it served without its delegate's events, initialized
  the delegate again and never shut it down again. `initialize()` after `shutdown()` now refuses, the instance keeps
  the provider it had, and the delegate is free for a new wrapper. A registry retry after the init watchdog shut such
  a wrapper down fails with `FatalError` too.
- **A second `shutdown()` of a `CachingProvider` or `CircuitBreakerProvider` waits for the first** (#1215). It returned
  at once while the first was still shutting the wrapped provider down, so a scope that closed while the SDK shut a
  `scoped` wrapper down went on to close what the provider still used. It now returns only once the first has ended, so
  such a scope close can take longer, up to the finalizer's 10 seconds. A call from inside the wrapped provider's own
  `shutdown()` still returns at once.
- **A swap's or build's reconcile no longer applies a slot state that a bridge event has since replaced** (#1139).
  The reconcile read the SDK's state for the slot in one effect and applied it in a later lifecycle step, so a bridge
  event applied in between was overwritten: a READY left the instance `Error`, or an ERROR left it `Ready`, until
  the provider reported again. The binding and the slot are now read inside the step that applies them.
- **An owner no longer tears down a layer built on a reused API after another owner shut that API down** (#1147). With
  two owners on one `OpenFeatureAPI`, the first one's shutdown retired the second, whose later shutdown or scope close
  shut the API down again under whatever had been built on it since. The API is now torn down once for all the owners
  on it at the time; each still shuts down what its own timed-out swaps replaced. A build that had registered on the
  API but not yet bound its provider when the API was torn down now fails with the `IllegalStateException` a build
  during the teardown gets, instead of binding on the reused API and returning a `NotReady` instance. An owner's build
  that failed or was refused before it bound anything no longer tears the API down when its scope closes either.
- **A FATAL from a provider that is no longer installed no longer makes the installed one Fatal** (#1137). The
  event bridge checked an event's provider when its handler started, but applied a fatal error as sent once the
  status step ran, so a FATAL a swap or a failed swap's rollback overtook in between made the new provider Fatal for
  good. The provider is now checked again inside the step, against the name the status step reads.
- **A `fromAcquireAsync` stack switched in after the fallback reported STALE, ERROR or FATAL no longer keeps the
  fallback's state** (#1134). The switch only renamed the instance and flipped the wrapper's delegate, so the status
  and the SDK's slot kept what the fallback last reported, and a fatal one failed every evaluation the healthy stack
  could have answered. The switch now has the wrapper's event lane emit the stack's state after everything the
  fallback reported, waits (at most 3 s) for the SDK to apply it, and sets the status from the slot as a swap does. A
  switch from a fallback that reported nothing emits nothing new, and the switch waits, within the
  same bound, for the SDK to apply what the fallback reported just before it: neither a READY that was still on its way
  nor a fatal ERROR handled late leaves the stack `Fatal`.
- **An ERROR the previous provider reported before a failed swap's rollback no longer reaches it after the rollback's
  re-initialization** (#1140). The rollback registers the previous provider again, and the event, still on the way
  to the SDK, was written into the new registration after its re-initialization set READY, so the provider stayed
  `Error`. A READY, STALE or ERROR reported under a registration a later binding replaced is now dropped; a
  configuration change is still delivered.
- **A provider that a build replaced with one already running is not shut down once it serves again** (#1178). Such a
  build starts no `initialize()`, so the library counted the OpenFeature SDK's shutdown of the replaced provider as done
  while the SDK had only queued it. A build or a swap that installed the replaced provider in that gap had it shut down
  while it served. It now waits for that shutdown, as it does after any other replacement.
- **A provider's status from before a failed swap no longer changes it after the rollback** (#1205). An ERROR, FATAL or
  STALE the previous provider had reported, but its emitter had not yet delivered, was applied after the rollback had
  initialized it again. A status now counts only if no later `initialize()` had started when it was reported, so the
  registry's retry of a failed `initialize()` drops an earlier one too. A provider whose event channel something else
  has taken now fails its `initialize()`.
- **An event a provider reported in an earlier cycle, or as the fallback `fromAcquireAsync` switched away from, no
  longer lands on the current registration** (#1138, #1135). The provider's emitter runs the library's event callback
  late, and the callback read the lane, the attempt and the last error message when it ran, so an ERROR from before a
  swap back, or from the fallback before the switch to the stack, reached the new registration and left the provider
  `Error`. The callback is now bound to the cycle and the delegate it was attached for, checked and enqueued under the
  wrapper's lock, and a new cycle attaches a fresh one even when the last cycle's shutdown still runs. An event an
  earlier cycle's lane still holds when the next `initialize()` enters is dropped rather than emitted.
- **A `multiProvider` chain's events reach its owner in the order the chain made them, and none after the chain is over**
  (#1193). Each event was handed to a thread pool, so two status changes made close together could arrive swapped and
  leave the slot on the older one, and one still on its way could reach the owner after the chain was shut down or
  initialized again. A chain now sends its events one at a time, and `shutdown()` and `initialize()` wait up to
  3 seconds for the one on its way. A queued configuration change is still delivered when a failed `setProvider` rolls
  back to the chain (`docs/providers.md`).
- **A provider event that arrives between a registration's binding and the SDK's init task no longer costs that
  registration its `initialize()`** (#1136). The SDK calls `initialize()` only if the new registration is still
  `NOT_READY` when its task runs, so a READY the provider reported from its own thread in that window made the SDK
  skip the call. The swap, rollback or build then waited out its init timeout, and every later install of that
  provider was refused as still initializing. The library's wrapper now holds its provider's events from the binding
  until that `initialize()` has entered, then delivers them in order. Events held for a call a shutdown cancelled are
  dropped, since that registration never serves. A provider registered outside the library is not covered.
- **The `fromAcquireAsync` Teardown scaladoc no longer calls each attempt's `Scope` a child of the layer's** (#1128,
  docs only). Each attempt's `Scope` is its own: a layer release does not close it while an abandoned `acquire` or
  `verify` is still running, as the scaladoc's next paragraph and `docs/providers.md` already said.
- **A `fromAcquireAsync` layer release no longer closes `acquire`'s `Scope` while the provider's `shutdown()` still
  runs past the OpenFeature SDK's 3 s wait** (#1130). On an owning instance the SDK's `api.shutdown()` stops waiting
  for a provider's `shutdown()` after 3 s, and the release then closed the provider's resources under it; the same
  held for the first fallback on a release before the swap. The release now waits for a `shutdown()` still running,
  up to 15 s. A `multiProvider` chain whose caller is interrupted, as the SDK's wait does, also still waits for its
  members' `shutdown()`, so that wait covers the composed stack (`docs/providers.md`).
- **A timeout or layer release that lands while `fromAcquireAsync` releases a rejected or failed candidate waits for
  that release** (#1129). The attempt's own fiber shut a candidate `verify` rejected down and closed its scope, or
  closed a failed `acquire`'s scope, inside the timed call, so a timeout firing during a slow `shutdown()` or close
  started the next attempt, ran `onConstructionError` with the timeout instead of `verify`'s error, or let the
  layer's release return, while that release still ran. The attempt's caller now does the release, before the next
  attempt, the outcome or the layer's release, and the attempt fails with `verify`'s or `acquire`'s own error
  (`docs/providers.md`).
- **A `LinkageError` or `StackOverflowError` from a provider's `getState()` no longer reaches the application** (#1236).
  `CircuitBreakerProvider` threw it from flag reads, once per `stateCheckInterval`; it now opens the circuit, as an
  exception does. A synchronous build whose `getState()` overflows its stack now fails with that error instead of
  exiting the JVM, and a switch to such a provider goes through.
- **A `fromAcquireAsync` layer now initializes the acquired provider and the fresh fallback for its domain** (#1206).
  The library initialized the composed stack with `initialize(context)`, so a domain-scoped provider set itself up as
  if for the default client. It now calls `initialize(context, domain)`, with `null` without a domain, as the SDK
  does. **Behaviour change:** a provider that overrides only the two-argument `initialize` is now initialized when
  `compose` returns it bare; an error it throws there ends in `Failed` with the fallback serving, where the state was
  `Live`.
- **A transaction keeps one value per flag and kind of read** (#1156, #1157). Two fibers that read a key at the same
  time could each be served their own provider answer, and a read of a key as another type replaced the value already
  cached for it, so a later read could get a different one. The first value recorded now wins: the other read is served
  it with reason `Cached`, and each kind of read (`Boolean`, `String`, numbers, `Object`) keeps its own. A read whose
  type cannot use the value held for its kind, such as an `Int` read of `2.5`, asks the provider every time.
  `TransactionResult` still holds one entry per key, now the first answer without an error code, so after a `Boolean`
  and then a `String` read it shows the `Boolean`, and a later error-coded answer to another type is not shown. With
  `cacheEvaluations = false` nothing changes (`docs/transactions.md`).
- **A `fromAcquireAsync` layer whose build is interrupted, or fails, before the switch is bound shuts the first
  fallback down** (#1127). Nothing owned the first fallback between `fallback` returning it and the switch being bound
  in the API, so an interrupt there, or a build refused while the API's owner tore it down, left its `shutdown()` uncalled.
  Once the switch is bound nothing changes: the API's shutdown, or its owner, still stops it.
- **A `multiProvider` chain no longer leaves up a member that comes up after the chain was shut down** (#1190). With
  more members than processors, one still waiting for a thread was initialized after its own `shutdown()`; it is now
  refused, and the chain's `initialize()` fails. A member that was initializing at the shutdown and came up all the same
  was out of reach of every later `shutdown()`; the next one now shuts it down. A failed `initialize()` also no longer
  shuts down the members of one that started after it (`docs/providers.md`).
- **A second `shutdown()` of a `multiProvider` chain waits for its members** (#1191). It returned at once while an
  earlier call, or the cleanup of a failed start, was still shutting them down. `fromAcquireAsync` could then close the
  `Scope` holding a member's resources under a member still using them, when `initTimeout` passed or the layer was
  released meanwhile. Every call now returns once no member is still shutting down, and an interrupt of a waiting call
  reaches the members it waits for. A build or acquire whose chain is slow to shut down therefore reports its failure
  later, bounded as any provider's shutdown is (`docs/providers.md`).
- **Callers that share a `CachingProvider` call no longer remove each other's entries, and an interrupt no longer
  spoils the cache** (#1212, #1213, #1216, #1217). A caller sharing a `DEFAULT` answer or a failure dropped the next
  caller's running lookup, which caused extra provider calls. An interrupted caller could leave a `DEFAULT` or error
  answer cached, got a raw `InterruptedException`, lost its interrupt flag, or, on a `scoped` wrapper, stayed blocked.
  Now only the caller that made a call drops its entry, the provider's answer reaches its caller with the flag still
  set, and an interrupted waiter gets an `OpenFeatureError` at once. **Behaviour changes:** a shared `DEFAULT` answer
  has reason `DEFAULT` instead of `CACHED`, and a caller no longer shares an error-code answer but evaluates once
  itself.
- **A shutdown or retirement during `fromAcquireAsync` construction is no longer reported as a `setProvider`
  replacement** (#1126). When the instance was shut down, or retired by its API's owner, before the switch, the
  state became `Failed` and `onConstructionError` ran with "provider replaced by setProvider", a call nobody made.
  The cause is now `ProviderSwapFailed(ProviderNotReady(NotReady))`, which a callback can match to skip its own
  shutdown. A user `setProvider` that wins the switch is reported as before (`docs/providers.md`).
- **A provider swapped back in inside a new chain or wrapper is no longer closed by its previous `shutdown()`**
  (#1192). Only the object passed in was checked, so a new `multiProvider` or `CachingProvider` around a provider whose
  earlier `shutdown()` was still running or still owed was installed and then closed under it, with the status `Ready`.
  Swaps and builds now look inside the library's own wrappers: they wait up to 3 s (`fromAcquireAsync` up to
  `initTimeout`), then fail with a retryable error. A wrapper you wrote stays opaque (`docs/providers.md`).
- **A status a member reported before a `multiProvider` chain was initialized again no longer changes the chain's new
  status** (#1195). An `ERROR`, `FATAL` or `STALE` still on its way when a failed `setProvider` rolled back to the
  chain, or a registry retried it, was applied to the healthy chain and stayed until that member reported again; after a
  `FATAL` every evaluation failed until the next `setProvider`. A late configuration change is still forwarded, unless
  the chain was shut down in between (`docs/providers.md`).
- **An answer a provider gives while `CachingProvider` shuts it down is no longer served afterwards** (#1214). The
  cache was cleared before the provider's `shutdown()`; it is now cleared after it has returned or thrown, so entries
  from before the shutdown are still served while it runs. An interrupted thread no longer keeps `shutdown()` from the
  provider.
- **A very long finite `ttl` no longer makes every `CachingProvider` evaluation fail** (#1218). A `ttl` such as
  `Long.MaxValue.seconds` threw `long overflow` and left callers sharing the lookup unanswered. A `ttl` longer than
  `Duration.Infinity` now counts as `Duration.Infinity`.
- **A provider whose `shutdown()` never returns no longer keeps the other members of a `multiProvider` chain from
  shutting down** (#1125). The chain shut its members down one after another on the caller's thread, so a hung real
  provider kept `fromAcquireAsync`'s fresh fallback, the next member of the default compose, from ever being shut
  down. Members now shut down at the same time; the chain's `shutdown()` still returns once all of them have, and an
  interrupt of the caller reaches the ones still running (`docs/providers.md`).
- **A `multiProvider` chain no longer loses the `Error` a member's `shutdown()` ends with, nor lets it replace the
  reason the chain did not start** (#1185). A `LinkageError`, a `VirtualMachineError` or an `InterruptedException` on a
  member's own thread was lost, so the chain's `shutdown()` returned normally and a member listed twice missed its
  second call. Any other `Error` replaced the start failure when the SDK shut a failed chain down. The chain's
  `shutdown()` now fails with every member failure: an exception as it is, anything else as the cause of a
  `RuntimeException`. That includes an `OutOfMemoryError`, which in a chain of one member exited the JVM and is now
  reported like the rest (`docs/providers.md`).
- **A `multiProvider` chain whose `initialize()` ends with an `Error` now shuts its members down** (#1186). The SDK
  cleans up only after an exception, so a `NoClassDefFoundError` from a member's `getMetadata`, a pool that could not
  start a thread or a failure while attaching left the members without a `shutdown()`. Every failed initialization now
  shuts them down once, a member whose name cannot be read no longer stops the shutdown part way, and a member whose
  thread cannot be started is shut down on the caller's thread (`docs/providers.md`).
- **A `fromAcquireAsync` layer release no longer closes the fresh fallback's `Scope` before the fallback is shut down**
  (#1124). The fresh fallback the composed stack holds was made in the layer's `Scope` after everything else, so its
  resources closed first at release, while the stack still served from them and before its `shutdown()`. It now gets
  a `Scope` of its own, as `acquire`'s provider does, closed after the stack holding it is shut down: right away for a
  stack that does not make it into service, at layer release for the one that does, whether or not the instance
  owns its API (`docs/providers.md`).
- **A registry no longer initializes a `multiProvider` chain again after a member failed with `PROVIDER_FATAL`**
  (#1199). The member's failure reached the SDK inside an `ExecutionException`, so the chain was `Error` rather than
  `Fatal`, and every `getClient` ran the member's `initialize()` again. **Behaviour change:** a chain that fails to start
  throws the member's own exception (the first fatal one, or else the first failure, with the others suppressed), so
  code that calls `initialize()` itself or reads `onConstructionError` no longer sees an `ExecutionException`. A
  registry no longer retries a chain with a fatal member, and an async build of one is `Fatal` instead of `Error`.
- **A `multiProvider` chain shut down while it initializes no longer ends `Ready`** (#1189). Its `initialize()` carried
  on and reported `Ready` over members that were shut down, so a build retried after its `initTimeout` could serve that
  chain. A member it attached to after the shutdown kept its event channel taken, so a build on that member alone was
  refused, and a new chain over it got none of its events. The overtaken `initialize()` now fails, and every channel is
  released. The SDK logs that failure as an error, as for any provider (`docs/providers.md`).
- **A build on a provider whose evicted registration is still attached is refused instead of starting a second
  `initialize()`** (#1123). The refusal of a build on a provider still initializing that no slot holds exempted a
  provider the SDK still held attached, as if a slot the library cannot see held it. The SDK's queued `shutDownOld`
  can detach it between that check and the SDK's own, which then attached it and ran a second `initialize()`
  alongside the first, shutting it down twice later. The registry's corpus replay failed intermittently on this. The
  build is now refused whatever the attachment says (`docs/providers.md`).
- **A domain's failed retry with another provider no longer shuts down the provider another domain still holds**
  (#1111). Domains without a provider of their own share the default one, and a failed build leaves it in each slot
  for that domain's retry. When one domain then retried with another provider that failed too, the release of the
  provider it replaced shut the shared one down, and a provider that cannot restart (the Optimizely provider) then
  failed every later `getClient` of the other domain. The release now leaves a provider any slot still holds, as the
  SDK does when the replacing provider succeeds (`docs/providers.md`).
- **A multi-provider chain that has never initialized is handled like any other provider when its event channel is
  taken** (#1184). Such a chain has no metadata, so the SDK failed with a `NullPointerException` while wording its
  "already attached" refusal. A chain whose first build failed can now be built again, a nested chain whose channel is
  taken no longer fails the outer one, and a failed swap rolls back to a chain registered with the API directly. A
  build on a chain attached elsewhere, or an `extras` wrapper over one, is refused with an `IllegalStateException`.
- **A provider the init watchdog shut down is initialized again by the registry's next `getClient` instead of served
  `Ready`** (#1110). When a domain's provider outlasted `initTimeout`, the watchdog shut it down while its
  `initialize()` still ran; that call then returned normally, the SDK recorded the registration `READY`, and the next
  `getClient` skipped the retry and handed out a `Ready` client on the shut-down provider. The retry now resets that
  registration and initializes the provider again, and fails while the earlier `initialize()` or the watchdog's
  `shutdown()` is still running (`docs/providers.md`).
- **A hook that dies in `error` or `finallyAfter` no longer stops the other hooks or changes the evaluation** (#1162,
  #1164). Behaviour change: such a defect used to end the evaluation. The hooks after it never ran that stage, the typed
  tier lost the evaluation's own failure, and the total tier served the default with code `GENERAL`, also for an
  evaluation that had succeeded. Every hook now runs both stages, the caller and `finallyAfter` get the evaluation's own
  outcome, and the defect is logged at a bounded rate, also under `FallbackLogging.Off`, as spec §4.4.3 and §4.4.4 ask.
  `before` and `after` are unchanged (`docs/hooks.md`).
- **A timed-out registry retry waiting behind another no longer initializes its provider after the registry closed**
  (#1109). A `getClient` retry of a failed provider keeps its `initialize()` running past `initTimeout`, and a second
  one waits behind it in the SDK. Closing the registry shut the provider down, and the waiting retry then initialized
  it again, leaving it running with no owner. The provider's wrapper now counts the shutdowns it receives, the SDK's
  and the library's, and refuses an `initialize()` a retry decided before one of them; a retry that starts while the
  registry closes fails at once (`docs/providers.md`).
- **A non-owning instance retired while its build is still initializing is no longer handed out `Ready`** (#1100).
  When the API's owner shuts down or closes its scope, it retires every other instance on the API. A sibling whose
  sync build was still waiting on its provider's `initialize()` then had its initial status seeded over the retirement,
  and reported `Ready` on an API the owner was about to tear down. It now keeps the `NotReady` of a shut-down instance,
  as a sibling retired after its build does (`docs/providers.md`).
- **A `FlagType` that throws during an evaluation fails it with `TypeMismatch`, and `error` hooks run** (#1169).
  Behaviour change: a `decode` or `encode` that threw, such as a `require` behind `FlagType.mapped`, used to kill the
  typed tier's fiber, and the total tier served the default with code `GENERAL`. The typed tier now fails with
  `TypeMismatch` (`OverrideTypeMismatch` for a transaction override), and the total tier serves `TYPE_MISMATCH`.
  Any other defect in an evaluation still ends it as before, but now runs the `error` stage and hands `finallyAfter` the
  details, so the metrics and logging hooks report it. In a transaction, a value whose `encode` throws is returned
  instead of lost, and is not served from the cache.
- **A failed swap's rollback no longer gets its provider shut down by a registry retry** (#1088). A
  `FeatureFlagRegistry` retry of a domain whose build failed, with another provider, replaces the failed provider in
  that domain's slot, and the SDK queues that provider's shutdown until the new one initializes. When the default client
  was swapping off the same provider and the swap failed, its rollback bound the provider again, and the queued shutdown
  then closed it while the default client served it. A build that replaces a provider in its slot, such a retry
  included, now claims that provider as a swap does. Two overlaps are refused before anything changes, with the
  retryable `ProviderInitializationFailed` (`ShutdownQueued` cause): such a build while another slot's swap is moving
  off that provider, and, while the build's provider initializes, a swap off the provider it replaced or to it when no
  slot holds it. The registry model (`formal/registry`) gains the claim and an invariant, `SwapOffNotQueued`, and
  `Builds.cfg` now allows one swap, so TLC reaches the overlap.
- **A failed swap's rollback no longer reinstalls a provider whose `shutdown()` is still running** (#1102). When the
  async build's init watchdog had shut the provider down and that call hung, a swap that failed rolled back to it,
  initialized it again alongside the running `shutdown()`, and reported `Ready` on a provider that call then closed.
  The rollback now waits up to three seconds for the call, as swaps and builds do, and if it still runs leaves the
  failed provider installed with status `Error` until a later `setProvider` succeeds.
- **An evaluation that overlaps a change of both hook levels no longer runs a combination that was never registered**
  (#1160). The ZIO API and client hooks were read one after the other, so a change of the API level and then of the
  client level could give the old API hooks with the new client hooks: a hook registered throughout was skipped, or a
  moved one ran twice. Both levels are now read together, once per evaluation (`docs/hooks.md`).
- **An evaluation or a `track` call that overlaps a change of both context levels no longer merges a global and a client
  context that were never set together** (#1161). The two were read one after the other, so `setGlobalContext` followed
  by `setClientContext` could give the old global context with the new client context. Both are now read together
  (`docs/context.md`).
- **Vendored upstream's new `@spec-4.3.10` gherkin scenario** into both conformance runners, ahead of the spec tag that
  will carry it: context a `before` hook returns is visible to the `after`, `error` and `finally` hooks. The library
  already did this; the runners gain the scenario's two steps (#1056).
- **A transaction no longer records, or serves later, an answer that a failed `after` hook replaced** (#1163). When
  an `after` hook died, the caller got its default, but the transaction kept the provider's answer with no error code
  and served it to the next read. The entry is now the default with code `GENERAL` and the next read asks the provider,
  unless another read in the block was served that answer: then it stays.
- **A build on an API whose owner is tearing it down is refused instead of left serving** (#1101). An owner retires
  the other instances on its API, then waits for its own lock before it shuts the API down. A build that registered in
  between was never retired: it bound, reported `Ready`, and on the global API went on to answer with the next owner's
  provider. Such a build now fails with an `IllegalStateException` before it binds anything; build again once the
  owner's shutdown has returned.
- **A `multiProvider` chain takes into account what a started member reports while another one still initializes**
  (#1194). Such a report was lost, and the chain came up `Ready` over a member in `ERROR`, `FATAL` or `STALE`. **A sync
  build of a chain can therefore fail where it used to start**: it does when a member is in `ERROR` or `FATAL` once the
  last one has started, with that member's message, as a single provider's build does. Use `fromProviderAsync` to start
  anyway: the status is `Error` and recovers with the member. A registry's `getClient` fails in the same way, and the
  next one initializes the chain again. So does the start of a `fromAcquireAsync` layer whose fallback is such a chain:
  give it a fallback that cannot fail. A configuration change reported during the start is
  delivered too, and the async build's `initTimeout` no longer stops a provider that has initialized and then reported
  an error (`docs/providers.md`).
- **A provider shut down before its queued `initialize()` started is no longer initialized afterwards.** A swap that
  timed out while the SDK still held its provider's `initialize()` unstarted left that call queued. When the swap after
  it failed, or succeeded, the provider was shut down first, by the library or by the SDK, and the queued call then
  initialized it with nothing left to shut it down again. A shutdown now cancels such a call, which fails without
  reaching the provider (#1055).
- **A provider whose orphan settle has just shut it down can be installed again at once.** A swap that timed out left
  the provider it replaced waiting on the incoming one's `initialize()`. Once that call ended and the provider was shut
  down, a `setProvider` with it that landed in the last step of that settle was refused with "cannot be installed
  again until ... finishes initializing", though nothing was left to wait for. The settle now drops its record before
  it stops being waitable (#1057).
- **A provider call that starts while its caller is being interrupted is counted against `maxAbandonedCalls`.** The
  caller gave up in two steps, and a call that started between them ran uncounted, so one more hung call than the cap
  allows could run. The caller now gives up in one step (#1165).
- **A failed swap no longer leaves its provider running when a sibling's failed build on it was garbage-collected
  first.** When a swap and another client's build shared one `initialize()` that threw, the build left the shutdown to
  the swap, and the swap decided by the instances it could still see. Once the build's instance had been collected, the
  swap saw no other slot holding the provider and shut nothing down. It now decides by the slots.
- **A status from before a `CachingProvider` or `CircuitBreakerProvider` was initialized again no longer changes its
  status** (#1223). An `ERROR` the wrapped provider reported before a failed swap, delivered after the rollback, left
  the wrapper `Error` or `Fatal` although it was serving, and opened the circuit. Such a `READY`, `STALE` or `ERROR` is
  now dropped. A configuration change is still passed on, and initializing a `CachingProvider` again clears its cache
  if the wrapped provider can send events.
- **Two extras wrappers over a multi-provider chain no longer drop every event the chain emits.** In a stack such as
  `CircuitBreakerProvider(CachingProvider(FeatureFlags.multiProvider(...)))`, the outer wrapper read the inner one's
  missing name as `"CachingProvider(null)"` before the chain had initialized, and the library settled that as the
  provider's name. Every READY, ERROR, STALE and configuration change from the chain then went out under its real
  name and was dropped as another provider's, so the status never followed it. A wrapper now has no name while the
  provider it wraps has none, at any depth. Introduced in 2.2.1 (#984).
- **A `CircuitBreakerProvider` no longer counts an interrupted caller as a failure of its provider** (#1221). Five
  cancelled calls in a row opened the circuit for every caller, and the interrupted caller lost its interrupt flag. An
  interrupted call now leaves the failure count and the circuit as they are, and a probe it cuts short frees its slot.
  With a finite `evaluationTimeout` the caller gets a `GeneralError` (`Evaluation was interrupted`, a new message) at
  once, also through `scoped`, and an already interrupted caller no longer reaches the provider. With
  `Duration.Infinity` a failure on an interrupted thread is not counted, and an `OutOfMemoryError` from the provider
  now reaches a caller that uses the SDK directly instead of ending the JVM.
- **The metrics hooks report one evaluation once** (#1168). When a hook registered before `FeatureHook.metrics` or
  `metricsDetailed` died in `after`, one evaluation was reported as a success and then as a failure. A success was also
  reported for an evaluation interrupted in another hook's `after`, and a success callback that threw was called again
  with a failure. A success is now reported from `finallyAfter`, so a hook that wraps one of these must forward that
  stage too, with the resolution.
- **A provider's `StackOverflowError` from `initialize()` fails the build instead of killing it.** An overflow that
  came after the build had started waiting on `initialize()` reached the build's fiber as a fatal error, and the build
  died with a defect rather than failing with a `GeneralError`. `DeferredProvider` also no longer replaces its
  delegate's initialization error with a failure of the `shutdown()` that cleans the delegate up: it rethrows the
  initialization error, with the shutdown failure attached as suppressed (#985).
- **A hook whose `supportedFlagTypes` changes during an evaluation no longer runs `before` without `finallyAfter`, or
  the reverse** (#1167). The set was asked again at every stage; each hook is now asked once per evaluation, before its
  first stage. A `supportedFlagTypes` that throws now counts as a defect in that hook's `before`: the hooks ahead of it
  run `before`, and the others get `error` and `finallyAfter`. Registered directly it used to stop every stage of every
  hook. Inside a composite it stopped every stage of that composite's hooks, and the hooks ahead of the composite ran
  `before` but not their later stages.
- **A provider whose last registration ended without a successful replacement can be bound again.** Building a new
  instance on the provider a closed instance used, swapping back to a provider whose registry build was replaced by
  another failure, or binding one a user's own binding replaced all failed with `IllegalStateException: Provider ...
  is already attached.`: the SDK resets a provider's attachment only when its replacement initializes, and the
  library reuses one wrapper per provider. The library now resets that stale attachment as it binds its wrapper, under
  the API's lock and only for that refusal, as a rollback already did. It still refuses a provider whose shutdown the
  SDK has queued, behind a swap whose replacement is still initializing, until that call returns. A provider you
  registered with the API yourself keeps the SDK's plain binding, except in a rollback (#1013).
- **A build no longer runs a second `initialize()` of a provider whose earlier one is still running.** When a swap or
  a registry build timed out with the provider's `initialize()` still running, and no slot held the provider any more
  (a later swap failed, or a registry retry with another provider replaced it), building on it again, in another
  domain or another instance, made the SDK start a second `initialize()` alongside the first. The build now fails at
  once with a retryable `ProviderInitializationFailed` ("still initializing"), binding nothing, and a registry's next
  `getClient` builds it once that call has returned. A refused build also no longer shuts the provider down: it was
  never bound, and the registration still initializing it decides (#1017).
- **A chain with a domain-scoped member is no longer bound to a second domain.** `FeatureFlags.multiProvider` hid that
  a member was domain-scoped, so a second domain was accepted and served the first domain's values, with no error. Such
  a chain now serves one domain, and a setup that shares one between domains fails on its second domain: give each
  domain its own chain, with its own instance of that member (#1187).
- **A failed swap no longer gets its previous provider shut down by a sibling that bound the provider meanwhile.**
  When another instance on a shared API built, in its own slot, the provider a swap was still initializing, the
  OpenFeature Java SDK (1.23.0) could make the call in the sibling's task; when it threw, the swap's own task still
  shut down the provider the swap replaced. The swap then rolled back onto a provider that had been shut down,
  reported `Ready`, and shut the failed provider down from under the sibling. Two bindings now share a running
  `initialize()` only when neither replaces a provider of its own slot: a build into another slot (or a registry
  client) of a provider a swap or rollback, timed out or not, is still initializing, and a build into a slot that
  holds another provider of one still initializing anywhere, fail at once with a retryable
  `ProviderInitializationFailed` ("still initializing"), binding nothing and shutting nothing down (#1053).
- **The docs no longer promise a single `shutdown()` for a provider you registered yourself.** When a swap moves one
  slot off such a provider while another domain slot still holds it, and the API then shuts down before the SDK has
  decided about it on its executor, the OpenFeature Java SDK (1.23.0) shuts it down a second time. Make its
  `shutdown()` safe to call twice. Providers the library wraps are unaffected (#1019).
- **A transaction ends when its block returns, also for the fibers forked in it** (#1158). A fiber still running after
  the block, such as a background job started in a request's transaction, was served the transaction's overrides and
  cached values for the rest of its life, so it never saw a flag change for a key the request had read. Its reads went
  into a result already returned, and it could not open a transaction of its own. Such a fiber is now in no transaction.
  A read already under way when the block returns finishes, but is not recorded. **Behaviour change:** a detached fiber
  that relied on the overrides, cached values or the transaction's `context` no longer gets them, for example in a test
  that forks a service in the block and lets the block end. Keep the block open, or set the flag on the provider
  (`docs/transactions.md`).
- **`CachingProvider` no longer keeps the context of every read whose answer it does not cache** (#1222). A `DEFAULT`
  answer, an error code or a failure left the cache key and the evaluation context, user attributes included, reachable
  until more than `maxEntries` entries were kept, so one missing flag read often grew the heap without limit. Removed
  and expired entries now leave nothing behind.
- **A circuit breaker made with `CircuitBreakerProvider.scoped` answers as soon as its delegate does.** Since 2.0.0
  every call through it took the full `evaluationTimeout`, and a hung provider was not bounded. The same held in
  uninterruptible regions, such as a finalizer or the `acquire` of a resource, for flag reads and `awaitReady`, and a
  `fromAcquireAsync` layer built in one never timed out a hung `acquire`. The timeouts now hold there too; an abandoned
  provider call counts against `maxAbandonedCalls` (#1166).
- **A provider a slot serves is no longer shut down by another swap's queued shutdown, nor a provider you registered
  shut down twice.** The SDK queues the shutdown of the provider a swap replaces when the swap binds, keyed by that
  provider's registration. Two instances on one shared API swapping off one provider at once, the first swap then
  failing, left its rollback serving a provider the second swap's shutdown closed; two swaps off a provider you
  registered yourself, one of them timed out, shut it down twice; and a build or swap of a provider another swap was
  replacing, while no slot held it, was shut down once that swap finished. Such a swap or build now fails at once with a
  retryable `ProviderInitializationFailed` (cause `ShutdownQueued`), changing nothing; retry it once the other swap has
  ended. Binding such a provider again with the API yourself is unsupported: the SDK shuts it down if the swap's
  provider then initializes (#1014).
- **A rollback the SDK refuses before it binds no longer leaks the failed provider.** When a failed swap's rollback
  could not register the previous provider again, the SDK kept routing to the failed one while the instance reported
  the previous one, and after one more failed swap nothing ever shut the failed provider down; after a successful swap
  or the close, the previous one leaked instead. The instance now installs the provider its slot routes to, so a later
  swap or the close shuts it down, and shuts the previous provider down itself when it owns the API, or leaves it to
  the API's owner (#1011).
- **A provider whose `initialize()` the SDK has queued but not started counts as initializing.** The SDK binds a
  provider first and runs its `initialize()` later on its executor. When a swap timed out in that window, a later
  failing swap rolled back onto the provider, and a build or a swap back could bind it again, each starting a second
  `initialize()` alongside the first. A call now counts from the binding that hands it to the SDK: the rollback
  leaves the provider to its pending call, and the binding or the swap back is refused as "still initializing" (#1028).
- **The nightly registry replay no longer generates rollbacks the model does not cover** (#1077, test-only). The
  registry model's generator produced failed swaps that roll back to a provider another binding is still
  initializing, where the code skips the rollback, and to one a registry retry's binding replaced, which the SDK's
  queued shutdown then closes. At nightly scale these showed as model/code mismatches. The generator now leaves both
  out, as it already did for builds and swaps, its shape check fails if either comes back, and the replay's rollback
  step refuses to settle another binding's `initialize()`.
- **A provider swapped back in before the SDK has run its queued shutdown of it is refused instead of closed** (#1096).
  When a swap replaced a provider no other slot held, the SDK shuts it down once the new provider's `initialize()`
  returns, on its own thread and after it has marked the slot READY. A `setProvider` of that provider landing in
  between waited up to three seconds and then installed it, and the SDK's late shutdown closed it while the status
  stayed `Ready`. It now fails with `ProviderInitializationFailed` and changes nothing; retry once the shutdown has run.
  The same holds for the provider a failed swap's rollback moves off (#1107): another instance's swap to it, or a build
  on it, is refused until the SDK's queued shutdown of it has run.
- **A timed-out swap's previous provider that the library shut down itself is no longer reinstalled ahead of the SDK's
  shutdown** (#1097). When the new provider initialized late and the SDK's queued shutdown of the old one did not arrive
  within three seconds, the instance shut the old one down itself, which counted as the SDK's: a swap back to it then
  installed it, and the SDK's shutdown closed it while it served. The library's own shutdowns now leave the SDK's
  shutdown owed, so that swap back is refused until it has run. The log line no longer says the slot was rebound.
- **A provider a closed instance left to its hung swap is no longer shut down under a new instance on another API**
  (#1098). The close shut the old provider down while the new provider's `initialize()` still ran, and a build of the
  same provider object then passed. When that call finally returned, the old API's SDK ran its queued shutdown, which
  closed the provider while the new instance reported `Ready`. The build now waits up to three seconds for that
  shutdown and then fails with `IllegalStateException` (`ProviderInitializationFailed` from a registry). The close also
  no longer logs that the new provider failed to initialize when it is still initializing.
- **A swap or build of a provider a sibling's ended swap moved off no longer installs it ahead of the SDK's shutdown**
  (#1099). On a shared API, a swap off a provider returns once its new provider is READY, while the SDK's shutdown of
  the old one still waits on its executor. A sibling's `setProvider` of that provider, or a build on it, landing in
  between installed it, and the queued shutdown closed it while the sibling reported `Ready`. Every check of a queued
  shutdown now also reads whether the SDK still owes the library's wrapper that call, so these fail with the retryable
  `ProviderInitializationFailed(ShutdownQueued)` and change nothing. A provider you registered yourself has no such
  signal; wait for its `shutdown()` before installing it again.

### Security

- **WireMock raised from 3.13.2 to 3.13.3** (#1154, test-only), closing Dependabot alert #74 (GHSA-72q8-9rgw-5g6j,
  CVE-2026-71290). It brings Apache `httpclient5` 5.6.6; 5.5.1's async client did not enforce built-in hostname
  verification. WireMock is on test classpaths only, so no published artifact was exposed.

## [2.2.1] — 2026-11-19

### Fixed

- **A provider that only names itself in `initialize()` no longer loses its name to a READY that arrives before the
  SDK has started initializing it.** A READY that reached an async build before the SDK's thread entered the
  provider's `initialize()` read the name too early, found none, and kept it: every later event under the provider's
  real name was then dropped, and the instance never published a READY under it. The name is now read only once an
  `initialize()` has ended (#860).
- **An owning instance's timed-out swap no longer shuts down a provider a sibling instance still serves.** When the
  owner swapped off a provider another instance on the same API was also built with, and the swap outlasted
  `initTimeout`, the replaced provider was shut down under the sibling, whether the new provider then failed or
  finished initializing. Its shutdown is now left to the SDK, with the API or when the sibling's slot swaps it out
  for a provider that initializes (#964).
- **A domain client's timed-out swap whose new provider then fails no longer leaves the provider it replaced running
  after the API's owner closes.** An instance that shares its API, or a registry client swapped through its own
  `setProvider`, now leaves that provider to the API's owner, whose close shuts it down once and releases it from the
  API, so another API can take it (#965).
- **A registry closed while a `getClient` retry with another provider is still initializing shuts down the provider
  that retry replaced.** The close interrupted the retry before it could release the earlier failed provider, and the
  SDK shuts a replaced provider down only when its replacement initializes; if the replacement then failed, the first
  provider kept running after the registry closed. It is now shut down once and released from the API (#962).
- **Installing again a provider whose earlier `shutdown()` outlasts the three-second wait fails instead of leaving it
  closed.** The swap used to proceed. The old `shutdown()` then returned and closed the provider it had just
  initialized again, while the status read `Ready` and every evaluation failed. `setProvider` now fails with
  `ProviderInitializationFailed` until that call returns (#890).
- **Building an instance with a provider whose earlier `shutdown()` is still running waits for it, then fails,
  instead of leaving it closed.** A build on another API, or a registry client, initialized the provider while that
  call ran; its return then closed the provider while the status read `Ready` and every evaluation failed. The build
  now waits up to three seconds for the call and fails with `IllegalStateException` if it is still running
  (`ProviderInitializationFailed` from a registry's `getClient`) (#930).
- **A multi-provider chain whose initialization failed and was retried forwards its members' events again.** The
  failed initialization shut the chain down, which closed the event emitter the chain re-emits its members' events
  through, and nothing reopened it. After a retry, such as a registry's next `getClient`, the chain read `Ready` but a
  member's `STALE`, `ERROR`, `READY` or configuration change never reached its handlers or moved its status. A
  member whose `shutdown()` throws now fails the chain's `shutdown()` with that error, once every member has been
  shut down, where it used to be only logged (#941).
- **`fromAcquireAsync` releases a timed-out attempt suspended in `verify` before `onConstructionError` runs.** The
  timeout could misread such an attempt as busy in a blocking call and go on without waiting for it, so its provider
  could shut down, and its `Scope` close, after the next attempt started or `onConstructionError` ran (#913).
- **A Ready, Error or Stale handler registered while a `setProvider` swap is finishing now runs once the status
  matches.** A swap moves the status itself after the new provider's events were published, and publishes nothing for
  that move, so a handler registered after those events but before the swap's outcome saw neither an event nor a
  matching status, and was never called though the status ended in its state. Such a registration now checks the status
  again once the swap ends, unless an event reached the handler first; cancelling the handler stops that check (#883).
- **An interrupted `FeatureFlagRegistry.getClient` or `defaultClient` no longer leaves its domain waiting forever.** An
  interrupt (a `timeout`, a lost `race`) landing between the registry recording a domain's pending client and starting
  its build left a pending client that nothing completed, and every later call for that domain waited on it. The two
  are now one step an interrupt cannot split. Callers can still be interrupted while they wait for the registry's lock
  or for the build (#885).
- **`FlagType[Int]` and `FlagType[Long]` read a `BigDecimal`, `BigInteger`, `BigInt` or atomic number exactly.** They
  rounded it to a `Double` before checking it, so `2^53 + 1` decoded as `2^53` and `5.0000000000000001` as `5`. A whole
  number in range now decodes as itself, and anything else is a `Left` (an override fails with `OverrideTypeMismatch`).
  `FlagType[Double]` now rejects a finite number too large for a `Double` instead of serving an infinity. Another
  `Number` subclass is read from its decimal `toString`, and is a `Left` when that is not a decimal (#886).
- **`setProvider`, `FeatureFlagRegistry.setProvider` and an async build no longer fail with a `NullPointerException`
  for a `CircuitBreakerProvider` or `CachingProvider` around a multi-provider.** Such a wrapper now has no name,
  instead of throwing, until the multi-provider has initialized, and a swap reads a provider's name again once it has
  initialized, as the build already did (#882).
- **A flag key no longer decides whether a provider failure is `Unauthorized`.** The auth heuristic read the provider's
  whole message, and the OFREP contrib provider quotes the key in every `GENERAL` error. So a 5xx, 429 or IO failure
  for a flag named `forbidden-words-filter`, `unauthorized-user-banner` or `custom-403-page` failed with
  `Unauthorized`, and so did a hung-provider rejection or a timeout. The key is now taken out before the message is
  matched. A real 401 or 403 is still `Unauthorized` (#889).
- **`fromAcquireAsync` no longer shuts a provider down while its `verify` is still running.** An attempt whose
  `constructionTimeout` or layer release landed during a blocking `verify` released the candidate at once: its
  `shutdown()` ran and `acquire`'s `Scope` closed while `verify` could still be using both. The attempt now keeps them,
  as it already did for a blocking constructor, and releases them once `verify` returns (#875).
- **An evaluation started during a failed swap's rollback is no longer served by the failed provider.** The rollback
  sets the status to `Error` before it binds the previous provider again, and an evaluation that started in that window
  was sent to the failed provider; if its answer came back after the swap ended, it was returned. Every evaluation that
  starts while a swap runs now fails with `ProviderNotReady(NotReady)`, as documented, without calling the provider
  (#884).
- **`SchemaFlagType` keeps a `None` `Option` field that declares a default.** `encode` writes `None` as `null`, and
  `decode` read a `null` as a missing key, so `Timeouts(retryMs = None)` with a default of `Some(30)` came back as
  `Some(30)`, both as a domain-value override and on a transaction re-read. A `null` `Option` field now decodes as
  `None`, and only an absent key takes the declared default. Across the SDK `Value` bridge a `None` member still
  arrives absent, as with `derived` (#887).
- **A failed build's status can no longer turn `Ready` from a late event.** The SDK runs a handler some time after it
  picked it, so removing the failed build's event handlers did not stop a delivery already picked. That delivery wrote
  the slot's current state, which is `Ready` once another provider with the same name is ready in the slot. A bridge
  whose handlers have been removed now applies no status (#903).
- **A provider's `StackOverflowError` no longer exits the JVM.** The SDK client catches `Exception` only, and ZIO
  treats every `VirtualMachineError` as fatal, so one evaluation, `track`, `initialize` or `shutdown` that overflowed
  its stack ended the process. An evaluation or `track` now fails as `ProviderError` carrying the error, and the total
  tier serves the default; an `initialize` or `shutdown` fails, or is logged, as for any other throw.
  `CircuitBreakerProvider` and `CachingProvider` count it as a delegate failure. `OutOfMemoryError` and the
  other `VirtualMachineError`s stay fatal (#891).
- **A registry no longer leaks a failed provider that a provider failing too replaced.** A failed provider is left
  running so that `getClient` can initialize it again, and the SDK shuts it down only once another provider in its slot
  initializes. When the user registered another provider for that domain and it failed as well, nothing shut the first
  one down, not even the registry's close. The registry now releases it then (#917).
- **A registry no longer leaks the provider a client's timed-out swap replaced when the new one then fails.** The SDK
  shuts the replaced provider down only once the new one initializes, and a registry client shares the registry's API,
  so it left that provider to the registry, which never reached it. The registry now shuts down, at its close, the
  provider a client's failed swap replaced unless it is already shut down (#918).

### Changed

- **`TestFeatureProvider`'s random failures replay under the same test seed.** `setFailureProbability` and
  `withFailureProbability` seed their draws from ZIO's `Random`, so a failing test replays with the same zio-test seed;
  they drew from an unseeded generator before (#956).
- **Wrapper-stack fault property no longer races its own scripted events** (#939, test-only). `WrapperStackFaultSpec`
  emits its `ERROR` only once the SDK has taken every event the evaluation script emitted
  (`FaultyProvider.awaitScriptedEmissions`), so a script's `READY` still in flight can no longer overtake it. Two more
  CI shapes join its pinned cases.

## [2.2.0] — 2026-11-05

### Changed

- **`CachingProvider` with `contextKeys` keeps the targeting key in the cache key.** With `contextKeys` set, it used to
  be left out unless listed, so every user shared one cached answer per flag: in a 50% rollout, every user got the first
  user's answer until the entry expired, with nothing logged. **Behaviour change for anyone using `withContextKeys`
  without listing `"targetingKey"`:** expect more provider calls and possibly evictions, so size `maxEntries` for active
  users times flags read. Answers are only ever more correct. To share entries across users as before, add the new
  `CachingConfig.withoutTargetingKey`, which also works without `contextKeys`. Listing `"targetingKey"` together with
  `withoutTargetingKey` is rejected as `InvalidConfiguration` (#826).
- **An OFREP body of JSON `null` is a `GENERAL` error on every resolver.** The contrib provider threw a
  `NullPointerException` for it, so a raw `OFREPFeatureProvider` read threw, and a `FeatureFlags` read failed with the
  NPE text in place of "response is not OFREP JSON". Found by the OFREP fuzz target (#888).
- **An object flag served from the caller's default returns that default as passed, not a decoded copy that lost
  `None` fields.** A provider that answers with the very `Value` it was given, or reports an error, now gets the
  caller's default served unchanged; before, it was decoded back through the SDK `Value` bridge, which drops a `null`
  member, so an `Option` field set to `None` took its declared default (#899).

### Fixed

- **A late event of a replaced provider no longer reaches handlers or the event stream.** The SDK runs a handler some
  time after it picked it for an event, so an event of the provider a swap replaced could reach the bridge after the
  swap, and was published anyway: a handler registered after `setProvider` returned could get `Ready`, `Error`, `Stale`
  or `ConfigurationChanged` naming the old provider, and a late `Error` arrived while the status was `Ready` on the new
  one. A provider's event is now published only while the identity guard attributes it to the installed provider, under
  the same semaphore as a swap's start, so once `setProvider` returns no event stamped with the other provider's name is
  published. This reverses the 1.0.0 note that a replaced provider's event "is still published for observers".
  **Two consequences:** after a swap that fails and rolls back, the failed provider's `Error` is published only if the
  bridge handled it before the rollback, and `setProvider`'s failure is what reports it. A straggler from the
  `fromAcquireAsync` fallback after the switch is not published either. **One more effect:** an instance whose domain
  another instance rebound no longer gets that provider's events, as its status already didn't follow them. Providers
  are told apart by name, so a late event is still published if it has no name, if the installed provider has the same
  name, or while the installed provider's name is unknown (#825).

## [2.1.0] — 2026-11-05

### Added

- **`FeatureFlags.subscribeEvents`: an event stream already subscribed when it returns** (#814).
  `FeatureFlags.events` subscribes only when it first runs, so `events.foreach(...).forkScoped` can lose an event
  published right after it, with no sign. `subscribeEvents` is scoped and subscribes before it returns; run its stream
  once. `events` is unchanged. A `FeatureFlags` implementor that doesn't override the new method keeps the lazy behaviour.

### Fixed

- **A swap could report `Ready` for a provider another registration had just replaced.** The wait for the SDK's write
  checked the slot's binding before reading its state, so a rebind in between returned the new provider's state as its
  own. It now reads first and checks after, and fails with the replaced registration's error (#819).
- **`fromAcquireAsync` shuts down every provider `acquire` returns exactly once, and closes `acquire`'s `Scope` after
  that** (#813). A release between the steps of the hand-off left a provider and its fresh fallback running; a `verify`
  rejection, a timed-out attempt and a constructor returning after one left a bare provider running; a failed
  `initialize()` under the default chain shut members down twice, on `FeatureFlags.multiProvider` too; and a resource
  `acquire` registered closed while its provider was still serving. A chain's `shutdown()` now runs once per
  initialization. A swapped-in provider on an instance that doesn't own the API is still left to the API's owner.

  **Behaviour changes:**
  - The library is now the only owner of that provider, so remove `shutdown()` from any finalizer `acquire` registers. A
    finalizer that still calls it now makes a second call wherever the library used to leave the provider to it: a
    rejected or abandoned attempt, or a release before the stack exists. Other paths already made two or more. A provider
    with a non-idempotent `shutdown()` needs the call removed. The library's own `.scoped` providers tolerate it.
  - An `acquire` that returns the same instance on each retry gets it back shut down, so build a new one per attempt.
  - An abandoned attempt blocked in a constructor is no longer interrupted until the call returns, and its `Scope` stays
    open until then, so the constructor keeps what it is using. An attempt suspended in an asynchronous call is
    interrupted at once, as before.

## [2.0.0] — 2026-11-04

**Upgrading from 1.x:** `docs/upgrading.md` lists what to change in your code and the behaviour changes that compile
unchanged. The entries under Removed and Changed below are the full record.

### Added

- **`zio-openfeature-schema`: a `FlagType` from a zio-schema `Schema`, on Scala 2.13 and 3** (#713). A new opt-in
  module: `SchemaFlagType[A](schema)` reads and writes a flag through `A`'s `Schema` (zio-schema 1.8.7), so a 2.13
  project gets a case-class or sealed-trait flag without writing a codec. A case class is an object; a sealed trait of
  fieldless cases is its case name; a sealed trait with data-carrying cases is `{"<Case>": {<fields>}}`. Missing keys
  take the declared field default, then `None` for an `Option`. Core's dependencies are unchanged.

- **`FeatureFlagsAdmin`: administering an instance, apart from reading its flags** (#651). Swapping the provider,
  shutting down, the API-level hooks (`addApiHook`, `clearApiHooks`, the ZIO API hooks) and the event-handler
  registrations (`onProviderReady` and the rest, `on`) are on the new `FeatureFlagsAdmin`, with service accessors on its
  companion. The factories' layers provide it next to `FeatureFlags`, for the same instance, so a program that needs
  only `FeatureFlags` can no longer swap the provider or shut the instance down.

- **`fromAcquireAsync` and `FeatureFlagRegistry` take a `FeatureFlagsConfig`** (#654). `fromAcquireAsync(acquire,
  fallback, config, acquireConfig)` reads what every instance takes from the config, now including domain, version,
  initial hooks and API ownership, which this path could not set before. The settings only it takes go in the new
  `AcquireConfig` (`withVerify`, `withCompose`, `withConstructionRetry`, `withConstructionTimeout`, `withOnSwapped`,
  `withOnConstructionError`). `fromAcquireAsync(acquire, fallback)` and `(acquire, fallback, config)` use the
  defaults. `FeatureFlagRegistry.fromProvider(defaultProvider, config)` applies the config to every client.
  The 13-parameter `fromAcquireAsync` is gone (see Removed). Its `evaluationTimeout`, `initTimeout`, `contextSource`,
  `fallbackLogging` and `maxAbandonedCalls` are `FeatureFlagsConfig` fields; the rest are `AcquireConfig` settings.

- **`FeatureFlagError` by operation** (#653). Each case also extends one or more of the sealed
  `FeatureFlagError.EvaluationError`, `LifecycleError` and `TransactionError`, by the operations that raise it. The
  methods that declare them are under Changed.
- **`FeatureFlagsConfig.withIsolatedApi`** (#652): a private `OpenFeatureAPI` for the instance, which owns it, so
  nothing else on the JVM shares its slot (`ApiOwnership.Isolated`). Building an instance on a slot that already holds
  another provider now logs a warning naming both: the SDK shuts the previous one down once the new one is ready.
  `docs/providers.md` has a new "Sharing the SDK" section.
- **`boolean`, `string`, `int`, `long`, `double` and `obj` take `EvaluationOptions` after the context** (#650), on
  `FeatureFlags` and through the companion's service accessors, as every other evaluation method already did. They are
  concrete methods, so an existing implementor of `FeatureFlags` keeps compiling and linking.
- **Deterministic lifecycle interleavings** (#576, test-only). The lifecycle code now names fourteen points of the
  provider-lifecycle protocol through an internal probe, which production instances leave as a no-op and which the
  evaluation code never receives. The new `LifecycleInterleavingSpec` holds a swap, a shutdown or a provider event at
  each point it reaches and runs a competing action there (an event, a shutdown, evaluations, another swap, a released
  initialization), then checks the outcome against the lifecycle model. With the shutdown-during-swap fix (#565), the
  timed-out-swap orphan fix (#564) or the swap gate reverted, its named regressions fail every time.

- **The lifecycle model installs a provider again** (#693, test-only). `formal/lifecycle/Lifecycle.tla` no longer
  assumes each provider is installed once: any provider but the bound one, `P0` included, can be installed again under a
  swap budget (`MaxSwaps`), with the code's three guards as enforced preconditions. It models instances that share
  their API as well as owners, and checks a new invariant, `BoundNotShutDown`. Shutdown and initialization counts are
  per registration. Three new mutants take each guard out, and `ProviderHotSwapSpec` now pins `refusePendingOrphan`,
  which had no test.

- **Testkit: hostile providers** (#704). `Fault.Answer` returns a malformed evaluation answer (`AnswerShape`: no
  value, a wrong box, an error code next to a value, no reason, a `null` evaluation) and `Fault.MetadataAnswer`
  malformed metadata (`MetadataShape`). `HostileProvider` generates scripts of these, thrown exceptions and `Error`s,
  hostile starts and throwing shutdowns, and builds a scripted `FaultyProvider`. `HostileProviderSweepSpec` runs the
  evaluation entry points over them and pins each outcome; with the fix for null provider values reverted it fails.
  `Fault` gains two cases, so an exhaustive match on it needs them.

- **Testkit: an absent-key law** (#706). `DifferentialLaws.adversarialKeys` (and `adversarialKey`) is a corpus of
  keys a provider must not choke on: empty, every HOCON path character, dots, a path-like key, a character outside
  the BMP, control characters, a 10 kB key and the HOCON keywords. `absentKeysAreNotFound` checks that every getter
  fails with `FlagNotFound` for such a key, and the total tier serves the default with `FLAG_NOT_FOUND`; it runs for
  `TestFeatureProvider`, `CachingReasonProvider`, HOCON, environment variables, `CachingProvider`,
  `CircuitBreakerProvider` and a seeded Optimizely provider. With the fix for invalid HOCON path keys reverted, the
  HOCON run fails on `flag@v2`.

### Removed

- **`EmptyFlagVariables` and `FeatureFlagError.isRecoverable` are gone** (#653). A `FeatureFlagError` is a `Throwable`
  itself, so `.orDie` takes it directly. `EmptyFlagVariables` was never raised. `isRecoverable` was
  `isFlagError` under a name that read as "worth retrying"; use `isFlagError`. `ProviderStatus.isRecoverable` stays.
  `FeatureFlagError.unauthorized(reason, cause)` is gone: build `Unauthorized(reason, Some(cause))`.

- **`transaction` does not exist on Scala 2.13** (#653). Its error channel there was `Any`, which is what a typed
  version would replace, so use `transactionEither`, whose `Either[E, TransactionError]` is the same information on
  both Scala versions. Scala 3 keeps `transaction` with the union `E | TransactionError`. `zio.openfeature.Compat` and
  its `OrError` are gone on both.

- **`FeatureFlags.fromAcquireAsync` no longer takes its settings as named arguments** (#654). Use
  `fromAcquireAsync(acquire, fallback, config, acquireConfig)`: `evaluationTimeout`, `initTimeout`, `contextSource`,
  `fallbackLogging` and `maxAbandonedCalls` are `FeatureFlagsConfig` fields, and `compose`, `constructionRetry`,
  `constructionTimeout`, `onConstructionError`, `verify` and `onSwapped` are `AcquireConfig` settings. The
  `private[openfeature]` overload kept for callers compiled against 1.1.2 is gone too.

- **The administration members are gone from `FeatureFlags`** (#651). `onProviderReady`, `onProviderError`,
  `onProviderStale`, `onConfigurationChanged`, `on`, `addZioApiHook`, `addZioApiHooks`, `clearZioApiHooks`,
  `zioApiHooks`, `addApiHook`, `clearApiHooks`, `setProvider` and `shutdown`, with their accessors on its companion, are
  on `FeatureFlagsAdmin`. The factories' layers and the testkit's layers (`layer`, `asyncLayer`, `asyncReadyLayer`,
  `layerFrom`) now provide both services, so `layer.build.map(_.get)` needs `_.get[FeatureFlags]`: a `Tag` cannot hold
  the intersection. `FeatureFlagsAdmin.layer` stays, for a client from a `FeatureFlagRegistry`, and dies for a
  hand-written `FeatureFlags` that is not an admin.

- **Implementors of `FeatureFlags` write `valueDetails` only** (#650). It is the one abstract evaluation method.
  `booleanDetails`, `stringDetails`, `intDetails`, `longDetails`, `doubleDetails` and `objDetails` are final aliases of
  `valueDetails[T]`, and `boolean` ... `obj`, `value`, `booleanOrDefault` ... `objOrDefault`, `valueOrDefault` and
  `resolveOrDefault` are defined through it; the per-type ones cannot be overridden. The arity overloads of the per-type
  getters, `*OrDefault` and `value` are one method each with defaulted `ctx` and `options`: a caller's source is
  unchanged, a method reference to a particular arity or an override is not. The `FlagDef` forms keep their arities.

- **The deprecated members are gone** (#648). Each was deprecated with a replacement; 2.0 is the release that can remove
  them.
  - `FeatureFlags` factories (0.2.0), all forwards to `fromProvider(provider, config)`: `fromProvider(provider,
    evaluationTimeout)` and `(provider, evaluationTimeout, initTimeout)`, `fromProviderWithDomain(provider, domain)` and
    `(provider, domain, version)`, `fromProviderWithHooks`, `fromMultiProvider(providers)` and `(providers, strategy)`,
    `fromProviderAsync(provider, evaluationTimeout)` and `(provider, evaluationTimeout, initTimeout)`,
    `fromProviderWithDomainAsync(provider, domain)` and `(provider, domain, version)`, `fromProviderWithHooksAsync`,
    `fromMultiProviderAsync(providers)` and `(providers, strategy)`. Use `fromProvider(provider, config)`, with
    `.withAsyncInit` for the async ones.
  - `FeatureFlags.trackedEvents`, on the trait and the companion, and the recorder behind it. It was empty outside
    testkit-built instances; use `TestFeatureProvider.trackedEvents`, which lists what the provider received.
  - `OFREPProvider()`, `OFREPProvider(baseUrl)` and `OFREPProvider.fromOptions(options)`: use `OFREPProvider.make`,
    `scoped` or `layer`, which validate the URL and return the `OFREPFeatureProvider` with `Long` support.
  - `TestFeatureProvider.scopedLayer` and `scopedAsyncLayer`, in every overload: use `layer` and `asyncLayer`.
  - `CircuitBreaker.apply(config)`: use `CircuitBreakerProvider`; the standalone breaker has no public constructor.
  - `AttributeValue.isNull`: use `isEmptyValue`.
  - `FlagType.wireType`: override `wire` instead; the default `wire` now reads `typeName`.

### Changed

- **Java 17 is the minimum** (#795). 1.x stated Java 11+, which CI never tested; it runs on 17, 21 and 25.
- **`OptimizelyEvents.Batched` is a final class like the configs** (#648). Build it with
  `OptimizelyEvents.Batched.default.withBatchSize(n)`, `withFlushInterval` and `withCloseTimeout`. It has no `apply`, `copy`,
  `unapply` or structural equality, so a match on it reads the fields, and `OptimizelyEvents` no longer extends `Product`.
- **`FeatureFlagError` is a `Throwable`, without a stack trace** (#653). `ff.boolean(k, d).orDie` dies with the error
  itself. `getMessage` is `message` and `getCause` is `cause`, or null for none; equality, matching and `toString` are
  those of the case class.
- **Evaluation, `track` and `setProvider` fail with the sub-trait of what they can raise** (#653). `valueDetails` and
  everything defined through it, on `FeatureFlags` and its companion, and the four `track` forms fail with
  `FeatureFlagError.EvaluationError`; `FeatureFlagsAdmin.setProvider` with `LifecycleError`; `transaction` and
  `transactionEither` with `TransactionError` besides the block's own error. An implementor of `valueDetails` or `track`
  declares the narrower type. `FeatureFlagError.classify` returns an error that is both an `EvaluationError` and a
  `LifecycleError`. The factories still fail with `Throwable`.
- **`Unauthorized` and `Unreachable` have real fields, and `TypeMismatch` says `detail`** (#653).
  `Unauthorized(reason, cause: Option[Throwable] = None)` keeps its cause as a field, so it takes part in equality and
  `copy`; it was a hidden `var` that neither saw. `Unreachable(underlying)` is named as `ProviderError(underlying)` is
  (it was `cause0`), and its `cause` is still `Some(underlying)`. The second `String` of `TypeMismatch` and
  `OverrideTypeMismatch` is `detail` (it was `actual`): it holds a provider's message or a decode reason, not a type.
  The `message` text is unchanged.
- **`TestFeatureProvider.setStatus` goes through the instance's lifecycle** (#738). It moves the status as a provider
  report would, and counts as ready for the init watchdog. It is refused, as a defect naming the reason, once the
  instance is shut down or closed, and while a provider swap is in flight. A provider with no instance attached still
  sets its status directly.
- **Built with Scala 3.3.9 and sbt 1.13.1** (from 3.3.8 and 1.13.0). CI's build matrix and the release's test step now
  run on 3.3.9 as well.
- **CI and the release test on the Scala versions the build declares** (#771). They name a line, `++2.13.x` and `++3.x`,
  which sbt resolves against `crossScalaVersions`, so a Scala bump can no longer leave them testing another version. The
  floor stated in `docs/getting-started.md` is checked against the build.
- **An OFREP answer that is not OFREP JSON is a `GENERAL` error, so it trips the circuit breaker** (#642). The contrib
  provider parses the body before it reads the status, so a 502/503/504 with an HTML or empty body, a 401/403 page
  from an auth proxy and a 429 without JSON all surfaced as `PARSE_ERROR`, which `CircuitBreakerProvider` counts as a
  reachable server: a dead backend behind a proxy never opened the circuit. `OFREPFeatureProvider` now answers such a
  response with `GENERAL` and the caller's default, on every resolver. The status is not visible there, so a 200 with
  malformed JSON is `GENERAL` too (typed tier: `ProviderError` instead of `ParseError`).
- **Binary compatibility policy** (#648). Minor and patch releases are now required to be binary compatible on both
  Scala versions, as the `semver-spec` version scheme already tells sbt they are. 1.1.0 and 1.2.0 were not: both
  changed the constructor, `apply` and `copy` of `FeatureFlagsConfig` by adding a field (1.2.0 also
  `OptimizelyProviderConfig`, and `fromAcquireAsync`'s 13-parameter descriptor), and 1.1.0 also the `build`,
  `buildAsync`, `make` and `transaction` overloads. The build now checks the Scala 3 artifacts' TASTy too (TASTy-MiMa),
  and fails CI on a compatibility filter for a public symbol before a major release. There is no baseline until 2.0.0
  is published; from then on each module baselines against the previous release. `RELEASING.md` states the policy.

- **The library registers a wrapper of each provider and awaits its `initialize()` directly** (#697). A swap, a build
  and a timed-out swap's previous provider settle on the outcome the wrapper reports when `initialize()` returns or
  throws, instead of polling the slot and watching for `READY` with grace windows; no blocking-pool thread is parked
  per wait. The wrapper reaches the provider's `shutdown()` once per initialization, and hands its events to the SDK in
  the order it sent them. `api.getProvider()` now returns that wrapper. A provider already registered with the shared
  API, in the instance's slot or the default slot, is reused as it is rather than wrapped, so `api.getProvider()`
  returns the raw provider then and the wrapper's guarantees do not cover it.
- **The lifecycle is one record moved by one pure step** (#698, internal). The swap gate, ever-readiness, shutdown and
  scope-close flags, the deferred init deadline, the installed provider, the registrations still initializing and the
  providers a timed-out swap left behind are fields of one `LifecycleState`, which `LifecycleStep.step` moves and the
  instance writes under its status ref's lock. A swap's refusals are decided in that step. `LifecycleStepSpec` tests it
  per model action, per model mutant and over random sequences. No behaviour changes.
- **`fromAcquireAsync` registers the same wrapper as every other factory** (#699, internal). Its switch from the
  fallback to the real provider is a `ManagedProvider` pointed at the new provider, decided in the lifecycle step, so
  the separate switchable provider is gone. A provider bound to several domains of a registry is one registration,
  initialized and shut down once; two equal but distinct providers are two.
- **The configuration types are final classes built with `with*` methods** (#648). `FeatureFlagsConfig`,
  `EvaluationOptions`, `OptimizelyProviderConfig`, `OFREPProviderConfig`, `CachingConfig`, `CircuitBreakerConfig` and
  `CircuitBreakerProviderConfig` are no longer case classes: no positional or named `apply`, no `copy`, no `unapply`, no
  structural `equals`. Start from the companion's `default` (`FeatureFlagsConfig.default`, `CachingConfig.default`, ...;
  `EvaluationOptions.empty` as before) and call a `with*` method per field; `OptimizelyProviderConfig(sdkKey)` and
  `OFREPProviderConfig(baseUrl)` take their required field and then `with*`. Migrating: `FeatureFlagsConfig()` is
  `FeatureFlagsConfig.default`; `FeatureFlagsConfig(initMode = InitMode.Async, domain = Some("d"))` is
  `FeatureFlagsConfig.default.withAsyncInit.withDomain("d")`; `CachingConfig(ttl = t)` is `CachingConfig.default.withTtl(t)`;
  an `Option` field takes the bare value (`withDatafileUrl(url)`, not `Some(url)`); `config.copy(x = y)` is
  `config.withX(y)`. Defaults, the `require` on `maxAbandonedCalls` (now also on `withMaxAbandonedCalls`) and the
  bounds the wrappers check when they are built are unchanged. Each config has a `toString` naming its fields;
  `OptimizelyProviderConfig` prints its SDK key as `<redacted>` and `OFREPProviderConfig` prints header names without
  their values. Adding a knob is now one `with*` method and a private field, and breaks no caller.
- **`MultiProviderStrategy.Strategy` is this library's own type** (#648). It was an alias of the Java SDK's
  `dev.openfeature.sdk.multiprovider.Strategy`, so a change to the SDK's interface changed this API (SDK 1.23.0 did).
  It is now a sealed trait with `MultiProviderStrategy.FirstMatch`, `FirstSuccessful` and `Custom(strategy)`, where a
  `MultiProviderStrategy.CustomStrategy` has the SDK interface's `evaluate` with a Scala `List` of providers and a Scala
  function in place of the Java ones. `MultiProviderStrategy.firstMatch` and `firstSuccessful` return the first two.
  `FeatureFlags.multiProvider` takes this type. Migrating: a class that extended the SDK's `Strategy` extends
  `CustomStrategy` and is passed as `MultiProviderStrategy.Custom(it)`; `new FirstMatchStrategy()` is
  `MultiProviderStrategy.FirstMatch`.

### Documentation

- **What an infinite `evaluationTimeout` does to a hung half-open probe** (#772). It keeps the probe slot until it returns,
  so every other call is rejected and `getState` reports `STALE`. The ScalaDoc and `docs/extras.md` say so; the takeover
  that frees a dead probe's slot needs a finite timeout.
- **How the lifecycle model treats failures and crashes** (#716). `formal/lifecycle/README.md` lists the provider and
  SDK failures the model represents, the ones it leaves out with what checks them instead, and that it proves safety
  only. The design record says the model relies on its run-to-completion guarantees.
- **Lifecycle design record** (#696). `docs/design/lifecycle.md` records how the provider lifecycle is built and why,
  the changes that got it here and what each taught, the options weighed for the managed-registration redesign, and
  its status. Linked from "Under the hood".
- **Getting started no longer says the typed getter serves the default** (#649). The first example now uses
  `booleanOrDefault`, and the getting-started text, the `FlagDef` ScalaDoc and the typed getters' docs say that on the
  typed tier `default` is passed to the provider and hooks but not served on failure.

### Fixed

- **A swap to a provider another instance is initializing is refused, and leaves the current provider alone** (#806). A
  swap admitted just before a sibling started that provider's `initialize()` went on to bind it. The SDK took the
  sibling's call for this binding's and shut the swap's previous provider down at once. If the call then threw, the
  rollback brought back a provider that had been shut down. The swap now fails with the same "still initializing" error
  as one refused at its start. A sibling's SDK task that has not started when the swap binds is out of the library's
  sight, so that narrower race remains.

- **A provider you registered under a domain an instance was built on is reused under any other** (#801). The library
  only recognised a provider you registered in the build's own slot or the default slot. Under another domain it wrapped
  it and ran `initialize()` a second time, and a failure then shut it down while that domain still served it. It now
  also looks at the slot of every instance built on the API, closed ones included. A domain no instance was built on
  stays out of sight, because the SDK does not list an API's slots, so that case behaves as before.

- **A swap that fails on a provider another instance is initializing no longer strands it** (#800). When a sibling's
  build failed at the same moment, it could defer to the swap's instance, and the swap's rollback left the provider to
  an SDK call that skips any provider another slot holds, so nothing shut it down until the API did. A failed swap now
  counts as failed for its siblings, and its rollback shuts the provider down when another slot still holds it and no
  live instance is using it. A failed rollback's cleanup follows the same rule, so it no longer takes a provider from a
  live sibling.

- **A build on a provider its slot already holds no longer binds it again** (#804). The extra binding queued a task on
  the SDK's executor. If a swap rebound the slot first, that task shut the provider down, and a swap that then failed
  shut it down a second time. It also fired a `PROVIDER_READY` at the API's handlers for a provider still initializing.
  A build under a domain on a provider only the default slot holds still binds it, as that is how the domain gets it.

- **A failure no longer shuts down a provider the library does not own alone** (#796). A build that failed or timed out,
  and an async build's init deadline, shut down whatever the instance held. That included a provider you registered
  with the API yourself and the library reused, which the SDK then shut down a second time, and a wrapper a live sibling
  domain was still initializing, which took it from that sibling. A swap that timed out and then failed also shut down
  the provider it replaced while the default slot still held it. The failure itself is unchanged: the build fails, or
  the status goes `Fatal` with the error event. The library now shuts down only its own wrapper, once no other live
  instance is using it. A provider it reused stays in its slot until the slot lets go of it or the API shuts down, with
  a warning in the log. A provider you registered under a domain other than the build's and the default is still wrapped
  and initialized again, as documented, and a failure still shuts it down.

- **A provider-event handler interrupted by the SDK's own shutdown is logged at DEBUG, not ERROR** (#789). When the SDK
  stops its event executor, the interrupt reaches the handler running on that thread, and the bridge logged it as a
  failure. An interruption-only cause now logs at DEBUG and the thread's interrupt flag is set again for the executor's
  stop; every other cause still logs at ERROR.
- **`setProvider` no longer reports `Ready` before the SDK's slot is** (#777). The SDK writes `READY` just after
  `initialize()` returns, and the library waited a fixed second for that, then treated a slot still `NOT_READY` as ready.
  On a starved host the instance reported `Ready` while evaluations failed `ProviderNotReady`, with nothing logged. The
  wait now shares `initTimeout` with `initialize()`, and running out of it is a timeout: status `Error`, recovered by the
  SDK's late `READY`, like any provider that initializes after its timeout.
- **An evaluation no longer fails `ProviderNotReady(NotReady)` with the provider `Ready` and no swap running** (#777).
  Every lifecycle step rewrote the generation that `Evaluator.gated` compares, after leaving the step's critical
  section. A step descheduled there, a bridge event's for example, could write an older generation over a later swap's,
  and an evaluation in flight read that as a swap starting. The reverse also held: the older write could hide a swap
  that started and ended during an evaluation. Now only a swap's start writes the generation.
- **An object flag answered with no value, or a value that is not an object, is a `TypeMismatch`** (#730). It used to
  resolve to an empty map. The total tier now serves the default with `TYPE_MISMATCH`. This changes `obj` against
  `EnvVarProvider`, and against a scalar or list key in `HoconProvider`.
- **A provider replaced by a swap or rollback is no longer shut down while serving again** (#728). The library waited
  at most for the holder's `initialize()` to return; the SDK shuts the replaced provider down just after, on its own
  executor, and a re-install in that gap received the shutdown. The re-install now waits for that shutdown, for up to
  three seconds, whether the swap or rollback timed out or not. A failed provider a timed-out rollback left behind is
  no longer shut down at once, so the SDK's shutdown of it is the only one. An instance that owns its API hands it to
  the orphan watcher, which also shuts it down if the restored provider then fails to initialize. An instance that
  shares its API leaves it to the SDK, as it leaves a timed-out swap's previous provider, so in that case nothing shuts
  it down, it stays with the API's owner, and `setProvider` of it fails: install a new instance.
- **A failed swap's cleanup leaves a provider the shared API registered outside the instance to the SDK** (#728). It
  shuts down only a provider the instance wrapped; no current path reaches it with another.
- **A provider with no name is called `unknown` everywhere** (#732). Every read of a provider's name now goes through
  one helper, so the warning about a slot's existing provider says `unknown` instead of `unnamed`, as
  `providerMetadata` does. Swaps and switches to a provider whose metadata or name is `null` are now pinned by tests.
- **An interrupted `setProvider` still applies a state the SDK reached during the swap** (#717). An interrupt of the
  caller waits for the swap to finish, but it then skipped the swap's last read of the slot, so a `READY` that arrived
  while the gate was up, after a timeout for instance, never reached the status. That read is now part of the swap's
  uninterruptible region. The lifecycle model gains the read as `SwapReconcile` and the interrupt as `CallerInterrupt`,
  enabled in no phase of the swap; mutants that make the swap body or the read interruptible are caught.
- **A provider with no name keeps it after a swap or switch** (#766). `providerMetadata` could report the replaced
  provider's name after a swap or switch to a provider without one, when the replaced provider's READY arrived late, and
  that provider's late events could move the new provider's status. An instance now tells a provider with no name yet
  from one that has none: a name is only ever read from the installed provider, and an event carrying a name is dropped
  once the installed provider is known to have none.
- **`setProvider` with the provider already installed is a no-op** (#711). It used to run a full swap that changed
  nothing in the SDK: the status went `NotReady` and back, and evaluations failed with `ProviderNotReady` while it
  waited. It now returns at once.
- **A provider whose `shutdown()` hangs no longer hangs the scope close of `CachingProvider`,
  `CircuitBreakerProvider`, `OFREPProvider` or `OptimizelyProvider`** (#744). The release's `timeout` ran inside the
  uninterruptible finalizer, so once the bound passed it waited on a call it could not interrupt. The shutdown is now
  abandoned after the module's bound, and a failure or timeout is logged, OFREP's and Optimizely's included. The bound
  is core's, shared with the API and provider shutdowns. `CircuitBreakerProvider`'s evaluation timeout also ends its
  timer with the call, instead of leaving it sleeping when the call is interrupted.

- **A caller that joined a failed lookup could still receive another caller's failure from its retry; the retry now
  evaluates the delegate itself** (#722). The retry went back through `CachingProvider`'s shared cache, where another
  caller's failing lookup could answer it. A retried success is not kept, so the next caller misses.

- **An instance that shares its API no longer gets a re-installed provider shut down by the SDK** (#693). After a
  timed-out swap, such an instance, which records no orphans, let the replaced provider be installed again while the
  swap's provider still initialized. When that `initialize()` returned, the SDK shut the replaced provider down through
  its old registration, while it served again; a later swap away from it shut it down a second time. `setProvider` now
  refuses a provider that a registration still initializing replaced, on every instance, until that `initialize()`
  returns. That also covers the failed provider of a rollback that timed out, on every instance. The lifecycle model
  found it.

- **`CachingProvider` and `CircuitBreakerProvider` events reach the status in the order they were sent** (#700). Each
  wrapper re-emitted through the SDK's emitter pool, which applies two emissions in either order, so a wrapped
  provider's `ERROR` then `STALE` could leave the status `Error`, and the breaker's own `STALE` could land after an
  `ERROR` it preceded. Both wrappers now send every event through one ordered lane, a daemon thread that hands each
  emission to the SDK once the previous one has been applied, and stop it on `shutdown()`.

- **An instance that shares its API refuses `setProvider` once its scope has closed** (#671). Only an instance that
  owned its API set the closed flag at scope close, so a domain client, a `Shared` one, or a registry client could
  still swap after its layer was gone: the SDK bound the new provider to the shared API's slot and shut that slot's
  previous provider down, for an instance with no events and no observable status. Every build's scope close now
  marks the instance closed, under the swap lock, so a swap in flight settles first; only an owner tears the API down.
- **A provider still initializing is never installed again** (#669). Only the swap right after a timed-out one was
  guarded. Once that swap settled, by succeeding, or by failing and retiring the provider, `setProvider` with the
  timed-out swap's provider, or the async build's, made the SDK run `initialize()` on it a second time while the first
  call still ran. The instance now keeps every registration whose `initialize()` it started and has not seen return,
  a timed-out rollback's included, and refuses such a provider with `ProviderInitializationFailed` until that call
  returns, however many swaps happened since.
- **A non-`Value` object from a provider's object getter is a `TypeMismatch`, not a dead fiber** (#659). Reading the
  value cast it to `Value`, so a provider that returned anything else made `obj`, `objDetails` and object-backed custom
  types die with a `ClassCastException`: the `error` hook stage was skipped, `finallyAfter` got nothing, and the total
  tier reported `General`. They now fail with `TypeMismatch` naming the class the provider returned, through every hook
  stage and the total tier's default, as the scalar getters already did.
- **An instance whose API another instance tore down now reports `NotReady`** (#652). Shutting down, or closing the
  scope of, an instance that owns its `OpenFeatureAPI` shut every provider on it, and the SDK then answered the other
  instances on that API with its No-op provider: they stayed `Ready` and served the caller's default with reason
  `DEFAULT` and no error. They are now retired as by their own `shutdown`: status `NotReady`, typed reads fail with
  `ProviderNotReady`. A `FeatureFlagRegistry`'s clients do the same when its scope closes.
- **An evaluation running when a swap starts is no longer served by the swap's failed provider** (#658). The readiness
  check and the provider call were not ordered against `setProvider`, and the Java SDK picks the slot's provider per
  call. So an evaluation that passed its check just before a swap could be answered by the new provider after its
  `initialize()` threw and before the rollback restored the old one. Such an evaluation now fails with
  `ProviderNotReady(NotReady)`, as one started after the swap's start does; so does one started during the failed
  swap's rollback, and one in flight when any swap starts, even if the old provider answered it. The same change makes
  the swap's registration wait for the error message it reports when the provider initialized and then reported an
  error, which it could settle without (`Error("")`) when the SDK's READY arrived first.
- **A swap refused before the SDK binds its provider no longer reports a still-initializing provider `Ready`** (#634).
  When the SDK refused the new provider before binding it (attached to, or registered with, another API), the rollback
  read the previous provider's `NOT_READY` as `Ready` and marked it ready, so `awaitReady` returned while every
  evaluation failed, and the init watchdog of an async build never moved a hung provider to `Fatal`. Nothing changed in
  the SDK on that path, so the status now goes back to what it was before the swap and then follows the SDK's state, with
  no readiness recorded: a provider still starting, or one whose `initialize()` threw, is still made `Fatal` by the
  watchdog, including when its deadline fell inside the swap. After a timed-out swap, the refused swap also left the
  instance reporting the refused provider, which the SDK never bound; it now keeps the timed-out one.
- **A failed swap on an async-built instance no longer initializes again a provider still initializing** (#635). The
  async build returns while its provider's `initialize()` runs, but did not record that provider as pending the way a
  timed-out swap's is. A `setProvider` whose new provider failed in that window rolled back onto it, called its
  `initialize()` a second time while the first still ran, and waited on it. There is now nothing to roll back to: the
  failed provider stays registered with status `Error`, the async build's provider is shut down by an instance that owns
  its API, and a later `setProvider` recovers.
- **Closing the layer's scope waits for a swap in flight, and `setProvider` after it is refused** (#636, #665). The
  scope finalizer tore the API down and resolved the timed-out swaps' leftover providers without taking the swap lock
  that `shutdown` takes. A swap still running then recorded its leftover after that resolve, so the provider it
  replaced was never shut down, and its watcher polled forever. The finalizer now takes the lock first, so the swap
  finishes before the teardown, bounded by its `initTimeout` and rollback. It also marks the instance closed: a `setProvider` on
  a reference kept past the scope fails with `ProviderNotReady(NotReady)` instead of registering a provider on the
  torn-down API that nothing would ever shut down.
- **A timed evaluation interrupted before its provider call starts no longer counts as abandoned** (#633). When the
  caller was interrupted, or the timeout fired, before the forked call ran its first instruction, the abandoned-call
  counter went up and never came back down, though the provider was never called. Enough of these filled the cap, and
  every timed evaluation was then rejected while the provider was healthy. Such a call is now skipped and not counted.
- **`setProvider` after `shutdown` is refused instead of reviving the instance** (#631). The swap had no shutdown guard
  and cleared the shut-down flag, so it moved the status back to `Ready` and evaluations ran again, although the event
  bridge and hub were gone: the new provider's `ERROR`, `STALE` and `FATAL` never moved the status, `events` ended at
  once and new handlers never fired. It now fails with `ProviderNotReady(NotReady)` without touching the provider, as
  does one queued behind the shutdown, and a `fromAcquireAsync` build that finishes after a shutdown discards the
  composed provider instead of installing it.
- **An `ERROR` a provider reports right after initializing no longer fails the swap** (#623). The registration wait
  read the SDK's state alone, which is `ERROR` both for a failed `initialize()` and for a provider that initialized and
  then reported an error. So `setProvider` rolled back onto the old provider the SDK had just shut down and served
  through it, a rollback whose restored provider reported an error shut the failed provider down twice, and the
  watcher of a timed-out swap's provider shut the provider it replaced down twice. The wait now also listens for the
  SDK's own `PROVIDER_READY`, sent only when `initialize()` returned: such a swap or rollback succeeds with status
  `Error` (or `Fatal`), and every provider is shut down once. A genuinely failed `initialize()` still fails the swap,
  after waiting at most a fraction of a second for a READY that does not come.
- **A failed swap no longer initializes a provider whose `initialize()` is still running** (#619). After a
  `setProvider` timed out, a later `setProvider` whose provider failed rolled back onto the timed-out provider, and the
  Java SDK called its `initialize()` a second time while the first call still ran. A provider that owns a client or a
  poller (Optimizely, OFREP, flagd) does not survive that. There is nothing to roll back to then: the failed provider
  stays registered with status `Error`, the timed-out provider is shut down, and a later `setProvider` recovers. A
  failed swap also reads the SDK's state for the provider it ends on once its gate drops, as a successful one does, so
  a rollback whose re-initialization fails fatally ends `Fatal` rather than `Error`.
- **A `setProvider` whose new provider reports `STALE` while it starts now ends `Stale`** (#617). The swap mapped
  both `READY` and `STALE` to `Ready`, so the status said `Ready` while the Java SDK reported `STALE`, until the
  provider's next event. The swap, and a rollback to the previous provider, now end in the state the SDK reports, and
  once the swap's gate drops the SDK's state is read again, so a state reached during the swap is not lost.
- **A `STALE` event now moves an `Error` status to `Stale`** (#613, spec compliance). The status left `Error` only on
  a `READY`, so a provider that recovered from an error to cached data, or a `multiProvider` chain whose failing member
  recovered while another stayed stale, reported `Error` while the SDK and the provider's own events said `STALE`. The
  specification maps `PROVIDER_STALE` to `STALE` from any status, and `Stale` is now entered from `NotReady`, `Ready`
  and `Error`; `Fatal` and `ShuttingDown` stay final. A client built on a provider the SDK already reports `STALE` is
  now `Stale` at once instead of `NotReady` until the init watchdog made it `Fatal`. An event handled while the SDK
  still reports `NOT_READY` for the provider no longer changes the status: it comes from another registration, such
  as a replaced provider with the same name. A synchronous build now seeds the status from the SDK's state for the
  provider, and never over a status an event has already set: a provider reporting `STALE` from inside `initialize()`
  (a `CircuitBreakerProvider` whose delegate starts stale) could otherwise leave the status disagreeing with the SDK.
- **`CachingProvider` no longer hands one caller another caller's failure** (#586). Concurrent callers for one key
  share a single delegate call, and zio-cache gives all of them its outcome. When that call failed, for instance with
  the `InterruptedException` a `CircuitBreakerProvider` timeout causes on the thread running it, a caller that had
  only joined it failed too, with an error from an evaluation that was not its own. Such a caller now evaluates the
  delegate once more itself; a failure of its own evaluation is still its answer, and failures are still never cached.
- **A `STALE` provider at startup no longer fails a synchronous build under a default `CircuitBreakerProvider`**
  (#603). Under the default `StalePolicy.Open`, the provider's `STALE` opened the circuit, and an open circuit reported
  `ERROR`, which a synchronous build rejects, while an async build of the same stack started. A circuit that a `STALE`
  opened now reports `STALE` (it still rejects calls until `resetTimeout` or the provider's `READY`); one opened by
  failures, `ERROR`, `FATAL` or a failed `initialize` still reports `ERROR`.
- **A `multiProvider` chain reports its members' status** (#602, spec compliance). The SDK's `MultiProvider` never
  attaches to its members, so their events went nowhere: a member's `ERROR` left the chain `Ready`, and `awaitReady`,
  health checks and a circuit breaker above the chain never saw it. The chain now does what the specification's
  Multi-Provider appendix prescribes: it tracks each member's status, takes the worst as its own and as its
  `getState` (`FATAL` > `NOT_READY` > `ERROR` > `STALE` > `READY`), re-emits a member's status event when that changes
  its own status, and always re-emits a configuration change. Under `firstSuccessful` a member's `Fatal` now makes the chain
  `Fatal`.
- **A timed-out swap no longer leaks the previous provider** (#564). When `setProvider`'s new provider did not finish
  initializing within `initTimeout`, the SDK kept it bound and dropped the previous provider from the slot, shutting it
  down only if the new one later became ready. If the new one failed instead, or was still initializing at shutdown,
  nothing ever shut the previous provider down, not even the API's own shutdown, so its threads and pollers stayed
  alive. An instance that owns its API now shuts it down in those cases, and the status stays `Error` until a later
  `setProvider`. Installing that previous provider again fails with a clear error until the new one has settled, and
  works after that.
- **A provider's ERROR then READY no longer leaves the status on `Error`** (#601). The Java SDK runs a provider's
  event handlers with no ordering between them, so the two events were often applied as READY then ERROR, and the
  status stayed `Error` until the next event while the provider served normally (11 of 30 rounds in a local repro).
  The status now follows the SDK's own state for the provider as of each event, which the SDK updates before it runs
  the event's handlers, so it settles on what the SDK reports. A `ProviderFatal` error still always makes it `Fatal`.
  A `READY` that finds the provider in `ERROR` is now delivered to handlers instead of dropped.
- **A shutdown during a provider swap stays `NotReady`** (#565). `shutdown()` did not wait for an in-flight
  `setProvider`, so a swap parked in `initialize()` that finished after the teardown moved the status to `Ready`
  (init released) or `Error` (init timed out), although `NotReady` is documented as final. Deterministic on a shared
  instance (registry or domain client), a narrow race on an owning one. `shutdown` now waits for in-flight and queued
  swaps to settle, each bounded by `initTimeout`, then tears down.
- **`HoconProvider.fromConfig` resolves the config it is given** (#583). A config built with `ConfigFactory.parseString`
  that used substitutions (`limit = ${base}`, `x = ${?ENV_VAR}`) was taken unresolved, so every read of it threw
  Typesafe Config's `NotResolved`, reported as a `GENERAL` error rather than the flag's value. `fromConfig` now
  resolves it, as `ConfigFactory.load` does for `HoconProvider(path)`; a required substitution that cannot be resolved
  fails at construction instead. Found by the new fuzz targets.

- **A half-open circuit breaker no longer rejects a caller that should have been its probe** (#577). Claiming the probe
  slot is a compare-and-swap, and losing it was taken to mean another caller had become the probe. A concurrent,
  unrelated change to the breaker's state (a success or a reachability signal recorded at the same moment) also makes
  it lose, so the caller was rejected while no probe was running, delaying recovery by one call. It now re-reads the
  state and decides again. Found by the new Lincheck check of the breaker.
- **`finallyAfter` gets the evaluation details when the provider's value does not decode** (#572). A custom type served
  a value its `FlagType` rejects (say `"purple"` for a `Color`) correctly returned `TYPE_MISMATCH` to the caller, but
  the `finallyAfter` hook saw `None`, as if the provider had not answered (spec 4.3.8 requires the details). It now
  gets the same resolution the total tier serves: the default, reason `ERROR`, code `TYPE_MISMATCH`, same message.
  A failure with no answer (not ready, timeout, a throw) still gives `None`.
- **The total tier keeps the provider's variant, flag metadata and message on an error-coded answer** (#571).
  `resolveOrDefault` and the `*OrDefault` methods rebuilt the served resolution from the typed tier's failure, so a
  provider's `FLAG_NOT_FOUND` with variant `v-err`, metadata `source` and message `"flag archived"` came back with no
  variant, empty metadata and `"Flag 'x' not found"`. The served resolution now carries the provider's own fields
  (spec 1.4), with your default as the value and reason `ERROR`; the typed tier is unchanged. The fallback log line
  quotes the provider's message too. A custom `FeatureFlags` implementation whose `*Details` succeed with an error
  code is now served the same way: the default as the value and reason `ERROR`, where it used to pass through as is.
- **Case-insensitive matching no longer depends on the JVM's default locale** (#570). Ten conversions used
  `toUpperCase`/`toLowerCase` without a locale. Under a Turkish or Azeri default locale `i` upper-cases to `İ` and `I`
  lower-cases to `ı`, so `EnvVarProvider` looked up `FF_İS_ENABLED` for `is-enabled` and reported every key containing
  an `i` as `FLAG_NOT_FOUND`; a provider reason `"disabled"` mapped to `Other("disabled")`; `FORBIDDEN` and
  `UNAUTHORIZED` errors were not classified as auth failures; and the OFREP and Optimizely providers' URL-scheme and
  message checks were affected the same way. All now use `Locale.ROOT`, and a test fails the build on a new
  conversion without it.
- **A more specific context layer's `targetingKey` attribute is no longer outranked by a less specific explicit key**
  (#569). `EvaluationContext.merge` kept the higher layer's explicit key but ignored its `targetingKey` string
  attribute, which only became the key after merging. So an invocation context of
  `withAttributes("targetingKey" -> "invocation-user")` over a global `EvaluationContext("global-user")` reached the
  provider as `global-user`, inverting the spec's precedence (3.2.3). Each layer's key now counts in either form.
- **A `Float` flag beyond `Float` range is `TYPE_MISMATCH`, not `Infinity`, and `Instant` values survive the bridge**
  (#568). A provider's `Double` was narrowed to `Float` before `FlagType[Float]` could check its range, so `1e300`
  read as `Infinity`. The decoder now sees the overflowing `Double` and rejects it; in-range values are unchanged. A
  custom `FlagType` on the `Float` wire therefore receives a `Double`, not `Float.PositiveInfinity`, for such a value.
  Separately, an `Instant` handed to the provider (a default, a map member, a `TestFeatureProvider` fixture) was
  turned into its text, so a `FlagType[Instant]` read failed with `TypeMismatch`. It now stays an `Instant`.
- **Three defects in Scala 3 `FlagType` derivation** (#567).
  - A missing field could take a default from a user's overload of `apply`. Scala names that overload's default getter
    `apply$default$<n>`, the same as the synthetic `apply`'s, so `Labelled(name, label)` with an absent `label` decoded
    to the overload's default instead of failing. Only the constructor's own defaults are read now.
  - When that overload's default had another type than the field, `decode` threw `ClassCastException` instead of
    returning a `Left`. Building the value is now guarded like reading a default is.
  - An enum with two labels that differ only by case (`On`, `ON`) decoded both to the first. An exact match now wins.
- **`CachingProvider` no longer serves one context's cached result to another** (#566). The cache key wrote each
  context attribute as its text, so attributes that differ only in type shared a key: `"30"` and `30`, `"true"` and
  `true`, an int and a long, a string and an instant, a null and `"null"`, and lists of each. A provider that targets
  on an attribute's type answered the first context, and the cache then served that answer, labelled `CACHED`, to the
  second. The key now tags every value with its type and encodes lists and structures element by element.
- **A client's status follows the SDK's own state, not just its events** (#563). Two cases went wrong, both with a
  provider shared between domains (a `FeatureFlagRegistry`'s default provider, or one passed to several domains):
  - A second domain's client was reported `Ready` while the shared provider was still initializing for the first,
    because the SDK sends `READY` to every domain bound to a provider as soon as any registration of it returns, and
    a registration that reuses a provider mid-initialization returns at once. Every evaluation through that client
    failed with `ProviderNotReady`. A `READY` now counts only once the SDK reports the provider ready.
  - A client registered on a provider that another domain had already initialized, or that had already failed, got no
    event at all: it stayed `NotReady` for the whole init timeout, and its init watchdog then shut down the provider
    the other domain was still serving. Such a client now takes the provider's state at once.
- **`FeatureFlagRegistry` retries a provider that failed to initialize, and a failed client no longer leaks** (#562).
  The Java SDK reuses a registered provider's state and initializes it only while it is not ready, so after one
  failed `initialize()` every later `getClient` (or `defaultClient`) replayed the error in about a millisecond without
  calling `initialize()` again. The failed client also stayed alive until the registry closed, along with its event
  handlers and its init watchdog, which could later shut down the very provider a retry had brought up. A failed build
  now releases its client at once, and the next attempt runs the provider's `initialize()` again through the SDK's own
  state manager, without shutting the provider down first (an Optimizely provider that owns its client could not come
  back from that). A `PROVIDER_FATAL` failure stays final, and a provider that initialized once and later reported an
  error is left to recover on its own.
- **A provider that can't shut down no longer hangs startup, the init watchdog or `setProvider`** (#561). A provider
  stuck in `initialize()` (an unreachable backend, a lock held by a hung connect) often blocks in `shutdown()` too.
  Three failure paths waited for that `shutdown()` without a bound: a failed sync build never returned, whatever
  `initTimeout` said; the async init watchdog reached `Fatal` but never published its `Error` event or released
  `awaitReady`, and closing the scope hung; and a `setProvider` whose rollback failed never returned. The build and
  `setProvider` now give that shutdown at most `initTimeout` (capped at 15 seconds) and then abandon it; the watchdog
  publishes its event and releases `awaitReady` first, and no longer holds up closing the scope. A test now fails the
  build if lifecycle code calls a provider's `shutdown()` or `initialize()` directly instead of through the bounded
  helpers.
- **A provider value that is missing, or that the flag's type cannot read, fails with `TypeMismatch` instead of killing
  the fiber** (#632). A scalar resolution with no value (a `ProviderEvaluation` built without one, which the SDK passes
  on unchecked), or with a value of another box, was unboxed without a check, so the evaluation died: the caller got a
  defect, the `error` hook stage never ran and `finallyAfter` saw no resolution. The value now goes to the flag type's
  `decode`, as every other value does: one it cannot read (`null`, a `Boolean` for a `Double`) fails the typed tier with
  `TypeMismatch`, an `Option` read is `None`, and the total tier serves the default with error code `TypeMismatch`. A
  number of another box (an `Integer` for a `Double`) is read as that number.
- **Shutting an Optimizely provider down during `initialize()` ends the init at once and leaves it `NOT_READY`** (#646).
  `shutdown()` did not wake an `initialize()` waiting for the datafile, so the init waited out `initWait` (25 s by
  default) and then marked the shut-down provider `ERROR` and retryable. A later `initialize()` then registered a
  handler on the closed client and either waited again or, if a datafile had loaded before the shutdown, reported
  `READY` on a client that no longer polls. The wait now ends at once, the provider stays `NOT_READY`, and a later
  `initialize()` on a factory-built provider fails with "was shut down".
- **A cached read inside a transaction keeps the provider's variant and flag metadata** (#638, spec compliance). A
  read served from the transaction's cache carried `variant = None` and empty flag metadata, so exposure logging and
  `after` hooks keyed on the variant lost it on every read after the first. It is now the first read's resolution
  re-labelled `Cached`.
- **`HoconProvider` answers `FLAG_NOT_FOUND` for a key that is not a HOCON path, instead of throwing** (#643). A key such
  as `flag@v2`, `a:b` or `a..b` made Typesafe Config's `hasPath` throw `BadPath`, which the SDK reported as `GENERAL`:
  a first-match provider chain stopped at it, and under `CircuitBreakerProvider` repeated reads of one such key opened
  the circuit around purely local config. Such a key is now not found, like any absent one; dotted keys still read a
  nested path.
- **The `error` hook stage receives the same `TypeMismatch` expected type as the caller** (#641). For a provider-reported
  `TYPE_MISMATCH`, the hook's error named the resolver's wire type (`Double` for a `Float` flag, `String` for a
  string-backed custom type) while the caller's named the flag's own type; both now name the flag's (`Float`, `Plan`).
- **A provider without a name that reports `ERROR` right after initializing no longer fails the swap** (#629). The
  registration wait counted the SDK's `PROVIDER_READY` only when it named the provider, so for a provider whose metadata
  has no name it read the `ERROR` as a failed `initialize()`, the misread #623 fixed for named providers: the swap rolled
  back onto a provider the SDK had already shut down. A second watch, armed once the registration has bound the
  provider, now counts an unnamed `READY` too.
- **Registering a provider that another domain of the same API already serves, in `ERROR` or `FATAL`, is no longer read
  as a failed initialization** (#630). The SDK reuses that registration and runs no `initialize()`, so the wait saw an
  error with no READY and failed: `setProvider` rolled back, initializing the replaced provider again after the SDK had
  shut it down, and a sync build shut the shared provider down while it served the other domain. `setProvider` now
  succeeds with status `Error` or `Fatal`, and a sync build fails without shutting the provider down.
- **`fromAcquireAsync` no longer shuts the composed stack down twice when its layer is released during the swap**
  (#637). An interrupt landing while the replaced fallback was being shut down failed the swap after the composed stack
  was already serving, and the swap's cleanup shut it down and released the acquired provider; the API's shutdown then
  shut it down again. The swap, including that bounded shutdown, is now uninterruptible. The docs also say that a
  provider the async init watchdog shut down is shut down again by the SDK when the instance shuts down.
- **A transaction's cache no longer serves a cached `String` to a `Boolean` or numeric read of the same key** (#639).
  The cache-hit check relied on the type's decoder, which also accepts `"true"` or `"42"` for an override's sake, so
  inside a transaction such a read was served the string's value with reason `Cached`, where the provider answers
  `TYPE_MISMATCH` outside one. A key read again as another type is now served from the cache only when both reads are
  numeric and the value converts; otherwise the provider answers.
- **An object flag's `Long` member now comes back exact** (#640). The `Value` bridge read every number through
  `Double`, so a derived case class's `Long` field, or a `Map[String, Any]` entry the provider returns as a `Long`, lost
  precision beyond 2^53, even when it was the caller's own default echoed back. A `Long` beyond 2^53 now comes back as
  that exact `Long`; every other number, a smaller `Long` included, is still the `Double` it was. `HoconProvider` now
  sends such a member as a `Long` too, where it sent a `Double`. The context and testing docs no longer say a `Long` loses precision on its
  way to the provider.
- **`StalePolicy.HalfOpen` no longer probes a circuit that failures opened on every state poll** (#644). A `STALE`
  delegate half-opened any open circuit, so one opened by failures let a probe through every `stateCheckInterval`
  (1 second by default) instead of after `resetTimeout`, and a failed probe re-opened it for the next poll to half-open
  again. `HalfOpen` now acts only on a circuit the provider's own signal opened; a failure-opened one waits out
  `resetTimeout`.
- **`CircuitBreakerProvider` no longer forwards the delegate's `READY` while failures keep the circuit open** (#645).
  The event reset only a circuit an event or a poll had opened, but was passed on regardless, so the SDK was told
  `READY` while every evaluation was rejected and was told again when a probe closed the circuit. The `READY` is now
  held until the circuit is closed, and the closing probe's `READY` is the one subscribers see.
- **`CachingProvider` with `contextKeys` no longer serves one Optimizely variable's value for another** (#647).
  `contextKeys` dropped every unlisted attribute from the cache key, `openfeature.variableKey` included, so reading two
  variables of one flag returned the first variable's value for both, with reason `CACHED`. That attribute is now
  always part of the key.

- **A provider is shut down once, not twice, after the init watchdog shut it down** (#697). The provider stayed bound
  and the SDK called its `shutdown()` again at `api.shutdown()`; the registered wrapper now reaches it once per
  initialization.
- **A timed provider call counted as running always reaches the provider** (#707). An interruption, the timeout's or
  the caller's, arriving just after the call was counted could skip the provider while the count stayed; the call now
  runs once counted, as the blocking call would have anyway.
- **A timed call interrupted by its caller no longer leaves a sleeping timer behind** (#708). The timers of the
  evaluation timeout, `fromAcquireAsync`'s construction and initialization timeouts, the registry's re-initialization
  and `awaitReady` kept sleeping until the timeout passed when the caller was interrupted; they now end with it.
- **A `FATAL` the new provider reports during a timed-out swap is applied when the swap's gate drops** (#726). The
  re-read of the slot after a timeout picked up only a late `READY` or `STALE`, so a provider that reported `FATAL`
  while the gate suppressed its events stayed `Error` until its next event; the re-read now applies the slot's state as
  it does after every other outcome, and replays a deferred init watchdog deadline the same way. Found by the
  model-based replay under Tests.

### Tests

- **Specs no longer measure cold-start latency against production bounds** (#789). The provider-status bridge specs wait
  on the READY the bridge publishes instead of polling a clock; the OFREP fault-shape, long-evaluation and auth-failure
  specs raise the evaluation timeout they are not about (the breaker's warm-up request goes straight to the delegate, so
  the breaker does not count it); the hostile-response properties retry once on the contrib's IO error and fail on any
  other `GENERAL`.
- **A TLA+ model of the registry and shared APIs** (#724). `formal/registry/Registry.tla` checks one API shared by
  several instances on several domains: one owner tears the API down, a non-owner's close touches nothing shared,
  every registered provider is shut down exactly once, concurrent `getClient` calls on one domain yield one client,
  and the library never shuts down a provider another domain holds. Five mutants, the bugs these rules exclude, are
  caught; the `tlc` job runs both on every pull request. The per-instance protocol stays `formal/lifecycle`'s, and
  the two READMEs say how the models compose.
- **The proofs download TLAPS from this repository's own prerelease.** Upstream re-publishes its `1.6.0-pre` asset on
  pushes to its main branch, which broke the SHA pin twice in one day. As with the TLC jar, moving to a newer build is
  now a deliberate step.
- **Trace validation has room for its long traces** (#728). Modelling the SDK's late shutdown left a long fixture at the
  300-second limit on CI's runners, where it failed the self-test, and one recorded run undecided. The limit is 900
  seconds for both.
- **The lifecycle model's pull request check uses smaller bounds** (#728). Modelling the SDK's late shutdown as its own step
  tripled the state space, past the job's time limit, so pull requests check `LifecyclePR.cfg` (one provider event) and
  main and manual runs keep the full `Lifecycle.cfg`.
- **The lifecycle model's structural invariants are proved for all sizes** (#727). `LifecycleProofs.tla` proves with TLAPS
  that every variable keeps its type, that a swap and a shutdown never hold the lock together, and that the gate is
  down whenever no swap holds the lock, for any number of providers, swaps, events and evaluations. CI runs the prover
  on every pull request that changes the model. Mutants that break an invariant make the proof fail.
- **A TLA+ model of the ordered event lane** (#725). `formal/lane` models `OrderedEmitter` with the SDK's emitter
  pools and its API lock, in PlusCal. On every pull request TLC checks that the slot follows the order the wrapper
  received the events, that nothing deadlocks, and that no accepted emission is cut off by the lane's close.
  Witnesses keep the documented limits reachable: an unawaited delegate's swapped emissions, and what
  `setProviderAndWait` would do. Mutants show that a lane holding either lock while it waits deadlocks.
- **The lifecycle model checks the evaluation gate** (#721). Evaluations run alongside swaps in `Evaluation.cfg`, on
  every pull request. TLC checks that a returned answer comes from the provider installed when it returns, and never
  while a swap is in flight. Mutants that drop the re-check, or either half of it, are caught. A new hot-swap test
  pins the generation's own job: an evaluation whose provider call outlasts a whole swap is refused, not answered by
  the replaced provider.
- **A TLA+ model of the circuit breaker** (#723). `formal/circuitbreaker` models `CircuitBreaker`'s CAS state machine
  in PlusCal, with each operation split at its `compareAndSet`. On pull requests touching it, TLC checks that at most
  one probe holds the half-open slot, that a stale permit's outcome changes nothing, that each recovery respects why
  the circuit opened, the `stale` flag's rules, and that a dead probe cannot pin the breaker. Eleven mutants are caught.
- **The lifecycle model states that a provider's silent death goes unreported** (#720). `Die`, behind the
  `AllowDeath` constant, lets a provider stop working without emitting anything. `witness.py` checks on every pull
  request that every invariant still holds, and that the instance can then report `Ready` with a dead provider
  installed. The check fails if that becomes unreachable, so the README's account of the gap stays true.
- **A TLA+ model of `CachingProvider`** (#722). `formal/caching` checks invalidation epochs, failed lookups and joiners
  over every order of lookup start, write-back, invalidation and retry, with witnesses for the documented limits and a
  mutant for each bug the design excludes. CI runs all of it, and the model found the retry bug under Fixed.

- **The lifecycle model checks recovery** (#718). `FairSpec` states the fairness the library and the SDK provide (a
  swap's next step and its timeout, a started shutdown, event delivery, acting on a resolved orphan watch), with none
  for providers. `Liveness.cfg` checks five properties under it on every pull request: every swap ends, a started
  shutdown ends, events drain, the status catches up once the instance is idle, and a resolved orphan is settled.
  Three progress mutants make them fail.
- **Lifecycle specs check the end state after every test** (#708). A test aspect fails a lifecycle, swap, shutdown or
  wrapper spec's test that leaves a fiber or thread running, an abandoned call counted, an event bridge attached or an
  orphan left on a closed instance, a shut-down wrapper's event lane running, or a test provider shut down twice in
  one initialization cycle.
- **Every stage of an evaluation is interrupted in a test** (#707). An internal `EvaluationProbe` names eleven points
  of the evaluation path, the steps of "One evaluation, step by step", and `EvaluationInterruptionSpec` holds an
  evaluation at each, then interrupts the caller, lets the timeout elapse where it races the call, or releases it. 23
  named rows check that the caller ends interrupted, `finallyAfter` runs once if the hook stage was entered, the
  provider is entered once if the call started, no abandoned call stays counted, the transaction gains the evaluation
  only if it completed, and nothing leaks.
- **The lifecycle model represents a provider whose `shutdown()` throws or hangs** (#719). What a provider's
  `shutdown()` does is fixed at its registration (`Behaviours`: returns, throws, or hangs past the bound), and every
  shutdown site (the SDK's queued shutdown, a failed rollback's cleanup, an orphan's settle, the teardown) goes through
  one helper that counts the call and records how it ended. Every invariant holds whatever the providers do, the new
  `NoRetryAfterFailure` says a shutdown that threw or timed out is never called again, and the teardown still ends
  (`ShutdownEnds`). `Shutdowns.cfg` and `ShutdownsLiveness.cfg` check it on every pull request; three mutants (a
  teardown without a bound on a hung shutdown; a retry at the scope close; a throw that stops the teardown) are caught.
  The registered wrapper records `ShutdownReturned`, and trace validation checks that the model's teardown shuts down
  no more providers, and no more throwing or hanging, than the run counted, on a fixture recorded with a throwing
  shutdown.
- **Behaviours of the lifecycle model are replayed against the code** (#726). `generate.py` has TLC write random
  behaviours of `Lifecycle.tla`, labelled with the action that produced each state, and `LifecycleReplaySpec` folds
  each one through `LifecycleStep.step`, comparing the record's library variables with the model's after every library
  action and checking that the step refuses a swap, or waits for a queued shutdown, exactly where the model's guards
  say so. CI replays 2000 behaviours on
  every run and 20000 nightly, fails if any library action or named case is never generated, and checks that planted
  bugs fail the replay. Writing it found one fold in the model, now fixed (after a failed rollback the status stays
  `Error` until the reconcile, as in the code), and the timed-out swap's reconcile gap under Fixed.
- **The lifecycle model's preconditions, each enforced or named** (#655, test-only). `formal/lifecycle/README.md`
  classifies every precondition of a library action as enforced by the code or assumed, with what checks each.
  `preconditions.py` deletes each one a recorded run can show and checks that its reject fixture is then accepted, so
  every such precondition has a fixture that exercises it; the `traces` job runs it. Two fixtures were added (a swap
  inside a swap, a swap after shutdown), and the model now lets `shutdown` run after the
  scope has closed, as the code does.
- **A TLA+ model of the provider lifecycle, checked by TLC in CI** (#582, test-only). `formal/lifecycle/Lifecycle.tla`
  models the swap, its rollback, the event bridge, the providers a timed-out swap leaves behind, shutdown and the scope
  close, with the Java SDK as the environment, and TLC checks every interleaving for the initial provider, three swaps
  and two provider events (about 11 million states) against eight invariants. Each of the lifecycle bugs fixed this
  release, put back into the model, breaks one of them. The new `Formal model` workflow runs it when the lifecycle code
  or the model changes, and asks a pull request that changes the code without the model to say why. Writing the model
  found a defect it now records as a known limit: a provider that reports `ERROR` right after a successful
  `initialize()`, before the swap has seen the outcome, makes the swap roll back onto a provider the SDK has already
  shut down (#623).
- **Trace validation of the lifecycle model** (#582, test-only). With `ZOF_TRACE=1`, `LifecycleModelSpec` and
  `LifecycleInterleavingSpec` record the lifecycle probe points of every run, and `formal/lifecycle/validate.py` has
  TLC check that each run's library steps follow an order the TLA+ model allows. The `Formal model` workflow does so on
  `main` and nightly for both suites,
  and on pull requests checks that the checker accepts recorded and hand-written runs and rejects runs the model
  forbids, among them one recorded with shutdown's lock removed. The model now allows a second shutdown call, which the
  recorded runs showed is harmless.
- **The lifecycle model test covers reused provider names, overlapping actions and orphaned providers** (#574,
  test-only). `LifecycleModelSpec` now generates swaps whose provider reuses the replaced provider's name (an
  evaluation's answering provider is told apart by id), events from an already-replaced provider, providers whose
  `initialize()` hangs and then fails or whose `shutdown()` is slow, a reinstall of the provider a timed-out swap
  replaced, and pairs of actions run at once, checked against every order they can take effect in. Every case also
  checks that each provider it created was shut down exactly once. The model now lives in `LifecycleModel`.
- **Wrapper-stack event-order flake pinned** (#666, test-only). `WrapperStackFaultSpec` now also runs the two cases
  its generated property shrank to when an `ERROR` failed to reach the status in CI; the cause, wrappers re-emitting
  through the SDK's unordered pool, is fixed by #700 and caught by `WrapperEmissionOrderSpec`. The comments in
  `WrapperStackFaultSpec` and `EventBridge` now say where the SDK orders events (per event, slot write before handlers)
  and where it does not (across one provider's emissions).
- **OFREP fault shapes as three axes** (#705, test-only). `OfrepFaultShapeSpec` runs every combination of status
  (400, 401, 403, 404, 429, 500, 502, 503), body (OFREP JSON, other JSON, HTML, empty, truncated) and headers
  (`Retry-After`, `Content-Type` JSON or HTML) against a pure table: a 429 or 5xx is a `ProviderError` whatever it
  carries, a 4xx with a JSON body is classified by its status, a 4xx whose body is not JSON is a `ProviderError`, and
  headers change nothing. Through `CircuitBreakerProvider` the circuit opens for all of them but a 400 or 404 with a
  JSON body. With the fix for non-JSON error bodies reverted, a 502 with an HTML body no longer opens the circuit.

### Security

- **Raised Guava to 33.7.2-jre**, closing Dependabot alert #73 (GHSA-xxph-c9ww-hj94, CVE-2026-102554). The OFREP contrib
  provider declares 33.4.8-jre, and WireMock brought 33.5.0-jre into the test classpaths; both are inside the advisory's
  window. A hostile Java serialized stream naming `CompactHashMap`, `CompactHashSet` or `MapMakerInternalMap` forces a
  huge allocation. This library never deserializes Java streams, so an application is exposed only if it runs
  `ObjectInputStream.readObject()` on untrusted data itself. The pin is part of the published `zio-openfeature-ofrep`
  POM, so consumers resolve the patched version too.

## [1.2.1] — 2026-10-28

**A patch release with two fixes. Nothing to change when upgrading:** MiMa is green against 1.2.0 and no public
signature changed.
- **`track` now reaches every provider of a `multiProvider` chain.** In 1.2.0 it was dropped without an error, so
  tracking events sent through a chain never arrived.
- **testkit: `FaultyProvider.release` no longer misses a call that hasn't parked yet**, so `awaitEntered` followed by
  `release` is race-free.

### Fixed

- **`track` reaches the providers of a `multiProvider` chain** (#551). The Java SDK's `MultiProvider` does not
  override `track`, so every tracking event sent through `FeatureFlags.multiProvider` or the default
  `fromAcquireAsync` compose was silently dropped. Each provider in the chain now receives it. If one throws, the
  rest still receive it, and `track` fails with the first error, the others attached as suppressed. A failed `track`
  may already have reached some providers, so retrying it can count the event twice there.
- **`FaultyProvider.release` no longer misses a call that has not parked yet** (#556, testkit). `awaitEntered`
  returns as soon as a call starts, before it reaches its hang, and `release` only opened hangs already parked, so a
  release in between was lost and the call stayed parked until the scope closed. A release now reaches every call
  that entered before it, and `shutdown()` does the same for `HangUntilShutdown`, so `awaitEntered` followed by
  `release` is race-free. This was behind an intermittent `LifecycleModelSpec` failure in CI.

### Dependencies

- **Typesafe `config` 1.4.3 → 1.4.9** in `zio-openfeature-extras`, the only published dependency that moved. Build
  plugins, sbt (1.13.0) and scalafmt (3.11.5) were updated as well; none of them reach the published artifacts.

## [1.2.0] — 2026-10-24

**Contains a security fix.** If you use `zio-openfeature-ofrep`, upgrade. It now pins Jackson 2.22.4, which closes
four advisories in `jackson-core` and `jackson-databind`. Details are under **Security** below.

**A correctness release.** About forty fixes from a full review of the codebase, among them:
- `FeatureFlags.long` now serves values over OFREP and through `multiProvider` chains.
- Factory-built Optimizely providers now send impressions and conversions to Optimizely.
- A provider whose `initialize()` hangs no longer wedges the layer.
- Teardown no longer strands waiters.
- One initialization now delivers exactly one `Ready`.

The testkit gains `FaultyProvider`, per-test flag overrides, a hook recorder, `WrapperLaws` and `DifferentialLaws`.
Underneath: OpenFeature Java SDK 1.23.0, Optimizely SDK 4.6.0, ZIO 2.1.27.

**Upgrading from 1.1.x: recompile, don't just bump the version.** Most call sites compile unchanged. Several
signatures changed binary shape, however, so a caller compiled against 1.1.x that is **not** recompiled fails at run
time with `NoSuchMethodError`. The affected symbols are:
- `FeatureFlagsConfig`'s constructor, `apply` and `copy` (#437);
- `OptimizelyProviderConfig`'s constructor, `apply` and `copy` (#453);
- the OFREP factories' result type (#529).

The first two are listed, with their rationale, in the MiMa filters in `build.sbt`. MiMa cannot see the third, because
the result types erase to `ZIO`/`ZLayer`.

Some changes need more than a recompile:

- **Custom `MultiProviderStrategy.Strategy` implementations.** `evaluate` now takes a `List[FeatureProvider]` instead
  of a name-keyed `Map` (Java SDK 1.23.0).
- **Code that names `OfrepProvider` as an OFREP factory's result.** Change it to `OFREPFeatureProvider`, or reach the
  contrib provider with `.underlying` (#529).
- **`CachingProvider.make` and `CircuitBreakerProvider.make` can now fail** with `InvalidConfiguration` (#451). Widen
  any `UIO` / `ULayer` annotations.
- **Optimizely: factory-built providers now send events** (#453). Set `events = OptimizelyEvents.Disabled` to keep
  the old behaviour.
- **`FeatureFlags.trackedEvents` is empty in production** (#442). Assert on tracking with
  `TestFeatureProvider.trackedEvents` instead.

### Added

- **A model-based property test of the provider lifecycle** (#464). `LifecycleModelSpec` (testkit, test-only)
  generates sequences of swaps (to providers that start, fail, hang or start slowly), provider events, shutdowns,
  interrupted swaps and released hangs, runs them against a real `FeatureFlags` built with `FaultyProvider`s, and checks
  after every step that the status, `providerMetadata` and evaluations match a model written from the documented
  lifecycle; at the end the scope must close within 5 s and leave no fiber or non-daemon thread. 25 sequences on every
  PR, 300 weekly in the new `Property tests` workflow (`LIFECYCLE_MODEL_SAMPLES`). With the #434 fix reverted it
  finds an interrupted swap left `NotReady`; that sequence is the first `regressions` example.
- **`FaultyProvider` in the testkit** (#463): wraps any provider (or a fresh `TestFeatureProvider`) and applies a
  scripted `Fault` per `Op`, one per call with the last repeating: `Throw`, `Delay`, `HangUntilReleased` (an
  `initialize()` that ignores `shutdown()`), `HangUntilShutdown` and `Emit`. It records every call (`calls`,
  `awaitEntered`), and `FaultyProvider.scoped` releases any hang still parked when the scope closes. `Op` covers every
  `FeatureProvider`/`EventProvider` method but `emit*`, and a reflective test fails if the SDK adds one. The #433,
  #434 and #435 lifecycle scenarios are re-expressed with it in the testkit, and extras' tests now use it (extras
  depends on testkit for tests only). See "Fault injection" on the testkit page.

- **Weekly mutation testing of core** (#468): stryker4s via the new `Mutation testing` workflow (scheduled and
  manual), with its report as a build artifact. Informational only: never runs on a pull request and never fails the
  build. Locally, `core/stryker`; see the development guide.
- **`provider-fault-tests`, a local-only chaos suite for the real providers** (#470). The OFREP and Optimizely
  providers run through rift-scala's in-process TLS intercept proxy while the network rejects credentials, answers
  `503`/`429`, resets the connection, stalls, or returns a truncated or non-JSON body, and the suite asserts the
  library's outcome: a typed error or the fallback's answer, in bounded time, with a bounded shutdown. Run it with
  `sbt providerFaultTests/test` on JDK 22+. It is not in the root aggregate and CI only compiles it. The rift code on
  the "Testing real providers" page now comes from this module, so it is compiled with the docs.
- **Concurrency property tests** (#465) for hook-data isolation (#438), circuit-breaker epochs (#447) and cache
  invalidation (#449), plus a generated swap/evaluate schedule in the hot-swap stress spec. Test-only.
- Hostile-input property sweeps (Long beyond 2^53, NaN/Infinity/-0.0, emoji and control-character keys, nulls, deep and large structures) through value/context conversion, tracking conversion, OFREP response decoding and the Optimizely context transformer (#469).
- **`CachingProvider.scoped` and `CircuitBreakerProvider.scoped`, and config validation for both wrappers** (#451).
  `scoped(underlying, config)` is `make` plus a finalizer that shuts the wrapper (and so the wrapped provider) down,
  bounded and logged on failure; use `ZLayer.scoped(...)` for a layer. Every constructor now checks the config:
  `failureThreshold` and `halfOpenMaxCalls` at least 1, `resetTimeout`, `evaluationTimeout` and `probeTimeout` greater
  than zero (`Duration.Infinity` legal), `stateCheckInterval` zero or more, `maxEntries` at least 1, `ttl` greater
  than zero (`Duration.Infinity` legal). Before, a zero `evaluationTimeout` failed every call, a non-positive
  `maxEntries` cached nothing, and a negative `ttl` or `resetTimeout` expired at once. The unsafe `apply`
  constructors, including the standalone `CircuitBreaker.apply`, throw `IllegalArgumentException`. Both wrappers'
  `shutdown()` is now idempotent, so a wrapper that is scoped and registered with `FeatureFlags` shuts its delegate
  down once.
- **Per-test flag overrides and a hook recorder in the testkit** (#458). `TestFeatureProvider.withFlags(Flag := v)`,
  `withFlags(map)`, `withFlag(flag, v)` and `withFlag(key, v)` are test aspects that pin flags for one test and
  restore each key afterwards (or remove it if it was absent), so they nest and leave other keys alone.
  `RecordingHook.make()` is a `FeatureHook` that records every stage call (`HookCall.Before`/`After`/`Error`/`Finally`,
  with the full `HookContext` and hints) for assertions. See "Per-test flag overrides" and "Recording hook calls" on
  the testkit page.
- **A cap on abandoned provider calls** (#437). A timed-out evaluation abandons its provider call, which keeps a thread
  of ZIO's unbounded blocking pool until the provider returns, so a hung provider used to park one more thread per
  timeout. Each instance now counts the abandoned calls still running and, at `FeatureFlags.DefaultMaxAbandonedCalls`
  (256), fails timed evaluations fast with `ProviderError` wrapping a `RejectedExecutionException` without calling the
  provider, logging one rate-limited warning; the `*OrDefault` calls keep serving defaults and evaluations resume as
  the abandoned calls return. Healthy traffic never reaches the cap, and untimed evaluations are never gated.
  Configure it with `FeatureFlagsConfig.withMaxAbandonedCalls(n)` or `fromAcquireAsync`'s new trailing
  `maxAbandonedCalls`; `Int.MaxValue` disables it. The evaluation-timeout docs now spell out the per-timeout thread
  cost and recommend `CircuitBreakerProvider` for remote providers.
- **`WireType` and `FlagType.wire`** (#439). Evaluation now dispatches on a typed `WireType` (`Boolean`, `String`,
  `Int`, `Long`, `Float`, `Double`, `Object`) instead of the free-form `wireType` string. The built-ins, `mapped`,
  derived instances and `Option` set it themselves; a custom instance overrides `wire`. An instance that still
  overrides `wireType` keeps working, and its name is now matched ignoring case, so `"string"` selects the string
  resolver instead of silently falling to the object path.
- **`WrapperLaws.delegation` in the testkit** (#466): checks that a provider wrapper passes every `FeatureProvider`
  call on. One test per `Op`: the method is called on the wrapper with distinctive arguments and the wrapped
  `FaultyProvider` must record the same call with equal arguments, both `initialize` overloads included. Ops the
  wrapper answers itself go in `handledByWrapper` with a reason, and an entry that is no longer needed fails. The
  extras wrappers and `CachingReasonProvider` now run it on 2.13 and 3, replacing the Scala-3-only reflection specs,
  which could not see a missing default-method override. `FaultyProvider.Call` now records the call's arguments. See
  "Checking your own wrapper" on the testkit page.
- **`DifferentialLaws` in the testkit: compare a provider against `TestFeatureProvider`** (#467). It generates flag
  sets over every wire type (hostile strings, `Long`s beyond the `Int` range, NaN/-0.0, nested objects) plus a fixed
  corpus of edge cases, reads every key and an absent one through every typed accessor, evaluates both providers
  through `FeatureFlags`, and compares value, reason class (`Served`/`Default`/`Error`) and error code. Every
  difference must match a `Deviation` that gives its reason, and a deviation that matched nothing fails as stale.
  `agreesWithTestkit` is the `Spec`; `compare` returns the report. `HoconProvider` and `EnvVarProvider` now run
  against it in PR CI, with their deviations listed. See "Comparing a provider against the testkit" on the testkit
  page.
- **The OFREP provider runs against `DifferentialLaws`** (#526). `OfrepDifferentialSpec` serves each generated flag
  set from an in-process WireMock stub in the OFREP wire format and reads it through the real contrib client, in PR
  CI. Its deviations are JSON's limits (no NaN/Infinity, untyped numbers) and one upstream behaviour: contrib 0.0.2
  does not override `getLongEvaluation`, so a long read of a JSON integer is `TYPE_MISMATCH`. ofrep depends on
  testkit for tests only.

### Changed

- **The OFREP factories return `OFREPFeatureProvider`** (#529). `OFREPProvider.make`, `scoped` and `layer` (every
  overload) now yield `OFREPFeatureProvider`, a `FeatureProvider` wrapping the contrib `OfrepProvider` that adds the
  `getLongEvaluation` the contrib one lacks. Code that names `OfrepProvider` as the result type changes it to
  `OFREPFeatureProvider`, or reaches the contrib instance with `.underlying`. Code compiled against an earlier release
  must be recompiled: the result types erase to `ZIO`/`ZLayer`, so MiMa reports nothing, but a compiled caller that
  casts the result to `OfrepProvider` fails at run time. The deprecated `apply`/`fromOptions` are unchanged.
- **`CachingProvider.make` and `CircuitBreakerProvider.make` can fail** (#451). They return
  `IO[FeatureFlagError.InvalidConfiguration, _]` instead of `UIO`, the same as the OFREP and Optimizely `make`, failing
  with a message naming each invalid field (`CircuitBreakerProviderConfig.failureThreshold must be >= 1, got 0`).
  Binary-compatible; code that annotates the result as `UIO`/`ULayer`, or a layer error type as `Throwable`, widens
  it to include `FeatureFlagError`.
- **`FeatureFlagsConfig` has a new last field, `maxAbandonedCalls`** (#437), so its constructor, `apply` and `copy`
  changed binary signature: code compiled against an earlier release must be recompiled (source is unaffected, apart
  from positional patterns on it). A value below 1 now throws `IllegalArgumentException` at construction. A timed
  evaluation can now fail with `ProviderError(RejectedExecutionException)` when the cap is reached.

- **Tuning defaults are named** (#462). The circuit breaker, cache, construction-retry, event-hub, polling and
  watchdog defaults now come from named constants instead of literals at the call sites; no value changed. Public:
  `CircuitBreaker.DefaultFailureThreshold`/`DefaultResetTimeout`/`DefaultHalfOpenMaxCalls`/`DefaultProbeTimeout`
  (shared by both breaker configs, so they cannot drift), `CircuitBreakerProvider.DefaultEvaluationTimeout`/
  `DefaultStateCheckInterval`, `CachingProvider.DefaultMaxEntries`/`DefaultTtl`, `FeatureFlags.DefaultConstructionRetry`
  and `TestFeatureProvider.DefaultInitDelay`.
- **`clearApiHooks` warns on a `Shared` instance** (#472). The API is shared, so the call clears the API-level hooks of
  every sibling client; from an instance that does not own the API it now logs one warning saying so (an `Owned`
  instance logs nothing). Behaviour is unchanged. The scaladoc of `addApiHook`, `clearApiHooks`, the `on*` handlers
  (run the canceller, or scope it with `acquireRelease`) and `FeatureHook.logging` (`after` logs at Info) is sharper,
  and the events page shows how to scope a handler.
  Also fixed: a handler registered inside `ZIO.acquireRelease`'s acquire could never be cancelled (the canceller hung),
  because its fiber inherited the uninterruptible region; handler fibers are now always interruptible.
- **Optimizely SDK 4.6.0** (from 4.2.2, #474), with CMAB support. Factory-built providers now wire Optimizely's CMAB
  service: without it, a CMAB experiment served a placeholder `"$"` variation reported as `TARGETING_MATCH`, and
  every client build logged a WARN. A CMAB decision that cannot be fetched is now an `ERROR` evaluation (`GENERAL`)
  rather than a silent default. On a cache miss a CMAB decision is a blocking network call (10s, one retry by default).
  The bump also removes a latent crash: 4.2.2's event serializer reads a Jackson field that the jackson-databind this
  module ships no longer has, which would have failed the first real event dispatch.
- **Behaviour change: factory-built Optimizely providers now send events to Optimizely** (#453). Providers from
  `OptimizelyProvider.make`/`scoped`/`layer` built their client without an event processor, so the SDK dropped every
  impression and every `track` conversion: experiments showed zero visitors. They now batch events and send them to
  `logx.optimizely.com`, as the SDK's own default factory does. An event carries the targeting key as the visitor
  id, the audience attributes derived from the evaluation context, and the decision or conversion. To keep the old
  behaviour, set `events = OptimizelyEvents.Disabled` on `OptimizelyProviderConfig`; `OptimizelyEvents.Batched` tunes
  the batch size, flush interval and shutdown wait (at most 4 s, so shutdown stays within its 10 s bound). Providers
  from `fromOptimizelyClient` are unchanged. **Recompile, don't just bump the version:** `events` is a new field of
  `OptimizelyProviderConfig`, which is source compatible but removes the six-argument constructor, `apply` and `copy`,
  so code compiled against an earlier release fails with `NoSuchMethodError`.
- **Production instances no longer keep tracked events** (#442). Every instance recorded the last 1000 `track` calls
  with their fully merged evaluation contexts — often personal data — for `FeatureFlags.trackedEvents`, a test
  helper. Only testkit-built instances record now. Assert on tracking with the new `TestFeatureProvider.trackedEvents`
  (and `clearTrackedEvents`), which lists what the provider actually received.
- **ZIO 2.1.27, Scala 3.3.8 / 2.13.18, zio-cache 0.2.8** (from 2.1.14, 3.3.4 / 2.13.16, 0.2.3; #475). These are now
  the minimum versions consumers resolve to. The bump brings upstream fixes on paths this library runs on every
  evaluation: a hang when an interrupt hits `raceFibersWith` (behind `timeoutFail`), `Queue#take` losing items on
  interrupt (event-hub consumers), and zio-cache's concurrent-`get` deadlock and expired-entry hits. zio-cache stays on
  the 0.2 line: 0.3.0 is built with a Scala 3 compiler a 3.3 build cannot read and ships Java 17 bytecode.
- **Layers no longer ask for a `Scope`** (#443). Every `FeatureFlags` factory, `FeatureFlagRegistry.fromProvider` and
  the testkit layers were typed `ZLayer[Scope, …]`, although they build with `ZLayer.scoped`, which owns the layer's
  scope; so callers had to supply `Scope.default` for nothing. They are now `ZLayer[Any, …]` (`URLayer[Any, …]` for
  `fromAcquireAsync`); lifetimes are unchanged, still bound to the layer. Existing code keeps compiling, and
  `Scope.default >>> layer` still works. One catch: `provide(Scope.default, FeatureFlags.fromProvider(p))`, when
  nothing else needs the `Scope`, now draws ZIO's "unused layer" warning, which fails builds that use `-Werror` — drop
  the `Scope.default`. Binary compatible.
- **API tidy-ups** (#444):
  - `EvaluationOptions` (per-call hooks, hints, timeout) can now be passed to every `*OrDefault`, `valueOrDefault` and
    `value`, including the `FlagDef` forms, not only to `*Details` and `resolveOrDefault`.
  - `EvaluationContext.builder` takes `Long` and `java.time.Instant` attributes.
  - An `on(...)` registration reports the provider that is current when it runs, not when the effect was built.
  - Unreadable provider event metadata is logged instead of silently dropped (the event is still delivered).
  - A typed error built from a provider-reported code (`PARSE_ERROR`, `GENERAL`) carries the provider's message in a
    stackless cause instead of a stack trace pointing into this library.
- **The documentation site moved to MkDocs Material and was rewritten.** Every page was checked against the code and
  simplified, new pages cover evaluation, provider lifecycle and events, and OFREP, and animations show how an
  evaluation, context, hooks, transactions and providers work. Every code sample on the site is now compiled and,
  where it can run on its own, tested by the new `examplesDocs` project, which replaces `examplesTypedFlags`. Page
  URLs are unchanged.

- **OpenFeature Java SDK 1.23.0** (from 1.22.1, #423). Three behaviour changes reach this library:
  - **A `MultiProvider` keeps same-named providers.** Two chain members reporting the same metadata name both take
    part, in order; earlier SDKs kept only the last. Chains that relied on the collapse now consult every member.
  - **Chain members' own provider hooks run**, once for each member the strategy consults. They see the caller's
    client metadata, except behind a `CircuitBreakerProvider` with a finite `evaluationTimeout` wrapped around the
    whole chain: the timeout evaluates on another thread, so the hooks see the SDK's fallback domain
    `"multiprovider"` (see #427 under Fixed).
  - **Provider-emitted error events carry their error code.** `ProviderEvent.Error` now has the code, and a provider
    emitting `PROVIDER_FATAL` moves the status to `Fatal`, which stops further evaluations; earlier SDKs dropped the
    code, so it read as a recoverable `Error`.
- **Breaking for custom `MultiProviderStrategy.Strategy` implementations.** The alias re-exports the SDK interface,
  whose `evaluate` now takes a `List[FeatureProvider]` instead of a name-keyed `Map`, and
  `MultiProviderMetadata.getOriginalMetadata` returns a `List`. Implementations must be updated and recompiled. This
  library's own bytecode is unchanged (MiMa green); the built-in `firstMatch` / `firstSuccessful` are unaffected.
- **CI tests every published module on JDK 25** as well as 17 and 21, on both Scala versions (#424). JDK 25 was green before;
  it was just untested outside the zio-bdd conformance job. On Scala 3 it prints a `sun.misc.Unsafe` deprecation
  warning from the Scala 3.3 standard library (`scala.runtime.LazyVals`), not from this library.
- **`Option[A]` over a scalar `A` is resolved through `A`'s resolver** (#439). `value[Option[String]]` against a string
  flag used to call the provider's object method, so a provider that checks types answered `TYPE_MISMATCH`; it now
  reaches the string method and reads `Some(value)`. A `None` default is sent as `A`'s zero (`false`, `""`, `0`, a
  derived enum's first case) and reads back as `None` when the provider answers with an error code, or with reason
  `DEFAULT`, `DISABLED` or `ERROR` and that zero. A provider that serves exactly the zero with one of those reasons
  therefore reads as `None`. `List[A]` stays on the object path. Two behaviour notes: `FlagValueType.fromFlagType` for
  `Option[String]` is now `String` rather than `Object`, so hooks scoped by type see these evaluations; and the
  provider getter called for an `Option` flag changes, which is visible to provider-level hooks and test doubles.
- **An OFREP object flag whose JSON has a key with an unpaired UTF-16 surrogate now resolves to `PARSE_ERROR`** with
  the caller's default (#534). Jackson 2.22.4 rejects a lone `\uXXXX` surrogate escape in a field name (jackson-core
  #1683); 2.22.3 accepted it. Such a key is malformed UTF-16 that no conforming server emits. Well-formed keys,
  including non-BMP characters, are unaffected, and string values with lone surrogates still decode.

### Deprecated

- **`FeatureFlagError.EmptyFlagVariables`** (#444). No module has ever raised it; it stays for binary compatibility.
- **`FeatureFlags.trackedEvents`, in favour of `TestFeatureProvider.trackedEvents`** (#442). It is empty on production
  instances.
- **Standalone `CircuitBreaker(config)`** (#461). It is the engine behind `CircuitBreakerProvider`, whose gate
  result is internal and still changing; use `CircuitBreakerProvider`. Also documented, without code changes: the
  `Reconnecting` event type is reserved (the Java SDK never emits it, so `on(Reconnecting, …)` never fires), and
  `FlagValueType` mirrors the provider resolver called, so a hook scoped to `Double` also sees `Float` flags. A client
  `version` set without a domain is now passed to the SDK client too, through a single `getClient` call.

- **`FeatureFlagError.isRecoverable`, in favour of `isFlagError`** (#440). It is true for flag-scoped evaluation errors
  (missing flag, wrong type, unparsable value, bad context), which has nothing to do with retrying or with
  `ProviderStatus.isRecoverable`. The behaviour is unchanged.
- **`FlagType.wireType`, in favour of `wire`** (#439). Its default is still `typeName`, and it is read only through
  `wire`'s default.

### Fixed

- **`FeatureFlags.long` serves OFREP flags** (#529). The contrib OFREP provider does not override
  `getLongEvaluation`, so the SDK answered long reads from its double resolver, which accepts only JSON decimals:
  every integer flag came back `TYPE_MISMATCH`, and `2.0` was served as `2`. `OFREPFeatureProvider` resolves long
  reads through the object resolver: a JSON integer in the `Long` range is served exactly, anything else (`2.0`, a
  string, an integer beyond `Long`) is `TYPE_MISMATCH` with the default, and server errors keep their codes.
- **One provider initialization delivers one `Ready`** (#531). The event bridge was attached after the provider
  initialized, so the SDK's post-init `PROVIDER_READY` and its replay for an already-ready provider could both reach
  it, in either order: `on(Ready)` handlers and `events` subscribers could see a duplicate `Ready`, and the testkit's
  `layer` / `layerFrom` let that late `Ready` overwrite a `setStatus` made right after the build. The bridge is now
  attached before the provider is registered (sync and async builds, and so registry clients), and removed when
  initialization fails.
- **Scala Steward can open pull requests again** (#473). Every scheduled run had failed with a 403, because this
  repository does not let GitHub Actions create pull requests. The workflow now authenticates with a fine-grained
  `SCALA_STEWARD_TOKEN`, so its PRs also run CI. A new `.scala-steward.conf` keeps zio-cache on 0.2.x and Scala 3 on
  the 3.3 LTS line.
- **Long flags read through `multiProvider` use each provider's long getter** (#533). The Java SDK's `MultiProvider`
  has no `getLongEvaluation`, so a long read went through each child's double getter, which this library's providers
  answer with `TYPE_MISMATCH` for integer values: `firstSuccessful` served the fallback's value, and `firstMatch`
  failed. `FeatureFlags.multiProvider` and `fromAcquireAsync`'s default compose now build a `MultiProvider` subclass
  whose long reads run the strategy over each child's `getLongEvaluation`, exact across the `Long` range, with the
  child's provider hooks seeing `FlagValueType.LONG` and the caller's client metadata. A `MultiProvider` built
  directly with `new MultiProvider(...)` keeps the SDK behaviour.
- **A custom `FlagType` named `"Object"` runs its own `decode`** (#439). The object path's raw-map shortcut was chosen
  by `typeName == "Object"`, so `FlagType.from("Object", ...)` either failed with a `ProviderError` wrapping a
  `ClassCastException` (a non-`Map` default) or served the raw map past the user's `decode` (a `Map` default). Only the
  built-in `Map[String, Any]` instance takes that shortcut now.
- **`OptimizelyFeatureProvider` sends `track` calls to Optimizely** (#454). It did not implement `track`, so every call
  fell through to the SDK's no-op default and no conversion was ever recorded, whichever client the provider wrapped.
  A call now becomes a conversion for the context's user, with the details' attributes as event tags and the details'
  `value` as the `value` tag. It fails, rather than silently doing nothing, when the provider is not ready, the context
  has no targeting key, or the datafile has no such event.
- **Optimizely: a datafile that never loads is reported as such** (#455). `initialize()` first called
  `optimizely.isValid`, which blocks up to the SDK's blocking timeout while no datafile has loaded; added to `initWait`
  that outlasted the `FeatureFlags` init timeout, so the caller saw a generic timeout instead of "datafile did not load
  … check the SDK key and network reachability". A factory-built provider now reads its config manager's cache, and
  `OptimizelyProvider.DefaultInitWait` drops from 30 s to 25 s so it fires before the 30 s `initTimeout`. The redundant
  `start()` that logged a WARN on every init is gone, and the docs no longer claim construction makes no network
  calls: the SDK starts fetching the datafile then.
- **`HoconProvider` no longer changes a number to fit the getter** (#467). Typesafe Config's `getInt`/`getLong`
  truncated `1.5` to `1`, saturated `1e300` to `Long.MaxValue` and read `NaN` as `0`, and `getDouble` rounded a long
  beyond 2^53. Each is now `TYPE_MISMATCH`; an exact conversion (`2.0` as an int, `7` as a double) is still served. A
  long beyond the int range read as an int is `TYPE_MISMATCH` rather than `PARSE_ERROR`. Found by the new
  differential check.
- **`TestFeatureProvider` answers like a real provider** (#457). A key-based value read as another type was coerced:
  a `Long` read as `int` was truncated (`5000000000L` became `705032704`), anything read as `string` was its
  `toString`, numeric strings were parsed, and a non-`Boolean` read as `boolean` failed with `GENERAL`. The scalar
  getters are now strict: a value is served only when its type is exactly the one read, with no widening (an `Int` read
  as `long` or `double` is a mismatch too), and anything else is `TYPE_MISMATCH` with your default. Typed fixtures
  already store the right type; a test that stored `42` for a `long` flag must now store `42L`. Also fixed: an
  evaluation failed by a simulated failure is now recorded (`wasEvaluated`, `evaluationCount`), since the provider was
  asked; `layerFrom` waits for the SDK's initial ready event as `layer` does, so a `setStatus` right after the build is
  no longer overwritten; and the behaviour aspects restore the settings they found instead of the defaults, so a
  test-level aspect no longer wipes a suite-level one, and `withFailureProbability` clamps (NaN to 0) like
  `setFailureProbability`.
- **An `EvaluationContext` round-trips through the SDK unchanged, and an attribute can no longer clobber the targeting
  key** (#497). The SDK stores the targeting key as the attribute `targetingKey`, so a context read back from it
  (hooks, `TestFeatureProvider.evaluations`) carried the key twice, and an attribute of that name overwrote the
  targeting key on the way out. `targetingKey` is now a reserved attribute name: an explicit `targetingKey` wins over
  the attribute; with none set, a string attribute of that name becomes the key (as before) and a non-string one is
  dropped; and the attribute is never read back.
- **Optimizely: a variable of the wrong type is a `TYPE_MISMATCH`, not your default** (#456). Reading a string
  variable as `int` returned the default with reason `DEFAULT`, a double read as `int` was truncated, the string
  `"42"` was parsed, and an integer beyond `int` range could not be read as `long` at all. Conversions are now strict
  and lossless: an absent variable still serves the default (`DEFAULT`), a present one of another type fails on the
  typed tier with `TypeMismatch` (the total tier still serves the default), and integers widen exactly to `long` and
  `double`.
- **A `-0.0` context attribute keeps its sign** (#469). Converting a context back from the OpenFeature SDK treated
  `-0.0` as the whole number `0` and returned `IntValue(0)`. Found by the new hostile-input sweeps.
- **A `Long` context attribute beyond the `int` range keeps its exact value** (#471). It was sent to the OpenFeature
  SDK as a `Double`, so anything beyond 2^53 was rounded, and a `Long` arriving from the SDK (hook contexts,
  transactions) was read back through a `Double` the same way. Both directions now carry `java.lang.Long`; int-range
  values still go as `Integer` (#249).
- **OFREP 401/403 responses fail the typed tier with `Unauthorized`** (#498). The contrib provider does not throw on an
  auth failure: it returns a `GENERAL` evaluation error with the message "authentication/authorization error for
  flag: ...", which core mapped to `ProviderError`. A `GENERAL` error whose message names an auth failure (a standalone
  `401`/`403`, `unauthorized`, `forbidden`, or that literal) is now `Unauthorized`, with a `cause` carrying the message,
  on the typed tier and in the `error` hook stage. The resolution's error code stays `General`.
- **`CachingProvider` and `CircuitBreakerProvider` release their event plumbing properly** (#450). Their `shutdown`
  never called `EventProvider.shutdown`, so each wrapper's event emitter kept running and could still dispatch
  afterwards. And a wrapper whose attach to the delegate failed (the delegate already belonged to another wrapper)
  still detached the delegate on `shutdown`, cutting off the wrapper that owned it. Both now share one event-channel
  helper that records an attachment only once it succeeds, and `shutdown` ends with `EventProvider.shutdown`.
- **Interrupting `setProvider` mid-swap no longer leaves the status stuck at `NotReady`** (#434). An interrupt that
  arrived while the new provider was initializing skipped both the success signal and the rollback: the new provider
  could end up bound and ready while every typed evaluation failed. A started swap now runs to its outcome (success,
  or rollback, or the timed-out `Error` of #433) before the interrupt takes effect — bounded by the init timeout.
  Waiting for an earlier swap to finish stays interruptible.
- **`fromAcquireAsync` no longer fails evaluations while it swaps the real provider in** (#512). The swap went through
  `setProvider`, so for as long as the real provider's `initialize()` ran (the first datafile fetch or probe, up to
  `initTimeout`) the status was `NotReady` and every typed evaluation failed with `ProviderNotReady`, although the
  factory promises fallback answers until the swap. The SDK now sees one provider for the life of the layer, an
  internal switch that delegates to the fallback; the composed stack is initialized off to the side and the switch
  routes to it once that succeeds, so the status stays `Ready` and the fallback answers throughout. A failed or
  timed-out initialization leaves the first fallback serving (no fallback re-registration), and a `setProvider` before
  the switch wins, with the state `Failed`. The composed stack's events reach handlers and status through the switch.
- **Circuit breaker: stale outcomes and polled `READY` no longer reset the circuit** (#447).
  - A call admitted in one circuit state could record its outcome in a later one: a slow call admitted while closed
    could close a half-open circuit while the real probe was still running, or free the probe slot so two probes ran
    at once. Outcomes now only count in the state that admitted the call.
  - `CircuitBreakerProvider` reset a circuit that a delegate's `PROVIDER_ERROR` event had opened as soon as its next
    `getState()` poll said `READY`, and since SDK 1.22 that poll says `READY` unless the provider overrides it. A
    polled `READY` now only closes a circuit that a poll opened; an event-driven trip closes on an event `READY` or
    after `resetTimeout` and a successful probe. The same now holds for the trip a failed `initialize` causes, which
    the next poll used to undo.
- **`IntegerWideningLongProvider` reads longs beyond `Int` range** (#452). It picked the integer resolver from the
  caller's default, so a flag stored as `5_000_000_000` read with default `0L` failed with `TYPE_MISMATCH` (or was
  narrowed, depending on the provider). A `TYPE_MISMATCH` from the integer path now retries on the long path.
- **`FeatureFlagError.classify` reads the HTTP status instead of trusting the exception's name** (#440). Any class
  named `*HttpResponseException` was reported as `Unauthorized`, so a 503 from such a client looked like a bad SDK key.
  An exception with a `getStatusCode`/`statusCode` accessor is now classified by its status (401/403 → `Unauthorized`,
  anything else → `ProviderError`). `Unauthorized` produced by `classify` now keeps the original exception as its
  `cause` (new `FeatureFlagError.unauthorized(reason, cause)`; `Unauthorized(reason)` patterns are unchanged).
- **Teardown no longer strands waiters** (#435). Closing the layer's scope now shuts the event hub, so `events`
  consumers and event-handler fibers end with it instead of waiting forever; `awaitReady()` returns at once on an
  instance that is shutting down or shut down; and an interrupted `shutdown` still runs to the terminal `NotReady`
  instead of leaving `ShuttingDown` and a half torn-down API.
- **Tracking attributes are sent by type, and an unsupported one fails `track`** (#441). An `AttributeValue` attribute
  (and any type the converter did not know, including one nested in a `List`/`Map`) was sent as its `toString`, so
  `withAttribute("plan", AttributeValue.string("pro"))` arrived as `"StringValue(pro)"`. `AttributeValue`s, `Option`s
  and SDK `Value`s now convert properly, longs beyond `Int` range keep full precision, and any other type makes `track`
  fail with `FeatureFlagError.InvalidContext` naming the attribute — nothing is sent or recorded. **Behaviour change:**
  types that used to be sent as their `toString` now fail, among them `Short`, `Byte`, `BigDecimal`, `UUID` and
  collections other than `List`/`Map` (`Vector`, `Seq`, `Set`, Java collections); convert them before tracking. A long
  inside a `List`/`Map` that fits in an `Int` is now sent as an integer, as a top-level one already was.
- **`CircuitBreakerProvider` now trips on providers that return error codes instead of throwing** (#446). Any returned
  evaluation counted as a success, so a delegate that reports network failures as `errorCode = GENERAL` — the OFREP
  provider does — kept the circuit closed through a full outage, and a returned `FLAG_NOT_FOUND` could close a
  half-open circuit. Returned codes are now classified like thrown errors: `GENERAL`, `PROVIDER_NOT_READY` and
  `PROVIDER_FATAL` count as failures, application codes only prove the provider is reachable. The evaluation itself is
  still returned unchanged.
- **`DeferredProvider` forwards `track` and refuses to start after `shutdown`** (#448). `track` fell through to the
  SDK's no-op default, so tracking events never reached the wrapped provider; and `initialize` on a shut-down instance
  returned normally, so the SDK reported it ready while it answered `PROVIDER_NOT_READY` forever. It now throws
  `FatalError`, as it does after a failed start or when `shutdown` overtakes the construction. The wrapper-completeness test could not see the missing `track`, because Scala emits a synthetic
  forwarder for every inherited Java default method; it now ignores those.
- **`CachingProvider` no longer re-caches a stale value after invalidation** (#449). zio-cache stores a finished lookup
  unconditionally, so an evaluation already in flight when `invalidateAll` ran — or when the delegate reported a
  configuration change — wrote the pre-change value back, and it was served as `CACHED` for the rest of the TTL.
  Cache keys now carry an invalidation epoch, so such a late write lands under a key no later evaluation reads.
- **Hooks inside `FeatureHook.compose` no longer share `HookData` across evaluations** (#438, spec 4.3.2). A
  composite kept one `HookData` per inner hook for its whole lifetime, so a composite registered once (for example
  `addHook(compose(List(logging, metrics)))`) let concurrent evaluations overwrite each other's data, which made the
  timing hooks report wrong durations. The same hook instance listed twice, in a composite or via two `addHook` calls,
  also shared one `HookData`. Each inner hook now gets its own `HookData` per evaluation, keyed by its position.
- **Event handlers no longer inherit the registering fiber's transaction or context** (#436). A handler registered
  inside `transaction(...)` kept applying that transaction's overrides on every later event, and kept recording into
  its long-finished state; one registered inside `withContext(...)` kept that context. Handlers, including the
  immediate call for a provider already in the event's state, now run without either. Other `FiberRef`s, such as log
  annotations, are still inherited.
- **A provider whose `initialize()` never returns no longer wedges the layer** (#433). Registration used the Java
  SDK's `setProviderAndWait`, which holds the API write lock for the whole of `initialize()`:
  - `setProvider` had no time limit at all, so a hanging provider kept the swap — and status `NotReady` — forever.
    It is now bounded by the layer's `initTimeout`; on timeout it fails with `ProviderInitializationFailed`
    (wrapping a `TimeoutException`) and status becomes `Error`. A timed-out swap is not rolled back: the new provider
    stays registered and status recovers to `Ready` if it finishes initializing later. The previous provider is not
    restored, because the SDK would shut it down if the new one became ready later. A swap whose `initialize()`
    throws still rolls back as before. `fromAcquireAsync`, whose real provider initializes inside that swap, recovers
    from a timeout by swapping in a fresh fallback.
  - The sync layer build did time out, but closing its scope then blocked in `api.shutdown()` on the lock still held
    by the stuck `initialize()`, hanging application shutdown.

  Providers are now registered with the non-blocking `setProvider` and their outcome awaited with a bound, so the lock
  is never held across `initialize()`. The scope-close `api.shutdown()` is itself bounded (15s, then a warning). One
  visible difference: an init failure now carries the provider's message in a `GeneralError` (or `FatalError` for a
  FATAL outcome) rather than the original exception instance, because the SDK's non-blocking path reports only the
  message.
- **`zio-openfeature-optimizely` now depends on `jackson-databind` at compile scope** (#431). The Optimizely SDK
  needs a JSON parser and declares none, and this module shipped Jackson only to its own tests, so a consumer that
  added just this module had no parser. The SDK's first datafile fetch then died on its poller thread with an
  unlogged `ExceptionInInitializerError` (the SDK catches `Exception`, not `Error`), polling stopped, and
  `initialize()` timed out blaming the SDK key or network. `OptimizelyProvider.make` now also fails with
  `InvalidConfiguration` naming the missing parser if one is excluded, and CI checks the published POM for a parser.
- **`CachingProvider` evaluates a cache miss on the calling thread**, and **`CircuitBreakerProvider` does too when
  `evaluationTimeout = Duration.Infinity`** (#427). Members of a wrapped `MultiProvider` chain now see the caller's
  client metadata and hook hints in their provider hooks, which the SDK passes through a thread-local. A finite
  timeout (the default, `500.millis`) still evaluates on the blocking pool so it can be enforced, and keeps the
  fallback domain `"multiprovider"`. The caching miss also no longer hops threads for nothing.
- **`docs/spec-compliance.md` no longer says the library ships Java SDK 1.20.2** (#423).
- **A defect in an `after` hook now runs the `error` stage, and `finallyAfter` receives the default-valued details**
  (#422; spec §4.4.5, and §4.4.8 from spec `main`). Before, the pipeline skipped `error` and handed `finallyAfter`
  `None`, which a `before`-hook defect never did. `finallyAfter` now receives the default value with reason `ERROR`
  and code `GENERAL`, the same details the total tier serves. Only hooks observe the change: `*OrDefault` /
  `resolveOrDefault` still serve the default, and the typed tier still fails with the defect.
- **Vendored upstream's new `@spec-4.4.8` gherkin scenario** into both conformance runners, ahead of the spec tag that
  will carry it (the conformance README records the exception).

### Security

- **Raised the Jackson pins from 2.22.2 to 2.22.4**, closing Dependabot alerts #66–#69 (GHSA-wv8q-qhhj-9h54,
  GHSA-cxp5-3px4-pw24 in `jackson-databind`; GHSA-p6pp-m3f8-5c89, GHSA-7hhh-6rmp-j9qf in `jackson-core`; #534 for
  2.22.4's stricter parsing, see Changed). Jackson reaches this library only through the OFREP contrib provider, which parses each flag server
  response with `ObjectMapper.readValue(String, OfrepResponse.class)`. The `DataInput` parser (GHSA-7hhh),
  polymorphic type ids (GHSA-wv8q) and object-identity forward references (GHSA-cxp5) are not on that path; the float-parsing ReDoS (GHSA-p6pp) is reachable only from
  a hostile flag server. The pins are part of the published `zio-openfeature-ofrep` POM, so consumers resolve the
  patched versions too.

## [1.1.2] — 2026-09-27

**A build-hygiene patch. Nothing changes for consumers.** Every published artifact is bytecode-identical to 1.1.1 and
resolves the same dependencies: MiMa is green against 1.1.1, and the two changes below are test-scope and CI-only.
The release exists so the tag, the CHANGELOG and the repository's security posture line up: it takes the repository
back to **zero open Dependabot alerts**, and the one alert it closes resolved as *fixed* rather than dismissed.

### Security

- **Closed Dependabot alert #65, `org.jline:jline-reader` 3.25.1 (GHSA-5q95-hrpc-m3w3, a ReDoS through the
  `HISTORY_IGNORE` setting). Not reachable by a consumer, nor by a test** (#418; #419 restored the workflow steps
  that #418's edit had clobbered, so the exclusion took effect only from #419). Traced through the submitted SBOM's
  edges rather than guessed from the alert's `build.sbt` manifest: the only edge into `jline-reader` comes from
  `org.scala-lang:scala3-compiler_3:3.3.4`, which is sbt's `scala-tool` configuration, the compiler jar that builds
  this code. It is on no compile, test or runtime classpath and in no published POM, and the JLine inside it backs
  the compiler's REPL, which the build never starts. There is no fix at the version level: every Scala 3.3.x LTS
  release through 3.3.8 ships a JLine below the 3.30.15 patch floor (3.3.7 and 3.3.8 carry 3.29.0). A `dependencyOverrides` pin is not one either,
  because a pin that reaches no POM is precisely what `checkPublishedPins` (#405) refuses. So the dependency
  submission now ignores `scala-tool` alongside `scala-doc-tool` (#415), the action's own documented remedy. Nothing
  scanned elsewhere is hidden: the weekly `dependency-check` job reads each published module's `managedClasspath`,
  which never contained the compiler.

### Changed

- **`conformance-zio-bdd` moves to zio-bdd 1.5.0** (from 1.4.4; test scope only, nothing reaches a consumer
  classpath). Its embedded Rift engine is now Rift 0.18.0, through `zio-bdd-rift` plus `rift-java-embedded` /
  `rift-java-natives` 0.3.2. This picks up the release's intercept and TLS fixes. The retired
  `zio-bdd-rift-embedded-*` artifacts are gone, and with them the netty that `zio-http` pulled onto the test
  classpath. The engine now uses stable FFM, so the module's tests run on **JDK 25** in CI instead of JDK 21
  with `--enable-preview`. The harnesses call `EmbeddedRift.requireAvailable`, so a wrong JDK or missing natives
  fails loudly instead of skipping.

## [1.1.1] — 2026-09-03

**A dependency-only patch. `zio-openfeature-ofrep` is the sole artifact that changes for consumers**, and only in
what it resolves: the OFREP contrib provider moves 0.0.1 → 0.0.2 and the published Jackson pins move to the 2.22.2
family. No API changed and no bytecode of ours changed — MiMa is green against 1.1.0 — so unlike the 1.0.0 → 1.1.0
upgrade this needs **no recompile**: bumping the version is enough. Everything else below is test-scope or CI-only
and reaches no consumer classpath.

Also of note: this release takes the repository to **zero open Dependabot alerts**. The fourteen that were open all
resolved as *fixed* rather than dismissed, meaning the vulnerable coordinates genuinely left the dependency graph.

### Security

- **Closed the remaining fourteen Dependabot alerts, all of them in Jackson and none of them reachable by a
  consumer** (#414). They came from two places, and only one of them was a real gap in this build's pins.
  Neither was `ofrep`: its Jackson was already above every one of these advisories' patch floors before #412
  raised it further, so that module has never been the source of these fourteen.

  **WireMock's Jackson 2.20.1 (`optimizely`, `conformance-zio-bdd`; test scope).** The 3.13.2 bump in #403
  pulled a Jackson family — `core`, `databind`, `datatype-jsr310`, partly through
  `com.networknt:json-schema-validator` — that sits inside the still-open `[2.19.0, 2.21.4)` window of
  GHSA-r7wm-3cxj-wff9 (async-parser DoS), GHSA-j3rv-43j4-c7qm and GHSA-rmj7-2vxq-3g9f (both
  `PolymorphicTypeValidator` bypasses) and GHSA-hgj6-7826-r7m5 (`InetSocketAddress` SSRF). That bump landed in
  the same release as #402's Jackson pin, whose scope note — "`optimizely` carries only `jackson-annotations`" —
  it silently invalidated. Both modules now pin the same 2.22.2 family `ofrep` does. In `optimizely` the pin is
  declared at `% Test`: the coordinates reach it through `wiremock % Test` only, so there is no consumer to
  protect, and a test-scoped declaration is what `checkPublishedPins` (#405) asks for — the POM records it
  without a consumer inheriting it, and an overrides-only pin is still rejected. `conformance-zio-bdd` needs its
  own copy because an override governs the module it is declared in and does not cross the
  `optimizely % "test->test"` edge.

  **Scaladoc's Jackson 2.15.1 (every module; not a dependency at all).** The other seven alerts were reported
  against `core`, `extras`, `testkit` and the examples — modules that carry no Jackson — because the dependency
  submission included the `scala-doc-tool` configuration, which is sbt's classpath for the Scaladoc *generator*
  and reaches no compile, test or runtime classpath and nothing published. `org.scala-lang:scaladoc_3` vendors
  `nl.big-o:liqp` 0.8.2 and `jackson-dataformat-yaml` 2.15.1, and that is unfixable from here: every Scala 3.3.x
  LTS release through 3.3.7 pins the same versions. The submission workflow now passes
  `configs-ignore: scala-doc-tool`, the action's own documented remedy. Nothing that was scanned before goes
  unscanned: the weekly `dependency-check` job reads each published module's `managedClasspath`, which never
  contained the doc tool.

  Not fixed, because nothing reports it: `jackson-dataformat-yaml` 2.18.3 stays on the `ofrep` and `optimizely`
  test classpaths (via `json-schema-validator`) against a 2.22.2 core. It carries no advisories, and this
  particular skew — a newer `core` under an older data-format module — is the benign direction.

### Dependencies

- **OFREP contrib provider 0.0.1 → 0.0.2, with the Jackson pins raised in the same commit** (#412). The upstream
  bump is a pure dependency refresh: all eight class files in `dev.openfeature.contrib.providers:ofrep:0.0.2` are
  byte-identical (SHA-1) to `0.0.1`, and the public API of `OfrepProvider`, `OfrepProviderOptions` and its
  `Builder` is unchanged — so no behaviour moved and nothing in the OFREP facade needed adapting. What moved is
  what the provider declares: Jackson 2.19.2 → 2.22.0, `jackson-annotations` 2.19.2 → 2.22, Guava 33.4.0-jre →
  33.4.8-jre, `commons-validator` 1.10.0 → 1.10.1.
- **`jacksonVersion` 2.21.6 → 2.22.2 and `jacksonAnnotationsVersion` 2.21 → 2.22** (#412). These had to move with
  the provider, not after it. `jacksonPins` is applied to `ofrep` as `dependencyOverrides` as well as
  `libraryDependencies`, and an override forces in **both** directions — so bumping the provider alone would have
  silently pulled its new Jackson 2.22.0 back down to 2.21.6, visible only as an `(evicted by:)` line. This is the
  exact hazard the MAINTENANCE note above `jacksonPins` warns about; the pins are a floor to raise, not a target.
  `jackson-annotations` stays patch-less (`2.22`, not `2.22.2`) — from 2.20 onwards jackson-bom versions it without
  a patch component, and `2.22.2` does not exist for that artifact.
- The pins are no longer an advisory fix. 0.0.1's `jackson-databind` 2.19.2 sat inside the still-open
  `[2.19.0, 2.21.4)` window; 0.0.2's 2.22.0 family is outside it, so `zio-openfeature-ofrep` would have carried a
  patched Jackson either way. They stay for the two reasons that outlive the advisory: holding the
  core/databind/jsr310 trio aligned, and backing the `published-pom` guard (#409).

## [1.1.0] — 2026-09-02

**Contains a security fix.** If you use `zio-openfeature-ofrep`, upgrade: it now pins a patched, aligned Jackson
family (2.21.6) and, unlike the previous resolution-only override, actually publishes those versions so consumers
inherit them. Details under **Security** below.

**Upgrading from 1.0.0 — recompile, don't just bump the version.** Every change below is *source*-compatible:
your call sites compile unchanged. Several are not *binary*-compatible, so a caller that was compiled against
1.0.0 and is **not** recompiled will fail at runtime with a `NoSuchMethodError`. Recompiling against 1.1.0 fixes
this with no source edits. The affected symbols are whitelisted, with per-symbol rationale, in `build.sbt`:
`FeatureFlagsConfig.apply`/`this`/`copy` and `FeatureFlags.build`/`buildAsync`/`fromAcquireAsync` (#353),
`CircuitBreakerProvider.make`/`apply`/`underlying` (#379), `CachingProvider.make`/`apply`/`underlying` (#382),
and `FeatureFlags.transaction`/`transactionEither` (#386).

Two changes need more than a recompile:

- **If you implement the `FeatureFlags` trait yourself**, `transaction` and `transactionEither` gained a trailing
  `nested: NestedPolicy` parameter (#386). New abstract members, so your implementation must add it. Callers are
  unaffected — the default fills it in.
- **If you rely on the typed tier returning your default for an error-coded resolution**, it now fails instead
  (#388). This is a deliberate contract change with a one-line remedy per call site; the full migration is in the
  `#388` entry below. Read it before upgrading a fail-closed gate.

### Changed

- **The targeted OpenFeature specification moved from v0.8.0 to v0.9.0** (#331, #332). The vendored gherkin suites
  were re-synced to the [v0.9.0](https://github.com/open-feature/spec/releases/tag/v0.9.0) tag (commit `d5b0a73`) and
  a scheduled drift check now files an issue when the vendored copies diverge from upstream, so a new or changed
  upstream scenario surfaces as work rather than silently going unrun. On the library side (#332), the stale
  `1.7.6`/`1.7.7` provider-status citations were reframed as deliberate library policy — v0.9.0 renumbered them to
  `2.2.7` and no longer *requires* the NOT_READY/FATAL short-circuit, but this library keeps it — the bundled
  providers were audited for event ownership, and duplicate-event behaviour was pinned by tests.
  - **Not yet compliant:** spec v0.9.0 requires a provider to emit its own `PROVIDER_READY` / `PROVIDER_ERROR` /
    `PROVIDER_CONTEXT_CHANGED` (requirements 2.8.1–2.8.4). The bundled providers still rely on the SDK synthesizing
    them, because doing otherwise before the Java SDK ships its opt-in marker would deliver duplicate events to user
    handlers. Tracked in #340 and blocked upstream on
    [java-sdk#1999](https://github.com/open-feature/java-sdk/issues/1999).
- **`FallbackLogging.Off` now throttles the absorbed-defect breadcrumb** (#401). Under `Off` the served-default line
  was already silent, but the absorbed-*defect* line — still written, because a defect is a bug rather than outage
  noise — was written on every occurrence, making `Off` the noisiest policy for a defect on a hot flag. It now goes
  through the same per-key limiter at the default 60 s window: first occurrence immediately, then one line per key per
  minute with `(suppressed N similar)`. `Always` and `Throttled(w)` are unchanged. Alongside, the served-default warn
  line is now recorded in `docs/spec-compliance.md` as a deliberate, configurable deviation from spec §1.4.11
  ("client operations SHOULD NOT write log messages"): the default stays `Throttled(60.seconds)`, and `Off` is the
  conformant setting.
- **The typed tier now fails on a provider-reported error *code*, not only on a thrown error** (#388). Most providers
  report `FLAG_NOT_FOUND`, `TYPE_MISMATCH`, `PARSE_ERROR` and friends as a code on the resolution and never throw. Until
  now `value` / `valueDetails` / every `*Details` method returned such a resolution as a *success* carrying the caller's
  default plus the code — so the tier a caller reaches for precisely because a default would be wrong handed one back
  anyway, with no signal, and a fail-closed gate written with `value` was silently fail-open. It was also internally
  inconsistent: a decode-side `TYPE_MISMATCH` and the `PROVIDER_NOT_READY`/`PROVIDER_FATAL` codes already failed
  typed. Now every code does, mapped as: `FLAG_NOT_FOUND` → `FlagNotFound(key)`, `TYPE_MISMATCH` →
  `TypeMismatch(key, expected = the flag's type, actual = the provider's message)`, `PARSE_ERROR` → `ParseError`,
  `TARGETING_KEY_MISSING` → `TargetingKeyMissing`, `INVALID_CONTEXT` → `InvalidContext`, `PROVIDER_NOT_READY` →
  `ProviderNotReady`, `PROVIDER_FATAL` → `ProviderFatal`, anything else → `ProviderError`.
  - **What did not change:** the total tier (`*OrDefault`, `resolveOrDefault`) still never fails and still serves the
    default with `reason = Error` and the `errorCode`; hooks still see the `error` stage (not `after`) and a
    `finallyAfter` with the details; a `MultiProvider` chain still advances on `FLAG_NOT_FOUND` internally.
  - **Migration:** if you called `xDetails` and inspected `errorCode` on the result, call `resolveOrDefault` — that is
    the resolution-with-code form, and it is what the total tier is for. If you relied on `value`/`boolean` returning the
    default for a missing flag, `valueOrDefault`/`booleanOrDefault` is that contract. If you want the typed error, it is
    now simply `value(...).either`. No config switch is provided: a mode in which the typed tier lies is not a mode worth
    keeping, and both remedies are one-line renames.
  - Two smaller consequences. `resolveOrDefault`'s `errorMessage` for a provider-coded fallback is now the library's
    uniform `FeatureFlagError.message` (`Flag 'k' not found`) instead of the provider's text — the same text the
    served-default warn line already used for thrown errors; only `FlagNotFound`/`TargetingKeyMissing` cannot carry the
    provider's wording, the others do — and a `variant` or flag `metadata` a provider attaches to an *error* resolution
    is likewise not carried by the typed error (hooks still see them in `finallyAfter`). And a transaction no longer
    *serves* an error-coded evaluation from its cache: it
    was recorded as a clean `CACHED` default on the second read, which would have turned a `FlagNotFound` on the first
    read into a success on the second; the evaluation is still recorded, so `TransactionResult` keeps the audit entry.
  - The `error` hook stage's `TypeMismatch` now names the flag's wire type as `expected` rather than `"unknown"`.
- **`CachingProvider` now wraps any `FeatureProvider`, not only an `EventProvider`** (#382). Applies to the caching
  decorator exactly what #379 did for the circuit breaker: the delegate parameter and the `underlying` field are typed
  `FeatureProvider`, so a provider that implements only `FeatureProvider` can be cached. No adapter is interposed —
  the delegate is held as given. All six resolvers including `getLongEvaluation`, both `initialize` overloads,
  `isDomainScoped`, `getProviderHooks`, `track`, `shutdown`, `getMetadata` and `getState` are forwarded unchanged.
  - **Know what you lose with a plain delegate.** It cannot emit `PROVIDER_CONFIGURATION_CHANGED`, so the automatic
    cache invalidation that event triggers never fires. TTL expiry and `shutdown` become the only ways an entry is
    dropped, so a flag changed at the provider can keep being served from cache for up to `ttl`. Size `ttl`
    accordingly, or invalidate manually. An `EventProvider` that never emits has always behaved this way; the
    widening just makes it reachable by construction.
  - **Not binary-compatible**, same as #379: the widened types are new descriptors, so a caller compiled against
    1.0.0 and *not* recompiled fails with a `NoSuchMethodError` on `CachingProvider.make`, `.apply` or `.underlying`.
    Recompiling fixes it. The three symbols are whitelisted in `mimaBinaryIssueFilters`.
  - **Source compatibility is one-directional.** Passing an `EventProvider` to `make`/`apply` still compiles
    unchanged, because the parameter widened. But `underlying` widened in *result* position, so code that reads it at
    the narrower type — `val ep: EventProvider = cached.underlying` — no longer compiles and needs a type test.

- **`CircuitBreakerProvider` now wraps any `FeatureProvider`, not only an `EventProvider`** (#379). Its delegate
  parameter and its `underlying` field are typed `FeatureProvider`, so a provider that implements only
  `FeatureProvider` (plus perhaps `Tracking`) can be protected by the breaker. No adapter is interposed — the
  delegate is held as given. Only the event-driven tripping mechanism needs an `EventProvider`, and it degrades
  cleanly for a plain delegate: nothing is attached, no delegate events arrive, and the breaker relies on the
  failure-count and state-driven mechanisms exactly as it already does for an `EventProvider` that never emits.
  Every other part of the delegate's surface — all six resolvers including `getLongEvaluation`, both `initialize`
  overloads, `isDomainScoped`, `getProviderHooks`, `track`, `shutdown`, `getMetadata` and `getState` — is forwarded
  unchanged.
  - **Not binary-compatible.** The widened types are new descriptors at the bytecode level, so a
    caller compiled against 1.0.0 and *not* recompiled fails with a `NoSuchMethodError` on
    `CircuitBreakerProvider.make`, `.apply` or `.underlying`; recompiling against this release fixes it with no
    source edits. The three symbols are whitelisted in `mimaBinaryIssueFilters`.
  - **Source compatibility is one-directional**, as for `CachingProvider` above: passing an `EventProvider` to
    `make`/`apply` still compiles, but `underlying` widened in *result* position, so
    `val ep: EventProvider = cb.underlying` no longer compiles and needs a type test.
  - `CachingProvider` gets the same treatment in #382, below.

- **Hooks are now filtered on a flag's wire type, and a `null` string is an error** (#356). Two user-visible
  consequences of `FlagType.wireType` (above), both affecting custom flag types only:
  - `FlagValueType.fromFlagType` reports `wireType` rather than `typeName`, and that value is what
    `FeatureHook.supportedFlagTypes` filters on and what `HookContext.flagType` carries. A hook scoped to
    `FlagValueType.String` now fires for a string-backed custom flag where it was previously filtered out as
    `Object`. Note `HookContext.flagType` describes the **wire** type while `defaultValue` and
    `FlagResolution.value` carry **domain** values, so do not cast the latter based on the former.
  - Evaluation now runs `FlagType.decode` on the value extracted from the provider instead of casting it. For
    every built-in type the decode is an identity and results are unchanged, with one exception: a provider
    returning a `null` **String** now yields a typed `TypeMismatch` instead of a `null` flag value, matching
    what the object path already did.
- **`Long` flag evaluation now uses the OpenFeature SDK's native long surface** (#333). `ff.long` / `ff.longDetails`
  call `client.getLongDetails`, so the **provider's** `getLongEvaluation` decides the result instead of this library
  choosing a resolver for it. Previously an int-range default was routed to the provider's integer resolver and
  anything larger to its double resolver — exact only up to 2^53, and **silently lossy beyond it**.
  - Every provider shipped here (`TestFeatureProvider`, `HoconProvider`, `EnvVarProvider`,
    `OptimizelyFeatureProvider`) now implements `getLongEvaluation` natively and resolves the full 64-bit range
    exactly, so **there is no behaviour change if you use one of them**.
  - **Who is affected:** a *third-party* provider written against SDK &lt; 1.22.0 that does not override
    `getLongEvaluation`. It inherits the SDK's default, which answers from `getDoubleEvaluation` and returns a
    `TYPE_MISMATCH` (with your default echoed back) outside ±(2^53−1) instead of a quietly wrong number. An
    integer-stored flag will now meet that provider's *double* resolver.
  - **Remedy:** wrap it in the new `IntegerWideningLongProvider` to restore the previous int-range routing.
- **`FlagValueType.Long` is now reported for long evaluations** instead of `FlagValueType.Int` (#333). Only hooks
  that explicitly narrowed `supportedFlagTypes` are affected: one narrowed to `Int` no longer runs for long
  evaluations, and one narrowed to `Long` now does. `HookContext.flagType` is public, so this is observable.
- Out-of-int-range `Long` **tracking** attributes are now sent through `Value`'s native long support rather than
  being widened to `Double` (#333) — the same silent precision loss, on the tracking path.

### Added

- **CI now guards that every dependency pin actually reaches the published POM** (#405). An sbt `dependencyOverrides`
  entry is resolution-only — it is never written into the POM — so a version pinned only that way protects this build
  and no consumer of the artifact. That is exactly how #402's `jackson-core` security pin reached zero consumers, and
  nothing could observe it: the weekly OWASP scan reads each module's *resolved* classpath, which is post-override, so
  it stays green in precisely the state that is broken, and it runs on a schedule rather than on PRs. The new
  `checkPublishedPins` task (`sbt +checkPublishedPins`) parses each published module's `makePom` output and fails,
  listing every violation, when an override is absent from that POM — the #402 shape, an override on a coordinate
  that only arrives transitively — or is declared there at a different version; entries in `test`/`provided` scope or
  marked `optional` do not count, since a consumer does not inherit them. It runs in a
  new PR-gating `published-pom` CI job, which also **self-tests the guard**: it recreates the pre-#402 shape, drops a
  pin from `libraryDependencies`, and requires the guard to reject it with the right diagnosis — a guard never seen to
  fail is not known to guard anything. That self-test is also what catches the *other* direction: deleting an override
  deletes the expectation with it, so the task alone would go quietly green. The expectation is derived from
  `dependencyOverrides` rather than a hand-maintained list of "security pins", so it covers every module the root
  project aggregates without anyone having to keep a list current.

- **`transactionEvaluations` — "not in a transaction" is now distinguishable from "in one that read nothing"**
  (#387). `currentEvaluatedFlags` answers `Map.empty` in both situations, which is the wrong shape for what the read
  is usually for — an audit record of which flags shaped a request — because a refactor that moves the audit call
  outside the transaction boundary keeps compiling and starts writing empty flag sets into production records with
  no error and nothing in the logs. The new `transactionEvaluations: UIO[Option[Map[String, FlagEvaluation[_]]]]`
  (trait + companion accessor) answers `None` outside a transaction and `Some(...)` inside one — `Some(Map.empty)`
  being a real answer. `currentEvaluatedFlags` is unchanged and its scaladoc now names the ambiguity and points here.
  Additive: a concrete default on the `FeatureFlags` trait (derived from `inTransaction` + `currentEvaluatedFlags`),
  so an existing implementor keeps compiling and no MiMa filter is needed; the live instance overrides it with a
  single fiber-local read. The breaking form the issue also proposed — changing `currentEvaluatedFlags`'s return type
  — was not taken because it is a *source* break for every caller (`.contains`, `.get`, `.keys` stop compiling on
  `Option[Map]`), unlike every other break this cycle; whether to retire the old method is a 2.0 question.
- **Re-entrant transactions: `NestedPolicy` on `transaction` / `transactionEither`** (#386). Opening a transaction
  inside another one has always failed with `NestedTransactionNotAllowed` — a sound default for code that means to open
  two, but the wrong shape for a transaction used as *middleware*: a per-request wrapper and a handler that wraps a
  sub-operation in its own transaction neither know about each other, and the result was a failed request. Every such
  wrapper had to hand-roll an `inTransaction` guard whose two branches do not even return the same type (`A` vs
  `TransactionResult[A]`). Both methods — on the
  `FeatureFlags` trait and the companion accessors — gain a trailing `nested: NestedPolicy = NestedPolicy.Fail`:
  - `Fail` (default) — today's behaviour, unchanged: `NestedTransactionNotAllowed` before the inner body runs.
  - `Reuse` — the outermost transaction wins: the inner body runs inside the enclosing transaction (evaluations
    recorded there, served from its cache), and the returned `TransactionResult` reflects that transaction as of the
    body's completion. **The inner call's `overrides`, `context` and `cacheEvaluations` are ignored** — the enclosing
    transaction is the one running. Stated loudly here, in the scaladoc and in `docs/transactions.md`, since silently
    dropping an argument is the one surprising part.

  With no enclosing transaction the policy is irrelevant and either value opens a fresh one exactly as before. It
  applies to fibers forked from inside a transaction too (the transaction is fiber-local and inherited).
  Source-compatible for every caller (defaulted parameter); binary-incompatible on the four `transaction*` descriptors —
  same remedy as #353: recompile — covered by new MiMa filters. An **external implementor** of the `FeatureFlags` trait
  must add the parameter to its two overrides.
- **Served-default fallbacks are logged at warn, rate-limited per flag key** (#350). The total tier
  (`*OrDefault` / `resolveOrDefault`) previously logged only absorbed *defects* — every occurrence, unthrottled — and
  said nothing when a provider-reported problem (`FLAG_NOT_FOUND`, `PROVIDER_NOT_READY`, a timeout, …) made it serve
  the default. It now logs every served-default fallback at warn (`Flag 'k' fell back to its default false
  (FlagNotFound: …)`), **one line per flag key per window** (default 60 s), with `(suppressed N similar)` on the next
  line for that key; the absorbed-defect line goes through the same limiter in its own per-key bucket, keeps its cause,
  and is still emitted under `Off` (a defect is a bug, not outage noise). The per-key map is bounded (1024 keys; beyond
  that, further keys share one throttled overflow bucket). Policy is the new `FallbackLogging` ADT —
  `Off | Always | Throttled(window)`, default `Throttled(60.seconds)` — set with
  `FeatureFlagsConfig.withFallbackLogging(...)` or, on the config-less factory, `fromAcquireAsync(...,
  fallbackLogging = ...)`. Hooks and metrics still see every evaluation; only the built-in log line is limited.
  Wired through a defaulted `protected def logFallback` on the `FeatureFlags` trait (overridden by the live instance),
  so external implementors keep today's behaviour unchanged. `FeatureFlagsConfig` gains a ninth field — same
  binary-compat note and remedy as #353, covered by the existing MiMa filters.
- **`fromAcquireAsync` tells you whether the real provider is live** (#352). The factory is fallback-first, so
  `providerStatus` reads `Ready` from time zero (and dips through `NotReady` during the swap) — a `/ready` probe
  could not tell fallback values from real ones. It now returns `URLayer[Scope, FeatureFlags with AcquireStatus]`,
  a second small service provided by this factory only: `AcquireStatus.get` reads an `AcquireState` —
  `Constructing` (fallback serving; `acquire`/`verify` in flight), `Live` (real provider acquired, **verified** and
  swapped in), or `Failed(cause)` (terminal; set just before `onConstructionError` runs) — and
  `AcquireStatus.changes` streams the current state first, then the transition. A new trailing
  `onSwapped: UIO[Unit]` callback is the success-side twin of `onConstructionError`. The widened output is
  source-compatible (`ZLayer` is covariant in its output), and the new defaulted parameter is covered by the existing
  `fromAcquireAsync` MiMa filter. Two related tightenings: a swap failure now reaches `onConstructionError` (and
  `Failed`) as `ProviderSwapFailed(error: FeatureFlagError)` instead of a bare `RuntimeException` with the error
  flattened into its message; and a **defect** during construction (e.g. `acquire = ZIO.succeed(new Provider(...))`
  whose constructor throws) now also resolves to `Failed` and fires `onConstructionError` — previously it killed the
  construction fiber silently — and is then re-raised so it keeps whatever visibility it had.

  ```scala
  val ready: URIO[AcquireStatus, Boolean] = AcquireStatus.get.map(_.isLive)
  ```
- **`fromAcquireAsync` can verify the real provider before swapping it in** (#349). Construction success is a weak
  health signal — a provider can construct on bad credentials or an empty config and then serve *successful wrong
  values* that a first-successful chain accepts without ever consulting the fallback. A new trailing
  `verify: OFFeatureProvider => Task[Unit]` parameter (default: accept everything) runs on each acquired candidate
  **before** the swap; a failure rejects the candidate exactly like an `acquire` failure (released, `constructionRetry`
  advances, fallback keeps serving, terminal error reaches `onConstructionError`), and `acquire` + `verify` share the
  per-attempt `constructionTimeout`. `Verify.flagExists[A](key)` is the ready-made sentinel check — it evaluates `key`
  on the bare candidate through the getter matching `FlagType[A].wireType` and fails on any error code — and
  `Verify.all(...)` chains checks:

  ```scala
  FeatureFlags.fromAcquireAsync(acquire, fallback, verify = Verify.flagExists[Boolean]("kill-switch"))
  ```

  `verify` sees the candidate exactly as `acquire` returned it: the SDK has not called `initialize()` on it yet, and no
  ambient context applies — a provider that only answers after `initialize()` must be initialized inside `acquire`.

  **Teardown contract, tightened:** every attempt now runs `acquire` in its own child scope. A candidate that does not
  make it into service — rejected, timed out, or whose swap failed and rolled back — has its finalizers run
  immediately instead of lingering until layer close; the swapped-in candidate's scope is handed to the layer scope,
  so the real provider is torn down on layer release exactly as before. Binary-incompatible against 1.0.0 (new defaulted parameter, same remedy as #353: recompile) —
  covered by the existing `fromAcquireAsync` MiMa filter.
- **`TestFeatureProvider.makeNamed` — a test provider can be given its own metadata name** (#371). Every instance
  previously reported `"TestFeatureProvider"` with no way to change it, and two things key providers by that name: a
  `MultiProvider` chain keeps only the **last** provider of a given name (the SDK logs the collision at INFO and moves
  on), and the event-identity guard behind `FeatureFlags.setProvider` compares the old and new provider's names. So a
  chain of two test providers was really a chain of one — a test of fall-through or precedence between them passed or
  failed for the wrong reason — and a hot-swap between two of them was invisible to the guard. `makeNamed(name,
  initialFlags = Map.empty)` fixes both, and `TestFeatureProvider.DefaultName` is what every other factory still
  reports, so **nothing changes unless you call `makeNamed`**. Purely additive; no core change.
- **Typed test fixtures from a `FlagDef` (`testkit`)** (#351). `TestFeatureProvider`'s key-based
  `setFlag[A](key, value)` accepts anything, so a fixture could pin a value production would never decode — the test
  passed against the fixture and production failed with `TYPE_MISMATCH`. Building the fixture from a `FlagDef`
  type-checks the value against the flag's declared type and stores it through `flagType.encode`, so the test reads
  it back through the same decode path production uses:

  ```scala
  import zio.openfeature.testkit.FlagOverride.Ops   // brings `:=` into scope

  TestFeatureProvider.layer(UserPlan := Tier.Premium)   // compiles
  TestFeatureProvider.layer(UserPlan := "premium")      // does not
  ```

  - New `FlagOverride` plus `:=` on any `FlagDef`. `:=` also checks the encoding **round-trips** back through
    `decode` and fails loudly if it cannot — a codec that cannot read its own output would otherwise produce a
    fixture the test believes in and production cannot read.
  - `setFlag`, `setFlags`, `replaceFlags`, `removeFlag`, `wasEvaluated` and `evaluationCount` all gain `FlagDef`
    forms, and every flag-seeding factory gains a typed twin — `make`, `layer`, `scopedLayer`, `asyncLayer`,
    `asyncReadyLayer`, `providerLayer` and `scopedAsyncLayer` — so reaching for another factory after learning `layer`
    does not drop back to `Map[String, Any]`.
  - Two overrides for the same key are rejected rather than silently merged last-wins: that means two `FlagDef`s share
    a key, most likely at different types, which is a fixture bug worth failing on.
  - Additive: the key-based API is unchanged and remains the way to test an undeclared key, a foreign key, or a
    negative case such as `FLAG_NOT_FOUND`.
  - `FlagOverride` is deliberately **not** parameterised: the parameter would be unused after construction and would
    force a `[?]`/`[_]` wildcard into varargs signatures that cannot be spelled once across Scala 2.13 and 3. The
    compile-time guarantee lives in `:=`, which requires an `A` for a `FlagDef[A]`. For the same cross-build reason
    `:=` is an `implicit class` rather than a Scala 3 `extension`, which also means 2.13 projects get the sugar.
  - `asyncReadyLayer`'s typed twin takes `initDelay` explicitly, because the untyped one defaults both parameters —
    a plain varargs overload would have made the currently-legal `asyncReadyLayer()` ambiguous.

  **Source-compatibility note for Scala 2.13 only.** Every method that now has both a `Map[String, Any]` and a
  `FlagOverride*` form — `make`, `layer`, `scopedLayer`, `asyncLayer`, `asyncReadyLayer`, `providerLayer`,
  `scopedAsyncLayer`, and the instance-level `setFlags`/`replaceFlags` — loses 2.13's ability to infer the type
  arguments of a bare `Map.empty` at that call site. `TestFeatureProvider.layer(Map.empty)` stops compiling and needs
  either `layer` (the parameterless form, which is what such a call usually meant) or `layer(Map.empty[String, Any])`;
  likewise `provider.setFlags(Map.empty)`. A populated `Map(...)` literal is unaffected, as is every call on Scala 3,
  which infers it fine. Four call sites inside this repo needed the adjustment, so it is a real if narrow break rather
  than a theoretical one.

- **`ContextSource` — pull-based ambient evaluation context** (#353). Where every existing context level is
  push-based (the caller sets it), a `ContextSource` is an effect the library *consults* on each evaluation —
  for request identity the application holds somewhere the ZIO environment cannot see (an MDC-style map, a
  tracing/tag manager, a correlation-id carrier), so there is no natural place to call `withContext`:

  ```scala
  val fromMdc = ContextSource(ZIO.succeed(EvaluationContext(Mdc.get("userId"))))

  FeatureFlags.fromProvider(provider, FeatureFlagsConfig().withContextSource(fromMdc))
  ```

  - **Precedence is the point.** The source is merged at a fixed slot:
    `Invocation > Scoped > ContextSource > Client > Transaction > Global`. Ambient identity **overrides**
    static client and global context, while an explicit `withContext` or a per-call context still **wins**
    over it. That slot is why this is library machinery rather than a `before` hook: a hook's contribution is
    merged on top of the finished effective context, so it could only ever take the *highest*-precedence slot,
    and `HookContext` exposes one flattened context with no provenance, so a hook cannot rebuild the ordering
    either.
  - `current` returns `UIO`, so a source can never fail an evaluation; a source with nothing to contribute
    returns `EvaluationContext.empty`, which merges to a no-op. It is consulted on every evaluation and on
    `track`, so keep it cheap (a `FiberRef` or `ThreadLocal` read, not a network call).
  - Compose with `++` (right-hand side wins on collisions, matching merge everywhere else);
    `ContextSource.empty` is the identity and the default, so **an existing client's behaviour is unchanged**.
  - `FeatureFlagsConfig` gains a defaulted `contextSource` field and a `withContextSource` setter.
  - **Source-compatible, but NOT binary-compatible** — the first whitelisted break since the `1.0.0` freeze.
    Every existing call site still compiles unchanged, but adding a field to a case class regenerates
    `apply`/`copy`/`<init>` with a new descriptor, and adding a trailing defaulted parameter is still a new
    signature in bytecode. A caller compiled against `1.0.0` and **not recompiled** will hit a
    `NoSuchMethodError` on `FeatureFlagsConfig.{apply, copy, <init>}` or on
    `FeatureFlags.{build, buildAsync, fromAcquireAsync}`. **Remedy: recompile against the new release** — no
    source edits are needed. On Scala 2.13 the `FeatureFlagsConfig` companion also stops extending
    `AbstractFunction7` (2.13 gives a case-class companion an `AbstractFunctionN` parent for its arity; Scala 3
    emits none), which affects only code that relied on that companion as a `Function7`. Whitelisted in
    `build.sbt` with `mimaBinaryIssueFilters` scoped to exactly those symbols, so any unrelated break in the
    same classes still fails the gate.
- **`FlagTypeLaws` (`testkit`) — law-check a hand-written `FlagType`** (#348). Holds a custom codec to the
  round-trip contract `FlagType` documents, driven by a `Gen`:
  `FlagTypeLaws.all(Gen.int.map(Celsius(_)))`. Two laws, deliberately distinct:
  - `roundTrip` checks `decode(encode(a)) == Right(a)` in memory. This is the law as stated, and it passes
    trivially for every built-in instance because their `encode` is the identity.
  - `throughValueBridge` checks the same after crossing the OpenFeature `Value` conversion that every object-path
    evaluation really crosses — which is where lossy encodings show up, since **every number returns as a
    `Double`** (so a `Long` beyond 2^53 does not survive) and an unrepresentable structure member is dropped.
    A codec can satisfy `roundTrip` and still fail this one.

  The laws exercise the library's real conversion code, not a copy of it: those helpers moved from
  `FeatureFlagsLive` into `internal.ValueBridge` so the testkit checks the same bridge production uses. The laws
  are in the shared source tree, so they work on Scala 2.13 as well as 3, and are applied to the library's own
  instances in `FlagTypeLawsSpec`. See `docs/testkit.md` → "Law-checking a custom FlagType".
- **`FlagType.derived` — Mirror-based derivation for enums and case classes** (#348, Scala 3 only). A
  string-backed enum or a structured flag no longer needs a hand-written codec:
  `enum Plan derives FlagType` and `final case class Rollout(...) derives FlagType` are enough.
  - An **enum with parameterless cases** derives a string codec over the case labels: `wireType` is `"String"`
    (so it resolves through the provider's string method — this is what #356 unlocked), `encode` emits the label
    as declared, `decode` matches case-insensitively, and `defaultValue` is the first declared case. A case with
    parameters is unsupported and does not compile; use `FlagType.from`/`mapped` for those.
  - A **product** derives a `Map[String, Any]` codec, field by field through each field's own instance, so nested
    products, `Option` and `List` fields work with no extra wiring. Unknown payload keys are ignored. An absent
    key resolves to the field's declared Scala default if it has one, else to whatever the field's instance makes
    of an absent value (which is how an `Option` field becomes `None`), else a decode error naming the field.
    `defaultValue` is built from the fields' own `defaultValue`s — a type-level zero, not the Scala defaults,
    since it is never consulted when evaluating.
  - Derivation is deliberately **not** a `given`, so it never competes in implicit search and the built-in
    instances keep priority for their own shapes. Derivation is Scala-3 only and purely additive: the 2.13 API is
    unchanged, and `from`/`mapped` remain supported on both versions.
- **`FlagType.wireType` — scalar-backed custom flag types are now evaluatable** (#356). A custom `FlagType[A]`
  whose wire representation is a *scalar* — the most common feature-flag shape, an enum stored as a string
  (`"off" | "dual_write" | "shard_only"`), or a newtype over an int — previously had no working evaluation path:
  dispatch keyed on `typeName`, so a domain `typeName` fell through to the object resolver and asked the provider
  for an object it does not hold, while forcing `typeName = "String"` hit a `ClassCastException`. `FlagType` now
  carries `wireType` (the representation the provider is asked for, defaulting to `typeName`); evaluation
  dispatches on it, sends `encode(default)`, and decodes the result, with a decode failure becoming a typed
  `TypeMismatch`. `FlagType.mapped` inherits its underlying `wireType` automatically, so
  `FlagType.mapped[Plan, String](…)` now just works — see `docs/architecture.md` "Scalar-backed custom types".
  Every existing instance keeps `wireType == typeName` and behaves exactly as before.
- **`FlagDef[A]` — typed flag definitions** (#347). States a flag's key, type and default once as a single
  first-class value, instead of restating them at every call site where they can drift:
  `val NewCheckout = FlagDef("checkout.v2", false, "new checkout flow")`. `value`, `valueOrDefault`,
  `resolveOrDefault` and `valueDetails` all gain `FlagDef` overloads on both the `FeatureFlags` trait and its
  companion accessors; each delegates to the existing key-based tier, so there is no new evaluation machinery
  and no behaviour change to the string-key API, which stays fully supported. `FlagDef.default` is always the
  value served on a miss or error — `FlagType.defaultValue` is a type-level zero and is never consulted on the
  evaluation path. Equality is structural over key/default/description (the `FlagType` instance is excluded);
  `sameKey` compares by key alone across differing type parameters.
- `IntegerWideningLongProvider` (`extras`) — wraps a provider that predates SDK 1.22.0 and resolves `Long`
  evaluations through its existing integer resolver for int-range defaults. The escape hatch for the behaviour
  change above; bundled providers never need it.
- `TestFeatureProvider.boundDomain` (`testkit`) — reports the domain the SDK bound the provider to, so tests can
  assert domain propagation (SDK 1.22.0's `initialize(ctx, domain)`).
- `docs/testing-real-providers.md` (#335): guide to fault-testing a **real** provider through rift-scala's TLS-MITM
  intercept fixtures — the gap `TestFeatureProvider` cannot cover, since it simulates provider *states* rather than
  exercising a real SDK's HTTP client, TLS, payload parsing and init/polling paths. Covers the six-scenario matrix
  (healthy, stall, stall + configured fallback, 401, connection reset, malformed payload), which wiring tier each
  kind of HTTP client needs, why waits and faults require `redirectTo(imposter)` rather than a `serve` rule, and
  the `awaitReady` / `Schedule.recurUntil` / `.exit` assertion patterns. No rift dependency is added to any
  published module — the wiring belongs in the reader's own test build.

### Fixed

- **The object path now sends the caller's default to the provider, and no longer relabels `FLAG_NOT_FOUND` as
  `TYPE_MISMATCH`** (#364). Two defects on the object-backed custom-type evaluation path. `getObjectDetails` was
  called with an empty `Value()` instead of `flagType.encode(default)`, so a provider could not serve the caller's
  default for a custom type the way it does for the built-in scalars. Separately, anything that failed to extract
  became a type error, so a plain missing flag surfaced as `TypeMismatch` and looked like a codec bug; a
  provider-reported `FLAG_NOT_FOUND` is now preserved as `FlagNotFound`.
- **The weekly OWASP dependency-check job now scans every published module** (#402). It collected JARs from
  `core` and `testkit` only — the two modules with almost no third-party surface — so `extras`, `ofrep` and
  `optimizely`, which carry the transitive HTTP stacks, were never scanned; it could not see any Jackson
  artifact at all. It also masked its own failures: the step piped `sbt` into `grep`, and a pipeline's exit
  status is its *last* command's, so an sbt failure part-way through the module list left the earlier
  modules' JARs in place and scanned green over a partial corpus. The step now runs under
  `set -eo pipefail` with `sbt` writing to a file, fails loudly on an empty JAR list, no longer swallows
  `cp` errors, and reports the count that actually reached the scan directory rather than the count it
  intended to.

  Scope note: this scan reads each module's *resolved* classpath, so it would **not** by itself have caught
  the published-POM gap described under Security — a scanner that only sees the resolved build cannot see
  what the POM does or does not declare. The widening closes a real and separate blind spot; it is not a
  regression guard for that bug.

- **Snapshots are actually published now** (#397). `Publish Snapshot` has run green on every `main` commit since it
  was added and never uploaded a single artifact: sbt-ci-release 1.9.2 routes snapshots through sbt-sonatype, which
  answers `sonatypeCentralHost` with "Sonatype Central does not accept snapshots, only official releases. Aborting
  release." — and then **exits 0**, so the workflow reported success while the snapshots repository stayed empty and
  the README's snapshot instructions pointed at a 404. Fixed by moving to Central Portal publishing proper:
  sbt-ci-release 1.12.0 (which drops sbt-sonatype for sbt 1.11+'s built-in support) on sbt 1.12.15, with
  `sonatypeCredentialHost` removed — `publishTo` now resolves to
  `https://central.sonatype.com/repository/maven-snapshots/` for a `-SNAPSHOT` version, and sbt reads the existing
  `SONATYPE_USERNAME` / `SONATYPE_PASSWORD` secrets into credentials for `central.sonatype.com` itself, so no secret
  changes were needed. Tagged releases are unaffected in outcome but take a new route: `+publishSigned` into local
  staging, then `sonaRelease` uploads the bundle.
  - The workflow no longer trusts `ci-release`'s exit code. It requires the log line that only the snapshot branch
    prints, and then re-fetches the pom that run uploaded and checks its `Last-Modified` — every "doing nothing" path
    (missing secrets, a non-SNAPSHOT version, an unsupported host) now fails the run loudly instead of passing in
    silence. Note that `maven-metadata.xml` is a permanent 404 on this repository: sbt publishes through Ivy, which
    does not generate one, and Central does not synthesize it. Resolution is unaffected — sbt/coursier fetch the
    non-timestamped `-SNAPSHOT` artifact directly — but do not reach for that file to check whether a publish
    worked. Consumer-facing only in that snapshot coordinates finally resolve; no library behaviour changes.

- **`sbt scalafmtSbt` no longer breaks the build definition** (#381). `.scalafmt.conf` pinned the Scala 2 dialect
  for `src/main`, `src/test` and `scala-2`, but build files fell through to the top-level `runner.dialect = scala3`
  with `convertToNewSyntax` and `removeOptionalBraces`. Running `scalafmtSbt` therefore rewrote `build.sbt`'s
  `match { case ... }` into braceless form and `import scala.sys.process._` into `.*` — and sbt compiles build files
  with Scala 2.12, which parses neither, so the *next* sbt JVM failed to load the project at all
  (`'{' expected but 'case' found`), hanging a non-interactive run on the `(r)etry, (q)uit` prompt. Build files are
  now pinned to `scala212` with both rewrites off. Contributor-facing only — no library behaviour changes.
  - CI now also runs `scalafmtSbtCheck`. `scalafmtCheckAll` covers `src/**` only, so nothing exercised the build
    files' formatting and this defect was invisible to the gate; it would have been caught on day one. Making that
    check pass required a one-time whitespace realignment of `build.sbt` and `project/plugins.sbt`, which is
    included and changes no behaviour.
- **`TestFeatureProvider` now reports `FLAG_NOT_FOUND` for a key that has not been set** (#369), instead of a
  `DEFAULT`-reason result — the testkit half of #355. A default-reason answer with no error code reads to a
  `MultiProvider` chain as "I answered", so a chain never fell through past the test provider, and a test that
  chained it ahead of a real provider passed or failed for the wrong reason. It now reports what every real
  provider shipped here reports for an absent key (and what the SDK's own `InMemoryProvider` produces by throwing
  `FlagNotFoundError`), so it can sit in a `FeatureFlags.multiProvider(...)` chain.

  The returned *value* is unchanged and **no evaluation fails** — `ff.boolean`, `*OrDefault` and `resolveOrDefault`
  still yield the caller's default; a present key still resolves with `reason = TargetingMatch` and no error code;
  and an unset key is still recorded by `wasEvaluated` / `evaluationCount`. **Who is affected:** downstream tests
  that assert `reason == ResolutionReason.Default` / `getReason == "DEFAULT"` for a flag they never set, and hook or
  log assertions that expect the `after` stage for such a key — the resolution now carries `reason = Error` /
  `errorCode = FlagNotFound` and hooks see the **`error`** stage (so `Hook.logging()` logs the miss at error level).
  A test that means "this flag is off" should set it to `false` explicitly rather than rely on absence; the
  `examples/testkit-app` reference spec is updated to do exactly that. `ErrorMode.FlagNotFound` is unchanged: it
  yields the same resolution shape but for every key at once. New `AbsentKeyChainSpec` in the testkit proves
  fall-through, precedence and the all-absent case through `FeatureFlags.multiProvider` (chained with the SDK's
  `InMemoryProvider` — two `TestFeatureProvider`s collapse into one because they share a metadata name, see #371),
  plus the hook-stage change.
- **`HoconProvider` and `EnvVarProvider` now report `FLAG_NOT_FOUND` for an absent key** (#355), instead of a
  `DEFAULT`-reason result. A default-reason answer with no error code reads to a `MultiProvider` chain as "I
  answered", so the chain **stopped at the first provider** rather than trying the next one — a chain of two
  config-style providers only ever consulted the first. It also made the two cases indistinguishable to an
  operator: "the config holds this value" and "the config has no such key" looked identical.

  The returned *value* is unchanged and **no evaluation fails** — `ff.boolean`, `*OrDefault` and `resolveOrDefault`
  all still yield the caller's default. Verified end-to-end through `FeatureFlags`: a key absent from every provider
  in a chain still resolves to the caller's default, because substituting it is the SDK client's job rather than the
  provider's.

  **Two things do change for observers, so read this before upgrading:**
  - the resolution now carries `reason = Error` and `errorCode = FlagNotFound` where it previously carried
    `reason = Default` and no code;
  - hooks see the **`error`** stage instead of `after`. With the bundled `Hook.logging()` that means an absent key
    is logged at **error** level where it was previously info (`Hook.structuredLogging` uses warning). This is the
    spec-correct stage for an error-coded resolution (§4.3.6/§4.4.6), but it matters most for `EnvVarProvider`,
    which is often used as an opt-in override source where most variables are deliberately unset — tune
    `logError`/`errorLevel` on your hooks if that is your setup.

  **`MultiProviderStrategy.firstSuccessful` chains behave differently too.** A trailing `EnvVarProvider` holding
  only a few critical flags — a pattern `docs/optimizely.md` recommends — used to end the chain successfully for
  *any* key, because a clean `DEFAULT` counts as success. It now reports `FLAG_NOT_FOUND`, so when the primary
  provider is failing **and** the key is not in the fallback, the chain surfaces `errorCode = General` with the
  aggregated per-provider errors instead of a silent default. The value is still the caller's default and nothing
  fails. This is arguably the point — those same docs warned that the old shape made primary-provider failures
  invisible — but it is a visible change to a documented pattern.

  Two documentation errors this uncovered are corrected in the same change:
  - `MultiProviderStrategy.firstMatch` claimed the chain skips a provider "whose evaluation does not surface a
    default value". It does not — a `reason = DEFAULT` result with no error code is taken as an answer and ends the
    chain. Only `FLAG_NOT_FOUND` causes fall-through, which is exactly why this fix was needed.
  - `FeatureFlags.multiProvider` now documents that **each provider in a chain needs a distinct metadata name**:
    the SDK keys providers by `getMetadata.getName`, so two instances of the same provider type collapse into one
    and the chain silently consults only the survivor.
- **In-transaction caching and overrides now work for custom `FlagType`s** (#359). The transaction machinery fed
  `FlagType.decode` — a wire → domain function — the *domain* value in two places, which only worked for the
  built-ins where the two coincide. For a custom type (`FlagType.mapped`, `FlagType.from`, or a hand-rolled
  instance) a same-key re-read inside a caching transaction silently missed the cache and re-evaluated against
  the provider on every read, and an override could only be given in its wire form (`"dual_write"`, never
  `Phase.DualWrite`) — with the decode reason discarded in both cases. The cache now stores the wire value
  (`encode(value)`) next to each evaluation and decodes that on re-read, exactly as it decodes a provider answer;
  overrides accept either the domain or the wire value; and `OverrideTypeMismatch` now names the value's class
  *and* the decode reason (a `null` override is a typed `OverrideTypeMismatch` instead of a
  `NullPointerException` defect). Built-in evaluations are unaffected. The round-trip law this relies on,
  `decode(encode(a)) == Right(a)`, is now stated on the `FlagType` scaladoc, and two library instances that broke
  it are fixed: `FlagType[Option[A]]` and `FlagType[List[A]]` now `encode` through their underlying instance
  (previously the inherited identity), so an `Option`/`List` of a custom type caches and overrides like the custom
  type itself. One adjacent diagnostic also improved: the `Int`/`Long`/`Double`/`Float`/`Object`/`List` decoders
  return `Left("Cannot convert null to …")` for `null` instead of throwing.
- **Three defects on the object path for `Option`-shaped values**, all surfaced while building `FlagType.derived`:
  - an `Option`-valued **field** reached the provider as the literal string `"Some(x)"` — the object path's encoder
    had no `Option` case, so it fell through to a `toString` fallback. `Some` is now unwrapped and `None` becomes an
    empty value, which reads back as an absent key (and so as `None`). The same gap is fixed in
    `TestFeatureProvider`, which is how a derived product's flag is normally seeded in tests;
  - a top-level `Option[A]` **flag** could not resolve to `None`. `FlagType[Option[A]]`'s `typeName` routes it to
    the object path, where an empty answer with no provider error code was reported as `TypeMismatch("null")`. The
    instance now decides what an absent value means before failing, so an empty optional flag yields `None`;
  - a `None` **inside a `List` field** was silently dropped, shortening the list — positional data loss with no
    error. List members that cannot be converted now stay in place as `null` and are handed to the element's own
    `FlagType`, which either accepts them (`Option` → `None`) or rejects them loudly.
- The built-in `Map[String, Any]` flag path now encodes its members exactly as a derived product does; it
  previously stringified `Option` members while the custom-type path sent the unwrapped value.
- **Object-backed custom flag types now receive the caller's default and report `FLAG_NOT_FOUND` correctly.** Two
  defects on the custom-type evaluation path, both surfaced by the pre-implementation audit on #348:
  - the caller's default **never reached the provider** — an empty `Value()` was sent instead of
    `flagType.encode(default)` — so a provider had no way to serve the caller's default for a custom type the way it
    does for the built-in scalars;
  - anything that failed to extract was relabelled **`TYPE_MISMATCH`**, so a provider-reported `FLAG_NOT_FOUND` came
    back as a type error and a plain missing flag looked like a codec bug. The object path now mirrors the scalar
    path: the provider's own error code is preserved and the caller's default is served, while a payload that
    genuinely cannot decode still fails loudly with `TypeMismatch`.
- **A `FlagType` whose `encode` contradicts its declared `wireType` now fails with a diagnostic error** (#360).
  Overriding `wireType` to a scalar while leaving `encode` producing something else — the mistake the `wireType`
  scaladoc warns about, reachable at a documented extension point — used to surface as a bare
  `ClassCastException` from inside the SDK's bridge method, carrying no flag key and no hint at the cause.
  Evaluation now checks the encoded value against the box the chosen resolver will unbox, and fails with a
  `TypeMismatch` naming the domain type, the declared `wireType`, and what `encode` actually produced.
- **Corrected the CI comment describing the binary-compatibility gate** (#358). `.github/workflows/ci.yml` said
  `mimaPreviousArtifacts` "is currently empty … so this is a no-op", which was wrong: `commonSettings` baselines
  every module against its own `1.0.0` and those artifacts are published, so the gate has been live all along.
  The comment now says so and records the one real caveat — `mimaFailOnNoPrevious := false` means a module with
  no published baseline is skipped silently, so a green result alone does not prove a module was compared.
- **The delegating wrappers no longer strip new SDK interface methods** (#333). `CachingProvider`,
  `CircuitBreakerProvider`, `DeferredProvider` and `CachingReasonProvider` forwarded only the surface they were
  written against, so every capability the SDK adds as a *default method* was silently answered by the interface
  default instead of the wrapped provider. Under 1.22.0 that meant three at once: a `CachingProvider` around a
  provider with native 64-bit resolution routed long evaluations through the double-backed default,
  `initialize(ctx, domain)` dropped the bound domain, and `isDomainScoped` hid a wrapped provider's scoping from
  the SDK. All three are now forwarded, and a reflection-based completeness spec fails when a future SDK method
  goes unforwarded.

### Security

- **`zio-openfeature-ofrep` now pins a patched, aligned Jackson family — and actually ships it to consumers**
  (#402). The OFREP contrib provider pulls `jackson-databind` 2.19.2, which carries five open advisories
  including two `PolymorphicTypeValidator` bypasses (CVE-2026-54513, CVE-2026-54512 — CVSS 8.1 each), an
  `InetSocketAddress` SSRF (CVE-2026-54514) and a `@JsonIgnore` bypass on records (CVE-2026-59888); its
  `jackson-core` line adds an async-parser DoS (GHSA-r7wm-3cxj-wff9). The family is now pinned to 2.21.6
  (`jackson-annotations` 2.21, which drops the patch component from 2.20 onwards).

  `jackson-datatype-jsr310` moves to 2.21.6 with them. It has no advisories of its own — it is pinned
  because a Jackson data-format module must track `databind` or the family splits again.

  The important half of this fix is *how* it is pinned. The module previously carried
  `dependencyOverrides += jackson-core 2.21.2`, but an sbt override is resolution-only and is never written
  into the published POM — so it pinned this build and left every downstream consumer resolving the
  provider's vulnerable versions untouched. The patched versions are now declared as `libraryDependencies`
  as well, which *are* published, so a consumer picks them up by nearest-wins (Maven) and newest-wins
  (coursier/Gradle). This imposes a version *floor*: a Maven consumer can still take a different Jackson
  via `<dependencyManagement>`, but under Gradle/coursier merely declaring an older version is not enough —
  that needs a `constraint`, `force`, or `resolutionStrategy`.

  The same override had also produced the split family it was written to prevent — `jackson-core` 2.21.2
  against `jackson-databind` 2.19.2, two minors apart — because its premise (that the provider pulled
  databind 2.21.2) was never true. This particular skew was the benign direction (a newer `core` under an
  older `databind` is additive in practice); the breaking direction is the opposite, and nothing prevented
  the next provider bump from landing there. It was an unsupported mixed-version combination, not an
  observed failure.

  Not affected: `core`, `extras` and `testkit` carry no Jackson at all, and `optimizely` carries only
  `jackson-annotations`, which has no advisories.

### Dependencies

- WireMock 3.10.0 → 3.13.2 in `ofrep` and `optimizely` (test-only, #403). Declared once as `wiremockVersion`
  rather than as two independent literals that are meant to agree — the same drift shape that produced the
  Jackson skew fixed in #402.

  WireMock is the largest single source of test-scope advisories in this build, and the bump raises its
  transitive stack: `commons-io` 2.11.0 → 2.19.0, `json-smart` 2.5.0 → 2.6.0, `commons-fileupload` 1.5 → 1.6.0,
  `httpclient5` 5.4.1 → 5.5.1, `httpcore5` 5.3.1 → 5.3.6, jetty 11.0.24 → 11.0.26. That closes five open
  advisories outright (commons-io, json-smart, commons-fileupload, httpclient5, http2-common).

  Nine advisories in this tree remain open and **cannot** be closed from here: jetty needs 11.0.29/11.0.31 and
  3.13.2 pins 11.0.26; `handlebars` is still 4.3.1 against a 4.5.2 fix; `httpcore5` and `httpclient5` sit short
  of their 5.4.3 and 5.6.3 floors. 3.13.2 is the newest 3.x, so these wait on WireMock itself. None of them are
  published — WireMock is `% Test` in both modules, so nothing here reaches a consumer's classpath.

- OpenFeature Java SDK 1.21.0 → 1.22.1
  - 1.22.1 fixes a miss in the SDK's own 64-bit support: `Value` gained a `Long` constructor in 1.22.0, but
    `Structure.convertValue` was never taught the matching branch, so a `Long`-backed `Value` fell through every
    case and threw `ValueNotConvertableError`. That reached us on the object path — `ValueBridge.anyToValue`
    maps a Scala `Long` to `new Value(l)`, and anything that then walked the structure back out through
    `convertValue` / `asObjectMap()` (notably `ContextTransformer` in the Optimizely provider) hit the throw.
    No workaround was needed on our side and none is removed: `ContextConverter` already narrows a `LongValue`
    to `Integer`/`Double` before it reaches the SDK, so the context path was never affected.
- zio-bdd 1.4.2 → 1.4.4 (test-only)
- sbt 1.10.6 → 1.12.15 (build-only; required for Central Portal publishing, #397)
- sbt-ci-release 1.9.2 → 1.12.0 (build-only, #397)

## [1.0.0] — 2026-07-12

First stable release. **Upgrading from 0.9.x:** two behavior changes may require action —
**`FlagType` decoders no longer coerce silently** (strict type decoding, #187) and a **1-second default
per-evaluation timeout** (bounds hung providers; opt out with `evaluationTimeout = None`). Note also the
**BREAKING** entries below — the `EvaluationTimeout` ADT (#251) and the `FeatureHook.before` signature
change (#247) — and the **Removed** `OpenFeatureAPIFactory` shim (#316). Details in the entries below.

### Added

- **`FeatureFlagsConfig` and the config-driven `FeatureFlags.fromProvider(provider, config)` factory** (#253). The 17
  public factory overloads (`fromProvider*` / `fromProviderWithDomain*` / `fromProviderWithHooks*` /
  `fromMultiProvider*`, sync and async) collapse to one config-driven entry point plus two kept shorthands
  (`fromProvider(provider)`, `fromProviderAsync(provider)`). `FeatureFlagsConfig` composes `domain`, `version`,
  `initialHooks`, `evaluationTimeout` (the #251 `EvaluationTimeout` ADT), `initTimeout`, and the new `InitMode`
  (`Sync`/`Async`, replacing the sync/async factory-pair doubling) and `ApiOwnership` (`Auto`/`Owned`/`Shared`, making
  the previously-implicit `WithDomain` shutdown-finalizer behavior an explicit, documented value — see #243) fields —
  so combinations the old surface couldn't express (domain + hooks, domain + a per-instance evaluation timeout,
  domain + version + a custom init timeout, hooks + init timeout on async init) are now one config value away. Added
  `FeatureFlags.multiProvider(providers, strategy)` as the replacement for `fromMultiProvider*`, composable with every
  other config field (e.g. multi-provider + domain).

- **`OFREPProviderConfig` and scope-managed OFREP factories** (#268). `OFREPProvider.layer(...)` now uses
  `ZLayer.scoped` with a bounded shutdown finalizer (mirroring the Optimizely module), so the provider's executor and
  HttpClient are torn down on scope close instead of being orphaned — closing the JVM-exit-hang class (#217/#229) for a
  caller-supplied non-daemon executor. Added `scoped(...)` overloads and an `OFREPProviderConfig` case class
  (`baseUrl`, `requestTimeout`, `connectTimeout`, `headers`, `proxy`) with `make`/`scoped`/`layer` factories that build
  the provider options internally with a daemon executor and validate the base URL **before** creating any thread pool
  — so configuring timeouts/headers/a proxy no longer requires the raw Guava builder or risks re-arming the non-daemon
  pool footgun.

- **Optimizely provider staleness watchdog** (#267). After a successful init, datafile-poll failures never surfaced at
  the OpenFeature level — the provider served an aging datafile indefinitely with no operator signal. The provider now
  observes datafile fetches (via an HTTP-client wrapper that records the last successful fetch — distinguishing "polling
  succeeding but datafile unchanged" from "polling failing", which a naive last-change heuristic cannot) and runs a
  background watchdog: if fetches stop succeeding for longer than `staleAfter` it emits `PROVIDER_STALE` (and keeps
  serving the last-known datafile, per OpenFeature STALE semantics), recovering to `PROVIDER_READY` on the next
  successful fetch. Configurable via `OptimizelyProviderConfig.staleAfter` (default `3 × pollingInterval`; disabled when
  polling is off). The watchdog thread is a daemon and is cancelled on shutdown.

### Changed

- **Testkit `TestFeatureProvider` DX** (#272). `getEvaluations` now returns the library's own
  `List[(String, zio.openfeature.EvaluationContext)]` instead of leaking the Java SDK's
  `dev.openfeature.sdk.EvaluationContext`, so context-propagation assertions use the Scala API
  (`.targetingKey`, `.getString(...)`) directly; the raw Java contexts remain available via the new
  `getRawEvaluations`. `setFlags` now **merges** into the existing flags (a key overwrites its previous value) rather
  than silently clearing everything first — flags seeded via `make(Map(...))` / `layer(Map(...))` or earlier
  `setFlag`/`setFlags` calls survive; the previous replace-all behavior is available as the new `replaceFlags`. Both
  are breaking changes for testkit users: switch `getEvaluations` call sites that need the Java type to
  `getRawEvaluations`, and `setFlags` call sites that relied on the clear-first behavior to `replaceFlags`.

### Deprecated

- **Testkit `scopedLayer` / `scopedAsyncLayer`, in favour of `layer` / `asyncLayer`** (#443). With layers no longer
  needing a `Scope`, the twins are identical to them.

- **14 `FeatureFlags` factory overloads, superseded by `fromProvider(provider, config)`** (#253):
  `fromProvider(p, evaluationTimeout)`, `fromProvider(p, evaluationTimeout, initTimeout)`,
  `fromProviderWithDomain(p, domain[, version])`, `fromProviderWithHooks(p, hooks)`, `fromMultiProvider(ps[, strategy])`,
  and their `*Async` twins `fromProviderAsync(p, evaluationTimeout[, initTimeout])`,
  `fromProviderWithDomainAsync(p, domain[, version])`, `fromProviderWithHooksAsync(p, hooks)`, and
  `fromMultiProviderAsync(ps[, strategy])`. Each forwards to an equivalent `fromProvider(p, FeatureFlagsConfig()...)`
  call — see the `@deprecated` message on each overload for its exact one-line replacement. `fromProvider(provider)`
  and `fromProviderAsync(provider)` are unaffected and remain the recommended shorthands for the common case.

### Removed

- **`dev.openfeature.sdk.OpenFeatureAPIFactory`** (#316). This package shim existed only to reach the Java SDK's
  package-private `OpenFeatureAPI` constructor for creating isolated API instances. SDK 1.21.0 added official support
  via `public static OpenFeatureAPI.createIsolated()` (which the build already pins), so the shim is removed. **Migration:**
  replace `OpenFeatureAPIFactory.create()` with `OpenFeatureAPI.createIsolated()` — a pure rename with identical
  behavior (both allocate a fresh, isolated instance with its own lock).

### Fixed

- **A failed hot-swap now rolls back SDK client routing, not just the internal provider ref** (#282). `setProvider`'s
  failure path restored the internal `providerRef`/status but not the OpenFeature Java SDK's provider binding — the SDK
  binds a new provider into its domain/default slot *before* calling `initialize()` and does not revert that binding
  when init throws. So after a failed swap, evaluations (which route through the SDK client) kept returning values from
  the *failed* provider while `providerMetadata`/`providerStatus` claimed the previous provider was active. The rollback
  now re-registers the previous provider with the SDK (via a compile-time package shim `dev.openfeature.sdk.EventProviderAccess`
  that resets an `EventProvider`'s attach state so re-registration doesn't hit the SDK's "already attached" guard), so a
  failed swap reverts routing **and** status to the previous, still-serving provider. **Behavior change:** after a failed
  swap whose rollback succeeds, `providerStatus` is now `Ready` (the previous provider is serving) and evaluations return
  the previous provider's values; if the rollback itself fails (the previous provider's re-`initialize()` throws), status
  remains `Error` and the failure is logged. **Caveat:** re-registration starts a fresh SDK state manager for the
  previous provider, so its `initialize()` runs again (e.g. an Optimizely poller restarts) — unless it is still bound to
  another domain of a shared API, whose ready state manager is reused. `setProvider` still fails with
  `ProviderInitializationFailed` carrying the original error.

- **`providerNameRef` is refreshed for lazy-metadata providers on `PROVIDER_READY`** (#297). A provider whose metadata
  name only materializes inside `initialize()` — notably the SDK's `MultiProvider` — had its name captured as the
  `"unknown"` fallback at build time and never corrected, so a fully-ready `MultiProvider` reported
  `ProviderMetadata("unknown")` and the event-identity guard stayed permanently failed-open for it. When a
  `PROVIDER_READY` from the current provider arrives carrying a real stamped name, `providerNameRef` is now
  refreshed from `"unknown"` to that name (via a race-safe `compareAndSet` that never clobbers a name set by a
  concurrent swap), restoring accurate `providerMetadata` and re-enabling event-identity discrimination.

- **Optimizely initial datafile-load event suppression is now deterministic** (#308). The provider suppressed the
  initial datafile load's spurious `PROVIDER_CONFIGURATION_CHANGED` by gating emission on `state == READY` read at
  notification time, which raced the `optimizely.isValid` fast-path: if init reached READY before the handler processed
  the initial-load notification, that notification arrived post-READY and leaked a spurious startup event (a
  low-frequency CI flake). Suppression now keys on the datafile **revision** — the handler emits only when the current
  revision differs from the one captured at init — so the initial load is suppressed regardless of which side wins the
  READY race, and only genuine later revisions emit.

- **Optimizely `ContextTransformer` produces attribute types the audience evaluator can actually match** (#266).
  Instant, list, and structure attributes were passed through unchanged, but Optimizely's audience evaluator matches
  only `String`/`Boolean`/`Number` — so a targeting rule against such an attribute evaluated to `UNKNOWN` on every
  evaluation (silently dead targeting with one WARN log per call and no startup signal). Now an `Instant` is converted
  to its ISO-8601 string (matchable by string conditions), integral numbers are preserved as `Integer` instead of being
  coerced to `Double`, and lists/structures — which Optimizely cannot match — are dropped rather than poisoning every
  condition. Additionally, `decide()` now extracts the targeting key and checks provider readiness **before** normalizing
  attributes, so the not-ready / missing-key / invalid short-circuits no longer pay for a full attribute conversion whose
  result is discarded.

- **`OptimizelyFeatureProvider` lifecycle robustness** (#265). Three fixes to the provider's init/shutdown state machine:
  (1) a failed `initialize` (datafile timeout, invalid config, handler-registration failure) previously left the
  provider in a state where a retry silently no-op'd — the SDK treated the non-throwing retry as success and emitted
  `PROVIDER_READY` while every evaluation kept failing `PROVIDER_NOT_READY`; a new `Failed` lifecycle state now cleans up
  the registered handler on failure and lets a subsequent `initialize` cleanly re-attempt. (2) `shutdown()` racing an
  in-flight `initialize()` could leak the update handler or leave the provider reporting `READY` after shutdown;
  `initialize` now re-checks the lifecycle after registering its handler (removing it and aborting if a shutdown
  interleaved) and makes the final `READY` transition conditional on not having been shut down. (3) the initial datafile
  load no longer emits a spurious `PROVIDER_CONFIGURATION_CHANGED` ahead of `PROVIDER_READY` — the config-changed event
  is emitted only once the provider is ready (genuine revisions), not for the initial load.

- **`OptimizelyFeatureProvider.getObjectEvaluation` reads the configured variable and falls back to the default** (#264).
  Object evaluation returned the entire `decision.getVariables` map and never reached `defaultValue`, contradicting the
  provider's own documentation and diverging from every other typed path (a flag with zero variables handed callers an
  empty structure instead of their default). It now reads the single variable named by `variableKey` (default `"value"`,
  overridable via the `openfeature.variableKey` context attribute) as a JSON object and falls back to `defaultValue`
  with `Reason.DEFAULT` when that variable is absent or not a readable object — mirroring the string/integer/double
  paths.

- **CircuitBreaker robustness: monotonic timing, interruptible timeouts, no half-open probe leak** (#263). Three fixes:
  (1) elapsed-time decisions (open→half-open reset, delegate-state poll rate-limiting) now use a monotonic `Ticker`
  (`System.nanoTime`, injectable for tests) instead of a wall clock, so an NTP/clock step can no longer delay recovery
  or collapse the reset window against a still-down delegate. (2) The per-evaluation timeout now uses
  `attemptBlockingInterrupt`, so a timed-out delegate call delivers `Thread.interrupt` to the blocking-pool thread
  instead of leaking one pinned thread per timeout while the system is degraded. (3) A half-open probe slot can no longer
  wedge the circuit forever: `tryAcquire` steals a probe slot older than `probeTimeout` (default `evaluationTimeout +
  1s`), and a probe dying with a `VirtualMachineError` now records the failure (re-opening the circuit) before
  rethrowing. `CircuitBreakerConfig` gains a `probeTimeout` parameter.

- **`EnvVarProvider` surfaces parse failures instead of swallowing them** (#262). A set-but-unparsable environment
  variable was indistinguishable from an unset one: the integer/double paths collapsed a parse failure to the default
  with reason `DEFAULT`, and the boolean path was worse — it returned the default labeled `STATIC`, falsely claiming the
  value came from the environment (so `FF_NEW_CHECKOUT=enabled` silently ran on the code default). A set-but-unparsable
  boolean/integer/double value now throws `ParseError`, which the SDK surfaces as a `PARSE_ERROR` evaluation (the zio
  layer maps it to a typed `ParseError`) instead of hiding the misconfiguration. An unset variable still returns the
  default with reason `DEFAULT`.

- **`CachingProvider` and `CircuitBreakerProvider` now forward the delegate's provider hooks and tracking** (#261).
  Neither wrapper overrode `getProviderHooks` or `track`, so both inherited the Java SDK's no-op defaults: wrapping a
  provider that ships provider hooks (telemetry/validation) silently dropped them, and `client.track(...)` was silently
  discarded. Both wrappers now delegate `getProviderHooks` and `track` to the underlying provider (in
  `CircuitBreakerProvider`, `track` passes through without consulting the circuit, since it is fire-and-forget).

- **`HoconProvider.reload` now refreshes the original construction source** (#260). `reload` previously ignored how the
  provider was built — it always called `ConfigFactory.load()` against the classpath and read the `feature-flags`
  default path, so `HoconProvider("my-flags").reload()` silently swapped the flag set to the (usually empty)
  `feature-flags` subtree, and `HoconProvider.fromConfig(customConfig).reload()` discarded the injected config for
  whatever was on the classpath. The provider now stores its source: `apply(path)` re-reads that same path (after
  invalidating the config cache), and `fromConfig` keeps the injected config (which has no external source) instead of
  discarding it. `reload` no longer takes a `path` argument (it reloads the constructed source).

- **`CachingProvider` cache-correctness fixes** (#259). Two related defects: (1) a `DEFAULT`-reason evaluation (flag
  absent, delegate echoes the caller's default) was cached under a key that excludes the default value, so a second call
  site passing a different default received the first caller's value — labeled `CACHED` — for the whole TTL.
  `DEFAULT`-reason results are now invalidated after each lookup (like error results), so every call site gets its own
  default. (2) Hit detection used `cache.contains` followed by `cache.get`, which is not atomic — an entry expiring
  between the two calls made a fresh delegate evaluation report `CACHED` — and cost two cache operations per evaluation.
  Detection now uses a flag set inside the lookup thunk (which zio-cache runs only on a miss): one cache operation, and
  a re-evaluation after expiry is correctly reported with the delegate's reason instead of `CACHED`.

- **`CachingProvider` no longer throws `FiberFailure` into application code** (#258). Its synchronous cache lookup used
  `getOrThrowFiberFailure()`, so a delegate failure surfaced as a `zio.FiberFailure` — which extends `Throwable`, not
  `Exception`, and therefore sailed past the Java SDK's `catch (Exception)` around evaluation and was thrown into the
  caller, breaking the spec's never-throw contract and bypassing the error hooks. The lookup now unwraps the failure
  and rethrows the original `OpenFeatureError` as-is (so the SDK maps the right error code and reason), wrapping any
  other throwable in `GeneralError`. The `FiberFailure`-unwrapping logic that `CircuitBreakerProvider` already used is
  extracted into a shared `FiberFailures` helper reused by both.

### Added

- **`zio.openfeature.testkit.CachingReasonProvider`** (#257). A `FeatureProvider` decorator that reports the OpenFeature
  `CACHED` reason (spec §1.4.7) on the second and subsequent evaluation of a given flag key, delegating everything else
  to the wrapped provider. It lets tests exercise the `ResolutionReason.Cached` path against a provider (like the stock
  in-memory one) that never emits `CACHED` on its own. Not to be confused with `extras.CachingProvider`, which caches
  evaluation results — this only rewrites the reason and always re-delegates the evaluation.

- **Total (never-fails) evaluation variants** (#256, spec §1.4.10 / §1.1.7). `booleanOrDefault`, `stringOrDefault`,
  `intOrDefault`, `longOrDefault`, `doubleOrDefault`, `objOrDefault`, and `valueOrDefault[A]` return `UIO[A]` — they never
  fail, absorbing any evaluation error into the supplied default, matching the spec's promise that evaluation "MUST NOT
  throw ... always return the default value." A `resolveOrDefault[A]` details variant returns `UIO[FlagResolution[A]]`
  with `reason = Error` and `errorCode`/`errorMessage` populated, so callers can still see why the default was served.
  Both typed `FeatureFlagError`s and defects (unexpected exceptions) are absorbed (the opt-in "give me a value no matter
  what" contract), while fiber interruption is always propagated so cancellation still works. Implemented once in the
  `FeatureFlags` trait and exposed through matching companion accessors; the fallible methods are unchanged for callers
  who want to handle errors.

- **`FeatureFlags.transactionEither`** — a typed, cross-version transaction error channel (#255). On Scala 2.13,
  `transaction`'s error channel is `Compat.OrError[E, FeatureFlagError]`, which erases to `Any` (2.13 has no union
  types), disabling all typed recovery — `catchAll` yields an untyped value, `mapError`/`orElse` composition breaks, and
  a for-comprehension infers `Any` for the whole chain. `transactionEither` returns
  `ZIO[R, Either[E, FeatureFlagError], TransactionResult[A]]` identically on Scala 2.13 and 3: `Left(e)` carries the
  caller's own error from `zio`, `Right(ffe)` carries a transaction-machinery error (e.g. `NestedTransactionNotAllowed`).
  Errors are tagged at their source, which is the only place the two can be told apart — once merged into a single
  channel an `E` that equals `FeatureFlagError` is indistinguishable from a machinery error. `transaction` is now defined
  in terms of `transactionEither` (merging the tag back into `OrError`), so its behavior and error channel are unchanged.

- **Non-blocking provider initialization** (#241). Three additions so provider construction never sits on the
  application boot path:
  - **`FeatureFlags.fromAcquireAsync`** — a fallback-first async factory (`URLayer[Scope, FeatureFlags]`). It takes the
    real provider *as an effect*, builds the layer immediately on a fresh fallback (status `Ready` from time zero,
    evaluations answer fallback values), constructs the real provider in a background scoped fiber with retry/timeout,
    and hot-swaps it in when ready. Terminal construction failures run `onConstructionError` and stay on the fallback;
    the `Nothing` error channel proves at compile time that no provider failure can fail the app's layer graph. Covers
    both constructor-blocking and `initialize()`-blocking providers.
  - **`zio.openfeature.extras.DeferredProvider`** — adapts a constructor-blocking provider into an `initialize()`-blocking
    one, deferring construction to the SDK init executor. Stable metadata name, typed `PROVIDER_NOT_READY` before ready,
    a state machine that handles `shutdown()` racing an in-flight `initialize()`, and hook forwarding.
  - **`FeatureFlags.awaitReady(within)`** — semantically blocks until the provider is evaluable (`Ready`/`Stale`),
    returns early on `Fatal`, or times out, returning the status at that moment. Backed by a status change stream (no
    polling) and safe for many concurrent waiters; ideal for `/ready` probes. The internal provider-status ref is now a
    `SubscriptionRef`, and the async init watchdog's `Fatal` transition now releases the `onReady` latch and is
    observable via `awaitReady`.

### Changed

- **Per-evaluation context handling avoids per-call allocation in the common case** (#252, performance). Context
  merging now short-circuits empty layers — `merge` returns an existing instance (identity) instead of allocating a new
  context and merged map when either side is empty, so the four merge passes per evaluation cost nothing when the
  transaction/client/fiber-local/invocation layers are empty (the overwhelmingly common case). The Scala→Java context
  conversion is cached by object identity, so when the merged context is the unchanged global context it is converted
  once and reused rather than rebuilt (a fresh `MutableContext` + one `Value` per attribute) on every call; a different
  context — after `setGlobalContext` or a non-empty invocation layer — misses and is re-converted, so no explicit
  invalidation is needed, and reuse is safe because the OpenFeature contract treats the provider-facing context as
  read-only. No behavior change. (The redundant per-stage hook filter in `FeatureHook.compose` is intentionally kept —
  it is part of that public method's self-contained contract, and the pre-filter already makes it a no-op.)

- **BREAKING: per-evaluation timeout is now an `EvaluationTimeout` ADT** (#251). `EvaluationOptions.timeout` changed from
  `Option[Duration]` to `EvaluationTimeout` (`Default` | `Disabled` | `After(d)`), so a single call can now express
  "no timeout" — previously impossible (`None` fell through to the global default, whose only escape was
  `withTimeout(365.days)`). `EvaluationOptions.empty.withTimeout(d)` still bounds a call; new `.withoutTimeout` disables
  it and skips the timeout scaffolding (a per-call fiber + timer race) entirely, which matters for microsecond-latency
  in-memory providers. The 1-second default (applied to every evaluation unless overridden — a real behavioral cliff for
  cold-start remote providers) is now documented prominently, and the `EvaluationOptions` doc that wrongly claimed the
  default was "no timeout" is corrected. Migration: code that set `timeout = Some(d)` / `None` directly should use
  `.withTimeout(d)` / `.withoutTimeout` (or `EvaluationTimeout.After(d)` / `Disabled` / `Default`).

- **BREAKING: `FeatureHook.before` no longer returns hook hints** (#247). Its signature changed from
  `UIO[Option[(EvaluationContext, HookHints)]]` to `UIO[Option[EvaluationContext]]`, so a `before` hook can modify the
  evaluation context but can no longer alter the hook hints seen by later hooks and stages — hints are now immutable
  through the pipeline, as required by spec §4.5.3/§4.2.2.1. Per-hook state belongs in `HookData` (spec §4.6): the
  built-in `FeatureHook.metrics` hook was migrated to store its start time in `ctx.hookData` (mirroring
  `metricsDetailed`) instead of writing it into the hints. Migration: a `before` that returned
  `Some((newContext, newHints))` should return `Some(newContext)` and move any per-hook state to `ctx.hookData`.

- **Bump `dev.openfeature:sdk` to 1.21.0** (#239). Per-provider error detail in multi-provider strategies and
  isolated `OpenFeatureAPI` instance support now flow from the upstream fix with no further wrapper changes (our
  event hub and `apiOverride` plumbing already isolated us from the bugs this release fixes). The SDK's
  package-private `EventProvider.attach` gained a required `AutoCloseableReentrantReadWriteLock` parameter — updated
  `EventProviderBridge` (used by `CachingProvider`/`CircuitBreakerProvider` to forward delegate events) to supply a
  private lock instance; the lock is only used to serialize `emit` against a real `OpenFeatureAPI`'s state, which our
  unregistered delegates never touch. Separately, Lombok's generated builders moved to a SuperBuilder-style F-bounded
  self-type, so `ProviderEvaluation.builder[T]().value(v).reason(r)` no longer resolves under Scala 2.13 ("value
  reason is not a member of ?1") even though Scala 3 is unaffected — this only surfaced via the cross-build CI matrix,
  not local `sbt test`. Added `zio.openfeature.internal.ProviderEvaluations` (call each builder setter on a stable
  reference instead of chaining off the return value) and used it at the ~90 call sites across `core`, `extras`,
  `optimizely`, and `testkit` that build a `ProviderEvaluation`.

### Fixed

- **Centralized provider-status state machine** (#244). Every provider-status write in `FeatureFlagsLive` and the async
  init watchdog now goes through one pure, exhaustively-tested transition function
  (`internal.ProviderStatusMachine`), replacing per-site ad-hoc guards. This fixes several concrete defects:
  - **The init watchdog no longer Fatals (nor shuts down) a provider that was ever `Ready`.** It previously could not
    distinguish "never initialized" from "was `Ready`, currently in a transient `Error`", so a recoverable
    `PROVIDER_ERROR` just before the init deadline led to a permanent `Fatal` and shutdown of a live, recoverable
    provider. The watchdog now tracks an `everReady` flag and only escalates a provider that never became usable; the
    transient-error-at-deadline case leaves status `Error` with the provider running.
  - **The watchdog `Fatal` transition now publishes a `ProviderEvent.Error`** carrying `ErrorCode.ProviderFatal` (it
    previously published nothing), in addition to releasing the `onReady` latch.
  - **A `PROVIDER_ERROR` event carrying `ErrorCode.PROVIDER_FATAL` now transitions to `Fatal`** (matching the Java SDK's
    own `FATAL` state, spec 1.7.6), is sticky, and releases the `onReady` latch — previously every error event mapped to
    the recoverable `Error`, so evaluations kept flowing to a provider the SDK considered dead.
  - **Terminal states can no longer be clobbered or resurrected.** `Fatal` is sticky against every provider event; after
    an explicit `shutdown` the terminal `NotReady` can no longer be moved by a late event from the dying provider; and a
    `STALE` event can no longer stamp over `Fatal`/`ShuttingDown` (previously the stale handler had no guard at all).
  - **The 500ms `nanoTime` swap-guard heuristics are gone**, replaced by provider-identity matching on the event's
    stamped provider name: an event from a replaced/failed provider still queued on the SDK's emitter executor is
    dropped (it is still published for observers, under the *emitting* provider's name — not the current one's).
    Identity matching fails open when either the event or the current provider name is indeterminate (e.g. the SDK's
    `MultiProvider`, whose metadata name only appears after `initialize()`), so a provider still drives its own status.
    `shutdown` now also deregisters the event-bridge handlers before tearing the API down. A same-named hot-swap remains
    indistinguishable by identity alone (the swap-in-progress window still covers the swap itself).
- **Transaction overrides resolve while the provider is not ready** (#254). The provider-readiness gate
  (`checkProviderStatus`, which fail-fasts on `NotReady`/`Fatal`/`ShuttingDown`) ran before transaction override and
  transaction-cache lookup, so `transaction(overrides = Map(...))` was rejected during async init, after a failed
  hot-swap, or during shutdown — defeating the two headline uses of overrides (deterministic tests without a live
  provider, and forcing known-safe values while a provider is down). The gate is now pushed down onto exactly the paths
  that must reach the provider (`evaluateFromClient`, and `evaluateAndCache` inside a transaction); a transaction
  override or a cached evaluation resolves purely locally and no longer consults provider status. A type-mismatched
  override still fails locally with `OverrideTypeMismatch` (not `ProviderNotReady`), and a non-overridden flag inside a
  transaction is still gated because its value must come from the provider.
- **Event-delivery fixes** (#250). Three defects in `FeatureFlagsLive`'s event system: (1) the generic
  `on(eventType, handler)` rebuilt narrowed events from the typed callbacks, dropping payload fields (`errorCode`,
  `errorMessage`, `eventMetadata`) — it now delivers the original event from the stream (spec §5.1.4/§5.2.4), while
  associated-state events still fire immediately when the provider is already in that state. (2) A defect in an event
  handler killed its delivery fiber and silently unsubscribed it; handler invocations are now isolated so a failure is
  logged and the subscription is retained (spec §5.2.5). (3) The internal event hub was `Hub.dropping`, which discards
  the *newest* event on overflow and could hide the latest `ConfigurationChanged` (whose `changedFlags` aren't
  reconstructible from status); it is now `Hub.sliding`, which discards the oldest so the newest always arrives
  (spec §5.1.2).

- **Int-range `Long` values are no longer silently coerced to `Double`** (#249). At several layers a `Long` was mapped
  to `Double`, so even small longs reached providers as `Double` (breaking `instanceof Integer` targeting rules) and a
  long-typed flag evaluated through the provider's double resolver could `TYPE_MISMATCH`. Now an int-range `Long` is
  sent as an `Integer` in context attributes (`ContextConverter`), tracking details (`FeatureFlagsLive`), and HOCON
  values (`HoconProvider`), and a long-typed flag evaluation routes through the SDK's integer resolver for int-range
  values (`ClientEvaluator`). OpenFeature's `Value` has no `Long` type, so out-of-int-range longs still use `Double`
  (exact for integers up to 2^53; larger values lose precision — this bound is now documented rather than silently
  applied to all longs). Spec §3.1.2 (typed context values), §1.3.4 (typed evaluation).

- **Provider-specific resolution reasons are preserved instead of collapsed to `Unknown`** (#248). Per spec §1.4.7
  reasons are provider-extensible strings, but any unrecognized reason was mapped to `ResolutionReason.Unknown`,
  discarding the provider's actual disposition (Optimizely/flagd emit custom reasons). Added
  `ResolutionReason.Other(value)` and route non-null unrecognized reasons to it verbatim; `Unknown` now means only a
  genuinely absent (null) reason. Note: `ResolutionReason` gained a case, so exhaustive matches on it must handle
  `Other`.

- **Hook pipeline stage routing now matches the spec** (#246). Two violations in `runHookPipeline`: (1) a returned
  resolution carrying an error code (`FLAG_NOT_FOUND`, `TYPE_MISMATCH`, ...) ran *both* the `after` and `error` stages —
  per spec §4.3.6/§4.4.6 an error-code resolution is abnormal execution, so it now runs `error` only (`after` runs only
  for a clean resolution). This fixes the built-in metrics hook double-counting a single `FLAG_NOT_FOUND` as both a
  success and a failure. (2) A defect in a `before` hook skipped the `error` and `finallyAfter` stages entirely
  (violating §4.3.8/§4.4.7 and the "finally runs on every exit" contract); the whole pipeline is now wrapped so a
  before-hook defect still runs `error` and `finallyAfter` before propagating.

- **Evaluations no longer hard-fail while the provider status is `Error`** (#245). Per the OpenFeature spec, only
  `NOT_READY` (§1.7.6) and `FATAL` (§1.7.7) fail-fast; `checkProviderStatus` was also failing every evaluation with
  `ProviderNotReady(Error)` whenever a single transient `PROVIDER_ERROR` (e.g. one failed datafile poll) arrived,
  turning a degraded-but-serving provider into a total outage until a `PROVIDER_READY` re-arrived (which many providers
  never re-emit). Evaluations in `ERROR` now proceed to the provider — it serves cached values or errors on its own.
  `NOT_READY` and `FATAL` still fail-fast, and the `FeatureFlagRegistry` init handshake still fast-fails a provider that
  errors before ever becoming ready (that init-time behavior is intentional and left to the status-state-machine rework
  in #244).

- **`FeatureFlagRegistry.getClient` no longer hangs when provider registration throws** (#242). `FeatureFlags.buildAsync`
  wrapped the synchronous Java SDK registration calls (`api.setProvider`, `provider.getMetadata`) in `ZIO.succeed`, so a
  throw became a ZIO *defect* rather than a typed error. Combined with `runBuild` handling only typed failures, such a
  defect left the registry's per-domain `Promise` never completed and never evicted — every current and future
  `getClient(domain)` caller blocked forever. Registration is now wrapped in `ZIO.attempt` (surfacing throws as typed
  `ProviderInitializationFailed`), and `runBuild` settles and evicts the entry on any failure cause (typed or defect),
  restoring the documented "a failed initialization is not cached — a subsequent call retries" contract.
- **`FeatureFlags.shutdown` no longer tears down sibling clients that share an `OpenFeatureAPI`** (#243). `shutdown`
  called `api.shutdown()` unconditionally, so shutting down one client shut down every other client on the same API —
  including, for the `FeatureFlagRegistry` (whose domain clients share one API) and the global-singleton factories,
  clients the caller never touched. `shutdown` now only shuts the API when the instance solely owns it; a shared-API
  (registry/domain) client leaves the shared API and its provider untouched — both are owned by whatever owns the API
  (e.g. the registry, which tears every provider down once on its own scope close) — and releases only its own state.

### Added

- **Scope-managed Optimizely construction** (#208). `OptimizelyProvider.scoped(...)` and the (now scope-owning)
  `layer(...)` shut the provider down — stopping datafile polling and the SDK's HTTP client, with a bounded
  finalizer — when the surrounding scope closes, even if the provider never reached a `FeatureFlags` layer or its
  initialization failed.
- **`OptimizelyProviderConfig`** (#208) with `pollingInterval` and `blockingTimeout` knobs (SDK defaults: 5 minutes
  / 10 seconds), so tests and operators no longer need to hand-roll `HttpProjectConfigManager` construction to tune
  polling.

### Changed

- **`FlagType` decoders no longer coerce silently** (#187). Lossy and surprising conversions now fail with `Left`
  (surfacing as `TypeMismatch` / `OverrideTypeMismatch` instead of a wrong-but-plausible value):
  - `Int`/`Long`: fractional doubles are rejected (previously truncated, e.g. `42.9 → 42`); out-of-range longs are
    rejected (previously wrapped).
  - `Boolean`: numbers are rejected (previously C-style `n != 0`).
  - `String`: only strings decode (previously any value via `toString`, and `null` as `""`).
  - `Float`: doubles outside Float range are rejected (previously overflowed to `±Infinity`); precision rounding
    within range is still accepted.
  String parsing of numerics/booleans (e.g. `"42"`, `"true"`) is unchanged.
- **`trackedEvents` is bounded to the last 1000 events** (oldest dropped). The recorder previously grew without
  limit, leaking memory in long-running apps that call `track` per request; it is a test/debug affordance —
  providers still receive every `track` call. (#174)
- **Default per-evaluation timeout is now 1 second** (release hardening). `evaluationTimeout` defaults to
  `Some(1.second)` across the factory methods (`fromProvider`, `fromProviderAsync`, `fromMultiProvider*`, …);
  previously it was `None`, so a hung provider could block the calling fiber indefinitely. Worst-case evaluation
  latency is now bounded out of the box. Raise it with an explicit `evaluationTimeout = Some(largerDuration)`, or
  suppress it with `None`; a per-call `EvaluationOptions.empty.withTimeout(d)` still takes precedence. New public
  constant: `FeatureFlags.DefaultEvaluationTimeout`. **Migration:** providers that make synchronous per-evaluation
  network calls on slow links may now surface `FeatureFlagError.ProviderError`; pass `evaluationTimeout = None` to
  restore unbounded behavior.

### Fixed

- **Async-init watchdog now shuts down stalled providers** (release hardening). When `initTimeout` fires and a
  provider still hasn't become `READY`, the watchdog transitions status to `Fatal` *and* calls `provider.shutdown()`,
  so a stalled provider's background threads (datafile pollers, HTTP clients) are terminated instead of outliving the
  layer. The shutdown is gated on the transition, so a provider that became ready before the timeout is left untouched.

- **Optimizely provider no longer polls (or blocks) before `initialize()`** (#208). `OptimizelyProvider.make` used
  to start the SDK's background datafile poller at construction and block up to the SDK's 10s `getConfig` timeout —
  against an unreachable CDN or a bad key (403), a provider that was merely constructed (e.g. in a test) left a
  retry loop polling forever and stalled construction. Construction now performs no network activity; polling starts
  inside `initialize()` and stops at `shutdown()`.
- **`HoconProvider` reports spec-correct error codes.** A config value of the wrong type now surfaces as
  `TYPE_MISMATCH` and an unparseable value as `PARSE_ERROR`, instead of a GENERAL error wrapping a
  `ConfigException`. (#188)
- **`shutdown` clears ZIO API-level hooks and rejects in-flight evaluations.** API-level hooks (added via
  `addZioApiHook`) previously survived shutdown, and the `ShuttingDown` status was unreachable; shutdown now
  transitions through `ShuttingDown` (evaluations fail with `ProviderNotReady(ShuttingDown)`) and ends at
  `NotReady`. (#183)
- **Nested `Instant` attributes survive the SDK round-trip.** Instants inside lists and structs were converted to
  strings on the way into the Java SDK and came back as `StringValue`, silently breaking date-based targeting on
  nested attributes. The Long → Double 2^53 precision limit is now documented on `AttributeValue.LongValue`. (#184)
- **Hook stages observe the context modified by before hooks.** The `after`, `error`, and `finallyAfter` stages
  previously received the pre-`before` evaluation context, so hooks logging or tagging by context saw different
  attributes than the evaluation actually used (spec §4.3.5–4.3.8). (#178)

## [0.9.1] — 2026-06-04

### Fixed

- **Provider hooks no longer execute twice per evaluation.** The ZIO hook pipeline was including provider hooks from
  `getProviderHooks()` in `allHooks`, while the Java SDK's `client.getXxxDetails()` call already runs them internally.
  Removed the duplication — provider hooks now fire exactly once per evaluation as the spec requires. (#167)

### Added

- **ZIO API-level hook registration.** `FeatureFlags` now exposes `addZioApiHook`, `addZioApiHooks`,
  `clearZioApiHooks`, and `zioApiHooks` for registering `FeatureHook` instances at the API level (spec §4.4.1 level 1).
  API hooks run before client-level hooks on every evaluation (`API → Client → Invocation`). `FeatureFlagRegistry`
  propagates API hooks to all existing and future domain clients via `addZioApiHook`. (#166)

### Changed

- **FP idiom improvements.** Side effects on `HookData` inside ZIO for-comprehensions now use `_ <- ZIO.succeed(...)`
  instead of `_ = ...` to keep mutations explicit in the effect graph. `contextValidator` replaced a mutable
  `List.newBuilder` with functional composition. `CircuitBreakerProvider.checkDelegateState` no longer uses a `return`
  statement — restructured to `Try(...).toOption match { ... }`.

## [0.9.0] — 2026-05-13

### Added

- **Lifecycle and concurrency test coverage for `OptimizelyFeatureProvider`.** `OptimizelyProviderLifecycleSpec` covers
  double-initialize, double-shutdown, shutdown-before-initialize, evaluations before init / after shutdown, the full
  NOT_READY → READY → NOT_READY transition, NOT_READY → ERROR on failed init, and concurrent `initialize` from N
  threads converging on READY. `OptimizelyProviderConcurrencySpec` stress-tests 1000 parallel boolean evaluations and
  500 mixed-type evaluations racing init and shutdown — surfacing torn reads, NPEs, or deadlocks if present. (#158)
- **Provider initialization hardening.** All `FeatureFlags.fromProvider*` factories accept a new `initTimeout` (default
  30 s). Sync init blocks no longer than that bound; async init transitions `ProviderStatus` to `Fatal` if the provider
  hasn't become ready in time. The sync path also verifies the provider's `getState()` after `setProviderAndWait`
  returns, failing layer build instead of silently marking the layer `Ready` on a misconfigured provider.
- **Typed `FeatureFlagError` cases for operator-actionable failures.** `Unauthorized(reason)` and `Unreachable(cause)`
  are now first-class error cases alongside `ProviderError(Throwable)`. A shared classifier
  (`FeatureFlagError.classify`) maps known network and HTTP-auth exception shapes to the right typed case at every
  evaluation/tracking call site.
- **Validated OFREP construction.** `OFREPProvider.make(baseUrl)` and `OFREPProvider.layer(baseUrl)` parse and validate
  the URL (non-empty, supported scheme, non-empty host) before touching the contrib provider. Configuration mistakes
  surface as `FeatureFlagError.InvalidConfiguration` at layer build time, not at first evaluation.
- **Optimizely provider module (`zio-openfeature-optimizely`).** New sub-project integrating with the Optimizely Java
  SDK directly (`com.optimizely.ab:core-api` + `core-httpclient-impl`), since the upstream contrib provider isn't
  published to Maven Central yet. Includes `OptimizelyProvider.make(sdkKey)` for the CDN path,
  `make(sdkKey, datafileUrl)` for self-hosted Optimizely Agent, and `fromOptimizelyClient` as an escape hatch.
  Full guide at `docs/optimizely.md` (init timeout tuning, self-hosted Agent, `CircuitBreakerProvider`
  composition, testing patterns, alerting matrix).
- WireMock-backed failure-mode integration suites:
  - **OFREP** (`OFREPFailureModeSpec`) — 4xx, 5xx, connection reset, evaluation timeout, pre/post server-stop transition.
  - **Optimizely** (`OptimizelyProviderIntegrationSpec`) — happy path, 403/404/500 datafile fetch failures, slow
    response past `initWait`, connection reset, and datafile revision change (`PROVIDER_CONFIGURATION_CHANGED` fires
    on second poll).
- `ProviderInitFailureSpec` covering sync `initialize()` throws, async ERROR-event handling, recovery, and the
  documented Java-SDK-catches-provider-throws boundary.
- `ValueRoundTripSpec` — property-based coverage of `AttributeValue` / `EvaluationContext` round-tripping through the
  Java SDK boundary; 10 properties × 200 samples each.
- `ConcurrentEvaluationSpec` — 200 fibers × 10 evaluations under a `READY → ERROR → READY` status transition; proves
  no defects, no leaks, no deadlock, and correct final status.
- `sbt-mima` plugin wired in; `mimaReportBinaryIssues` runs in CI. `mimaPreviousArtifacts` is empty until the first
  post-mima release tag — the first 1.0 release sets the baseline.
- CI matrix expanded to JDK 17 + 21 × Scala 2.13 + 3.3. Format check, mima, and examples compilation each run as
  separate jobs for clearer signal.
- `examples/ofrep-init-timeout/` and `examples/testkit-app/` reference implementations showing the recommended
  production patterns (init timeout + circuit breaker composition; testing app code against `TestFeatureProvider`).
- Top-level `NOTICE` file with attributions for OpenFeature SDK, OFREP contrib, Optimizely SDK, ZIO, ZIO Cache,
  Typesafe Config, and WireMock.
- `docs/providers.md`: new "Choosing a strategy — sync vs async, with vs without fallback" section with a decision
  matrix, watchdog semantics under each cell, the cold-start "all defaults" gap, recovery semantics under `Fatal`,
  and `initTimeout` tuning guidance.
- `docs/optimizely.md` §7: expanded healthcheck guidance for readiness gating. New §8 "Choosing a topology" with
  three named patterns (Optimizely-only async with watchdog, Optimizely-only sync with fail-fast boot, Optimizely
  + `EnvVarProvider` hybrid for critical flags) and a decision table indexed by workload type.

### Changed

- `FeatureFlagsLive`'s evaluation and tracking paths now route every `ProviderError` construction through
  `FeatureFlagError.classify`. `ProviderError(Throwable)` remains the fallback for unclassified causes; the visible
  change is that auth-related and network-level failures now surface as the new typed cases.

### Deprecated

- `OFREPProvider.apply()`, `OFREPProvider.apply(baseUrl)`, and `OFREPProvider.fromOptions(options)` — replaced by the
  validated `make` / `layer` factories. The throwing factories remain for backwards compatibility but will be removed
  in a later major release.

### Fixed

- **Optimizely `PROVIDER_CONFIGURATION_CHANGED` events now reach OpenFeature `Client` listeners on every datafile
  update, not just the initial load.** `HttpProjectConfigManager` and the `Optimizely` client each construct their own
  `NotificationCenter` by default; without sharing, the manager fires `UpdateConfigNotification` on its private centre
  while handlers registered through `Optimizely.addUpdateConfigNotificationHandler` (the API our provider's
  `initialize` uses) live on the client's centre. `OptimizelyProvider.buildClient` now allocates one
  `NotificationCenter` and passes it to both builders. Initial loads worked already because
  `OptimizelyFeatureProvider.initialize` polls `optimizely.isValid` directly to count down its init latch, so the bug
  only manifested as silent event drops on revision changes after init. Two regression tests added (structural —
  `clientCtr eq mgrCtr`; behavioural — WireMock revision-bump + `Client.onProviderConfigurationChanged`). (#161)
- **`OptimizelyFeatureProvider.decide()` no longer throws from a closed HTTP client after `shutdown()`.** Surfaced
  while writing the new lifecycle spec: `optimizely.isValid()` post-shutdown re-enters the polling HTTP client (closed
  by then) and Apache HttpClient throws an `IOException`. `decide` now checks the provider's own `stateRef` first
  (short-circuits with `PROVIDER_NOT_READY` for NOT_READY / ERROR states without touching the SDK) and wraps the
  defensive `isValid` probe in `Try`. Check order also changed: provider state precedes targeting-key validation,
  since a non-ready provider makes the caller's context irrelevant. (#158)
- **`FeatureFlagsLive.setProvider` reliably leaves status at `Error` after a failed swap.** A race in the async
  `PROVIDER_READY` bridge could overwrite the explicit `Error` transition: a stale Ready event still pending on the
  OpenFeature SDK's emitter executor (cached thread pool, no ordering guarantee) would fire after `tapError` set
  `Error` and reset it to `Ready`. `setProvider` now stamps a `recentSwapFailureAt` timestamp before writing
  `statusRef.set(Error)`, and `readyHandler` switches from unconditional `set(Ready)` to a state-aware `update`:
  `NotReady`/`Stale` → `Ready` always, `Error` → `Ready` only if more than 500 ms have elapsed since the last failed
  swap. Eliminates the intermittent `FeatureFlagRegistrySpec.failed setProvider does not update providers map`
  failure observed in CI; 30/30 consecutive local runs after the fix. (#162)

## [0.8.0] — earlier

Prior versions tracked release-by-release in [GitHub Releases](https://github.com/EtaCassiopeia/zio-openfeature/releases).
Notable milestones:

- **v0.8.0**: OFREP provider module (`zio-openfeature-ofrep`) with WireMock-backed tests; circuit-breaker hardening.
- **v0.7.x**: `MultiProviderStrategy` aliases; deterministic `AsyncReadyLayerSpec` under `TestClock`.
- **v0.6.x**: Centralized type dispatch in `ClientEvaluator`; behavior controls on `TestFeatureProvider`;
  `asyncReadyLayer` and the layer-selection guide.
- **v0.5.x**: `CircuitBreakerProvider`; configurable evaluation timeout; structured logging hook; detailed metrics
  hook; runtime provider replacement (hot-swap); domain-scoped provider registry.
- **v0.4.x**: `extras` module (HOCON, env-var providers, caching wrapper); recursive `StructValue` merge;
  context-merge-order fix per spec; batch `addHooks`.
- **v0.3.x**: OpenFeature spec compliance features; tracking API; invocation-level hooks; provider lifecycle event
  handlers; client-level evaluation context.
- **v0.2.x**: `Fatal` provider status for unrecoverable errors.
- **v0.1.x**: Initial ZIO wrapper around the OpenFeature Java SDK.

## Maintaining this file

Every user-visible change (new public API, behaviour change, bug fix that affects callers, deprecation, removal,
or security fix) MUST add an entry to `[Unreleased]` in the same PR that introduces it. The release process
promotes `[Unreleased]` to the new version section when a release tag is cut.

Internal refactors that don't change behaviour or surface area don't need a CHANGELOG entry. When in doubt: write one.

[Unreleased]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v2.2.1...HEAD
[2.2.1]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v2.2.0...v2.2.1
[2.2.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v2.1.0...v2.2.0
[2.1.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v2.0.0...v2.1.0
[2.0.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.2.1...v2.0.0
[1.2.1]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.1.2...v1.2.0
[1.1.2]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.1.1...v1.1.2
[1.1.1]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.1.0...v1.1.1
[1.1.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v0.9.1...v1.0.0
[0.9.1]: https://github.com/EtaCassiopeia/zio-openfeature/compare/v0.9.0...v0.9.1
[0.9.0]: https://github.com/EtaCassiopeia/zio-openfeature/releases/tag/v0.9.0
[0.8.0]: https://github.com/EtaCassiopeia/zio-openfeature/releases/tag/v0.8.0
