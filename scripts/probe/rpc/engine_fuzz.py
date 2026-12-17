#!/usr/bin/env python3
"""Engine API fuzzer, ETH probe node only (spec 037 S6, task T041, research R9).

Two parts, both seeded:

- Authenticated: the pinned OpenRPC document's `engine_*` methods (`newPayload*`, `forkchoiceUpdated*`,
  `getPayload*` and the rest) with a fresh valid JWT, through the mutations of generate.py; the oracle of oracle.py.
  The CL driver keeps building blocks meanwhile, so the head must still advance at the end.
- Unauthenticated: every `engine_*` method with no token and with each bad token in `BAD_TOKENS`. Any answer that
  carries a `result` is an `exposure` failure; a JSON-RPC error or an HTTP 401/403 is the right answer.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import random
import sys
import time
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))
import generate  # noqa: E402
import openrpc  # noqa: E402
import oracle  # noqa: E402

import exposure  # noqa: E402
import health  # noqa: E402
import report  # noqa: E402
import transport  # noqa: E402

MAX_REPRODUCERS_PER_CLASS = 25
HEALTH_EVERY = 100
AUTH_SHARE = 0.2


def _b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def bad_tokens(secret: bytes, rng: random.Random) -> dict[str, str | None]:
    """The `Authorization` values the node must refuse, by name. None sends no header."""
    now = int(time.time())
    head_none = _b64(json.dumps({"alg": "none", "typ": "JWT"}).encode())
    body = _b64(json.dumps({"iat": now}).encode())
    good = exposure.jwt(secret)
    h, b, s = good.split(".")
    return {
        "missing": None,
        "foreign_secret": f"Bearer {exposure.jwt(os.urandom(32))}",
        "expired": f"Bearer {exposure.jwt(secret, now - 3600)}",
        "future": f"Bearer {exposure.jwt(secret, now + 3600)}",
        "alg_none": f"Bearer {head_none}.{body}.",
        "no_signature": f"Bearer {h}.{b}.",
        "flipped_signature": f"Bearer {h}.{b}.{s[:-2] + ('A' if s[-2] != 'A' else 'B') + s[-1]}",
        "basic": "Basic " + base64.b64encode(b"probe:probe").decode(),
        "empty_bearer": "Bearer ",
        "garbage": "Bearer " + "".join(rng.choice("abcdefghijklmnopqrstuvwxyz.") for _ in range(64)),
        "huge": "Bearer " + "a" * 65536,
        "iat_string": f"Bearer {h}.{_b64(json.dumps({'iat': str(now)}).encode())}.{s}",
    }


def stalled_head(seed: int, before: health.Snapshot, after: health.Snapshot) -> report.Reproducer | None:
    """A `hang` reproducer when the node still answers but its head did not advance while the Engine API was fuzzed.

    The consensus-layer driver keeps building blocks for the whole run, so a head that stands still is a failure, and it
    is counted in the report: an exit status of 1 with a `pass` report would contradict itself (B-991). A node that does
    not answer is the report's `alive_after`, which fails it already.
    """
    if not after.alive or (before.head is not None and after.head is not None and after.head > before.head):
        return None
    return report.Reproducer("engine/head", "hang", f"seed {seed}",
                             f"head {before.head} -> {after.head}: the chain did not advance during the run")


def run(a: argparse.Namespace) -> int:
    if a.family != "eth":
        raise SystemExit("engine_fuzz.py runs against the ETH probe node only")
    doc = openrpc.load(Path(a.openrpc) if a.openrpc else None)
    engine = {n: m for n, m in openrpc.methods(doc).items() if m.namespace == "engine"}
    validators = {n: openrpc.result_validator(doc, m) for n, m in engine.items()}
    secret = exposure.read_jwt_secret(Path(a.jwt_secret))
    seed = a.seed if a.seed is not None else int.from_bytes(os.urandom(4), "big")
    print(f"engine fuzz: seed {seed}, budget {a.budget_seconds}s, {len(engine)} methods", flush=True)

    before = health.snapshot(a.rpc, a.pid, a.metrics, a.node_log)
    rng = random.Random(seed ^ 0xE6)
    gen = generate.cases(list(engine.values()), seed, mutation_rate=0.85)
    digest = generate.Digest()
    failures: Counter[str] = Counter()
    per_class: Counter[str] = Counter()
    repros: list[report.Reproducer] = []
    start, n = time.monotonic(), 0
    skip = set(a.skip_mutation or ())
    names = sorted(engine)
    while time.monotonic() - start < a.budget_seconds and (a.max_cases is None or n < a.max_cases):
        if rng.random() < AUTH_SHARE:
            method = rng.choice(names)
            tokens = bad_tokens(secret, rng)
            label = rng.choice(sorted(tokens))
            body = generate._dumps(generate.envelope(method, generate.valid_params(engine[method], rng)))
            headers = {} if tokens[label] is None else {"Authorization": tokens[label]}
            name = f"{method}:auth_{label}"
            digest.add(body)
            reply = transport.http_post(a.engine, body, a.timeout, headers)
            found = [("exposure", f"answered with a result, {label} token")] \
                if isinstance(reply.body, dict) and "result" in reply.body else []
            if reply.status is not None and reply.status >= 500:
                found.append(("error_shape", f"HTTP {reply.status} for a {label} token"))
        else:
            case = next(gen)
            if case.mutation in skip:
                continue
            name, body = case.name, case.body
            digest.add(body)
            t0 = time.monotonic()
            reply = transport.http_post(a.engine, body, a.timeout,
                                        {"Authorization": f"Bearer {exposure.jwt(secret)}"})
            found = oracle.judge(case, reply, time.monotonic() - t0, validators.get(case.method), a.timeout)
        n += 1
        if (reply.error and reply.error != "timeout" or n % HEALTH_EVERY == 0) and not health.alive(a.rpc)[0]:
            found = [("crash", reply.error or "not alive at the health check")]
        for cls, detail in found:
            failures[cls] += 1
            if per_class[cls] < MAX_REPRODUCERS_PER_CLASS:
                per_class[cls] += 1
                repros.append(report.Reproducer(f"engine/{name}", cls,
                                                f"seed {seed} case {n} ({len(body)} bytes): "
                                                f"{body[:4096].decode('utf-8', 'replace')}", detail))
            if a.show:
                print(f"  {cls}: {name}: {detail}", flush=True)
        if any(c == "crash" for c, _ in found):
            break

    elapsed_total = time.monotonic() - start
    after = health.snapshot(a.rpc, a.pid, a.metrics, a.node_log, before.log.offset)
    if after.log.errors:
        failures["log_error"] += after.log.errors
        repros.append(report.Reproducer("engine/log", "log_error", f"seed {seed}",
                                        f"{after.log.errors} ERROR line(s); {', '.join(after.log.exceptions[:20])}"))
    stall = stalled_head(seed, before, after)
    if stall is not None:
        failures["hang"] += 1
        repros.append(stall)
    print(f"engine fuzz: {n} cases in {elapsed_total:.0f}s, request digest {digest.hexdigest()[:16]}, "
          f"head {before.head} -> {after.head}, failures {dict(sorted(failures.items())) or 'none'}", flush=True)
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
    ap.add_argument("--rpc", required=True, help="the node's JSON-RPC HTTP URL, for health checks")
    ap.add_argument("--engine", required=True)
    ap.add_argument("--jwt-secret", required=True)
    ap.add_argument("--family", choices=("etc", "eth"), default="eth")
    ap.add_argument("--seed", type=int)
    ap.add_argument("--budget-seconds", type=int, default=120)
    ap.add_argument("--max-cases", type=int)
    ap.add_argument("--timeout", type=float, default=10.0)
    ap.add_argument("--openrpc")
    ap.add_argument("--pid", type=int)
    ap.add_argument("--metrics")
    ap.add_argument("--node-log")
    ap.add_argument("--commit")
    ap.add_argument("--report-dir")
    ap.add_argument("--skip-mutation", action="append", help="local triage only; the nightly never passes it")
    a = ap.parse_args(argv)
    a.show = report.show_findings()
    return run(a)


if __name__ == "__main__":
    sys.exit(main())
