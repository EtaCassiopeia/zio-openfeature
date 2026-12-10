# CR-gap-3

Status: REPRODUCED
Run: zof-lane-1

I've confirmed CR-gap-3. The finding's own claim reproduces, but it is known and documented SDK behaviour. The same delegate-event path also has a new defect in `CircuitBreakerProvider`, which I reproduced at Level 0. That new defect is what I'm reporting as REPRODUCED.

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:198
- **Severity**: Medium
- **Reproduction**: `repro/test_bugCR-gap-3_delegate_emission_order.sh`, which runs `repro/test_bugCR-gap-3_delegate_emission_order.scala`. No library code was changed.

## Description

**The finding's own claim is known.** When a delegate emits twice back to back without waiting for the first, the two events can reach the SDK slot in either order. The cause is SDK 1.23.0's `EventProvider.emit`, which runs each emission as a separate task on a thread pool. It happens with no library code involved at all (scenario B below).

- #601 reported it.
- #700, #666 and #939 decided it is documented behaviour and needs no product change.
- It is documented at `docs/lifecycle.md:28-31` and `:153-157`, `docs/extras.md:21-25`, `OrderedEmitter.scala:26-27`, `ManagedProvider.scala:41-44` and `EventBridge.scala:75-87`.

I am not reporting that part.

**The new defect: the breaker decides and announces in two separate steps.** `CircuitBreakerProvider.onDelegateEvent` (`CircuitBreakerProvider.scala:198-214`) first changes the breaker, then calls `lane.enqueue`.

- An ERROR event runs `breaker.trip()`.
- A READY event runs `breaker.reset()` and forwards only if `breaker.isClosed`.
- The breaker's own events work the same way: `if (breaker.recordSuccess(permit)) emitReady()` and `if (breaker.recordFailure(permit)) emitStale(..)` (`:359-361`, `:378-379`, `:464-468`).

The lane only keeps the order of `enqueue` calls, not the order of the decisions behind them. Delegate callbacks run at the same time on SDK pool threads. So two events can be decided in one order and reach the SDK slot in the other. The comment at `:187-188` says the opposite: "the SDK applies them in the order they were decided here".

**The result is a breaker that is Open while the status reads Ready.** The breaker ends `Open(External)` while the SDK slot and `FeatureFlags.providerStatus` read READY. Every evaluation is rejected with "Circuit breaker rejected", yet the status says Ready.

- Neither arrival order of the two events can produce this end state, so it is not the documented swap.
- It also happens with a delegate that does wait for each emission, when its ERROR races the breaker's own READY after a successful half-open probe (scenario D).
- The reverse mismatch also occurs: breaker Closed, slot ERROR.

## Trigger scenario

Both scenarios build the stack through FeatureFlags' factory on an isolated API, and the delegate emits through `EventProvider.emit`.

**C: the finding's own scenario.** `CircuitBreakerProvider(delegate)` with the default config.
1. The delegate emits PROVIDER_ERROR, then PROVIDER_READY, without waiting for the first. Both `onDelegateEvent` calls run at once, because the lock that wraps them (`EventProviderBridge`) only takes a shared read lock.
2. The READY handler runs `reset()`, and its `isClosed` check returns true.
3. The ERROR handler runs `trip()`, so the breaker is now `Open(External)`, then calls `enqueue(ERROR)`.
4. The READY handler calls `enqueue(READY)`.
5. The SDK applies ERROR, then READY, so the slot and status read READY while the breaker stays Open.

`protect` rejects every evaluation until `resetTimeout` passes, which is 30 s by default. With `resetTimeout = Duration.Infinity` it stays that way until the delegate's next READY.

**D: a delegate that waits for each emission.** The breaker is `Open(External)` and `resetTimeout` has passed.
1. An evaluation runs as the half-open probe and succeeds, and `recordSuccess` closes the breaker.
2. Before that thread reaches `emitReady()`, the delegate's ERROR runs `trip()` and `enqueue(ERROR)`.
3. The probe's thread then calls `enqueue(READY)`.

The end state is the same as in C.

## Developer intent

