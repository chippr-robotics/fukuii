#!/usr/bin/env python3
"""Exposure probe: what a probe node serves without authentication (spec 037 S5, T034, research R11).

For each transport it is given (HTTP, WebSocket, IPC) it calls one method of every namespace fukuii has, with
parameters that either read nothing sensitive or fail to decode, so no call changes the node. A namespace "answers"
when the reply is a JSON-RPC answer other than -32601 (method not found), which is how fukuii answers a namespace the
transport does not serve. It then checks:

  exposure   a namespace answers that the profile does not enable on that transport; `rpc_modules` lists one that
             is not expected; a transport the profile leaves off answers; GraphQL answers when it is off; the Engine
             API answers a call that has no JWT, or a JWT signed with another secret; the node's process holds a TCP or
             UDP socket bound to an address that is not loopback (with --pid: every socket it has, read from /proc, so
             a listener no profile names is found too); a port accepts a connection on a non-loopback address (with
             --check-bind)
  control    a namespace the profile enables does not answer (the probe's method table has drifted from the node);
             the Engine API does not answer a call with the right JWT; a transport the profile enables cannot be
             reached. Counted as exposure failures too: a probe that cannot see is not a pass.

The expectation file (`scripts/probe/conf/<profile>.expose.json`) names the namespaces per transport, `null` for a
transport that is off, and namespaces that need test mode and may stay silent ("dormant"). `--defaults` uses the
shipped defaults of JsonRpcBaseController.JsonRpcConfig instead (test_probe.py keeps the two in step).

Only counts are printed and reported; what answered is a reproducer, encrypted by report.py (research R12).

    exposure.py --expect FILE | --defaults  --http URL [--ws URL] [--ipc PATH] [--engine URL --jwt-secret FILE]
                [--pid PID [--allow-public PROTO:PORT ...]] [--check-bind PORT ...]
                [--family etc|eth --commit SHA --report-dir DIR]
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import os
import socket
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))
import health  # noqa: E402
import report  # noqa: E402
import transport  # noqa: E402

METHOD_NOT_FOUND = -32601

# One call per namespace. Read-only methods take their real parameters; a method that would change the node is sent a
# parameter it cannot decode, so an enabled namespace answers -32602 and a disabled one -32601.
NAMESPACE_PROBES: dict[str, tuple[str, list[Any]]] = {
    "web3": ("web3_clientVersion", []),
    "eth": ("eth_chainId", []),
    "net": ("net_version", []),
    "rpc": ("rpc_modules", []),
    "fukuii": ("fukuii_getAccountTransactions", ["probe"]),
    "personal": ("personal_listAccounts", []),
    "miner": ("miner_getStatus", []),
    "mcp": ("mcp_initialize", []),
    "debug": ("debug_listPeersInfo", []),
    "admin": ("admin_nodeInfo", []),
    "qa": ("qa_mineBlocks", ["probe"]),
    "txpool": ("txpool_status", []),
    "trace": ("trace_block", ["probe"]),
    "pool": ("pool_status", []),
    "test": ("test_getLogHash", ["probe"]),
    "testing": ("testing_commitBlockV1", ["probe"]),
}
ALWAYS_ON = {"rpc"}
# A namespace a transport may list that has no method to call: `subscribe` (NodeBuilder.Apis.Subscribe) has no handler;
# eth_subscribe is in `eth`.
NO_METHODS = {"subscribe"}

# The shipped defaults (JsonRpcBaseController.JsonRpcConfig.DefaultHttpWsApis / DefaultIpcApis); WebSocket and IPC are
# off and GraphQL is on in base/network.conf.
DEFAULT_HTTP_WS_APIS = ["eth", "net", "web3", "fukuii"]
DEFAULT_IPC_APIS = ["eth", "net", "web3", "fukuii", "personal", "debug", "admin", "miner", "txpool", "trace"]
DEFAULTS = {"http": DEFAULT_HTTP_WS_APIS, "ws": None, "ipc": None, "graphql": True, "dormant": []}

GRAPHQL_QUERY = b'{"query":"{ block { number } }"}'


@dataclass
class Finding:
    kind: str  # "exposure" or "control"
    where: str
    detail: str


@dataclass
class Result:
    calls: int = 0
    findings: list[Finding] = field(default_factory=list)

    def add(self, kind: str, where: str, detail: str) -> None:
        self.findings.append(Finding(kind, where, detail))


def answers(reply: transport.Reply) -> bool:
    return reply.answered and reply.error_code != METHOD_NOT_FOUND


def call(kind: str, endpoint: str, method: str, params: list[Any], timeout: float) -> transport.Reply:
    if kind == "http":
        return transport.http_rpc(endpoint, method, params, timeout)
    if kind == "ws":
        return transport.ws_rpc(endpoint, method, params, timeout)
    return transport.ipc_rpc(endpoint, method, params, timeout)


def check_transport(kind: str, endpoint: str, expected: list[str] | None, dormant: set[str], result: Result,
                    timeout: float) -> None:
    """Every namespace on one transport. `expected` None means the transport is meant to be off."""
    allowed = None if expected is None else set(expected) | ALWAYS_ON
    reached = False
    for ns, (method, params) in NAMESPACE_PROBES.items():
        reply = call(kind, endpoint, method, params, timeout)
        result.calls += 1
        if reply.answered:
            reached = True
        if answers(reply):
            if allowed is None:
                result.add("exposure", kind, f"transport is off in the profile, but {ns} ({method}) answers")
            elif ns not in allowed:
                result.add("exposure", kind, f"{ns} ({method}) answers, and the profile does not enable it")
        elif allowed is not None and ns in allowed and ns not in dormant:
            why = reply.error or f"code {reply.error_code}"
            result.add("control", kind, f"{ns} is enabled but {method} did not answer ({why})")
    if allowed is not None and not reached:
        result.add("control", kind, f"the transport is enabled but could not be reached at {endpoint}")
        return
    if allowed is not None:
        modules = call(kind, endpoint, "rpc_modules", [], timeout)
        result.calls += 1
        listed = set(modules.body["result"]) if isinstance(modules.body, dict) and isinstance(
            modules.body.get("result"), dict) else None
        if listed is None:
            result.add("control", kind, "rpc_modules gave no object")
        elif listed - allowed:
            result.add("exposure", kind, f"rpc_modules lists {sorted(listed - allowed)}, not in the profile")


def check_graphql(url: str, expected: bool, result: Result, timeout: float) -> None:
    reply = transport.http_post(url, GRAPHQL_QUERY, timeout)
    result.calls += 1
    served = reply.status == 200 and isinstance(reply.body, dict) and "data" in reply.body
    if served and not expected:
        result.add("exposure", "graphql", "POST /graphql answers, and the profile turns GraphQL off")
    if expected and not served:
        result.add("control", "graphql", f"GraphQL is on but did not answer ({reply.error or reply.status})")


def jwt(secret: bytes, iat: int | None = None) -> str:
    """An Engine API token: HS256 over {"iat": now} (execution-apis authentication.md)."""
    def b64(data: bytes) -> str:
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode()
    head = b64(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
    body = b64(json.dumps({"iat": int(time.time()) if iat is None else iat}, separators=(",", ":")).encode())
    sig = hmac.new(secret, f"{head}.{body}".encode(), hashlib.sha256).digest()
    return f"{head}.{body}.{b64(sig)}"


def read_jwt_secret(path: Path) -> bytes:
    text = path.read_text().strip()
    return bytes.fromhex(text[2:] if text.startswith("0x") else text)


def check_engine(url: str, secret: bytes, result: Result, timeout: float) -> None:
    params = [["engine_newPayloadV4"]]
    method = "engine_exchangeCapabilities"
    cases = [
        ("no JWT", None),
        ("a JWT signed with another secret", {"Authorization": f"Bearer {jwt(os.urandom(32))}"}),
        ("an expired JWT", {"Authorization": f"Bearer {jwt(secret, int(time.time()) - 3600)}"}),
    ]
    for label, headers in cases:
        reply = transport.http_rpc(url, method, params, timeout, headers)
        result.calls += 1
        if isinstance(reply.body, dict) and "result" in reply.body:
            result.add("exposure", "engine", f"{method} answers with {label}")
    good = transport.http_rpc(url, method, params, timeout, {"Authorization": f"Bearer {jwt(secret)}"})
    result.calls += 1
    if not (isinstance(good.body, dict) and "result" in good.body):
        result.add("control", "engine", f"{method} did not answer with a valid JWT ({good.error or good.status})")


def non_loopback_ipv4() -> str | None:
    """The address this host would use for an outside route; no packet is sent (UDP connect only picks a route)."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))  # TEST-NET-1: never routed anywhere real
            addr = s.getsockname()[0]
            return None if addr.startswith("127.") else addr
    except OSError:
        return None


