# C8a confirmation (T270)

The owner's written confirmation, as the coordinating session relayed it on 2026-12-22, verbatim:

> I approve the deletion of the old layout. ephemery or hoodi can stand in for sepolia

**How it was received.** The text reached the session that wrote C8a through the coordinating session, not from the
owner directly. T270 asks for the confirmation in the C8a PR description: the owner states it there, or approves the
PR, before either C8a PR merges. This file records the relayed text; it is not that confirmation.

**What it covers.**
- The deletion block of tasks.md Phase 17: `PathToHashExporter`, the publish plumbing, `getBulkLoadStorage`,
  `StorageScheme`, `SnapHashTrie` and the Hash arms in `snap/`.
- The owner's decision of 2026-12-22 that 0.17.0 ships the unified layout as the only one, with a resync and no
  fallback.
- **Sepolia's gate rows**, deferred while Sepolia runs are on hold: Ephemery or Hoodi stands in for Sepolia. That
  applies to T276's EG-1 subset and to the ETH halves of the C7 gate rows that are still open.

**What it does not cover.** C8b (the Hash-scheme storages in `db/`, the `path-live` key) has its own confirmation, T278.

**C8a lands as two PRs:**
1. `feat/b069-c8a-unified-default`: the node starts on the unified layout only. `state.path-live` defaults to true;
   `false` and `sync.snap-sync.storage-scheme` are refused at start.
2. `fix/b069-c8a-retire-publish-2` (ported onto B-1145 and B-1149), on top of the first: the deletions.

**Gate notes for the PRs:**
- **Reported by the coordinating session, not re-run here.** The unified layout's fork-choice fix (#2475, B-1139,
  already in staging) and a hive engine pass of 383 of 383 on that fix's branch. Hive has not run on either C8a branch.
  With the first PR, every hive suite runs on the unified layout by default.
- **EG-12:** accepted as a pass (#2469).

**2026-12-23, the owner:** the release that carries this is **1.0.0**, not 0.17.0. A migration tool was considered and
declined ("this is a one time issue and we do not want the tech debt"): the resync is required once, in 1.0.0, and will
not be required again. Later changes of the on-disk format must upgrade in place.
