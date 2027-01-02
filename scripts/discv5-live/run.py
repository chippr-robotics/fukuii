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
         outside of it, what every bounded store holds, the CPU time, messages, lookups and nodes found since the last
         reading, and the log lines that repeat. Its heap has its full size from the start, so that what the process
         holds beyond it is outside the heap. No metric counts UDP packets; the messages are those of the peers.
         Fewer than 24 hours, or hours shorter than 3600 s, are a trial and never a PASS.

JAR is what `sbt assembly` builds, or a folder of a distribution. Each node is a unit `discv5-live-*` of the user's
systemd with a memory limit, its own folder and its own ports (from --base-port, 30510). It ends with the test, on
SIGTERM to the script, and after a set time in any case. Tests run one after another: a second one of the same user does
not start while one runs, nor with too little free memory. No node asks the router for a port or for its address, and what is not P2P
listens on 127.0.0.1 only.

With --detach the script runs as a unit itself, `discv5-live-run`, and writes to result.txt in the folder of the run.
With --dry-run it prints the commands. Folders are under --work (~/work/discv5-live), one for each run; the nodes' data
is deleted at the end, unless --keep-data. The tables are written as the readings come: table.txt and a .csv file.
Exit status: 0 passed, or a trial without a failure; 1 failed; 2 could not run.
"""

import argparse
import collections
import contextlib
import csv
import fcntl
import http.client
import itertools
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
import zipfile
from pathlib import Path

PREFIX = "discv5-live"
RESERVE_MB = 2500  # to leave free for the rest of the host
SIGNALS = (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)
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
# The gauge app_network_discovery_remembered, by protocol and store. "ours" has 64 places, and more for the bootstrap nodes.
STORES = {
    "v5 table": 17 * 26, "v5 ours": 64 + 64, "v5 waiting": 64, "v5 offers": 2 * 256, "v5 offered": 4096, "v5 unreported": 1024,
    "v5 connected": 64, "v5 callers": 1024, "v4 nodes": 16384, "v4 bonds": 32768, "v4 bonding": 1024, "v4 record-requests": 1024,
    "v4 elsewhere": 16384, "v4 callers": 32768,
}  # fmt: skip
# The age of the oldest bond of discv4 when it is read. A bond lasts 12 hours. After that it leaves within two minutes, the
# scan-interval, however long a lookup takes. The margin of 5 minutes leaves room for one that is missed on a busy host.
# If the node stops looking for expired bonds, the age goes on growing and passes the limit.
OLDEST = "oldest v4 bond, s"
OLDEST_LIMIT = 12 * 3600 + 300
HEAP, OUTSIDE = "heap in use, MB", "outside the heap, MB"
# Counters: how much more there is than at the last reading.
COUNTERS = {
    "messages sent": "app_network_messages_sent_counter_total",
    "messages received": "app_network_messages_received_counter_total",
    "v5 lookups": 'app_network_discovery_lookups_total{protocol="v5"}',
    "v5 nodes found": 'app_network_discovery_found_total{protocol="v5"}',
    "v4 nodes found": 'app_network_discovery_found_total{protocol="v4"}',
    # Attempts: a node that comes back counts again.
    "v4 records refused": 'app_network_discovery_rejected_total{protocol="v4",reason="record-limit"}',
    "v4 bonds refused": 'app_network_discovery_rejected_total{protocol="v4",reason="bond-limit"}',
    "v4 bondings refused": 'app_network_discovery_rejected_total{protocol="v4",reason="bonding-limit"}',
    "v4 callers refused": 'app_network_discovery_rejected_total{protocol="v4",reason="caller-limit"}',
}
COLUMNS = ["hour", "peers", HEAP, OUTSIDE, "of that the JVM, MB", "CPU, s", *COUNTERS,
           *(store for store, _ in CLASSES.values()), *STORES, OLDEST, "failed"]  # fmt: skip
# The loggers of discovery, also as logback shortens them: c.c.e.n.d.PeerDiscoveryManager, c.c.s.d.e.v5.DiscoveryService.
DISCOVERY = re.compile(r"(com|c)\.(chipprbots|c)\.((ethereum|e)\.(network|n)\.(discovery|d)|scalanet|s)\.")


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


class Ended(RuntimeError):
    """The node does not run any more."""


class Node:
    """One fukuii node as a unit of systemd."""

    def __init__(self, run: "Run", name: str, build: Path, number: int, heap: int, limit: int, settings: str, seconds: float, java: tuple = ()):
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
        command = [run.args.java, f"-Xmx{heap}m", *java, "-Xss8M", "-XX:+UseG1GC", "-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges",
                "-XX:NativeMemoryTracking=summary", "-XX:+ExitOnOutOfMemoryError", f"-Dfukuii.conf.dir={self.dir}/conf",
                # As a property, because logging starts before the file above is read.
                f"-Dlogging.logs-dir={self.dir}/logs",
                "-cp", classpath, "com.chipprbots.ethereum.App", network]  # fmt: skip
        unit = ["systemd-run", "--user", "--quiet", "--collect", f"--unit={self.unit}", f"--working-directory={self.dir}",
                "-p", f"MemoryMax={limit}M", "-p", "MemorySwapMax=0", "-p", "TimeoutStopSec=120", "-p", "Nice=5",
                "-p", f"RuntimeMaxSec={int(seconds)}", "-p", f"StandardOutput=append:{self.dir}/out.log",
                "-p", f"StandardError=append:{self.dir}/out.log"]  # fmt: skip
        self.command = [*unit, *command]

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
        show = ["systemctl", "--user", "show", "-P", "MainPID", f"{self.unit}.service"]
        pid = int(subprocess.run(show, capture_output=True, text=True, timeout=60, check=True).stdout)
        if not pid:
            raise Ended(f"{self.name} has ended; see {self.dir}/out.log")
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
            # No signal between the start of the unit and its place in the list, which has only those that we started.
            signal.pthread_sigmask(signal.SIG_BLOCK, SIGNALS)
            try:
                node.start()
                self.nodes.append(node)
            finally:
                signal.pthread_sigmask(signal.SIG_UNBLOCK, SIGNALS)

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


def peers_table(counts: dict[str, list[list[int | None]]]) -> list[str]:
    longest = max((len(row) for starts in counts.values() for row in starts), default=0)
    lines = ["peers   build      start  " + "  ".join(f"{m:>3}" for m in range(1, longest + 1)) + "   (minutes)"]
    for build, starts in counts.items():
        for number, row in enumerate(starts, 1):
            note = "   not valid: a reading failed" if None in row else ""
            lines.append(f"peers   {build:<9}  {number:>5}  " + "  ".join(f"{'-' if c is None else c:>3}" for c in row) + note)
    return lines


def judge_peers(counts: dict[str, list[list[int | None]]]) -> tuple[list[str], bool]:
    """The table, and whether the new build has at least as many peers as the other at the end.

    A start with a failed reading does not count. If that leaves half of the starts of a build or fewer, there is no
    result, which is no PASS.
    """
    valid = {build: [row[-1] for row in starts if row and None not in row] for build, starts in counts.items()}
    if any(2 * len(valid[build]) <= len(starts) for build, starts in counts.items()):
        return [*peers_table(counts), f"peers   FAIL  too few valid starts: {({b: len(v) for b, v in valid.items()})}"], False
    new, previous = statistics.median(valid["new"]), statistics.median(valid["previous"])
    # No peers at all, of either build, says that the test did not work.
    passed = previous > 0 and new >= previous
    verdict = f"peers   {'PASS' if passed else 'FAIL'}  at the end: new {valid['new']}, previous {valid['previous']}; the medians count"
    return [*peers_table(counts), verdict], passed


def peers(run: Run) -> bool:
    args = run.args
    counts: dict[str, list[list[int | None]]] = {"new": [], "previous": []}
    for number in range(1, args.starts + 1):
        # The previous release may not know the switches.
        for build, path, settings in (("new", args.fukuii, BOTH), ("previous", args.previous, "")):
            node = Node(run, f"peers-{build}{number}", path, 0, 3072, 5120, settings, args.minutes * 60 + 900)
            run.start(node)
            row: list[int | None] = []
            counts[build].append(row)
            begin = time.monotonic()
            for minute in range(1, 0 if args.dry_run else args.minutes + 1):
                time.sleep(max(0.0, begin + 60 * minute - time.monotonic()))
                answer = node.rpc("net_peerCount")
                row.append(int(answer, 16) if answer else None)
                with (run.dir / "peers.csv").open("a") as file:
                    file.write(f"{build},{number},{minute},{'' if row[-1] is None else row[-1]}\n")
                (run.dir / "table.txt").write_text("\n".join(peers_table(counts)) + "\n")
                if row[-1] is None:
                    say(f"peers   {build} build, start {number}: no reading after {minute} minutes, so this start does not count")
            run.stop()
            if row:
                say(f"peers   {build} build, start {number}: {'no reading' if row[-1] is None else row[-1]} after {args.minutes} minutes")
    if args.dry_run:
        return True
    lines, passed = judge_peers(counts)
    (run.dir / "table.txt").write_text("\n".join(lines) + "\n")
    say("\n".join(lines))
    return passed


def check_classes(build: Path) -> None:
    """Raises if a class of [[CLASSES]] is not in the build: it would count as none for ever."""
    jars = sorted((build / "lib").glob("*.jar")) if build.is_dir() else [build]
    there = set()
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            there.update(archive.namelist())
    gone = [name for name in CLASSES if not any(entry.endswith(f"/{name.replace('.', '/')}.class") for entry in there)]
    if gone:
        raise RuntimeError(f"not in {build}: {', '.join(gone)}")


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
        elif line.startswith("app_network_discovery_oldest_bond_seconds{"):
            found[OLDEST] = int(float(line.rsplit(" ", 1)[1]))
    return found


def read_counters(metrics: str) -> dict[str, float]:
    """Raises KeyError for one that is not there."""
    values = dict(line.rsplit(" ", 1) for line in metrics.splitlines() if line and not line.startswith("#"))
    return {name: float(values[key]) for name, key in COUNTERS.items()}


def normal(line: str) -> str | None:
    """A log line without what differs from one time to the next; none if it is not a warning or an error."""
    match = re.match(r"\S+ \S+ (WARN|ERROR)\s+\[(\S+)\] - (.*)", line)
    if not match:
        return None
    message = re.sub(r"\b(0x)?[0-9a-fA-F]{8,}\b", "#", match[3])
    return f"{match[1]} {match[2]} {re.sub(r'[0-9]+', '#', message)[:140]}"


def keeps_growing(values: list[float]) -> bool:
    """Whether this memory grows without levelling off. `values` are the readings of all hours, one after another.

    Compares the medians of the second, third and last quarter. It keeps growing if the last is above the second by more
    than 5 % and 32 MB, and at least half as much of that came after the third quarter as before it.

    A node that syncs or follows the chain with stable memory passes: its caches fill in the first quarter, which does not
    count; what fills later, after a change from syncing to following, slows down once it is full; and the median of six
    hours leaves out single high readings. Memory that is never freed grows by the same amount in each quarter, so it
    fails from about 3 MB an hour. Less than that is not told apart from the ups and downs.
    """
    quarter = len(values) // 4
    if quarter == 0:
        return False
    second, third = (statistics.median(values[n * quarter : (n + 1) * quarter]) for n in (1, 2))
    last = statistics.median(values[-quarter:])
    return last - second > max(0.05 * second, 32) and last - third >= (third - second) / 2


def judge_soak(rows: list[dict[str, str]], repeats: dict[str, int], hours: int, every: int = 3600) -> tuple[list[str], bool]:
    """What there was in the second quarter, in the last and at most, with the limit of each.

    Fails if memory keeps growing ([[keeps_growing]]); if a store is above its limit; if discv4 has no bond or
    discv5 no node after an hour; if after the first 12 hours the oldest bond has expired, there is none, or two readings
    in a row do not say; if a warning or error of discovery comes in more than half of the hours; or if something was not
    measured.
    """
    limits = dict(CLASSES.values()) | STORES | {OLDEST: OLDEST_LIMIT}
    lines = [f"soak    {'':<26}{'2nd quarter':>12}{'last quarter':>13}{'most':>9}{'limit':>8}"]
    good = [row for row in rows if not row["failed"]]
    failures = [f"no reading in hour {row['hour']}: {row['failed']}" for row in rows if row["failed"]]
    lines += [f"soak    {failure}" for failure in failures]
    quarter = max(1, len(good) // 4)
    problems = []
    for name in COLUMNS[1:-1]:
        values = [float(row[name]) for row in good if row.get(name)]
        if len(values) < len(good) and name != OLDEST:  # see below
            problems.append(f"not measured: {name}")
        if not values:
            continue
        early, late = statistics.median(values[quarter : 2 * quarter] or values), statistics.median(values[-quarter:])
        limit = limits.get(name)
        problem = ""
        if limit is not None and max(values) > limit:
            problem = "over its limit"
        elif name in (HEAP, OUTSIDE) and keeps_growing(values):
            problem = "keeps growing"
        if problem:
            problems.append(f"{problem}: {name}")
        lines.append(f"soak    {name:<26}{early:>12.0f}{late:>13.0f}{max(values):>9.0f}{limit or '-':>8}{'  ' + problem if problem else ''}")
    for name in ("v4 bonds", "v5 table"):
        empty = [row["hour"] for row in good if int(row["hour"]) * every >= 3600 and row.get(name) and float(row[name]) == 0]
        if empty:
            problems.append(f"none in hours {', '.join(empty)}: {name}")
    ages = [(row["hour"], row.get(OLDEST)) for row in rows if int(row["hour"]) * every >= 13 * 3600]
    wrong = [hour for hour, age in ages if age and not 0 < float(age) <= OLDEST_LIMIT]
    if wrong:
        problems.append(f"not between 0 and {OLDEST_LIMIT} in hours {', '.join(wrong)}: {OLDEST}")
    unknown = [hour for (_, before), (hour, age) in itertools.pairwise(ages) if not before and not age]
    if unknown:
        problems.append(f"not measured twice in a row, up to hours {', '.join(unknown)}: {OLDEST}")
    often = {line: count for line, count in repeats.items() if count > max(2, len(rows) / 2)}
    lines += [f"soak    in {count} of {len(rows)} hours: {line}" for line, count in sorted(often.items(), key=lambda e: -e[1])]
    if any(DISCOVERY.match(line.split()[1]) or "iscovery" in line for line in often):
        problems.append("a line of discovery repeats")
    if len(rows) < hours:
        problems.append(f"ended after {len(rows)} hours")
    if 10 * len(failures) > len(rows):
        problems.append(f"{len(failures)} of {len(rows)} readings failed")
    if not any(float(row["peers"] or 0) for row in good):
        problems.append("no peers at any time, so this says nothing")
    lines += [f"soak    {problem}" for problem in problems]
    is_trial = hours < 24 or every < 3600
    verdict = "FAIL" if problems and not is_trial else "PASS" if not is_trial else "TRIAL, not a result;"
    lines.append(f"soak    {verdict}  {len(rows)} of {hours} readings, one every {every} s, {len(failures)} failed, {len(problems)} problems")
    return lines, not problems


def soak_table(folder: Path) -> tuple[list[str], bool]:
    """From what a run has written so far."""
    settings = json.loads((folder / "soak.json").read_text())
    file, log = folder / "soak.csv", folder / "repeats.json"
    with file.open() as rows:
        return judge_soak(list(csv.DictReader(rows)), json.loads(log.read_text()) if log.exists() else {}, **settings)


def read_node(node: Node, before: dict[str, float]) -> dict[str, object]:
    """One reading. Leaves the counters as they are now in `before`."""
    # Counts what is alive, so it collects everything else first.
    heap, objects = read_histogram(node.jcmd("GC.class_histogram"))
    memory = node.jcmd("VM.native_memory", "summary")
    committed = int(re.search(r"Total:.*committed=(\d+)KB", memory)[1])
    in_heap = int(re.search(r"Java Heap \(reserved=\d+KB, committed=(\d+)KB", memory)[1])
    process = Path(f"/proc/{node.pid()}")
    resident = int(re.search(r"VmRSS:\s+(\d+)", (process / "status").read_text())[1])
    # After the name of the program, which may have spaces: the 12th and 13th are the ticks in user and system mode.
    ticks = (process / "stat").read_text().rsplit(")", 1)[1].split()[11:13]
    metrics = node.metrics()
    now = {"CPU, s": sum(map(int, ticks)) / os.sysconf("SC_CLK_TCK")} | read_counters(metrics)
    count = node.rpc("net_peerCount")
    if count is None:
        raise ValueError("net_peerCount gave no answer")
    since = {name: round(value - before.get(name, 0)) for name, value in now.items()}
    before.update(now)
    return {
        "peers": int(count, 16),
        HEAP: heap // 2**20,
        OUTSIDE: (resident - in_heap) // 1024,
        "of that the JVM, MB": (committed - in_heap) // 1024,
        **since,
        **objects,
        **{store: count for store, count in read_stores(metrics).items() if store in COLUMNS},
    }


# What a reading may fail with while the node runs.
FAILED = (OSError, http.client.HTTPException, ValueError, KeyError, TypeError, IndexError, subprocess.SubprocessError)


def soak(run: Run) -> bool:
    args = run.args
    heap = 3072
    full = (f"-Xms{heap}m", "-XX:+AlwaysPreTouch")
    node = Node(run, "soak", args.fukuii, 0, heap, 5632, BOTH, (args.hours + 1) * args.every + 900, full)
    if not args.dry_run:
        check_classes(args.fukuii)
    run.start(node)
    if args.dry_run:
        return True
    (run.dir / "soak.json").write_text(json.dumps({"hours": args.hours, "every": args.every}))
    repeats: collections.Counter[str] = collections.Counter()
    before: dict[str, float] = {}
    failed = 0
    begin, since = time.monotonic(), time.time()
    with (run.dir / "soak.csv").open("w", newline="") as file:
        writer = csv.DictWriter(file, COLUMNS)
        writer.writeheader()
        for hour in range(1, args.hours + 1):
            row: dict[str, object] = {"hour": hour}
            try:
                while (left := begin + args.every * hour - time.monotonic()) > 0:
                    time.sleep(min(60, left))
                    with contextlib.suppress(*FAILED):  # systemd did not answer; the reading will tell
                        node.pid()
                row |= read_node(node, before)
                failed = 0
            except Ended as error:
                say(f"soak    {error}")
                break
            except FAILED as error:
                failed += 1
                row["failed"] = f"{type(error).__name__}: {error}".replace("\n", " ")[:200]
            writer.writerow(row)
            file.flush()
            repeats.update(lines_since(node.dir / "out.log", since))
            since = time.time()
            (run.dir / "repeats.json").write_text(json.dumps(repeats, indent=1))
            (run.dir / "table.txt").write_text("\n".join(soak_table(run.dir)[0]) + "\n")
            reading = f"{row['peers']} peers, heap {row[HEAP]} MB, outside {row[OUTSIDE]} MB" if "peers" in row else row["failed"]
            say(f"soak    hour {hour}: {reading}")
            if failed == 3:
                say("soak    three readings in a row failed: the run ends")
                break
    run.stop()
    lines, passed = soak_table(run.dir)
    (run.dir / "table.txt").write_text("\n".join(lines) + "\n")
    say("\n".join(lines))
    return passed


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
    args.work = args.work.resolve()
    args.run = args.run and args.run.resolve()
    for name in {"find": ["fukuii"], "peers": ["fukuii", "previous"], "soak": ["fukuii"], "report": ["run"]}.get(args.test, []):
        path = getattr(args, name)
        if path is None or not (args.dry_run or path.exists()):
            parser.error(f"{args.test} needs --{name} with an existing path")
        setattr(args, name, path.resolve())
    return args


def take_lock():
    """One for all runs of this user, wherever their folders are. Held for as long as the file is open."""
    lock = Path(f"/run/user/{os.getuid()}/{PREFIX}.lock").open("w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        raise RuntimeError("another test runs") from None
    return lock


def detach(run: Run) -> None:
    take_lock().close()  # the unit takes it for itself
    run.dir.mkdir(parents=True)
    out = run.dir / "result.txt"
    command = [sys.executable, "-I", str(Path(__file__).resolve()), *(a for a in sys.argv[1:] if a != "--detach"), "--run", str(run.dir)]
    try:
        subprocess.run(["systemd-run", "--user", "--quiet", "--collect", f"--unit={PREFIX}-run", "-p", "MemoryMax=300M",
                        "-p", "TimeoutStopSec=300", "-p", f"StandardOutput=append:{out}", "-p", f"StandardError=append:{out}",
                        f"--working-directory={Path.cwd()}", f"--setenv=PATH={os.environ['PATH']}", *command], check=True)  # fmt: skip
    except (OSError, subprocess.SubprocessError):
        run.dir.rmdir()
        raise
    say(f"started as {PREFIX}-run; the result will be in {out}")


def main() -> int:
    args = arguments()
    if args.test == "stop":
        # The script first: it stops its nodes.
        systemctl("stop", f"{PREFIX}-run.service")
        systemctl("stop", f"{PREFIX}-*.service")
        return 0
    run = Run(args)
    lock = None
    try:
        if args.test == "report":
            lines, passed = soak_table(args.run)
            say("\n".join(lines))
            return 0 if passed else 1
        if args.detach and not args.dry_run:
            detach(run)
            return 0
        for number in SIGNALS:
            signal.signal(number, lambda *_: sys.exit(2))
        if not args.dry_run:
            lock = take_lock()
            run.dir.mkdir(parents=True, exist_ok=True)
        return 0 if {"find": find, "peers": peers, "soak": soak}[args.test](run) else 1
    except (RuntimeError, OSError, ValueError, KeyError, http.client.HTTPException, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"cannot run: {error}", file=sys.stderr)
        return 2
    finally:
        run.stop()
        if lock:
            with contextlib.suppress(OSError):
                run.dir.rmdir()  # only if there is nothing in it
            lock.close()


if __name__ == "__main__":
    sys.exit(main())
