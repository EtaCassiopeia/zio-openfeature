# Severity Classification — zio-openfeature

## Summary

- Total entries: 12
- Reproduced bugs: 9
- Severity-bearing findings: 0
- Critical: 3
- High: 6
- Medium: 0
- Low: 0
- No-severity dispositions: 3

## Per-entry classification

| Entry | Finding | Status | Severity | Reasoning |
|-------|---------|--------|----------|-----------|
| 1     | MC-1 | REPRODUCED | High | After an outage, ordinary evaluations that poll the provider's state can leave the reported status stuck at `STALE` or `ERROR` although the circuit is closed: `onProviderReady` handlers never run, and at `ERROR` the documented readiness gate refuses a healthy application. Only a later outage or a `READY` from the provider corrects it, but every flag is still answered, so the harm is bounded to the status and its events. |
| 2     | MC-2 | REPRODUCED | High | When the provider's `READY` event races the state poll of a concurrent evaluation, the event is lost and a healthy provider stays reported as `ERROR`: the documented `/ready` probe keeps failing and `onProviderReady` never runs. It lasts until the provider's next outage and recovery, but evaluations keep succeeding, so the harm is bounded to the status and its events. |
| 3     | MC-3 | REPRODUCED | High | When an evaluation's state poll finds the provider unhealthy, every call is rejected while the status, `awaitReady` and the `/ready` probe still say ready and no event is sent, so monitoring misses the outage; `HoconProvider` after a failed reload and `DeferredProvider` get there with default settings. Rejecting the calls is what the breaker is for, so the harm is the missing report, for at most as long as the outage lasts. |
| 4     | MC-4 | REPRODUCED | High | An asynchronous start, a `FeatureFlagRegistry` client, `setProvider` or a plain SDK registration succeeds with a provider that came up unhealthy without throwing: the application gets a `Ready` client that rejects every call, and a swap also shuts down the healthy old provider, which nothing undoes. By default the first probe after 30 s closes the circuit or corrects the status, which bounds it; with an infinite `resetTimeout` there is no time limit. |
| 5     | MC-5 | REPRODUCED | High | Five flag reads in a row whose threads are interrupted (`cancel(true)`, `shutdownNow()`, or the library's own timeout around a failover chain) open the circuit of a healthy provider, and every other reader is rejected for the whole `resetTimeout`: 30.7 s without an answer in the run with defaults. The breaker's own probe then ends it, which bounds the harm; the docs say an infinite `resetTimeout` would keep the circuit open, a case the report did not run. |
| 6     | MC-6 | REPRODUCED | High | When `initialize()` fails and the registry's documented retry then succeeds, the application gets a client with status `Ready` whose every read is rejected until `resetTimeout` has passed, about 30 s in the runs with defaults. The breaker's own probe ends it under any finite `resetTimeout`, which bounds the harm; with the documented infinite setting no read was served until the provider sent `READY` itself. |
| 7     | MC-7 | REPRODUCED | Critical | With the documented wiring (`scoped` plus registration with `FeatureFlags`), closing the scope, exiting the process or replacing the provider lets teardown continue while the wrapped provider is still sending, and the unsent data is lost: 3 of 8 batches at scope close and at exit, 7 of 8 in 9 of 10 replacements. Nothing ever resends it, hence Critical rather than High; the uncertainty is that the loss is limited to what the provider still holds at that moment, and at scope close or exit it takes a provider slower than the SDK's 3 s wait. |
| 8     | CR-D-7 | REPRODUCED | Critical | If the provider's `getState()` hangs, any evaluation that polls hangs with it, even while the circuit is open: a plain Java SDK caller has no timeout, one more caller is caught per `stateCheckInterval`, and under `FeatureFlags` those reads end in an error or the default without a healthy fallback being asked. The breaker puts no limit on the wait, hence Critical rather than High; the uncertainty is that everything recovers once `getState()` answers, and that no surveyed provider blocks there. |
| 9     | CR-D-8 | REPRODUCED | Critical | A `LinkageError` or `StackOverflowError` from the provider's `getState()` is thrown into the application by every flag read that polls, killing a thread that does not catch it, and in the recommended fallback chain callers get the wrong value because the healthy fallback is never asked. The circuit never opens, so this repeats for as long as `getState()` fails, after a failed class initialization for the life of the JVM, hence Critical rather than High; the uncertainty is that reads between polls are still served (95 of 100 under steady traffic). |
| 10    | CR-D-9 | DROPPED | — | A dropped entry carries no severity; the report dropped it because upstream issue #1224 already describes the same defect. |
| 11    | CR-1 | FALSE POSITIVE | — | A false positive carries no severity; the takeover is documented behaviour and none of the suspected harms occurred. |
| 12    | CR-4 | FALSE POSITIVE | — | A false positive carries no severity; no emission was doubled, lost or sent out of order on the current code. |
