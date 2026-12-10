#!/usr/bin/env python3
"""Validate converted traces against spec/Trace.tla and record each accepted trace's explanation.

For every out/traces/<run>.ndjson:
  1. spec/Trace.cfg (JSON=<file>, one worker): ACCEPTED ("No error has been found"), REJECTED (the postcondition
     TraceMatched prints how far the labels matched), UNKNOWN_LABEL, TIMEOUT or TOOL (anything else, e.g. a parse
     error or an invariant of TraceInvariants violated).
  2. Accepted only: harness/coverage/TraceCov.cfg, the same search with each step tagged by the base.tla actions it is
     an instance of (TraceCov.tla), the full match reported as a violation of CovNotDone, and -dumpTrace json: the
     accepting behaviour TLC finds first (BFS, a shortest one).
  3. Accepted only, per finding invariant (FINDINGS): TraceCov's End_<Inv> (some full match ends in a state Inv
     rejects) and, where an explanation can break Inv, Keep_<Inv> (no full match keeps Inv in every state: the run
     forces the finding).

Writes out/validation/<run>.json (verdict, detail, the explanation's steps) and, when a run is not accepted,
out/validation/<run>.tlc.log.

Then, over every accepted trace in out/traces/ (forced-action phase): for each base.tla action some explanation takes,
the first trace (fewest states first) that forces it, by harness/coverage/TraceCovWithout.tla: no behaviour that
avoids the action consumes every label.  Writes out/validation/forced.json.  harness/coverage.py reads these.

usage: validate_traces.py [-j N] [TRACE.ndjson ...]     (default: every out/traces/*.ndjson; run from anywhere)
       validate_traces.py [-j N] --forced-only          (the forced-action phase alone, over the existing results)
env:   TLA_JARS  directory holding tla2tools.jar and CommunityModules-deps.jar (required)
"""
import argparse
import concurrent.futures as cf
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SPEC = ROOT / "spec"
COV = HERE / "coverage"
WORK = ROOT / "out"  # git-ignored: traces/ and validation/
OUT = WORK / "validation"
if not os.environ.get("TLA_JARS"):
    sys.exit("validate_traces.py: set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar")
LIB = Path(os.environ["TLA_JARS"])
CP = f"{LIB / 'tla2tools.jar'}:{LIB / 'CommunityModules-deps.jar'}"
TIMEOUT = int(os.environ.get("TRACE_TLC_TIMEOUT", "1800"))


def tlc(trace, cwd, cfg, module, meta, extra=()):
    cmd = ["java", "-XX:+UseParallelGC", "-Xmx2G", f"-DTLA-Library={SPEC}", "-cp", CP, "tlc2.TLC",
           "-workers", "1", "-noGenerateSpecTE", "-metadir", str(meta), *extra, "-config", cfg, module]
    try:
        p = subprocess.run(cmd, cwd=cwd, env={**os.environ, "JSON": str(trace)}, capture_output=True, text=True,
                           timeout=TIMEOUT)
        return p.stdout + p.stderr, False
    except subprocess.TimeoutExpired as e:
        out = e.stdout.decode(errors="replace") if isinstance(e.stdout, bytes) else (e.stdout or "")
        return out, True


def verdict(out, timed_out):
    if "TRACE: unknown label" in out:
        return "UNKNOWN_LABEL", next((l for l in out.splitlines() if "unknown label" in l), "")[:300]
    if "Model checking completed. No error has been found." in out:
        return "ACCEPTED", ""
    m = re.search(r'TRACE REJECTED: labels matched", (\d+), "of", (\d+), "; next label", "([^"]*)"', out)
    if m:
        return "REJECTED", f"matched {m.group(1)} of {m.group(2)}; next label {m.group(3)}"
    if timed_out:
        return "TIMEOUT", f"no verdict within {TIMEOUT}s"
    return "TOOL", next((l for l in out.splitlines() if "Error" in l or "error" in l), "")[:300]


def states(out):
    m = re.search(r"(\d+) distinct states found", out)
    return int(m.group(1)) if m else None


