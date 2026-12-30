# CR-D-20

Status: REPRODUCED
Run: zof-optimizely-1

## Description

On an interrupted thread, `shutdown()` neither flushes nor stops the Optimizely event processor:

1. `BatchEventProcessor.close()` starts with an interruptible `put` (`:104`), which throws at once and clears the flag.
2. `SafetyUtils.tryClose` (`:41-43`) swallows the exception.
3. `shutdown()` then stops the processor's executor and closes the HTTP client that the event handler shares (`OptimizelyProvider.scala:529`). Even the batch flushed at that point fails, with "Connection pool shut down".

One or two dispatcher threads per provider stay alive. The only traces are that error and a WARN that doesn't name the cause.

**Limits**
- `OptimizelyProvider.scoped` is not affected (measured), and `layer` uses the same finalizer.
- The interrupt must land outside the SDK. One that lands inside `track()` is swallowed by `PollingProjectConfigManager.getConfig()` (`:160-168`).
- Through `OpenFeatureAPI.shutdown()` and `multiProvider`, conversions are lost but the caller keeps its flag.

## Trigger scenario

1. A worker owns a provider from `OptimizelyProvider.make` with batched events, the default.
2. It takes orders from a queue and calls `track()` for each one.
3. The application cancels it with `Future.cancel(true)` while it waits in `queue.take()`.
4. The worker restores its interrupt flag and calls `provider.shutdown()` in `finally`.

## Developer intent

