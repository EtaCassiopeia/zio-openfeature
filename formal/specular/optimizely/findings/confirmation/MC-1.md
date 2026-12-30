# MC-1

Status: REPRODUCED
Run: zof-optimizely-1

## Description

When a `shutdown()` overtakes a running `initialize()`, `OptimizelyFeatureProvider.initialize()` notices it at one of five places (lines 131, 160-163, 179-182, 196 and 207) and returns normally. The OpenFeature Java SDK takes a normal return as success (`FeatureProviderStateManager.java:30-31`). It records READY for a provider whose client is closed, runs the `PROVIDER_READY` handlers, and shuts down the provider that served before.

The SDK never initializes a registration that reads READY again, so the state is permanent. `FeatureFlags` reports `Ready` and the readiness probe passes, while every evaluation fails with `ProviderNotReady`.

## Trigger scenario

**The library does it by itself, in a registry:**
1. A `FeatureFlagRegistry` has an Optimizely provider as its default provider, and `initTimeout` is shorter than the provider's `initWait` (25 s by default).
2. The datafile is late. `getClient("checkout")` times out, and the library's init watchdog shuts the provider down (`FeatureFlagsLive.scala:675-701`).
3. The waiting `initialize()` wakes up and returns normally at line 181. The SDK records READY.
4. `getClient` for any other domain reuses that registration. It hands out a `Ready` client that can evaluate nothing, even long after the datafile service has recovered.

**During a swap, with every timeout at its default:** `setProvider(next)` is running when the scope that owns `next` (`OptimizelyProvider.scoped`) closes. The swap succeeds, and the SDK shuts down the healthy provider it replaced.

**Limits:**
- With both default timeouts (30 s and 25 s), the library never shuts this provider down mid-initialization.
- The Optimizely docs say to keep `initWait` below `initTimeout`, but nothing checks it. The general configuration example sets `withInitTimeout(10.seconds)` (`examples/docs/src/main/scala-3/snippets/Providers.scala:40`).

## Developer intent

- **Comment in the method (lines 109-112):** "fail loudly instead of silently never becoming READY (the Java SDK treats a non-throwing initialize as success, …)". The code applies this only to an `initialize()` that starts after the shutdown.
- **The multi-provider chain already throws here:** `LongAwareMultiProvider.scala:150-151` says "Returning normally would make the SDK report READY over them". This is PR #1230 for #1189 (2026-12-28), whose decision reads "An overtaken `initialize()` throws."
- **OpenFeature 2.4.2.1:** an `initialize` that "fails to render the provider ready to evaluate flags" SHOULD "abnormally terminate".
- **Tests:** the two tests of this race (`OptimizelyLifecycleRaceSpec.scala:198-278`) discard the outcome with `catch { case _: Throwable => () }`.

**Prior reports:** I searched open, closed and merged issues and PRs up to 2026-12-30 and found no report of this defect in this provider.
- #1189 mentions Optimizely's normal return only as a precondition of the chain's bug, and PR #1230 fixed only the chain.
- #1110 fixed the same symptom in the registry, but only for the domain whose build failed.
- `main` still has all five exits.

## Reproduction result

**Level 0 triggered it**, on unmodified code at `f5621196`. Everything is public API except the project's test HTTP client (no retries, 20 s timeout), which the run's guidance requires.

The control is the same run with a copy of the provider whose five exits throw.

Command, run from `.specular-output`:
```
bash repro/test_bugMC-1_overtaken_initialize.sh confirmation/MC-1/worktree confirmation/MC-1/run-final
```

