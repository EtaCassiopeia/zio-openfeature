# MC-9

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-9: a chain loses a member's `ERROR`, `FATAL` or `STALE` reported while another member is still initializing

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:167
- **Reproduction test**: `repro/test_bugMC-9_lost_member_status.sh`. It runs `test_bugMC-9_real_providers.scala` (Level 0) and `test_bugMC-9_lost_member_status.scala` (Level 1). Reached at Level 0.

## Description

A multi-provider chain ignores its members' status events until every member has initialized (`:167`, `if (!running) None`). It then marks them all `READY` (`:116`). If one member is already up and reports `ERROR`, `FATAL` or `STALE` while a slower one is still starting, that report is lost.

The chain then reads `READY` with a broken member until that member reports something else. After flagd's `FATAL` that never happens, which answers the question left open in #1083: yes, it is lost for good.

Medium, because the window lasts only as long as the slowest member's start (at most `initTimeout`, 30 s by default) and flag values are not corrupted. The loss is silent, though, and it defeats health checks, error handlers, the circuit breaker and the sync build's startup check.

## Trigger scenario

1. An application chains flagd and Optimizely with `FeatureFlags.multiProvider`.
2. flagd's `initialize()` returns after 0.4 s. Optimizely is still downloading its datafile, which it waits up to 25 s for by default.
3. flagd loses its service and reports `STALE`, then `ERROR` after its 10 s grace period. If its credentials are refused instead, it reports `STALE`, then `FATAL`, and shuts itself down. Each is sent once.
4. The chain drops every report.
5. Optimizely finishes, and the chain sets both members `READY`.

This is the counterexample's path: `MemberInitReturn(1)`, `MemberEmit(1)`, `ChildDrop`, `InitFinal`. In the counterexample the drop comes just after member 2 returns, here just before; both go through the same check.

flagd sends `FATAL` this way only in in-process mode with `fatalStatusCodes` set (empty by default). The `ERROR` case needs no special settings.

## Developer intent

The behaviour is deliberate, but the rule it cites does not cover this case.

- **For it:** the comment at `:112-114` and PR #614 say initialization makes every member `READY` "as the SDK does for a provider whatever it emitted meanwhile". The SDK overrides only what a provider reports before *its own* `initialize()` returns, and applies every later event.
- **Against it:** `docs/providers.md:187` says "The chain's status is the worst of its members'", with no exception for startup. Only handler delivery is limited to "once the chain has initialized" (`:188`).
- **Also against it:** the triage of #602 planned for a `FATAL` during initialization to count.
- **Tests:** `LongAwareMultiProviderSpec.scala:472` covers only a `STALE` sent from inside the member's own `initialize()`.

**Novelty search:** I ran 16 keyword searches over issues and PRs, and checked everything updated since 2026-12-12 and the file's history. Nothing reports this. #602/#614 fixed a different cause.

## Reproduction result

PASS (bug triggered). Command: `timeout 11m bash repro/test_bugMC-9_lost_member_status.sh`, exit code 0, on unmodified `eefde76`. The Level 0 program reproduced it in 5 of 5 runs and the Level 1 program in 6 of 6.

Level 0 uses the released flagd 0.15.0 and this repository's Optimizely provider against local services, with nothing controlled. The first block is a control: same incident, fast second member.

```
right | flagd's service refuses the credentials | chain, Optimizely's datafile downloads at once
    0.4 s  flagd's own initialize() has returned
    0.4 s  providerStatus is Ready
    2.2 s  -- flagd's service refuses the credentials --
    2.2 s  flagd reports STALE
    2.3 s  providerStatus is Stale
    7.3 s  flagd reports FATAL
    7.3 s  providerStatus is Fatal
   24.0 s  providerStatus is still Fatal; onProviderStale calls 1, onProviderError calls 1; readiness probe fails; boolean("checkout") fails with ProviderFatal
LOST | flagd's service refuses the credentials | chain, Optimizely's datafile downloads in 14 s
    0.4 s  flagd's own initialize() has returned
    2.2 s  -- flagd's service refuses the credentials --
    2.2 s  flagd reports STALE
    7.2 s  flagd reports FATAL
   14.4 s  providerStatus is Ready
   24.0 s  providerStatus is still Ready; onProviderStale calls 0, onProviderError calls 0; readiness probe passes; boolean("checkout") answers true
LOST | flagd's service is down | chain, Optimizely's datafile downloads in 14 s
    0.4 s  flagd's own initialize() has returned
    2.2 s  -- flagd's service is down --
    2.2 s  flagd reports STALE
   12.3 s  flagd reports ERROR
   14.4 s  providerStatus is Ready
   24.0 s  providerStatus is still Ready; onProviderStale calls 0, onProviderError calls 0; readiness probe passes; boolean("checkout") answers true
BUG REPRODUCED: every report made behind the slow second member is lost, every control is right
```

Level 1 holds the second member in `initialize()` with testkit's `Fault.HangUntilReleased`, which makes the order certain. All 8 reports in the window are lost and all 15 controls are right. For example:

```
  right      | chain, after both members initialized           | breaker ERROR, evaluations rejected, 0 of 10 reached the failed member
  LOST       | chain, while the other member still initializes | breaker READY, evaluations answers true, 10 of 10 reached the failed member
```

The full log is `repro/test_bugMC-9_lost_member_status.log`.

**Cause check:** I changed only this check, on a copy outside the checkout. All 10 lost outcomes became the documented ones and none of the 19 controls changed. A sync build then failed with "Provider in ERROR state after initialization", as `FeatureFlagsFactories.scala:25-44` intends; today it starts.

**Not tested:** a configuration change dropped at `:155`.

## Recommendation

The maintainers need to decide which reports made during startup count:

- **(a) Each member's last report (recommended).** This is the smallest change and matches the open java-sdk PR #2004. I tried it on the copy: 45 of 46 existing chain tests pass. The one that fails is `LongAwareMultiProviderSpec.scala:472`, whose expectation would change.
- **(b) Only reports made after the member's own `initialize()` returned.** This is exactly the SDK's rule and keeps that test, but the chain must then see each member's `initialize()` return. Not tried.
- **(c) Keep the behaviour and document it** in `docs/providers.md:187`, `docs/spec-compliance.md:69` and the scaladoc at `:43-47`. Health checks and `onProviderError` then cannot be trusted for a chain after a troubled start.

With (a) or (b):

- **Sync builds:** one fails if any member is in `ERROR` or `FATAL` when the chain finishes initializing.
- **Order of announcement:** announce the chain's status after the SDK has written its own `READY`, for example through `ManagedProvider`'s existing `announcement` (`:805`). Announced from inside `initialize()` it was never overwritten in 800 tries, but nothing guarantees that order.
- **Regression tests:** add `ERROR`, `FATAL` and `STALE` cases to `MultiProviderEventsSpec`, with the second member held in `initialize()`.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0, with real providers and the public API.
2. **Injected state?** None; Levels 2 and 3 were not used.
3. **Who observes the wrong outcome?** All of these were seen in the runs:
   - `providerStatus` and `awaitReady` (`FeatureFlagsLive.scala:302`, `:712`)
   - `onProviderError` and `onProviderStale` (`:741`, `:744`), never called
   - evaluations, which pass the `Fatal` check (`Evaluator.scala:81`)
   - the circuit breaker (`CircuitBreakerProvider.scala:462-473`)
4. **Permanent or masked?** Not masked. After flagd's `FATAL` it is permanent, because flagd has shut itself down. After an outage it lasts until flagd reconnects. Nothing re-reads a member's state, and the status stayed wrong for the 10 s watched after startup.
