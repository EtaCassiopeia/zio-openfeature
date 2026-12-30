# MC-7

- **Source**: MC
- **Novelty**: KNOWN (cite: https://github.com/EtaCassiopeia/zio-openfeature/issues/1215; fix-status: unfixed)
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:257
- **Severity**: Medium. The loss is permanent, but it only happens at teardown or when a provider is replaced.
- **Reproduction test**: `repro/test_bugMC-7_second_shutdown.sh`, with its `.scala` spec and `.log`

## Description
`CircuitBreakerProvider.shutdown()` runs only for the caller that wins `shutdownRan.compareAndSet(false, true)`; any other caller returns at once. The flag records that a shutdown has started, and nothing records that it has ended.

Two callers can overlap: the SDK, and the finalizer of `CircuitBreakerProvider.scoped`. The finalizer (`WrapperRelease.scala:9-16`) takes the early return for a finished shutdown. The scope then closes what the wrapped provider still uses, or the process exits.

#1215 is titled for `CachingProvider`, but its body and the maintainer's comment name this guard at line 257. On upstream `main` (474dfbce) the affected files are the same as here, and no PR refers to the issue.

## Trigger scenario
1. The wrapped provider buffers events and sends them from its own `shutdown()`, through an HTTP client owned by the application's scope.
2. The wrapper comes from `scoped` and is registered with `FeatureFlags`, the documented wiring (`examples/docs/src/main/scala-3/snippets/Extras.scala:59-67`).
3. The scope closes, or `setProvider` replaces the provider. The SDK calls `shutdown()` on its own thread (counterexample state 2).
4. The wrapper's finalizer makes the second call, which returns at once (state 3).
5. The scope closes the client, and the remaining sends fail.

At scope close and process exit, this needs a provider that takes longer than the SDK's 3 s wait and carries on after its interrupt. Replacing a provider needs neither.

## Developer intent
- **Documented promise:** `docs/extras.md:32-33` says closing the scope "shuts down the wrapper and the wrapped provider (within 10 seconds)", and that registering it with `FeatureFlags` too "is safe". The ScalaDoc of `scoped` says the same.
- **Purpose of the flag:** the comment at `:253-255` says the delegate must see only the first call. It doesn't say an overlapping call may return early, and no test asserts that.
- **Same rule elsewhere:** `LongAwareMultiProvider.scala:219-223` says a caller "must not close them under a member still shutting down". #1130, the same consequence on another path, was accepted and fixed.

## Reproduction result
**PASS (bug triggered).** The library code was unmodified, and the script exited 0, meaning the bug is present. Excerpt from the log:

```
# 2026-12-28T15:03:15Z  85046bc2188b10d48690d5d7a7eb1c93340d9a11
# changes to main code and the build: none
OBSERVED right scope-only: 8 of 8 batches received, 0 lost; the scope's shutdown() returned at 6257 ms, the client closed from 6257 ms, the delegate was down at 6250 ms
[scope-close]    19 ms  openfeature-provider-thread-2  delegate: shutdown() begins, 8 batches of events to send
[scope-close]  2480 ms  openfeature-provider-thread-2  delegate: batch 4 sent
[scope-close]  3027 ms  ZScheduler-Worker-0            scope: FeatureFlags is released; next is the wrapper's finalizer
[scope-close]  3028 ms  ZScheduler-Worker-6            scope: the wrapper's finalizer has returned
[scope-close]  3028 ms  ZScheduler-Worker-6            application: closes the HTTP client
[scope-close]  3084 ms  openfeature-provider-thread-2  delegate: batch 5 sent
[scope-close]  3085 ms  openfeature-provider-thread-2  delegate: batch 6 LOST: java.io.IOException: closed
OBSERVED WRONG scope-close: 5 of 8 batches received, 3 lost (batch 6: java.io.IOException: closed); the scope's shutdown() returned at 3028 ms, the client closed from 3028 ms, the delegate was down at 3085 ms
OBSERVED WRONG hot-swap: 9 of 10 rounds lost events, batches lost per round: 7 7 7 7 0 7 7 7 7 7; the SDK's call came first in 9 rounds
OBSERVED right process-scope-only: exit code 0, 8 of 8 batches received
OBSERVED WRONG process-exit: exit code 0, 5 of 8 batches received
OBSERVED right events-one-call: 0 events handled after shutdown() had returned, 20000 before; by then the delegate's shutdown() had begun
OBSERVED WRONG late-events: 11995 events handled after shutdown() had returned, 8005 before; by then the delegate's shutdown() had not begun
3 tests passed. 4 tests failed. 0 tests ignored.
```

To check the cause, I made the second call wait for the first in a separate clone (`fix-control.patch`). All 7 tests then passed:

| Case | Only the scope calls | Both call | Both call, second one waits |
|:--|:--|:--|:--|
| Scope close | 8 of 8 batches arrive | 5 of 8 | 8 of 8 |
| Provider replaced | no separate control | 9 of 10 rounds lose 7 of 8 batches | none lost |
| Process exit | 8 of 8 | 5 of 8 | 8 of 8 |
| Events after `shutdown()` returned | 0 | 11,995 of 20,000 | 0 |

**Limits**
- The wrapped provider and the slow HTTP endpoint are test code: 600 ms per request, or 100 ms in the replacement case. I did not run a provider that stops on the SDK's interrupt.
- The late-events case registers the wrapper directly with the SDK and runs `api.shutdown()` on another thread.
- At scope close and process exit, the SDK's code logs that its "Task executor did not terminate" in time. That names no provider and no loss, and the wrapper's finalizer logs nothing.

## Recommendation
- **Fix:** follow the plan in #1215. A second call waits, even through interrupts, until the first has ended. A call from inside the wrapped provider's own `shutdown()` returns at once. Both wrappers share one helper.
- **Don't ship `fix-control.patch`:** a provider whose `shutdown()` calls the wrapper's would wait for itself forever.
- **Add two cases to #1215:** it says the bug matters only when the provider uses something a scope closes, but process exit loses data without that. It also doesn't mention the late events. I posted nothing.

## Checklist
1. **Level 0 or 1 alone? Yes.** Scope close, provider replacement and process exit are Level 0. Late events is Level 1: the test waits until the first call has begun.
2. **Injected state or source patch?** Not applicable; neither was used.
3. **Real consumer:** `WrapperRelease.release` (`WrapperRelease.scala:9-16`), called from `CircuitBreakerProvider.scala:530-532`. It treats the early return as finished, so the application's scope closes the client or the process exits.
4. **Permanent or masked? Permanent.** Lost batches are never resent. Closing the client only lets the request in flight finish.
