# MC-1

Status: REPRODUCED
Run: zof-acquire-1

The bug is real and reproduced. A plain release of a `fromAcquireAsync` layer, through the public API, closes the fresh fallback's resources before the fallback is shut down, while the stack it belongs to is still serving. That shows up on every run, with no timing help needed.

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:708

## Description
After the real provider is acquired, a forked fiber builds the fresh fallback with `restore(fallback)` (line 708) and composes the two into a stack. That fiber is started with `.forkScoped` (849), so its `Scope` is the layer's own. The fresh fallback's finalizers are therefore registered after every finalizer the build registered:
- the acquisition finalizer (805-811)
- the first fallback (814)
- the scope finalizer that shuts the API down (245, 80-81)
- the probe (836)
- the fiber's interrupt (849)

In ZIO 2.1.27 a scope runs its finalizers last-registered first, and runs one added after the release started immediately (`Scope.scala:265-277, 321-358`). So at layer release the fresh fallback's resources close before anything else:
- **Live owning instance:** they close while the stack still serves. The fallback is shut down afterwards, through the API shutdown.
- **Release during compose or initialize:** the fallback is shut down after its `Scope` has closed. This happens at line 711 when compose throws, or in the acquisition finalizer otherwise.
- **Release just before the switch:** the uninterruptible switch (726-730) can still flip to that stack after the release began.

The first fallback and `acquire`'s provider get the correct order in the same runs.

## Trigger scenario
1. Call `FeatureFlags.fromAcquireAsync(acquire, fallback, FeatureFlagsConfig.default.withIsolatedApi, AcquireConfig.default)`. The `fallback` keeps a resource in the `Scope` it is given (`ZIO.acquireRelease(open)(close)`); its `URIO[Scope, _]` type invites exactly that.
2. Wait for the swap (`AcquireStatus` = `Live`).
3. Release the layer, as happens on every application shutdown.

The racy paths are a release during the stack's compose or `initialize()`, or just before the switch. Each counterexample has a matching test:

