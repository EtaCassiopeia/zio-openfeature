# MC-4

Status: REPRODUCED
Run: zof-caching-1

# MC-4: An answer cached while `shutdown()` runs is served after it

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Low
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:219
- **Reproduction test**: `repro/test_bugMC-4_cached_after_shutdown.scala` and `repro/test_bugMC-4_optimizely.scala`, run by `repro/test_bugMC-4_run.sh`; escalation Level 0
- **Persistent record**: `confirmation/MC-4/issue.json` (validated)

## Description

`CachingProvider.shutdown()` invalidates the cache once (`:219`), before it shuts down the wrapped provider (`:220`). The evaluation path, `cached` (`:289-342`), never checks whether the wrapper has been shut down.

An evaluation that starts after that invalidation, while `shutdown()` is still running, therefore stores its answer, and `shutdown()` never drops it. Later evaluations get that answer with reason `CACHED` and no error until the ttl, even though the provider itself now refuses with `PROVIDER_NOT_READY`.

I rate it Low, not the Medium it was filed with. It needs a client that still reaches the wrapper after its shutdown, and the ttl (5 minutes by default) normally ends it. With `Duration.Infinity` the ttl never does.

## Trigger scenario

1. A module builds `CachingProvider.scoped(provider)` and a `FeatureFlags` client over it on its own domain. Domain clients are `Shared` by default, so closing one leaves the provider registered for other clients (`docs/providers.md:87`).
2. Java code in the same JVM evaluates flags on that domain through the SDK's own client.
3. The module's scope closes. `shutdown()` clears the cache, then waits for the provider's shutdown. Optimizely's waits for its last events to be delivered and still answers evaluations meanwhile.
4. During that wait the Java code evaluates a flag. The provider answers and the answer is stored.
5. `shutdown()` returns. The SDK still has the domain as `READY`, so the next evaluation reaches the wrapper and gets the stored answer.

The order differs slightly from the counterexample. There, the first evaluation asks the provider after the provider's own shutdown has ended (states 8 and 12). Here, as in `traces/cached-across-shutdown.ndjson`, it asks during it. The cause and the violated invariant are the same. This order is the harmful one, because a provider that still answers after its shutdown, such as HOCON, would give the same value uncached.

## Developer intent

**Evidence that `shutdown()` should drop entries**
- The class doc says "TTL expiry (and `shutdown`) become the only ways an entry is dropped" (`:129-131`).
- `CachingProviderSpec.scala:828-837` evaluates, shuts down, evaluates again and requires a second provider call. The calls run one after another, so the test cannot see this window.
- `docs/optimizely.md:100` lists `ProviderNotReady` for a provider that is shut down.
- OpenFeature specification 0.9.0, requirement 2.5.2, says a provider SHOULD revert to its uninitialized state after shutdown.

**Evidence that limits it**
- No document says what the wrapper answers when evaluations overlap its shutdown.
- `NoCacheAcrossShutdown` is stronger than the three invariants the guidance expects during a shutdown. The counterexample breaks none of those three.

**History:** the single invalidation dates from the wrapper's first version (`94a548c`). No commit message, comment or TODO discusses evaluations during shutdown.

**Prior reports:** none of the 277 upstream issues and pull requests (open, closed or merged) that mention the class or its cache reports this mechanism. The file has no upstream commit newer than the pinned source. The nearest are #449 (a lookup that started before an invalidation) and #1141 (installing a wrapper again after shutdown).

## Reproduction result

**PASS: the bug triggered.** No step of the code under test was held or changed. Each control closes the wrapper with nobody evaluating; each defect case evaluates during the close. The ttl is 1.5 s unless shown. These are excerpts; the full logs are `run-wrapper.log` and `run-optimizely.log` in `confirmation/MC-4/`.

**Shipped Optimizely provider, read by Java code through the SDK's client.** Its datafile and event addresses point to a local server that takes 250 ms to accept events. The event address is set through an internal factory.

```
$ bash repro/test_bugMC-4_run.sh optimizely
== source 85046bc, patch: none, openjdk version "21.0.5" 2024-10-15 LTS
[MC-4] I control, Optimizely
[MC-4]     before the close: value=true reason=TARGETING_MATCH error=-
[MC-4]     the close took 286 ms; Java code evaluated meanwhile: no; event batches delivered: 1
[MC-4]     from +2 ms: value=false reason=ERROR error=PROVIDER_NOT_READY
[MC-4]     last evaluation at +2112 ms; the SDK's state for the domain: READY
[MC-4]     the Optimizely provider itself: value=false reason=ERROR error=PROVIDER_NOT_READY
[MC-4] J defect, Optimizely
[MC-4]     before the close: value=true reason=TARGETING_MATCH error=-
[MC-4]     the close took 258 ms; Java code evaluated meanwhile: yes; event batches delivered: 1
[MC-4]     from +0 ms: value=true reason=CACHED error=-
[MC-4]     from +1255 ms: value=false reason=ERROR error=PROVIDER_NOT_READY
[MC-4]     last evaluation at +2091 ms; the SDK's state for the domain: READY
[MC-4]     the Optimizely provider itself: value=false reason=ERROR error=PROVIDER_NOT_READY
2 tests passed. 0 tests failed. 0 tests ignored.
```

