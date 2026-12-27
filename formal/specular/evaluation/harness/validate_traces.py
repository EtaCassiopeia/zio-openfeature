r"""Validate every trace against spec/Trace.tla + Trace.cfg, and for each accepted one name the steps its accepting
behaviour took (for coverage.py).

For each traces/<run>.ndjson:
  1. Verdict: spec/Trace.cfg (PROPERTIES TraceMatched, the structural invariants), run from spec/ with JSON=<file>,
     one worker. ACCEPTED ("No error has been found") / REJECTED (with the cursor and line the TraceAlias shows) /
     TIMEOUT / TOOL.
  2. Accepted only: harness/coverage/TraceCov.cfg (TraceCov.tla: the same relation, each step labelled in `took` with
     the actions of Next it satisfies, the full match reported as a violation of CovNotDone), -dumpTrace json: an
     accepting behaviour (BFS, a shortest one). Every step is listed with its actions, whether it consumed a line, and
     the line's point and fiber.

Usage: validate_traces.py <traces dir> <results dir> [jobs]
Writes <results dir>/<run>.json per trace and <results dir>/summary.tsv; the TLC log of a run that is not accepted is
kept as <results dir>/<run>.tlc.log.
Needs TLA_JARS: the directory holding tla2tools.jar and CommunityModules-deps.jar.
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
COV = os.path.join(HERE, "coverage")
LIB = os.environ.get("TLA_JARS")
if not LIB:
    sys.exit("validate_traces.py: set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar")
CP = f"{LIB}/tla2tools.jar:{LIB}/CommunityModules-deps.jar"
TIMEOUT = int(os.environ.get("TLC_TIMEOUT", "1800"))


def tlc(json_file, cwd, cfg, module, meta, extra=()):
    cmd = ["java", "-XX:+UseParallelGC", "-Xmx2G", f"-DTLA-Library={SPEC}", "-cp", CP, "tlc2.TLC",
           "-workers", "1", "-noGenerateSpecTE", "-metadir", meta, *extra, "-config", cfg, module]
    try:
        p = subprocess.run(cmd, cwd=cwd, env={**os.environ, "JSON": json_file}, capture_output=True, text=True,
                           timeout=TIMEOUT)
        return p.stdout + p.stderr, False
    except subprocess.TimeoutExpired as e:
        out = e.stdout or ""
        return (out.decode(errors="replace") if isinstance(out, bytes) else out), True


def verdict(out, timed_out):
    if "No error has been found" in out:
        return "ACCEPTED", ""
    if re.search(r"Temporal propert(y \w+ was|ies were) violated", out) or "is violated" in out:
        # The ALIAS of the last state TLC prints: the cursor and the line it stopped at.
        ls = re.findall(r"/\\ l = (\d+)", out)
        line = re.findall(r'/\\ line = (\[[^\n]*)', out)
        inv = re.search(r"Invariant (\w+) is violated", out)
        detail = (f"invariant {inv.group(1)} violated; " if inv else "") + \
                 (f"stopped at line {ls[-1]}: {line[-1][:240]}" if ls and line else "")
        return "REJECTED", detail
    if timed_out:
        return "TIMEOUT", ""
    err = next((l for l in out.splitlines() if "rror" in l), "")
    return "TOOL", err[:300]


def steps(dump):
    """The accepting behaviour: one entry per step, from the `took` record of its post-state (TraceCov.tla): whether it
    consumed a line (its point and fiber) and every action of Next the step satisfies, with its parameter."""
    out = []
    for pre, _info, post in dump["counterexample"]["action"]:
        s0, s1 = pre[1], post[1]
        took = s1["took"]
        out.append({"kind": took["kind"], "point": took["point"], "fiber": took["fiber"], "l": s0["l"],
                    "acts": sorted({tuple(a) for a in took["acts"]})})
    return out


def one(path, results):
    name = os.path.basename(path)[: -len(".ndjson")]
    lines = [json.loads(l) for l in open(path) if l.strip()]
    run_lines = [l for l in lines if l.get("tag") == "trace"]
    res = {"run": name, "lines": len(run_lines)}
    with tempfile.TemporaryDirectory(prefix="zof-tlc-") as tmp:
        out, to = tlc(path, SPEC, "Trace.cfg", "Trace.tla", os.path.join(tmp, "m0"))
        res["verdict"], res["detail"] = verdict(out, to)
        m = re.search(r"(\d+) states generated, (\d+) distinct states found", out)
        if m:
            res["states"] = int(m.group(2))
        if res["verdict"] != "ACCEPTED":
            with open(os.path.join(results, name + ".tlc.log"), "w") as f:
                f.write(out)
        elif os.path.isdir(COV) and not os.environ.get("NO_COVERAGE"):
            dump = os.path.join(tmp, "behaviour.json")
            out2, to2 = tlc(path, COV, "TraceCov.cfg", "TraceCov.tla", os.path.join(tmp, "m1"),
                            ("-dumpTrace", "json", dump))
            if os.path.exists(dump):
                res["steps"] = steps(json.load(open(dump)))
            else:
                res["steps"] = None
                res["coverage_error"] = verdict(out2, to2)
                with open(os.path.join(results, name + ".cov.log"), "w") as f:
                    f.write(out2)
    with open(os.path.join(results, name + ".json"), "w") as f:
        json.dump(res, f, indent=1)
    return res


def main():
    traces, results = sys.argv[1], sys.argv[2]
    jobs = int(sys.argv[3]) if len(sys.argv) > 3 else max(1, (os.cpu_count() or 2) // 2)
    os.makedirs(results, exist_ok=True)
    files = sorted(os.path.abspath(os.path.join(traces, f)) for f in os.listdir(traces) if f.endswith(".ndjson"))
    rows = []
    with concurrent.futures.ThreadPoolExecutor(jobs) as pool:
        for res in pool.map(lambda p: one(p, results), files):
            rows.append((res["run"], res["lines"], res["verdict"], res.get("states", ""), res["detail"]))
            print(f"{res['verdict']:<9} {res['run']} ({res['lines']} lines) {res['detail']}", flush=True)
    with open(os.path.join(results, "summary.tsv"), "w") as f:
        f.write("run\tlines\tverdict\tdistinct states\tdetail\n")
        for r in sorted(rows):
            f.write("\t".join(map(str, r)) + "\n")
    counts = {}
    for r in rows:
        counts[r[2]] = counts.get(r[2], 0) + 1
    print("verdicts:", counts)
    return 0 if counts.get("ACCEPTED", 0) == len(rows) else 1


if __name__ == "__main__":
    sys.exit(main())
