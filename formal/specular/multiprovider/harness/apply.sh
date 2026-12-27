#!/usr/bin/env bash
# Puts the harness into the source tree: every file under harness/src is copied to the same path under the source.
# They are new test files of the testkit module. No file of the project is changed (instrumentation-spec.md: the
# guidance allows no instrumentation in main code). Idempotent; harness/clean.sh takes them out again.
#
# Environment: ZOF_SOURCE, the source tree (default: this repository).
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"
cd "$HARNESS/src"
find . -type f -name '*.scala' | sed 's|^\./||' | while read -r f; do
  if git -C "$SOURCE" ls-files --error-unmatch "$f" >/dev/null 2>&1; then
    echo "$f is a file of the project; not overwriting it" >&2
    exit 1
  fi
  mkdir -p "$SOURCE/$(dirname "$f")"
  cp "$f" "$SOURCE/$f"
  echo "applied $f"
done
