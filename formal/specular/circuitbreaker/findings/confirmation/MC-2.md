# MC-2

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:209

## Description

`onDelegateEvent` decides what to do with the wrapped provider's `PROVIDER_READY` in two separate reads: `breaker.reset(); breaker.isClosed`. The state poll (`:462-473`) does not take `emissionLock`. A poll that read `ERROR` before the provider recovered can therefore trip the circuit between those two reads.

`isClosed` is then false and the READY is held, waiting for a probe to announce the recovery. No probe comes, because the circuit is `Open(Polled)` and the next poll closes it without emitting anything.

The circuit is closed and evaluations succeed, but the instance keeps reporting `Error`. It is rare, but it lasts, so Medium fits.

## Trigger scenario

1. The provider goes down and sends `ERROR`; the status becomes `Error`.
2. An evaluation polls `getState()` and reads `ERROR`.
3. The provider recovers and sends `READY`; `reset()` closes the circuit.
4. The late poll calls `trip(Polled)` and opens it again.
5. `isClosed` is false, so the READY is not forwarded.
6. The next poll reads `READY` and closes the circuit silently.

Only providers that report bad health through `getState()` and send READY on recovery are affected.

## Developer intent

- **`docs/extras.md:23-24`:** the breaker "decides each of its events and sends it in one step, so under concurrent calls and delegate events the status still follows the circuit."
- **`docs/extras.md:185-187`:** "while failures keep it open the event is held, and the probe that closes it emits the `READY`." Here no failure keeps it open.
- **#1142 (commit 0232ac1):** left polls outside the lock because they emit nothing. That is the assumption that breaks here.
- **#1139:** a READY that left an instance in `Error` was fixed as a bug.

I searched issues, recent PRs (up to #1219) and git history and found no report of this mechanism. The nearest is #1142: it mentions the same end state, but its cause was the order in which events were queued.

## Reproduction result

Command: `repro/test_bugMC-2_lost_ready.sh`. The full output is in `repro/test_bugMC-2_lost_ready.log`.

**Level 0.** Public API only, in the counterexample's order. Settings: six callers through `FeatureFlags.boolean`, the documented `stateCheckInterval = Duration.Zero`, and a `getState()` that takes 50 µs.

```
[  4.385 s] outage 5910: the provider sent READY 250 ms ago and the status is Error
[  5.395 s]    1 s later: backend READY, installed provider's getState READY, evaluations true=39 failed=0, providerStatus Error, onProviderReady runs 0
[ 35.393 s]   31 s later: backend READY, installed provider's getState READY, evaluations true=1207 failed=0, providerStatus Error, onProviderReady runs 0
[ 39.392 s]   35 s later: backend READY, installed provider's getState READY, evaluations true=1383 failed=0, providerStatus Error, onProviderReady runs 0
[ 44.410 s]   /ready probe, awaitReady(5.seconds).map(_.canEvaluate): false after 5.0 s; an evaluation now: Right(true)
[ 44.411 s]   after one more outage: providerStatus Ready
```

The expected result is `Ready`, one `onProviderReady` call and a true probe.

| Run | Outages | READY lost |
|---|---|---|
| Same conditions, 20 s | 141,493 | 8 |
| Event sent before `getState()` changes, 12 s | 41,377 | 18 |
| Control: no breaker | 117,491 | 0 |
| `getState()` answers at once | 123,406 | 0 |
| Same conditions, with the fix below | 168,104 | 0 |
| Event sent first, with the fix below | 73,292 | 0 |

**Level 1.** Default settings and unmodified classes. A debugger stops the event thread once, between the two reads. The last field of the circuit state is the epoch; 2 and 3 match counterexample states 18 and 20.

```
[  1.229 s] caller-1 evaluates; its poll has read ERROR, and the answer is on its way
[  1.229 s] the provider is back: getState says READY, and it has sent READY
            debugger: openfeature-event-emitter-thread-1 entered isClosed from zio.openfeature.extras.CircuitBreakerProvider:209; the circuit is CircuitBreakerState(Closed,0,2)
            debugger: openfeature-event-emitter-thread-1 goes on into isClosed; the circuit is CircuitBreakerState(Open(3584358795194833,Polled,false),0,3)
[ 36.258 s]   35 s later: backend READY, installed provider's getState READY, evaluations true=1315 failed=41, providerStatus Error, onProviderReady runs 0
[ 41.279 s]   /ready probe, awaitReady(5.seconds).map(_.canEvaluate): false after 5.0 s; an evaluation now: Right(true)
```

- **Control:** the same steps without the stop end in `Ready`, with the probe true.
- **Multi-provider:** with the breaker as a member of a multi-provider, the whole chain stays `ERROR`.
- **Lincheck:** the project's own model checker reduces the bug to `trip(Polled)` landing between the two reads.

**Limits**
- The library's own providers answer `getState()` at once. For them, and for the default 1 s poll interval, I saw the loss only in the debugger run.
- None of 36 fresh processes lost the READY on their first recovery.
- I did not run the `STALE` variant.
- The scenarios use the real clock, because the `Ticker` overload is private to `extras`.

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0 did.
2. **Was state injected or source patched?** No, neither was used.
3. **Which real consumer sees a wrong outcome?**
   - `awaitReady` (`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:722`), as used by the documented `/ready` probe (`examples/docs/src/main/scala-3/snippets/Lifecycle.scala:11-12`), returns false for a healthy provider.
   - `providerStatus` (`:312`) says `Error`.
   - `onProviderReady` handlers never run.
4. **Is it permanent or masked?** Nothing masks it. It outlasted `resetTimeout` (30 s) under constant polling and evaluation. The provider's next outage and recovery cleared it. From the code, failures that open the breaker and a probe that closes it would too.

## Recommendation

Make the decision in one step: have `resetIf` return whether it left the circuit closed, and forward the READY on that answer. `confirmation/MC-2/fix-candidate.patch` does this and keeps the public `reset(): Unit`. I tested it on a copy; it is not applied to the worktree.

With the patch, 144 existing breaker tests pass. `CircuitBreakerReplaySpec` was skipped because it needs generated model behaviours.

Two regression tests:
- **`BreakerReadyUnderPollsSpec`:** already in the worktree's `extras` tests, untracked. It fails now within about 2 s and takes 20 s once fixed.
- **`CircuitBreakerLincheckTest`:** add the new method as an operation, which gives a deterministic check.

Having polls take the lock and emit would also work, but it reverses the choice made in #1142 and is not needed for this bug.
