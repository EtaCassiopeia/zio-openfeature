# Generated model of the deferred and file-backed providers

No model in `formal/` covers `DeferredProvider`, `HoconProvider` or `DelegateEventChannel`, so run `zof-extras-1`
(#1085) wrote a fresh one; this was not a bring-your-own-model run. It is kept as the input for #1085's decision, class
by class, on a hand-written model. A PR that writes one deletes what it replaces here.

- `base.tla`, `base.cfg`: the three classes, one behaviour about one of them (`component`), with `State.tla` and the
  modules `Deferred.tla` (with the SDK's init path and the delegate), `Hocon.tla` (with Typesafe Config's cache) and
  `Channel.tla`.
- `MC.tla`, `MC.cfg`: the model-checking wrapper and its regression config.
- `MC_hunt_*.cfg`: one hunt each and their `_c<n>` continuations; the head of each says what it leaves out.
- `extra/`: side checks made during validation (a lock around `reload()`, premise and raised-bound liveness checks).
  To run one, copy it and `extra/MCX.tla` next to `MC.tla`.
- `Trace.tla`, `Trace.cfg`: trace validation of the harness's runs (`../harness`).
- `changelog.md`: the validation and hunting rounds. `instrumentation-spec.md`: the map from model actions to probe
  points. `brief-coverage.md`: what the suite covers of the guidance, and its Section 5, the run's input to the
  decision per class. Its MC-n and D-n are rows of the run's modeling brief: the brief's MC-9 to MC-13 are findings
  MC-8 to MC-12, and its MC-8 is part of finding MC-7.

The changelog, `brief-coverage.md` and config comments cite the run's TLC outputs as `output/<name>.out`; they are kept
as `../findings/tlc/<name>.out`, and `output/extra/` as `extra/` here (configs) and `../findings/tlc/extra/` (outputs).
They also cite `modeling-brief.md` and `bug-report.md`, which are not kept. `instrumentation-spec.md`'s counts of
rejected altered traces (53 traces) are older than the changelog's (71 traces).

Checking from this directory, with `TLA_JARS` holding `tla2tools.jar` and `CommunityModules-deps.jar`:

```sh
java -XX:+UseParallelGC \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

Expected, as in the run (`../findings/tlc/MC_run2.out`): no error, 1,038,968 distinct states, depth 29 (under a minute
on 8 workers).

A hunt runs the same way with its cfg (`base.cfg` with `base.tla`); the `_live` ones also need `-deadlock`, which
switches the deadlock check off.
