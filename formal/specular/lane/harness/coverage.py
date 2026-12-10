#!/usr/bin/env python3
"""Count real coverage of spec/base.tla's actions from the accepted traces; write out/trace-coverage.md.

Inputs:
  out/validation/<run>.json       validate_traces.py: the verdict; for an accepted trace its explanation (the label each
                                   step consumed, the base.tla actions and branches the step is an instance of, the
                                   invariants broken after it) and the finding checks (End_/Keep_, coverage/TraceCov.tla)
  out/validation/forced.json      validate_traces.py's forced-action phase (coverage/TraceCovWithout.tla)
  out/traces/<run>.ndjson         the labels
  out/test-output.log             the scenario suites' output (run.sh): what each run observed

Counting follows the harness-generation reference (references/trace-coverage.md, "What Counts"): an action is covered
when an accepted trace forces it (no behaviour that avoids the action consumes every label) through the action's own
label, consumed by the step and compared by ValidatePostState (labelled). A silent step's event is one Trace.tla
infers, which covers nothing: a forced silent step is reported as not covered, with the trace that forces it and what
a record of its own would need (instrumentation-spec.md 2.6 had counted it; the reference governs the count).

usage: coverage.py    (writes out/trace-coverage.md and out/coverage.json; exits 1 if an input is missing;
                      harness/trace-coverage.md is the archived run's)
"""
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
WORK = ROOT / "out"  # git-ignored
VALIDATION = WORK / "validation"

# --- the denominator: base.tla's actions, without the model's bookkeeping -------------------------------------------

ORDER = ["DelegateEmit", "DelegateTask", "MPEnqueue", "CBEnqueue", "LaneEmit", "EmitterRun",
         "CBEvalFail", "CBTimeout", "CBProbeOk",
         "SdkInitCheck", "SdkInitReturnOk", "SdkInitReturnFail", "SdkInitPublish", "SdkShutRun",
         "EndCycleTarget", "EndCycleXDrain", "EndCycleClose", "EndCycleDetach",
         "BridgeCheck", "BridgeApply",
         "LibSwapStart", "LibBind", "LibReclaim", "LibSettleOk", "LibSettleFail", "LibSettleTimeout",
         "LibRollback", "LibRollbackRefused", "LibGateDown", "LibReconcileRead", "LibReconcileApply",
         "LibSwitchName", "LibSwitchTo"]
EXCLUDED = {
    "LibSkipOp": "Model bookkeeping: a scripted op with nothing to do moves the script on; no code step "
                 "(instrumentation-spec 2.6)",
    "Done": "Stuttering once the script ran and everything is quiet; no code step (instrumentation-spec 2.6)",
}

# Labelled steps (instrumentation-spec 2.2): the label the step consumes, and what ValidatePostState compares.
LABELLED = {
    "DelegateEmit": ("ProviderEmit", "`emits'[d] = emits[d] + 1`, for the label's provider and event"),
    "SdkInitCheck": ("InitEntering", "`irun' /= irun` (the init branch: the SDK found the manager NOT_READY)"),
    "SdkInitReturnOk": ("InitOutcome", "`attempt'[w] = \"ok\"` for the label's provider"),
    "SdkInitReturnFail": ("InitOutcome", "`attempt'[w] = \"err\"` for the label's provider"),
    "SdkShutRun": ("ProviderShutDown", "`down'[w]` for the label's provider"),
    "EndCycleTarget": ("ShutdownReturned", "`ecyc'[w] \\in {\"close\", \"xdrain\"}`"),
    "BridgeCheck": ("DeliverEvent", "matched to a pending handler of the label's event and provider name"),
    "LibSettleTimeout": ("SwapTimeout", "`status' = \"Error\"`, `lpc' = \"gatedown\"`"),
    "LibSettleFail": ("ApplySignal", "`status' = \"Error\"`, `lpc' \\in {\"rollback\", \"gatedown\"}` "
                                     "(`ApplySignal SwapFailed`)"),
    "LibRollbackRefused": ("RollbackRefused", "`lpc' = \"gatedown\"`, `prev' = \"none\"`"),
    "CBEvalFail": ("EvalOutcome", "`evals' = evals + 1` (`EvalOutcome:fail`)"),
    "CBProbeOk": ("EvalOutcome", "`evals' = evals + 1` (`EvalOutcome:ok`)"),
    "CBTimeout": ("ClockAdvance", "`brk' = \"half\"`"),
}

# What drives each action in the scenarios (harness/src), and where its code is.
DRIVEN = {
    "DelegateEmit": "a testkit provider emitting on cue (`LaneHarness.emit`: `ProviderEmit` recorded, then "
                    "`EventProvider.emit` on a blocking fiber); in S8 from inside x's `shutdown()` (FaultyProvider "
                    "`Fault.Emit`, `ProviderEmit` recorded by a one-shot probe action at that call's `ProviderShutDown`)",
    "DelegateTask": "the delegate's emitter task running its attachment: ManagedProvider's callback check "
                    "(ManagedProvider.scala:419-432), the cache's forward, the breaker's decision",
    "MPEnqueue": "ManagedProvider's callback enqueueing on the cycle's current lane (ManagedProvider.scala:427-430)",
    "CBEnqueue": "the breaker's enqueue after its decision (CircuitBreakerProvider.scala:213, :464-468): an evaluation's "
                 "STALE and a probe's READY in S4",
    "LaneEmit": "the lane thread's `owner.emit`, capturing the owner's listener and attachment "
                "(OrderedEmitter.scala:85-87, EventProvider.java:97-125)",
    "EmitterRun": "the owner's emitter task: the state manager's write and the API's handlers",
    "CBEvalFail": "an evaluation through the breaker whose delegate throws (S4: `RecordingFlags` armed to fail); "
                  "`EvalOutcome:fail` recorded on the evaluating thread before the throw",
    "CBTimeout": "the breaker's `Ticker` moved past its reset timeout by the test (S4), then `ClockAdvance`",
    "CBProbeOk": "the half-open probe answering (S4: `RecordingFlags` armed ok); `EvalOutcome:ok`",
    "SdkInitCheck": "the SDK's init task calling the wrapper's `initialize()` after its NOT_READY check",
    "SdkInitReturnOk": "the wrapper's `initialize()` returning: the attempt's outcome (ManagedProvider.scala:380-390)",
    "SdkInitReturnFail": "y's `initialize()` throwing at its real call site (S7: FaultyProvider `Fault.Throw`)",
    "SdkInitPublish": "the SDK's steps once the wrapper's `initialize()` returned: FPSM's READY/ERROR write, "
                      "afterInit/afterError's handlers and `shutDownOld` (FeatureProviderStateManager.java:25-45, "
                      "ProviderRepository.java:257-274); held apart from `InitOutcome` in the init-returned-held run",
    "SdkShutRun": "the SDK's queued `shutdown()` of the replaced wrapper, on its task executor",
    "EndCycleTarget": "the delegate's (S3: the cache's one-shot) `shutdown()` returning inside endCycle; the provider "
                      "comes from the same call's `ProviderShutDown` (converter)",
    "EndCycleXDrain": "the cache's one-shot shutdown: its lane drained and closed, then `super.shutdown()` stops its "
                      "emitter (S3; CachingProvider.scala:208-215)",
    "EndCycleClose": "endCycle closing the cycle's lane (ManagedProvider.scala:321); the swap back's admission waits "
                     "for it",
    "EndCycleDetach": "endCycle detaching the delegate once the lane drained (ManagedProvider.scala:322-324); the swap "
                      "back's admission waits for it",
    "BridgeCheck": "the bridge's handler receiving an event on the SDK's handler pool (EventBridge.scala:225), before "
                   "its identity check",
    "BridgeApply": "the handler's serialized step (EventBridge.scala:88-109): its `ApplySignal` is recorded before it",
    "LibSwapStart": "`setProvider`'s admission: gate up, status NotReady, the bridge renamed",
    "LibBind": "the SDK registration under the API write lock (bindReclaiming)",
    "LibReclaim": "bindReclaiming's second bind of a wrapper still attached: the rollback to x (S7)",
    "LibSettleOk": "the settle's slot read once the attempt returned, or once a STALE the provider reported while it "
                   "initialized completed the attempt's `stale` (ProviderRegistration.scala:223-225; the init-window "
                   "runs)",
    "LibSettleFail": "the failed attempt's status (S7)",
    "LibSettleTimeout": "the swap's deadline, fired by the test (`LatchedDeadline`) while y's `initialize()` hangs "
                        "(FaultyProvider `Fault.HangUntilReleased`)",
    "LibRollback": "the rollback's admission (FeatureFlagsLive.scala:346, :398-409)",
    "LibRollbackRefused": "",
    "LibGateDown": "the swap's gate step (FeatureFlagsLive.scala:905-924)",
    "LibReconcileRead": "the reconcile's slot read (FeatureFlagsLive.scala:1120-1142)",
    "LibReconcileApply": "the reconcile's apply of what it read",
    "LibSwitchName": "`fromAcquireAsync`'s switch renaming the bridge (S2)",
    "LibSwitchTo": "`ManagedProvider.switchTo` (S2; ManagedProvider.scala:106-114)",
}


