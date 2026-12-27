# CR-D-7

Status: REPRODUCED
Run: zof-evaluation-1

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/Hook.scala:203-206
- **Severity**: Low (filed as Medium)
- **Reproduction test**: `repro/test_bugCR-D-7_dynamic_type_filter.sh` (runs the `.scala` file next to it), reproduced at Level 0

## Description

`FeatureHook.compose` asks every hook for its `supportedFlagTypes` again at each stage (`Hook.scala:203-206`). The pipeline asks only once, at the start of the evaluation (`internal/HookPipeline.scala:34`). If a hook's set changes in between, its `before` runs but its `after` or `error` and its `finallyAfter` do not. Whatever `before` acquired is never released.

The reverse also happens for a hook inside a `FeatureHook.compose(...)` that the application registered. Adding the type during the call makes `after` and `finallyAfter` run without `before`.

Severity is Low because the hook has to change its own set while evaluations run. Every hook in this repository has a fixed set, and I found no public hook that changes it. Flag values and other hooks are not affected.

## Trigger scenario

1. An application registers an audit hook with `addHook`. Its `supportedFlagTypes` returns the types an operator has switched on.
2. A boolean evaluation starts. The hook supports `Boolean`, so `before` runs and adds 1 to the hook's in-flight gauge.
3. While the provider call is in flight, the operator switches `Boolean` off. The window is the whole provider call.
4. The provider answers. `after` and `finallyAfter` read the set again and skip the hook, so the gauge never comes back down.

## Developer intent

**The documentation promises paired stages.**
- `docs/hooks.md:21` says `finallyAfter` runs "always, last".
- `docs/hooks.md:137` defines the filter per evaluation: "A hook runs only for evaluations whose type is in its `supportedFlagTypes`".
- The expected behaviour for this review (Q3, also in #1082) is that a hook whose `before` ran gets exactly one `finallyAfter`.
- Nothing says the set must stay the same.

**The per-stage filter is deliberate, but it was not meant to drop a hook mid-evaluation.** It came with #61. `CHANGELOG.md:2591-2592` keeps it because "the pre-filter already makes it a no-op". That is only true while no hook changes its set.

**The Java SDK reads its filter once per evaluation.** The scaladoc at `Hook.scala:148-150` says this filter matches the Java SDK's.

**Evidence the other way:** the Python and PHP SDKs also ask again at each stage, and the OpenFeature specification has no rule on type filters.

**Prior reports:** I searched upstream issues and PRs, open and closed, including recent merges, and found no report of this. The nearest is #252 / PR #291, which discusses the same lines only as redundant work.

## Reproduction result

```
JAVA_HOME=<JDK 21.0.5> bash .specular-output/repro/test_bugCR-D-7_dynamic_type_filter.sh
```

The test uses only public API and no source changes. It reproduced in 4 of 4 runs, three of them logged. Excerpt from `repro/CR-D-7.log`:

```
local changes to main code: 0
[CR-D-7] L0 load, one filter change per round: gauge after each round = 16, 29, 45, 57, 72, 85, 101, 114, 130, 144
[CR-D-7] L0 load: before ran 1103 times, finallyAfter 959 times
[CR-D-7] L0 one fiber: served 'Boolean', stages = before after, gauge = 1
[CR-D-7] L1 Answer      documented = before after finallyAfter   observed = before                      gauge = 1
[CR-D-7] L1 ErrorCode   documented = before error finallyAfter   observed = before                      gauge = 1
[CR-D-7] L1 TimedOut    documented = before error finallyAfter   observed = before                      gauge = 1
[CR-D-7] L1 Interrupted documented = before finallyAfter         observed = before                      gauge = 1
[CR-D-7] L1 reverse, inside FeatureHook.compose: stages = after finallyAfter
[CR-D-7] L1 metrics: the evaluation took at least 261 ms; FeatureHook.metrics reported [0 ns]
[CR-D-7] control, clearHooks under load: gauge after each round = 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
[CR-D-7] control Answer      constant filter = before after finallyAfter   clearHooks = before after finallyAfter
[CR-D-7] control Answer      Java SDK hook, filter emptied during the call = before after finallyAfter
[CR-D-7] one evaluation read supportedFlagTypes 4 times:
[CR-D-7]   HookPipeline.scala:34
[CR-D-7]   Hook.scala:205 < Hook.scala:210
[CR-D-7]   Hook.scala:205 < Hook.scala:219
[CR-D-7]   Hook.scala:205 < Hook.scala:229
4 tests passed. 5 tests failed. 0 tests ignored.
contract tests: 5 failed, 0 passed; controls: 0 failed, 3 passed
RESULT: CR-D-7 reproduced
```

- **Bug lines:** the `L0` and `L1` lines. The gauge is read when nothing is in flight, so it should be 0 every time.
- **Controls:** a constant filter, `clearHooks` at the same moment, and a Java SDK hook with the same switch all keep every stage.
- **Cause check:** I temporarily made `compose` decide once per evaluation, and all 5 contract tests passed. The patch is reverted and the worktree is clean.

### Checklist

1. **Level 0 or 1 alone?** Yes, Level 0 alone. It happens under ordinary load (16 fibers, a provider answering in 2 ms). It also happens on one fiber with no race, when the hook's own `after` applies a flag value that changes its set.
2. **Injected state?** Not applicable; Levels 2 and 3 were not used. The sequence is `FeatureFlags.fromProvider` → `addHook(hook)` → `ff.boolean("flag", false)` → the hook's set changes during the provider call → the provider answers.
3. **Who observes it?**
   - The application's hook, which is skipped at `Hook.scala:229` (called from `HookPipeline.scala:146`).
   - The callback given to `FeatureHook.metrics` (`Hook.scala:384-396`), which got 0 ns for an evaluation of at least 261 ms. In that test the metrics hook sits behind a user-written filter inside a registered composite.
4. **Permanent?** Yes. Nothing runs the skipped stage later. The gauge stood at 144 after ten changes with nothing in flight.

## Recommendation

Decide which hooks apply once per evaluation inside `compose`, and keep that list in the evaluation's `HookData`, where the per-hook slots already live. This also covers composites that applications register, which the pre-filter does not reach.

`confirmation/CR-D-7/fix-control.patch` does this in one method. The existing hook specs pass with it (112 in core, 124 in testkit). The full test suite, scalafmt and the Scala 2.13 build have not been run on it. Add a case with a changing filter to `HookOrderPropertySpec`.

The alternative is to document that the set must not change during an evaluation. That is weaker, because the pairing would then depend on every hook author.

`confirmation/CR-D-7/issue.json` is written and validates.
