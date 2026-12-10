# MC-8

Status: REPRODUCED
Run: zof-lane-1

I reproduced MC-8: the breaker can report Ready while its circuit is open and every evaluation is rejected. The final run passed all 6 tests (30 of 30 rounds hit, plus the mirror case). The notes, test, runner, log and `issue.json` are written, and `issue.json` passes `specular findings validate`.

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:203

## Description

`CircuitBreakerProvider` decides what to emit and then puts it on its lane in a second, separate step. Nothing ties the two steps together across threads.

- **Delegate events.** `onDelegateEvent` decides at `:203` (`breaker.reset(); breaker.isClosed`) and enqueues at `:213` (`if (forward) lane.enqueue(event, details)`). This runs on the delegate's emitter thread.
- **Evaluation outcomes.** The breaker changes state in `recordFailure`/`recordSuccess` (`:359-361`, `:378`), then enqueues through `emitStale`/`emitReady` (`:379`, `:464-468`). This runs on the evaluation thread.
- **The lane.** `OrderedEmitter.enqueue` (`core/src/main/scala/zio/openfeature/internal/OrderedEmitter.scala:45-49`) keeps the order in which `enqueue` was called. Its `executor()` is `synchronized` (`:72-81`) and `ex.execute` comes after it. It does not know the order of the decisions.

A delegate READY can be decided while the circuit is `Closed`, then enqueued after the STALE of a failure that opened the circuit in the meantime. The SDK's state slot keeps the last emission it applied, so it ends READY.
- `FeatureFlags.providerStatus` follows that slot (`EventBridge.applySdkSignal`, `EventBridge.scala:88-108`) and reports Ready.
- Meanwhile the breaker is `Open(Failures)` and rejects every call.
- In decision order (READY, then STALE) the status would end Stale. That is what the `BreakerAgrees` invariant expects.

The mirror case also happens:
1. A delegate ERROR is decided while the circuit is `Open(Failures)`. `trip()` does nothing there and the ERROR is forwarded.
2. A half-open probe then succeeds and enqueues its READY ahead of the ERROR.
3. The slot ends ERROR with the circuit `Closed`, while evaluations succeed.

## Trigger scenario

Everything below is normal public-API use:

1. The breaker is installed with `FeatureFlags.fromProvider(CircuitBreakerProvider(delegate, config))`. The delegate is an `EventProvider` that emits `PROVIDER_READY` when it reconnects, as remote providers do. #645's triage cites the Optimizely watchdog as an example.
2. The delegate's connection drops while a flag evaluation is in flight on it.
3. The delegate reconnects and emits `PROVIDER_READY`. The handler resets the breaker (nothing to reset while closed) and reads `isClosed = true`, so it decides to forward. That is `:203`.
4. Before the handler reaches `lane.enqueue` (`:213`), the in-flight call fails with "connection reset". This failure reaches `failureThreshold`, so `recordFailure` opens the circuit and `emitStale` enqueues STALE (`:378-379` → `:468`).
5. The handler's READY is enqueued after it. The lane now holds STALE, then READY.
6. The SDK slot ends READY, and `providerStatus` and `awaitReady` return Ready. Every call returns "Circuit breaker rejected: open for …ms due to consecutive failures".
7. This lasts until the first call after `resetTimeout` (30 s by default). With `resetTimeout = Duration.Infinity` it never ends.

The race window is the few instructions between `:203` and `:213`. It needs a preemption there, or contention on the lane's monitor. The counterexample's steps 3–6 are exactly this sequence: READY decided, circuit opened and STALE decided, STALE enqueued, READY enqueued.

## Developer intent

