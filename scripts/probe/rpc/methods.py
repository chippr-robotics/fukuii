#!/usr/bin/env python3
"""fukuii's JSON-RPC method inventory (spec 037 S6): `fukuii-methods.json`, read from `JsonRpcController.scala`.

The fuzzer covers what the pinned OpenRPC document describes, and every other method fukuii serves through this list.
`test_rpc.py` fails when the list and the controller disagree; `python3 -I methods.py --write` regenerates it.
`DENY` holds the methods the fuzzer never calls, because they would end the run rather than test the parser.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
CONTROLLER = REPO / "src/main/scala/com/chipprbots/ethereum/jsonrpc/JsonRpcController.scala"
INVENTORY = Path(__file__).resolve().parent / "fukuii-methods.json"
CASE = re.compile(r'JsonRpcRequest\(_, "([a-z0-9]+_[A-Za-z0-9]+)"')

DENY_NAMESPACES = frozenset({"engine", "test", "testing"})  # engine: engine_fuzz.py; test*: rewinds the chain
DENY = {
    "admin_exportChain": "writes a file the caller names",
    "admin_importChain": "reads a file the caller names and imports it",
    "admin_changeLogLevel": "can silence the log the oracle reads",
    "admin_blockIP": "can block the probe's own address",
    "admin_addNodesToAllowlist": "turns on the allowlist",
    "admin_stratumDrain": "stops the pool for the rest of the run",
    "miner_stop": "stops ETC block production, which the head check needs",
}


def from_controller(src: str) -> dict[str, list[str]]:
    by: dict[str, set[str]] = {}
    for name in CASE.findall(src):
        by.setdefault(name.split("_", 1)[0], set()).add(name)
    return {ns: sorted(v) for ns, v in sorted(by.items())}


def load() -> dict[str, list[str]]:
    return json.loads(INVENTORY.read_text())


def callable_names(namespaces: set[str]) -> list[str]:
    return sorted(m for ns, ms in load().items() if ns in namespaces and ns not in DENY_NAMESPACES
                  for m in ms if m not in DENY)


if __name__ == "__main__":
    current = from_controller(CONTROLLER.read_text())
    if sys.argv[1:] == ["--write"]:
        INVENTORY.write_text(json.dumps(current, indent=2) + "\n")
    else:
        print(json.dumps(current, indent=2))
