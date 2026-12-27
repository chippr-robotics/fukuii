package com.chipprbots.ethereum.blockchain.sync.snap.actors

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.collection.mutable.HashMap
import scala.collection.mutable.Queue
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.blockchain.sync.snap.*
import com.chipprbots.ethereum.blockchain.sync.snap.actors.storage.*
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedRecorder
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedSweep
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedTaskFile
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.storage.ExcludedAccount
import com.chipprbots.ethereum.db.storage.ExcludedReason
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.p2p.messages.SNAP.*
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

// The call-site map for the snap-split verify adoption mode (spec 016 T067, C-S2): the dropped parameter and the
// StateIngest member that replaces it. `snapProgressStorage` (the
// per-spawn cursor store) stays an explicit parameter: a session value, not a capability (the named FR-042 exception, user
// decisions 2026-10-13).
// adopt-map: pathNodeStorage -> pathNodes
// `flatSlotStorage` (C-S3, T068) maps to `flatSlots` by the capability's own map entry in StateIngest.scala.

/** StorageRangeCoordinator manages storage range download workers and orchestrates the storage sync phase.
  *
  * Downloads storage ranges for contract accounts in parallel, verifies storage proofs, and stores storage slots
  * locally. Uses adaptive per-peer tuning for response size, batch size, and stateless peer detection to maximize
  * throughput within snap/1 protocol limits.
  *
  * @param initialStateRoot
  *   State root hash
  * @param networkPeerManager
  *   Network manager
  * @param requestTracker
  *   Request tracker
  * @param maxAccountsPerBatch
  *   Max accounts per batch
  * @param maxInFlightRequests
  *   Max concurrent in-flight requests
  * @param requestTimeout
  *   Timeout for individual requests
  * @param snapSyncController
  *   Parent controller
  */
