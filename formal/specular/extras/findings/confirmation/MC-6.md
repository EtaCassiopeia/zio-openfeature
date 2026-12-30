# MC-6

Status: REPRODUCED
Run: zof-extras-1

## Description

When two `reload()` calls overlap, the one that failed on an older, broken file can store `ERROR` after the other has installed the repaired file and stored `READY`. The provider then serves the newest config but reports `ERROR` until yet another `reload()` succeeds.

`reload()` stores its result (`ERROR` at `:220`, or the config and `READY` at `:221`) in a separate step after the load. Typesafe Config's lock covers only the loads, so nothing orders the stores, and each one overwrites whatever is there.

**Consequences:**
- A `CircuitBreakerProvider` around the provider rejects reads from its next state poll on.
- A synchronous `FeatureFlags` build refuses the provider.

**Likelihood:** it is rare.

| Conditions | Pairs of calls ending in `ERROR` |
|---|---|
| 10 CPUs, 12 busy threads, background priority | 6 of 10,405 |
| 10 CPUs, no extra load | 0 of 24,671 |

On one CPU it depends only on how much the failing fiber did before the call.

## Trigger scenario

1. The flags file is saved broken. Caller A runs `reload()`, and the load fails.
2. A's fiber yields or is preempted before it stores `ERROR`. ZIO makes a fiber yield after 10,240 operations.
3. The file is repaired. Caller B runs `reload()`, which installs the new config and stores `READY`.
4. A resumes and stores `ERROR`.

No one-at-a-time order of the two calls gives this result. A failed, so it ran before the repair; B served the repaired file, so it ran after. A then B ends in `READY`.

## Developer intent

- **Scaladoc (`HoconProvider.scala:213-214`):** "On failure, the existing config is preserved and provider state transitions to `ERROR`. The state remains `ERROR` until a subsequent `reload` succeeds". `docs/extras.md:75-76` says the same. Here a later `reload()` did succeed, and `ERROR` stayed.
- **PR #108, which added the state change:** before it, "provider state stayed `READY` with stale config". So `ERROR` is meant to say the config is old, and here it is not.
- **Overlapping calls:** nothing asks callers to run one `reload()` at a time. The existing tests (`HoconProviderSpec:190-218`) never make a reload fail or overlap two.
- **Against the finding:** `modeling-brief.md`, Scenario 2, allows "an older reload that failed" to store `ERROR` last. It reads "finishes last" in priority question 5 as the last store, and then question 5 promises nothing here. Read as the last return, the counterexample's order breaks question 5. The verdict rests on the documented contract, not on that wording.
- **Prior reports:** I searched upstream issues and PRs in all states (8 queries, plus the latest 60 of each) and the git history. None describes this mechanism. #1233 and #1234 cover how the breaker handles a polled `ERROR`, not how this one arises.



## Reproduction result

Level 0 was enough: public API only, unmodified main code, and no hold, hook or sleep in the two calls.

```
O=.specular-output
bash $O/repro/test_bugMC-6_older_failure_over_newer_config.sh $O/confirmation/MC-6/worktree $O/confirmation/MC-6/repro-logs
```

It exited 0 after 52 s. In the output, `n` and `m` are the steps A's and B's fibers did before calling `reload()`. `[...]` marks omitted lines; the full output is in `confirmation/MC-6/repro-logs/run.log`.