def then(labels, a, b):
    """Some label matching `a` is followed by one matching `b`."""
    for i, lab in enumerate(labels):
        if a(lab):
            return any(b(x) for x in labels[i + 1:])
    return False


def act(*names):
    return lambda lab: lab["action"] in names


def sig(*names):
    return lambda lab: lab["action"] == "ApplySignal" and lab.get("signal") in names


EVENT_SIGNALS = ("EventReady", "EventStale", "EventError(false)", "EventError(true)")
LANE = ["DelegateTask", "MPEnqueue", "CBEnqueue", "LaneEmit", "EmitterRun"]

# Silent steps (instrumentation-spec 2.6): the labels around them that the trace must have.
BRACKETS = {
    "LibSwapStart": ("`SwapStart` ... `SwapBind`", lambda L: then(L, act("SwapStart"), act("SwapBind"))),
    "LibBind": ("`SwapBind`/`SwapRollback` ... `SdkBind`/`RollbackBind`",
                lambda L: then(L, act("SwapBind", "SwapRollback"), act("SdkBind", "RollbackBind"))),
    "LibReclaim": ("`SwapRollback` ... `RollbackBind`", lambda L: then(L, act("SwapRollback"), act("RollbackBind"))),
    "LibRollback": ("`SwapRollback` ... `RollbackBind`", lambda L: then(L, act("SwapRollback"), act("RollbackBind"))),
    "LibSettleOk": ("`SdkBind`/`RollbackBind` ... `ApplySignal SwapSucceeded/RollbackSucceeded`",
                    lambda L: then(L, act("SdkBind", "RollbackBind"), sig("SwapSucceeded", "RollbackSucceeded"))),
    "LibSettleFail": ("a rollback's: `RollbackBind` ... `GateDown`",
                      lambda L: then(L, act("RollbackBind"), act("GateDown"))),
    "LibSettleTimeout": ("a rollback's: `RollbackBind` ... `GateDown`",
                         lambda L: then(L, act("RollbackBind"), act("GateDown"))),
    "LibGateDown": ("`GateDown` ... `SwapReconcile`", lambda L: then(L, act("GateDown"), act("SwapReconcile"))),
    "LibReconcileRead": ("`SwapReconcile` ... `SwapDone`", lambda L: then(L, act("SwapReconcile"), act("SwapDone"))),
    "LibReconcileApply": ("`SwapReconcile` ... `SwapDone`", lambda L: then(L, act("SwapReconcile"), act("SwapDone"))),
    "LibSwitchName": ("`AcquireSwitched(true)`", lambda L: any(x["action"] == "AcquireSwitched" and x.get("ok")
                                                               for x in L)),
    "LibSwitchTo": ("`AcquireSwitched(true)`", lambda L: any(x["action"] == "AcquireSwitched" and x.get("ok")
                                                             for x in L)),
    "BridgeApply": ("an event `ApplySignal` ... `StatusWritten`",
                    lambda L: then(L, sig(*EVENT_SIGNALS), act("StatusWritten"))),
    "EndCycleXDrain": ("`ShutdownReturned` ... the next `SwapStart`",
                       lambda L: then(L, act("ShutdownReturned"), act("SwapStart"))),
    "EndCycleClose": ("`ShutdownReturned` ... the next `SwapStart`",
                      lambda L: then(L, act("ShutdownReturned"), act("SwapStart"))),
    "EndCycleDetach": ("`ShutdownReturned` ... the next `SwapStart`",
                       lambda L: then(L, act("ShutdownReturned"), act("SwapStart"))),
    "SdkInitPublish": ("`InitReturned` ... `SlotSeen`/`DeliverEvent`",
                       lambda L: then(L, act("InitReturned"), act("SlotSeen", "DeliverEvent"))),
}
for _name in LANE:
    BRACKETS[_name] = ("an emission (`ProviderEmit`, `EvalOutcome`) ... `DeliverEvent`/`SlotSeen`",
                       lambda L: then(L, act("ProviderEmit", "EvalOutcome"), act("DeliverEvent", "SlotSeen")))