def explanation(dump, labels):
    """The accepting behaviour's steps: the label each consumed (if any), its tags, the invariants broken after it."""
    steps = []
    for pre, _info, post in dump["counterexample"]["action"]:
        s0, s1 = pre[1], post[1]
        consumed = s1["l"] == s0["l"] + 1
        steps.append({
            "l": s0["l"],
            "label": labels[s0["l"] - 1]["action"] if consumed else None,
            "took": sorted(s1["took"]),
            "broke": sorted(s1["broke"]),
        })
    final = dump["counterexample"]["action"][-1][2][1] if dump["counterexample"]["action"] else None
    end = None
    if final is not None:
        end = {k: final[k] for k in ("status", "inst", "lpc", "gate", "nameRef", "brk", "swDone", "dropB", "skipInit",
                                     "lostW", "strag", "oldCycW", "fatalOf") if k in final}
        slot = final["slot"]
        end["slotState"] = "NOT_READY" if slot == 0 else final["mst"][slot - 1] if isinstance(final["mst"], list) \
            else final["mst"][str(slot)]
        end["broke"] = sorted(final["broke"])
    return steps, end


# The findings' invariants (base.tla:739-767) and the ledger rows they stand for; see TraceCov.tla's End_/Keep_.
FINDINGS = {
    "NoDropWhileBound": "D-1", "NoStragglerAfterSwitch": "D-2", "SwitchCarriesNoOldState": "D-3",
    "BreakerAgrees": "D-4", "NoStaleFatal": "D-5", "StatusFollowsSlotWhenQuiet": "D-6", "InitNotSkipped": "D-7",
    "NoOldCycleWrite": "D-8", "NoLostWrite": "S7 (observation)",
}


def cov_cfg(tmp, name, init_next_inv):
    """TraceCov.cfg's constants with another NEXT / INVARIANT."""
    base = (COV / "TraceCov.cfg").read_text()
    head = base[: base.index("INIT")]
    cfg = Path(tmp) / f"{name}.cfg"
    cfg.write_text(head + init_next_inv + "\nVIEW TraceView\nCHECK_DEADLOCK FALSE\n")
    return str(cfg)


def finding_checks(path, tmp, broken_in_explanation):
    """For each finding invariant: does some full match end in a state it rejects (end), and does every full match
    break it somewhere (forced)?  The Keep run is made only when an explanation can break it at all."""
    checks = {}
    for inv in FINDINGS:
        cfg = cov_cfg(tmp, f"end-{inv}", f"INIT CovInit\nNEXT CovNext\nINVARIANT End_{inv}")
        out, to = tlc(path, COV, cfg, "TraceCov.tla", Path(tmp) / f"me-{inv}")
        if f"Invariant End_{inv} is violated" in out:
            end = True
        elif "Model checking completed. No error has been found." in out:
            end = False
        else:
            checks[inv] = {"error": verdict(out, to)[1] or "no verdict"}
            continue
        forced = False
        if end or inv in broken_in_explanation:
            cfg = cov_cfg(tmp, f"keep-{inv}", f"INIT CovInit\nNEXT Keep_{inv}\nINVARIANT CovNotDone")
            out, to = tlc(path, COV, cfg, "TraceCov.tla", Path(tmp) / f"mk-{inv}")
            if "Invariant CovNotDone is violated" in out:
                forced = False
            elif "Model checking completed. No error has been found." in out:
                forced = True
            else:
                checks[inv] = {"end": end, "error": verdict(out, to)[1] or "no verdict"}
                continue
        checks[inv] = {"end": end, "forced": forced}
    return checks


