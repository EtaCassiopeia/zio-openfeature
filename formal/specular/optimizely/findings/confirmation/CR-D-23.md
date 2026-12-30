# CR-D-23

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-23: setting `pollingInterval` switches off eviction of idle datafile connections

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium as filed. I'd put it at the low end, because it needs a particular kind of network (see the limits below).
- **Location**: `optimizely/src/main/java/com/optimizely/ab/ObservingOptimizelyHttpClient.java:52` (called from `optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyProvider.scala:479`)
- **Reproduction test**: `repro/test_bugCR-D-23_idle_eviction.sh`, which runs `repro/test_bugCR-D-23_idle_eviction.scala`; Level 0
- **Persistent record**: `confirmation/CR-D-23/issue.json` (validated)

## Description
Setting `pollingInterval` turns the staleness watchdog on, and the provider then builds its own datafile client with `OptimizelyHttpClient.builder().build()`. That client never evicts idle connections. The SDK's own default client evicts them after 1 minute (`HttpProjectConfigManager.java:356-360`).

Each poll therefore reuses the previous poll's connection. If the network has silently dropped that connection, the fetch times out after 10 s and is not retried. Every second fetch fails, so a datafile change can arrive one poll interval late.

## Trigger scenario
1. An application sets `withPollingInterval(5 minutes)`, the SDK's own default interval, to get the watchdog.
2. Its network silently drops connections that have been idle for 4 minutes. Azure's load balancer documentation gives this as the default, including for outbound traffic.
3. The first fetch succeeds and its connection goes idle. An operator turns a kill switch.
4. The poll at 300 s reuses the dead connection and fails. The application keeps serving the old value.
5. The poll at 600 s opens a new connection and delivers the change. The poll at 900 s fails again, and so on.

## Developer intent
- **The code promises no change.** `ObservingOptimizelyHttpClient.java:16-17` says "production keeps the SDK's exact default HTTP behaviour". Lines 48-49 and `OptimizelyProvider.scala:446-447` say the same.
- **Eviction was never mentioned.** The wrapper came in with PR #309 for issue #267, and neither discusses it.
- **The SDK added eviction for this symptom.** optimizely/java-sdk#431 says "With periodic polling, datafile fetches may fail with timeout intermittently". It replaced the same expression `wrappingDefault` still uses.
- **No earlier report found.** I searched this project's issues and PRs in every state on 2026-12-30. Upstream `main` at `6cb1d01c` still has the defect. The SDK PR concerns the SDK's own client, not this module.

## Reproduction result
**PASS: triggered at Level 0** on unmodified code at `f5621196`. The unscaled run and three scaled runs (15 s polls) all gave the same result.

Command, run from `.specular-output`: `repro/test_bugCR-D-23_idle_eviction.sh defaults`. It overrides none of the SDK's settings and takes about 22 minutes; without `defaults` it runs the scaled version in about 1 minute.

Excerpt from `repro/test_bugCR-D-23_idle_eviction.defaults.log`:
```
source f5621196ce3d0a6a8e4ec08432adf559a6006c52, main code unmodified; mode defaults; openjdk version "21.0.5" 2024-10-15 LTS
13:30:33 [pool-9-thread-1] ERROR com.optimizely.ab.config.HttpProjectConfigManager - Error fetching datafile
java.net.SocketTimeoutException: Read timed out
13:40:33 [pool-9-thread-1] ERROR com.optimizely.ab.config.HttpProjectConfigManager - Error fetching datafile
java.net.SocketTimeoutException: Read timed out
[CR-D-23] watchdog off: requests=5 lost=0 connections=5 STALE events=0, kill switch acted on at 300.0 s
[CR-D-23] watchdog on: requests=5 lost=2 connections=3 STALE events=0, kill switch acted on at 600.1 s
[CR-D-23]     connection 1: request at 0.0 s ok; request at 300.0 s LOST (flow idle for 300.0 s)
[CR-D-23]     connection 2: request at 600.0 s ok; request at 900.0 s LOST (flow idle for 300.0 s)
[CR-D-23]     connection 3: request at 1200.0 s ok
[CR-D-23]     application: READY at 0.0 s; recommend=alpha at 0.0 s; recommend=degraded at 600.1 s
[CR-D-23] watchdog on, staleAfter 1.5 intervals: requests=5 lost=2 connections=3 STALE events=2, kill switch acted on at 600.1 s
[CR-D-23] watchdog on, staleAfter 1.5 intervals, eviction restored: requests=5 lost=0 connections=5 STALE events=0, kill switch acted on at 300.1 s
[CR-D-23] flow kept, watchdog on: requests=5 lost=0 connections=1 STALE events=0, kill switch acted on at 300.0 s
[CR-D-23] flow closed by the service (FIN), watchdog on: requests=5 lost=0 connections=5 STALE events=0, kill switch acted on at 300.0 s
[CR-D-23] flow reset by the network (RST), watchdog on: requests=9 lost=4 connections=5 STALE events=0, kill switch acted on at 300.1 s
2 tests passed. 0 tests failed. 0 tests ignored.
```

