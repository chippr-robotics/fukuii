# Data model: spec 018, Track C (the unified path-live layout)

*Phase 1 artifact of [plan.md](./plan.md). This file holds Track C's formats and design record; Track E's engine sub-stores, segment format and `StorageMetrics` gauge list are added when Track E's design starts.*

**Status** (2026-11-21): the design Track C is built to. Slices C1 to C6 are merged (plan.md, "Status"), so most of
what follows exists in code; C7 is running its live gates, and C8a and C8b (the deletions, and the guard flag's removal)
have not started. The design passed S0 review rounds 1 and 2 before code (2026-11-06 and 2026-11-07: `beacon` for ETH,
`forge` for ETC; the three round-1 REJECTs resolved, round 2 had no REJECT, and every SIGN WITH CHANGES of both rounds is
applied; the records are in [implementation-log.md](./implementation-log.md), "S0 record (round 1)" and "S0 record
(round 2)"), and each reviewer verified the applied changes at the owning slice's PR (plan.md, "S0 prerequisites per
slice"). Author: `vault`. Evidence base: the `wt/plan-018-021` tree at staging `49dd46d1b` (v0.10.47); file:line
references are to that tree unless a section names a later one, and "today" in the design record means that tree,
before Track C. Notes of the form *"(C2a part 2 as built, date)"* say
how a slice built that piece; the built code is the authority where the two differ. Section numbers are cited from
code comments ("dm 6.4", "data-model 7.0") and are never renumbered.

**Decisions in force** (the user's, 2026-11-06; plan.md, "Decision log"): the track is item 8,
then 6, then item 10 as ONE gate for both chains, on RocksDB with today's `DataSource`; Option Y (path nodes in place,
per-block changesets in the same batch, an in-memory overlay of recent blocks, reference counts retired) reconfirmed after
the size estimate; **write-through confirmed** (the disk layer is the canonical head; state, BlockDiff, anchor and best
pointer in one batch; no journal); changeset keyed by block hash with prior and new values, a version byte and a record
kind, local part only; spec 017 parked but a decorator must see every node read; checkpoint import onto the unified layout is
funded and required; **two pruning modes (`basic`, `archive`) on both chains, and `inmemory` is retired**, which closes its durability gap by removal.

**Standing rule (user, 2026-11-06):** ETH and ETC share one infrastructure; ETH is the build target and ETC comes along; the
end state is one configurable, efficient EVM execution layer; no multi-stage transitions; the client is not in production
and nothing external depends on earlier versions. Consequences used throughout: **ETC moves onto the unified layout in this
track and the Hash scheme is retired in it** (no 10a/10b split); **there is no legacy-datadir machinery** (a datadir without
the layout marker is refused at start with a resync message; no adoption, no migration, no legacy reader); **no flag ships
default-off for a release**: the only flag is a short-lived in-development guard that keeps staging green between PRs and is
removed, with the Hash-scheme code, in the track's last slice. Consensus rules still differ per chain by config
(`forBlock` versus `forTimestamp`); only the storage infrastructure is shared. Mid-copy datadirs are refused like any
other unmarked datadir.

**Write-through** (the reading of "in place in the same batch" the user confirmed): the disk layer is always the state of the
canonical head, and the overlay holds only what is not the head. A disk layer that lags the head by N blocks (geth's pathdb)
would need a journal and re-execution after a crash and would break "a block's state exists iff the block does" (#1465,
`StateStorage.scala:27-38`). That variant is not designed.

---

## 1. The model in ten lines

1. After the track every chain (ETH and ETC alike) keeps its state in two families, `t` (account trie) and `u` (storage
   tries), one node per position `(owner, nibble path)`, rewritten in place. CF `n` is no longer a state family.
2. The **anchor** is the one block whose state the disk layer holds. It is stored in AppState and moves only in the same
   atomic batch as the in-place writes it describes.
3. Every block that is promoted (becomes part of the head's ancestry on disk) writes a **BlockDiff** record to the new CF `v`
   in that same batch: for each position it changed, the prior and new node bytes.
4. A block that is executed but not canonical (an Engine API `newPayload`, a side branch) is a **forward layer** in memory:
   the same `BlockDiff` structure, never written to `t`/`u`, kept by block hash with a parent link.
5. A **view** of any block within reach is: forward layers (newest first), then the reverse index of the blocks above the
   fork point (earliest prior wins), then disk. The head's view is just disk.
6. Moving the head is: reverse the old branch (newest first), then forward the new branch (oldest first), in one batch with
   the best-block pointer and the canonical index. The plan is made **from the anchor's own records**, never from the
   canonical index, and every in-place batch runs under one state lock with an anchor compare-and-set (7.0). It needs no
   re-execution for blocks whose diff is known.
7. Reads are verified: a node read at a position must hash to what its parent says. A mismatch is classified **stale** (the
   head moved under the view) or **corrupt** (it did not); only corrupt feeds the audit's delete. Stale, unavailable,
   too-deep and record-guard conditions are typed faults outside `MPTException`, never a verdict on a block (6.3).
8. Reference counts, snapshots (`sn`), death rows (`dr`) and abandon records (`bd`) are retired with the Hash scheme.
   Pruning deletes BlockDiffs below the retention floor inside the next block's batch (`basic`); `archive` keeps them (4.6).
9. There is no shutdown journal. A crash loses only the forward layers; the disk layer is exact, and a block that was
   executed but not promoted is **re-executed locally** from its nearest state-available ancestor, with no peer needed
   (Part 2, D).
10. The consensus code (hashing, RLP, trie algorithms, rewards, fork rules) is byte-for-byte what it is today on both
    chains. Only where nodes live and how they are addressed changes. The hash-keyed `MptStorage` default survives as the
    store for ephemeral list tries (transactions, receipts, ommers) and tests, over `EphemDataSource`.

---

## 2. Column families and keys (after the track, both chains)

| CF (namespace byte) | Key | Value | Status |
| --- | --- | --- | --- |
| `t` `StateTriePathNamespace` | `HP(path)` | node RLP | Unchanged encoding, now **live state**. Written by SNAP, healing and, after hand-off, by block commits. |
| `u` `StorageTriePathNamespace` | `owner(32) ++ HP(path)` | node RLP | As `t`. `owner` is `keccak256(address)`. |
| `v` **new** `StateChangesetNamespace` (byte `v`; taken today: `r h b n c w s k i f l m d a g q p t u j`) | `kind(1) ++ number(8, BE) ++ blockHash(32)` | undo or redo record (section 4) | **New.** Created empty on first start (RocksDB opens with `setCreateMissingColumnFamilies`, as for BlockAccessList in 0.9.0: `Namespaces.scala:53-55`). |
| `y`, `z` **new** (B-1149) | a position and a height (15.1) | what the row of `t` or `u` held before that block | **Archive only**, empty under `basic`. Section 15. |
| `s` AppState | `state.anchor`, `state.layout` (section 5) | strings | **New keys**, same string-valued convention as `BestBlockHash` (`AppStateStorage.scala:677-723`). |
| `n` `NodeNamespace` | node hash | wrapped node, `sn`/`dr`/`bd` rows | **Retired as a state family.** Nothing writes or reads it (genesis goes to `t`/`u`, 5.4). The namespace stays in `Namespaces.nsSeq` as an empty column family, because RocksDB must be opened with every family a datadir has; no datadir created by this layout has rows in it. |
| `d` `FlatSlotNamespace`, `a` `FlatAccountNamespace` | unchanged | unchanged | Never read by execution (research F3). `a` has no writer; `d` had SNAP until B-1252 and is now empty on a new datadir. Both are still cleared with the state. |

`HP(path)` is `HexPrefix.encode(nibbles, isLeaf = false)` (`HexPrefix.scala:13-24`): the empty path is `0x00`, one nibble
`a` is `0x1a`, two nibbles `a,b` are `0x00 0xab`, three `a,b,c` are `0x1a 0xbc`. **The keys are not prefix-ordered**: the
children of path `[a]` are `00 ax`, nowhere near `1a`. So no range scan or `deleteRange` can enumerate "the subtree under a
position", and every batch below uses point deletes (`PathNodeStorage.scala:154` says the same). **One owner's rows are
contiguous**, though: every `u` key starts with `owner(32)`, so a prefix scan of CF `u` lists all rows of one storage trie
in some order. 3.6 uses that, and not a walk of the trie, to find the rows of a trie that is being replaced.

The **empty trie has no rows**: a trie root is stored iff the trie is non-empty, so an absent row at `(owner, [])` means the
empty trie (root `EmptyRootHash`). An account trie with an empty genesis alloc has no `t` row; a storage trie that empties
loses its root row in the same batch (a vanished position). Every check that reads the root row (I4, 7.3) accepts "absent
and root equals `EmptyRootHash`".

A node is *stored* at a position iff its RLP is at least 32 bytes, or the position is a trie root (empty path). Smaller
nodes are embedded in their parent and have no row. This is the rule `StackTrie.finalise` and `NodeCapper.capNode`
(`RlpHashingVisitor.scala:27-33`) already apply. The position of a leaf or an extension is the path *to* the node, not
including its own key, which is what `StackTrie` emits.

---

## 3. The in-memory unit: `PositionKey` and `BlockDiff`

```scala
// mpt/ : defined there so the stateless closure gains no db/ import (spec 018 DC-8)
opaque type NibblePath = Array[Byte]            // one nibble per byte, 0x00..0x0f

// db/storage/pathstate/
final case class PositionKey(owner: Option[ByteString], path: NibblePath)   // owner = keccak(address) for a storage trie
final case class Change(prior: Option[Array[Byte]], next: Option[Array[Byte]])  // RLP bytes; None = no stored node
final class BlockDiff(
    val blockHash: ByteString, val number: BigInt, val parentHash: ByteString,
    val preStateRoot: ByteString, val postStateRoot: ByteString,
    val changes: Map[PositionKey, Change],        // ONE entry per position: prior as of block start, next as of block end
    val byHash: Map[ByteString, Array[Byte]]      // keccak(rlp) -> rlp of the `next` nodes, so get(hash) works on the overlay (section 9)
)
```

*(C2a part 2 as built, 2026-11-11.)* `PositionKey` landed with the read side, ahead of the rest of this unit (C3a), as
`PositionKey(owner: Option[ByteString], hp: ByteString)` in `pathstate/PositionKey.scala`: `hp` is `HP(path)`
(`NibblePath.key`). Held encoded, two keys are equal when they name the same position, which the opaque array could not
give (C1), and `rowKey` is the row's key in its column family with nothing encoded twice (`hp` in `t`, `owner ++ hp` in
`u`). The record's byte layout (section 4) is unchanged: it never depended on the Scala type.

*(C1, 2026-11-11.)* `NibblePath` is an array underneath, so it compares by identity: `PositionKey` as written above would
give two equal positions two different `Map` keys. C3a keys `changes` by the store key instead (`NibblePath.key`, the
`HexPrefix` bytes as a `ByteString`, with the owner in front for a storage trie) or gives `PositionKey` equality by
content. C1's test oracle keys its rows by `NibblePath.key`.

*(C3a as built, 2026-11-11.)* `BlockDiff` is a case class whose `byHash` is derived (the keccak of each `next`), and
`Change` holds `ByteString`s, so two diffs compare by content. `BlockDiff.validate` holds the writer's rules that can be
read off a diff: rules 2 and 4, a tombstone with no entries, and one more that forge asked for, **the root rule**: the entry
at the account trie's root has a prior that hashes to `preStateRoot` and a next that hashes to `postStateRoot` (an empty
trie has no row), and it is there exactly when the two roots differ. Rule 5 cannot be read off a diff.

Rules. A writer MUST enforce them. The codec (4.2) checks **structure only** (version, kind, flags, sort order, uniqueness,
presence flags, CRC); rules 2, 4 and 5 are writer assertions, checked by the writer's own property tests and by a debug
`BlockDiff.validate`, so a golden vector may legitimately hold any bytes the structure allows.

1. **Coalesced, with the prior fixed at the FIRST event.** Execution persists the trie after every transaction
   (`BlockPreparator.scala:689-693` -> `InMemoryWorldStateProxy.persistState` at `InMemoryWorldStateProxy.scala:84-113` ->
   `InMemorySimpleMapProxy.persist` at `InMemorySimpleMapProxy.scala:53-60` -> one `put` or `remove` per dirty key), so a hot
   node is rewritten many times a block, and a node created by transaction 1 is *reported as an old node* when transaction 2
   replaces it. The staged layer therefore decides a position's prior once, at the first event that touches it in the block:
   if that event reports an old stored node at the position, the prior is that node; if the first event is a write with no
   old node at the position, the prior is **None**, and every later old-node report at that position is an intermediate and
   is ignored. The next is the last new stored node there (or None). A position created and then replaced in the same block
   has prior None, so reversing the block removes it instead of writing transaction 1's intermediate node.
2. **No no-ops.** An entry whose prior equals its next (same bytes, or both None) is omitted.
3. **Logical prior.** The prior is what the parent's *trie* held at the position, not a read of the disk row. A stale row left
   in `t`/`u` by an earlier SNAP pivot (`PathToHashExporter.scala:27-29`) is not part of the diff. Reversing a block then
   deletes a node the block created even if stale junk sat there first. That is the logical state, and it is exact for every
   read the trie can make. **One exception, stated so nobody is surprised (beacon S0 item 1 note):** for an owner in the reset
   set, rule 6 takes the prior of each position from the **physical** row the prefix scan returns, stale SNAP junk included. That
   is harmless: the forward move deletes the junk (it is unreachable), and a reverse writes it back, still unreachable.
4. **Inline rule.** A position is in the diff only when the old or the new node is *stored* (section 2). A node that shrinks
   below 32 bytes has `next = None`; one that grows past it has `prior = None`.
5. **Vanished positions are listed, and only replaced or absorbed nodes are reported.** A position that held a stored node in
   the parent and holds none in this block gets `next = None`. The trie reports an old node only when it is *replaced* (it is
   on the mutation path) or *absorbed* by `fix` (`MerklePatriciaTrie.scala:595,597`). `fix` also **resolves** the child of an
   extension when that child is a branch and stays (`:591`, returned unchanged at `:599`); that live branch is not reported
   (section 8). Today's `toDeleteFromStorage` lists never name an absorbed sibling.
6. **A replaced storage trie removes its old rows, and never fails a block.** A trie under `owner` is *replaced* when the
   account is removed (EIP-161 touch-deletion, SELFDESTRUCT, `deleteAccounts`), when it is recreated, or when its storage is
   cleared while the account stays (Amsterdam's `clearSelfDestructedAccounts`, `BlockPreparator.scala:686`). All three go
   through `InMemoryWorldStateProxy.deleteAccount`, which today only drops the in-memory proxy (`:219-224`) and leaves reference
   counting to collect the nodes. On the unified layout:
   - **Per-block reset tracking.** `deleteAccount` records the owner in the staged layer's reset set (`MptStorage.resetOwner`,
     section 9), at any transaction of the block, as go-ethereum's `stateObjectsDestruct` does. The trigger is the parent's
     storage root being non-empty, not the final state: destroy-then-recreate ends with the account present.
   - **Effect at the persist after the deleting transaction** (`BlockPreparator.scala:685-693`): positions written earlier in
     the block for that owner are removed from the staged layer (their prior stays what rule 1 fixed, their next becomes
     None); positions written by a later recreation (CREATE2 at the same address, possible on ETC since Agharta) survive.
   - **Enumerate by prefix scan of CF `u`**, not by walking the parent's storage trie: the scan lists the owner's rows that
     exist, so a hole in a dead trie (lazy hand-off, spec 022) cannot turn a valid block into a missing-node failure. For a
     view that is not the anchor view, the scan merges the forward layers and the reverse index filtered by owner. It runs at
     diff finalisation, outside the EVM path, through `StateView.ownerRows` (7.0), which bypasses the BAL builder,
     `ImportProfile` and the spec 017 recorder.
   - **The prior of every position of a reset owner is the parent view's row (forge S0 item 5, a reverse-exactness rule).** For an
     owner in the reset set, the prior of each position is **the row bytes the scan returned for the parent view at that
     position, or None when the scan returned none**, and this **overrides rule 1's first-event prior** for that owner. Without
     it, destroy-then-recreate in one block (tx2 SELFDESTRUCT A, tx3 CREATE2 A, possible on ETC since Agharta) would give the
     recreated trie an empty start, so its first write at a position the dead trie occupied reports no old node, rule 1 records
     prior None, and a reverse **deletes** that row instead of restoring the dead trie's node: the restored storage root then
     has holes (a missing node on the next execution, not a wrong root, but not an exact reverse). The next is the last new
     stored node at the position, or None if the position is deleted and not rewritten; an entry whose next equals the scanned
     row is omitted (rule 2). Test (C3b/C6): tx1 writes storage, tx2 destroys, tx3 recreates and writes over a dead position,
     then reverse, and every row of `u` is byte-identical to the parent's.
   - **The bound never fails a valid block.** If the dead trie has more rows than `state.changeset.max-entries-per-owner-delete`
     (or the whole diff exceeds `state.changeset.max-record-bytes`), the deletion is **skipped**: the old rows stay on disk,
     unreachable (every read is hash-verified against its parent, so a leftover row can never be served as state), and the
     block's record is written as an **incomplete tombstone** (4.2, flag bit 1: no entries; any reverse across it is refused
     with `ReorgTooDeep(reason = incomplete)`; **that refusal is required, not optional**, see below). This is go-ethereum's rule (`storageDeleteLimit`, "skip large storage deletion",
     pathdb refuses to revert incomplete history; from memory, verify on `upstream`). The leak is counted
     (`app.db.state.dead-trie.skipped`).
   - **Why the reverse refusal across a tombstone stays (forge S0 item 5).** (i) A tombstone has `entryCount = 0` (4.2), so it
     carries no prior for any position the block changed, not only for the dead trie. (ii) Even with entries, a later block that
     writes a recreated trie over leftover dead rows records prior None there, and reversing past that block would leave the old
     trie with holes. Both make an exact reverse impossible, so the refusal is the contract (go-ethereum refuses the same way,
     from memory, verify).
     **In archive mode (15.5) only the first cause is left**: no tombstone is written for an owner's rows, since their priors are read from the disk. A record that is too large (`RecordSize`) is still a tombstone there, and still refuses.
   - **A tombstone near the head is operationally expensive, so the gate counts them (beacon S0 item 5, forge S0 item 5).** On
     ETH every block is a forward layer first and is promoted at `forkchoiceUpdated`; a tombstone at or near the head turns a
     routine depth-1 reorg into `ReorgTooDeep(Incomplete)` and an escalation (Part 2, D), a multi-hour re-SNAP and a missed duty
     window for a validator. On ETC the same holds for a depth-1 reorg across a tombstoned head. So `app.db.state.record.tombstones`
     must be **0** in EG-4 and EG-15 (Sepolia, Platåberget) and is **recorded** over every ETC import and the Mordor runs, where any
     non-zero count is explained before the bound is frozen; M1 and M15 must show the largest diff and
     the largest rows-per-deleted-owner well below `max-record-bytes` and `max-entries-per-owner-delete` (section 13). Recommended
     and not blocking: when a tombstone is caused by record size alone, keep the computed diff resident as a reverse diff until the
     block is below the finalized block, so only a restart inside that window escalates.
7. **The empty trie** (section 2): the root row of a trie that becomes empty is a vanished position; a trie that becomes
   non-empty creates its root row.

---

## 4. The changeset record (CF `v`)

*(Version 2, B-1145, 2026-12-23.)* Version 1 (keys `blockHash ++ kind`, prior and next both in full, a height index) was
never in a release and is refused; its vectors stay in `baselines/blockdiff-golden-v*.hex` as rejection vectors.

### 4.1 Keys

`kind(1) ++ blockNumber(8, BE) ++ blockHash(32)`, 41 bytes. Siblings at one height differ in the hash.

