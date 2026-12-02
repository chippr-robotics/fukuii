#!/usr/bin/env python3
"""How close the sbt JVM's heap came to its limit, from its GC log (B-635). Warns; never fails the build.

B-632 sized sbt's heap (`.jvmopts`, -Xmx8g) from one measurement: compiling the root module's test sources keeps about
5.8 GB live in a `compile-all` JVM, and that grows by about 4.5 MB per root test source. At 6g (B-297) compile-all ran
at 90-95% occupancy and later ran out of memory. CI's compile step logs the sbt JVM's GC

    SBT_OPTS="... -Xlog:gc,gc+init:file=/tmp/sbt-gc-%p.log:time,uptime,tags:filecount=0"

(logging flags only: a -Xmx in SBT_OPTS would override .jvmopts, B-632), and this reads it. The peak is the largest
heap occupancy after any GC pause (`GC(n) Pause ... 5210M->4980M(7680M)`: the value after `->`); the limit is the
JVM's own `Heap Max Capacity` line. Above the threshold (default 85%) it prints a GitHub `::warning::`, so the heap is
re-measured (B-632 has the method) before the compile runs out of memory, not after.

    python3 -I scripts/ci/sbt_heap_headroom.py [--threshold 0.85] [--label compile-all] '/tmp/sbt-gc-*.log' ...

Each argument is a path or a glob; every log found is read (one per JVM: a retried sbt run writes another), and the
worst ratio is reported. A line goes to $GITHUB_STEP_SUMMARY when it is set. Exit status is always 0: a missing or
unreadable log is a `::warning::` too, as it means the logging flags no longer reach the sbt JVM.

Standard library only.
"""

from __future__ import annotations

import argparse
import glob
import os
import re
import sys
from dataclasses import dataclass

UNITS = {"B": 1, "K": 1024, "M": 1024**2, "G": 1024**3, "T": 1024**4}

# [..][gc] GC(12) Pause Young (Normal) (G1 Evacuation Pause) 2048M->1024M(8192M) 12.345ms
# [..][gc] GC(40) Pause Full (G1 Compaction Pause) 6100M->5800M(8192M) 2100.1ms
PAUSE_RE = re.compile(r"GC\(\d+\) Pause .*?(\d+)([BKMGT])->(\d+)([BKMGT])\((\d+)([BKMGT])\)")
# [..][gc,init] Heap Max Capacity: 8G
MAX_RE = re.compile(r"Heap Max Capacity: (\d+)([BKMGT])")


@dataclass(frozen=True)
class HeapPeak:
    path: str
    max_bytes: int
    peak_after_bytes: int
    pauses: int

    @property
    def ratio(self) -> float:
        return self.peak_after_bytes / self.max_bytes


def to_bytes(value: str, unit: str) -> int:
    return int(value) * UNITS[unit]


def read_log(path: str) -> HeapPeak | None:
    """The heap limit and the post-GC peak of one GC log; None when it has no limit line or no pause."""
    max_bytes = None
    peak = 0
    pauses = 0
    with open(path, encoding="utf-8", errors="replace") as log:
        for line in log:
            if max_bytes is None:
                m = MAX_RE.search(line)
                if m:
                    max_bytes = to_bytes(*m.groups())
                    continue
            m = PAUSE_RE.search(line)
            if m:
                pauses += 1
                peak = max(peak, to_bytes(m.group(3), m.group(4)))
    if max_bytes is None or pauses == 0:
        return None
    return HeapPeak(path, max_bytes, peak, pauses)


def expand(patterns: list[str]) -> list[str]:
    paths: list[str] = []
    for pattern in patterns:
        found = sorted(glob.glob(pattern)) if any(c in pattern for c in "*?[") else [pattern]
        paths.extend(p for p in found if os.path.isfile(p) and p not in paths)
    return paths


def mib(n: int) -> str:
    return f"{n / 1024**2:,.0f} MiB"


def report(patterns: list[str], threshold: float, label: str) -> list[str]:
    """The lines to print (workflow commands included) and, last, the summary line. Never raises on a bad log."""
    out: list[str] = []
    peaks: list[HeapPeak] = []
    for path in expand(patterns):
        try:
            peak = read_log(path)
        except OSError as e:
            out.append(f"::warning::sbt heap headroom: cannot read {path}: {e}")
            continue
        if peak is None:
            # A JVM that ended before its first GC, or a log without the gc+init lines: nothing to measure.
            out.append(f"sbt heap headroom: {path}: no heap limit or no GC pause, skipped")
            continue
        peaks.append(peak)
        out.append(
            f"sbt heap headroom: {path}: post-GC peak {mib(peak.peak_after_bytes)} of {mib(peak.max_bytes)} "
            f"({peak.ratio:.0%}) over {peak.pauses} pauses"
        )
    if not peaks:
        msg = f"sbt heap headroom ({label}): no GC log with a heap limit and a pause in {' '.join(patterns)}"
        out.append(f"::warning::{msg}; the sbt JVM's GC logging (SBT_OPTS -Xlog) may no longer reach it")
        out.append(f"- {msg}.")
        return out
    worst = max(peaks, key=lambda p: p.ratio)
    numbers = (
        f"post-GC heap peak {mib(worst.peak_after_bytes)} of {mib(worst.max_bytes)} ({worst.ratio:.0%}), "
        f"warning above {threshold:.0%}"
    )
    if worst.ratio > threshold:
        out.append(
            f"::warning::sbt JVM heap headroom ({label}): {numbers}. The root's test compile is near sbt's -Xmx "
            f"(.jvmopts); re-measure it (B-632) and raise the heap or split the compile before it runs out of memory."
        )
        out.append(f"- **sbt JVM heap ({label}): {numbers}. Over the threshold.**")
    else:
        out.append(f"- sbt JVM heap ({label}): {numbers}.")
    return out


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("logs", nargs="+", help="GC log paths or globs")
    parser.add_argument("--threshold", type=float, default=0.85, help="warn above this fraction of -Xmx (0.85)")
    parser.add_argument("--label", default="compile-all", help="what the JVM ran, for the messages")
    args = parser.parse_args(argv)
    try:
        lines = report(args.logs, args.threshold, args.label)
    except Exception as e:  # fail-soft by contract: a parse bug must not fail the build, but it is shown
        print(f"::warning::sbt heap headroom: the check itself failed: {e!r}")
        return 0
    *log_lines, summary = lines
    for line in log_lines:
        print(line)
    print(summary)
    summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_file:
        try:
            with open(summary_file, "a", encoding="utf-8") as f:
                f.write(summary + "\n")
        except OSError as e:
            print(f"::warning::sbt heap headroom: cannot write the job summary: {e}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
