# MC-8

Status: REPRODUCED
Run: zof-extras-1

# MC-8: `DeferredProvider.shutdown()` never reaches a delegate whose `initialize()` waits for its own `shutdown()`

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/DeferredProvider.scala:113

## Description

`DeferredProvider.shutdown()` (`:113-119`) passes the call on only in state `Active`. From the end of `construct()` (`:71`) until the delegate is published (`:83`), the state is `Constructing` and does not hold the delegate. In that time `shutdown()` only swaps the state to `Shutdown` and returns.

The delegate's `shutdown()` is left to the initializing thread, which calls it after the delegate's `initialize()` has ended (`:79`, `:84`). If that `initialize()` ends only when the provider is configured or shut down, the call never comes.

The library takes the return as a finished shutdown and does not call again. The delegate keeps its thread and client, and goes on connecting to the service.

Affected providers:
- **LaunchDarkly 1.2.1:** it waits without a limit.
- **LaunchDarkly 2.1.0:** affected only when built with `INFINITE_START_WAIT`, not with its default start wait.
- **The library's `OptimizelyFeatureProvider`:** its wait is limited to 25 s by default, so its shutdown comes up to that much late.

Issues and pull requests up to #1253, open ones included, contain no report of this mechanism. The closest is #646, the same symptom inside `OptimizelyFeatureProvider`, fixed there; `DeferredProvider` brings it back for a wrapped Optimizely provider. `DeferredProvider.scala` is unchanged on the default branch.

## Trigger scenario

1. A provider is wrapped in `DeferredProvider` as in `docs/extras.md`, and the flag service is down.
2. `DeferredProvider.initialize()` builds the delegate and calls its `initialize()` (`:75`), which waits for the first configuration.
3. The library shuts the provider down. This happens when the init deadline passes (30 s by default), the layer build fails, `setProvider` replaces the provider, or its chain is shut down.
4. `shutdown()` finds `Constructing`, swaps the state and returns. The delegate is never told.

In the counterexample, `shutdown()` comes between `construct()` and the delegate's start, so the delegate is started after `shutdown()` has returned (S4 below). A late start also happens without any timing help when `shutdown()` comes while LaunchDarkly's constructor is still running (L1).

## Developer intent

The code and docs promise the opposite:

- `DeferredProvider.scala:30-31`: "`shutdown()` racing an in-flight `initialize()` shuts the delegate down once construction completes, instead of leaking its poller / HTTP client."
- `DeferredProviderSpec.scala:134`: "AC5: shutdown() racing an in-flight initialize() shuts the delegate down exactly once".
- `docs/providers.md:66`: "Either way the provider is shut down once it has failed".
- `docs/providers.md:214-215`, on chain members: "One whose `initialize()` is running is shut down at once".
- `OptimizelyFeatureProvider.scala:43-44`: "A shutdown while `initialize()` waits for the datafile ends that wait at once."

A late shutdown is accepted: `ConcurrentSimulationSpec.scala:542-543` says it "may be shut down only once that call returns, as a DeferredProvider defers it". That assumes the call returns. No existing test has a delegate that waits in `initialize()`, and `docs/extras.md:231-247` does not list this as a limit.

## Reproduction result

```sh
bash repro/test_bugMC-8_run.sh 60   # exit code 0
```

Each scenario runs behind an unmodified `DeferredProvider`, and all but S4 also run with the same provider registered directly (the control). S scenarios use testkit's `FaultyProvider` with `HangUntilShutdown`, except S5, which uses the library's Optimizely provider. L scenarios use the real LaunchDarkly provider against a local server that answers 503.

Stuck providers were watched for 60 s. The longest shutdown bounds are 15 s in the library and 3 s in the SDK.

Output, shortened at `[...]`:

```
source: f5621196ce3d0a6a8e4ec08432adf559a6006c52, 0 local changes
[...]
== S1 init deadline passes, then another provider is installed (own API) - behind DeferredProvider
   behind DeferredProvider | shutdown() called at 3.2 s, returned in 0 ms | real provider NOT TOLD in 60.0 s | its initialize() still runs on 'openfeature-provider-thread-1' (WAITING, daemon=true)
         [...]
         at zio.openfeature.testkit.FaultyProvider.initialize(FaultyProvider.scala:337)
         at zio.openfeature.extras.DeferredProvider.doInitialize(DeferredProvider.scala:75)
         at zio.openfeature.extras.DeferredProvider.initialize(DeferredProvider.scala:103)
   status Fatal at the deadline, Ready with the other provider (flag=true)
   the SDK's init threads go on working: it initialized the other provider on 'openfeature-provider-thread-2' at 3.2 s
   DeferredProvider.initialize() again: dev.openfeature.sdk.exceptions.FatalError: DeferredProvider 'vendor' was shut down or failed to start
   the application closes its API: real provider told 3009 ms later, its start ended by InterruptedException
[...]
== S1 init deadline passes, then another provider is installed (own API) - direct (control)
   direct (control)        | shutdown() called at 3.2 s, returned in 0 ms | real provider told after 0 ms | its initialize() returned 0 ms after the call
[...]
== S4 order of the counterexample: shutdown() returns before the delegate is started - behind DeferredProvider
   construct() returned at 69 ms, shutdown() was called at 3151 ms and returned at 3151 ms, the delegate's start began at 3151 ms
   behind DeferredProvider | shutdown() called at 3.2 s, returned in 0 ms | real provider NOT TOLD in 60.0 s | its initialize(), which was called 0 ms AFTER shutdown() returned, still runs on 'openfeature-provider-thread-1' (WAITING, daemon=true)
   then the real provider's shutdown() called by hand: its initialize() ended after 0 ms
[...]
== L0 LaunchDarkly wired as documented, start wait Default, service down, default init deadline - behind DeferredProvider
   status Fatal at 30.2 s: the library has given the provider up and shuts it down
   requests to the service in the 60 s after that: 2 (at 26.5 s, 52.9 s)
[...]
== L0 LaunchDarkly wired as documented, start wait Default, service down, default init deadline - direct (control)
   status Fatal at 35.3 s: the library has given the provider up and shuts it down
   requests to the service in the 60 s after that: 0
[...]
################ exit-Deferred ################
[...]
[4.4 s] the instance is closed and main returns
the process is STILL RUNNING after 40 s. Its threads that are not daemons:
"pool-1-thread-1" #36 [39683] waiting on condition  [0x0000000173c9d000]
 at zio.openfeature.testkit.FaultyProvider.initialize(FaultyProvider.scala:337)
[...]
################ exit-Direct ################
[...]
[4.4 s] the instance is closed and main returns
the process ended by itself after 6 s

exit codes: library=0 launchdarkly-1.2.1=0 launchdarkly-2.1.0=0
process ends by itself: behind DeferredProvider=NO, direct (control)=yes
```

