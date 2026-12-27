r"""Real trace coverage of the evaluation-pipeline model (spec/base.tla), written to out/trace-coverage.md.

Usage (from formal/specular/evaluation): python3 -I harness/coverage.py out/validation out/trace-coverage.md
  out/validation: what validate_traces.py wrote (<run>.json per trace, with the accepting behaviour's steps);
  out/stress/<name>.json: the stress runs' outcomes (EvaluationPipelineTraceSpec.stress).

What counts:
  * only traces spec/Trace.cfg accepted in full;
  * an action is covered by a step that consumed a line of the trace, the line's own event (TraceCov.tla labels each
    step with the actions of Next its pre- and post-state satisfy), or by a silent step Trace.tla binds to one line:
      GateStatusPass/GateStatusReject - the check right after its StatusGate point (`mark`, Trace.tla:196-199);
      DEnter                          - D's provider entry, the first silent step after its CallForked line
                                        (Trace.tla:278-283; the line itself is DEnterRegion), outcome from the script;
      Serve                           - the value the API call returns, compared at the EvalEnd line (:287-301);
      TxResult/TxCloseReuse           - the result transaction(...) returns, compared at the TxEnd line (:327-336);
    the binding is checked in the behaviour (the fiber's previous or next line is that point);
  * event only: covered, and every variable or field the action writes is in instrumentation-spec.md 2.9's list.
The writes are read from base.tla (primed variables, `!.field` updates of ev and cl, IdleEv/IdleCall resets), through
the operators each action calls.
"""
import glob
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.abspath(os.path.join(HERE, ".."))
BASE = os.path.join(OUT, "spec", "base.tla")
STRESS = os.path.join(OUT, "out", "stress")

# instrumentation-spec.md 2.8, corrected where the code shows otherwise (see EXCLUDED_NOTE).
EXCLUDED = {
    "ChangeFlag": "Behaviour of the provider: its value for a key changes (the testkit's delegate stands for it)",
    "InjectInterrupt": "An interrupt sent from outside the library (the test's Interrupt line)",
    "TimerFire": "The passing of time (TestClock)",
    "UntimedRelease": "Behaviour of the provider: a hang ending (FaultyProvider.release)",
    "DRelease": "Behaviour of the provider: a hang ending (FaultyProvider.release)",
    "EndFiber": "Model bookkeeping: a program fiber with no step left",
    "Terminated": "Model bookkeeping: stuttering once everything has ended",
}
EXCLUDED_NOTE = (
    "Correcting instrumentation-spec.md 2.8: the four hook-defect actions stay in the denominator. The hook dying is "
    "the injected fault, but the action is the library's handling of it (HookPipeline.scala, Hook.scala:223-231), "
    "real code. `GateStatusFlake` and `GateRecheckFlake` stay too: `Evaluator.gated` (Evaluator.scala:79-116) is "
    "their counterpart; only the provider swap that would drive them is out of scope."
)

