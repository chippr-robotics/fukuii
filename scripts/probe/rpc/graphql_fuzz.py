#!/usr/bin/env python3
"""GraphQL fuzzer for `POST /graphql` (spec 037 S6, task T040, research R9).

Queries are generated from `src/main/resources/graphql/schema.graphql`: valid selections over the schema's types,
then the bombs R9 names (depth, alias, block range), parser stress (unbalanced and deep braces, huge literals,
fragment cycles) and body mutations (not JSON, wrong `variables`). One `random.Random(seed)` drives everything.

The oracle: an answer within the timeout; no 5xx; a JSON body with `data` or a list of `errors`, or a 4xx for a body
that is not a GraphQL request at all; the node alive every `HEALTH_EVERY` requests; no new ERROR line in its log.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import re
import sys
import time
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))
import generate  # noqa: E402

import health  # noqa: E402
import report  # noqa: E402
import transport  # noqa: E402

SCHEMA = HERE.parents[2] / "src" / "main" / "resources" / "graphql" / "schema.graphql"
HEALTH_EVERY = 50
MAX_REPRODUCERS_PER_CLASS = 25
SCALARS = {"Bytes32", "Address", "Bytes", "BigInt", "Long", "Int", "Boolean", "String", "Float", "ID"}
BOMBS = ("depth", "alias", "range", "logs_range", "fragment_cycle", "deep_braces", "unbalanced", "huge_literal",
         "many_operations", "directive_bomb", "introspection", "duplicate_fields", "bad_variables", "not_json",
         "query_not_string", "empty", "mutation_garbage")
REFUSABLE = frozenset({"not_json", "query_not_string", "empty", "deep_braces", "huge_literal"})


@dataclass(frozen=True)
class Field:
    name: str
    args: dict[str, str]  # argument name -> type, with ! and [] kept
    type: str


def parse_schema(text: str) -> dict[str, dict[str, Field]]:
    """`type`/`input` name -> field name -> Field. Enough of SDL for the schema fukuii ships."""
    text = re.sub(r'""".*?"""', "", text, flags=re.S)
    text = re.sub(r"#[^\n]*", "", text)
    types: dict[str, dict[str, Field]] = {}
    for kind, name, body in re.findall(r"\b(type|input)\s+(\w+)\s*\{(.*?)\}", text, flags=re.S):
        fields: dict[str, Field] = {}
        for m in re.finditer(r"(\w+)\s*(?:\(([^)]*)\))?\s*:\s*([\w!\[\]]+)", body):
            args = dict(re.findall(r"(\w+)\s*:\s*([\w!\[\]]+)", m.group(2) or ""))
            fields[m.group(1)] = Field(m.group(1), args, m.group(3))
        types[name] = fields
    return types


def base(t: str) -> str:
    return t.replace("!", "").replace("[", "").replace("]", "")


def literal(t: str, rng: random.Random, types: dict[str, dict[str, Field]], depth: int = 0) -> str:
    b = base(t)
    if t.startswith("["):
        return "[" + ", ".join(literal(t[1:-1] if t.endswith("]") else t[1:-2], rng, types, depth + 1)
                               for _ in range(rng.randint(0, 2))) + "]"
    if b == "Long" or b == "Int":
        return str(rng.choice((0, 1, 2, 3, rng.randint(0, 1 << 20))))
    if b == "BigInt":
        return json.dumps(rng.choice(("0x0", "0x1", "0x3b9aca00", "1000")))
    if b == "Bytes32":
        return json.dumps("0x" + "".join(rng.choice("0123456789abcdef") for _ in range(64)))
    if b == "Address":
        return json.dumps("0x" + "".join(rng.choice("0123456789abcdef") for _ in range(40)))
    if b == "Bytes":
        return json.dumps("0x" + "".join(rng.choice("0123456789abcdef") for _ in range(2 * rng.randint(0, 8))))
    if b == "Boolean":
        return rng.choice(("true", "false"))
    if b in types and depth < 3:
        fields = types[b]
        chosen = [f for f in fields.values() if f.type.endswith("!") or rng.random() < 0.4]
        return "{" + ", ".join(f"{f.name}: {literal(f.type, rng, types, depth + 1)}" for f in chosen) + "}"
    return json.dumps("x")


def selection(type_name: str, rng: random.Random, types: dict[str, dict[str, Field]], depth: int = 0) -> str:
    fields = list(types.get(type_name, {}).values())
    if not fields:
        return ""
    scalars = [f for f in fields if base(f.type) in SCALARS]
    objects = [f for f in fields if base(f.type) not in SCALARS and base(f.type) in types]
    picked = rng.sample(scalars, k=min(len(scalars), rng.randint(1, 4))) if scalars else []
    if depth < 3 and objects and rng.random() < 0.6:
        picked.append(rng.choice(objects))
    parts = []
    for f in picked:
        args = [f"{a}: {literal(t, rng, types)}" for a, t in f.args.items() if t.endswith("!") or rng.random() < 0.4]
        call = f.name + (f"({', '.join(args)})" if args else "")
        sub = selection(base(f.type), rng, types, depth + 1) if base(f.type) not in SCALARS else ""
        if base(f.type) not in SCALARS and not sub:
            continue
        parts.append(call + (" " + sub if sub else ""))
    return "{ " + " ".join(parts) + " }" if parts else "{ __typename }"


def valid_query(rng: random.Random, types: dict[str, dict[str, Field]]) -> str:
    return selection("Query", rng, types)


def bomb(name: str, rng: random.Random, types: dict[str, dict[str, Field]]) -> bytes:
    q: str | None = None
    if name == "depth":
        n = rng.choice((20, 100, 1000, 5000))
        q = "{ block { " + "parent { " * n + "number " + "} " * n + "} }"
    elif name == "alias":
        n = rng.choice((100, 1000, 10_000))
        q = "{ " + " ".join(f"a{i}: block(number: {i % 4}) {{ number hash }}" for i in range(n)) + " }"
    elif name == "range":
        hi = rng.choice((1 << 20, (1 << 62), (1 << 63) - 1))
        q = f"{{ blocks(from: 0, to: {hi}) {{ number transactionCount }} }}"
    elif name == "logs_range":
        q = f'{{ logs(filter: {{fromBlock: 0, toBlock: {(1 << 62)}, topics: [[], []]}}) {{ index data }} }}'
    elif name == "fragment_cycle":
        q = "query { block { ...A } } fragment A on Block { parent { ...B } } fragment B on Block { parent { ...A } }"
    elif name == "deep_braces":
        q = "{" * generate.DEEP_NESTING + "}" * generate.DEEP_NESTING
    elif name == "unbalanced":
        q = rng.choice(("{ block { number ", "}}}}", "{ block(number: ) { number } }", "query (", "{ blocks(from"))
    elif name == "huge_literal":
        q = '{ transaction(hash: "0x' + "ab" * (generate.HUGE_STRING // 2) + '") { hash } }'
    elif name == "many_operations":
        q = " ".join(f"query q{i} {{ chainID }}" for i in range(rng.choice((10, 1000))))
    elif name == "directive_bomb":
        q = "{ chainID " + "@include(if: true) " * rng.choice((100, 10_000)) + "}"
    elif name == "introspection":
        q = ("{ __schema { types { name fields { name args { name type { name ofType { name ofType { name } } } } "
             "type { name ofType { name } } } } } }")
    elif name == "duplicate_fields":
        q = "{ " + "chainID " * rng.choice((100, 10_000)) + "}"
    elif name == "bad_variables":
        return json.dumps({"query": "query($n: Long) { block(number: $n) { number } }",
                           "variables": rng.choice(({"n": "x" * 100}, {"n": [[[1]]]}, "notamap", [1], {"n": 1e308}))
                           }).encode()
    elif name == "not_json":
        return rng.choice((b"{", b"query { chainID }", b"\xff\xfe", b"[]", b"null"))
    elif name == "query_not_string":
        return json.dumps({"query": rng.choice((1, None, [], {"a": 1}))}).encode()
    elif name == "empty":
        return b""
    elif name == "mutation_garbage":
        q = 'mutation { sendRawTransaction(data: "0x' + "".join(rng.choice("0123456789abcdef")
                                                                  for _ in range(2 * rng.randint(0, 200))) + '") }'
    if q is None:
        raise ValueError(name)
    return json.dumps({"query": q}).encode()


def cases(seed: int, types: dict[str, dict[str, Field]]):
    rng = random.Random(seed)
    while True:
        if rng.random() < 0.5:
            yield "valid", json.dumps({"query": valid_query(rng, types)}).encode()
        else:
            name = rng.choice(BOMBS)
            yield name, bomb(name, rng, types)


def judge(name: str, reply: transport.Reply, elapsed: float, timeout: float) -> list[tuple[str, str]]:
    if elapsed > timeout or reply.error == "timeout":
        return [("hang", f"{elapsed:.1f}s")]
    if reply.status is not None and reply.status >= 500:
        return [("error_shape", f"HTTP {reply.status}")]
    body = reply.body
    if body is None:
        if name in REFUSABLE and reply.status is not None and 400 <= reply.status < 500:
            return []
        return [("error_shape", reply.error or f"HTTP {reply.status} without a JSON body")]
    if not isinstance(body, dict) or not ("data" in body or "errors" in body):
        return [("error_shape", f"answer is not a GraphQL response: {str(body)[:60]}")]
    if "errors" in body and not isinstance(body["errors"], list):
        return [("error_shape", "errors is not a list")]
    return []


def run(a: argparse.Namespace) -> int:
    types = parse_schema(SCHEMA.read_text())
    url = a.http.rstrip("/") + "/graphql"
    seed = a.seed if a.seed is not None else int.from_bytes(os.urandom(4), "big")
    print(f"graphql fuzz: seed {seed}, budget {a.budget_seconds}s, {len(types)} types", flush=True)
    before = health.snapshot(a.http, a.pid, a.metrics, a.node_log)
    digest = generate.Digest()
    failures: Counter[str] = Counter()
    per_class: Counter[str] = Counter()
    repros: list[report.Reproducer] = []
    start, n = time.monotonic(), 0
    gen = cases(seed, types)
    skip = set(a.skip_mutation or ())
    while time.monotonic() - start < a.budget_seconds and (a.max_cases is None or n < a.max_cases):
        name, body = next(gen)
        if name in skip:
            continue
        digest.add(body)
        t0 = time.monotonic()
        reply = transport.http_post(url, body, a.timeout)
        elapsed = time.monotonic() - t0
        n += 1
        found = judge(name, reply, elapsed, a.timeout)
        if (reply.error and reply.error != "timeout" or n % HEALTH_EVERY == 0) and not health.alive(a.http)[0]:
            found = [("crash", reply.error or "not alive at the health check")]
        for cls, detail in found:
            failures[cls] += 1
            if per_class[cls] < MAX_REPRODUCERS_PER_CLASS:
                per_class[cls] += 1
                snippet = body[:4096].decode("utf-8", "replace")
                repros.append(report.Reproducer(f"graphql/{name}", cls,
                                                f"seed {seed} case {n} ({len(body)} bytes): {snippet}", detail))
            if a.show:
                print(f"  {cls}: graphql:{name}: {detail}", flush=True)
        if any(c == "crash" for c, _ in found):
            break
    elapsed_total = time.monotonic() - start
    after = health.snapshot(a.http, a.pid, a.metrics, a.node_log, before.log.offset)
    if after.log.errors:
        failures["log_error"] += after.log.errors
        repros.append(report.Reproducer("graphql/log", "log_error", f"seed {seed}",
                                        f"{after.log.errors} ERROR line(s); {', '.join(after.log.exceptions[:20])}"))
    print(f"graphql fuzz: {n} cases in {elapsed_total:.0f}s, request digest {digest.hexdigest()[:16]}, "
          f"failures {dict(sorted(failures.items())) or 'none'}", flush=True)
    if a.report_dir:
        rep = report.build(probe="rpc", family=a.family, commit=a.commit or "0" * 40, seed=seed,
                           budget_seconds=a.budget_seconds, elapsed_seconds=elapsed_total, cases=n,
                           health={"alive_before": before.alive, "alive_after": after.alive,
                                   "head_before": before.head, "head_after": after.head},
                           failures=dict(failures))
        print(f"report: {report.write(rep, Path(a.report_dir), repros)}")
    return 1 if failures or not after.alive else 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--http", required=True, help="the node's JSON-RPC HTTP URL; GraphQL is its /graphql")
    ap.add_argument("--family", choices=("etc", "eth"), required=True)
    ap.add_argument("--seed", type=int)
    ap.add_argument("--budget-seconds", type=int, default=120)
    ap.add_argument("--max-cases", type=int)
    ap.add_argument("--timeout", type=float, default=10.0)
    ap.add_argument("--pid", type=int)
    ap.add_argument("--metrics")
    ap.add_argument("--node-log")
    ap.add_argument("--commit")
    ap.add_argument("--report-dir")
    ap.add_argument("--skip-mutation", action="append", help="local triage only; the nightly never passes it")
    a = ap.parse_args(argv)
    a.show = os.environ.get("PROBE_SHOW_FINDINGS") == "1"
    return run(a)


if __name__ == "__main__":
    sys.exit(main())
