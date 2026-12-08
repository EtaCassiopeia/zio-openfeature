# Generated extension of the lifecycle model

This is not a second lifecycle model. `formal/lifecycle` is the model. This directory holds the extension Specular
generated on top of it in run `zof-lifecycle-1` (#1079), kept only as the input for porting its branches and invariants
into `formal/lifecycle` (#1103). The port's PR deletes this directory. After that, a Specular rerun starts from
`--byom formal/lifecycle`.

Generated files only; the supplied modules they extend (`Lifecycle.tla`, `TraceValidation.tla`) are read from
`formal/lifecycle/`, so a check here runs against the current model:

- `base.tla`: `EXTENDS Lifecycle` and adds, behind fault bounds, the branches it leaves out: Admit's wait elapsing with
  the SDK's shutdown still queued, a `shutdown()` still running, a rollback whose wait times out, the orphan watcher's
  own elapsed wait, and a sibling instance's queued shutdowns and the owner's teardown.
- `MC_witness.cfg`: reachability of every new branch (run with `-workers 1`).
- `MC.tla`, `MC.cfg`: the model-checking wrapper with every fault bounded to zero; every invariant must hold.
- `MC_hunt_*.cfg`: one fault enabled each; `cont/*.cont<n>.cfg` continue a hunt with the broken invariant disabled.
- `MC_premise.tla`, `cont/*.premise.cfg`: premise checks for the liveness hunts.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's labels files (`../harness`).
- `changelog.md`: model corrections during the run. `instrumentation-spec.md`: the map from model actions to probe points.

Checking `MC.cfg` from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../lifecycle \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected: no error, 877,076 distinct states, depth 23 (about 10 s on 10 cores). Replace `MC.cfg` with a hunt config
(or `cont/<file>.cfg`) to rerun a hunt; `../findings/tlc/` has each one's output from the run. Premise configs run with
`MC_premise.tla`.
