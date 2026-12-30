#!/usr/bin/env bash
# The trace harness of the deferred and file-backed providers, from the repository root:
#
#   bash formal/specular/extras/harness/run.sh
#
# 1. apply.sh instruments DeferredProvider and HoconProvider in the source tree and adds the recorder and the scenarios.
# 2. The build compiles them and runs the scenarios (TraceSpec, OlderPropertiesSpec). Each writes what every JVM thread
#    recorded; merge.py makes one <scenario>.ndjson of that.
# 3. The new traces replace all of out/traces/*.ndjson. If a scenario fails, out/traces/ stays as it is.
# 4. coverage.py checks every trace against spec/Trace.tla, counts the actions they cover and writes out/trace-coverage.md.
# When it ends, however it ends, clean.sh takes the instrumentation out of the source tree again.
#
# Environment:
#   ZOF_SOURCE     the source tree (default: this repository)
#   ZOF_JAVA_HOME  the JDK 21 to build and run with (default: JAVA_HOME if it is one, else the first under ~/.sdkman)
#   RUN_TIMEOUT    seconds for the build and the scenarios together (default: 1800)
#   KEEP_APPLIED   1: leave the source tree instrumented, for work on the harness. harness/clean.sh undoes it
#   TLA_JARS       the folder with tla2tools.jar and CommunityModules-deps.jar (required)
#   JOBS           see harness/tlc.py
#
# Everything it writes goes to formal/specular/extras/out/ (git-ignored).
set -euo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
OUT="$(cd "$HARNESS/.." && pwd)"
: "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
export TLA_JARS
export ZOF_SOURCE="${ZOF_SOURCE:-$(cd "$HARNESS/../../../.." && pwd)}"

jdk21() {
  local home
  for home in "${ZOF_JAVA_HOME:-}" "${JAVA_HOME:-}" "$HOME"/.sdkman/candidates/java/21*; do
    if [ -x "$home/bin/java" ] && "$home/bin/java" -version 2>&1 | grep -q 'version "21'; then
      echo "$home"
      return
    fi
  done
  echo "no JDK 21 found: set ZOF_JAVA_HOME" >&2
  return 1
}
JAVA_HOME="$(jdk21)"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"

within() { # within SECONDS COMMAND...: under timeout(1), if there is one
  local limit
  limit="$(command -v timeout || command -v gtimeout || true)"
  if [ -n "$limit" ]; then "$limit" "$@"; else "${@:2}"; fi
}

WORK="$(mktemp -d "${TMPDIR:-/tmp}/extras-traces.XXXXXX")"
mkdir "$WORK/raw" "$WORK/traces"
finish() {
  [ "${KEEP_APPLIED:-0}" = 1 ] || bash "$HARNESS/clean.sh"
  rm -r "$WORK"
}
trap finish EXIT

echo "== apply"
bash "$HARNESS/apply.sh"

echo "== build and run, JDK $JAVA_HOME"
# The second spec has a JVM of its own, in which Typesafe Config says what it loads: see OlderPropertiesSpec.
SPECS=zio.openfeature.extras.trace
(cd "$ZOF_SOURCE" && ZOF_TRACE_RAW="$WORK/raw" within "${RUN_TIMEOUT:-1800}" \
  sbt -java-home "$JAVA_HOME" -batch -Dsbt.server.autostart=false -Dsbt.supershell=false -Dsbt.color=false \
  "extras/testOnly $SPECS.TraceSpec" \
  'set extras / Test / javaOptions += "-Dconfig.trace=loads"' \
  "extras/testOnly $SPECS.OlderPropertiesSpec")

echo "== collect"
python3 "$HARNESS/merge.py" "$WORK/raw" "$WORK/traces"
mkdir -p "$OUT/out/traces"
rm -f "$OUT"/out/traces/*.ndjson
cp "$WORK"/traces/*.ndjson "$OUT/out/traces/"
wc -l "$OUT"/out/traces/*.ndjson

echo "== check and count"
python3 "$HARNESS/coverage.py"
