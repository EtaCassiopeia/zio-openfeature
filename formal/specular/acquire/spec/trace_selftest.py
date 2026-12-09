"""Run the supplied trace fixtures, or recorded runs, through Trace.tla with the supplied converter and driver.

Usage: python3 trace_selftest.py <tla2tools.jar> <CommunityModules-deps.jar> --selftest [<traces dir>]
       python3 trace_selftest.py <tla2tools.jar> <CommunityModules-deps.jar> --labels [<label dir>]
       python3 trace_selftest.py <tla2tools.jar> <CommunityModules-deps.jar> <trace dir or files...>

An adapter, not a replacement: labels come from formal/acquire/trace_labels.py and verdicts from
formal/tracecheck.py, unchanged. Only the modules differ: the supplied Acquire.tla (formal/acquire) with base.tla and
Trace.tla from this directory, copied together into `modules`, searched by Trace's TInit/TraceStep with TraceNotDone as
the acceptance test.
`--selftest` defaults to the supplied fixtures, formal/acquire/traces: every accept/ run must be accepted and every
reject/ run rejected. Runs the supplied converter does not cover yet (the new labels) need the Phase 2.5 converter.
`--labels` checks label files directly, without the converter, the same way: by default label-smoke/, hand-written
sequences of the new labels (accept/: behaviours base.tla allows, reject/: steps it does not), so the wrappers can be
checked before any run records them.
"""
import atexit
import os
import shutil
import sys
import tempfile

sys.dont_write_bytecode = True  # nothing is written next to the supplied files
here = os.path.dirname(os.path.abspath(__file__))
formal = os.path.normpath(os.path.join(here, "..", "..", ".."))  # the repository's formal/
sys.path.insert(0, formal)
sys.path.insert(0, os.path.join(formal, "acquire"))

# The supplied Acquire.tla stays in formal/acquire; TLC reads it from a copy next to this directory's modules.
modules = tempfile.mkdtemp(prefix="zof-acquire-spec-")
atexit.register(shutil.rmtree, modules, True)
shutil.copy(os.path.join(formal, "acquire", "Acquire.tla"), modules)
for _name in ("base.tla", "Trace.tla", "TraceCheck.tla", "TraceCheck.cfg"):
    shutil.copy(os.path.join(here, _name), modules)

import tracecheck  # noqa: E402
from trace_labels_ext import labels, read  # noqa: E402  (Phase 2.5: the supplied converter, extended)


def cfg_for(actions):
    a = actions[0]
    def cfg(trace):
        return f"""CONSTANTS
    Fix = TRUE
    UserShuts = {str(a["userShuts"]).upper()}
    Owning = {str(a["owning"]).upper()}
    MaxAttempts = {a["attempts"]}
    TraceFile = "{trace}"
INIT TInit
NEXT TraceStep
INVARIANT TraceNotDone
"""
    return cfg


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    args = sys.argv[3:]

    def label(path):
        return labels(read(path))

    def checked(actions):
        return tracecheck.tlc(tla_jar, cm_jar, modules, ("Acquire.tla", "base.tla", "Trace.tla"), "Trace",
                              cfg_for(actions), actions)

    if args and args[0] == "--labels":
        sys.exit(tracecheck.selftest(args[1] if len(args) > 1 else os.path.join(here, "label-smoke"), read, checked))
    if args and args[0] == "--selftest":
        sys.exit(tracecheck.selftest(args[1] if len(args) > 1 else os.path.join(formal, "acquire", "traces"),
                                     label, checked))
    sys.exit(tracecheck.report(tracecheck.run(tracecheck.collect(args), label, checked)))


if __name__ == "__main__":
    main()
