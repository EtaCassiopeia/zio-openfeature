"""Check that the trace-validation tools give the supplied protocol's verdict on every trace.

Usage: python3 harness/check_trace_tool.py <tla2tools.jar> <CommunityModules-deps.jar> [--property]

Each label file goes through two checks. The first is spec/TraceCheck.tla with TraceCheck.cfg, run as run_trace_validation
runs TLC: the same flags, "-lncheck final", and the label file in the JSON variable. It runs from a copy of the modules (trace_selftest.modules), so
that nothing TLC writes lands in spec/. Its verdict is read as the tool reads it: accepted on "Model checking completed.
No error has been found.", rejected when the postcondition TraceAccepted is false, and an error otherwise. The second is
the supplied protocol, spec/trace_selftest.py's check: Trace.tla with the run's constants, accepted when TraceNotDone is
violated. The two verdicts must agree.

The label files are:
  - out/traces/labels/*.ndjson, written by harness/export_labels.py. Run that script first;
  - the supplied fixtures formal/acquire/traces/{accept,reject}, labelled by trace_labels_ext.py. Each must also
    get the verdict its directory names;
  - spec/label-smoke/{accept,reject}, which are label files already. The same rule applies.

`--property` also runs the usual property form (TraceCheckFairSpec with PROPERTIES TraceMatched) from a temporary config
and lists the files where it disagrees. It only reports: the exit status ignores it.
The exit status is 1 when TraceCheck.cfg disagrees with the supplied protocol or with a fixture's directory, or when
TLC could not decide. Otherwise it is 0.
"""
import concurrent.futures
import glob
import os
import subprocess
import sys
import tempfile

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, ".."))
SPEC = os.path.join(OUT, "spec")
sys.path.insert(0, SPEC)

import trace_selftest  # noqa: E402  (puts formal/ on sys.path: tracecheck, the supplied converter)
import tracecheck  # noqa: E402
from export_labels import write_labels  # noqa: E402
from trace_labels_ext import labels, read  # noqa: E402

MODULES = ("Acquire.tla", "base.tla", "Trace.tla", "TraceCheck.tla")
PROPERTY_CFG = """CONSTANTS
    Fix = TRUE
    Owning <- RunOwning
    UserShuts <- RunUserShuts
    MaxAttempts <- RunMaxAttempts
    TraceFile = "unused.ndjson"
SPECIFICATION TraceCheckFairSpec
PROPERTIES TraceMatched
CHECK_DEADLOCK FALSE
"""
ACCEPT, REJECT, ERROR = "accepted", "rejected", "error"


def tool(tla_jar, cm_jar, label_file, cfg_text=None):
    """(verdict, TLC's output) of TraceCheck.tla on one label file, as run_trace_validation gets it."""
    with tempfile.TemporaryDirectory() as d:
        for name in MODULES:
            with open(os.path.join(trace_selftest.modules, name)) as src, open(os.path.join(d, name), "w") as dst:
                dst.write(src.read())
        with open(os.path.join(trace_selftest.modules, "TraceCheck.cfg")) as src:
            cfg = cfg_text or src.read()
        with open(os.path.join(d, "TraceCheck.cfg"), "w") as f:
            f.write(cfg)
        try:
            run = subprocess.run(
                ["java", "-XX:+UseParallelGC", "-Xmx1G", f"-Djava.io.tmpdir={d}", "-cp",
                 f"{tla_jar}{os.pathsep}{cm_jar}", "tlc2.TLC", "-config", "TraceCheck.cfg", "TraceCheck.tla",
                 "-lncheck", "final", "-metadir", os.path.join(d, "meta"), "-fpmem", "0.5"],
                cwd=d, env={**os.environ, "JSON": label_file}, capture_output=True, text=True,
                timeout=tracecheck.TIMEOUT_SECS)
        except subprocess.TimeoutExpired:
            return ERROR, f"undecided after {tracecheck.TIMEOUT_SECS}s"
    out = run.stdout + run.stderr
    if "Model checking completed. No error has been found." in out:
        return ACCEPT, out
    if "Postcondition TraceAccepted" in out and "is false" in out:
        return REJECT, out
    if "Temporal propert" in out and "violated" in out:
        return REJECT, out
    return ERROR, out