# instrumentation-spec.md 2.9, with why each has no counterpart the harness can read.
UNOBSERVABLE_VARS = {
    "legitTx": "Which transaction each fiber may legitimately see: bookkeeping for the FiberIsolation invariant",
    "legitCtx": "Which scoped context each fiber may legitimately see: bookkeeping for FiberIsolation",
    "servedLog": "History of served values, for the transaction invariants",
    "recLog": "History of cache records, for RecordMatchesServed",
    "lateUses": "History of transaction uses after their block ended, for NoTxAfterBlock",
    "nestLog": "History of nested opens, for NestedPolicyConformance",
    "blockState": "Whether a transaction's block is open: the code keeps no such flag (the FiberRef holds only the state)",
    "scopes": "The model's stack of open transaction/withContext scopes; in the code it is the fiber's call stack",
    "pi": "The index into the scenario's own program (the test's op list)",
}
UNOBSERVABLE_EV = {
    "seenCtx": "Every context the evaluation read: ghost state for NoTornContextRead",
    "seenHooks": "Every hook-list pair the evaluation read: ghost state for NoTornHookRead",
    "tornCtx": "Set when a context read is torn: ghost flag for D-6's invariant",
    "tornHooks": "Set when a hook-list read is torn: ghost flag for D-5's invariant",
    "composed": "The composed hook list, a local of HookPipeline.run (HookPipeline.scala:27-34); the hook lines show which hooks it called",
    "route": "The stage the outcome is routed to, a local branch in HookPipeline (:86-147); the next point shows it",
    "slot": "The finally stage's details slot, a local of HookPipeline; HookFinally shows the details",
    "cz": "The ZIO Cause the stage holds, a local of the pipeline; EvalEnd shows the exit",
    "errStarted": "Whether the error stage started, a local of the pipeline; ErrorHooks/HookError show it",
    "intrPending": "A pending interrupt inside the ZIO runtime, not readable from the program",
    "interrupted": "Whether the fiber took an interrupt, runtime state; EvalEnd exit interrupt shows it",
    "bdefect": "Defect flag of the before stage (model bookkeeping for the routing invariants)",
    "adefect": "Defect flag of the after stage (model bookkeeping)",
    "edefect": "Defect flag of the error stage (model bookkeeping)",
    "fdefect": "Defect flag of the finally stage (model bookkeeping)",
    "answered": "Whether the provider answered, a local of Evaluator; CallReturned/Decoded show it",
    "passedRecheck": "Whether the gate recheck passed, a local of Evaluator.gated",
    "recorded": "Whether the evaluation recorded into the cache, bookkeeping for recLog",
    "recVal": "The recorded value, bookkeeping for recLog",
    "callStarted": "Whether the untimed call started, a local of the call site",
    "entered": "Whether the untimed call entered the provider; only the count is readable (Entered)",
    "uout": "The untimed call's provider outcome, chosen by the provider stand-in",
    "uhung": "Whether the untimed call hangs in the provider stand-in",
    "callRes": "The call's raw result before decoding, a local of Evaluator (:246-247)",
    "txMiss": "Whether the cache lookup missed, a local of getCachedEvaluation (OBS-3)",
}
UNOBSERVABLE_CL = {
    "call": "The per-call state AtomicInteger, a local of Evaluator.timed (Evaluator.scala:264; OBS-6)",
    "cpc": "Where the caller is inside raceFirst (zio runtime)",
    "cmode": "Whether the race ended by timeout or interrupt (zio runtime)",
    "win": "Which side of raceFirst finished first (zio runtime)",
    "lState": "The race's left child inside zio's disconnect (zio ZIO.scala:493-501)",
    "lIntr": "Whether the left child was interrupted (zio runtime)",
    "timer": "The timeout's sleeping fiber (zio runtime)",
    "dpc": "Where the disconnected call fiber is (zio runtime)",
    "dIntr": "Whether the call fiber was interrupted (zio runtime)",
    "dUnint": "Whether the call fiber runs uninterruptibly (zio runtime flags)",
    "out": "The call's provider outcome, chosen by the provider stand-in",
    "hung": "Whether the call hangs in the provider stand-in",
    "dExit": "The call fiber's exit, joined inside zio's race",
    "started": "Whether the call fiber started the provider call; only the count is readable (Entered)",
    "entered": "Whether the call entered the provider; only the count is readable (Entered)",
    "abDone": "Whether abandon has run, a local of Evaluator.timed",
}

# A fault action a step can satisfy while the code took the normal branch: the step counts for the branch only. After
# a PROVIDER_NOT_READY promotion (efail NotReady), GateRecheckFlake's post-state is GateRecheckPass's, and no trace
# drives the swap the flake stands for.
TWIN = {"GateRecheckFlake": "GateRecheckPass", "GateStatusFlake": "GateStatusPass"}

# Silent steps Trace.tla binds to one line: (which line, before or after the step).
BOUND = {
    "GateStatusPass": ("StatusGate", "prev"),
    "GateStatusReject": ("StatusGate", "prev"),
    "DEnter": ("CallForked", "prev"),
    "Serve": ("EvalEnd", "next"),
    "TxResult": ("TxEnd", "next"),
    "TxCloseReuse": ("TxEnd", "next"),
}

