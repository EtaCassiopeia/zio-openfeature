# Specular Summary

## Result

- Run status: **Complete**

The report has 34 entries: 29 defects reproduced on unmodified code, 4 real defects whose effect an existing mechanism currently masks, and 1 entry with another disposition; none was limited by the environment. Most of them concern starting, stopping and restarting the Optimizely provider: an application can be told that the provider is READY while no flag can be evaluated, can miss or misorder change events, and can lose conversions, hang at shutdown, or leave datafile pollers running.

## Findings

- **MC-1 — `initialize()` returns normally after a shutdown, so the SDK reports READY over a closed provider** — Status: `REPRODUCED`. Impact: The SDK and the readiness probe report a working provider while every flag evaluation fails, and this does not clear by itself. Evidence: Reproduced through the public API with a late datafile; five full runs gave the wrong outcome 105 of 105 times, against none in a control copy that fails the start instead.
- **MC-2 — After an unexpected exception from `initialize()`, every retry does nothing and the SDK reports READY** — Status: `REPRODUCED`. Impact: A provider whose first start failed unexpectedly is later reported as READY although it can never serve a flag until it is shut down or replaced. Evidence: All 4 triggers reproduced in 5 of 5 runs, three of them through public calls only; the default synchronous build reports the failure instead of hiding it.
- **MC-3 — A change back to the revision captured at READY is not announced** — Status: `REPRODUCED`. Impact: After a datafile is rolled back to the revision seen at the start, cached reads and change listeners keep the withdrawn values although the provider itself already answers correctly. Evidence: All four runs gave the same result, and the control in which every revision was new announced each change.
- **MC-4 — An answer without a usable datafile counts as a successful fetch, so the provider stays READY or leaves STALE** — Status: `REPRODUCED`. Impact: The provider can keep reporting READY while it serves an outdated datafile, so alerts and fallbacks that depend on its status do not act. Evidence: Exercised with ordinary configuration, no added delays and no injected state; plain failures such as a 500 or a connection reset correctly gave STALE in the controls.
- **MC-5 — A second `shutdown()` blocks forever while evaluations go on** — Status: `REPRODUCED`. Impact: A second `shutdown()` call can hang forever under steady evaluation traffic, which delays or blocks the application's own shutdown. Evidence: The second call never returned in 6 of 6 runs with a slow event endpoint, and all 5 controls were clean.
- **MC-6 — `track()` during the close loses the conversion silently or throws a raw `IllegalStateException`** — Status: `REPRODUCED`. Impact: Conversions tracked while the provider is closing are reported as accepted but never sent, or the caller gets an internal exception. Evidence: Both outcomes were exercised through the public API with normal operations only.
- **MC-7 — An evaluation during the close can answer GENERAL instead of PROVIDER_NOT_READY** — Status: `REPRODUCED`. Impact: An evaluation that races a shutdown can report a general failure instead of "provider not ready", so recovery code written for that case does not run. Evidence: Seen through the public API under load without timing help and again in a replay with controlled timing; it stays hidden when the library's admin API replaces the provider.
- **MC-8 — READY can be visible after `shutdown()` has returned** — Status: `MASKED`. Impact: For about 10 microseconds after a shutdown the provider can still look READY or ERROR, and a caller-managed provider can still accept a conversion. Evidence: Masked by a re-check that restores `NOT_READY` and by the SDK refusing evaluations until the start has returned; no flag evaluation through the SDK or `FeatureFlags` ever saw the wrong state.
- **MC-9 — A shutdown while the watchdog starts makes `initialize()` throw a raw `RejectedExecutionException`** — Status: `REPRODUCED`. Impact: The caller gets an error about a thread pool that does not say the provider was shut down, which points the diagnosis in the wrong direction. Evidence: Hit by all three ways of starting the provider in a small share of races between two threads; the provider itself ended in the right state every time.
- **MC-10 — A shutdown just before the `isValid` check makes `initialize()` throw a raw "Connection pool shut down"** — Status: `REPRODUCED`. Impact: The caller is told that a connection pool was shut down instead of that the provider was. Evidence: Seen in 11 of 11,500 direct races without timing help and again with controlled timing; the provider's own state stayed right.
- **MC-11 — With a caller-managed client, `shutdown()` does not end the wait inside `isValid`** — Status: `REPRODUCED`. Impact: With a client the application built itself, a start that is waiting for its datafile can stay blocked for up to 10 seconds more after the shutdown by default. Evidence: Shown through public calls in both runs; a provider built by the library ended its wait at once in the same test.
- **MC-12 — The watchdog can emit STALE or READY after `shutdown()` has returned** — Status: `REPRODUCED`. Impact: An application can receive a STALE or READY event from a provider that is already shut down, and the SDK then keeps showing that state for it. Evidence: Seen in 19 of 20 trials for each event when the shutdown was aimed at the window; a shutdown made by the library's own wrapper drops the event.
- **MC-13 — The datafile handler can emit CONFIGURATION_CHANGED after `shutdown()` has returned** — Status: `REPRODUCED`. Impact: A change event that arrives after shutdown can make an application that re-reads its flags replace a good value with the default for good. Evidence: Seen in free-running races aimed at the moment of a change and in six scenarios with the handler held; three shutdown paths drop the event.
- **MC-14 — An event emitted before `shutdown()` returns can be delivered after it** — Status: `REPRODUCED`. Impact: An event announced before shutdown can reach the application afterwards and make it overwrite its last good flag value with the default. Evidence: Reproduced with and without a second registration that delays delivery; nothing arrived late when the API itself, a layer that owns it, or a provider swap did the shutdown.
- **MC-15 — Events can be delivered out of order and leave the SDK at STALE over a provider that is READY** — Status: `REPRODUCED`. Impact: After a short outage the SDK can keep reporting STALE for a provider that has recovered, which misleads health checks and alerts while flags still evaluate. Evidence: Reproduced with direct SDK registration, where 10 seconds of healthy operation did not correct it; providers registered through the library showed it only with controlled timing.
- **MC-16 — CONFIGURATION_CHANGED can reach the client before PROVIDER_READY** — Status: `MASKED`. Impact: A datafile change during a start can be announced before the provider is READY, so a flag read made in response is refused. Evidence: Shown only with controlled timing; masked because the READY event follows and every read from then on serves the new revision.
- **MC-17 — READY restarts the staleness clock, so STALE comes late for an old datafile** — Status: `REPRODUCED`. Impact: A provider that starts late during a datafile outage reports READY for up to one extra staleness period, so a circuit breaker keeps serving the overdue datafile. Evidence: STALE came late in 3 of 3 logged runs, and on time in a control without the clock restart.
- **MC-18 — If READY captures no revision, no later change is ever announced** — Status: `REPRODUCED`. Impact: Later flag changes, including a switched-off kill switch, do not reach change listeners, and cached reads stay outdated until their lifetime ends. Evidence: Reproduced by choosing only the datafile service's delay and the moment the application starts; the control with an early datafile announced every change.
- **MC-19 — An overtaken `initialize()` carries on inside the next cycle of a caller-managed provider** — Status: `REPRODUCED`. Impact: Moving away from a provider and back while its first start is still running can leave every flag on its default, or make later changes arrive twice. Evidence: The failed start was reproduced with default timeouts and only a slow datafile, and the leftover handler also appeared in rounds with nothing held.
- **MC-20 — The rest of an old `shutdown()` ends the next cycle and leaves a running provider NOT_READY** — Status: `REPRODUCED`. Impact: After two provider changes in quick succession, the SDK can report READY while every flag returns its default, and this does not clear by itself. Evidence: Seen through public calls in 31 of 40 fresh processes; swaps made through `FeatureFlags` were not affected.
- **MC-21 — A handler of an earlier cycle can emit a change in the next cycle** — Status: `REPRODUCED`. Impact: After a provider is swapped out and back in, a late change event can make a subscriber read the default for a flag that is on, until its next read. Evidence: Reproduced without timing help using a config manager that rebuilds its configuration on every read; the SDK's polling client needed controlled timing.
- **MC-22 — A handler of an earlier cycle can release the next cycle's wait** — Status: `MASKED`. Impact: A restarted provider's wait for its datafile can be ended by a handler left from its previous start, although no caller or consumer gets a wrong result from it. Evidence: Masked because both starts share one client that is already valid when any handler runs, and because validity is checked again before READY.
- **MC-23 — A handler stays registered for good when a retry after an interrupted start meets `shutdown()`** — Status: `REPRODUCED`. Impact: An application listener can receive every datafile change twice for as long as the client lives, and still receive one after the provider is shut down. Evidence: Reproduced with public API calls only in 5 of 5 runs of a free-running race; removing the leftover handler by hand brought the count back to normal.
- **CR-D-20 — `shutdown()` on a thread whose interrupt flag is set drops queued conversions and leaves SDK threads behind** — Status: `REPRODUCED`. Impact: Conversions still queued when an interrupted thread shuts the provider down are lost for good, and SDK threads stay alive. Evidence: All 60 queued conversions were lost over 12 rounds, against none in the control that stopped without an interrupt.
- **CR-D-21 — A fatal error during the close escapes `shutdown()` and leaves a READY provider that keeps polling** — Status: `REPRODUCED`. Impact: The provider stays READY and keeps polling the datafile service until the process ends, although its application has stopped. Evidence: A real class-loading error showed it in both scenarios that stopped a minimal servlet application, and in neither control.
- **CR-D-22 — A client build that fails after the poller has started leaves the poller running** — Status: `REPRODUCED`. Impact: A failed provider build can leave a background poller that keeps requesting the datafile and that the application has no way to stop. Evidence: Exercised through the public API with the same result in all four runs, and both controls were clean.
- **CR-D-23 — Turning the watchdog on switches off the eviction of idle datafile connections** — Status: `REPRODUCED`. Impact: On a network that silently drops idle connections, every second datafile fetch fails, so a flag change can take effect one poll interval late. Evidence: Shown with the SDK's default settings against an emulated network that drops idle connections; the effect was gone once eviction was restored.
- **CR-D-26 — `fromOptimizelyClient` gets no datafile notifications when the client and its datafile manager have separate `NotificationCenter`s** — Status: `REPRODUCED`. Impact: Change events never arrive, so cached values go out of date, and a slow first datafile can fail the start even though it has loaded. Evidence: Shown through the public API in all 6 cases, and all 5 controls were clean.
- **CR-D-27 — `getState` stays ERROR while a retry after a failed start waits for the datafile** — Status: `MASKED`. Impact: While a failed start is retried, the provider reports ERROR where the documentation promises `NOT_READY`, which in the documented flows tested changed only the wording of some messages. Evidence: Masked because evaluations answer the same in both states, and because the circuit breaker is already open, is kept from acting by the `NOT_READY` gate, or closes again by itself.
- **CR-D-29 — An evaluation on an interrupted thread clears the caller's interrupt flag** — Status: `REPRODUCED`. Impact: Worker threads that read flags through the Java client can miss their stop signal, so thread pools keep running and the process may not exit. Evidence: In a loop that works briefly and then reads a flag, 20 of 20 thread pools ignored the stop request, against none with an in-memory provider as control; the library's ZIO API was not affected.
- **CR-D-30 — A first datafile that the SDK rejects is reported as one that did not load** — Status: `REPRODUCED`. Impact: When the service delivers a datafile the SDK refuses, the failed start tells the operator to check the key and network although both are fine. Evidence: All 5 kinds of rejected datafile gave the same message as a failed fetch, with the same result in two runs.
- **CR-D-33 — `OpenFeatureAPI.shutdown()` cuts the close after 3 s, although `closeTimeout` allows up to 4 s for each of its two waits** — Status: `REPRODUCED`. Impact: Events still queued after 3 seconds are lost when the application stops through the OpenFeature API, even if a longer close timeout is configured. Evidence: Present in 3 of 3 runs through public API calls; the same backlog was delivered in full when the provider was shut down directly.
- **CR-D-34 — An interrupted `make` leaves a datafile poller that nobody can stop** — Status: `REPRODUCED`. Impact: An interrupted provider build can leave a poller that runs until the process ends, and repeated layer retries during an outage pile up more of them. Evidence: A race that lost 282 pollers in 877 calls; the scoped variant lost none in 402 calls.
- Other dispositions: 1.

