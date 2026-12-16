#!/usr/bin/env python3
"""CBOM drift check (spec 037 S10, B-961): the registry must name every cryptographic API the main sources reach, and
nothing they no longer reach.

    python3 -I scripts/ci/cbom/check_drift.py [--repo .]

Exit 0: every token crypto_scan.py finds is in some entry's `detect`, and every `detect` token is found.
Exit 1: drift; each unnamed use is printed with its first sites, each stale token with its entry.
Exit 2: the registry itself is malformed (schema, ids, sites).
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import crypto_scan  # noqa: E402
import registry  # noqa: E402


def drift(uses: dict[str, crypto_scan.Use], assets: list[dict]) -> tuple[dict[str, crypto_scan.Use], list[tuple[str, str]]]:
    named: dict[str, list[str]] = {}
    for a in assets:
        for t in a["detect"]:
            named.setdefault(t, []).append(a["id"])
    unnamed = {t: u for t, u in uses.items() if t not in named}
    stale = sorted((t, i) for t, ids in named.items() if t not in uses for i in ids)
    return unnamed, stale


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--repo", default=".")
    ap.add_argument("--registry", default=registry.REGISTRY)
    a = ap.parse_args(argv)
    repo = Path(a.repo)

    try:
        assets = registry.load(repo, a.registry)
    except registry.RegistryError as e:
        print(f"::error title=CBOM registry::{a.registry} is malformed")
        print(e)
        return 2

    uses = crypto_scan.scan(repo)
    unnamed, stale = drift(uses, assets)

    for token, use in sorted(unnamed.items()):
        where = ", ".join(f"{o.path}:{o.line}" for o in use.occurrences[:3])
        more = f" and {len(use.occurrences) - 3} more" if len(use.occurrences) > 3 else ""
        print(f"::error title=CBOM drift::{token} is used ({where}{more}) but no entry of {a.registry} names it")
    for token, asset_id in stale:
        print(f"::error title=CBOM drift::{asset_id} names {token}, which the main sources no longer use")

    if unnamed or stale:
        print(
            f"CBOM drift: {len(unnamed)} unnamed use(s), {len(stale)} stale token(s). Add each new use to the entry "
            f"for its algorithm or protocol (or a new entry, reviewed as {a.registry} says), and drop stale tokens."
        )
        return 1
    print(f"CBOM: {len(uses)} cryptographic API use(s), all named by the {len(assets)} entries of {a.registry}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
