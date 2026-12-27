#!/usr/bin/env python3
"""Checks the traces against spec/Trace.tla and counts which actions of spec/base.tla they cover.

  python3 -I harness/coverage.py            the traces in out/traces/ (from formal/specular/multiprovider)
  python3 -I harness/coverage.py <folder>   those in another folder

Only traces that Trace.tla accepts in full count. An action is

  covered      if it writes fields that the records carry, a record shows each of them change, and the trace is
               rejected at that record once the change is taken out of it
  event only   if it writes none of these fields: its record is all there is to see
  not covered  if no trace has a record of it, or if the recorder can only deduce that it has happened (DEDUCED)
  excluded     if it has no code in the chain, the SDK or the JDK (EXCLUDED)

For each row of the defect ledger it also checks that the runs named in PATHS took the bug's path: the property that the
bug breaks no longer holds at their end, in every behaviour of the model that matches the run.

Exits with 1 if a trace is rejected, if a check fails, or if the first line of trace-coverage.md or a status in its table
of actions is not what was counted.
Needs java; TLA_JARS as in spec/trace-fixtures/check.py.
"""
import glob
import json
import os
import re
import sys
import tempfile
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from itertools import combinations

HARNESS = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.dirname(HARNESS)
sys.path.insert(0, f"{OUT}/spec/trace-fixtures")
sys.dont_write_bytecode = True  # leave no __pycache__ in spec/
from check import name, verdict, violated  # noqa: E402

# Each of TLC's runs here is so short that compiling its code well costs more than it saves.
os.environ.setdefault("JAVA_TOOL_OPTIONS", "-XX:TieredStopAtLevel=1")

# Something outside the chain, the SDK and the JDK lets a member's channel go (instrumentation-spec.md, 2.5).
EXCLUDED = {"OtherRelease"}

# Steps that call nothing: a flag that needs no work, and the loop goes on. The recorder writes these records when the
# loop comes to its next call without having asked for this position.
DEDUCED = {"InitKeep", "InitUndoSkip", "ShutSkip"}

# Records with another name than their action.
ACTION_OF = {"InitInterrupt": "InitInterrupted"}

# The variables of base.tla that the records carry, and their fields: exact, or followed by a position or a member.
FIELD_OF = {
    "chainState": "state", "running": "running", "shutDown": "shutDown", "childStates": "child",
    "attachedTo": "attached", "channel": "holder", "up": "up", "captured": "captured",
}

# The records at the start of a call that can block, and those at its end.
ENDS = {
    "InitCall": {"InitReturn", "InitThrow"}, "ShutCall": {"ShutReturn", "ShutAbsorbed"},
    "MemberInitEnter": {"MemberInitReturn", "MemberInitThrow", "CancelledInitReturn", "CancelledInitThrow"},
    "MemberShutEnter": {"MemberShutReturn", "MemberShutThrow"},
    "EvalCapture": {"EvalFinally"}, "EvalDirect": {"EvalReturn"}, "EvalAsk": {"EvalAnswer"},
}

