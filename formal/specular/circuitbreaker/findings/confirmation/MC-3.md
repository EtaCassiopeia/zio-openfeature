# MC-3

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:462
- **Severity**: Medium

## Description
When a poll of the delegate's `getState()` reads `ERROR`, `FATAL` or `STALE`, or throws, `doCheckDelegateState` (`:462-473`) opens the circuit and sends no event. The SDK status moves only on events, so it stays `Ready` while every call is rejected. The other two ways to open the circuit are announced: failures send `PROVIDER_STALE`, and the delegate's own event is passed on.

## Trigger scenario
The delegate's state must turn bad without an event reaching the breaker. Two shipped providers do this:
- **`HoconProvider`**: after a failed `reload()`, `getState` reports `ERROR` and no event is sent (`docs/extras.md:75-76`).
- **`DeferredProvider`**: it drops the events of the provider it wraps (`DeferredProvider.scala:37-38`).

Sequence (matches the counterexample, states 2-11):
1. The delegate's state turns `ERROR`.
2. `stateCheckInterval` passes (1 s by default).
3. The next call polls the state, the circuit opens, and the call is rejected. The status stays `Ready`.

**Limits:**
- If the delegate's calls fail too, five failures before the next poll open the circuit first, and that opening is announced.
- A delegate whose own event reaches the breaker is announced.

## Developer intent
- **Design:** #94 asks to emit Stale when the circuit opens. PR #96 added the poll in the same change, with no exception for it.
- **Docs:** `docs/extras.md:22-24` promises "the status still follows the circuit".
- **Precedent:** #645 and #1142 fixed the same symptom from other causes.
- **Counter-evidence:** the comment at `:198-200` shows the authors knew some transitions send nothing. Nothing I found says the status should stay `Ready`.
- **Novelty search:** I found no report of this in issues and PRs up to #1219, including merged and closed ones, or in git history. I skipped the skill's findings-ledger lookup because it would show other findings.

## Reproduction result
**Reproduced at Level 0**, on unmodified `85046bc`, the same in all three runs. Command: `repro/test_bugMC-3_silent_open.sh`, which runs `sbt "extras/testOnly repro.mc3.SilentOpenSpec zio.openfeature.extras.SilentOpenTickerSpec"`.

- **First spec:** public API and real clock only, because the constructors that take a `Ticker` are private.
- **Second spec:** drives the deadlines through `Ticker` (Level 1).

`HoconProvider` under a default breaker after a failed reload; the last two lines show the bug:
```
[hocon-alone]
     0.0 -   0.8 s     8 calls  answered                                                status Ready
     0.9 -  30.8 s   287 calls  rejected: delegate state poll reported unhealthy        status Ready
    30.9 -  31.1 s     3 calls  answered                                                status Ready
    31.2 -  40.0 s    85 calls  rejected: delegate state poll reported unhealthy        status Ready
  events handlers heard: 30.9 s READY
  at the end: breaker.getState = ERROR, awaitReady = Ready, canEvaluate = true
```
Correct behaviour, when the provider's own `ERROR` event opens the circuit:
```
[control-event]
     0.0 -   5.3 s    14 calls  rejected: delegate reported unhealthy state             status Error
  events handlers heard: 0.0 s ERROR (connection refused)
  at the end: breaker.getState = ERROR, awaitReady = Error, canEvaluate = false
```
Summary:
```
public API, real clock     turned away  while Ready  longest stretch
  polled-error                      40           40            4.1 s
  polled-fatal                      40           40            4.1 s
  polled-stale                      40           40            4.1 s
  polled-throws                     40           40            4.1 s
  hocon-alone                      372          372           29.9 s
  hocon-chain                      372          372           29.9 s
  deferred                          97           75           29.9 s
  deferred-no-reset                 98           98           39.2 s
  control-event                     14            0            0.0 s
  control-failures                  43            0            0.0 s
  control-chain                     44            1            0.0 s
through a Ticker              openings  still Ready   events heard
  t-counterexample                   1            1   READY x0, STALE x0, ERROR x0
  t-cycles                          26           26   READY x25, STALE x0, ERROR x0
  t-late-ready                       1            1   READY x1, STALE x1, ERROR x0
  control-t-late-ready               1            0   READY x1, STALE x2, ERROR x0
  control-t-failures                 1            0   READY x0, STALE x1, ERROR x0
  control-t-recovery                 0            0   READY x0, STALE x0, ERROR x0
Ready over a circuit a poll opened: 11/11 scenarios
controls that pass: 6/6
zio-test: 6 tests passed. 10 tests failed. 0 tests ignored.
REPRODUCED
```
The ten failing tests are the `MC-3` ones, each on its contract assertion. The late-READY variant (`t-late-ready`) is a new path to #1142's symptom with the same cause, so not a separate finding.

**Checks before REPRODUCED**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0, with the default config and shipped providers.
2. **Level 2/3 pre-condition?** Not applicable; neither was used.
3. **Which real consumer sees a wrong outcome?** All of these were observed in the runs:
   - `providerStatus` (`FeatureFlagsLive.scala:312`) reads `Ready`.
   - `awaitReady` (`FeatureFlagsLive.scala:722`), which the documented `/ready` probe calls (`Lifecycle.scala:12`), returns `Ready`.
   - `onProviderError` and `onProviderStale` handlers (`EventBridge.scala:458`, `:466`) never run. `docs/optimizely.md:183` tells operators to alert on `Stale`, because the fallback hides outages.
4. **Permanent or masked?** Nothing masks it; how long it lasts depends on the delegate:
   - **Its calls still answer:** the status stayed `Ready` after all 26 openings, across 25 reset timeouts.
   - **`resetTimeout` is infinite:** it lasts the whole outage.
   - **Its calls fail too:** the first failed probe sends `STALE`, after about 30 s by default.

## Recommendation
Have the poll change the circuit and queue its event in one step under `emissionLock`, reading `getState()` before taking the lock because it can block. `trip` and `resetIfOpenedBy` need to return whether they moved the circuit.

**Announce the closing as well as the opening.** I tried both in a scratch clone:

| Change | `MC-3` tests | Controls |
|---|---|---|
| Opening only | all pass | recovery fails: status stuck at `Stale` after the circuit closes |
| Opening and closing | all pass | all pass, as do the 439 existing `extras` tests |

The patch is `confirmation/MC-3/fixcheck/announce-polled-transitions.patch`. `docs/extras.md:184-187` needs the same update.

**Decision for you:** what should an opening by a polled `ERROR` or `FATAL` send?
- **`STALE` (my pick, and what the patch does):** it matches #94, the failure path and your expected behaviour. The catch is that `canEvaluate` stays true, so the readiness probe still passes.
- **`ERROR`:** it matches the event path and fails the probe. It must not carry the `PROVIDER_FATAL` code: that status blocks evaluations (`Evaluator.scala:80`), and polls only run on evaluations, so the circuit could not recover.
