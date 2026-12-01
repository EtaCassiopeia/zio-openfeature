#!/usr/bin/env bash
# Append a model's coverage report to the job summary, under a heading: what the recorded runs reach of a formal
# model, as formal/<model>/validate.py printed it. A missing report is said so, never left out.
#
# Usage: scripts/formal-coverage-summary.sh "<heading>" <report file>
set -euo pipefail

heading=$1
report=$2
summary=${GITHUB_STEP_SUMMARY:-/dev/stdout}

{
  echo "### ${heading}"
  echo
  if [ -s "$report" ]; then
    echo '```'
    cat "$report"
    echo '```'
  else
    echo "No report: the check did not run to its end (see the step above)."
  fi
  echo
} >>"$summary"
