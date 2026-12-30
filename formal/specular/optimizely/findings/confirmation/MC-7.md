# MC-7

Status: REPRODUCED
Run: zof-optimizely-1

# MC-7: An evaluation during the close can answer GENERAL instead of PROVIDER_NOT_READY

- **Source**: MC
- **Novelty**: NEW
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:485
- **Status**: REPRODUCED
- **Severity**: Low suggested (the finding says Medium). Only the error type is wrong, and only for evaluations in flight when the client closes.
- **Reproduction test**: `repro/test_bugMC-7_close_between_checks.sh` (runs the `.scala` spec next to it), Level 0

## Description

`decide` checks the provider state (`:481`) and `optimizely.isValid` (`:483`), then calls the SDK's `decide` (`:485`). That call reads the datafile manager again.

`shutdown()` closes the client at `:264-267` and sets NOT_READY only afterwards, at `:268`. The close can therefore land after both checks have passed.

The SDK then polls through its closed connection pool and throws `IllegalStateException("Connection pool shut down")`. Line 486 passes that text on, and line 533 maps any unknown text to `GENERAL`. The same exception at `:483` is reported correctly as `PROVIDER_NOT_READY`.

No wrong flag value is served. SDK clients and `*OrDefault` calls still get the default, with the wrong code. Typed calls such as `FeatureFlags.boolean` fail with `ProviderError` instead of `ProviderNotReady`.

## Trigger scenario

1. A provider built by `OptimizelyProvider.make` is READY and serving.
2. The application closes it on another thread: the `FeatureFlags` layer closes, `FeatureFlagsAdmin.shutdown` runs, or the Java SDK's `api.shutdown()` or `setProvider(next)` shuts it down.
3. An evaluation has read state READY and got `isValid = true`.
4. `shutdown()` closes the datafile client. The state is still READY.
5. The evaluation calls the SDK's `decide`, which throws. The caller gets `GENERAL`.

Steps 3–5 are the counterexample's states 11–14. The Level 1 replay runs them in that order. There the evaluation starts while the event handler is still closing, rather than just after; nothing reads the handler in between.

## Developer intent

The project promises `ProviderNotReady` here:

- `docs/optimizely.md:100`: `ProviderNotReady` means "datafile not loaded yet, or provider shut down".
- `docs/evaluating.md:96`: "the provider is not started or is shutting down".
- `OptimizelyProviderConcurrencySpec.scala:215` is named "evaluations racing shutdown never throw — they surface PROVIDER_NOT_READY". It checks only that nothing throws and that the final state is NOT_READY, so it passes despite the defect.
- PR #157: "Evaluations racing `shutdown` — surface `PROVIDER_NOT_READY` or succeed".

One line could be read the other way: `docs/optimizely.md:102` describes `General` as "the SDK failed to decide". The shutdown-specific statements outweigh it.

I searched open and closed issues and pull requests, the git history, and the results committed under `formal/specular`. None reports this mechanism. The nearest is #157/#158, which fixed evaluations that start *after* shutdown. Upstream `main` still has the same `decide` and `shutdown`.

## Reproduction result

**PASS: the bug triggered at Level 0**, on unmodified `f5621196`, JDK 21.0.5. The spec asserts the documented contract, so a failing test is the defect.

Command: `bash repro/test_bugMC-7_close_between_checks.sh`, which runs `sbt "optimizely/testOnly zio.openfeature.optimizely.ClosingClientErrorCodeSpec"`. Cuts are marked `[...]`; the full output is in the `.log` file next to the script.

**Level 0: public API under load, no timing help**

```
[MC-7] level 0: SDK client, api.shutdown(). 200 closes, 8 evaluators
[MC-7]      1554016  PROVIDER_NOT_READY: PROVIDER_NOT_READY
[MC-7]       146086  value true
[MC-7]        10573  PROVIDER_NOT_READY: Provider not yet initialized
[MC-7]          151  GENERAL: Connection pool shut down   <== not allowed by the documentation
[MC-7]   closes with such an answer: 101 of 200
[...]
[MC-7] level 0: FeatureFlags, its layer closes. 200 closes, 8 evaluators
[MC-7]        96382  value true
[MC-7]         5326  ProviderNotReady(NotReady)
[MC-7]           86  ProviderError(zio.openfeature.internal.ProviderReportedError: Connection pool shut down)   <== not allowed by the documentation
[MC-7]   closes with such an answer: 44 of 200
```

**Level 1: the counterexample replayed.** A caller-supplied context, event handler and HTTP client only wait; they change no answer.

