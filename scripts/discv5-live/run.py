#!/usr/bin/env python3
"""Discovery on a public network (spec 041: T035, T036 and T038). The nodes contact other people's nodes.

    python3 -I scripts/discv5-live/run.py find   --fukuii JAR [--address IP] [--rounds 3]
    python3 -I scripts/discv5-live/run.py peers  --fukuii JAR --previous JAR [--starts 3] [--minutes 10]
    python3 -I scripts/discv5-live/run.py soak   --fukuii JAR [--hours 24]
    python3 -I scripts/discv5-live/run.py report --run DIR     the table of a soak, also while it runs
    python3 -I scripts/discv5-live/run.py stop                 stop whatever this script has started

  find   T035. Three nodes: two without discv4 whose only bootstrap node is the third, which has both protocols and the
         network's own bootstrap nodes. The two must become peers of each other. They know no DNS list and nothing from
         earlier. Fresh nodes in every round. A minute or two a round, 10 minutes at most.
  peers  T036. A fresh node of this build with both protocols, then one of the previous release, in turns so that they
         do not compete for the same peers: how many peers after 10 minutes. About 65 minutes with three starts each.
  soak   T038. One node with both protocols for 24 hours. Every hour: the heap after a full collection, the memory
         outside of it, what every bounded store holds, and the log lines that repeat.

JAR is what `sbt assembly` builds, or a folder of a distribution. Each node is a unit `discv5-live-*` of the user's
systemd with a memory limit, its own folder and its own ports (from --base-port, 30510). It ends with the test, on
SIGTERM to the script, and after a set time in any case. Tests run one after another: a second one does not start while
one runs, nor with too little free memory. No node asks the router for a port or for its address, and what is not P2P
listens on 127.0.0.1 only.

With --detach the script runs as a unit itself, `discv5-live-run`, and writes to result.txt in the folder of the run.
With --dry-run it prints the commands. Folders are under --work (~/work/discv5-live), one for each run; the nodes' data
is deleted at the end, unless --keep-data.
Exit status: 0 passed, 1 failed, 2 could not run.
"""

import argparse
import collections
import csv
import fcntl
import json
import os
import re
import shutil
import signal
import socket
import statistics
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

PREFIX = "discv5-live"
RESERVE_MB = 2500  # to leave free for the rest of the host
P2P, RPC, ADMIN, METRICS, ENGINE = range(5)

# What a class of objects stands for, and how many of them there may be: the limits in the code. Two of them have none
# there, and get twice what is to be expected: the nodes with a request (256 requests) and the UDP channels (2048 that
# others open, and those of discv4's own requests).
CLASSES = {
    "v5.SessionStore$ActiveSession": ("v5 sessions", 1024),
    "v5.SessionStore$OpenChallenge": ("v5 challenges", 16384),
    "v5.Call": ("v5 open requests", 256),
    "v5.DiscoveryNetwork$Turns$Line": ("v5 nodes with a request", 512),
    "v4.Discv4SyncResponder$RateLimiter": ("v4 request limits", 4096 + 2),
    "udp.StaticUDPPeerGroup$ChannelImpl": ("UDP channels", 4096),
    "discovery.AddressVotes$Vote": ("votes on our address", 2 * 256),
    "discovery.DialCandidates$Known": ("nodes to dial", 4096),
}
# The gauge app_network_discovery_remembered, by protocol and store. The stores of discv4 have no fixed number: they must
# not grow. "ours" has 64 places, and more for the bootstrap nodes.
STORES = {
    "v5 table": 17 * 26, "v5 ours": 64 + 64, "v5 waiting": 64, "v5 offers": 2 * 256, "v5 offered": 4096, "v5 unreported": 1024,
    "v5 connected": 64, "v4 bonds": None, "v4 bonding": None, "v4 record-requests": None, "v4 elsewhere": None,
    "v4 callers": None,
}  # fmt: skip


def say(text: str) -> None:
    print(text, flush=True)


def systemctl(*args: str) -> str:
    return subprocess.run(["systemctl", "--user", *args], capture_output=True, text=True).stdout.strip()


def free_mb() -> int:
    return int(re.search(r"MemAvailable:\s+(\d+)", Path("/proc/meminfo").read_text())[1]) // 1024


def own_address() -> str:
    """The address of this host on its network. Nothing is sent."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.connect(("192.0.2.1", 9))
        return s.getsockname()[0]


class Node:
    """One fukuii node as a unit of systemd."""

    def __init__(self, run: "Run", name: str, build: Path, number: int, heap: int, limit: int, settings: str, seconds: float):
        self.name, self.unit, self.dir = name, f"{PREFIX}-{name}", run.dir / name
        self.args, self.limit = run.args, limit
        self.ports = [run.args.base_port + 10 * number + offset for offset in range(5)]
        network = run.args.network
        self.conf = f"""include classpath("conf/{network}.conf")
