#!/usr/bin/env python3
"""Self-tests for the RPC fuzzers (spec 037 S6, task T042). Stdlib unittest plus jsonschema; no node, no network.

    python3 -I -W error::ResourceWarning scripts/probe/rpc/test_rpc.py
"""

from __future__ import annotations

import base64
import contextlib
import http.server
import io
import json
import random
import socketserver
import sys
import tempfile
import threading
import unittest
from unittest import mock
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))
import engine_fuzz  # noqa: E402
import fuzz  # noqa: E402
import generate  # noqa: E402
import graphql_fuzz  # noqa: E402
import health  # noqa: E402
import methods  # noqa: E402
import openrpc  # noqa: E402
import oracle  # noqa: E402

import report  # noqa: E402
import transport  # noqa: E402

FIXTURE: dict[str, Any] = {
    "openrpc": "1.2.4",
    "info": {"title": "fixture", "version": "0"},
    "components": {"schemas": {
        "uint": {"pattern": "^0x(0|[1-9a-f][0-9a-f]*)$", "type": "string", "title": "hex encoded unsigned integer"},
        "address": {"pattern": "^0x[0-9a-fA-F]{40}$", "type": "string", "title": "hex encoded address"},
        "hash32": {"pattern": "^0x[0-9a-f]{64}$", "type": "string", "title": "32 byte hex value"},
        "BlockTag": {"enum": ["earliest", "finalized", "safe", "latest", "pending"], "type": "string"},
        "BlockNumberOrTag": {"oneOf": [{"$ref": "#/components/schemas/uint"},
                                       {"$ref": "#/components/schemas/BlockTag"}]},
        "Fork": {"type": "object", "additionalProperties": False, "required": ["activationTime", "forkId"],
                 "properties": {"activationTime": {"type": "number"}, "forkId": {"type": "string"}}},
        "Status": {"type": "object", "required": ["status", "latestValidHash"],
                   "properties": {"status": {"enum": ["VALID", "SYNCING"]},
                                  "latestValidHash": {"$ref": "#/components/schemas/hash32"}}},
    }},
    "methods": [
        {"name": "eth_blockNumber", "params": [],
         "result": {"name": "n", "schema": {"$ref": "#/components/schemas/uint"}}},
        {"name": "eth_getBalance",
         "params": [{"name": "a", "required": True, "schema": {"$ref": "#/components/schemas/address"}},
                    {"name": "b", "required": True, "schema": {"$ref": "#/components/schemas/BlockNumberOrTag"}}],
         "result": {"name": "b", "schema": {"$ref": "#/components/schemas/uint"}},
         "examples": [{"name": "x",
                       "params": [{"name": "a", "value": "0x" + "11" * 20}, {"name": "b", "value": "latest"}],
                       "result": {"name": "b", "value": "0x1"}}]},
        {"name": "eth_config", "params": [], "result": {"name": "c", "schema": {
            "type": "object", "properties": {"current": {"$ref": "#/components/schemas/Fork"}}}}},
        {"name": "engine_newPayloadV1", "params": [], "result": {"name": "s", "schema": {
            "$ref": "#/components/schemas/Status"}}},
    ],
}

ANSWERS = {"eth_blockNumber": "0x7", "eth_getBalance": "0x0", "web3_clientVersion": "fukuii/test",
           "rpc_modules": {"eth": "1.0", "web3": "1.0"}, "eth_config": {"current": {"activationTime": 0,
                                                                                    "forkId": "0x01020304"}}}


