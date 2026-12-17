#!/usr/bin/env bash
# One cell of the nightly probe matrix (spec 037 S8, T052): a probe node of one family, one probe, a time budget.
#
#   scripts/probe/nightly_cell.sh <etc|eth> <rpc|devp2p> --jar PATH --seed N --budget-seconds N --commit SHA --out DIR
#
# rpc     the exposure probe against the probe node's profile, then the JSON-RPC (HTTP and WebSocket), GraphQL and,
#         on eth, Engine API fuzzers, sharing the budget; then the exposure probe against the node on its shipped
#         defaults (defaults_exposure.sh: etc, or sepolia for eth).
# devp2p  the devp2p, RLPx, eth, snap and discovery probe for the whole budget. It needs the Probe classpath in
#         FUKUII_PROBE_CP (`sbt "export Probe / fullClasspath"`), else it starts sbt itself.
#
# Every probe writes `probe-report.json` (counts only) and, when a recipient is listed and there is something to
# reproduce, `reproducers.age`, each under its own directory of DIR. Nothing else goes to DIR: the node's log holds the
# hostile input, so it stays on the runner. The cell ends with a table of the counts (report.py summary) and exits 1
# when a report's verdict is fail, a probe could not run, or a probe left no report.
set -uo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

usage() {
  echo "usage: $0 <etc|eth> <rpc|devp2p> --jar PATH --seed N --budget-seconds N --commit SHA --out DIR" >&2
  exit 2
}
[[ $# -ge 2 ]] || usage
family=$1; probe=$2; shift 2
[[ $family == etc || $family == eth ]] || usage
[[ $probe == rpc || $probe == devp2p ]] || usage
jar=""; seed=""; budget=""; commit=""; out=""
while [[ $# -gt 0 ]]; do
  case $1 in
    --jar) jar=$2; shift 2 ;;
    --seed) seed=$2; shift 2 ;;
    --budget-seconds) budget=$2; shift 2 ;;
    --commit) commit=$2; shift 2 ;;
    --out) out=$2; shift 2 ;;
    *) usage ;;
  esac
done
[[ -f $jar && $seed =~ ^[0-9]+$ && $budget =~ ^[0-9]+$ && -n $commit && -n $out ]] || usage
mkdir -p "$out"

run=$(mktemp -d "${RUNNER_TEMP:-/tmp}/probe-$family.XXXXXX")
"$here/start_node.sh" "$family" --jar "$jar" --run-dir "$run" || exit 1
trap '"$here/stop_node.sh" "$run" >/dev/null 2>&1 || true' EXIT
set -a
# shellcheck disable=SC1091
. "$run/node.env"
set +a

failed=0
step() {  # name, command...: run one probe; a non-zero exit is recorded, the cell goes on
  local name=$1; shift
  echo "::group::$name"
  "$@"
  local rc=$?
  echo "::endgroup::"
  if [[ $rc -ne 0 ]]; then
    echo "nightly_cell: $name exited $rc"
    failed=1
  fi
}
common=(--family "$family" --pid "$PROBE_NODE_PID" --metrics "$PROBE_METRICS" --node-log "$PROBE_NODE_LOG"
        --commit "$commit" --seed "$seed")

if [[ $probe == rpc ]]; then
  engine_args=()
  [[ $family == eth ]] && engine_args=(--engine "$PROBE_ENGINE" --jwt-secret "$PROBE_JWT")
  step "exposure (probe profile)" python3 -I "$here/exposure.py" --expect "$PROBE_EXPECT" --http "$PROBE_HTTP" \
    --ws "$PROBE_WS" --ipc "$PROBE_IPC" "${engine_args[@]}" --pid "$PROBE_NODE_PID" \
    --family "$family" --commit "$commit" --report-dir "$out/exposure"
  if [[ $family == eth ]]; then
    rpc_s=$((budget / 2)); graphql_s=$((budget / 6)); engine_s=$((budget - rpc_s - graphql_s))
  else
    rpc_s=$((budget * 2 / 3)); graphql_s=$((budget - rpc_s)); engine_s=0
  fi
  step "rpc fuzz (${rpc_s}s)" python3 -I "$here/rpc/fuzz.py" --http "$PROBE_HTTP" --ws "$PROBE_WS" "${common[@]}" \
    --budget-seconds "$rpc_s" --report-dir "$out/rpc"
  step "graphql fuzz (${graphql_s}s)" python3 -I "$here/rpc/graphql_fuzz.py" --http "$PROBE_HTTP" "${common[@]}" \
    --budget-seconds "$graphql_s" --report-dir "$out/graphql"
  if [[ $family == eth ]]; then
    step "engine fuzz (${engine_s}s)" python3 -I "$here/rpc/engine_fuzz.py" --rpc "$PROBE_HTTP" \
      --engine "$PROBE_ENGINE" --jwt-secret "$PROBE_JWT" "${common[@]}" --budget-seconds "$engine_s" \
      --report-dir "$out/engine"
  fi
  "$here/stop_node.sh" "$run" >/dev/null 2>&1 || true
  network=etc; [[ $family == eth ]] && network=sepolia
  step "exposure (shipped $network defaults)" "$here/defaults_exposure.sh" "$network" --jar "$jar" \
    --commit "$commit" --report-dir "$out/exposure-defaults"
else
  step "devp2p probe (${budget}s)" python3 -I "$here/devp2p_probe.py" --run-dir "$run" --profile "$family" \
    --out "$out/devp2p" --seed "$seed" --budget-seconds "$budget" --commit "$commit"
fi

python3 -I "$here/report.py" summary "$out" ${GITHUB_STEP_SUMMARY:+--markdown "$GITHUB_STEP_SUMMARY"} || failed=1
exit "$failed"
