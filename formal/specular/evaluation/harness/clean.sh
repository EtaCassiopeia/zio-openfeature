#!/usr/bin/env bash
# Undo harness/apply.sh: remove the files it copied into the source tree, and only those (never a tracked file).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
dest="$src/testkit/src/test/scala-3/zio/openfeature/testkit"
for f in "$here"/src/*.scala; do
  target="$dest/$(basename "$f")"
  if [ -e "$target" ]; then
    if git -C "$src" ls-files --error-unmatch "$target" >/dev/null 2>&1; then
      echo "clean.sh: $target is tracked by git; leaving it" >&2
    else
      rm -f "$target" && echo "removed ${target#$src/}"
    fi
  fi
done
