# CR-D-5

Status: REPRODUCED
Run: zof-acquire-1

CR-D-5: the `fromAcquireAsync` scaladoc calls each attempt's `Scope` a "child `Scope`", but it is a standalone `Scope.make`

- **Status**: REPRODUCED (a documentation defect; the code is correct)
- **Source**: Code Review
- **Novelty**: NEW
- **Severity**: Low. The finding proposed Medium. Only the documentation is wrong, the next bullet of the same scaladoc and the user guide describe the real behaviour, and the difference only shows for an attempt abandoned during a blocking call.
- **Location**: core/src/main/scala/zio/openfeature/FeatureFlags.scala:1091
- **Reproduction test**: `repro/test_bugCR-D-5_attempt_scope_not_child.scala` with runner `repro/test_bugCR-D-5_attempt_scope_not_child.sh`, at Level 0
- **Records**: `confirmation/CR-D-5/investigation.md`, `confirmation.md`, `issue.json` (validated)

## Description
- The public scaladoc of `FeatureFlags.fromAcquireAsync` (`FeatureFlags.scala:1091`) says "Every attempt has its own child `Scope`".
- In ZIO 2.1.27, a child scope (`Scope#fork`) "will automatically be closed when this scope is closed" (`zio/Scope.scala:68-74`).
- `acquireAttempt` instead creates each attempt's scope with `Scope.make` (`FeatureFlagsFactories.scala:597`). Its own doc comment calls this "a scope of its own (not a child of the layer's)" (`:578`).
- That is deliberate: the layer's release must never close the scope while a constructor or `verify` is still running. An abandoned attempt's own fiber closes it when the blocked call returns, which can be after the layer is released, or never.
- So the public contract gets wrong which `Scope` `acquire`'s resources live in. It also contradicts its own next bullet, "An abandoned attempt" (`:1095-1103`).

## Trigger scenario
1. An application builds `fromAcquireAsync` with the documented `acquire`, a blocking `ZIO.attemptBlocking(new Provider(...))` (`:1107`).
2. That `acquire` registers a resource, such as an HTTP client, in its `Scope`, as `:1090` invites. Reading `:1091`, the author expects that `Scope` to be a child of the layer's and to close with it.
3. The layer is released while the constructor or a blocking `verify` is still running, or after the attempt timed out with its constructor still blocked.
4. The release closes the layer's children but not `acquire`'s `Scope`. That `Scope` closes only when the blocked call returns, after the provider's shutdown (`FeatureFlagsFactories.scala:636-642` and `:607-613`), and never if the call never returns.

## Developer intent
- **#875** ("Also stale") already called the same wording stale at a different site: "`acquireAttempt`'s ScalaDoc says the scope is 'a child scope of the layer scope', but it is a standalone `Scope.make`".
- **#880** (6ca19d3) fixed only that private comment, plus the public "An abandoned attempt" bullet. The public Teardown sentence at `:1091` was left alone, and upstream `main` @ d7ed623 (today) still has it.
- The scope has been `Scope.make` since it was introduced in #376; it was never forked from the layer's scope.
- The design requires this:
  - `formal/acquire/README.md:59` defines `NoCloseUnderConstructor`.
  - `:62-65` lists "a release that closes an abandoned attempt's scope" as a mutant, meaning a bug.
  - The finding cites README `:10-12`; those statements are at the lines above in this revision.
- Two tests pin the non-child behaviour:
  - `AcquireOwnershipSpec.scala:469-490` asserts `released == Nil` after the layer's scope closes.
  - `:426-446` checks that `real.shutdown` comes before `resource.closed`.
- The user guide (`docs/providers.md:245-248`) is accurate.
- Novelty search: upstream issues and PRs in all states (7 queries), open PRs, PRs updated since 2026-11-20, and #1096–#1111. Nothing reports the public instance, so this is not a code-review × known drop.

## Reproduction result
**PASS: triggered at Level 0, the same result on every run.**
- The spec uses only the public API; it lives in package `crd5repro`, outside `zio.openfeature`.
- The library is unchanged (`0 modified main files`) and no state is injected.
- Latches exist only in the test's own constructor and `verify`.
- A real child of the same layer `Scope` (`layerScope.fork`) serves as the positive control.

Command:
```
bash .specular-output/repro/test_bugCR-D-5_attempt_scope_not_child.sh
```
It runs `timeout 2700 sbt -batch "core/testOnly crd5repro.CRD5AttemptScopeSpec"` in the worktree, then removes the copied spec.

