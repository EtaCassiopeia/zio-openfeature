#!/usr/bin/env bash
# The harness, one command, from the repository root:  bash formal/specular/lifecycle/harness/run.sh
# Everything it writes goes to formal/specular/lifecycle/out/ (git-ignored); undo the copy with clean.sh.
#
# 1. apply.sh: copy the scenario specs (harness/src) into the testkit's test sources (no main-code change)
# 2. build and run the recorded suites with ZOF_TRACE=1: the new scenarios and the suites that already record
#    (formal/lifecycle/README.md, "Trace validation"); one raw ndjson per run in out/traces/raw/
# 3. convert each run to Trace.tla labels (trace_labels_ext.py: the supplied trace_labels.py plus the supplement)
#    into out/traces/<run>.labels.ndjson; a run of several instances is first projected onto the instance whose build
#    binds the Begin line's provider (instrumentation-spec Sec. 3.3)
# 4. validate every labels file with spec/Trace.tla + Trace.cfg, and name the actions each accepted run forces
#    (validate_traces.py, into out/validation/)
# 5. count real coverage into out/trace-coverage.md (coverage.py; harness/trace-coverage.md is the archived run's)
#
# Needs JDK 21 and sbt on PATH (or JAVA_HOME / SBT), python3, and TLC's jars in TLA_JARS (tla2tools.jar and
# CommunityModules-deps.jar). SUITES, JOBS, TLC_TIMEOUT, WITNESS_MAX_LABELS and WITNESS_TIMEOUT override the defaults;
# sbt reads SBT_OPTS itself (e.g. -Dsbt.server.autostart=false).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}
out="$(cd "$here/.." && pwd)/out"
raw="$out/traces/raw"
results="$out/validation"
build_tool=${SBT:-sbt}
jobs=${JOBS:-8}
: "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
export TLA_JARS
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
suites=${SUITES:-"zio.openfeature.testkit.LifecycleScenarioTraceSpec zio.openfeature.testkit.LifecycleInterleavingSpec zio.openfeature.testkit.ChoreographyReplaySpec zio.openfeature.testkit.LifecycleFaultSpec zio.openfeature.testkit.OrphanedProviderSpec zio.openfeature.testkit.ProviderNameSpec zio.openfeature.testkit.LifecycleModelSpec"}

echo "== 1. apply"
bash "$here/apply.sh" || exit 1

echo "== 2. record ($suites)"
mkdir -p "$raw" "$results"
# Only what this script writes: raw runs, labels files, validation results.
find "$raw" -maxdepth 1 -name '*.ndjson' -delete
find "$out/traces" -maxdepth 1 -name '*.labels.ndjson' -delete
find "$results" -maxdepth 1 \( -name '*.json' -o -name '*.log' -o -name '*.tsv' \) -delete
(cd "$src" && ZOF_TRACE=1 ZOF_TRACE_DIR="$raw" timeout 3600 "$build_tool" -batch -Dsbt.supershell=false "testkit/testOnly $suites")
test_status=$?
[ $test_status -eq 0 ] || echo "WARNING: the test run exited $test_status; a failing test writes no trace (TraceRecording)"

echo "== 3. convert"
python3 -I "$here/trace_labels_ext.py" --dir "$raw" --out "$out/traces" > "$results/conversion.tsv"
echo "raw runs: $(find "$raw" -maxdepth 1 -name '*.ndjson' | wc -l | tr -d ' '), labels files: $(find "$out/traces" -maxdepth 1 -name '*.labels.ndjson' | wc -l | tr -d ' ')"
grep -v "labels$" "$results/conversion.tsv" | sed 's/^/not converted: /' || true

echo "== 4. validate"
python3 -I "$here/validate_traces.py" "$out/traces" "$results" "$jobs" | tail -n 5

echo "== 5. coverage"
python3 -I "$here/coverage.py" "$results" "$out/traces" "$raw" "$out/trace-coverage.md"

echo "== trace line counts"
python3 -I - "$raw" "$out/traces" <<'PY'
import os, sys
for d, suffix in ((sys.argv[1], ".ndjson"), (sys.argv[2], ".labels.ndjson")):
    n = [sum(1 for _ in open(os.path.join(d, f))) for f in os.listdir(d) if f.endswith(suffix)]
    if n:
        print(f"{d}: {len(n)} files, {sum(n)} lines (min {min(n)}, max {max(n)})")
PY
exit $test_status
