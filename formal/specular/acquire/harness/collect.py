"""Copy recorded fromAcquireAsync runs into out/traces/.

Usage: python3 harness/collect.py --out <traces dir> [--per-shape N] <raw dir>...

Each <raw dir> is a ZOF_TRACE_DIR a run of the traced specs wrote: runs are under its acquire/ directory, one file per
run, named <scenario>-<8 hex>.ndjson by AcquireRecording.recorded. A scenario repeated many times (the 300 rounds of
race-end-of-initialize) mostly repeats itself, so at most N runs (default 3) are kept per scenario and per sequence of
labels spec/trace_labels_ext.py gives it (or per reason it gives for a run the model does not cover). Every distinct
behaviour a scenario showed is kept. The files are copied unchanged; *.ndjson already in <traces dir> are removed first.
The tally goes to out/collected.json.
"""
import argparse
import glob
import json
import os
import re
import shutil
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = os.path.normpath(os.path.join(HERE, "..", "spec"))
sys.path.insert(0, SPEC)

from trace_labels_ext import labels, read  # noqa: E402

RUN_NAME = re.compile(r"^(?P<scenario>.+)-[0-9a-f]{8}\.ndjson$")


def shape(path):
    """The run's labels as a comparable value, or the reason the model does not cover it."""
    try:
        out = labels(read(path))
    except Exception as e:  # a malformed run is kept: validation reports it
        return f"error: {e}"
    if isinstance(out, str) or out is None:
        return f"reason: {out}"
    return json.dumps(out, sort_keys=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True)
    p.add_argument("--per-shape", type=int, default=3)
    p.add_argument("raw", nargs="+")
    args = p.parse_args()

    os.makedirs(args.out, exist_ok=True)
    for old in glob.glob(os.path.join(args.out, "*.ndjson")):
        os.remove(old)

    tally = {}
    seen = {}
    for raw in args.raw:
        for path in sorted(glob.glob(os.path.join(raw, "acquire", "*.ndjson"))):
            m = RUN_NAME.match(os.path.basename(path))
            scenario = m.group("scenario") if m else os.path.basename(path)[:-len(".ndjson")]
            t = tally.setdefault(scenario, {"recorded": 0, "kept": 0, "shapes": 0})
            t["recorded"] += 1
            key = (scenario, shape(path))
            if key not in seen:
                seen[key] = 0
                t["shapes"] += 1
            if seen[key] < args.per_shape:
                seen[key] += 1
                t["kept"] += 1
                shutil.copy2(path, os.path.join(args.out, os.path.basename(path)))

    recorded = sum(t["recorded"] for t in tally.values())
    kept = sum(t["kept"] for t in tally.values())
    summary = {"recorded": recorded, "kept": kept, "per_shape": args.per_shape, "scenarios": tally}
    with open(os.path.join(HERE, "..", "out", "collected.json"), "w") as f:
        json.dump(summary, f, indent=2, sort_keys=True)
    print(f"collected {kept} of {recorded} recorded runs ({len(tally)} scenarios) into {args.out}")
    if recorded == 0:
        print("no recorded run found: was ZOF_TRACE=1 set, and ZOF_TRACE_DIR the directory given here?")
        sys.exit(1)


if __name__ == "__main__":
    main()
