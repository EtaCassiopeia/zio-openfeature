# Generated extension of the caching model

This is not a second caching model. `formal/caching` is the model. This directory holds what Specular generated beside
it in run `zof-caching-1` (#1084), kept only as the input for porting its steps and invariants into `formal/caching` (a
porting issue under #1078). The port's PR deletes this directory. After that, a Specular rerun starts from
`--byom formal/caching`.

Generated files only. The supplied files the run copied (`Caching.tla`, `Caching.cfg`, `Generate.tla`,
`Generate.cfg.in`, `cachingcheck.py`, `mutants.py`, `witness.py`, `targets.py`) were byte-identical to `formal/caching`
and are read from there.

- `base.tla`, `base.cfg`: a separate module that repeats the caller and invalidation steps of `Caching.tla` and adds
  expiry, eviction, an interrupted waiter, direct `invalidateAll`, `shutdown()`, `initialize()` and event re-emission.
- `RefinesCaching.tla`, `RefinesCaching.cfg`: with the additions switched off, every behaviour of `base.tla` is one of
  `Caching.tla` (one direction, safety only). It instantiates `Caching` from `formal/caching/`.
- `MC.tla`, `MC.cfg`: the model-checking wrapper and its regression config.
- `MC_hunt_*.cfg`: one hunt each, their `_c<n>` continuations, and `MC_hunt_combined.cfg`.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`).
- `trace-fixtures/`: the runs `Trace.tla` was tested with (`accept-*` have to match, `reject-*` are altered and have to
  fail), and in `recorder/` the earlier recorder that made them.
- `basecheck.py`: runs the configs, witnesses, mutants, candidate fixes and fixtures and requires each one's verdict.
- `changelog.md`: the validation and hunting rounds. `instrumentation-spec.md`: the map from model actions to probe
  points.

The changelog and config comments cite the run's TLC outputs as `output/<name>.log`; they are kept as
`../findings/tlc/<name>.out`. They also cite `modeling-brief.md`, `brief-coverage.md` and `bug-report.md`, which are not
kept.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_bfs.out`): no error, 2,073,269 distinct states, depth 30 (under a minute on
8 workers).

`RefinesCaching.cfg` needs `formal/caching` as `TLA-Library` (1,970,881 distinct states, depth 25):

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../caching \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config RefinesCaching.cfg RefinesCaching.tla
```

Everything at once, apart from the 57-million-state `MC_hunt_combined.cfg` (add `slow` for that):

```sh
python3 basecheck.py "$TLA_JARS/tla2tools.jar"
```
