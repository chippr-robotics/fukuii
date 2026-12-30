package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader

object SyncProtocol:

  /** Marker trait for messages that SNAPSyncController sends up to SyncController. Not sealed because the companion
    * message types live in SNAPSyncController.scala (a separate file). SyncController receives them via a
    * `messageAdapter[SyncControllerReply]`, narrowing the `ActorRef[Any]` that SSC previously held.
    */
  trait SyncControllerReply

  /** All direct subtypes are defined in this file — sealed is now valid (W17 fix). Direct subtypes: Start, GetStatus,
    * MinedBlock, RegularSyncStuck, MissingCodeNeedsBulkRecovery, PipelineComponentStopped, RestartPipeline,
    * NewCanonicalHead, FetcherStatusTick, PrintStatusTick, ProgressProtocol (all in this file).
    */
  sealed trait RegularSyncCommand

  /** Internal timer ticks used only by RegularSync (in the `sync.regular` sub-package). These are `sealed` variants so
    * external callers cannot accidentally send them; they are not part of the public SyncProtocol API surface.
    */
  case object FetcherStatusTick extends RegularSyncCommand
  case object PrintStatusTick extends RegularSyncCommand

  /** Progress messages sent from BlockFetcher / BlockImporter back to RegularSync. */
  sealed trait ProgressProtocol extends RegularSyncCommand
  object ProgressProtocol:
    case object StartedFetching extends ProgressProtocol
    case class StartingFrom(blockNumber: BigInt) extends ProgressProtocol

    /** The best block the network is known to have reached is `blockNumber`. `announcedParent`: the parent hash of that
      * block, when it was announced whole (NewBlock) and is that block; None when only its number is known (a hash
      * announce, a BlockRangeUpdate, a header batch). Regular sync's status reads it one block below that block: built
      * on its head, the node is following the head (B-682).
      */
    case class GotNewBlock(
        blockNumber: BigInt,
        announcedParent: Option[com.chipprbots.ethereum.domain.BlockHash] = None
    ) extends ProgressProtocol
    case class ImportedBlock(blockNumber: BigInt, internally: Boolean) extends ProgressProtocol

  sealed trait SyncProtocolMsg
  case object Start extends SyncProtocolMsg with RegularSyncCommand
  final case class GetStatus(replyTo: org.apache.pekko.actor.typed.ActorRef[SyncProtocol.Status])
      extends SyncProtocolMsg
      with RegularSyncCommand
  case class MinedBlock(block: Block) extends SyncProtocolMsg with RegularSyncCommand

  /** Signals that regular sync has hit a wall — repeated state-node fetch exhaustion on the same block, with no peer
    * able to serve our parent stateRoot (typical when the node is many thousands of blocks behind canonical tip and the
    * snap-serve window of every connected peer has moved far past us). The controller responds by clearing the
    * SnapSyncDone flag and re-running SNAP sync from a recent pivot, which is the only viable recovery path.
    *
    * @param branch
    *   on the hash layout, where a heavier chain leaves this one below the fork recovery's floor (B-346): the branch's
    *   first block above the block the chains share. The re-SNAP is held to it, as the sync after an escalation on the
    *   unified layout is (B-307), so that it takes its pivot, and the index above the common block, from the heavier
    *   chain and not from the one this node leaves (B-351)
    */
  final case class RegularSyncStuck(
      blockNumber: BigInt,
      missingHash: String,
      branch: Option[GivenUpBranch] = None
  ) extends SyncProtocolMsg
      with RegularSyncCommand

  /** The escalation's watch found that this node cannot follow the chain with the state it has (spec 018 C5a part 7): a
    * fork choice or a branch was refused once more. It is told each time; the controller asks whether the state is to
    * be given up for it, and if so clears the state and syncs it again.
    */
  final case class StateEscalationRequested(request: EscalationWatch.Request) extends SyncProtocolMsg

  /** Block import found contract code missing from `EvmCodeStorage` (`MissingCodeException`) on a node whose state came
    * from SNAP. Fetching it one hash at a time costs a full re-execution of the block per contract, and a SNAP-synced
    * node can lack thousands. The controller stops regular sync, runs the bytecode recovery scan (every non-empty
    * codeHash in the SNAP state trie that is absent from storage, fetched in batched GetByteCodes), then restarts
    * regular sync. `codeHash` is the one that triggered it, checked afterwards.
    */
  final case class MissingCodeNeedsBulkRecovery(blockNumber: BigInt, codeHash: ByteString)
      extends SyncProtocolMsg
      with RegularSyncCommand

  /** Delivered to RegularSync via watchWith when the BlockFetcher (`component` "block-fetcher") or the BlockImporter
    * ("block-importer") of its fetch-and-import pipeline `epoch` terminates. RegularSync stops the rest of that
    * pipeline and starts a new one after a backoff: the importer holds the fetcher's ref and starts it, so the two are
    * replaced together. One about a pipeline already replaced is ignored (#1705).
    */
  final case class PipelineComponentStopped(epoch: Int, component: String) extends RegularSyncCommand

  /** RegularSync's backoff timer: start a new pipeline in place of the stopped pipeline `epoch` (#1705). */
  final case class RestartPipeline(epoch: Int) extends RegularSyncCommand

  /** Signals that the CL canonical head has advanced (PoS / post-merge chains only).
    *
    * Sent by `SyncController.handleRegularSyncMsg` whenever a `ForkChoiceManager.BeaconHead` arrives while regular sync
    * is running. `RegularSync` forwards it to `BlockBroadcasterActor.AnnounceCanonicalHead` so that peers which
    * completed their ETH STATUS handshake before the FCU was processed learn about the advanced head immediately.
    *
    * This fixes the Hive "fukuii as sync server" bug: `engine_newPayload` stores blocks but does NOT advance
    * `BestBlockNumber`; only `forkchoiceUpdated → saveBestKnownBlocks` does. Without this announcement, an already-
    * connected downloader that saw genesis (0) during STATUS has no way to learn that fukuii is now at a real head.
    *
    * `knownHeader` is populated by `ForkChoiceManager` when the header is already in storage; `None` means the header
    * was not yet available at FCU time and the announcement is skipped (the next FCU, which may name the same head,
    * will retry). `RegularSync` announces each head once.
    *
    * Safety: on PoW chains (ETC/Mordor) `BeaconHead` is never published (`clPivotEnabled=false`), so this message is
    * never emitted — there is ZERO PoW/ETC regression risk.
    */
  final case class NewCanonicalHead(headHash: ByteString, knownHeader: Option[BlockHeader]) extends RegularSyncCommand

  /** Signals that SNAP finalization detected a state root mismatch (snapStateRoot != pivotHeader.stateRoot).
    * SyncController responds by clearing SnapSyncDone and restarting SNAP with a fresh pivot. Mirrors Besu BUG-008
    * class recovery: abort finalization rather than commit a broken state.
    */
  case object HealingImpossible extends SyncProtocolMsg with SyncControllerReply

  /** The hand-off's sample of the rows a sync wrote stopped the hand-off on the unified state layout
    * ([[com.chipprbots.ethereum.db.storage.PathHandoffSample.Stopped]]): the rows are not the whole of the pivot's
    * state. SyncController restarts SNAP as for [[HealingImpossible]], and counts these: after
    * [[HandoffSampleFailures.Bound]] since the last hand-off it stops restarting (B-304). `pivot` is the block whose
    * state was sampled.
    */
  final case class HandoffSampleStopped(
      reason: com.chipprbots.ethereum.db.storage.PathHandoffSample.StopReason,
      counts: com.chipprbots.ethereum.db.storage.PathHandoffSample.Result,
      pivot: BigInt
  ) extends SyncProtocolMsg
      with SyncControllerReply

  /** On the unified state layout, a sync that left accounts out does not hand off (spec 018 C5a part 10, the user's
    * decision 1): SyncController restarts SNAP as for [[HealingImpossible]], which heals from the durable excluded set,
    * and counts these since the last hand-off ([[HandoffsHeldForExcluded]]). `readFailed` when the excluded set could
    * not be read, which is taken as accounts left out.
    */
  final case class HandoffHeldForExcluded(pivot: BigInt, readFailed: Boolean)
      extends SyncProtocolMsg
      with SyncControllerReply

  /** SNAP's header download followed another chain than the branch the pivot is to be on (B-307): the sync is stopped,
    * what it wrote is cleared, and it is begun again.
    */
  case object PivotOffTheBranch extends SyncProtocolMsg with SyncControllerReply

  /** The intent write of a history cutoff (spec 018 C9 d5 (a), V-B6): SyncController routes it to the backfill
    * downloader that is alive (SNAP's, through SNAPSyncController, or its own resumer), which writes it in its own
    * message, between its stores; with none alive it writes it itself. `replyTo` hears when it is written, or why not.
    */
  final case class RecordHistoryCutoff(
      cutoff: com.chipprbots.ethereum.db.storage.history.HistoryCutoff,
      replyTo: org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.db.storage.history.HistoryIntent.Recorded]
  ) extends SyncProtocolMsg
      with SyncControllerReply

  /** Sent by NetworkPeerManagerActor to SyncController when a TD-PROXY-GAP is detected at peer handshake.
    * SyncController uses the peer's STATUS-message TD and block number to interpolate and write the correct cumulative
    * TD for the current best block, replacing the genesis-proxy value stored by SNAP finalization when no ETH68 peers
    * were available. Only fired when peerMaxBlock > 0.
    */
  final case class CalibrateChainWeightFromPeer(peerTD: BigInt, peerMaxBlock: BigInt) extends SyncProtocolMsg

  /** The fence's pause (spec 023 S5b-1, contracts/admin-api.md §fence): the controller closes the import lock, stops
    * every sync it runs and every worker beside it, and answers [[Paused]] once nothing it started imports or writes:
    * the holder of the import lock has ended, each stopped child has terminated, and the writes they ran off their
    * threads have returned. A pause asked during work that cannot be stopped part-way (a checkpoint import, a clear of
    * the state, the check before SNAP, a recovery scan) is held until that work ends, and answered then. The wait is
    * bounded: past the bound, or if it fails, nothing is answered (fail closed), and a later pause waits again. A
    * controller that is paused and quiet answers at once. Until [[Resume]], nothing the sync controller imports runs,
    * and `GetStatus` is still answered. The Engine API's imports and StateRecovery are not the controller's: they are
    * quiesced by the fence itself (S5b-3).
    */
  final case class Pause(replyTo: org.apache.pekko.actor.typed.ActorRef[Paused.type]) extends SyncProtocolMsg

  /** The answer to [[Pause]]: nothing the sync controller started imports or writes any more. */
  case object Paused

  /** The unfence's resume (spec 023 S5b-1): a paused controller starts again from idle, through the start path, without
    * the operator's one-shot overrides of the process's first start (`fukuii.snap.clearDoneOnStart`, the checkpoint
    * import); one never started (a fenced start) starts as at `Start`. It waits for the stopped sync actors to have
    * terminated, never for the quiet. Answered with [[Resumed]] once the start has begun; a controller that is not
    * paused answers at once.
    */
  final case class Resume(replyTo: org.apache.pekko.actor.typed.ActorRef[Resumed.type]) extends SyncProtocolMsg

  /** The answer to [[Resume]]. */
  case object Resumed

  sealed trait Status:
    def syncing: Boolean = this match
      case Status.Syncing(_, _, _) => true
      case Status.NotSyncing       => false
      case Status.SyncDone         => false
      case Status.Stopped(_)       => false

    def notSyncing: Boolean = !syncing
  object Status:
    case class Progress(current: BigInt, target: BigInt):
      val isEmpty: Boolean = current == 0 && target == 0
      val nonEmpty: Boolean = !isEmpty
    object Progress:
      val empty: Progress = Progress(0, 0)
    case class Syncing(
        startingBlockNumber: BigInt,
        blocksProgress: Progress,
        stateNodesProgress: Option[Progress] // state download progress (SNAP sync); eth_syncing reports it
    ) extends Status

    case object NotSyncing extends Status
    case object SyncDone extends Status

    /** The sync stopped and will not go on until the node is started again (B-319): why, for the operator. */
    final case class Stopped(reason: String) extends Status
