# MC-7

Status: REPRODUCED
Run: zof-lane-1

The repro is done and the bug reproduces deterministically at Level 1 (a timing hold only). The finding record, `confirmation/MC-7/issue.json`, passes `specular findings … validate` (`"valid": true`). I removed two spec-file dependencies from it whose names I had guessed and never checked. Everything else was written and run earlier in this session.

# MC-7: A fallback event that passed the identity check before `switchTo` is applied after the stack's events

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/ManagedProvider.scala:423

Files:
- **Repro spec and runner:** `repro/test_bugMC-7_fallback_straggler_after_switch.scala` and `.sh`, run twice: `repro/MC-7.run1.log` and `repro/MC-7.run2.log`.
- **Write-ups:** `confirmation/MC-7/investigation.md`, `confirmation/MC-7/confirmation.md`, `confirmation/MC-7/issue.json`.

The worktree is back to its prior state: the runner deletes its copy of the spec on exit.

## Description

`fromAcquireAsync` serves the fallback through a switchable `ManagedProvider`. Once the real provider is initialized, it flips the wrapper to the composed stack.

1. **The callback isn't ordered against the flip.** The wrapper forwards a delegate's events through a callback (`ManagedProvider.scala:422-431`). The callback checks `current.get() eq provider` (`:423`) and then puts the event on the lane, the wrapper's single-thread queue that re-emits events in order (`:429-430`). It runs on the delegate's emitter thread and doesn't take `cycleLock`, so it isn't ordered against the flip `switchTo` does under `cycleLock` (`:106-114`).
2. **A late fallback event lands behind the stack's events.** If a fallback event passes the check just before the flip, it can still be queued just after it, behind the stack's own events.
3. **It goes out under the stack's name.** The lane emits it through the wrapper, and the SDK stamps it with the wrapper's current name, which is now the stack's (`multiprovider`, `:444`). The bridge's identity guard accepts it (`EventBridge.scala:122-123, 187-192, 491-497`) and applies the provider state the SDK recorded from it.
4. **The existing guard can't catch it.** Renaming before the flip (`FeatureFlagsLive.scala:1084-1094`) only drops a straggler whose SDK handler runs between the rename and the flip. Here the wrapper itself puts the stack's name on the fallback's event.

**Result:** after the swap ends:
- `providerStatus` reports the fallback's `Error` (or `Stale`) while the stack is READY and answering evaluations.
- `on(Error)` handlers get the fallback's error labelled with the stack's name.
- The default stack only re-emits when its own status changes, so its later READYs don't fix the status.

## Trigger scenario

1. `FeatureFlags.fromAcquireAsync(acquire, fallback, config)` with the default composition serves fallback `x`. Status is `Ready`.
2. `x` emits `PROVIDER_ERROR` on its emitter thread. The callback passes `current eq x` (`:423`), and the thread is paused before `currentLane.enqueue` (`:430`). Counterexample (CE) states 3-4.
3. The background fiber initializes `c = LongAwareMultiProvider(real, fresh fallback)`, renames, and `switchTo(c)` flips `current` (CE 5). The fallback is then shut down.
4. The stack emits: its real provider goes STALE and recovers, so the chain emits STALE, then READY.
   - Both pass `current eq c` and go through the lane stamped `multiprovider`.
   - Status goes `Stale`, then `Ready` (CE 6-8, 10-11).
5. `x`'s callback resumes and queues its ERROR behind them (CE 9).
   - The SDK stamps it `multiprovider` and sets the provider's state to ERROR.
   - The bridge accepts it and applies `Error` (CE 12-13, `strag = TRUE`).
6. `AcquireStatus` is Live, and the stack is READY, serving, and its last event was READY. `providerStatus` is still `Error`, and stays `Error` when the stack's provider reports READY again.

The CE's straggler is a READY behind the stack's READY, which has no visible effect. ERROR and STALE are the variants that do harm, and they go through the same line (`:430`). The repro uses ERROR.

## Developer intent

