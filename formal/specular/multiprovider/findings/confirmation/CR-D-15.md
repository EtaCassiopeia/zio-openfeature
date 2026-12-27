# CR-D-15

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-15: An `Error` while the shutdown threads are started leaves members up for good

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:237-246
- **Reproduction test**: `repro/test_bugCR-D-15_shutdown_thread_start_error.scala` (run by the `.sh` next to it, output in the `.log`), escalation level 0

## Description

`shutdown()` sets its once-only flag (`:129`) and then starts one thread per member in a loop on the caller's thread (`:237-246`). Two things can throw out of that loop:
- **`t.start()` (`:244`)** throws `OutOfMemoryError` when the process is at its thread limit.
- **`Try(child.getMetadata.getName)` (`:238`)** does not catch a `LinkageError` or any other fatal `Error`.

After that, the remaining members never get `shutdown()`, and the ones already started are not awaited. Every later `shutdown()` returns at the flag. Only another `initialize()` of the same chain clears it (`:82`).

## Trigger scenario

1. An application in a container with a pid limit starts `FeatureFlags.fromProvider(FeatureFlags.multiProvider(List(a, b, c)), config.withAsyncInit)`.
2. `a` and `b` initialize and start polling. `c` opens its client and runs out of threads.
3. The SDK's `MultiProvider.initialize` calls the chain's `shutdown()` because a member failed. The first `t.start()` throws too.
4. The application runs on with its defaults. `a`, `b` and `c` are never shut down, and `c` keeps the threads it did start.

The same loop fails when the process is at its limit during a `setProvider` swap, a layer release or a direct `shutdown()`.

## Developer intent

