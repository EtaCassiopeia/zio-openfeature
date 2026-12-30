# CR-D-21

Status: REPRODUCED
Run: zof-optimizely-1

## Description

`shutdown()` closes the Optimizely client inside `Try`, which does not catch fatal errors such as `NoClassDefFoundError`. The SDK's own `SafetyUtils.java:41` catches `Exception` only. Such an error leaves `shutdown()` at line 265, so the owned resources (`:266`) are never closed and `NOT_READY` (`:268`) is never stored.

`Optimizely.close()` aborts on the same error before it reaches its config manager (`Optimizely.java:204-206`), so the datafile poller keeps running. The OpenFeature SDK also catches only `Exception` (`ProviderRepository.java:312`), so nothing is logged and the provider is not asked again.

## Trigger scenario

The first `Optimizely.close()` in a class loader has to load two classes that nothing has used before: `SafetyUtils` and HttpClient's `PoolingHttpClientConnectionManager$2`. A servlet container closes an application's class loader when it stops the application. If the close runs after that, the JVM raises a real `NoClassDefFoundError` inside it. Two ordinary sequences get there:

1. **Redeploy:** the server's applications share the OpenFeature API. The old version stops without giving its provider back, and the new version registers one under the same domain. The SDK then shuts the old provider down. This failed in both recorded runs.
2. **Hand back:** the application replaces its provider in `contextDestroyed`. The SDK runs `shutdown()` on its own thread and `setProvider` does not wait, so it races the container closing the class loader. This failed in 20 of 20 rounds in both runs.

An application that waits for the shutdown before its class loader closes is not affected.

## Developer intent

The behaviour contradicts the documentation, and I found nothing that calls it intended:

