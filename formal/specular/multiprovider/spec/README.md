# Generated model of the multi-provider chain

No model in `formal/` covers the multi-provider chain, so run `zof-multiprovider-1` (#1083) wrote a fresh one; this was
not a bring-your-own-model run. It is kept only as the input for writing `formal/multiprovider` by hand (a porting issue
under #1078). The port's PR deletes this directory.

- `base.tla`, `base.cfg`: `LongAwareMultiProvider`: `initialize`, `shutdown`, member events and evaluations, with the
  SDK's pool and emitter threads.
- `MC.tla`, `MC.cfg`: the model-checking wrapper and its baseline config. `MC.tla` ends with the questions that
  `hunt.py --questions` asks.
- `MC_hunt_<s>.cfg`: one hunt per scenario; `MC_hunt_s5_*_live.cfg` are the liveness checks and
  `MC_baseline_sequential.cfg` the run without overlapping calls.
- `hunt.py`: runs a hunt to the end, switching off each violated property in turn, so no continuation configs are kept.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`).
- `trace-fixtures/`: the runs `Trace.tla` was tested with (`accept-*` have to match, `reject-*` are altered and have to
  fail), the program that recorded them and the checker.
- `changelog.md`: model corrections during the run. `instrumentation-spec.md`: the map from model actions to probe
  points.

The changelog and config comments cite the run's TLC outputs as `output/<name>.out`; they are kept in
`../findings/tlc/`. They also cite `modeling-brief.md`, `brief-coverage.md` and `bug-report.md`, which are not kept.

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_round1.out`): no error, 45,060,388 distinct states, depth 68 (8 minutes on
9 workers).

The hunts and the fixtures:

```sh
python3 -I hunt.py --jobs 4 MC_hunt_s1_before_final   # outputs in ../out/hunt/
python3 -I hunt.py --questions
python3 -I hunt.py --live
python3 -I trace-fixtures/check.py                     # 32 of 32 as expected
```
