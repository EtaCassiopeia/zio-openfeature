# MC-3

Status: REPRODUCED
Run: zof-lane-1

I reproduced MC-3: an old provider's FATAL error, checked before a provider swap, still lands after the swap and leaves the healthy new provider stuck at `Fatal`. It happened every time with the library's own test hook pausing the event handler. It never happened in 3000 rounds without the hook.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/EventBridge.scala:93 (the name check it relies on is at :251, through `applyFor` at :197-200)
- **Status**: REPRODUCED (escalation Level 1)
- **Severity**: High. The impact is severe; the trigger needs the event handler's thread to stall for the length of a swap.
- **Reproduction test**: `repro/test_bugMC-3_stale_fatal_after_swap.scala`, run by `repro/test_bugMC-3_stale_fatal_after_swap.sh`; output in `repro/MC-3.run.log`

## Description
When the SDK delivers a provider error, `EventBridge.onErrorEvent` first checks that the event comes from the installed provider (`fromCurrentProvider`, EventBridge.scala:251). That check runs on the SDK's handler thread, before the serialized status update.

Inside that update (`applySdkSignal`, :88-100), every other event re-reads the SDK's current state for the provider. A fatal error does not: it is applied as sent (:91-93), and nothing re-checks which provider it came from. So if a whole swap runs between the check and the update, the old provider's FATAL is applied to the new one. Its status goes `Ready -> Fatal`.

`Fatal` can only be left by another `setProvider` (ProviderStatusMachine.scala:61-63, :86-100). Until then, `checkProviderStatus` (Evaluator.scala:79-81) fails every evaluation that goes to the provider with `ProviderFatal`.

The same thing happens through a failed swap's rollback. The new provider's fatal init error passes the check while that provider is installed, then lands on the restored old provider.

## Trigger scenario
1. The instance serves provider x and is `Ready`.
2. x calls `emitProviderError` with `PROVIDER_FATAL`. The SDK marks x FATAL and runs the bridge's handler (counterexample states 2-6).
3. The handler checks the installed name, sees `x`, and lets the event through (state 7).
4. The handler thread stalls before the status update, at `ApplySignal(EventError(true))`.
5. `setProvider(y)` runs to the end: the swap starts, y initializes and is `Ready`, the swap's gate drops, and the SDK shuts x down (states 8-14).
6. The handler resumes and applies the FATAL with the gate down: `status = Fatal` while y is installed and the SDK reports y `READY` (state 15, `NoStaleFatal` violated).

The rollback variant is the same, except y's init fails fatally and the rollback reinstalls x before the handler resumes.

## Developer intent
- **Why fatal skips the re-read**: PR #610 (commit `0263f9c`) introduced it, saying a `ProviderFatal` error always keeps its own signal "because Fatal is final". That assumes the event came from the installed provider.
- **Late events are a known concern**: PR #825 (#820) says a replaced provider's event "could reach the bridge after the swap". It moved the decision to *publish* an event into the serialized step (`whenAdmitted`, EventBridge.scala:187-192). The status path kept its earlier check.
- **Same interleaving already tested for READY**: `ReplacedProviderEventsSpec` (:31-34, :165-166) pauses a READY at `ApplySignal` across a swap, "as a starved handler thread would". There is no FATAL version of that test.
- **Documented contract**: `docs/lifecycle.md:35-37` says an event from a provider that is no longer installed "neither changes the status nor is published", and the status follows the SDK's state for the installed provider.
- **Documented exceptions don't apply**: the check's known limits are providers with no name, the same name, or an unknown name (`docs/lifecycle.md:97-99`). x and y have different names.
- **Prior reports**: I searched upstream issues and PRs, open and closed, through #1133 (merged 2026-12-09). None reports this; the nearest are #820/#825, #601/#610, #903/#919 and #766. It is not in #1096-#1102 or #1106-#1111. The `specular findings` lookup returned nothing.

## Reproduction result
I ran `MC3_L0_ROUNDS=1500 LOG=repro/MC-3.run.log bash repro/test_bugMC-3_stale_fatal_after_swap.sh`. It runs `timeout 1800 sbt -batch "core/testOnly zio.openfeature.ReproMC3StaleFatalSpec"` on JDK 21.0.5, OpenFeature SDK 1.23.0, HEAD `ed72250`, with no change to main code.

**Level 0** (public `FeatureFlags.fromProvider`, no hook, FATAL raced against `setProvider`) did not trigger it:
```
[L0 idle] rounds=1500 stale-Fatal-on-y hits=0
[L0 20 busy threads] rounds=1500 stale-Fatal-on-y hits=0
[L0] summary: idle 0/1500 hits, loaded 0/1500 hits (a hit = status Fatal while y is installed)
```

