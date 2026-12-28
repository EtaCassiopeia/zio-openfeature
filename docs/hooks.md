# Hooks

A hook runs your code around every flag evaluation: to log it, time it, audit it, or add context to it. Hooks are
plain ZIO values, written once and registered where they should apply.

![One evaluation through three hooks: before runs api, client, invocation in order; the provider is called; after and finallyAfter run in reverse order. On the error path, the error stage runs instead of after.](assets/hooks.svg)

## Writing a hook

Extend `FeatureHook` and override the stages you need. Every stage has a no-op default.

```scala
--8<-- "Hooks.scala:custom"
```

| Stage | Runs | Receives |
|---|---|---|
| `before` | before the provider is called | the context so far; may return extra context |
| `after` | when the provider answered with a value and no error code | the `FlagResolution` |
| `error` | when the evaluation failed or the provider answered with an error code | the `FeatureFlagError` |
| `finallyAfter` | always, last | `Some(resolution)` if the provider answered, or if the evaluation failed with a `TypeMismatch` or died after `before`; otherwise `None` |

Every stage also receives the `HookContext` (`flagKey`, `flagType`, `defaultValue`, `evaluationContext`,
`clientMetadata`, `providerMetadata`, `hookData`) and the evaluation's `HookHints`.

A `TypeMismatch` handed to `error` names the type the caller asked for in `expected`, as the caller's own failure
does; the wire type the provider was asked for is `ctx.flagType`.

## Registering hooks

```scala
--8<-- "Hooks.scala:register"
```

| Level | Register with | Applies to |
|---|---|---|
| ZIO API | `addZioApiHook`, `addZioApiHooks` | every evaluation of this instance, ahead of client hooks; a [`FeatureFlagRegistry`](providers.md) adds them to all its clients |
| Client | `addHook`, `addHooks`, `FeatureFlagsConfig.default.withHook(...)` / `withHooks(...)` | every evaluation of this instance |
| Invocation | `EvaluationOptions(hooks*)`, `.withHook`, `.withHooks` | one call, through any method that takes `EvaluationOptions` |
| Java API | `addApiHook(javaHook)` | a `dev.openfeature.sdk.Hook`, run by the Java SDK |
| Provider | the provider itself | run by the Java SDK |

Hooks can change while evaluations run. An evaluation reads the ZIO API and client hooks together, once, before its
first stage, and uses that list for every stage; a later change applies from the next evaluation. Two calls are two
changes, and an evaluation can fall between them: after `clearZioApiHooks` and before `addHook(h)` it runs without `h`.
To move a hook without missing an evaluation, add it at the new level first and then clear the old level; an evaluation
in between runs it twice. Clearing a level removes every hook on it.

`FeatureFlags.hooks` lists the client hooks and `FeatureFlagsAdmin.zioApiHooks` the ZIO API hooks;
`FeatureFlags.clearHooks`, `FeatureFlagsAdmin.clearZioApiHooks` and `FeatureFlagsAdmin.clearApiHooks` remove them.

`addZioApiHook(s)`, `addApiHook`, `zioApiHooks`, `clearZioApiHooks` and `clearApiHooks` are on `FeatureFlagsAdmin`, which
the factories' layers provide next to `FeatureFlags`; a program that needs only `FeatureFlags` cannot change API-level
hooks.

```scala
--8<-- "Hooks.scala:manage"
```

??? note "Java SDK hooks"
    Hooks written for the Java SDK run inside the provider call. The Java API is shared by every instance on the same
    `OpenFeatureAPI`: `clearApiHooks` also clears its siblings' API hooks; from an instance that does not own the API it
    logs a warning saying so.

    ```scala
    --8<-- "Hooks.scala:java-hook"
    ```

## Built-in hooks

```scala
--8<-- "Hooks.scala:builtins"
```

| Hook | What it does |
|---|---|
| `FeatureHook.logging(logBefore, logAfter, logError)` | plain log lines: `before` at debug (off by default), `after` at info, `error` at error |
| `FeatureHook.structuredLogging(beforeLevel, afterLevel, errorLevel, logContext, redactKeys)` | log lines with `flag.*` annotations (`before` and `after` at debug, `error` at warning by default); `logContext` adds `flag.context.*` minus `redactKeys` |
| `FeatureHook.metrics((key, duration, success) => ...)` | calls you once per evaluation with its duration. `success` is false whenever the `error` stage ran, even if `*OrDefault` served your default. A success is reported in `finallyAfter`, once every `after` hook has run. An interrupted evaluation reports nothing, unless it had already been reported. The duration is zero when an earlier hook's `before` died |
| `FeatureHook.metricsDetailed(onSuccess, onError)` | the same, with the `HookContext` and the resolution or error |
| `FeatureHook.contextValidator(requireTargetingKey, requiredAttributes)` | warns when the targeting key or an attribute is missing; never fails |
| `FeatureHook.noop` | does nothing |
| `FeatureHook.compose(hooks)` | one hook that runs several, in the order above |

