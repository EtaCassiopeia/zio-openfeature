#!/usr/bin/env bash
# The multi-provider chain's trace harness, from the repository root:
#
#   bash formal/specular/multiprovider/harness/run.sh
#
# 1. apply.sh puts the test code of harness/src into the source tree.
# 2. The build compiles it and runs the scenarios (MultiProviderTraceSpec), each of which writes <scenario>.ndjson. They
#    run twice, so that they do not depend on the machine: in a JVM that sees four processors, which gives every member
#    a thread of its own in the SDK's pool, and in one that sees a single processor, which only D-3 needs.
# 3. The new traces replace the ones in out/traces/. If a scenario fails, out/traces/ stays as it is.
# 4. clean.sh takes the test code out of the source tree again, whatever has happened before.
# 5. coverage.py checks every trace against spec/Trace.tla and counts the actions they cover.
#
# Environment:
#   ZOF_SOURCE     the source tree (default: this repository)
#   ZOF_JAVA_HOME  the JDK 21 to build and run with (default: JAVA_HOME if it is one, else the first under ~/.sdkman)
#   RUN_TIMEOUT    seconds for the build and the scenarios together (default: 1800)
#   TLA_JARS       the folder with tla2tools.jar and CommunityModules-deps.jar (required)
#
# Everything it writes goes to formal/specular/multiprovider/out/ (git-ignored).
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

RECORDED="$(mktemp -d "${TMPDIR:-/tmp}/chain-traces.XXXXXX")"
trap 'bash "$HARNESS/clean.sh" >/dev/null; rm -f "$RECORDED"/*.ndjson; rmdir "$RECORDED"' EXIT

echo "== apply"
bash "$HARNESS/apply.sh"

echo "== build and run, JDK $JAVA_HOME"
SPEC="testkit/testOnly zio.openfeature.testkit.MultiProviderTraceSpec"
processors() { echo "set testkit / Test / javaOptions += \"-XX:ActiveProcessorCount=$1\""; }
(cd "$ZOF_SOURCE" && ZOF_TRACE_DIR="$RECORDED" within "${RUN_TIMEOUT:-1800}" \
  sbt -java-home "$JAVA_HOME" -batch -Dsbt.server.autostart=false -Dsbt.supershell=false -Dsbt.color=false \
  "$(processors 4)" "$SPEC" "$(processors 1)" "$SPEC")

echo "== collect"
mkdir -p "$OUT/out/traces"
rm -f "$OUT"/out/traces/*.ndjson
cp "$RECORDED"/*.ndjson "$OUT/out/traces/"
wc -l "$OUT"/out/traces/*.ndjson

echo "== check and count"
python3 "$HARNESS/coverage.py"
