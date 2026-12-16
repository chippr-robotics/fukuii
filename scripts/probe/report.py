#!/usr/bin/env python3
"""The probe report and its reproducer bundle (spec 037 S5, T033, research R12).

A probe's public record is `probe-report.json`: counts only, valid against
`specs/037-comprehensive-and-security-testing/contracts/probe-report.schema.json`. What reproduces a failure (the
request bytes, the observed answer) never goes in it: a public repository's Actions artifacts can be downloaded by any
signed-in GitHub user. The reproducers are encrypted with age to the public keys in `.github/security/probe-recipients.txt`
and only the ciphertext, `reproducers.age`, is written. With no recipient listed nothing but the counts is written and
the report says `withheld`.

    report.py validate probe-report.json
    report.py decrypt --identity key.txt reproducers.age      (the maintainer's side; prints the bundle)
    report.py summary DIR [--markdown FILE]                    (every report under DIR, as a table of counts)
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

REPO = Path(__file__).resolve().parents[2]
SCHEMA = REPO / "specs" / "037-comprehensive-and-security-testing" / "contracts" / "probe-report.schema.json"
RECIPIENTS = REPO / ".github" / "security" / "probe-recipients.txt"
FAILURE_CLASSES = ("crash", "hang", "schema", "error_shape", "heap", "log_error", "disconnect_reason", "penalty",
                   "exposure")
REPORT_NAME = "probe-report.json"
BUNDLE_NAME = "reproducers.age"


@dataclass
class Reproducer:
    """What a failure needs to be reproduced. Never written in clear text."""

    case: str
    failure: str
    request: str
    observed: str

    def as_json(self) -> dict[str, str]:
        return {"case": self.case, "failure": self.failure, "request": self.request, "observed": self.observed}


def build(*, probe: str, family: str, commit: str, seed: int, budget_seconds: int, elapsed_seconds: float, cases: int,
          health: dict[str, Any], failures: dict[str, int]) -> dict[str, Any]:
    """The report without `reproducers`, which `write` sets. The verdict is fail on any failure count, a node that is not
    alive after the run, or a control peer that was not kept."""
    unknown = set(failures) - set(FAILURE_CLASSES)
    if unknown:
        raise ValueError(f"unknown failure classes: {sorted(unknown)}")
    counts = {k: int(v) for k, v in failures.items() if v}
    failed = bool(counts) or not health.get("alive_after", False) or health.get("control_peer_kept") is False
    return {
        "probe": probe,
        "family": family,
        "commit": commit,
        "seed": seed,
        "budget_seconds": budget_seconds,
        "elapsed_seconds": round(elapsed_seconds, 1),
        "cases": cases,
        "health": health,
        "failures": counts,
        "verdict": "fail" if failed else "pass",
    }


def recipients(path: Path = RECIPIENTS) -> list[str]:
    """The age public keys listed one per line; `#` comments and blank lines are skipped."""
    if not path.is_file():
        return []
    keys = []
    for line in path.read_text().splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            keys.append(line)
    return keys


def write(report: dict[str, Any], out_dir: Path, reproducers: list[Reproducer],
          recipients_file: Path = RECIPIENTS) -> Path:
    """Write the report, and the encrypted bundle when there are reproducers and recipients. Returns the report path."""
    out_dir.mkdir(parents=True, exist_ok=True)
    report = dict(report)
    keys = recipients(recipients_file)
    if not reproducers:
        report["reproducers"] = "none"
    elif not keys:
        report["reproducers"] = "withheld"
    else:
        (out_dir / BUNDLE_NAME).write_bytes(encrypt(bundle(report, reproducers), keys))
        report["reproducers"] = "encrypted"
    validate(report)
    path = out_dir / REPORT_NAME
    path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    return path


def bundle(report: dict[str, Any], reproducers: list[Reproducer]) -> bytes:
    header = {k: report[k] for k in ("probe", "family", "commit", "seed")}
    return json.dumps({"report": header, "reproducers": [r.as_json() for r in reproducers]}, indent=2).encode()


def encrypt(plaintext: bytes, keys: list[str]) -> bytes:
    import pyrage  # imported here: validate and the CLI's validate need no native module

    parsed = []
    for key in keys:
        if not key.startswith("age1"):
            raise ValueError(f"not an age X25519 public key: {key[:12]}...")
        parsed.append(pyrage.x25519.Recipient.from_str(key))
    return pyrage.encrypt(plaintext, parsed)


def decrypt(ciphertext: bytes, identity_text: str) -> bytes:
    import pyrage

    identities = [pyrage.x25519.Identity.from_str(line.strip()) for line in identity_text.splitlines()
                  if line.strip().startswith("AGE-SECRET-KEY-")]
    if not identities:
        raise ValueError("no AGE-SECRET-KEY line in the identity file")
    return pyrage.decrypt(ciphertext, identities)


def show_findings() -> bool:
    """PROBE_SHOW_FINDINGS=1 prints findings in clear, for local triage only: refused (exit 2) under CI."""
    if os.environ.get("PROBE_SHOW_FINDINGS") != "1":
        return False
    if os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS"):
        raise SystemExit("PROBE_SHOW_FINDINGS=1 is refused when CI or GITHUB_ACTIONS is set: findings stay private")
    return True


def validate(report: dict[str, Any]) -> None:
    """Raise if the report does not match the contract."""
    import jsonschema

    jsonschema.validate(report, json.loads(SCHEMA.read_text()),
                        format_checker=jsonschema.Draft202012Validator.FORMAT_CHECKER)


def summary(root: Path) -> tuple[list[dict[str, Any]], str]:
    """Every probe-report.json under `root` (validated), and a Markdown table of their counts."""
    rows = []
    for path in sorted(root.rglob(REPORT_NAME)):
        rep = json.loads(path.read_text())
        validate(rep)
        rows.append({"name": str(path.parent.relative_to(root)) or ".", **rep})
    lines = ["| Probe | Family | Cases | Failures | Alive after | Heap after GC (MB) | Reproducers | Verdict |",
             "|-------|--------|------:|----------|:-----------:|-------------------:|-------------|---------|"]
    for r in rows:
        failures = ", ".join(f"{k} {v:,}" for k, v in sorted(r["failures"].items()) if v) or "none"
        heap = r["health"].get("heap_after_gc_mb")
        lines.append(f"| {r['name']} | {r['family']} | {r['cases']:,} | {failures} | "
                     f"{'yes' if r['health'].get('alive_after') else 'NO'} | {'' if heap is None else f'{heap:.0f}'} | "
                     f"{r['reproducers']} | {r['verdict']} |")
    return rows, "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("validate")
    v.add_argument("report", type=Path)
    d = sub.add_parser("decrypt")
    d.add_argument("--identity", type=Path, required=True)
    d.add_argument("bundle", type=Path)
    m = sub.add_parser("summary", help="a table of every report under DIR; exit 1 on a fail verdict or no report")
    m.add_argument("dir", type=Path)
    m.add_argument("--markdown", type=Path, help="also append the table to this file (a job summary)")
    a = ap.parse_args(argv)
    if a.cmd == "summary":
        rows, table = summary(a.dir)
        print(table, end="")
        if a.markdown:
            with a.markdown.open("a") as f:
                f.write(table)
        if not rows:
            print(f"no {REPORT_NAME} under {a.dir}", file=sys.stderr)
            return 1
        return 1 if any(r["verdict"] == "fail" for r in rows) else 0
    if a.cmd == "validate":
        validate(json.loads(a.report.read_text()))
        print(f"{a.report}: valid")
        return 0
    sys.stdout.buffer.write(decrypt(a.bundle.read_bytes(), a.identity.read_text()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
