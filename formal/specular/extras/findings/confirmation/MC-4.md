# MC-4

Status: REPRODUCED
Run: zof-extras-1

# MC-4: `reload()` begun after a change succeeds with the old content

- **Source**: MC
- **Novelty**: NEW. I searched this repo's issues and PRs (including recent merges) and `lightbend/config`, and found no report of this mechanism. The closest is `lightbend/config#190`, a similar symptom that was never diagnosed or reproduced. `main` still has the same line.
- **Status**: REPRODUCED at Level 0
- **Severity**: High (as filed); it needs another config load to be running
- **Location**: `extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:235`

## Description
`reload()` calls `ConfigFactory.invalidateCaches()` and then the cached `ConfigFactory.load()`. `invalidateCaches()` empties nothing; it only publishes a new copy of the system properties.

A load that is already running re-enters the cache for `reference.conf` and adopts that copy (`ConfigImpl.java:57-61`, reached from `:437` and `:442`). It then stores the file it parsed before the change under the new copy, and the later `reload()` is given that entry.

The exposed window runs from the running load's file read to the end of its `reference.conf` handling.

## Trigger scenario
1. A flag file is written and `reload()` is called; it reads the file.
2. The file is written again and `reload()` is called again, while the first is still running.
3. Both succeed and `getState` is READY, but the first version stays in service.

The running load can also be another provider's `reload()` or the application's own `invalidateCaches()` and `load()`.

## Developer intent
- **Scaladoc (`:228-230`):** "on-disk/classpath changes are picked up".
- **`docs/extras.md:75-76`:** callers are told to "check `reload()`'s result", which here reports success.
- **Overlapping calls:** no documented limit and no test. Line 235 comes from PR #301, which doesn't mention them.

## Reproduction result
**PASS (bug triggered).** Command: `repro/test_bugMC-4_hocon_reload_joins_running_load.sh`, on unmodified `f5621196`. Excerpt; the full output is in `confirmation/MC-4/repro.log`:

```
MC-4 | BUG a file written twice, reload() on each write: the last version is served: 400 rounds, 330 stale from the cache, 0 stale otherwise
MC-4 |   first: file 10, every reload() succeeded, FeatureFlags serves 9, ConfigFactory.load() gives 9; getState READY; 1 s later still 9; after one more reload() 10
MC-4 | BUG reload() beside another provider's reload() picks the change up: 400 rounds, 397 stale from the cache, 0 stale otherwise
MC-4 | BUG reload() beside the application's own load picks the change up: 400 rounds, 400 stale from the cache, 0 stale otherwise
MC-4 | CONTROL the same versions with no overlap: 400 rounds, 0 stale from the cache, 0 stale otherwise
MC-4 | l1 = reload() of the same provider
MC-4 |   state 7      the file now says version 1, the property says banner new
MC-4 |   states 10-13 l1 succeeded: true, l2 succeeded: true, getState READY
MC-4 |   FeatureFlags serves version 0, banner old; 1 s later version 0
MC-4 |   ConfigFactory.load() gives version 0, a HoconProvider built now serves 0
BUG tests red: 5 of 5, CONTROL tests green: 4 of 4
PASS: MC-4 reproduced
```

- **Expected:** the last version written, as in the no-overlap control.
- **Match with the counterexample:** a Level 1 run follows its states 2-13 in order, holding the first load at its `reference.conf` lookup. I added it to match the trace and to cover the property case, not because Level 0 failed.
- **Rates:** they apply only when loads overlap, and are not a production likelihood. In side runs, a 3-flag file lost the last write in 86-161 of 400 rounds, and a 3000-flag file in 399-400.
- **Changed property:** this half rests on the Level 1 run. The Level 0 misses (69 of 3000) are just as frequent without the cached entry (74 of 3000). They come from a second library race, where an older property copy is stored last (`ConfigImpl.java:338-342`).

### Checklist
1. **Level 0 or 1 alone?** Yes, Level 0: public API, no hold points.
2. **Injected state?** None; Levels 2 and 3 were not used.
3. **Who sees it?** The application calling `FeatureFlags.int` (`ClientEvaluator.scala:186`, then the SDK, then `HoconProvider.scala:138-146`). The caller of `reload()` (`:216`) is told it succeeded.
4. **Permanent?** Yes, until someone calls `reload()` again. Nothing in the library re-reads the file. An application that reloads periodically would recover at its next reload.

## Recommendation
Build the reloaded config from parts the JVM doesn't share, and run one `reload()` at a time per provider:

```scala
ConfigFactory.invalidateCaches() // for reference.conf
extract(
  ConfigFactory.parseProperties(System.getProperties)
    .withFallback(ConfigFactory.defaultApplication())
    .withFallback(ConfigFactory.defaultReferenceUnresolved())
    .resolve()
)
```

This missed no change in any control. Smaller fixes are not enough:
- **A lock alone:** the application's own load still made `reload()` stale in 400 of 400 rounds, with only one `reload()` running.
- **`ConfigFactory.load(ConfigFactory.defaultApplication())` alone:** it missed 74 of 3000 property changes. It also lost 157 of 2000 double writes, because the older reload was installed last.

Two limits remain:
- **Environment overrides:** the fix must still apply `systemEnvironmentOverrides()` when `config.override_with_env_vars` is set. I did not test that.
- **Rest of the JVM:** `ConfigFactory.load()` can still return old content to other code, and to a `HoconProvider` built later. Only Typesafe Config can fix that.

The Level 1 tests are deterministic and could move into the `reload` suite of `HoconProviderSpec`.

## Notes
- `issue.json` validates, and the worktree's tracked files are unmodified.
- I did not open the spec files, including the `instrumentation-spec.md` section the finding points to; I worked out the hold point from the library source.