## Validation limits

- Several runs used local test servers in place of Optimizely's services, for example MC-4, MC-14, CR-D-26 and CR-D-33, and several passed the project's own test HTTP client to the provider.
- The race rates come from tests aimed at the timing window and do not reflect production, as the report notes for MC-7, MC-8, MC-13, MC-14, MC-18 and MC-21.
- Some effects were shown only with controlled timing: the early change reaching a consumer in MC-16, the library-registered path of MC-15, the polling client in MC-21, the event that reaches a restarted application in MC-12, and the early end of the datafile wait in MC-20.
- MC-3: that a rollback inside Optimizely's own app is not affected rests on a documentation statement seen only in search results.
- MC-8: harm from the one path that nothing masks, a conversion accepted just after shutdown, is argued and was not observed.
- MC-17: the extra delay of about 5 minutes with the documented example settings is derived from the code, not measured.
- CR-D-20: the production event wiring was rebuilt by hand for most parts, because the real one posts to Optimizely's servers; through the real factory the loss is a race.
- CR-D-21: a real error was triggered in only one of the three affected close steps; the other two rest on reading the code.
- CR-D-23: the network was emulated, and whether Optimizely's CDN closes idle connections first was not checked.
- CR-D-26: the default 5-minute cache lifetime was watched for 25 seconds, not to its end.
- CR-D-29: flags with a CMAB experiment were not run, and the worker loops are the test's own.
- CR-D-33: whether Optimizely's own endpoint counts requests aborted in flight is untested.
- CR-D-34: the counts vary because it is a race, and next to a service that answered 503 the build itself lost no poller in the recorded run.


## Run coverage

- Stage coverage details are unavailable because this run resumed after an interruption.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | f5621196ce3d0a6a8e4ec08432adf559a6006c52 |
| Current attempt source commit | f5621196ce3d0a6a8e4ec08432adf559a6006c52 |

## Detailed reports

- [Confirmation reports](confirmation/), one per reproduced or masked finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 3h 59m |
| Phase 2.5 | 1h 24m |
| Phase 3 | 1h 6m |
| Phase 4a | 9h 57m |
| Phase 4b | 23m 12s |
| **Total (incomplete)** | 16h 51m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
