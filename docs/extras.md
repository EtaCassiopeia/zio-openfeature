# Extras

`zio-openfeature-extras` adds two providers that need no flag service, [HOCON](#hocon-provider) and
[environment variables](#environment-variable-provider), and four wrappers that make any provider faster or safer.

```scala
libraryDependencies += "io.github.etacassiopeia" %% "zio-openfeature-extras" % "<version>"
```

All are plain `FeatureProvider`s: pass them to any factory on [Wiring a provider](providers.md), or chain them with
[`multiProvider`](providers.md#ask-several-providers-in-order), for example environment variables first, then
`application.conf`.

| Wrapper | Passes on events | Passes on provider hooks and `track` |
|---|---|---|
| [`CachingProvider`](#caching-provider) | if the wrapped provider emits them | yes |
| [`CircuitBreakerProvider`](#circuit-breaker-provider) | if the wrapped provider emits them | yes |
| [`DeferredProvider`](#deferred-provider) (takes a function that builds one) | no | yes, once built |
| [`IntegerWideningLongProvider`](#integer-widening-long-provider) | no | yes |

`CachingProvider` and `CircuitBreakerProvider` take over the wrapped provider's event channel, so don't also register
that instance with OpenFeature. Each sends its events, the ones it passes on and the breaker's own, through one ordered
lane: they reach the provider status in the order the wrapper sent them. The circuit breaker decides each of its
events and sends it in one step, so under concurrent calls and delegate events the status still follows the circuit.
A `READY`, `STALE` or `ERROR` the wrapped provider reported before the wrapper was initialized again no longer counts,
however late it arrives: it is not passed on, and the circuit breaker does not act on it. A configuration change does
count. The lane cannot reorder what the wrapped provider itself sends out of order: two events it emits back to back
without awaiting the first can arrive swapped before any wrapper sees them.

`CachingProvider` and `CircuitBreakerProvider` both validate their config and offer three constructors:

- `make` fails with `FeatureFlagError.InvalidConfiguration` naming every field out of bounds.
- `scoped` is `make` plus a finalizer: closing the scope shuts down the wrapper and the wrapped provider (within 10
  seconds). Registering it with `FeatureFlags` too is safe: the wrapped provider is shut down once, and every
  `shutdown()` of the wrapper returns only once it is down. A closing scope therefore waits up to 10 seconds for a
  shutdown the SDK started. The wrapped provider's `shutdown()` must not wait for another thread that shuts the wrapper
  down.
- `apply` throws `IllegalArgumentException`.

Their configs, `CachingConfig` and `CircuitBreakerProviderConfig`, start from `default` and change one field per
`with<Field>` setter, as in the tables below. They have no `copy` or `apply`.

## HOCON provider

Reads flags from a Typesafe Config block, `feature-flags` by default:

```hocon
# application.conf
feature-flags {
  new-checkout = true
  max-items = 50
  welcome-message = "Hello!"
  settings {
    timeout = 30
  }
}
```

```scala
--8<-- "Extras.scala:hocon"
```

- A nested block is an object flag, and a dotted key such as `settings.timeout` resolves the nested path. A present key
  answers with reason `Static`.
- A value of the wrong type is a `TypeMismatch`, and so is a string that does not parse as the type asked for. HOCON
  has one number type, so an int read accepts any number whose value survives (`2.0` is `2`, `1.5` is a
  `TypeMismatch`), and Typesafe's conversions apply (`"42"` parses).
- An absent key is `FLAG_NOT_FOUND`, so a [provider chain](providers.md#ask-several-providers-in-order) moves on. So is a
  key with a character HOCON reserves in a path (`:`, `@`, `#`, `$`, `,`, `=`, brackets, quotes) or an empty element
  (`a..b`): it cannot be present.
- An object read of a key that holds a scalar or a list is a `TypeMismatch`.
- `fromConfig` resolves the config it is given, as `apply` does for the one it loads, so substitutions work. A required
  substitution that cannot be resolved throws `ConfigException.UnresolvedSubstitution` when you build the provider.

!!! warning "A missing path is silent"
    If the `path` you pass to `HoconProvider(path)` does not exist, the provider starts empty: every flag is
    `FLAG_NOT_FOUND`, with no error.

`reload()` re-reads the config; on failure the provider keeps the old config and its `getState` reports `ERROR` until a
reload succeeds. It sends no event, so `FeatureFlags` keeps its status: check `reload()`'s result. A `fromConfig` provider has nothing to re-read.

```scala
--8<-- "Extras.scala:hocon-reload"
```

## Environment variable provider

Reads each flag from one variable: a prefix (default `FF_`) plus the upper-cased flag key with `-` and `.` turned into
`_`, so `new-checkout` reads `FF_NEW_CHECKOUT`, whatever the JVM's default locale.

```scala
--8<-- "Extras.scala:env"
```

`withLookup` takes any `String => Option[String]`, handy in tests. Booleans accept `true`/`false`, `yes`/`no`,
`on`/`off` and `1`/`0` in any case; numbers whatever `toInt`, `toLong` or `toDouble` parses; strings the raw value.
A set but unparsable variable is a `ParseError`, so a typo is visible; an unset one is `FLAG_NOT_FOUND`. A variable
holds a string, so an object read of one is a `TypeMismatch`.

## Caching provider

Keeps a provider's answers for a while. A `CachingProvider` is
single-use: once shut down, with the instance or the scope that owns it, installing it again fails with `FatalError`.
That includes a `FeatureFlagRegistry` retry after the registry's init watchdog shut a wrapper down that did not
initialize in time: the retry fails with `FatalError` rather than serve a wrapper that can no longer deliver its
delegate's events. Wrap the delegate in a new one instead, once the shut-down wrapper has let go of it: a swap or build
made while the old wrapper's `shutdown()` of the delegate is still running or still to come waits, then fails with a
retryable error ([Replace the provider at runtime](providers.md#replace-the-provider-at-runtime)).

```scala
--8<-- "Extras.scala:caching"
```

- Repeats within `ttl` are served from the cache with reason `Cached`. Entries are keyed by flag key, flag type and
  evaluation context; concurrent callers for the same entry share one provider call, even with different defaults.
- Errors and `DEFAULT`-reason answers are never cached, so a transient failure is retried. A caller that shared
  another caller's provider call is not handed that call's failure, whether it threw or answered with an error code: it
  evaluates once more itself, on its own thread. A shared `DEFAULT` answer is handed on as it is, with reason
  `Default`.
- The provider is called on the calling thread, which keeps its interrupt flag, and a cached value is served to an
  interrupted thread too. A caller that waits for another caller's call is released by an interrupt at once: it gets an
  error and keeps the flag, and the call goes on.
- A call that hangs stays shared until it ends. `invalidateAll`, a configuration change or eviction frees its entry for
  new callers. To bound the call itself, put a `CircuitBreakerProvider` inside the cache.

| `CachingConfig` field | Default | Setter | Meaning |
|---|---|---|---|
| `maxEntries` | `1000` | `withMaxEntries(n)` | entries kept before the least recently used is evicted; at least `1` |
| `ttl` | `5.minutes` | `withTtl(d)` | how long an entry is served; greater than zero, `Duration.Infinity` or anything longer never expires |
| `contextKeys` | `None` | `withContextKeys(keys)` | context attributes that make up the cache key, with the targeting key; `None` uses the whole context |
| `keyByTargetingKey` | `true` | `withoutTargetingKey` | whether the targeting key is part of the cache key; `withoutTargetingKey` also rejects a `contextKeys` that lists `"targetingKey"` |

A per-request attribute such as a request id makes every evaluation its own entry, so nothing is served from cache.
Name the attributes that change the answer:

```scala
--8<-- "Extras.scala:caching-context-keys"
```

The targeting key stays in the cache key, with or without `contextKeys`, so each user gets their own answer.
`Some(Set.empty)` caches by flag key and targeting key.

Use `withoutTargetingKey` to share one entry across users, when flags don't vary by user or the targeting key is random
per request:

```scala
--8<-- "Extras.scala:caching-shared"
```

**A flag that does vary by user then returns the first user's answer to everyone until the entry expires**, which breaks
per-user targeting and percentage rollouts. With it, `Some(Set.empty)` caches by flag key alone.

Per-user entries need room: set `maxEntries` to cover active users times flags read, or the cache evicts entries before
they help. In one measurement, 5,000 users reading one flag through the default 1,000 entries got no hits on a second
pass.

`openfeature.variableKey` is always part of the key: it chooses which Optimizely variable a read returns, so leaving it
out would serve one variable's value for another.
The key takes each attribute's type and shape, not just its text: `"30"` and `30` are different keys, as are lists
and structures that print alike.

When the wrapped provider (an OpenFeature `EventProvider`) emits `PROVIDER_CONFIGURATION_CHANGED`, the whole cache is
cleared and the event passed on. Any other provider (including one inside `DeferredProvider` or
`IntegerWideningLongProvider`) can serve a changed flag for up to `ttl`: put `CachingProvider` closest to the
event-capable provider, pick `ttl` for the staleness you can afford, or clear the cache yourself.

Initializing the wrapper again, as a swap's rollback does, also clears the cache if the wrapped provider can send
events: a configuration change it reports while the wrapper takes its events again reaches nobody.

```scala
--8<-- "Extras.scala:caching-invalidate"
```

## Circuit breaker provider

`CircuitBreakerProvider` stops calling a failing remote provider, so evaluations stop waiting on timeouts and the next
provider in a `firstSuccessful` chain answers. Like `CachingProvider` it is single-use: once shut down, installing it
again fails with `FatalError`, and a new wrapper around the delegate is needed, under the same condition as for the
[caching provider](#caching-provider):

```scala
--8<-- "Extras.scala:circuit-breaker"
```

![CircuitBreakerProvider in a firstSuccessful MultiProvider: consecutive failures open the circuit, the fallback answers while it is open, and after resetTimeout a successful probe closes it.](assets/circuit-breaker.svg)

```mermaid
stateDiagram-v2
    direction LR
    state "Closed · provider's own status" as Closed
    state "Open · ERROR, or STALE if a STALE opened it" as Open
    state "Half-open · STALE" as HalfOpen
    [*] --> Closed
    Closed --> Open: failures, ERROR / FATAL, STALE, failed initialize
    Open --> HalfOpen: resetTimeout elapses
    Open --> Closed: READY, if a poll or event opened it (not failures)
    HalfOpen --> Closed: halfOpenMaxCalls successful probes
    HalfOpen --> Open: a probe fails
```

The state names show the status the breaker reports. It emits `PROVIDER_STALE` when failures open it and
`PROVIDER_READY` when a probe closes it. A state poll that opens it emits `PROVIDER_STALE` too, after a polled
`ERROR` or `FATAL` as well: polls run on reads, so an `ERROR` status that turned readers away could keep the circuit
open. A poll that closes it emits `PROVIDER_READY`. The provider's next event with the status a poll has just announced
is not passed on. A `PROVIDER_READY` from the provider is passed on only once the circuit is closed: while failures keep
it open the event is held, and the probe that closes it emits the `READY`. After `resetTimeout` the next call is a
probe.

**What counts as a failure.** A call slower than `evaluationTimeout`, or one that throws or returns `GENERAL`,
`PROVIDER_NOT_READY` or `PROVIDER_FATAL`. Other answers (`FLAG_NOT_FOUND`, `TYPE_MISMATCH`, `PARSE_ERROR`,
`TARGETING_KEY_MISSING`, `INVALID_CONTEXT`) prove the provider is reachable and reset the count.

**Other ways it opens.** At most once per `stateCheckInterval` the breaker polls the provider's state: `ERROR` or
`FATAL` opens, as does a `getState()` that throws, and a polled `READY` closes a circuit a poll opened. One poll runs at
a time, and other calls go on without waiting. The call that polls waits for at most `evaluationTimeout`, and an answer
that takes longer counts when it comes. A circuit that failures opened is not polled. A poll's answer is dropped
if the provider sent `READY`, `STALE` or `ERROR`, or the breaker was initialized, after the poll started; the next call
polls again. With an `EventProvider`, `PROVIDER_ERROR` opens and
`PROVIDER_READY` closes a circuit an event or a poll opened. A failed `initialize` opens it too, and a `STALE` provider
opens it under the default `stalePolicy`. With `HalfOpen`, a `STALE` report lets the next call probe a circuit the
provider's own `ERROR`, `FATAL` or failed `initialize` opened, instead of waiting `resetTimeout`; on a closed circuit,
or one that failures opened, it changes nothing. `Ignore` does nothing. A circuit
opened by failures closes only through `resetTimeout` and a successful probe.

**A `getState()` that hangs.** One call waits `evaluationTimeout` for it, and as long again if its evaluation hangs too.
No other poll starts until it returns or the breaker is initialized again, so meanwhile the provider's state is not
watched. Failures and events still open the circuit. A circuit that a poll opened recovers through a probe after
`resetTimeout`, or through a `READY` event; with `resetTimeout = Duration.Infinity` only through the event. An
`initialize` waits no longer than `evaluationTimeout` for its own poll either. With `evaluationTimeout =
Duration.Infinity` nothing limits a poll, and the call that started it waits until `getState()` returns.

**What `initialize` does to the circuit.** An `initialize` that returns is a fresh start: it closes a circuit that
anything opened before, forgets the counted failures, and the outcome of a call admitted earlier counts for nothing. The
circuit is open after it in these cases only:

- the provider sent `ERROR`, or `STALE` under `StalePolicy.Open`, since the call began, and no `READY` after it;
- its `getState()` then reads `ERROR`, `FATAL` or (under `Open`) `STALE`, or throws. It is read at every `initialize`.

Polls during the call announce nothing; the status it leads to is sent once, at its end.

**What an open circuit reports.** `ERROR`, except when the provider's `STALE` opened it: then it reports `STALE`,
the provider's own health, while it still rejects calls. A later `ERROR` or `FATAL` from the provider, or a failed
probe, makes it report `ERROR`. This is the breaker's `getState`, which differs from the events it emits: failures and a
polled `ERROR` or `FATAL` are announced as `PROVIDER_STALE`. At startup this decides whether a synchronous build accepts the stack: under the
default `Open` policy a provider that is `STALE` while it starts builds with status `Stale`, and its calls are rejected
until the circuit closes as described above. Under `HalfOpen` and `Ignore` it builds as the provider reports and
nothing is rejected.

**The status after a start.** The breaker tells the library which status it came up with:

| After `initialize` | Status |
|---|---|
| circuit closed | what the wrapped provider states (a chain), otherwise `Ready` |
| opened by the provider's `ERROR` event | `Error`, or `Fatal` if the event said `PROVIDER_FATAL`, with its message |
| opened by a poll, or by a `STALE` event; or half-open | `Stale` |
| not closed, around a chain that states a problem | the chain's status |

After a poll `getState` reads `ERROR` for an unhealthy provider although the status is `Stale`. So a synchronous build
over a provider that reads `ERROR` or `FATAL`, or that sent `ERROR` while it started, fails. An asynchronous build starts
with `Error`, `Fatal` or `Stale`, and `setProvider` succeeds with it and shuts the previous provider down. A registry's
`getClient` fails after an `ERROR` event, and the next call initializes again. Because the status is stated at the end of
`initialize`, a `STALE` sent during a slow one shows only once it returns.

Limits:

- A provider that sends `ERROR` during `initialize`, recovers, and returns without sending `READY` is rejected until a
  probe succeeds; with `resetTimeout = Duration.Infinity`, until it sends `READY`.
- An `ERROR` or `STALE` from before the call that is delivered during it counts as sent during it.
- A `READY` from a failed `initialize` that arrives after the failure closes the circuit, and the status is `Ready`, as
  for a provider without the breaker.
- The Java SDK used without this library asks nobody for a status. It writes `READY` when `initialize` returns, so its
  status can read `READY` over an open circuit until the next event; every read is rejected with a message that names
  the circuit. A chain registered with the SDK directly has the same limit.

A rejected call fails with a `GeneralError`, for example `Circuit breaker rejected: open for 4210ms due to consecutive
failures, resets after 30000ms`. The reason is `consecutive failures`, `delegate reported unhealthy state`,
`delegate reported STALE`, `delegate state poll reported unhealthy`, `delegate state poll reported STALE` or, during a
half-open probe, `half-open, probe in progress`.

**Interrupted callers.** An interrupt of the calling thread (`Future.cancel(true)`, `shutdownNow()`) is not the
provider's failure: it leaves the count and the circuit as they are, a probe it cuts short frees its slot for the next
call, and the interrupt flag stays set unless the provider clears it.

- With a finite `evaluationTimeout` the caller gets a `GeneralError` (`Evaluation was interrupted`) at once and the
  provider's thread is interrupted. A caller that is already interrupted does not reach the provider. If every caller
  gives up before `evaluationTimeout`, a hanging provider never opens the circuit, so set it below the callers' own
  deadlines.
- With `Duration.Infinity` the provider runs on the caller's thread and the caller gets what it answers. A failure is
  not counted if the thread was interrupted before or after the call, or if the provider threw `InterruptedException`.
  A provider that swallows an interrupt and reports an ordinary failure is still counted, unless the flag was set before
  the call, and one that throws `InterruptedException` for reasons of its own never opens the circuit.

| `CircuitBreakerProviderConfig` field | Default | Setter | Meaning |
|---|---|---|---|
| `failureThreshold` | `5` | `withFailureThreshold(n)` | consecutive failures that open it; at least `1` |
| `resetTimeout` | `30.seconds` | `withResetTimeout(d)` | how long the circuit stays open before a probe; greater than zero. `Duration.Infinity`: only a `READY` signal closes it, so a circuit opened by failures stays open |
| `evaluationTimeout` | `500.millis` | `withEvaluationTimeout(d)` | longest wait for one call or one state poll, above zero; keep it below the callers' own deadlines, since an interrupted call is not counted. `Duration.Infinity` disables it, and a hung probe then keeps the circuit half-open until it returns |
| `halfOpenMaxCalls` | `1` | `withHalfOpenMaxCalls(n)` | successful probes that close the circuit; at least `1` |
| `stalePolicy` | `StalePolicy.Open` | `withStalePolicy(p)` | what a `STALE` provider does: `Open`, `HalfOpen` or `Ignore` |
| `stateCheckInterval` | `1.second` | `withStateCheckInterval(d)` | time between state polls; `Duration.Zero` polls every call unless another call's poll is running, `Duration.Infinity` polls once. The call that polls waits for the answer, for at most `evaluationTimeout` |

A duration longer than `Duration.Infinity` (about 292 years) means the same as `Duration.Infinity`.

??? note "Timeouts and provider hooks"
    A finite `evaluationTimeout` runs the wrapped provider on another thread, so a wrapped `MultiProvider`'s members see
    the hook domain `"multiprovider"`. Wrap each member in its own breaker, or set `evaluationTimeout = Duration.Infinity`
    (keeps the caller's thread, but a hung provider then blocks the caller without counting as a failure, and a hung
    half-open probe keeps every other call rejected until it returns).

## Deferred provider

Some providers do their network work in the constructor, which blocks wherever you build them. `DeferredProvider` takes
a function that builds the provider and calls it when OpenFeature initializes it, on the SDK's own thread with async
initialization, so startup does not wait:

```scala
--8<-- "Extras.scala:deferred"
```

- Until the real provider is built, evaluations answer `PROVIDER_NOT_READY`. Events are not passed on.
- After shutdown or a failed start it cannot be restarted; build a new one.
- Until the real provider is built it reports itself as not domain-scoped, so OpenFeature lets one instance be bound to
  more than one domain. All of them then share the one provider, initialized for the first domain. For a domain-scoped
  provider, use one `DeferredProvider` per domain. A [chain](providers.md#ask-several-providers-in-order) with such a
  `DeferredProvider` as a member has the same limit: use one chain per domain.
- To answer from a fallback meanwhile, use [`fromAcquireAsync`](providers.md#start-on-a-fallback-fromacquireasync).

## Integer widening long provider

`FeatureFlags.long` uses the provider's own long resolver. A provider written before OpenFeature Java SDK 1.22 has none,
and the SDK's stand-in uses the double resolver, which may reject an integer flag. Wrap such a provider to read `Long` flags through its integer resolver:

```scala
--8<-- "Extras.scala:integer-widening"
```

- A default that fits in an `Int` goes through the integer resolver and is widened; a larger one takes the long path. On
  a type mismatch (a value beyond `Int` range) the evaluation is retried on the long path. A provider that silently
  truncates such a value cannot be detected.
- Events and `getState` are not forwarded: the wrapper always reports `READY`, so a
  [circuit breaker](#circuit-breaker-provider) around it cannot see the real state.