private[actors] class StorageRangeCoordinatorImpl(
    val context: ActorContext[StorageRangeCoordinator.Command],
    timers: TimerScheduler[StorageRangeCoordinator.Command],
    initialStateRoot: ByteString,
    val networkPeerManager: org.apache.pekko.actor.typed.ActorRef[NetworkPeerManagerActor.Command],
    val requestTracker: SNAPRequestTracker,
    val maxAccountsPerBatch: Int,
    val maxInFlightRequests: Int,
    val requestTimeout: FiniteDuration,
    val snapSyncController: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
    initialMaxInFlightPerPeer: Int = 5,
    val configInitialResponseBytes: Int = 1048576,
    val configMinResponseBytes: Int = 131072,
    val deferredMerkleization: Boolean = true,
    val flatBatchEntryThreshold: Int = 1000,
    flatBatchEcOverride: Option[ExecutionContext] = None,
    // Back-pressure watermarks — overridable in tests so we don't have to enqueue 100K StorageTasks
    // just to verify the pause/resume transition. Production defaults match the values quoted in
    // the design discussion.
    backpressureHighWatermark: Int = 100000,
    backpressureLowWatermark: Int = 50000,
    // Streaming storage-trie cap: how many per-account `SnapPathTrie` instances may be live at
    // once. Each holds its open right-hand spine only (its finished nodes go to `trieNodeWrites`,
    // committed after each response), so the footprint follows this, not chain size. Raise via sync.conf if the peer pool
    // can justify a larger working set; lower if running with smaller `-Xmx`.
    val maxConcurrentStorageAccounts: Int = 256,
    val snapProgressStorage: Option[SnapSyncProgressStorage] = None,
    val stateIngest: StateIngest,
    // Persist a completion marker per fully-downloaded account (SnapStorageDoneStorage) so a resume re-queues only
    // unfinished storage tasks. Off by default: only SNAPSyncController's account-phase and recovery coordinators read
    // the markers back.
    recordStorageDone: Boolean = false,
    // spec 022 T033: whether what this coordinator leaves incomplete goes into the durable excluded set. Only the SNAP
    // controller's spawns: the set is read by SNAP healing, and a recovery actor runs after that (review vault F4).
    recordExcluded: Boolean = false,
    // spec 022 round 2 review B: whether a supervisor restart replaced an earlier incarnation of this coordinator. What
    // that one held is gone, so this one reads the task file back before the phase ends.
    restartedIncarnation: Boolean = false,
    // Spec 014: shared admission gate. This coordinator acknowledges received tasks and publishes its queue depth so the
    // producers can wait synchronously instead of through the mailbox-borne watermark signal. None = not wired (tests).
    val intakeBudget: Option[SnapIntakeBudget] = None,
    // #1533: where StorageRanges responses are verified (see "Off-actor response processing"). Inline = everything on
    // this actor, the pre-#1533 behaviour and the default for direct construction; `apply` reads the node config.
    val processing: StorageRangeCoordinator.ProcessingSettings = StorageRangeCoordinator.ProcessingSettings.Inline,
    // Tests: run the processing jobs on this ExecutionContext instead of an owned worker pool.
    processingEcOverride: Option[ExecutionContext] = None
) extends StoragePeerDispatch
    with StorageOrderedApply
    with StorageDoneMarkers
    with StorageResponseProcessing
    with StorageRangeEnv
    with StoragePeerDispatchState
    with StorageRangeCoreApi
    with StorageOrderedApplyState
    with StorageApplyCoreApi
    with StorageDoneMarkersState
    with StorageResponseProcessingState:

  import StorageRangeCoordinator.*

  val log = context.log
  // `self` was a Classic field; under Typed it is `context.self`. Captured here so Future
  // continuations and scheduled timers reference the same value the old code expected.
  val self: org.apache.pekko.actor.typed.ActorRef[Command] = context.self

  // Mutable state root — updated in-place when the controller refreshes the pivot.
  var stateRoot: ByteString = initialStateRoot

  // Per-peer concurrency budget — dynamically adjusted by SNAPSyncController via UpdateMaxInFlightPerPeer.
  var maxInFlightPerPeer: Int = initialMaxInFlightPerPeer

  // Task management
  val tasks: Queue[StorageTask] = mutable.Queue[StorageTask]()
  // Dedup gate: (accountHash, next) uniquely identifies a pending task. Prevents duplicate
  // enqueues when concurrent timeout re-queues overlap (two timeouts for the same batch).
  val pendingTaskKeys: mutable.Set[(ByteString, ByteString)] = mutable.Set[(ByteString, ByteString)]()
  val activeTasks: mutable.Map[BigInt, (Peer, Seq[StorageTask], BigInt)] =
    mutable.Map[BigInt, (Peer, Seq[StorageTask], BigInt)]() // requestId -> (peer, tasks, requestedBytes)

  // Bookkeeping counters — replace the previously unbounded `completedTasks: ArrayBuffer[StorageTask]`
  // (which retained every completed StorageTask ref forever and contributed ~4 GB to the May 13 sepolia
  // OOM at 22M completed tasks). Only the aggregate counts are ever consumed downstream; we don't need
  // to hold the task structs themselves.
  var completedTaskCount: Long = 0L
  // Unique accounts whose full storage has been written (small-contract flat path) OR whose async
  // trie construction has finished. Incremented exactly once per account at the "no more
  // continuations expected" transition, so this is bounded by the number of contracts in the snapshot
  // rather than the number of range requests issued — replaces the previously unbounded
  // `completedAccountHashes: Set[ByteString]` and its O(N²) progress-rebuild.
  var completedAccountCount: Long = 0L

  // ========================================
  // Large-storage subtask parallelism (spec 005)
  // ========================================
  // When a contract's first SNAP response returns a continuation proof (more slots exist),
  // StorageRangeCoordinator splits the remaining slot range into N parallel subtasks.
  // Mirrors go-ethereum accountTask.SubTasks / cleanStorageTasks() (sync.go:299-330, 982-1015).
  //
  // accountSubtaskCounters: accountHash → (totalSubtasks, completedSubtasks).
  // completedAccountCount is only incremented once ALL subtasks for an account finish.
  val accountSubtaskCounters: scala.collection.mutable.Map[ByteString, (Int, Int)] =
    scala.collection.mutable.Map.empty

  // ========================================
  // Storage Queue Backpressure (#1232 follow-up — sepolia OOM)
  // ========================================
  //
  // AccountRangeCoordinator produces storage tasks as account ranges complete; if SNAP peers stop
  // serving (or simply can't keep up), this queue grew without bound — 2.8M tasks at the May 13
  // sepolia OOM. Watermarks below trigger an explicit pause/resume signal that's forwarded to
  // AccountRangeCoordinator via SNAPSyncController.
  //
  // Workers already in flight always complete; only the next-dispatch decision is gated.
  // (backpressureHighWatermark / backpressureLowWatermark live on the constructor for test override.)
  private[actors] var backpressureActive: Boolean = false

  // Global consecutive task failure counter: triggers ForceCompleteStorage when all SNAP peers
  // stop serving storage data. Resets to zero on any successful slot download.
  var consecutiveTaskFailures: Int = 0

  // Idempotency guard: ForceCompleteStorage may arrive 10× simultaneously if SNAPSyncController
  // queues multiple stagnation-check responses before the first ForceCompleted reply comes back.
  // The handler does not clear `tasks`, so all duplicates would see the same queue and log the same WARN. Execute at
  // most once per phase: a force-complete before NoMoreStorageTasks is re-armed when that arrives (spec 022 T061a
  // follow-up, forge and beacon).
  private var forceCompleteExecuted: Boolean = false

  // Peer cooldown (best-effort): used for transient errors (timeouts, verification failures).
  // This is separate from stateless peer detection — cooldowns are short and per-error-type.
  // 5 s (was 10 s) — storage shares the peer pool with the account coordinator and we
  // observed `pending=N active=0 workers-known=10 eligible=8-11` snapshots where most of
  // the eligible peers were parked here. Halving the cooldown keeps storage dispatch
  // closer to the request budget the SNAP server can actually sustain.
  val peerCooldownUntilMs: mutable.Map[String, Long] = mutable.Map[String, Long]()

  // Liveness score per peer (see SnapPeerHealth). The 5 s cooldown above handles a transient hiccup; this handles a peer
  // that never answers. A peer with `timeoutThreshold` consecutive timeouts and no success is penalised (2 min, doubling
  // to 30 min; capped at 5 min while a majority of the pool is penalised) and is skipped by normal dispatch AND by the
  // cooldown floor; once the penalty lapses it gets one request slot until it answers. A pivot refresh lifts penalties
  // but keeps levels; a disconnect keeps everything (the key is the node ID, so a reconnect does not reset it).
  val peerHealth = new com.chipprbots.ethereum.blockchain.sync.snap.SnapPeerHealth()

  // Stateless peer tracking: peers CONFIRMED unable to serve the current state root after
  // crossing the strike threshold below. When ALL known peers are stateless, request a
  // pivot refresh from the controller.
  // The previous single-failure binary mark caused the same peer-pool collapse pathology
  // we observed in AccountRangeCoordinator on sepolia 2026-05-13. Strike counting gives
  // a transient peer hiccup the same recovery path used elsewhere in the codebase.
  val statelessPeers: mutable.Set[String] = mutable.Set[String]()
  // Strike counter for empty storage-range responses. Mirror of AccountRangeCoordinator's
  // emptyResponseStrikes: a peer must miss N=5 consecutive empties (no intervening success)
  // before being marked stateless. Cleared on PivotRefreshed, PeerUnavailable, or any
  // successful (slot-bearing) response.
  //
  // Threshold raised 3 → 5 on 2026-05-14 after sepolia observation: on small peer pools
  // (3-8 peers), 3 strikes drains peers into stateless faster than pivot refreshes can
  // clear them. Result: eligible=0 windows recur every pivot cycle. Mirrors the small-pool
  // fix shape applied to account (PR-2 / #1255 cleared sticky snapless on PivotRefreshed).
  // Reference clients use 5 (Nethermind) or unlimited+throughput-tracker (Geth); 3 was
  // overly aggressive for our policy.
  val emptyResponseStrikes: mutable.Map[String, Int] = mutable.Map.empty[String, Int]
  var pivotRefreshRequested = false

  // Contract completion tracking for progress estimation.
  // totalStorageContracts counts unique contracts added via AddStorageTasks.
  // Unique completed accounts are tracked via the bounded `completedAccountCount` counter below
  // (incremented once per account at the final-response "no continuation" branch of
  // `processStorageRanges`).
  private var totalStorageContracts: Int = 0

  // Pivot refresh backoff: prevents rapid refresh loops when no peers can serve any recent root.
  // After each unproductive refresh (one that doesn't yield real slot data), the backoff interval
  // doubles from 60s up to 5 minutes. Resets to 0 when we receive actual storage slots.
  var consecutiveUnproductiveRefreshes: Int = 0

  // No-activity timeout: detects stalls caused by "ghost" peers in knownAvailablePeers
  // that disconnected without being removed and thus never get marked stateless.
  // When tasks are pending, nothing is in-flight, and no dispatch/response has occurred
  // for this duration, we treat it as all-stateless and request a pivot refresh.
  var lastDispatchOrResponseMs: Long = System.currentTimeMillis()

  // Post-pivot-refresh cooldown: after a pivot refresh, peers need time to sync to the new root.
  // Dispatching immediately causes all peers to return empty → marked stateless → another pivot
  // refresh → infinite tight loop. This cooldown prevents ALL dispatch paths (tryRedispatchPendingTasks,
  // StoragePeerAvailable, StorageCheckCompletion) from sending requests until peers have had time.
  var postRefreshCooldownUntilMs: Long = 0
  // 5 s (was 10 s) post-pivot cooldown. With ~22 pivot refreshes per long sync, every
  // second here is `22 ×` lost throughput. The fresh pivot is typically only ~30 blocks
  // newer than the previous one; peers that served the old root almost always serve the
  // new one within a couple of seconds. 5 s is enough to avoid the tight "empty →
  // mark-stateless → refresh" loop without burning aggregate sync time.
  private val postRefreshCooldownMs: Long = 5000L

  // Per-peer adaptive batch size: tracks which peers support multi-account batching.
  // Starts at maxAccountsPerBatch, ratchets down on empty batched responses, scales back up
  // on successful packed responses. This allows recovery from transient issues rather than
  // permanently degrading to batch=1 for the lifetime of the sync.
  val peerBatchSize: mutable.Map[String, Int] = mutable.Map.empty[String, Int]
  val peerBatchSuccessStreak: mutable.Map[String, Int] = mutable.Map.empty[String, Int]

  // Track last known available peers so we can re-dispatch after task failures
  // without waiting for the next StoragePeerAvailable message.
  val knownAvailablePeers: mutable.Set[Peer] = mutable.Set[Peer]()

  // Per-task empty-response tracking.
  // Some peers legitimately return empty slotSets+proofs in cases we can't easily distinguish
  // from "can't serve this state". If we keep re-queuing forever, sync can livelock.
  // Track empty responses per (accountHash,next,last) and skip after a small threshold.
  val emptyResponsesByTask: HashMap[StorageTaskKey, Int] = mutable.HashMap.empty[StorageTaskKey, Int]

  // Platåberget soak v6 (2026-09-28): an account whose account-range record was fetched at an
  // OLDER pivot carries a stale `storageRoot` — no peer, however honest, can ever produce a
  // complete-range proof that verifies against it, because the account's REAL storage root (at the
  // CURRENT state root we're syncing) has moved. Before this guard, `processServedTasks`'s
  // verification-failure branch re-queued such a task unconditionally, forever: soak evidence
  // showed ~1245 identical "Processing storage ranges for 18 accounts" responses over 25+ minutes,
  // the same handful of accounts (by account-hash prefix) re-failing every cycle with
  // "complete-range hash mismatch" / "root node missing from proof", while `pending` oscillated
  // between 1 and 33 without ever draining — a livelock in the storage phase's tail, masked from
  // the (slot-count-based) stagnation watchdog because OTHER, unrelated accounts kept completing
  // and resetting its clock (see SNAPSyncController's ProgressStorageSlotsSynced handler).
  //
  // Tracks, per account, EACH occurrence of one of these two specific "stale local expectation"
  // diagnostic signatures, together with which peer served it and which state root was in effect.
  // After `maxStaleRootFailuresPerAccount` (3) such failures, if they collectively came from at
  // least 2 distinct peers OR spanned at least 2 distinct roots (evidence the failure tracks the
  // ACCOUNT, not one peer or one transient root), the account is dropped to healing — see
  // `giveUpOnAccountForHealing`. K=3 mirrors the order of magnitude of the existing
  // maxEmptyResponsesPerTask precedent (5) but is slightly stricter: this diagnostic signature is
  // MORE likely to be a persistent, unrecoverable-by-retry condition (a stale local pointer) than a
  // transient "peer had nothing to say this time", so bounding the retry storm sooner is
  // appropriate — each attempt is cheap to allow (never rules out a genuine transient blip on the
  // first or second try), but unbounded retries of an unrecoverable condition are not: the soak's
  // handful of stuck accounts alone produced over a thousand pointless round trips.
  //
  // A response matching this signature is explicitly NOT evidence of PEER fault — the peer may be
  // serving entirely correct, current data; our own expectation is what's wrong — so (unlike the
  // generic verification-failure branch) neither recordPeerCooldown nor adjustResponseBytesOnFailure
  // is called for it.
  val staleRootFailuresByAccount: mutable.Map[ByteString, Vector[StaleRootFailure]] = mutable.Map.empty

  /** Accounts given up on for healing (see `giveUpOnAccountForHealing`). Tasks for these are ignored wherever they
    * resurface (late responses, timeout/peer-loss re-queues).
    */
  val abandonedAccounts: mutable.Set[ByteString] = mutable.Set.empty

  /** Cumulative count of stale-local-root verification failures observed (never reset on give-up). Reported to the
    * controller so its tail-livelock backstop can require repeated verification failures as evidence, rather than
    * inferring a stall from queue depth alone.
    */
  var staleRootFailureEvents: Long = 0L

  /** The accounts whose storage root is being asked for again, with their parked ranges: open work like `tasks`. */
  val rootRefresh: StorageRootRefresh = new StorageRootRefresh

  // Sentinel: when true, no more AddStorageTasks will arrive (all accounts downloaded).
  // Completion is only reported after this is set AND pending+active tasks drain.
  // Geth-aligned: coordinators run from start, tasks arrive inline during account download.
  var noMoreTasksExpected: Boolean = false

  // Statistics
  var slotsDownloaded: Long = 0
  var bytesDownloaded: Long = 0
  private val startTime = System.currentTimeMillis()

  val peerResponseBytesTarget: mutable.Map[String, BigInt] = mutable.Map.empty[String, BigInt]

  // ========================================
  // Streaming storage-trie construction (replaces the legacy two-phase Phase 1 slot buffer)
  // ========================================
  //
  // Per-account `SnapPathTrie` instances stream verified slots straight into a bounded
  // stack-trie. Emitted nodes go to `trieNodeWrites`, which is committed as one batch after
  // each applied response, so a contract with millions of slots never holds more than one
  // response's nodes in heap. When the account's full storage range has been served,
  // `commit()` finalises the right boundary and returns the trie root. Aborted accounts
  // (pivot refresh, max-empty skip, force-complete) call `reset()`, which deletes the stubs of
  // the open right boundary; the complete nodes below stay at their positions, and healing
  // verifies them there.
  //
  // Memory follows `maxConcurrentStorageAccounts`, **regardless of chain size**. Replaces the pre-PR pattern where per-account
  // `ArrayBuffer[(slotHash, slotValue)]` grew proportional to contract size and total
  // concurrent-contract count, OOM'ing ETC mainnet at ~12M accounts on -Xmx3g.

  /** Per-account streaming storage trie. Populated incrementally as verified slots arrive, committed on the final
    * response (no continuation), reset on abort. Bounded by `maxConcurrentStorageAccounts` via the dispatch gate in
    * `requestNextRanges`.
    */
  val pendingAccountTries: mutable.Map[ByteString, SnapTrie] = mutable.Map.empty

  // ========================================
  // Range-ascending ordering gate for parallel storage subtasks
  // ========================================
  //
  // A large-storage account is split into `storageConcurrency` (16) parallel StorageTask
  // subtasks, each covering a disjoint, range-ascending slice of the account's key space
  // (see StorageTask.createSubTasks, called from the `needsContinuation` branch below). Each
  // subtask is dispatched independently to whichever peer becomes available — requestNextRanges'
  // `acceptsNewAccount` explicitly allows unlimited concurrent dispatch for an account already in
  // `pendingAccountTries`. Nothing about dispatch order or peer response latency guarantees
  // sibling responses are PROCESSED back in range order: a peer serving a higher sub-range can
  // answer before a peer serving a lower one.
  //
  // But every account streams into ONE shared StackTrie (`pendingAccountTries`, keyed only by
  // accountHash) whose `update` requires strictly-ascending inserts across the FULL key space, not
  // just within one response (StackTrie.scala:66). Applying an out-of-order chunk directly trips
  // that `require` and aborts the actor — see StorageRangeCoordinatorImpl crash history, "StackTrie
  // keys must be strictly ascending".
  //
  // `storageTrieCursor` tracks, per account, the exact `next` value the trie is currently willing
  // to accept — advanced ONLY by `applyReadyStorageChunk`, and always set EXPLICITLY at the moment
  // a chunk/continuation is created (never inferred from "whichever chunk happens to arrive
  // first", which would be just as racy as the bug this replaces). A chunk whose `task.next`
  // doesn't match is buffered in `pendingOrderedChunks` (ordered by range start) rather than
  // applied, and is drained once every earlier chunk has landed.
  //
  // Memory bound: buffering holds already-verified slot data, never partially-applied trie state.
  // At most `storageConcurrency` (16) chunk responses can be buffered per account, each capped by
  // the peer's response-bytes target (<=2MiB) — a few tens of MiB worst case for a single
  // in-progress large account, bounded further by `maxConcurrentStorageAccounts`. The payload lives in this
  // chunk's `accountSlots`/`proof` only: `StorageTask` carries no slot/proof data, so a re-queued task is
  // just its range and cannot retain a response.
  val storageTrieCursor: mutable.Map[ByteString, ByteString] = mutable.Map.empty
  val pendingOrderedChunks: mutable.Map[ByteString, mutable.TreeMap[ByteString, ReadyStorageChunk]] =
    mutable.Map.empty
  val zeroSlotHash: ByteString = ByteString(Array.fill(32)(0.toByte))

  // Tracks, per account, the (key, value) of the LAST slot actually inserted into that account's
  // trie — a different thing from `storageTrieCursor` (which tracks the next CHUNK-RANGE boundary,
  // not individual slot keys). SNAP/1's `startingHash` origin is documented as inclusive, and
  // go-ethereum's own genTrie/stacktrie boundary handling anticipates exactly this: a continuation
  // or sub-range response whose FIRST key duplicates the last key this account's trie already has.
  // Used by applyReadyStorageChunk to drop an exact (key, value) repeat silently (idempotent
  // re-serve) rather than let it reach StackTrie.update's ascending-order `require`, while a
  // DIFFERENT value under the same already-applied key rejects the whole response instead of
  // silently accepting inconsistent peer data.
  val lastAppliedSlot: mutable.Map[ByteString, (ByteString, ByteString)] = mutable.Map.empty

  // ========================================
  // Aggregated flat-slot writes (small-contract path)
  // ========================================
  //
  // ~95% of ETC contracts hit the small-contract path. Doing a synchronous
  // RocksDB commit per contract on the actor mailbox produces a commit storm
  // and starves the coordinator's other work. Instead, accumulate completed
  // small contracts here and flush them off-thread in batches.
  //
  // Stale flushes after a pivot refresh are tagged with the state root they
  // were aggregated under and dropped at the completion-message handler — the
  // data is still written (writes are idempotent and any account that
  // legitimately needs different slot values at a later root will be re-fetched
  // and overwrite), the bookkeeping just doesn't double-count.

  /** Pending (accountHash, sortedSlots) pairs awaiting flush. Package-private for unit tests. */
  val pendingFlatBatchAccounts: ArrayBuffer[(ByteString, Seq[(ByteString, ByteString)])] =
    mutable.ArrayBuffer.empty[(ByteString, Seq[(ByteString, ByteString)])]

  /** Total slot entries currently buffered in `pendingFlatBatchAccounts`. Package-private for unit tests. */
  var pendingFlatBatchEntries: Int = 0

  /** Number of in-flight async flat-batch flushes — used to gate completion. Package-private for unit tests. */
  var inFlightFlatBatches: Int = 0

  // ── Storage-task completion markers (a resume skips finished tasks; see SnapStorageDoneStorage) ──
  //
  // Crash-consistency rule: a marker may only become durable after every byte of the account's data.
  //   - Trie nodes: written synchronously on this thread before the marker is staged (`commitAccountTrie`).
  //   - Flat slots: every flat batch gets a sequence number. When the marker is staged, the account's slots are in
  //     batches <= `flatBatchSeq` (already submitted) or still in `pendingFlatBatchAccounts`, which the NEXT batch
  //     (`flatBatchSeq + 1`) carries. The marker records that number as `lastSlotBatch` and may ride in batch `b` only
  //     if every batch <= lastSlotBatch has committed, or `b` IS lastSlotBatch (same atomic WriteBatch) and every
  //     earlier one has. This holds however many threads the writer dispatcher has, and a marker never waits on
  //     batches submitted after it (no starvation under sustained load).
  // A batch that fails disables markers for the rest of this coordinator's life: its slots are lost and any staged
  // account could have had a chunk in it. Losing a staged marker (crash before its batch commits) only means the task
  // is downloaded again after a restart — today's behaviour.
  val storageDoneStorage: Option[SnapStorageDoneStorage] =
    Option.when(recordStorageDone)(new SnapStorageDoneStorage(stateIngest.flatSlots.dataSource))

  val excludedRecorder: ExcludedRecorder = new ExcludedRecorder(stateIngest.snapProgress, recordExcluded, log)

  /** Fully-downloaded `(accountHash, storageRoot, lastSlotBatch)` whose marker is not written yet. Package-private for
    * tests.
    */
  val pendingDoneMarkers: ArrayBuffer[(ByteString, ByteString, Long)] =
    mutable.ArrayBuffer.empty[(ByteString, ByteString, Long)]

  /** Set once a flat batch failed: this coordinator writes no further markers. Package-private for tests. */
  var doneMarkersDisabled: Boolean = false

  /** Sequence number of the last submitted flat batch (1-based). */
  var flatBatchSeq: Long = 0L

  val flatBatchesDoneAhead: mutable.Set[Long] = mutable.Set.empty[Long]

  /** Dedicated dispatcher for flat-batch RocksDB commits. Tests can inject their own ExecutionContext to keep timing
    * deterministic; production looks up `storage-writer-dispatcher` from the actor system.
    */
  val flatBatchEc: ExecutionContext =
    flatBatchEcOverride.getOrElse(context.system.classicSystem.dispatchers.lookup("storage-writer-dispatcher"))

  // ========================================
  // Off-actor response processing (#1533)
  // ========================================
  //
  // Sepolia 2026-10-09/10 (Path scheme, v0.9.17 and v0.9.24-sepolia.1): one 128-account / ~1 MiB StorageRanges response
  // held this actor for 20-95 s, so replies queued behind it and storage throughput was capped by this one thread.
  // Costs paid here per response before this change:
  //   1. every emitted storage-trie node was its own RocksDB write (`PathNodeStorage.writeStorageNode`: one WriteBatch,
  //      the DataSource write lock and a WAL append per node; the node's RocksDB LOG shows 64M writes for 102M keys).
  //      The nodes are now buffered in `trieNodeWrites` and committed as one batch per response — same keys, values and
  //      order, so the database ends up byte-identical.
  //   2. proof verification (`MerkleProofVerifier`); for a whole account that means building and hashing its trie.
  //   3. `slots(i)` on the RLP decoder's `immutable.Queue` was O(i), so the ascending-order checks in the tracker and
  //      the verifier were O(n^2) per account. `handleResponse` now indexes the response once (Vector), and the decoder
  //      itself builds Vectors since #1675.
  // (2) — and, for an account served whole in one response, building its trie nodes — runs on `processingEc`
  // (go-ethereum hashes storage tries off its sync loop too). The job is a pure function of the response; its result
  // comes back as `StorageResponseProcessed`. Everything that reads or writes coordinator state, and every RocksDB
  // write, still runs on this actor, in arrival order: `pendingResponses` is applied strictly from its head, so a job
  // that finishes early waits for the responses before it, and the ordering gate sees chunks in the same order as
  // before. A reply completes its request on arrival (`handleResponse`), so it is never timed out (#1531) while its job
  // runs. Responses received but not yet applied hold their slot in the in-flight budget (`dispatchIfPossible`), which
  // bounds their memory to `maxInFlightRequests` responses (and `processing.maxPendingBytes`). A pivot refresh or a
  // force-complete starts a new `processingGeneration`: unapplied responses are re-queued (refresh) or abandoned
  // (force-complete), and results of the old generation are dropped — nothing is written for a superseded root.

  /** Responses in arrival order, applied from the head only. Package-private for tests. */
  val pendingResponses: Queue[PendingResponse] = mutable.Queue.empty[PendingResponse]
  var pendingResponseBytes: Long = 0L
  var runningProcessingJobs: Int = 0
  var processingGeneration: Long = 0L

  /** Owned worker pool (daemon threads, idle threads exit); shut down with the actor. None in inline mode or tests. */
  val processingPool: Option[java.util.concurrent.ThreadPoolExecutor] =
    Option.when(processing.offActor && processingEcOverride.isEmpty)(newProcessingPool(processing.threads))

  val processingEc: ExecutionContext =
    processingEcOverride
      .orElse(processingPool.map(pool => ExecutionContext.fromExecutorService(pool)))
      .getOrElse(ExecutionContext.parasitic)

  /** Storage-trie node writes not yet committed; see flushTrieNodeWrites. */
  val trieNodeWrites: ArrayBuffer[DataUpdate] = mutable.ArrayBuffer.empty[DataUpdate]

  // Per-applied-response timings for the [STORAGE-PERF] line.
  var trieWriteNanos: Long = 0L

  /** Emit a StorageQueuePressure transition if the pending-task queue depth has just crossed a watermark. Called after
    * every enqueue and dequeue. Forwarded to AccountRangeCoordinator via SNAPSyncController so account workers stop
    * producing new storage tasks during back-pressure.
    */
  private def notifyBackpressureIfChanged(): Unit =
    val pending = tasks.size
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageQueueDepth(pending.toLong)
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageInFlightRequests(activeTasks.size)
    intakeBudget.foreach { budget =>
      budget.storageQueueDepth(pending.toLong)
      budget.publishMetrics()
    }
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageActivePeers(
      (knownAvailablePeers.size - statelessPeers.size).max(0)
    )
    if !backpressureActive && pending >= backpressureHighWatermark then
      backpressureActive = true
      com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageBackpressure(true)
      log.info(
        s"Storage queue back-pressure ENGAGED at $pending pending tasks (high-water=$backpressureHighWatermark). " +
          s"Signalling AccountRangeCoordinator to pause dispatch."
      )
      snapSyncController ! SNAPSyncController.StorageBackpressureChanged(paused = true)
    else if backpressureActive && pending <= backpressureLowWatermark then
      backpressureActive = false
      com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageBackpressure(false)
      log.info(
        s"Storage queue back-pressure RELEASED at $pending pending tasks (low-water=$backpressureLowWatermark). " +
          s"Signalling AccountRangeCoordinator to resume dispatch."
      )
      snapSyncController ! SNAPSyncController.StorageBackpressureChanged(paused = false)

  /** Discard any in-memory streaming tries and flush the tail of accumulated flat-slot writes when the actor stops.
    * Formerly `postStop`; now invoked from the `PostStop` signal handler in `active()`.
    */
  private def onPostStop(): Unit =
    excludedRecorder.flush(): Unit // only a decision whose write has been failing is left
    taskFileSweep.cancel()
    // The tracker's timers outlive this actor; cancel ours so none fires for a stopped coordinator.
    activeTasks.keys.foreach(requestTracker.cancelRequest)
    rootRefresh.clear().foreach(requestTracker.cancelRequest)
    // Discard any in-memory streaming tries — already-flushed nodes stay on disk
    // (content-addressed; healing reconciles).
    if pendingAccountTries.nonEmpty then
      log.info(s"postStop: discarding ${pendingAccountTries.size} in-flight per-account storage tries")
      pendingAccountTries.values.foreach(_.reset())
      pendingAccountTries.clear()
      com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStoragePendingTries(0L)
    // Ordering-gate state (cursors, last-applied-slot markers, buffered out-of-order chunks) is
    // discarded along with the tries above — the actor is stopping, so there is nothing left to
    // drain or re-queue into.
    storageTrieCursor.clear()
    lastAppliedSlot.clear()
    pendingOrderedChunks.clear()
    staleRootFailuresByAccount.clear()
    abandonedAccounts.clear()
    // Responses not yet applied are dropped like the in-flight requests; a job still running finishes on its worker and
    // its result goes nowhere. Then the right-boundary deletes of the tries reset above are written.
    val droppedResponses = abandonPendingResponses()
    if droppedResponses.nonEmpty then
      log.info(s"postStop: dropping ${droppedResponses.size} unapplied storage response(s)")
    // The pool goes down even if the final node flush throws (#1549).
    try flushTrieNodeWrites()
    finally shutdownProcessingPool()
    // If the node flush above throws, the best-effort flat-slot flush below is skipped on purpose (fail loudly).
    // Best-effort: flush any tail of accumulated flat-slot entries synchronously here so we
    // don't lose data when the actor terminates (force-complete, restart).
    // This synchronous commit is the next batch in sequence; the same rule picks which staged markers may ride in it
    // (an async batch still in flight blocks the markers whose slots it carries). The rest are dropped: re-downloaded.
    val stopBatchSeq = flatBatchSeq + 1
    val doneMarkers = takeDoneMarkersFor(stopBatchSeq)
    flatBatchSeq = stopBatchSeq
    pendingDoneMarkers.clear()
    if pendingFlatBatchAccounts.nonEmpty || doneMarkers.nonEmpty then
      try
        var combined: DataSourceBatchUpdate = stateIngest.flatSlots.emptyBatchUpdate
        pendingFlatBatchAccounts.foreach { case (accountHash, slots) =>
          combined = combined.and(stateIngest.flatSlots.putSlotsBatch(accountHash, slots))
        }
        if doneMarkers.nonEmpty then storageDoneStorage.foreach(d => combined = combined.and(d.markDone(doneMarkers)))
        combined.commit()
        log.info(
          s"postStop: flushed final ${pendingFlatBatchEntries} flat slot entries, ${doneMarkers.size} completion markers"
        )
      catch
        case e: Exception =>
          log.error(s"postStop: failed to flush final flat batch: ${e.getMessage}")
      pendingFlatBatchAccounts.clear()
      pendingFlatBatchEntries = 0

  // Storage management.
  // MerkleProofVerifier is constructed inline per response (see verifyStorageRange call).
  // It was previously cached per storage root in a mutable.Map cleared only on pivot
  // refresh — but the verifier holds just a 32-byte root + Logger, so the cache saved
  // nothing and leaked one entry per distinct contract storage root (~0.3–0.5GiB of dead
  // heap at ETC's 13M+ contracts). Inline construction makes the heap O(in-flight), not
  // O(contracts-seen-since-last-pivot).

  // preStart equivalent: log and schedule the recurring liveness pulse. Called once by the behavior
  // factory. The Typed `startTimerWithFixedDelay` replaces the Classic Cancellable; it auto-cancels
  // when the behavior stops. The old Classic `supervisorStrategy` is dropped — SRC spawns no child
  // workers (it dispatches requests directly to networkPeerManager), so it supervised nothing.
  def start(): Behavior[Command] =
    log.info(s"StorageRangeCoordinator starting (concurrency=$maxInFlightRequests, batchSize=$maxAccountsPerBatch)")
    // Periodic liveness: re-evaluate dispatch and pivot refresh even when no events flow.
    // Without this, ghost peers cause a silent stall with no incoming messages to trigger re-evaluation.
    timers.startTimerWithFixedDelay(StorageCheckCompletion, 30.seconds)
    // Bounds how long a completion marker waits for a batch to ride in while slots trickle in below the threshold.
    if recordStorageDone then timers.startTimerWithFixedDelay(FlushStorageDoneMarkers, DoneMarkerFlushInterval)
    // A new (or supervisor-restarted) instance starts with an empty queue: drop the previous instance's counts.
    intakeBudget.foreach(_.attachStorageConsumer())
    active()

  def active(): Behavior[Command] = Behaviors
    .receiveMessage[Command] { msg =>
      val next = handleCommand(msg)
      // Nothing buffered for RocksDB outlives the message that produced it. A decision first: it explains the writes.
      excludedRecorder.flushThrottled(): Unit
      flushTrieNodeWrites()
      next
    }
    .receiveSignal {
      case (_, org.apache.pekko.actor.typed.PostStop) =>
        // Formerly `postStop`: the recurring liveness timer auto-cancels with the behavior.
        onPostStop()
        Behaviors.same
      case (_, org.apache.pekko.actor.typed.PreRestart) =>
        // spec 022 review hunter C1: the restart empties every collection below, and nothing downloads these again. Best
        // effort: the write may be why this is restarting, and the next incarnation reads what it loses from the task file.
        stageUndecidedAccounts()
        excludedRecorder.flush(): Unit
        // The open tries are not reset: what is on disk of each is children without a parent yet (`dropEarlierRows`).
        taskFileSweep.cancel()
        // A supervisor restart builds a new instance (and pool); this one's workers must not linger.
        shutdownProcessingPool()
        Behaviors.same
    }

  /** spec 022 T033: every account in memory whose storage is not complete: queued, in flight, answered but not applied,
    * parked until its storage root is known, waiting in the ordering gate, or with a partial trie and no task left.
    */
  private def stageUndecidedAccounts(): Unit =
    val entries = mutable.LinkedHashMap.empty[ByteString, ExcludedAccount]
    def abandon(task: StorageTask): Unit =
      entries(task.accountHash) =
        ExcludedAccount(task.accountHash, ExcludedReason.StorageAbandoned, claimedStorageRoot = task.storageRoot)
    tasks.foreach(abandon)
    activeTasks.values.foreach { case (_, batch, _) => batch.foreach(abandon) }
    pendingResponses.foreach(_.tasks.foreach(abandon))
    rootRefresh.ranges.foreach(abandon)
    pendingOrderedChunks.values.foreach(_.values.foreach(chunk => abandon(chunk.task)))
    pendingAccountTries.keysIterator
      .filterNot(entries.contains)
      .foreach(account => entries(account) = ExcludedAccount(account, ExcludedReason.StorageAbandoned))
    excludedRecorder.stage(entries.values)

  /** spec 022 T033, at a force-complete: every account whose storage is left incomplete goes into the durable excluded
    * set before anything is dropped. False when the write failed: nothing is dropped and nothing is reported (a
    * force-complete that reported without its record could never be told from a clean one), and it tries again.
    */
  private def recordAbandonedAtForceComplete(): Boolean =
    stageUndecidedAccounts()
    val recorded = excludedRecorder.flush()
    if !recorded then
      log.error(
        "[STORAGE-FORCE-COMPLETE] Could not record the accounts it would abandon — not force-completing; trying again " +
          "shortly"
      )
      timers.startSingleTimer(ForceCompleteStorage, ForceCompleteRetryDelay)
    recorded

  // spec 022 review hunter C1: the task file's part of ending the phase, once per incarnation.
  private val taskFileSweep = new ExcludedSweep
  private var taskFileSwept: Boolean = false
  private var forceCompleteWanted: Boolean = false
  private var taskFilePointerWaitOver: Boolean = false

  private def lostTrack(reason: String): Boolean = HealInvariant.lostTrack(stateIngest.appState, reason, log)

  /** The task file and the entries it was recorded as holding, if it was. */
  private def taskFile: Option[(java.nio.file.Path, Option[Long])] =
    try
      val appState = stateIngest.appState
      appState
        .getSnapSyncStorageFilePath()
        .filter(_.nonEmpty)
        .map(path => (java.nio.file.Paths.get(path), appState.getSnapSyncStorageFileCount()))
    catch
      case scala.util.control.NonFatal(e) =>
        log.error("[STORAGE-FORCE-COMPLETE] Could not read where the task file is; going on without it", e)
        None

  /** Start reading the task file back into the excluded set (`ExcludedTaskFile`), off this actor, on the one thread of
    * `storage-writer-dispatcher`: its end sends `TaskFileSwept`, and that brings back whatever was waiting. False when
    * it cannot run:
    *   - no file, or no done markers (without which the file would name every account), after a restart: the run has
    *     lost track (spec 022 T050a), and what the restart lost is left to the walk and the scan. (No done markers is a
    *     coordinator the controller did not spawn.) True, as if a sweep ran, when that could not be written: the phase
    *     does not end over it, and the next check or force-complete comes back here;
    *   - either of those on a coordinator that has not restarted: its own force-complete during the account phase
    *     (peers not serving storage), which has no file yet. It holds all it was given, and has recorded it. Nothing is
    *     lost, so the marker stays. Said at WARN.
    */
  private def startTaskFileSweep(): Boolean =
    (storageDoneStorage, taskFile) match
      case (Some(done), Some((file, expected))) =>
        val record = excludedRecorder.recordNow
        val selfRef = self
        val token = taskFileSweep.start(flatBatchEc, stateIngest.writes)(work =>
          ExcludedTaskFile.recordUnfinished(file, expected, done, record, work.cancelled, chunkDone = work.chunkDone)
        )((t, outcome) => selfRef ! TaskFileSwept(t, outcome))
        timers.startSingleTimer(TaskFileSweepTimedOut(token), ExcludedSweep.NoChunkLimit)
        true
      case (done, _) if !restartedIncarnation =>
        log.warn(
          s"[STORAGE-FORCE-COMPLETE] Not reading the task file back (${
              if done.isEmpty then "no done markers" else "no task file"
            }): what this coordinator does not hold in memory has no entry in the excluded set"
        )
        taskFileSwept = true
        false
      case (done, _) =>
        val recorded = lostTrack(
          s"a restarted storage coordinator has ${
              if done.isEmpty then "no done markers to read a task file against" else "no task file to read back"
            }: " +
            "what it does not hold in memory has no entry in the excluded set"
        )
        taskFileSwept = recorded
        !recorded

  private def onTaskFileSwept(outcome: ExcludedTaskFile.Outcome): Unit =
    val resume = if forceCompleteWanted then ForceCompleteStorage else StorageCheckCompletion
    outcome match
      case ExcludedTaskFile.Outcome.Recorded(accounts) =>
        taskFileSwept = true
        log.info(
          s"[STORAGE-FORCE-COMPLETE] Recorded $accounts unfinished account(s) from the task file (${taskFileSweep.lastRun})"
        )
        self ! resume
      case ExcludedTaskFile.Outcome.Unreadable(cause) =>
        // spec 022 T050a: what a restart lost has no entry, so the run has lost track, and the walk stays for it. A failed
        // write goes round again, as a store failure does below.
        log.error("[STORAGE-FORCE-COMPLETE] Could not read the task file; going on with what is in memory", cause)
        if lostTrack(s"the task file could not be read: $cause") then
          taskFileSwept = true
          self ! resume
        else if forceCompleteWanted then timers.startSingleTimer(ForceCompleteStorage, ForceCompleteRetryDelay)
      case ExcludedTaskFile.Outcome.StoreFailed(cause) =>
        log.error("[STORAGE-FORCE-COMPLETE] Could not record the task file's accounts; trying again shortly", cause)
        // At a clean end the periodic check comes back here. Not a timer of its own: that key is the periodic check's.
        if forceCompleteWanted then timers.startSingleTimer(ForceCompleteStorage, ForceCompleteRetryDelay)
      case ExcludedTaskFile.Outcome.Cancelled => ()

  /** The phase's clean end. The controller wipes the done markers on it, so a restarted incarnation, which does not
    * know what the one before it held, reads the task file first (round 2 review B). The file's pointer is persisted
    * just after the account phase's end reaches this actor, so that is worth a short wait, by the clock
    * (`PointerWaitLimit`): what checks here comes in bursts. A healthy run pays nothing.
    */
  private def endPhaseCleanly(): Unit =
    val sweepDue = restartedIncarnation && recordExcluded && !taskFileSwept
    if taskFileSweep.running then ()
    else if sweepDue && storageDoneStorage.isDefined && taskFile.isEmpty && !taskFilePointerWaitOver then
      if !timers.isTimerActive(TaskFilePointerWaitOver) then
        timers.startSingleTimer(TaskFilePointerWaitOver, ExcludedSweep.PointerWaitLimit)
        log.info("Storage phase drained after a restart: waiting for the task file's pointer before it ends")
    else if sweepDue && startTaskFileSweep() then ()
    else
      log.debug("Storage range sync complete!")
      snapSyncController ! SNAPSyncController.StorageRangeSyncComplete

  private def handleCommand(msg: Command): Behavior[Command] =
    msg match
      case StartStorageRangeSync(root) =>
        log.info(s"Starting storage range sync for state root ${root.take(8).toHex}")

        Behaviors.same

      case AddStorageTasks(storageTasks) =>
        tasks.enqueueAll(storageTasks)
        intakeBudget.foreach(_.storageReceived(storageTasks.size, tasks.size.toLong))
        totalStorageContracts += storageTasks.map(_.accountHash).distinct.size
        log.info(
          s"Added ${storageTasks.size} storage tasks to queue (total pending: ${tasks.size}, contracts: $totalStorageContracts)"
        )
        // Account-range completion is the only path that can grow the queue faster than dispatch.
        // Check watermarks immediately so the AccountRangeCoordinator pause signal goes out before
        // the next account-range batch lands.
        notifyBackpressureIfChanged()
        Behaviors.same

      case AddStorageTask(task) =>
        tasks.enqueue(task)
        log.debug(s"Added storage task for account ${task.accountString} to queue")
        Behaviors.same

      case StoragePeerAvailable(peer) =>
        // Evict stale entry for same physical node (reconnection creates new PeerId).
        // Only clear stateless marking for peers that actually reconnected with a NEW ID.
        // If the same peer is re-reported (same id), preserve its stateless marking —
        // otherwise StoragePeerAvailable from AccountRangeCoordinator clears stateless
        // every ~1s, bypassing the backoff mechanism entirely (Bug 24).
        val evicted = knownAvailablePeers.filter(_.remoteAddress == peer.remoteAddress)
        knownAvailablePeers --= evicted
        evicted.foreach { p =>
          if p.id.value != peer.id.value then statelessPeers -= p.id.value
        }
        knownAvailablePeers += peer
        if isPostRefreshCooldownActive then
          log.debug(s"Ignoring StoragePeerAvailable(${peer.id.value}) - post-refresh cooldown active")
        else if pivotRefreshRequested then
          log.debug(s"Ignoring StoragePeerAvailable(${peer.id.value}) - pivot refresh pending")
        else if isPeerStateless(peer) then
          log.debug(s"Ignoring StoragePeerAvailable(${peer.id.value}) - peer is stateless for current root")
        else if isPeerCoolingDown(peer) then
          log.debug(s"Ignoring StoragePeerAvailable(${peer.id.value}) due to cooldown")
        else if peerHealth.isPenalised(peer.id.value, System.currentTimeMillis()) then
          log.debug(s"Ignoring StoragePeerAvailable(${peer.id.value}) - peer is penalised for repeated timeouts")
        else if !isComplete && (tasks.nonEmpty || rootRefresh.nonEmpty) then
          // Pipeline multiple requests per peer (core-geth parity).
          dispatchIfPossible(peer)
        Behaviors.same

      case StoragePeerUnavailable(peerId) =>
        // Peer disconnected — remove from available set and immediately re-queue its in-flight
        // tasks so other peers can pick them up without waiting for the 30s request timeout.
        // Mirrors AccountRangeCoordinator.PeerUnavailable (go-ethereum revertRequests pattern).
        knownAvailablePeers.find(_.id.value == peerId).foreach(knownAvailablePeers -= _)
        peerCooldownUntilMs.remove(peerId)
        emptyResponseStrikes.remove(peerId)
        // Its answers already received are still applied; just don't pipeline more work to it afterwards.
        pendingResponses.foreach(job => if job.peer.id.value == peerId then job.peerGone = true)
        val inFlight = activeTasks.filter { case (_, (peer, _, _)) => peer.id.value == peerId }.keys.toSeq
        if inFlight.nonEmpty then
          log.debug(s"Peer $peerId disconnected — re-queuing ${inFlight.size} in-flight storage request(s)")
          inFlight.foreach { reqId =>
            requestTracker.cancelRequest(reqId)
            activeTasks.remove(reqId).foreach { case (_, batchTasks, _) =>
              batchTasks.foreach { task =>
                val key = (task.accountHash, task.next)
                if !pendingTaskKeys.contains(key) then
                  pendingTaskKeys += key
                  tasks.enqueue(task.copy(pending = false))
              }
            }
          }
        rootRefresh.peerGone(peerId).foreach(requestTracker.cancelRequest)
        tryRedispatchPendingTasks()
        Behaviors.same

      case UpdateMaxInFlightPerPeer(newLimit) =>
        log.info(s"Storage per-peer budget: $maxInFlightPerPeer -> $newLimit")
        maxInFlightPerPeer = newLimit
        if newLimit > 0 then tryRedispatchPendingTasks()
        Behaviors.same

      case StorageRangesResponseMsg(response) =>
        handleResponse(response)
        Behaviors.same

      case StorageAccountRecord(response) =>
        handleAccountRecord(response)
        Behaviors.same

      case StorageTaskComplete(requestId, result) =>
        result match
          case Right(count) =>
            slotsDownloaded += count
            consecutiveTaskFailures = 0
            log.info(s"Storage task completed: $count slots")
            self ! StorageCheckCompletion
          case Left(error) =>
            log.warn(s"Storage task failed: $error")
        Behaviors.same

      case StorageCheckCompletion =>
        // Buffered chunks with nothing queued, in flight or unapplied have nobody left to unblock them.
        if pendingOrderedChunks.nonEmpty && tasks.isEmpty && activeTasks.isEmpty && pendingResponses.isEmpty &&
          rootRefresh.isEmpty
        then
          rescueStrandedChunks()
          // Nothing was queued, so an account that has no cursor now is complete.
          rootRefresh.forgetComplete(storageTrieCursor.contains)
        // Update contract completion progress for the progress monitor
        updateContractProgress()
        // Drain side of the back-pressure watermark — if dispatches and completions have shrunk
        // the queue below the low-water mark, release AccountRangeCoordinator's pause.
        notifyBackpressureIfChanged()
        // Drain the flat-batch accumulator once no more downloads are coming.
        if noMoreTasksExpected && tasks.isEmpty && activeTasks.isEmpty && pendingResponses.isEmpty then
          flushPendingFlatBatch()
        if isComplete then endPhaseCleanly()
        else if tasks.nonEmpty || rootRefresh.nonEmpty then
          // Try to dispatch pending tasks — per-peer and global limits enforced in dispatchIfPossible().
          // Previously guarded by activeTasks.isEmpty which defeated pipelining.
          maybeRequestPivotRefresh()
          tryRedispatchPendingTasks()
        Behaviors.same

      case NoMoreStorageTasks =>
        // A force-complete that ran before this may not have ended the phase: during the account phase the controller
        // ignores it (DownloadSupervisor) and this coordinator goes on taking tasks; on the recovery path it was
        // honoured. Left latched, a genuine stall from here on could never force-complete. The failure count starts
        // again too, or the first failure re-fires at once (StoragePeerDispatch); the wanted flag is cleared with the
        // guard it belongs to. What the earlier one recorded stays in the excluded set: over-recording is safe, healing
        // drops what is complete. A force-complete already queued before this still runs after it, on old evidence: it
        // abandons work that healing then recovers, no worse than before this change.
        if !noMoreTasksExpected && forceCompleteExecuted then
          log.warn(
            "[STORAGE-FORCE-COMPLETE] Re-arming at the end of the account phase: the earlier force-complete may not " +
              "have ended the phase (the recovery path honours it)"
          )
          forceCompleteExecuted = false
          forceCompleteWanted = false
          consecutiveTaskFailures = 0
        noMoreTasksExpected = true
        log.info(
          s"No more storage tasks expected. Pending: ${tasks.size}, active: ${activeTasks.size}, " +
            s"in-flight tries: ${pendingAccountTries.size}"
        )
        // Flush the final flat-slot tail if all downloads are done.
        if tasks.isEmpty && activeTasks.isEmpty && pendingResponses.isEmpty then flushPendingFlatBatch()
        if isComplete then endPhaseCleanly()
        // Buffered chunks keep the phase open: the check moves them on if nothing else can.
        else if pendingOrderedChunks.nonEmpty then self ! StorageCheckCompletion
        Behaviors.same

      case TaskFileSwept(token, outcome) =>
        if taskFileSweep.finish(token) then onTaskFileSwept(outcome)
        Behaviors.same

      case TaskFileSweepTimedOut(token) =>
        taskFileSweep.chunkFinishedSinceLastLook(token) match
          case Some(true) => timers.startSingleTimer(TaskFileSweepTimedOut(token), ExcludedSweep.NoChunkLimit)
          case Some(false) if taskFileSweep.finish(token) =>
            onTaskFileSwept(
              ExcludedTaskFile.Outcome.Unreadable(
                new java.util.concurrent.TimeoutException(
                  s"the read of the task file hung: no chunk finished in ${ExcludedSweep.NoChunkLimit}"
                )
              )
            )
          case _ => ()
        Behaviors.same

      case TaskFilePointerWaitOver =>
        taskFilePointerWaitOver = true
        self ! StorageCheckCompletion
        Behaviors.same

      case ForceCompleteStorage =>
        forceCompleteWanted = true
        if forceCompleteExecuted then log.debug("ForceCompleteStorage: already executed — ignoring duplicate")
        else if taskFileSweep.running then log.debug("ForceCompleteStorage: reading the task file — ignoring duplicate")
        // Memory says all of it unless a restart lost some, or tasks are still to come from the recovery stream: the one
        // thread of storage-writer-dispatcher is not worth spending otherwise (review vault N2).
        else if recordExcluded && !taskFileSwept && (restartedIncarnation || !noMoreTasksExpected) && startTaskFileSweep()
        then ()
        else if recordAbandonedAtForceComplete() then
          forceCompleteExecuted = true
          // Responses received but not applied are abandoned with the in-flight requests (healing recovers them).
          val droppedResponses = abandonPendingResponses()
          val abandoned = tasks.size + activeTasks.size + droppedResponses.size + rootRefresh.rangeCount
          val abandonedTries = pendingAccountTries.size
          log.warn(
            s"Force-completing storage sync: $slotsDownloaded slots downloaded, " +
              s"abandoning $abandoned remaining tasks, $abandonedTries in-flight per-account tries " +
              s"(healing phase will recover missing data)"
          )
          // Discard in-flight streaming tries — already-flushed nodes stay on disk; healing reconciles.
          pendingAccountTries.values.foreach(_.reset())
          pendingAccountTries.clear()
          com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStoragePendingTries(0L)
          // Ordering-gate state follows the same "abandon, healing recovers" contract as the tries.
          storageTrieCursor.clear()
          lastAppliedSlot.clear()
          pendingOrderedChunks.clear()
          staleRootFailuresByAccount.clear()
          // spec 022 T033: recorded above, each at its give-up: this list only keeps late answers from applying.
          abandonedAccounts.clear()
          // The in-flight requests are abandoned with the tasks: cancel their tracker timers so a timeout cannot
          // re-count failures (and re-send ForceCompleteStorage) for work this coordinator no longer owns.
          activeTasks.keys.foreach(requestTracker.cancelRequest)
          activeTasks.clear()
          rootRefresh.clear().foreach(requestTracker.cancelRequest)
          // Hand off any flat-slot tail still in the accumulator.
          flushPendingFlatBatch()
          log.info("Storage range sync force-completed (promoting to healing phase)")
          snapSyncController ! SNAPSyncController.StorageRangeSyncForceCompleted
        Behaviors.same

      case StoragePivotRefreshed(newStateRoot) =>
        log.info(s"Storage pivot refreshed: ${stateRoot.take(4).toHex} -> ${newStateRoot.take(4).toHex}")
        log.debug(s"Storage consecutive task failures reset on pivot refresh (was $consecutiveTaskFailures)")
        consecutiveTaskFailures = 0

        // Flush before mutating `stateRoot` so the off-actor commit is tagged with the OLD root.
        // The completion message will then arrive when `stateRoot` is the NEW root, take the stale
        // branch in the handler, and emit the "bookkeeping ignored, data on disk" debug line. Done
        // before the buffer-clears below so we don't have to coordinate the order with `pendingFlatBatchAccounts`.
        flushPendingFlatBatch()

        stateRoot = newStateRoot

        // Cancel all in-flight requests: their responses are for the old root and will
        // contaminate stateless detection if processed. Re-queue tasks for the new root.
        //
        // Also track, per account, the LOWEST `next` among survivors (the queue, this loop and the buffered
        // chunks handled below) — this becomes the re-derived ordering-gate cursor once the tries
        // are wiped further down. Chunks that had already fully completed before the refresh are
        // NOT survivors (they are neither queued, re-queued here nor buffered) and are correctly excluded:
        // the gate only ever lets ranges complete from the lowest up, so they all lie below the cursor.
        val survivingChunkStarts = mutable.Map.empty[ByteString, ByteString]
        def trackSurvivorIn(starts: mutable.Map[ByteString, ByteString], t: StorageTask): Unit =
          if t.next != zeroSlotHash then
            val isNewMinimum = starts.get(t.accountHash).forall(cur => ByteStringOrdering.lt(t.next, cur))
            if isNewMinimum then starts(t.accountHash) = t.next
        def trackSurvivor(t: StorageTask): Unit = trackSurvivorIn(survivingChunkStarts, t)
        // Ranges still queued survive too, and a continuation, queued at the tail, is usually the account's lowest one.
        // Left out, the cursor started above it: its answer was buffered under the cursor and never drained, and the
        // account's trie never committed. One pass over the queue, taken before anything is re-queued onto it.
        val queuedStarts = mutable.Map.empty[ByteString, ByteString]
        tasks.foreach(t => trackSurvivorIn(queuedStarts, t))

        // A range of an account already given up on is finished with: asked for again, its answer would be ignored.
        def requeueSurvivor(task: StorageTask): Unit =
          if abandonedAccounts.contains(task.accountHash) then
            recordCompletedTask(task.copy(done = true, pending = false))
          else
            tasks.enqueue(task.copy(pending = false))
            trackSurvivor(task)

        val cancelledCount = activeTasks.size
        activeTasks.values.foreach { case (_, batchTasks, _) => batchTasks.foreach(requeueSurvivor) }
        // Responses received but not yet applied (#1533) answered for the OLD root: re-queue their tasks exactly like the
        // cancelled requests, and start a new processing generation so their late results are dropped unwritten.
        val unappliedResponses = abandonPendingResponses()
        unappliedResponses.foreach(_.tasks.foreach(requeueSurvivor))
        if unappliedResponses.nonEmpty then
          log.info(
            s"Re-queued the tasks of ${unappliedResponses.size} storage response(s) not yet applied (stale root)"
          )
        // Accounts waiting for their record keep their ranges parked, and are asked for again at the new root.
        rootRefresh.ranges.foreach(trackSurvivor)
        rootRefresh.pivotMoved().foreach(requestTracker.cancelRequest)
        // Old-root replies still in flight are discarded as "No pending request", as before.
        activeTasks.keys.foreach(requestTracker.cancelRequest)
        activeTasks.clear()
        if cancelledCount > 0 then log.info(s"Cancelled $cancelledCount in-flight storage requests (stale root)")

        // Clear all per-peer adaptive state — fresh start with new root
        statelessPeers.clear()
        emptyResponseStrikes.clear()
        pivotRefreshRequested = false

        // Force-release storage back-pressure. Observed deadlock on sepolia 2026-05-14:
        // the queue locks at >100K pending → backpressure ENGAGED → AccountRangeCoordinator
        // dispatch paused → storage can't drain (no usable peers for current root) →
        // backpressure never releases (low-water = 50K is unreachable) → account stalls →
        // 5/5 critical SNAP failures → the fast-sync fallback of the time, which was just as
        // stuck on sepolia because peers don't serve GetNodeData on ETH/68+ (fast sync has
        // since been removed; the failures now put SNAP into dormant mode).
        //
        // The fix: pivot refresh is the natural recovery moment. New root → maybe new
        // peers can serve the queued tasks → drain might resume. Let account dispatch
        // resume; if the queue overflows past the high-water mark again, the next
        // notifyBackpressureIfChanged() call from AddStorageTasks will re-engage.
        if backpressureActive then
          backpressureActive = false
          com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStorageBackpressure(false)
          log.info(
            s"Storage queue back-pressure RELEASED on pivot refresh (queue depth=${tasks.size}). " +
              s"Will re-engage if queue crosses high-water=$backpressureHighWatermark again."
          )
          snapSyncController ! SNAPSyncController.StorageBackpressureChanged(paused = false)
        lastDispatchOrResponseMs = System.currentTimeMillis()
        peerCooldownUntilMs.clear()
        // A new root is a fresh chance: lift timeout penalties (levels kept, so a dead peer re-penalises on its next
        // timeout). A stale root or a local stall times out every peer at once; without this the next root would be
        // served by a single probe slot while the pool sits out 8-30 min penalties.
        val liftedPenalties = peerHealth.liftPenalties()
        if liftedPenalties > 0 then
          log.info(s"[STORAGE-PEER-HEALTH] pivot refreshed: lifted timeout penalties for $liftedPenalties peer(s)")
        peerBatchSize.clear()
        peerBatchSuccessStreak.clear()
        peerResponseBytesTarget.clear()
        emptyResponsesByTask.clear()

        // Discard streaming per-account tries — already-flushed content-addressed nodes
        // remain on disk and will be referenced by the new root's healing pass if still valid,
        // unreferenced and pruned otherwise. Only the in-memory stack-trie state is dropped.
        if pendingAccountTries.nonEmpty then
          log.info(s"Pivot refresh: resetting ${pendingAccountTries.size} in-flight per-account storage tries")
          pendingAccountTries.values.foreach(_.reset())
          pendingAccountTries.clear()
          com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setStoragePendingTries(0L)

        // Re-queue any chunks that were verified but still buffered awaiting their turn (see the
        // ordering gate near `pendingAccountTries`) — otherwise that slice of the account's storage
        // would be silently dropped (unlike the cancelled activeTasks above, buffered chunks are
        // not tracked anywhere else). Fold them into the same survivor-minimum as activeTasks.
        val bufferedChunkCount = pendingOrderedChunks.valuesIterator.map(_.size).sum
        if bufferedChunkCount > 0 then
          pendingOrderedChunks.values.foreach { buffered =>
            buffered.values.foreach { chunk =>
              tasks.enqueue(chunk.task.copy(pending = false))
              trackSurvivor(chunk.task)
            }
          }
          log.info(s"Pivot refresh: re-queued $bufferedChunkCount buffered out-of-order storage chunk(s)")
        pendingOrderedChunks.clear()
        // Unlike storageTrieCursor (re-derived below), lastAppliedSlot has no re-derivation: the
        // tries were just wiped above, so NOTHING has been applied to the fresh trie generation yet
        // — a plain clear is correct here, not a partial one.
        lastAppliedSlot.clear()
        // Deliberately NOT cleared here: staleRootFailuresByAccount must PERSIST across a pivot
        // refresh. Its whole purpose is to detect "this account still fails the same way even
        // against a DIFFERENT root" (the distinctRoots >= 2 condition) — clearing it on refresh
        // would erase exactly the evidence that makes that diagnosis possible, and a genuinely
        // stale account-range record would then just re-accumulate 3 more failures against the new
        // root before being caught, unbounded across however many refreshes occur.
        // Re-derive the cursor from this refresh's survivors — NOT a plain clear. A stale (or
        // missing-then-absent-check-bypassed) cursor would let a re-queued chunk skip the gate
        // entirely; explicitly setting it to each account's lowest surviving `next` keeps the
        // invariant applyOrderedStorageChunk relies on: a non-zeroSlotHash task with no tracked
        // cursor is always genuinely first-of-its-generation.
        // `queuedStarts` holds one range start per account, so this does not scan the queue again.
        val nonQueuedAccounts = survivingChunkStarts.size
        var loweredByQueue = 0
        var onlyQueued = 0
        queuedStarts.foreach { case (accountHash, queuedStart) =>
          survivingChunkStarts.get(accountHash) match
            case None =>
              onlyQueued += 1
              survivingChunkStarts(accountHash) = queuedStart
            case Some(start) if ByteStringOrdering.lt(queuedStart, start) =>
              loweredByQueue += 1
              survivingChunkStarts(accountHash) = queuedStart
            case _ => ()
        }
        storageTrieCursor.clear()
        storageTrieCursor ++= survivingChunkStarts
        if survivingChunkStarts.nonEmpty then
          log.info(
            s"[STORAGE-ORDER] Pivot refresh: ${survivingChunkStarts.size} partly downloaded account(s) go on from " +
              s"their lowest open range ($nonQueuedAccounts with one in flight or buffered, $onlyQueued with queued " +
              s"ranges only); for $loweredByQueue of them the lowest was only in the queue"
          )

        // Set post-refresh cooldown: peers need time to sync to the new root.
        // Dispatching immediately causes all peers to return empty → marked stateless →
        // another pivot refresh → infinite tight loop (Bug 24).
        postRefreshCooldownUntilMs = System.currentTimeMillis() + postRefreshCooldownMs
        log.info(
          s"Post-refresh cooldown active for ${postRefreshCooldownMs / 1000}s — waiting for peers to sync to new root"
        )

        // Schedule dispatch after the cooldown period instead of dispatching immediately
        context.scheduleOnce(postRefreshCooldownMs.millis, self, StorageCheckCompletion)
        Behaviors.same

      case StorageGetProgress(replyTo) =>
        val stats = StorageRangeCoordinator.SyncStatistics(
          slotsDownloaded = slotsDownloaded,
          bytesDownloaded = bytesDownloaded,
          tasksCompleted = completedTaskCount.toInt,
          tasksActive = activeTasks.values.map(_._2.size).sum + pendingResponses.iterator.map(_.tasks.size).sum,
          tasksPending = tasks.size + rootRefresh.rangeCount,
          elapsedTimeMs = System.currentTimeMillis() - startTime,
          progress = progress,
          staleRootFailureEvents = staleRootFailureEvents
        )
        replyTo ! stats
        Behaviors.same

      case FlushStorageDoneMarkers =>
        // Submits the staged slots a marker waits on, and every marker whose slots have committed.
        if pendingDoneMarkers.nonEmpty then flushPendingFlatBatch()
        Behaviors.same

      case FlatBatchFlushComplete(forStateRoot, entryCount, elapsedMs, seq) =>
        inFlightFlatBatches = (inFlightFlatBatches - 1).max(0)
        recordFlatBatchDone(seq)
        if forStateRoot != stateRoot then
          log.debug(
            s"Flat batch flush completed for stale root ${forStateRoot.take(4).toHex} " +
              s"($entryCount entries) — bookkeeping ignored, data on disk"
          )
        else
          val rate = if elapsedMs > 0 then entryCount * 1000L / elapsedMs else entryCount.toLong
          log.debug(s"Flat batch flushed: $entryCount slots in ${elapsedMs}ms ($rate slots/s)")
        // A drained flush may have unblocked completion (NoMore + empty queues).
        self ! StorageCheckCompletion
        Behaviors.same

      case FlatBatchFlushFailed(forStateRoot, entryCount, error) =>
        inFlightFlatBatches = (inFlightFlatBatches - 1).max(0)
        if storageDoneStorage.isDefined && !doneMarkersDisabled then
          // The failed batch's slots are gone, and any staged account may have had a chunk in it: stop vouching.
          doneMarkersDisabled = true
          log.warn(
            s"Flat batch failed: disabling storage completion markers for this coordinator " +
              s"(${pendingDoneMarkers.size} staged markers dropped; those tasks are re-downloaded after a restart)"
          )
          pendingDoneMarkers.clear()
        log.error(
          s"Flat batch flush failed for $entryCount slots " +
            s"(root ${forStateRoot.take(4).toHex}): $error. Healing phase will recover."
        )
        self ! StorageCheckCompletion
        Behaviors.same

      case StorageRequestTimedOut(requestId) =>
        // The timeout is decided HERE, in mailbox order, not on the tracker's timer thread (ownerDecidesTimeout): a
        // reply that reached the mailbox before this message has already completed the request, so expireRequest
        // finds nothing and the peer is not blamed for the time this actor spent busy on earlier messages. Expire
        // unconditionally so the tracker entry never outlives this message.
        requestTracker.expireRequest(requestId)
        // A request already completed or abandoned (force-complete) is no longer in activeTasks: nothing to retry.
        if activeTasks.contains(requestId) then handleTimeout(requestId)
        else
          rootRefresh.asked(requestId).foreach { asked =>
            peerHealth.recordTimeout(asked.peer.id.value, System.currentTimeMillis(), knownAvailablePeers.size): Unit
            accountRecordUnanswered(asked, "request timeout")
          }
        Behaviors.same

      // Defensive: `Command` is non-sealed (cross-file constraint), so the compiler cannot prove
      // exhaustiveness. No production sender emits an un-handled Command; treat any as unhandled.
      case StorageResponseProcessed(seq, generation, outcome) =>
        runningProcessingJobs = (runningProcessingJobs - 1).max(0)
        if generation != processingGeneration then
          log.debug(s"Dropping storage processing result $seq of superseded generation $generation")
        else
          pendingResponses.find(_.seq == seq).foreach { job =>
            outcome match
              case scala.util.Success(verified) => job.verified = Some(verified)
              case scala.util.Failure(e) =>
                log.warn(
                  s"Off-actor storage processing failed for response $seq " +
                    s"(${e.getClass.getSimpleName}: ${e.getMessage}); verifying it on the coordinator"
                )
            job.ready = true
          }
        submitProcessingJobs()
        drainProcessedResponses()
        Behaviors.same

      case other =>
        log.debug(s"StorageRangeCoordinator received unhandled command: $other")
        Behaviors.unhandled

  def progress: Double =
    val activeCount = activeTasks.values.map(_._2.size).sum + pendingResponses.iterator.map(_.tasks.size).sum
    val total = completedTaskCount + activeCount + tasks.size + rootRefresh.rangeCount
    if total == 0 then 1.0
    else completedTaskCount.toDouble / total

  private[actors] def isComplete: Boolean =
    noMoreTasksExpected && tasks.isEmpty && activeTasks.isEmpty && pendingResponses.isEmpty && rootRefresh.isEmpty &&
      pendingAccountTries.isEmpty && pendingOrderedChunks.isEmpty &&
      pendingFlatBatchAccounts.isEmpty && inFlightFlatBatches == 0 && !excludedRecorder.pending

  /** Update contract completion counts and send progress to controller. The counter is incremented exactly once per
    * account at the "no continuation needed" branch of `processStorageRanges`; we just broadcast its current value,
    * avoiding the previous O(N) rebuild over completedTasks that ran on every progress check.
    */
  private var lastReportedCompletedAccountCount: Long = 0L
  private def updateContractProgress(): Unit =
    if totalStorageContracts > 0 && completedAccountCount != lastReportedCompletedAccountCount then
      lastReportedCompletedAccountCount = completedAccountCount
      snapSyncController ! SNAPSyncController.ProgressStorageContracts(
        completedAccountCount.toInt,
        totalStorageContracts
      )

