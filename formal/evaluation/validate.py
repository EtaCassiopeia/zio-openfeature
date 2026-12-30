"""Check that every recorded run of an instance's evaluations is a behaviour of the evaluation models, and which of
their actions the runs take.

Usage: python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> <trace dir or files...> [--coverage]
       python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> --selftest traces

Each trace (ndjson) is turned into labels (trace_labels.py), then TLC searches EvaluationTrace.tla for a behaviour of
Evaluation that takes them, and TimedCallTrace.tla for one of TimedCall when the run made timed calls; a run is accepted
when both are. The verdicts, the summary and the exit status are formal/tracecheck.py's; a run the models do not cover
is skipped with its reason. `--selftest` checks the checker: every trace under `traces/accept` must be accepted and
every one under `traces/reject` rejected. `--coverage` fails when an action of either model is taken by no accepted run.
"""
import os
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))

import tracecheck  # noqa: E402
from trace_labels import labels, read  # noqa: E402

EVALUATION_ACTIONS = ("OpenTx", "OpenCtx", "Close", "Fork", "Join", "EndFiber", "Start", "Select", "Before", "Lookup",
                      "Claim", "Call", "Record", "After", "ErrorDies", "Finally", "Done", "Interrupt", "ChangeFlag",
                      "MoveHook", "SetLevel", "FlipType", "TearDownHooks", "TearDownLevels")
TIMED_ACTIONS = ("Begin", "StartCall", "Enter", "Cut", "NeverRuns", "Release", "Return", "End", "Decrement", "Answer",
                 "Timeout", "Interrupt", "Abandon", "Increment")
# No test can force these: nothing holds a call fiber where they happen.
UNCOUNTED = {
    "NeverRuns": "a call fiber interrupted before its first instruction",
    "Cut": "an interrupt between TimedCall.start() and the uninterruptible region, where there is no point",
}


def tla_set(names):
    return "{" + ", ".join(f'"{n}"' for n in names) + "}"


def evaluation_cfg(actions, trace):
    fibers = sorted({a["f"] for a in actions if a["f"]} | {a["child"] for a in actions if "child" in a})
    fibers.append("spare")   # never named by a line, so a fork must be of the fiber its line names
    forked = {a["child"] for a in actions if a["action"] == "Fork"} | {"spare"}
    opened = [a for a in actions if a["action"] == "OpenTx" and not a["reuse"]]
    ov = [f"o{n}" for n in range(1, sum(a["ov"] for a in opened) + 1)]
    plain = [f"t{n}" for n in range(1, len(opened) - len(ov) + 1)]

    def count(*names):
        return sum(1 for a in actions if a["action"] in names)

    flags = sum(1 for a in actions if a["action"] == "SetBegin" and a["target"] == "flag")
    ops = sum(1 for a in actions if a["action"] == "SetBegin" and a["target"] != "flag")
    died = sum(a.get("died", 0) for a in actions) + count("ErrorDies")
    return f"""CONSTANTS
    Fibers = {tla_set(fibers)}
    Roots = {tla_set(sorted({a["f"] for a in actions if a["f"]} - forked) or ["P"])}
    Txs = {tla_set(plain + ov or ["t1"])}
    OvTxs = {tla_set(ov)}
    Kinds = {{"S", "B"}}
    NHooks = 2
    Outcomes = {{"ok", "coded", "noAnswer", "undecodable", "died"}}
    MaxReads = {count("EvalStart")}
    MaxFlag = {flags}
    MaxDefects = {died}
    MaxIntr = {count("Interrupt")}
    MaxCtx = {count("OpenCtx")}
    MaxOps = {ops}
    TraceFile = "{trace}"
INIT TInit
NEXT TraceStep
INVARIANT TraceNotDone
"""


def timed_cfg(actions, trace):
    a = actions[0]
    return f"""CONSTANTS
    Calls = {tla_set(a["calls"])}
    Uninterruptible = {tla_set(a["unint"])}
    Cap = {a["cap"]}
    TraceFile = "{trace}"
INIT TInit
NEXT TraceStep
INVARIANT TraceNotDone
"""


MODULES = (
    ("evaluation", ("Evaluation.tla", "EvaluationTrace.tla"), "EvaluationTrace", evaluation_cfg),
    ("timed", ("TimedCall.tla", "TimedCallTrace.tla"), "TimedCallTrace", timed_cfg),
)


def check(tla_jar, cm_jar, actions):
    """(verdict, why, {module: TLC's output}) for one run's labels."""
    outputs = {}
    for module, files, spec, cfg in MODULES:
        mine = [a for a in actions if a["module"] == module]
        if not mine:
            continue
        verdict, why, out = tracecheck.tlc(tla_jar, cm_jar, here, files, spec,
                                           lambda trace: cfg(mine, trace), mine)
        outputs[module] = out
        if verdict != tracecheck.ACCEPTED:
            return verdict, f"{spec}: {why}", outputs
    return tracecheck.ACCEPTED, "", outputs


def taken(output):
    """The model actions of the behaviour TLC printed for an accepted run."""
    return {state["act"].strip('"') for state in tracecheck.states(output)} - {"-"}


def coverage(results):
    """Print how many accepted runs take each action; non-zero when one is taken by none."""
    status = 0
    for module, names in (("evaluation", EVALUATION_ACTIONS), ("timed", TIMED_ACTIONS)):
        runs = [taken(outputs[module]) for _, _, verdict, _, outputs in results
                if verdict == tracecheck.ACCEPTED and module in outputs]
        code, lines = tracecheck.action_coverage(runs, names, {},
                                                 {n: why for n, why in UNCOUNTED.items() if n in names})
        print(f"{module}:")
        print("\n".join(lines))
        status |= code
    return status


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    args = sys.argv[3:]

    def label(path):
        return labels(read(path))

    def checked(actions):
        return check(tla_jar, cm_jar, actions)

    if args[0] == "--selftest":
        sys.exit(tracecheck.selftest(args[1], label, checked))
    with_coverage = "--coverage" in args
    results = tracecheck.run(tracecheck.collect([a for a in args if a != "--coverage"]), label, checked)
    status = tracecheck.report(results)
    if with_coverage:
        status |= coverage(results)
    sys.exit(status)


if __name__ == "__main__":
    main()
