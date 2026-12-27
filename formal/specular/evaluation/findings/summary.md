# Specular Summary

## Result

- Run status: **Complete**

All 14 entries in the confirmation report were reproduced; none was masked, environment-limited, or left with another disposition. The main conclusion is that zio-openfeature can break guarantees in its own documentation when used through its public API: transactions can serve or record the wrong flag value and leak past their block or into another request, hook stages can be skipped or repeated so that metrics miscount, and a flag read in uninterruptible code can hang with an unresponsive provider despite its timeout.

## Findings

- **MC-1 — Two fibers of one transaction are served different values for one key, and the cache and the result keep only the last writer** — Status: `REPRODUCED`. Impact: Parallel reads of the same uncached flag in one transaction can get different values, and the returned transaction result keeps only the one recorded last. Evidence: Exercised through the public API, and the exact interleaving was replayed with controlled timing; all four full runs agreed.
- **MC-2 — A cross-type read replaces the cached entry, so a later read of the original type can see a different value** — Status: `REPRODUCED`. Impact: If a flag changes during a transaction that also reads it as another type, a later read can contradict the first one, and the transaction result reports only the later value. Evidence: Exercised through the public API as a plain sequence of reads on one fiber, with the same result in all three runs.
- **MC-3 — A fiber forked inside a transaction keeps the transaction after the block has returned** — Status: `REPRODUCED`. Impact: Work that outlives the block, such as a background job started from a request, keeps getting the finished transaction's overrides and cached values, can miss a flipped kill switch, and cannot open a fresh transaction of its own. Evidence: Exercised through the public API with latches that only order the steps; all three runs agreed.
- **MC-4 — Joining a fiber imports another fiber's transaction and scoped context** — Status: `REPRODUCED`. Impact: A fiber that joins a fiber started by another request is then evaluated with that request's overrides and targeting, and the transaction results of both requests can be wrong. Evidence: Exercised through the public API without source changes; all three runs agreed.
- **MC-5 — An evaluation can run a hook list that was never registered** — Status: `REPRODUCED`. Impact: Changing hooks at runtime can make an overlapping evaluation run a hook twice, skip a hook that was registered throughout, or run a hook without one that was added before it. Evidence: Exercised through the public API with real concurrent fibers; a replay with controlled timing gave the same result.
- **MC-6 — The effective context can merge a global and a client context that never coexisted** — Status: `REPRODUCED`. Impact: Changing both contexts at runtime can make an overlapping evaluation or tracking event use a combination the instance never held, and the caller gets the provider's answer for it. Evidence: Exercised through the public API with concurrent fibers; at one context change per millisecond, about 1 in 365 changes affected an overlapping evaluation.
- **MC-7 — A dying `finallyAfter` or `error` hook skips the remaining hooks of that stage** — Status: `REPRODUCED`. Impact: Hooks registered before the failing one lose that stage, so any cleanup they do there never happens and the built-in metrics hook can miss a failed evaluation. Evidence: Exercised through the public API with ordinary hooks that throw; the interrupted-evaluation case needed controlled timing.
- **MC-8 — The transaction records a provider value that its caller was never served** — Status: `REPRODUCED`. Impact: When an `after` hook fails, the caller gets the default or the call dies, but the transaction result says the provider's value was served, and a later read in the block can return that value from the cache. Evidence: Exercised through the public API with ordinary hooks that throw; all three runs agreed.
- **MC-9 — A dying `error` hook replaces the original typed failure or error-coded resolution** — Status: `REPRODUCED`. Impact: Callers get a general error instead of the real reason, such as provider not ready or flag not found, or the call dies and their error handling never runs. Evidence: Exercised through the public API with an ordinary hook that throws; results were identical on JDK 17 and JDK 21.
- **MC-10 — An interrupted caller can leave a running abandoned provider call uncounted** — Status: `REPRODUCED`. Impact: When the provider hangs, the cap on abandoned calls can let another evaluation through, which then waits for its timeout instead of failing at once. Evidence: Exercised through the public API by interrupting callers after a tuned delay; each of the three runs hit the window three times in roughly 1,500 to 2,500 attempts.
- **MC-11 — A timed evaluation in an uninterruptible region is not bounded by its timeout, and a hung provider hangs the caller forever** — Status: `REPRODUCED`. Impact: A flag read in a finalizer, a resource acquisition or other uninterruptible code waits for as long as the provider stays silent, which can also stop an application from shutting down. Evidence: Exercised through the public API against the unmodified library; with a 300 ms timeout the caller was still waiting after 6 seconds, and a test application had to be killed 10 seconds after a shutdown signal.
- **CR-D-7 — A hook whose `supportedFlagTypes` changes during one evaluation can run `before` without `finallyAfter`, or the reverse (D-7)** — Status: `REPRODUCED`. Impact: A hook that changes its supported types during an evaluation can miss its closing stage, so whatever it acquired at the start is never released, although flag values and other hooks are not affected. Evidence: Exercised through the public API under ordinary load, using a test hook whose supported types change; all four runs agreed.
- **CR-D-8 — `FeatureHook.metrics` counts one evaluation twice, as a success and as a failure, when a hook registered before it dies in `after` (D-8)** — Status: `REPRODUCED`. Impact: Application metrics become misleading, because one failed evaluation is reported once as a success and once as a failure. Evidence: Exercised through the public API with the SDK's in-memory provider; 100 failed evaluations were counted as 100 successes and 100 failures.
- **CR-D-12 — A defect thrown inside `evaluate` skips the `error` stage and leaves `finallyAfter` with no details (D-12)** — Status: `REPRODUCED`. Impact: When a flag's codec throws, the built-in metrics and logging hooks miss the failed evaluation, so monitoring can show no failures while every read falls back to the default or dies. Evidence: Exercised through the public API with the SDK's in-memory provider; the metrics and logging hooks missed all 12 evaluations that failed because a codec threw.
- Other dispositions: 0.

