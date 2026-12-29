# Feature Specification: State History Retention — a Rolling Window for Archive Nodes

**Feature Branch**: one branch per slice (plan.md, Slices)

**Created**: 2026-12-26

**Status**: Active (2026-12-26). Slice 1 is in (`eth_capabilities` reports where the state begins); slice 2 is in (a reader the start overtakes is refused as before the history), and the pruner waits for the open live tasks of spec 018 §15 (T356, T361).

**Input**: Backlog item B-1200: "State history: a rolling window (keep the last N blocks of archive rows) and a
since-block start, as Nethermind's FlatDb.HistoryRetention offers", opened by the comparison with Nethermind 2.0
(B-1199) and started on the maintainer's instruction, 2026-12-26: "the new operator controls like b1200 are good finds
that make the product better as well".

## Context

A fukuii node keeps state in one of two ways (spec 018, data-model §4.6 and §15).

- `pruning.mode = "basic"`: the state of the head, and enough reverse records to answer for the last 64 to 512 blocks.
- `pruning.mode = "archive"`: the same, plus a **state history**: for every trie node a block changed, the node as it
  was before that block. The state of any block from the start of the history to the head is read out of it. The
  history only grows.

Nothing lies between them. An operator who wants "the last three months of state" for an indexer, an explorer or a
tracing endpoint has to run a full archive and pay for all of it. Nethermind 2.0 offers that middle
(`FlatDb.HistoryRetention = None | Rolling | SinceBlock`); go-ethereum's path scheme offers a fixed number of blocks
(`--history.state`).

What an archive costs here, measured (spec 018 data-model §15, ETH blocks 0 to 1.0M): the history's rows are about
1.6 kB per block once compacted, on blocks that are nearly empty. For ETH mainnet at today's block sizes the same
section estimates 2.5 MB per block before compression, unmeasured. Ninety days is 648,000 blocks on ETH.

### What the history looks like (from `vault`'s analysis, 2026-12-26)

- A history row is keyed by **trie position first and block height last** (column families `y` for accounts, `z`
  for storage). Rows of one age are therefore spread over the whole key space: there is no range of keys that holds
  "everything older than block B". Removing old rows means reading the history through.
- A row written at height `h` is the node as it was *before* block `h`. It serves reads of blocks below `h`, and no
  read of block `h` or later.
- One marker, `state.archive`, names the lowest block the node answers for. A read below it is refused before any
  row is looked at, with the message that names where the history begins.
- A reader finds a node by one bounded seek in the history and, when the history has no row, one read of the live
  state, checked against the hash its parent names.
- The reverse records that a reorganisation needs (column family `v`, at most 65,536 blocks on an archive node,
  fewer where finality shortens them) are a separate thing, pruned by range inside each commit. They are gone long
  before a row leaves a window of months, so they cannot tell a pruner which rows to remove.
- The start of the history is not fixed today either: a reorganisation that goes back by records written before
  the node was an archive lowers it, and `drop-history`, a permitted `allow-clear` or a new genesis end one history
  and begin another.
- An existing defect, found on the way: `eth_capabilities` reports `oldestBlock = 0` for an archive node whose
  history begins later (a node that was synced by SNAP, or switched from `basic`), and `head − 64` for a `basic`
  node whose records reach 512 blocks.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - An operator keeps the last N blocks of state history (Priority: P1)

An operator runs an archive node for an application that reads recent history: balances and storage at past blocks,
`eth_getProof`, `eth_call` at a past block, traces. They set the history to a rolling window of N blocks. The node
answers every state read from `head − N` to the head exactly as a full archive does, refuses older ones with the
message it already uses below the start of its history, and its disk use for state history stops growing with the
age of the chain.

**Why this priority**: it is the feature. Everything else in this spec exists to make it safe.

**Independent Test**: import a chain of several windows' length under a rolling window; compare every state answer
inside the window with a full archive of the same chain; ask below the window and read the refusal; measure the
history's size after the pruner has caught up.

**Acceptance Scenarios**:

1. **Given** an archive node with a rolling window of N blocks whose head is at H, **When** a state read names a
   block in `[H − N, H]`, **Then** the answer is byte-identical to the answer of a full archive node of the same
   chain.
2. **Given** the same node, **When** a state read names a block below the start of its history, **Then** it is
   refused with the existing "the state history of this node begins at block X" error, and X is the block the node
   reports as its oldest. (A trace of block X reads the state of X − 1, so traces begin one block above the start,
   as they do today.)
