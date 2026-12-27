# MC-3

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-3: a `shutdown()` just before the chain's first statement does not count

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:82 (also `:129`, and `ManagedProvider.scala:552`, `:592`, `:505-506` in the same directory)
- **Severity**: Low (filed as Medium). The harm is real and permanent, but the gap was met only about once in 100,000 rounds aimed at it.
- **Escalation level**: 0, through the public API with no hook. Level 1 makes it deterministic.

## Description
"The chain" is `LongAwareMultiProvider`, which `FeatureFlags.multiProvider` returns. "The wrapper" is `ManagedProvider`, which the library registers with the SDK in its place.

The wrapper marks an `initialize()` as entered under its lock (`:552`), then calls the chain after releasing it (`:592`). The chain's first statement clears its `shutDown` flag (`:82`). A `shutdown()` that lands between the two is lost:
- **Chain initialized again:** the flag is still set from the previous cycle, so the chain absorbs the shutdown (`:129`) and then comes up.
- **First use:** the shutdown reaches the members before they are initialized, and the reset erases it. The chain then comes up. If a member fails instead, every member is shut down a second time.

The wrapper doesn't cancel the call, because it only cancels calls that have not entered (`:505-506`).

## Trigger scenario
- **Level 0:** an async layer on the global API is starting, and the application calls `OpenFeatureAPI.getInstance().shutdown()` from another thread.
- **A (Level 1):** `getClient` fails because a member can't connect. The application retries, and closes the registry just as the retry enters the wrapper.
- **B (Level 1):** a layer is released while its first `initialize()` starts.
- **C (Level 1):** as B, but a member fails.

## Developer intent
**Evidence that this is a defect:**
- `ManagedProvider.scala:452-455`: "the provider is never initialized after its shutdown."
- `docs/providers.md:81`: "Shutting the OpenFeature API down stops every provider registered on it."
- #1083 (open) expects that "a member's `shutdown` never precedes its own `initialize` returning without that member being shut down again". It asks about a shutdown "before :81" (now line 82) but reports no defect.

**Evidence that it is accepted:**
- #1055 says a shutdown during a *running* call "stays as it is".
- `QueuedCallCancelSpec.scala:107-125` pins the outcome of this same gap for a plain provider: one `initialize()`, one `shutdown()`.

In the gap, the wrapper counts the call as running, but the provider has not seen it yet.

**Prior reports:** none in issues, PRs (including recently merged ones) or the archived write-ups. #1055 and #1109 cover shutdowns that arrive before the call enters. The gap is unchanged on `main`.

**`InitFails` assumption (`formal/acquire/README.md:41`):** it does not hold when the owner's shutdown comes before the reset. I showed that through the wrapper, not through `fromAcquireAsync`.

## Reproduction result
The tests pass when the defect shows.

**Level 0, public API only**
```
JAVA_HOME=<jdk 21> MC3_RACE_SECONDS=180 repro/test_bugMC-3_shutdown_before_reset.sh -t "the global API shut down"

[MC-3 level 0] public API, an async layer on the global API and OpenFeatureAPI.getInstance().shutdown(): 752758 rounds
[MC-3 level 0]   294 refused: the shutdown came before the call entered
[MC-3 level 0]   38913 down at the end
[MC-3 level 0]   713542 left up by a shutdown that came after the chain's reset: not this finding
[MC-3 level 0]   9 THIS FINDING: the shutdown came between the two
[MC-3 level 0]   BUG TRIGGERED with no hook, round 225176:
[MC-3 level 0]           0.0 us  application: calls OpenFeatureAPI.getInstance().shutdown()  [mc3-application]
[MC-3 level 0]          97.1 us  steady.shutdown()  [openfeature-provider-thread-2/multi-provider-shutdown-steady]
[MC-3 level 0]         133.0 us  flaky.shutdown()  [openfeature-provider-thread-2/multi-provider-shutdown-flaky]
[MC-3 level 0]         169.6 us  steady.initialize()  [pool-225094-thread-1]
[MC-3 level 0]         201.3 us  flaky.initialize()  [pool-225094-thread-2]
[MC-3 level 0]         299.6 us  application: that shutdown() has returned  [mc3-application]
[MC-3 level 0]         312.3 us  application: the layer is released, too  [ZScheduler-Worker-0]
[MC-3 level 0]     then: chain READY, steady UP, flaky UP
[MC-3 level 0]     128.2 s later: chain READY, steady UP, flaky UP
[MC-3 level 0]     another shutdown() of the wrapper reaches the members: false; one of the chain itself: true
1 tests passed. 0 tests failed. 0 tests ignored.
```
The last three `[MC-3 level 0]` lines show the bug: the shutdown has returned, yet both members are still up two minutes later.

