#!/usr/bin/env python3
"""Checks every trace against spec/Trace.tla and counts the actions of spec/base.tla that the accepted ones cover.

  python3 -I formal/specular/caching/harness/coverage.py [folder]    the traces in out/traces/, or those in another folder

An action is
  covered      if an accepted trace has its record, and the code shows something of what it writes (COMPARED)
  event only   if the code has nothing for what it writes: its record is all there is to see
  not covered  if no accepted trace has its record
  excluded     if it has no code (EXCLUDED)

It also checks that each row of PATHS was reached: the trace has these steps in this order, and every order in which
Trace.tla accepts it breaks exactly these Scenario invariants of base.tla.  What the other traces break it only lists:
most of them are runs with nothing held, in which a finding may happen by itself.

Exits with 1 if a trace is not accepted, if a row was not reached, if an action writes a variable that this file does not
account for, or if trace-coverage.md says anything else than what was counted.  Settings: harness/tlc.py.
"""
import glob
import json
import os
import re
import sys
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from itertools import combinations

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from tlc import HARNESS, JOBS, OUT, check  # noqa: E402

EXCLUDED = {
    "Change",  # the delegate's configuration changes, outside the wrapper, zio-cache and the SDK
    "Expire",  # time passes
    "Done",    # bookkeeping: the behaviour has ended
}

# For each action, the variables it writes that the code has, and the fields that are read there and compared with them.
# `X.field` is a field of the next record X, on the same thread if there is one.  negative_controls.py alters each.
COMPARED = {
    "DelegateEmit": {"em": ["kind", "says"]},
    "EvReceive": {},
    "EvBump": {"epoch": ["from", "upto"]},
    "EvClear": {"map": ["Entry.is"]},
    "EvEnqueue": {"laneQ": ["accepted", "Queue.queue"]},
    "LaneSend": {"sent": ["n", "kind"], "laneQ": ["n"]},
    "CStart": {"ck": ["gen", "upto"]},
    "CGet": {"map": ["saw"], "joined": ["of"], "got": ["of"]},
    "CExpired": {"map": ["removed"]},
    "CEval": {"got": ["res", "pv", "by"], "ran": ["EvalEnd.ran"]},
    "CWrite": {"map": ["res", "pv", "by", "was"], "promise": ["CAwait.res", "CAwait.pv", "CAwait.by"]},
    "CAwait": {"got": ["res", "pv", "by"]},
    "CTail": {"map": ["drops", "was"]},
    "CInterrupted": {"map": ["was"], "got": ["EvalEnd.res"]},
    "CRetry": {"map": ["was"]},
    "CRetryEval": {"got": ["res", "pv", "by"], "ran": ["EvalEnd.ran"]},
    "Evict": {"map": ["gen", "was"]},
    "DirectBump": {"epoch": ["from", "upto"]},
    "DirectClear": {"map": ["Entry.is"]},
    "StopEnter": {"shutdownRan": ["first", "ran"], "attached": ["released"]},
    "StopLaneClose": {"laneOpen": ["open"]},
    "StopDrain": {},
    "StopBump": {"epoch": ["from", "upto"]},
    "StopClear": {"map": ["Entry.is"]},
    "StopDelegateEnter": {},
    "StopDelegateReturn": {"dshut": ["down"]},
    "StopSuper": {},
    "InitAttach": {"attached": ["refused", "took"]},
    "InitDelegateEnter": {},
    "InitDelegateReturn": {"dinit": ["ready"]},
}
# Which step a thread, a callback or the delegate's own call has got to.  The record itself says so.
POSITIONS = {"cpc", "dpc", "spc", "ipc", "em", "dinit", "dshut"}
GHOSTS = {"received", "sentLate", "top", "invalidatedAt", "dropped", "floor", "newest", "late", "initLate", "dcov", "scov"}

