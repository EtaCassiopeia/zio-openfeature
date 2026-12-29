# Specular Summary

## Result

- Run status: **Complete**

All 12 confirmation entries have a final result: 9 are REPRODUCED, 2 are false positives and 1 was dropped; none is MASKED or ENV_LIMITED. Seven of the nine are new, and two (MC-5 and MC-7) were already reported upstream and are not fixed there. In practice, the circuit breaker can report a status that contradicts the circuit, reject every call to a healthy provider, pass a provider's hang or error on to its callers, and lose data at shutdown.

## Findings

- **MC-1 — A circuit that a poll closes is never announced, so the status stays STALE after recovery** — Status: `REPRODUCED`. Impact: After an outage the reported status can stay wrong although every flag is answered, so recovery handlers never run and a readiness gate can refuse a healthy application. Evidence: Exercised through the public API on the real clock; 12 of 40 simulated outages with default settings left the status stuck.
- **MC-2 — The delegate's READY event is lost when a poll trips the breaker between `reset()` and `isClosed`** — Status: `REPRODUCED`. Impact: A healthy provider stays reported as failed, so a readiness probe built on that status keeps failing although evaluations succeed. Evidence: Exercised through the public API with the state polled on every call, where 8 of 141,493 outages lost the event.
- **MC-3 — A circuit that a poll opens is never announced: the status is READY while every call is rejected** — Status: `REPRODUCED`. Impact: During an outage every call is rejected while health checks and event handlers still see a ready provider, so operators get no warning. Evidence: Exercised through the public API with default settings and two providers that the library ships.
- **MC-4 — `initialize()` returns normally with the circuit open: the status is READY while every call is rejected** — Status: `REPRODUCED`. Impact: An application can start on, or be switched to, a provider whose every call is rejected while everything reports success, and a switch also shuts down the healthy old provider. Evidence: Exercised through the public API with a provider that reports an error state at start-up; the variant caused by an event during start-up needed a short delay inside the provider to happen every time.
- **MC-5 — An interrupted caller is recorded as a failure of the delegate** — Status: `REPRODUCED`. Impact: A few cancelled flag reads can lock every other reader out of a healthy provider until the reset timeout passes. Evidence: Exercised through the public API with a real provider over HTTP; readers got no answer for 30.7 s while the provider answered all 25 direct requests.
- **MC-6 — The trip of a failed `initialize()` outlives a later one that succeeds** — Status: `REPRODUCED`. Impact: After a failed start and a successful retry, the application gets a client that reports ready but rejects every read, for about 30 s by default and indefinitely with an infinite reset timeout. Evidence: Exercised through the public API, also with the library's own Optimizely provider; with an infinite reset timeout, reads were served again only after the provider sent its own ready event.
- **MC-7 — A second `shutdown()` returns while the first is still running** — Status: `REPRODUCED`. Impact: Data that the wrapped provider is still sending when it is shut down or replaced is lost for good. Evidence: Exercised with unmodified library code and the documented wiring; 3 of 8 batches were lost at scope close and at process exit.
- **CR-D-7 — A `getState()` that hangs or is slow blocks the call that polls, even while the circuit is open** — Status: `REPRODUCED`. Impact: A caller can hang for as long as the provider's state check does, even when the breaker should reject the call at once. Evidence: Exercised through the public API with a test provider whose state check blocks.
- **CR-D-8 — An `Error` thrown by the delegate's `getState()` reaches the application and leaves the circuit closed** — Status: `REPRODUCED`. Impact: Flag reads can throw the provider's error into the application or return the wrong value, again and again, for as long as the provider's state check fails. Evidence: Exercised through the public API with default settings and errors that the JVM raised itself.
- Other dispositions: 3.

## Validation limits

- MC-1: only outages in which calls hang were measured, not services that fail fast. A ready event that the provider sends after its recovery corrects the status.
- MC-2: at the default polling interval the event was lost only when a debugger held the timing. The variant with a `STALE` report was not run.
- MC-5: an infinite reset timeout was not run; the library's documentation says the circuit would then stay open.
- MC-7: the wrapped provider and the slow endpoint are test code, and a provider that stops when the SDK interrupts it was not run.
- CR-D-7: the report found no existing provider whose state check blocks. The refusal of all reads after many blocked state checks was measured with a 50 ms polling interval; the time it takes at the default interval is computed, not measured.
- The disk filled up during the work on MC-3 and stopped one run, which passed on retry; the report warns that runs for other findings may have been hit too.
- The optional debate that challenges each verdict was not run for any entry.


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
| Phase 2 | 2h 25m |
| Phase 2.5 | 2h 3m |
| Phase 3 | 49m 47s |
| Phase 4a | 4h 27m |
| Phase 4b | 20m 9s |
| **Total (incomplete)** | 10h 6m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
