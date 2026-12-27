# CR-D-13

Status: REPRODUCED
Run: zof-multiprovider-1

# CR-D-13: A fatal error in one member's track keeps the event from the members after it

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium (rare trigger, permanent loss)
- **Location**: core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:217
- **Reproduction test**: `repro/test_bugCR-D-13_fatal_track.sh` and `repro/test_bugCR-D-13_fatal_track.scala` (Level 0)

## Description

`LongAwareMultiProvider.track` offers the event to each member through `onEveryChild`, which wraps every call in `scala.util.Try` (`:216-217`). `Try` catches only `NonFatal` errors. A `StackOverflowError`, a `LinkageError` such as `NoClassDefFoundError`, or an `InterruptedException` from one member therefore ends the loop:

- Later members are never called, so they never get the event.
- Failures already collected from earlier members are dropped, so the call reports the wrong error with nothing suppressed.

The overflow and linkage errors do not end the application: `FeatureFlags.track` returns a typed `ProviderError`. The documentation then tells the caller that the other members have the event.

## Trigger scenario

1. **Overflow:** the chain is `[Optimizely, another tracker]`, and `track("purchase", …)` carries a deeply nested attribute.
   - The shipped Optimizely provider overflows while converting it (`ContextTransformer.scala:43`).
   - With 1 MB stacks, 600 levels pass and 750 fail. Jackson accepts JSON up to 1000 levels by default.
   - With 2 MB stacks, 1000 levels pass and 1500 fail, so JSON input would need a raised Jackson limit.
2. **Linkage:** a member's tracking client is missing from the class path. Every `track` call fails there, so later members lose every event.
3. **Interrupt:** a member is waiting when its thread is interrupted. This needs a direct Java SDK client call, because `FeatureFlags.track` uses `ZIO.attemptBlocking`, which interrupts no thread.

## Developer intent

The published contract makes no exception for fatal errors:

- `docs/tracking.md:32-33`: "One throwing child does not starve the rest: the call fails with the first error and carries the others as suppressed."
- `FeatureFlags.scala:949-950`: "If a child throws, the rest still receive the event and the call fails with the first error."
- The comment at `LongAwareMultiProvider.scala:214-215` and the changelog entry for #551 say the same.

One statement points the other way, and the finding does not mention it. PR #553, which introduced this `track`, says in its description: "Fatal throwables propagate immediately." It names no lost event and never reached the documentation.

Later decisions favour the documented promise:

- #891 and PR #929 made a provider's `StackOverflowError` survivable, `track` included (`docs/evaluating.md:119-121`).
- The #431 triage noted that `Try`/`NonFatal` lets a `LinkageError` through.

No report of this defect turned up in the project's issues and pull requests (open and closed) or in `open-feature/java-sdk`. Upstream `main` (`bc75ce1`, 2026-12-27) has the same code.

## Reproduction result

`bash repro/test_bugCR-D-13_fatal_track.sh` ran against unmodified `eefde76` on JDK 21.0.5 and exited 0, meaning every run behaved as expected. `healthy` is the testkit provider. Cuts are marked `[...]`; the full output is in `repro/test_bugCR-D-13_fatal_track.log`.

