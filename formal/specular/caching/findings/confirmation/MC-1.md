# MC-1

Status: REPRODUCED
Run: zof-caching-1

# MC-1: an interrupted waiter drops another caller's running lookup

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:312

## Description

When several callers evaluate the same uncached flag, the first one calls the provider and the others wait for its answer. If a waiter is interrupted, `cached` runs `.onError(_ => cache.invalidate(ck))`. That removes the entry by key without checking whether this caller ran the lookup, so it drops the first caller's running lookup. Two things follow:

- **Extra calls:** the next evaluation calls the provider beside the running call, although the scaladoc promises "exactly once" (:109-110).
- **Old value returns:** if the flag changed in between, the older call finishes last and overwrites the newer answer. Callers already served the new value then get the old one.

An interrupted waiter can also drop a finished answer (BUG 2).

**Scope:** caches built with `CachingProvider(...)` or `CachingProvider.make` are affected. `CachingProvider.scoped` is not, because its waiters ignore the interrupt.

## Trigger scenario

1. Caller 1 evaluates a flag and the provider call starts.
2. Caller 2 evaluates the same flag and waits.
3. Caller 2's thread is interrupted. The entry is gone, but call 1 still runs.
4. The flag changes. Caller 3 evaluates it, which makes a second provider call and caches the new value.
5. Call 1 ends and overwrites the new value with the old one.

This is the counterexample's order. Two things interrupt a waiter in practice:

- **`CircuitBreakerProvider` around the cache**, through its 500 ms default timeout (`CircuitBreakerProvider.scala:351-360`). The provider call must outlast the timeout and ignore interrupts, as a blocking socket read does.
- **An application cancelling a task that is evaluating a flag**, for example with `Future.cancel(true)`. Any provider is affected.

## Developer intent

- **One call is promised.** `docs/extras.md:109` says "concurrent callers for the same entry share one provider call". `CachingProviderSpec` (:591-605, :862-869) and `CachingJoinedLookupSpec` (:63) assert it.
- **The removal has one stated purpose** (:310-311): not replaying a failed lookup for the rest of the TTL. I found nothing that intends to drop a running lookup.
- **Interruption was ruled out on a wrong premise.** `formal/caching/README.md:111-113` says "Nothing interrupts the fiber `runtime.unsafe.run` starts here". A comment in `NestedWrapperTimeoutSpec` says the opposite for ZIO 2.1.24 and later.
- **The breaker-over-cache stack is supported** (`CHANGELOG.md:231`).
- **No earlier report.** I searched issues and PRs in all states, including the 40 latest PRs and the commits on main after the pin. The closest are #586/#611 (the reverse case: a waiter handed the failure of an interrupted owner), #722/#769, #449/#483 and #1166/#1182, all different mechanisms. `CachingProvider.scala` was identical on main.

## Reproduction result

**PASS: the bug triggers at Level 0, and repeatably at Level 1.** The test is `repro/test_bugMC-1_interrupted_waiter.scala`. It uses only the public API, a real HTTP service on loopback and unmodified source. I ran it at the pinned commit on JDK 21 with `sbt "extras/testOnly mc1.InterruptedWaiterSpec"`.