fukuii {{
  datadir = "{self.dir}/data"
  admin.port = {self.ports[ADMIN]}
  metrics {{ enabled = true, port = {self.ports[METRICS]}, interface = "127.0.0.1" }}
  network {{
    server-address {{ port = {self.ports[P2P]}, external-ip-detection = none }}
    automatic-port-forwarding = false
    discovery.port = {self.ports[P2P]}
    rpc.http {{ interface = "127.0.0.1", port = {self.ports[RPC]}, apis = "eth,net,web3,admin" }}
    engine-api {{ interface = "127.0.0.1", port = {self.ports[ENGINE]} }}
  }}
  {settings.replace("NETWORK", network)}
}}
"""
        classpath = f"{build}/lib/*" if build.is_dir() else str(build)
        # JDK 25 miscompiles with ReduceAllocationMerges.
        java = [run.args.java, f"-Xmx{heap}m", "-Xss8M", "-XX:+UseG1GC", "-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges",
                "-XX:NativeMemoryTracking=summary", "-XX:+ExitOnOutOfMemoryError", f"-Dfukuii.conf.dir={self.dir}/conf",
                # As a property, because logging starts before the file above is read.
                f"-Dlogging.logs-dir={self.dir}/logs",
                "-cp", classpath, "com.chipprbots.ethereum.App", network]  # fmt: skip
        unit = ["systemd-run", "--user", "--quiet", "--collect", f"--unit={self.unit}", f"--working-directory={self.dir}",
                "-p", f"MemoryMax={limit}M", "-p", "MemorySwapMax=0", "-p", "TimeoutStopSec=120", "-p", "Nice=5",
                "-p", f"RuntimeMaxSec={int(seconds)}", "-p", f"StandardOutput=append:{self.dir}/out.log",
                "-p", f"StandardError=append:{self.dir}/out.log"]  # fmt: skip
        self.command = [*unit, *java]

    def start(self) -> None:
        if self.args.dry_run:
            say(f"# {self.dir}/conf/{self.args.network}.conf\n{self.conf}{' '.join(self.command)}\n")
            return
        for port in self.ports:
            for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
                with socket.socket(socket.AF_INET, kind) as s:
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    s.bind(("0.0.0.0", port))  # raises if it is in use
        (self.dir / "conf").mkdir(parents=True)
        (self.dir / "conf" / f"{self.args.network}.conf").write_text(self.conf)
        subprocess.run(self.command, check=True)

    def stop(self) -> None:
        if not self.args.dry_run:
            systemctl("stop", f"{self.unit}.service")
            if not self.args.keep_data:
                shutil.rmtree(self.dir / "data", ignore_errors=True)

    def pid(self) -> int:
        """Raises once the node has ended."""
        pid = int(systemctl("show", "-P", "MainPID", f"{self.unit}.service") or 0)
        if not pid:
            raise RuntimeError(f"{self.name} has ended; see {self.dir}/out.log")
        return pid

    def rpc(self, method: str):
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": []}).encode()
        request = urllib.request.Request(f"http://127.0.0.1:{self.ports[RPC]}", body, {"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=10) as answer:
                return json.load(answer).get("result")
        except (OSError, ValueError):
            self.pid()
            return None

    def key(self) -> str:
        """Its public key: the second line of the file."""
        file = self.dir / "data" / "node.key"
        end = time.monotonic() + 120
        while time.monotonic() < end:
            lines = file.read_text().split() if file.exists() else []
            if len(lines) > 1:
                return lines[1]
            self.pid()
            time.sleep(1)
        raise RuntimeError(f"{self.name} has no key; see {self.dir}/out.log")

    def jcmd(self, *command: str) -> str:
        jcmd = Path(shutil.which(self.args.java) or self.args.java).resolve().with_name("jcmd")
        return subprocess.run([str(jcmd), str(self.pid()), *command], capture_output=True, text=True, timeout=300, check=True).stdout

    def metrics(self) -> str:
        with urllib.request.urlopen(f"http://127.0.0.1:{self.ports[METRICS]}/metrics", timeout=20) as answer:
            return answer.read().decode()


class Run:
    """The folder of one test, and its nodes."""

    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.dir = args.run or args.work / f"{args.test}-{time.strftime('%Y%m%d-%H%M%S')}"
        self.nodes: list[Node] = []

    def start(self, *nodes: Node) -> None:
        needed = sum(node.limit for node in nodes) + RESERVE_MB
        if not self.args.dry_run and free_mb() < needed:
            raise RuntimeError(f"{needed} MB of free memory needed, {free_mb()} MB there")
        for node in nodes:
            self.nodes.append(node)
            node.start()

    def stop(self) -> None:
        while self.nodes:
            self.nodes.pop().stop()


BOTH = "network.discovery { discovery-enabled = true, discv4-enabled = true, discv5-enabled = true }"


def find(run: Run) -> bool:
    args = run.args
    address = args.address or own_address()
    # The nodes are on one host: the two name the address at which they reach each other.
    here = f'network.discovery.host = "{address}"\n  sync.do-snap-sync = false'
    passed = 0
    for number in range(1, args.rounds + 1):
        seconds = args.limit_minutes * 60
        third = Node(run, f"find{number}-bootnode", args.fukuii, 0, 1024, 2048, f"{BOTH}\n  sync.do-snap-sync = false", seconds + 900)
        run.start(third)
        key = "KEY" if args.dry_run else third.key()
        only = f"""network.discovery {{ discovery-enabled = true, discv4-enabled = false, discv5-enabled = true, reuse-known-nodes = false }}
  {here}
  blockchains.NETWORK {{ bootstrap-nodes = ["enode://{key}@{address}:{third.ports[P2P]}"], dns-discovery-domains = [] }}"""
        two = [Node(run, f"find{number}-{n}", args.fukuii, n, 1024, 2048, only, seconds + 600) for n in (1, 2)]
        run.start(*two)
        if args.dry_run:
            run.stop()
            continue
        keys = [node.key() for node in two]
        begin = time.monotonic()
        took = None
        while took is None and time.monotonic() - begin < seconds:
            time.sleep(5)
            known = [{peer["id"] for peer in node.rpc("admin_peers") or []} for node in two]
            if keys[1] in known[0] and keys[0] in known[1]:
                took = time.monotonic() - begin
        passed += took is not None
        result = f"PASS  after {took:.0f} s" if took is not None else f"FAIL  not within {args.limit_minutes} minutes"
        say(f"find    round {number}  {result}")
        run.stop()
    if args.dry_run:
        return True
    say(f"find    {passed} of {args.rounds} rounds: two nodes without discv4 became peers through one bootstrap node")
    return passed == args.rounds


def judge_peers(counts: dict[str, list[list[int | None]]]) -> tuple[list[str], bool]:
    """The table, and whether the new build has at least as many peers as the other at the end."""
    lines = ["peers   build      start  " + "  ".join(f"{m:>3}" for m in range(1, max(len(r) for s in counts.values() for r in s) + 1)) + "   (minutes)"]
    for build, starts in counts.items():
        for number, row in enumerate(starts, 1):
            lines.append(f"peers   {build:<9}  {number:>5}  " + "  ".join(f"{'-' if c is None else c:>3}" for c in row))
    last = {build: [row[-1] or 0 for row in starts] for build, starts in counts.items()}
    new, previous = statistics.median(last["new"]), statistics.median(last["previous"])
    # No peers at all says that the test did not work.
    passed = new > 0 and new >= previous
    lines.append(f"peers   {'PASS' if passed else 'FAIL'}  at the end: new {last['new']}, previous {last['previous']}; the medians count")
    return lines, passed


def peers(run: Run) -> bool:
    args = run.args
    counts: dict[str, list[list[int | None]]] = {"new": [], "previous": []}
    for number in range(1, args.starts + 1):
        # The previous release may not know the switches.
        for build, path, settings in (("new", args.fukuii, BOTH), ("previous", args.previous, "")):
            node = Node(run, f"peers-{build}{number}", path, 0, 3072, 5120, settings, args.minutes * 60 + 900)
            run.start(node)
            row: list[int | None] = []
            begin = time.monotonic()
            for minute in range(1, 0 if args.dry_run else args.minutes + 1):
                time.sleep(max(0.0, begin + 60 * minute - time.monotonic()))
                answer = node.rpc("net_peerCount")
                row.append(int(answer, 16) if answer else None)
            counts[build].append(row)
            run.stop()
            if row:
                say(f"peers   {build} build, start {number}: {row[-1]} peers after {args.minutes} minutes")
    if args.dry_run:
        return True
    lines, passed = judge_peers(counts)
    say("\n".join(lines))
    return passed


def read_histogram(text: str) -> tuple[int, dict[str, int]]:
    """The bytes in use, and how many objects there are of each of [[CLASSES]]."""
    total, counts = 0, collections.Counter()
    for line in text.splitlines():
        columns = line.split()
        if len(columns) >= 3 and columns[0] == "Total":
            total = int(columns[2])
        elif len(columns) >= 4 and columns[0].endswith(":"):
            for name, (store, _) in CLASSES.items():
                if columns[3].endswith("." + name):
                    counts[store] += int(columns[1])
    return total, {store: counts[store] for store, _ in CLASSES.values()}


def read_stores(metrics: str) -> dict[str, int]:
    found = {}
    for line in metrics.splitlines():
        if line.startswith("app_network_discovery_remembered{"):
            labels = dict(re.findall(r'(\w+)="([^"]*)"', line))
            found[f"{labels['protocol']} {labels['store']}"] = int(float(line.rsplit(" ", 1)[1]))
    return found


def normal(line: str) -> str | None:
    """A log line without what differs from one time to the next; none if it is not a warning or an error."""
    match = re.match(r"\S+ \S+ (WARN|ERROR)\s+\[(\S+)\] - (.*)", line)
    if not match:
        return None
    message = re.sub(r"\b(0x)?[0-9a-fA-F]{8,}\b", "#", match[3])
    return f"{match[1]} {match[2]} {re.sub(r'[0-9]+', '#', message)[:140]}"


def judge_soak(rows: list[dict[str, str]], repeats: dict[str, int], hours: int) -> tuple[list[str], bool]:
    """What there was after the first hours, at the end and at most, with the limit of each.

    A number has grown if its median in the last quarter is more than a quarter above the one in the second quarter; in
    the first the node fills up. Memory outside of discovery grows with the state of the chain too, so only the stores
    decide, and the log lines of discovery that come in more than half of the hours.
    """
    limits = dict(CLASSES.values()) | STORES
    lines = [f"soak    {'':<26}{'2nd quarter':>12}{'last quarter':>13}{'most':>9}{'limit':>8}"]
    passed = len(rows) >= hours
    quarter = max(1, len(rows) // 4)
    for name in rows[0] if rows else []:
        values = [float(row[name]) for row in rows if row[name] != ""]
        if name in ("hour", "peers") or not values:
            continue
        early, late = statistics.median(values[quarter : 2 * quarter] or values), statistics.median(values[-quarter:])
        limit = limits.get(name)
        too_many = limit is not None and max(values) > limit
        # Small numbers go up and down.
        grows = late > 1.25 * early and late - early > 20
        fails = name in limits and (too_many or (grows and limit is None))
        note = "  OVER ITS LIMIT" if too_many else "  grows" if grows else ""
        lines.append(f"soak    {name:<26}{early:>12.0f}{late:>13.0f}{max(values):>9.0f}{limit or '-':>8}{note}")
        passed &= not fails
    often = {line: count for line, count in repeats.items() if count > max(2, len(rows) / 2)}
    lines += [f"soak    in {count} of {len(rows)} hours: {line}" for line, count in sorted(often.items(), key=lambda e: -e[1])]
    passed &= not any("iscovery" in line or "scalanet" in line for line in often)
    missing = [name for name in limits if rows and name not in rows[0]]
    if missing:
        passed = False
        lines.append(f"soak    not measured: {', '.join(missing)}")
    if not any(int(row["peers"]) for row in rows):
        passed = False
        lines.append("soak    no peers at any time, so this says nothing")
    lines.append(f"soak    {'PASS' if passed else 'FAIL'}  {len(rows)} of {hours} hours")
    return lines, passed


def soak_table(folder: Path, hours: int) -> bool:
    file, log = folder / "soak.csv", folder / "repeats.json"
    rows = list(csv.DictReader(file.open())) if file.exists() else []
    lines, passed = judge_soak(rows, json.loads(log.read_text()) if log.exists() else {}, hours)
    say("\n".join(lines))
    return passed


def soak(run: Run) -> bool:
    args = run.args
    node = Node(run, "soak", args.fukuii, 0, 3072, 5632, BOTH, (args.hours + 1) * args.every + 900)
    run.start(node)
    if args.dry_run:
        return True
    repeats: collections.Counter[str] = collections.Counter()
    begin, since = time.monotonic(), time.time()
    with (run.dir / "soak.csv").open("w", newline="") as file:
        writer = None
        for hour in range(1, args.hours + 1):
            while (left := begin + args.every * hour - time.monotonic()) > 0:
                time.sleep(min(60, left))
                node.pid()
            # Counts what is alive, so it collects everything else first.
            heap, objects = read_histogram(node.jcmd("GC.class_histogram"))
            memory = node.jcmd("VM.native_memory", "summary")
            native = re.search(r"Total:.*committed=(\d+)KB", memory)
            heap_committed = re.search(r"Java Heap \(reserved=\d+KB, committed=(\d+)KB", memory)
            resident = re.search(r"VmRSS:\s+(\d+)", Path(f"/proc/{node.pid()}/status").read_text())
            in_heap = int(heap_committed[1]) // 1024 if heap_committed else 0
            row = {
                "hour": hour,
                "peers": int(node.rpc("net_peerCount") or "0x0", 16),
                "heap in use, MB": heap // 2**20,
                "outside the heap, MB": int(resident[1]) // 1024 - in_heap if resident else "",
                "of that the JVM, MB": int(native[1]) // 1024 - in_heap if native else "",
                **objects,
                **read_stores(node.metrics()),
            }
            if writer is None:
                writer = csv.DictWriter(file, row.keys())
                writer.writeheader()
            writer.writerow(row)
            file.flush()
            repeats.update(lines_since(node.dir / "out.log", since))
            since = time.time()
            (run.dir / "repeats.json").write_text(json.dumps(repeats, indent=1))
            say(f"soak    hour {hour}: {row['peers']} peers, heap {row['heap in use, MB']} MB, outside {row['outside the heap, MB']} MB")
    run.stop()
    return soak_table(run.dir, args.hours)


def lines_since(log: Path, since: float) -> set[str]:
    """The warnings and errors since then, each once."""
    start = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(since))
    with log.open(errors="replace") as file:
        return {text for line in file if line[:19] >= start and (text := normal(line))}


def arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("test", choices=["find", "peers", "soak", "report", "stop"])
    parser.add_argument("--fukuii", type=Path, help="the build to test")
    parser.add_argument("--previous", type=Path, help="peers: the previous release")
    parser.add_argument("--network", default="mordor")
    parser.add_argument("--address", help="find: where the nodes reach each other; default: this host on its network")
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--limit-minutes", type=int, default=10)
    parser.add_argument("--starts", type=int, default=3)
    parser.add_argument("--minutes", type=int, default=10)
    parser.add_argument("--hours", type=int, default=24)
    parser.add_argument("--every", type=int, default=3600, help="soak: the seconds of an hour, to try the script")
    parser.add_argument("--work", type=Path, default=Path.home() / "work" / PREFIX)
    parser.add_argument("--run", type=Path, help="the folder of this run")
    parser.add_argument("--base-port", type=int, default=30510)
    parser.add_argument("--java", default="java")
    parser.add_argument("--keep-data", action="store_true")
    parser.add_argument("--detach", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    for name in {"find": ["fukuii"], "peers": ["fukuii", "previous"], "soak": ["fukuii"], "report": ["run"]}.get(args.test, []):
        path = getattr(args, name)
        if path is None or not (args.dry_run or path.exists()):
            parser.error(f"{args.test} needs --{name} with an existing path")
        setattr(args, name, path.resolve())
    return args


def detach(run: Run) -> None:
    run.dir.mkdir(parents=True)
    out = run.dir / "result.txt"
    command = [sys.executable, "-I", str(Path(__file__).resolve()), *(a for a in sys.argv[1:] if a != "--detach"), "--run", str(run.dir)]
    subprocess.run(["systemd-run", "--user", "--quiet", "--collect", f"--unit={PREFIX}-run", "-p", "MemoryMax=300M",
                    "-p", "TimeoutStopSec=300", "-p", f"StandardOutput=append:{out}", "-p", f"StandardError=append:{out}",
                    f"--working-directory={Path.cwd()}", f"--setenv=PATH={os.environ['PATH']}", *command], check=True)  # fmt: skip
    say(f"started as {PREFIX}-run; the result will be in {out}")


def main() -> int:
    args = arguments()
    if args.test == "stop":
        # The script first: it stops its nodes.
        systemctl("stop", f"{PREFIX}-run.service")
        systemctl("stop", f"{PREFIX}-*.service")
        return 0
    if args.test == "report":
        return 0 if soak_table(args.run, args.hours) else 1
    run = Run(args)
    if args.detach and not args.dry_run:
        detach(run)
        return 0
    for number in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(number, lambda *_: sys.exit(2))
    lock = None
    try:
        if not args.dry_run:
            run.dir.mkdir(parents=True, exist_ok=True)
            lock = (args.work / "lock").open("w")
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return 0 if {"find": find, "peers": peers, "soak": soak}[args.test](run) else 1
    except BlockingIOError:
        print("cannot run: another test runs", file=sys.stderr)
        return 2
    except (RuntimeError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print(f"cannot run: {error}", file=sys.stderr)
        return 2
    finally:
        run.stop()


if __name__ == "__main__":
    sys.exit(main())
