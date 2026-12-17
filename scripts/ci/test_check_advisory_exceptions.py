#!/usr/bin/env python3
"""Self-test for scripts/ci/check_advisory_exceptions.py (B-947).

Each rule has a config it must reject, beside one it must accept: a check that rejects nothing and one that rejects
everything look the same from outside.

    python3 -I scripts/ci/test_check_advisory_exceptions.py

Offline, standard library only. Exit 0 = all cases behaved.
"""

from __future__ import annotations

import datetime
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_advisory_exceptions import check  # noqa: E402

TODAY = datetime.date(2026, 12, 16)
HEAD = "fail-on-severity: high\nallow-ghsas:\n"
TAIL = "show-openssf-scorecard: false\n"

CASES: list[tuple[str, str, int]] = [
    ("empty list", "fail-on-severity: high\nallow-ghsas: []\n", 0),
    ("valid entry", HEAD + "  - GHSA-abcd-efgh-ijkl  # codec not on our path; expires 2027-01-31\n" + TAIL, 0),
    ("expires today is still valid", HEAD + "  - GHSA-abcd-efgh-ijkl  # waits on #1; expires 2026-12-16\n", 0),
    ("comment lines inside the list", HEAD + "  # a note\n  - GHSA-abcd-efgh-ijkl  # r; expires 2027-01-01\n", 0),
    ("expired", HEAD + "  - GHSA-abcd-efgh-ijkl  # stale; expires 2026-12-15\n", 1),
    ("no comment at all", HEAD + "  - GHSA-abcd-efgh-ijkl\n", 2),
    ("expiry without a reason", HEAD + "  - GHSA-abcd-efgh-ijkl  # expires 2027-01-01\n", 1),
    ("reason without an expiry", HEAD + "  - GHSA-abcd-efgh-ijkl  # not reachable\n", 1),
    ("invalid date", HEAD + "  - GHSA-abcd-efgh-ijkl  # r; expires 2027-02-30\n", 1),
    ("not an advisory id", HEAD + "  - CVE-2026-1234  # r; expires 2027-01-01\n", 1),
    ("the next key ends the list", HEAD + "  - GHSA-abcd-efgh-ijkl  # r; expires 2027-01-01\n" + TAIL, 0),
    ("empty list with a comment", "allow-ghsas: []  # none accepted\n", 0),
    ("a flow list has no line for a reason (B-991)", "allow-ghsas: [GHSA-abcd-efgh-ijkl]\n" + TAIL, 1),
    ("a flow list with a trailing comment (B-991)",
     "allow-ghsas: [GHSA-abcd-efgh-ijkl]  # r; expires 2027-01-01\n", 1),
    ("a scalar (B-991)", "allow-ghsas: GHSA-abcd-efgh-ijkl\n", 1),
]


def main() -> int:
    failures = 0
    for name, text, expected in CASES:
        got = check(text, TODAY)
        ok = len(got) == expected
        failures += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {len(got)} problem(s), expected {expected} {got if not ok else ''}")
    real = Path(__file__).resolve().parents[2] / ".github" / "dependency-review-config.yml"
    if real.exists():
        got = check(real.read_text(encoding="utf-8"), TODAY)
        print(f"{'ok  ' if not got else 'FAIL'} the repository's config: {got}")
        failures += bool(got)
    print(f"{len(CASES) + 1 - failures} passed, {failures} failed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