Excerpt from the unmodified code (full log: `repro/test_bugMC-1_overtaken_initialize.log`):
```
checkout  f5621196ce3d0a6a8e4ec08432adf559a6006c52, changed or untracked files: 0
## registry
  8 of 8 rounds: getClient("checkout"): FAILED ProviderInitializationFailed(java.lang.IllegalStateException: Provider entered an error state during initialization)
      getClient("billing"), at once: status=Ready, probe=true, lifecycle_flag=FAILED ProviderNotReady(NotReady)
      35 s later, getClient("search"), its first use: status=Ready, probe=true, lifecycle_flag=FAILED ProviderNotReady(NotReady)
      getClient("billing") again: status=Ready, probe=true, lifecycle_flag=FAILED ProviderNotReady(NotReady)
      getClient("checkout") again: FAILED ProviderInitializationFailed(java.lang.IllegalStateException: OptimizelyFeatureProvider was shut down and its Optimizely client closed; create a new instance via OptimizelyProvider.make)
      provider at the end: NOT_READY
  WRONG: getClient serves a closed provider as Ready
## swap
  before the swap: status=Ready, probe=true, lifecycle_flag=true
  setProvider: succeeded; new provider=NOT_READY, old provider=NOT_READY
  after the swap: status=Ready, probe=true, lifecycle_flag=FAILED ProviderNotReady(NotReady)
  WRONG: setProvider reported success for a provider that is shut down
  WRONG: the instance is Ready while its evaluations fail
  WRONG: the provider that served until then was shut down, so flags are lost
## held160
  initialize() is held at line 160: provider=NOT_READY
  shutdown() has stored ShutDown and is held at line 256
  [debugger] initialize() returned normally at line 162
  initialize() has ended: SDK state=READY, provider=NOT_READY
  shutdown() has ended: SDK state=READY, provider=NOT_READY, PROVIDER_READY handler runs=1, lifecycle_flag=false/PROVIDER_NOT_READY
  WRONG: the SDK reports READY for a provider that is shut down
  WRONG: PROVIDER_READY handlers ran for it

RESULT sdk wrong=5/5        RESULT held160 wrong=2/2
RESULT registry wrong=1/1   RESULT held131 wrong=1/1
RESULT rebuild wrong=2/2    RESULT held179 wrong=2/2
RESULT swap wrong=3/3       RESULT held196 wrong=2/2
RESULT breaker wrong=1/1    RESULT held207 wrong=2/2
BUG REPRODUCED: every wrong outcome happened on the unmodified code, none in the control
```

Expected behaviour, from the control (every scenario there reports `wrong=0`):
```
## registry
      35 s later, getClient("search"), its first use: FAILED ProviderInitializationFailed(java.lang.IllegalStateException: Provider entered an error state during initialization)
## swap
  setProvider: FAILED ProviderInitializationFailed(dev.openfeature.sdk.exceptions.GeneralError: OptimizelyFeatureProvider was shut down while its initialize() was running); new provider=NOT_READY, old provider=READY
  after the swap: status=Ready, probe=true, lifecycle_flag=true
```

**Which lines show the bug:** the `WRONG` lines, and each `status=Ready, probe=true` next to a failed evaluation.

**Match with the counterexample:** `held160` follows states 2-14 of `MC_hunt_s1_overtake__NoFalseReady.out` in order, with threads held by a debugger and the bytecode unchanged:
- The handler is registered, `shutdown()` stores `ShutDown` (state 9), `initialize()` aborts at line 160 and returns, and the SDK goes from NOT_READY to READY (state 14).
- The invariant (`NoFalseReady`) and the code path are the same.
- The other four exits were run the same way, each in its own trace's order.

**Repeatability:** five full runs gave 105 of 105 wrong outcomes on the unmodified code and 0 of 105 in the control. In the registry, "search" was served the closed provider in 40 of 40 rounds and "billing" in 39 of 40. In the odd round, "billing" had joined the running `initialize()` and failed with it.

**Paths where a guard hides it:**
- the registry domain whose build failed, asked again
- a synchronous rebuild on the same domain
- an instance that owns its API, built again
- the instance whose own watchdog fired, which stays `Fatal`

## Recommendation

- **Throw at all five exits.** At line 131, throw only when `lifecycle` is `ShutDown`, so that a repeated `initialize()` of a running provider stays a no-op.
- **Use a `GeneralError`, not a `FatalError`,** as the chain does. A registry retry refuses a FATAL slot, and a provider with a caller-managed client can start again.
- **Update** the scaladoc (lines 42-45), `docs/optimizely.md:45-46` and the changelog. Make the two race tests assert the exception, and add one that checks the SDK ends in ERROR.
- **Cost:** the SDK logs an error and runs the `PROVIDER_ERROR` handlers for a provider that was shut down on purpose.
- **Checked:** with the exits throwing, none of the wrong outcomes occurred, and the 38 existing tests in nine lifecycle-related specs still pass.
- **Separate hardening, from reading the code only:** asynchronous builds and other registry domains never ask the provider for its own state, as a synchronous build does (`FeatureFlagsFactories.scala:415`). Any other provider that returns normally after a shutdown would still get through.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes. Level 0 did; Level 1 was added only to match the trace's exact exit and cover the other four.
2. **Was state injected or source patched?** No. Neither Level 2 nor Level 3 was used. The patched copy is only the control.
3. **Which real consumer sees a wrong outcome?**
   - `FeatureFlagRegistry.getClient` accepts the status at `core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala:376-381` and returns the dead client.
   - `FeatureFlagsAdmin.setProvider` reports success at `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:899-958`, and the healthy provider is lost.
4. **Is the bad state permanent?** Yes. It was unchanged 35 s later, longer than every default timer involved, with the datafile service answering. A closed provider cannot be initialized again, and the SDK never retries a READY registration. The four guarded paths above do not cover the registry's other domains, the swap, or an asynchronous rebuild.
