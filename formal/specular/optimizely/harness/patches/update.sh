#!/usr/bin/env bash
# Writes instrumentation.patch again after an edit of the three instrumented files in the private copy. Run it while the
# copy is instrumented (KEEP=1 or apply.sh). Harness files are edited in harness/src instead; apply.sh copies them.
set -euo pipefail
patches="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source="${SOURCE:-$patches/../../../../..}"

new="$(git -C "$source" diff --no-color --no-ext-diff -- \
  optimizely/src/main/java/com/optimizely/ab/ObservingOptimizelyHttpClient.java \
  optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala \
  optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyProvider.scala)"
[ -n "$new" ] || {
  echo "update.sh: the three files carry no instrumentation; the patch stays as it is" >&2
  exit 1
}
printf '%s\n' "$new" > "$patches/instrumentation.patch"
git -C "$source" rev-parse HEAD > "$patches/BASE"
echo "update.sh: wrote $patches/instrumentation.patch"
