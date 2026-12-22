package com.chipprbots.ethereum.blockchain.sync.snap.controller

import com.chipprbots.ethereum.blockchain.sync.OffActorWrites
import com.chipprbots.ethereum.blockchain.sync.snap.StateValidator
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter

// The call-site map for the snap-split verify capability mode (spec 016 T054b): each env storage handle and the
// member that replaces it.
// capability-map: appStateStorage -> appState
// capability-map: stateStorage -> stateTries
// capability-map: flatSlotStorage -> flatSlots
// capability-map: pathNodeStorageOpt -> pathNodes
// capability-map: evmCodeStorage -> bytecode
// capability-map: blockchainReader -> chainReader
// capability-map: blockchainWriter -> chainWriter
// capability-map: validatorFactory -> validatorFactory
// capability-map: stateStorage.getBackingStorage -> trieStore
// capability-map: snapProgressStorage -> snapProgress
// capability-map: storageDoneStorage -> storageDone
// capability-map: bfsQueueStorageOpt -> bfsQueue

/** SNAP's state-ingest capability (spec 016 T055, FR-040/041/044/045; ADR INF-006).
  *
  * The data plane has two kinds of state writer. **Ingest** is bulk trie-range and trie-node writing with no execution
  * (SNAP download, healing, later snapshot and era import). **Access** is EVM execution (`StateAccess`, spec 017). This
  * trait is the SNAP side of that boundary: everything SNAP reads or writes in storage goes through it. It exposes no
  * EVM execution read or write; SNAP code never holds `StateAccess` (FR-042).
  *
  * '''Members''' (the eight storage handles `SnapControllerEnv` held before T055; one member per handle):
  *   - progress, resume and completion markers, pivot persistence: [[appState]];
  *   - trie stores: [[stateTries]] (the writable per-pivot trie store, `getBackingStorage`), [[flatSlots]] (flat slots,
  *     and the data source the derived SNAP stores share), [[pathNodes]] (the position store healing and both downloads
  *     write), [[bytecode]];
  *   - chain data (headers, pivot block, chain weight, best block): [[chainReader]], [[chainWriter]]. These are not
  *     trie state; ADR INF-006 records why they stay on this trait for now instead of a separate header/chain
  *     capability;
  *   - verification: [[validatorFactory]];
  *   - derived stores (spec 016 T060d, D-T060-1): [[trieStore]] (the per-pivot trie store), [[snapProgress]] (download
  *     progress, namespace `p`), [[storageDone]] (storage-task completion markers). They hand out what the core hands
  *     out today, built where it builds them;
  *   - healing store (spec 016 C-H1, D-T060-1, #1584): [[bfsQueue]] (the frontier-rebuild BFS queue). It is
  *     `HealingOrchestrator`'s lazy val, handed in by-name, so building the capability does not build it; the first
  *     read (the healing coordinator's setup) does, as the spawn did before. The persisted healing frontier (CF `g`) it
  *     sat beside is retired (spec 022 D6).
  *
  * '''Verification reads are ingest.''' SNAP reads what it needs to decide what to write, and those reads belong here,
  * not to `StateAccess`: proof checks (the coordinators' `MerkleProofVerifier` over the trie store), healing presence
  * checks ([[bytecode]] for healed-account code, the trie stores for missing nodes), state validation
  * ([[validatorFactory]]) and the #1555 pivot-root presence check over [[pathNodes]].
  *
  * '''The batched storage-trie node-write path (#1548).''' `StorageRangeCoordinator` builds each node's update with
  * `PathNodeStorage.storageNodeUpsert` / `storageNodeRemoval` (the `SnapPathTrie` write callbacks), buffers them in
  * `trieNodeWrites`, and commits one batch per applied response in `flushTrieNodeWrites`. That path's store is
  * [[pathNodes]]. The capability hands out the store itself, once per batch, so the per-node calls stay direct calls on
  * `PathNodeStorage`: no wrapper call and no allocation per node (SC-010). The coordinator's call sites move onto this
  * member in its own narrowing (C-S2, T067).
  *
  * '''Durability policy (FR-045).''' A policy is per capability; [[durability]] is this one's. The only policy is
  * [[StateIngest.Durability.Default]], today's behaviour, and nothing reads it yet. A relaxed policy (a lighter WAL,
  * T056) may be set here only, never on `StateAccess` and never on the execution store.
  *
  * '''Durability at the hand-off (FR-044).''' What SNAP wrote must be durable before the node acts on "SNAP complete".
  * The node runs one RocksDB instance with the WAL on for every write, and no write disables it. The ingest writes are
  * plain commits, WAL appended, not fsynced. The hand-off is one synced batch (`SyncHandoff.commit`,
  * `PathStateStorage.commitHandoff`): the state's anchor, `snapSyncDone`, the recovery flags, the pivot's header,
  * weight and best block. Its WAL sync persists every earlier WAL record too, so a recovered anchor, or a recovered
  * `snapSyncDone`, implies every row the sync wrote before it. The copy to a hash-keyed store this property was first
  * written for (`PathToHash` export) went with spec 018 C8a. No memtable flush is needed while the WAL is on; a relaxed
  * WAL policy (T056, user decision 2026-10-11) must add a memtable flush and WAL sync before the hand-off.
  * `StateIngestDurabilitySpec` and `HandoffCrashItSpec` pin it.
  */