```
  [bug    ]    36 ms  caller 1 misses: provider call 1 starts
  [bug    ]    42 ms  caller 2 waits for the running lookup; provider calls=1
  [bug    ]    45 ms  caller 2 is cancelled, and its task has ended; provider calls still running=1
  [bug    ]    45 ms  the flag changes to v2
  [bug    ]   353 ms  caller 3 asks: provider calls=2, most at once=2
  [bug    ]   355 ms  caller 3 is answered v2/STATIC
  [bug    ]   356 ms  caller 4 is answered v2/CACHED
  [bug    ]   356 ms  provider call 1 is answered
  [bug    ]   357 ms  caller 1 is answered v1/STATIC
  [bug    ]   359 ms  caller 5 is answered v1/CACHED
  [bug    ]  1365 ms  caller 6 is answered v1/CACHED
  [bug    ]  1365 ms  the service says v2; provider calls in all=2
  [bug    ]  2569 ms  caller 7 is answered v2/STATIC
  + BUG 1: once a waiter is cancelled, the provider is called beside the running call, and v2 turns back into v1
  [control]   313 ms  caller 3 asks: provider calls=1, most at once=1
  + CONTROL 1: with nobody cancelled the callers share one provider call, and no answer goes back
  [bug] breaker timeout 500 ms, the provider takes 800 ms, 400 reads
  [bug]   provider calls=92, most at once=13, circuit opened=false
  [bug]   reads that got the flag's value, by second: 0: 17/43, 1: 21/43, 2: 34/43, 3: 21/44, 4: 20/44, 5: 26/43, 6: 23/43, 7: 24/42, 8: 23/43, 9: 3/12
  + BUG 3: a breaker with its defaults multiplies the provider calls for a slow flag
  [control] breaker timeout 5000 ms, the provider takes 800 ms, 400 reads
  [control]   provider calls=1, most at once=1, circuit opened=false
  + CONTROL 3: the same traffic when the breaker's timeout reaches no waiter
7 tests passed. 0 tests failed. 0 tests ignored.
```

This is an excerpt; the full output is in `confirmation/MC-1/repro-output.txt`.

- **What shows the bug:** two provider calls at once, and callers 5 and 6 getting `v1` after callers 3 and 4 got `v2`. The expected result is one call and no return to an older value, as in the controls.
- **Cause check:** with only line 312 changed, so that a waiter no longer removes the entry, BUG 1 and BUG 3 each make one provider call.
- **BUG 3 varies between runs:** it made 13 to 94 calls.

BUG 3 spaces its requests evenly. With random arrivals (20 ms apart on average, 800 ms provider, breaker defaults, 15 runs per version):

| | Pinned code | Only line 312 changed |
|---|---|---|
| Provider calls for the slow flag | 1 to 70, median 12 | 1 in every run |
| Runs with more than one call | 14 of 15 | 0 of 15 |
| Runs where the breaker opened | 15 of 15 | 2 of 15 |

### Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes. At Level 0, ordinary traffic produced the extra calls. The old value came back in 3 of 10 runs with varying latency, for 0.04 to 0.3 s. BUG 1 makes both repeatable at Level 1, by choosing when the service answers.
2. **Level 2/3 call sequence:** not applicable; neither was used.
3. **Who observes a wrong outcome?**
   - SDK client callers got `v1` after `v2` had been served (BUG 1).
   - Callers of `FeatureFlags.resolveOrDefault` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:216`) got the default instead of the value (BUG 3).
   - The wrapped provider, called at `CachingProvider.scala:356`, got 92 requests instead of 1.
4. **Permanent, or resolved or masked downstream?** Neither permanent nor masked.
   - The extra calls have already reached the provider.
   - The old value lasts until its entry expires (5 minutes by default) or is replaced. Caller 7 shows the recovery with a 2 s TTL.
   - An opened breaker rejects every flag for 30 s by default. All three 45 s runs recovered after that.

## Recommendation

1. **Let only the caller whose lookup ran remove the entry:** `.onError(_ => cache.invalidate(ck).when(ran.get()))`. The 97 tests in 11 related specs still pass with it.
2. **Don't ship that line alone.** The same removal is what frees a flag today when a provider call hangs. I tested a first call that hangs while later calls would be answered at once:

   | First call hangs for | Pinned code | Only line 312 changed |
   |---|---|---|
   | 6 s, breaker defaults | served again within 1 s in 4 of 5 runs | nothing served in 9 s, breaker open in 5 of 5 |
   | 12 s, breaker reset 2 s | served again within 3 s in 4 of 4 | nothing served until the call ended, 4 of 4 |

   Pair it with a limit on how long a running lookup is shared; past that limit, an interrupted waiter may drop it as today. The limit's value is a design decision, and I have not built or tested this part.
3. **Add a regression test** to `CachingJoinedLookupSpec`: BUG 1's schedule, expecting one provider call.
4. **Correct `formal/caching/README.md:111-113`**, and add waiter interruption to that model.

The evidence record is `confirmation/MC-1/investigation.md`, and the traffic runs are in `confirmation/MC-1/traffic/`. `confirmation/MC-1/issue.json` passes `specular findings validate`.
