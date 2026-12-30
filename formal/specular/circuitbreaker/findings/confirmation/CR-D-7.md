# CR-D-7

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:463

## Description

`protect` polls the delegate (`CircuitBreakerProvider.scala:320`) before it asks the circuit (`:322`). The poll runs the delegate's `getState()` on the caller's thread with no time limit (`:439`, `:463`). A `getState()` that throws is handled; one that does not return is not.

- **Timeout:** `evaluationTimeout` covers only the evaluation that follows (`:350-364`).
- **Who is caught:** one more caller each time `stateCheckInterval` (1 s by default) passes. The interval counts from the start of a poll (`:454`), so a poll slower than the interval makes the next call poll too.
- **`initialize()`:** it makes the same poll (`:232`) and waits in the same way.
- **The wait is useless when failures opened the circuit:** no `getState()` answer changes such a circuit (18 of 18 combinations of answer and stale policy).

## Trigger scenario

1. A provider is wrapped in `CircuitBreakerProvider` with the default config.
2. Its backend stalls. Five evaluations fail or time out, and the circuit opens.
3. The delegate's `getState()` blocks, for example because it shares a lock with a refresh that is waiting for the network.
4. The next call made at least 1 s after the last poll began waits as long as `getState()` does. One more caller joins it per interval.

**Likelihood:** no provider in this repository blocks in `getState()`, and neither do the 10 third-party providers read (LaunchDarkly, Dynatrace, Spotify Confidence and others). SDK 1.23.0 also deprecates the method, though it sets no limit on how long it may take. The fault is still in scope:
- The target guidance lets the delegate hang.
- The published testkit scripts this fault (`Op.GetState` with `Fault.HangUntilReleased`).
- Issue #189 expects third-party providers whose `getState` "may lock or even do I/O".

## Developer intent

The behaviour contradicts the documentation:
- **Class comment, `:125-126`:** in an open circuit "all evaluations fail immediately (< 1ms) without calling the delegate".
- **`docs/extras.md:160-161`:** "evaluations stop waiting on timeouts and the next provider in a `firstSuccessful` chain answers".
- **`docs/extras.md:217`:** `evaluationTimeout` is the "longest wait for one call".

The accepted race at `:315-318` is about one extra call leaking through, not about how long a poll takes. The only documented hang is `evaluationTimeout = Duration.Infinity`. No existing test has a slow or hanging `getState()`.

**Prior reports:** about 20 searches over issues and PRs in every state, plus the newest 60 issues and 40 PRs, found no report of this. The nearest is #189 (closed, fixed by #196). It has the same location but a different defect: polling on every evaluation. Its fix limits how many polls run, not how long one takes. `main` (`474dfbcee9`) has the same file, byte for byte.

## Reproduction result

Run with `bash repro/test_bugCR-D-7_hung_getstate.sh` on JDK 21.0.5, at `85046bc2`. Excerpt from `repro/test_bugCR-D-7_hung_getstate.log`:

```
source: 85046bc2188b10d48690d5d7a7eb1c93340d9a11, main code changed: 0 files
=== 1. open circuit, breaker defaults (evaluationTimeout 500 ms, stateCheckInterval 1 s)
    control:    call 0, polls: returned after 0 ms, GENERAL: Circuit breaker rejected: open for 1112ms due to consecutive failures, resets after 30000ms
    getState() hangs from here:
      call 1, polls: STILL BLOCKED after 3026 ms
      call 2, polls: STILL BLOCKED after 1924 ms
      call 3, polls: STILL BLOCKED after 820 ms
      call 1, does not poll: returned after 0 ms, GENERAL: Circuit breaker rejected: open for 2227ms due to consecutive failures, resets after 30000ms
=== 2. closed circuit, healthy evaluations, getState() takes 2 s, evaluationTimeout 500 ms
    call 1: returned after 2005 ms, value=true
    call 2: returned after 2006 ms, value=true
    call 3: returned after 2004 ms, value=true
=== 3. firstSuccessful(breaker(primary), fallback), circuit open, the fallback says true
    control, getState() answers:      Right(true) after 1 ms
      boolean, polls:                 Left(ProviderError(java.util.concurrent.TimeoutException: Evaluation of 'flag' timed out after PT1S)) after 1003 ms; fallback asked 0 times
      booleanOrDefault(false), polls: false after 1006 ms
      boolean, at the same time:      Right(true) after 0 ms (does not poll)
=== 4. the same chain, stateCheckInterval 50 ms, maxAbandonedCalls 256 (default)
    first read refused 15233 ms after getState() began to hang, with 274 polls blocked
    3 s later: 100 of 100 reads refused over 1 s; fallback asked 0 times
    once getState() answers again: Some(Right(true))
=== 5. refresh stalled on a TCP peer that accepts and never answers; one call every 100 ms for 6 s
    45 calls rejected by the open circuit, the slowest after 4 ms
    6 calls still blocked, 6 of them in the poll:
      call 1: STILL BLOCKED after 7146 ms
=== 6. initialize()
    delegate initialized: true; still blocked after 3 s: true
=== 7. circuit opened by failures, every answer of getState() under every stalePolicy
    18 of 18: polled, and the circuit still rejects for "consecutive failures"
=== control: stateCheckInterval = Infinity, circuit open, getState() would hang
    30 of 30 calls rejected over 3 s, the slowest after 7 ms
8 tests passed. 0 tests failed. 0 tests ignored.
=== Optimizely 4.7.0, isValid as getState, datafile server stalled, evaluationTimeout 500 ms
    initialize() of the delegate alone:       0 ms
    initialize() of the breaker around it:    10011 ms (still blocked after 3 s: true)
exit status 0
```

Limits of this evidence:
- Test 4 used a 50 ms interval. At the default 1 s, reaching the cap takes at least 256 s; that figure is computed, not measured.
- The Optimizely check uses a small provider written for the test, and shows only the poll made by `initialize()`.

## Recommendation

Not implemented or tested:
1. Skip the poll when failures opened the circuit, because its answer is never used there.
2. Otherwise run the poll off the caller's thread, one at a time. Wait for it only while the circuit is closed, and for at most `evaluationTimeout`. Treat a timeout like a `getState()` that throws.
3. Count the interval from the end of a poll.
4. Add tests with a slow and a hanging `getState()` to `CircuitBreakerProviderSpec`.

The trade-off is that a polled `READY` would close a poll-opened circuit for the next call, not for the one that polled.

Until then, `stateCheckInterval = Duration.Infinity` avoids the problem on evaluations. `initialize()` still polls once, and a delegate that reports its health only through `getState()` is then no longer watched.

---

**Checklist**

1. **Level 0 or 1 alone?** Yes, Level 0.
2. **Reachable pre-condition?** Not applicable: no state was injected and no source was patched. Test 5 needs no scripted fault: an ordinary refresh holds the provider's lock while the network stalls.
3. **Which real consumer sees a wrong outcome?**
   - `FeatureFlags`, which calls the SDK client at `core/src/main/scala/zio/openfeature/internal/ClientEvaluator.scala:143`. In the documented failover chain, `booleanOrDefault` returns `false` while the healthy fallback says `true` and is never asked.
   - A plain Java SDK client has no timeout, so its caller stays blocked.
4. **Permanent, or masked later?** It lasts as long as `getState()` does, and everything recovers once that answers. Nothing masks it: the library's 1 s timeout turns the wait into an error or the caller's default, and those reads have already returned the wrong result.
