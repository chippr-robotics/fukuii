#!/usr/bin/env python3
"""fukuii's discv5 against real go-ethereum nodes (spec 041, T016, T025 and T031).

    python3 -I scripts/discv5-interop/run.py [requests|search|found|suite|together]

Five parts, all by default:

  requests  PING, FINDNODE and the record request, across restarts of either side. go-ethereum runs beside a second
            discv5 node from its tools, for FINDNODE to return.
  search    fukuii knows one bootstrap node, which speaks discv5 only, and has to find five go-ethereum nodes of its
            chain through it. It must find a sixth, of another chain, and not offer it for dialling.
  found     The whole node, which dials nobody, and a go-ethereum node know the same bootstrap node and nothing of each
            other. go-ethereum must find fukuii over discv5 and become its peer. With `discovery.host`, and without.
  suite     go-ethereum's own tests of discv4 and discv5, against the whole node with its default settings.
            Over both it must give the same record. Then again without `discovery.host`.
  together  Three whole nodes on one network: two know the first as an `enode://` bootstrap node. All must become peers,
            with default settings, with discv4 alone and with both, and again after the first is restarted.

go-ethereum runs in Docker with discv5 only, on an internal network without a way out. In the first two parts fukuii's
side (src/probe, Discv5Interop and Discv5Search) runs on this host and binds the host's address on that network. In the
others it runs in Docker too. Nothing is published, keys live in a temporary
directory or in the containers, and everything is removed at the end.

Needs Docker, a JDK and sbt. `FUKUII_PROBE_CP`, the output of `sbt "export Probe / fullClasspath"`, skips sbt.
Exit status: 0 all cases pass, 1 a case failed, 2 the test could not run.
"""

import json
import os
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
GETH = "ethereum/client-go:v1.17.12@sha256:0574f31f1fa9b8327b59eea5ec347c4d3e9ea9ec63e958c8ed0c7a2c9d0a31e2"
TOOLS = "ethereum/client-go:alltools-v1.17.12@sha256:9f526045fda8d0623ccdb7da454312d5740673aece19c990d6d7dd1c80240fc1"
JAVA = "eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb"
NAME = f"discv5-interop-{os.getpid()}"
NET, NODE, OTHER = NAME, f"{NAME}-geth", f"{NAME}-other"
BOOTNODE, SAME_CHAIN, OTHER_CHAIN = f"{NAME}-bootnode", [f"{NAME}-geth{n}" for n in range(1, 6)], f"{NAME}-geth6"
FUKUII, TESTER, NET2 = f"{NAME}-fukuii", f"{NAME}-tester", f"{NAME}-2"
TOGETHER = [FUKUII, f"{NAME}-fukuii2", f"{NAME}-fukuii3"]
CONTAINERS = [NODE, OTHER, BOOTNODE, *SAME_CHAIN, OTHER_CHAIN, *TOGETHER, TESTER]
LIMITS = ["--memory", "512m", "--memory-swap", "512m", "--cpus", "2", "--pids-limit", "256"]
PORT = 30399
SEARCH_SECONDS = 180
TOGETHER_SECONDS = 240
LOGBACK = """<configuration><appender name="E" class="ch.qos.logback.core.ConsoleAppender"><target>System.err</target>
<encoder><pattern>%d %level %logger{0} %msg%n</pattern></encoder></appender>
<logger name="com.chipprbots.scalanet.discovery" level="DEBUG"/>
<logger name="com.chipprbots.ethereum.network" level="INFO"/>
<root level="WARN"><appender-ref ref="E"/></root></configuration>"""


def docker(*args: str, check: bool = True) -> str:
    done = subprocess.run(["docker", *args], capture_output=True, text=True)
    if check and done.returncode:
        raise RuntimeError(f"docker {args[0]}: {done.stderr.strip()}")
    return done.stdout.strip()


