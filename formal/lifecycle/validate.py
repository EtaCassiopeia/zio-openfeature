"""Check that every recorded run is a behaviour of the lifecycle model.

Usage: python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> <trace dir or files...>
       python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> --selftest traces
       python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> [--save-taken FILE] <trace dir or files...>
       python3 validate.py <tla2tools.jar> <CommunityModules-deps.jar> --actions [--with-taken FILE]... <traces...>

`--selftest` checks the checker: every trace under `traces/accept` must be accepted and every one under
`traces/reject` rejected (hand-written runs the model forbids, and a run recorded with shutdown's lock removed).

Each trace (ndjson of probe points) is turned into model action labels (trace_labels.py), then TLC searches
TraceValidation.tla for a behaviour of Lifecycle that takes those library steps in that order. Exits non-zero when a
trace is rejected, when TLC fails (a tool error: it could not run, or its output says neither way), when no trace was
checked, or when a trace cannot be read; prints a summary. A trace TLC cannot decide
within TRACE_TIMEOUT_SECS (default 300) is reported as undecided and does not fail the run.

`--actions` also checks which actions of LifecycleNext the accepted runs take (`taken`: the library steps, and the SDK
steps a run forces, which the trace module's history variable `took` names), and fails when one is taken by no run and
is in neither UNREACHABLE nor UNCREDITED, or when an UNREACHABLE entry is taken after all. `--save-taken FILE` writes this check's accepted runs' actions, and
`--with-taken FILE` counts them in, so one coverage verdict spans the suites' runs and the simulation's. The driver (the
TLC call,
the verdicts, the summary and the selftest) is formal/tracecheck.py, which the acquire model's validator shares.
"""
import json
import os
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))

import generate  # noqa: E402
import tracecheck  # noqa: E402
from tracecheck import ACCEPTED, REJECTED, TOOL, UNDECIDED, collect  # noqa: E402,F401
from trace_labels import labels, read  # noqa: E402


def check(tla_jar, cm_jar, actions):
    """ACCEPTED when TLC finds a behaviour matching `actions`, REJECTED when it shows there is none, UNDECIDED when it
    runs out of time, else TOOL."""
    swaps = sum(1 for a in actions if a["action"] == "SwapStart")
    # The deliveries the run recorded, those the swap's gate dropped included: a reconcile may read a dropped one.
    deliveries = sum(1 for a in actions if a["action"] == "Deliver") + sum(len(a["dropped"]) for a in actions)
    # Only the shutdown behaviours the run observed: each one multiplies the search by the registrations.
    behaviours = ['"ok"']
    if any(a["threw"] > 0 for a in actions):
        behaviours.append('"throws"')
    # A call that outlived its bound, or one a refusal waited on and that returned late.
    if any(a["shuts"] > a["returned"] >= 0 for a in actions) or any(
            a["action"] == "ShutdownReturnsLate" or a["refusal"] == "StillShuttingDown" for a in actions):
        behaviours.append('"hangs"')
    # A run that names its providers (q0, q1, ... by trace_labels.py) may name more of them than it swaps.
    named = {int(a[k][1:]) for a in actions for k in ("provider", "watch") if a.get(k)}
    count = max([swaps] + list(named))
    providers = ", ".join(f"q{k}" for k in range(1, count + 1)) or ""

    def cfg(trace):
        return f"""CONSTANTS
    P0 = q0
    Providers = {{{providers}}}
    MaxSwaps = {swaps}
    MaxEvents = {deliveries}
    MaxEvals = 0
    AllowDeath = FALSE
    Behaviours = {{{", ".join(behaviours)}}}
    Branches = {{{", ".join(f'"{b}"' for b in BRANCHES)}}}
    None = None
    TraceFile = "{trace}"
INIT TInit
NEXT TraceStep
VIEW TView
INVARIANT TraceNotDone
"""
    return tracecheck.tlc(tla_jar, cm_jar, here, ("Lifecycle.tla", "TraceValidation.tla"), "TraceValidation", cfg,
                          actions)


