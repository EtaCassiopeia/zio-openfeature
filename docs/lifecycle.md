# Lifecycle and events

A provider starts, becomes ready, may go stale or fail, and is shut down. `FeatureFlags` tracks this as a status,
uses the status to decide whether an evaluation may run, and publishes the provider's events to your code.

![Provider status: the provider starts NotReady and evaluations fail; a READY event makes it Ready; STALE and ERROR events move it to Stale or Error, where evaluations still run, and STALE also leads from Error to Stale; READY brings it back; shutdown passes through ShuttingDown to NotReady. Fatal, reached by an init timeout before the first Ready or a fatal error, fails every evaluation until setProvider installs a new provider.](assets/lifecycle.svg)

## Statuses

| `ProviderStatus` | An evaluation | Entered by |
|:--|:--|:--|
| `NotReady` | fails with `ProviderNotReady(NotReady)` | start, a `setProvider` swap in progress, a refused swap while the provider still starts, or shutdown complete |
| `Ready` | runs | a `READY` event |
| `Stale` | runs | a `STALE` event, or the SDK reporting `STALE` for the provider, from `NotReady`, `Ready` or `Error`; a `setProvider` whose new provider the SDK reports `STALE` |
| `Error` | runs: the provider usually serves its last good values or answers with an error code | an `ERROR` event; a `setProvider` whose new provider reports `ERROR` right after it initialized, or that timed out or failed without a rollback |
| `Fatal` | fails with `ProviderFatal` | an `ERROR` event with code `ProviderFatal`, or `initTimeout` passing before the provider was ever ready; a `setProvider` whose new provider the SDK reports `FATAL` |
| `ShuttingDown` | fails with `ProviderNotReady(ShuttingDown)` | `shutdown` in progress |

- `Fatal` and `ShuttingDown` ignore both `READY` and `ERROR`. `Fatal` stays until
  [`setProvider`](providers.md#replace-the-provider-at-runtime) installs a new provider.
- Events that arrive during a swap or after a shutdown do not change the status.
- While a `setProvider` swap runs, an evaluation that would reach the provider fails with `ProviderNotReady(NotReady)`,
  whatever the status: a failed swap's rollback reads `Error` before it restores the previous provider.
- A `READY` event is dropped while the Java SDK still reports the provider `NOT_READY`; the SDK can send one while a
  provider shared with another domain is still initializing. Otherwise the status becomes the state the SDK reports
  (see below). A client registered on a provider that is already
  initialized, or that already failed, takes that state at once, since no event follows.
- The Java SDK delivers a provider's events with no ordering between them, so an `ERROR` followed quickly by a
  `READY` can reach this library in either order. Each `READY`, `STALE` or `ERROR` therefore applies the state the
  SDK reports for the provider when the event is handled, not the event's own type, within the rules above (`Fatal`
  final). An `ERROR` with code `ProviderFatal` always makes the status `Fatal`. Any other event handled while the
  SDK still reports `NOT_READY` for the provider changes nothing: it comes from another registration, such as a replaced
  provider with the same name. An `ERROR` or `STALE` still reaches your handlers as sent; a `READY` handled while the
  SDK reports `NOT_READY` is dropped before it reaches them.
- An event from a provider that is no longer installed neither changes the status nor is published to handlers or the
  event stream: the Java SDK delivers a provider's events only to the domains it is bound to, the library drops one that
  arrives after the swap, and the status follows the SDK's state for the installed provider.
