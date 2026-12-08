r"""Validate every labels file against spec/Trace.tla, and for each accepted one record the model actions its accepting
behaviour took and whether any accepting behaviour keeps the bug invariants.

For each <run>.labels.ndjson:
  1. Verdict: spec/Trace.cfg (POSTCONDITION TraceMatched), run from spec/ with JSON=<file>, one worker, exactly as
     instrumentation-spec.md Sec. 2 and trace-fixtures/selftest.sh run it. ACCEPTED / REJECTED (with how far the best
     behaviour got) / TIMEOUT / TOOL.
  2. Accepted only: coverage/TraceCov.cfg (the same relation, the full match reported as a violation of CovNotDone),
     -dumpTrace json: the accepting behaviour TLC finds first (BFS, a shortest one). Each step is named:
       - a step taken at its label (took, the cursor i advancing): a library step, a sibling's step a projected
         two-instance run records (SiblingMovesOff, SdkShutDownSibling, SiblingOwnerTearDown), an evaluation step,
         or a hung shutdown's late return; SwapStart and OrphanResolved by branch from the pre-state:
         SwapStart(p):        ~oldPending[p] -> SwapStart;  oldPending[p] /\ shuts[p] = 0 -> SwapStartAdmitElapsed;
                              oldPending[p] /\ shuts[p] >= 1 -> SwapStartReleased   (base.tla:103-118, Lifecycle.tla:288)
         OrphanResolved(o):   oldPending[o.prev] /\ Released(o) -> OrphanResolvedWaitElapsed, else OrphanResolved
                              (OrphanResolved requires Released(o) => ~oldPending[o.prev], Lifecycle.tla:559-562)
       - an SDK step by its Env name; it counts as observed only where the run pins it: SdkInitOk/SdkInitFail when the
         run records every InitOutcome (pinInits), SdkShutDownOld when it records ShutDownOld (PinShuts).
  3. Accepted only: bug witnesses. The same relation restricted to steps whose post-state keeps one invariant
     (TraceCov.tla CovNext<Inv>). If no restricted behaviour consumes every label, every behaviour that explains the
     run breaks the invariant: the run is a code-level witness of the violation (within the model's fidelity).

Usage: validate_traces.py <traces dir> <results dir> [jobs]
Writes <results dir>/<run>.json per trace and <results dir>/summary.tsv; logs of non-accepted runs are kept.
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
# The supplied modules the generated ones extend (Lifecycle.tla, TraceValidation.tla) stay in formal/lifecycle.
SUPPLIED = os.path.abspath(os.path.join(HERE, "..", "..", "..", "lifecycle"))
LIB = os.environ.get("TLA_JARS")
if not LIB:
    sys.exit("validate_traces.py: set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar")
CP = f"{LIB}/tla2tools.jar:{LIB}/CommunityModules-deps.jar"
TIMEOUT = int(os.environ.get("TLC_TIMEOUT", "900"))
# The witness checks are extra evidence, not the verdict: a restricted relation that rejects must exhaust the trace's
# reachable states, which on a long trace can take far longer than the verdict did. They run on traces up to
# WITNESS_MAX_LABELS labels, each bounded by WITNESS_TIMEOUT; a longer trace reports "skipped".
WITNESS_MAX_LABELS = int(os.environ.get("WITNESS_MAX_LABELS", "30"))
WITNESS_TIMEOUT = int(os.environ.get("WITNESS_TIMEOUT", "300"))
WITNESSES = ["ServedNotShutDown", "BoundNotShutDown", "BoundNotShuttingDown", "OrphanEntryUnique"]
LABEL_ACTIONS = {"SdkBind", "SwapDone", "SwapTimeout", "SwapFailNoRollback", "SwapRollback", "SwapRollbackTimeout",
                 "SwapRollbackRefused", "SwapRollbackUnbound", "SwapReconcile", "Deliver", "ShutdownStart",
                 "ShutdownDone", "ScopeClose", "ShutdownReturnsLate", "SiblingMovesOff", "SdkShutDownSibling",
                 "SiblingOwnerTearDown", "EvalRead", "EvalCheck", "EvalCall", "EvalReturn"}


def tlc(json_file, cwd, cfg, module, meta, extra=(), timeout=None):
    cmd = ["java", "-XX:+UseParallelGC", "-Xmx1G", f"-DTLA-Library={SPEC}{os.pathsep}{SUPPLIED}", "-cp", CP, "tlc2.TLC", "-workers", "1",
           "-noGenerateSpecTE", "-metadir", meta, *extra, "-config", cfg, module]
    try:
        p = subprocess.run(cmd, cwd=cwd, env={**os.environ, "JSON": json_file}, capture_output=True, text=True,
                           timeout=timeout or TIMEOUT)
        return p.stdout + p.stderr, False
    except subprocess.TimeoutExpired as e:
        return (e.stdout or b"").decode(errors="replace") if isinstance(e.stdout, bytes) else (e.stdout or ""), True


def verdict(out, timed_out):
    if "No error has been found" in out:
        return "ACCEPTED", ""
    m = re.search(r'TRACE REJECTED: labels matched", (\d+), "of", (\d+), "; next label", "([^"]*)"', out)
    if m or "Postcondition TraceMatched" in out:
        return "REJECTED", (f"matched {m.group(1)} of {m.group(2)}; next label {m.group(3)}" if m else "")
    if timed_out:
        return "TIMEOUT", ""
    return "TOOL", next((l for l in out.splitlines() if "Error" in l), "")[:300]


def released(o, s0):
    view = s0["sdk"][o["watch"]] if o["frozen"] == "LIVE" else o["frozen"]
    ran = s0["ran"][o["watch"]] if o["frozen"] == "LIVE" else o["ran"]
    return view in ("READY", "STALE") or ran


def classify(dump, labels):
    pin_inits = any(l.get("pinInits") for l in labels)
    pin_shuts = any(l["action"] == "ShutDownOld" for l in labels)
    steps = []
    for pre, _info, post in dump["counterexample"]["action"]:
        s0, s1 = pre[1], post[1]
        took = s1["took"]
        if took == "":
            continue  # a record (InitOutcome, ShutDownOld): no model step
        observed = True
        if took == "SwapStart":
            p = s1["installed"]
            action = ("SwapStart" if not s0["oldPending"][p]
                      else "SwapStartAdmitElapsed" if s0["shuts"][p] == 0 else "SwapStartReleased")
        elif took == "OrphanResolved":
            gone = [o for o in s0["orphans"] if o not in s1["orphans"]]
            o = gone[0]
            action = ("OrphanResolvedWaitElapsed" if s0["oldPending"][o["prev"]] and released(o, s0)
                      else "OrphanResolved")
        elif took in LABEL_ACTIONS:
            action = took
            # A label step consumes its label; a free step of the same name (TrLateNext's ShutdownReturnsLate) does not.
            observed = s1["i"] == s0["i"] + 1
        else:
            action = took  # an SDK (Env) step
            observed = ((took in ("SdkInitOk", "SdkInitFail") and pin_inits)
                        or (took == "SdkShutDownOld" and pin_shuts)
                        or took == "SdkBindFail")  # only enabled at a SwapRollbackUnbound label (no SdkBind recorded)
        steps.append({"i": s1["i"], "action": action, "observed": observed})
    return steps


def one(path, results):
    name = os.path.basename(path)[: -len(".labels.ndjson")]
    labels = [json.loads(l) for l in open(path) if l.strip()]
    res = {"run": name, "labels": len(labels)}
    with tempfile.TemporaryDirectory(prefix="zof-tlc-") as tmp:
        out, to = tlc(path, SPEC, "Trace.cfg", "Trace.tla", os.path.join(tmp, "m0"))
        res["verdict"], res["detail"] = verdict(out, to)
        if res["verdict"] != "ACCEPTED":
            with open(os.path.join(results, name + ".tlc.log"), "w") as f:
                f.write(out)
        else:
            dump = os.path.join(tmp, "behaviour.json")
            out, to = tlc(path, COV, "TraceCov.cfg", "TraceCov.tla", os.path.join(tmp, "m1"),
                          ("-dumpTrace", "json", dump))
            if os.path.exists(dump):
                res["steps"] = classify(json.load(open(dump)), labels)
            else:
                res["steps"] = None
                res["coverage_error"] = verdict(out, to)
            base = open(os.path.join(COV, "TraceCov.cfg")).read()
            res["witness"] = {}
            for inv in (WITNESSES if len(labels) <= WITNESS_MAX_LABELS else []):
                cfg = os.path.join(tmp, f"w-{inv}.cfg")
                with open(cfg, "w") as f:
                    f.write(base.replace("NEXT CovNext", f"NEXT CovNext{inv}"))
                out, to = tlc(path, COV, cfg, "TraceCov.tla", os.path.join(tmp, f"m-{inv}"), timeout=WITNESS_TIMEOUT)
                if "Invariant CovNotDone is violated" in out:
                    res["witness"][inv] = "kept"  # some accepting behaviour keeps the invariant throughout
                elif "No error has been found" in out:
                    res["witness"][inv] = "broken"  # every accepting behaviour breaks it
                else:
                    res["witness"][inv] = "TIMEOUT" if to else "TOOL"
    with open(os.path.join(results, name + ".json"), "w") as f:
        json.dump(res, f, indent=1)
    return res


def main():
    traces, results = sys.argv[1], sys.argv[2]
    jobs = int(sys.argv[3]) if len(sys.argv) > 3 else max(1, (os.cpu_count() or 2) - 2)
    os.makedirs(results, exist_ok=True)
    files = sorted(os.path.join(traces, f) for f in os.listdir(traces) if f.endswith(".labels.ndjson"))
    rows = []
    with concurrent.futures.ThreadPoolExecutor(jobs) as pool:
        futures = [pool.submit(one, p, results) for p in files]
        for future in concurrent.futures.as_completed(futures):
            res = future.result()
            broken = ",".join(k for k, v in (res.get("witness") or {}).items() if v == "broken")
            rows.append((res["run"], res["labels"], res["verdict"], res["detail"], broken))
            print(f"{res['verdict']:<9} {res['run']} ({res['labels']} labels) {res['detail']}"
                  + (f" BREAKS {broken}" if broken else ""), flush=True)
    with open(os.path.join(results, "summary.tsv"), "w") as f:
        f.write("run\tlabels\tverdict\tdetail\tinvariants broken by every accepting behaviour\n")
        for r in sorted(rows):
            f.write("\t".join(map(str, r)) + "\n")
    counts = {}
    for r in rows:
        counts[r[2]] = counts.get(r[2], 0) + 1
    print("verdicts:", counts)


if __name__ == "__main__":
    main()