- **Documented contract:** `docs/optimizely.md:126-134` says shutdown waits for the queue, and that only events still queued when `closeTimeout` runs out are dropped. It makes no exception for an interrupted caller.
- **Original goal:** #453, implemented by #520, says "Shutdown closes the processor; no lingering threads."
- **Wrong comment:** `OptimizelyProvider.scala:294-296` says `optimizely.close()` "has flushed the event processor by then". That is false on an interrupted thread.
- **Precedent:** for `CachingProvider` (#1214), the maintainer decided that shutdown on an interrupted thread must still reach the wrapped provider and leave the flag set. `LongAwareMultiProvider` already works that way.
- **Known status:** I found no report of this in the project's or the Optimizely SDK's tracker, and upstream `main` (`6cb1d01c`, 2026-12-30) has the same `shutdown()`. #1214 has a different site and mechanism. The finding calls it open, but #1273 closed it on 2026-12-30.

## Reproduction result

**PASS at Level 0.** Command, from the `zio-openfeature` run directory:

`timeout 14m bash .specular-output/repro/test_bugCR-D-20_interrupted_shutdown.sh`

Excerpt from the saved log:

```
checkout: f5621196ce3d0a6a8e4ec08432adf559a6006c52, changed files: 0
java:     openjdk version "17.0.13" 2024-10-15

[0] BatchEventProcessor.close() called directly on an interrupted thread
  threw java.lang.InterruptedException at ArrayBlockingQueue.put:367 <- BatchEventProcessor.close:104; flag now false

[A] five conversions pending; wired as in production
  accepted by track():      5 5 5 5 5 5 5 5 5 5 5 5
  reached the endpoint:     0 0 0 0 0 0 0 0 0 0 0 0
  lost:                     60 of 60, in 12 of 12 rounds
  interrupt flag:           set before the close in 12 of 12, set after it in 0 of 12
  close returned after:     3 0 0 0 0 0 0 0 0 0 0 0 ms
  dispatcher threads left:  12
  logged, 12 times:        Exception in thread "optimizely-event-dispatcher-thread-n" java.lang.IllegalStateException: Connection pool shut down
  logged, 12 times:        WARN com.optimizely.ab.internal.SafetyUtils - Unexpected exception on trying to close com.optimizely.ab.event.BatchEventProcessor.

[A, control] stopped by a message
  accepted by track():      5 5 5 5 5 5
  reached the endpoint:     5 5 5 5 5 5
  lost:                     0 of 30, in 0 of 6 rounds
  interrupt flag:           set before the close in 0 of 6, set after it in 0 of 6
  close returned after:     4 4 2 3 3 2 ms
  dispatcher threads left:  0
  logged:                   nothing

[G] does anything repair A, B and C later?
  at the end of the run, after a GC: 60 of their 60 dispatcher threads are alive
  after a second shutdown() of each provider, on a thread that is not interrupted: 0 threads alive; conversions still missing 60, 300, 15 (60, 300, 15 before)

[summary]
  A: lost 60 of 60 conversions, in 12 of 12 rounds; caller's flag lost in 12; processor's close failed at once in 12, was interrupted while waiting in 0; 12 dispatcher threads left
  B: lost 300 of 300 conversions, in 12 of 12 rounds; caller's flag lost in 12; processor's close failed at once in 12, was interrupted while waiting in 0; 24 dispatcher threads left
  C: lost 15 of 300 conversions, in 3 of 12 rounds; caller's flag lost in 12; processor's close failed at once in 12, was interrupted while waiting in 0; 24 dispatcher threads left
  D: lost 60 of 60 conversions, in 12 of 12 rounds; caller's flag lost in 0; processor's close failed at once in 11, was interrupted while waiting in 1; 11 dispatcher threads left
  E: lost 30 of 30 conversions, in 6 of 6 rounds; caller's flag lost in 6; processor's close failed at once in 6, was interrupted while waiting in 0; 6 dispatcher threads left
  F: lost 30 of 30 conversions, in 6 of 6 rounds; caller's flag lost in 0; processor's close failed at once in 5, was interrupted while waiting in 0; 5 dispatcher threads left
  controls (nothing lost, no thread left, nothing logged): all clean
  DEFECT SHOWN at Level 0 (29 s)
exit=0
```

The proof is in A: 0 conversions arrived in every cancelled round, against 5 of 5 in every control round. The other parts are:

| Part | Setup |
|---|---|
| B | cancelled right after a burst of 25 |
| C | real `OptimizelyProvider.make` with an injected event handler |
| D | closed through `OpenFeatureAPI.shutdown()` |
| E | closed through `CircuitBreakerProvider` |
| F | closed through `multiProvider` |

Four runs gave the same result, three on JDK 21.0.5 and the saved one on JDK 17.0.13. A, D, E and F lost everything each time, and B lost 290 to 300 of 300.

**What this does not show directly**
- **Production wiring was rebuilt by hand (A, B, D, E, F).** The factory's own event handler posts to Optimizely's servers, so I did not run it.
- **Loss through the real factory (C) is a race.** It hit 1 to 7 of 12 rounds, because the injected handler has its own HTTP client. The failed close, lost flag and leftover threads occurred in every round.
- **I rewrote the pass criteria once,** after an earlier run showed that C is a race. They were fixed before these four runs.

## Recommendation

Run the closes on their own thread, wait through interrupts, then restore the caller's flag:

```scala
if (closeOnShutdown) {
  val closing = new Thread(
    () => { val _ = Try(optimizely.close()); ownedResources.foreach(r => Try(r.close())) },
    "optimizely-shutdown"
  )
  closing.setDaemon(true)
  closing.start()
  var interrupted = false
  while (closing.isAlive)
    try closing.join()
    catch { case _: InterruptedException => interrupted = true }
  if (interrupted) Thread.currentThread().interrupt()
}
```

- **Tested:** with this change the reproduction lost nothing, left no threads and kept the flag in three runs, one of them compiled by the project's own build. I did not run the module's own test suite with it.
- **Trade-off:** an interrupted caller now waits for the close, which is designed to fit the provider's 10-second shutdown bound.
- **Simpler fix, not enough:** clearing the flag before the closes and restoring it afterwards still lost conversions in D and F, when the interrupt arrived during the close.
- **Also needed:** a test in `OptimizelyEventDispatchSpec` for `shutdown()` on an interrupted thread (all conversions arrive, no dispatcher thread left, flag still set), and a corrected comment at `OptimizelyProvider.scala:294-296`.

The evidence is in `confirmation/CR-D-20/investigation.md`, and `issue.json` passes validation.