```
[MC-7] level 1: the counterexample, SDK client and api.shutdown()
[MC-7]   provider state READY     | before the shutdown: value true
[MC-7]   provider state READY     | shutdown() is running, its event handler is closed next, then the datafile client
[MC-7]   provider state READY     | an evaluation has passed isValid, held at ContextTransformer.scala:32 <- OptimizelyFeatureProvider.scala:485 <- OptimizelyFeatureProvider.scala:331
[MC-7]   provider state READY     | the datafile client is closed, shutdown() has not returned
[MC-7]   provider state READY     | an evaluation that starts now: PROVIDER_NOT_READY: PROVIDER_NOT_READY
[MC-7]   provider state READY     | the held evaluation:           GENERAL: Connection pool shut down
[MC-7]   provider state NOT_READY | shutdown() has returned
[...]
[MC-7] level 1: the counterexample, FeatureFlags and the close of its layer
[...]
[MC-7]   provider state READY     | evaluations that start now: boolean             -> ProviderNotReady(NotReady)
[MC-7]   provider state READY     |                             catchSome NotReady  -> value false
[MC-7]   provider state READY     |                             resolveOrDefault    -> errorCode Some(ProviderNotReady)
[MC-7]   provider state READY     | the held evaluations:       boolean             -> ProviderError(zio.openfeature.internal.ProviderReportedError: Connection pool shut down)
[MC-7]   provider state READY     |                             catchSome NotReady  -> ProviderError(zio.openfeature.internal.ProviderReportedError: Connection pool shut down)
[MC-7]   provider state READY     |                             resolveOrDefault    -> errorCode Some(General)
[...]
[MC-7] level 1: control: FeatureFlags, FeatureFlagsAdmin.setProvider(next)
[...]
[MC-7]   provider state READY     | the provider answered   GENERAL: Connection pool shut down
[MC-7]   provider state READY     | FeatureFlags.boolean -> ProviderNotReady(NotReady)
```

**Expected:** a flag value or `PROVIDER_NOT_READY`, as evaluations that start during the same close get.

**Rate over five consecutive runs** (`confirmation/MC-7/repeat-runs.log`):

| How the provider is closed | Closes with a wrong code, Level 0 | Level 1 replay |
|---|---|---|
| SDK client, `api.shutdown()` | 83–103 of 200 per run | triggers |
| `FeatureFlags` layer closes | 25–44 of 200 per run | triggers |
| `FeatureFlagsAdmin.shutdown` | 1 of 1000 in total | triggers |
| SDK client, `api.setProviderAndWait(next)` | 0 of 1000 in total | triggers |
| `FeatureFlagsAdmin.setProvider` (control) | 0 of 1000 in total | hidden by the swap re-check |

The evaluators read the flag in a tight loop, so a real application would see this much less often.

## Recommendation

When the SDK call fails, check whether the provider was shut down. `shutdown()` sets `ShutDown` (`:254`) before it closes anything, so a failure caused by the close always finds it set:

```scala
.map(t =>
  if (lifecycle.get() == Lifecycle.ShutDown) "PROVIDER_NOT_READY"
  else Option(t.getMessage).getOrElse(t.getClass.getSimpleName)
)
```

I tested this as `confirmation/MC-7/candidate-fix.patch`, then reverted it:

- All 10 scenarios of the reproduction pass.
- The module's 135 existing tests pass.
- scalafmt is clean, and the patched code compiles on Scala 2.13.18.

Setting NOT_READY before closing the client would not be enough alone, because the evaluation has already read the state.

Also make the test at `OptimizelyProviderConcurrencySpec.scala:215` assert that every answer is the flag's value or `PROVIDER_NOT_READY`, and add the deterministic replay next to it.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0: public API calls under load, with no timing help and unmodified main code.
2. **Real-API sequence for Level 2/3?** Not needed.
3. **Which real consumer sees a wrong outcome?**
   - Callers of the typed `FeatureFlags` methods. `core/src/main/scala/zio/openfeature/internal/Evaluator.scala:461-463` turns only `PROVIDER_NOT_READY` into `ProviderNotReady`; `GENERAL` becomes `ProviderError` at `:641-646`.
   - Code using the recovery from `examples/docs/src/main/scala-3/snippets/Lifecycle.scala:21-24`. In the replay it returned `false` for an evaluation that started during the close, and failed for the racing one. The docs give that snippet for an async start; I ran the same pattern, not the file itself.
   - Direct users of the Java SDK's `Client`, who get `GENERAL`.
4. **Is it permanent, or resolved or masked later?** The wrong answer is final for that call: nothing retries or corrects it. The provider is not left in a bad state, and later evaluations answer `PROVIDER_NOT_READY`. One path is masked: for `FeatureFlagsAdmin.setProvider`, the re-check at `Evaluator.scala:111-112` replaces the answer, as the control shows. The other four paths are not masked.

`confirmation/MC-7/issue.json` passes `specular findings validate`. It lists the spec modules as whole-file dependencies, because I did not read them. The private checkout is clean.
