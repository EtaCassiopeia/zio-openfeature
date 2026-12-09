#!/usr/bin/env bash
# Undo harness/apply.sh: restore the replaced test files from git and remove the added ones.
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"  # default: the repository this harness lives in
cd "$HARNESS/src"
find . -type f -name '*.scala' | while read -r f; do
  f="${f#./}"
  if git -C "$SOURCE" ls-files --error-unmatch "$f" >/dev/null 2>&1; then
    git -C "$SOURCE" checkout -- "$f"
    echo "restored $f"
  else
    rm -f "$SOURCE/$f"
    echo "removed $f"
  fi
done
