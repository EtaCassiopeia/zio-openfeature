# CR-D-29

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-29: An evaluation on an interrupted thread clears the caller's interrupt flag

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:483
- **Severity**: Medium, at the low end (limits under "Checklist")
- **Reproduction test**: `repro/test_bugCR-D-29_interrupt_flag_lost.sh` (with `.scala` and `.log`), Level 0
- **Persistent record**: `confirmation/CR-D-29/issue.json`, accepted by `specular findings validate`

## Description

`decide` calls `optimizely.isValid` (:483) and then `createUserContext(..).decide(key)` (:485) on the caller's thread. Each datafile read inside those calls goes through the SDK's `PollingProjectConfigManager.getConfig` (:156-175), which first waits on a latch.

On an interrupted thread that wait clears the interrupt flag and throws, even though the latch opened long ago. The SDK only logs the exception, and the provider returns without setting the flag again. The answer is correct, but the caller never learns it was told to stop.

- **More than one line:** one evaluation waits on that latch four times, once from :483 and three times from :485. `track` has the same problem (:466).
- **Both kinds of client:** clients built by the provider and caller-managed ones (`fromOptimizelyClient`) are both affected.
- **Whose defect it is:** the swallowing `catch` is the SDK's. This module makes the waiting call on the caller's thread in every evaluation. The `cached-first` experiment below shows it can avoid that with the SDK unchanged.

## Trigger scenario

1. An application registers an Optimizely provider, and it becomes READY.
2. A pool worker in the same JVM reads flags through the OpenFeature Java client, in a loop that ends when its thread is interrupted. `docs/providers.md:103` describes this shared use of the global API.
3. The application calls `shutdownNow()` or `cancel(true)` while the worker is running its own code, so the interrupt only sets the flag.
4. The worker's next step is an evaluation. :483 waits on the latch, the SDK swallows the exception, and the flag is gone.
5. The worker sees no interrupt and keeps running.

## Developer intent

- **This site:** no comment, test, commit or doc in the `optimizely` module mentions the interrupt flag. `initialize()` already avoids the wait in `isValid` (:171-174), but because of the init timeout, not interrupts.
- **Same effect elsewhere, treated as a bug:** #1217 (`CachingProvider`, "a pool worker told to stop with `shutdownNow()` keeps running") and #1221 (`CircuitBreakerProvider`) were both fixed. The library's own waits restore the flag, for example `LongAwareMultiProvider.scala:324`.
- **Closest thing to a caveat:** `docs/extras.md:280-282` on upstream `main` says the flag "stays set unless the provider clears it". Nothing says this library's own provider is one that does.
- **Prior reports:** I searched issues and PRs, open, closed and recently merged, up to 2026-12-30 20:26Z. None reports this mechanism here. `decide` is unchanged on `main` (6cb1d01c), and the latest Optimizely SDK (4.7.0) still swallows the interrupt.
- **Correction to the finding:** #1217 is closed, not open. #1255 fixed it on 2026-12-30. It concerns another class and mechanism, so this finding is not a duplicate.

## Reproduction result

**PASS, Level 0.** Command: `bash .specular-output/repro/test_bugCR-D-29_interrupt_flag_lost.sh` (exit code 0, 231 s). An earlier full run gave the same result.

The control is the Java SDK's own `InMemoryProvider` on the same path. Excerpt from the log (repeat trials left out):

