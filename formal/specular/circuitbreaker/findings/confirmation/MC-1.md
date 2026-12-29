# MC-1

- **Source**: MC
- **Novelty**: NEW
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:462
- **Severity**: Medium in my view (the finding says High). Evaluations keep working; the harm is a wrong status and a missing event.
- **Reproduction test**: `repro/test_bugMC-1_silent_close.sh`, which runs `repro/test_bugMC-1_silent_close.scala`. Level 0.

## Description

When failures open the circuit, the breaker reports STALE. A state poll can then re-open the half-open circuit, and a later poll can close it. Neither step is reported: `trip` (`CircuitBreaker.scala:307`) and `resetIf` (`:331`) don't say whether the circuit moved, and `doCheckDelegateState` sends nothing. No READY follows, so the status stays STALE while the circuit is closed and every call is answered.

An `EventProvider`'s own READY can be lost the same way. The breaker holds it while the circuit is half-open, expecting the closing probe to send one. If a poll closes the circuit instead, the status stays at the provider's last report, which was `ERROR` in the run.

## Trigger scenario

1. Failures open the circuit, and STALE is sent.
2. After `resetTimeout`, a call becomes the probe.
3. While the probe runs, another call's poll reads `ERROR` and re-opens the circuit. The probe's result no longer counts.
4. The provider recovers, and a poll reads `READY` within `resetTimeout` and closes the circuit.

One caller is enough when a probe ends without closing the circuit, for example with `FLAG_NOT_FOUND`, or with `halfOpenMaxCalls = 2`.

The provider must report its health through `getState()` and send no READY event after step 3. That covers:
- plain `FeatureProvider`s, which the breaker documents as supported
- anything behind `DeferredProvider`, which drops events
- the providers #447 describes as signalling only through `getState`

## Developer intent

The docs promise the opposite:
- `docs/extras.md:24`: "under concurrent calls and delegate events the status still follows the circuit".
- `docs/upgrading.md:435`: the breaker "holds the delegate's `READY` until the circuit closes".

The developers know that polls send nothing; #1142 says so. I found no text that considers a poll closing a circuit whose STALE was already sent. The #645 triage assumes a probe always does the closing: "exactly one `READY` reaches the SDK on recovery and nothing is lost". No existing test checks the status after such a close.

I searched issues, PRs and comments, open and closed, including today's merges. The nearest are #1142, #645 and #447, which are different mechanisms and already fixed. Neither file has changed upstream since this commit.

## Reproduction result

**Triggered at Level 0** on unmodified code at `85046bc`, with JDK 21.0.5 and SDK 1.23.0. Command: `repro/test_bugMC-1_silent_close.sh`. Output, from `repro/test_bugMC-1_silent_close.log`:

```
[two callers  ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=56 failed=0 polls=27 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[during probe ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=57 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[one caller   ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=58 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[two probes   ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=57 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[deferred     ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=57 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[chain        ] STUCK status=Stale sdk=STALE breaker.getState=READY answered=58 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=true
[held READY   ] STUCK status=Error sdk=ERROR breaker.getState=READY answered=58 failed=0 polls=28 onProviderReady=0 sdk.onProviderReady=0 readinessGate=false
[control event] RECOVERED status=Ready sdk=READY breaker.getState=READY answered=58 failed=0 polls=28 onProviderReady=1 sdk.onProviderReady=1 readinessGate=true
[control      ] RECOVERED status=Ready sdk=READY breaker.getState=READY answered=58 failed=0 polls=29 onProviderReady=1 sdk.onProviderReady=1 readinessGate=true
[defaults     ] 12 of 40 outages left the status stuck
scenarios that left the status stuck: 7 of 7; controls that recovered: 2 of 2
REPRODUCED
```

The first scenario follows the counterexample's order:

