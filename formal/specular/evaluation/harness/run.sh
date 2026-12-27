#!/usr/bin/env bash
# The evaluation-pipeline trace harness, from the repository root:
#
#   bash formal/specular/evaluation/harness/run.sh
#
# 1. apply.sh: copy the recorder and the scenario spec (harness/src) into the testkit's Scala 3 test sources
#    (no main-code change); undo with harness/clean.sh
# 2. build and run EvaluationPipelineTraceSpec: one trace per scenario in out/traces/<scenario>.ndjson, the stress runs'
#    outcomes in out/stress/<scenario>.json
# 3. validate every trace with spec/Trace.tla + Trace.cfg, and dump the accepting behaviour of each accepted one with
#    harness/coverage/TraceCov.tla (validate_traces.py, into out/validation/)
# 4. count real coverage into out/trace-coverage.md (coverage.py; harness/trace-coverage.md is the archived run's)
# 5. report trace line counts
#
# Everything it writes goes to formal/specular/evaluation/out/ (git-ignored); undo the copy with clean.sh.
#
# Needs a JDK (17+) and sbt on PATH (or JAVA_HOME / SBT), python3, and TLC's jars (tla2tools.jar and
# CommunityModules-deps.jar) in TLA_JARS. ZOF_SOURCE (the source tree, default this repository), JOBS (TLC runs in
# parallel, default 6) and TLC_TIMEOUT override the defaults; sbt reads SBT_OPTS itself. Exits non-zero when the test
# run fails or a trace is not accepted.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out="$(cd "$here/.." && pwd)/out"
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}
build_tool=${SBT:-sbt}
jobs=${JOBS:-6}
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
bound() { # bound SECONDS CMD...: run CMD under timeout(1) when the host has one
  local secs=$1; shift
  if command -v timeout > /dev/null; then timeout "$secs" "$@"
  elif command -v gtimeout > /dev/null; then gtimeout "$secs" "$@"
  else "$@"; fi
}
: "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
export TLA_JARS
traces="$out/traces"
stress="$out/stress"
results="$out/validation"

echo "== 1. apply"
ZOF_SOURCE="$src" bash "$here/apply.sh" || exit 1

echo "== 2. build and record"
mkdir -p "$traces" "$stress" "$results"
# Only what this script writes.
find "$traces" -maxdepth 1 -name '*.ndjson' -delete
find "$stress" -maxdepth 1 -name '*.json' -delete
find "$results" -maxdepth 1 \( -name '*.json' -o -name '*.log' -o -name '*.tsv' \) -delete
(cd "$src" && ZOF_PIPELINE_TRACE_DIR="$traces" ZOF_PIPELINE_STRESS_DIR="$stress" bound 3600 \
  "$build_tool" -batch -Dsbt.supershell=false "testkit/testOnly zio.openfeature.testkit.EvaluationPipelineTraceSpec")
test_status=$?
[ $test_status -eq 0 ] || echo "WARNING: the test run exited $test_status; a failing scenario writes no trace"
echo "traces: $(find "$traces" -maxdepth 1 -name '*.ndjson' | wc -l | tr -d ' ')"
for f in "$stress"/*.json; do [ -e "$f" ] && echo "stress: $(cat "$f")"; done

echo "== 3. validate"
python3 -I "$here/validate_traces.py" "$traces" "$results" "$jobs" | tail -n 8
validate_status=${PIPESTATUS[0]}

echo "== 4. coverage"
python3 -I "$here/coverage.py" "$results" "$out/trace-coverage.md"

echo "== 5. trace line counts"
python3 -I - "$traces" <<'PY'
import json, os, sys
d = sys.argv[1]
rows = []
for f in sorted(os.listdir(d)):
    if f.endswith(".ndjson"):
        lines = [json.loads(l) for l in open(os.path.join(d, f)) if l.strip()]
        rows.append((f, len(lines), sum(1 for l in lines if l.get("tag") == "trace")))
for f, n, t in rows:
    print(f"{t:5d} trace lines ({n:3d} with setup)  traces/{f}")
if rows:
    print(f"{len(rows)} files, {sum(t for _, _, t in rows)} trace lines")
PY
[ $test_status -eq 0 ] || exit $test_status
exit "$validate_status"
