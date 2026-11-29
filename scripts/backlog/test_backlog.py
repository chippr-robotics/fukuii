#!/usr/bin/env python3
"""Self-test for the shared backlog.py (ways-of-working/tools/backlog). It merges fukuii's suite and FairWins' suite:
every case runs once per project in PROJECTS (the `_fukuii` and `_fairwins` classes), and the cases that are about
the sharing itself (project selection, env fallbacks, cross-project refs, per-project branches) come last.
Each case builds throwaway bare repositories, so it runs offline in seconds and never touches a real tracker branch.

    python3 -I -m unittest ways-of-working/tools/backlog/test_backlog.py -v
"""
from __future__ import annotations

import contextlib
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))  # `python3 -I` drops the script directory from sys.path
import backlog  # noqa: E402

BACKLOG = HERE / "backlog.py"
T0 = "2026-11-08T12:00:00Z"


def item(n: int, **kw) -> dict:
    it = {"id": f"B-{n:03d}", "title": f"item {n}", "priority": "P2", "status": "open", "area": "sync",
          "opened": "2026-11-01", "refs": [], "links": {}}
    it.update(kw)
    return it


def claim(by: str, since: str, heartbeat: str | None = None, agent: str = "forge") -> dict:
    return {"by": by, "agent": agent, "since": since, "heartbeat": heartbeat or since}


def doc(*items: dict) -> dict:
    return {"version": 1, "expiry_hours": 24, "items": list(items)}


class GitCase:
    """A mixin (parametrized per project at the bottom of the file): a bare `origin` with a `tracker` branch, and
    clones of it. PROJECT names the project the CLI works on; its per-project env vars carry the fixture's settings."""

    PROJECT = "fukuii"

    @property
    def P(self) -> str:  # the env prefix: FUKUII, FAIRWINS
        return self.PROJECT.upper()

    @property
    def repo_url(self) -> str:
        return "https://github.com/" + backlog.PROJECTS[self.PROJECT]["repo"]

    def initial(self) -> dict:
        return doc(
            item(1),
            item(2),
            item(3, status="claimed", claim=claim("old", "2026-11-01T00:00:00Z")),
            item(4, status="in-progress",
                 claim=claim("busy", "2026-11-08T10:00:00Z", "2026-11-08T11:00:00Z", agent="beacon")),
        )

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="backlog-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        (self.tmp / "gitconfig").write_text("")
        self.env = {k: v for k, v in os.environ.items() if not k.startswith(("FUKUII_", "FAIRWINS_", "BACKLOG_", "GIT_"))}
        self.env.update(GIT_CONFIG_GLOBAL=str(self.tmp / "gitconfig"), GIT_CONFIG_NOSYSTEM="1",
                        GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                        GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid",
                        BACKLOG_PROJECT=self.PROJECT,
                        **{f"{self.P}_TRACKER_REMOTE": "origin",  # the fixture's clones reach the tracker as `origin`
                           f"{self.P}_TRACKER_BRANCH": "tracker"})  # the fixture names its branch `tracker`
        self.origin = self.tmp / "origin.git"
        self.git("init", "-q", "--bare", "-b", "main", str(self.origin))
        self.seed = self.tmp / "seed"
        self.git("init", "-q", "-b", "main", str(self.seed))
        self.git("-C", str(self.seed), "commit", "-q", "--allow-empty", "-m", "main")
        self.git("-C", str(self.seed), "remote", "add", "origin", str(self.origin))
        self.git("-C", str(self.seed), "push", "-q", "origin", "main")
        self.git("-C", str(self.seed), "checkout", "-q", "--orphan", "tracker")
        self.publish(self.initial(), "2026-11-06T10:00:00Z")

    def route_tracker(self, clone: Path, url: str = "https://github.com/chippr-robotics/chippr-tf-modules.git") -> None:
        """Make the clone's remote `tracker` read as URL (what the CLI checks) while git really talks to the fixture."""
        self.git("-C", str(clone), "remote", "rename", "origin", "tracker")
        self.git("-C", str(clone), "config", "remote.tracker.url", url)
        self.git("-C", str(clone), "config", f"url.{self.origin}.insteadOf", url)

    def git(self, *args: str, env: dict | None = None) -> str:
        r = subprocess.run(["git", *args], capture_output=True, text=True, env=env or self.env)
        if r.returncode != 0:
            raise AssertionError(f"git {args} failed: {r.stderr}")
        return r.stdout

    def publish(self, d: dict, date: str) -> None:
        with open(self.seed / "backlog.yaml", "w", encoding="utf-8", newline="\n") as f:
            f.write(backlog.dump(d))
        env = dict(self.env, GIT_AUTHOR_DATE=date, GIT_COMMITTER_DATE=date)
        self.git("-C", str(self.seed), "add", "backlog.yaml", env=env)
        self.git("-C", str(self.seed), "commit", "-q", "-m", f"seed {date}", env=env)
        self.git("-C", str(self.seed), "push", "-q", "origin", "tracker", env=env)

    def clone(self, name: str) -> Path:
        path = self.tmp / name
        self.git("clone", "-q", str(self.origin), str(path))
        return path

    def cli(self, clone: Path, *args: str, by: str | None = None, now: str = T0) -> subprocess.CompletedProcess:
        cmd = [sys.executable, "-I", str(BACKLOG), *args, "--repo", str(clone)]
        if by:
            cmd += ["--by", by]
        return subprocess.run(cmd, capture_output=True, text=True, env=dict(self.env, **{f"{self.P}_BACKLOG_NOW": now}))

    def remote(self) -> dict:
        return backlog.parse(self.git("--git-dir", str(self.origin), "cat-file", "blob", "tracker:backlog.yaml"))

    def remote_item(self, iid: str) -> dict:
        return next(i for i in self.remote()["items"] if i["id"] == iid)

    def last_message(self) -> str:
        return self.git("--git-dir", str(self.origin), "log", "-1", "--format=%B", "tracker")


