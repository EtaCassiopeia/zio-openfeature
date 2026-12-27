# MC-8

Status: REPRODUCED
Run: zof-multiprovider-1

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:178

## Description

When a member's event changes the chain's status, `onChildEvent` updates the status under `lock` (`LongAwareMultiProvider.scala:166-177`). It emits the event afterwards, outside the lock, on the chain's own thread pool (`:178-181`).

Nothing ties that emission to the cycle that decided it. Neither `shutdown()` (`:128-136`) nor the next `initialize` (`:81-119`) waits for it or drops it. `:179-180` also discards the `Awaitable`, so a member that waits for its own emission can't tell that the chain's is still on its way.

The chain's owner can therefore receive a status from a cycle that is over:

- **After a failed `setProvider`:** the library initializes the chain again with no `shutdown()` in between (`FeatureFlagsLive.scala:345-364`). The old status arrives last, and the application stays `Error` or `Fatal` on a READY chain.
- **After `shutdown()`:** the owner gets an ERROR while `getState` is NOT_READY. For a chain registered with the library, `ManagedProvider` drops it.
- **A chain inside a chain:** the outer chain takes the inner one's old event as current, even after a swap away and back.

## Trigger scenario

1. An application runs on `FeatureFlags.multiProvider(List(a, b))`.
2. `setProvider(other)` fails because `other` cannot initialize.
3. Just before the rollback initializes the chain again, `a` reports an error. The chain changes its status and hands the event to its emitter.
4. The rollback's `initialize` returns, and the chain and its members are READY.
5. The old event is delivered.

The event must arrive after that `initialize` has returned, so the members' second `initialize` has to be quick. `OptimizelyFeatureProvider`'s is a no-op, for example. If it takes longer, the SDK's READY usually comes last and hides the old status.

## Developer intent

The maintainers treat this outcome as a defect:

