#!/usr/bin/env python3
"""Check the accepted advisories of the dependency review (B-947, spec 037 FR-004).

Every entry of `allow-ghsas` in the dependency-review config must carry, on its own line, a reason and an expiry:

    - GHSA-xxxx-xxxx-xxxx  # <reason>; expires YYYY-MM-DD

An entry without them, or whose date has passed, fails: an accepted advisory is accepted for a time, never for good.
Reads the file as text, so that the comments are seen; needs nothing beyond the standard library.

Usage: check_advisory_exceptions.py <config.yml> [--today YYYY-MM-DD]
"""

from __future__ import annotations

import datetime
import re
import sys

ENTRY = re.compile(r"^\s*-\s*(GHSA(?:-[0-9a-z]{4}){3})\s*(?:#\s*(?P<comment>.*))?$")
EXPIRY = re.compile(r"expires\s+(\d{4}-\d{2}-\d{2})\s*$")


def check(text: str, today: datetime.date) -> list[str]:
    problems: list[str] = []
    in_list = False
    for number, line in enumerate(text.splitlines(), start=1):
        stripped = line.strip()
        if stripped.startswith("allow-ghsas:"):
            inline = stripped[len("allow-ghsas:"):].split("#", 1)[0].strip()
            if inline not in ("", "[]"):
                # a flow list (`[GHSA-…]`) or a scalar has no line per entry for its reason and expiry (B-991)
                problems.append(f"line {number}: allow-ghsas must be a block list, one `- GHSA-…  # <reason>; "
                                f"expires YYYY-MM-DD` per line, not `{inline}`")
            in_list = True
            continue
        if not in_list or not stripped or stripped.startswith("#"):
            continue
        if not line.startswith((" ", "-")):
            in_list = False  # the next key
            continue
        entry = ENTRY.match(line)
        if entry is None:
            problems.append(f"line {number}: not an advisory entry: {stripped}")
            continue
        ghsa, comment = entry.group(1), (entry.group("comment") or "").strip()
        expiry = EXPIRY.search(comment)
        reason = EXPIRY.sub("", comment).rstrip(" ;")
        if not reason:
            problems.append(f"line {number}: {ghsa} has no reason")
        if expiry is None:
            problems.append(f"line {number}: {ghsa} has no expiry (`; expires YYYY-MM-DD`)")
            continue
        try:
            date = datetime.date.fromisoformat(expiry.group(1))
        except ValueError:
            problems.append(f"line {number}: {ghsa} has an invalid date {expiry.group(1)}")
            continue
        if date < today:
            problems.append(f"line {number}: {ghsa} expired on {date}: fix the dependency or renew with a reason")
    return problems


def main(argv: list[str]) -> int:
    if len(argv) not in (2, 4) or (len(argv) == 4 and argv[2] != "--today"):
        print(__doc__, file=sys.stderr)
        return 2
    today = datetime.date.fromisoformat(argv[3]) if len(argv) == 4 else datetime.datetime.now(datetime.UTC).date()
    with open(argv[1], encoding="utf-8") as handle:
        problems = check(handle.read(), today)
    for problem in problems:
        print(f"::error file={argv[1]}::{problem}")
    print(f"accepted advisories: {'FAIL' if problems else 'OK'} ({len(problems)} problem(s))")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
