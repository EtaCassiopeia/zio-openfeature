# CR-D-18

Status: REPRODUCED
Run: zof-extras-1

## Description

`DeferredProvider.shutdown()` stores `State.Shutdown` before it calls the delegate's `shutdown()` (:114-115), and nothing records when that call ends. A second `shutdown()` reads `Shutdown`, takes `case _ => ()` (:118) and returns at once, even while the delegate is still shutting down.

A caller that then closes what the delegate uses, or exits, cuts the shutdown short. In the test, events the provider had not yet sent were lost for good. Flag evaluation is not affected.

## Trigger scenario

1. An application wraps a provider in `DeferredProvider` and registers it. The provider sends its buffered events when it is shut down. One scope holds the provider and its HTTP client, and its finalizers shut down the first and close the second.
2. `setProvider(next)` replaces the provider. The SDK calls `shutdown()` on its own thread, and the delegate starts sending.
3. The application closes the old scope. Its `shutdown()` call returns after 0.0 ms.
4. The next finalizer closes the client, and the remaining batches fail with `IOException: closed`.

The same happens when `api.shutdown()` stops waiting after 3 s and the application then calls `provider.shutdown()` to wait for the rest.

**The SDK calling twice on its own does no harm.** The finding names this case (`docs/providers.md:71-72`). The second call does return early, but `api.shutdown()` waits for both calls, for up to 3 s.

**No library code makes the second call.** It takes application code.

## Developer intent

- **At the site:** the comment at :116-117 says "NotStarted / Shutdown: nothing to release" and does not mention a shutdown still running. The ScalaDoc (:30-31) documents an early return only during construction.
- **Same pattern elsewhere:** #1191 (provider chain) was fixed by #1231. #1215 (`CachingProvider`, `CircuitBreakerProvider`) is open, labelled `bug` and `ready`. Its decision reads: "Does the second call wait? Yes, until the first call has ended". It lists the two triggers above as "both reproduced on main" and names "Application code calling `shutdown()`" as a caller.
- **Documented usage:** a domain layer does not shut its provider down by default. `docs/optimizely.md:52-54` then says to use `scoped`, which does it with the provider's scope. `DeferredProvider` has no `scoped`, so an application writes that finalizer itself.
- **Prior reports:** none for `DeferredProvider`. On 2026-12-29 I searched all open issues, the open PRs, the PRs merged since 2026-12-28, and the 46 issues and PRs that name the class. #1215 does not mention it.

## Reproduction result

Triggered at **Level 0**: public API only, unmodified code at `f5621196`, no timing help.

Command, run from `.specular-output`: `bash repro/test_bugCR-D-18_second_shutdown.sh`

Each test states the correct behaviour, so `[bug]` tests fail while the bug is present.

```
commit    f5621196ce3d0a6a8e4ec08432adf559a6006c52
changes   0 files (git status)
java      openjdk version "21.0.5" 2024-10-15 LTS
code      unmodified
[...]
[CR-D-18] rotation, DeferredProvider
[CR-D-18]   events delivered per round of 20: 5 5 5 5 5 5 5 5 5 5; the SDK's call came first in 10 of 10; the client was closed under the provider in 10
     400.8 ms  openfeature-provider-thread-2    vendor: shutdown() begins, 20 events to send
     404.9 ms  zio-default-blocking-1           app: setProvider(next) returned
     405.3 ms  zio-default-blocking-1           app: provider.shutdown() called
     407.0 ms  zio-default-blocking-1           app: provider.shutdown() returned after 0.0 ms
     407.2 ms  zio-default-blocking-1           app: closes the HTTP client
     510.8 ms  vendor-sender                    vendor: batch 1 sent
     511.0 ms  vendor-sender                    vendor: batch 2 LOST: java.io.IOException: closed
     511.0 ms  vendor-sender                    vendor: batch 3 LOST: java.io.IOException: closed
     511.0 ms  vendor-sender                    vendor: batch 4 LOST: java.io.IOException: closed
     511.1 ms  openfeature-provider-thread-2    vendor: shutdown() ended
[...]
[CR-D-18] rotation, control: the vendor's provider itself
[CR-D-18]   events delivered per round of 20: 20 20 20 20 20 20 20 20 20 20; the SDK's call came first in 10 of 10; the client was closed under the provider in 0
[...]
     451.7 ms  openfeature-provider-thread-2    vendor: shutdown() ended
     452.1 ms  zio-default-blocking-1           app: provider.shutdown() returned after 443.7 ms
     452.4 ms  zio-default-blocking-1           app: closes the HTTP client
[...]
[CR-D-18] process exit, DeferredProvider
[CR-D-18]   12 of 20 events delivered
[...]
    3439.0 ms  main                             app: api.shutdown() returned after 3009.0 ms
    3439.1 ms  main                             app: provider.shutdown() called
    3439.2 ms  main                             app: provider.shutdown() returned after 0.0 ms
    3439.2 ms  main                             app: main returns
[...]
== results
FAIL [bug] rotation: closing the replaced provider's scope waits until the provider is down
PASS [control] rotation without DeferredProvider
PASS [control] rotation, no swap: the application's call is the only one, and is needed
FAIL [bug] scope close: the provider's finalizer waits for a shutdown longer than the SDK's 3 s
PASS [control] scope close without DeferredProvider
FAIL [bug] process exit: an application that waits for shutdown() before it exits loses nothing
PASS [control] process exit without DeferredProvider
PASS [masked] sdk race: the SDK alone calls shutdown() twice, and api.shutdown() still waits for the provider
FAIL [variant] failed start: acquire's Scope closes once the provider is down
PASS [control] failed start without DeferredProvider
```