**Test provider.** Its shutdown takes 300 ms, except in D, where it returns at once.

```
$ bash repro/test_bugMC-4_run.sh wrapper
[MC-4] C defect, ttl = Infinity: shutdown took 303 ms, evaluations meanwhile: yes
[MC-4]     +0..+4174 ms (41x): value=true reason=CACHED error=-  computed 301 ms before the return
[MC-4]     after a direct invalidateAll: value=false error=PROVIDER_NOT_READY
[MC-4] D defect, provider shutdown returns at once; first evaluation after the return is a stale hit:
[MC-4]     1 caller, every 1 ms,   provider answers on: 3 of 400 (shutdown took 59 us at the median)
[MC-4]     4 callers, every 1 ms,  provider answers on: 11 of 400 (shutdown took 20 us at the median)
[MC-4]     4 callers, no pause,    provider answers on: 186 of 400 (shutdown took 61 us at the median)
[MC-4]     4 callers, no pause,    provider refuses   : 15 of 400 (shutdown took 86 us at the median)
[MC-4] E control, SDK client: shutdown took 314 ms, evaluations meanwhile: no
[MC-4]     +0..+2078 ms (21x): value=false reason=ERROR error=PROVIDER_NOT_READY
[MC-4] F defect, SDK client: shutdown took 306 ms, evaluations meanwhile: yes
[MC-4]     +0..+1143 ms (12x): value=true reason=CACHED error=-  computed 301 ms before the return
[MC-4]     +1243..+2075 ms (9x): value=false reason=ERROR error=PROVIDER_NOT_READY
[MC-4]     the SDK's state for the domain: READY
[MC-4] G defect, FeatureFlags: shutdown took 303 ms, evaluations meanwhile: yes
[MC-4]     +1..+1152 ms (12x): value=true reason=Cached error=-  computed 296 ms before the return
[MC-4]     +1254..+2085 ms (9x): value=false reason=ERROR error=ProviderNotReady(NotReady)
[MC-4]     providerStatus: Ready
[MC-4] H masked, FeatureFlags that owns the API: shutdown took 317 ms, evaluations meanwhile: yes
[MC-4]     +0..+2092 ms (21x): value=false reason=ERROR error=ProviderNotReady(NotReady)
[MC-4]     the SDK's default client afterwards: value=false reason=ERROR error=PROVIDER_NOT_READY
8 tests passed. 0 tests failed. 0 tests ignored.
```

- **Repeats:** two more runs of both specs passed with the same behaviour.
- **First run:** 7 of 8 wrapper tests passed. The eighth, D, failed on a parsing error in my test code, which I fixed.
- **Stale hits in D, per 400 shutdowns, over all runs:**

| Callers | Provider after its shutdown | Range |
|---|---|---|
| 1, every 1 ms | still answers | 3-4 |
| 4, every 1 ms | still answers | 11-30 |
| 4, no pause | still answers | 157-333 |
| 4, no pause | refuses | 15-56 |

### Checklist

1. **Did Level 0 or 1 alone trigger it? Yes, Level 0.** D has no added delay in the provider's shutdown and makes only public calls on the wrapper.
2. **Injected pre-condition:** none, so not applicable. There was no state injection and no source patch.
3. **Real consumer:**
   - The SDK's public client, `OpenFeatureClient.java:212-215`, reaches the wrapper through `ManagedProvider.scala:704-708` (F, J).
   - A `FeatureFlags` instance that outlives the wrapper's scope reaches it through `ClientEvaluator.scala:143` (G).
   - No application in this repository is wired this way, so the consumer is the public client under documented wiring.
4. **Permanent or masked?** It lasts until the ttl.
   - Only LRU eviction or a direct `invalidateAll` ends it sooner. The provider's change events are already detached, and re-initialization is refused.
   - With `Duration.Infinity` I observed it for 4.2 s; that it never ends follows from the code.
   - It is masked only for a `FeatureFlags` instance that is itself shut down (H). Other clients are not covered, so the verdict is not `MASKED`.

## Recommendation

Ask the provider directly once shutdown has begun. The tested patch is `confirmation/MC-4/fix-bypass.patch`; it is not applied, and the worktree is back to its original state.

```scala
val outcome =
  if (shutdownRan.get()) Exit.attempt(ProviderCalls.guard(ck.evaluate()))
  else run(lookup) match { /* unchanged */ }
```

- **Result with the patch:** the stale answer is gone in every case, including Optimizely, with 0 of 400 in all four D settings. The module's own suite passes (439 passed, 0 failed).
- **Regression test:** add one that evaluates while `shutdown()` is running.
- **Smaller alternative:** a second invalidation at the end of `shutdown()` (`fix-second.patch`) still left 21 of 400 stale hits when the provider keeps answering after its shutdown. I did not run it with Optimizely.

I also noticed a separate problem that I did not investigate. A caller that shares another caller's lookup receives an error-code answer labelled `CACHED`, because only thrown failures are retried (`:328`). `docs/extras.md:110-111` says such a caller is not handed that call's failure.
