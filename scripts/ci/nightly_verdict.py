#!/usr/bin/env python3
"""The nightly's one verdict (spec 037 User Story 1, B-946).

Reads the registry of suites (.github/nightly-suites.yml), the results of nightly.yml's own jobs (`toJSON(needs)`),
and, through the GitHub API, the runs of the other workflows the registry names. Writes:

  - a Markdown table, every suite with its result for the commit, then every exclusion with its reason;
  - verdict.json, which the next night reads to tell a suite red two nights running.

Exits 1 when a suite marked `gating` is not green, so the nightly run itself is red; 0 otherwise.

    nightly_verdict.py --registry R --needs-json J --sha S --repo O/N [--out DIR] [--previous FILE] [--reports DIR]

A suite with `report: <artifact>` (the probe cells, spec 037 S8) also shows the counts of the probe reports in that
artifact, under DIR/<artifact>/: never more than counts, which is all a report holds.

Lookups use `gh api`; `--offline` skips them (each such suite then reads `not looked up`). Standard library and
PyYAML only.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path

GREEN = {"success"}
# A suite that did not run because the night built nothing reads "skipped"; one the verdict could not find, "missing".
ICON = {"success": "✅", "failure": "❌", "cancelled": "⛔", "skipped": "⏭️", "missing": "❔", "timed_out": "⏱️"}


@dataclass
class Row:
    id: str
    name: str
    kind: str
    gating: bool
    result: str
    where: str = ""
    note: str = ""
    red_nights: int = 0
    extra: dict = field(default_factory=dict)

    @property
    def red(self) -> bool:
        if self.result in GREEN or self.result in ("skipped", "missing", "not looked up"):
            return False
        # Another workflow's run on staging is cancelled when a newer push queues behind it (ci.yml's concurrency):
        # superseded, not red. The nightly's own jobs are not superseded, so a cancelled one of them is red.
        return not (self.kind != "job" and self.result == "cancelled")


def gh_json(path: str) -> dict:
    out = subprocess.run(["gh", "api", path], check=True, capture_output=True, text=True).stdout
    return json.loads(out)


def lookup(repo: str, workflow: str, sha: str, event: str | None) -> tuple[str, str]:
    query = f"repos/{repo}/actions/workflows/{workflow}/runs?head_sha={sha}&per_page=20"
    if event:
        query += f"&event={event}"
    runs = gh_json(query).get("workflow_runs", [])
    if not runs:
        return "missing", ""
    run = runs[0]
    result = run.get("conclusion") or run.get("status") or "missing"
    return result, run.get("html_url", "")


def latest(repo: str, workflow: str) -> tuple[str, str, str]:
    runs = gh_json(f"repos/{repo}/actions/workflows/{workflow}/runs?branch=staging&status=completed&per_page=1")
    items = runs.get("workflow_runs", [])
    if not items:
        return "missing", "", ""
    run = items[0]
    return run.get("conclusion") or "missing", run.get("html_url", ""), (run.get("head_sha") or "")[:9]


def counts(reports: Path | None, artifact: str) -> str:
    """The probe reports (probe-report.json, counts only) in one artifact, summed: cases and each failure class."""
    paths = sorted((reports / artifact).rglob("probe-report.json")) if reports else []
    if not paths:
        return "no report"
    cases, failures = 0, {}
    for path in paths:
        rep = json.loads(path.read_text(encoding="utf-8"))
        cases += int(rep.get("cases", 0))
        for name, n in (rep.get("failures") or {}).items():
            failures[name] = failures.get(name, 0) + int(n)
    found = ", ".join(f"{name} {n:,}" for name, n in sorted(failures.items()) if n) or "no failure"
    return f"{len(paths)} report(s), {cases:,} cases; {found}"


def judge(registry: dict, needs: dict, sha: str, repo: str, offline: bool, previous: dict | None,
          reports: Path | None = None) -> list[Row]:
    before = {s["id"]: s for s in (previous or {}).get("suites", [])}
    rows: list[Row] = []
    for suite in registry.get("suites", []):
        kind = suite["kind"]
        row = Row(suite["id"], suite["name"], kind, bool(suite.get("gating")), "missing", note=suite.get("note", ""))
        if kind == "job":
            row.result = (needs.get(suite["job"]) or {}).get("result", "missing")
            row.where = f"nightly job `{suite['job']}`"
            if suite.get("report"):
                row.extra["counts"] = counts(reports, suite["report"])
                row.where += f"<br>{row.extra['counts']}"
        elif offline:
            row.result = "not looked up"
        elif kind == "lookup":
            row.result, url = lookup(repo, suite["workflow"], sha, suite.get("event"))
            row.where = f"[{suite['workflow']}]({url})" if url else f"`{suite['workflow']}` (no run on this commit)"
        elif kind == "latest":
            row.result, url, at = latest(repo, suite["workflow"])
            row.where = f"[{suite['workflow']}]({url}) at `{at}`" if url else f"`{suite['workflow']}`"
        else:
            raise ValueError(f"suite {suite['id']}: unknown kind {kind!r}")
        prior = before.get(row.id, {})
        row.red_nights = (int(prior.get("red_nights", 0)) + 1) if row.red else 0
        rows.append(row)
    return rows


def markdown(rows: list[Row], registry: dict, sha: str) -> str:
    lines = [
        f"## Nightly verdict for staging `{sha[:9]}`",
        "",
        "| Suite | Result | Where | Red nights | Gating |",
        "|-------|--------|-------|-----------:|:------:|",
    ]
    for r in rows:
        icon = ICON.get(r.result, "")
        lines.append(f"| {r.name} | {icon} {r.result} | {r.where} | {r.red_nights or ''} | {'yes' if r.gating else ''} |")
    lines += ["", "### Not in the nightly", "", "| Suite | Why |", "|-------|-----|"]
    for ex in registry.get("excluded", []):
        lines.append(f"| {ex['suite']} | {ex['reason']} |")
    streaks = [r for r in rows if r.red_nights >= 2]
    if streaks:
        lines += ["", "### Red two nights or more", ""]
        lines += [f"- **{r.name}**: red {r.red_nights} nights. It needs a backlog item (spec 037 FR-002)." for r in streaks]
    return "\n".join(lines) + "\n"


def validate(registry: dict) -> list[str]:
    problems = []
    seen = set()
    for s in registry.get("suites", []):
        for key in ("id", "name", "kind"):
            if key not in s:
                problems.append(f"suite {s}: no {key}")
        if s.get("id") in seen:
            problems.append(f"suite {s.get('id')}: listed twice")
        seen.add(s.get("id"))
        need = {"job": "job", "lookup": "workflow", "latest": "workflow"}.get(s.get("kind"))
        if need is None:
            problems.append(f"suite {s.get('id')}: unknown kind {s.get('kind')!r}")
        elif need not in s:
            problems.append(f"suite {s.get('id')}: kind {s['kind']} needs `{need}`")
    for ex in registry.get("excluded", []):
        if not ex.get("suite") or not ex.get("reason"):
            problems.append(f"exclusion {ex}: needs a suite and a reason")
    return problems


def main(argv: list[str]) -> int:
    import yaml  # the runner installs it; imported here so the self-test can load this module without it

    p = argparse.ArgumentParser()
    p.add_argument("--registry", required=True)
    p.add_argument("--needs-json", required=True)
    p.add_argument("--sha", required=True)
    p.add_argument("--repo", required=True)
    p.add_argument("--out", default=".")
    p.add_argument("--previous")
    p.add_argument("--offline", action="store_true")
    p.add_argument("--reports", help="downloaded probe-report-* artifacts, one directory each (spec 037 S8)")
    a = p.parse_args(argv)

    registry = yaml.safe_load(Path(a.registry).read_text(encoding="utf-8"))
    problems = validate(registry)
    if problems:
        for problem in problems:
            print(f"::error file={a.registry}::{problem}")
        return 1
    needs = json.loads(a.needs_json)
    previous = None
    if a.previous and Path(a.previous).exists():
        previous = json.loads(Path(a.previous).read_text(encoding="utf-8"))
    rows = judge(registry, needs, a.sha, a.repo, a.offline, previous, Path(a.reports) if a.reports else None)

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "verdict.md").write_text(markdown(rows, registry, a.sha), encoding="utf-8")
    (out / "verdict.json").write_text(
        json.dumps({"sha": a.sha, "suites": [r.__dict__ for r in rows]}, indent=2, default=str), encoding="utf-8"
    )
    print((out / "verdict.md").read_text(encoding="utf-8"))
    red = [r for r in rows if r.gating and r.result not in GREEN]
    for r in rows:
        if r.red:
            level = "error" if r.gating else "warning"
            print(f"::{level}::{r.name}: {r.result}" + (f" ({r.red_nights} nights running)" if r.red_nights > 1 else ""))
    return 1 if red else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
