# Instrumentation: registry and shared-API topologies (Phase 2.5, BYOM)

The model is ported into `formal/registry` and the scenarios into `RegistryBranchesSpec` (core), so `spec/` and
`harness/src/`, which this guide and the scripts use, are deleted. Run them from a checkout of `4e204652`.

No main code was changed. The guidance says: "Reuse the existing probes (LifecycleProbe, TraceProbe, RegistryRecording);
add no new instrumentation to main code." Everything below was already in the source at `cc27e9c`, except
`harness/src/RegistryScenarioTraceSpec.scala`, a test that `harness/apply.sh` copies into
`core/src/test/scala/zio/openfeature/`. That copy is untracked, and `harness/clean.sh` removes it. Spec validation
(Round 1, `spec/changelog.md`) added the `R1:` tests to that spec and a labeler extension, `harness/trace_labels_ext.py`.
It still changed no main code.

## How a run is recorded

- **Probe points (main code).** `LifecycleProbe` (`core/src/main/scala/zio/openfeature/internal/LifecycleProbe.scala`) is
  a parameter of every build. With no probe given it is `LifecycleProbe.none`. The points the labeler reads, by call
  site:

  | Point | Where (`core/src/main/scala/zio/openfeature/`) | Label (trace-map.md) |
  |---|---|---|
  | `RegistryInsert(domain)` | `FeatureFlagRegistry.scala:217` (memoizedClient, under the semaphore) | evicts the previous attempt of a retry (`BuildFail`, `Evict`) |
  | `BuildBind(provider, domain, owns, async)` | `internal/FeatureFlagsFactories.scala:296` (sync), `:488` (async) | `Check`, `Create` |
  | `RegistryComplete(domain)` | `FeatureFlagRegistry.scala:256` | `Complete` |
  | `ScopeClose` | `internal/FeatureFlagsFactories.scala:78` (scopeFinalizer) | `BuildFail` of a registry build still running; `CloseInstance`/`OwnerClose` |
  | `SwapStart(provider)`, `SdkBind` | `FeatureFlagsLive.scala:790`, `:816` | `SwapStart` (at `SdkBind`) |
  | `SwapTimeout` | `FeatureFlagsLive.scala:830` | `SwapTimeout` |
  | `OrphanRecorded` | `FeatureFlagsLive.scala:1026` | `SwapTimeout`'s `recorded` |
  | `FailedRegistration(provider)`, `FailDecided(provider, shut)` | `FeatureFlagsLive.scala:590`, `:566` | `FailMark`/`FailDecide`, `SwapFailMark`/`SwapFail`'s `shut`, `ReleaseReplaced` |
  | `SwapDone` | `FeatureFlagsLive.scala:907` | ends a swap (`SwapFail` after a mark) |
  | `ApplySignal(SwapSucceeded)` | `internal/EventBridge.scala:89` (the instance's own signal; `Signal.SwapSucceeded`, `internal/ProviderStatusMachine.scala:29`) | `SwapDone` |
  | `InitOutcome(provider, ok)`, `InitReturned` | `internal/ManagedProvider.scala:295, 313` / `:299, 323` (on the SDK's thread) | `InitSettle` of a timed-out swap's provider |
  | `ProviderShutDown(n)` | `internal/ManagedProvider.scala:245` (a cycle's first `shutdown()`, with the calling thread) | counted into `End`; `SwapOldShut` |
  | `ShutdownStart`, `ShutdownDone` | `FeatureFlagsLive.scala:1138`, `:1159` | `OwnerClose`, `CloseInstance` |
  | `RetireSiblings` | `FeatureFlagsLive.scala:1120`, `internal/FeatureFlagsFactories.scala:75` | inside `OwnerClose` |
  | `ApiShutdown` | `FeatureFlagRegistry.scala:109` (registry finalizer) | `RegistryClose` |
  | `Watchdog` | `internal/FeatureFlagsFactories.scala:495` (async build's init watchdog, `ZIO.sleep(initTimeout)`) | precedes the watchdog's `FailedRegistration` |
  | `OrphanResolved`, `OrphanDropped` | `internal/OrphanedProviders.scala:116`, `:154` | inside `InitSettle` / `OwnerClose` |

- **Recorder (test code).** `TraceProbe` (`core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala`) turns points
  into ndjson lines: `seq`, `point`, `arg`, and the tag fields `instance`, `provider`, `providerInstance` (identity,
  not the wrapper's), `domain`, `owns`, `async` and `caller` (the thread). It is on only when `ZOF_TRACE=1`, and it
  writes under `ZOF_TRACE_DIR` (default `target/traces`). Lines are ordered by `seq`, not by file order, because
  several threads record. The records carry no `"tag":"trace"` field: the whole file is the run.
- **Runs (test code).** `RegistryRecording` (`core/src/test/scala/zio/openfeature/RegistryRecording.scala`) makes one
  run per test (`eachTest`) or per block (`recorded(name)`). It writes `<ZOF_TRACE_DIR>/registry/<name>-<id8>.ndjson`
  once the SDK's queued work has gone quiet. Each build takes its probe from `registryProbe` (tag `domain:<d>` or
  `default`) or from `instanceProbe` (tag `b<n>`). The test's own API steps are written with `environment(step, ...)`
  (`UserBind`, `UserApiShutdown`, `UserRetryInit`, and since Round 1 `BuildRefused`, `Evicted`, `SwapRefused` and
  `Lookup`, which a test writes from what the real call returned or from the registry's map).
- **Labels (harness).** `harness/convert.py` runs `harness/trace_labels_ext.py`, imported without writing bytecode,
  over each raw run. That file imports the supplied `formal/registry/trace_labels.py` unchanged and carries its
  `labels()`, extended in Round 1 to the labels the widened model takes. Its header lists them: `defer` on outcomes, `SdkShutOld`,
  `OwnerClose`'s `explicit`, `ApiReuse`, `StaleClose`, `BuildTimeout` with `decided` and `shut`, the test-recorded
  steps, and `inferred` on an `Evict` no record names. It writes `traces/<run>.labels.ndjson`, with the run's
  constants on every label, or the labeler's reason when the run is not modelled. `spec/Trace.tla` with
  `spec/Trace.cfg` reads a labels file through the `JSON` environment variable. `harness/validate_traces.py` runs it
  once per file.

## The scenario spec

`harness/src/RegistryScenarioTraceSpec.scala` (package `zio.openfeature`, core tests). It builds instances only
through `FeatureFlagRegistry.fromProvider` (the private seam with a per-domain probe, as `FeatureFlagRegistrySpec`
uses) and through `SharedApiFixtures.syncBuild` (`FeatureFlagsFactories.build` with `RegistryRecording.instanceProbe`).
It uses `SharedApiFixtures`' `Counting` providers. Each test is one `RegistryRecording.recorded("scenario-...")` run,
and it asserts only that the trigger path was reached. Orderings are forced without real sleeps:

- **Provider gates.** A `Counting` provider's `initialize()` waits on its gate, and the test opens it. `flaky` fails
  only its first `initialize()`. `Hanging` keeps `initialize()` running through a `shutdown()`.
- **A parked SDK thread.** `StallOnReadyWrite` parks the provider's `getMetadata()` while the SDK is inside
  `FeatureProviderStateManager.setState`, after the READY write and before `afterInit` / `shutDownOld`. This opens
  S2's window.
- **The TestClock.** The async build's init watchdog sleeps on it, so `TestClock.adjust(InitTimeout)` fires it (S1d,
  R1 build timeout).
  The test first checks that the watchdog sleeps (`TestClock.sleeps`). `InitTimeout` is 20 s, so the registry's
  live-clock `awaitReady` never runs out.
- **Bounded live-clock polls** (10 ms steps, at most 10 s) wait only for steps the SDK runs on its executor: a gate
  entered, a shutdown landed. Each shutdown count is read again 300 ms after it settles, so a second, unwanted change
  shows.

Scenarios: S1a (`getClient` of another domain), S1a' (`defaultClient`), S1b (a sibling's swap), S1c (a failed swap's
rollback), S1d (a timed-out retry's release, then a rebind), S2 (the window after an ended swap: a registry build, and
a shared-API sibling's swap), S3 (a stale owner, with a later non-owner and a later owner), and S5 (a build sharing a
replacing call, refused). Round 1 added:
- R1 refused: a build and a swap onto the provider a swap in flight moves off, plus a memoized lookup.
- R1 build timeout: a registry build at its init deadline.
- R1 reuse: an API reused by a new owner whose scope closes first.
- R1 swap back and R1 stale user provider: the code-level runs of `MC.cfg`'s runs 1 and 4.

See `trace-coverage.md` for what each one shows and how it validates.

## Rebuild and rerun

From the repository root: `bash formal/specular/registry/harness/run.sh`. It needs a JDK, sbt, python3 and
`TLA_JARS`, and writes everything to `formal/specular/registry/out/` (git-ignored). The script:

1. Applies the spec.
2. Records the core suites `RegistryScenarioTraceSpec`, `ProviderOwnershipShutdownSpec` and `FeatureFlagRegistrySpec`,
   and the testkit suites `RegistryFaultSpec` and `BoundDomainSpec`, with `ZOF_TRACE=1 ZOF_TRACE_DIR=out/traces/raw`
   (about 2 minutes).
3. Converts the new runs and the supplied fixtures.
4. Validates every labels file, plus the reject self-test. It then validates each run that violates an invariant
   again under `spec/TraceAccept.cfg`, which drops the two finding invariants. Each such run must be accepted to its
   end.
5. Writes `out/validation/coverage.txt`.

`SKIP_RECORD=1` reruns steps 3 to 5 on the recorded runs. To record only the scenarios, set
`SUITES=zio.openfeature.RegistryScenarioTraceSpec`; `harness/clean.sh` removes the copied spec afterwards.

## Adding an event or a field

- **A field of an existing point.** Read it from the record in a labeler extension (see below). `TraceProbe` already
  records every tag field the points carry.
- **A step the test observes** (a refusal it reads from the typed error). Record it with
  `RegistryRecording.environment(step, domain, provider)` and give it a label in the labeler extension. That is how
  Round 1 covers `CreateRefused`, `SwapRefused`, `Evict` and `Lookup` (`trace-coverage.md`).
- **The labeler extension.** Keep `formal/registry/trace_labels.py` unchanged. Change
  `harness/trace_labels_ext.py`, and add the matching disjunct to `spec/Trace.tla`'s step, conjoined with base.tla's
  history update for the action.
- **A new point in main code** is ruled out by the guidance for this run.

## Deviations from the generic harness format

- The traces are probe-point records, not one record per model action with the post-state. The model state is checked
  through label parameters, decisions and end counts (`trace-coverage.md`, "What compared means here").
- There is no `"tag":"trace"` field, and order comes from `seq`, not from the file.
- A run of several instances is one file, tagged per instance. It is not projected.
