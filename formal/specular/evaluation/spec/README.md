# Generated model of the evaluation pipeline

No model in `formal/` covers the evaluation pipeline, so run `zof-evaluation-1` (#1082) wrote a fresh one; this was not
a bring-your-own-model run. It is kept only as the input for writing `formal/evaluation` by hand (a porting issue under
#1078). The port's PR deletes this directory.

- `base.tla`, `base.cfg`: the pipeline of one `FeatureFlagsLive`: hooks, the transaction state that forked fibers
  share, the hook and context refs, and the timed provider call.
- `ZioFiberRefs.tla`: ZIO's `FiberRef` fork, join and `locally` semantics, used by `base.tla`.
- `MC.tla`, `MC.cfg`: the model-checking wrapper and its baseline config.
- `MC_hunt_<s>.cfg`: one hunt per scenario. `cont/<s>_r<n>.cfg` rerun a hunt with the invariants earlier runs broke
  disabled; `cont/MC_premise_*.cfg` check that the liveness configs' premises are reachable.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`).
- `changelog.md`: model corrections during the run. `instrumentation-spec.md`: the map from model actions to probe
  points.

The changelog and config comments cite the run's TLC outputs as `output/<name>.log`; they are kept as
`../findings/tlc/<name>.out`. They also cite `modeling-brief.md`, `brief-coverage.md` and `bug-report.md`, which are
not kept.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_round1_bfs.out`): no error, 6,621,016 states generated, 2,123,302
distinct, depth 58 (under 2 minutes on 4 workers). Replace the config with a hunt config (or `cont/<file>.cfg`) to
rerun a hunt; `../findings/tlc/` has each one's output from the run.
