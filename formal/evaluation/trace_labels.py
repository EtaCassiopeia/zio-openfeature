"""Turn a recorded run of one instance's evaluations into the steps of Evaluation.tla and TimedCall.tla.

Input: ndjson lines {"seq": n, "point": "<name>", "fiber": "<name>", ...}, all field values strings, possibly out of
order (several threads record). A point is an `EvaluationProbe` point, a hook's stage call, or a line the test wrote
(EvaluationRecording). Output: a list of labels {"module": "evaluation" | "timed", "action": ..., ...}, or a string,
the reason the models do not cover the run. A run without its End line raises ValueError: the recording is broken.
The mapping is formal/evaluation/trace-map.md.
"""
import json
import re
import sys

HOOKS = {"h1": 1, "h2": 2}
STAGES = {"HookBefore": "Before", "HookAfter": "After", "HookError": "Errors", "HookFinally": "Finally"}
# The values the specs' providers serve; "v<n>" is the n-th value of the flag, "ov" the override.
VALUES = {"dflt": 0, "served": 1, "ov": 9}
PROBE = ("ContextMerged", "BeforeHooks", "TransactionLookup", "StatusGate", "GateRechecked", "AfterHooks",
         "ErrorHooks", "FinallyAfter")
# A caller interrupted here is in the error or finallyAfter stage, which the models do not interrupt.
UNINTERRUPTED = ("ErrorHooks", "HookError", "FinallyAfter", "HookFinally")


def number(label):
    if label in VALUES:
        return VALUES[label]
    m = re.fullmatch(r"v(\d+)", label)
    if not m:
        raise ValueError(f"unknown value label {label!r}")
    return int(m.group(1))


class NotCovered(Exception):
    pass


class Evaluation:
    """The labels of Evaluation.tla."""

    def __init__(self):
        self.out = []
        self.stage = {}                     # fiber -> the hook lines of the stage it is in
        self.last = {}                      # fiber -> the last point of the evaluation it is in
        self.depth = {}                     # fiber -> how many blocks it is inside
        self.levels = {"global": 0, "client": 0}
        self.parity = {"g0": 0, "c0": 0}    # context name -> the parity of the write that set it
        self.tiers = {"hook1": 1, "hook2": 1}
        self.contexts = {}
        self.open = set()                   # targets a SetBegin was written for

    def emit(self, action, f="", **fields):
        self.out.append(dict(fields, module="evaluation", action=action, f=f))

    def flush(self, f):
        lines = self.stage.pop(f, None)
        if not lines:
            return
        point = lines[0]["point"]
        hooks = [HOOKS[r["hook"]] for r in lines]
        died = sum(r["dies"] == "true" for r in lines)
        first = lines[0]
        if point == "HookBefore":
            self.emit("Before", f, hooks=hooks, died=died, g=self.parity.get(first["g"], 1), c=self.parity.get(first["c"], 1),
                      s=self.contexts.get(first["s"], 0))
        elif point == "HookAfter":
            self.emit("After", f, hooks=hooks, died=died, val=number(first["value"]))
        elif point == "HookError":
            self.emit("Errors", f, hooks=hooks, code=first["code"])
            for _ in range(died):
                self.emit("ErrorDies", f)
        else:
            if died > 1:
                raise NotCovered("two hooks die in one finallyAfter stage")
            present = first["present"] == "true"
            self.emit("Finally", f, hooks=hooks, died=died, present=int(present),
                      code=first.get("code", ""), val=number(first["value"]) if present else -1)

    def setting(self, r, begin):
        """A change other code makes: SetBegin before the call, SetEnd after it. Nothing for a call changing nothing."""
        target = r["target"]
        if begin:
            changes = True
            if target in self.tiers:
                on = int(r["on"] == "true")
                if on and self.tiers[target]:
                    raise NotCovered("a second hook in one tier")
                changes = self.tiers[target] != on
                self.tiers[target] = on
            elif target in self.levels:
                self.levels[target] += 1
                self.parity[r["value"]] = self.levels[target] % 2
            elif target == "teardown":
                self.tiers = {"hook1": 0, "hook2": 0}
                self.levels = {"global": 0, "client": 0}
            if changes:
                self.open.add(target)
                self.emit("SetBegin", target=target)
        elif target in self.open:
            self.open.discard(target)
            self.emit("SetEnd", target=target)

    def line(self, r):
        point, f = r["point"], r.get("fiber", "")
        if point in STAGES:
            if self.stage.get(f) and self.stage[f][0]["point"] != point:
                self.flush(f)
            self.stage.setdefault(f, []).append(r)
            self.last[f] = point
            return
        if f in self.stage and point in PROBE + ("EvalEnd",):
            self.flush(f)
        if point in PROBE:
            self.emit(point, f)
            self.last[f] = point
        elif point == "EvalStart":
            self.emit("EvalStart", f, kind=r["kind"])
            self.last[f] = point
        elif point == "EvalEnd":
            self.flush(f)
            value = r.get("value", "")
            self.emit("EvalEnd", f, exit=r["exit"], code=r.get("code", ""), val=number(value) if value else -1,
                      cached={"true": 1, "false": 0}.get(r.get("cached", ""), -1))
            self.last.pop(f, None)
        elif point == "TxBegin":
            reuse = r["reuse"] == "true"
            if reuse and self.depth.get(f, 0) > 1:
                raise NotCovered("a Reuse two blocks deep")
            self.depth[f] = self.depth.get(f, 0) + 1
            self.emit("OpenTx", f, reuse=int(reuse), ov=int(r["ov"] == "true"))
        elif point in ("TxBodyEnd", "CtxBodyEnd"):
            self.emit("Closing", f)
        elif point in ("TxEnd", "CtxEnd"):
            self.depth[f] -= 1
            self.emit("Closed", f, seen=int(point == "TxEnd"), **self.entry(r, point == "TxEnd"))
        elif point == "TxRejected":
            self.emit("Rejected", f)
        elif point == "CtxBegin":
            self.contexts[r["ctx"]] = len(self.contexts) + 1
            self.depth[f] = self.depth.get(f, 0) + 1
            self.emit("OpenCtx", f)
        elif point in ("Fork", "Join"):
            self.emit(point, f, child=r["child"])
        elif point == "FiberEnd":
            self.emit("EndFiber", f)
        elif point == "Observe":
            self.emit("Observe", f, intx=int(r["intx"] == "true"), **self.entry(r, True))
        elif point in ("SetBegin", "SetEnd"):
            self.setting(r, point == "SetBegin")
        elif point == "Interrupt":
            target = r["target"]
            if self.stage.get(target):
                self.flush(target)
            if self.last.get(target) in UNINTERRUPTED:
                raise NotCovered("an interrupt during the error stage or finallyAfter")
            self.emit("Interrupt", target=target)
        elif point == "End":
            for g in list(self.stage):
                self.flush(g)
            self.emit("End")

    @staticmethod
    def entry(r, seen):
        present = seen and r.get("present") == "true"
        coded = present and r.get("coded") == "true"
        return {"present": int(present), "coded": int(coded),
                "val": number(r["value"]) if present and not coded else -1}


