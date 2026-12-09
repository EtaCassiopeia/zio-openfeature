# CR-G4

Status: REPRODUCED
Run: zof-acquire-1

CR-G4: an interrupted `fromAcquireAsync` layer build never shuts the first fallback down

- **Source**: Code Review
- **Novelty**: NEW
- **Location**: `core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:814`. The window runs from `firstFallback <- fallback` to the point where `build` binds the switch in the SDK (`FeatureFlagsFactories.scala:294` → `ProviderRegistration.scala:555-562`).
- **Severity**: Low (filed as Medium). The leaked fallback was never initialized, so it only keeps what it acquired at construction, until a `shutdown()` that never comes. Only 17–20 of 600 randomly timed interrupts hit the window.
- **Reproduction**: `repro/test_bugCR-G4_interrupted_build_first_fallback.scala` plus its `.sh` runner. Logs are in `repro/CR-G4.log` and `repro/CR-G4.repeat.log`. The case without latches is Level 0; the pinned cases are Level 1.

## Description
`fromAcquireAsync` runs the user's `fallback` in the layer's interruptible body (FFF:814). It wraps the result in a switch (FFF:817), and only binds that switch in the SDK inside `build`, at `registerThenAwait` (FFF:294). Between `fallback` returning and that binding, nothing owns the first fallback:
- The acquisition finalizer (FFF:805-811) holds only the provider `acquire` returns.
- The owner's `api.shutdown()` in `scopeFinalizer` (FFF:80-81) only reaches providers the API holds.
- `retire` (FeatureFlagsLive.scala:1126) and `releaseLeftBehind` (ApiInstances.scala:156-177) never touch it.

So if the building fiber is interrupted in that window, the layer's Scope closes and nobody ever calls the first fallback's `shutdown()`: not the layer, and not the API's owner. This holds for owning and non-owning instances.

The rest of the hypothesis did not hold:
- **Shut down twice:** never, in 1,800 latch-free rounds or in the controls.
- **Out of order (owning):** never.
- **Switch left bound:** once the switch is bound, the owning API shutdown releases it. A non-owning switch stays bound for the API's owner, which is the documented trade-off (FF:1092-1094).
- **The instance:** it never escapes the build; the scope finalizer marks it closed once it exists.

## Trigger scenario
1. An app builds `FeatureFlags.fromAcquireAsync(...)` together with another layer. `ZLayer.make` and `++` build them in parallel.
2. The layer runs `fallback` (FFF:814), wraps it in the switch (FFF:817) and enters `build`. There it registers `scopeFinalizer` (FFF:245) and reads the switch's name, which calls the fallback's `getMetadata()` (FFF:136, MP:377).
3. The other layer fails, so ZIO interrupts the feature-flags build before the switch is bound. If `fallback` was still running (blocking or uninterruptible), the interrupt is taken the moment it returns.
4. The Scope closes: `scopeFinalizer` runs (an owning instance shuts down an API that does not hold the switch), then the fallback's own finalizers, then the acquisition finalizer, which owns nothing.
5. The first fallback is never shut down, and no later API teardown can reach it.

## Developer intent
- **The library promises to shut the first fallback down.** The ScalaDoc (FF:1082-1083) says "the switch shuts the replaced first fallback down". `AcquireNoNotReadyWindowSpec.scala:263-285` asserts it is shut down exactly once. The documented example registers no shutdown of its own (`ZIO.succeed(EnvVarProvider())`).
- **The same risk is handled elsewhere.** The fresh fallback is "owned from the moment it exists" and protected by a mask (FFF:705-715). `abandonable` (FFF:530-536) handles a value lost to an interrupt. A failed (non-interrupted) build shuts its own registration down (FFF:275-293), but `tapError` does not run on interruption.
- **The opposite claim comes from the modeling brief, not the code or docs.** The brief's "nothing has been acquired before `forkScoped`" (`modeling-brief.md:245`) is what the run refutes.
- **No prior report.** I searched upstream issues and PRs in all states, through PR #1120 merged 2026-12-09. Nothing covers this mechanism; the nearest are #813, #636 and #885/#923.

## Reproduction result
**Command:** `repro/test_bugCR-G4_interrupted_build_first_fallback.sh`. It copies the spec into the unmodified checkout `15b2e35` and runs `sbt -batch "core/testOnly zio.openfeature.CrG4InterruptedAcquireBuildSpec"` on JDK 21.0.5. It ran three times. Every case builds through the public `FeatureFlags.fromAcquireAsync`, and the test's own fallback counts its `shutdown()` calls.

