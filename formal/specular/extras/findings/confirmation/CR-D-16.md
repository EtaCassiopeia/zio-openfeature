# CR-D-16

Status: REPRODUCED
Run: zof-extras-1

# CR-D-16: `HoconProvider.reload()` exits the JVM when the new config overflows the stack

- **Source**: Code Review
- **Novelty**: NEW. I searched the project's issues, open and merged PRs, commits and `main` at 06992e75, where `reload()` is unchanged. #891, #985 and #1236 fixed the same ZIO mechanism at other places; none covers `reload()`.
- **Status**: REPRODUCED, Level 0
- **Severity**: High
- **Location**: `extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:216-223` (the reload source is at `:235`)

## Description

`reload()` runs `ConfigFactory.load()` inside `ZIO.attempt`. If the new config overflows the stack of Typesafe Config, `ZIO.attempt` does not catch the `StackOverflowError`. ZIO treats that error as fatal and calls `System.exit(-1)`.

The documented behaviour is that a failed reload keeps the old config and `getState` reports `ERROR`. Instead the whole process ends: requests in flight are lost and no finalizer runs. Only providers built with `HoconProvider(path)` are affected; a `fromConfig` provider has nothing to re-read.

**The finding understates the trigger.** It says this takes a pathological, deeply nested file. A flat list with one `+=` line per entry is enough, because Typesafe Config resolves each `+=` by recursing into the previous ones. The list can also be in a part of the application's config that has nothing to do with flags.

Whether one `reload()` ended the JVM, by file size:

| Config | 1 MB stack (Linux x64 default) | 2 MB stack (Linux and macOS arm64 default) |
|---|---|---|
| Flat `+=` list | fine at 400 lines, exits at 500 | fine at 900, exits at 1,000 |
| Flat list, after 101 earlier reloads | fine at 800, exits at 900 | not measured |
| Nested objects | fine at 1,500 levels, exits at 2,000 | fine at 2,000, exits at 2,500 |
| Nested lists | fine at 2,000 levels, exits at 2,500 | fine at 3,000, exits at 3,500 |

## Trigger scenario

1. A service builds `HoconProvider("feature-flags")` and serves flags through `FeatureFlags`.
2. An operator deploys a new version of the config file. It is valid HOCON, but its allow-list has grown to 1,200 lines such as `feature-flags.beta-users += "user-1200"`.
3. The service calls `reload()` and handles its result, as `docs/extras.md:75-79` describes.
4. The JVM exits with status 255. A restart with the same file fails too.

This happens to real users of the library: lightbend/config#729 (open since 2021) reports an overflow from 1,000 `+=` lines.

## Developer intent

- **The contract:** the Scaladoc (`HoconProvider.scala:213-214`) and `docs/extras.md:75-76` both say that on failure the old config is kept and `getState` reports `ERROR`.
- **Already treated as a bug elsewhere:** #891 decided that a provider's `StackOverflowError` must not end the JVM, and that every place the library calls provider code on a ZIO fiber gets a guard. PR #929 added that guard, `ProviderCalls`. Neither mentions `reload()`, which is older than the guard.
- **Nothing suggests the exit is intended.** No spec covers a `reload()` that fails.

## Reproduction result

**PASS: the bug was triggered at Level 0.** The test uses only the public API, unmodified code at f5621196, JDK 21.0.5 and the default ZIO runtime. Each overflow case with flags in the block ran three times, with the same result each time.

Command: `bash repro/test_bugCR-D-16_reload_exits_jvm.sh` (about 40 s; add `--limits` for the table above). The full output is in `repro/test_bugCR-D-16_reload_exits_jvm.log`.

**Control:** a file with a missing brace behaves as documented.
```
-- exit status 0
  deployed malformed(0), calling reload()
  reload() of malformed(0) failed with com.typesafe.config.ConfigException$Parse; getState=ERROR; serving new-checkout=true max-items=60
  reload() of a good file succeeded; getState=READY; serving new-checkout=true max-items=80
  request 1: answered with new-checkout=true max-items=80
  finalizer: connections closed
  service stopped normally
```

