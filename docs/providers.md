# Wiring a provider

A `FeatureFlags` layer wraps one [OpenFeature](https://openfeature.dev/) provider.

## Use any OpenFeature provider

```scala
--8<-- "Providers.scala:any-provider"
```

Any provider written for the [OpenFeature Java SDK](https://openfeature.dev/docs/reference/technologies/server/java)
works, for example [flagd](https://flagd.dev/), [LaunchDarkly](https://launchdarkly.com/) or
[Flagsmith](https://flagsmith.com/), from `"dev.openfeature.contrib.providers" % "<name>"`. This library adds
[HOCON, environment variable](extras.md), [OFREP](ofrep.md) and [Optimizely](optimizely.md) providers; for tests use
`TestFeatureProvider` from the [testkit](testkit.md).

## Pick a factory

| You want | Use |
|:--|:--|
| Start the provider first, failing at startup if it cannot | `FeatureFlags.fromProvider(provider)` |
| Start the app at once; the provider readies in the background | `FeatureFlags.fromProviderAsync(provider)` |
| A domain, hooks, timeouts or other settings | `FeatureFlags.fromProvider(provider, FeatureFlagsConfig.default.with...)`; add `.withAsyncInit` for an async start, since `fromProviderAsync` takes no config |
| Several providers asked in order | [`FeatureFlags.multiProvider(providers)`](#ask-several-providers-in-order), then any factory above |
| Serve a fallback while a slow provider is built | [`FeatureFlags.fromAcquireAsync`](#start-on-a-fallback-fromacquireasync) |
| One client per domain, created on demand | [`FeatureFlagRegistry.fromProvider`](#one-client-per-domain-featureflagregistry) |

```scala
--8<-- "Providers.scala:shorthands"
```

## Configure it with `FeatureFlagsConfig`

```scala
--8<-- "Providers.scala:config"
```

**Configuration objects.** Every config in the library (this one, `AcquireConfig`, and the ones the extras, OFREP and
Optimizely modules take) is built from `default`, or from `OFREPProviderConfig(baseUrl)` and
`OptimizelyProviderConfig(sdkKey)`, and changed with `with<Field>` methods that each return a copy. An `Option` field
takes the bare value (`withDatafileUrl(url)`). There is no `copy` or `unapply`, and no `apply` beyond those two. A few setters do not follow
the field name: `withoutEvaluationTimeout`, `withAsyncInit` and `withSyncInit`, `withHook` beside `withHooks`, and
`withIsolatedApi`.

| Field | Default | Setter | What it does |
|:--|:--|:--|:--|
| `domain` | none | `withDomain(d)` | Binds the client to a named [domain](#domains). |
| `version` | none | `withVersion(v)` | Reported by `clientMetadata`. |
| `initialHooks` | none | `withHooks(list)`, `withHook(h)` | Client-level [hooks](hooks.md) from the start. |
| `evaluationTimeout` | `Default`: 1 second | `withEvaluationTimeout(d)`, `withoutEvaluationTimeout` | Bounds each evaluation (`Default`, `After(d)` or `Disabled`); see [Evaluating flags](evaluating.md). |
| `initTimeout` | 30 seconds | `withInitTimeout(d)` | Bounds initialization. |
| `initMode` | `InitMode.Sync` | `withAsyncInit`, `withSyncInit` | [Sync or async start](#sync-or-async-start). |
| `apiOwnership` | `ApiOwnership.Auto` | `withApiOwnership(o)`, `withIsolatedApi` | [Whether shutdown stops the API](#who-shuts-down-the-api). |
| `contextSource` | empty | `withContextSource(s)` | Ambient [context](context.md) read on every evaluation. |
| `fallbackLogging` | `FallbackLogging.Default` | `withFallbackLogging(p)` | Logging of a served `*OrDefault`: `Off`, `Always` or `Throttled(window)`. |
| `maxAbandonedCalls` | 256 | `withMaxAbandonedCalls(n)` | Cap on timed-out provider calls still running; beyond it evaluations fail fast with `ProviderError`. At least 1. |

A duration longer than `Duration.Infinity` (about 292 years) means the same as `Duration.Infinity`.

## Sync or async start

|  | Sync (`fromProvider`, default) | Async (`fromProviderAsync`) |
|:--|:--|:--|
| The layer is ready | once the provider is `Ready` or `Stale` | at once; evaluations fail with `ProviderNotReady` until then |
| Slower than `initTimeout` | fails with a `TimeoutException` | status `Fatal`, `Error` event with `ProviderFatal`; not for a provider that has initialized and reports an error |
| `initialize()` fails | fails with a `GeneralError` (`FatalError` for a fatal outcome) carrying the provider's message | status `Error`, then `Fatal` once `initTimeout` passes, unless the provider became ready first |

Either way the provider is shut down once it has failed, unless the library is reusing a provider you registered, or
another live instance that has not failed on it is bound to it. A provider stuck in `initialize()` often can't shut down
either, so that `shutdown()` is abandoned rather than awaited: the sync build waits for it at most `initTimeout`
(capped at 15 seconds), and the async `Error` event is published before it starts. A provider the async watchdog shut
down stays registered with the Java SDK, but the library's wrapper does not call its `shutdown()` a second time. A
provider you registered with the API yourself and the library reused is not shut down here: the SDK calls its
`shutdown()` when the API shuts down or the provider is replaced, and can call it twice when the two race (see
[Sharing the SDK](#sharing-the-sdk)).

Use sync when serving a default is worse than not starting: a wrong SDK key then stops the app. Use async to start
fast and gate traffic on [readiness](lifecycle.md#wait-until-the-provider-is-ready), or use a
[fallback](#start-on-a-fallback-fromacquireasync).

## Who shuts down the API

Shutting the OpenFeature API down stops every provider registered on it.

| `apiOwnership` | On shutdown |
|:--|:--|
| `ApiOwnership.Auto` (default) | `Owned` without a domain, `Shared` with one. |
| `ApiOwnership.Owned` | Shuts down the API and its providers. |
| `ApiOwnership.Shared` | Leaves the API and provider running for other clients. The instance still refuses `setProvider` once its scope has closed. |
| `ApiOwnership.Isolated` (`withIsolatedApi`) | A private API for this instance alone, which it owns and shuts down. |

Closing an owning layer's scope waits for a [provider swap](#replace-the-provider-at-runtime) in flight before it
shuts the API down, as `shutdown` does.

!!! warning
    A domain client with the default ownership (`Auto`, which is `Shared` for a domain client) never shuts its provider down. If the provider holds threads or
    connections, set `Owned` or use a [`FeatureFlagRegistry`](#one-client-per-domain-featureflagregistry).

```scala
--8<-- "Providers.scala:owned-domain"
```

## Sharing the SDK

By default every instance uses the process-global `OpenFeatureAPI`, the one the Java SDK and other JVM libraries see.
One API has one default slot and one slot per domain, so instances on it are not independent:

- **Binding a slot that already holds a provider** replaces it: once the new provider is ready, the SDK shuts the
  previous one down, under whatever instance was using it. The build logs a warning naming the slot and both
  providers.
- **An owner's shutdown or scope close tears the API down** for every instance on it. The others then report
  `NotReady`, as after their own `shutdown`: typed reads fail with `ProviderNotReady`, and `*OrDefault` reads serve
  the default. A `FeatureFlagRegistry` does the same to its clients when its scope closes. A build on that API while
  the owner tears it down fails with an `IllegalStateException` ("being shut down by the instance that owns it") and
  binds nothing, and so does one that had started before the teardown but not yet bound its provider; building again
  once the owner's shutdown has returned works. When several instances own the API, the first shutdown or scope close
  tears it down for all of them: a later one, by the same owner or another, leaves what was built since alone.
- **Two instances swapping off one provider.** The SDK queues the shutdown of the provider a swap replaces when the
  swap binds, keyed by that provider's registration, and runs it once the new provider has initialized. While one
  instance's swap moves its slot off a provider, another instance's swap off the same provider from another slot fails
  with `ProviderInitializationFailed` (a `ShutdownQueued` cause), and so does a swap off one a timed-out swap's late
  `initialize()` still holds: the second swap would queue the shutdown again, or bind it back under a new registration
  that the first shutdown then closes while it serves. So does a swap to such a provider, or a build on it, while no
  slot holds it. A build that replaces a provider in its slot, most often a `FeatureFlagRegistry` retry of a domain
  whose build failed, with another provider, counts as a swap off that provider until the new provider's
  `initialize()` returns: the build fails the same way while another slot's swap moves off that provider, and a swap
  off it from another slot, or to it while no slot holds it, fails while the new provider initializes. Nothing
  changes; retry once the other swap, or that late `initialize()`, has ended and the SDK has run the shutdown it queued
  then. Binding such a provider again with the API yourself (`api.setProvider`) is unsupported: if that swap's
  provider then initializes, the SDK shuts yours down while your slot serves it. A swap that has returned may still
  have that shutdown waiting on the SDK's executor. The library tracks it for the providers it wraps, and refuses to
  install one again until it has run. It cannot see it for a provider you registered yourself: installed again right
  after a swap moved off it, that provider can be shut down by the queued call while it serves, so wait for its
  `shutdown()` first. Swapped off one slot and then another in quick succession, it can also see a second
  `shutdown()`, so make it safe to call twice. Providers the library wraps absorb it. A swap that fails within three
  seconds of a sibling's swap off a provider the two shared does not roll back to it: it stays on the failed provider
  with status `Error`, since that provider could still be shut down by the sibling's queued call; retry shortly.
- **What is per instance and what is shared.** `setGlobalContext` and `addZioApiHook` belong to this instance
  (`addZioApiHook` is API level in the hook order, not shared across instances). `addApiHook` and `clearApiHooks` act
  on the shared Java API.

- **A provider you registered with the API yourself** is reused as it is: in its own slot, or under any domain when
  it is in the default slot or under a domain an instance was built on. The instance binds that registration and the
  SDK runs no second `initialize()`. The SDK keeps owning it, so its events reach the status through the SDK's own
  delivery, in no fixed order unless the provider awaits each emission (see [events](lifecycle.md)), and
  `api.getProvider()` returns it. Every other provider is registered through the library's wrapper, which
  `api.getProvider()` returns instead. A provider registered directly under a domain no instance was built on is not
  reused, since the library cannot see that slot: an `EventProvider` fails the build with the SDK's "already attached"
  error, and any other provider is initialized again, and a failure, or a swap off that wrapper, shuts it down too. Bind it
  through the library instead. A domain-scoped provider a slot the library can see holds cannot be bound to a second
  domain at all: the build fails with the SDK's error. For a provider reused as it is, a build that fails on it, or an
  init deadline that passes, leaves it running in its slot, for the API's shutdown or its next successful replacement.
  Make its `shutdown()` safe to call twice. When a swap moves one slot off it while another domain slot still holds it,
  the SDK decides on its executor, after the swap, whether to shut it down. If the API shuts down first (an owner's
  close, a registry's close), that late decision finds the provider no longer registered and shuts it down a second
  time (OpenFeature Java SDK 1.23.0). Providers the library wraps absorb the second call.
  The one case the library does shut it down: an instance that owns the API swapped it out, the swap timed out and the
  new provider then failed, and no slot the library can see held it, so nothing else would have.

To keep instances apart, give each one `FeatureFlagsConfig.default.withIsolatedApi`, a domain of its own, or build them all
from one [`FeatureFlagRegistry`](#one-client-per-domain-featureflagregistry).

## Ask several providers in order

`FeatureFlags.multiProvider` combines providers into one (the Java SDK's `MultiProvider`). Pass it to any factory:

```scala
--8<-- "Providers.scala:multi-provider"
```

The strategy decides when the chain moves on:

| Strategy | Moves on when a provider | Stops at |
|:--|:--|:--|
| `MultiProviderStrategy.firstMatch` (default) | reports `FLAG_NOT_FOUND` | the first answer that is not "flag not found", including an error |
| `MultiProviderStrategy.firstSuccessful` | reports any error, including `FLAG_NOT_FOUND` | the first answer without an error |

```scala
--8<-- "Providers.scala:multi-provider-strategy"
```

- A provider must answer `FLAG_NOT_FOUND` for a key it does not hold; reason `DEFAULT` with no error code counts as a
  match and ends the chain.
- When no provider has the flag, `firstMatch` gives `FLAG_NOT_FOUND` (the caller's default); `firstSuccessful` gives a
  `GENERAL` error carrying every provider's error.
- A custom strategy implements `MultiProviderStrategy.CustomStrategy` and is passed as
  `MultiProviderStrategy.Custom(strategy)`; the built-in ones are `MultiProviderStrategy.FirstMatch` and
  `MultiProviderStrategy.FirstSuccessful`. For `track` in a chain, see [Tracking](tracking.md);
  for a `DeferredProvider` member, see [Extras](extras.md#deferred-provider).
- The chain's status is the worst of its members' (`Fatal`, then `NotReady`, `Error`, `Stale`, `Ready`), as the
  specification's Multi-Provider appendix prescribes. A member's `READY`, `STALE` or `ERROR` event counts from the moment
  its own `initialize()` has returned, also while another member is still starting. Once the chain has initialized, it
  reaches your handlers, with that member's details, only when it changes the chain's status; a member's configuration
  changes always do, also during the start. Under `firstSuccessful` one `Fatal` member therefore makes the whole chain `Fatal`,
  although another member could answer. A member that sends no events (not an `EventProvider`, such as a
  `DeferredProvider`) counts as `Ready` once the chain has initialized. This also holds once a failed initialization
  of the chain has been retried, for example by a registry's next `getClient`. A status a member reported before the
  chain was initialized again no longer changes the chain's status, however late it is delivered. A late configuration
  change still reaches your handlers, unless the chain was shut down in between.
- A chain can therefore come up in another status than `Ready`. A sync build then fails when a member is in `ERROR` or
  `FATAL` by the time the last one has started, with that member's message, as it does for a single provider. Use
  `fromProviderAsync` to start anyway: the status is `Error`, evaluations are answered, and it recovers with the member.
  `setProvider` to such a chain succeeds, and the status is `Error` or `Fatal`. Your ready handlers may run as well,
  since the Java SDK reports `READY` for every `initialize()` that returns: go by `providerStatus`. A chain you register
  with the Java SDK yourself reads `READY` there until its status next changes, although its `getState` is right.
  A [circuit breaker](extras.md#circuit-breaker-provider) as a member states its own status: `Stale` when a state poll
  opened its circuit, so the chain builds and `firstSuccessful` answers from the next member, and `Error` or `Fatal`
  when its provider sent `ERROR` while it started, which fails a sync build.
- A chain passes its events on one at a time, in the order its status changed, whichever members caused the changes, so
  `providerStatus` ends on the chain's last status. None is passed on once the `shutdown()`, or the next `initialize()`,
  that ended them has returned, unless one is held up for more than 3 seconds or that call was interrupted. For the
  order in which your own handlers run, see [Lifecycle and events](lifecycle.md).
- Shutting the chain down shuts down every member, all at the same time, and returns once every member's
  `shutdown()` has returned, even when the caller is interrupted: one that never returns keeps none of the others from
  shutting down. If a member's `shutdown()` throws, the chain's `shutdown()` fails once all of them have run, with the
  first member's failure and the others suppressed on it. An exception is thrown as it is; an `Error` arrives as the
  cause of a `RuntimeException`.
- A chain shut down while its `initialize()` is running fails that call and is not `Ready`; it can be initialized again.
  A member that has not started by then is not initialized any more. One whose `initialize()` is running is shut down at
  once; if it comes up all the same, the chain's next `shutdown()` shuts it down again.
- Every `shutdown()` of the chain waits until no member is still shutting down, also when another call, or a failed
  start, told it to. A call fails only with the failures of the members it shut down itself. An interrupt of any of these
  calls reaches each member still shutting down, once. A `shutdown()` of the chain made from inside a member's own
  `shutdown()`, or that of a member of a chain nested in it, does nothing. A member must not hand that call, or a
  shutdown of the API holding the chain, to another thread and wait for it: that thread waits for the member in turn.
- A chain that fails to initialize, whatever the failure, has shut its members down in the same way. When no thread can
  be started for a member, as at the process's thread limit, it is shut down on the caller's thread: such members go one
  after the other, so one that never returns holds up those after it.
- A chain fails to start with a member's own exception, the first `PROVIDER_FATAL` one in list order or else the first
  failure, and the others suppressed on it. It waits for every member's `initialize()` first. A member that came up and
  then reported `FATAL` counts too, unless it has reported `READY` again: the chain then fails with a `FatalError`
  carrying that message. An `Error` thrown by a member arrives as the cause of an `ExecutionException`.
- A registry therefore does not initialize a chain with a fatal member again. Because a failed start shuts the members
  down, and `CachingProvider`, `CircuitBreakerProvider` and `DeferredProvider` cannot start again after a shutdown,
  any failed start of a chain with such a member becomes final at the registry's next `getClient`, also the retry of a
  chain that came up in `ERROR`.
- The chain takes over its members' event channels, as the SDK does for a registered provider. A member whose channel
  something else already holds (it is also registered with an API, sits in another chain, or appears twice in this
  one) keeps it, and counts in this chain as a member that sends no events.
- A chain with a domain-scoped member, however deeply nested, serves one domain: binding it to a second one fails with
  the SDK's error, as it does for that member on its own. Give each domain its own chain, with its own instance of that
  member. One such instance in two different chains is not caught: the SDK sees two providers and accepts both, and the
  second binding initializes the member again, so both domains then serve the second one's values. A hand-built
  `MultiProvider` does not report a domain-scoped member either.

??? note "Hand-built `MultiProvider`"
    Unlike `FeatureFlags.multiProvider`, a `new MultiProvider(...)` fails `long` reads of integer values with
    `TYPE_MISMATCH` (wrap it in [`IntegerWideningLongProvider`](extras.md#integer-widening-long-provider)) and drops
    `track` events.

## Start on a fallback: `fromAcquireAsync`

Some providers do network work in the constructor, so even `fromProviderAsync` blocks. `fromAcquireAsync` takes the
provider as an effect: the layer starts at once on a fallback while a background fiber builds, verifies and initializes
the real provider, then switches to it without registering it again. The SDK holds the library's wrapper, as with every
factory, and its metadata names the provider serving. The status is `Ready` throughout. A state the fallback
reported meanwhile, stale or error, does not outlive the switch: the status and the SDK's slot take the stack's state,
and a handler of the provider's events sees it once.

![fromAcquireAsync: the fallback answers while a background fiber acquires, verifies and initializes the real provider, then switches to it; the status stays Ready and AcquireStatus moves from Constructing to Live.](assets/acquire.svg)

```scala
--8<-- "Providers.scala:acquire"
```

The layer's error type is `Nothing`: a real provider that never comes up is retried, reported to
`onConstructionError`, and the fallback keeps serving.

`fromAcquireAsync(acquire, fallback, config, acquireConfig)` takes two effects and two settings objects;
`fromAcquireAsync(acquire, fallback)` and `fromAcquireAsync(acquire, fallback, config)` use the defaults for the rest.

| Argument | Meaning |
|:--|:--|
| `acquire` | Builds the real provider. The library shuts down every provider it returns, exactly once, so don't call `shutdown()` from a finalizer. Its `Scope` is for the provider's other resources, and closes after that `shutdown()` has returned, even one that outlasts the OpenFeature SDK's 3 s wait (up to 15 s). |
| `fallback` | Builds a fallback; runs again for the swap, so return a fresh instance each time. Its `Scope` is for that instance's resources: the layer's for the first fallback, and its own for the fresh one, which closes after that fallback's `shutdown()`. It must not fail: the layer dies when the fallback does not start, also when it is a chain with a member in `ERROR` or `FATAL`. |
| `config` | A [`FeatureFlagsConfig`](#configure-it-with-featureflagsconfig): domain, version, hooks, timeouts (`initTimeout` bounds the swapped-in provider's initialization), API ownership, context source, fallback logging and `maxAbandonedCalls`. `initMode` does not apply: the fallback serves at once and the real provider always comes later. |
| `acquireConfig` | An `AcquireConfig`: what only this path takes, below. |

| `AcquireConfig` | Default | Meaning |
|:--|:--|:--|
| `withVerify(f)` | accept | Checks the real provider before the swap; a failure is a failed attempt ([below](#verify-the-candidate)). |
| `withCompose(f)` | `FeatureFlags.defaultAcquireCompose` | Combines real and fallback into the swapped-in provider. The default asks the real one first and falls back on any error. |
| `withConstructionRetry(s)` | `Schedule.recurs(3) && Schedule.exponential(1.second).jittered` | Retries `acquire` plus `verify`. |
| `withConstructionTimeout(d)` | 30 seconds | Bounds one attempt. |
| `withOnSwapped(effect)` | nothing | Runs once the real provider serves. |
| `withOnConstructionError(f)` | nothing | Runs when all attempts or the swap failed. |

The acquired provider and the fresh fallback are initialized for the layer's domain, as the first fallback is. Build a
domain-scoped provider inside `acquire`, one per layer: the SDK cannot refuse one instance shared by two layers.

### Verify the candidate

A provider with a wrong key can still answer, with wrong values. `Verify.flagExists[A](key, context)` asks the
candidate for a flag you know exists and rejects it on any error code (`Verify.VerificationFailed`). `Verify.all`
chains checks; any `FeatureProvider => Task[Unit]` is one.

```scala
--8<-- "Providers.scala:acquire-verify"
```

The check runs before `initialize()` and without global or ambient context, so initialize inside `acquire` a provider
that only answers afterwards.

A timeout or layer release does not wait for a blocking `acquire` or `verify`. That attempt keeps its provider and
`Scope` until the call returns, then shuts the provider down and closes the `Scope`, possibly after the next attempt
has started or `onConstructionError` has run. An attempt suspended in an asynchronous call is interrupted instead, and
its provider is shut down before either happens. A candidate `verify` rejects, or an `acquire` that fails, is released
before the next attempt starts, `onConstructionError` runs or a layer release returns, whatever timeout lands while
its `shutdown()` or its `Scope`'s close runs.

The snippet's `compose` is passed with `AcquireConfig.withCompose`: it asks the real provider first and falls back only
when it lacks the flag, where the default falls back on any error.

### Which provider is serving?

The layer also provides `AcquireStatus`: `Constructing`, then `Live` or `Failed(cause)`.

```scala
--8<-- "Providers.scala:acquire-status"
```

`Live` stays `Live` if the real provider degrades later, and the default `compose` then quietly answers from the
fallback; for ongoing health wrap it in a [`CircuitBreakerProvider`](extras.md#circuit-breaker-provider).

The swap never fails evaluations with `ProviderNotReady`. If initializing the composed provider fails or exceeds
`initTimeout`, the fallback keeps serving and the state becomes `Failed(ProviderSwapFailed(error))`. If you call
`setProvider` yourself first, your provider wins and the state becomes `Failed`. If the instance is shut down, or
retired by its API's owner, before the swap, the acquired provider is discarded and the state becomes
`Failed(ProviderSwapFailed(ProviderNotReady(NotReady)))`.

## Domains

A domain names a client, so different parts of an app can use different providers:

```scala
--8<-- "Providers.scala:client-metadata"
```

### One client per domain: `FeatureFlagRegistry`

`FeatureFlagRegistry` builds one client per domain on demand, on a private API it owns:

```scala
--8<-- "Providers.scala:registry"
```

- `getClient(domain)` builds the client once and returns the same instance afterwards, even for concurrent callers.
  `defaultClient` is the client without a domain. Interrupting a caller does not cancel the build: the other callers,
  and the next one, get its client.
- A domain without its own provider uses the default one. `setProvider(domain, provider)` registers one, and swaps it in
  if the client exists. A default provider that is domain-scoped, or a [chain](#ask-several-providers-in-order) with
  such a member, is not shared: it serves one client, the default client included, and each further domain needs
  `setProvider`.
- A provider that fails or is not ready within `initTimeout` (30 seconds by default) gives
  `ProviderInitializationFailed`, and the failed client is released. The next `getClient` runs the provider's
  `initialize()` again (with its own `initTimeout`) unless the failure was `PROVIDER_FATAL`, which is final and fails at
  once, also for a [chain](#ask-several-providers-in-order) with a member that failed that way. A retry that times out
  leaves that `initialize()` running, and later attempts fail until it returns. Closing the registry refuses retries
  still waiting to run, so no provider is initialized after the close. If the init
  watchdog shut the provider down, the next `getClient` runs its `initialize()` again rather than serve it, and fails
  while that provider's earlier `initialize()` or its `shutdown()` is still running. A provider that cannot start again
  after a shutdown then fails that retry.
- With the default init mode, a domain's retry with another provider that fails too shuts down the provider it
  replaced, unless another domain or the default client still holds it for its own retry; that one is shut down once
  no slot holds it, or when the registry closes. With `withAsyncInit` the replaced provider runs until the registry
  closes.
- `addZioApiHook(hook)` adds an [API-level hook](hooks.md) to every client, current and future.
- `fromProvider(defaultProvider, config)` applies `version`, initial hooks, the evaluation and init timeouts, context
  source, fallback logging, `maxAbandonedCalls` and init mode to every client (with `withAsyncInit`, `getClient`
  returns before the provider is ready). `domain` and `apiOwnership` do not apply: the registry names each client's
  domain and owns its private API. `fromProvider(defaultProvider)` is the same with `FeatureFlagsConfig.default`. Closing
  the scope shuts down the API and every provider.

## Replace the provider at runtime

`FeatureFlagsAdmin.setProvider` swaps the provider of a running instance (the factories' layers provide
`FeatureFlagsAdmin` next to `FeatureFlags`). Hooks, context and event handlers stay. On an instance that has
been shut down it fails with `ProviderNotReady(NotReady)` and does not touch the provider: build a new layer instead.
Installing the provider the slot already binds changes nothing and returns at once: the status does not move and
evaluations keep going. To initialize a provider again, install a new instance.

```scala
--8<-- "Providers.scala:hot-swap"
```

![setProvider: the status goes NotReady while the new provider initializes, then Ready, or Stale if the provider reports stale; if initialize throws the old provider is restored, and on a timeout the new one stays registered with status Error.](assets/provider-swap.svg)

- Evaluations that start during the swap fail with `ProviderNotReady`, and so does one that was already reaching the
  provider when the swap started: the Java SDK picks the slot's provider per call, so its answer may have come from the
  new provider before that provider settled. Swaps are serialized, a started `setProvider` takes at most about twice
  `initTimeout` (the new provider's initialization, then a rollback's), plus up to three seconds waiting for the SDK to
  shut down a replaced provider, and a started swap finishes even if the caller is interrupted.
- On success the status is the state the Java SDK reports for the new provider: `Ready`, or `Stale` for a provider
  that reports `STALE` while it starts. A restored old provider ends the same way.
- An `ERROR` the new provider reports after its `initialize()` returned, even before `setProvider` has seen the
  outcome, is a status, not a failed swap: `setProvider` succeeds, the status is `Error` (or `Fatal`), and the old
  provider is shut down once, by the SDK. The same holds for a restored old provider during a rollback, and for a
  timed-out swap's provider that initializes late: the provider it replaced is shut down once.
- A status (`READY`, `STALE` or `ERROR`) the old provider reported before a rollback initialized it again no longer
  counts, however late it is delivered: that initialization supersedes it. One it reports from then on does, as does
  any status when the rollback runs no `initialize()` because another domain or instance still holds the provider.
- If `initialize()` throws, `setProvider` fails with `ProviderInitializationFailed` and the old provider is restored (if
  that fails too, the status stays `Error`). If the Java SDK refuses to register the old provider again before it binds
  it (a domain-scoped provider now bound under another domain, a shutting-down API), the slot keeps the failed provider:
  the instance then reports that one as installed, status `Error`, so a later `setProvider` or the close shuts it down,
  and the old provider, bound nowhere, is shut down at once by an instance that owns its API, or left to the API's
  owner. A timeout fails the same way, wrapping a `TimeoutException`, with no
  rollback: the SDK would shut the old provider down once the new one became ready.
- A provider instance already bound to another domain of the same API is reused by the SDK: no `initialize()` runs, and
  the swap or build takes the state the provider has. In `Ready` or `Stale` it serves at once. In `Error` or `Fatal`,
  `setProvider` succeeds with that status, and a sync build fails without shutting the provider down, since it still
  serves its other domain. A registry's domains share its default provider this way, unless it is domain-scoped, or a
  chain with such a member: it then serves one client, the default client included, and each further domain needs
  `setProvider`.
- If the SDK refuses the new provider before binding it (it is attached to, or registered with, another API), nothing is
  initialized again: the previous provider keeps the state it had, and a provider still starting keeps the status it had
  before the swap (`NotReady` while an async build starts, `Error` for a timed-out swap's provider).
- After a timeout the new provider keeps initializing. If it becomes ready, the status recovers to `Ready` and the SDK
  shuts the old provider down. If it fails instead, the status stays `Error` and the old provider, which the SDK no
  longer holds, is shut down; call `setProvider` again to recover. If it has not finished when the instance shuts down
  or its scope closes, the old provider is shut down then. Only an instance that
  [owns its API](#who-shuts-down-the-api) does this. On a shared API the old provider is left to the API's owner: when
  the owner closes the API, an owning instance or the registry, it shuts the old provider down if nothing has by then.
  An API you shut down yourself does not.
  Until the new provider has settled, `setProvider` refuses the old provider with `ProviderInitializationFailed`:
  installing it again then would get it shut down later, while it serves. On a shared API the refusal lasts until the
  new provider's `initialize()` returns, after which the SDK shuts the old provider down, whatever the slot holds by
  then. After a rollback that timed out, the failed provider is left to the SDK the same way: it shuts the provider
  down once the restored provider's `initialize()` returns, an instance that owns its API does so if that call fails or
  the scope closes first, and the provider is refused until then. On a shared API, if that call fails, the failed
  provider stays with the API's owner, whose close shuts it down, and `setProvider` of it fails, so install a new
  instance. Between that return and the SDK's shutdown, which runs
  on the SDK's own executor, `setProvider` of the replaced provider waits for the shutdown, for up to three seconds. It
  waits the same way after a swap or rollback that did not time out. Three seconds is also how long installing again a
  provider another slot of a shared API still serves takes: the SDK does not shut that one down, and the swap then
  proceeds. If the provider's own `shutdown()` has started and is still running when that wait ends, `setProvider`
  fails with `ProviderInitializationFailed` rather than install a provider that call would then close. So does a
  provider no slot held when it was replaced whose queued shutdown the SDK has not run within the three seconds: that
  shutdown is certain to come, and would close the provider once installed. That includes a provider a timed-out swap
  left behind, which this instance shut down itself once its replacement initialized and the SDK's shutdown did not
  arrive in time. Nothing changes: the slot keeps the provider it holds. Call it again once the shutdown has run; each
  refused call waits the three seconds again. If the SDK never runs it (its executor is wedged, or the new provider's
  `getMetadata()` throws as it turns READY), that provider object is refused for good: construct a new instance of it.
  Building an instance with such a
  provider (`fromProvider`, `fromProviderAsync`, a registry client), for example one another API has just replaced or
  closed, waits for that `shutdown()` the same three seconds and then fails with `IllegalStateException`
  (`ProviderInitializationFailed` from a registry's `getClient`), rather than initialize a provider the call would then
  close. A build waits and fails the same way on a provider the SDK still owes a shutdown, on any API: one a timed-out
  swap left behind, which the scope's close or the owner's `shutdown` shut down before the new provider's
  `initialize()` returned. The SDK still runs that shutdown once the call returns, and it would close the provider in
  its new instance. The build goes through once the call has returned and the SDK's shutdown has run, or the call has
  thrown; if it never returns, construct a new instance of the provider. A failed swap's rollback applies the same rule
  to the provider it goes back to: if that provider's `shutdown()` is still running after the three seconds (the async
  init watchdog shut it down before the swap, for example), it is not registered again, and the failed provider stays
  installed with status `Error` until a later `setProvider` succeeds. A provider whose earlier `initialize()` has
  not returned (the one an async start was built with, one a timed-out swap or rollback installed, or one another
  instance is initializing under a different slot) is refused the same way, however many swaps have happened since,
  until that call returns, and the provider this slot holds stays in place. So is a build on one whose earlier
  `initialize()`, from a timed-out swap or registry build, still runs while no slot holds it any more, even when the
  SDK still holds it attached to that dead registration: the build fails at once ("still initializing";
  `ProviderInitializationFailed` from a registry's `getClient`), binds nothing and shuts nothing down, and the next
  attempt after that call returns builds it. A call counts from the moment the
  binding hands it to the Java SDK, which runs it on its own executor, not from when it starts: one the SDK has queued
  but not yet started is still initializing.
  A build into a slot that already holds the provider shares the running call instead. Two bindings share a running
  call only when neither replaces a provider of its own slot: a build into another slot (or a registry client) of a
  provider a swap or rollback is still initializing, timed out or not, and a build into a slot that holds another
  provider of one still initializing anywhere, are refused the same way ("still initializing"), bind nothing and shut
  nothing down. The Java SDK runs one task per binding, and the one that did not make the call shuts down the provider
  its binding replaced as soon as the call ends, even when it failed. If `setProvider` is called while the
  timed-out provider, or the provider an async start was built with, is still initializing and the new provider's
  `initialize()` throws, there is nothing to roll back to: that provider never served and is not initialized a second
  time. The new provider stays registered with status `Error`, that provider is shut down (by an instance that owns
  its API), and a later `setProvider` recovers. Whether `initialize()` returned or threw is observed on the library's
  wrapper, so a provider that reports `READY` or `ERROR` from inside its `initialize()` does not change how the swap
  reads the outcome. A provider you registered with the API yourself has no wrapper; its outcome is read from the SDK's
  state for it.
- A provider wrapped again is checked too. A swap or build of a `multiProvider` chain, or of one of the library's
  wrappers, looks at every provider inside it: while an earlier `shutdown()` of an old wrapper still has to reach one of
  them, it waits up to three seconds and then fails with a retryable error that names that provider, at once while the
  registration that replaced the old wrapper is still initializing (for its composed provider, `fromAcquireAsync`
  instead waits up to `initTimeout`, on its fallback meanwhile; it starts on the first fallback in any case and logs a
  warning). A chain or wrapper that already serves on the same API is not refused. A chain's members come free one by
  one, as their own `shutdown()` returns, and `HoconProvider` and `EnvVarProvider`, which have nothing to shut down,
  never count. The check does not cover a wrapper you wrote, the delegate of a `DeferredProvider`, or a provider you
  registered with the API directly. A provider belongs to one wrapper at a time: do not replace a wrapper with a new one
  around the same provider; swap to another provider first, or construct a new one. Swapped straight from one wrapper to
  the next, the shared provider ends up closed, because the SDK shuts the old wrapper down after it has initialized the
  new one. For a wrapper the library cannot see into, wait for the provider's own `shutdown()` to return before wrapping
  it again.
- `setProvider` is the only way out of `Fatal`. With a wrapper such as `CircuitBreakerProvider`, swap in a new wrapper
  around the new provider.
