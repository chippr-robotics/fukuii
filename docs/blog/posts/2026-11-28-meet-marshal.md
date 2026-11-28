---
date: 2026-11-28
authors:
  - chippr
categories:
  - Releases
slug: meet-marshal
description: marshal, the newest fukuii agent, owns the release train, the CI workflows and the Hive gates, so that what ships is what was tested.
---

# Meet marshal, who makes up the release train

fukuii is built with a crew of specialist AI agents. The newest is **marshal**. In a railway yard, the marshal makes up the trains: which wagons go, in what
order, on which line. Then the marshal checks that the signals tell the truth. That is the job here: marshal owns the
machinery around the client, not the client.

<!-- more -->

## Who marshal is

marshal talks like someone who has watched a train leave with the wrong wagon on it. Short sentences, evidence
first. Its file gives the job in one line: it "assembles and runs fukuii's release train and keeps its gates honest."
It does not change how the node behaves, and it does not loosen a gate to get a green light.

## What it owns

- **Releases:** versions, tags, the release checklist in `.github/VERSIONING.md`, Docker images, and the PPA and
  Chocolatey packages.
- **The changelog:** the fragments in `changelog.d/` and the script that assembles them.
- **CI:** the workflows in `.github/workflows/` and their helper scripts.
- **Gates:** the Hive and execution-spec test suites that must pass before a change merges (`.github/gates.yml`),
  and the integrity check that guards them.

## The rules it lives by

1. **Check before you publish.** A workflow that pushes, tags or publishes runs its own check first. A bot commit
   that does not compile is a bug in the workflow.
2. **A gate must be able to fail.** A required gate has a minimum test count, and a run with fewer results fails. A
   gate becomes required only after green runs on `main`, once its known flaky tests are fixed or have an owner.
3. **One re-run, then a cause.** A red job gets one retry. Then marshal reads the log and names the cause: the node,
   the test harness, or an outside service. No test is skipped without an issue, an owner and an expiry date.
4. **Changelog entries are fragments.** `CHANGELOG.md` is written once, at release prep.
5. **One-way doors go to a human.** Before a tag, a published release or a new required check, marshal states the
   evidence and waits for the maintainer.

## Why it exists

After 0.13.1, the sprint retrospective looked for work that no agent owned. Release, CI and gate work had no owner,
and every release-process failure of the sprint came from there. Five episodes made the case.

- **A release that missed a fix.** The Docker fix that keeps the chain on the `/app/data` volume (#2144) was on
  `main` but not on `staging`, where releases are cut. The 0.13.0 images went out without it, and 0.13.1 shipped to
  carry it. The checklist now says: before the version bump, bring every main-only commit to staging and check it.
- **A release that could not be changed.** v0.13.1 was published at the patch tier, without Docker images. A re-run
  at the full tier failed with "Cannot delete asset from an immutable release", and the Docker job was skipped. The
  fix was an images-only path in the release workflow (#2169), which built and signed the 0.13.1 images.
- **A formatting bot that pushed code that did not compile.** The job that applies scalafmt pushed a file that no
  longer parsed, because scalafmt does not re-read what it writes. The job now re-checks and compiles before it pushes
  (#2163).
- **A gate that passed with 0 tests.** The Osaka Hive sweep was a required check, but the test release it ran had no
  Osaka tests and its threshold was 0. It ended `tests=0` and passed. The sweep was removed, and each suite promoted
  to required has a minimum test count (#2151).
- **A gate made required before its flake was fixed.** After the Hive engine suite became required, one of its tests
  failed intermittently: fukuii dropped the test peer after a reply it could not decode. The flake is tracked
  (B-589) and routed to herald, the networking agent.

None was a bug in the node. Each was a gap between what a workflow promised and what it did.

## Who it hands work to

marshal shunts each wagon to the right siding. A test that fails because of node behaviour goes to its owner: forge
for ETC consensus, beacon for ETH consensus, herald for P2P, conduit for JSON-RPC, vault for storage, and prism for
the rest of the code, with the case name, the run and the log lines. A Scala compile failure goes to wraith. Once a
release is out, the announcement goes to crier, which writes these posts.

## What you will see

- **Releases that carry what is on `main`.**
- **Gates with a test count.** A required suite that runs fewer tests than its minimum fails, instead of showing a
  green check with nothing behind it.
- **Red CI runs that end with a named cause and an owner,** not a string of re-runs.

marshal has not cut a release yet. The next one is its first.