**Level 1, calling thread held at the library's own probe point `InitEntered`**
```
JAVA_HOME=<jdk 21> repro/test_bugMC-3_shutdown_before_reset.sh

[MC-3 A]     90.29 ms  application: the registry has closed  [ZScheduler-Worker-3]
[MC-3 A]     90.59 ms      >> -- the thread held at InitEntered runs on --
[MC-3 A]     90.93 ms  steady.initialize(): its poller starts  [pool-5-thread-1]
[MC-3 A]     90.98 ms  flaky.initialize(): its poller starts  [pool-5-thread-2]
[MC-3 A]  16100.82 ms      >> 16 s later: chain READY, 1192 polls so far
[MC-3 A]  16100.84 ms      >>   steady: initialize() x2, shutdown() x1, poller RUNNING, event channel HELD by the chain
[MC-3 A]  18133.25 ms      >> the new layer's status: Ready (expected: Stale)
[MC-3 B] BUG TRIGGERED: the layer is released, yet both members were initialized after their shutdown() and were still running 16 s later
[MC-3 C] BUG TRIGGERED: one initialize() of the chain and two shutdown() calls on every member; it ends down
11 tests passed. 0 tests failed. 0 tests ignored.
```
(Excerpt; the full logs are in `repro/`.)

**How often it happens with no hook**

| Race | Rounds | Hits |
|:--|--:|--:|
| Public API: global API shut down, 3-minute run | 752,758 | 9 |
| Public API: same race, 40 s run | 179,873 | 0 |
| Public API: registry retry and close | 25,639 | 0 |
| Public API: layer release | 13,075 | 0 |
| The wrapper's two calls (internal), first use | 28,021 | 4 |
| The wrapper's two calls (internal), chain initialized again | 12,585 | 13 |

**Expected behaviour, from the controls:** if the call is held one step earlier, it is refused and the members stay down. If the registry closes after its retry has succeeded, every member is shut down again.

**Match with the counterexamples:**
- `ReinitShutsDownAgain`, states 29-32 and 43-45, is A.
- `NoErasedShutdown` is B and the Level 0 hits.
- `ShutDownOncePerInit` is C. In the trace the two shutdowns overlap; in C the first has already returned.

### Checklist
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0 did, through the real public API. The registry and layer-release paths were shown only at Level 1.
2. **Was Level 2 or 3 used?** No. No state was injected and no library source was changed.
3. **Who observes the wrong outcome?** All of these were demonstrated:
   - the application calling `OpenFeatureAPI.shutdown()`;
   - the registry's close (`FeatureFlagRegistry.scala:111-115`);
   - the layer's release (`FeatureFlagsFactories.scala:68-93`);
   - a later layer on the same providers, which misses their events (`LongAwareMultiProvider.scala:91-98`).
4. **Is it permanent?** Yes. The state outlasted every library and SDK timeout, and the wrapper absorbs any further shutdown (`ManagedProvider.scala:509`). C is the exception: it ends down, so its only harm is the double shutdown.

## Recommendation
I have not tried this fix.
- **Fix the wrapper.** After `initialize()` returns normally, check under `cycleLock` whether the cycle was shut down since the call entered. If it was, shut the provider down once more. The chain can't fix this alone, because to it this looks like a legal `shutdown()` followed by `initialize()`.
- **Cover `fromAcquireAsync` too.** It calls the chain without a wrapper (`FeatureFlagsFactories.scala:822-823`, `:919-921`). I only read that path.
- **Decide what `QueuedCallCancelSpec.scala:107-125` should expect.** With this fix, its provider would be shut down twice.
- **Add A and B as regression tests**, with the expectations reversed.

**A more common neighbour:** a shutdown that arrives *after* line 82 left a member up or the chain READY in 95% of the three-minute race's rounds. That is a separate mechanism, which I only counted. The wrapper fix would not cover it, because the chain would absorb the second call.
