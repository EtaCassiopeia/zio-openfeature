# MC-4

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-4: A chain shut down while `initialize()` is attaching its members keeps their event channels

- **Source**: MC (`spec/output/MC_hunt_s1_attaching_fail.AttachmentHeldOrReleased.out`, 28 states)
- **Novelty**: NEW
- **Status**: REPRODUCED at Level 0
- **Severity**: Medium
- **Location**: `core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:96` (channel taken here, recorded at `:100`, skipped by the detach pass at `:148`, later `shutdown()` calls absorbed at `:129`)

## Description

The attach loop in `initialize` takes a member's event channel (`:96`) and records it (`:100`) in two steps, and never checks whether the chain was shut down meanwhile. The single detach pass of a concurrent `shutdown()` skips any member that is not recorded yet, and the loop then records or attaches it.

Nothing releases that channel afterwards. If a member fails, the SDK's `initialize` calls the chain's own `shutdown()`, but `:129` absorbs it because the flag is already set. The comment at `:110` ("the SDK's initialize calls `shutdown()`, which detaches") does not hold in this case.

The application cannot use those providers normally again:
- **A provider used on its own:** building a flags layer on it fails with "Provider X is already attached."
- **A new chain over the same providers:** it starts, but gets no events from them. Its status stays `Ready` while a member is in error, error handlers do not run, and a `CachingProvider` keeps serving the old value of a changed flag.

## Trigger scenario

1. The application registers a chain with `api.setProvider(chain)`. The SDK runs `chain.initialize` on its thread pool.
2. `initialize` clears the shutdown flag (`:82`) and enters the attach loop.
3. `api.shutdown()` runs `chain.shutdown()` as another task of the same pool. The SDK does not order the two.
4. The detach pass finds members not recorded yet and skips them. The loop then records or attaches them.
5. Both calls return, and the channels stay held. The application starts again on the same providers.

It also happens through the library's layers, when a scope closes while the flags layer is being built.

| Case | Channels left held |
|---|---|
| Register with the SDK and shut down at once, fresh JVM | 39 of 40 (`InMemoryProvider`), 40 of 40 (a member fails) |
| The same, repeated in one JVM | 160 of 34,030 and 146 of 30,710 |
| Library layers, one attempt in a fresh JVM | 0 of 60 |
| Library layers, repeated in one JVM | first hit after 451 to 3,971 starts |

So it is close to certain for an immediate shutdown after SDK registration, and rare through the layers.

## Developer intent

