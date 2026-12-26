# Tasks: State History Retention — a Rolling Window for Archive Nodes

**Input**: `specs/040-state-history-retention/` (spec.md, plan.md)

**Backlog**: B-1200

## Format: `[ID] [P?] [Story] Description`

## Phase 1: Setup

- [x] T001 Impact analysis, then a check of the spec against the code and the design, by `vault` (2026-12-26, read-only); spec, plan, tasks, checklist

## Phase 2: Slice S1 — the node reports where its state begins (User Story 3) 🎯 first PR

- [x] T002 [US3] `PathStateStorage.oldestStateServed`: the marker on an archive; what the records reach on `basic`, pinned by a test that reads at the reported block and one below (plan D7, Q1) in src/main/scala/com/chipprbots/ethereum/db/storage/pathstate/PathStateStorage.scala
- [x] T003 [US3] `eth_capabilities`: `state` and `stateproofs` from T002, and the delete strategy, in src/main/scala/com/chipprbots/ethereum/jsonrpc/EthBlocksService.scala; `EthBlocksServiceSpec`: both existing cases corrected, a late history start added (FR-008, SC-007) — `conduit`
- [x] T004 [US3] `formatCheck`, changelog fragment, PR into `staging`, merge on green CI

## Phase 3: Slice S2 — a reader overtaken by the start is refused, not reported as damage (User Story 2)

- [x] T005 [US2] `PastState.nodeAt` and `viewOfThePast`: re-read the start before a hash mismatch, a failed root check, `RootDamaged` or `NotOnTheChain` is reported; answer `BeforeHistory` when the block is below it (FR-012, plan D5) in src/main/scala/com/chipprbots/ethereum/db/storage/pathstate/PastState.scala
- [x] T006 [P] [US2] `HistoryReadsUnderMovesSpec`: a reader at the edge whose row is removed under it, meeting a later row, the live row, and a failed root check; no fault counted; a read whose hashes match stays valid
- [x] T007 [P] [US2] The order argument as a test: the marker is durable before any delete, so a reader that sees a deletion reads the new marker (plan D5, inferred)
- [x] T008 [US2] Checkpoint export overtaken by the start reports "state not held"; `forge`, `beacon` and `vault` review; PR, merge on green CI

## Phase 4: Slice S3 — the pruner, not wired (User Stories 1 and 2)

*Starts after spec 018 §15's T356 and T361.*

- [ ] T009 [US1] `HistoryRowPruner`: one pass over `y` then `z`; delete iff `h ≤ B`; batches of 4,096 by `scanRangeLimit`; the marker and the pass key in one synced write under the state lock; deletes and cursor in one batch after re-checking the marker; raising the marker calls `archiveStartIsWritten()` under the state lock, or a reorganisation compares against a stale start and does not lower it (`vault`, `forge`, review of slice 2) (FR-009 to FR-011, plan D2, D3) in src/main/scala/com/chipprbots/ethereum/db/storage/pathstate/HistoryRowPruner.scala
- [ ] T010 [US2] Kill-safety spec on real RocksDB, modelled on `HistoryKillPoints`: every kill point of plan D6; after each, the reported start is answerable, the pass resumes, and no row a retained block needs is gone (SC-003)
- [ ] T011 [P] [US1] `HistoryRowPrunerSpec`: the delete rule against a full archive at B − 1, B, B + 1 and the head (`HistoryReadsSpec` as the oracle); the cursor; a pass key whose target differs from the marker is discarded; a clear or a new genesis in mid-pass ends it; nothing writes rows at heights ≤ B during a pass
- [ ] T012 [US1] AppState keys `state.archive.prune` and `state.archive.compaction`, removed with the marker by `drop-history` and the state clear; spec 018 data-model §15 amended: a history row may be absent below the start, within format 1 (FR-013, Q6); `DatabaseFormat*FixtureSpec` unchanged (SC-006)
- [ ] T013 [US2] `ArchiveDeepReorgSpec`: a reorganisation as deep as the node follows, during and after a pass (FR-011)

## Phase 5: Slice S4 — the setting and the runner (User Stories 1 and 3)

- [ ] T014 [US3] `state.archive.history { retention, blocks }` in `StateConfig` and `conf/base/state.conf`; the four refusals; `StateConfigSpec` (FR-001 to FR-004, plan D1)
- [ ] T015 [US1] The runner: target `min(anchor − N, prunedTo − 1)`, start at `B − start ≥ N / 10`, paced between batches, started and stopped with history maintenance, injected clock in tests (plan D4, D6)
- [ ] T016 [US3] The fence: read its steps, make the runner stop where the chain-history maintenance does, and test it (Q2)
- [ ] T017 [US1] Compaction of the swept segments of `y` and `z`, paced, the owed segment recorded; a RocksDB test that the family's size falls (FR-014, Q4)
- [ ] T018 [P] [US3] Metrics and the `[STATE-HISTORY]` start-up line (FR-015, plan D8); `eth_capabilities` reports the window as its delete strategy
- [ ] T018a [P] [US3] `admin/HealthReporter`'s documented `fromBlock = 0` for an archive: report the start when it is wired for archives (FR-008; `conduit`'s review of slice 1)
- [ ] T019 [US3] Operator documentation: the setting, block counts for common durations on each chain, what the first pass removes, the interaction with `fukuii.history.*`, how to change the window (FR-002, FR-016)
- [ ] T020 [US1] Review by `vault`, `forge`, `beacon` and `conduit`; changelog; PR; merge on green CI

## Phase 6: Slice S5 — measurements

- [ ] T021 [US1] A harness that runs a pass beside block import (the offline import runs no history maintenance); import time with and without; pass duration; lock hold per batch; disk against the window over several windows (SC-002, SC-005, Q5). Asked of the node-testing session
- [ ] T022 [US1] Set K, the batch size and the pauses from T021; write the disk bound and the import margin into the spec

## Phase 7: Slice S6 — since-block (User Story 4)

- [ ] T023 [US4] `retention = "since-block"` with `since = "<number>:<hash>"`: a fixed target for the same pass; the hash refused only against a held canonical header; a history that begins above the block starts, warns once and reports its start (FR-017)

## Dependencies

- T002 → T003. T005 → T006, T007, T008.
- S3 needs S2 merged (a pass without the re-check can produce damage reports) and spec 018 §15's T356 and T361.
- S4 needs S3. S5 needs S4. S6 needs S4.
- Q3 (plan) is the maintainer's; the plan's default needs no code beyond T008.