# For a silent step: what a record of its own would take, and what blocks it in this run.
NO_POINT = "; the run's constraints forbid new main-code instrumentation"
WHY_SILENT = {
    "DelegateTask": "a probe point in ManagedProvider's callback (ManagedProvider.scala:419-432) and the extras "
                    "wrappers' `onDelegateEvent` (CachingProvider.scala:184-187, CircuitBreakerProvider.scala:198-214)"
                    + NO_POINT,
    "MPEnqueue": "a probe point at the callback's enqueue (ManagedProvider.scala:427-430)" + NO_POINT,
    "CBEnqueue": "a probe point at the breaker's enqueue (CircuitBreakerProvider.scala:213, :464-468)" + NO_POINT,
    "LaneEmit": "a probe point on the lane thread before `owner.emit` (OrderedEmitter.scala:85-87)" + NO_POINT,
    "EmitterRun": "a record inside the SDK's emitter task (EventProvider.java:109-122, FPSM.onEmit): third-party code "
                  "with no probe point. The test's API handlers (`SlotSeen`) read its write afterwards but do not "
                  "identify the step",
    "SdkInitPublish": "a record inside the SDK after the wrapper's `initialize()` returned "
                      "(FeatureProviderStateManager.java:25-45, ProviderRepository.java:257-274): third-party code with "
                      "no probe point; `InitReturned` is the last library record before it",
    "EndCycleXDrain": "a probe point in the extras wrapper's one-shot shutdown after its lane drained "
                      "(CachingProvider.scala:208-215, CircuitBreakerProvider.scala:242-248)" + NO_POINT,
    "EndCycleClose": "a probe point at endCycle's `cycleLane.close()` (ManagedProvider.scala:321)" + NO_POINT,
    "EndCycleDetach": "a probe point at endCycle's detach (ManagedProvider.scala:322-325)" + NO_POINT,
    "BridgeApply": "a record of the serialized step itself: its code records `StatusWritten` (EventBridge.scala:73) "
                   "only when the status changes, and every serialized transition (a handler's, the reconcile's, the "
                   "swap's) records that same point, so it does not identify this step. A point of its own is main-code "
                   "instrumentation, which the run forbids",
    "LibSwapStart": "a probe point at the swap's gate step (FeatureFlagsLive.scala:814); `SwapStart` and `SwapBind` "
                    "only bracket it" + NO_POINT,
    "LibBind": "a probe point inside the register call under the API write lock (ProviderStateAccess.bindReclaiming); "
               "`SwapBind`/`SdkBind` only bracket it" + NO_POINT,
    "LibReclaim": "a probe point at bindReclaiming's second bind; `SwapRollback`/`RollbackBind` only bracket it"
                  + NO_POINT,
    "LibSettleOk": "a probe point at the settle's slot read (ProviderRegistration.scala:239, :269-283); the "
                   "`SwapSucceeded` record after it carries the settled state but sits after the gate's serialized "
                   "step" + NO_POINT,
    "LibRollback": "a probe point at the rollback's admission (FeatureFlagsLive.scala:346, :398-409)" + NO_POINT,
    "LibGateDown": "a probe point at the gate step (FeatureFlagsLive.scala:905-924); `GateDown` and `SwapReconcile` "
                   "only bracket it" + NO_POINT,
    "LibReconcileRead": "a probe point at the reconcile's slot read (FeatureFlagsLive.scala:1120-1142)" + NO_POINT,
    "LibReconcileApply": "a record of the reconcile's serialized apply; as for `BridgeApply`, the shared "
                         "`StatusWritten` does not identify it" + NO_POINT,
    "LibSwitchName": "a probe point at the switch's rename (FeatureFlagsLive.scala:1081-1103); `AcquireSwitched` "
                     "follows the whole switch" + NO_POINT,
    "LibSwitchTo": "a probe point in `ManagedProvider.switchTo` (ManagedProvider.scala:106-114)" + NO_POINT,
}

NOT_COVERED = {
    "LibRollbackRefused":
        "Unreachable through base.tla's own steps. It needs a failed swap's rollback to find the SDK still owing the "
        "previous wrapper a shutdown (`Owed(prev)`), but a swap starts only once its target is owed nothing "
        "(`LibSwapStart`'s `~Owed(w)`), and a failed `initialize()` queues no shutdown of the provider "
        "it replaced (`SdkInitReturnFail`; ProviderRepository.java:262-274 as base.tla cites it). TLC confirms it: "
        "`NoRefusal == ~(lpc = \"rollback\" /\\ Owed(prev))` (coverage/RollbackRefusedReach.tla) holds over MC.tla "
        "with MC.cfg's bounds and the scripts ScriptSwap and ScriptSwapBack, and with x behind a CachingProvider "
        "(numbers in INSTRUMENTATION.md). The code refuses a rollback (`refused`, FeatureFlagsLive.scala:398-409, "
        "`RollbackRefused` at :406) when the previous provider's `shutdown()` is still running after "
        "`SdkShutDownWait` (`awaitShutDownReturned`, :346, :355-359), which only the async build's init watchdog "
        "causes on a single instance (:328-331), or when the registration is refused before it binds; neither state "
        "is in base.tla (instrumentation-spec 3.7). A run driven there would be rejected at its first "
        "out-of-model label, so it would cover nothing",
}

# instrumentation-spec 2.6's model-only variables, and Trace.tla's and TraceCov.tla's bookkeeping.
UNOBSERVABLE = [
    ("dropB, skipInit, lostW, strag, oldCycW, fatalOf",
     "Ghosts for the boundary invariants: set by the step that would break one, read only by the invariants (the "
     "findings' End_/Keep_ checks evaluate them over the explanations)"),
    ("swDone", "Ghost: the switch ran. Read by the invariants and as part of `AcquireSwitched`'s check"),
    ("mlast", "Ghost: per state manager, the source of the last event written to it; read only by the invariants"),
    ("nm, nl, si", "Model counters: state managers and lanes created, the script position"),
    ("lane, lowner, ecap", "Lane ids (the code has `OrderedEmitter` objects, not numbers) and endCycle's captured "
                           "(lane id, generation)"),
    ("l, hrec, rrec", "Trace.tla's bookkeeping: the next label, the recorded applies whose step has not run"),
    ("took, broke", "TraceCov.tla's bookkeeping: the step's tags, the invariants broken after it"),
]

OBSERVED_NOT_COMPARED = [
    ("rb, prev", "instrumentation-spec 2.6 lists them with the counters, but labels read them: `SwapBind`, "
                 "`SdkBind` and `RollbackBind` check `rb`; `RollbackRefused` checks `prev' = \"none\"`"),
    ("dtasks, mpq, cbq, lq, lwait, etasks",
     "the emitter tasks, the callbacks' pending enqueues, the lanes' queues: no probe point there, and the guidance "
     "forbids new ones. The deliveries (`SlotSeen`, `DeliverEvent`) and the per-trace budgets pin them"),
    ("lst, xexec, xshut", "a lane's open/closed state and the extras wrapper's emitter and one-shot flag: read by no "
                          "label (S3's test reads `laneRunning`, which is not recorded)"),
    ("slot, mprov, mst, lsn, att, wl, inits, irun, shuts",
     "the SDK's registry and tasks: the slot's state by `SlotSeen`; the slot's wrapper by `SdkBind`/`RollbackBind`; "
     "`irun` by `InitEntering`; `shuts` through `ProviderShutDown`; the rest pinned by later labels"),
    ("dto, cur, down, gen, datt, attempt, ecyc, emits",
     "ManagedProvider's cycle state: `cur` by `AcquireSwitched`, `down` by `ProviderShutDown`, `attempt` by "
     "`InitOutcome`, `ecyc` by `ShutdownReturned`, `emits` by `ProviderEmit`; `dto`, `gen`, `datt` pinned by later "
     "labels"),
    ("brk, evals", "the breaker: `evals` by `EvalOutcome` and `ClockAdvance`, `brk` by `ClockAdvance`"),
    ("status, gate, lpc, inst, nameRef, htasks, recon",
     "the library: `status` by `StatusWritten` and the settles' `ApplySignal`; `lpc` and `gate` by the swap's check "
     "labels; `inst` by `SwapStart` and the binds; `nameRef` and `htasks` by `DeliverEvent`; `recon` by the "
     "reconcile's `ApplySignal`"),
]

