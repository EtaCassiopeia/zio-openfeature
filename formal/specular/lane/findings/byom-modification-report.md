# BYOM Modification Report — zio-openfeature, the event lane

- **Supplied:** `formal/lane` at commit `ed72250` (8 files, the same commit as the run's source).
- **Final workspace:** the run's `.specular-output/` directory, compared after confirmation and classification
  finished. Paths below are relative to it; `byom/` is the run's read-only mirror of the supplied files and is not kept
  here.

**Nothing supplied was modified.** The supplied directory is unchanged (`git status` is clean at `ed72250`). Every copy
of it is byte-identical to the original (SHA-256): the intake mirror `byom/formal/lane/` (all 8 files), the adopted
copies in `spec/` (6 files), and the `formal/lane` directories of the run's source checkout and of all 14 confirmation
worktrees.

## Supplied assets reused without modification

| Supplied file | Workspace copy | Use in this run |
|---|---|---|
| `Lane.tla` | `spec/Lane.tla` | The model of one lane's inside (order of receipt, the API-lock argument, the 3 s close bound), kept as is. The boundary model was written beside it. |
| `Lane.cfg` | `spec/Lane.cfg` | Run directly with TLC: no error, 166,323 distinct states, depth 45. |
| `Witness.cfg` | `spec/Witness.cfg` | Run directly: `NoDrop` violated, as documented (the `setProviderAndWait` cut-off stays reachable). |
| `witness.py`, `mutants.py`, `lanecheck.py` | `spec/` | Copied, not rerun. The two configs were run with TLC directly instead. |
| `README.md`, `code-paths` | `byom/formal/lane/` only | Scope, and the documented limits the run must not report. |

## Supplied assets modified in the workspace

None. Later phases found inaccuracies in the supplied model and its README. The copies were left unchanged, and the
fixes are recorded only as recommendations:

- The README's account of the `setProviderAndWait` cut-off, and `Witness.cfg`'s literal step (the close running under
  the writer's lock), are not what SDK 1.23.0 does. 1.23.0 submits the replaced wrapper's shutdown to its executor
  (`modeling-brief-environment.md` E6; `confirmed-bugs.md` entry 13, CR-gap-2).
- The README omits a second route to the 3 s cut-off: the SDK can run a replaced wrapper's shutdown inline while
  holding its `registerStateManagerLock` (entry 11, CR-9).
- `Lane.tla` does not model emit-time capture and detach, `Awaitable.FINISHED` drops, the Java lock's reader admission,
  or handler dispatch (E6).

## Verification assets added by Specular

Nothing else was supplied: no trace validation, model-checking wrapper, hunt configs, instrumentation mapping or
harness. The guidance's questions concern the lane's boundary with the provider lifecycle, which `Lane.tla` does not
contain (one lane, no second provider, no registrations, no client status). So Specular added:

- **Analysis:** `modeling-brief.md`, with `modeling-brief-environment.md` and `modeling-brief-boundary.md`, and
  `defect-ledger.json`.
- **Boundary model:** `spec/base.tla`, a new module beside `Lane.tla`, not an extension of it. Extending it would have
  meant redefining `Lane`'s processes. It models registrations, emit-time capture, per-cycle lanes, `switchTo`, the
  extras wrappers' lanes and the breaker's decisions, the SDK's init task and queued shutdown, and the bridge to the
  client's status.
  - Related files: `base.cfg`, `MC.tla`/`MC.cfg`, `MCX.tla` (two history ghosts for filtered invariants), the
    `MC_hunt_*`, `MC_followup_*` and `MCX_*` configs, and TLC output in `spec/output/`.
  - Spec validation converged in 2 rounds, after two fidelity fixes to `base.tla` (`spec/changelog.md`).
- **Trace validation**, which the guidance noted did not exist: `spec/Trace.tla`/`Trace.cfg`,
  `spec/instrumentation-spec.md`, and `spec/trace-fixtures/` (6 accept, 2 reject).
- **Harness** (`harness/`):
  - Three test-side scenario specs: `LaneHarness.scala`, `LaneScenarioTraceSpec.scala` and `LaneExtrasTraceSpec.scala`.
    They reuse the library's `LifecycleProbe` points through the testkit's `TraceProbe`; main code was not
    instrumented, as the guidance required.
  - Tooling and docs: `apply.sh`, `clean.sh`, `convert.py`, `validate_traces.py`, `coverage.py`, `INSTRUMENTATION.md`
    and `trace-coverage.md`.
  - The 30 recorded traces are in `traces/`.
- **Hunting and confirmation:**
  - From model checking: `spec/bug-report.md`, `spec/findings.json`, `spec/candidates.json`,
    `spec/persistent-findings/` and `spec/finding-confirmation/`.
  - Per finding: `confirmation/<ID>/`, holding the investigation, the report, an `issue.json` for reproduced findings,
    and a worktree at `ed72250`.
  - Reproductions: `repro/` (specs, runners and logs).
  - Final reports: `confirmed-bugs.md`, `bug-severity.md` and `.summary-findings.md`.

Outside `.specular-output/`, nothing tracked was changed in any copy of the repository. The only additions are
untracked test files:

- `harness/apply.sh` left its three test specs in the run's source checkout.
- The confirmation worktrees hold the same three specs, plus the reproduction spec copy in four of them (CR-7, MC-1,
  MC-2, MC-4).
- The repository the model was supplied from holds neither.

## Relationships that could not be determined reliably

- **`base.tla` versus `Lane.tla`.** The two modules share no definitions and have no refinement mapping between them.
  `base.tla` models the lane at its own level of abstraction; for example, it abstracts the lock's reader admission
  (E6, item 4). The brief argues that the two agree on the lane's inside, but that was never checked, and `Lane.tla`'s
  properties were rechecked only on `Lane.cfg`.
- **Traces versus the supplied model.** The 30 traces validate `base.tla` (`Trace.tla` extends `base`), not `Lane.tla`,
  which still has no trace validation.
  - Within `base.tla`, 12 of 33 actions are covered by records of their own.
  - 20 more run only as inferred silent steps, because the run forbade new probes in main code.
- **`Witness.cfg` versus SDK 1.23.0.** The brief reads the witness as standing for 1.23.0's real cut-off route: any
  write-lock holder kept past 3 s, such as a `setProviderAndWait` on another domain. Its literal step is not 1.23.0's,
  so this correspondence is an interpretation.
- **The supplied scripts.** `witness.py`, `mutants.py` and `lanecheck.py` were not rerun, so the README's witness and
  mutant tables were not reconfirmed at `ed72250`.
- **`code-paths`.** It lists only `OrderedEmitter.scala`. `base.tla` also describes `ManagedProvider`, the extras
  wrappers, `ProviderRegistration`, `FeatureFlagsLive` and `EventBridge`. Which `code-paths` file, or which `formal/`
  directory, should own the new model was not decided.
