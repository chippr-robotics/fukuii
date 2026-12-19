---
date: 2026-12-18
authors:
  - chippr
categories:
  - Specs
slug: devnet-branches-and-images
description: Each devnet now has its own fukuii branch and container image, and devnets leave the release. Run a devnet with one image tag.
---

# One branch and one image per devnet

hegota-devnet-0 was built into fukuii. Its fork keys, genesis and launcher entry were in main, and release 0.15.0 shipped
them. That was easy for the first devnet. For the second it would have meant breaking a network a release claims to
follow, or adding configuration for a throwaway network to every release. From now on, each devnet has its own branch
and its own image, and no devnet is a built-in network.

<!-- more -->

## The problem

A devnet is a short-lived test network for a fork that is not scheduled anywhere public. Protocol drafts change between
devnets, and often at the same name. hegota-devnet-1 changes how the frame-transaction proposals encode their claims
and moves to 160-bit crypto. Both change the meaning of the fork key that hegota-devnet-0 used. A node that follows
devnet-0 and a node that follows devnet-1 cannot be the same configuration.

If the devnets live in main, there are two bad ways out:

- Reuse the fork key. The shipped devnet-0 configuration stops working, in a release that people have installed.
- Add a new fork key per devnet. Every release then carries configuration for networks that will be gone in weeks.

Ethereum Classic has the same shape of problem coming. ETC Fork 1, named Wasp in the draft ECIP-1132
(ethereumclassic/ECIPs#592), needs somewhere to be prepared before any activation is agreed. No coordination with other
ETC clients is planned yet, and nothing about it should be able to touch the configuration of Classic or Mordor in a
release.

## The pattern

The other client teams already solve this. The ethpandaops image builder gives each devnet a branch per client and an
image tagged with the devnet's name. fukuii follows the same procedure, although it is not listed in that builder yet.

- **One branch per devnet**, named after it: `<fork>-devnet-<n>`. Today these are `hegota-devnet-0`, `hegota-devnet-1`
  and `wasp-devnet-0`.
- **One image per branch.** A push builds `chipprbots/fukuii:<branch>` on Docker Hub and
  `ghcr.io/chippr-robotics/fukuii:<branch>`. The branch tag always runs the tip of the branch. A second tag,
  `<branch>-<commit>` with the 7-character commit, pins one run, so a bug report can name the exact build.
- **The devnet stays on its branch.** Its chain configuration, genesis, scripts, and any protocol change that breaks an
  earlier devnet live there only. Main's chain lists never see them, and a release never lists a devnet.
- **Changes arrive by pull request into the devnet branch.** CI runs on those PRs with the fast path staging uses: the
  first test tier, no second tier, no coverage run. The distribution archive is built on the push after the merge.

```mermaid
flowchart LR
    S[staging] -->|cut| D1[hegota-devnet-1]
    S -->|cut| W[wasp-devnet-0]
    M[main, v0.15.8] -->|cut| D0[hegota-devnet-0]
    D1 -->|push| I1["image hegota-devnet-1"]
    W -->|push| I2["image wasp-devnet-0"]
    D0 -->|push| I0["image hegota-devnet-0"]
    S -->|release| R[release: public networks only]
```

## What shipped

The branches exist: `hegota-devnet-0` was cut from main at v0.15.8, the release that last had devnet-0 built in, and
`hegota-devnet-1` and `wasp-devnet-0` were cut from staging today. The workflow that builds the images, the CI
conditions for devnet branches and the process page (`docs/development/devnet-branches.md`) have landed, and the first
images are out: `chipprbots/fukuii:hegota-devnet-0` and `chipprbots/fukuii:wasp-devnet-0`. Removing hegota-devnet-0
from main is in progress.

What is not done yet: the hegota-devnet-1 configuration is not on its
branch yet, and the Wasp branch holds no protocol work. This post is about the structure. It does not say fukuii runs
hegota-devnet-1 today.

One rule is easy to miss. A workflow run from a branch that is not a devnet does nothing, so a manual run on main or
staging cannot publish a stray tag.

## What changes for you

**If you run a devnet node.** Once a devnet's genesis is published, you start fukuii from the branch image and the
genesis, with your consensus client:

```bash
docker pull chipprbots/fukuii:hegota-devnet-1
```

Use the genesis and bootnodes the devnet publishes. Use the `<branch>-<commit>` tag when you want a build that does not move under
you. The branch's runbook gives the exact start command once the devnet's configuration lands on it.

**If you run a public network.** Nothing in your setup changes, and the next release after the removal will not list
hegota-devnet-0. If you were running devnet-0 from a release, switch to `chipprbots/fukuii:hegota-devnet-0`. It is
the same code that release ran.

**If you work on a client or on a proposal.** A devnet-breaking change can be made in fukuii without a decision about
main. When a proposal later becomes a real fork, it is written again on staging against the final EIP text and reviewed
as consensus code. The devnet version is a prototype and is not merged across.

## What is next

- Remove hegota-devnet-0 from main, and publish the hegota-devnet-1 image.
- Land the hegota-devnet-1 configuration on its branch when the devnet's genesis is out, and the Wasp work on
  `wasp-devnet-0`.
- Consider joining the ethpandaops builder itself, after a fukuii devnet image has run on a public devnet. That is not
  part of this spec.

Spec: [038 devnet branches](https://github.com/chippr-robotics/fukuii/blob/staging/specs/038-devnet-branches/spec.md)
