# Under the hood

ZIO OpenFeature is a ZIO layer over the [OpenFeature Java SDK](https://openfeature.dev/docs/reference/technologies/server/java).
The SDK holds the provider and talks to it. `FeatureFlags` adds what the SDK does not have: effects and typed errors,
fiber-local context, ZIO hooks, transactions, a provider status you can rely on, and events as a stream. The SDK's
`Hook` becomes `FeatureHook`, its `EvaluationContext` becomes ours, and its event handlers become `onProviderReady`,
`onConfigurationChanged` and `FeatureFlags.events`.

![Evaluations start on your fiber, pass through FeatureFlags and call the OpenFeature client on ZIO's blocking pool, which asks the provider. Provider events arrive on the SDK's own threads; FeatureFlags bridges them into ZIO, updates the provider status and publishes them on an event hub that feeds the events stream and the registered handlers.](assets/components.svg)

## The pieces

| Piece | What it is | Where it lives |
|---|---|---|
| `FeatureFlags` | The service your code calls | a `ZLayer`, built by one of the [factories](providers.md) |
| `FeatureFlagsAdmin` | The same instance's administration: `setProvider`, `shutdown`, API hooks, event handlers | provided by the same layer as `FeatureFlags` |
| `OpenFeatureAPI` | The SDK's registry of providers and API-level hooks | the global singleton, or an isolated instance per [`FeatureFlagRegistry`](providers.md) or per `withIsolatedApi` instance |
| `Client` | The SDK object that evaluates flags | one per `FeatureFlags`, internal |
| `FeatureProvider` | Any OpenFeature Java provider | passed to the factory |
| `ManagedProvider` | What the library registers in place of your provider: it observes its initialization, shutdown and events. One per provider, shared by every domain and instance that binds it; `fromAcquireAsync`'s switches from the fallback to the real provider | internal |

## One evaluation, step by step

![One flag evaluation through the pipeline, three ways: a plain read that reaches the provider, a transaction override that answers without it, and a missing flag that comes back with an error code.](assets/evaluation.svg)

1. **Context.** Six levels merge into one, each overriding the ones before: global, transaction, client, context
   source, scoped (`withContext`), the call's own. See [Evaluation context](context.md).
2. **Before hooks** run: API-level ZIO hooks, client hooks, the call's own hooks. See [Hooks](hooks.md).
3. **Transaction.** An override, or a flag already read with caching on, answers at once with reason `CACHED`. See
   [Transactions](transactions.md).
4. **Status gate.** `NotReady`, `ShuttingDown` and `Fatal` fail fast; `Ready`, `Stale` and `Error` go through. See
   [Lifecycle and events](lifecycle.md).
5. **Provider.** The SDK client is called on the blocking pool, with a timeout. The timed-out call is abandoned, not
   cancelled; see [Evaluating flags](evaluating.md) for the timeout and the cap on abandoned calls.
6. **After or error hooks** run in reverse order. An error code on the resolution runs `error`, not `after`.
7. **finallyAfter** hooks run last, whatever happened.
8. **Your answer.** The typed tier turns an error code into a `FeatureFlagError`; the total tier serves your default.

Hooks run on every path, including overrides, cache hits and a provider that is not ready.

The tests hold an evaluation at each of these steps and interrupt it there: context merged, before hooks, transaction
lookup, status gate, call started, call forked, call returned, decoded, the swap re-check, after or error hooks,
`finallyAfter`.

## Threads and state

| What | Runs or lives on | Scope |
|---|---|---|
| Context merge, hooks, transaction lookup, status gate | the calling fiber | one evaluation |
| Provider call, SDK-level hooks, the provider's own hooks | ZIO's blocking pool, inside the SDK call | one evaluation |
| Provider events | the SDK's threads, bridged into ZIO, then published on a sliding hub of 256 events (a slow subscriber loses the oldest) | the instance |
| Global and client context | one `Ref`, read together | the `FeatureFlags` instance |
| Scoped context (`withContext`) | `FiberRef` | the fiber and its children |
| Transaction (overrides, cache, recorded flags) | `FiberRef` | the transaction block |
| Hooks | one `Ref` for the ZIO API and client levels; a registry adds its API-level ZIO hooks to every client | the instance |
| Provider status | the lifecycle state: one record and one pure transition | the instance |

Scoped context and transactions are fiber-local, so concurrent requests never see each other's targeting or overrides.
Joining a fiber does not carry them over.

Why the lifecycle is built the way it is, what was tried before, and where it is going: the
[lifecycle design record](design/lifecycle.md).

## Sharing the SDK

Whether an instance shares the SDK's global `OpenFeatureAPI` or owns an isolated one, and who shuts it down, is set by
the factory: see [Wiring a provider](providers.md).

## Modules

```mermaid
graph LR
  core["zio-openfeature-core"] --> sdk["OpenFeature Java SDK"]
  extras["extras: HOCON, env vars, caching, circuit breaker"] --> core
  ofrep["ofrep"] --> core
  optimizely["optimizely"] --> core
  testkit["testkit"] --> core
  schema["schema"] --> core
  ofrep --> ofrepj["OFREP contrib provider"]
  optimizely --> opt["Optimizely Java SDK"]
  schema --> zioschema["zio-schema"]
```

Only `core` is required; the others are separate artifacts, so you pull in an HTTP stack or the Optimizely SDK only if
you use them.