- **Tests state the contract:** `LongAwareMultiProviderSpec.scala:451` "chain shutdown releases every child it attached" and `:458` "a failed chain initialize releases the children it attached". No test overlaps the two calls.
- **PR #614**, which added the loop, says "`shutdown` detaches the members" and "Nothing is re-emitted during init or after shutdown".
- **The once-per-initialization guard (#817)** is explained by the SDK's own `shutdown()` coming first. An owner's `shutdown()` arriving first is not mentioned.
- **`docs/providers.md:197-199`** lets a member's channel stay with something else that holds it. That describes a live holder, not a chain that was shut down.
- **Prior reports:** I searched issues and pull requests, open and closed, and the file's history up to upstream `main`. Nothing describes this defect. The nearest are different: #602/#614, #941/#958, #1013/#1018 and #1125. #1083 is a planning issue that notes nothing checks this race, and reports no defect.

## Reproduction result

**PASS: triggered at Level 0.** Level 1 was used only to compare with the counterexample's order. Levels 2 and 3 were not needed. The tests describe today's behaviour, so they pass while the defect exists.

Command, run from `.specular-output` through the project's own build:

```
bash repro/test_bugMC-4_held_channels.sh
```

Output, grouped by test with some lines left out (full log in `repro/test_bugMC-4_held_channels.log`):

```
checkout eefde76bf9763156f7d21403e4ce62bcc88513c2, openjdk version "21.0.5" 2024-10-15 LTS
[L0 SDK, m1 fails] start 1 was stopped; still held by the chain that was shut down: m1, m2
[L0 SDK, m1 fails] next start, using m2: built on it alone: failed, Provider m2 is already attached.; in a new chain: its flag, changed to false, reads true; status after its error is Ready; error handler runs: 0
[L0 SDK, m1 fails] as documented:        built on it alone: Ready; in a new chain: its flag, changed to false, reads false; status after its error is Error; error handler runs: 1
[L0 direct, m1 fails] 36825 rounds: 760 left a channel held that another shutdown() did not release (not counted: 0 it did release)
[L0 direct, InMemoryProvider] 40460 rounds: 588 left a channel held that another shutdown() did not release (not counted: 5614 it did release)
[L0 direct, InMemoryProvider] a flags layer on such a member: Left(Provider InMemoryProvider is already attached.)
[L1 counterexample] initialize(): m1's channel is taken, not recorded yet
[L1 counterexample] shutdown(): returned; m2.shutdown() calls: 1
[L1 counterexample] initialize(): threw Some(java.lang.RuntimeException: m1: no route to host); m2.shutdown() calls: 1
[L1 counterexample] (m1, m2) held after both returned: (true,true)
[L1 counterexample] (m1, m2) held 20 s, a GC and another shutdown() later: (true,true)
[L1 counterexample] (m1, m2) held after the same chain ran initialize() and shutdown() again: (false,false)
[L1 second counterexample] the API has shut down, m1 reports an error: the API's error handler runs for List(multiprovider)
[L1 second counterexample] the same without the overlap: it runs for List()
[control] started, then closed; held: none; next start, using m2: built on it alone: Ready; in a new chain: its flag, changed to false, reads false; status after its error is Error; error handler runs: 1
7 tests passed. 0 tests failed. 0 tests ignored.
[L0 layers, m1 fails] start 451 was stopped; still held by the chain that was shut down: m1, m2
[L0 layers, m1 fails] next start, using m2: built on it alone: failed, Provider m2 is already attached.; in a new chain: its flag, changed to false, reads true; status after its error is Ready; error handler runs: 0
[L0 layers, all succeed] start 1465 was stopped; still held by the chain that was shut down: m2
2 tests passed. 0 tests failed. 0 tests ignored.
```

- **What shows the bug:** the `[L0 SDK, m1 fails]` lines. The "next start" line is what happens; the "as documented" line is what should.
- **Stability:** a second run through the build also passed 7 + 2. In an earlier version, the two layered tests shared a JVM with the direct loops and once found no overlap within 90 s. They now run in their own JVM and have passed every time there.
- **Same bug as the counterexample:** same invariant and same code path. One difference is that in the Level 1 test the detach pass checks member 2 before the loop reaches it. In the counterexample member 2 is taken but not yet recorded. The same check at `:148` skips both.
- **Cause check:** with the fix below, all 8 tests that describe the defect fail and the control passes. Fresh JVMs left nothing held in 40 of 40 attempts.

**Checklist**

1. **Level 0 or 1 alone?** Yes, Level 0 alone: public calls only, with nothing delayed.
2. **Level 2 or 3 pre-condition?** Not applicable; neither was used.
3. **Which real caller sees a wrong outcome?**
   - `FeatureFlags.fromProvider(member)` fails to build: `FeatureFlagsFactories.scala:268` → `Bound.scala:73` → `ManagedProvider.scala:642`.
   - A new chain swallows the refusal at `LongAwareMultiProvider.scala:98`. `providerStatus` and `onProviderError` then miss the member's error, and the cache clear at `CachingProvider.scala:186` never runs.
4. **Permanent?** Yes. The channels are still held after 20 s, a GC and another `shutdown()`, and the SDK's `detach()` is package-private.
   - Only `initialize()` followed by `shutdown()` on the same chain object releases them.
   - `ManagedProvider.scala:506` cancels an `initialize()` that has not started, which makes the bug rarer but repairs nothing.
   - `ManagedProvider.scala:532` hides re-emitted events in instances the library builds, but does not free the channels.

## Recommendation

Check the flag again after recording the attachment:

```diff
           if (attached) {
             attachedTo(i).set(true)
             attachedNow += i
+            // A shutdown() whose detach pass ran before this member was recorded has not released it.
+            if (shutDown.get()) detach(i)
           }
```

`shutdown()` sets the flag and then reads each record, while the loop writes the record and then reads the flag. At least one side therefore always sees the other, and the compare-and-set in `detach` lets only one of them release the channel. No lock is needed.

I ran this only as a variant class; the checkout is unchanged. `LongAwareMultiProviderSpec` (36), `MultiProviderEventsSpec` (10) and `AcquireOwnershipSpec` (38) pass with it.

- Correct the comment at `:110`.
- Add the three Level 1 tests as regression tests, with their expectations reversed.
- This does not stop an overtaken `initialize()` from going on to start the members, which is a separate question.
