# MC-6

Status: REPRODUCED
Run: zof-evaluation-1

MC-6 is reproduced. Through the public API alone, an evaluation is served a global/client context pair the instance never held, and the caller gets the provider's answer for it. `track` and every hook stage see the same pair.

- **Source**: MC
- **Novelty**: NEW
- **Location**: core/src/main/scala/zio/openfeature/internal/Evaluator.scala:66-67

## Description
`Evaluator.effectiveContext` reads `globalContextRef` at line 66 and then `clientContextRef` at line 67. These are two independent Refs (FeatureFlagsState.scala:8-9, 30-31), and nothing reads them as one snapshot. If `setGlobalContext` and then `setClientContext` both run between the two reads, the evaluation merges the old global context with the new client context, a pair that never coexisted. The provider is called with that pair, every hook stage receives it, and the caller gets the provider's answer. `track` uses the same `effectiveContext` (FeatureFlagsLive.scala:1281-1302), so its events can reach the provider with such a pair.

Teardown clears global and then client in two separate sets (FeatureFlagsLive.scala:1245-1246). An evaluation that overlaps a shutdown can therefore see the global context without the client context. The effect there is narrower than the finding summary says. Teardown empties both registered hook tiers (lines 1243-1244) before it clears the contexts, and the status gate already rejects the provider call. So only the call's own invocation hooks see the pair; registered hooks never do.

## Trigger scenario
In the counterexample `spec/output/s3_snapshot_bfs1.log`, states 4-7:
1. E1 reads the global context `g0`.
2. X sets the global context to `g1`.
3. X sets the client context to `c1`.
4. E1 reads the client context `c1` and merges `(g0, c1)`. The pairs that existed were `(g0,c0)`, `(g1,c0)` and `(g1,c1)`.

States 2-3 move a hook between tiers; that is MC-5 and isn't needed here. In the real system, any application that changes both contexts at runtime while other fibers evaluate or track will hit this. No timing help is needed.

## Developer intent
- **No promise either way:** no document promises or disclaims that one evaluation sees a pair of contexts that existed together.
  - docs/context.md:8-9: "Before each evaluation the levels are merged into the one context the provider sees."
  - docs/architecture.md:26-27 and :52 describe the merge and note the two levels live in a `Ref`.
  - The `setClientContext` scaladoc and the comment at Evaluator.scala:55-63 cover only the merge order.