- `status.canEvaluate` is true for `Ready` and `Stale`; `status.isRecoverable` is false only for `Fatal`.
- [`fromAcquireAsync`](providers.md#start-on-a-fallback-fromacquireasync) never changes the status when it switches from
  its fallback to the real provider. How the start works, and how long it may take, is set on the
  [factory](providers.md#sync-or-async-start).

## Wait until the provider is ready

`awaitReady(within)` waits until the status is `Ready` or `Stale`, and gives up after `within`. It returns the status at
that moment, so it never fails. It also returns early on `Fatal`, and on an instance that is shutting down or shut
down. It does not poll, and any number of fibers can wait at once.

```scala
--8<-- "Lifecycle.scala:readiness"
```

!!! warning
    With `fromAcquireAsync`, `providerStatus` reads `Ready` from the start, so `awaitReady` is the wrong probe. Use
    `AcquireStatus` (see [Start on a fallback](providers.md#start-on-a-fallback-fromacquireasync)).

With an [async start](providers.md#sync-or-async-start), evaluations fail with `ProviderNotReady` until the provider is
ready. To answer something meanwhile, either use the `*OrDefault` calls, which serve your default for every error (see
[Evaluating flags](evaluating.md#what-default-does)), or recover from this one error yourself:

```scala
--8<-- "Lifecycle.scala:not-ready"
```

Here the `catchSome` provides the answer, not `default = false`: `boolean` fails whatever its default, and other errors
still fail.

`providerMetadata` and `clientMetadata` return the provider's `name` and the client's `domain` and `version`.

## React to events

Registering handlers, swapping the provider and shutting down are on `FeatureFlagsAdmin`, so code that only reads flags
can depend on `FeatureFlags` alone. The factories and the testkit layers provide both services for the same instance;
a client from a [`FeatureFlagRegistry`](providers.md) gets it through `FeatureFlagsAdmin.layer` or the registry.

Register a handler for the events you care about. Each registration returns an effect that unsubscribes it:

```scala
--8<-- "Lifecycle.scala:handlers"
```

| Handler | Called with | Also called at once if the status is |
|:--|:--|:--|
| `onProviderReady` | `ProviderMetadata` | `Ready` |
| `onProviderError` | the error and `ProviderMetadata` | `Error` or `Fatal` |
| `onProviderStale` | the reason and `ProviderMetadata` | `Stale` |
| `onConfigurationChanged` | the changed flag keys and `ProviderMetadata` | never |
| `on(eventType, handler)` | the whole `ProviderEvent` | as the matching handler above |

- The subscription is in place before registration returns, so no later event is missed. An event that arrives while
  you register may reach the handler twice: make handlers idempotent.
- A handler registered while `setProvider` runs is also called once the swap ends, if the status it leaves matches the
  handler's state, since the swap's own status change publishes no event.
- Once `setProvider` returns, no further event from the provider it replaced is published, so a handler registered after
  that sees none. A handler registered earlier may still be working through events published before the swap started. A
  swap that failed and rolled back reports through `setProvider`'s failure, not an `Error` event.
- The library tells providers apart by the name on the event. A late event is still published if it has no name, if the
  installed provider has the same name, or while the installed provider's name is unknown, as after a swap that timed
  out on a provider that names itself in `initialize()`.
- If another instance binds its provider to the same domain, this instance's handlers don't get that provider's events,
  just as its status doesn't follow them. `setProvider` on this instance takes the domain back.
- When the status already matches, the handler gets a payload that describes the current state, not the event that
  caused it.
- A handler that dies is logged, and keeps its subscription.
- A handler does not run inside the transaction or `withContext` block it was registered from: its evaluations see
  neither the transaction's overrides nor that fiber-local context.

!!! tip "Scope a handler"
    A handler keeps running until you run its canceller or the instance shuts down. To tie it to a scope, hand the
    canceller to `acquireRelease`; the same shape works for every `on*` method.

    ```scala
    --8<-- "Lifecycle.scala:scoped-handler"
    ```

## Read the event stream

`FeatureFlags.subscribeEvents` gives you a `ZStream` that is already subscribed when it returns, so it receives events
published from then on, even before you run it. The subscription ends when the stream's first run ends, its scope
closes or the instance shuts down, and any unread events go with it. Run it once: a later run is empty.

```scala
--8<-- "Lifecycle.scala:events"
```

`FeatureFlags.events` is the same stream without the subscription: it subscribes when it first runs. Between forking
`events.foreach(...)` and that first run, an event can be lost without any sign. That matters most for
`ConfigurationChanged`, which `providerStatus` can't tell you about afterwards. If you need only one event type, `on`
also subscribes before it returns.

Neither form replays history: use `providerStatus` for the state before you subscribed. A subscriber that falls more
than 256 events behind loses the oldest.

| `ProviderEvent` (`eventType`) | Fields |
|:--|:--|
| `Ready` | `providerMetadata`, `eventMetadata` |
| `Error` | `error`, `providerMetadata`, `errorCode`, `errorMessage`, `eventMetadata` |
| `Stale` | `reason`, `providerMetadata`, `eventMetadata` |
| `ConfigurationChanged` | `changedFlags`, `providerMetadata`, `eventMetadata` |
| `Reconnecting` [^1] | `providerMetadata`, `eventMetadata` |

Every event has `eventType` (a `ProviderEventType` with the same five cases), `metadata`, `eventMeta` (the provider's
extra `FlagMetadata`), and `isError` / `isHealthy`.

[^1]: The specification defines `Reconnecting` for client-side providers. The Java SDK has no such event, so a
    server-side provider never sends it.

The Java SDK sends `READY` or `ERROR` when any provider's initialization finishes. Beyond that, the
[Optimizely](optimizely.md) provider and the [Extras](extras.md) `CircuitBreakerProvider` send their own events (the
breaker and `CachingProvider` also pass on the wrapped provider's), and the [testkit](testkit.md) provider sends what a test emits with `emitEvent`. The HOCON,
environment-variable, deferred and long-widening providers send none.

`providerStatus` follows a provider's events in the order the SDK applies them. The library registers each provider
through a wrapper that hands its events to the SDK one at a time, in the order the provider sent them, unless you
registered the provider with the API yourself. If you write a provider whose events must arrive in order, await each emission (`emit(...).await()`) before sending the next: the Java SDK delivers two
emissions from one provider on a thread pool, in no fixed order. Don't await one inside `initialize()`: under
`setProviderAndWait` the SDK holds its write lock across `initialize()`, and an awaited emission there never completes.

## Shut down

```scala
--8<-- "Lifecycle.scala:shutdown"
```

Shutdown moves the status to `ShuttingDown` and then `NotReady`, and evaluations fail from then on. It clears the
client and ZIO API hooks and the global and client context, and ends the event stream and every handler. Whether it
also stops the provider depends on [who owns the API](providers.md#who-shuts-down-the-api); an owner's shutdown leaves
every other instance on the same API `NotReady` too (see [sharing the SDK](providers.md#sharing-the-sdk)). A
`setProvider` after
shutdown, or after the layer's scope has closed, whether or not the instance owns its API, fails with `ProviderNotReady(NotReady)` and leaves the provider it was
given untouched: a shut-down instance is never revived, so build a new layer instead.

A shutdown called while a [provider swap](providers.md#replace-the-provider-at-runtime) is in flight waits for that
swap to finish first, and for any swap already queued behind it, each bounded by its `initTimeout` and, after a failed
swap, a rollback's, and then runs. The status ends `NotReady` whatever the swap's outcome. Interrupting a shutdown that
is still waiting for a swap cancels it before it has changed this instance. On an owner, the shutdown first retires the
other instances on the same API, each once its own swaps settle, so an interrupt in that step can leave some of them
retired and others not; nothing leaks, as the owner's scope close retires the rest and tears the API down. An API is
torn down once for all the owners on it at the time, by the first shutdown or scope close of any of them: a layer built
or a provider bound on that API afterwards is left alone by the rest. An instance that owns its API also shuts down a provider that a
[timed-out swap](providers.md#replace-the-provider-at-runtime) replaced, if the swap's new provider has not become
ready by then. Closing the layer's scope waits for a swap in flight, and any queued ahead of it, the same way before it
tears the API down, so it can take as long as those swaps do, each bounded by its `initTimeout` and rollback.
