# CR-D-12

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-12: A chain's `shutdown()` does not report a member's `shutdown()` that ended with a fatal error or an `InterruptedException`

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:240
- **Severity**: Low suggested, filed as Medium. No flag value is wrong, nothing hangs, and the stack trace still reaches stderr.
- **Reproduction test**: `.specular-output/repro/test_bugCR-D-12_fatal_shutdown.scala`, run by `.specular-output/repro/test_bugCR-D-12_run.sh` (escalation level 0)

## Description

When a chain has two or more distinct members, `shutDownMembers` runs each member's `shutdown()` in a `scala.util.Try` on its own thread (`:240`). It then rethrows whatever those threads recorded (`:258`). `Try` does not catch a `LinkageError`, a `VirtualMachineError` or an `InterruptedException`. Any of these ends the thread with nothing recorded, so the chain's `shutdown()` returns normally.

The application, the library's "provider shutdown failed" warning and the SDK's error log all miss the failure. The same member in a chain of one does fail its caller.

An instance listed twice also misses its second `shutdown()`. This happens at `:231` too, when it is the only member, although there the error does reach the caller.

The silent return dates from `782a79f` (#1125), which moved the calls onto their own threads. Before that, the error reached a direct caller, the library and the SDK's release path, but the other member was not shut down.

## Trigger scenario

1. Build a chain of two or more members, for example with `FeatureFlags.multiProvider`.
2. One member's `shutdown()` ends with an error that `Try` lets through. The test uses three:
   - a class whose initializer fails (`ExceptionInInitializerError`, then `NoClassDefFoundError`)
   - recursion over a long backlog (`StackOverflowError`)
   - an interrupted wait for a last upload (`InterruptedException`)
3. The chain is shut down in any of these ways:
   - the application calls `shutdown()`
   - the library cleans up after an initialization timeout
   - the SDK releases the provider and interrupts `shutdown()` after 3 s
   - the SDK cleans up after a member failed to initialize

No main code is patched and no state is set up by hand. The failing members are providers written for the test; I did not show a published provider failing this way. A Java provider normally cannot throw `InterruptedException` here, because the SDK's `shutdown()` declares no checked exception, but a Scala one can.

## Developer intent

The documentation and code comments promise the opposite, and I found no exception for these errors:

- **`docs/providers.md:195-196`**: "If a member's `shutdown()` throws, the chain's `shutdown()` fails with the first member's error once all of them have run."
- **`LongAwareMultiProvider.scala:219-221`**: "an instance listed twice is shut down twice, one call after the other. Failures are rethrown as onEveryChild's are, in member order, once every call has returned."
- **`CHANGELOG.md:365-368`** (#891), on a provider's `StackOverflowError`: "an `initialize` or `shutdown` fails, or is logged, as for any other throw."
- **`OptimizelyProvider.scala:323-329`** avoids this gap on purpose: "`ZIO.attempt` catches `LinkageError`; `NonFatal` would not."
- **#1125's design notes** keep the existing failure contract and do not mention what `Try` lets through. No test asserts the current behaviour.

None of the tracker's 532 issues and 647 pull requests (up to #1179, searched 2026-12-27) reports this. Upstream `main` still has the same line.

## Reproduction result

`bash .specular-output/repro/test_bugCR-D-12_run.sh` exits 10 (bug present), with 13 checks violated and every control passed. Four earlier runs gave the same result.

| Who shuts the chain down | Expected, as the controls show | Observed | Checks violated |
|---|---|---|---|
| The application | `shutdown()` throws the member's error | Returns normally | 3 |
| The application, interrupted while waiting | `shutdown()` throws the member's error | Returns normally, interrupt flag set | 1 |
| The application, one instance listed twice | Instance shut down twice | Shut down once | 4 |
| The library, after an initialization timeout | WARN "provider shutdown failed" | Nothing logged | 2 |
| The SDK, on release after its 3 s wait | ERROR "Exception when shutting down feature provider" | Nothing logged | 1 |
| The SDK, after a failed `initialize` | ERROR "error during shutdown after failed initialize" | Nothing logged | 2 |

Excerpt, with cuts marked `[...]`. The full output is in `.specular-output/repro/test_bugCR-D-12_output.log`.

```
1. The application calls shutdown() on its chain

  IllegalStateException
    member's shutdown() threw IllegalStateException; the chain's threw IllegalStateException; the other member was called 1 time(s)
    ok        (control) two members: the chain fails with the member's error
    ok        (control) one member: the chain fails with the member's error
[...]
  class initializer fails
Exception in thread "main/multi-provider-shutdown-failing" java.lang.NoClassDefFoundError: Could not initialize class crd12.Exporter$
 at crd12.test_bugCR$minusD$minus12_fatal_shutdown$package$.$init$$$anonfun$6(test_bugCR-D-12_fatal_shutdown.scala:93)
 at crd12.Member.shutdown(test_bugCR-D-12_fatal_shutdown.scala:43)
 at zio.openfeature.internal.LongAwareMultiProvider.$anonfun$6$$anonfun$1$$anonfun$1(LongAwareMultiProvider.scala:240)
[...]
    member's shutdown() threw NoClassDefFoundError; the chain's returned normally; the other member was called 1 time(s)
    VIOLATED  two members: the chain fails with the member's error
    asked again, the chain's shutdown() returned normally; the member was called 1 time(s)
    ok        (control) one member: the chain fails with the member's error
[...]
3. An instance listed twice
[...]
  recursion over a backlog
[...]
    VIOLATED  next to another member, it is shut down twice: called 1 time(s); the chain's shutdown() returned normally
    VIOLATED  and no other member, it is shut down twice: called 1 time(s); the chain's shutdown() threw StackOverflowError

4. The library shuts down a provider that did not initialize in time
[...]
  recursion over a backlog, registered by itself: its shutdown() threw StackOverflowError
    warnings and errors the library logged: [WARN build (failed initialization): provider shutdown failed: StackOverflowError]
    ok        (control) the library logs that the shutdown failed

  recursion over a backlog, in a chain of two: its shutdown() threw StackOverflowError
    warnings and errors the library logged: none
    VIOLATED  the library logs that the shutdown failed

5. The SDK shuts down a provider whose last upload takes longer than the SDK's 3 s wait
[...]
  registered by itself: its shutdown() threw InterruptedException
    the SDK's log for it: ERROR Exception when shutting down feature provider zio.openfeature.internal.ManagedProvider
    ok        (control) the SDK logs that the shutdown failed

  in a chain of two: its shutdown() threw InterruptedException
    the SDK's log for it: nothing
    VIOLATED  the SDK logs that the shutdown failed
    ok        (control) the SDK's shutdown threads have ended, so it will log nothing more
[...]
6. The SDK shuts down a chain one of whose members failed to initialize
[...]
  class initializer fails: its shutdown() threw NoClassDefFoundError; the chain's initialize() threw ExecutionException
    the SDK's log for it: nothing
    ok        (control) initialize() fails with the initialization error
    VIOLATED  the SDK logs that the shutdown failed
[...]
stderr, from the JVM's default handler: 11 uncaught exception(s) on member threads
[...]
RESULT: BUG TRIGGERED, 13 check(s) violated; every control passed
exit status 10
```

- **What still shows:** the JVM's default handler prints the member thread's stack trace on stderr, but no caller and no logger sees it.
- **Not counted here:** on `api.shutdown()`, the SDK also loses a fatal error from a provider registered by itself. I read that from its bytecode and did not run it.

## Recommendation

Apply `.specular-output/confirmation/CR-D-12/suggested-fix.patch`. It replaces both `Try`s with a helper that catches every `Throwable` and wraps an `Error` in a `RuntimeException`:

```scala
private def failureOf(call: => Unit): Option[Throwable] =
  try { call; None }
  catch {
    case e: Exception => Some(e)
    case e: Throwable => Some(new RuntimeException(s"a member's shutdown() failed: $e", e))
  }
```

The wrapping is needed because the SDK's callers of `shutdown()` catch only `Exception`. When I rethrew the `Error` unwrapped, a failed `initialize` reported the shutdown error instead of the initialization error.

With the patch, the reproduction finds no violation, every control passes, and 122 existing tests in eight related specs pass. I did not run the full suite or Scala 2.13 with it.

Two changes should go with the patch:
- **Docs:** `docs/providers.md:195-196` should say that an `Error` arrives wrapped.
- **Tests:** `LongAwareMultiProviderSpec` needs cases for a fatal error, an `InterruptedException`, an instance listed twice and a failed `initialize`.

## Checklist before REPRODUCED

1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0 alone, using only the public API and the SDK's own calls.
2. **If not, what is the reachable sequence?** Not applicable.
3. **Which real caller observes a wrong outcome?**
   - `core/src/main/scala/zio/openfeature/internal/ProviderRegistration.scala:738` never logs its warning, because `ManagedProvider.scala:523` sees `target.shutdown()` return normally.
   - An application calling `shutdown()` on its chain sees success.
   - The SDK's `ProviderRepository` and `MultiProvider.initialize` log nothing.
4. **Is the bad state permanent?** Yes.
   - `shutdown()` runs once per initialization (`LongAwareMultiProvider.scala:129`), so calling it again returns normally without reaching the member.
   - In the release scenario, the SDK's threads ended without logging the failure.
   - The stderr trace does not mask the bug: all 13 checks fail with it present.