- **Linearizability elsewhere:** the project holds concurrent components to this standard. docs/development.md:341-346 says the circuit breaker's Lincheck test "checks every outcome matches some sequential order of the same calls", and that a single `Ref` is atomic. Two Refs read one after the other are not.
- **History:** blame and log show nothing on atomicity. Lines 64-77 came from a move (4975ef8); the client read dates from 9d753ab (#7). No test sets the contexts while evaluations run.
- **Java SDK:** OpenFeature Java SDK 1.23.0 also reads its own API and client contexts separately (`OpenFeatureClient.mergeEvaluationContext`, checked with javap). The SDK's levels are empty in this library's use, so that is background only.
- **Prior reports:** I searched upstream issues and PRs, including PRs merged through 2026-12-22. Nothing reports this mechanism.
- **Nothing repairs it:** no downstream mechanism re-evaluates or corrects the served answer, the hook calls or the tracking event.

## Reproduction result
- **Level:** 0. The spec uses only the public API: `fromProvider` with an isolated API, the two setters, `addHook`, `string`, `track` and `shutdown`. Fibers run on ZIO's default executor, with no probe and no library change.
- **Setup:**
  - The global context carries `g = i` and the client context carries `c = i`.
  - A writer moves the instance from state i to i+1 with `setGlobalContext` then `setClientContext`. The only pairs that ever exist are `(i, i)` and `(i+1, i)`, so any pair with `c > g` never existed.
  - The provider answers `"<g>/<c>/<n>"`, where `n` is a unique per-call attribute.
- **Command:** `bash repro/test_bugMC-6_torn_context.sh`, which runs `sbt -batch "core/testOnly zio.openfeature.TornContextReproSpec"` under `timeout 2400`. It exited 0.

Excerpt of `repro/MC-6.log`:
```
[MC-6] setters/evaluate: 2922092 evaluations, 133975425 writer steps, 10010 ms, 8 evaluator fibers, 10 cpus
[MC-6] caller (provider's answer): total=2922092 existed=1145931 NEVER-EXISTED=1776161 impossible=0 first-never-existed=(g=314, c=315)
[MC-6]   call n=1: provider answered '318/319/1' to the caller; the client hook's before got (g=318, c=319); pairs that existed: (g=318, c=318) or (g=318, c=317), never (g=318, c=319)
[MC-6] torn calls whose hook before saw the same pair: 1776161 / 1776161
[MC-6] paced (1 change/ms): 6778630 evaluations, 13122 context changes (each = setGlobalContext then setClientContext)
[MC-6] caller (provider's answer): total=6778630 existed=6778594 NEVER-EXISTED=36 impossible=0 first-never-existed=(g=751, c=752)
[MC-6] never-existed answers with c == g + 1 (exactly one change between the two reads, the counterexample's (g0, c1)): 36 / 36; per change: 0.00274
[MC-6] control (one setter): 6535191 evaluations, 469466463 writer steps
[MC-6] caller (provider's answer): total=6535191 existed=6535191 NEVER-EXISTED=0 impossible=0
[MC-6] provider.track context: total=25 existed=15 NEVER-EXISTED=10 impossible=0 first-never-existed=(g=5390, c=5391)
[MC-6] teardown: 617 shutdown attempts
[MC-6] invocation hook (EvaluationOptions.withHook) before: total=237981 existed=237980 NEVER-EXISTED=1 impossible=0 first-never-existed=(g=1, c=-1)
[MC-6] registered client hook (addHook) before: total=52459 existed=52459 NEVER-EXISTED=0 impossible=0
5 tests passed. 0 tests failed. 0 tests ignored.
```
- **The bug:** the caller received `'751/752/n'`, but the instance only ever held `(751, 751)` and `(752, 751)`. In the unpaced run the hook's `before` saw the same pair as the provider in 1776161 / 1776161 torn calls.
- **Realistic rate:** with one change per millisecond, about 1 in 365 changes tore a concurrent evaluation. All 36 were exactly one change apart, the counterexample's `(g0, c1)` shape.
- **Control:** the same changes written through one setter (one Ref) gave 0 bad pairs in 6.5M evaluations. That points at the two-Ref read as the cause.
- **Expected behaviour:** `NEVER-EXISTED=0` for every consumer, as in the control.

An earlier run, `repro/MC-6.run1.log`, agrees: the first bad pair came at call 2, teardown tore once in 291 shutdowns, and the control saw 0 in 5.6M evaluations.

## Recommendation
Keep both levels in one Ref, for example `Ref[Contexts(global, client)]`:
- Each setter updates its own field.
- The getters read their field from that Ref.
- `effectiveContext` reads both with a single `get`.
- Teardown clears both with one `set`.

That fixes evaluation and `track` together. The paced test plus the control would make a good regression spec: it fails today and should pass after the fix.

Severity was filed as Medium; I'd put the practical impact at Low. It needs runtime changes to both levels during evaluations, affects one call per occurrence, and corrupts no state. It matters most when a provider rule combines attributes from both levels, because no ordering of the two setter calls can rule the bad combination out.

## Checklist
1. **Level 0 or 1 alone?** Yes, Level 0. The paced writer's 1 ms sleep only slows the writer down; it doesn't widen the race window.
2. **Level 2 or 3 used?** No, so no injected state needs justifying.
3. **Real consumer?** Three of them:
   - The application caller of `FeatureFlags.string` gets the provider's answer for the bad pair (Evaluator.scala:492-501, through `HookPipeline.runWithHooks` and `evaluateFlag` to the provider).
   - User hooks registered with `addHook` receive it in `before` and `finallyAfter`.
   - The provider's `track` receives it (FeatureFlagsLive.scala:1292-1300).
4. **Permanent or masked?** The refs themselves are never wrong, and the next evaluation reads a consistent pair. But the torn call's answer, hook calls and tracking event are already delivered, and nothing revises them. No mechanism masks it.

Files written:
- `repro/test_bugMC-6_torn_context.scala` and `.sh` (my worktree is clean afterwards)
- `repro/MC-6.log` and `repro/MC-6.run1.log`
- In `confirmation/MC-6/`: `investigation.md`, `confirmation.md`, and `issue.json`, which passes `specular findings validate`
