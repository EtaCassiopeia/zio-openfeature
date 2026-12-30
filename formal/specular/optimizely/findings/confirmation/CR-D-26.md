# CR-D-26

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-26

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:136

## Description

A provider from `OptimizelyProvider.fromOptimizelyClient` never hears about new datafiles if the client and its datafile manager have separate `NotificationCenter`s. That is what both SDK builders create by default (`HttpProjectConfigManager.java:373-375`, `Optimizely.java:2065-2066`).

`initialize()` registers its only datafile handler on the client's center (`OptimizelyFeatureProvider.scala:136`), but the poller notifies the manager's. The registration succeeds, the handler never runs, and nothing is logged. This has two effects:

- **No change event.** `PROVIDER_CONFIGURATION_CHANGED` is never emitted. `onConfigurationChanged` handlers are not called, and `CachingProvider` keeps serving the old value until its `ttl` ends (5 minutes by default).
- **Failed start.** A first datafile that arrives while `initialize()` waits does not end the wait. The provider checks the client once before waiting (`:174`) and not again afterwards. It fails after 25 s with "Optimizely datafile did not load … check the SDK key and network reachability", although the datafile has loaded.

Reads without a cache are correct, because they use the client's current datafile.

## Trigger scenario

1. The application builds its client as in "Advanced usage" of the SDK's `core-httpclient-impl/README.md`: `HttpProjectConfigManager.builder()…build()`, then `Optimizely.builder().withConfigManager(manager).build()`. `OptimizelyFactory.newDefaultInstance(configManager)` gives the same wiring.
2. It passes the client to `fromOptimizelyClient`.
3. Then one of these happens:
   - A flag changes in Optimizely. No fault or race is needed.
   - The first datafile arrives after the SDK's blocking timeout (10 s by default) but within the provider's 25 s wait.

By the SDK source, clients from `OptimizelyFactory.newDefaultInstance(sdkKey)` share one center and are not affected.

## Developer intent

- **Known for the factory's own client:** the comment at `OptimizelyProvider.scala:453-458` says that without a shared center, handlers "never see subsequent datafile updates — observed empirically". The fix (#160, PR #161) covers only that client. #160 calls it "a real production bug, not just a test concern".
- **Same default in the specs:** #541 and PR #542 fixed it there as test-only.
- **Docs promise the event:** `docs/optimizely.md:144` says a new revision makes the provider emit `ConfigurationChanged`, with no exception.
- **Docs omit the requirement:** "Bring your own client" (`:218-225`) names one wiring requirement, a `CmabService`. Neither it nor the scaladoc mentions the center.
- **No coverage:** no spec calls `fromOptimizelyClient`.

I found no existing report for clients passed to `fromOptimizelyClient`, and nothing that says a missing event is accepted there.

## Reproduction result

This reproduces at Level 0: unmodified checkout `f5621196`, public API, WireMock on loopback, nothing held and no state injected.

```
.specular-output/repro/test_bugCR-D-26_separate_notification_centers.sh
```

| | Separate centers | One center (control) |
|---|---|---|
| `onConfigurationChanged` calls for 3 new datafiles | 0 | 3 |
| Cached flag after it is switched off | still `true` after 25 s | `false` after 0.1 s |
| Synchronous start, datafile loaded at 12.4 s | fails at 35.1 s | ready at 12.4 s |
| Asynchronous start, datafile loaded at 3.2 s | `Fatal` from 31.1 s, stays | `Ready` at 3.2 s |

Output of the last run (exit 0):

