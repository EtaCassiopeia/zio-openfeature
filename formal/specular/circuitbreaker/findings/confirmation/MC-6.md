# MC-6

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/CircuitBreakerProvider.scala:230
- **Reproduction test**: `repro/test_bugMC-6_reinit_keeps_circuit_open.sh` (runs `test_bugMC-6_reinit_keeps_circuit_open.scala` and `test_bugMC-6_reinit_optimizely.scala`), Level 0
- **Persistent record**: `confirmation/MC-6/issue.json` (passes `specular findings validate`); full notes in `confirmation/MC-6/investigation.md`

## Description

When the delegate's `initialize()` throws, `doInitialize` trips the breaker as `External` (`CircuitBreakerProvider.scala:237`). If `initialize()` then runs again on the same wrapper and succeeds, nothing takes that trip back. The poll at the end reads `READY`, but `resetIfOpenedBy(Polled)` (`:472`) leaves an `External` circuit open.

The SDK still records `READY`, so the application gets a client with status `Ready` whose every evaluation fails with `Circuit breaker rejected`. This lasts for the rest of `resetTimeout` (30 s by default), counted from the first failure. With `resetTimeout = Infinity` it lasts until the delegate itself emits `READY`.

## Trigger scenario

1. A `CircuitBreakerProvider` is registered in a `FeatureFlagRegistry`, and its backend is down.
2. `getClient` fails because the delegate's `initialize()` threw. The circuit is now `Open(External)`.
3. The backend recovers and the application calls `getClient` again within `resetTimeout`. The registry runs `initialize()` again on the same instance (`FeatureFlagRegistry.scala:285-286`, `ProviderStateAccess.scala:52-53`), and it succeeds.
4. `awaitReady` accepts `Ready` (`FeatureFlagRegistry.scala:367-368`) and hands out the client. Every read is rejected.

This matches counterexample states 2–16. `defaultClient` and a breaker around a `multiProvider` chain take the same path.

## Developer intent

- **The retry is a documented feature:** the next `getClient` runs `initialize()` again (`docs/providers.md:305-308`).
- **The `External` trip is deliberate, but only against polls:** the comment at `:234-235` and `CircuitBreakerTripSourceSpec.scala:94-104` say a polled `READY` must not undo a failed `initialize()`. No test or doc covers a later `initialize()` that succeeds.
- **The same end state was already treated as a bug:** #1142 says "every evaluation is rejected with `Circuit breaker rejected` while readiness checks pass".
- **How it arose:** #484 (2026-10-23) made the trip immune to polls, and #587 (2026-10-28) added the same-instance retry.

**Prior reports:** I searched open and closed issues and PRs up to #1224 and found none for this mechanism. The closest is #1223 (open), about a status event delivered late after a rollback. No event is involved here, and the fix planned there would not close an open circuit. `doInitialize` is unchanged on upstream `main` (`c7611c2`); I did not run the test there.

## Reproduction result

PASS: the bug triggers. The "finding" tests assert the defect, and the "control" tests assert normal service. Excerpt from `repro/test_bugMC-6_reinit_keeps_circuit_open.log`:

```
source: 85046bc2188b10d48690d5d7a7eb1c93340d9a11, changes to tracked files: 0

[default] getClient #1 -> FAILED: Provider initialization failed: Provider entered an error state during initialization; delegate initialize() calls: 1, getState polls: 0
[default] getClient #2 -> client; delegate initialize() calls: 2, getState polls: 1; client status: Ready; the registered provider's getState: ERROR
[default] reads rejected: 117, the last at 29816 ms; first served at: 30069 ms; client status during the reads: Ready; evaluations that reached the delegate: 1
[default] first error: Provider error: Circuit breaker rejected: open for 112ms due to delegate reported unhealthy state, resets after 30000ms
[infinite] reads rejected: 189, the last at 20069 ms; first served at: never; client status during the reads: Ready; evaluations that reached the delegate: 0
[infinite] getState polls by now: 190, all READY; getClient #3 -> the same client: true; delegate initialize() calls: 2
[infinite] then the delegate emits PROVIDER_READY by itself -> served: true
[control: no breaker] reads rejected: 0, the last at -; first served at: 5 ms; client status during the reads: Ready; evaluations that reached the delegate: 1
[control: delegate emits READY] reads rejected: 0, the last at -; first served at: 65 ms; client status during the reads: Ready; evaluations that reached the delegate: 1
8 tests passed. 0 tests failed. 0 tests ignored.

[optimizely] host answers 503. getClient #1 -> FAILED: Provider initialization failed: Provider entered an error state during initialization; Optimizely state: ERROR
[optimizely] host answers 200. getClient #2 -> client; client status: Ready; Optimizely state: READY; breaker's own getState: ERROR
[optimizely] asked directly, Optimizely answers lifecycle_flag = true (TARGETING_MATCH)
[optimizely] reads rejected: 58, the last at 29593 ms; first served at: 30107 ms; client status during the rejected reads: Ready
1 tests passed. 0 tests failed. 0 tests ignored.
```

The second block uses the library's real Optimizely provider with the default breaker config. The only thing that changes is the local datafile host answering 503, then 200.

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0: public API, default ticker, real clock.
2. **Level 2/3 pre-condition:** not applicable; no state injection or source patch was used.
3. **Real consumer:** the application's `ff.boolean(...)` call (`FeatureFlags.scala:98`) fails with `ProviderError` (`Evaluator.scala:588-590`), after `FeatureFlagRegistry.scala:367-368` accepted the client as `Ready`.
4. **Permanent or later resolved?**
   - **Default config:** bounded. The breaker's own probe ends it, but every read in the window has already failed and is not corrected.
   - **`resetTimeout = Infinity`:** permanent unless the delegate emits `READY`; a third `getClient` returns the same client without initializing again.
   - Nothing masks it in either case.

## Recommendation

Reset the breaker before the delegate's `initialize()` runs (`confirmation/MC-6/proposed-fix.patch`, not applied to the worktree):

```scala
breaker.reset()
try {
  runDelegateInit
  checkDelegateState()
}
```

**Tested on a scratch copy:**
- Every case above is served on the first read, and the controls still pass.
- 221 existing tests in 16 breaker and wrapper specs pass.
- `CircuitBreakerReplaySpec` passes 7 of 8. The eighth is a coverage check that also fails on unmodified code, because I supplied only the 7 regression behaviours.
- I did not run the full `sbt test` with the patch.

**Don't put the reset after `runDelegateInit`.** That drops a `STALE` or `ERROR` the delegate sends during a successful `initialize()`, which `docs/extras.md:203-205` relies on. The existing `BreakerStaleReportingSpec` still passed with that version, so it may not catch the mistake.

**Behaviour changes to accept (from reading the code):**
- The circuit is closed while a second `initialize()` runs, as it is during a first one.
- `resetTimeout` counts from the latest failed attempt instead of the first.

The fix should also come with a fail-then-succeed test, a sentence in `docs/extras.md`, and an update to the comment at `:234-235`.
