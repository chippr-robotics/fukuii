package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.actor.ActorPath
import org.apache.pekko.actor.Scheduler
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.DispatcherSelector
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.SupervisorStrategy
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.chipprbots.ethereum.blockchain.sync.regular.ImportLock
import com.chipprbots.ethereum.blockchain.sync.regular.RegularSync
import com.chipprbots.ethereum.blockchain.sync.regular.RegularSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader
import com.chipprbots.ethereum.blockchain.sync.snap.HeaderChainCheck
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.BootstrapComplete
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.PivotBootstrapFailed
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.StartPivotAncestryBootstrap
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.StartRegularSyncBootstrap
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.StartRegularSyncBootstrapByHash
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTaskFileCleanup
import com.chipprbots.ethereum.blockchain.sync.snap.StateValidator
import com.chipprbots.ethereum.blockchain.sync.snap.StorageScheme
import com.chipprbots.ethereum.blockchain.sync.snap.StorageTaskFile
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.consensus.ReorgStateHandler
import com.chipprbots.ethereum.consensus.engine.DesignatedHead
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mess.MESSConfig
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FastSyncStateStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.HealingFrontierStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.ledger.ChainInsertLock
import com.chipprbots.ethereum.network.PeerScoringManager
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.NetworkType

/** Top-level sync orchestrator.
  *
  * Pekko Typed migration (Group ROOT, Phase 2 + OQ-5 complete): converted to a Typed actor with behavior type
  * `Behavior[Command]`. Heterogeneous external case classes from still-Classic senders arrive via two wrappers:
  * `WrappedExternal` (child fire-and-forget replies via a `messageAdapter`) and `WrappedSyncProtocol` (JSON-RPC asks
  * now using Typed ask with embedded `replyTo` in each `SyncProtocol.*` message). Callers include
  * `NetworkPeerManagerActor` (`HandshakedPeers`, `CalibrateChainWeightFromPeer`), `ForkChoiceManager` (`BeaconHead` via
  * `fcmAdapter` — a typed `TypedActorRef[ForkChoiceManager.BeaconHead]`), the JSON-RPC layer
  * (`SyncProtocol.GetStatus`), and its children (`SNAPSyncController`, the recovery actors, `ChainDownloader`,
  * `RegularSync` / `PeersClient` / `PivotHeaderBootstrap`).
  *
  * Each former `context.become(stateX)` becomes a named `Behavior[Command]` factory method on `Impl`. Stored-sender
  * slots (`healingServeRootRequester`, `recentRootRequester`) carry explicit `ActorRef[ReplyType]` fields. Timers
  * (`PollRecoveryPeers`, recent-root / healing-serve-root timeouts, TD calibration) use a `TimerScheduler`.
  * `PivotHeaderBootstrap` (now Typed) is spawned via `ctx.spawn`; the remaining Classic children are spawned via the
  * Classic context's `actorOf`. `syncController` is now a Typed `ActorRef[Command]` in `NodeBuilder` and all JSON-RPC
  * callers; the OQ-5 Classic ask path (sender retrieval via the Classic context) has been eliminated.
  */
