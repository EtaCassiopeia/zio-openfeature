# Severity Classification — zio-openfeature

## Summary

- Total entries: 12
- Reproduced bugs: 10
- Severity-bearing findings: 0
- Critical: 1
- High: 8
- Medium: 1
- Low: 0
- No-severity dispositions: 2

## Per-entry classification

| Entry | Finding | Status | Severity | Reasoning |
|-------|---------|--------|----------|-----------|
| 1 | MC-1 | REPRODUCED | High | If a waiting caller's thread is interrupted, by a circuit breaker's timeout or a cancelled task, SDK callers can get an old flag value back after the new one was served, and a slow provider gets many calls at once instead of one. The harm is external but ends by itself: the old value goes at the ttl (5 minutes by default), and a breaker that opens under the extra calls resets after 30 s by default. |
| 2 | MC-2 | REPRODUCED | High | Ordinary concurrent reads of a flag that answers `DEFAULT`, an error code or a failure send overlapping requests to the flag server, and if the flag changes meanwhile, `FeatureFlags` callers can get the old value again after the new one until the ttl. The report suggests Medium, but both effects were observed outside the library, and the ttl bounds the old value. |
| 3 | MC-3 | REPRODUCED | High | When a `scoped` wrapper is also registered with the SDK, an overlapping second `shutdown()` returns early, the scope closes a client the provider still uses, and events sent at shutdown are lost for good (20 of 100 arrived). The loss is external and permanent, but limited to the events of that one shutdown. |
| 4 | MC-4 | REPRODUCED | High | A client that still reaches the wrapper after its scope has closed gets a cached answer without an error, while the provider itself answers `PROVIDER_NOT_READY`; this lasts until the ttl, or without end if the ttl is infinite. Medium would also fit, since this is a freshness gap that needs that wiring, but the wrong answer was seen through the SDK's public client, so the higher tier is used (the report suggests Low). |
| 5 | CR-D-4 | REPRODUCED | Medium | If `shutdown()` runs just before `initialize()` calls the provider, the provider stays up for good, with a handler left on the application's own Optimizely client. No flag value or call was affected and larger leaks are only argued, so this is a broken lifecycle rule with downstream risk; it is also a new path to #1141, which the run's guidance wants as a line, not a finding. |
| 6 | CR-D-6 | REPRODUCED | Critical | With a finite ttl that the config accepts but `java.time.Instant` cannot hold, such as `ChronoUnit.FOREVER.getDuration`, every evaluation fails and callers that joined a lookup hang for good; neither `invalidateAll` nor `shutdown()` frees them. A permanent hang meets the Critical criterion, but it takes a ttl of about a billion years and shows at the first read, so High is arguable and the report itself suggests Low. |
| 7 | CR-D-7 | REPRODUCED | High | Java code that cancels a waiting read once, as `Future.cancel(true)` does, keeps its pool thread blocked in a `scoped` wrapper until the other caller's provider call ends; with a service that did not answer, all four threads were still held after 30 s. The hang ends with that call or with a second interrupt, so it is bounded (the report suggests Low). |
| 8 | CR-D-8 | REPRODUCED | High | Code that reads flags through the Java SDK client or the provider directly loses an interrupt that arrives while it waits for another caller's lookup, so pool workers told to stop with `shutdownNow()` kept running. A second interrupt stops them, which bounds the harm (the report suggests low to medium). |
| 9 | CR-1 | FALSE POSITIVE | — | A false positive in Phase 4a, so it has no severity. Its report also describes a separate reproduced bug (an interrupted caller's `DEFAULT` or error answer stays cached) that has no entry of its own and so is not classified here. |
| 10 | CR-3 | FALSE POSITIVE | — | A false positive in Phase 4a, so it has no severity. |
| 11 | CR-4 | REPRODUCED | High | `shutdown()` on an interrupted thread throws before it reaches the wrapped provider, which then keeps its poller, connections and threads for good; the SDK's own 3 s limit can cause that interrupt, and a `MultiProvider` also skips its remaining members. The harm is permanent but limited to the providers of that shutdown; the tier is for this defect, not for the race in the title, which did not reproduce (the report suggests Medium). |
| 12 | CR-6 | REPRODUCED | High | The same cause and line as Entry 11, met here when `api.shutdown()` runs on an interrupted thread: the library's own Optimizely provider was never shut down, kept polling and lost its queued impression. The harm is permanent but limited to that provider (the report suggests Medium). |
