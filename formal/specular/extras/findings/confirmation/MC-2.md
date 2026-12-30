# MC-2

Status: REPRODUCED
Run: zof-extras-1

## Description

Each `HoconProvider` getter reads `configRef` twice: once in `present` (`hasPath`), then again for the typed read. If `reload()` stores a new config in between, one evaluation uses two configs.

When the flag's parent block has become a scalar in the new config, the typed read throws `ConfigException.WrongType` for the parent. `typedRead` turns that into `TYPE_MISMATCH`. The old config alone gives the value and the new one alone gives `FLAG_NOT_FOUND`, so the answer belongs to neither.

## Trigger scenario

1. The file holds `feature-flags { settings { timeout = 30 } }`, and request threads read `settings.timeout`.
2. The file changes to `feature-flags { settings = 5 }` and the application calls `reload()`.
3. A request thread has just found the key in the old config (`present` is true).
4. `reload()` stores the new config (:221).
5. The same thread reads the value from the new config and gets `TYPE_MISMATCH`.

This is the counterexample's order: `EvalPresent` on version 0, file change, load, `Install`, `EvalRead`.

## Developer intent

- **An absent key must be `FLAG_NOT_FOUND` so a chain moves on:** stated at `HoconProvider.scala:102-106`, in `docs/extras.md` and in #355.
- **A chain that stops on another error for a key HOCON does not hold was fixed as a bug:** #643.
- **The expected behaviour is written down in #1085:** "the answer comes wholly from one config (the old value, the new value or FLAG_NOT_FOUND)".
- **The same kind of mix was fixed in core:** #1160 and #1161, fixed by #1180.
- **No documentation or test accepts the mixed answer.** No existing test overlaps an evaluation with `reload()`.

**Prior reports:** none.
- I searched issues and PRs in every state, including those merged or closed up to 2026-12-29, and the 6 commits after the pinned SHA. `main` still has both reads.
- The closest match is #1085, the open task for this modelling run. It names the two reads and suspects a `GENERAL` answer from `ConfigException.Missing`. It says "Nothing is broken" and does not mention this symptom.

## Reproduction result

The bug showed in 3 of 3 runs at Level 0, on unmodified code at `f5621196`: public API only, no hooks, no sleeps. Four fibers evaluate without a pause during 5000 reloads.

Command: `bash repro/test_bugMC-2_hocon_reload_type_mismatch.sh`

Run 1, long lines and repeated messages left out:

```
tree: f5621196ce3d0a6a8e4ec08432adf559a6006c52
changes to main code: 0
    + old config only: every getter answers its value
    + new config only: every getter answers FLAG_NOT_FOUND
[MC-2] old only, firstMatch: int=30: 24829, intOrDefault=30: 24829
[MC-2] new only, firstMatch: int=99: 46506, intOrDefault=99: 46506
[MC-2] old and new in turn, firstSuccessful: int=30: 33191, int=99: 33658, intOrDefault=30: 33133, intOrDefault=99: 33716
[MC-2] old and new in turn, getters: boolean FLAG_NOT_FOUND: 1914106, boolean STATIC: 1040000, boolean TYPE_MISMATCH: 280, double FLAG_NOT_FOUND: 1914157, double STATIC: 1040029, double TYPE_MISMATCH: 200, integer FLAG_NOT_FOUND: 1914163, integer STATIC: 1039919, integer TYPE_MISMATCH: 304, long FLAG_NOT_FOUND: 1914225, long STATIC: 1039963, long TYPE_MISMATCH: 198, object FLAG_NOT_FOUND: 1914166, object STATIC: 1039959, object TYPE_MISMATCH: 261, string FLAG_NOT_FOUND: 1914177, string STATIC: 1039990, string TYPE_MISMATCH: 219
[MC-2]     integer TYPE_MISMATCH: Flag 'settings.timeout': $TMPDIR/mc-216330252044199101547/application.conf: 1: settings has type NUMBER rather than OBJECT
    - every getter answers its value or FLAG_NOT_FOUND
[MC-2] old and new in turn, firstMatch: int=30: 31304, int=99: 32023, int=TypeMismatch: 25, intOrDefault=-1: 29, intOrDefault=30: 31414, intOrDefault=99: 31909
    - a firstMatch chain gives HOCON's value or the next provider's
5 tests passed. 2 tests failed. 0 tests ignored.
== MC-2 reproduced
```

- **Lines that show the bug:** the `TYPE_MISMATCH` counts for all six getters, and `int=TypeMismatch: 25` with `intOrDefault=-1: 29` in the chain. Only 30 (HOCON) or 99 (next provider) is correct there; `-1` is the call site's default.
- **Right mechanism:** the message names the scalar parent in the new file. The typed read is reached only if `present` was true, which only the old config gives.
- **Cause confirmed:** with `configRef` read once per evaluation (`control-one-read.patch`, in a separate clone), all 7 tests pass under the same load with no mismatch.
- **Why Low:** it needs a block replaced by a scalar and an evaluation inside a very short window. Even with four clients reading without a pause, the chain gave 1.3 to 2.2 wrong answers per 100 such reloads. Each one affects a single call, and the next evaluation is right.

Checklist:
1. **Level 0 or 1 alone:** yes, Level 0.
2. **Injected state:** not applicable; nothing was injected or patched.
3. **Consumer that sees the wrong outcome:**
   - The SDK's `FirstMatchStrategy`, the default strategy (`core/src/main/scala/zio/openfeature/MultiProviderStrategy.scala:56`), stops and never asks the next provider.
   - The application's `FeatureFlags.int` then fails with `TypeMismatch` (`core/src/main/scala/zio/openfeature/internal/Evaluator.scala:498-516`, :632).
   - `intOrDefault` returns `-1` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:153-165`, :181).
4. **Permanent or masked:** the wrong answer is final for the call that got it, because nothing evaluates again. The provider's own state is not damaged. A `firstSuccessful` chain does mask it (0 wrong answers in three runs), but the default `firstMatch` does not.

## Recommendation

Read `configRef` once per evaluation and pass that `Config` to both `present` and the typed read. `confirmation/MC-2/control-one-read.patch` does this with one private helper for all six getters and removes the `config` method that re-reads the reference.

With the patch, 38 tests in the four related extras suites pass and `extras` compiles on Scala 2.13 and 3. By construction it should also rule out the `ConfigException.Missing` variant of the same double read, which I did not test here.

The reproduction spec can become the regression test in `HoconProviderSpec`'s `reload` suite.

In the two control logs the temporary clone's path is replaced with `<clone>`. The worktree and `source/` are clean, and `issue.json` passes validation.