- **What shows the bug:** `provider.shutdown() returned after 0.0 ms` comes before `vendor: shutdown() ended`, and the `LOST` lines follow. Expected, as in the control: the call returns after the delegate has ended (443.7 ms) and all 20 events arrive.
- **Repeatability:** the rotation case failed in 30 of 30 rounds over three runs.
- **Cause:** with only `DeferredProvider` replaced by a copy that waits, all ten tests pass. The 74 existing tests in the five extras specs that use the class pass against that copy too.

**Limits of the test**
- The delegate is a stand-in, not a real vendor's provider. Its `synchronized` `shutdown()` sends the remaining events in batches. GO Feature Flag 2.3.0 also drains its buffer in a `synchronized` `shutdown()`.
- With LaunchDarkly 2.1.0, a second call should return early even without the wrapper (read in the bytecode, not run).

**Related case, one call only.** If the delegate fails to start and its teardown outlasts `initTimeout`, `fromAcquireAsync` closes `acquire`'s `Scope` too early (`FeatureFlagsFactories.scala:847`). That contradicts `docs/providers.md:261`. Here the library is the caller, and it takes the same branch (:118) because :78 also stores `Shutdown` before the teardown. The verdict does not rest on this case.

**Checklist**
1. **Level 0 or 1 alone?** Yes, Level 0 for all three `[bug]` tests. Level 1 (a latch) is used only in the SDK race test, which shows no harm.
2. **Injected state?** None.
3. **Which consumer sees the wrong outcome?** The application. Its finalizer calls `shutdown()` (`repro/test_bugCR-D-18_second_shutdown.scala:54`), and the next one closes the client because that call returned (:45). In the exit case it is `main` (:326-327). This is application code in the test, not repository code. I count it as real because it follows the documented usage, and #1215 treats the same caller and triggers as a bug.
4. **Permanent?** Yes. The delegate has finished shutting down, or the process is gone, and nothing resends the events. The SDK's 3 s wait covers only the SDK's own double call.

## Recommendation

- **Fix:** record the end of the shutdown as well as its start, and make later `shutdown()` calls wait for it. Do the same for the teardown inside `doInitialize` (:78-79), or the `fromAcquireAsync` case remains.
- **Where:** extend the shared helper planned in #1215 to `DeferredProvider`. My control patch (`confirmation/CR-D-18/control-fix/control-fix.diff`) is not meant for merging: it detects re-entrant calls by comparing threads, which #1215 explains is not enough inside a provider chain.
- **Keep:** the documented early return while the delegate is still being constructed.
- **Docs:** state in `docs/extras.md` that every `shutdown()` returns once the delegate is down.
- **Severity:** Medium is the upper end. The loss is permanent, but it is limited to work the provider does during shutdown, and it needs an application that calls `shutdown()` itself.

The evidence record (`investigation.md`) and a validated `issue.json` are in `confirmation/CR-D-18/`. Both run logs are in `repro/`.
