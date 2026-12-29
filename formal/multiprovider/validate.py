"""Check that every recorded run of a multi-provider chain is a behaviour of the model, and what of it they cover.

Usage: python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> <trace dir or files...> [--coverage]
       python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> --selftest traces

Each trace (ndjson of probe points) is turned into records (trace_labels.py), then TLC searches MultiProviderTrace.tla
for a behaviour of MultiProvider that takes those steps in that order and ends as the run observed. The verdicts, the
summary and the exit status are formal/tracecheck.py's; a run the model does not cover is skipped with its reason.
`--selftest` checks the checker: every trace under `traces/accept` must be accepted and every one under `traces/reject`
rejected. `--coverage` also counts the model actions the accepted runs take, and fails when one is taken by none.
"""
import os
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))

import tracecheck  # noqa: E402
from trace_labels import labels, read  # noqa: E402

MODULES = ("MultiProvider.tla", "MultiProviderTrace.tla")

ACTIONS = ("Begin", "AttachSkip", "AttachAim", "AttachTake", "AttachRecord", "MemberStart", "MemberUp", "MemberNoted",
           "MemberFails", "StartFails", "InitFails", "InitInterrupted", "InitDone", "ShutCall", "ShutAgain",
           "ShutReturn", "MemberShutEnter", "MemberShutReturn", "LanesSkip", "LanesTake", "LanesClosed", "Report",
           "Callback", "LaneCheck", "Deliver")

# {action: why no recorded run can take it}
UNREACHABLE = {}

# {action: why a run's taking it is not counted}. A close of the lanes is recorded once, when it has ended, so a run
# that waited for an emission also fits a close that came after the emission: which of the two TLC finds is its choice.
AMBIGUOUS = "no record tells a close that waited from one that found its lanes drained"
UNCOUNTED = {"LanesTake": AMBIGUOUS, "LanesClosed": AMBIGUOUS}


def config(run, trace):
    return f"""CONSTANTS
    N = {run["members"]}
    MaxInits = {run["inits"]}
    MaxShuts = {run["shuts"]}
    MaxEvents = {run["events"]}
    Kinds = {{"READY", "STALE", "ERROR", "CONFIG"}}
    MaxFails = {run["fails"]}
    MaxInterrupts = {run["interrupts"]}
    OwnerWaits = FALSE
    Reentrant = FALSE
    Hangs = {{}}
    TraceFile = "{trace}"
INIT TInit
NEXT TraceStep
INVARIANT TraceNotDone
"""


def check(tla_jar, cm_jar, records):
    """(verdict, why, TLC's output) for one run's records."""
    return tracecheck.tlc(tla_jar, cm_jar, here, MODULES, "MultiProviderTrace",
                          lambda trace: config(records[0]["run"], trace), records)


def taken(output):
    """The model actions the behaviour TLC printed takes."""
    return {s["did"].strip('"') for s in tracecheck.states(output)} - {"none"}


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    args = sys.argv[3:]

    def label(path):
        return labels(read(path))

    def checked(records):
        return check(tla_jar, cm_jar, records)

    if args[0] == "--selftest":
        sys.exit(tracecheck.selftest(args[1], label, checked))
    with_coverage = "--coverage" in args
    results = tracecheck.run(tracecheck.collect([a for a in args if a != "--coverage"]), label, checked)
    status = tracecheck.report(results)
    if with_coverage:
        runs = [taken(out) for _, _, verdict, _, out in results if verdict == tracecheck.ACCEPTED]
        missed, lines = tracecheck.action_coverage(runs, ACTIONS, UNREACHABLE, UNCOUNTED)
        print("\n".join(lines))
        status |= missed
    sys.exit(status)


if __name__ == "__main__":
    main()
