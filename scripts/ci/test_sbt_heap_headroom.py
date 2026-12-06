#!/usr/bin/env python3
"""Self-test for scripts/ci/sbt_heap_headroom.py (B-635).

The check reads the sbt JVM's GC log, takes the largest post-GC occupancy against `Heap Max Capacity`, and warns
above the threshold. This checks: the peak is the value after `->` (not before, not the committed size), the limit is
the JVM's own line, every pause kind counts (young, mixed, remark, full), the worst of several logs is reported, a
missing or empty log warns, and nothing ever exits non-zero.

    python3 -I scripts/ci/test_sbt_heap_headroom.py

Offline, standard library only. Exit 0 = all cases behaved.
"""

from __future__ import annotations

import contextlib
import io
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from sbt_heap_headroom import main, read_log, report  # noqa: E402

# JDK 25 unified logging, -Xlog:gc,gc+init:...:time,uptime,tags (lines as B-632's logs have them)
HEAD = """\
[2026-12-02T09:56:12.116-0600][0.004s][gc     ] Using G1
[2026-12-02T09:56:12.120-0600][0.007s][gc,init] Memory: 11961M
[2026-12-02T09:56:12.120-0600][0.007s][gc,init] Heap Initial Capacity: 1G
[2026-12-02T09:56:12.120-0600][0.007s][gc,init] Heap Max Capacity: 8G
"""


def pause(n: int, kind: str, before: str, after: str, committed: str) -> str:
    prefix = "[2026-12-02T09:57:00.000-0600][60.000s][gc     ]"
    return f"{prefix} GC({n}) Pause {kind} {before}->{after}({committed}) 12.3ms\n"


FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> None:
    print(("ok   " if cond else "FAIL ") + name + (f": {detail}" if detail and not cond else ""))
    if not cond:
        FAILS.append(name)


def run_main(args: list[str], summary: Path | None) -> tuple[int, str]:
    env_before = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary is not None:
        os.environ["GITHUB_STEP_SUMMARY"] = str(summary)
    else:
        os.environ.pop("GITHUB_STEP_SUMMARY", None)
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf):
            rc = main(args)
    finally:
        if env_before is None:
            os.environ.pop("GITHUB_STEP_SUMMARY", None)
        else:
            os.environ["GITHUB_STEP_SUMMARY"] = env_before
    return rc, buf.getvalue()


def main_test() -> int:
    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)

        # 1. Healthy: peak after GC 5800M of 8G = 71%. The largest *before* value (7900M) and committed (8192M) must
        #    not be taken for the peak.
        ok = tmp / "sbt-gc-100.log"
        ok.write_text(
            HEAD
            + pause(0, "Young (Normal) (G1 Evacuation Pause)", "1024M", "300M", "1024M")
            + pause(37, "Remark", "5900M", "5800M", "8192M")
            + pause(38, "Young (Mixed) (G1 Evacuation Pause)", "7900M", "5100M", "8192M")
        )
        p = read_log(str(ok))
        check("peak is the post-GC value", p is not None and p.peak_after_bytes == 5800 * 1024**2, repr(p))
        check("limit is Heap Max Capacity", p is not None and p.max_bytes == 8 * 1024**3, repr(p))
        check("every pause counted", p is not None and p.pauses == 3, repr(p))
        lines = report([str(ok)], 0.85, "compile-all")
        check("healthy: no warning", not any(line.startswith("::warning::") for line in lines), "\n".join(lines))
        check("healthy: summary has the percentage", "(71%)" in lines[-1], lines[-1])

        # 2. Over: a full GC leaves 7100M of 8G = 87%.
        hot = tmp / "sbt-gc-200.log"
        hot.write_text(
            HEAD
            + pause(1, "Young (Normal) (G1 Evacuation Pause)", "3000M", "2000M", "4096M")
            + pause(40, "Full (G1 Compaction Pause)", "8000M", "7100M", "8192M")
        )
        lines = report([str(hot)], 0.85, "compile-all")
        check("over: warns", any(line.startswith("::warning::") and "87%" in line for line in lines), "\n".join(lines))

        # 3. Several logs (a retried sbt, and a JVM that ended before its first GC): the worst is reported.
        empty = tmp / "sbt-gc-300.log"
        empty.write_text(HEAD)
        lines = report([str(tmp / "sbt-gc-*.log")], 0.85, "compile-all")
        check("glob: worst log wins", any(line.startswith("::warning::") and "87%" in line for line in lines))
        skipped = any("sbt-gc-300.log" in line and "skipped" in line for line in lines)
        check("glob: a log without pauses is skipped", skipped)

        # 4. The threshold is a strict bound and configurable.
        lines = report([str(ok)], 0.70, "compile-all")
        check("threshold 0.70 warns at 71%", any(line.startswith("::warning::") for line in lines))

        # 5. Nothing found: warns (the -Xlog flags no longer reach sbt), and still exits 0.
        summary = tmp / "summary.md"
        rc, out = run_main([str(tmp / "nope-*.log")], summary)
        check("missing: exit 0", rc == 0)
        check("missing: warns", "::warning::" in out, out)
        check("missing: summary line written", summary.exists() and "no GC log" in summary.read_text())

        # 6. main writes the summary line and exits 0 when over the threshold.
        summary.unlink()
        rc, out = run_main(["--threshold", "0.85", str(hot)], summary)
        check("over: exit 0", rc == 0)
        check("over: summary line written", summary.exists() and "87%" in summary.read_text(), out)

        # 7. Units: K and M, and a limit given in M.
        units = tmp / "units.log"
        units.write_text(
            HEAD.replace("Heap Max Capacity: 8G", "Heap Max Capacity: 4096M")
            + pause(2, "Young (Normal) (G1 Evacuation Pause)", "3670016K", "3584000K", "4194304K")
        )
        p = read_log(str(units))
        check("units: K after value", p is not None and p.peak_after_bytes == 3584000 * 1024, repr(p))
        check("units: M limit", p is not None and p.max_bytes == 4096 * 1024**2, repr(p))

    print(f"\n{len(FAILS)} failed" if FAILS else "\nall cases behaved")
    return 1 if FAILS else 0


if __name__ == "__main__":
    sys.exit(main_test())
