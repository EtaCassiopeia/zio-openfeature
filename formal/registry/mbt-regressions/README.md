# Behaviours the registry replay must keep catching

`<topology>/target-*.ndjson` are the shortest behaviours of `../Generate.tla` that reach a leak shape random walks reach only by luck. `../targets.py` writes them from the statements in `../Targets.tla`. The replay reads a behaviour's topology from its directory, `registry` or `shared`. `RegistryReplaySpec` replays them with the generated set. `../codemutants.py` re-plants each fix and requires it to be caught by these behaviours on their own, as well as by the generated set.

| target | topology | the fix it keeps |
|---|---|---|
| `retry-left-behind-released` | registry | a retry with another provider leaves the failed build's wrapper behind (`FeatureFlagRegistry`'s `buildClient`), and the registry's close releases it |
| `sibling-wrapper-not-orphaned` | shared | the owner's timed-out swap leaves a wrapper an open sibling's named slot holds to that sibling (`OrphanedProviders.heldByVisibleSlot`) |
| `left-behind-released-at-owner-close` | shared | the owner's close releases a wrapper a non-owner's timed-out swap left behind, whose late `initialize()` failed (`ApiInstances.releaseLeftBehind`) |
| `swap-off-refused-as-queued` | shared | a swap to a provider a sibling's swap in flight is moving off, held by no slot, is refused before anything changes (`ApiInstances.claimSwapOff`, `ShutdownQueued`): the SDK queued its shutdown at that swap's binding |
| `retry-refused-as-queued` | registry | a retry with another provider off a provider a swap in flight is moving off is refused before anything changes (`ProviderRegistration.claimReplaced`, `ShutdownQueued`): the SDK would queue its shutdown behind the retry, and the swap's rollback would bind it again |
| `reused-api-swaps-the-default-beside-a-build` | shared | the API's shutdown forgets what its slots held (`ApiInstances.forgetBindings`): a build on the API built again does not claim the default slot's provider, and that slot's swap off it goes ahead |
| `stale-close-spares-a-reused-api` | shared | an owner's scope close that comes after its `shutdown` leaves the API, built on since, alone (`FeatureFlagsFactories`' `scopeFinalizer`, `apiTornDown`) |
| `timed-out-retry-releases-the-replaced` | registry | a retry with another provider that times out releases the failed provider it replaced (`FeatureFlagRegistry.releaseReplacedFailure`) |

After a change to the model, `Generate.tla` or `Targets.tla`, rerun from `..`:

```
python3 targets.py tla2tools.jar CommunityModules-deps.jar mbt-regressions
```

## Turning a counterexample into a regression

A counterexample from checking `Registry.tla` itself has no `act` labels, so the replay cannot drive it, and its labels must not be guessed. Instead:
1. State the violated property, or "this step never happens" for the shape it reached, in `Targets.tla`.
2. Add it to `targets.py`'s `TARGETS` with the right topology.
3. Rerun `targets.py`.

TLC then returns a labelled behaviour of `GSpec`. When `GSpec` has no counterexample, `targets.py` names the target and fails: the shape is outside what `Generate.tla` lets the replay drive. Widening `Generate.tla` comes first.

A behaviour that failed a nightly run is copied here into its topology's directory, renamed from the `<n>.ndjson` that `generate.py` wrote to `<yyyy-mm-dd>-<what>.ndjson`. Kept so far:

| behaviour | topology | what it keeps |
|---|---|---|
| `2026-12-29-watchdog-after-an-earlier-initialize` | registry | the init watchdog fails a build whose `initialize()` hangs although the provider, left running by a swap, had initialized before (`FeatureFlagsLive.escalateInitTimeout`) |
| `2026-12-29-owner-close-settles-its-orphan` | shared | an owner's close empties its orphan list (`OrphanedProviders.resolveAll`) |
