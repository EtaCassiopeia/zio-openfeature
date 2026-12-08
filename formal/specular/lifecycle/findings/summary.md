# Specular Summary

## Result

- Run status: **Complete**

The confirmation report ends with 7 reproduced bugs: 6 are new, and 1 was already known upstream, where the maintainers accepted it as a trade-off and have not fixed it. No entry is masked, environment-limited or given another disposition. In each bug an instance keeps reporting Ready after the provider it depends on has been shut down, so its flag reads fail, and in one case the stale instance later answers reads with another instance's provider. The report found nothing that masks these states, and the affected instance does not repair itself; the validation limits below list the few recovery paths it records.

## Findings

- **MC-1 — A swap back admitted after Admit's bound elapses is shut down by the SDK's late shutDownOld (D-1)** — Status: `REPRODUCED`. Impact: After a swap back to an earlier provider, or a re-install after a rollback, the SDK's late shutdown closes the provider the instance is serving, so the instance stays Ready while every flag evaluation fails and nothing is logged. Evidence: Reproduced through ordinary `setProvider` calls with a test provider that holds the SDK's own thread inside a call the SDK already makes, with no library change; without the hold, the SDK's shutdown lands first and the re-install serves correctly.
- **MC-4 — The orphan watcher's own shutdown releases a provider whose SDK shutdown is still queued; a reinstall is shut down while serving (D-2)** — Status: `REPRODUCED`. Impact: After a swap that timed out, swapping back to the previous provider lets the SDK's still-queued shutdown close it while it serves, so the instance stays Ready while every evaluation fails, the provider's events stop arriving and re-installing it is skipped. Evidence: Exercised through the public `setProvider` API with the SDK's thread made late, either by an existing test probe hold or by a provider whose metadata call stalls; with no delay the control behaves correctly, and the defect showed in each of three runs.
- **MC-5 — A sibling instance's queued SDK shutdown of a provider reaches it after this instance swapped to it (D-3)** — Status: `REPRODUCED`. Impact: When two instances share one OpenFeature API, one of them can install a provider that a sibling has just swapped away from, even when following the documented advice to retry once that swap ends, and the SDK's queued shutdown then closes it while the instance keeps reporting Ready and its flag reads fail or fall back to defaults with only a warning. Evidence: Exercised through the public API only; it occurred in 5 of 500 runs with no timing help, and in every run once the sibling's new provider took 1 ms or more in a metadata call the SDK makes.
- **CR-D-4 — A non-owning instance retired during its synchronous build is seeded Ready (D-4)** — Status: `REPRODUCED`. Impact: A non-owning instance whose build is still waiting for its provider when the API's owner shuts down is handed out reporting Ready, and keeps reporting Ready after the owner's teardown shuts its provider down and every read fails, for the instance's whole lifetime when the owner's scope close caused the retirement. Evidence: Exercised through public builds, with a provider whose initialization takes time and no probes or sleeps, in 61 of 200 and 40 of 200 natural races, and deterministically with an existing test probe hold.
- **CR-2 — A re-bind path that bypasses Admit while the previous provider's shutdown() is still running (Scenario 2)** — Status: `REPRODUCED`. Impact: A failed swap's rollback can reinstall a provider whose earlier shutdown is still running, so once that shutdown finishes the instance keeps reporting Ready, readiness waits return Ready and every evaluation fails until a later successful swap or shutdown. Evidence: Exercised with public API calls only, using a provider whose first initialization fails and whose shutdown is slow, with a test latch fixing where the swap lands inside that shutdown; it showed in 4 of 4 runs, and both controls behaved correctly.
- **CR-3 — A failed swap's rollback whose own wait times out hands the failed provider to the orphan watcher (Scenario 3)** — Status: `REPRODUCED`. Impact: A provider object that a new instance reuses can be shut down by a closed instance's late SDK shutdown, leaving the new instance Ready while every evaluation fails and the provider's events are lost. Evidence: Exercised through the public API with test providers and a latch that controls when a hung initialization returns, with no library change; two runs gave identical results, and a control without the late return behaved correctly.
- **CR-4 — Sibling instances on one OpenFeatureAPI: the owner's retire-then-teardown of a non-owner, and non-owner teardown paths (Scenario 4)** — Status: `REPRODUCED`. Impact: A non-owning instance built while the API's owner is tearing the API down is never retired, so it keeps reporting Ready after its provider is stopped and, once the application builds a new owner on the same global API, answers its reads with that owner's flag values. Evidence: Exercised through the public API on the process-global API with default ownership, with a slow provider initialization as the only timing control; two runs gave identical output.
- Other dispositions: 0.

## Validation limits

- All seven were exercised through the library's public API with no change to library code, and most relied on test providers to control timing: a slow or held provider call on the SDK's own thread, a latch fixing when a slow or hung provider call returns, a slow provider initialization, or an existing test probe hold. With no hold or added delay, the MC-1 and MC-4 controls behaved correctly and MC-5 occurred in 5 of 500 runs (0 of 200 and 7 of 200 in earlier runs); CR-D-4 occurred in 61 of 200 and 40 of 200 natural races with no probes or sleeps.
- CR-3's reported defect is not the one its finding predicted: the predicted repeated settling or teardown of the orphaned provider and the held swap lock did not occur in any tested ending, and the reported defect is a different late-shutdown path found in the same scenario.
- CR-D-4, CR-2, CR-3 and CR-4 came from code review rather than from a model-checking counterexample; for the first three, the report notes that the model does not reach the path (a build before the model's initial state, a shutdown that is still running, the rollback's own wait).
- Recorded recovery: on the owner's explicit-shutdown path, the wrong Ready status of CR-D-4 and CR-4 ends when the owner's scope later closes; the shortest-order variant of MC-4 is a temporary refusal that a retry clears; whether swapping to a different provider clears MC-1 was not tested.
- Not exercised: the FeatureFlagRegistry build path for CR-4, judged not exposed because its builds are interrupted before the API teardown runs, and a follow-on double-teardown case for MC-5, which was not reproduced separately.
- The report records that the debate step was not run for any of the seven entries.
- Results are for the pinned source revision with OpenFeature Java SDK 1.23.0 on JDK 21; the SDK's own behaviour was treated as environment and not reported.


## Run coverage

- Stage coverage details are unavailable because this run resumed after an interruption.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | a566340992cf55d7f340c889debd94f4262db9a6 |
| Current attempt source commit | a566340992cf55d7f340c889debd94f4262db9a6 |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 1h 47m |
| Phase 2.5 | 1h 52m |
| Phase 3 | 2h 12m |
| Phase 4a | 2h 17m |
| Phase 4b | 15m 31s |
| **Total (incomplete)** | 8h 25m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
