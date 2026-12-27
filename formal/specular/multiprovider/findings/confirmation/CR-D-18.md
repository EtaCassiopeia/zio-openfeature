# CR-D-18

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-18: a domain-scoped member can be bound to a second domain

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:53
- **Severity**: Medium, as filed. Exposure is narrow today (see Trigger scenario).
- **Reproduction test**: `repro/test_bugCR-D-18_second_domain_chain.scala`, run by the `.sh` beside it, at Level 0

## Description

`LongAwareMultiProvider` does not override `isDomainScoped`, and neither does the SDK's `MultiProvider` it extends. A chain therefore answers the default, `false`, even when a member answers `true`.

The SDK's check for a second binding (`ProviderRepository.java:198-216`) asks only the chain, so it accepts a second domain. It then reuses the first registration and never initializes the member for the new domain.

The second domain's client is `Ready` but serves the first domain's values. The same provider on its own is refused.

## Trigger scenario

1. A provider keeps one persistent cache per domain. It opens that cache in `initialize(ctx, domain)` and answers `isDomainScoped = true`.
2. It goes into a chain: `FeatureFlags.multiProvider(List(cached, fallback))`.
3. The chain is the default provider of a `FeatureFlagRegistry`, which gives it to every domain without its own (`FeatureFlagRegistry.scala:282`).
4. `getClient("checkout")` initializes the member for `checkout`.
5. `getClient("search")` succeeds, and its reads come from `checkout`'s cache.

The same happens in three other cases:
- the default client is built first, then a named domain;
- two `fromProvider` layers use the chain with different domains;
- a second domain is swapped to the chain, which replaces a provider that was serving correct values.

**Exposure:** the member must declare itself domain-scoped. I found no published Java or Scala provider that does, so today it would be an application's own provider.

## Developer intent

- **The docs promise a refusal.** `docs/providers.md:147-148` says a domain-scoped provider "cannot be bound to a second domain at all: the build fails with the SDK's error". OpenFeature specification 1.1.8.1 makes this a MUST NOT.
- **The same omission was already fixed as a bug in four other wrappers.** `CHANGELOG.md:2293` (#333) says "`isDomainScoped` hid a wrapped provider's scoping from the SDK". The chain class was added later.
- **Nothing documents this as a limit of chains.** `DeferredProvider` has a similar limit, and `docs/extras.md:240-242` documents it.
- **No test covers it.** The triage of #466 left the multi-provider out of the wrapper checks as "upstream code".

**Prior reports:** I searched issues and PRs in every state in this project, java-sdk, spec, js-sdk and both contrib repos, plus the nine commits on `main` after the pinned SHA. None reports this. The closest is a review reply on java-sdk#1982, saying the SDK's `MultiProvider` "does not enforce `isDomainScoped()` itself". That concerns the SDK's class and was never filed as a defect.

## Reproduction result

PASS: the bug triggered in 6 of 6 runs that compiled, on `eefde76` with main sources unchanged.

Command: `bash repro/test_bugCR-D-18_second_domain_chain.sh`

Excerpt from the log (assertion details omitted):

```
HEAD:     eefde76bf9763156f7d21403e4ce62bcc88513c2
changed main sources: 0
    | alone/registry: checkout -> Serves(checkout-theme,Ready)
    | alone/registry: search -> Refused(IllegalArgumentException: Domain-scoped provider cannot be bound to more than one domain)
    + registry: a domain-scoped provider on its own is refused in a second domain
    | chain/registry: checkout -> Serves(checkout-theme,Ready)
    | chain/registry: search -> Serves(checkout-theme,Ready)
    | chain/registry: member initialized for [checkout]
    - registry: the second domain is refused, as the member alone is
    | chain/swap: search before the swap -> Serves(search-own-theme,Ready)
    | chain/swap: swap -> accepted
    | chain/swap: search after the swap -> Serves(checkout-theme,Ready)
    - swap: refused, and the second domain keeps its own provider's values
    | permanence: at once -> Serves(checkout-theme,Ready)
    | permanence: after the member's STALE, READY, CONFIGURATION_CHANGED -> Serves(checkout-theme,Ready)
    | permanence: after checkout moved off the chain -> Serves(checkout-theme,Ready)
    | permanence: member initialized for [checkout]
    - nothing later corrects the second domain's answers
5 tests passed. 5 tests failed. 0 tests ignored.
controls passed: 4/4   chain tests failing: 5/5   chain tests passing: 0/5
RESULT: BUG REPRODUCED
```

- **What shows the bug:** `chain/registry: search -> Serves(checkout-theme,Ready)`. The expected result is the refusal on the `alone/registry` line; `search`'s own cache holds `search-theme`.
- **Second check:** the project's own `WrapperLaws.delegation`, run on a chain, also fails on `isDomainScoped` (`repro/test_bugCR-D-18_wrapper_law.log`).

## Recommendation

Add one override to `LongAwareMultiProvider` (`confirmation/CR-D-18/proposed-fix.diff`):

```scala
override def isDomainScoped(): Boolean = children.asScala.exists(_.isDomainScoped())
```

I tested it on a separate copy:
- The reproduction spec passes 10 of 10.
- Nine existing core specs on chains, ownership, the registry and swaps pass 220 of 220 on Scala 3.
- Core also compiles on 2.13; I ran no tests there.

With the fix:
- **Test:** add one to `LongAwareMultiProviderSpec`. `WrapperLaws` can't be used as is, because four of its other checks fail on a chain with or without the fix.
- **Docs and changelog:** say that a chain with a domain-scoped member serves one domain. Setups that share such a chain today will start failing on their second domain.
- **Remaining gap:** a `DeferredProvider` member still answers `false` until it is built, as already documented.

## Checklist

1. **Level 0 or 1 alone?** Yes, Level 0: public API only, from a package outside the library, with no timing help.
2. **Injected state?** Not applicable.
3. **Who sees the wrong outcome?** Application code calling `FeatureFlags.string` (`FeatureFlags.scala:106`) on the client from `FeatureFlagRegistry.getClient` (`FeatureFlagRegistry.scala:153`).
4. **Permanent?** Yes. The member's own events, another `getClient`, and moving the first domain off the chain all left it wrong. The member was only ever initialized for `checkout`.
