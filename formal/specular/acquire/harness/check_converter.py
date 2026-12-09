"""Check that spec/trace_labels_ext.py only adds to the supplied converter (formal/acquire/trace_labels.py).

Usage: python3 harness/check_converter.py [<trace dirs or files>...]
       (default: out/traces/ and the supplied fixtures formal/acquire/traces/accept and reject)

Every run falls into one of these classes:
  - The run has none of the extension's points or lines: both converters must give identical labels.
  - The run has extension points, but one instance and no split rejection: dropping the extension's labels, its step
    fields (stack, retired) and End's fresh-fallback fields from the extended labels must give the supplied labels.
    The one exception is ApiShutdownElapsed, the extension's refinement of FixRelease2 at ScopeClose: it is read as
    FixRelease2.
  - The run is not comparable, which is reported but not failed. This covers a run with another instance's lines
    (the supplied converter reads those as the run's own), split rejection labels (which the supplied converter
    cannot express), and a run the supplied converter gives a reason for instead of labels.
Exit status 1 when a comparable run differs.
"""
import glob
import os
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(OUT, "spec"))

import trace_labels_ext as ext  # noqa: E402

SPLIT = {"VerifyRejects", "RejectReleased", "TimeoutDuringRelease", "InterruptDuringRelease", "RejectReleasedLate"}


def projected(actions):
    """The extended labels without what only the extension emits."""
    out = []
    for a in actions:
        if a["action"] in ext.NEW_LABELS and a["action"] != "ApiShutdownElapsed":
            continue
        drop = ext.FB_FIELDS if a["action"] == "End" else ext.NEW_FIELDS
        b = {k: v for k, v in a.items() if k not in drop}
        if b["action"] == "ApiShutdownElapsed":
            b["action"] = "FixRelease2"
        out.append(b)
    return out


def classify(records):
    """(class, None) when the run matches or is not comparable; (class, why) when it differs."""
    records = sorted(records, key=lambda r: r["seq"])
    supplied, extended = ext.supplied.labels(records), ext.labels(records)
    if isinstance(supplied, str):
        return f"not comparable: the supplied converter's reason \"{supplied}\"", None
    if not ext._extended(records):
        return "no extension points: identical labels", None if extended == supplied else "labels differ"
    if any("instance" in r for r in records):
        return "not comparable: another instance's lines", None
    if isinstance(extended, str):
        return "extension points, one instance", f"the extension gives a reason: {extended}"
    if SPLIT & {a["action"] for a in extended}:
        return "not comparable: split rejection labels", None
    mine = projected(extended)
    if mine == supplied:
        return "extension points, one instance: identical once projected", None
    first = next((k for k, (x, y) in enumerate(zip(mine, supplied)) if x != y), min(len(mine), len(supplied)))
    return "extension points, one instance", f"label {first + 1} differs: {mine[first:first + 1]} vs {supplied[first:first + 1]}"


def main():
    args = sys.argv[1:] or [os.path.join(OUT, "out", "traces"),
                            os.path.join(OUT, "..", "..", "acquire", "traces", "accept"),
                            os.path.join(OUT, "..", "..", "acquire", "traces", "reject")]
    paths = []
    for arg in args:
        paths += sorted(glob.glob(os.path.join(arg, "*.ndjson"))) if os.path.isdir(arg) else [arg]
    counts, wrong = {}, []
    for path in paths:
        kind, why = classify(ext.read(path))
        counts[kind] = counts.get(kind, 0) + 1
        if why:
            wrong.append(f"DIFFERS {os.path.relpath(path, OUT)}: {why}")
    for kind, n in sorted(counts.items()):
        print(f"{n:4d}  {kind}")
    for line in wrong:
        print(line)
    print(f"{len(paths) - len(wrong)}/{len(paths)} runs: the extension only adds to the supplied labels, or is not comparable")
    sys.exit(1 if wrong else 0)


if __name__ == "__main__":
    main()
