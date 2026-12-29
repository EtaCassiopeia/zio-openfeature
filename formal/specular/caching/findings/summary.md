# Specular Summary

## Result

- Run status: **Complete**

Of the 12 entries, 10 were reproduced, none is masked or limited by the environment, and 2 have other dispositions. The caching provider can serve an old flag value after a newer one, call the wrapped provider more often than documented, and leave that provider running or cut off when it is shut down; some waiting callers hang or lose an interrupt. CR-4 and CR-6 report the same cause, so the ten entries are not ten separate defects.

## Findings

- **MC-1 — An interrupted waiter drops another caller's running lookup** — Status: `REPRODUCED`. Impact: When a waiting caller is interrupted, other callers can get an old flag value back after the new one was served, and a slow provider receives many calls at once instead of one. Evidence: Exercised through the public API with a real local HTTP service; ordinary traffic produced the extra calls, and controlled timing made the old value repeatable.
- **MC-2 — Callers that shared a failed or DEFAULT result drop the next caller's lookup** — Status: `REPRODUCED`. Impact: When several callers read one absent or failing flag, the flag server gets overlapping requests, and after a flag change callers can get the old value again until the cached entry expires. Evidence: Exercised through the public API under ordinary load on a local flag server, and repeated deterministically with controlled timing.
- **MC-3 — A second shutdown() returns while the first is still running** — Status: `REPRODUCED`. Impact: Closing the scope can take away a client that the wrapped provider still uses, so the events it sends at shutdown are lost. Evidence: Exercised through the public API with a slow local HTTP backend, with the same event counts in five runs.
- **MC-4 — An answer cached while shutdown() runs is served after it** — Status: `REPRODUCED`. Impact: A client that still reaches the wrapper after its shutdown gets a cached answer without an error until the entry expires, although the provider itself refuses. Evidence: Exercised through the SDK's public client with the shipped Optimizely provider and a local server, and with a test provider.
- **CR-D-4 — The provider is initialized after its only shutdown when shutdown() overlaps initialize()** — Status: `REPRODUCED`. Impact: The wrapped provider stays up after its only shutdown and keeps a handler on the application's own client, while flag values are not affected. Evidence: Exercised through the public API with nothing held, which hits the narrow window rarely; pausing one thread in a debugger makes it repeatable.
- **CR-D-6 — A finite ttl too long for java.time.Instant is accepted; every miss then fails and a joined caller waits forever** — Status: `REPRODUCED`. Impact: With such a ttl every evaluation fails, and a caller that waits for another caller's lookup is never answered. Evidence: Exercised through the public API with unmodified library classes; the same runs with an infinite ttl worked.
- **CR-D-7 — Interrupting a waiter of a scoped wrapper has no effect until the other caller's provider call ends** — Status: `REPRODUCED`. Impact: A thread that is cancelled once while it waits stays blocked for as long as the other caller's provider call runs. Evidence: Exercised through the public API and the SDK's own client against a local HTTP service; wrappers built the other two ways freed the thread within milliseconds.
- **CR-D-8 — An interrupted waiter throws a raw InterruptedException and loses its thread's interrupt flag** — Status: `REPRODUCED`. Impact: The application's request to stop is lost, so its worker threads keep running, and the caller gets its default with an error that has no message. Evidence: Exercised through the SDK's own client and a standard executor shutdown, in 3 of 3 rounds.
- **CR-4 — A direct invalidateAll, or shutdown()'s own invalidation, races lookups (the half of Scenario 4 that MC-4 does not show)** — Status: `REPRODUCED`. Impact: The race in the title did not occur, but a shutdown on an interrupted thread fails before it reaches the wrapped provider, which then keeps running for good. Evidence: Exercised through the public API, including a case in which only the SDK's own time limit interrupted the thread.
- **CR-6 — initialize() overlaps shutdown() (Scenario 6)** — Status: `REPRODUCED`. Impact: A shutdown whose thread is interrupted never reaches the wrapped provider, which keeps polling and loses its queued impression. Evidence: Exercised through the public API with the library's own Optimizely provider; impressions were counted through an internal test seam.
- Other dispositions: 2.

## Validation limits

- The review debate was not run for any entry.
- MC-2: the effect grows with the number of callers that share one cached entry; entries that only one user reads are rarely affected.
- MC-3: events are lost only when the provider uses something that the application closes in the same or an outer scope.
- MC-4: no application in the repository is wired so that a client outlives the wrapper, and the event address of the Optimizely run was set through an internal factory.
- CR-D-4: with nothing held, the SDK's own threads left the provider up in 20 of about 892,000 overlapping rounds, in a loop tuned to hit the window; larger leaks with other providers are argued only.
- CR-D-7 and CR-D-8: the affected caller is test code that uses standard Java executor calls; no caller shipped in the library is known to be affected.
- CR-4: that the SDK logs nothing about the failed shutdown was read from its source, not observed.
- CR-6: on the library's own shutdown path, the result was shown only with a debugger holding one thread back.


## Run coverage

- Source analysis was skipped.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | 85046bc2188b10d48690d5d7a7eb1c93340d9a11 |
| Current attempt source commit | 85046bc2188b10d48690d5d7a7eb1c93340d9a11 |

## Detailed reports

- [Confirmation reports](confirmation/), one per reproduced finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 2h 10m |
| Phase 2.5 | 2h 6m |
| Phase 3 | 1h 11m |
| Phase 4a | 4h 57m |
| Phase 4b | 11m 11s |
| **Total (incomplete)** | 10h 36m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
