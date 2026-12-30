# Generated extension of the circuit breaker model

This is not a second circuit breaker model. `formal/circuitbreaker` is the model. This directory holds what Specular
generated beside it in run `zof-circuitbreaker-1` (#1084), kept only as the input for porting its steps and invariants
into `formal/circuitbreaker` (a porting issue under #1078). The port's PR deletes this directory. After that, a Specular
rerun starts from `--byom formal/circuitbreaker`.

Generated files only. The supplied files the run copied were byte-identical to `formal/circuitbreaker` and are read from
there.

- `base.tla`, `base.cfg`: the breaker inside `CircuitBreakerProvider`, with durations, the evaluation timeout, the state
  poll, the provider's events, the wrapper's own events, `initialize()` and `shutdown()`.
- `RefinesCircuitBreaker.tla` and its three configs: the breaker's steps in `base.tla` are steps of `CircuitBreaker.tla`
  (safety only, stale policy `Open` only).
- `MC.tla`, `MC.cfg`: the model-checking wrapper and its regression config.
- `MC_hunt_*.cfg`: one hunt each, with their `_c1` continuations and `_live` liveness configs.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`).
- `trace-fixtures/`: the runs `Trace.tla` was tested with (`accept-*` have to match, `reject-*` are altered and have to
  fail), and in `recorder/` what made them.
- `basecheck.py`: runs the configs, witnesses, mutants, candidate fixes and fixtures and requires each one's verdict.
- `changelog.md`: the validation and hunting rounds. `instrumentation-spec.md`: the map from model actions to probe
  points.

The changelog cites the run's TLC outputs as `output/<name>.out`; `../findings/README.md` says which are kept. It also
cites `modeling-brief.md` and `brief-coverage.md`, which are not kept.

`base.tla` takes its outcome and signal rules from `CircuitBreaker.tla`, so every check from this directory needs
`formal/circuitbreaker` as `TLA-Library`. `TLA_JARS` holds `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../circuitbreaker \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_run2.out`): no error, 2,260,884 distinct states, depth 82. The count can
differ by a few hundred between runs with several workers.

Everything at once:

```sh
python3 basecheck.py "$TLA_JARS/tla2tools.jar"
```
