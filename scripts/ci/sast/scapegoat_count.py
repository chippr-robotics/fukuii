#!/usr/bin/env python3
"""Count scapegoat findings against a budget (spec 037 S4, B-952).

Reads every scapegoat.xml under the given roots (one per module after `sbt runScapegoat`), counts the warnings by level
(error, warning, info) and compares each count with the budget file:

    # comment
    error   12
    warning 340
    info    95

A count above its budget fails (exit 1): a change added findings. A count below its budget passes and prints the lower
budget to commit, so the ratchet only ever tightens. A level missing from the budget has a budget of 0. No scapegoat.xml
found is a failure (exit 2): the run did not produce reports, and zero findings would be a lie.

Usage: scapegoat_count.py --budget .github/scapegoat-budget.txt [--summary <file>] <root> [<root> ...]
Standard library only.
"""

from __future__ import annotations

import argparse
import os
import sys
import xml.etree.ElementTree as ET
from collections import Counter

LEVELS = ("error", "warning", "info")


def find_reports(roots: list[str]) -> list[str]:
    found: list[str] = []
    for root in roots:
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if d not in (".git", "node_modules")]
            if "scapegoat.xml" in filenames:
                found.append(os.path.join(dirpath, "scapegoat.xml"))
    return sorted(found)


def count_report(path: str) -> Counter[str]:
    counts: Counter[str] = Counter()
    for elem in ET.parse(path).getroot().iter("warning"):
        level = (elem.get("level") or "").lower()
        if level not in LEVELS:
            raise ValueError(f"{path}: unknown level {elem.get('level')!r}")
        counts[level] += 1
    return counts


def read_budget(path: str) -> dict[str, int]:
    budget = {level: 0 for level in LEVELS}
    with open(path, encoding="utf-8") as f:
        for number, line in enumerate(f, start=1):
            line = line.split("#", 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) != 2 or parts[0] not in LEVELS or not parts[1].isdigit():
                raise ValueError(f"{path}:{number}: expected '<error|warning|info> <count>', got {line!r}")
            budget[parts[0]] = int(parts[1])
    return budget


def compare(counts: Counter[str], budget: dict[str, int]) -> tuple[list[str], list[str]]:
    """Returns (over, under): the levels above their budget and those below it."""
    over = [lvl for lvl in LEVELS if counts[lvl] > budget[lvl]]
    under = [lvl for lvl in LEVELS if counts[lvl] < budget[lvl]]
    return over, under


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--budget", required=True)
    parser.add_argument("--summary", help="append a markdown table here (GITHUB_STEP_SUMMARY)")
    parser.add_argument("roots", nargs="+")
    args = parser.parse_args(argv)

    reports = find_reports(args.roots)
    if not reports:
        print("no scapegoat.xml under " + ", ".join(args.roots) + ": did runScapegoat run?", file=sys.stderr)
        return 2
    total: Counter[str] = Counter()
    for report in reports:
        c = count_report(report)
        total += c
        print(f"{report}: " + ", ".join(f"{lvl} {c[lvl]}" for lvl in LEVELS))
    budget = read_budget(args.budget)
    over, under = compare(total, budget)

    rows = [f"| {lvl} | {total[lvl]} | {budget[lvl]} |" for lvl in LEVELS]
    table = "\n".join(["| Level | Findings | Budget |", "|---|---|---|", *rows])
    print(table)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as f:
            f.write("### scapegoat\n\n" + table + "\n\n")

    if over:
        for lvl in over:
            print(f"scapegoat: {total[lvl]} {lvl} finding(s), budget {budget[lvl]}: a change added findings", file=sys.stderr)
        return 1
    if under:
        print("scapegoat: below budget; lower it in " + args.budget + ":")
        for lvl in LEVELS:
            print(f"{lvl:<7} {min(total[lvl], budget[lvl])}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
