# Backlog tracker protocol

**Rule (constitution Principle VIII):** all engineering work lives in one shared backlog, `backlog.yaml` on the
`tracker-fukuii` branch of the private repository `chippr-robotics/chippr-tf-modules` (shared org-wide; user decision
2026-11-29, B-599). It is not rendered on the docs site any more. Claim an item before you start it, keep its status current at each
transition, heartbeat while you hold it, and add what you find before your task ends.

**Why:** several hosts (fukuii-fc, dev-node) and cloud sessions work at the same time. Session notes, continuation
files and CHASE-QUEUE rows live on one host; the backlog is the one record every host can read and lock. Without it,
work is duplicated, dropped, or left in a file only one host can read.

The CLI is `scripts/backlog/backlog.py` (stdlib plus PyYAML; `python3-yaml` or `pip install pyyaml`). It is vendored
from chippr-tf-modules `ways-of-working/tools/backlog/` (recorded in `scripts/backlog/SOURCE_SHA`): never edit it
here. Change it in chippr-tf-modules, then `scripts/backlog/sync-shared.sh <tf-modules clone>` (`--check` fails on
drift). Its README there is the full reference. External contributors have no access to the backlog; they use GitHub
issues, and a maintainer records the work.

## Setup, once per host

```bash
export FUKUII_NODE=fukuii-fc        # or dev-node, cloud-<name>: letters, digits, '.', '_', '-'
export FUKUII_AGENT=main            # optional: the default for claim --agent
git remote add tracker https://github.com/chippr-robotics/chippr-tf-modules.git   # the private repo; needs access
alias backlog='python3 -I scripts/backlog/backlog.py'
```

Moving from the old in-repo tracker: unset any `FUKUII_TRACKER_REMOTE` / `FUKUII_TRACKER_BRANCH` (they pointed at
`origin` / `tracker` and would send the tool to the frozen branch), then add the `tracker` remote above. The defaults
are remote `tracker`, branch `tracker-fukuii`; the project is inferred as fukuii from a fukuii clone's remotes. The
old `tracker` branch of this repository is frozen: nothing reads it, so never write to it.

Run it from anywhere inside a fukuii clone whose `tracker` remote you can push to (or pass `--repo DIR`). On fukuii-fc, run it
from WSL: Windows git opens a credential window and hangs.

Cross-project references use `<project>:B-nnn` in `refs` or notes: `fukuii:B-596`, `fairwins:B-001`. `depends_on`
stays within one backlog, and ids are numbered per project.

## The cycle

| Step | Command | Status after |
| --- | --- | --- |
| Find work | `backlog list [--priority P1] [--mine]`, `backlog show B-012` | |
| Claim before you start | `backlog claim B-012 --agent forge --branch fix/x` | claimed |
| Start | `backlog status B-012 in-progress` | in-progress |
| Open the PR | `backlog status B-012 review --pr 1750`; the PR body has `Backlog: B-012` | review |
| It merges | `backlog done B-012 --pr 1750` | done |
| Stop without finishing | `backlog release B-012 --reason "..."` | open |
| Cannot proceed | `backlog status B-012 blocked --note "waits for #1747"` | blocked |
| Not worth doing | `backlog drop B-012 --reason "..."` | dropped |
| Found more work | `backlog add --title "..." --priority P2 --area sync [--ref H4] [--issue N] [--note ...]` | open |
| Re-triage | `backlog priority B-012 P1 --reason "blocks every release PR"` | unchanged |
| Record a finding | `backlog note B-012 --text "repro: two syncs in a row"` | unchanged |

- **Claim first.** `claim` exits 3 when someone else holds a live claim and prints who and since when. Pick another
  item or ask the holder. Never work on an item another holder has claimed.
- **Subagents:** the main session claims for the work it delegates, with `--agent` naming the specialist (forge,
  beacon, vault, …). A subagent that runs on its own (a separate session) claims for itself.
- **Heartbeat at least daily** while you hold anything: `backlog heartbeat` refreshes all your claims. A claim with no
  heartbeat within `expiry_hours` (24) is STALE: `list` and `show` flag it, and another holder may take it over with
  `claim --force`, which says so in the commit. `--force` never takes a live claim.
- **Before your task ends,** add every follow-up you found (review nits you deferred, a flaky test, a gap) and release
  or close what you hold. A continuation file names its B-ids; it does not replace them.
- **One item per logical unit,** roughly one PR. One-line title; notes at most 3 lines; details go in the PR, issue or
  spec. Use `refs` for old ids (H4, 10e, `#1654-B`, CHASE rows) and `depends_on` when an item cannot start earlier.
- **Priority is triage, not ownership.** Anyone may change it with `priority`, claimed or not; the claim stays as it
  is. The reason is required and lands in the item's notes, since a change moves the item on the burn-down.
- **A note is not ownership either.** `note` appends a dated line (`YYYY-MM-DD note by NODE: ...`) to any live item,
  claimed or not, and leaves its status, priority and claim alone. `status --note` needs an item you hold; use `note`
  for an open one or someone else's. Notes keep their last 3 lines, so the detail still goes in the PR, issue or spec.
- **Never delete or reuse an id.** Close it as `dropped` with a reason.
- **Prune at each release retro:** `backlog prune [--before DATE] [--dry-run]` moves done and dropped items from
  `backlog.yaml` to `archive.yaml` on the same branch. Their ids stay taken (`add` and `check` read both files),
  `show` and `list --all` still find them, and the counts still include them (scope, done, recently done). A closed
  item that something in `backlog.yaml` depends on (directly or through a chain) is kept there, because a
  `backlog.py` older than the archive checks `depends_on` against `backlog.yaml` alone and would refuse every write.

Priorities: P0 blocks production or loses data; P1 production readiness or this sprint's commitment; P2 should be
done; P3 polish or opportunistic.

## Privacy

Never describe an undisclosed security issue in the backlog (constitution Principle VI): it is public. Keep it off the
tracker until the fix is public, or add a neutral placeholder with no detail. `backlog check` rejects advisory ids.

## How the lock works

A write is compare-and-swap through `git push`: fetch the `tracker-fukuii` branch from the `tracker` remote, re-read and check the item, commit, push. A rejected
push means someone moved first, so the CLI fetches and checks again, at most 5 times with a short backoff. It never
force-pushes.

It never touches your checkout: it reads with `git cat-file` and builds commits with plumbing (`hash-object`,
`mktree`, `commit-tree`), so your working tree, index, HEAD, branches and worktrees are unchanged. Only the
remote-tracking ref `tracker/tracker-fukuii` moves.

Exit codes: 0 done; 1 error (git, network, an invalid backlog); 2 usage; 3 refused.

## People: editing by hand

Use the CLI where you can. Contributors with access may edit `backlog.yaml` on the `tracker-fukuii` branch in the GitHub
web UI of chippr-tf-modules: keep the schema, keep ids, keep notes short. chippr-tf-modules runs `backlog.py check` on
every tracker branch on a schedule (workflow `tracker check`), so a bad edit shows there as a failed check. Comments
other than the file's header are dropped the next time the CLI writes it.

## The page

There is none. The public Tracker page was retired with the move (B-599); `docs/development/tracker/index.md` is a
pointer. To see a rendered view, `backlog render` prints Markdown to stdout (or `--out DIR` writes `index.md` and
`burndown.svg`); it publishes nothing.
