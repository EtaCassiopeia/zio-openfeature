Real coverage: 26/26 (100.0%)

The denominator is the 26 labelled actions of `spec/base.tla`; `ExtDone` is excluded. Every action is covered by runs
that `spec/Trace.tla` accepts in full. No action is event only, so there is no second figure. The counts come from:

    bash formal/specular/acquire/harness/run.sh check     # from the repository root: checks, then harness/coverage.py
    python3 -B formal/specular/acquire/harness/coverage.py <tla2tools.jar> <CommunityModules-deps.jar>   # the count alone

`harness/coverage.py` writes `out/coverage.json` (per action, the runs that cover it; per Scenario and ledger row,
the runs that reach its trigger path). `bash harness/run.sh` records every run again first, then does the same.

- **Runs.** The last full `run.sh` recorded 355 runs, from two sources:
  - the supplied traced specs `AcquireOwnershipSpec` and `AcquireNoNotReadyWindowSpec`, run with the README's recording
    command;
  - the new `AcquireBoundarySpec`, 16 scenarios.

  `harness/collect.py` kept at most 3 runs per scenario and label sequence, so `traces/` holds 61 runs from 53 scenarios
  (`harness/collected.json`).
- **Verdicts.** All 61 runs are accepted three times. This held in spec validation round 1, and again in round 2 on the
  current `spec/base.tla`, after repair RR-001 (`spec/output/repair-RR-001/harness_check.log`; the count is still
  26/26):
  - by the supplied protocol, `spec/trace_selftest.py`: `Trace.tla` with the run's constants, accepted when
    `TraceNotDone` is violated;
  - by the trace-validation tools: `run_trace_validation_parallel` with `spec/TraceCheck.tla` and `TraceCheck.cfg` on
    `traces/labels/` ("some behaviour takes every label"), 61 passed;
  - by the same tools with `spec/Trace.tla` and `Trace.cfg`, `PROPERTIES TraceMatched` under weak fairness ("every
    behaviour that follows the labels takes all of them"), 61 passed.

  No run was rejected, undecided or skipped. `harness/check_trace_tool.py --property` shows the three forms agree on all
  114 label files: the 61 runs, the 37 supplied fixtures and the 16 label-smoke files.
- **What counts.** An action counts only from an accepted run, and only from a label the converter
  (`spec/trace_labels_ext.py`) took from a point the main code emitted (`LifecycleProbe`, unchanged). There are two
  exceptions, both test-side lines written when the code got there:
  - `FreshFallbackClosed`, written by the fresh fallback's own finalizer while the layer's release runs it;
  - `OwnerTornDown`, written once the owner's `shutdown()` has returned.

  A step `Trace.tla` infers (`SilentReleaseBegins`) is not a label and counts nothing. The supplied fixtures in
  `formal/acquire/traces` are normalized copies with synthetic identities and sequence numbers, so they serve as
  regression checks only and are never counted.
- **Faults.** Every fault is injected for real, at the call site the library uses:
  - verify, acquire or compose fail because the callback the library calls raises;
  - `initialize()` throws or times out;
  - `constructionTimeout` fires: on the live clock in the supplied specs (50 ms), and through `TestClock` in
    `AcquireBoundarySpec`;
  - a provider's `shutdown()` blocks on a latch;
  - the layer is released, `setProvider`, `shutdown()` or an owner's teardown is called, while a probe hold keeps the
    fiber at the chosen point.
- **Post-states.** As in the supplied protocol, a line carries no state snapshot. Each step is checked in three ways:
  - against its label (`Trace.tla` `Post`, listed per action below);
  - against its fields: `attempt`, from the attempt's `Scope` identity; `owned`, what `AcquireReleaseOwned` held; and
    `stack` and `retired`, from the order of the code's own points;
  - at `End`, against what the run observed. Shutdown counts come from the providers, counting the calls the library
    makes (the library keeps no count). `closed` and `shutAfterClose` come from the candidate resource's finalizer and
    from `shutdown()` returning. `fb*` come from the fresh fallback's finalizer and its shutdowns.

  Nothing is predicted from the model. `harness/negative_controls.py` shows the comparisons are really made: 18/18
  controls hold. Changing one observation in an accepted run makes `Trace.tla` reject it: a step's `stack`, `retired` or
  `owned`, an `End` count or flag, or the order of two steps.
- **Converter.** `harness/check_converter.py` shows that the extension only adds to the supplied converter's labels.
  The 38 runs without extension points get identical labels. The 50 single-instance runs with extension points match
  once the extension's labels and fields are removed. The other 10 cannot be compared:
  - 4 runs carry another instance's lines;
  - 3 have split rejections;
  - 3 are runs the supplied converter declines.

## Actions

Code references: FFF `internal/FeatureFlagsFactories.scala`, FFL `FeatureFlagsLive.scala`, MP
`internal/ManagedProvider.scala`, at `15b2e35` (main code is unchanged). "Checked" lists what `Trace.tla` compares at
the step; `End` compares the final counts and flags of every run.

| Action | Status | Driven and observed by | Reason if not covered |
|--------|--------|------------------------|-----------------------|
| AttemptOk | covered | `acquire` and `verify` run for real through `fromAcquireAsync`. Event `AcquireAccepted` FFF:664, carrying the attempt's Scope identity. Checked: `realFrom' = attempt`, `owned' = "real"`. 43 runs, e.g. `traces/owning-resource-036bf49f.ndjson` | |
| VerifyFails | covered | The `verify` callback raises, with no retry left. `AcquireVerifyFailed` FFF:619, then `AcquireRejected` FFF:620. Checked: `realFrom'`, `closed'`, `pc' = "failed"`; End `shuts` (2 when the user also shuts the provider down). 3 runs, e.g. `traces/verify-rejects-resource-7b871704.ndjson` | |
| Timeout | covered | `constructionTimeout` (`Timeouts.failAfter`) fires on an `acquire` or `verify` that has not returned. `AcquireAbandoned(attempt, false)` FFF:655/660. Checked: `ab'[a].st = "running"`; End `abShuts`. 9 runs, e.g. `traces/hung-attempt-d5c324a2.ndjson` | |
| AcquireFails | covered | The `acquire` effect fails, and its Scope closes. `AcquireFailed` FFF:633, then `AcquireAbandoned`. Checked: `ab'[a].scopeClosed`, `~ab'[a].provider`. 3 runs, e.g. `traces/dying-finalizer-retried-fe9c5f3c.ndjson` | |
| LateArrive | covered | An abandoned attempt's constructor or verify returns after its timeout or the release. `AcquireLateArrival` FFF:611/640/656, or `AcquireRejected` without `AcquireVerifyFailed`. Checked: `ab'[a].provider`, `ab'[a].scopeClosed`; End `abShuts[a]`. 8 runs, e.g. `traces/late-arrival-resource-2687e7b6.ndjson` | |
| LateFail | covered | An abandoned attempt's constructor fails after the abandonment. `AcquireFailed` after `AcquireAbandoned`. Checked: `~ab'[a].provider`, `ab'[a].scopeClosed`. 2 runs: `traces/timeout-running-4e07be6d.ndjson`, `traces/hung-attempt-f4e6888a.ndjson` | |
| Compose | covered | `compose` runs on the construction fiber. `AcquireComposed` FFF:713, carrying the stack's identity. Checked: `composed'`, `owned' = "stack"`, `fb'.scope /= "none"`. 40 runs, e.g. `traces/live-release-fresh-fallback-b75af219.ndjson` | |
| InitOk | covered | `boundedInitialize` of the stack returns. `AcquireStackInit(true)` FFF:723. Checked: `pc' = "initialized"`. 27 runs, e.g. `traces/switch-after-release-began-16ce8598.ndjson` | |
| InitFails | covered | The stack's `initialize()` throws or times out. `AcquireStackInit(false)` FFF:722, then `AcquireDiscarded` FFF:683. Checked: `stackShut'`, `closed'`, `owned' = "none"`; End `stack`, `shuts`. 7 runs, e.g. `traces/init-fails-fresh-fallback-489d63d0.ndjson` | |
| SwitchOk | covered | `switchProvider` installs the stack. `AcquireSwitched(true)` FFF:729. Checked: `serving'`, `owned' = "none"`. 22 runs, e.g. `traces/api-wait-elapses-30223203.ndjson` | |
| SwitchRefused | covered | The switch is refused after one of three real calls: `setProvider` (`setprovider-wins`), `shutdown()`, or the owner's teardown. `AcquireSwitched(false)`, then `AcquireDiscarded`. Checked: `stackShut'`, `closed'`, `~serving'`; End `stack`. 5 runs: `traces/setprovider-wins-1dfa198f.ndjson`, `traces/setprovider-wins-9e591575.ndjson`, `traces/user-shutdown-before-switch-3312d1d0.ndjson`, `traces/shared-user-shutdown-before-switch-1aeb3c50.ndjson`, `traces/owner-teardown-before-switch-57995215.ndjson` | |
| FixRelease1 | covered | The layer's release interrupts the fiber (#5), then #4 runs. `AcquireReleaseInterrupted` FFF:836, or `AcquireAbandoned(attempt, true)`. Checked: `rel' = 1`, `pc' \in Stopped`. 60 runs; the 61st takes `InterruptDuringRelease` instead | |
| FixRelease2 | covered | #3, `scopeFinalizer`. `ScopeClose` FFF:78, recorded after `markClosed` and before the API's shutdown. Checked: `rel' = 2`. On an owning instance whose stack serves, `stack` is also checked: whether the stack's `ShutdownReturned` (MP:249) falls in the step. 60 runs, e.g. `traces/live-release-fresh-fallback-b75af219.ndjson` (`stack` = 1); the 61st takes `ApiShutdownElapsed` | |
| FixRelease3 | covered | #1: `shutDownOwned`, then the candidate's close. `AcquireReleaseOwned` FFF:809, carrying what it held. Checked: that `owned` equals what it held, `rel' = 3`, `owned' = "none"`; End `shuts`, `stack`, `closed`, `shutAfterClose`, `fb*`. 61 runs | |
| VerifyRejects | covered | The `verify` callback raises (uninterrupted), and the rejected attempt's daemon starts its release. `AcquireVerifyFailed(a)` FFF:619. Checked: `rej'[a] = "releasing"`. 4 runs: `traces/timeout-during-rejection-release-cc759e9e.ndjson`, `traces/retry-during-rejection-release-f718cd77.ndjson`, `traces/release-during-rejection-release-19b0ce6a.ndjson`, `traces/retry-after-rejection-f3f181db.ndjson` | |
| RejectReleased | covered | The release completes with the attempt still in progress, then the retry runs (the supplied `retry-after-rejection`, which the supplied converter could not label). `AcquireRejected(a)` FFF:620, with no `AcquireAbandoned(a)` between. Checked: `rej'[a] = "released"`, `ab'[a].scopeClosed`. 1 run: `traces/retry-after-rejection-f3f181db.ndjson` | |
| TimeoutDuringRelease | covered | The rejected attempt's Scope close is held on a promise (`withHeldResource`) while `TestClock.adjust` fires `constructionTimeout`. `AcquireAbandoned(a, false)` between `AcquireVerifyFailed(a)` and `AcquireRejected(a)`. Checked: `rej'[a] = "releasing"`, and either `att' /= att` (the retry) or `pc' = "failed"`. 2 runs: `traces/timeout-during-rejection-release-cc759e9e.ndjson`, `traces/retry-during-rejection-release-f718cd77.ndjson` | |
| InterruptDuringRelease | covered | The layer is released while the rejected provider's `shutdown()` blocks on a latch. `AcquireAbandoned(a, true)` between `AcquireVerifyFailed(a)` and `AcquireRejected(a)`, then `AcquireReleaseInterrupted`. Checked: `rel' = 1`, `pc' = "interrupted"`, `rej'[a] = "releasing"`. 1 run: `traces/release-during-rejection-release-19b0ce6a.ndjson` | |
| RejectReleasedLate | covered | The daemon finishes the release after the attempt has moved on. `AcquireRejected(a)` after `AcquireAbandoned(a)`. Checked: `rej'[a] = "released"`, `ab'[a].scopeClosed`; End `abShuts[a]` = 1. 3 runs: `traces/release-during-rejection-release-19b0ce6a.ndjson` and the two `TimeoutDuringRelease` runs | |
| ComposeThrows | covered | The `compose` callback throws. `AcquireDiscarded` FFF:683 with no `AcquireComposed`. Checked: `pc' = "failed"`, `closed'`, `fb'.shuts = 1`, `~composed'`; End `shuts`, `fbShuts`, `fbClosed`. 2 runs: `traces/compose-throws-c2bcab54.ndjson` (supplied spec) and `traces/compose-throws-fresh-fallback-f0be54b4.ndjson` | |
| ReleaseBegins | covered | #6 of the layer's release: ZIO's `releaseAll` runs the fresh fallback's finalizer, which the fiber registered through `restore(fallback)` (FFF:708, 849). That finalizer writes `FreshFallbackClosed` as it runs. Checked: `relBegun'`; End `fbClosed` (`fb.scope = "closed"`). 14 runs carry the line, e.g. `traces/switch-after-release-began-16ce8598.ndjson`. Only those count; the silent step `Trace.tla` takes in other runs counts nothing | |
| ApiShutdownElapsed | covered | An owning release while the stack's `shutdown()` blocks on a latch. The SDK's `api.shutdown()` returns after `awaitTermination(3 s)` and `shutdownNow()`, so the release goes on. The label is the code's `ScopeClose` FFF:78, which the converter tells from `FixRelease2` by the order of the code's points: the stack's `ProviderShutDown` (MP:245) after it, and that call's `ShutdownReturned` (MP:249) after `AcquireReleaseOwned` (FFF:809). Checked: `rel' = 2`, `sdkPending'`; then `FixRelease3`, then `SdkShutDownRuns` with `stack` = 1. 1 run: `traces/api-wait-elapses-30223203.ndjson` | |
| UserSwapAway | covered | A real `setProvider` on the instance. `SwapBind` FFL:813. Checked: `swappedAway'`. 3 runs: `traces/user-swap-after-live-shared-db6b4cb9.ndjson` and the two supplied `setprovider-wins` runs | |
| SdkShutDownRuns | covered | The SDK's executor runs its queued shutdown of the replaced switch (FFL:870-871 → MP:227-260). Event: the `ShutdownReturned` (MP:249) of a call this instance's switch recorded after its `SwapBind`, or after `ApiShutdownElapsed`. Checked: `~sdkPending'`, and `stack`: 1 when that call's target is the stack, 0 when it is the first fallback. 4 runs: `traces/user-swap-after-live-shared-db6b4cb9.ndjson` and `traces/api-wait-elapses-30223203.ndjson` (`stack` = 1), and both `setprovider-wins` runs (`stack` = 0) | |
| UserShutdown | covered | A real `ff.shutdown()`. Window from `ShutdownStart` FFL:1138 to `ShutdownDone` FFL:1159. Checked: `instDown' = "self"`, and `stack`: whether the stack's `ShutdownReturned` falls in the window. 3 runs: `traces/user-shutdown-before-switch-3312d1d0.ndjson`, `traces/shared-user-shutdown-before-switch-1aeb3c50.ndjson`, `traces/user-shutdown-after-live-53bd865c.ndjson` | |
| OwnerTearsDown | covered | The API's owner shuts down: a real `fromProvider` instance with `ApiOwnership.Owned`, probe tagged `owner`. Window from its `RetireSiblings` FFL:1120 to the test's `OwnerTornDown`, written once `shutdown()` returned. Checked: `apiDown'`; `stack`; `retired`, whether this instance's `ShutdownStart`/`ShutdownDone` falls in the window. 3 runs: `traces/owner-teardown-before-switch-57995215.ndjson`, `traces/owner-teardown-of-live-sibling-128e7f73.ndjson`, `traces/owner-teardown-after-release-8fba5a13.ndjson` | |
| ExtDone | excluded | | Model bookkeeping: the stutter once the release is over. No code counterpart |

**Denominator, corrected.** `spec/instrumentation-spec.md` §4 had also left out `ApiShutdownElapsed`, as the passing of
time, and `ReleaseBegins`, as having no main-code point. Both have code counterparts and are counted here; §4 now says
so.

- `ApiShutdownElapsed` is the release's #3 returning while the stack's `shutdown()` still runs. The run
  `api-wait-elapses` makes the SDK really wait and give up. The step's event is the code's `ScopeClose`, and the order
  of code-emitted points shows which step it was.
- `ReleaseBegins` is #6 running the fresh fallback's finalizers. Its line comes from that finalizer, during the real
  release, and the action counts only from runs that carry it.

## Unobservable Fields

| Field | Why it has no code counterpart |
|-------|--------------------------------|
| `ghost.switchedClosed` | Model-only history: the switch landed after the fresh fallback's Scope had closed (`ExtSwitchOk`). The invariants for S1 / D-1 (c) read it |
| `ghost.lateOwnerShut` | Model-only attribution: the API's owner shut the real provider down after this layer had closed it, the documented non-owning exception (FF:1092-1094). `End` reads it together with `usedClosed` and `ghost.lateSdkShut`, as `ShutAfterCloseOf` (`AnyShutAfterClose`). The code keeps no record of who called `shutdown()` or why |
| `ghost.fbLateOwnerShut` | The same attribution for the fresh fallback. `End` reads it together with `fb.shutAfterClose` and `ghost.fbLateSdkShut` (`AnyFbShutAfterClose`) |
| `ghost.lateSdkShut` | Model-only attribution, since RR-001: on a non-owning instance, the SDK's task after a user `setProvider` shut the real provider down after this layer had closed it. This is the same documented exception (FF:1092-1094). `End` reads it as part of `AnyShutAfterClose`, so `End.shutAfterClose` observes what it did before. The code keeps no record of who called `shutdown()` |
| `ghost.fbLateSdkShut` | The same attribution for the fresh fallback, read as part of `AnyFbShutAfterClose` |
| `ghost.rejLate` | Model-only history: a rejected candidate's release completed after its attempt had moved on (`RejectReleasedLate`). The invariants for S2 / D-2 read it |

No other variable is declared unobservable. Each is fixed by the code's points (each label enables only its own
action), by a step's check, or by `End`.