# How each covered action is driven and where its post-state is read (traces are appended).
DRIVEN = {
    "StartEval": "The scenario fiber calls `ff.string`/`stringOrDefault`/`stringDetails`/`boolean*` (Evaluator.scala:479-504); `EvalStart` carries the call; the global read shows as `g` in the next `HookBefore`",
    "TxOpenFresh": "`transactionEither` opens a fresh state under `locally` (FeatureFlagsLive.scala:262-266); `TxBegin` checks the fiber's `transactionRef`, `Observe`/`TxEnd` read it back",
    "TxOpenNestedFail": "A nested `transactionEither` with `NestedPolicy.Fail` fails NestedTransactionNotAllowed; `TxRejected` is the error it returned",
    "TxOpenReuse": "A nested `transactionEither` with `Reuse` runs in the enclosing state (:256-260); `TxBegin` with policy Reuse",
    "TxResult": "`transactionEither` closes and returns `toResult` (:266-267); `TxEnd` compares the returned result's entries, key by key",
    "TxCloseReuse": "A Reuse body returns the enclosing result (:260); `TxEnd` (no tx) compares its entries",
    "CtxOpen": "`withContext` (FeatureFlagsLive.scala:237-240); `CtxBegin`, and the scoped context as `s` in later `HookBefore`",
    "CtxClose": "`withContext`'s body returns, `locally` restores; `CtxEnd`, and the restored `s` in later `HookBefore`",
    "ForkChild": "`.fork` of a scenario fiber (FiberRef fork); `Fork`, and the child's inherited state in its own lines",
    "JoinChild": "`Fiber#join` (FiberRef join); `Join`, and the joiner's transaction and context in its later lines",
    "AwaitChild": "`Fiber#await`; `Await` with the child's exit",
    "ObserveTx": "`inTransaction` and `transactionEvaluations`; `Observe` compares `inTx` and every key's entry",
    "AddZioApiHook": "`addZioApiHook`; the line once it returned, and the tier in which hooks later evaluations call",
    "AddHook": "`addHook`; the line once it returned, and the tier in which hooks later evaluations call",
    "ClearZioApiHooks": "`clearZioApiHooks`; the line once it returned, and the hooks later evaluations call",
    "ClearHooks": "`clearHooks`; the line once it returned, and the hooks later evaluations call",
    "SetGlobalContext": "`setGlobalContext`; the line once it returned, and `g` in later `HookBefore`",
    "SetClientContext": "`setClientContext`; the line once it returned, and `c` in later `HookBefore`",
    "Teardown": "`ff.shutdown`; `Teardown` once it returned, then the status (`StatusGate` rejects, PROVIDER_NOT_READY at `EvalEnd`), hooks and contexts in later evaluations",
    "ReadClientContext": "`effectiveContext`'s reads (Evaluator.scala:66-70); `ContextMerged`, and the merged context the before hook is given (`g`, `c`, `s`)",
    "EnterHookStage": "The before stage starts (HookPipeline.scala); `BeforeHooks`",
    "BeforeHook": "The pipeline calls a `TraceHook`'s `before`; `HookBefore` with the context from `HookContext.evaluationContext`",
    "TransactionLookup": "`getCachedEvaluation` (Evaluator.scala:162); `TransactionLookup`",
    "GateStatusPass": "`Evaluator.gated`'s status check (Evaluator.scala:79-95, :106), bound to `StatusGate`; the next point is the call",
    "GateStatusReject": "The gate after `ff.shutdown`, bound to `StatusGate`; then `CallReturned` and PROVIDER_NOT_READY at `HookError`/`EvalEnd`",
    "UntimedCallForked": "The untimed call (Evaluator.scala:303); `CallForked` on the caller",
    "CallReturnedFailure": "A real failure at the call site: a scripted `Throw`, a timeout, the cap's rejection, not ready; `CallReturned`, then the code at `HookError`/`EvalEnd`",
    "CallReturnedUndecodable": "A scripted `WrongBox` answer from the provider; `CallReturned`, then TYPE_MISMATCH at `HookError`/`EvalEnd`",
    "CallReturnedAnswer": "The TestFeatureProvider delegate answers; `CallReturned`, then `Decoded`",
    "DecodedPromoteNotReady": "The provider throws the SDK's `ProviderNotReadyError`, which the client reports as PROVIDER_NOT_READY; the library promotes it to `ProviderNotReady` at `Decoded` (Evaluator.scala:417-420); then `ErrorHooks`, `HookError` and `EvalEnd` with PROVIDER_NOT_READY",
    "DecodedResolution": "Decoding the answer (Evaluator.scala:323-324, :417-424); `Decoded`, and the resolution at `HookAfter`/`HookError`/`EvalEnd`",
    "GateRecheckPass": "`gated`'s recheck (Evaluator.scala:106-116); `GateRechecked`",
    "ErrorProbe": "A typed failure routed to the error stage (HookPipeline.scala:103); `ErrorHooks`, then `HookError` codes",
    "CodedResolution": "An error-coded resolution routed to the error stage (:111); `ErrorHooks`, then `HookError` codes",
    "CleanResolution": "A clean resolution routed to the after stage; `AfterHooks`, then `HookAfter` values",
    "ErrorHook": "The pipeline calls a `TraceHook`'s `error`; `HookError` with the code it was given",
    "AfterHook": "The pipeline calls a `TraceHook`'s `after`; `HookAfter` with the value it was given",
    "FinallyProbe": "The finally stage starts; `FinallyAfter`",
    "FinallyHook": "The pipeline calls a `TraceHook`'s `finallyAfter`; `HookFinally` with the details it was given",
    "Serve": "The tier's last step, what the API call returns (Evaluator.scala:461-473, FeatureFlags.scala:312-360); `EvalEnd`, written in the call's `onExit`, compares exit, value and code",
    "FinishEval": "The API call returns to the program; `EvalEnd`",
    "DCallStarting": "The timed call's disconnected fiber starts (Evaluator.scala:274); `CallStarting` on it (it inherits the caller's tag)",
    "DEnterRegion": "The call fiber enters `.uninterruptible` (Evaluator.scala:279); the region's first effect is the `CallForked` point, which D writes (with its tag), so the line is this step",
    "DEnter": "The call fiber calls the provider inside the region, right after its `CallForked` (Evaluator.scala:279), bound to that line when D is not held there; the scripted outcome shows at `CallReturned`, and `Entered` reads the count",
    "BeforeHookDefect": "A `TraceHook` that dies in `before` (`dieAt`), handled by the pipeline; `HookBefore` with `dies`, then the error and finally hooks and `EvalEnd`",
    "AfterHookDefect": "A `TraceHook` that dies in `after`; `HookAfter` with `dies`, then the error/finally hooks and `EvalEnd`",
    "ErrorHookDefect": "A `TraceHook` that dies in `error`; `HookError` with `dies`, then the finally hooks and `EvalEnd`",
    "FinallyHookDefect": "A `TraceHook` that dies in `finallyAfter`; `HookFinally` with `dies`, then `EvalEnd`",
}

