# MC-9

Status: REPRODUCED
Run: zof-evaluation-1

MC-9 is reproduced: a hook whose `error` stage dies wipes out the evaluation's real outcome. Callers are then served `GENERAL` instead of `PROVIDER_NOT_READY` or `FLAG_NOT_FOUND`, and `finallyAfter` is told the provider never answered. The repro test ran 11/11 on JDK 21 at 91bf199, using only the public API.

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: Medium
- **Location**: core/src/main/scala/zio/openfeature/internal/HookPipeline.scala:92

## Description
`HookPipeline.runHookPipeline` runs the `error` stage inside `evaluate(...).tapBoth(...)` (`:92`) in two cases: a typed failure (`:93-103`) and an error-coded answer (`:108-116`). In ZIO 2.1.27, `tapBoth` is `foldCauseZIO(c => f(e) *> Exit.failCause(c), a => g(a).as(a))` (`zio/ZIO.scala:2058-2062`). If `f` or `g` dies, the original cause `c` or value `a` is dropped and the hook's defect becomes the whole outcome. The `before` and `after` branches combine the two causes instead (`:80-83`, `:132-135`).

What callers and hooks see:
- **Typed tier:** the call dies with only the hook's defect. The `FeatureFlagError` is gone, so the caller's `catchAll` never runs.
- **Total tier:** `resolveOrDefault` serves `GENERAL` with the hook's exception text.
- **`finallyAfter` after a `FLAG_NOT_FOUND` answer:** it gets `None` although the provider answered, because `finallyCtxRef` still holds the `None` set at `:90`.
- **`finallyAfter` after a decode failure:** it gets `TYPE_MISMATCH` while the caller is served `GENERAL`.
- **Related, same trace:** the first dying `error` hook also skips the remaining `error` hooks (`FeatureHook.compose`, `Hook.scala:220-223`), against spec §4.4.4.

## Trigger scenario
Counterexample `s4_routing_r3`:
1. The provider is still initializing (`TestFeatureProvider.asyncLayer`, status `NotReady`). Register a ZIO API hook h1 and a client hook h2 whose `error` throws.
2. Call `resolveOrDefault[String]("k1", "dflt")`. `before` runs for h1 and h2, then the gate fails with `ProviderNotReady` (CE states 6-10).
3. h2's `error` dies and h1's `error` is skipped (state 13). `finallyAfter` runs with `None` for both (states 14-16).
4. The caller gets `dflt` with `GENERAL` (state 17), and `stringDetails` dies.

Residual `s4_routing_r4`: a ready provider answers `FLAG_NOT_FOUND`, h2's `error` dies (state 18), `finallyAfter` gets `None` (state 19), and `GENERAL` is served (state 22).

Third path (D-11): a value that does not decode to the caller's type, plus the dying `error` hook.

## Developer intent
Everything I found says the `error` stage must not replace the outcome:
- `HookPipeline.scala:73-74`: "The original cause is always preserved: even if the `error` stage itself defects, its cause is combined with (never replaces) `beforeCause`."
- PR #426: "A defect in the `error` stage is combined with the `after` cause rather than replacing it." `HookErrorRoutingSpec.scala:245` tests exactly that.
- `docs/hooks.md:21`: `finallyAfter` gets "`Some(resolution)` if the provider answered".
- `HookPipeline.scala:95-96` and `HookErrorRoutingSpec.scala:215`: `finallyAfter` gets the same details the total tier serves.
- `FeatureFlags.scala:213-214`: the total tier's `errorCode`/`errorMessage` "describe the failure".
- Spec v0.9.0 §4.4.4: "If an `error` hook abnormally terminates, evaluation MUST proceed".
- `Hook.scala:125-127` lets hook defects propagate. Combining the causes still propagates the defect, so this doesn't call for replacing the original cause.