# Branches TraceCov.tla tags (Took), for the bug-relevant paths.
BRANCHES = [
    ("SdkInitCheck.skip", "D-7: the SDK skips `initialize()`"),
    ("SdkInitCheck.newCycle", "S3/S8: `initialize()` after a shutdown starts a new cycle and lane"),
    ("SdkShutRun.absorbed", "a second `shutdown()` of a cycle already shut down"),
    ("EndCycleTarget.extras", "D-1: the extras wrapper's one-shot shutdown"),
    ("EndCycleDetach.newCycle", "D-8: endCycle's detach skipped, a new cycle having started"),
    ("DelegateTask.replaced", "D-2/Q1: the MP callback drops a replaced delegate's event"),
    ("MPEnqueue.closed", "D-1: an MP enqueue on a closed lane"),
    ("CBEnqueue.closed", "D-1: a breaker enqueue on a closed lane"),
    ("DelegateTask.cacheClosed", "D-1: the cache's forward to its closed lane"),
    ("CBEnqueue.withheld", "D-4: the breaker withholds a READY"),
    ("LaneEmit.dropped", "a lane emission with no listener and no attachment, or a stopped emitter"),
    ("EmitterRun.orphanWrite", "Q2/S7: a write to a state manager no slot holds"),
    ("EmitterRun.noHandlers", "Q2: an attached emission whose handlers do not run (the slot holds another wrapper)"),
    ("BridgeCheck.dropped", "Q1/D-5: the bridge's identity guard drops an event named for another provider"),
    ("BridgeApply.gated", "an admitted signal dropped while the swap gate is up"),
    ("BridgeApply.fatal", "D-5: a FATAL applied as sent"),
    ("LibBind.attached", "S7: the bind finds the wrapper still attached and reclaims it"),
    ("MPEnqueue.staleForAttempt", "init window: a STALE that arrives while the attempt runs is enqueued for it"),
    ("EmitterRun.staleForAttempt", "init window: its delivery completes the running attempt's `stale`"),
    ("LibSettleOk.stale", "init window: the settle completes on that STALE before the attempt's outcome"),
    ("SdkInitPublish.unbound", "Q2: the SDK's READY/ERROR write and handlers once the slot holds another wrapper"),
    ("LibSettleTimeout.unpublished", "awaitWritten's bound: the attempt settled, the slot still NOT_READY"),
]

# Run name (without its id) -> the tag its ZIO.debug line starts with.
TAGS = [
    (r"lane-swap-timeout", r"\[timeout\]"), (r"lane-swap", r"\[swap\]"),
    (r"lane-s1-held-swapbind", r"\[S1 SwapBind\]"), (r"lane-s1-held-sdkbind", r"\[S1 SdkBind\]"),
    (r"lane-s1-held-callback", r"\[S1 callback\]"), (r"lane-s2-switch-stale-before", r"\[S2 D-3\]"),
    (r"lane-s2-switch-straggler-(\d+)", r"\[S2 D-2 #{0}\]"), (r"lane-s2-switch-held", r"\[S2 D-2 held\]"),
    (r"lane-s3-cache-swap-back", r"\[S3\]"), (r"lane-s4-breaker-(\d+)", r"\[S4 #{0}\]"),
    (r"lane-s5-held-fatal", r"\[S5\]"), (r"lane-s6-held-reconcile", r"\[S6\]"),
    (r"lane-s7-rollback-(\d+)", r"\[S7 #{0}\]"), (r"lane-s8-held-old-cycle", r"\[S8 held\]"),
    (r"lane-s8-old-cycle-(\d+)", r"\[S8 #{0}\]"),
    (r"lane-init-stale-hang", r"\[init-stale-hang\]"), (r"lane-init-stale-inside", r"\[init-stale-inside\]"),
    (r"lane-init-returned-held", r"\[init-returned-held\]"),
]


class Inputs:
    """Everything the report reads, loaded once."""

    def __init__(self):
        self.results = {}
        for f in sorted(VALIDATION.glob("*.json")):
            if f.name == "forced.json":
                continue
            res = json.loads(f.read_text())
            if (WORK / res["trace"]).exists():
                self.results[res["run"]] = res
        missing = sorted(p.stem for p in (WORK / "traces").glob("*.ndjson") if p.stem not in self.results)
        if missing:
            raise SystemExit(f"coverage.py: no validation result for {', '.join(missing)}; run validate_traces.py")
        forced = VALIDATION / "forced.json"
        if not forced.exists():
            raise SystemExit("coverage.py: no out/validation/forced.json; run validate_traces.py")
        self.forced = json.loads(forced.read_text())
        self.accepted = {r: res for r, res in self.results.items()
                         if res["verdict"] == "ACCEPTED" and "steps" in res}
        self._labels = {}
        # run.sh's log, and the logs of runs recorded on their own (test-output-<name>.log).
        self.lines = [line for log in sorted(WORK.glob("test-output*.log"))
                      for line in log.read_text(errors="replace").splitlines()]

    def labels(self, run):
        if run not in self._labels:
            text = (WORK / "traces" / f"{run}.ndjson").read_text()
            self._labels[run] = [json.loads(line) for line in text.splitlines() if line.strip()]
        return self._labels[run]

    def runs(self, prefix):
        return sorted(r for r in self.results if r.startswith(prefix))

    def acc(self, prefix):
        return sorted(r for r in self.accepted if r.startswith(prefix))

    def tags(self, run):
        return {t for s in self.accepted[run]["steps"] for t in s["took"]} if run in self.accepted else set()

    def finding(self, run, inv):
        """'forced', 'end' (some full match ends breaking it), or None."""
        f = self.accepted.get(run, {}).get("findings", {}).get(inv, {})
        return "forced" if f.get("forced") else "end" if f.get("end") else None

    def detail(self, run):
        return self.results[run].get("detail", "")

    def quote(self, run):
        stem = run.rsplit("-", 1)[0]
        for pattern, tag in TAGS:
            m = re.fullmatch(pattern, stem)
            if m:
                rx = re.compile("^" + tag.format(*m.groups()))
                line = next((l.strip() for l in self.lines if rx.match(l)), None)
                return f"`{line}`" if line else "(no output line in harness/test-output.log)"
        return "(no output line)"


def tr(run):
    return f"`traces/{run}.ndjson`"


def trs(runs):
    return ", ".join(tr(r) for r in runs)


def plural(n, word):
    return f"{n} {word}{'' if n == 1 else 's'}"


# --- actions -----------------------------------------------------------------------------------------------------