NO_POINT = "and this task adds no instrumentation to main code"
REASONS = {
    "TxRestore": f"Silent: the `locally` restore at the block's end (FeatureFlagsLive.scala:266) has no point (OBS-7), {NO_POINT}; later `Observe` lines show its effect",
    "ReadApiHooks": f"Silent: the API-tier read (HookPipeline.scala:27) lies between `ContextMerged` and `BeforeHooks` with no point (OBS-1), {NO_POINT}",
    "ReadClientHooks": f"Silent: the client-tier read (HookPipeline.scala:28), as `ReadApiHooks` (OBS-1)",
    "ServeOverride": f"Silent: the override branch of the transaction path has no point (OBS-3), {NO_POINT}",
    "OverrideTypeMismatch": f"Silent: as `ServeOverride` (OBS-3)",
    "CacheHit": f"Silent: the cache lookup's outcome has no point (OBS-3), {NO_POINT}; a hit shows only as the next point",
    "CacheHitNotServable": f"Silent: as `CacheHit` (OBS-3)",
    "CacheMiss": f"Silent: as `CacheHit` (OBS-3)",
    "UntimedReturn": f"Silent: the blocking call's return (ProviderCalls.scala:43-44) has no point, {NO_POINT}; `CallReturned` follows",
    "CapReject": f"Silent: the cap check (Evaluator.scala:253-256) has no point, {NO_POINT}; `CallReturned` follows with the rejection",
    "CapPassStartRace": f"Silent: the race start (Evaluator.scala:264-294) has no point, {NO_POINT}",
    "RaceLeftWins": f"Silent: `raceFirst`'s resolution (internal/Timeouts.scala:15-16, zio raceFibersWith) has no point, {NO_POINT}",
    "RaceReturnLeft": f"Silent: as `RaceLeftWins` (the uninterruptible timer awaited, D-14)",
    "RaceRightWins": f"Silent: as `RaceLeftWins`",
    "RaceReturnRight": f"Silent: as `RaceLeftWins`",
    "AbandonCas1": f"Silent: `abandon`'s CASes (Evaluator.scala:265-269) run in one `ZIO.succeed` with no point (OBS-4, OBS-6), {NO_POINT}; `Abandoned` reads the count",
    "AbandonCas2": f"Silent: as `AbandonCas1` (OBS-4)",
    "TxRecord": f"Silent: the record (Evaluator.scala:229-231) has no point (OBS-3), {NO_POINT}; `Observe`/`TxEnd` show the entry",
    "ReturnWithoutHooks": f"Silent: an evaluation with no applicable hook skips the stages with no point, {NO_POINT}",
    "TypedFailureTypeMismatch": f"Silent: a typed failure with no applicable hook has no point, {NO_POINT}",
    "TypedFailureOther": f"Silent: as `TypedFailureTypeMismatch`",
    "AfterDefectHandler": f"Silent: the error stage after an `after` defect has no `ErrorHooks` point (HookPipeline.scala:130-131, OBS-5), {NO_POINT}; the hook lines show it",
    "TakeInterrupt": f"Silent: the interrupt taking effect inside the pipeline (zio FiberRuntime) has no point, {NO_POINT}; the next point or `EvalEnd` shows it",
    "TakeInterruptInRace": f"Silent: as `TakeInterrupt`, in the race (Evaluator.scala:300)",
    "DInterruptedAtStart": "Needs an interrupt to reach the call fiber before its first instruction. No point comes before `CallStarting` and no hold can stop it there, so the window cannot be forced",
    "DTakeInterrupt": f"Silent: the call fiber taking the interrupt at a step boundary has no point, {NO_POINT}",
    "DCasRunning": f"Silent: the CAS NotStarted -> Running (Evaluator.scala:278) has no point, {NO_POINT}; D's `CallForked` follows it",
    "DCasSkipped": f"Silent: the failed CAS (:278-280) has no point, {NO_POINT}",
    "DReturn": f"Silent: the provider's return on the call fiber has no point, {NO_POINT}",
    "DFin": f"Silent: the call fiber's finalizer (Evaluator.scala:285-290) has no point, {NO_POINT}; `Abandoned` shows its decrement",
    "LForkD": f"Silent: the race's left child inside zio's `disconnect` (zio ZIO.scala:493-501) has no point, {NO_POINT}",
    "LInterruptedAtStart": "Needs the race's left child interrupted before its first step: inside zio's `disconnect`, with no point and no hold before it, so it cannot be forced",
    "LJoinDone": f"Silent: as `LForkD`",
    "LInterrupted": f"Silent: as `LForkD`",
    "UntimedEnter": f"Silent: the blocking thunk's entry into the provider has no point (OBS-8), {NO_POINT}; `Entered` reads the count",
    "GateStatusFlake": "Needs the status to change between the gate's read and the call, which takes a provider swap. The guidance keeps swaps out of scope (instrumentation-spec.md 3.2) and Trace.tla has no line for it",
    "GateRecheckFlake": "As `GateStatusFlake`, at the recheck. The `GateRechecked` steps after a PROVIDER_NOT_READY promotion (`provider_coded_not_ready`) satisfy it too, with the same post-state as `GateRecheckPass`; they count for `GateRecheckPass`, the branch the code took",
}

