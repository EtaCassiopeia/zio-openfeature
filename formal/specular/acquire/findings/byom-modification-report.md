# BYOM Modification Report — zio-openfeature (provider acquisition)

- Supplied: `formal/acquire` at commit `15b2e35`, 48 files, clean in git and byte-identical to the run's source.
- Workspace: the run's `.specular-output/` directory, compared after confirmation, repair and classification finished. Paths below are relative to it; `byom/` is the run's read-only mirror of the supplied files and is not kept here.
- Method: SHA-256 of every supplied file, matched against `byom/`, `spec/`, `harness/` and `traces/`, plus the run's changelog and briefs. This comparison is not a mechanically complete patch.

**Nothing supplied was modified.** The read-only mirror `byom/formal/acquire/` and the four model files in `spec/` are byte-identical to the supplied files. That still holds after the RR-001 repair.

## Supplied assets reused without modification

- **`Acquire.tla`, `Acquire.cfg`, `AcquireShared.cfg`, `AcquireTrace.tla`**: copied into `spec/` unchanged. `spec/base.tla` EXTENDS `Acquire`, and the supplied configs still pass (160 distinct states, depth 10).
- **`validate.py`, `trace_labels.py`, `preconditions.py`, and the shared driver `formal/tracecheck.py`**: used in place from the read-only mirror `byom/formal/`. `spec/trace_selftest.py` and `spec/trace_labels_ext.py` import them and leave them unchanged.
- **Fixtures `traces/accept` (12) and `traces/reject` (25)**: run from the mirror on every harness check. In the final round 12 were accepted and 25 rejected, as expected.
- **`trace-map.md`**: the basis of `spec/instrumentation-spec.md`, which lists the supplied actions as unchanged.
- **`README.md` and `code-paths`**: inputs to `modeling-brief.md`, for the scope, the ownership rule and the "Out of reach" list.
- **`mutants.py`**: mirrored only, not run. It targets `Fix = FALSE` (the code before the fix), which `base.tla` excludes with `ASSUME Fix = TRUE`.

## Supplied assets modified in the workspace

None.

- The two changes made during validation touched only files Specular added:
  - round 0 changed `Trace.cfg` and `Trace.tla`;
  - RR-001 changed `StackShutBy` and its ghost fields in `base.tla`. The changelog records `Acquire.tla` as unchanged.
- Outside the supplied path, the recording harness the supplied README names was extended on the test side. Extended copies are kept in `harness/src/`:
  - `testkit/TraceProbe.scala` (+11/−3 lines): `endAcquire` takes the fresh fallback's observations.
  - `AcquireRecording.scala` (+46/−8 lines): probe holds, test-side lines and tagged sibling probes.
- `harness/apply.sh` copies these over the repository files only while traces are recorded, and `harness/clean.sh` restores the originals. The `source/` checkout is clean now. Main code was never changed.

## Verification assets added by Specular

- **`spec/base.tla`, `base.cfg`**: extend `Acquire` with the scenarios the supplied model leaves out:
  - S1: the fresh fallback's `Scope` at release;
  - S2: a rejected candidate's release racing the timeout or the layer's release;
  - S3: SDK-run shutdowns, after a user swap or after the API's 3 s wait;
  - S4: acquisition racing a shutdown, the owner's teardown or a swap.

  They also add the extension invariants: `ExtNoLeak`, `ExtNoStackLeak`, `LiveNotShutDown`, and the S1/S2 hunting invariants.
- **`spec/MC.tla`, `MC.cfg`, `MC_shared.cfg`, `MC_witness*.cfg` and seven `MC_hunt_*.cfg`**: bounded model checking, plus witnesses that show every new branch is reached. The hunt configs produced MC-1 to MC-4; two of them found nothing.
- **`spec/Trace.tla`, `Trace.cfg`, `TraceCheck.tla`, `TraceCheck.cfg`**: trace validation of `base.tla`. It keeps the supplied protocol (labels, with acceptance meaning `TraceNotDone` is violated) and adds a `TraceMatched` property form and a label-file postcondition form.
- **`spec/trace_labels_ext.py`, `spec/trace_selftest.py`, `spec/label-smoke/`**: respectively, a converter extension for the new actions that wraps the supplied converter, an adapter that runs the supplied driver on the new modules, and hand-written accept/reject label files.
- **`harness/` and `traces/`**:
  - `harness/` holds the new `AcquireBoundarySpec.scala` and the record, collect, coverage and negative-control scripts.
  - `traces/` holds 61 recorded runs and their label files.
  - The supplied fixtures cover only the supplied actions, so the extension needed new recordings. Real coverage is 26/26.
- **Analysis and outputs**: `modeling-brief.md`, `modeling-brief-acquire-paths.md`, `spec/brief-coverage.md` and `spec/instrumentation-spec.md`, plus the repair request, confirmation, reproduction and classification outputs. These are results; none of them changes the supplied model.

## Relationships that could not be determined reliably

- **`formal/tracecheck.py`** sits outside the supplied path, but the supplied `validate.py` and `preconditions.py` import it. Specular mirrored the repository's copy at `15b2e35` (byte-identical), assuming it belongs with them.
- **The recording harness**: `AcquireOwnershipSpec`, `AcquireNoNotReadyWindowSpec`, `TraceProbe.scala` and `AcquireRecording.scala` live in the target's test tree. This report treats them as target source that the supplied artifacts use. If they count as supplied instead, the two extended copies above are supplied assets modified in the workspace.
- **Supplied invariants under the extension**: their names and definitions are unchanged, but in `base.tla` they cover more actions, so their results there do not map one-to-one onto the supplied model's:
  - `ShutDownBeforeResources` also counts an owning instance's SDK-run or `ff.shutdown()` shutdowns.
  - Two shutdowns are recorded in ghost fields instead: the API owner's, and (since RR-001) the SDK's after a user swap on a non-owning instance.
  - `MC_hunt_api_wait.cfg` replaces `NoLeak` and `NoStackLeak` with `ExtNoLeak` and `ExtNoStackLeak`.
- **`mutants.py`**: it is unknown whether the extension's invariants still reject the pre-fix behaviours in `mutants.py`, because the mutants were not rerun.
- **`fromAcquire`**: the guidance names `fromAcquire`, but no such factory exists at `15b2e35`. The run took the acquisition scope to be `fromAcquireAsync`, including its shared-API builds.