- `CircuitBreakerProvider.scala:187-188`: "Every emission of this wrapper, forwarded or its own, goes through one lane, so the SDK applies them in the order they were decided here."
- `:201-202`: "A READY the breaker cannot honour (failures keep the circuit open) is held: the probe that closes the circuit emits the READY subscribers get."
- `docs/extras.md:22-25`: events "reach the provider status in the order the wrapper sent them".
- `docs/extras.md:177-180`: "A `PROVIDER_READY` from the provider is passed on only once the circuit is closed: while failures keep it open the event is held".
- `EventBridge.scala:80-81`: two emissions "write the slot in either order unless the provider awaits each one (the extras wrappers do), and the status follows the slot."
- **#645** (closed, fixed by PR #684) had the same consequence by another path.
  - Its triage: "CONFIRMED — severity medium: … the SDK can be told READY by a forwarded delegate event while every evaluation is rejected, for up to resetTimeout; a providerStatus-based readiness gate passes when it should not."
  - Its root cause: "feeds the event into the breaker and re-emits it as two independent steps."
  - The fix added the `isClosed` check when the READY is decided. That check does not cover a circuit that opens between the check and the enqueue.
- **#700** (the lane, PR #709) stated the contract: "a wrapper's emissions reach the SDK slot in the order the wrapper issued them."
  - Its only exclusion is two emissions the delegate itself sends back to back without waiting, which this case is not.
  - The design it rejected was a monitor around `emit(...).await()`, not a lock around decide-then-enqueue.
- **Known-status search.**
  - I searched all issues and PRs by title and full text, and re-checked today: nothing newer than #1130 (issues) and #1133 (PRs).
  - The persistent-findings lookup returned no record.
  - Neither `formal/lane/README.md`'s "What is outside the model" nor `OrderedEmitter`'s stated exception covers this race.
  - Result: NEW. It is related to #645, which is fixed and has a different mechanism.

## Reproduction result

Command, from `.specular-output`: `bash repro/test_bugMC-8_breaker_ready_after_stale.sh`. Environment: JDK 21.0.5, source `ed72250`. The script copies the spec into the worktree's extras tests, runs it, and removes it. No main code was changed.

- **Level 0 (black box).** 4000 rounds released the delegate's READY and the failing call together, sweeping the offset by ±100 µs. None hit.
- **Level 1 (timing control only).** A test thread holds the breaker lane's monitor, so both `enqueue` calls wait at `OrderedEmitter.scala:72`. It then releases the monitor.
  - The stacks show the READY waiting with the circuit `Closed` (`onDelegateEvent:213`) and the STALE waiting with it `Open` (`emitStale:468` ← `executeWithTimeout:379`).
  - The lane is reached by reflection. No state is injected.
- **Expected vs actual.** Expected: slot STALE and status Stale. Actual: READY and Ready.

