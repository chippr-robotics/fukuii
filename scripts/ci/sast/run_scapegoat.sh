#!/usr/bin/env bash
# Spec 037 S4 (B-952): run scapegoat on bytes, crypto, rlp and the root, each in its own sbt run.
# The library modules live under modules/ (B-995), so their reports do too.
#
# Under Scala 3 scapegoat raises an Error-level finding as a compile error, after it has written its reports. In one
# sbt run (the runScapegoat alias) the first module with such a finding stops the rest, so each module runs alone and
# its non-zero exit is expected. What decides the result is the report: a module that leaves no scapegoat.xml failed
# for another reason (a real compile error, a download failure), and fails this script. scapegoat_count.py then counts
# the reports against the budget.
#
# Usage: run_scapegoat.sh        Env: SBT_RETRY (default scripts/ci/sbt-retry.sh)
set -uo pipefail
root="$(git rev-parse --show-toplevel)"
cd "$root"
sbt_retry="${SBT_RETRY:-scripts/ci/sbt-retry.sh}"

missing=0
for module in bytes crypto rlp root; do
  if [ "$module" = root ]; then task="scapegoat"; dir="target"; else task="$module / scapegoat"; dir="modules/$module/target"; fi
  rm -rf "$dir"/scala-3.*/scapegoat-report
  "$sbt_retry" "$task"
  rc=$?
  report="$(ls "$dir"/scala-3.*/scapegoat-report/scapegoat.xml 2>/dev/null | head -1)"
  if [ -z "$report" ]; then
    echo "::error::scapegoat on $module left no report (sbt exit $rc): a compile or download failure, not a finding"
    missing=1
  elif [ "$rc" -ne 0 ]; then
    echo "scapegoat on $module: sbt exit $rc with a report written (an Error-level finding); counted, not failed"
  fi
done
exit "$missing"