```
== checkout: f5621196ce3d0a6a8e4ec08432adf559a6006c52, modified files: 0
== OpenJDK Runtime Environment Temurin-21.0.5+11 (build 21.0.5+11-LTS)
FLAG in-memory      getBooleanValue                            answer=true                     interrupt flag afterwards=true
FLAG in-memory      track                                      answer=()                       interrupt flag afterwards=true
FLAG optimizely     getBooleanValue                            answer=true                     interrupt flag afterwards=false
FLAG optimizely     getStringValue                             answer=abc                      interrupt flag afterwards=false
FLAG optimizely     getIntegerValue                            answer=7                        interrupt flag afterwards=false
FLAG optimizely     getLongValue                               answer=5000000000               interrupt flag afterwards=false
FLAG optimizely     getDoubleValue                             answer=1.5                      interrupt flag afterwards=false
FLAG optimizely     getObjectValue                             answer={k=1}                    interrupt flag afterwards=false
FLAG optimizely     track                                      answer=()                       interrupt flag afterwards=false
WHERE interrupted before the evaluation
     read 1 of the datafile, Optimizely.isValid called at OptimizelyFeatureProvider.scala:483: interrupt flag true -> false
WHERE interrupted between lines 483 and 485
     read 2 of the datafile, Optimizely.identifyUser called at OptimizelyFeatureProvider.scala:485: interrupt flag true -> false
POOL in-memory      loop: 1 ms of work, then a read  not terminated 1 s after shutdownNow():  0 of 20 pools; workers still running:  0 of 80; flag reads by them in the next 100 ms: 0
POOL optimizely     loop: reads only                 not terminated 1 s after shutdownNow():  5 of 20 pools; workers still running:  5 of 80; flag reads by them in the next 100 ms: 193419
POOL optimizely     loop: 1 ms of work, then a read  not terminated 1 s after shutdownNow(): 20 of 20 pools; workers still running: 80 of 80; flag reads by them in the next 100 ms: 8517
POOL optimizely     loop: a read, then 1 ms of work  not terminated 1 s after shutdownNow():  0 of 20 pools; workers still running:  0 of 80; flag reads by them in the next 100 ms: 0
CANCEL in-memory      trial 1: the task ended   75 ms after cancel(true): cancelled in its wait
CANCEL optimizely     trial 1: the task ended 3089 ms after cancel(true): NOT cancelled, waited its full 3 s
CHAIN in-memory      -> OFREP, trial 1: the read returned after   21 ms, value=false error=GENERAL
CHAIN optimizely     -> OFREP, trial 1: the read returned after 3056 ms, value=true error=null
EXIT in-memory: shutdownNow(); awaitTermination(3 s)=true
EXIT in-memory, run 1: the JVM ended by itself, exit code 0, after 1 s
EXIT optimizely: shutdownNow(); awaitTermination(3 s)=false
EXIT optimizely: 5 s after main returned, the JVM waits for: pool-3-thread-1, pool-3-thread-2, pool-3-thread-3, pool-3-thread-4
EXIT optimizely, run 1: the JVM was still running after 30 s and was killed
FIBERS optimizely     loop: 1 ms of work, then a read  fibers still running 1 s after interrupt:  0 of 80
== flag: gone after 7 kinds of call with the Optimizely provider; the control keeps it in 2 of 2
== pool: 20 of 20 pools ignore shutdownNow() with the Optimizely provider; 0 of 20 with the control
== REPRODUCED
```

- **Lines that show the bug:** `afterwards=false`, `80 of 80`, `NOT cancelled`, and the JVM that had to be killed.
- **Expected:** the evaluation answers and leaves the flag set, so workers stop and the JVM exits, as with the control.

### Checklist

1. **Did Level 0 or 1 alone trigger it? Yes, Level 0.** No state was injected, no delay was added to the module or SDK, and no source was patched. The only test seam is the HTTP client, which the network rules require.
2. **Injected pre-condition: not applicable.** The `where`, `restore` and `cached-first` parts wrap SDK or provider objects to locate the cause and try fixes. The verdict does not rest on them.
3. **Which real caller sees a wrong outcome?** The application thread calling the OpenFeature Java client (`OpenFeatureClient.java:213`, then `OptimizelyFeatureProvider.scala:331` and `:483`).
   - In the run these are JDK pool workers (`.scala:272`, `:396`). `awaitTermination` returns false and the JVM does not exit.
   - Inside the library, a `FeatureFlags.multiProvider` chain (`FeatureFlags.scala:965`) can no longer cancel the next member's HTTP call (`OFREPFeatureProvider.scala:69`).
   - The worker loops are the test's own, in the usual JDK form. No main code in this repository reads flags on its own JDK pool.
4. **Is it permanent? Yes.** Nothing sends the interrupt again. The JVM was still up after 30 s in 3 of 3 runs.

**Limits:**
- The library's ZIO API is not affected (0 of 80 fibers).
- Nothing is lost when the interrupt lands in an interruptible wait.
- `CircuitBreakerProvider` with a finite timeout also looks safe, because ZIO repeats the interrupt. I only read that in the source.
- Flags with a CMAB experiment were not run.

## Recommendation

1. **Clients the provider builds** (`OptimizelyProvider.scala:509-513`): give the SDK client a `ProjectConfigManager` that returns `getCachedConfig` once it is non-null, and otherwise asks the poller. It must also implement `OptimizelyConfigManager` and `AutoCloseable`, which the SDK checks for. In the test this kept the flag in every call, and all workers stopped in all three loops.
2. **Caller-managed clients:** save the flag before the SDK calls in `decide` (:483-485) and `track` (:466-470), and set it again in a `finally`. This misses an interrupt that lands during the call: 8 of 80 workers in the reads-only loop, 0 in the other two. Document that remainder.
3. **Not enough:** replacing only `isValid` at :483, because :485 waits three more times.
4. **Regression test:** add the `flag` part and the "1 ms of work, then a read" loop to the `optimizely` module's tests.
5. **Upstream:** report the `catch` in `PollingProjectConfigManager.getConfig` (:166-168) to `optimizely/java-sdk`.