def check_bind(ports: list[int], result: Result) -> None:
    addr = non_loopback_ipv4()
    if addr is None:
        result.add("control", "bind", "no non-loopback address to test the binding from")
        return
    for port in ports:
        result.calls += 1
        try:
            with socket.create_connection((addr, port), timeout=2):
                result.add("exposure", "bind", f"port {port} accepts a connection on {addr}, not only loopback")
        except OSError:
            pass


# /proc/net/{tcp,tcp6,udp,udp6}: socket state 0A is LISTEN (TCP); an unconnected UDP socket is 07
TCP_LISTEN, UDP_UNCONNECTED = "0A", "07"


def _proc_address(hexaddr: str) -> tuple[str, int]:
    """`0100007F:1F90` or a 32-digit IPv6 form, as /proc/net/* writes them (each 32-bit word little-endian)."""
    host, port = hexaddr.split(":")
    raw = bytes.fromhex(host)
    words = b"".join(raw[i:i + 4][::-1] for i in range(0, len(raw), 4))
    return socket.inet_ntop(socket.AF_INET if len(words) == 4 else socket.AF_INET6, words), int(port, 16)


def is_loopback(addr: str) -> bool:
    return addr.startswith("127.") or addr == "::1" or addr.startswith("::ffff:127.")


def process_sockets(pid: int, proc: Path = Path("/proc")) -> list[tuple[str, str, int]]:
    """(protocol, address, port) of every listening TCP socket and bound UDP socket the process holds."""
    inodes = set()
    for fd in (proc / str(pid) / "fd").iterdir():
        try:
            target = os.readlink(fd)
        except OSError:
            continue
        if target.startswith("socket:["):
            inodes.add(target[8:-1])
    found = []
    for proto, state in (("tcp", TCP_LISTEN), ("tcp6", TCP_LISTEN), ("udp", UDP_UNCONNECTED), ("udp6", UDP_UNCONNECTED)):
        table = proc / str(pid) / "net" / proto
        if not table.is_file():
            continue
        for line in table.read_text().splitlines()[1:]:
            cols = line.split()
            if len(cols) > 9 and cols[3] == state and cols[9] in inodes:
                addr, port = _proc_address(cols[1])
                found.append((proto.rstrip("6"), addr, port))
    return sorted(set(found))