- PR #614, which added the events: "Nothing is re-emitted during init or after shutdown."
- `FeatureFlagsLive.scala:338-339`: "A state it reported before the re-registration, still on its way to the SDK, is dropped: the re-initialization supersedes it."
- `CHANGELOG.md:71-75` (#1140) describes the same symptom, "so the provider stayed `Error`", and fixes it in the wrapper only.

Leaving the chain's emitter open is deliberate (`:124-126`, #941, PR #958). Neither the comment nor the PR mentions emissions still in flight. The "best-effort" note at `:150-151` is about the order between two members' changes, not about events that outlive their cycle.

**Known status:** I searched issues and PRs up to #1179, open and closed. #1138 and #1140 are the nearest; both are in the wrapper and fixed at this revision. No report describes this mechanism in the chain.

## Reproduction result

Reproduced at Level 0 with nothing held, on unmodified code at `eefde76b`. From `.specular-output`:

`bash repro/test_bugMC-8_late_reemission.sh`

```
  == level 0, chain alone: member.emit(ERROR).await(); chain.shutdown()
    chain of 1: 8000 rounds: 5155 received before the call returned, 2845 after it, with getState = NOT_READY (2845)
    control, the member without a chain: 8000 rounds: 8000 received before the call returned, 0 after it
  == level 0, chain alone: member.emit(ERROR).await(); chain.initialize(ctx)
    chain of 1: 16000 rounds: 15984 received before the call returned, 16 after it, with getState = READY (16)
  == level 0, FeatureFlags on a chain of 2, Fatal: 1255 failed swaps, 8 applications at a time
    489 reports made before the provider's next initialize() began, which is 194 us (median) after the failure
      the event reached the library after that initialize() had begun (MC-8): 143 (29.2 %)
        the member had already waited for its own emission: 12
        still so 1 s later, and the /ready probe is false: 143
    e.g. the new provider fails +0 us, the member reports Fatal +130 us and is done waiting +361 us, the next initialize() begins +370 us, the event reaches the library +385 us; 1 s later providerStatus=Fatal  SDK client state=FATAL  chain.getState=READY  boolean(flag)=failed(ProviderFatal)
11 tests passed. 0 tests failed. 0 tests ignored.
```

**Expected:** after the rollback, `providerStatus=Ready` and `boolean(flag)=true`.
**Actual:** the "e.g." line shows `Fatal` and failing evaluations while the chain is READY.

**Same bug as the counterexample.** At Level 1, one thread is delayed inside the chain's `emit`:

```
     3     20132 us [zio-default-blocking-1] its emission is held at emit(EventProvider.java:109) <- onChildEvent$$anonfun$2(LongAwareMultiProvider.scala:179) <- onChildEvent(LongAwareMultiProvider.scala:178) <- $anonfun$1(LongAwareMultiProvider.scala:96) <- lambda$emit$0(EventProvider.java:117)
     4     22362 us [zio-default-blocking-1] shutdown() has returned; chain.getState=NOT_READY; the owner has received nothing: true
     5     22739 us [openfeature-event-emitter-thread-1] the owner receives PROVIDER_ERROR; chain.getState=NOT_READY
```

These are states 32-34 of the `NoDeliveryAfterShutdown` trace. The same replay with a second `initialize` matches the `LastEventMatchesState` trace.

**Cause check.** I ran the same tests with only `LongAwareMultiProvider` changed (`fix-sketch.patch`, since reverted). The table counts reports that left the application wrong on a READY provider:

| Case | Unmodified | Chain changed |
|:--|--:|--:|
| Chain, `Error` | 79 of 371 | 0 of 2371 |
| Chain, `Fatal` | 143 of 489 | 0 of 1803 |
| Chain, member takes 5 ms to initialize again | 1 of 417 | 0 of 318 |
| Control: the member without a chain | 40 of 197 | 40 of 60 |

### Checklist

1. **Level 0 or 1 alone:** yes, Level 0.
2. **Level 2 or 3:** not used.
3. **Who observes it:**
   - `providerStatus` (`FeatureFlagsLive.scala:302-303`).
   - Every evaluation when `Fatal` (`internal/Evaluator.scala:79-81`).
   - The documented `/ready` probe (`examples/docs/src/main/scala-3/snippets/Lifecycle.scala:9-12`).
4. **Permanent or masked:** permanent after a failed swap.
   - `Error` lasts until the chain's own status changes again or `setProvider` is called.
   - `Fatal` lasts until `setProvider`. It stayed even after the member had failed and recovered.
   - It is masked only for a non-nested registered chain after `shutdown()`, where `ManagedProvider` dropped the late event in the test.

### Limits

- **Not production rates:** the test placed each report within 600 µs of the failure, with members that initialize instantly. With one application at a time it was 9 of 92 (`Error`) and 17 of 105 (`Fatal`).
- **Chain inside a chain:** shown only with the emission held (0 of 19,015 rounds otherwise).
- **Which providers:** the shipped ones emit only STALE and READY, so `Error` and `Fatal` need another vendor's provider. A late STALE left the application `Stale`, also shown only with the emission held.
- **Separate gap:** the control row is not this bug. `ManagedProvider` stamps an event's registration when it arrives (`:656-657`), so a provider without a chain can end up in the same state.
- **After the logged run:** I changed only header comments in the test and its script.

## Recommendation

Give each chain cycle its own `OrderedEmitter`, and have `initialize` and `shutdown()` close it. Closing drops what has not been handed over and waits up to 3 s for an emission already on its way, the same bound the SDK and `ManagedProvider` use. Keep the chain's emitter open, as #941 needs.

`confirmation/MC-8/fix-sketch.patch` does this in 35 changed lines. The 92 tests in the specs that own the chain pass with it. The cost is that `initialize` or `shutdown()` can block for up to 3 s if an emission is stuck.

Tests to add:

- **`LongAwareMultiProviderSpec`:** a status taken before `shutdown()`, or before the next `initialize`, is not delivered after that call returns.
- **`MultiProviderEventsSpec`:** the application is `Ready` after a failed swap with a late event, and after a swap away and back with a chain inside a chain.

The `ManagedProvider` gap needs its own issue. With the patch, 10 of 2371 reports still left the application in `Error` because the event reached the library before the chain's reset had finished.