# The uncovered actions blocked by an input the task leaves out, not by a missing probe point: what each would need.
OUT_OF_SCOPE = {
    "GateStatusFlake": "a provider swap",
    "GateRecheckFlake": "a provider swap",
}

BUG_PATHS = [
    ("Scenario 1", ["tx_concurrent_miss", "tx_crosstype_read", "tx_override", "tx_after_defect_cache"],
     "Transaction cache: two fibers miss together (D-1), cross-type reads (D-2), overrides, a record before an `after` defect (D-10)"),
    ("Scenario 2", ["tx_fork_outlives_block", "tx_foreign_join", "tx_join_after_block", "tx_nested_policies"],
     "FiberRefs across fork, block end, join and nesting"),
    ("Scenario 3", ["hook_snapshot", "context_layers", "teardown_in_flight", "stress_torn_context", "stress_torn_hooks"],
     "Hook-list and context snapshots under mutation and teardown; torn reads by stress runs"),
    ("Scenario 4", ["hook_defects", "tx_after_defect_cache", "interrupt_context_merged", "interrupt_before_hooks",
                    "interrupt_transaction_lookup", "interrupt_status_gate", "interrupt_call_forked_untimed",
                    "interrupt_call_returned", "interrupt_decoded", "interrupt_gate_rechecked", "interrupt_after_hooks",
                    "interrupt_error_hooks", "interrupt_finally_after", "provider_coded_not_ready"],
     "Stage routing: a defect in each stage, one interrupt at each caller point, recording in a transaction, a "
     "PROVIDER_NOT_READY answer promoted to a failure (untimed, timed, in a transaction)"),
    ("Scenario 5", ["timed_timeout_hung", "cap_reject", "interrupt_call_forked_timed", "interrupt_call_starting_timed",
                    "interrupt_call_starting_resumed", "interrupt_in_race_hung", "timed_unint_answer",
                    "timed_unint_timeout", "provider_faults", "provider_hang", "timed_timeout", "timed_timeout_late"],
     "The timed call: timeout over a Running call and the count's release, the cap, interrupts before and after the CAS, "
     "D-14; `timed_timeout` and `timed_timeout_late` time out while the call fiber is held at CallForked, inside its "
     "uninterruptible region (accepted since the F-3 and F-1 fixes, spec/changelog.md Round 1)"),
    ("D-1", ["tx_concurrent_miss"], "Both fibers held at StatusGate after missing, the provider's value changed between their calls"),
    ("D-2", ["tx_crosstype_read"], "Str then Bool read of k1 in one transaction; the TYPE_MISMATCH answer replaces the entry"),
    ("D-3", ["tx_fork_outlives_block"], "A child forked in the block observes and reads after the block ended"),
    ("D-4", ["tx_foreign_join"], "F joins C, which P forked inside its transaction and context"),
    ("D-5", ["stress_torn_hooks"], None),
    ("D-6", ["stress_torn_context"], "Stress run: the before hook saw `g0` with `c1`, a pair never set"),
    ("D-9", ["hook_defects"], "`finallyAfter` and `error` of the first hook in reverse order die; the other hook's call is skipped"),
    ("D-10", ["tx_after_defect_cache"], "A clean transaction read whose `after` hook dies; the next read hits the recorded entry"),
    ("D-11", ["hook_defects"], "`error` dies on the typed-failure branch (scripted Throw) and on an error-coded resolution (Bool read of a Str flag)"),
    ("D-13", ["interrupt_call_starting_timed", "interrupt_call_starting_resumed"], None),
    ("D-14", ["timed_unint_answer", "timed_unint_timeout"], "A timed evaluation inside `.uninterruptible`: answered, and timed out while the call fiber is held"),
]