# Which run takes the path of which row, and what the model finds at its end.
PATHS = {
    "D-1": [("d1-members-start", "NotReadyAfterShutdown"), ("d1-before-final", "NotReadyAfterShutdown"),
            ("d1-hangs-until-shutdown", "NotReadyAfterShutdown")],
    "D-2": [("d1-members-start", "MemberNotLeftUp"), ("d2-one-fails", "MemberNotLeftUp"),
            ("init-interrupted", "MemberNotLeftUp")],
    "D-3": [("d3-pool1", "NoInitAfterShutdown")],
    "D-4": [("d4-before-reset", "ReinitShutsDownAgain"), ("d4-first-use", "ShutDownOncePerInit")],
    "D-5": [("d5-attaching", "AttachmentHeldOrReleased"), ("d5-reemits", "NoReemitAfterShutdown")],
    "D-6": [("d6-second-call", "ShutdownReturnsAfterMembers")],
    "D-7": [("d7-swapped", "LastEventMatchesState"), ("d7-two-members", "LastEventMatchesState")],
    "D-8": [("d8-during-init", "MemberStatusFollowsEvents")],
    "D-9": [("d9-cross-cycle", "NoCrossCycleEvent"), ("d9-after-shutdown", "NoCrossCycleEvent")],
    "D-10": [("d10-late-delivery", "NoDeliveryAfterShutdown"), ("d10-next-cycle", "LastEventMatchesState")],
    "D-19": [("d19-new-cycle", "NoOldShutdownOnNewCycle"), ("d19-new-cycle", "AttachedWhileRunning"),
             ("d19-member-going-down", "NoOldShutdownOnNewCycle"), ("d19-member-going-down", "ReadyMeansMembersUp")],
    # The brief expects these two to break nothing.
    "Scenario 5": [("shutdown-interrupted", "none")],
    "MC-11": [("evaluation-across-cycles", "none")],
}


def actions():
    """The actions of Next in base.tla, in the order of the file, with the variables each of them writes."""
    with open(f"{OUT}/spec/base.tla") as f:
        text = re.sub(r"\\\*.*", "", f.read())
    parts = re.split(r"^(\w+)(?:\([^)]*\))? *==", text, flags=re.M)[1:]
    body = dict(zip(parts[::2], parts[1::2]))

    def used(definition):
        return [word for word in dict.fromkeys(re.findall(r"\w+", body[definition])) if word in body]

    def writes(definition):
        direct = set(re.findall(r"\b(\w+)'", body[definition]))
        return direct.union(*(writes(other) for other in used(definition)))

    def steps(definition):
        for other in used(definition):
            if other.endswith("Step"):
                yield from steps(other)
            elif writes(other):
                yield other

    found = set(steps("Next"))
    return {action: writes(action) for action in body if action in found}


def changes(records):
    """(index, action, variable, field, value before) for every field of a record that its action has changed."""
    last = records[0]
    captured = defaultdict(lambda: "none")  # by thread
    for k, record in enumerate(records):
        action = ACTION_OF.get(record["point"], record["point"])
        for variable, stem in FIELD_OF.items():
            for field, value in record.items():
                if re.fullmatch(rf"{stem}\d*", field):
                    before = captured[record["by"]] if stem == "captured" else last.get(field, value)
                    if before != value:
                        yield k, action, variable, field, before
        captured[record["by"]] = record.get("captured", captured[record["by"]])
        last = record


def overlaps(records):
    """For each two calls on different threads, whether they overlap."""
    running, calls = defaultdict(list), []
    for k, record in enumerate(records):
        here = running[record["by"]]
        if record["point"] in ENDS:
            here.append((k, record["point"]))
        elif here and record["point"] in ENDS[here[-1][1]]:
            calls.append((record["by"], here.pop()[0], k))
    return [a[1] < b[2] and b[1] < a[2] for a, b in combinations(calls, 2) if a[0] != b[0]]


def without_change(records, k, field, before):
    """The verdict on a run whose record `k` says that its step has not changed `field`."""
    with tempfile.TemporaryDirectory() as folder:
        with open(f"{folder}/altered.ndjson", "w") as f:
            f.writelines(json.dumps({**r, field: before} if i == k else r) + "\n" for i, r in enumerate(records))
        return verdict(f"{folder}/altered.ndjson")


def written_down():
    """The statuses and the first line of trace-coverage.md."""
    with open(f"{HARNESS}/trace-coverage.md") as f:
        first, *rest = f.read().splitlines()
    table = "\n".join(rest).split("## Actions")[1].split("\n## ")[0]
    return dict(re.findall(r"^\| `?(\w+)`? \| ([a-z ]+) \|", table, re.M)), first


