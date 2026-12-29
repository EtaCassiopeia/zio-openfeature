# MC-5

- **Source**: MC
- **Novelty**: KNOWN (cite: https://github.com/EtaCassiopeia/zio-openfeature/issues/1221; fix-status: unfixed)
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:391

#1221 was filed at 14:35:47Z on 2026-12-28. The first full reproduction here had finished at 14:23Z, and a listing of the newest issues shortly before did not show it. At 14:45Z it had no pull request or branch.

## Description

`CircuitBreakerProvider` waits for each evaluation on the calling thread (`:365-367`). If that thread is interrupted, the wait ends with an interrupt. That falls into `case e: Throwable` (`:391-396`), which calls `recordFailure`, so a caller that gave up is counted as a provider that failed.

- **Everyone else is locked out:** five such calls in a row (the default `failureThreshold`) open the circuit of a healthy provider, and every reader is rejected for `resetTimeout`.
- **One is enough for a probe:** a single interrupted half-open probe opens the circuit again.
- **The interrupted caller:** it gets `Circuit breaker: delegate failed: null` and loses its interrupt flag.

Three cases go beyond the counterexample:
- A thread interrupted before the call is counted, although the provider is never called.
- `evaluationTimeout = Duration.Infinity` is affected.
- `CircuitBreakerProvider.scoped` is affected.

## Trigger scenario

1. A flag server is healthy and answers in 250 ms, half the default `evaluationTimeout`.
2. Java code reads the flag on a pool with a 100 ms budget and calls `cancel(true)` when it runs out.
3. The fifth cancelled read opens the circuit, and all other readers are rejected.

Two other triggers:
- **`shutdownNow()`** on a pool whose workers then read a flag.
- **The library itself:** a breaker around a failover chain interrupts the secondary's own breaker when its timeout passes. No application code interrupts anything.

**Correction to the finding:** an outer timeout triggers this only if it interrupts the thread. `FeatureFlags`' own timeout and a ZIO `.timeout` do not, so those reads are victims but never the cause.

## Developer intent

The maintainers treat this as a defect, and nothing in the code, tests or history defends it.

- **#1221** (labels `bug`, `concurrency`) says a probe whose caller is interrupted "must neither open the circuit again nor keep the slot".
- **docs/extras.md:189** lists what counts as a failure: a call that is too slow, throws, or returns certain codes. An interrupted caller is not mentioned.
- **#586** fixed the same kind of problem in `CachingProvider`: "one caller's timeout or interruption can fail other callers".
- **#1217** decides that an interrupted `CachingProvider` caller gets `GeneralError("Evaluation was interrupted")` and keeps its flag.
- **The nearest contrary text** is "Fails closed" (`:416-417`), which is about error codes the provider returned or threw.

## Reproduction result

It triggers at Level 0, with a real OFREP provider over HTTP, `FeatureFlags` and the Java SDK client. Run it with `repro/test_bugMC-5_interrupted_caller.sh` (exit 0 means reproduced).

In the output, a "patient read" is a `FeatureFlags.boolean` call that does not give up. `Read(value, error, interrupted)` is what a cancelled caller got. Excerpt from `repro/test_bugMC-5_interrupted_caller.log`:

```
commit 85046bc2188b10d48690d5d7a7eb1c93340d9a11
changes to tracked files: none
...
[control outage] 5 callers gave up with cancel(false)
[control outage] a patient read about once a second: 0 rejected by the breaker, then Right(true)
[control outage] the first answer came after 264 ms
...
[MC-5 outage] 5 callers gave up with cancel(true)
[MC-5 outage] a patient read about once a second: 24 rejected by the breaker, then Right(true)
[MC-5 outage] the first answer came after 30687 ms
[MC-5 outage] the provider, asked directly each time: true true true true true true true true true true true true true true true true true true true true true true true true true
...
[MC-5 callers] caller 5 gave up after 100 ms with cancel(true); its read got Some(Read(false,Some(Circuit breaker: delegate failed: null),false))
[MC-5 callers] requests the server got from them: 5
[MC-5 callers] a patient read gets: no value, ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 1ms due to consecutive failures, resets after 30000ms)
[MC-5 callers] the provider, asked directly at that moment: true
[MC-5 callers] status: Stale
...
[MC-5 probe] the server is back; the probe gave up with cancel(true); its read got Some(Read(false,Some(Circuit breaker: delegate failed: null),false))
[MC-5 probe] a patient read gets: no value, ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 3ms due to consecutive failures, resets after 1000ms)
...
[MC-5 stopped pool] requests the server got from the 5 workers: 0
[MC-5 stopped pool] a patient read gets: no value, ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 1ms due to consecutive failures, resets after 30000ms)
...
[MC-5 failover] a patient read gets: no value, ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 0ms due to delegate state poll reported STALE, resets after 30000ms)
[MC-5 failover] the provider, asked directly at that moment: true
...
MC-5 scenarios in which a patient reader was let down: 6 of 6; controls that went right: 7 of 7
7 tests passed. 6 tests failed. 0 tests ignored.
0 tests passed. 5 tests failed. 0 tests ignored.
REPRODUCED
```

The `[MC-5 outage]` lines show the harm: 30.7 s without an answer, while the provider answered all 25 direct requests. The expected behaviour is the control, where the same callers give up without interrupting and nobody is rejected.

The order of events matches counterexample states 3 to 7: acquire, evaluate, interrupted, recorded as a failure. That violates `InterruptedNeverCounts`. The opened circuit matches the second counterexample, which violates `HealthyStaysClosed`.

| Run | Black-box tests | Regression spec |
|---|---|---|
| This commit, unmodified | 6 of 6 scenarios wrong, 7 of 7 controls right | 5 of 5 fail |
| Upstream `c7611c21`, unmodified | the same | 5 of 5 fail |
| This commit with only the handler changed (scratch copy) | all 13 pass | 5 of 5 pass |

The one later upstream commit, `474dfbce`, does not touch this code.

**Checklist**
1. **Level 0 or 1 alone: yes**, Level 0.
2. **Injected state:** not applicable; nothing was injected or patched.
3. **Who observes it:** `FeatureFlags.boolean`, through `core/src/main/scala/zio/openfeature/internal/ClientEvaluator.scala:143`, fails with `ProviderError`. The rejection is thrown at `CircuitBreakerProvider.scala:339`. Java SDK callers get their default value instead of the flag's.
4. **Permanent or masked:** neither.
   - The outage lasts the whole `resetTimeout`, and the rejected reads are never made good.
   - A `READY` from the provider does not close a circuit that failures opened (docs/extras.md:198-199).
   - With `resetTimeout = Duration.Infinity` the docs say it stays open (docs/extras.md:216); I did not run that case.

## Recommendation

Fix it under #1221: when the caller is interrupted, record no outcome, free the probe slot, restore the interrupt flag and throw `GeneralError("Evaluation was interrupted")`.

For the two decisions #1221 leaves open:
- **Failure count: leave it unchanged.** Resetting it would let interrupted callers keep the circuit closed on a provider that really is down.
- **A provider that throws `InterruptedException` by itself: keep counting it.** Detect the caller's interrupt by checking the thread's flag before the call and catching the raw exception around `unsafe.run`. My experimental change inspects the failure cause instead, which also matches this case, so don't merge it as is.

That change is in `confirmation/MC-5/notes/causal-check.patch`:
- #1221's four tests fail on `c7611c21` and pass with it.
- 262 existing breaker and wrapper tests pass with it.
- The rest of `extras` and the simulation were not run.

**Side effect to document:** a hung provider is no longer counted if its callers always interrupt before `evaluationTimeout`. Keep that timeout below the callers' budget.

**Worth adding to #1221**, which does not show them: the interrupted probe, the interrupt that comes from the library's own timeout, and the measured outage. `repro/test_bugMC-5_interrupted_caller_spec.scala` has the same spec name as the one in #1221, so merge the two.

**Until it is fixed**, giving up without interrupting (`cancel(false)`, `shutdown()`) avoids the problem.
