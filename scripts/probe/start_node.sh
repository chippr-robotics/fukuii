#!/usr/bin/env bash
# Start a throwaway probe node (spec 037 S5, T031, research R8) and wait until its chain has made block 3.
#
#   scripts/probe/start_node.sh <etc|eth> [--jar PATH] [--run-dir DIR]
#
# - etc: scripts/probe/conf/etc-dev.conf, a private PoW chain on the ETC ladder, mined by the node itself. The miner
#   needs the epoch-0 DAG (1 GiB) in FUKUII_PROBE_ETHASH_DIR (default ~/.ethash): built on the first start (about
#   5.5 min on a 4-vCPU runner), reused afterwards. Cache that directory in CI.
# - eth: scripts/probe/conf/eth-dev.conf, a post-merge dev chain; this script writes a fresh JWT secret and starts
#   scripts/probe/cl_driver.py, which builds a block every 2 s over the Engine API.
#
# Every start gets its own run directory (the datadir, the node's output, the JWT, node.env), so two runs never share
# state. On success it prints the run directory's node.env (PID, ports, paths) and exits 0, with the node (and the CL
# driver) still running; scripts/probe/stop_node.sh <run-dir> stops them. On failure it prints the tail of the node's
# output, stops what it started and exits 1.
#
# The JAR: --jar, else $FUKUII_JAR, else the newest target/**/fukuii-assembly-*.jar (sbt assembly).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)

usage() { echo "usage: $0 <etc|eth> [--jar PATH] [--run-dir DIR]" >&2; exit 2; }
[[ $# -ge 1 ]] || usage
family=$1; shift
[[ $family == etc || $family == eth ]] || usage
jar=${FUKUII_JAR:-}
run=""
while [[ $# -gt 0 ]]; do
  case $1 in
    --jar) jar=$2; shift 2 ;;
    --run-dir) run=$2; shift 2 ;;
    *) usage ;;
  esac
done

# The ports each profile sets (scripts/probe/conf/<family>-dev.conf; test_probe.py keeps the two in step).
if [[ $family == etc ]]; then
  http_port=18561; ws_port=18562; admin_port=18563; metrics_port=19861; p2p_port=30361; engine_port=""
else
  http_port=18545; ws_port=18546; admin_port=18560; metrics_port=19798; p2p_port=30403; engine_port=18551
fi

# A port already bound means another node (often a second probe node of the same family) would answer for this one:
# the readiness waits below would pass on its answers while this JVM exits on BindException.
for port in $http_port $ws_port $admin_port $metrics_port $p2p_port $engine_port; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
    echo "start_node: port $port is already in use (another $family probe node?); stop it first" >&2
    exit 1
  fi
done

if [[ -z $jar ]]; then
  jar=$(find "$root/target" -name 'fukuii-assembly-*.jar' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n1 | cut -d' ' -f2- || true)
fi
[[ -n $jar && -f $jar ]] || { echo "start_node: no assembly JAR (sbt assembly, or --jar / FUKUII_JAR)" >&2; exit 1; }

# A short run directory: the IPC socket lives in the datadir, and a Unix socket path is limited to 107 bytes.
if [[ -z $run ]]; then
  run=$(mktemp -d "${RUNNER_TEMP:-/tmp}/probe-$family.XXXXXX")
fi
mkdir -p "$run/datadir"
log="$run/node.log"
ipc="$run/datadir/fukuii.ipc"
(( ${#ipc} <= 107 )) || { echo "start_node: IPC path too long (${#ipc} > 107): $ipc" >&2; exit 1; }

# No heap dump on OutOfMemoryError: a probe's OOM is a finding whose reproducer is the request, and the dump (~3 GB)
# would fill the runner's disk and could hold key material.
jvm=(-Xms1g -Xmx3g -Xss1M -XX:MaxDirectMemorySize=512M -XX:+UseG1GC -XX:MaxGCPauseMillis=200
     -XX:+ExitOnOutOfMemoryError -XX:-HeapDumpOnOutOfMemoryError)
# As the release launcher does (application.ini, JDK-8385993): from JDK 23 a consensus client runs with
# ReduceAllocationMerges off, and the node logs an ERROR at startup without it, which the log oracle would count.
java_major=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')
if [[ ${java_major:-0} -ge 23 ]]; then
  jvm+=(-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges)
fi

props=("-Dconfig.file=$root/scripts/probe/conf/$family-dev.conf"
       "-Dfukuii.blockchains.custom-chains-dir=$root/scripts/probe/conf/chains/$family"
       "-Dfukuii.datadir=$run/datadir")
jwt=""
deadline=120
if [[ $family == eth ]]; then
  jwt="$run/jwt.hex"
  ( umask 077; python3 -c 'import secrets; print(secrets.token_hex(32))' > "$jwt" )
  props+=("-Dfukuii.network.engine-api.jwt-secret-path=$jwt")
else
  ethash_dir=${FUKUII_PROBE_ETHASH_DIR:-$HOME/.ethash}
  mkdir -p "$ethash_dir"
  props+=("-Dfukuii.pow.ethash-dir=$ethash_dir")
  if [[ -f $ethash_dir/full-R23-0000000000000000 ]]; then
    deadline=180
  else
    deadline=600
    echo "start_node: no epoch-0 DAG in $ethash_dir; the miner builds it first (about 5.5 min)"
  fi
fi

# `java ... &` directly, so $! is the JVM's PID and not a subshell's
java "${jvm[@]}" "${props[@]}" -jar "$jar" >"$log" 2>&1 &
pid=$!
cl_pid=""

fail() {
  echo "start_node: $1" >&2
  echo "--- last 60 lines of $log ---" >&2
  tail -n 60 "$log" >&2 || true
  [[ -n $cl_pid ]] && kill "$cl_pid" 2>/dev/null || true
  kill "$pid" 2>/dev/null || true
  exit 1
}

http="http://127.0.0.1:$http_port"
# the node answers on HTTP before it has a block; for eth the driver needs it up to read the genesis
python3 -I "$here/health.py" wait --rpc "$http" --block 0 --deadline 120 >/dev/null \
  || fail "JSON-RPC did not come up on $http within 120 s"
kill -0 "$pid" 2>/dev/null || fail "the node exited"

if [[ $family == eth ]]; then
  python3 -I "$here/cl_driver.py" --rpc "$http" --engine "http://127.0.0.1:$engine_port" --jwt-secret "$jwt" \
    >"$run/cl_driver.log" 2>&1 &
  cl_pid=$!
fi

python3 -I "$here/health.py" wait --rpc "$http" --block 3 --deadline "$deadline" >/dev/null \
  || fail "the chain did not reach block 3 within $deadline s"
kill -0 "$pid" 2>/dev/null || fail "the node exited"

cat >"$run/node.env" <<EOF
PROBE_FAMILY=$family
PROBE_RUN_DIR=$run
PROBE_NODE_PID=$pid
PROBE_CL_PID=$cl_pid
PROBE_NODE_LOG=$log
PROBE_HTTP=$http
PROBE_WS=ws://127.0.0.1:$ws_port/
PROBE_IPC=$ipc
PROBE_ENGINE=${engine_port:+http://127.0.0.1:$engine_port}
PROBE_JWT=$jwt
PROBE_METRICS=http://127.0.0.1:$metrics_port/metrics
PROBE_ADMIN=http://127.0.0.1:$admin_port
PROBE_P2P_PORT=$p2p_port
PROBE_EXPECT=$root/scripts/probe/conf/$family-dev.expose.json
EOF
cat "$run/node.env"
