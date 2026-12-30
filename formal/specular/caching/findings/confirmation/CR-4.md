# CR-4

Status: REPRODUCED
Run: zof-caching-1

**The race in this finding's title is not a defect. I reproduced a different defect in the same lines, and the verdict is for that one.** If `shutdown()` runs on a thread that is already interrupted, its own cache invalidation throws. The wrapped provider is then never shut down.

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:219
- **Reproduction test**: `repro/test_bugCR-4_interrupted_shutdown.scala`, Level 0, run by `repro/test_bugCR-4_run.sh`
- **Persistent record**: `confirmation/CR-4/issue.json` (validated); evidence in `confirmation/CR-4/investigation.md`

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0: public API only, source unchanged.
2. **Injected pre-condition?** None was needed.
3. **Who observes the wrong outcome?** The SDK (`ProviderRepository.java:311`, `multiprovider/MultiProvider.java:294`) and the library (`ManagedProvider.scala:540`) call `shutdown()`. The application is left with a provider that is still running.
4. **Is it permanent?** Yes. `shutdownRan` is already set (:217), so a second `shutdown()` on a clean thread does nothing. The test shows 0 delegate shutdowns after both calls.

## Description
`shutdown()` calls `invalidateAllNow()` (:219) before `try underlying.shutdown() finally super.shutdown()` (:220-221). `invalidateAllNow()` (:393-396) runs a ZIO fiber on the calling thread. If that thread's interrupt flag is set, ZIO ends the fiber before its first step and clears the flag, and `getOrThrowFiberFailure()` throws.

- **Effect:** the wrapped provider keeps its poller, connections and threads, and the cache still serves old entries.
- **Silent:** the error is a `zio.FiberFailure`, which is not an `Exception`. The SDK catches only `Exception`, so it logs nothing (read from its source, not observed).
- **Spreads:** an SDK `MultiProvider` also skips its remaining members.

## Trigger scenario
I ran each of these:
1. An application calls `provider.shutdown()` on an interrupted thread.
2. `OpenFeatureAPI.shutdown()` is called on an interrupted thread, so the SDK interrupts its provider threads at once.
3. Nobody interrupts anything by hand. An SDK `MultiProvider` holds a slow member, then `CachingProvider`, then a third member. After 3 s the SDK interrupts the shutdown thread, the slow member passes the interrupt on, and `CachingProvider.shutdown()` runs next on that thread. The same happens when a `FeatureFlags.fromProvider` layer closes.

`CachingProvider.scoped` and the library's own `FeatureFlags.multiProvider` chain are not affected (both measured).

## Developer intent
- The comment at :213-215 says "the delegate must see only the first" shutdown; here it sees none.
- `EventBridge.scala:551-553` handles this same ZIO behaviour on purpose, and `FiberFailures.scala` documents that a `FiberFailure` escapes the SDK's `catch (Exception)`.
- The ordering dates from the first version of the file (94a548c, released since v0.7.0). #489 protected `super.shutdown()` but left the invalidation unprotected.
- No existing test shuts a wrapper down on an interrupted thread.
- I found no earlier report in issues, pull requests (open, closed or recently merged) or zio/zio. The nearest are #258, #450 and #1130, each a different mechanism.

## Reproduction result
**PASS (bug triggered)** with the repository's own build on JDK 21.0.5:

`JAVA_HOME=<JDK 21> bash repro/test_bugCR-4_run.sh <worktree> shutdown`

```
[CR-4] direct | the delegate on its own: shutdown() threw nothing and called the delegate's shutdown() 1 times, interrupt flag afterwards: true; 2 times in all after a second shutdown() on a clean thread, still polling: false; asked before the change: 'version 0 STATIC', after the shutdown: 'version 1 STATIC'
[CR-4] direct | CircuitBreakerProvider: shutdown() threw nothing and called the delegate's shutdown() 1 times, interrupt flag afterwards: true; 1 times in all after a second shutdown() on a clean thread, still polling: false; asked before the change: 'version 0 STATIC', after the shutdown: 'version 1 STATIC'
[CR-4] direct | CachingProvider: shutdown() threw zio.FiberFailure (an Exception: false) and called the delegate's shutdown() 0 times, interrupt flag afterwards: false; 0 times in all after a second shutdown() on a clean thread, still polling: true; asked before the change: 'version 0 STATIC', after the shutdown: 'version 0 CACHED'
[CR-4] SDK | the delegate on its own: never shut down, and still polling, in 0 of 100 rounds
[CR-4] SDK | CircuitBreakerProvider: never shut down, and still polling, in 0 of 100 rounds
[CR-4] SDK | CachingProvider: never shut down, and still polling, in 100 of 100 rounds
[CR-4] MultiProvider, OpenFeatureAPI | second member CachingProvider: its delegate was shut down 0 times, still polling: true; the third member was shut down 0 times, still polling: true
[CR-4] MultiProvider, FeatureFlags.fromProvider | second member CachingProvider: its delegate was shut down 0 times, still polling: true; the third member was shut down 0 times, still polling: true
[CR-4] scoped | delegate shut down 1 times
9 tests passed. 4 tests failed. 0 tests ignored.
```

The `CachingProvider` lines show the bug, and those are exactly the four failing tests. Expected is one delegate shutdown and no polling. The provider on its own and `CircuitBreakerProvider` gave that in every case, including the four `MultiProvider` lines left out above. Full log: `confirmation/CR-4/logs/interrupted-shutdown.log`.

**The race in the title: no violation** (`test_bugCR-4_direct_invalidate_shutdown.scala`, 22 of 22 tests pass)

| Level | What ran | Violations |
|---|---|---|
| 0 | 3.9 million evaluations on real threads | 0 |
| 1 | 7.2 million orders of the individual steps: every order for two callers and one invalidation, up to 3 or 4 preemptions for most larger casts, 200,000 random | 0 |
| 2 | what an interrupted or overlapped invalidation leaves behind | 0 |
| 3 | random pauses added to the source | 0 |

- The same harness caught all 7 deliberately broken copies of the source.
- My step scheduler had a flaw that miscounted one order. I fixed it and reran everything; `investigation.md` has the details.

## Recommendation
Let `shutdown()` reach the delegate whatever the invalidation does, and set the interrupt flag aside while it runs:

```scala
lane.close()
try invalidateAllNow()
finally
  try underlying.shutdown()
  finally super.shutdown()

private def invalidateAllNow(): Unit = {
  val interrupted = Thread.interrupted() // ZIO ends a fiber at once on an interrupted thread
  try Unsafe.unsafe { implicit u => runtime.unsafe.run(invalidateAll).getOrThrowFiberFailure() }
  finally if (interrupted) Thread.currentThread().interrupt()
}
```

A patched copy with this change passes all 13 shutdown tests. I did not run the project's own test suite against it. The new spec can serve as the regression test.

**Also seen, not part of this verdict**
- **Same root cause in `cached` (:327-330):** evaluating a cached flag on an interrupted thread returns the right value, but clears the caller's interrupt flag and drops the valid entry. A file named `test_bugCR-1_other_interrupted_cleanup.scala` in `repro/` may cover this; I did not open it.
- **New path to #586:** a joiner still gets another caller's error-code result, because only thrown failures are retried (:328).
- **Cost of the clear:** one invalidation can cost two extra provider calls per flag, not the one the brief counts. The answers stay correct.