object SyncController:

  /** How an intent this controller wrote itself, with no chain downloader alive, is answered (spec 018 C9 d5 (a)). */
  val IntentWriter: String = "sync-controller"

  /** The name of every SNAP sync this controller spawns, before its generation. */
  private[sync] val SnapSyncChildPrefix: String = "snap-sync-"

  /** Whether a history intent answered to `replyTo` was sent by a SNAP sync of the controller at `controller` that is
    * not its live one (`liveSnap`): one it has replaced or stopped. A SNAP sync's intent is answered to its own message
    * adapter, a child of the sync's actor, so the adapter's parent names the sync. Such an intent is dropped: it raises
    * the cutoff for a sync that did not ask (beacon W4). Any other sender is routed as before.
    */
  def intentOfAnotherSnapSync(replyTo: ActorPath, controller: ActorPath, liveSnap: Option[ActorPath]): Boolean =
    val owner = replyTo.parent
    owner.parent == controller && owner.name.startsWith(SnapSyncChildPrefix) && !liveSnap.contains(owner)

  /** Where a controller is in the fence's pause (spec 023 S5b-1). */
  private enum PausePhase:
    case Running, Pausing, Paused

  /** How many messages wait while a state that is given up is cleared. */
  private val ClearingStashSize = 256

  /** A clear for a sync begun again on its branch that could not be begun (an adoption held the records, or a recovery
    * was executing a block: both end soon) is asked for again this many times, this long apart (B-465), before the sync
    * is begun again over what it wrote.
    */
  val BranchRetryClearAgainAfter: FiniteDuration = 10.seconds
  val BranchRetryClearAsks: Int = 6
  private val BranchRetryClearAgainKey = "BranchRetryClearAgain"

  /** What the controller gives the state up with, on the unified layout (spec 018 C5a part 7b). None on the hash
    * layout, and a request that arrives there is dropped.
    */
  trait StateEscalationPort:

    /** What is to be done about a verdict to give the state up. */
    def decide(request: EscalationWatch.Request, nowMillis: Long): EscalationHandler.Outcome

    /** Clears the state for a sync from scratch, with the record of why, in the one synced batch that begins the clear.
      * It returns when the rows are gone. Before it, what the node keeps of the state that is given up is dropped: the
      * recoveries that wait or run, and the head the fork choice followed (B-307).
      *
      * @return
      *   false when it could not be begun (a recovery was still executing a block, or an adoption held the records:
      *   [[StateEscalationPort.notClearedWhenRefused]]): nothing was cleared and nothing recorded, and the next verdict
      *   is decided as if this one had not been
      */
    def clear(
        record: com.chipprbots.ethereum.db.storage.pathstate.StateEscalation,
        givenUpFor: Option[com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch]
    ): Boolean

    /** Why this node does no work on the chain it has, while an archive waits for its operator ([[ArchiveHolds]]). */
    def held: Option[String] = None

    /** Counts a state that was given up. */
    def escalated(kind: com.chipprbots.ethereum.db.storage.pathstate.EscalationKind): Unit

    /** Regular sync begins: what was answered for the verdicts of the sync before is forgotten. */
    def regularSyncStarted(): Unit

    /** The clear could not be begun: no verdict is asked about for a while. */
    def clearRefused(): Unit

    /** Clears what a sync wrote whose headers were of another chain than the branch its pivot is to be on, and counts
      * the attempt (B-307). Called once that sync has stopped; it returns when the rows are gone.
      *
      * @return
      *   false when it could not be begun (a recovery was still executing a block, or an adoption held the records):
      *   nothing was cleared and nothing counted
      */
    def clearForBranchRetry(): Boolean

    /** How long after a [[clearForBranchRetry]] that could not be begun it is asked for again (B-465). */
    def branchRetryClearAgainAfter: FiniteDuration = SyncController.BranchRetryClearAgainAfter

  object StateEscalationPort:

    /** `clear`'s answer when the state refused to be cleared because an attempt held the records (B-465, forge): an
      * adoption of a heavier branch was moving the head, which the chain may follow from where it ends. Nothing was
      * written, so it is a clear that could not be begun (false), and `refused` is told why. Anything else `clear`
      * throws is thrown on.
      *
      * `held` is looked at first, and when it is true `clear` is not run at all (vault): what `clear` undoes before the
      * state's own check (the recoveries that wait, and what is remembered of those that failed) is kept for a clear
      * that would be refused. The state's check under its lock is still the one that counts.
      */
    def notClearedWhenRefused(held: => Boolean, refused: String => Unit)(clear: => Boolean): Boolean =
      if held then
        refused(
          "The state was not cleared for a sync from scratch: an adoption holds the records and is moving the head. " +
            "Ask again once it has ended"
        )
        false
      else
        try clear
        catch
          case busy: com.chipprbots.ethereum.db.storage.pathstate.StateClearRefused =>
            refused(busy.getMessage)
            false

  /** A sync on the unified state layout (spec 018 C5a part 10). None on the hash layout. */
  trait PathLiveSyncPort:

    /** The end of each SNAP sync: its sample and its one write onto the layout. */
    def handoff: com.chipprbots.ethereum.db.storage.pathstate.SyncHandoff

    /** Whether a SNAP sync may begin, which every route into SNAP asks first. Blocking: for a worker thread.
      *
      * A datadir whose state is its genesis has it cleared, so that the sync writes into families that hold none, and
      * what the node keeps of it is dropped with it (the recoveries, the head the fork choice followed, the
      * escalation's count). A datadir with no state begins, or resumes. A datadir with the state of any other block, or
      * with the mark of a clear that has not ended, is refused: a SNAP sync never starts over a state the node followed
      * the chain to. The escalation's clear, the one way to SNAP over a state, removes the anchor before it asks.
      */
    def beforeSnap(): SnapStartOnGuard

    /** A SNAP sync handed its state off: the escalation's count begins with it, and a recovery asked for before it is
      * not counted. What was counted while no state was held is of no state (beacon C5).
      */
    def handedOff(): Unit

    /** What the snap-peer precondition at SNAP's start counts against (spec 018 C6, T241/T242). */
    def snapPeers: PathLiveSync.SnapPeerPrecondition

    /** Whether the node holds its genesis state and nothing else: no SNAP sync done or begun, and no clear of the state
      * pending. On proof of work such a node may regular-sync from its genesis instead of SNAP
      * ([[PathLiveSync.snapPeerVerdict]]). Reads the store, briefly.
      */
    def holdsOnlyGenesis(): Boolean

    /** What a checkpoint import needs of the unified layout: the position rows, the hand-off that ends it and the clear
      * that begins it (spec 018 C5c PR3).
      */
    def checkpointTarget: com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter.UnifiedTarget

  /** What [[PathLiveSyncPort.beforeSnap]] answers. */
  enum SnapStartOnGuard:
    /** SNAP begins; `clearedGenesis` when the genesis state was cleared for it. */
    case Begin(clearedGenesis: Boolean)

    /** SNAP does not begin, for `why`; regular sync runs on the state that is held. A refusal that is not expected:
      * logged at ERROR.
      */
    case Refused(why: String)

    /** SNAP is not needed: the node holds the state of a block above its genesis, which it followed the chain to (a PoW
      * guard node that fell back to regular sync, B-386), and regular sync runs on it. Every restart with `do-snap-sync
      * \= true` lands here, so it is said once at INFO, not at ERROR.
      */
    case HoldsState(block: String)

    /** Not yet, for `why`: the check is asked again in [[SnapStartRecheckDelay]], and nothing else runs meanwhile. */
    case Wait(why: String)

  /** The storage scheme a SNAP sync writes. On the unified state layout it is the path scheme, on every network (spec
    * 018 C5a part 10, step 6; B-308; the user's decision of 2026-11-17 narrows FR-020, "ETC keeps the hash scheme", to
    * the hash layout): its hand-off commits the position families, and the hash-keyed store is never read there. On the
    * hash layout it is the network's: path on Ethereum's networks, hash on ETC's.
    *
    * @return
    *   why not, when the configured scheme is not the hash layout's for the network
    */
  def snapStorageScheme(
      networkType: NetworkType,
      configured: StorageScheme,
      unifiedLayout: Boolean
  ): Either[String, StorageScheme] =
    if unifiedLayout then Right(StorageScheme.Path)
    else
      val expected = if networkType == NetworkType.ETH then StorageScheme.Path else StorageScheme.Hash
      Either.cond(
        configured == expected,
        configured,
        s"storageScheme=$configured does not match expected $expected for networkType=$networkType — check " +
          "sync.snap-sync.storage-scheme in reference.conf"
      )

  /** How long before a [[SnapStartOnGuard.Wait]] is asked again. */
  val SnapStartRecheckDelay: FiniteDuration = 5.seconds

  /** Bulk bytecode recoveries (triggered by block import) allowed to finish with the triggering code still missing
    * before the node stops repeating the full trie scan on every restart.
    */
  val MaxBulkBytecodeRecoveryFailures: Int = 3

  /** H3: SNAP re-syncs regular sync asks for in a row (no block imported in between) that start at once. From the next
    * one on SNAP waits first ([[resnapBackoff]]).
    */
  val ResnapsBeforeBackoff: Int = 2

  /** H3: the first re-SNAP that waits waits this long; each one after it twice as long, up to [[ResnapBackoffCap]]. */
  val ResnapBackoffBase: FiniteDuration = 1.hour

  val ResnapBackoffCap: FiniteDuration = 24.hours

  /** H3: how often, while a re-SNAP count stands, regular sync's progress is looked at for a block imported. */
  val ResnapCheckInterval: FiniteDuration = 1.minute

  private val ResnapDueKey = "ResnapDue"
  private val ResnapCheckKey = "ResnapCheck"

  /** How long the `resnaps`-th SNAP re-sync in a row, with no block imported in between, waits before SNAP starts:
    * nothing for the first [[ResnapsBeforeBackoff]], then [[ResnapBackoffBase]], doubling each time, up to
    * [[ResnapBackoffCap]].
    */
  def resnapBackoff(resnaps: Int): FiniteDuration =
    if resnaps <= ResnapsBeforeBackoff then Duration.Zero
    else
      val doublings = (resnaps - ResnapsBeforeBackoff - 1).min(16)
      (ResnapBackoffBase * (1L << doublings)).min(ResnapBackoffCap)

  /** How long a regular-sync start tries the chain insert lock for the operator's chain-weight seeds (#1654). Block
    * commits hold it shared for a block, and the chain-weight pass's final step exclusively for a few blocks.
    */
  val SeedLockWait: FiniteDuration = 2.seconds

  /** Whether a missing contract code at import may escalate to a bulk bytecode recovery.
    *
    *   - Only a node whose state came from SNAP: on a node that synced by executing blocks (ETC, Mordor), missing code
    *     means a corrupt database, and a scan of the whole state trie would pause a PoW node for nothing the scan can
    *     repair. It keeps fetching that hash alone.
    *   - Not once the failure cap is reached. NOTE the cap is permanent: three bulk recoveries that failed for a
    *     TRANSIENT reason (no snap peers, say) switch the startup scan off for good, and only single-hash fetching
    *     remains. Clear `BulkBytecodeRecoveryFailures` in the database to re-enable it.
    */
  def bulkCodeRecoveryAllowed(snapSyncDone: Boolean, failures: Int): Boolean =
    snapSyncDone && failures < MaxBulkBytecodeRecoveryFailures

  /** Sealed protocol for the top-level sync orchestrator (ROOT-a narrowing, Phase 1; OQ-5 complete).
    *
    * This ADT covers the messages SyncController OWNS: self/timer ticks, death-watch termination markers, and the
    * sync-protocol queries now routed via `WrappedSyncProtocol`. Heterogeneous external case classes still arrive from
    * many Classic senders (SNAPSyncController, PivotHeaderBootstrap, RegularSync.ProgressProtocol,
    * ForkChoiceManager.BeaconHead, NetworkPeerManagerActor, the recovery actors, CombinedRecoveryScanActor) — those are
    * NOT yet members of this Command ADT; they arrive via `WrappedExternal`. `SyncProtocol.*` messages carry typed
    * `replyTo` fields and arrive via `WrappedSyncProtocol`; Classic sender() is no longer used.
    */
  sealed trait Command

  // `GetProgress` is an internal/unused remnant kept for symmetry; the canonical status query is SyncProtocol.GetStatus
  // wrapped in WrappedSyncProtocol with a typed replyTo field.
  case object GetProgress extends Command

  private case object PollRecoveryPeers extends Command
  // Self-ping: the recovery recent-root header bootstrap for this generation took too long → decline the roll.
  private case class RecentRootTimeout(generation: Int) extends Command
  // spec 004 (Decoupled Heal Serve-Root) T012: self-ping for the HEALING serve-root header bootstrap. Distinct
  // from RecentRootTimeout so the healing serve-root request never contends with storage recovery's requester.
  private case class HealingServeRootTimeout(generation: Int) extends Command

  // Death-watch markers (replace Classic `context.watch` + `Terminated(ref)`). Each watched child gets a distinct
  // marker carrying its Classic ref so the handler can match the specific child that died.
  private case class SnapSyncTerminated(ref: TypedActorRef[SNAPSyncController.Command]) extends Command
  // §7c-D4: STOP-AND-ALERT death-watch for SNAPSyncController while it is actively syncing (runningSnapSync /
  // runningPivotHeaderBootstrap). A SNAP crash here corrupts in-flight session state; restart is unsafe. Registered at
  // spawn; replaced by the benign SnapSyncTerminated watch at the backfill transition, and unwatched before every
  // intentional ctx.stop(snapSync). Distinct marker so an unexpected death loudly alerts instead of being swallowed by
  // isInternalMarker (which silently drops SnapSyncTerminated).
  private case object SnapSyncCriticalFailure extends Command
  private case class RegularSyncTerminated(ref: TypedActorRef[RegularSync.Command]) extends Command
  // H3: a re-SNAP's wait is over (regular sync ran meanwhile); and the check, while the count stands, for a block
  // imported since, which drops the count and any re-SNAP waiting.
  private case class ResnapDue(blockNumber: BigInt) extends Command
  private case object ResnapCheck extends Command
  // Spec 018 C5a part 7b: the state is to be given up. Sent by the controller to itself once the escalation's handler
  // has said so, so that a backfill that still runs is stopped first, as for every other restart.
  private case class StateEscalationDue(
      record: com.chipprbots.ethereum.db.storage.pathstate.StateEscalation,
      givenUpFor: Option[com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch],
      why: String
  ) extends Command
  // the clear of a state that is given up ended: done, not begun (a recovery was still running), or failed
  private case object SnapStoppedForBranchRetry extends Command
  // B-465: the clear for the branch could not be begun; asked for again
  private case object BranchRetryClearAgain extends Command
  private case class BranchRetryCleared(ended: scala.util.Try[Boolean]) extends Command
  // B-435: the checkpoint download and import, run off the actor's thread, ended
  private case class CheckpointSyncEnded(ended: scala.util.Try[Unit]) extends Command
  // spec 018 C5a part 10: what the port answered before a SNAP sync on the unified layout
  private case class SnapStartChecked(minPivotBlock: Option[BigInt], answer: scala.util.Try[SnapStartOnGuard])
      extends Command
  private case class SnapStartRecheck(minPivotBlock: Option[BigInt]) extends Command
  // spec 018 C6 (T241/T242): the snap peers are counted again (and a count that did not come is given up on), and the
  // proof-of-work wait for them is over
  private case object SnapPeersRecount extends Command
  private case object SnapPeersWaitOver extends Command

  private case class StateClearEnded(
      record: com.chipprbots.ethereum.db.storage.pathstate.StateEscalation,
      givenUpFor: Option[com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch],
      cleared: scala.util.Try[Boolean]
  ) extends Command
  private case class ResumerTerminated(ref: TypedActorRef[ChainDownloader.Command]) extends Command
  // spec 023 S5b-1: a child the pause stopped has terminated; and the waits after the children (the import lock, the
  // writes they ran off their threads, the background passes) are over
  private case class PauseChildStopped(path: ActorPath) extends Command
  private case class PauseQuiet(generation: Int, outcome: scala.util.Try[Unit]) extends Command
  // the bound on a pause's wait for the quiet (`pauseQuiesceTimeout`) has passed
  private case class PauseQuiesceTimedOut(generation: Int) extends Command
  private val PauseQuiesceKey = "PauseQuiesce"

  /** How long a pause waits for the stopped sync to go quiet before it gives up, answering nothing (spec 023 S5b-1). */
  val PauseQuiesceTimeout: FiniteDuration = FiniteDuration(5, java.util.concurrent.TimeUnit.MINUTES)
  private case class BytecodeRecoveryTerminated(ref: TypedActorRef[BytecodeRecoveryActor.Command]) extends Command
  private case class StorageRecoveryTerminated(ref: TypedActorRef[StorageRecoveryActor.Command]) extends Command

  // ── Phase 2 (ROOT-b): wrappers for heterogeneous external messages ──────────────────────────────────────
  //
  // SyncController is the central sync hub: it receives raw case classes from many senders that do NOT share a common
  // sealed trait (`SNAPSyncController.SnapSyncFinalized`, `PivotHeaderBootstrap.Completed`,
  // `RegularSync.ProgressProtocol.ImportedBlock`, `ForkChoiceManager.BeaconHead`, `NetworkPeerManagerActor.*`, the
  // recovery actors, `ChainDownloader.*`, plus `SyncProtocol.*` from JSON-RPC asks). Introducing per-source umbrella
  // traits would require editing those (mostly still-Classic or mid-S3-migration) child files — out of ROOT-b scope.
  //
  // Phase 2 therefore uses TWO wrappers, mirroring the (since removed) FastSync actor (commit e41f50b7d) but with one
  // umbrella for the sender-independent traffic:
  //
  //   1. `WrappedExternal(msg: Any)` — every CHILD-ORIGINATED, fire-and-forget message (no `sender()` needed). A single
  //      `ctx.messageAdapter[Any]` is registered in `apply()`; we hand its `.toClassic` ref to children as their
  //      `replyTo`/listener (instead of the bare self-ref Classic adapter), so each child reply arrives as `WrappedExternal`.
  //      The handler unwraps and dispatches on the payload type — the existing match arms move under
  //      `case WrappedExternal(msg) => msg match { ... }`. Forwarding catch-alls inside that block still work because
  //      the parent is the message's destination, not a relay needing the original sender.
  //
  //   2. `WrappedSyncProtocol(msg)` — EXTERNAL-SENDER ask / reply-dependent traffic. The JSON-RPC layer sends
  //      `SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))` via Typed ask; each `SyncProtocol.*`
  //      message carries a typed `replyTo: ActorRef[ReplyType]` field. The handler replies directly to `msg.replyTo`
  //      — no `ctx.toClassic.sender()` required. The OQ-5 Classic ask path has been fully eliminated.
  // INFO-4/INFO-11: concrete message types currently routed through WrappedExternal (child fire-and-forget only).
  // Each child uses a narrow per-type adapter declared in apply(). Update this list when new
  // child reply types are added or removed.
  //
  //   From SNAPSyncController (child reply-target = snapAdapter via Typed spawn):
  //     SNAPSyncController.SnapSyncFinalized, SNAPSyncController.Done,
  //     SNAPSyncController.RequestHealingServeRoot, SNAPSyncController.StartRegularSyncBootstrap,
  //     SNAPSyncController.StartRegularSyncBootstrapByHash, SNAPSyncController.BootstrapComplete,
  //     SNAPSyncController.PivotBootstrapFailed, SyncProtocol.HealingImpossible, SyncProtocol.Status.Progress
  //
  //   From PivotHeaderBootstrap (replyTo = pivotBootstrapAdapter — §8k-G4e narrow typed adapter):
  //     PivotHeaderBootstrap.Completed, PivotHeaderBootstrap.Failed
  //
  //   From NetworkPeerManagerActor (reply-target = handshakedPeersAdapter, via GetHandshakedPeersCmd):
  //     NetworkPeerManagerActor.HandshakedPeers
  //     NetworkPeerManagerActor.CalibrateChainWeightFromPeer (RegisterChainWeightCalibrationTarget)
  //
  //   From ForkChoiceManager (listener = fcmAdapter):
  //     ForkChoiceManager.BeaconHead
  //
  //   From RegularSync, CombinedRecoveryScanActor, ChainDownloader (child replies forwarded):
  //     RegularSync.ProgressProtocol.*, recovery scanner events
  //
  //   From NPMA SNAP routing during recovery (§8k-G4c): no SNAPSyncController is live; SyncController
  //   is registered as the SNAP target and relays responses to the recovery coordinators:
  //     SNAPSyncController.ByteCodesResponse  → BytecodeRecoveryActor.ForwardByteCodesResponse
  //     SNAPSyncController.StorageRangesResponse → StorageRecoveryActor.ForwardStorageRangesResponse
  //     SNAPSyncController.AccountRangeResponse, TrieNodesResponse → dropped (not used in recovery)
  final private[sync] case class WrappedExternal(msg: Any)
      extends Command // Any: Pekko messageAdapter boundary — Classic msgs arrive untyped
  // Public: external callers (JSON-RPC layer, miner, NodeBuilder startup) construct this to wrap their raw
  // SyncProtocol.* messages so they survive the Behavior[Command] boundary. Each SyncProtocol.* message carries a
  // typed `replyTo` field; the handler unwraps and replies directly to `msg.replyTo`.
  final case class WrappedSyncProtocol(msg: SyncProtocol.SyncProtocolMsg) extends Command

  // scalastyle:off parameter.number
  def apply(
      blockchain: Blockchain,
      blockchainReader: BlockchainReader,
      blockchainWriter: BlockchainWriter,
      appStateStorage: AppStateStorage,
      evmCodeStorage: EvmCodeStorage,
      stateStorage: StateStorage,
      flatSlotStorage: FlatSlotStorage,
      fastSyncStateStorage: FastSyncStateStorage,
      consensus: ConsensusAdapter,
      validators: Validators,
      peerEventBus: TypedActorRef[com.chipprbots.ethereum.network.PeerEventBusActor.Command],
      pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[
        com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
      ],
      blockTopic: org.apache.pekko.actor.typed.ActorRef[
        org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
      ],
      ommersPool: org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.ommers.OmmersPool.Command],
      networkPeerManager: TypedActorRef[com.chipprbots.ethereum.network.NetworkPeerManagerActor.Command],
      blacklist: Blacklist,
      syncConfig: SyncConfig,
      configBuilder: BlockchainConfigBuilder,
      messConfig: Option[MESSConfig] = None,
      forkChoiceManagerOpt: Option[ForkChoiceManager] = None,
      externalSchedulerOpt: Option[Scheduler] = None,
      reorgState: ReorgStateHandler = ReorgStateHandler.NoOp,
      txGossipGate: com.chipprbots.ethereum.transactions.TxGossipGate =
        com.chipprbots.ethereum.transactions.TxGossipGate.alwaysOpen,
      backgroundAuditEnabled: Boolean = BackgroundAudit.enabledInNodeConfig,
      // This node's own `fukuii` configuration (B-796): SNAP's settings (`sync`) and the datadir its task files live
      // under, as the node was built with them rather than the process-global `Config`. Unit fixtures keep the
      // process's.
      nodeConfig: com.typesafe.config.Config = Config.config,
      // #1654: the one-time chain-weight pass. On in production; unit fixtures that set inconsistent weights on purpose,
      // and test something else, turn it off so it does not repair them under the test.
      chainWeightReconcileOn: Boolean = true,
      // Spec 027 slice 4a: the node's peer scorer, handed to every PeersClient and to the SNAP controller's request
      // tracker. Observation only; None where nothing scores (unit fixtures).
      peerScoringManager: Option[PeerScoringManager] = None,
      // Spec 018 C5a part 7b: what a state is given up with. None on the hash layout.
      stateEscalation: Option[StateEscalationPort] = None,
      // Spec 018 C5a part 10: a sync on the unified layout, its hand-off and the check before SNAP. None on the hash
      // layout.
      pathLiveSync: Option[PathLiveSyncPort] = None,
      // Spec 030 FR-040: the client of `checkpoint-sync-url`, from the outbound TLS factory on the profile
      // `checkpoint-sync-tls-profile` names; built only when a download is due, and a profile that does not load is
      // the download's failure.
      checkpointHttpClient: () => Either[String, java.net.http.HttpClient] = () =>
        Right(com.chipprbots.ethereum.blockchain.checkpoint.CheckpointDownloader.defaultHttpClient),
      // The head the tx pool was last reset to, the node's one, shared with the Engine API's fork choice (B-515).
      txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead = new com.chipprbots.ethereum.transactions.TxPoolHead,
      // Spec 018 C9a PR5: the stores the history prune and the transaction-index window work on, and their settings.
      // None where nothing prunes (unit fixtures): no maintenance is ever started.
      historyStores: Option[com.chipprbots.ethereum.db.storage.history.HistoryStores] = None,
      historySettings: com.chipprbots.ethereum.db.storage.history.HistorySettings =
        com.chipprbots.ethereum.db.storage.history.HistorySettings.Default,
      // Test seam: the behavior of the standalone backfill resumer, given the ref it reports `Done` to. None (always, in
      // production) spawns the real `ChainDownloader`.
      resumerBehavior: Option[
        TypedActorRef[snap.ChainDownloader.Done.type] => Behavior[snap.ChainDownloader.Command]
      ] = None,
      // Regular sync's import lock, ONE per node (#1705): this controller's own, made here. A parameter only so that a
      // test can hold it as an import under way would (spec 023 S5b-1).
      importLock: ImportLock = ImportLock(),
      // Spec 023 S5b-1: the writes the sync's actors run off their threads, counted, which a pause waits for. This
      // controller's own, made here; a parameter only so that a test can hold one.
      offActorWrites: OffActorWrites = new OffActorWrites,
      // Spec 023 S5b-1: how long a pause waits for the stopped sync to go quiet before it answers nothing.
      pauseQuiesceTimeout: FiniteDuration = PauseQuiesceTimeout,
      // Spec 023 S5b-2: the node's fence, handed to regular sync's importers (a sealed block is refused while it is up)
      fence: FenceState = FenceState.Never,
      // B-860: the checkpoint import and the combined recovery scan mark themselves here while they run, so that a
      // fence asked meanwhile is refused `busy` rather than wait for them at its pause
      unpausable: com.chipprbots.ethereum.utils.UnpausableWork = new com.chipprbots.ethereum.utils.UnpausableWork
  ): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        val impl = new Impl(
          ctx,
          timers,
          blockchain,
          blockchainReader,
          blockchainWriter,
          appStateStorage,
          evmCodeStorage,
          stateStorage,
          flatSlotStorage,
          fastSyncStateStorage,
          consensus,
          validators,
          peerEventBus,
          pendingTransactionsManager,
          blockTopic,
          ommersPool,
          networkPeerManager,
          blacklist,
          syncConfig,
          configBuilder,
          messConfig,
          forkChoiceManagerOpt,
          externalSchedulerOpt,
          reorgState,
          txGossipGate,
          backgroundAuditEnabled,
          nodeConfig,
          chainWeightReconcileOn,
          peerScoringManager,
          stateEscalation,
          pathLiveSync,
          checkpointHttpClient,
          txPoolHead,
          historyStores,
          historySettings,
          resumerBehavior,
          importLock,
          offActorWrites,
          pauseQuiesceTimeout,
          fence,
          unpausable
        )
        impl.setup()
        impl.withPostStop(impl.idle())
      }
    }
  // scalastyle:on parameter.number

  // scalastyle:off number.of.methods
  // scalastyle:off parameter.number
  private class Impl(
      ctx: ActorContext[Command],
      timers: TimerScheduler[Command],
      blockchain: Blockchain,
      blockchainReader: BlockchainReader,
      blockchainWriter: BlockchainWriter,
      appStateStorage: AppStateStorage,
      evmCodeStorage: EvmCodeStorage,
      stateStorage: StateStorage,
      flatSlotStorage: FlatSlotStorage,
      fastSyncStateStorage: FastSyncStateStorage,
      consensus: ConsensusAdapter,
      validators: Validators,
      peerEventBus: TypedActorRef[com.chipprbots.ethereum.network.PeerEventBusActor.Command],
      pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[
        com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
      ],
      blockTopic: org.apache.pekko.actor.typed.ActorRef[
        org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
      ],
      ommersPool: org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.ommers.OmmersPool.Command],
      networkPeerManager: TypedActorRef[com.chipprbots.ethereum.network.NetworkPeerManagerActor.Command],
      blacklist: Blacklist,
      syncConfig: SyncConfig,
      configBuilder: BlockchainConfigBuilder,
      messConfig: Option[MESSConfig],
      forkChoiceManagerOpt: Option[ForkChoiceManager],
      externalSchedulerOpt: Option[Scheduler],
      reorgState: ReorgStateHandler,
      // Closed while SNAP or state recovery runs (no complete state to validate a peer tx against), opened when
      // regular sync takes over; regular sync marks the node synced once it reaches the network's best block.
      txGossipGate: com.chipprbots.ethereum.transactions.TxGossipGate,
      backgroundAuditEnabled: Boolean,
      nodeConfig: com.typesafe.config.Config,
      chainWeightReconcileOn: Boolean,
      peerScoringManager: Option[PeerScoringManager],
      stateEscalation: Option[StateEscalationPort],
      pathLiveSync: Option[PathLiveSyncPort],
      checkpointHttpClient: () => Either[String, java.net.http.HttpClient],
      txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead,
      historyStores: Option[com.chipprbots.ethereum.db.storage.history.HistoryStores],
      historySettings: com.chipprbots.ethereum.db.storage.history.HistorySettings,
      resumerBehavior: Option[TypedActorRef[snap.ChainDownloader.Done.type] => Behavior[snap.ChainDownloader.Command]],
      // #1705: regular sync's import lock, ONE for the node's life. Every RegularSync started here and every importer it
      // spawns take this same one, so an import that a stopped importer, or a stopped RegularSync (`ctx.stop` stops
      // neither's running import), left running ends before a new importer reads its start block or imports.
      importLock: ImportLock,
      offActorWrites: OffActorWrites,
      pauseQuiesceTimeout: FiniteDuration,
      fence: FenceState,
      unpausable: com.chipprbots.ethereum.utils.UnpausableWork
  ):
    // scalastyle:on parameter.number

    // Plain SLF4J logger (safe from any thread — used inside scheduled callbacks below).
    private val log = org.slf4j.LoggerFactory.getLogger(getClass)

    // Generation counters for actor names to prevent Pekko name collisions
    // (context.stop is async — new actors can race with still-stopping ones).
    private var bootstrapGeneration: Long = 0
    private var syncGeneration: Long = 0
    // Spec 018 C9 d5 (a), V-B6: the chain downloaders a history intent is routed to, as they were spawned; each is used
    // only while it is a live child of this actor (routeHistoryIntent)
    private var historySnapSync: Option[TypedActorRef[SNAPSyncController.Command]] = None
    private var historyResumer: Option[TypedActorRef[snap.ChainDownloader.Command]] = None

    // B-015: the peers client of the regular sync that runs, or ran last. Each start spawns its own, named by its
    // generation, and nothing stopped it with its regular sync: one leaked per restart, each subscribed to the peer
    // event bus, and every re-SNAP, bulk recovery or unexpected stop of RegularSync is a restart.
    private var regularSyncPeersClient: Option[TypedActorRef[PeersClient.Command]] = None

    // #1654: the one-time chain-weight pass (ChainWeightReconcile), a fiber off the critical path. `chainWeightEpoch` is
    // superseded by everything that must win over a running pass (a SNAP start, a seed, a calibration write, this
    // actor's stop), through a monitor the pass also takes for its saves and its final batch, so it never sets the
    // marker or saves a place over what superseded it. That monitor is held for one small commit at a time: nothing on
    // this thread waits behind a repair.
    private val chainWeightEpoch = new ChainWeightReconcile.Epoch
    // One pass at a time (a new pass waits for a superseded one to end), and the running one with its "ended" flag.
    private val chainWeightPassLock: cats.effect.std.Mutex[IO] =
      cats.effect.std.Mutex.in[cats.effect.SyncIO, IO].unsafeRunSync()
    private var chainWeightPass
        : Option[(() => scala.concurrent.Future[Unit], java.util.concurrent.atomic.AtomicBoolean)] =
      None
    private val chainWeightLog = org.slf4j.LoggerFactory.getLogger(ChainWeightReconcile.LoggerName)

    // spec 022 T053: the full-trie walk off the critical path, alive exactly while regular sync is (decision 9).
    private var backgroundAudit: Option[TypedActorRef[BackgroundAudit.Command]] = None
    private var saidAuditOff: Boolean = false

    // Recovery recent-root roll (Task #5/#6): post-SNAP storage recovery asks for a recent canonical root
    // when the saved pivot has aged out of peers' serve window. We fetch a recent header via
    // PivotHeaderBootstrap (inline in `runningRecovery` — no transition into the deadlock-prone bootstrap
    // state) and reply with StorageRecoveryActor.RecentRoot. Only one request is serviced at a time.
    private var recentRootRequester: Option[TypedActorRef[StorageRecoveryActor.Command]] = None

    // H3: the block a re-SNAP waiting out its backoff starts from, while regular sync keeps running.
    private var pendingResnap: Option[BigInt] = None

    // B-351: the branch the re-SNAP waiting out its backoff is held to, where the stuck that scheduled it named one (a
    // heavier chain below the fork recovery's floor, B-346). Set with `pendingResnap`, read when it is due.
    private var pendingResnapBranch: Option[GivenUpBranch] = None

    // The codeHash that sent regular sync into a bulk bytecode recovery, until that recovery hands back to regular sync.
    private var bulkCodeRecoveryTrigger: Option[ByteString] = None
    // That recovery's scan could not run, so its failure says nothing about the code (spec 022 T050a). Read and cleared with it.
    private var recoveryScanCouldNotRun: Boolean = false
    private var recentRootBootstrap
        : Option[(TypedActorRef[PeersClient.Command], TypedActorRef[PivotHeaderBootstrap.Command])] =
      None // (peersClient, headerBootstrap)
    private var recentRootGeneration: Int = 0

    // spec 004 (Decoupled Heal Serve-Root) T012: a SEPARATE requester slot + bootstrap + generation for the HEALING
    // serve-root request, so it never contends with `recentRootRequester` (storage recovery's single slot). During
    // healing, SNAPSyncController (the child) asks for a newest-servable root via RequestHealingServeRoot; we fetch
    // a recent header with a dedicated PivotHeaderBootstrap (inline in `runningSnapSync` — no transition into the
    // deadlock-prone bootstrap state) and reply HealingServeRoot to the child. Only one is serviced at a time.
    private var healingServeRootRequester: Option[TypedActorRef[SNAPSyncController.Command]] = None

    /** The peers this controller's own bootstraps found on another chain than the branch a sync is bound to: the
      * healing serve-root's and the recovery's recent-root's (B-320, forge). The SNAP child holds those its pivot
      * bootstraps found; these are held here, and only held: a miss of a bootstrap that is not the pivot's counts
      * nothing towards the wait for a peer on the branch.
      */
    private val bootstrapOffBranch = new snap.PivotAnchor.OffBranchPeers(() => appStateStorage)

    private def snapTargetHeights(
        peers: Map[
          com.chipprbots.ethereum.network.Peer,
          com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
        ]
    ): Iterable[BigInt] =
      val now = System.currentTimeMillis()
      SyncController.snapTargetHeights(peers, peer => bootstrapOffBranch.holds(peer, now))
    private var healingServeRootBootstrap
        : Option[(TypedActorRef[PeersClient.Command], TypedActorRef[PivotHeaderBootstrap.Command])] =
      None // (peersClient, headerBootstrap)
    private var healingServeRootGeneration: Int = 0
    // Roll the download root this many blocks back from the network head — comfortably inside core-geth's
    // ~128-block snapshot serve window so peers can serve the recent root, yet recent enough that ~all
    // cold contracts' storage is unchanged since the original pivot (and thus content-identical).
    private val RecentRootMarginBlocks: BigInt = BigInt(64)

    // Latest CL-driven head hint received from ForkChoiceManager. Buffered so that when SNAP
    // sync starts (which may happen after the CL has already pushed several FCUs), the freshest
    // head is available as the pivot target. Only populated on post-merge chains where TTD is
    // configured AND a ForkChoiceManager was supplied — ETC mainnet leaves this `None` forever
    // and the existing TD-based pivot path is unaffected. Closes #1207.
    private var latestBeaconHead: Option[ForkChoiceManager.BeaconHead] = None

    // #1555: the SNAP pivot whose finalization just failed (HealingImpossible), handed to every SNAP controller spawned
    // until SNAP finalizes, so its accounts-complete recovery does not resume healing on that pivot. In memory only:
    // after a process restart the recovery may resume on it once more, then the next failure records it again.
    private var snapPivotFailedFinalization: Option[BigInt] = None

    // B-304: the hand-off's samples that stopped a sync since the last hand-off.
    private val handoffSampleFailures = new HandoffSampleFailures
    // spec 018 C5a part 10: the scheme override is said once, not at every backfill resume (forge)
    private var pathSchemeSaid = false
    // spec 018 C5a part 10: the hand-offs held back for accounts left out, since the last hand-off
    private val handoffsHeldForExcluded = new HandoffsHeldForExcluded

    // Whether SNAP should consume CL-driven pivot selection. Captured once at construction
    // because both `syncConfig` and the chain config are stable for the actor's lifetime.
    private val isPoSChain: Boolean = configBuilder.blockchainConfig.terminalTotalDifficulty.isDefined
    private val clPivotEnabled: Boolean = isPoSChain && forkChoiceManagerOpt.isDefined

    // PoS fork choice for the p2p import path, or None. Same conjunction as clPivotEnabled above, but note which half
    // does the work: a running Node always supplies a ForkChoiceManager (Node.forkChoiceManagerForSync), so the
    // OPERATIVE gate is `isPoSChain` — a configured terminal-total-difficulty, set in eth-chain.conf,
    // sepolia-chain.conf and plataberget-chain.conf and in NO PoW chain config. On ETC/Mordor/Gorgoroth this is None
    // for the life of the node, so `BranchResolution`'s PoS arm predicate is always false there. See DesignatedHead.
    // Reads the REQUESTED head, not getHeadBlockHash (executed-only, so it lags exactly when a CL-designated side
    // branch is being fetched). See ForkChoiceManager.getRequestedHeadBlockHash.
    private val designatedHeadOpt: Option[DesignatedHead] =
      if isPoSChain then forkChoiceManagerOpt.map(fcm => DesignatedHead(() => fcm.getRequestedHeadBlockHash))
      else None

    // TD calibration stats — updated by CalibrateChainWeightFromPeer handler.
    // calibrationSucceeded and networkBestTD are read by the TD_CALIBRATION_STATS periodic log
    // (future enhancement) — suppress unused warnings.
    private var tdCalibrationAttempt: Int = 0 // number of tier-3 (local chain) attempts
    @annotation.unused
    private var calibrationSucceeded: Boolean = false
    private var lastCalibrationSource: String = "NONE"
    @annotation.unused
    private var networkBestTD: BigInt = BigInt(0) // last peerTD pushed by NPA

    // ---- spec 023 S5b-1: the fence's pause ------------------------------------------------------------------------
    // Where the controller is in a pause, the asks it answers when it gets there, what it keeps for the resume, and the
    // work it pipes back to itself from off its thread that a pause waits for (`offActorWork`).
    private var pausePhase: PausePhase = PausePhase.Running
    // While Running, a pause held until `offActorWork` ends; while Pausing, the asks to answer once paused.
    private var pauseWaiters: Vector[TypedActorRef[SyncProtocol.Paused.type]] = Vector.empty
    // Resumes asked while the pause was under way, answered once it is done and the sync is started again.
    private var resumeWaiters: Vector[TypedActorRef[SyncProtocol.Resumed.type]] = Vector.empty
    // What arrived while paused that is handed to the sync the resume starts.
    private var heldForResume: Vector[Command] = Vector.empty
    // The checkpoint import, a clear of the state, the check before SNAP and the recovery scan: work this controller
    // started off its thread whose end comes back as a message. It cannot be stopped part-way, so a pause waits for it.
    private var offActorWork: Int = 0
    // Set only by a wait for the quiet that ended well: a paused controller that is not quiesced answers no pause.
    private var quiesced: Boolean = false
    // The children the pause stopped that have not terminated yet.
    private var pauseStopping: Set[ActorPath] = Set.empty
    // The prune's and the chain-weight pass's ends, and the import lock's barrier, of the pause under way.
    private var pausePasses: scala.concurrent.Future[Unit] = scala.concurrent.Future.unit
    private var pauseImportsEnded: Option[scala.concurrent.Future[Unit]] = None
    // Which wait for the quiet is current: an answer or a bound of an older one is stale.
    private var quietGeneration: Int = 0
    private var quietWaitRunning: Boolean = false
    // One-shot parts of `start()` that a resume does not do again (S5b-1, forge): the process's first start does them.
    private var everStarted: Boolean = false
    private var checkpointAttempted: Boolean = false
    private var clearDoneOnStartConsidered: Boolean = false
    // Why the sync stopped for good (`stoppedFor`), so that a resume does not start it again
    private var stoppedReason: Option[String] = None

    /** Construction-time side effects (former `preStart`). */
    def setup(): Unit =
      if clPivotEnabled then
        forkChoiceManagerOpt.foreach { fcm =>
          fcm.setListener(fcmAdapter)
          log.info(
            "Registered SyncController as ForkChoiceManager listener (post-merge chain TTD={}); " +
              "SNAP pivot will be CL-driven once first forkchoiceUpdated arrives.",
            configBuilder.blockchainConfig.terminalTotalDifficulty.get
          )
        }

    /** Former `postStop`. Attached as a `PostStop` signal handler on every behavior via `withPostStop`. */
    private def onPostStop(): Unit =
      forkChoiceManagerOpt.foreach(_.clearListener())
      stopChainWeightReconcile()
      stopHistoryMaintenance()

    /** Wrap a behavior with what runs in every state: the shared `PostStop` cleanup, so listener deregistration runs
      * from every state, and the routing of a history intent (spec 018 C9 d5 (a), V-B6), which may come in any of them
      * and must never be dropped by one that does not know it ([[routeHistoryIntent]]). Every other message passes
      * through to the state's own behavior unchanged.
      *
      * MIGRATION (W10) had narrowed this to a `BehaviorSignalInterceptor` while `aroundReceive` was an identity
      * pass-through; it intercepts that one message now.
      */
    def withPostStop(b: Behavior[Command]): Behavior[Command] =
      Behaviors.intercept(() =>
        new org.apache.pekko.actor.typed.BehaviorInterceptor[Command, Command]:
          override def aroundReceive(
              c: org.apache.pekko.actor.typed.TypedActorContext[Command],
              msg: Command,
              target: org.apache.pekko.actor.typed.BehaviorInterceptor.ReceiveTarget[Command]
          ): Behavior[Command] =
            unwrap(msg) match
              // forge N3: nothing of a sync that is pausing or paused writes an intent; its downloader is stopped
              case SyncProtocol.RecordHistoryCutoff(cutoff, _) if pausePhase != PausePhase.Running =>
                log.warn(
                  "[SYNC-PAUSE] dropped the intent to record the history cutoff {}: sync is paused, and it is not written",
                  cutoff.describe
                )
                Behaviors.same
              case SyncProtocol.RecordHistoryCutoff(cutoff, replyTo) =>
                routeHistoryIntent(cutoff, replyTo)
                Behaviors.same
              // spec 023 S5b-1: the pause and the resume are the controller's, whatever state it is in
              case SyncProtocol.Pause(replyTo)  => pause(replyTo)
              case SyncProtocol.Resume(replyTo) => resume(replyTo)
              // a pause's own message, left over once a resume has ended it
              case _: PauseChildStopped | _: PauseQuiet | _: PauseQuiesceTimedOut if pausePhase == PausePhase.Running =>
                Behaviors.same
              case m =>
                if endsOffActorWork(m) then offActorWorkEnded(m)
                val next = target(c, msg)
                // A pause held for work off this thread: once that work has ended and its end is handled, the pause
                // begins, and stops whatever that end started.
                if pausePhase == PausePhase.Running && pauseWaiters.nonEmpty && offActorWork == 0 &&
                  org.apache.pekko.actor.typed.Behavior.isAlive(next)
                then beginPause()
                else next
          override def aroundSignal(
              c: org.apache.pekko.actor.typed.TypedActorContext[Command],
              signal: org.apache.pekko.actor.typed.Signal,
              target: org.apache.pekko.actor.typed.BehaviorInterceptor.SignalTarget[Command]
          ): Behavior[Command] =
            if signal == PostStop then onPostStop()
            target(c, signal)
      )(b)

    /** The intent write of a history cutoff, to the chain downloader that is alive (spec 018 C9 d5 (a), V-B6): the SNAP
      * sync's (it hands it to its downloader, or writes it with none), else this controller's backfill resumer; with
      * neither alive, written here. This actor spawns both, so with neither a live child no downloader can be storing
      * meanwhile: no check-then-act race. The answer goes to `replyTo` from whichever writes it. An intent from a SNAP
      * sync that is not the live one is dropped, unanswered: its sender is gone or going
      * ([[SyncController.intentOfAnotherSnapSync]]).
      */
    private def routeHistoryIntent(
        cutoff: com.chipprbots.ethereum.db.storage.history.HistoryCutoff,
        replyTo: TypedActorRef[com.chipprbots.ethereum.db.storage.history.HistoryIntent.Recorded]
    ): Unit =
      def alive(ref: TypedActorRef[?]): Boolean = ctx.children.exists(_.path == ref.path)
      val liveSnap = historySnapSync.filter(alive)
      if SyncController.intentOfAnotherSnapSync(replyTo.path, ctx.self.path, liveSnap.map(_.path)) then
        log.warn(
          "[HISTORY] dropped the intent to record the history cutoff {} from {}, a SNAP sync this controller has " +
            "replaced or stopped: it is not written for the sync that runs now",
          cutoff.describe,
          replyTo.path.parent.name
        )
      else
        liveSnap match
          case Some(snapSync) => snapSync ! SNAPSyncController.RecordHistoryCutoff(cutoff, replyTo)
          case None =>
            historyResumer.filter(alive) match
              case Some(resumer) => resumer ! snap.ChainDownloader.RecordHistoryCutoff(cutoff, replyTo)
              case None =>
                replyTo ! com.chipprbots.ethereum.db.storage.history.HistoryIntent
                  .write(appStateStorage, cutoff, SyncController.IntentWriter)

    /** Classic scheduler passed to SNAPSyncController, which manages its own scheduled callbacks. Inline `scheduleOnce`
      * calls use `ctx.system.scheduler` directly. Self-Command timers use `timers`.
      */
    def scheduler: Scheduler = externalSchedulerOpt.getOrElse(ctx.system.classicSystem.scheduler)

    /** Phase 2 (ROOT-b) unwrap shim. Each behavior receives `Command`; the heterogeneous external traffic is wrapped
      * (`WrappedExternal` via the message adapter, `WrappedSyncProtocol` constructed by callers). Unwrapping to the raw
      * payload here lets the existing per-behavior match arms (which key on the concrete external types and on the
      * internal `Command` markers) stay unchanged. Internal Commands (timers, death-watch markers, status queries) fall
      * through the wildcard and match themselves. `WrappedSyncProtocol` preserves the ask `sender()` because callers
      * `.tell` it with the original sender; `WrappedExternal` is fire-and-forget (its arms never read `sender()`).
      */
    /** B-435: the generic "syncing" answer, from the stored progress alone, for a state that does no sync of its own.
      */
    private def replySyncing(replyTo: TypedActorRef[SyncProtocol.Status]): Unit =
      replyTo ! SyncProtocol.Status.Syncing(
        startingBlockNumber = appStateStorage.getSyncStartingBlock(),
        blocksProgress = SyncProtocol.Status.Progress(appStateStorage.getBestBlockNumber(), BigInt(0)),
        stateNodesProgress = None
      )

    private def unwrap(cmd: Command): Any = cmd match // Any: returns Classic msg from WrappedExternal
      case WrappedExternal(m)     => m
      case WrappedSyncProtocol(m) => m
      case m                      => m

    // §8k-G3: per-child narrow typed adapters. Each wraps into WrappedExternal. Pekko's adapter
    // routing table is keyed by Class[T] per actor; multiple adapters on the same ActorContext
    // share the same mailbox. SyncController's unwrap() / WrappedExternal dispatch is UNCHANGED.
    val bytecodeRecoveryAdapter: TypedActorRef[BytecodeRecoveryActor.SyncControllerMsg] =
      ctx.messageAdapter[BytecodeRecoveryActor.SyncControllerMsg](WrappedExternal.apply)
    val storageRecoveryAdapter: TypedActorRef[StorageRecoveryActor.SyncControllerMsg] =
      ctx.messageAdapter[StorageRecoveryActor.SyncControllerMsg](WrappedExternal.apply)
    val combinedScanAdapter: TypedActorRef[CombinedRecoveryScanActor.CombinedScanComplete] =
      ctx.messageAdapter[CombinedRecoveryScanActor.CombinedScanComplete](WrappedExternal.apply)
    val pivotBootstrapAdapter: TypedActorRef[PivotHeaderBootstrap.Reply] =
      ctx.messageAdapter[PivotHeaderBootstrap.Reply](WrappedExternal.apply)
    val chainDownloaderAdapter: TypedActorRef[snap.ChainDownloader.Done.type] =
      ctx.messageAdapter[snap.ChainDownloader.Done.type](WrappedExternal.apply)
    // §8k-G3-SSC: narrow typed adapter for SNAPSyncController's 7 reply types (6 in SSC companion +
    // SyncProtocol.HealingImpossible), all sharing the SyncControllerReply marker trait.
    val snapAdapter: TypedActorRef[SyncProtocol.SyncControllerReply] =
      ctx.messageAdapter[SyncProtocol.SyncControllerReply](WrappedExternal.apply)
    // §8k-G4a: narrow typed adapter for ForkChoiceManager's single reply type.
    val fcmAdapter: TypedActorRef[ForkChoiceManager.BeaconHead] =
      ctx.messageAdapter[ForkChoiceManager.BeaconHead](WrappedExternal.apply)
    // §8k-G4b: narrow typed adapter registered with NPMA as the chain-weight calibration target.
    // NPMA pushes SyncProtocol.CalibrateChainWeightFromPeer here on TD-PROXY-GAP / timed calibration;
    // it arrives as WrappedExternal and is dispatched by the existing CalibrateChainWeightFromPeer arm.
    val cwCalibrationAdapter: TypedActorRef[SyncProtocol.CalibrateChainWeightFromPeer] =
      ctx.messageAdapter[SyncProtocol.CalibrateChainWeightFromPeer](WrappedExternal.apply)
    // §8k-G4d: narrow typed adapter for NetworkPeerManagerActor's HandshakedPeers reply.
    // All 3 GetHandshakedPeersCmd call sites use this so the replyTo field is
    // TypedActorRef[HandshakedPeers] rather than TypedActorRef[Any].
    val handshakedPeersAdapter: TypedActorRef[
      com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers
    ] =
      ctx.messageAdapter[com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers](
        WrappedExternal.apply
      )
    // §8k-G4e-final: narrow typed adapter for NPMA SNAP response routing during post-SNAP recovery.
    // No SNAPSyncController exists during recovery; SyncController registers itself as the SNAP target
    // so NPMA routes ByteCodesResponse / StorageRangesResponse here via WrappedExternal dispatch.
    // NPMA calls .toTyped[SNAPSyncController.Command] on the Classic bridge, so the adapter must cover
    // SNAPSyncController.Command (common supertype of all SNAP protocol messages).
    val recoverySnapAdapter: TypedActorRef[SNAPSyncController.Command] =
      ctx.messageAdapter[SNAPSyncController.Command](WrappedExternal.apply)

    /** How the SNAP header download checks headers on this chain: on proof-of-work chains, validated against the parent
      * by the block-import header validator (`validators.blockHeaderValidator`), with sampled seals; parent-link only
      * elsewhere.
      */
    private lazy val snapHeaderChainCheck: HeaderChainCheck =
      val check = HeaderChainCheck.forChain(configBuilder.blockchainConfig, validators.blockHeaderValidator)
      if HeaderChainCheck.isProofOfWork(configBuilder.blockchainConfig) && !check.validatesChain then
        log.warn(
          "SNAP header download on a proof-of-work chain checks parent links only: the block-import header validator " +
            s"(${validators.blockHeaderValidator.getClass.getName}) does not separate the seal from the other rules"
        )
      check

    /** The pivot bootstrap's header-only gate (extra data, gas used, and the Ethash seal on proof of work): a header
      * that fails it is not stored, and the peer that served it is blacklisted.
      */
    private lazy val snapPivotHeaderCheck: BlockHeader => Either[BlockHeaderError, BlockHeaderValid] =
      // Settled here, on the actor thread: the bootstrap runs the function on its ask callbacks' threads.
      val check = snapHeaderChainCheck
      header => check.validateHeaderOnly(header)

    /** Load SNAP sync configuration with fallback to defaults */
    private def loadSnapSyncConfig(): SNAPSyncConfig =
      val loaded =
        try SNAPSyncConfig.fromConfig(nodeConfig.getConfig("sync"))
        catch
          case e: Exception =>
            log.warn(s"Failed to load SNAP sync config, using defaults: ${e.getMessage}")
            // The constructor's default for the header hold is off (for stub-driven test suites). The shipped
            // default is on for every chain (#1654): a node on this fallback must not end SNAP with an estimated
            // pivot total difficulty.
            SNAPSyncConfig(deferChainBackfillUntilStateComplete = true)
      // Proof of work, and post-merge chains: finalisation anchors the pivot to the validated header download, so the
      // header hold cannot be turned off. A config that turns it off is overridden (with a warning) rather than refused:
      // the node stays usable, and the setting it asked for is not one it can safely run with.
      val proofOfWork = HeaderChainCheck.isProofOfWork(configBuilder.blockchainConfig)
      val (config, ignoredKeys) =
        HeaderChainCheck.enforceHeaderHold(
          loaded,
          HeaderChainCheck.headerHoldRequired(configBuilder.blockchainConfig, snapHeaderChainCheck)
        )
      val chainKind = if proofOfWork then "proof-of-work chains" else "chains with a terminal total difficulty"
      ignoredKeys.foreach { key =>
        log.warn(
          s"sync.snap-sync.$key = false is ignored on $chainKind: SNAP finalisation waits for the validated " +
            "header download to reach the pivot"
        )
      }
      val scheme = SyncController
        .snapStorageScheme(configBuilder.blockchainConfig.networkType, config.storageScheme, pathLiveSync.isDefined)
        .fold(why => throw new IllegalArgumentException(why), identity)
      if scheme != config.storageScheme && !pathSchemeSaid then
        pathSchemeSaid = true
        log.info(
          s"[STATE-PATH-LIVE] SNAP writes the path scheme on the unified state layout (configured: " +
            s"${config.storageScheme}): its hand-off commits the position families, and the hash-keyed store is never read"
        )
      // Keep the SNAP storage-task file under the datadir so it survives a reboot (/tmp does not).
      val taskFileDir = scala.util
        .Try(nodeConfig.getString("datadir"))
        .toOption
        .map(d => StorageTaskFile.dirUnder(java.nio.file.Paths.get(d)))
      config.copy(taskFileDir = taskFileDir, storageScheme = scheme)

    // ---- spec 023 S5b-1: the fence's pause and the unfence's resume -------------------------------------------------
    //
    // The gate is the controller's: `withPostStop`'s interceptor takes `Pause` and `Resume` in every state, and a
    // pausing or paused controller is in `pauseState`, which starts nothing. A pause closes the import lock, so that no
    // import or other guarded writer starts, queued ones included, then stops every child (a SNAP or heal sync, regular
    // sync and its importers, the bootstraps, the recoveries, the backfill, the audit) and the passes beside them (the
    // history prune first, then the chain-weight pass), and answers once
    //   - every stopped child has terminated (its death-watch),
    //   - the writes they ran off their threads have returned (`offActorWrites.drained`: the healed-node flush, the
    //     frontier walk, the account trie, the storage batches, the excluded-set sweeps, the Path publish, the done
    //     markers' compaction, the audit's repairs),
    //   - the holder of the import lock has ended (`ImportLock.barrier`: the mutex is FIFO), and
    //   - the chain-weight pass and the prune have ended (their cancels complete when their step under way has).
    // The wait is bounded (`pauseQuiesceTimeout`): at the bound it is given up, said at ERROR, and no `Paused` is
    // answered (fail closed). Only a wait that ended well sets `quiesced`, and a pause asked of a paused controller that
    // is not quiesced waits again. A resume never waits for the quiet: it proceeds once every child has terminated.
    // Stopping a SNAP or heal sync is what a crash does, which spec 022 makes safe: complete chains only, in atomic
    // batches, the invariant checked at every start. A resume starts from idle, as a node restart would.

    /** Whether `msg` is the end of work this controller started off its thread ([[offActorWork]]). */
    private def endsOffActorWork(msg: Any): Boolean = msg match // Any: unwrapped Classic msg
      case _: CheckpointSyncEnded                            => true
      case _: StateClearEnded                                => true
      case _: BranchRetryCleared                             => true
      case _: SnapStartChecked                               => true
      case _: CombinedRecoveryScanActor.CombinedScanComplete => true
      case _                                                 => false

    /** One end of off-thread work: the count goes down, never below nought. An end with nothing counted is a message
      * this controller did not expect (a second end of one piece of work): said, and not counted.
      */
    private def offActorWorkEnded(msg: Any): Unit = // Any: unwrapped Classic msg
      msg match
        case _: CombinedRecoveryScanActor.CombinedScanComplete =>
          unpausable.ended(com.chipprbots.ethereum.utils.UnpausableWork.RecoveryScan)
        case _ => ()
      if offActorWork > 0 then offActorWork -= 1
      else
        log.error(
          "[SYNC-PAUSE] {} ended work off this thread that was not counted as running: the count stays at nought",
          msg.getClass.getSimpleName
        )

    /** `work`, run on the blocking dispatcher, its end piped back as `ended`: counted in [[offActorWork]] until then.
      */
    private def pipeOffActor[A](work: => A)(ended: scala.util.Try[A] => Command): Unit =
      val blocking = ctx.system.dispatchers.lookup(DispatcherSelector.blocking())
      offActorWork += 1
      ctx.pipeToSelf(scala.concurrent.Future(work)(using blocking))(ended)

    /** What a pause still waits for, for the logs. */
    private def stuckWaits: String =
      val children =
        if pauseStopping.isEmpty then "none"
        else pauseStopping.map(_.name).toSeq.sorted.mkString(", ")
      s"sync actors not terminated: $children; writes off their threads in flight: ${offActorWrites.inFlight}; " +
        s"import lock held by ${importLock.heldBy.getOrElse("an import or nothing")}, ${importLock.waiting} waiting, " +
        s"its holder ended: ${pauseImportsEnded.exists(_.isCompleted)}; " +
        s"prune and chain-weight pass ended: ${pausePasses.isCompleted}"

    private def pause(replyTo: TypedActorRef[SyncProtocol.Paused.type]): Behavior[Command] =
      pausePhase match
        case PausePhase.Paused if quiesced =>
          replyTo ! SyncProtocol.Paused
          Behaviors.same
        case PausePhase.Paused =>
          // A wait that failed or timed out answered nothing; this ask waits again, as long as the first one may.
          pauseWaiters :+= replyTo
          if !quietWaitRunning then
            log.warn(s"[SYNC-PAUSE] Pause asked of a sync paused but not quiet: waiting again ($stuckWaits)")
            armQuiesceBound()
            if pauseStopping.isEmpty then startQuietWait()
          Behaviors.same
        case PausePhase.Pausing =>
          pauseWaiters :+= replyTo
          Behaviors.same
        case PausePhase.Running =>
          pauseWaiters :+= replyTo
          if offActorWork > 0 then
            log.warn(
              "[SYNC-PAUSE] Pause asked while work off this thread runs that cannot be stopped part-way (a checkpoint " +
                "import, a clear of the state, the check before SNAP or a recovery scan): it is answered once that " +
                "work has ended"
            )
            Behaviors.same
          else beginPause()

    private def resume(replyTo: TypedActorRef[SyncProtocol.Resumed.type]): Behavior[Command] =
      pausePhase match
        case PausePhase.Pausing | PausePhase.Paused if pauseStopping.nonEmpty =>
          // Nothing of the stopped sync may run beside the one the resume starts: the resume waits for their ends.
          log.warn(s"[SYNC-PAUSE] Resume waits for the stopped sync actors to terminate ($stuckWaits)")
          resumeWaiters :+= replyTo
          Behaviors.same
        case PausePhase.Pausing | PausePhase.Paused =>
          resumeNow(resumeWaiters :+ replyTo)
        case PausePhase.Running =>
          if pauseWaiters.nonEmpty then
            log.warn(
              s"[SYNC-PAUSE] Resume withdraws the pause held for work off this thread; its ${pauseWaiters.size} " +
                "ask(s) are not answered"
            )
            pauseWaiters = Vector.empty
          // A fenced start sends no Start: the resume is the start.
          val next =
            if everStarted then Behaviors.same[Command]
            else
              log.warn("[SYNC-PAUSE] Resume of a sync that was never started: it starts now")
              start()
          replyTo ! SyncProtocol.Resumed
          next

    /** Begins the pause: everything this controller runs is stopped, and the controller waits in [[pauseState]]. */
    private def beginPause(): Behavior[Command] =
      pausePhase = PausePhase.Pausing
      quiesced = false
      // First: from here no import, rewind, discard or other guarded write starts, the ones queued for the lock included
      // (they are refused once they hold it). The resume's start opens it again.
      importLock.close("the sync controller is paused")
      // Every timer is of the state the controller leaves: a re-SNAP waiting out its back-off is forgotten, as a restart
      // forgets it (`startRegularSync`), and the start after the resume arms what it needs again.
      timers.cancelAll()
      pendingResnap = None
      pendingResnapBranch = None
      // The bootstraps these slots name are children, stopped below with the rest; their requesters are stopped too.
      healingServeRootRequester = None
      healingServeRootBootstrap = None
      recentRootRequester = None
      recentRootBootstrap = None
      regularSyncPeersClient = None
      // beacon W2: a head buffered before the pause is of the sync that stopped. Only one that comes after primes the
      // sync the resume starts, and the first fork choice after the resume is announced as new.
      latestBeaconHead = None
      stopBackgroundAudit()
      // vault F6: the prune stops before its downloader's acknowledgement is ended, so that it cannot read an ended
      // acknowledgement as one given; then the downloader (a child) is stopped with the rest.
      val historyEnded = stopHistoryMaintenanceAwaited()
      historyAck.ended()
      pausePasses = stopChainWeightReconcileAwaited()
        .zip(historyEnded)
        .map(_ => ())(using scala.concurrent.ExecutionContext.parasitic)
      pauseImportsEnded = None
      pauseStopping = ctx.children.map { child =>
        ctx.unwatch(child)
        ctx.watchWith(child, PauseChildStopped(child.path))
        ctx.stop(child)
        child.path
      }.toSet
      log.warn(
        s"[SYNC-PAUSE] Pausing: ${pauseStopping.size} sync actor(s) stopped; the pause is answered once they have " +
          "terminated, the writes they ran off their threads have returned and the import under way has ended"
      )
      armQuiesceBound()
      if pauseStopping.isEmpty then startQuietWait()
      pauseState()

    /** A new wait for the quiet: an older one's answer or bound is stale from here. */
    private def armQuiesceBound(): Unit =
      quietGeneration += 1
      timers.startSingleTimer(PauseQuiesceKey, PauseQuiesceTimedOut(quietGeneration), pauseQuiesceTimeout)

    /** Every child has terminated: no actor of this sync can start a write or an import any more, so what is left is
      * waited for: the writes off their threads, the holder of the import lock, the passes.
      */
    private def startQuietWait(): Unit =
      given scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      quietWaitRunning = true
      val importsEnded =
        importLock.barrier("the sync controller's pause").unsafeToFuture()(using IORuntime.global)
      pauseImportsEnded = Some(importsEnded)
      val quiet =
        for
          _ <- pausePasses
          _ <- offActorWrites.drained()
          _ <- importsEnded
        yield ()
      val generation = quietGeneration
      ctx.pipeToSelf(quiet)(PauseQuiet(generation, _))

    /** Pausing, or paused: nothing starts. The pause's own messages are acted on; everything else is [[whilePaused]].
      */
    private def pauseState(): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      unwrap(cmd) match
        case PauseChildStopped(path) if pauseStopping.contains(path) =>
          pauseStopping -= path
          if pauseStopping.isEmpty then
            if resumeWaiters.nonEmpty then
              val resumes = resumeWaiters
              resumeNow(resumes)
            else
              if (pausePhase == PausePhase.Pausing || pauseWaiters.nonEmpty) && !quietWaitRunning then startQuietWait()
              Behaviors.same
          else Behaviors.same
        case PauseQuiet(generation, outcome) if generation == quietGeneration && quietWaitRunning =>
          quietWaitRunning = false
          timers.cancel(PauseQuiesceKey)
          outcome match
            case scala.util.Success(_) =>
              quiesced = true
              log.warn(
                "[SYNC-PAUSE] Paused: nothing the sync controller imports runs until a resume " +
                  s"(${pauseWaiters.size} ask(s) answered)"
              )
              pauseWaiters.foreach(_ ! SyncProtocol.Paused)
            case scala.util.Failure(failed) =>
              // Not answered: the fence that asked times out and stays fenced (fail closed). The sync stays stopped.
              log.error(
                "[SYNC-PAUSE] The wait for the stopped sync's last writes failed: the pause is not answered, and the " +
                  "sync stays stopped until a resume",
                failed
              )
          pauseWaiters = Vector.empty
          pausePhase = PausePhase.Paused
          Behaviors.same
        case PauseQuiesceTimedOut(generation) if generation == quietGeneration =>
          // The wait under way, if any, is stale from here: what it answers later is not taken for a quiet sync.
          quietGeneration += 1
          quietWaitRunning = false
          log.error(
            s"[SYNC-PAUSE] The sync did not go quiet within $pauseQuiesceTimeout: ${pauseWaiters.size} pause ask(s) " +
              s"not answered, and the sync stays stopped, not quiesced, until a resume ($stuckWaits)"
          )
          pauseWaiters = Vector.empty
          pausePhase = PausePhase.Paused
          Behaviors.same
        case _: PauseChildStopped | _: PauseQuiet | _: PauseQuiesceTimedOut =>
          Behaviors.same // of a wait or a child this pause no longer waits for
        case other =>
          whilePaused(other)
          Behaviors.same
    }

    /** What a pausing or paused controller does with `msg`. */
    private def whilePaused(msg: Any): Unit = msg match // Any: unwrapped Classic msg
      // Answered as syncing from the stored progress, as by every state that runs no sync of its own: never
      // NotSyncing, on which a lone miner mines, and never Stopped, on which the PoW coordinator stops mining and waits
      // with "restart the node" as its reason.
      case m: SyncProtocol.GetStatus =>
        stoppedReason match
          case Some(reason) => m.replyTo ! SyncProtocol.Status.Stopped(reason) // it had stopped for good before
          case None         => replySyncing(m.replyTo)
      // Kept, memory only, for the pivot of a SNAP sync the resume may start.
      case bh: ForkChoiceManager.BeaconHead => handleBeaconHead(bh, snapSyncOpt = None)
      case SyncProtocol.Start =>
        log.info("[SYNC-PAUSE] Start while paused: the sync starts at the resume")
      // Not stashed (forge): a sealed block is the miner's to keep or drop, and the fence stops the miner first. Said,
      // and counted.
      // A pause under a fence (spec 023 S5b-2) counts the block as the fence's: the reason it is refused.
      case SyncProtocol.MinedBlock(block) if fence.isFenced =>
        RegularSyncMetrics.incrementMinedBlocksDropped(RegularSyncMetrics.MinedDroppedFenced)
        log.warn(
          s"[SYNC-PAUSE] A mined block was dropped: the node is fenced and sync is paused: block " +
            s"${block.header.number} (${block.header.hashAsHexString}); nothing is imported until the unfence"
        )
      case SyncProtocol.MinedBlock(block) =>
        RegularSyncMetrics.incrementMinedBlocksDropped(RegularSyncMetrics.MinedDroppedPaused)
        log.warn(
          s"[SYNC-PAUSE] A mined block was dropped while sync is paused: block ${block.header.number} " +
            s"(${block.header.hashAsHexString}); nothing is imported until a resume"
        )
      // Kept for the resume: an importer asks for it once per process (`BlockImporter.claimBulkCodeRecovery`), so a
      // dropped ask is not made again. The resume hands it to the sync it starts, which decides it as it always does.
      case m: SyncProtocol.MissingCodeNeedsBulkRecovery =>
        log.info(
          s"[SYNC-PAUSE] A bulk bytecode recovery asked for at block ${m.blockNumber} is kept for the resume"
        )
        heldForResume = heldForResume.filterNot {
          case WrappedSyncProtocol(_: SyncProtocol.MissingCodeNeedsBulkRecovery) => true
          case _                                                                 => false
        } :+ WrappedSyncProtocol(m)
      // Dropped: a state is never given up while paused, and the watch tells the verdict again each time a fork choice
      // or a branch is refused, so the sync after the resume hears it again if it still holds.
      case _: SyncProtocol.StateEscalationRequested | _: StateEscalationDue =>
        log.info("[SYNC-PAUSE] A verdict to give the state up was dropped while paused: told again if it still holds")
      // Dropped: a re-SNAP clears the done flags, which never happens while paused; the importer reports it again.
      case m: SyncProtocol.RegularSyncStuck =>
        log.info(s"[SYNC-PAUSE] Regular sync's stuck report at block ${m.blockNumber} was dropped while paused")
      // Dropped: it comes again with the next handshake, and the regular sync the resume starts asks for it in 30 s.
      case _: SyncProtocol.CalibrateChainWeightFromPeer =>
        log.debug("[SYNC-PAUSE] A chain-weight calibration was dropped while paused")
      // Everything else is of a sync that was stopped (its children's reports, their timers, their death-watch marks).
      case other =>
        log.debug("[SYNC-PAUSE] Dropped while paused: {}", other.getClass.getSimpleName)

    /** The resume: the sync starts again from idle ([[start]] skips the first start's one-shot overrides and opens the
      * import lock), what was kept is handed to it, and the asks are answered. A sync that had stopped for good stays
      * stopped. Every stopped child has terminated; the quiet is not waited for, and a resume before it is said at
      * ERROR.
      */
    private def resumeNow(waiters: Vector[TypedActorRef[SyncProtocol.Resumed.type]]): Behavior[Command] =
      if !quiesced then
        log.error(
          s"[SYNC-PAUSE] Resumed before the stopped sync was quiet: what still runs of it runs beside the new one " +
            s"($stuckWaits)"
        )
      if pauseWaiters.nonEmpty then
        log.warn(s"[SYNC-PAUSE] Resume ends the pause: its ${pauseWaiters.size} ask(s) are not answered")
      quietGeneration += 1
      quietWaitRunning = false
      timers.cancel(PauseQuiesceKey)
      pauseWaiters = Vector.empty
      resumeWaiters = Vector.empty
      pausePhase = PausePhase.Running
      quiesced = false
      log.warn("[SYNC-PAUSE] Resumed: the sync starts again")
      val next = stoppedReason.fold(start())(stoppedForGood)
      heldForResume.foreach(ctx.self ! _)
      heldForResume = Vector.empty
      waiters.foreach(_ ! SyncProtocol.Resumed)
      next

    def idle(): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      val msg = unwrap(cmd)
      msg match
        case SyncProtocol.Start =>
          start()
        case bh: ForkChoiceManager.BeaconHead =>
          // Buffer for the eventual SNAP startup; idle predates startSnapSync().
          handleBeaconHead(bh, snapSyncOpt = None)
          Behaviors.same
        // B-441: JSON-RPC, the TUI and MCP are up before Start is sent, so an ask can come first. Answered as syncing,
        // never NotSyncing: the miner mines on NotSyncing (a lone miner), and must not before the sync has begun.
        case msg: SyncProtocol.GetStatus =>
          replySyncing(msg.replyTo)
          Behaviors.same
        // a controller that was not started gives no state up: said by the watch, and dropped here (beacon)
        case _: SyncProtocol.StateEscalationRequested => Behaviors.same
        case _                                        => Behaviors.unhandled
    }

    /** A sync that stopped for good (B-319, beacon on #1873): its children are stopped, and it answers what asks after
      * the sync with why, so that `eth_syncing`, the admin and MCP status calls say so rather than time out. Everything
      * else is dropped: nothing is synced until the node is started again.
      */
    def stoppedFor(reason: String): Behavior[Command] =
      stoppedReason = Some(reason)
      stoppedForGood(reason)

    private def stoppedForGood(reason: String): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      unwrap(cmd) match
        case msg: SyncProtocol.GetStatus =>
          msg.replyTo ! SyncProtocol.Status.Stopped(reason)
          Behaviors.same
        case _ => Behaviors.same
    }

    def runningSnapSync(snapSync: TypedActorRef[SNAPSyncController.Command]): Behavior[Command] = Behaviors.receive {
      (_, cmd) =>
        val msg = unwrap(cmd)
        msg match
          case SnapSyncCriticalFailure =>
            // §7c-D4: STOP-AND-ALERT — SNAP controller crashed mid-sync. In-flight SNAP session state is corrupt;
            // restart is unsafe. Stop the controller (and the node sync tree) so ops alerting (CRITICAL) triggers a
            // controlled restart rather than a silent degraded state.
            log.error("CRITICAL actor stopped unexpectedly — node restart required: {}", "snap-sync")
            Behaviors.stopped
          case StartRegularSyncBootstrap(targetBlock) =>
            log.info(s"SNAP sync requested bootstrap to pivot ${targetBlock}")

            // Prefer a header-only bootstrap: SNAP only needs the pivot header (stateRoot).
            bootstrapGeneration += 1
            val gen = bootstrapGeneration
            val peersClient =
              ctx.spawn(
                Behaviors
                  .supervise(
                    PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
                  )
                  .onFailure[Throwable](
                    // PR #1378: PeersClient is a sync backbone actor. No `.withMaxRestarts` —
                    // a cap would silently stop it forever and stall sync (validated live on Mordor).
                    SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
                  ),
                s"peers-client-bootstrap-$gen"
              )
            val headerBootstrap =
              ctx
                .spawn(
                  Behaviors
                    .supervise(
                      PivotHeaderBootstrap(
                        peersClient,
                        blockchainWriter,
                        targetBlock,
                        replyTo = pivotBootstrapAdapter,
                        syncConfig,
                        preferSnapPeers = true,
                        headerCheck = snapPivotHeaderCheck,
                        // B-307: after an escalation for a branch, the pivot's header is taken from a peer on it
                        branch = snap.PivotAnchor.requiredBranch(appStateStorage)
                      )
                    )
                    // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                    .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
                  s"pivot-header-bootstrap-$gen"
                )

            // spec 004 MUST-FIX: clear any in-flight healing serve-root request as part of the transition so no healing
            // bootstrap survives into runningPivotHeaderBootstrap (where its Completed/Failed/Timeout would dead-letter).
            abortHealingServeRootRequest("entering pivot header bootstrap")
            runningPivotHeaderBootstrap(peersClient, headerBootstrap, targetBlock, snapSync)

          case StartRegularSyncBootstrapByHash(headHash) =>
            // CL-driven bootstrap path (#1207): fetch the head header by hash from peers.
            // The block number isn't known until the header arrives.
            log.info(
              "SNAP requested by-hash pivot header bootstrap for {}",
              com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(headHash)
            )
            bootstrapGeneration += 1
            val gen = bootstrapGeneration
            val peersClient =
              ctx.spawn(
                Behaviors
                  .supervise(
                    PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
                  )
                  .onFailure[Throwable](
                    // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
                    SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
                  ),
                s"peers-client-bootstrap-$gen"
              )
            val headerBootstrap =
              ctx
                .spawn(
                  Behaviors
                    .supervise(
                      PivotHeaderBootstrap.applyByHash(
                        peersClient,
                        blockchainWriter,
                        headHash,
                        replyTo = pivotBootstrapAdapter,
                        syncConfig,
                        preferSnapPeers = false
                      )
                    )
                    // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                    .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
                  s"pivot-header-bootstrap-$gen"
                )
            // We pass `targetBlock = 0` as a placeholder — the bootstrap reply carries the
            // resolved `header.number`. The runningPivotHeaderBootstrap state's matching on
            // `block == targetBlock` is bypassed in by-hash mode by using a wildcard handler;
            // the resolved Completed.targetBlock is preserved when handed to SNAP via
            // BootstrapComplete.
            // spec 004 MUST-FIX: abort any in-flight healing serve-root request BEFORE entering the by-hash bootstrap.
            // With targetBlock == 0 the bootstrap's `Completed` guard accepts ANY block, so a stray healing `Completed`
            // could otherwise be mis-consumed as the pivot header. Clearing here also prevents the dead-letter wedge.
            abortHealingServeRootRequest("entering by-hash pivot header bootstrap")
            runningPivotHeaderBootstrap(peersClient, headerBootstrap, targetBlock = BigInt(0), snapSync)

          case StartPivotAncestryBootstrap(headHash, depth) =>
            // Post-merge pivot (refresh, or heal at a newer pivot): the header `depth` below the CL head, walked back
            // from it. targetBlock = 0, as for by-hash: the reply carries the pivot's number.
            log.info(
              "SNAP requested the pivot {} blocks below the CL head {}",
              depth,
              com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(headHash)
            )
            val (peersClient, headerBootstrap) = spawnAncestryBootstrap(headHash, depth)
            abortHealingServeRootRequest("entering pivot ancestry bootstrap")
            runningPivotHeaderBootstrap(peersClient, headerBootstrap, targetBlock = BigInt(0), snapSync)

          case com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.SnapSyncFinalized(pivot) =>
            log.info(
              s"SNAP state finalised at pivot=$pivot. Starting regular sync; chain backfill continues in background."
            )
            clearSnapPivotFloor()
            markChainWeightsAfterSnap(pivot)
            pathLiveSync.foreach(_.handedOff())
            // spec 004 MUST-FIX: clear the healing serve-root latch on every exit from runningSnapSync.
            abortHealingServeRootRequest("SNAP finalised — leaving snap sync")
            // SNAPSyncController already owns the live ChainDownloader child via its
            // `completedWithBackfill` state — don't spawn a duplicate standalone resumer (#1169).
            val (regularSync, _) = startRegularSync(resumeBackfill = false)
            // §7c-D4: SNAP now transitions to benign background backfill — its termination here is expected, not
            // critical. Drop the STOP-AND-ALERT critical watch and re-watch with the benign SnapSyncTerminated marker
            // (watchWith throws IllegalStateException if the prior watch message differs, so unwatch first).
            ctx.unwatch(snapSync)
            ctx.watchWith(snapSync, SnapSyncTerminated(snapSync))
            runningRegularSyncWithBackfill(regularSync, snapSync)

          case com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Done =>
            // Defensive fallback: with the post-#1162 handshake, SnapSyncFinalized always precedes Done,
            // so this branch should not normally be reached. If it is (e.g., unexpected message ordering),
            // treat as a legacy "SNAP done" signal.
            ctx.unwatch(snapSync) // §7c-D4: intentional stop — drop the critical death-watch first.
            ctx.stop(snapSync)
            log.info("SNAP sync completed (legacy Done path), transitioning to regular sync")
            // spec 004 MUST-FIX: clear the healing serve-root latch on every exit from runningSnapSync.
            abortHealingServeRootRequest("SNAP done (legacy) — leaving snap sync")
            pathLiveSync.foreach(_.handedOff()) // beacon: as at SnapSyncFinalized
            startRegularSync()._2

          case SyncProtocol.PivotOffTheBranch if stateEscalation.isDefined =>
            // The clear waits for the sync to have stopped, its header download with it (vault, forge): a cursor
            // that download wrote after the clear would put the next sync back on the chain that was just left.
            ctx.unwatch(snapSync)
            ctx.watchWith(snapSync, SnapStoppedForBranchRetry)
            ctx.stop(snapSync)
            abortHealingServeRootRequest("the sync is begun again for the branch its pivot is to be on")
            clearingForBranchRetry(stateEscalation.get)

          case SyncProtocol.HandoffSampleStopped(reason, counts, pivot) =>
            // B-304: a sample that keeps stopping the hand-off is not restarted for ever. Only the same pivot is refused
            // a second time, so a failure that is systematic would repeat on every newer pivot.
            handoffSampleFailures.stopped(reason, pivot) match
              case HandoffSampleFailures.Verdict.Restart(n) =>
                log.warn(
                  s"[HANDOFF] the hand-off's sample stopped the sync at pivot $pivot (${reason.text}), $n of " +
                    s"${HandoffSampleFailures.Bound} since the last hand-off: restarting SNAP"
                )
                restartSnapAfterFailedFinalization(snapSync)
              case HandoffSampleFailures.Verdict.NotCounted(n) =>
                log.warn(
                  s"[HANDOFF] the hand-off's sample found no state root at pivot $pivot again, as at the last stop: " +
                    "the head did not move to a root peers serve (#1555). Not counted " +
                    s"($n of ${HandoffSampleFailures.Bound} since the last hand-off): restarting SNAP"
                )
                restartSnapAfterFailedFinalization(snapSync)
              case HandoffSampleFailures.Verdict.GiveUp(n) =>
                ctx.unwatch(snapSync) // §7c-D4: intentional stop — drop the critical death-watch first.
                ctx.stop(snapSync)
                abortHealingServeRootRequest("the hand-off's sample stopped the sync too many times")
                val what =
                  if reason == com.chipprbots.ethereum.db.storage.PathHandoffSample.StopReason.RootAbsent then
                    "no counts: the root is absent"
                  else counts.describe
                log.error(
                  s"[HANDOFF] the hand-off's sample stopped the sync $n times since the last hand-off, the last at " +
                    s"pivot $pivot for ${reason.text} ($what): the rows the sync writes are not the state of its pivot, and syncing " +
                    "again does not mend that. Not restarting: the sync controller stops. A restart of the node " +
                    "begins the count again."
                )
                stoppedFor(
                  s"the hand-off's sample stopped the sync $n times since the last hand-off, the last at pivot " +
                    s"$pivot for ${reason.text} ($what); restart the node to sync again"
                )

          case SyncProtocol.HealingImpossible | SyncProtocol.PivotOffTheBranch =>
            restartSnapAfterFailedFinalization(snapSync)

          case SyncProtocol.HandoffHeldForExcluded(pivot, readFailed) =>
            val n = handoffsHeldForExcluded.held()
            val why =
              if readFailed then "the excluded set could not be read, which is taken as accounts left out"
              else "the sync left accounts out, whose storage nothing fetches on the unified layout after it"
            val said =
              s"[HANDOFF] not handing off at pivot $pivot: $why. $n in a row since the last hand-off: healing goes on"
            if n >= HandoffsHeldForExcluded.ErrorFrom then
              log.error(
                s"$said. Each restart heals from the excluded set; an account whose storage no peer serves keeps the " +
                  "node in SNAP (db.state.handoff.held.excluded.consecutive)."
              )
            else log.warn(said)
            restartSnapAfterFailedFinalization(snapSync)

          case SyncProtocol.Status.Progress(_, _) =>
            log.debug("SNAP sync in progress")
            Behaviors.same

          case bh: ForkChoiceManager.BeaconHead =>
            handleBeaconHead(bh, snapSyncOpt = Some(snapSync))
            Behaviors.same

          // spec 004 (Decoupled Heal Serve-Root) T012: the healing coordinator (via SNAPSyncController) asks for a
          // newest-servable root to fetch missing nodes against, while its completeness walk stays pinned to the walk
          // root. Fetch a recent header via a DEDICATED bootstrap slot (never the storage-recovery `recentRootRequester`)
          // and reply HealingServeRoot to the child. Run inline — no transition into the deadlock-prone bootstrap state.
          case SNAPSyncController.RequestHealingServeRoot =>
            if healingServeRootRequester.isEmpty && healingServeRootBootstrap.isEmpty then
              // Phase 2 (ROOT-b): reply to the known SNAP child ref directly rather than `ctx.toClassic.sender()`, which
              // would resolve to the message adapter now that SNAP routes through a typed adapter.
              healingServeRootRequester = Some(snapSync)
              log.info(
                "[HEAL-SERVE-ROOT] Healing requested a newest-servable root. Polling peers for the network head."
              )
              networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd(
                handshakedPeersAdapter
              )
            else log.debug("[HEAL-SERVE-ROOT] Healing serve-root request already in flight; ignoring duplicate.")
            Behaviors.same

          // Peer snapshot used both to feed snap peers and (if waiting) to start the healing serve-root bootstrap.
          case com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers(peers)
              if healingServeRootRequester.isDefined && healingServeRootBootstrap.isEmpty =>
            maybeStartHealingServeRootBootstrap(peers)
            Behaviors.same

          case PivotHeaderBootstrap.Completed(block, header) if healingServeRootRequester.isDefined =>
            val rootHex = header.stateRoot.value.take(4).toArray.map("%02x".format(_)).mkString
            log.info(s"[HEAL-SERVE-ROOT] Fetched header for block $block (root $rootHex). Replying to healing.")
            stopHealingServeRootBootstrap()
            healingServeRootRequester.foreach(
              _ ! SNAPSyncController.HealingServeRoot(block, Some(header.stateRoot))
            )
            healingServeRootRequester = None
            Behaviors.same

          case PivotHeaderBootstrap.Failed(reason, offBranch) if healingServeRootRequester.isDefined =>
            log.warn(s"[HEAL-SERVE-ROOT] Serve-root bootstrap failed ($reason). Replying None (serve root kept).")
            bootstrapOffBranch.hold(offBranch, System.currentTimeMillis())
            stopHealingServeRootBootstrap()
            healingServeRootRequester.foreach(_ ! SNAPSyncController.HealingServeRoot(0, None))
            healingServeRootRequester = None
            Behaviors.same

          // spec 004 MUST-FIX: the guard (gen == healingServeRootGeneration && requester.isDefined) makes a late timeout a
          // no-op after abortHealingServeRootRequest — abort clears the requester, and the next request bumps the generation.
          case HealingServeRootTimeout(gen)
              if gen == healingServeRootGeneration && healingServeRootRequester.isDefined =>
            log.warn("[HEAL-SERVE-ROOT] Serve-root bootstrap timed out. Replying None (serve root kept).")
            stopHealingServeRootBootstrap()
            healingServeRootRequester.foreach(_ ! SNAPSyncController.HealingServeRoot(0, None))
            healingServeRootRequester = None
            Behaviors.same

          // W3: HandshakedPeers not consumed by the guarded arm above (bootstrap already in flight, or no healing request
          // in progress) must NOT fall through to the catch-all and be forwarded to snapSync, which does not handle the
          // raw NetworkPeerManagerActor.HandshakedPeers message (it uses its own messageAdapter → WrappedHandshakedPeers).
          // Silence all remaining HandshakedPeers arrivals here (msg is already unwrapped by unwrap(cmd)).
          case com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers(_) =>
            Behaviors.same

          // Stale PivotHeaderBootstrap replies that arrive in runningSnapSync without a healing request in flight
          // (the bootstrap was stopped by abortHealingServeRootRequest before leaving runningPivotHeaderBootstrap,
          // but Pekko stopping is async so a final Completed/Failed can still be in the mailbox). Drop silently.
          case _: PivotHeaderBootstrap.Completed =>
            log.debug(
              "[HEAL-SERVE-ROOT] Stale PivotHeaderBootstrap.Completed in runningSnapSync (no healing in flight)"
            )
            Behaviors.same

          case _: PivotHeaderBootstrap.Failed =>
            log.debug("[HEAL-SERVE-ROOT] Stale PivotHeaderBootstrap.Failed in runningSnapSync (no healing in flight)")
            Behaviors.same

          case msg: SyncProtocol.GetStatus =>
            // JSON-RPC eth_syncing while SNAP is running. SSC doesn't have GetStatus in its Command ADT;
            // reply inline with a generic Syncing status so callers don't time out.
            msg.replyTo ! SyncProtocol.Status.Syncing(
              startingBlockNumber = appStateStorage.getSyncStartingBlock(),
              blocksProgress = SyncProtocol.Status.Progress(appStateStorage.getBestBlockNumber(), BigInt(0)),
              stateNodesProgress = None
            )
            Behaviors.same

          case msg if isInternalMarker(msg) =>
            // Late self/death-watch marker for a child stopped before this transition — drop silently.
            Behaviors.same
          case other =>
            log.warn("Unexpected message in runningSnapSync: {}", other.getClass.getSimpleName)
            Behaviors.same
    }

    /** A finalisation that could not hand off: SNAP is stopped and started again (`HealingImpossible`, a branch the
      * pivot is not on with no escalation under way, and a hand-off's sample below its bound).
      */
    private def restartSnapAfterFailedFinalization(
        snapSync: TypedActorRef[SNAPSyncController.Command]
    ): Behavior[Command] =
      ctx.unwatch(snapSync) // §7c-D4: intentional stop — drop the critical death-watch first.
      ctx.stop(snapSync)
      // #1555: the pivot finalizeSnapSync just failed on is the persisted SNAP pivot (the lazy hand-offs anchor
      // it first), which is exactly what the accounts-complete recovery would resume on.
      snapPivotFailedFinalization = appStateStorage.getSnapSyncPivotBlock()
      log.warn(
        s"SNAP finalization aborted at pivot ${snapPivotFailedFinalization.getOrElse("unknown")} (state root " +
          "mismatch or Path publish failure). Clearing the SNAP done flags and restarting SNAP; on PoS chains a " +
          "heal-only recovery takes a newer pivot than that one, otherwise recovery resumes on the saved pivot."
      )
      // spec 004 MUST-FIX: clear the healing serve-root latch on every exit from runningSnapSync. The new SNAP
      // actor started below gets a fresh latch, so the stale requester here must not linger.
      abortHealingServeRootRequest("SNAP healing impossible — restarting snap sync")
      // Platåberget soak, 2026-09-27 (BUG-006/A5 stale-anchor investigation): intentionally NOT clearing
      // SnapSyncPivotBlock/SnapSyncStateRoot here, only the two *Done flags. The fresh SNAPSyncController
      // spawned by startSnapSync() below re-reads those two keys via its accounts-complete recovery path
      // (SNAPSyncController.startSnapSync(), the `isSnapSyncAccountsComplete()` branch) and resumes
      // bytecodes/storage/healing from them rather than re-downloading complete, content-addressed data.
      // Clearing them would force that branch's `case _ => ... Clearing and restarting fresh` fallback —
      // a full account/bytecode/storage re-download — which is the wrong trade for what was, before the
      // anchorPivotBeforeLazyHandoff fix above, the actual root cause of every observed HealingImpossible:
      // a self-inflicted stale anchor, not a genuinely bad one. That fix makes the anchor persisted here
      // match the pivot finalizeSnapSync() just tried and failed to commit, so a *residual* HealingImpossible
      // after this fix indicates a real anchor/header divergence — and the resumed instance already has an
      // existing, independent safety net for that: the accounts-complete recovery branch's own
      // networkBest/maxPivotStalenessBlocks drift check, and normal operation's all-peers-stateless
      // escalation, both of which re-peg away from a stale/unservable root without discarding downloaded
      // progress. Revisit only if a residual HealingImpossible is ever observed looping on the same pivot.
      //
      // #1555 (Platåberget, 2026-10-10): it was observed looping on the same pivot. A frozen CL kept the heal
      // pivot on a root no peer served; the lazy hand-off's Path publish then failed (root node absent) and this
      // restart resumed healing on that same pivot, every 17-24 minutes. The keys are still NOT cleared (the
      // downloaded data stays usable); instead the failed pivot is recorded above and passed to the new SNAP
      // controller, whose recovery takes a newer pivot on PoS chains (SNAPSyncController.recoverAccountsComplete).
      appStateStorage.clearSnapSyncDone().commitSync() // spec 022 D7: with the invariant marker
      appStateStorage.clearFastSyncDone().commit()
      startSnapSync()

    /** spec 004 T012: start a one-shot header bootstrap for a newest-servable block (margin back from the network head)
      * on the dedicated healing serve-root slot, and arm a timeout. On `Completed` we reply
      * [[snap.SNAPSyncController.HealingServeRoot]] to the waiting child; if no peer height is known yet, reply None so
      * the child keeps its current serve root (U2). Mirrors `maybeStartRecentRootBootstrap` but on a separate slot.
      */
    private def maybeStartHealingServeRootBootstrap(
        peers: Map[
          com.chipprbots.ethereum.network.Peer,
          com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
        ]
    ): Unit =
      SyncController.recentRootTarget(snapTargetHeights(peers), RecentRootMarginBlocks) match
        case Some(recentBlock) =>
          healingServeRootGeneration += 1
          val gen = healingServeRootGeneration
          val peersClient = ctx.spawn(
            Behaviors
              .supervise(
                PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
              )
              .onFailure[Throwable](
                // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
                SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
              ),
            s"healing-serve-root-peers-$gen"
          )
          val bootstrap = ctx
            .spawn(
              Behaviors
                .supervise(
                  PivotHeaderBootstrap(
                    peersClient,
                    blockchainWriter,
                    recentBlock,
                    replyTo = pivotBootstrapAdapter,
                    syncConfig,
                    preferSnapPeers = true,
                    // B-307: this header is stored with its entry in the index by number, as the pivot's is
                    branch = snap.PivotAnchor.requiredBranch(appStateStorage)
                  )
                )
                // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
              s"healing-serve-root-bootstrap-$gen"
            )
          healingServeRootBootstrap = Some((peersClient, bootstrap))
          log.info(s"[HEAL-SERVE-ROOT] Fetching header for newest-servable block $recentBlock.")
          timers.startSingleTimer(HealingServeRootTimeout(gen), 20.seconds)
        case None =>
          log.info("[HEAL-SERVE-ROOT] No usable peer height yet; replying None (serve root kept).")
          healingServeRootRequester.foreach(_ ! SNAPSyncController.HealingServeRoot(0, None))
          healingServeRootRequester = None

    /** A PeersClient and a pivot ancestry bootstrap (`PivotHeaderBootstrap.applyAncestry`) for the header `depth` below
      * the CL head `headHash`, supervised as the other pivot bootstraps are.
      */
    private def spawnAncestryBootstrap(
        headHash: ByteString,
        depth: Int
    ): (TypedActorRef[PeersClient.Command], TypedActorRef[PivotHeaderBootstrap.Command]) =
      bootstrapGeneration += 1
      val gen = bootstrapGeneration
      val peersClient =
        ctx.spawn(
          Behaviors
            .supervise(
              PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
            )
            .onFailure[Throwable](
              // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
              SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
            ),
          s"peers-client-bootstrap-$gen"
        )
      val headerBootstrap =
        ctx.spawn(
          Behaviors
            .supervise(
              PivotHeaderBootstrap.applyAncestry(
                peersClient,
                blockchainWriter,
                headHash,
                depth,
                replyTo = pivotBootstrapAdapter,
                syncConfig,
                // Above PeersClient's own request timeout, so a slow peer's failure names it (applyAncestry).
                askTimeout = syncConfig.peerResponseTimeout + PivotHeaderBootstrap.AskTimeoutMargin
              )
            )
            .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
          s"pivot-header-bootstrap-$gen"
        )
      (peersClient, headerBootstrap)

    private def stopHealingServeRootBootstrap(): Unit =
      healingServeRootBootstrap.foreach { case (peersClient, bootstrap) =>
        ctx.stop(bootstrap)
        ctx.stop(peersClient)
      }
      healingServeRootBootstrap = None

    /** spec 004 (Decoupled Heal Serve-Root) MUST-FIX: abort any in-flight healing serve-root request before the parent
      * leaves `runningSnapSync` for `runningPivotHeaderBootstrap`. The healing handlers (`HandshakedPeers`,
      * `PivotHeaderBootstrap.Completed|Failed`, `HealingServeRootTimeout`) live ONLY in `runningSnapSync`; if a
      * concurrent pivot refresh transitions into `runningPivotHeaderBootstrap` with a healing bootstrap still in
      * flight, those messages would hit that state's catch-all, be forwarded to the child, and dead-letter — leaving
      * `healingServeRootRequester = Some(...)` here and the child's `healingServeRootRequestInFlight = true` forever,
      * silently freezing every future serve-root refresh (the pre-spec-004 deadlock). It also eliminates the ETH
      * by-hash hazard where a `targetBlock == 0` pivot bootstrap could mis-consume the healing `Completed` as its pivot
      * header. We reply `HealingServeRoot(0, None)`: the child clears its latch (SNAPSyncController.scala ~637) and
      * keeps its current serve root (U2), retrying on a later healing tick. Safe no-op when nothing is in flight.
      */
    private def abortHealingServeRootRequest(reason: String): Unit =
      if healingServeRootRequester.isDefined || healingServeRootBootstrap.isDefined then
        log.info(
          s"[HEAL-SERVE-ROOT] Aborting in-flight serve-root request ($reason) — replying None (serve root kept)."
        )
        stopHealingServeRootBootstrap()
        // A HealingServeRootTimeout self-message scheduled by maybeStartHealingServeRootBootstrap may still be in
        // flight, but it is generation-guarded (gen == healingServeRootGeneration && healingServeRootRequester.isDefined):
        // clearing the requester below — and the generation bump on the next request — makes any late timeout a no-op.
        healingServeRootRequester.foreach(_ ! SNAPSyncController.HealingServeRoot(0, None))
        healingServeRootRequester = None

    def runningRegularSync(regularSync: TypedActorRef[RegularSync.Command]): Behavior[Command] = Behaviors.receive {
      (_, cmd) =>
        handleRegularSyncMsg(regularSync, unwrap(cmd))
    }

    /** Shared message handler for the regular-sync states. Returns the next `Behavior[Command]`. Extracted so the
      * backfill variants can delegate to it after handling their own backfill-specific messages (former
      * `runningRegularSync(...) .apply(msg)` Classic partial-function delegation).
      */
    private def handleRegularSyncMsg(
        regularSync: TypedActorRef[RegularSync.Command],
        other: Any
    ): Behavior[Command] = // Any: unwrapped Classic msg
      other match
        // B-1149: an archive that waits for its operator goes on importing, so that it sees its chain become the one to
        // follow again; but it is not at the head, and whoever asks is told so with the reason. That answer is what
        // stops the work on its chain: the built-in miner, eth_getWork, the pending block and stratum all wait on it
        case msg: SyncProtocol.GetStatus =>
          stateEscalation.flatMap(_.held) match
            case Some(why) => msg.replyTo ! SyncProtocol.Status.Stopped(why)
            case None      => regularSync ! msg
          Behaviors.same
        // what was handed out before it stopped may still come back sealed
        case SyncProtocol.MinedBlock(block) if stateEscalation.exists(_.held.isDefined) =>
          RegularSyncMetrics.incrementMinedBlocksDropped(RegularSyncMetrics.MinedDroppedHeld)
          log.warn(
            s"[STATE-HOLD] A mined block was dropped: this archive waits for its operator, on a chain that is not the " +
              s"one to follow: block ${block.header.number} (${block.header.hashAsHexString})"
          )
          Behaviors.same
        case RegularSyncTerminated(actor) if actor == regularSync =>
          log.error("RegularSync actor terminated unexpectedly — restarting regular sync.")
          startRegularSync(resumeBackfill = false)._2
        case SyncProtocol.MissingCodeNeedsBulkRecovery(blockNumber, _) if onTheGuard =>
          // spec 018 C5a part 10: the bulk recovery was a walk of the hash-keyed store, which this layout never reads;
          // code is fetched one hash at a time by the importer (the code store is shared by both layouts). B-396: the
          // bytecode actor now scans the anchor's rows and could run here, but this route (and BlockImporter's gate) stay
          // closed until a follow-up wires and tests them together.
          log.warn(
            "Ignoring a bulk bytecode recovery request for block {}: on the unified state layout code is fetched one " +
              "hash at a time.",
            blockNumber
          )
          Behaviors.same
        case SyncProtocol.MissingCodeNeedsBulkRecovery(blockNumber, _)
            if !SyncController.bulkCodeRecoveryAllowed(
              appStateStorage.isSnapSyncDone(),
              appStateStorage.bulkBytecodeRecoveryFailures()
            ) =>
          // BlockImporter checks the same condition before asking, so this is a race or a stale request. Leave regular
          // sync running; the importer fetches the hash on its own.
          log.warn(
            "Ignoring a bulk bytecode recovery request for block {}: snapSyncDone={}, failed bulk recoveries={} " +
              "(cap {}). Regular sync keeps fetching the missing code one hash at a time.",
            blockNumber,
            appStateStorage.isSnapSyncDone(),
            appStateStorage.bulkBytecodeRecoveryFailures(),
            SyncController.MaxBulkBytecodeRecoveryFailures
          )
          Behaviors.same
        case SyncProtocol.MissingCodeNeedsBulkRecovery(blockNumber, codeHash) =>
          // Block import hit contract code this node never stored. Run the existing post-SNAP bytecode recovery now,
          // rather than at the next start: it walks the SNAP state trie, collects EVERY non-empty codeHash absent from
          // EvmCodeStorage, and fetches them in batched GetByteCodes (BytecodeRecoveryActor / CombinedRecoveryScan).
          //
          // Regular sync is stopped for the duration, not run alongside. Recovery registers its own SNAP response relay
          // with NetworkPeerManagerActor and downloads through its own coordinator; regular sync's StateNodeFetcher uses
          // PeersClient for the same GetByteCodes, and the two would compete for the same peers and responses. The node
          // cannot import past the missing code anyway, so nothing is lost by pausing.
          //
          // One scan at a time follows from the state machine: this controller is in `runningRecovery` until the scan
          // and downloads finish, and a repeat of this message there is dropped. BlockImporter also asks only once per
          // process.
          log.error(
            "Block {} needs contract code {} that is not stored. Pausing regular sync for a bulk bytecode recovery.",
            blockNumber,
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(codeHash)
          )
          ctx.unwatch(regularSync)
          ctx.stop(regularSync)
          stopRegularSyncPeersClient()
          stopBackgroundAudit()
          stopHistoryMaintenance()
          // Un-done until the recovery finishes: if the node stops part-way, the next start resumes the scan. A checkpoint
          // a failed scan left goes: this scan is after code the best state needs, and `recoveryScanRoot` would keep that
          // scan's older root while it can be read, which may never have held this code.
          appStateStorage.clearBytecodeRecoveryDone().and(appStateStorage.clearRecoveryProgress()).commit()
          bulkCodeRecoveryTrigger = Some(codeHash)
          startRecovery(needBytecode = true, needStorage = false, scanRoot = recoveryScanRoot())
        case SyncProtocol.StateEscalationRequested(request) =>
          // The watch tells a verdict each time a fork choice or a branch is refused: the handler answers once for
          // each, and says what it decided. Only an escalation changes anything here.
          stateEscalation.map(_.decide(request, System.currentTimeMillis())) match
            case Some(EscalationHandler.Outcome.Escalate(record, givenUpFor, why)) =>
              ctx.self ! StateEscalationDue(record, givenUpFor, why)
            case _ => ()
          Behaviors.same
        case StateEscalationDue(record, givenUpFor, why) =>
          stateEscalation match
            case None       => Behaviors.same
            case Some(port) =>
              // spec 018 C9 d5: the history prune does not run through an escalation; it begins again with the next
              // regular sync, from its cursor
              stopHistoryMaintenance()
              log.error(
                "[STATE-ESCALATION] This node cannot follow the chain with the state it has ({}): {}. Its state is " +
                  "given up: the import stops, the state is cleared, and it is synced again from the network. The " +
                  "blocks it has stay. No other escalation follows before the cool-down " +
                  "(state.recovery.escalation-cooldown) is over.",
                record.kind.text,
                why
              )
              // The clear takes the state's locks, behind any import under way, then deletes the rows and writes
              // synced twice: off this thread (forge), so that the controller answers meanwhile.
              pipeOffActor(port.clear(record, givenUpFor))(StateClearEnded(record, givenUpFor, _))
              clearingState(regularSync, port)
        case SyncProtocol.RegularSyncStuck(blockNumber, missingHash, _) if onTheGuard =>
          // spec 018 C5a part 10 (forge): a re-SNAP would start over the state this node holds. A state it cannot
          // follow the chain with is given up through the escalation, which clears it first.
          log.error(
            "[SYNC-STUCK] Regular sync stuck on block {} (missing {}). On the unified state layout no SNAP re-sync " +
              "starts over the state that is held: the escalation gives it up if the chain cannot be followed with it.",
            blockNumber,
            missingHash
          )
          Behaviors.same
        case SyncProtocol.RegularSyncStuck(blockNumber, missingHash, branch) if pendingResnap.isDefined =>
          // The importer keeps retrying while a re-SNAP waits, and reports each new run of exhausts: nothing new. A
          // heavier branch found meanwhile is new (B-351): the re-SNAP, when due, is held to it.
          branch.foreach(found => pendingResnapBranch = Some(found))
          log.info(
            "Regular sync still stuck on block {} (missing {}); the re-SNAP from block {} is still scheduled",
            blockNumber,
            missingHash,
            pendingResnap.getOrElse(blockNumber)
          )
          Behaviors.same
        case SyncProtocol.RegularSyncStuck(blockNumber, missingHash, branch) =>
          // Regular sync can't make progress: state-node recovery has exhausted on the same hash
          // 3+ times. Local parent state is too far behind canonical tip for any peer's snap-serve
          // window, so trie-node fetches keep returning empty. The recovery is to re-run SNAP from a
          // recent pivot (resnapNow).
          //
          // H3: a stored node no fetch repairs sent regular sync here, and the SNAP that followed back to the same
          // node, with nothing to stop it. Count the re-SNAPs with no block imported in between (persisted with the
          // block imports are measured from, so a restart forgets neither). The first two go at once. From the third,
          // regular sync keeps running (on ETC, a node that stops would import nothing for hours) and the re-SNAP waits,
          // an hour doubling up to a day; a block imported meanwhile drops it. Not a stop: a peer-starved chain can be
          // stuck for reasons a later SNAP gets past.
          val best = blockchainReader.getBestBlockNumber
          val resnaps = nextResnapCount(best)
          val wait = SyncController.resnapBackoff(resnaps)
          RegularSyncMetrics.setConsecutiveResnaps(resnaps)
          if wait == Duration.Zero then
            log.error(
              "Regular sync stuck on block {} (missing {}). Re-triggering SNAP sync from a recent pivot.",
              blockNumber,
              missingHash
            )
            // The baseline goes until the first regular sync after this SNAP sets it: SNAP's pivot is no import.
            appStateStorage.putRegularSyncStuck(resnaps, baseline = None).commit()
            resnapNow(regularSync, blockNumber, branch)
          else
            appStateStorage.putRegularSyncStuck(resnaps, baseline = Some(best)).commit()
            RegularSyncMetrics.incrementResnapBackoffs()
            pendingResnap = Some(blockNumber)
            pendingResnapBranch = branch
            timers.startSingleTimer(ResnapDueKey, ResnapDue(blockNumber), wait)
            timers.startTimerWithFixedDelay(ResnapCheckKey, ResnapCheck, SyncController.ResnapCheckInterval)
            log.error(
              "[SYNC-STUCK] Regular sync stuck on block {} (missing {}): SNAP re-sync {} in a row with no block imported " +
                "in between, so the same state keeps failing. Regular sync keeps running, and the re-SNAP is scheduled in " +
                "{} min (at {}); it is dropped if a block is imported first, and each one in a row waits twice as long, " +
                "up to {} h. A restart resumes regular sync and keeps this count; to re-run SNAP now, restart with " +
                "-Dfukuii.snap.clearDoneOnStart=true (a SNAP repair pass). regularsync.resnap.consecutive.gauge says how many.",
              blockNumber,
              missingHash,
              resnaps,
              wait.toMinutes,
              java.time.Instant.now().plusMillis(wait.toMillis).truncatedTo(java.time.temporal.ChronoUnit.MINUTES),
              SyncController.ResnapBackoffCap.toHours
            )
            Behaviors.same
        case ResnapCheck =>
          // While the count stands: a block imported since starts it over, and drops a re-SNAP that waits.
          if appStateStorage.regularSyncStuckResnaps() == 0 then timers.cancel(ResnapCheckKey)
          else resnapRecovered(): Unit
          Behaviors.same
        case ResnapDue(blockNumber) if pendingResnap.contains(blockNumber) =>
          pendingResnap = None
          if resnapRecovered() then Behaviors.same
          else
            log.error(
              "[SYNC-STUCK] No block imported in the wait: re-triggering SNAP sync from a recent pivot (block {})",
              blockNumber
            )
            appStateStorage.putRegularSyncStuck(appStateStorage.regularSyncStuckResnaps(), baseline = None).commit()
            resnapNow(regularSync, blockNumber, pendingResnapBranch)
        case ResnapDue(_) =>
          Behaviors.same
        case SyncProtocol.CalibrateChainWeightFromPeer(peerTD, peerMaxBlock) =>
          // #1654: first ask whether the best block's stored weight is already exact, or can be derived exactly from
          // its parent's. Fork choice compares stored weights, so rewriting an exact head with an estimate leaves a
          // jump that every fork branching below it is weighed across (see HeadChainWeight). Before this check, the
          // timed calibration did that on every restart (Mordor: about ±80M per restart).
          blockchainReader.getBestBlockHeader.map(h => h -> HeadChainWeight.classify(blockchainReader, h)) match
            case _ if appStateStorage.hasChainWeightInvariant() =>
              // #1654: every stored canonical weight is genesis plus the difficulties (the marker), so there is
              // nothing to calibrate, even where the plausibility floor cannot tell (a chain that was PoS from genesis).
              calibrationSucceeded = true
              lastCalibrationSource = "CHAIN_WEIGHT_INVARIANT"
              log.info(
                "TD_CALIBRATION_SKIPPED: reason=CHAIN_WEIGHT_INVARIANT (every stored canonical weight is exact from " +
                  "genesis); peer data td={} block={} not used",
                peerTD,
                peerMaxBlock
              )
            case Some((head, HeadChainWeight.Status.Exact(stored))) =>
              calibrationSucceeded = true
              lastCalibrationSource = "ALREADY_EXACT"
              log.info(
                "TD_CALIBRATION_SKIPPED: block={} storedTD={} reason=ALREADY_EXACT (stored = parent weight + " +
                  "difficulty); peer data td={} block={} not used",
                head.number,
                stored.totalDifficulty,
                peerTD,
                peerMaxBlock
              )
            case Some((head, HeadChainWeight.Status.Derivable(stored, exact))) =>
              if writeCalibratedWeight(head, exact) then
                calibrationSucceeded = true
                lastCalibrationSource = "DERIVED_FROM_PARENT"
                val before = stored.map(_.totalDifficulty.value.toString).getOrElse("none")
                log.warn(
                  "CHAIN_WEIGHT_REPAIRED: block={} before={} after={} source=DERIVED_FROM_PARENT (parent weight + " +
                    "difficulty; peer data td={} block={} not used)",
                  head.number,
                  before,
                  exact.totalDifficulty,
                  peerTD,
                  peerMaxBlock
                )
                log.info(
                  s"TD_CALIBRATION_SUMMARY: block=${head.number} before=$before after=${exact.totalDifficulty} " +
                    s"source=DERIVED_FROM_PARENT attempt=$tdCalibrationAttempt"
                )
            case Some((head, HeadChainWeight.Status.NoExact)) =>
              // #1654: on a chain that was PoS from genesis (Platåberget) the floor says NoExact at every height, yet
              // the exact weight is known: the genesis weight. No terminal TD on ETC/Mordor: the estimate, as before.
              HeadChainWeight.posFromGenesisWeight(
                configBuilder.blockchainConfig.terminalTotalDifficulty,
                blockchainReader
              ) match
                case Some(exact) => calibrateToGenesisWeight(head, exact, peerTD, peerMaxBlock)
                case None        => calibrateChainWeightEstimate(peerTD, peerMaxBlock)
            case _ => calibrateChainWeightEstimate(peerTD, peerMaxBlock)
          Behaviors.same

        case msg if isInternalMarker(msg) =>
          // Late self/death-watch marker for a child stopped before this transition — drop silently.
          Behaviors.same
        case bh: ForkChoiceManager.BeaconHead =>
          // PoS/post-merge only: the CL advanced its canonical head. Buffer the latest beacon head
          // (as every other sync state does) and forward to RegularSync so it can announce the new
          // head to already-connected eth peers (fixes Hive "fukuii as sync server" run/sync bug).
          // On PoW chains (ETC/Mordor) clPivotEnabled=false so BeaconHead is never published and
          // this arm is dead code — there is ZERO PoW/ETC regression risk.
          //
          // Every one is forwarded, the same head named again included: the CL re-sends FCU every slot (~12s), and the
          // first may have come before the head's payload, or before it was executed. RegularSync announces a head once.
          handleBeaconHead(bh, snapSyncOpt = None)
          regularSync ! SyncProtocol.NewCanonicalHead(bh.headHash, bh.knownHeader)
          // The CL named a head whose ancestry we lack. Regular sync only asks peers that have ADVERTISED a height, and
          // a peer that handshook at genesis may never re-advertise (go-ethereum: every 32 blocks), so ask peers for
          // the missing block by hash. Sent on every FCU until the gap closes — the CL re-sends FCU, and a peer that
          // lacked the block last time may have it now. A node keeping up sends nothing: its heads are executed.
          if clPivotEnabled then
            MissingAncestorProbe.target(bh, blockchainReader).foreach { t =>
              networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor
                .ProbeMissingAncestorCmd(t.hash, t.number)
            }
          Behaviors.same
        case msg: SyncProtocol.RegularSyncCommand =>
          // GetStatus (JSON-RPC eth_syncing), MinedBlock (miner), and other RegularSyncCommand subtypes
          // arrive here. RegularSync.Command = SyncProtocol.RegularSyncCommand so this is a typed send.
          regularSync ! msg
          Behaviors.same
        case other =>
          log.warn("Unexpected message in handleRegularSyncMsg: {}", other.getClass.getSimpleName)
          Behaviors.same

    /** Receive used between `SnapSyncFinalized` and `Done` from the lingering SNAPSyncController.
      *
      * Regular sync is the primary owner of peer slots; SNAP backfill runs at low priority in the background. This
      * Receive lets `SNAPSyncController.Done` arrive (so we can poison-pill the SNAP actor) and intercepts restart
      * paths so the lingering backfill actor is cleaned up before a new sync mode takes over. Everything else is
      * delegated to `runningRegularSync(regularSync)`.
      */
    def runningRegularSyncWithBackfill(
        regularSync: TypedActorRef[RegularSync.Command],
        snapSync: TypedActorRef[SNAPSyncController.Command]
    ): Behavior[Command] =
      Behaviors.receive { (_, cmd) =>
        val msg = unwrap(cmd)
        msg match
          case com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Done =>
            log.info("SNAP background backfill complete; shutting down SNAPSyncController.")
            ctx.unwatch(snapSync)
            ctx.stop(snapSync)
            startHistoryMaintenance()
            runningRegularSync(regularSync)

          case SnapSyncTerminated(actor) if actor == snapSync =>
            log.warn("SNAPSyncController died while regular sync was running; chain backfill aborted.")
            startHistoryMaintenance()
            runningRegularSync(regularSync)

          case RegularSyncTerminated(actor) if actor == regularSync =>
            log.error("RegularSync actor terminated unexpectedly during backfill — restarting regular sync.")
            ctx.unwatch(snapSync)
            ctx.stop(snapSync)
            startRegularSync(resumeBackfill = false)._2

          case m if isRestartTrigger(m) =>
            log.info("Restart triggered while SNAP backfill was running; poison-pilling SNAP backfill actor first.")
            ctx.unwatch(snapSync)
            ctx.stop(snapSync)
            ctx.self ! cmd // Re-deliver the original Command so the new state handles it.
            runningRegularSync(regularSync)

          case m =>
            handleRegularSyncMsg(regularSync, m)
      }

    /** While a state that is given up is cleared (spec 018 C5a part 7b, B-307). The import still runs, and what it
      * tries is refused as a fault of this node once the anchor is gone: it is stopped when the clear has ended, so
      * that a clear that could not begin leaves regular sync as it was.
      *
      * The status is answered, and a head the consensus client names is kept for the pivot of the sync that follows. A
      * second verdict is dropped: one state is given up at a time. Everything else waits (beacon): what regular sync is
      * told while the clear runs (that its actor ended, that code is missing) is told once, and dropped here it would
      * leave a regular sync that resumes without it. It is handed on when the clear could not begin, and dropped with
      * the sync that is given up when it could.
      */
    private def clearingState(
        regularSync: TypedActorRef[RegularSync.Command],
        port: StateEscalationPort
    ): Behavior[Command] = Behaviors.withStash(SyncController.ClearingStashSize) { waiting =>
      Behaviors.receive { (_, cmd) =>
        unwrap(cmd) match
          case StateClearEnded(record, givenUpFor, scala.util.Success(true)) =>
            waiting.clear()
            pendingResnap = None
            timers.cancel(ResnapDueKey)
            timers.cancel(ResnapCheckKey)
            ctx.stop(regularSync)
            stopRegularSyncPeersClient()
            stopBackgroundAudit()
            stopHistoryMaintenance()
            port.escalated(record.kind)
            // On proof of work the pivot is taken no lower than the first block of the refused branch above its fork
            // (the block the two chains have in common, plus one): never from the old head, since a heavier chain may
            // be the shorter one (forge). A consensus client names its own head.
            startSnapSync(minPivotBlock = givenUpFor.map(_.number))
          case StateClearEnded(_, _, scala.util.Success(false)) =>
            log.error(
              "[STATE-ESCALATION] The state was not cleared: a recovery of the state was still executing a block, or " +
                "an adoption of a heavier branch was moving the head. Nothing was given up and nothing recorded; " +
                "regular sync goes on, and no verdict is asked about for a while: the clear is asked for again after it."
            )
            port.clearRefused()
            waiting.unstashAll(runningRegularSync(regularSync))
          case StateClearEnded(_, _, scala.util.Failure(failed)) =>
            // A clear that began and did not end leaves its mark: the node finishes it at its next start, before
            // anything reads the state. It does not go on over rows that are half gone.
            log.error("[STATE-ESCALATION] The clear of the state failed. The node stops syncing; restart it.", failed)
            throw failed
          case msg: SyncProtocol.GetStatus =>
            regularSync ! msg
            Behaviors.same
          case bh: ForkChoiceManager.BeaconHead =>
            handleBeaconHead(bh, snapSyncOpt = None)
            Behaviors.same
          case _: SyncProtocol.StateEscalationRequested | _: StateEscalationDue => Behaviors.same
          case _ =>
            if waiting.isFull then
              log.warn("A message was dropped while the state is cleared: {}", cmd.getClass.getSimpleName)
            else waiting.stash(cmd)
            Behaviors.same
      }
    }

    // B-307: SNAP is stopping, or has stopped and what it wrote is being cleared, before it is begun again with its
    // pivot no lower than the branch. What arrives meanwhile was for the sync that is gone.
    //
    // B-465 (vault): a clear that could not be begun is asked for again, a few times, a short while apart. Not regular
    // sync instead, as for an escalation's clear: here the state was given up already and SNAP had not handed off, so
    // there is no state for regular sync to import onto. What holds the clear back (an adoption that holds the records,
    // a recovery executing a block) ends soon. Only when it does not is the sync begun again over what it wrote.
    private def clearingForBranchRetry(port: StateEscalationPort, asked: Int = 0): Behavior[Command] =
      Behaviors.receive { (_, cmd) =>
        unwrap(cmd) match
          case SnapStoppedForBranchRetry | BranchRetryClearAgain =>
            pipeOffActor(port.clearForBranchRetry())(BranchRetryCleared(_))
            clearingForBranchRetry(port, asked + 1)
          case BranchRetryCleared(scala.util.Success(false)) if asked < SyncController.BranchRetryClearAsks =>
            val again = port.branchRetryClearAgainAfter
            log.warn(
              s"[STATE-ESCALATION-PIVOT] What the sync wrote was not cleared: a recovery of the state was still " +
                s"executing a block, or an adoption of a heavier branch was moving the head. Asked again in $again " +
                s"($asked of ${SyncController.BranchRetryClearAsks})."
            )
            timers.startSingleTimer(BranchRetryClearAgainKey, BranchRetryClearAgain, again)
            Behaviors.same
          case BranchRetryCleared(scala.util.Success(cleared)) =>
            if !cleared then
              log.error(
                s"[STATE-ESCALATION-PIVOT] What the sync wrote was not cleared after $asked asks (a recovery of the " +
                  "state was still executing a block, or an adoption of a heavier branch was moving the head), and the " +
                  "attempt was not counted: the sync is begun again over it."
              )
            startSnapSync(minPivotBlock = liveSnapPivotFloor())
          case BranchRetryCleared(scala.util.Failure(failed)) =>
            log.error(
              "[STATE-ESCALATION-PIVOT] The clear of the state failed. The node stops syncing; restart it.",
              failed
            )
            throw failed
          case bh: ForkChoiceManager.BeaconHead =>
            handleBeaconHead(bh, snapSyncOpt = None)
            Behaviors.same
          case msg: SyncProtocol.GetStatus =>
            // B-435: answered, not dropped (a dropped ask times out for the miner and eth_syncing)
            replySyncing(msg.replyTo)
            Behaviors.same
          case _ => Behaviors.same
      }

    /** Restart-style messages that mean the current sync strategy is being abandoned. Used by
      * `runningRegularSyncWithBackfill` to detect when it must terminate the lingering backfill actor before
      * delegating.
      */
    private def isRestartTrigger(msg: Any): Boolean = msg match // Any: Classic msg from adapter
      // H3: only a stuck that re-SNAPs now, or a re-SNAP whose wait ended with nothing imported; one that waits keeps
      // regular sync, and its backfill, running.
      case _: SyncProtocol.RegularSyncStuck =>
        !onTheGuard && pendingResnap.isEmpty &&
        SyncController.resnapBackoff(nextResnapCount(blockchainReader.getBestBlockNumber)) == Duration.Zero
      case ResnapDue(blockNumber) =>
        pendingResnap.contains(blockNumber) && !importedSinceBaseline(blockchainReader.getBestBlockNumber)
      case _: SyncProtocol.MissingCodeNeedsBulkRecovery => !onTheGuard
      case _: StateEscalationDue                        => true
      case _                                            => false

    /** H3: whether a block was imported since the re-SNAP count's baseline. No baseline (a re-SNAP runs) is no import.
      */
    private def importedSinceBaseline(best: BigInt): Boolean = appStateStorage.resnapBaseline().exists(best > _)

    /** H3: what the count becomes at a `RegularSyncStuck` now: one more, or one again after a block was imported. */
    private def nextResnapCount(best: BigInt): Int =
      (if importedSinceBaseline(best) then 0 else appStateStorage.regularSyncStuckResnaps()) + 1

    /** H3: a block was imported since the baseline: the count starts over, a re-SNAP that waits is dropped, and the
      * gauge goes to 0, so an alert on it stops. Returns whether it did.
      */
    private def resnapRecovered(): Boolean =
      val best = blockchainReader.getBestBlockNumber
      if appStateStorage.regularSyncStuckResnaps() > 0 && importedSinceBaseline(best) then
        appStateStorage.putRegularSyncStuck(0, baseline = Some(best)).commit()
        RegularSyncMetrics.setConsecutiveResnaps(0)
        timers.cancel(ResnapCheckKey)
        timers.cancel(ResnapDueKey)
        log.warn(
          "[SYNC-STUCK] A block was imported (best {}): the re-SNAP count starts over{}",
          best,
          pendingResnap.fold("")(b => s", and the re-SNAP scheduled from block $b is dropped")
        )
        pendingResnap = None
        true
      else false

    /** Re-run SNAP from a recent pivot above `blockNumber`: stop regular sync, clear both SnapSyncDone AND the legacy
      * FastSyncDone (so a restart re-evaluates start() and enters SNAP rather than going straight back to regular
      * sync), then start SNAP.
      *
      * With a `branch` (B-351), the re-SNAP is held to it first: see [[holdTheResnapToTheBranch]].
      */
    private def resnapNow(
        regularSync: TypedActorRef[RegularSync.Command],
        blockNumber: BigInt,
        branch: Option[GivenUpBranch]
    ): Behavior[Command] =
      pendingResnap = None
      pendingResnapBranch = None
      timers.cancel(ResnapDueKey)
      timers.cancel(ResnapCheckKey)
      ctx.stop(regularSync)
      stopRegularSyncPeersClient()
      stopBackgroundAudit()
      stopHistoryMaintenance()
      branch.foreach(holdTheResnapToTheBranch)
      appStateStorage.clearSnapSyncDone().commitSync() // spec 022 D7: with the invariant marker
      appStateStorage.clearFastSyncDone().commit()
      startSnapSync(minPivotBlock = Some(blockNumber))

    /** B-351: a SNAP re-sync on the hash layout for a heavier chain that leaves this one below the fork recovery's
      * floor (B-346) takes the heavier chain's blocks above the common block, not this node's. Without this, nothing
      * bound it to that chain: the header download went on from the cursor an earlier sync left, on the chain this node
      * leaves where that cursor is above the common block, and refused every header of the heavier one, which does not
      * stand on it; the pivot was taken from what the download held; and the index above the common block kept this
      * node's blocks.
      *
      * In one synced write, before the sync starts, it does what the clear of an escalation does for the sync after it
      * on the unified layout (B-307, B-303), with the same records, read by the same code on either layout:
      *   - the requirement that the sync take its pivot on the branch ([[snap.PivotAnchor.branchCheck]]): its pivot is
      *     no lower than the branch's first block, the pivot's header is asked of a peer on it, and the header download
      *     stores nothing of another chain at its height ([[snap.PivotAnchor.branchGate]]);
      *   - the header download's cursors set back to the common block, so that every height above it is downloaded, and
      *     its entry in the index written, again from the branch.
      *
      * The index above the pivot is cleared at the hand-off, which also ends the requirement. Nothing is deleted here:
      * regular sync may still be ending an import, and a kill before the sync starts leaves a node that resumes regular
      * sync with nothing taken from it, to find the fork again. Proof of work only: the branch comes from the
      * resolver's weighing (B-346), which is the hash layout's on such a chain.
      */
    private def holdTheResnapToTheBranch(branch: GivenUpBranch): Unit =
      log.warn(
        s"${snap.PivotAnchor.PivotOnBranchTag} The SNAP re-sync for the heavier chain that leaves this one at block " +
          s"${branch.number - 1} takes its pivot on that chain (its block ${branch.number}, " +
          s"${com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(branch.hash)}), and downloads the headers above block ${branch.number - 1} " +
          "again from it"
      )
      appStateStorage
        .holdTheSyncToTheBranch(
          PivotOnBranch(branch.number, branch.hash),
          height => blockchainReader.getCanonicalHashByNumber(height).map(_.value)
        )
        .commitSync()

    /** Internal `Behavior[Command]` self / death-watch markers that must NEVER be forwarded to a Classic child. A
      * watched child can terminate after the parent has already transitioned to a state that does not handle its marker
      * (e.g. `RegularSyncStuck` poison-pills regularSync and enters `runningSnapSync`); the late
      * `RegularSyncTerminated` then lands in `runningSnapSync`'s catch-all. Without this guard it would be
      * `tell`-forwarded to the SNAP child and crash it with a ClassCastException. Every forwarding catch-all drops
      * these silently.
      */
    private def isInternalMarker(msg: Any): Boolean = msg match // Any: Classic msg from adapter
      case _: SnapSyncTerminated         => true
      case _: RegularSyncTerminated      => true
      case _: ResumerTerminated          => true
      case _: BytecodeRecoveryTerminated => true
      case _: StorageRecoveryTerminated  => true
      case PollRecoveryPeers             => true
      case _: RecentRootTimeout          => true
      case _: HealingServeRootTimeout    => true
      case _: ResnapDue                  => true
      case ResnapCheck                   => true
      // a state is given up from regular sync only: any other state of the controller is already syncing it
      case _: SyncProtocol.StateEscalationRequested => true
      case _: StateEscalationDue                    => true
      case _: StateClearEnded                       => true
      case _                                        => false

    def runningPivotHeaderBootstrap(
        peersClient: TypedActorRef[PeersClient.Command],
        headerBootstrap: TypedActorRef[PivotHeaderBootstrap.Command],
        targetBlock: BigInt,
        originalSnapSyncRef: TypedActorRef[SNAPSyncController.Command]
    ): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      val msg = unwrap(cmd)
      msg match

        case SnapSyncCriticalFailure =>
          // §7c-D4: STOP-AND-ALERT — the active SNAP controller crashed while a pivot header bootstrap was in flight.
          // Stop the sync tree and alert; restart is unsafe with corrupt SNAP session state.
          log.error("CRITICAL actor stopped unexpectedly — node restart required: {}", "snap-sync")
          Behaviors.stopped

        case PivotHeaderBootstrap.Completed(block, header) if block == targetBlock || targetBlock == 0 =>
          // `targetBlock == 0` is the sentinel for by-hash bootstrap (#1207): the actual
          // block number is unknown at request time and resolved from the returned header.
          log.info(
            s"Pivot header bootstrap complete for block ${header.number} (requested $targetBlock) - notifying SNAP sync"
          )
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          // B-307: with a sync bound to a branch, this header came from a peer on it
          // (B-310: from a bootstrap at or above the branch's first block; below it, the branch was not asked for)
          if targetBlock != 0 then snap.PivotAnchor.branchServed(appStateStorage, servedAt = Some(targetBlock))
          originalSnapSyncRef ! BootstrapComplete(Some(header))
          runningSnapSync(originalSnapSyncRef)

        case PivotHeaderBootstrap.Failed(reason, offBranch) =>
          log.warn(s"Pivot header bootstrap failed (reason: $reason). Notifying SNAP sync controller.")
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          originalSnapSyncRef ! PivotBootstrapFailed(reason, offBranch)
          runningSnapSync(originalSnapSyncRef)

        case msg: SyncProtocol.GetStatus =>
          // Expose progress as a generic syncing state.
          msg.replyTo ! SyncProtocol.Status.Syncing(
            startingBlockNumber = appStateStorage.getSyncStartingBlock(),
            blocksProgress = SyncProtocol.Status.Progress(appStateStorage.getBestBlockNumber(), targetBlock),
            stateNodesProgress = None
          )
          Behaviors.same

        case StartRegularSyncBootstrap(newTargetBlock) =>
          // A new bootstrap request arrived while one is already in progress.
          // Stop stale bootstrap actors and start fresh ones.
          log.info(
            s"New pivot header bootstrap requested for block $newTargetBlock (was $targetBlock). Restarting bootstrap."
          )
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          bootstrapGeneration += 1
          val gen = bootstrapGeneration
          val newPeersClient =
            ctx.spawn(
              Behaviors
                .supervise(
                  PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
                )
                .onFailure[Throwable](
                  // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
                  SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
                ),
              s"peers-client-bootstrap-$gen"
            )
          val newHeaderBootstrap =
            ctx
              .spawn(
                Behaviors
                  .supervise(
                    PivotHeaderBootstrap(
                      newPeersClient,
                      blockchainWriter,
                      newTargetBlock,
                      replyTo = pivotBootstrapAdapter,
                      syncConfig,
                      preferSnapPeers = true,
                      headerCheck = snapPivotHeaderCheck,
                      branch = snap.PivotAnchor.requiredBranch(appStateStorage)
                    )
                  )
                  // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                  .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
                s"pivot-header-bootstrap-$gen"
              )
          runningPivotHeaderBootstrap(newPeersClient, newHeaderBootstrap, newTargetBlock, originalSnapSyncRef)

        case com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.SnapSyncFinalized(pivot) =>
          log.info(
            s"Received SnapSyncFinalized(pivot=$pivot) during pivot header bootstrap. Stopping bootstrap and transitioning to regular sync."
          )
          clearSnapPivotFloor()
          markChainWeightsAfterSnap(pivot)
          pathLiveSync.foreach(_.handedOff())
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          // SNAP finalised mid-bootstrap is an exceptional path; tear down the SNAP actor cleanly
          // (no chain-backfill watch, since the bootstrap state is already racy).
          ctx.stop(originalSnapSyncRef)
          startRegularSync()._2

        case com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Done =>
          log.info(
            "Received Done from SNAP sync during pivot header bootstrap. Stopping bootstrap and transitioning to regular sync."
          )
          // a hand-off, as at SnapSyncFinalized and as the legacy Done in runningSnapSync (B-329)
          pathLiveSync.foreach(_.handedOff())
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          ctx.stop(originalSnapSyncRef)
          startRegularSync()._2

        case bh: ForkChoiceManager.BeaconHead =>
          handleBeaconHead(bh, snapSyncOpt = Some(originalSnapSyncRef))
          Behaviors.same

        // spec 004 T012: a healing serve-root request that lands during the brief pivot-header bootstrap window
        // (a concurrent pivot refresh) is declined immediately so the child's in-flight latch clears and it can
        // retry on a later healing tick. We never start a second bootstrap here (the pivot bootstrap is already
        // using the slot). U2: declining keeps the child's current serve root.
        case SNAPSyncController.RequestHealingServeRoot =>
          log.debug("[HEAL-SERVE-ROOT] Request arrived during pivot header bootstrap — declining (serve root kept).")
          // Phase 2 (ROOT-b): reply to the known SNAP child ref (the request's origin) rather than `sender()`.
          originalSnapSyncRef ! SNAPSyncController.HealingServeRoot(0, None)
          Behaviors.same

        // SSC requested a hash-based bootstrap while one is already running — restart with new CL hash.
        case StartRegularSyncBootstrapByHash(headHash) =>
          log.info(
            "SNAP requested by-hash pivot header bootstrap during active bootstrap ({}), restarting.",
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(headHash)
          )
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          bootstrapGeneration += 1
          val gen = bootstrapGeneration
          val newPeersClient =
            ctx.spawn(
              Behaviors
                .supervise(
                  PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
                )
                .onFailure[Throwable](
                  // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
                  SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
                ),
              s"peers-client-bootstrap-$gen"
            )
          val newHeaderBootstrap =
            ctx.spawn(
              Behaviors
                .supervise(
                  PivotHeaderBootstrap.applyByHash(
                    newPeersClient,
                    blockchainWriter,
                    headHash,
                    replyTo = pivotBootstrapAdapter,
                    syncConfig,
                    preferSnapPeers = false
                  )
                )
                // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
              s"pivot-header-bootstrap-$gen"
            )
          runningPivotHeaderBootstrap(newPeersClient, newHeaderBootstrap, targetBlock = BigInt(0), originalSnapSyncRef)

        // SSC requested a post-merge pivot ancestry walk while a bootstrap is running: restart with the new head.
        case StartPivotAncestryBootstrap(headHash, depth) =>
          log.info(
            "SNAP requested the pivot {} blocks below the CL head {} during an active bootstrap, restarting.",
            depth,
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(headHash)
          )
          ctx.stop(headerBootstrap)
          ctx.stop(peersClient)
          val (newPeersClient, newHeaderBootstrap) = spawnAncestryBootstrap(headHash, depth)
          runningPivotHeaderBootstrap(newPeersClient, newHeaderBootstrap, targetBlock = BigInt(0), originalSnapSyncRef)

        // Stale completion from a previous bootstrap generation (block doesn't match current targetBlock).
        case PivotHeaderBootstrap.Completed(block, _) =>
          log.debug(
            "Stale PivotHeaderBootstrap.Completed for block {} in runningPivotHeaderBootstrap (expected {}), dropping.",
            block,
            targetBlock
          )
          Behaviors.same

        // SSC declared healing impossible during the pivot header bootstrap window — stale, drop.
        case SyncProtocol.HealingImpossible | _: SyncProtocol.HandoffSampleStopped |
            _: SyncProtocol.HandoffHeldForExcluded =>
          log.debug(
            "HealingImpossible or HandoffSampleStopped in runningPivotHeaderBootstrap — stale, dropping (bootstrap in " +
              "progress)."
          )
          Behaviors.same

        // Stale HandshakedPeers reply from a GetHandshakedPeersCmd sent before this state transition.
        // SSC polls NPMA directly (OQ-3) so these are not forwarded.
        case _: com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers =>
          Behaviors.same

        // Stale chain-weight calibration push — no calibration during pivot header bootstrap.
        case _: SyncProtocol.CalibrateChainWeightFromPeer =>
          Behaviors.same

        case msg if isInternalMarker(msg) =>
          // Late self/death-watch marker for a child stopped before this transition — drop silently.
          Behaviors.same
        case other =>
          log.warn("Unexpected message in runningPivotHeaderBootstrap: {}", other.getClass.getSimpleName)
          Behaviors.same
    }

    /** Buffer the latest CL-driven head and, when SNAP is currently running, forward it as a `CLPivotHint` so the pivot
      * can be re-anchored on the freshest CL head. Called from the receive handler in every state where a `BeaconHead`
      * can arrive. No-op on chains without TTD or where `forkChoiceManagerOpt` is `None`.
      */
    private def handleBeaconHead(
        bh: ForkChoiceManager.BeaconHead,
        snapSyncOpt: Option[TypedActorRef[SNAPSyncController.Command]]
    ): Unit =
      if clPivotEnabled then
        val isNew = !latestBeaconHead.exists(_.headHash == bh.headHash)
        latestBeaconHead = Some(bh)
        if isNew then
          log.info(
            "Received CL-driven beacon head {} (knownHeader={})",
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(bh.headHash),
            bh.knownHeader.map(_.number).getOrElse("unknown")
          )
        snapSyncOpt.foreach { snapSync =>
          snapSync ! com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.CLPivotHint(
            bh.headHash,
            bh.knownHeader
          )
        }

    /** Fast sync's leftover progress record, handled once and then deleted.
      *
      * Fast sync advanced the best-block pointer through blocks it downloaded without executing them, so a node
      * upgraded mid-fast-sync has a best block with no state behind it. SNAP would take that block for a synced chain
      * (its pivot is not ahead of it) and hand the node to regular sync. Such a node gets a pivot floor of best + 1,
      * persisted in SNAP's state so a restart before SNAP commits a pivot keeps it.
      *
      * The record also sits on databases where SNAP once fell back to fast sync and later took over again. There SNAP
      * moved the best block, and a floor above SNAP's saved pivot would trip its `belowEscalationHint` and discard its
      * download. So the floor is set only when nothing says SNAP owns the best block: neither SNAP nor fast sync is
      * done, SNAP's accounts are not complete (a healing pivot roll moves best without saving the pivot, and healing
      * implies all data phases complete), and best is not SNAP's saved pivot (`updateBestBlockForPivot` sets best =
      * pivot).
      *
      * The record is deleted either way, in the same batch, so this runs at most once per database and no later start
      * can mistake a SNAP-moved best block for a stranded one. It runs before anything else in start() touches the done
      * flags (dangling-best recovery, `clearDoneOnStart`), so it sees them as persisted. Returns the floor it wrote, if
      * any: only the one start that finds the stranded node writes one.
      */
    private def adoptLeftoverFastSyncRecord(): Option[BigInt] =
      if !fastSyncStateStorage.hasSyncState then None
      else
        val best = appStateStorage.getBestBlockNumber()
        val stranded =
          best > 0 && !appStateStorage.isSnapSyncDone() && !appStateStorage.isFastSyncDone() &&
            !snapHasStake()
        val floor = Option.when(stranded)(best + 1)
        val floorUpdate = floor match
          case Some(f) =>
            log.warn(
              "Fast sync was running when this node was upgraded; fast sync was removed. Its best block {} has no " +
                "state behind it, so SNAP may not take a pivot below {}. Deleting fast sync's leftover progress record.",
              best,
              f
            )
            appStateStorage.putSnapSyncMinPivotBlock(f)
          case None =>
            log.info("Deleting fast sync's leftover progress record: SNAP or a finished sync owns this database")
            appStateStorage.emptyBatchUpdate
        floorUpdate.and(fastSyncStateStorage.removeSyncState()).commit()
        floor

    /** SNAP's persisted pivot floor, unless it is spent.
      *
      * The floor is spent once SNAP's saved pivot reaches it, or once SNAP's accounts are complete. The floor is only
      * ever written before accounts complete, and a failed pivot refresh backtracks by the pivot offset, so SNAP can
      * commit (and finish its accounts at) a pivot below a floor that was its first pivot. A spent floor is cleared,
      * not applied again: a restart mid-heal must not raise the bar above the pivot SNAP already holds, where
      * `belowEscalationHint` would discard its download.
      */
    private def liveSnapPivotFloor(): Option[BigInt] =
      val stuck = appStateStorage.getSnapSyncMinPivotBlock().flatMap { floor =>
        if appStateStorage.isSnapSyncAccountsComplete() || appStateStorage.getSnapSyncPivotBlock().exists(_ >= floor)
        then
          appStateStorage.clearSnapSyncMinPivotBlock().commit()
          None
        else Some(floor)
      }
      // The sync after an escalation for a branch takes its pivot no lower than the branch's first block (B-307). The
      // clear of the escalation wrote it down, so a restart in the middle of that sync does not lose the floor; a
      // record that cannot be read is no floor, and is dropped where the pivot is checked.
      val onTheBranch = scala.util.Try(appStateStorage.getPivotOnBranch()).toOption.flatten.map(_.number)
      (stuck.toList ++ onTheBranch.toList).maxOption

    /** spec 022 D6: the one-time clear of CF `g`, whatever this start goes on to do, since a node past SNAP holds the
      * old records too. A failure costs disk space, and the next start tries again. On an upgraded datadir the space
      * stays taken until something compacts the family (see `HealingFrontierStorage.clearAll`).
      */
    private def retireHealingFrontier(): Unit =
      val frontier = new HealingFrontierStorage(flatSlotStorage.dataSource)
      try
        if HealInvariant.retireFrontierOnce(appStateStorage, frontier) then
          log.info("[HEAL-INVARIANT] Persisted healing frontier (CF g) cleared")
      catch
        case NonFatal(e) =>
          log.error(
            "[HEAL-INVARIANT] Could not clear the persisted healing frontier (CF g); the next start tries again",
            e
          )

    /** Whether the chain here came from a fast sync that finished, with nothing of SNAP's at stake.
      *
      * Such a node goes to regular sync, as it did before fast sync was removed. Starting SNAP there would leave it
      * dormant, importing nothing, while no snap peer is reachable, and a node more than 64 blocks behind would
      * download the whole state again. Regular sync does not need the trie to be complete: a missing node throws, nodes
      * fetched on demand are checked against their keccak256 hash, and repeated failures become RegularSyncStuck, which
      * starts SNAP with a pivot floor. An incomplete trie costs liveness, never a wrong root, so state completeness is
      * not tested here.
      *
      * SNAP has a stake when its saved pivot is the best block (every pivot commit sets best = pivot) or its accounts
      * are complete (healing implies that, and a healing pivot roll moves best without saving the pivot). A node
      * part-way through SNAP therefore resumes SNAP, whatever FastSyncDone says.
      */
    private def fastSyncFinishedWithoutSnapStake(): Boolean =
      appStateStorage.isFastSyncDone() && !snapHasStake()

    /** SNAP holds part of this node's state: its saved pivot is the best block, or its accounts are complete (#1434).
      *
      * `SnapSyncDone` is the only guard against a stale stake: a finished node keeps AccountsComplete = true (and its
      * saved pivot) for good, so every caller must test `isSnapSyncDone()` first, as `start()` does.
      *
      * The same test serves both startup branches: with do-snap-sync off, a restart mid-SNAP must not hand the partial
      * trie to regular sync either.
      */
    private def snapHasStake(): Boolean =
      appStateStorage.isSnapSyncAccountsComplete() ||
        appStateStorage.getSnapSyncPivotBlock().contains(appStateStorage.getBestBlockNumber())

    /** SNAP has finalized: whatever pivot floor it started with is spent. */
    private def clearSnapPivotFloor(): Unit =
      appStateStorage.clearSnapSyncMinPivotBlock().commit()
      snapPivotFailedFinalization = None // #1555: a finalized SNAP has no failed pivot left to avoid
      handoffSampleFailures.handedOff() // B-304: the samples are counted since the last hand-off
      handoffsHeldForExcluded.handedOff()

    /** Log-only: compare the stored SNAP state root with the SNAP pivot header and report whether the trie is there. */
    private def logSnapStateRootDiagnostic(): Unit =
      def short(b: ByteString): String = b.take(8).toArray.map("%02x".format(_)).mkString
      val snapStateRoot = appStateStorage.getSnapSyncStateRoot()
      val bestBlockNum = appStateStorage.getBestBlockNumber()
      val mptStorage = stateStorage.getReadOnlyStorage
      def rootExists(root: ByteString): Boolean = mptStorage.holdsNode(root)
      blockchainReader.getSnapSyncPivotBlock.flatMap(blockchainReader.getBlockHeaderByNumber) match
        case None =>
          log.info(
            "SNAP state root diagnostic: stored snapStateRoot={}, no SNAP pivot header stored, bestBlock={}",
            snapStateRoot.map(short).getOrElse("none"),
            bestBlockNum
          )
        case Some(pivot) =>
          val rootsMatch = snapStateRoot.contains(pivot.stateRoot.value)
          log.info(
            "SNAP state root diagnostic: stored snapStateRoot={}, pivotBlock={} pivotStateRoot={}, bestBlock={}, match={}",
            snapStateRoot.map(short).getOrElse("none"),
            pivot.number.value,
            short(pivot.stateRoot.value),
            bestBlockNum,
            rootsMatch
          )
          // A difference is only worth reporting while the best block IS the pivot: above it, the best block's own
          // root is not expected to equal snapStateRoot, and the pivot header is never the one executed against.
          if !rootsMatch && bestBlockNum == pivot.number.value then
            val finalized = appStateStorage.getSnapSyncFinalizedRoot()
            log.warn(
              "snapStateRoot({}) differs from the pivot header's stateRoot({}); header left untouched. " +
                "pivotRoot={}, snapRoot={}, finalizedRoot={}. Regular sync fetches any missing state on demand.",
              snapStateRoot.map(short).getOrElse("none"),
              short(pivot.stateRoot.value),
              if rootExists(pivot.stateRoot.value) then "EXISTS" else "MISSING",
              snapStateRoot.map(r => if rootExists(r) then "EXISTS" else "MISSING").getOrElse("none"),
              finalized.map(r => short(r) + (if rootExists(r) then ":EXISTS" else ":MISSING")).getOrElse("none")
            )

    def start(): Behavior[Command] =
      everStarted = true
      // spec 023 S5b-1: a pause closed it; nothing of this start's sync is spawned before it is open again
      importLock.reopen()
      val startMode = SyncController.selectSyncMode(syncConfig)

      val floorSetThisStart = adoptLeftoverFastSyncRecord()

      // Fast sync was removed, and with it this one-shot override (it cleared FastSyncDone so fast sync would run
      // again). Say so rather than ignore it silently.
      if System.getProperty("fukuii.reset-fast-sync-done", "false").equalsIgnoreCase("true") then
        log.warn("System property fukuii.reset-fast-sync-done is ignored: fast sync was removed")

      // Dangling-best-block recovery. If the persisted best-block hash points to a block that
      // isn't actually in storage, the previous sync was interrupted before the canonical tip
      // could be written (e.g. mid-SNAP container restart while account download was incomplete).
      // Without this, a set done flag sends start() to regular sync, which loops on
      // `Best block ... not found in storage` indefinitely.
      //
      // Recovery: clear ONLY the *SyncDone flags. SNAPSyncController persists its own progress
      // (snapSyncProgress / snapSyncStateRoot / snapSyncFinalizedRoot) and will resume the
      // partial download from where it left off — DO NOT reset bestBlockNumber, that would throw
      // away potentially many hours of completed account/storage/bytecode work and force a
      // genesis re-sync. Trie nodes are content-addressed, so leftover state from the prior run
      // is automatically reused as SNAP fills in the gaps.
      val persistedBest = appStateStorage.getBestBlockNumber()
      if persistedBest > 0 && blockchainReader.getBlockHeaderByNumber(persistedBest).isEmpty then
        log.warn(
          "Persisted best block {} not found in storage — clearing sync-done flags so SNAP can resume from persisted progress",
          persistedBest
        )
        appStateStorage.clearSnapSyncDone().commitSync() // spec 022 D7: with the invariant marker
        appStateStorage.clearFastSyncDone().commit()

      appStateStorage.putSyncStartingBlock(appStateStorage.getBestBlockNumber()).commit()
      retireHealingFrontier()

      // Load bootstrap checkpoints if enabled and DB is fresh (best block = 0).
      // The highest checkpoint becomes the bootstrap pivot — SNAPSyncController uses it
      // for peer filtering and pivot selection, bypassing the peer discovery delay.
      if syncConfig.useBootstrapCheckpoints && appStateStorage.getBestBlockNumber() == 0 then
        val checkpoints = syncConfig.bootstrapCheckpoints
        if checkpoints.nonEmpty then
          val (highestBlock, highestHash) = checkpoints.maxBy(_._1)
          val existingPivot = appStateStorage.getBootstrapPivotBlock()
          if existingPivot == 0 || highestBlock > existingPivot then
            import org.apache.pekko.util.ByteString
            val hashBytes = ByteString(com.chipprbots.ethereum.utils.Hex.decode(highestHash.stripPrefix("0x")))
            appStateStorage.putBootstrapPivotBlock(highestBlock, hashBytes).commit()
            log.info(
              s"Loaded bootstrap checkpoint: block $highestBlock (${highestHash.take(10)}...) " +
                s"from ${checkpoints.size} configured checkpoints"
            )
          else log.info(s"Bootstrap checkpoint already loaded (block $existingPivot), skipping")

      // A start that finds the checkpoint import key set had an import killed (spec 018 E.1, "A failed or killed
      // import"): its archive is recorded as refused, and on the unified layout its rows are cleared through the reset
      // mark, so that SNAP starts from a clean state. Before the import below is decided, so that a refused archive is
      // not run again.
      com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter
        .recoverInterrupted(appStateStorage, pathLiveSync.map(_.checkpointTarget))

      // Checkpoint sync: bootstrap a fresh datadir by importing a `.checkpoint` archive instead
      // of running SNAP. Only fires when DB is fresh (best-block == 0 and SNAP not already done).
      // Resolution order:
      //   1. `checkpoint-sync-file` if set — use the local path directly.
      //   2. else `checkpoint-sync-url` if set — download to `${datadir}/checkpoint.bin`
      //      (resumable via HTTP Range) and import.
      // On success the importer marks SNAP/bytecode/storage as done; the match below routes to
      // RegularSync. On failure we log and fall through to the normal SNAP/Regular path.
      // B-435: the download and the import run for minutes. They run off this actor's thread (blocking dispatcher), and
      // the controller answers `GetStatus` meanwhile (`importingCheckpoint`) instead of leaving every ask to time out.
      def runCheckpointSync(): Unit =
        val fileOpt: Option[java.nio.file.Path] = syncConfig.checkpointSyncFile.orElse {
          syncConfig.checkpointSyncUrl.flatMap { url =>
            // INFO-5: normalize + validate to prevent path-traversal from a crafted system-property value.
            val rawDatadir = java.nio.file.Paths.get(System.getProperty("fukuii.datadir", "."))
            val datadir = rawDatadir.normalize().toAbsolutePath()
            val target = datadir.resolve("checkpoint.bin").normalize().toAbsolutePath()
            if !target.startsWith(datadir) then
              log.warn(
                "[CHECKPOINT DOWNLOAD] Resolved path {} escapes datadir {} — skipping checkpoint download",
                target,
                datadir
              )
              None
            else
              log.info("[CHECKPOINT DOWNLOAD] {} -> {}", url, target)
              checkpointHttpClient() match
                case Left(err) =>
                  log.error("[CHECKPOINT DOWNLOAD] no client: {} — falling through to SNAP/Regular", err)
                  None
                case Right(client) =>
                  val downloader = new com.chipprbots.ethereum.blockchain.checkpoint.CheckpointDownloader(client)
                  downloader.download(url, target) match
                    case Right(_) => Some(target)
                    case Left(err) =>
                      log.error("[CHECKPOINT DOWNLOAD] failed: {} — falling through to SNAP/Regular", err)
                      None
          }
        }
        fileOpt.foreach { path =>
          val chainIdBig = configBuilder.blockchainConfig.chainId.value
          log.info("[CHECKPOINT IMPORT] starting from {} (chainId={})", path, chainIdBig)
          // spec 018 E.1 "Trust": the archive must name this chain's id and genesis, and its checkpoint block the
          // expected hash (the operator's, else the chain config's pinned one).
          val trust = com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter.Trust(
            configBuilder.blockchainConfig,
            blockchainReader.genesisHeader,
            syncConfig.checkpointSyncExpectedHash
          )
          val importer = new com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter(
            blockchainWriter,
            stateStorage,
            evmCodeStorage,
            appStateStorage,
            trust,
            unified = pathLiveSync.map(_.checkpointTarget),
            retryRefused = syncConfig.checkpointSyncRetryRefused
          )
          importer.importFromFile(path) match
            case Right(result) =>
              log.info(
                "[CHECKPOINT IMPORT] success: block={} nodes={} bytecodes={} elapsed={}s",
                result.blockNumber,
                result.nodesImported,
                result.bytecodesImported,
                result.elapsedMs / 1000
              )
            case Left(err: com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter.AlreadyRefused) =>
              log.warn(
                "[CHECKPOINT IMPORT] skipped: {} — SNAP/Regular sync runs instead. Set {} = true for one start to retry it.",
                err,
                com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporter.RetryRefusedKey
              )
            case Left(err) =>
              log.error("[CHECKPOINT IMPORT] failed: {} — falling through to SNAP/Regular", err)
        }
        // spec 018 C9 d1a: with SNAP off, a node whose import did not happen (no file, a failed download or import)
        // syncs from genesis, which has no pivot: `pivot` records nothing and this run goes on as none
        if !syncConfig.doSnapSync && !appStateStorage.isSnapSyncDone() then
          com.chipprbots.ethereum.db.storage.history.HistoryStartup
            .pivotFallsBackToGenesis(appStateStorage)
            .foreach(w => log.warn(w))

      val checkpointDue = appStateStorage.getBestBlockNumber() == 0 && !appStateStorage.isSnapSyncDone()
      val checkpointConfigured = syncConfig.checkpointSyncFile.isDefined || syncConfig.checkpointSyncUrl.isDefined
      if checkpointDue && checkpointConfigured && !checkpointAttempted then
        checkpointAttempted = true
        pipeOffActor(
          unpausable.during(com.chipprbots.ethereum.utils.UnpausableWork.CheckpointImport)(runCheckpointSync())
        )(CheckpointSyncEnded(_))
        importingCheckpoint(startMode, floorSetThisStart)
      else
        if checkpointDue && checkpointConfigured then
          // spec 023 S5b-1: a resume is no new start of the process; the archive and its one-start retry flag were
          // tried at the first, and their outcome is recorded (a refused archive) or on disk (an imported one)
          log.info("Checkpoint import not attempted again at a resume: it was attempted at this process's first start")
        else if checkpointConfigured then
          log.info(
            "Checkpoint sync configured but DB already initialized (bestBlock={}, snapDone={}); skipping import",
            appStateStorage.getBestBlockNumber(),
            appStateStorage.isSnapSyncDone()
          )
        continueStart(startMode, floorSetThisStart)

    /** The checkpoint download and import run on the blocking dispatcher (B-435). What is asked meanwhile: `GetStatus`
      * (`eth_syncing`, the miner, the health check) is answered, not held; a CL head is kept; the rest waits and is
      * handled once the import has ended and the start goes on.
      */
    private def importingCheckpoint(startMode: SyncMode, floorSetThisStart: Option[BigInt]): Behavior[Command] =
      Behaviors.withStash(SyncController.ClearingStashSize) { waiting =>
        Behaviors.receive { (_, cmd) =>
          unwrap(cmd) match
            case CheckpointSyncEnded(scala.util.Success(_)) =>
              waiting.unstashAll(continueStart(startMode, floorSetThisStart))
            case CheckpointSyncEnded(scala.util.Failure(failed)) =>
              log.error("[CHECKPOINT IMPORT] ended with an exception. The node stops syncing; restart it.", failed)
              throw failed
            case msg: SyncProtocol.GetStatus =>
              replySyncing(msg.replyTo)
              Behaviors.same
            case bh: ForkChoiceManager.BeaconHead =>
              handleBeaconHead(bh, snapSyncOpt = None)
              Behaviors.same
            case _ =>
              if waiting.isFull then
                log.warn("A message was dropped during the checkpoint import: {}", cmd.getClass.getSimpleName)
              else waiting.stash(cmd)
              Behaviors.same
        }
      }

    private def continueStart(startMode: SyncMode, floorSetThisStart: Option[BigInt]): Behavior[Command] =
      // spec 023 S5b-1: a pause asked during the checkpoint import is honoured as it ends: no sync is started
      if pausePhase == PausePhase.Running && pauseWaiters.nonEmpty then beginPause()
      else continueStartUnpaused(startMode, floorSetThisStart)

    private def continueStartUnpaused(startMode: SyncMode, floorSetThisStart: Option[BigInt]): Behavior[Command] =
      // Recovery flag: -Dfukuii.snap.clearDoneOnStart=true clears SnapSyncDone to re-enter healing.
      // Use when healing completed prematurely (BUG-006: root mismatch) to resume without a full re-sync.
      // spec 022 D7: this also takes the invariant marker, done or not, so the next SNAP run is a repair pass.
      // spec 023 S5b-1 (forge, critical): once per process, at its first start. A resume after an unfence is no new
      // start: applied again, it would send a synced node back into SNAP and a 16-20 h repair walk.
      val clearDoneAsked =
        syncConfig.doSnapSync && System.getProperty("fukuii.snap.clearDoneOnStart", "false").toBoolean
      if clearDoneAsked && clearDoneOnStartConsidered then
        log.info("fukuii.snap.clearDoneOnStart is for the process's first start: not applied again at a resume")
      else if clearDoneAsked then
        if HealInvariant.clearDoneOnStart(appStateStorage) then
          log.warn("fukuii.snap.clearDoneOnStart=true: clearing SnapSyncDone to re-enter SNAP healing")
      clearDoneOnStartConsidered = true

      // B-523: a SNAP that was killed between its done marker and the task-file clean-up left the files (about 4.4 GB on
      // ETC mainnet) and their paths. Nothing reads them once done; finish the job. A no-op unless SnapSyncDone is set.
      SnapTaskFileCleanup.discardFinishedTaskFiles(
        appStateStorage,
        scala.util
          .Try(nodeConfig.getString("datadir"))
          .toOption
          .map(d => StorageTaskFile.dirUnder(java.nio.file.Paths.get(d))),
        (p, e) => log.warn("Could not delete SNAP task file {}: {}", p, e)
      )

      // #1692: pruning on a store SNAP or a checkpoint filled could delete a trie node another position still used, and
      // a clean audit pass finished before this version says nothing of a hole that came after it. One more full pass
      // per datadir, once, before the audit's gate is read. Its repairs pin the count, so they are never pruned.
      if !onTheGuard && appStateStorage.forceAuditPassOnce() then
        log.info(
          "[HEAL-AUDIT] One full audit pass will run on this datadir, once (#1692): it fetches back and repairs any " +
            "trie node that an earlier version's pruning may have deleted. It runs off the critical path."
        )

      // FastSyncDone is a legacy flag; nothing sets it any more, and the recovery paths below still clear it. With SNAP
      // on and not done, it sends the node to regular sync only when SNAP has no stake here (see
      // `fastSyncFinishedWithoutSnapStake`). Starting SNAP never cleared the flag, so a node part-way through SNAP can
      // carry it, and that node must resume SNAP.
      (appStateStorage.isSnapSyncDone(), startMode) match
        case (false, SyncMode.Snap) if fastSyncFinishedWithoutSnapStake() =>
          log.info(
            "Fast sync finished on this node earlier and SNAP has no progress here; continuing with regular sync"
          )
          startRegularSync()._2
        case (false, SyncMode.Snap) =>
          // A live floor means the best block came from an interrupted fast sync and has no state: SNAP must pick a
          // pivot above it, as after RegularSyncStuck, or its "pivot not ahead of local state" check takes that block
          // for a synced chain and hands the node to regular sync without state.
          val floor = liveSnapPivotFloor()
          floor.foreach(f => log.info("SNAP starts with a pivot floor of {} (left by an interrupted fast sync)", f))
          startSnapSync(minPivotBlock = floor)
        case (true, SyncMode.Snap) if onTheGuard =>
          // spec 018 C5a part 10: the hand-off wrote the recovery flags with the state, and nothing on this layout
          // scans or repairs the hash-keyed store they are about. B-369: a flag the hand-off withheld, or a pivot no
          // clean pass has covered, is paid by the background audit on the position store (one pass per pivot), which
          // `startRegularSync` starts: no scan, and no block, at this start.
          log.info("SNAP sync completed on this node: regular sync follows the chain from the state that is held")
          startRegularSync()._2
        case (true, SyncMode.Snap) =>
          log.warn("do-snap-sync is true but SNAP sync already completed")
          // Diagnostic only. Nothing here may write a block header: a header's hash covers its stateRoot, so rewriting
          // it forges a block (new hash, no body) and, because storeBlockHeader also writes number->hash, repoints the
          // canonical index at it. An earlier version did that to the BEST block and broke every node that had
          // imported past its pivot. The comparison is against the SNAP pivot header, not the best block: once regular
          // sync has imported blocks above the pivot, the best block's root legitimately differs from snapStateRoot.
          logSnapStateRootDiagnostic()
          val needBytecode = !appStateStorage.isBytecodeRecoveryDone()
          val needStorage = !appStateStorage.isStorageRecoveryDone()
          if !(needBytecode || needStorage) then startRegularSync()._2
          else if auditGate == BackgroundAudit.Gate.Run then
            // spec 022 decision 14: these flags say a pass ran, and this arm is their only reader. With the audit on, its
            // pass is what pays them, with no block on a node where nothing is missing. Import's bulk recovery stays the
            // backstop for code import finds really missing, so a block remains where something is.
            log.info(
              s"Recovery flags are down (bytecode=${!needBytecode}, storage=${!needStorage}): no scan at this start. The " +
                "background audit pays this debt, with regular sync running."
            )
            startRegularSync()._2
          else startRecovery(needBytecode, needStorage, recoveryScanRoot())
        case (false, SyncMode.Regular) if snapHasStake() =>
          // #1434: do-snap-sync is off, but SNAP was running here and left work behind (a restart mid-heal, or mid-download
          // with best = pivot). Regular sync on that partial trie only fetches nodes on demand, and its stuck handler
          // would re-run SNAP from a new pivot, discarding the download. Resume SNAP where it stopped.
          log.warn("do-snap-sync is off, but SNAP has progress here and has not finished; resuming SNAP")
          startSnapSync(minPivotBlock = liveSnapPivotFloor())
        case (_, SyncMode.Regular) =>
          // Says what actually happens. Regular sync fetches missing nodes on demand (redownload-missing-state-nodes);
          // when peers cannot serve them BlockImporter reports RegularSyncStuck, and that handler starts SNAP whatever
          // do-snap-sync says. Changing that escape to honour do-snap-sync would leave such a node with no way out.
          // Logged at ERROR once, by the start that found the stranded node; later starts note it at INFO.
          liveSnapPivotFloor().foreach { floor =>
            if floorSetThisStart.contains(floor) then
              log.error(
                "Fast sync was in progress when this node was upgraded; fast sync was removed. Its best block {} has " +
                  "no state behind it, and do-snap-sync is off, so regular sync starts there and fetches the missing " +
                  "state from peers node by node. If peers cannot serve it, regular sync reports itself stuck and the " +
                  "node re-syncs with SNAP from a newer pivot, even with do-snap-sync off. Set " +
                  "fukuii.sync.do-snap-sync = true to start with SNAP instead.",
                floor - 1
              )
            else
              log.info(
                "Block {} (reached by an interrupted fast sync) still lacks state; regular sync fetches it on demand",
                floor - 1
              )
          }
          startRegularSync()._2

    /** Begins a SNAP sync. On the unified layout the port is asked first, off this thread ([[PathLiveSyncPort]]): every
      * route into SNAP comes here, so none starts one over a state the node followed the chain to.
      */
    def startSnapSync(minPivotBlock: Option[BigInt] = None): Behavior[Command] =
      pathLiveSync match
        case None => spawnSnapSync(minPivotBlock)
        case Some(port) if HeaderChainCheck.isProofOfWork(configBuilder.blockchainConfig) =>
          // spec 018 C6 (T241/T242): the snap peers are counted first, before the check, which clears a genesis state
          // that regular sync from the genesis would still need
          val holdsOnlyGenesis = port.holdsOnlyGenesis()
          countSnapPeers()
          timers.startTimerWithFixedDelay(SnapPeersRecountKey, SnapPeersRecount, SyncController.SnapStartRecheckDelay)
          if holdsOnlyGenesis then
            timers.startSingleTimer(SnapPeersWaitOverKey, SnapPeersWaitOver, port.snapPeers.powWait)
          checkingSnapStart(port, Some(SnapPeersPending(minPivotBlock, holdsOnlyGenesis)))
        case Some(port) =>
          askBeforeSnap(port, minPivotBlock)
          checkingSnapStart(port, None)

    private val SnapPeersRecountKey = "snap-peers-recount"
    private val SnapPeersWaitOverKey = "snap-peers-wait-over"

    /** The snap-peer precondition under way (spec 018 C6): for the SNAP start of `minPivotBlock`, its last count, and
      * whether the line that it waits was said.
      *
      * The count is asked again every [[SyncController.SnapStartRecheckDelay]] (`ticks` of them so far). A node at its
      * genesis whose peer manager does not answer is therefore re-asked each time, and said so at WARN: after
      * [[SnapPeersNoCountWarnTicks]] ticks and then once a minute. The wait is bounded all the same: when `powWait` is
      * over (`waitOver`) the count is asked once more and decides; if that last count does not come within
      * [[SnapPeersFinalCountTicks]] ticks either, the last count made decides, and with none ever made SNAP begins
      * (what its own wait for peers does is what is left), said at WARN.
      */
    final private case class SnapPeersPending(
        minPivotBlock: Option[BigInt],
        holdsOnlyGenesis: Boolean,
        count: Option[PathLiveSync.SnapPeerCount] = None,
        saidWaiting: Boolean = false,
        ticks: Int = 0,
        waitOver: Boolean = false,
        ticksSinceWaitOver: Int = 0
    )

    private val SnapPeersNoCountWarnTicks = 2
    private val SnapPeersFinalCountTicks = 2
    private def snapPeersTicksPerMinute: Int = (1.minute / SyncController.SnapStartRecheckDelay).toInt.max(1)

    private def countSnapPeers(): Unit =
      networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd(
        handshakedPeersAdapter
      )

    private def askBeforeSnap(port: PathLiveSyncPort, minPivotBlock: Option[BigInt]): Unit =
      pipeOffActor(port.beforeSnap())(SnapStartChecked(minPivotBlock, _))

    /** While the port says whether a SNAP sync may begin (spec 018 C5a part 10). A head the consensus client names is
      * kept for the pivot; everything else waits for the sync that follows, which is SNAP or regular sync.
      */
    private def checkingSnapStart(port: PathLiveSyncPort, peersFirst: Option[SnapPeersPending]): Behavior[Command] =
      Behaviors.withStash(SyncController.ClearingStashSize) { waiting =>
        var snapPeers = peersFirst
        // the precondition has said: SNAP's check is asked, or regular sync runs from the genesis
        def concluded(pending: SnapPeersPending, verdict: PathLiveSync.SnapPeerVerdict): Behavior[Command] =
          import PathLiveSync.SnapPeerVerdict.*
          verdict match
            case Wait =>
              if !pending.saidWaiting then
                log.info(
                  s"[SNAP-PEERS] ${pending.count.fold("No count of the peers yet")(_.describe)}: a proof-of-work " +
                    s"node at its genesis waits up to ${port.snapPeers.powWait.toMinutes} min for " +
                    s"${port.snapPeers.minSnapPeers} snap-capable peers before SNAP begins"
                )
              snapPeers = Some(pending.copy(saidWaiting = true))
              Behaviors.same
            case Begin =>
              snapPeers = None
              timers.cancel(SnapPeersRecountKey)
              timers.cancel(SnapPeersWaitOverKey)
              val min = port.snapPeers.minSnapPeers
              pending.count match
                case None =>
                  log.warn(
                    s"[SNAP-PEERS] SNAP starts with an unknown number of peers (no count came from the peer manager); " +
                      s"min-snap-peers = $min"
                  )
                case Some(c) =>
                  // under the minimum the line says so (EG-12): SNAP begins with the peers there are
                  val against = if c.snapCapable < min then s"${c.snapCapable} < min $min" else s"min-snap-peers = $min"
                  log.info(s"[SNAP-PEERS] SNAP starts with ${c.describe}; $against")
              askBeforeSnap(port, pending.minPivotBlock)
              Behaviors.same
            case RegularSyncFromGenesis =>
              snapPeers = None
              timers.cancel(SnapPeersRecountKey)
              timers.cancel(SnapPeersWaitOverKey)
              log.warn(
                s"[SNAP-PEERS] No snap-capable peer, or no peer ahead of this node's head (B-664), came in " +
                  s"${port.snapPeers.powWait.toMinutes} min " +
                  s"(${pending.count.fold("no count")(_.describe)}). On a proof-of-work chain this node syncs by " +
                  "regular sync from its genesis instead, on the unified state layout. A SNAP sync never starts over the " +
                  "state it then holds: to sync by SNAP, start again on a fresh datadir with a snap-serving peer " +
                  "(static-nodes.json or sync.snap-sync.snap-server-peers)."
              )
              // spec 018 C9 d1a: a full sync has no pivot; `pivot` records nothing and this run goes on as none
              com.chipprbots.ethereum.db.storage.history.HistoryStartup
                .pivotFallsBackToGenesis(appStateStorage)
                .foreach(w => log.warn(w))
              waiting.unstashAll(startRegularSync()._2)
        Behaviors.receive { (_, cmd) =>
          unwrap(cmd) match
            case com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers(peers)
                if snapPeers.isDefined =>
              val pending = snapPeers.get
              // B-664: the peers ahead of this node's head are counted too; with none, SNAP does not begin
              val head = blockchainReader.getBestBlockHeader.map(h =>
                (h.number.value, blockchainReader.getChainWeightByHash(h.hash))
              )
              val count =
                PathLiveSync.countSnapPeers(
                  peers.map((peer, info) => (peer.nodeId, info)),
                  port.snapPeers.declaredNow,
                  head
                )
              val counted = pending.copy(count = Some(count))
              snapPeers = Some(counted)
              concluded(
                counted,
                PathLiveSync.snapPeerVerdict(
                  counted.count,
                  proofOfWork = true,
                  counted.holdsOnlyGenesis,
                  port.snapPeers.minSnapPeers,
                  waitOver = counted.waitOver
                )
              )
            case SnapPeersRecount if snapPeers.isDefined =>
              val pending = snapPeers.get
              val ticked = pending.copy(
                ticks = pending.ticks + 1,
                ticksSinceWaitOver = if pending.waitOver then pending.ticksSinceWaitOver + 1 else 0
              )
              snapPeers = Some(ticked)
              if ticked.waitOver && ticked.ticksSinceWaitOver >= SnapPeersFinalCountTicks then
                // the count asked for at the end of the wait did not come: the last one made decides (bounded)
                log.warn(
                  s"[SNAP-PEERS] The peer manager did not answer the final count at the end of the wait; deciding on " +
                    s"${ticked.count.fold("no count")(_.describe)}"
                )
                concluded(
                  ticked,
                  PathLiveSync.snapPeerVerdict(
                    ticked.count,
                    proofOfWork = true,
                    ticked.holdsOnlyGenesis,
                    port.snapPeers.minSnapPeers,
                    waitOver = true
                  )
                )
              // a node whose genesis state is not what it holds waits for nothing: a count that did not come in this
              // time is given up on, and the start goes on
              else if ticked.count.isEmpty && !ticked.holdsOnlyGenesis then
                concluded(ticked, PathLiveSync.SnapPeerVerdict.Begin)
              else
                if ticked.holdsOnlyGenesis && !ticked.waitOver then
                  val minute = ticked.ticks % snapPeersTicksPerMinute == 0
                  ticked.count match
                    case None if ticked.ticks == SnapPeersNoCountWarnTicks || minute =>
                      log.warn(
                        s"[SNAP-PEERS] The peer manager has not answered ${ticked.ticks} counts of the snap peers " +
                          s"(asked every ${SyncController.SnapStartRecheckDelay.toSeconds} s); still asking. The wait of " +
                          s"${port.snapPeers.powWait.toMinutes} min ends with SNAP beginning on an unknown number of " +
                          "peers if no count ever comes"
                      )
                    case Some(c) if minute =>
                      log.info(
                        s"[SNAP-PEERS] Still waiting for ${port.snapPeers.minSnapPeers} snap-capable peers: " +
                          c.describe
                      )
                    case _ => ()
                countSnapPeers()
                Behaviors.same
            case SnapPeersWaitOver if snapPeers.isDefined =>
              // the count may be up to a tick old: it is made again, and the answer decides (HandshakedPeers, above)
              snapPeers = Some(snapPeers.get.copy(waitOver = true, ticksSinceWaitOver = 0))
              countSnapPeers()
              Behaviors.same
            case SnapPeersRecount | SnapPeersWaitOver => Behaviors.same
            case msg: SyncProtocol.GetStatus          =>
              // B-435: the wait for peers, and the check before SNAP (asked again every 5 s while it says wait), can be
              // long: eth_syncing and the miner's ask are answered, not stashed until after their timeout
              replySyncing(msg.replyTo)
              Behaviors.same
            case SnapStartChecked(minPivot, scala.util.Success(SnapStartOnGuard.Begin(clearedGenesis))) =>
              if clearedGenesis then
                log.info("[STATE-CLEAR] The genesis state is cleared: the SNAP sync writes the state from scratch")
              waiting.unstashAll(spawnSnapSync(minPivot))
            case SnapStartChecked(minPivot, scala.util.Success(SnapStartOnGuard.Wait(why))) =>
              log.info(
                s"[STATE-PATH-LIVE] A SNAP sync does not begin yet: $why. Asked again in " +
                  s"${SyncController.SnapStartRecheckDelay.toSeconds} s"
              )
              timers.startSingleTimer(SnapStartRecheck(minPivot), SyncController.SnapStartRecheckDelay)
              Behaviors.same
            case SnapStartRecheck(minPivot) =>
              askBeforeSnap(port, minPivot)
              Behaviors.same
            case SnapStartChecked(_, scala.util.Success(SnapStartOnGuard.Refused(why))) =>
              log.error(
                s"[STATE-PATH-LIVE] A SNAP sync does not begin: $why. Regular sync runs on the state that is held; a " +
                  "state this node cannot follow the chain with is given up through the escalation."
              )
              waiting.unstashAll(startRegularSync()._2)
            case SnapStartChecked(_, scala.util.Success(SnapStartOnGuard.HoldsState(block))) =>
              log.info(
                s"[STATE-PATH-LIVE] Regular-syncing on the state it holds (block $block); SNAP not needed. A state " +
                  "this node cannot follow the chain with is given up through the escalation."
              )
              waiting.unstashAll(startRegularSync()._2)
            case SnapStartChecked(_, scala.util.Failure(failed)) =>
              // a clear that began and did not end leaves its mark, and the next start finishes it
              log.error(
                "[STATE-CLEAR] The check before a SNAP sync failed. The node stops syncing; restart it.",
                failed
              )
              throw failed
            case bh: ForkChoiceManager.BeaconHead =>
              handleBeaconHead(bh, snapSyncOpt = None)
              Behaviors.same
            case _ =>
              if waiting.isFull then
                log.warn("A message was dropped while a SNAP sync's start is checked: {}", cmd.getClass.getSimpleName)
              else waiting.stash(cmd)
              Behaviors.same
        }
      }

    private def spawnSnapSync(minPivotBlock: Option[BigInt]): Behavior[Command] =
      // MIGRATION: EC.global removed (C2). SNAPSyncController.apply requires an implicit EC;
      // provide the actor's dedicated dispatcher so Futures it creates stay off the global pool.
      given scala.concurrent.ExecutionContext = ctx.executionContext
      log.info("Starting SNAP sync mode")
      syncGeneration += 1
      // spec 018 C9 d5: never while SNAP runs
      stopHistoryMaintenance()
      txGossipGate.stateSyncStarted()
      withdrawChainWeightInvariant("SNAP is starting; the pivot carries an estimate until the headers reach it")

      val snapSyncConfig = loadSnapSyncConfig()

      val snapSync = ctx
        .spawn(
          SNAPSyncController(
            blockchainReader,
            blockchainWriter,
            appStateStorage,
            stateStorage,
            evmCodeStorage,
            flatSlotStorage,
            networkPeerManager,
            peerEventBus,
            syncConfig,
            snapSyncConfig,
            scheduler,
            blacklist,
            syncController = snapAdapter,
            failedFinalizationPivot = snapPivotFailedFinalization,
            headerChainCheck = snapHeaderChainCheck,
            peerScoringManager = peerScoringManager,
            handoff = pathLiveSync.map(_.handoff),
            offActorWrites = offActorWrites
          ),
          s"${SyncController.SnapSyncChildPrefix}$syncGeneration",
          DispatcherSelector.fromConfig("sync-dispatcher")
        )

      // §7c-D4: STOP-AND-ALERT — watch the active SNAP controller so an unexpected crash alerts loudly rather than
      // silently corrupting in-flight session state. Replaced by the benign SnapSyncTerminated watch when SNAP finalises
      // into background backfill; unwatched before each intentional ctx.stop(snapSync).
      ctx.watchWith(snapSync, SnapSyncCriticalFailure)
      historySnapSync = Some(snapSync)

      // Register SNAPSyncController with NetworkPeerManagerActor for message routing
      networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor
        .RegisterSnapSyncControllerCmd(snapSync)

      // If a CL-driven head arrived before SNAP started (post-merge chains), prime the new
      // SNAP actor with it so pivot selection skips the TD-based path entirely.
      if clPivotEnabled then
        latestBeaconHead.foreach { bh =>
          log.info(
            "Priming SNAP sync with buffered CL beacon head {} (knownHeader={})",
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(bh.headHash),
            bh.knownHeader.map(_.number).getOrElse("unknown")
          )
          snapSync ! SNAPSyncController.CLPivotHint(bh.headHash, bh.knownHeader)
        }

      minPivotBlock.foreach { minBlock =>
        log.info("Sending MinPivotBlock({}) to new SNAP sync actor", minBlock)
        snapSync ! SNAPSyncController.MinPivotBlock(minBlock)
      }
      snapSync ! SNAPSyncController.Start
      runningSnapSync(snapSync)

    /** Starts (or restarts) regular sync. Returns the spawned `regularSync` ref AND the next `Behavior[Command]` to
      * enter: normally `runningRegularSync`, or — when `resumeBackfill` triggers a standalone backfill resumer —
      * `runningRegularSyncWithStandaloneBackfill`. Callers that need the ref for a death-watch (e.g. the SNAP-finalised
      * path) use `._1`; callers that just transition use `._2`.
      */
    def startRegularSync(resumeBackfill: Boolean = true): (TypedActorRef[RegularSync.Command], Behavior[Command]) =
      // The previous regular sync's, whichever way it ended (a stop is async, and the new one is named apart)
      stopRegularSyncPeersClient()
      syncGeneration += 1
      stateEscalation.foreach(_.regularSyncStarted())
      txGossipGate.stateSyncFinished()
      // H3: while a re-SNAP count stands, imports are measured from a baseline. The first regular sync after a re-SNAP
      // sets it where it starts (SNAP's pivot is no import); any other start keeps it, so a restart forgets no import.
      // A re-SNAP whose wait ended in another state (a bulk code recovery) had its ResnapDue dropped there: forget it,
      // as a node restart does, so the next stuck schedules one again rather than being taken for a repeat.
      if pendingResnap.isDefined && !timers.isTimerActive(ResnapDueKey) then pendingResnap = None
      val resnaps = appStateStorage.regularSyncStuckResnaps()
      RegularSyncMetrics.setConsecutiveResnaps(resnaps)
      if resnaps > 0 then
        if appStateStorage.resnapBaseline().isEmpty then
          appStateStorage.putRegularSyncStuck(resnaps, Some(blockchainReader.getBestBlockNumber)).commit()
        timers.startTimerWithFixedDelay(ResnapCheckKey, ResnapCheck, SyncController.ResnapCheckInterval)

      // spec 022 D7 (review hunter): regular sync fetches a missing node on demand and stores it alone, present over
      // children that may be absent. A clean hand-off has written SnapSyncDone by now, with the walk behind it. Every other
      // route here (SNAP's `Done` with no finalisation, a finalisation that found no pivot header, do-snap-sync off) has
      // not, so what is present is no longer vouched for. No catch: a marker that cannot be removed must not be left to
      // look true while regular sync writes under it.
      if !appStateStorage.isSnapSyncDone() && appStateStorage.isSnapHealInvariantPresent() then
        log.warn("[HEAL-INVARIANT] Regular sync starting with SNAP not done: marker removed")
        appStateStorage.clearSnapHealInvariant().commitSync()

      // spec 018 C9 d6: every route into regular sync after a SNAP hand-off or a checkpoint import comes here, and both
      // move L (to P + 1, C + 1). Peers learn it with the next Status or BlockRangeUpdate; this sends nothing (H1).
      appStateStorage.historyRange.refresh()

      // Every route out of a bulk bytecode recovery ends here, so this is where its result is checked. The recovery
      // actor marks itself done on abandonment, a crashed coordinator, or a failed scan, so success is read from the
      // code store, not from that flag. FAIL LOUDLY: the importer will hit the same code again.
      bulkCodeRecoveryTrigger.foreach { codeHash =>
        bulkCodeRecoveryTrigger = None
        if evmCodeStorage.get(codeHash).isDefined then
          log.info("Bulk bytecode recovery finished: the code that triggered it is now stored. Resuming regular sync.")
          if appStateStorage.bulkBytecodeRecoveryFailures() != 0 then
            appStateStorage.putBulkBytecodeRecoveryFailures(0).commit()
        else
          val failures = appStateStorage.bulkBytecodeRecoveryFailures() + 1
          log.error(
            "Bulk bytecode recovery finished but contract code {} is STILL missing (failure {} of {}). Possible causes: " +
              "no peer served it; its account is not in the scanned trie; a subtree the scan could not read holds it; or " +
              "the scan could not run at all (logged above). Block import will now fetch that hash on its own.",
            com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(codeHash),
            failures,
            SyncController.MaxBulkBytecodeRecoveryFailures
          )
          // A scan that could not run settles nothing, the cap included (spec 022 T050a): only a pass stops the next start's.
          if failures >= SyncController.MaxBulkBytecodeRecoveryFailures && !recoveryScanCouldNotRun then
            log.error(
              "Giving up on bulk bytecode recovery after {} failures: marking bytecodeRecoveryDone so restarts stop " +
                "repeating a full trie scan. Missing code is still fetched one hash at a time at import.",
              failures
            )
            appStateStorage
              .bytecodeRecoveryDone()
              .and(appStateStorage.putBulkBytecodeRecoveryFailures(failures))
              .commit()
          else
            appStateStorage
              .clearBytecodeRecoveryDone()
              .and(appStateStorage.putBulkBytecodeRecoveryFailures(failures))
              .commit()
      }
      recoveryScanCouldNotRun = false

      // #1654: a SNAP hand-off has consumed its pending mark by now; any other way here drops it. Then the operator's
      // -Dfukuii.seed-chain-weights=HASH1:TD1,... (a trusted weight for a BASE; ChainWeightSeed says where the value
      // comes from).
      if appStateStorage.isChainWeightSnapPending() then appStateStorage.clearChainWeightSnapPending().commitSync()
      applyChainWeightSeeds()

      // Register self as calibration target so NetworkPeerManagerActor can push the correct
      // cumulative TD when it detects a TD-PROXY-GAP at peer handshake (stale genesis-proxy TD
      // stored by SNAP finalization when no ETH68 peers were available at that time).
      networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor
        .RegisterChainWeightCalibrationTargetCmd(cwCalibrationAdapter)

      // Unconditional timed calibration: fire CalibrateChainWeightNow 30s after RegularSync starts.
      // NPA forwards bestNetworkTip (best ETH68 peer TD seen since startup) to this actor.
      // Handles multi-restart TD drift that falls below the TD-PROXY-GAP 10,000× threshold
      // (e.g. Restart #7 ratio=7,411×). For pure ETH69 networks, NPA sends a (0,0) sentinel
      // and tier-3 local chain computation fires instead.
      ctx.system.scheduler.scheduleOnce(
        java.time.Duration.ofSeconds(30),
        () => networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.CalibrateChainWeightNowCmd,
        ctx.executionContext
      )

      val peersClient =
        ctx.spawn(
          Behaviors
            .supervise(
              PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
            )
            .onFailure[Throwable](
              // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
              SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
            ),
          s"peers-client-$syncGeneration",
          DispatcherSelector.fromConfig("sync-dispatcher")
        )
      regularSyncPeersClient = Some(peersClient)
      val regularSync = ctx
        .spawn(
          RegularSync.apply(
            peersClient,
            networkPeerManager,
            peerEventBus,
            consensus,
            blockchain,
            blockchainReader,
            blockchainWriter,
            stateStorage,
            evmCodeStorage, {
              val br = new BranchResolution(
                blockchainReader,
                designatedHeadOpt,
                backfillStallAfter = syncConfig.backfillStallTimeout,
                // the consensus's own: a tie a coin decides is decided once for the headers and the branch (B-284)
                powForkChoice = consensus.powForkChoice,
                terminalTotalDifficulty = configBuilder.blockchainConfig.terminalTotalDifficulty
              )
              br.messConfig = messConfig
              br
            },
            validators.blockValidator,
            blacklist,
            syncConfig,
            ommersPool,
            pendingTransactionsManager,
            blockTopic,
            configBuilder,
            ctx.self,
            importLock,
            historyRange = () => appStateStorage.historyRange.current,
            reorgState = reorgState,
            onCaughtUp = () => txGossipGate.markSynced("regular sync reached the best block peers announced"),
            txPoolHead = txPoolHead,
            fence = fence
          ),
          s"regular-sync-$syncGeneration",
          DispatcherSelector.fromConfig("sync-dispatcher")
        )
      regularSync ! SyncProtocol.Start
      ctx.watchWith(regularSync, RegularSyncTerminated(regularSync))
      startBackgroundAudit()
      startChainWeightReconcile()
      // After SNAP completes, chain backfill (#1162) writes headers / bodies / receipts in the
      // background. If the node was killed mid-backfill, persisted cursors (#1169) tell us how
      // far it got — spawn a standalone ChainDownloader to finish the job alongside regular sync.
      // Suppressed when called from the SnapSyncFinalized path: SNAPSyncController already owns
      // the live backfill actor in that flow.
      val nextBehavior =
        if resumeBackfill then maybeStartBackfillResume(regularSync).getOrElse(runningRegularSync(regularSync))
        else runningRegularSync(regularSync)
      // spec 018 C9 d5: the history prune and the transaction-index window run beside regular sync. Not when SNAP's own
      // downloader is alive (`resumeBackfill = false`: the SnapSyncFinalized path): they start when it is done.
      if resumeBackfill then startHistoryMaintenance() else stopHistoryMaintenance()
      (regularSync, nextBehavior)

    // On the unified layout the audit walks the position store from the anchor's root and repairs a hole by position
    // (`repairNodeAt`), never the hash-keyed store, which the layout does not read and its clear never deletes (spec
    // 018 C5a part 10, C5b, B-369). A guard with no position store has nothing to walk: the hash-store audit would
    // fetch the whole trie into the store the layout never reads, so the gate is Disabled there, as it was before.
    private def auditGate: BackgroundAudit.Gate =
      if onTheGuard && blockchainWriter.positionRepairs.isEmpty then BackgroundAudit.Gate.Disabled
      else BackgroundAudit.gate(backgroundAuditEnabled, stateStorage, appStateStorage)

    /** A node on the unified state layout (spec 018 C5a part 10): nothing of the hash-keyed store is repaired, scanned
      * or audited, and no SNAP sync starts over the state that is held.
      */
    private def onTheGuard: Boolean = pathLiveSync.isDefined

    /** Every route into regular sync comes here, a restart of it included, so a previous incarnation's audit goes
      * first. A failed audit restarts from its saved place and gives up after a few tries with nothing else harmed: it
      * is off the critical path, and the next start tries again.
      */
    private def startBackgroundAudit(): Unit =
      stopBackgroundAudit()
      auditGate match
        case BackgroundAudit.Gate.Run =>
          backgroundAudit = Some(
            ctx.spawn(
              Behaviors
                .supervise(
                  BackgroundAudit.forNode(
                    blockchainReader,
                    appStateStorage,
                    stateStorage,
                    evmCodeStorage,
                    networkPeerManager,
                    peerEventBus,
                    syncConfig,
                    positions = if onTheGuard then blockchainWriter.positionRepairs else None,
                    writes = offActorWrites
                  )
                )
                .onFailure[Exception](
                  SupervisorStrategy.restartWithBackoff(1.minute, 30.minutes, 0.2).withMaxRestarts(5)
                ),
              s"background-audit-$syncGeneration",
              DispatcherSelector.blocking()
            )
          )
          // Its status may be asked of it (the dashboard's Storage view): nothing else is handed out.
          BackgroundAudit.publish(backgroundAudit)
        case BackgroundAudit.Gate.CannotRepair => sayAuditOff("pruning.mode = inmemory")
        case BackgroundAudit.Gate.Disabled     => sayAuditOff(s"fukuii.sync.${BackgroundAudit.EnabledPath} = false")
        case BackgroundAudit.Gate.NotOwed      => ()

    private def sayAuditOff(why: String): Unit =
      if !saidAuditOff then
        saidAuditOff = true
        log.info(s"[HEAL-AUDIT] Off: $why")

    /** Decision 9. A stopped audit's Futures still finish, and they write nothing. */
    private def stopBackgroundAudit(): Unit =
      backgroundAudit.foreach(ctx.stop)
      backgroundAudit = None
      BackgroundAudit.publish(None)

    // ---- stored chain weights (#1654) --------------------------------------------------------------------------------

    /** Every route into regular sync comes here. One pass at a time: a pass still running is left alone, and a new one
      * waits on [[chainWeightPassLock]] for a superseded one to end at its next step. A pass runs unless the
      * chain-weight marker stands, and resumes from its saved place. Nothing of it runs on this actor's thread but the
      * start.
      */
    private def startChainWeightReconcile(): Unit =
      val active = chainWeightPass.exists { case (_, ended) => !ended.get() }
      if chainWeightReconcileOn && !active && !appStateStorage.hasChainWeightInvariant() then
        val ended = new java.util.concurrent.atomic.AtomicBoolean(false)
        val pass = chainWeightPassLock.lock
          .surround {
            def once: IO[ChainWeightReconcile.Outcome] = IO.defer {
              val e = chainWeightEpoch.current
              ChainWeightReconcile.run(
                ChainWeightReconcile.Engine(blockchainReader, blockchainWriter, appStateStorage),
                importLock,
                chainWeightEpoch,
                e,
                appStateStorage,
                chainWeightLog
              )
            }
            // A seeded pass re-derives the blocks above an operator's seed and sets no marker; then the pass from
            // genesis runs, and waits where the headers below the seed are not in yet.
            once.flatMap {
              case ChainWeightReconcile.Outcome.Seeded(_) => once
              case other                                  => IO.pure(other)
            }
          }
          .handleErrorWith { e =>
            // Off the critical path: logged, and the next regular-sync start resumes from the saved place.
            IO(chainWeightLog.error("[CW-RECONCILE] failed; the next regular-sync start resumes it", e))
              .as(ChainWeightReconcile.Outcome.Superseded)
          }
          .guarantee(IO(ended.set(true)))
        chainWeightPass = Some((pass.unsafeRunCancelable()(using IORuntime.global), ended))

    /** Supersede the running pass: it writes nothing more, and ends at its next step. */
    private def stopChainWeightReconcile(): Unit =
      val _ = stopChainWeightReconcileAwaited()

    /** [[stopChainWeightReconcile]], completing once the pass has ended (spec 023 S5b-1): its step under way included.
      */
    private def stopChainWeightReconcileAwaited(): scala.concurrent.Future[Unit] =
      chainWeightEpoch.supersede(())
      val ended = chainWeightPass.fold(scala.concurrent.Future.unit) { case (cancel, _) => cancel() }
      chainWeightPass = None
      ended

    /** A SNAP start: the marker goes, and whether the hand-off may set it again is recorded with it
      * ([[ChainWeightReconcile.atSnapStart]]). Atomic against a pass's final batch, with no lock on this thread.
      */
    private def withdrawChainWeightInvariant(why: String): Unit =
      val stood = appStateStorage.hasChainWeightInvariant()
      val handOffMaySet =
        chainWeightEpoch.supersede(ChainWeightReconcile.atSnapStart(blockchainReader, appStateStorage))
      stopChainWeightReconcile()
      if stood then
        chainWeightLog.info(
          s"[CW-RECONCILE] chain-weight marker withdrawn: $why; an exact hand-off sets it again (pending=$handOffMaySet)"
        )

    /** A SNAP hand-off: the marker is set again only if this SNAP began on an exact chain and its pivot weight follows
      * from its parent's ([[ChainWeightReconcile.atSnapHandOff]]). Otherwise the pass checks every weight from genesis.
      */
    private def markChainWeightsAfterSnap(pivot: BigInt): Unit =
      if chainWeightEpoch.supersede(ChainWeightReconcile.atSnapHandOff(blockchainReader, appStateStorage, pivot)) then
        chainWeightLog.info(s"[CW-RECONCILE] SNAP pivot $pivot closes an exact chain: marker set, no pass needed")
      else
        chainWeightLog.info(
          s"[CW-RECONCILE] SNAP pivot $pivot: marker not set (estimated pivot weight, or the chain below was not known " +
            "exact when this SNAP began); a pass checks every weight from genesis once the headers are in"
        )

    /** A calibration write (#1654), on this thread with no lock: atomic against a pass's saves and final batch through
      * the epoch's monitor, which is held only for one small commit. Refused while the marker stands (every weight is
      * exact then). Otherwise it supersedes a running pass, drops a saved place at or above this block so the next pass
      * checks the value written here, and starts the pass again.
      */
    private def writeCalibratedWeight(header: BlockHeader, weight: ChainWeight): Boolean =
      val written = chainWeightEpoch.supersede {
        if appStateStorage.hasChainWeightInvariant() then false
        else
          val placeAbove = appStateStorage
            .getChainWeightReconcileProgress()
            .flatMap(ChainWeightReconcile.decode)
            .exists(_.cursor.number >= header.number.value)
          val write = blockchainWriter.storeChainWeight(header.hash, weight)
          (if placeAbove then write.and(appStateStorage.removeChainWeightReconcileProgress()) else write).commit()
          true
      }
      if written && chainWeightPass.isDefined then
        stopChainWeightReconcile()
        startChainWeightReconcile()
      written

    /** `-Dfukuii.seed-chain-weights` (see [[ChainWeightSeed]]), before regular sync starts: under the chain insert
      * lock, TRIED for at most a moment so this thread never parks behind a block commit or a pass's final step (a seed
      * skipped here is tried again at the next start), and atomic against everything a pass writes. A seed writes only
      * the base's weight (vault N2): an accepted one supersedes the running pass, and the pass started next re-derives
      * the blocks above the base off this thread, then checks from genesis. Refused outright on a chain that was PoS
      * from genesis ([[HeadChainWeight.posFromGenesis]]: terminal TD at or below the genesis difficulty).
      */
    private def applyChainWeightSeeds(): Unit =
      Option(System.getProperty(ChainWeightSeed.Property)).filter(_.trim.nonEmpty).foreach { spec =>
        val posFromGenesis =
          HeadChainWeight.posFromGenesis(configBuilder.blockchainConfig.terminalTotalDifficulty, blockchainReader)
        ChainInsertLock.tryExclusive(SyncController.SeedLockWait) {
          chainWeightEpoch.supersede(
            ChainWeightSeed(spec, blockchainReader, blockchainWriter, appStateStorage, posFromGenesis)
          )
        } match
          case None =>
            log.warn(
              s"seed-chain-weights: not applied: the chain insert lock stayed busy for ${SyncController.SeedLockWait}; " +
                "tried again at the next regular-sync start"
            )
          case Some(outcomes) =>
            outcomes.foreach {
              case ChainWeightSeed.Outcome.Applied(number, hash, td) =>
                log.warn(
                  s"seed-chain-weights: block $number (${com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(hash)}) " +
                    s"anchored at TD=$td; the chain-weight pass re-derives the blocks above it, then checks every " +
                    "weight from genesis once the headers are in"
                )
              case ChainWeightSeed.Outcome.Refused(entry, reason) =>
                log.warn(s"seed-chain-weights: refused '$entry': $reason")
            }
            if outcomes.exists(_.isInstanceOf[ChainWeightSeed.Outcome.Applied]) then stopChainWeightReconcile()
      }

    // Spec 018 C9 d5 (V-B6): the history maintenance this controller owns, and the downloader whose acknowledgement the
    // prune waits for: the standalone resumer, with the end of its death-watch. SNAP's own downloader is not routed to:
    // the maintenance starts when it is done.
    private val historyAck = new DownloaderAck
    private var historyRunner: Option[HistoryPruneRunner] = None

    /** Asks the resumer to answer after the messages it has now. */
    private def askResumerForAnswer(resumer: TypedActorRef[ChainDownloader.Command])(): scala.concurrent.Future[Unit] =
      import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
      given ec: scala.concurrent.ExecutionContext = ctx.executionContext
      given org.apache.pekko.util.Timeout = org.apache.pekko.util.Timeout(HistoryPruneRunner.AckTimeout)
      given org.apache.pekko.actor.typed.Scheduler = ctx.system.scheduler
      resumer.ask[ChainDownloader.Progress](ChainDownloader.GetProgress(_)).map(_ => ())

    /** Starts the history prune, its compaction and the transaction-index window, if any is owed (the default, `none`,
      * owes none and starts nothing); replaces a running one.
      */
    private def startHistoryMaintenance(): Unit =
      stopHistoryMaintenance()
      historyStores.filter(_ => HistoryPruneRunner.owed(appStateStorage)).foreach { stores =>
        import com.chipprbots.ethereum.db.storage.history.*
        val lock = new HistoryLock:
          def held[A](what: String)(body: => A): A = blockchainWriter.underTheHeadMoveLock(what)(body)
        val maintenance = new HistoryMaintenance(
          new HistoryPruner(stores, lock),
          new HistoryCompaction(stores.appState, stores.dataSource),
          new TxIndexWindow(stores, () => stores.appState.txIndexWindow, lock),
          stores.appState,
          historySettings
        )
        val runner = new HistoryPruneRunner(maintenance, () => historyAck.acknowledge())(using IORuntime.global)
        log.info("[HISTORY-PRUNE] history maintenance starts (prune, compaction, transaction-index window)")
        runner.start()
        historyRunner = Some(runner)
      }

    private def stopHistoryMaintenance(): Unit =
      val _ = stopHistoryMaintenanceAwaited()

    /** [[stopHistoryMaintenance]], completing once the run has ended (spec 023 S5b-1): its batch under way included. */
    private def stopHistoryMaintenanceAwaited(): scala.concurrent.Future[Unit] =
      val ended = historyRunner.fold(scala.concurrent.Future.unit)(_.stopAwaited())
      historyRunner = None
      ended

    /** Spawn a standalone `ChainDownloader` to resume background chain backfill from persisted cursors. Returns
      * `Some(runningRegularSyncWithStandaloneBackfill)` when a resumer is spawned; `None` when SNAP has not completed,
      * no `BackfillTarget` was persisted, or all cursors have already reached the target (caller then enters plain
      * `runningRegularSync`). Issues #1162 (background backfill) + #1169 (resume across restarts).
      */
    private def maybeStartBackfillResume(regularSync: TypedActorRef[RegularSync.Command]): Option[Behavior[Command]] =
      if appStateStorage.needsBackfillResume() then
        val target = appStateStorage.getBackfillTarget()
        val headerCursor = appStateStorage.getBackfillBestHeader()
        val bodyCursor = appStateStorage.getBackfillBestBody()
        val receiptCursor = appStateStorage.getBackfillBestReceipt()
        log.info(
          "Resuming background chain backfill: target={}, header={}, body={}, receipt={}",
          target,
          headerCursor,
          bodyCursor,
          receiptCursor
        )
        val snapSyncConfig = loadSnapSyncConfig()
        syncGeneration += 1
        import com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader
        // ChainDownloader is Pekko Typed (Group S6). Spawn it via ctx.spawn and convert the resulting Typed ref back to
        // Classic so the existing `! ChainDownloader.X` sends below keep compiling.
        val resumer = ctx
          .spawn(
            Behaviors
              .supervise(
                resumerBehavior.fold(
                  ChainDownloader(
                    blockchainReader = blockchainReader,
                    blockchainWriter = blockchainWriter,
                    appStateStorage = appStateStorage,
                    networkPeerManager = networkPeerManager,
                    peerEventBus = peerEventBus,
                    syncConfig = syncConfig,
                    replyTo = chainDownloaderAdapter,
                    maxConcurrentRequests = snapSyncConfig.chainBackfillConcurrentRequests,
                    requestTimeout = snapSyncConfig.chainDownloadTimeout,
                    headerChainCheck = snapHeaderChainCheck,
                    sharedBlacklist = Some(blacklist),
                    headerWindow = snapSyncConfig.chainDownloadHeaderWindow
                  )
                )(_(chainDownloaderAdapter))
              )
              // PR #1378: ChainDownloader must run until backfill completes — backoff, no cap.
              .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)),
            s"backfill-resumer-$syncGeneration",
            DispatcherSelector.fromConfig("sync-dispatcher")
          )
        ctx.watchWith(resumer, ResumerTerminated(resumer))
        historyResumer = Some(resumer)
        resumer ! ChainDownloader.Start(target)
        historyAck.attach(askResumerForAnswer(resumer))
        Some(runningRegularSyncWithStandaloneBackfill(regularSync, resumer))
      else None

    /** Receive while regular sync runs alongside a standalone backfill resumer (#1169). Mirrors
      * `runningRegularSyncWithBackfill` but for the post-restart case where we own the backfill actor directly instead
      * of routing through a lingering `SNAPSyncController`.
      */
    def runningRegularSyncWithStandaloneBackfill(
        regularSync: TypedActorRef[RegularSync.Command],
        resumer: TypedActorRef[ChainDownloader.Command]
    ): Behavior[Command] =
      Behaviors.receive { (_, cmd) =>
        val msg = unwrap(cmd)
        msg match
          case com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader.Done =>
            log.info("Standalone chain backfill resume complete.")
            ctx.unwatch(resumer)
            ctx.stop(resumer)
            historyAck.ended()
            runningRegularSync(regularSync)

          case progress: com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader.Progress =>
            log.debug(
              "Standalone backfill progress: headers={} bodies={} receipts={} target={}",
              progress.headersDownloaded,
              progress.bodiesDownloaded,
              progress.receiptsDownloaded,
              progress.targetBlock
            )
            Behaviors.same

          case ResumerTerminated(actor) if actor == resumer =>
            log.warn("Standalone backfill resumer died; chain backfill aborted (cursors persist for next restart).")
            historyAck.ended()
            runningRegularSync(regularSync)

          case m if isRestartTrigger(m) =>
            log.info("Restart triggered while standalone backfill was running; poison-pilling backfill resumer first.")
            ctx.unwatch(resumer)
            ctx.stop(resumer)
            historyAck.ended()
            ctx.self ! cmd // Re-deliver the original Command so the new state handles it.
            runningRegularSync(regularSync)

          case m =>
            handleRegularSyncMsg(regularSync, m)
      }

    /** The trie a recovery scans, at a start or for a bulk bytecode recovery: the CURRENT BEST block's state root,
      * falling back to the SNAP pivot's.
      *
      * The best root is the state regular sync executes on, and it covers contracts created after the pivot. The pivot
      * root is gone within minutes: with the default `basic` pruning (history 64) it is pruned about 64 blocks on, and
      * a pivot sits behind the head, so catch-up passes that almost at once. Measured on Mordor (spec 022, 2026-10-31):
      * a node stopped about 3 minutes after its hand-off had imported 87 blocks past the pivot, and the next start's
      * scan found the pivot root absent 6 ms in. The root need not be the pivot's for storage either: the storage phase
      * takes its (account, storage root) pairs from this same scan, asks peers at this same root, and checks each chunk
      * against its pair's root (and rolls to a recent root when peers no longer serve this one).
      *
      * A scan already under way keeps its root while that root can be read, so a restart mid-scan resumes (the tag in
      * `getRecoveryProgressFor` matches) instead of starting hours of walking again. The best block can move under a
      * scan: regular sync is stopped through the scan and the downloads, but the Engine API is not, and with a
      * consensus client feeding the next payload `forkchoiceUpdated` moves it. That path does not prune, and nothing
      * else does until regular sync's first saved block, so the walk is unharmed. Its block number is the best block's,
      * since the progress does not hold one: only what a download writes is tagged with it, and those nodes belong to
      * the best state anyway.
      *
      * `None` when there is no root: `startRecovery` then has nothing to scan.
      */
    private def recoveryScanRoot(): Option[(ByteString, BigInt)] =
      // On the unified layout the state to scan is the anchor's: its rows are the only ones there are (spec 018 T219).
      val positions = blockchainWriter.positionRepairs
      def readable(root: ByteString, number: BigInt): Boolean =
        RecoveryScanStores.readable(stateStorage, positions, root, number)
      val best = RecoveryScanStores
        .anchorOf(positions)
        .map(held => (held.stateRoot, held.number))
        .orElse(blockchainReader.getBestBlockHeader.map(h => (h.stateRoot.value, h.number.value)))
      val pivot = for
        root <- appStateStorage.getSnapSyncStateRoot()
        number <- appStateStorage.getSnapSyncPivotBlock()
      yield (root, number)
      val underWay = for
        progress <- appStateStorage.getRecoveryProgress()
        (bestRoot, number) <- best
        if progress.scanRoot != bestRoot && readable(progress.scanRoot, number)
      yield (progress.scanRoot, number)
      underWay match
        case Some(ok) =>
          log.info("Recovery resumes its scan on the state root it started with, at best block {}.", ok._2)
          Some(ok)
        case None =>
          best.filter { case (r, n) => readable(r, n) } match
            case Some(ok) =>
              log.info("Recovery scans the best block's state root (block {}).", ok._2)
              Some(ok)
            case None =>
              log.error(
                "The best block's state root is not readable; recovery falls back to the SNAP pivot's root, which may be pruned."
              )
              pivot

    // Never on the guard: every caller refuses there first, and the storage recovery actor refuses a start on the
    // unified layout itself, loudly (B-376; filling holes by position is the deferred rewrite). The bytecode actor no
    // longer refuses (B-396: it writes only the shared code store), but no route starts it there yet: the bulk request,
    // BlockImporter's gate (`holdsStateInPlace`) and the start's audit arm are still the guard's, until B-396's
    // follow-up wires the route.
    def startRecovery(
        needBytecode: Boolean,
        needStorage: Boolean,
        scanRoot: Option[(ByteString, BigInt)]
    ): Behavior[Command] =
      syncGeneration += 1
      txGossipGate.stateSyncStarted()

      // `pivotBlock` from here on is the scanned root's block: the best block's, unless that root could not be read.
      scanRoot match
        case Some((stateRoot, pivotBlock)) =>
          log.info(
            s"[SNAP-RECOVERY] Phase starting — bytecodeNeeded=$needBytecode storageNeeded=$needStorage " +
              s"generation=$syncGeneration — polling for snap-capable peers every 5s"
          )

          val snapSyncConfig = loadSnapSyncConfig()

          // D-T060-2 (spec 016 T060c): the recovery actors reach the stores through one `StateIngest`, built here
          // as SNAPSyncController builds its own: the same constructor stores, `pathNodeStorageOpt` derived as it
          // derives it (`None` on the Hash scheme: ETC off the unified layout), `validatorFactory` as its `apply` default. Building it
          // only stores the references; on the Path scheme it also wraps the flat-slot data source in a new
          // `PathNodeStorage`, which holds no state of its own and which the recovery actors do not read.
          val pathNodeStorageOpt: Option[PathNodeStorage] =
            if snapSyncConfig.storageScheme == StorageScheme.Path then
              Some(new PathNodeStorage(flatSlotStorage.dataSource))
            else None
          val validatorFactory: MptStorage => StateValidator = new StateValidator(_)
          val snapProgressStorage = new SnapSyncProgressStorage(appStateStorage.dataSource)
          val storageDoneStorage: SnapStorageDoneStorage = new SnapStorageDoneStorage(flatSlotStorage.dataSource)
          // The healing store (spec 016 C-H1): recovery never spawns the healing coordinator, so its capability hands
          // out none (the core's is HealingOrchestrator's lazy val, never built here).
          val bfsQueueStorageOpt: Option[BfsQueueStorage] = None
          val stateIngest: StateIngest = StateIngest(
            appStateStorage,
            stateStorage,
            flatSlotStorage,
            pathNodeStorageOpt,
            evmCodeStorage,
            blockchainReader,
            blockchainWriter,
            validatorFactory,
            StateIngest.Durability.Default,
            snapProgressStorage,
            storageDoneStorage,
            bfsQueueStorageOpt,
            offActorWrites
          )

          // ONE parallel, resumable single-pass scan finds both gap sets; downloads start once it reports (in
          // `runningCombinedScan`). The legacy per-phase scans (`parallel-recovery-scan = false`) stopped at the first
          // absent node and settled the flags on that partial walk; they were retired (B-217).
          log.info("Recovery: combined parallel scan — one pass finds bytecode + storage gaps.")
          // Phase gauges are need-aware: a phase already done in a prior run shows Complete (not idle) while the
          // combined scan re-verifies it in the same pass.
          RecoveryMetrics.setBytecodePhase(
            if needBytecode then RecoveryMetrics.PhaseScanning else RecoveryMetrics.PhaseComplete
          )
          RecoveryMetrics.setStoragePhase(
            if needStorage then RecoveryMetrics.PhaseScanning else RecoveryMetrics.PhaseComplete
          )
          // spec 023 S5b-1: the scan runs off its actor's thread and cannot be stopped part-way (stopping the actor does
          // not stop it): a pause waits for its `CombinedScanComplete`
          offActorWork += 1
          unpausable.started(com.chipprbots.ethereum.utils.UnpausableWork.RecoveryScan)
          ctx.spawn(
            Behaviors
              .supervise(
                CombinedRecoveryScanActor(
                  stateRoot,
                  stateStorage,
                  evmCodeStorage,
                  appStateStorage,
                  combinedScanAdapter,
                  pivotBlock,
                  snapSyncConfig,
                  blockchainWriter.positionRepairs
                )
              )
              // PR #1378: CombinedRecoveryScanActor owns a full recovery pass that must complete — no cap.
              .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2)),
            s"combined-recovery-scan-$syncGeneration",
            DispatcherSelector.fromConfig("sync-dispatcher")
          )
          runningCombinedScan(needBytecode, needStorage, stateRoot, pivotBlock, snapSyncConfig, stateIngest)

        case None =>
          recoveryCouldNotRun(
            needBytecode,
            needStorage,
            "there is no state root to scan: no readable best block, no pivot"
          )

    /** spec 022 T050a (the user's decision, 2026-10-31): a scan that could not run settles nothing. Neither flag is
      * written, and the scan's progress stays, so the next start tries again. It resumes only while that root can still
      * be read: regular sync starts here, and under `basic` pruning about 64 blocks later the next start scans afresh
      * on the best root. Archive and in-memory pruning keep the root, so there a failure that keeps failing is paid at
      * every start up to the node that fails. No hard stop: regular sync fetches what it reaches on demand. A pass that
      * did run is another matter: see `runningCombinedScan`.
      */
    private def recoveryCouldNotRun(needBytecode: Boolean, needStorage: Boolean, why: String): Behavior[Command] =
      log.error(
        s"[SNAP-RECOVERY] The recovery scan could not run: $why. Still owed: bytecode=$needBytecode storage=$needStorage. " +
          "Neither recovery flag is written and the scan's progress is kept, so the next start tries again. Regular sync " +
          "starts now and fetches what it reaches on demand."
      )
      recoveryScanCouldNotRun = true
      RecoveryMetrics.setBytecodePhase(
        if needBytecode then RecoveryMetrics.PhaseIdle else RecoveryMetrics.PhaseComplete
      )
      RecoveryMetrics.setStoragePhase(if needStorage then RecoveryMetrics.PhaseIdle else RecoveryMetrics.PhaseComplete)
      startRegularSync()._2

    /** Wait for the combined scan to report both gap sets, then spawn download-only recovery actors for whichever
      * phases still have gaps. Phases the scan found already complete are marked done immediately.
      *
      * A pass that ran settles the flags, holes or not (spec 022 T050a; the user's decision, 2026-10-31): the scan runs
      * once, and rescanning a datadir with holes at every start would block regular sync for hours each time. So a flag
      * means a pass ran, not that everything is there where the pass met a hole, and the WARN says so.
      */
    def runningCombinedScan(
        needBytecode: Boolean,
        needStorage: Boolean,
        stateRoot: ByteString,
        pivotBlock: BigInt,
        snapSyncConfig: com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig,
        stateIngest: StateIngest
    ): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      val msg = unwrap(cmd)
      msg match
        case CombinedRecoveryScanActor.CombinedScanComplete(_, _, _, true) =>
          recoveryCouldNotRun(
            needBytecode,
            needStorage,
            s"state root ${stateRoot.take(8).toArray.map("%02x".format(_)).mkString} at block $pivotBlock is absent, or " +
              "reading the trie failed (logged above)"
          )

        case CombinedRecoveryScanActor.CombinedScanComplete(byteGaps, storGaps, holes, _) =>
          val effByte = if needBytecode then byteGaps else Nil
          val effStor = if needStorage then storGaps else Nil
          log.info(s"Combined recovery scan reported ${effByte.size} bytecode gaps, ${effStor.size} storage gaps.")
          if holes > 0 then
            log.warn(
              "[SNAP-RECOVERY] The recovery scan's pass could not read {} subtree(s) this session: the store holds no node " +
                "at the top of each, so nothing under them was looked at. The recovery flags will mean that a pass ran, not " +
                "that code and storage are complete. The pass is not repeated: block import fetches what it reaches on demand.",
              holes
            )
          // Phases the combined scan found complete (no gaps) are done right now.
          if needBytecode && effByte.isEmpty then appStateStorage.bytecodeRecoveryDone().commit()
          if needStorage && effStor.isEmpty then appStateStorage.storageRecoveryDone().commit()

          val bytecodeActor =
            if needBytecode && effByte.nonEmpty then
              Some(
                ctx
                  .spawn(
                    Behaviors
                      .supervise(
                        BytecodeRecoveryActor.applyPreloaded(
                          stateIngest,
                          networkPeerManager,
                          bytecodeRecoveryAdapter,
                          snapSyncConfig,
                          effByte
                        )
                      )
                      .onFailure[Throwable](
                        // PR #1378: state-recovery phase owner — a `.withMaxRestarts` cap would
                        // stall recovery permanently (silently stops the actor forever). No cap.
                        SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2)
                      ),
                    s"bytecode-recovery-dl-$syncGeneration",
                    DispatcherSelector.fromConfig("sync-dispatcher")
                  )
              )
            else None
          val storageActor =
            if needStorage && effStor.nonEmpty then
              Some(
                ctx
                  .spawn(
                    Behaviors
                      .supervise(
                        StorageRecoveryActor.applyPreloaded(
                          stateRoot,
                          stateIngest,
                          networkPeerManager,
                          storageRecoveryAdapter,
                          pivotBlock,
                          snapSyncConfig,
                          effStor,
                          blockchainWriter.positionRepairs
                        )
                      )
                      .onFailure[Throwable](
                        // PR #1378: state-recovery phase owner — a `.withMaxRestarts` cap would
                        // stall recovery permanently (silently stops the actor forever). No cap.
                        SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2)
                      ),
                    s"storage-recovery-dl-$syncGeneration",
                    DispatcherSelector.fromConfig("sync-dispatcher")
                  )
              )
            else None
          // A phase with no download actor is finished (no gaps / already done) — show Complete, not idle. Phases that
          // will download have their phase set to Downloading by the recovery actor.
          if bytecodeActor.isEmpty then RecoveryMetrics.setBytecodePhase(RecoveryMetrics.PhaseComplete)
          if storageActor.isEmpty then RecoveryMetrics.setStoragePhase(RecoveryMetrics.PhaseComplete)
          beginRecoveryDownloads(
            bytecodeActor,
            storageActor,
            bytecodeComplete = bytecodeActor.isEmpty,
            storageComplete = storageActor.isEmpty
          )

        case bh: ForkChoiceManager.BeaconHead =>
          handleBeaconHead(bh, snapSyncOpt = None)
          Behaviors.same

        case msg: SyncProtocol.GetStatus =>
          replySyncing(msg.replyTo) // B-435: a scan can be long; the ask is answered
          Behaviors.same

        case other =>
          log.debug("Ignoring message during combined recovery scan: {}", other.getClass.getSimpleName)
          Behaviors.same
    }

    // Timer key for the recovery peer poller (replaces the Classic `Cancellable` peerPoller field).
    private val RecoveryPollerKey = "recovery-peer-poller"

    /** Wire up download-only recovery: register for SNAP routing, start the peer poller, and enter `runningRecovery`.
      * If there is nothing to download (no gaps), clear the resumable checkpoint and go straight to regular sync.
      */
    private def beginRecoveryDownloads(
        bytecodeActor: Option[TypedActorRef[BytecodeRecoveryActor.Command]],
        storageActor: Option[TypedActorRef[StorageRecoveryActor.Command]],
        bytecodeComplete: Boolean,
        storageComplete: Boolean
    ): Behavior[Command] =
      if bytecodeActor.isEmpty && storageActor.isEmpty then
        log.info("Recovery: no gaps to download. Transitioning to regular sync.")
        appStateStorage.clearRecoveryProgress().commit()
        startRegularSync()._2
      else
        bytecodeActor.foreach(a => ctx.watchWith(a, BytecodeRecoveryTerminated(a)))
        storageActor.foreach(a => ctx.watchWith(a, StorageRecoveryTerminated(a)))
        // §8k-G4c/G4e-final: register recoverySnapAdapter as the SNAP routing target during recovery.
        // No SNAPSyncController exists during recovery — SyncController relays ByteCodesResponse →
        // BytecodeRecoveryActor and StorageRangesResponse → StorageRecoveryActor (see runningRecovery handlers).
        networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.RegisterSnapSyncControllerCmd(
          recoverySnapAdapter
        )
        timers.startTimerWithFixedDelay(RecoveryPollerKey, PollRecoveryPeers, 2.seconds, 5.seconds)
        runningRecovery(bytecodeActor, storageActor, bytecodeComplete, storageComplete)

    /** Centralised recovery teardown: stop the peer poller, deregister SNAP routing, clear the resumable checkpoint,
      * and start regular sync. Called from every "all recovery complete" path.
      */
    private def completeRecovery(): Behavior[Command] =
      timers.cancel(RecoveryPollerKey)
      networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.RegisterSnapSyncControllerCmd(
        ctx.system.deadLetters[SNAPSyncController.Command]
      )
      appStateStorage.clearRecoveryProgress().commit()
      if recoveryScanCouldNotRun then
        log.warn(
          "Recovery is over for this run, with a scan that could not run (logged above). Transitioning to regular sync."
        )
      else log.info("All recovery complete. Transitioning to regular sync.")
      startRegularSync()._2

    /** The storage recovery actor refused to run (the unified layout, B-376). Its phase is over for this run and
      * settles nothing: the actor wrote no flag, as [[recoveryCouldNotRun]] has it for the combined scan.
      */
    private def storageRecoveryNotRun(): Unit =
      log.error(
        "[SNAP-RECOVERY] Storage recovery did not run (logged above). Its flag is not written, so the next start scans " +
          "again. Regular sync fetches what it reaches on demand."
      )
      recoveryScanCouldNotRun = true

    def runningRecovery(
        bytecodeActor: Option[TypedActorRef[BytecodeRecoveryActor.Command]],
        storageActor: Option[TypedActorRef[StorageRecoveryActor.Command]],
        bytecodeComplete: Boolean,
        storageComplete: Boolean
    ): Behavior[Command] = Behaviors.receive { (_, cmd) =>
      val msg = unwrap(cmd)
      msg match
        case BytecodeRecoveryActor.RecoveryComplete =>
          log.info(s"[SNAP-RECOVERY] bytecode recovery complete (storage done: $storageComplete)")
          if storageComplete then completeRecovery()
          else runningRecovery(bytecodeActor = None, storageActor, bytecodeComplete = true, storageComplete)

        case StorageRecoveryActor.RecoveryComplete =>
          log.info(s"[SNAP-RECOVERY] storage recovery complete (bytecode done: $bytecodeComplete)")
          if bytecodeComplete then completeRecovery()
          else runningRecovery(bytecodeActor, storageActor = None, bytecodeComplete, storageComplete = true)

        // Over for this run, like a phase that completed, and said for what it is.
        case StorageRecoveryActor.RecoveryNotRun =>
          storageRecoveryNotRun()
          if bytecodeComplete then completeRecovery()
          else runningRecovery(bytecodeActor, storageActor = None, bytecodeComplete, storageComplete = true)

        case PollRecoveryPeers =>
          networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd(
            handshakedPeersAdapter
          )
          Behaviors.same

        case com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers(peers) =>
          val snapPeers =
            peers.filter { case (_, peerInfo) => SNAPSyncController.servesSnapState(peerInfo) }
          if snapPeers.nonEmpty then
            snapPeers.foreach { case (peer, _) =>
              bytecodeActor.foreach(_ ! BytecodeRecoveryActor.ByteCodePeerAvailable(peer))
              storageActor.foreach(_ ! StorageRecoveryActor.StoragePeerAvailable(peer))
            }
          // If storage recovery is waiting for a recent root and no header fetch is in flight, start one
          // now using the freshest peer height in this snapshot.
          if recentRootRequester.isDefined && recentRootBootstrap.isEmpty then maybeStartRecentRootBootstrap(peers)
          Behaviors.same

        // §8k-G4c: SNAP protocol responses arrive here because beginRecoveryDownloads registers
        // recoverySnapAdapter.toClassic with NPMA (no SNAPSyncController exists during recovery).
        // SyncController acts as the routing relay: forward ByteCodesResponse to BytecodeRecoveryActor
        // → ByteCodeCoordinator, and StorageRangesResponse to StorageRecoveryActor → StorageRangeCoordinator.
        // AccountRangeResponse and TrieNodesResponse are not used in the recovery path — drop them.
        case snap.SNAPSyncController.ByteCodesResponse(msg) =>
          bytecodeActor.foreach(_ ! BytecodeRecoveryActor.ForwardByteCodesResponse(msg))
          Behaviors.same

        case snap.SNAPSyncController.StorageRangesResponse(msg) =>
          storageActor.foreach(_ ! StorageRecoveryActor.ForwardStorageRangesResponse(msg))
          Behaviors.same

        case _: snap.SNAPSyncController.AccountRangeResponse =>
          log.debug("Dropping AccountRangeResponse in recovery mode (not used by recovery coordinators)")
          Behaviors.same

        case _: snap.SNAPSyncController.TrieNodesResponse =>
          log.debug("Dropping TrieNodesResponse in recovery mode (not used by recovery coordinators)")
          Behaviors.same

        // Storage recovery: the saved pivot root has aged out of every peer's serve window. Fetch a recent
        // canonical root so the download can roll onto something peers can still serve, instead of wedging.
        case StorageRecoveryActor.RequestRecentRoot(replyTo) =>
          if recentRootRequester.isEmpty && recentRootBootstrap.isEmpty then
            recentRootRequester = Some(replyTo)
            log.info("Recovery requested a recent root to roll off the aged pivot. Polling peers for the network head.")
            networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd(
              handshakedPeersAdapter
            )
          else log.debug("Recovery recent-root request already in flight; ignoring duplicate.")
          Behaviors.same

        case PivotHeaderBootstrap.Completed(block, header) if recentRootRequester.isDefined =>
          val rootHex = header.stateRoot.value.take(4).toArray.map("%02x".format(_)).mkString
          log.info(s"Recovery recent-root: fetched header for block $block (root $rootHex). Replying.")
          stopRecentRootBootstrap()
          recentRootRequester.foreach(_ ! StorageRecoveryActor.RecentRoot(block, Some(header.stateRoot.value)))
          recentRootRequester = None
          Behaviors.same

        case PivotHeaderBootstrap.Failed(reason, offBranch) if recentRootRequester.isDefined =>
          log.warn(s"Recovery recent-root bootstrap failed ($reason). Declining the roll; abandon path will run.")
          bootstrapOffBranch.hold(offBranch, System.currentTimeMillis())
          stopRecentRootBootstrap()
          recentRootRequester.foreach(_ ! StorageRecoveryActor.RecentRoot(0, None))
          recentRootRequester = None
          Behaviors.same

        case RecentRootTimeout(gen) if gen == recentRootGeneration && recentRootRequester.isDefined =>
          log.warn("Recovery recent-root bootstrap timed out. Declining the roll; abandon path will run.")
          stopRecentRootBootstrap()
          recentRootRequester.foreach(_ ! StorageRecoveryActor.RecentRoot(0, None))
          recentRootRequester = None
          Behaviors.same

        case BytecodeRecoveryTerminated(actor) if bytecodeActor.contains(actor) =>
          log.error("BytecodeRecoveryActor terminated unexpectedly. Treating as complete to unblock sync.")
          if storageComplete then completeRecovery()
          else runningRecovery(bytecodeActor = None, storageActor, bytecodeComplete = true, storageComplete)

        case StorageRecoveryTerminated(actor) if storageActor.contains(actor) =>
          log.error("StorageRecoveryActor terminated unexpectedly. Treating as complete to unblock sync.")
          if bytecodeComplete then completeRecovery()
          else runningRecovery(bytecodeActor, storageActor = None, bytecodeComplete, storageComplete = true)

        case _: SyncProtocol.MissingCodeNeedsBulkRecovery =>
          log.info("Bulk bytecode recovery already in progress; ignoring a repeated request.")
          Behaviors.same
        case msg if isInternalMarker(msg) =>
          // Late self/death-watch marker for a child stopped before this transition — drop silently.
          Behaviors.same
        case msg: SyncProtocol.GetStatus =>
          replySyncing(msg.replyTo) // B-435: recovery can be long; the ask is answered
          Behaviors.same
        case other =>
          // All SNAP response types (ByteCodesResponse, StorageRangesResponse, AccountRangeResponse,
          // TrieNodesResponse) are handled by explicit arms above. This arm fires only for truly
          // unexpected message types.
          log.warn("Unexpected message in runningRecovery: {}", other.getClass.getSimpleName)
          Behaviors.same
    }

    /** Start a one-shot header bootstrap for a recent block (margin back from the network head) and arm a timeout. On
      * `Completed` we reply [[StorageRecoveryActor.RecentRoot]] to the waiting recovery actor; if no peer height is
      * known yet, decline immediately so the actor's abandon path still runs.
      */
    private def maybeStartRecentRootBootstrap(
        peers: Map[
          com.chipprbots.ethereum.network.Peer,
          com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
        ]
    ): Unit =
      SyncController.recentRootTarget(snapTargetHeights(peers), RecentRootMarginBlocks) match
        case Some(recentBlock) =>
          recentRootGeneration += 1
          val gen = recentRootGeneration
          val peersClient = ctx.spawn(
            Behaviors
              .supervise(
                PeersClient.behavior(networkPeerManager, peerEventBus, blacklist, syncConfig, peerScoringManager)
              )
              .onFailure[Throwable](
                // PR #1378: PeersClient is a sync backbone actor — no `.withMaxRestarts` cap.
                SupervisorStrategy.restartWithBackoff(500.millis, 10.seconds, 0.2)
              ),
            s"recovery-recent-root-peers-$gen"
          )
          val bootstrap = ctx
            .spawn(
              Behaviors
                .supervise(
                  PivotHeaderBootstrap(
                    peersClient,
                    blockchainWriter,
                    recentBlock,
                    replyTo = pivotBootstrapAdapter,
                    syncConfig,
                    preferSnapPeers = true,
                    // B-307: this header is stored with its entry in the index by number, as the pivot's is
                    branch = snap.PivotAnchor.requiredBranch(appStateStorage)
                  )
                )
                // PivotHeaderBootstrap must keep retrying until the pivot header arrives — no cap.
                .onFailure[Throwable](SupervisorStrategy.restartWithBackoff(2.seconds, 60.seconds, 0.1)),
              s"recovery-recent-root-bootstrap-$gen"
            )
          recentRootBootstrap = Some((peersClient, bootstrap))
          log.info(s"Recovery recent-root: fetching header for recent block $recentBlock.")
          timers.startSingleTimer(RecentRootTimeout(gen), 20.seconds)
        case None =>
          log.info("Recovery recent-root: no usable peer height yet; declining the roll.")
          recentRootRequester.foreach(_ ! StorageRecoveryActor.RecentRoot(0, None))
          recentRootRequester = None

    /** Stops the peers client of the regular sync, with the regular sync it served (B-015); no-op when there is none.
      */
    private def stopRegularSyncPeersClient(): Unit =
      regularSyncPeersClient.foreach(ctx.stop)
      regularSyncPeersClient = None

    private def stopRecentRootBootstrap(): Unit =
      recentRootBootstrap.foreach { case (peersClient, bootstrap) =>
        ctx.stop(bootstrap)
        ctx.stop(peersClient)
      }
      recentRootBootstrap = None

    /** The best block of a chain that was PoS from genesis (#1654, [[HeadChainWeight.posFromGenesisWeight]]). Its
      * weight is the genesis weight, exactly: write it if anything else is stored, and never estimate. Without this,
      * the cascade below ran here: on Platåberget (genesis TD 0) its plausibility gate is `> 0`, so it wrote a peer's
      * TD; and Tier 3 never finds an anchor above the floor, so it retried every 30 minutes until the chain-weight pass
      * set the marker.
      */
    private def calibrateToGenesisWeight(
        head: BlockHeader,
        exact: ChainWeight,
        peerTD: BigInt,
        peerMaxBlock: BigInt
    ): Unit =
      val stored = blockchainReader.getChainWeightByHash(head.hash)
      if stored.contains(exact) then
        calibrationSucceeded = true
        lastCalibrationSource = "GENESIS_WEIGHT"
        log.info(
          "TD_CALIBRATION_SKIPPED: block={} storedTD={} reason=GENESIS_WEIGHT (the chain was PoS from genesis: every " +
            "block weighs the genesis weight); peer data td={} block={} not used",
          head.number,
          exact.totalDifficulty,
          peerTD,
          peerMaxBlock
        )
      else if writeCalibratedWeight(head, exact) then
        calibrationSucceeded = true
        lastCalibrationSource = "GENESIS_WEIGHT"
        val before = stored.map(_.totalDifficulty.value.toString).getOrElse("none")
        log.warn(
          "CHAIN_WEIGHT_REPAIRED: block={} before={} after={} source=GENESIS_WEIGHT (the chain was PoS from genesis: " +
            "every block weighs the genesis weight; peer data td={} block={} not used)",
          head.number,
          before,
          exact.totalDifficulty,
          peerTD,
          peerMaxBlock
        )
        log.info(
          s"TD_CALIBRATION_SUMMARY: block=${head.number} before=$before after=${exact.totalDifficulty} " +
            s"source=GENESIS_WEIGHT attempt=$tdCalibrationAttempt"
        )

    /** The calibration cascade, for a best block with no exact stored weight (#1654: `HeadChainWeight.Status.NoExact`):
      * a pivot whose parent headers are not backfilled, or a chain built on a proxy base. Tiers 1 and 2 write an
      * ESTIMATE and log it as one.
      *   - Tier 1 (peerTD > 0, peerMaxBlock > 0): linear interpolation `peerTD * ourBest / peerMaxBlock`. The pair
      *     comes from a NewBlock or from an ETH68 STATUS plus the peer's probed height; either way the result is a
      *     guess. A post-merge best block (difficulty 0, terminal TD configured) takes the peer's TD unscaled (#1654
      *     H6(1), [[HeadChainWeight.peerEstimate]]).
      *   - Tier 2 (peerTD > 0, peerMaxBlock = 0): the peer's TD as is (ETH68 STATUS only).
      *   - Tier 3 (peerTD = 0): pure ETH69 sentinel — accumulate from a plausible local anchor
      *     ([[calibrateTDFromLocalChain]]).
      */
    private def calibrateChainWeightEstimate(peerTD: BigInt, peerMaxBlock: BigInt): Unit =
      if peerTD > BigInt(0) then
        // Tier 1 or 2: ETH68 peer TD available
        blockchainReader.getBestBlock.foreach { bestBlock =>
          val genesisWeight: BigInt = blockchainReader
            .getChainWeightByHash(blockchainReader.genesisHeader.hash)
            .map(_.totalDifficulty.value)
            .getOrElse(blockchainReader.genesisHeader.difficulty.value)
          val calibratedTD = HeadChainWeight.peerEstimate(
            bestBlock.header,
            peerTD,
            peerMaxBlock,
            configBuilder.blockchainConfig.terminalTotalDifficulty
          )
          val storedTD: BigInt = blockchainReader
            .getChainWeightByHash(bestBlock.header.hash)
            .map(_.totalDifficulty.value)
            .getOrElse(BigInt(0))
          if calibratedTD > genesisWeight * BigInt(1000) &&
            writeCalibratedWeight(
              bestBlock.header,
              com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(calibratedTD)
            )
          then
            networkBestTD = peerTD
            calibrationSucceeded = true
            lastCalibrationSource =
              if peerMaxBlock > BigInt(0) then "PEER_INTERPOLATED_ESTIMATE" else "PEER_STATUS_ESTIMATE"
            log.warn(
              "CHAIN_WEIGHT_CALIBRATED_ON_RESUME: bestBlock={} storedTD={} calibratedTD={} source={} (an ESTIMATE: " +
                "no exact weight is stored for this block or its parent)",
              bestBlock.header.number,
              storedTD,
              calibratedTD,
              lastCalibrationSource
            )
            val ratio = if storedTD > BigInt(0) then (calibratedTD / storedTD).toString else "∞"
            log.info(
              s"TD_CALIBRATION_SUMMARY: block=${bestBlock.header.number} before=$storedTD after=$calibratedTD ratio=$ratio source=$lastCalibrationSource attempt=$tdCalibrationAttempt"
            )
        }
      else
        // Tier 3: pure ETH69 sentinel (0, 0) — no ETH68 peer TD seen at T+30s (or retry).
        // Walk backward via parentHash to find a ChainDownloader anchor with plausible TD,
        // accumulate forward. Retry every 30min until success or ETH68 peers appear.
        tdCalibrationAttempt += 1
        val succeeded = calibrateTDFromLocalChain()
        if succeeded then
          calibrationSucceeded = true
          lastCalibrationSource = "LOCAL_CHAIN"
        else scheduleTDCalibrationRetry()

    /** Walk backward from bestBlock via parentHash until a header with a plausible stored TD is found (ChainDownloader
      * anchor), then accumulate forward to produce the correct cumulative TD for bestBlock. Writes the result to DB if
      * plausible.
      *
      * MUST NOT use getBlockHeaderByNumber: SNAP-synced nodes lack the number→hash canonical index for pre-pivot
      * blocks. Returns None silently for most such blocks, causing silent TD undercount. Uses parentHash traversal
      * exclusively (same approach as ChainWeightRepair).
      *
      * Returns true if calibration wrote a value; false if deferred (caller schedules retry).
      */
    private def calibrateTDFromLocalChain(): Boolean =
      val MaxWalkBlocks = 10000
      // An anchor's stored TD must clear HeadChainWeight.floor: the genesis weight plus MinimumDifficulty (131072) per
      // block, a bound no real Ethash chain is under. It rejects BLOCK_NUMBER_PROXY and genesis-proxy weights at any
      // height. It replaces a fixed 10^13 per block (#1654), which mainnet cleared but Mordor (~9e6 per block, TD
      // ~1.75e14 at block 15M) never could, so this fallback never found an anchor there.
      val anchorGenesisWeight: BigInt = HeadChainWeight.genesisWeight(blockchainReader)

      blockchainReader.getBestBlockHeader match
        case None =>
          log.warn("TIMED_CALIBRATION_LOCAL: no best block header — skipping (attempt={})", tdCalibrationAttempt)
          false

        case Some(bestHeader) =>
          log.info(
            "TIMED_CALIBRATION_LOCAL: tier3 triggered (attempt={}), bestBlock={}, walking up to {} blocks",
            tdCalibrationAttempt,
            bestHeader.number,
            MaxWalkBlocks
          )

          // Phase 1: walk backward via parentHash collecting headers above the anchor.
          // headersAboveAnchor is DESCENDING (bestBlock first); reversed in Phase 2.
          val headersAboveAnchor =
            scala.collection.mutable.ArrayBuffer.empty[com.chipprbots.ethereum.domain.BlockHeader]
          var cur = bestHeader
          var anchorTD = BigInt(0)
          var anchorFound = false
          var abort = false

          while !anchorFound && !abort do
            blockchainReader.getChainWeightByHash(cur.hash) match
              case Some(cw)
                  if HeadChainWeight.isPlausible(cur.number.value, cw.totalDifficulty.value, anchorGenesisWeight) =>
                anchorTD = cw.totalDifficulty.value
                anchorFound = true
                log.debug(
                  "TIMED_CALIBRATION_LOCAL: anchor found at block={} anchorTD={} (walked {} headers)",
                  cur.number,
                  anchorTD,
                  headersAboveAnchor.size
                )
              case _ =>
                if headersAboveAnchor.size >= MaxWalkBlocks then abort = true
                else
                  headersAboveAnchor += cur
                  blockchainReader.getBlockHeaderByHash(cur.parentHash) match
                    case Some(parent) => cur = parent
                    case None =>
                      log.warn(
                        "TIMED_CALIBRATION_LOCAL: parentHash chain broken at block={} hash={} — aborting (attempt={})",
                        cur.number,
                        cur.hash,
                        tdCalibrationAttempt
                      )
                      abort = true

          if abort then
            log.warn(
              "TIMED_CALIBRATION_LOCAL: no plausible anchor within {} blocks of bestBlock={} — deferring (attempt={})",
              MaxWalkBlocks,
              bestHeader.number,
              tdCalibrationAttempt
            )
            false
          else
            // Phase 2: accumulate forward from anchorTD over headers collected above anchor.
            // All headers guaranteed present (collected via parentHash traversal — no silent skips).
            var td = anchorTD
            headersAboveAnchor.reverseIterator.foreach(h => td += h.difficulty.value)

            val genesisWeight: BigInt = blockchainReader
              .getChainWeightByHash(blockchainReader.genesisHeader.hash)
              .map(_.totalDifficulty.value)
              .getOrElse(blockchainReader.genesisHeader.difficulty.value)

            if td > genesisWeight * BigInt(1000) then
              val storedTD: BigInt = blockchainReader
                .getChainWeightByHash(bestHeader.hash)
                .map(_.totalDifficulty.value)
                .getOrElse(BigInt(0))
              // Not written while the chain-weight invariant stands (#1654): then there is nothing to calibrate.
              if writeCalibratedWeight(bestHeader, com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(td))
              then
                log.info(
                  "CHAIN_WEIGHT_CALIBRATED_LOCAL: anchor={} gap={} calibratedTD={} source=LOCAL_CHAIN_ACCUMULATION attempt={}",
                  cur.number,
                  headersAboveAnchor.size,
                  td,
                  tdCalibrationAttempt
                )
                val tdRatio = if storedTD > BigInt(0) then (td / storedTD).toString else "∞"
                log.info(
                  s"TD_CALIBRATION_SUMMARY: block=${bestHeader.number} before=$storedTD after=$td ratio=$tdRatio source=LOCAL_CHAIN attempt=$tdCalibrationAttempt"
                )
              true
            else
              log.warn(
                "TIMED_CALIBRATION_LOCAL: computed td={} below plausibility threshold (genesisWeight={}) — aborting write (attempt={})",
                td,
                genesisWeight,
                tdCalibrationAttempt
              )
              false

    /** Schedule a retry of CalibrateChainWeightNow in 30 minutes. Called when tier-3 calibration defers
      * (ChainDownloader gap > 10K blocks). The retry loop continues until calibration succeeds or ETH68 peers appear.
      */
    private def scheduleTDCalibrationRetry(): Unit =
      ctx.system.scheduler.scheduleOnce(
        java.time.Duration.ofMinutes(30),
        () => networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.CalibrateChainWeightNowCmd,
        ctx.executionContext
      )
      val bestBlockNum = blockchainReader.getBestBlockHeader.map(_.number).getOrElse(BigInt(0))
      log.info(
        "TIMED_CALIBRATION_LOCAL: retry #{} scheduled in 30min (ChainDownloader advancing, current bestBlock={})",
        tdCalibrationAttempt + 1,
        bestBlockNum
      )

  // scalastyle:on number.of.methods

  /** Pick the block to roll the recovery storage download onto: `margin` blocks back from the highest known
    * SNAP-capable peer head (so the target is inside peers' snapshot serve window), clamped to >= 1. Returns None when
    * no peer height is known yet, so the caller declines the roll and lets the abandon path run. Pure for testability.
    */
  /** The heights of the SNAP peers a bootstrap's target is taken from: on this node's fork, and not `held` for another
    * chain than the branch a sync is bound to (B-320), as the SNAP child's pivot choice takes them.
    */
  private[sync] def snapTargetHeights(
      peers: Map[
        com.chipprbots.ethereum.network.Peer,
        com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
      ],
      held: com.chipprbots.ethereum.network.PeerId => Boolean
  ): Iterable[BigInt] =
    peers.collect {
      case (peer, info) if info.remoteStatus.supportsSnap && info.forkAccepted && !held(peer.id) => info.maxBlockNumber
    }

  private[sync] def recentRootTarget(snapPeerHeights: Iterable[BigInt], margin: BigInt): Option[BigInt] =
    snapPeerHeights.filter(_ > 0).maxOption.map(best => (best - margin).max(1))

  /** Startup sync mode resolved by [[selectSyncMode]]. */
  private[sync] enum SyncMode:
    case Snap, Regular

  /** The startup sync mode: SNAP when `do-snap-sync` is set, otherwise regular sync. Peer counts play no part — SNAP
    * handles small pools itself (a 2-peer ETC pool syncs), and when it cannot proceed it goes dormant and retries on a
    * fresh pivot rather than switching mode.
    */
  private[sync] def selectSyncMode(config: SyncConfig): SyncMode =
    if config.doSnapSync then SyncMode.Snap else SyncMode.Regular