def strip_comments(text):
    text = re.sub(r"\(\*.*?\*\)", "", text, flags=re.S)
    return re.sub(r"\\\*[^\n]*", "", text)


def definitions(text):
    """Top-level operator definitions: name -> body (up to the next top-level definition)."""
    heads = list(re.finditer(r"^([A-Z][A-Za-z0-9_]*)(\([^)]*\))?\s*==", text, flags=re.M))
    out = {}
    for i, m in enumerate(heads):
        end = heads[i + 1].start() if i + 1 < len(heads) else len(text)
        out[m.group(1)] = text[m.end():end]
    return out


def next_actions(defs):
    names = []
    for group in ["ProgramStep", "PipelineStep", "DStep", "LStep", "TimerFire", "ProviderStep", "FaultStep"]:
        if group == "TimerFire":
            names.append("TimerFire")
            continue
        for n in re.findall(r"([A-Z][A-Za-z0-9]*)\(", defs[group]):
            if n not in names:
                names.append(n)
    return names + ["ChangeFlag", "Terminated"]


def writes(defs, variables):
    own = {}
    for name, body in defs.items():
        w = set()
        for v in re.findall(r"\b([a-zA-Z][A-Za-z0-9]*)'", body):
            if v in variables:
                w.add(v)
        # ev / cl field updates: every `!.field` in the segment that starts at `ev' =` or `cl' =`.
        for var in ("ev", "cl"):
            for m in re.finditer(var + r"'\s*=", body):
                seg = body[m.end():]
                nxt = re.search(r"\n\s*/\\\s+[a-zA-Z]+'\s*=|\n\s*/\\\s+UNCHANGED", seg)
                seg = seg[: nxt.start()] if nxt else seg
                if ("IdleEv" if var == "ev" else "IdleCall") in seg:
                    w.add(var + ".*")
                for f in re.findall(r"!\.([A-Za-z0-9]+)", seg):
                    w.add(var + "." + f)
        own[name] = (w, set(re.findall(r"\b([A-Z][A-Za-z0-9]*)\b", body)) & set(defs))
    memo = {}

    def total(n, seen=()):
        if n in memo:
            return memo[n]
        w, calls = own[n]
        acc = set(w)
        for c in calls:
            if c != n and c not in seen:
                acc |= total(c, seen + (n,))
        memo[n] = acc
        return acc

    return {n: total(n) for n in defs}


def observable(written):
    for w in written:
        var, _, field = w.partition(".")
        if not field:
            if var not in UNOBSERVABLE_VARS and var not in ("ev", "cl"):
                return True
        elif field == "*":
            return True
        elif var == "ev" and field not in UNOBSERVABLE_EV:
            return True
        elif var == "cl" and field not in UNOBSERVABLE_CL:
            return True
    return False


