#!/usr/bin/env bash
# The harness, one command, from the repository root:  bash formal/specular/registry/harness/run.sh
# Everything it writes goes to formal/specular/registry/out/ (git-ignored); undo the copy with clean.sh.
#
# 1. apply.sh: copy the scenario spec (harness/src) into core's test sources (no main-code change)
# 2. record with ZOF_TRACE=1: the scenario spec and the suites that already record registry runs (formal/registry/README.md,
#    "Traces"); RegistryRecording writes one raw ndjson per run under out/traces/raw/registry/
# 3. convert each run with the labeler (convert.py -> harness/trace_labels_ext.py: the supplied
#    formal/registry/trace_labels.py, imported unchanged, extended in spec validation Round 1) into
#    out/traces/<run>.labels.ndjson; the supplied fixtures too, from formal/registry/traces/: accept/ into
#    out/traces/supplied-<name>.labels.ndjson, reject/ into out/traces/selftest/reject/supplied-reject-<name>.labels.ndjson
# 4. validate every labels file with spec/Trace.tla + spec/Trace.cfg, one TLC run each (validate_traces.py, into
#    out/validation/), and the reject fixtures as a self-test (out/validation/selftest/: each must be REJECTED); then
#    each run with an invariant violation again without the defect invariants (spec/TraceAccept.cfg, into
#    out/validation/accept/: each must be ACCEPTED, so the model takes the whole run and only the invariant fails)
# 5. count real coverage (coverage.py) into out/validation/coverage.txt (harness/trace-coverage.md is the archived run's)
#
# Needs JDK 17+ and sbt on PATH (or JAVA_HOME / SBT), python3, and TLC's jars in TLA_JARS (tla2tools.jar and
# CommunityModules-deps.jar). SUITES (fully qualified; zio.openfeature.testkit.* run in testkit, the rest in core), JOBS
# and TLC_TIMEOUT override the defaults; sbt reads SBT_OPTS itself (e.g. -Dsbt.server.autostart=false). SKIP_RECORD=1
# reuses the raw runs already in out/traces/raw/registry/ (steps 3 to 5 only).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
src=${ZOF_SOURCE:-$(cd "$here/../../../.." && pwd)}
model="$(cd "$here/../../../registry" && pwd)"
out="$(cd "$here/.." && pwd)/out"
raw="$out/traces/raw"
results="$out/validation"
build_tool=${SBT:-sbt}
jobs=${JOBS:-6}
: "${TLA_JARS:?set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar}"
export TLA_JARS
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
suites=${SUITES:-"zio.openfeature.RegistryScenarioTraceSpec zio.openfeature.ProviderOwnershipShutdownSpec zio.openfeature.FeatureFlagRegistrySpec zio.openfeature.testkit.RegistryFaultSpec zio.openfeature.testkit.BoundDomainSpec"}
core_suites="" testkit_suites=""
for s in $suites; do
  case $s in
    zio.openfeature.testkit.*) testkit_suites="$testkit_suites $s" ;;
    *) core_suites="$core_suites $s" ;;
  esac
done
test_status=0

if [ "${SKIP_RECORD:-0}" != 1 ]; then
  echo "== 1. apply"
  bash "$here/apply.sh" || exit 1

  echo "== 2. record (core:${core_suites:- none}; testkit:${testkit_suites:- none})"
  mkdir -p "$raw/registry"
  # Only what this script writes: raw runs, labels files, validation results.
  find "$raw/registry" -maxdepth 1 -name '*.ndjson' -delete
  commands=()
  [ -n "$core_suites" ] && commands+=("core/testOnly$core_suites")
  [ -n "$testkit_suites" ] && commands+=("testkit/testOnly$testkit_suites")
  (cd "$src" && ZOF_TRACE=1 ZOF_TRACE_DIR="$raw" timeout 3600 "$build_tool" -batch -Dsbt.supershell=false "${commands[@]}")
  test_status=$?
  [ $test_status -eq 0 ] || echo "WARNING: the test run exited $test_status (RegistryRecording still writes a failed test's run)"
fi

echo "== 3. convert"
mkdir -p "$results/selftest" "$out/traces/selftest/reject" "$raw/supplied/accept" "$raw/supplied/reject"
find "$out/traces" "$out/traces/selftest/reject" -maxdepth 1 -name '*.labels.ndjson' -delete
find "$results" "$results/selftest" -maxdepth 1 \( -name '*.json' -o -name '*.log' -o -name '*.tsv' -o -name '*.txt' \) -delete
cp "$model"/traces/accept/*.ndjson "$raw/supplied/accept/"
cp "$model"/traces/reject/*.ndjson "$raw/supplied/reject/"
python3 -I "$here/convert.py" "$raw/registry" "$out/traces" > "$results/conversion.tsv"
python3 -I "$here/convert.py" "$raw/supplied/accept" "$out/traces" --prefix supplied- >> "$results/conversion.tsv"
python3 -I "$here/convert.py" "$raw/supplied/reject" "$out/traces/selftest/reject" --prefix supplied-reject- \
  > "$results/conversion-selftest.tsv"
echo "raw runs: $(find "$raw/registry" -maxdepth 1 -name '*.ndjson' | wc -l | tr -d ' ') recorded + supplied fixtures;" \
  "labels files: $(find "$out/traces" -maxdepth 1 -name '*.labels.ndjson' | wc -l | tr -d ' ')"
awk -F'\t' '$3 != "labels"' "$results/conversion.tsv" "$results/conversion-selftest.tsv" | sed 's/^/not converted: /'

echo "== 4. validate"
python3 -I "$here/validate_traces.py" "$results" --jobs "$jobs" "$out/traces" | tail -n 8
python3 -I "$here/validate_traces.py" "$results/selftest" --jobs "$jobs" "$out/traces/selftest/reject" | tail -n 3
awk -F'\t' 'NR > 1 && $3 != "REJECTED" { bad = 1; print "SELF-TEST FAILED: " $1 " " $3 } END { exit bad }' \
  "$results/selftest/summary.tsv" && echo "self-test: every supplied reject fixture is rejected"
mkdir -p "$results/accept"
find "$results/accept" -maxdepth 1 \( -name '*.json' -o -name '*.log' -o -name '*.tsv' \) -delete
violating=$(awk -F'\t' -v dir="$out/traces" 'NR > 1 && $3 == "VIOLATION" { print dir "/" $1 ".labels.ndjson" }' \
  "$results/summary.tsv")
if [ -n "$violating" ]; then
  # shellcheck disable=SC2086 # one labels file per word
  TRACE_CFG=TraceAccept.cfg python3 -I "$here/validate_traces.py" "$results/accept" --jobs "$jobs" $violating | tail -n 2
  awk -F'\t' 'NR > 1 && $3 != "ACCEPTED" { bad = 1; print "NOT TAKEN IN FULL: " $1 " " $3 } END { exit bad }' \
    "$results/accept/summary.tsv" && echo "every run with a violation is a behaviour of the model to its end"
fi

echo "== 5. coverage"
python3 -I "$here/coverage.py" "$results" > "$results/coverage.txt"
head -n 2 "$results/coverage.txt"

echo "== trace line counts"
python3 -I - "$raw/registry" "$out/traces" <<'PY'
import os, sys
for d, suffix in ((sys.argv[1], ".ndjson"), (sys.argv[2], ".labels.ndjson")):
    n = [sum(1 for _ in open(os.path.join(d, f))) for f in os.listdir(d) if f.endswith(suffix)]
    if n:
        print(f"{d}: {len(n)} files, {sum(n)} lines (min {min(n)}, max {max(n)})")
PY
exit $test_status
