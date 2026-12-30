# CR-D-7

Status: REPRODUCED
Run: zof-caching-1

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:445
- **Severity**: Low (filed as Medium, but its circuit-breaker consequence does not hold)
- **Reproduction test**: `repro/test_bugCR-D-7_run.sh`, which runs `test_bugCR-D-7_scoped_waiter_interrupt.scala` and `test_bugCR-D-7_spec.scala` (Level 0/1)

## Description
`CachingProvider.scoped` (`:466-468`) runs `make` inside `ZIO.acquireRelease`, where interruption is off. `make` captures that runtime (`:445`), and every evaluation starts its fiber with the same flags (`:319`).

A caller that joins another caller's lookup therefore waits uninterruptibly. One interrupt of its thread has no effect until the other caller's provider call ends. Wrappers built by `make` and `apply` free the thread within milliseconds.

Two parts of the finding need correcting:
- **The breaker example is wrong.** Timed-out waiters behind a `CircuitBreakerProvider` leave no blocked thread. ZIO's `attemptBlockingInterrupt` interrupts repeatedly, and the second interrupt frees the thread.
- **"No effect" holds for one interrupt only.** The callers affected are those that interrupt once, as `Future.cancel(true)` does.

## Trigger scenario
1. An application registers a cache built by `scoped`, as in `docs/extras.md`.
2. Caller A reads an uncached flag, and its provider call is slow.
3. Caller B, JVM code using the SDK's Java client on its own pool, reads the same flag with the same context and joins A's lookup.
4. B's deadline passes and it calls `Future.cancel(true)`. B's pool thread stays blocked until A's provider call ends.

## Developer intent
- `docs/extras.md:32` says "`scoped` is `make` plus a finalizer", with no mention of a difference on interrupt.
- The scaladoc (`CachingProvider.scala:138-141`) says a joined caller retries "unless its own thread is interrupted", so an interrupt is an expected input.
- The maintainers treated the same captured runtime in `CircuitBreakerProvider.scoped` as a bug (#1166, fixed by PR #1182). Neither thread mentions `CachingProvider`.
- `CachingProvider.scala` on `main` (4de0e26) is identical to the pinned file, and I found no report of this mechanism here.

## Reproduction result
**PASS**, the bug triggers. Command: `bash .specular-output/repro/test_bugCR-D-7_run.sh` (exit 0, about 45 s). It uses the public API, the SDK's own client and a real loopback HTTP service. Excerpt from `logs/final-pinned.log`:

```
[  4445 ms] single/make: still blocked 1 s after one interrupt: 0 of 5; thread freed 0..3 ms after the first interrupt; provider calls once the flag is read again: 2
[  4450 ms] single/make-in-uninterruptible: still blocked 1 s after one interrupt: 5 of 5; thread freed 2824..2833 ms after the first interrupt; provider calls once the flag is read again: 1
[  4455 ms] single/scoped: still blocked 1 s after 2 interrupts: 0 of 5; thread freed 102..106 ms after the first interrupt; provider calls once the flag is read again: 1
[  4456 ms] single/scoped: still blocked 1 s after one interrupt: 5 of 5; thread freed 2815..2831 ms after the first interrupt; provider calls once the flag is read again: 1

[  4804 ms] make: the pool ran its next task 1 ms after the cancel
[  4801 ms] scoped: 1000 ms after the cancel: 4 of 4 pool threads still held by the cache; next task done: false
[  8602 ms] scoped: the pool ran its next task 4807 ms after the cancel

[ 33727 ms] scoped: 30000 ms after the cancel: 4 of 4 pool threads still held by the cache; next task done: false
[ 33728 ms] scoped: the service answers now
[ 33755 ms] scoped: the pool ran its next task 30034 ms after the cancel

[  2545 ms] make, fixed pool: a read allowed 300 ms: close() returned after 311 ms, the read's thread ended after 311 ms (provider calls: 1)
[  8648 ms] scoped, fixed pool: a read allowed 300 ms: close() returned after 6043 ms, the read's thread ended after 6043 ms (provider calls: 1)

[  5903 ms] breaker(make) over cache(scoped): 1 s after the 300 ms timeout, 0 of 20 waiters still hold a thread; 21 of 21 callers have returned; fibers left behind: 22

  + built by apply
  + built by make
  - built by scoped
2 tests passed. 1 tests failed. 0 tests ignored.
```

- **The bug:** the `scoped` lines with one interrupt show it. The expected behaviour is that of `make`.
- **The cause:** `make-in-uninterruptible` is `make` run with interruption off, and it blocks the same way.
- **Through the build:** the spec fails on `scoped` only, on Scala 3.3.9 and 2.13.18.
- **Not affected:** reads through `FeatureFlags` behave the same for `make` and `scoped`, because it never interrupts.
- **Separate bug:** a breaker built by `scoped` never times out at this commit, whatever the cache. That is #1166.

## Recommendation
Make the evaluation interruptible where it runs, at `CachingProvider.scala:319`:

```diff
-      Unsafe.unsafe(implicit u => runtime.unsafe.run(effect))
+      Unsafe.unsafe(implicit u => runtime.unsafe.run(effect.interruptible))
```

- **Tested on the pinned code:** no waiter stays blocked, the new spec passes 3 of 3, and the ten existing caching and wrapper specs pass (123 tests). I did not run the full test suites.
- **Ship it with or after the MC-1 fix.** This bug currently hides MC-1's effect for `scoped`. Once fixed, an interrupted waiter drops the running lookup's entry, and the next read calls the provider again.
- **Add the spec.** It is in the worktree, untracked, as `extras/src/test/scala/zio/openfeature/extras/CachingInterruptedWaiterSpec.scala`.
- **Workaround until then:** build with `make` or `apply` and shut the wrapper down yourself.

`issue.json` is written and passes `specular findings validate`.

## Checklist
1. **Level 0 or 1 alone?** Yes. It uses the public API and normal operations; sleeps only order and observe the callers.
2. **Injected state or source patch?** None, so not applicable.
3. **Which real caller sees a wrong outcome?** The SDK client's call at `OpenFeatureClient.java:300` into `CachingProvider.scala:349` does not return, so the JVM code behind it loses its pool threads.
   - `docs/providers.md:103` documents that such code shares the global API.
   - My harness plays that caller with standard `java.util.concurrent` calls. Nothing shipped in the repository or the SDK interrupts an evaluation thread exactly once.
4. **Permanent, resolved or masked?** Not masked on this path.
   - The hold lasts as long as the other caller's provider call. With a service that did not answer, all 4 threads were still held after 30 s.
   - Only the provider's answer or a second interrupt ends it, and `cancel(true)` sends one. By then the deadline has been missed and the pool has stalled.
   - On the circuit-breaker path, ZIO's repeated interrupts do mask it.
