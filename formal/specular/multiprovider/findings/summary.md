# Specular Summary

## Result

- Run status: **Complete**

The confirmation report has 19 entries: 19 `REPRODUCED`, 0 `MASKED`, 0 `ENV_LIMITED` and 0 other dispositions, with all 19 recorded as new. Most of them concern a multi-provider chain that is shut down, initialized again or fails to start: the application can then be told `Ready` while flag reads fail or return the wrong value, can lose status changes, or can be left with providers that keep running.

## Findings

- **MC-1 — A chain shut down while it initializes ends READY** — Status: `REPRODUCED`. Impact: A retried build is accepted as `Ready` although every provider in the chain is already shut down, so flag reads fail or silently return the fallback provider's value. Evidence: Exercised through the public API with no timing control, also with the project's Optimizely provider; 200 of 200 retries were served wrongly.
- **MC-2 — Members come up after the chain has shut them down and stay up** — Status: `REPRODUCED`. Impact: A provider can keep running and polling its flag server after the build, swap or application it belonged to is gone, and another shutdown call does not stop it. Evidence: Exercised through the public API, also with the published Unleash provider; the tests controlled when the stub flag server answered.
- **MC-3 — A shutdown() just before the first statement of initialize is erased or absorbed** — Status: `REPRODUCED`. Impact: The application's shutdown is lost, and the chain and its providers are still running after the call has returned. Evidence: Exercised through the public API, where it appeared in 9 of 752,758 rounds with natural timing; the registry and layer-release paths were shown only with controlled timing.
- **MC-4 — A shutdown() during the attach loop leaves event channels held** — Status: `REPRODUCED`. Impact: Providers from the stopped chain cannot be used normally again, because building on one by itself is refused and a new chain over them receives none of their events. Evidence: Exercised through the public API with nothing delayed; in fresh JVMs it happened in 39 of 40 and 40 of 40 immediate shutdowns after registration with the SDK, but it is rare through the library's layers.
- **MC-5 — A second shutdown() returns while members are still shutting down** — Status: `REPRODUCED`. Impact: Resources a provider still needs, such as its HTTP client, are closed while it is shutting down, so its remaining requests are lost and never resent. Evidence: Exercised through the public API with default settings and no timing control.
- **MC-6 — The previous shutdown() takes down members of a chain that is initialized again** — Status: `REPRODUCED`. Impact: After a chain is swapped out and brought back inside a new wrapper, the status stays `Ready` while flag reads fail or return a wrong value until the chain is installed again. Evidence: Exercised through the public API with nothing held or delayed, where 25 of 158 swaps broke; the layer rebuild and `fromAcquireAsync` paths were shown with controlled timing.
- **MC-7 — Status changes are re-emitted in any order, which leaves the owner with a wrong status** — Status: `REPRODUCED`. Impact: Status checks, readiness probes and event handlers can report a healthy chain as failed, or a failed one as `Ready`, until its status next changes. Evidence: Exercised through the public API with natural timing; the control runs without a chain never went wrong.
- **MC-8 — A re-emission is delivered after shutdown() or after the next initialize** — Status: `REPRODUCED`. Impact: After a failed provider swap the application can stay in an old error state although the chain is healthy, and an old `Fatal` makes every evaluation fail until a provider is set again. Evidence: Reproduced on unmodified code with nothing held, in failed swaps where a member reported an error within 600 µs of the failure and then initialized instantly.
- **MC-9 — A member's ERROR or FATAL is dropped while another member still initializes** — Status: `REPRODUCED`. Impact: The chain reports `Ready` with a broken provider in it, so health checks pass and error handlers never run. Evidence: Reproduced with the released flagd provider and the project's Optimizely provider against local services, with nothing controlled.
- **MC-10 — An event of the previous cycle sets a member's status in the new cycle** — Status: `REPRODUCED`. Impact: An old error marks a healthy, newly initialized chain as failed, and an old `Fatal` makes every evaluation fail, including other providers' flags, until a provider is set again. Evidence: Exercised through the public API, where about 1 in 50,000 failed swaps went wrong with natural timing; the registry retry and the swap away and back were shown end to end only with controlled timing.
- **CR-D-11 — A nested chain whose event channel is already held makes initialize fail** — Status: `REPRODUCED`. Impact: When a nested chain that has never been initialized is used in more than one place, the application cannot build its flags instance or gets one that stays `Fatal`. Evidence: Reproduced on unmodified code with the same result in three runs; only one of the six failing checks needed controlled timing.
- **CR-D-12 — A fatal error or an interrupt in a member's shutdown() is not reported** — Status: `REPRODUCED`. Impact: A chain's shutdown looks successful to the application and in the logs although one of its providers failed to shut down. Evidence: Exercised through the public API with failing providers written for the test; the stack trace still appears on stderr.
- **CR-D-13 — A fatal error in one member's track keeps the event from the members after it** — Status: `REPRODUCED`. Impact: The tracking event never reaches the providers listed after the failing one, and nothing delivers it later. Evidence: Exercised through the public API, with the project's Optimizely provider overflowing on a deeply nested attribute; the failing providers in the missing-class and interrupt runs were written for the test.
- **CR-D-14 — An Error during initialization leaves the members attached and not shut down** — Status: `REPRODUCED`. Impact: After a failover to a new chain of the healthy providers, those providers are shut down while in use, and flag reads fail although the status says `Ready`. Evidence: Exercised through the public API with a class that was really missing and at a container's thread limit; on several paths the library or the SDK still shuts the failed chain down.
- **CR-D-15 — An Error while the shutdown threads are started leaves members up for good** — Status: `REPRODUCED`. Impact: When the process is out of threads during a failed start, a swap or a release, some or all providers of the chain are never shut down and keep running, even after another shutdown call. Evidence: Exercised through the public API with a process really at its thread limit, in a container and natively on macOS; the other trigger, a provider whose metadata fails at shutdown, was scripted.
- **CR-D-16 — shutdown() deadlocks if its caller holds a lock that a member's shutdown() needs** — Status: `REPRODUCED`. Impact: The calling thread never returns, and if the lock is the SDK API's own, later registrations, builds and shutdowns on that API hang as well. Evidence: Exercised through the public API with a scripted provider that takes the lock; registering the chain through the library returned normally.
- **CR-D-17 — A chain whose first build failed cannot be built again** — Status: `REPRODUCED`. Impact: An application that retries its start-up with the same chain while a backend is down keeps failing after the backend has recovered. Evidence: Exercised through the public API; a garbage collection can end the failure, unless the application still holds the failed instance.
- **CR-D-18 — A domain-scoped member can be bound to a second domain** — Status: `REPRODUCED`. Impact: The second domain reports `Ready` but receives the first domain's flag values, where the same provider outside a chain is refused. Evidence: Exercised through the public API with no timing control; no published provider that declares itself domain-scoped was found.
- **CR-5 — A chain that cannot start reports a member's shutdown() error instead of the start failure** — Status: `REPRODUCED`. Impact: The application is told the wrong reason for a failed start, and an asynchronous start stays `NotReady` until its timeout. Evidence: Exercised through the public API with no timing control; the suspicion this entry was filed under, that one member's throw, hang or interrupt could affect the others, showed nothing beyond defects listed separately.
- Other dispositions: 0.

