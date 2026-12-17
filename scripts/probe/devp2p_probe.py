#!/usr/bin/env python3
"""Run the devp2p, RLPx, eth, snap and discovery probe and write its report (spec 037 S7, T045, research R10, R12).

The probe itself is Scala (`src/probe/scala/.../DevP2PProbe.scala`, the `Probe` sbt configuration): it needs the node's own
codecs. It prints a JSON result with the reproducers IN CLEAR on stdout; this wrapper is the only place that reads it. It
adds what the JVM probe cannot see (the node's heap after a forced GC, before and after), applies the 1.5x heap rule of the
RPC fuzzer (R9), and writes the public `probe-report.json` (counts only) and the encrypted `reproducers.age` through
`report.py`, so a reproducer never reaches a file in clear text.

    devp2p_probe.py --run-dir RUN --profile etc|eth --out DIR [--seed N] [--budget-seconds N] [--families a,b] [--only SUBSTR]

RUN is a directory `start_node.sh` wrote (its `node.env` gives the node's PID, log, RPC URL, P2P port and metrics URL).
The probe is started through sbt (`Probe / runMain`) unless `FUKUII_PROBE_CP` holds a classpath (the output of
`sbt "export Probe / fullClasspath"`), which skips sbt's start-up. A finding printed to the terminal needs
PROBE_SHOW_FINDINGS=1, never set it in a workflow.

Exit status: 0 pass, 1 fail (a verdict of fail), 2 the probe could not run or its harness failed.
"""

from __future__ import annotations

import argparse
import json
import os
import shlex
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))
import health  # noqa: E402
import report  # noqa: E402

MAIN = "com.chipprbots.ethereum.probe.DevP2PProbe"
GRACE_SECONDS = 180  # start-up (sbt), the last case (60 s limit) and the end-of-run checks, over the budget
HEAP_FACTOR = 1.5  # R9: the heap after a forced GC stays within 1.5x of the warm baseline


def read_env(run_dir: Path) -> dict[str, str]:
    env: dict[str, str] = {}
    for line in (run_dir / "node.env").read_text().splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def probe_command(args: argparse.Namespace, env: dict[str, str], out: Path) -> list[str]:
    tool = [
        "--profile", args.profile,
        "--target", f"127.0.0.1:{env['PROBE_P2P_PORT']}",
        "--rpc", env["PROBE_HTTP"],
        "--node-pid", env["PROBE_NODE_PID"],
        "--node-log", env["PROBE_NODE_LOG"],
        "--seed", str(args.seed),
        "--budget-seconds", str(args.budget_seconds),
        "--out", str(out),
    ]
    if args.families:
        tool += ["--families", args.families]
    if args.only:
        tool += ["--only", args.only]
    if args.max_rounds:
        tool += ["--max-rounds", str(args.max_rounds)]
    cp = os.environ.get("FUKUII_PROBE_CP")
    if cp:
        return ["java", "-cp", cp, MAIN, *tool]
    sbt_arg = f"Probe / runMain {MAIN} " + " ".join(shlex.quote(t) for t in tool)
    return [str(REPO / "scripts" / "ci" / "sbt-retry.sh"), sbt_arg]


