# Feature Specification: Devnet Branches and Images

**Feature Branch**: none (docs and CI only; the devnet branches are `hegota-devnet-0`, `hegota-devnet-1`, `wasp-devnet-0`)

**Created**: 2026-12-18

**Status**: Active (2026-12-18). The CI side landed in #2409 (B-1021) and the hegota-devnet-0 and wasp-devnet-0 images are published; the removal of hegota-devnet-0 from main (B-1022), the first image from each branch, and the chain configuration on the branches (B-1007, B-1023) are still to do.

**In flight**: B-1029 (this spec and its blog post), B-1022

**Release**: none. The pattern changes what releases contain (no devnet is a built-in network) from the first release after B-1022.

**Input**: User decision, 2026-12-18: "fukuii follows the procedure the ethpandaops image builder uses for client teams, even though fukuii is not listed there yet. One branch per devnet, one image per branch, the devnet's chain config and protocol changes only on that branch."

## Why

Hegotá devnet-0 was built into fukuii: its chain configuration is in main's chain lists, and release 0.15.0 shipped it
(it was that release's milestone). That was convenient for the first devnet. It does not work for the second.

hegota-devnet-1 breaks devnet-0 compatibility at the same fork key: 160-bit crypto and a new claim layout for the
frame-transaction proposals. The spec is the ethpandaops devnet-1 note
(<https://notes.ethereum.org/@ethpandaops/hegota-devnet-1>). Keeping devnets in main then forces one of two bad
choices:

- change the shared fork key, and break a network that a released fukuii claims to follow; or
- add a new fork key per devnet, so main and every release carry configuration for throwaway networks.

Ethereum Classic is about to have the same problem. ETC Fork 1 ("Wasp", ECIP-1132, draft
ethereumclassic/ECIPs#592) needs a place to be prepared before any activation is agreed. No coordination with other ETC
clients is planned yet, so the work must not touch main's ETC configuration.

The other client teams already have a procedure. Each devnet gets a branch and an image, built by the ethpandaops
image builder (`ethpandaops/eth-client-docker-image-builder`) and tagged with the branch name, and the devnet's
changes live on that branch. fukuii adopts the same procedure so that an operator, or a tester at a devnet, finds
fukuii the same way they find the other clients.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - An operator runs a devnet node from one image tag (Priority: P1)

An operator joins `hegota-devnet-1`. They pull `chipprbots/fukuii:hegota-devnet-1` (or the ghcr copy) and start it with
the devnet's published genesis and bootnodes. They do not build fukuii, find a commit, or choose a `--network`.

**Why this priority**: This is what the pattern exists for. A devnet is useful to a client team only while its node is
easy to start and its image tracks the branch.

**Independent Test**: Push to a devnet branch. Check that the image tags `<branch>` and `<branch>-<commit>` appear
on both registries, and that `docker run` of the branch tag reports the branch tip's version and commit.

**Acceptance Scenarios**:

1. **Given** a push to a branch named `<fork>-devnet-<n>`, **When** CI finishes, **Then** `chipprbots/fukuii:<branch>`,
   `ghcr.io/chippr-robotics/fukuii:<branch>`, and the `<branch>-<commit>` tag of each exist, and the branch tag is the tip.
2. **Given** a second push to the same branch, **When** CI finishes, **Then** the branch tag moves to the new commit and
   the earlier `<branch>-<commit>` tag still resolves.
3. **Given** the released fukuii, **When** the operator lists its networks, **Then** no devnet appears. The devnet's
   genesis and launcher configuration are inside the devnet image, not the release.
4. **Given** a node run from the devnet image and the devnet's genesis, **When** it syncs, **Then** it follows the
   devnet from genesis with no flags beyond the genesis, bootnodes and its consensus client's endpoint.

---

### User Story 2 - A fukuii developer starts, works on, and retires a devnet (Priority: P1)

A developer starts a devnet by cutting `<fork>-devnet-<n>` from `staging`. Changes for that devnet go in as PRs into
the branch, with CI on staging's fast path. When the devnet is superseded, they leave the branch and its last image as
the record.

**Why this priority**: Without a cheap start and a cheap end the pattern is not followed, and devnets drift back into
main.

**Independent Test**: Cut a branch named like a devnet, open a PR into it that touches a source file, and check that
CI runs Tier 1 and skips Tier 2 and coverage. Merge it, and check that the image builds on the push.

**Acceptance Scenarios**:

1. **Given** a branch named `<fork>-devnet-<n>`, **When** a PR targets it, **Then** CI runs the fast path of staging
   and does not run the main-only gates.
2. **Given** a PR is merged into a devnet branch, **When** the push lands, **Then** the distribution zip and the image
   are built.
3. **Given** a devnet is retired, **When** its nodes stop, **Then** its branch and last image remain, and its backlog
   items are closed. Nothing is deleted.
4. **Given** the next devnet keeps part of an earlier devnet's protocol work, **When** it starts, **Then** the work comes
   by cutting the new branch from the old one or by cherry-pick, and not by re-adding it to main.

---

### User Story 3 - A release manager keeps main clean (Priority: P1)

A release manager builds a release. The built-in networks are the public ones: Ethereum mainnet and its public
testnets, and the Ethereum Classic networks. No devnet's fork key, genesis, bootnodes or launcher entry is in the
release, and no devnet-only protocol change alters what a released node does on a public chain.

**Why this priority**: A shipped network cannot be broken by a later devnet. This is the one-way door the pattern
guards.

**Independent Test**: In a built release, list the networks and the fork keys in the reference configuration. Check that
none names a devnet. Run a node on each public network from the release and check it is unchanged from the previous
release.

**Acceptance Scenarios**:

1. **Given** main after B-1022, **When** it is searched, **Then** it contains no `hegota-devnet-*` chain configuration,
   genesis or launcher entry.
2. **Given** a devnet-breaking protocol change (for example a changed encoding at an existing fork key), **When** it is
   written, **Then** it lands on the devnet branch only.
3. **Given** a proposal has graduated into a real fork on a public network, **When** it goes into main, **Then** it goes
   in as its own change under that fork's spec, with its own review (see Edge Cases).

---

### Edge Cases

- **Merging staging into a devnet branch after main removed devnet files.** The merge would delete the devnet's config.
  The devnet branch restores the files in the merge commit; later merges keep them, because the branch now carries the
  change. A merge that deletes them without restoring them is a defect to catch in review.
- **A protocol change that later graduates to a real fork.** The change is not merged from the devnet branch. It is
  re-implemented on `staging` against the final EIP text, under the consensus-change protocol, and tested there. The
  devnet branch's version is a prototype.
- **Image tags for a retired devnet.** The tags stay. A later push to a retired branch is not expected; if one happens
  the tag moves, and the `<branch>-<commit>` tags remain the stable references.
- **A dispatch from a non-devnet ref.** The workflow checks that the ref name contains `-devnet-` and does nothing
  otherwise, so a manual run on `main` or `staging` publishes no stray tag.
- **A branch name that is only close to the pattern** (`devnet-1`, `hegota-devnet`). It does not match `*-devnet-*`
  with the fork prefix and builds no image; the starting checklist names the pattern.
- **Two devnets of the same fork running at once** (`hegota-devnet-1` and `hegota-devnet-2`). They have separate
  branches and tags; nothing is shared except what both inherited from staging.
- **A fix needed on a devnet and on main.** The fix lands on `staging` first and the devnet branch merges `staging`.
  A devnet-only fix is not forwarded.
- **Documentation-only pushes.** They do not rebuild the image.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: Each devnet MUST have one branch named `<fork>-devnet-<n>`, matching the devnet's own name.
- **FR-002**: A push to such a branch MUST build and push the node image as `chipprbots/fukuii:<branch>` and
  `ghcr.io/chippr-robotics/fukuii:<branch>`, plus `<branch>-<commit>` (7-character commit) on each (`devnet-image.yml`, B-1021).
- **FR-003**: The workflow MUST NOT publish when run from a ref whose name does not contain `-devnet-`.
- **FR-004**: A devnet's chain configuration, genesis, launcher entry, scripts, and any protocol change that breaks an
  earlier devnet MUST live only on its branch. They MUST NOT be in main's or staging's chain lists, and a devnet MUST
  NOT be a built-in network of a release.
- **FR-005**: PRs into a devnet branch MUST get CI on staging's fast path (Tier 1, no Tier 2, no coverage run, no
  main-only gates). The distribution zip MUST be built on the push after merge.
- **FR-006**: Starting, keeping current, and retiring a devnet MUST be documented in
  `docs/development/devnet-branches.md`, including the list of current branches.
- **FR-007**: hegota-devnet-0's configuration MUST be removed from main (B-1022) after `hegota-devnet-0` carries it, and
  `hegota-devnet-0` MUST be cut from main at the release that last contained it (v0.15.8).
- **FR-008**: `hegota-devnet-1` and `wasp-devnet-0` MUST be cut from `staging` at their start (2026-12-18), and
  their work tracked in the backlog with `--branch <branch>`.
- **FR-009**: Consensus-critical changes on a devnet branch MUST follow the Consensus-Critical Change Protocol of
  `CLAUDE.md`, with the chain's specialist (`beacon` for Ethereum, `forge` for Ethereum Classic). A devnet branch
  relaxes where a change lands, not how it is reviewed.
- **FR-010**: The Ethereum Classic devnet `wasp-devnet-0` MUST NOT add Wasp (ETC Fork 1) activation values to main's
  ETC configuration. Activation on Classic or Mordor needs a decision of the ETC community and a user-confirmed test
  block.
- **FR-011**: The announcement of a devnet image (tag, genesis location) MUST come from the maintainer, once the
  devnet's genesis is published. The branch can exist, and build, before that.

### Key Entities

- **Devnet branch**: `<fork>-devnet-<n>`, cut from `staging` (or from main for devnet-0). Holds the devnet's
  configuration and its protocol changes.
- **Devnet image**: `chipprbots/fukuii:<branch>` and the ghcr copy, plus `<branch>-<commit>`.
- **Built-in network**: a network in a release's chain lists. Public networks only.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: After B-1022, a search of main for devnet-0 configuration (fork keys, genesis, launcher entries, tests)
  finds nothing, and the public networks' tests and fork ids are unchanged.
- **SC-002**: Each of the three branches has a published image with a `<branch>-<commit>` tag, built by the workflow and not by
  hand.
- **SC-003**: A tester can start a fukuii node on `hegota-devnet-1` from its image tag, the published genesis and one
  consensus client, in under 15 minutes, with no source checkout.
- **SC-004**: A devnet-breaking change to a fork key's meaning lands on the devnet branch with zero changes to main.
- **SC-005**: A PR into a devnet branch finishes CI in the time of a staging PR, not a main PR.

## Assumptions

- The ethpandaops builder's procedure is as described in its repository: a branch per devnet and an image tagged with
  it. fukuii follows the shape of it without being a listed client, and without depending on it.
- Docker Hub and ghcr credentials already exist in the repository's secrets, as used by the release image workflow.
- Devnets are short-lived. A branch that is never used again costs a ref and an image, which is accepted.
- ETC's Wasp devnet is for preparation. No other ETC client has agreed to run it.

## Out of scope

- **Joining the ethpandaops image builder itself** (a pull request to its client list, so that its tooling builds
  `ethpandaops/fukuii`). This is a candidate follow-up once a devnet image has run on a public devnet.
- Writing the devnet-1 and Wasp protocol work. It is B-1007 to B-1019 and B-1023, B-1024, each with its own review.
- Changing release images, the release process, or the `staging` and `main` flow.
- Any activation on a public network. Olympia and ETC Fork 1 stay unscheduled in every release.

## Remaining work

| Item | State |
| --- | --- |
| B-1021, #2409: workflow, CI triggers, `docs/development/devnet-branches.md` | Done (merged 2026-12-18) |
| B-1022: remove hegota-devnet-0 from main | In progress |
| First image from each of the three branches | hegota-devnet-0 and wasp-devnet-0 published; hegota-devnet-1 rebuilding after a registry rate limit |
| B-1007 (devnet-1 config), B-1023 (Wasp config) | Open |
| Blog post (B-1029) | With this spec |

## Ownership and review

- Workflow and CI conditions: **prism** (non-consensus), with a dispatch test from a non-devnet ref.
- Removal of devnet-0 from main and the branch configurations: **beacon** (Ethereum), **forge** (Ethereum Classic).
- Validation: **eye**.
