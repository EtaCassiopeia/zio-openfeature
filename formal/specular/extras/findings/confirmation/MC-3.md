# MC-3

Status: REPRODUCED
Run: zof-extras-1

## Description

`HoconProvider.reload()` loads the config (`HoconProvider.scala:217-218`) and stores it in `configRef` (`:221`) as two separate steps. The store is unconditional, and no lock covers both steps.

If one `reload()` pauses between them while the file changes and a second `reload()` runs, the first then stores the old config over the new one. Both calls succeed and `getState` is READY. Every flag read then comes from the older file until somebody reloads again.

## Trigger scenario

An operator switches a feature off while an earlier reload is still running:

1. The first `reload()` reads `new-checkout = true` and pauses before its store.
2. The file changes to `new-checkout = false`.
3. A second `reload()` loads and stores the new file and succeeds. The feature is off.
4. The first `reload()` continues, stores the old config and succeeds. The feature is on again, although the file says off.

The pause needs no fault. ZIO makes a fiber yield after 10,240 steps, and that yield can fall between the load and the store; a preempted thread can stop there too. The calls overlap when two saves close together each trigger a reload, or when a periodic refresh meets a manual one.

This is the counterexample's order: first load (states 2-8), file change (12), second load and store (13-17), older store (18). One difference: in the counterexample the second `reload()` already holds the library's lock when the file changes (9-11). In the test it starts after the change, as in the recorded trace.

## Developer intent

