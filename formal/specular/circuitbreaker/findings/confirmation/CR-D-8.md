# CR-D-8

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:462-464 (also :176-179)
- **Severity**: Medium
- **Reproduction test**: `repro/test_bugCR-D-8_getstate_error.scala`, run by the `.sh` next to it (Level 0)
- **Persistent record**: `confirmation/CR-D-8/issue.json` (validated)

## Description

`CircuitBreakerProvider` polls the delegate's `getState()` before an evaluation, through `scala.util.Try` (`:462-464`). `Try` does not catch a `LinkageError` (such as `NoClassDefFoundError`) or a `StackOverflowError`. When `getState()` ends with one of these, the flag read that polled throws it into the application. The SDK's client does not stop it, because it catches only `Exception` (`OpenFeatureClient.java:224`, SDK 1.23.0).

The circuit also stays closed. The poll runs before the breaker takes a permit, so the failure is not counted and the next poll throws again. An ordinary exception from `getState()` opens the circuit instead, and the same error from an evaluation counts as a failure (`:391-396`).

The wrapper's own `getState` has the same gap, because it catches only `Exception` (`:176-179`).

## Trigger scenario

1. An application registers a provider wrapped in `CircuitBreakerProvider`. It starts healthy and serves flags.
2. The provider degrades, and its `getState()` now ends with a `LinkageError` or a `StackOverflowError`. In the test, the first comes from an object whose initializer needs a missing resource, and the second from a recursion that goes too deep.
3. The next read after `stateCheckInterval` (1 s by default) polls. The error passes through the breaker and the SDK's client into the calling thread.
4. Every later poll does the same for as long as `getState()` fails. After a failed class initialization, that is the rest of the JVM's life.

If the provider is already in this state at start-up, `setProviderAndWait` throws the error. A `FeatureFlags` build over a fallback chain fails instead of starting on the fallback.

## Developer intent

The evidence points to an oversight:

