# MC-1

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-1: A chain shut down while it initializes ends READY

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:115

## Description

`LongAwareMultiProvider.initialize` ends by setting the chain and every member to `READY` and `running` to true (:115-118). It never checks whether a `shutdown()` ran in the meantime. If one did, the chain ends `READY` with every member shut down and detached.

Nothing corrects this afterwards. The `shutDown` flag is still set, so :129 absorbs every later `shutdown()`, and detached members can't change the status.

The library relies on this state. When a second synchronous build finds the chain already in its slot, `verifyProviderState` (`FeatureFlagsFactories.scala:25-31`, called at :335) is the last check before serving it. The chain answers `READY`, so the build succeeds.

## Trigger scenario

1. An application builds `FeatureFlags.fromProvider(chain, config.withDomain(d).withInitTimeout(t)).retry(...)`, and one member takes longer than `t` to initialize.
2. The build fails with a `TimeoutException`, and the library shuts the chain down.
3. The member's `initialize()` returns normally, as `OptimizelyFeatureProvider`'s does when it is shut down. The chain then sets itself `READY`.
4. The retry is served as `Ready`, with every member closed and never initialized again.

What it takes:
- **Slot:** it must outlive the failed build, meaning a domain client with default ownership, or `ApiOwnership.Shared`.
- **Member:** its `initialize()` must return rather than throw after the shutdown. With a member that throws, the retry was refused.
- **Timeout:** `initTimeout` must be shorter than the member's own limit. By their defaults (30 s against Optimizely's 25 s wait), that pair should not reach it; I read this from the constants and did not run it.

`FeatureFlagRegistry`, an isolated API and an owned default slot are not affected, because they initialize the chain again. A repeated `setProvider` was refused.

## Developer intent

Everything found says this state is wrong; no comment or test accepts it.
- **Chain status:** `docs/providers.md` says it "is the worst of its members'".
- **Build check:** `FeatureFlagsFactories.scala:20-23` says the build "refuses to serve" a provider that is not `READY` or `STALE`.
- **Existing test:** `MultiProviderEventsSpec.scala:197-206` asserts `NOT_READY` after a shutdown.
- **Same race, guarded elsewhere:** `OptimizelyFeatureProvider.scala:193-196` reverts to `NOT_READY` "rather than report READY on a shut-down provider". `DeferredProvider.scala:33-35` fails an overtaken `initialize`.
- **`formal/acquire/README.md:41`:** the runs are consistent with it, but it only covers a chain whose initialization fails. Here the same absorbed second call is what makes the wrong state stick.

**Tracker search (2026-12-27):** I searched all 532 issues and 647 pull requests, open and closed. None reports this mechanism; #1083 only raises it as a question. The file on `main` (bc75ce17) is identical to the pinned commit, so it is unfixed.

## Reproduction result

Reproduced at **Level 0** on unmodified code at `eefde76`, in 40 s:

`bash .specular-output/repro/test_bugMC-1_ready_after_shutdown.sh` (exit 0 means reproduced)

Selected lines; the full output is in `repro/test_bugMC-1_run.log`. `Served(a,b)` is the readiness probe and a flag read.

```
[MC-1 direct-1] shutdown() returned:                    chain NOT_READY
[MC-1 direct-1] initialize() ended (returned):         chain READY
[MC-1 direct-1] a second shutdown() returned:           chain READY, member shutdowns (1,1)
[MC-1 direct-3] shutdown() has cleared, not yet detached: chain NOT_READY (state 17)
[MC-1 direct-3] initialize() ended:                       chain READY (state 18)
[MC-1 direct-3] member b's CONFIGURATION_CHANGED forwarded by the chain: true
[MC-1 direct-3] shutdown() returned:                      chain READY, a member still attached: false (state 29)
[MC-1 consumer-4] fromProvider(chain).retry(recurs(1)): Right(Served(Ready,Left(ProviderNotReady(NotReady))))
[MC-1 consumer-4] members: slow{initialize x1, shutdown x1, NOT_READY} fast{initialize x1, shutdown x1, NOT_READY}; chain READY
[MC-1 control-6] fromProvider(member).retry(recurs(1)): Left(java.lang.IllegalStateException: Provider in NOT_READY state after initialization)
[MC-1 optimizely-control-1] Right(Served(Ready,Right(true)))
[MC-1 optimizely-2] Right(Served(Ready,Right(false))); Optimizely provider NOT_READY, chain READY
[MC-1 optimizely-3] Right(Served(Ready,Left(ProviderNotReady(NotReady)))); Optimizely provider NOT_READY, chain READY
[MC-1 optimizely-control-4] Left(java.lang.IllegalStateException: Provider in NOT_READY state after initialization)
contract tests: 7 failed, 0 passed; controls: 4 passed, 0 failed
RESULT: MC-1 reproduced
```

- **Same bug as the counterexample:** `direct-3` follows its states 15-29 in order and breaks the same invariant through the same block.
- **Wrong outcome (`consumer-4`, `optimizely-3`):** the build is served as `Ready`, but reads fail.
- **Silent variant (`optimizely-2`):** under `firstSuccessful` the application gets the fallback's `false` instead of Optimizely's `true`, with no error.
- **Expected outcome (`control-6`, `optimizely-control-4`):** the same provider outside a chain is refused.
- **Trigger rate:** 200 of 200 retries were served wrongly.

**Checklist**
1. **Did Level 0 or Level 1 alone trigger it?** Yes. `consumer-4` and the Optimizely tests use only public API, with no latch or hook. `direct-3` adds Level 1 timing help inside a test member, to match the counterexample's order.
2. **Level 2 or 3?** Not used.
3. **Which real consumer sees it?** The synchronous build at `FeatureFlagsFactories.scala:335`, and through it the application's readiness probe and flag reads.
4. **Is it permanent?** Yes, until a new `initialize()`, which nothing on that slot calls. A second `shutdown()` is absorbed, and a third build one second later is still served. No safeguard masks it.

## Recommendation

- **Fix:** apply the last block of `initialize` only if no `shutdown()` or newer `initialize()` has started since the call began. Count those calls under `lock` and compare. Checking the `shutDown` flag is not enough, because a new `initialize()` resets it at :82 while an overtaken one may still be running.
- **Tested:** `confirmation/MC-1/fix-control.patch` does this.
  - All 11 reproduction tests pass with it, and 200 of 200 retries are refused.
  - `LongAwareMultiProviderSpec` (36), `AcquireOwnershipSpec` (38) and `MultiProviderEventsSpec` (10) pass with and without it. The `AcquireOwnershipSpec` JVM did not exit by itself in either case, so a time limit ended it.
  - I did not run the full `sbt test`.
- **To decide:** whether an overtaken `initialize` should also throw, as `DeferredProvider` does. If it returns normally, the SDK still marks the slot `READY`, and an async build never checks `getState`. A second async build on the same domain is served as `Ready` even for a provider outside a chain, so the guard alone does not close that gap.
