# MC-5

Status: REPRODUCED
Run: zof-extras-1

# MC-5: a `reload()` begun after a property change can succeed with the old value

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:235
- **Severity**: Medium, as filed. The wrong value is silent and stays, but the trigger window is only about 0.1 ms.

## Description

`HoconProvider.reload()` calls `ConfigFactory.invalidateCaches()` with no lock. Typesafe Config 1.4.10 copies the system properties under their lock (`ConfigImpl.java:300-314`). After releasing it, the library stores the copy for the whole JVM without checking for a newer one (`ConfigImpl.java:341`).

An earlier `reload()` can therefore store its older copy over a later one's. The later call then loads the old override, installs it and succeeds, with `getState` still `READY`.

## Trigger scenario

1. `reload()` 1 copies the properties and has not stored the copy yet.
2. A property that overrides a flag changes.
3. `reload()` 2 begins, copies the new value and stores it.
4. `reload()` 1 stores its older copy.
5. `reload()` 2 loads with the older copy, installs the old value and succeeds.

The two calls can be on one provider or on two, because the stored copy belongs to the JVM. `reload()` is public and documented (`docs/extras.md:75-80`), and nothing says that calls must not overlap.

## Developer intent

- **The project expects the change to be seen.** `HoconProviderSpec.scala:204-217` changes an overriding property from 10 to 20, calls `reload()` and asserts 20.
- **Stale config with `READY` has counted as a defect before.** [PR #108](https://github.com/EtaCassiopeia/zio-openfeature/pull/108) fixed exactly that for a reload whose load throws. Here the load succeeds.
- **The library's authors knew the method is not thread-safe.** In [lightbend/config#43](https://github.com/lightbend/config/issues/43) a maintainer says so. A contributor there accepts old data only for a reader "who did not explicitly request a refresh"; this caller did request one.
- **Prior reports:** none found. I searched issues and PRs, including recently merged ones, in both repositories, plus the web. [lightbend/config#9](https://github.com/lightbend/config/issues/9) looks similar, but it was tests disturbing each other's global state. Upstream `main` has not changed `HoconProvider.scala` since the tested commit.

## Reproduction result

**PASS: the bug triggered at level 0**, on the unmodified tree, using public calls only.

Command: `repro/test_bugMC-5_stale_property_copy.sh`, (exit code 0, 23 s). Output:

```
tree: f5621196ce3d0a6a8e4ec08432adf559a6006c52, modified files: 0
=== level 0: public calls only (exit 0)
+ MC-5, level 0: public calls only
  round 4: property=4, both reload() calls succeeded, flag=3, 200 ms later=3, state=READY, library copy=3
  round 10: property=10, both reload() calls succeeded, flag=9, 200 ms later=9, state=READY, library copy=9
  round 12: property=12, both reload() calls succeeded, flag=11, 200 ms later=11, state=READY, library copy=11
  20000 rounds: Tally(2455,350,3,3,3)
  + reload() begun after the change succeeds and FeatureFlags keeps serving the old value
  round 18: property=18, both reload() calls succeeded, flag=17, 200 ms later=17, state=READY, library copy=17
  round 33: property=33, both reload() calls succeeded, flag=32, 200 ms later=32, state=READY, library copy=32
  round 85: property=85, both reload() calls succeeded, flag=84, 200 ms later=84, state=READY, library copy=84
  20000 rounds: Tally(1913,140,3,3,3)
  + reload() does so too when the call it overlaps belongs to another HoconProvider
  20000 rounds: Tally(0,0,0,0,0)
  + control: the same calls behind one lock never serve an old value
3 tests passed. 0 tests failed. 0 tests ignored.
Executed in 11 s 951 ms
=== counterexample order (exit 0)
+ MC-5 in the counterexample's order, on unmodified code
  reload-1 copied the system properties: max-items=10
  state 2: reload-1 holds a copy it has not published
  state 3: the property is now 20 (and the file is at revision 2)
  reload-2 copied the system properties: max-items=20
  states 4 and 5: reload-2 copied and published; library copy=20
  state 6: reload-1 published last; library copy=10
  states 7 to 12: reload-2 ended with Success(()); max-items=10, revision=2, state=READY
  both done, 2 s later: property=20, max-items=10, ConfigFactory.load() elsewhere in the JVM=10
  one more reload() on its own: max-items=20
  + reload() begun after the change loads and installs the old value, and it stays
  reload-1 copied the system properties: max-items=10
  reload-1 holds an old copy, the property is now 20, reload-2 waits for the lock
  reload-2 copied the system properties: max-items=20
  both done: max-items=20, library copy=20
  + control: the same schedule with the two calls behind one lock serves the new value
2 tests passed. 0 tests failed. 0 tests ignored.
Executed in 2 s 334 ms
```

**What shows the bug:** in each `round` line the flag is one behind the property although both calls succeeded. The correct answer is the property's current value.

**How to read the tallies:**
- The second number counts rounds where the older copy was stored last.
- The two-provider case (140 of 20,000) isolates this finding, because only the later call writes that provider's config.
- With one provider (350), some rounds may be the first call installing its own old load last.
- The first number also includes rounds caused by a different mechanism, which I did not count here.

**It is the right bug:** the second spec holds the threads in the counterexample's order and ends in the same violation of `ReloadSeesChange`. `revision=2` proves that the second call installed its own fresh load. The holds only affect timing: a slow stderr with the library's `config.trace=loads`, and a wait at the class loader lookup.

**How often:** the second caller arrives at a random moment within 0.15 ms of the first. Across four runs the two-provider case hit 70 to 1,111 rounds of 20,000. In earlier trials without the random arrival, two plain fibers on one provider hit 25 of 37,957 and 5 of 152,857 rounds.

## Recommendation

Run the whole `reload()` under one permit shared by every `HoconProvider`:

```scala
def reload(): Task[Unit] =
  HoconProvider.reloading.withPermit(/* the current body */)

// in the companion object
private val reloading: Semaphore = Unsafe.unsafe(implicit u => Semaphore.unsafe.make(1))
```

A lock per instance is not enough, as the two-provider case shows. I tested this on a patched copy outside the tree: 0 old values in all three 20,000-round cases, and the counterexample's order could no longer be forced. I did not run the project's full test suite against it.

The permit does not cover other code in the JVM that calls `ConfigFactory.invalidateCaches()` itself, which is worth a line in the docs.

## Checklist

1. **Did level 0 or 1 alone trigger it?** Yes, level 0.
2. **Level 2 or 3 pre-condition:** not applicable; no state was injected and no source was patched.
3. **Which real consumer sees the wrong outcome?** An application reading a flag through `FeatureFlags.int`, which goes through `ClientEvaluator.scala:186` to `HoconProvider.scala:138-146`. In round 4 it got 3 while the property was 4.
4. **Permanent or masked?** It stays until the application calls `reload()` again. It was unchanged 2 s after both calls had ended; the provider has no timer and sends no event on a reload. An application that reloads on a timer gets the right value at its next run.

I did not open `spec/instrumentation-spec.md`, because the spec files were off limits; the way to hold the threads comes from the library's source. `investigation.md`, `repro-output.log` and `issue.json` (validated) are in the finding directory.
