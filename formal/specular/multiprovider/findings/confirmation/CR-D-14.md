# CR-D-14

Status: REPRODUCED
Run: zof-multiprovider-1

### CR-D-14: An Error during initialization leaves the members attached and not shut down

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium, as filed. The trigger is rare and the default paths mask it. Where it isn't masked, every flag read fails while the status says `Ready`.
- **Location**: `core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:111`

## Description

`LongAwareMultiProvider.initialize` relies on the SDK's `MultiProvider.initialize` to clean up after a failure. The SDK calls `shutdown()` only when it catches an `Exception`. An `Error` on the initializing thread skips that, so the chain keeps every member's event channel and shuts no member down.

The failed chain also still has its one `shutdown()` to run. If the caller fails over to a new chain of the healthy members, the SDK then shuts the old chain down, and that shuts down members now in use.

**Correction to the finding:** a later `shutdown()` by the owner does not repair everything. It releases the channels, but `shutDownMembers` looks up names with `Try(child.getMetadata.getName)` (`:238`), and `Try` does not catch a `LinkageError`. The call throws, and the failing member and those listed after it are never shut down.

## Trigger scenario

1. A chain is built from healthy members and one whose `getMetadata` cannot be linked, for example because a dependency is missing. Alternatively, all members are healthy but the SDK's pool cannot start a thread.
2. `initialize` attaches to every member, then ends with `NoClassDefFoundError` or `OutOfMemoryError`.
3. The caller fails over to the healthy members:
   - **One member alone:** refused every time with "already attached".
   - **A new chain of them:** accepted, then the members are shut down while serving.

An `Error` from a member's own `initialize()` does not trigger this. It arrives as an `ExecutionException` and is cleaned up.

| Path | Result with an `Error` |
|---|---|
| SDK API (`setProviderAndWait`) | live |
| Swap while the previous provider is still initializing | live |
| Async build, then a swap before the init watchdog fires | live |
| Sync build, swap that rolls back, async build left to the watchdog, registry, `fromAcquireAsync` | masked: the library or the SDK shuts the chain down, though members listed after the failing one still get no `shutdown()` (`:238`) |

## Developer intent

- The comment at `:110` says "On a failure the SDK's initialize calls `shutdown()`, which detaches."
- `formal/acquire/README.md:41` says a failing chain "has already shut itself down".
- The attach loop just above (`:105-109`) already cleans up on any `Throwable`.
- The test "a failed chain initialize releases the children it attached" uses only a `RuntimeException`.
- `docs/providers.md:414-418` promises that after a failed swap with nothing to roll back to, "a later `setProvider` recovers". It doesn't here.

I found no report of this in the project's tracker or the Java SDK's.

## Reproduction result

**PASS (bug triggered).** Run `repro/test_bugCR-D-14_run.sh`; the output is in `repro/test_bugCR-D-14_output.log`. Each flow ran with an `Exception` and with an `Error`, and with the failing member listed first and last. The fixes were compiled from copies; the worktree is unchanged.

| Build | Wrong with an `Exception` | Wrong with an `Error` | Thread limit: flag read works after failover |
|---|---|---|---|
| pinned | 0 of 22 | **17 of 22** | **0 of 20** |
| `:111` fixed | 0 of 22 | 6 or 7 of 22, all from `:238` | 20 of 20 |
| `:111` and `:238` fixed | 0 of 22 | 0 of 22 | 20 of 20 |

SDK API, then a new chain of the healthy members:
```
api.setProviderAndWait(chain): failed, NoClassDefFoundError <- ClassNotFoundException: acme.common.BuildInfo; channels held: optimizely, memory, acme; shutdown() calls: memory 0, acme 0
api.setProviderAndWait(healthy chain): ok
  +  13 ms  new_checkout: false (error: PROVIDER_NOT_READY); client state: READY
  +3040 ms  new_checkout: false (error: PROVIDER_NOT_READY); client state: READY
```
Library only, async build with a 3 s init timeout:
```
async build on the chain, awaitReady(1s): NotReady; channels held: optimizely, memory, acme; shutdown() calls: memory 0, acme 0
setProvider(healthy chain): ok
  +   0 ms  new_checkout: true; providerStatus: Ready
  +  51 ms  new_checkout: failed, ProviderNotReady: Provider not ready: NotReady; providerStatus: Ready
  +4033 ms  new_checkout: failed, ProviderNotReady: Provider not ready: NotReady; providerStatus: Ready
```
Thread limit, healthy members only (container with `--pids-limit 150`):
```
5 of 5: setProviderAndWait(chain): OutOfMemoryError: unable to create native thread: possibly out of memory or process/resource limits reached
        channels held: 2 of 2; optimizely READY; memory initialize() 0, shutdown() 0
        setProviderAndWait(healthy): IllegalStateException: Provider Optimizely is already attached.
```

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes. The SDK API and async-build flows use only public API with no timing help (Level 0). The swap flow uses a latch to keep the previous provider initializing (Level 1). I wrote the failing provider, but the JVM raises its `Error` because a class really is missing.
2. **Was Level 2 or 3 used?** No.
3. **Which real caller sees a wrong outcome?**
   - Flag reads fail with `ProviderNotReady` at `internal/Evaluator.scala:419-420` while the status is `Ready`.
   - `setProvider` is refused at `FeatureFlagsLive.scala:993-994`.
4. **Is it permanent?** Yes on the live paths. It outlasted the init watchdog and ends only when the application swaps in another provider.

**Limits**
- The failover flows reuse the same member instances, which works when the failure is an `Exception`.
- In the async flow the status reads `NotReady`, so the caller cannot tell the failure from a slow start.
- If the failing member comes first, reads keep working after failover to a new chain, but the healthy members' events reach nobody.

## Recommendation

Change both lines; `:111` alone is not enough.

```scala
// :111  the SDK shuts the chain down on an Exception only
try super.initialize(ctx, domain)
catch {
  case e: Throwable =>
    try shutdown()
    catch { case s: Throwable => if (s ne e) e.addSuppressed(s) }
    throw e
}

// :238
val name = try child.getMetadata.getName catch { case _: Exception | _: LinkageError => "unknown" }
```

- **Existing tests:** the six core specs I ran against both changes pass, including all 36 tests of `LongAwareMultiProviderSpec`. I did not run the full suite.
- **New test:** add a case beside "a failed chain initialize releases the children it attached" where `getMetadata` throws an `Error`, with the failing member first and last.
- **Remaining gap:** at a thread limit, `t.start()` (`:244`) can fail too. Channels are released, but a member may miss its `shutdown()`; running it on the calling thread would cover that.
- **Possible overlap:** `:238` may belong to another finding in this run. I did not open the others.
