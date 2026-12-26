# Implementation Plan: State History Retention — a Rolling Window for Archive Nodes

**Branch**: one per slice | **Date**: 2026-12-26 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/040-state-history-retention/spec.md`, and `vault`'s design
(2026-12-26, read-only: nothing below was run). Statements `vault` read in the source are marked **V**; those it
inferred are marked **I** and each has a task that tests or measures it.

## Summary

An archive node gains `state.archive.history { retention = "all" | "rolling", blocks = N }`. With `rolling`, a
background pass raises the start of the state history to `head − N` and then deletes the history rows no retained
block can read. The rows are keyed by position first and height last, so the pass is a resumable scan of the two
history column families, not a range delete. Two changes make it safe and are useful alone: the reader re-checks the
start before it reports a hash mismatch as damage, and `eth_capabilities` reports the real start. `since-block` is
the same pass with a fixed target, in a later slice.

## Technical Context

**Language/Version**: Scala 3.9 LTS, JDK 21

**Primary Dependencies**: none added (RocksDB as today)

**Storage**: column families `y` and `z` (state history rows; deletes only), AppState (two new keys). No key or
value format changes; `db.format` unchanged

**Testing**: ScalaTest: `StateConfigSpec`, `HistoryReadsSpec`, `HistoryReadsUnderMovesSpec`, `ArchiveDeepReorgSpec`,
`EthBlocksServiceSpec`, `DatabaseFormat*FixtureSpec`; new `HistoryRowPrunerSpec` and a kill-safety spec on real
RocksDB, modelled on `HistoryKillPoints`

**Target Platform**: the node's JVM

**Project Type**: single project; `db/storage/pathstate/`, `jsonrpc/`, the node wiring that starts history
maintenance

**Performance Goals**: SC-002 (disk within the stated bound of the window), SC-005 (import margin, set by T022)

**Constraints**: default settings change nothing (FR-004); no wrong answer and no damage report from pruning
(FR-009 to FR-012)

**Scale/Scope**: six PRs; the pruner itself is one new class and one runner

## Constitution Check

*GATE: checked before Phase 0 and again after Phase 1.*

| Principle | How the plan complies |
|-----------|-----------------------|
| I. Consensus determinism | Consensus does not read the state history (spec 018 data-model §15, **V**): execution and fork choice use the live state and the reorganisation records. `forge` and `beacon` review the slices that touch the reader and the wiring. |
| II. Spec-driven | Spec, plan and tasks precede code. Spec 018 data-model §15 is amended (a history row may be absent below the start), not contradicted. |
| III. Test discipline | The reader re-check and the capabilities fix land with their tests before anything deletes a row. Kill points are tested on real RocksDB. No `Thread.sleep` in tests: the runner's pacing is injected. |
| IV. Idiomatic Scala 3 | `formatCheck` before each PR. |
| V. Quality gates | CI green on the exact commit before merge. No workflow change. |
| VI. Security | A destructive operator setting: a window is refused unless it is at least the reorganisation records, and the first pass says what it will remove before it starts. |
| VII. Versioning and records | A changelog fragment per slice; operator documentation with the slice that adds the setting. |
| VIII. Shared backlog | B-1200 claimed. Each slice after the first two gets its own item when the previous one merges. |

## Project Structure

### Documentation (this feature)

```text
specs/040-state-history-retention/
├── spec.md
├── plan.md              # this file
├── tasks.md
└── checklists/requirements.md
```

### Source Code (repository root)

```text
src/main/scala/com/chipprbots/ethereum/
├── db/storage/pathstate/
│   ├── StateConfig.scala          # the setting and its refusals (S4)
│   ├── PathStateStorage.scala     # oldestStateServed (S1); Settings carries the retention (S4)
│   ├── PastState.scala            # the reader re-check (S2)
│   ├── StateHistory.scala         # row keys (read only)
│   └── HistoryRowPruner.scala     # new: one pass (S3)
├── db/storage/AppStateStorage.scala   # two keys; removed with the history (S3)
├── jsonrpc/EthBlocksService.scala     # eth_capabilities (S1)
└── (where startHistoryMaintenance / stopHistoryMaintenance are called)   # the runner (S4)
src/main/resources/conf/base/state.conf    # the setting (S4)
specs/018-storage-engine-consolidation/data-model.md   # §15: absence below the start (S3)
```

## Design

### D1. The setting (S4)

In `conf/base/state.conf`, after `drop-history`:

```hocon
# What state history an archive keeps. "all": everything from where it began.
# "rolling": the last `blocks` blocks; older rows are deleted and cannot be rebuilt.
history { retention = "all", blocks = 0 }
```

Parsed in `StateConfig.apply` with the other optional paths into a new field (`retention` is taken; `stateHistory`).
It reaches the pass through `PathStateStorage.Settings`. Refusals at start, each naming the key:

- `state.archive.history.retention = "rolling" needs pruning.mode = "archive"`
- `state.archive.history.blocks (N) is below state.archive.record-blocks (R): a reorganisation could need history that was removed`
- `state.archive.history.blocks is set and retention is "all"`
- `state.archive.history.retention = "x": use "all" or "rolling"`

`record-blocks >= pruning.history` is already required (**V**), so no separate bound on `pruning.history`.

### D2. The delete rule (S3)

The read rule (`PastState`, **V**): the state of a position at block H is the first history row of that position
with height above H, and the live row when there is none. A row at height `h` is the node as it was before block
`h`, so it serves only blocks below `h`.

With the start at B, the node answers for blocks H ≥ B, and a row can serve one of them only if `h > B`. So:

> **Delete a row if and only if `h ≤ B`**, where `h` is the last eight bytes of its key.

Worked example, one position with rows at heights 100, 200 and 300:

| Start B | Deleted | Block B is read from |
|---------|---------|----------------------|
| 200 | 100, 200 | row 300 (the node as it was from block 200 until block 300) |
| 300 | 100, 200, 300 | the live row |

No "last row at or below B" is kept: it holds the value before block `h ≤ B`, which no block from B on can read.

### D3. Marker, keys and write order (S3)

Today (**V**): the marker `state.archive = v1:number:hash` is written in the anchor's batch or by a synced commit;
writers hold the state lock and clear the cached value first; readers read AppState directly.

New AppState keys, both removed wherever the marker is removed (`drop-history`, the state clear):

- `state.archive.prune` = `v1:<B>:<y|z>:<cursorHex>`: the pass under way: its target, the family it is in, and
  the next key to scan from.
- `state.archive.compaction`: the key segment whose compaction is owed.

Order of one pass:

1. Under the state lock, one synced write: the marker becomes (B, canonical hash of B), and the pass key is
   written. From here the node refuses reads below B.
2. Per batch: scan up to 4,096 rows without the lock (`scanRangeLimit`, which materialises the rows and closes its
   iterator, **V**; no snapshot: nothing writes rows at heights ≤ B, **I**, T011). Then, under the lock, check that
   the marker is still (B, hash); if so write the batch's deletes and the new cursor in one batch; if not, abandon
   the pass. Next cursor: the last key scanned, followed by `0x00`.
3. After `z`, remove the pass key.

A crash leaves at most rows that are no longer needed, and a pass key that the next start resumes. A pass key
whose B differs from the marker is discarded.

**Format** (**I**, needs sign-off, T012): `db.format` does not change. An older build refuses every read below the
marker, which is the only place rows are now absent. Spec 018 §4.4 has a clause for "a row may now be absent";
data-model §15 is amended to say so for history rows below the start.

### D4. Target and cadence (S4, measured in S5)

- Target `B = min(anchor − N, prunedTo − 1)`, where `prunedTo` is the last block whose reorganisation record the
  commits have pruned. No pass while `prunedTo` is absent. This is what keeps the start below anything the head can
  move back over, also after an operator lowers `record-blocks`.
- A pass starts when `B − start ≥ K`, `K = N / 10`; the runner looks once a minute.
- Between batches the pass pauses as the chain-history maintenance does (20 ms, `HistoryMaintenance.Pace`).
- After a family is swept, `compactRange` over each swept key segment with a pause between segments (the existing
  pause is `history.prune.compaction-pause`, 2 s). The chain-history compaction's 256 first-byte slices do not suit
  `y`, whose first byte is a path length: the segments are chosen by the cursor instead (T017).
- The first pass after the setting is applied raises the marker at once, removes most of the history, and needs
  free disk for compaction. The start-up log says how many blocks of history it will remove.
- Disk in steady state is about the window, plus K, plus what arrives during a pass, plus compaction lag.

Measured: 1.6 kB of compacted history per block on ETH 0 to 1.0M (spec 018 data-model §15). Estimates for T021 to
replace: 2.5 MB per block raw on ETH mainnet; a scan of about 1.8 TB every nine days at N = 648,000 (roughly
2 MB/s); a lock hold of a few milliseconds per batch.

### D5. The reader re-check (S2)

A read of a block that the start has overtaken does not simply miss (**V**). With the row it needs deleted, it
finds the next row of the position (or the live row) and the hash fails: `Fault.Damaged`. At the root,
`hasTheRoot` turns false: "no longer of the chain", or `RootDamaged` with an ERROR when the view opens.

- `PastState.nodeAt`: before a mismatch is reported and before `hasTheRoot` is consulted, if the block is below
  the current start, throw `StateUnavailable(cause = BeforeHistory(start))`. `PastState` is given a
  `() => Option[BigInt]` that reads the marker.
- `viewOfThePast`: re-read the marker after `hasTheRoot` fails, before choosing `RootDamaged` or `NotOnTheChain`.
- A read whose hashes match stays valid. A missing marker refuses too.
- Not racy (**I**, T007): the synced marker write completes before any delete, so a reader that saw a deletion
  reads the new marker.
- `StateRead` already maps this fault to the before-history error (**V**). The checkpoint export then reports
  "state not held" for an export the start overtook.

Inert until something raises the marker, and correct on its own: a start that moves for today's reasons (D3 of
the spec's Context) can overtake a reader in the same way.

### D6. Concurrency (S3, S4)

- The state lock for the marker write and for each delete batch; never for the scan, a wait or a compaction.
- A head move cannot reach B (D4's target).
- `drop-history` runs at start-up, before the runner. After a clear or a new genesis the per-batch check ends the
  pass.
- The runner is its own, started and stopped where `startHistoryMaintenance` and `stopHistoryMaintenance` are
  (pause included), and not gated on the chain-history prune's `owed`. Shutdown cancels compactions (**V**).
  Whether the fence stops it is open (Q2).
- Kill points for T010: before and after the intent; inside and after a batch; between `y` and `z`; before and
  after the end write; in each compaction segment.

### D7. `eth_capabilities` (S1)

Today (**V**, `EthBlocksService`): an archive reports `oldestBlock = 0`, a `basic` node `head − pruning.history`.
Add `PathStateStorage.oldestStateServed` and use it for `state` and `stateproofs`:

| Mode | `oldestBlock` | `deleteStrategy` |
|------|---------------|------------------|
| archive, `all` (a late start included) | the marker | none |
| archive, `rolling` | the marker | window N |
| `basic` | what the records reach: from `prunedTo − 1`, the reverse-hop bound and the origin (**I**, T002) | window of the retained distance |

No other RPC answer states the oldest state (eth/69's `earliestBlock` is about block history).

### D8. Metrics and logs (S4)

Gauges `db.state.history.retention.blocks`, `db.state.history.prune.target`, `db.state.history.prune.lag.blocks`;
counters `db.state.history.prune.rows`, `.scanned`, `.passes`. `db.state.history.first` exists. Log tag
`[STATE-HISTORY]`; at start-up the retention, the start and the pending target.

## Slices

Each is one PR into `staging`, mergeable alone, and safe if the next never lands.

| Slice | Content | Review |
|-------|---------|--------|
| S1 | `eth_capabilities` reports the real start (D7) | `conduit`, `vault` |
| S2 | The reader re-check (D5) | `vault`, `forge`, `beacon` |
| S3 | `HistoryRowPruner`, its keys, the delete rule and the kill-safety tests; not wired (D2, D3) | `vault` |
| S4 | The setting, the runner, compaction, metrics, operator documentation (D1, D4, D6, D8) | `vault`, `forge`, `beacon`, `conduit` |
| S5 | Measurements; the cadence and the disk bound set from them (SC-002, SC-005) | `vault` |
| S6 | `since-block` (FR-017) | `vault`, `forge`, `beacon` |

S1 and S2 can start now. S3 onward wait for spec 018 §15's open live tasks (T356, T361), so that the archive's read
path is settled before a pruner is added under it.

## Open Questions

| # | Question | Settled by |
|---|----------|------------|
| Q1 | The exact reach of a `basic` node, to the block | T002: a test that reads at the reported block and one below |
| Q2 | Does the fence stop the runner | Reading the fence's steps in `StdNode`, and a fence test (T016) |
| Q3 | Should a checkpoint export refuse a block that a pass will soon overtake, or run and report "state not held" if it loses | The maintainer; the plan assumes the second |
| Q4 | Does segment compaction return the space on `y` and `z` | T017: a RocksDB test that measures the family's size |
| Q5 | How long a pass takes, and what it costs import | T021 |
| Q6 | Is a row absent below the marker within format 1 | The maintainer's sign-off on the amendment to data-model §15 (T012) |

## Complexity Tracking

| Departure | Why | Simpler alternative rejected because |
|-----------|-----|--------------------------------------|
| A full scan of the history per pass | Rows of one age are spread over the whole key space | An index by height is a format addition that could cost more than the rows it finds; a compaction filter is native code in the storage engine |
| Two new AppState keys | A pass must resume after a kill, and owed compaction must not be forgotten | Recomputing the cursor from the data would rescan the history on every start |