class ClaimTests(GitCase):
    def test_claim_leaves_the_checkout_alone(self):
        a = self.clone("a")
        head = self.git("-C", str(a), "rev-parse", "HEAD")
        r = self.cli(a, "claim", "B-001", "--agent", "forge", "--branch", "fix/x", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-001")
        self.assertEqual(it["status"], "claimed")
        self.assertEqual(it["claim"], {"by": "fc", "agent": "forge", "since": T0, "heartbeat": T0, "branch": "fix/x"})
        self.assertEqual(self.git("-C", str(a), "rev-parse", "HEAD"), head)
        self.assertEqual(self.git("-C", str(a), "status", "--porcelain"), "")
        self.assertEqual(self.git("-C", str(a), "branch", "--list", "tracker"), "")
        self.assertEqual(len(self.git("-C", str(a), "worktree", "list").splitlines()), 1)
        self.assertIn("tracker: claim B-001 by fc (forge)", self.last_message())

    def test_two_racing_claims_exactly_one_wins(self):
        clones = [self.clone(f"c{i}") for i in range(4)]
        results: dict[int, subprocess.CompletedProcess] = {}
        gate = threading.Barrier(len(clones))

        def run(i: int):
            gate.wait()
            results[i] = self.cli(clones[i], "claim", "B-002", "--agent", "main", by=f"node{i}")

        threads = [threading.Thread(target=run, args=(i,)) for i in range(len(clones))]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=120)
        codes = sorted(r.returncode for r in results.values())
        self.assertEqual(codes, [0, 3, 3, 3], {i: r.stderr for i, r in results.items()})
        winner = next(i for i, r in results.items() if r.returncode == 0)
        self.assertEqual(self.remote_item("B-002")["claim"]["by"], f"node{winner}")
        for i, r in results.items():
            if i != winner:
                self.assertIn(f"held by node{winner}", r.stderr)
        log = self.git("--git-dir", str(self.origin), "log", "--format=%s", "tracker")
        self.assertEqual(log.count("tracker: claim B-002"), 1)

    def test_a_lost_push_refetches_and_refuses(self):
        a, b = self.clone("a"), self.clone("b")
        real_push = backlog.Tracker.push
        pushes = []

        def racing_push(tracker, commit, base):
            if not pushes:  # alpha lands its claim between beta's fetch and beta's push
                r = self.cli(a, "claim", "B-002", "--agent", "forge", by="alpha")
                self.assertEqual(r.returncode, 0, r.stderr)
            pushes.append(commit)
            return real_push(tracker, commit, base)

        err = io.StringIO()
        with mock.patch.dict(os.environ, dict(self.env, **{f"{self.P}_BACKLOG_NOW": T0}), clear=True), \
                mock.patch.object(backlog.Tracker, "push", racing_push), contextlib.redirect_stderr(err):
            rc = backlog.main(["claim", "B-002", "--agent", "beacon", "--by", "beta", "--repo", str(b)])
        self.assertEqual(rc, 3, err.getvalue())
        self.assertEqual(len(pushes), 1)  # rejected once, then the re-check refused without another push
        self.assertIn("held by alpha", err.getvalue())
        self.assertEqual(self.remote_item("B-002")["claim"]["by"], "alpha")

    def test_an_expired_claim_can_be_forced(self):
        a = self.clone("a")
        r = self.cli(a, "claim", "B-003", "--agent", "forge", by="new")
        self.assertEqual(r.returncode, 3)
        self.assertIn("EXPIRED", r.stderr)
        self.assertIn("--force", r.stderr)
        self.assertEqual(self.remote_item("B-003")["claim"]["by"], "old")
        r = self.cli(a, "claim", "B-003", "--agent", "forge", "--force", by="new")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.remote_item("B-003")["claim"]["by"], "new")
        msg = self.last_message()
        self.assertIn("took over an expired claim", msg)
        self.assertIn("EXPIRED claim by old", msg)

    def test_an_unexpired_claim_cannot_be_forced(self):
        a = self.clone("a")
        r = self.cli(a, "claim", "B-004", "--agent", "forge", "--force", by="new")
        self.assertEqual(r.returncode, 3)
        self.assertIn("held by busy (beacon)", r.stderr)
        self.assertIn("since 2026-11-08T10:00:00Z", r.stderr)
        self.assertEqual(self.remote_item("B-004")["claim"]["by"], "busy")

    def test_a_heartbeat_extends_the_claim(self):
        a = self.clone("a")
        old = self.remote_item("B-004")["claim"]
        later = "2026-11-09T20:00:00Z"  # 33 h after the seeded heartbeat
        self.assertTrue(backlog.claim_state(old, 24, backlog.parse_stamp(later))[0])
        r = self.cli(a, "heartbeat", "B-004", by="busy", now="2026-11-09T10:00:00Z")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.remote_item("B-004")["claim"]["heartbeat"], "2026-11-09T10:00:00Z")
        r = self.cli(a, "claim", "B-004", "--agent", "forge", "--force", by="new", now=later)
        self.assertEqual(r.returncode, 3, r.stderr)
        self.assertEqual(self.remote_item("B-004")["claim"]["by"], "busy")

    def test_a_heartbeat_by_someone_else_is_refused(self):
        r = self.cli(self.clone("a"), "heartbeat", "B-004", by="other")
        self.assertEqual(r.returncode, 3)
        self.assertIn("not held by other", r.stderr)

    def test_identity_is_required(self):
        r = self.cli(self.clone("a"), "claim", "B-001", "--agent", "forge")
        self.assertEqual(r.returncode, 1)
        self.assertIn(f"{self.P}_NODE", r.stderr)

    def test_status_review_and_done(self):
        a = self.clone("a")
        self.assertEqual(self.cli(a, "status", "B-001", "in-progress", by="fc").returncode, 3)  # claim first
        self.assertEqual(self.cli(a, "claim", "B-001", "--agent", "forge", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "status", "B-001", "in-progress", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "status", "B-001", "review", by="fc").returncode, 3)  # needs --pr
        self.assertEqual(self.cli(a, "status", "B-001", "review", "--pr", "1750", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "done", "B-001", by="other").returncode, 3)  # live claim of fc
        r = self.cli(a, "done", "B-001", "--pr", "1750", by="fc", now="2026-11-09T08:00:00Z")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-001")
        self.assertEqual((it["status"], it["closed"], it["links"]["prs"]), ("done", "2026-11-09", [1750]))
        self.assertNotIn("claim", it)

    def test_blocked_needs_a_reason_and_release_reopens(self):
        a = self.clone("a")
        self.assertEqual(self.cli(a, "claim", "B-001", "--agent", "forge", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "status", "B-001", "blocked", by="fc").returncode, 3)
        self.assertEqual(self.cli(a, "status", "B-001", "blocked", "--note", "waits for #1747", by="fc").returncode, 0)
        r = self.cli(a, "release", "B-001", "--reason", "switching to B-002", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-001")
        self.assertEqual(it["status"], "blocked")  # releasing does not unblock
        self.assertNotIn("claim", it)
        self.assertIn("released by fc: switching to B-002", it["notes"])
        self.assertEqual(self.cli(a, "claim", "B-002", "--agent", "forge", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "release", "B-002", by="fc").returncode, 0)
        self.assertEqual(self.remote_item("B-002")["status"], "open")

    def test_add_assigns_the_next_id(self):
        r = self.cli(self.clone("a"), "add", "--title", "new: thing", "--priority", "P1", "--area", "rpc",
                     "--issue", "12", "--ref", "#1654-B", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), "B-005")
        it = self.remote_item("B-005")
        self.assertEqual((it["title"], it["links"], it["refs"], it["opened"]),
                         ("new: thing", {"issues": [12]}, ["#1654-B"], "2026-11-08"))

    def test_priority_changes_with_a_reason_and_leaves_the_claim(self):
        a = self.clone("a")
        before = self.remote_item("B-004")["claim"]
        r = self.cli(a, "priority", "B-004", "P1", "--reason", "blocks every release PR", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)  # anyone: B-004 is held by `busy`
        self.assertEqual(r.stdout.strip(), "B-004 is now P1 (was P2)")
        it = self.remote_item("B-004")
        self.assertEqual((it["priority"], it["status"], it["claim"]), ("P1", "in-progress", before))
        self.assertIn("2026-11-08 priority P2->P1 by fc: blocks every release PR", it["notes"])
        self.assertIn("tracker: B-004 priority P2 -> P1 by fc", self.last_message())

    def test_priority_refusals_and_no_op(self):
        a = self.clone("a")
        self.assertEqual(self.cli(a, "priority", "B-001", "P1", "--reason", " ", by="fc").returncode, 3)
        self.assertEqual(self.cli(a, "priority", "B-001", "P9", "--reason", "x", by="fc").returncode, 2)
        self.assertEqual(self.cli(a, "drop", "B-002", "--reason", "dup", by="fc").returncode, 0)
        r = self.cli(a, "priority", "B-002", "P1", "--reason", "x", by="fc")
        self.assertEqual(r.returncode, 3)
        self.assertIn("B-002 is dropped", r.stderr)
        tip = self.git("--git-dir", str(self.origin), "rev-parse", "tracker")
        r = self.cli(a, "priority", "B-001", "P2", "--reason", "x", by="fc")
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "B-001 is already P2"))
        self.assertEqual(self.git("--git-dir", str(self.origin), "rev-parse", "tracker"), tip)  # nothing written


    def test_note_on_an_unclaimed_item_leaves_status_and_claim(self):
        a = self.clone("a")
        r = self.cli(a, "note", "B-001", "--text", "repro:  run   the sync twice", by="fc")
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "noted B-001"), r.stderr)
        it = self.remote_item("B-001")
        self.assertEqual((it["status"], it.get("claim")), ("open", None))
        self.assertEqual(it["notes"], "2026-11-08 note by fc: repro: run the sync twice")
        self.assertIn("tracker: note B-001 by fc", self.last_message())
        before = self.remote_item("B-004")  # held by `busy`: anyone may note it, and the claim stays
        r = self.cli(a, "note", "B-004", "--text", "see #1750", by="fc", now="2026-11-08T13:00:00Z")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-004")
        self.assertEqual((it["status"], it["claim"]), (before["status"], before["claim"]))
        self.assertEqual(it["notes"], "2026-11-08 note by fc: see #1750")

    def test_note_keeps_the_last_three_lines_and_refusals(self):
        a = self.clone("a")
        for n in range(4):
            self.assertEqual(self.cli(a, "note", "B-001", "--text", f"n{n}", by="fc").returncode, 0)
        self.assertEqual(self.remote_item("B-001")["notes"].split("\n"),
                         [f"2026-11-08 note by fc: n{n}" for n in (1, 2, 3)])
        tip = self.git("--git-dir", str(self.origin), "rev-parse", "tracker")
        self.assertEqual(self.cli(a, "note", "B-001", "--text", "  ", by="fc").returncode, 3)
        self.assertEqual(self.cli(a, "note", "B-001", by="fc").returncode, 2)  # --text is required
        self.assertEqual(self.cli(a, "note", "B-001", "--text", "x").returncode, 1)  # no --by
        self.assertEqual(self.git("--git-dir", str(self.origin), "rev-parse", "tracker"), tip)  # nothing written
        self.assertEqual(self.cli(a, "drop", "B-002", "--reason", "dup", by="fc").returncode, 0)
        r = self.cli(a, "note", "B-002", "--text", "x", by="fc")
        self.assertEqual(r.returncode, 3)
        self.assertIn("B-002 is dropped", r.stderr)