```
=== overflow, 1 MB stacks (the JVM's default on Linux x64), 900 levels (Jackson's default limit: 1000)
track("no-such-event"), which Optimizely refuses with an ordinary exception
  [...]
  control ok      the member after an ordinary exception receives the event
track("purchase", value 99.99, a cart nested 900 deep), then the same call again, twice
  raised at java.base/java.util.HashMap$EntrySpliterator.<init>(HashMap.java:1828) (6249 frames), through:
    zio.openfeature.optimizely.ContextTransformer$.eventTags(ContextTransformer.scala:43)
    zio.openfeature.optimizely.OptimizelyFeatureProvider.track(OptimizelyFeatureProvider.scala:470)
    zio.openfeature.internal.LongAwareMultiProvider.track$$anonfun$1(LongAwareMultiProvider.scala:212)
    zio.openfeature.internal.LongAwareMultiProvider.onEveryChild$$anonfun$1$$anonfun$1(LongAwareMultiProvider.scala:217)
    [...]
  the call failed with ProviderError(java.lang.StackOverflowError)
  the call failed with ProviderError(java.lang.StackOverflowError)
  the call failed with ProviderError(java.lang.StackOverflowError)
  healthy received List()
  control ok      the application survives, and gets the documented typed error
  promise BROKEN  the member after the overflow receives the event
track("purchase", value 5.0, no cart) afterwards
  the call succeeded; Optimizely sent 1 conversion(s); healthy received List(purchase 5.0)
  control ok      the chain still works, and nothing has delivered the lost event late
the same nested event with the members the other way round, [healthy, Optimizely]
  the call failed with ProviderError(java.lang.StackOverflowError); healthy received List(purchase 99.99)
  control ok      healthy can record that event: only its place in the chain decides

[...]
=== linkage, the vendor's client missing from the class path
track("purchase", value 99.99), three times
  [...]
  the call failed with ProviderError(java.lang.NoClassDefFoundError: vendor/analytics/AnalyticsClient)
  [...]
  Optimizely, the second member, sent 0 conversion(s)
  control ok      the chain serves flags before and after
  control ok      every call failed with the JVM's own NoClassDefFoundError
  promise BROKEN  the member after the broken one receives all three events

=== linkage control, the vendor's client on the class path
  [...]
  Optimizely, the second member, sent 3 conversion(s)
  promise KEPT    the member after the broken one receives all three events

=== lost-first, 1 MB stacks, 900 levels
track("purchase", nested cart): the first member does not know the event, the second overflows
  the call failed with ProviderError(java.lang.StackOverflowError); healthy, the third member, received List()
  promise BROKEN  the call fails with the first member's error
  promise BROKEN  and carries the second member's as suppressed
  promise BROKEN  the third member receives the event

=== interrupt
client.track("purchase") on an executor's thread, then executor.shutdownNow()
  the call threw java.lang.InterruptedException; healthy received List()
  control ok      the member's wait on its queue was interrupted
  promise BROKEN  the member after the interrupted one receives the event

RESULT: every run behaved as expected (the promise is broken)
```

The failing members in the linkage and interrupt runs were written for the test. The JVM itself raised every error; none is thrown by hand.

| Check | Result |
|---|---|
| Overflow with 2 MB stacks, 2000 levels | Same loss as with 1 MB |
| `--fix`: same runs with only the catch at `:217` widened, on a copy | Every promise KEPT |
| `--repeat 10`: overflow (1 MB and 2 MB) and linkage in fresh JVMs | 30 of 30 reproduce |
| `--spec`: existing `LongAwareMultiProviderSpec` | 36 of 36 pass on both versions, so it misses this case |

## Recommendation

Collect these errors in `onEveryChild` as well, and let other `VirtualMachineError`s propagate. This is the version tested by `--fix`:

```scala
private def onEveryChild(call: OFFeatureProvider => Unit): Unit =
  rethrowFirst(children.asScala.toList.flatMap(child => failureOf(call(child))))

private def failureOf(call: => Unit): Option[Throwable] =
  try { call; None }
  catch {
    case e @ (_: StackOverflowError | _: LinkageError | _: InterruptedException) => Some(e)
    case scala.util.control.NonFatal(e)                                          => Some(e)
  }
```

- **To decide:** whether an interrupted call should still reach the remaining members. The tested version continues and rethrows at the end.
- **Tests:** add members that throw a `StackOverflowError` and a `LinkageError` to the `track` suite of `LongAwareMultiProviderSpec`.
- **Alternative:** if PR #553's behaviour is the intended one, document the exception in `docs/tracking.md:32-33`, `FeatureFlags.scala:949-950` and the comment at `:214-215`.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0: public API only, unmodified code.
2. **Level 2/3 call sequence:** not applicable; there was no injection and no source patch.
3. **Who observes the wrong outcome?**
   - The member after the failing one: `OptimizelyFeatureProvider.track` (`optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala:456`) is never called and sends 0 of 3 conversions.
   - The application calling `FeatureFlags.track` (`FeatureFlagsLive.scala:1312-1320`), which the documentation tells that the others have the event.
4. **Is it permanent?** Yes. Nothing queues or resends the event, and repeating the call fails at the same member. Later events arrive; the lost one never does.

## Notes

- **Separate defect, needs its own finding:** an attribute nested deeper still (1500 levels at 1 MB) overflows the library's own `TrackingConverter`. That call sits outside the guard (`FeatureFlagsLive.scala:1308`), so the JVM exits with code 255, even with a single provider.
- **Not run:** the project's sbt build, full test suite, scalafmt and Scala 2.13.
