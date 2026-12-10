# Generated extension of the lane model

This is not a second lane model. `formal/lane` is the model. This directory holds the model Specular generated beside
it in run `zof-lane-1` (#1081), kept only as the input for porting its branches and invariants into `formal/lane` (a
porting issue under #1078). The port's PR deletes this directory. After that, a Specular rerun starts from
`--byom formal/lane`.

Generated files only. Like the lifecycle and acquire runs, this run widened none of the supplied modules: its copies of
`Lane.tla`, `Lane.cfg`, `Witness.cfg`, `witness.py`, `mutants.py` and `lanecheck.py` were byte-identical to
`formal/lane` at `ed72250` and are left out. Unlike the earlier runs, the generated model does not extend the supplied
one: `base.tla` is a module of its own beside `Lane.tla` (`../findings/byom-modification-report.md` gives the reason),
so nothing here reads `formal/lane` and TLC needs no `TLA-Library`:

- `base.tla`: the lane at its boundary with the provider lifecycle, which `Lane.tla` leaves out (its header): the
  registrations an emission reaches (the SDK captures the listener and attachment at emit), `ManagedProvider`'s
  per-cycle lanes, the switchable wrapper's `switchTo`, the extras wrappers' one-shot lanes and the breaker's
  decisions, the SDK's init task and queued shutdown, and the bridge to the client's status. `base.cfg` checks it on
  its own, with the plain swap and its rollback.
- `MC.tla`, `MC.cfg`: the model-checking wrapper, with the two fault injections bounded, and its convergence config.
- `MCX.tla`: `MC` with two history ghosts that filter out an analysed mechanism, so an invariant it breaks stays
  checked for every other one.
- `MC_hunt_<s>.cfg`: one hunt per scenario (S1 to S12); `cont/MC_hunt_<s>_c<n>.cfg` rerun a hunt with the invariants
  earlier runs broke disabled. `MC_followup_*.cfg`: hunt configs with only the invariants an analysed finding breaks
  first left out, so the run reaches its own target. `MCX_*.cfg`: the continuations under `MCX.tla`'s filtered
  invariants, and `MCX_control_s2_switch.cfg`, the positive control for the D-6 filter.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`), with acceptance as a postcondition
  (`Trace.tla`'s header). `trace-fixtures/`: hand-written accept (6) and reject (2) label files.
- `changelog.md`: model corrections during the run (two fidelity fixes in round 2). `instrumentation-spec.md`: the map
  from model actions to probe points.

The changelog cites the run's TLC outputs as `output/<name>.out`; they are kept in `../findings/tlc/`. Hunt configs cite
the run's `brief-coverage.md`, which is not kept.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_round2_bfs.out`): no error, 3,107,025 states generated, 675,963 distinct,
depth 37 (about 7 s on 8 workers). Replace the config with a hunt config (or `cont/<file>.cfg`) to rerun a hunt, and
`MC.tla` with `MCX.tla` for an `MCX_*.cfg`; `../findings/tlc/` has each one's output from the run.