```
[two callers  ]    127 ms  == failures opened the circuit: status=Stale sdk=STALE breaker.getState=ERROR onProviderReady=0
[two callers  ]   1390 ms  caller 1 (its poll reads ERROR): failed, Provider error: Circuit breaker rejected: open for 0ms due to delegate state poll reported unhealthy, resets after 1000ms
[two callers  ]   1799 ms  caller 2 (the probe): failed, Provider error: Circuit breaker: delegate failed: Evaluation timed out
[two callers  ]   2069 ms  caller 1 (its poll reads READY): answered true
[two callers  ]   2080 ms  == the circuit has closed again: status=Stale sdk=STALE breaker.getState=READY onProviderReady=0
[two callers  ]   8224 ms  == after 6000 ms of traffic, 56 calls answered, 0 failed: status=Stale sdk=STALE breaker.getState=READY onProviderReady=0
[two callers  ]   9549 ms  == after the later outage: status=Ready sdk=READY breaker.getState=READY onProviderReady=1
```

- **The bug:** the lines at 2080 and 8224 ms show the circuit closed and calls answered, with the status still Stale and no READY.
- **Correct behaviour:** the same outage with no poll during the probe (`control`) ends with `status=Ready` and one READY.
- **It is the right bug:** "open for 0ms due to delegate state poll" shows the poll re-opened the half-open circuit. The circuit closed 679 ms later, inside the 1 s reset timeout, and this provider cannot send events. Only the polled READY can have closed it, as in states 24-25 and 33-38 of the counterexample.
- **It does not recover:** the status was still wrong after 6 s (six reset timeouts) with polls and calls running.
- **Default settings:** I simulated 40 outages of 33 to 65 s in which calls hang, at 50 requests a second.
  - 12 were still STALE 95 s after the service came back; four runs gave 12 to 16.
  - I did not measure services that fail fast, where the window is much smaller.
- **Cause confirmed:** with the fix below, in a separate clone, all 10 tests pass and 0 of 40 outages stick.

**Checklist**

1. **Level 0 or 1 alone?** Yes, Level 0: public API, real clock, nothing injected. Two scenarios use a provider whose `getState()` takes 150 or 300 ms. The others don't, and the default-settings run times nothing against the breaker.
2. **Injected pre-condition?** Not applicable; none was used.
3. **Who sees a wrong outcome?**
   - `FeatureFlags.providerStatus` (`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:312`) returns `Stale`.
   - `onProviderReady` handlers (`core/src/main/scala/zio/openfeature/internal/EventBridge.scala:450`) never run.
   - The SDK client's state and a multi-provider chain over the breaker are wrong too.
   - When the status sticks at `Error`, the readiness gate from `docs/optimizely.md` (`examples/docs/src/main/scala-3/snippets/Optimizely.scala:97`) answers false for a healthy application.
4. **Permanent or masked?** Nothing in the library or SDK re-sends the status.
   - It ends only with a later outage that a probe closes, or a READY event from the provider.
   - That event does mask the bug for an `EventProvider` that announces its recovery after the poll (`control event`).
   - Plain providers and anything behind `DeferredProvider` have no such event, so this is not `MASKED`.

## Recommendation

Report the close: let `resetIf` return whether it closed the circuit, and have `doCheckDelegateState` emit READY under `emissionLock` when it did. Call `getState()` before taking the lock, because the provider can block there. The patch is `confirmation/MC-1/notes/candidate-fix.patch`; the 439 existing `extras` tests pass with it. The new spec can become the regression test.

- **To decide:** should a circuit that a poll opens also send STALE? The patch reports only the close, so a circuit that a poll opened from closed would send a READY with no STALE before it. I would report both, though subscribers would then see a STALE they don't get today. I have not tested that variant.
- **Docs:** `docs/extras.md:198-199` says a circuit opened by failures closes only through a successful probe. A poll taking over breaks that too, and the patch doesn't change it.

`investigation.md` and `issue.json` (validated) are in `confirmation/MC-1`.