**Level 1** reproduced it every time. The only change is the library's own `LifecycleProbe` pausing the handler at `ApplySignal(EventError(true))`:
```
===== LEVEL 1 (bug): FATAL held at ApplySignal(EventError(true)) across setProvider(y) =====
  +    7ms DeliverEvent(PROVIDER_ERROR, x)  [openfeature-event-handler-thread-1]
  +    7ms ApplySignal(EventError(true))  [openfeature-event-handler-thread-1]
  +    7ms    ^-- HELD here
  +    8ms ---- handler parked; setProvider(y) starts
  +    8ms SwapStart  [zio-default-blocking-3]
  +    8ms ApplySignal(SwapStarted)  [zio-default-blocking-3]
  +    8ms SwapBind  [zio-default-blocking-3]
  +    8ms SdkBind  [zio-default-blocking-3]
  +    9ms InitEntering  [openfeature-provider-thread-2]
  +    9ms InitEntered  [openfeature-provider-thread-2]
  +    9ms InitOutcome  [openfeature-provider-thread-2]
  +    9ms InitReturned  [openfeature-provider-thread-2]
  +    9ms DeliverEvent(PROVIDER_READY, y)  [openfeature-event-handler-thread-2]
  +    9ms ApplySignal(SwapSucceeded(Ready))  [zio-default-blocking-3]
  +    9ms ApplySignal(EventReady)  [openfeature-event-handler-thread-2]
  +    9ms StatusWritten(Ready)  [zio-default-blocking-3]
  +    9ms GateDown  [zio-default-blocking-3]
  +    9ms SwapReconcile  [zio-default-blocking-3]
  +    9ms ProviderShutDown  [openfeature-provider-thread-1]
  +    9ms ApplySignal(EventReady)  [zio-default-blocking-3]
  +    9ms SwapDone  [zio-default-blocking-3]
  +   10ms ShutdownReturned  [openfeature-provider-thread-1]
  +   10ms ---- setProvider(y) returned Right(())
  +   22ms ---- releasing the parked handler
  +   22ms    RESUMED after hold at ApplySignal(EventError(true)) (released=true)
  +   22ms StatusWritten(Fatal)  [zio-default-blocking-2]
-- at the hold: held=true installed name read by the guard=x status=Ready SDK slot=FATAL
-- after the swap: setProvider(y)=Right(()) status=Ready name=y boolean("flag")=Right(true) SDK slot=READY SDK provider=y
-- after the release: resumed=true status=Fatal boolean("flag")=Left(ProviderFatal) booleanOrDefault("flag", false)=false SDK slot=READY
-- stickiness: status 200 ms after y's READY: Fatal; SDK slot: READY
-- stickiness: status 2 s later: Fatal
-- stickiness: awaitReady(2s) returned Fatal after 21 ms
-- stickiness: onProviderError registered after the swap was called with: Some(y: Provider in error state)
-- stickiness: setProvider(z)=Right(()) -> status Ready, boolean(flag)=Right(true)
BUG REPRODUCED: y is installed and the SDK reports it READY, but the instance's status is Fatal and evaluations fail with ProviderFatal
```
The bug is the `StatusWritten(Fatal)` after release, then `status=Fatal boolean("flag")=Left(ProviderFatal)` while the SDK still reports y `READY`. Correct behaviour would be to stay `Ready` with `Right(true)`, as right after the swap. The order of steps matches the counterexample.

**Controls** use the same pause and show it does not cause the symptom by itself:
```
===== CONTROL A: FATAL held at DeliverEvent (guard runs after the swap) =====
-- after the release: resumed=true status=Ready boolean("flag")=Right(true) booleanOrDefault("flag", false)=true SDK slot=READY
===== CONTROL B: non-fatal ERROR held at ApplySignal(EventError(false)) =====
-- after the release: resumed=true status=Ready boolean("flag")=Right(true) booleanOrDefault("flag", false)=true SDK slot=READY
```

**Rollback path** shows the same defect:
```
-- after the failed swap: setProvider(y)=Left(ProviderInitializationFailed(dev.openfeature.sdk.exceptions.FatalError: y: irrecoverable at start)) status=Ready name=x boolean("flag", true)=Right(false) SDK slot=READY SDK provider=x
-- after the release: resumed=true status=Fatal boolean("flag", true)=Left(ProviderFatal) SDK slot=READY
SAME DEFECT VIA ROLLBACK: the restored x is Fatal from the failed y's error
5 tests passed. 0 tests failed. 0 tests ignored.
```

## Recommendation
Make the provider check inside the serialized update, the way `publish` already does through `Lifecycle.whenAdmitted`:
- Pass the event's provider name into `applySdkSignal`.
- In `lifecycle.runWith { st => ... }`, apply nothing when `!EventBridge.attributable(stamped, st.name)`. Do this before the fatal shortcut.

Both the swap start and the rollback's reinstall record the new name in the same serialized update, so this covers the swap and the rollback. Checking only the swap counter would miss the rollback, because no new swap starts between the check and the update. Add regression tests that pause at `ApplySignal(EventError(true))` across a swap and across a rollback, and assert `Ready` after release.

## Checklist
1. **Did Level 0 or Level 1 alone trigger it?** Yes, at Level 1. The provider's FATAL goes through the real SDK event path, the swap is the public `FeatureFlagsAdmin.setProvider`, and the instance is built by `FeatureFlagsFactories.fromProvider`, the same factory `FeatureFlags.fromProvider` uses, with only a test probe added. The only help is the library's `LifecycleProbe` pausing one thread at one point (main code diff: 0 lines). The developers' own spec uses the same pause "as a starved handler thread would". Level 0 got 0 hits in 3000 rounds.
2. **Level 2 or 3 used?** No. No state was injected and no source was patched.
3. **Who sees the wrong outcome?** Any code calling `FeatureFlags.boolean`/`value` fails at `Evaluator.checkProviderStatus` (core/src/main/scala/zio/openfeature/internal/Evaluator.scala:79-81) with `ProviderFatal`, and `booleanOrDefault` serves the default. Also affected: `providerStatus` and `awaitReady`, which return `Fatal`, and `onProviderError` (EventBridge.scala:420-426), which wrongly tells new handlers that y is in error.
4. **Permanent or masked?** Permanent until the application calls `setProvider` again. y's own READY did not clear it, it was still `Fatal` 2 s later, and nothing re-syncs from the SDK's state (`READY`) outside a swap. No safeguard masks it.

Phase 1 notes are in `confirmation/MC-3/investigation.md` and the full write-up in `confirmation/MC-3/confirmation.md`. `confirmation/MC-3/issue.json` is written and passes `specular findings validate`. The worktree is back to its starting state.