| Kind | Record | Written | Deleted |
| --- | --- | --- | --- |
| `0x01` | **undo**: what reversing the block needs | in the batch that applies the block | by retention (4.5) |
| `0x02` | reserved for the exportable semantic write set (amendment #2, spec 025). A reader refuses it. | not yet | |
| `0x03` | **redo**: what the block left, so that it can be applied again without being executed | in the batch that **reverses** the block, and at no other time | by retention, with the undo record of the same height |

The number comes first, so the records of a range of heights are one range of keys for each kind: retention needs no index of
heights, and there is none. A reader checks the key's kind, number and hash against the record's.

**How long a redo record is kept**: as long as its undo record. It is not deleted when its block is applied again (reversing
the block once more writes the same bytes). Under `archive` both are kept for ever; only blocks that were reversed have one.

### 4.2 Value layout, version 2

All integers are big-endian; `uvarint` is LEB128, at most 9 bytes. Both kinds have the same header.

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | `version` = `0x02`. A reader MUST refuse any other version; it never guesses. |
| 1 | 1 | `kind`. Equal to the first key byte; a mismatch is corruption. |
| 2 | 1 | `flags`. Bit 0 reserved (entries compressed). **Bit 1 = incomplete**, undo records only (a tombstone: `entryCount` MUST be 0; the diff could not be recorded, 3.6, and any move across the record is refused). A reader MUST refuse a record with an unknown bit set, and a redo record with any. |
| 3 | 8 | `blockNumber`, equal to the key's |
| 11 | 32 | `blockHash`, equal to the key's |
| 43 | 32 | `parentHash` (a reverse walk needs nothing but records) |
| 75 | 32 | `preStateRoot`: the parent's state root |
| 107 | 32 | `postStateRoot`. Before a reverse the row at `(None, [])` must hash to this. |
| 139 | var | `entryCount` (`uvarint`) |
| ... | var | `entryCount` entries, sorted by `(tag, key)` ascending in unsigned byte order, unique |
| end-4 | 4 | `crc32c` of bytes `[0, end-4)` |

An entry begins with `tag` (`0x01` account trie, CF `t`; `0x02` storage trie, CF `u`) and `key` (`uvarint len`, then the **CF
key**: `HP(path)` for tag 1, `owner(32) ++ HP(path)` for tag 2). Then:

| Kind | Rest of the entry |
| --- | --- |
| undo | `shape(1)`; the prior (`uvarint len`, RLP) if bits 0-1 are 1; `crc32c(next)` (4 bytes) if bit 2 is set |
| redo | `present(1)`; if 1, the next (`uvarint len`, RLP) |

`shape` bits 0-1: 0 no prior, 1 the prior in full, **2 reserved** (a delta against the next; refused), 3 refused. Bit 2: the
block left a row. Any other bit is refused, and so is shape 0 (neither side).

**An undo record does not say what the block left**, only the checksum of it. So it has its own type in the code (`UndoRecord`,
not `BlockDiff`): read as a diff whose next is absent it would delete rows. What follows from that:

- **Reverse** needs the undo record alone. Before anything is written: the account trie's root row is hashed and must be
  `postStateRoot`; every position's row must match its `crc32c(next)`, or be absent where there is none. The rows just read are
  the redo record, taken from the virtual disk before the prior is put there, since one batch may reverse several blocks. It
  goes in that batch, so there is no moment with the block reversed and no redo record.
- **Forward** (applying a reversed block again) needs both, with one header and one set of keys. The prior is held to the row
  that is there, and every redo value to the undo record's checksum. A block without a matching redo record is applied from its
  forward layer if one is held, and is otherwise not held: it is executed again. A redo record whose content fails is deleted
  and logged at ERROR; the state is not closed over it, since executing the block makes it again.
- **What a damaged or missing redo record costs.** The refusal says how far the records lead (`heldTo`, the block before it),
  and no state is given up for it alone.

  On **proof of work**, the way back to the old head executes the blocks without a usable record in place, each where it stands,
  and goes on by the records, in one call. It is bounded by the depth of the reorganisation and by nothing else:
  `state.recovery.max-blocks` does not apply. A bound would leave the head part of the way, on a chain lighter than the one it
  left. If one of those blocks fails, the head is left on the last one that did not, and both chains are queued again.

  On the **Engine API** it depends on what is above the fork:
  - no more than `state.recovery.max-blocks` (64) blocks: they are all executed again from the fork, as for any head whose
    state is not held;
  - more: the head goes to `heldTo`, the blocks without records that come next are executed and committed in place, and the next
    fork choice goes on by the records above them. The same holds for blocks the branch got since it was left, which have no
    records either, and where the head is on the branch already, left there by such a step or by the first batches of a move
    that a later one's record refused: blocks with records are not executed again.
  - a block found invalid on the way, at whichever step, takes the head back to the head of the last fork choice followed, as an
    INVALID answer changes no head. Where there is none (after a hand-off or a restart) it stays at the last valid block.

  The limit, on the Engine API: where **more than `state.recovery.max-blocks` blocks of the way have no records**, a fork choice to the branch is
  refused as too long, as a branch never executed is, and ends in a new sync of the state. A damaged
  record whose header can be read is found as it is applied, and the attempt goes on with one block more to execute. Damage of a record is damage of the local disk: no peer can cause it.
- **A redo record above `state.changeset.max-record-bytes` is not written, and never stops a reversal.** The tombstone bound (3.6) is
  still on prior plus next, so a block with an undo record has a redo record within the bound; only a bound lowered since can
  make this happen. A redo record that an earlier reversal of the block wrote is deleted in the same batch.
- **Reverse indexes and views** read priors only.

**What the codec rejects** (structure only), in this order: a key of the wrong length or kind; an unknown version, alone (another
version may lay out everything after it differently); an unknown kind, or one that is not the key's; an unknown flag bit; a CRC
mismatch; a number or hash that is not the key's; a tombstone with entries; then in the entries: an unknown tag, a key that is
no row key of its column family, keys unsorted or repeated, an unknown shape or presence byte, an entry with neither side, a
`uvarint` in more bytes than it needs, a record that ends early, and trailing bytes. A record the reader accepts re-encodes to
the bytes it was read from. The inline rule and `prior != next` (3, rules 2 and 4) are writer assertions and not checked.

### 4.3 Golden vectors

CRC32C is the Castagnoli polynomial (`java.util.zip.CRC32C`); its check value is `crc32c("123456789") = e3069283`. The files are
`baselines/changeset-v2-*.hex`, written by `baselines/ChangesetVectorsV2.java`, which shares no code with the codec.

| Block | Header | Entry | Undo | Redo |
| --- | --- | --- | --- | --- |
| 1 | hash `11*32`, parent `22*32`, pre `33*32`, post `44*32` | account root (`key = 00`), no prior, next `c2 01 02` | `undo-1`, 152 B, `c5cab25a` | `redo-1`, 152 B, `ac506aef` |
| 2 | hash `55*32`, parent `11*32`, pre `44*32`, post `66*32` | storage trie, `key = aa*32 1a`, prior the 37-byte extension `e4 82 00 ab a0 bb*32`, no next | `undo-2`, 218 B, `f880193f` | `redo-2`, 180 B, `274fc953` |
| 3 | hash `77*32`, parent `55*32`, pre `66*32`, post `88*32` | a tombstone, `flags = 02` | `undo-3`, 144 B, `fa504ad7` | none |
| 4 | hash `99*32`, parent `77*32`, pre `88*32`, post `aa*32` | as block 2, with the next `f8 20 cc*32` | `undo-4`, 222 B, `9c5bf05d` | `redo-4`, 215 B, `9fed0f41` |

```
undo-1  02 01 00 | 0000000000000001 | 11*32 | 22*32 | 33*32 | 44*32 | 01 | 01 01 00 | 04 | 91d0ee6d            | c5cab25a
undo-4  02 01 00 | 0000000000000004 | 99*32 | 77*32 | 88*32 | aa*32 | 01 | 02 21 aa*32 1a | 05 | 25 e4..bb | fd40c97b | 9c5bf05d
redo-1  02 03 00 | 0000000000000001 | 11*32 | 22*32 | 33*32 | 44*32 | 01 | 01 01 00 | 01 | 03 c20102         | ac506aef
        ver kind flags  number        hash    parent  pre     post  count tag klen key  shape/present          crc
```

`BlockDiffCodecGoldenSpec` pins them, the key, an empty record, the three widths of a `uvarint` and 200-entry records over both
tries. `BlockDiffCodecSpec` holds the rejection vectors: version 1, the reserved shape 2, unknown shape and flag bits, kind 2, a key
and record that differ in kind, number or hash, and a bad CRC.

### 4.4 Evolution rule: the database's format number

AppState `db.format` is one decimal number for the **whole database**, not for the state alone. This is format **1**.

- **What raises it**: any change to the bytes a released build has written. That is the layout or key of a changeset record
  (a new kind and the reserved delta included, since an older build refuses them), a row key of any column family, the text of `state.anchor`, and the key or the
  value format of any column family.
- **A change of meaning raises it too**, though no byte changes: a new AppState marker an older build would have to honour
  and does not know, a row that may now be absent, an order of writes a start relies on. The question is whether the build
  before would read the database wrongly, not whether it could parse it.
- **What it is not of**: the stratum event store (`<datadir>/pool-events`, `EventOutbox`) is a RocksDB of its own. It carries
  its own version (`EventOutbox.StoreVersion`, key `v` of its `m` family) and refuses every other.
- **A new column family** raises it, but an older build never gets to read the number: RocksDB does not open a database with a
  family it is not given. `RocksDbDataSource` says then that a later version wrote it; a held lock and a corrupt file are told as
  they are.
- **A column family that is no longer used** is still opened by every later release, and dropped only as part of the upgrade of a
  database. A release that merely stopped naming it could not open an earlier database at all, and would call it a later one's.
- **Until the 1.0.0 tag**: every build from B-1145 on stamps `db.format = 1`. A further change of the bytes before the tag
  cannot be told by the number and needs a new `state.layout` stamp, as `path-live-2` was for this one. The two history families of
  B-1149 are added before the tag, change no existing row and need neither: 15.8 says how they are told.
- **What holds a later release to it**: `src/test/resources/spec018/database-format-1/`, every row of a small node's database at
  format 1 with the chain it was made of, and `DatabaseFormatFixtureSpec`.
  - *Reading*: the rows are put in a RocksDB and read by the current build: head, state root, an account, every block by hash and
    number, a move of one block back and forth. The fixture is never written again for format 1, so this binds every later release.
  - *Writing*: the same chain is stored by the current build and compared row by row. A difference fails, but for a short list of
    keys that may differ, each with its reason. It is the sign that the number must be raised, not that the fixture is old.
  - *Covered*: headers, bodies, receipts, the index by number, transaction lookups, code, chain weights, AppState, both tries by
    position, changeset records of both kinds, and one block access list, encoded by hand and not by an
    execution (`h b r i l c w s t u v j`).
  - *An archive's* are held by a second fixture of the same shape, `database-format-1-archive/`, and `DatabaseFormatArchiveFixtureSpec` (B-1149): the history
    `y` and `z` and `state.archive` as well, on a chain that destroys and deploys one contract. Every node of the state of every block is read back from it.
  - *Not covered*: the hash store `n`, flat state `d` `a`, sync progress `g` `q` `p` `f`, known nodes `k`, first-seen times `m`,
    and AppState keys that only a sync, an import or a checkpoint writes. The rule holds for them; no test does.
- **What a release that raises it owes**: it reads every format since 1 and upgrades a database in place. It never asks for a
  new sync. 1.0.0 is the last release that does.
- **How it is raised**: the higher number is written, synced, **before** the first write in the new format. A build that does not
  know the format then never finds such a write under a number it takes for its own.
- **What a build refuses**: a higher number; a number it cannot read; and `state.layout = path-live-2` with no number.

### 4.5 Retention and pruning

**Retention** is a floor under the canonical head: a record is kept while `number > anchor.number - retained`, where
`retained = clamp(max(pruning.history, anchor.number - finalized + state.retention.finality-margin), pruning.history,
state.retention.max-blocks)`. `pruning.history` is 64 (`pruning.conf:15`); `finalized` is the consensus client's finalized
block when a consensus client drives the chain (`ForkChoiceManager.getFinalizedBlockHash`, `ForkChoiceManager.scala:83`) and
is absent otherwise, so ETC keeps `history` and ETH keeps about the finality lag plus a margin (16), bounded by
`max-blocks` (default 512). ETH's finalized block is routinely 64 to 96 blocks behind the head, so a fixed 64 would refuse
reorgs the consensus rules allow (S0 item 3, 3h). When canonical block `bn` is committed, the same batch deletes every record
below the current floor (a catch-up of at most 16 heights per batch following the head, 1,024 after a floor that jumped) and
moves `state.changeset.pruned-to`. *(B-1145.)* **It deletes ranges**: `[kind ++ from, kind ++ until)` for kinds 1 and 3, as
range deletes inside the block's own atomic batch (`DataSourceRangeDelete`), each beginning where the last one ended. So the mark
moves only in a batch that moves the epoch, a crash leaves both or neither, and nothing is ever left below the mark. **The mark
is what says a record is gone**: every walker (the plan of a move, the ancestor window, the reverse index) takes a height below
it as having no record without looking. A batch that reverses a block deletes nothing, and no height that an attempt holds
(`withRecordsHeld`) is deleted. Tombstones
(4.2) follow the same floor. `archive` keeps every record (4.6); `inmemory` is retired.

*(User decision, 2026-11-11.)* **Where there is no finalized block the floor is `state.retention.without-finality`, 512 blocks,
not `pruning.history`.** That is every ETC and Mordor node, and an ETH node whose consensus client has not reported a
finalized block yet. The arithmetic above gave them 64. A proof-of-work chain can be reorganised to any depth its attackers
pay for (ETC by 3,000 to 7,000 blocks in 2020; MESS returns only with Olympia), and a reorganisation deeper than the floor is
refused and the state synced again. So: `retained = clamp(finalized ? anchor - finalized + finality-margin :
without-finality, pruning.history, max-blocks)`. The cost is one record per block kept, 512 against 64.

*(B-1145, 2026-12-23.)* **The offline `import` command writes no record for a block that will be below the floor when it
ends.** It reads its files' last block `L` first; under `basic`, a block below `floor(L)` is committed with no record,
and its batch deletes every record below it and moves `state.changeset.pruned-to` to the block's number
plus one. So a height with no record is always below that mark, and no record is ever left below it, where nothing would
delete it. From `floor(L)` on records are written as for any block, and the finished database is the one an import with
every record leaves. `state.import-incomplete` (`v1:<floor>`) is written in the batch of the first block with no record
and removed in the batch of the first block that leaves the head with a record for every height from its floor up,
whoever commits it. A node refuses to start while it is there, unless `state.import.accept-incomplete` is set.
`admin_importChain`, sync and the Engine API write every record.

### 4.6 The two pruning modes on the unified layout (both chains)

*(B-1149, 2026-12-24: for `archive`, section 15 replaces what this section says of reach, of views and of keeping every record. Design, not built.)*

`basic` and `archive`. **`pruning.mode = "inmemory"` is retired** (user decision, 2026-11-06, which reverses the earlier "keep all
three"): it is **rejected at start on both chains** with a message naming the mode and the two that remain, with no deprecation
window (standing rule). Its durability gap (spec 018 DC-3, INF-006 section 4: `CachedReferenceCountedStateStorage` keeps trie
nodes in an LRU and its `persist()` is a no-op, so a recovered `snapSyncDone` does not imply durable state,
`StateStorage.scala:412-457`, `StateIngest.scala:84-92`) closes by removal: no cache that defers state remains, and
`forcePersist` is deleted with it. `CachedReferenceCountedStorage`, the LRU and `inmemory-pruning-node-caching.conf` are deleted
in C8b with the rest of the Hash scheme. OQ-5's recommendation ("retire") is the outcome. Nothing that existed only for the mode
is designed here: no in-memory undo ring, no persisted tail, no restart-reach rule.

The two modes are one write path with different changeset retention; neither changes how state rows are written, which is always
in place in the canonical batch.

| Mode | BlockDiffs | Reach | Disk | After a restart |
| --- | --- | --- | --- | --- |
| `basic` (default) | persisted in CF `v`, deleted below the retention floor (4.5) | the retained blocks | `retained` diffs | full reach from CF `v` |
| `archive` | persisted in CF `v`, **never deleted** | **moves are unbounded**; views (RPC, trace, SNAP serving) reach `state.archive.view-reach` (default 1024) | grows by one diff per block, about 5 MB at 10,000 changed nodes: tens of GB per day on a busy chain (M1, M9) | full reach |

Because both persist every record in the canonical batch, reach after any crash is the retained blocks (or all of them under
`archive`): a restart head orphaned by a routine depth-1 fork (ETC at 13-second blocks, or a late block on ETH) is followed, not
refused.

**Archive reach and deep PoW reorgs.** ETC's 2019 and 2020 attacks reorganised thousands of blocks (about 3,700 to 7,000), and an
archive node today can follow such a reorg because it keeps every state. So under `archive` a move is not bounded by a reach:
`moveHead` is executed in chunks of `state.move.max-blocks-per-batch` (default 256), each chunk **one atomic batch that moves
the anchor, the best pointer and the canonical index to an ancestor on the way**. An interrupted chunked move is recovered by
I1 rules 2 and 3 (5.1), because each chunk leaves `anchor == best`. Only views are bounded, since a reverse index over
thousands of diffs is not something an RPC read should build. MESS (ECIP-1100) is inactive until Olympia, so nothing else
bounds such reorgs.

**Escalation, never stranding.** `ReorgTooDeep` and `StateUnavailable` are never silent and never a reason to keep a head that
the fork choice has abandoned. Each logs at ERROR with a tag (`[STATE-REORG-TOO-DEEP]`), increments
`app.db.state.reorg.refused`, and takes the escalation route of Part 2, D.

---

## 5. State anchor and layout marker (AppState `s`)

### 5.1 `state.anchor`

String value `v1:<blockHash hex>:<number decimal>:<stateRoot hex>`. It is written in the in-place batch of every canonical commit
and every head move, and by SNAP finalization (7.4). It is the only statement of *which block the disk layer holds*. It never
moves on its own and never without the rows it describes.

Startup reconciliation, invariant **I1**. Let `best` be `BestBlockHash`.

1. `best == anchor`: nothing to do. This is the normal case, because canonical commits write both in one batch.
2. `best` is an ancestor of the anchor within the retained blocks, and every block above it has a complete record
   (no tombstone): reverse-apply down to `best` in one batch (an interrupted `moveHead`, or a chunk of one, whose pointer
   half committed first).
3. `best` is a descendant of the anchor and every block between has a complete record (applied before, then reversed):
   forward-apply.
4. Otherwise: rewind the best-block pointer and the canonical index to the anchor (`BlockchainWriter.setCanonicalChainHead`,
   `BlockchainWriter.scala:185-190`), log `[STATE-ANCHOR] best pointer rewound` at WARN, and let the consensus client or the
   importer drive the node forward again.

**As built (C4b part 4, 2026-11-13; the user's decision of 2026-11-14): rule 4 is the rule, and rules 2 and 3 are
not built.** A block's commit and every
batch of a head move write the rows, the anchor, the best block and the index in one write batch, under the state lock,
after a check that the best block is the anchor, so the pointer is never committed apart from the state and rules 2 and
3 have no crash to serve. A best block that is not the anchor comes from a defect, a datadir written before that check,
or test mode's two-write reset; the anchor's state is what execution proved, and the blocks above it stay stored by hash
(vault, forge; implementation-log.md, "C4b part 4").

**Rule 4 is a startup rule only.** At runtime a refused move never rewinds the pointer to the anchor: on a PoW chain that
would leave the node on the forked chain (forge, S0 item 3b). A runtime refusal returns a typed result and escalates (Part 2,
D). Rule 4 is safe at startup because the node has not yet followed any fork choice since the crash.

**Invariant I6, checked after rule 1 to 4 at every start.** The canonical index from `best` down to `best - retained` equals
`best`'s header ancestry; where it does not, the index is rewritten from the headers (about 64 header reads). The index can
name side blocks while `best == anchor`: side-branch execution writes the number-to-hash entry for every executed block
(`executeAndCommit` -> `saveBatch`, `BlockExecution.scala:686-691` -> `storeBlockHeader`, `BlockchainWriter.scala:96-98`)
before `settleHead` runs, and a crash in that window makes rule 1 report "consistent" while fork choice reads a mixed index
(`BlockchainReader.scala:102-107,149-178`, `BranchResolution.scala:41-47,210-214`).

The pointer has at least ten writers, and more than the first audit found (Part 2, A): each either carries a state move in
its batch under the state lock (7.0), or is a pointer-only hint that cannot move best past the anchor, or falls under the
startup rules.

**I1 is suspended while SNAP is in progress.** `PivotSelector` writes `BestBlockInfo = pivot` when the pivot is chosen, long
before any state is executed (`PivotSelector.scala:427-439`, #1434; `AppStateStorage.isSnapSyncInProgress`, `:239-260`,
documents the same). So before hand-off there is no anchor and best is the pivot. The anchor is created by the genesis commit
on a fresh datadir (5.4), deleted at SNAP start (5.4) or at a checkpoint import start (E.1), deleted by an escalation in the same synced batch as `clearSnapSyncDone()` (Part 2, D), and written again by finalization (7.4). **While there is no anchor, every in-place writer refuses (7.0).** `SnapSyncDone` with no anchor
is not a legal state on this layout and is refused at start as corruption.

### 5.2 `state.layout`: the one layout-version marker

String `path-live-2`. Present means: this datadir's state lives in `t`/`u` with a `state.anchor`, on either chain. It is stamped
with `updateSync` when the datadir is created (in the same batch as the genesis commit, 5.4) and is the only marker of its
kind. There is no second marker for "adopted", "migrated" or "hash layout". (`path-live-1` was the layout before 1.0.0, with version 1
of the changeset records.)

**`db.format`** (4.4) is not a layout marker but the database's format number. It is written in the write that says who created
the datadir (`AppStateStorage.markDatadirCreated`): the genesis commit's own batch on this layout, together with the stamp. Every
way into a datadir begins there: SNAP, a checkpoint import and an offline import all start from a stored genesis, and the
hand-off of a sync (7.4) refuses a datadir without the number. Clearing the state for a new sync leaves it.

`state.followed-head` (B-1177) is the hash of the block the last fork choice's move left the head on, written in each batch of such a
move. It is an addition within format 1: a build that does not know it reads nothing differently, and a stale or missing one only
keeps the head from being moved back to an ancestor until a fork choice to the head is followed. A clear of the state removes it.

Two more AppState keys exist for the escalation route only (Part 2, D): `state.escalation.last` (time and causing head hash, for the
cool-down and the loop guard) and `state.reset-pending` (present between the synced escalation batch and the end of its `deleteRange`
calls; a start that finds it repeats them). Neither is a layout marker, and neither exists on a datadir that never escalated.

### 5.3 Detection rule (FR-016, one rule for both chains): refuse at start

Evaluated once by `StateLayoutGuard`, in `NodeBuilder` where `storagesInstance` is built, before any actor starts and before
`GenesisDataLoader` runs. The existing scheme guards run later and are narrower (`SyncController.scala:476-480`,
`SnapResumePlanner.scala:105-115`) and are deleted with the Hash scheme.

```
format = appState.get("db.format")
if format is higher than this build's, or not a number: REFUSE
layout = appState.get("state.layout")
if layout == "path-live-2":   proceed if format is there, else REFUSE   # they are written in one batch
if layout == "path-live-1":   REFUSE        # before 1.0.0: "needs one sync from the beginning"
if layout is any other value: REFUSE        # a layout this build does not know
# marker absent
if datadirIsEmpty:            stamp "state.layout" with updateSync (with the genesis commit); proceed
else:                         REFUSE
# datadirIsEmpty = appState.getBestBlockInfo() is empty AND no header is stored at height 0
```

**Unnumbered databases.** While `fukuii.state.path-live` is off by default, a datadir of the hash layout from before the number
opens with no number and no refusal. Refusing every one of them is completed by B-069 and B-070, which make this layout the
only one, and is a gate of the 1.0.0 release.

That is the whole rule. A datadir written by any earlier build has genesis stored and no marker, so it is refused whatever its
state: finished SNAP, mid-SNAP, mid-copy, full sync, either chain. There is no adoption, no migration and no legacy reader
(user standing rule, 2026-11-06). It exits non-zero with:

```
This data directory was written by an earlier storage layout and cannot be opened. Stop the node, move or delete the
rocksdb directory under the data directory, and start again: the node will re-sync (SNAP, or a checkpoint archive in the
current format).
```

Consequence for operators of this repository's own nodes (the user's computer and the dev-node): every existing datadir on
either chain is re-synced once, when the track's last slice lands. Until then the in-development guard (section 10) keeps the
old behaviour, and no datadir is stamped by a build that has the guard off.

**The guard is symmetric while it exists (forge S0 item 7, development only).** A build with the in-development guard **off**
also refuses a datadir that **has** `state.layout`, with a message naming the flag: otherwise flipping the flag between runs
would run Hash-scheme code over a path-live datadir (no CF `n` state, the anchor ignored). It is one line in `StateLayoutGuard`
and is removed with the flag in C8b. Test: start a marked datadir with the flag off (refused) and an unmarked non-empty one
with the flag on (refused).

### 5.4 Genesis on a path-live chain (both chains)

`GenesisDataLoader` writes genesis state through `getReadOnlyStorage` into CF `n` today (`GenesisDataLoader.scala:101-122`).
On the unified layout it writes `t`/`u` through a **genesis commit**: the canonical-commit path (7.1) with no parent,
`anchor = genesis` and the `state.layout` stamp in the same batch. Details, each from S0 round 1:
- **Owner-scoped.** Genesis builds every storage trie into one shared storage with no owner
  (`GenesisDataLoader.scala:159-160,172-176`). Each trie is built through `forOwner(Some(keccak(address)))`, in C2a.
- **Insert-only.** The build runs through `AppendOnlyMptStorage`, which drops removals (`:288-294`), so it emits no vanished
  positions; a test pins that.
- **No BlockDiff for genesis**, as for a SNAP pivot or a checkpoint block (there is no prior). Invariant I3's lower bound is
  therefore uniform: genesis, pivot or checkpoint block, whichever the datadir started from.
- **An empty alloc** leaves no `t` row (section 2); the genesis root is `EmptyRootHash`.
- **Test mode** (`Config.testmode` skips `GenesisDataLoader`, `StdNode.scala:138-139`; `TestService.storeGenesisAccountStorageData`
  builds storage tries with no owner through `getBackingStorage(0)`, `TestService.scala:247-256`) uses the same genesis commit
  and stamp, with owner threading.
- **`ethCompatibleStorage = false`.** `computeStorageRootHash` always builds with `EthereumUInt256Mpt`, while execution builds
  with `ArbitraryIntegerMpt` on such a net (`GenesisDataLoader.scala:172-176`, `InMemoryWorldStateProxy.scala:364-365`). No
  shipped chain sets it false (ETC and Mordor are true: `etc-chain.conf:197`, `mordor-chain.conf:185`). Rather than let genesis
  and execution disagree, a genesis with **non-empty storage on such a net is refused** with a message; accounts without
  storage are fine. This is a private-net case, not an ETC case.
- **`HealInvariant.isEmpty`.** `HealInvariant.atSnapStart` stamps the heal-invariant marker only on an *empty* datadir
  (`HealInvariant.scala:76-95`, `isEmpty` at line 90). Genesis rows in `t`/`u` would make every fresh datadir pre-invariant and
  force the full verification walk that spec 022 slice 5 removes. So at SNAP start, when `anchor == genesis`: clear `t` and
  `u` (two `deleteRange` calls, trivial at genesis size), delete the anchor, then evaluate `isEmpty`. The step is idempotent,
  so a crash in the middle repeats it. A **checkpoint import** does the same at its start (E.1; forge S0 item 8b), and an
  **escalation** (Part 2, D) clears CF `v`, `t` and `u` as well as the anchor.

---

## 6. The in-memory overlay

### 6.1 Structures

```scala
final class StateOverlay(config: OverlayConfig):
  // keyed by block hash; each layer links to its parent hash
  private val forward: ConcurrentHashMap[ByteString, ForwardLayer]   // executed, not on disk: forward diffs
  private val byRoot:  ConcurrentHashMap[ByteString, ByteString]     // stateRoot -> block hash (forward layers + canonical window)
  private val reverse: LruMap[ByteString, BlockDiff]                 // resident BlockDiffs of recent canonical blocks (CF v on a miss)
  private val moves:   RingBuffer[StateMove]                         // last max-view-age-moves state moves, for pinned views

final class ForwardLayer(val diff: BlockDiff, val lastUsedNanos: AtomicLong, var pinnedBy: Option[BranchId])

final class StateView(
    val block: BlockRef, val epoch: Long,
    forwardChain: List[BlockDiff],
    reverseIndex: PersistentMap[PositionKey, Option[Array[Byte]]]):
  def read(p: PositionKey): Option[Array[Byte]]                      // layers, then reverse index, then disk (6.3)
  def ownerRows(owner: ByteString): Iterator[PositionKey]            // prefix scan of CF u merged with the layers (3.6)

final class StagedLayer(parent: StateView):                          // one block under execution, or one proposer attempt
  val byHash:  mutable.Map[ByteString, Array[Byte]]                  // EVERY node written in this block, every version, by hash
  val changes: mutable.Map[PositionKey, Change]                      // the block-local diff (3, rule 1)
  val resets:  mutable.Set[ByteString]                               // owners whose storage trie was replaced (3, rule 6)
```

A view for a target block is `(forwardChain, reverseIndex)`:
- `forwardChain`: the diffs from the fork point up to the target, newest first. Empty when the target is the anchor or one of
  its ancestors.
- `reverseIndex`: for the blocks the head must be reversed through (anchor down to the fork point), a persistent map
  `position -> prior`, **earliest block above the fork wins**. The index for fork `F` is built from the index for `F+1` by
  overlaying block `F+1`'s priors: O(entries in one diff) per step, with structural sharing. A tombstone in the range makes the
  view `StateUnavailable`.

### 6.2 Lookup order

**For a view of an existing block** (`view.read(p)`):
1. `forwardChain`, newest first: the first diff that has `p` answers with its `next` (None means absent in this state).
2. `reverseIndex`: if present, answer with the prior.
3. Disk (`t` or `u`): a point read, keccak-verified against the hash its parent holds, with the epoch check of 6.3.1.

**For a block under execution, and for every throwaway layer** (a proposer attempt, `eth_call`, simulate, a lenient re-run),
`getAt(path, hash)` asks in this order, and the first layer is by **hash**, not by position (S0 item 1c):
1. `StagedLayer.byHash.get(hash)`: every node this block has written, in every version it has had. Hit: the node, with no
   verification (its bytes were hashed when written).
2. Otherwise `parent.read(position)` as above, verified.

A "latest node per position" map is **not enough**. Three paths read an older in-block world after a newer one has persisted
into the same layer, and a position map would hand them the newer node under the older hash:
- `BlockAccessListBuilder.addIndex(before, after)` reads `before.getAccount` and `before.getStorage(...).load` after `after`
  was persisted (`BlockAccessListBuilder.scala:54-58,74`), per transaction at `BlockPreparator.scala:968`, after the request
  calls at `BlockExecution.scala:318` and for index 0 at `:423`. Without by-hash reads every Amsterdam block fails to
  execute, and Sepolia has been post-Amsterdam since 2026-10-06.
- The lenient builder re-executes up to 8 times from the same parent (`EngineApiService.scala:1337`): a fresh layer per attempt.
- `executePreparedTransactions` restarts from `StateBeforeFailure` (`BlockPreparator.scala:1028-1040`).

Today's `BufferedNodeStorage` is content-addressed, which is why these work now. The staged layer keeps `byHash` for the whole
execution and drops it at commit or discard; the forward layer that survives keeps only the `next` nodes' bytes (for `get(hash)`,
section 9).

*(C2a part 2 as built, 2026-11-11.)* The by-hash half of the layer exists from C2a, not C3b: `PathMptStorage.throwaway(view)`
keeps what the tries of one execution write in `byHash` and asks it before the view. beacon found, before code, that the
readers C2b converts cannot wait for C3b: every execution on a view persists after each transaction
(`BlockPreparator.scala:656-660`, `StxLedger.scala:725-735`, `EthSimulateService.scala:311`) and reads the new root back.
`PathMptStorage.readOnly(view)` has no layer and refuses every update. C3b adds `changes` and `resets` to the same layer for a
block that commits; nothing here is torn out.

The head's own view has no layers, so a read is one verified point read. A sibling of the head has `forwardChain = [S]` or
empty, plus a one-block reverse index. The view for a root is found through `byRoot`: forward layers first, then the canonical
window built from headers, the same set `NetworkPeerManagerActor.refreshFreshRootCache` builds (lines 1112-1123).

### 6.3 Isolation: epoch-validated reads (the highest-risk piece; S0 item 4)

There is no MVCC on today's `DataSource`, and the existing code lets blocks execute and commit concurrently: `ChainInsertLock`
is held shared by every node path (`BlockExecution.scala:1181-1202`), `BlockImportGate` serialises only two attempts at the
same hash (`:1204-1263`), and a consensus client's `forkchoiceUpdated` takes no lock at all (`:707-711`). So a view can be
created, and the disk moved by another thread, before the view finishes.

#### 6.3.1 The protocol

- **Every in-place batch is a state move.** Not only a head move: the canonical commit (7.1), a head move or each chunk of one
  (7.3), a repair write (7.5), the genesis commit (5.4), the SNAP finalization commit (7.4) and a checkpoint import's final
  batch (E.1) each take the state lock (7.0), publish a `StateMove`, and bump the epoch. If a canonical commit did not, a
  reader on the anchor view would see changed bytes under a stable epoch, the table below would call that corruption, and the
  importer, which deletes with `stillReached = () => true` today (`BlockImporter.scala:684,716,996-998`), would delete a live
  node (S0 item 4a).
- **A move carries pre-batch values.** `StateMove(kind, newAnchor, pre)`, where `pre(p)` is the value of each written position in
  the *pre-move anchor view*, i.e. what a reader based on the old anchor must see. A coalesced reverse-plus-forward batch has no
  single "opposite side" value, so the move records it. It costs no reads: for a position the reversed blocks touched it is the
  `next` of the newest reversed block that touched it; for a position only the forward blocks touched it is the `prior` of the
  earliest forward block that touched it (relative to the fork state, which is what disk holds there).
- **Order inside the lock:** check the anchor compare-and-set (7.0); publish the `StateMove` to the move log; set `epoch` to an
  odd value; commit the batch; set `epoch` to the next even value; release the lock. A view is created at an even epoch `e0`
  (one created while a move runs waits for it, bounded by one batch commit) and remembers it.
- **Disk read for a view:** `v = disk.get(p)`, then `e1 = epoch`. If `e1` is even and equals `e0`, `v` is valid. Otherwise look
  at the moves with epoch in `(e0, e1]`: if one touches `p`, the value as of the view is the earliest such move's `pre(p)`. The
  move was published before the disk changed, so a reader that saw a changed value always finds the move. A view older than
  `max-view-age-moves` (default 8) throws `StaleStateViewException`.
- **"The anchor view" is decided at read time:** `view.block == the current anchor` and the epoch is even and unchanged since
  the view was created. It is not "the view's anchor at creation".
- *(C2a part 2 as built, 2026-11-11.)* The reader's half of this protocol is `StateClock` (`epoch`, `anchor`,
  `movesBetween(from, to)`), and `StateMoveLog` is the clock with the log: `publish(move)` puts the move in the log and then
  makes the epoch odd, `settled()` makes it even and moves the anchor. **A move is logged under the odd epoch it set**, so a
  reader that samples that odd epoch finds the move in flight (beacon; pinned in `StateViewSpec`). A read that finds the epoch
  odd and no logged move touching its position keeps the row it read. Whether a mismatching row is corrupt or stale is decided
  **after** the row is read: decided before, a batch that commits in between has its new bytes called corrupt (pinned by a
  test that fails when the order is swapped). A view is made by `awaitRest()`, which waits on the log's monitor for the one
  batch in flight. Nothing in the node calls `publish` until C3b's commit, under the state lock (7.0).

Classification when the bytes at `(owner, path)` do not match what the parent expects:

| Condition | Result |
| --- | --- |
| Row absent | `MissingNodeException` carrying `location = (owner, path)` (existing type; the on-demand fetch uses it) |
| Mismatch; the epoch changed, or the view is not the anchor view | `StaleStateViewException`, retryable (6.3.2) |
| Mismatch; epoch stable; the anchor view | `CorruptNodeException` (existing, `MerklePatriciaTrie.scala:49-60`) |
| Bytes do not decode | `CorruptNodeException` |

**The importer's and the audit's deletes are position-scoped.** `BlockImporter.deleteIfCorrupt` and `StateStorage.deleteBadNode`
become `deleteBadNodeAt(position, expectedHash, stillReached)` with a **real** `stillReached`: the anchor root reaches
`expectedHash` at that position, evaluated under the state lock, and the bytes are read again after that look. A decodable
node that differs from the expected one is never deleted on this path: it is another view's node. Only a
`CorruptNodeException` classified in the last two rows may reach it.

An execution that meets a stale view discards its staged state and retries against a fresh view of the same parent; a second
failure is a `StaleStateViewException`, never a verdict on the block (6.3.2). RPC and trace views retry transparently while the
block is in reach: during a regular-sync catch-up 8 moves pass in under a second, so erroring would be routine (M5 is measured
under catch-up as well as at one move per 12 s). The BAL prefetch (`PrefetchNodeReader` reads the parent state straight from
the database, `PrefetchNodeReader.scala:9-25`) becomes `PathPrefetchReader` over `view(parent)` (C2a), treats a fault as a
miss and stops, keeps `putIfCurrent` on its cache inserts, and is consensus-neutral only because it never feeds execution a
node that was not verified.

#### 6.3.2 The fault hierarchy, and what each caller does with it (S0 items 2e, 3, 4e, 5a)

A storage condition must never become a verdict on a block. Today every `MPTException` is mapped to `MPTError`
(`BlockExecution.scala:325`) and the Engine API then reports a state hole and fetches a node (`EngineApiService.scala:687-688,703`);
every other `Left` is answered INVALID (`:692-699`), and `InvalidChainReporter` treats `TxsExecutionError` and most
`ValidationAfterExecError`s as proof of invalidity (`InvalidChainReporter.scala:159-187`). So the new conditions are typed
**outside** `MPTException` and are never wrapped into a `Left`:

```scala
sealed abstract class StateFault(message: String) extends RuntimeException(message)   // NOT an MPTException
final class StaleStateViewException(...)  extends StateFault(...)   // a view older than the move log; retryable
final class StateUnavailable(...)         extends StateFault(...)   // no layer, record or anchor path for the state asked for
final class ReorgTooDeep(reason: ReorgRefusal) extends StateFault(...)  // refused move: Deep, Incomplete, Pivot
final class BranchTooLarge(...)           extends StateFault(...)   // a branch above the pinned cap, with no reverse-then-commit fallback (6.4)
final class StateBusy(holder, reason)     extends StateFault(...)   // another thread's adoption holds the head (B-294, B-462)
```