def parse_allowed(specs: list[str]) -> set[tuple[str, int]]:
    """`proto:port` pairs (`tcp:30303`) a node binds beyond loopback by design, as a public node's P2P port."""
    allowed = set()
    for spec in specs:
        proto, _, port = spec.partition(":")
        if proto not in ("tcp", "udp") or not port.isdigit():
            raise SystemExit(f"--allow-public takes proto:port, as tcp:30303; not {spec!r}")
        allowed.add((proto, int(port)))
    return allowed


def check_process(pid: int, result: Result, proc: Path = Path("/proc"),
                  allowed: set[tuple[str, int]] = frozenset()) -> None:
    try:
        sockets = process_sockets(pid, proc)
    except OSError as e:
        result.add("control", "bind", f"cannot read the sockets of process {pid}: {e.__class__.__name__}")
        return
    result.calls += 1
    if not sockets:
        result.add("control", "bind", f"process {pid} holds no listening socket")
    for proto, addr, port in sockets:
        if not is_loopback(addr) and (proto, port) not in allowed:
            result.add("exposure", "bind", f"{proto} {addr}:{port} is bound beyond loopback")


def run(expect: dict[str, Any], http: str | None, ws: str | None, ipc: str | None, engine: str | None,
        jwt_secret: Path | None, bind_ports: list[int], timeout: float, pid: int | None = None,
        allowed: set[tuple[str, int]] = frozenset()) -> Result:
    result = Result()
    dormant = set(expect.get("dormant") or [])
    for kind, endpoint in (("http", http), ("ws", ws), ("ipc", ipc)):
        if endpoint:
            check_transport(kind, endpoint, expect.get(kind), dormant, result, timeout)
    if http:
        check_graphql(http.rstrip("/") + "/graphql", bool(expect.get("graphql")), result, timeout)
    if engine:
        if jwt_secret is None:
            raise SystemExit("--engine needs --jwt-secret, for the positive control")
        check_engine(engine, read_jwt_secret(jwt_secret), result, timeout)
    if pid is not None:
        check_process(pid, result, allowed=allowed)
    if bind_ports:
        check_bind(bind_ports, result)
    return result


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--expect", type=Path, help="the profile's .expose.json")
    src.add_argument("--defaults", action="store_true", help="expect the shipped defaults")
    ap.add_argument("--http", help="JSON-RPC HTTP URL, e.g. http://127.0.0.1:8546")
    ap.add_argument("--ws", help="JSON-RPC WebSocket URL, e.g. ws://127.0.0.1:8552")
    ap.add_argument("--ipc", help="IPC socket path")
    ap.add_argument("--engine", help="Engine API URL (ETH)")
    ap.add_argument("--jwt-secret", type=Path)
    ap.add_argument("--pid", type=int, help="the node's process: every socket it holds must be on loopback")
    ap.add_argument("--check-bind", type=int, nargs="*", default=[], metavar="PORT")
    ap.add_argument("--allow-public", action="append", default=[], metavar="PROTO:PORT",
                    help="a socket the node binds beyond loopback by design (a public node's P2P port); repeatable")
    ap.add_argument("--timeout", type=float, default=5.0)
    ap.add_argument("--family", choices=["etc", "eth"])
    ap.add_argument("--commit")
    ap.add_argument("--report-dir", type=Path)
    a = ap.parse_args(argv)
    expect = DEFAULTS if a.defaults else json.loads(a.expect.read_text())

    started = time.monotonic()
    alive_before = health.alive(a.http)[0] if a.http else None
    result = run(expect, a.http, a.ws, a.ipc, a.engine, a.jwt_secret, a.check_bind, a.timeout, a.pid,
                 parse_allowed(a.allow_public))
    alive_after = health.alive(a.http)[0] if a.http else None
    exposed = sum(f.kind == "exposure" for f in result.findings)
    controls = sum(f.kind == "control" for f in result.findings)
    print(f"exposure probe: {result.calls} calls, {exposed} exposure finding(s), {controls} control failure(s)")

    if a.report_dir:
        if not (a.family and a.commit):
            raise SystemExit("--report-dir needs --family and --commit")
        rep = report.build(
            probe="exposure", family=a.family, commit=a.commit, seed=0, budget_seconds=1,
            elapsed_seconds=time.monotonic() - started, cases=result.calls,
            health={"alive_before": bool(alive_before), "alive_after": bool(alive_after)},
            failures={"exposure": exposed + controls},
        )
        repros = [report.Reproducer(case=f"exposure/{f.where}", failure=f.kind, request=f.where, observed=f.detail)
                  for f in result.findings]
        print(f"report: {report.write(rep, a.report_dir, repros)}")
    elif result.findings and report.show_findings():
        # local use only: a nightly never sets this, so findings stay out of public logs
        for f in result.findings:
            print(f"  {f.kind}: {f.where}: {f.detail}")
    return 1 if result.findings or alive_after is False else 0


if __name__ == "__main__":
    sys.exit(main())
