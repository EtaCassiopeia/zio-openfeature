#!/usr/bin/env bash
# Undo harness/apply.sh: remove the scenario specs it copied into the target source, and only those (a file git tracks
# is left alone).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
dest="$src/core/src/test/scala/zio/openfeature"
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
