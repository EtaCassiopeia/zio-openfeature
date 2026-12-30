# CR-D-30

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-30: A first datafile that the SDK rejects is reported as one that did not load

- **Source**: Code Review
- **Novelty**: NEW. I searched issues and PRs in `EtaCassiopeia/zio-openfeature` (open, closed and merged, up to #1280, merged today). The nearest is #431, which had the same misleading text but a different cause (no JSON parser) and is fixed. `main` at `6cb1d01c` still has this defect.
- **Severity**: Low suggested (the finding says Medium)
- **Location**: `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:183-186` (the better-fitting message is at `:209-212`)

## Description
`initialize()` waits for a latch that opens only once the SDK holds a parsed datafile. When the SDK refuses a datafile, its poller logs the error and returns `null`, exactly as it does for a failed fetch. The wait then runs out, and the application is told the datafile "did not load … check the SDK key and network reachability", although the service answered 200.

Only the reported cause is wrong. The state (`ERROR`), exception type and timing are the same as for a failed fetch, and no code reads the text. The harm falls on whoever diagnoses the failed start.

**Correction to the finding:** `:209-212` can be reached with the SDK's own manager in one case. That is a caller-built client whose manager was stopped, when the first of two fetches is accepted and the second refused. A rejected first datafile never reaches it.

## Trigger scenario
1. The application builds a provider with `OptimizelyProvider` and passes it to `FeatureFlags.fromProvider`.
2. The service answers 200 with a body the SDK refuses. I tested truncated JSON, an HTML page, an empty body, datafile version 5, and a flag naming an unknown experiment id.
3. After `initWait` (25 s by default), the layer build fails with the message above.

A client the caller built from an invalid static datafile gets the same message, with no SDK key or network involved.

## Developer intent
The evidence is mixed.

**Points towards accepted behaviour:**
- `docs/testing-real-providers.md:118` and `OptimizelyFaultSpec.scala:72-74` expect "datafile did not load" for an unparseable body.
- They cover only that trigger and only the first half of the message, not the advice about key and network.

**Points towards a defect:**
- The provider has a separate message for a "possible auth or parse failure" (`:211`), written in the same commit as the other one (#140).
- #431 was filed and fixed because init failed "with a misleading 'check the SDK key and network'" while the CDN answered 200.

## Reproduction result
**Triggered at Level 0**, on the unmodified worktree at `f5621196`, with the same result in two runs. Command: `bash repro/test_bugCR-D-30_rejected_first_datafile.sh`

Excerpt from `repro/test_bugCR-D-30_rejected_first_datafile.log`:
```
  - datafile version 5
      service answered: 11 x 200
      application got after 2013 ms: "Optimizely datafile did not load within PT2S; check the SDK key and network reachability"
      raised at OptimizelyFeatureProvider.scala:185
      only the body corrected: built; lifecycle_flag=true (3 ms)
  - 403
      service answered: 11 x 403
      application got after 2023 ms: "Optimizely datafile did not load within PT2S; check the SDK key and network reachability"
  - truncated JSON, default settings
      service answered: 1 x 200
      application got after 25032 ms: "Optimizely datafile did not load within PT25S; check the SDK key and network reachability"
== RESULT
  controls behave: true; the SDK refuses every rejected body: true
  rejected datafiles reported as not loaded, blaming key and network: 5 of 5
  distinct messages over 5 rejected and 4 failed fetches: 1
  "reported invalid configuration after datafile load" seen for a rejected first datafile: never
BUG TRIGGERED
```

- **Expected:** an error saying the datafile arrived but was refused.
- **Actual:** the same text as for a 403, 404, 500 or reset connection.
- **Key and network were fine:** the same server, key and URL worked as soon as the body was corrected.

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Injected state:** not applicable, none was used.
3. **Who observes it?** The caller of `FeatureFlags.fromProvider`, through `core/src/main/scala/zio/openfeature/internal/ProviderRegistration.scala:718-719`. With async start it is the `onProviderError` handler (`FeatureFlagsAdmin.scala:37`). Both were observed in the run.
4. **Is it permanent?** Yes, for that start. Async start only adds "Provider initialization exceeded PT5S" and ends `Fatal`. The SDK logs the real cause at ERROR if the application has an SLF4J binding. That limits the harm but does not change the error received, so it is not a mask.

## Recommendation
- **Choose the message by whether the service has answered.** `confirmation/CR-D-30/fix-check/candidate.patch` does this with the existing fetch observer. With it, 0 of 5 rejected datafiles are misreported and the four fetch failures keep their text. I ran only the reproduction against it, not the module's tests.
- **Use neutral wording for caller-built clients**, which the patch does not cover. A 200 cut off mid-body also counts as "answered" in the patch, so the text should allow for that.
- **Keep waiting out `initWait`** rather than failing on the first refusal, because a later poll may bring a valid datafile.
- **Update the places that expect the old text:** `docs/testing-real-providers.md:118` and `OptimizelyFaultSpec.scala:72-74`. Also add this cause to `docs/optimizely.md:183`, which lists only a wrong key or unreachable URL.

`issue.json` is written and passes validation. The evidence is in `investigation.md` and `confirmation.md` in the finding directory.
