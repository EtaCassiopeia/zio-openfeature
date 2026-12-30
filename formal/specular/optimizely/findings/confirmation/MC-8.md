# MC-8

Status: MASKED
Run: zof-optimizely-1

## MC-8: READY, and ERROR, can be read after `shutdown()` has returned

- **Source**: MC
- **Novelty**: NEW
- **Status**: MASKED
- **Severity**: Low (filed as Medium)
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:192
- **Reproduction test**: `repro/test_bugMC-8_ready_after_shutdown.scala` (runner `.sh`, output `.log`), triggered at Level 0

The defect is real and triggers with plain threads and the public API. The wrong state corrects itself within about 10 µs, and no flag evaluation through the SDK or `FeatureFlags` ever sees it. `track` on a caller-managed provider is the one path nothing masks.

## Description

`initialize()` stores READY (:192) and only then checks the lifecycle (:196). The previous check is at :179, so a whole `shutdown()` can run in between, and its NOT_READY is overwritten until :196 restores it. `failInitialize` does the same with ERROR (:246, :247). That variant had no trace; its own run confirms it.

## Trigger scenario

1. T1 runs `initialize()` and passes the check at :179.
2. T2 calls `shutdown()`, and it returns.
3. T1 stores READY (:192). T2 now reads READY.
4. T1 checks the lifecycle (:196) and restores NOT_READY.

This is the counterexample's order: states 15, 17–35 and 36, or 17, 22–28 and 29 for the caller-managed trace. In production, `shutdown()` comes from the SDK's pool, a scope finalizer, the application, or the library's own async-init watchdog.

## Developer intent

- **Promised:** the class doc (:42-43) says the provider "never reports READY after a shutdown". `CHANGELOG.md:2648` says the READY transition is "conditional on not having been shut down". The code stores first and compensates afterwards.
- **Only the end state is tested:** `OptimizelyLifecycleRaceSpec.scala:238-278` checks the state after both threads have finished, and its comment accepts "reverted after READY".
- **Related report:** #265 item 2(b) described this interleaving when READY stayed for good. PR #306 fixed that by adding the revert, which left this short window. I found no report of the window, or of ERROR.

## Reproduction result

**PASS (bug triggered).** Command: `repro/test_bugMC-8_ready_after_shutdown.sh all` (exit 0), on unmodified classes at `f5621196`.

**Level 0: real threads, public API, no hooks.** The thread that called `shutdown()` does the reading, after its call returned. The "read / served / accepted after shutdown() returned" lines show the trigger; expected is 0 rounds.

```
static client, getState            rounds=200000 initialize() still running when shutdown() returned=42207
                                   READY read after shutdown() returned: 3001 rounds (5040 observations, longest run 10125 ns)
static client, evaluation          rounds=200000 initialize() still running when shutdown() returned=57606
                                   flag value served after shutdown() returned: 3916 rounds (3916 observations, longest run 0 ns)
SDK client, evaluation             rounds=200000 initialize() still running when shutdown() returned=31025
                                   flag value served after shutdown() returned: 0 rounds (0 observations, longest run 0 ns)
SDK client, track                  rounds=200000 initialize() still running when shutdown() returned=126408
                                   track accepted after shutdown() returned: 894 rounds (894 observations, longest run 0 ns)
                                   conversions sent to the event handler in those rounds: 894
invalid client, getState           rounds=20000  initialize() still running when shutdown() returned=13210
                                   ERROR read after shutdown() returned: 67 rounds (1370 observations, longest run 1209 ns)
warm JVM, getState                 rounds=6000   initialize() still running when shutdown() returned=7
                                   READY read after shutdown() returned: 3 rounds (58 observations, longest run 3792 ns)
```

- The last pair is the factory-built provider, the counterexample's case. It showed nothing in 5,000 interpreted-mode rounds or 400 fresh JVMs, so it is rare there.
- These rates come from a test aimed at the race, not from production.

**Level 1: a debugger pauses T1 at :192 and :196, changing timing only.** Here the library's own watchdog calls `shutdown()` on a caller-managed provider:

```
the init watchdog called provider.shutdown() on 'zio-default-blocking-2'; it RETURNED
[shutdown() has returned, T1 past the store at :192, before the check at :196]
    provider.getState                = READY
    FeatureFlags.providerStatus      = Fatal
    FeatureFlags.booleanDetails      = Left(ProviderFatal)
    FeatureFlags.track               = Right(()); conversions sent: 1
[T1 has finished]
    provider.getState                = NOT_READY
```

**Levels 2 and 3:** not needed.

**Masks, each shown firing:**

| Mask | Evidence |
|---|---|
| The check at :196 / :247 restores NOT_READY | No READY left on a shut-down provider in 1,266,000 rounds |
| The SDK refuses evaluations until `initialize()` returns | No flag value in 33,836 overtaken rounds |
| A factory-built provider has closed its client | Direct evaluation gives `PROVIDER_NOT_READY`; `track` fails with "Connection pool shut down" |
| A sync build reads the state only after `initialize()` | Build refused: "Provider in NOT_READY state after initialization" |

**Control:** the same Level 0 test on a patched copy found nothing in 1,226,000 rounds. Its factory-built part had only 5 overtakes, so it says little about that case.

**Checklist**
1. Level 0 alone triggered it.
2. Levels 2 and 3 were not used.
3. `FeatureFlags.track` (`FeatureFlagsLive.scala:1328`) succeeds where `docs/optimizely.md:121` says it fails. Harm is argued only: the conversion is one the application asked for, sent through a client its owner keeps open.
4. The state is not permanent; :196 and :247 correct it. A conversion already sent is not recalled.

The verdict rests on point 3. If "no conversions after shutdown" is a guarantee you intend, the `track` path is a live bug, not a masked one.

## Recommendation

- **Fix:** check the lifecycle and store the state in one step, under a lock that `shutdown()` also takes to set `ShutDown`. Do this for both READY and ERROR.
- **Working sketch:** `confirmation/MC-8/control/control.diff`. The module's 21 specs that touch the lifecycle pass with it (120 tests).
- **Drop the unconditional revert:** from reading only, not run, a late revert could overwrite the READY of a caller-managed provider that has since been initialized again.
- **Test:** extend `OptimizelyLifecycleRaceSpec` to read the state as soon as `shutdown()` returns.

`investigation.md` and `issue.json` (validated) are in `confirmation/MC-8`, and the worktree has no modified files.
