# MC-3

Status: REPRODUCED
Run: zof-registry-1

MC-3: an owner shut down explicitly tears the reused API down again when its scope closes (D-3)

MC-3 is reproduced against the real code using only the public API (Level 0). The same result came out in all 3 independently forked test JVMs, with 18 of 18 tests passing.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:75
- **Severity**: Medium
- **Reproduction test**: `repro/test_bugMC-3_stale_owner_close.sh` (runner) and `repro/test_bugMC-3_stale_owner_close.scala` (spec), Level 0. Logs: `repro/test_bugMC-3_stale_owner_close.log` and `.run1.log`.
- **Records**: `confirmation/MC-3/investigation.md`, `confirmation/MC-3/confirmation.md`, and `confirmation/MC-3/issue.json` (`specular findings validate` returned `"valid": true`).

## Description

`FeatureFlagsFactories.scopeFinalizer` (`FeatureFlagsFactories.scala:66-84`) always runs the owner's teardown when an owning instance's scope closes: `ApiInstances.retireSiblings` at `:75`, then `boundedApiShutdown`, which calls `api.shutdown()`, at `:80-81`. It never checks whether that instance already did the same teardown through an explicit `FeatureFlagsAdmin.shutdown` (`FeatureFlagsLive.scala:1119-1121`).

Two facts make that matter:
- The OpenFeature SDK 1.23.0 `shutdown()` resets the same `OpenFeatureAPI` object so it can be used again.
- `ApiInstances` (`ApiInstances.scala:25-33`) keeps every instance ever registered on that object.

So a shut-down owner's later scope close retires every instance built on the reset API in the meantime, permanently. It also shuts down their provider, or a provider the user bound directly, and empties the slots.

## Trigger scenario

Every step uses public API on the process-global `OpenFeatureAPI.getInstance()`. The numbers in brackets are the counterexample states.

1. Build `A = FeatureFlags.fromProvider(p1)` in its own scope `SA`. With the default config, A owns the global API. [2-4: Check, Create, Complete]
2. Call `FeatureFlagsAdmin.shutdown` on A while `SA` stays open. p1 is shut down and the SDK resets the API. [5-6: OwnerClose (explicit), ApiReuse]
3. Reuse the API in one of two ways. [7: UserBind]
   - Build a new layer `B = FeatureFlags.fromProvider(p2)`, either as an owner or as a domain client (non-owner). This is what the docs advise after a shutdown ("build a new layer instead"). No slot warning is logged, because the slot holds the SDK's no-op provider.
   - Or the user calls `api.setProviderAndWait(p2)` directly.
4. `SA` closes while B, or the user's binding, is still live. B is retired, `p2.shutdown()` runs, and the slot becomes "No-op Provider". [8: StaleClose, which violates `StaleCloseSparesReusedApi`]

The trigger needs scopes that are not nested, where the old scope closes after its replacement is built. Examples are an application-managed `Scope.Closeable`, or test suites that share the global API. ZIO's `ScopedRef` and `Reloadable` are **not** affected: in ZIO 2.1.27, `ScopedRef.set` closes the old scope before acquiring the new value (`zio/ScopedRef.scala:86-88`). A nested `ZIO.scoped` is not affected either.

## Developer intent

- **The documented next step is the trigger.** `docs/lifecycle.md:169-171` and `docs/upgrading.md:408` say a shut-down instance is never revived, so "build a new layer instead".
- **The only stated reason for the scope close to repeat the teardown doesn't apply here.** `docs/lifecycle.md:176-178` says it exists to finish an *interrupted* shutdown. In this case the shutdown completed.
- **A second teardown is meant to be a no-op.** The test at `LifecycleTeardownSpec.scala:113-133` is named "…shuts nothing down again".
- **The developers' own model tears down once.** `formal/registry/README.md:59,68` describes a single `OwnerClose` for the owner's "shutdown or scope close", after which `owner` is `None`.
- **The SDK supports reuse.** The 1.23.0 bytecode shows `shutdown()` installs a fresh `ProviderRepository` and `EventSupport`.
- **Prior reports:** none. I searched upstream issues and PRs, including PR #1105 merged today. The closest are #1101 (a build registering in the owner's teardown window, a different mechanism and site), #652 and #1019. None reports this mechanism.

## Reproduction result

**PASS: the anomaly was triggered.** Level 0 means public API only: the spec is in package `repro.mc3`, outside `zio.openfeature`, there are no probes, and main code is unchanged (`main code changes vs HEAD: 0`). The steps run in sequence with no races to win.

Command, run on JDK 21.0.5 at HEAD cc27e9c:

```
bash repro/test_bugMC-3_stale_owner_close.sh
  -> sbt -batch -Dsbt.supershell=false "core/testOnly repro.mc3.BugMC3StaleOwnerCloseSpec" x 3
```