## Validation limits

- The debate step was not run for any of the 19 entries.
- Some findings are rare with natural timing: the lost shutdown appeared in 9 of 752,758 rounds and the event from an earlier cycle in about 1 in 50,000 failed swaps, and the rates measured for late re-emissions are not production rates.
- Some further paths were shown only with controlled timing, such as registry retries, layer rebuilds and a chain nested in another chain.
- Some failing providers were written or scripted for the tests, and no published provider was shown to fail its shutdown with a fatal error, to take the API's lock there or to lose its metadata at shutdown. The published Unleash and flagd providers ran against stub or local servers.
- The wrongly accepted retry needs an initialization timeout shorter than the provider's own limit. By reading the constants, the defaults of the library and the Optimizely provider should not reach it; this was not run.
- Some related paths were not run: the registry variants of two overlapping-shutdown findings, and the ConfigCat and GO Feature Flag providers, whose exposure was judged from reading the code.
- Existing mechanisms hide or end some cases, but none covers a finding completely: the SDK's 3-second wait and interrupt during a shutdown, the library's wrapper dropping events that arrive after a shutdown, cleanup by the library or the SDK after some failed starts, a circuit breaker's own reset, and a garbage collection before a rebuild.


## Run coverage

- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | eefde76bf9763156f7d21403e4ce62bcc88513c2 |
| Current attempt source commit | eefde76bf9763156f7d21403e4ce62bcc88513c2 |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | 2h 8m |
| Phase 2 | 2h 1m |
| Phase 2.5 | 1h 28m |
| Phase 3 | 1h 5m |
| Phase 4a | 6h 16m |
| Phase 4b | 14m 49s |
| **Total** | 13h 15m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