def timed_labels(records):
    """The labels of TimedCall.tla: the calls of the timed evaluations that reached the readiness gate."""
    timed = {r["call"]: r.get("unint") == "true" for r in records if r["point"] == "EvalStart" and r["timed"] == "true"}
    gated = []
    reached = set()                         # the gated calls that got as far as TimedCall: a refused read does not
    out = []
    current, due = {}, set()

    def emit(action, c="", **fields):
        out.append(dict(fields, module="timed", action=action, c=c))

    for r in records:
        point, f, c = r["point"], r.get("fiber", ""), r.get("call", "")
        if point == "EvalStart":
            current[f] = c
            if f in due:
                due.discard(f)
                if c in timed:
                    emit("TimerDue", c)
        elif point == "EvalEnd":
            if c in reached:
                emit("CallEnd", c, exit=r["exit"], why=r.get("why", ""))
            current.pop(f, None)
        elif point == "Interrupt":
            if current.get(r["target"]) in gated:
                emit("Interrupt", current[r["target"]])
        elif point == "TimerDue":
            target = r["target"]
            if current.get(target) in timed:
                emit("TimerDue", current[target])
            else:
                due.add(target)
        elif point == "Abandoned":
            emit("Abandoned", n=int(r["n"]))
        elif point == "End":
            emit("End", n=int(r["n"]))
        elif c in timed:
            if point == "StatusGate":
                gated.append(c)
                emit("Gate", c)
            elif point in ("CallStarting", "CallForked", "CallReturned", "ProviderEnter", "ProviderReturn", "Release"):
                if c in gated:
                    if point in ("CallStarting", "CallReturned"):
                        reached.add(c)
                    emit(point, c)
    calls = {"calls": gated, "unint": [c for c in gated if timed[c]]}
    cap = next((int(r["cap"]) for r in records if r["point"] == "Setup"), 100)
    return [dict(x, cap=cap, **calls) for x in out] if gated else []


def labels(records):
    records = sorted(records, key=lambda r: r["seq"])
    ends = [r for r in records if r["point"] == "End"]
    if len(ends) != 1:
        raise ValueError(f"the run has {len(ends)} End markers")
    # A step recorded after the test's last reading happened before it, since each line follows its effect.
    records = [r for r in records if r["point"] != "End"] + ends
    model = Evaluation()
    try:
        for r in records:
            model.line(r)
    except NotCovered as e:
        return str(e)
    return model.out + timed_labels(records)


def read(path):
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


if __name__ == "__main__":
    print(json.dumps(labels(read(sys.argv[1])), indent=1))
