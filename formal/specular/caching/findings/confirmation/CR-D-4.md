# CR-D-4

Status: REPRODUCED
Run: zof-caching-1

CR-D-4 is real and reproduces with nothing held, but I'd rate it Low rather than Medium. The race is narrow, and what it leaves behind is small.

- **Source**: Code Review
- **Novelty**: NEW
- **Severity**: Low (the finding says Medium)
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:200

## Description

`CachingProvider.initialize()` checks for an earlier shutdown under a lock. It then calls the wrapped provider's `initialize()` after releasing the lock (`:200`, and `:205` for the overload the SDK uses).

If a whole `shutdown()` runs in between, the wrapped provider comes up after its only shutdown, and `initialize()` returns normally. Every later `shutdown()` on the wrapper does nothing (`:217`).

## Trigger scenario

1. An application wraps a provider built with `OptimizelyProvider.fromOptimizelyClient(client)` in `CachingProvider` and registers it.
2. An SDK thread passes the shutdown check and is descheduled before calling the wrapped provider.
3. The application shuts down, and the wrapper's `shutdown()` runs to its end on another thread.
4. The first thread resumes and initializes the provider.

Factory-built Optimizely providers, `DeferredProvider` and nested wrappers refuse to initialize after a shutdown, so they are not affected.

## Developer intent

- **Accepted in core:** #1055 and `QueuedCallCancelSpec:107-125` accept this order for core's own wrapper. My comparison run left the provider up there too, with no `CachingProvider` involved.
- **The finding's quote is cut short:** the full comment at `ManagedProvider.scala:469-472` covers only calls that have not started.
- **Not accepted here:** `docs/extras.md:32` says closing the scope shuts down the wrapped provider. `DeferredProvider`, in the same package, already handles this race, and #265 treated the same leftover as a bug.
- **Not a duplicate:** I searched all 1,202 issues and PRs and found no report of this mechanism at this site. #1141 was a missing check; this is what can still happen after that check.

## Reproduction result

I reached Level 0 (nothing held) and Level 1 (a debugger breakpoint pauses one thread). No code or state was changed. The commands were:

- `./test_bugCR-D-4_run.sh`
- `SECONDS_L0=240 WORKERS=3 ./test_bugCR-D-4_run.sh callers`

**Level 0, direct calls.** The `= 781` line is the finding's exact order:
```
L0-noted| rounds (one initialize() against one shutdown()) = 4546384 in 45s, nothing held
L0-noted|   initialize() refused with FatalError             = 2225269, threw anything else = 0
L0-noted|   provider left up after its wrapper's shutdown()  = 1143, reading READY = 1143
L0-noted|   of those, still up after two more shutdown()s    = 1143
L0-noted|   handlers on the application's client at the end  = 1143
L0-noted|   of those left up, the provider's initialize() began
L0-noted|     after its shutdown() had returned            = 781
L0-noted|     after its shutdown() had begun               = 128
L0-noted|     before its shutdown() began                  = 234
```
The last 234 come from a similar gap inside the Optimizely provider itself, not from this finding.

**Level 0, the SDK's own threads** (one of three workers):
```
L0-sdk-noted| api.setProvider(wrapper) then api.shutdown() = 588118 in 240s, nothing held
L0-sdk-noted|   shutdown started before the provider was READY = 296088
L0-sdk-noted|   provider left up = 7, still up after one more wrapper.shutdown() = 7
L0-sdk-noted|   handlers on the application's client at the end = 7
L0-sdk-noted|   of those left up, the provider's initialize() began
L0-sdk-noted|     after its shutdown() had returned            = 5
L0-sdk-noted|     after its shutdown() had begun               = 1
L0-sdk-noted|     before its shutdown() began                  = 1
```
Across all three workers, 20 of about 892,000 overlapping rounds left the provider up, in a loop tuned to hit the window.

**Level 1** (`BUG` rows are the finding, `ctl` rows are controls, `cmp` rows are nearby gaps):
```
scenario              paused at                          provider after shutdown  expected
BUG-direct            CachingProvider.scala:200          LEFT UP                  LEFT UP
BUG-layer             CachingProvider.scala:205          LEFT UP                  LEFT UP
ctl-before-check      CachingProvider.scala:199          down                     down
ctl-running-direct    OptimizelyFeatureProvider.scala:174 down                     down
ctl-running-layer     OptimizelyFeatureProvider.scala:174 down                     down
cmp-provider-entry    OptimizelyFeatureProvider.scala:114 LEFT UP                  LEFT UP
cmp-core-gap-bare     ManagedProvider.scala:609          LEFT UP                  LEFT UP
cmp-core-gap-cached   ManagedProvider.scala:609          down                     down
```
`BUG-direct` ends with `RESULT handlers=1 state=READY`. Correct behaviour is what the controls show: `RESULT handlers=0 state=NOT_READY`.

**Checklist**
1. **Level 0 or 1 alone?** Yes. Level 0 triggers it by direct calls and through the SDK's own threads. Through a full `FeatureFlags` layer, I confirmed this exact order only with the Level 1 pause. Two layer rounds left the provider up with nothing held: one was the provider's own gap, and the other's order was not recorded.
2. **Level 2 or 3?** Not used.
3. **Who sees the wrong outcome?** An application that manages its own Optimizely client (`OptimizelyProvider.scala:398`). Its client keeps the handler registered at `OptimizelyFeatureProvider.scala:136`, and the provider still reads READY (`:192`). Flag values are not affected. Larger leaks with other providers are argued only.
4. **Permanent or masked?** Permanent as far as the wrapper goes: further `shutdown()` calls changed nothing in any left-up round, and I found no mask. From reading the code, the application could still shut the provider down directly.

## Recommendation

After the wrapped provider's `initialize()` returns, check `shutdownRan` again. If it is set, shut the provider down and throw the existing `FatalError`, as `DeferredProvider` does.

I tried this outside the worktree (`trial-fix.diff`):
- **Race:** none of 15.6 million direct rounds left the provider up, against 1,964 of 10.4 million without the fix. Both `BUG` scenarios end with the provider down.
- **Existing specs:** the 22 spec files I ran around the wrapper pass with and without it (230 tests). `CachingReplaySpec` ran no tests either way, and I did not run the full suites.
- **Cost:** when a shutdown lands while the provider is still initializing, the provider now sees a second `shutdown()`. The comment at `:213-215` says it must see only the first, so that needs a maintainer's decision.

`CircuitBreakerProvider` has the same check-then-call shape, which I read but did not run. Following the guidance, I'd report this as a line under #1141 rather than as a new issue.

`issue.json` validates. The logs and the diff are in `confirmation/CR-D-4/`, and no tracked file in the worktree changed.