def conforming(body: Any) -> Any:
    """A strict JSON-RPC 2.0 server: what the oracle must accept with no failure."""
    if isinstance(body, list):
        if not body:
            return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "empty batch"}}
        out = [conforming(b) if isinstance(b, dict) else conforming(None) for b in body]  # an inner array is invalid
        return [o for o in out if o is not None]
    if not isinstance(body, dict) or body.get("jsonrpc") != "2.0" or not isinstance(body.get("method"), str):
        return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "invalid request"}}
    rid = body.get("id")
    if "id" not in body:
        return None
    if not isinstance(rid, (str, int)) or isinstance(rid, bool):
        rid = None
    if body["method"] not in ANSWERS:
        return {"jsonrpc": "2.0", "id": rid, "error": {"code": -32601, "message": "not found"}}
    params = body.get("params", [])
    if body["method"] == "eth_getBalance" and not (isinstance(params, list) and len(params) == 2
                                                   and all(isinstance(p, str) and len(p) < 100 for p in params)):
        return {"jsonrpc": "2.0", "id": rid, "error": {"code": -32602, "message": "invalid params"}}
    return {"jsonrpc": "2.0", "id": rid, "result": ANSWERS[body["method"]]}


class FakeRpc:
    def __init__(self, answer=conforming) -> None:
        answer_fn = answer

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args: Any) -> None:
                pass

            def do_POST(self) -> None:  # noqa: N802
                n = int(self.headers.get("Content-Length", 0))
                if n > 8 * 1024 * 1024:
                    self._send(413, b"too large", "text/plain")
                    self.close_connection = True
                    return
                raw = self.rfile.read(n)
                try:
                    body = json.loads(raw.decode("utf-8"))
                except (ValueError, UnicodeDecodeError, RecursionError):
                    self._send(200, json.dumps({"jsonrpc": "2.0", "id": None,
                                                "error": {"code": -32700, "message": "parse error"}}).encode())
                    return
                reply = answer_fn(body)
                if reply is None or reply == []:
                    self._send(204, b"")
                else:
                    self._send(200, json.dumps(reply).encode())

            def _send(self, status: int, data: bytes, ctype: str = "application/json") -> None:
                self.send_response(status)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


@contextlib.contextmanager
def unpinned():
    """Let the fixture document through openrpc's hash check."""
    saved = openrpc.check
    openrpc.check = lambda data, sha256=openrpc.SHA256: None
    try:
        yield
    finally:
        openrpc.check = saved


def fixture_path(tmp: str) -> Path:
    p = Path(tmp) / "fixture-openrpc.json"
    p.write_text(json.dumps(FIXTURE))
    return p


class OpenRpcTest(unittest.TestCase):
    def test_pin_refuses_another_document(self) -> None:
        with self.assertRaises(ValueError):
            openrpc.check(b"{}")

    def test_resolve_follows_refs_and_keeps_siblings(self) -> None:
        ms = openrpc.methods(FIXTURE)
        block = ms["eth_getBalance"].params[1].schema
        self.assertEqual(block["oneOf"][0]["pattern"], "^0x(0|[1-9a-f][0-9a-f]*)$")
        self.assertEqual(ms["eth_getBalance"].examples, (("0x" + "11" * 20, "latest"),))

    def test_one_of_is_read_as_any_of(self) -> None:
        overlapping = {"oneOf": [{"type": "array"}, {"type": "array", "items": {"type": "string"}}]}
        import jsonschema
        self.assertFalse(jsonschema.Draft7Validator(overlapping).is_valid([]))
        self.assertTrue(jsonschema.Draft7Validator(openrpc.any_of(overlapping)).is_valid([]))

    def test_etc_overlay_allows_block_activation_without_fork_id(self) -> None:
        m = openrpc.methods(FIXTURE)["eth_config"]
        etc = {"current": {"activationBlock": "0x0"}}
        self.assertFalse(openrpc.result_validator(FIXTURE, m, "eth").is_valid(etc))
        self.assertTrue(openrpc.result_validator(FIXTURE, m, "etc").is_valid(etc))
        self.assertFalse(openrpc.result_validator(FIXTURE, m, "etc").is_valid({"current": {}}))

    def test_engine_nulls(self) -> None:
        m = openrpc.methods(FIXTURE)["engine_newPayloadV1"]
        v = openrpc.result_validator(FIXTURE, m)
        self.assertTrue(v.is_valid({"status": "SYNCING", "latestValidHash": None}))
        self.assertFalse(v.is_valid({"status": "SYNCING", "latestValidHash": "0x12"}))