The other scenarios from the same run (full output in `confirmation/MC-8/reproduction.log`):

| Scenario | Behind `DeferredProvider` | Registered directly |
|---|---|---|
| S1b init deadline, domain on the shared API | not told in 60 s | told at once |
| S2 `setProvider` during the start | not told in 60 s | told at once |
| S3 layer build fails three times, shared API | 3 of 3 left running | 0 of 3 |
| S5 Optimizely | told after 22.7 s, 23 datafile requests meanwhile | told at once, 0 requests |
| S6 layer build fails, own API | told after 3.0 s, by the SDK's interrupt | told at once |
| S7 member of a chain | not told in 60 s, on a non-daemon thread | told at once |
| L1 LaunchDarkly 1.2.1, init deadline 3 s | started 2.1 s after `shutdown()` returned, not told in 60 s, 5 requests | told at once, 0 requests |
| L2 LaunchDarkly 1.2.1, init deadline 8 s | not told in 60 s, 4 requests | told at once, 0 requests |
| L3 LaunchDarkly 1.2.1, layer build fails three times | 3 of 3 clients left, 11 requests in 60 s | 0 of 3, 0 requests in 10 s |
| L0 LaunchDarkly 2.1.0, `INFINITE_START_WAIT` | 3 requests in the 60 s after `Fatal` | 0 |
| L0 LaunchDarkly 2.1.0, default start wait | not affected, 0 requests | not run |

### Checklist

1. **Level 0 or 1 alone: yes.** Level 0 (public API, no timing help) triggers it in S1, S1b, S2, S3, S5, S7, the process-exit run and the LaunchDarkly 1.2.1 runs. Level 1, a latch in the test's own delegate, was used only for the exact order of the counterexample (S4).
2. **Level 2 or 3: not used.** No state was injected and no library source was changed.
3. **Who observes it:** these callers take the return as a completed shutdown:
   - the init watchdog (`FeatureFlagsLive.scala:701`) and the failed build (`FeatureFlagsFactories.scala:402`), both through `ProviderRegistration.scala:749-764`
   - the provider swap (`ManagedProvider.scala:634`)
   - the chain (`LongAwareMultiProvider.scala:559`)

   For the application, a provider reported as given up keeps sending requests (L0), each failed build leaves one more client (L3), and the process does not end after `main` returns.
4. **Permanent: yes, while the service is down and the API stays open.** Nothing repeats the call, and a second `shutdown()` finds state `Shutdown` and does nothing. Three things end it, all tested:
   - the API being closed (S6, end of S1)
   - the delegate's own limit (S5)
   - the service coming back (told 22.8 s later in L1, 19.0 s in L2)

   None of them acts in the main scenarios, so the defect is not masked. The library never closes the shared API, which a config with a domain uses by default.

## Recommendation

Keep the delegate in the state from the moment `construct()` returns, in a new state `Starting(delegate)` between `Constructing` and `Active`. `shutdown()` then calls the delegate at once. A delegate whose construction ends after the shutdown is shut down without being started. The draft is `confirmation/MC-8/fix/draft.patch`.

**Tried on a copy:**
- Every scenario except S4 ends cleanly, and the process ends by itself.
- The 74 tests of five related specs pass.
- `ConcurrentSimulationSpec` passes with its default seed and three fresh ones.
- Not run: the other modules' suites, Scala 2.13, scalafmt and MiMa.

**Not closed by the draft:** in S4's order the delegate is now told at once, but just before its `initialize()` begins. A delegate that forgets such an early call, like the test's, still waits. From the code, a directly registered provider has the same window (`ManagedProvider.scala:654-685`).

**To decide:** what to do with a delegate that ignores a `shutdown()` during its start and comes up anyway.
- **Tell it once (the draft, recommended).** This matches AC5 and `ManagedProvider`'s one shutdown per cycle. Such a delegate stays up, though, where today's code shuts it down late.
- **Tell it again once it is up** (`fix/alternative-tell-again.patch`). Nothing leaks, but it gets two calls. `ConcurrentSimulationSpec` then fails for all three fresh seeds: "L1 shut down 2 times, initialized 1 times".

The choice depends on whether "exactly once" is a promise to delegates, or whether providers that ignore an early shutdown must be supported.

**Tests to add:** `confirmation/MC-8/fix/test/DeferredStartShutdownSpec.scala`. Two of its three tests fail on the current code. With the draft only the one for the open choice fails.

**Until it is fixed:** give the wrapped provider's start a limit, or keep a reference to the provider that `construct` builds and shut it down directly when the library gives it up.
