#!/usr/bin/env python3
"""Self-test for scripts/ci/nightly_verdict.py (B-946): offline, standard library only.

    python3 -I scripts/ci/test_nightly_verdict.py
"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from nightly_verdict import judge, markdown, validate  # noqa: E402

REGISTRY = {
    "suites": [
        {"id": "tier3", "name": "Tier 3", "kind": "job", "job": "comprehensive", "gating": True},
        {"id": "distro", "name": "Distro", "kind": "job", "job": "distro", "gating": True},
        {"id": "eest", "name": "EEST", "kind": "lookup", "workflow": "eest.yml", "event": "push"},
    ],
    "excluded": [{"suite": "Tier 2", "reason": "subset of Tier 3"}],
}
failures = 0


def expect(name: str, cond: bool) -> None:
    global failures
    failures += not cond
    print(f"{'ok  ' if cond else 'FAIL'} {name}")


rows = {r.id: r for r in judge(REGISTRY, {"comprehensive": {"result": "failure"}, "distro": {"result": "success"}},
                              "abc", "o/r", offline=True, previous=None)}
expect("a red job is red, one night", rows["tier3"].red and rows["tier3"].red_nights == 1)
expect("a green job is green", not rows["distro"].red and rows["distro"].red_nights == 0)
expect("an offline lookup is neither red nor green", rows["eest"].result == "not looked up" and not rows["eest"].red)

prev = {"suites": [{"id": "tier3", "red_nights": 1}, {"id": "distro", "red_nights": 3}]}
rows2 = {r.id: r for r in judge(REGISTRY, {"comprehensive": {"result": "failure"}, "distro": {"result": "success"}},
                               "abc", "o/r", offline=True, previous=prev)}
expect("red again: two nights", rows2["tier3"].red_nights == 2)
expect("green resets the count", rows2["distro"].red_nights == 0)
missing = {r.id: r for r in judge(REGISTRY, {}, "abc", "o/r", offline=True, previous=None)}
expect("a job absent from needs reads missing, not green", missing["tier3"].result == "missing")

from nightly_verdict import Row  # noqa: E402

expect("a superseded (cancelled) lookup is not red", not Row("c", "C", "lookup", False, "cancelled").red)
expect("a cancelled nightly job is red", Row("t", "T", "job", True, "cancelled").red)

md = markdown(list(rows2.values()), REGISTRY, "abcdef1234")
expect("the table names every suite", all(n in md for n in ("Tier 3", "Distro", "EEST")))
expect("the exclusions are listed with their reason", "subset of Tier 3" in md)
expect("a two-night streak is called out", "Red two nights or more" in md and "red 2 nights" in md)
expect("one night red is not called out", "Red two nights" not in markdown(list(rows.values()), REGISTRY, "a"))

expect("the registry shape validates", validate(REGISTRY) == [])
bad = {"suites": [{"id": "x", "name": "X", "kind": "lookup"}, {"id": "x", "name": "Y", "kind": "nope"}],
       "excluded": [{"suite": "Z"}]}
problems = validate(bad)
expect("a lookup without a workflow, a duplicate id, an unknown kind and a reasonless exclusion are all reported",
       len(problems) == 4)

real = Path(__file__).resolve().parents[2] / ".github" / "nightly-suites.yml"
try:
    import yaml

    expect("the repository's registry validates", validate(yaml.safe_load(real.read_text(encoding="utf-8"))) == [])
except ImportError:
    print("skip the repository's registry: PyYAML is not installed")

print(f"{'FAIL' if failures else 'OK'}: {failures} failure(s)")
sys.exit(1 if failures else 0)
