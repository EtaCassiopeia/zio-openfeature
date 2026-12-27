# CR-5

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-5: a chain that cannot start reports a member's `shutdown()` error instead of the start failure

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:270
- **Status**: REPRODUCED
- **Severity**: Low (the finding said Medium)

The suspicion about threads did not hold: beyond D-12, D-15 and D-16, I found no way for one member's throw, hang or interrupt to break `docs/providers.md:194-196`. The rethrow in the same mechanism does have a separate defect, and that is what this verdict confirms.

## Description

When a member fails to initialize, the SDK's `MultiProvider.initialize` calls the chain's `shutdown()` and then rethrows the start failure. It guards that call with `catch (Exception)` only (`MultiProvider.java:159-167`).

`rethrowFirst` throws whatever the first failing member threw. A non-fatal `Error`, such as Scala's `assert` or `???`, therefore passes the SDK's catch and replaces the start failure. The real reason is neither returned nor logged.

This is older than the per-member threads: the parent of `782a79f` behaves the same. The SDK's own `MultiProvider` has the same gap, but here it is the library's `shutdown()` override that throws the `Error`, and the library can prevent it.

## Trigger scenario

1. A chain member's `initialize()` fails, for example with `FatalError("invalid credentials")`.
2. The SDK calls the chain's `shutdown()`, and every member is shut down.
3. The first member whose `shutdown()` fails throws something that is not an `Exception`.
4. The application is told about step 3, not step 1:
   - **`fromProvider`** fails with a `GeneralError`, even though the start failure was `PROVIDER_FATAL`.
   - **`fromAcquireAsync`** reports the wrong cause through `AcquireStatus` and `onConstructionError`. Its default stack is this chain, so no user-built chain is needed.
   - **An async start** stays `NotReady` until `initTimeout`, instead of reaching `Error` at once.

## Developer intent

- **Documented contract:** `ProviderRegistration.scala:34-35` and `docs/providers.md:64` promise the provider's own message, or a `FatalError` for a fatal failure.
- **PR #958** says the SDK "catches it and rethrows the original init failure". That is true only for an `Exception`.
- **Precedent:** #985, fixed by #987, treated the same problem in `DeferredProvider` as a defect.
- **Hostile-provider tests:** the testkit's `HostileProvider` already scripts a `shutdown()` that throws an `Error`.
- **Tracker:** nothing up to #1181 reports this for the chain.

## Reproduction result

Level 0: public API only, no timing help. Five contract tests fail and four controls pass (output trimmed):

```
+ a provider on its own, whose shutdown() throws an Error, reports the start failure
+ a chain whose cleanup throws an exception reports the start failure
+ an async start of that chain reaches Error at once
+ environment: the SDK's own MultiProvider loses the start failure to an Error too, and skips the last member
- fromProvider: the member that could not start asserts in its shutdown()
  e = "GeneralError: assertion failed: shutdown() before start"      (expected "FatalError: invalid credentials")
- fromProvider: another member's shutdown() is not implemented
  e = "GeneralError: an implementation is missing"
- fromAcquireAsync, with the stack the library composes itself
  Failed(... ProviderInitializationFailed(java.lang.AssertionError: assertion failed: shutdown() before start))
- fromProvider with an async start: the status reaches Error at once
  s = "NotReady"
- the chain's own initialize(), with every member shut down
4 tests passed. 5 tests failed. 0 tests ignored.

[failed start] 2379 combinations: the start failure was lost in 765, exactly when the
first member whose shutdown() failed threw no Exception: true
```

**Checklist**
1. Level 0 alone triggered it: yes.
2. Injected pre-condition: none.
3. Who sees the wrong outcome:
   - the `fromProvider` caller, through `ProviderRegistration.scala:690-697`
   - `AcquireStatus` and `onConstructionError`, through `FeatureFlagsFactories.scala:829`
4. Permanent: yes. The async status does become `Fatal` at `initTimeout`, but the reason never appears.

**The thread mechanism itself: no violations**

| Check | Cases |
|:--|:--|
| Every mix of 18 member behaviours, up to 3 listings, 4 caller-interrupt plans | 101,977 flat, 103,915 nested |
| One chain started and shut down 5 times, platform and virtual callers | 1,999 each |
| Interrupts at random moments | 60,000 |

The same checks caught all seven control builds: two older versions and five deliberately broken copies.

## Recommendation

Give the chain the guard `DeferredProvider` has. While `super.initialize` is running, `shutdown()` should record what `shutDownMembers()` threw instead of throwing it, and `initialize` should attach that to the start failure as suppressed.

I tested this in a scratch copy: the reproduction passes 9/9, the existing `LongAwareMultiProviderSpec` 36/36, and no start failure is lost.

**Seen on the way, separate from this defect**
- **Worth its own triage:** a registry re-runs `initialize()` on a chain that failed with `PROVIDER_FATAL` (3 runs in 3 `getClient` calls), although `docs/providers.md:305-307` calls that failure final. It happens even when every `shutdown()` is quiet, and I found no tracker item.
- **Hang during a failed start:** a member that hangs in `shutdown()` turns the start failure into a `TimeoutException` without the reason. This follows from the documented wait, and the guard does not change it.
- **Minor:** `.distinct` at `:268` drops one of two equal exceptions from the suppressed list.
- **Minor:** one instance in both a chain and a chain nested inside it is shut down twice at the same time.

Rerun with `repro/test_bugCR-5_run.sh repro|sweep|controls`.
