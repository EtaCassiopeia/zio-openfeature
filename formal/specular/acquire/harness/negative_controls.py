"""Negative controls: the observations a recorded run carries are really compared.

Usage: python3 harness/negative_controls.py <tla2tools.jar> <CommunityModules-deps.jar> [<traces dir>]

For one accepted run of each listed scenario, change one observation the run made (a step's `stack`, `retired` or
`owned`, an End count or flag, or the order of two steps) and check that Trace.tla rejects the changed labels, while it
accepts the run as recorded. A change that is still accepted would mean the field is not compared. Exit 1 if any
control does not hold or a listed scenario has no run.
"""
import copy
import glob
import os
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, ".."))
SPEC = os.path.join(OUT, "spec")
FORMAL = os.path.normpath(os.path.join(OUT, "..", ".."))  # the repository's formal/
sys.path.insert(0, FORMAL)
sys.path.insert(0, os.path.join(FORMAL, "acquire"))
sys.path.insert(0, SPEC)

import tracecheck  # noqa: E402
import trace_selftest  # noqa: E402
from trace_labels_ext import labels, read  # noqa: E402


def step(acts, action):
    return next(a for a in acts if a["action"] == action)


def set_field(action, field, value):
    def change(acts):
        step(acts, action)[field] = value
    return change


def set_end(field, value, index=None):
    def change(acts):
        if index is None:
            acts[-1][field] = value
        else:
            acts[-1][field][index] = value
    return change


def swap(first, then):
    def change(acts):
        i = next(k for k, a in enumerate(acts) if a["action"] == first)
        j = next(k for k, a in enumerate(acts) if a["action"] == then)
        acts[i], acts[j] = acts[j], acts[i]
    return change


# (scenario, what is changed, change)
CONTROLS = [
    ("live-release-fresh-fallback", "End.fbShutAfterClose 1 -> 0", set_end("fbShutAfterClose", 0)),
    ("live-release-fresh-fallback", "End.fbShuts 1 -> 2", set_end("fbShuts", 2)),
    ("live-release-fresh-fallback", "FixRelease2.stack 1 -> 0", set_field("FixRelease2", "stack", 0)),
    ("switch-after-release-began", "End.fbClosed 1 -> 0", set_end("fbClosed", 0)),
    ("release-during-stack-init", "FixRelease3.owned stack -> none", set_field("FixRelease3", "owned", "none")),
    ("compose-throws-fresh-fallback", "End.fbShutAfterClose 0 -> 1", set_end("fbShutAfterClose", 1)),
    ("timeout-during-rejection-release", "End.abShuts[1] 1 -> 0", set_end("abShuts", 0, 0)),
    ("retry-during-rejection-release", "RejectReleasedLate before TimeoutDuringRelease",
     swap("TimeoutDuringRelease", "RejectReleasedLate")),
    ("release-during-rejection-release", "End.abShuts[1] 1 -> 2", set_end("abShuts", 2, 0)),
    ("user-swap-after-live-shared", "End.shutAfterClose 1 -> 0", set_end("shutAfterClose", 0)),
    ("user-swap-after-live-shared", "SdkShutDownRuns.stack 1 -> 0", set_field("SdkShutDownRuns", "stack", 0)),
    ("api-wait-elapses", "End.shutAfterClose 1 -> 0", set_end("shutAfterClose", 0)),
    ("user-shutdown-after-live", "UserShutdown.stack 1 -> 0", set_field("UserShutdown", "stack", 0)),
    ("user-shutdown-before-switch", "UserShutdown.stack 0 -> 1", set_field("UserShutdown", "stack", 1)),
    ("owner-teardown-before-switch", "OwnerTearsDown.retired 1 -> 0", set_field("OwnerTearsDown", "retired", 0)),
    ("owner-teardown-of-live-sibling", "OwnerTearsDown.stack 1 -> 0", set_field("OwnerTearsDown", "stack", 0)),
    ("owner-teardown-after-release", "End.fbShutAfterClose 1 -> 0", set_end("fbShutAfterClose", 0)),
    ("two-acquisition-layers", "End.stack 0 -> 1", set_end("stack", 1)),
]


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    traces = sys.argv[3] if len(sys.argv) > 3 else os.path.join(OUT, "out", "traces")

    def checked(actions):
        return tracecheck.tlc(tla_jar, cm_jar, trace_selftest.modules, ("Acquire.tla", "base.tla", "Trace.tla"), "Trace",
                              trace_selftest.cfg_for(actions), actions)[:2]

    failures = 0
    for scenario, what, change in CONTROLS:
        runs = sorted(glob.glob(os.path.join(traces, f"{scenario}-*.ndjson")))
        if not runs:
            print(f"MISSING  {scenario}: no run in {traces}")
            failures += 1
            continue
        acts = labels(read(runs[0]))
        as_recorded, _ = checked(acts)
        changed = copy.deepcopy(acts)
        change(changed)
        verdict, _ = checked(changed)
        ok = as_recorded == tracecheck.ACCEPTED and verdict == tracecheck.REJECTED
        failures += 0 if ok else 1
        print(f"{'ok' if ok else 'FAILED':8} {os.path.basename(runs[0])}: as recorded {as_recorded}; "
              f"{what}: {verdict}")
    print(f"{len(CONTROLS) - failures}/{len(CONTROLS)} controls hold")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
