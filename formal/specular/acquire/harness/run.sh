#!/usr/bin/env bash
# The harness for provider acquisition (spec/Trace.tla), one command, from the repository root:
#
#   bash formal/specular/acquire/harness/run.sh          apply, record, collect, check, count coverage
#   bash formal/specular/acquire/harness/run.sh check    only check out/traces/ and count coverage (no build)
#
# Everything it writes goes to formal/specular/acquire/out/ (git-ignored); undo the copy with clean.sh.
#
#  1. harness/apply.sh: the test-side additions (main code is not changed).
#  2. Records runs with ZOF_TRACE=1: the supplied traced specs (AcquireOwnershipSpec, AcquireNoNotReadyWindowSpec, the
#     recording command in formal/acquire/README.md) and the new AcquireBoundarySpec, in a JVM of its own since it uses
#     the process-global OpenFeatureAPI.
#  3. harness/collect.py: copies the recorded runs into out/traces/ (at most 3 per scenario and label sequence).
#  4. spec/trace_selftest.py: the supplied fixtures (formal/acquire/traces) and the label smoke files (expected
#     verdicts), then out/traces/. harness/check_converter.py: the extended converter only adds to the supplied one.
#  5. harness/export_labels.py: each run's labels into out/traces/labels/, the files the trace-validation tools read
#     (spec/TraceCheck.tla, TraceCheck.cfg). harness/check_trace_tool.py: those tools' verdicts are the supplied
#     protocol's, on out/traces/labels/, the supplied fixtures and the label smoke files.
#  6. harness/coverage.py: real coverage into out/coverage.json (harness/trace-coverage.md is the archived run's).
#  7. harness/negative_controls.py: a changed observation in a recorded run is rejected.
#
# Environment: TLA_JARS (required: the directory holding tla2tools.jar and CommunityModules-deps.jar), ZOF_SOURCE (the
# source tree to record; default this repository), JAVA_HOME (the JDK the tests run on; the run used JDK 21),
# SBT_TIMEOUT (seconds, per test command, default 1800), RAW_DIR (where the runs are recorded; default out/traces/raw).
set -uo pipefail
HARNESS="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HARNESS/.." && pwd)"
OUT="$ROOT/out"
SOURCE="${ZOF_SOURCE:-$(cd "$ROOT/../../.." && pwd)}"
MODE="${1:-all}"
SBT_TIMEOUT="${SBT_TIMEOUT:-1800}"

: "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
LIB="$(cd "$TLA_JARS" && pwd)"
[ -f "$LIB/tla2tools.jar" ] && [ -f "$LIB/CommunityModules-deps.jar" ] \
  || { echo "tla2tools.jar and CommunityModules-deps.jar not found in TLA_JARS=$TLA_JARS" >&2; exit 2; }

TIMEOUT="$(command -v timeout || command -v gtimeout || true)"
bounded() { if [ -n "$TIMEOUT" ]; then "$TIMEOUT" "$@"; else shift; "$@"; fi; }

status=0

if [ "$MODE" = "all" ]; then
  if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
  echo "== JDK: ${JAVA_HOME:-the one on PATH}"

  echo "== apply"
  bash "$HARNESS/apply.sh" || exit 2

  RAW="${RAW_DIR:-$OUT/traces/raw}"
  rm -rf "$RAW/ownership" "$RAW/boundary"
  mkdir -p "$RAW/ownership" "$RAW/boundary"
  echo "== record into $RAW"
  SBT=(sbt -batch -Dsbt.server.autostart=false -Dsbt.supershell=false)
  (cd "$SOURCE" && ZOF_TRACE=1 ZOF_TRACE_DIR="$RAW/ownership" bounded "$SBT_TIMEOUT" "${SBT[@]}" \
    "core/testOnly zio.openfeature.AcquireOwnershipSpec zio.openfeature.AcquireNoNotReadyWindowSpec") \
    || { echo "!! the supplied traced specs failed (exit $?)"; status=1; }
  (cd "$SOURCE" && ZOF_TRACE=1 ZOF_TRACE_DIR="$RAW/boundary" bounded "$SBT_TIMEOUT" "${SBT[@]}" \
    "core/testOnly zio.openfeature.AcquireBoundarySpec") \
    || { echo "!! AcquireBoundarySpec failed (exit $?)"; status=1; }

  echo "== collect"
  python3 -B "$HARNESS/collect.py" --out "$OUT/traces" "$RAW/ownership" "$RAW/boundary" || status=1
  for f in "$OUT"/traces/*.ndjson; do printf '%5d %s\n' "$(wc -l < "$f")" "$(basename "$f")"; done | sort -k2 | tail -n +1
fi

# Fixtures with an expected verdict: print the tally and any WRONG line.
expected() {
  local out rc
  out="$(bounded 1800 python3 -B "$ROOT/spec/trace_selftest.py" "$LIB/tla2tools.jar" "$LIB/CommunityModules-deps.jar" "$1")"
  rc=$?
  echo "$out" | awk '/^(accepted|rejected|skipped|undecided|tool error): (accept|reject)\//{split($2, p, "/"); n[$1 " " p[1]]++}
                     END {for (k in n) print "  " n[k] " " k}' | sort
  echo "$out" | grep '^WRONG' || true
  [ $rc -eq 0 ] && echo "  as expected" || { echo "  NOT as expected (exit $rc)"; status=1; }
}
echo "== check: supplied fixtures (formal/acquire/traces)"
expected --selftest
echo "== check: label smoke (spec/label-smoke)"
expected --labels
echo "== check: out/traces/"
bounded 3600 python3 -B "$ROOT/spec/trace_selftest.py" "$LIB/tla2tools.jar" "$LIB/CommunityModules-deps.jar" "$OUT/traces" \
  || status=1
echo "== converter: the extension only adds to the supplied labels"
python3 -B "$HARNESS/check_converter.py" || status=1
echo "== labels for the trace-validation tools (out/traces/labels, spec/TraceCheck.tla)"
python3 -B "$HARNESS/export_labels.py" "$OUT/traces" || status=1
bounded 3600 python3 -B "$HARNESS/check_trace_tool.py" "$LIB/tla2tools.jar" "$LIB/CommunityModules-deps.jar" \
  || status=1
echo "== coverage"
bounded 3600 python3 -B "$HARNESS/coverage.py" "$LIB/tla2tools.jar" "$LIB/CommunityModules-deps.jar" "$OUT/traces" \
  || status=1
echo "== negative controls"
bounded 1800 python3 -B "$HARNESS/negative_controls.py" "$LIB/tla2tools.jar" "$LIB/CommunityModules-deps.jar" "$OUT/traces" \
  | grep -v '^ok ' || status=1
exit $status