`StateBusy` (B-462, forge 2026-11-24) is thrown only where a writer of the head (a commit, a promotion, a move that is no
fork choice, the hold of an attempt) finds another thread's adoption open, with nothing written. It is no fault of this
node: the escalation never counts it and the proof-of-work feed takes no weight from it (no bound); it is logged at WARN as
`[STATE-BUSY]`, never at ERROR; the RPC answers it as `HeadBusy` (-32005, "the head is being moved to another branch;
nothing was written, ask again", B-486); a fork choice answers it SYNCING, never as a local fault; `StateRecovery`
answers it as superseded. A move the state moved under between two of its batches, and one whose replans ran out, stay
`StateUnavailable` asking again, and are counted. An attempt older than ten minutes is said once at WARN by the first writer
it refuses, and its age is the gauge `app.db.state.attempt.age.seconds`, read from the store by its own clock. An
operator alert on that gauge above 600 s says an adoption is stuck (forge).

`CorruptNodeException` keeps its existing type: by spec 022 T062's design it is a `MissingNodeException` (the stored entry is
not the node, so it is treated as missing), handled as a missing node everywhere and never as INVALID. The record-size guard
is **not** a fault: it writes a tombstone (3.6) and the block commits.

| Caller | On a `StateFault` | Never |
| --- | --- | --- |
| Engine API `newPayload` | the existing not-executed arm answers **ACCEPTED** (`EngineApiService.scala:706-708,727-743`); an unavailable parent also schedules local re-execution (D) | INVALID; `markInvalidRecursive`; `reportInvalid`; `stateHoles.report` |
| Engine API `forkchoiceUpdated` | a refused move returns `Left`: **SYNCING**, with `currentState`, safe and finalized state, payload id and `txGossipGate` untouched (7.3) | publish a payload; mark synced |
| PoS and PoW importer (`ConsensusImpl`) | new `ConsensusResult`s, `ConsensusStateFault(fault)`, handled as a local state fault (`Consensus.isLocalStateFault`, `BlockImporter.scala:875,944,1062`), so the serving peer is not blacklisted | `ConsensusErrorDueToMissingNode` (`ConsensusImpl.scala:334-344`, which fetches a node from peers at a root nobody serves); `BranchExecutionFailure` (`:357`, which reaches `reportIfProvenInvalid`) |
| RPC, trace, simulate | a stale view is retried transparently with a fresh view of the same block while it is in reach (up to 3 times); `StateUnavailable` becomes the existing "state unavailable" error | surface a stale read to the client |
| Block builder (Engine API and PoW) | a stale view during a build retries the build; it does not fall to the empty-payload fallback (`EngineApiService.scala:1352-1354`), which would cost the proposer its fees | return an empty block because of a stale view |
| BAL prefetch | treats a fault as a miss and stops | feed execution an unverified node |
| VM | nothing: it has no catch-all that turns a storage exception into a transaction failure (the only catches are local to precompiles, `PrecompiledContracts.scala:674,781`), and a test pins that | |

A fault-injection test injects each of the four (and a `CorruptNodeException`) into `newPayload`, `forkchoiceUpdated`, the
importer, the PoW consensus path and the builder, and asserts: never INVALID, never `markInvalidRecursive`, never
`reportInvalid`, never a delete.

#### 6.3.3 The fallback, and the memory-model note

Epoch validation relies on one ordering: the writer's volatile epoch store precedes the RocksDB write in program order, and
a reader that observed the new bytes then reads the epoch. The JMM gives no happens-before edge across the native write, so the
argument rests on RocksDB's own synchronisation being a full barrier in practice (x86, ARM). That is documented, and tested by a
deterministic interleaving test, not assumed. The **fallback**, if beacon or forge prefer it or the test cannot be made
reliable: every in-place batch and every execution takes one reader-writer lock (executions shared for their whole duration,
state moves exclusive). It is geth's `chainmu` discipline and gives JMM-guaranteed isolation, at the price that a state move
waits for the longest running execution. The epoch protocol is recommended and the lock is a one-class swap.
### 6.4 Budgets, pinning and eviction

| Pool | Holds | Default bound | On overflow |
| --- | --- | --- | --- |
| forward layers | executed, unpromoted blocks | 32 layers and 128 MiB | evict least recently used layers that are not **pinned** and not ancestors of a head candidate; the block's state becomes unavailable but **re-executable** (D, local recovery) |
| **pinned layers** | the layers of one branch under execution by `reorganise` (PoW) or of a side-payload chain a consensus client has built on | exempt from the 32-layer count cap; `state.overlay.pinned-max-bytes` (default 256 MiB, separate from the overlay cap) | the branch is refused with `BranchTooLarge`, a retryable StateFault (6.3), never an invalid block |
| resident reverse diffs | decoded `BlockDiff`s of recent canonical blocks | 16 blocks and 128 MiB | LRU; a miss reads the record from CF `v` |
| move log | the last state moves | 8 moves | oldest dropped; older views throw stale |
| one layer larger than `max-layer-bytes` (64 MiB) | a gigablock-scale diff | n/a | WARN; committed canonically in place if it extends the anchor (with the record written as a tombstone if it exceeds `max-record-bytes`, 3.6), otherwise its state is marked re-executable. Gigablock sizing belongs to Track E (DC-13). |

Total overlay hard cap, excluding pinned layers: **256 MiB** (`state.overlay.max-bytes`). These are first guesses; section 13
lists what to measure.

*(C4a part 4b-1 as built, 2026-11-12.)* What is resident behind the anchor is **a reverse index per (anchor, block)**, not
decoded records: at most four an execution built and four a reader built, in the reverse half of `max-bytes`, least recently
used first to go, and a reader's never in an execution's place (`ReverseIndexCache`). All of them go when the anchor moves.
`resident-reverse-blocks` is not read. A reader (a peer served a state, a JSON-RPC call) builds at most two indexes at once
per kind of reader and is told to ask again beyond that; an execution is not limited; whoever asks for an index that is being
built is given that one. A view reaches `state.retention.max-blocks` behind the anchor in the basic mode and
`state.archive.view-reach` in the archive mode. **Not bounded here**: an index that is no longer kept lives as long as the
views that read through it, so the layer that serves reads behind the head bounds how many run at once (C4a part 4b-2).

*(C4a part 4b-2 as built, 2026-11-12.)* **The reads behind the head that are in flight are bounded too.** A caller that is
not served one request at a time (the JSON-RPC, GraphQL) is handed the state of a block behind the anchor only inside a
`ReadScope`, the calling thread's, which says when the reader is done; a scope is counted once for each block it reads
behind the anchor, four may be counted at once (`maxReadsBehindHead`, a constant until M5), and one more is refused and
told to ask again. So what readers hold is the kept indexes within their pool, two builds for each kind of reader, and four
reads in flight of at most one index each while the caller keeps one world of a block within reach (a replay does; a scope
is counted once for a block however often it takes it). A caller in no scope reads the anchor's state and no other. A peer
is served through a door of its own, one request at a time. Over RPC a state that cannot be read is one of three errors,
none of them an execution error: not held (`-32000`, `missing trie node`), not handed out right now (`-32005`), moved under
every view of it (`-32005`).

**Why branches are pinned (forge, S0 item 3a).** `reorganise` executes the whole new branch with `adoptEachBlock = false`
(`ConsensusImpl.scala:325-326`) and settles only after the last block (`:328`), so every block of the branch is a live forward
layer at once. A batch is up to 50 blocks (`blocks-batch-size = 50`, `sync.conf:351`) and BlockQueue can hold branches up to
`max-queued-block-number-ahead = 1000` blocks (`:371`): both exceed 32, and the eviction rule forbids evicting the ancestors of
a head candidate. Without pinning, the plan's own reorg cases of `history - 1` and `history` blocks could not pass, and a
heavier ETC branch longer than 32 blocks could not be adopted. Pinned layers are released at `settleHead`, or at the first
failure, which drops the executed prefix's layers unless REORG-PARTIAL re-enqueues them (below).

**What is refused up front is the reverse depth, not the branch length (forge S0 item 3b, beacon S0 item 3i).** The reach
limits how far the anchor moves back, which is `best - fork.number`, not how many blocks the new branch has. So a move is
refused before any execution, with `ReorgTooDeep(Deep)`, when `best - fork.number` exceeds the retained depth
(`reorg.max-depth`, which defaults to the retention floor of 4.5, section 10). Branch length is bounded **only** by
`pinned-max-bytes`, in bytes, while the pinned PoW arm executes (a branch of 300 small blocks passes, one of a few gigablocks does
not): above it the move raises the retryable `BranchTooLarge` (never an invalid block), and the recorded reverse-then-commit
fallback below, which is not the default, is what M13 would switch on. A node whose head was orphaned can
meet a heavier branch that forks 1 or 2 blocks below its head and then runs longer than 64 (BlockQueue admits up to 1,000
ahead, `sync.conf:371`), and a PoS node 300 blocks behind can build on a branch that forks 2 blocks below its head: neither is
refused, because refusing a shallow fork on length would escalate to a re-SNAP (Part 2, D) for no reason. Tests: a branch of
300 blocks forking at `best - 2` is executed and settled; a branch of 3 blocks forking at `best - retained - 1` is refused
`Deep`; a reorg at the finalized lag (about 90) passes.

**By arm.**
- *PoW, heavier by weight* (`selectedByWeight`): keeps execute-first, so `REORG-PARTIAL` (an executed prefix that does not
  outweigh the head) leaves the old head untouched. It uses pinned layers. If M10 and M13 show real ETC branches above the
  pinned cap, the fallback is **reverse-then-commit with rollback from records** (the old branch's records make the move back
  cheap), recorded here and not the default. **Decided 2026-11-12 (user): it is the rule when the pinned cap is hit**,
  with the disk moved back by the records if the branch then fails; it lands with the head move (`implementation-log.md`, "C4a part 3").
- *PoS designated-head arm* (`!selectedByWeight`, `ConsensusImpl.scala:453-460`): this arm already moves best to the last
  executed block whatever happens, so it does **no overlay stack at all**: one reverse move to the fork point, then a
  canonical commit block by block. No N-layer pin, no N-block batch (beacon, S0 item 3g).
- *REORG-PARTIAL.* The executed side blocks are re-enqueued (`ConsensusAdapter.scala:171-173`), so their layers are kept for
  re-use and are not the first evicted; `abandonBlockStates(sideBlocks)` at `ConsensusImpl.scala:499` becomes a no-op.
- *Side-payload chains.* A consensus client can send a long chain of `newPayload`s on a side branch before any
  `forkchoiceUpdated`; they are forward layers like any other, evictable until a head candidate descends from them, which
  pins them. A `forkchoiceUpdated` to a head whose chain is partly evicted triggers local re-execution (D), not a refusal.

### 6.5 Not in the overlay

The decoded-node cache stays keyed by node hash (`DecodedNodeCache.scala:19-47`): content is addressed by hash, so a hit is
correct for any view. It keeps today's `putIfCurrent` rule (`:31-41`) and an in-place overwrite or delete **evicts**, so a
cached node cannot outlive its row for the importer's missing-node machinery. One property is lost, and is stated here so
nobody relies on it: today "a cached node never hides a hole" holds by construction, because a hash has one row. On a
position store identical nodes occupy many positions, so a hit by hash can mask a **positional** hole (a row absent at one
position while another position holds the same node). That is not a consensus issue (execution reads content-addressed
nodes) and the audit reads rows directly, bypassing the cache, so it still finds the hole; execution simply does not trip over
it until eviction. There is no hash-to-position index for non-overlay nodes (section 9).
---

## 7. Atomic units (each is ONE `DataSource.update`, i.e. one RocksDB WriteBatch)

### 7.0 The state lock and the anchor compare-and-set (S0 items 3c and 4a)

Today the writers interleave: `forkchoiceUpdated` takes no lock (`BlockExecution.scala:707-711`), the importer's canonical
commits hold `ChainInsertLock` shared only (`:657,1194-1197`), and `BlockImportGate` serialises one hash, not one anchor
(`:1236-1253`). Relative reference counts tolerate that (`ReferenceCountNodeStorage.scala:310-410`); in-place absolute rows do
not. So:

- **One process-wide state lock** (a fair mutex, not `ChainInsertLock` and not `BlockImportGate`). Every in-place batch holds
  it from "check" to "epoch even": the canonical commit (7.1), a head move or each chunk of one (7.3), a repair write (7.5),
  the genesis commit (5.4), SNAP finalization (7.4) and a checkpoint import's final batch (E.1). Execution does not hold it;
  only commits do, for the length of one batch.
- **Anchor compare-and-set under the lock.** The batch reads the anchor and checks it equals what the plan assumed: for 7.1,
  `anchor == block.parentHash`; for 7.3, `anchor == plan.base`; for 7.5, that the anchor's root reaches the expected hash at
  the position. On a mismatch: 7.1 degrades to an overlay commit; 7.3 **re-plans** from the new anchor (at most 3 times) and
  then refuses with `StateUnavailable`; 7.5 declines.
- **An absent anchor refuses every in-place writer (beacon S0 item 3 iii).** During SNAP and after an escalation (Part 2, D)
  there is no anchor (5.1). "No anchor" is a compare-and-set **failure** for 7.1, 7.3 and 7.5, not a pass: 7.1 and 7.3 refuse
  with `StateUnavailable` (there is no base to overlay on, so 7.1 does not degrade to an overlay commit either) and 7.5 declines.
  So `forkchoiceUpdated`, the importer and the repairers cannot write `t` or `u` while SNAP owns them; the Engine API answers
  SYNCING or ACCEPTED (6.3.2). The only writers that run without an anchor are the ones that **create** it: the genesis commit
  (5.4), SNAP finalization (7.4) and a checkpoint import's final batch (E.1). Test: with the anchor deleted, each of FCU, the
  importer and a repair is refused and the rows of `t` and `u` are byte-identical before and after.
- **Every plan is made from the anchor, never from the canonical index.** `promoteToCanonicalHead` finds its fork by walking the
  index up to `oldBest` (`BlockchainWriter.scala:255-273`), and the index is written outside any state lock by `newPayload`
  (`EngineApiService.scala:650`, above best) and by side-branch `saveBatch` during `reorganise` (`ConsensusImpl.scala:295`,
  `BlockchainWriter.scala:96-98`, below best). The reverse set is the chain of the anchor's own records, following `parentHash`;
  the forward set is the target's headers by parent hash; the meeting point is found by hash. Rewriting the index stays
  `promoteToCanonicalHead`'s job; the state plan never reads it.
- `StateView.ownerRows` and every enumeration of 3.6 run **outside** the lock, on a validated view, and the commit's
  compare-and-set catches a move in between.

### 7.1 Canonical commit (a block that extends the anchor and is adopted)

Callers: `BlockExecution.executeAndCommit` with `adoptEachBlock = true` (`BlockExecution.scala:686-699`),
`executeAndAdoptBlockIf` (`:712-722`), the genesis commit (5.4) and the converted importer paths (7.6). The caller no longer
passes a finished `extra` batch: it passes `buildExtra(adopted: Boolean)`, because under the state lock the commit may turn out
not to extend the anchor (7.0) and then the best pointer must not be in the batch. One batch, under the state lock:

| Part | Rows |
| --- | --- |
| Block data (`buildExtra(true)`) | header, body, receipts, chain weight, number-to-hash, block access list, `BestBlockHash` and `BestBlockNumber` (`BlockchainWriter.saveBatch(... saveAsBestBlock = true)`, `BlockchainWriter.scala:31-48`) |
| State | `t`: `HP(path) -> rlp` upserts and deletes; `u`: `owner ++ HP(path) -> rlp` upserts and deletes. Only positions in the BlockDiff |
| Changeset | `v`: the record at `blockHash ++ 0x01` (a tombstone if the diff exceeded `max-record-bytes`, 3.6), the height-index entry, the deletes of records below the retention floor (4.5) |
| Anchor | `s`: `state.anchor` (last in the batch) |

Not written: nothing in `n`; no reference count, no `sn`, `dr` or `bd` row. The anchor and the best-block pointer move
together, so after any crash `anchor == best` for every canonical flow. The commit is also a state move (7.0, 6.3.1).

**The three cases that are not "extends the anchor":**
1. **The block is already applied** (its hash is in the anchor's ancestor window): the state half is dropped and `extra` is
   committed, as `ReferenceCountedStateStorage.commitWith` does today for a duplicate (`StateStorage.scala:325-344`).
2. **The block is a forward layer.** The importer's dedupe path reaches `commitWith(..., Some(extra))` with nothing staged
   (`BlockExecution.scala:661-662`). Dropping the state half here would move the anchor to B while the disk holds B's parent,
   so the layer is **promoted**: applied in place if its parent is the anchor, else through a full head move (7.3), in the same
   batch as `extra` (S0 item 3f).
3. **The parent is not the anchor** (another writer moved it, or the block belongs to a side branch): the commit degrades to an
   overlay commit (7.2) with `buildExtra(false)`, and tells the caller (`NotExtendingAnchor`).

**What the caller does with `NotExtendingAnchor` (forge S0 item 3a).** `ConsensusImpl.saveLastBlock` (`:286-291`, called at
`:248,255,265`) writes the best pointer through `saveBestKnownBlocks` after the batch; if any commit of the batch degraded to
case 3 it would move best past the anchor at runtime and break I1. So, on a path-live store: (a) `saveLastBlock` **writes
nothing**, because every canonical commit already carries the best pointer in its own batch; (b) `executeAndValidateBlocks`
**stops at the first commit that no longer extends the anchor** and returns `ConsensusStateFault` for it and every block after
it, retryable and never a peer penalty (6.3.2). The blocks already committed stay committed. Test: a competing head move between
block 2 and block 3 of a 5-block batch leaves best equal to the anchor, commits blocks 1 and 2, and reports a fault for 3-5.

### 7.2 Overlay commit (executed, not adopted)

Callers: `executeAndValidateBlockFull`, the Engine API `newPayload` path (`BlockExecution.scala:63-86`,
`EngineApiService.scala:604`), and `executeAndCommit` with `adoptEachBlock = false` (a side branch,
`BlockExecution.scala:686-699`: it becomes an overlay commit like `:82`, S0 item 2f). **No state row is written.** The block's
diff is frozen into a `ForwardLayer` keyed by hash (idempotent: a second commit of the same hash is a no-op). The block's own
rows (header, body, receipts) are still written by the caller, as today, and so is the number-to-hash entry of a side block
below best (`BlockchainWriter.scala:96-98`): hence invariant I6 (5.1). Consequence: for a block in this state, "receipts stored"
no longer implies "state present" (Part 2, C and D).

**A post-execution INVALID drops the layer** (S0 item 2d). When a payload executes (`Right`) and is then found invalid, as
`INVALID_REQUESTS` is after execution (`EngineApiService.scala:618-631`, which calls `abandonBlockStates` at `:620` today), the
caller calls `StateStorage.dropLayer(hash)` and `BlockImportGate.forget(hash)`. Without both,
`BlockImportGate.alreadyExecuted` (`BlockExecution.scala:1256-1258`) would see `isBlockApplied = true` (a forward layer) and the
importer would reuse the result of an INVALID block.

### 7.3 Head move (`moveHead(target)`: a forkchoiceUpdated, a reorganisation, a re-adoption)

Callers: `BlockchainWriter.promoteToCanonicalHead` (`BlockchainWriter.scala:251-301`, called from
`ForkChoiceManager.applyForkChoiceState`, `ForkChoiceManager.scala:124`), `ConsensusImpl.settleHead` and its
`rewriteCanonicalIndex` calls (`ConsensusImpl.scala:423-500`), the designated-head arm, and the `SYNC-FORK` rewind
(`BlockImporter.rewindCanonicalChain`).

**A batch-contributing hook, not an after-call.** `StateStorage.prepareHeadMove(target)` returns a `HeadMovePrepared` holding
the state rows to write, the `StateMove` to publish and the new anchor. `promoteToCanonicalHead` and `rewriteCanonicalIndex`
take it as a parameter and `.and` it into their index and best-pointer batch **before** their `.commit()`
(`BlockchainWriter.scala:296-300`), under the state lock; after the commit `HeadMovePrepared.complete()` bumps the epoch and
updates the overlay. The earlier idea of a `headMoved` hook with a default that calls the old `abandonBlockStates` and
`readoptBlockStates` would run after the commit (`ForkChoiceManager.scala:124-128`) and cannot be in the same batch; the two old
calls stay as no-op shims until C8b.

**The plan comes from the anchor** (7.0): the reverse set from the anchor's records, the forward set from the target's
headers, the meeting point by hash. The batch holds: the canonical-index and best-pointer rows (`canonicalIndexUpdate`,
`BlockchainWriter.scala:208-221`); for each block to reverse, newest first, the `prior` of every entry; for each block to
forward, oldest first, the `next` of every entry (from the forward layer, or from the persisted record for a block applied
before and reversed since); a `v` record for every block newly promoted (none for a re-adopted block); the new anchor. Because
reverse and forward touch some of the same positions, the batch is **coalesced first** (reverse the old branch, then apply the
new, keep the final value per position) so there is one write per row, and the `StateMove` carries the pre-values (6.3.1).

**Deep moves are chunked.** A move of more than `state.move.max-blocks-per-batch` (default 256) blocks is executed as a chain
of such batches, each leaving `anchor == best` on an ancestor of the target, so an interrupted move is recovered by I1 rules 2
and 3. Under `basic` a move deeper than the retained blocks is refused anyway; under `archive` it is not (4.6). **Block generation
is paused for the duration of a chunked move** (forge S0 item 3d): best steps down through ancestors of the old head, one chunk at a
time, and a miner or a proposer must not build on an intermediate ancestor. The pause is the state lock's holder flag read by the
MockedMiner, the Ethash miner coordinator and the Engine API builder; a build that starts inside it waits, and does not fail.

**Preconditions and refusals.** Every block to reverse has a complete record (a tombstone refuses with `ReorgTooDeep(Incomplete)`);
every block to forward has a layer or a complete record. Otherwise: the fork point beyond the retained blocks is
`ReorgTooDeep(Deep)`; a fork point below the SNAP pivot, genesis or checkpoint block is `ReorgTooDeep(Pivot)`; a block with
neither layer nor record is `StateUnavailable`, which callers answer with **local re-execution** (D) before refusing. A refusal
never moves the pointer.

**Postcondition, always on:** after the batch, the row at `(None, [])` hashes to the target's `stateRoot`, or is absent and the
target's root is `EmptyRootHash`. A root-row check alone would pass interior corruption, so the batch also re-reads a sample
of up to 64 of the positions it wrote and compares them with the plan; the oracle tests (8) are what actually prove exactness.

**`applyForkChoiceState` ordering (S0 item 3e).** Today `currentState.set` runs before the promotion
(`ForkChoiceManager.scala:118` before `:124`) and `currentState` is read as "validated" (`:33-34,71-73`). The order becomes:
plan and promote first; set `currentState` only after the move succeeded. A refused move returns `Left`, so
`forkchoiceUpdated` answers SYNCING, and it builds no payload, updates no safe or finalized state and does not call
`txGossipGate.markSynced` (`EngineApiService.scala:910-913`).

### 7.4 SNAP finalization

Today: `finalizeSnapSync` publishes, then writes the pivot header, weight and best-block (`SnapFinalization.scala:162-289`),
then the three completion flags in one `commitSync` (`StateIngest.scala:79-82`). After the track there is no publish, on
either chain (ETC's hash-scheme SNAP, which wrote CF `n` directly, is gone with the scheme). The same synced commit also
carries `state.anchor = (pivotHash, pivotNumber, pivotRoot)`; the layout marker was stamped at creation (5.2). The pivot
BlockDiff is **not** written (there is no prior). It is a state move (7.0). WAL sync on that commit persists every earlier WAL
record, so the `t`/`u` writes SNAP and healing made are durable before a recovered `snapSyncDone`: this is the DC-1 / 016
FR-044 barrier, met the way research 17 says it already is. It holds under both pruning modes, because neither keeps state in a
deferred-persistence cache; the one mode that did, `inmemory`, is retired (4.6), so the gap `forcePersist` closed
(`StateIngest.scala:84-92`) cannot arise. **Hand-off also needs the ancestor window** (G): hand-off does not happen until it is present.
### 7.5 Repair and on-demand writes

`repairNodeAt(position, expectedHash, bytes)` is a state move (7.0, 6.3.1): it takes the state lock and writes only if
`keccak(bytes) == expectedHash` **and** the anchor's current root still reaches `expectedHash` at that position (the anchor
compare-and-set, `AnchorReach.stillReached`), all judged under the lock. One point write. It never lowers anything (there are no
counts). The row at the position is judged from the rows as they are under the lock:

| Row at the position | Outcome |
|---------------------|---------|
| hashes to `expectedHash` | `AlreadyValid`, nothing written |
| absent, or does not decode | `Written` |
| decodes, and is another node | `Overwrote` (below) |
| the anchor's root does not name `expectedHash` there, or no anchor | `NotReached`, nothing written |

**Decision (user, 2026-11-18, on `beacon`'s recommendation; B-370): a row that decodes and is not `expectedHash` is overwritten.**
It resolves a contradiction in this section's first text ("writes when the row is absent or fails its hash" and "never
overwrites a valid different node" could not both hold), because a row that decodes and is another node *fails its hash
for this position*. The reasoning: the anchor's verified root names `expectedHash` at this position, so the row is wrong for the
only state this store holds, and nothing else reads it (the store has one view, 6.3). Leaving it made the audit unable to converge:
the position was a hole that no repair could close and no delete may remove. geth's path-scheme `hasNode` treats a hash mismatch
as a missing node and refetches over it, which is the same rule. The conditions are unchanged and are what make it safe: under
the state lock, with the anchor compare-and-set, only after the anchor's root is confirmed to name `expectedHash` at the
position, and the old row is recorded in the `StateMove` (`clock.inFlight`) so a view made before sees the change as a move. An
overwrite is logged at ERROR with the old row's hash and counted as `db.state.repair.overwrites` (Prometheus
`app_db_state_repair_overwrites_total`); on a healthy datadir the counter is zero. `deleteBadNodeAt` is not changed: it still
declines a row that decodes (`BadEntryDelete.DifferentNode`), since a delete has no node to put in its place. Both of
the importer's on-demand writes (`BlockImporter.scala:485,552`, today `StateStorage.saveNode`, a blind upsert at
`StateStorage.scala:362-363`) become `repairNodeAt` in C5b, before `FastSyncNodeStorage` is deleted.

### 7.6 Writers that bypass the staged commit (S0 item 3a)

A path-live store has exactly one in-place writer, the staged commit. Two things enforce it. `executeBlock` with
`staged = None` and `isProposer = false` **throws** on a path-live store, so an unstaged execution cannot write a row. And the
paths that executed unstaged are converted (Part 2, A): `ChainImporter.importLenient` (the hive startup import) and its
`saveImported`, the test-mode world and genesis, the ethereum/tests and EEST harnesses. Anything else that reaches
`getBackingMptStorage`, `getReadOnlyMptStorage`, `getBackingStorage` or `getReadOnlyStorage` is found by an allow-list grep
ratchet (C2b), not by a hand-kept table.
---

## 8. How the trie emits positions (item 8; the consensus-adjacent part)

Hashing, RLP encoding and the trie algorithms do not change (DC-2). What changes is that positions are carried and reported.

**What the trie does today.** `MerklePatriciaTrie.pathTraverse` tracks `accPath` for reads (`MerklePatriciaTrie.scala:218-279`)
and attaches it to a missing-node exception as `location` (`:261,274`). `put` and `remove` track no path: they resolve a
`HashNode` with `nodeStorage.get(bytes)` (`:360`, `:483`), and `fix` does the same for the node an extension absorbs (`:591`).
They return the replaced nodes as `toDeleteFromStorage` (`NodeInsertResult`, `NodeRemoveResult`, `:104-110`), by node and not
by position, and `fix` does not report the absorbed child at all. `updateNodesInStorage(newRoot, toRemove)`
(`MptStorage.scala:22,90-94`) collapses the new tree with `MptTraversals.collapseTrie` (`MptTraversals.scala:16-20`), whose
`NodeCapper` returns `(hash, rlp)` pairs without positions (`RlpHashingVisitor.scala:20-35`).

**What item 8 adds (additive until the retirement slice; the hash-keyed members stay as the default for the ephemeral
list-trie store):**

