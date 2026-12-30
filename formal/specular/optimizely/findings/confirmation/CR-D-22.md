# CR-D-22

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-22: A client build that fails after the poller has started leaves the poller running

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Low. The ledger says Medium, but the only trigger I found through configuration is a `flushInterval` above `Long.MaxValue` ms. By default, one leftover poller costs one or two threads and one request every 5 minutes.
- **Location**: `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyProvider.scala:499`

## Description

`buildClient` starts the SDK's datafile poller with `configBuilder.build(true)` (`:499`), then does more work that can throw (`:500-546`). If a step throws, `make` (`:274-287`) fails with `InvalidConfiguration` and the config manager is never closed. The poller keeps fetching the datafile until the process ends, and the caller has nothing to stop it with.

## Trigger scenario

1. An application wants events flushed by batch size only, so it sets `OptimizelyEvents.Batched.default.withFlushInterval(ChronoUnit.FOREVER.getDuration)`.
2. Validation accepts it, because it only checks that the value is positive (`:616-637`). `docs/optimizely.md:131` states no upper limit either.
3. The poller starts at `:499`. Then `flushInterval.toMillis` overflows at `:539`, and `make` fails with "Optimizely client build failed: long overflow".
4. The application carries on without the provider, and the poller carries on too.

`FeatureFlags.fromAcquireAsync` multiplies this. It serves the fallback and retries a failed construction three times by default (`FeatureFlagsFactories.scala:1051`), so one layer leaves four pollers behind.

## Developer intent

- **`make` scaladoc (`:226-231`):** it makes the caller responsible for shutting down "the returned provider". A failed `make` returns none.
- **`docs/providers.md:291`:** it promises that "an `acquire` that fails, is released before the next attempt starts". `docs/testing-real-providers.md:122` describes using Optimizely through that path.
- **#208:** the maintainers already treated a poller that nobody owns as a defect.
- **Tests:** none covers a build that fails after `:499`, and none asserts the current behaviour.
- **Prior reports:** I searched open and closed issues and PRs, recent merges, discussions and advisories, and found no report of this leak.
  - #1224 and PR #1246 cover only the overflow used here as the trigger.
  - #208 and #455 are about a `make` that succeeded and was never shut down.

## Reproduction result

**PASS at Level 0.** All four runs on unmodified code gave the same result, two on JDK 17 and two on JDK 21.

Command: `bash repro/test_bugCR-D-22_failed_build_leaks_poller.sh`

The spec asserts the expected behaviour, so a failing test means a leak. Report lines from the last run (full output in the `.log` next to the script):

```
checkout: f5621196ce3d0a6a8e4ec08432adf559a6006c52; changed main files: []
[CR-D-22] JDK of the test JVM: 21.0.5
[CR-D-22] make: Optimizely client build failed: long overflow | requests per second after the failure: 10 10 10 10 10 | after a garbage collection (true): 10 10 10 | pollers alive: 1
  - make: no datafile request and no poller once it has failed
[CR-D-22] layer: Optimizely client build failed: long overflow | requests per second after its scope closed: 10 10 10 | pollers alive: 1
  - layer: nothing polls after the scope that failed to build it has closed
[CR-D-22] default interval: Optimizely client build failed: long overflow | SDK threads alive 3 s later: Connection evictor, pool-9-thread-1
  - default polling interval: a failed make leaves no thread behind
[CR-D-22] fromAcquireAsync: Some(Failed(InvalidConfiguration(Optimizely client build failed: long overflow))) | the app goes on: status Ready, my-flag=true from the fallback | requests per second since start: 10 21 20 29 30 30 37 40 40 40 40 40 | pollers alive: 4
[CR-D-22] fromAcquireAsync: requests per second after the layer closed: 40 40 40 | pollers alive: 4
  - fromAcquireAsync: failed attempts are released, and nothing polls after the layer has closed
[CR-D-22] control, blockingTimeout: Optimizely client build failed: long overflow | requests per second after the failure: 0 0 | requests in total: 0 | pollers alive: 0
  + control: the same error before the poller starts leaves nothing behind
[CR-D-22] control, shutdown(): requests per second while built: 9 11 | after shutdown(): 0 0 | pollers alive: 0
  + control: a provider that was built stops polling when it is shut down
2 tests passed. 4 tests failed. 0 tests ignored.
REPRODUCED: the four leak tests failed and the two controls passed
```

- **What shows the bug:** the `make`, `layer` and `fromAcquireAsync` lines. After the failure, all three should read 0 requests and 0 pollers.
- **Right cause:** the `blockingTimeout` control fails with the same message from the same call, but before `:499`, and leaves nothing behind.
- **Request rate:** the test polls every 100 ms. At the default 5 minutes, four leftover pollers make four requests every 5 minutes.

## Recommendation

- **Fix:** close the config manager when a later step in `buildClient` throws. Catch `Throwable`, because `make` also turns a `LinkageError` into a failure.
- **Tested patch:** `confirmation/CR-D-22/candidate-fix.patch` does this in 16 lines. With it, all six tests pass, and so does the whole `optimizely` suite (135 tests, on JDK 17). I restored the worktree afterwards.
- **Not in the patch:** if `Optimizely.Builder.build()` itself throws (`:546`), the event executor and the CMAB HTTP client should be closed too. The interrupted `make` of CR-D-34 also needs its own fix.
- **PR #1246 doesn't close the leak:** it removes this trigger on `main` but adds no cleanup, so any other exception after `:499` would still leak. I know this from reading `main`, not running it.
- **Regression test:** on `main` this spec needs another way to make the build fail, because `flushInterval` no longer overflows there.

## Checklist

1. **Level 0 or 1 alone?** Yes, Level 0: public API only, nothing injected, no timing help.
2. **Injected state?** Not applicable.
3. **Who sees the wrong outcome?** `FeatureFlags.fromAcquireAsync` (`FeatureFlagsFactories.scala:1051`). It closes the failed attempt's scope (`:819-821`), but the poller survives, which breaks the promise in `docs/providers.md:291`. Direct callers of `make`, `scoped` and `layer` are affected too, and the datafile server keeps getting the requests.
4. **Permanent or masked?** Permanent while the process runs: polling continued after a garbage collection and after the scope and layer closed. The thread is a daemon, so it ends only with the JVM.
