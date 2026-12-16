#!/usr/bin/env python3
"""JSON-RPC fuzzer over HTTP and WebSocket (spec 037 S6, research R9).

Usage (against a node from ../start_node.sh, its node.env sourced):

    python3 -I scripts/probe/rpc/fuzz.py --http "$PROBE_HTTP" --ws "$PROBE_WS" --family "$PROBE_FAMILY" \
        --pid "$PROBE_NODE_PID" --metrics "$PROBE_METRICS" --node-log "$PROBE_NODE_LOG" \
        --seed 1 --budget-seconds 300 [--report-dir DIR --commit SHA]

The methods are the pinned OpenRPC document's (schema oracle on) and fukuii's own from `fukuii-methods.json` (shape
oracle only), limited to the namespaces the node reports in `rpc_modules`, less `methods.DENY`. The Engine API is
`engine_fuzz.py`'s. The node must be alive every `HEALTH_EVERY` calls; the run stops at the first crash. At the end
the heap after a forced GC must stay within `HEAP_FACTOR` of the warm baseline (or `HEAP_FLOOR_MB` above it), and the
node log may hold no new ERROR line. Only counts are printed and reported; reproducers go to report.py, encrypted
(research R12).
"""

from __future__ import annotations

import argparse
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
import methods as inventory  # noqa: E402
import openrpc  # noqa: E402
import oracle  # noqa: E402

import health  # noqa: E402
import report  # noqa: E402
import transport  # noqa: E402

HEALTH_EVERY = 100
WARM_CASES = 300
HEAP_FACTOR = 1.5
HEAP_FLOOR_MB = 64  # a probe node's heap is ~100 MB: 1.5x alone trips on ordinary cache growth
WS_SHARE = 0.3
MAX_REPRODUCERS_PER_CLASS = 25
SNIPPET = 4096


def node_namespaces(http: str) -> set[str]:
    reply = transport.http_rpc(http, "rpc_modules", [])
    result = reply.body.get("result") if isinstance(reply.body, dict) else None
    if not isinstance(result, dict):
        raise SystemExit(f"rpc_modules did not answer on {http}: {reply.error or reply.body}")
    return set(result) | {"rpc"}


def method_set(doc: dict, namespaces: set[str], family: str = "eth") -> tuple[list, dict]:
    described = {n: m for n, m in openrpc.methods(doc).items()
                 if m.namespace in namespaces and m.namespace not in inventory.DENY_NAMESPACES
                 and n not in inventory.DENY}
    served = set(inventory.callable_names(namespaces))
    # Described but not served is still called: "method not found" is a fair answer, and the oracle checks its shape.
    chosen: list = list(described.values())
    chosen += [generate.SchemalessMethod(n) for n in sorted(served - set(described))]
    validators = {n: openrpc.result_validator(doc, m, family) for n, m in described.items()}
    return chosen, validators


def case_is_notification(case: generate.Case) -> bool:
    return case.notification  # no reply is due, so a WebSocket read would wait out the timeout


def send(case: generate.Case, http: str, ws: str | None, use_ws: bool, timeout: float) -> transport.Reply:
    if use_ws and ws:
        return transport.ws_send(ws, case.body, timeout)
    return transport.http_post(http, case.body, timeout)