```
[CR-G4] control 1 (normal build + release, owning): outcome=Failed(java.lang.RuntimeException: real provider unavailable); worker thread alive=false; fb-control-normal: shutdown() calls = 1, initialize() calls = 1, getMetadata() reads = 6, trail = [initialize, shutdown, scope.closed]
[CR-G4] control 2 (interrupt after bind, owning): build exit interrupted=true; fb-control-bound: shutdown() calls = 1, initialize() calls = 1, getMetadata() reads = 5, trail = [initialize, shutdown, scope.closed]
[CR-G4] BUG A (interrupt before bind, owning): build exit interrupted=true; worker thread alive 4 s after the layer's Scope closed=true; fb-owning-before-bind: shutdown() calls = 0, initialize() calls = 0, getMetadata() reads = 1, trail = [scope.closed]
[CR-G4] BUG B (interrupt while fallback runs, owning): build exit interrupted=true; fb-owning-at-return: shutdown() calls = 0, initialize() calls = 0, getMetadata() reads = 0, trail = [scope.closed]
[CR-G4] BUG C (interrupt before bind, non-owning): build exit interrupted=true; domain slot unbound=true; after the owner's api.shutdown(): fb-nonowning-before-bind: shutdown() calls = 0, initialize() calls = 0, getMetadata() reads = 1, trail = [scope.closed]
[CR-G4] control 3 (interrupt after bind, non-owning): build exit interrupted=true; switch still bound in the domain slot=true; shutdowns before the owner's teardown=0; after: fb-nonowning-bound: shutdown() calls = 1, initialize() calls = 1, getMetadata() reads = 6, trail = [initialize, scope.closed, shutdown]
[CR-G4] LEVEL 0: rounds=600, first fallbacks built=600, shut down once=580, NEVER shut down=20 (of which past the name read FFF:136=16, lost before it=4; ever initialized/bound=0; Scope closed with no shutdown=20), shut down more than once=0, Scope closed before shutdown=0, Scope never closed=0
7 tests passed. 0 tests failed. 0 tests ignored.
[runner] exit status: 0
```

- **The defect** shows in BUG A, B, C and LEVEL 0: `shutdown() calls = 0` with only `[scope.closed]` on the trail. The other two runs leaked 17/600 (repeat log) and 18/600 (first run), with zero double shutdowns or out-of-order closes.
- **A concrete consequence** shows in BUG A: the fallback's worker thread, started at construction and stopped by `shutdown()`, is still alive after the Scope closed. In control 1 the same provider's thread stops.
- **The controls** show the correct behaviour on the paths next to the window.

**Checklist**
1. **Did Level 0 alone trigger it?** Yes. The LEVEL 0 case uses only the public factory, `ZLayer.++` and a sibling layer that fails; 17–20 of 600 rounds leaked.
2. **State injection or source patch?** Neither was used.
3. **Who sees the wrong outcome?** The provider passed as `fallback`. The library takes over its `shutdown()` (FF:1082-1083; `AcquireNoNotReadyWindowSpec.scala:263-285`) and never calls it. Whatever the provider runs from construction keeps running (BUG A's thread). For a non-owning instance, the API owner's teardown (FF:1092-1094) misses it too (BUG C).
4. **Is it permanent?** Yes, and nothing masks it. The switch is bound in no slot, the orphan list and `leftBehind` don't hold it, and `retire` shuts no provider down. The count stays at 0 after the API shutdown, after the owner's `api.shutdown()`, and 2–4 s later.

## Recommendation
**Fix: give the first fallback an owner from the moment it exists.**
1. Run `fallback`, the switch's construction and the ownership record as one uninterruptible step, the way `acquireRelease` runs its acquire. `restore(fallback)` is not enough, because a pending interrupt is taken as soon as `fallback` returns (BUG B).
2. Right after that step, register a bounded finalizer that shuts the **switch** down unless the build completed.
   - Shutting down the switch rather than the raw fallback reaches the fallback only once per cycle, so it can't double up with the owner's `api.shutdown()` (MP:227-259).
   - Registered there, it runs after `scopeFinalizer` and before the fallback's own finalizers. So the order stays: API shutdown, then the switch, then the fallback's resources.
3. Treat an interrupted non-owning build the way `failedBuild` treats a failed one (FFF:275-293).

**Regression tests:** keep BUG A/B/C as tests, each asserting exactly one `shutdown()` before `scope.closed`.

**Untested, worth checking:**
- The fresh fallback's `restore(fallback)` at FFF:708 has the same shape on the release path.
- `EventBridge.startEventBridge` attaches its handlers (EventBridge.scala:316-322) one step before it registers their finalizer (:325).

Files are in `.specular-output`:
- confirmation/CR-G4/investigation.md
- confirmation/CR-G4/verdict.md
- confirmation/CR-G4/issue.json (validated)
- repro/test_bugCR-G4_interrupted_build_first_fallback.scala
- repro/test_bugCR-G4_interrupted_build_first_fallback.sh
- repro/CR-G4.log
- repro/CR-G4.repeat.log
