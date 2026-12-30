#!/usr/bin/env bash
# One command: instruments the private copy, builds it, runs the trace scenarios, collects their traces in ../out/traces/, and
# takes the instrumentation out again.
#
#   TLA_JARS=<folder with tla2tools.jar and CommunityModules-deps.jar> bash formal/specular/optimizely/harness/run.sh
#
#   KEEP=1        leave the private copy instrumented
#   ONLY=<text>   run only the scenarios whose name contains the text, for example ONLY=race_
#   TRACES=<dir>  collect the traces there, not in ../out/traces/
#   AUDIT=1       replay the traces afterwards and write ../out/trace-coverage.md (audit.py, needs TLA_JARS)
#
# Everything stays on this machine: the datafile service and the event endpoint are WireMock on the loopback address.
set -euo pipefail
harness="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export SOURCE="${SOURCE:-$(cd "$harness/../../../.." && pwd)}"
traces="${TRACES:-$harness/../out/traces}"
mkdir -p "$traces"
traces="$(cd "$traces" && pwd)"

# The run is specified for JDK 21.
is21() { [ -x "$1/bin/java" ] && "$1/bin/java" -version 2>&1 | grep -q 'version "21'; }
found=
for home in "${JAVA_HOME:-/none}" "$HOME"/.sdkman/candidates/java/21* /usr/lib/jvm/*21*; do
  if is21 "$home"; then
    export JAVA_HOME="$home" PATH="$home/bin:$PATH"
    found=1
    break
  fi
done
[ -n "$found" ] || echo "run.sh: no JDK 21 found, going on with the default one" >&2

finish() {
  status=$?
  if [ "${KEEP:-}" = 1 ]; then
    echo "run.sh: the private copy stays instrumented (KEEP=1); undo with harness/clean.sh"
  else
    bash "$harness/clean.sh" || status=1
  fi
  exit "$status"
}
trap finish EXIT

bash "$harness/apply.sh"

fresh="$(mktemp -d "${TMPDIR:-/tmp}/zof-traces.XXXXXX")"
task="optimizely/testOnly zio.openfeature.optimizely.trace.TraceScenariosSpec"
[ -z "${ONLY:-}" ] || task="$task -- -t $ONLY"
limit=()
if command -v timeout >/dev/null; then limit=(timeout 900); fi
tests=0
(cd "$SOURCE" && ZOF_TRACE_DIR="$fresh" ${limit[@]+"${limit[@]}"} sbt --batch "$task") || tests=$?

# A trace is written only when its run is complete, so every file here is a whole one.
collected=0
for file in "$fresh"/*.ndjson; do
  [ -e "$file" ] || continue
  cp "$file" "$traces/"
  collected=$((collected + 1))
done
echo
echo "run.sh: collected $collected traces in $traces"
(cd "$traces" && find . -name '*.ndjson' -exec wc -l {} + | sort -k2)
if [ -z "${ONLY:-}" ]; then
  for file in "$traces"/*.ndjson; do
    [ -e "$fresh/$(basename "$file")" ] || echo "run.sh: not from this run: $(basename "$file")"
  done
fi

if [ "$tests" -ne 0 ]; then
  echo "run.sh: a scenario failed (sbt exit code $tests), see above" >&2
  exit "$tests"
fi
[ "$collected" -gt 0 ] || {
  echo "run.sh: no traces" >&2
  exit 1
}
[ "${AUDIT:-}" != 1 ] || python3 "$harness/audit.py"
