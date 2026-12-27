# CR-D-17

Status: REPRODUCED
Run: zof-multiprovider-1

- **Bug ID**: CR-D-17
- **Source**: Code Review
- **Novelty**: NEW
- **Location**: core/src/main/scala/dev/openfeature/sdk/ProviderStateAccess.scala:119 (used at `:132`; the missing name comes through `core/src/main/scala/zio/openfeature/internal/ManagedProvider.scala:674`)
- **Severity**: Medium suggested (ledger: High). It fails loudly at build time, a garbage collection can end it, and there is a workaround. But it hits the usual "retry until the backend is up" startup.
- **Reproduction**: `repro/test_bugCR-D-17_chain_rebuild_npe.scala`, run by `repro/test_bugCR-D-17_chain_rebuild_npe.sh`, output in the `.log` next to it. Escalation level 0 (public API only).

## Description

After a failed build, the library's wrapper around the provider stays attached to the dead registration. The SDK detaches a provider only once a replacement has initialized. #1018 handles this in `ProviderStateAccess.bindOrReclaim`: it catches the SDK's refusal, detaches the wrapper and binds again. It recognises the refusal only as an `IllegalStateException` whose message ends in `is already attached.`

The SDK builds that message from `getMetadata().getName()` without a null check (`EventProvider.java:62`). A `MultiProvider` has no metadata until an `initialize()` has succeeded (`MultiProvider.java:171-178`), and the wrapper passes the null through. So the refusal arrives as a `NullPointerException`, the reclaim never runs, and the build fails without calling the member's `initialize()`.

**Correction to the ledger:** "and so does every later one" is not unconditional. The wrapper is held weakly, so a garbage collection between builds ends the failure, unless the application still references the failed instance.

**Also affected**
- A chain on an owned domain, or with several members of which one fails.
- A build after `FeatureFlagsAdmin.shutdown`.
- A swap to a chain whose failed registration another failure replaced.
- Any other provider with no metadata before `initialize()`.

**Not affected**
- A registry's next `getClient`.
- A second `setProvider` of a failed chain.
- A shared domain fails too, but with a different error that any provider gets there.

## Trigger scenario

1. `val chain = FeatureFlags.multiProvider(List(member))`, while the member's backend is down.
2. A layer from `FeatureFlags.fromProvider(chain, config)` is built, on the global API without a domain or on an isolated one, sync or async start. `initialize()` throws, so the build fails (sync) or the status becomes `Error` (async).
3. The backend recovers.
4. A layer over the same `chain` is built again and fails with the `NullPointerException`.

An ordinary retry is enough. I ran `program.provideLayer(layer).retry(s)`, `ZIO.scoped(layer.build ...).retry(s)`, `layer.build.retry(s)` and `layer.retry(s)`. All four recover for the member alone, and all four fail for the chain (`scratch/idioms.log`).

## Developer intent