## Bug-Relevant Paths

Scenarios are those in `modeling-brief.md` §2. Ledger rows are those in `defect-ledger.json`. Each trigger path is a
property of an accepted run's labels (`PATHS` in `harness/coverage.py`).

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|------------------------|-------------------------------------|----------------|
| S1 / D-1 (a): owning release of a live stack; #6 closes the fresh fallback, then the API shutdown shuts it down (`End.fbShutAfterClose` = 1) | `traces/live-release-fresh-fallback-b75af219.ndjson`; also `api-wait-elapses-30223203`, `retry-during-rejection-release-f718cd77` | |
| S1 / D-1 (b): release while the fiber composes or initializes; the discard or the acquisition finalizer shuts the fresh fallback down after its Scope closed | `traces/release-during-stack-init-805eb810.ndjson` | |
| S1 / D-1 (c): the uninterruptible switch lands after the release began (`ReleaseBegins` before `SwitchOk`) | `traces/switch-after-release-began-16ce8598.ndjson` | |
| S2 / D-2: verify rejects; the attempt's timeout or the layer's release lands during the rejected candidate's release, which finishes late | `traces/timeout-during-rejection-release-cc759e9e.ndjson` (timeout, then failure), `traces/retry-during-rejection-release-f718cd77.ndjson` (timeout, retry goes Live first), `traces/release-during-rejection-release-19b0ce6a.ndjson` (layer release) | |
| S3 / D-3: a shared-API instance swapped off its live stack is released while the SDK still shuts the stack down (`SdkShutDownRuns` with `stack` = 1 after `FixRelease3`; `End.shutAfterClose` = 1). Since RR-001 the model records this as the documented non-owning exception (`ghost.lateSdkShut`), not a `ShutDownBeforeResources` violation. The run is still accepted, and its controls `End.shutAfterClose` 1→0 and `SdkShutDownRuns.stack` 1→0 are still rejected | `traces/user-swap-after-live-shared-db6b4cb9.ndjson` | |
| S3 / D-6: an owning release whose API shutdown returns after the SDK's 3 s wait, with the stack's shutdown still running | `traces/api-wait-elapses-30223203.ndjson` | |
| S4: `shutdown()` or the owner's teardown before the switch, which is then refused | `traces/user-shutdown-before-switch-3312d1d0.ndjson`, `traces/shared-user-shutdown-before-switch-1aeb3c50.ndjson`, `traces/owner-teardown-before-switch-57995215.ndjson` | |
| S4: `shutdown()` or the owner's teardown of a live instance | `traces/user-shutdown-after-live-53bd865c.ndjson`, `traces/owner-teardown-of-live-sibling-128e7f73.ndjson` | |
| S4: the owner's teardown after this layer's release (the documented late owner shutdown) | `traces/owner-teardown-after-release-8fba5a13.ndjson` | |
| D-4 (code review): a refusal caused by `shutdown()` or a retire is reported as a `setProvider` | The refusal path is reached by the three S4 refusal runs above, and the specs assert `AcquireState.Failed`. The error text is not part of the trace, so the wrong cause is for code review | |
| D-5 (code review): the Teardown contract calls the attempt's Scope a child Scope | | Documentation wording (`FeatureFlags.scala:1091`); there is no execution path to drive. Every run records each attempt's own `Scope.make` identity (`AcquireAttemptStart`), but whether a Scope is a child is not observable in a trace |

Priority question Q3, several layers on one shared API: `traces/two-acquisition-layers-369d2971.ndjson`. A second
`fromAcquireAsync` layer (probe tagged `b`) on its own domain serves throughout this layer's build and release. Its
lines are not read as this instance's. The spec asserts that its stack was never shut down and that it is still
`Ready`. Two layers on the same slot are gap G2, and the converter declines such runs (`instrumentation-spec.md` §5).
