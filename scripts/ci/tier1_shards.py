#!/usr/bin/env python3
"""B-937: print CI's Tier 1 shard matrix, the shard ids in project/tier1-shards.txt, as a JSON array.

ci.yml's `changes` job runs this and the `tier1` job's matrix is its output, so a shard added to the file runs in CI
without a workflow edit. build.sbt checks the members when the build loads (project/Tier1Shards.scala); this checks
only the shape, so a malformed file fails here, before any runner is spent on it.

Usage: tier1_shards.py [path]   (default: project/tier1-shards.txt under the repository root)
Exit:  0 printed; 1 the file is malformed or defines no shard.
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

SHARD = re.compile(r"^([a-z][a-z0-9]*)\s*:\s*(\S.*)$")


def shard_ids(text: str) -> list[str]:
    ids: list[str] = []
    for n, raw in enumerate(text.splitlines(), 1):
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        m = SHARD.match(line)
        if not m:
            raise ValueError(f"line {n}: expected `<shard>: <member> ...`, got `{raw}`")
        if m.group(1) in ids:
            raise ValueError(f"line {n}: shard `{m.group(1)}` is defined twice")
        ids.append(m.group(1))
    if not ids:
        raise ValueError("no shard defined")
    return ids


def main(argv: list[str]) -> int:
    path = Path(argv[1]) if len(argv) > 1 else Path(__file__).resolve().parents[2] / "project" / "tier1-shards.txt"
    try:
        print(json.dumps(shard_ids(path.read_text(encoding="utf-8"))))
    except (OSError, ValueError) as e:
        print(f"ERROR: B-937: {path}: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
