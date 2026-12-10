#!/usr/bin/env bash
# Undo harness/apply.sh: remove the scenario specs it copied into the source tree, and only those (never a file git
# tracks).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}  # default: the repository this harness lives in
remove() {
  local from=$1 dest=$2
  for f in "$from"/*.scala; do
    target="$dest/$(basename "$f")"
    [ -e "$target" ] || continue
    if git -C "$src" ls-files --error-unmatch "$target" >/dev/null 2>&1; then
      echo "clean.sh: $target is tracked by git; leaving it" >&2
    else
      rm -f "$target" && echo "removed ${target#$src/}"
    fi
  done
  rmdir "$dest" 2>/dev/null || true
}
remove "$here/src/testkit" "$src/testkit/src/test/scala/zio/openfeature/testkit"
remove "$here/src/simulation" "$src/simulation/src/test/scala/zio/openfeature/extras"