class GenerateTest(unittest.TestCase):
    PATTERNS = ("^0x[0-9a-f]{64}$", "^0x(0|[1-9a-f][0-9a-f]*)$", "^0x([0-9a-fA-F]?){1,2}$", "^0x[0-9a-f]{0,64}$",
                "^0x(0|[1-9a-f][0-9a-f]{0,15})$", "^[1-9][0-9]*$", "^execution reverted.*", "^0x[0-9a-fA-F]{40}$")

    def test_pattern_sampler_matches(self) -> None:
        rng = random.Random(0)
        for pat in self.PATTERNS:
            for _ in range(200):
                s = generate.from_pattern(pat, rng)
                self.assertRegex(s, pat if pat.endswith("$") else pat + ".*$")

    def test_same_seed_same_requests(self) -> None:
        ms = list(openrpc.methods(FIXTURE).values()) + [generate.SchemalessMethod("fukuii_x")]

        def digest(seed: int) -> str:
            d, g = generate.Digest(), generate.cases(ms, seed)
            for _ in range(300):
                d.add(next(g).body)
            return d.hexdigest()

        self.assertEqual(digest(9), digest(9))
        self.assertNotEqual(digest(9), digest(10))
        reordered = list(reversed(ms))
        d, g = generate.Digest(), generate.cases(reordered, 9)
        for _ in range(300):
            d.add(next(g).body)
        self.assertEqual(d.hexdigest(), digest(9), "the method order must not matter")

    def test_every_mutation_is_reachable_and_bounded(self) -> None:
        ms = list(openrpc.methods(FIXTURE).values())
        seen, g = set(), generate.cases(ms, 1)
        for _ in range(6000):
            c = next(g)
            seen.add(c.mutation)
            self.assertLess(len(c.body), 10 * 1024 * 1024)
        missing = (set(generate.ENVELOPE_MUTATIONS) | {"valid"}) - seen
        self.assertFalse(missing, f"never generated: {sorted(missing)}")

    def test_valid_params_match_their_schemas(self) -> None:
        import jsonschema
        m = openrpc.methods(FIXTURE)["eth_getBalance"]
        rng = random.Random(3)
        for _ in range(200):
            params = generate.valid_params(m, rng)
            for p, v in zip(m.params, params):
                self.assertTrue(jsonschema.Draft7Validator(p.schema).is_valid(v), (p.name, v))


def case(mutation: str = "valid", **kw: Any) -> generate.Case:
    return generate.Case(f"eth_blockNumber:{mutation}", "eth_blockNumber", mutation,
                         kw.pop("body", b'{"jsonrpc":"2.0","id":1,"method":"eth_blockNumber"}'),
                         valid=mutation == "valid", **kw)


def reply(body: Any = None, status: int | None = 200, error: str | None = None) -> transport.Reply:
    return transport.Reply("http", body=body, status=status, error=error)


