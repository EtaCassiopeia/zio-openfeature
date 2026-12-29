# MC-3

Status: REPRODUCED
Run: zof-caching-1

# MC-3: a second `CachingProvider.shutdown()` returns while the first is still running

- **Source**: MC
- **Novelty**: NEW
- **Location**: `extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:217` (the finalizer that relies on it is at `:466-468`)
- **Status**: REPRODUCED at Level 0
- **Severity**: Medium

**Prior reports:** I searched the issues, the 60 most recent PRs (up to #1202), and every open issue that mentions the wrappers. None reports this mechanism at this site. #1191 (open) reports the same pattern at a different site, `LongAwareMultiProvider.scala:129`, and does not name this wrapper.

## Description

`shutdownRan.compareAndSet` records that a shutdown has begun, but nothing records that it has ended. A call that loses the compare-and-set returns at once, while the winner is still draining the lane or running the wrapped provider's `shutdown()`.

The scope finalizer of `CachingProvider.scoped` takes that early return to mean "shut down". The scope then closes resources the wrapped provider is still using. A provider that sends its events on shutdown over the application's HTTP client loses them, and the library logs nothing.

## Trigger scenario

The wrapper is both scoped and registered, which `docs/extras.md:32-33` calls safe. The SDK's `shutdown()` call comes first, on its own thread, and the finalizer's call overlaps it. This happens in two ways:

1. **Rotation:** the application calls `setProvider(next)`, then closes the replaced wrapper's scope. `setProvider` returns while the old provider is still shutting down, so any shutdown that takes time is overlapped.
2. **Releasing the layer shown in the docs** (`examples/docs/src/main/scala-3/snippets/Extras.scala:33-36`): the SDK stops waiting after 3 s. The finalizer's documented 10 s wait never takes effect, because its call returns at once.

Events are lost only if the provider uses something the application closes in the same or an outer scope. A provider that owns its HTTP client is not hurt this way.

## Developer intent

- **Purpose of the guard:** avoiding a double shutdown. PR #517 says "a wrapper closed by both its scope and the SDK does not shut its delegate down twice". Nothing says the second call may return early.
- **Documented promise:** `docs/extras.md:32-33` says "closing the scope shuts down the wrapper and the wrapped provider (within 10 seconds). Registering it with `FeatureFlags` too is safe."
- **Same consequence fixed before:** commit 69451c2 (#1130) fixed it on `fromAcquireAsync`: "A provider that flushes on shutdown then posted on a closed client."
- **Same pattern treated as a bug:** the plan in #1191 makes the losing call wait.
- **Tests:** existing ones cover only a second call that comes after the first has finished.

## Reproduction result

The spec is `repro/test_bugMC-3_second_shutdown.scala`, run with `repro/test_bugMC-3_run.sh`. It uses public API only, on unmodified code at 85046bc2. The delays come from an HTTP backend answering slowly and from another provider's `initialize()`.

Each test states the expected behaviour, so the four bug tests fail and the two controls pass (trails shortened, full output in `confirmation/MC-3/run.log`):

```
[MC-3] two calls at once, 500 rounds: the losing call returned before the provider's shutdown() had started in 459, before it had ended in 500, after it in 0
[MC-3] two calls at once with a STALE event on its way: they returned after 0.3 ms and 1000.9 ms; the event reached the SDK's handler after 1000.8 ms
[MC-3] rotation, 20 rounds: the SDK's shutdown() came first in 20; the scope closed the HTTP client while the provider was shutting down in 20; the backend received 20 of 100 events
[MC-3] one such round: received 1 of 5 events; the scope close took 65 ms; client closed while the provider was shutting down: true
            137.5 ms  provider.shutdown() entered on openfeature-provider-thread-1
            140.9 ms  setProvider(next) returned
            142.2 ms  http.close() called
            205.4 ms  sent rotate-1/flag-1 (204)
            205.5 ms  send failed rotate-1/flag-2: java.io.IOException: closed
            205.5 ms  provider.shutdown() returned
[MC-3] documented layer: received 5 of 8 events; the scope close took 3042 ms; client closed while the provider was shutting down: true
           3144.6 ms  provider.shutdown() interrupted
           3147.6 ms  http.close() called
           3173.9 ms  send failed documented/flag-6: java.io.IOException: closed
           3174.1 ms  provider.shutdown() returned
[MC-3] control, scoped only: received 8 of 8 events; the scope close took 4882 ms; client closed while the provider was shutting down: false
[MC-3] control, fromAcquireAsync (Some(Live)): received 8 of 8 events; the scope close took 4853 ms; client closed while the provider was shutting down: false
2 tests passed. 4 tests failed. 0 tests ignored.
exit status 1
```

- **Where the bug shows:** `http.close() called` comes before `provider.shutdown() returned`. The expected order is the reverse, with every event delivered.
- **Stability:** five runs gave the same failures and the same event counts.
- **Match with the counterexample:** in its state 3 the first call is at `close`, the second is already `skipped`, and the provider's shutdown is still `none`. The first output line shows exactly that in 459 of 500 rounds.
- **Cause check:** I made the losing call wait, in a copy outside the checkout. The same spec then passes 6 of 6, with 100 of 100 and 8 of 8 events delivered.

**Second invariant:** `NothingReemittedAfterShutdown` reproduces only when an application calls `shutdown()` itself on two threads. I found no path through `FeatureFlags` that shows it, so the verdict does not rest on it.

### Checklist

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Injected state?** Not applicable; nothing was injected or patched.
3. **Which real caller observes a wrong outcome?** The finalizer of `CachingProvider.scoped` (`CachingProvider.scala:466-468`, through `WrapperRelease.scala:9-15`). It reports the wrapper as shut down, and the scope closes the client. The provider's `shutdown()`, called at `CachingProvider.scala:220`, then has its remaining sends refused.
4. **Is it permanent or masked?** Permanent: `shutdownRan` keeps later calls away from the provider, and nothing resends. Only `fromAcquireAsync` masks it, by waiting up to 15 s (`FeatureFlagsFactories.scala:631-641`), as the second control shows. `fromProvider` and `setProvider` have no such wait.

## Recommendation

Make the losing `shutdown()` wait until the winning one has ended. `confirmation/MC-3/control-fix.diff` is a tested sketch, and the 219 existing extras tests that touch the wrapper also pass with it. Four points matter:

- **Bound the wait**, for example with the library's own 15 s `DefaultShutdownTimeout`. With an unbounded wait, a ZIO app did not exit after a provider whose `shutdown()` never returns.
- **Let a call from inside the provider's own `shutdown()` return at once**, or it waits for itself.
- **Keep waiting through interrupts and restore the flag**, as #1191 plans.
- **Expect slower releases for hung providers:** the documented layer then takes about 13 s to release instead of 3 s.

`CircuitBreakerProvider.scala:257` has the same guard and probably needs the same change; I did not test it. A test that overlaps two calls should go next to the sequential ones in `WrapperConfigValidationSpec`.

The evidence record is in `confirmation/MC-3/investigation.md`, and `issue.json` passes validation.
