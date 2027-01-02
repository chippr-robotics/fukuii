# Feature Specification: Storage Architecture for Gigablock-Scale Execution (Engine Consolidation under the Capability Gateways)

**Feature Branch**: `018-storage-engine-consolidation` (spec written on `claude/fukuii-database-consolidation-h3bqt9`)

**Created**: 2026-10-17

**Status**: Active (2026-11-30). Track C slices C1 to C6 are merged behind the `fukuii.state.path-live` guard, and C7, the live exit gate, is in progress: the T248 Mordor rehearsal, EG-6's Mordor half and EG-4's 24 h Sepolia follow passed, EG-12's ETC mainnet sync is accepted as a pass (the user, 2026-12-22), EG-5 and the EG-16 rerun are pending, and the Platåberget gate is dropped (2026-11-25); C0's pinned-jar comparisons and the destructive slices C8a and C8b remain; **C9, history expiry (C9a, with a `pivot` cutoff for small devices) and the tiered freezer (C9b), one design for every chain, ETC included, was added as P1 on 2026-11-27 (B-552); C9a is built in five PRs: PR1 to PR3 merged on 2026-11-30 (#2185, #2182, #2192), PR4 and PR5 on 2026-12-01 (#2195, #2196, #2198), so C9a's code is complete and its live runs remain**; Tracks E, F, H and R are planned only. Per-slice state and PRs: [tasks.md](./tasks.md).

**In flight**: `dev-node` (B-393): the C7 live gates (EG-5, the EG-9 Sepolia and EG-16 reruns); `cloud-dc960fdc` (B-552): C9a's live runs (T313, T339) and DC-14 record (T314), then C9b; `dev-node` (B-1341): a long pause gives no state up ([design](./b1341-long-pause-impact.md))

**Plan**: [plan.md](./plan.md) (design), [data-model.md](./data-model.md), [tasks.md](./tasks.md) (Track C),
[research.md](./research.md) (the Phase 0 evaluation), [implementation-log.md](./implementation-log.md) (the dated
per-part records). The Design constraints and Gates sections below are binding on all of it.

**Sequence**: spec 016 (SNAP split, `StateIngest`) → spec 017 (`StateAccess`, witnesses) → **this spec** → spec 019
(zkVM guest). The **copy-removal track** (Track C: items 8, 6 and 10, both chains) runs first, after 0.11.0 and on
RocksDB, ahead of Track E and of spec 017, which waits for execution-specs to release `ExecutionWitness`. Track E
and items 7, 9 and 11 start after spec 017 completes; the `dbLock` close-fence (FR-031, T-010) is the exception and
ships on RocksDB once GT-0 has reported. Phase 0 (measurement, the engine bake-off, the
cold-tier assessment; all off the node host) needs only spec 016, because it merges nothing.

**Depends on**: spec 016's `StateIngest` (landed, T055; healing-store members at C-H1) and spec 017's `StateAccess`
(G-1), `RecordingMptStorage` (G-2) and the differential witness test (FR-006). This spec changes the storage
**beneath** those two gateways and must not change their signatures. The dependency on 017 is for items 7 and 9 only:
the copy-removal track works beneath today's `StateStorage`, and DC-1 applies to `StateAccess` once 017 delivers it.

**Input**: User request, 2026-10-17: evaluate fukuii's database use and specify its move off RocksDB before the zkVM
guest work, as its own spec between 017 and the guest. Clarified the same day: "libmdbx isn't a hard requirement. We
should consider other database patterns as well that would make good use of Scala 3 architecture, like ScyllaDB and
ClickHouse. The goal is to make the system more efficient as we will need to deal with much larger blocks and execution
if ETH moves to gigablocks. ETC should be brought along as well. There are few ETC operators and this will be a
substantial optimization."

## Clarifications

### Session 2026-11-06

Asked after the T063 Sepolia gate (spec 022, PR #1726). SNAP reached hand-off 1 h 25 min after storage was done. Then
the `PathToHashExporter` copy ran out of heap (fixed by #1724). On a second run it was read-bound, slowing from 35.7k to
9.2k nodes/s, and was stopped at about 40–50% after 10.8 h. The user decided to remove the copy rather than speed it up
(research §17).

**Standing rule (user, 2026-11-06), applied to every answer below:** "avoid separation between etc and eth. we build for
eth and etc is along for the ride. the end state is a configurable, highly efficient evm el. avoid doing multiple stages
as the fastest path to a stable client is to build correctly. the fukuii client is not in production and no external
parties rely on previous versions, only this computer and dev-node." For this spec that means:
- one layout for both chains, delivered in one track, with no ETH-first / ETC-later gates;
- no compatibility machinery for old datadirs;
- no release-level transition windows (DC-9, DC-11).

Consensus rules still differ per chain by configuration; the rule is about the shared infrastructure. The answers
below are final under it; the answers they replaced are in the [Decision log](#decision-log).

- Q: Where does removing the Path copy go in the order? → A: First, after 0.11.0 and on RocksDB, ahead of Track E and of
  spec 017's implementation. Items 8, 6 and 10 form the **copy-removal track**; nothing in it needs Track E (research
  §17). **Item 10 is one gate for both chains:** `PathToHashExporter` and the Hash scheme are retired together, and ETC
  moves onto the unified layout in the same track, with `forge`.
- Q: Once the copy is gone, how is post-pivot state kept: a frozen SNAP base read through from the hash store (Option
  X), or path nodes written in place with per-block changesets (Option Y)? → A: **Option Y.** Item 6 (changesets, an
  in-memory overlay of recent blocks for sibling and non-head roots, reference counts retired on Path) lands **before**
  the copy is retired.
- Q: Does the copy removal wait for spec 017? → A: No. Spec 017 waits for execution-specs to release `ExecutionWitness`
  (today it exists only on the `projects/zkevm` branch). The dependency on 017 applies to items 7 and 9 only.
- Q: How is amendment request #2 (the two-part changeset from spec 025) handled now that changesets are on the critical
  path? → A: The two-part shape is accepted, but only the **local part** ships now. It is keyed by block hash and carries
  prior and new values, a version byte and a record kind (FR-010). The exportable part is added when 025 Phase A freezes
  its record, and the copy removal does not wait for 025.
- Q: What does a new build do with a datadir from before the copy-removal track? → A: On either chain, a datadir without
  the new layout marker is **refused at start** with a message naming the resync procedure. There is no migration, no
  adoption and no automatic wipe, and no legacy reader is kept (FR-016): no external party relies on old datadirs, and
  adoption is compatibility machinery.
- Q: The full design of Option Y came to about 12,000 lines (code and tests) against about 6,000 for Option X. Keep Y?
  → A: **Yes, Option Y is kept.**
- Q: Under Option Y, does the disk hold the canonical head, or lag it behind an in-memory layer? → A:
  **Write-through.** State, changeset, anchor and head pointer commit in one batch, as block import does today. No
  shutdown journal; after a crash only payloads that were executed but never made canonical are re-executed.
- Q: Checkpoint archives are hash-keyed. What happens to a checkpoint import? → A: A **new importer that assigns
  positions** is built (FR-032), not a refusal. With ETC on the unified layout, it is ETC's resync path.
- Q: T064 (repair of a kept datadir) was deferred until this spec. Where does it run? → A: Its intent is re-expressed
  on a fresh datadir on the new layout and becomes part of the copy-removal track's exit gate: holes found and filled, a
  hand-off with no copy, and the audit's first pass.
- Q: fukuii has never completed an ETC mainnet sync. Does that sync gate the copy-removal track? → A: **Yes.** A fresh
  ETC mainnet sync on the unified layout, followed by head-following, is part of the track's exit gate (plan EG-12).
- Q: Which pruning modes does the new layout support? → A: **`basic` and `archive`**, on both chains. `inmemory` is
  **retired** (FR-033, OQ-5) and rejected at start with a clear message; there is no deprecation window. Closing
  `inmemory`'s durability gap needs a persisted changeset tail (the S0 review), which removes the mode's write saving
  over `basic`.

## Problem

The evaluation ([research.md](./research.md)) found the pain already recorded in the repo, and it found that the
problem has two layers that today's code couples only loosely:

**Engine (RocksDB).** One instance, 20 column families, LSM with LZ4/ZSTD and background compaction. Every write batch
runs under a process-wide write lock and every read under the matching read lock (`RocksDbDataSource.dbLock`), so a
memtable flush or compaction stall inside RocksDB is held under that lock and **freezes block import, SNAP serving, the
Engine API and RPC together** (spec 015 R2; one flush measured at 30 s on the Sepolia SSD). A range delete of about 140M
keys ground for 30 minutes and pushed the container to its memory cgroup edge. The 16 GiB target host has seen I/O
stalls and OOM kills on both Sepolia and Platåberget (spec 013 §1, spec 015).
*Note (2026-12-11):* dbLock is per database since 2026-12-11 (B-776, spec 031 S7a); `createDB` alone is serialised by a
static openLock. Within one database a write still blocks its reads.

**Data model (how fukuii lays state out).** Execution reads every account and slot by walking the hexary trie, one point
read per level (research F3); the flat account and slot stores exist but are written by SNAP only and **never read by
execution**, and on ETH they are frozen at the pivot once SNAP completes (F2, F3). Basic pruning stores every trie node
with a reference count and rewrites the whole node on any count change, plus a per-node snapshot and a per-block death
row rewritten on every update call (F2). On the Path scheme a state node is written three times during SNAP:
path-keyed, flat, and copied into the hash-keyed store by `PathToHashExporter`. None of this is RocksDB's doing; an
engine swap alone leaves it in place. The state root is computed by re-walking and re-hashing the modified trie paths
after execution, serially, which at today's block sizes is already a large share of import time and at gigablock sizes
is the bottleneck every high-throughput client has had to remove (research §14).

**At gigablock scale.** If ETH raises the gas limit by an order of magnitude or more, a block carries on the order of
10⁵–10⁶ state reads and 10⁴–10⁵ state writes. Every one of today's costs multiplies: trie walks per read, node rewrites
per write, a serial state root, and a lock that lets any of them stall the whole node. No embedded engine choice fixes
that on its own; the data model and the concurrency model do, and the engine must not get in their way (DC-13).

**Under read load.** Enterprise users (risk engines, compliance, auditors) ask for `debug_trace*` over blocks and
ranges, `eth_getLogs` over long ranges and `eth_call` at volume, concurrently with import. Today the process-wide
`dbLock` means an import or a flush stall blocks every one of those reads (F1); trace re-execution allocates a `BigInt`
per EVM arithmetic op (`UInt256` over `BigInt`, 485 `BigInt` references in `vm/`); trace and log results are serialised
through json4s (reflection-based) in 40 of 60 `jsonrpc/` files; and nothing bounds trace concurrency separately from
import. An external assessment claimed the opposite on each point; research §16 checks it against the tree. The
storage work removes the lock; the read-serving track (Track R) removes the rest.

**For the zkVM work.** Spec 019 compiles spec 017's `StatelessExecutor` for a bare-metal target. That closure must stay
free of any storage engine (017 DC-15). Today it is: the host/guest boundary is the witness. This spec must keep it so
while changing everything beneath the host's two state gateways.

### What the capability gateways make possible

Spec 016 made SNAP's storage a type, `StateIngest`. Spec 017 makes execution's storage a type, `StateAccess`, and
installs the witness recorder beneath it. After 017 every state read and write in the node goes through one of those two
traits, each with its own durability policy (016 FR-045). That is the precondition for changing the storage without
touching sync or execution code: **the change happens below the gateways, the gateways do not move.** Doing it earlier
would mean chasing storage handles through 14,000 lines of SNAP code that spec 016 is still splitting; doing it inside
016 or 017 would bundle a data-plane rewrite into refactors whose whole value is "zero behaviour change".

### Which engines belong where

The user named ScyllaDB and ClickHouse as patterns to consider. The evaluation (research §13) places them:

- **Neither can be the hot state store.** Both are separate processes reached over a socket, and both are merge-based
  (ScyllaDB: memtables, SSTables and compaction; ClickHouse: MergeTree parts and background merges). A loopback round
  trip is two to three orders of magnitude slower than an in-process page read, and at 10⁵–10⁶ reads per gigablock
  that is the whole block time many times over. Every production EL keeps state in an embedded, in-process store for
  this reason (RocksDB, Pebble, MDBX). The hot tier stays embedded; **which** embedded engine is the bake-off's question.
- **ClickHouse is a strong candidate for a cold tier**: receipts and logs (`eth_getLogs` over long ranges is a columnar
  scan, not a point read), execution witnesses (017's slow-tier witness store), changesets older than the pruning window,
  traces, and history after expiry (#1483). It is optional, operator-run, and a node must be complete without it.
- **ScyllaDB has no fit**: it is a distributed wide-column key-value store, and the EL is a single node with no
  analytical queries that need it. It is recorded as assessed and declined.

## Strategic motivation

- **Deterministic import latency on the host.** The L1-zkEVM pipeline (017 §Strategic motivation) makes the stateful EL
  the producer of witnesses for provers; a host that pauses for tens of seconds under compaction misses proving
  deadlines. An engine with no background work has no stall source outside its own commit; a data model with no
  per-write node rewrites has fewer commits to stall on.
- **Gigablocks are a data-model problem first.** The clients that have published gigagas-per-second results removed the
  serial state root (a sparse trie updated during execution and cached across blocks), moved execution reads to flat
  state, and made the engine a snapshot-reading, batch-committing store beneath both. Block-level access lists
  (EIP-7928, live on Amsterdam) make the write set known before execution, which is what parallel state-root and
  parallel execution key on. This spec builds the storage side of that; parallel execution itself stays out of scope
  (NG-5) but is not precluded (DC-13).
- **One layout for both chains, and ETC comes along.** ETC runs the Hash scheme, ETH the Path scheme, and the two share
  a hash-keyed node store only because execution needs one. ETC operators are few and the gain for them is the same
  optimisation; the user has decided they resync onto the unified layout (DC-9).
- **Scala 3 at the storage boundary.** The engine sits behind a trait; the Scala 3 features the repo already uses
  (opaque types, `given` codecs, `inline`, enums) can make that boundary zero-copy, allocation-free on the hot path and
  type-safe about the single-writer invariant (DC-12), whichever engine wins.
- **The guest stays clean.** The host owns the data tiers; the guest owns re-execution over a witness.

## Goals

- G-1 A hot-tier engine chosen by a measured bake-off (GT-1) against DC-13, implemented as a `DataSource` behind the
  existing contract, selectable by `db.data-source`, with the shared contract test suite green on all implementations.
- G-2 No stall coupling: a write in progress never blocks a read, and no engine background work exists to stall on (or,
  if the chosen engine has background work, it is shown by measurement never to block a read or a commit beyond the
  SC-004 bound).
- G-3 Per-capability durability on the new engine: `StateAccess` always durable, `StateIngest` relaxable, with the
  016/017 DC-1 barrier before SNAP completion.
- G-4 A flat execution read path: accounts by hashed address, slots by hashed account and slot, read directly by the
  world state proxy under `StateAccess`.
- G-5 One trie as a commitment structure, path-keyed, updated from each block's write set, with per-block changesets
  replacing reference counts for rollback and pruning, and with a state-root computation that runs in parallel with
  execution and is cached across blocks.
- G-6 Witness capture that survives the flat read path: a key-set recorder plus proof generation from the trie,
  byte-identical to spec 017's node-level recorder on the differential set.
- G-7 One layout for ETC and ETH, with `storage-scheme` retired; ETC on the unified layout in the first release.
- G-8 A cold-tier seam (`ColdStore`) for receipts/logs, witnesses, old changesets and expired history, with ClickHouse
  as the first assessed adapter; the node is complete without any cold store.
- G-9 RocksDB removed from the build one minor release after the new engine becomes the default, with operator
  migration guidance for both chains. *(verify against DC-11, which since 2026-11-06 removes RocksDB in the track that
  switches the engine, with no release-level window.)*
- G-10 A read-serving path that never blocks import and never is blocked by it: bounded, dedicated executors for
  `debug_trace*` and heavy reads, compile-time-derived streaming codecs for trace and log output; the fixed-width
  `UInt256` that removes per-op allocation from trace re-execution is spec 021.
- G-11 Measured, not asserted: the GT-1 harness has an RPC read-load arm that compares fukuii with Geth, Besu, Erigon
  and Reth on the same hardware, and no external throughput claim is made before it has run.

## Non-goals

- **NG-1 Changing any consensus output.** State roots, receipts, gas, hashes and the witness wire format are
  byte-for-byte unchanged on both chains. This spec changes where bytes live and how they are reached, never what they
  are.
- **NG-2 Changing the `StateIngest` or `StateAccess` signatures.** New members are allowed only with a member cap
  justification (016 FR-043 style). No SNAP or ledger code moves for this spec.
- **NG-3 The zkVM guest.** Spec 019. This spec only guarantees the stateless closure gains no engine dependency.
- **NG-4 An in-place converter from the RocksDB layout to the new layout for state.** Operators resync (ETC: checkpoint
  archive, hours; ETH: spec 013 snapshot or SNAP). A chain-data converter is OQ-4.
- **NG-5 Within-block parallel execution (Block-STM).** The storage side must not preclude it (DC-13) and the
  BAL-driven prefetcher continues to work; the scheduler itself is a later spec.
- **NG-6 Archive history on ETH mainnet, and history the node did not follow** (amended 2026-12-24, B-1149). The first
  text left fast historical reads out: archive kept every changeset, and a deep read rebuilt the state from them. That
  is withdrawn. Archive now writes a history of its state by position and height, and serves every block from where that
  history begins (FR-033, data-model 15). What is left out of 1.0.0: an ETH mainnet archive as a supported
  configuration (its size is not measured; the layout must not rule it out), and history from before the node's own
  start, which no backfill brings.
- **NG-7 Binary state tree (EIP-7864).** The trie stays the hexary Keccak MPT; the layout keeps the commitment
  structure swappable, as 017 DC-12 requires.
- **NG-8 Tuning RocksDB further.** Spec 015 did that. Phase 0 measures today's engine only to set the baseline, and
  RocksDB stays in the bake-off only as the control arm.
- **NG-9 A distributed or replicated database.** The EL is one node. ScyllaDB and any multi-node store are declined for
  every tier.
- **NG-10 Requiring a cold store to run a node.** A node with only the hot tier serves consensus, the Engine API and
  the RPC methods it serves today, within the pruning window.

## Scope

Four tracks. Track E and Track F are strictly ordered, except for the **copy-removal track** (items 8, 6 and 10, both
chains; Track C in plan.md and tasks.md), which runs first, on RocksDB. Track H runs beside Track F behind its own seam;
Track R (read serving) runs beside all of them and gates none.

**Track E — the hot-tier engine, behind the contract (G-1, G-2, G-3, G-9).**

1. Contract cleanup: move `IterationError` onto the trait, promote `seekFrom`, `approximateKeyCount` and
   `iterateSyncRange` onto the trait so the three downcasts in `FlatAccountStorage`, `FlatSlotStorage` and
   `BfsQueueStorage` go away, make `compactRange` a documented no-op on engines without compaction, add an engine-neutral
   `StorageMetrics` seam replacing `RocksDbCacheMetrics.register`, and introduce the typed transaction API of DC-12.
2. The bake-off harness (GT-1) and the candidate adapters needed to run it. Candidates (research §12): libmdbx through
   JDK 25 FFM over the vendored amalgamation; LMDB through `lmdbjava`; RocksDB with the DC-4 close-fence (control arm);
   pure-JVM embedded stores (JetBrains Xodus, H2 MVStore) as assessed candidates; and a fukuii-owned mmap'd segment
   store (FFM `MemorySegment` over append-only files) for the **immutable** chain data (headers, bodies, receipts),
   which every candidate pairs with.
3. The chosen engine's `DataSource` and component, with durability mapping (DC-3): `update` relaxable where the
   capability's policy allows, `updateSync` fully synced; `StateAccess` always durable.
4. The shared `DataSourceTestBehavior` suite, golden-bytes of every stored format that is kept, and the two-engine import
   differential (SC-001).
5. Default flip for fresh datadirs, then RocksDB removal (DC-11). *(verify: this item said "one minor release later",
   which DC-11 no longer allows.)*

**Track F — the flat data model (G-4, G-5, G-6, G-7).**

6. Changesets: per block, the previous value of every flat key and trie node the block changed, keyed by block hash
   (siblings collide on number), replacing `ReferenceCountNodeStorage`'s stored counts, snapshots and death rows.
   Rollback applies them in reverse; pruning deletes those older than `pruning.history`; archive keeps all (NG-6).
7. Flat execution reads in `InMemoryWorldStateProxy` under `StateAccess`: `getAccount` and `getStorage` read the flat
   stores; the trie is updated from the block's write set and yields the state root.
8. Path-aware node resolution in `mpt/`: the trie resolves a child by `(path, hash)` and verifies the hash, so one
   path-keyed node store serves both chains. Hashing and encoding are untouched (DC-2; `forge` and `beacon` review).
9. Key-set witness recorder plus proof walk (DC-7), with the 017 differential test as the oracle (SC-007), amending 017
   DC-8.
10. SNAP ingest writes each node once (path-keyed) and each leaf once (flat). `PathToHashExporter` is retired.
    Execution, commit and serving read the path-keyed store (item 8), and history comes from changesets (item 6). The
    Hash scheme is retired, and ETC moves onto the unified layout in the same step (`forge` sign-off; DC-9): one gate
    for both chains.
11. Gigablock readiness of the state root (DC-13): the modified-subtree hashing runs in parallel across independent
    account and storage subtrees, keyed by the block's write set (the BAL where present, the recorded write set
    otherwise), with a sparse in-memory trie cache that persists across blocks; the root is byte-identical to the
    serial walk (SC-001) and the end-of-block serial remainder is bounded (SC-012).

**Track H — the cold tier (G-8).**

12. A `ColdStore` seam in `db/` for append-only, query-oriented data: receipts and logs index, witnesses (017 FR-004's
    slow-tier store), changesets past the pruning window, expired history (#1483). Writes are asynchronous and never on
    the import path; the hot tier is the source of truth for everything within the pruning window.
13. A ClickHouse adapter behind that seam, operator opt-in, with `eth_getLogs` over ranges beyond the hot tier's bloom
    index served from it when configured (`conduit` owns the RPC side). Assessed first (GT-3); built only on a go.
14. Era/era1 export as the file-based cold format for history (ties to spec 013 §5.6 and #1483), independent of any
    database.

**Track R — the read-serving path (G-10, G-11).** Independent of the engine choice; may start after Phase 0.

15. **Bounded read executors.** `debug_trace*`, `eth_getLogs` over ranges, `eth_call`/`eth_simulateV1` and witness
    regeneration (017 DC-16) run on dedicated executors with fixed thread counts, bounded queues and per-request
    timeouts, separate from block import's execution context and from the RPC dispatcher; a full queue rejects with an
    explicit error. Per-method concurrency caps are configuration.
16. **Streaming, compile-time codecs for large results.** Trace and log responses are encoded by circe codecs derived
    at compile time (no reflection) and streamed over fs2 as they are produced, never materialised as one tree; json4s
    is retired from the trace and log paths first and from `jsonrpc/` as a whole by the end of the track.
17. **Fixed-width `UInt256` → spec 021.** Split into its own spec on 2026-10-17 (user decision, OQ-13):
    `specs/021-fixed-width-uint256/`. It is pure consensus code under the consensus-change protocol and is not
    scheduled behind any storage gate. This spec keeps only the dependency: 018 SC-016 re-measures trace re-execution
    after 021 lands, and Track R item 15/16 do not wait for it.
18. **History reads for analytics.** Archive and long-window reads needed by traces over history are served from
    changesets plus the cold tier (Track H, OQ-3), with the documented error beyond what is configured.

**Track C, slice C9: history expiry and tiered history (B-552, #1483; added 2026-11-27, P1).**

19. **History expiry and a second path for frozen history.** An operator-set cutoff below which block bodies,
    receipts and transaction-index rows are not backfilled and are pruned if held; headers are all kept; the
    earliest available block is recorded and advertised; JSON-RPC and devp2p answer for expired ranges as go-ethereum
    does (FR-034 to FR-040), with a `pivot` cutoff for small devices (FR-042) and a transaction-index window (FR-043).
    Then, operator opt-in, a freezer that moves finalized bodies and receipts to a second path (FR-041). One design for
    every chain, ETC and Mordor included (the user, 2026-11-27). It does not wait for GT-3: it is slice C9 of Track C (plan.md "C9: history expiry"), and Track H's
    era export (item 14) builds on it.

Track F cannot start before Track E's SC-001 is green on both chains, except the copy-removal track (items 8, 6 and 10,
both chains), which runs first on RocksDB in that order: item 6 before item 10. Item 9 must be green before item 7 is
enabled by default; Track H never gates Track E or F; Track R items 15 and 16 never gate E or F and item 17 is gated only by its
own consensus review.

## Gates *(mandatory; nothing past a gate proceeds until it reports)*

**GT-0 — Attribution spike (Phase 0, off the node host).** Reproduce a stall on today's engine under a synthetic import
load on a Mordor or Platåberget datadir, with a read probe on another thread. Report, per stall: time readers waited
under `dbLock`, and time the engine itself stalled (RocksDB `STALL_MICROS` and the flush/compaction log). Then repeat
with `dbLock` replaced by a close-fence only. The result decides how much of SC-004 an engine swap buys versus a lock
fix, and whether the lock fix ships as its own PR first (OQ-7). Days, not weeks.

**GT-1 — Hot-tier engine bake-off (Phase 0, off the node host).** One harness (`Benchmark/`), one workload, every
candidate. The workload replays a fixed Platåberget range and a fixed Mordor range through the flat data model of Track
F (accounts and slots by hashed key, path-keyed nodes, changesets) at 1×, 10× and 30× today's block gas (synthetic
gigablocks built by concatenating consecutive blocks' state deltas), with a concurrent read probe and a bounded set of
long readers. Each candidate reports the DC-13 figures and the DC-12 figures. The report ranks candidates and names the
constraints each imposes (binding maturity, platform support, build steps, memory accounting, size on disk). The harness
has an **RPC read-load arm** (FR-028): `debug_traceBlockByNumber` with callTracer and prestateTracer,
`debug_traceTransaction`, `eth_getLogs` over 1k/100k/1M-block ranges and `eth_call` at concurrency 1/8/64, run against
fukuii and against Geth, Besu, Erigon and Reth on the same hardware and the same synced range, with and without a
concurrent import load; it reports p50/p99 latency, throughput, and import-time interference. The user decides the
engine; ADR INF-007 records it. A candidate that cannot be bound from JDK 25 in a day of effort is dropped
with the attempt recorded, not carried.

**GT-2 — Constitution amendment.** The constitution names "RocksDB for storage" among the core libraries and requires
new dependencies to be justified. Before the chosen engine's `DataSource` merges, the constitution is amended through
`/speckit-constitution` with ADR INF-007 recording the engine decision, the binding route and any vendored native
source. Spec 019's CG-1 amends the same section; the two amendments are coordinated so the section is rewritten once.
The spikes run on throwaway branches before the amendment, because they merge nothing.

**GT-3 — Cold-tier go/no-go (before Track H item 13).** The assessment (research §13, plan R-9) reports: the RPC and
operator use cases a cold store serves that the hot tier cannot within the pruning window, the operational cost of a
second process on the 16 GiB host class or a second host, and the alternative of files only (era + witnesses on disk).
The user decides whether a ClickHouse adapter is built in the first release or the seam ships empty.

*(GT-3 formerly named the layout decision for ETC; the user closed it on 2026-10-17 (ETC moves onto the unified layout
in the first release, DC-9), and the id now names the cold-tier gate.)*

## Design constraints *(mandatory)*

**DC-1 — The gateways do not move.** Every state read and write continues to flow through `StateIngest` (016) and
`StateAccess` (017). This spec changes the implementations beneath `DataSource` and the typed stores in `db/storage/`,
and the world state proxy's read path under `StateAccess`. No file under `blockchain/sync/snap/` changes except to
delete the publish step (item 10). *(verify: Track C's C2b and C5a changed files under `snap/` to read by position and
to hand off without the copy; whether this sentence should name item 10's hand-off and the position reads.)* The 016 ratchet (`scripts/snap-split/verify.py`) and the 017 dependency checks stay
green throughout.

**DC-2 — Consensus outputs are byte-identical on both chains.** State roots, receipt roots, gas, block hashes, and the
witness wire format do not change. Any change in `mpt/` is to node **resolution** (addressing a node by path and
verifying its hash) and to the **scheduling** of hashing (parallel subtrees, cached sparse trie), never to hashing, RLP
encoding or the trie algorithms. `forge` signs off ETC, `beacon` ETH, before any `mpt/` or `ledger/` change merges;
ethereum/tests and the Mordor/Sepolia import differential (SC-001) are the oracles.

**DC-3 — Durability is per capability and at least today's.** `StateAccess` writes commit durably (synced commit, or an
equivalently crash-safe commit mode the engine documents as durable). `StateIngest` may run relaxed (016 FR-045), and the
DC-1 barrier of 016/017 (a synced commit before `completeSnapSync`, on both chains) is **implemented** by this spec if
016 T056 has not already done so. The `inmemory` pruning mode is **retired** on both chains (FR-033, OQ-5), which
removes its durability gap (INF-006 §4). Write-through applies: state, changeset, anchor and head pointer commit in one
batch. Cold-tier writes are asynchronous and their loss is never a consensus or sync failure.

**DC-4 — Writes never block reads.** Reads run in snapshot read transactions and take no lock a writer takes. The
process-wide `dbLock` shrinks to a close-fence (an open/closed state plus in-flight count) or disappears. SC-004 tests
it under a saturating write load. If the chosen engine has background work, SC-004 must hold with it running.

**DC-5 — Every read transaction is bounded.** On MVCC engines a long-lived reader pins old pages and grows the database
file until it ends; on LSM engines it pins SST files. Every `iterate()` stream, `scanRange` window, heal-walk chunk and
RPC read is a bounded read transaction (bounded by key window or by count, never by "until the consumer stops"). An
**oldest-reader lag** gauge (blocks or transactions behind head) is exported, and a reader older than a configured
threshold is logged at WARN with its origin. A read transaction may never be held across an actor message boundary or an
`await`; DC-12's types make that a compile error where the type system can see it.

**DC-6 — Bulk ingest is sorted and batched.** Random inserts cost page splits (B+tree) or compaction (LSM).
`StateIngest` writes arrive sorted by key from SNAP ranges and are committed in batches of the size the 016 storage
protocol already prescribes (5K–10K keys); the healing path sorts its batch before commit. No per-key transactions on
any ingest path. Immutable chain data goes to the append-only segment store, never to the state engine.

**DC-7 — Witnesses are produced from the access set, and must equal 017's.** Under the flat read path the world records
the **access set** (hashed account keys, hashed slot keys per account, code hashes, ancestor headers) instead of trie
nodes. At witness finalization the proof nodes are generated by walking the trie for every recorded key (the way reth's
`debug_executionWitness` and geth's stateless package do). The wire format is unchanged (017 DC-11). This **amends 017
DC-8**: a capturing world with flat reads is constructible, and the DC-8 property ("no read may bypass what the witness
needs") is kept by the key-set recorder plus the proof walk rather than by forbidding flat reads. The 017 differential
test and 017 DC-14's BAL self-check are the oracles (SC-007). Until SC-007 is green the flat read path stays off by
default and 017's node recorder stays in place.

**DC-8 — The stateless closure gains nothing.** `StatelessExecutor` and its transitive closure (017 DC-15) gain no
dependency on `db/`, any engine binding, `java.lang.foreign`, the flat stores, the changeset store, the cold-tier seam
or the key-set recorder's host plumbing. The 017 DC-15 dependency check is extended to name them and stays green. The
witness is the only thing that crosses from host to guest.

**DC-9 — One layout for both chains; ETC comes along.** The target is one path-keyed trie plus flat accounts and slots
plus changesets, on both chains. Both chains reach the path-keyed trie plus changesets together, in the copy-removal
track (item 10), ahead of flat reads (item 7) and the engine (Track E). There is no transition window:
`storage-scheme` is **removed** in that track. A datadir on either chain without the new layout marker is refused at
start with a message naming the resync procedure (FR-016); no silent mixing of layouts in one datadir. ETC resyncs
through the position-assigning checkpoint importer (FR-032) or by SNAP; the release notes, the
`fukuii-checkpoint-service` and `fukuii-first-start` skills and the ETC runbooks carry the procedure before the default
flips. `forge` signs off that ETC consensus is unchanged and that mining, ECIP-1017 rewards and the ETC ethereum/tests
job are green on the unified layout.

**DC-10 — Memory is accounted, not assumed.** Whatever the engine, the node exports its memory as gauges (for an mmap
engine: mapped-file size, resident mapped pages, dirty pages; for an LSM engine: the spec 015 gauges) and the plan
publishes one sizing formula (`-Xmx` + direct + metaspace + engine working set ≤ host) that replaces spec 015's. The
16 GiB / 4-core host remains the target for today's blocks (spec 013, 015); the gigablock profile (DC-13) states its own
host class and is measured on it.

**DC-11 — No transition window between engines.** RocksDB is removed in the same track that switches the engine, once
SC-001 and the soaks are green, in one PR that deletes RocksDB, `rocksdbjni`, spec 015's budget config and
`RocksDbCacheMetrics`. Both engines coexist only within that track, as the SC-001 differential oracle during
development; no external operator relies on old datadirs, so no release ships both. `db.data-source = "rocksdb"` is
rejected at start after removal with a message naming the migration runbook.

**DC-12 — Scala 3 at the storage boundary.** The boundary is engine-agnostic and makes the invariants types:
- **Typed transactions.** `ReadTxn` and `WriteTxn` are distinct types; a `DataSource` hands out a `WriteTxn` only
  through a single-writer `Resource` and a `ReadTxn` only through a bounded `Resource` (DC-5), so holding one across a
  boundary the type system can see is a compile error, and the single-writer invariant (research F1) is enforced by
  construction rather than by `dbLock`.
- **Zero-copy reads.** Values are read into `MemorySegment`s (FFM) or `Array[Byte]` slices with no intermediate
  `IndexedSeq[Byte]`; the trait's `Key`/`Value` aliases become opaque types over the engine's native view, and codecs
  are `given` instances derived with `inline` at compile time (no reflection, no runtime schema).
- **Opaque keys.** Namespace and key types for the flat stores (`AccountKey`, `SlotKey`, `NodePath`) are opaque types
  (017 G-5's `Address`/`TrieKey` pattern), so a hashed account key cannot be passed where a slot key is expected.
- **Streams are bounded by type.** `fs2.Stream` results come from a windowed API (`scanRange(from, toExclusive)` or
  `take(n)`), never from an unbounded iterator; the `IterationError` type lives on the trait.
- **Engine selection is an enum**, not a string match, and each engine's config is its own case class.
The bake-off harness (GT-1) is written against this API, so every candidate adapter implements it.

**DC-13 — Gigablock readiness.** The storage side must scale to blocks an order of magnitude or more above today's gas
limit without redesign. Concretely, measured by the GT-1 harness at 1×, 10× and 30× today's block gas:
- **Reads scale with cores.** State reads from concurrent threads (the BAL prefetcher today; a parallel executor later,
  NG-5) see snapshot isolation and no shared lock; read throughput grows with reader threads until the storage device
  saturates.
- **Writes are one commit per block.** The block's write set (flat keys, trie nodes, changeset) commits as one
  transaction (or one ordered group where the engine's transaction size is bounded, with the commit boundary recorded so
  recovery is exact). Commit time grows at most linearly with the write set.
- **The state root is not serial.** Modified-subtree hashing runs in parallel across independent account and storage
  subtrees (item 11), keyed by the write set, with a sparse trie cache that persists across blocks. The end-of-block
  serial remainder is bounded (SC-012); the result is byte-identical to the serial walk.
- **Memory per block is bounded.** Working memory for a block's execution and commit is proportional to its write set
  and access set, never to total state; the harness reports peak heap and engine memory per block size.
- **The witness scales with the access set.** Proof generation (DC-7) walks the trie once per recorded key with shared
  prefixes de-duplicated; witness bytes and generation time are reported per block size.
- **Immutable data is off the state engine.** Headers, bodies and receipts go to append-only segments (Track E item 2),
  so block-data volume at gigablock sizes never competes with state for the engine's pages or compaction.
- **Not precluded.** Nothing in the storage API assumes a single executing thread per block; `StateAccess` snapshots
  can be read by many threads and the write set is merged once at commit.
Targets are set from the 1× measurement at GT-1 and recorded in `research.md` §15; no target is asserted before the
measurement exists.

**DC-14 — Every claim is measured against the baseline.** Phase 0 records, on the same datadir and host class, for
today's engine: p50/p99 `[IMPORT-TIMING]` per block, longest read wait, bytes written per block (engine write bytes ÷
block state bytes), database size, RSS and cgroup `memory.current`, and SNAP `[STORAGE-PERF]` rate. Every Track E, F and
H slice reports the same figures. No slice merges on a claim it did not measure (constitution III and the working
discipline's evidence standard).

**DC-15 — Read serving never blocks import and is never blocked by it.** Every heavy read (`debug_trace*`, range
`eth_getLogs`, `eth_call`/`eth_simulateV1`, witness regeneration) runs on a bounded, dedicated executor (fixed threads,
bounded queue, per-request timeout) that shares no thread pool and no lock with block import; a full queue rejects
with an explicit error rather than queueing indefinitely. Large results are streamed as produced through
compile-time-derived codecs, never materialised as one tree. The GT-1 RPC arm (FR-028) measures interference in both
directions: import p99 under read load, and read p99 under import load; both must stay within the SC-015 bounds. Until
Track R lands, the spec makes no claim about fukuii's read scalability (research §16).

**DC-16 — The node is the source, not the query engine.** fukuii's job under enterprise load is to be a correct,
deterministic, stable-latency source. The topology the specs assume, and the operator docs describe, is: one or more
validating nodes; snapshot-seeded read replicas (spec 013) that follow them; an indexer or cold tier (Track H) that
answers analytical queries. No single node is specified to serve "millions of concurrent requests", and no SC is
written against that. Track R makes one node serve its share well; Track H and spec 013 make the fleet possible.

## User Scenarios & Testing *(mandatory)*

### User Story 1 — An operator imports blocks with no stall (Priority: P1)

An operator runs a synced node on the 16 GiB host under heavy block validation (Sepolia at head, or Mordor with a
backlog). Block import time is stable and no RPC, Engine API or SNAP-serving request waits on a write.

**Why this priority**: this is the runtime limitation the spec exists to remove, and the property the zkVM host needs.

**Independent Test**: SC-004's saturating-write test, and a 24-hour soak on Platåberget and Mordor with the DC-14
figures compared to the Phase 0 baseline.

**Acceptance Scenarios**:

1. **Given** a write transaction in progress, **When** an RPC `eth_getBalance` arrives, **Then** it is answered from a
   snapshot without waiting for the write.
2. **Given** a 24-hour soak, **When** the DC-14 figures are compared to the baseline, **Then** the longest read wait is
   below the SC-004 bound and p99 import time does not exceed the baseline.

### User Story 2 — State roots are identical under either engine (Priority: P1)

A maintainer imports the same block range on two datadirs, one on RocksDB and one on the new engine, on Mordor and on
Platåberget, and compares every post-state root, receipt root and `[IMPORT-TIMING]` line.

**Why this priority**: constitution I. Nothing else in this spec matters if this fails.

**Independent Test**: the two-engine import differential (SC-001), run per Track E slice, plus ethereum/tests.

**Acceptance Scenarios**:

1. **Given** the same block range, **When** imported under both engines, **Then** every state root and receipt root is
   equal and ethereum/tests passes on the new engine.

### User Story 3 — SNAP syncs a fresh node on the new engine (Priority: P1)

An operator starts a fresh Sepolia node on the new engine. SNAP download, healing, finalization and the transition to
`Full` mode complete, resume works across a restart mid-phase, and a crash during finalization never leaves execution
reading undurable state.

**Why this priority**: SNAP is the default sync path and `StateIngest` is the first gateway the engine sits under.

**Independent Test**: a Mordor and a Platåberget SNAP run on the new engine, with the 016 US-1 restart test and the 017
DC-1 crash test.

**Acceptance Scenarios**:

1. **Given** a node mid-healing on the new engine, **When** it restarts, **Then** it resumes at the saved frontier
   (016 US-1 holds).
2. **Given** a crash injected after the publish and before `snapSyncDone`, **When** the node restarts, **Then** it
   either completes finalization from durable state or redoes the publish; execution never reads a missing node.

### User Story 4 — A gigablock imports within budget (Priority: P1)

A maintainer runs the GT-1 harness at 30× today's block gas on the chosen engine with the flat data model and the
parallel state root. Import time, commit time, peak memory and witness size scale as DC-13 requires.

**Why this priority**: it is the user's stated goal. It is testable before mainnet raises any limit because the harness
builds synthetic gigablocks from real state deltas.

**Independent Test**: the harness at 1×, 10× and 30×, with the SC-012 figures.

**Acceptance Scenarios**:

1. **Given** a 30× synthetic block, **When** it is imported, **Then** the state root equals the serial walk's, the
   end-of-block serial remainder is within SC-012, and peak memory is proportional to the write set.
2. **Given** eight reader threads, **When** they read disjoint accounts during a commit, **Then** aggregate read
   throughput is at least the single-thread figure times the number of threads, until the device saturates.

### User Story 5 — Execution reads flat state and the witness is unchanged (Priority: P2)

With the flat read path enabled, a maintainer captures witnesses for the 017 differential set and compares them with
witnesses captured by 017's node-level recorder on the same blocks.

**Why this priority**: it is the point where the data model changes and where the witness pipeline could silently
break. It is P2 only because it depends on Track E and on 017's recorder existing.

**Independent Test**: SC-007, and the BAL self-check over 10,000 Amsterdam blocks (017 SC-007).

**Acceptance Scenarios**:

1. **Given** flat reads on, **When** a block in the differential set is captured, **Then** the witness is byte-identical
   to 017's recorder's witness and re-executes to the header's state root.
2. **Given** flat reads on, **When** the same block is imported, **Then** the `[IMPORT-TIMING]` figure is at or below
   the Track E figure for that block.

### User Story 6 — An ETC operator moves to the unified layout (Priority: P1)

An ETC mainnet operator on the Hash scheme upgrades. The node refuses to open the old datadir with a message naming the
checkpoint resync, the operator resyncs from a checkpoint archive in hours, and mining, RPC and `forge`-reviewed
consensus behave exactly as before, faster.

**Why this priority**: the user decided ETC comes along in the first release (DC-9); it is a one-way door for those
operators and must be rehearsed, not assumed.

**Independent Test**: a Mordor resync from a checkpoint archive onto the unified layout, then a mining run, the ETC
ethereum/tests job, and the DC-14 figures against the Mordor baseline.

### User Story 7 — Logs over a long range come from the cold tier (Priority: P3)

An operator who has enabled the ClickHouse adapter asks `eth_getLogs` over a million-block range. The node answers from
the cold tier; a node without the adapter answers the same query for the range its hot tier covers and returns the
documented error beyond it.

**Why this priority**: useful and the reason the cold tier exists, but it never gates consensus or sync, and it waits on
GT-3.

**Independent Test**: the same query on a node with and without the adapter; identical results within the shared range.

### User Story 8 — An enterprise risk engine traces and audits against fukuii (Priority: P2)

A regulated institution runs fukuii as the deterministic source behind a risk and compliance pipeline: continuous
`debug_traceBlockByNumber` with callTracer and prestateTracer on every new block, periodic `eth_getLogs` over long
ranges, and bursts of `eth_call` risk checks, while the node keeps importing at head. Traces stream, heavy requests
are bounded and rejected explicitly when the budget is full, import latency does not move, and historical traces
beyond the hot window come from the cold tier when configured.

**Why this priority**: it is the workload the external assessment (research §16) described, and the one Track R and
Track H exist to serve. P2 because consensus and sync (P1) come first and because the topology (DC-16), not one node,
carries the full load.

**Independent Test**: the GT-1 RPC arm (FR-028) with concurrent import; SC-015; US-7 for the cold-tier range.

**Acceptance Scenarios**:

1. **Given** 64 concurrent `debug_traceBlockByNumber` requests during import, **When** measured, **Then** import p99
   stays within the SC-015 bound and no request waits on a storage write.
2. **Given** a trace queue at capacity, **When** another request arrives, **Then** it is rejected with the documented
   error within the timeout, never queued indefinitely.
3. **Given** a 1M-block `eth_getLogs` range with the cold tier configured, **When** requested, **Then** the result
   streams and matches an archive reference client for the fixture range.

### User Story 9 — An operator runs a node on a smaller disk (Priority: P1)

An operator sets a history cutoff, or puts frozen history on a second, cheaper disk, so the node fits the device it
has. The node never backfills what it will not keep, prunes what it already held below the cutoff without a restart,
and tells RPC clients and peers exactly what it holds (added 2026-11-27, B-552).

**Why this priority**: the user, 2026-11-27: history expiry is key to running nodes on smaller devices. Without it a
Sepolia node needed 1,400 GB to finish EG-4's 24 h follow.

**Independent Test**: C9a's and C9b's tests (tasks.md T294 to T301, T316 to T321) and the live runs T313 and T327
(SC-017 to SC-021).

**Acceptance Scenarios**:

1. **Given** `history.chain = merge` on Sepolia, **When** the node syncs and follows for 24 h, **Then** no body, receipt
   or transaction-index row below block 1,450,409 is stored and the datadir meets SC-017.
2. **Given** a datadir that holds history below a newly set cutoff, **When** the node starts, **Then** it prunes in the
   background, a kill at any point resumes cleanly, and no range is served as held while it is being pruned.
3. **Given** a request for a block, its receipts or its logs below the cutoff, **When** it arrives over JSON-RPC,
   **Then** the answer is geth's (error 4444, "pruned history unavailable", or null for a lookup by transaction hash).
4. **Given** a peer on eth/69 or eth/70, **When** it handshakes or the node's range moves, **Then** the advertised
   earliest block is never below what the node holds.
5. **Given** a freezer on a second path, **When** blocks are finalized, **Then** they move there, reads answer as on a
   hot-only node, and the primary datadir meets SC-018.
6. **Given** `history.chain = pivot` on Sepolia, **When** the node SNAP-syncs and follows for 24 h, **Then** nothing
   below the pivot is backfilled or kept and the datadir meets SC-020.
7. **Given** an ETC or Mordor node, **When** it is configured with any of the same cutoff kinds, **Then** it behaves as
   an ETH node does (the same answers, SC-019), and with `none` it is byte-identical to a node without C9 (SC-021).

### Edge Cases

- A read transaction held across an actor message or an `await` (DC-5): a compile error where DC-12's types see it,
  otherwise caught by the oldest-reader gauge test.
- A write transaction larger than the engine's transaction limit (a gigablock's write set, a huge SNAP batch): split into
  an ordered group with the boundary recorded; recovery is exact (DC-13).
- Disk full during commit: the commit fails loudly, the previous state is intact (no partial page writes visible).
- Power loss between a relaxed `StateIngest` commit and the DC-3 barrier: SNAP resumes from its last durable
  checkpoint; nothing execution reads is missing.
- A datadir without the new layout marker (an old-layout datadir), on either chain, opened by a new build: refused with
  the resync message (DC-9, FR-016), never migrated, adopted or wiped; a new-layout datadir opened by an old build.
- A crash between executing a payload and making it canonical: only that payload is re-executed (write-through).
- A checkpoint archive imported onto the unified layout, on either chain (FR-032).
- `pruning.mode = "inmemory"` in an existing config: rejected at start, naming `basic` (FR-033, OQ-5).
- A reorg deeper than `pruning.history` under changesets: refused loudly, as today's reference counting refuses it.
- The parallel state root and a block whose write set touches one deep subtree only: no parallelism available; the
  serial path must still meet SC-012's bound for that shape or the bound is stated per shape.
- The sparse trie cache after a reorg: invalidated to the common ancestor; the next root must still match (SC-001).
- The file-memory cgroup pressure case: page cache evicted under JVM heap pressure, import slows but never fails
  (DC-10 gauges show it).
- The cold store unreachable: import and sync unaffected; the cold-tier queue is bounded and drops with a metric, never
  blocks (DC-3).
- A Windows or macOS developer build: the engine binding must load or fail with a clear message.
- A history cutoff set on a datadir pruned beyond it (a lower cutoff than before): refused at start; history does not
  come back by configuration (FR-036).
- `history.chain = none` on a pruned datadir: starts with a WARN and records the real earliest block (FR-036).
- A kill during a history prune or a freeze: resumed from the recorded cursor; no block is lost and none at or above
  the cutoff is deleted (FR-036, FR-041).
- A node mid-backfill, with or without a cutoff: advertises only the contiguous range it holds (FR-038); a node that
  never ran a backfill advertises the cutoff (0 with `none`).
- A backfill cursor reset to genesis, lowered on a fork, re-armed by a stored-body repair, or a re-peg, with a cutoff
  set: the floor holds and nothing below the cutoff is refetched (FR-035).
- `pivot` on a node that will sync from genesis: refused at start; a SNAP node that falls back to genesis runs as
  `none` with a WARN; a re-SNAP never lowers the cutoff (FR-042).
- A transaction included in a pruned uncle and in a kept canonical block: its index row stays (FR-036).
- A PoW reorg that replaces block P + 1 of a `pivot` node, then a restart: the node starts, because the check compares
  the anchor P's hash (FR-042).
- A pre-C9a datadir, or backfill cursors cleared to 0, under a cutoff: the floor applies on read, so the backfill
  resumer neither queues nor refetches below the cutoff and ends (FR-035).
- A re-SNAP whose new pivot's ancestor window falls below the cutoff: the window bodies are exempt from the floor and
  the hand-off completes (FR-042).
- Expiry on ETC: one-way; there is no era1 archive to restore from (FR-040).

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001** The system MUST provide a `DataSource` implementation over the engine GT-1 selects, selectable with
  `db.data-source`, with one named sub-store per `Namespace`.
- **FR-002** The engine binding MUST be one of: a published, maintained JVM artifact; or JDK 25 FFM over vendored native
  source with the version pinned and hashed. No unmaintained snapshot artifact, no custom JNI.
- **FR-003** The `DataSource` trait MUST become engine-neutral: `IterationError` moves onto the trait; `seekFrom`,
  `approximateKeyCount` and `iterateSyncRange` become trait members with `EphemDataSource` implementations; no code
  outside `db/dataSource/` names a concrete engine class; engine selection is an enum.
- **FR-004** The shared `DataSourceTestBehavior` suite MUST pass on `EphemDataSource`, `RocksDbDataSource` and the new
  implementation, extended with the DC-5 reader-bound behaviour, the DC-3 durability modes and the DC-12 typed
  transaction API.
- **FR-005** `update` MUST be one atomic transaction (or one recorded ordered group where the engine bounds transaction
  size); `updateSync` MUST be a fully synced commit; the `StateIngest` durability policy MUST map to a relaxed commit
  mode on ingest writes only (DC-3).
- **FR-006** A read MUST never wait on a write in progress (DC-4); the process-wide read/write lock MUST be reduced to
  a close-fence.
  *Note (2026-12-11):* dbLock is per database since 2026-12-11 (B-776, spec 031 S7a); `createDB` alone is serialised by
  a static openLock. Within one database a write still blocks its reads.
- **FR-007** Every read transaction MUST be bounded (DC-5); the system MUST export an oldest-reader lag gauge and log a
  reader past the configured threshold with its origin.
- **FR-008** The system MUST export engine-neutral storage gauges through a `StorageMetrics` seam that replaces
  `RocksDbCacheMetrics.register`: store size on disk, engine resident memory, dirty or unflushed bytes, read and write
  transaction durations (p50/p99), oldest-reader lag, and cold-tier queue depth and drops.
- **FR-009** The two-engine import differential (SC-001) MUST run in CI on a fixed Mordor range and a fixed Platåberget
  range, comparing every state root and receipt root.
- **FR-010** The system MUST provide a changeset store: per block, the previous value of every flat key and trie node
  the block changed; rollback MUST apply changesets in reverse; basic pruning MUST delete changesets older than
  `pruning.history`; archive kept all until 2026-12-24 and from B-1149 on keeps a bounded number, for reorganisations
  only, since its history is no longer read from them (FR-033). Each
  record MUST be keyed by **block hash**, not block number, so sibling blocks do not collide. It MUST carry the **prior
  and new** value and a **version byte** and **record kind**, so the exportable part of amendment request #2 can be added
  later without rewriting stored records. The copy-removal track ships the local (trie-node undo) part only.
- **FR-011** Under `StateAccess` with the flat read path on, `getAccount` and `getStorage` MUST read the flat stores,
  and the state root MUST be computed by updating the path-keyed trie from the block's write set; the root MUST equal
  the trie-walk root for every block (SC-001 under flat reads).
- **FR-012** `mpt/` node resolution MUST accept a path and verify the resolved node's hash; hashing, encoding and trie
  algorithms MUST NOT change (DC-2).
- **FR-013** In capture mode with flat reads, the world MUST record the access set and the witness MUST be generated by
  a trie proof walk over it; the result MUST be byte-identical to 017's node recorder on the differential set (DC-7,
  SC-007). This FR amends 017 DC-8 and FR-003a.
- **FR-014** The stateless closure MUST gain no dependency on `db/`, any engine binding, `java.lang.foreign` or the new
  stores (DC-8), enforced by extending 017's DC-15 check.
- **FR-015** SNAP ingest on the unified layout MUST write each trie node once (path-keyed) and each leaf once (flat);
  `PathToHashExporter` MUST be retired with its 016 FR-044 durability property re-expressed as the DC-3 barrier.
- **FR-016** `storage-scheme` MUST be removed in the copy-removal track, with no deprecation window (DC-9). A datadir
  without the new layout marker, on either chain, MUST be refused at start with a message naming the resync procedure.
  It MUST NOT be migrated, adopted or wiped automatically, and no legacy reader is kept. ETC MUST run on the unified
  layout in the first release.
- **FR-017** RocksDB MUST be removable in one PR one minor release after the default flips (DC-11); the removal PR MUST
  delete `rocksdbjni`, spec 015's budget config and `RocksDbCacheMetrics`. *(verify against DC-11, which since
  2026-11-06 has no release-level window: the removal lands in the track that switches the engine.)*
- **FR-018** The operator runbooks and skills that name `rocksdb/` (`fukuii-backup-restore`, `fukuii-disk-management`,
  `fukuii-checkpoint-service`, `fukuii-first-start`, `multi-instance.conf`, `known-issues`) MUST be updated for the new
  datadir layout and the per-chain resync procedure before the default flips.
- **FR-019** Every Track E, F and H slice MUST report the DC-14 figures against the Phase 0 baseline in its PR.
- **FR-020** The constitution MUST be amended (GT-2) with ADR INF-007 before the new engine's `DataSource` merges.
- **FR-021** The GT-1 harness MUST exist in `Benchmark/`, run every candidate adapter against the same workload at 1×,
  10× and 30× block gas, and emit the DC-13 and DC-14 figures as one machine-readable report per candidate.
- **FR-022** Headers, bodies and receipts MUST be stored in an append-only segment store separate from the state engine,
  readable zero-copy (DC-12, DC-13), with the same golden-bytes formats as today where the format is kept.
- **FR-023** The state root MUST be computed by parallel hashing of independent modified subtrees with a sparse trie
  cache persisting across blocks, invalidated on reorg to the common ancestor, and MUST equal the serial walk's root on
  every block (DC-13, SC-012).
- **FR-024** The system MUST provide a `ColdStore` seam whose writes are asynchronous, bounded and never on the import
  path; the node MUST be complete with no cold store configured (NG-10).
- **FR-025** If GT-3 says go, a ClickHouse adapter MUST implement `ColdStore` for receipts/logs, witnesses, aged
  changesets and expired history, operator opt-in, and `eth_getLogs` MUST be served from it for ranges the hot tier does
  not cover, returning the documented error for such ranges when no cold store is configured.
- **FR-026** The typed transaction API of DC-12 (`ReadTxn`, `WriteTxn`, bounded `Resource`s, opaque key types,
  compile-time-derived codecs) MUST be the API every engine adapter, including the harness's, implements.
- **FR-027** Heavy reads (`debug_trace*`, range `eth_getLogs`, `eth_call`/`eth_simulateV1`, witness regeneration) MUST
  run on bounded, dedicated executors with fixed threads, bounded queues, per-request timeouts and per-method
  concurrency caps, sharing no pool or lock with block import; a full queue MUST reject with an explicit error (DC-15).
- **FR-028** The GT-1 harness MUST include an RPC read-load arm comparing fukuii with Geth, Besu, Erigon and Reth on
  the same hardware and synced range, with and without concurrent import, reporting p50/p99 latency, throughput and
  import interference; no external throughput or concurrency claim MAY be published before it has run (G-11).
- **FR-029** Trace and log responses MUST be encoded by compile-time-derived codecs and streamed as produced; json4s
  MUST be removed from the trace and log paths in Track R and from `jsonrpc/` by the end of the track.
- **FR-030** *(moved to spec 021)* The fixed-width `UInt256` requirement is spec 021's FR-001..008. This spec
  MUST re-measure trace re-execution (SC-016) once spec 021 lands and MUST NOT duplicate its implementation.
- **FR-031** The `dbLock` close-fence (DC-4) MUST ship as its own PR on the RocksDB engine as soon as GT-0 has reported,
  independent of the engine decision (T-010); it is the one Track E change that does not wait for GT-1.
- **FR-032** Checkpoint archive import MUST write the unified layout on either chain,
  assigning each node its position. Importing an archive MUST NOT require the hash store or a copy. It is ETC's resync
  path (DC-9).
- **FR-033** On both chains, the unified layout MUST support the `basic` and `archive` pruning
  modes:
  - `basic` keeps `pruning.history` blocks of changesets.
  - `archive` MUST keep a history of the state by trie position and height (data-model 15) and serve the state of
    every block from where that history begins; a read below it is refused with an error that names the block it begins
    at. Three rules, decided by the user on 2026-12-24 (B-1149):
    - *Scope.* In 1.0.0 archive is supported on ETC, Mordor and the testnets. The model MUST scale to ETH mainnet:
      nothing in the format may rule it out.
    - *An archive that cannot follow its chain stops and waits for its operator.* It MUST NOT clear its state and sync
      again by itself, as `basic` does (data-model 15.6).
    - *The history begins where the node starts*: at the genesis for an import or a full sync, at the pivot for SNAP or
      a checkpoint, and at the head for a data directory that was no archive.
  - `pruning.mode = "inmemory"` MUST be rejected at start with a message naming `basic`. The mode, its cache and its
    configuration are removed (OQ-5).

FR-034 to FR-043 are slice C9 (B-552, added 2026-11-27; revised the same day: one design for every chain, ETC
included, and the `pivot` cutoff; revised again on 2026-11-30 by the before-code review, T293). go-ethereum references
are to `master` at `6fe8b63d41`; plan.md "C9: history expiry" has the line citations and the decisions these
requirements cite.

- **FR-034** The system MUST provide a history cutoff, `fukuii.history.chain`, with **the same kinds on every chain**:
  `none`; a named fork point (ETH: `merge`, `prague`, `osaka`, equal to go-ethereum's points for mainnet, Sepolia and
  Hoodi in plan.md's verified table, with go-ethereum's spellings `all`, `postmerge`, `postprague`, `postosaka` accepted
  as aliases and no `amsterdam` point until go-ethereum has one; ETC and Mordor: `spiral` only, chosen by `forge`, no
  unscheduled fork named); `"<number>:<hash>"` (the hash required); or `pivot` (FR-042). A fork point's number MUST be
  read from the chain's existing fork key where one exists (`spiral-block-number`), its hash held beside it. Each ETC
  point's hash MUST come from a verified archive checked against two independent clients, signed by `forge` and pinned
  by a test; each ETH chain file's genesis hash MUST equal go-ethereum's for that network. The default MUST be `none`
  on every chain, as go-ethereum's default is `all`. A named mode with no point on the chain and a malformed custom
  point MUST be refused at start.
- **FR-035** With a cutoff, the body and receipt backfill MUST NOT request or store bodies or receipts below it, and
  the node MUST still download and store every header from genesis (including under `pivot`); the header at the cutoff
  MUST match the configured hash. A full sync from genesis and a chain import still fetch and execute every body; the
  prune removes them. Every write **and every read** of the backfill's body and receipt cursors MUST see one floor,
  `max(cutoff - 1, n)`, and every write that records a cutoff MUST raise the cursors in the same batch; a cursor N
  MUST mean "every block from the cutoff to N is held"; a response below the floor MUST be dropped at the store, except
  the ancestor window (asked for ahead) and the pivot body. With `none`, the floor MUST be the recorded cutoff if the
  datadir has one, else 0. The genesis body is never pruned.
- **FR-036** History already stored below a configured cutoff MUST be pruned in the background, by a pruner that
  `SyncController` alone starts and stops (stopped on an escalation and a SNAP restart; never while SNAP runs; also on
  a full-synced node), in bounded atomic batches from block 1 with a persisted cursor, after a synced intent write (the
  target, the cursor, the raised cursors and a compaction marker) that makes every read treat the target as the cutoff
  before the first delete, routed to the live backfill downloader and acknowledged before any delete. The intent MUST
  check that the canonical header at the cutoff (the anchor, for `pivot`) has the configured hash, and stop with an
  ERROR otherwise. A kill MUST resume without deleting anything at or above the cutoff. A transaction-index row MUST
  be deleted only if it names the pruned block, under the lock that canonical-index rewrites take (`CanonicalHeadLock`
  on the hash layout, the state's head-move lock on the unified layout). The prune MUST delete only below
  `min(cutoff, head - 90,000)`. Space MUST be reclaimed by a compaction run in slices under an I/O budget and resumed
  after a kill. Headers, chain weights, block-access lists and the genesis body MUST NOT be pruned. The start-up checks
  MUST run before anything with side effects (Phase -1 of `StdNode.start()`, before the metrics listener): a datadir
  pruned beyond the configured cutoff, or whose canonical header at the cutoff (the anchor) has another hash, MUST be
  refused; an absent header there MUST pass; `none` on a pruned datadir MUST start, keep its recorded cutoff as the
  floor, record the real earliest block and WARN.
- **FR-037** JSON-RPC MUST answer through one gate in the RPC layer (not in `BlockchainReader`), **cutoff first**: a
  block below the cutoff, error code 4444 "pruned history unavailable", whether its rows still exist or not; held,
  the answer; above the cutoff and not yet backfilled (the gap), **null for single-block methods** and the prefix for
  `eth_feeHistory`, as go-ethereum, and -32000 "block body not found" **only for range methods** (`eth_getLogs`,
  `eth_getFilterLogs`, `trace_filter`, GraphQL `logs`), which MUST check their range up front and never return a short
  or filter-dependent result. Headers MUST still be answered (`debug_getRawHeader` by number and by hash included);
  lookups by transaction hash below the cutoff MUST answer null; `earliest` MUST resolve to the cutoff at every site;
  `eth_newFilter` MUST NOT be refused at creation; `engine_getPayloadBodiesBy*` MUST answer `null` entries and
  `engine_newPayload` below the cutoff MUST never answer INVALID; `eth_capabilities` MUST report `max(cutoff, L)`;
  state methods MUST be unchanged. The per-method table, with each listed departure from go-ethereum, is plan.md "C9"
  decision 7.
- **FR-038** Every eth/69+ `Status` and every `BlockRangeUpdate` MUST advertise `min(latest, max(cutoff, L))`, where L
  is anchored on the recorded SNAP pivot or checkpoint (P + 1 or C + 1) until a positive marker (`history.earliest`)
  says the history below is held, and is the cutoff only on a datadir with no pivot or checkpoint recorded; the number
  MUST be read at send time with **no new send triggers**; a decreasing earliest MUST be allowed in both directions
  (EIP-7642 sets no monotonicity rule); a peer's `Status` with `earliest > latest` MUST be refused; `GetBlockBodies` and
  `GetReceipts` MUST apply the cutoff first and stop at the first block not held; each peer's advertised range MUST be
  stored, the backfill and regular sync MUST ask eth/69+ peers only within it and clip batches at it, and an empty reply
  from an eth/68 peer or a peer whose range moved MUST skip that peer for that range with an expiry, not blacklist it.
- **FR-039** SNAP serving MUST be unchanged by any cutoff.
- **FR-040** With `none`, no recorded cutoff, no freezer and no transaction-index window, the bodies, receipts and
  transaction index MUST be byte-identical to a node without C9 and every RPC answer unchanged, **on ETH, ETC and Mordor
  alike**, except two listed differences on a node mid-backfill: the advertised earliest block, and the range methods'
  gap error. ETC consensus inputs under a cutoff (ECIP-1017 rewards, MESS and total difficulty, ommer validation: 6
  ancestor headers and at most 5 bodies) MUST be unaffected; `forge` checks them. Expiry on ETC MUST be documented as
  one-way (there is no era1 archive for ETC). EG-12 MUST run with `none`.
- **FR-041** As an operator opt-in on any chain, the system MUST be able to keep frozen canonical bodies and receipts
  on a second path: blocks at or below `max(finalized, head - 90,000)` move there in the background (append, fsync of
  the data file before its offset index and of the directory, a synced high-water mark, then the hot delete); each
  record MUST carry its block hash and a CRC32C; a repair that would truncate below the high-water mark MUST refuse the
  start; reads MUST fall through in `BlockchainReader` with the record's hash checked against the requested hash, with
  answers identical to a node without the freezer; a kill MUST lose no block; expiry MUST truncate the freezer's tail,
  its marker written after the intent and before the earliest block. Side-chain bodies and receipts are not frozen. Its
  format MUST be the one FR-022's segment store uses, and it MUST NOT depend on the `ColdStore` seam (FR-024).
- **FR-042** The system MUST provide the `pivot` cutoff on every chain (a fukuii extension; go-ethereum has none),
  recorded as the cutoff number P + 1 with **the anchor P's hash** for the SNAP pivot P (C + 1 and C's hash for a
  checkpoint v2 import at C), in that hand-off's or import's final synced batch; no body or receipt below it is
  backfilled, while the header download from genesis runs; on PoW the ancestor window's bodies (P down to P-4) MUST be
  kept for ommer validation, exempt from the floor, and `StoredBodyRepair` MUST keep repairing them without re-arming;
  a re-SNAP MUST rewrite the anchor, MAY raise the cutoff, MUST never lower it, and MUST judge "held" by walking parent
  hashes; `pivot` MUST be refused at start when a sync from genesis is certain on a datadir with no recorded pivot, a
  PoW SNAP node that falls back to genesis MUST run as `none` with a WARN, and on a PoS chain `pivot` or a custom point
  younger than about 146 days (the consensus layer's block-serving window) MUST log one WARN naming the consensus-client
  setting.
- **FR-043** The system MUST provide a transaction-index window, `fukuii.history.transactions` (go-ethereum's
  `--history.transactions` meaning; 0 = every held block, the default), whose un-indexer deletes rows only when they
  name the block being un-indexed, under the prune's lock, and resumes after a kill; the backfill MUST store bodies
  below the window without their index rows; a larger window, or 0, MUST re-index below the tail.

### Key Entities

- **Hot-tier engine**: the embedded, in-process `DataSource` GT-1 selects; one named sub-store per namespace; a write
  transaction per `update`; snapshot read transactions.
- **Segment store**: append-only, mmap-readable files for immutable chain data (headers, bodies, receipts), indexed by
  block number and hash.
- **`ColdStore`**: the asynchronous, optional seam for query-oriented and aged data; ClickHouse is the first assessed
  adapter.
- **`StorageMetrics`**: the engine-neutral gauge seam.
- **`ReadTxn` / `WriteTxn`**: the typed transaction capabilities of DC-12.
- **Changeset**: per block, the previous values the block overwrote (flat keys and trie nodes), keyed by block hash
  ordered by height (FR-010; dm 4.1); the unit of rollback and pruning.
- **Flat state**: accounts by `keccak(address)` (namespace `a`), slots by `keccak(address) ++ keccak(slot)` (namespace
  `d`), read by execution under `StateAccess`.
- **Path-keyed trie**: the one commitment structure, nodes addressed by nibble path and verified by hash (namespaces
  `t`, `u`), with a sparse in-memory cache across blocks.
- **Access set**: the hashed keys, code hashes and ancestor headers a block's execution touched; input to the proof walk
  that produces the witness.
- **Oldest-reader lag**: how far behind head the oldest open read transaction is; the DC-5 health signal.
- **History cutoff and earliest block** (C9a): the cutoff (`history.cutoff`, number and hash: a named fork point, a
  custom point, or with `pivot` the block after the sync's pivot), below which nothing is kept; the earliest block
  recorded when a backfill or a prune finishes (`history.earliest`); and L, the lowest block from which every block to
  the head is held, which with the cutoff gives what the node advertises to peers.
- **History freezer** (C9b): append-only tables of frozen bodies and receipts on an operator-chosen path, read by
  block number below a recorded high-water mark; the first part of FR-022's segment store.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001** On the fixed Mordor and Platåberget ranges, every state root and receipt root is equal under RocksDB and
  under the new engine, and ethereum/tests passes on the new engine. Re-checked under flat reads (FR-011) and under the
  parallel state root (FR-023).
- **SC-002** Engine bytes written per block state byte (write amplification) on the new engine with changesets is at
  most one third of the Phase 0 baseline on basic pruning, on both chains.
- **SC-003** p99 `[IMPORT-TIMING]` over the 24-hour soaks is at or below the Phase 0 baseline, and the maximum is at
  most twice p99 (no multi-second outliers).
- **SC-004** Under a saturating write load, no read waits more than 10 ms on the engine (measured at the `DataSource`
  boundary), where the Phase 0 baseline shows waits of seconds.
- **SC-005** Database size on disk for the same synced state is at most 1.5× the RocksDB size on Sepolia and on Mordor;
  the figure is published per candidate at GT-1 and for the chosen engine at E8.
- **SC-006** RSS plus engine working set under import fits the 16 GiB host with the published formula, with no OOM kill
  over the soaks.
- **SC-007** On the 017 differential set, witnesses from the key-set recorder are byte-identical to witnesses from 017's
  node recorder, and the BAL self-check reports zero gaps over 10,000 Amsterdam blocks.
- **SC-008** The oldest-reader lag gauge never exceeds the configured threshold over the soaks, and the DC-5 test
  catches an injected unbounded reader.
- **SC-009** SNAP `[STORAGE-PERF]` rate on the new engine is at or above the baseline on both chains, and the 016 US-1
  restart test and the 017 DC-1 crash test pass.
- **SC-010** The 016 ratchet and the 017 dependency checks (DC-4, DC-15 extended per DC-8) stay green on every slice.
- **SC-011** After the removal PR, no file in the repo names `org.rocksdb`, and the `db/` line count is at or below
  today's 5,616 plus the segment store and `ColdStore` seam (one engine, fewer caches).
- **SC-012** On the GT-1 harness at 30× today's block gas, with the chosen engine, flat reads and the parallel state
  root: import time grows at most linearly with block gas from the 1× figure; the end-of-block serial state-root
  remainder is at most 5% of block import time; peak heap per block grows at most linearly with the write set; read
  throughput with 8 reader threads during a commit is at least 6× the single-thread figure on a device that is not
  saturated; witness generation time grows at most linearly with the access set. Targets are confirmed or revised from
  the 1× measurement at GT-1 and recorded in `research.md` §15.
- **SC-013** Mordor on the unified layout: the DC-14 figures are at or better than the Mordor baseline on every metric,
  mining produces valid blocks, ECIP-1017 rewards and the ETC ethereum/tests job are unchanged, and a resync from a
  checkpoint archive completes within the time `research.md` §15 records for today's layout.
- **SC-014** With no cold store configured, every RPC method answers exactly as today within the pruning window and the
  node passes rpc-compat (40) and graphql (2) unchanged; with the ClickHouse adapter, `eth_getLogs` over a range beyond
  the hot tier returns results identical to an archive geth for the fixture range.
- **SC-015** On the GT-1 RPC arm with 64 concurrent `debug_traceBlockByNumber` requests during import: import p99 is
  within 10% of its no-load figure; no read waits on a storage write (SC-004 holds under read load); trace p99 is
  within 2× its no-import figure; a request beyond the queue bound is rejected within its timeout. Figures are
  published beside Geth, Besu, Erigon and Reth on the same hardware; no target relative to them is set until the first
  run exists.
- **SC-016** After spec 021 lands, the GT-1 RPC arm is re-run: trace re-execution of the fixture blocks shows no
  `BigInteger` allocation on the arithmetic path (spec 021 SC-003) and the trace p99 figure is republished beside the
  comparators.
- **SC-017** *(C9a, a fork cutoff on disk)* A fresh Sepolia node with `history.chain = merge`, after SNAP, the full
  backfill from block 1,450,409 and a 24 h follow, holds no body, receipt or transaction-index row below 1,450,409, and
  its datadir is **under 1,100 GB**. Derivation: about 150 GB for state, headers and the blocks since the hand-off (the
  figure EG-4 expected for a node with no history), plus about 900 GB for the history above the merge (the top of
  #1483's 500 to 900 GB on-disk estimate for the whole history, which is nearly all post-merge), plus about 5% for
  compaction headroom. EG-4's run without expiry needed 1,400 GB. **Not a small-device figure:** on Sepolia `merge`
  removes little (SC-020 is the small-device target). Set again from T313's measurement.
- **SC-018** *(C9b, tiered)* A fresh Sepolia node with the freezer on a second path and
  `history.transactions = 2,350,000`, after SNAP, the full backfill and a 24 h follow, uses **at most 150 GB on the
  primary datadir** (state, every header, the windowed transaction index of about 20 GB, and the blocks not yet frozen:
  on PoS those above the finalized block), with every other canonical body and receipt on the second path. #1483's
  acceptance ("the SSD footprint bounded by state plus a recent-block window").
- **SC-019** *(C9a and C9b, answers)* On the fixtures of tasks.md T298 to T300, every JSON-RPC and devp2p answer below,
  at and above the cutoff, and in a not-yet-backfilled gap, equals **the answer table of plan.md "C9" decision 7 (which
  names each place it departs from go-ethereum) and decision 8**, and is the same with and without the freezer. On ETH
  that table is go-ethereum's at `6fe8b63d41` with the same cutoff except its listed departures; **on ETC and Mordor
  the oracle is the same table** (core-geth has no expiry, so core-geth parity holds only with `none`, SC-021's
  invariant). A prune or a freeze killed at each step loses no block and deletes none at or above the cutoff.
- **SC-020** *(C9a, `pivot`: the small-device target; unmeasured until T313)* A fresh Sepolia node with
  `history.chain = pivot`, after SNAP and a 24 h follow, uses **at most 150 GB** (the expectation EG-4 had, moved here on
  2026-11-27). Derivation: state about 95 to 110 GB (#1483: the path families are about 95 GB on Sepolia), every
  header about 8 GB (12.2 million headers of about 0.6 KB, with the number index and chain weights), a day of blocks
  since the pivot with their receipts and transaction index about 2 GB (about 7,200 blocks of about 0.2 MB raw), the
  changesets and overlay of the retention window a few GB, and about 15% compaction headroom: about 125 to 145 GB. The
  figure is a derivation, not a measurement; T313 (c) measures it, and it is set again from that. The Mordor `pivot`
  figure is recorded by T313 (f) with no target set beforehand.
- **SC-021** *(C9a, `none` inert)* With `none`, no recorded cutoff, no freezer and no transaction-index window, a fixed
  range imported on Sepolia, ETC and Mordor configurations leaves the bodies, receipts and transaction index
  byte-identical to a node without C9, and rpc-compat (40) and graphql (2) unchanged; the only differences, on a node
  mid-backfill, are the advertised earliest block and the range methods' gap error (tasks.md T341).

## Assumptions

- Spec 016 is complete and spec 017 has landed `StateAccess`, `RecordingMptStorage` and the differential test before
  Track E implementation starts. Phase 0 needs only spec 016.
- JDK 25 is the runtime (constitution), so `java.lang.foreign` is available without preview flags for any FFM-bound
  candidate.
- The 16 GiB / 4-core host class stays the target for today's blocks; the gigablock profile names its own host class
  at GT-1 (DC-10, DC-13). Soaks run on Platåberget (ETH, PoS) and Mordor (ETC, PoW), never on the live Sepolia node
  (016 US-4).
- The `[IMPORT-TIMING]` and `[STORAGE-PERF]` instrumentation is reused for DC-14, not replaced.
- `vault` owns the engine, the segment store, the stores and the cold-tier seam; `forge` and `beacon` own the `mpt/` and
  `ledger/` changes for their chains; `eye` validates; `prism` reviews non-consensus code; `conduit` owns the
  `eth_getLogs` routing and confirms `debug_executionWitness` is unchanged; `flow` reviews the bounded-stream and
  cold-tier queue plumbing.
- Besu Bonsai, reth (changesets, static files, sparse trie), Erigon (domains, ETL, MDBX reader discipline) and geth
  (PBSS diff layers, Pebble) were read as prior art; the gigagas figures cited in research §14 are from the clients'
  public write-ups and are re-verified in Phase 0 (R-5) before the layout ADR is written.

## Open Questions

- **OQ-1** Which hot-tier engine? Answered by GT-1 and the user. The research's desk ranking (research §12) puts libmdbx
  first on the stall and reader properties and last on binding maturity; RocksDB-with-flat-model is the control that
  must be beaten, not assumed beaten.
- **OQ-2** Sub-store granularity: one per namespace (20) as today, or merge the small metadata namespaces? Default:
  one per namespace, so golden-bytes and the typed stores do not change.
- **OQ-3** (closed 2026-12-24, B-1149) Archive mode: keep all changesets only, add history indices, or age changesets
  to the cold tier? Answer: a history of the state by position and height, in two column families of the hot tier
  (FR-033, data-model 15), and changesets for reorganisations only.
- **OQ-4** A converter for chain data (headers, bodies, receipts, tx mapping) into the segment store so a resync
  re-downloads only state? Default: no converter in the first release; measure how long chain-data download takes on
  each chain first (R-8).
- **OQ-6** Relaxed commit mode for `StateIngest`: the engine-specific "metadata-safe, last transactions may be lost"
  mode is the recommended default; the fully unsynced mode only if GT-0/GT-1 show it matters and SNAP resume covers it.
- **OQ-8** Engine and page-cache sizing guidance for operators who run a CL client on the same 16 GiB host; and the
  host class the gigablock profile assumes.
- **OQ-9** Whether the flat stores carry a per-key "last modified block" to make 017's state-history window (DC-16,
  about 64 blocks) a flat lookup rather than a changeset replay.
- **OQ-10** Cold tier first release: ClickHouse adapter, files only (era + witness files), or the empty seam? Answered
  by GT-3.
- **OQ-11** The sparse trie cache's memory budget per chain, and whether it is shared with `DecodedNodeCache` or
  replaces it.
- **OQ-12** The synthetic gigablock construction for the harness: concatenated real deltas (default; realistic key
  distribution) versus generated uniform-random keys (worst case for B+trees); recommended: report both.
- **OQ-14** Which trace fixtures the GT-1 RPC arm uses: a fixed Sepolia range with known heavy contracts (recommended)
  plus a Mordor range, so both chains have figures.

### Resolved

- **OQ-5** `pruning.mode = "inmemory"`: close its durability gap on the new engine, or retire the mode? **Resolved
  2026-11-06: retired** (FR-033): changesets make the in-memory reference-count cache redundant.
- **OQ-7** **Decided 2026-10-17 (user):** the lock fix (research §8, alternative 2) ships as its own PR on RocksDB as
  soon as GT-0 has reported, whatever the attribution (FR-031, T-010); GT-0 still runs so the before/after is recorded.
- **OQ-13** **Decided 2026-10-17 (user):** the fixed-width `UInt256` is its own spec, **021**
  (`specs/021-fixed-width-uint256/`); T-011 here is closed in favour of 021's task seed.

## Related specs

- **Spec 015** (RocksDB memory budget): superseded by DC-10 once RocksDB is removed.
- **Spec 016** (SNAP split, `StateIngest`): prerequisite; this spec sits under its gateway; the 016 ratchet must stay
  green.
- **Spec 017** (`StateAccess`, witnesses): prerequisite; this spec sits under its gateway, amends its DC-8 (DC-7
  here), extends its DC-15 check (DC-8 here), and offers the cold tier for its slow-tier witness store (FR-004 there).
- **Spec 013** (state snapshots): the resync accelerator for ETH operators under DC-9; its flat-state export format is
  aligned with this spec's flat stores; its §5.6 era files are Track H item 14.
- **Spec 009** (Amsterdam): EIP-7928 block access lists are the write-set oracle DC-13's parallel state root keys on.
- **Spec 019** (zkVM guest): downstream; unaffected except through DC-8's guarantee.

## Task seeds for Phase 0 and Tracks E, F, H and R

Track C's tasks are in [tasks.md](./tasks.md). The seeds below are for Phase 0 and the other tracks, which are tasked
after Track C's gate has reported; none of them has merged code.

- **T-000 (Phase 0, GT-0)** The attribution spike, with the read-probe harness checked in under `Benchmark/`.
- **T-001 (Phase 0, GT-1)** The bake-off harness (FR-021) against the DC-12 API, then one adapter per candidate on
  throwaway branches; the report names every constraint found per candidate.
- **T-002 (Phase 0)** The DC-14 baseline on today's engine, on a Mordor and a Platåberget datadir, published in
  `research.md` §15.
- **T-003 (Phase 0, R-5)** Read Besu Bonsai's trie-log, reth's changesets, static files and sparse trie, Erigon's
  domains and ETL, geth's PBSS diff layers, and write the layout ADR draft (INF-008).
- **T-004 (GT-2)** The constitution amendment and ADR INF-007, coordinated with spec 019's CG-1.
- **T-005 (Track E, contract cleanup)** FR-003 and FR-026, in its own behaviour-neutral PR with the 84
  `EphemDataSource` tests green and the three downcasts gone.
- **T-006 (Track F, 017 amendment)** The DC-7 amendment to 017's DC-8 and FR-003a, as a docs PR on 017, approved by
  the user before Track F item 7 is enabled.
- **T-007 (Phase 0, GT-3)** The cold-tier assessment (R-9): use cases, cost on the host class, files-only alternative.
- **T-008 (Track E)** The segment store for immutable chain data (FR-022), behaviour-neutral, golden-bytes kept.
- **T-009 (Track F item 11)** The parallel state root with sparse trie cache (FR-023), behind a flag until SC-001 and
  SC-012 are green; `beacon` and `forge` before implementation.
- **T-010 (standalone fix PR, after GT-0 reports; FR-031)** Replace `RocksDbDataSource.dbLock` with a close-fence (an
  open/closed state plus in-flight count); SC-004-style saturating-write test; `vault` owns, `eye` validates on
  Mordor and Platåberget. Ships on the RocksDB engine, independent of GT-1.
  *Note (2026-12-11):* dbLock is per database since 2026-12-11 (B-776, spec 031 S7a); `createDB` alone is serialised by
  a static openLock. Within one database a write still blocks its reads.
- **T-011** *(moved)* Fixed-width `UInt256` is spec 021 (T-000..T-007 there).
- **T-012 (Track R)** Bounded read executors and per-method caps (FR-027); circe streaming codecs for traces and logs
  (FR-029); `conduit` owns, `flow` reviews the streams, `prism` reviews.
- **T-013 (Phase 0, GT-1)** The RPC read-load arm of the harness (FR-028), with the four comparator clients provisioned
  on the same hardware and the fixture ranges of OQ-14.

## Amendment requests from the fleet specs (023–026)

*Raised on 2026-10-30 by [spec 023](../023-fleet-topology/spec.md) §"Amendment requests to spec 018" because the
Phase 0 and Phase 1 decisions above lock them in. Owner: `vault`; the user accepts or rejects each. Nothing in this
section changes a DC, FR or SC of this spec until accepted; when one is accepted, edit the item it names and mark the
row here.*

| # | Target in this spec | Request | Needed by | Status |
| --- | --- | --- | --- | --- |
| 1 | GT-1 harness (FR-021, FR-028) | Add a **read-fleet profile**: N reader processes plus one writer, concurrency 8–64, larger host class; record whether the engine supports safe **multi-process read-only access** (DC-5 reader discipline across processes). | 023 OQ-4 (`sim` reading a follower's store) | Pending |
| 2 | F2 changeset format (FR-010, `data-model.md`) | The changeset has two parts (alignment review §2). The **exportable part** is the block's semantic write set, accounts, slots and code by hashed key, with **previous and new value**, a **schema version** and `chainKey`; it is byte-identical to the 025 record and is the only part any consumer outside `db/` sees. The **local part**, trie-node undo records for hot-tier rollback, stays engine-specific and is never exported. | 025 GT-1 / DC-9 (must land before F2 freezes) | **Accepted in part, 2026-11-06** (Clarifications): the two-part shape is accepted. The copy-removal track ships the local part only, with the record keyed by block hash and carrying prior and new values, a version byte and a kind (FR-010). The exportable part is added when 025 Phase A freezes its record. The copy removal does not wait for 025. The local part shipped in C3a (#1793). |
| 3 | Track H slice H3 (FR-025) | **The node does not write ClickHouse.** The `ColdStore` write side publishes to Kafka (025 FR-002); analytics tables are owned downstream; H4's `eth_getLogs` routing reads them through the `ColdStore` read adapter. | 025 DC-7 | Pending |
| 4 | T-010 close-fence (FR-031) | Schedule early (it is independent of GT-1 and merge-able on RocksDB). | 026 (followers and `sim` read concurrently) | Pending — already the intent of OQ-7 / FR-031; the request is only about ordering. T-010 has not shipped (`dbLock` is still a read/write lock). |
| 5 | Pruning decisions (OQ-3, OQ-5; FR-010 archive) | Leave a mode that **retains every changeset**, so the `archive` role needs no second storage layout. | 026 GT-2 / FR-005 | Open again: since 2026-12-24 `archive` keeps a history by position and height and a bounded number of changesets (FR-033, B-1149). 026 has to say whether that history serves the role |
| 6 | FR-018 runbook list | Drop `multi-instance.conf`: retired by 023 FR-006 (one process, one chain). | 023 T-002 | Pending |
| 7 | New capability in `db/` (beside `StateIngest`, `StateAccess`) | **`StateReplay`**: applies a semantic diff forward or backward to flat state, updates the commitment trie from the changed keys, returns the root; fully durable; held only by follower roles. v1 on today's layout (trie update over changed keys), v2 on the unified layout (F6 flat reads, F11 parallel root) behind the same contract. The follower write path is neither SNAP nor EVM, so neither existing capability fits. | 026 FR-002 (phase C of the alignment plan) | Pending |
| 8 | Track H (H3, H4; FR-025) | **Demote.** With 025 DC-7 the node writes only Kafka: H3 (ClickHouse writer) is superseded by downstream consumers. H4 (`eth_getLogs` beyond the hot window through the `ColdStore` read adapter) is a **single-node-profile convenience**: on the fleet, Orbita's gateway routes long-range log queries to the indexer. GT-3 decides whether H4 ships; H2 (era files) stays for `ingest` history expiry. | 025 DC-7; 023 DC-2 | Pending |
| 9 | DC-9 resync path, FR-016 message | "ETC resyncs from a checkpoint archive" becomes "ETC re-seeds from a 013 v2 snapshot" once 013 covers ETC (013 pending section); checkpoint archive v1 (hash-keyed) is retired with the Hash scheme. | 026 FR-001, 013 | Pending; partly overtaken: the checkpoint v2 importer (C5c, #1932, #1935) already refuses archive v1. |

## Decision log

The user's decisions on this spec, one per line, oldest first. "Applies to" names the requirement, task or backlog
item that carries the decision; "Source" is where it was recorded. The design notes behind each are in
[plan.md](./plan.md), [data-model.md](./data-model.md) and [implementation-log.md](./implementation-log.md).

| Date | Decision | Applies to | Source |
| --- | --- | --- | --- |
| 2026-10-17 | The move off RocksDB is its own spec, between 017 and the zkVM guest; implementation starts after spec 017 completes (amended 2026-11-06 for the copy-removal track). | Sequence | Input |
| 2026-10-17 | The hot-tier engine is not fixed to libmdbx: it is chosen by a measured bake-off against DC-13. | G-1, GT-1, OQ-1 | spec header (revision of that day) |
| 2026-10-17 | Networked engines are assessed for a cold tier, not the hot path: ClickHouse as a candidate, ScyllaDB declined. | Track H, GT-3, NG-9 | spec header; research §13 |
| 2026-10-17 | Gigablock execution is the sizing target. | DC-13, SC-012, US-4 | spec header |
| 2026-10-17 | ETC comes along onto the unified layout in the first release; this closes the former GT-3 ("layout decision for ETC"). | DC-9, G-7, US-6 | spec header |
| 2026-10-17 | After the external read-serving assessment (research §16): Track R, US-8 and DC-16 are added, the `dbLock` close-fence and the fixed-width `UInt256` become named tasks, and Erigon and Reth join the GT-1 comparators. | Track R, FR-028, T-010, T-011 | spec header |
| 2026-10-17 | The lock fix ships as its own PR on RocksDB once GT-0 reports, whatever the attribution. | OQ-7, FR-031, T-010 | Open Questions |
| 2026-10-17 | The fixed-width `UInt256` moves to its own spec, 021. | OQ-13, FR-030, T-011 | Open Questions |
| 2026-11-06 | Standing rule: one infrastructure for ETH and ETC, built correctly in one track; no staged transition, no compatibility machinery for old datadirs, no release-level transition windows. | DC-9, DC-11, FR-016 | Clarifications |
| 2026-11-06 | The Path copy is removed, not sped up: the copy-removal track (items 8, 6, 10) runs first after 0.11.0, on RocksDB, ahead of Track E and of spec 017. | Sequence, Scope (Track C) | Clarifications |
| 2026-11-06 | Item 10 is one gate for both chains; the same-day split into a Path-only 10a and a later ETC 10b is dropped. | Scope item 10, DC-9 | Clarifications |
| 2026-11-06 | Option Y (path nodes in place with per-block changesets), kept after its full design came to about 12,000 lines against about 6,000 for Option X. | Scope item 6, plan Track C | Clarifications |
| 2026-11-06 | The copy removal does not wait for spec 017; the 017 dependency is for items 7 and 9 only. | Depends on | Clarifications |
| 2026-11-06 | Amendment request #2 is accepted in part: only the local changeset part ships, keyed by block hash, with prior and new values, a version byte and a kind. | FR-010, amendment row 2 | Clarifications |
| 2026-11-06 | An unmarked datadir is refused at start on either chain: no migration, no adoption, no wipe (the interim answer that adopted unfinished Path datadirs is dropped). | FR-016, DC-9, T194 | Clarifications |
| 2026-11-06 | Write-through: state, changeset, anchor and head pointer commit in one batch; no shutdown journal. | DC-3 | Clarifications |
| 2026-11-06 | A position-assigning checkpoint importer is built (ETC's resync path), not a refusal. | FR-032, C5c | Clarifications |
| 2026-11-06 | Spec 022's T064 intent runs on a fresh datadir, in the track's exit gate. | EG-5, T257 | Clarifications |
| 2026-11-06 | A fresh ETC mainnet sync gates the track. | EG-12, T264 | Clarifications |
| 2026-11-06 | `basic` and `archive` only; `inmemory` is retired with no deprecation window (the first answer kept all three), and slice C4c is withdrawn. | FR-033, OQ-5, C4c | Clarifications; plan "Decisions made 2026-11-06" |
| 2026-11-06 | No release-level transition window: `storage-scheme` is removed in the track, and RocksDB in the track that switches the engine. | DC-9, DC-11, FR-016, FR-017 | Clarifications |
| 2026-11-07 | The ETC 0 to 5.1M block source is fukuii-fc's own ETC mainnet sync, exported with `fukuii etc export` to the user's NFS directory. | T010, EG-1 (ETC), T253 | plan open item 1; `baselines/README.md` |
| 2026-11-11 | C3a merges with column family `v` (#1793). | C3a, T074 | tasks.md T074 |
| 2026-11-11 | Where there is no finalized block, 512 blocks of changesets are kept (`state.retention.without-finality`). | T095, dm 4.5 | #1795 |
| 2026-11-11 | One downgrade barrier: the release that first ships column family `v` ships every other such change of the track. | T093 | #1795 |
| 2026-11-11 | A node on the guard does not advertise `snap1` until the overlay serves the window (ended 2026-11-17 by C5a part 10). | T058, T130 | #1795 |
| 2026-11-12 | C3c part 3 is the linear subset only; side blocks wait for the overlay and the head move. | T109, T116, B-220 | plan "C3c part 3" |
| 2026-11-12 | Decision 1: at the pinned cap a heavier branch is reversed then committed in place (not refused `BranchTooLarge`). | T177, T189 | plan / implementation log |
| 2026-11-12 | Decision 2: more than 32 payloads costs re-execution, and the bounds stay. | dm 6.4, T124 | plan / implementation log |
| 2026-11-14 | A fork choice whose head would reverse the finalized block is answered `-38002`. | C4d, T143 | plan "C4d" |
| 2026-11-14 | On PoS, a block of a long branch found invalid moves the head back to the fork choice's last head. | C4d part 4a | plan "C4d" |
| 2026-11-14 | The designated-head arm (T170) moves to C4e. | T159, T170 | plan "C4d" |
| 2026-11-14 | The ordered clear and the escalation trigger land with C5a, not C4d. | T163–T165, T173, T174 | plan "C4d"; #1843 |
| 2026-11-14 | The fork choice's own finalized block is not used for the move ("no"). | C4d | plan "C4d" |
| 2026-11-14 | C4d part 4a commits a branch longer than the forward layers in place, with the three side fixes. | T159, C4d part 4a | plan "C4d part 4a" |
| 2026-11-14 | Startup reconciliation goes with what is on disk: rule 4 only; rules 2 and 3 are not built. | T139, T150, dm 5.1 | plan "C4b part 4" |
| 2026-11-15 | Fork recovery (`SYNC-FORK`) moves no state on the unified layout. | T181, T188 | plan "C4e part 6" |
| 2026-11-15 | C5a lifts the SNAP and sync refusals on the guard. | C5a part 10 | plan "C5a" |
| 2026-11-15 | The PoS catch-up after a hand-off is an in-place adoption (8,192 blocks). | C5a part 8 | plan "C5a" |
| 2026-11-15 | The PoW loop guard is permanent per branch. | T164 | plan "C5a" |
| 2026-11-15 | Local faults escalate after 64 fork choices (slots); an unreachable chain escalates at once. | T163 | plan "C5a" |
| 2026-11-16 | The pivot is held to the refused branch. | C5a | plan / implementation log |
| 2026-11-16 | A fork deeper than the fetcher holds is refused and escalated. | C5a | plan / implementation log |
| 2026-11-16 | Cut v0.12.0 after C5a part 10. | B-312 | backlog |
| 2026-11-17 | C5a part 10 decisions 1 to 3: a hand-off with excluded accounts heals first; SNAP is advertised on the guard; regular sync from genesis is refused on the guard (PoW exempted on 2026-11-18; ended on 2026-11-24). | C5a part 10, #1880 | plan "C5a part 10" |
| 2026-11-17 | A failed-closed state is persisted synced (`state.fault`) and opens closed until a clear. | B-252 | plan "C4d part 0" |
| 2026-11-17 | The oracle jar is v0.12.1 (0.11.0's digest as the fallback); the keeper and the NFS path are still to be named. | T002, B-053 | `baselines/pinned-jar.md` |
| 2026-11-18 | Checkpoint v2 decisions 1 to 4: the window follows the header; an estimated TD is accepted with a WARN; PoS archives are headers-only and finalized-only; a failed import is cleared and not retried. | C5c, dm E.1, T290, T291, T292 | dm E.1 |
| 2026-11-18 | Only content faults of an archive are recorded as refused; truncation, CRC, I/O and expected-hash failures retry. | T292, B-384 | dm E.1 |
| 2026-11-18 | A repair overwrites a row that decodes and is not the node the anchor's root names there (under the state lock, after the `AnchorReach` check); `deleteBadNodeAt` still declines it. | B-370, T216 | dm 7.5 |
| 2026-11-18 | A declared local core-geth peer counts toward the snap-peer precondition and for EG-12 (plan open item 3). | T011, T241, T242, T264 | plan open item 3 |
| 2026-11-18 | PoW is exempt from the refusal of regular sync from genesis on the guard. | T241, T242 | #1940 |
| 2026-11-18 | B-385 is handled as a local fault. | B-385 | #1943 |
| 2026-11-19 | The audit is enabled, one pass per pivot. | B-369 | #1947 |
| 2026-11-19 | The hand-off holds when the re-read finds excluded accounts. | B-074 | #1948 |
| 2026-11-19 | The seal-only first header applies to `forkWeightNotStored`. | B-392 | #1949 |
| 2026-11-19 | Recovery refuses on positions. | B-376 | #1950 |
| 2026-11-19 | A seal-only first header for a heavier PoW branch whose fork header is missing. | B-391 | #1938 |
| 2026-11-20 | The Olympia treasury is `d6165F3aF4281037bce810621F62B43077Fb0e37`. | B-388, T240, T258 | #1966 |
| 2026-11-20 | EG-12 (T264) is deferred until the NVMe arrives; C8a waits for it. | T264, C8a, B-393 | `baselines/c7-gate-report.md` |
| 2026-11-20 | The private Olympia PoW net is skipped (no Olympia core-geth on the host): the T244 run, the private-net half of T258 and of T240. | T240, T244, T258 | `baselines/c7-gate-report.md` |
| 2026-11-21 | State RPCs resolve the block by its header, for geth parity. | B-411 | #1976 |
| 2026-11-21 | The Ethash DAG is memory-mapped off-heap (not linked to spec 018). | B-413 | #1977 |
| 2026-11-24 | Regular sync from genesis is taken on the guard on every chain, a chain with a TTD included (ends the 2026-11-17 refusal); a node with no state at all is still refused. | B-314 | plan "Decision log" |
| 2026-11-25 | The Platåberget gate is dropped: the chain was retired on 2026-10-28. EG-15 (T267) and the Platåberget halves of EG-1 (T251) and EG-10 (T262) go; EG-1's ETH half is Sepolia only. The Sepolia gates run on a GCP VM that is shut down after each test; EG-4's DC-14 figures there are a first baseline on cloud hardware, not a delta against the pinned jar. | B-068 | plan "Exit gate" |
| 2026-11-27 | B-552 (history expiry and tiered storage, #1483) is P1 and stays in spec 018, because history expiry is key to running nodes on smaller devices. It is placed as Track C slice C9 (C9a expiry, C9b the tiered freezer), which waits for neither GT-3 nor C7, C8a or C8b. Open items 7 and 8 were decided later the same day (rows below). | Scope item 19, FR-034 to FR-043, SC-017 to SC-021, US9, C9a, C9b, B-552 | backlog B-552; plan "C9: history expiry" |
| 2026-11-27 | ETC follows ETH: ETC and Mordor get the same C9 design (the same cutoff kinds, `none` by default on every chain, the same RPC and devp2p answers, the same optional freezer); every ETC-only rule and refusal is removed. ETC offers named points for its activated forks ("spiral or other named forks"; forge picks the set; each hash from a verified archive checked against two clients); no unscheduled fork is named. | FR-034, FR-040, SC-019, SC-021, T293, T329, T339, T340 | plan "C9", decision 1 |
| 2026-11-27 | Open item 7: option (b). EG-4 keeps running and is accepted on its current run, with its disk figure marked without expiry; the ~150 GB expectation moves to T313. | EG-4, T256, T313, SC-020 | plan "Remaining open items" 7 |
| 2026-11-27 | Open item 8: a `pivot` cutoff is added (history from the sync's pivot on, on every chain); the default stays `none` (geth's `all`) and may be revisited after T313 measures `pivot`. | FR-042, SC-020, T334, T342 | plan "C9", decision 1a; open item 8 |
| 2026-11-30 | C9a's before-code review (T293) is accepted, signed with changes by forge, vault, beacon, conduit and herald, no REFUSE; every finding is applied. The ETC named points are `spiral` only, on ETC and Mordor (forge's pick within the user's "spiral or other named forks"), with hashes from T329's two-client procedure. C9a is built in beacon's five PRs. | FR-034 to FR-043, SC-019, SC-021, T293, T329, T343 | implementation-log "C9a before-code review (T293), 2026-11-30" |
| 2026-11-30 | The plan is accepted (T017; research.md 17's cost row follows T016). Open item 4 is closed: EG-14 runs on dev-node and the miners' Ethash DAG is not needed (T011). T003: Mordor genesis to 2,600,000, no ETH mainnet range, and a live Sepolia Amsterdam-era window S..S+5,000 from the EG-9 checkpoint, compared by running the pinned 0.12.1 jar and the current build through it on the gate VM. | B-053 | plan "Decision log" |
| 2026-12-24 | Archive keeps a history of its state by position and height (B-1149), and with it three rules in the user's words. Scope in 1.0.0: "etc, mordor, testnets with assumption the model scales to eth mainnet". An archive that cannot follow its chain: "yes stop and wait". An archive synced by SNAP: "yes history begins where the node starts". | NG-6, OQ-3, FR-010, FR-033, amendment row 5, T344 to T361 | dm 15.12 |
