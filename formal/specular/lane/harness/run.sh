#!/usr/bin/env bash
# The lane harness, end to end, from the repository root:
#
#   bash formal/specular/lane/harness/run.sh          apply the scenarios, record them, convert, validate, count coverage
#   bash formal/specular/lane/harness/run.sh record   apply the scenarios and record them only (out/traces/raw)
#   bash formal/specular/lane/harness/run.sh check    convert, validate and count over the recordings in out/traces/raw
#
# Everything it writes goes to formal/specular/lane/out/ (git-ignored); undo the copy with clean.sh.
#
# Recording runs the two scenario suites with ZOF_TRACE=1: TraceProbe writes one
# out/traces/raw/lane-<scenario>-<id>.ndjson per run. Conversion (harness/convert.py) writes out/traces/<run>.ndjson,
# validation (harness/validate_traces.py) checks each against spec/Trace.tla and writes out/validation/<run>.json, and
# harness/coverage.py writes out/trace-coverage.md (harness/trace-coverage.md is the archived run's).
#
# Environment: TLA_JARS (required unless recording only: the directory holding tla2tools.jar and
# CommunityModules-deps.jar), ZOF_SOURCE (the source tree to record; default this repository), JAVA_HOME (the JDK the
# tests run on; the run used JDK 21). sbt reads SBT_OPTS itself (e.g. -Dsbt.server.autostart=false).
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
out="$(cd "$here/.." && pwd)/out"
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}
mode=${1:-all}

case $mode in
  all | record | check) ;;
  *) echo "usage: bash formal/specular/lane/harness/run.sh [all|record|check]" >&2; exit 2 ;;
esac

if [ "$mode" != record ]; then
  : "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
  export TLA_JARS
fi
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

bound() { # bound SECONDS CMD...: run CMD under timeout(1) when the host has one
  local secs=$1; shift
  if command -v timeout > /dev/null; then timeout "$secs" "$@"
  elif command -v gtimeout > /dev/null; then gtimeout "$secs" "$@"
  else "$@"; fi
}

if [ "$mode" != check ]; then
  bash "$here/apply.sh"
  mkdir -p "$out/traces/raw" "$out/validation"
  find "$out/traces" -maxdepth 2 -name '*.ndjson' -delete
  find "$out/validation" -maxdepth 1 \( -name '*.json' -o -name '*.log' \) -delete
  echo "recording into $out/traces/raw"
  # The suites bound themselves (TestAspect.timeout); the outer bound only catches a wedged build.
  set +e
  (cd "$src" && ZOF_TRACE=1 ZOF_TRACE_DIR="$out/traces/raw" bound 3600 sbt -batch -Dsbt.supershell=false \
    "testkit/testOnly zio.openfeature.testkit.LaneScenarioTraceSpec" \
    "simulation/testOnly zio.openfeature.extras.LaneExtrasTraceSpec") 2>&1 | tee "$out/test-output.log"
  status=${PIPESTATUS[0]}
  set -e
  if [ "$status" -ne 0 ]; then
    echo "the scenario suites failed (exit $status); see $out/test-output.log" >&2
    exit "$status"
  fi
fi

if [ "$mode" != record ]; then
  python3 -I "$here/convert.py"
  if ! python3 -I "$here/validate_traces.py"; then
    echo "some traces were not accepted: out/validation/<run>.tlc.log has TLC's output for each" >&2
  fi
  python3 -I "$here/coverage.py"
  head -1 "$out/trace-coverage.md"
fi

if [ "$mode" = record ]; then
  echo "raw trace line counts:"
  wc -l "$out"/traces/raw/*.ndjson
else
  echo "trace line counts:"
  wc -l "$out"/traces/*.ndjson
fi
