# Specular Summary

## Result

- Run status: **Complete**

The report covers 19 entries: 17 `REPRODUCED`, 1 `MASKED`, 0 `ENV_LIMITED` and 1 other disposition. Every reproduced bug involves reloading a `HoconProvider` or starting and stopping a `DeferredProvider`. A reload can report success while the application serves old, missing or another application's flags, and it can also stall or end the whole process; a deferred provider can hide a failed start, or leave the wrapped provider running after it was shut down.

## Findings

- **MC-1 — A flag read during `reload()` answers GENERAL instead of its old value or FLAG_NOT_FOUND** — Status: `REPRODUCED`. Impact: A read that overlaps a reload removing the flag fails with a provider error, and a `firstMatch` chain can return the caller's default for a flag that is on under both configs. Evidence: Exercised through the public API with concurrent reads and reloads; the next evaluation was correct.
- **MC-2 — A flag read during `reload()` answers TYPE_MISMATCH, which neither config gives** — Status: `REPRODUCED`. Impact: A read that overlaps a reload replacing the flag's parent block with a plain value fails with a type mismatch, and a default-strategy chain returns the caller's default instead of either provider's value. Evidence: Exercised through the public API with continuous reads during 5,000 reloads, in all three runs.
- **MC-3 — An older `reload()` replaces a newer config, and both calls succeed** — Status: `REPRODUCED`. Impact: Every flag read can come from the older file until someone reloads again, although both calls succeeded and the provider reports READY. Evidence: Exercised through the public API on a JVM limited to one CPU, in 17 of 45,802 rounds, and on demand with controlled timing.
- **MC-4 — A `reload()` begun after a change succeeds with the old content when another config load is running** — Status: `REPRODUCED`. Impact: The application keeps serving the old flags after a reload that reported success, until someone reloads again. Evidence: Exercised through the public API with overlapping loads; the same versions without overlap were never stale.
- **MC-5 — A `reload()` begun after a property change succeeds with the old value when another `reload()` publishes last** — Status: `REPRODUCED`. Impact: A flag overridden by a system property keeps its old value after a successful reload, until the application reloads again. Evidence: Exercised through public calls alone, with the two reloads on one provider and on two.
- **MC-6 — A `reload()` that failed on an older file leaves ERROR over the newer config** — Status: `REPRODUCED`. Impact: The provider serves the repaired file but reports ERROR until another reload succeeds, so a circuit breaker around it rejects reads and a synchronous `FeatureFlags` build refuses it. Evidence: Exercised through the public API; it occurred in 6 of 10,405 overlapping pairs under heavy CPU load and in none of 24,671 without it.
- **MC-7 — A second registration reports READY while the provider is still being built** — Status: `REPRODUCED`. Impact: If the provider's start then fails, the second domain stays Ready for good while every read that needs the provider fails and no error event arrives. Evidence: Exercised through the public API with a test provider whose constructor fails, without timing control.
- **MC-8 — `shutdown()` never reaches a delegate whose start waits for it** — Status: `REPRODUCED`. Impact: While the flag service is down, a provider the library has given up keeps its client and thread, goes on calling the service, and can keep the process running after `main` returns. Evidence: Exercised through the public API with a test provider and with LaunchDarkly's real provider against a local server that answered 503.
- **MC-9 — The delegate is started after `shutdown()` has returned** — Status: `REPRODUCED`. Impact: During a flag-service outage, closing the layer can leave the vendor's client, its threads and a blocked SDK thread running for a provider nobody uses. Evidence: Exercised through the public API with LaunchDarkly's provider against a local stub; the delegate is shut down once its late start ends, which an outage can hold off.
- **MC-10 — An overtaken `initialize()` throws the delegate's error instead of FatalError** — Status: `REPRODUCED`. Impact: Callers see a recoverable error for a provider that can never start again, so retries and readiness waits run longer than they should. Evidence: Exercised through the public API with LaunchDarkly's provider and a local endpoint that rejects the key; some paths hide it, such as a build without a domain, whose next attempt gets the FatalError.
- **MC-11 — A failed start is never reported when the delegate's `shutdown()` blocks** — Status: `REPRODUCED`. Impact: Switching a serving application to such a provider loses the working provider, and its flags fall back to defaults until another `setProvider` succeeds. Evidence: Exercised through the public API for an async build, a sync build and `setProvider`; all six controls passed.
- **MC-12 — An event under way reaches `onEvent` after `detach()` has returned** — Status: `MASKED`. Impact: An event already being delivered can still reach a wrapper after that wrapper has shut down, though no supported caller sees a wrong outcome today. Evidence: The late call was exercised through the wrappers' public calls; it is masked by the wrapper's closed event queue, by wrappers refusing to start again after shutdown, and by each wrapper having its own channel.
- **CR-D-13 — A `reload()` that cannot read `application.conf`, or finds it empty, succeeds and drops every flag** — Status: `REPRODUCED`. Impact: Every flag set in the file reverts to a default or another source's value while the reload reports success, until another reload reads the file. Evidence: Exercised through the public API with an unreadable file, a removed file and no file descriptors left, and with a shell rewriting the file in place.
- **CR-D-14 — `reload()` reads through the calling thread's class loader, not the one the provider was built with** — Status: `REPRODUCED`. Impact: After a reload that reported success, an application can serve another application's flag values or lose every flag. Evidence: Exercised through the public API in stock Tomcat and through a coursier launcher; an application started with `java -cp` is not affected.
- **CR-D-15 — `reload()` blocks a worker of ZIO's default executor while it loads** — Status: `REPRODUCED`. Impact: While a config source is slow, flag reads, timers and timeouts across the application can all stop until the load ends, or for good if the source never answers. Evidence: Exercised through the public API with only the config source held by the test; one reload was enough on one CPU, while a host with a spare worker kept running.
- **CR-D-16 — A config nested too deeply makes `reload()` exit the JVM instead of failing** — Status: `REPRODUCED`. Impact: Reloading such a config, or even a long flat list, ends the whole process and loses the requests in flight, and a restart with the same file fails too. Evidence: Exercised through the public API with valid config files, including a flat list of 1,200 lines; a file with a missing brace failed as documented.
- **CR-D-18 — A second `shutdown()` returns while the first one is still shutting the delegate down** — Status: `REPRODUCED`. Impact: An application that then closes what the provider uses, or exits, permanently loses events the provider had not yet sent, while flag evaluation is not affected. Evidence: Exercised through the public API with a stand-in provider; the provider-swap case lost events in 30 of 30 rounds.
- **CR-D-19 — An `Error` during the start leaves the provider NOT_READY without an event or a log entry** — Status: `REPRODUCED`. Impact: The application learns of the failed start only when the init timeout passes, with a false reason, and callers waiting for a registry client are blocked until then. Evidence: Exercised through the public API in all five runs, and with LaunchDarkly's provider when its server SDK was missing.
- Other dispositions: 1.

