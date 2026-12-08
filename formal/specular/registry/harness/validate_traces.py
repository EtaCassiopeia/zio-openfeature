"""Validate labels files against spec/Trace.tla with spec/Trace.cfg, one TLC run each, as instrumentation-spec.md runs it.

Usage: python3 harness/validate_traces.py <results dir> [--jobs N] <labels file or dir>...

For each <run>.labels.ndjson, TLC runs from spec/ with JSON=<file> and one worker (Trace.cfg's POSTCONDITION reads
worker 0's registers). Verdicts:

  ACCEPTED   "No error has been found": some behaviour of base.tla consumed every label, with every invariant of
             Trace.cfg holding on each state reached on the way
  REJECTED   "TRACE REJECTED: labels matched k of n; next label A" (Postcondition TraceMatched false): no behaviour
             takes the run's steps in that order, or ends with its shutdown counts
  VIOLATION  "Invariant X is violated": a behaviour that takes the run's first k labels reaches a state breaking X.
             Labels are deterministic per step here, so that behaviour is the run's own: the run is a code-level
             witness of X's violation, within the model's fidelity (QueuedShutdownSparesRebound for brief S1)
  TIMEOUT    TLC did not finish within TLC_TIMEOUT seconds (default 600)
  TOOL       TLC could not decide at all (parse error, missing jar, crash)

Writes <results dir>/<run>.json per file (labels, the actions they name, verdict, detail) and <results dir>/summary.tsv;
TLC's output is kept as <run>.tlc.log for every run that was not accepted.
"""
import concurrent.futures
import json
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = os.path.abspath(os.path.join(HERE, "..", "spec"))
# The supplied modules the kept spec does not carry a widened copy of come from formal/registry.
MODEL = os.path.abspath(os.path.join(HERE, "..", "..", "..", "registry"))
LIB = os.environ.get("TLA_JARS")
if not LIB:
    sys.exit("validate_traces.py: set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar")
CP = f"{LIB}/tla2tools.jar{os.pathsep}{LIB}/CommunityModules-deps.jar"
TIMEOUT = int(os.environ.get("TLC_TIMEOUT", "600"))
# Round 1: TRACE_CFG=TraceAccept.cfg checks a run without the finding invariants (spec/changelog.md).
CFG = os.environ.get("TRACE_CFG", "Trace.cfg")


def tlc(labels_file, meta):
    cmd = ["java", "-XX:+UseParallelGC", "-Xmx1G", f"-Djava.io.tmpdir={meta}", f"-DTLA-Library={MODEL}", "-cp", CP,
           "tlc2.TLC", "-workers", "1", "-noGenerateSpecTE", "-metadir", os.path.join(meta, "states"), "-config", CFG, "Trace.tla"]
    try:
        p = subprocess.run(cmd, cwd=SPEC, env={**os.environ, "JSON": labels_file}, capture_output=True, text=True,
                           timeout=TIMEOUT)
        return p.stdout + p.stderr, False
    except subprocess.TimeoutExpired as e:
        out = e.stdout.decode(errors="replace") if isinstance(e.stdout, bytes) else (e.stdout or "")
        return out, True


def verdict(out, timed_out):
    m = re.search(r"Error: Invariant (\w+) is violated", out)
    if m:
        consumed = re.findall(r"/\\ i = (\d+)", out)
        return "VIOLATION", m.group(1) + (f" after {consumed[-1]} labels" if consumed else "")
    m = re.search(r'TRACE REJECTED: labels matched", (\d+), "of", (\d+), "; next label", "([^"]*)"', out)
    if m or "Postcondition TraceMatched" in out:
        return "REJECTED", (f"matched {m.group(1)} of {m.group(2)}; next label {m.group(3)}" if m else "")
    if "No error has been found" in out:
        return "ACCEPTED", ""
    if timed_out:
        return "TIMEOUT", f"after {TIMEOUT}s"
    return "TOOL", next((ln for ln in out.splitlines() if "Error" in ln or "error" in ln), out[-300:])[:300]


def one(path, results):
    name = os.path.basename(path)[: -len(".labels.ndjson")]
    labels = [json.loads(ln) for ln in open(path) if ln.strip()]
    with tempfile.TemporaryDirectory(prefix="zof-reg-tlc-") as meta:
        out, timed_out = tlc(os.path.abspath(path), meta)
    v, detail = verdict(out, timed_out)
    res = {"run": name, "labels_file": os.path.relpath(path, os.path.dirname(HERE)), "labels": len(labels),
           "actions": [a["action"] for a in labels], "verdict": v, "detail": detail}
    with open(os.path.join(results, name + ".json"), "w") as f:
        json.dump(res, f, indent=1)
    if v != "ACCEPTED":
        with open(os.path.join(results, name + ".tlc.log"), "w") as f:
            f.write(out)
    return res


def collect(args):
    files = []
    for a in args:
        if os.path.isdir(a):
            files += sorted(os.path.join(a, f) for f in os.listdir(a) if f.endswith(".labels.ndjson"))
        else:
            files.append(a)
    return files


def main():
    args = sys.argv[1:]
    jobs = max(1, (os.cpu_count() or 4) // 2)
    if "--jobs" in args:
        k = args.index("--jobs")
        jobs = int(args[k + 1])
        del args[k : k + 2]
    if len(args) < 2:
        sys.exit(__doc__)
    results, files = args[0], collect(args[1:])
    os.makedirs(results, exist_ok=True)
    rows = []
    with concurrent.futures.ThreadPoolExecutor(jobs) as pool:
        for res in pool.map(lambda p: one(p, results), files):
            rows.append(res)
            print(f"{res['verdict']:<9} {res['run']} ({res['labels']} labels) {res['detail']}", flush=True)
    with open(os.path.join(results, "summary.tsv"), "w") as f:
        f.write("run\tlabels\tverdict\tdetail\n")
        for r in sorted(rows, key=lambda r: r["run"]):
            f.write(f"{r['run']}\t{r['labels']}\t{r['verdict']}\t{r['detail']}\n")
    counts = {}
    for r in rows:
        counts[r["verdict"]] = counts.get(r["verdict"], 0) + 1
    print("verdicts:", ", ".join(f"{k} {v}" for k, v in sorted(counts.items())), f"(of {len(rows)})")


if __name__ == "__main__":
    main()
