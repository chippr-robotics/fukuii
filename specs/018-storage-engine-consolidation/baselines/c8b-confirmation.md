# C8b confirmation (T278)

The owner's statements, as the coordinating session relayed them on 2026-12-25 from the dev-node-testing session. The two
quotations are verbatim.

2026-12-22:

> I approve the deletion of the old layout. ephemery or hoodi can stand in for sepolia

2026-12-22:

> yes we can count the etc run as a pass and we will aim to ship the new lay out in 0.17.0 and do the benchmarking before the release

2026-12-23, relayed in summary and not as a quotation: the release is **1.0.0**, with a required resync and no migration.

**How it was received.** This record quotes the session. The text reached the session that writes C8b through the
coordinating session, not from the owner directly. T278 asks for the confirmation in the C8b PR description: this file
records the relayed text; it is not that confirmation. **T278 stays open until the owner answers in the PR.**

**T278's points, one by one:**

| Point | State |
| --- | --- |
| C8a has merged | Yes. The unified default as #2478; the deletions as #2495 (`79134a7251`), on 2026-12-25 |
| EG-12 stands | The owner counts the ETC run as a pass (the second quotation; #2469) |
| The C7 report stands | **Not covered by any statement above: the owner is asked to confirm this line in the PR.** `c7-gate-report.md` still reads "Status: in progress" on 2026-12-25, and not every gate has a row in it |
| The deletion block of tasks.md Phase 18 is approved | The first quotation approves "the deletion of the old layout". It was first recorded for C8a, and `c8a-confirmation.md` leaves C8b to this task, so the owner is asked to confirm in the PR that it covers the C8b block too |

**What it would cover.** The C8b deletion block of tasks.md: `ReferenceCountNodeStorage`, `CachedReferenceCountedStorage`,
`FastSyncNodeStorage`, the Archive, ReferenceCounted and CachedReferenceCounted classes of `StateStorage.scala`, the
`inmemory` pruning mode, the #1692 pruning stamp, and their tests.

**What it does not cover.** The hive configuration's `path-live` switch, which is the owner's separate decision.

**Deletions before the confirmation.** T278 says that no file is deleted before it. No file under `src/main` has been
deleted in C8b so far. The branch that carries this record (`fix/b070-c8b-3-sync-leftovers-2`) removes sync code that a node on
the unified layout cannot reach, and deletes three test files with it: `BlockImporterRewindAccess.scala`,
`SyncForkRewindRefCountSpec.scala` and `ValidationRewalkReachabilitySpec.scala`. It therefore waits for the confirmation too.