class OracleTest(unittest.TestCase):
    V = openrpc.result_validator(FIXTURE, openrpc.methods(FIXTURE)["eth_blockNumber"])

    def classes(self, c: generate.Case, r: transport.Reply, elapsed: float = 0.1) -> list[str]:
        return [k for k, _ in oracle.judge(c, r, elapsed, self.V, 10.0)]

    def test_good_answers_pass(self) -> None:
        self.assertEqual(self.classes(case(), reply({"jsonrpc": "2.0", "id": 1, "result": "0x7"})), [])
        self.assertEqual(self.classes(case("null"), reply({"jsonrpc": "2.0", "id": 1,
                                                           "error": {"code": -32602, "message": "x"}})), [])

    def test_shape_failures(self) -> None:
        bad = [{"id": 1, "result": "0x7"}, {"jsonrpc": "2.0", "result": "0x7"}, {"jsonrpc": "2.0", "id": 2,
                                                                                  "result": "0x7"},
               {"jsonrpc": "2.0", "id": 1}, {"jsonrpc": "2.0", "id": 1, "result": 1, "error": {}},
               {"jsonrpc": "2.0", "id": 1, "error": {"code": "x", "message": "m"}},
               {"jsonrpc": "2.0", "id": 1, "error": {"code": True, "message": "m"}}, [1]]
        for b in bad:
            self.assertEqual(self.classes(case("null"), reply(b)), ["error_shape"], b)

    def test_schema_only_for_unmutated_requests(self) -> None:
        wrong = {"jsonrpc": "2.0", "id": 1, "result": "seven"}
        self.assertEqual(self.classes(case(), reply(wrong)), ["schema"])
        self.assertEqual(self.classes(case("extra_params"), reply(wrong)), [])
        pending = case(body=b'{"jsonrpc":"2.0","id":1,"method":"eth_blockNumber","params":["pending"]}')
        self.assertEqual(self.classes(pending, reply(wrong)), [], "pending blocks are waived")

    def test_hang_and_server_error(self) -> None:
        self.assertEqual(self.classes(case(), reply(error="timeout", status=None)), ["hang"])
        self.assertEqual(self.classes(case(), reply({"jsonrpc": "2.0", "id": 1, "result": "0x7"}), 11.0), ["hang"])
        self.assertEqual(self.classes(case(), reply(status=500, error="HTTP 500")), ["error_shape"])

    def test_refusable_bodies(self) -> None:
        self.assertEqual(self.classes(case("oversize_body"), reply(status=413, error="HTTP 413")), [])
        self.assertEqual(self.classes(case("not_json"), reply(status=400, error="HTTP 400")), [])
        self.assertEqual(self.classes(case("null"), reply(status=400, error="HTTP 400")), ["error_shape"])

    def test_a_body_past_the_entity_limit_may_be_refused_whatever_it_holds(self) -> None:
        big = case("batch", batch=10_000, body=b"[" + b" " * oracle.ENTITY_LIMIT + b"]")
        self.assertEqual(self.classes(big, reply(error="BrokenPipeError: [Errno 32] Broken pipe", status=None)), [])
        self.assertEqual(self.classes(big, reply(status=413, error="HTTP 413")), [])
        self.assertEqual(self.classes(big, reply(status=500, error="HTTP 500")), ["error_shape"])
        small = case("batch", batch=2, body=b"[]")
        self.assertEqual(self.classes(small, reply(error="BrokenPipeError: [Errno 32] Broken pipe", status=None)),
                         ["error_shape"])

    def test_notifications_and_batches(self) -> None:
        note = case("notification", notification=True)
        self.assertEqual(self.classes(note, reply(status=204, error="not JSON")), [])
        self.assertEqual(self.classes(note, reply({"jsonrpc": "2.0", "id": None, "result": "0x7"})), ["error_shape"])
        empty = case("empty_batch", body=b"[]")
        self.assertEqual(self.classes(empty, reply({"jsonrpc": "2.0", "id": None,
                                                    "error": {"code": -32600, "message": "x"}})), [])
        self.assertEqual(self.classes(empty, reply([])), ["error_shape"])
        batch = case("batch", batch=2)
        two = [{"jsonrpc": "2.0", "id": i, "result": "0x7"} for i in range(2)]
        self.assertEqual(self.classes(batch, reply(two)), [])
        self.assertEqual(self.classes(batch, reply(two[:1])), ["error_shape"])

    def test_a_batch_past_the_limit_is_refused_with_one_error(self) -> None:
        def refusal(code: int) -> list[dict[str, Any]]:
            return [{"jsonrpc": "2.0", "id": None, "error": {"code": code, "message": "batch too large"}}]
        over, at = case("batch", batch=10_000), case("batch", batch=oracle.BATCH_LIMIT)
        self.assertEqual(self.classes(over, reply(refusal(-32600))), [])
        self.assertEqual(self.classes(over, reply(refusal(-32603))), ["error_shape"])
        self.assertEqual(self.classes(over, reply(refusal(-32600) * 2)), ["error_shape"])
        self.assertEqual(self.classes(over, reply([{"jsonrpc": "2.0", "id": 0, "result": "0x7"}])), ["error_shape"])
        self.assertEqual(self.classes(at, reply(refusal(-32600))), ["error_shape"])
        self.assertFalse([n for n in generate.BATCH_SIZES if oracle.BATCH_LIMIT < n <= 2000])


