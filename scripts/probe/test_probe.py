#!/usr/bin/env python3
"""Self-tests for scripts/probe (spec 037 S5): transports, health readings, the report and its encryption, and the
exposure probe against fake nodes. No real node, no network beyond loopback.

    python -I scripts/probe/test_probe.py
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import http.server
import json
import os
import re
import socket
import socketserver
import struct
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cl_driver  # noqa: E402
import exposure  # noqa: E402
import health  # noqa: E402
import report  # noqa: E402
import transport  # noqa: E402

REPO = HERE.parents[1]
COMMIT = "0" * 40


class FakeNode:
    """Answers JSON-RPC like fukuii: a namespace it serves answers (or -32602 for undecodable parameters), any other
    method -32601. `rpc_modules` lists what it serves."""

    def __init__(self, served: set[str], extra_modules: set[str] | None = None) -> None:
        self.served = served | {"rpc"}
        self.extra_modules = extra_modules or set()

    def answer(self, body: dict[str, Any]) -> dict[str, Any]:
        method = body.get("method", "")
        ns = method.split("_", 1)[0]
        reply: dict[str, Any] = {"jsonrpc": "2.0", "id": body.get("id")}
        if ns not in self.served:
            reply["error"] = {"code": -32601, "message": "The method does not exist / is not available"}
        elif method == "rpc_modules":
            reply["result"] = {m: "1.0" for m in self.served | self.extra_modules}
        elif body.get("params") == ["probe"]:
            reply["error"] = {"code": -32602, "message": "Invalid method parameters"}
        elif method == "eth_blockNumber":
            reply["result"] = "0x7"
        else:
            reply["result"] = "fukuii/test" if method == "web3_clientVersion" else "0x1"
        return reply


def serve_http(node: FakeNode, graphql: bool, engine_secret: bytes | None = None) -> tuple[socketserver.TCPServer, str]:
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args: Any) -> None:  # quiet
            pass

        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(length))
            if self.path == "/graphql":
                if not graphql:
                    self._send(404, {"error": "not found"})
                else:
                    self._send(200, {"data": {"block": {"number": 7}}})
                return
            if engine_secret is not None and not _valid_jwt(self.headers.get("Authorization"), engine_secret):
                self._send(401, {"jsonrpc": "2.0", "id": None, "error": {"code": -32000, "message": "unauthorized"}})
                return
            if engine_secret is not None:
                self._send(200, {"jsonrpc": "2.0", "id": body.get("id"), "result": ["engine_newPayloadV4"]})
                return
            self._send(200, node.answer(body))

        def _send(self, status: int, obj: Any) -> None:
            data = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def _valid_jwt(header: str | None, secret: bytes) -> bool:
    if not header or not header.startswith("Bearer "):
        return False
    head, body, sig = header[7:].split(".")
    good = base64.urlsafe_b64encode(hmac.new(secret, f"{head}.{body}".encode(), hashlib.sha256).digest()).rstrip(b"=")
    claims = json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))
    import time
    return hmac.compare_digest(good.decode(), sig) and abs(time.time() - claims["iat"]) <= 60


def serve_ws(node: FakeNode) -> tuple[socketserver.TCPServer, str]:
    class Handler(socketserver.BaseRequestHandler):
        def handle(self) -> None:
            s = self.request
            head = b""
            while b"\r\n\r\n" not in head:
                head += s.recv(1)
            key = re.search(rb"Sec-WebSocket-Key: (\S+)", head).group(1).decode()
            accept = base64.b64encode(hashlib.sha1((key + transport.WS_GUID).encode()).digest()).decode()
            s.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                       f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode())
            b0, b1 = s.recv(2)
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack("!H", s.recv(2))[0]
            mask = s.recv(4)
            data = b""
            while len(data) < n:
                data += s.recv(n - len(data))
            msg = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
            out = json.dumps(node.answer(json.loads(msg))).encode()
            s.sendall(bytes([0x89, 0]))  # a ping first: the client must answer it and go on
            hdr = bytes([0x81]) + (bytes([len(out)]) if len(out) < 126 else bytes([126]) + struct.pack("!H", len(out)))
            s.sendall(hdr + out)

    server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"ws://127.0.0.1:{server.server_address[1]}/"


def serve_ipc(node: FakeNode, path: str) -> socketserver.UnixStreamServer:
    class Handler(socketserver.StreamRequestHandler):
        def handle(self) -> None:
            line = self.rfile.readline()
            self.wfile.write(json.dumps(node.answer(json.loads(line))).encode() + b"\n")

    server = socketserver.ThreadingUnixStreamServer(path, Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def stop(server: socketserver.BaseServer) -> None:
    server.shutdown()
    server.server_close()


class TransportTest(unittest.TestCase):
    def test_http_ws_ipc_round_trip(self) -> None:
        node = FakeNode({"eth", "web3"})
        h, url = serve_http(node, graphql=False)
        w, wurl = serve_ws(node)
        with tempfile.TemporaryDirectory() as d:
            i = serve_ipc(node, os.path.join(d, "n.ipc"))
            try:
                for reply in (transport.http_rpc(url, "eth_chainId"), transport.ws_rpc(wurl, "eth_chainId"),
                              transport.ipc_rpc(os.path.join(d, "n.ipc"), "eth_chainId")):
                    self.assertTrue(reply.answered, reply)
                    self.assertEqual(reply.body["result"], "0x1")
                self.assertEqual(transport.http_rpc(url, "admin_nodeInfo").error_code, -32601)
            finally:
                stop(i)
        stop(h)
        stop(w)

    def test_unreachable_is_a_reply_not_an_exception(self) -> None:
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        for reply in (transport.http_rpc(f"http://127.0.0.1:{port}", "x_y", timeout=1),
                      transport.ws_rpc(f"ws://127.0.0.1:{port}/", "x_y", timeout=1),
                      transport.ipc_rpc("/nonexistent/fukuii.ipc", "x_y", timeout=1)):
            self.assertFalse(reply.answered)
            self.assertIsNotNone(reply.error)

    def test_websocket_accept_is_rfc_6455s(self) -> None:
        # the worked example of RFC 6455 section 1.3, independent of the GUID constant the fake server also uses
        self.assertEqual(transport.accept_for("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")

    def test_client_frames_are_masked(self) -> None:
        frame = transport._frame(0x1, b"hello")
        self.assertEqual(frame[0], 0x81)
        self.assertTrue(frame[1] & 0x80)
        mask = frame[2:6]
        self.assertEqual(bytes(b ^ mask[i % 4] for i, b in enumerate(frame[6:])), b"hello")


class HealthTest(unittest.TestCase):
    def test_heap_rule_allows_cache_growth_on_a_small_heap_and_flags_a_leak(self) -> None:
        self.assertFalse(health.heap_grew(50.0, 76.0), "1.5x alone would flag a 50 MB node at 75 MB")
        self.assertFalse(health.heap_grew(50.0, 114.0))
        self.assertTrue(health.heap_grew(50.0, 115.0))
        self.assertFalse(health.heap_grew(200.0, 300.0))
        self.assertTrue(health.heap_grew(200.0, 301.0))
        self.assertFalse(health.heap_grew(None, 500.0))
        self.assertFalse(health.heap_grew(50.0, None))

    def test_heap_from_metrics_and_heap_info(self) -> None:
        metrics = ('# TYPE jvm_memory_used_bytes gauge\njvm_memory_used_bytes{area="heap"} 1.048576E8\n'
                   'jvm_memory_used_bytes{area="nonheap"} 5.0E7\n')
        self.assertEqual(health.heap_from_metrics(metrics), 104857600.0)
        self.assertIsNone(health.heap_from_metrics("jvm_threads_current 12\n"))
        info = " garbage-first heap   total 262144K, used 51200K [0x0000000700000000, 0x0000000800000000)\n"
        self.assertEqual(health.heap_from_heap_info(info), 50.0)

    def test_log_errors_from_an_offset_and_exception_classes(self) -> None:
        with tempfile.NamedTemporaryFile("w", delete=False, suffix=".log") as f:
            f.write("17:59:20.916 INFO  c.c.e.Fukuii - started\n")
            f.write("17:59:21.001 ERROR c.c.e.n.PeerActor - boom\n")
            # the node's own file format: date, comma before the milliseconds, bracketed logger
            f.write("2026-12-16 19:58:06,282 ERROR [c.c.ethereum.network.PeerActor$Impl] - src is not a Seq\n")
            f.write("2026-12-16 19:58:06,283 WARN  [c.c.ethereum.network.PeerActor$Impl] - fine\n")
            f.write("java.lang.IllegalStateException: no\n\tat a.b.C.d(C.scala:1)\n")
            f.write("Caused by: org.apache.pekko.stream.StreamTcpException: closed\n")
            path = f.name
        try:
            first = health.read_log(path)
            self.assertEqual(first.errors, 2)
            self.assertEqual(first.exceptions,
                             ["java.lang.IllegalStateException", "org.apache.pekko.stream.StreamTcpException"])
            with open(path, "a") as f:
                f.write('{"level":"ERROR","message":"x"}\n')
            later = health.read_log(path, first.offset)
            self.assertEqual((later.errors, later.exceptions), (1, []))
        finally:
            os.unlink(path)

    def test_snapshot_and_wait_against_a_fake_node(self) -> None:
        server, url = serve_http(FakeNode({"web3", "eth"}), graphql=False)
        try:
            snap = health.snapshot(url)
            self.assertTrue(snap.alive)
            self.assertEqual((snap.client, snap.head, snap.heap_mb), ("fukuii/test", 7, None))
            self.assertEqual(health.wait_for_block(url, 3, 2), 7)
            self.assertIsNone(health.wait_for_block(url, 8, 0.2, poll_s=0.1))
        finally:
            stop(server)


class ReportTest(unittest.TestCase):
    SECRET_BODY = '{"method":"eth_call","params":["0xdeadbeefcafe"]}'

    def build(self, **failures: int) -> dict[str, Any]:
        return report.build(probe="rpc", family="etc", commit=COMMIT, seed=7, budget_seconds=60, elapsed_seconds=12.34,
                            cases=100, health={"alive_before": True, "alive_after": True}, failures=failures)

    def repro(self) -> list[report.Reproducer]:
        return [report.Reproducer(case="rpc/42", failure="crash", request=self.SECRET_BODY, observed="EOF")]

    def test_verdict(self) -> None:
        self.assertEqual(self.build()["verdict"], "pass")
        self.assertEqual(self.build(crash=1)["verdict"], "fail")
        self.assertEqual(self.build(crash=0)["failures"], {})
        dead = report.build(probe="rpc", family="eth", commit=COMMIT, seed=0, budget_seconds=1, elapsed_seconds=0,
                            cases=0, health={"alive_before": True, "alive_after": False}, failures={})
        self.assertEqual(dead["verdict"], "fail")
        with self.assertRaises(ValueError):
            self.build(nonsense=1)

    def test_no_recipient_withholds_and_writes_no_bundle(self) -> None:
        with tempfile.TemporaryDirectory() as d:
            empty = Path(d, "recipients.txt")
            empty.write_text("# no recipient yet\n\n")
            path = report.write(self.build(crash=1), Path(d, "out"), self.repro(), empty)
            text = path.read_text()
            self.assertEqual(json.loads(text)["reproducers"], "withheld")
            self.assertNotIn("deadbeefcafe", text)
            self.assertEqual(sorted(p.name for p in Path(d, "out").iterdir()), [report.REPORT_NAME])

    def test_bundle_is_ciphertext_only_and_decrypts(self) -> None:
        import pyrage
        ident = pyrage.x25519.Identity.generate()
        with tempfile.TemporaryDirectory() as d:
            keys = Path(d, "recipients.txt")
            keys.write_text(f"# maintainer\n{ident.to_public()}  # comment\n")
            out = Path(d, "out")
            path = report.write(self.build(crash=1), out, self.repro(), keys)
            self.assertEqual(json.loads(path.read_text())["reproducers"], "encrypted")
            for p in out.iterdir():
                self.assertNotIn(b"deadbeefcafe", p.read_bytes(), p.name)
            plain = json.loads(report.decrypt((out / report.BUNDLE_NAME).read_bytes(), str(ident)))
            self.assertEqual(plain["reproducers"][0]["request"], self.SECRET_BODY)
            self.assertEqual(plain["report"]["seed"], 7)

    def test_no_reproducer_is_none(self) -> None:
        with tempfile.TemporaryDirectory() as d:
            path = report.write(self.build(), Path(d), [], Path(d, "absent.txt"))
            self.assertEqual(json.loads(path.read_text())["reproducers"], "none")

    def test_summary_tables_every_report_and_fails_on_a_fail(self) -> None:
        with tempfile.TemporaryDirectory() as d:
            none = Path(d, "none.txt")
            report.write(self.build(), Path(d, "cell", "graphql"), [], none)
            report.write(self.build(hang=3), Path(d, "cell", "rpc"), self.repro(), none)
            out = Path(d, "summary.md")
            self.assertEqual(report.main(["summary", str(Path(d, "cell")), "--markdown", str(out)]), 1)
            table = out.read_text()
            self.assertIn("| graphql | etc | 100 | none |", table)
            self.assertIn("| rpc | etc | 100 | hang 3 |", table)
            self.assertNotIn("deadbeefcafe", table)
            report.write(self.build(), Path(d, "green", "rpc"), [], none)
            self.assertEqual(report.main(["summary", str(Path(d, "green"))]), 0)
            self.assertEqual(report.main(["summary", str(Path(d, "empty"))]), 1)

    def test_show_findings_is_refused_under_ci(self) -> None:
        saved = {k: os.environ.pop(k, None) for k in ("PROBE_SHOW_FINDINGS", "CI", "GITHUB_ACTIONS")}
        try:
            self.assertFalse(report.show_findings())
            os.environ["PROBE_SHOW_FINDINGS"] = "1"
            self.assertTrue(report.show_findings())
            os.environ["GITHUB_ACTIONS"] = "true"
            with self.assertRaises(SystemExit):
                report.show_findings()
        finally:
            for k, v in saved.items():
                os.environ.pop(k, None)
                if v is not None:
                    os.environ[k] = v

    def test_schema_rejects_a_report_with_a_body(self) -> None:
        bad = dict(self.build(), reproducers="none", request=self.SECRET_BODY)
        import jsonschema
        with self.assertRaises(jsonschema.ValidationError):
            report.validate(bad)

    def test_a_key_that_is_not_age_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as d:
            keys = Path(d, "recipients.txt")
            keys.write_text("ssh-ed25519 AAAA\n")
            with self.assertRaises(ValueError):
                report.write(self.build(crash=1), Path(d), self.repro(), keys)


class ExposureTest(unittest.TestCase):
    def test_defaults_match_the_scala_source(self) -> None:
        src = (REPO / "src/main/scala/com/chipprbots/ethereum/jsonrpc/server/controllers/"
               "JsonRpcBaseController.scala").read_text()

        def seq(name: str) -> list[str]:
            m = re.search(rf"val {name}: Seq\[String\] =\s*Seq\(([^)]*)\)", src)
            self.assertIsNotNone(m, name)
            return re.findall(r'"([a-z0-9]+)"', m.group(1))

        self.assertEqual(seq("DefaultHttpWsApis"), exposure.DEFAULT_HTTP_WS_APIS)
        self.assertEqual(seq("DefaultIpcApis"), exposure.DEFAULT_IPC_APIS)

    def test_every_namespace_of_the_node_has_a_probe_method(self) -> None:
        """Each namespace JsonRpcController has a handler for (its apisHandleFns), named as NodeBuilder.Apis names it."""
        builder = (REPO / "src/main/scala/com/chipprbots/ethereum/nodebuilder/NodeBuilder.scala").read_text()
        body = builder[builder.index("object Apis:"):builder.index("override def available")]
        names = dict(re.findall(r'val (\w+) = "([a-z0-9]+)"', body))
        controller = (REPO / "src/main/scala/com/chipprbots/ethereum/jsonrpc/JsonRpcController.scala").read_text()
        handled = {names[n] for n in re.findall(r"Apis\.(\w+) ->", controller)}
        self.assertGreaterEqual(len(handled), 15, handled)
        self.assertEqual(handled, set(exposure.NAMESPACE_PROBES))

    def test_start_node_ports_match_the_profiles(self) -> None:
        # start_node.sh sets the etc ports first, then the eth ones
        lines = re.findall(r"^\s*(http_port=.*)$", (HERE / "start_node.sh").read_text(), re.M)
        self.assertEqual(len(lines), 2)
        for family, line in zip(("etc", "eth"), lines):
            ports = {int(v) for v in re.findall(r"_port=(\d+)", line)}
            conf = (HERE / "conf" / f"{family}-dev.conf").read_text()
            self.assertEqual(ports, {int(v) for v in re.findall(r"^\s*port = (\d+)", conf, re.M)}, family)

    def test_profile_expectations_match_the_profiles(self) -> None:
        files = sorted((HERE / "conf").glob("*.expose.json"))
        self.assertEqual([f.name for f in files], ["etc-dev.expose.json", "eth-dev.expose.json"])
        known = set(exposure.NAMESPACE_PROBES) | exposure.NO_METHODS
        for f in files:
            expect = json.loads(f.read_text())
            conf = (HERE / "conf" / f.name.replace(".expose.json", ".conf")).read_text()
            for kind in ("http", "ws", "ipc"):
                apis = expect[kind]
                self.assertTrue(apis is None or set(apis) <= known, f.name)
                m = re.search(rf'^\s*{kind}\.apis = "([a-z0-9,]+)"', conf, re.M)
                self.assertEqual(m.group(1).split(",") if m else None, apis, f"{f.name} {kind}")
            self.assertIsInstance(expect.get("graphql"), bool, f.name)
            self.assertLessEqual(set(expect.get("dormant", [])), set(exposure.NAMESPACE_PROBES), f.name)

    def test_a_node_that_serves_what_it_should_passes(self) -> None:
        node = FakeNode({"eth", "net", "web3", "fukuii"})
        server, url = serve_http(node, graphql=True)
        try:
            result = exposure.run(exposure.DEFAULTS, url, None, None, None, None, [], 2)
            self.assertEqual(result.findings, [])
            self.assertEqual(result.calls, len(exposure.NAMESPACE_PROBES) + 2)
        finally:
            stop(server)

    def test_an_extra_namespace_is_an_exposure(self) -> None:
        node = FakeNode({"eth", "net", "web3", "fukuii", "admin"})
        server, url = serve_http(node, graphql=False)
        try:
            result = exposure.run(exposure.DEFAULTS, url, None, None, None, None, [], 2)
            kinds = sorted((f.kind, f.where) for f in result.findings)
            # admin answers, rpc_modules lists it, and GraphQL is on in the defaults but off here
            self.assertEqual(kinds, [("control", "graphql"), ("exposure", "http"), ("exposure", "http")])
        finally:
            stop(server)

    def test_a_silent_enabled_namespace_is_a_control_failure_unless_dormant(self) -> None:
        node = FakeNode({"eth", "net", "web3"})
        server, url = serve_http(node, graphql=True)
        try:
            expect = {"http": ["eth", "net", "web3", "test"], "ws": None, "ipc": None, "graphql": True}
            silent = exposure.run(expect, url, None, None, None, None, [], 2)
            self.assertEqual([(f.kind, f.detail.split()[0]) for f in silent.findings], [("control", "test")])
            quiet = exposure.run(dict(expect, dormant=["test"]), url, None, None, None, None, [], 2)
            self.assertEqual(quiet.findings, [])
        finally:
            stop(server)

    def test_a_transport_meant_to_be_off_that_answers(self) -> None:
        node = FakeNode({"eth"})
        server, url = serve_ws(node)
        try:
            result = exposure.run({"http": None, "ws": None, "ipc": None, "graphql": False}, None, url, None, None,
                                  None, [], 2)
            self.assertTrue(any(f.kind == "exposure" and f.where == "ws" for f in result.findings))
        finally:
            stop(server)

    def test_engine_api_jwt(self) -> None:
        secret = os.urandom(32)
        server, url = serve_http(FakeNode(set()), graphql=False, engine_secret=secret)
        with tempfile.TemporaryDirectory() as d:
            sf = Path(d, "jwt.hex")
            sf.write_text("0x" + secret.hex())
            try:
                result = exposure.Result()
                exposure.check_engine(url, exposure.read_jwt_secret(sf), result, 2)
                self.assertEqual((result.calls, result.findings), (4, []))
            finally:
                stop(server)
        open_server, open_url = serve_http(FakeNode({"engine"}), graphql=False)
        try:
            result = exposure.Result()
            exposure.check_engine(open_url, secret, result, 2)
            self.assertEqual(sum(f.kind == "exposure" for f in result.findings), 3)
        finally:
            stop(open_server)

    def test_process_sockets_finds_a_wildcard_listener_by_pid(self) -> None:
        with socket.socket() as wide, socket.socket() as narrow, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            wide.bind(("0.0.0.0", 0))
            wide.listen()
            narrow.bind(("127.0.0.1", 0))
            narrow.listen()
            udp.bind(("127.0.0.1", 0))
            found = exposure.process_sockets(os.getpid())
            self.assertIn(("tcp", "0.0.0.0", wide.getsockname()[1]), found)
            self.assertIn(("tcp", "127.0.0.1", narrow.getsockname()[1]), found)
            self.assertIn(("udp", "127.0.0.1", udp.getsockname()[1]), found)
            result = exposure.Result()
            exposure.check_process(os.getpid(), result)
            self.assertEqual([f.detail for f in result.findings if f.kind == "exposure"],
                             [f"tcp 0.0.0.0:{wide.getsockname()[1]} is bound beyond loopback"])

    def test_allowed_public_socket_is_not_a_finding(self) -> None:
        with socket.socket() as p2p, socket.socket() as stray:
            p2p.bind(("0.0.0.0", 0))
            p2p.listen()
            stray.bind(("0.0.0.0", 0))
            stray.listen()
            result = exposure.Result()
            exposure.check_process(os.getpid(), result,
                                   allowed=exposure.parse_allowed([f"tcp:{p2p.getsockname()[1]}"]))
            self.assertEqual([f.detail for f in result.findings if f.kind == "exposure"],
                             [f"tcp 0.0.0.0:{stray.getsockname()[1]} is bound beyond loopback"])
        with self.assertRaises(SystemExit):
            exposure.parse_allowed(["30303"])

    def test_proc_addresses(self) -> None:
        self.assertEqual(exposure._proc_address("0100007F:1F90"), ("127.0.0.1", 8080))
        self.assertEqual(exposure._proc_address("00000000000000000000000001000000:0050"), ("::1", 80))
        self.assertTrue(exposure.is_loopback("::ffff:127.0.0.1"))
        self.assertFalse(exposure.is_loopback("0.0.0.0"))

    def test_bind_check_finds_a_wildcard_listener(self) -> None:
        if exposure.non_loopback_ipv4() is None:
            self.skipTest("no non-loopback address on this host")
        with socket.socket() as wide, socket.socket() as narrow:
            wide.bind(("0.0.0.0", 0))
            wide.listen()
            narrow.bind(("127.0.0.1", 0))
            narrow.listen()
            result = exposure.Result()
            exposure.check_bind([wide.getsockname()[1], narrow.getsockname()[1]], result)
            self.assertEqual([f.where for f in result.findings], ["bind"])
            self.assertIn(str(wide.getsockname()[1]), result.findings[0].detail)


class FakeEngine:
    """An execution client as the CL driver sees it: blocks by number, and the Engine API behind a JWT."""

    def __init__(self, secret: bytes, amsterdam: bool) -> None:
        self.secret, self.amsterdam = secret, amsterdam
        genesis = {"number": "0x0", "hash": "0x" + "00" * 31 + "01", "timestamp": "0x0", "gasLimit": "0x2aea540"}
        if amsterdam:
            genesis["slotNumber"] = "0x0"
        self.chain = [genesis]
        self.calls: list[tuple[str, list[Any]]] = []
        self.pending: dict[str, Any] = {}

    def handle(self, body: dict[str, Any], auth: str | None) -> tuple[int, Any]:
        method, params = body["method"], body.get("params", [])
        ok = {"jsonrpc": "2.0", "id": body.get("id")}
        if method == "eth_getBlockByNumber":
            tag = params[0]
            return 200, dict(ok, result=self.chain[-1] if tag == "latest" else self.chain[int(tag, 16)])
        if not _valid_jwt(auth, self.secret):
            return 401, "unauthorized"
        self.calls.append((method, params))
        if method.startswith("engine_forkchoiceUpdated"):
            if params[1] is None:
                head = params[0]["headBlockHash"]
                self.chain.append(self.pending.pop(head))
                return 200, dict(ok, result={"payloadStatus": {"status": "VALID"}, "payloadId": None})
            parent = self.chain[-1]
            n = int(parent["number"], 16) + 1
            block = {"number": hex(n), "hash": "0x" + f"{n:064x}", "timestamp": params[1]["timestamp"],
                     "gasLimit": parent["gasLimit"]}
            if self.amsterdam:
                block["slotNumber"] = params[1]["slotNumber"]
            self.pending["id"] = block
            return 200, dict(ok, result={"payloadStatus": {"status": "VALID"}, "payloadId": "0x01"})
        if method.startswith("engine_getPayload"):
            block = self.pending.pop("id")
            self.pending[block["hash"]] = block
            payload = {"blockHash": block["hash"], "blockNumber": block["number"]}
            return 200, dict(ok, result={"executionPayload": payload,
                                         "blobsBundle": {"commitments": ["0x" + "ab" * 48], "proofs": [], "blobs": []},
                                         "executionRequests": ["0x0100"]})
        if method.startswith("engine_newPayload"):
            return 200, dict(ok, result={"status": "VALID"})
        return 200, dict(ok, error={"code": -32601, "message": "no"})


def serve_engine(engine: FakeEngine) -> tuple[socketserver.TCPServer, str]:
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args: Any) -> None:
            pass

        def do_POST(self) -> None:  # noqa: N802
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            status, obj = engine.handle(body, self.headers.get("Authorization"))
            data = obj.encode() if isinstance(obj, str) else json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


class ClDriverTest(unittest.TestCase):
    def test_versioned_hash(self) -> None:
        commitment = "0x" + "ab" * 48
        h = cl_driver.versioned_hash(commitment)
        self.assertEqual(len(h), 66)
        self.assertTrue(h.startswith("0x01"))
        self.assertEqual(h[4:], hashlib.sha256(bytes.fromhex("ab" * 48)).hexdigest()[2:])

    def drive(self, amsterdam: bool) -> tuple[FakeEngine, cl_driver.Driver]:
        secret = os.urandom(32)
        engine = FakeEngine(secret, amsterdam)
        server, url = serve_engine(engine)
        self.addCleanup(stop, server)
        driver = cl_driver.Driver(url, url, secret, timeout=2, seed=5)
        driver.detect()
        for _ in range(3):
            driver.step()
        return engine, driver

    def test_amsterdam_sequence(self) -> None:
        engine, driver = self.drive(amsterdam=True)
        self.assertIs(driver.fork, cl_driver.AMSTERDAM)
        self.assertEqual(len(engine.chain), 4)
        methods = [m for m, _ in engine.calls]
        self.assertEqual(methods[:4], ["engine_forkchoiceUpdatedV4", "engine_getPayloadV6", "engine_newPayloadV5",
                                       "engine_forkchoiceUpdatedV4"])
        attrs = engine.calls[0][1][1]
        self.assertEqual(attrs["slotNumber"], "0x1")
        # PayloadAttributesV4 has a gas-limit target (go-ethereum requires it): the driver asks to keep the parent's
        self.assertEqual(attrs["targetGasLimit"], "0x2aea540")
        self.assertEqual(attrs["withdrawals"], [])
        self.assertEqual(engine.calls[4][1][1]["slotNumber"], "0x2")
        payload, hashes, root, requests = engine.calls[2][1]
        self.assertEqual(hashes, [cl_driver.versioned_hash("0x" + "ab" * 48)])
        self.assertEqual(root, attrs["parentBeaconBlockRoot"])
        self.assertEqual(requests, ["0x0100"])
        stamps = [int(b["timestamp"], 16) for b in engine.chain]
        self.assertEqual(stamps, sorted(set(stamps)))

    def test_osaka_sequence_has_no_slot_number(self) -> None:
        engine, driver = self.drive(amsterdam=False)
        self.assertIs(driver.fork, cl_driver.OSAKA)
        self.assertEqual([m for m, _ in engine.calls][:3],
                         ["engine_forkchoiceUpdatedV3", "engine_getPayloadV5", "engine_newPayloadV4"])
        self.assertNotIn("slotNumber", engine.calls[0][1][1])

    def test_a_wrong_genesis_is_refused(self) -> None:
        secret = os.urandom(32)
        server, url = serve_engine(FakeEngine(secret, True))
        self.addCleanup(stop, server)
        with self.assertRaises(cl_driver.EngineError):
            cl_driver.Driver(url, url, secret, timeout=2).detect("0x" + "ff" * 32)

    def test_a_bad_secret_is_an_engine_error(self) -> None:
        engine = FakeEngine(os.urandom(32), True)
        server, url = serve_engine(engine)
        self.addCleanup(stop, server)
        driver = cl_driver.Driver(url, url, os.urandom(32), timeout=2)
        driver.detect()
        with self.assertRaises(cl_driver.EngineError):
            driver.step()
        self.assertEqual(engine.calls, [])


if __name__ == "__main__":
    unittest.main(verbosity=1)