private[sync] trait StateIngest:

  /** SNAP progress, resume checkpoints, completion markers and pivot persistence (the app-state column family). */
  def appState: AppStateStorage

  /** The node store; SNAP takes the writable per-pivot trie store from it (`getBackingStorage`). */
  def stateTries: StateStorage

  /** Flat storage slots. Its data source also backs the derived SNAP stores (Path nodes, done markers, BFS queue). */
  def flatSlots: FlatSlotStorage

  /** The position store: what the account and storage downloads and healing write. Always there on a node; `None` only
    * in a fixture that must not reach it.
    */
  def pathNodes: Option[PathNodeStorage]

  /** Contract bytecode: the bytecode download's writes and the healed-code presence checks. */
  def bytecode: EvmCodeStorage

  /** Read access to the chain: headers, genesis, stored chain weights. */
  def chainReader: BlockchainReader

  /** Write access to the chain: the pivot header and block, its chain weight. */
  def chainWriter: BlockchainWriter

  /** Builds the `StateValidator` for a trie store (test seam; production: `new StateValidator(_)`). */
  def validatorFactory: MptStorage => StateValidator

  /** This capability's durability policy (FR-045). */
  def durability: StateIngest.Durability

  /** The hash-keyed trie store for `pivot` (`stateTries.getBackingStorage`), which SNAP no longer writes: only the
    * state validation walk is built over it, and no route reaches that walk (`StateValidationModule`). Spec 018 C8b
    * (T281) removes it. Each call may return a new `MptStorage`, so the core's per-pivot cache
    * (`getOrCreateMptStorage`) is its only caller; never call it per use.
    */
  def trieStore(pivot: BigInt): MptStorage

  /** SNAP download progress and resume cursors (namespace `p`): the core's `snapProgressStorage`. */
  def snapProgress: SnapSyncProgressStorage

  /** Storage-task completion markers: the core's `storageDoneStorage`. A by-name parameter of `apply`, because the core
    * builds that store after this capability; each read returns the core's one instance.
    */
  def storageDone: SnapStorageDoneStorage

  /** The frontier-rebuild BFS queue (namespace `BfsQueueNamespace`): `HealingOrchestrator`'s `bfsQueueStorageOpt`. A
    * by-name parameter of `apply`, fed by that lazy val, so each read returns its one instance, built on the first
    * read.
    */
  def bfsQueue: Option[BfsQueueStorage]

  /** The writes SNAP runs off its actors' threads, counted for the controller that waits on them before it answers a
    * pause (spec 023 S5b-1): the controller's own in production, an unwatched one in a fixture that stands in for it.
    */
  def writes: OffActorWrites

private[sync] object StateIngest:

  /** Durability policies for ingest writes (FR-045). `Default` is today's behaviour: the WAL on for every write, plain
    * commits for ingest writes, and the completion flags in one synced commit. A relaxed policy is T056's.
    */
  enum Durability:
    case Default

  /** The production capability over the controller's stores. */
  def apply(
      appState: AppStateStorage,
      stateTries: StateStorage,
      flatSlots: FlatSlotStorage,
      pathNodes: Option[PathNodeStorage],
      bytecode: EvmCodeStorage,
      chainReader: BlockchainReader,
      chainWriter: BlockchainWriter,
      validatorFactory: MptStorage => StateValidator,
      durability: Durability,
      snapProgress: SnapSyncProgressStorage,
      storageDoneStorage: => SnapStorageDoneStorage,
      bfsQueueStorageOpt: => Option[BfsQueueStorage],
      writes: OffActorWrites
  ): StateIngest =
    new Stores(
      appState,
      stateTries,
      flatSlots,
      pathNodes,
      bytecode,
      chainReader,
      chainWriter,
      validatorFactory,
      durability,
      snapProgress,
      storageDoneStorage,
      bfsQueueStorageOpt,
      writes
    )

  /** A final class of constructor `val`s and pure forwarders: the controller makes one at construction. Every member is
    * a field read, except [[trieStore]] (a call on `stateTries`) and [[storageDone]] and [[bfsQueue]] (a read of the
    * core's store through the by-name parameter). It is the only production implementation, so each call through the
    * trait has one receiver class.
    */
  final private class Stores(
      val appState: AppStateStorage,
      val stateTries: StateStorage,
      val flatSlots: FlatSlotStorage,
      val pathNodes: Option[PathNodeStorage],
      val bytecode: EvmCodeStorage,
      val chainReader: BlockchainReader,
      val chainWriter: BlockchainWriter,
      val validatorFactory: MptStorage => StateValidator,
      val durability: Durability,
      val snapProgress: SnapSyncProgressStorage,
      storageDoneStorage: => SnapStorageDoneStorage,
      bfsQueueStorageOpt: => Option[BfsQueueStorage],
      override val writes: OffActorWrites
  ) extends StateIngest:
    def trieStore(pivot: BigInt): MptStorage = stateTries.getBackingStorage(pivot)
    def storageDone: SnapStorageDoneStorage = storageDoneStorage
    def bfsQueue: Option[BfsQueueStorage] = bfsQueueStorageOpt
