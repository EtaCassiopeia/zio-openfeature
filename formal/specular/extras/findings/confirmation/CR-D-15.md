# CR-D-15

Status: REPRODUCED
Run: zof-extras-1

# CR-D-15: `reload()` blocks a worker of ZIO's default executor while it loads

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:217-218

Novelty was checked on 2026-12-29 with 18 issue and PR queries (open and closed), the titles of the 40 latest issues and 40 latest PRs, and discussions. None reports this mechanism at this site. The file on `main` (06992e75) is identical to the pinned one, and no open PR touches it.

## Description
`HoconProvider.reload()` wraps a blocking config load in `ZIO.attempt`, so the load runs on a worker of ZIO's default executor. That executor has one worker per CPU, and ZIO 2.1.27 creates it with `autoBlocking = false`, so nothing replaces a stuck worker.

When as many loads are in progress as there are CPUs, every other fiber stops until a load ends. On a 1-CPU JVM, one `reload()` is enough. Typesafe Config sets no connect or read timeout, so a source that never answers stalls the application for good.

`fromConfig` providers are not affected, because they have nothing to re-read.

## Trigger scenario
1. An application serves flags from `HoconProvider("feature-flags")` on ZIO's default runtime.
2. Its config source becomes slow: a file on a stalled mount, or an `include url("http://…")` whose server is slow.
3. The application calls `provider.reload()`.
4. The worker running that fiber waits in the read. Any other `reload()` waits on its own worker for Typesafe Config's cache lock.
5. Once every worker is held, flag reads, timers and timeouts all stop until the load ends.

## Developer intent
- **The library's own rule:** `FeatureFlagsFactories.scala:594-601` uses `ZIO.attempt` for a call only because "there is no blocking I/O to move off the compute pool". Provider calls use `attemptBlocking` (`ProviderCalls.scala:40-44`).
- **Same shape treated as a bug before:** #186, fixed by #204, reported a wait in the testkit that "parks a **core runtime thread** (not the blocking pool)".
- **Intended use:** the design comment in #72 says the "user wires it to signal handler, HTTP endpoint, or CLI", so `reload()` runs inside live applications.
- **Not documented:** neither the Scaladoc nor `docs/extras.md:75-76` says that `reload()` blocks.

## Reproduction result
**PASS at Level 0**, so no escalation was needed. The test uses only public API and unmodified library code (worktree f5621196, 0 modified files).

Command: `timeout 5m repro/test_bugCR-D-15_reload_blocks_default_executor.sh`. It exited 0 in both runs of the final version, with all 14 scenarios as predicted.

One `reload()` on 1 CPU, source held for 3 s:
```
[02] exit 0
cpus=1 mode=plain source=url reloads=1 providers=1 held for 3000 ms
  a reload() when nothing is slow: median 1.477 ms, slowest of 15 4.17 ms
  loads in progress: 1 at the start of the window, 1 at its end
  1 x ZScheduler-Worker-N, RUNNABLE
      at java.base@21.0.5/sun.nio.ch.SocketDispatcher.read0(Native Method)
      at app//com.typesafe.config.impl.Parseable$ParseableURL.reader(Parseable.java:536)
      at app//com.typesafe.config.ConfigFactory.load(ConfigFactory.java:261)
      at app//zio.openfeature.extras.HoconProvider$.apply$$anonfun$1(HoconProvider.scala:235)
      at app//zio.openfeature.extras.HoconProvider.reload$$anonfun$1(HoconProvider.scala:218)
      at app//zio.internal.ZScheduler$$anon$3.run(ZScheduler.scala:404)
  heartbeats while held: 0 (one is due every 10 ms), longest gap 3010 ms
  flag reads completed while held: 0
  a flag read started while held, answered from memory: true after 3009 ms
  a read of the hung remote provider, evaluation timeout 1 s: failed with ProviderError(java.util.concurrent.TimeoutException: Evaluation of 'greeting' timed out after PT1S) after 3013 ms
  the last reload() call to return: () after 3007 ms
  other fibers: STALLED, expected STALLED
```
Expected behaviour, from the control: the same load through `ZIO.blocking`, which is how ZIO defines `attemptBlocking`:
```
[03] exit 0
cpus=1 mode=blocking source=url reloads=1 providers=1 held for 3000 ms
  1 x zio-default-blocking-N, RUNNABLE   (same load frames, stack omitted here)
  heartbeats while held: 222 (one is due every 10 ms), longest gap 17 ms
  flag reads completed while held: 221
  a flag read started while held, answered from memory: true after 1 ms
  a read of the hung remote provider, evaluation timeout 1 s: failed with ProviderError(java.util.concurrent.TimeoutException: Evaluation of 'greeting' timed out after PT1S) after 1011 ms
  other fibers: RUNNING, expected RUNNING
```
The lines that show the bug are the 0 heartbeats, the 0 completed flag reads, and the 1 s timeout firing after 3013 ms.

