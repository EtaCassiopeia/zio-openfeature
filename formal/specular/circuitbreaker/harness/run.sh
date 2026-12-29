#!/usr/bin/env bash
# Records the traces: applies the harness, builds, runs BreakerTraceSpec and lists what it has recorded, with line counts.
#
#   bash formal/specular/circuitbreaker/harness/run.sh              every scenario
#   bash formal/specular/circuitbreaker/harness/run.sh takeover     those whose name or note contains this
#
# A scenario that passes writes out/traces/<scenario>.ndjson (git-ignored). One that fails leaves no trace. The exit status is not 0 then, nor
# when no scenario has that name.
# Then: python3 formal/specular/circuitbreaker/harness/trace_coverage.py
set -euo pipefail

HARNESS="$(cd "$(dirname "$0")" && pwd)"
SOURCE="$(cd "$HARNESS/../../../.." && pwd)"
mkdir -p "$HARNESS/../out/traces"
TRACES="$(cd "$HARNESS/../out/traces" && pwd)"

# The guidance names JDK 21: the one in BREAKER_JDK, or SDKMAN's, or else the java that is on the PATH.
JDK="${BREAKER_JDK:-$(ls -d "$HOME"/.sdkman/candidates/java/21.* 2>/dev/null | tail -1 || true)}"
if [ -n "$JDK" ]; then
  export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
fi
java -version 2>&1 | head -1

bash "$HARNESS/apply.sh" "$SOURCE"

SPEC="zio.openfeature.extras.BreakerTraceSpec"
if [ $# -gt 0 ]; then SPEC="$SPEC -- -t \"$1\""; fi

STARTED="$(mktemp)"
trap 'rm -f "$STARTED"' EXIT

# The forked test JVM, and the JVMs it starts, inherit the variable, so the build needs no setting for it.
cd "$SOURCE"
STATUS=0
ZOF_BREAKER_TRACES="$TRACES" sbt -Dsbt.color=false -Dsbt.supershell=false "extras/testOnly $SPEC" </dev/null || STATUS=$?

echo
cd "$TRACES"
if [ -z "$(find . -name '*.ndjson' -newer "$STARTED")" ]; then
  echo "Nothing was recorded." >&2
  exit 1
fi
find . -name '*.ndjson' -newer "$STARTED" -exec wc -l {} + | sort -k2
exit "$STATUS"