def run(tla_jar, cm_jar, paths):
    """(path, actions, verdict, why) per trace; verdict None for a run the model does not cover."""
    return [r[:4] for r in tracecheck.run(paths, lambda p: labels(read(p)), lambda a: check(tla_jar, cm_jar, a))]


# Every optional branch of the model (Lifecycle.tla BranchNames): a recorded run takes one only at its label.
BRANCHES = ("watcherElapsed", "rollbackTimeout", "lateReturn", "sibling", "ownerTearDown", "build")

# The actions of LifecycleNext that no recorded run can take, each with why. `--actions` fails on an entry a run does
# take, so this list cannot go stale.
UNREACHABLE = {
    "Die": "the trace check's constants set AllowDeath = FALSE: a silent death leaves no probe point to pin it to",
    "CallerInterrupt": "Interruptible is empty: the swap runs uninterruptibly, so an interrupt has no step to land in",
}


def model_actions():
    """Every action of the model's LifecycleNext."""
    return generate.discover_next(here, "Lifecycle.tla", "LifecycleNext")


# SDK steps a run leaves free and TLC's search fills in. Several behaviours can match a run that does not pin them, and
# which one TLC prints is up to its workers, so taking one there is not evidence the run reached it.
UNCREDITED = {
    "Emit": "a provider's event, placed by the search wherever a delivery or reconcile can read it",
    "EmitStaleWhileStarting": "a provider's STALE while it starts, placed by the search, never recorded",
    "SdkShutDownOldAbsorbed": "a queued SDK shutdown that meets a cycle the watcher ended leaves no record: the wrapper "
                              "records a cycle's first call only",
}


def taken(output, actions):
    """The model actions an accepted run takes, counting only what the run forces. Its library steps are its labels.
    Of the SDK steps TraceValidation.tla's history variable `took` names in the behaviour TLC printed, an
    initialize() outcome counts only in a run that pins outcomes, a queued shutdown only in one that pins those
    (recording them makes the search take exactly the recorded ones), and a refused binding always (only the
    SwapRollbackUnbound label enables it)."""
    labelled = {a["action"] for a in actions}
    pins_inits = bool(actions) and actions[0].get("pinInits") or "InitOutcome" in labelled
    pins_shuts = "ShutDownOld" in labelled
    forced = {"SdkBindFail"} | ({"SdkInitOk", "SdkInitFail"} if pins_inits else set()) | \
        ({"SdkShutDownOld"} if pins_shuts else set())
    steps = {s.get("took", '""').strip('"') for s in tracecheck.states(output)[1:]}
    return (labelled | (steps & forced)) - {"", "InitOutcome", "ShutDownOld", "SwapRefused"}



def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])

    def label(path):
        return labels(read(path))

    def checked(actions):
        return check(tla_jar, cm_jar, actions)

    if sys.argv[3] == "--selftest":
        sys.exit(tracecheck.selftest(sys.argv[4], label, checked))
    args, paths, with_actions, save, earlier = sys.argv[3:], [], False, None, []
    while args:
        arg = args.pop(0)
        if arg == "--actions":
            with_actions = True
        elif arg == "--save-taken":
            save = args.pop(0)
        elif arg == "--with-taken":
            earlier.append(args.pop(0))
        else:
            paths.append(arg)
    results = tracecheck.run(collect(paths), label, checked)
    status = tracecheck.report(results)
    runs = [sorted(taken(r[4], r[1])) for r in results if r[2] == ACCEPTED]
    if save:
        with open(save, "w") as f:
            json.dump(runs, f)
    if with_actions:
        for path in earlier:
            if not os.path.exists(path):
                print(f"The earlier check's actions are missing ({path}): coverage cannot be decided.")
                sys.exit(1)
            with open(path) as f:
                runs += json.load(f)
        covered, lines = tracecheck.action_coverage([set(r) for r in runs], model_actions(), UNREACHABLE, UNCREDITED)
        print("\n".join(lines))
        undecided = sum(1 for r in results if r[2] == UNDECIDED)
        if covered and undecided:
            print(f"{undecided} run(s) of this check were undecided and count for nothing: a timeout there can hide "
                  "an action")
        status |= covered
    sys.exit(status)


if __name__ == "__main__":
    main()
