# MC-6

Status: REPRODUCED
Run: zof-multiprovider-1

MC-6 is real. Two ordinary, awaited `setProvider` calls are enough to trigger it, with no slow member and nothing held or delayed.

- **Source**: MC
- **Novelty**: NEW
- **Severity**: High
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:81
- **Reproduction test**: `repro/test_bugMC-6_rewrapped_chain_closed_by_old_shutdown.{sh,scala,log}`, reached at Level 0

## Description

`LongAwareMultiProvider.initialize` (:81-119) does not check whether an earlier `shutdown()` of the same chain is still running. The remaining steps of that call (:129-135) then act on the new cycle and shut down members it has just initialized. The swap succeeds and the status stays `Ready`, but reads fail or return the wrong value until the application installs the chain again.

The library already refuses this case, but only for the outermost provider object:
- **Swaps:** `refuseSwap` (`FeatureFlagsLive.scala:1005-1016`) looks the provider up by identity.
- **Builds:** `awaitEarlierShutDown` (`FeatureFlagsFactories.scala:232-242`) does the same.
- **The gap:** a chain inside a new `CachingProvider`, breaker or parent chain is a different object, so nothing is found.
- **`fromAcquireAsync`:** it has no check at all (`FeatureFlagsFactories.scala:823`, `ProviderRegistration.scala:813-821`).

The runs differ from the original finding in four ways:
- **The trigger is wider.** No slow member is needed when swapping.
- **The chain is not required.** A single provider re-wrapped in a new `CachingProvider` breaks the same way, so the guard's lookup is the shared cause. The chain adds lost member events.
- **The layer path is narrower.** A member's `shutdown()` must outlast both the SDK's 3 s wait and the interrupt that follows it.
- **One claim is unconfirmed.** I never saw the old call clear `running` on the new cycle; the chain read `READY` in every broken swap.

I did not test the re-check gap at `ManagedProvider.scala:543-559`. The #930 triage accepted that window for the outermost provider.

## Trigger scenario

1. An application keeps a chain and installs it inside a `CachingProvider`.
2. It calls `setProvider(other)`. This returns once `other` is ready, and the SDK runs the old `shutdown()` on its own executor.
3. It calls `setProvider(new CachingProvider(chain))`. The guard finds nothing, and the chain is initialized while the old `shutdown()` is still running.
4. The old call closes the members. The status stays `Ready` and no event is published.

Library callers that can overlap without the user breaking a documented rule:

| Path | What the old `shutdown()` must outlast |
|:--|:--|
| `setProvider` away and back | nothing; any overlap is enough |
| a layer released and built again (`fromProvider`, registry client) | the SDK's 3 s and its interrupt |
| `fromAcquireAsync` after a `fromProvider` layer | the same |
| `fromAcquireAsync` after its own layer | 18 s (from reading the code, not run) |

A rollback is not exposed, because it re-registers the same outer object. The registry path uses the same guard function and was not run separately.

## Developer intent

- **The harm is known and meant to be prevented.** `docs/design/lifecycle.md:34` says such a provider "is refused, not installed", because "the provider was closed by that call's return while the status read `Ready`". `docs/providers.md:376-392` states the same rule for swaps and builds.
- **Re-wrapping is the documented use.** `docs/extras.md:98-100` says of a used `CachingProvider`: "Wrap the delegate in a new one instead." The documented layer (`examples/docs/src/main/scala-3/snippets/Extras.scala:33-36`) does this on every build.
- **A second cycle is supported.** `LongAwareMultiProviderSpec.scala:509` tests a chain initialized again after `shutdown()`.
- **A caller cannot wait.** `FeatureFlagsAdmin` has no way to await a replaced provider's `shutdown()`. The docs only ask for that wait for providers registered directly with the Java API (`docs/providers.md:127-131`).
- **Prior reports cover only the outermost provider.** #890, #930 and #1102 were accepted and fixed (PRs #931, #957, #1119). A search of issues and recent PRs found no report for a chain or a wrapped provider.

## Reproduction result

Command, run from `.specular-output` against the unmodified checkout `eefde76b` on JDK 21 (about 30 s, exit 0):

```
repro/test_bugMC-6_rewrapped_chain_closed_by_old_shutdown.sh
```

The test uses only public API. A swap counts as broken when the status is `Ready` but a read fails or a member's events are lost.

| Test | Level | What runs | Result |
|:--|:--|:--|:--|
| L0a | 0 | chain re-wrapped in a new `CachingProvider` | 25 of 158 swaps broken |
| L0b | 0 | chain inside a new parent chain | 27 of 495 broken |
| L0c | 0 | one provider re-wrapped, no chain | 333 of 1,501 broken |
| L0d, control | 0 | chain installed directly | 0 of 2,083 broken |
| L1a | 1 | swap back while a member is in its `shutdown()` | 70 of 70 reads wrong |
| L1b | 1 | swap back before the old call has shut any member down | 70 of 70 wrong |
| L1c | 1 | documented caching layer released and built again | 70 of 70 wrong |
| L1d | 1 | `fromAcquireAsync` given the chain `fromProvider` refuses | 70 of 70 wrong |
| L1e, control | 1 | L1a with the chain installed directly | refused, 0 of 70 wrong |
| L1f, control | 1 | L1a with the old `shutdown()` finished first | 0 of 70 wrong |