```
[L0] OpenJDK 64-Bit Server VM 21.0.5, 10 cpus: 4000 rounds, READY forwarded in 3960, slot READY with the circuit open in 0
  + L0 black box: a delegate READY and an evaluation failure that opens the circuit, released together
[L1] 30 rounds: slot READY with the circuit open in 30, slot STALE in 0
[L1] READY handler at the lane, circuit then Closed:
[L1]     OrderedEmitter.executor(OrderedEmitter.scala:72)
[L1]     OrderedEmitter.enqueue(OrderedEmitter.scala:46)
[L1]     OrderedEmitter.enqueue(OrderedEmitter.scala:42)
[L1]     CircuitBreakerProvider.onDelegateEvent(CircuitBreakerProvider.scala:213)
[L1]     CircuitBreakerProvider.$init$$$anonfun$1(CircuitBreakerProvider.scala:193)
[L1] evaluation's STALE at the lane, circuit then Open(2061222164997250,Failures,false):
[L1]     OrderedEmitter.executor(OrderedEmitter.scala:72)
[L1]     OrderedEmitter.enqueue(OrderedEmitter.scala:46)
[L1]     OrderedEmitter.enqueue(OrderedEmitter.scala:42)
[L1]     CircuitBreakerProvider.emitStale(CircuitBreakerProvider.scala:468)
[L1]     CircuitBreakerProvider.executeWithTimeout(CircuitBreakerProvider.scala:379)
[L1] the in-flight call: value=false reason=ERROR errorCode=GENERAL errorMessage=Circuit breaker: delegate failed: connection reset by the backend
[L1] after the lane drained: SDK slot READY, circuit Open(2061222164997250,Failures,false), backend up true
[L1] next evaluation: value=false reason=ERROR errorCode=GENERAL errorMessage=Circuit breaker rejected: open for 33ms due to consecutive failures, resets after 30000ms
  + L1 SDK slot: READY decided with the circuit closed is applied after the STALE of the failure that opened it
[L1-FF] in flight: delegate calls 1, circuit Closed
[L1-FF] round 1: status before Ready
[L1-FF] READY decided with circuit Closed; STALE decided with Open(2061223287901625,Failures,false)
[L1-FF] events seen by the instance: Ready, Stale(Circuit breaker opened), ConfigurationChanged, ConfigurationChanged
[L1-FF] providerStatus Ready; awaitReady(1s) Ready; circuit Open(2061223287901625,Failures,false)
[L1-FF] ff.boolean("flag", false): Left(ProviderError: Provider error: Circuit breaker rejected: open for 39ms due to consecutive failures, resets after 30000ms)
[L1-FF] 3 s later: providerStatus Ready; circuit Open(2061223287901625,Failures,false)
[L1-FF] 3 s later ff.boolean: Left(ProviderError: Provider error: Circuit breaker rejected: open for 3056ms due to consecutive failures, resets after 30000ms)
[L1-FF] after that call: providerStatus Ready; circuit Open(2061223287901625,Failures,false)
  + L1 FeatureFlags: providerStatus and awaitReady say Ready while every evaluation is rejected (resetTimeout 30 s)
[L1-FF] in flight: delegate calls 1, circuit Closed
[L1-FF-2s] round 1: providerStatus Ready, circuit Open(2061226404746250,Failures,false), ff.boolean Left(ProviderError: Provider error: Circuit breaker rejected: open for 35ms due to consecutive failures, resets after 2000ms)
[L1-FF-2s] 2.5 s later, before any call: providerStatus Ready, circuit Open(2061226404746250,Failures,false)
[L1-FF-2s] the next call (the half-open probe): ff.boolean Right(false)
[L1-FF-2s] after it: providerStatus Ready, circuit Closed
[L1-FF-2s] events: Ready, Stale(Circuit breaker opened), ConfigurationChanged, Ready, Ready, ConfigurationChanged
  + L1 FeatureFlags, resetTimeout 2 s: what ends the mismatch is the first call after resetTimeout (the probe)
[L1-FF] in flight: delegate calls 1, circuit Closed
[L1-FF-inf] round 1: providerStatus Ready, circuit Open(2061228988808708,Failures,false), ff.boolean Left(ProviderError: Provider error: Circuit breaker rejected: open for 36ms due to consecutive failures, resets after 9223372036854ms)
[L1-FF-inf] 3 s later: providerStatus Ready, circuit Open(2061228988808708,Failures,false), ff.boolean Left(ProviderError: Provider error: Circuit breaker rejected: open for 3048ms due to consecutive failures, resets after 9223372036854ms)
[L1-FF-inf] after that call: providerStatus Ready, circuit Open(2061228988808708,Failures,false)
[L1-FF-inf] events: Stale(Circuit breaker opened), Ready, ConfigurationChanged, ConfigurationChanged
  + L1 FeatureFlags, resetTimeout Duration.Infinity: the mismatch has no end of its own
[L1-mirror] 1 rounds: slot ERROR with the circuit closed in 1
[L1-mirror] delegate ERROR at the lane, circuit then Open(2061232067393500,Failures,false):
[L1-mirror]     CircuitBreakerProvider.onDelegateEvent(CircuitBreakerProvider.scala:213)
[L1-mirror] probe's READY at the lane, circuit then Closed:
[L1-mirror]     CircuitBreakerProvider.emitReady(CircuitBreakerProvider.scala:465)
[L1-mirror]     CircuitBreakerProvider.executeWithTimeout(CircuitBreakerProvider.scala:359)
[L1-mirror] after the lane drained: SDK slot ERROR, circuit Closed
[L1-mirror] next evaluation: value=false reason=STATIC errorCode=null errorMessage=null
  + L1 mirror: the probe's READY and a delegate ERROR decided before it leave the slot ERROR, circuit closed
6 tests passed. 0 tests failed. 0 tests ignored.
[success] Total time: 58 s, completed Dec 10, 2026, 2:10:57 a.m.
exit status: 0
```