1. `NibblePath` threaded through `put`, `remove` and `fix` as the position of the node being processed. A branch child `i` is
   `path :+ i`; an extension's next is `path ++ sharedKey`; a temporary node built when a leaf splits sits at the same `path`
   as the node it replaces. To avoid an array copy per level on the ETC hot path, the path is an immutable cons list that is
   materialised only when a position-store `getAt` needs the bytes (spec 007's allocation budget).
   *(C1 as built, 2026-11-11; forge and beacon signed the deviation.)* `put`, `remove` and `fix` thread the nibble array
   itself: at the depths a trie has, one array is the size of one list cell (24 bytes to depth 8, 32 to depth 16), and
   these methods already copy the remaining key at every level. The lazy list is used where it does pay, in the
   collapse: `TriePosition` gives each of a branch's sixteen children a position and builds the nibbles of the few
   that are new and stored. Measured figures: `baselines/m7-c1.md`. A temporary node of a partial-prefix split sits at
   `path ++ sharedPrefix`, below the extension that takes the old node's place, not at `path`.
2. Every old node that is **replaced or absorbed** is reported as `(path, node)`: the nodes on the mutation path, and the child
   `fix` merges into its parent (the extension-into-extension case at `MerklePatriciaTrie.scala:595` and the extension-into-leaf
   case at `:597`). `fix` also *resolves* the child of an extension at `:591` when that child is a branch and stays: `:599`
   returns `node` with the `HashNode` intact. That live branch is **not** reported; reporting "every node resolved" would list
   it as vanished and the forward apply would delete it (S0 item 1b).
   *(C1 as built, 2026-11-11; found by forge and beacon before code.)* **Absorbed nodes are reported apart from replaced
   ones.** The hash-keyed store counts references by the removals it is told of, and the trie has never told it of an
   absorbed node. Had the absorbed node joined the replaced list, the default of section 9 would have passed it to
   `updateNodesInStorage` and basic pruning would have decremented, and in time deleted, a node it keeps today. So
   `remove` returns two lists and `updateNodesAt` takes two (section 9). A node is reported as absorbed exactly when the
   extension held its **hash**: an embedded child has no row, and a child built by this removal was never stored.
3. `MptTraversals.collapseTrieAt(node, rootPath)`: the same traversal and the same `capNode` calls, so the same bytes and
   hashes, but each stored node is reported as `(path, hash, rlp)`. The root is always reported (as `collapseTrie` does today).
   Unchanged subtrees keep their cached encoding (`parsedRlp`) and are not visited, so they produce no writes.
   *(C1 as built.)* One code path: `NodeCapper.capNodeAt` is `capNode` with the position noted beside a stored node, and
   the visitors of `collapseTrie` carry no position at all (no field, no allocation). A test holds the two collapses to
   the same nodes in the same order.
4. `MptStorage.updateNodesAt(newRoot, replaced, absorbed)` computes the block-local change set into the staged layer (6.1). For each
   position, `stored(rlp, path) = rlp.length >= 32 || path.isEmpty`. The prior is fixed at the **first event** that touches the
   position in the block (3, rule 1): the old stored node that event reports, or **None** if the first event is a write with no
   old node there; later old-node reports at that position are intermediates and are ignored. The next is the last new stored
   node there, or none. Positions old-stored and not new-stored are the vanished ones. Positions whose prior equals their
   next are dropped. Every node written is also kept by hash in `StagedLayer.byHash`, in every version (6.2).
5. A node is read with `getAt(path, hash)` wherever the trie resolves one, and the hash is verified (6.3).
6. `deleteAccount` calls `MptStorage.resetOwner(owner)` so the staged layer records the reset (3, rule 6).

**Why positions and not hashes.** A node can occupy two positions with the same hash (two leaves with equal remaining key and
value). Content addressing hides that; a position store must not.

**Oracles (S0 asks forge and beacon to approve these as the acceptance tests, before code):**

- *Incremental versus full diff.* For random sequences of `put` and `remove` (including deletions that collapse branches into
  leaves and extensions, extension splits, nodes crossing the 32-byte boundary in both directions, empty-trie transitions),
  the positions emitted incrementally must equal the positions from walking the whole old and whole new tries and diffing
  their stored positions.
- *`StackTrie` rebuild.* After a sequence of mutations, the position-to-bytes map reachable from the root must equal the map
  `StackTrie` emits through `onTrieNode` when it rebuilds the same key set (`StackTrie.scala:21-35`, `finalise` at `:267`).
  `StackTrie` is the independent implementation of what a position holds.
- *Reverse exactness, single and multi-block.* Apply a block, reverse it: the reachable position map equals the parent's. And
  apply blocks N to N+k where a **later block writes a position an earlier block vanished**, then reverse them all: a one-block
  reverse is exact even when a vanished position was missed (the row is simply never touched), so only a later write at the
  same position plus a deeper reverse exposes it, and the root-row postcondition (7.3) will not (S0 item 1d).
- *Several persist rounds per block.* Blocks built by one persist per transaction, so rule 1's first-event prior is exercised:
  a position created by transaction 1 and replaced by transaction 2 must reverse to absent.
- *Real fixtures, not only random sequences.* The EEST Amsterdam fixtures (EIP-7928 block access lists, the EIP-8246 clear)
  run through the staged layer, because they read older in-block worlds (6.2); the pre-Byzantium and pre-Atlantis ethereum/tests
  networks (Frontier, Homestead, EIP-150) and the ETC import from genesis (plan EG-1), because before Atlantis each receipt
  carries the post-transaction state root that the per-transaction persist produces (`BlockPreparator.scala:689-693`), which
  makes per-transaction position emission consensus-visible there; Mordor, whose Atlantis is at block 0 (`mordor-chain.conf:72`),
  never exercises it.
- *Genesis emits nothing vanished.* A genesis build (insert-only, through `AppendOnlyMptStorage`, `GenesisDataLoader.scala:288-294`)
  emits no vanished positions.
- *Consensus unchanged, both chains.* The roots and node sets of the same random sequences, and of recorded Mordor and
  Sepolia block ranges, equal the ones the **pinned pre-track build** (the Hash-scheme release immediately before C1, kept as
  a jar outside the tree) produced. That jar is the differential oracle for the whole track: the Hash scheme is deleted in
  the last slice, so no in-tree oracle survives it.

**Owner threading.** The trie never sees the owner. `MptStorage.forOwner(owner)` returns a view scoped to one trie, created at
the construction sites: the account trie (`InMemoryWorldStateProxy.createProxiedAccountsStateTrie`, `:129-140`, owner `None`)
and each storage trie (`InMemoryWorldStateProxy.getStorageForAddress`, `:305-319`, owner `Some(keccak(address))`; a wrapper
there already turns a missing node into `MissingStorageNodeException`), and the genesis loader's storage tries
(`GenesisDataLoader.scala:159-160,172-176`, which today build into one shared storage with no owner). The hash-keyed
(ephemeral) store's `forOwner` returns `this`. Private nets with `ethCompatibleStorage = false` (`ArbitraryIntegerMpt`) need
nothing: a position is the key's nibble path whatever the key is. (No shipped chain sets it false; the plan's test for it is
scoped to private nets, not to ETC.)

**Empty trie.** A trie that becomes empty reports its root position as vanished, and an empty trie has no rows (section 2).

---

## 9. `MptStorage` contract additions (additive; defaults keep every implementor compiling and behaving)

```scala
trait MptStorage:
  // existing members unchanged: get(hash), updateNodesInStorage, persist, multiGetNodes, rawNodes, storeRawNodes
  def getAt(path: NibblePath, hash: Array[Byte]): MptNode = get(hash)                  // default: the hash-keyed store
  def forOwner(owner: Option[ByteString]): MptStorage = this
  def resetOwner(owner: ByteString): Unit = ()                                         // 3, rule 6: the staged layer records it
  def updateNodesAt(newRoot: Option[MptNode],
                    replaced: Seq[(NibblePath, MptNode)],          // the nodes on the path of the change: today's list, same order
                    absorbed: Seq[(NibblePath, MptNode)]           // merged into their parent by `fix`; never passed to a hash-keyed store
                   ): Option[MptNode] =
    updateNodesInStorage(newRoot, replaced.map(_._2))              // C1, 2026-11-11: was one list, `removedOld` (section 8 item 2)
  def rawNodesAt(requests: Seq[(NibblePath, ByteString)]): Seq[RawNodeRead] = rawNodes(requests.map(_._2))
```

