#!/usr/bin/env python3
"""The health of a probe node, read the same way by every probe (spec 037 S5, T032, research R9).

A snapshot has four readings:
  alive        `web3_clientVersion` answers over HTTP within 2 s
  head         `eth_blockNumber`
  heap         heap in use after a forced full GC (`jcmd <pid> GC.run`), read from the Prometheus endpoint's
               `jvm_memory_used_bytes{area="heap"}`, or from `jcmd <pid> GC.heap_info` without one
  log          ERROR lines in the node log since an offset, and the exception classes named in it

    health.py snapshot --rpc URL [--pid PID] [--metrics URL] [--log PATH] [--log-offset N]   JSON on stdout
    health.py wait --rpc URL --block N --deadline SECONDS                                    exit 0 at head >= N
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import time
import urllib.request
from dataclasses import asdict, dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import transport  # noqa: E402

ALIVE_TIMEOUT = 2.0
# a logback line: the console's `HH:MM:SS.mmm ERROR logger - message`, or the node's own file's
# `2026-12-16 19:58:06,282 ERROR [logger] - message`; or a JSON one (`"level":"ERROR"`)
ERROR_LINE = re.compile(r'^(?:\d{4}-\d{2}-\d{2} )?\d{2}:\d{2}:\d{2}[.,]\d{3} ERROR |"level"\s*:\s*"ERROR"')
# an exception class at the start of a stack trace or after "Caused by:"
EXCEPTION = re.compile(r'(?:^|Caused by: |Exception in thread "[^"]*" )((?:[a-z_][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error))\b')
HEAP_METRIC = re.compile(r'^jvm_memory_used_bytes\{[^}]*area="heap"[^}]*\}\s+([0-9.eE+-]+)\s*$')
HEAP_INFO_USED = re.compile(r"\bused\s+(\d+)K\b")


@dataclass
class LogReading:
    errors: int = 0
    exceptions: list[str] = field(default_factory=list)
    offset: int = 0


@dataclass
class Snapshot:
    alive: bool
    client: str | None
    head: int | None
    heap_mb: float | None
    log: LogReading


def alive(rpc_url: str) -> tuple[bool, str | None]:
    reply = transport.http_rpc(rpc_url, "web3_clientVersion", [], timeout=ALIVE_TIMEOUT)
    if isinstance(reply.body, dict) and isinstance(reply.body.get("result"), str):
        return True, reply.body["result"]
    return False, None


def head(rpc_url: str, timeout: float = 5.0) -> int | None:
    reply = transport.http_rpc(rpc_url, "eth_blockNumber", [], timeout=timeout)
    result = reply.body.get("result") if isinstance(reply.body, dict) else None
    if isinstance(result, str) and result.startswith("0x"):
        try:
            return int(result, 16)
        except ValueError:
            return None
    return None


# The heap rule of research R9, shared by every probe: the heap after a forced GC may grow to 1.5x its warm baseline,
# or by HEAP_FLOOR_MB, whichever is larger. A probe node's heap is under ~100 MB, so 1.5x alone trips on ordinary
# cache growth (a 50 MB baseline flags at 75 MB); a leak still shows, as it grows past both.
HEAP_FACTOR = 1.5
HEAP_FLOOR_MB = 64


def heap_grew(baseline_mb: float | None, after_mb: float | None) -> bool:
    """Whether the heap after GC grew past the rule above. Unknown on either side is not a finding."""
    if not baseline_mb or not after_mb:
        return False
    return after_mb > max(HEAP_FACTOR * baseline_mb, baseline_mb + HEAP_FLOOR_MB)


def heap_after_gc_mb(pid: int | None, metrics_url: str | None = None) -> float | None:
    """Heap in use after a full GC, in MiB. None when neither jcmd nor the metrics endpoint can say."""
    jcmd = shutil.which("jcmd")
    if pid is None or jcmd is None:
        return None
    if _run([jcmd, str(pid), "GC.run"]) is None:
        return None
    if metrics_url:
        text = _get(metrics_url)
        if text is not None:
            used = heap_from_metrics(text)
            if used is not None:
                return round(used / (1024 * 1024), 1)
    info = _run([jcmd, str(pid), "GC.heap_info"])
    return heap_from_heap_info(info) if info is not None else None


def heap_from_metrics(text: str) -> float | None:
    total, seen = 0.0, False
    for line in text.splitlines():
        m = HEAP_METRIC.match(line.strip())
        if m:
            total += float(m.group(1))
            seen = True
    return total if seen else None


def heap_from_heap_info(text: str) -> float | None:
    """`jcmd GC.heap_info`'s first `used NNNK`: the whole heap's, on G1, Parallel and Serial alike."""
    m = HEAP_INFO_USED.search(text)
    return round(int(m.group(1)) / 1024, 1) if m else None


def read_log(path: str | None, offset: int = 0) -> LogReading:
    """ERROR lines and exception classes in the log from byte `offset` on. A log that shrank (rotated) is read from 0."""
    if not path or not Path(path).is_file():
        return LogReading(offset=offset)
    p = Path(path)
    size = p.stat().st_size
    start = offset if 0 <= offset <= size else 0
    errors, classes = 0, []
    with p.open("rb") as f:
        f.seek(start)
        data = f.read()
    for line in data.decode("utf-8", errors="replace").splitlines():
        if ERROR_LINE.search(line):
            errors += 1
        for m in EXCEPTION.finditer(line.strip()):
            if m.group(1) not in classes:
                classes.append(m.group(1))
    return LogReading(errors=errors, exceptions=classes, offset=start + len(data))


def snapshot(rpc_url: str, pid: int | None = None, metrics_url: str | None = None, log_path: str | None = None,
             log_offset: int = 0) -> Snapshot:
    is_alive, client = alive(rpc_url)
    return Snapshot(
        alive=is_alive,
        client=client,
        head=head(rpc_url) if is_alive else None,
        heap_mb=heap_after_gc_mb(pid, metrics_url) if is_alive else None,
        log=read_log(log_path, log_offset),
    )


def wait_for_block(rpc_url: str, block: int, deadline_s: float, poll_s: float = 1.0) -> int | None:
    """Poll until the head reaches `block`; the head then, or None at the deadline."""
    end = time.monotonic() + deadline_s
    while True:
        h = head(rpc_url, timeout=2.0)
        if h is not None and h >= block:
            return h
        if time.monotonic() >= end:
            return None
        time.sleep(poll_s)


def _run(cmd: list[str]) -> str | None:
    try:
        out = subprocess.run(cmd, capture_output=True, text=True, timeout=60, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return out.stdout if out.returncode == 0 else None


def _get(url: str) -> str | None:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(url, timeout=5) as resp:
            return resp.read().decode("utf-8", errors="replace")
    except OSError:
        return None


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("snapshot")
    s.add_argument("--rpc", required=True)
    s.add_argument("--pid", type=int)
    s.add_argument("--metrics")
    s.add_argument("--log")
    s.add_argument("--log-offset", type=int, default=0)
    w = sub.add_parser("wait")
    w.add_argument("--rpc", required=True)
    w.add_argument("--block", type=int, required=True)
    w.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args(argv)
    if a.cmd == "snapshot":
        print(json.dumps(asdict(snapshot(a.rpc, a.pid, a.metrics, a.log, a.log_offset)), indent=2))
        return 0
    h = wait_for_block(a.rpc, a.block, a.deadline)
    if h is None:
        print(f"the head did not reach block {a.block} within {a.deadline:.0f} s", file=sys.stderr)
        return 1
    print(h)
    return 0


if __name__ == "__main__":
    sys.exit(main())
