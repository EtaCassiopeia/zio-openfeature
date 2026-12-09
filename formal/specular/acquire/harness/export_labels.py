"""Write each recorded run's labels to a file, for the trace-validation tools (spec/TraceCheck.tla, TraceCheck.cfg).

Usage: python3 harness/export_labels.py [<traces dir>]

spec/Trace.tla reads action labels, not the probe lines a run records. spec/trace_selftest.py converts each run on the
fly; this writes the same labels to disk, one file per run, under <traces dir>/labels/ (out/traces/labels/ by default):
<run>.ndjson holds spec/trace_labels_ext.py's labels for traces/<run>.ndjson, one JSON object per line, unchanged.
A run the model does not cover (the converter gives a reason instead of labels) gets no file; labels/SKIPPED.txt
lists it with the reason. The labels directory is rewritten on every call.
"""
import glob
import json
import os
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(OUT, "spec"))

from trace_labels_ext import labels, read  # noqa: E402


def write_labels(actions, path):
    with open(path, "w") as f:
        for a in actions:
            f.write(json.dumps(a) + "\n")


def main():
    traces = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(OUT, "out", "traces"))
    dest = os.path.join(traces, "labels")
    os.makedirs(dest, exist_ok=True)
    for old in glob.glob(os.path.join(dest, "*")):
        os.remove(old)
    written, skipped = 0, []
    for path in sorted(glob.glob(os.path.join(traces, "*.ndjson"))):
        name = os.path.basename(path)
        out = labels(read(path))
        if isinstance(out, str):
            skipped.append(f"{name}: {out}")
            continue
        write_labels(out, os.path.join(dest, name))
        written += 1
    with open(os.path.join(dest, "SKIPPED.txt"), "w") as f:
        f.write("".join(s + "\n" for s in skipped))
    print(f"labels of {written} runs written to {dest}; {len(skipped)} runs not modelled (SKIPPED.txt)")


if __name__ == "__main__":
    main()