def occurrences(validation):
    """From accepted traces only: action -> {run: line points} for the steps that count, action -> runs for the
    silent steps that do not; and the verdict of every run."""
    occ, silent, verdicts = {}, {}, {}
    for path in sorted(glob.glob(os.path.join(validation, "*.json"))):
        res = json.load(open(path))
        verdicts[res["run"]] = res["verdict"]
        if res["verdict"] != "ACCEPTED" or not res.get("steps"):
            continue
        steps = res["steps"]
        for i, s in enumerate(steps):
            labels = {(a, f) for a, f in s["acts"]}
            for a, f in s["acts"]:
                if a in TWIN and (TWIN[a], f) in labels:
                    continue
                if s["kind"] == "line":
                    occ.setdefault(a, {}).setdefault(res["run"], set()).add(s["point"])
                    continue
                if a in BOUND:
                    point, where = BOUND[a]
                    rng = range(i - 1, -1, -1) if where == "prev" else range(i + 1, len(steps))
                    tied = next((steps[j] for j in rng if steps[j]["kind"] == "line" and steps[j]["fiber"] == f), None)
                    if tied and tied["point"] == point:
                        occ.setdefault(a, {}).setdefault(res["run"], set()).add(point + " (bound)")
                        continue
                silent.setdefault(a, set()).add(res["run"])
    return occ, silent, verdicts


def stress_outcomes():
    out = {}
    for path in glob.glob(os.path.join(STRESS, "*.json")):
        d = json.load(open(path))
        out[d["scenario"]] = d
    return out


def tr(runs, limit=4):
    names = sorted(runs)
    shown = ", ".join(f"`traces/{r}.ndjson`" for r in names[:limit])
    return shown + (f" (+{len(names) - limit} more)" if len(names) > limit else "")