def action_rows(inp):
    rows, covered, how_of = [], [], {}
    for a in ORDER:
        expl = [r for r in inp.accepted if a in inp.tags(r)]
        f = inp.forced.get(a, {})
        run = f.get("forced_by")
        how = None
        if run in inp.accepted:
            steps = inp.accepted[run]["steps"]
            if a in LABELLED and any(s["label"] == LABELLED[a][0] and a in s["took"] for s in steps):
                how = "labelled"
            elif a in BRACKETS and BRACKETS[a][1](inp.labels(run)) and any(s["label"] is None and a in s["took"]
                                                                           for s in steps):
                how = "silent"
        if how:
            how_of[a] = how
        if how == "labelled":
            covered.append(a)
            rows.append(f"| {a} | covered | {DRIVEN[a]}. Forced by {tr(run)}; labelled at `{LABELLED[a][0]}`: "
                        f"{LABELLED[a][1]}; in {plural(len(expl), 'explanation')} |  |")
        elif how == "silent":
            rows.append(f"| {a} | not covered | {DRIVEN[a]}. Forced by {tr(run)} (silent, between "
                        f"{BRACKETS[a][0]}; in {plural(len(expl), 'explanation')}) | Silent: the step ran (every "
                        "explanation of that trace takes it), but its event is one Trace.tla infers, which covers "
                        f"nothing. A record of its own needs {WHY_SILENT[a]} |")
        else:
            if a in NOT_COVERED:
                reason = NOT_COVERED[a]
            elif run and run not in inp.accepted:
                reason = (f"harness/validation/forced.json names {run}, which is not an accepted trace now: rerun "
                          "`validate_traces.py --forced-only`")
            elif run:
                reason = f"forced by {tr(run)}, but that trace lacks the records instrumentation-spec 2.6 asks for"
            elif expl:
                reason = (f"in {plural(len(expl), 'explanation')}, but no trace tried forces it "
                          f"({trs(f.get('tried', []))})")
            else:
                reason = "no accepted trace's explanation takes it"
            rows.append(f"| {a} | not covered |  | {reason} |")
    for a, why in EXCLUDED.items():
        rows.append(f"| {a} | excluded |  | {why} |")
    return rows, covered, how_of


def branch_rows(inp):
    rows = []
    for tag, what in BRANCHES:
        runs = sorted(r for r in inp.accepted if tag in inp.tags(r))
        shown = trs(runs[:3]) + (f" and {len(runs) - 3} more" if len(runs) > 3 else "")
        rows.append(f"| `{tag}` | {what} | {shown if runs else 'none'} |")
    return rows


# --- bug-relevant paths ------------------------------------------------------------------------------------------

def model_says(inp, runs, inv):
    forced = [r for r in runs if inp.finding(r, inv) == "forced"]
    end = [r for r in runs if inp.finding(r, inv) == "end"]
    if forced and len(forced) == len(runs):
        return f"every explanation breaks `{inv}`"
    parts = []
    if forced:
        parts.append(f"every explanation of {trs(forced)} breaks `{inv}`")
    if end:
        parts.append(f"{trs(end)} {'is' if len(end) == 1 else 'are'} consistent with it (an explanation ends breaking "
                     f"`{inv}`; none is forced)")
    return "; ".join(parts) if parts else f"no explanation breaks `{inv}`"


def consumed(inp, run, idx):
    """The explanation step that consumed label `idx` (1-based)."""
    return next((s for s in inp.accepted[run]["steps"] if s["l"] == idx and s["label"] is not None), None)


def x_after_swap(inp, run):
    """x's DeliverEvents after the first SwapStart: (admitted, dropped by the identity guard)."""
    labels = inp.labels(run)
    start = next((i for i, x in enumerate(labels, 1) if x["action"] == "SwapStart"), None)
    admitted, dropped = 0, 0
    for i, x in enumerate(labels, 1):
        if start and i > start and x["action"] == "DeliverEvent" and x.get("provider") in ("x", "X"):
            step = consumed(inp, run, i)
            if step and "BridgeCheck.dropped" in step["took"]:
                dropped += 1
            else:
                admitted += 1
    return admitted, dropped


def straggler_kind(labels):
    """How x's STALE crossed (or did not cross) the switch to c in one unheld S2 run."""
    if any(x["action"] == "DeliverEvent" and x.get("provider") == "c" and x.get("event") == "PROVIDER_STALE"
           for x in labels):
        return "crossed"
    switched = next((i for i, x in enumerate(labels) if x["action"] == "AcquireSwitched"), len(labels))
    if any(x["action"] == "StatusWritten" and x.get("status") == "Stale" for x in labels[:switched]):
        return "before"
    return "dropped"


def inverted(labels):
    """A SlotSeen(STALE) after c's READY was seen in the slot: x's event landed after the stack's."""
    c_emit = next((i for i, x in enumerate(labels) if x["action"] == "ProviderEmit" and x.get("provider") == "c"), None)
    if c_emit is None:
        return False
    seen = [x.get("state") for x in labels[c_emit:] if x["action"] == "SlotSeen"]
    return "READY" in seen and "STALE" in seen[seen.index("READY"):]


def error_reached_api(labels):
    return any((x["action"] == "SlotSeen" and x.get("state") == "ERROR")
               or (x["action"] == "DeliverEvent" and x.get("event") == "PROVIDER_ERROR") for x in labels)