- `CHANGELOG.md:203-211` (#1013) promises that a provider whose last registration ended without a successful replacement can be bound again, including "Building a new instance on the provider a closed instance used".
- `ProviderReclaimSpec.scala:174-183` pins that promise, but only for providers with a constant name.
- `LongAwareMultiProvider.scala:49-50` describes a chain being initialized again "as a retry of a failed initialization does". The #941 triage rejected "Build a fresh chain" as the answer.
- The #1013 triage already knew that one of its cases depended on garbage collection, and it was still fixed as a bug.
- **Prior reports:** none found on 2026-12-27.
  - I ran eight searches over issues and PRs, then swept the latest 400 issues and 300 PRs.
  - #1013/#1018, #882/#938, #984 and #941/#958 are related but different defects.
  - The code is unchanged on upstream `main` (`bc75ce1`).

## Reproduction result

Command (13 s, exit 0 means reproduced), against the unmodified worktree at `eefde76`:

```
cd .specular-output/repro && JAVA_HOME=<JDK 21> ./test_bugCR-D-17_chain_rebuild_npe.sh
```

Output, shortened where marked `...`:

```
library:  eefde76bf9763156f7d21403e4ce62bcc88513c2, 0 local changes
java:     openjdk version "21.0.5" 2024-10-15 LTS

[global API, sync: member alone]
  1st build: BUILD FAILED dev.openfeature.sdk.exceptions.GeneralError: backend is down
  2nd build: Ready, flag=true
  member.initialize() calls: 2
    + [control] the member alone serves on its second build

[global API, sync: chain]
  1st build: BUILD FAILED dev.openfeature.sdk.exceptions.GeneralError: backend is down
  2nd build: BUILD FAILED java.lang.NullPointerException: Cannot invoke "dev.openfeature.sdk.Metadata.getName()" because the return value of "dev.openfeature.sdk.EventProvider.getMetadata()" is null
      at dev.openfeature.sdk.EventProvider.attach(EventProvider.java:62)
      ...
      at dev.openfeature.sdk.ProviderStateAccess$.bindOrReclaim(ProviderStateAccess.scala:130)
      at dev.openfeature.sdk.ProviderStateAccess$.bindReclaiming(ProviderStateAccess.scala:89)
      ...
  member.initialize() calls: 1
    - [BUG] the same member in a chain serves on its second build
...
[retry loop]
  member alone: attempt 2: Ready, flag=true
  chain:        attempt 11: BUILD FAILED java.lang.NullPointerException: ...
...
[GC between the builds]
  2nd build: Ready, flag=true
...
7 tests passed. 7 tests failed. 0 tests ignored.
REPRODUCED: 7 of 7 [BUG] tests failed, 7 of 7 controls passed
```

- **Lines that show the bug:** in the chain block, the `2nd build: BUILD FAILED ... NullPointerException` line and `member.initialize() calls: 1`.
- **Expected:** what the member alone does, `Ready, flag=true` after 2 calls. A chain whose first build succeeded also rebuilds fine.
- **Repeatability:** the final spec gave the same result in all 3 runs on the unmodified code, one of them in the project's own build on a copy of the worktree. An earlier 12-test version failed the same way in 5 of 5 runs.

**Checks before the verdict**

1. **Did Level 0/1 alone trigger it?** Yes, Level 0. The only fault is a provider whose `initialize()` throws while its backend is down.
2. **Injected state:** not applicable, nothing was injected.
3. **Who observes it?** The application building the layer through `FeatureFlags.fromProvider` (`FeatureFlags.scala:910`). It surfaces at `FeatureFlagsFactories.scala:328-333` (sync) and `:522` (async). A `setProvider` caller gets `ProviderInitializationFailed(NullPointerException)`.
4. **Is it permanent?** Nothing in the library or the SDK resolves it.
   - Only a garbage collection that drops the wrapper ends it.
   - On an idle JVM none ran for about 50 s, and 49 rebuilds in a row failed.
   - While the application still held the failed instance, 5 of 5 rebuilds failed even after forced collections.

## Recommendation

Give the wrapper a non-null metadata, so the SDK's refusal keeps the form the reclaim recognises (`scratch/fix/wrapper-fix.diff`):

```scala
// ManagedProvider.scala:674
override def getMetadata: Metadata = Option(current.get().getMetadata).getOrElse(ManagedProvider.NoMetadata)
// companion object
private val NoMetadata: Metadata = new Metadata { override def getName: String = null }
```

- **Tested on a scratch copy:** all 14 reproduction tests pass. The full core suite gives 1698 passed, 0 failed and 1 ignored; the ignored one is a `RegistryReplaySpec` test that is skipped when it has no recorded behaviours to replay.
- **Why the wrapper and not the chain:** overriding `getMetadata` only in `LongAwareMultiProvider` fixes chains, but still fails for other providers with no metadata before `initialize()`.
- **Regression test:** add a case to `ProviderReclaimSpec` with a chain whose member fails its first `initialize()`. Hold the wrapper strongly (`ManagedProvider.existing(chain)`), or a garbage collection can hide the failure.
- **Workaround until then:** call `FeatureFlags.multiProvider(...)` inside the retried effect, so each attempt gets a new chain. I checked that this recovers with the same member object.