- **Documented contract, `docs/providers.md:194-196`:** "Shutting the chain down shuts down every member, all at the same time, and returns once every member's `shutdown()` has returned". `docs/providers.md:66` adds: "Either way the provider is shut down once it has failed".
- **Origin:** the loop came with `782a79f` (#1125, 2026-12-12). Before that, members shut down on the caller's thread. The decision comment there chose "a plain `java.lang.Thread` per member" and does not mention a start that fails.
- **Tests:** `LongAwareMultiProviderSpec.scala:535`, `:551` and `:568` cover a member whose `shutdown()` throws or hangs, not a failure in this loop.
- **Known status:** I found no report of this in the project's issues, PRs or history. The closest are #1125 (a `shutdown()` that never returns) and #891 (a `StackOverflowError` in an evaluation); neither is this defect.

## Reproduction result

**PASS, the bug triggers at level 0.** The test uses only public calls against the unmodified library. The `Error` is the JVM's own, from a process that really is at its thread limit.

Async start, `test_bugCR-D-15_shutdown_thread_start_error.sh run docker failed-init-async library` (excerpt):
```
[1.131s][warning][os,thread] Failed to start the native thread for java.lang.Thread "c-client"
[1.136s][warning][os,thread] Failed to start the native thread for java.lang.Thread "openfeature-provider-thread-1/multi-provider-shutdown-a"
  6 s after an asynchronous start with a 3 s initTimeout: status Fatal, flag served as false
  the application runs on:
    a: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    b: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    c: initialize() returned 0x, shutdown() called 0x, not polling, holds 105 client threads
...
  can the process start a thread now? yes
  the owner calls the chain's shutdown() again: returns normally
  5000 ms later:
    a: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    b: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    c: initialize() returned 0x, shutdown() called 0x, not polling, holds 105 client threads
RESULT: CONTRACT BROKEN, members left up for good: a, b, c
exit code: 42
```

Expected behaviour, from the same run with the SDK's own `MultiProvider`:
```
  the application runs on:
    a: initialize() returned 1x, shutdown() called 2x, not polling
    b: initialize() returned 1x, shutdown() called 2x, not polling
    c: initialize() returned 0x, shutdown() called 2x, not polling
RESULT: contract holds, every member was shut down
```

Live swap with one thread free, `FREE_THREADS=1 ... run docker swap library` (excerpt):
```
[0.413s][warning][os,thread] Failed to start the native thread for java.lang.Thread "openfeature-provider-thread-1/multi-provider-shutdown-a"
  setProvider(next) with 1 threads left: succeeded
  the spike has been over for 5000 ms; the instance is in service and 'next' answers
  the chain it replaced:
    a: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    b: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    c: initialize() returned 1x, shutdown() called 0x, STILL POLLING
RESULT: CONTRACT BROKEN, members left up for good: a, b, c
```

The finding's own trigger, a `getMetadata` that fails to link at shutdown, gives the reported 1, 0 and 0 calls (excerpt):
```
  chain.shutdown() threw:
    java.lang.NoClassDefFoundError: com/vendor/flags/BuildInfo
      at zio.openfeature.internal.LongAwareMultiProvider.$anonfun$4(LongAwareMultiProvider.scala:238)
  when it ended, a's shutdown() had been called 1x and had returned 0x
  1.5 s later:
    a: initialize() returned 1x, shutdown() called 1x, not polling
    b: initialize() returned 1x, shutdown() called 0x, STILL POLLING
    c: initialize() returned 1x, shutdown() called 0x, STILL POLLING
```

Full suite in Docker (pid limit 128), 185 runs:

| Path | Library chain | Members left up |
|---|---|---|
| Sync build, async start | broken 20/20 | a, b, c |
| `setProvider` with 1 / 2 / 3 threads free | broken 30/30 | a,b,c / b,c / c |
| Layer release | broken 10/10 | b, c |
| Release of `fromAcquireAsync`'s default stack | broken 10/10 | the fallback |
| Direct `shutdown()` | broken 10/10 | a, b, c |
| `getMetadata` fails at shutdown, or always | broken 20/20 | b, c |

- **Controls:** all 85 held. They are the SDK's chain, the chain's class from before #1125, the candidate fix, a swap with 4 threads free, and re-initializing the same chain.
- **Native macOS, at the OS's own 6144-thread cap:** a direct `shutdown()`, failed starts and releases broke in 20 of 21 runs. Swaps with one thread free broke in 6 of 13; in the other 7 the swap itself failed for lack of threads.

**Limits**
- I found no real provider whose `getMetadata` works at first and fails at shutdown, so that trigger is scripted. The thread-limit trigger needs no special member.
- The pid limit of 128 only makes the runs quick.
- A process at its limit can also die of another failed thread start, which makes the leak moot. That happened in one native control run.

**Checklist**
1. **Did Level 0/1 alone trigger it?** Yes, level 0.
2. **Real-API sequence for an injected state?** Not applicable; nothing was injected.
3. **Which real caller observes a wrong outcome?**
   - The caller of `setProvider` (`FeatureFlagsLive.scala:794`) is told the swap succeeded while the replaced chain keeps polling. The shutdown reaches the chain at `ManagedProvider.scala:523`.
   - A layer release (`ProviderRegistration.scala:706-714`) closes without an error and leaves members up.
   - A sync build dies with a defect instead of failing with `GeneralError`.
4. **Permanent, or later resolved or masked?** Permanent. Members were still up 5 s after threads were available again and after a second `shutdown()`. On the swap, release and async-start paths neither the SDK nor the library logs the failed shutdown.

## Recommendation

Let nothing end the loop early. The candidate fix is in `confirmation/CR-D-15/fix.diff`:
- Catch any `Throwable` from `getMetadata`; the name only labels the thread.
- If `t.start()` throws `OutOfMemoryError`, shut that member down on the caller's thread, after all the threads that could start have started.
- Record any `Throwable` from a member's own `shutdown()`. From reading the code, an `Error` there currently ends the member's thread and the chain never reports it; I did not run that case.

**Trade-off:** members that get no thread shut down one after another, so one that hangs holds up those after it. That only applies at the thread limit.

The fix held in all 24 of its suite runs. `LongAwareMultiProviderSpec` (36 tests) and six other specs that use the chain pass with it; I did not run the full test suite.

Add a `LongAwareMultiProviderSpec` test where one member's `getMetadata` throws a `LinkageError` at shutdown and every member still gets exactly one `shutdown()`.
