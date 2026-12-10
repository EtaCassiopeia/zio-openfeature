# MC-6

Status: REPRODUCED
Run: zof-lane-1

MC-6 is a real bug and I reproduced it using only the public API. When the fallback has reported STALE or ERROR before the switch, the healthy stack that `fromAcquireAsync` switches to keeps that state, both in `providerStatus` and in the SDK's slot. It does not go away on its own.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:757 (`constructAndSwitch` → `switchProvider`, core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:1081)
- **Status**: REPRODUCED
- **Severity**: Medium as filed. The same mechanism with a fallback's fatal ERROR makes every evaluation fail, which would be High.
- **Reproduction test**: `repro/test_bugMC-6_switch_keeps_fallback_state.scala`, run by `repro/test_bugMC-6_switch_keeps_fallback_state.sh`

## Description
`fromAcquireAsync` registers one switchable wrapper with the SDK and later points it at the composed stack. That switch is not an SDK registration, so three things go wrong:
- The SDK's stored state for the slot is never reset.
- The lifecycle `Switch` step only renames (LifecycleState.scala:297-305), so the status stays as it was.
- The stack's own checked state (`verifyProviderState(composed)`) is computed and then thrown away.

The default stack (`LongAwareMultiProvider`) emits nothing when it initializes. Afterwards it only re-emits when its combined state changes. So nothing ever corrects the slot.

## Trigger scenario
1. Build with `fromAcquireAsync(acquire, fallback)`. The fallback serves.
2. While `acquire` is still running, the fallback calls `emitProviderStale` or `emitProviderError`. The slot and the status follow it, which is correct at this point.
3. `acquire` returns a healthy provider. The stack initializes as READY, `switchProvider` renames and switches, and `AcquireStatus` becomes `Live`.
4. **Variant 1**: the fallback's handler ran before the rename. The status and the slot stay STALE or ERROR for the healthy stack.
5. **Variant 2** (the counterexample): the handler runs after the rename, so the name check drops it. The status reads Ready while the slot reads STALE.

In the counterexample the fallback emits after the rename. In my Level 1 test it emits before. Those emit-to-slot steps (3–7) don't read the name, so they can swap places with the rename (step 2). What decides the outcome is the handler (step 8) running after the rename, and the test holds the handler until then.

## Developer intent
- The `fromAcquireAsync` scaladoc and docs say the status is "`Ready` throughout". `docs/lifecycle.md` says it "never changes the status when it switches" and that the status "follows the SDK's state for the installed provider". These lines come from #512 / PR #519, which was about removing the `NotReady` window. They don't consider a fallback that isn't READY at the switch.
- The library's own rules for a new provider point the other way:
  - ProviderStatusMachine.scala:61-63: "setProvider is the ONLY exit from Fatal: it installs a NEW provider".
  - #617/#618: the status "agrees with the SDK at every point where both are observable".
- No existing test covers a fallback that reported STALE or ERROR before the switch.
- Tracker search: I searched EtaCassiopeia/zio-openfeature issues and the PRs merged through #1133 and found nothing for this mechanism. The already-filed #1096–#1102 and #1106–#1111, and the open #1124–#1130, are other mechanisms. #617 has the same shape at a different site (`setProvider`).

