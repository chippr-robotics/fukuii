#!/usr/bin/env bash
# Stop what scripts/probe/start_node.sh started (spec 037 S5): the CL driver, then the node, by the PIDs in
# <run-dir>/node.env. SIGTERM, up to 60 s for a clean stop, then SIGKILL. The run directory is left for the report.
#
#   scripts/probe/stop_node.sh <run-dir>
#
# Read the node log for the log oracle BEFORE stopping: a clean shutdown logs an ERROR of its own
# (PeerDiscoveryManager, RejectedExecutionException on the terminated executor).
set -euo pipefail
[[ $# -eq 1 && -f $1/node.env ]] || { echo "usage: $0 <run-dir with node.env>" >&2; exit 2; }
# shellcheck disable=SC1091
source "$1/node.env"

stop() {
  local pid=$1 what=$2
  [[ -n $pid ]] && kill -0 "$pid" 2>/dev/null || return 0
  kill -TERM "$pid" 2>/dev/null || true
  for _ in $(seq 60); do
    kill -0 "$pid" 2>/dev/null || { echo "stop_node: $what ($pid) stopped"; return 0; }
    sleep 1
  done
  echo "stop_node: $what ($pid) did not stop in 60 s; killing it" >&2
  kill -KILL "$pid" 2>/dev/null || true
}

stop "${PROBE_CL_PID:-}" "CL driver"
stop "$PROBE_NODE_PID" "node"