| Counterexample | Tests |
|---|---|
| bfs2 | A, B |
| bfs1 | F (bfs1's own step order: release begins while the fallback is being built, compose throws, outcome `Failed`), plus C, C2, E |
| bfs3 | D |
| shared_bfs1 | E' |
| shared_bfs2 | Same code path as D; not run separately on a shared API |

## Developer intent
- **Code comment, `FeatureFlagsFactories.scala:799-802` (#817):** the acquisition finalizer is placed "so it runs after the fiber's interrupt and the API's shutdown: a serving provider stops before its resources go away, and the fiber cannot swap in a provider whose resources are gone."
- **Scaladoc, `FeatureFlags.scala:1106-1109`:** `acquire`'s `Scope` "closes after the provider's `shutdown()`". The `fallback` parameter gets no such ordering statement.
- **Issue #813, fixed by #817:** it reported this exact inversion for `acquire`'s `Scope` (root cause 4, expected "After") and treated it as a bug. The fix gave `acquire` its own scope but left the fresh fallback on the layer's.
- **Tests:** `AcquireOwnershipSpec:139-152` asserts the provider shuts down before its resource closes. Every fallback in those specs has no `Scope` finalizer, so the fresh fallback's ordering is untested. `formal/acquire` checks the ordering only for `acquire`'s provider.
- **Shared API:** there, the scaladoc (1092-1094) accepts a `Scope` closing at release while the provider stays bound. So I only claim the release-overlap paths for a shared API, not the plain Live release.
- **Prior reports:** I searched issues and PRs (open, closed and merged, through #1117) and `git log` since #817. Nothing reports this; #813/#817 is the same shape at a different site, and it is fixed.

## Reproduction result
I ran `bash repro/test_bugMC-1_fresh_fallback_scope.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.FreshFallbackScopeReproSpec"` on JDK 21.0.5 against revision 15b2e35. The worktree was left clean. Output excerpt from `repro/MC-1.log`:
```
[MC-1] A: state while built = Live; fb-flag = value=true reason=Static errorCode=-; real-flag = value=true reason=Static errorCode=-
[MC-1]    0  fb1.shutdown(store open)
[MC-1]    1  fb2.store.closed
[MC-1]    2  real.shutdown
[MC-1]    3  fb2.shutdown(store ALREADY CLOSED)
[MC-1]    4  fb1.store.closed
[MC-1]    5  real.resource.closed
  + A [L0, CE bfs2] release of a Live owning instance closes the fresh fallback's store before its shutdown
[MC-1] B: release held at AcquireReleaseInterrupted; trail so far = fb1.shutdown(store open), fb2.store.closed
[MC-1] B: during release: acquire state = Live
[MC-1] B: during release: real-flag = value=true reason=Static errorCode=-
[MC-1] B: during release: fb-flag   = FAILED with ProviderError(zio.openfeature.internal.ProviderReportedError: No provider successfully responded. Provider errors: [real: FLAG_NOT_FOUND (real: no flag fb-flag), fb2: GENERAL (fb2: read after close)])
  + C [L1 probe hold at AcquireComposed, CE bfs1] a release during compose shuts the fresh fallback down after its store closed
  + C2 [L1 blocking compose, CE bfs1 via line 711] compose throwing during a release shuts the fresh fallback down after its store closed
  + E [L0, CE bfs1] a release while the stack initializes shuts the fresh fallback down after its store closed (owning)
  + E' [L0, CE shared_bfs1] the same on a shared API
[MC-1] D: after initialize() returned: acquire state = Live; trail = fb2.store.closed, fb1.shutdown(store open), switched (onSwapped)
[MC-1] D: fb-flag   = FAILED with ProviderError(zio.openfeature.internal.ProviderReportedError: No provider successfully responded. Provider errors: [real: FLAG_NOT_FOUND (real: no flag fb-flag), fb2: GENERAL (fb2: read after close)])
[MC-1] F: outcome while the release is still running = Failed(java.lang.RuntimeException: compose boom)
[MC-1] F: trail at that point = fb2.store.closed, fb2.shutdown(store ALREADY CLOSED), real.shutdown, real.resource.closed
9 tests passed. 0 tests failed. 0 tests ignored.
```
- **The bug:** `fb2.store.closed` comes before `fb2.shutdown(store ALREADY CLOSED)` in every test.
- **Controls:** in the same runs, `fb1` (same fallback code, first instance) and `real` close in the correct order.
- **Evaluation failure (B, D):** the stack reads `Live` and the real provider answers, but a flag the fallback served `true` a moment earlier now fails.
- **Determinism:** 5 back-to-back runs, each 9/9 passed with runner exit 0 (`repro/MC-1.repeat.log`).

Each test passes when the bug shows. A, E, E' and O use only the public API; B, C, C2, D and F add timing help only. Test O is an observation, not a defect: after a failed initialize, the fresh fallback's store stays open until release (it closes in the right order, just late).

## Recommendation
Give the fresh fallback a `Scope` of its own, as #817 did for `acquire`:
- **Create it on the fiber:** in `constructAndSwitch`, call `Scope.make` inside the existing mask and keep it in a `Ref` beside `owned`/`candidate`. Run `fallback` in it; close it if `fallback` fails.
- **Close it only after the fallback is shut down,** in three places:
  - the acquisition finalizer (805-811), after `shutDownOwned`, which already runs after the API shutdown;
  - `discardOwned`, after the stack shuts down;
  - the line-711 path, after `shutDownOwned(freshFallback)`.
- **Document the rule** in the `fallback` scaladoc and in `docs/providers.md`.
- **Add regression tests:** add tests A–F to `AcquireOwnershipSpec` with a fallback that keeps a resource.
- **Port the invariants:** move the three invariants into `formal/acquire`.

## Checklist
1. **Did Level 0 alone trigger it?** Yes. Test A uses only the public `FeatureFlags.fromAcquireAsync`, a fallback built with `ZIO.acquireRelease`, and a normal `Scope.close` after `Live`. E and E' are also pure Level 0. The other tests add only timing help: the existing `LifecycleProbe` hold, or latches in user-supplied compose, `initialize()` or resource close.
2. **Level 2/3 used?** No.
3. **Who sees a wrong outcome?**
   - The fresh fallback's own `shutdown()` runs against closed resources. The library calls it via the API shutdown (`FeatureFlagsFactories.scala:80-81`), the acquisition finalizer (805-811), or line 711.
   - Application code evaluating flags through `FeatureFlags.booleanDetails` (`FeatureFlags.scala:41-47`) gets `ProviderError(... fb2: read after close)` instead of the fallback's value, while the status reads `Live`. In test D, `Live` and `onSwapped` are also reported after the release began.
4. **Permanent, or masked?** Permanent. The shutdown has already run against closed resources, and the failed evaluations are returned to their callers. Nothing later corrects either: the shutdown wrapper only logs a failure, and the once-only chain shutdown fixes how many times it is called, not the order. The only limit is that flags the real provider answers never reach the fallback.

Files are in `.specular-output`:
- `repro/test_bugMC-1_fresh_fallback_scope.scala` (the test spec)
- `repro/test_bugMC-1_fresh_fallback_scope.sh` (runner)
- `repro/test_bugMC-1_repeat.sh` (repeat runner)
- `repro/MC-1.log`
- `repro/MC-1.repeat.log`
- `confirmation/MC-1/investigation.md`
- `confirmation/MC-1/confirmation.md`
- `confirmation/MC-1/issue.json` (`specular findings validate`: valid)
