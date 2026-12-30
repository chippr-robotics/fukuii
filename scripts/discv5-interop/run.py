#!/usr/bin/env python3
"""fukuii's discv5 against real go-ethereum nodes (spec 041, T016 and T025).

    python3 -I scripts/discv5-interop/run.py [requests|search]

Two parts, both by default:

  requests  PING, FINDNODE and the record request, across restarts of either side. go-ethereum runs beside a second
            discv5 node from its tools, for FINDNODE to return.
  search    fukuii knows one bootstrap node, which speaks discv5 only, and has to find five go-ethereum nodes of its
            chain through it. It must find a sixth, of another chain, and not offer it for dialling.

go-ethereum runs in Docker with discv5 only, on an internal network without a way out. fukuii's side (src/probe,
Discv5Interop and Discv5Search) runs on this host and binds the host's address on that network. Nothing is published,
keys live in a temporary directory, and everything is removed at the end.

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
NAME = f"discv5-interop-{os.getpid()}"
NET, NODE, OTHER = NAME, f"{NAME}-geth", f"{NAME}-other"
BOOTNODE, SAME_CHAIN, OTHER_CHAIN = f"{NAME}-bootnode", [f"{NAME}-geth{n}" for n in range(1, 6)], f"{NAME}-geth6"
CONTAINERS = [NODE, OTHER, BOOTNODE, *SAME_CHAIN, OTHER_CHAIN]
LIMITS = ["--memory", "512m", "--memory-swap", "512m", "--cpus", "2", "--pids-limit", "256"]
PORT = 30399
SEARCH_SECONDS = 180
LOGBACK = """<configuration><appender name="E" class="ch.qos.logback.core.ConsoleAppender"><target>System.err</target>
<encoder><pattern>%d %level %logger{0} %msg%n</pattern></encoder></appender>
<logger name="com.chipprbots.scalanet.discovery" level="DEBUG"/>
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
    listen = "exec devp2p discv5 listen --addr 0.0.0.0:30303 --extaddr $(hostname -i):30303"
    docker("run", "-d", "--name", BOOTNODE, "--network", NET, *LIMITS, "--entrypoint", "sh", TOOLS, "-c", listen)
    # The first thing it prints is its record.
    bootnode = until("the bootstrap node's record", 30, lambda: next(
        (word for word in docker("logs", BOOTNODE).split() if word.startswith("enr:")), None))  # fmt: skip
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


def run(tmp: Path, parts: list) -> bool:
    cp = classpath()
    (tmp / "logback.xml").write_text(LOGBACK)
    for image in (GETH, TOOLS):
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
    parts = {"requests": [requests], "search": [search], "": [requests, search]}.get(" ".join(sys.argv[1:]))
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
            docker("network", "rm", NET, check=False)


if __name__ == "__main__":
    sys.exit(main())
