# MC-5

Status: REPRODUCED
Run: zof-optimizely-1

# MC-5: a second `shutdown()` blocks forever while evaluations go on

- **Status**: REPRODUCED
- **Source**: MC
- **Novelty**: NEW. I found no match in the project's issues, pull requests or module history, or in the `optimizely/java-sdk` tracker.
- **Severity**: Medium (the finding says High). The harm is limited to shutdown, and the documented quick start is not affected.
- **Location**: `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:265`

## Description

`shutdown()` closes the Optimizely client on every call. The client's close puts a stop signal into a queue of 1,000 events with an unbounded `put` (`BatchEventProcessor.java:104`). The queue's consumer ends at the first stop signal.

Evaluations are still answered until `NOT_READY` is stored at `:268`. Their impressions fill the queue while the first call waits, up to 3 s, for event requests still being sent. The next `shutdown()` then waits for room that never comes.

## Trigger scenario

1. An application passes `OptimizelyProvider.scoped(config)` as `acquire` to `FeatureFlags.fromAcquireAsync`, all defaults. It evaluates 500 flags a second, and event requests take 100 ms.
2. The layer closes, and the library calls `shutdown()`. The queue is full after 2 s.
3. That call returns, and the library closes `acquire`'s scope. Its finalizer, `releaseProvider`, calls `shutdown()` again, which never returns.

- **Also affected:** `scoped` under a `fromProvider` layer that owns the API.
- **Not affected:** the quick start's `make` under an owning layer, which makes only one call.
- **Load needed:** about 334 evaluations a second during the 3 s close, with an event endpoint too slow to keep up. At 100 ms latency, 250/s was fine and 350/s blocked. At 20 ms, 500/s was fine and 1,500/s blocked.

## Developer intent

- `CHANGELOG.md:611-613` says of a second call: "The library's own `.scoped` providers tolerate it."
- `OptimizelyProviderLifecycleSpec.scala:73` tests that "shutdown is idempotent", but with a client that has no event processor.
- `CachingProvider.scala:222-225` guards against this same double call. `OptimizelyFeatureProvider` has no such guard.

## Reproduction result

`repro/test_bugMC-5_second_shutdown_blocks.sh` exited 0 against unmodified classes, using loopback WireMock only. The module's test seams were used only to redirect addresses. From the log, with long lines cut:

```
== acquire-scoped: events answered after 100 ms, 500 evaluations/s also during the close, closeTimeout 3000 ms
   0.013 s     SDK BatchEventProcessor INFO [optimizely-event-processor] Received shutdown signal.
   2.015 s     SDK BatchEventProcessor WARN [zio-default-blocking-2] Payload not accepted by the queue. Current size: 1000
   3.014 s  <- shutdown() has returned on openfeature-provider-thread-2/multi-provider-shutdown-Optimizely
   3.014 s     SDK BatchEventProcessor INFO [zio-default-blocking-1] Start close
   3.022 s  -> shutdown() runs on zio-default-blocking-1
… level=WARN … message="Optimizely provider shutdown did not finish within 10000ms" …
  13.024 s  THE APPLICATION'S SCOPE HAS CLOSED, after 13.0 s
  13.035 s  the evaluations have stopped
  63.105 s  event queue: 1000 entries, room for 0; its consumer has ended: true; provider state NOT_READY
  63.106 s  zio-default-blocking-1 (WAITING, daemon=true) is still in shutdown() 60.1 s after it began:
                 at java.base@21.0.5/java.util.concurrent.ArrayBlockingQueue.put(ArrayBlockingQueue.java:370)
                 at app//com.optimizely.ab.event.BatchEventProcessor.close(BatchEventProcessor.java:104)
RESULT acquire-scoped: every shutdown() returns: VIOLATED; the scope closed after 13.0 s
…
MC-5 REPRODUCED: a second shutdown() never returned in 6 of 6 runs; the 5 controls are clean
```

| Run | Second `shutdown()` | Scope closed after |
|---|---|---|
| `acquire-scoped` | never returns | 13.0 s |
| `scope-order` (`scoped` under `fromProvider`) | never returns | 13.0 s |
| `scope-order-strict` (`closeTimeout` 2 s) | never returns | 12.1 s |
| `own-finalizer` (application finalizer with no time limit) | never returns | still open at 63.1 s |
| `overlap`, `trace-order` | never returns | no scope in these runs |
| Controls: one `shutdown()`, same traffic (2 runs) | not called | 3.0 s |
| Controls: no traffic during the close (3 runs) | returns | 3.0 s (2 runs; `overlap` has no scope) |

**Order of the calls (dedup note):** both orders block. The overlap from the trace does, and so does D-19's order, where the first call has already returned.

**Differences from the trace:** the model's queue holds 2 entries, the real one 1,000. In the trace an interrupt ends the consumer; in most runs it was the first stop signal. The end state is the same.

**Checklist**

1. **Did Level 0 or Level 1 alone trigger it?** Yes. Level 0 did in five of the six runs; `trace-order` is Level 1.
2. **Injected pre-condition:** none. There was no state injection and no source patch.
3. **Who observes it?** `OptimizelyProvider.releaseProvider` (`OptimizelyProvider.scala:387`). The application's scope takes 13 s to close instead of 3 s.
4. **Permanent or masked?** Permanent. Nothing drains the queue, and the thread was still blocked 60 s later, long after traffic stopped. The 10 s limit ends only the scope's wait, not the call.

## Recommendation

Close the client once per factory-built provider, and have later calls wait for the first to finish. Storing `NOT_READY` before the close would also stop the queue filling, but it refuses evaluations during the flush and leaves the double close in place.

Extend the idempotence test to a provider with events: hold the first close open, evaluate 1,001 times, then require the second `shutdown()` to return.

**The fix is untested.**

`issue.json` passes `specular findings validate`. The full evidence is in `confirmation/MC-5/investigation.md`.