- **A decorator sees every read** (user decision 6). Every read, position-addressed or not, goes through an `MptStorage` method
  that carries the hash (`get(hash)` or `getAt(path, hash)`), and a decorator that wraps `forOwner`'s result sees the scoped
  reads too. *(C1 as built, 2026-11-11.)* `MptStorageDecorator` makes `get` and `getAt` final over one hook, `read(hash, path)`,
  and `updateNodesInStorage` and `updateNodesAt` final over another, `update(newRoot, removals)`: a wrapper that overrode `get`
  alone would be bypassed by a trie that reads with `getAt`, and one that withheld removals in `updateNodesInStorage` alone
  would hand them on through `updateNodesAt` (forge and beacon, C1 review). **C2a (T041):** `AppendOnlyMptStorage`,
  `ReplayMptStorage` and `RetainingMptStorage` override `update` with `removals.none`; `CachingMptStorage`, `PrefetchNodeReader`
  and the `contextStorage` wrapper override `read`; each gets a test that a positioned call goes through its override.
  To make a forgotten member impossible, the seven implementors (`SerializingMptStorage`, `PrefetchNodeReader`,
  `CachingMptStorage`, `GenesisDataLoader.AppendOnlyMptStorage` at `:288`, the anonymous `contextStorage` in
  `InMemoryWorldStateProxy.scala:309`, `StxLedger.ReplayMptStorage` at `:703`, `EthSimulateService.RetainingMptStorage` at `:144`)
  that wrap another storage derive from a new `MptStorageDecorator` that forwards every member, including a wrapped `forOwner`
  and `resetOwner`. A forgotten `getAt` would fall back to `get(hash)` and throw on a position store (loud), and the decorator
  base makes it a compile-time fact.
  *(C2a part 1 as built, 2026-11-11.)* Six of the seven derive from the base: `SerializingMptStorage` wraps a
  `NodesKeyValueStorage`, not another `MptStorage`, and stays as it is. The `contextStorage` wrapper is the named class
  `InMemoryWorldStateProxy.AccountStorageNodes`. `PrefetchNodeReader.forOwner` gives a reader on the **same** budget and the
  same counts (a block's prefetch is one budget, however many tries it reads), and its `resetOwner` throws like its other
  writes: it is a read-only view of the parent state (beacon).
- **A batch read is not an execution read** (C2a, T041). `multiGetNodes`, `rawNodes` and `rawNodesAt` pass through a decorator
  as they are and do not meet its `read` hook. Their only callers are SNAP (`ContractWorkCarry`), healing
  (`FrontierRebuildBfs`, `HealResponseProcessing`) and the background audit (`BackgroundAudit`), each on the state storage's
  own `SerializingMptStorage`; no world, replay or simulation reads a node through them. So a cache, a budget or a recorder
  in front of execution misses nothing by not seeing them. The C2b ratchet (T062) lists the three members with these four
  callers, so a new caller is a reviewed decision; the spec 017 recorder (parked) relies on this line.
- **The spec 017 recorder, when it exists, is a decorator with three rules** (S0 item 9). (a) It sits **above**
  `CachingMptStorage` and `DecodedNodeCache`: a cache hit short-circuits `get` and `getAt`, so a recorder below the cache would
  miss reads. (b) It records **parent-state reads only**: nodes the block itself created (served from `StagedLayer.byHash`, 6.2),
  the enumeration of 3.6 (`StateView.ownerRows`, which bypasses decorators, the BAL builder and `ImportProfile`) and the BAL
  prefetch are not witness reads. (c) Every read of a node of the parent state carries its hash, so `hash -> bytes` is
  recorded, verified.
- **`get(hash)` stays available on the position store.** It answers the account-trie root of any view (the row at `(None, [])`,
  verified) and any node held in a forward layer's `byHash`. Any other hash throws `MissingNodeException`: a position store
  cannot find an arbitrary node by hash. The only peers that ask for arbitrary hashes use `GetNodeData`, which eth/67 removed;
  fukuii negotiates eth/68 and eth/69, so `BlockchainHostActor.scala:137` answers the root and overlay nodes and nothing else,
  at no cost to either chain's peers.
- **A batch of hashes is refused, not answered "absent"** (C2a part 2). The trait's defaults for `multiGetNodes` and `rawNodes`
  loop over `get(hash)`, which on a position store would report nearly every node absent, and their callers read "absent" as
  "fetch it" (healing) or "it is gone" (the audit). `PathMptStorage` throws on both. `rawNodesAt` answers by position, one
  view read per request; its batched form without block-cache fill arrives with the audit's conversion (Part 2, E).
- **Every hash-only reader is converted or shown not to read state, and a grep ratchet enforces it** (C2b). Beyond the SNAP serve
  walkers and `BlockImporter.scala:706`, `SyncController.scala:1985`, `SnapServer.scala:68-77`, the ratchet covers:
  `LeafWalkVisitor.scala:19`, `PathTrackingLeafWalkVisitor.scala:42-44`, `ShardEnumerator.scala:46`,
  `MptConstructionVisitor.scala:18`, `StateValidator.scala:138,204`, `NetworkPeerManagerActor.scala:1164` and
  `BlockchainReader.getMptNodeByHash` (`:77`). Each either takes a position or is listed on the allow-list with the reason it
  is not a state reader (an ephemeral list trie, a test).
- **No new import in the stateless closure.** `NibblePath` lives in `mpt/`; the new members have defaults; a witness-backed
  storage (017 FR-005) inherits them unchanged.
- **`db.storage` and `db.storage.pathstate` know each other** (C2a part 2; beacon). `pathstate` is built on `db.storage`
  (`MptStorage`, `PathNodeStorage`, `AppStateStorage`), and two files of `db.storage` name `pathstate` types:
  `AppStateStorage` (`BlockRef`, for the anchor) and `PrefetchNodeReader` (`StateFault`, to stop on one). Neither is in the
  stateless closure. The cycle ends with the Hash scheme (C8b), when the path state storage is the state storage.
- **Whether a state is held is asked of `PathStateStorage.stateAvailable`, never of `get(root)`** (beacon, C2a part 2).
  `get(hash)` answers "missing" for any hash that is not the view's own root, which is right, and which a caller probing with
  a root would take for a state hole and report (6.3.2 forbids that for a storage condition). The ratchet of C2b covers it.

---

## 10. Configuration (HOCON keys and defaults, as shipped in `conf/base/state.conf`)

```
fukuii.state {
  # IN-DEVELOPMENT GUARD ONLY. Selects the unified layout while the track's PRs land, so staging stays green between
  # them. Not an operator option: it is never shipped as a transition, and it is deleted, with the Hash-scheme code it
  # guards, in the track's last slice. After that there is no flag and no second layout.
  path-live = false

  changeset {
    # BlockDiffs kept: the retention floor of 4.5 under basic; all under archive.
    max-entries-per-owner-delete = 1000000   # above it the dead trie's rows are NOT deleted; the record becomes a tombstone (3.6)
    max-record-bytes = 268435456             # 256 MiB; above it the record is a tombstone. Neither ever fails a block
  }
  retention {
    finality-margin = 16                     # blocks kept above a consensus client's finalized block (4.5)
    max-blocks = 512                         # bound on the retention floor
    without-finality = 512                   # blocks kept where there is no finalized block: a proof-of-work chain (user, 2026-11-11)
  }
  overlay {
    max-bytes = 268435456                    # forward layers + resident reverse diffs, excluding pinned layers (a guess until M1, M2)
    pinned-max-bytes = 268435456             # layers of a branch under execution (6.4); a guess until M1, M10, M13
    max-forward-layers = 32
    resident-reverse-blocks = 16
    max-layer-bytes = 67108864               # 64 MiB
    max-view-age-moves = 8
  }
  move { max-blocks-per-batch = 256 }        # deep moves are chunked, each chunk atomic (4.6, 7.3)
  archive  { view-reach = 1024 }             # blocks a VIEW reaches under pruning.mode = archive; moves are unbounded. Bounds fork executions only after B-1149 (15.8)
  recovery {
    max-blocks = ${pruning.history}          # blocks a local re-execution may cover (Part 2, D)
    max-catch-up = 8192                      # blocks above the head a PoS node catches up over in place after a hand-off; never less than max-blocks (C5a)
    escalation-refusals = 64                 # consecutive forkchoiceUpdated refusals (about 2 epochs at one per 12 s slot) before a PoS escalation (D)
    escalation-cooldown = 6h                 # at most one escalation per cooldown; counted in a metric (D)
    forget-given-up-branches = false         # PoW: forget the branches the node gave its state up for, at every start while set (C5a loop guard)
  }
  # Reverse depth (best - fork.number), NOT branch length, above which a move is refused up front (ReorgTooDeep(Deep), 6.4).
  # Defaults to the retention floor of 4.5 (history, finalized lag + margin, bounded by retention.max-blocks): the floor is what
  # the records cover, so a reorg at the finalized lag (about 90 behind a consensus client) is NOT refused. A bare
  # ${pruning.history} would refuse it. A fixed value below the floor is honoured.
  reorg { max-depth = floor }
}
```

**`path-live` is `false` by default** in every release so far (v0.12.0 onward included): nodes and harnesses that run
the unified layout set it (the C7 gate runs, hive's switch). It never becomes `true` by default; C8b deletes the key.

`pruning.mode` is `basic` or `archive` on both chains (4.6). **`pruning.mode = "inmemory"` is rejected at start**, on both chains,
with a message that names the retired mode and the two that remain. The keys `sync.snap-sync.storage-scheme` and the whole
`inmemory-pruning-node-caching` block are deleted with the Hash scheme, with no deprecation window; a config that still sets
them fails at start with a message naming the deleted key. `pruning.history` keeps its meaning and its default.

---


## 11. Metrics (Micrometer; Prometheus names follow the `app_db_rocksdb_*` style)

| Metric | Kind | Meaning |
| --- | --- | --- |
| `app.db.state.anchor.number` | gauge | block number the disk layer holds |
| `app.db.state.anchor.lag.blocks` | gauge | `best - anchor`: 0 in steady state; non-zero outside a move is a bug |
| `app.db.state.commit.seconds` | timer | the canonical commit batch (the `[IMPORT-COMMIT]` figure) |
| `app.db.state.commit.positions` | summary | positions written per block: measures the "10k nodes per block" assumption (`inmemory-pruning-node-caching.conf`) |
| `app.db.state.commit.bytes` | summary | batch bytes per block, state and changeset |
| `app.db.state.changeset.records` | gauge | records in CF `v` |
| `app.db.state.overlay.forward.layers`, `.bytes` | gauge | forward layers and their size |
| `app.db.state.overlay.reverse.resident`, `.bytes` | gauge | resident reverse diffs |
| `app.db.state.overlay.evictions` | counter | by pool |
| `app.db.state.overlay.reverse.builds`, `.build.bytes`, `.refused` | counter, summary, counter | reverse indexes built, their size, and readers told to ask again because as many as their kind may build were being built (C4a part 4b-1) |
| `app.db.state.view.stale` | counter | `StaleStateViewException` thrown, by caller (execution, rpc, snap-serve, prefetch) |
| `app.db.state.view.retries` | counter | executions retried after a stale view |
| `app.db.state.view.behind.refused` | counter | reads behind the head refused because as many as may be were in flight (C4a part 4b-2) |
| `app.db.state.move.seconds` | timer | `moveHead`, by direction and block count |
| `app.db.state.reorg.refused` | counter | `ReorgTooDeep` and `StateUnavailable`, by reason |
| `app.db.state.verify.mismatch` | counter | position mismatches, by class (stale, corrupt, absent) |
| `app.db.state.prune.records` | counter | records deleted by retention |
| `app.db.state.lock.wait.seconds` | timer | time spent waiting for the state lock (7.0), by holder (commit, move, repair) |
| `app.db.state.commit.degraded` | counter | canonical commits that found the anchor moved and became overlay commits (7.0) |
| `app.db.state.record.tombstones` | counter | records written as incomplete tombstones, by cause (owner-delete bound, record size) |
| `app.db.state.dead-trie.skipped` | counter, summary | replaced storage tries whose rows were left in place (3.6), and their row counts |
| `app.db.state.recovery.reexecuted.blocks` | counter | blocks re-executed locally to rebuild unavailable state (Part 2, D) |
| `app.db.state.recovery.escalations` | counter | escalations to the re-SNAP route, by reason (Part 2, D) |
| `app.db.state.recovery.escalations.suppressed` | counter | escalations not taken, by cause (cool-down, loop guard, below the hysteresis count) (Part 2, D) |
| `app.db.state.overlay.pinned.layers`, `.bytes` | gauge | layers pinned by a branch under execution (6.4) |
| `app.db.state.checkpoint.import.nodes` | counter | nodes written by the position-assigning importer (C5c), by trie (account, storage) |
| `app.db.state.attempt.age.seconds` | gauge | how long the oldest adoption that holds the records has been open, 0 for none; writers it refuses get `StateBusy` (B-462) |
| `app.db.state.history.rows`, `.bytes` | counter | rows an archive's state history was given, and their bytes with their keys (15) |
| `app.db.state.history.seeks`, `.live` | counter | nodes of a state behind the head looked for in the history, and those it had no row for, read from the live row |
| `app.db.state.history.faults` | counter | nodes the history should have led to and did not, by `kind`: `hole` (left by the sync the state began with) or `damaged` |
| `app.db.state.history.first` | gauge | the lowest block whose state the history serves, -1 on a node that is no archive |

Log tags: `[STATE-ANCHOR]`, `[STATE-MOVE]`, `[STATE-REORG-TOO-DEEP]`, `[STATE-STALE-VIEW]`, `[STATE-LAYOUT]`, `[STATE-BUSY]`, `[STATE-HISTORY]`.

**In code (2026-11-21, `pathstate/StateMetrics.scala` and its neighbours, under the `app` prefix).** Registered by these
names: the anchor number, `commit.*`, `changeset.records`, `overlay.*` (forward, reverse, pinned, evictions),
`view.stale`, `.retries`, `.behind.refused`, `move.seconds`, `prune.records`, `lock.wait.seconds`,
`record.tombstones`, `dead-trie.skipped`, `recovery.reexecuted.blocks` and `recovery.escalations.suppressed`; also,
not in the table, `move.batches`, `handoff.held.excluded.consecutive`, `handoff.sample.stopped.consecutive`,
`recovery.pivot-requirement.*` and `repair.overwrites`. Not found by name, so not confirmed (verify): `anchor.lag.blocks`,
`reorg.refused`, `verify.mismatch`, `commit.degraded`, `recovery.escalations` and `checkpoint.import.nodes`.

---

## 12. Disk and write-amplification model

| | Today (ETH, Path scheme, after hand-off; ETC on the Hash scheme has `n` and no `t`/`u`) | After the track (both chains) |
| --- | --- | --- |
| Families holding live state | `t`, `u` (frozen SNAP output) and `n` (the copy plus every later block: multi-version, reference-counted) | `t`, `u` only |
| Disk for a fresh Sepolia sync | about 300-340 GB at hand-off: about 170 GB to the end of state plus about 150 GB for the hash copy (spec 022 tasks, T063) | about 170 GB plus the changesets below: the copy is gone, a saving of about 150 GB |
| Rows per block | node wrapper (rewritten on every count change), snapshot rows, death-row rewrite, abandon record, and **one point `get` on `n` per node** for the count (research 17: the read that made the copy read-bound) | node rows, one BlockDiff (prior and next copies of each changed node), height index, anchor: **no reads for counts** |
| History kept | `history` blocks of snapshots and death rows in `n` | `history` BlockDiffs in `v`: about `history x 2 x bytes changed per block` (64 x about 5 MB, about 320 MB, if a block changes 10,000 nodes of about 250 bytes; to be measured, section 13) |

Bytes written per block are expected to be about equal (about three copies of each changed node either way); the win is the
removed reads and the removed second copy of the state. Both are claims until the section 13 measurements exist (DC-14).

---
---

# Part 2: design record, questions A to I (with evidence)

Each answer says what the tree does today, then what Option Y does. "S0 item" numbers refer to the checklist in the plan draft.

## A. Write path

**Where a block's state reaches the database today.**
- *Staging.* `Blockchain.stageBlockState(bn)` (`Blockchain.scala:125`) calls `StateStorage.stageBlock(bn)`
  (`StateStorage.scala:122`). Under basic pruning, `ReferenceCountedStateStorage.stageBlock` (`:311-357`) returns a
  `StagedBlockState` over a `ReferenceCountNodeStorage` over a `BufferedNodeStorage`: **memory**. Archive and in-memory
  pruning return `StagedBlockState.direct` (`:79-82`, `:185-199`), which writes straight through.
- *Per-transaction persist.* `BlockPreparator.scala:689-693` runs `InMemoryWorldStateProxy.persistState` after every
  transaction (`InMemoryWorldStateProxy.scala:84-113`). Contract code goes to `EvmCodeStorage` and is committed at once
  (`:88`; content-addressed, so a failed block leaves harmless rows). Then each touched storage trie and the account trie are
  persisted through `InMemorySimpleMapProxy.persist` (`InMemorySimpleMapProxy.scala:53-60`): one trie `put` or `remove` per
  dirty key, each calling `MptStorage.updateNodesInStorage`. Under basic pruning those land in the buffer, so nothing reaches
  the database until commit.
- *Commit.* `BlockExecution.executeAndCommit` builds the block's batch (`saveBatch`, `:686-691`, plus the access list,
  `:693-696`) and calls `staged.commitWith(number, hash, Some(batch))` (`:697-699`). `commitWith` runs under
  `ReferenceCountedStateStorage.commitLock` (`StateStorage.scala:232`, `:325-344`): a duplicate check on the `bd<hash>` record,
  then `other.and(state).commit()`, one atomic write of block, receipts, weight, best pointer, trie nodes, counts, snapshots,
  death row and abandon record (#1465). The single-block Engine API path commits at `BlockExecution.scala:82` with
  `extra = None`; it does **not** move the best pointer, `forkchoiceUpdated` does.

**What Option Y writes per block.** Section 7.1 for a canonical commit, 7.2 for an overlay commit. The in-place rows are
`(owner, path) -> rlp` upserts for every stored node the block created or changed, and point deletes for every position that
vanished, including the storage trie of a removed account (3.6). The changeset is the BlockDiff of those same positions with
prior and next. It is atomic with the head and best-block metadata: it is the same `DataSourceBatchUpdate`
(`DataSource.update` applies a `Seq[DataUpdate]` atomically, `DataSource.scala:110-113`; multi-CF atomic batches exist,
research 17).

**How the trie's `put` and `remove` emit positions.** Section 8.

**The best-pointer and state-writer audit (invariant I1, S0 item 3a).** The first audit said every pointer writer "carries a
state move or falls under rule 4". That was not true of the tree. The corrected table, by writer:

| Writer | Site | Under the unified layout |
| --- | --- | --- |
| `saveBatch(saveAsBestBlock = true)` | `BlockchainWriter.scala:31-48`; `BlockExecution.scala:686-691` | carries the canonical commit (7.1), under the state lock (7.0) |
| `promoteToCanonicalHead` | `BlockchainWriter.scala:251-301`; `ForkChoiceManager.scala:124` | takes the `HeadMovePrepared` and `.and`s it before its `.commit()` at `:296-300` (7.3) |
| `rewriteCanonicalIndex` | `BlockchainWriter.scala:199-205`; `ConsensusImpl.scala:466,489` | `:466` carries the head move; the keep-old-head arm `:489` moves nothing |
| `saveBestKnownBlocks` | `BlockchainWriter.scala:170-174`; `ConsensusImpl.scala:287,454` | `:287` (`saveLastBlock`) is a no-op on a path-live store: it rewrote what the adopt batch already wrote, and after a degraded commit it would move best past the anchor (7.1); `:454` (the PoS designated-head arm) becomes reverse-to-fork then canonical commit per block (6.4) |
| `setCanonicalChainHead` | `BlockchainWriter.scala:185-190` (fork recovery) | a rewind: a head move to an ancestor in the same batch (7.3), refused beyond the reach (never I1 rule 4 at runtime) |
| `Blockchain.removeBlock` | `Blockchain.scala:166` | adjusts best after a removal: a head move when the block is at or below the anchor, else a pointer-only hint that cannot pass the anchor |
| `CheckpointImporter` | `CheckpointImporter.scala:165` | position-assigning importer (E.1, C5c): anchor in its final synced batch |
| SNAP finalization, `PivotSelector` | `SnapFinalization.scala:268,360`; `PivotSelector.scala:437` | `:268` carries the anchor (7.4); the others run before hand-off and set no anchor |
| **`ChainImporter.importLenient`** (hive startup import, `import-chain-file`) | `StdNode.scala:141-147` -> `ChainImporter.importChainFile` -> `importLenient`; `ChainImporter.scala:150-159,177-186,197,374` | **an unstaged direct writer today**: it executes extends-head blocks and every post-merge block, side blocks included, through `executeBlockNoValidationWithRequests` -> `executeBlock(staged = None)` -> `buildInitialWorld` -> `getBackingMptStorage` (`BlockExecution.scala:377`), then moves best in a separate `save(saveAsBestBlock = true)`. Converted in C3c: stage, execute, validate, then commit, canonically if the parent is the anchor, else as an overlay commit followed by a head move, with the pointer in the same batch |
| `ChainImporter.importChainFileStrict` | `ChainImporter.scala:341`; `admin_importChain`, `ChainTool` | already `executeAndAdoptBlockIf`; unchanged apart from the commit-mode parameter |
| **Test mode** | `StdNode.scala:138-139` (skips `GenesisDataLoader`); `TestService.scala:247-256`; `TestModeBlockExecution.scala:36-51` (a `buildInitialWorld` override) | converted in C3c: same genesis commit and stamp, owner threading; the world override reads a view |
| `GenesisDataLoader` | `GenesisDataLoader.scala:130` | genesis commit, anchor = genesis (5.4) |
| `StdNode.fixDatabase` | `StdNode.scala:434` | repairs a missing hash only; no state meaning |

The rule that makes the table checkable instead of hand-kept: on a path-live store, `executeBlock` with `staged = None` and
`isProposer = false` **throws** (7.6), so an unlisted unstaged writer fails loudly in its first test. Slice C4b turns the table
into a test: at the end of each flow, `anchor == best`, or the documented exception holds.

## B. The overlay and its depth

Structure, lookup order and eviction are sections 6.1-6.4. **Flush policy: none along the canonical chain.** The disk layer *is*
the canonical head, written at promotion (7.1, 7.3); the overlay never lags the head and has no flush step. That is what
reading decision 2 as write-through means. The overlay holds (a) forward layers of executed blocks that are not the head, and
(b) a cache of the reverse side of recent changesets.

**Reconciling 64 and 128, and the finality lag.** `pruning.history` is 64 (`pruning.conf:15`). SNAP serving advertises a
128-block window (`NetworkPeerManagerActor.scala:1112-1130`). The two already disagree: basic pruning deletes the nodes of block
`min(bn, best + 1) - history` (`StateStorage.scala:269-287`), so a root 64 to 128 blocks back is partly pruned and
`serveAccountRange` answers an empty range through its `catch` (`NetworkPeerManagerActor.scala:1098-1103`). **On ETH there is a
second constraint**: a consensus client's finalized block is routinely 64 to 96 blocks behind the head, and a reorg back to a
block above the finalized one is consensus-legal, so a fixed 64 would refuse a legal reorg (S0 item 3h). Recommendation:
- the **retention floor** (4.5) is `max(pruning.history, head - finalized + 16)`, bounded by `state.retention.max-blocks` (512),
  where a consensus client supplies `finalized`; ETC (PoW, no finalized block) keeps `pruning.history`. Reverse reach, reorg
  depth and changeset retention are all this floor;
- the served-root window is clamped to `min(128, the floor)`, so the code stops advertising what it cannot serve;
- an operator who wants more sets `pruning.history` higher: about 5 MB of changesets per block and no change in memory,
  because resident reverse diffs stay at 16;
- a fork point below the SNAP pivot, genesis or checkpoint block is outside every reach (`ReorgTooDeep(Pivot)`): the pivot is
  head minus 64 (`PivotSelector.scala:620-639`), so only non-finality can reach it, and the recovery is the escalation of Part 2, D.

**Recommended memory bound: 256 MiB total** (128 MiB forward layers, 128 MiB resident reverse diffs), about 1.6% of a 16 GiB
host. Per-block size drives the layer count: at 10,000 changed nodes (the repo's own estimate,
`inmemory-pruning-node-caching.conf`) a both-sided diff is about 5-7 MB resident, so 128 MiB is 18-25 layers; Sepolia's
smaller blocks give more. **Measure first** (section 13): changed positions and diff bytes per block on Sepolia, Mordor and
Platåberget (p50, p99, max); the number of simultaneously unpromoted payloads over 24 hours of head following; JVM overhead
per entry; the stale-view rate under trace load.

## C. Non-canonical execution

| Case | Today | Under the unified layout |
| --- | --- | --- |
| `newPayload` on the head's child | executes, commits state with counts, writes the index entry but not the pointer (`EngineApiService.scala:604-652`) | executes against the anchor view; **overlay commit**; the index entry is still written (`:650`); the state reaches disk at `forkchoiceUpdated` (a head move) |
| `newPayload` on a non-head parent | `executeAndValidateBlockFull`, then `abandonBlockStates(Seq(block))` at once (`:657`) so the side block holds no counts | executes against `view(parent)`; overlay commit; **no abandon exists**: a never-applied block has nothing to undo |
| sibling of the head | same | same: `view(head.parent)` is the head's reverse diff over disk |
| a payload found invalid after it executed (`INVALID_REQUESTS`) | `abandonBlockStates` (`:620`) | the layer is dropped and the `BlockImportGate` memo forgotten (7.2) |
| reorg inside the retained blocks | `settleHead` / `applyForkChoiceState` rewrite the index, then `abandonBlockStates(dropped)` and `readoptBlockStates(adopted)` as separate writes (`ConsensusImpl.scala:459-460,475-476`; `ForkChoiceManager.scala:127-128`) | one head move whose state rows are **in the pointer batch**, planned from the anchor (7.3), under the state lock (7.0). The `HeadMovePrepared` is passed into `promoteToCanonicalHead` and `rewriteCanonicalIndex` and `.and`ed before their `.commit()`; it is not an after-call hook |
| the PoS designated-head arm (`ConsensusImpl.scala:453-460`) | executes the whole branch with `adoptEachBlock = false`, then moves best to the last executed block | **one reverse move to the fork point, then a canonical commit per block**: no N-layer stack, no N-block batch (6.4) |
| deeper than the retained blocks, or a block with no complete record | the new branch executes against a pruned parent and fails with a missing node (`ConsensusImpl.scala:334-344`, `REORG-EXEC-FAIL`) | refused up front as a typed `StateFault` (6.3.2): `ReorgTooDeep` or `StateUnavailable`; the pointer does not move; `forkchoiceUpdated` answers SYNCING; PoW gets new `ConsensusResult`s, never a missing-node fetch and never a branch failure; the escalation of D follows |
| `forkchoiceUpdated` and `currentState` | `currentState.set` before the promotion (`ForkChoiceManager.scala:118`, `:124`) | promote first; set `currentState` only after the move succeeded; a refusal leaves it, the safe and finalized state, the payload id and `txGossipGate` untouched (7.3) |
| a block executed twice (Engine API and importer) | `BlockImportGate` plus `isBlockApplied` on the `bd` record | `isBlockApplied(hash)` = the hash is a forward layer or is in the anchor's ancestor window; an already-applied or forward-layer block reaching `commitWith` is handled by 7.1, cases 1 and 2 |

**Why the old undo cannot be reused.** Today's abandon and readopt are *relative* (`refs -= delta`), so they commute with every
other block's writes (`ReferenceCountNodeStorage.scala:310-410`). An in-place store has absolute rows, and `rollbackReporting`
says of itself "NOT a general undo ... only correct for the tip of a chain whose later blocks have been undone first"
(`:282-284`). Reverse must run newest first, forward oldest first, and every move must be serialised against every other and
against in-place commits (the lock and compare-and-set of 7.0).

**S0 item 2, commit timing in the Engine API path.** A payload's state reaches disk at `forkchoiceUpdated`, not at
`newPayload`. This is the largest behaviour change in the track. It is visible to the Engine API only as latency: a promotion
writes a few MB in one batch, which is the work `newPayload` does today.

### C.1 The PoW arms (ETC) use the same machinery

The paths are shared code, so ETC needs no second design, only its own tests and forge's sign-off (S0 items 3, 5, 11; item 13 is moot, the `inmemory` mode being retired):
- A block extending the head goes `handleBranchImport` -> `importToTop` with `adoptEachBlock = true`
  (`ConsensusImpl.scala:151-169,225-274`): a canonical commit per block (7.1). `followsConsensusLayer` is false on a PoW chain,
  so the `displaced` list stays empty (`:236-241`).
- Any other branch goes `importToNewBranch` (`:171-221`): the heavier-by-weight test (`:204`) selects `reorganise`
  (`:298-362`), which finds the fork (`locateFork`, `:509-525`), executes the new branch with `adoptEachBlock = false`
  (`:326`), an **overlay commit** (7.2) whose layers are **pinned** until `settleHead` (6.4), and then `settleHead`
  (`:423-500`). In the heavier arm (`executedWeight > oldBestWeight`, `:465`) `rewriteCanonicalIndex` (`:466-471`) takes the
  `HeadMovePrepared` (7.3). In the `REORG-PARTIAL` arm (`:477-499`) the executed side blocks stay overlay-only; they are
  re-enqueued (`ConsensusAdapter.scala:171-173`), so their layers are kept for re-use and not the first evicted, and
  `abandonBlockStates(sideBlocks)` at `:499` is a no-op.
- **`fork.parentSideChain`** may name executed non-canonical blocks whose layers were evicted or lost at a restart; they are
  re-executed locally by `StateRecovery` (D) before the move is planned.
- **Canonical index before settle (I6).** Side-branch execution writes the number-to-hash entry for every executed block
  before `settleHead` (`BlockExecution.scala:686-691` -> `BlockchainWriter.scala:96-98`), so a crash in that window leaves the
  index naming side blocks while `best == anchor`; the startup check I6 rewrites it from the headers.
- **The `SYNC-FORK` rewind** (`BlockImporter.rewindCanonicalChain`, `BlockImporter.scala:130-140,1333`, ending in
  `setCanonicalChainHead`, `BlockchainWriter.scala:185-190`) goes back `MaxForkAncestryDepth = 128` blind
  (`BlockImporter.scala:84,1313`), deeper than the 64-block reach, and the resolver's LCA can be deeper still (`:1270-1278`).
  The blind rewind is **clamped to the current reach**; if the LCA is beyond the reach the importer escalates
  (`RegularSyncStuck`, `:1330`) and logs `[STATE-REORG-TOO-DEEP]`. It never applies I1 rule 4 at runtime.
- **Result mapping.** `ReorgTooDeep`, `StateUnavailable` and `BranchTooLarge` are new `ConsensusResult`s
  (`ConsensusStateFault`), never `ConsensusErrorDueToMissingNode` (`:334-344`) and never `BranchExecutionFailure` (`:357`).
- **`importToTop` and `saveLastBlock` (forge S0 item 3a).** On a path-live store `saveLastBlock` (`:286-291`, called at
  `:248,255,265`) writes nothing, and `executeAndValidateBlocks` stops at the first commit that no longer extends the anchor
  and returns `ConsensusStateFault` for the rest (7.1). Otherwise a degraded commit would let the runtime move best past the anchor.
- **A heavier branch is refused on reverse depth, not length (forge S0 item 3b).** A node whose head was orphaned can meet a heavier
  branch that forks 1 or 2 blocks down and runs past 64 blocks; `reorganise` executes it (pinned bytes permitting, else the
  reverse-then-commit fallback), and refuses `ReorgTooDeep(Deep)` only when `best - fork.number` exceeds the retained depth (6.4).
- ETC forks of depth one or two are routine at 13-second blocks; each is a head move of one or two blocks, one batch, and no
  re-execution, because the new branch was executed first. Ommers and uncle rewards depend on side-chain headers, not on side
  chain state.
- ETC mainnet has seen attacks that reorganised about 3,700 to 7,000 blocks. Under `basic` the retained blocks bound a move,
  as today's pruning does; under `archive` moves are unbounded and chunked (4.6, 7.3). MESS (ECIP-1100) is inactive until
  Olympia.
- A mined block is a block like any other: it re-enters through `MinedBlockImport` (`BlockImporter.scala:278,409-410`) and is
  executed and committed by the import path. The proposer's own run (E table, "Block generation") never writes.
- Rewards are unchanged: `payBlockReward` (`BlockPreparator.scala:50,1069`) and the execution path pay through
  `world.saveAccount`, which is storage-layout-agnostic. ECIP-1017 era arithmetic is not touched; the gate (EG-1, EG-6)
  compares every root and every miner and ommer balance across the era boundaries with the pinned pre-track build.

## D. Crash recovery

**What the node recovers to.** The disk layer is exact: every canonical flow commits state, changeset, anchor and best
pointer in one WAL batch, so after any crash `anchor == best` and the rows are the anchor's state. **No re-import is needed for
the canonical chain.** The overlay is lost, which means only the forward layers of blocks that were executed but not
promoted; the reverse side is rebuilt lazily from CF `v`. **No shutdown journal** (geth writes one so it does not re-execute
its 128 diff layers). A journal would cost one extra write per block on Sepolia (every block is a `newPayload` first),
doubling write volume, to save a few seconds of re-execution after a crash.

**What breaks.** Today "receipts stored" implies "state present", because `newPayload` commits state before storing receipts;
`EngineApiService.scala:588-591` uses exactly that as `parentValidated`. Under the unified layout a crash between
`newPayload(B)` and `forkchoiceUpdated(B)` leaves B with header, body, receipts and its canonical-index entry (`:650`) and **no
state**. `parentValidated` therefore becomes "the parent's state is available" (`StateStorage.stateAvailable(hash)`: a forward
layer, the anchor, or an anchor ancestor with a complete record).

**What the Engine API may claim, after a crash and otherwise (S0 items 2a and 2b).**

| Situation | `newPayload` | `forkchoiceUpdated` |
| --- | --- | --- |
| header and receipts already stored (the receipts dedupe, `EngineApiService.scala:407-443`; it needs only header plus receipts and also admits side payloads, so a canonical entry is not required) | VALID, unchanged: the block was validated before the crash, so the claim is truthful | |
| the block executes now and validates | VALID | |
| the parent is stored but its state is unavailable | **ACCEPTED**, the existing not-executed arm (`:706-708,727-743`), and local re-execution is scheduled | |
| the head's state is available and the move succeeded | | VALID |
| the head is stored but its state is unavailable | | SYNCING, and local re-execution is scheduled; VALID (or INVALID) when that re-execution covers no more than the layered bound and ends within the fork choice's wait (B-1139, item 3) |
| the move is refused (`ReorgTooDeep`, or `StateUnavailable` that local recovery could not fix) | | SYNCING, and the escalation below |
| execution finds the block invalid, **and** `InvalidChainReporter.provesConsensusInvalid` is true for the error (`InvalidChainReporter.scala:159-187`) | INVALID | |

INVALID is answered for nothing else: never for a `StateFault` (6.3.2), never for the record guard (it cannot fail a block,
3.6), never for a `CorruptNodeException`. The crash test asserts "not VALID and not INVALID, then VALID once re-executed".

**Local recovery (S0 item 2c; go-ethereum's `recoverAncestors`).** After a crash B is stored and stateless, and the first design
left it to "the importer", which fetches from peers; hive and isolated devnets have none, and no peer is needed to
re-execute a block whose body is on disk. `StateRecovery` is triggered by a `newPayload` or `forkchoiceUpdated` that meets a
stored block whose state is unavailable, and by `reorganise` meeting a `fork.parentSideChain` block with neither layer nor
record (a side block whose layer was evicted or lost at a restart: BlockQueue roots a branch at any block with a stored chain
weight, `BlockQueue.scala:66-73`, which includes executed non-canonical blocks, and `locateFork` walks over them,
`ConsensusImpl.scala:509-525`):
1. Walk parents by header from the block to the nearest state-available ancestor (the anchor, a forward layer, an anchor
   ancestor with a record). If the chain is longer than `state.recovery.max-blocks` or a body is missing, escalate.
2. Execute the stored blocks oldest first on a dedicated bounded dispatcher, through the normal validating path, as overlay
   commits (not adopting): the same work `newPayload` does. One task per head.
3. **Never inline.** Side payloads on Platåberget take 6 to 60 s against an 8 s consensus-client timeout
   (`EngineApiService.scala:411-413`). The caller answers per the table (ACCEPTED or SYNCING) and the next
   `forkchoiceUpdated` finds the state and promotes.
   *(B-1139, as built 2026-12-22.)* The execution is still never inline, but a `forkchoiceUpdated` whose recovery runs
   as forward layers and covers no more than the recovery's layered bound (`StateRecovery.recoversAsLayers`:
   `state.recovery.max-blocks` and half of `max-forward-layers`) **waits for it**, up to
   `EngineApiService.ForkChoiceRecoveryWait` (2 s). It then applies the fork choice once more and answers VALID if the
   head moved. If a block executed for the first time fails a rule of consensus, it answers INVALID with the latest valid
   hash the sink recorded. Otherwise it answers SYNCING as in the table. go-ethereum's `SetCanonical` calls
   `recoverAncestors` the same way, inside the fork choice. The trigger was hive's "Set Head to First Payload Received":
   80 sibling payloads push the first one's layer out of a 32-layer overlay. No eviction order keeps it, since every
   sibling extends the anchor.

**Escalation, never stranding (S0 items 3b, 3h, 13; round 2: beacon ESC (a)-(d), forge R2.3).** `ReorgTooDeep`, a
`StateUnavailable` that local recovery cannot fix and a `BranchTooLarge` that persists have one exit, and it is not "keep the
head" (on PoW that leaves the node on a minority fork, and on PoS it answers SYNCING forever). Each logs at ERROR
(`[STATE-REORG-TOO-DEEP]`), increments `app.db.state.recovery.escalations`, and takes the existing stuck-sync escape valve,
`clearSnapSyncDone` (`AppStateStorage.scala:124-125`), which re-enters SNAP from a recent pivot (PoS and PoW state can both be
fetched). The typed errors are recognised by `Consensus.isLocalStateFault` (`BlockImporter.scala:875,944,1062`), so the serving
peer is not blacklisted. Four parts, all required:

1. **The trigger.**
   - *PoW:* the importer raises `RegularSyncStuck` (`BlockImporter.scala:1330`), handled at `SyncController.scala:904-920`.
   - *PoS: a direct message, because the first design's trigger does not exist (beacon ESC (a)).* `notifyBeaconHead` and
     `handleBeaconHead` only record the beacon head and forward a `CLPivotHint` to a SNAP that is **already running**
     (`SyncController.scala:1256-1274`), and a refusal on the FCU side produces no importer strikes (a sibling at or below best
     is a `DuplicateBlock`, `ConsensusAdapter.scala:203-206`). So the refusal path in `forkchoiceUpdated` and `newPayload` sends
     `StateEscalationRequested(reason)` straight to `SyncController`, which handles it in the same place as `RegularSyncStuck`.
   - *Hysteresis (PoS).* The message is sent only when the same refusal kind has persisted across
     `state.recovery.escalation-refusals` (64, about 2 epochs) **consecutive** `forkchoiceUpdated` calls with no successful move
     in between; any success resets the count. A consensus client that flip-flops between heads therefore costs nothing.
     *A node that is catching up (B-1299):* a refusal for a block of the head's chain that is not stored resets the count too
     when the node came nearer to that chain since the refusal before: its head reached a new height and is not known to be on
     another chain, or the lowest header stored of the head's chain is lower than any before. Faults and chains that cannot be
     reached count as above.
2. **Guards (forge R2.3).**
   - *Cool-down.* At most one escalation per `state.recovery.escalation-cooldown` (6 h). The time of the last one is stored in
     AppState (`state.escalation.last`, written in the batch of part 3) so a restart does not reset it. A refusal inside the
     window logs ERROR, answers as before (SYNCING, or the importer's typed fault) and counts
     `app.db.state.recovery.escalations.suppressed`. On ETC mainnet an escalation is a multi-hour SNAP with mining and state RPC
     stopped; the runbook says so.
   - *Loop guard.* `state.escalation.last` also records the head hash that caused it. After the re-SNAP, if that branch (or a
     descendant) is offered again, it now forks below the pivot (`ReorgTooDeep(Pivot)`); when the pivot was not taken from that
     branch, the node does **not** escalate again: it logs ERROR, drops the branch (PoW: ignore it; PoS: answer SYNCING, never
     INVALID) and counts the drop. Without this, a heavier branch that `PivotSelector` does not choose would loop re-SNAPs.
3. **Order and atomicity (beacon ESC (b), (c)).** Under the state lock (7.0), in this order:
   1. Clear the overlay: forward layers, pinned layers, the move log, the `BlockImportGate` memo and every pending
      `StateRecovery` task.
   2. **One synced batch** (`updateSync`, all keys are in AppState `s`) that does `clearSnapSyncDone()` (which also removes
      `SnapHealInvariant` and `SnapAuditCleanAnchor`), **deletes `state.anchor`**, writes `state.escalation.last` and writes
      `state.reset-pending`. The anchor is never deleted before `SnapSyncDone` is cleared, because a recovered "`SnapSyncDone`
      and no anchor" is refused at start as corruption (5.1) and the opposite order would brick the datadir on a crash.
   3. `deleteRange` CF `v`, then `deleteRange` CF `t` and CF `u`, then delete `state.reset-pending`. Clearing `t` and `u` is
      required: with the old rows left, `HealInvariant.atSnapStart` finds a non-empty, unmarked datadir
      (`HealInvariant.scala:87-94`) and owes a repair pass, the full walk spec 022 removed (about 17 h on Sepolia), and the old
      rows cannot claim "present means complete" anyway (tombstone-skipped dead tries and lazy hand-off holes break it). Cleared,
      `isEmpty` holds and the re-SNAP is a clean SNAP.
   - *Crash safety of step 3 (vault's addition, closing the window between 2 and 3).* Every start that finds
     `state.reset-pending` repeats the three `deleteRange` calls and then removes the key, before SNAP starts. They are
     idempotent, so a crash anywhere in step 3 repeats it; and a plain mid-SNAP restart, which has no such key, keeps its
     healed rows.
4. **While the re-SNAP runs** there is no anchor, so every in-place writer refuses (7.0), `newPayload` answers ACCEPTED and
   `forkchoiceUpdated` SYNCING (6.3.2), and block generation is off. Healing after an escalation meets no row of the
   state that was given up: part 3 deletes every row of CF `t` and `u` first, the dead tries that a tombstone left with
   them (as built, C5a part 3), so the case of healing meeting such a row (forge R2.3 note 3, which T166 was to pin)
   cannot arise. Tests: induce each trigger (EG-14); a flip-flop of 63 refusals does not escalate; a second trigger inside the
   cool-down does not; the loop guard drops a re-offered branch; a kill at every step of part 3 recovers to a clean SNAP.

**Invariants between the disk layer, the changesets and the best pointer.**
- I1 (5.1): `anchor == best` at rest; startup reconciles any other state; rule 4 is a startup rule only.
- I2: a row in `t`/`u` reachable from the anchor root is the state of the anchor; rows not reachable are inert.
- I3: for every block in the anchor's ancestor window there is a record in CF `v` (written in the batch that applied it),
  complete or a tombstone, except blocks at or below the SNAP pivot, genesis or checkpoint block, which have none; the window
  is therefore bounded below by that block.
- I4: after any batch, the row at `(None, [])` hashes to `anchor.stateRoot`, or is absent with an empty root (7.3).
- I5: a record's `preStateRoot` equals its parent's `postStateRoot` where the parent has a record.
- I6 (5.1): the canonical index from `best` down to the retained floor equals `best`'s header ancestry.

## E. Readers

New seam: `StateStorage.viewFor(block: BlockRef)` and `viewForRoot(stateRoot)` return a `StateView`-backed `MptStorage`
(or `StateUnavailable`). `getBackingStorage(bn)` and `getReadOnlyStorage` are replaced: until the retirement slice they
return the anchor view; afterwards they are deleted. Every reader below keeps its algorithm and serves both chains; what changes
is which storage it is handed and that it passes the owner and the position.

| Reader | Today | Under Y |
| --- | --- | --- |
| Block execution | `buildInitialWorld` hands `staged.storage` and `parentHeader.stateRoot` to `InMemoryWorldStateProxy` (`BlockExecution.scala:358-388`); staging is by block *number* (`StateStorage.scala:122`) | `stageBlock(parent: BlockRef, bn)` returns a `PathStagedState` over `view(parent)`; owner from `getStorageForAddress` (`InMemoryWorldStateProxy.scala:305-319`); the account trie from `:129-140` |
| BAL prefetch | `PrefetchNodeReader` reads the parent's committed nodes straight from the database, by hash (`BlockExecution.scala:340-354`; `StateStorage.scala:345-353`) | `PathPrefetchReader` over `view(parent)`: read-only, walks the trie by key so it has positions; treats a stale view as a miss and stops |
| RPC reads at a block (`eth_getBalance`, `eth_getCode`, `eth_getStorageAt`, GraphQL) | account by canonical *number*: `getAccountMpt` -> `getBackingStorage(blockNumber)` (`BlockchainReader.scala:190-194,312-319`); by root: `getAccountAtStateRoot` (`:206-210`) | `viewFor(blockHash)` resolved through the canonical index, or `viewForRoot`; `StateUnavailable` becomes the existing "state unavailable" RPC error |
| storage reads and proofs | `Blockchain.getAccountStorageAt` and `getStorageProofAt` take a **storage root only** and use `getBackingStorage(0)` (`Blockchain.scala:87-117`); callers `EthUserService.scala:72,97`, `EthProofService.scala:181-196`, `GraphQLSchema.scala:437`, `TestService.scala:437` | signatures gain the account and the view: `(view, address, position)`; the owner is `kec256(address)`. New overloads; the old ones stay for the Hash scheme. `eth_getProof` for an account **with no storage** needs no owner. This is the one RPC-visible API change (`conduit` reviews) |
| `StxLedger`, `eth_call`, `eth_estimateGas`, `eth_createAccessList`, simulate, trace | `blockchain.getReadOnlyMptStorage()` plus `blockHeader.stateRoot` (`StxLedger.scala:125-143,161-179,213-249,256-265`); `ReplayMptStorage` (`:703`); `EthSimulateService.RetainingMptStorage` (`:144`) | `readOnlyViewFor(header)`; the world's writes go to a throwaway layer above the view (what `ReadOnlyNodeStorage` does today); both wrappers derive from `MptStorageDecorator` |
| SNAP serving by root | one `getReadOnlyStorage` handed to `NetworkPeerManagerActor` (`NodeBuilder.scala:484`); `isStateRootFresh` keeps a 128-block root set (`NetworkPeerManagerActor.scala:1112-1130`); `SnapServer` resolves by hash (`:68-77`) and says "content-addressed ... the same MptStorage serves both" (`:415-416`) | per request: `viewForRoot(root)`; the walkers already carry `prefix` (`SnapServer.scala:140-159`) and the storage ranges receive the account hash, so they call `getAt(owner, prefix, hash)`. The window is `min(128, history)` (B). A root with no view gets the existing empty answer |
| Background audit | `StorageReader.nodes(hashes)` (`BackgroundAudit.scala:207-214`); the walk is by `AuditPosition(account, nibbles)` (`AuditWalk.scala:30-64`) but the reader is by hash (`:98-103`) | `AuditReader.nodes(requests: (AuditPosition, hash))` -> `rawNodesAt`; reads the anchor view; a position whose bytes are a different valid node is **moved**, not bad (the walk already re-resolves moved positions from the current root, `:105-122`) |
| Repair and on-demand fetch (#1694) | `MissingNodeException.location` is the HP path, set on reads only (`MerklePatriciaTrie.scala:261,274`); the importer fetches by `location` (`BlockImporter.scala:660-733`) and writes with `saveNode(hash, bytes, bn)` (`:485,552`); audit repair and delete are by hash (`BackgroundAudit.scala:694,748`) | `getAt` attaches `(owner, path)` to every missing node, so the **write** paths report a position too (today `put`, `remove` and `fix` do not). Writes become `repairNodeAt` (7.5): conditional on the anchor's root naming the node there; it overwrites a row that decodes and is another node (B-370, 2026-11-18). `StorageHolePosition.paths(...)` at `BlockImporter.scala:698-707` finds a position by hash walk and is replaced by the exception's position |
| Healing after hand-off | the heal coordinator ends at hand-off; the audit repairs (spec 022 D8) | unchanged in shape; the audit reads `t`/`u` by position instead of CF `n` by hash |

| Reader (continued) | Today | Under Y |
| --- | --- | --- |
| Checkpoint export | walks the hash store from the state root with a `visited` hash set (memory proportional to the node count) and a queue of storage-root **hashes** (`CheckpointExporter.scala:140-259`, `:151,157,159`); the walk is a stack DFS, parent first (`walkTrie`, `:274-306`) | walks `view(header)` by position and emits **format version 2** (E.1): every occurrence, no `visited` set, so memory is O(depth) and the cross-trie dedup that made version 1 unimportable is gone |
| Checkpoint import | `getBackingStorage(blockNum).storeRawNodes(...)`, hash-keyed, parent-first, with the heal marker withdrawn first (`CheckpointImporter.scala:74-170`, `:79-84,90,107`) | **required, funded (C5c).** It is ETC's resync path as much as ETH's. A position-assigning importer replays the version 2 stream (E.1); version 1 archives are refused |
| Block generation and mining | **Every proposer path:** `PoWBlockGenerator`, reached from `PoWBlockCreator` (EthashMiner, MockedMiner) and from `EthMiningService.scala:120` (`eth_getWork`, one generation per call); `RestrictedPoWBlockGeneratorImpl`; `NoOmmersBlockGenerator` (`TestmodeMining.scala:113-114`); `TestService.scala:352` (`test_mineBlocks`); the Engine API builder through `executeForProposer` (`EngineApiService.scala:1337-1346` -> `BlockExecution.scala:241-244`, which runs `executeBlock(block, isProposer = true)` with no staging over the **writable backing** of `getBackingMptStorage`, `:358-388`; the comment at `:366-373` explains why a read-only wrapper was dropped). The PoW paths all build over `getReadOnlyMptStorage()` in `BlockPreparator.prepareBlock` (`:1043-1076`, `:1054`) unless a world is passed in; today that only writes into `ReadOnlyNodeStorage`'s buffer (`ReadOnlyNodeStorage.scala:66-78`) | on an in-place store a proposer write would corrupt the head, so every path above gets a **proposer view**: `view(parent)` plus a throwaway `StagedLayer` (6.1) that absorbs `persist()` and is discarded with the world. It never commits, never writes a row, never registers a forward layer (a built block is registered only when it arrives through import), is **content-addressed** (6.2) and **fresh per lenient attempt** (`EngineApiService.scala:1337`). **MockedMiner chains a proposer world across head moves** (`initialWorldStateBeforeExecution = Some(state)`, `MockedMiner.scala:179,203`): its view would go stale after `max-view-age-moves` and its layers would accumulate, so it **rebuilds from `view(minedBlock)` after each import, and waits for that import to finish first** (forge S0 item 12): `MockedMiner` schedules the next block one second after the last (`MockedMiner.scala:202`), the import of the mined block may not be done, and `view(minedBlock)` would then be `StateUnavailable`; it must wait (or retry) and not fail, because `MiningFailed` drops the run to `waiting()` (`:205-207`). A test mines two blocks one second apart with a deliberately slow import and asserts the second is built. **`PoWBlockGenerator.cache`** keeps `PendingBlockAndState` worlds (`:101-103`): a cached world is never committed (a mined block is re-executed through `MinedBlockImport`, `BlockImporter.scala:278,409-410`) and never read once stale. A stale view during a build **retries the build**; it does not fall to the empty-payload fallback (`EngineApiService.scala:1352-1354`). If `testing_commitBlockV1` commits a built block it goes through the import path. `BlockGeneratorSkeleton.buildMpt` (`:201-207`) keeps its ephemeral hash-keyed store for the transaction and receipt tries |
| Recovery scans | `getBackingStorage(pivotBlockNumber)` and a walk by hash from the root (`CombinedRecoveryScanActor.scala:76`, `StorageRecoveryActor.scala:222,449,471`, `BytecodeRecoveryActor.scala:314`) | walk the anchor view by position; storage tries by `(accountHash, storageRoot)`. Each walker's `descend` already knows its prefix; C5b audits all four |
| Presence checks by root | `SyncController.scala:1389,1985`; `ChainImporter.scala:362` via `getMptNodeByHash` (`BlockchainReader.scala:77`) | keep working: `get(rootHash)` answers the account root (section 9) |
| Hash-only node serving | `BlockchainHostActor.scala:137` (`GetNodeData` by arbitrary hash) | answers the account root and overlay nodes only; any other hash returns empty. eth/67 removed `GetNodeData` and fukuii negotiates eth/68 and eth/69, so this costs neither chain's peers anything |
| Readers the first table omitted | `EthUserService.scala:51` (`eth_getCode`, via `getBackingMptStorage(number)`); `GraphQLSchema.scala:189` (`worldStateAt`); `TestService.scala:250`; `TestModeBlockExecution.scala:45` | each takes `viewFor(block)`; test mode reads a view too (5.4, 7.6) |
| The rest of them | every call of `getBackingMptStorage`, `getReadOnlyMptStorage`, `getBackingStorage`, `getReadOnlyStorage` | an **allow-list grep ratchet** replaces the hand enumeration (C2b): a new caller fails CI unless it is listed with its reason |
| RPC reads under a stale view | | retried transparently with a fresh view of the same block while it is in reach (6.3.1); `eth_getProof` golden bytes are unchanged |
| Pending transactions | `PendingTransactionsManager.scala:498` reads accounts by root from `getReadOnlyStorage` | `getAccountAtStateRoot` over the anchor view |
| Genesis | `GenesisDataLoader.scala:101` through `getReadOnlyStorage` into CF `n` | canonical commit with `anchor = genesis` (5.4) |

**What each `MptStorage` implementor needs** (the seven are the ones research 17 counted):

| Implementor | Needs |
| --- | --- |
| `SerializingMptStorage` (`MptStorage.scala:53-111`) | stays the hash-keyed store for ephemeral list tries and tests (`getAt` default). A new `PathMptStorage` (verifying, position-addressed, owner-scoped) is the store for chain state |
| `PrefetchNodeReader` (`PrefetchNodeReader.scala:26-62`) | a position-store twin over a view; the hash-keyed one is deleted with the Hash scheme |
| `CachingMptStorage` (`DecodedNodeCache.scala:84-108`) | forwards `getAt` and `forOwner`; the cache is keyed by hash, so a hit short-circuits both |
| `GenesisDataLoader.AppendOnlyMptStorage` (`:288`) | derives from `MptStorageDecorator` |
| anonymous `contextStorage` (`InMemoryWorldStateProxy.scala:309-318`) | replaced by `stateStorage.forOwner(Some(accountHash))` plus the existing missing-node translation |
| `StxLedger.ReplayMptStorage` (`:703`) | derives from `MptStorageDecorator` |
| `EthSimulateService.RetainingMptStorage` (`:144`) | derives from `MptStorageDecorator` |

**Owner threading in one line:** `forOwner(None)` for the account trie, `forOwner(Some(kec256(address)))` for a storage trie,
created at `InMemoryWorldStateProxy` (the two construction sites above), at the RPC and proof readers that today build a
storage trie from a root alone, at the SNAP storage-range and trie-node serve paths (which already receive the account hash),
at the audit's `AuditPosition.account`, and at the recovery scans.


### E.1 Checkpoint archive version 2 and the position-assigning importer (C5c, required for both chains)

**Why version 1 cannot be imported onto a position store.** The exporter walks a stack DFS, parent first, with one global
`visited` set of node hashes (`CheckpointExporter.scala:157`, `walkTrie` at `:274-306`). A node reached a second time, from another trie or
another position, is skipped. That is correct for a hash-keyed store and wrong for a position store, which needs a row at
**every** occurrence. Sharing is common across tries, not rare: a leaf holding slot 0 with the same value at the same depth
has the same remaining key and value, so the same hash, in many contracts' storage tries. The v1 stream has neither positions
nor multiplicity, so an importer would need a hash-to-position index over every node, or a scratch hash-keyed copy, which is
the copy this track removes.

**Format version 2, pinned 2026-11-18 (B-066).** (`CheckpointArchive.Version`, `CheckpointArchive.scala:58`; the reader
rejects an unknown version at `:337`, in `Reader.readHeader`.) A one-way door: **forge and beacon sign it at C5c's PR1** (the slicing is below), and
nothing in the table or the rules after it changes once that PR merges. Each rule names its source. "User, 2026-11-18" is a
user decision; "review, 2026-11-18" is a forge and beacon correction written in that day; "S0 item 8" is the earlier
sign-off, which stands wherever this section does not replace it. This section is the whole format: the six numbered
items of the 2026-11-06 draft no longer apply.

**Encoding rules** (review, 2026-11-18):
- Every integer is **fixed-width, big-endian and unsigned**. There are no varints.
- `chainId` is a u64. The exporter refuses a chain id wider than 64 bits. 32 bits are not enough: Platåberget's
  7091047534 is wider. A Scala `Long` is signed, so the reader compares it unsigned.
- Every length is a u32. The reader keeps v1's bounds: a header's RLP of at most 64 KiB and an entry of at most 64 MiB.
  Anything larger is `BadFormat`.
- Total difficulty is an unsigned big-endian integer with **no leading zero byte**, so it is at most 32 bytes. Length 0
  means TD 0. A leading zero byte is `BadFormat`.
- Every hash is **exactly 32 bytes** and has no length prefix (v1 wrote a one-byte hash length).
- The checksum is **CRC32C** (v1 used CRC32). It covers the **uncompressed** bytes from the
  first magic byte through the `0x00` end tag, and is written as a big-endian u32. This matches `BlockDiffCodec`
  (`BlockDiffCodec.scala:23,76-79`). Gzip stays the operator's wrapper outside the codec, as in v1.

**Byte layout.** One archive, in this order. `C` is the checkpoint block and `N` its number. Sources: U1 to U4 are the user's
decisions 1 to 4 of 2026-11-18; R is the review of 2026-11-18.

| # | Field | Width (bytes) | Value and rule | Source |
| --- | --- | --- | --- | --- |
| 1 | magic | 4 | `C4 C4 C4 C4`, as v1 | v1 |
| 2 | version | 1 | `0x02`; a `0x01` archive is refused with a message naming the format | S0 item 8 |
| 3 | `chainId` | 8 | u64; must equal the node's chain id | R |
| 4 | `genesisHash` | 32 | must equal the node's genesis hash | S0 item 8 |
| 5 | TD-exact flag | 1 | `0x01` the TD is exact, `0x00` it is an estimate; any other value is `BadFormat` | U2 |
| 6 | header length | 4 | u32 | R |
| 7 | header | (6) | `RLP(BlockHeader)` of `C`; `N >= 1` (`commitHandoff` refuses the genesis) | v1 |
| 8 | TD length | 4 | u32, 0 to 32 | R |
| 9 | TD | (8) | `C`'s total difficulty; unsigned, no leading zero | R |
| 10 | window headers | per entry: tag `0x03` (1), length (4), `RLP(BlockHeader)` | exactly `min(256, N)` entries, `C-1` down to `C-min(256, N)` | U1, R |
| 11 | window bodies | per entry: tag `0x04` (1), block hash (32), length (4), `RLP(BlockBody)` | ETC only; the set is fixed below; none on a PoS chain | U1, U3, R |
| 12 | nodes | per entry: tag `0x01` (1), length (4), the node's RLP | pre-order, every occurrence; **no hash** | R |
| 13 | codes | per entry: tag `0x02` (1), length (4), the code | ascending by `keccak(code)`, no duplicates; **no hash** | R |
| 14 | end tag | 1 | `0x00` | v1 |
| 15 | CRC32C | 4 | u32 over fields 1 to 14 | R |

Fields 1 to 9 are the **header block**. Field 7 binds `C` and field 3 with field 4 bind the chain. The ancestor window goes
directly after the header block (user, 2026-11-18, decision 1), so a reader has `C` and its ancestors before the first node.

**Section order is strict** (review, 2026-11-18). The order is window headers, window bodies, nodes, codes, end. A tag out of
that order is `BadFormat`: a header after a body, a body after a node, a node after a code, or an unknown tag. So is a
section with the wrong number of entries.

**Canonical header encoding** (PR1 sign-off, 2026-11-18; enforced by PR2's importer). For `C` (field 7) and for every
window header, the importer decodes the RLP and requires **`rlp == header.toBytes`**, byte for byte, and a mismatch is
`BadFormat`. Without it a non-canonical encoding of the same header (a long-form length, a leading zero in an integer)
decodes to the same block but changes the header block's bytes, and so the archive's hash (below): one checkpoint could
then carry two archive ids and slip past the refused-archive record.

**Window headers** (review, 2026-11-18). There are `min(256, N)` `0x03` entries, child first. The first is `C-1` and must
hash to `C.parentHash`. Each next one must hash to the `parentHash` of the one before it. Their numbers must be consecutive,
one less each time. When `N < 256` the last one is block 0 and must hash to `genesisHash`. A break, a gap, a wrong number
or a wrong count is `BadFormat` (S0 item 8a). The headers let BLOCKHASH answer in the first 256 blocks after import:
`AncestorBlockHashes.scala:29-34,56-62` otherwise falls back to an index an import never writes. ETH needs them as much as
ETC.

**Window bodies, ETC only** (review, 2026-11-18). Since B-302 (and not "the 6 bodies below C" of the first draft's item 5
and T224's wording) the set is the bodies of **`C` down to `C-4`, `C`'s own body included, and only those whose
header's `ommersHash` is not the empty ommers hash**. That is `AncestorWindow.check` with `proofOfWork = true`: the block and
the four below it (`OmmerBodies = OmmerGenerations - 1`), filtered by `bodyRead` (`AncestorWindow.scala`; core-geth's
`VerifyUncles`; `StdOmmersValidator`).
- The entries go highest first. Each carries the 32-byte hash of its block, which pairs the body with `C` or with a window
  header. A hash that names neither is `BadFormat`, and so is a body for a block whose header names no ommers.
- Each body is matched with `StdBlockValidator.validateHeaderAndBody` (`transactionsRoot` and `ommersHash`). A mismatch is
  `BadFormat`.
- After the window is read, the importer runs `AncestorWindow.check(C, proofOfWork, ...)` over it and requires
  `Missing.isEmpty`. A missing body is `BadFormat`.

Without these bodies, block `C+1` with an ommer throws `AncestorNotStored`. **A PoS chain carries no bodies** (user,
2026-11-18, decision 3). On a PoS chain a `0x04` entry is `BadFormat`.

**Nodes** (S0 item 8; hashes, review, 2026-11-18). The nodes are the **pre-order DFS of the whole state with every occurrence
emitted**. The account trie is walked in child order: branch children 0 to 15 ascending, and an extension has one child.
The storage trie of an account comes **directly after the account's leaf**, before the leaf's later siblings. Only hashed
children (RLP of at least 32 bytes) and the roots are entries. **An inline node (under 32 bytes) is never an entry**: it is
inside its parent. Position is implicit, and so is the storage owner (below). An entry carries no hash. The importer checks
`keccak(payload) == frame.expectedHash`, and a mismatch is `BadFormat`.

**Codes** (review, 2026-11-18). The codes come after the nodes, one entry per distinct code. They are **sorted ascending by
`keccak(code)`**, compared as unsigned bytes. A code whose hash is not greater than the one before it is a duplicate or out
of order, and is `BadFormat`. This makes an archive **byte-reproducible**: two exports of one state are equal byte for byte. **The exporter refuses a
code whose `keccak` is not the hash it was read under** (PR1 sign-off, 2026-11-18), as a node refuses such a code when it
serves or executes it; an entry carries no hash, so a corrupt code would otherwise be exported under a hash it does not
have.
The v1 exporter collected code hashes in a `java.util.HashSet`, which gives no fixed order.

**Trust: total difficulty and the expected block hash** (S0 item 8; user, 2026-11-18, decisions 2 and 3; review, 2026-11-18).
Total difficulty is **trusted from the archive, not re-derived**. `CheckpointImporter.scala:400` stores `chainWeight` as
given, and PoW fork choice compares it.
- **An expected block hash is required.** The operator supplies it, or the chain config pins one per public chain. The
  importer refuses an archive whose `C` hashes to anything else. **ETH and ETC share a genesis hash**, so field 4 does not
  tell them apart. Only the chain id and the expected block hash do. That is why every public chain (ETC, Mordor, ETH
  mainnet, Sepolia, Hoodi) has its expected hash pinned in its chain config (review, 2026-11-18).
- **The TD-exact flag** (PR1 sign-off, forge and beacon, 2026-11-18). The exporter writes `0x01` when the TD
  was **summed exactly from the genesis** (every header from 0 to `C` read and its difficulty added) **or** its node holds
  the chain-weight invariant (`AppStateStorage.hasChainWeightInvariant`), and `0x00` otherwise. Either source makes the TD
  exact; naming the invariant alone would mark an exact sum as an estimate. The importer **accepts an estimated TD with a WARN** that
  names the block and the TD. It does not refuse (user, 2026-11-18, decision 2). In both cases `beginCheckpointImport`
  withdraws the invariant as it does today (#1654), and `ChainWeightReconcile` checks the weight once the headers below
  are in.
- **PoS chains** (Sepolia, ETH mainnet, Hoodi and any chain merged at genesis; user, 2026-11-18, decision 3):
  - The window carries ancestor headers only, with no bodies.
  - The exporter **refuses a block above the finalized block**. Its retention reaches the finalized block, because retention
    is widened by the finality lag on ETH (4.5).
  - On a post-merge header (difficulty 0), the importer requires **TD >= TTD**. On a chain merged at genesis it requires
    **TD = the genesis difficulty**. Either failure is a refusal before any write. **The exporter runs the same check**
    before it writes anything, and refuses with its own reason, so no flag (`--allow-estimated-td` included) produces an
    archive that every importer refuses (PR1 sign-off, 2026-11-18).
  - Operators take the expected block hash from a finalized beacon block's `execution_payload.block_hash`. With no block
    given, the export CLI defaults to the **finalized** block on a PoS chain, not the best block. A block counts as
    finalized only when both its number and the canonical hash at that number match the stored finalized hash.
- **A pre-merge checkpoint on a PoS chain** (settled at the PR1 sign-off, forge and beacon, 2026-11-18):
  - **"Merged at genesis" means TTD <= the genesis difficulty.** By that rule Hoodi and Platåberget are merged at genesis;
    Sepolia and ETH mainnet are not.
  - **The exporter refuses a `C` with non-zero difficulty on a chain that is not merged at genesis.** Such a `C` is a PoW
    block whose `C+1` can carry ommers, and a PoS window has no bodies to validate them.
  - **The importer picks PoS from the chain's TTD, not from `C`'s difficulty.** A chain with a TTD configured is PoS for
    the archive rules (headers-only window, a `0x04` entry is `BadFormat`, the TD rule above), whatever `C`'s difficulty.
    Note that the window of the first PoS block holds PoW headers, with ommers; they are headers only, and nothing after
    the merge validates ommers, so no body is needed.

**Storage owner** (review, 2026-11-18). The format has no owner field: the owner follows from the pre-order walk. It is
**the account leaf's 64-nibble full key (`path ++ leaf key`), packed to 32 bytes, and not keccak of it**. That key already
*is* `keccak(address)`, and hashing it again would place every storage row under the wrong owner (the wording "owner =
keccak(address)" invites that double hash). A leaf whose full key is not 64 nibbles is `BadFormat`.
Two accounts with identical storage roots, and a slot-0 leaf shared across tries, each get **one row per (owner, path)** by
construction. **No "already written" cache keyed by hash is allowed**, on either side: it would recreate v1's dedup.

**The importer is a stack machine, with no hash lookup and no scratch store.** The stack holds frames
`(owner, path, expectedHash)`. It starts with `(None, [], header.stateRoot)`, or **empty when `stateRoot` is the empty-trie
root** (review, 2026-11-18).

For each node entry, the importer:
1. pops a frame and checks `keccak(payload) == frame.expectedHash` (a failure is `BadFormat`);
2. decodes the node and writes the row `(owner, path)` (stored rule, section 2);
3. for a branch, pushes its hashed children in reverse order, so child 0 is next;
4. for an extension, pushes its one child at `path ++ sharedKey`;
5. for an account leaf, takes the owner from the leaf's full key (above) and, if the storage root is not empty, pushes
   `(Some(owner), [], storageRoot)` on top.

Memory is O(depth x 16) for the account trie plus O(depth x 16) for the trie being walked. There is no `visited` set on
either side. **Five assertions**, each failing `BadFormat`, make the machine sound:
- An account leaf is always a stored node (an account's RLP is at least 68 bytes), so the owner can be taken from the
  leaf's full key.
- An inline node holds no hash reference (a hash child makes a node at least 33 bytes), so no hashed grandchild hides inside
  an inline child.
- A storage root below 32 bytes is still a root entry, because roots are always stored.
- `EmptyStorageRootHash` pushes no frame.
- **Fifth (review, 2026-11-18): the node stack must be empty exactly when the first non-node tag arrives** (a `0x02` or
  the `0x00` end tag), **and no node entry may arrive while the stack is empty.** Without it, an archive cut after a whole
  subtree, or one with nodes left over, imports a truncated state as complete.

**Code completeness** (S0 item 8b; threshold, review, 2026-11-18). After the codes, the importer checks that every non-empty
`codeHash` it met in an account leaf has a code entry, and counts the gaps. The gap threshold **defaults to 0**: the exporter
already refuses missing code, so any gap means a bad archive. A non-zero threshold logs the gaps for the on-demand fetch
rather than finding them as `MissingCodeException` at execution.

**Atomicity and failure order** (review, 2026-11-18). The order is vault's mark-first order, not "clear `t`/`u`, then
delete the anchor": a kill between those two steps would leave a genesis anchor over rows that are gone. The import is a state move (7.0).
1. **Run every header-level refusal before any write**: magic, version, chain id, genesis hash, TD-exact flag, the expected
   block hash, the PoS TD rule and the reader bounds.
2. **If the anchor is the genesis, call `clearGenesisStateForSync`** (`PathStateStorage.scala:1276`). It clears through the
   reset mark (`state.reset-pending`). It must run before step 4, because `stateClearRemovals` deletes
   `CheckpointImportInProgress` (`AppStateStorage.scala:293-321`).
3. **If rows exist with no anchor, call `clearForResync`** (`PathStateStorage.scala:1127`), through the same mark.
4. **Commit `beginCheckpointImport` with `commitSync`** (`CheckpointImporter.scala:335`). Its value names the archive (below).
5. **Write the rows** in batches of at most 10,000, with the WAL on, through `PathNodeStorage.accountNodeUpsert` and
   `storageNodeUpsert` (`PathNodeStorage.scala:62,98`). The CRC is checked at the end tag, before step 6.
6. **Write one synced final batch through `PathStateStorage.commitHandoff`** (`:782`). It already checks for no anchor, no
   done flag and no reset mark, checks the layout stamp and the root row, and writes `state.origin`, the done flag and the
   anchor under the state lock. That closes the checkpoint half of B-243. The `extra` passed to it carries the header of
   `C`, the window headers and bodies, the trusted weight, the best pointer and `endCheckpointImport`. It goes through the
   **checkpoint variant of `SyncHandoff.commit`**, `SyncHandoff.commitCheckpoint` (`SyncHandoff.scala:133`), since
   `commit` writes the SNAP keys.

No BlockDiff is written for the checkpoint block (it has no prior), as for a SNAP pivot. `forcePersist`
(`CheckpointImporter.scala:419`) belongs to the Hash layout only and has no place on this path.

**A failed or killed import, and no retry** (user, 2026-11-18, decision 4; review, 2026-11-18).
- **A failure after the first write** (a window, node or code refusal, an assertion, a CRC failure) clears the partial
  `t`/`u` rows through the reset mark (`clearForResync`, or `clearGenesisStateForSync` on a genesis anchor). It **records
  the refused archive by its hash** in AppState, and the node falls back to SNAP from clean state. A refusal at step 1 has
  written nothing, and only records the archive.
- **A kill**: a node that **starts with `CheckpointImportInProgress` set** does the same. It reads the archive's hash from the
  marker, records it as refused, then clears through the mark. The refused record is not among `stateClearRemovals`.
- **No retry.** The import is attempted on a start only when the refused record does not name the archive, or the operator
  sets an explicit retry flag. Without this, `SyncController.scala:~2195` re-runs the import on every start while the best
  block is 0 (a SNAP run that has not handed off), and each run would wipe that SNAP progress.
- **The archive's hash** is keccak of its header block (fields 1 to 9). It is known before the first write, so a killed import
  can be recorded from its begin marker. It names the chain, the block and the TD, so a new archive for another block is
  not refused.
- **Names (T292, PR3).** The AppState key is `checkpoint.import.refused`: comma-separated hex archive ids, the last 32 kept,
  oldest dropped first. It is **not** in `stateClearRemovals`, and a refusal writes it (synced) before the clear, so a kill
  between the two still finds the import key, which carries the id as its third field
  (`checkpoint.import.inProgress` = `<state root>:<start ms>:<archive id>`; a key an earlier release wrote has two fields and
  names no archive, so nothing is recorded for it). The operator's flag is `fukuii.sync.checkpoint-sync-retry-refused`
  (default false): the importer imports a refused archive when it is set, and a success removes the id in the same batch as
  the anchor. **Both layouts record** a refusal and skip a refused archive (the hash layout has no clear: it keeps its key,
  as before). **Only a content fault is recorded** (user decision, 2026-11-18, B-384; it narrows PR3, which recorded
  every refusal after the header block).
  - Recorded: a bad node or code entry, a hash mismatch against the frame, each of the five assertions, a code-completeness
    gap, a window refusal (it does not chain, its bodies, a non-canonical RLP), the trust checks that are about the archive
    itself (chain id or genesis, the TD and TTD rules), and a refused final batch.
  - Not recorded: a truncated stream, a CRC failure, an I/O or read error, an `UnexpectedBlockHash` (the operator's config
    may be the wrong one), `NoExpectedBlockHash` (a configuration error), a datadir that holds the state of a block above
    the genesis, and an archive whose header block cannot be read (it has no id). The partial `t`/`u` rows are still cleared
    through the reset mark, exactly as for a recorded refusal; the archive is only not recorded, so a new download or a
    corrected config is imported at the next start with no flag. On the hash layout the key stays, and the importer
    rewrites it without the archive's id, so that the next start does not record it as a killed import.
  - The class is a property of the refusal (`Refusal.archivesFault`, `DecodeError.archivesFault`), not matched by text.
  - A kill is still recorded: nothing says what the kill interrupted.

**Golden streams** (S0 item 8a; contents, review, 2026-11-18). Before PR1 merges, these streams are pinned byte for byte.
Together they carry everything the review listed. One stream cannot carry both a PoS header and a window body, because the
importer refuses that mix, so the content is split between two valid streams:
- **Stream A (ETC-shaped, PoW):**
  - two accounts sharing one storage root;
  - one inline storage leaf, from two slot keys whose keccak shares an 8-nibble prefix. The slots are found by a birthday
    search over about 2^16 candidates and pinned in the test.
  - one code entry;
  - a window with one body: `C` or a block within `C-1..C-4` whose header names an ommer.
- **Stream B (ETH-shaped, PoS):**
  - a post-Cancun checkpoint header (`withdrawalsRoot`, the blob gas fields, `parentBeaconBlockRoot`);
  - a chain id wider than 32 bits (7091047534);
  - a headers-only window.
- **Stream C:** stream A with one window header whose `parentHash` is wrong. It must be refused `BadFormat`.

**Slicing: three PRs, one release** (review, 2026-11-18).
- **PR1:** the v2 codec, the exporter and the golden streams (T227, T228, T229, T289). **The format is signed here.** PR1
  breaks Hash-layout import until PR2, so PR1 and PR2 must ship in the same release.
- **PR2:** the stack-machine importer, the five assertions, the window, code completeness and the trust checks (T222 to
  T224, T226, T230, T290).
- **PR3:** atomicity on the unified layout, the failed-import clear and no-retry, and lifting the refusal at
  `ConfigValidator.scala:~111`, plus the docs (T225, T231, T232, T291, T292).
- **Not doable in a container:** M9 (T233; it needs synced Mordor and Sepolia nodes on this layout), EG-9, EG-12, and T234
  (a user decision).

**Size of the change.** About 800 main and 600 test lines across the three PRs:
- the exporter walk, about 220 lines (it replaces the `visited` DFS and sorts the codes);
- the writer and reader, about 140 (the header block, the flag, tags `0x03` and `0x04`, CRC32C);
- the importer, about 360 (the machine, the five assertions, code completeness, the trust checks);
- the retry record, about 80.

Archives are larger than version 1 by the dedup factor, which M9 measures on Mordor.

**Operational notes** (review, 2026-11-18). The EG-12 harness **stops sync before it exports**. An export takes hours and fails
with `StateNotHeld` (`CheckpointExporter.scala:87,390`) if the anchor moves under it.

**Bootstrap and operators.** No version 2 archive exists until a node on this layout has synced and exported one, and version
1 archives are refused with a message naming the format. Nothing external depends on the old archives (user standing rule), so
they are discarded. The first archive for each chain comes from the track's own gate runs: Sepolia and Mordor in EG-9, and ETC
mainnet from the EG-12 node, which has no other source because fukuii has never synced ETC mainnet.

## F. Pruning

**Retention** is 4.5: records below the retention floor (`pruning.history`, widened by the consensus client's finality lag on ETH) are deleted inside the next canonical batch. Today's prune runs
after each save in a separate write (`Blockchain.saveBlockState`, `Blockchain.scala:133-134` -> `onBlockSave` ->
`pruneLocked`, `StateStorage.scala:263-287`); `onBlockSave` becomes a no-op because the batch already pruned.
**Idempotence:** point deletes in an atomic batch, with a catch-up loop of at most 16 heights; no `deleteRange` (which is not
part of the atomic batch, `DataSource.scala:95-102`) is used. A reorg leaves the reversed blocks' records until their height
ages out, because a re-adoption needs them. **Reorg beyond retention** is refused (C). **`archive`** keeps every record, moves are unbounded and chunked (4.6),
and a view deeper than `state.archive.view-reach` is refused with a documented error (NG-6, OQ-3). **Disk model** is section 12.

## G. The hand-off (item 10, both chains)

**ETC SNAP on the path-keyed families is already proven in the dev loop.** The shipped build forces the schemes by chain:
`require(config.storageScheme == expectedScheme ...)` (ETH to Path, ETC to Hash, `SyncController.scala:476-480`). Spec 022's
T057 runs (S14, R8, U7, P3, P4 on `654c1682f`) were Mordor on the Path scheme "on a local jar with the ETC guard removed,
never committed"; each ended in a clean audit pass over the head (5.54M nodes, 2.72M accounts, 0 holes), and P7 handed off and
followed the head for ten minutes (`specs/022-snap-heal-convergence/tasks.md:391,480`). That is Mordor, not ETC mainnet. Spec 022's
reasons for keeping Hash on ETC (an extra export scan, two to three times the disk) disappear with the export. In this track the
guard and the Hash branches go together: `StorageScheme.Hash` appears 64 times in 18 main files (`AccountRangeCoordinator`,
`ContractWorkCarry`, `AccountTrieAssembly`, `HealInvariant`, `StorageRecoveryActor`, `SyncController`, `SNAPSyncController`,
`SnapTrie`'s hash trie and others), all deleted in the retirement slice, with the 016 ratchet (`scripts/snap-split/verify.py`)
checked on every PR that touches `snap/`.

**The ancestor window is a hand-off precondition, on both chains (S0 items 15 and 8; forge section 5c).** `SnapFinalization`
stores only the pivot's body (`SnapFinalization.scala:422`). Two things then read below the pivot and are wrong when it is
absent:
- **BLOCKHASH** in the first 256 blocks after the pivot walks parent hashes through stored headers and, when they are missing,
  falls back to the canonical index, which SNAP never fills (`AncestorBlockHashes.scala:29-34,56-62`): a wrong result, then a
  state-root mismatch. The existing deferred-backfill hold covers it only where it is switched on (`SnapFinalization.scala:214-226`,
  ETH's setting; `deferChainBackfillUntilStateComplete` is off by default).
- **Ommer validation** reads up to 6 ancestor blocks, header and body, and they come back short when missing
  (`BlockValidation.scala:35-56`): a canonical block in the first six after the pivot whose ommer's parent is below the pivot
  then fails `ommersParentsAreAllAncestors` (`StdOmmersValidator.scala:119-127`) and is rejected as invalid. PoW only.
Mordor's low ommer rate and T063's `chain-download-enabled=false` hid both. So before hand-off (C5a) `AncestorWindow.ensure(pivot)`
holds until the **256 headers below the pivot** (their parent-hash chain verified) and the **ancestor bodies** are stored (B-302: the bodies of the pivot and the 4 blocks below it that name ommers, on ETC only),
fetched through the existing `PeersClient` or satisfied by the chain downloader's coverage. The same window is carried by a
checkpoint archive (E.1, entries 0x03 and 0x04). BLOCKHASH needs the headers on ETH as well, so the code is shared; the
6-body part is gated on PoW.

**ETC mainnet readiness, and the route for EG-12 (forge section 5).** The first successful ETC mainnet sync is a gate of
this track (user decision, 2026-11-06). The route is **SNAP on the unified layout, with public ETC peers**: a checkpoint is
impossible because no archive exists (the gate produces the first), and a sync from genesis takes one to three months
(`specs/022-snap-heal-convergence/research.md:351`). ETC's state is about 90M nodes (`specs/003-*/spec.md:16`, `005-*/spec.md:16`),
roughly a ninth of Sepolia's 787M (`022/spec.md:23`), and with no copy the T063 blocker does not apply. Why every earlier ETC
sync failed (all on the Hash scheme, which the guard at `SyncController.scala:476-480` forced; no attempt reached hand-off, so
the ETC-only post-hand-off hazards were never met):
1. Mantis SNAP had never met a live ETC snap peer; eight bugs were found, including range progress lost at every serve-window
   expiry (`docs/reports/SNAP-Resolution.md:15,44,155-159`), since fixed.
2. Few ETC peers serve snap: the ETC Coop bootnodes first ran without `--snapshot`, and workers were capped to 1 to 4 peers
   (`SNAP-Resolution.md:95,211-224`).
3. Post-SNAP healing at ETC scale: an in-memory frontier ran out of memory, the walk ran at about 1,000 to 1,170 nodes/s, heal
   was pinned to one root against a serve window of about 128 blocks, and a 16 to 20 h verification walk became 30 to 40 h (specs
   001, 002, 004, 005, 006, 007).
4. The root cause was non-convergence on a moving pivot ("present does not mean complete", V1 to V3); ETC is named as affected
   (`022/spec.md:21-35`). Spec 022 fixes it, proven on Mordor with one local peer (`022/tasks.md:476-480`).

What EG-12 therefore needs: spec 022 fully landed (slice 5, no gate walk) in 0.11.0; the C5a hand-off with no publish and the
ancestor window; the PoW arms of C4 (the 24 h follow meets routine forks); C6, which removes the guard and routes ETC through
the branches Sepolia exercises; and a **peer precondition**: the node logs and records the number of snap-capable ETC peers at
start, and if there are fewer than 2 the user decides whether a declared local core-geth peer is allowed in the gate run
(Mordor's evidence used one). Host figures (disk, heap, CPU) are recorded against spec 007's CPU finding. The pass conditions
are in plan EG-12.

**What replaces `startPathPublish`** (`SnapFinalization.scala:441-469`, `onPathPublishDone` `:475-508`, the `pathPublish` var
`SNAPSyncController.scala:304`, the `PathPublish*` messages `:891-906,1317-1320`, and the dispatch-table and idle-totality
specs that list them): nothing is copied. `finalizeSnapSync`'s Path branch (`:188-212`) keeps the #1555 root-presence check
(`FinalizationPolicy.pathPivotRootAbsent`, `:197-202`), runs the hand-off sample (below) on the blocking dispatcher, and falls
through to the existing anchoring code, with the anchor and layout marker added to the synced flag commit (7.4).

**Where the hand-off sample (spec 022 decision 11 / D9) moves.** Today it piggybacks on the publish's full scan:
`PathToHashExporter.publish` samples while it streams every node (`:164-179`), then re-reads the sampled leaves through the
hash store (`:197-220`). Without the scan there is nothing to piggyback on. It becomes `PathHandoffSample` (in `db/storage/`,
called from `SnapFinalization`): the same strata (`AccountSamplePerNibble` 256, `StorageRootSamplePerNibble` 16,
`EmbeddedSamplePerNibble` 16, `LargeStorageTries` 16, `LargeStorageSamplePerTrie` 64, `:92-96`) and the same
`tooManyMisses` rule (`:84`), but **sampled by random seeks** in `t` and `u` (a seek lands on a row; take the next leaf rows)
and **checked by root-to-leaf lookups through the path-aware trie**, which is what execution will do. Cost falls from hours to
seconds. Keys are not prefix-ordered (2), so strata are by first byte of the key, and the sample is documented as a
reachability sample, not a root recompute, exactly as decision 11 says. `PathToHashExportCheckSpec` ports its cases.

**How the audit and finalization become position-aware.**
- The audit already walks by position (`AuditFrame(position, hash)`, `AuditWalk.scala:30-64`) and re-resolves a moved
  position from the current root. Three seams change. `AuditReader.nodes` takes `(position, hash)` and reads `t` or `u`
  (`rawNodesAt`: a `multiGetOptimizedNoFill` over the CF keys, `DataSource.scala:66-67`, then a keccak check that classifies
  Absent, BadKeccak, Undecodable or **moved**). `repairNode` and `deleteBadNode` (`BackgroundAudit.scala:694,748`) become
  `repairNodeAt` and `deleteBadNodeAt` with today's contract: judged at write time, `stillReached` asked from the anchor root
  at the position, bytes read again after the look, a node that passes keccak never deleted. A **stale** read (6.3) is never
  a delete reason.
- The audit's root is the anchor's. A block commit that moves the head under the walk makes some positions "moved", which the
  walk counts and re-resolves, as it does for a re-peg today.
- Finalization has had no verification walk since spec 022 slice 5; what stays position-aware is the #1555 presence check and
  the hand-off sample above.

**How the DC-1 / 016 FR-044 barrier is met.** Today the exporter's output must be durable before `snapSyncDone`
(`StateIngest.scala:71-92`). With no export, the state SNAP wrote *is* the access store, and the barrier is the synced
completion commit: the WAL is on for every write, and `commitSync` of the three flags syncs every earlier WAL record, so the
`t`/`u` writes are durable before a recovered `snapSyncDone` (research 17: "already met"). The track adds the anchor
to that same synced commit, so a recovered `snapSyncDone` implies it (the layout marker was stamped at creation). `StateIngestDurabilitySpec` is updated to pin
the order: ingest writes, then one `commitSync` carrying flags and anchor. `pruning.mode = inmemory`, the one mode where the
barrier needed `forcePersist` (`StateIngest.scala:84-92`), is retired (4.6), so `forcePersist` is deleted and the barrier holds
under `basic` and `archive` with no cache to flush. A durability test pins it: kill -9 immediately after the synced commit,
restart, and the `t`/`u` rows, the anchor and the best pointer are all there.

**The layout marker and its detection rule** are 5.2 and 5.3: one marker, one rule. A datadir without the marker is refused
unless it is empty, on either chain; there is no adoption of a mid-SNAP, mid-copy or finished-copy datadir, and no probe of CF `n`.

## H. Golden bytes and formats

Sections 2 to 5 are the answer: the CF `v` key (41 bytes: kind, number, hash); the undo and redo records (version,
kind, flags, header, sorted entries, CRC32C) with seven pinned vectors; the `db.format` number; the unchanged `t`/`u` keys (`HP(path)`,
`owner ++ HP(path)`); the `state.anchor` string `v1:<hash>:<number>:<root>`; the `state.layout` string `path-live-2`. HP keys
are not prefix-ordered (`PathNodeStorage.scala:154`), so nothing relies on key adjacency: pruning is a range of record
keys by height, subtree deletion is a list taken from the diff, and the sample strata are by first key byte. The existing S0c
vectors for CF `t`/`u` keys are reused unchanged.

## I. Spec 022 invariants, when the path store becomes live state

| Invariant or mechanism | Effect |
| --- | --- |
| "Present means complete" (V1), `HealInvariant`, the marker (D7) | Holds at hand-off structurally on Path (healing deletes dangling positions, D10; `PathNodeStorage.scala:124-164`). After hand-off the commit batch keeps it: a block writes every node it changes together with the vanished positions, atomically, so a parent is never written without the children the block created. Holes left by a lazy hand-off stay holes (unchanged); the audit repairs them. The heal marker and the layout marker are separate keys with separate meanings |
| V3, aliased storage tries | Gone by construction: each owner has its own positions. The Hash-scheme alias handling and the seed mechanism for excluded accounts (D5, Hash) are deleted with the scheme |
| Excluded accounts, Path (D5: delete the account's trie positions at heal start) | Pre-hand-off only, unchanged. An excluded account left at a lazy hand-off is a hole: the first block that touches it meets a missing node, the importer fetches it **by position** (E), and `repairNodeAt` writes it |
| Deepest-first heal, held-memory cap, atomic chain commit (D1, D3) | Pre-hand-off only, unchanged. They write `t`/`u` through `PathNodeStorage.writeNodesWithDeletes`, already position-keyed and atomic |
| On-demand repair (decisions 1 and 15) | Becomes position-conditional (7.5). A node that is a different *valid* version at that position is, for this store, a wrong row: the anchor's root names another there, so `repairNodeAt` overwrites it (user decision 2026-11-18, B-370), logged at ERROR and counted. `deleteBadNodeAt` still declines it |
| The full-trie walk as a background audit of the hash store (D8) | Walks the path store by position, from the anchor's root |
| `HealInvariant.isEmpty` (D7) | Must treat `anchor == genesis` as empty (5.4), or genesis rows in `t`/`u` force the walk on every fresh datadir |
| Stale rows in `t`/`u` from earlier pivots | Inert (reads verify) and not part of any BlockDiff (3.3). They make `PathNodeStorage.isEmpty` false, which 5.4 handles for genesis |
| `PathToHashExporter`'s "stale nodes are harmless" | Still true for reads; the hand-off sample counts them as stale, as now |

## 13. Measurements required before the numbers above are frozen (DC-14: no claim without one)

As of 2026-11-21 none is measured as specified. M3 and M7 have stand-ins (`baselines/m3-layer-heap.md`;
`baselines/m7-c1.md`, a live Mordor check of C1 that lacks the jar comparison and JFR), and `baselines/dc14-C5b.md` holds
partial DC-14 figures. The rest wait on the pinned jar and live hosts (B-203, B-393).

| ID | Measure | On | Decides |
| --- | --- | --- | --- |
| M1 | changed positions, diff bytes (prior plus next) and vanished positions per block; p50, p99, max | Sepolia, Mordor, Platåberget | overlay budget, `max-layer-bytes`, section 12 |
| M2 | unpromoted payloads at once, and promotion lag (`newPayload` to `forkchoiceUpdated`), over 24 h of head following | Sepolia | forward-layer count and bytes |
| M3 | JVM bytes per diff entry (JOL) | any | converts M1 bytes to heap |
| M4 | keccak-verify cost per block, with and without the decoded-node cache | Sepolia replay | whether verify-on-read needs a cheaper form |
| M5 | stale-view rate and retries under head follow, **under a regular-sync catch-up burst** (8 moves pass in under a second), and with 8 concurrent `debug_traceBlockByNumber` and rpc-compat | Platåberget, Sepolia | `max-view-age-moves`; the lock fallback (6.3.3) |
| M6 | `moveHead` latency for 1, 2, 8, 32 blocks; `forkchoiceUpdated` p99 | Platåberget with forced reorgs | the promotion latency budget |
| M7 | `[IMPORT-TIMING]` and allocation rate (JFR) per block, ETC (Mordor) and ETH, against the pinned pre-track build, after C1 and at the gate | Mordor, Sepolia | that the shared trie change costs no more than the budget (spec 007) |
| M8 | in-place commit versus today's commit, per block, and total bytes written | Platåberget, Sepolia | the write-amplification claim |
| M9 | archive v1 versus v2 size and node counts, and how many hashes occur at more than one position (the sharing the dedup hid), per chain; archive-mode diff growth per day | Mordor, Sepolia | the version 2 size claim (E.1) and the `archive` disk figure (4.6) |
| M10 | ETC: fork rate and depth distribution, `moveHead` cost at depth 1 and 2, proposer-view cost per generated block | Mordor with a local miner | the PoW reorg budget and the mining latency |
| M11 | *(withdrawn: the `inmemory` mode is retired, 4.6)* | | |
| M12 | cost of the ancestor window (256 headers, up to 5 bodies after B-302) at hand-off, with and without the chain downloader's coverage | Mordor, Sepolia, ETC mainnet | the hold time of `AncestorWindow.ensure` (G) |
| M13 | PoW branch lengths adopted by `reorganise` (blocks per `settleHead`) and their layer bytes; the longest BlockQueue branch seen | Mordor with a local miner, ETC mainnet follow | `pinned-max-bytes` and whether the reverse-then-commit fallback is needed (6.4) |
| M14 | cost of importing ETC blocks 0 to 1M, 1M to 2M, from genesis, on the unified layout, and the size of a `chain.rlp` export | the dev host | whether the EG-1 ETC import is feasible (its source was named on 2026-11-07, plan open item 1) |
| M15 | rows per deleted storage owner (p50, p99, max) and tombstones written, on the ETC 0 to 5.1M import and the Mordor imports; and the largest diff over every chain (forge S0 item 5, beacon S0 item 5) | ETC import, Mordor, Sepolia, Platåberget | `max-entries-per-owner-delete` (must sit well above the observed maximum) and `max-record-bytes`; the zero-tombstone gate of EG-4 and EG-15 |

---

## 14. Decisions in force, and where I still see risk

**Decided by the user, 2026-11-06 (treated as fixed):** Option Y, write-through, the changeset record, spec 017 parked with the
decorator rule, checkpoint import funded, T064's intent run on a fresh datadir, two pruning modes (`basic`, `archive`) on both chains with `inmemory` retired, the
overlay budget left to M1 and M2, the first successful ETC mainnet sync as a gate (EG-12), and the standing rule (one track for
both chains, no legacy-datadir machinery, no release-level transition). Under the standing rule a datadir without the
marker is refused whatever its state (mid-copy datadirs included), and ETC moves in this track (there is no 10b).
The decisions made since, slice by slice, are in plan.md's "Decision log".

**Risks that remain, none a blocker:**
1. **ETC mainnet has never been synced by fukuii, so there is no pre-state and no oracle for it.** Every Hash-scheme attempt
   failed, none reached hand-off, and the ETC-only post-hand-off hazards (the ancestor window, ommers) were never met (G). EG-12
   is the first ETC mainnet sync, on the unified layout; ETC's state is about 90M nodes (not hundreds of millions). Until it
   passes, ETC mainnet consensus rests on ethereum/tests, Mordor and an offline import from genesis (plan EG-1), and nothing
   re-executes ETC mainnet from 5.1M to the head. The source of the ETC blocks 0 to 5.1M for that import was decided on
   2026-11-07 (plan, open item 1; T010): this project's own ETC mainnet sync, exported the same day with
   `fukuii etc export` (`baselines/README.md`). M14 measures what the import costs.
2. **No in-tree oracle after the last slice.** The Hash scheme is deleted in the same track, so the differential oracle is a
   pinned pre-track jar kept outside the tree, with its recorded roots and the ETH hive and EEST baselines (pass lists per
   suite), until EG-12 passes and the first ETC v2 archive has been re-imported on a second datadir, and at least one release
   past C8b.
3. **Breadth.** One track carries both chains, the readers, the overlay, the hand-off, the checkpoint format and the deletion of
   the Hash scheme: estimated at about 21,200 lines added (about 11,050 main, 10,140 tests) and about 6,800 removed (an
   estimate from the S0 reviews, not re-measured against what merged; T016). PRs stay one slice each, with the in-development guard
   keeping staging green, but `forge` and `beacon` carry a larger review load than a staged plan would give them.
4. **The shared trie change is on the path of both chains' consensus** with no Hash-scheme fallback to compare against in tree
   (risk 2). M7 and EG-1 are the control.
5. **"Receipts stored implies state present" breaks** for a block executed and not promoted (Part 2, D); repaired there with
   local re-execution.
6. **A replaced storage trie** (3.6). Post-Cancun this is small on ETH. ETC has full SELFDESTRUCT deletion before Olympia, and EIP-6780
   from Olympia (ECIP-1112; `EvmConfig.scala` `OlympiaConfigBuilder`): before it a destroyed account is deleted outright on
   every fork, from it only one created in the same transaction; EIP-161 touch-deletion applies on ETC only from Atlantis, block 8,772,000 (`EvmConfig.scala:185-189`;
   `eip161-block-number` is disabled at `etc-chain.conf:40`), including an "empty" account with non-empty storage. ETC's deletion
   load is SELFDESTRUCT before Olympia, plus touch-clearing after Atlantis. The bound skips the deletion and writes a tombstone rather
   than failing a valid block, so the cost is a leaked dead trie and a refused deep reorg across it, never a stalled chain. A
   full sync from genesis is not a supported resync path. **A tombstone at or near the head is the expensive case** (a routine
   depth-1 reorg then escalates to a re-SNAP): EG-4 and EG-15 assert zero tombstones, M15 sets `max-entries-per-owner-delete`
   well above the observed maximum, and the recommended resident-reverse-diff mitigation (3.6) is the follow-up if M1 or M15
   ever show a record-size tombstone.
7. **Archive mode on a busy chain** grows by one diff per block (M1, M9).
8. **Mining and block generation** must never write a row; the proposer view is the control (E table; S0 item 12), and a mined
   block's root must equal the root its import computes (gate EG-6).
9. **Pinned layers against a long PoW branch** (6.4): the pinned cap is a guess until M13; the fallback is reverse-then-commit with
   rollback from records.
10. **Concurrent writers** (7.0): the lock and compare-and-set are new on every in-place path; the deterministic concurrency test
    is a gate item.
11. **Escalation is expensive and must not loop** (Part 2, D): a re-SNAP stops mining and state RPC for hours on ETC mainnet and
    costs a validator its duties on ETH. So it needs a persistent trigger (64 consecutive refusals on PoS), a cool-down
    (`state.recovery.escalation-cooldown`, 6 h, counted in a metric), and a loop guard (a branch that caused an escalation and
    is offered again after the re-SNAP, now `ReorgTooDeep(Pivot)`, is dropped at ERROR level and does not escalate again). The
    runbook says so. EG-14 induces one escalation and asserts the unattended recovery.

---

## 15. The state history of an archive node (B-1149)

**Status** (2026-12-24): design reviewed; PR 1 (format and writers) merged, #2483; PR 2 (reads and serving) written. The user decided on 2026-12-24 that an archive node of 1.0.0 answers for the state of
any block it has executed, at any depth, through a history keyed by trie position and height. This section is that format. It
ships in 1.0.0 and falls under 4.4 from then on. Author: `vault`. `beacon` and `forge` reviewed it on 2026-12-24: approved with changes, none critical;
the key and the read rule hold. Their findings (B1 to B4, W1 to W5) are worked in below, each named where it is met.

It supersedes, for `pruning.mode = "archive"`: the `archive` row of the table in 4.6 and its "Archive reach" paragraph as far as readers go,
and in spec.md NG-6, OQ-3 and the `archive` half of FR-033 (amended by T344). `basic` keeps
everything it does today, byte for byte.

**What was measured** (2026-12-24, `4912847272`, ETH 0 to 1.0M, offline import):

| | `basic` | `archive` |
| --- | --- | --- |
| Import | 1,283 s | 2,135 s |
| Database | 1,148 MB | 6,571 MB |
| CF `v` | 20 MB | about 5.4 GB; 5.1 GB raw became 4.2 GB on disk by block 0.9M (LZ4 leaves 82%), written once (no compaction rewrite) |

Reading behind the head merges every record between the two blocks (`ReverseIndex`). With the default heap, the
first reads after a start (depths 100 to 10,000) timed out at 20 s, 100,000 took 9.6 s, and 250,000 and deeper were refused (`maxReverseIndexBytes`, 64 MiB).

### 15.1 Layout

A row says **what a position held before a block changed it**, not what the block left there.

| CF | Key | Value |
| --- | --- | --- |
| `y` `AccountTrieHistoryNamespace` | `len(1) ++ HP(path) ++ height(8, BE)` | the row of CF `t` at that position before block `height` |
| `z` `StorageTrieHistoryNamespace` | `owner(32) ++ len(1) ++ HP(path) ++ height(8, BE)` | the row of CF `u` at that position before block `height` |

`HP(path)` is the live row's key (section 2), 1 to 33 bytes; `len` is its length. The letter `x` is reserved by spec 025.

**A fixed width was measured and not taken** (T351, 15.10): `HP(path)` padded with zeros to 33 bytes, then `len`, then the height. It allows a filter on the whole position, but its files are no smaller, and it
writes 2.6 times the key bytes to the log and the memtables. Whether the filter would pay for that on reads was not settled.

**Value.** Empty: there was no row. First byte `0xc0` or above: the node's RLP in full, as in the live row (a stored node is always an
RLP list). First bytes `0x00` to `0xbf` are reserved, for example for a delta against the neighbouring version. A reader refuses
them, so the first use of one raises `db.format` and is an in-place upgrade. No checksum: a node is checked by the hash its parent
names, and RocksDB checks its blocks.

**Why the length byte.** `HP(path) ++ height` alone is ambiguous in order: the root's key `00` is a prefix of `00 00`, the key of path
`[0,0]`, so the rows of one would lie between the versions of the other. With `len` in front, two different positions either differ
in the first byte or have equal length and differ within it. So no position's code is a prefix of another's; the owner is of
fixed length and changes nothing. **All versions of a position are contiguous**, in height order.

**Why the superseded version, and not the version a block left.**
- *A state begins with nothing to write.* A genesis, a SNAP pivot and a checkpoint need no history rows. If a row held what its
  block left, every position untouched since the start would need a base row: a second copy of the whole state.
- *The current version is not duplicated.* It is in `t` or `u` only. The live read path and its writes are unchanged.
- *A write needs what the commit already has*: the prior, which the undo record lists.
- *A row can be dropped on its own.* The row at height `N` serves blocks below `N` only. A later release that keeps a bounded history
  can delete it knowing nothing of other rows.

**Why the height is big-endian and not inverted.** The read wants the *earliest change after* `H`, which is a forward seek. Inverted
heights serve "the newest at or below `H`", which is the other row meaning.

### 15.2 The read

For position `p` in the state of block `H`, with the disk at anchor `A`, `H < A`:

```
1. seek the first key >= code(p) ++ BE(H + 1), bounded above by code(p) ++ ff*9, one byte longer than any height, so that no key of p is left out
2. found:      its value is the answer (empty: no row)
3. not found:  the live row at p is the answer
```

**Proof.** Let `P_N` be the content of the live rows after block `N`'s batch. The writer's rule (15.3) is that block `N` writes a row at
`(p, N)` exactly when `P_N(p)` differs from `P_(N-1)(p)`, holding `P_(N-1)(p)`. Let `M` be the least height above `H` with a row at `p`.
Then `p` did not change in `H+1 .. M-1`, so `P_H(p) = P_(M-1)(p)`, which is the row at `M`. If there is no such `M`, `p` did not change
after `H` and `P_H(p) = P_A(p)`, the live row. So the read gives `P_H` at every position. When `H` was the head, every node its state
root leads to was in `P_H` at its position: that is the invariant execution relied on. What else `P_H` holds (leftovers of replaced
tries, stale sync rows) is named by no parent and never reached.

**Each answer is also checked.** The trie knows the hash it wants, and a node that does not hash to it is not returned. Starting from
the header's `stateRoot`, a history read can fail, but it cannot return a wrong state.

**Opening a view of block `B` at height `H`:**
- `B` is the anchor: today's view, with no history. This is the at-head fast path.
- `B` is above the anchor, or held as a forward layer: as today.
- `H` is below where the history begins (15.8): `StateUnavailable`, naming that block.
- Otherwise the root row is read at `H` and must hash to `B.stateRoot` (or be absent for `EmptyRootHash`). If not, `B` is not on the
  chain the disk is on: `StateUnavailable`. **This is the canonical check.** It needs neither the canonical index, which 7.0 forbids
  a state plan to trust, nor a window of ancestors. A side block with the same state root as the canonical one is served, correctly:
  one root is one state.
- When the root is not there, the canonical index is asked one thing: whether it names `B` at `H`. It moves with the anchor, in its batch.
  If it does, the epoch being the same, this is no reorganisation and the root row is **damaged**: it is logged at ERROR, once for a block,
  and counted as a fault of kind `damaged`. The index only names the refusal; it never makes a state served.
- A refusal of a block that is not on the chain is final only if the head stood still. If the head left blocks since the reading scope was
  opened, the view is stale: the request runs again **from the block's name on**, so a number finds the block that is there now, and a hash is
  told that the block is not held. While the head is being moved, the answer is -32005, ask again.

**Concurrency.** A commit or a reversal may land between steps 1 and 3. The rule is: the epoch is read before step 1; an answer that
hashes to what is wanted is returned whatever the epoch did, since content is fixed by its hash. Otherwise, if the epoch moved, the
read is made again (at most 8 times), and then the root is checked again at `H`. Root gone: `StaleStateViewException`, and the caller
asks anew. Root still there and the epoch at rest: the history has a hole or a damaged row.
A fault of a history view is **never** a `CorruptNodeException` and never a `MissingNodeException` with a position. Those lead to a
delete or a repair of the *anchor's* row (7.5), and this one is another state's. It is `Unplaced`, as on any view whose rows are not the anchor's (`StateView.placesAHole`, B-1184), logged at
ERROR as `[STATE-HISTORY]`. One exception: where the live row answered (step 3) and is absent, on a state that began with a sync, it is most likely
a hole the hand-off left (I), which the audit repairs. That is logged as a hole and not as damage of the history. **One such hole is never repaired** (B3): in a storage
trie that a later block replaced before anything read the hole. A repair is made only where the *anchor's* root names the node (`underAnchor`, 7.5), and after
the replacement it names none there. Historical reads through it fail closed for good; the other reads of that trie are right. An archive synced by SNAP can have one, an
archive executed from its genesis cannot. Operator documentation says so (T360). A forward move does not make a history view stale, so a long trace no longer ages out after
`max-view-age-moves` commits.

**Raw bytes are never handed out unverified** (B4). `PathMptStorage.rawNodesAt` returns what a row holds, whatever it hashes to: that serves the audit and the recovery
scans, which judge it themselves. A history view checks each row against the hash asked for and answers "absent" where it is not that node, or does not offer the call.

**The node cache.** `PathNodeCache` may be asked first, by position and hash: a hit is the wanted node by content. Reads of a history
view put nothing in it.

**In code** (PR 2): `PastState` is the read, reached through a `StateView` that gives no position's bytes unverified; `PathStateStorage.viewOfThePast` opens it. A state keeps the first
512 nodes it read, decoded, for as long as it lives, so the root and the upper levels are sought once. A row that says nothing was there, where a node is named, counts as a hole when the state
began with a sync, also in the history: the block that replaced the trie copied the hole into it (B3). On an archive whose state began at its genesis it is damage.

### 15.3 What a block writes

In archive mode, in **the same batch** as the state rows, the block, the anchor and the undo record: for each position whose row the
batch changes, one put in `y` or `z` at the block's height. The value is the prior:

1. The trie named an old node there: that node. It was verified by hash when it was read.
2. The trie named none (a node is created), or the owner's storage was replaced in this block: **the row that is on disk there**, by a
   point read, or empty when there is none. Bytes there that are no stored node (not an RLP list, or under 32 bytes away from a trie's root) count as none: no state names
   them, and a block is not failed for them.
3. If the row before equals the row after, nothing is written: no state row, no history row, no undo entry. **This is asked after the point read of rule 2, and before the
   diff is validated** (B1). `StagedChanges.settle` compares the logical priors, and there a trie made again with a node byte-identical to the dead row under it is
   (none, `n`). With the row as the prior it is (`n`, `n`), which `BlockDiff.validate` rightly calls a fault: left in, it would fail the commit, and drop the layer at a promotion.

Rule 2 is new. Today the record's prior is the *logical* one (3, rule 3), "none" for a created node even where a leftover row lies.
That is harmless for a reversal and fatal for a history: a dead trie whose rows are still there would read as absent. **In archive mode
the undo record takes the same prior as the history row**, so for a complete record the two list the same positions with the same bytes. The record's layout
does not change.

**A trie written and then destroyed in one block** (W3). `StagedChanges.reset` sets the next of everything the block had written for that owner to none, which reads as a delete.
In archive mode it is not one: a position of a replaced trie at which the block leaves no node keeps **the row of the parent's state**, and gets no history row. The same holds
where the new trie wrote a node and took it away again. So at each position of a replaced owner a block does one of two things: it leaves a new node there, over the physical
prior, or it does nothing. `commitInPlace` and `MoveBatch.forward` get this from one function, and the tests hold both to it.

**The history rows are taken from the block's diff, never from its undo record**: a record that became a tombstone by its size is empty (15.5), and the rows are still written.

**Every writer of `t` and `u`**, and what it does here:

| Writer | History |
| --- | --- |
| `commitInPlace` (PoW import, offline import, catch-up) | a put per changed position |
| `writeChunk`, applying from a layer (every promoted block on ETH) or from records | a put per changed position **of each block**, with the prior from `MoveBatch`'s virtual disk |
| `writeChunk`, reversing | 15.4 |
| `commitGenesis`, `commitHandoff`, checkpoint import | no rows; they write where the history begins (15.8), **in their own batch**: for the hand-off that is the batch with the pivot's anchor. They refuse a datadir that has `state.archive`; rows in `y` or `z` without it are left-overs, and are deleted first (15.8) |
| `repairNodeAt`, `deleteBadNodeAt` | **none**. A repair puts back what the state already names there; a history row would record the damage as a state |
| SNAP, healing, checkpoint rows, which write `t` and `u` directly (`StorageOrderedApply`, `AccountTrieAssembly`, `HealResponseProcessing`, `TrieNodeHealingCoordinator`, `CheckpointImporter`) | none: there is no anchor while they write. **That is held by an interlock, not by assumption**: on a data source whose archive has an anchor these writes throw (T349a). It is asked where a batch is **written** (`PathNodeStorage.commitDirect`), and not only where it is made: the storage coordinator holds updates it made earlier. The hand-off closes it before its own write, so a sync's write is before the anchor or refused. One that got through would change the live row under the history, and every height since that position's last history row would read it |
| `deleteEveryRowAndRecord`, `destroyStateForNewGenesis` | delete `y` and `z` with `t`, `u` and `v`; `state.archive` goes in the batch that removes the anchor. So a SNAP start on a genesis state clears it, and the hand-off writes it again for the pivot |

`MoveBatch` coalesces a chunk to one value per *state* row. **History rows are not coalesced**: each block of the chunk has its own.

**The offline import and its write-back buffer** (B-1128) need no change of rule: a block is one `update`, so a flush never parts a state
row from its history row. But the buffer saves less. It merges a state row that is rewritten in every block into one write, while
each history row is a key of its own that must reach the disk. It fills and flushes sooner.

### 15.4 Reorganisations

**The history holds the canonical chain only**, so its key needs no block hash. A block executed beside the disk (a forward layer)
writes nothing.

- **Reversing block `N`** puts back each prior, as today, and deletes the row `(p, N)` for each entry `p` of its undo record. Those are all the
  rows block `N` wrote, because the two sets are equal (15.3).
- **Applying a block** writes its rows as in 15.3. A batch that reverses one block at height `N` and applies another settles each key
  `(p, N)` to its last value before it is written, as it does for state rows.
- **Path independence.** Reversing restores `P_(N-1)` exactly, leftovers included, since the priors are the rows. So a block gives the
  same history rows whether it was committed in place, promoted from a layer, or applied again from its records. This is a test.
- **Crash safety.** Each batch of a move is one RocksDB write batch over all families, recovered from the log as a prefix. After a crash the
  history is the history of the anchor on disk, also in the middle of a chunked move.
- **Below the beginning** (W2). On a datadir that became an archive at block `X` (15.8), a reversal may go under `X`, by records from before. One batch can reverse to a fork `F`
  below `X` *and* apply blocks up to `Z`, so the beginning is not the block the batch ends on. It becomes **`min(X, F)`, with that block's hash**, in the same batch: `F` is the
  lowest block the batch reaches, and every block above it is applied with history rows. A later chunk that only applies does not touch the key.
- **A record from before the archive has logical priors.** Where one is applied again and names no prior at a position that holds a node, it is refused as a bad redo record is: deleted, and the block executed again. Applied, it
  would leave an undo record that deletes a row the history relies on.

### 15.5 Replaced storage tries: nothing is deleted

**What happens today.** The brief for this work took the code at `PathStateStorage.scala:2464-2468` for a range delete. It is not one. When
a storage trie is replaced whole and has more than `max-entries-per-owner-delete` rows (1,000,000) or 64 MiB of them, its rows are **left in
`u`**, and the block's undo record is a *tombstone*: a header with no entries. A record above `max-record-bytes` is a tombstone too, but there
the rows were all written and deleted. The hole is real in both cases: no reverse index crosses such a record. No data was lost in the first.

**The rule in archive mode: the rows of a replaced storage trie are never deleted, whatever their number.** The block writes the rows of the trie
that takes its place, if any, each with the row it overwrites as its prior. Every other row stays.

- **It closes the hole.** For a block before the replacement, an untouched dead row has no history row above `H`, so step 3 reads it live: the
  right node. An overwritten one is found by the seek, because its prior was read from the disk and not taken as "none".
- **There is no unbounded batch**: nothing is scanned, listed or deleted. So there is no chunking, no resumable marker and no range rule, and no
  crash state of their own.
- **It costs no disk.** The dead rows are history the archive must keep. Moving them to `z` would write them again to hold the same bytes.
- **It is one path.** A rule for tries of over a million rows only would run almost never and be wrong when it did.
- **The undo record is then complete** and no tombstone is written for this cause. A reorganisation across a large self-destruct, refused today,
  works in archive mode.

After the replacement the rows are unreachable: the account's storage root names none of them. Removing the *account* is an ordinary change
in the account trie, with ordinary history rows.

**A record above `max-record-bytes`** stays a tombstone for reorganisations, and 3.6 still refuses a move across it. History rows have no such bound, and reads across that block work.

**Dead rows are not a trie.** `u` of an archive holds rows of tries that no account names, whole or partly overwritten. Whatever scans `u` (the audit, the hand-off sample, the exporter, a
count for metrics) starts from an account's storage root, or takes a row for a row and nothing more.

*Consequence for tests*: `u` of an archive holds more rows than `u` of a `basic` node at the same block. Gates that compare the two compare
what the root reaches, not the families.

### 15.6 Do the changeset records stay? Recommendation: 65,536 blocks

The history replaces `v` for reading. A reorganisation still needs the undo record: it lists the positions of one block, and the history, sorted by
position, cannot answer "what did block `N` change" without a scan of both families.

| Records kept in archive mode | Disk on ETH 0 to 1.0M (5.4 kB a block) | How far back the head can be moved |
| --- | --- | --- |
| all, as today | 5.4 GB, **on top of** a history of the same priors | 65,536 (`HeadMovePlan.MaxBlocks` caps a plan) |
| **65,536 blocks (recommended)** | 0.36 GB | 65,536: nothing is lost |
| the retention of `basic` (512) | 3 MB | 512: ETC was reorganised by 3,700 to 7,000 blocks in 2020 |

**The records are what bounds a reorganisation on proof of work**, not the view. A heavier branch is first executed on a view of the fork block, which
reaches `state.archive.view-reach` blocks (1,024) and 64 MiB of changes. Where the fork lies deeper, the head is moved back by the records and the branch is
committed in place (`ConsensusImpl.commitInPlaceAtTheCap`; tested on an archive below its view reach, T183). This design changes neither path. So records cut to
512 would refuse a reorganisation that an archive follows today.

**The bound must be the archive's own** (W4). `StateConfig.retained` caps everything at `retention.max-blocks` (512), and without a finalized block it asks for `without-finality` (512). Under
`archive` it is: with no finalized block, `record-blocks`; with one, its distance plus the margin, capped by `record-blocks` and not by `max-blocks`, because the price of
falling short is the whole archive. The depth of a move stays `HeadMovePlan.MaxBlocks`, 65,536, and a `record-blocks` below it is what limits a reorganisation.
- *Minimum*: `record-blocks` is refused at start below 512, the retention of `basic`, or below `pruning.history` if that is more; above 65,536 it is refused too, since no plan reaches further.
- *As built (T357)*: an archive that has more records than it keeps, one that is new to the bound or an import, writes its next blocks **with** their records and prunes 1,024 heights with each; a block is
  written with no record only once what is left to prune fits its own batch, so there is never a height above `prunedTo` with neither record nor history. The import's mark stands from the first of these batches.
- *The way back up* (T357): the move from the fork to the old head, after a branch that failed, is longer than a view reaches. While an attempt holds the records its plan may go up `HeadMovePlan.MaxBlocks`; before, the head stayed at the fork.
- *The batch of `pruningThrough` must be bounded again.* Its bound today is the catch-up step plus the retention, 1,024 + 512 = 1,536 heights. With 65,536 it would be 66,560 heights in
  the batch of one block. T357 cuts it into batches of at most 1,024 heights, spread over the blocks before the first one written with no record.
- **The history is there before a record is ever pruned** (T357): no release prunes the records of an archive without writing its history, and pruning stops at the beginning of the history
  while blocks above it could still be needed to build it downwards (15.11). In PR 1 an archive keeps every record.

**At 1 MB a block, 65,536 records are 65 GB**; that is an ETH chain without finality for nine days.
The offline import then writes no records below its final floor, as under `basic` (B-1145).

**An archive must not be cleared on its own.** A refused reorganisation today ends in an escalation that clears the state for a new sync (Part 2,
D). For an archive that is years of history. So in archive mode the escalation stops before the clear: it logs at ERROR, keeps the head, answers
SYNCING, and asks the operator for `state.archive.allow-clear`. The clear of a genesis state as SNAP starts is not an escalation and is not held up.

Two conditions on it (W5):
- *On proof of work a held archive must not work on the lighter chain.* While it is held, sealing and `getWork` stop, and `eth_syncing` and the health endpoint say so. That it stops
  and waits is the user's decision (15.12); T358 does not ship without these reports.
- *`allow-clear` is one-shot and names what it is for*: its value is the hash of the refused branch's block as the log gives it, not a boolean left on. It permits that clear once; another branch, or a second refusal, asks again.

**As built (T358).** `ArchiveHolds` stands between the escalation's watch and the sync controller. A verdict to clear begins a hold, `state.archive.hold` in AppState, written synced:
`v1:<millis>:<kind>:<number>:<hash>:<total difficulty or ->:<cleared or ->:<reach or ->:<why>`: `cleared` where the state was given up for the branch before, by its lineage; `reach`, the branch's length where that alone refused it, or on proof of stake `h<height>`, the highest head refused, where that is above `<number>`. *It is there only while the archive waits*; it is removed when the head is followed again, and in the first batch of a permitted clear.
- **What a hold is of.** On proof of work, the refused branch, named by its first block above the fork and known again by its lineage; a heavier other branch takes the hold over, a lighter one does not. On proof of stake, the
  chain of the consensus client, named by the head that was refused first: later heads are the same hold.
- **How it ends** (review of PR 3; forge F2, beacon B1). *Proof of stake*: a refused head, of the last 64, is on this node's chain; or a fork choice **set** a head above every one of them (the highest height is stored, so a restart does not lower it; the head the node has, named again, counts), since the consensus client may have left the
  refused head as an orphan. A VALID for the head or an ancestor of it ends nothing, nor does the end of a recovery. *Proof of work*: the head is heavier than the refused branch, whose weight is in the hold, so that a restarted node does not seal before
  the branch is offered again; at equal weight only if the branch is on this node's chain, because the import's tie rule may still take it. *Both*: a permitted clear. **A weight or a chain that cannot be read ends nothing**, and the count of refusals goes on
  while the hold stands. A hold whose record cannot be read is replaced by the next verdict, or removed by a start with `recovery.forget-given-up-branches`.
- **How deep it follows on proof of work** (forge F1). The records reach 65,536 blocks, but a branch is weighed and executed whole, in memory. Up to `sync.max-ready-blocks-queue-size` (512) it is fetched as it is met. A longer one (T362 step 1) is fetched only
  once its headers, at most 8,192, are valid and strictly outweigh the head by exact weights, and up to `sync.max-deep-branch-bytes` (128 MiB of RLP), this node's own blocks above the fork counted with it. Otherwise it is refused as `BeyondTheFetch`, whose text names the limit;
  a branch that takes more headers than that is weighed, on an archive, up to 73,728 of them, and refused only once it is the heavier: a hold ends by weight, so one at a branch not known to be heavier could not stand. Past 8,192 it goes on only while the branch will outweigh the head within them at its difficulty; short of that nothing is decided, which is said at ERROR and counted (`regularsync.deepbranch.undecided.total`).
  the hold's format is unchanged, and it offers both settings before any clear. Tested through the importer and the fetcher. To follow a larger one in pieces is T362a.
- **Used up**: on proof of work the hash is in `state.escalation.given-up`, on proof of stake it is the one in `state.escalation.last`; both are written in the clear's first batch, which removes the hold. The permit goes before the cool-down.
- **The store asks again** (`clearForResync`): an escalation's clear of an archive with no permit is refused with nothing written, whoever asks. The clear of a genesis state, a branch retry and the resumption of a clear that was begun are not escalations.
- **What is stopped**: the sync controller answers its status with `Stopped(reason)`, on which the miner, `getWork`, the pending block and stratum wait, and drops sealed blocks. `eth_submitWork` answers false and stratum's jobs are withdrawn. `eth_syncing` on the engine port answers a sync object, not an error (beacon B2). The import goes on, or the hold could not end by itself.

*A deeper reversal is possible in principle*: scan `y` and `z`, and for each position take the first row above the fork. That is an offline tool for later;
the format allows it.

### 15.7 Flat state and code. Recommendation: the trie history only

- **There is no flat state to version.** `a` and `d` are written by SNAP, frozen at the hand-off and never read by execution. A flat history would first need
  flat rows written by every block.
- **It could not serve `eth_getProof`**, nor a re-execution that must arrive at a state root.
- **It can be made from this history later, in place**: every change of an account or a slot is a change of a leaf, which is here. The reverse needs
  re-hashing. So the choice that cannot be undone is the safe one.

Code is stored by its hash in `c` and nothing deletes it, so a historical account's `codeHash` finds it.

| Read at depth | Seeks |
| --- | --- |
| Account (balance, nonce, code hash) | one per level of the account trie: 5 to 6 at 1.0M blocks, about 8 to 9 on ETH mainnet today |
| Storage slot | the account's, plus one per level of its storage trie (1 to 8) |

Each seek that finds nothing is followed by one point read of the live row. Expected, not measured: well under 1 ms an account with warm caches,
1 to 3 ms cold on NVMe, about 100 ms cold on a hard disk. **The cost depends on the depth of the trie and not on the depth of the block.**

### 15.8 Where the history begins, the format number, configuration

**`state.archive`** (AppState): `v1:<number>:<block hash hex>`, the lowest block whose state the history serves. It is written in the batch of the genesis
commit or the hand-off when the mode is `archive`. On a datadir with an anchor and no such key it is written, synced, at start, before any block: it names
the anchor.

**No key, no rows** (W1). Whenever `state.archive` is absent, `y` and `z` are emptied before it is written, whoever writes it. Otherwise a `drop-history` that was killed after
the key went, and a restart as an archive, would begin a history over the rows of the old one. The deletes come first and the key is written synced after them, so the key makes them durable.
The start does this **after** the layout guard has passed the directory, never while the storages are being built: a refused directory is not written to. A commit in archive mode that
finds no key, or one in `basic` that finds it, throws: a gap is never made silently.

| Datadir | Configured mode | At start |
| --- | --- | --- |
| no `state.archive` | `archive` | Starts. The history begins at the current anchor. WARN `[STATE-HISTORY]`: *"The state history begins at block X. States before it are not held; to have them, import or sync the chain from its genesis with pruning.mode = archive."* |
| has it | `archive` | Starts; one INFO line with the first block served |
| has it | `basic` | **Refused**: *"This data directory is an archive: it holds the state history from block X. With pruning.mode = basic the history would stop and could not be continued. Set pruning.mode = archive; or, to give the history up for good, start once with fukuii.state.archive.drop-history = true."* |
| has it | `basic`, `drop-history = true` | removes the key (synced), then deletes `y` and `z` by range |
| has it, and a tool that did not run these rules clears the state | `basic` | the clear is **refused** with the same message, nothing written: a checkpoint import on an archive that has only its genesis would otherwise take the key away |
| none, and rows in `y` or `z` | either | a `drop-history` was killed: the rows are deleted before anything else |

**What `drop-history` leaves** (forge). An archive deletes no row of a replaced storage trie (15.5), and giving the history up does not find them: that takes a walk of every
storage trie. They stay in `u`, and no state reaches them. Under `basic` their one effect is that they count when a contract is destroyed: its rows are listed up to
`state.changeset.max-entries-per-owner-delete`, so dead rows may take it over the bound, and that block's record is then a tombstone, which no head move crosses (3.6). Only a contract that was destroyed and made again
while the datadir was an archive has any. An operator who wants none syncs again.

**What `basic` pays for the feature**: `state.archive` is read at the start and kept, not read for each block; the start looks whether `y` and `z` are empty (one seek each); and a clear of the state, a genesis and a
hand-off each touch the two families or the key once. A block writes and reads nothing more.

**`state.archive.hold`** (AppState) is there only while an archive waits for its operator (15.6). A build that does not know it does not read it, and is then not held by it.

A gap in the history would never yield a wrong state (15.2), but it would yield holes that look like damage. Hence the refusal.

**`db.format` stays 1**, and `state.layout` stays `path-live-2`. 4.4 asks for a new stamp when bytes change before the tag, because the number cannot tell the
two builds apart. Here no existing row changes its bytes, and both directions are told apart without it:
- *An older development build on a new database* is refused by RocksDB, which will not open a database with families it is not given.
- *This build on an older database* creates `y` and `z` empty. **An archive written without the history is one with no `state.archive`**, the first row of the
  table. Its records go by retention, 1,024 heights a batch.

**The two families must be in the 1.0.0 build in both modes**, empty under `basic`. Added later, they would raise the format.

**Fixture.** `database-format-1/` is not rewritten: it is a `basic` chain and shows that `basic` writes nothing new. A second fixture,
`database-format-1-archive/`, holds the same kind of chain in archive mode, with `y`, `z` and `state.archive`, a reversed block and a replaced storage trie.

```
fukuii.state {
  archive {
    record-blocks = 65536      # undo records kept under archive, 512 to 65536 (15.6)
    allow-clear   = ""         # the refused branch an escalation may clear an archive for, once (15.6)
    drop-history  = false      # give the history up when going back to basic
  }
}
```
`state.archive.view-reach` (1024) stays, and bounds only the view a fork is executed on (15.6); no reader is bounded by it. `state.changeset.max-entries-per-owner-delete` does
nothing under `archive`.

### 15.9 Serving

| Caller | Archive | Basic |
| --- | --- | --- |
| `eth_getBalance`, `getTransactionCount`, `getCode`, `getStorageAt`, `getProof` | history view of the block | unchanged: the reverse index, to the retention floor |
| `eth_call`, `estimateGas`, `createAccessList`, `simulateV1` | a throwaway layer over it | unchanged |
| `debug_trace*`, `trace_*` | the same, on the **parent** of the traced block | unchanged |
| SNAP serving (128 blocks) | the reverse index where the records lead; otherwise the history view | unchanged |
| Checkpoint export | history view | unchanged |
| Execution on a fork behind the anchor (`stageOf`) | **unchanged: records and reverse index** | unchanged |

They all pass through `BlockchainReader.stateAt`, `scratchStateAt` and `stateForRoot`, so the RPC methods do not change.

**Consensus never reads the history in 1.0.0.** A defect in it can fail an RPC call and cannot change what a block is judged to be.

- **Read permits.** `max-reads-behind-head` bounds the memory of reverse indexes, and a history view holds none. What it holds is a thread that waits for the disk. So
  requests are counted and not blocks: `state.archive.max-history-reads` scopes at once (64), and one more is refused with -32005. Those near the head are counted
  apart, as in `basic`. `ReadScope` stays required, and `StateRead.ReadingPermits` goes on bounding executions. Balance, slot and proof reads of any block but the head run
  on the blocking pool, and one request asks for at most 1,024 slots.
- **Peers.** A SNAP request is served on the thread of the network actor and reads thousands of nodes. The reverse index answers from memory plus the live row; the history adds a
  seek for every node, which no filter can spare. So a peer is served by the records, as before the history, and by the history only where they do not lead. By reading the code, not measured.
- **The ancestor window** stays, for forward layers and fork executions only, with the reach it has (1,024 under `archive`, 512 under `basic`). It is copied at every commit, in both modes. It becomes a structure
  that adds at one end, drops at the other and finds a block by its height, so a commit costs the same whatever the reach.
- **Below the beginning** an RPC is answered as a state that is not held (`JsonRpcError.StateNotHeld`), and **the message names the first block served**, from `state.archive`. The refusal is exact: the block the history begins at is answered, the one below it is not. A trace runs on the parent's state, so the first block that can be traced is the one after it; the message says that too.

### 15.10 Cost

**Disk, ETH 0 to 1.0M.** The history holds the priors the records hold: about 6.6 kB raw a block (5.4 kB at LZ4's 82%).

| | GB |
| --- | --- |
| Everything but `v` (measured) | 1.15 |
| History, at the 1.6 kB a block measured on the last 100,000 blocks (below) | about 1.6 |
| Records, 65,536 blocks | 0.36 |
| **Total** (today 6.6), after PR 3 | **about 3** |

**The table omits the keys.** The records hold a position once for a block, and so do history rows, but each of those is a RocksDB entry with a key of 43 bytes at most in `y` and 74 in `z`
(11 and 43 at the root), before prefix compression. At some 26 rows of 250 bytes a block that is up to a quarter more raw. **There is no figure for ETC.** ETC 2.2M to 2.7M is to be measured when a chain file of it is at hand; PR 1 does not wait for it.

**Measured on real rows** (T351's first part, 2026-12-24, no node): the priors of ETH blocks 900,000 to 999,999, from the undo records of the archive above, written as history rows a block a batch
with the options below, then compacted. 3.30M rows, 33 a block, 1,027 MB of values.

Each form was run once, and the kept one twice (the second round was stopped after it); the compacted size was the same in both.

| Key | Key bytes | Compacted | Flushed and compacted, written |
| --- | --- | --- | --- |
| **15.1, 16 KiB blocks (kept)** | 63 MB | **164 MB** (`y` 123, `z` 40) | 503 to 595 MB |
| 15.1, 32 KiB blocks | 63 MB | 149 MB | 543 MB |
| padded, filter on the position | 165 MB | 166 MB | 627 MB |
| padded, no filter | 165 MB | 165 MB | 640 MB |

So **neighbouring versions compress**: to 15% of the raw bytes, where in `v` 82% is left. The reserved value bytes are not needed for a delta. **The seek times decide nothing**: the kept key took 0.4 ms at 16 KiB and
0.03 ms at 32 KiB, a difference the block size cannot explain, and the padded one 0.9 ms with and without the filter. They were also taken after a full compaction, where a filter has no files to skip. T351's import
measures reads. The write times varied tenfold between runs on this host's disk and say nothing. What is **not measured** yet: the whole import with the point reads of 15.3 rule 2, the attack range, ETC and Mordor.

The hope had a reason: successive versions of a branch differ in one or two of sixteen hashes, and here they are neighbours in one compressed block, where
in `v` they lie a record apart.

**The attack range** (ETH about 2.3M to 2.7M). `basic` from 0 to 2.7M wrote 17.6 GB of `t` to the memtables, which compaction made 50.2 GB of files, for a
6.8 GB database. That 17.6 GB is *after* the write-back buffer merged rewrites, so it understates the versions a history keeps. A rough comparison of runs at 2.42M
suggests up to 1 MB of priors a block. Over 400,000 blocks that is **up to a few hundred GB before compression**: an order of magnitude, from runs that were not
made to measure it. PR 1 measures 5,000 blocks there.

**ETH mainnet today: unmeasured, and no promise of 1.0.0** (15.12). With the unmeasured figure of 4.6 (10,000 nodes of 250 bytes a block): 2.5 MB of priors a block, 18 GB a day, 6 to 7 TB a year, all raw.
Nothing in the layout rules such an archive out.

**Import time.** Records cost the archive import 850 s in 1.0M blocks. The history writes as many bytes, in some tens of small rows a block instead of one, and
unlike `v` they arrive out of order and are compacted: 3 to 6 times rewritten at this size, more at terabytes, against once. Rule 2 adds a point read per created node.
Expected: **no faster than today's archive import, up to about 1.4 times its time** (2,100 to 3,000 s). `basic` pays nothing.

**RocksDB settings** (none is part of the format; any release may change them):
- Leveled compaction, LZ4 above and **ZSTD at the bottommost level**. The rows are kept for ever, so the ratio is worth it.
- Block size 16 KiB, with 32 KiB 9% smaller in the measurement above; decided with T351's import.
- **No whole-key filter**: every read is a seek, which it does not help.
- **A prefix filter on the position** needs a key of fixed width. With the key of 15.1 a position varies in length, and the Java API (from memory, to be checked in PR 1) offers
  fixed and capped prefixes only: a capped one would take in bytes of the height for a short position and **miss rows**. What is correct with that key is a fixed prefix of 32
  bytes, the owner, on `z`. With the padded key a fixed prefix of 34 bytes on `y` and 66 on `z` is the whole position, and a seek skips every file that has no version of it.
  That was to help most for deep positions that changed rarely; the measurement above, after a full compaction, could not show it. With any prefix filter, an iterator that leaves its prefix must ask for total order.
- The read is a new `DataSource` operation, the first row in a bounded range. It fills the block cache, sets an upper bound and closes its iterator in `finally`.
  `scanRangeLimit(.., 1)` is its default, which fills no cache. `WriteBackDataSource` merges its overlay. Two things that merge must keep: **a removal in the overlay hides the row below it**, so the seek goes on
  to the next one (a reversal deletes history rows), and **an empty value is a row**, not an absence (it says "there was no node").

### 15.11 What a later in-place builder would need

None is needed for 1.0.0: every node syncs again. The format leaves room for one:
- **Downwards from records**: with undo records from block `X` up to where the history begins, write their rows for each block and lower `state.archive`
  in the same batch. Existing rows are not touched. Records from a `basic` node have logical priors and may be tombstones, which stop it.
- **Downwards by execution**: replay an earlier range in a scratch database, copy its `y` and `z` rows, then lower the key. This gives a SNAP-synced archive its past.
- **Bounded history**: delete rows at or below a height and raise the key.

The key is lowered only after the rows are there, so a builder killed half way leaves rows nobody reads.

### 15.12 Where this departs from the brief, and open questions

**The work** is three PRs, format first: tasks.md, "B-1149", T344 to T361.

**Departures**: a row holds the version before its block, not the newest at or below `H` (15.1). Nothing is deleted for a replaced trie, so nothing is chunked (15.5); the
range tombstone the brief describes is not in the code. Records are kept for 65,536 blocks and not at the normal retention (15.6). There is no filter
on the position: it needs a padded key, which is no smaller on disk and larger in the log (15.1, 15.10). There are two families and not one, as there are two live ones. An archive's escalation waits for the operator (15.6). The saving on disk is measured on real rows, not yet on a whole import (15.10).

**Decided by the user, 2026-12-24** (relayed by the coordinator, in the user's words). None changes the format.
1. *Scope of archive mode in 1.0.0*: "etc, mordor, testnets with assumption the model scales to eth mainnet". The gates and the cost measurements are of ETC, Mordor and testnets. An archive of ETH
   mainnet is not promised in 1.0.0, and nothing in the layout may rule it out: its figures in 15.10 stay, marked unmeasured.
2. *An archive that cannot follow its chain*: "yes stop and wait". Where another node would clear its state and sync again, an archive stops and waits for its operator, on the conditions of 15.6: sealing and `getWork`
   stop, `eth_syncing` and the health endpoint report it, and `allow-clear` is one-shot and bound to the refused branch.
3. *An archive synced by SNAP*: "yes history begins where the node starts". It serves the history from its start block. Below that block a read is refused exactly, and the message says where the history begins (15.9).

**Settled by the reviews of 2026-12-24** (`beacon`, `forge`)
- The key (15.1) and the read rule with the root row as the canonical check (15.2) hold.
- Physical priors close the hole under a recreated trie, given the filter of 15.3 rule 3 (B1) and the rule for a trie written before it is destroyed (W3). A tombstone by record size still refuses (3.6).
- A hand-off hole is told as one, and one kind of it is never repaired (15.2, B3).
- 65,536 records is the bound, provided it holds without finality and its pruning is bounded (15.6, W4).
- A held proof-of-work archive must not go on sealing on the lighter chain (15.6, W5).

**Not raised by either, so as designed**: `basic` keeps its logical priors after 1.0.0; a branch that forks below the view reach goes on being committed in place after a move back by the records, and
execution never reads the history.

### 15.13 Tests

- **Key**: golden vectors for both families, written by code that shares none with the codec; for random positions, contiguity and no code a prefix of another, `[]`, `[0,0]` and 64 nibbles included.
- **Oracle**: random chains with a full copy of `t` and `u` kept after every block (the rows, dead ones included, and not only what the root reaches). Every position at every height equals the oracle, including heights where nothing changed.
- **Replaced tries**: destroy; destroy and recreate in one block and in a later one; twice in one block; a trie above today's bounds; then read before, between and after.
  A trie destroyed and made again with CREATE2, in the same block and in a later one, **byte-identical over its dead rows** (B1); one written before it is destroyed (W3); each then reversed, with `u`, `y` and `z` byte-identical to before.
- **Reorganisations**: reverse and re-apply, and switch forks at equal heights: rows of `t u y z`, and in `v` the undo record of each block of the chain, byte-identical to a datadir that went straight there (`v` also keeps the undo and redo records of blocks that were reversed, which the straight one never had). The same block by all three routes: in place, from a layer, from its records.
  A reversal and an application at one height in one batch. A reversal below the beginning, in several chunks and combined with an application (W2). A proof-of-work move back through `commitInPlaceAtTheCap`, with the branch
  failing half way and the return to the old head.
- **Rewards**: a block with uncles, whose reward changes are in the diff like any other.
- **Crash**: a kill at each batch of a chunked move, at each step of `drop-history` and of the start rule, and in an import between flushes. **Concurrency**: a commit and a reversal placed between steps 1 and 3.
- **Faults**: a deleted and a damaged history row give an unplaced fault, and the live row is untouched.
- **Real RocksDB**, not only `EphemDataSource`: the bounded seek at family ends, through the write-back overlay, over removals the buffer holds, with empty values, and with the owner prefix filter on.
- **Proofs** (PR 2): an exclusion proof at depth, and one through a node that went from stored to embedded in its parent and back.
- **A hole of the hand-off** in a trie replaced before anything read it (B3): the historical read fails closed as a hole, and nothing is repaired or deleted.
- **Proof of stake, live** (B2). The two gates below import offline, which is `commitInPlace` only, while a block of a consensus client goes layer, promotion, `writeChunk`. So a further gate follows a post-Cancun chain
  with a consensus client, with reorganisations, withdrawals, the system contracts of 4788 and 2935 and self-destructs under EIP-6780, and reads every block back by the oracle's rule.
- **Mode**: each row of the table in 15.8. `basic` writes no byte it did not write before: the fixture `database-format-1/` passes unchanged.
- **Deep-read gate** (live, ETH 0 to 1.0M, archive): `eth_getBalance` of block 1's miner `0x05a56e2d52c817161883f50c441c3228cfe54d9f` at block 1 is `0x4563918244f40000` (5 ETH), at block 0 is 0.
  Depths 100, 1,000, 10,000, 100,000, 250,000, 500,000 and head-1 answer on the first try after a start, within 1 s, with the default heap. `eth_getProof` at the same heights verifies against the
  header's root. 200 random blocks traced by re-execution give their stored receipts.