Verbatim output, S3 with B as an owner (run 1):

```
[MC-3]        57.3 ms  A built: FeatureFlags.fromProvider(p1), default config -> owns OpenFeatureAPI.getInstance()
[MC-3]        75.1 ms  p1.shutdown()   <- called on thread 'openfeature-provider-thread-2'
[MC-3]        76.7 ms  A.shutdown returned (explicit FeatureFlagsAdmin.shutdown); A's scope is still open
[MC-3]        81.1 ms  B built on the reset API in a scope of its own (owner, default slot)
[MC-3]       390.1 ms  closing A's scope (A was shut down before B existed)
[MC-3]       407.9 ms  p2.shutdown()   <- called on thread 'openfeature-provider-thread-2'
[MC-3]       410.0 ms  A's scope closed
[MC-3]   'already holds provider' warnings logged while B was built = List()
[MC-3]   B status 300 ms later, before A's scope close = Ready
[MC-3]   p2 shutdown() calls before A's scope close = 0
[MC-3]   B status after A's scope close     (correct: Ready) = NotReady
[MC-3]   B read after A's scope close       (correct: Right(p2)) = Left(ProviderNotReady(NotReady))
[MC-3]   p2 shutdown() calls after A's close (correct: 0) = 1
[MC-3]   slot provider name after A's scope close (correct: p2) = No-op Provider
[MC-3]   B status 1 s later = NotReady
[MC-3]   B.setProvider(p3) afterwards = Left(ProviderNotReady(NotReady))
```

Verbatim output, R1, which is the exact counterexample with the user binding p2:

```
[MC-3]        12.0 ms  user: OpenFeatureAPI.getInstance().setProviderAndWait(p2) returned
[MC-3]       323.6 ms  closing A's scope (A was shut down before the user bound p2)
[MC-3]       330.5 ms  p2.shutdown()   <- called on thread 'openfeature-provider-thread-1'
[MC-3]       332.7 ms  A's scope closed
[MC-3]   user's client read after binding p2 = p2
[MC-3]   p2 shutdown() calls after A's scope close (correct: 0) = 1
[MC-3]   user's client read after A's scope close (correct: p2) = default
[MC-3]   user's client provider state after A's scope close = NOT_READY
[MC-3]   default slot provider 1 s later = No-op Provider
```

Each of the 3 runs ended with `6 tests passed. 0 tests failed.`, and the runner printed `== sbt exit status: 0`. The variant with B as a non-owner domain client gave the same outcome (B `NotReady`, p2 shut down).

The **controls** confirm the cause:
- Closing A's scope before the reuse leaves B `Ready` and p2 untouched.
- The log capture does record the documented slot warning when a live slot is rebound. That shows the empty warning list in S3 is real: this is not the documented misuse.

The trace matches the counterexample's actions, order and invariant. The cause is `scopeFinalizer` at `:75` and `:81`.

## Recommendation

- **Run the owner's API teardown at most once.** Set a per-instance flag inside `teardown(tearDownApi = true)`'s uninterruptible region, after `boundedApiShutdown`, `resolveAll` and `releaseLeftBehind` complete. Have `scopeFinalizer` skip `retireSiblings` and the API teardown when the flag is set, while still calling `markClosed`. Leave the flag unset when a shutdown is interrupted during sibling retirement, so the documented case of the scope close finishing an interrupted shutdown keeps working.
- **Optionally, track an API generation in `ApiInstances`.** Bump it after each `api.shutdown()`, and let only an owner of the current generation retire instances or shut the API down.
- **Keep the S3 and R1 scenarios as regression tests**, asserting that B stays `Ready` and p2 is not shut down.

## Checklist

1. **Did Level 0 alone trigger it?** Yes. Only public API and normal operations were used. The sleeps in the spec only check that the state holds over time; they don't widen any race window.
2. **Level 2 or 3 used?** No. The steps line up with counterexample states 2–8 as listed above.
3. **Who observes the wrong outcome?**
   - Callers of B's typed reads: `FeatureFlags#string` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:106-112`) goes through `Evaluator.checkProviderStatus` (`core/src/main/scala/zio/openfeature/internal/Evaluator.scala:79-82`) and returns `Left(ProviderNotReady(NotReady))`. B's `setProvider` is refused.
   - The user's own SDK client: `Client.getStringValue` returns `default` with state `NOT_READY`.
   - p2 itself: its `shutdown()` runs while it is serving.
4. **Is the bad state permanent?** Yes. One second later B is still `NotReady`, `setProvider(p3)` is refused (p3 is never initialized), and the slot is still "No-op Provider". p2 has been shut down once and no later path rebinds it. No safeguard masks any of this: `warnIfSlotBound` stays silent.