def until(what: str, seconds: float, probe):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if value := probe():
            return value
        time.sleep(0.5)
    raise RuntimeError(f"timed out: {what}")


def address_of(container: str) -> str:
    return docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", container)


def node_info(node: str) -> dict:
    """What go-ethereum says of itself, once it is up."""

    def ask() -> dict | None:
        out = docker("exec", node, "geth", "attach", "--exec", "JSON.stringify(admin.nodeInfo)", check=False)
        # Until it is up, there is an error message in place of a string.
        return json.loads(json.loads(out)) if out.startswith('"') else None

    return until(f"the start of {node}", 60, ask)


def public_key(info: dict) -> str:
    return info["enode"].split("//")[1].split("@")[0]


def start_geth(name: str, bootnode: str = "", options: str = "--networkid 7041041") -> None:
    # Its record must name its address: without one it says 127.0.0.1, which nobody may pass on.
    command = (f"exec geth {options} --bootnodes={bootnode} --discovery.dns= --discovery.v4=false --discovery.v5=true "
               "--nat extip:$(hostname -i) --cache 64 --maxpeers 5 --syncmode full")  # fmt: skip
    docker("run", "-d", "--name", name, "--network", NET, *LIMITS, "--entrypoint", "sh", GETH, "-c", command)


def start_bootnode() -> str:
    """Start a node that speaks discv5 only. Returns its record."""
    listen = "exec devp2p discv5 listen --addr 0.0.0.0:30303 --extaddr $(hostname -i):30303"
    docker("run", "-d", "--name", BOOTNODE, "--network", NET, *LIMITS, "--entrypoint", "sh", TOOLS, "-c", listen)
    # The first thing it prints.
    return until("the bootstrap node's record", 30, lambda: next(
        (word for word in docker("logs", BOOTNODE).split() if word.startswith("enr:")), None))  # fmt: skip


HOST = "discovery.host = ${ADDRESS}"


def start_fukuii(cp: str, tmp: Path, bootnodes: str = "", network: str = HOST, name: str = FUKUII) -> str:
    """Start the whole node, on Ethereum mainnet at the genesis block. Returns its public key.

    @param network: settings for fukuii.network. ADDRESS is the address of the container.
    """
    conf = tmp / name
    conf.mkdir(exist_ok=True)
    (conf / "eth.conf").write_text(f"""include classpath("conf/eth.conf")
fukuii {{
  datadir = "/tmp/datadir"
  blockchains.eth {{ network-id = 7041041, bootstrap-nodes = [{bootnodes}], dns-discovery-domains = [] }}
  network {{ {network} }}
}}""")
    (conf / "logback.xml").write_text(LOGBACK)
    # The classes are in the repository and in the cache of the build.
    folders = {str(REPO)} | {entry.split("/https/")[0] for entry in cp.split(":") if "/https/" in entry}
    mounts = [arg for folder in sorted(folders) for arg in ("-v", f"{folder}:{folder}:ro")]
    java = ("export ADDRESS=$(hostname -i); exec java -Xmx300m -XX:+UseSerialGC -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges "
            f"-Dfukuii.conf.dir=/conf -Dlogback.configurationFile=/conf/logback.xml -cp '{cp}' "
            "com.chipprbots.ethereum.App eth")  # fmt: skip
    docker("run", "-d", "--name", name, "--network", NET, *LIMITS, *mounts, "-v", f"{conf}:/conf:ro",
           "--user", str(os.getuid()), "-e", "HOME=/tmp", "-w", "/tmp", "--entrypoint", "sh", JAVA, "-c", java)  # fmt: skip
    # The second line of the file; the first is the private key.
    return until("fukuii's key", 60, lambda: docker("exec", name, "sed", "-n", "2p", "/tmp/datadir/node.key", check=False))