## Validation limits

- MC-7, MC-8, MC-9 and CR-D-8 depend on an application hook that throws, and CR-D-12 was reproduced with flag codecs that throw.
- CR-D-7 needs a hook that changes its own supported types during an evaluation; the report found no such hook in the repository or in public code.
- MC-5 and MC-6 need hooks or contexts to change while evaluations are running, and MC-10 needs an interruption to land in a window that the test reached by tuning a delay.
- MC-11 affects applications that read flags in uninterruptible code; nothing in the repository itself does so. The opt-in circuit breaker provider ends the wait with an error when built with `make` or `apply`, but not when built with `scoped`.
- MC-11, CR-D-8 and CR-D-12 were compiled directly with Scala 3.3.9 because sbt could not be used in that environment. For CR-D-12, Scala 2.13 was not built and only 16 hook-related specs were run.
- For CR-D-12, missing `finallyAfter` details are wrong only where the provider had already answered, which is three of the six places a codec can throw; elsewhere the documentation promises none.
- For MC-3, joining the forked fiber after the block did not put the opening fiber back into the transaction, and the effect on context merging was not tested separately. For MC-5, it was argued but not demonstrated that context added by a skipped `before` hook never reaches the provider.
- The report records the debate step as not run for all 14 entries.


## Run coverage

- Source analysis was skipped.
- Formal model generation was skipped.
- Execution trace collection was skipped.
- Trace validation and model checking were skipped.
- Candidate confirmation was skipped.
- Automated repair follow-up was skipped.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | 91bf199bad40bdc3ef1d346d8cbdd57f82cbeb2c |
| Current attempt source commit | 91bf199bad40bdc3ef1d346d8cbdd57f82cbeb2c |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | 1h 44m |
| Phase 2 | 3h 41m |
| Phase 2.5 | 1h 54m |
| Phase 3 | 1h 43m |
| Phase 4a | 2h 55m |
| Phase 4b | 9m 21s |
| **Total** | 12h 7m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
