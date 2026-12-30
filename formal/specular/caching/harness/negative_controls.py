#!/usr/bin/env python3
"""Shows that Trace.tla compares what coverage.py says it compares, by changing one fact at a time.

  python3 -I formal/specular/caching/harness/negative_controls.py [folder]    the traces in out/traces/, or those in another folder

For each field that coverage.py counts (COMPARED), and those of GUARDS and CHECKS below, it takes a record of an accepted
trace, gives the field another value, and requires that the trace is rejected.  For each action that is counted by its
event only it takes the record out instead.  Run it when Trace.tla, base.tla or the recorder has changed.  Exits with 1 if
an altered trace is not rejected.  Settings: harness/tlc.py.
"""
import copy
import glob
import json
import os
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from coverage import COMPARED, name, read  # noqa: E402
from tlc import JOBS, OUT, check  # noqa: E402

# Fields that say in which state a step was taken, where the step writes nothing the code has.
GUARDS = {
    "EvReceive": ["kind"], "StopDrain": ["queue"], "StopDelegateEnter": ["down"], "StopSuper": ["down"],
    "InitDelegateEnter": ["ready", "down"], "CTail": ["res", "pv", "by"], "CGet": ["of"],
}
# The records that take no step.
CHECKS = {"Probe": ["gen", "held"], "Channel": ["attached"], "InitEnd": ["refused"], "EvalEnd": ["res", "pv"]}
# A field that means something only on some of an action's records.
ONLY_IF = {
    "says": lambda r: r["kind"] == "config",
    "was": lambda r: r.get("drops", True),
    "of": lambda r: r["saw"] != "absent",
    "pv": lambda r: r.get("res") != "interrupted",
}


def other(record, field):
    """Another value for the field, of its own kind."""
    value = record[field]
    if field == "upto":  # the counter's value lies between two readings: leave no room between them
        return record["from"] if "from" in record else record["gen"] - 1
    if isinstance(value, bool):
        return not value
    if isinstance(value, int):
        return value + 1
    if isinstance(value, list):
        return value + [99]
    if isinstance(value, dict):
        return {"st": "complete", "of": "e1"} if value["st"] == "absent" else {"st": "absent", "of": "none"}
    choices = {"saw": ("absent", "pending"), "res": ("ok", "soft"), "kind": ("error", "ready"), "by": ("e1", "e2"),
               "of": ("e1", "e2")}[field]
    return next(choice for choice in choices if choice != value)


def find(records, action, field):
    """The place of a record with the field: the action's own, or for `X.field` the next X after it."""
    event, _, field = field.rpartition(".")
    for k, record in enumerate(records):
        if record["event"] != action:
            continue
        later = [j for j in range(k + 1, len(records)) if records[j]["event"] == event]
        own = [j for j in later if records[j]["tid"] == record["tid"]]
        at = k if not event else next(iter(own or later), None)
        if at is not None and ONLY_IF.get(field, lambda r: True)(records[at]):
            return at
    return None


def main(folder):
    traces = sorted((read(path) + (name(path),) for path in glob.glob(f"{folder}/*.ndjson")), key=lambda t: len(t[1]))
    wanted = [(action, field) for action, written in COMPARED.items()
              for field in dict.fromkeys([f for fields in written.values() for f in fields] + GUARDS.get(action, []))]
    wanted += [(event, field) for event, fields in CHECKS.items() for field in fields]
    wanted += [(action, None) for action, written in COMPARED.items() if not written]
    controls, problems = {}, []
    for action, field in wanted:
        for settings, records, trace in traces:
            at = find(records, action, field or "event")
            if at is None:
                continue
            altered = copy.deepcopy(records)
            if field is None:
                what = f"{trace} without its {altered.pop(at)['event']} at {records[at]['start']}"
            else:
                last = field.rpartition(".")[2]
                altered[at][last] = other(altered[at], last)
                what = (f"{trace}: {records[at]['event']}.{last} at {records[at]['start']}, "
                        f"{records[at][last]} -> {altered[at][last]}")
            controls.setdefault(what, ([settings] + altered, []))[1].append(f"{action}.{field}" if field else action)
            break
        else:
            problems.append(f"{action}.{field}: no trace has it")

    def verdict(lines):
        with tempfile.NamedTemporaryFile("w", suffix=".ndjson") as f:
            f.writelines(json.dumps(line) + "\n" for line in lines)
            f.flush()
            return check(f.name)[0]

    with ThreadPoolExecutor(JOBS) as pool:
        for (what, (_, shows)), result in zip(controls.items(), pool.map(lambda c: verdict(c[0]), controls.values())):
            print(f"{result:36} {what}   [{', '.join(shows)}]", flush=True)
            if not result.startswith("rejected"):
                problems.append(f"{what}: {result}")
    print(f"\n{len(controls)} altered traces for {len(wanted)} facts, {len(problems)} problems")
    for problem in problems:
        print(f"PROBLEM  {problem}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else f"{OUT}/out/traces"))
