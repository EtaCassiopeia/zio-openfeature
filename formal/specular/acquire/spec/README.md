# Generated extension of the acquire model

This is not a second acquire model. `formal/acquire` is the model. This directory holds the extension Specular
generated on top of it in run `zof-acquire-1` (#1081), kept only as the input for porting its branches and invariants
into `formal/acquire` (a porting issue under #1078). The port's PR deletes this directory. After that, a Specular rerun
starts from `--byom formal/acquire`.

Generated files only. Like the lifecycle run, and unlike the registry run, this run widened none of the supplied
modules: its copies of `Acquire.tla`, `Acquire.cfg`, `AcquireShared.cfg` and `AcquireTrace.tla` were byte-identical to
`formal/acquire` at `15b2e35` and are left out. `Acquire.tla` is read from `formal/acquire/` through `TLA-Library`:

- `base.tla`: `EXTENDS Acquire` and adds, at its boundary, what it leaves out (S1 to S4 in its header): the fresh
  fallback's `Scope`, whose finalizers the layer's release runs first; a rejected candidate's release as an interval of
  its own; the SDK's shutdowns after a user swap and inside `api.shutdown()`'s 3 s wait; and `ff.shutdown()` and the API
  owner's teardown racing construction. `base.cfg` checks it at `Acquire.cfg`'s bounds.
- `MC.tla`, `MC.cfg`, `MC_shared.cfg`: the model-checking wrapper, with the other fibers' interventions bounded, and its
  regression configs for an owning and a non-owning instance.
- `MC_witness.cfg`, `MC_witness_shared.cfg`: reachability of every new branch (run with `-workers 1`).
- `MC_hunt_*.cfg`: one hunt each; `cont/MC_hunt_<name>.r<n>.cfg` rerun a hunt with the properties earlier runs broke
  disabled (written by `../harness/derive_cfg.py`).
- `Trace.tla`, `Trace.cfg`, `TraceCheck.tla`, `TraceCheck.cfg`: trace validation of the harness's runs (`../harness`) in
  the property form and the postcondition form; the supplied protocol (`INVARIANT TraceNotDone`) is run by
  `trace_selftest.py`, which writes its own configs.
- `trace_labels_ext.py`: the supplied `formal/acquire/trace_labels.py`, imported unchanged, extended with the new
  actions' labels. `trace_selftest.py`: runs the supplied driver `formal/tracecheck.py` on these modules.
  `label-smoke/`: hand-written accept and reject label files for the new actions.
- `changelog.md`: model corrections during the run, including repair RR-001, which withdrew MC-3.
  `instrumentation-spec.md`: the map from model actions to probe points.

The changelog cites the run's TLC outputs as `output/<name>.out`; they are kept in `../findings/tlc/`.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../acquire \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_round2_bfs.out`): no error, 1,319 states generated, 608 distinct, depth 12
(about a second). `MC_shared.cfg` gives the same counts. Replace the config with a hunt config (or `cont/<file>.cfg`)
to rerun a hunt; `../findings/tlc/` has each one's output from the run.