# The Scenarios of the brief and the MC rows of its ledger: (trace, the invariants it breaks, steps on its trigger path).
PATHS = {
    "Scenario 1": [
        ("expired-read-race", "", ["e2 CGet saw=old of=e1", "e3 CExpired removed=true", "e3 CWrite",
                                   "e2 CExpired removed=false", "e2 CGet saw=complete of=e3"]),
        ("expiry-and-invalidation", "", ["d1 DirectBump", "e2 CExpired removed=true", "e2 CGet saw=absent",
                                         "d1 DirectClear", "e2 CWrite was=absent"]),
        ("evicted-pending", "", ["e1 CEval", "cache Evict was=pending/e1", "e2 CGet saw=absent",
                                 "e1 CWrite was=complete/e2", "e4 CTail by=e1"]),
        ("evicted-complete", "", ["cache Evict was=complete/e1", "e3 CWrite res=soft", "cache Evict was=complete/e3",
                                  "e3 CTail drops=true was=absent"]),
    ],
    "Scenario 2": [
        ("joined-failure", "", ["e2 CGet saw=pending of=e1", "e1 CWrite res=fail", "e2 CTail res=fail drops=true",
                                "e2 CRetry", "e2 CRetryEval res=ok"]),
    ],
    "Scenario 3": [
        ("events", "", ["em1 EvClear", "lane LaneSend n=1 kind=config", "e2 CGet saw=absent", "e2 EvalEnd pv=1",
                        "lane LaneSend n=2 kind=ready", "lane LaneSend n=3 kind=error", "lane LaneSend n=4 kind=stale",
                        "s1 StopDrain"]),
        ("overlapping-callbacks", "", ["em1 EvReceive", "em2 EvReceive", "em2 EvEnqueue", "em1 EvEnqueue",
                                       "em3 EvBump", "em4 EvBump", "em4 EvClear", "em3 EvClear"]),
        ("event-after-close", "", ["em2 EvReceive", "s1 StopLaneClose", "em2 EvEnqueue accepted=false",
                                   "delegate EmitDropped"]),
        ("event-after-close", "", ["s1 StopEnter released=true", "em3 EvReceive", "em3 EvEnqueue accepted=false"]),
    ],
    "Scenario 4": [
        ("lookup-across-shutdown", "", ["e1 CEval", "d1 DirectClear", "s1 StopClear", "e1 CWrite was=absent"]),
        ("lookup-across-shutdown", "", ["d1 DirectClear", "e2 CEval", "s1 StopClear", "e2 CWrite was=absent"]),
    ],
    "Scenario 5": [
        ("initialized-twice", "", ["s1 StopEnter first=true", "s1 StopEnd", "s2 StopEnter first=false", "s2 StopEnd"]),
    ],
    "Scenario 6": [
        ("initialized-twice", "", ["i2 InitAttach took=false", "s1 StopEnd", "i3 InitAttach refused=true"]),
    ],
    "D-1": [
        ("interrupted-joiner", "SingleFlight CachedReadsNeverGoBack",
         ["e2 CGet saw=pending of=e1", "e2 CInterrupted was=pending/e1", "e3 CGet saw=absent", "e4 CTail pv=1 by=e3",
          "e1 CWrite was=complete/e3", "e5 CTail pv=0 by=e1"]),
        ("breaker-timeout", "SingleFlight",
         ["e2 CGet saw=pending of=e1", "e2 CInterrupted was=pending/e1", "e3 CGet saw=absent", "e1 CWrite was=complete/e3"]),
    ],
    "D-2": [
        ("shared-default", "SingleFlight CachedReadsNeverGoBack",
         ["e2 CAwait res=soft by=e1", "e3 CGet saw=absent", "e2 CTail drops=true was=pending/e3", "e4 CGet saw=absent",
          "e5 CTail pv=1 by=e4", "e3 CWrite was=complete/e4", "e6 CTail pv=0 by=e3"]),
        ("shared-failure", "SingleFlight",
         ["e2 CAwait res=fail by=e1", "e2 CTail drops=true was=pending/e3", "e4 CGet saw=absent",
          "e2 CRetry was=pending/e4", "e5 CGet saw=absent"]),
    ],
    "D-3": [
        ("second-shutdown", "ShutdownWaits NothingReemittedAfterShutdown",
         ["s1 StopEnter first=true", "s2 StopEnter first=false", "s2 StopEnd", "lane LaneSend n=2 kind=error",
          "s1 StopDelegateEnter", "s1 StopEnd"]),
    ],
    "D-4": [
        ("late-init", "NoInitAfterShutdown",
         ["i1 InitAttach took=true", "s1 StopDelegateReturn down=true", "s1 StopEnd",
          "i1 InitDelegateEnter ready=false down=true", "i1 InitDelegateReturn ready=true", "i1 InitEnd refused=false"]),
    ],
    "D-5": [
        ("cached-across-shutdown", "NoCacheAcrossShutdown",
         ["s1 StopClear", "e1 CWrite", "s1 StopEnd", "e2 CStart", "e2 CGet saw=complete of=e1"]),
    ],
}