## Order and outcomes

`before` runs ZIO API hooks, then client hooks, then invocation hooks, each in the order added. `after`, `error` and
`finallyAfter` run in the **reverse** order, like nested `try` / `finally` blocks.

- A clean answer runs `after`, then `finallyAfter`.
- An answer with an error code (`FLAG_NOT_FOUND`, `TYPE_MISMATCH`, ...) runs `error`, not `after`, on both
  [tiers](evaluating.md): `booleanOrDefault` serves your default, and the hooks still see the error. An exception the
  Java SDK catches from the provider is such an answer too: an `OpenFeatureError` keeps its own code, any other
  exception gets `GENERAL`.
- An answer whose value does not decode to your type runs `error`, and `finallyAfter` gets the resolution the total
  tier serves: your default, reason `ERROR`, code `TYPE_MISMATCH`. A custom type whose `decode` or `encode` throws
  counts as not decoding, also when `encode` throws on your default, before the provider is called.
- Any other defect in the evaluation (a `null` context attribute, for example) runs `error` with a `ProviderError`, and
  `finallyAfter` gets your default with reason `Error` and code `General`. On the typed tier the effect then dies with
  that defect.
- A failure without an answer (provider not ready, timeout) runs `error`, and `finallyAfter` gets `None`.
  Hooks run before the status check, so a not-ready provider still runs `before`, `error` and `finallyAfter`.
- Interrupting the evaluation from outside, for example with `.timeout` around your call, does not run `error`;
  `finallyAfter` still runs.
- Values served by a [transaction](transactions.md) override or its cache run hooks too.

### Failing hooks

Stages return `UIO`, so a hook cannot fail an evaluation. Handle anything that may fail inside the hook:

```scala
--8<-- "Hooks.scala:safe"
```

A defect (a thrown exception) in `before` or `after` skips the rest of that stage, runs `error` with a
`ProviderError`, runs `finallyAfter`, and then ends the evaluation with that defect. On the typed tier the effect dies:
this is a defect, not a `FeatureFlagError`, so `catchAll` won't see it. The total tier absorbs it, logs it and serves
your default. After an `after` defect, `finallyAfter` receives your default with reason `Error` and code `General`.
In a [transaction](transactions.md#what-a-transaction-returns) that is also what is recorded, unless
another read in the block was served the answer.
A `supportedFlagTypes` that throws counts as a defect in that hook's `before`, and the hook runs no later stage.

A defect in `error` or `finallyAfter` does not change the evaluation: the other hooks still run that stage, and the
caller gets what it would have got otherwise. It is logged at warn with its cause, at the rate of the
[fallback log](evaluating.md), one bucket per flag and stage, also under `FallbackLogging.Off`.

## Adding context in `before`

`before` may return extra context. It wins over every [context level](context.md), and later hooks see it. To add
context without overriding what callers pass, use a [context source](context.md#context-sources) instead.

```scala
--8<-- "Hooks.scala:enrich"
```

## Passing data between stages

`HookData` is a store private to one hook during one evaluation: write in `before`, read in a later stage. A
`TypedKey` keeps the value's type; `String` keys also work. It offers `set`, `get`, `getOrElse`, `remove` and `clear`.
Each hook inside a `FeatureHook.compose` gets its own `HookData`.

```scala
--8<-- "Hooks.scala:hook-data"
```

`HookHints` are read-only values the caller hands to every hook of one evaluation, through `EvaluationOptions`
(`.withHint("requestId", "r-17")`). Read them with `get` and `getOrElse`, by `String` or `TypedKey`; combine them with
`add`, `+` and `++`.

```scala
--8<-- "Hooks.scala:hints"
```

## Filtering by flag type

A hook runs only for evaluations whose type is in its `supportedFlagTypes` (all by default): `Boolean`, `String`,
`Int`, `Long`, `Double` or `Object`. The type is the one the provider is asked for, so a string-backed enum counts as
`String`. The set is read once per evaluation, before the hook's first stage, and holds for all its stages; a later
change applies from the next evaluation.

```scala
--8<-- "Hooks.scala:flag-types"
```

!!! tip "Keep hooks fast"
    Hooks run on the calling fiber, in sequence, on every evaluation. Keep them in memory and fork slow work with
    `.forkDaemon`.
