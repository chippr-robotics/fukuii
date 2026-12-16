#!/usr/bin/env python3
"""The pinned execution-apis OpenRPC document (spec 037 S6, research R9).

`load()` returns the document from a path, or from the cache after fetching it once by URL and checking its SHA-256.
A document whose hash differs is refused: the fuzzer's schema oracle is only as good as the schema it was pinned to.
`Methods` gives each method's parameters and result schema, with `$ref`s resolved against the document's
`components.schemas`. The document has no reference cycles, so resolution terminates; `MAX_DEPTH` guards a future one.
"""

from __future__ import annotations

import hashlib
import json
import os
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

RELEASE = "v1.0.0-beta.7"
URL = f"https://github.com/ethereum/execution-apis/releases/download/{RELEASE}/refs-openrpc.json"
SHA256 = "c3c96849df843d22a07c90844a52c70543e6d20c8f97041e08a6b611972cd676"
MAX_DEPTH = 64


@dataclass(frozen=True)
class Param:
    name: str
    required: bool
    schema: dict[str, Any]


@dataclass(frozen=True)
class Method:
    name: str
    params: tuple[Param, ...]
    result: dict[str, Any] | None
    examples: tuple[tuple[Any, ...], ...] = field(default=())

    @property
    def namespace(self) -> str:
        return self.name.split("_", 1)[0]


def cache_dir() -> Path:
    base = os.environ.get("PROBE_CACHE") or os.path.join(os.path.expanduser("~"), ".cache", "fukuii-probe")
    return Path(base)


def fetch(dest: Path | None = None, url: str = URL, sha256: str = SHA256) -> Path:
    """The cached document, downloaded first if it is not there. Raises on a hash mismatch, cached or fresh."""
    dest = dest or cache_dir() / f"refs-openrpc-{sha256[:16]}.json"
    if not dest.exists():
        dest.parent.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(url, timeout=60) as r:  # noqa: S310 - a pinned https URL, checked by hash below
            data = r.read()
        check(data, sha256)
        tmp = dest.with_suffix(".tmp")
        tmp.write_bytes(data)
        tmp.replace(dest)
    check(dest.read_bytes(), sha256)
    return dest


def check(data: bytes, sha256: str = SHA256) -> None:
    got = hashlib.sha256(data).hexdigest()
    if got != sha256:
        raise ValueError(f"OpenRPC document hash {got} is not the pinned {sha256} ({RELEASE})")


def load(path: Path | None = None, verify: bool = True) -> dict[str, Any]:
    """The document at `path` (checked against the pin unless `verify` is false, for test fixtures), else the cache."""
    if path is None:
        path = fetch()
    data = Path(path).read_bytes()
    if verify:
        check(data)
    return json.loads(data)


def resolve(node: Any, doc: dict[str, Any], depth: int = 0) -> Any:
    """`node` with every local `$ref` replaced by its target, recursively."""
    if depth > MAX_DEPTH:
        raise ValueError("schema nesting past MAX_DEPTH: a reference cycle?")
    if isinstance(node, dict):
        if "$ref" in node:
            target = lookup(doc, node["$ref"])
            merged = {k: v for k, v in node.items() if k != "$ref"}
            return resolve({**target, **merged}, doc, depth + 1)
        return {k: resolve(v, doc, depth + 1) for k, v in node.items()}
    if isinstance(node, list):
        return [resolve(v, doc, depth + 1) for v in node]
    return node


def lookup(doc: dict[str, Any], ref: str) -> dict[str, Any]:
    if not ref.startswith("#/"):
        raise ValueError(f"only local references are supported: {ref}")
    node: Any = doc
    for part in ref[2:].split("/"):
        node = node[part.replace("~1", "/").replace("~0", "~")]
    return node