3. **Given** the same node, running, **When** the head advances, **Then** the start of the history follows it, the
   rows that no retained block can read are removed, and the history's size stays within a stated bound of the
   window's size.
4. **Given** a node with the default settings, **When** it is upgraded to a release with this feature, **Then**
   nothing changes: an archive keeps everything, a `basic` node is as before.

---

### User Story 2 - Pruning never produces a wrong answer or a damaged-store report (Priority: P1)

A read that is under way when the start of the history moves, a crash in the middle of a pruning pass, and a
reorganisation near the head must each leave the node either answering correctly or refusing clearly. In
particular a read just below the new start must not report the store as damaged. It can meet a removed row in three
ways: it finds a later row of the same position, or the live row, and the hash its parent names does not match; or
the root check itself fails. Each must be answered as "before the history".

**Why this priority**: a wrong historical answer is silent, and a false damage report stops a node. Either would
make the feature worse than not having it.

**Independent Test**: run readers at the edge of the window while the pruner runs; stop the process at each step of
a pass and restart; reorganise at the maximum depth the node follows while a pass runs.

**Acceptance Scenarios**:

1. **Given** a read of a block that falls below the start of the history while the read is in progress, **When**
   the read meets a hash that does not match, or its root check fails, **Then** it answers "before the history" and
   reports no damage. A long checkpoint export overtaken by the start ends the same way, as "state not held".
2. **Given** a process stopped at any point of a pruning pass, **When** the node restarts, **Then** the history
   start it reports is one it can fully answer from, the pass resumes where it stopped, and no row needed by a
   retained block was removed.
3. **Given** a reorganisation as deep as the node follows, **When** it happens during or after a pass, **Then**
   every block the node moves back over still has its state, and the history above the start is intact.

---

### User Story 3 - An operator can see and change the window (Priority: P2)

The operator can read, from the node, where its state history begins, how far the pruner is behind, and how much
it has removed. They can shorten the window (the node prunes down to it), lengthen it (the node keeps more from now
on; what is gone stays gone), or go back to keeping everything from now on. A setting that cannot be honoured is
refused at start with a message that says why.

**Why this priority**: an operator control that cannot be observed or changed safely is half a control.

**Independent Test**: start with each valid and invalid combination of settings; read the reported start and the
pruner's metrics; change the window in both directions across restarts.

**Acceptance Scenarios**:

1. **Given** a window shorter than the node's reorganisation records, or a retention other than "all" on a `basic`
   node, **When** the node starts, **Then** it refuses to start and names the setting and the bound.
2. **Given** a running node, **When** `eth_capabilities` (and any other answer that states the oldest state the
   node serves) is read, **Then** it names the actual start of the history: for a rolling archive, for a full
   archive whose history begins after genesis, and for a `basic` node.
3. **Given** a window lengthened from N to M > N, **When** the node restarts, **Then** the start of the history
   does not move down, and the history grows until it is M blocks deep.

---

### User Story 4 - An operator keeps state history from a named block on (Priority: P3)

