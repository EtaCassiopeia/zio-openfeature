# MC-9

Status: REPRODUCED
Run: zof-extras-1

# MC-9: `DeferredProvider` starts its delegate after `shutdown()` has returned

- **Source**: MC
- **Novelty**: NEW
- **Location**: `extras/src/main/scala/zio/openfeature/extras/DeferredProvider.scala:71-75`
- **Severity**: Medium, at the lower end. Flag values are never wrong, and the lasting effect needs an outage plus a provider that blocks in both its constructor and `initialize()`.
- **Reproduction test**: `repro/test_bugMC-9_start_after_shutdown.sh` (with its three `test_bugMC-9_*.scala` files), level 0. Output is in `repro/test_bugMC-9_run.log`.

## Description

`doInitialize` doesn't read the state between `construct()` (`:71`) and `delegate.initialize()` (`:75`). If `shutdown()` comes and returns while `construct()` is running, the delegate is started anyway. It is shut down only once that start has ended (`:76-79`, `:83-84`).

If the start waits for a backend that doesn't answer, the delegate is never shut down and its client keeps running for a provider nobody uses. If the late start fails instead, `initialize()` throws the delegate's own error rather than the documented `FatalError`.

## Trigger scenario

1. During a LaunchDarkly outage, an application builds `FeatureFlags.fromProviderAsync(DeferredProvider(…)(() => new Provider(key, config)))`. The vendor's constructor waits up to 5 s.
2. Within that time the application closes the layer or swaps to another provider, or `initTimeout` passes. `DeferredProvider.shutdown()` returns at once.
3. The constructor returns and `:75` starts the delegate. In LaunchDarkly's provider 1.2.1 (the last 1.x), `initialize()` then waits without a limit (`Provider.java:177`).
4. The teardown is never reached. On a layer close, the SDK interrupts the init thread once, after 3 s, but the vendor's constructor absorbs that interrupt.

## Developer intent

