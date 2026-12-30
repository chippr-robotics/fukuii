#!/usr/bin/env python3
"""Tests of run.py that start no node: python3 -I scripts/discv5-live/test_run.py"""

import contextlib
import importlib.util
import io
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

spec = importlib.util.spec_from_file_location("run", Path(__file__).with_name("run.py"))
run = importlib.util.module_from_spec(spec)
sys.modules["run"] = run
spec.loader.exec_module(run)

HISTOGRAM = """ num     #instances         #bytes  class name (module)
-------------------------------------------------------
   1:          1000       48000000  [B (java.base@25.0.5)
   2:             7            336  com.chipprbots.scalanet.discovery.ethereum.v5.SessionStore$ActiveSession
   3:             2             48  com.chipprbots.scalanet.discovery.ethereum.v5.Call
Total          1009       50331648
"""


def rows(count: int, **changes) -> list[dict[str, str]]:
    names = [store for store, _ in run.CLASSES.values()] + list(run.STORES)
    return [
        {"hour": str(n), "peers": "5", "heap in use, MB": "900"} | dict.fromkeys(names, "10") | {k.replace("_", " "): str(v(n)) for k, v in changes.items()}
        for n in range(1, count + 1)
    ]


class Tables(unittest.TestCase):
    def test_peers(self):
        lines, passed = run.judge_peers({"new": [[1, 5], [2, 7], [0, None]], "previous": [[1, 4], [1, 5], [3, 5]]})
        self.assertTrue(passed)
        self.assertIn("[5, 7, 0]", lines[-1])
        self.assertFalse(run.judge_peers({"new": [[4]], "previous": [[5]]})[1])
        self.assertFalse(run.judge_peers({"new": [[0]], "previous": [[0]]})[1])

    def test_soak(self):
        self.assertTrue(run.judge_soak(rows(24), {}, 24)[1])
        self.assertFalse(run.judge_soak(rows(23), {}, 24)[1])
        self.assertFalse(run.judge_soak([], {}, 24)[1])
        self.assertFalse(run.judge_soak(rows(24, v5_sessions=lambda n: 2000 if n == 9 else 5), {}, 24)[1])
        # Up to its limit it may grow; without one it may not.
        self.assertTrue(run.judge_soak(rows(24, v5_sessions=lambda n: 40 * n), {}, 24)[1])
        self.assertFalse(run.judge_soak(rows(24, v4_bonds=lambda n: 40 * n), {}, 24)[1])

    def test_a_store_that_is_not_measured_fails(self):
        missing = rows(24)
        for row in missing:
            del row["v5 offers"]
        self.assertFalse(run.judge_soak(missing, {}, 24)[1])

    def test_a_node_without_peers_fails(self):
        self.assertFalse(run.judge_soak([row | {"peers": "0"} for row in rows(24)], {}, 24)[1])

    def test_lines_that_repeat(self):
        self.assertFalse(run.judge_soak(rows(24), {"WARN c.c.e.n.d.PeerDiscoveryManager x": 20}, 24)[1])
        self.assertTrue(run.judge_soak(rows(24), {"WARN c.c.e.n.d.PeerDiscoveryManager x": 3, "WARN sync y": 24}, 24)[1])

    def test_reads_what_the_node_reports(self):
        heap, objects = run.read_histogram(HISTOGRAM)
        self.assertEqual((heap, objects["v5 sessions"], objects["v5 open requests"], objects["v5 challenges"]), (50331648, 7, 2, 0))
        metrics = 'app_network_discovery_remembered{protocol="v5",store="offers"} 12.0\napp_other 3.0\n'
        self.assertEqual(run.read_stores(metrics), {"v5 offers": 12})
        a = "2026-12-30 05:00:01,123 WARN  [c.c.e.n.d.PeerDiscoveryManager$] - No answer from 1.2.3.4 after 60 s"
        b = "2026-12-30 06:00:01,999 WARN  [c.c.e.n.d.PeerDiscoveryManager$] - No answer from 5.6.7.8 after 61 s"
        self.assertEqual(run.normal(a), run.normal(b))
        self.assertIn("PeerDiscoveryManager", run.normal(a))
        self.assertIsNone(run.normal(a.replace("WARN", "INFO")))


class Commands(unittest.TestCase):
    def dry(self, *args: str) -> str:
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as work, mock.patch.object(sys, "argv", ["run.py", *args, "--dry-run", "--work", work]):
            with contextlib.redirect_stdout(out):
                self.assertEqual(run.main(), 0)
            self.assertEqual(list(Path(work).iterdir()), [])
        return out.getvalue()

    def test_every_node_is_limited_and_asks_no_router(self):
        for args, nodes in ((["find", "--fukuii", "a.jar"], 9), (["peers", "--fukuii", "a.jar", "--previous", "b.jar"], 6), (["soak", "--fukuii", "a.jar"], 1)):
            out = self.dry(*args)
            for text in ("MemoryMax=", "RuntimeMaxSec=", "automatic-port-forwarding = false", "external-ip-detection = none", "systemd-run --user"):
                self.assertEqual(out.count(text), nodes, text)

    def test_the_script_as_a_unit(self):
        with tempfile.TemporaryDirectory() as work:
            args = ["run.py", "soak", "--fukuii", __file__, "--detach", "--work", work]
            with mock.patch.object(sys, "argv", args), mock.patch.object(run.subprocess, "run") as started:
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(run.main(), 0)
            [command] = started.call_args.args
            self.assertIn("--unit=discv5-live-run", command)
            self.assertNotIn("--detach", command)
            self.assertEqual(Path(command[-1]).parent, Path(work))
            self.assertTrue(Path(command[-1]).is_dir())

    def test_the_two_know_only_the_third(self):
        out = self.dry("find", "--fukuii", "a.jar", "--rounds", "1", "--address", "192.0.2.7")
        self.assertEqual(out.count('bootstrap-nodes = ["enode://KEY@192.0.2.7:30510"], dns-discovery-domains = []'), 2)
        self.assertEqual(out.count("discv4-enabled = false"), 2)


if __name__ == "__main__":
    unittest.main()
