#!/usr/bin/env python3
"""Tests of run.py that start no node: python3 -I scripts/discv5-live/test_run.py"""

import contextlib
import importlib.util
import io
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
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
READING = dict.fromkeys(run.COLUMNS[1:-1], 10) | {"peers": 5, run.HEAP: 900, run.OUTSIDE: 800}


def rows(count: int, **changes) -> list[dict[str, str]]:
    """As they come from the file. `heap`, `outside` and names with _ for a space change a column by the hour."""
    names = {"heap": run.HEAP, "outside": run.OUTSIDE}
    return [
        {"hour": str(n), "failed": ""}
        | {name: str(value) for name, value in READING.items()}
        | {names.get(k, k.replace("_", " ")): str(change(n)) for k, change in changes.items()}
        for n in range(1, count + 1)
    ]


def passes(readings, repeats=None, hours=24, every=3600) -> bool:
    return "PASS" in run.judge_soak(readings, repeats or {}, hours, every)[0][-1]


class Peers(unittest.TestCase):
    def test_medians_at_the_end(self):
        lines, passed = run.judge_peers({"new": [[1, 5], [2, 7], [0, 6]], "previous": [[1, 4], [1, 5], [3, 5]]})
        self.assertTrue(passed)
        self.assertIn("[5, 7, 6]", lines[-1])
        self.assertFalse(run.judge_peers({"new": [[4]], "previous": [[5]]})[1])
        self.assertFalse(run.judge_peers({"new": [[0]], "previous": [[0]]})[1])

    def test_a_failed_reading_makes_the_start_invalid(self):
        lines, passed = run.judge_peers({"new": [[1, 5], [2, 7], [3, None]], "previous": [[1, 4], [None, 90], [3, 5]]})
        self.assertTrue(passed)  # the 90 does not count
        self.assertEqual(sum("not valid" in line for line in lines), 2)
        lines, passed = run.judge_peers({"new": [[5], [None], [None]], "previous": [[1], [1], [1]]})
        self.assertFalse(passed)
        self.assertIn("too few valid starts", lines[-1])

    def test_the_other_build_without_peers_says_nothing(self):
        self.assertFalse(run.judge_peers({"new": [[5]], "previous": [[0]]})[1])
        self.assertTrue(run.judge_peers({"new": [[5]], "previous": [[5]]})[1])

    def test_an_interrupted_run_keeps_its_rows(self):
        answers = iter(["0x3", None, KeyboardInterrupt()])

        def rpc(*_):
            answer = next(answers)
            if isinstance(answer, BaseException):
                raise answer
            return answer

        with nodes() as (work, _), mock.patch.object(run.Node, "rpc", rpc), contextlib.redirect_stdout(io.StringIO()) as out:
            with self.assertRaises(KeyboardInterrupt):
                main("peers", "--fukuii", __file__, "--previous", __file__, "--work", work)
            [folder] = Path(work).iterdir()
            self.assertEqual((folder / "peers.csv").read_text(), "new,1,1,3\nnew,1,2,\n")
            self.assertIn("not valid", (folder / "table.txt").read_text())
            self.assertIn("no reading after 2 minutes", out.getvalue())