- **State:** `docs/optimizely.md:41-42` says `READY` and `STALE` go to `NOT_READY` on shutdown.
- **Polling:** `OptimizelyFeatureProvider.scala:45-46` says `shutdown()` stops datafile polling and the HTTP client.
- **Known trap elsewhere:** `OptimizelyProvider.scala:329` notes "`ZIO.attempt` catches `LinkageError`; `NonFatal` would not". `LongAwareMultiProvider.scala:556-568` (PR #1219) fixes the same mistake for the multi-provider chain.
- **Tests:** none covers an `Error` during the close.

I searched all 1,280 issues and pull requests, plus their comments. #1185/#1186 (chain) and #1236 (circuit breaker) have the same shape at other sites, but none reports this one. Upstream `main` still has the same code.

## Reproduction result

PASS (bug triggered). Command:

```
bash repro/test_bugCR-D-21_fatal_close_error.sh confirmation/CR-D-21/worktree <empty dir>
```

JDK 17.0.13, exit code 0. `[...]` marks omitted lines; the full output is in the `.log`.

```
checkout f5621196ce3d0a6a8e4ec08432adf559a6006c52, main sources changed: 0
openjdk version "17.0.13" 2024-10-15
== redeploy-control
[...]
[  8.527 s]   state                          NOT_READY                  NOT_READY
[  8.529 s]   datafile requests in 5 x 1 s   0 0 0 0 0                  0 0 0 0 0
[...]
[  8.533 s] ok: the provider was shut down
== redeploy
[  8.770 s] v1 deployed: READY, flag through a client: TARGETING_MATCH
[  9.790 s] v1 stopped: Jetty has closed its class loader
[ 10.011 s] v2 deployed: READY. Its provider replaced v1's, so the SDK has called shutdown() on v1's
[ 16.575 s] v1's provider now:                                          expected of a provider that was shut down:
[ 16.576 s]   state                          READY                      NOT_READY
[ 16.576 s]   datafile requests in 5 x 1 s   10 10 11 10 10             0 0 0 0 0
[ 16.577 s]   evaluation                     true TARGETING_MATCH       false ERROR PROVIDER_NOT_READY
[ 16.579 s]   a second shutdown()            threw java.lang.NoClassDefFoundError: com/optimizely/ab/internal/SafetyUtils
[ 36.829 s]   20 s later                     READY, 201 more datafile requests
[ 36.831 s]   its datafile turned the flag off meanwhile; evaluation: false TARGETING_MATCH
[ 36.831 s] DEFECT: shutdown() did not end the provider
== handback-control
[...]
[ 81.930 s]   20  NOT_READY, not polling
[ 81.930 s] ok: the provider was shut down
== handback
[127.092 s] 20 times deployed and stopped. Where the providers ended:
[127.092 s]   19  READY, still polling
[127.093 s]    1  READY, not polling
[127.093 s]    0  NOT_READY, still polling
[127.093 s]    0  NOT_READY, not polling
[127.093 s] DEFECT: shutdown() did not end the provider
the defect showed in 2 of 2 scenarios and in 0 of 2 controls
CR-D-21 TRIGGERED
[...]
20 x NoClassDefFoundError: com/optimizely/ab/internal/SafetyUtils (first at 10.071s on openfeature-provider-thread-1)
      left com/optimizely/ab/Optimizely.close
      left scala/util/Try$.apply
      left zio/openfeature/optimizely/OptimizelyFeatureProvider.shutdown
      left dev/openfeature/sdk/ProviderRepository.lambda$shutdownProvider$3
      left java/util/concurrent/FutureTask.run
[...]
```

- **What shows the bug:** the `state` and `datafile requests` lines under `redeploy`, against the expected values on the right. The last block shows the error passing through `Try` and out of `shutdown()`.
- **The one that stopped polling:** it failed on the HTTP client's class, after the poller had already stopped.
- **JDK 21.0.5:** same result, with 16 of 20 still polling in `handback` and 4 not.

**Limits**
- A real error was triggered at `:265` only. `:261` and `:266` have the same `Try`, but no class loads there in a normal shutdown, so that part rests on reading the code.
- The request rate comes from the test's 100 ms polling interval. The default is 5 minutes, so real traffic per leaked provider is small.
- The `handback` rate is for a minimal application on Jetty 11.

**One early side run broke your network rule.** It used `OptimizelyEvents.Batched.default` with the default HTTP client and tried to post one impression from the test datafile. HTTPS was routed to a closed local port and no TLS connection was ever opened, so nothing left the machine. It is not part of the test, and I replaced its evidence with a compliant run.

## Recommendation

Change `shutdown()` in two ways:

1. **Run every step, whatever the earlier ones threw.** Catch `Throwable` per step and store `NOT_READY` in a `finally`. Rethrow a fatal error as the cause of a `RuntimeException`, so the SDK logs it, as PR #1219 does.
2. **Close the config manager directly** if it is still running after `optimizely.close()`. The provider already holds it (`:68`).

| Tested change | Result over 21 providers |
|:--|:--|
| Part 1 only | all `NOT_READY`, all still polling |
| Parts 1 and 2 | all `NOT_READY`, none polling |

With both parts, the controls and the module's 23 specs (135 tests) also pass. The tested patch is `confirmation/CR-D-21/candidate-fix.patch`; it still needs formatting and a regression test. `investigation.md` and the validated `issue.json` are in the same directory.

## Checklist

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0: no added delay in the code under test, no injected state and no mocked error. The factory is called through its test seam for the HTTP client, as your network rule requires.
2. **Level 2/3 call sequence:** not applicable; neither was used.
3. **Who observes a wrong outcome?**
   - The OpenFeature SDK (`ProviderRepository.java:307-318`): its only shutdown request fails without a trace.
   - The datafile service: it keeps receiving requests from a stopped application.
   - The wrong evaluation (`OptimizelyFeatureProvider.scala:478-480`) was seen only by the test, because the stopped application has no callers left.
4. **Is it permanent?** Yes, until the JVM exits. I found nothing that retries or masks it, and a second `shutdown()` throws the same error.