def bug_rows(inp):
    rows = []

    def row(name, text, reason=""):
        rows.append((name, text, reason))

    # S1 / Q1
    stages = [
        ("lane-s1-held-swapbind", "The swap held before its bind (`SwapBind`; the bridge already renamed to y), x's "
                                  "STALE"),
        ("lane-s1-held-sdkbind", "The swap held after its bind (`SdkBind`) and y's `initialize()` held "
                                 "(`InitEntered`), so b's manager is in the slot and a is still attached, x's ERROR; "
                                 "then x's READY after x's shutdown"),
        ("lane-s1-held-callback", "x's ERROR emitted before the swap and held in a's callback past its identity check "
                                  "(`HeldDetails`), released after the bind while y's `initialize()` is held"),
    ]
    parts, any_admitted, s1_runs = [], False, []
    for n, (prefix, what) in enumerate(stages, 1):
        runs = inp.acc(prefix)
        s1_runs += runs
        for r in runs:
            admitted, dropped = x_after_swap(inp, r)
            any_admitted |= admitted > 0
            if dropped + admitted:
                fate = (f"the instance's handler received {plural(dropped + admitted, 'x event')} after `SwapStart`"
                        + (f", {dropped} dropped by its identity guard (`BridgeCheck.dropped`)" if dropped else "")
                        + (f", {admitted} admitted" if admitted else ""))
            else:
                fate = "no x event reached the instance's handler after `SwapStart`"
            parts.append(f"({n}) {what} ({tr(r)}): {fate}; {inp.quote(r)}.")
        if not runs:
            parts.append(f"({n}) {what}: no accepted run.")
    found = [inv for inv in ("NoStragglerAfterSwitch", "NoStaleFatal", "NoLostWrite", "NoOldCycleWrite")
             if any(inp.finding(r, inv) for r in s1_runs)]
    verdict = ("Q1's inversion (a's pre-swap event applied after b's) is not reached: no x event is admitted after the "
               "swap started" if not any_admitted else "An x event is admitted after the swap started: see the runs")
    row("S1 (Q1: a's event across a plain swap)",
        "Three holds, one stage each. " + " ".join(parts) + f" {verdict}"
        + (f"; findings: {', '.join(found)}" if found else "; no explanation breaks a finding invariant") + ".",
        "" if s1_runs else "no accepted S1 run")

    # D-2 / S2
    held = inp.acc("lane-s2-switch-held")
    strag = inp.acc("lane-s2-switch-straggler")
    kinds = {r: straggler_kind(inp.labels(r)) for r in strag}
    inv_runs = [r for r in strag if inverted(inp.labels(r)) or inp.finding(r, "NoStragglerAfterSwitch")]

    def kind(k):
        return [r for r in strag if kinds[r] == k]

    outcomes = [(k, text) for k, text in [
        ("crossed", "crossed the switch and was delivered under c's name, so the bridge admitted it"),
        ("before", "was applied under x's name before the switch"),
        ("dropped", "reached the bridge under x's name after the rename to c and was dropped at its identity check"),
    ] if kind(k)]
    strag_text = (
        f"The unheld race ({plural(len(strag), 'run')}: held at `AcquireComposed`, released as x emits STALE): x's "
        "STALE " + "; ".join(f"{text} in {len(kind(k))} ({trs(kind(k))})" for k, text in outcomes) + ". "
        + (f"x's event landed after c's READY in {trs(inv_runs)}" if inv_runs
           else "In none did it land after c's READY"))
    if held:
        under_c = [r for r in held if any(x["action"] == "DeliverEvent" and x.get("provider") == "c"
                                          and x.get("event") == "PROVIDER_ERROR" for x in inp.labels(r))]
        row("D-2 / S2 (fallback straggler enqueued after the stack's event)",
            f"{trs(held)}: x's ERROR, emitted before the switch, held in a's callback after its identity check "
            "(`HeldDetails`); the switch to c; c's READY written and applied; then the release. The ERROR is written "
            "over c's READY"
            + (", delivered under c's name (`DeliverEvent` provider c), and applied" if under_c else "")
            + f"; {inp.quote(held[0])}. Model: {model_says(inp, held, 'NoStragglerAfterSwitch')}. {strag_text}.")
    else:
        row("D-2 / S2 (fallback straggler enqueued after the stack's event)", "",
            f"no accepted held run. {strag_text}")

    # D-3 / S2
    s2 = inp.acc("lane-s2-switch")
    d3 = [r for r in s2 if inp.finding(r, "SwitchCarriesNoOldState") == "forced"]
    sb = inp.acc("lane-s2-switch-stale-before")
    row("D-3 / S2 (fallback state carried across the switch)",
        (f"{trs(sb)}: x's STALE applied before the gate opens, then `AcquireSwitched(true)` with the slot STALE from x; "
         f"{inp.quote(sb[0]) if sb else ''}. Model: every explanation breaks `SwitchCarriesNoOldState` in "
         f"{trs(d3)}") if d3 else "",
        "" if d3 else "no accepted S2 run forces `SwitchCarriesNoOldState`")

    # D-1 / S3
    s3 = inp.acc("lane-s3-")
    row("D-1 / S3 (extras wrapper installed again after its one-shot shutdown)",
        (f"{trs(s3)}: CachingProvider(x) swapped off (the SDK's queued shutdown runs the cache's one-shot shutdown: "
         "`EndCycleTarget.extras`), swapped back (`SdkInitCheck.newCycle`), then x's ERROR, awaited, and a slot read "
         f"(`SlotSeen`); {inp.quote(s3[0])}. The test's evidence (instrumentation-spec 3.6): the slot stays READY, no "
         "API handler ran, and the cache's lane is not running after an enqueue, which an `Idle` or `Running` lane "
         "would be (OrderedEmitter.scala:35-39, :72-81): the event went to the lane the one-shot shutdown closed. "
         f"Model: {model_says(inp, s3, 'NoDropWhileBound')}; a dropped event leaves no record, so no label can force "
         "the drop") if s3 else "",
        "" if s3 else "no accepted S3 run")

    # D-4 / S4
    s4 = inp.acc("lane-s4-")
    hit = [r for r in s4 if inp.finding(r, "BreakerAgrees")]
    if hit:
        row("D-4 / S4 (breaker decisions enqueued out of order)",
            f"{trs(hit)}: {inp.quote(hit[0])}. Model: {model_says(inp, hit, 'BreakerAgrees')}")
    else:
        row("D-4 / S4 (breaker decisions enqueued out of order)", "",
            f"Driven, not hit: {plural(len(s4), 'accepted run')} ({trs(s4[:2])}{', ...' if len(s4) > 2 else ''}) fork "
            "x's READY against a failing evaluation through the breaker (`CBEvalFail`, `CBEnqueue`), then the reset "
            f"timeout and a probe; {inp.quote(s4[0]) if s4 else ''}. Each time the READY's enqueue came first. The "
            "window is on the delegate's emitter thread between the breaker's decision and its enqueue "
            "(CircuitBreakerProvider.scala:203 and :213): `reset()` and `isClosed` read no `Ticker` and call no user "
            "code, and nothing reads the event's details, so no test hold fits there; a hold in the `Ticker` during "
            "`recordFailure` only delays the STALE further. Only repetition can hit it; a deterministic run needs a "
            "probe point between the decision and the enqueue, which the guidance forbids")

    # D-5 / S5
    s5 = inp.acc("lane-s5-")
    row("D-5 / S5 (a replaced provider's FATAL applied after the swap)",
        (f"{trs(s5)}: x's FATAL, its handler held at `ApplySignal(EventError(true))` across a whole swap to y, then "
         f"released (`BridgeApply.fatal`); {inp.quote(s5[0])}. Model: {model_says(inp, s5, 'NoStaleFatal')}")
        if s5 else "", "" if s5 else "no accepted S5 run")

    # D-6 / S6
    s6 = inp.acc("lane-s6-")
    row("D-6 / S6 (the reconcile applies a stale read)",
        (f"{trs(s6)}: the reconcile held at its `ApplySignal` while y's ERROR is written and applied, then released; "
         f"{inp.quote(s6[0])}. The test's evidence (instrumentation-spec 3.6): status Ready while "
         f"`getProviderState` is ERROR. Model: {model_says(inp, s6, 'StatusFollowsSlotWhenQuiet')} (Quiet-guarded: "
         "an explanation that leaves a task pending keeps it, so a run cannot force it)") if s6 else "",
        "" if s6 else "no accepted S6 run")

    # S7
    s7 = inp.runs("lane-s7-")
    s7a = inp.acc("lane-s7-")
    rejected = [r for r in s7 if r not in s7a]
    orphan = [r for r in s7a if "EmitterRun.orphanWrite" in inp.tags(r)]
    lost_end = [r for r in s7a if inp.finding(r, "NoLostWrite")]
    rejected_text = (". Rejected: " + ", ".join(f"{tr(r)} ({inp.detail(r)})" for r in rejected)) if rejected else ""
    row("S7 (Q2: rollback through bindReclaiming; a lane event across it)",
        (f"{plural(len(s7), 'run')}, {len(s7a)} accepted ({trs(s7a)}): y's `initialize()` throws, x's STALE is "
         "emitted at the `SwapRollback` hold, and the rollback rebinds x through the reclaim (`LibBind.attached`, "
         f"`LibReclaim`); {inp.quote(s7a[0])}. In {len(orphan)} of them the explanation writes x's STALE to a state "
         "manager no slot holds (`EmitterRun.orphanWrite`); "
         + (f"{len(lost_end)} are consistent with `NoLostWrite`'s violation and none forces it" if lost_end
            else "none is consistent with `NoLostWrite`'s violation")
         + ": the write the re-init supersedes, an observation rather than a finding (spec/brief-coverage.md). "
           "x's re-init settles the slot READY each time" + rejected_text)
        if s7a else "", "" if s7a else "no accepted S7 run" + rejected_text)

    # D-7
    skip = [r for r in inp.accepted if "SdkInitCheck.skip" in inp.tags(r)]
    binds = [r for r in inp.accepted if any(x["action"] in ("SdkBind", "RollbackBind") for x in inp.labels(r))]
    entered_each = all(sum(x["action"] == "InitEntering" for x in inp.labels(r))
                       >= sum(x["action"] in ("SdkBind", "RollbackBind") for x in inp.labels(r)) for r in binds)
    if skip:
        row("D-7 (the SDK skips `initialize()`; the settle waits for an attempt that never enters)",
            f"{trs(skip)}: `SdkInitCheck.skip` in the explanation; {inp.quote(skip[0])}")
    else:
        row("D-7 (the SDK skips `initialize()`; the settle waits for an attempt that never enters)", "",
            f"Driven, not hit: S7's {plural(len(s7), 'run')} and every other bind "
            f"({plural(len(binds), 'accepted trace')} with a bind"
            + ("; each has an `InitEntering` per bind" if entered_each else "")
            + ") found the new state manager NOT_READY (no explanation takes `SdkInitCheck.skip`). The window opens "
              "when the bind releases the API write lock, with the init task already submitted, and closes at that "
              "task's first instruction, the NOT_READY check (ProviderRepository.java:257). The emission that must "
              "land in it is captured by the lane thread after the bind and written by the owner's emitter task, "
              "under the API read lock. No test code runs on any of those threads inside the window, so it cannot be "
              "held open. An emission parked earlier, inside the SDK's write, holds the read lock and keeps the bind "
              "from running. Only repetition can hit it")

    # D-8 / S8
    s8h = inp.acc("lane-s8-held")
    s8 = inp.acc("lane-s8-old-cycle")
    silent = [r for r in s8 if not error_reached_api(inp.labels(r))]
    s8_end = [r for r in s8 if inp.finding(r, "NoOldCycleWrite")]
    unheld = (f"The unheld repetition ({plural(len(s8), 'run')}): x's ERROR reached no API handler in "
              f"{len(silent)} of them (no `SlotSeen(ERROR)`, no `DeliverEvent` of it). In the model the SDK detaches a "
              "from the API as it queues x's shutdown (base.tla `ShutDownOld`), so the ERROR can only reach a's old "
              "state manager, which no slot holds"
              + (f". {len(s8_end)} are still consistent with `NoOldCycleWrite`'s violation in the model, only because "
                 "`SlotSeen` is a check at its position and Trace.tla does not require one per emission that reaches "
                 "the API (validation gaps below)" if s8_end else ""))
    row("D-8 / S8 (an old cycle's delegate event on the new cycle)",
        (f"{trs(s8h)}: x's ERROR, emitted inside its `shutdown()` (FaultyProvider `Fault.Emit`), held in a's callback "
         "after its identity check (`HeldDetails`) until x is installed again, then released; "
         f"{inp.quote(s8h[0])}. Model: {model_says(inp, s8h, 'NoOldCycleWrite')}. {unheld}") if s8h else "",
        "" if s8h else f"no accepted held run. {unheld}")

    # S9 / Q3
    s9 = inp.acc("lane-s3-") + inp.acc("lane-s4-")
    row("S9 (Q3: the lane and the API lock, through MP over an extras wrapper)",
        (f"{trs(s9[:3])}{', ...' if len(s9) > 3 else ''}: MP over CachingProvider over x, with a swap, the SDK's "
         "queued shutdown (the cache's lane closed on the SDK's task thread) and a swap back; MP over "
         "CircuitBreakerProvider with re-emitted STALE and READY. Every scenario of both suites completed within its "
         "bound (harness/test-output.log), and `NoLaneWaitUnderWriteLock` and `LaneFifo` (Trace.cfg's "
         "`TraceInvariants`) hold on every state of every accepted trace's search") if s9 else "",
        "" if s9 else "no accepted S3 or S4 run")

    # Init window (must-cover: a provider that emits from inside initialize(), or from its own threads meanwhile)
    hang = inp.acc("lane-init-stale-hang")
    inside = inp.acc("lane-init-stale-inside")
    held_ret = inp.acc("lane-init-returned-held")
    init_all = inp.runs("lane-init-")
    init_acc = hang + inside + held_ret
    on_stale = [r for r in hang + inside if "LibSettleOk.stale" in inp.tags(r)]
    init_found = [inv for inv in ("StatusFollowsSlotWhenQuiet", "NoDropWhileBound", "NoStaleFatal", "InitNotSkipped",
                                  "NoLostWrite", "NoOldCycleWrite") if any(inp.finding(r, inv) for r in init_acc)]
    parts = []
    if hang:
        parts.append(f"(1) y's `initialize()` hangs (FaultyProvider `Fault.HangUntilReleased`) and y emits STALE from "
                     f"its own thread ({trs(hang)}); {inp.quote(hang[0])}.")
    if inside:
        parts.append(f"(2) y emits the STALE from inside its `initialize()`, then hangs (`Fault.Emit`; `ProviderEmit` "
                     f"recorded at `InitEntered` on the SDK's init task) ({trs(inside)}); {inp.quote(inside[0])}.")
    if held_ret:
        parts.append(f"(3) the SDK's init task held at `InitReturned`, after the attempt's outcome and before FPSM "
                     f"writes READY, and y's STALE ({trs(held_ret)}): the settle reads STALE from the slot, then the "
                     f"SDK's READY overwrites it and the bridge applies Ready; {inp.quote(held_ret[0])}.")
    row("Init window (must-cover: a provider that emits inside `initialize()` or from its own threads during it)",
        (" ".join(parts) + f" In (1) and (2) the swap settles Stale on the attempt's `stale` while `initialize()` "
         f"still hangs ({'`LibSettleOk.stale` in ' + trs(on_stale) if on_stale else 'no explanation takes `LibSettleOk.stale`'}); "
         "in all three the late READY then recovers the status. Before Round 2, base.tla rejected all three "
         "(spec/changelog.md)"
         + (f"; findings: {', '.join(init_found)}" if init_found else "; no explanation breaks a finding invariant"))
        if init_acc else "",
        "" if init_acc else ("no accepted init-window run" + (f" ({trs(init_all)} recorded)" if init_all else "")))

    # Q4: the environment
    sdk_actions = ["SdkInitCheck", "SdkInitReturnOk", "SdkInitReturnFail", "SdkInitPublish", "SdkShutRun", "LaneEmit",
                   "EmitterRun"]
    forced_sdk = [a for a in sdk_actions if (inp.forced.get(a) or {}).get("forced_by") in inp.accepted]
    not_accepted = len([r for r in inp.results if r not in inp.accepted])
    row("Q4 (the environment against SDK 1.23.0)",
        f"All {len(inp.results)} runs use SDK 1.23.0 (the build's `openFeatureSdkVersion`); {len(inp.accepted)} are "
        f"accepted. The SDK-side steps {', '.join(f'`{a}`' for a in forced_sdk)} are each forced by an accepted "
        "trace. The environment gap earlier recordings hit, the SDK writing READY after `InitReturned` where the "
        "model wrote it at `InitOutcome`, is in the model since Round 2 (`SdkInitPublish`), and "
        f"{trs(held_ret) if held_ret else 'the init-returned-held run'} holds the SDK between the two. Not accepted "
        "in this recording: " + (plural(not_accepted, 'run') if not_accepted else "none"))
    return rows


