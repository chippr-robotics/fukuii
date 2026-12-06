#!/usr/bin/env python3
"""Shared backlog CLI for the chippr-robotics projects (fukuii, fairwins): list, claim and update the items in
`backlog.yaml` on a project's tracker branch, and render a Markdown view of it (`render [--out DIR]`).

One copy, many projects. The trackers are PRIVATE: each project has its own branch (`tracker-fukuii`,
`tracker-fairwins`) in chippr-robotics/chippr-tf-modules, and the PROJECTS registry below says which. A clone of a
product repository reaches the branch through a git remote named `tracker`
(`git remote add tracker https://github.com/chippr-robotics/chippr-tf-modules.git`). So a claim needs no PR and no CI.
A write is compare-and-swap through `git push`: fetch the branch, check the item, commit, push. A rejected push means
someone else moved first, so the tool fetches again and re-checks, at most five times. It never force-pushes.

It never touches your checkout. It reads the branch with `git cat-file` and builds each commit with plumbing
(`hash-object`, `mktree`, `commit-tree`), so your working tree, index, HEAD and branches stay as they are. Only the
remote-tracking ref `<remote>/<tracker-branch>` moves.

Choose the project with `--project NAME`, or $BACKLOG_PROJECT, or let the tool infer it from the git remotes of the
clone (`--repo`) when exactly one project's repository is among them. A write refuses when $BACKLOG_PROJECT names a
different project than the clone's remotes do, unless `--project` was given. Per-project environment variables
($FUKUII_NODE, $FAIRWINS_TRACKER_BRANCH, ...) win over the generic $BACKLOG_NODE, $BACKLOG_AGENT and $BACKLOG_NOW;
the tracker remote and branch have no generic form.

Usage (set <PROJECT>_NODE once per host, e.g. FUKUII_NODE=fukuii-fc or FAIRWINS_NODE=fairwins-dev):

    backlog.py list [--status S] [--priority P] [--mine] [--all] [--sprint 2026-W49|current]
    backlog.py show B-012
    backlog.py add --title T --priority P2 --area sync [--size M] [--sprint 2026-W49] [--ref H4] [--issue 1683] [--note ...]
    backlog.py claim B-012 --agent forge [--branch fix/x] [--force]
    backlog.py heartbeat [B-012 ...]               (no id: every item you hold)
    backlog.py status B-012 in-progress
    backlog.py status B-012 review --pr 1750
    backlog.py status B-012 blocked --note "waits for #1747"
    backlog.py release B-012 [--reason "..."]
    backlog.py done B-012 [--pr 1750]
    backlog.py drop B-012 --reason "..."
    backlog.py prune [--before 2026-11-17] [--dry-run]  (closed items move to archive.yaml; ids stay taken)
    backlog.py priority B-012 P1 --reason "..."   (anyone: triage, not ownership)
    backlog.py sprint B-012 2026-W49|current --reason "..."  (anyone: commit to a sprint week; --clear removes it)
    backlog.py note B-012 --text "..."            (anyone: a dated note; status and claim unchanged)
    backlog.py render [--out DIR]                 (no --out: the page goes to stdout)
    backlog.py check [--file backlog.yaml [--archive-file archive.yaml]]

Other projects' items are referenced as `<project>:B-nnn` (e.g. `fukuii:B-596`). `refs` are checked: a known
project with a malformed id is an error, an unknown project prefix is only a warning from `check` (an older copy of
the tool must not block writes once a project is added). Notes are free text and are not checked.

Exit codes: 0 done; 1 error (git, network, an invalid backlog, no project chosen); 2 usage; 3 refused (another
holder, not the holder, or a transition the rules forbid). A refused claim prints who holds the item and since when.

Standard library plus PyYAML. Safe under `python3 -I`. Deterministic render (pass --now to pin the clock).
"""
from __future__ import annotations

import argparse
import datetime as dt
import html
import json
import math
import os
import random
import re
import subprocess
import sys
import time
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover - depends on the host
    sys.stderr.write("backlog.py needs PyYAML: install python3-yaml (apt) or run `pip install pyyaml`\n")
    sys.exit(1)

SCHEMA_VERSION = 1
FILE = "backlog.yaml"
ARCHIVE = "archive.yaml"  # closed items `prune` moved out of FILE; their ids stay taken
TRACKER_REPO = "chippr-robotics/chippr-tf-modules"  # private; every project's tracker branch lives here
TRACKER_URL = f"https://github.com/{TRACKER_REPO}.git"
DEFAULT_REMOTE = "tracker"  # the git remote name a product clone gives TRACKER_URL

# One entry per project. Add a project here (and a `tracker-<name>` branch in TRACKER_REPO) and nothing else changes.
#   tracker_branch  the branch of TRACKER_REPO that holds backlog.yaml and archive.yaml
#   repo            the product repository that issue and PR numbers (links.issues, links.prs) refer to
#   protocol        where the project documents its backlog protocol
#   header          comment block written at the top of backlog.yaml (keeps no other comments)
#   archive_header  the same for archive.yaml
#   page_dir        where `render` writes its page when --out is not given; None: the page goes to stdout.
#                   Nothing is published today (fukuii's public tracker page is retired; FairWins never had one).
PROJECTS = {
    "fukuii": {
        "tracker_branch": "tracker-fukuii",
        "repo": "chippr-robotics/fukuii",
        "protocol": ".claude/agent-protocols/backlog-tracker.md",
        "node_example": "fukuii-fc",
        "agent_example": "forge",
        "page_dir": None,
        "header": (
            "# fukuii shared backlog (schema version 1). Private: chippr-tf-modules@tracker-fukuii, no published page.\n"
            "# Change it with the shared backlog.py (chippr-tf-modules ways-of-working/tools/backlog): claim, status,\n"
            "# done, ... or the GitHub web UI on chippr-tf-modules@tracker-fukuii; the protocol is in the README.\n"
            "# Hand edits in the GitHub web UI are fine: keep the schema (backlog.py check), never delete or reuse an id\n"
            "# (drop the item instead; `backlog.py prune` moves closed items to archive.yaml). Comments other than this\n"
            "# header are not kept when the tool rewrites the file.\n"
        ),
        "archive_header": (
            "# fukuii shared backlog: closed items (done, dropped) that `backlog.py prune` moved out of backlog.yaml.\n"
            "# Their ids stay taken. The rendered view still counts them (scope, done, recently done). Do not hand-edit.\n"
        ),
    },
    "fairwins": {
        "tracker_branch": "tracker-fairwins",
        "repo": "chippr-robotics/fairwins-platform",
        "protocol": ".claude/skills/fairwins-backlog/SKILL.md",
        "node_example": "fairwins-dev",
        "agent_example": "keel",
        "page_dir": None,
        "header": (
            "# FairWins shared backlog (schema version 1). Private: chippr-tf-modules@tracker-fairwins, no published page.\n"
            "# Change it with the shared backlog.py (chippr-tf-modules ways-of-working/tools/backlog): claim, status,\n"
            "# done, ... or the GitHub web UI on chippr-tf-modules@tracker-fairwins; the protocol is in the README.\n"
            "# Hand edits in the GitHub web UI are fine: keep the schema (backlog.py check), never delete or reuse an id\n"
            "# (drop the item instead; `backlog.py prune` moves closed items to archive.yaml). Comments other than this\n"
            "# header are not kept when the tool rewrites the file.\n"
        ),
        "archive_header": (
            "# FairWins shared backlog: closed items (done, dropped) that `backlog.py prune` moved out of backlog.yaml.\n"
            "# Their ids stay taken. The rendered view still counts them (scope, done, recently done). Do not hand-edit.\n"
        ),
    },
}
# What a library caller gets from dump() before any project is chosen.
GENERIC = {
    "tracker_branch": "tracker", "repo": TRACKER_REPO, "protocol": "README.md", "node_example": "my-host",
    "agent_example": "main", "page_dir": None,
    "header": "# Shared backlog (schema version 1).\n# Hand edits are fine: keep the schema (backlog.py check), never delete or reuse an id.\n",
    "archive_header": "# Shared backlog: closed items that `backlog.py prune` moved out of backlog.yaml. Do not hand-edit.\n",
}
ACTIVE: str | None = None  # the project this run works on; set by select_project()


def project() -> dict:
    return PROJECTS[ACTIVE] if ACTIVE else GENERIC


def select_project(name: str | None) -> None:
    global ACTIVE
    if name is not None and name not in PROJECTS:
        raise BacklogError(f"unknown project {name!r}; known: {', '.join(PROJECTS)}")
    ACTIVE = name


def env_prefix(name: str | None = None) -> str:
    return re.sub(r"[^A-Za-z0-9]", "_", name or ACTIVE or "BACKLOG").upper()


def env_var(suffix: str) -> str:
    """The per-project variable for SUFFIX (FUKUII_NODE for NODE), or its generic name when no project is chosen."""
    return f"{env_prefix()}_{suffix}" if ACTIVE else f"BACKLOG_{suffix}"


def env_get(suffix: str, generic: str | bool | None = None) -> str | None:
    """<PROJECT>_SUFFIX if set and non-empty, else the generic fallback (BACKLOG_SUFFIX unless GENERIC names one;
    generic=False: none, the setting is per project only)."""
    if ACTIVE:
        v = os.environ.get(f"{env_prefix()}_{suffix}")
        if v:
            return v
    if generic is False:
        return None
    return os.environ.get(generic or f"BACKLOG_{suffix}") or None


def repo_url() -> str:
    return f"https://github.com/{project()['repo']}"  # issue/PR numbers in links refer here


def remote_setup(remote: str = DEFAULT_REMOTE) -> str:
    return f"git remote add {remote} {TRACKER_URL}"


MAX_TRIES = 5

STATUSES = ("open", "claimed", "in-progress", "review", "blocked", "done", "dropped")
HELD = ("claimed", "in-progress", "review")  # these need a claim
TERMINAL = ("done", "dropped")  # these carry `closed` and no claim
SET_STATUSES = ("claimed", "in-progress", "review", "blocked")  # what `status` may set
PRIORITIES = ("P0", "P1", "P2", "P3")
SIZES = ("S", "M", "L")
ITEM_KEYS = ("id", "title", "priority", "status", "area", "size", "sprint", "opened", "closed", "refs", "links", "depends_on",
             "claim", "notes")
REQUIRED = ("id", "title", "priority", "status", "area", "opened", "refs", "links")
LINK_KEYS = ("issues", "prs", "spec", "branch")
CLAIM_KEYS = ("by", "agent", "since", "heartbeat", "branch")
RECENT_DAYS = 14
CHART_DAYS = 366