- **Lines that show the bug:** `watchdog on` against `watchdog off`. On the same network, two of five fetches are lost and the kill switch acts at 600 s.
- **Expected:** the `watchdog off` line, with nothing lost and the switch acting at 300 s.
- **Cause isolated:** restoring eviction, with the watchdog still on, removes the effect.

**Limits**
- **Emulated network:** WireMock holds the request past the client's 10 s timeout. That such networks exist rests on Azure's documentation and the SDK's own fix, not on a live network.
- **Only silent drops do harm:** if the connection stays open, is closed (FIN) or is reset (RST), the application sees no difference.
- **Optimizely's CDN not checked:** if it closes idle connections before the network drops them, that is the harmless FIN case.
- **Interval matters:** the poll interval must exceed the network's idle limit. The documented 1-minute example is not affected.
- **`TestHttpClient.failFast` not used:** injecting any client bypasses the code under test. The other network rules were kept.

**Checklist**
1. **Level 0 or 1 alone?** Yes, Level 0, through the public `OptimizelyProvider.scoped(config)`. Only the "eviction restored" control uses the private client seam.
2. **Level 2 or 3 used?** No.
3. **Who observes a wrong outcome?**
   - `OptimizelyFeatureProvider.decide` (`OptimizelyFeatureProvider.scala:473-491`) answers from the old datafile.
   - In the run, the repo's sample `RecommendationService.recommend` (`optimizely/src/test/scala/zio/openfeature/optimizely/matrix/RecommendationService.scala:30`) kept returning `alpha` for 5 extra minutes. It lives in the test tree, since this is a library.
   - With `staleAfter` below two intervals, the application also gets false `STALE` events. The default of three intervals hides this.
   - `CircuitBreakerProvider.scala:218-220` would open on those events; I only read that code.
4. **Permanent or masked?** The next poll makes up each lost fetch, one interval late. The cause does not heal: the new connection is dropped in turn, and the loss recurred at 900 s. Nothing masks it on a network that drops silently.

## Recommendation
Build the client in `wrappingDefault` as `HttpProjectConfigManager.Builder` does, with `withEvictIdleConnections` reading the SDK's own properties and defaults. This also makes `OptimizelyFactory.setEvictIdleConnections` work again, which is currently ignored when the watchdog is on.

- **Patch:** `confirmation/CR-D-23/notes/wrapping-default-evicts.patch`. In the scaled run it brought every watchdog-on case to no lost fetches and an on-time switch (`notes/fix-check.log`). I did not run the module's other specs with it, and the worktree is restored.
- **Regression test:** add a spec for the path with no injected client, since the staleness spec always injects one.
- **SDK upgrades:** extend the note at `build.sbt:438-440` to re-check the default client's settings. A changed default would not fail to compile.
- **Until fixed:** keep `pollingInterval` below the network's idle limit, or enable TCP reset on the load balancer.

`OptimizelyProvider.scala:503` builds the CMAB client without eviction too. That is outside this finding and untested.