def supplied(tla_jar, cm_jar, actions):
    verdict, why, _ = tracecheck.tlc(tla_jar, cm_jar, trace_selftest.modules, ("Acquire.tla", "base.tla", "Trace.tla"), "Trace",
                                     trace_selftest.cfg_for(actions), actions)
    return {tracecheck.ACCEPTED: ACCEPT, tracecheck.REJECTED: REJECT}.get(verdict, ERROR), why


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    with_property = "--property" in sys.argv[3:]
    labels_dir = os.path.join(OUT, "out", "traces", "labels")
    recorded = sorted(glob.glob(os.path.join(labels_dir, "*.ndjson")))
    if not recorded:
        sys.exit(f"no label files in {labels_dir}: run harness/export_labels.py first")

    with tempfile.TemporaryDirectory() as scratch:
        items = [("recorded", path, None) for path in recorded]  # (kind, label file, verdict its directory names)
        fixtures = os.path.join(OUT, "..", "..", "acquire", "traces")
        for expected in ("accept", "reject"):
            for path in sorted(glob.glob(os.path.join(fixtures, expected, "*.ndjson"))):
                out = labels(read(path))
                if isinstance(out, str):
                    continue  # a fixture the model does not cover: trace_selftest.py skips it too
                dest = os.path.join(scratch, f"fixture-{expected}-{os.path.basename(path)}")
                write_labels(out, dest)
                items.append(("fixture", dest, ACCEPT if expected == "accept" else REJECT))
            for path in sorted(glob.glob(os.path.join(SPEC, "label-smoke", expected, "*.ndjson"))):
                items.append(("label-smoke", path, ACCEPT if expected == "accept" else REJECT))

        def one(item):
            kind, path, by_dir = item
            actions = read(path)
            mine, out = tool(tla_jar, cm_jar, path)
            theirs, why = supplied(tla_jar, cm_jar, actions)
            prop = tool(tla_jar, cm_jar, path, PROPERTY_CFG)[0] if with_property else None
            return kind, path, by_dir, mine, out, theirs, why, prop

        workers = min(8, os.cpu_count() or 1)
        with concurrent.futures.ThreadPoolExecutor(workers) as pool:
            results = list(pool.map(one, items))

    wrong, counts, property_off = [], {}, []
    for kind, path, by_dir, mine, out, theirs, why, prop in results:
        name = f"{kind}: {os.path.basename(path)}"
        counts[(kind, mine)] = counts.get((kind, mine), 0) + 1
        if mine == ERROR or theirs == ERROR or mine != theirs or (by_dir and mine != by_dir):
            wrong.append(f"{name}: TraceCheck {mine}, supplied protocol {theirs}"
                         + (f", directory {by_dir}" if by_dir else "") + (f" ({why})" if theirs == ERROR else "")
                         + ("\n" + out[-1200:] if mine == ERROR else ""))
        if with_property and prop != theirs:
            property_off.append(f"{name}: property form {prop}, supplied protocol {theirs}")

    for kind in ("recorded", "fixture", "label-smoke"):
        print(f"{kind:12s} accepted {counts.get((kind, ACCEPT), 0):3d}  rejected {counts.get((kind, REJECT), 0):3d}"
              f"  error {counts.get((kind, ERROR), 0):3d}")
    if with_property:
        print(f"property form (TraceCheckFairSpec, PROPERTIES TraceMatched): "
              f"{len(results) - len(property_off)}/{len(results)} agree with the supplied protocol")
        for line in property_off:
            print("  " + line)
    for line in wrong:
        print("DISAGREES " + line)
    print(f"TraceCheck.cfg: {len(results) - len(wrong)}/{len(results)} label files get the supplied protocol's verdict")
    sys.exit(1 if wrong else 0)


if __name__ == "__main__":
    main()