ID_RE = re.compile(r"^B-(\d{3,})$")
LOCK_RE = re.compile(r"(?<![A-Za-z])lock(?![A-Za-z])")  # "cannot lock ref", "index.lock"; not "block", "locked"
XREF_RE = re.compile(r"^([a-z][a-z0-9-]*):(B-.*)$")  # <project>:B-nnn, an item of another project
WEEK_RE = re.compile(r"^(\d{4})-W(\d{2})$")  # an ISO week: the sprint an item is committed to
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
STAMP_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
ADVISORY_RE = re.compile(r"GHSA-[0-9a-z]{4}-", re.I)
# Push failures that mean "the branch moved under you": fetch, re-check and try again.
RETRYABLE = ("[rejected]", "fetch first", "non-fast-forward", "stale info", "cannot lock ref", "failed to lock",
             "failed to update ref", "incorrect old value")


class BacklogError(Exception):
    """Exit 1: git, network or an invalid backlog."""


class Refused(Exception):
    """Exit 3: the rules forbid this change (another holder, not the holder, a bad transition)."""


# ---------------------------------------------------------------------------------------------------------- time


def parse_stamp(s: str) -> dt.datetime:
    if not isinstance(s, str) or not STAMP_RE.match(s):
        raise BacklogError(f"not a UTC timestamp of the form YYYY-MM-DDTHH:MM:SSZ: {s!r}")
    return dt.datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=dt.timezone.utc)


def now_utc() -> dt.datetime:
    """The clock. <PROJECT>_BACKLOG_NOW (or BACKLOG_NOW) pins it (tests, reproducible renders)."""
    fixed = env_get("BACKLOG_NOW", "BACKLOG_NOW")
    if fixed:
        return parse_stamp(fixed)
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0)


def stamp(t: dt.datetime) -> str:
    return t.strftime("%Y-%m-%dT%H:%M:%SZ")