- **Changelog:** `CHANGELOG.md:409-414` (#891) says a provider's `StackOverflowError` no longer exits the JVM and that `CircuitBreakerProvider` "count[s] it as a delegate failure". It covers evaluations, `track`, `initialize` and `shutdown`, but not `getState()`.
- **Docs:** `docs/testing-providers.md:83` says "the extras wrappers also absorb a provider's `StackOverflowError`".
- **Known gap in `Try`:** `FeatureFlagError.scala:200-208` notes that `Try` would let a `LinkageError` through, and catches it there.
- **Existing test:** `CircuitBreakerProviderSpec.scala:794` expects `ERROR` when the delegate's `getState` throws, but only tries a `RuntimeException`.
- **Against:** PR #113 (closed, unmerged, about hooks) says `VirtualMachineError` and `LinkageError` propagate. It predates #891.

**Prior reports:** a search on 2026-12-28 of issues and PRs in all states, and of the file's history, found no report of this. The closest is #1221 (open), which concerns interrupted callers at the same line. The file is identical on upstream `main` (474dfbce).

## Reproduction result

The defect reproduces at Level 0: public API, default configuration, real time, and unmodified source at 85046bc. The JVM raises both errors itself; the test throws neither by hand. All 9 control tests pass and all 10 tests with an error in `getState()` fail, on Scala 3.3.9 and on 2.13.18.

Excerpt from `repro/test_bugCR-D-8_getstate_error.log` (each read runs on its own thread with no try/catch):

```
source:  85046bc2188b10d48690d5d7a7eb1c93340d9a11
main code files that differ from it: 0

[CR-D-8] == SDK client, getState() ends with a LinkageError
[CR-D-8]    healthy:                  true
[CR-D-8]    degraded, read 1:         WORKER THREAD DIED of java.lang.NoClassDefFoundError: Could not initialize class zio.openfeature.extras.VendorStatusCodes$
   ... reads 2 to 7 are the same ...
[CR-D-8]    evaluations that reached the provider in those 7 reads: 0
[CR-D-8]    circuit after 7 reads (failureThreshold is 5): Closed
[CR-D-8]    at CircuitBreakerProvider.delegateState(CircuitBreakerProvider.scala:439)
[CR-D-8]    at CircuitBreakerProvider.doCheckDelegateState(CircuitBreakerProvider.scala:463)
[CR-D-8]    at CircuitBreakerProvider.protect(CircuitBreakerProvider.scala:320)
[CR-D-8]    at OpenFeatureClient.evaluateFlag(OpenFeatureClient.java:213)

[CR-D-8] == SDK client, control, getState() throws an exception
[CR-D-8]    degraded, read 1:         false (Circuit breaker rejected: open for 0ms due to delegate state poll reported unhealthy, resets after 30000ms)
[CR-D-8]    circuit after 7 reads (failureThreshold is 5): Open(3596498848576250,Polled,false)

[CR-D-8] == SDK client, 100 reads in about 5 s, getState() ends with a LinkageError
[CR-D-8]    threads that died: 5; reads served by the provider: 95; defaults served: 0; circuit afterwards: Closed

[CR-D-8] == FeatureFlags over firstSuccessful(breaker(vendor), env vars), getState() ends with a LinkageError
[CR-D-8]    healthy: true; degraded, booleanOrDefault("flag", false): false, false, false, false
[CR-D-8] == FeatureFlags over firstSuccessful(breaker(vendor), env vars), control, getState() throws an exception
[CR-D-8]    healthy: true; degraded, booleanOrDefault("flag", false): true, true, true, true

[CR-D-8] == degraded from the start, getState() overflows the stack
[CR-D-8]    api.setProviderAndWait: WORKER THREAD DIED of java.lang.StackOverflowError: null

[CR-D-8] == CircuitBreakerProvider.getState, getState() overflows the stack: THREW java.lang.StackOverflowError: null

9 tests passed. 10 tests failed. 0 tests ignored.
RESULT: CR-D-8 REPRODUCED
```

The `StackOverflowError` cases behave the same way in every scenario.

**Checklist**

1. **Level 0 or 1 alone: yes, Level 0.** The 1.1 s pauses only make each read poll; no race is involved.
2. **Level 2 or 3 pre-condition: not applicable.** No state was injected and no source was patched. A delegate that throws from `getState()` is within the stated assumptions.
3. **Real consumers:**
   - Application code that calls the SDK's client: the error leaves through `OpenFeatureClient.java:224`.
   - Callers of `FeatureFlags` over the stack the docs recommend (`examples/docs/src/main/scala-3/snippets/Extras.scala:59-67`): `FirstSuccessfulStrategy.java:44` catches only `Exception`, so the fallback is never asked. They get `false` although the provider and the fallback both have `true`.
4. **Permanent or masked: it persists and is not masked.** All 7 polls failed, and the circuit was still closed with a threshold of 5. `FeatureFlags` hides the throw but still returns the wrong value.

## Recommendation

Convert the error in `delegateState()` (`:439`), the one method both sites call:

```scala
private def delegateState(): ProviderState =
  try ProviderCalls.guard(underlying.getState)
  catch {
    case e: VirtualMachineError => throw e
    case e: Error               => throw new GeneralError("getState() failed", e)
  }
```

`ProviderCalls.guard` already turns a `StackOverflowError` into an exception. `OutOfMemoryError` and the other `VirtualMachineError`s stay fatal, as #891 decided.

This was tested in a throwaway clone (`confirmation/CR-D-8/fixcheck/fix.patch`). All 19 tests pass on both Scala versions, and the 20 existing extras specs that use the wrapper still pass on Scala 3 (246 tests).

- **Effect to expect:** the circuit now opens, as it already does for an exception. A provider whose `getState()` fails but whose evaluations still work is then rejected. In the 100-read run it served 18 reads instead of 95, and no read threw.
- **Regression test:** the spec follows the project's formatting and can move to `extras/src/test/scala/zio/openfeature/extras/GetStateErrorSpec.scala`.
- **Separate problem in core:** `FeatureFlagsFactories.scala:26` calls `getState()` unguarded. A `StackOverflowError` right after `initialize()` ended the JVM (exit status 255), with and without the breaker. `ManagedProvider.scala:169` also reads `getState()` through `Try`; that one was only read, not run.
