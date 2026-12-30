# CR-D-14

Status: REPRODUCED
Run: zof-extras-1

## Description

`HoconProvider.apply(path)` keeps the path but not the class loader. Its reload source calls `ConfigFactory.load()`, which takes the context class loader of whatever thread runs `reload()` (Typesafe Config 1.4.10, `ConfigFactory.java:235-238`).

If that loader is not the one the provider was built with, one of three things happens:
- **It finds another application's `application.conf`:** `reload()` succeeds, `getState` is `READY`, and the application is served the other application's flag values.
- **It finds no `application.conf`:** `reload()` succeeds, `getState` is `READY`, and every flag becomes `FLAG_NOT_FOUND`.
- **The thread has no context class loader:** `reload()` fails with `ConfigException.BugOrBroken`, `getState` is `ERROR`, and the old config stays.

An application started with `java -cp` is not affected. The reach is wider than the ledger says, though: an ordinary ZIO application started through a coursier launcher also loses its flags, with no servlet container involved.

## Trigger scenario

1. Two web applications in one Tomcat share ZIO and zio-openfeature. ZIO's workers inherit the class loader of the application that used ZIO first.
2. Each application builds `HoconProvider()` at startup and serves its own flags.
3. An operator edits the second application's `application.conf`, and that application runs `provider.reload()` in a ZIO fiber.
4. The worker reads the first application's file. The second application now serves the first one's values.

A single application with its own class loader is hit when `reload()` runs on the JDK's common pool, for example through `CompletableFuture.runAsync`. JDK 21 gives those threads the system class loader.

## Developer intent

- **Code comments:** `reload()` re-reads "from the ORIGINAL construction source" (`HoconProvider.scala:30-31`, and again at `:209-211`).
- **Issue #260 (closed):** "`reload()` with no args must reload the same source the provider was built from." It lists a silent swap to an empty flag set with state `READY` as the failure. PR #301 fixed that by storing the path, and left the class loader open.
- **Limits:** no doc, comment or test says that `reload()` depends on the calling thread.
- **Prior reports:** I searched all 564 issues and 691 pull requests, open, closed and merged, up to #1255. None reports this mechanism; #260 is the nearest and is a different defect. Upstream `main` has the same file today, and no open pull request touches it.

## Reproduction result

**PASS at Level 0.** The test uses the unmodified library at f5621196, stock Tomcat 10.1.63, a coursier launcher and JDK 21.0.5. It sets no thread's class loader. Four runs, one of them from a clean checkout, each showed all 6 claimed violations.

Command: `timeout 3m bash repro/test_bugCR-D-14_reload_class_loader.sh` (about 10 s)

The lines marked `VIOLATION` show the bug. Two applications sharing ZIO:
```
  /billing started first, then /shop. Each serves its own file
    GET /billing/flags -> refund-limit=100 reason=Static error=- status=Ready   ok
    GET /shop/flags -> refund-limit=5000 reason=Static error=- status=Ready   ok

  /shop's application.conf now says refund-limit = 50
    POST /shop/reload -> reload=succeeded getState=READY
      ran on ZScheduler-Worker-0; its class loader finds webapps/billing/WEB-INF/classes/application.conf
    GET /shop/flags -> refund-limit=100 reason=Static error=- status=Ready   VIOLATION: its own file says 50

  Three more reloads, two seconds later
    POST /shop/reload -> reload=succeeded getState=READY
      ran on ZScheduler-Worker-0; its class loader finds webapps/billing/WEB-INF/classes/application.conf
    GET /shop/flags -> refund-limit=100 reason=Static error=- status=Ready   VIOLATION: its own file says 50

  The same provider, reloaded on a thread that has /shop's class loader
    POST /shop/reload -> reload=succeeded getState=READY
      ran on http-nio-127.0.0.1-65326-exec-3; its class loader finds webapps/shop/WEB-INF/classes/application.conf
    GET /shop/flags -> refund-limit=50 reason=Static error=- status=Ready   ok
```
One application with all its libraries in its own WAR:
```
  /billing's application.conf now says refund-limit = 40
    POST /billing/reload -> reload=succeeded getState=READY
      ran on ForkJoinPool.commonPool-worker-1; its class loader (AppClassLoader) finds no application.conf
    GET /billing/flags -> refund-limit=0 reason=Error error=FlagNotFound status=Ready   VIOLATION: its own file says 40
...
  /billing's application.conf now says refund-limit = 30
    POST /billing/reload -> reload=failed(com.typesafe.config.ConfigException$BugOrBroken: Context class loader is not set for the current thread; if Thread.currentThread().getContextClassLoader() returns null, you must pass a ClassLoader explicitly to ConfigFactory.load) getState=ERROR
      ran on globalEventExecutor-1-1; it has no context class loader
    GET /billing/flags -> refund-limit=40 reason=Static error=- status=Ready   VIOLATION: its own file says 30
```
An ordinary ZIO application, which stays correct under `java -cp`:
```
  The same program, started through a coursier launcher
    at the start -> refund-limit=100 reason=Static error=- status=Ready   ok
...
    reload() on the common pool -> reload=succeeded getState=READY
      ran on ForkJoinPool.commonPool-worker-1; its class loader (AppClassLoader) finds no application.conf
    then -> refund-limit=0 reason=Error error=FlagNotFound status=Ready   VIOLATION: its own file says 100
```
**Control:** the same scenarios with a `HoconProvider` that only keeps its class loader showed 0 violations.

## Recommendation

Capture the loader in `apply` and use it for both reads:
```scala
val loader = Thread.currentThread.getContextClassLoader
... extract(ConfigFactory.load(loader)) ...   // in apply and in the reload source
```
- **Patch:** `confirmation/CR-D-14/fix.patch` has this change and two tests; it is not applied to the worktree. The regression test fails without the fix. With it, the HOCON and absent-key specs pass (36 tests), scalafmt is clean and the main code compiles on 2.13. I did not run the whole test suite.
- **Workaround until then:** start the application with `-Dconfig.file` or `-Dconfig.url`, which are read without a class loader. I checked both on the unmodified library.
- **Severity:** I would rate this Medium rather than the ledger's High. The effect is silent and lasting, but it needs a host with separate class loaders and a reload on the wrong thread.

## Checklist before REPRODUCED

1. **Level 0 or 1 alone?** Yes, Level 0: public API and normal operations, with no timing help.
2. **Injected state or source patch?** None. Only the control run uses a patched `HoconProvider`.
3. **Which real consumer sees the wrong outcome?** Application code that reads flags through `FeatureFlags.resolveOrDefault` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:216`), which reaches `HoconProvider.scala:138-146`. In the test, that is the HTTP client of `GET /shop/flags`.
4. **Permanent or masked?** It lasts until someone runs `reload()` on a thread with the right loader. The config is written only at `HoconProvider.scala:221`, and nothing in the library calls `reload()` or re-reads the file. It survived a two-second wait and three more reloads. In the two silent cases nothing signals a problem.
