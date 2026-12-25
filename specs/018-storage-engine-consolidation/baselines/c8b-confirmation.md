# C8b confirmation (T278)

The owner's answer to T278, as the coordinating session relayed it on 2026-12-25 from the dev-node-testing session. Question
and answer are verbatim. The question was put after telling the owner that the C7 report still says "in progress" with
gates missing rows, and that the approval of 2026-12-22 was recorded for C8a.

2026-12-25, the question:

> Do you approve the old layout's code deletion (pieces 3 to 5) proceeding now, with the C7 report's unfinished gates carried into the final gate runs?

2026-12-25, the owner:

> proceed with the t278 deletions

**Earlier statements**, relayed from the same session. The two quotations are verbatim.

2026-12-22:

> I approve the deletion of the old layout. ephemery or hoodi can stand in for sepolia

2026-12-22:

> yes we can count the etc run as a pass and we will aim to ship the new lay out in 0.17.0 and do the benchmarking before the release

2026-12-23, relayed in summary and not as a quotation: the release is **1.0.0**, with a required resync and no migration.

**How it was received.** The texts reached the session that writes C8b through the coordinating session, not from the owner
directly. T278 asks for the confirmation in the C8b PR description: the coordinating session puts these lines there.

**T278's points, one by one:**

| Point | State |
| --- | --- |
| C8a has merged | Yes. The unified default as #2478; the deletions as #2495 (`79134a7251`), on 2026-12-25 |
| EG-12 stands | Yes: the owner counts the ETC run as a pass (2026-12-22; #2469) |
| The C7 report stands | **Not confirmed as standing.** `c7-gate-report.md` still reads "Status: in progress". Its open gates are carried into the final gate runs, on the final build |
| The deletion block of tasks.md Phase 18 is approved | Yes: "proceed with the t278 deletions" (2026-12-25) |

**What it covers.** The C8b deletion block of tasks.md: `ReferenceCountNodeStorage`, `CachedReferenceCountedStorage`,
`FastSyncNodeStorage`, the Archive, ReferenceCounted and CachedReferenceCounted classes of `StateStorage.scala`, the
`inmemory` pruning mode, the #1692 pruning stamp, and their tests.

**What it does not cover.** The hive configuration's `path-live` switch, which is not approved: `hive/` is left as it is.

**Deletions before the answer.** No file under `src/main` was deleted in C8b before it. The branch that carries this record
(`fix/b070-c8b-3-sync-leftovers-2`) deletes three test files, and had not merged.