- **No documented limit:** neither the Scaladoc (`:209-215`) nor `docs/extras.md:75-76` asks for one `reload()` at a time. The commits that shaped the method (#107, #301) don't mention concurrent calls. The two existing `reload` tests (`HoconProviderSpec.scala:190-218`) never overlap two calls.
- **Stated expectation:** issue #1085, the open modelling task behind this run, expects that "`configRef` is never older than a config an earlier-finishing reload already installed".
- **Why NEW:** #1085 only asks this as a question ("Nothing is broken") and reports no defect.
    - I searched issues and PRs in any state for `reload`, `HoconProvider`, `HOCON`, `configRef`, `stale config`, `invalidateCaches`, `overlapping` and `ConfigFactory`. I also checked the titles of the 60 most recent PRs and 80 most recent issues.
    - The closest other hit is #260 (fixed by #301), where `reload()` ignored its path.
    - Upstream `main` still has the same `reload()`.

## Reproduction result

**PASS**: triggered at Level 0, and on demand at Level 1, on unmodified code.

Command: `JAVA_HOME=<JDK 21> .specular-output/repro/test_bugMC-3_older_reload_wins.sh`

```
source: confirmation/MC-3/worktree
        f5621196ce3d0a6a8e4ec08432adf559a6006c52, unmodified
java:   openjdk version "21.0.5" 2024-10-15 LTS
logs:   confirmation/MC-3/run/official
== level0
>  CPUs seen by the JVM: 1, time budget: 40 s
>  round 64: the file has max-items = 130, served right after that caller's reload(). Once the other reload() had finished too: 129, and 200 ms later: 129 (getState READY)
>  round 4481: the file has max-items = 8964, served right after that caller's reload(). Once the other reload() had finished too: 8963, and 200 ms later: 8963 (getState READY)
>  round 7685: the file has max-items = 15372, served right after that caller's reload(). Once the other reload() had finished too: 15371, and 200 ms later: 15371 (getState READY)
>  round 8552: the file has max-items = 17106, served right after that caller's reload(). Once the other reload() had finished too: 17105, and 200 ms later: 17105 (getState READY)
>  round 10329: the file has max-items = 20660, served right after that caller's reload(). Once the other reload() had finished too: 20659, and 200 ms later: 20659 (getState READY)
>  RESULT rounds=45802 undone=17 neverServed=0
0 tests passed. 1 tests failed. 0 tests ignored.
== control0
>  CPUs seen by the JVM: 1, time budget: 40 s
>  RESULT rounds=46926 undone=0 neverServed=0
1 tests passed. 0 tests failed. 0 tests ignored.
== level1
>  first reload()    loaded new-checkout = true; held before its store: true
>  the file          now has new-checkout = false
>  second reload()   finished: true; FeatureFlags.boolean = false Static
>  first reload()    released, and it succeeded
>  the next 5 s      FeatureFlags.boolean = true in 50 of 50 reads; getState READY, status Ready; the file has feature-flags { new-checkout = false }
>  another reload()  succeeded; FeatureFlags.boolean = false Static
0 tests passed. 1 tests failed. 0 tests ignored.
== control1
>  first reload()    loaded new-checkout = true; held before its store: true
>  first reload()    stored it and succeeded
>  the file          now has new-checkout = false
>  second reload()   finished: true; FeatureFlags.boolean = false Static
>  the next 5 s      FeatureFlags.boolean = true in 0 of 50 reads; getState READY, status Ready; the file has feature-flags { new-checkout = false }
>  another reload()  succeeded; FeatureFlags.boolean = false Static
1 tests passed. 0 tests failed. 0 tests ignored.
level 0:   17 of 45802 rounds ended with the older config over the newer one
control 0: 0 of 46926
level 1:   50 of 50 reads wrong after both reloads succeeded
control 1: 0 of 50
MC-3 TRIGGERED at level 0 and at level 1; both controls held
```

The tests assert the correct behaviour, so the two "level" tests fail on this code and the controls pass.

- **Level 0:** two callers each do other ZIO work, save the file and call `reload()`, with no hook, latch or sleep. The JVM is limited to one CPU, as in a one-CPU container. The `round` and `RESULT` lines show the bug: the newer value was served, then the older one replaced it.
- **Level 1:** this only adds timing. A ZIO supervisor holds the first `reload()` after its load. I worked out this hold myself and did not open `spec/instrumentation-spec.md`, because the task excludes the spec files.
- **Cause of the pause:** with exactly 10,228, 10,229 or 10,230 ZIO steps before the first caller's save, 20 of 20 rounds went wrong. None of the other 158 values tried between 10,100 and 10,260 did.
- **Likelihood:** rare. On one CPU, the caller's fiber must have run about 10,230 steps since it last suspended. On ten CPUs it happened once in 71,262 rounds over two runs.

**A separate problem showed up on ten CPUs.** In 1,618 of 28,797 rounds the last caller's own `reload()` succeeded but already served an older value. The newer config was never seen installed, so I kept these rounds out of the MC-3 counts (`neverServed`). I did not investigate the cause. The related findings MC-4 to MC-6 may cover it, and it is far more frequent than MC-3, so check that one of them does.

## Recommendation

Run the load and the store under one permit per provider:

```scala
private val oneReload = Unsafe.unsafe(implicit u => Semaphore.unsafe.make(1))

def reload(): Task[Unit] =
  oneReload.withPermit {
    ZIO.attempt(reloadSource()).tapBoth(/* unchanged */).unit
  }
```

I tested this on a copy of the provider:

| Test with the fix | Wrong results |
|---|---|
| Level 0, one CPU | 0 of 17,362 rounds |
| Level 0, ten CPUs | 0 of 27,422 rounds |
| Level 1 | 0 of 50 reads |

The separate ten-CPU problem did not occur with the fix either. I tested one provider only; several providers in one JVM still share Typesafe Config's cache.

Numbering the calls and dropping stores from lower numbers would not be enough, because a call that started earlier can read the file later. Until this is fixed, callers should run one `reload()` at a time.

Evidence is in `confirmation/MC-3/`: `investigation.md`, `reproduction.log`, `yield-sweep.log` and `fix-check.log`. `issue.json` is written and passes `specular findings validate`.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes. Level 0 did, through the public API with no timing help. Level 1 does it on demand.
2. **Injected pre-condition?** Not applicable; no state injection and no source patch was used.
3. **Which real consumer observes the wrong outcome?** An application's flag read.
    - Level 0 reads through `FeatureFlags.int` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:114`), and Level 1 through `booleanDetails` (`:41`).
    - Both go through `ClientEvaluator.scala:186` and `:153` to `HoconProvider.scala:138-146` and `:118-126`, which read `configRef` at `:38`.
    - The repository never calls `reload()` outside tests and a docs snippet, so the overlapping callers are application code.
4. **Is the bad state permanent?** Yes, until somebody calls `reload()` again. All 50 reads over 5 s were wrong while the provider reported READY. Nothing in the library re-reads the config, and `HoconProvider` cannot send events. An application that reloads periodically would recover at its next reload.