All scenarios (times in ms):

| # | CPUs | Setup | Heartbeats while held | Flag read from memory | 1 s timeout fired after |
|---|---|---|---|---|---|
| 01 | 1 | 1 `reload()`, held 15 s | 0 | 15027 | 15029 |
| 02 | 1 | 1 `reload()`, slow URL | 0 | 3009 | 3013 |
| 04 | 1 | 1 `reload()`, slow file | 0 | 3017 | 3030 |
| 06 | 2 | 2 providers; second worker `BLOCKED` on the cache lock | 0 | 3005 | 3012 |
| 08 | 10, no JVM flag | 10 `reload()` calls | 0 | 3013 | 3022 |
| 13 | 1 | caller adds `.disconnect.timeout(1.second)` | 0 | 3008 | 3019 |
| 03, 05, 07, 09, 14 | 1, 2, 10 | controls through `ZIO.blocking` | 222–226 | 0–1 | 1005–1011 |
| 10, 11 | 2, 10 | 1 `reload()`, spare workers | 223, 227 | 1 | 1006 |
| 12 | 1 | opt-in auto-blocking executor | 216 | 133 | 1009 |

**Limits**
- With a spare worker, work stealing keeps other fibers running (10, 11), so a single slow reload on a multi-CPU host goes unnoticed.
- A reload from a fast source takes about 1–3 ms.
- The 1-CPU and 2-CPU cases use `-XX:ActiveProcessorCount`; I did not run them in a real container.

### Checklist
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0. Only the config source, which is outside the library, was held.
2. **Level 2 or 3 pre-condition?** Not applicable.
3. **Which real consumer observes a wrong outcome?** Any application fiber calling `FeatureFlags.boolean` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:98`). A read answered from memory took 3–15 s. The default 1 s evaluation timeout (`FeatureFlags.scala:859`, `docs/evaluating.md:143-145`) fired only after the load ended.
4. **Permanent, or resolved or masked later?** The stall lasts exactly as long as the load, and nothing undoes the late answers. Work stealing masks it only while a worker is free. The auto-blocking executor is opt-in, and the caller's own timeout did not fire.

## Recommendation
Change `HoconProvider.scala:218` from `.attempt(reloadSource())` to `.attemptBlocking(reloadSource())`. I checked this by running the same test with `--with-fix`, which uses a patched copy and leaves the worktree alone: none of the 14 scenarios stalled, and every 1 s timeout fired within 1005–1013 ms.

- **Regression test:** assert that the load does not run on a `ZScheduler-Worker` thread.
- **Still open after the fix:** a source that never answers holds one blocking-pool thread, and later reloads queue behind it on the cache lock. The docs could mention that.

**Artifacts**
- Test, runner and logs: `repro/test_bugCR-D-15_reload_blocks_default_executor.{scala,sh,log,with-fix.log}`
- Evidence and record: `investigation.md` and `issue.json` (validated) in the finding directory.
