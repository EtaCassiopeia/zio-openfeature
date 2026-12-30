"""Puts the records of each run together: one trace for one scenario.

  merge.py RAW OUT

  RAW/<scenario>/config.json       the run's settings
  RAW/<scenario>/thread-<n>.ndjson what one JVM thread recorded, with the readings of System.nanoTime() as they were
  OUT/<scenario>.ndjson            the trace, in the format of spec/instrumentation-spec.md, Section 1

Nothing is added, dropped or changed but this:
  - the records of one logical thread (tid) are put into the order of its steps;
  - a Bind ends when the start it belongs to makes its first record, if that is before setProvider() returned;
  - the readings become dense ranks, equal readings equal ranks. "ns" keeps them, counted from the run's first one;
  - a call that has no name of its own is recorded as <prefix>@<JVM thread>.<n>, and is numbered here: s1, s2, h1, ...
"""
import glob
import json
import os
import sys


def records(folder):
    for path in glob.glob(f"{glob.escape(folder)}/thread-*.ndjson"):
        with open(path) as f:
            yield from (json.loads(line) for line in f)


def numbered(rows):
    """The names of the calls that have none, in the order in which the calls began."""
    names, used = {}, {}
    for r in rows:
        prefix, at, _ = r["tid"].partition("@")
        if at and r["tid"] not in names:
            used[prefix] = used.get(prefix, 0) + 1
            names[r["tid"]] = f"{prefix}{used[prefix]}"
    clash = set(names.values()) & {r["tid"] for r in rows}
    if clash:
        sys.exit(f"these names are taken: {clash}")
    return names


def merge(folder):
    rows = sorted(records(folder), key=lambda r: (r["start"], r["emitted"], r["index"]))
    if not rows:
        sys.exit(f"{folder}: no records")
    last = {}
    for r in rows:
        before = last.get(r["tid"])
        if before and before["event"] == "Bind":
            before["end"] = max(before["start"], min(before["end"], r["start"]))
        if r["event"] == "Bind" and before:
            sys.exit(f"{folder}: {r['tid']} did something before it was bound: {before}")
        last[r["tid"]] = r

    names = numbered(rows)
    readings = sorted({t for r in rows for t in (r["start"], r["end"])})
    rank = {t: n for n, t in enumerate(readings, 1)}
    with open(f"{folder}/config.json") as f:
        yield {"tag": "config", **json.load(f)}
    for r in rows:
        fields = {k: names.get(v, v) if k == "thread" else v for k, v in r["fields"].items()}
        yield {"tag": "trace", "event": r["event"], "tid": names.get(r["tid"], r["tid"]),
               "start": rank[r["start"]], "end": rank[r["end"]], **fields,
               "ns": f"{r['start'] - readings[0]}-{r['end'] - readings[0]}"}


def main():
    raw, out = sys.argv[1:]
    scenarios = sorted(os.listdir(raw))
    if not scenarios:
        sys.exit(f"{raw}: no runs")
    for scenario in scenarios:
        lines = [json.dumps(line, separators=(",", ":")) for line in merge(f"{raw}/{scenario}")]
        with open(f"{out}/{scenario}.ndjson", "w") as f:
            f.write("\n".join(lines) + "\n")
    print(f"{len(scenarios)} traces")


if __name__ == "__main__":
    main()