class InventoryTest(unittest.TestCase):
    def test_inventory_matches_the_controller(self) -> None:
        current = methods.from_controller(methods.CONTROLLER.read_text())
        self.assertEqual(methods.load(), current,
                         "fukuii-methods.json is stale: run python3 -I scripts/probe/rpc/methods.py --write")

    def test_deny_list_names_real_methods(self) -> None:
        served = {m for ms in methods.load().values() for m in ms}
        self.assertFalse(set(methods.DENY) - served, "a DENY entry names no method")

    def test_callable_names_leave_out_denied(self) -> None:
        names = methods.callable_names({"admin", "test", "miner", "eth"})
        self.assertNotIn("admin_exportChain", names)
        self.assertNotIn("miner_stop", names)
        self.assertFalse([n for n in names if n.startswith("test_")])
        self.assertIn("eth_blockNumber", names)


class FuzzEndToEndTest(unittest.TestCase):
    def run_fuzz(self, server: FakeRpc, out: str, extra: list[str] | None = None) -> tuple[int, str]:
        with tempfile.TemporaryDirectory() as tmp, unpinned():
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                code = fuzz.main(["--http", server.url, "--family", "eth", "--seed", "11", "--max-cases", "400",
                                  "--budget-seconds", "120", "--timeout", "5", "--openrpc", str(fixture_path(tmp)),
                                  "--report-dir", out, "--commit", "a" * 40] + (extra or []))
        return code, buf.getvalue()

    def test_a_conforming_server_passes(self) -> None:
        server = FakeRpc()
        try:
            with tempfile.TemporaryDirectory() as out:
                code, text = self.run_fuzz(server, out)
                rep = json.loads((Path(out) / report.REPORT_NAME).read_text())
        finally:
            server.close()
        self.assertEqual(code, 0, text)
        self.assertEqual(rep["verdict"], "pass")
        self.assertEqual(rep["cases"], 400)
        self.assertRegex(text, r"request digest [0-9a-f]{16}")

    def run_lossy(self, keys: list[str]) -> tuple[int, str, dict[str, Any], dict[str, bytes]]:
        """Fuzz a server that drops the id from its errors, with `keys` as the recipients (not the repository's file)."""
        def lossy(body: Any) -> Any:
            out = conforming(body)
            if isinstance(out, dict) and "error" in out:
                out = {**out, "id": None}
            return out

        server = FakeRpc(lossy)
        try:
            with tempfile.TemporaryDirectory() as out, mock.patch.object(report, "recipients", lambda *_: keys):
                code, text = self.run_fuzz(server, out)
                rep = json.loads((Path(out) / report.REPORT_NAME).read_text())
                files = {p.name: p.read_bytes() for p in Path(out).iterdir()}
        finally:
            server.close()
        return code, text, rep, files

    def test_a_server_that_loses_the_id_fails_and_withholds_reproducers(self) -> None:
        code, text, rep, files = self.run_lossy([])
        self.assertEqual(code, 1)
        self.assertGreater(rep["failures"]["error_shape"], 0)
        self.assertEqual(rep["reproducers"], "withheld")
        self.assertEqual(sorted(files), [report.REPORT_NAME], "no clear-text reproducer may be written")
        self.assertNotIn("eth_", text.split("failures")[1], "only counts are printed")

    def test_with_a_recipient_the_reproducers_are_ciphertext_only(self) -> None:
        import pyrage
        ident = pyrage.x25519.Identity.generate()
        code, text, rep, files = self.run_lossy([str(ident.to_public())])
        self.assertEqual(code, 1)
        self.assertEqual(rep["reproducers"], "encrypted")
        self.assertEqual(sorted(files), sorted([report.REPORT_NAME, report.BUNDLE_NAME]))
        for name, body in files.items():
            self.assertNotIn(b"eth_", body, f"{name} holds a clear-text request")
        plain = json.loads(report.decrypt(files[report.BUNDLE_NAME], str(ident)))
        self.assertTrue(plain["reproducers"], "the bundle carries the reproducers")
        self.assertNotIn("eth_", text.split("failures")[1], "only counts are printed")