The mirror excerpt leaves out the `OrderedEmitter` frames; the full output is in `repro/MC-8.run.log`.

Caveats:
- **Event stream order.** The order of Ready and Stale on the event stream changes between rounds, because the SDK runs handlers on a pool. Nothing here relies on that order; the status follows the slot.
- **Real-time waits.** The 2.5–3 s waits are only for watching the status over real time. The race itself is ordered by holding the monitor.
- **Constructor choice.** Inside the ZIO Test runtime, `CircuitBreakerProvider.scoped` left the in-flight call stuck in `Runtime.unsafe.run` (`:353`) after the delegate threw. I did not investigate this, so the FeatureFlags tests use `CircuitBreakerProvider(delegate, config)` instead.
- **Mirror case.** It was checked only at the SDK slot, in one round.

## Recommendation

1. **Make each decision and its enqueue one step per wrapper.** Use a private lock in `CircuitBreakerProvider` held across:
   - in `onDelegateEvent`: the breaker step (`reset(); isClosed`, `trip()`, or the stale-policy transition) and `lane.enqueue`;
   - in `executeWithTimeout`: every `recordSuccess`/`recordFailure` that can emit, together with its `emitReady`/`emitStale` (`:359`, `:361`, `:378-379`).

   The lock must cover the breaker's state change as well as the enqueue. Otherwise the mirror case stays open: a probe's `recordSuccess` decided before a delegate ERROR could still be enqueued after it. `enqueue` never blocks, so the lock never waits on the SDK's API lock. It is not the monitor around `emit(...).await()` that #700 rejected. The cost is one short lock on each evaluation outcome.
2. **Lock-free alternative.** Stamp each decision with a breaker state version that every state change increments, and have the lane drop any emission older than the last one it sent. This is more code but keeps evaluations lock-free.
3. **Regression test.** Add the lane-hold sequence from `repro/test_bugMC-8_breaker_ready_after_stale.scala` to `WrapperEmissionOrderSpec`, covering both directions:
   - READY decided while closed, plus a failure that opens the circuit, must end STALE;
   - delegate ERROR decided while open, plus a successful probe, must end READY.

   With option 1 this test is deterministic.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 1. The only help was timing: holding and releasing the lane's monitor, with no state injected and no source patched. Level 0 did not hit in 4000 rounds.
2. **Level 2/3 sequence:** not applicable. The trigger is a delegate's `emit(PROVIDER_READY)` plus an `ff.boolean` call that fails in the delegate. It matches counterexample steps 3–6.
3. **Consumer that sees the wrong outcome:**
   - `FeatureFlagsLive.providerStatus` (`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:292-293`) returns Ready.
   - `FeatureFlagsLive.awaitReady` (`FeatureFlagsLive.scala:670-688`) returns Ready.
   - The SDK's `Client.getProviderState()` returns READY.
   - All of this while `ff.boolean` fails with "Circuit breaker rejected".

   `awaitReady` treats Stale as evaluable too, so a `canEvaluate` gate behaves the same. What is wrong is the reported state: Ready instead of Stale. From the code, not run: `onProviderReady` fires when registered during this window and `onProviderStale` does not (`EventBridge.scala:397-434`).
4. **Permanent or resolved downstream?** The state lasts the whole open period, and nothing in the library corrects it: it was unchanged 3 s later.
   - With `resetTimeout` 2 s, only the first call after the timeout (the half-open probe) ended it. That is the breaker's normal recovery, not a safeguard hiding the defect. #645 confirmed this same consequence, bounded by `resetTimeout`, as a medium bug.
   - With `resetTimeout = Duration.Infinity`, a documented setting (`docs/extras.md:209`), it is permanent.

Files are in `.specular-output`:
- `repro/test_bugMC-8_breaker_ready_after_stale.scala`
- `repro/test_bugMC-8_breaker_ready_after_stale.sh`
- `repro/MC-8.run.log`
- `confirmation/MC-8/investigation.md`
- `confirmation/MC-8/issue.json`