class CheckTests:
    PROJECT = "fukuii"

    def check(self, d: dict) -> subprocess.CompletedProcess:
        with tempfile.TemporaryDirectory() as t:
            f = Path(t) / "backlog.yaml"
            f.write_text(backlog.dump(d) if not backlog.validate(d) else _raw(d), encoding="utf-8")
            return subprocess.run([sys.executable, "-I", str(BACKLOG), "check", "--file", str(f), "--project", self.PROJECT],
                                  capture_output=True, text=True)

    def test_a_valid_backlog_passes(self):
        r = self.check(doc(item(1), item(2, status="done", closed="2026-11-08")))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("OK", r.stdout)

    def test_a_bad_status_is_rejected(self):
        r = self.check(doc(item(1, status="wip")))
        self.assertEqual(r.returncode, 1)
        self.assertIn("status must be one of", r.stderr)

    def test_a_duplicate_id_is_rejected(self):
        r = self.check(doc(item(1), item(1, title="again")))
        self.assertEqual(r.returncode, 1)
        self.assertIn("duplicate id", r.stderr)

    def test_claims_and_closures_follow_the_status(self):
        errs = backlog.validate(doc(item(1, claim=claim("x", T0)), item(2, status="review"),
                                    item(3, status="done"), item(4, oops=1)))
        text = "\n".join(errs)
        self.assertIn("B-001: status open must not carry a claim", text)
        self.assertIn("B-002: status review needs a claim", text)
        self.assertIn("B-003: a done item needs `closed`", text)
        self.assertIn("B-004: unknown fields ['oops']", text)

    def test_a_duplicate_key_is_rejected(self):
        with self.assertRaises(backlog.BacklogError):
            backlog.parse("version: 1\nversion: 1\nexpiry_hours: 24\nitems: []\n")

    def test_dump_round_trips_awkward_text(self):
        d = doc(item(1, title="CHASE A: `max-open-files` # not a comment", refs=["#1654-B", "10e", "yes", "a, b"],
                     notes="first line: with colon\n* a bullet-looking line\n\"quoted\""),
                item(2, title="'single' and \"double\" quotes", notes="no"))
        text = backlog.dump(d)
        self.assertEqual(backlog.parse(text), d)
        self.assertNotIn("\r", text)


def _raw(d: dict) -> str:
    """An invalid document written plainly (dump() refuses nothing, but keep the test independent of it)."""
    import yaml
    return yaml.safe_dump(d, sort_keys=False)


class RenderTests(GitCase):
    def test_render_is_deterministic_and_complete(self):
        d = self.initial()
        d["items"].append(item(5, status="review", priority="P1", links={"prs": [1747]},
                               claim=claim("fc", "2026-11-07T09:00:00Z", "2026-11-08T09:00:00Z")))
        d["items"].append(item(6, status="done", closed="2026-11-07", links={"prs": [1746]}))
        self.publish(d, "2026-11-07T10:00:00Z")
        a = self.clone("a")
        outs = [self.tmp / "o1", self.tmp / "o2"]
        for o in outs:
            r = self.cli(a, "render", "--out", str(o), "--now", T0)
            self.assertEqual(r.returncode, 0, r.stderr)
        for name in ("index.md", "burndown.svg"):
            self.assertEqual((outs[0] / name).read_bytes(), (outs[1] / name).read_bytes(), name)
        page = (outs[0] / "index.md").read_text(encoding="utf-8")
        for heading in ("# Tracker", "## Burn-down", "## Claimed now", "## In review", "## Open, by priority",
                        "## Recently done (14 days)", "## How to claim"):
            self.assertIn(heading, page)
        self.assertIn("**STALE**", page)  # B-003's claim is a week old
        self.assertIn(f"{self.repo_url}/pull/1747", page)
        self.assertIn("| 2026-11-08 |", page)  # history filled to today
        self.assertIn("| 2026-11-06 |", page)
        relative = re.findall(r"\]\((?!https://|#|burndown\.svg\))([^)]*)\)", page)
        self.assertEqual(relative, [], "the page may link only to absolute URLs and its own chart")
        svg = ET.parse(outs[0] / "burndown.svg").getroot()
        self.assertEqual(len(svg.findall(".//{http://www.w3.org/2000/svg}polyline")), 5)
        self.assertNotIn(b"\r", (outs[0] / "index.md").read_bytes())


