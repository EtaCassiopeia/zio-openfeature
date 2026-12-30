# MC-9

Status: REPRODUCED
Run: zof-optimizely-1

# MC-9: a shutdown while the watchdog starts makes `initialize()` throw a raw `RejectedExecutionException`

- **Source**: MC
- **Novelty**: NEW
- **Location**: `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:287` (with `:284` and `:292-295`)

## Description

`startWatchdog` publishes its executor in `watchdogRef` (line 284) and only then schedules the tick on it (line 287). A `shutdown()` in between takes the executor in `stopWatchdog` (lines 292-295) and shuts it down. `scheduleWithFixedDelay` then rejects the tick, and the exception leaves `initialize()`. The re-check for a shutdown at line 207 comes after the call that throws, so it never runs.

The caller gets an error about a thread pool, and nothing in it says that the provider was shut down. The provider itself ended correctly in every hit: `NOT_READY`, no handler, no watchdog thread.

The defect is as reported, but I would rate it **Low**, not Medium: only the error is wrong, and the window is small.

## Trigger scenario

1. An application builds a provider with `withPollingInterval`, which turns the watchdog on, and registers it.
2. The datafile arrives. `initialize()` stores `READY` and starts the watchdog.
3. At that moment the provider is shut down: by its owner, a closing scope, an init timeout, or a later provider replacing it. Nothing makes `shutdown()` wait for a running `initialize()`. `ManagedProvider.endCycle` (`ManagedProvider.scala:609-647`) cancels only a call that has not been entered yet.
4. `initialize()` throws.

The counterexample has the same order: state 24 publishes the executor, states 25-29 run `shutdown()`, and state 30 schedules the tick and fails.

## Developer intent

- **The class doc promises otherwise** (`OptimizelyFeatureProvider.scala:42-43`): "A `shutdown()` racing an in-flight `initialize()` aborts the init cleanly". The comment at lines 204-206 considers only a shutdown that came before the executor existed.
- **Similar code handles it.** `OrderedEmitter.scala:58` and `:71` catch this exception. The provider chain and `DeferredProvider` fail an overtaken `initialize()` with an error that says so (`LongAwareMultiProvider.scala:151`, `DeferredProvider.scala:33-34`).
- **Evidence the other way:** the race test at `OptimizelyLifecycleRaceSpec.scala:258-259` ignores any `Throwable` from `initialize()` as "an acceptable outcome". Its provider has no watchdog, so it never reaches this code.
- **Not reported before.** I found no issue, PR or commit about it. Upstream `main` at `3117df06` (2026-12-30) still has the same code.

## Reproduction result

This is Level 0: unmodified code at `f5621196`, public calls, two threads, and a new provider for each race. One thread initializes the provider, and its owner calls `shutdown()` as soon as it reads `READY`. `bash repro/test_bugMC-9_watchdog_rejected.sh 30` exits 0, and all three ways of calling `initialize()` hit it (`[...]` marks cuts; the full output is in the `.log`):

