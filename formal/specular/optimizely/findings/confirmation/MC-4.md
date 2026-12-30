# MC-4

Status: REPRODUCED
Run: zof-optimizely-1

## Description

`ObservingOptimizelyHttpClient.execute` records a successful datafile fetch for any status below 400 (`:59-60`). At that point the body has been neither read nor parsed. If the SDK then cannot use it, it logs an error and keeps the old datafile, but the recorded success stands.

The staleness watchdog looks only at that timestamp (`OptimizelyFeatureProvider.scala:307-308`). So the provider stays `READY` on an outdated datafile, or goes from `STALE` back to `READY` (`:318`).

One broken transfer is enough to make this last. SDK 4.7.0 stores `Last-Modified` before it reads the body. Every later poll then asks for changes since a revision the provider never got, a healthy service answers 304, and each 304 counts as a success.

**Effects**
- `FeatureFlags.providerStatus` stays `Ready` and `onProviderStale` never runs (`EventBridge.scala:280, 300-304`).
- `CircuitBreakerProvider` stays closed (`CircuitBreakerProvider.scala:218-220`). The documented breaker and fallback setup then serves the outdated value, where a 500 outage gives the fallback's value.

**Severity:** High, as filed. It only affects providers with `pollingInterval` set. Answering from the last accepted datafile is documented behaviour; the defect is the wrong status and whatever relies on it.

## Trigger scenario

1. The provider is `READY` on revision 2, with `pollingInterval` set.
2. Revision 3 is published, and its first transfer breaks off after the headers. The SDK keeps the `Last-Modified`, and `execute` records a success.
3. The service is healthy from then on and answers every poll with 304.
4. The provider stays `READY` on revision 2 until the next publication or a restart.

It also happens while every poll gets an answer below 400 without a usable datafile: half a datafile, an unknown datafile version, an HTML page, a redirect to a sign-in page, or a 204.

| Counterexample | What happens | Matching test |
|---|---|---|
| `MC_hunt_s6_service__run1.out` | unusable answer, deadline passes, the tick still sees a fresh timestamp | the `READY` cases, e.g. `200, half of the datafile` |
| `…__RecoveryHonest.out` | `STALE`, unusable answer, the tick moves to `READY` | `STALE, then 200, half of the datafile` |
| both `…AfterRejected.out` | the same, with the rejected `Last-Modified` stored | the two broken-transfer tests |
| `MC_hunt_s6_stale_live__StaleEventually_revisions3.out` | 304s renew the timestamp forever | `one broken transfer of revision 3, then a healthy service` |

## Developer intent

- **The rule is deliberate, but its reason fails here.** The class comment (`:19-22`) says 2xx and 304 "both mean the CDN was reachable and the poll worked". In these cases the poll did not work.
- **The user docs promise something else.** `docs/optimizely.md:151-153` says the provider goes `STALE` "after `staleAfter` without a successful fetch and `READY` when one succeeds". It never defines success as a status below 400.
- **The watchdog exists for this situation.** #267 asked for it because the provider "serves an aging datafile indefinitely — no `PROVIDER_STALE`, no error event, no operator signal that flag data is frozen". PR #309 added both cited lines.
- **#1086 asks this question but reports no defect.** It lists the below-400 rule under "Nothing is broken", then says: "A 200 whose datafile the SDK rejects must not hold the provider at READY forever. If it does, the finding's issue states which contract it adopts."
- **No earlier report found.** I searched issues and pull requests up to #1277. `main` at 67081ace still has the same code.

## Reproduction result

Reproduced at Level 0 on unmodified source, with no added delays, injected state or source patch. The test runs the real provider, SDK poller, watchdog and `FeatureFlags` layer against in-process WireMock. The 100 ms poll and 1 s `staleAfter` are ordinary configuration, shortened to keep the run fast.

```
bash repro/test_bugMC-4_run.sh
```

Output from `confirmation/MC-4/reproduction-output.log` (exit code 1):