class SprintTests(GitCase):
    """FairWins' addition (now for every project): an item may be committed to a weekly sprint, named by its ISO week."""

    def test_week_validation(self):
        for good in ("2026-W49", "2026-W01", "2026-W53"):  # 2026 has 53 ISO weeks
            self.assertTrue(backlog.week_ok(good), good)
        for bad in ("2026-W00", "2027-W53", "2026-W54", "2026W49", "2026-w49", "26-W49", "", None, 49):
            self.assertFalse(backlog.week_ok(bad), repr(bad))
        self.assertEqual(backlog.check_item(item(1, sprint="2026-W49")), [])
        self.assertTrue(any("sprint must be an ISO week" in m for m in backlog.check_item(item(1, sprint="2026-49"))))

    def test_sprint_set_move_and_clear_with_a_reason(self):
        a = self.clone("a")
        r = self.cli(a, "sprint", "B-001", "2026-W46", "--reason", "committed at planning", by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.remote_item("B-001")["sprint"], "2026-W46")
        self.assertIn("2026-11-08 sprint unset -> 2026-W46 by planner: committed at planning",
                      self.remote_item("B-001")["notes"])
        self.assertIn("B-001 sprint unset -> 2026-W46 by planner", self.last_message())
        # anyone may move a claimed item's sprint; the claim stays
        r = self.cli(a, "sprint", "B-004", "current", "--reason", "carry-over", by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-004")
        self.assertEqual(it["sprint"], "2026-W45")  # T0 is Sunday 2026-11-08, ISO week 45
        self.assertEqual(it["claim"]["by"], "busy")
        r = self.cli(a, "sprint", "B-001", "--clear", "--reason", "deferred", by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertNotIn("sprint", self.remote_item("B-001"))
        r = self.cli(a, "sprint", "B-001", "--clear", "--reason", "again", by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("already unset", r.stdout)

    def test_sprint_refusals(self):
        d = self.initial()
        d["items"].append(item(5, status="done", closed="2026-11-07"))
        self.publish(d, "2026-11-07T10:00:00Z")
        a = self.clone("a")
        r = self.cli(a, "sprint", "B-005", "2026-W46", "--reason", "x", by="planner")
        self.assertEqual(r.returncode, 3)
        self.assertIn("B-005 is done", r.stderr)
        r = self.cli(a, "sprint", "B-001", "2026-W46", "--reason", " ", by="planner")
        self.assertEqual(r.returncode, 3)
        r = self.cli(a, "sprint", "B-001", "2026-W99", "--reason", "x", by="planner")
        self.assertEqual(r.returncode, 1)
        self.assertIn("not an ISO week", r.stderr)
        r = self.cli(a, "sprint", "B-001", "2026-W46", "--clear", "--reason", "x", by="planner")
        self.assertEqual(r.returncode, 1)

    def test_add_with_a_sprint_and_list_filter(self):
        a = self.clone("a")
        r = self.cli(a, "add", "--title", "wire the gate", "--priority", "P1", "--area", "release",
                     "--sprint", "current", by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.remote_item("B-005")["sprint"], "2026-W45")
        r = self.cli(a, "add", "--title", "later", "--priority", "P2", "--area", "docs", "--sprint", "2026-W47",
                     by="planner")
        self.assertEqual(r.returncode, 0, r.stderr)
        r = self.cli(a, "list", "--sprint", "current")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("B-005", r.stdout)
        self.assertNotIn("B-006", r.stdout)
        self.assertIn("(1 items)", r.stderr)
        r = self.cli(a, "list", "--sprint", "2026-W47")
        self.assertIn("B-006", r.stdout)
        self.assertNotIn("B-005", r.stdout)

    def test_a_missing_tracker_remote_names_the_setup_command(self):
        a = self.clone("a")
        cmd = [sys.executable, "-I", str(BACKLOG), "list", "--repo", str(a)]
        env = {k: v for k, v in self.env.items() if k != f"{self.P}_TRACKER_REMOTE"}
        r = subprocess.run(cmd, capture_output=True, text=True, env=env)  # default remote `tracker` is absent
        self.assertEqual(r.returncode, 1)
        self.assertIn("git remote add tracker https://github.com/chippr-robotics/chippr-tf-modules.git", r.stderr)

    def test_render_shows_the_current_sprint(self):
        d = self.initial()
        d["items"][0]["sprint"] = "2026-W45"
        d["items"].append(item(5, status="done", closed="2026-11-07", sprint="2026-W45"))
        d["items"].append(item(6, sprint="2026-W46"))
        self.publish(d, "2026-11-07T10:00:00Z")
        a = self.clone("a")
        o = self.tmp / "o"
        r = self.cli(a, "render", "--out", str(o), "--now", T0)
        self.assertEqual(r.returncode, 0, r.stderr)
        page = (o / "index.md").read_text(encoding="utf-8")
        self.assertIn("## This sprint (2026-W45)", page)
        self.assertIn("**1 of 2 committed items done.**", page)
        section = page.split("## This sprint (2026-W45)", 1)[1].split("## Burn-down", 1)[0]
        self.assertIn("| B-001 |", section)
        self.assertNotIn("| B-006 |", section)
        self.assertIn("| Item | Title | Area | Size | Sprint | Links | Refs |", page)


class PruneTests(GitCase):
    def initial(self) -> dict:
        return doc(
            item(1, status="done", closed="2026-11-02", links={"prs": [10]}),
            item(2, status="dropped", closed="2026-11-07", notes="2026-11-07 dropped: superseded"),
            item(3, depends_on=["B-001"]),
            item(4, status="done", closed="2026-11-07"),
            item(5),
        )

    def archive(self) -> list:
        return backlog.parse_archive(
            self.git("--git-dir", str(self.origin), "cat-file", "blob", "tracker:archive.yaml"))

    def test_prune_moves_closed_items_and_keeps_their_ids_taken(self):
        a = self.clone("a")
        r = self.cli(a, "prune", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        # B-001 is done but B-003 depends on it: it stays, so a pre-archive backlog.py still validates the file
        self.assertEqual([i["id"] for i in self.remote()["items"]], ["B-001", "B-003", "B-005"])
        self.assertEqual([i["id"] for i in self.archive()], ["B-002", "B-004"])
        self.assertEqual(backlog.validate(self.remote()), [])  # backlog.yaml alone: what an older CLI checks
        self.assertIn("prune 2 closed items", self.last_message())
        # the next id is not one of the archived ones, and an archived id cannot be claimed
        self.assertEqual(self.cli(a, "add", "--title", "new", "--priority", "P3", "--area", "ci", by="fc").returncode, 0)
        self.assertEqual(self.remote()["items"][-1]["id"], "B-006")
        r = self.cli(a, "claim", "B-002", "--agent", "forge", by="fc")
        self.assertEqual(r.returncode, 3, r.stderr)
        self.assertIn("archived", r.stderr)
        # show and list --all still find them; check counts both files
        self.assertIn("B-002", self.cli(a, "show", "B-002").stdout)
        self.assertIn("B-004", self.cli(a, "list", "--all").stdout)
        r = self.cli(a, "check")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("2 archived", r.stdout)

    def test_prune_before_a_date_and_dry_run(self):
        a = self.clone("a")
        r = self.cli(a, "prune", "--before", "2026-11-08", "--dry-run", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("B-002", r.stdout)
        self.assertNotIn("B-001", r.stdout)  # done, but B-003 depends on it
        self.assertEqual(len(self.remote()["items"]), 5)  # a dry run writes nothing
        # B-001 is the only item closed before 11-05 and it is needed, so nothing moves
        self.assertIn("nothing to prune", self.cli(a, "prune", "--before", "2026-11-05", by="fc").stdout)
        self.assertFalse(self.git("--git-dir", str(self.origin), "ls-tree", "tracker", "archive.yaml").strip())
        self.assertEqual(self.cli(a, "prune", "--before", "2026-11-08", by="fc").returncode, 0)
        self.assertEqual([i["id"] for i in self.archive()], ["B-002", "B-004"])
        self.assertIn("nothing to prune", self.cli(a, "prune", by="fc").stdout)

    def test_a_later_write_keeps_the_archive_and_the_counts_hold(self):
        a = self.clone("a")
        before = backlog.counts(self.remote())
        self.assertEqual(self.cli(a, "prune", by="fc").returncode, 0)
        self.assertEqual(self.cli(a, "claim", "B-005", "--agent", "forge", by="fc").returncode, 0)
        self.assertEqual(len(self.archive()), 2)
        merged = dict(self.remote(), archived=self.archive())
        self.assertEqual(backlog.counts(merged), before)  # scope and done unchanged by a prune

    def test_prune_restores_archived_items_a_live_item_depends_on(self):
        # an archive written before the rule: B-001 archived while B-003 depends on it
        d = self.initial()
        d["items"] = [i for i in d["items"] if i["id"] != "B-001"]
        with open(self.seed / "archive.yaml", "w", encoding="utf-8", newline="\n") as f:
            f.write(backlog.dump_archive([item(1, status="done", closed="2026-11-02", links={"prs": [10]})]))
        self.git("-C", str(self.seed), "add", "archive.yaml")
        self.publish(d, "2026-11-07T10:00:00Z")
        self.assertTrue(backlog.validate(self.remote()))  # an older CLI would refuse every write here
        a = self.clone("a")
        r = self.cli(a, "prune", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(backlog.validate(self.remote()), [])
        self.assertIn("B-001", [i["id"] for i in self.remote()["items"]])
        self.assertNotIn("B-001", [i["id"] for i in self.archive()])
        self.assertIn("restored 1", self.last_message())

    def test_prune_keeps_the_whole_dependency_chain(self):
        # B-003 (open) -> B-001 (done) -> B-002 (dropped): both closed items stay, B-004 moves
        d = self.initial()
        next(i for i in d["items"] if i["id"] == "B-001")["depends_on"] = ["B-002"]
        self.publish(d, "2026-11-07T10:00:00Z")
        a = self.clone("a")
        self.assertEqual(self.cli(a, "prune", by="fc").returncode, 0)
        self.assertEqual([i["id"] for i in self.archive()], ["B-004"])
        self.assertEqual(backlog.validate(self.remote()), [])

    def test_check_rejects_a_bad_archive(self):
        d = self.tmp / "b.yaml"
        d.write_text(backlog.dump(doc(item(1), item(2))))
        arch = self.tmp / "a.yaml"
        arch.write_text(backlog.dump_archive([item(2, status="done", closed="2026-11-02"),
                                              item(3, status="open")]))
        r = subprocess.run([sys.executable, "-I", str(BACKLOG), "check", "--file", str(d), "--archive-file", str(arch)],
                           capture_output=True, text=True, env=self.env)
        self.assertEqual(r.returncode, 1)
        self.assertIn("duplicate id", r.stderr)
        self.assertIn("only done or dropped items are archived", r.stderr)



# ---------------------------------------------------------------------------------- what only the shared CLI has


class SharingTests(GitCase):
    """Project selection, the generic env fallbacks, cross-project refs and the per-project branches."""

    def raw(self, clone: Path | None, *args: str, env: dict | None = None, drop: tuple = (), now: str = T0,
            cwd: Path | None = None, pin: bool = True) -> subprocess.CompletedProcess:
        """Run the CLI with the fixture's env minus DROP plus ENV, so a case sets exactly the variables it is about."""
        e = {k: v for k, v in self.env.items() if k not in drop}
        e.update(env or {})
        if pin:
            e.setdefault(f"{self.P}_BACKLOG_NOW", now)
        cmd = [sys.executable, "-I", str(BACKLOG), *args]
        if clone is not None:
            cmd += ["--repo", str(clone)]
        return subprocess.run(cmd, capture_output=True, text=True, env=e, cwd=cwd)

    def drop_project_env(self) -> tuple:
        return ("BACKLOG_PROJECT", f"{self.P}_TRACKER_REMOTE", f"{self.P}_TRACKER_BRANCH")

    # -- the registry

    def test_the_registry_names_both_projects_and_their_branches(self):
        self.assertEqual(set(backlog.PROJECTS), {"fukuii", "fairwins"})
        self.assertEqual(backlog.PROJECTS["fukuii"]["tracker_branch"], "tracker-fukuii")
        self.assertEqual(backlog.PROJECTS["fairwins"]["tracker_branch"], "tracker-fairwins")
        self.assertEqual(backlog.PROJECTS["fukuii"]["repo"], "chippr-robotics/fukuii")
        self.assertEqual(backlog.PROJECTS["fairwins"]["repo"], "chippr-robotics/fairwins-platform")
        for name, cfg in backlog.PROJECTS.items():
            self.assertIsNone(cfg["page_dir"], f"{name}: no docs-site path is hard-coded")
            for key in ("header", "archive_header", "protocol", "node_example", "agent_example"):
                self.assertTrue(cfg[key], f"{name}.{key}")
            self.assertTrue(all(l.startswith("#") for l in cfg["header"].splitlines()), name)

    def test_each_project_writes_its_own_header(self):
        a = self.clone("a")
        r = self.cli(a, "claim", "B-001", "--agent", "forge", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        text = self.git("--git-dir", str(self.origin), "cat-file", "blob", "tracker:backlog.yaml")
        self.assertTrue(text.startswith(backlog.PROJECTS[self.PROJECT]["header"]), text[:200])
        other = next(n for n in backlog.PROJECTS if n != self.PROJECT)
        self.assertNotIn(backlog.PROJECTS[other]["header"].splitlines()[0], text)

    # -- project selection

    def test_project_comes_from_the_flag(self):
        a = self.clone("a")
        r = self.raw(a, "list", "--project", self.PROJECT, drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 0, r.stderr)
        r = self.raw(a, "--project", self.PROJECT, "list", drop=("BACKLOG_PROJECT",))  # before the command too
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_project_comes_from_the_environment(self):
        r = self.raw(self.clone("a"), "list")  # the fixture sets BACKLOG_PROJECT
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_the_flag_beats_the_environment(self):
        a = self.clone("a")
        other = next(n for n in backlog.PROJECTS if n != self.PROJECT)
        env = {"BACKLOG_PROJECT": other, f"{other.upper()}_TRACKER_REMOTE": "origin",
               f"{other.upper()}_TRACKER_BRANCH": "tracker"}
        r = self.raw(a, "claim", "B-001", "--agent", "x", "--project", self.PROJECT, "--by", "fc", env=env)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertTrue(self.git("--git-dir", str(self.origin), "cat-file", "blob", "tracker:backlog.yaml")
                        .startswith(backlog.PROJECTS[self.PROJECT]["header"]))

    def test_project_is_inferred_from_the_git_remote(self):
        a = self.clone("a")
        self.git("-C", str(a), "remote", "add", "upstream", self.repo_url + ".git")  # never fetched
        r = self.raw(a, "list", drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.git("-C", str(a), "remote", "set-url", "upstream", "git@github.com:" + backlog.PROJECTS[self.PROJECT]["repo"] + ".git")
        r = self.raw(a, "list", drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_an_ambiguous_or_unknown_project_exits_1_and_says_how_to_choose(self):
        a = self.clone("a")
        for name, cfg in backlog.PROJECTS.items():
            self.git("-C", str(a), "remote", "add", f"up-{name}", f"https://github.com/{cfg['repo']}.git")
        r = self.raw(a, "list", drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 1)
        self.assertIn("match several projects", r.stderr)
        self.assertIn("--project", r.stderr)
        self.assertIn("BACKLOG_PROJECT", r.stderr)
        b = self.clone("b")  # only a bare local `origin`: nothing to infer from
        r = self.raw(b, "list", drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 1)
        self.assertIn("--project", r.stderr)
        self.assertIn("BACKLOG_PROJECT", r.stderr)
        r = self.raw(b, "list", "--project", "nope")
        self.assertEqual(r.returncode, 1)
        self.assertIn("unknown project 'nope'", r.stderr)
        r = self.raw(b, "list", drop=("BACKLOG_PROJECT",), env={"BACKLOG_PROJECT": "nope"})
        self.assertEqual(r.returncode, 1)

    def test_a_lookalike_repository_does_not_match(self):
        a = self.clone("a")
        self.git("-C", str(a), "remote", "add", "fork", "https://github.com/someone/fukuii.git")
        self.git("-C", str(a), "remote", "add", "other", "https://github.com/chippr-robotics/fukuii-docs.git")
        r = self.raw(a, "list", drop=("BACKLOG_PROJECT",))
        self.assertEqual(r.returncode, 1)

    def test_check_and_render_file_need_no_project(self):
        f = self.tmp / "b.yaml"
        f.write_text(backlog.dump(doc(item(1))), encoding="utf-8")
        elsewhere = self.tmp / "nowhere"
        elsewhere.mkdir()
        r = self.raw(None, "check", "--file", str(f), drop=("BACKLOG_PROJECT",), cwd=elsewhere)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("OK", r.stdout)
        r = self.raw(None, "render", "--file", str(f), "--now", T0, drop=("BACKLOG_PROJECT",), cwd=elsewhere)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("# Tracker", r.stdout)
        r = self.raw(None, "check", "--file", str(f), "--project", self.PROJECT, drop=("BACKLOG_PROJECT",), cwd=elsewhere)
        self.assertEqual(r.returncode, 0, r.stderr)
        r = self.raw(None, "check", "--file", str(f), "--project", "nope", cwd=elsewhere)
        self.assertEqual(r.returncode, 1)  # a project that is named must still exist
        r = self.raw(None, "list", drop=("BACKLOG_PROJECT",), cwd=elsewhere)
        self.assertEqual(r.returncode, 1)  # anything that reads the branch still needs one
        self.assertIn("--project", r.stderr)

    # -- env: per-project first, generic as the fallback

    def test_generic_env_vars_are_the_fallback(self):
        a = self.clone("a")
        env = {f"{self.P}_TRACKER_REMOTE": "origin", f"{self.P}_TRACKER_BRANCH": "tracker", "BACKLOG_NODE": "gnode",
               "BACKLOG_AGENT": "gagent", "BACKLOG_NOW": "2026-11-09T08:00:00Z"}
        drop = ("BACKLOG_PROJECT", f"{self.P}_BACKLOG_NOW")
        r = self.raw(a, "claim", "B-001", "--project", self.PROJECT, drop=drop, env=env, pin=False)
        self.assertEqual(r.returncode, 0, r.stderr)
        c = self.remote_item("B-001")["claim"]
        self.assertEqual((c["by"], c["agent"], c["since"]), ("gnode", "gagent", "2026-11-09T08:00:00Z"))

    def test_per_project_env_vars_beat_the_generic_ones(self):
        a = self.clone("a")
        env = {"BACKLOG_NODE": "gnode", f"{self.P}_NODE": "pnode", "BACKLOG_AGENT": "gagent",
               f"{self.P}_AGENT": "pagent", "BACKLOG_TRACKER_BRANCH": "nonexistent",
               "BACKLOG_NOW": "2026-01-01T00:00:00Z"}
        r = self.raw(a, "claim", "B-001", env=env)  # fixture: <P>_TRACKER_BRANCH=tracker, <P>_BACKLOG_NOW=T0
        self.assertEqual(r.returncode, 0, r.stderr)
        c = self.remote_item("B-001")["claim"]
        self.assertEqual((c["by"], c["agent"], c["since"]), ("pnode", "pagent", T0))

    def test_another_projects_env_vars_are_ignored(self):
        other = next(n for n in backlog.PROJECTS if n != self.PROJECT).upper()
        r = self.raw(self.clone("a"), "claim", "B-001", "--agent", "x", env={f"{other}_NODE": "intruder"})
        self.assertEqual(r.returncode, 1)
        self.assertIn(f"{self.P}_NODE", r.stderr)

    def test_the_default_remote_and_branch(self):
        """No env at all: remote `tracker`, branch `tracker-<project>`."""
        a = self.clone("a")
        self.route_tracker(a)
        self.git("--git-dir", str(self.origin), "branch", f"tracker-{self.PROJECT}", "tracker")
        r = self.raw(a, "claim", "B-001", "--agent", "x", "--by", "fc",
                     drop=self.drop_project_env(), env={"BACKLOG_PROJECT": self.PROJECT})
        self.assertEqual(r.returncode, 0, r.stderr)
        log = self.git("--git-dir", str(self.origin), "log", "-1", "--format=%s", f"tracker-{self.PROJECT}")
        self.assertIn("tracker: claim B-001 by fc (x)", log)
        self.assertNotIn("claim", self.git("--git-dir", str(self.origin), "log", "-1", "--format=%s", "tracker"))

    def test_a_missing_remote_command_uses_the_configured_name(self):
        a = self.clone("a")
        r = self.raw(a, "list", env={f"{self.P}_TRACKER_REMOTE": "elsewhere"})
        self.assertEqual(r.returncode, 1)
        self.assertIn("git remote add elsewhere https://github.com/chippr-robotics/chippr-tf-modules.git", r.stderr)
        self.assertIn(f"{self.P}_TRACKER_REMOTE", r.stderr)

    # -- cross-project references

    def test_cross_project_refs_pass_validation(self):
        refs = ["fukuii:B-596", "fairwins:B-001", "tf-modules#21", "H4", "#1654-B", "10e"]
        self.assertEqual(backlog.check_item(item(1, refs=refs)), [])
        self.assertEqual(backlog.validate(doc(item(1, refs=refs))), [])
        d = doc(item(1, refs=refs, notes="blocked by fukuii:B-596 and fairwins:B-001"))
        self.assertEqual(backlog.parse(backlog.dump(d)), d)

    def test_a_malformed_cross_project_ref_is_caught(self):
        for bad in ("fukuii:B-5", "fairwins:B-", "fukuii:B-1x"):
            errs = backlog.check_item(item(1, refs=[bad]))
            self.assertEqual(len(errs), 1, (bad, errs))
            self.assertIn(bad, errs[0])

    def test_cross_project_refs_and_notes_through_the_cli(self):
        a = self.clone("a")
        r = self.cli(a, "add", "--title", "wire it", "--priority", "P2", "--area", "ops", "--ref", "fukuii:B-596",
                     "--ref", "fairwins:B-001", "--note", "see fairwins:B-001", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        it = self.remote_item("B-005")
        self.assertEqual(it["refs"], ["fukuii:B-596", "fairwins:B-001"])
        r = self.cli(a, "note", "B-001", "--text", "same root cause as fukuii:B-596", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("fukuii:B-596", self.remote_item("B-001")["notes"])
        r = self.cli(a, "check")
        self.assertEqual(r.returncode, 0, r.stderr)
        r = self.cli(a, "add", "--title", "malformed", "--priority", "P2", "--area", "ops", "--ref", "fukuii:B-5", by="fc")
        self.assertEqual(r.returncode, 1)  # a known project with a malformed id: the backlog stays valid
        self.assertIn("an item id looks like B-001", r.stderr)
        # an unknown prefix is a warning, so an older copy of the tool never blocks writes after a project is added
        r = self.cli(a, "add", "--title", "newer", "--priority", "P2", "--area", "ops", "--ref", "xyz:B-123", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        r = self.cli(a, "check")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("WARN B-006: ref 'xyz:B-123': unknown project 'xyz'", r.stderr)

    # -- B- numbering and the branches are per project

    def test_ids_are_numbered_per_project_and_branches_stay_apart(self):
        other = next(n for n in backlog.PROJECTS if n != self.PROJECT)
        self.git("-C", str(self.seed), "checkout", "-q", "--orphan", f"tracker-{other}")
        d = doc(item(10), item(11, status="done", closed="2026-11-07"))
        with open(self.seed / "backlog.yaml", "w", encoding="utf-8", newline="\n") as f:
            f.write(backlog.dump(d))
        self.git("-C", str(self.seed), "add", "backlog.yaml")
        self.git("-C", str(self.seed), "commit", "-q", "-m", "seed other")
        self.git("-C", str(self.seed), "push", "-q", "origin", f"tracker-{other}")
        tip = self.git("--git-dir", str(self.origin), "rev-parse", f"tracker-{other}")
        a = self.clone("a")
        r = self.cli(a, "add", "--title", "mine", "--priority", "P2", "--area", "ops", by="fc")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), "B-005")  # this project continues its own numbering, not the other's
        self.assertEqual(self.git("--git-dir", str(self.origin), "rev-parse", f"tracker-{other}"), tip)
        r = self.raw(a, "add", "--title", "theirs", "--priority", "P2", "--area", "ops", "--by", "fc",
                     "--project", other, env={f"{other.upper()}_TRACKER_BRANCH": f"tracker-{other}",
                                              f"{other.upper()}_TRACKER_REMOTE": "origin"})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), "B-012")  # past its archived-or-closed ids too: never reused

    # -- render has no docs-site path

    def test_render_without_out_prints_the_page(self):
        a = self.clone("a")
        r = self.cli(a, "render", "--now", T0)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertTrue(r.stdout.startswith("<!-- Generated by backlog.py render"), r.stdout[:80])
        self.assertIn("# Tracker", r.stdout)
        self.assertIn("## This sprint (2026-W45)", r.stdout)
        self.assertIn(backlog.PROJECTS[self.PROJECT]["protocol"], r.stdout)
        self.assertIn(f"https://github.com/chippr-robotics/chippr-tf-modules/edit/tracker/backlog.yaml", r.stdout)
        self.assertIn(f"export {self.P}_NODE=", r.stdout)
        self.assertNotIn("docs.fukuii.com", r.stdout)
        self.assertFalse((a / "index.md").exists())

    def test_render_file_with_a_repo_url_override(self):
        f = self.tmp / "b.yaml"
        f.write_text(backlog.dump(doc(item(1, status="review", links={"prs": [7]},
                                           claim=claim("fc", "2026-11-08T09:00:00Z")))), encoding="utf-8")
        r = self.raw(None, "render", "--file", str(f), "--project", self.PROJECT, "--now", T0,
                     "--repo-url", "https://example.invalid/x/")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("https://example.invalid/x/pull/7", r.stdout)


class HardeningTests(GitCase):
    """Review follow-ups: the write guards, an ambiguous push, and argument hygiene."""

    def raw(self, clone, *args, env=None, drop=(), now=T0):
        e = {k: v for k, v in self.env.items() if k not in drop}
        e.update(env or {})
        e[f"{self.P}_BACKLOG_NOW"] = now
        return subprocess.run([sys.executable, "-I", str(BACKLOG), *args, "--repo", str(clone)],
                              capture_output=True, text=True, env=e)

    def add_args(self, title="x"):
        return ("add", "--title", title, "--priority", "P2", "--area", "ops", "--by", "fc")

    def test_a_write_refuses_when_the_env_project_disagrees_with_the_remotes(self):
        a = self.clone("a")
        other = next(n for n in backlog.PROJECTS if n != self.PROJECT)
        self.git("-C", str(a), "remote", "add", "up", f"https://github.com/{backlog.PROJECTS[other]['repo']}.git")
        tip = self.git("--git-dir", str(self.origin), "rev-parse", "tracker")
        r = self.raw(a, "claim", "B-001", "--agent", "x", "--by", "fc")  # BACKLOG_PROJECT says self.PROJECT
        self.assertEqual(r.returncode, 1)
        self.assertIn(repr(self.PROJECT), r.stderr)
        self.assertIn(repr(other), r.stderr)
        self.assertEqual(self.git("--git-dir", str(self.origin), "rev-parse", "tracker"), tip)
        self.assertEqual(self.raw(a, "list").returncode, 0)  # reads are fine
        r = self.raw(a, "claim", "B-001", "--agent", "x", "--by", "fc", "--project", self.PROJECT)  # explicit: allowed
        self.assertEqual(r.returncode, 0, r.stderr)
        self.git("-C", str(a), "remote", "set-url", "up", f"https://github.com/{backlog.PROJECTS[self.PROJECT]['repo']}.git")
        self.assertEqual(self.raw(a, "heartbeat", "B-001", "--by", "fc").returncode, 0)  # remotes agree

    def test_the_generic_tracker_remote_and_branch_variables_are_gone(self):
        a = self.clone("a")
        env = {"BACKLOG_TRACKER_REMOTE": "origin", "BACKLOG_TRACKER_BRANCH": "tracker"}
        r = self.raw(a, "list", env=env, drop=(f"{self.P}_TRACKER_REMOTE", f"{self.P}_TRACKER_BRANCH"))
        self.assertEqual(r.returncode, 1)
        self.assertIn("git remote add tracker", r.stderr)

    def test_a_push_that_landed_but_reported_a_failure_is_not_repeated(self):
        a = self.clone("a")
        real_push = backlog.Tracker.push
        calls = []

        def lost_answer(tracker, commit, base):
            calls.append(commit)
            real_push(tracker, commit, base)  # it lands ...
            raise backlog.BacklogError("git push failed:\nfatal: the remote end hung up unexpectedly (timeout)")

        err = io.StringIO()
        env = dict(self.env, **{f"{self.P}_BACKLOG_NOW": T0})
        with mock.patch.dict(os.environ, env, clear=True), mock.patch.object(backlog.Tracker, "push", lost_answer), \
                contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            rc = backlog.main([*self.add_args("once"), "--repo", str(a)])
        self.assertEqual(rc, 0, err.getvalue())
        self.assertEqual(len(calls), 1)
        titles = [i["title"] for i in self.remote()["items"]]
        self.assertEqual(titles.count("once"), 1)
        self.assertEqual(len(titles), 5)

    def test_a_push_that_failed_for_real_is_still_an_error(self):
        a = self.clone("a")

        def dead(tracker, commit, base):
            raise backlog.BacklogError("git push failed:\nfatal: unable to access (timeout)")

        err = io.StringIO()
        env = dict(self.env, **{f"{self.P}_BACKLOG_NOW": T0})
        with mock.patch.dict(os.environ, env, clear=True), mock.patch.object(backlog.Tracker, "push", dead), \
                contextlib.redirect_stderr(err):
            rc = backlog.main([*self.add_args("never"), "--repo", str(a)])
        self.assertEqual(rc, 1)
        self.assertIn("timeout", err.getvalue())
        self.assertEqual(len(self.remote()["items"]), 4)

    def test_a_default_remote_that_is_not_the_tracker_repo_refuses_writes_and_warns_on_reads(self):
        a = self.clone("a")
        self.route_tracker(a, "https://github.com/someone/else.git")
        env = {"BACKLOG_PROJECT": self.PROJECT}
        drop = (f"{self.P}_TRACKER_REMOTE",)
        tip = self.git("--git-dir", str(self.origin), "rev-parse", "tracker")
        r = self.raw(a, *self.add_args(), env=env, drop=drop + (f"{self.P}_TRACKER_BRANCH",))
        self.assertEqual(r.returncode, 1)
        self.assertIn("refusing to write", r.stderr)
        self.assertIn("chippr-robotics/chippr-tf-modules", r.stderr)
        self.assertEqual(self.git("--git-dir", str(self.origin), "rev-parse", "tracker"), tip)
        r = self.raw(a, "list", env=dict(env, **{f"{self.P}_TRACKER_BRANCH": "tracker"}), drop=drop)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("warning:", r.stderr)
        # naming the remote means the caller knows: --remote or the per-project variable
        r = self.raw(a, *self.add_args(), "--remote", "tracker", env=dict(env, **{f"{self.P}_TRACKER_BRANCH": "tracker"}), drop=drop)
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_the_tracker_repo_url_forms_are_accepted(self):
        for url in ("https://github.com/chippr-robotics/chippr-tf-modules.git",
                    "https://github.com/chippr-robotics/chippr-tf-modules",
                    "git@github.com:chippr-robotics/chippr-tf-modules.git",
                    "ssh://git@github.com/chippr-robotics/chippr-tf-modules.git"):
            self.assertTrue(backlog.REMOTE_URL_RE.search(url), url)
        for url in ("https://github.com/chippr-robotics/chippr-tf-modules-x.git",
                    "https://github.com/chippr-robotics/fukuii.git", "/tmp/origin.git"):
            self.assertFalse(backlog.REMOTE_URL_RE.search(url), url)

    def test_a_spec_link_with_a_backtick_is_rejected(self):
        self.assertEqual(backlog.check_item(item(1, links={"spec": "specs/022-x"})), [])
        errs = backlog.check_item(item(1, links={"spec": "specs/`x`"}))
        self.assertTrue(any("links.spec must not contain backticks" in e for e in errs), errs)

    def test_remote_and_branch_values_may_not_start_with_a_dash(self):
        a = self.clone("a")
        r = self.raw(a, "list", "--remote=--upload-pack=x")
        self.assertEqual(r.returncode, 1)
        self.assertIn("must not start with '-'", r.stderr)
        r = self.raw(a, "list", "--tracker-branch=-x")
        self.assertEqual(r.returncode, 1)
        self.assertIn("must not start with '-'", r.stderr)
        r = self.raw(a, "list", env={f"{self.P}_TRACKER_BRANCH": "-x"})
        self.assertEqual(r.returncode, 1)
        r = self.raw(a, "list", env={f"{self.P}_TRACKER_REMOTE": "-x"})
        self.assertEqual(r.returncode, 1)

    def test_only_a_lock_word_makes_the_fetch_retry(self):
        for yes in ("fatal: cannot lock ref 'refs/remotes/x'", "Unable to create '/r/.git/refs/x.lock': File exists",
                    "error: failed to lock"):
            self.assertTrue(backlog.LOCK_RE.search(yes), yes)
        for no in ("remote: blocked by policy", "fatal: unable to access: Could not resolve host",
                   "the unlocked repo", "clock skew"):
            self.assertFalse(backlog.LOCK_RE.search(no), no)


class LibraryTests(unittest.TestCase):
    """The module used as a library, with no project chosen."""

    def test_dump_without_a_project_uses_the_generic_header(self):
        backlog.select_project(None)
        text = backlog.dump(doc(item(1)))
        self.assertTrue(text.startswith(backlog.GENERIC["header"]))
        self.assertEqual(backlog.parse(text), doc(item(1)))

    def test_env_names(self):
        try:
            backlog.select_project("fairwins")
            self.assertEqual(backlog.env_var("NODE"), "FAIRWINS_NODE")
            with mock.patch.dict(os.environ, {"BACKLOG_NODE": "g"}, clear=True):
                self.assertEqual(backlog.env_get("NODE"), "g")
                os.environ["FAIRWINS_NODE"] = "p"
                self.assertEqual(backlog.env_get("NODE"), "p")
                os.environ["FAIRWINS_NODE"] = ""
                self.assertEqual(backlog.env_get("NODE"), "g")  # empty is unset
            backlog.select_project(None)
            self.assertEqual(backlog.env_var("NODE"), "BACKLOG_NODE")
        finally:
            backlog.select_project(None)


# ----------------------------------------------------------------------------------------- one run per project


def _parametrize() -> None:
    """Turn each mixin above into one TestCase per project: ClaimTests_fukuii, ClaimTests_fairwins, ..."""
    mixins = [c for c in list(globals().values())
              if isinstance(c, type) and c.__module__ == __name__ and (issubclass(c, GitCase) or c is CheckTests)
              and c is not GitCase]
    for cls in mixins:
        for proj in backlog.PROJECTS:
            name = f"{cls.__name__}_{proj}"
            globals()[name] = type(name, (cls, unittest.TestCase), {"PROJECT": proj, "__module__": __name__})
        del globals()[cls.__name__]  # the bare mixin is not a test


_parametrize()

if __name__ == "__main__":
    unittest.main()