def main(folder):
    logs = sorted(glob.glob(f"{folder}/*.ndjson"))
    problems = []
    with ThreadPoolExecutor(max(2, (os.cpu_count() or 4) // 2)) as pool:
        runs = {}
        for log, result in zip(logs, pool.map(verdict, logs)):
            if result == "accepted":
                with open(log) as f:
                    runs[name(log)] = [json.loads(line) for line in f]
            else:
                problems.append(f"{name(log)}: {result}")
        print(f"{len(runs)} of {len(logs)} traces accepted")
        pairs = [overlaps(records) for records in runs.values()]
        together, all_pairs = sum(map(sum, pairs)), sum(map(len, pairs))
        print(f"{together} of {all_pairs} pairs of calls on different threads overlap, in {sum(map(any, pairs))} traces")

        seen = defaultdict(set)  # by action, the runs with a record of it
        code = defaultdict(set)  # by action, the lines of code its records came from
        shown = {}  # by action and variable, a record that shows the change
        for run, records in runs.items():
            for record in records:
                action = ACTION_OF.get(record["point"], record["point"])
                seen[action].add(run)
                code[action].add(record.get("code", "-"))
            for k, action, variable, field, before in changes(records):
                shown.setdefault((action, variable), (run, k, field, before))

        model = actions()
        status = {}
        compared = {action: sorted(writes & FIELD_OF.keys()) for action, writes in model.items()}
        for action in model:
            if action in EXCLUDED:
                status[action] = "excluded"
            elif action in DEDUCED or not seen[action]:
                status[action] = "not covered"
            else:
                status[action] = "covered" if compared[action] else "event only"

        expected = [(a, v) for a in model if status[a] == "covered" for v in compared[a]]
        for action, variable in expected:
            if (action, variable) not in shown:
                problems.append(f"{action}: no record shows it change {variable}")
        controls = [(pair, *shown[pair]) for pair in expected if pair in shown]
        verdicts = pool.map(lambda c: without_change(runs[c[1]], *c[2:]), controls)
        for (pair, run, k, field, _), result in zip(controls, verdicts):
            if result != f"rejected at line {k + 1}":
                problems.append(f"{pair[0]}: {run} without its change of {field} at line {k + 1} is {result}")
        print(f"{len(controls)} controls: a trace without one of the changes that a covered action makes is rejected there")

        taken = sorted({run for path in PATHS.values() for run, _ in path})
        broken = dict(zip(taken, pool.map(lambda run: violated(f"{folder}/{run}.ndjson").split(", "), taken)))
        for row, path in PATHS.items():
            for run, rule in path:
                if rule not in broken[run]:
                    problems.append(f"{row}: {run} should end with {rule}, but it is: {', '.join(broken[run])}")

    print("\nAction, status, traces with a record, the code its records came from")
    for action in model:
        fields = f" ({', '.join(compared[action])})" if status[action] == "covered" else ""
        print(f"  {action:20} {status[action] + fields:42} {len(seen[action]):3}  {', '.join(sorted(code[action]))}")
    print("\nWhat the model finds at the end of the runs that take a bug's path")
    for row, path in PATHS.items():
        for run in dict.fromkeys(run for run, _ in path):
            print(f"  {row:10} {run}: {', '.join(broken[run])}")

    counted = [a for a in model if status[a] != "excluded"]
    covered = [a for a in counted if status[a] in ("covered", "event only")]
    full = [a for a in counted if status[a] == "covered"]
    share = 100 * len(covered) / len(counted)
    line = f"Real coverage: {len(covered)}/{len(counted)} ({share:.1f}%); {len(full)}/{len(counted)} without event-only actions"
    line += "" if share >= 90 else " - below the 90% target"
    print(f"\n{line}")

    documented, first = written_down()
    if first != line:
        problems.append(f"trace-coverage.md starts with: {first}")
    for action in {**model, **documented}:
        if status.get(action) != documented.get(action):
            problems.append(f"trace-coverage.md: {action} is {documented.get(action)}, counted {status.get(action)}")
    for problem in problems:
        print(f"PROBLEM  {problem}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else f"{OUT}/out/traces"))
