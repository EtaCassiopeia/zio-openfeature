# CR-D-8

Status: REPRODUCED
Run: zof-caching-1

# CR-D-8: An interrupted waiter throws a raw InterruptedException and loses its thread's interrupt flag

- **Source**: Code Review
- **Novelty**: NEW. I searched issues and PRs in every state (titles, bodies, comments), the newest 40 of each, and security advisories. Nothing reports this mechanism at this site, and `CachingProvider.scala` has no upstream commit newer than the pin.
- **Location**: `extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:318-319`
- **Severity**: Medium as filed. I would call it low to medium, because only code that uses the Java SDK client or the provider directly is affected.

## Description

`run` in `cached` treats `runtime.unsafe.run` as if it always returned an `Exit`. ZIO 2.1.27 instead rethrows the `InterruptedException` of a thread interrupted while it waits (`Runtime.scala:139-147`). The exception skips both the retry guard (:328) and `toOpenFeatureError` (:340). The wait has already cleared the thread's interrupt flag, and nothing sets it again.

The two effects differ in weight:
- **Raw exception:** the SDK client contains it, so the caller only sees error `GENERAL` with a null message.
- **Lost interrupt:** nothing contains this one. The application's request to stop disappears.

The same cause reaches further than the title. With wrappers from `apply` or `make`, ZIO also takes the flag in two other cases:
- **The provider set the flag again:** it is lost anyway.
- **The thread was already interrupted when it read a cached flag:** the flag is lost, the :328 guard lets the retry through, a good entry is evicted, and an extra provider call is made.

## Trigger scenario

1. A remote-backed provider is wrapped in `CachingProvider` and registered with the SDK.
2. Several pool threads read one flag. One runs the provider call and the others wait for it.
3. The application calls `shutdownNow()` during that call.
4. Each waiter gets the default value with its interrupt flag clear, so its next blocking call or `while (!isInterrupted)` loop carries on.

**Not affected:**
- `FeatureFlags` evaluates through `ZIO.attemptBlocking`, which never interrupts the thread (from the code, not run).
- The circuit breaker's timeout does interrupt a waiter, but ZIO clears that thread's flag itself (also from the code).
- With the contrib OFREP provider the wrapper adds no loss, because that provider already drops the flag. flagd's RPC mode keeps it.

## Developer intent

- The comment at :337-339 and #258 require failures to leave as an `OpenFeatureError`.
- The repo restores the flag at its other sites: `EventBridge.scala:551-570`, `LongAwareMultiProvider.scala:223,257` and `OrderedEmitter.scala:90-92`. In #789 the maintainer called a handler that "swallows the interrupt flag" wrong.
- #475 noted the ZIO change only as something to check. The test it led to interrupts the thread that runs the lookup, never a waiter.
- `formal/caching/README.md:112` says nothing interrupts the fiber `unsafe.run` starts, which is not true of a waiter.

## Reproduction result

**PASS at Level 0**, 3 of 3 rounds, on unmodified 85046bc. The run used the real SDK client, the public constructors, an HTTP-backed provider that handles interrupts properly, and `ExecutorService.shutdownNow()`.

Command: `repro/test_bugCR-D-8_run.sh repro <worktree> 3`

```
source 85046bc, changed main sources: 0
JDK 21.0.5+11-LTS, 10 cores
-- round 1 of 3
A  unwrapped (control): provider calls=4; awaitTermination(10 s)=true after 12 ms; workers still running=0 of 4
     worker 1: default/ERROR, error GENERAL, message the flag request was interrupted, interrupt flag true; ended=true
...
A  CachingProvider.apply: provider calls=1; awaitTermination(10 s)=false after 10005 ms; workers still running=4 of 4
     worker 1: default/ERROR, error GENERAL, message null, interrupt flag false; ended=false
...
     a running worker is WAITING in java.util.concurrent.LinkedBlockingQueue.take
     after a second shutdownNow(): awaitTermination(5 s)=true
...
B  CachingProvider.apply
     string   threw java.lang.InterruptedException(null), interrupt flag false, 0 ms after the interrupt
...
C  CachingProvider.apply
     interrupted during its own provider call: threw dev.openfeature.sdk.exceptions.GeneralError(the flag request was interrupted), interrupt flag false, 1 ms after the interrupt
     interrupted before it reads a flag already read once: answered TARGETING_MATCH, interrupt flag false, 1004 ms after the interrupt; provider calls it made=1; the next reader is answered TARGETING_MATCH
...
RESULT A  unwrapped (control): workers that never stopped, by round: 0, 0, 0
RESULT A  CachingProvider.apply: workers that never stopped, by round: 4, 4, 4
RESULT A  CachingProvider.make: workers that never stopped, by round: 4, 4, 4
RESULT A  CachingProvider.scoped: workers that never stopped, by round: 3, 3, 3
RESULT B  waiters that got a non-OpenFeatureError and lost their interrupt flag: 18 of 18
BUG REPRODUCED
```

- **Expected versus actual:** the unwrapped provider's workers all stop within 12 ms with the flag set. With the wrapper, 3 or 4 of 4 never stop.
- **Right defect:** the stack trace runs `cached:327` → `run:319` → ZIO's `Runtime.run`. The 18 waiters cover all six getters and all three constructors.
- **Failing spec:** both tests in `repro/test_bugCR-D-8_spec.scala` fail at the pin.
- **Root-cause control:** I changed only `run`, reran, then reverted. Every worker stopped, 0 of 18 waiters lost the flag, and the extras suite passed (441 tests, including the new spec).

**Checklist**
1. **Level 0 or 1 alone?** Yes, Level 0.
2. **State injection or source patch?** Not used to trigger it.
3. **Who observes the wrong outcome?** The SDK's `OpenFeatureClient.evaluateFlag` (`OpenFeatureClient.java:212-233`) receives the raw exception and reports a null message. The application's pool worker behind it never stops. That worker is the reproduction's own code, written as a standard `shutdownNow()` worker; no caller inside this library is affected.
4. **Permanent or masked?** Permanent. Workers were still blocked 10 s later and stopped only on a second interrupt. `ThreadPoolExecutor` hides the loss only for a task that ends by itself soon after the read.

## Recommendation

- **Fix `run`:** catch the `InterruptedException`, set the flag again, and return an interrupted `Exit`, so the existing guard and `toOpenFeatureError` handle it. Also restore a flag that ZIO took. The tested version is `confirmation/CR-D-8/candidate-fix.patch`.
- **Decide one side effect:** with that patch, an already-interrupted caller of an `apply` or `make` wrapper gets an error instead of the cached value, while `scoped` still serves it.
- **Add the spec and correct `formal/caching/README.md:111-113`.**
- **Check the breaker:** `CircuitBreakerProvider.scala:365-367` has the same `unsafe.run` shape. I did not test it.
