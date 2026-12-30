#!/usr/bin/env bash
# Puts the harness into the source tree:
#   1. patches/instrumentation.patch: the records in DeferredProvider.scala and HoconProvider.scala
#   2. every file under src/, to the same path under the source: the recorder (main code) and the scenarios (tests)
# DelegateEventChannel.scala stays as it is. Idempotent; clean.sh takes everything out again.
#
# Environment: ZOF_SOURCE, the source tree (default: this repository).
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"
PATCH="$HARNESS/patches/instrumentation.patch"

if git -C "$SOURCE" apply --reverse --check "$PATCH" 2>/dev/null; then
  echo "instrumentation.patch is applied already"
else
  git -C "$SOURCE" apply "$PATCH"
  echo "applied instrumentation.patch"
fi

cd "$HARNESS/src"
find . -type f -name '*.scala' | sed 's|^\./||' | while read -r f; do
  if git -C "$SOURCE" ls-files --error-unmatch "$f" >/dev/null 2>&1; then
    echo "$f is a file of the project; not overwriting it" >&2
    exit 1
  fi
  mkdir -p "$SOURCE/$(dirname "$f")"
  # Only what has changed, so that the build has less to compile again.
  cmp -s "$f" "$SOURCE/$f" || { cp "$f" "$SOURCE/$f"; echo "copied $f"; }
done
