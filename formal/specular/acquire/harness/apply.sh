#!/usr/bin/env bash
# Apply the test-side additions to the source tree (default: this repository): every file under harness/src is copied to
# the same path under the source tree. Main code is not touched (spec/instrumentation-spec.md: every point already
# exists in LifecycleProbe). Two existing test files are replaced by extended copies, and one spec is added:
#   core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala   endAcquire takes the fresh fallback's observations
#   core/src/test/scala/zio/openfeature/AcquireRecording.scala     probe holds, test-side lines, tagged sibling probes
#   core/src/test/scala/zio/openfeature/AcquireBoundarySpec.scala  the new scenarios (new file)
# Idempotent. Undo with harness/clean.sh.
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"  # default: the repository this harness lives in
cd "$HARNESS/src"
find . -type f -name '*.scala' | while read -r f; do
  mkdir -p "$SOURCE/$(dirname "$f")"
  cp "$f" "$SOURCE/$f"
  echo "applied ${f#./}"
done
