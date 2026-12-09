# MC-2

Status: REPRODUCED
Run: zof-acquire-1

**MC-2 is a real bug, reproduced through the public API.** When `verify` rejects a candidate, a timeout or layer release landing during that candidate's release does not wait for it. All three counterexample outcomes happened in the real code, every control behaved as documented, and there are permanent consequences a caller can see.

- **Source**: MC
- **Novelty**: NEW. I searched `EtaCassiopeia/zio-openfeature` issues and PRs (open, closed and merged, including #1096–#1102 and #1106–#1111) and found no report of this mechanism. The nearest are #913, fixed by #920 (same branch, different trigger: an attempt suspended in `verify` misread as running), and #875, fixed by #880 (a release while `verify` still runs).
- **Status**: REPRODUCED (escalation Level 1)
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:554 (with 617-623, 651-662, 763, 838)

## Description
When `verify` rejects a candidate, the attempt's background fiber releases it before reporting the failure. The release is `shutDownOwned`, which is the provider's `shutdown()` bounded at 15 s, followed by the attempt `Scope`'s close. It runs in an uninterruptible region (FeatureFlagsFactories.scala:617-623).

If the attempt's `constructionTimeout` or the layer's release lands during that release, `abandonable` finds the fiber neither done nor suspended-interruptible. It then takes `case _ => interruptOnceSuspended(fiber).forkDaemon.unit` (554) and does not wait. The outer `onError` sees `Arrival.Abandoned` and only records it (660).

Each of the following then happens while the rejected provider is still inside `shutdown()` and its `Scope` (holding `acquire`'s resources) is still open:
- the retry starts the next attempt (838);
- or `AcquireState.Failed` is set and `onConstructionError` runs (763);
- or the layer's release returns.

On the timeout path the outcome is also wrong in content: callers get `TimeoutException` instead of `verify`'s error, and `verify`'s error is never reported anywhere.

## Trigger scenario
1. `FeatureFlags.fromAcquireAsync` runs with a `verify` that rejects the candidate (a normal path, for example a sentinel flag check on a cold provider). `acquire` registers a resource in its `Scope`.
2. The rejected provider's `shutdown()` is slow. The library itself allows up to 15 s for it.
3. One of two things lands during that `shutdown()`:
   - **(a) The `constructionTimeout` expires.**
     - With `Schedule.recurs(n)` the next attempt's `acquire` runs at once.
     - With the default retry it runs about 1 s later, still inside any shutdown longer than that.
     - On the last attempt, `Failed(TimeoutException)` is set and `onConstructionError` runs instead.
   - **(b) The layer is released** (application shutdown, a rebuild, a test's scope ending). The release returns in 0–5 ms.
4. The provider's `shutdown()` returns, and its `Scope` closes, later, on the abandoned fiber.

These match the counterexamples:
- **bfs1:** attempt 2 starts while attempt 1's rejected candidate is still releasing.
- **bfs2:** the outcome becomes failed while the rejected candidate is still releasing.
- **bfs3:** the layer's release steps 1–3 complete while it is still releasing.

## Developer intent
The documented contract promises the opposite order:
- FeatureFlags.scala:1069-1071: "A `verify` failure is an attempt failure exactly like an `acquire` failure: the candidate is released, the schedule advances … `onConstructionError` runs (with `verify`'s error where that was the cause)".
- FeatureFlags.scala:1095-1100: the only stated exceptions are "a blocking constructor or `verify`".
- AcquireConfig.scala:21-23: "Every candidate is released by then, except one a blocking call still holds".

The code and tests agree:
- The comments at FeatureFlagsFactories.scala:530-536 and 539-541 treat being "left to release its candidate after the outcome is reported" as exactly the outcome to avoid.
- The probe documentation at LifecycleProbe.scala:204-208 says `AcquireAbandoned` is recorded "after `AcquireFailed` or `AcquireRejected`" when an attempt fails on its own.
- `AcquireOwnershipSpec` pins the release-before-outcome order at :341 and :651 (the latter repeated 100 times), on paths without this race.
- #913 settled "Contract A" (every candidate released before `onConstructionError`).

The only sign of awareness is a note in the model's README (`formal/acquire/README.md`, "Out of reach", added in commit 6ca19d3 for #880). It says the rejected provider is released before the retry "unless the attempt's timeout lands during that release". That is a model note written before the Contract A decision, not a filed report. It does not cover `onConstructionError` or the layer's release.

## Reproduction result
**Level 1.** Everything goes through the public `FeatureFlags.fromAcquireAsync` and `AcquireConfig`. The only timing help is a latch inside the test provider's `shutdown()`, standing in for a slow shutdown. No state was injected and no main code was changed: the run reports 0 modified files under `core/src/main`.

The two TRACE tests also pass the library's existing `LifecycleProbe` test hook, only to tie the order to lines 620 and 660. Level 2 and Level 3 were not needed.

Command (worktree at commit 15b2e35; JDK 21.0.5, Scala 3.3.9, ZIO 2.1.27):
```
bash repro/test_bugMC-2_rejected_release_outlives_attempt.sh confirmation/MC-2/worktree
  → sbt -batch "core/testOnly zio.openfeature.RejectedReleaseReproSpec"
```

Output of the final run (excerpt copied from `repro/MC-2.log`):
```
[MC-2 V1 recurs(1)] trail when attempt 2's acquire started: List(acquire#1, r1.open, p1.shutdown.begin)
[MC-2 V1 recurs(1)] full trail: List(acquire#1, r1.open, p1.shutdown.begin, acquire#2, r2.open, p1.shutdown.end, r1.closed, p2.shutdown.begin, p2.shutdown.end, r2.closed)
[MC-2 V1 recurs(1)] p1 shutdown() calls: 1
    + BUG V1, Schedule.recurs(1): attempt 2's acquire runs while rejected p1 is still in shutdown() and r1 is open - repeated: 3
[MC-2 V1 default retry] trail when attempt 2's acquire started: List(acquire#1, r1.open, p1.shutdown.begin)
[MC-2 V1 default retry] ms from p1.shutdown() start to attempt 2 start: 2095
[MC-2 CONTROL V1] trail when attempt 2's acquire started: List(acquire#1, r1.open, p1.shutdown.begin, p1.shutdown.end, r1.closed)
[MC-2 V2] onConstructionError's error: Some(java.util.concurrent.TimeoutException: Provider construction exceeded PT1S)
[MC-2 V2] trail when onConstructionError ran: List(r1.open, p1.shutdown.begin)
[MC-2 V2] AcquireStatus when onConstructionError ran: Failed(java.util.concurrent.TimeoutException: Provider construction exceeded PT1S)
    + BUG V2: Failed and onConstructionError while rejected p1 is still in shutdown() and r1 is open; error is the timeout - repeated: 3
[MC-2 CONTROL V2] onConstructionError's error: Some(java.lang.RuntimeException: verify rejects p1)
[MC-2 CONTROL V2] trail when it ran: List(r1.open, p1.shutdown.begin, p1.shutdown.end, r1.closed)
[MC-2 V3] layer release took (ms): 5
[MC-2 V3] trail when the release returned: List(r1.open, p1.shutdown.begin, layer.released)
[MC-2 V3] full trail: List(r1.open, p1.shutdown.begin, layer.released, p1.shutdown.end, r1.closed)
    + BUG V3: the layer's release returns while rejected p1 is still in shutdown() and r1 is open - repeated: 3
[MC-2 CONTROL V3] trail when the release returned: List(r1.open, p1.shutdown.begin, p1.shutdown.end, r1.closed, layer.released)
[MC-2 TRACE V1] trail with the library's probe points: List(probe:AttemptStart(a1), acquire#1, r1.open, probe:VerifyFailed(a1), p1.shutdown.begin, probe:Abandoned(a1,interrupted=false), probe:AttemptStart(a2), acquire#2, r2.open, probe:Accepted(a2), p1.shutdown.end, r1.closed, probe:Rejected(a1), probe:ReleaseInterrupted, p2.shutdown.begin, p2.shutdown.end, r2.closed, probe:ReleaseOwned)
[MC-2 TRACE V3] trail with the library's probe points: List(probe:AttemptStart(a1), r1.open, probe:VerifyFailed(a1), p1.shutdown.begin, probe:Abandoned(a1,interrupted=true), probe:ReleaseInterrupted, probe:ReleaseOwned, layer.released, p1.shutdown.end, r1.closed, probe:Rejected(a1))
[MC-2 HARM V1] outcome: Failed(java.net.BindException: Address already in use)
[MC-2 HARM V1] state after p1's release finished: Failed(java.net.BindException: Address already in use)
[MC-2 HARM V1] flag served: fb
[MC-2 CONTROL HARM V1] outcome: Live
[MC-2 CONTROL HARM V1] flag served: p2
[MC-2 HARM V3] rebuilt layer's outcome: Failed(java.net.BindException: Address already in use)
[MC-2 CONTROL HARM V3] rebuilt layer's outcome: Live
13 tests passed. 0 tests failed. 0 tests ignored.
== exit status: 0
```

Which lines show the bug, compared with the expected behaviour:
- **Retry (V1):** the trail at attempt 2's start lacks `p1.shutdown.end` and `r1.closed`. In the control it has both.
- **Outcome (V2):** the callback runs mid-shutdown and receives `TimeoutException`. In the control it runs after the release and receives `verify rejects p1`.
- **Layer release (V3):** the release returns in 0–5 ms, before `p1.shutdown.end` and `r1.closed`. In the control, a release during a suspended `verify`, it waits for both.
- **Code path:** the TRACE lines show `Abandoned` (line 660) and attempt 2, even `Accepted(a2)`, coming before `Rejected(a1)` (line 620). The 0–5 ms release time, well under the 1 s `AbandonWait` bound, rules out the waiting branch, so the 554 branch is the one taken.
- **Harm (HARM V1, HARM V3):** I used a bound local port as a stand-in for any exclusive resource in `acquire`'s `Scope` (a listener, a lock).
  - The next attempt fails with `BindException`, and the instance stays `Failed` on the fallback for the life of the layer. In the control it goes `Live` serving `p2`.
  - A layer rebuilt right after the release fails the same way.

## Recommendation
Make the rejected candidate's release finish before the attempt's outcome leaves `acquireAttempt`.

- **Fix:** on a `verify` failure, the background fiber should record the rejected provider in the shared arrival state and fail without releasing it. For example, add an `Arrival.Rejected(real)` state set inside `arrival.modify`. The caller's outer `onError` (651-662) then runs `release(real, cause)` itself, uninterruptibly, as it already does for `Arrived(real)`. This puts the release outside the timed race. The retry, the outcome and the layer's release then all follow it, bounded by the existing 15 s shutdown bound. `verify`'s error also reaches the caller before the timeout can fire.
- **Unchanged:** the documented exception for a blocking constructor or blocking `verify` keeps working as today.
- **Alternative:** have the 554 branch wait, bounded, on a per-attempt "released" signal, only when the arrival state shows a release already in progress.
- **Regression tests:** turn the BUG V1/V2/V3 tests and the probe-order checks into assertions of the documented contract.
- **Model:** drop the "unless the attempt's timeout lands during that release" note from the README and model the retry after a rejection.

## Checklist
1. **Level 0 or Level 1 alone?** Yes. Level 1: real public API and normal operations, with timing help only from a latch in the test's own provider `shutdown()`.
2. **Level 2/3 pre-condition?** Not applicable; neither was used.
3. **Real consumer that sees a wrong outcome:**
   - `AcquireStatus` and flag evaluation, set by `recordConstructionOutcome` (FeatureFlagsFactories.scala:763): permanently `Failed(BindException)`, serving the fallback (HARM V1).
   - The user's `onConstructionError` (:763): runs while the candidate is still alive, and receives `TimeoutException` instead of `verify`'s error.
   - The next attempt's `acquire` (retry at :838, called at :631): runs alongside the rejected provider and its resources.
   - Whoever closes the layer's scope: regains control with resources still open, so a rebuilt layer fails (HARM V3).
4. **Permanent or resolved later?** The overlap itself is transient: the background fiber does finish the release later. The consequences are permanent and no downstream mechanism repairs them:
   - `AcquireState.Failed` is terminal, and it was still `Failed` after p1's release finished.
   - `verify`'s error is never reported.
   - The rebuilt layer stays `Failed`.

So this is not a masked defect.

Everything is in `.specular-output`:
- `repro/test_bugMC-2_rejected_release_outlives_attempt.scala`
- `repro/test_bugMC-2_rejected_release_outlives_attempt.sh` (the runner)
- `repro/MC-2.log` (full output)
- `confirmation/MC-2/investigation.md`
- `confirmation/MC-2/confirmation.md`
- `confirmation/MC-2/issue.json` (`specular findings validate` → `"valid": true`)

The worktree is back to clean.