# --- report ------------------------------------------------------------------------------------------------------

def main():
    inp = Inputs()
    rows, covered, how_of = action_rows(inp)
    d = len(ORDER)
    pct = 100.0 * len(covered) / d
    first_line = f"Real coverage: {len(covered)}/{d} ({pct:.1f}%)" + (" - below the 90% target" if pct < 90 else "")
    labelled = [a for a in covered if how_of[a] == "labelled"]
    silent = [a for a in ORDER if how_of.get(a) == "silent"]
    verdicts = {}
    for res in inp.results.values():
        verdicts[res["verdict"]] = verdicts.get(res["verdict"], 0) + 1
    rejected = sorted(r for r in inp.results if r not in inp.accepted)

    out = [first_line, ""]
    out.append(
        f"Traces: {len(inp.results)} runs recorded into `traces/raw/`, converted to `traces/<run>.ndjson` "
        "(`harness/convert.py`) and checked against `spec/Trace.tla` with `spec/Trace.cfg` "
        f"(`harness/validate_traces.py`): {', '.join(f'{k.lower()} {v}' for k, v in sorted(verdicts.items()))}"
        + ("; rejected: " + ", ".join(f"{tr(r)} ({inp.detail(r)})" for r in rejected) if rejected else "")
        + ". From the repository root, `bash formal/specular/lane/harness/run.sh` re-records and recounts everything "
          "into `formal/specular/lane/out/`; `run.sh check` recounts the recorded runs (`harness/coverage.py` writes "
          "this file).")
    out.append("")
    forced_silent = len(silent)
    out.append(
        "Counting rule (harness-generation references/trace-coverage.md, \"What Counts\"). An action is covered when an "
        "accepted trace forces it through its own label: a record the code (or, for a provider's emission or an "
        "evaluation's outcome, the real call) makes at the step, consumed by the step with the fields it carries "
        "compared (ValidatePostState). Forced means no behaviour that avoids the action consumes every label "
        "(`harness/coverage/TraceCovWithout.tla`; `harness/validation/forced.json` names the trace). "
        f"{len(labelled)} actions are covered that way. A silent step has no record of its own: Trace.tla infers it "
        "from the labels around it, and an inferred event covers nothing, however tightly those labels pin it. "
        f"{forced_silent} silent actions are forced by an accepted trace ("
        + ", ".join(f"`{a}`" for a in silent)
        + "): each ran in that run, since the records the code did write cannot be explained without it, but none is "
          "counted; their rows say what a record of their own would need. They are the lane's internal steps, the "
          "SDK's emitter task and its steps after `initialize()` returned, endCycle's steps after the target, and the "
          "library steps between its records. Giving them records needs probe points in main code or in the SDK, and "
          "the run's constraints forbid new main-code instrumentation. instrumentation-spec 2.6 counted the bracketed "
          f"silent steps; counted that way the runs reach {len(labelled) + forced_silent}/{d} "
          f"({100.0 * (len(labelled) + forced_silent) / d:.1f}%). No action is `event only`.")
    out.append("")
    out.append(
        "Re-recording can change the racy runs (S2's straggler, S4, S7, S8's repetition), and the sections below are "
        "computed from this recording; a rejected trace counts for nothing here. The init-window runs "
        "(`lane-init-*`) were recorded on their own (`harness/test-output-init.log`) and need no luck: each holds the "
        "provider's `initialize()` or the SDK's init task.")
    out += ["", "## Actions", "",
            "| Action | Status | Driven and observed by | Reason if not covered |",
            "|--------|--------|------------------------|-----------------------|"]
    out += rows
    out += ["", "### Branches the explanations take", "",
            "TraceCov.tla also tags the branches the findings turn on. An explanation is the shortest behaviour TLC "
            "finds, so a branch shows up only when a label needs it; a branch that does not show up may still have "
            "run.", "",
            "| Branch | Meaning | Explanations that take it |", "|--------|---------|---------------------------|"]
    out += branch_rows(inp)

    out += ["", "## Unobservable Fields", "", "| Field | Why it has no code counterpart |",
            "|-------|--------------------------------|"]
    out += [f"| `{f}` | {why} |" for f, why in UNOBSERVABLE]
    out += ["", "Observable, but compared only through the labels that read them. These are the remaining "
                "validation gaps, not coverage claims:", ""]
    out += [f"- `{f}`: {why}." for f, why in OBSERVED_NOT_COMPARED]

    out += ["", "## Bug-Relevant Paths", "",
            "Each row gives the accepted trace that reaches the trigger path, what the run printed there (its line in "
            "`harness/test-output.log`), and what the model says over all explanations of that trace (`End_<Inv>` / "
            "`Keep_<Inv>` in `harness/coverage/TraceCov.tla`). *Every explanation breaks* means the trace forces the "
            "finding; *consistent* means some explanation ends breaking it.", "",
            "| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |",
            "|------------------------|-------------------------------------|----------------|"]
    for name, text, reason in bug_rows(inp):
        out.append(f"| {name} | {text.replace('|', '/')} | {reason.replace('|', '/')} |")
    out += ["", "Validation gaps the model's verdicts inherit:", "",
            "- `SlotSeen` is a check on the slot's state at its position, not one record per emission. The harness "
            "does leave one `SlotSeen` for each emission that reaches the API (instrumentation-spec 3.1), but "
            "Trace.tla does not require it. An explanation can therefore deliver an emission to the API without its "
            "`SlotSeen`, and an End verdict of *consistent* can rest on such an explanation (S7's `NoLostWrite`, "
            "S8's unheld runs).",
            "- The bridge's identity check sits between `DeliverEvent` and the handler's `ApplySignal`, and the model "
            "makes it at `DeliverEvent` (instrumentation-spec 3.7). A rename inside that gap (S2's switch) leaves the "
            "model's handler admitted and pending, never applied. That does not reject, but it is not what the code "
            "did."]

    (WORK / "trace-coverage.md").write_text("\n".join(out) + "\n")
    (WORK / "coverage.json").write_text(json.dumps(
        {"covered": covered, "denominator": d, "labelled": labelled, "silent_forced_not_counted": silent,
         "verdicts": verdicts,
         "forced_by": {a: (inp.forced.get(a) or {}).get("forced_by") for a in ORDER}}, indent=1) + "\n")
    print(first_line)
    return 0


if __name__ == "__main__":
    sys.exit(main())