```
== source f5621196ce3d0a6a8e4ec08432adf559a6006c52, changes to main code: 0
== order
CPUs seen by the JVM: 1
n = 10100 to 10300, 201 runs of two callers:
  A failed on the broken file, B installed the repaired one, getState = READY: 129
  A failed on the broken file, B installed the repaired one, getState = ERROR: 3, n = 10229, 10230, 10231
  A read the repaired file as well: 69
  n = 10229 again, 200 times: getState = ERROR over version 2 in 199
[...]
B returns first, the run with n = 10229:
  -: the broken file is saved; getState = READY, version served = 0
  B: the repaired file is saved
  B: reload() succeeded; now getState = READY, version served = 2
  A: reload() failed with com.typesafe.config.ConfigException$Parse; now getState = ERROR, version served = 2
B returns last, as in the counterexample: n = 10229, m = 10221, 10222, 10223
  -: the broken file is saved; getState = READY, version served = 0
  B: the repaired file is saved
  A: reload() failed with com.typesafe.config.ConfigException$Parse; now getState = ERROR, version served = 2
  B: reload() succeeded; now getState = ERROR, version served = 2
[...]
  n = 10229, m = 10221 again, 200 times: B last and getState = ERROR in 200
2 s later, with no reload() running: getState = ERROR, version served = 2
after another reload() of the same file: getState = READY, version served = 2
== defect
[...]
reads of new-checkout through CircuitBreakerProvider, default config (the repaired file says true):
    0.0 -   0.9 s     9 reads  answered true
    1.0 -  30.9 s   280 reads  rejected, delegate state poll reported unhealthy
   31.0 -  32.0 s    10 reads  answered true
   32.1 -  40.0 s    74 reads  rejected, delegate state poll reported unhealthy
  not answered from the repaired file: 354 of 373
[...]
  booleanOrDefault(new-checkout, false) = false, providerStatus = Ready
synchronous FeatureFlags.fromProvider(hocon): fails, java.lang.IllegalStateException: Provider in ERROR state after initialization
now: getState = ERROR, version served by the provider itself = 2
[...]
== control
[...]
    0.0 -  40.0 s   373 reads  answered true
  not answered from the repaired file: 0 of 373
  booleanOrDefault(new-checkout, false) = true, providerStatus = Ready
synchronous FeatureFlags.fromProvider(hocon): succeeds
[...]
== spec
[...]
    wrong = List(10229, 10230, 10231)
[...]
0 tests passed. 1 tests failed. 0 tests ignored.
[...]
== stress
40 s, 12 busy threads, 10 CPUs: 10467 pairs of calls
  A failed on the broken file and B installed the repaired one: 10405
  of these, getState = ERROR when both had returned: 6
[...]
REPRODUCED
```

- **Lines that show the bug:** "B: reload() succeeded; now getState = ERROR, version served = 2", and the same state 2 s later with nothing running.
- **Expected:** `READY` over version 2. The control shows this: both calls have the same results, but the failure is stored first.
- **Match with the counterexample:** the operation log in `order.log` follows states 7-19. A's load fails, B installs and stores `READY`, A stores `ERROR` and returns, and B returns last. The one difference is that all of B's call comes after the repair, while in the counterexample it had already begun.
- **Fixed start order:** the `defect` and `control` parts run the two calls on a one-thread executor so that A always starts first.

### Checklist

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0. The `order` part chooses how many steps A's fiber does before the call; the `stress` part chooses nothing.
2. **Injected state:** not applicable. There is no state injection and no source patch.
3. **Which real consumer sees a wrong outcome?** Both were observed, and neither appears in the control:
   - `CircuitBreakerProvider.scala:470-474` opens the circuit and `:327-347` rejects the reads, so the application gets its default instead of the repaired value.
   - `FeatureFlagsFactories.scala:31-37`, called at `:415`, fails the synchronous build.
4. **Is it permanent?** Yes, until another `reload()` succeeds; nothing in the library corrects it. The breaker's probe closes the circuit after 30 s, and the next poll reopens it about 1 s later. Only an application that repeats a failed `reload()`, or reloads on a schedule, recovers by itself.

## Recommendation

Hold one permit from the load to the store of its result, so the last result stored comes from the file read last:

```scala
def reload(): Task[Unit] =
  reloading.withPermit(
    ZIO
      .attempt(reloadSource())
      .tapBoth(
        _ => ZIO.succeed(state.set(ProviderState.ERROR)),
        newCfg => ZIO.succeed { configRef.set(newCfg); state.set(ProviderState.READY) }
      )
      .unit
  )

private val reloading: Semaphore = Unsafe.unsafe(implicit unsafe => Semaphore.unsafe.make(1))
```

This costs little, because the config library already runs the loads one at a time. The patch is `confirmation/MC-6/candidate-fix.diff`; it is not applied to the worktree.

**Tested with the patch:**
- The new spec passes.
- The `order` part has 0 wrong of 201, and the loaded stress run 0 of 8,715.
- `HoconProviderSpec`, `HoconDifferentialSpec`, `AbsentKeyChainSpec` and `RewrappedWrapperShutdownSpec` pass.

**Not run with the patch:** the rest of the `extras` tests, Scala 2.13, the format check and the binary compatibility check.

`HoconReloadOrderSpec` in the reproduction file fails today and can become the regression test. If overlapping calls are not meant to be supported, the Scaladoc and `docs/extras.md` should say to run one `reload()` at a time. I recommend the fix, because the wrong state is silent and lasting.

`confirmation/MC-6/issue.json` is written and passes `specular findings validate`.