def methods(doc: dict[str, Any]) -> dict[str, Method]:
    out: dict[str, Method] = {}
    for m in doc["methods"]:
        params = tuple(Param(p["name"], bool(p.get("required", False)), resolve(p.get("schema", {}), doc))
                       for p in m.get("params", []))
        result = resolve(m["result"]["schema"], doc) if m.get("result", {}).get("schema") is not None else None
        examples = tuple(tuple(p.get("value") for p in ex.get("params", [])) for ex in m.get("examples", []))
        out[m["name"]] = Method(m["name"], params, result, examples)
    return out


def result_validator(doc: dict[str, Any], method: Method, family: str = "eth"):
    """A jsonschema validator for the method's result, or None when it has no result schema."""
    if method.result is None:
        return None
    import jsonschema  # imported here so the generator runs without the probe venv

    schema = any_of(method.result)
    if method.namespace == "engine":
        schema = engine_nulls(method.name, schema)
    if family == "etc":
        schema = etc_overlay(schema)
    return jsonschema.Draft7Validator(schema)  # OpenRPC 1.2 schemas are draft-07


ENGINE_NULLABLE_FIELDS = frozenset({"latestValidHash", "validationError", "payloadId"})


def _nullable(schema: dict[str, Any]) -> dict[str, Any]:
    return {"anyOf": [schema, {"type": "null"}]}


def engine_nulls(name: str, schema: Any) -> Any:
    """The Engine API spec allows null where the pinned schema does not say so: `latestValidHash`, `validationError`
    and `payloadId` (DATA|null), an unknown block's entry in `getPayloadBodies*`, a missing blob in `getBlobs*`, and
    `getBlobsV2`'s whole answer when any blob is missing."""
    def walk(node: Any) -> Any:
        if isinstance(node, dict):
            out = {k: walk(v) for k, v in node.items()}
            props = out.get("properties")
            if isinstance(props, dict):
                out["properties"] = {k: _nullable(v) if k in ENGINE_NULLABLE_FIELDS else v for k, v in props.items()}
            return out
        if isinstance(node, list):
            return [walk(v) for v in node]
        return node

    out = walk(schema)
    if name.startswith(("engine_getPayloadBodies", "engine_getBlobs")) and isinstance(out, dict) and "items" in out:
        out = {**out, "items": _nullable(out["items"])}
    if name.startswith("engine_getBlobs"):
        out = _nullable(out)
    return out


def etc_overlay(node: Any) -> Any:
    """ETC activates forks by block number or by timestamp, so a fork object in `eth_config` carries `activationBlock`
    or `activationTime` (core-geth does the same), and has no `forkId` or `blobSchedule` (EthInfoService: ETH-family
    only). The pinned schema is ETH's: it forbids the first and requires the others."""
    if isinstance(node, dict):
        out = {k: etc_overlay(v) for k, v in node.items()}
        props = out.get("properties")
        if isinstance(props, dict) and "activationTime" in props and "activationBlock" not in props:
            out["properties"] = {**props, "activationBlock": {"type": ["integer", "string"]}}
            required = [r for r in out.get("required", []) if r not in ("activationTime", "forkId", "blobSchedule")]
            out["required"] = required
            out["anyOf"] = [{"required": ["activationTime"]}, {"required": ["activationBlock"]}]
        return out
    if isinstance(node, list):
        return [etc_overlay(v) for v in node]
    return node


def any_of(node: Any) -> Any:
    """`node` with `oneOf` read as `anyOf`. The pinned schemas use `oneOf` where branches overlap (an empty log list is
    valid under both of `eth_getLogs`' result branches), so an exact-one check fails answers that are correct."""
    if isinstance(node, dict):
        return {("anyOf" if k == "oneOf" else k): any_of(v) for k, v in node.items()}
    if isinstance(node, list):
        return [any_of(v) for v in node]
    return node


if __name__ == "__main__":
    import sys

    p = fetch()
    d = load(p)
    print(f"{p}: {len(d['methods'])} methods, {RELEASE}", file=sys.stderr)
