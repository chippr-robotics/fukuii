#!/usr/bin/env bash
# The verdict of a hive run: _hive-sim.yml's terminal "Enforce gate" step. Moved here verbatim from the
# workflow (B-857) so scripts/ci/test_hive_tabulate.py can run it; see the step's comment in the workflow
# for why there is exactly one terminal verdict step.
#
# Input: environment variables, as the step sets them from the tabulate step's outputs and the caller's
# inputs: PASSED FAILED TOTAL JSON_COUNT THRESHOLD MIN_TESTS GATE_PATTERN GATE_EXCLUDE GATE_FAILED CUT_OFF
# NO_LAUNCH GATE_NO_LAUNCH EXCLUDED_FAILED EXCLUDED_PASSED HIVE_EXIT LABEL SIM. GITHUB_STEP_SUMMARY defaults
# to /dev/null, HIVE_HISTOGRAM to /tmp/hive-histogram.txt and HIVE_XPASS to /tmp/hive-xpass.txt.
# Exit 1 when the gate fails, 0 when it passes.
GITHUB_STEP_SUMMARY=${GITHUB_STEP_SUMMARY:-/dev/null}
HIVE_HISTOGRAM=${HIVE_HISTOGRAM:-/tmp/hive-histogram.txt}
HIVE_XPASS=${HIVE_XPASS:-/tmp/hive-xpass.txt}
set -uo pipefail

# The tabulate step is `if: always()`, but if the job died before it
# ran at all these are empty strings rather than numbers. Empty means
# "we learned nothing", which is a failure, not a zero.
missing_tab=0
[ -z "${TOTAL:-}" ] && missing_tab=1
total=${TOTAL:-0};        [[ "$total"  =~ ^[0-9]+$ ]] || total=0
passed=${PASSED:-0};      [[ "$passed" =~ ^[0-9]+$ ]] || passed=0
failed=${FAILED:-0};      [[ "$failed" =~ ^[0-9]+$ ]] || failed=0
gate_failed=${GATE_FAILED:-0}; [[ "$gate_failed" =~ ^[0-9]+$ ]] || gate_failed=0
min_tests=${MIN_TESTS:-0};     [[ "$min_tests"   =~ ^[0-9]+$ ]] || min_tests=0
threshold=${THRESHOLD:-0};     [[ "$threshold"   =~ ^[0-9]+$ ]] || threshold=0
no_launch=${NO_LAUNCH:-0};           [[ "$no_launch"      =~ ^[0-9]+$ ]] || no_launch=0
gate_no_launch=${GATE_NO_LAUNCH:-0}; [[ "$gate_no_launch" =~ ^[0-9]+$ ]] || gate_no_launch=0
excluded_failed=${EXCLUDED_FAILED:-0}; [[ "$excluded_failed" =~ ^[0-9]+$ ]] || excluded_failed=0
excluded_passed=${EXCLUDED_PASSED:-0}; [[ "$excluded_passed" =~ ^[0-9]+$ ]] || excluded_passed=0

# B-314: of the failures in scope, those whose client never started ("client did not
# start") are named apart from the rest. They fail the gate as before; the split only
# says which kind of failure it is, so a start-up refusal is not read as protocol
# failures. Clamped: the in-scope count is never below its start-up part.
say_failures() { # in-scope failures, of which never started, what the rest are
  local all=$1 nostart=$2 rest_reason=$3 rest
  [ "$nostart" -gt "$all" ] && nostart=$all
  rest=$((all - nostart))
  if [ "$nostart" -gt 0 ]; then
    reasons+=("${nostart} failing test(s) never started the client (hive: 'client did not start') — a start-up failure, not a protocol result; read the client logs in the artifact")
  fi
  if [ "$rest" -gt 0 ]; then
    reasons+=("${rest} ${rest_reason}")
  fi
}

verdict=0
reasons=()

if [ "$missing_tab" -eq 1 ]; then
  verdict=1
  reasons+=("tabulation never ran — the job failed before results could be counted")
fi

# (1) Zero results is never a pass, whatever the thresholds say.
if [ "$total" -eq 0 ]; then
  verdict=1
  reasons+=("simulator produced ZERO test results (hive exit ${HIVE_EXIT:-unknown}) — absence of evidence is not a pass")
fi

# (2) A truncated run is not a pass either.
if [ "$min_tests" -gt 0 ] && [ "$total" -lt "$min_tests" ]; then
  verdict=1
  reasons+=("only ${total} test result(s); this suite declares min_tests=${min_tests} — the run was truncated")
fi

# (3) hive itself died AND left us nothing to judge by.
if [ -n "${HIVE_EXIT:-}" ] && [ "${HIVE_EXIT}" != "0" ] && [ "$total" -eq 0 ]; then
  verdict=1
  reasons+=("hive exited ${HIVE_EXIT} with no results — harness or client startup failure")
fi

# (4) Declared pass floor.
if [ "$threshold" -gt 0 ] && [ "$passed" -lt "$threshold" ]; then
  verdict=1
  reasons+=("only ${passed} test(s) passed; threshold is ${threshold}")
fi

