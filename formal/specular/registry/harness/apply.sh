#!/usr/bin/env bash
# Apply the harness to the source tree (default: this repository): copy the scenario spec in harness/src/ into core's
# test sources, beside the specs it reuses (SharedApiFixtures, RegistryRecording). No main code changes: the scenarios
# reuse LifecycleProbe, TraceProbe and RegistryRecording as they are. Idempotent. Undo with harness/clean.sh.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
dest="$src/core/src/test/scala/zio/openfeature"
[ -d "$dest" ] || { echo "apply.sh: no core test sources at $dest" >&2; exit 1; }
for f in "$here"/src/*.scala; do
  cp "$f" "$dest/$(basename "$f")"
  echo "applied $(basename "$f") -> ${dest#$src/}"
done