class Soak(unittest.TestCase):
    def test_limits(self):
        self.assertTrue(passes(rows(24)))
        self.assertFalse(passes(rows(23)))
        self.assertFalse(passes([]))
        self.assertFalse(passes(rows(24, v5_sessions=lambda n: 2000 if n == 9 else 5)))
        # Up to its limit it may grow.
        self.assertTrue(passes(rows(24, v5_sessions=lambda n: 40 * n)))
        self.assertTrue(passes(rows(24, v4_bonds=lambda n: 1300 * n)))
        self.assertFalse(passes(rows(24, v4_bonds=lambda n: 1400 * n)))
        self.assertFalse(passes(rows(24, v4_elsewhere=lambda n: 16385)))
        self.assertTrue(all(run.STORES.values()))

    def test_an_expired_bond_that_stays(self):
        name = run.OLDEST.replace(" ", "_")
        never_forgotten, fine = rows(24, **{name: lambda n: 3600 * n - 60}), rows(24, **{name: lambda n: min(3600 * n, 43260)})
        self.assertTrue(passes(fine))
        for hour, value, passed in ((12, "0", True), (13, "0", False), (13, "43500", True), (24, "43501", False), (20, "", True)):
            with self.subTest(hour=hour, value=value):
                changed = [dict(row) for row in fine]
                changed[hour - 1][run.OLDEST] = value
                self.assertEqual(passes(changed), passed)
        failed = dict.fromkeys(run.COLUMNS, "") | {"failed": "x"}
        for name, hours, passed in (("one", [20], True), ("two apart", [15, 20], True), ("two in a row", [19, 20], False)):
            for kind, change in (("failed", failed), ("not published", {run.OLDEST: ""})):
                with self.subTest(name, kind=kind):
                    changed = [row | change | {"hour": row["hour"]} if int(row["hour"]) in hours else row for row in fine]
                    self.assertEqual(passes(changed), passed)
        # From a file, as the run writes it.
        with tempfile.TemporaryDirectory() as folder:
            Path(folder, "soak.json").write_text(json.dumps({"hours": 24, "every": 3600}))
            with Path(folder, "soak.csv").open("w", newline="") as file:
                writer = run.csv.DictWriter(file, run.COLUMNS)
                writer.writeheader()
                writer.writerows(never_forgotten)
            lines, passed = run.soak_table(Path(folder))
        self.assertFalse(passed)
        problems = [line for line in lines if "not between" in line or "over its limit" in line]
        self.assertTrue(any("in hours 13, 14, 15," in line for line in problems), problems)

    def test_memory(self):
        for name in ("heap", "outside"):
            for title, passed, change in (
                ("ups and downs", True, lambda n: 600 + 150 * (n % 3)),
                ("fills in the first hours", True, lambda n: min(400 + 200 * n, 1500)),
                ("levels off", True, lambda n: min(400 + 40 * n, 960)),
                ("one high reading", True, lambda n: 2000 if n == 22 else 600),
                ("falls after the sync", True, lambda n: 1500 if n < 12 else 700),
                ("a small part of a large one", True, lambda n: 2000 + 2 * n),
                ("never freed", False, lambda n: 500 + 4 * n),
                ("never freed, with ups and downs", False, lambda n: 500 + 10 * n + 30 * (n % 3)),
                ("grows faster and faster", False, lambda n: 500 + n * n),
            ):
                with self.subTest(f"{name}: {title}"):
                    self.assertEqual(passes(rows(24, **{name: change})), passed)

    def test_what_is_not_measured_fails(self):
        missing = rows(24)
        for row in missing:
            del row["v5 offers"]
        self.assertFalse(passes(missing))
        self.assertFalse(passes(rows(24, v5_sessions=lambda n: "" if n == 4 else 1)))

    def test_discovery_that_does_nothing_fails(self):
        self.assertFalse(passes(rows(24, v5_table=lambda n: 0 if n == 1 else 9)))
        self.assertFalse(passes(rows(24, v4_bonds=lambda n: 0 if n == 24 else 9)))
        self.assertFalse(passes(rows(24, peers=lambda n: 0)))

    def test_short_hours_are_a_trial(self):
        for hours, every in ((24, 60), (3, 3600)):
            lines, fine = run.judge_soak(rows(hours), {}, hours, every)
            self.assertTrue(fine)
            self.assertIn("TRIAL", lines[-1])
            self.assertNotIn("PASS", lines[-1])

    def test_failed_readings(self):
        some = rows(24)
        some[3] = dict.fromkeys(run.COLUMNS, "") | {"hour": "4", "failed": "TimeoutError: x"}
        lines, passed = run.judge_soak(some, {}, 24)
        self.assertTrue(passed)
        self.assertTrue(any("hour 4: TimeoutError" in line for line in lines))
        for n in (8, 13):
            some[n] = some[3] | {"hour": str(n + 1)}
        self.assertFalse(run.judge_soak(some, {}, 24)[1])

    def test_lines_that_repeat(self):
        for logger, passed in (
            ("c.c.e.n.d.PeerDiscoveryManager$", False),
            ("c.c.e.n.discovery.DiscoveryConfig$", False),
            ("c.c.s.d.e.v5.SessionStore", False),
            ("c.c.s.p.udp.StaticUDPPeerGroup", False),
            ("com.chipprbots.scalanet.X", False),
            ("c.c.e.b.sync.SyncController$Impl", True),
            ("c.c.ethereum.network.ServerActor$", True),
        ):
            with self.subTest(logger):
                self.assertEqual(passes(rows(24), {f"WARN {logger} x": 20}), passed)
                self.assertTrue(passes(rows(24), {f"WARN {logger} x": 3}))

    def test_three_failed_readings_in_a_row_end_the_run(self):
        def readings(*outcomes):
            left = iter(outcomes)

            def read(*_):
                outcome = next(left)
                if isinstance(outcome, BaseException):
                    raise outcome
                return READING

            return read

        fails = TimeoutError("no answer")
        for outcomes, count, end in (
            ((READING, fails, fails, READING, fails, READING), 6, "6 of 6"),
            ((READING, fails, fails, fails), 4, "4 of 6"),
            ((READING, run.Ended("soak has ended")), 1, "1 of 6"),
        ):
            with nodes() as (work, stopped), mock.patch.object(run, "read_node", readings(*outcomes)):
                with mock.patch.object(run, "check_classes"), mock.patch.object(run, "lines_since", return_value=set()):
                    with contextlib.redirect_stdout(io.StringIO()):
                        code = main("soak", "--fukuii", __file__, "--hours", "6", "--every", "1", "--work", work)
                [folder] = Path(work).iterdir()
                self.assertEqual(len((folder / "soak.csv").read_text().splitlines()), count + 1)
                self.assertIn(end, (folder / "table.txt").read_text())
                self.assertEqual(code, 1)  # half of the readings failed, or the run ended early
                self.assertEqual(stopped, ["discv5-live-soak.service"])

    def test_classes_of_the_build(self):
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / "lib").mkdir()
            names = [f"com/chipprbots/{name.replace('.', '/')}.class" for name in run.CLASSES]
            for there in (names, names[1:]):
                with zipfile.ZipFile(Path(folder) / "lib" / "a.jar", "w") as jar:
                    for name in there:
                        jar.writestr(name, "")
                for build in (Path(folder), Path(folder) / "lib" / "a.jar"):
                    if there == names:
                        run.check_classes(build)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "ActiveSession"):
                            run.check_classes(build)

    def test_reads_what_the_node_reports(self):
        heap, objects = run.read_histogram(HISTOGRAM)
        self.assertEqual((heap, objects["v5 sessions"], objects["v5 open requests"], objects["v5 challenges"]), (50331648, 7, 2, 0))
        metrics = 'app_network_discovery_remembered{protocol="v5",store="offers"} 12.0\napp_other 3.0\n'
        self.assertEqual(run.read_stores(metrics), {"v5 offers": 12})
        with self.assertRaises(KeyError):
            run.read_counters(metrics)
        counters = "# HELP x\n" + "\n".join(f"{name} 4.0" for name in run.COUNTERS.values())
        self.assertEqual(run.read_counters(counters), dict.fromkeys(run.COUNTERS, 4.0))
        a = "2026-12-30 05:00:01,123 WARN  [c.c.e.n.d.PeerDiscoveryManager$] - No answer from 1.2.3.4 after 60 s"
        b = "2026-12-30 06:00:01,999 WARN  [c.c.e.n.d.PeerDiscoveryManager$] - No answer from 5.6.7.8 after 61 s"
        self.assertEqual(run.normal(a), run.normal(b))
        self.assertIn("PeerDiscoveryManager", run.normal(a))
        self.assertIsNone(run.normal(a.replace("WARN", "INFO")))


