# Development

## Where things live

| Directory | What it holds |
|:----------|:--------------|
| `core` | The `FeatureFlags` service, context, hooks, transactions, events |
| `extras` | HOCON and environment-variable providers; caching, circuit-breaker and deferred wrappers |
| `ofrep`, `optimizely` | The OFREP and Optimizely providers |
| `schema` | `SchemaFlagType`, a `FlagType` derived from a zio-schema `Schema` |
| `testkit` | `TestFeatureProvider` and the test helpers |
| `conformance`, `conformance-zio-bdd` | The OpenFeature spec's gherkin suite, run with Cucumber and with zio-bdd; `conformance-zio-bdd` also runs the provider TCK |
| `provider-fault-tests` | Real providers under network faults (local only; see [Extra checks](#extra-checks)) |
| `simulation` | Not published. The whole-system simulation: random provider stacks under random commands (see [Extra checks](#extra-checks)) |
| `examples/docs`, `examples/testkit-app`, `examples/ofrep-init-timeout` | Not published. `docs` holds every code sample on this site, with tests that run them; the others are reference apps |

[Under the hood](architecture.md) has the module dependency diagram.

## Build and test

```sh
sbt compile                 # all published modules, Scala 3
sbt +test                   # Scala 2.13 and 3
sbt scalafmtAll             # format
sbt conformance/test        # the spec's gherkin suite, via Cucumber
sbt conformanceZioBdd/test  # the same suite via zio-bdd, and the provider TCK (JDK 22+)
sbt examplesDocs/test examplesTestkitApp/test   # compile and run the examples
```

Library sources shared by both Scala versions live in `src/main/scala` and `src/test/scala`, and compile on 2.13 and 3,
so they use braces. Version-specific code goes in `scala-2/` and `scala-3/` next to them. The docs snippets and the
fault tests are Scala 3 only, so their sources sit in `scala-3/`.

The version comes from git: a commit with a `v*` tag is that release, any other commit is the next version with a
`-SNAPSHOT` suffix. See [RELEASING.md](https://github.com/EtaCassiopeia/zio-openfeature/blob/main/RELEASING.md), which
also covers the binary-compatibility baselines.

## What CI runs

| Job | Run it locally |
|:----|:---------------|
| format | `sbt scalafmtCheckAll scalafmtSbtCheck providerFaultTests/scalafmtCheckAll fuzz/scalafmtCheckAll simulation/scalafmtCheckAll` (`providerFaultTests`, `fuzz` and `simulation` are not aggregated, so format them explicitly) |
| build and test, JDK 17, 21 and 25, Scala 2.13 and 3 | `sbt +test` |
| binary compatibility | `sbt +mimaReportBinaryIssues tastyMiMaReportIssues`, then `.github/scripts/check-mima-filters.sh` |
| published POMs | `sbt +checkPublishedPins +optimizely/checkOptimizelyJsonParser` |
| examples, the fault-test and fuzz sources, and the simulation | `sbt examplesOfrepInitTimeout/compile examplesTestkitApp/test examplesDocs/test providerFaultTests/Test/compile fuzz/Test/compile simulation/test` |
| conformance | `sbt conformance/test conformanceZioBdd/test` |
| gherkin copies in sync (every push); upstream drift (weekly) | `.github/scripts/check-gherkin-drift.sh mirror`; `.github/scripts/check-gherkin-drift.sh upstream main` |
| provider TCK upstream drift (weekly) | `.github/scripts/check-provider-tck-drift.sh upstream main` |
| dependency check (weekly) | OWASP Dependency-Check over each module's resolved classpath |
| coverage (weekly, report only) | `sbt coverage test coverageReport coverageAggregate`, then `python3 scripts/coverage-summary.py .` for the per-module table |

The docs job compiles and tests the samples (`examplesDocs/test`), compiles `providerFaultTests/Test/compile`, checks the
animations are up to date, and runs `mkdocs build`.

### The provider TCK

`conformance-zio-bdd` also runs the OpenFeature provider conformance suite (TCK), vendored unchanged in
`src/test/resources/features/provider-tck/` with its canonical flag set; its README holds the pin. The TCK tests a
provider rather than this library, so it drives each provider through a plain OpenFeature client. In CI it runs against
`HoconProvider`, `EnvVarProvider`, and `CachingProvider`, `CircuitBreakerProvider` and `DeferredProvider` over
`HoconProvider`, one suite each in `zio.openfeature.conformance.bdd.tck`.

A provider declares what it supports by leaving the TCK's capability tags out of its suite's `excludeTags`; a scenario
under a withheld capability is reported as ignored, never as passed. `TckBackends` says why each one is withheld. What a
declared or mandatory scenario still fails is a reviewed `KnownFailure` in that provider's list, naming the flag, the
check, the outcome it gives instead and why. The assertion must then fail with exactly that outcome: a known failure
that starts passing, or fails some other way, fails the suite until its entry is updated. The
weekly `Provider TCK drift` workflow files an issue when upstream moves.

## The documentation site

The site is built with [MkDocs Material](https://squidfunk.github.io/mkdocs-material/) from `docs/` and published to
GitHub Pages from `main`. `strict: true` in `mkdocs.yml` makes a broken link or a missing snippet fail the build.

Code samples are not written in the pages. They live in `examples/docs/src/main/scala-3/snippets/` and
`examples/docs/src/test/scala-3/snippets/` (and, for the rift code, `provider-fault-tests/src/test/scala-3/snippets/`),
between `// --8<-- [start:name]` and `// --8<-- [end:name]` markers, and a page includes them with
`--8<-- "File.scala:name"`. So every sample compiles, and the tests run the ones that can run on their own.

```sh
pip install -r requirements-docs.txt
mkdocs serve                  # preview at http://127.0.0.1:8000
mkdocs build                  # fails on broken links and missing snippets
```

The animations are SVG files generated by the Python scripts in `scripts/visuals/`, one per animation, on top of the
small toolkit in `hud.py`. Edit the script, not the SVG, then regenerate; CI fails if a committed SVG is out of date:

```sh
python3 scripts/visuals/build.py              # all of them
python3 scripts/visuals/build.py evaluation   # one
```

## Extra checks

Mutation testing, the flake hunt, fuzzing and the provider fault tests never run on a pull request; the property tests
run a short version there.

**Flake hunt.** The nightly `Flake hunt` workflow runs the whole suite five times on two CPUs and compares the JUnit
reports with `scripts/flake-report.py`: a test that failed in one run and passed in another, one that failed in every
run, and a suite missing from a run (a crash or hang) are all reported in the job summary. A finding fails the run
unless `.github/flaky-tests.txt` lists it with its tracking issue; remove the entry when the issue is fixed.

**Fuzzing.** The `fuzz` module (not aggregated, compiled in CI) holds [Jazzer](https://github.com/CodeIntelligenceTesting/jazzer)
targets for the code that reads untrusted input: environment variable values, HOCON text, and OFREP responses served by
a local server. Each typed read must return an evaluation or throw an `OpenFeatureError`; anything else is a finding.
The weekly `Fuzzing` workflow runs each target for five minutes from the corpus in `fuzz/corpus/<target>/` and uploads
findings with a Java reproducer, plus new corpus entries to fold back in by hand. The command to run one locally is in
the comment on the module in the build.

**Mutation testing** makes small deliberate changes to `core` and `extras` (flipping a condition, swapping an
operator) and checks that a test fails for each. A full run takes hours, so the `Mutation testing` workflow runs weekly
(or by hand). Each module has a score floor (`core` 60%, `extras` 66%, set in the workflow); a run below it fails, and
its summary lists every surviving mutant by file, with the score again without string-literal mutants (mostly log
messages). Only a module's own tests count: a `testkit` test does not kill a `core` mutant, so a test that pins core
behaviour belongs in `core`. Raise a floor by hand when you kill survivors. Reports land in
`<module>/target/stryker4s-report/`; to try a few files, narrow `mutate` in `stryker4s.conf` locally.

```sh
sbt core/stryker
sbt extras/stryker
```

**Property tests** generate inputs and check an invariant over each: value and context round trips, hostile values,
cache keys, the circuit breaker, hook ordering, the status machine, and `LifecycleModelSpec`, which runs generated
sequences of lifecycle actions (swaps to providers that start, fail, hang, hang and then fail, start or shut down
slowly, some reusing the name of the provider they replace; events from the installed provider and from one already
replaced; shutdown; an interrupted swap; handing back a provider a timed-out swap replaced; and pairs of these run at
once) against a real `FeatureFlags` and checks every step against a model written from
[Lifecycle and events](lifecycle.md) and [Providers](providers.md#replace-the-provider-at-runtime). A pair must agree
with the model after one of the orders its two actions can take effect in, and when a case ends every provider it
created must have been shut down exactly once. Each such test carries the shared `PropertyBudget(n)` aspect: pull requests run
its base count with zio-test's fixed seed, and the nightly `Property tests` workflow runs every one at 10× with a fresh
seed, printed in the job summary. Replay a nightly failure with the same scale and seed, then check the shrunk case in
as an explicit example (seeds are not stable across zio-test versions; a simulation failure goes into the
[regression corpus](#extra-checks) instead):

```sh
ZOF_PBT_SCALE=10 ZOF_PBT_SEED=<seed> sbt "core/testOnly -- -tags property"
```

A new property test takes `@@ PropertyBudget(n)` from `zio.openfeature.testsupport` (compiled into every module's
tests), so the nightly run picks it up.

**Whole-system simulation.** The `simulation` module (Scala 3, not published, not aggregated) builds random provider
stacks (`CachingProvider`, `CircuitBreakerProvider`, `DeferredProvider` and multi-providers over scripted leaf
providers) and runs random command sequences against them: evaluations, swaps between stacks, flag and fault changes,
provider events and shutdown. `SequentialSimulationSpec` checks every answer, hook stage and shutdown against a pure
reference model. `ConcurrentSimulationSpec` races evaluation workers against a swapper and a mutator and checks
invariants (no defects, hook totals, no answer a leaf gave after a swap away from it began, every provider shut
down). It also records a history of evaluations, flag writes and swaps on one logical clock and checks each successful
value against it (`History.scala`): the answering leaf belonged to a stack installed during the evaluation, a live
read returned a value the leaf held during it, and a cache hit is no older than the last completed invalidation that
reached that cache synchronously. Coverage counts `history.checked` and `history.cachedFloored`. Some plans also shut
the instance down mid-run, during a swap or after the last one (`shutdownAfterSwap`), while the workers, swapper and
mutator carry on: the shutdown must wait for the swap in flight and leave the status `NotReady` for good, every later
swap must be refused without its provider being touched, and an evaluation that starts after the shutdown returned
must fail (`crun.shutdown.midRun`, `crun.shutdown.duringSwap`). A swap target's `initialize()` may also stall: the run times the swap out by firing its init deadline (`ScriptedInitDeadline`, so no wall-clock wait) and lets the stalled call go at a point the plan picks (`releases`: after a later swap, once every fiber has joined, or after the scope closed). A timed-out swap is not rolled back, the stack it replaced is not shut down before the stalled call settles, a later failing swap over a stack still initializing is not rolled back either, and no leaf runs two `initialize()` calls at once (`crun.swap.timedOut`, `crun.swap.failedOverInitializing`, `crun.release.*`). A swap may be followed by a swap back to an earlier stack, one made only of leaves, `Widen` and `Multi` (a cache or a breaker shuts down once per instance, a deferred provider cannot initialize again): to the current one it is a no-op that shuts nothing down; to another, accepted once the SDK's queued shutdown of it has run, it initializes each leaf once more and serves again (`crun.swapBack.*`). A leaf is then shut down once per install, never while its stack is current, and the history counts every interval a stack was installed in. A swap back may install a stack a timed-out swap left waiting on the SDK's queued shutdown, once that call has settled. Not while a timed-out swap is pending: a swap off a stack still initializing is the lifecycle model's. A rollback the SDK refuses before it binds leaves the failed stack installed and current, and the previous one is shut down once, so failing swaps go on after it. Leaves also fail slowly: an evaluation stalls just short of or just past the timeout that ends it, a swap target's
`initialize()` fails or stalls first, and a `shutdown()` throws; the sequential spec times stalls on the `TestClock`,
and checks that a swap whose stack fails to initialize is rolled back to the previous stack, which then serves again. It runs under a seeded schedule probe: at every `LifecycleProbe` and `EvaluationProbe` point a
`SchedulePerturber` passes, yields or sleeps briefly, decided from the plan's `scheduleSeed`, so rare interleavings
become common and the seed replays the schedule along with the plan (most failures recur, though not all, since the
SDK's threads run outside ZIO's scheduler). Its failure prints the schedule seed and the tail of the decision log, and
the coverage line counts every probe point (`probe.<point>`), showing `=0` for one never reached. A failure prints the command trace up to the
first divergence, and each run prints coverage counters, so a generator that stops reaching a path shows up.
`SharedApiSimulationSpec` runs two or three instances on one API under the same perturber: the first owns the API, one
may be built on another's provider (instances on one provider swap one at a time), and each has its own workers and
swaps while a closer shuts non-owners and maybe the owner down mid-run. Each instance's answers are checked against its own history (the writes, and its own
evaluations and swaps), with the close windows: no success once its own close, or the owner's, has returned. While the
API is open, no stack a slot holds is shut down, read from the API's slot rather than the test's view
(`RegisteredNotShutDown`), and no leaf is ever shut down twice (`SharedShutDownOnce`). The rest of the registry model's
invariants are checked on the same live state at every probe point and after every command (`RegistryInvariants`,
`formal/registry/README.md`, "Checked on live state"), with some instances on a provider the user bound to the API
first, and each shutdown attributed to the SDK or the library by the thread it ran on. The reach test requires every
swap outcome, both closes, a shared stack and a user-bound one (`rsim.*`). `RegistrySimulationSpec` drives one
`FeatureFlagRegistry` the same way: workers race `getClient` before each evaluation while builds fail and are retried,
with the same provider or with a replacement the run names, and a swapper swaps each client. It checks that every
`getClient(d)` that succeeds returns one instance, that a domain that got a client keeps its promise, each domain's
answers, the slot and shutdown checks above, that no leaf runs two `initialize()` calls at once, and that no client
serves once the registry closed (`reg.*`). One kind of domain stalls its first build past the init timeout: once the
replacement the run names serves, a build of the stalled leaf on another domain must be refused while its call still
runs (`reg.build.refused`). Each generated-case
test carries `PropertyBudget`, so pull requests run the base count and the nightly runs them at 10×. Replay with the
printed seed:

```sh
ZOF_PBT_SCALE=10 ZOF_PBT_SEED=<seed> sbt simulation/test
```

A seed does not survive a zio-test upgrade, so a failure is also kept as its plan. The failing test prints a
`corpus entry (...)` line holding the shrunk plan as one line of JSON, and CI uploads it as the `simulation-failures`
artifact: `<SpecName>.json` with why it failed in `<SpecName>.txt`, plus `<SpecName>-first.json` and `.txt`, the first
plan that failed, logged as soon as it fails. Shrinking is capped at 100 plans in the concurrent specs, and the first
plan and its reason are kept even if a timeout cuts shrinking short. Save the plan as
`simulation/src/test/resources/regressions/<sequential|concurrent|shared|registry>/<yyyy-mm-dd>-<what>.json`. Each spec replays its
directory before their generated cases, on every pull request, and the replay fails if the directory is empty. An entry
holds no zio-test seed, so it survives zio-test upgrades; a concurrent entry carries its `scheduleSeed`. A concurrent plan is not replayed exactly (the SDK's threads run
outside ZIO's scheduler), so when a concurrent failure reproduces as a sequential plan, keep the sequential one. See
`simulation/src/test/resources/regressions/README.md`.

**Deterministic interleavings.** Random timing finds lifecycle races slowly and cannot replay them, so
`LifecycleInterleavingSpec` (testkit) enumerates them instead. The lifecycle code calls a probe at named points of the
protocol (`internal/LifecycleProbe`: a swap starting, the SDK binding the new provider, a swap timing out or rolling
back, an SDK event reaching the bridge, a status write, the init watchdog, shutdown and the scope close). Production
instances get `LifecycleProbe.none`, a no-op, and the evaluation code never receives the probe.
The test holds each primary action (a swap that succeeds, fails or times out; a shutdown; a provider event) at each
point it reaches, runs a competing action while it is held, then lets it go, and checks the outcome against the same
model `LifecycleModelSpec` uses. A reach table lists the points each primary passes, so a probe that moves fails the
test rather than silently testing nothing. To hold a new point, add it to `LifecycleProbe.Point`, call `probe.at` there,
and add it to the reach table.

**Probe choreographies.** The interleaving grid holds one point at a time. A choreography holds several at once and lets
them go in an order it chooses, so a race that needs three steps in one order happens every time, on the SDK's own
threads as well as the library's fibers. It is a script (`Choreography` in testkit's tests): the points to hold, then
steps that `drive` the instance (start a swap, have a provider emit, let a hanging `initialize()` return), `await` a
point until it is parked, or `release` it. `ChoreographyReplaySpec.replay` runs a script on a fresh instance over
`FaultyProvider`s: `p0` installed, `p1` to `p3` whose `initialize()` hangs until driven. It reports a step whose point
was never parked within the bound, an end state other than the script's `expect`, a broken `invariant`, and an operation
that did not end once every hold was let go. [Where code runs off a fiber](design/lifecycle.md#where-code-runs-off-a-fiber)
maps which threads each point parks.

A race TLC finds becomes a script without editing one by hand: `formal/lifecycle/choreography.py` takes TLC's
counterexample to an invariant of a mutated model (`mutant`), or the shortest behaviour that reaches a state (`reach`),
and writes the behaviour to `formal/lifecycle/choreographies/` and the script to
`testkit/src/test/resources/choreographies/`. Its table of model actions to steps, and the actions it refuses, are in
`formal/lifecycle/README.md`, "Choreographies". To turn one into a regression, from the repository root:

```sh
cd formal/lifecycle
../fetch-tools.sh
python3 choreography.py reach tla2tools.jar CommunityModules-deps.jar 'swap = None /\ status = "Stale"' my-race
python3 -m unittest test_choreography
cd ../..
sbt "testkit/testOnly zio.openfeature.testkit.ChoreographyReplaySpec"
```

`fetch-tools.sh` downloads the TLA+ tools and community modules CI pins, checked against their SHA-256
(`formal/.gitignore` keeps them out of git). The replay spec then fails once, on purpose: "the code keeps to every
committed choreography" lists the committed scripts by name, so a new one is added to that list, which makes it a deliberate regression rather
than a stray file.

A reported race the model does not reach, or one quicker to state than to find in TLC, is written by hand in a testkit
spec and run through the same `replay`. `ChoreographyByHandSpec` is the worked example: the provider being replaced
emits `STALE` while the swap is held before it binds, and the swap must still end `Ready`.

```scala
--8<-- "ChoreographyByHandSpec.scala:by-hand"
```

Three things to know when writing one:

- A hold parks **every** reach of its point unless it names a `provider` or a `visit`. An unscoped `DeliverEvent` hold
  also parks the new provider's `READY`, which nothing then releases, and the swap never ends.
- `InitReturns` waits, within the bound, until the SDK has entered the provider's `initialize()` before letting it
  return: the SDK runs it on its own pool and no probe point marks the entry. A script that drives it before the swap
  has bound the provider (`await SdkBind`) waits for nothing, and the fixture's one-second init timeout fails the swap.
- The bounds run on ZIO's clock, so the spec needs `TestAspect.withLiveClock`. Under the `TestClock` a script waits
  forever.

```sh
sbt "testkit/testOnly zio.openfeature.testkit.ChoreographyByHandSpec"
```

**Why no deterministic runtime.** A simulator that owns every fiber and thread, with recorded decisions, exact replay
and shrinking, was considered and not pursued. The checks that find drift between the code and the model, trace
validation and model coverage, do not need one, and this repository already runs them. Taking over the Java SDK's four
thread pools would mean simulating a model of the SDK's threading instead of the SDK, and the lifecycle bugs live
in exactly that interaction. Every SDK upgrade would also need a guard. The recent concurrency bugs here were found
without exact replay. The hard part was reproducing a race once found, which forced-order choreographies address
without a new runtime. Revisit it when a bug reaches a release that only an exact interleaving replay could have
caught.

**Model checking.** `formal/` holds TLA+ models of the library's concurrent protocols. The `Formal model` workflow
checks them with TLC, on a pull request that touches `formal/`, the workflow, or the code a model maps (the paths are
listed in the workflow), and on `main`. Each model lists the code it describes in `formal/<model>/code-paths`. A pull
request that changes one of those files without changing that model says why, in a description line `formal/<model>:
unaffected because <reason>`, one per model (a file two models list needs both lines); the bare `formal: unaffected
because` still counts for the lifecycle. The `model-or-reason` job checks this, and that every listed file is in the
workflow's path filters.

| Model | What it checks | Configs and tools | README |
|:------|:---------------|:------------------|:-------|
| `formal/lifecycle` | The provider lifecycle: swaps, rollbacks, the event bridge, the providers a timed-out swap leaves behind, shutdown, with the Java SDK as its environment. The invariants include the final `NotReady`, `NotReady` throughout a swap, no second `initialize()` while one runs, and every provider shut down exactly once | `LifecyclePR.cfg` on a pull request, `Lifecycle.cfg` on `main` and by hand; on every run also `Liveness.cfg` (recovery under fairness), `Shutdowns.cfg` and `ShutdownsLiveness.cfg` (providers whose `shutdown()` throws or hangs), `Evaluation.cfg` (one evaluation against swaps) and the silent-death witness | `formal/lifecycle/README.md` |
| `formal/lifecycle`, proofs | The structural invariants of the same model, proved with TLAPS for any number of providers, swaps, events and evaluations | `LifecycleProofs.tla` | `formal/lifecycle/README.md` |
| `formal/lifecycle`, traces and replay | Trace validation: each run the lifecycle test suites record is a behaviour of the model. Replay: behaviours generated from the model are replayed against the lifecycle's pure step | `validate.py`, `generate.py`, `LifecycleReplaySpec` | `formal/lifecycle/README.md`, `formal/lifecycle/replay-map.md` |
| `formal/registry` | One API shared by several instances: a single owner tears it down, each registered provider is shut down exactly once, one client per domain | `Registry.cfg` | `formal/registry/README.md` |
| `formal/lane` | `OrderedEmitter`, the lane the wrappers re-emit events through: slot writes follow the order of receipt, no deadlock with the SDK's lock, no dropped emission; and `ManagedProvider`'s hold on it, so no event reaches a new registration before the SDK's init task reads it | `Lane.cfg`, `Witness.cfg` | `formal/lane/README.md` |
| `formal/acquire` | `fromAcquireAsync`'s hand-off of a provider from `acquire` to the switch against a layer release: every provider shut down once, before its resources close | `Acquire.cfg`, `AcquireShared.cfg`, `mutants.py` | [README](https://github.com/EtaCassiopeia/zio-openfeature/blob/main/formal/acquire/README.md) |
| `formal/evaluation` | The evaluation path: transactions, forked fibers, hook stages, the hooks and contexts an evaluation is given, and the timed provider call | `CachePR.cfg` on a pull request and `Cache.cfg` on `main`, `Kinds.cfg`, `Interrupts.cfg`, `Fibers.cfg`, `Stages.cfg`, `TimedCall.cfg`, `mutants.py`, trace validation of the runs the evaluation specs record | [README](https://github.com/EtaCassiopeia/zio-openfeature/blob/main/formal/evaluation/README.md) |
| `formal/caching` | `CachingProvider`: an invalidation holds against every order of call and finish, a failed or `DEFAULT` answer is not kept, one call runs per key, a caller is not handed another call's failure | `Caching.cfg`, `Sharing.cfg` | `formal/caching/README.md` |
| `formal/circuitbreaker` | The circuit breaker's lock-free state machine: at most one half-open probe, stale outcomes ignored, a dead probe's slot freed | `CircuitBreaker.cfg`, `Signals.cfg`, `Liveness.cfg` | `formal/circuitbreaker/README.md` |
| `formal/multiprovider` | One multi-provider chain: overlapping `initialize()` and `shutdown()`, its members' calls and status events, over repeated cycles. No member's `shutdown()` overlaps another call of it, none starts after a shutdown, and nothing of a cycle reaches the owner after it | `Calls.cfg`, `Faults.cfg`, `Cycles.cfg`, `Shutdowns.cfg`, `OwnerWaits.cfg`, `Events.cfg`, `EventOrder.cfg`, `Hangs.cfg` (liveness), `mutants.py` | [README](https://github.com/EtaCassiopeia/zio-openfeature/blob/main/formal/multiprovider/README.md) |

The lifecycle, registry, lane, acquire, evaluation, caching, breaker and multi-provider models also have a `mutants.py` that
puts each fixed bug back into the model and checks that a property catches it. The registry, lane, acquire, evaluation,
caching, breaker and multi-provider mutants run on every pull request; the lifecycle mutants run on `main` and by hand.

A pull request checks smaller bounds for the lifecycle model than `main` does. `LifecyclePR.cfg` allows one provider
event and `Lifecycle.cfg` two, and the full bounds outgrew a pull request's wait: the pull request check takes about 14
minutes in CI (limit 30 minutes), the full one two hours or more on `main` (limit 240 minutes). A break only the
full bounds can find shows up in `main`'s run, so read it after a merge that touches the model. The other lifecycle
configs and the registry, lane, caching, breaker and multi-provider models are small enough to run in full on every pull
request. The small lifecycle checks take about 25 minutes in all, `Lane.cfg` about 50, and the registry model under a
second.

Every check uses TLC 1.8, and trace validation and the replay also need the community modules, whose `Json` reads the
traces. CI takes the TLA+ tools from a `tooling/tla2tools-*` prerelease of this repository, and TLAPS from a
`tooling/tlapm-*` one; the workflow's `TLA_TOOLS_RELEASE` and `TLAPM_RELEASE` name them, and `formal/fetch-tools.sh`
downloads the same tools. A `tooling/*` tag goes on a parentless anchor commit, never on a commit of
`main`; see [RELEASING.md](https://github.com/EtaCassiopeia/zio-openfeature/blob/main/RELEASING.md#tags). On a pull
request the traces job checks the checker's fixtures and replays 2000 generated behaviours from a fixed seed, and the
recorded-traces job validates the runs the lifecycle suites record, as on `main`, nightly and by hand; nightly the traces
job replays 20000 behaviours from a rotating seed.

**Model coverage.** A trace check that accepts every run proves little if the runs never take some of the model's
actions. So the recorded runs are also checked for what they cover: every action of the lifecycle model
(`validate.py --actions`) and of the registry model (`--reached`), every action under `Fix` of the acquire model, every
action of both evaluation models and every action of the multi-provider model but two that no record tells apart
(`--coverage`) must be taken by some accepted run. The shared parts are in `formal/tracecheck.py`; what fails, what is
only reported and the lists of exceptions are in each model's README (`formal/lifecycle/README.md`, "Action coverage";
`formal/acquire/README.md`; `formal/evaluation/README.md`; `formal/multiprovider/README.md`;
`formal/registry/README.md`, "Trace validation"). Each job writes its report to the job
summary of the `Formal model` workflow run: on a pull request that runs the workflow (one touching `formal/` or the
code a model maps), on `main`, and nightly at ten times the simulation budget.

To check a model change locally, run a pull request's bounds first. These are the commands for the lifecycle and
registry models; the traces and the replay have their own in `formal/lifecycle/README.md`:

```sh
cd formal/lifecycle
../fetch-tools.sh
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config LifecyclePR.cfg Lifecycle.tla   # a pull request's bounds
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config Lifecycle.cfg Lifecycle.tla      # main's bounds, about an hour
python3 mutants.py tla2tools.jar
cd ../registry
java -cp ../lifecycle/tla2tools.jar tlc2.TLC -workers auto -deadlock -config Registry.cfg Registry.tla
python3 mutants.py ../lifecycle/tla2tools.jar
```

**Linearizability checks.** `CircuitBreakerLincheckSpec` runs the circuit breaker's operations from several threads
under [Lincheck](https://github.com/JetBrains/lincheck)'s model checker, which explores thread interleavings and checks
every outcome matches some sequential order of the same calls. It belongs to the property run, so pull requests check
a small sample and the nightly run ten times more. It suits a lock-free structure driven by plain threads; state held in
a ZIO `Ref` is atomic by construction, and an effect running on ZIO's own scheduler is outside what the model checker
controls. A deliberately racy counter in the same spec must fail, so a checker that stopped seeing races fails too.

**Fault schedules over wrapper stacks.** `WrapperStackFaultSpec` (extras) generates a stack of up to three wrappers
(cache, circuit breaker, deferred construction, a multi-provider chain) over a `FaultyProvider`, scripts faults into its
initialization, evaluations and shutdown (throws, delays, hangs, `ERROR`/`STALE`/`READY` events, a blocking
`shutdown()`), and drives a real `FeatureFlags` through it. Every case must build or fail with a typed error, answer
each `booleanOrDefault` within a bound, pass a provider-reported error through to the status, serve the flag and
report `Ready` once the faults stop, and close its scope
without leaking a fiber or a non-daemon thread (`LeakCheck` in `zio.openfeature.testsupport`). It is a property test,
so the nightly run multiplies its budget. `OFREPFailureModeSpec` covers the HTTP side in CI with WireMock: dribbled
bodies, random bytes, malformed chunks, empty responses, truncated JSON and an HTML page served with status 200. WireMock
specs take their server from `LoopbackWireMock`: on macOS a wildcard bind can be given a port another application already
listens on at `127.0.0.1`, and the requests then reach that application.

**End-state checks.** The lifecycle, swap, shutdown and abandoned-call specs, the interleaving grid and the extras
wrapper specs run under `Quiescence.aspect` (`zio.openfeature.testsupport`). After each test it fails the test if:
- a fiber or non-daemon thread the test started is still alive;
- an instance the test built still counts an abandoned call;
- once closed or shut down, an instance still has its event bridge on the client, an orphan left, a shut-down
  wrapper whose event lane still runs, or a status other than `NotReady` after `shutdown`;
- a `TestFeatureProvider` or `FaultyProvider` had `shutdown()` reach it twice in one initialization cycle.

Instances and test providers register on the test's fiber when they are made; one built in a fiber that is never
joined, or in a layer built outside the test's fiber, is not checked. A live instance skips the bridge and lane
checks, and checks its orphans only while no swap holds its lock.

**Provider fault tests** run the real OFREP and Optimizely providers through rift's TLS intercept proxy while scripted
network faults play out; see [Testing real providers](testing-real-providers.md). They are a dev-machine check by
design: not aggregated into the root project, so `sbt test` never runs them; CI only compiles them; they need JDK 22 or
later for rift's native engine (the suites are reported as ignored elsewhere); and they make no external network calls.

```sh
sbt providerFaultTests/test    # JDK 22+
```