def logs(tmp: Path) -> str:
    """The last lines of both sides."""
    file = tmp / "fukuii.log"
    ours = file.read_text().splitlines()[-40:] if file.exists() else []
    parts = ["--- fukuii", *ours]
    for name in docker("ps", "-a", "--filter", f"name={NAME}-", "--format", "{{.Names}}", check=False).split():
        theirs = subprocess.run(["docker", "logs", "--tail", "15", name], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        parts += [f"--- {name}", theirs.stdout]
    return "\n".join(parts)


class Fukuii:
    """One run of a program of fukuii's in src/probe, which ends with its input."""

    def __init__(self, classpath: str, tmp: Path, program: str, *args: str):
        java = ["java", "-Xmx256m", "-XX:+IgnoreUnrecognizedVMOptions", "-XX:+UnlockDiagnosticVMOptions"]
        java += ["-XX:-ReduceAllocationMerges"]  # JDK 25 miscompiles with it
        java += [f"-Dlogback.configurationFile={tmp / 'logback.xml'}", "-cp", classpath]
        java += [f"com.chipprbots.ethereum.probe.{program}", *args]
        self.log = open(tmp / "fukuii.log", "a")
        self.process = subprocess.Popen(java, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log, text=True)

    def read(self) -> dict:
        for line in self.process.stdout:
            if line.startswith("@@ "):
                return dict(part.split("=", 1) for part in line[3:].split() if "=" in part)
        raise RuntimeError("fukuii's side ended")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.process.stdin.close()
        try:
            self.process.wait(15)
        except subprocess.TimeoutExpired:
            self.process.kill()
        self.log.close()


class Endpoint(Fukuii):
    """fukuii's endpoint, which sends the requests it is told to."""

    def __init__(self, classpath: str, tmp: Path, key: str, host: str, enode: str, advertise: str):
        super().__init__(classpath, tmp, "Discv5Interop", str(tmp / key), host, str(PORT), enode, advertise)
        self.challenges = 0
        self.read()

    def ask(self, request: str) -> dict:
        self.process.stdin.write(request + "\n")
        self.process.stdin.flush()
        answer = self.read()
        answer["handshake"] = int(answer["challenges"]) > self.challenges
        self.challenges = int(answer["challenges"])
        return answer


def classpath() -> str:
    if given := os.environ.get("FUKUII_PROBE_CP"):
        return given
    print("building fukuii's side ...", flush=True)
    done = subprocess.run(["sbt", "--no-colors", "export Probe / fullClasspath"], cwd=REPO, capture_output=True, text=True)
    lines = [line for line in done.stdout.splitlines() if ".jar" in line and not line.startswith("[")]
    if done.returncode or not lines:
        raise RuntimeError("sbt: " + done.stdout[-2000:])
    return lines[-1]


def requests(cp: str, tmp: Path, host: str) -> bool:
    start_geth(NODE)
    geth_ip = address_of(NODE)
    info = node_info(NODE)
    enode = f"enode://{public_key(info)}@{geth_ip}:30303"
    # The second node: it joins through go-ethereum, which then hands out its record.
    start = f"exec devp2p discv5 listen --addr 0.0.0.0:30303 --extaddr $(hostname -i):30303 --bootnodes {enode}"
    docker("run", "-d", "--name", OTHER, "--network", NET, *LIMITS, "--entrypoint", "sh", TOOLS, "-c", start)

    failed = []
    times = []

    def case(title: str, fukuii: Endpoint, request: str, handshake: bool = False, others: bool = False) -> None:
        # Only a node go-ethereum has checked is handed out, so its first record may take some seconds.
        end = time.monotonic() + (40 if others else 0)
        while True:
            answer = fukuii.ask(request)
            if answer["handshake"]:
                times.append(int(answer["micros"]) / 1000)
            if answer["ok"] != "true" or not others or answer.get("ids") or time.monotonic() > end:
                break
            time.sleep(1)
        problems = []
        if answer["ok"] != "true":
            problems.append("no answer")
        elif request == "ping" and answer["observed"] != f"{host}:{PORT}":
            problems.append(f"it sees us at {answer['observed']}")
        elif request == "findnode" and answer["complete"] != "true":
            problems.append("not all packets came")
        elif request == "findnode" and others and not answer["ids"]:
            problems.append("no node in the answer")
        elif request == "enr" and answer["record"] != current["enr"]:
            problems.append(f"another record: {answer['record']}")
        if answer["handshake"] != handshake:
            problems.append("a handshake was " + ("expected" if handshake else "not expected"))
        print(f"{'FAIL' if problems else 'PASS'}  {title}: {request} ({answer['ms']} ms) {'; '.join(problems)}", flush=True)
        if problems:
            failed.append(title)

    current = info
    with Endpoint(cp, tmp, "a.key", host, enode, "address") as fukuii:
        case("first contact", fukuii, "ping", handshake=True)
        case("in a session", fukuii, "enr")
        case("in a session", fukuii, "findnode", others=True)
        docker("restart", "-t", "5", NODE)
        current = node_info(NODE)
        if address_of(NODE) != geth_ip:
            raise RuntimeError("go-ethereum has another address after its restart")
        case("go-ethereum restarted", fukuii, "ping", handshake=True)
        case("go-ethereum restarted", fukuii, "enr")
        case("go-ethereum restarted", fukuii, "findnode")
    with Endpoint(cp, tmp, "a.key", host, enode, "address") as fukuii:
        case("fukuii restarted", fukuii, "enr", handshake=True)
        case("fukuii restarted", fukuii, "ping")
        case("fukuii restarted", fukuii, "findnode")
    with Endpoint(cp, tmp, "b.key", host, enode, "no-address") as fukuii:
        case("no address in our record", fukuii, "findnode", handshake=True)
        case("no address in our record", fukuii, "ping")
        case("no address in our record", fukuii, "enr")
    print(f"time to answer a challenge, in ms: {', '.join(f'{t:.1f}' for t in times)}")
    return not failed


def search(cp: str, tmp: Path, host: str) -> bool:
    bootnode = start_bootnode()
    for name in SAME_CHAIN:
        start_geth(name, bootnode)
    start_geth(OTHER_CHAIN, bootnode, "--sepolia --ipcpath /root/.ethereum/geth.ipc")
    wanted = {public_key(node_info(name)): name for name in SAME_CHAIN}
    stranger = public_key(node_info(OTHER_CHAIN))

    datadir = tmp / "datadir"
    datadir.mkdir()
    begin = time.monotonic()
    offered: dict[str, float] = {}
    strangers_found = 0
    complete = None
    # A search that stops giving candidates ends here, as it ends the program and with it its output.
    with Fukuii(cp, tmp, "Discv5Search", host, str(PORT), bootnode, str(datadir)) as fukuii:
        watchdog = threading.Timer(SEARCH_SECONDS, fukuii.process.kill)
        watchdog.start()
        try:
            # Once all are found, go on until the sixth was found too, and then for some lookups more.
            while complete is None or time.monotonic() < complete + 20:
                line = fukuii.read()
                candidate = line.get("candidate")
                if candidate and candidate not in offered:
                    offered[candidate] = time.monotonic() - begin
                    print(f"      offered {wanted.get(candidate, 'another node')}", flush=True)
                strangers_found = int(line["other-chain"])
                if complete is None and wanted.keys() <= offered.keys() and strangers_found:
                    complete = time.monotonic()
        except RuntimeError as error:
            print(f"      {error} after {time.monotonic() - begin:.0f} s")
        finally:
            watchdog.cancel()

    found = sorted(offered[key] for key in wanted if key in offered)
    checks = {
        f"found {len(found)} of 5 nodes of our chain through one discv5 bootstrap node, "
        f"after {', '.join(f'{t:.1f}' for t in found)} s": len(found) == 5,
        f"found the sixth, of another chain (seen {strangers_found} times)": strangers_found > 0,
        "did not offer it for dialling": stranger not in offered,
        "offered nobody else": not offered.keys() - wanted.keys() - {stranger},
    }
    for title, passed in checks.items():
        print(f"{'PASS' if passed else 'FAIL'}  search: {title}", flush=True)
    return all(checks.values())


def found(cp: str, tmp: Path, host: str) -> bool:
    return all([found_with(cp, tmp, HOST, "with discovery.host"), found_with(cp, tmp, "", "without it")])


def found_with(cp: str, tmp: Path, network: str, case: str) -> bool:
    bootnode = start_bootnode()
    start_geth(NODE, bootnode)
    node_info(NODE)
    begin = time.monotonic()
    fukuii = start_fukuii(cp, tmp, f'"{bootnode}"', network + """
    discovery { discv4-enabled = false, discv5-enabled = true }
    peer { min-outgoing-peers = 0, max-outgoing-peers = 0 }""")

    def peer() -> dict | None:
        out = docker("exec", NODE, "geth", "attach", "--exec", "JSON.stringify(admin.peers)")
        # Those that have agreed on the chain have a version there.
        agreed = [p for p in json.loads(json.loads(out)) if isinstance(p["protocols"].get("eth"), dict)]
        return agreed[0] if agreed else None

    title = f"{case}: go-ethereum found fukuii through the bootstrap node, connected and agreed on the chain"
    try:
        info = until("a peer", 120, peer)
    except RuntimeError as error:
        print(f"FAIL  found: {title}: {error}\n{logs(tmp)}", flush=True)
        docker("rm", "-f", "-v", FUKUII, NODE, BOOTNODE)
        return False
    checks = {
        f"{title}, after {time.monotonic() - begin:.1f} s": public_key(info) == fukuii,
        f"{case}: go-ethereum made the connection": not info["network"]["inbound"],
    }
    for text, passed in checks.items():
        print(f"{'PASS' if passed else 'FAIL'}  found: {text}", flush=True)
    docker("rm", "-f", "-v", FUKUII, NODE, BOOTNODE)
    return all(checks.values())


def suite(cp: str, tmp: Path, host: str) -> bool:
    return all([suite_against(cp, tmp, HOST, "with discovery.host"), suite_against(cp, tmp, "", "without it")])


def suite_against(cp: str, tmp: Path, network: str, title: str) -> bool:
    fukuii = start_fukuii(cp, tmp, network=network)
    enode = f"enode://{fukuii}@{address_of(FUKUII)}:30303"
    # The tests come from two addresses, in two networks.
    docker("network", "create", "--internal", NET2)
    docker("run", "-d", "--name", TESTER, "--network", NET, *LIMITS, "--entrypoint", "sleep", TOOLS, "600")
    for name in (FUKUII, TESTER):
        docker("network", "connect", NET2, name)

    def record(protocol: str, command: str) -> str:
        out = docker("exec", TESTER, "devp2p", protocol, command, enode, check=False)
        return out if out.startswith("enr:") else ""

    records = {
        until("its record over discv4", 60, lambda: record("discv4", "requestenr")),
        until("its record over discv5", 60, lambda: record("discv5", "resolve")),
    }
    print(f"{'PASS' if len(records) == 1 else 'FAIL'}  suite: {title}: one record over both protocols", flush=True)
    addresses = docker("exec", TESTER, "hostname", "-i").split()
    passed = len(records) == 1
    for protocol, target in {"discv4": ["--remote", enode], "discv5": [enode]}.items():
        test = [protocol, "test", "--tap", "--listen1", addresses[0], "--listen2", addresses[1], *target]
        out = docker("exec", TESTER, "devp2p", *test, check=False).splitlines()
        # `ok 1 Ping`, or `not ok 1 Ping`
        results = [line for line in out if line.startswith(("ok ", "not ok "))]
        for line in results:
            print(f"{'PASS' if line.startswith('ok') else 'FAIL'}  suite: {title}: {protocol} {line.split('ok ')[1]}", flush=True)
        passed &= bool(results) and all(line.startswith("ok") for line in results)
    docker("rm", "-f", "-v", FUKUII, TESTER)
    docker("network", "rm", NET2)
    return passed


def peers(node: str) -> int | None:
    """How many peers a fukuii node says it has; none until it is up."""
    call = '{"jsonrpc":"2.0","id":1,"method":"net_peerCount","params":[]}'
    request = f"POST / HTTP/1.0\\r\\nHost: localhost\\r\\nContent-Type: application/json\\r\\nContent-Length: {len(call)}\\r\\n\\r\\n{call}"
    ask = f"exec 3<>/dev/tcp/127.0.0.1/8546; printf '{request}' >&3; timeout 5 cat <&3"
    answer = docker("exec", node, "bash", "-c", ask, check=False)
    return int(json.loads(answer.splitlines()[-1])["result"], 16) if '"result"' in answer else None


def together(cp: str, tmp: Path, host: str) -> bool:
    passed = True

    def all_connect(title: str) -> None:
        nonlocal passed
        begin = time.monotonic()
        try:
            until("peers", TOGETHER_SECONDS, lambda: all(peers(name) == len(TOGETHER) - 1 for name in TOGETHER))
            print(f"PASS  together: {title}, after {time.monotonic() - begin:.0f} s", flush=True)
        except RuntimeError:
            passed = False
            print(f"FAIL  together: {title}: their peers are {[peers(name) for name in TOGETHER]}", flush=True)

    cases = {
        "default settings": "",
        "discv4": "discovery.discv5-enabled = false",
        "discv4 and discv5": "discovery.discv5-enabled = true",
    }
    for title, network in cases.items():
        first, *others = TOGETHER
        key = start_fukuii(cp, tmp, network=network, name=first)
        for name in others:
            start_fukuii(cp, tmp, f'"enode://{key}@{address_of(first)}:30303"', network, name)
        all_connect(f"{title}: three nodes connect")
        docker("restart", "-t", "10", first)
        all_connect(f"{title}: again after the bootstrap node was restarted")
        docker("rm", "-f", "-v", *TOGETHER)
    return passed


def run(tmp: Path, parts: list) -> bool:
    cp = classpath()
    (tmp / "logback.xml").write_text(LOGBACK)
    for image in (GETH, TOOLS, JAVA):
        docker("pull", "--quiet", image)
    docker("network", "create", "--internal", NET)
    host = json.loads(docker("network", "inspect", NET))[0]["IPAM"]["Config"][0]["Gateway"]
    passed = True
    for part in parts:
        if not part(cp, tmp, host):
            passed = False
            print(logs(tmp))
        docker("rm", "-f", "-v", *CONTAINERS, check=False)
    return passed


def main() -> int:
    every = {part.__name__: [part] for part in (requests, search, found, suite, together)}
    parts = (every | {"": [part for [part] in every.values()]}).get(" ".join(sys.argv[1:]))
    if parts is None:
        print(__doc__, file=sys.stderr)
        return 2
    signals = (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)
    for number in signals:
        signal.signal(number, lambda *_: sys.exit(2))
    with tempfile.TemporaryDirectory(prefix="discv5-interop-") as tmp:
        try:
            return 0 if run(Path(tmp), parts) else 1
        except (RuntimeError, OSError, ValueError, KeyError) as error:
            print(f"cannot run: {error}\n{logs(Path(tmp))}", file=sys.stderr)
            return 2
        finally:
            for number in signals:
                signal.signal(number, signal.SIG_IGN)
            docker("rm", "-f", "-v", *CONTAINERS, check=False)
            docker("network", "rm", NET, NET2, check=False)


if __name__ == "__main__":
    sys.exit(main())
