#!/usr/bin/env bash
# Copies harness/src into the tests of the source tree. It only adds files: main code and the build stay as they are.
# Change the files here and apply again, because a change made to the copies would be overwritten.
#
#   bash formal/specular/circuitbreaker/harness/apply.sh [source tree]       the default is this repository
set -euo pipefail

HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="$(cd "${1:-$HARNESS/../../../..}" && pwd)"
TESTS="$SOURCE/extras/src/test/scala"
[ -d "$TESTS" ] || { echo "There is no $TESTS" >&2; exit 1; }

cd "$HARNESS/src"
find . -name '*.scala' | sort | while read -r file; do
  mkdir -p "$TESTS/$(dirname "$file")"
  cp "$file" "$TESTS/$file"
  echo "applied extras/src/test/scala/${file#./}"
done