**Bug, 20,000 nested lists (the finding's trigger):** the exit status and the missing `reload() of nested-lists` line show it.
```
-- exit status 255
  started; getState=READY; serving new-checkout=true max-items=50
  reload() of a good file succeeded; getState=READY; serving new-checkout=true max-items=60
  request 1: started
  deployed nested-lists(20000), calling reload()
**** WARNING ****
Catastrophic error encountered. Application not safely interrupted. Resources may be leaked. [...]
java.lang.StackOverflowError
```

**Bug, flat list of 1,200 lines, default JVM flags:** request 8 is never answered.
```
-- exit status 255
  deployed allow-list(1200), calling reload()
  [... requests 2 to 7 ...]
  request 8: started
  request 7: answered with new-checkout=true max-items=60
**** WARNING ****
Catastrophic error encountered. Application not safely interrupted. Resources may be leaked. [...]
```

**It is the code path the finding names** (full stack trace, innermost first):
```
 at com.typesafe.config.ConfigFactory.load(ConfigFactory.java:237)
 at zio.openfeature.extras.HoconProvider$.apply$$anonfun$1(HoconProvider.scala:235)
 at zio.openfeature.extras.HoconProvider.reload$$anonfun$1(HoconProvider.scala:218)
 at zio.ZIOCompanionVersionSpecific.attempt$$anonfun$1(ZIOCompanionVersionSpecific.scala:100)
 at zio.internal.FiberRuntime.runLoop(FiberRuntime.scala:1206)
```

**With the fix below**, the same 1,200-line file:
```
-- exit status 0
  reload() of allow-list(1200) failed with java.lang.StackOverflowError; getState=ERROR; serving new-checkout=true max-items=60
  reload() of a good file succeeded; getState=READY; serving new-checkout=true max-items=80
```

### Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0. The only input is the text of the config file.
2. **Injected state?** Not applicable: no state was injected and no source was patched to cause the bug.
3. **Which real caller sees the wrong outcome?** The application that calls `reload()`, as in the documented snippet `examples/docs/src/main/scala-3/snippets/Extras.scala:22`. Nothing inside the library calls it. In the test the caller is `repro/test_bugCR-D-16_reload_exits_jvm.scala:80`: it never gets a result, and the service's other requests are lost with the process.
4. **Permanent or masked?** Permanent: the process is gone, and a restart with the same file also exited with 255. The only override is the application's own `Runtime.setReportFatal`, and it does not restore the contract. The JVM stayed up, but `reload()` had not returned after 5 s and `getState` still said `READY`.

## Recommendation

Use the guard that core already has:

```diff
-import zio.openfeature.internal.{NothingToShutDown, ProviderEvaluations}
+import zio.openfeature.internal.{NothingToShutDown, ProviderCalls, ProviderEvaluations}
...
-    ZIO
-      .attempt(reloadSource())
+    ProviderCalls
+      .blocking(reloadSource())
```

- **Effect:** `reload()` fails with the `StackOverflowError` as a value, the old config stays and `getState` is `ERROR` until the next good reload. It also moves the file read to ZIO's blocking pool.
- **Checked:** `extras/scalafmtCheck` and 38 existing specs (HOCON, absent keys, delegation) pass with it on Scala 3. I did not run the full suite or 2.13.
- **Regression test:** in the `reload` suite of `HoconProviderSpec`, reload a file with 20,000 nested lists and expect a failure, `ERROR` and the old flags. Without the fix it should end the test JVM instead of failing, as `ProviderStackOverflowSpec` does for its own case.
- **Until it is fixed:** write long lists as one `[...]` literal instead of `+=` lines, or raise `-Xss`.

The evidence is in `confirmation/CR-D-16/investigation.md`. The persistent record `issue.json` passes `specular findings validate`.