- **#700 contract:** "a wrapper's emissions reach the SDK slot in the order the wrapper issued them". The triage said the breaker "decides these in a definite order". PR #709 ordered the `enqueue` calls, but its only cross-source test runs the events one after another.
- **#645, fixed by PR #684:** the maintainers rated "the SDK can be told READY … while every evaluation is rejected, for up to resetTimeout" as a medium defect. They named the root cause as handling the event and re-emitting it "as two independent steps". The fix checks `isClosed`, but the check and the enqueue are still two steps.
- **`docs/extras.md:177-179`:** a provider READY "is passed on only once the circuit is closed".
- **`CircuitBreakerProvider.scala:302-305`:** accepts a different race, an extra evaluation getting through ("at most one extra call leaking through"). That is not about which event the SDK applies last.
- **`CircuitBreakerProvider.scala:446-448`:** the background status poll clears only trips it caused itself, on purpose, so the poll cannot repair this state either.
- **Prior reports:** I searched the tracker, recent PRs (#1105–#1133) and the git log at `ed72250`. #601, #645, #666, #700, #939 and #1084 are related, and none covers this split. The already-filed #1096–#1102 and #1106–#1111 are about registry and shutdown.

## Reproduction result

This is Level 0: public constructors, FeatureFlags' factory, and the SDK's own emit. There was no extra load, no fault injection and no source patch. D uses the breaker's clock hook (`Ticker`) only to make `resetTimeout` pass on cue.

I ran `bash repro/test_bugCR-gap-3_delegate_emission_order.sh` with JDK 21.0.5 on checkout `ed72250`. Verbatim output of the final run (`repro/CR-gap-3_run3.log`):

```
CRGAP3 A  back to back (library): 64/400 rounds ended slot ERROR, 64/400 status Error, 0 undelivered
CRGAP3 A  awaited (library):      0/400 rounds ended slot ERROR, 0/400 status Error, 0 undelivered
CRGAP3 B  back to back (SDK only): 92/400 rounds ended slot ERROR
CRGAP3 C  L0, default config, 4 workers x 4000: 16000 rounds in 31884 ms
CRGAP3       12  INCONSISTENT breaker Closed, slot ERROR
CRGAP3        7  INCONSISTENT breaker Open,   slot READY  (status Ready, every evaluation rejected)
CRGAP3    13693  consistent   breaker Closed, slot READY
CRGAP3     2288  consistent   breaker Open,   slot ERROR
CRGAP3   first (Open, READY) end state: round 21, settled status Ready, breaker Open(2078232435420583,External,false)
CRGAP3       at once: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 24ms due to delegate reported unhealthy state, resets after 30000ms; then slot=READY providerStatus=Ready breaker=Open(2078232435420583,External,false)
CRGAP3       2 s later, no event in between: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 2051ms due to delegate reported unhealthy state, resets after 30000ms; then slot=READY providerStatus=Ready breaker=Open(2078232435420583,External,false)
CRGAP3       after 29 s more (31 s since the trip): providerStatus=Ready, booleanDetails(flag) resolved: FlagResolution(true,None,Static,FlagMetadata(Map()),flag,None,None); then slot=READY providerStatus=Ready breaker=Closed
CRGAP3 C-inf  L0, resetTimeout = Infinity, 4 workers x 4000: 16000 rounds in 32423 ms
CRGAP3       14  INCONSISTENT breaker Closed, slot ERROR
CRGAP3        4  INCONSISTENT breaker Open,   slot READY  (status Ready, every evaluation rejected)
CRGAP3    13845  consistent   breaker Closed, slot READY
CRGAP3     2137  consistent   breaker Open,   slot ERROR
CRGAP3   first (Open, READY) end state: round 3092, settled status Ready, breaker Open(2078265506948541,External,false)
CRGAP3       at once: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 0ms due to delegate reported unhealthy state, resets after 9223372036854ms; then slot=READY providerStatus=Ready breaker=Open(2078265506948541,External,false)
CRGAP3       2 s later, no event in between: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 2012ms due to delegate reported unhealthy state, resets after 9223372036854ms; then slot=READY providerStatus=Ready breaker=Open(2078265506948541,External,false)
CRGAP3       after 29 s more (31 s since the trip): providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 31021ms due to delegate reported unhealthy state, resets after 9223372036854ms; then slot=READY providerStatus=Ready breaker=Open(2078265506948541,External,false)
CRGAP3 D  L0, awaiting delegate vs probe READY, 4 workers x 5000: 20000 rounds in 4719 ms
CRGAP3        7  INCONSISTENT breaker Open,   slot READY  (status Ready, every evaluation rejected)
CRGAP3      737  consistent   breaker Closed, slot READY
CRGAP3    19256  consistent   breaker Open,   slot ERROR
CRGAP3   first (Open, READY) end state: round 136, settled status Ready, breaker Open(4216000000000,External,false)
CRGAP3       at once: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 0ms due to delegate reported unhealthy state, resets after 30000ms; then slot=READY providerStatus=Ready breaker=Open(4216000000000,External,false)
CRGAP3       2 s later, no event in between: providerStatus=Ready, booleanDetails(flag) failed: Provider error: Circuit breaker rejected: open for 0ms due to delegate reported unhealthy state, resets after 30000ms; then slot=READY providerStatus=Ready breaker=Open(4216000000000,External,false)
CRGAP3       after moving the breaker's clock past resetTimeout (30 s default): providerStatus=Ready, booleanDetails(flag) resolved: FlagResolution(true,None,Static,FlagMetadata(Map()),flag,None,None); then slot=READY providerStatus=Ready breaker=Closed
6 tests passed. 0 tests failed. 0 tests ignored.
```

D's breaker runs on the hand-moved clock, so "open for 0ms" in its "2 s later" line is expected.

- **A and B** show the finding's own claim. B runs with no library code at all.
- **C, C-inf and D** show the new defect. In the `INCONSISTENT breaker Open, slot READY` rounds, and in the "at once" and "2 s later" lines, the status is Ready, the slot is READY and the breaker is `Open(External)`, while every evaluation is rejected.
- **How the end state proves the ordering:** in these runs only a delegate ERROR's `trip()` produces `Open(External)`, and the slot only ends READY if that READY was queued after the ERROR. So the trip happened after the READY was decided, but its event reached the SDK first.
- **Expected:** the breaker and slot agree, either (Closed, READY) or (Open, ERROR). Over 99.9% of rounds end that way.

Open-breaker / READY-slot rounds per run (run 1 used an earlier revision of the spec):

| Run | C | C-inf | D | A (claim) | B (SDK only) |
|---|---|---|---|---|---|
| 1 | 9/10000 | — | 2/10000 | 55/400 | 41/400 |
| 2 | 5/16000 | 8/16000 | 6/20000 | 130/400 | 54/400 |
| 3 | 7/16000 | 4/16000 | 7/20000 | 64/400 | 92/400 |

**Checklist before REPRODUCED:**
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0 alone. C and C-inf use public APIs only, and D adds only the breaker's `Ticker` hook.
2. **Real-API sequence for Level 2/3?** Not applicable; neither was used.
3. **Which real consumer sees the wrong outcome?**
   - `FeatureFlags.providerStatus` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:464`) follows the slot through `EventBridge.applySdkSignal` (`core/src/main/scala/zio/openfeature/internal/EventBridge.scala:88-101`) and reads Ready.
   - At the same time every evaluation fails at `CircuitBreakerProvider.scala:326` in `protect`.
   - Readiness checks based on the status pass.
4. **Permanent, or fixed or hidden later?** It is not hidden. It persists with no further event and is still wrong 2 s later.
   - With the default config it heals only after `resetTimeout`, when a probe succeeds; I saw it healed at 31 s.
   - With `resetTimeout = Infinity` it was still wrong at 31 s; only the delegate's next READY repairs it.
   - The status poll cannot repair it (`:446-459`).

## Recommendation

- **The finding's own claim:** no change. It is documented SDK behaviour.
- **The breaker:** make each decision and its `enqueue` happen as one step relative to the other decisions. Two options:
  - **A wrapper-private lock** held across the breaker transition plus `lane.enqueue` in `onDelegateEvent`, and across `recordSuccess`/`recordFailure` plus `emitReady`/`emitStale` when a transition occurs. This cannot deadlock, because `OrderedEmitter.enqueue` never blocks and the lane thread never takes that lock.
  - **Or stamp each event with the breaker epoch** its decision produced, and have the lane drop events older than the last one emitted. This keeps a lock off the evaluation path.

  Either way, fix the comment at `:187-188` and add a regression spec in `WrapperEmissionOrderSpec` modelled on C and D: every round must end with the breaker and slot agreeing.

`issue.json` passes `specular findings … validate` (`valid: true`). Each boundary line appears exactly once in the source root at `ed72250`. The reproduction script removes its copied spec afterwards; the worktree has only the untracked harness files that were already there.

Files are in `.specular-output/`:
- confirmation/CR-gap-3/verdict.md
- confirmation/CR-gap-3/issue.json
- confirmation/CR-gap-3/investigation.md
- repro/test_bugCR-gap-3_delegate_emission_order.scala
- repro/test_bugCR-gap-3_delegate_emission_order.sh
- repro/CR-gap-3_run1.log
- repro/CR-gap-3_run2.log
- repro/CR-gap-3_run3.log