```
[runner] the documented claim:  FeatureFlags.scala:1091: an HTTP client. Every attempt has its own child `Scope`, which closes after the provider has shut down: right
[runner] the implementation:    FeatureFlagsFactories.scala:597: scope   <- Scope.make
[CR-D-5] S1 layer release while acquire's blocking constructor runs
[CR-D-5]     trail when the layer's Scope close returned: List(control-child.closed, layer.released)
[CR-D-5]     control child (layerScope.fork) closed: true
[CR-D-5]     acquire's Scope closed after the layer's release: false
[CR-D-5]     trail once the constructor returned: List(control-child.closed, layer.released, real.shutdown, acquire-scope.closed)
[CR-D-5]     observed: the release closed the control child but NOT acquire's Scope => DOCUMENTED PARENTAGE CONTRADICTED (CR-D-5 reproduced)
[CR-D-5] S2 layer release while a blocking verify runs
[CR-D-5]     trail when the layer's Scope close returned: List(control-child.closed, layer.released)
[CR-D-5]     acquire's Scope closed after the layer's release: false
[CR-D-5] S3 attempt abandoned by constructionTimeout, then the layer released while its constructor blocks
[CR-D-5]     acquire state before the release: Failed(java.util.concurrent.TimeoutException: Provider construction exceeded PT0.3S)
[CR-D-5]     trail when the layer's Scope close returned: List(control-child.closed, layer.released)
[CR-D-5]     acquire's Scope closed after the layer's release: false
[CR-D-5] S4 (consistency) accepted attempt
[CR-D-5]     trail settled: List(real.shutdown, acquire-scope.closed, layer.released)
[CR-D-5] S5 (consistency) verify rejects
[CR-D-5]     trail while the layer is still alive: List(real.shutdown, acquire-scope.closed)
5 tests passed. 0 tests failed. 0 tests ignored.
```

The repeat run on JDK 21.0.5 (5 repeats, `repro/CR-D-5.repeat-jdk21.log`) printed `acquire's Scope closed after the layer's release: false` 15 times and `5 tests passed` 5 times. That makes 6 of 6 runs across JDK 17 and 21.

- **What the documentation implies:** when the layer's `Scope` close returns, `acquire-scope.closed` is already in the trail, just as the control child is closed.
- **What actually happens:** `acquire`'s `Scope` is still open after the release. It closes only when the blocked call returns.
- **What holds:** S4 and S5 confirm the sentence's timing claims ("right away" for a rejected candidate, "at layer release" for the accepted one, "after the provider has shut down"). Only the claim that it is a child is false.

## Recommendation
Fix the doc, not the code; the code's behaviour is what `NoCloseUnderConstructor` requires. Rewrite `FeatureFlags.scala:1091-1092` along these lines: "Every attempt has a `Scope` of its own, not a child of the layer's. The library closes it after the provider has shut down: right away for a candidate that does not make it into service, at layer release for the one that does, and for an abandoned attempt when its call returns (below)." Leave the historical changelog entry at `CHANGELOG.md:1833` as it is. No new code test is needed, because `AcquireOwnershipSpec.scala:426-446` and `:469-490` already pin the behaviour.

## Checklist
1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0. It uses only the public API (`fromAcquireAsync`, `ZLayer#build`, `Scope`), with no library change and no injected state. The latches are only in the test's own blocking `acquire` and `verify`, which is the documented shape.
2. **Level 2 or 3?** Not used.
3. **Which consumer sees a wrong outcome?** A caller of the public `FeatureFlags.fromAcquireAsync` (`FeatureFlags.scala:1119`, plus `:1130` and `:1140`) who relies on the scaladoc at `:1088-1094` to learn which `Scope` holds `acquire`'s resources.
   - Scenarios S1 to S3 are such callers. They see the release close a real child of the layer's `Scope` but not `acquire`'s `Scope`.
   - No code in the repository relies on the wrong claim, so the harm to an application is argued rather than observed in-repo: a resource stays open after the layer's release, permanently if the constructor never returns.
   - The contract violation itself is observed.
4. **Permanent or masked?** Permanent. The wrong claim is in the published scaladoc and still on upstream `main`, after surviving #880. Nothing corrects it.
   - The adjacent bullet and the user guide say otherwise, so a reader of the whole contract runs into a contradiction. That is not a safeguard in the code.
   - The runtime state (the scope still open after the release) is intended and ends when the blocked call returns. The defect is the documentation's claim, not that state.