Level 0, nothing held or delayed:

```
## BUG L0a: the chain re-wrapped in a new CachingProvider
   158 swaps away and back, 25 broken
      130  healthy
       13  status Ready, chain READY, 1 of 2 members shut down: reads fail
        9  status Ready, chain READY, 2 of 2 members shut down: reads fail
        3  status Ready, chain READY, members up: reads answer, a member's events are lost
        3  refused: Provider initialization failed: Provider multiprovider is already attached.
        3  (also: the swap away left every member running)
...
   the first "status Ready, chain READY, 2 of 2 members shut down: reads fail"
          0.000 ms  setProvider(maintenance) returned          [zio-default-blocking-3]
          0.194 ms  a.initialize() -> open                     [pool-313-thread-1]
          0.237 ms  b.initialize() -> open                     [pool-313-thread-2]
          0.330 ms  a.shutdown() -> closed                     [openfeature-provider-thread-2/multi-provider-shutdown-a]
          0.534 ms  setProvider(back) returned Right           [ZScheduler-Worker-2]
          0.690 ms  b.shutdown() -> closed                     [openfeature-provider-thread-2/multi-provider-shutdown-b]
          2.710 ms  Ready, boolean(a-flag-77) = Left(ProviderError) [ZScheduler-Worker-6]
          2.711 ms  Ready, boolean(b-flag-77) = Left(ProviderError) [ZScheduler-Worker-6]
```

The `a.shutdown()` and `b.shutdown()` lines after the two `initialize()` lines show the bug: the old call closes members the new cycle has just opened. Expected: the swap waits or is refused, or every read answers.

Level 1, the order in the cited counterexample:

```
## BUG L1b: swap back before the old call has shut any member down (ReadyMeansMembersUp)
...
      13.307 ms  old shutdown() is held in a.getMetadata()  [ZScheduler-Worker-9]
      17.405 ms  a.initialize() -> open                     [pool-3240-thread-1]
      17.626 ms  b.initialize() -> open                     [pool-3240-thread-2]
      21.997 ms  setProvider(back) returned Right: Ready, Right(true) [ZScheduler-Worker-4]
      22.621 ms  a.shutdown() -> closed                     [openfeature-provider-thread-1/multi-provider-shutdown-a]
      22.733 ms  b.shutdown() -> closed                     [openfeature-provider-thread-1/multi-provider-shutdown-b]
      24.138 ms  old shutdown() has returned: chain READY, a down, b down [ZScheduler-Worker-0]
   for 7 s after the old shutdown() returned, 70 of 70 reads are wrong:
      providerStatus    Ready
      boolean           Left(ProviderError: Provider error: provider 'a' is shut down)
      booleanOrDefault  false
      provider events   none
   swapped away and back once more, with no overlap: boolean = true
...
The rule was broken in 6 of 6 BUG tests and held in 3 of 3 CONTROL tests.
MC-6 is present.
```

In control L1e the library refused the same swap after 3,013 ms with "'multiprovider' is still shutting down from an earlier registration".

**Match with the counterexamples:**
- **L1b** follows `ReadyMeansMembersUp`, states 21-28, and ends in the violated state: chain `READY`, both members down. In the trace the old `shutdown()` precedes the first `initialize`; in the test it ends a full cycle. The steps that break the invariant are the same.
- **L1a** follows `NoSlowShutdownDownsNewCycle`, states 28-44, with the two members' names swapped.

## Recommendation

1. **Make the guard look inside wrappers.** Let the chain, `CachingProvider`, `CircuitBreakerProvider` and the other library wrappers expose what they wrap. `refuseSwap` and `awaitEarlierShutDown` can then wait for, or refuse, any inner provider that an earlier wrapper is still shutting down or owes a shutdown. I have not prototyped this.
2. **Also guard the chain itself.** Have `initialize` wait up to 3 s for its own running `shutdown()`, then fail. This also covers `fromAcquireAsync` and wrappers written by users.

The second change is not enough alone. In a trial on a separate copy of the class, L1a-L1d all passed, but quick swaps still broke (8 of 173 in L0a, 4 of 647 in L0b), because the old call can arrive after the check. The patch and its output are in `confirmation/MC-6/chain-only-fix/`.

Until this is fixed, applications should build a new chain with new members instead of re-wrapping a used one.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes. Level 0 did, through awaited public calls.
2. **Level 2/3 pre-condition?** Not applicable; neither was used.
3. **Who observes the wrong outcome?** Application code calling `FeatureFlags.boolean`, through `internal/ClientEvaluator.scala:143`.
   - Typed reads return `Left(ProviderError)` while `providerStatus` is `Ready`.
   - `booleanOrDefault` returns the default.
   - In L1c and L1d the fallback's `false` is served instead of `true`, with nothing logged.
4. **Is it permanent?** Nothing repaired it in the 7 s I watched, more than twice the library's 3 s wait. Another swap without an overlap did. `CachingProvider` can hide it only for keys it cached during the overlap, until their TTL expires.
