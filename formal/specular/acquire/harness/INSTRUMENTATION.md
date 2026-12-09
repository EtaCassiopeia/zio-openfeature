# Instrumentation and harness: provider acquisition (`spec/base.tla`, `spec/Trace.tla`)

This guide is for whoever has to adjust the recording when trace validation shows a capture or field problem. What
each point means, and how points become labels, is in `spec/instrumentation-spec.md`. Coverage is in
`harness/trace-coverage.md`.

## How a run becomes a checked trace

1. **Record.** A scenario runs with `ZOF_TRACE=1`. `testkit/TraceProbe.scala` writes one JSON line per probe point
   reached, `{"seq", "point", "arg", ...identity fields}`, into `$ZOF_TRACE_DIR/acquire/<scenario>-<id8>.ndjson`.
2. **Collect.** `harness/collect.py` copies runs into `out/traces/<scenario>-<id8>.ndjson`, unchanged, keeping at most 3
   per scenario and label sequence. These are the raw runs.
3. **Label.** `spec/trace_labels_ext.py` turns a run into action labels. It wraps the supplied
   `formal/acquire/trace_labels.py` (imported unchanged; never edit it from here). Its rules are in its docstring and
   `instrumentation-spec.md` §3. `harness/export_labels.py` writes the labels to
   `out/traces/labels/<scenario>-<id8>.ndjson`.