```
openjdk version "21.0.5" 2024-10-15 LTS
BUG SHOWN      events, readme
                 served rev-1, then rev-2, rev-3, rev-4; onConfigurationChanged handler called 0 times for 3 changes
                 separate centers; datafile notifications: 3 on the manager's, 0 on the client's
BUG SHOWN      events, sdk-factory
                 served rev-1, then rev-2, rev-3, rev-4; onConfigurationChanged handler called 0 times for 3 changes
                 separate centers; datafile notifications: 3 on the manager's, 0 on the client's
control ok     events, shared
                 served rev-1, then rev-2, rev-3, rev-4; onConfigurationChanged handler called 3 times for 3 changes
                 one center; datafile notifications: 4 on the manager's, 4 on the client's
control ok     events, make
                 served rev-1, then rev-2, rev-3, rev-4; onConfigurationChanged handler called 3 times for 3 changes
BUG SHOWN      cache, readme, ttl 5 min (the default)
                 read true (TargetingMatch); switched off in Optimizely; the client itself decides false
                 25.0 s later the application still reads true (Cached); the test stops watching here
                 separate centers; datafile notifications: 1 on the manager's, 0 on the client's
BUG SHOWN      cache, readme, ttl 8.0 s
                 read true (TargetingMatch); switched off in Optimizely; the client itself decides false
                 the application reads false 7.9 s after the client does
                 separate centers; datafile notifications: 2 on the manager's, 0 on the client's
control ok     cache, shared, ttl 5 min (the default)
                 read true (TargetingMatch); switched off in Optimizely; the client itself decides false
                 the application reads false 0.1 s after the client does
                 one center; datafile notifications: 2 on the manager's, 1 on the client's
BUG SHOWN      start, readme, synchronous, default timeouts, first datafile takes 12 s
                 client built at 10.0 s, datafile loaded at 12.4 s
                 FeatureFlags layer FAILED at 35.1 s: Optimizely datafile did not load within PT25S; check the SDK key and network reachability
                 a second provider on the same client starts at once and serves rev-1
                 separate centers; datafile notifications: 1 on the manager's, 0 on the client's
control ok     start, shared, synchronous, default timeouts, first datafile takes 12 s
                 client built at 10.0 s, datafile loaded at 12.4 s
                 FeatureFlags layer built at 12.4 s
                 a second provider on the same client starts at once and serves rev-1
                 one center; datafile notifications: 1 on the manager's, 1 on the client's
BUG SHOWN      start, readme, asynchronous, blocking timeout 1 s, poll interval 1 s, first datafile takes 3 s
                 datafile loaded at 3.2 s; status NotReady from 1.1 s, Error from 26.1 s, Fatal from 31.1 s
                 after revision 2 has loaded too: status Fatal, an evaluation FAILED: ProviderFatal; the client itself decides true
                 separate centers; datafile notifications: 2 on the manager's, 0 on the client's
control ok     start, shared, asynchronous, blocking timeout 1 s, poll interval 1 s, first datafile takes 3 s
                 datafile loaded at 3.2 s; status NotReady from 1.1 s, Ready from 3.2 s
                 after revision 2 has loaded too: status Ready, an evaluation gives rev-2; the client itself decides true
                 one center; datafile notifications: 2 on the manager's, 2 on the client's

RESULT: bug shown in 6 of 6 cases; 5 of 5 controls ok
```

- **Right bug:** with separate centers, the center holding the handler received 0 notifications in every case. The handler never ran, so the revision gate is not involved. A count can include the first datafile, which is why some read 4 for 3 changes.
- **Repeatability:** all 6 runs of the working test gave this result. One earlier run is not counted, because a fault in the test's slow-response server also broke a control; `investigation.md` has the details.
- **Released version:** the published 2.2.1 jars show the bug in the same 6 cases, and the module's main code is identical there.
- **Test settings:** the `events` and `cache` cases poll every 200 ms. The 12 s datafile is sent in pieces, because 10 s of silence would trip the SDK's socket timeout and fail the fetch itself.

## Recommendation

1. **Register the handler on the center the datafile manager notifies.** `confirmation/CR-D-26/trial-fix.patch` does this with a small Java helper in package `com.optimizely.ab`.
   - With it, 0 of the 6 cases show the bug, all controls pass, and so do the module's 126 tests. I built it with Scala 3 only.
   - It reads a package-private SDK field, so it needs re-checking on SDK upgrades, as `ObservingOptimizelyHttpClient` already does.
   - An overload that takes the manager's center would need only public API, but existing callers would stay broken until they change their code.
2. **Until then, document the workaround** in the scaladoc and in "Bring your own client": pass the same `NotificationCenter` to both builders. The `shared` controls show that this works.
3. **Add specs that go through `fromOptimizelyClient`** with separate centers.

## Pre-verdict checklist

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Real path to an injected pre-condition:** not applicable, nothing was injected.
3. **Who observes the wrong outcome?** All three were observed in the run:
   - `CachingProvider.scala:194` never clears its cache, so the application reads a stale flag.
   - Handlers registered through `FeatureFlagsAdmin.scala:43` are never called.
   - The application's `FeatureFlags.fromProvider` layer fails to build or ends in `Fatal`.
4. **Is it permanent or masked?** Not masked.
   - None of the later revisions was announced.
   - `ttl` limits how long a stale value is served but does not prevent it. I watched the 5-minute default for 25 s, not to its end.
   - `Fatal` remained after the next datafile loaded; per `docs/lifecycle.md:19-20`, only `setProvider` ends it.