class GraphQlTest(unittest.TestCase):
    TYPES = graphql_fuzz.parse_schema(graphql_fuzz.SCHEMA.read_text())

    def test_schema_parses(self) -> None:
        self.assertIn("block", self.TYPES["Query"])
        self.assertEqual(self.TYPES["Query"]["block"].args, {"number": "Long", "hash": "Bytes32"})
        self.assertIn("parent", self.TYPES["Block"])

    def test_queries_are_deterministic_and_balanced(self) -> None:
        a = [b for _, b in zip(range(300), graphql_fuzz.cases(5, self.TYPES))]
        b = [b for _, b in zip(range(300), graphql_fuzz.cases(5, self.TYPES))]
        self.assertEqual(a, b)
        for name, body in a:
            if name == "valid":
                q = json.loads(body)["query"]
                self.assertEqual(q.count("{"), q.count("}"), q)

    def test_judge(self) -> None:
        ok = transport.Reply("http", body={"data": {"chainID": "0x1"}}, status=200)
        self.assertEqual(graphql_fuzz.judge("valid", ok, 0.1, 10), [])
        err = transport.Reply("http", body={"errors": [{"message": "x"}]}, status=400)
        self.assertEqual(graphql_fuzz.judge("depth", err, 0.1, 10), [])
        self.assertEqual(graphql_fuzz.judge("depth", transport.Reply("http", status=500, error="HTTP 500"), 0.1, 10),
                         [("error_shape", "HTTP 500")])
        self.assertEqual(graphql_fuzz.judge("not_json", transport.Reply("http", status=400, error="x"), 0.1, 10), [])


class EngineTest(unittest.TestCase):
    def test_bad_tokens_are_distinct_and_none_is_valid(self) -> None:
        secret = bytes(range(32))
        tokens = engine_fuzz.bad_tokens(secret, random.Random(0))
        self.assertIsNone(tokens["missing"])
        values = [v for v in tokens.values() if v is not None]
        self.assertEqual(len(values), len(set(values)))
        sys.path.insert(0, str(HERE.parent))
        import test_probe
        for name, v in tokens.items():
            self.assertFalse(v is not None and v.startswith("Bearer ") and _verifies(v, secret, test_probe), name)

    def test_a_stalled_head_is_a_counted_hang(self) -> None:
        def snap(alive: bool, head: int | None) -> health.Snapshot:
            return health.Snapshot(alive=alive, client=None, head=head, heap_mb=None, log=health.LogReading())

        self.assertIsNone(engine_fuzz.stalled_head(1, snap(True, 3), snap(True, 9)))
        self.assertIsNone(engine_fuzz.stalled_head(1, snap(True, 3), snap(False, None)))  # alive_after fails it
        for before, after in ((3, 3), (3, None), (None, 9)):
            stall = engine_fuzz.stalled_head(1, snap(True, before), snap(True, after))
            self.assertIsNotNone(stall, (before, after))
            self.assertEqual(stall.failure, "hang")
        # counted, the report says fail, as the exit status does
        rep = report.build(probe="rpc", family="eth", commit="0" * 40, seed=1, budget_seconds=1, elapsed_seconds=1,
                           cases=1, health={"alive_before": True, "alive_after": True, "head_before": 3,
                                            "head_after": 3}, failures={"hang": 1})
        self.assertEqual(rep["verdict"], "fail")


def _verifies(header: str, secret: bytes, test_probe: Any) -> bool:
    try:
        return test_probe._valid_jwt(header, secret)
    except (ValueError, KeyError, TypeError, json.JSONDecodeError, base64.binascii.Error):
        return False


class TransportTest(unittest.TestCase):
    def test_xor_matches_the_byte_loop(self) -> None:
        rng = random.Random(1)
        for n in (0, 1, 3, 4, 5, 1000, 65537):
            data, mask = bytes(rng.randrange(256) for _ in range(n)), bytes(rng.randrange(256) for _ in range(4))
            self.assertEqual(transport._xor(data, mask), bytes(b ^ mask[i % 4] for i, b in enumerate(data)))


if __name__ == "__main__":
    unittest.main(verbosity=1)
