# Generated extension of the registry model

This is not a second registry model. `formal/registry` is the model. This directory holds the extension Specular
generated on top of it in run `zof-registry-1`, kept only as the input for porting its branches and invariants into
`formal/registry` (a porting issue under #1078). The port's PR deletes this directory. After that, a Specular rerun
starts from `--byom formal/registry`.

Generated files only. Unlike the lifecycle run, this run widened three supplied modules in its own copies, so those
copies are kept; every other supplied file is read from `formal/registry/` through `TLA-Library`. TLC resolves a module
in this directory before the library path, so a check here uses the widened copies:

- `Registry.tla`: the supplied model at `cc27e9c`, widened in spec validation round 1 (its header and `changelog.md`):
  the SDK's `shutDownOld` may still be queued after a swap or build returned (`defer`, `SdkShutOld`); an owner shut
  down explicitly leaves the API reusable, and its scope close tears the API down again (`ApiReuse`, `StaleClose`,
  `StaleCloseSparesReusedApi`); a registry retry with another provider may time out (`BuildTimeout`, `viaRetry`).
- `RegistryTrace.tla`: the supplied trace module with the new labels' disjuncts.
- `Generate.tla`: the supplied generator, changed only so that it parses against the widened `Registry.tla`; not run.
- `base.tla`: `EXTENDS Registry` and adds two history variables (`rebound`, `sdkHits`) for a provider bound again while
  the SDK still has its shutdown queued, checked by `QueuedShutdownSparesRebound` and the
  `Build/Swap/RollbackNeverBindsQueuedUnheld` action properties. `base.cfg` checks it at `Registry.cfg`'s bounds.
- `MC.tla`, `MC.cfg`: the model-checking wrapper with the hunt constraints, and its regression config.
- `MC_hunt_*.cfg`: one hunt each; `cont/*_cont.cfg` rerun a hunt with the broken properties disabled, and
  `cont/MC_r1_cont.cfg` is `MC.cfg` with every property a round-1 counterexample broke disabled.
- `Trace.tla`, `Trace.cfg`, `TraceAccept.cfg`: trace validation of the harness's labels files (`../harness`);
  `TraceAccept.cfg` drops the two finding invariants, to show a run that violates one is still a behaviour of the model.
  `trace_to_labels.py` converts one raw run; `trace-fixtures/` holds the smoke fixtures `Trace.tla` reads without `JSON`.
- `changelog.md`: model corrections during the run. `instrumentation-spec.md`: the map from model actions to probe points.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar` (`-deadlock`, as
for `formal/registry`):

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../registry \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -deadlock -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_r1_run1.out`): action property `SwapNeverBindsQueuedUnheld` is violated at
depth 7, the swap back of MC-2 (the distinct-state count at that point varies with the worker count). With
`-config cont/MC_r1_cont.cfg`: no error, 673,682 distinct states, depth 22 (about 5 s on 10 cores), as in
`../findings/tlc/MC_r1_run6.out`. Replace the config with a hunt config (or `cont/<file>.cfg`) to rerun a hunt;
`../findings/tlc/` has each one's output from the run.