An operator who cares about everything since a known point (a contract's deployment, a fork) names that block. The
node removes history below it once, and keeps everything from there.

**Why this priority**: the same machinery with a fixed target. Useful, not needed for the first release of the
feature, and it adds one question the rolling window does not have (a node whose history begins above the named
block).

**Independent Test**: name a block on a node whose history begins below it, and on one whose history begins above
it; read the reported start.

**Acceptance Scenarios**:

1. **Given** a history that begins below the named block, **When** the node runs, **Then** the start of the
   history rises to the named block once the head is far enough above it, and never further.
2. **Given** a history that begins above the named block (a node synced by SNAP later than it), **When** the node
   starts, **Then** it starts, warns once, and reports its actual start.

### Edge Cases

- The window is shorter than the history the node has when the setting is first applied: the first pass removes
  most of the history. It runs in the background, in bounded batches, and the node follows the chain meanwhile.
- The node is behind the chain (catching up, or importing): the start follows the node's own head, not the
  network's.
- The head moves back (a reorganisation): a pruning pass has raised the start only to blocks the head cannot move
  back over, so it never has to come down for one. The existing lowering, for a reorganisation that uses records
  written before the node was an archive, stays as it is.
- The reorganisation records reach further back than the setting says (the operator lowered `record-blocks`, and
  commits have not pruned the older records yet): the start is not raised past what those records can still
  reverse.
- The history is ended while a pass runs (`allow-clear`, a new genesis): the pass notices before its next batch and
  stops.
- A read is refused for another reason than its depth: the history-read pool is full ("ask again"), the bodies a
  trace needs are not held, the history was dropped. These answers are unchanged and come as today.
- A node switched from `basic` to archive, or synced by SNAP or from a checkpoint, has a history that begins at
  that moment: a window longer than that history is filled as the head advances; nothing is back-filled.
- Traces need block bodies, and a lookup by transaction hash needs the transaction index. Those are kept by
  `fukuii.history.*`, a different setting. A state window longer than the body window gives state reads without
  traces below the body window; the documentation says so, and the node does not refuse the combination.
- Rows of the storage of a contract destroyed long ago that are not history rows (dead rows of the live state) are
  not this feature's to reclaim.
- A history row removed frees disk only after compaction. The space reported as reclaimed is what compaction has
  returned, not what was deleted.

## Requirements *(mandatory)*

### Functional Requirements

**The setting**

- **FR-001**: An archive node MUST accept a state-history retention of `all` (today's behaviour, the default),
  `rolling` with a number of blocks N, and, in a later slice, `since-block` with a block number and hash.
- **FR-002**: The window is stated in **blocks**. The documentation gives the block counts for common durations on
  each chain (90 days: about 648,000 on ETH, about 598,000 on ETC).
- **FR-003**: The node MUST refuse to start, naming the setting and the bound, when: a retention other than `all`
  is set under `pruning.mode = "basic"`; N is smaller than the reorganisation records an archive keeps
  (`state.archive.record-blocks`, 65,536 by default; that setting is already required to cover `pruning.history`);
  a key that belongs to another retention is set; a `since-block` hash contradicts the canonical header the node
  holds for that number (a block the node does not hold cannot be checked, and is not refused).
- **FR-004**: With the default settings every node MUST behave exactly as before this feature: no row removed, no
  marker moved, no new work on the write path.

**What is kept and what is answered**

- **FR-005**: With a rolling window of N and the head at H (the block whose state the node holds), the node MUST
  answer every state read of a block in `[max(S, H − N), H]`, where S is where its history began, byte-identically
  to a full archive: balance, nonce, code, storage, `eth_getProof`, `eth_call`, `eth_estimateGas`,
  `eth_createAccessList`, `eth_simulateV1`, the same reads through GraphQL, a checkpoint export of such a block,
  and the `debug_trace*` and `trace_*` methods from one block above the start, where the bodies they need are
  held.
- **FR-006**: A read below the start of the history MUST be refused with the existing before-history error, which
  names the start. No new error is introduced.
- **FR-007**: A pruning pass MUST only ever raise the start of the history. Lengthening the window or returning to
  `all` keeps the current start; nothing is back-filled. The ways the start moves today (lowered by a
  reorganisation over pre-archive records; a new history after `drop-history`, a permitted `allow-clear` or a new
  genesis) are unchanged.
- **FR-008**: `eth_capabilities`, and every other answer that states the oldest block whose state the node serves,
  MUST name the actual start: the history's start on an archive node (rolling or not), and what the reverse records
  reach on a `basic` node. This corrects the existing defect whether or not a window is set.

**Pruning**

- **FR-009**: The start of the history MUST be raised, durably, **before** any row below it is removed. A crash at
  any point leaves at most rows that are no longer needed; it never leaves a start the node cannot answer from.
- **FR-010**: Rows MUST be removed by a resumable background pass over the history that deletes a row when, and
  only when, no block at or above the start can read it. The pass works in bounded batches, records its position,
  resumes after a restart, and yields to block import.
- **FR-011**: The start MUST never be raised to a block the head can still move back over: the target is the
  lower of `H − N` and the last block whose reorganisation record has been pruned. Raising the start, and each
  batch of deletes, are made under the lock that guards the state, and each batch first checks that the start is
  still the one the pass set; reading the history to find rows is done without it. The pass never waits or
  compacts under the lock.
- **FR-012**: A reader MUST re-check the start of the history before it reports a node whose hash does not match,
  or a root that fails its check, and answer before-history if its block is now below the start. It MUST NOT
  report damage, or "no longer of the chain", for a row the pruner removed. A read whose hashes match is valid
  whatever the start has become.
- **FR-013**: The pass MUST NOT change the bytes of any history key or value, the database format version, the
  write path, the reversal of a block, or anything a `basic` node does. It adds metadata keys of its own (its
  target and position), which are removed with the history. That a history row may be absent below the start is
  written into spec 018 data-model §15 as part of format 1.
- **FR-014**: While passes and compaction keep up with the chain, the disk the history uses MUST stay within a
  stated bound above the window's own size (the plan sets the bound from the pass cadence; the analysis estimates
  ten percent), and the space MUST actually be returned by compaction, paced so that it does not stall import. The
  node reports rows removed and how far a pass is behind; it does not promise a figure for bytes reclaimed.

**Operating it**

- **FR-015**: The node MUST report, as metrics and in its start-up log: the retention in force, the start of the
  history, the block the pass is working toward, rows removed, and how far the pass is behind.
- **FR-016**: Shortening the window prunes down to it; lengthening it keeps more from then on; both take effect at
  a restart and need no other operator action.
- **FR-017** *(later slice)*: `since-block` MUST raise the start to the named block once the head is far enough
  above it (FR-011), and never above it. A node whose history begins above the named block starts, warns once, and
  reports its actual start.

### Key Entities

- **State history**: for each trie node a block changed, the node as it was before that block, keyed by trie
  position and height. Read to answer for a past block.
- **History start** (`state.archive` marker): the lowest block whose state the node answers for.
- **Retention**: `all`, `rolling` (N blocks) or `since-block` (a named block): the rule that decides the history
  start.
- **Pruning pass**: one resumable sweep of the history toward a target start, with a recorded position.
- **Reorganisation records**: what the node needs to move its head back; a separate, shorter window that bounds
  the smallest N.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: On a recorded chain, every state answer inside the window of a rolling node equals the answer of a
  full archive node of the same chain, for every method of FR-005, at the window's edge and at the head.
- **SC-002**: After the pass has caught up, the history's size on disk is no more than the stated bound above the
  size of a history that holds exactly the window (FR-014), and stays there over a run several windows long.
- **SC-003**: Stopping the process at every step of a pass, and restarting, never yields a wrong answer, a
  refused read inside the window, or a damage report (kill-safety suite; zero failures).
- **SC-004**: Readers running at the edge of the window during a pass see only correct answers or the
  before-history error: zero hash mismatches, zero damage reports.
- **SC-005**: Block import on a rolling node is no slower than on a full archive node by more than a stated margin
  (the plan sets it), measured with a pass running beside the import: the offline import of spec 018 §15 runs no
  history maintenance, so it needs a harness that does. The write path's bytes are unchanged.
- **SC-006**: With default settings, the database of a node before and after the upgrade is byte-identical for the
  same chain (the format fixtures of spec 018 pass unchanged).
- **SC-007**: An operator can tell from one RPC call and from the metrics where the node's state history begins;
  the value matches the lowest block a state read succeeds for.

## Assumptions

- The window is a property of an **archive** node. A `basic` node's 64 to 512 blocks are reverse records, a
  different mechanism with its own setting, and stay as they are.
- N has a floor of the reorganisation records (65,536 blocks by default, about nine days on ETH). An operator who
  wants less history than that wants `basic`.
- Blocks, not days: the node does not convert. A block count is exact on every chain and across slot-time changes.
- No state history is back-filled, by this feature or any other today (spec 018 data-model §15 names it as future
  work). A node gets a window's worth of history by running for a window's length.
- The same rule holds on both chain families. Finality (ETH) only shortens how far the head can move back; it does
  not change the floor on N.
- The pruning pass follows the pattern of the existing chain-history pruner (an intent, a cursor, bounded batches),
  not the per-commit range delete of the reverse records.
- Two designs were considered and set aside in the analysis: an index of rows by height (a format addition that
  could cost more than the rows it finds) and a compaction filter (native code in the storage engine). The plan
  records the reasons.
- Slices: the rolling window, the reader re-check, the metrics and the `eth_capabilities` correction first;
  `since-block` after it.
- This spec adds to spec 018 §15 and changes none of its format. Implementation starts after that section's open
  live tasks (T356, T361) are done, so that the archive's read path is settled before a pruner is added under it.
- Review: `vault` (storage, write order, kill-safety), `forge` and `beacon` (what the history means on each chain
  family), `conduit` (the RPC answers).
- Consensus never reads the state history: block execution and fork choice use the live state and the
  reorganisation records, and peers are served state for 128 blocks, records first. The readers of the history are
  the RPC surface, GraphQL and the checkpoint export.
