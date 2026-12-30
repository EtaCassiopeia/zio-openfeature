#!/usr/bin/env bash
# Takes out of the source tree what apply.sh puts there, file by file, and nothing else.
#
#   bash formal/specular/circuitbreaker/harness/clean.sh [source tree]       the default is this repository
set -euo pipefail

HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="$(cd "${1:-$HARNESS/../../../..}" && pwd)"
TESTS="$SOURCE/extras/src/test/scala"

cd "$HARNESS/src"
find . -name '*.scala' | sort | while read -r file; do
  rm -f "$TESTS/$file"
  echo "removed extras/src/test/scala/${file#./}"
done
# The directories the project does not have itself. rmdir leaves one that is not empty.
find . -mindepth 1 -type d | sort -r | while read -r dir; do
  rmdir "$TESTS/$dir" 2>/dev/null || true
done
