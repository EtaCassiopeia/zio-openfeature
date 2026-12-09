# Specular Summary

## Result

- Run status: **Complete**

The confirmation report ends with 6 reproduced bugs. Four are new, one was already known upstream and is still open there, and one was already known and has since been fixed upstream, after the tested revision. No entry is masked, environment-limited or given another disposition. In five of the bugs, a provider is shut down while an instance still serves it or a slot still holds it for a retry, or a stale owner tears down an API that newer instances use. The affected client then either keeps reporting Ready while its flag reads fail, or stops working altogether. The sixth bug leaves a provider running with no owner after the registry has been closed. The report records every one of these end states as permanent and found nothing that masks them.

## Findings

- **MC-1 — A registry retry's queued shutdown of the provider it replaced reaches that provider after it is bound again (D-1)** — Status: `REPRODUCED`. Impact: When a domain's failed build is retried with another provider, the provider it replaced can be bound again elsewhere before the replacement's initialization returns, and it is then shut down while it serves, so that client keeps reporting Ready while every flag evaluation fails. Evidence: Triggered through the public registry API on all five re-binding paths, using providers whose first initialization fails or is slow; the same test run against the later upstream fix triggered none of the five paths and refused the conflicting call instead.
- **MC-2 — After a swap returns, a build, a sibling's swap or the same instance's swap back binds the old provider before the SDK's `shutDownOld` runs (D-2)** — Status: `REPRODUCED`. Impact: A provider that a swap has just moved off can be installed again by a registry build, a sibling instance, a swap back or a failed swap's rollback before the SDK's queued shutdown of it runs; that shutdown then closes it while it serves, and the client stays Ready while its flag reads fail until it swaps to a different provider. Evidence: Triggered through the public API only. The sibling swap that the documentation advises happened with no timing help in 1 of 300 and 5 of 300 runs. With timing controlled only inside the new provider, two paths happened on every run when its metadata call took 1 ms, and all four happened deterministically when it held the SDK's thread once.
- **MC-3 — An owner shut down explicitly tears a reused API down again when its scope closes (D-3)** — Status: `REPRODUCED`. Impact: When an API-owning instance is shut down explicitly, its later scope close tears the reused global API down a second time, which permanently retires the instances built on that API since the shutdown and shuts down their provider, or a provider the user bound directly. Evidence: Triggered with sequential public calls and no races to win, following the documented advice to build a new layer after a shutdown, and the result was the same in three separate test runs; a control that closed the old scope before the reuse left the new instance working.
- **CR-4 — A non-owner's shutdown, scope close, failure decision, rollback or timed-out swap shuts down a provider the owner or a sibling serves, or tears the shared API down (S4)** — Status: `REPRODUCED`. Impact: While a non-owning instance's failed swap rolls back, a sibling, the owner or a newly built layer can install the provider that failed, and the SDK's queued shutdown then closes it, leaving that client Ready while its evaluations fail until it swaps to a different provider. Evidence: Triggered through the public API on one shared OpenFeature API, with a latch inside the test providers' own initialization setting the timing. The same test also triggered the bug on a newer upstream main revision, and in a control that installed the provider after the rollback had finished, the provider served correctly.
- **CR-5 — Code-reachable shapes the model's guards exclude: a same-provider retry timing out with its initialize() still running, a timed-out swap of a shared provider, a second queued shutdown of one manager (S5)** — Status: `REPRODUCED`. Impact: During a backend outage, registry retries that time out can leave one retry waiting; after the registry's close has shut the provider down, that retry initializes it again and leaves it running with no owner, so nothing ever shuts it down. Evidence: Triggered through the public registry API, with latches in the test providers deciding when their calls return, in five of five runs on each of two Java versions; in one variant the close itself ended the hung call, so no timing help was needed after the close.
- **CR-6 — A failed retry's releaseReplacedFailure shuts down a provider another domain's failed build left running for its own retry; slot reads see the SDK's default-slot fallback for unbound named domains (S6)** — Status: `REPRODUCED`. Impact: When one domain's retry with a replacement provider also fails, the library shuts down the earlier provider even though another domain or the default client still holds it for its own retry; with a provider that cannot restart, such as the repository's Optimizely provider, that other client then keeps failing even after its backend recovers. Evidence: Triggered with sequential public registry calls and no timing control, using a test provider and the real Optimizely provider against a local stand-in for its datafile service. The same result held on a newer upstream revision. In controls without the failed retry the provider kept running, and with the Optimizely provider the other domain recovered.
- Other dispositions: 0.

## Validation limits

- All six were exercised through the library's public API with no change to library code; MC-1's test read internal state only to observe which provider a slot binds. MC-3 and CR-6 needed no timing control. The others used test providers to control timing: an initialization that fails once or is slow, a latch inside a provider call, a 1 ms metadata call or a one-time hold of the SDK's thread. One MC-1 path also advanced the test clock. With no timing help, MC-2 happened only on its sibling-swap path.
- MC-2's swap-back path works only when the SDK's queued task runs more than 3 seconds late. Its shape was taken from the finding's description, not from the model's counterexample files.
- MC-3 needs scope lifetimes that are not nested, where the old scope closes after its replacement is built. ZIO's ScopedRef and Reloadable, and a nested scoped block, are not affected.
- CR-4 was confirmed only on the rollback path. The report found the non-owner's other paths correct: its shutdown and scope close, its failure decisions and its timed-out swaps.
- CR-5 was confirmed only for timed-out retries of one provider where a second retry is still waiting when the registry closes. Of the finding's other rows, a single timed-out retry followed by the close is by design, one is absorbed by existing handling, one was checked in code only and one was not examined. One of CR-5's control tests also showed a separate problem: a replacement provider that the init watchdog shut down is later served as Ready. That problem is outside CR-5's verdict and still needs its own confirmation.
- Part (b) of CR-6, the default-slot fallback for unbound named domains, is not a defect. CR-6's permanent failure applies only to providers that cannot restart; a provider that can restart sees only an extra shutdown and re-initialization.
- The only recovery the report records is manual: a swap to a different provider ends MC-2 and CR-4, and binding a new provider instance or creating a new registry ends CR-6. Nothing recovers the others: MC-1's memoized client stays broken, MC-3's retired instance refuses a new provider, and nothing ever shuts down CR-5's leftover provider.
- Results are for the tested source revision with OpenFeature Java SDK 1.23.0. MC-1 has since been fixed upstream and MC-2 is still open there. CR-4 and CR-6 also reproduced on newer upstream revisions.
- The report records that the debate step was not run for any of the six entries.


## Run coverage

- Source analysis was skipped.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | cc27e9c0695707e07e9837a41b3397c9e1caeb78 |
| Current attempt source commit | cc27e9c0695707e07e9837a41b3397c9e1caeb78 |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 55m 43s |
| Phase 2.5 | 39m 50s |
| Phase 3 | 1h 41m |
| Phase 4a | 1h 38m |
| Phase 4b | 14m 33s |
| **Total (incomplete)** | 5h 10m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
