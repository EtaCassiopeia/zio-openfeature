# MC-4

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:230

## Description

`doInitialize` (`:222-240`) runs the delegate's `initialize()`, then polls its `getState` through `checkDelegateState()`. The poll (`:462-473`) may open the circuit, but `doInitialize` ignores that and returns normally. Only an exception counts as a failed start.

Java SDK 1.23.0 records READY whenever `initialize()` returns, and never reads `getState`. The library's status follows the SDK, so it reads Ready over an open circuit. Only the sync build and `fromAcquireAsync` also check `getState`.

## Trigger scenario

The breaker is started async, through `FeatureFlagRegistry`, with `setProvider`, or on the plain Java SDK. Its delegate is unhealthy but does not throw, in one of two ways:

- **Poll:** `getState` reads `ERROR` after `initialize()` returns. The library's own `HoconProvider` does this after a failed `reload()` (`docs/extras.md:75`).
- **Event:** the delegate emits `PROVIDER_ERROR` during `initialize()` and then returns. A published provider does this: [Quonfig](https://github.com/quonfig/openfeature-java) with `onInitFailure=CONTINUE` (`QuonfigProvider.java:169-179`).

## Developer intent

- **Docs:** `docs/extras.md:201` says an open circuit reports `ERROR`, unless a `STALE` opened it.
- **Changelog:** `CHANGELOG.md:69` (#1142) says the breaker "no longer reports Ready while its circuit is open".
- **OpenFeature spec 2.4.2.1:** an `initialize` that fails to make the provider ready "SHOULD abnormally terminate".
- **Existing test:** `CircuitBreakerProviderSpec.scala:822` sets up the poll trigger, but never checks the SDK state or the library's status.
- **Tracker:** nothing reports this mechanism. #603/#612 and #617 are about `STALE`, #645 and #1142 are run-time causes, and #1194 is about provider chains. Upstream `main` has the same file.

## Reproduction result

Command: `sh repro/test_bugMC-4_silent_open_init.sh`. It exited 0 with the main sources unmodified. Excerpt from the log:

```
MC4 | async start      | awaitReady=Ready providerStatus=Ready served=0 rejected=20 of 20 first="Provider error: Circuit breaker rejected: open for 219ms due to delegate state poll reported unhealthy, resets after 30000ms" breaker.getState=ERROR
MC4 | past initTimeout | awaitReady=Ready providerStatus=Ready served=0 rejected=20 of 20 first="Provider error: Circuit breaker rejected: open for 1505ms due to delegate state poll reported unhealthy, resets after 30000ms"
MC4 | registry         | getClient=succeeded awaitReady=Ready providerStatus=Ready served=0 rejected=20 of 20 first="Provider error: Circuit breaker rejected: open for 6ms due to delegate state poll reported unhealthy, resets after 30000ms" breaker.getState=ERROR
MC4 | hot swap, before | awaitReady=Ready providerStatus=Ready served=20 rejected=0 of 20
MC4 | hot swap, after  | setProvider=succeeded awaitReady=Ready providerStatus=Ready served=0 rejected=20 of 20 first="Provider error: Circuit breaker rejected: open for 4ms due to delegate state poll reported unhealthy, resets after 30000ms" old.shutdown() calls=1
MC4 | plain Java SDK   | setProviderAndWait=returned client.getProviderState=READY error=GENERAL "Circuit breaker rejected: open for 0ms due to delegate state poll reported unhealthy, resets after 30000ms"
MC4 | event, async     | status over the start: NotReady -> Error -> Ready; awaitReady=Ready providerStatus=Ready served=0 rejected=20 of 20 first="Provider error: Circuit breaker rejected: open for 407ms due to delegate reported unhealthy state, resets after 30000ms"
MC4 | no breaker       | awaitReady=Ready providerStatus=Ready served=20 rejected=0 of 20
MC4 | chain + fallback | awaitReady=Ready providerStatus=Ready served=20 rejected=0 of 20
MC4 | sync build       | java.lang.IllegalStateException: Provider in ERROR state after initialization
MC4 | end of start     | polled ERROR: st=CircuitBreakerState(Open(0,Polled,false),0,1) slot=READY
MC4 | end of start     | ERROR event : st=CircuitBreakerState(Open(0,External,false),0,1) slot=READY
MC4 | 30 s reset       | t=29 s 999 ms status=Ready read=rejected
MC4 | delegate down    | t=31 s status=Stale read=rejected
MC4 | no reset         | t=30 d status=Ready read=rejected
contract: 11 violated, 0 held; control: 7 held, 0 violated
REPRODUCED
```

- **Lines that show the bug:** any with `Ready` next to `served=0 rejected=20 of 20`. An open circuit should read `Error`, `getClient` should fail, and `setProvider` should roll back. All three happen when the delegate's `initialize()` throws (a control in the log).
- **Match with the counterexamples:** both end states are the same: circuit open as `Polled` or `External`, epoch 1, SDK state READY. The one difference is that my polled delegate was already in `ERROR` before the start.
- **Timing:** the poll trigger gave the same result in all three runs. The event trigger is a race when the delegate returns right after emitting: 0, 14 and 0 of 20 starts went wrong. With 5 ms or more of start-up work left, all 20 did.
- **Not in any counterexample:** a start-up poll that throws gives the same result. A polled `STALE` leaves the sync build `Ready`, where the docs say `Stale`.

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes. The poll trigger is Level 0, using only the public API. The event trigger is Level 1, with a delay inside the delegate.
2. **State injection or source patch?** Neither was used.
3. **Which real consumer sees a wrong outcome?** Three, all exercised in the run:
   - `FeatureFlagRegistry.scala:363-376`: `getClient` hands out a client that rejects everything.
   - `FeatureFlagsLive.scala:722-740`: the `awaitReady` readiness gate opens.
   - `FeatureFlagsLive.scala:852-948`: `setProvider` succeeds, and the healthy old provider is shut down.
4. **Permanent or masked?** Nothing corrects the status while the circuit stays open, not even the async init watchdog.
   - By default it lasts until the first probe after 30 s. That probe closes the circuit, or fails and moves the status to `Stale`.
   - With `resetTimeout = Infinity` it has no time limit.
   - The old provider's shutdown is not undone.
   - There is no harm when the breaker sits in a `firstSuccessful` chain with a fallback, because the fallback answers.

## Recommendation

Apply the sync build's rule on every path. In `ManagedProvider.initialize` (`core/.../internal/ManagedProvider.scala:464`), treat a registered provider whose `getState` reads `ERROR` or `FATAL` after `initialize()` returns as a failed start. An async start would then read `Error`, `getClient` would fail, and `setProvider` would roll back.

I don't recommend simply throwing from `doInitialize`. It would also cover the plain Java SDK, but one throwing member fails a whole chain: in the run, such a chain went `Error`, then `Fatal`, and stopped serving despite a working fallback.

**To decide first:** this rule would also refuse, on async starts and swaps, a provider that reports `ERROR` but still serves its last good values, such as `HoconProvider` after a failed reload. The sync build already refuses it.

A fix has not been tested.
