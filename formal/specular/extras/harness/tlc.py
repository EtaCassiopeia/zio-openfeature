"""TLC on spec/Trace.tla for recorded runs, several at a time. coverage.py and negative_controls.py use it.

  tlc.py TRACE...   prints the verdict on each trace, and which Scenario invariants it breaks in every accepted order

Environment:
  TLA_JARS   the folder with tla2tools.jar and CommunityModules-deps.jar (required)
  JAVA_HOME  the JDK to run TLC with (default: the java on the path)
  JOBS       how many runs at a time (default: two less than there are processors). Each has a heap of at most 1 GB
"""
import collections
import concurrent.futures
import os
import re
import subprocess
import sys
import tempfile

HARNESS = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.dirname(HARNESS)
SPEC = f"{OUT}/spec"
JOBS = int(os.environ.get("JOBS", max(1, (os.cpu_count() or 1) - 2)))
LIMIT = 300  # seconds for one trace

# broken: the invariants that every accepted order breaks. sometimes: those that only some orders break.
# open: the trace ends in the middle of a call into the instance (EveryCallEnded).
Verdict = collections.namedtuple("Verdict", "accepted message broken sometimes states open", defaults=[set(), set(), 0, False])


def library():
    folder = os.environ.get("TLA_JARS")
    if not folder:
        sys.exit("set TLA_JARS to the folder with tla2tools.jar and CommunityModules-deps.jar")
    return f"{folder}/tla2tools.jar{os.pathsep}{folder}/CommunityModules-deps.jar"


def run(trace, *invariants):
    """TLC's output for the trace, with more invariants than spec/Trace.cfg has."""
    java = f"{os.environ['JAVA_HOME']}/bin/java" if os.environ.get("JAVA_HOME") else "java"
    with tempfile.TemporaryDirectory(prefix="trace-tlc-") as work, open(f"{SPEC}/Trace.cfg") as given:
        with open(f"{work}/Trace.cfg", "w") as cfg:
            cfg.write(given.read() + "".join(f"\nINVARIANT {i}\n" for i in invariants))
        return subprocess.run(
            [java, "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx1g", "-cp", library(), "tlc2.TLC",
             "-noGenerateSpecTE", "-metadir", f"{work}/states", "-config", f"{work}/Trace.cfg", "Trace.tla"],
            cwd=SPEC, env={**os.environ, "JSON": os.path.abspath(trace)}, timeout=LIMIT,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=False).stdout


def check(trace):
    """Is some order of the records a behaviour of the model, and what do the accepted orders break?"""
    out = run(trace, "ShowBroken", "EveryCallEnded")
    is_open = "Invariant EveryCallEnded is violated" in out
    if is_open:  # TLC has stopped there
        out = run(trace, "ShowBroken")
    if "Model checking completed. No error has been found." in out:
        orders = [set(re.findall(r"\w+", order)) for order in re.findall(r"BROKEN \{([^}]*)\}", out)]
        if not orders:
            return Verdict(False, "accepted, but ShowBroken printed nothing")
        always = set.intersection(*orders)
        states = int(re.search(r"(\d+) distinct states found", out)[1])
        return Verdict(True, "accepted", always, set.union(*orders) - always, states, is_open)
    rejected = re.search(r'"TRACE REJECTED: records consumed",\s*(\d+),\s*"of",\s*(\d+)', out)
    # An invariant of Trace.cfg that fails is something else than a rejection: the code broke a rule that it should keep.
    other = re.search(r'Error: (Invariant \w+ is violated)|"?(TRACE: [^\n]*)|(Error: [^\n]*[Ee]xception[^\n]*)', out)
    if other:
        message = next(g for g in other.groups() if g)
    elif rejected:
        message = f"rejected after {rejected[1]} of {rejected[2]} records"
    else:
        message = "no verdict: " + out[-1500:]
    return Verdict(False, message)


def each(function, items):
    """function(item) for all of them, JOBS at a time, in the order of the items."""
    with concurrent.futures.ThreadPoolExecutor(JOBS) as pool:
        return list(pool.map(function, items))


if __name__ == "__main__":
    traces = sys.argv[1:]
    verdicts = each(check, traces)
    for trace, v in zip(traces, verdicts):
        name = os.path.basename(trace).removesuffix(".ndjson")
        print(f"{name}: {v.message}" + (f", {v.states} states" if v.accepted else "")
              + (f"; breaks {', '.join(sorted(v.broken))}" if v.broken else "")
              + (f"; in some orders {', '.join(sorted(v.sometimes))}" if v.sometimes else "")
              + ("; ends inside a call" if v.open else ""))
    print(f"{sum(v.accepted for v in verdicts)} of {len(verdicts)} accepted")
    sys.exit(0 if all(v.accepted for v in verdicts) else 1)
