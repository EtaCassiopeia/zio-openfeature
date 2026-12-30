# MC-6

Status: REPRODUCED
Run: zof-optimizely-1

# MC-6: `track()` during `shutdown()` loses the conversion silently, or throws a raw `IllegalStateException`

- **Source**: MC
- **Novelty**: NEW
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:268

Both outcomes reproduce on unmodified code at `f5621196`, using only the public API and normal operations.

## Description

`shutdown()` (lines 251-269) stores `lifecycle = ShutDown` first, then closes the Optimizely client. It stores `stateRef = NOT_READY` only at line 268, after the close has returned. `track()` (lines 456-471) checks only `stateRef`, so until then it uses a client that is being closed:

- **Lost conversion.** The event consumer ends at its stop signal, but `BatchEventProcessor.process()` accepts events until the executor is shut down, which happens after `optimizely.close()`. `track()` returns normally and nobody reads the queue again.
- **Raw error.** Once the datafile manager is closed, `optimizely.getProjectConfig` (line 466) polls through a closed connection pool. This throws `IllegalStateException: Connection pool shut down`. `decide` wraps its equivalent call in `Try`; `track` does not.

Only conversions tracked while the provider closes are affected:

| Event endpoint | Length of the window |
|---|---|
| Nothing slow | 0.7 ms (median) |
| Answers in 1.5 s | 1.5 s |
| Unresponsive | 6 s (`closeTimeout` applied twice) |

A search of the project's issues, PRs and changelog on 2026-12-30 found no report of this. Upstream `main` (67081ace) has the same code.

## Trigger scenario

1. An application uses a provider from `OptimizelyProvider.make`, `scoped` or `layer` with the default batched events.
2. The provider shuts down, through a scope closing or `FeatureFlagsAdmin.shutdown`, while requests or background fibers still call `track`.
3. `optimizely.close()` queues the stop signal and waits for event requests in flight. `stateRef` still says `READY`.
4. A `track()` call now passes the check, and its event lands behind the stop signal (lost).
5. A call that arrives after the datafile manager has closed gets the raw exception. This also happens with `OptimizelyEvents.Disabled`.

`FeatureFlagsLive.trackImpl` and the OpenFeature client have no status check for `track`, so the provider's own check is the only safeguard.

## Developer intent

- `docs/optimizely.md:121`: "`track` fails when the provider is neither `READY` nor `STALE`, …". The state diagram has `READY --> NOT_READY: shutdown`.
- CHANGELOG, #454: "It fails, rather than silently doing nothing, when the provider is not ready, …"
- `decide` (lines 446-448) treats an exception from the closed client after a shutdown as a bug.
- `docs/optimizely.md:134` says "Events still queued when `closeTimeout` runs out are dropped." That does not cover this case: the 1.5 s close ended well within the 3 s timeout, and these events were accepted after the shutdown had begun.
- No comment, test or document accepts the behaviour. The late store dates from #140, before `track` (#494) and the event processor (#520) existed.

## Reproduction result