object StorageRangeCoordinator:

  /** Outcome of the eligible-set floor when no peer is dispatchable. */
  private[actors] enum FloorPick[+P]:
    /** A peer excluded only by its short cooldown: lift the cooldown and dispatch normally. */
    case Revive(peer: P)

    /** Every servable peer is penalised for repeated timeouts: probe one with a single slot, penalty kept. */
    case LastResortProbe(peer: P)

  /** Eligible-set floor (peer-retention): when every non-stateless peer is excluded, pick one rather than stalling at
    * zero dispatchable peers.
    *
    * A peer penalised for repeated timeouts is never revived while any other servable peer exists: before this rule the
    * floor picked the soonest-to-expire cooldown, which is exactly the peer that just timed out, so a dead peer was
    * revived over and over (Sepolia 2026-10-07: 230 revivals of a peer with 0/386 answers). Only when the penalised
    * peers are all that is left is one probed, the one whose penalty lapses first, as [[FloorPick.LastResortProbe]].
    *
    * @param servable
    *   known peers that are not stateless for the current root
    */
  private[actors] def selectFloorPeer[P](
      servable: List[P],
      isCooling: P => Boolean,
      isPenalised: P => Boolean,
      cooldownUntilMs: P => Long,
      penaltyUntilMs: P => Long
  ): Option[FloorPick[P]] =
    val (penalised, healthy) = servable.partition(isPenalised)
    healthy.filter(isCooling).sortBy(cooldownUntilMs).headOption match
      case Some(peer) => Some(FloorPick.Revive(peer))
      case None if healthy.isEmpty =>
        penalised.sortBy(penaltyUntilMs).headOption.map(FloorPick.LastResortProbe(_))
      case None => None

  /** Command protocol for the Typed coordinator (Group S3). All subtypes live in this companion so the trait is sealed
    * — Scala 3 file-scope sealing enables exhaustive match checking at every call site.
    */
  sealed trait Command

  // ── Coordinator Commands (SSC-sent and external) ───────────────────────────

  case class StartStorageRangeSync(stateRoot: ByteString) extends Command
  case class AddStorageTasks(tasks: Seq[StorageTask]) extends Command
  case class AddStorageTask(task: StorageTask) extends Command
  case class StoragePeerAvailable(peer: Peer) extends Command
  case class StoragePeerUnavailable(peerId: String) extends Command
  case class StorageTaskComplete(requestId: BigInt, result: Either[String, Int]) extends Command
  case class StorageTaskFailed(requestId: BigInt, reason: String) extends Command
  case class StorageGetProgress(replyTo: org.apache.pekko.actor.typed.ActorRef[SyncStatistics]) extends Command
  case object StorageCheckCompletion extends Command

  /** Sent by SNAPSyncController when a fresher pivot has been selected during storage sync. Coordinator updates state
    * root and clears per-peer adaptive state.
    */
  case class StoragePivotRefreshed(newStateRoot: ByteString) extends Command

  /** Signal that no more storage tasks will arrive (all accounts downloaded). Coordinator may now report completion
    * when pending + active tasks drain.
    */
  case object NoMoreStorageTasks extends Command

  /** Sent by SNAPSyncController when storage sync has stagnated and should promote to healing. Coordinator flushes
    * deferred writes and reports StorageRangeSyncForceCompleted.
    */
  case object ForceCompleteStorage extends Command

  /** The read of the task file has ended (`ExcludedTaskFile`). */
  final private[actors] case class TaskFileSwept(token: Long, outcome: ExcludedTaskFile.Outcome) extends Command

  /** The read of the task file's watchdog looks: with no chunk finished since the last look it is treated as
    * unreadable, and told to stop.
    */
  final private[actors] case class TaskFileSweepTimedOut(token: Long) extends Command

  /** A restarted coordinator has waited `ExcludedSweep.PointerWaitLimit` for the task file's pointer. */
  private[actors] case object TaskFilePointerWaitOver extends Command

  /** Dynamically adjust per-peer concurrency budget. Sent by SNAPSyncController at phase transitions (Geth-aligned:
    * total 5 requests per peer across all coordinators).
    */
  case class UpdateMaxInFlightPerPeer(newLimit: Int) extends Command

  /** An aggregated flat-slot batch (small-contract writes) finished committing on the storage-writer dispatcher.
    * `forStateRoot` lets the coordinator drop completion messages from a superseded generation. `seq` is the batch's
    * sequence number (completion markers wait on it); 0 = unnumbered.
    */
  private[actors] case class FlatBatchFlushComplete(
      forStateRoot: ByteString,
      entryCount: Int,
      elapsedMs: Long,
      seq: Long = 0L
  ) extends Command

  /** Periodic: submit buffered flat slots that staged completion markers wait on, and every marker that may ride. */
  private[actors] case object FlushStorageDoneMarkers extends Command
  private[actors] val DoneMarkerFlushInterval: FiniteDuration = 10.seconds

  /** spec 022 T033: how soon a force-complete whose excluded-set write failed tries again. */
  private[actors] val ForceCompleteRetryDelay: FiniteDuration = 5.seconds

  /** Aggregated flat-slot batch failed to commit. Healing phase is expected to re-fetch the missing slots. */
  private[actors] case class FlatBatchFlushFailed(
      forStateRoot: ByteString,
      entryCount: Int,
      error: String
  ) extends Command

  // ── Off-actor response processing (#1533) ───────────────────────────────

  /** Where StorageRanges responses are verified.
    *
    * @param offActor
    *   false = everything on the coordinator (the pre-#1533 behaviour)
    * @param threads
    *   worker threads of the coordinator's own pool
    * @param maxInFlightJobs
    *   jobs running at once; further responses wait, in order, on the coordinator
    * @param maxPendingBytes
    *   payload bytes of responses received but not yet applied above which no new request is dispatched (the in-flight
    *   request budget already bounds them to `maxInFlightRequests` responses)
    */
  final case class ProcessingSettings(offActor: Boolean, threads: Int, maxInFlightJobs: Int, maxPendingBytes: Long)

  object ProcessingSettings:
    val Inline: ProcessingSettings =
      ProcessingSettings(offActor = false, threads = 0, maxInFlightJobs = 0, maxPendingBytes = Long.MaxValue)

    val ConfigPath: String = "fukuii.sync.snap-sync"

    /** Default worker count: every core but one, which the coordinator and the rest of the node keep. */
    def autoThreads: Int = (Runtime.getRuntime.availableProcessors() - 1).max(1)

    /** Reads `storage-off-actor-processing` and friends under [[ConfigPath]]; Inline when they are absent. */
    def fromConfig(root: com.typesafe.config.Config): ProcessingSettings =
      if !root.hasPath(s"$ConfigPath.storage-off-actor-processing") then Inline
      else
        val c = root.getConfig(ConfigPath)
        def intOr(path: String, default: Int): Int = if c.hasPath(path) then c.getInt(path) else default
        if !c.getBoolean("storage-off-actor-processing") then Inline
        else
          val configuredThreads = intOr("storage-processing-threads", 0)
          val threads = if configuredThreads > 0 then configuredThreads else autoThreads
          val configuredJobs = intOr("storage-processing-max-inflight-jobs", 0)
          val maxBytes =
            if c.hasPath("storage-processing-max-bytes") then c.getBytes("storage-processing-max-bytes").longValue
            else 128L * 1024 * 1024
          ProcessingSettings(
            offActor = true,
            threads = threads,
            maxInFlightJobs = if configuredJobs > 0 then configuredJobs else threads * 2,
            maxPendingBytes = if maxBytes > 0 then maxBytes else Long.MaxValue
          )

  /** One storage-trie node write a worker recorded for the coordinator to replay. */
  private[actors] enum PathNodeOp:
    case Put(path: Array[Byte], blob: Array[Byte])
    case Delete(path: Array[Byte])

  /** The trie of an account served whole in one response, built by a worker: its node writes and root. */
  final private[actors] case class PrebuiltStorageTrie(ops: Vector[PathNodeOp], root: ByteString)

  /** A worker's result for one response.
    *
    * @param verifications
    *   per served index: the verification result, or None when the worker skipped it (the coordinator then verifies)
    * @param prebuilt
    *   per served index: the account's trie, for accounts served whole in this response
    */
  final private[actors] case class VerifiedStorageResponse(
      verifications: Vector[Option[Either[String, Unit]]],
      prebuilt: Map[Int, PrebuiltStorageTrie],
      workerNanos: Long
  ):
    /** Without the results for the accounts at `indexes`: the coordinator verifies those itself. */
    def without(indexes: Set[Int]): VerifiedStorageResponse =
      copy(
        verifications = verifications.zipWithIndex.map((result, i) => if indexes(i) then None else result),
        prebuilt = prebuilt.removedAll(indexes)
      )

  /** A processing job finished (any thread) — delivered through the mailbox. */
  final private[actors] case class StorageResponseProcessed(
      seq: Long,
      generation: Long,
      outcome: Try[VerifiedStorageResponse]
  ) extends Command

  /** One buffered storage-trie node write: what `PathNodeStorage.storageNodeUpsert` / `storageNodeRemoval` return, held
    * in the coordinator's `trieNodeWrites` until `flushTrieNodeWrites` commits the batch. A name for the module state
    * interface, so the module file needs no raw `DataSource` import (spec 016 C-S2); the raw type stays in this file,
    * whose import is baselined.
    */
  private[actors] type TrieNodeWrite = DataUpdate

  /** The batch the flat-slot writes and the completion markers commit in (`FlatSlotStorage.putSlotsBatch`,
    * `SnapStorageDoneStorage.markDone`, joined with `and`). A name for the module file, so it needs no raw `DataSource`
    * import (spec 016 C-S3): it imports this alias under the raw type's own name, which keeps the moved bodies
    * byte-identical. The raw type stays in this file, whose import is baselined.
    */
  private[actors] type FlatSlotBatch = DataSourceBatchUpdate

  /** A response that completed its request and waits to be applied. Mutable fields are touched only on the actor. */
  final private[actors] class PendingResponse(
      val seq: Long,
      val generation: Long,
      val peer: Peer,
      val tasks: Seq[StorageTask],
      val requestedBytes: BigInt,
      val response: StorageRanges,
      val bytes: Long,
      val receivedAtNs: Long
  ):
    var verified: Option[VerifiedStorageResponse] = None
    var ready: Boolean = false
    var submitted: Boolean = false
    // The peer disconnected after answering: apply its data, but do not dispatch to it again.
    var peerGone: Boolean = false

  private[actors] case class ReadyStorageChunk(
      peer: Peer,
      task: StorageTask,
      accountSlots: Seq[(ByteString, ByteString)],
      proof: Seq[ByteString]
  )

  /** ByteString ordering for sorted insertion — compares bytes lexicographically. */
  private[actors] object ByteStringOrdering extends Ordering[ByteString]:
    def compare(a: ByteString, b: ByteString): Int =
      val len = math.min(a.length, b.length)
      var i = 0
      var result = 0
      while i < len && result == 0 do
        val diff = (a(i) & 0xff) - (b(i) & 0xff)
        if diff != 0 then result = diff
        i += 1
      if result != 0 then result else a.length - b.length

  private[actors] case class StorageTaskKey(accountHash: ByteString, next: ByteString, last: ByteString)

  private[actors] case class StaleRootFailure(peerId: String, root: ByteString)

  private val ZeroSlotHash: ByteString = ByteString(Array.fill(32)(0.toByte))

  /** The slots served for the account at `idx` (empty when absent). Shared by the worker and the coordinator. */
  private[actors] def servedSlotsAt(response: StorageRanges, idx: Int): Seq[(ByteString, ByteString)] =
    if response.slots.nonEmpty && idx < response.slots.size then response.slots(idx) else Seq.empty

  /** The proof applies only to the last served slot-set. */
  private[actors] def proofAt(response: StorageRanges, idx: Int, servedCount: Int): Seq[ByteString] =
    if idx == servedCount - 1 then response.proof else Seq.empty

  /** Verify one account's served slots against its storage root (pure; any thread). */
  private[actors] def verifyStorageChunk(
      task: StorageTask,
      accountSlots: Seq[(ByteString, ByteString)],
      proof: Seq[ByteString]
  ): Either[String, Unit] =
    val storageEndHash = accountSlots.lastOption.map(_._1).getOrElse(task.last)
    MerkleProofVerifier(task.storageRoot).verifyStorageRange(accountSlots, proof, task.next, storageEndHash)

  /** The off-actor job: verify every served account of a response and, for an account served whole (first chunk, no
    * proof), build its trie. Pure: reads only its arguments.
    */
  private[actors] def verifyServedSlots(
      tasks: Seq[StorageTask],
      response: StorageRanges,
      skipAccounts: Set[ByteString],
      prebuild: Boolean
  ): VerifiedStorageResponse =
    val startNs = System.nanoTime()
    val servedCount = response.slots.count(_.nonEmpty)
    val servedTasks = tasks.take(servedCount).toVector
    val verifications = Vector.newBuilder[Option[Either[String, Unit]]]
    val prebuilt = Map.newBuilder[Int, PrebuiltStorageTrie]
    servedTasks.indices.foreach { idx =>
      val task = servedTasks(idx)
      if skipAccounts.contains(task.accountHash) then verifications += None
      else
        val accountSlots = servedSlotsAt(response, idx)
        val proof = proofAt(response, idx, servedCount)
        val result = verifyStorageChunk(task, accountSlots, proof)
        verifications += Some(result)
        if prebuild && result.isRight && proof.isEmpty && accountSlots.nonEmpty && task.next == ZeroSlotHash then
          // A failure here only means the coordinator builds this trie itself, as before.
          Try(buildWholeAccountTrie(task.accountHash, accountSlots)).foreach(t => prebuilt += idx -> t)
    }
    VerifiedStorageResponse(verifications.result(), prebuilt.result(), System.nanoTime() - startNs)

  /** Build an account's whole storage trie, recording the writes the coordinator's own trie would make. */
  private[actors] def buildWholeAccountTrie(
      accountHash: ByteString,
      slots: Seq[(ByteString, ByteString)]
  ): PrebuiltStorageTrie =
    val ops = Vector.newBuilder[PathNodeOp]
    val trie = new SnapPathTrie(
      owner = accountHash,
      skipLeftBoundary = false,
      writePath = (path, _, blob) => ops += PathNodeOp.Put(path, blob),
      deleteExact = path => ops += PathNodeOp.Delete(path)
    )
    slots.foreach { case (k, v) => trie.update(k.toArray, v.toArray) }
    val root = trie.commit()
    PrebuiltStorageTrie(ops.result(), root)

  /** The response with indexed (Vector) collections, whatever `Seq` it was built with. Decoded RLP lists are `Vector`s
    * now; the decoder's old `immutable.Queue` made `apply(i)` O(i) (#1672/#1675).
    */
  private[actors] def indexedResponse(response: StorageRanges): StorageRanges =
    response.copy(slots = response.slots.iterator.map(_.toVector).toVector, proof = response.proof.toVector)

  /** Payload bytes of a response (slot keys and values, proof nodes). */
  private[actors] def responsePayloadBytes(response: StorageRanges): Long =
    response.slots.iterator.flatMap(_.iterator).map { case (k, v) => (k.size + v.size).toLong }.sum +
      response.proof.iterator.map(_.size.toLong).sum

  /** The coordinator's worker pool: fixed size, daemon threads, idle threads exit. */
  private[actors] def newProcessingPool(threads: Int): java.util.concurrent.ThreadPoolExecutor =
    val counter = new java.util.concurrent.atomic.AtomicInteger(0)
    val factory: java.util.concurrent.ThreadFactory = (r: Runnable) =>
      val t = new Thread(r, s"snap-storage-processing-${counter.incrementAndGet()}")
      t.setDaemon(true)
      t
    val pool = new java.util.concurrent.ThreadPoolExecutor(
      threads,
      threads,
      60L,
      java.util.concurrent.TimeUnit.SECONDS,
      new java.util.concurrent.LinkedBlockingQueue[Runnable](),
      factory
    )
    pool.allowCoreThreadTimeOut(true)
    pool

  // ── Worker message protocol ────────────────────────────────────────────────

  sealed trait WorkerMessage
  case class FetchStorageRanges(task: StorageTask, peer: Peer) extends WorkerMessage
  // Sent to the coordinator (SSC forwards it via the Classic `!`), so it is also a Command.
  case class StorageRangesResponseMsg(response: StorageRanges) extends WorkerMessage with Command
  case class StorageRequestTimeout(requestId: BigInt) extends WorkerMessage

  /** The request tracker's timeout for `requestId` fired; delivered through the mailbox. */
  private[actors] case class StorageRequestTimedOut(requestId: BigInt) extends Command
  case object StorageCheckIdle extends WorkerMessage

  /** An `AccountRange` reply, which may be the one to this coordinator's request for a single account
    * ([[StorageRootRefresh]]). The account coordinator's replies come too, and are ignored by their request id.
    */
  case class StorageAccountRecord(response: AccountRange) extends Command

  /** Behavior factory (Group S3). SNAPSyncController (through `ChildFactories`), Typed, spawns this as a child with
    * `ctx.spawn` and holds a typed `ActorRef[Command]`. SRC spawns no child workers — it dispatches GetStorageRanges
    * directly to `networkPeerManager` (the Typed NetworkPeerManagerActor).
    */
  def apply(
      stateRoot: ByteString,
      networkPeerManager: org.apache.pekko.actor.typed.ActorRef[NetworkPeerManagerActor.Command],
      requestTracker: SNAPRequestTracker,
      maxAccountsPerBatch: Int,
      maxInFlightRequests: Int,
      requestTimeout: FiniteDuration,
      snapSyncController: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      initialMaxInFlightPerPeer: Int = 5,
      initialResponseBytes: Int = 1048576,
      minResponseBytes: Int = 131072,
      deferredMerkleization: Boolean = true,
      flatBatchEntryThreshold: Int = 1000,
      flatBatchEcOverride: Option[ExecutionContext] = None,
      backpressureHighWatermark: Int = 100000,
      backpressureLowWatermark: Int = 50000,
      maxConcurrentStorageAccounts: Int = 256,
      snapProgressStorage: Option[SnapSyncProgressStorage] = None,
      stateIngest: StateIngest,
      recordStorageDone: Boolean = false,
      intakeBudget: Option[SnapIntakeBudget] = None,
      recordExcluded: Boolean = false
  ): Behavior[Command] =
    // A supervisor restart runs this setup again, over this same closure.
    val incarnations = new java.util.concurrent.atomic.AtomicInteger(0)
    Behaviors.setup { context =>
      // Read from the node config here rather than taken as a parameter: the spec 016 seam pins this apply's defaults.
      val processingSettings =
        Try(context.system.settings.config).toOption.fold(ProcessingSettings.Inline)(ProcessingSettings.fromConfig)
      if processingSettings.offActor then
        context.log.info(
          s"StorageRangeCoordinator: off-actor response processing on ${processingSettings.threads} thread(s), " +
            s"max ${processingSettings.maxInFlightJobs} job(s) in flight"
        )
      Behaviors.withTimers { timers =>
        new StorageRangeCoordinatorImpl(
          context,
          timers,
          initialStateRoot = stateRoot,
          networkPeerManager = networkPeerManager,
          requestTracker = requestTracker,
          maxAccountsPerBatch = maxAccountsPerBatch,
          maxInFlightRequests = maxInFlightRequests,
          requestTimeout = requestTimeout,
          snapSyncController = snapSyncController,
          initialMaxInFlightPerPeer = initialMaxInFlightPerPeer,
          configInitialResponseBytes = initialResponseBytes,
          configMinResponseBytes = minResponseBytes,
          deferredMerkleization = deferredMerkleization,
          flatBatchEntryThreshold = flatBatchEntryThreshold,
          flatBatchEcOverride = flatBatchEcOverride,
          backpressureHighWatermark = backpressureHighWatermark,
          backpressureLowWatermark = backpressureLowWatermark,
          maxConcurrentStorageAccounts = maxConcurrentStorageAccounts,
          snapProgressStorage = snapProgressStorage,
          stateIngest = stateIngest,
          recordStorageDone = recordStorageDone,
          recordExcluded = recordExcluded,
          restartedIncarnation = incarnations.getAndIncrement() > 0,
          intakeBudget = intakeBudget,
          processing = processingSettings
        ).start()
      }
    }

  /** Sync statistics for storage range download */
  case class SyncStatistics(
      slotsDownloaded: Long,
      bytesDownloaded: Long,
      tasksCompleted: Int,
      tasksActive: Int,
      tasksPending: Int,
      elapsedTimeMs: Long,
      progress: Double,
      staleRootFailureEvents: Long = 0L
  ):
    def throughputSlotsPerSec: Double =
      if elapsedTimeMs > 0 then slotsDownloaded.toDouble / (elapsedTimeMs / 1000.0)
      else 0.0

    def throughputBytesPerSec: Double =
      if elapsedTimeMs > 0 then bytesDownloaded.toDouble / (elapsedTimeMs / 1000.0)
      else 0.0

    override def toString: String =
      f"Progress: ${progress * 100}%.1f%%, Slots: $slotsDownloaded, " +
        f"Bytes: ${bytesDownloaded / 1024}KB, Tasks: $tasksCompleted done, $tasksActive active, $tasksPending pending, " +
        f"Speed: ${throughputSlotsPerSec}%.1f slots/s, ${throughputBytesPerSec / 1024}%.1f KB/s"