No test or doc covers this case. Tracker search on EtaCassiopeia/zio-openfeature (issues and PRs, all states, including recently merged PRs up to #1153 and the open #1144, #1152, #1155) found only related, already-fixed issues with different mechanisms: #246/#284, #422/#426, #572/#595, #641/#677.

## Reproduction result
**PASS at Level 0:** public API only, with no probe, no timing help, no state injection and no main-code change. The run is deterministic: identical results on JDK 17.0.13 and JDK 21.0.5. The JDK 21 run (`repro/MC-9.log`, exit 0) is below:

```
bash .specular-output/repro/test_bugMC-9_error_hook_defect_replaces_outcome.sh
```

```
source tree: confirmation/MC-9/worktree at 91bf199
openjdk version "21.0.5" 2024-10-15 LTS
[MC-9] r3 provider status at the call: NotReady
[MC-9] r3 h2 (client hook, error dies): stages=List(before, error, finallyAfter) errorSeen=List(ProviderNotReady(NotReady)) finallyAfterGot=Some(None)
[MC-9] r3 h1 (ZIO API hook):            stages=List(before, finallyAfter) errorSeen=List() finallyAfterGot=Some(None)
[MC-9] r3 served by resolveOrDefault: FlagResolution(value=dflt, variant=None, reason=Error, errorCode=Some(General), errorMessage=Some(java.lang.IllegalStateException: bug in the audit hook's error stage))
    + BUG total tier: resolveOrDefault serves GENERAL instead of PROVIDER_NOT_READY
[MC-9] r3-control served by resolveOrDefault: FlagResolution(value=dflt, variant=None, reason=Error, errorCode=Some(ProviderNotReady), errorMessage=Some(Provider not ready: NotReady)); h1: stages=List(before, error, finallyAfter) errorSeen=List(ProviderNotReady(NotReady)) finallyAfterGot=Some(None)
    + CONTROL total tier: with an error hook that does not die, resolveOrDefault serves PROVIDER_NOT_READY
[MC-9] r3 stringDetails exit:            Failure(failures=List(), defects=List(IllegalStateException(bug in the audit hook's error stage)), interrupted=false)
[MC-9] r3 string(...).catchAll(...) exit: Failure(failures=List(), defects=List(IllegalStateException(bug in the audit hook's error stage)), interrupted=false)
    + BUG typed tier: stringDetails dies with only the hook's defect, and the caller's catchAll never runs
[MC-9] r3-control stringDetails exit: Failure(failures=List(ProviderNotReady(NotReady)), defects=List(), interrupted=false); catchAll exit: Success(caller handled ProviderNotReady(NotReady))
    + CONTROL typed tier: with an error hook that does not die, catchAll sees ProviderNotReady
[MC-9] before-branch control stringDetails exit: Failure(failures=List(), defects=List(RuntimeException(bug in before), IllegalStateException(bug in the audit hook's error stage)), interrupted=false)
    + CONTROL combine rule: a before defect plus a dying error hook keeps both defects (HookPipeline.scala:80-83)
[MC-9] r4 provider status at the call: Ready
[MC-9] r4 h2 (client hook, error dies): stages=List(before, error, finallyAfter) errorSeen=List(FlagNotFound(missing)) finallyAfterGot=Some(None)
[MC-9] r4 h1 (ZIO API hook):            stages=List(before, finallyAfter) errorSeen=List() finallyAfterGot=Some(None)
[MC-9] r4 served by resolveOrDefault: FlagResolution(value=dflt, variant=None, reason=Error, errorCode=Some(General), errorMessage=Some(java.lang.IllegalStateException: bug in the audit hook's error stage))
    + BUG: finallyAfter gets None although the provider answered, and resolveOrDefault serves GENERAL
[MC-9] r4-control served: FlagResolution(value=dflt, variant=None, reason=Error, errorCode=Some(FlagNotFound), errorMessage=Some(Flag 'missing' is not set on this TestFeatureProvider)); h1: stages=List(before, error, finallyAfter) errorSeen=List(FlagNotFound(missing)) finallyAfterGot=Some(Some(FlagResolution(value=dflt, variant=None, reason=Error, errorCode=Some(FlagNotFound), errorMessage=Some(Flag 'missing' is not set on this TestFeatureProvider))))
    + CONTROL: with an error hook that does not die, finallyAfter and resolveOrDefault both get FLAG_NOT_FOUND
[MC-9] r4 string("missing").either exit: Failure(failures=List(), defects=List(IllegalStateException(bug in the audit hook's error stage)), interrupted=false)
    + BUG typed tier: string("missing") dies instead of failing with FlagNotFound
[MC-9] r4-control string("missing").either = Left(FlagNotFound(missing))
    + CONTROL typed tier: with an error hook that does not die, string("missing").either is Left(FlagNotFound)
[MC-9] decode h1 (ZIO API hook): stages=List(before, finallyAfter) errorSeen=List() finallyAfterGot=Some(Some(FlagResolution(value=red, variant=None, reason=Error, errorCode=Some(TypeMismatch), errorMessage=Some(Flag 'c' type mismatch: expected Color, got unknown color purple))))
[MC-9] decode served by resolveOrDefault: FlagResolution(value=red, variant=None, reason=Error, errorCode=Some(General), errorMessage=Some(java.lang.IllegalStateException: bug in the audit hook's error stage))
    + BUG: finallyAfter gets TYPE_MISMATCH while resolveOrDefault serves GENERAL
    + CONTROL: with an error hook that does not die, finallyAfter and resolveOrDefault both get TYPE_MISMATCH
11 tests passed. 0 tests failed. 0 tests ignored.
sbt exit status: 0
```

- **Where the bug shows:**
  - In r3, the `error` stage saw `ProviderNotReady(NotReady)`, yet `errorCode=Some(General)` is served and `stringDetails` fails with `failures=List()`.
  - In r4, the provider answered `FlagNotFound(missing)`, yet `finallyAfterGot=Some(None)` and `GENERAL` is served.
  - In the decode case, the hook sees `TypeMismatch` and the caller is served `General`.
- **Expected behaviour** is what the CONTROL tests show: the same evaluation with an `error` hook that doesn't die.
- **Match with the counterexample:** same stage order (h1's `error` skipped), same final `dflt`/`GENERAL`, and the logged stack goes `Hook.scala:226` → `HookPipeline.runHookPipeline` → `FeatureFlags.totalResolution`.

## Recommendation
- **Typed-failure branch:** replace `tapBoth` with `foldCauseZIO`/`catchAllCause` and re-fail with `cause ++ errCause`, as the `before`/`after` branches do. The total tier then serves the original code and `catchAll` sees the `FeatureFlagError`. Log the error-stage defect, since `totalResolution` won't log it once a typed failure is present.
- **Error-code branch:** store `Some(res)` in `finallyCtxRef` before the stage. Then either catch and log the error-stage defect and return `res` (spec §4.4.4), or, if a hook defect must end the evaluation, store the `GENERAL` details so `finallyAfter` and the caller agree.
- **Tests and docs:**
  - Add the BUG cases to `HookErrorRoutingSpec`, asserting the CONTROL outcomes.
  - Document `error`-stage defects in `docs/hooks.md`.
  - Decide whether `compose`'s `error` stage should keep running the remaining hooks after one dies (§4.4.4); if not, list it in `docs/spec-compliance.md`.

## Checklist
1. **Level 0 or 1 alone?** Yes, Level 0: public API with the testkit's real providers. A provider that is still initializing gives the `ProviderNotReady` gate; an unset key gives `FLAG_NOT_FOUND`; the dying hook is ordinary user hook code.
2. **Level 2/3 pre-condition?** Not applicable; nothing was injected or patched.
3. **Who observes a wrong outcome?**
   - Callers of `FeatureFlags.resolveOrDefault` (`FeatureFlags.scala:216` → `totalResolution` `:312-361`) get `GENERAL`.
   - `finallyAfter` hooks (`HookPipeline.scala:143-147`) get `None`, or details that disagree with what is served.
   - Typed-tier callers of `stringDetails`/`string` (`FeatureFlags.scala:49`, `:106`) die, and their `catchAll` never runs.
4. **Permanent or later fixed?** Permanent. The served resolution and the exit are the evaluation's final result, and `finallyAfter` has already run; nothing re-evaluates or corrects it. No safeguard masks it; only value-only `*OrDefault` callers can't tell, because they get the same default either way.

`issue.json` passed `specular findings validate`. The copied spec was removed from the worktree afterwards, and the worktree is clean.

Files are in `.specular-output/`:
- `repro/test_bugMC-9_error_hook_defect_replaces_outcome.scala`
- `repro/test_bugMC-9_error_hook_defect_replaces_outcome.sh`
- `repro/MC-9.log`
- `confirmation/MC-9/investigation.md`
- `confirmation/MC-9/report.md`
- `confirmation/MC-9/issue.json`
