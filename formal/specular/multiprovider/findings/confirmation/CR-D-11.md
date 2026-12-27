# CR-D-11

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-11: a nested chain whose event channel is already held makes `initialize` fail

- **Source**: Code Review
- **Novelty**: NEW. I searched open, closed and recently merged issues and PRs in `EtaCassiopeia/zio-openfeature` and `open-feature/java-sdk`. The closest is [#882](https://github.com/EtaCassiopeia/zio-openfeature/issues/882), fixed by #938: the same missing name, but in a swap's name read and the wrappers' `getName`. Both cited files are identical on today's `main`, so this is unfixed.
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: `core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:94-98`
- **Reproduction test**: `repro/test_bugCR-D-11_nested_chain_channel_held.sh` (with the `.scala` and `.log` of the same name), Level 0

## Description

`LongAwareMultiProvider.initialize` treats only an `IllegalStateException` from attaching as a sign that something else holds a member's event channel. The SDK builds that refusal's message from the member's name (`EventProvider.java:62`). A chain has no metadata until its first `initialize` succeeds (`MultiProvider.java:58`, `:171`).

For a nested chain that has never been initialized, the refusal is therefore a `NullPointerException`. It escapes the catch and fails the outer chain before any member is initialized.

## Trigger scenario

The member is a chain that has never completed an `initialize`, and its channel is already held in one of these ways:

1. **Listed twice:** `multiProvider(List(nested, nested))`. This fails every time, because nothing ever initializes the nested chain.
2. **Also registered with an API:** `fromProviderAsync(nested)` returns, then a second instance is built on `multiProvider(List(overrides, nested))` while the first is still starting. This is sequential code with no race.
3. **In two chains:** two registry domains each end in the same nested chain and are asked for together.

## Developer intent

The documentation promises the opposite of what happens:

- **Docs:** `docs/providers.md:197-199` says a member that "is also registered with an API, sits in another chain, or appears twice in this one" keeps its channel and "counts in this chain as a member that sends no events". The comment at `:91-93` agrees.
- **History:** Issue #602 first planned to let this fail initialization. PR #614 deliberately changed that, naming all three cases.
- **Tests:** `MultiProviderEventsSpec.scala:187` pins "a member listed twice does not fail the chain", but only with an ordinary member.

## Reproduction result

Command: `bash repro/test_bugCR-D-11_nested_chain_channel_held.sh`, on unmodified `eefde76`, SDK 1.23.0, JDK 21. Three side-by-side runs gave the same result on every check.

Each scenario runs with an ordinary member (control) and with a nested chain. Excerpts from the log:

```
  [listed-twice] attempt 1: flag=true
CHECK control HOLDS listed-twice
  [listed-twice] attempt 1: FAILED GeneralError: Cannot invoke "dev.openfeature.sdk.Metadata.getName()" because the return value of "dev.openfeature.sdk.EventProvider.getMetadata()" is null
CHECK documented BROKEN-BY-CR-D-11 listed-twice

  [async-start] first instance: status Ready
  [async-start] second instance: status Fatal
  [async-start] second instance, a flag of its own member: FAILED ProviderFatal$: Provider is in an irrecoverable error state
  [async-start] second instance's own member was initialized: 0 times
CHECK documented BROKEN-BY-CR-D-11 async-start

  [two-domains-at-once] rounds that served both domains: 10 of 10
CHECK control HOLDS two-domains-at-once
  [two-domains-at-once] rounds that served both domains: 0 of 10
CHECK documented BROKEN-BY-CR-D-11 two-domains-at-once

  [trace] caused by java.lang.NullPointerException: Cannot invoke "dev.openfeature.sdk.Metadata.getName()" because the return value of "dev.openfeature.sdk.EventProvider.getMetadata()" is null
  [trace]     at dev.openfeature.sdk.EventProvider.attach(EventProvider.java:62)
  [trace]     at dev.openfeature.sdk.EventProviderAccess$.attach(EventProviderAccess.scala:36)
  [trace]     at zio.openfeature.internal.LongAwareMultiProvider.initialize$$anonfun$1(LongAwareMultiProvider.scala:96)

== controls that hold: 6 of 6; documented checks broken by CR-D-11: 6 of 6, that hold: 0
RESULT: CR-D-11 REPRODUCED
```

- **Cause isolated:** a nested chain that has been initialized once before can be listed twice without trouble. Only the missing name makes the difference.
- **Attribution:** the registry replaces the cause with a fixed message, so each scenario also ran with the testkit's call recorder around the outer chains. Everything they threw was this exception.
- **Kept separate:** rebuilding the *same* outer chain object after a failure also fails, at the site CR-D-17 covers. Each attempt here uses a new outer chain.

**Checklist**

1. **Level 0 or 1 alone?** Yes. Five of the six broken checks are Level 0; `two-domains-ordered` uses a latch (Level 1).
2. **Injected state?** Not applicable: no state injection and no source patch.
3. **Who observes it?**
   - An application's `FeatureFlags.fromProvider` layer fails to build (`FeatureFlagsFactories.scala:328-333`).
   - `FeatureFlagRegistry.getClient` returns `ProviderInitializationFailed` without the cause (`FeatureFlagRegistry.scala:363-376`).
4. **Permanent or masked?** Nothing masks it.
   - **Listed twice:** every attempt fails.
   - **Async instance:** it was `Fatal` four init timeouts later, although the nested chain itself was `Ready`.
   - **Registry:** the failed call is final, but a later `getClient` succeeds once the nested chain is up.

## Recommendation

Fix it in `EventProviderAccess.attach` (`:28-41`): when the SDK's refusal surfaces as a `NullPointerException`, throw the `IllegalStateException` that method already documents. `attached` (`:62-75`) has the same gap. Then add nested-chain cases next to `MultiProviderEventsSpec.scala:187`.

Giving `LongAwareMultiProvider` a name before it initializes would be weaker. It misses a hand-built SDK `MultiProvider` member, which fails the same way here, and it conflicts with `WrappedMultiProviderNameSpec.scala:71-87`.

I have not tested this fix.