```
source f5621196ce3d0a6a8e4ec08432adf559a6006c52, files changed or added: 0
openjdk version "21.0.5" 2024-10-15 LTS
MC-4 BUG     | STALE, then 200, half of the datafile                     | after 3 s: FeatureFlags=Ready provider=READY events=[Ready] polls answered=30 serves revision 2
MC-4 BUG     | STALE, then one broken transfer of revision 3, then a healthy service | after 3 s: FeatureFlags=Ready provider=READY events=[Ready] polls answered=30 serves revision 2
MC-4 BUG     | breaker + fallback, 200, half of the datafile             | after 8 s: FeatureFlags=Ready, the feature is still ON (outdated Optimizely answer)
MC-4 CONTROL | breaker + fallback, 500                                   | after 8 s: FeatureFlags=Stale, the feature is OFF (the fallback answers)
MC-4 CONTROL | 500                                                       | after 8 s: FeatureFlags=Stale provider=STALE events=[Stale] polls answered=80 serves revision 2 | then only 500s: Stale after 0.0 s
MC-4 CONTROL | 403                                                       | after 8 s: FeatureFlags=Stale provider=STALE events=[Stale] polls answered=80 serves revision 2 | then only 500s: Stale after 0.0 s
MC-4 CONTROL | connection reset                                          | after 8 s: FeatureFlags=Stale provider=STALE events=[Stale] polls answered=80 serves revision 2 | then only 500s: Stale after 0.0 s
MC-4 BUG     | 200, half of the datafile                                 | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | 302 to a sign-in page that answers 200                    | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | 200, a datafile version the SDK does not know             | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | 200, connection drops in the body                         | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | 200, an HTML page                                         | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 CONTROL | one 500, then a healthy service with revision 3           | after 8 s: FeatureFlags=Ready provider=READY events=[ConfigurationChanged] polls answered=80 serves revision 3 or later | then only 500s: Stale after 1.1 s
MC-4 CONTROL | 304 for the datafile it holds                             | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | 204                                                       | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2 | then only 500s: Stale after 1.1 s
MC-4 BUG     | one broken transfer of revision 3, then a healthy service | after 8 s: FeatureFlags=Ready provider=READY events=[] polls answered=80 serves revision 2
MC-4 BUG     | one broken transfer of revision 3, then a healthy service | every poll sends If-Modified-Since: Tue, 29 Dec 2026 08:00:00 GMT; anyone else gets revision 3: true
MC-4 BUG     | one broken transfer of revision 3, then a healthy service | then only 500s: Stale after 1.1 s; then healthy for 3 s: FeatureFlags=Ready provider=READY events=[Ready] polls answered=31 serves revision 2
MC-4 BUG     | one broken transfer of revision 3, then a healthy service | then revision 4 is published: served after 0.1 s
6 tests passed. 10 tests failed. 0 tests ignored.
```

- **Expected:** `Stale` after about 1 s without a usable datafile, as in the 500, 403 and connection-reset controls.
- **Observed:** every `BUG` line shows `Ready` while serving revision 2. The assertion fails with `Ready() was not equal to Stale()`.
- **It does not clear with time:** the main cases ran 8 s, which is 8 times `staleAfter` and 80 answered polls. The poller and watchdog were alive throughout: once the service returned only 500s, the provider went `STALE` after 1.1 s.
- **It is repeatable:** two more runs also gave 6 passed and 10 failed.
- **The cause is confirmed:** with only `ObservingOptimizelyHttpClient` replaced by a corrected version, all 16 tests pass. Eight existing provider specs (34 tests) also pass with it.

## Recommendation

Adopt this contract: **a fetch succeeds when it brings a datafile the SDK accepts, or a 304 for the datafile the SDK holds.**

Change `ObservingOptimizelyHttpClient.execute` as follows:
- **304:** record a success.
- **2xx:** buffer the body and parse it with `DatafileProjectConfig.Builder`. If it parses, record a success. If not, close the response and throw `IOException`, so the SDK never stores that `Last-Modified` and the next poll fetches the revision again.
- **Any other status:** not a success.

This is the version used in the control run, saved in `confirmation/MC-4/root-cause-control/`. Its cost is parsing each 200 twice; 304s cost nothing extra.

A smaller change would count a 2xx only if it parses, and ignore 304s after a rejected one. The status would then be right, but the provider would stay on the old revision until the next publication. I did not test this option.

Also update the class comment (`:19-22`), the `FetchObserver` comment (`OptimizelyFeatureProvider.scala:547-551`) and `docs/optimizely.md` to define a successful fetch. The new tests belong in `OptimizelyStalenessSpec`, except the breaker tests, which need `extras`; the `optimizely` module does not depend on it.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0.
2. **Reachability for Level 2/3:** not applicable, neither was used.
3. **Who observes a wrong outcome?**
   - Users of `FeatureFlags.providerStatus` and `onProviderStale`, through `core/src/main/scala/zio/openfeature/internal/EventBridge.scala:280`.
   - `extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:218`, which never trips, so callers get the outdated `true` instead of the fallback's `false`.
4. **Is it permanent, or resolved or masked later?** It lasts as long as the unusable answers do. After one broken transfer it lasts until the next publication or a restart. Nothing downstream corrects it, and the 304s even lift a `STALE` caused by a real outage. The only trace is the SDK's error log: one line for a broken transfer, then nothing.

The Phase 1 evidence is in `confirmation/MC-4/investigation.md`. `confirmation/MC-4/issue.json` is written and passes `specular findings validate`.
