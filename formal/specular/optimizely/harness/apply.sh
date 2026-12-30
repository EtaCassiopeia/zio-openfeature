#!/usr/bin/env bash
# Instruments the private copy of zio-openfeature: copies src/ into the optimizely module and applies the patch to its
# three source files. Running it twice changes nothing. Undo: clean.sh.
#
# SOURCE names the copy (default: this repository).
set -euo pipefail
harness="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source="${SOURCE:-$harness/../../../..}"
module="$source/optimizely"
patch="$harness/patches/instrumentation.patch"

[ -f "$module/src/main/scala/zio/openfeature/optimizely/OptimizelyFeatureProvider.scala" ] || {
  echo "apply.sh: no optimizely module under $source" >&2
  exit 1
}

if git -C "$source" apply --reverse --check "$patch" 2>/dev/null; then
  echo "apply.sh: the patch is applied already"
elif git -C "$source" apply --check "$patch"; then
  git -C "$source" apply "$patch"
  echo "apply.sh: patched $(grep -c '^diff --git' "$patch") files"
else
  echo "apply.sh: the patch does not fit. The three files differ from the commit in patches/BASE." >&2
  exit 1
fi

# Only files that differ, so that an unchanged tree is not compiled again.
(cd "$harness/src" && find . -type f) | while read -r file; do
  if ! cmp -s "$harness/src/$file" "$module/src/$file"; then
    mkdir -p "$(dirname "$module/src/$file")"
    cp "$harness/src/$file" "$module/src/$file"
  fi
done
echo "apply.sh: $(find "$harness/src" -type f | wc -l | tr -d ' ') harness files are in $module/src"