def fmt_age(td: dt.timedelta) -> str:
    mins = max(0, int(td.total_seconds() // 60))
    if mins < 60:
        return f"{mins} min"
    hours = mins // 60
    if hours < 48:
        return f"{hours} h"
    return f"{hours // 24} d {hours % 24} h"


def claim_state(claim: dict, expiry_hours: int, now: dt.datetime) -> tuple[bool, dt.timedelta]:
    """(expired, age since the last heartbeat). A claim expires when no heartbeat came within expiry_hours."""
    age = now - parse_stamp(claim["heartbeat"])
    return age > dt.timedelta(hours=expiry_hours), age


def describe_claim(claim: dict, expiry_hours: int, now: dt.datetime) -> str:
    expired, age = claim_state(claim, expiry_hours, now)
    s = (f"held by {claim['by']} ({claim['agent']}) since {claim['since']}, "
         f"last heartbeat {claim['heartbeat']} ({fmt_age(age)} ago)")
    if expired:
        return s + f"; the claim EXPIRED (no heartbeat within {expiry_hours} h)"
    return s + f"; it expires in {fmt_age(dt.timedelta(hours=expiry_hours) - age)}"


# ---------------------------------------------------------------------------------------------------------- YAML


class _Loader(yaml.SafeLoader):
    """SafeLoader that keeps dates and timestamps as strings and rejects duplicate keys."""

    def construct_mapping(self, node, deep=False):
        seen = set()
        for key_node, _ in node.value:
            key = self.construct_object(key_node, deep=True)
            try:
                dup = key in seen
            except TypeError:  # an unhashable key: SafeConstructor reports it
                continue
            if dup:
                raise yaml.constructor.ConstructorError(None, None, f"duplicate key {key!r}", key_node.start_mark)
            seen.add(key)
        return super().construct_mapping(node, deep=deep)


_Loader.yaml_implicit_resolvers = {
    ch: [r for r in rs if r[0] != "tag:yaml.org,2002:timestamp"]
    for ch, rs in yaml.SafeLoader.yaml_implicit_resolvers.items()
}


def parse(text: str, where: str = FILE) -> dict:
    try:
        doc = yaml.load(text, Loader=_Loader)
    except yaml.YAMLError as e:
        raise BacklogError(f"{where}: not valid YAML: {e}") from None
    if not isinstance(doc, dict):
        raise BacklogError(f"{where}: the top level must be a mapping (version, expiry_hours, items)")
    return doc


def _plain_ok(s: str, flow: bool) -> bool:
    if not s or s != s.strip() or any(c in s for c in "\n\r\t"):
        return False
    probe = f"[{s}]" if flow else f"k: {s}"
    try:
        back = yaml.load(probe, Loader=_Loader)
    except yaml.YAMLError:
        return False
    return back == ([s] if flow else {"k": s})


def _scalar(v, flow: bool = False) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, int):
        return str(v)
    if v is None:
        return "null"
    s = str(v)
    return s if _plain_ok(s, flow) else json.dumps(s, ensure_ascii=False)


def _flow_list(xs) -> str:
    return "[" + ", ".join(_scalar(x, flow=True) for x in xs) + "]"


def _text_field(key: str, s, pad: str) -> list[str]:
    """A string field; multi-line text becomes a literal block when that round-trips exactly."""
    if isinstance(s, str) and "\n" in s:
        lines = s.split("\n")
        if all(l and l == l.rstrip() and "\t" not in l and "\r" not in l for l in lines) and not lines[0].startswith(" "):
            block = [f"{pad}{key}: |-"] + [f"{pad}  {l}" for l in lines]
            try:
                if yaml.load("\n".join(x[len(pad):] for x in block), Loader=_Loader) == {key: s}:
                    return block
            except yaml.YAMLError:
                pass
    return [f"{pad}{key}: {_scalar(s)}"]


def _value_lines(key: str, v, pad: str) -> list[str]:
    if isinstance(v, list):
        return [f"{pad}{key}: {_flow_list(v)}"]
    if isinstance(v, dict):
        if not v:
            return [f"{pad}{key}: {{}}"]
        order = LINK_KEYS if key == "links" else CLAIM_KEYS if key == "claim" else ()
        keys = [k for k in order if k in v] + sorted(k for k in v if k not in order)
        out = [f"{pad}{key}:"]
        for k in keys:
            out += _value_lines(k, v[k], pad + "  ")
        return out
    return _text_field(key, v, pad)


def _item_lines(it: dict) -> list[str]:
    keys = [k for k in ITEM_KEYS if k in it] + sorted(k for k in it if k not in ITEM_KEYS)
    out = []
    for k in keys:
        out += _value_lines(k, it[k], "    ")
    if out:
        out[0] = "  - " + out[0][4:]
    return out


def dump(doc: dict) -> str:
    """The canonical text of a backlog. Fails loudly if it would not read back as the same document."""
    out = [project()["header"].rstrip("\n"), f"version: {_scalar(doc.get('version'))}",
           f"expiry_hours: {_scalar(doc.get('expiry_hours'))}"]
    items = doc.get("items") or []
    out.append("items:" if items else "items: []")
    for it in items:
        out += _item_lines(it)
    text = "\n".join(out) + "\n"
    if parse(text) != {"version": doc.get("version"), "expiry_hours": doc.get("expiry_hours"), "items": items}:
        raise BacklogError("internal error: the YAML writer does not round-trip this backlog; nothing was written")
    return text


def dump_archive(items: list[dict]) -> str:
    out = [project()["archive_header"].rstrip("\n"), f"version: {SCHEMA_VERSION}", "items:" if items else "items: []"]
    for it in items:
        out += _item_lines(it)
    text = "\n".join(out) + "\n"
    if parse(text, ARCHIVE) != {"version": SCHEMA_VERSION, "items": items}:
        raise BacklogError("internal error: the YAML writer does not round-trip the archive; nothing was written")
    return text


def parse_archive(text: str, where: str = ARCHIVE) -> list:
    doc = parse(text, where)
    if doc.get("version") != SCHEMA_VERSION or set(doc) - {"version", "items"} or not isinstance(doc.get("items"), list):
        raise BacklogError(f"{where}: must hold exactly version: {SCHEMA_VERSION} and an items list")
    return doc["items"]


# ---------------------------------------------------------------------------------------------------- validation


def _text(v) -> bool:
    return isinstance(v, str) and v.strip() != ""


def _date_ok(v) -> bool:
    if not (isinstance(v, str) and DATE_RE.match(v)):
        return False
    try:
        dt.date.fromisoformat(v)
        return True
    except ValueError:
        return False


def week_ok(v) -> bool:
    """An ISO week that exists: 2026-W49 yes, 2026-W54 no (2026 has 53 weeks at most), 2026-W00 no."""
    if not isinstance(v, str):
        return False
    m = WEEK_RE.match(v)
    if not m:
        return False
    try:
        dt.date.fromisocalendar(int(m.group(1)), int(m.group(2)), 1)
        return True
    except ValueError:
        return False


def iso_week(d: dt.datetime | dt.date) -> str:
    y, w, _ = d.isocalendar()
    return f"{y}-W{w:02d}"


def resolve_week(v: str) -> str:
    """`current` is the ISO week of now_utc() (the pinned clock applies); anything else must be a valid week."""
    if v == "current":
        return iso_week(now_utc())
    if not week_ok(v):
        raise BacklogError(f"not an ISO week YYYY-Www (or `current`): {v!r}")
    return v


def xref_problem(r: str) -> str | None:
    """A cross-project reference reads `<project>:B-nnn` (fukuii:B-596). Anything else in refs is free text; a ref
    that starts like a cross-project one must be well formed, so a typo (`fukuil:B-596`) is caught."""
    m = XREF_RE.match(r.strip())
    if not m:
        return None
    if m.group(1) not in PROJECTS:
        return None  # xref_warning: another copy of the tool may know a project this one does not
    if not ID_RE.match(m.group(2)):
        return f"ref {r!r}: an item id looks like B-001 (at least three digits)"
    return None


def xref_warning(r: str) -> str | None:
    m = XREF_RE.match(r.strip()) if isinstance(r, str) else None
    if m and m.group(1) not in PROJECTS:
        return f"ref {r!r}: unknown project {m.group(1)!r} (known: {', '.join(PROJECTS)})"
    return None


def warnings(doc: dict) -> list[str]:
    """What `check` reports without failing: refs that look cross-project but name a project this copy does not know."""
    out = []
    for it in (doc.get("items") or []) + (doc.get("archived") or []):
        if isinstance(it, dict) and isinstance(it.get("refs"), list):
            out += [f"{it.get('id', '?')}: {w}" for w in map(xref_warning, it["refs"]) if w]
    return out


def _strings(v):
    if isinstance(v, str):
        yield v
    elif isinstance(v, dict):
        for x in v.values():
            yield from _strings(x)
    elif isinstance(v, list):
        for x in v:
            yield from _strings(x)


def check_item(it: dict) -> list[str]:
    m = []
    for k in REQUIRED:
        if k not in it:
            m.append(f"missing required field `{k}`")
    unknown = [k for k in it if k not in ITEM_KEYS]
    if unknown:
        m.append(f"unknown fields {unknown} (allowed: {', '.join(ITEM_KEYS)})")
    if "id" in it and not (isinstance(it["id"], str) and ID_RE.match(it["id"])):
        m.append(f"id must look like B-001, got {it['id']!r}")
    if "title" in it:
        t = it["title"]
        if not (_text(t) and "\n" not in t):
            m.append("title must be a non-empty single-line string")
        elif len(t) > 160:
            m.append(f"title is {len(t)} characters; keep it under 160 (details go in the PR, issue or spec)")
    if "priority" in it and it["priority"] not in PRIORITIES:
        m.append(f"priority must be one of {', '.join(PRIORITIES)}, got {it['priority']!r}")
    st = it.get("status")
    if "status" in it and st not in STATUSES:
        m.append(f"status must be one of {', '.join(STATUSES)}, got {st!r}")
    if "area" in it and not _text(it["area"]):
        m.append("area must be a non-empty string")
    if "size" in it and it["size"] not in SIZES:
        m.append(f"size must be one of {', '.join(SIZES)}, got {it['size']!r}")
    if "sprint" in it and not week_ok(it["sprint"]):
        m.append(f"sprint must be an ISO week YYYY-Www (e.g. 2026-W49), got {it['sprint']!r}")
    for k in ("opened", "closed"):
        if k in it and not _date_ok(it[k]):
            m.append(f"{k} must be a date YYYY-MM-DD, got {it[k]!r}")
    if "refs" in it:
        if not (isinstance(it["refs"], list) and all(_text(r) for r in it["refs"])):
            m.append("refs must be a list of strings (old ids, other repos' refs such as tf-modules#21, "
                     "other projects' items as <project>:B-nnn)")
        else:
            m += [p for p in map(xref_problem, it["refs"]) if p]
    links = it.get("links")
    if "links" in it:
        if not isinstance(links, dict):
            m.append("links must be a mapping (issues, prs, spec, branch)")
        else:
            bad = [k for k in links if k not in LINK_KEYS]
            if bad:
                m.append(f"links: unknown keys {bad} (allowed: {', '.join(LINK_KEYS)})")
            for k in ("issues", "prs"):
                v = links.get(k, [])
                if not (isinstance(v, list) and all(isinstance(n, int) and not isinstance(n, bool) and n > 0 for n in v)):
                    m.append(f"links.{k} must be a list of issue or PR numbers")
            for k in ("spec", "branch"):
                if k in links and not _text(links[k]):
                    m.append(f"links.{k} must be a non-empty string")
            if _text(links.get("spec")) and "`" in links["spec"]:
                m.append("links.spec must not contain backticks (the rendered page wraps it in a code span)")
    if "depends_on" in it:
        d = it["depends_on"]
        if not (isinstance(d, list) and all(isinstance(x, str) and ID_RE.match(x) for x in d)):
            m.append("depends_on must be a list of item ids")
        elif it.get("id") in d:
            m.append("depends_on names the item itself")
    if "notes" in it:
        n = it["notes"]
        if not _text(n):
            m.append("notes must be a non-empty string")
        elif len(n.split("\n")) > 3:
            m.append("notes has more than 3 lines; details go in the PR, issue or spec")
    claim = it.get("claim")
    if st in HELD and "claim" not in it:
        m.append(f"status {st} needs a claim (by, agent, since, heartbeat)")
    if st in TERMINAL + ("open",) and "claim" in it:
        m.append(f"status {st} must not carry a claim")
    if "claim" in it:
        if not isinstance(claim, dict):
            m.append("claim must be a mapping (by, agent, since, heartbeat, branch)")
        else:
            bad = [k for k in claim if k not in CLAIM_KEYS]
            if bad:
                m.append(f"claim: unknown keys {bad} (allowed: {', '.join(CLAIM_KEYS)})")
            for k in ("by", "agent"):
                if not (isinstance(claim.get(k), str) and NAME_RE.match(claim[k])):
                    m.append(f"claim.{k} must be a name of letters, digits, '.', '_' or '-', got {claim.get(k)!r}")
            stamps_ok = True
            for k in ("since", "heartbeat"):
                if not (isinstance(claim.get(k), str) and STAMP_RE.match(claim[k])):
                    m.append(f"claim.{k} must be a UTC timestamp YYYY-MM-DDTHH:MM:SSZ, got {claim.get(k)!r}")
                    stamps_ok = False
            if stamps_ok and claim["heartbeat"] < claim["since"]:
                m.append("claim.heartbeat is earlier than claim.since")
            if "branch" in claim and not _text(claim["branch"]):
                m.append("claim.branch must be a non-empty string")
    if st in TERMINAL and "closed" not in it:
        m.append(f"a {st} item needs `closed` (the date)")
    if st in STATUSES and st not in TERMINAL and "closed" in it:
        m.append("only a done or dropped item has `closed`")
    if any(ADVISORY_RE.search(s) for s in _strings(it)):
        m.append("names a security advisory id: keep undisclosed security issues off the tracker")
    return m


def validate(doc: dict) -> list[str]:
    errs = []
    if doc.get("version") != SCHEMA_VERSION:
        errs.append(f"version must be {SCHEMA_VERSION}, got {doc.get('version')!r}")
    exp = doc.get("expiry_hours")
    if not (isinstance(exp, int) and not isinstance(exp, bool) and exp > 0):
        errs.append(f"expiry_hours must be a positive integer, got {exp!r}")
    extra = sorted(set(doc) - {"version", "expiry_hours", "items", "archived"})
    if extra:
        errs.append(f"unknown top-level keys {extra}")
    items = doc.get("items")
    if not isinstance(items, list):
        errs.append("items must be a list")
        return errs
    ids: dict[str, int] = {}
    for n, it in enumerate(items):
        if not isinstance(it, dict):
            errs.append(f"items[{n}]: must be a mapping")
            continue
        where = it["id"] if isinstance(it.get("id"), str) else f"items[{n}]"
        errs += [f"{where}: {msg}" for msg in check_item(it)]
        if isinstance(it.get("id"), str):
            if it["id"] in ids:
                errs.append(f"{it['id']}: duplicate id (items[{ids[it['id']]}] and items[{n}])")
            else:
                ids[it["id"]] = n
    archived = doc.get("archived") or []
    for n, it in enumerate(archived):
        where = it.get("id") if isinstance(it, dict) and isinstance(it.get("id"), str) else f"{ARCHIVE} items[{n}]"
        if not isinstance(it, dict):
            errs.append(f"{where}: must be a mapping")
            continue
        errs += [f"{where} ({ARCHIVE}): {msg}" for msg in check_item(it)]
        if it.get("status") not in TERMINAL:
            errs.append(f"{where} ({ARCHIVE}): only done or dropped items are archived, got {it.get('status')!r}")
        if isinstance(it.get("id"), str):
            if it["id"] in ids:
                errs.append(f"{it['id']}: duplicate id ({FILE} and {ARCHIVE}, or twice in {ARCHIVE})")
            else:
                ids[it["id"]] = -1
    for it in items:
        if isinstance(it, dict) and isinstance(it.get("depends_on"), list):
            for d in it["depends_on"]:
                if isinstance(d, str) and ID_RE.match(d) and d not in ids:
                    errs.append(f"{it.get('id')}: depends_on names an unknown item {d}")
    return errs


# ----------------------------------------------------------------------------------------------------------- git


class Git:
    def __init__(self, repo: str):
        self.repo = repo
        self.env = dict(os.environ, GIT_TERMINAL_PROMPT="0")

    def proc(self, *args: str, input: str | None = None, env: dict | None = None) -> subprocess.CompletedProcess:
        # bytes in and out: text mode would turn \n into \r\n on Windows
        r = subprocess.run(["git", "-C", self.repo, *args], input=None if input is None else input.encode("utf-8"),
                           capture_output=True, env=env or self.env)
        r.stdout = r.stdout.decode("utf-8", "replace")
        r.stderr = r.stderr.decode("utf-8", "replace")
        return r

    def run(self, *args: str, input: str | None = None, env: dict | None = None) -> str:
        r = self.proc(*args, input=input, env=env)
        if r.returncode != 0:
            raise BacklogError(f"git {' '.join(args[:2])} failed: {(r.stderr or r.stdout).strip()}")
        return r.stdout


REMOTE_URL_RE = re.compile(r"github\.com[:/]" + re.escape(TRACKER_REPO) + r"(\.git)?/?$", re.I)


class Tracker:
    def __init__(self, repo: str, remote: str, branch: str, check_url: bool = False):
        self.g = Git(repo)
        if self.g.proc("rev-parse", "--git-dir").returncode != 0:
            raise BacklogError(f"{repo} is not inside a git repository (use --repo)")
        self.remote, self.branch = remote, branch
        self.ref = f"refs/remotes/{remote}/{branch}"
        if self.g.proc("remote", "get-url", remote).returncode != 0:
            raise BacklogError(f"this clone has no `{remote}` remote. The tracker lives in the private repo "
                               f"{TRACKER_REPO}; add it once per clone:\n    {remote_setup(remote)}\n"
                               f"(or pass --remote / set {env_var('TRACKER_REMOTE')} to a remote that points at it)")
        # A remote the caller did not name (--remote, $<PROJECT>_TRACKER_REMOTE) must point at the tracker repo.
        self.url_problem = None
        url = (self.g.proc("config", "--get", f"remote.{remote}.url").stdout.strip()
               or self.g.proc("remote", "get-url", remote).stdout.strip())  # as configured, before any insteadOf
        if check_url and not REMOTE_URL_RE.search(url):
            self.url_problem = (f"remote `{remote}` is {url!r}, not {TRACKER_REPO}; the tracker lives there "
                                f"({remote_setup()}), or name the remote you mean with --remote")

    def fetch(self) -> None:
        err = ""
        for attempt in range(3):
            r = self.g.proc("fetch", "--quiet", "--no-tags", self.remote, f"+refs/heads/{self.branch}:{self.ref}")
            if r.returncode == 0:
                return
            err = (r.stderr or r.stdout).strip()
            if "couldn't find remote ref" in err:
                raise BacklogError(f"remote {self.remote} has no `{self.branch}` branch (see {project()['protocol']})")
            if not LOCK_RE.search(err):
                break
            time.sleep(0.2 * (attempt + 1))  # another process in this clone is fetching
        raise BacklogError(f"git fetch {self.remote} {self.branch} failed: {err}")

    def tip(self) -> str:
        r = self.g.proc("rev-parse", "--verify", "--quiet", f"{self.ref}^{{commit}}")
        if r.returncode != 0:
            raise BacklogError(f"no local copy of {self.ref}: run without --no-fetch")
        return r.stdout.strip()

    def text_at(self, rev: str) -> str:
        return self.g.run("cat-file", "blob", f"{rev}:{FILE}")

    def archive_at(self, rev: str) -> list | None:
        """The archived items at rev, or None when the branch has no archive yet."""
        if self.g.proc("cat-file", "-e", f"{rev}:{ARCHIVE}").returncode != 0:
            return None
        return parse_archive(self.g.run("cat-file", "blob", f"{rev}:{ARCHIVE}"), f"{self.ref}:{ARCHIVE}")

    def doc_at(self, rev: str, where: str | None = None) -> dict:
        doc = parse(self.text_at(rev), where or f"{self.ref}:{FILE}")
        archived = self.archive_at(rev)
        if archived is not None:
            doc["archived"] = archived
        return doc

    def read(self, fetch: bool) -> tuple[str, dict]:
        if fetch:
            try:
                self.fetch()
            except BacklogError as e:
                if self.g.proc("rev-parse", "--verify", "--quiet", self.ref).returncode != 0:
                    raise
                print(f"warning: {e}; showing the local copy {self.ref}", file=sys.stderr)
        tip = self.tip()
        return tip, self.doc_at(tip)

    def _identity_env(self, by: str) -> dict | None:
        """The configured identity if there is one; otherwise a synthetic one naming the node."""
        if self.g.proc("config", "user.email").stdout.strip() or (
                os.environ.get("GIT_AUTHOR_EMAIL") and os.environ.get("GIT_COMMITTER_EMAIL")):
            return None
        name, email = f"backlog ({by})", f"{by}@backlog.invalid"
        return dict(self.g.env, GIT_AUTHOR_NAME=name, GIT_AUTHOR_EMAIL=email, GIT_COMMITTER_NAME=name,
                    GIT_COMMITTER_EMAIL=email)

    def commit(self, base: str, text: str, message: str, by: str, archive: str | None = None) -> str:
        files = {FILE: text} if archive is None else {FILE: text, ARCHIVE: archive}
        blobs = {n: self.g.run("hash-object", "-w", "--stdin", input=t).strip() for n, t in files.items()}
        entries = [e for e in self.g.run("ls-tree", "-z", base).split("\0") if e]
        tree_in = []
        for e in entries:
            meta, name = e.split("\t", 1)
            tree_in.append(f"100644 blob {blobs.pop(name)}\t{name}" if name in blobs else e)
        tree_in += [f"100644 blob {b}\t{n}" for n, b in blobs.items()]
        tree = self.g.run("mktree", "-z", input="\0".join(tree_in) + "\0").strip()
        return self.g.run("commit-tree", tree, "-p", base, "-F", "-", input=message,
                          env=self._identity_env(by)).strip()

    def push(self, commit: str, base: str) -> bool:
        """True if the remote branch moved from base to commit; False if someone else moved it first."""
        r = self.g.proc("push", "--porcelain", self.remote, f"{commit}:refs/heads/{self.branch}")
        out = (r.stdout + "\n" + r.stderr).strip()
        if r.returncode == 0:
            # keep the remote-tracking ref current; if another process in this clone moved it, the next fetch wins
            self.g.proc("update-ref", self.ref, commit, base)
            return True
        if any(p in out for p in RETRYABLE):
            return False
        raise BacklogError(f"git push {self.remote} {self.branch} failed:\n{out}")

    def landed(self, commit: str) -> bool:
        """After a push that failed without a clear rejection: is COMMIT now the tip of the branch or an ancestor of
        it? The push may have reached the remote and only the answer been lost (a timeout)."""
        try:
            self.fetch()
            tip = self.tip()
        except BacklogError:
            return False
        return self.g.proc("merge-base", "--is-ancestor", commit, tip).returncode == 0

    def mutate(self, fn, by: str):
        """Compare-and-swap: fetch, check and change a fresh copy, commit, push; on a lost race start over."""
        if self.url_problem:
            raise BacklogError(f"refusing to write: {self.url_problem}")
        for attempt in range(1, MAX_TRIES + 1):
            self.fetch()
            base = self.tip()
            doc = self.doc_at(base, f"{self.remote}/{self.branch}:{FILE}")
            errs = validate(doc)
            if errs:
                raise BacklogError(f"{FILE} on {self.remote}/{self.branch} ({base[:9]}) is invalid; fix it first "
                                   "(backlog.py check):\n  " + "\n  ".join(errs))
            result = fn(doc)
            if result is None:
                return None
            message, summary = result
            errs = validate(doc)
            if errs:
                raise BacklogError("refusing to write an invalid backlog:\n  " + "\n  ".join(errs))
            archive = dump_archive(doc["archived"]) if "archived" in doc else None
            commit = self.commit(base, dump(doc), message, by, archive)
            try:
                pushed = self.push(commit, base)
            except BacklogError:
                if self.landed(commit):  # the push got through; running fn again would write the change twice
                    return summary
                raise
            if pushed:
                return summary
            if attempt < MAX_TRIES:
                time.sleep(min(2.0, 0.25 * 2 ** (attempt - 1)) * random.uniform(0.5, 1.5))
        raise BacklogError(f"gave up after {MAX_TRIES} tries: {self.remote}/{self.branch} kept moving under this write")


# ------------------------------------------------------------------------------------------------------ commands


def norm_id(s: str) -> str:
    m = re.match(r"^(?:[Bb]-)?(\d+)$", s.strip())
    if not m:
        raise BacklogError(f"not an item id: {s!r} (expected B-012)")
    return f"B-{int(m.group(1)):03d}"


def find(doc: dict, iid: str) -> dict:
    for it in doc["items"]:
        if it.get("id") == iid:
            return it
    if any(it.get("id") == iid for it in doc.get("archived") or []):
        raise Refused(f"{iid} is closed and archived ({ARCHIVE}); `show` prints it")
    raise BacklogError(f"no item {iid} in the backlog")


def add_note(it: dict, line: str) -> None:
    lines = it["notes"].split("\n") if it.get("notes") else []
    lines.append(" ".join(line.split()))
    it["notes"] = "\n".join(lines[-3:])


def add_pr(it: dict, pr: int | None) -> None:
    if pr:
        prs = it.setdefault("links", {}).setdefault("prs", [])
        if pr not in prs:
            prs.append(pr)


def need_by(a) -> str:
    if not a.by:
        raise BacklogError(f"who are you? pass --by NODE or set {env_var('NODE')} "
                           f"(e.g. {project()['node_example']}, dev-node, cloud-<name>)")
    if not NAME_RE.match(a.by):
        raise BacklogError(f"--by must be a name of letters, digits, '.', '_' or '-', got {a.by!r}")
    return a.by


def _guard_other(it: dict, by: str, expiry: int, now: dt.datetime, force: bool | None, verb: str) -> None:
    """Refuse when someone else holds a live claim; an expired one yields only to --force (None: no --force here)."""
    c = it.get("claim")
    if not c or c["by"] == by:
        return
    expired, _ = claim_state(c, expiry, now)
    if expired and force:
        return
    hint = ""
    if expired:
        hint = " It expired: pass --force." if force is not None else " It expired: `claim --force` takes it over."
    raise Refused(f"{it['id']} is {describe_claim(c, expiry, now)}. Only the holder can {verb} it.{hint}")


def cmd_claim(tr: Tracker, a) -> None:
    by, iid = need_by(a), norm_id(a.id)
    agent = a.agent or env_get("AGENT")
    if not agent or not NAME_RE.match(agent):
        raise BacklogError(f"claim needs --agent WHO ({project()['agent_example']}, main, a person's handle; "
                           f"or set {env_var('AGENT')})")

    def fn(doc):
        it, now, exp = find(doc, iid), now_utc(), doc["expiry_hours"]
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is {it['status']}; add a new item instead of reopening it")
        c = it.get("claim")
        if c and c["by"] == by:
            c["agent"], c["heartbeat"] = agent, stamp(now)
            if a.branch:
                c["branch"] = a.branch
            return f"tracker: claim {iid} by {by} ({agent}), refreshed", f"{iid} is already yours; claim refreshed"
        body = ""
        if c:
            expired, age = claim_state(c, exp, now)
            if not expired:
                raise Refused(f"{iid} is {describe_claim(c, exp, now)}. Pick another item or ask {c['by']} to release it.")
            if not a.force:
                raise Refused(f"{iid} is {describe_claim(c, exp, now)}. Re-run with --force to take it over.")
            body = (f"\n\nTook over an EXPIRED claim by {c['by']} ({c['agent']}): held since {c['since']}, last "
                    f"heartbeat {c['heartbeat']} ({fmt_age(age)} before this claim; expiry {exp} h).")
        it["claim"] = {"by": by, "agent": agent, "since": stamp(now), "heartbeat": stamp(now)}
        if a.branch:
            it["claim"]["branch"] = a.branch
        if it["status"] != "blocked":
            it["status"] = "claimed"
        subject = f"tracker: claim {iid} by {by} ({agent})" + (" [took over an expired claim]" if c else "")
        return subject + body, f"claimed {iid}: {it['title']}"

    print(tr.mutate(fn, by))


def cmd_heartbeat(tr: Tracker, a) -> None:
    by = need_by(a)
    ids = [norm_id(x) for x in a.ids]

    def fn(doc):
        now = now_utc()
        targets = [find(doc, i) for i in ids] if ids else [
            it for it in doc["items"] if (it.get("claim") or {}).get("by") == by]
        if not targets:
            return None
        for it in targets:
            c = it.get("claim")
            if not c or c["by"] != by:
                held = f": it is {describe_claim(c, doc['expiry_hours'], now)}" if c else ": it is not claimed"
                raise Refused(f"{it['id']} is not held by {by}{held}")
            c["heartbeat"] = stamp(now)
        names = ", ".join(it["id"] for it in targets)
        return f"tracker: heartbeat {names} by {by}", f"heartbeat {names}"

    print(tr.mutate(fn, by) or f"nothing is held by {by}")


def cmd_status(tr: Tracker, a) -> None:
    by, iid, st = need_by(a), norm_id(a.id), a.status
    if st == "blocked" and not a.note:
        raise Refused("blocked needs the reason: --note TEXT")

    def fn(doc):
        it, now, exp = find(doc, iid), now_utc(), doc["expiry_hours"]
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is {it['status']}")
        _guard_other(it, by, exp, now, None, "change the status of")
        c = it.get("claim")
        if not c and st != "blocked":
            raise Refused(f"{iid} is not claimed: claim it first (backlog.py claim {iid} --agent WHO)")
        if st == "review" and not (a.pr or (it.get("links") or {}).get("prs")):
            raise Refused("review needs the PR: --pr N")
        it["status"] = st
        if c:
            c["heartbeat"] = stamp(now)
        add_pr(it, a.pr)
        if a.note:
            add_note(it, f"{stamp(now)[:10]} {st}: {a.note}")
        pr = f" (#{a.pr})" if a.pr else ""
        return (f"tracker: {iid} {st}{pr} by {by}" + (f"\n\n{a.note}" if a.note else ""),
                f"{iid} is now {st}")

    print(tr.mutate(fn, by))


def cmd_release(tr: Tracker, a) -> None:
    by, iid = need_by(a), norm_id(a.id)

    def fn(doc):
        it, now, exp = find(doc, iid), now_utc(), doc["expiry_hours"]
        c = it.get("claim")
        if not c:
            raise Refused(f"{iid} is not claimed")
        _guard_other(it, by, exp, now, a.force, "release")
        del it["claim"]
        if it["status"] != "blocked":
            it["status"] = "open"
        who = by if c["by"] == by else f"{by} (expired claim of {c['by']})"
        if a.reason:
            add_note(it, f"{stamp(now)[:10]} released by {who}: {a.reason}")
        return (f"tracker: release {iid} by {who}" + (f"\n\n{a.reason}" if a.reason else ""),
                f"released {iid}")

    print(tr.mutate(fn, by))


def _close(tr: Tracker, a, status: str, reason: str | None) -> None:
    by, iid = need_by(a), norm_id(a.id)

    def fn(doc):
        it, now, exp = find(doc, iid), now_utc(), doc["expiry_hours"]
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is already {it['status']}")
        _guard_other(it, by, exp, now, a.force, "close")
        it.pop("claim", None)
        it["status"], it["closed"] = status, stamp(now)[:10]
        add_pr(it, getattr(a, "pr", None))
        if reason:
            add_note(it, f"{stamp(now)[:10]} {status}: {reason}")
        pr = f" (#{a.pr})" if getattr(a, "pr", None) else ""
        return (f"tracker: {status} {iid}{pr} by {by}" + (f"\n\n{reason}" if reason else ""), f"{iid} is {status}")

    print(tr.mutate(fn, by))


def cmd_done(tr: Tracker, a) -> None:
    _close(tr, a, "done", a.note)


def cmd_drop(tr: Tracker, a) -> None:
    _close(tr, a, "dropped", a.reason)


def cmd_prune(tr: Tracker, a) -> None:
    """Move closed items out of the working backlog into the archive. Ids stay taken; the page still counts them."""
    by = need_by(a)
    if a.before and not DATE_RE.match(a.before):
        raise BacklogError(f"--before must be a date YYYY-MM-DD, got {a.before!r}")

    def needed(items: list[dict], pool: list[dict]) -> set[str]:
        """Ids that `items` depend on, transitively through `pool`: every one must stay in backlog.yaml, because a
        backlog.py that predates the archive validates depends_on against backlog.yaml alone."""
        by_id = {i["id"]: i for i in pool}
        out, todo = set(), [d for i in items for d in i.get("depends_on") or []]
        while todo:
            d = todo.pop()
            if d not in out:
                out.add(d)
                todo += (by_id.get(d) or {}).get("depends_on") or []
        return out

    def pick(doc):
        live = [i for i in doc["items"] if i["status"] not in TERMINAL]
        keep = needed(live, doc["items"])
        return [i for i in doc["items"] if i["status"] in TERMINAL and i["id"] not in keep
                and (not a.before or str(i["closed"]) < a.before)]

    def restore(doc):
        """Bring back archived items that something in backlog.yaml depends on (archives made before this rule)."""
        keep = needed(doc["items"], doc["items"] + (doc.get("archived") or []))
        back = [i for i in doc.get("archived") or [] if i["id"] in keep]
        if back:
            doc["archived"] = [i for i in doc["archived"] if i["id"] not in keep]
            doc["items"] = sorted(doc["items"] + back, key=lambda i: int(ID_RE.match(i["id"]).group(1)))
        return back

    if a.dry_run:
        _, doc = tr.read(True)
        moved = pick(doc)
        for it in moved:
            print(f"{it['id']:6} {it['status']:8} {it['closed']}  {it['title'][:80]}")
        print(f"(dry run: {len(moved)} of {len(doc['items'])} items would move to {ARCHIVE})", file=sys.stderr)
        return

    def fn(doc):
        back = restore(doc)
        moved = pick(doc)
        if not moved and not back:
            return None
        if not moved:
            ids = " ".join(i["id"] for i in back)
            return (f"tracker: restore {len(back)} archived items a live item depends on, by {by}\n\n{ids}",
                    f"restored {len(back)} items to {FILE} (live items depend on them)")
        ids = {i["id"] for i in moved}
        doc["items"] = [i for i in doc["items"] if i["id"] not in ids]
        doc["archived"] = sorted((doc.get("archived") or []) + moved, key=lambda i: int(ID_RE.match(i["id"]).group(1)))
        cut = f" closed before {a.before}" if a.before else ""
        if back:
            cut += f"; restored {len(back)} that live items depend on"
        return (f"tracker: prune {len(moved)} closed items{cut} to {ARCHIVE} by {by}\n\n" + " ".join(sorted(ids)),
                f"moved {len(moved)} closed items to {ARCHIVE}; {len(doc['items'])} remain in {FILE}")

    print(tr.mutate(fn, by) or "nothing to prune")


def cmd_priority(tr: Tracker, a) -> None:
    """Re-triage an item. Priority is triage, not ownership: anyone may change it, claimed or not, and the claim and
    its heartbeat stay as they are. The reason is required, since a change moves the item between the burn-down's
    P0-P1 and P2-P3 lines and changes what others pick up; it goes into the item's notes and the commit message."""
    by, iid, new = need_by(a), norm_id(a.id), a.priority
    if not a.reason or not a.reason.strip():
        raise Refused("a priority change needs the reason: --reason TEXT")

    def fn(doc):
        it, now = find(doc, iid), now_utc()
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is {it['status']}")
        old = it["priority"]
        if old == new:
            return None
        it["priority"] = new
        add_note(it, f"{stamp(now)[:10]} priority {old}->{new} by {by}: {a.reason}")
        return f"tracker: {iid} priority {old} -> {new} by {by}\n\n{a.reason}", f"{iid} is now {new} (was {old})"

    print(tr.mutate(fn, by) or f"{iid} is already {new}")


def cmd_sprint(tr: Tracker, a) -> None:
    """Commit an item to a sprint (an ISO week), move it, or take it out. Like priority this is planning, not
    ownership: anyone may run it, the claim stays as it is, and the reason lands in the notes and the commit."""
    by, iid = need_by(a), norm_id(a.id)
    if not a.reason or not a.reason.strip():
        raise Refused("a sprint change needs the reason: --reason TEXT")
    if a.clear == bool(a.week):
        raise BacklogError("give a WEEK (2026-W49 or current) or --clear, not both or neither")
    new = None if a.clear else resolve_week(a.week)

    def fn(doc):
        it, now = find(doc, iid), now_utc()
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is {it['status']}")
        old = it.get("sprint")
        if old == new:
            return None
        if new is None:
            del it["sprint"]
        else:
            it["sprint"] = new
        add_note(it, f"{stamp(now)[:10]} sprint {old or 'unset'} -> {new or 'unset'} by {by}: {a.reason}")
        return (f"tracker: {iid} sprint {old or 'unset'} -> {new or 'unset'} by {by}\n\n{a.reason}",
                f"{iid} sprint is now {new or 'unset'} (was {old or 'unset'})")

    print(tr.mutate(fn, by) or f"{iid} sprint is already {new or 'unset'}")


def cmd_note(tr: Tracker, a) -> None:
    """Append a dated note to an item, claimed or not, without touching its status, priority or claim (B-123).
    `status --note` needs a held item, so a finding about an open one had nowhere to go but a new item. Like a
    priority change it is not ownership: anyone may note an item that is still live. Notes keep their last 3 lines."""
    by, iid = need_by(a), norm_id(a.id)
    text = " ".join((a.text or "").split())
    if not text:
        raise Refused("a note needs its text: --text TEXT")

    def fn(doc):
        it, now = find(doc, iid), now_utc()
        if it["status"] in TERMINAL:
            raise Refused(f"{iid} is {it['status']}; add a new item instead")
        add_note(it, f"{stamp(now)[:10]} note by {by}: {text}")
        return f"tracker: note {iid} by {by}\n\n{text}", f"noted {iid}"

    print(tr.mutate(fn, by))


def cmd_add(tr: Tracker, a) -> None:
    by = need_by(a)
    if a.opened and not _date_ok(a.opened):
        raise BacklogError(f"--opened must be a date YYYY-MM-DD, got {a.opened!r}")

    def fn(doc):
        nums = [int(ID_RE.match(i["id"]).group(1)) for i in doc["items"] + (doc.get("archived") or [])]
        iid = f"B-{max(nums, default=0) + 1:03d}"
        it = {"id": iid, "title": a.title, "priority": a.priority, "status": "open", "area": a.area}
        if a.size:
            it["size"] = a.size
        if a.sprint:
            it["sprint"] = resolve_week(a.sprint)
        it["opened"] = a.opened or stamp(now_utc())[:10]
        it["refs"] = a.ref or []
        links = {}
        if a.issue:
            links["issues"] = a.issue
        if a.pr:
            links["prs"] = a.pr
        if a.spec:
            links["spec"] = a.spec
        if a.branch:
            links["branch"] = a.branch
        it["links"] = links
        if a.depends_on:
            it["depends_on"] = [norm_id(x) for x in a.depends_on]
        if a.note:
            it["notes"] = a.note
        doc["items"].append(it)
        return f"tracker: add {iid} ({a.priority}, {a.area}) by {by}\n\n{a.title}", iid

    print(tr.mutate(fn, by))


def _holder(it: dict, exp: int, now: dt.datetime) -> str:
    c = it.get("claim")
    if not c:
        return "-"
    return f"{c['by']}/{c['agent']}" + (" STALE" if claim_state(c, exp, now)[0] else "")


def cmd_list(tr: Tracker, a) -> None:
    _, doc = tr.read(not a.no_fetch)
    now, exp = now_utc(), doc["expiry_hours"]
    rows = doc["items"] + (doc.get("archived") or [] if a.all or a.status else [])
    if a.status:
        rows = [i for i in rows if i.get("status") in a.status]
    elif not a.all:
        rows = [i for i in rows if i.get("status") not in TERMINAL]
    if a.priority:
        rows = [i for i in rows if i.get("priority") in a.priority]
    if a.mine:
        by = need_by(a)
        rows = [i for i in rows if (i.get("claim") or {}).get("by") == by]
    if a.sprint:
        week = resolve_week(a.sprint)
        rows = [i for i in rows if i.get("sprint") == week]
    rows = sorted(rows, key=lambda i: (str(i.get("priority")), str(i.get("id"))))
    for it in rows:
        title = it.get("title", "")
        title = title if len(title) <= 72 else title[:71] + "…"
        print(f"{it.get('id', '?'):6} {it.get('priority', '?'):3} {it.get('status', '?'):12} "
              f"{str(it.get('sprint', '-')):8} {str(it.get('area', ''))[:12]:12} {_holder(it, exp, now)[:24]:24} {title}")
    print(f"({len(rows)} items)", file=sys.stderr)


def cmd_show(tr: Tracker, a) -> None:
    _, doc = tr.read(not a.no_fetch)
    iid = norm_id(a.id)
    it = next((i for i in doc.get("archived") or [] if i.get("id") == iid), None) or find(doc, iid)
    print("\n".join(l[4:] for l in _item_lines(it)))
    if it.get("claim"):
        print(f"# {describe_claim(it['claim'], doc['expiry_hours'], now_utc())}")


def cmd_check(tr: Tracker | None, a) -> None:
    if a.file:
        raw = Path(a.file).read_bytes()
        if b"\r" in raw:
            raise BacklogError(f"{a.file}: has CR characters; use LF line endings")
        doc = parse(raw.decode("utf-8"), a.file)
        if a.archive_file:
            doc["archived"] = parse_archive(Path(a.archive_file).read_text(encoding="utf-8"), a.archive_file)
        where = a.file
    else:
        tip, doc = tr.read(not a.no_fetch)
        where = f"{tr.remote}/{tr.branch} ({tip[:9]})"
    errs = validate(doc)
    for e in errs:
        print(f"ERROR {e}", file=sys.stderr)
    for w in warnings(doc):
        print(f"WARN {w}", file=sys.stderr)
    if errs:
        raise BacklogError(f"{where}: {len(errs)} problem(s)")
    c = counts(doc)
    by_status = ", ".join(f"{s} {sum(i['status'] == s for i in doc['items'])}" for s in STATUSES)
    arch = f"; {len(doc['archived'])} archived" if doc.get("archived") else ""
    print(f"OK {where}: {len(doc['items'])} items ({by_status}){arch}; {c['open']} not done")


# -------------------------------------------------------------------------------------------------------- render


def counts(doc: dict) -> dict:
    items = [i for i in (doc.get("items") or []) + (doc.get("archived") or []) if isinstance(i, dict)]
    live = [i for i in items if i.get("status") not in TERMINAL]
    return {
        "open": len(live),
        "hi": sum(i.get("priority") in ("P0", "P1") for i in live),
        "lo": sum(i.get("priority") in ("P2", "P3") for i in live),
        "scope": sum(i.get("status") != "dropped" for i in items),
        "done": sum(i.get("status") == "done" for i in items),
    }


def history(tr: Tracker, tip: str) -> dict[str, dict]:
    """Counts at each UTC day's last commit of the tracker branch. A commit whose file does not parse is skipped."""
    last: dict[str, str] = {}
    for line in tr.g.run("log", "--first-parent", "--format=%H %ct", tip).splitlines():
        sha, ct = line.split()
        last.setdefault(dt.datetime.fromtimestamp(int(ct), dt.timezone.utc).strftime("%Y-%m-%d"), sha)  # newest first
    out = {}
    for d in sorted(last):
        try:
            out[d] = counts(tr.doc_at(last[d]))
        except BacklogError:
            continue
    return out


def daily(snaps: dict[str, dict], today: str) -> list[tuple[str, dict]]:
    """One row per day from the first snapshot to today; a day with no commit repeats the day before."""
    if not snaps:
        return []
    keys = sorted(snaps)
    d, end = dt.date.fromisoformat(keys[0]), max(dt.date.fromisoformat(keys[-1]), dt.date.fromisoformat(today))
    rows, cur = [], None
    while d <= end:
        cur = snaps.get(d.isoformat(), cur)
        rows.append((d.isoformat(), cur))
        d += dt.timedelta(days=1)
    return rows[-CHART_DAYS:]


MONTHS = ("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
SVG_W, PANEL_H, PAD_L, PAD_R, PAD_T, PAD_B = 720, 230, 48, 120, 52, 30
SVG_STYLE = (
    ".bt{--bt-ink:var(--md-default-fg-color--light,#52514e);--bt-muted:var(--md-default-fg-color--lighter,#898781);"
    "--bt-grid:var(--md-default-fg-color--lightest,#e1e0d9);--bt-surface:var(--md-default-bg-color,#fcfcfb);"
    "--bt-1:#2a78d6;--bt-2:#eb6834;--bt-3:#1baf7a}"
    "[data-md-color-scheme=slate] .bt{--bt-1:#3987e5;--bt-2:#d95926;--bt-3:#199e70}"
    "@media (prefers-color-scheme:dark){svg.bt:root{--bt-ink:#c3c2b7;--bt-muted:#898781;--bt-grid:#2c2c2a;"
    "--bt-surface:#1a1a19;--bt-1:#3987e5;--bt-2:#d95926;--bt-3:#199e70}}"
    ".bt .bg{fill:none}svg.bt:root .bg{fill:var(--bt-surface)}"
    ".bt text{font:12px system-ui,-apple-system,'Segoe UI',sans-serif;fill:var(--bt-ink)}"
    ".bt .t{font-size:14px;font-weight:600}.bt .ax{fill:var(--bt-muted);font-variant-numeric:tabular-nums}"
    ".bt .grid{stroke:var(--bt-grid);stroke-width:1}.bt .base{stroke:var(--bt-muted);stroke-width:1}"
    ".bt .ln{fill:none;stroke-width:2;stroke-linejoin:round;stroke-linecap:round}"
    ".bt .s0{stroke:var(--bt-ink)}.bt .s1{stroke:var(--bt-1)}.bt .s2{stroke:var(--bt-2)}.bt .s3{stroke:var(--bt-3)}"
    ".bt .f0{fill:var(--bt-ink)}.bt .f1{fill:var(--bt-1)}.bt .f2{fill:var(--bt-2)}.bt .f3{fill:var(--bt-3)}"
    ".bt .dash{stroke-dasharray:6 4}.bt .dot{stroke:var(--bt-surface);stroke-width:2}"
    ".bt .hit{fill:transparent}.bt .hit:hover{fill:var(--bt-grid);fill-opacity:.45}"
)


def _scale(vmax: int) -> tuple[int, int]:
    v = max(vmax, 1)
    for step in (1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500, 1000):
        if math.ceil(v / step) <= 5:
            return step, math.ceil(v / step) * step
    step = 10 ** math.ceil(math.log10(v / 5))
    return step, math.ceil(v / step) * step


def _f(x: float) -> str:
    return f"{x:.1f}".rstrip("0").rstrip(".")


def _panel(y0: int, title: str, rows, series, tip) -> list[str]:
    """One chart panel. series: (key, label, n, dashed); n picks the colour class (0 = neutral ink)."""
    x0, x1, top, bot = PAD_L, SVG_W - PAD_R, y0 + PAD_T, y0 + PANEL_H - PAD_B
    n = len(rows)
    step, ymax = _scale(max(r[k] for _, r in rows for k, *_ in series))
    X = (lambda i: x0 + (x1 - x0) * i / (n - 1)) if n > 1 else (lambda i: (x0 + x1) / 2)
    Y = lambda v: bot - (bot - top) * v / ymax  # noqa: E731
    out = [f'<text class="t" x="{x0}" y="{y0 + 18}">{html.escape(title)}</text>']
    lx = x0
    for k, label, c, dashed in series:  # legend: always present for two or more series
        out.append(f'<line class="ln s{c}{" dash" if dashed else ""}" x1="{lx}" y1="{y0 + 34}" x2="{lx + 18}" y2="{y0 + 34}"/>')
        out.append(f'<text x="{lx + 24}" y="{y0 + 38}">{html.escape(label)}</text>')
        lx += 24 + 7 * len(label) + 22
    for t in range(0, ymax + 1, step):
        cls = "base" if t == 0 else "grid"
        out.append(f'<line class="{cls}" x1="{x0}" y1="{_f(Y(t))}" x2="{x1}" y2="{_f(Y(t))}"/>')
        out.append(f'<text class="ax" x="{x0 - 8}" y="{_f(Y(t) + 4)}" text-anchor="end">{t}</text>')
    ticks = sorted({round(k * (n - 1) / 5) for k in range(6)}) if n > 6 else range(n)
    for i in ticks:
        d = rows[i][0]
        anchor = "start" if n > 1 and i == 0 else "end" if n > 1 and i == n - 1 else "middle"
        out.append(f'<text class="ax" x="{_f(X(i))}" y="{bot + 18}" text-anchor="{anchor}">'
                   f'{MONTHS[int(d[5:7]) - 1]} {int(d[8:10])}</text>')
    ends = []
    for k, label, c, dashed in series:
        if n > 1:
            pts = " ".join(f"{_f(X(i))},{_f(Y(r[k]))}" for i, (_, r) in enumerate(rows))
            out.append(f'<polyline class="ln s{c}{" dash" if dashed else ""}" points="{pts}"/>')
        last = rows[-1][1][k]
        out.append(f'<circle class="dot f{c}" cx="{_f(X(n - 1))}" cy="{_f(Y(last))}" r="4"/>')
        ends.append([Y(last), f"{label} {last}"])
    ends.sort(key=lambda e: e[0])  # direct labels at the right edge, pushed apart so they never overlap
    for j in range(1, len(ends)):
        ends[j][0] = max(ends[j][0], ends[j - 1][0] + 15)
    for yy, text in ends:  # beside the last point: the right edge, or the middle when there is one day
        out.append(f'<text x="{_f(X(n - 1) + 12)}" y="{_f(yy + 4)}">{html.escape(text)}</text>')
    w = (x1 - x0) / (n - 1) if n > 1 else (x1 - x0)
    for i, (d, r) in enumerate(rows):  # hover layer: one column per day with a native tooltip
        left, right = max(x0, X(i) - w / 2), min(x1, X(i) + w / 2)
        out.append(f'<rect class="hit" x="{_f(left)}" y="{top}" width="{_f(right - left)}" height="{bot - top}">'
                   f'<title>{html.escape(tip(d, r))}</title></rect>')
    return out


def burndown_svg(rows: list[tuple[str, dict]]) -> str:
    h = 2 * PANEL_H + 10
    if rows:
        latest = rows[-1][1]
        desc = (f"Backlog items not done, per day from {rows[0][0]} to {rows[-1][0]}; latest {latest['open']} not "
                f"done (P0-P1 {latest['hi']}, P2-P3 {latest['lo']}), scope {latest['scope']}, done {latest['done']}.")
    else:
        desc = "No tracker history yet."
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" class="bt" viewBox="0 0 {SVG_W} {h}" width="100%" '
           f'style="max-width:{SVG_W}px" role="img" aria-labelledby="bt-title bt-desc">',
           '<title id="bt-title">Backlog burn-down and burn-up</title>',
           f'<desc id="bt-desc">{html.escape(desc)}</desc>',
           f"<style>{SVG_STYLE}</style>",
           f'<rect class="bg" width="{SVG_W}" height="{h}" rx="6"/>']
    if rows:
        out += _panel(0, "Burn-down: items not done", rows,
                      [("open", "Total", 0, False), ("hi", "P0–P1", 1, False), ("lo", "P2–P3", 2, False)],
                      lambda d, r: f"{d}: {r['open']} not done (P0–P1 {r['hi']}, P2–P3 {r['lo']})")
        out += _panel(PANEL_H + 10, "Burn-up: scope and done", rows,
                      [("scope", "Scope", 0, True), ("done", "Done", 3, False)],
                      lambda d, r: f"{d}: scope {r['scope']} (items not dropped), done {r['done']}")
    else:
        out.append(f'<text x="{PAD_L}" y="40">No tracker history yet.</text>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


_ENT = {"\\": "&#92;", "`": "&#96;", "*": "&#42;", "_": "&#95;", "[": "&#91;", "]": "&#93;", "|": "&#124;",
        "~": "&#126;", "^": "&#94;", "=": "&#61;", "{": "&#123;", "}": "&#125;", ":": "&#58;"}


def _esc(s: str) -> str:
    return "".join(_ENT.get(ch, ch) for ch in html.escape(s, quote=False))


def md(s) -> str:
    """Item text for a Markdown table cell: `code spans` stay code, everything else is literal."""
    s = " ".join(str(s).split())
    parts = s.split("`")
    if len(parts) % 2 == 0:  # an unpaired backtick: all literal
        return _esc(s)
    return "".join(f"`{p}`" if i % 2 else _esc(p) for i, p in enumerate(parts))


def _links(it: dict, repo: str, with_spec: bool = True) -> str:
    links = it.get("links") or {}
    out = [f"[#{n}]({repo}/issues/{n})" for n in links.get("issues", [])]
    out += [f"[PR #{n}]({repo}/pull/{n})" for n in links.get("prs", [])]
    if with_spec and links.get("spec"):
        out.append(f"`{links['spec']}`")
    if it.get("depends_on"):
        out.append("after " + ", ".join(it["depends_on"]))
    return ", ".join(out) or "–"


def _prs(it: dict, repo: str) -> str:
    return ", ".join(f"[#{n}]({repo}/pull/{n})" for n in (it.get("links") or {}).get("prs", [])) or "–"


def _short(ts: str) -> str:
    return ts[:10] + " " + ts[11:16] + "Z"


def render_page(doc: dict, rows, svg: str, now: dt.datetime, source: str, repo: str,
                tracker_branch: str | None = None) -> str:
    tracker_branch = tracker_branch or project()["tracker_branch"]
    items, exp = doc["items"], doc["expiry_hours"]
    today = now.date()
    by_pid = lambda i: (i["priority"], i["id"])  # noqa: E731
    live = [i for i in items if i["status"] not in TERMINAL]
    claimed = sorted((i for i in items if i.get("claim")), key=lambda i: (i["claim"]["since"], i["id"]))
    stale = [i for i in claimed if claim_state(i["claim"], exp, now)[0]]
    closed = items + (doc.get("archived") or [])
    recent = sorted((i for i in closed if i["status"] == "done"
                     and (today - dt.date.fromisoformat(i["closed"])).days <= RECENT_DAYS),
                    key=lambda i: (i["closed"], i["id"]), reverse=True)
    dropped_recent = sum(1 for i in closed if i["status"] == "dropped"
                         and (today - dt.date.fromisoformat(i["closed"])).days <= RECENT_DAYS)
    L = [
        "<!-- Generated by backlog.py render from backlog.yaml on "
        f"{TRACKER_REPO}@{tracker_branch}. A private view: do not publish or commit it. -->",
        "",
        "# Tracker",
        "",
        "The shared backlog: every piece of engineering work that is open, who holds it, and its state "
        f"({project()['protocol']}). " + source + f" Rendered {_short(stamp(now))}.",
        "",
        f"**{len(live)} not done**: {sum(i['status'] in HELD for i in live)} held "
        f"({len(stale)} stale), {sum(i['status'] == 'blocked' for i in live)} blocked, "
        f"{sum(i['status'] == 'open' for i in live)} open and unclaimed. "
        f"**{len(recent)} done** in the last {RECENT_DAYS} days. {len(closed)} items in all"
        + (f", {len(closed) - len(items)} of them closed and archived." if len(closed) > len(items) else "."),
        "",
        "| Status | P0 | P1 | P2 | P3 | Total |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for s in STATUSES:
        row = [sum(1 for i in items if i["status"] == s and i["priority"] == p) for p in PRIORITIES]
        L.append(f"| {s} | " + " | ".join(str(v) for v in row) + f" | {sum(row)} |")
    row = [sum(1 for i in live if i["priority"] == p) for p in PRIORITIES]
    L.append("| **not done** | " + " | ".join(f"**{v}**" for v in row) + f" | **{sum(row)}** |")
    week = iso_week(now)
    committed = sorted((i for i in closed if i.get("sprint") == week), key=by_pid)
    done_n = sum(1 for i in committed if i["status"] == "done")
    L += ["", f"## This sprint ({week})", ""]
    if committed:
        L += [f"**{done_n} of {len(committed)} committed items done.**", "",
              "| Item | Pri | Status | Title | Holder | PRs |", "| --- | --- | --- | --- | --- | --- |"]
        L += [f"| {i['id']} | {i['priority']} | {i['status']} | {md(i['title'])} | "
              f"{md(i['claim']['by']) if i.get('claim') else '–'} | {_prs(i, repo)} |" for i in committed]
    else:
        L.append("Nothing is committed to this sprint.")
    L += ["", "## Burn-down", "", '<div class="tracker-chart">', svg.rstrip("\n"), "</div>", ""]
    if rows:
        L += [f"Counted at each day's last commit of the `{tracker_branch}` branch (UTC). [Chart as SVG](burndown.svg).", "",
              '??? note "Daily counts"', "",
              "    | Day | Not done | P0–P1 | P2–P3 | Scope | Done |",
              "    | --- | ---: | ---: | ---: | ---: | ---: |"]
        L += [f"    | {d} | {r['open']} | {r['hi']} | {r['lo']} | {r['scope']} | {r['done']} |"
              for d, r in reversed(rows)]
        L.append("")
    L += ["## Claimed now", ""]
    if claimed:
        L += ["| Item | Pri | Status | Title | Holder | Agent | Since | Heartbeat | Branch | PRs |",
              "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
        for i in claimed:
            c = i["claim"]
            expired, age = claim_state(c, exp, now)
            beat = f"{fmt_age(age)} ago" + (" :warning: **STALE**" if expired else "")
            branch = c.get("branch") or (i.get("links") or {}).get("branch")
            L.append(f"| {i['id']} | {i['priority']} | {i['status']} | {md(i['title'])} | {md(c['by'])} | "
                     f"{md(c['agent'])} | {_short(c['since'])} | {beat} | {md(f'`{branch}`') if branch else '–'} | "
                     f"{_prs(i, repo)} |")
        L += ["", f"A claim is **STALE** when no heartbeat came within {exp} h; another holder may then take it "
                  "over with `claim --force`.", ""]
    else:
        L += ["Nothing is claimed.", ""]
    review = sorted((i for i in items if i["status"] == "review"), key=by_pid)
    L += ["## In review", ""]
    if review:
        L += ["| Item | Pri | Title | Holder | PRs |", "| --- | --- | --- | --- | --- |"]
        L += [f"| {i['id']} | {i['priority']} | {md(i['title'])} | {md(i['claim']['by'])} | {_prs(i, repo)} |"
              for i in review]
    else:
        L.append("Nothing is in review.")
    L.append("")
    blocked = sorted((i for i in items if i["status"] == "blocked"), key=by_pid)
    if blocked:
        L += ["## Blocked", "", "| Item | Pri | Title | Holder | Why (latest note) |",
              "| --- | --- | --- | --- | --- |"]
        L += [f"| {i['id']} | {i['priority']} | {md(i['title'])} | "
              f"{md(i['claim']['by']) if i.get('claim') else '–'} | "
              f"{md(i['notes'].split(chr(10))[-1]) if i.get('notes') else '–'} |" for i in blocked]
        L.append("")
    L += ["## Open, by priority", "", "Unclaimed items. Claim one before you start it.", ""]
    for p in PRIORITIES:
        ps = sorted((i for i in items if i["status"] == "open" and i["priority"] == p), key=by_pid)
        L += [f"### {p} ({len(ps)})", ""]
        if ps:
            L += ["| Item | Title | Area | Size | Sprint | Links | Refs |",
                  "| --- | --- | --- | --- | --- | --- | --- |"]
            L += [f"| {i['id']} | {md(i['title'])} | {md(i['area'])} | {i.get('size', '–')} | "
                  f"{i.get('sprint', '–')} | {_links(i, repo)} | "
                  f"{md(', '.join(i['refs'])) if i['refs'] else '–'} |" for i in ps]
        else:
            L.append("None.")
        L.append("")
    L += [f"## Recently done ({RECENT_DAYS} days)", ""]
    if recent:
        L += ["| Item | Pri | Title | Closed | PRs |", "| --- | --- | --- | --- | --- |"]
        L += [f"| {i['id']} | {i['priority']} | {md(i['title'])} | {i['closed']} | {_prs(i, repo)} |"
              for i in recent]
    else:
        L.append("Nothing closed as done yet.")
    if dropped_recent:
        L += ["", f"{dropped_recent} item(s) were dropped in the same period."]
    L += [
        "",
        "## How to claim",
        "",
        '!!! tip "Claim before you start"',
        "",
        f"    The protocol is `{project()['protocol']}` in the repository. Set your node name once per host, then claim, keep",
        "    the status current, and close the item when its PR merges:",
        "",
        "    ```bash",
        f"    export {env_var('NODE')}={project()['node_example']}     # or dev-node, cloud-<name>",
        f"    python3 -I backlog.py --project {ACTIVE or 'NAME'} list",
        f"    python3 -I backlog.py claim B-012 --agent {project()['agent_example']} --branch fix/my-branch",
        "    python3 -I backlog.py status B-012 review --pr 1750",
        "    python3 -I backlog.py done B-012 --pr 1750",
        "    ```",
        "",
        "    A rejected push means someone moved first: the CLI fetches, re-checks and retries. A PR body names",
        "    its item with a `Backlog: B-012` line. People may also edit "
        f"[`backlog.yaml`](https://github.com/{TRACKER_REPO}/edit/{tracker_branch}/backlog.yaml) "
        "in the GitHub web UI.",
        "",
    ]
    return "\n".join(L)


def cmd_render(tr: Tracker | None, a) -> None:
    now = parse_stamp(a.now) if a.now else now_utc()
    repo = a.repo_url.rstrip("/")
    if a.file:
        raw = Path(a.file).read_text(encoding="utf-8")
        doc = parse(raw, a.file)
        snaps = {stamp(now)[:10]: counts(doc)}
        source = f"Source: `{Path(a.file).name}` (a local file, no history)."
    else:
        tip, doc = tr.read(not a.no_fetch)
        snaps = history(tr, tip)
        when = tr.g.run("log", "-1", "--format=%ct", tip).strip()
        when = stamp(dt.datetime.fromtimestamp(int(when), dt.timezone.utc))
        home = f"https://github.com/{TRACKER_REPO}"  # the branch lives in the tracker repo, not in the product repo
        source = (f"Source: `backlog.yaml` on the [`{tr.branch}` branch]({home}/tree/{tr.branch}) at "
                  f"[`{tip[:9]}`]({home}/commit/{tip}) ({_short(when)}).")
    errs = validate(doc)
    if errs:
        raise BacklogError("the backlog is invalid, nothing rendered:\n  " + "\n  ".join(errs))
    rows = daily(snaps, stamp(now)[:10])
    svg = burndown_svg(rows)
    page = render_page(doc, rows, svg, now, source, repo, tr.branch if tr else None)
    target = a.out or project()["page_dir"]
    if not target:  # nothing is published: the caller reads the page, or redirects it
        sys.stdout.write(page)
        return
    out = Path(target)
    out.mkdir(parents=True, exist_ok=True)
    for name, text in (("burndown.svg", svg), ("index.md", page)):  # both built in memory first: no half render
        with open(out / name, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
    print(f"rendered {out / 'index.md'} and {out / 'burndown.svg'}: {len(doc['items'])} items, {len(rows)} days")


# ----------------------------------------------------------------------------------------------------------- CLI


def build_parser() -> argparse.ArgumentParser:
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--project", dest="project", default=argparse.SUPPRESS,
                        help=f"which backlog: {', '.join(PROJECTS)} (default: $BACKLOG_PROJECT, or the project whose "
                             "repository is a git remote of --repo)")
    common.add_argument("--repo", default=".", help="a directory inside the product clone (default: .)")
    common.add_argument("--remote", help=f"the git remote for {TRACKER_REPO} (default: $<PROJECT>_TRACKER_REMOTE "
                                         f"or {DEFAULT_REMOTE}, which must then point at {TRACKER_REPO} to write)")
    common.add_argument("--tracker-branch", help="the tracker branch (default: $<PROJECT>_TRACKER_BRANCH "
                                                 "or tracker-<project>)")
    common.add_argument("--by", help="your host: fukuii-fc, fairwins-dev, dev-node, cloud-<name> "
                                     "(default: $<PROJECT>_NODE or $BACKLOG_NODE)")
    reader = argparse.ArgumentParser(add_help=False)
    reader.add_argument("--no-fetch", action="store_true", help="use the local copy of the tracker branch")

    p = argparse.ArgumentParser(prog="backlog.py", description=__doc__.split("\n\n")[0],
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--project", dest="project_top", metavar="NAME", help=argparse.SUPPRESS)
    sub = p.add_subparsers(dest="cmd", required=True, metavar="COMMAND")

    s = sub.add_parser("list", parents=[common, reader], help="list items (not done or dropped unless --all/--status)")
    s.add_argument("--status", action="append", choices=STATUSES)
    s.add_argument("--priority", action="append", choices=PRIORITIES)
    s.add_argument("--mine", action="store_true", help="only items held by --by / $<PROJECT>_NODE")
    s.add_argument("--all", action="store_true", help="include done and dropped items")
    s.add_argument("--sprint", help="only items committed to this ISO week (2026-W49) or `current`")
    s.set_defaults(fn=cmd_list)

    s = sub.add_parser("show", parents=[common, reader], help="show one item")
    s.add_argument("id")
    s.set_defaults(fn=cmd_show)

    s = sub.add_parser("add", parents=[common], help="add an item (assigns the next id)")
    s.add_argument("--title", required=True)
    s.add_argument("--priority", required=True, choices=PRIORITIES)
    s.add_argument("--area", required=True, help="e.g. contracts, frontend, gateway, infra, release, docs, ops")
    s.add_argument("--size", choices=SIZES)
    s.add_argument("--sprint", help="commit it to an ISO week (2026-W49) or `current`")
    s.add_argument("--ref", action="append", help="an old id or another repo's ref (tf-modules#21); repeatable")
    s.add_argument("--issue", action="append", type=int)
    s.add_argument("--pr", action="append", type=int)
    s.add_argument("--spec", help="e.g. specs/109-token-news")
    s.add_argument("--branch")
    s.add_argument("--depends-on", action="append")
    s.add_argument("--note", help="at most 3 lines; no secrets")
    s.add_argument("--opened", help="YYYY-MM-DD (default: today)")
    s.set_defaults(fn=cmd_add)

    s = sub.add_parser("claim", parents=[common], help="claim an item before you start it")
    s.add_argument("id")
    s.add_argument("--agent", help="who works it: forge, keel, main, a person (default: $<PROJECT>_AGENT or $BACKLOG_AGENT)")
    s.add_argument("--branch", help="the work branch")
    s.add_argument("--force", action="store_true", help="take over an EXPIRED claim (never a live one)")
    s.set_defaults(fn=cmd_claim)

    s = sub.add_parser("heartbeat", parents=[common], help="refresh your claims (no id: all of yours)")
    s.add_argument("ids", nargs="*")
    s.set_defaults(fn=cmd_heartbeat)

    s = sub.add_parser("status", parents=[common], help="set claimed, in-progress, review (--pr) or blocked (--note)")
    s.add_argument("id")
    s.add_argument("status", choices=SET_STATUSES)
    s.add_argument("--pr", type=int)
    s.add_argument("--note")
    s.set_defaults(fn=cmd_status)

    s = sub.add_parser("release", parents=[common], help="give an item back (open again)")
    s.add_argument("id")
    s.add_argument("--reason")
    s.add_argument("--force", action="store_true", help="release someone else's EXPIRED claim")
    s.set_defaults(fn=cmd_release)

    s = sub.add_parser("done", parents=[common], help="close an item as done (its PR merged)")
    s.add_argument("id")
    s.add_argument("--pr", type=int)
    s.add_argument("--note")
    s.add_argument("--force", action="store_true", help="close over someone else's EXPIRED claim")
    s.set_defaults(fn=cmd_done)

    s = sub.add_parser("drop", parents=[common], help="close an item as dropped")
    s.add_argument("id")
    s.add_argument("--reason", required=True)
    s.add_argument("--force", action="store_true", help="drop over someone else's EXPIRED claim")
    s.set_defaults(fn=cmd_drop)

    s = sub.add_parser("prune", parents=[common], help=f"move done and dropped items to {ARCHIVE} (ids stay taken)")
    s.add_argument("--before", help="only items closed before YYYY-MM-DD (default: every closed item)")
    s.add_argument("--dry-run", action="store_true", help="list what would move; write nothing")
    s.set_defaults(fn=cmd_prune)

    s = sub.add_parser("priority", parents=[common], help="change an item's priority (anyone; --reason required)")
    s.add_argument("id")
    s.add_argument("priority", choices=PRIORITIES)
    s.add_argument("--reason", required=True, help="why; recorded in the item's notes and the commit")
    s.set_defaults(fn=cmd_priority)

    s = sub.add_parser("sprint", parents=[common], help="commit an item to a sprint week (anyone; --reason required)")
    s.add_argument("id")
    s.add_argument("week", nargs="?", help="an ISO week (2026-W49) or `current`")
    s.add_argument("--clear", action="store_true", help="take the item out of its sprint")
    s.add_argument("--reason", required=True, help="why; recorded in the item's notes and the commit")
    s.set_defaults(fn=cmd_sprint)

    s = sub.add_parser("note", parents=[common], help="append a dated note (anyone; status and claim unchanged)")
    s.add_argument("id")
    s.add_argument("--text", required=True, help="one line; the notes keep their last 3 lines; no secrets")
    s.set_defaults(fn=cmd_note)

    s = sub.add_parser("render", parents=[common, reader], help="write the Tracker page (--out DIR: index.md, burndown.svg; default: stdout)")
    s.add_argument("--out", help="write index.md and burndown.svg here (default: the page on stdout)")
    s.add_argument("--file", help="render a local backlog.yaml instead of the branch (no history)")
    s.add_argument("--now", help="pin the clock, YYYY-MM-DDTHH:MM:SSZ (default: now)")
    s.add_argument("--repo-url", help="what issue and PR links point at (default: the project's product repository)")
    s.set_defaults(fn=cmd_render)

    s = sub.add_parser("check", parents=[common, reader], help="validate the schema (the branch, or --file)")
    s.add_argument("--file")
    s.add_argument("--archive-file", help=f"with --file: the {ARCHIVE} to check with it")
    s.set_defaults(fn=cmd_check)
    return p


class NoProject(BacklogError):
    """No project was chosen and none can be inferred (or the remotes match several)."""


WRITES = ("add", "claim", "heartbeat", "status", "release", "done", "drop", "prune", "priority", "sprint", "note")


def infer_project(a) -> list[str]:
    urls = Git(a.repo).proc("remote", "-v").stdout.lower()
    return [n for n, c in PROJECTS.items()
            if re.search(r"github\.com[:/]" + re.escape(c["repo"].lower()) + r"(\.git)?(\s|/|$)", urls)]


def choose_project(a) -> str:
    """--project, else $BACKLOG_PROJECT, else the one project whose repository is a git remote of --repo.
    A write also refuses when $BACKLOG_PROJECT disagrees with a single project the remotes name (no --project)."""
    how = ("pass --project NAME or set BACKLOG_PROJECT "
           f"(one of: {', '.join(PROJECTS)}), or run inside a clone of a product repository")
    flag = getattr(a, "project", None) or getattr(a, "project_top", None)
    env = os.environ.get("BACKLOG_PROJECT")
    name = flag or env
    if name:
        if name not in PROJECTS:
            raise BacklogError(f"unknown project {name!r}; {how}")
        if not flag and a.cmd in WRITES:
            hits = infer_project(a)
            if len(hits) == 1 and hits[0] != name:
                raise BacklogError(f"refusing to write: $BACKLOG_PROJECT says {name!r} but the git remotes of "
                                   f"{a.repo} are the {hits[0]!r} repository; pass --project {name} or "
                                   f"--project {hits[0]} to say which backlog you mean")
        return name
    hits = infer_project(a)
    if len(hits) == 1:
        return hits[0]
    if hits:
        raise NoProject(f"the git remotes of {a.repo} match several projects ({', '.join(hits)}); {how}")
    raise NoProject(f"no project chosen and none can be inferred from the git remotes of {a.repo}; {how}")


def main(argv: list[str] | None = None) -> int:
    a = build_parser().parse_args(argv)
    try:
        select_project(None)
        local = a.cmd in ("check", "render") and a.file  # no git, so no project is needed
        try:
            select_project(choose_project(a))
        except NoProject:
            if not local:
                raise
        named = a.remote or env_get("TRACKER_REMOTE", False)  # the caller named the remote: trust it
        a.remote = named or DEFAULT_REMOTE
        a.tracker_branch = a.tracker_branch or env_get("TRACKER_BRANCH", False) or project()["tracker_branch"]
        for what, v in (("remote", a.remote), ("tracker branch", a.tracker_branch)):
            if v.startswith("-"):
                raise BacklogError(f"the {what} must not start with '-': {v!r}")
        a.by = a.by or env_get("NODE")
        if hasattr(a, "repo_url"):
            a.repo_url = a.repo_url or repo_url()
        tr = None if local else Tracker(a.repo, a.remote, a.tracker_branch, check_url=not named)
        if tr and tr.url_problem and a.cmd not in WRITES:
            print(f"warning: {tr.url_problem}", file=sys.stderr)
        a.fn(tr, a)
        return 0
    except Refused as e:
        print(f"refused: {e}", file=sys.stderr)
        return 3
    except BacklogError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
