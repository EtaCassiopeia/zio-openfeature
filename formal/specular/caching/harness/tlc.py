"""One TLC run of spec/Trace.tla on one trace, for coverage.py and negative_controls.py.

Environment:
  TLA_JARS   the folder with tla2tools.jar and CommunityModules-deps.jar (required)
  JAVA_HOME  the JDK to run TLC with (default: the java on the path)
  JOBS       how many runs at a time (default: 4)
"""
import os
import re
import subprocess
import sys
import tempfile

HARNESS = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.dirname(HARNESS)
JOBS = int(os.environ.get("JOBS", 4))


def library():
    folder = os.environ.get("TLA_JARS")
    if not folder:
        sys.exit("set TLA_JARS to the folder with tla2tools.jar and CommunityModules-deps.jar")
    return f"{folder}/tla2tools.jar{os.pathsep}{folder}/CommunityModules-deps.jar"


def check(trace):
    """The verdict on a trace, and for each order Trace.tla accepts it in, the Scenario invariants that order breaks."""
    java = f"{os.environ['JAVA_HOME']}/bin/java" if os.environ.get("JAVA_HOME") else "java"
    with open(f"{OUT}/spec/Trace.cfg") as f:
        cfg = f.read() + "\nINVARIANT ShowBroken\n"
    with tempfile.TemporaryDirectory() as folder:
        with open(f"{folder}/Trace.cfg", "w") as f:
            f.write(cfg)
        run = subprocess.run(
            [java, "-XX:+UseParallelGC", "-XX:ParallelGCThreads=2", "-Xmx2g", "-cp", library(), "tlc2.TLC",
             "-noGenerateSpecTE", "-metadir", f"{folder}/states", "-config", f"{folder}/Trace.cfg", "Trace.tla"],
            cwd=f"{OUT}/spec", env={**os.environ, "JSON": os.path.abspath(trace)}, timeout=600,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=False)
    if "Model checking completed. No error has been found." in run.stdout:
        orders = re.findall(r'<<\s*"BROKEN",\s*\{([^}]*)\}\s*>>', run.stdout)
        return "accepted", {frozenset(re.findall(r"\w+", order)) for order in orders}
    rejected = re.search(r'"TRACE REJECTED: records consumed",\s*(\d+),\s*"of",\s*(\d+)', run.stdout)
    # A run that breaks an invariant of Trace.cfg is one the model allows: the code broke a rule it should keep.
    failed = re.search(r"Error: (Invariant \w+ is violated|Evaluating .*|.*[Ee]xception.*)", run.stdout)
    if rejected and not failed:
        return f"rejected after {rejected[1]} of {rejected[2]} records", set()
    return "error: " + (failed[1] if failed else run.stdout[-2000:]), set()
