#!/usr/bin/env python3
"""Seeded request generation for the RPC fuzzer (spec 037 S6, research R9).

A `Case` is one request: valid-by-schema parameters for a method, then at most one mutation from the R9 catalogue,
applied to one parameter or to the JSON-RPC envelope. Everything is drawn from one `random.Random(seed)`, so a seed and
a method list give the same requests in the same order; `Digest` hashes the request bytes so two runs can show it.
Sizes are bounded (`HUGE_*`): the point is the node's handling of size, not the probe's memory.
"""

from __future__ import annotations

import hashlib
import json
import random
import re
import string
from dataclasses import dataclass
from typing import Any, Callable

HUGE_ARRAY = 100_000
HUGE_STRING = 2 * 1024 * 1024
DEEP_NESTING = 20_000
OVERSIZE_BODY = 9 * 1024 * 1024  # past pekko-http's default 8 MiB entity limit
BATCH_SIZES = (1, 2, 50, 1000, 10_000)
U256_MAX = (1 << 256) - 1
INT_BOUNDARIES = (0, 1, 0x7F, 0xFF, (1 << 31) - 1, 1 << 31, (1 << 32) - 1, 1 << 32, (1 << 63) - 1, 1 << 63,
                  (1 << 64) - 1, 1 << 64, U256_MAX, 1 << 256, (1 << 1024))
UNICODE = ("\u0000", "\ud800", "‮", "﻿", "\U0001F4A9", "é", "​", "\\u0000", "\x7f")
BLOCK_TAGS = ("latest", "earliest", "pending", "safe", "finalized")


@dataclass(frozen=True)
class Case:
    """One request. `name` is `<method>:<mutation>`; `body` is the exact bytes sent; `notification` means no reply is
    due; `batch` is the number of calls in a batch body, or 0."""

    name: str
    method: str
    mutation: str
    body: bytes
    notification: bool = False
    batch: int = 0
    valid: bool = False  # no mutation: a result must match the method's result schema


class Digest:
    """SHA-256 over every request body in order, length-prefixed so boundaries count."""

    def __init__(self) -> None:
        self._h = hashlib.sha256()
        self.count = 0

    def add(self, body: bytes) -> None:
        self._h.update(len(body).to_bytes(8, "big"))
        self._h.update(body)
        self.count += 1

    def hexdigest(self) -> str:
        return self._h.hexdigest()


# --- values from schemas -------------------------------------------------------------------------------------------

class _Pattern:
    """A sampler for the regular-expression subset the execution-apis schemas use: anchors, literals, character classes,
    groups with alternation, and the quantifiers ?, *, + and {n}, {n,m}."""

    def __init__(self, pattern: str) -> None:
        self.src = pattern
        self.pos = 0
        self.tree = self._alt()

    def _peek(self) -> str:
        return self.src[self.pos] if self.pos < len(self.src) else ""

    def _alt(self) -> list[list[tuple[Any, int, int]]]:
        branches = [self._seq()]
        while self._peek() == "|":
            self.pos += 1
            branches.append(self._seq())
        return branches

    def _seq(self) -> list[tuple[Any, int, int]]:
        items: list[tuple[Any, int, int]] = []
        while self._peek() not in ("", "|", ")"):
            c = self._peek()
            if c in "^$":
                self.pos += 1
                continue
            if c == "(":
                self.pos += 1
                atom: Any = ("group", self._alt())
                self.pos += 1  # ")"
            elif c == "[":
                end = self.src.index("]", self.pos)
                atom = ("class", self._chars(self.src[self.pos + 1:end]))
                self.pos = end + 1
            elif c == ".":
                self.pos += 1
                atom = ("class", string.ascii_letters + string.digits + " ")
            elif c == "\\":
                atom = ("lit", self.src[self.pos + 1])
                self.pos += 2
            else:
                atom = ("lit", c)
                self.pos += 1
            lo, hi = self._quant()
            items.append((atom, lo, hi))
        return items

    def _quant(self) -> tuple[int, int]:
        c = self._peek()
        if c == "?":
            self.pos += 1
            return 0, 1
        if c == "*":
            self.pos += 1
            return 0, 8
        if c == "+":
            self.pos += 1
            return 1, 8
        if c == "{":
            end = self.src.index("}", self.pos)
            spec = self.src[self.pos + 1:end]
            self.pos = end + 1
            if "," in spec:
                a, b = spec.split(",")
                return int(a), int(b) if b else int(a) + 8
            return int(spec), int(spec)
        return 1, 1

    @staticmethod
    def _chars(spec: str) -> str:
        out, i = [], 0
        while i < len(spec):
            if i + 2 < len(spec) and spec[i + 1] == "-":
                out.extend(chr(c) for c in range(ord(spec[i]), ord(spec[i + 2]) + 1))
                i += 3
            else:
                out.append(spec[i])
                i += 1
        return "".join(out)

    def sample(self, rng: random.Random) -> str:
        return self._branches(self.tree, rng)

    def _branches(self, branches: list[list[tuple[Any, int, int]]], rng: random.Random) -> str:
        return self._items(rng.choice(branches), rng)

    def _items(self, items: list[tuple[Any, int, int]], rng: random.Random) -> str:
        out = []
        for (kind, val), lo, hi in items:
            for _ in range(rng.randint(lo, hi)):
                out.append(rng.choice(val) if kind == "class" else val if kind == "lit" else self._branches(val, rng))
        return "".join(out)


