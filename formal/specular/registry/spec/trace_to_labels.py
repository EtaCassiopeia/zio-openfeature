"""Turn one recorded registry run (ndjson of probe points, tagged per instance) into the labels file Trace.tla reads.

Usage: python3 -I trace_to_labels.py <run.ndjson> <out.labels.ndjson>

The labels are the harness's trace_labels_ext.py's (the adopted trace_labels.py, extended in Round 1), with the run's
constants on every label, as trace_labels.labels returns them (validate.py strips them before its own TLC run; Trace.tla reads them for
the per-trace bounds).  A run the model does not cover gets trace_labels.py's reason on stderr and exit status 2, as
validate.py counts it "not modelled".
"""
import json
import os
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # write no bytecode beside the harness or the supplied labeler
sys.path[:0] = [os.path.join(here, "..", "harness")]

# The harness's labeler extension (Round 1, changelog.md): the supplied trace_labels.py plus the labels the widened
# Registry.tla takes.
from trace_labels_ext import labels, read  # noqa: E402


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    out = labels(read(sys.argv[1]))
    if isinstance(out, str):
        print(f"not modelled: {out}", file=sys.stderr)
        sys.exit(2)
    with open(sys.argv[2], "w") as f:
        for a in out:
            f.write(json.dumps(a) + "\n")
    print(f"{len(out)} labels -> {sys.argv[2]}")


if __name__ == "__main__":
    main()
