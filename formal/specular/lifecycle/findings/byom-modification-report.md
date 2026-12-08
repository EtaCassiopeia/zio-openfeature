# BYOM Modification Report — zio-openfeature, provider lifecycle

- **Supplied artifacts:** `formal/lifecycle` at commit `a566340` (74 files).
- **Final workspace:** the run's `.specular-output/` directory. Paths below are relative to it; `byom/` is the run's
  read-only mirror of the supplied files and is not kept here.
- **Phase 2 adoption inventory:** `modeling-brief-harness.md` §1. Its §4 ("Phase 2.5 was not started") was written at the
  end of Phase 2 and is now out of date: the harness, validation, confirmation and classification phases all ran later.

This comparison was written from content hashes, `diff -rq` and the workspace's own records. It is not a
mechanically complete patch.

## Nothing supplied was modified

- **The supplied directory is unchanged.** It has no tracked, untracked or ignored changes against `a566340`, and all 74
  files still carry the repository's clone time (2026-12-07 14:29:44).
- **Every workspace copy is identical to its original:**
  - the read-only mirror `byom/formal/lifecycle/`, which differs only by a `__pycache__/` that importing `trace_labels.py`
    created;
  - the five shared `formal/` tools mirrored in `byom/formal/`;
  - the 11 model and config files copied into `spec/`.
- **No supplied file was edited in the workspace.** The closest thing to a semantic change is a config-level substitution
  of one supplied operator, described under "Relationships not determined reliably".

## Reused without modification

| Supplied asset | Where | Use |
|---|---|---|
| `Lifecycle.tla` | `spec/Lifecycle.tla` | Base model. `spec/base.tla` EXTENDS it and redefines nothing. |
| `TraceValidation.tla` | `spec/TraceValidation.tla` | `spec/Trace.tla` EXTENDS it and reuses its helpers. |
| `trace_labels.py` | imported from `byom/formal/lifecycle/` | Converts every recorded run to labels. `harness/trace_labels_ext.py` wraps it. |
| `traces/accept` (22), `traces/reject` (20) | converted into `spec/trace-fixtures/supplied/` | Regression set for `Trace.tla`. All 42 give their expected verdict. |
| `validate.py`, plus the shared `formal/tracecheck.py` | `byom/` | Read, not run. `Trace.tla` and `harness/validate_traces.py` follow their conversion and per-trace bound conventions. |
| `README.md`, `code-paths` | `byom/` | Scope, model limits, and the trace-recording recipe that the harness extends. |
| `LifecycleProofs.tla`, `Generate.tla`; configs `Lifecycle`, `LifecyclePR`, `Shutdowns`, `Liveness`, `ShutdownsLiveness`, `Witness`, `Evaluation` | `spec/` | Copied, not run. Checking used the new `MC*.cfg` files. `Lifecycle.cfg` was never run, as instructed. |
| `choreographies/`, `mbt-regressions/` (README only), `replay-map.md`, `choreography.py`, `generate.py`, `Generate.cfg.in`, `mutants.py`, `codemutants.py`, `witness.py`, `preconditions.py`, `test_*.py`; shared `generate.py`, `check_paths.py`, `model_or_reason.py`, `test_model_rules.py` | `byom/` only | Read as evidence, not run. |

**Reused from the target source, outside the supplied path.** The target's own instrumentation was also reused unchanged:
- `LifecycleProbe` (main code);
- `TraceProbe` and `TraceRecording` (test code);
- six existing traced suites.

The `source/` checkout is clean at `a566340`.

## Modified in the workspace

None.

## Added by Specular

