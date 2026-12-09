"""Turn recorded registry runs (probe points, one ndjson line each) into the labels files spec/Trace.tla reads.

Usage: python3 harness/convert.py <raw dir> <traces dir> [--prefix P]

Each <raw dir>/<run>.ndjson becomes <traces dir>/<P><run>.labels.ndjson: the labels of harness/trace_labels_ext.py (the
supplied trace_labels.py extended in spec validation Round 1, spec/changelog.md), with the run's constants on every
label (spec/trace_to_labels.py does the same for one file). A run the model does not cover gets the labeler's reason
instead, and no labels file. Prints one tab-separated line per run:

    <run> <tab> <raw path> <tab> labels | not modelled: <reason> | error: <what>

The extension imports the supplied labeler from formal/registry unchanged; no bytecode is written beside either.
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.dirname(HERE)
sys.dont_write_bytecode = True
sys.path[:0] = [HERE]

from trace_labels_ext import labels, read  # noqa: E402


def convert(raw, traces, prefix=""):
    os.makedirs(traces, exist_ok=True)
    rows = []
    for name in sorted(f for f in os.listdir(raw) if f.endswith(".ndjson") and not f.endswith(".labels.ndjson")):
        run = name[: -len(".ndjson")]
        path = os.path.join(raw, name)
        try:
            out = labels(read(path))
        except (ValueError, KeyError, json.JSONDecodeError) as e:
            rows.append((run, path, f"error: {e}"))
            continue
        if isinstance(out, str):
            rows.append((run, path, f"not modelled: {out}"))
            continue
        with open(os.path.join(traces, f"{prefix}{run}.labels.ndjson"), "w") as f:
            for a in out:
                f.write(json.dumps(a) + "\n")
        rows.append((run, path, "labels"))
    return rows


def main():
    args = sys.argv[1:]
    prefix = ""
    if "--prefix" in args:
        k = args.index("--prefix")
        prefix = args[k + 1]
        del args[k : k + 2]
    if len(args) != 2:
        sys.exit(__doc__)
    for run, path, what in convert(args[0], args[1], prefix):
        print(f"{prefix}{run}\t{os.path.relpath(path, OUT)}\t{what}")


if __name__ == "__main__":
    main()