- **`ManagedProvider.scala:100-102` (`switchTo`):** "`next`'s events are forwarded from now on and the replaced delegate's are dropped and detached."
- **`ManagedProvider.scala:418`:** "Events from a provider this wrapper has switched away from are dropped."
- **`ManagedProvider.scala:41-43`:** events go through the lane "so the slot's state follows the order in which the wrapper received the events."
- **`FeatureFlagsLive.scala:1085-1087`:** "Renaming first drops a straggler event from the old delegate rather than one from `next`." The developers knew about stragglers and about the stamping, and relied on renaming first.
- **`CHANGELOG.md:295-296` (#825):** "A straggler from the `fromAcquireAsync` fallback after the switch is not published either." The stated limits (no name, same name, unknown installed name) don't apply here.
- **Existing test:** `ReplacedProviderEventsSpec` ("a straggler of the fromAcquireAsync fallback is not delivered after the switch") injects an event already stamped `fallback`. It never exercises the real path from the fallback's emitter through the callback, the lane and the SDK's stamping.
- **Prior reports:** none. I searched the issue tracker and git history, including recently merged and closed PRs. Related but different:
  - Issues #820, #825, #766, #1124-#1130, #1096-#1102, #1106-#1111.
  - PRs #709, #758, #878.

## Reproduction result

**Setup:**
- **Command:** `repro/test_bugMC-7_fallback_straggler_after_switch.sh`. It copies the spec into `core`'s tests and runs `sbt -batch "core/testOnly zio.openfeature.ReproMC7FallbackStragglerSpec"` under `timeout 1500`.
- **Versions:** `ed72250`, JDK 21.0.5, Scala 3.3.9, OpenFeature SDK 1.23.0.
- **API used:** instances are built through the public `fromAcquireAsync` (isolated API, default composition), with `EventProvider`s that emit on cue. No main code changed and no instrumentation added.

**Level 0, no timing help, 140 runs (40 + 100):**
- The full inversion never happened: 0 of 140 swaps ended with a status other than `Ready` after the stack's READY.
- The stamping half did show without any help, in 139 of 140 runs. 5,875 + 8,151 fallback ERRORs reached `on(Error)` handlers named `multiprovider` after the switch, which breaks #825's promise.

**Level 1, timing hold only:**
- **How the hold works:** the fallback's ERROR details block on their first `getMessage`. The callback makes that call at `:426`, after the check (`:423`) and before the queueing (`:430`). This is equivalent to the thread being descheduled at that point.
- **Result:** the failure happened in both runs.

Run 1 (`repro/MC-7.run1.log`):
```
+ ReproMC7FallbackStragglerSpec
[MC-7] L0 iterations: 40; fallback ERRORs emitted: 292144; runs where the stack's STALE showed in the status: 40; of those, swaps that ended with the status not Ready after the stack's READY: 0 (final statuses: Ready=40)
[MC-7] L0 fallback ERRORs published to on(Error) handlers under the stack's name 'multiprovider': 5875, in 39 of 40 runs (a lower bound: the event hub is sliding)
  + Level 0: black-box bursts around the switch
[MC-7] L1 status at start, serving the fallback: Ready
[MC-7] L1 fallback ERROR passed the wrapper's identity check `current eq fallback` (callback reached the message read on thread 'openfeature-event-emitter-thread-1'): true
[MC-7] L1 status before the switch: Ready
[MC-7] L1 switch flipped to the stack and is shutting the fallback down: true; evaluation now answered by the stack (real=true, fallback=false): true
[MC-7] L1 stack emitted STALE (seen: true) then READY (seen: true); status now: Ready
[MC-7] L1 releasing the fallback's checked ERROR; its callback now enqueues it behind the stack's events
[MC-7] L1 fallback's ERROR published to on(Error) handlers under the name: multiprovider
[MC-7] L1 swap ended (AcquireStatus Live): true
[MC-7] L1 FINAL providerStatus: Error; the stack's own state: READY; evaluation still served by the stack: true
[MC-7] L1 status after the stack's real provider reports READY again: Error
[MC-7] L1 hold: released by the test
[MC-7] L1 events delivered to the instance's handlers, in order: Ready(fallback) -> Stale(multiprovider: real provider stale) -> Ready(multiprovider) -> Error(multiprovider: fallback error emitted before the switch)
  + Level 1: a fallback ERROR checked before the flip is applied after the stack's events
[MC-7] CONTROL status at start, serving the fallback: Ready
[MC-7] CONTROL fallback ERROR passed the wrapper's identity check `current eq fallback` (callback reached the message read on thread 'openfeature-event-emitter-thread-1'): true
[MC-7] CONTROL control: hold released before the switch; the fallback's ERROR is applied in order
[MC-7] CONTROL status before the switch: Error
[MC-7] CONTROL switch flipped to the stack and is shutting the fallback down: true; evaluation now answered by the stack (real=true, fallback=false): true
[MC-7] CONTROL stack emitted STALE (seen: true) then READY (seen: true); status now: Ready
[MC-7] CONTROL fallback's ERROR published to on(Error) handlers under the name: fallback
[MC-7] CONTROL swap ended (AcquireStatus Live): true
[MC-7] CONTROL FINAL providerStatus: Ready; the stack's own state: READY; evaluation still served by the stack: true
[MC-7] CONTROL status after the stack's real provider reports READY again: Ready
[MC-7] CONTROL hold: released by the test
[MC-7] CONTROL events delivered to the instance's handlers, in order: Ready(fallback) -> Error(fallback: fallback error emitted before the switch) -> Stale(multiprovider: real provider stale) -> Ready(multiprovider)
  + Control: the same ERROR applied in order, before the switch, leaves the stack's READY last
3 tests passed. 0 tests failed. 0 tests ignored.
```

Run 2 (`repro/MC-7.run2.log`, `MC7_L0_ITERS=100`), excerpt:
```
[MC-7] L0 iterations: 100; fallback ERRORs emitted: 1192422; runs where the stack's STALE showed in the status: 100; of those, swaps that ended with the status not Ready after the stack's READY: 0 (final statuses: Ready=100)
[MC-7] L0 fallback ERRORs published to on(Error) handlers under the stack's name 'multiprovider': 8151, in 100 of 100 runs (a lower bound: the event hub is sliding)
[MC-7] L1 FINAL providerStatus: Error; the stack's own state: READY; evaluation still served by the stack: true
[MC-7] L1 status after the stack's real provider reports READY again: Error
[MC-7] L1 events delivered to the instance's handlers, in order: Ready(fallback) -> Stale(multiprovider: real provider stale) -> Ready(multiprovider) -> Error(multiprovider: fallback error emitted before the switch)
[MC-7] CONTROL FINAL providerStatus: Ready; the stack's own state: READY; evaluation still served by the stack: true
3 tests passed. 0 tests failed. 0 tests ignored.
```

**The lines that show the bug:**
- `L1 FINAL providerStatus: Error; the stack's own state: READY`.
- It is still `Error` after the stack's provider reports READY again.
- `Error(multiprovider: fallback error emitted before the switch)` arrives after `Ready(multiprovider)`.

**The control:** the same ERROR, delivered in order, is labelled `fallback`, and the final status is `Ready`.

**Match with the counterexample:** same order of steps (check before the flip, the flip, the stack's events applied first, the fallback's event queued behind them and stamped with the stack's name). Same invariant (`NoStragglerAfterSwitch`). Same code (`ManagedProvider.scala:423-430` racing `:106-114`, with `:444` supplying the name).

## Recommendation

1. **Close the inversion.** In `attachEvents`' callback, do the `current eq provider` check and `currentLane.enqueue` together under `cycleLock`, the lock the flip already holds. `enqueue` only hands the event to the lane's single-thread executor (`OrderedEmitter.scala:45-49`); it never blocks and never takes the API's lock. So the lock is held briefly and creates no new lock-ordering risk. Every old-delegate event then enters the lane before the flip, and every event from `next` after it.
2. **Close the stamping half.** An old-delegate event that is already in the lane at the flip is still handed to the SDK afterwards, which stamps it with `next`'s name (`:444`). Level 0 shows this happening without any timing help. Two ways to fix it:
   - The flip waits, with a bound, until the lane has emitted everything queued before it. For example, the switch queues a marker and waits for it outside `cycleLock` and the API's lock.
   - Lane entries carry their source delegate, and the lane drops entries whose delegate is no longer current, decided in the same step as the flip.
3. **Replace the straggler test** in `ReplacedProviderEventsSpec` with one that exercises the real path: this spec's Level 1 scenario, asserting `providerStatus == Ready` and no `Error(multiprovider: <fallback's message>)` once the swap has ended.
4. **Model the switch in `formal/lane`**, with two delegates, the check and the enqueue as separate steps, and `NoStragglerAfterSwitch`. That way the fix is model-checked against this counterexample.

## Checks before REPRODUCED

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 1 alone.
   - It uses the public `fromAcquireAsync`, and providers that emit through the SDK's own `emitProviderError`/`Stale`/`Ready`.
   - The only help is a timing hold at `ManagedProvider.scala:426`, between the check and the queueing, equivalent to the thread being descheduled there. No library code changed.
   - Level 0 never produced the full inversion (0/140), but showed the stamping half in 139/140 runs.
2. **Real-API sequence for Level 2/3:** not needed, since Level 1 was enough. The mapping to CE steps is in the Reproduction result above.
3. **Who sees the wrong outcome:**
   - `FeatureFlags.providerStatus` (`FeatureFlagsLive.scala:292-293`) returns `Error` while the stack is READY and serving.
   - `FeatureFlagsAdmin.on(ProviderEventType.Error, …)` (`FeatureFlagsAdmin.scala:49` → `EventBridge.scala:446-461`, published at `EventBridge.scala:187-192`) receives `Error(multiprovider: fallback error emitted before the switch)`. `onProviderError` (`FeatureFlagsAdmin.scala:37` → `EventBridge.scala:420`) is fed by the same subscription.
   - Evaluations are not blocked: `Error` doesn't stop evaluations (`Evaluator.scala:81-82`).
4. **Permanent or masked?** It lasts and does not fix itself. It survives `AcquireStatus` Live and the stack's provider reporting READY again.
   - **Why it lasts:** `LongAwareMultiProvider.onChildEvent` re-emits only when the chain's status changes. The switch path (`constructAndSwitch` → `switchProvider`) never re-reads the provider state. That re-read (`reconcileRegistration`) only runs on `setProvider` swaps (`FeatureFlagsLive.scala:912-923`) and in `buildAsync` (`FeatureFlagsFactories.scala:521`), and this path uses neither.
   - **What clears it:** only a later change in the stack's status, or a new `setProvider`. Nothing masks it.
