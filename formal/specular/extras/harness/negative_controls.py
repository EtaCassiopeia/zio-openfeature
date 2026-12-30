"""Does Trace.tla really compare every field? Changes one field of one record of an accepted trace: the copy has to be rejected.

  negative_controls.py [TRACES]   (default: ../out/traces; environment as for tlc.py)

For each field of each event it tries one record, and up to three from other traces if the wrong value is accepted: the wrong
record can happen to be possible in one trace. The original traces are not touched.
Exit code 1: a field of which no wrong value was rejected, unless UNCHECKED says why.
"""
import glob
import json
import os
import sys
import tempfile

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import coverage  # noqa: E402
import tlc  # noqa: E402

# What a field can say, apart from booleans, numbers and configs.
SDK = ["NOT_READY", "READY", "ERROR", "FATAL"]
CELL = ["NotStarted", "Constructing", "Active", "Shutdown"]
STOPS = ["returns", "throws", "blocks"]
VALUES = {
    "cell": CELL, "answer": ["notReady", "delegate", "fatal"], "hooks": ["delegate", "empty"], "outcome": ["ok", "fatal", "error"],
    "result": ["took", "refused", "noop"], "code": ["VALUE", "TYPE_MISMATCH", "GENERAL", "FLAG_NOT_FOUND"],
    "c": ["value", "absent", "null", "retyped", "scalarParent", "badBlock", "broken"],
    "ch": ["x", "y"], "to": ["x", "y", "none"], "holder": ["x", "y", "none"], "domain": ["a", "b"],
    "call": ["getState", "isDomainScoped", "track", "getProviderHooks", "getEvaluation"],
    ("ShutdownSwap", "was"): CELL,
    ("StartDelegate", "mode"): ["returns", "throws", "untilReleased", "untilShutdown"],
    ("TeardownStart", "mode"): STOPS, ("ShutdownDelegateStart", "mode"): STOPS,
    ("StoreStateReady", "state"): ["READY", "ERROR"], ("StoreStateError", "state"): ["READY", "ERROR"], ("SawState", "state"): ["READY", "ERROR"],
}

UNCHECKED = {
    ("Read", "call"): "the five methods read the cell in the same way, so the model takes the same step for each",
}


def wrong(record, field, records):
    """Another value that the field could have, or None."""
    v = record[field]
    if isinstance(v, bool):
        return not v
    if isinstance(v, int):
        return v + 1
    if isinstance(v, dict):
        return {**v, "fv": v["fv"] + 1}
    if field == "manager":
        return record["tid"] if v == "shared" else "shared"
    if field == "thread":  # another call that was made
        return next((r["tid"] for r in records if r["event"] in ("Claim", "ShutdownSwap") and r["tid"] != v), None)
    if record["event"] == "DetachRelease" and field == "holder":  # any other channel may hold the delegate by then
        return record["ch"]
    known = VALUES.get((record["event"], field)) or VALUES.get(field) or (SDK if field == "state" else None)
    if known is None or v not in known:
        sys.exit(f"negative_controls.py does not know what {record['event']}.{field} = {v} could be instead")
    return known[(known.index(v) + 1) % len(known)]


def main():
    folder = sys.argv[1] if len(sys.argv) > 1 else f"{tlc.OUT}/out/traces"
    paths = sorted(glob.glob(f"{folder}/*.ndjson"), key=lambda p: (bool(coverage.FREE.match(os.path.basename(p))), p))
    lines = {}
    for p in paths:
        with open(p) as f:
            lines[p] = [json.loads(line) for line in f]

    def candidates(event, field):
        """(trace, line, wrong value), one for each trace that has the field."""
        for p in paths:
            for i, r in enumerate(lines[p]):
                value = wrong(r, field, lines[p][1:]) if r.get("event") == event else None
                if value is not None:
                    yield p, i, value
                    break

    def rejected(job):
        (event, field), (p, i, value) = job
        with tempfile.NamedTemporaryFile("w", prefix="control-", suffix=".ndjson") as copy:
            copy.writelines(json.dumps({**r, field: value} if j == i else r) + "\n" for j, r in enumerate(lines[p]))
            copy.flush()
            verdict = tlc.check(copy.name)
        if not verdict.accepted and not verdict.message.startswith("rejected"):
            sys.exit(f"{event}.{field}: {verdict.message}")
        if verdict.accepted:
            print(f"accepted: {event}.{field} = {value} instead of {lines[p][i][field]}, {os.path.basename(p)} line {i + 1}")
        return not verdict.accepted

    left = {(event, field): candidates(event, field) for event, names in coverage.compared_fields().items() for field in sorted(names)}
    fields, copies = len(left), 0
    for _ in range(4):
        jobs = [(key, found) for key, more in left.items() if (found := next(more, None))]
        caught = {key for (key, _), was_rejected in zip(jobs, tlc.each(rejected, jobs)) if was_rejected}
        left = {key: more for key, more in left.items() if key not in caught}
        copies += len(jobs)
    print(f"{fields - len(left)} of {fields} fields caught a wrong value, with {copies} altered copies")
    for key in left:
        name = ".".join(key)
        print(f"known: no wrong {name} is rejected: {UNCHECKED[key]}" if key in UNCHECKED else f"PROBLEM: no wrong {name} was rejected")
    return 1 if set(left) - set(UNCHECKED) else 0


if __name__ == "__main__":
    sys.exit(main())
