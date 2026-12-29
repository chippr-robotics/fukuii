# Devnet branches and images

A devnet is a short-lived test network for a fork that is not scheduled on a public chain yet: Ethereum's
`hegota-devnet-1`, or an Ethereum Classic fork devnet such as `wasp-devnet-0`. Fukuii follows the procedure the
ethpandaops image builder uses for client teams, whether or not fukuii is listed there yet.

## The rules

- **One branch per devnet, named after it:** `<fork>-devnet-<n>`, for example `hegota-devnet-1` or `wasp-devnet-0`.
  The name is the devnet's own name, so the branch, the image tag and the network agree.
- **One image per branch.** Every push to a devnet branch builds `chipprbots/fukuii:<branch>` and
  `ghcr.io/chippr-robotics/fukuii:<branch>`, plus `:<branch>-<commit>` (the 7-character commit) to pin a run
  (`.github/workflows/devnet-image.yml`). The branch tag always runs the branch tip.
- **The devnet stays on its branch.** Its chain config, genesis, launcher config, devnet scripts and any protocol
  change that breaks an earlier devnet live only on the devnet branch. They never go into main's or staging's chain
  lists, and a devnet is never a built-in network of a release.
- **Work flows through PRs into the devnet branch.** CI runs on those PRs with staging's fast path (Tier 1, no Tier 2,
  no coverage run); the distribution zip is built on the push after merge.

## Starting a devnet

1. Cut the branch from `staging`: `git push origin origin/staging:refs/heads/<fork>-devnet-<n>`.
2. Add backlog items for the devnet's changes with `--branch <fork>-devnet-<n>`.
3. Land the chain config and genesis on the branch once the network's genesis is published.
4. The first push builds the image. Announce the image tag where the devnet coordinates.

## Keeping a branch current

Merge `staging` into the devnet branch when the devnet needs a fix from it. If staging removed files the devnet still
needs (for example a devnet removed from main after it got its own branch), restore them on the devnet branch in the
merge commit; later merges then keep them.

## Retiring a devnet

When a devnet is superseded, stop its nodes, leave the branch and its last image in place as the record, and close
its backlog items. Protocol work that the next devnet keeps moves forward by cutting the next branch from the old one
or by cherry-picking.

## Current branches

| Branch | Base | Purpose |
|---|---|---|
| `hegota-devnet-0` | main at v0.15.8 | The devnet-0 build after it left main (B-1022) |
| `hegota-devnet-1` | staging, 2026-12-18 | Hegotá devnet-1 (B-1007 to B-1019) |
| `wasp-devnet-0` | v1.0.0 and the EVM speed work, 2026-12-28 | ETC Wasp (Fork 1, ECIP-1132) devnet (B-1023, B-1024): the community network of [etc-clients/devnets](https://github.com/etc-clients/devnets/tree/main/wasp-devnet-0), chain id 655271796, Wasp at block 100 ([runbook](../runbooks/wasp-devnet-0.md)) |