| Added | Why |
|---|---|
| `spec/base.tla`, `base.cfg` | The supplied model treats the library's bounded waits as guards, makes a shutdown one step, folds a rollback's wait into one step, and has one instance, so the four priority questions fall outside it. `base.tla` adds those branches: `Admit`'s wait elapsing, a running `shutdown()`, a rollback timeout and the watcher's elapsed wait, and sibling instances with the owner's teardown. It also adds invariants such as `ServedNotShutDown`, `BoundNotShuttingDown`, `OnlyOwnerTearsDown` and `RetiredBeforeTearDown`. |
| `spec/MC.tla`, `MC.cfg`, seven `MC_hunt_*.cfg`, `MC_premise.tla`, `MC_witness.cfg` | Bounded fault counters, hunts for the priority questions, liveness checks with reachable premises, and witnesses for every new branch. The MC-1, MC-4 and MC-5 counterexamples come from these hunts. |
| `spec/Trace.tla`, `Trace.cfg`, `harness/coverage/TraceCov.*` | A trace adapter over `base.tla`. It accepts through a POSTCONDITION, because a universal `PROPERTIES` check rejected supplied accept fixtures on dead branches. During validation it gained labels for refusals, late shutdown returns, sibling steps and evaluations. |
| `spec/trace-fixtures/` | `supplied/` holds the 42 supplied fixtures in `Trace.tla`'s label format, converted by the unchanged `trace_labels.py` (the originals are raw probe points). `supplement/` holds 6 hand-written labels files for new paths. `selftest.sh` gives the expected verdict for 48 of 48. |
| `harness/` | The supplied tooling labels only `Lifecycle`'s actions, for one instance. The harness adds:<br>• `src/LifecycleScenarioTraceSpec.scala`: 9 testkit scenarios built through `FeatureFlagsFactories`, copied into the source by `apply.sh` and removed by `clean.sh`;<br>• `trace_labels_ext.py`: the supplement's labels, and a projection of two-instance runs onto one instance, around the unchanged converter;<br>• `validate_traces.py`, `coverage.py` and `run.sh`. |
| `traces/` | 569 recorded runs and their 569 labels files. They come from the new scenarios (9) and six existing suites: `LifecycleInterleavingSpec` (478), `LifecycleModelSpec` (50), `LifecycleFaultSpec` (12), `ChoreographyReplaySpec` (7), `OrphanedProviderSpec` (7) and `ProviderNameSpec` (6). All 569 are accepted, and real coverage is 29 of 31 actions. |
| Briefs, results and reports | `modeling-brief*.md`, `defect-ledger.json`, `spec/instrumentation-spec.md`, `spec/brief-coverage.md`, `spec/changelog.md`, `spec/output/`, `spec/bug-report.md`, `confirmation/`, `repro/`, `confirmed-bugs.md`, `bug-severity.md`, `.summary-findings.md`. |

## Relationships not determined reliably

- **Substituted operator and strengthened guards.**
  - Every extension config substitutes the supplied operator: `CallShutdowns <- CallShutdownsAbsorbing`.
  - `base.tla`'s `ExtNext` strengthens two supplied guards.
  - `modeling-brief.md` argues that both agree with the supplied model on every one of its behaviours. On that argument,
    `MC.cfg`, with every new fault bounded to 0, re-checks the supplied model; it found no violation in 877,076 states.
  - No refinement check of `ExtSpec` against `Lifecycle`'s `Spec` was found in the workspace.
  - Under the substitution, the supplied `ShutDownAtMostOnce` holds by construction. The double-shutdown question is
    therefore checked through `TearDownOnce`, `BoundNotShutDown` and `ServedNotShutDown`.
- **`validate.py` and `Trace.tla`.** The supplied validator treats a violated `TraceNotDone` as acceptance; `Trace.tla`
  uses a POSTCONDITION. They agree on the 42 converted supplied fixtures, but `validate.py` was never run on the 569
  recorded traces.
- **`LifecycleProofs.tla`.** It was not re-run. Its proofs concern the supplied `Spec` and do not cover the new actions or
  invariants.
- **Choreographies.** The `ChoreographyReplaySpec` traces replay the repository's committed scripts under
  `testkit/src/test/resources/choreographies/`. The supplied README says `choreography.py` generates those scripts from the
  supplied `choreographies/*.ndjson`. This run did not regenerate them or compare them with the supplied behaviours.
- **Generation, replay and mutants.** None of these was run:
  - generation and replay: `generate.py`, `Generate.tla`, `Generate.cfg.in`, `LifecycleReplaySpec`, `replay-map.md`;
  - mutants: `mutants.py`, `codemutants.py`.

  So their correspondence with `base.tla`'s new actions is unchecked, and so is how well the new invariants catch
  planted bugs. `Generate.cfg.in` is in the mirror but was not copied into `spec/`.