def main():
    validation, target = sys.argv[1], sys.argv[2]
    text = strip_comments(open(BASE).read())
    variables = set()
    for block in re.findall(r"^VARIABLES?\b(.*?)(?=^\S)", text, flags=re.M | re.S):
        variables |= set(re.findall(r"\b([a-zA-Z][A-Za-z0-9]*)\b", block))
    defs = definitions(text)
    actions = next_actions(defs)
    wr = writes(defs, variables)
    occ, silent, verdicts = occurrences(validation)
    stress = stress_outcomes()

    rows, covered, event_only, denominator = [], 0, 0, 0
    for a in actions:
        if a in EXCLUDED:
            rows.append((a, "excluded", "", EXCLUDED[a]))
            continue
        denominator += 1
        if a in occ:
            only = not observable(wr.get(a, set()))
            status = "event only" if only else "covered"
            covered += 1
            event_only += only
            how = DRIVEN.get(a, "Line " + ", ".join(sorted({p for ps in occ[a].values() for p in ps})))
            if only:
                shown = sorted(w for w in wr.get(a, set()) if w not in ("ev", "cl"))
                how += "; writes only " + ", ".join(f"`{w}`" for w in shown)
            rows.append((a, status, f"{how} ({tr(occ[a])})", ""))
        else:
            why = REASONS.get(a, "Silent in Trace.tla, " + NO_POINT)
            why += (f". Runs, silently, in {tr(silent[a])}" if a in silent else ". No accepted trace reaches it")
            rows.append((a, "not covered", "", why))

    pct = 100.0 * covered / denominator
    first = f"Real coverage: {covered}/{denominator} ({pct:.1f}%)"
    if event_only:
        first += f"; {covered - event_only}/{denominator} without event-only actions"
    if pct < 90.0:
        first += " - below the 90% target"

    accepted = sorted(r for r, v in verdicts.items() if v == "ACCEPTED")
    rejected = sorted(r for r, v in verdicts.items() if v != "ACCEPTED")
    uncovered = [a for a, st, _, _ in rows if st == "not covered"]
    scope = [a for a in uncovered if a in OUT_OF_SCOPE]
    probe = [a for a in uncovered if a not in OUT_OF_SCOPE]
    needs = {}
    for a in scope:
        needs.setdefault(OUT_OF_SCOPE[a], []).append(f"`{a}`")
    reach = denominator - len(probe)
    summary = (
        f"{len(uncovered)} of the {denominator} actions are not covered. {len(probe)} of them have no "
        "`EvaluationProbe` point at their code: Trace.tla runs them silently, or they need a window that no hold can "
        "open. This task adds no instrumentation to main code (instrumentation-spec.md 3.1, OBS-1 to OBS-9)."
    )
    if scope:
        summary += f" The other {len(scope)} need inputs the task leaves out: " + "; ".join(
            f"{' and '.join(names)} {'needs' if len(names) == 1 else 'need'} {what}" for what, names in needs.items()
        ) + "."
    ceiling = 100.0 * reach / denominator
    summary += f" Without new probe points, coverage cannot pass {reach}/{denominator} ({ceiling:.1f}%)"
    summary += ", so the 90% target is out of reach." if ceiling < 90.0 else "."
    out = [first, ""]
    out.append(
        f"Counted from the {len(accepted)} traces `spec/Trace.cfg` accepts in full, of {len(verdicts)} "
        f"(`out/validation/summary.tsv`). Not counted: "
        + (", ".join(f"`{r}` ({verdicts[r].lower()})" for r in rejected) or "none")
        + f". {summary} Each uncovered action is listed below with what blocks it; most of them run, silently, in "
        "the accepted traces. Recomputed by `python3 -I harness/coverage.py out/validation "
        "out/trace-coverage.md` (`harness/run.sh` runs it)."
    )
    out += ["", EXCLUDED_NOTE, "", "## Actions", "",
            "| Action | Status | Driven and observed by | Reason if not covered |",
            "|--------|--------|------------------------|-----------------------|"]
    for a, st, how, why in rows:
        out.append(f"| {a} | {st} | {how} | {why} |")

    out += ["", "## Unobservable Fields", "",
            "From instrumentation-spec.md 2.9; left out of every post-state comparison.", "",
            "| Field | Why it has no code counterpart |", "|-------|--------------------------------|"]
    for v, why in UNOBSERVABLE_VARS.items():
        out.append(f"| `{v}` | {why} |")
    for f, why in UNOBSERVABLE_EV.items():
        out.append(f"| `ev[f].{f}` | {why} |")
    for f, why in UNOBSERVABLE_CL.items():
        out.append(f"| `cl[f].{f}` | {why} |")

    out += ["", "## Bug-Relevant Paths", "",
            "| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |",
            "|------------------------|-------------------------------------|----------------|"]
    for row, runs, note in BUG_PATHS:
        present = [r for r in runs if r in verdicts]
        cells = ", ".join(f"`traces/{r}.ndjson`" + ("" if verdicts[r] == "ACCEPTED" else f" ({verdicts[r].lower()})")
                          for r in present)
        reason = ""
        if row == "D-5":
            s = stress.get("stress_torn_hooks", {})
            if "stress_torn_hooks" in present:
                cells += (f": stress run, hit in attempt {s.get('attempts', '?')} ({s.get('shows', '')})")
                reason = ("The stress hit is not D-5. The accepted trace shows P reading both lists after X's API "
                          "clear and before X's client add (both tiers empty, h1 runs 0 times): a state that existed, "
                          "between the move's two calls. The torn read is h1 running twice: the API list read before "
                          "the clear and the client list after the add, both of X's writes between the two `Ref.get`s "
                          "(HookPipeline.scala:27-28), which have no point between them (OBS-1). The run's check "
                          "(`ran != 1`) counts both. Reached in the model only (MC_hunt_s3_snapshot)")
            else:
                reason = (f"Stress run not hit in {s.get('attempts', '?')} attempts. The interleaving lies between two "
                          "`Ref.get`s with no point (OBS-1), and Trace.tla applies both reads together")
        elif row == "D-13":
            s = stress.get("stress_uncounted_call", {})
            cells += ": the caller is interrupted while its call fiber is held before the CAS"
            if s.get("hit"):
                cells += f"; `traces/stress_uncounted_call.ndjson` (stress hit, attempt {s['attempts']})"
            reason = ("The bug needs the call fiber's CAS (Evaluator.scala:278) between `abandon`'s two CASes "
                      "(:266, :268), which run in one `ZIO.succeed` with no point between them (OBS-4). Holds cannot "
                      "place it there, and Trace.tla's silent steps run both CASes before any later line. "
                      + (f"The stress run `stress_uncounted_call` hit it in attempt {s['attempts']}" if s.get("hit")
                         else f"The stress run `stress_uncounted_call` did not hit it in {s.get('attempts', '?')} "
                              "attempts (the window is two adjacent CAS instructions)"))
        elif note:
            cells += f": {note}"
        if not present:
            reason = reason or "No trace"
        out.append(f"| {row} | {cells} | {reason} |")
    open(target, "w").write("\n".join(out) + "\n")
    print(first)


if __name__ == "__main__":
    main()
