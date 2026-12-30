# Specular runs

Output kept from the [Specular](https://github.com/specular-org/Specular) runs under #1078. Each run starts from a
guidance file and, except for `evaluation`, `multiprovider`, `extras` and `optimizely`, which had none, a checked model
in `formal/<model>/`. It extends that model or writes a fresh one, records traces from the code, hunts for violations
and confirms each finding against the library.

`formal/<model>/` stays the single source of truth for each model. Nothing here is a second model, nothing here runs
in CI, and there is no `code-paths` file, so `check_paths.py` and `model_or_reason.py` ignore this directory.

## Layout

```
guidance/<model>.md          the guidance file a run used
<model>/findings/            the run's reports, TLC outputs and the finding -> issue table
<model>/harness/             the trace harness: scripts, coverage model, scenario specs (src/)
<model>/spec/                the generated model extension (temporary, see below)
<model>/out/                 written by harness/run.sh; git-ignored
```

Permanent: `guidance/`, `<model>/findings/`, the harness scripts, and the instructions below.

Temporary, until the run is ported into `formal/<model>` (`acquire`, `lane`, `caching` and `circuitbreaker`: a porting
issue under #1078; `extras` and `optimizely`: until #1275 and #1300 decide whether to write a model at all).
`lifecycle` (#1103) and `registry` (#1113) are ported, so their `spec/` and `harness/src/` are gone and their scenarios
are `LifecycleBranchesSpec` in testkit and `RegistryBranchesSpec` in core. Their harness scripts need both, so rerun
them from a checkout of `eefde76b` (`lifecycle`) or `4e204652` (`registry`).
`evaluation` (#1179) and `multiprovider` (#1200) are ported too: `formal/evaluation` and `formal/multiprovider` were
written by hand and record traces of their own, so their runs' `spec/` and `harness/src/` are gone. The scenarios are
`EvaluationBranchesSpec` and `EvaluationInterruptionSpec` in testkit, and the chain specs in core,
`MultiProviderBranchesSpec` among them. The harness scripts need both, so rerun them from a checkout of `bc75ce17`
(`evaluation`, whose run predates the fixes of #1156-#1169) or `c19dbcab` (`multiprovider`), the code each run read.

- `<model>/spec/` is the extension Specular generated on top of `formal/<model>`. It is held only as the input for the
  port, and the port's PR deletes it. After that, a rerun uses `--byom formal/<model>`. It holds generated files only;
  the supplied modules it extends are read from `formal/<model>/`, except the supplied modules a run widened in its own
  copies, which are kept. `extras/spec/` and `optimizely/spec/` are the exceptions: whole fresh models that read
  nothing from `formal/`.
- `<model>/harness/src/` holds the scenario specs the harness records. Their long-term home is `testkit`, as recorded
  suites of `formal/<model>`; the copies here are not compiled by the build, and `apply.sh` copies them in for a run.

| Model | Run | Findings |
|-------|-----|----------|
| `lifecycle` | `zof-lifecycle-1` (#1079), source `a566340` | [7 reproduced](lifecycle/findings/README.md), #1096-#1102 |
| `registry` | `zof-registry-1` (#1080), source `cc27e9c` | [6 reproduced](registry/findings/README.md), #1088, #1096, #1099, #1106-#1111 |
| `acquire` | `zof-acquire-1` (#1081), source `15b2e35` | [7 reproduced](acquire/findings/README.md), #1124-#1130 |
| `lane` | `zof-lane-1` (#1081), source `ed72250` | [10 reproduced](lane/findings/README.md), #1134-#1142 |
| `evaluation` | `zof-evaluation-1` (#1082), source `91bf199` | [14 reproduced](evaluation/findings/README.md), #1156-#1169 |
| `multiprovider` | `zof-multiprovider-1` (#1083), source `eefde76` | [19 reproduced](multiprovider/findings/README.md), #1184-#1187, #1189-#1195 |
| `caching` | `zof-caching-1` (#1084), source `85046bc` | [10 reproduced](caching/findings/README.md), #1212-#1218 |
| `circuitbreaker` | `zof-circuitbreaker-1` (#1084), source `85046bc` | [9 reproduced](circuitbreaker/findings/README.md), #1215, #1221, #1229, #1233-#1236 |
| `extras` | `zof-extras-1` (#1085), source `f562119` | [17 reproduced](extras/findings/README.md), #1257-#1265 and #1274 |
| `optimizely` | `zof-optimizely-1` (#1086), source `f562119` | [29 reproduced](optimizely/findings/README.md), #1281-#1299 |

## Running Specular

Install (Python 3 with `uv`, and a JDK; Specular's README lists the adapters `--agent` accepts):

```sh
git clone https://github.com/specular-org/Specular.git && cd Specular
uv tool install -e .    # the `specular` command
specular setup          # skills, MCP tools, bundled tools; TLC jars land in Specular/lib
```

Run against a separate clean clone of this repository, not a working checkout: the run reads the source, edits a
snapshot of it, and keeps the path of the `--byom` input until it finishes.

Bring your own model (how `zof-lifecycle-1` ran):

```sh
specular run --agent=<adapter> --max-parallel=2 --tlc-memory-limit=12G \
  --byom=/abs/path/clone/formal/lifecycle \
  --guidance=/abs/path/clone/formal/specular/guidance/lifecycle.md \
  --artifact=/abs/path/clone \
  "zio-openfeature|EtaCassiopeia/zio-openfeature|Scala|OpenFeature specification"
```

Fresh model, for code no model covers: the same command without `--byom`, with a guidance file that names the scope
(see `guidance/` for the shape). Output goes to `Specular/runs/<run-id>/zio-openfeature/.specular-output/`; resume an
interrupted run with `--run-id=<run-id>`.

Keeping a run: copy into `formal/specular/<model>/` the same files `lifecycle/` holds, from `.specular-output/`:

- `spec/`: generated modules and configs only (diff against `formal/<model>/`; leave out unchanged copies of supplied
  files), the hunts' continuation and premise configs from `spec/output/cont/` into `spec/cont/`, `changelog.md`,
  `instrumentation-spec.md`.
- `harness/`: the scripts, `coverage/`, `INSTRUMENTATION.md`, `trace-coverage.md`, `src/`.
- `findings/`: `summary.md`, `bug-severity.md`, `byom-modification-report.md`, `spec/finding-confirmation/*.md` into
  `confirmation/` (trimmed to the report), `spec/output/*.out` into `tlc/`, and a `README.md` mapping finding ids to
  issues.

Leave out traces, logs, confirmation worktrees and build output. Make the scripts relative to the repository root, and
remove local paths and run-process metadata from the reports.

## Rerunning a harness against the current code

From the repository root, with JDK 21, sbt and python3, and `TLA_JARS` naming the directory that holds
`tla2tools.jar` and `CommunityModules-deps.jar` (e.g. `Specular/lib`):

```sh
export TLA_JARS=/path/to/Specular/lib
bash formal/specular/lane/harness/apply.sh   # copy harness/src/ into the test sources
bash formal/specular/lane/harness/run.sh
bash formal/specular/lane/harness/clean.sh   # remove the copies; the worktree is clean again
```

`run.sh` calls `apply.sh` itself, records the suites with `ZOF_TRACE=1`, converts each run to labels, validates every
labels file with `spec/Trace.tla`, and writes everything to `lane/out/` (`traces/raw/`, `traces/`, `validation/`,
`trace-coverage.md`). `validation/` has one verdict per trace. `ZOF_SOURCE` points the scripts at another source tree.
Each `run.sh` lists its modes and environment at the top.

## Model-checking a kept model

TLC needs the supplied modules from `formal/<model>`; pass that directory as `TLA-Library`. From
`formal/specular/acquire/spec`:

```sh
java -XX:+UseParallelGC -DTLA-Library=../../../acquire \
  -cp "$TLA_JARS/tla2tools.jar:$TLA_JARS/CommunityModules-deps.jar" \
  tlc2.TLC -workers auto -metadir "$(mktemp -d)" -noGenerateSpecTE -config MC.cfg MC.tla
```

`MC.cfg` reproduces the run's result: no error, 608 distinct states. `acquire/spec/README.md` lists the hunt configs.
