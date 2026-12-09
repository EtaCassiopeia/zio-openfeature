# Specular Summary

## Result

- Run status: **Complete**

The final confirmation report closes 12 entries: 7 reproduced bugs, all of them new, no masked or environment-limited findings, and 5 other dispositions (4 false positives and 1 dropped). The practical conclusion is that acquisition through `fromAcquireAsync` does not always release providers the way its code and documentation intend: in cases reachable through the public API, a provider's resources close before or while it shuts down, a rejected candidate is still being released after the next step has begun, or a fallback the library owns is never shut down. The other two bugs are a misleading failure cause and an inaccurate statement in the public documentation.

## Findings

- **MC-1 — The fresh fallback's Scope closes first at layer release: before the fallback is shut down, while its stack serves, and before the switch swaps it in** — Status: `REPRODUCED`. Impact: Releasing a `fromAcquireAsync` layer whose fallback keeps a resource in its `Scope` closes that resource before the fallback is shut down, so the fallback's shutdown runs against closed resources and, during the release, flags it serves can fail while the status still reads `Live`. Evidence: Exercised through the public API with an ordinary layer release in five repeated runs, with the first fallback and the real provider closing in the right order in the same runs; the evaluation failures during a release needed controlled timing.
- **MC-2 — A candidate `verify` rejected is still being released after the next attempt starts, after `onConstructionError` runs, and after the layer's release ends** — Status: `REPRODUCED`. Impact: When `verify` rejects a candidate whose shutdown is slow, a construction timeout or layer release does not wait for that shutdown, so the next attempt, the failure callback (which then gets a timeout instead of `verify`'s error) or the end of the release comes while the rejected provider's resources are still open, which in the reproduction left the instance permanently `Failed` on its fallback. Evidence: Exercised through the public API with no library change; the only timing control was a latch in the test provider's own shutdown standing in for a slow shutdown, and a bound local port stood in for an exclusive resource.
- **MC-4 — Owning instance: the release closes `acquire`'s Scope while the provider's shutdown still runs past the SDK's 3 s wait** — Status: `REPRODUCED`. Impact: On an instance that owns its API, releasing the layer, shutting the instance down or swapping its provider closes `acquire`'s `Scope` after the SDK's 3-second wait while a slower provider shutdown is still running, so the provider's final flush fails on a closed client and nothing retries it. Evidence: Exercised through the public API on the unmodified library with a provider whose shutdown takes about five seconds, with the same result in repeated runs; a shutdown of about one second closed in the right order.
- **CR-D-4 — A switch refused because the instance was shut down or retired fails construction with an error that blames `setProvider`** — Status: `REPRODUCED`. Impact: If the instance is shut down or retired while acquisition is still initializing, the acquisition status ends permanently `Failed` and `onConstructionError` receives an error blaming a `setProvider` that was never called, although the providers themselves are released correctly. Evidence: Exercised through the public API with timing controlled only by a latch in the test provider's initialization, with the same result in repeated runs; a genuine `setProvider` produces the identical error, so the two causes cannot be told apart.
- **CR-D-5 — The `fromAcquireAsync` Teardown scaladoc calls each attempt's `Scope` a child `Scope`, but it is a `Scope.make`, not a child of the layer's** — Status: `REPRODUCED`. Impact: The public documentation says each acquisition attempt's `Scope` is a child of the layer's, but it is independent, so a reader would expect a layer release to close `acquire`'s resources that in fact stay open until an abandoned blocking call returns. Evidence: Exercised through the public API with the library unchanged and a real child scope as a control, consistently across six runs; the code's behaviour is the intended design, so the defect is the documented claim.
- **CR-G1 — A call that never returns (`acquire`, `verify`, `compose`, the stack's `initialize()`, a provider's `shutdown()`) leaves a library wait unbounded or a provider or `Scope` unreleased beyond the documented exceptions (G1)** — Status: `REPRODUCED`. Impact: When the real provider's shutdown never returns, the default composed stack never shuts the fresh fallback down, so whatever the fallback started keeps running after the layer is released, on some paths with nothing logged. Evidence: Exercised through the public API with no library change and the hang simulated by latches in the test's own providers; the fallback was shut down as soon as the hung shutdown returned, and when the shutdown returns normally both members are shut down.
- **CR-G4 — Interrupting the caller that builds a `fromAcquireAsync` layer leaves the first fallback, the bound switch or the instance unreleased, released twice or released out of order (G4)** — Status: `REPRODUCED`. Impact: An interrupted `fromAcquireAsync` layer build can leave the first fallback without an owner, so its shutdown is never called and whatever it started at construction keeps running, whether or not the instance owns its API. Evidence: Exercised through the public API with no library change: without timing control, 17 to 20 of 600 randomly timed interrupts per run hit the window, cases with controlled timing reproduced it directly, and no fallback was ever shut down twice.
- Other dispositions: 5.

## Validation limits

- No library code was changed to reproduce any bug; where timing mattered it was controlled with latches in the tests' own providers or callbacks, or with the library's existing test probe.
- MC-1's evaluation failures during a release were shown only with controlled timing, while the ordering defect showed on every ordinary release; on a shared API only releases that overlap construction are claimed.
- MC-2's lasting failure was shown with a bound local port standing in for an exclusive resource held by `acquire`; the overlap itself ends once the rejected provider's shutdown finishes.
- MC-4 needs a provider whose shutdown takes longer than the SDK's 3-second wait; a shorter shutdown closed in the right order.
- CR-G1 needs a real provider whose shutdown never returns together with a fallback that holds resources of its own, and the leak ends if that shutdown returns.
- CR-G4's window is narrow (17 to 20 of 600 randomly timed interrupts), and the leaked fallback was never initialized, so it keeps only what it acquired at construction.
- CR-D-5's harm to an application is argued rather than observed, because no code in the repository relies on the documented claim.


## Run coverage

- Source analysis was skipped.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | 15b2e35405b8991e0d17f42a2df9f41f210b7599 |
| Current attempt source commit | 15b2e35405b8991e0d17f42a2df9f41f210b7599 |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 1h 32m |
| Phase 2.5 | 1h 14m |
| Phase 3 | 25m 28s |
| Phase 4a | 3h 23m |
| Phase 4b | 14m 7s |
| **Total (incomplete)** | 6h 50m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