## Reproduction result
I ran `bash repro/test_bugMC-6_switch_keeps_fallback_state.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.BugMC6SwitchKeepsFallbackStateSpec"` under `timeout 1800`. The worktree was at `ed72250` with the main code unchanged. I ran it three times: once on JDK 17.0.13 and twice on JDK 21.0.5. All three passed 6/6 with the same observations. A BUG test passes when the defect shows; a CONTROL test passes when the code behaves correctly. Run 2 (JDK 21.0.5):
```
[info] welcome to sbt 1.13.2 (Eclipse Adoptium Java 21.0.5)
+ BugMC6SwitchKeepsFallbackStateSpec
[MC-6] STALE  before switch: status=Ready -> Stale, slot=STALE, served by 'fallback'
[MC-6] STALE  switch: AcquireStatus=Live, providerMetadata='multiprovider', served by 'real', stack.getState=READY
[MC-6] STALE  after switch: providerStatus=Stale (expected Ready), SDK slot=STALE (expected READY)
[MC-6] STALE  handlers registered after the switch: onProviderStale ran at once with Some('Provider in stale state' naming 'multiprovider'); onProviderReady got None (expected the stack's Ready)
[MC-6] STALE  awaitReady(1s)=Stale; +5s quiet: status=Stale slot=STALE; after the real provider emits READY: status=Stale slot=STALE
  + BUG L0 (STALE): after the switch to a healthy stack, providerStatus and the SDK slot still say STALE
[MC-6] ERROR  before switch: status=Error, slot=ERROR
[MC-6] ERROR  switch: AcquireStatus=Live, served by 'real', stack.getState=READY
[MC-6] ERROR  after switch: providerStatus=Error (expected Ready), SDK slot=ERROR (expected READY)
[MC-6] ERROR  handlers registered after the switch: onProviderError ran at once with Some('Provider in error state' naming 'multiprovider'); onProviderReady got None
[MC-6] ERROR  awaitReady(1s) returned Error after 1017ms; +5s quiet: status=Error slot=ERROR; after the real provider emits READY: status=Error slot=ERROR
  + BUG L0 (ERROR): after the switch to a healthy stack, providerStatus and the SDK slot still say ERROR
[MC-6] CEX    held handler: slot=STALE, status=Ready; switch: AcquireStatus=Live, name='multiprovider'
[MC-6] CEX    after the held handler ran: providerStatus=Ready, SDK slot=STALE (status and slot disagree), served by 'real', stack.getState=READY
[MC-6] CEX    SDK client handler for PROVIDER_STALE added now: Some(PROVIDER_STALE for domain mc6-cex-2d692b7d-875d-4fb3-a4a8-036729e46d9b); +5s quiet: status=Ready slot=STALE
  + BUG L1 (the counterexample's end state): a fallback STALE handled after the rename leaves Ready against a STALE slot
[MC-6] FATAL  before switch: status=Fatal; switch: AcquireStatus=Live, stack.getState=READY
[MC-6] FATAL  after switch: providerStatus=Fatal, SDK slot=FATAL, evaluation=Left(ProviderFatal)
[MC-6] FATAL  after the real provider emits READY: status=Fatal, evaluation=Left(ProviderFatal)
  + BUG L0 (same mechanism, FATAL code): a fallback's fatal ERROR outlives the switch and fails every evaluation
[MC-6] CONTROL switch with a quiet fallback: AcquireStatus=Live, served by 'real', status=Ready, slot=READY
  + CONTROL L0: a fallback that reported nothing leaves Ready and a READY slot after the switch
[MC-6] CONTROL setProvider path: before status=Stale slot=STALE; after setProvider(second): status=Ready slot=READY
  + CONTROL L0: setProvider replacing a provider that reported STALE ends Ready with a READY slot
6 tests passed. 0 tests failed. 0 tests ignored.
[runner] exit=0 (124 = the outer timeout fired)
```
- **The bug**: the lines starting `STALE/ERROR after switch` report `providerStatus=Stale/Error` and `slot=STALE/ERROR` while `AcquireStatus=Live`, the real provider answers, and `stack.getState=READY`.
- **Expected**: Ready / READY, which both controls show.
- **The counterexample's exact end state**: the `CEX` lines (status Ready against a STALE slot).

## Checklist
1. **Did Level 0 or 1 alone trigger it?** Yes. Level 0 (public factory, the provider's own `emitProviderStale/Error`, timing only by call order) triggered variant 1. Level 1, the library's `LifecycleProbe` holding one SDK handler thread, gave the counterexample's end state.
2. **Level 2 or 3?** Not used. The Level 1 ordering matches the counterexample, as explained under Trigger scenario.
3. **Which consumer sees a wrong outcome?**
   - `FeatureFlags.providerStatus`.
   - The `onProviderStale/Error/Ready` handlers (core/src/main/scala/zio/openfeature/internal/EventBridge.scala:387): ones registered after the switch report the healthy stack as stale or in error, and `onProviderReady` never runs.
   - `awaitReady` (core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:670) times out with Error on a healthy provider.
   - Under Fatal, every evaluation fails (core/src/main/scala/zio/openfeature/internal/Evaluator.scala:79).
   - At the SDK level, `Client.getProviderState` and SDK client handlers see STALE.
4. **Permanent or self-correcting?** Permanent for a healthy stack. It held for 5 s with nothing in flight, and after the real provider emitted READY, because the default stack swallows a READY that doesn't change its combined state. It clears only when a stack member changes that combined state, or on a manual `setProvider`. Fatal never clears by events. No safeguard masks it.

## Recommendation
- **Give the switch the stack's state.**
  - Keep the result of `verifyProviderState(composed)` instead of discarding it.
  - After `switchTo` succeeds, apply it as the authoritative status, the way `SwapSucceeded` does for `setProvider`. This also clears a fallback's Fatal.
  - Write it into the SDK slot by emitting READY (or STALE) through the wrapper's ordered event lane. That lane is first-in first-out, so this becomes the slot's last write, and it carries the stack's name so it passes the name check.
- **Close the race at the flip.** Make the wrapper's "is this still the current provider?" check and its enqueue atomic with the switch, for example under `cycleLock`. Then no fallback event can land after the re-assertion.
- **Docs.** Update the "never changes the status when it switches" line in `docs/lifecycle.md` and the `fromAcquireAsync` scaladoc.
- **Regression tests.** Turn the BUG scenarios above into regression tests that expect Ready / READY.

The investigation record, report and persistent record (`investigation.md`, `confirmation.md`, `issue.json`) are in `confirmation/MC-6/`; `issue.json` passed `specular findings validate`. The run logs are `repro/MC-6.run1-jdk17.log`, `repro/MC-6.run2-jdk21.log` and `repro/MC-6.run3-jdk21.log`.