_PATTERNS: dict[str, _Pattern] = {}


def from_pattern(pattern: str, rng: random.Random) -> str:
    p = _PATTERNS.get(pattern) or _PATTERNS.setdefault(pattern, _Pattern(pattern))
    return p.sample(rng)


def value(schema: dict[str, Any], rng: random.Random, corpus: dict[str, list[Any]] | None = None,
          depth: int = 0) -> Any:
    """A value valid against `schema` (resolved, no `$ref`), as far as the subset above allows."""
    if depth > 12:
        return None
    if "const" in schema:
        return schema["const"]
    if "enum" in schema:
        return rng.choice(schema["enum"])
    for key in ("oneOf", "anyOf"):
        if key in schema:
            return value(rng.choice(schema[key]), rng, corpus, depth + 1)
    if "allOf" in schema:
        merged: dict[str, Any] = {}
        for s in schema["allOf"]:
            merged = _merge(merged, s)
        return value({**{k: v for k, v in schema.items() if k != "allOf"}, **merged}, rng, corpus, depth + 1)
    t = schema.get("type")
    if isinstance(t, list):
        t = rng.choice([x for x in t if x != "null"] or t)
    if t == "string" or (t is None and "pattern" in schema):
        title = schema.get("title", "")
        if corpus and title in corpus and rng.random() < 0.5:
            return rng.choice(corpus[title])
        if "pattern" in schema:
            return from_pattern(schema["pattern"], rng)
        return "".join(rng.choice(string.ascii_letters) for _ in range(rng.randint(0, 16)))
    if t == "object" or "properties" in schema:
        props = schema.get("properties", {})
        required = set(schema.get("required", []))
        out = {}
        for k, s in props.items():
            if k in required or rng.random() < 0.5:
                out[k] = value(s, rng, corpus, depth + 1)
        return out
    if t == "array":
        items = schema.get("items", {})
        n = rng.randint(schema.get("minItems", 0), min(schema.get("maxItems", 3), 3))
        return [value(items, rng, corpus, depth + 1) for _ in range(n)]
    if t == "boolean":
        return rng.random() < 0.5
    if t in ("integer", "number"):
        return rng.randint(0, 1 << 16)
    if t == "null":
        return None
    return None


def _merge(a: dict[str, Any], b: dict[str, Any]) -> dict[str, Any]:
    out = dict(a)
    for k, v in b.items():
        if k == "properties":
            out[k] = {**out.get(k, {}), **v}
        elif k == "required":
            out[k] = sorted(set(out.get(k, [])) | set(v))
        else:
            out[k] = v
    return out


def valid_params(method, rng: random.Random, corpus: dict[str, list[Any]] | None = None) -> list[Any]:
    """Parameters for `method` (an openrpc.Method): an example's half the time where it has one, else generated."""
    if method.examples and rng.random() < 0.5:
        return list(rng.choice(method.examples))
    out: list[Any] = []
    for p in method.params:
        if not p.required and rng.random() < 0.5:
            break  # optional parameters are positional: stop at the first one left out
        out.append(value(p.schema, rng, corpus))
    return out


# --- mutations -----------------------------------------------------------------------------------------------------

def _hex(n: int) -> str:
    return hex(n) if n >= 0 else "-" + hex(-n)


def _quantity_slots(params: list[Any]) -> list[int]:
    return [i for i, p in enumerate(params) if isinstance(p, str) and re.fullmatch(r"0x[0-9a-fA-F]*", p)]


def _deep(depth: int) -> str:
    return "[" * depth + "]" * depth


ParamMutation = Callable[[list[Any], random.Random], list[Any] | None]