**Level 0** triggers both outcomes. Level 1 (the datafile client's `close()` returns 400 ms late) only makes the raw error certain in every run.

Command, on Java 21: `bash repro/test_bugMC-6_track_during_close.sh`. It exits 0. Excerpts from `repro/test_bugMC-6_track_during_close.log`:

```
commit f5621196ce3d0a6a8e4ec08432adf559a6006c52; main code unmodified; openjdk version "21.0.5" 2024-10-15 LTS

=== lost (exit code 0)
[   727.6 ms] state READY; track(before-1) returned normally
[   730.7 ms] shutdown() called on another thread
[   752.3 ms] before-1 arrived at the event endpoint: the event consumer has taken the stop signal and flushed
[   752.8 ms] state READY; track(during-1) returned normally
  ... during-2 to during-5 are the same ...
[  2052.6 ms] state READY; track(during-6) returned normally
[  2258.8 ms] shutdown() returned after 1528 ms; state NOT_READY
[  2259.1 ms] track(after-1) threw dev.openfeature.sdk.exceptions.ProviderNotReadyError: Optimizely provider is not ready (NOT_READY)
[  4271.7 ms] delivered, 2 s later: before-1
[  4271.8 ms] accepted but never delivered: during-1, during-2, during-3, during-4, during-5, during-6
[  4273.6 ms] still in the provider's event queue: during-1, during-2, during-3, during-4, during-5, during-6

=== natural (exit code 0)
[  2174.0 ms] events batched: 40 rounds; shutdown() took 347 / 736 / 25001 us (min/median/max)
[  2179.0 ms]   before    shutdown():    2900 calls:  2900 returned normally, 0 of them never delivered; 0 raw; 0 ProviderNotReadyError; 0 other
[  2179.5 ms]   during    shutdown():     584 calls:   564 returned normally, 551 of them never delivered; 19 raw; 1 ProviderNotReadyError; 0 other
[  2179.9 ms]   after     shutdown():     658 calls:     0 returned normally, 0 of them never delivered; 0 raw; 658 ProviderNotReadyError; 0 other
[  3733.3 ms] events disabled: 40 rounds; shutdown() took 70 / 127 / 225 us (min/median/max)
[  3764.2 ms]   rounds with a raw error in a call begun after shutdown() was called: 40 of 40, e.g. java.lang.IllegalStateException: Connection pool shut down

=== shutdown (exit code 0)
[   612.0 ms] providerStatus: ShuttingDown; FeatureFlags.boolean: Left(ProviderNotReady(ShuttingDown))
[   613.5 ms] FeatureFlags.track(during-1): Right(())
[  4143.3 ms] accepted but never delivered: during-1, during-2, during-3

=== raw (exit code 0)
[   576.8 ms] the datafile manager is closed; provider state READY
[   579.1 ms] provider.track: threw java.lang.IllegalStateException: Connection pool shut down
[   579.4 ms] OpenFeature Client.track: not an OpenFeatureError: java.lang.IllegalStateException: Connection pool shut down
[   586.8 ms] FeatureFlags.track: Left(ProviderError(java.lang.IllegalStateException: Connection pool shut down))

RESULT: all 7 scenarios reproduced the bug
```

- **Proof:** the `accepted but never delivered` lines and the `IllegalStateException` lines.
- **Expected:** every one of these calls fails with `ProviderNotReadyError`, as `track(after-1)` does.
- **Match with the counterexamples:** `lost` follows run1 states 8-12 (stop signal queued, state read as `READY`, event offered behind it). `raw` follows `TrackDocumentedError` states 11-13.

**Cause check:** I ran the same seven scenarios against two patched copies of the provider, kept outside the worktree:

| Provider | Scenarios that reproduce | Calls already in flight when `shutdown()` starts |
|---|---|---|
| Unmodified | 7 of 7 | some lost, some raw |
| A: also store `NOT_READY` right after `lifecycle.set(ShutDown)` | 0 of 7 | some still lost or raw |
| B: A, plus a read/write lock from `track`'s state check until the event is queued | 0 of 7 | none lost, none raw |

**Test limits:**
- The test's event handler has its own HTTP client; production shares the CMAB one.
- An earlier run on Java 17 reproduced the other six scenarios. `natural` printed the same evidence, then ran out of heap in the test's own bookkeeping, which is now fixed.

## Recommendation

1. Store `NOT_READY` right after `lifecycle.set(Lifecycle.ShutDown)`, before closing the client. Keep the final store too, because a racing `initialize()` can briefly publish `READY`.
2. Hold a gate in `track` from the state check until the event is queued, and have `shutdown()` take it before that store (patch B). Use a bounded wait, so a notification listener that shuts the provider down from inside `track` cannot deadlock. With patch B, 16 of the module's existing specs (80 tests) pass.
3. If only step 1 is done, also map a failing `getProjectConfig` in `track` to `ProviderNotReadyError`.
4. Add specs that call `track` during a shutdown with a slow event endpoint.

**Side effect of step 1:** evaluations made while a layer's scope closes will fail with `ProviderNotReady`; today they are still served. If they should keep working, have `track` check `lifecycle` instead of moving the store.

## Checklist

1. **Level 0 or 1 alone?** Yes. Level 0 triggers both outcomes.
2. **Injected pre-condition?** Not applicable: no state was injected and no source was changed.
3. **Real consumer?** Both of these were observed in the run:
   - Callers of `FeatureFlags.track`, through `core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:1328`, get `Right(())` for a conversion that is never sent.
   - Callers of the OpenFeature Java client's `track` get an exception that is not an `OpenFeatureError`.
4. **Permanent?** Yes for the lost conversion: it stays in the closed provider's queue, nothing resends it, and the caller was told it succeeded. The raw error stops once `shutdown()` returns.

## Also seen, separate from MC-6

- After an owning `FeatureFlags` instance has closed, `FeatureFlags.track` still returns `Right(())` and sends nothing. Neither patch changes this.
- An evaluation served while a layer's scope closes loses its impression in the same window.

The findings record `confirmation/MC-6/issue.json` passes validation, and the worktree is clean.
