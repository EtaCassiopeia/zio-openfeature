#!/usr/bin/env bash
# Takes out what harness/apply.sh has put into the source tree, and the directories that leaves empty.
#
# Environment: ZOF_SOURCE, the source tree (default: this repository).
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"
cd "$HARNESS/src"
find . -type f -name '*.scala' | sed 's|^\./||' | while read -r f; do
  if git -C "$SOURCE" ls-files --error-unmatch "$f" >/dev/null 2>&1; then
    echo "$f is a file of the project; leaving it" >&2
    continue
  fi
  rm -f "$SOURCE/$f"
  echo "removed $f"
done
find . -depth -type d ! -name . | sed 's|^\./||' | while read -r d; do
  rmdir "$SOURCE/$d" 2>/dev/null || true # not empty: the project's own files are in it
done