def _at(params: list[Any], rng: random.Random, f: Callable[[Any], Any], slots: list[int] | None = None):
    slots = list(range(len(params))) if slots is None else slots
    if not slots:
        return None
    i = rng.choice(slots)
    out = list(params)
    out[i] = f(out[i])
    return out


PARAM_MUTATIONS: dict[str, ParamMutation] = {
    "boundary_int": lambda p, r: _at(p, r, lambda _: _hex(r.choice(INT_BOUNDARIES + (-1,))), _quantity_slots(p)),
    "no_prefix": lambda p, r: _at(p, r, lambda v: v[2:], _quantity_slots(p)),
    "odd_hex": lambda p, r: _at(p, r, lambda v: v + "a" if len(v) % 2 == 0 else v + "ab", _quantity_slots(p)),
    "upper_hex": lambda p, r: _at(p, r, lambda v: "0X" + v[2:].upper(), _quantity_slots(p)),
    "leading_zeros": lambda p, r: _at(p, r, lambda v: "0x" + "0" * 70 + v[2:], _quantity_slots(p)),
    "number_not_hex": lambda p, r: _at(p, r, lambda v: int(v, 16) if len(v) > 2 else 0, _quantity_slots(p)),
    "bad_tag": lambda p, r: _at(p, r, lambda _: r.choice(("Latest", "pending2", "", "0x", "-1", "earliest\u0000"))),
    "wrong_type": lambda p, r: _at(p, r, lambda _: r.choice((1, 1.5, True, {}, [], -1, 1e308))),
    "null": lambda p, r: _at(p, r, lambda _: None),
    "empty_string": lambda p, r: _at(p, r, lambda _: ""),
    "huge_string": lambda p, r: _at(p, r, lambda _: "0x" + "ab" * (HUGE_STRING // 2)),
    "huge_array": lambda p, r: _at(p, r, lambda v: (v[:1] if isinstance(v, list) and v else ["0x0"]) * HUGE_ARRAY),
    "unicode": lambda p, r: _at(p, r, lambda v: (v if isinstance(v, str) else "") + r.choice(UNICODE)),
    "unknown_fields": lambda p, r: _at(p, r, lambda v: {**v, "__probe": "x" * 64, "0x": None},
                                       [i for i, v in enumerate(p) if isinstance(v, dict)]),
    "object_huge_fields": lambda p, r: _at(p, r, lambda v: {**v, **{f"k{i}": i for i in range(HUGE_ARRAY // 10)}},
                                           [i for i, v in enumerate(p) if isinstance(v, dict)]),
    "missing_required": lambda p, r: p[:-1] if p else None,
    "extra_params": lambda p, r: p + [r.choice(("0x1", None, {}, [], "latest"))] * r.randint(1, 3),
    "too_many_params": lambda p, r: p + ["0x0"] * 10_000,
}


def envelope(method: str, params: Any, rid: Any = 1, **extra: Any) -> dict[str, Any]:
    out: dict[str, Any] = {"jsonrpc": "2.0", "id": rid, "method": method}
    if params is not None:
        out["params"] = params
    out.update(extra)
    return out


def _dumps(obj: Any) -> bytes:
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8", "surrogatepass")


ENVELOPE_MUTATIONS = ("no_jsonrpc", "jsonrpc_1", "id_object", "id_float", "id_huge", "id_long_string", "id_null",
                      "method_number", "method_null", "method_unknown", "method_huge", "params_object",
                      "params_scalar", "unknown_member", "notification", "truncated", "not_json", "empty_body",
                      "deep_nesting", "oversize_body", "empty_batch", "batch", "batch_duplicate_ids",
                      "batch_nested", "trailing_garbage", "bom")


def envelope_case(name: str, method: str, params: list[Any], rng: random.Random) -> Case:
    base = envelope(method, params)
    tag = f"{method}:{name}"
    if name == "no_jsonrpc":
        return Case(tag, method, name, _dumps({k: v for k, v in base.items() if k != "jsonrpc"}))
    if name == "jsonrpc_1":
        return Case(tag, method, name, _dumps({**base, "jsonrpc": "1.0"}))
    if name == "id_object":
        return Case(tag, method, name, _dumps({**base, "id": {"a": [1, 2]}}))
    if name == "id_float":
        return Case(tag, method, name, _dumps({**base, "id": 1.5}))
    if name == "id_huge":
        return Case(tag, method, name, _dumps(base).replace(b'"id":1', b'"id":' + b"9" * 400, 1))
    if name == "id_long_string":
        return Case(tag, method, name, _dumps({**base, "id": "i" * 100_000}))
    if name == "id_null":
        return Case(tag, method, name, _dumps({**base, "id": None}))
    if name == "method_number":
        return Case(tag, method, name, _dumps({**base, "method": 7}))
    if name == "method_null":
        return Case(tag, method, name, _dumps({**base, "method": None}))
    if name == "method_unknown":
        return Case(tag, method, name, _dumps({**base, "method": method + "_probe"}))
    if name == "method_huge":
        return Case(tag, method, name, _dumps({**base, "method": "eth_" + "x" * HUGE_STRING}))
    if name == "params_object":
        return Case(tag, method, name, _dumps({**base, "params": {str(i): v for i, v in enumerate(params)}}))
    if name == "params_scalar":
        return Case(tag, method, name, _dumps({**base, "params": rng.choice((1, "0x1", True, None))}))
    if name == "unknown_member":
        return Case(tag, method, name, _dumps({**base, "probe": [1] * 100}))
    if name == "notification":
        return Case(tag, method, name, _dumps({k: v for k, v in base.items() if k != "id"}), notification=True)
    if name == "truncated":
        raw = _dumps(base)
        return Case(tag, method, name, raw[: rng.randint(1, max(1, len(raw) - 1))])
    if name == "not_json":
        return Case(tag, method, name, rng.choice((b"{", b"}", b"null", b"1", b'"x"', b"\xff\xfe", b"{'a':1}",
                                                 b"[1,]", b"NaN", b"\x00" * 16)))
    if name == "empty_body":
        return Case(tag, method, name, b"")
    if name == "deep_nesting":
        return Case(tag, method, name,
                    b'{"jsonrpc":"2.0","id":1,"method":"' + method.encode() + b'","params":' +
                    _deep(DEEP_NESTING).encode() + b"}")
    if name == "oversize_body":
        return Case(tag, method, name, _dumps({**base, "pad": "p" * OVERSIZE_BODY}))
    if name == "empty_batch":
        return Case(tag, method, name, b"[]", batch=0)
    if name == "batch":
        n = rng.choice(BATCH_SIZES)
        return Case(tag, method, name, _dumps([envelope(method, params, i) for i in range(n)]), batch=n)
    if name == "batch_duplicate_ids":
        n = rng.choice(BATCH_SIZES[1:3])
        return Case(tag, method, name, _dumps([envelope(method, params, 1) for _ in range(n)]), batch=n)
    if name == "batch_nested":
        return Case(tag, method, name, _dumps([[base], base]), batch=2)
    if name == "trailing_garbage":
        return Case(tag, method, name, _dumps(base) + b" ]}garbage")
    if name == "bom":
        return Case(tag, method, name, b"\xef\xbb\xbf" + _dumps(base))
    raise ValueError(name)


def cases(methods: list, seed: int, corpus: dict[str, list[Any]] | None = None, mutation_rate: float = 0.8):
    """An endless stream of cases over `methods` (openrpc.Method, or a `SchemalessMethod`), sorted by name so the order
    does not depend on how they were listed."""
    rng = random.Random(seed)
    ordered = sorted(methods, key=lambda m: m.name)
    param_names = sorted(PARAM_MUTATIONS)
    while True:
        method = rng.choice(ordered)
        params = valid_params(method, rng, corpus)
        roll = rng.random()
        if roll >= mutation_rate:
            yield Case(f"{method.name}:valid", method.name, "valid", _dumps(envelope(method.name, params)), valid=True)
        elif roll < mutation_rate * 0.6:
            name = rng.choice(param_names)
            mutated = PARAM_MUTATIONS[name](params, rng)
            if mutated is None:
                yield Case(f"{method.name}:valid", method.name, "valid", _dumps(envelope(method.name, params)),
                           valid=True)
            else:
                yield Case(f"{method.name}:{name}", method.name, name, _dumps(envelope(method.name, mutated)))
        else:
            yield envelope_case(rng.choice(ENVELOPE_MUTATIONS), method.name, params, rng)


@dataclass(frozen=True)
class SchemalessMethod:
    """A method the pinned document does not describe (fukuii's own namespaces): parameters are drawn from a small pool
    of shapes, and the oracle checks only the JSON-RPC shape of the answer."""

    name: str
    params: tuple = ()
    result: None = None
    examples: tuple[tuple[Any, ...], ...] = (
        (), ("0x0",), ("latest",), ("0x0", True), ("0x" + "00" * 20, "latest"), ("0x" + "00" * 32,), ({},),
        ("0x1", "0x10"), ({"fromBlock": "0x0", "toBlock": "latest"},),
    )

    @property
    def namespace(self) -> str:
        return self.name.split("_", 1)[0]
