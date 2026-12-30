#!/usr/bin/env bash
# Takes the instrumentation out again: reverts the patch and deletes exactly the files that apply.sh copied. Anything
# else in the working tree stays as it is, and so does anything that was edited there since apply.sh.
set -euo pipefail
harness="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source="${SOURCE:-$harness/../../../..}"
module="$source/optimizely"
patch="$harness/patches/instrumentation.patch"

if git -C "$source" apply --reverse --check "$patch" 2>/dev/null; then
  git -C "$source" apply --reverse "$patch"
elif ! git -C "$source" apply --check "$patch" 2>/dev/null; then
  echo "clean.sh: the instrumented files were edited since apply.sh. Keep the edits with harness/patches/update.sh," >&2
  echo "clean.sh: or drop them with git, then run this again. Nothing was changed." >&2
  exit 1
fi

kept=0
while read -r file; do
  copy="$module/src/$file"
  [ -f "$copy" ] || continue
  if ! cmp -s "$harness/src/$file" "$copy"; then
    echo "clean.sh: kept $copy, which differs from harness/src/${file#./}" >&2
    kept=1
    continue
  fi
  rm "$copy"
  # Directories that apply.sh made and that are empty now.
  directory="$(dirname "$file")"
  while [ "$directory" != . ] && rmdir "$module/src/$directory" 2>/dev/null; do
    directory="$(dirname "$directory")"
  done
done < <(cd "$harness/src" && find . -type f)
[ "$kept" = 0 ] || exit 1
echo "clean.sh: the instrumentation is out of $module"
