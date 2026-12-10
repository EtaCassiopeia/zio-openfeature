#!/usr/bin/env bash
# Apply the lane harness to the source tree (default: this repository): copy the scenario specs in harness/src/ into
# test sources. No main code changes: the scenarios reuse LifecycleProbe, TraceProbe and TraceRecording as they are,
# and record their own steps through TraceProbe.environment.
#   src/testkit/*.scala    -> testkit/src/test/scala/zio/openfeature/testkit/    (LaneHarness, LaneScenarioTraceSpec)
#   src/simulation/*.scala -> simulation/src/test/scala/zio/openfeature/extras/ (LaneExtrasTraceSpec: the extras'
#                             package-private breaker clock; simulation's tests see core's, extras' and testkit's)
# Idempotent. Undo with harness/clean.sh. ZOF_SOURCE overrides the source tree.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
copy() {
  local from=$1 dest=$2
  mkdir -p "$dest"
  for f in "$from"/*.scala; do
    cp "$f" "$dest/$(basename "$f")"
    echo "applied $(basename "$f") -> ${dest#$src/}"
  done
}
[ -d "$src/testkit/src/test/scala/zio/openfeature/testkit" ] || { echo "apply.sh: no testkit test sources under $src" >&2; exit 1; }
[ -d "$src/simulation/src/test/scala" ] || { echo "apply.sh: no simulation test sources under $src" >&2; exit 1; }
copy "$here/src/testkit" "$src/testkit/src/test/scala/zio/openfeature/testkit"
copy "$here/src/simulation" "$src/simulation/src/test/scala/zio/openfeature/extras"