def name(path):
    return os.path.basename(path).removesuffix(".ndjson")


def read(path):
    """The run's settings, and its records."""
    with open(path) as f:
        lines = [json.loads(line) for line in f]
    settings = next((line for line in lines if line["tag"] == "config"), {})
    return settings, [line for line in lines if line["tag"] == "trace"]


def text(value):
    """How PATHS writes a field: an entry of the map is `absent`, or its state and whose it is."""
    if isinstance(value, dict):
        return value["st"] if value["of"] == "none" else f"{value['st']}/{value['of']}"
    return str(value).lower() if isinstance(value, bool) else str(value)


def missing(records, steps):
    """The first of the steps that the records do not have in this order, or None."""
    rest = iter(records)
    for step in steps:
        tid, event, *fields = step.split()
        wanted = dict(field.split("=") for field in fields)
        if not any(r["tid"] == tid and r["event"] == event and all(text(r[f]) == v for f, v in wanted.items())
                   for r in rest):
            return step
    return None


def actions():
    """The actions of Next in base.tla, in the order of the file, with the variables each of them writes."""
    with open(f"{OUT}/spec/base.tla") as f:
        code = re.sub(r"\\\*.*|\(\*.*?\*\)", "", f.read())
    parts = re.split(r"^(\w+)(?:\([^)]*\))? *==", code, flags=re.M)[1:]
    body = dict(zip(parts[::2], parts[1::2]))

    def used(definition):
        return [word for word in dict.fromkeys(re.findall(r"\w+", body[definition])) if word in body]

    def writes(definition):
        return set(re.findall(r"\b(\w+)'", body[definition])).union(*(writes(other) for other in used(definition)))

    def steps(definition):
        for other in used(definition):
            if other.endswith("Step"):
                yield from steps(other)
            elif writes(other) or other == "Done":
                yield other

    found = set(steps("Next"))
    return {action: writes(action) for action in body if action in found}


def overlaps(records):
    """For each two logical threads, whether they ran at the same time."""
    spans = {}
    for r in records:
        first, _ = spans.get(r["tid"], (r["start"], 0))
        spans[r["tid"]] = (first, r["end"])
    calls = [span for tid, span in spans.items() if tid not in ("probe", "cache", "lane", "delegate")]
    return [a[0] < b[1] and b[0] < a[1] for a, b in combinations(calls, 2)]


def documented():
    """The first line of trace-coverage.md, the status of each action, and the text of each row of the paths."""
    with open(f"{HARNESS}/trace-coverage.md") as f:
        first, rest = f.read().split("\n", 1)
    section = {part.split("\n", 1)[0]: part for part in rest.split("\n## ")}
    status = dict(re.findall(r"^\| `?(\w+)`? \| ([a-z ]+) \|", section["Actions"], re.M))
    return first, status, dict(re.findall(r"^\| ([\w -]+) \|(.*)$", section["Bug-Relevant Paths"], re.M))