def main(*args: str) -> int:
    with mock.patch.object(sys, "argv", ["run.py", *args]), mock.patch.object(run.signal, "signal"):
        return run.main()


@contextlib.contextmanager
def nodes(start=None):
    """Runs whose nodes are never started: the folder for them, and the units they stop."""
    stopped = []

    def systemctl(*args):
        stopped.append(args[-1])
        return ""

    with (
        tempfile.TemporaryDirectory() as work,
        mock.patch.object(run, "take_lock", lambda: (Path(work).parent / Path(work).name).with_suffix(".lock").open("w")),
        mock.patch.object(run, "free_mb", return_value=100000),
        mock.patch.object(run, "systemctl", systemctl),
        mock.patch.object(run.Node, "start", start or (lambda node: None)),
        mock.patch.object(run.Node, "pid", return_value=1),
        mock.patch.object(run.time, "sleep"),
    ):
        try:
            yield work, stopped
        finally:
            Path(work).with_suffix(".lock").unlink(missing_ok=True)


class Commands(unittest.TestCase):
    def dry(self, *args: str) -> str:
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as work:
            with contextlib.redirect_stdout(out):
                self.assertEqual(main(*args, "--dry-run", "--work", work), 0)
            self.assertEqual(list(Path(work).iterdir()), [])
        return out.getvalue()

    def test_every_node_is_limited_and_asks_no_router(self):
        for args, count in ((["find", "--fukuii", "a.jar"], 9), (["peers", "--fukuii", "a.jar", "--previous", "b.jar"], 6), (["soak", "--fukuii", "a.jar"], 1)):
            out = self.dry(*args)
            for text in ("MemoryMax=", "RuntimeMaxSec=", "automatic-port-forwarding = false", "external-ip-detection = none", "systemd-run --user"):
                self.assertEqual(out.count(text), count, text)

    def test_the_two_know_only_the_third(self):
        out = self.dry("find", "--fukuii", "a.jar", "--rounds", "1", "--address", "192.0.2.7")
        self.assertEqual(out.count('bootstrap-nodes = ["enode://KEY@192.0.2.7:30510"], dns-discovery-domains = []'), 2)
        self.assertEqual(out.count("discv4-enabled = false"), 2)

    def test_stops_only_what_it_started(self):
        def start(node):
            if node.name.endswith("-2"):
                raise subprocess.CalledProcessError(1, "systemd-run")

        with nodes(start) as (work, stopped), contextlib.redirect_stderr(io.StringIO()):
            with mock.patch.object(run.Node, "key", return_value="k"):
                self.assertEqual(main("find", "--fukuii", __file__, "--work", work, "--address", "192.0.2.7"), 2)
            self.assertEqual(stopped, ["discv5-live-find1-1.service", "discv5-live-find1-bootnode.service"])

    def test_a_refused_run_leaves_nothing(self):
        with tempfile.TemporaryDirectory() as work, contextlib.redirect_stderr(io.StringIO()) as said:
            with mock.patch.object(run, "take_lock", side_effect=RuntimeError("another test runs")):
                for more in ([], ["--detach"]):
                    self.assertEqual(main("soak", "--fukuii", __file__, "--work", work, *more), 2)
            with mock.patch.object(run, "take_lock"):
                with mock.patch.object(run.subprocess, "run", side_effect=subprocess.CalledProcessError(1, "x")):
                    self.assertEqual(main("soak", "--fukuii", __file__, "--work", work, "--detach"), 2)
            self.assertEqual(list(Path(work).iterdir()), [])
            self.assertIn("another test runs", said.getvalue())
        with nodes() as (work, stopped), mock.patch.object(run, "free_mb", return_value=1), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(main("peers", "--fukuii", __file__, "--previous", __file__, "--work", work), 2)
            self.assertEqual((list(Path(work).iterdir()), stopped), ([], []))

    def test_one_lock_for_all_folders(self):
        with tempfile.TemporaryDirectory() as folder:
            path = run.Path
            with mock.patch.object(run, "Path", lambda *parts: path(folder, "lock") if str(parts[0]).startswith("/run/") else path(*parts)):
                with run.take_lock(), self.assertRaisesRegex(RuntimeError, "another test runs"):
                    run.take_lock()
                run.take_lock().close()

    def test_the_script_as_a_unit(self):
        with tempfile.TemporaryDirectory() as work, contextlib.chdir(work), contextlib.redirect_stdout(io.StringIO()):
            with mock.patch.object(run, "take_lock"), mock.patch.object(run.subprocess, "run") as started:
                self.assertEqual(main("soak", "--fukuii", __file__, "--detach", "--work", "here"), 0)
            [command] = started.call_args.args
            self.assertIn("--unit=discv5-live-run", command)
            self.assertNotIn("--detach", command)
            self.assertEqual(Path(command[-1]).parent, Path(work).resolve() / "here")
            self.assertTrue(Path(command[-1]).is_dir())

    def test_report(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as out:
            (Path(folder) / "soak.json").write_text(json.dumps({"hours": 24, "every": 3600}))
            with (Path(folder) / "soak.csv").open("w", newline="") as file:
                writer = run.csv.DictWriter(file, run.COLUMNS)
                writer.writeheader()
                writer.writerows(rows(24))
            self.assertEqual(main("report", "--run", folder), 0)
            self.assertIn("PASS", out.getvalue())


if __name__ == "__main__":
    unittest.main()