## Validation limits

- MC-1: its effect on a circuit breaker, which then rejects every flag for a while, was seen with a failure threshold of 1 but never at the default of 5.
- MC-3 and MC-6 are rare, and the stale rates measured for MC-4 apply only when loads overlap and are not a production likelihood.
- MC-3: on ten CPUs its test also saw a more frequent stale-value problem, in 1,618 of 28,797 rounds. The cause was not investigated, and the report leaves open whether MC-4 to MC-6 cover it.
- MC-4: the changed-property case was shown only with controlled timing.
- MC-7 needs one provider instance shared by two chains or wrappers, and its lasting effect also needs a failed start.
- MC-8, MC-9 and MC-10: LaunchDarkly's provider ran against local servers, not the real service. For MC-8, LaunchDarkly 2.1.0 with its default start wait is not affected, and Optimizely's shutdown comes late rather than never.
- MC-12: an application that keeps reading through a circuit breaker after shutting that breaker down does see reads rejected, which the report counts as use after shutdown.
- CR-D-13: the empty-file case is a gap in the contract rather than a breach; the verdict rests on the unreadable and missing files.
- CR-D-15: the one-CPU and two-CPU cases used a JVM setting and were not run in a real container; the observed stalls lasted 3 to 15 seconds, as long as the test held the source.
- CR-D-18: the provider was a stand-in rather than a real vendor's, and the second `shutdown()` call has to come from application code.


## Run coverage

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
| Phase 1 | 1h 44m |
| Phase 2 | 2h 31m |
| Phase 2.5 | 1h 17m |
| Phase 3 | 50m 50s |
| Phase 4a | 4h 22m |
| Phase 4b | 9m 11s |
| **Total** | 10h 54m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