def main(folder):
    traces = sorted(glob.glob(f"{folder}/*.ndjson"))
    problems, accepted, broken = [], {}, {}
    with ThreadPoolExecutor(JOBS) as pool:
        for trace, (verdict, orders) in zip(traces, pool.map(check, traces)):
            settings, records = read(trace)
            if verdict != "accepted":
                problems.append(f"{name(trace)}: {verdict}")
            elif not settings.get("full"):
                problems.append(f"{name(trace)}: not a full trace, so its fields may be missing")
            else:
                accepted[name(trace)], broken[name(trace)] = records, orders
    print(f"{len(accepted)} of {len(traces)} traces accepted")
    pairs = {trace: overlaps(records) for trace, records in accepted.items()}
    print(f"{sum(map(sum, pairs.values()))} of {sum(map(len, pairs.values()))} pairs of calls on different threads "
          f"overlap, in {sum(map(any, pairs.values()))} traces")

    model, status, seen = actions(), {}, defaultdict(set)
    for trace, records in accepted.items():
        for record in records:
            seen[record["event"]].add(trace)
    for action, written in model.items():
        if action in EXCLUDED:
            status[action] = "excluded"
            continue
        compared = COMPARED.get(action, {})
        for variable in written - compared.keys() - POSITIONS - GHOSTS:
            problems.append(f"{action} writes {variable}, and nothing says what it is compared with")
        status[action] = "not covered" if not seen[action] else "covered" if compared else "event only"

    print("\nAction, status, traces with its record")
    for action in model:
        print(f"  {action:19} {status[action]:12} {len(seen[action]):3}")

    print("\nPaths")
    for row, paths in PATHS.items():
        for trace, invariants, steps in paths:
            if trace not in accepted:
                problems.append(f"{row}: no accepted trace {trace}")
                continue
            step, orders = missing(accepted[trace], steps), broken[trace]
            if step:
                problems.append(f"{row}: {trace} does not get to `{step}`")
            if orders != {frozenset(invariants.split())}:
                problems.append(f"{row}: {trace} should break {{{invariants}}}, but breaks {sorted(map(sorted, orders))}")
            print(f"  {row:10} {trace:24} breaks {invariants or 'none'}")

    print("\nOther traces")
    for trace in sorted(accepted.keys() - {trace for paths in PATHS.values() for trace, _, _ in paths}):
        orders = sorted(" ".join(sorted(order)) or "none" for order in broken[trace])
        print(f"  {trace:24} breaks {', or in another order '.join(orders)}")

    counted = [action for action in model if status[action] != "excluded"]
    covered = [action for action in counted if status[action] in ("covered", "event only")]
    full = [action for action in counted if status[action] == "covered"]
    share = 100 * len(covered) / len(counted)
    line = f"Real coverage: {len(covered)}/{len(counted)} ({share:.1f}%)"
    line += f"; {len(full)}/{len(counted)} without event-only actions" if len(full) < len(covered) else ""
    line += "" if share >= 90 else " - below the 90% target"
    print(f"\n{line}")

    first, stated, rows = documented()
    if first != line:
        problems.append(f"trace-coverage.md starts with: {first}")
    for action in {**model, **stated}:
        if status.get(action) != stated.get(action):
            problems.append(f"trace-coverage.md: {action} is {stated.get(action)}, counted {status.get(action)}")
    for row, paths in PATHS.items():
        for trace, _, _ in paths:
            if f"traces/{trace}.ndjson" not in rows.get(row, ""):
                problems.append(f"trace-coverage.md: {row} does not name traces/{trace}.ndjson")
    for problem in problems:
        print(f"PROBLEM  {problem}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else f"{OUT}/out/traces"))
