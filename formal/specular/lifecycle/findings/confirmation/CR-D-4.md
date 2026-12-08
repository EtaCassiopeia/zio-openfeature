# CR-D-4

Status: REPRODUCED
Run: zof-lifecycle-1

- **Source**: Code Review (no model check covered this: the build path comes before the model's initial state, so there is no counterexample)
- **Novelty**: NEW. I searched upstream `EtaCassiopeia/zio-openfeature` issues and PRs, including closed ones and PRs merged up to #1095 (2026-12-07). Nothing reports this mechanism. The nearest reports cover other paths: #631, #671/#703, #962, #965/#918 and #531. Upstream `main` still has the unguarded `Seed`.
- **Location**: core/src/main/scala/zio/openfeature/internal/LifecycleState.scala:261
- **Status**: REPRODUCED · **Severity**: Medium
- **Reproduction test**: `repro/test_bugCR-D-4_retired_build_seeded_ready.scala`, run by `repro/test_bugCR-D-4_retired_build_seeded_ready.sh`. It triggered at Level 0 (no probes, no sleeps) and deterministically at Level 1 (an existing `LifecycleProbe` hold).

## Description
Two owner paths retire every other instance on an `OpenFeatureAPI` (`ApiInstances.retireSiblings`, `ApiInstances.scala:179-180`): the owner's `shutdown` and the owner's scope close. A non-owning instance whose synchronous build is still waiting for its provider's `initialize()` is already registered there (`FeatureFlagsFactories.scala:269`), so it is retired too. Its status becomes the terminal `NotReady` with `shutDown = true`.

The build then carries on to `seedStatus` (`FeatureFlagsFactories.scala:308` → `FeatureFlagsLive.scala:640-653`). The `Seed` step applies whenever the status is `NotReady` and never checks `shutDown` or `closed` (`LifecycleState.scala:259-264`). `Override`, `Switch`, `Admit` and every bridge event do check. So the build hands out a retired instance that reports `Ready`, and the owner's `api.shutdown()` then shuts its provider down. This breaks `FinalNotReady` (`formal/lifecycle/Lifecycle.tla:746`).

## Trigger scenario
1. Owner A runs on API X: the default slot, owning X.
2. Non-owner B starts a sync build on X (domain `checkout`, `statusRef = None`). B registers in `ApiInstances`, binds its slot, and waits while its provider's `initialize()` runs, for example a remote fetch.
3. A shuts down, or A's scope closes. `retireSiblings` retires B: `ShutdownStarted`, the bridge is removed, then `ShutdownCompleted`, leaving `NotReady` with `shutDown = true`.
4. B's `initialize()` returns before A's teardown reaches `api.shutdown()`. In SDK 1.23.0 that call clears the slots first (`ProviderRepository.prepareShutdown`, checked with `javap`).
5. B's build settles, verifies, and seeds `Ready` over the terminal `NotReady`. B is returned.
6. A's `api.shutdown()` shuts B's provider down. B still reports `Ready`.

The window is wider when A's teardown waits for A's own hot swap: it retires its siblings first, then waits for the swap lock.

## Developer intent
- PR #688 introduced retirement. It names the defect it fixed: siblings "stayed `Ready`" after the owner's API teardown. It promises that a retired instance has "status `NotReady`, typed reads fail with `ProviderNotReady(NotReady)`, and `awaitReady` returns at once".
- The code comments say the same:
  - `retire` (`FeatureFlagsLive.scala:1123-1125`): "its status ends `NotReady` as after its own `shutdown`".
  - The status machine (`ProviderStatusMachine.scala:66-75`): "Post-shutdown NotReady has no exit … must not resurrect the instance".
  - The `Seed` doc (`LifecycleState.scala:113`): "applied only while the status is still the **initial** `NotReady`".
- Tests assert it:
  - `FeatureFlagsShutdownSpec.scala:167-204`.
  - The library's own end-state check, `shut down with status $status` (`FeatureFlagsLive.scala:1259`).

  All of these build the sibling to completion before the owner shuts down.

Details are in `confirmation/CR-D-4/investigation.md`.

## Reproduction result
**Command**: from `.specular-output`, `bash repro/test_bugCR-D-4_retired_build_seeded_ready.sh`. It copies the spec into the worktree's testkit and runs `sbt -batch "testkit/testOnly zio.openfeature.testkit.BugCRD4RetiredBuildSeededReadySpec"` under `timeout 3000` with JDK 21.0.5.

**Setup**: both instances are built through `FeatureFlagsFactories.build`, the body `FeatureFlags.fromProvider` forwards to. Each test passes when the bug shows.

Final run, on pristine code at `a566340`, from `repro/test_bugCR-D-4_retired_build_seeded_ready.log` (verbatim lines, color codes stripped):
```
[info] welcome to sbt 1.13.1 (Eclipse Adoptium Java 21.0.5)
CR-D-4 control: sibling built first (Ready), then the owner shut down; the sibling reports: providerStatus=NotReady, endState check=[], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=NotReady after 18 ms
CR-D-4 L0 [owner shutdown; sibling init returns right after it starts]: 50 runs: seeded Ready after retirement=20, retired NotReady=30, other status=0, build failed=0
    first seeded run, after the owner returned: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 1 ms
CR-D-4 L0 [owner shutdown; sibling init returns right before it starts]: 50 runs: seeded Ready after retirement=14, retired NotReady=36, other status=0, build failed=0
CR-D-4 L0 [owner scope close; sibling init returns right after it starts]: 50 runs: seeded Ready after retirement=10, retired NotReady=40, other status=0, build failed=0
CR-D-4 L0 [owner scope close; sibling init returns right before it starts]: 50 runs: seeded Ready after retirement=17, retired NotReady=33, other status=0, build failed=0
CR-D-4 L0 [owner hot swap in flight]: 20 runs: seeded Ready after retirement=13, other: retired NotReady (at hand-out: NotReady) x3, retired NotReady (at hand-out: ShuttingDown) x4
    first seeded run, when its build handed the instance out: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Right(value=true, reason=Static, variant=-, error=None), awaitReady(5s)=Ready after 0 ms
    the same instance once the owner's swap settled and its teardown returned (sibling provider shutdown() calls=1): providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 0 ms
CR-D-4 L1 [owner shutdown]: owner held at ShutdownStart: it has retired its siblings and not torn the API down yet
CR-D-4 L1 [owner shutdown]: the sibling's build returned an instance; it reports: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Right(value=true, reason=Static, variant=-, error=None), awaitReady(5s)=Ready after 0 ms
CR-D-4 L1 [owner shutdown]: owner finished; api.shutdown() ran (owner provider shutdown() calls=1, sibling provider shutdown() calls=1); the sibling reports: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 0 ms
CR-D-4 L1 [owner shutdown]: after the owner's scope has closed, the sibling reports: providerStatus=NotReady, endState check=[], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=NotReady after 0 ms
CR-D-4 L1 [owner scope close]: owner held at ScopeClose: it has retired its siblings and not torn the API down yet
CR-D-4 L1 [owner scope close]: owner finished; api.shutdown() ran (owner provider shutdown() calls=1, sibling provider shutdown() calls=1); the sibling reports: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 0 ms
CR-D-4 L1 [owner scope close]: 1 s later, nothing pending, the sibling reports: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 0 ms
CR-D-4 L1 [owner scope close]: after the owner's scope has closed, the sibling reports: providerStatus=Ready, endState check=[shut down with status Ready], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=Ready after 0 ms
  + L1: owner shutdown held at ShutdownStart (after RetireSiblings): the sibling's build seeds Ready - repeated: 3
  + L1: owner scope close held at ScopeClose (after RetireSiblings): the sibling's build seeds Ready - repeated: 3
5 tests passed. 0 tests failed. 0 tests ignored.
== CR-D-4: test run exited 0
```

**How to read it**:
- **Expected** (the control line): after retirement the sibling reports `NotReady`, reads fail with `ProviderNotReady(NotReady)`, and `awaitReady` returns `NotReady`.
- **Bug**: the sibling reports `Ready` and `awaitReady` returns `Ready` at once. The end-state check says `shut down with status Ready`. Before the API teardown it serves `true` from its provider. After the teardown its provider has been shut down (`shutdown() calls=1`) and every read fails, yet the status stays `Ready`.
- **Earlier run**: an earlier JDK 21 run showed 40/200 and 16/20.

**Root-cause control**: I added the guard `case ProviderStatus.NotReady if !state.shutDown && !state.closed =>` to `LifecycleState.scala:261`, ran, then reverted it (the worktree diff is empty again). Output is in `repro/…fixcontrol.log`:
```
CR-D-4 L0 [owner shutdown; sibling init returns right after it starts]: 50 runs: seeded Ready after retirement=0, retired NotReady=50, other status=0, build failed=0
CR-D-4 L0 [owner hot swap in flight]: 20 runs: seeded Ready after retirement=0, other: retired NotReady (at hand-out: NotReady) x12, retired NotReady (at hand-out: ShuttingDown) x8
CR-D-4 L1 [owner scope close]: the sibling's build returned an instance; it reports: providerStatus=NotReady, endState check=[], booleanDetails(flag, default=false)=Left(ProviderNotReady(NotReady)), awaitReady(5s)=NotReady after 0 ms
```
The other two natural-race variants also gave 0, and the control still passed. The symptom comes from the unguarded `Seed` alone.

### Checklist
1. **Level 0 or Level 1 alone?** Yes. Level 0 used only public operations plus a provider whose `initialize()` takes time, with no probes and no sleeps. It triggered in 61/200 and 40/200 natural races, and in 13/20 and 16/20 runs with the owner's hot swap in flight. Level 1 only made it deterministic (3/3 per path).
2. **Level 2/3 used?** No. The only source patch was the fix-control, which removed the symptom and was reverted.
3. **Who sees the wrong outcome?** The application code holding the instance that a sync, non-owning `FeatureFlags.fromProvider(p, FeatureFlagsConfig.default.withDomain(d))` hands out:
   - `FeatureFlags#providerStatus` (`FeatureFlags.scala:464`) returns `Ready`.
   - `FeatureFlags#awaitReady` (`FeatureFlags.scala:472`, implemented at `FeatureFlagsLive.scala:658-676`) returns `Ready` at once.
   - The evaluation gate (`Evaluator.scala:79-95`) lets reads through. They are served by a provider that is about to be shut down, then fail with `ProviderNotReady` while the status says `Ready`.
4. **Permanent?**
   - On the owner-scope-close path, yes, for the instance's lifetime. It is still `Ready` after the owner's scope closed and 1 s later. Nothing can move it: the bridge is gone, swaps are refused on `shutDown`, events are ignored after `ShutdownCompleted`, and its own scope close only sets `closed`.
   - On the explicit-shutdown path, the owner's later scope close retires the siblings again and resets the instance to `NotReady` (shown above). The wrong state is observable until then.

   No safeguard masks it.

## Recommendation
- **Guard `Seed` like `Override`** at `LifecycleState.scala:261`: `case ProviderStatus.NotReady if !state.shutDown && !state.closed =>`. The control run shows this is enough. An instance retired during its build then comes out exactly like one retired right after its build: `NotReady`, reads fail with `ProviderNotReady(NotReady)`, and `awaitReady` returns at once.
- **Decide on the build's failure surface.** One open question is whether a build whose instance was retired before it finished should instead fail with a typed error.
  - Returning a `NotReady` instance keeps today's surface.
  - Failing tells the caller at once, but changes what the layer can fail with.
- **Add a regression test**: the Level 1 probe-hold scenario, next to `FeatureFlagsShutdownSpec`'s "shutdown on a sole-owner client shuts the shared api, cascading to siblings".
- **Extend the model**: `Lifecycle.tla` starts after the build, so `FinalNotReady` never sees the seed. Modelling the seed as a guarded action would close that gap.

The persistent record is `confirmation/CR-D-4/issue.json`, and `specular findings validate` accepted it. Its `actions` and `invariants` lists are empty, because filling them requires the model dependencies this finding does not have.