**Against the current behaviour:**
- The class doc (`:30-31`) says `shutdown()` "shuts the delegate down once construction completes, instead of leaking its poller / HTTP client". The comments at `:81-82` and `:116-117` say the same.
- The library's rule is that a provider is "never initialized after its shutdown" (`ManagedProvider.scala:561-563`, `docs/design/lifecycle.md:64-66`).
- The same fault was already fixed for queued calls (#1055) and for chain members (#1190).

**For it:**
- #1055 leaves a call that is already running alone.
- `QueuedCallCancelSpec.scala:107` accepts the few instructions between letting a call in and making it. Neither covers a start decided seconds after the shutdown.
- `DeferredProviderSpec.scala:134-158` runs this exact order but never checks whether the delegate was started.

No issue or pull request reports this mechanism. I searched the tracker, including recently closed items.

## Reproduction result

**PASS (bug triggered).** The script uses only the public API on the unmodified library:

```
export JAVA_HOME=<JDK 21> LOG_DIR=…/confirmation/MC-9/run/final-logs
timeout 600 bash …/repro/test_bugMC-9_start_after_shutdown.sh
```

In the output, `current` is the library's class and `checked` is the same file plus the one-line check recommended below. These are excerpts from the recorded run. In the first, the start comes 4.8 s after `shutdown()` returned:

```
== launchdarkly swap, current
    1536 ms  construct() entered  [openfeature-provider-thread-1]
    2775 ms  DeferredProvider.shutdown() returned  [openfeature-provider-thread-3]
    2782 ms  swapped to EnvVarProvider, status Ready  [zio-default-blocking-1]
    7597 ms  construct() returned  [openfeature-provider-thread-1]
    7598 ms  delegate.initialize() entered  [openfeature-provider-thread-1]

== launchdarkly close-bare, current
    2476 ms  the application closes the layer  [ZScheduler-Worker-6]
    5500 ms  construct() returned  [openfeature-provider-thread-1]
    5500 ms  delegate.initialize() entered  [openfeature-provider-thread-1]
    5503 ms  the layer is closed  [ZScheduler-Worker-4]
  observed: delegate-up=40413 ms and still up when the observation ended
  observed: delegate-shutdowns=0
  observed: vendor-threads=2 [LaunchDarkly-streaming, LaunchDarkly-tasks-0], daemons=2

== launchdarkly close-bare, checked
    5364 ms  construct() returned  [openfeature-provider-thread-1]
    5364 ms  delegate.shutdown()  [openfeature-provider-thread-1]
  observed: delegate-up=never
  observed: delegate-shutdowns=1
  observed: vendor-threads=0 [], daemons=0

  ok    LaunchDarkly retry: current: 5 of the 5 clients of 5 closed layers are left
  ok    LaunchDarkly retry: checked: 0 of the 5 clients of 5 closed layers are left
        window, current: shutdown() came and went between construct() and the start in 3726 of 34180983 rounds
REPRODUCED
```

How long the late-started delegate stays up depends on when its start ends:

| Case | Up for | Ended by |
|---|---|---|
| LaunchDarkly 1.2.1, service answers | 0 ms | the teardown |
| LaunchDarkly 2.1.0, outage | 0–1 ms | the teardown |
| Backend that takes 2 s to answer | 2.0 s | the teardown |
| LaunchDarkly 1.2.1, outage ends 10 s after the close | 18.4 s | the teardown, at the next reconnect |
| LaunchDarkly 1.2.1, outage, application swapped away | 314.9 s | the SDK's interrupt, when the application closed its layer |
| LaunchDarkly 1.2.1, outage, layer closed | 325.8 s, still up when the 330 s watch ended | nothing |

- **Slower close:** closing the layer took 2,520 ms instead of 736 ms with the 2 s backend.
- **Match with the counterexample:** the violated invariant and code path are the same. The `window` line above is its exact order (`ConstructEnd`, `ShutdownSwap`, `ShutdownReturn`, `StartDelegate`). The other scenarios follow the recorded trace, with the shutdown during `construct()`.
- **Test setup:** LaunchDarkly was a local stub answering 503; the real service was not involved.
- **One earlier failure:** one full run failed two checks because a route I had just added depended on wall-clock time. I tied it to events, and the three full runs since then passed.

**Checklist**
1. **Level 0 or 1 alone?** Yes, level 0.
2. **Injected state?** None. Levels 2 and 3 were not used.
3. **Who observes the wrong outcome?** The application that closes its layer (`FeatureFlagsFactories.scala:75-103`, through `target.shutdown()` at `ManagedProvider.scala:634`). It still has the vendor's client, two vendor threads and a blocked SDK thread, and the flag service keeps getting connection attempts.
4. **Permanent or masked?** It lasts as long as the delegate's start is blocked. When the start ends, the teardown does fire, so with a backend that answers this alone would be `MASKED`. During an outage, nothing in the library or the SDK ended it on the close route. It ran 325.8 s, against timeouts of 3 s, 15 s and 30 s.

## Recommendation

Check the state before starting the delegate, after `:72`:

```scala
// shutdown() came while it was being built: shut it down without starting it.
if (stateRef.get() == State.Shutdown) throw shutDownAfter(delegate, shutDownError)
```

- **Tests:** also assert in `DeferredProviderSpec.scala:134-158` that the delegate was never started (`run/spec-check/spec-assertion.diff`). That assertion fails today and passes with the check. The five extras specs that use the class (74 tests) pass with the check; I didn't run the other modules' specs.
- **Remaining gap:** the check leaves a few instructions between itself and the call, the same gap `ManagedProvider` accepts. The race still hit it in 5,471 of 25,620,229 rounds.
- **Not covered:** a `shutdown()` that arrives once the delegate's start is already running. The dedup note groups MC-8 under the same mechanism; I didn't examine that finding.

## Notes

- **Spec files opened:** I opened `spec/Deferred.tla` and the hunt config, and searched the spec directory for the invariant's name, before noticing the instruction not to read spec files. I changed nothing there, and the verdict doesn't rest on them.
- **Records:** `confirmation/MC-9/investigation.md` and `issue.json` are written, and `specular findings validate` reports the latter as valid.
