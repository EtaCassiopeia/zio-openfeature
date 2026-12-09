# CR-D-4

Status: REPRODUCED
Run: zof-acquire-1

Reproduced at Level 0, using only the public API. In all three triggers (the instance's own `shutdown`, retirement by the API owner's `shutdown`, and retirement by the owner's layer release), `fromAcquireAsync` reports a failure that blames a `setProvider` nobody called. The repro test passed 5/5 on two runs and on three more consecutive runs. The persistent `issue.json` validates (`"valid": true`).

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Low. The finding said Medium, but the only harm is a wrong failure cause in a public status and callback. There is no leak, no double shutdown and no wrong flag value.
- **Location**: core/src/main/scala/zio/openfeature/internal/FeatureFlagsFactories.scala:731

## Description
`constructAndSwitch` turns every `false` from `FeatureFlagsLive.switchProvider` into `IllegalStateException("provider replaced by setProvider before the acquired provider was swapped in")` (`FeatureFlagsFactories.scala:731-737`). `recordConstructionOutcome` then stores it as `AcquireState.Failed(e)` and passes it to `onConstructionError(e)` (`:750-767`).

The lifecycle step can refuse the switch for two reasons (`LifecycleState.scala:293-301`):
- `Refusal.NotInstalled`: a user `setProvider` replaced the switch.
- `Refusal.Closed`: the instance was shut down.

`switchProvider` throws the reason away (`FeatureFlagsLive.scala:1060`), so a shutdown or retirement is reported as a setProvider replacement. The real cause is not logged anywhere. `Failed` is terminal, so the wrong cause stays for the life of the layer. Handling of the providers themselves is correct: the stack is discarded and the real provider is shut down once.

## Trigger scenario
1. Build `FeatureFlags.fromAcquireAsync` with a real provider whose `initialize()` takes a while (like a first remote fetch). The construction fiber sits in `boundedInitialize` (`FeatureFlagsFactories.scala:718-725`) and does not hold `swapLock`.
2. During that wait, one of these completes:
   - **A:** the instance's own `FeatureFlagsAdmin.shutdown`.
   - **B:** for a non-owning instance (`withDomain`, global API), the API owner's `shutdown`, which calls `retireSiblings` and then `retire` (`FeatureFlagsLive.scala:1120,1126`, `ApiInstances.scala:179-180`).
   - **B':** the API owner's layer release (`FeatureFlagsFactories.scala:75`), which retires it the same way.

   In each case `ShutdownCompleted` marks the instance shut down (`LifecycleState.scala:384`).
3. `initialize()` returns. The switch is refused with `Refusal.Closed`, and the setProvider exception becomes `Failed` and goes to `onConstructionError`.

The "scope closed" half of `Refusal.Closed` can't happen on this path: on release, the construction fiber is interrupted before the instance is marked closed.

## Developer intent
- **The message went stale.** It was written in #519 (`40c1ad6`), when only a setProvider could refuse the switch, so it was accurate then.
- **#667** (`0450505`) added the shutdown refusal. Its comment and `CHANGELOG.md:679` say the composed provider is discarded on purpose, but the message was not updated.
- **#740** (`e540812`) rewrote the `switchProvider` doc to name both causes ("the instance shut down or closed, or a user `setProvider` installed another provider first", `FeatureFlagsLive.scala:1047-1049`). The caller's message still names only one.
- **Docs** (`docs/providers.md:264-266`, `FeatureFlags.scala:1086-1087`) cover only the setProvider case.
- **Tests** pin the message only after a real `setProvider` (`AcquireNoNotReadyWindowSpec:282-330`, `AcquireOwnershipSpec:663-680`). None shuts the instance down or retires it during acquisition.
- **Tracker:** I searched upstream issues and PRs in `EtaCassiopeia/zio-openfeature`, including PRs merged 2026-12-08/09 (#1105, #1114, #1116, #1117). Nothing reports this mechanism; #1081 mentions only the setProvider refusal. The persistent-findings lookup found no record.

## Reproduction result
**Level 0.** The test calls only `fromAcquireAsync`, `fromProvider`, `shutdown`/`setProvider`, a layer release, `AcquireStatus.get`, `providerStatus`, `providerMetadata` and `withOnConstructionError`. It uses no probes, no internal calls, no state injection and no source patch. A latch inside the provider's `initialize()` is the only timing control.

Command (JDK 21.0.5): `bash repro/test_bugCR-D-4_switch_refusal_blames_setprovider.sh`, which runs `sbt -batch … "core/testOnly zio.openfeature.CRD4SwitchRefusalBlameSpec"` in the worktree.

```
[CR-D-4][baseline] AcquireState = Live, served by 'real-baseline', onConstructionError runs = 0
[CR-D-4][A] shutdown() returned; status = NotReady; AcquireState = Constructing; real initialize() still running = true
[CR-D-4][A] setProvider calls made by this test: 0
[CR-D-4][A] providerMetadata.name after the outcome = 'fb' (never replaced)
[CR-D-4][A] onConstructionError received: java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in
[CR-D-4][A] AcquireStatus.get = Failed(java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in)
[CR-D-4][A] real provider shutdown() calls = 1
[CR-D-4][B] owner.shutdown() returned; acquiring instance status = NotReady; AcquireState = Constructing; real initialize() still running = true
[CR-D-4][B] setProvider calls made by this test: 0
[CR-D-4][B] providerMetadata.name after the outcome = 'fb' (never replaced)
[CR-D-4][B] onConstructionError received: java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in
[CR-D-4][B] AcquireStatus.get = Failed(java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in)
[CR-D-4][B'] owner layer released; acquiring instance status = NotReady; AcquireState = Constructing; real initialize() still running = true
[CR-D-4][B'] onConstructionError received: java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in
[CR-D-4][B'] AcquireStatus.get = Failed(java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in)
[CR-D-4][control] after a real setProvider: providerMetadata.name = 'other-C'
[CR-D-4][control] onConstructionError received: java.lang.IllegalStateException: provider replaced by setProvider before the acquired provider was swapped in
5 tests passed. 0 tests failed. 0 tests ignored.
== exit 0
```

- **The bug:** the A, B and B' lines "onConstructionError received: …replaced by setProvider…" and "AcquireStatus.get = Failed(…)". No `setProvider` was called, and the provider name still reads `'fb'`, so nothing replaced the switch.
- **The actual cause:** the lines before them show the instance had already gone `NotReady` (shut down or retired) while the real `initialize()` was still running.
- **The control:** a genuine `setProvider` produces the identical exception, so a consumer cannot tell the causes apart.
- **The baseline:** the same setup goes `Live` when nothing interferes.
- **Expected:** a cause that names the shutdown or retirement.
- **Determinism:** `repro/CR-D-4.repeat.log` shows `exit 0` and 5/5 passing on each of the three extra runs.

## Recommendation
- **Return the reason.** Have `switchProvider` return the `Refusal` instead of `false`, and build the error from it:
  - `NotInstalled` keeps today's message.
  - `Closed` reports the shutdown or retirement, e.g. `ProviderSwapFailed(FeatureFlagError.ProviderNotReady(NotReady))`, which matches `refused(Refusal.Closed)` at `FeatureFlagsLive.scala:981`.
- **Decide on the callback.** A refusal caused by the user's own `shutdown` currently reaches `onConstructionError`, which is often wired to alerting. Choose whether it should.
- **Document and test.** Describe the outcome in `docs/providers.md` and the scaladoc, and keep scenarios A, B and B' as regression tests.

## Checklist
1. **Level 0 or 1 alone?** Yes, Level 0: public API only, with latch timing.
2. Not applicable; no Level 2 or 3 was used.
3. **Who sees the wrong outcome?** The user's `AcquireConfig.onConstructionError`, called at `FeatureFlagsFactories.scala:763`, and `AcquireStatus.get`/`changes` (`AcquireStatus.scala:44-48`) reading the `Failed` set there. The test observes both directly.
4. **Permanent?** Yes. `Failed` is terminal (it is written only from `Constructing`, `:762-765`), the callback runs once, and nothing rewrites or masks the cause.

Files are in `.specular-output`:
- `repro/test_bugCR-D-4_switch_refusal_blames_setprovider.scala` and `.sh` (the `.sh` copies the spec into the worktree's test sources)
- `repro/CR-D-4.log`, `repro/CR-D-4.repeat.log`
- `confirmation/CR-D-4/investigation.md`, `confirmation.md`, `issue.json`