def commit_of(args: argparse.Namespace) -> str:
    sha = args.commit or os.environ.get("GITHUB_SHA") or ""
    if len(sha) != 40:
        sha = subprocess.run(["git", "-C", str(REPO), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
    return sha


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--run-dir", type=Path, required=True)
    ap.add_argument("--profile", choices=["etc", "eth"], required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--budget-seconds", type=int, default=300)
    ap.add_argument("--families")
    ap.add_argument("--only")
    ap.add_argument("--max-rounds", type=int)
    ap.add_argument("--commit", help="the commit under test (default: GITHUB_SHA, else this checkout's HEAD)")
    args = ap.parse_args(argv)

    env = read_env(args.run_dir)
    pid = int(env["PROBE_NODE_PID"])
    rpc, metrics = env["PROBE_HTTP"], env.get("PROBE_METRICS")

    before = health.snapshot(rpc, pid, metrics)
    if not before.alive:
        print("devp2p_probe: the node does not answer", file=sys.stderr)
        return 2

    if os.environ.get("PROBE_SHOW_FINDINGS") == "1" and (os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS")):
        print("devp2p_probe: PROBE_SHOW_FINDINGS=1 is refused when CI or GITHUB_ACTIONS is set", file=sys.stderr)
        return 2

    # The probe's JSON holds reproducers in clear. It goes to a file in a private (0700) directory, never to stdout:
    # sbt persists a run's stdout under target/streams and sbt-retry.sh tees it to a log. The file is deleted at the end.
    with tempfile.TemporaryDirectory(prefix="devp2p-probe-") as tmp:
        result_file = Path(tmp) / "result.json"
        os.chmod(tmp, 0o700)
        cmd = probe_command(args, env, result_file)
        print("devp2p_probe: " + " ".join(shlex.quote(c) for c in cmd[:3]) + " ...", file=sys.stderr)
        warm: list = []
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True, cwd=REPO)
        killer = threading.Timer(args.budget_seconds + GRACE_SECONDS, proc.kill)
        killer.start()
        try:
            for line in proc.stderr:  # the heap baseline is taken once the control peer's handshake is done (warm)
                sys.stderr.write(line)
                if not warm and "control peer connected" in line:
                    warm.append(health.snapshot(rpc, pid, metrics))
            proc.wait()
        finally:
            killer.cancel()
            if proc.poll() is None:
                proc.kill()
        timed_out = proc.returncode is not None and proc.returncode < 0
        try:
            raw = json.loads(result_file.read_text())
        except (OSError, ValueError) as e:
            print(f"devp2p_probe: the probe wrote no result ({type(e).__name__}; exit {proc.returncode}"
                  f"{', killed at the time limit' if timed_out else ''})", file=sys.stderr)
            return 2
    if warm and warm[0].heap_mb:
        before = warm[0]

    after = health.snapshot(rpc, pid, metrics)
    failures = {k: int(v) for k, v in raw["failures"].items()}
    if before.heap_mb and after.heap_mb and after.heap_mb > HEAP_FACTOR * before.heap_mb:
        failures["heap"] = failures.get("heap", 0) + 1
        raw["reproducers"].append({"case": "end-of-run", "failure": "heap", "request": "",
                                   "observed": f"heap after GC {after.heap_mb} MB, baseline {before.heap_mb} MB"})
    h = dict(raw["health"])
    h["heap_baseline_mb"] = before.heap_mb
    h["heap_after_gc_mb"] = after.heap_mb
    if not after.alive:
        h["alive_after"] = False

    rep = report.build(probe="devp2p", family=args.profile, commit=commit_of(args), seed=args.seed,
                       budget_seconds=args.budget_seconds, elapsed_seconds=raw["elapsed_seconds"], cases=raw["cases"],
                       health=h, failures=failures)
    if raw.get("control_peer_lost"):
        rep["verdict"] = "fail"
    reproducers = [report.Reproducer(r["case"], r["failure"], r["request"], r["observed"]) for r in raw["reproducers"]]
    path = report.write(rep, args.out, reproducers)

    by_family = {f: (c["run"], c["passed"], c["failed"], c["inconclusive"]) for f, c in raw["by_family"].items()}
    print(f"devp2p_probe: {args.profile}: {raw['cases']} cases in {raw['elapsed_seconds']} s, {raw['rounds']} round(s); "
          f"failures={failures or 'none'}; inconclusive={raw['inconclusive']}; control peer kept={h.get('control_peer_kept')}; "
          f"verdict={rep['verdict']} -> {path}")
    for f, (run, passed, failed, inc) in by_family.items():
        print(f"  {f}: run={run} passed={passed} failed={failed} inconclusive={inc}")
    if os.environ.get("PROBE_SHOW_FINDINGS") == "1":
        for r in raw["reproducers"]:
            print(f"  FINDING {r['case']} [{r['failure']}] {r['observed'][:400]}")
    if raw["harness_errors"]:
        for e in raw["harness_errors"]:  # case id and exception class only (the probe writes nothing more)
            print(f"devp2p_probe: harness error: {e}", file=sys.stderr)
    if rep["verdict"] != "pass":
        return 1  # a finding outranks a harness error
    return 2 if raw["harness_errors"] else 0


if __name__ == "__main__":
    sys.exit(main())