# (5) Any failure inside the gated subset.
#
# A subset gate exists so that upstream failures between OTHER clients
# (geth<->nethermind) don't pollute our signal. That tolerance is the
# whole point of the pattern, so it applies only when one is set.
if [ -n "${GATE_PATTERN:-}" ] && [ "$gate_failed" -gt 0 ]; then
  verdict=1
  say_failures "$gate_failed" "$gate_no_launch" "failing test(s) match gate '${GATE_PATTERN}'"
fi

# (6) No subset gate configured -> the whole suite is ours, so ANY
# failing test is a real failure.
#
# Found by the devp2p run on this very PR: 5 results, all 5 failing,
# no gate_pattern, threshold 0 — caught only because min_tests was 10.
# Had it emitted 10 failing tests it would have gone GREEN, because
# condition (5) is guarded on a pattern this suite does not set. That
# is the same "cannot fail in this configuration" defect the gate was
# written to remove, reintroduced one level down. With no pattern
# there is no third-party result to tolerate: every test in the run is
# fukuii's own, and a failure is a failure.
#
# B-857: with no pattern, a declared waiver (gate_exclude, each branch a waiver in .github/gates.yml,
# checked by Gate Integrity C7) takes its failing tests out of scope, and nothing else does. Without
# gate_exclude, excluded_failed is 0 and this is the rule as it was. The grep fallback (no JSON result)
# cannot tell which tests a waiver names, so it counts no exclusion and every failure stays in scope.
in_scope_failed=$failed
if [ -n "${GATE_EXCLUDE:-}" ] && [ "${JSON_COUNT:-0}" != "0" ]; then
  in_scope_failed=$((failed - excluded_failed))
  [ "$in_scope_failed" -lt 0 ] && in_scope_failed=0
fi
if [ -z "${GATE_PATTERN:-}" ] && [ "$in_scope_failed" -gt 0 ]; then
  verdict=1
  say_failures "$in_scope_failed" "$no_launch" "failing test(s) and no gate_pattern is set — with no subset filter the whole suite is in scope"
fi

# (7) B-857: a waived test that passes fails the gate, when no pattern is set. A waiver exists because
# its tests fail; one that passes means the waiver is stale and must be removed, or it hides the next
# regression of the same name. Callers with a gate_pattern (hive-graphql) keep their behaviour.
# A waiver that matches no test in this run is not a failure here: a shard of the full pass runs a
# slice of the suite, and the waiver's tests may be in another shard. aggregate-full.py fails a
# waiver that matched nothing across the whole pass.
if [ -z "${GATE_PATTERN:-}" ] && [ -n "${GATE_EXCLUDE:-}" ] && [ "$excluded_passed" -gt 0 ]; then
  verdict=1
  reasons+=("${excluded_passed} waived test(s) passed — the waiver in .github/gates.yml is stale; remove it: $(paste -sd, "$HIVE_XPASS" 2>/dev/null | cut -c1-500)")
fi

{
  echo
  echo "#### Gate · ${LABEL}"
  echo
  echo "\`${SIM}\` — ${passed} passed, ${failed} failed, ${total} total "
  echo "(min_tests=${min_tests}, threshold=${threshold}, hive exit ${HIVE_EXIT:-?})"
  if [ "${CUT_OFF:-0}" != "0" ]; then
    echo
    echo "${CUT_OFF} test(s) were still running when \`--sim.timelimit\` ended the run: no verdict, counted in neither column."
  fi
  if [ -n "${GATE_EXCLUDE:-}" ] && [ -z "${GATE_PATTERN:-}" ]; then
    echo
    echo "Waived (gate_exclude, declared in \`.github/gates.yml\`): ${excluded_failed} failed as declared, ${excluded_passed} passed."
  fi
  if [ "$no_launch" -gt 0 ]; then
    echo
    echo "${no_launch} of the failed test(s) never started the client (hive: \`client did not start\`), ${gate_no_launch} of them in the gated subset."
  fi
  echo
} >> "$GITHUB_STEP_SUMMARY"

if [ "$verdict" -ne 0 ]; then
  # Re-print the histogram HERE, in the job's last step, so it lands
  # inside the bounded window `get_job_logs` returns from the end of
  # the log. Printed only in the tabulate step it is unreachable via
  # the API — the diagnosis existed but could not be read (#1407).
  if [ -s $HIVE_HISTOGRAM ]; then
    echo
    echo "===== failure breakdown (repeated here so it is reachable from the log tail) ====="
    cat $HIVE_HISTOGRAM
    echo "===== end failure breakdown ====="
    echo
  fi

  for r in "${reasons[@]}"; do
    echo "::error::Hive ${LABEL}: ${r}"
    echo "- :x: ${r}" >> "$GITHUB_STEP_SUMMARY"
  done
  echo "See docs/STATUS.md for this suite's tier and .github/gates.yml for its gate." \
    >> "$GITHUB_STEP_SUMMARY"
  exit 1
fi

echo ":white_check_mark: Gate passed." >> "$GITHUB_STEP_SUMMARY"
echo "Hive ${LABEL} gate passed: ${passed}/${total}."