```
provider: f5621196ce3d0a6a8e4ec08432adf559a6006c52, worktree clean
[MC-9 L0 direct] 14512 races, one new provider each. Initializing:
   14480  succeeded
      32  failed, RejectedExecutionException
  [...]
  => REPRODUCED in 32 of 14512 races
[MC-9 L0 sdk] 5970 races, one new provider each. Initializing:
    5964  succeeded; client state READY, event PROVIDER_READY
       6  failed, RejectedExecutionException
  first rejection, race 776:
    thrown: dev.openfeature.sdk.exceptions.GeneralError: Task java.util.concurrent.ScheduledThreadPoolExecutor$ScheduledFutureTask@53086bdc[...] rejected from java.util.concurrent.ScheduledThreadPoolExecutor@255482cb[Terminated, pool size = 0, active threads = 0, queued tasks = 0, completed tasks = 0]
    seen:   client state ERROR, event PROVIDER_ERROR, GENERAL: Task java.util.concurrent.ScheduledThreadPoolExecutor$ScheduledFutureTask@53086bdc[...] rejected from [...]
      at java.base/java.util.concurrent.ScheduledThreadPoolExecutor.delayedExecute(ScheduledThreadPoolExecutor.java:340)
      at java.base/java.util.concurrent.ScheduledThreadPoolExecutor.scheduleWithFixedDelay(ScheduledThreadPoolExecutor.java:680)
      at java.base/java.util.concurrent.Executors$DelegatedScheduledExecutorService.scheduleWithFixedDelay(Executors.java:873)
      at zio.openfeature.optimizely.OptimizelyFeatureProvider.startWatchdog(OptimizelyFeatureProvider.scala:287)
      at zio.openfeature.optimizely.OptimizelyFeatureProvider.initialize$$anonfun$4(OptimizelyFeatureProvider.scala:203)
      at zio.openfeature.optimizely.OptimizelyFeatureProvider.initialize(OptimizelyFeatureProvider.scala:201)
    a later initialize() of that provider: java.lang.IllegalStateException: OptimizelyFeatureProvider was shut down and its Optimizely client closed; create a new instance via OptimizelyProvider.make
  left of the provider after each rejection: 6 x (state NOT_READY, 0 handlers, handle -1)
  watchdog threads after the run: 0
  => REPRODUCED in 6 of 5970 races
[MC-9 L0 flags] 8193 races, one new provider each. Initializing:
    8181  failed, java.lang.IllegalStateException: Provider in NOT_READY state after initialization
      11  failed, RejectedExecutionException
       1  succeeded
  [...]
  => REPRODUCED in 11 of 8193 races
```

An application usually initializes its provider once, in a fresh JVM. There, 4 of 60 races hit with the shutdown at a random time within 1 ms after `READY`. That puts the window at very roughly 70 µs.

## Recommendation

Schedule the tick before publishing the executor, and make an `initialize()` overtaken by a shutdown fail with an error that says so. `confirmation/MC-9/fix/b.patch` does both. I ran the same race against it, with the shutdown up to 1 µs after `READY`:

| Provider | Direct calls rejected | SDK calls rejected |
|---|---|---|
| unmodified | 527 of 27,700 | 318 of 4,073 |
| `a.patch`: reordering only | 0 of 16,965 | 0 of 3,281 |
| `b.patch`: reordering and explicit failure | 0 of 19,186 | 0 of 3,475 |

- **Reordering alone is not enough.** With `a.patch` the SDK reported `READY` in all 3,281 races, although the provider was closed. Catching the exception and returning would do the same. PR #1230 fixed this for the chain. The provider's other overtaken paths already return normally today; I did not assess that as a separate finding.
- **`b.patch` changes behaviour.** A shutdown during `initialize()`, including during the datafile wait, now fails the call where it returns normally today.
- **Testing so far:** eight lifecycle specs of the module pass with `b.patch` (31 tests). I did not run the rest of the test suite.
- **Regression test:** use a provider with a watchdog and a random shutdown delay up to 1 µs after `READY`. About 2% of direct races hit here, so a loop of about a second is enough.

The evidence is in `confirmation/MC-9/investigation.md`, and `confirmation/MC-9/issue.json` passes validation.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0 alone, through all three callers.
2. **Level 2/3 used?** No.
3. **Which real consumer observes a wrong outcome?**
   - An application building a `FeatureFlags` layer: the layer fails with the `GeneralError` made at `core/src/main/scala/zio/openfeature/internal/ProviderRegistration.scala:719`.
   - A caller of `OpenFeatureAPI.setProviderAndWait`, through `ProviderRepository.java:273`, and `PROVIDER_ERROR` handlers, through `OpenFeatureAPI.java:316` (SDK 1.23.0).
4. **Is the bad state permanent, or is it masked later?** Nothing corrects or masks it: the caller keeps the misleading exception, the event is already delivered, and the SDK's client state is `ERROR`. The provider's own state is right and nothing leaks, so the harm is limited to the wrong diagnosis.
