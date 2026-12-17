#!/usr/bin/env bash
# The exposure probe against a node on its shipped defaults (spec 037 S8, T052, research R11).
#
#   scripts/probe/defaults_exposure.sh <etc|sepolia> --jar PATH --commit SHA --report-dir DIR
#
# The probe nodes (start_node.sh) run test profiles that open namespaces on purpose. This starts the node the way an
# operator does, `java -jar fukuii.jar <network>` with nothing but a throwaway datadir, and checks what it serves
# without authentication: the default namespaces on HTTP and nothing more, WebSocket and IPC off, every socket of its
# process on loopback (`exposure.py --defaults --pid`). The node only has to come up: it is stopped once the probe
# has run, long before it would sync anything.
#
# Two things differ from an operator's start, both because a public node binds them beyond loopback by design:
#   - the P2P and discovery port (30303, TCP and UDP) is allowed (`--allow-public`);
#   - UPnP port forwarding is off: its SSDP listener (UDP 1900) and client socket face the LAN, which is what it is for.
#     This run does not cover that surface.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

usage() { echo "usage: $0 <etc|sepolia> --jar PATH --commit SHA --report-dir DIR" >&2; exit 2; }
[[ $# -ge 1 ]] || usage
network=$1; shift
case $network in
  etc) family=etc ;;
  sepolia) family=eth ;;
  *) usage ;;
esac
jar=""; commit=""; out=""
while [[ $# -gt 0 ]]; do
  case $1 in
    --jar) jar=$2; shift 2 ;;
    --commit) commit=$2; shift 2 ;;
    --report-dir) out=$2; shift 2 ;;
    *) usage ;;
  esac
done
[[ -f $jar && -n $commit && -n $out ]] || usage

# The shipped ports (src/main/resources/conf/base): JSON-RPC HTTP, WebSocket, admin, Engine API, P2P and discovery.
http_port=8546
for port in $http_port 8552 8560 8551 30303; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
    echo "defaults_exposure: port $port is already in use; stop what holds it first" >&2
    exit 1
  fi
done

run=$(mktemp -d "${RUNNER_TEMP:-/tmp}/probe-defaults.XXXXXX")
log="$run/node.log"
# The JVM flags bin/fukuii and the Docker images set (application.ini, JDK-8385993): from JDK 23 the node refuses to
# start without ReduceAllocationMerges off, so an operator's start includes them. The rest is the operator's command.
jvm=(-Xmx2g -XX:-HeapDumpOnOutOfMemoryError)
java_major=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')
if [[ ${java_major:-0} -ge 23 ]]; then
  jvm+=(-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges)
fi
java "${jvm[@]}" -Dfukuii.datadir="$run/datadir" \
  -Dfukuii.network.automatic-port-forwarding=false -jar "$jar" "$network" >"$log" 2>&1 &
pid=$!
stop() {
  kill "$pid" 2>/dev/null || true
  for _ in $(seq 1 60); do kill -0 "$pid" 2>/dev/null || return 0; sleep 1; done
  kill -9 "$pid" 2>/dev/null || true
}
trap stop EXIT

http="http://127.0.0.1:$http_port"
python3 -I "$here/health.py" wait --rpc "$http" --block 0 --deadline 180 >/dev/null || {
  echo "defaults_exposure: JSON-RPC did not come up on $http within 180 s" >&2
  tail -n 40 "$log" >&2
  exit 1
}
kill -0 "$pid" 2>/dev/null || { echo "defaults_exposure: the node exited" >&2; exit 1; }
# Let the P2P server and discovery bind before the sockets are read.
sleep 10

python3 -I "$here/exposure.py" --defaults --http "$http" --ws "ws://127.0.0.1:8552/" --pid "$pid" \
  --allow-public tcp:30303 --allow-public udp:30303 \
  --family "$family" --commit "$commit" --report-dir "$out"
