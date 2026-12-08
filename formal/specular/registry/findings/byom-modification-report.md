# BYOM Modification Report — zio-openfeature, registry and shared API

- **Supplied artifacts:** `formal/registry` at commit `cc27e9c` (83 files, the same commit as the run's source).
- **Final workspace:** the run's `.specular-output/` directory. Paths below are relative to it; `byom/` is the run's
  read-only mirror of the supplied files and is not kept here.
- **Phase 2 adoption inventory:** `modeling-brief.md`, "Artifact inventory". It lists `Registry.tla`, `RegistryTrace.tla`
  and `Generate.tla` as adopted unchanged. That was true at the end of Phase 2, but spec validation later changed their
  `spec/` copies (below). The header of `spec/Trace.tla` has the same out-of-date wording.

This comparison was written from content hashes, `diff`, git state and the workspace's own records
(`spec/changelog.md`, `harness/INSTRUMENTATION.md`, `harness/trace-coverage.md`, `analysis-report.md`). It is not a
mechanically complete patch.

## The supplied directory is unchanged

- **No changes against `cc27e9c`.** The directory has no tracked, untracked or ignored changes. 66 files carry the clone
  time (2026-12-07 14:29:44). The other 17 carry the time of the checkout to `cc27e9c` (2026-12-08 06:04:39), and they
  are exactly the files that differ between `cc27e9c` and the clone's `a566340`.
- **Byte-identical mirrors:**
  - `byom/formal/registry/` holds all 83 files, with no `__pycache__`.
  - The five shared `formal/*.py` helpers in `byom/formal/` match the repository's.
  - `traces/raw/supplied/` holds the 57 supplied fixtures.
- **Where supplied files did change:** only in workspace copies under `spec/` and in a forked labeler under `harness/`.
  See "Modified in the workspace".

## Reused without modification

| Supplied asset | Where | Use |
|---|---|---|
| `Registry.cfg` | `spec/` | Phase 2 ran it as a control on the unmodified model, which passed (562,942 states). `base.cfg` and `MC.cfg` reuse its bounds. |
| `Concurrent.cfg`, `Builds.cfg`, `Targets.tla` | `spec/` | Copied, not run. The hunts reuse `Builds.cfg`'s bounds. |
| `traces/accept` (28), `traces/reject` (29) | `traces/raw/supplied/`; converted into `traces/supplied-*.labels.ndjson` and `traces/selftest/reject/` | Regression set for `Trace.tla`. In the final run all 28 were accepted and all 29 rejected. The accept fixtures were recorded at an earlier commit, so they are not counted toward coverage. |
| `trace_labels.py` | `byom/` | Phase 2 converted fixtures with it (`spec/trace-fixtures/`). Since round 1 the pipeline runs a fork instead (below). |
| `README.md`, `trace-map.md` | `byom/` | The action-to-code tables and the model's exclusions. They are the basis of the brief's Sec. 3, the guard audit (`modeling-brief-guards.md`) and `spec/instrumentation-spec.md`. |
| `validate.py`, shared `tracecheck.py` | `byom/` | Read, not run. `Trace.tla` keeps their existential acceptance. |
| `code-paths`, `replay-map.md`, `generate.py`, `Generate.cfg.in`, `targets.py`, `test_generate.py`, `mbt-regressions/`, `mutants.py`, `codemutants.py`, `simmutants.py`, `preconditions.py`; shared `generate.py`, `model_or_reason.py`, `check_paths.py`, `test_model_rules.py` | `byom/` only | Kept as evidence. None was run. |

**Reused from the target source, outside the supplied path.** No main code changed. The run reused:
- the probes `LifecycleProbe` (main code), and `TraceProbe` and `RegistryRecording` (test code);
- the `SharedApiFixtures` providers;
- four existing suites that already record registry runs: `ProviderOwnershipShutdownSpec`, `FeatureFlagRegistrySpec`,
  `RegistryFaultSpec` and `BoundDomainSpec`.

`source/` is at `cc27e9c` with one untracked file, the harness's `RegistryScenarioTraceSpec.scala`, which is identical
to the copy in `harness/src/`. `harness/apply.sh` installs that file, and `harness/clean.sh` removes it; `clean.sh` was
not run at the end.

## Modified in the workspace

The originals are untouched. The workspace copies below differ from them. Each change is marked "Round 1" in its file
and recorded in `spec/changelog.md` (spec validation, round 1).

| Supplied asset | Workspace copy | What changed | Why |
|---|---|---|---|
| `Registry.tla` | `spec/Registry.tla` (+222/−47 lines) | Three widenings:<br>1. The SDK's `shutDownOld` may run after the outcome that queued it: `defer` on `SwapDone`, `Complete`, `SwapFail` and `InitSettle`, a `queued` set, and a new `SdkShutOld` action.<br>2. An owner's explicit shutdown leaves the API reusable: `OwnerClose(explicit)`, `stale`, a `gone` phase, `ApiReuse`, `StaleClose`, and the invariant `StaleCloseSparesReusedApi`.<br>3. A registry retry with another provider may time out without the library recording the shutdown it leaves queued: `viaRetry`; `TrackedWait` in place of `Waiting` in the refusal guards; `BuildTimeout` without its exclusion of such retries; a reworked `ReleaseReplaced`. | Runs recorded at `cc27e9c` went beyond the supplied model:<br>• The S2 runs were rejected, because there the swap returns before `shutDownOld` runs.<br>• The S3 runs were rejected, because there a reused API is torn down again.<br>• The S1d run was accepted only because the model cleared the queued shutdown, a false negative.<br>These widenings carry D-2, D-3 and D-1's timeout path (MC-1 to MC-3). |
| `RegistryTrace.tla` | `spec/RegistryTrace.tla` (+23/−5) | A `Flag` helper, the new action signatures, `TimeoutDecided`, and disjuncts for the new labels (`Lookup`, `CreateRefused`, `SwapRefused`, `BuildTimeout`, `SdkShutOld`, `ApiReuse`, `StaleClose`). | So that the extended labels can drive the widened model. |
| `Generate.tla` | `spec/Generate.tla` (5 lines) | Its call sites pass `FALSE` for the new `defer` and `explicit` parameters. | Keeps it parsing against the widened `Registry.tla`. It was not run. |
| `trace_labels.py` | forked as `harness/trace_labels_ext.py` (+225/−10) | Emits the new labels and flags: `defer`, `SdkShutOld`, `explicit`, `ApiReuse`, `StaleClose`, `BuildTimeout`'s `decided` and `shut`, the test-recorded `CreateRefused`, `Evict`, `SwapRefused` and `Lookup`, and `inferred` on an unrecorded `Evict`. It also changes the existing mappings of `Evict`, `SwapDone`, `OwnerClose` and steps after a close. | Same round. The copy under `byom/` stays byte-identical. `harness/convert.py` and `spec/trace_to_labels.py` import only the fork. |

## Added by Specular

| Added | Why |
|---|---|
| `spec/base.tla`, `base.cfg` | Two history variables, `rebound` and `sdkHits`, over `Registry`. They change none of its behaviour. They add scenario S1: a provider that a registry retry replaced, bound again before the SDK's queued shutdown runs. S1 is checked by the invariant `QueuedShutdownSparesRebound` and the action properties `Build/Swap/RollbackNeverBindsQueuedUnheld`. |
| `spec/MC.tla`, `MC.cfg`, `MC_r1_cont.cfg`, six `MC_hunt_*.cfg` and their six `_cont` reruns | Hunt constraints that steer the search to S1's build, swap, rollback and retry-timeout paths, S2's deferred rebind, and S3's stale owner. The MC-1 to MC-3 counterexamples come from these runs. |
| `spec/Trace.tla`, `Trace.cfg`, `TraceAccept.cfg`, `trace_to_labels.py`, `trace-fixtures/` | `Trace.tla` wraps `RegistryTrace` for Specular's file contract. It accepts through a POSTCONDITION and updates `base.tla`'s history. `TraceAccept.cfg` drops the two finding invariants, so that defect runs are checked to their end. `trace-fixtures/` holds 8 smoke fixtures from Phase 2. |
| `harness/` | `src/RegistryScenarioTraceSpec.scala`, with 16 scenario runs: 10 from harness generation and 6 added in round 1. Also `apply.sh`, `clean.sh`, `convert.py`, `validate_traces.py`, `coverage.py`, `run.sh`, `INSTRUMENTATION.md`, `trace-coverage.md` and `validation/`. |
| `traces/` | 96 runs recorded at `cc27e9c` in `raw/registry/`: 80 from the four existing suites and 16 from the scenario spec. 90 became labels files; 6 are not modelled. Of the 90, 79 are accepted. The other 11 stop on a finding invariant, but each is accepted to its end under `TraceAccept.cfg`. Real coverage is 25 of 25 actions. |
| Briefs, results and reports | `modeling-brief.md`, `modeling-brief-guards.md`, `analysis-report.md`, `defect-ledger.json`, `spec/instrumentation-spec.md`, `spec/brief-coverage.md`, `spec/changelog.md`, `spec/output/`, `spec/bug-report.md`, `spec/findings.json`, `confirmation/`, `repro/`, `confirmed-bugs.md`, `bug-severity.md`, `.summary-findings.md`. |

## Relationships not determined reliably

- **The widened `Registry.tla` against the supplied one.** No refinement or equivalence check was found. The widening
  is not purely additive: it relaxes guards (`TrackedWait`, `BuildTimeout`), and it gives `ReleaseReplaced` a new
  conjunct (`q \in leftBehind`) and different effects. The evidence that it still admits the supplied behaviours is
  indirect:
  - The 28 supplied accept fixtures are still accepted.
  - The 29 reject fixtures are still rejected. One of them, `instance-binds-after-the-owner-closed`, is now rejected
    for a different reason: it reads as an API reuse and is rejected at `UnretiredSibling`.
  - Round 1's exhaustive `MC_r1_cont.cfg` run (673,682 distinct states) found every supplied invariant holding.

  The Phase 2 control run of `Registry.cfg` predates the widening, and no rerun on the widened model is recorded.
- **Generation, replay and mutants.** None of these was run:
  - the generator: `generate.py`, `Generate.cfg.in`, `Targets.tla`, `targets.py`;
  - the replay: `RegistryReplaySpec`, `replay-map.md`, `mbt-regressions/`;
  - the mutation checks.

  So it is unchecked whether the generated behaviours and the mutants still match the widened model. `Generate.tla`'s
  exclusions were read as candidate shapes, not regenerated. The simulation specs the guidance names
  (`SharedApiSimulationSpec`, `RegistrySimulationSpec`) lie outside the supplied directory, and no workspace record shows
  them run.
- **`validate.py`.** It was never run, neither on the supplied fixtures nor on the 96 recorded runs. Where the records
  say `Trace.tla` "matches validate.py's verdicts", they mean the fixtures' expected accept and reject verdicts.
- **Reject fixture count.** Phase 2's records (`modeling-brief.md`, `analysis-report.md`) say 31 supplied reject
  fixtures were rejected. The supplied directory holds 29, and the final self-test checked those 29. The records do not
  say where the other two came from.
- **The labeler fork and the smoke fixtures.** The fork changes existing mappings as well as adding labels. The
  unmodified labeler converted the eight smoke fixtures in `spec/trace-fixtures/` in Phase 2. For three of them, the
  round 1 conversion of the same supplied run in `traces/` differs. No re-validation of the smoke fixtures after round 1
  is recorded.
