# CR-D-6

Status: REPRODUCED
Run: zof-caching-1

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED (Level 0)
- **Severity**: Low (filed as Medium). It takes a ttl of about a billion years, and the first read already fails.
- **Location**: `extras/src/main/scala/zio/openfeature/extras/ConfigValidation.scala:42`, `extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:446-448`

## Description

`CachingConfig` accepts any ttl greater than zero, and `CachingProvider.make` passes it to zio-cache unchanged. When a lookup finishes, zio-cache 0.2.8 runs `now.plus(ttl)` (`Cache.scala:283`) before it stores the entry or completes the promise that joined callers wait on (`:284`). If the sum is past `Instant.MAX`, that call throws:

- **Every evaluation fails.** The provider answers, the answer is dropped, and the caller gets `GeneralError: long overflow`. Nothing is ever cached.
- **A caller that joined a lookup is never answered.** Its thread stays parked in `CachingProvider.cached` (`:327`).

## Trigger scenario

1. An application wants entries that never expire and sets `withTtl(ChronoUnit.FOREVER.getDuration)`. `Long.MaxValue.seconds` and `ChronoUnit.ERAS.getDuration` do the same.
2. `CachingProvider.make` accepts the config.
3. Caller A reads a flag, and caller B reads the same flag before the provider has answered.
4. The provider answers. A fails, and B keeps waiting.

## Developer intent

- **Documented bound:** the scaladoc (`CachingProvider.scala:30-31`) and `docs/extras.md:116` only require the ttl to be greater than zero, so this value is legal.
- **Purpose of the check:** #451 added validation to refuse configs that break every call. Its decision table covers `Infinity` but no longer finite value.
- **Precedent:** `FallbackLogLimiter.scala:46-47` caps its window at `Duration.Infinity` for this reason, with a test. ZIO's `Duration.Finite` and `Duration.fromJava` follow the same rule.
- **Prior reports:** none among all 1203 upstream issues and PRs and their comments, including PRs merged up to #1202. Both files are unchanged on upstream `main`.
- **Related:** zio/zio-cache#328 (open, with PR #346) covers a user-supplied `timeToLive` function that throws in the same block. It doesn't mention long durations or this library.

## Reproduction result

PASS. `repro/test_bugCR-D-6_run.sh` exited 0, and the anomaly also showed in every repeat run. It uses the public API and unmodified library classes, with a `Duration.Infinity` control in each part. Excerpt (`...` marks cuts; full output in `confirmation/CR-D-6/repro-output.txt`):

```
=== sequential (exit 0)
[  0.38s] ttl=PT2562047788015215H30M7.999999999S: config accepted, layer built. The provider's answer is always true.
[  0.38s]   booleanDetails #1: FAILED ProviderError(zio.openfeature.internal.ProviderReportedError: long overflow)
...
[  0.39s]   booleanOrDefault(default=false) served false; provider calls=4 for 4 evaluations
...
[  0.40s]   booleanOrDefault(default=false) served true; provider calls=1 for 4 evaluations      <- Infinity control
=== joiner (exit 0)
[  1.79s] [ttl=FOREVER] first caller RETURNED value=false reason=ERROR errorCode=GENERAL errorMessage=long overflow
[  1.79s] [ttl=Infinity] joiner RETURNED value=true reason=CACHED errorCode=null errorMessage=null
[ 31.79s] [ttl=FOREVER] joiner after a further 30 s: STILL WAITING (WAITING)
[ 35.30s] [ttl=FOREVER] joiner 2 s after that evaluation: STILL WAITING
[ 37.31s] [ttl=FOREVER] joiner 2 s after invalidateAll: STILL WAITING
[ 39.32s] [ttl=FOREVER] joiner 2 s after shutdown(): STILL WAITING
=== burst (exit 0)
[ 16.81s]   299 x FAILED ProviderError(java.util.concurrent.TimeoutException: Evaluation of 'new-checkout' timed out after PT1S)
[ 16.81s]   1 x FAILED ProviderError(zio.openfeature.internal.ProviderReportedError: long overflow)
[ 26.82s]   10 s later: threads still parked in CachingProvider.cached = 299
[ 31.83s]   5 s after that:                      other = Left(ProviderError(java.util.concurrent.RejectedExecutionException: Evaluation of 'other' rejected: 299 abandoned provider calls are still running (cap 256); the provider appears hung)); still parked = 299
=== hammer (exit 0)
[  9.00s] ttl=PT2562047788015215H30M7.999999999S, provider latency 0: 3 rounds of 16 callers; 42 callers never answered (checked 8 s after the last round)
=== table (exit 0)
[  0.27s] Instant.MAX - now - 1 day                    accepted, read 1: true/STATIC, read 2: true/CACHED
[  0.27s] Instant.MAX - now + 1 day                    accepted, read 1: THROWS GeneralError: Instant exceeds minimum or maximum instant, ...
```

- **Right bug:** the JVM exception log shows the `ArithmeticException` unwinding into `lookupValueOf` at the `Instant.plus` call, which is `Cache.scala:283`.
- **Effect with default settings:** the burst part swaps in a healthy provider after one burst of 300 reads. The instance still refuses every evaluation, because the parked calls exceed the abandoned-call cap.

**Checklist**

1. **Level 0 or 1 alone?** Yes, Level 0. The hammer part hangs callers with no provider latency at all.
2. **Injected state or source patch?** None.
3. **Who sees the wrong outcome?**
   - `FeatureFlags` callers, through `core/src/main/scala/zio/openfeature/internal/Evaluator.scala:321`: errors, or the default instead of the provider's `true`.
   - Raw OpenFeature client callers: blocked at `CachingProvider.scala:327`.
4. **Permanent or masked?** Permanent. A later evaluation, `invalidateAll` and `shutdown()` did not release the joiner; only interrupting its thread did. The default 1 s timeout ends the caller's wait, but the read still fails and the call stays parked.

## Recommendation

Cap the ttl where it is handed to zio-cache, in `CachingProvider.make`:

```scala
Duration.fromJava(config.ttl), // anything past Infinity is Infinity
```

With this change on a copy, the anomaly disappears from all six parts. `repro/test_bugCR-D-6_spec.scala` goes from 0 of 2 tests passing to 2 of 2, and can be moved into the extras suite. Going by its description, the zio-cache PR alone would not be enough: the caller that ran the lookup would still fail.

**Separate defect, not part of this verdict:** `CircuitBreakerProvider` also throws `long overflow` for this duration. With `evaluationTimeout` it happens at construction (`CircuitBreakerProvider.scala:102`), and with `stateCheckInterval` on evaluation (`:449`).

The evidence record is `confirmation/CR-D-6/investigation.md`, and `issue.json` passes validation.
