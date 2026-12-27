#!/usr/bin/env bash
# Apply the harness to the artifact: copy the trace recorder and the scenario spec (harness/src/*.scala) into the
# testkit's Scala 3 test sources. No main code changes: the recorder is the library's own EvaluationProbe extension
# point (FeatureFlagsFactories.build's evaluationProbe), the hooks are user hooks, the provider is the testkit's.
# Idempotent. Undo with harness/clean.sh.
#   ZOF_SOURCE  the source tree (default: this repository)
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
dest="$src/testkit/src/test/scala-3/zio/openfeature/testkit"
[ -d "$dest" ] || { echo "apply.sh: no testkit Scala 3 test sources at $dest" >&2; exit 1; }
for f in "$here"/src/*.scala; do
  cp "$f" "$dest/$(basename "$f")"
  echo "applied $(basename "$f") -> ${dest#$src/}"
done