def run(a: argparse.Namespace) -> int:
    doc = openrpc.load(Path(a.openrpc) if a.openrpc else None)
    namespaces = node_namespaces(a.http)
    chosen, validators = method_set(doc, namespaces, a.family)
    seed = a.seed if a.seed is not None else int.from_bytes(os.urandom(4), "big")
    print(f"rpc fuzz: seed {seed}, budget {a.budget_seconds}s, {len(chosen)} methods over "
          f"{len(namespaces)} namespaces{', with WebSocket' if a.ws else ''}", flush=True)

    before = health.snapshot(a.http, a.pid, a.metrics, a.node_log)
    log_offset = before.log.offset
    route = random.Random(seed ^ 0x5EED)
    digest = generate.Digest()
    failures: Counter[str] = Counter()
    repros: list[report.Reproducer] = []
    per_class: Counter[str] = Counter()
    baseline = None
    crashed = False
    start = time.monotonic()
    gen = generate.cases(chosen, seed)
    skip = set(a.skip_mutation or ())
    n = 0
    while time.monotonic() - start < a.budget_seconds and (a.max_cases is None or n < a.max_cases):
        case = next(gen)
        use_ws = route.random() < WS_SHARE and bool(a.ws) and not case_is_notification(case)
        if case.mutation in skip:
            continue
        digest.add(case.body)
        t0 = time.monotonic()
        reply = send(case, a.http, a.ws, use_ws, a.timeout)
        elapsed = time.monotonic() - t0
        n += 1
        found = oracle.judge(case, reply, elapsed, validators.get(case.method), a.timeout)
        if reply.error and reply.error not in ("timeout",) and not health.alive(a.http)[0]:
            found = [("crash", reply.error)]
            crashed = True
        for cls, detail in found:
            failures[cls] += 1
            if per_class[cls] < MAX_REPRODUCERS_PER_CLASS:
                per_class[cls] += 1
                repros.append(_repro(case, use_ws, cls, detail, seed, n))
            if a.show:
                print(f"  {cls}: {case.name} over {'ws' if use_ws else 'http'}: {detail}", flush=True)
        if crashed:
            break
        if n % HEALTH_EVERY == 0 and not health.alive(a.http)[0]:
            failures["crash"] += 1
            repros.append(_repro(case, use_ws, "crash", "not alive at the health check", seed, n))
            crashed = True
            break
        if n == WARM_CASES and a.pid:
            baseline = health.heap_after_gc_mb(a.pid, a.metrics)

    elapsed_total = time.monotonic() - start
    after = health.snapshot(a.http, a.pid, a.metrics, a.node_log, log_offset)
    if baseline and after.heap_mb and after.heap_mb > max(HEAP_FACTOR * baseline, baseline + HEAP_FLOOR_MB):
        failures["heap"] += 1
        repros.append(report.Reproducer("rpc/heap", "heap", f"seed {seed}",
                                        f"{after.heap_mb:.0f} MB after GC, warm baseline {baseline:.0f} MB"))
    if after.log.errors:
        failures["log_error"] += after.log.errors
        repros.append(report.Reproducer("rpc/log", "log_error", f"seed {seed}",
                                        f"{after.log.errors} ERROR line(s); {', '.join(after.log.exceptions[:20])}"))

    print(f"rpc fuzz: {n} cases in {elapsed_total:.0f}s, request digest {digest.hexdigest()[:16]}, "
          f"failures {dict(sorted(failures.items())) or 'none'}; heap after GC {_mb(baseline)} warm, "
          f"{_mb(after.heap_mb)} at the end", flush=True)
    if a.report_dir:
        rep = report.build(
            probe="rpc", family=a.family, commit=a.commit or "0" * 40, seed=seed, budget_seconds=a.budget_seconds,
            elapsed_seconds=elapsed_total, cases=n,
            health={"alive_before": before.alive, "alive_after": after.alive, "head_before": before.head,
                    "head_after": after.head, "heap_baseline_mb": baseline, "heap_after_gc_mb": after.heap_mb},
            failures=dict(failures))
        print(f"report: {report.write(rep, Path(a.report_dir), repros)}")
    return 1 if failures or not after.alive else 0


def _mb(v: float | None) -> str:
    return f"{v:.0f} MB" if v is not None else "n/a"


def _repro(case: generate.Case, use_ws: bool, cls: str, detail: str, seed: int, index: int) -> report.Reproducer:
    body = case.body if len(case.body) <= SNIPPET else case.body[:SNIPPET] + b"..."
    return report.Reproducer(
        case=f"rpc/{'ws' if use_ws else 'http'}/{case.name}", failure=cls,
        request=f"seed {seed} case {index} ({len(case.body)} bytes): {body.decode('utf-8', 'replace')}",
        observed=detail)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--http", required=True)
    ap.add_argument("--ws")
    ap.add_argument("--family", choices=("etc", "eth"), required=True)
    ap.add_argument("--seed", type=int)
    ap.add_argument("--budget-seconds", type=int, default=300)
    ap.add_argument("--max-cases", type=int)
    ap.add_argument("--timeout", type=float, default=10.0)
    ap.add_argument("--openrpc", help="a local copy of the pinned document (default: fetched once and cached)")
    ap.add_argument("--pid", type=int)
    ap.add_argument("--metrics")
    ap.add_argument("--node-log")
    ap.add_argument("--commit")
    ap.add_argument("--skip-mutation", action="append",
                    help="leave a mutation out, for local triage of a known finding; the nightly never passes it")
    ap.add_argument("--report-dir")
    a = ap.parse_args(argv)
    a.show = os.environ.get("PROBE_SHOW_FINDINGS") == "1"
    return run(a)


if __name__ == "__main__":
    sys.exit(main())
