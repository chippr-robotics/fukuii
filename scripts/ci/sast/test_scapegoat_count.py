#!/usr/bin/env python3
"""Tests for scapegoat_count.py (spec 037 S4). Run: python3 -I scripts/ci/sast/test_scapegoat_count.py"""

from __future__ import annotations

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import scapegoat_count as sc  # noqa: E402

REPORT = """<?xml version="1.0" encoding="UTF-8"?>
<scapegoat count="4" warns="2" errors="1" infos="1">
  <warning line="1" text="Null use" snippet="" level="Error" file="A.scala" inspection="NullUse"/>
  <warning line="2" text="Var could be val" snippet="" level="Warning" file="A.scala" inspection="VarCouldBeVal"/>
  <warning line="3" text="Var could be val" snippet="" level="Warning" file="B.scala" inspection="VarCouldBeVal"/>
  <warning line="4" text="Redundant final" snippet="" level="Info" file="B.scala" inspection="RedundantFinal"/>
</scapegoat>
"""


class ScapegoatCountTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = tempfile.TemporaryDirectory()
        self.root = self.dir.name
        for module in ("bytes", "root"):
            d = os.path.join(self.root, module, "target", "scala-3.9.0", "scapegoat-report")
            os.makedirs(d)
            with open(os.path.join(d, "scapegoat.xml"), "w") as f:
                f.write(REPORT)

    def tearDown(self) -> None:
        self.dir.cleanup()

    def budget(self, text: str) -> str:
        path = os.path.join(self.root, "budget.txt")
        with open(path, "w") as f:
            f.write(text)
        return path

    def test_counts_every_module(self) -> None:
        reports = sc.find_reports([self.root])
        self.assertEqual(len(reports), 2)
        total = sum((sc.count_report(r) for r in reports), sc.Counter())
        self.assertEqual((total["error"], total["warning"], total["info"]), (2, 4, 2))

    def test_at_budget_passes(self) -> None:
        b = self.budget("# seeded\nerror 2\nwarning 4\ninfo 2\n")
        self.assertEqual(sc.main(["--budget", b, self.root]), 0)

    def test_above_budget_fails(self) -> None:
        b = self.budget("error 1\nwarning 4\ninfo 2\n")
        self.assertEqual(sc.main(["--budget", b, self.root]), 1)

    def test_missing_level_has_budget_zero(self) -> None:
        b = self.budget("error 2\nwarning 4\n")
        self.assertEqual(sc.main(["--budget", b, self.root]), 1)

    def test_below_budget_passes(self) -> None:
        b = self.budget("error 5\nwarning 9\ninfo 9\n")
        self.assertEqual(sc.main(["--budget", b, self.root]), 0)

    def test_no_reports_is_an_error(self) -> None:
        empty = tempfile.mkdtemp(dir=self.root)
        b = self.budget("error 0\n")
        self.assertEqual(sc.main(["--budget", b, empty]), 2)

    def test_malformed_budget_line_is_rejected(self) -> None:
        b = self.budget("errors lots\n")
        with self.assertRaises(ValueError):
            sc.read_budget(b)

    def test_unknown_level_is_rejected(self) -> None:
        d = os.path.join(self.root, "odd")
        os.makedirs(d)
        with open(os.path.join(d, "scapegoat.xml"), "w") as f:
            f.write('<scapegoat><warning level="Fatal" line="1"/></scapegoat>')
        with self.assertRaises(ValueError):
            sc.count_report(os.path.join(d, "scapegoat.xml"))


if __name__ == "__main__":
    unittest.main()
