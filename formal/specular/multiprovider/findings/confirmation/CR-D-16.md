# CR-D-16

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-16: the chain's `shutdown()` never returns when its caller holds a lock a member's `shutdown()` needs

- **Source**: Code Review
- **Novelty**: NEW
- **Severity**: Medium (permanent and silent once triggered, but the trigger is narrow)
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:237-256
- **Reproduction test**: `repro/test_bugCR-D-16_caller_lock_deadlock.scala`, run by `repro/test_bugCR-D-16_run.sh` (Level 0)

## Description

`shutDownMembers` runs each member's `shutdown()` on a new thread and joins them all with no time limit (`LongAwareMultiProvider.scala:237-256`). If the caller holds a reentrant lock that a member's `shutdown()` needs, the member waits for the caller and the caller waits for the member, for good.

This is a regression from 782a79f (#1125). Before it, members shut down on the caller's thread, which can enter the lock again. The SDK's own `MultiProvider` still works that way.

When the lock is the SDK API's write lock, the damage goes beyond the calling thread:
- `setProviderAndWait` never returns or reports why the member failed, and nothing is logged.
- Later `setProvider`, `FeatureFlags.fromProvider` and `api.shutdown()` calls on that API never return. `fromProvider` does not stop at its 30 s init timeout either.
- No provider's events are delivered on that API. `FeatureFlags` on another domain keeps reporting `Ready` for a provider that went `STALE`.
- Flag evaluations on other domains still answer.

## Trigger scenario

1. An application calls `api.setProviderAndWait(FeatureFlags.multiProvider(List(remote, follower)))`. This holds the API's write lock across `initialize` (`OpenFeatureAPI.java:262-272`).
2. `remote` fails to initialize, so the SDK calls the chain's `shutdown()` on the same thread (`MultiProvider.java:162`).
3. `follower.shutdown()` calls `api.removeHandler`, which needs that lock, from its own thread (`OpenFeatureAPI.java:488`).
4. The caller waits at `LongAwareMultiProvider.scala:250`, and `follower` waits for the caller's lock.

The same happens when an application calls the chain's `shutdown()` while holding a monitor that a member's `shutdown()` enters.

**Limits on the trigger:**
- The application has to register the chain, or shut it down, itself. The library registers with `setProvider` only (`FeatureFlagsFactories.scala:309-311`), and that route returns.
- The chain needs at least two distinct members; a single one runs on the caller's thread.
- The member must need the lock in `shutdown()` but not in `initialize()`. The SDK initializes members on a pool, so one that needs it there hangs in the SDK's own `MultiProvider` too.
- No provider in this repository takes the API's lock in `shutdown()`, and a code search of `open-feature/java-sdk-contrib` found none that calls `removeHandler`. The affected member is one an application writes.

## Developer intent

- **The change to threads was deliberate; the deadlock is not mentioned.** The decision comment on #1125 says "callers see the same contract" and notes that calls now "run off the calling thread". It covers interrupts in detail and never mentions locks.
- **The code comment expects the old behaviour.** The caller waits "as it did when they ran on its thread" (`LongAwareMultiProvider.scala:219-223`).
- **Registering a provider yourself is supported.** `docs/providers.md:139` describes it, and the project's own spec registers a chain with `setProviderAndWait` (`LongAwareMultiProviderSpec.scala:130-135`, `:284`). Nothing advises against it.
- **The cost of a hang there is known.** `ProviderRegistration.scala:20-23` says it "wedges every later `setProvider`, rollback re-registration and `api.shutdown()`".
- **No test covers it.** None of the chain's shutdown tests has a caller that holds a lock.

**Prior reports:** none found. I searched open and closed issues and merged PRs for six terms, including "deadlock", "removeHandler" and "setProviderAndWait". I also checked the newest items (#1120 to #1179) and every upstream commit to this file; the last one predates the pinned commit.

## Reproduction result

**PASS at Level 0**: public API only, no delays, no injected state, unmodified sources at `eefde76`, JDK 21.0.5.

Command: `timeout 170 repro/test_bugCR-D-16_run.sh` (exit 0 after 57 s; full output in `repro/test_bugCR-D-16_output.log`)

The chain (excerpt):
```
=== register, chain
  setProviderAndWait                                       HAS NOT RETURNED after 5005 ms
  "app-main" WAITING on java.lang.Thread@51a9ad5e
      at java.lang.Thread.join(Thread.java:2155)
      at zio.openfeature.internal.LongAwareMultiProvider.shutDownMembers$$anonfun$2(LongAwareMultiProvider.scala:250)
      at zio.openfeature.internal.LongAwareMultiProvider.shutdown(LongAwareMultiProvider.scala:135)
      at dev.openfeature.sdk.multiprovider.MultiProvider.initialize(MultiProvider.java:162)
      at dev.openfeature.sdk.OpenFeatureAPI.setProviderAndWait(OpenFeatureAPI.java:264)
  "app-main/multi-provider-shutdown-follower" WAITING on java.util.concurrent.locks.ReentrantReadWriteLock$NonfairSync@6aa8e115, held by "app-main"
      at dev.openfeature.sdk.OpenFeatureAPI.removeHandler(OpenFeatureAPI.java:488)
      at crd16.Follower.shutdown(test_bugCR-D-16_caller_lock_deadlock.scala:54)
  each of the two waits for the other                      true
  interrupted the caller; setProviderAndWait               HAS NOT RETURNED after 29053 ms
  setProviderAndWait                                       HAS NOT RETURNED after 53055 ms
  since then: SDK client, domain billing                   true (after 0 ms)
  since then: setProvider, domain search                   HAS NOT RETURNED after 48008 ms
  since then: FeatureFlags.fromProvider, domain reports    HAS NOT RETURNED after 48008 ms
  since then: billing's change reaches its handler         false (after 45007 ms)
  since then: checkout's STALE reaches its status          false (after 45011 ms)
  since then: api.shutdown()                               HAS NOT RETURNED after 48008 ms
  checkout's status                                        Ready
  still the same cycle                                     true
  deadlocked threads the JVM's own detector finds          0
=== rounds, chain
  0 lines logged
  calls that have not returned                             100 of 100
```

Expected behaviour, from the SDK's `MultiProvider` over the same members (the chain from before 782a79f gives the same):
```
=== register, sdk
  LOG ERROR ProviderRepository: Exception when initializing feature provider dev.openfeature.sdk.multiprovider.MultiProvider (java.util.concurrent.ExecutionException: dev.openfeature.sdk.exceptions.GeneralError: connection refused)
  setProviderAndWait                                       threw GeneralError: dev.openfeature.sdk.exceptions.GeneralError: connection refused (after 1 ms)
  after: checkout's STALE reaches its status               true (after 12 ms)
  after: api.shutdown()                                    returned (after 1 ms)
```

All 13 runs:
```
register           chain   stuck     expected stuck     ok
rounds             chain   stuck     expected stuck     ok
direct             chain   stuck     expected stuck     ok
register           sdk     returned  expected returned  ok
rounds             sdk     returned  expected returned  ok
direct             sdk     returned  expected returned  ok
register           before  returned  expected returned  ok
direct             before  returned  expected returned  ok
register-nolock    chain   returned  expected returned  ok
async              chain   returned  expected returned  ok
library            chain   returned  expected returned  ok
healthy            chain   returned  expected returned  ok
lock-in-init       sdk     stuck     expected stuck     ok
```

This is the claimed defect: same call sequence, same wait at `:250`, same lock.

## Recommendation

Document the restriction now, in the `FeatureFlags.multiProvider` scaladoc and at `docs/providers.md:194-196`. Members shut down on threads of their own, so a member's `shutdown()` must not need a lock the caller holds. Such a chain should be registered with `setProvider` or a library factory, not `setProviderAndWait`.

If user-registered chains should work fully, change the code instead (not tried here):
- **Change:** shut members down in order on the caller's thread, and move the remaining ones to their own threads only when one has not returned within a short grace period. That keeps what #1125 fixed.
- **Remaining gap:** it can still deadlock if one member outlasts the grace period and a later one needs the lock.
- **Cost:** a member running on the caller's thread can swallow an interrupt, which two existing specs guard against.

A regression test belongs in `LongAwareMultiProviderSpec`: the `register` scenario, with a time limit.

## Checklist

1. **Level 0 or 1 alone?** Yes, Level 0.
2. **Injected state?** Not applicable; none was used.
3. **Which real caller sees a wrong outcome?**
   - The application thread in `OpenFeatureAPI.setProviderAndWait` (`OpenFeatureAPI.java:264`) hangs instead of getting the `GeneralError`.
   - `FeatureFlags.fromProvider` on another domain hangs at `EventBridge.scala:355`.
   - `FeatureFlags.providerStatus` (`FeatureFlags.scala:464`) on a third domain stays `Ready` after its provider reported `STALE`.
   - The member that takes the lock is scripted, but it uses only public SDK calls.
4. **Permanent?** Yes. The same cycle was still there after 53 s, over three times the library's 15 s shutdown bound, and an interrupt did not break it. Nothing masks it.