4. **Check.** `Trace.tla` reads labels, not raw lines. A run is accepted when some behaviour of `base.tla` takes every
   label in order and ends as the run observed. There are two equivalent ways to ask; `harness/check_trace_tool.py`
   checks that they agree on every file.
   - **Trace-validation tools** (Phase 3's usual entry point): `spec/TraceCheck.tla` with `spec/TraceCheck.cfg`, on
     the label files.
     ```
     run_trace_validation(spec_file="TraceCheck.tla", config_file="TraceCheck.cfg",
                          trace_file="../out/traces/labels/<run>.ndjson", work_dir="<abs>/formal/specular/acquire/spec")
     run_trace_validation_parallel(..., trace_files=[every ../out/traces/labels/*.ndjson])   # 61/61 pass today
     ```
     - Accepted: `status: success`.
     - Rejected: `status: error`. `raw_output` holds `<<"no behaviour of base.tla takes label", k, [the label]>>`,
       then `Postcondition TraceAccepted ... is false`. Label k, counted from 1, is the first label no behaviour takes;
       the state just before it has `i = k - 1`.
     - One config serves every run: the constants `Owning`, `UserShuts` and `MaxAttempts` are read from the first
       label.
     - Do not add `PROPERTIES TraceMatched` to `TraceCheck.cfg`. Without fairness it fails on every run, and
       `TraceAccepted` already fails unless the whole trace is taken. `TraceCheck.tla`'s header says why the
       postcondition is used instead of the property.
     - Do not give the tools `out/traces/*.ndjson`: those are raw probe lines.
   - **Supplied protocol**: `python3 -B spec/trace_selftest.py <tla2tools.jar> <CommunityModules-deps.jar> <dir or
     files>`, on the raw runs. It writes a config per run and accepts a run when `TraceNotDone` is violated.
     `--selftest` checks the supplied fixtures (12 accepted, 25 rejected); `--labels` checks `spec/label-smoke/` (8/8).
     The drivers write that config themselves; they do not read `spec/Trace.cfg`.
   - **Property form**: `spec/Trace.tla` with `spec/Trace.cfg`, on the label files, with the same tools and the same
     arguments as `TraceCheck`. It checks `PROPERTIES TraceMatched` under `TraceFairSpec` (weak fairness on
     `TraceStep`), so every behaviour that follows the labels must take all of them. Accepted: `status: success`.
     Rejected: `status: error`, with "Temporal property TraceMatched was violated" and the behaviour that stops short.
     `check_trace_tool.py --property` compares it with the other two forms.

Jars: `tla2tools.jar` and `CommunityModules-deps.jar`, in the directory `TLA_JARS` names (e.g. `Specular/lib`).
TLC reads the supplied `Acquire.tla` from `formal/acquire`; `spec/trace_selftest.py` copies it beside this run's
modules for each check.

## Where the points are

Main code is not changed: every point already exists in `LifecycleProbe`
(`core/src/main/scala/zio/openfeature/internal/LifecycleProbe.scala`, the `Point` cases from line 31). `TraceProbe`
records every point the code reaches, whether or not the converter reads it. Lines below are at `15b2e35`, and stay
the same after `apply.sh`, which changes test code only.

| Point | File:line | Recorded |
|:--|:--|:--|
| `AcquireAttemptStart` | `internal/FeatureFlagsFactories.scala:598` | after `Scope.make`; `attempt` = the Scope's identity hash |
| `AcquireLateArrival` | `FeatureFlagsFactories.scala:611, 640, 656` | after an abandoned attempt's constructor or verify returned |
| `AcquireVerifyFailed` | `FeatureFlagsFactories.scala:619` | **before** the rejection's release |
| `AcquireRejected` | `FeatureFlagsFactories.scala:620` | after that release |
| `AcquireFailed` | `FeatureFlagsFactories.scala:633` | after the failed attempt's Scope closed |
| `AcquireAbandoned` | `FeatureFlagsFactories.scala:655, 660` | `arg` = `interrupted` when the release interrupted the attempt |
| `AcquireAccepted` | `FeatureFlagsFactories.scala:664` | after `owned` and `candidate` are set |
| `AcquireDiscarded` | `FeatureFlagsFactories.scala:683` | after the discard (`ensuring`) |
| `AcquireComposed` | `FeatureFlagsFactories.scala:713` | carries the stack's identity |
| `AcquireStackInit` | `FeatureFlagsFactories.scala:722` (false), `723` (true) | after `boundedInitialize` |
| `AcquireSwitched` | `FeatureFlagsFactories.scala:729` | `arg` = `ok` when the switch was installed |
| `AcquireReleaseOwned` | `FeatureFlagsFactories.scala:809` | after #1; carries what it held |
| `AcquireReleaseInterrupted` | `FeatureFlagsFactories.scala:836` | #4, once the interrupted fiber has ended |
| `RetireSiblings`, `ScopeClose` | `FeatureFlagsFactories.scala:75, 78` | #3: `ScopeClose` after `markClosed`, **before** the API's shutdown |
| `BuildBind` | `FeatureFlagsFactories.scala:296, 488` | the slot a build binds; the converter declines two layers on one slot |
| `SwapStart`, `SwapBind` | `FeatureFlagsLive.scala:790, 813` | a user `setProvider`, under `swapLock` |
| `SwapRollback`, `RollbackBind` | `FeatureFlagsLive.scala:313, 865` / `346` | the converter declines such runs (gap G3) |
| `RetireSiblings`, `ShutdownStart`, `ShutdownDone` | `FeatureFlagsLive.scala:1120, 1138, 1159` | `ff.shutdown()` |
| `ProviderShutDown` | `internal/ManagedProvider.scala:245` | **before** the delegate's `shutdown()`; `caller` = the thread |
| `ShutdownReturned` | `internal/ManagedProvider.scala:249` | when that call returns; this is the step |

Test side, after `harness/apply.sh`. Paths are under `core/src/test/scala/zio/openfeature/`; edit the copies in
`harness/src/` (see the last section).

| Line or field | Where |
|:--|:--|
| every point's line | `testkit/TraceProbe.scala:27` (`at`). `step` (`:30`) records under a permit, so a step's line comes in the order its effect happened. Identity fields: `identityFields` (`:186`); `arg`: `argument` (`:214`) |
| `instance` on another instance's lines | `TraceProbe.forInstance` (`:36`), via `AcquireRecording.Run.forInstance` (`AcquireRecording.scala:39`). Used for the API's owner (`owner`, `AcquireBoundarySpec.scala:245`) and a second layer (`b`, `:638`) |
| `Begin` (`owning`, `userShuts`) | `TraceProbe.beginAcquire` (`:85`), written by `Run.fromAcquireAsync` (`AcquireRecording.scala:21`) |
| `End` | `TraceProbe.endAcquire` (`:95`), from `Run.end` (`AcquireRecording.scala:57`). `shuts` and `stack` come from the providers' counters. `closed` and `shutAfterClose` come from the trail: `resource.closed`, then a later `<name>.shutdown`. `fbShuts`, `fbClosed` and `fbShutAfterClose` come from the fresh fallback's counter and its `fresh.closed` / `fresh.shutdown` entries |
| `FreshFallbackClosed` | the fresh fallback's Scope finalizer, `AcquireBoundarySpec.scala:136` (`Fallbacks`), via `Run.environment` (`AcquireRecording.scala:50`) |
| `OwnerTornDown` | `AcquireBoundarySpec.scala:250` (`ownerTearsDown`), once the owner's `shutdown()` has returned |
| `<name>.shutdown` on the trail | `Tracked.shutdown` (`AcquireBoundarySpec.scala:64`), written when `shutdown()` **returns**, the moment the model takes a shutdown |
| `resource.closed` | `withResource` (`:215`), or `withHeldResource` (`:222`), whose close waits on a promise |
| the file | `AcquireRecording.recorded` (`:88`) writes `<name>-<id8>.ndjson` through `TraceProbe.write` (`testkit/TraceProbe.scala:120`) |

## Holds and timing

- **Holds.** `run.fromAcquireAsync(acquire, fallback, config, acquireConfig, hold)` composes a test probe after the
  trace (`TraceProbe.alongside`, `testkit/TraceProbe.scala:155`): the line is written first, then the hold runs. A hold
  at point X therefore stops the fiber just after X. Build a hold with `holding { case Point.X => ... }`
  (`AcquireBoundarySpec.scala:156`). Use `Hold.here` / `awaitReached` / `release` (`:144`) to park a fiber until the
  test lets it go. `StackShutdown` (`:164`) completes a promise when the switch's shutdown of the stack returns.
- **Test clock.** `TestClock.adjust` waits until every fiber of the test is suspended or done. A fiber blocked inside a
  provider call (a `shutdown()` waiting on a latch) counts as running and stalls `adjust`. So the clock-driven S2
  scenarios hold the rejected attempt's release on a ZIO promise (`withHeldResource`), not in a blocking call.
  `awaitSleep` (`:192`) waits until the attempt's timeout is scheduled before adjusting.
- **No test sleeps** in `AcquireBoundarySpec`. The one real wait is inside the SDK. In `api-wait-elapses`,
  `api.shutdown()` gives up on the blocked stack after `awaitTermination(3 s)`, which is the behaviour under test. The
  supplied `AcquireOwnershipSpec` runs on the live clock, with 50 ms timeouts and a few 100 ms sleeps; it is reused as
  supplied.
- **Shared API.** The shared-API scenarios use the process-global `OpenFeatureAPI`, each on a domain of its own, so
  `AcquireBoundarySpec` runs in its own `testOnly` (its own JVM) and `@@ sequential`.
- **Order.** Readers sort lines by `seq`, an `AtomicLong` taken at record time; `End` comes last. There are no
  timestamps.

## Changing the recording

Main code gets no new instrumentation; that is a task constraint. Everything below is test code, the converter, or
the spec.

- **A field on a point's line**: add a case to `TraceProbe.identityFields` or `argument`. To use the field, read it in
  `spec/trace_labels_ext.py`.
- **A field at `End`**: add an `Option` parameter to `TraceProbe.endAcquire` and `AcquireRecording.Run.end`, written
  only when defined, as `fbShuts` is. That keeps the supplied fixtures and older runs valid. Pass it on in
  `trace_labels_ext.py`'s `End`, and compare it in `Trace.tla`'s `Ended` with `ObservedField` / `ObservedFieldFlag`. An
  absent field is not checked, and `-1` means not observed.
- **A field on a label**: set it in `trace_labels_ext.py` and compare it in `Trace.tla`'s `Post`, guarded by `Has(f)`
  (as `stack` and `retired` are). Add it to `NEW_FIELDS` so `harness/check_converter.py` still compares the rest.
- **A new event**:
  - A point `LifecycleProbe` already has is recorded already. Add the converter rule, and add the point to
    `EXTENSION_POINTS` if its presence must route the run through the extension.
  - A test-side step: call `run.environment("<Name>")` once the step has happened (`Fallbacks`, `ownerTearsDown`).
  - A new label is a new action: add it to `TraceStep` and `Post` in `Trace.tla`, to `NEW_LABELS`, and to `ACTIONS`
    in `harness/coverage.py`.
- **Moving a capture point.** Main-code points stay where they are. Three are recorded before their step:
  `AcquireVerifyFailed`, `ScopeClose`, and `ProviderShutDown`, whose step is the matching `ShutdownReturned`. Which
  point a label sits on is the converter's choice, and that is where to move it: `UserShutdown` sits at `ShutdownDone`,
  `OwnerTearsDown` at `OwnerTornDown`, `ApiShutdownElapsed` at `ScopeClose`, and `SdkShutDownRuns` at
  `ShutdownReturned`. Test-side lines move with their call: `run.environment`, or the trail entry in `Tracked.shutdown`,
  which is written on return.
- **A new scenario**: add a test to `AcquireBoundarySpec` that builds the instance through the factories and wraps the
  body in `recorded("<scenario>")`. End it with `run.end(...)` or `endStacked`. Drive it with latches, holds or
  `TestClock`. If its trigger path is a Scenario or ledger row, add a predicate to `PATHS` in `harness/coverage.py`.

## Rebuild, re-run, re-check

All commands run from the repository root, with `TLA_JARS` set; `H` is `formal/specular/acquire/harness`. Everything
they write goes to `formal/specular/acquire/out/` (git-ignored).

| Command | What it does |
|:--|:--|
| `bash $H/run.sh` | Runs every step and exits non-zero if any fails: apply; record with sbt (`AcquireOwnershipSpec` and `AcquireNoNotReadyWindowSpec` with the recording command in `formal/acquire/README.md`, then `AcquireBoundarySpec` alone); collect into `out/traces/`; check fixtures, label smoke and `out/traces/`; `check_converter.py`; `export_labels.py`; `check_trace_tool.py`; `coverage.py` (writes `out/coverage.json`); `negative_controls.py`. Tests run on JDK 21 (`JAVA_HOME`). Other settings: `ZOF_SOURCE`, `TLA_JARS`, `SBT_TIMEOUT`, `RAW_DIR` |
| `bash $H/run.sh check` | The same checks on the current `out/traces/`, without building. About a minute. Run it after changing `Trace.tla`, `base.tla` or the converter. If the counts change, update `harness/trace-coverage.md` |
| `bash $H/apply.sh` / `bash $H/clean.sh` | Copy `harness/src/**` into the source tree, or restore the tree from git. Edit the copies in `harness/src/`: `clean.sh` discards edits made in the source tree |
| `python3 -B $H/check_trace_tool.py <jars> [--property]` | `TraceCheck` against the supplied protocol, on `out/traces/labels/`, the supplied fixtures and the label smoke files (114/114 today). `--property` also reports the usual fairness form |
| `python3 -B $H/negative_controls.py <jars>` | 18 one-field mutations of accepted runs, each of which must be rejected |

One scenario by hand:

    bash $H/apply.sh
    ZOF_TRACE=1 ZOF_TRACE_DIR="$PWD/formal/specular/acquire/out/one" sbt -batch "core/testOnly zio.openfeature.AcquireBoundarySpec -- -t \"compose throws\""
    python3 -B formal/specular/acquire/spec/trace_selftest.py <jars> formal/specular/acquire/out/one/acquire

The run recorded on JDK 21.0.5. Run `bash $H/clean.sh` after recording, so the source tree stays as checked out.