def one(path):
    run = path.stem
    labels = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
    res = {"run": run, "trace": f"traces/{path.name}", "labels": len(labels)}
    with tempfile.TemporaryDirectory(prefix="zof-lane-tlc-") as tmp:
        out, to = tlc(path, SPEC, "Trace.cfg", "Trace.tla", Path(tmp) / "m0")
        res["verdict"], res["detail"] = verdict(out, to)
        res["states"] = states(out)
        if res["verdict"] != "ACCEPTED":
            (OUT / f"{run}.tlc.log").write_text(out)
        else:
            stale = OUT / f"{run}.tlc.log"
            if stale.exists():
                stale.unlink()
            dump = Path(tmp) / "behaviour.json"
            cout, cto = tlc(path, COV, "TraceCov.cfg", "TraceCov.tla", Path(tmp) / "m1", ("-dumpTrace", "json", str(dump)))
            if "CovNotDone is violated" in cout and dump.exists():
                res["steps"], res["end"] = explanation(json.loads(dump.read_text()), labels)
                broken = {b for s in res["steps"] for b in s["broke"]}
                res["findings"] = finding_checks(path, tmp, broken)
            else:
                res["coverage_error"] = verdict(cout, cto)[1] or "TraceCov found no full match"
                (OUT / f"{run}.cov.log").write_text(cout)
    (OUT / f"{run}.json").write_text(json.dumps(res, indent=1) + "\n")
    return res


MAX_TRIES = 6  # traces tried per action in the forced-action phase


def forces(run, action):
    """True when every behaviour that consumes all of run's labels takes `action`; None when TLC gave no verdict."""
    path = WORK / "traces" / f"{run}.ndjson"
    with tempfile.TemporaryDirectory(prefix="zof-lane-forced-") as tmp:
        cfg = cov_cfg(tmp, "without",
                      f'CONSTANT\n    Forbidden = "{action}"\nINIT CovInit\nNEXT NextWithout\nINVARIANT CovNotDone')
        out, _ = tlc(path, COV, cfg, "TraceCovWithout.tla", Path(tmp) / "m")
    if "Invariant CovNotDone is violated" in out:
        return False
    if "Model checking completed. No error has been found." in out:
        return True
    return None


def forced_phase(jobs):
    """For each base action some accepted explanation takes: the first trace, fewest states first, that forces it."""
    results = []
    for f in sorted(OUT.glob("*.json")):
        if f.name == "forced.json":
            continue
        res = json.loads(f.read_text())
        if res.get("verdict") == "ACCEPTED" and "steps" in res and (WORK / res["trace"]).exists():
            results.append(res)
    candidates = {}
    for res in sorted(results, key=lambda r: (r.get("states") or 0, r["run"])):
        for action in sorted({t for s in res["steps"] for t in s["took"] if "." not in t} - {"LibSkipOp"}):
            candidates.setdefault(action, []).append(res["run"])

    def settle(action):
        tried, errors = [], []
        for run in candidates[action][:MAX_TRIES]:
            verdict = forces(run, action)
            tried.append(run)
            if verdict:
                return action, {"forced_by": run, "tried": tried, "explanations": len(candidates[action])}
            if verdict is None:
                errors.append(run)
        return action, {"forced_by": None, "tried": tried, "errors": errors,
                        "explanations": len(candidates[action])}

    forced = {}
    with cf.ThreadPoolExecutor(max_workers=jobs) as pool:
        for action, res in pool.map(settle, sorted(candidates)):
            forced[action] = res
            print(f"{'FORCED' if res['forced_by'] else 'NOT FORCED':11} {action:20} "
                  f"{res['forced_by'] or ', '.join(res['tried'])}")
    (OUT / "forced.json").write_text(json.dumps(forced, indent=1, sort_keys=True) + "\n")
    return forced


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-j", type=int, default=max(1, (os.cpu_count() or 2) // 2))
    ap.add_argument("--forced-only", action="store_true")
    ap.add_argument("traces", nargs="*")
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    if args.forced_only:
        forced_phase(args.j)
        return 0
    paths = [Path(t).resolve() for t in args.traces] or sorted((WORK / "traces").glob("*.ndjson"))
    tally = {}
    with cf.ThreadPoolExecutor(max_workers=args.j) as pool:
        for res in pool.map(one, paths):
            tally[res["verdict"]] = tally.get(res["verdict"], 0) + 1
            note = res["detail"] or res.get("coverage_error", "")
            print(f"{res['verdict']:13} {res['run']} ({res['labels']} labels, {res['states']} states) {note}")
    print("totals: " + ", ".join(f"{k} {v}" for k, v in sorted(tally.items())))
    forced_phase(args.j)
    return 0 if set(tally) <= {"ACCEPTED"} else 1


if __name__ == "__main__":
    sys.exit(main())
