package com.chipprbots.ethereum.blockchain.sync.regular

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.SupervisorStrategy
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.HeadChainWeight
import com.chipprbots.ethereum.blockchain.sync.MissingAncestorProbe
import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.Progress
import com.chipprbots.ethereum.blockchain.sync.WormToBrainBar
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.InternalLastBlockImport
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.consensus.ReorgStateHandler
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.Config.SyncConfig

object RegularSync:
  type Command = SyncProtocol.RegularSyncCommand

  private val FetcherStatusKey = "RegularSyncFetcherStatus"
  private val PrintStatusKey = "RegularSyncPrintStatus"
  private val RestartPipelineKey = "RegularSyncRestartPipeline"

  // Epoch counter for pipeline (BlockFetcher + BlockImporter) spawns. Pekko requires a unique child name before the old
  // child's Terminated signal is processed; appending the epoch avoids InvalidActorNameException when re-spawning right
  // after ctx.stop. The epoch also tells which pipeline a PipelineComponentStopped is about.
  private val spawnEpoch = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Whether this node has executed `header`'s block, a head the consensus layer named, and stands on it or could: what
    * lets the fetcher go on from there (B-589).
    *
    * On the hash layout the head is told of before its move is written (ForkChoiceManager.applyForkChoiceState), so the
    * best block may still be the one before it. Its receipts are there: newPayload stores them once it has executed the
    * block. A block it stored without executing has none. SNAP sync stores receipts it downloaded, but only up to its
    * pivot, which is where regular sync starts.
    *
    * On the unified layout the head is told of once its move is decided, a move that was refused included. A block
    * executed beside the chain has receipts there too, and its state is not the one held, so only a head on this node's
    * own chain counts (B-1107).
    */
  private[regular] def executedHead(header: BlockHeader, reader: BlockchainReader): Boolean =
    (!reader.holdsStateInPlace && reader.hasReceipts(header.hash)) ||
      (reader.getBestBlockNumber >= header.number.value &&
        reader.getBlockHeaderByNumber(header.number.value).exists(_.hash == header.hash))

  /** Type alias so callers using `RegularSync.ProgressProtocol` keep working without import changes. */
  type ProgressProtocol = SyncProtocol.ProgressProtocol
  val ProgressProtocol: SyncProtocol.ProgressProtocol.type = SyncProtocol.ProgressProtocol

  /** How long regular sync waits before it starts a new fetch-and-import pipeline in place of one that stopped (#1705).
    *
    * The wait doubles from `initial` up to `max` while pipelines keep stopping soon after they start, and goes back to
    * `initial` once one has run for `stableAfter`. That reset is tied to time, not to an imported block: on a chain
    * that follows a consensus layer regular sync can import nothing for hours while `engine_newPayload` keeps the node
    * at the head (beacon). Nothing escalates: a stopped actor is a fault in this node's code, not missing state, so a
    * re-SNAP (days on Sepolia) would not cure it. It retries for as long as the node runs, as go-ethereum's chain
    * syncer does after a failed sync cycle (the user's decision of 2026-11-07).
    */
  final case class PipelineBackoff(initial: FiniteDuration, max: FiniteDuration, stableAfter: FiniteDuration):

    /** The wait before the next pipeline starts. `waitedBefore`: the wait before the one that stopped started (`None`:
      * the first, which SyncProtocol.Start began). `ranFor`: how long that one ran.
      */
    def next(waitedBefore: Option[FiniteDuration], ranFor: FiniteDuration): FiniteDuration =
      waitedBefore match
        case Some(waited) if ranFor < stableAfter => (waited * 2).min(max)
        case _                                    => initial

  object PipelineBackoff:
    val default: PipelineBackoff = PipelineBackoff(initial = 1.second, max = 30.seconds, stableAfter = 60.seconds)

  /** One fetch-and-import pipeline: a BlockFetcher and the BlockImporter that starts and drives it, death-watched under
    * one epoch and replaced as a unit, as go-ethereum's downloader runs its fetchers and its importer as one group and
    * ends them together (`spawnSync`).
    */
  final private case class Pipeline(
      epoch: Int,
      fetcher: TypedActorRef[BlockFetcher.FetchCommand],
      importer: TypedActorRef[BlockImporter.Command],
      startedAtNanos: Long,
      waitedBefore: Option[FiniteDuration]
  )

  // scalastyle:off parameter.number
  def apply(
      peersClient: TypedActorRef[PeersClient.Command],
      networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command],
      peerEventBus: TypedActorRef[PeerEventBusCommand],
      consensus: ConsensusAdapter,
      blockchain: Blockchain,
      blockchainReader: BlockchainReader,
      blockchainWriter: BlockchainWriter,
      stateStorage: StateStorage,
      evmCodeStorage: EvmCodeStorage,
      branchResolution: BranchResolution,
      blockValidator: BlockValidator,
      blacklist: Blacklist,
      syncConfig: SyncConfig,
      ommersPool: TypedActorRef[OmmersPool.Command],
      pendingTransactionsManager: TypedActorRef[PendingTransactionsManager.Command],
      blockTopic: TypedActorRef[
        org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
      ],
      configBuilder: BlockchainConfigBuilder,
      supervisor: TypedActorRef[SyncController.Command],
      // The node's one import lock (SyncController's), handed to every importer this session spawns.
      importLock: ImportLock,
      // The node's held range of history, read by the broadcaster at each BlockRangeUpdate (spec 018 C9 d8).
      historyRange: () => com.chipprbots.ethereum.db.storage.history.HistoryRange,
      reorgState: ReorgStateHandler = ReorgStateHandler.NoOp,
      // Called whenever progress reaches SyncDone (imported up to the best block peers announced), or a block is mined:
      // go-ethereum's downloader success callback / core-geth's StartMining, both `enableSyncedFeatures()`.
      onCaughtUp: () => Unit = () => (),
      // The importer's count of exhausted state-node fetches towards a re-SNAP. One per regular-sync session: every
      // importer this session spawns is handed it, so a pipeline started again keeps the count (#1705).
      exhausts: BlockImporter.ExhaustCount = new BlockImporter.ExhaustCount,
      pipelineBackoff: PipelineBackoff = PipelineBackoff.default,
      // the head the pool was last reset to, the node's one, handed to every importer this session spawns (B-515)
      txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead = new com.chipprbots.ethereum.transactions.TxPoolHead,
      // Spec 023 S5b-2: the node's fence, handed to every importer this session spawns (the sealed-block refusal)
      fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never
  ): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        // B-655: the peers regular sync would download from, as the broadcaster last saw them (None: not yet). Written
        // on the broadcaster's thread, read on this actor's when its status is asked.
        val syncPeers = new AtomicReference[Option[Vector[PeerInfo]]](None)
        val isPoWChain = configBuilder.blockchainConfig.terminalTotalDifficulty.isEmpty
        // B-663: when a fetcher last took in a full batch of headers that follow its queue (by System.nanoTime)
        val lastFullHeaderBatch = new AtomicLong(RegularSync.NeverDownloaded)
        // Whether a peer is ahead of this node's head: proof of work only. After the merge every weight is frozen at
        // the terminal total difficulty, and the consensus layer says what the head is.
        val peerAhead: () => Boolean =
          if isPoWChain then
            () =>
              RegularSync.peerAhead(
                syncPeers.get,
                RegularSync.headWeight(blockchainReader),
                storedWeight = hash => blockchainReader.getChainWeightByHash(BlockHash(hash)),
                downloading = RegularSync.downloading(lastFullHeaderBatch.get, System.nanoTime())
              )
          else () => true
        val broadcaster: TypedActorRef[BlockBroadcasterActor.BroadcasterMsg] =
          ctx.spawn(
            Behaviors
              .supervise(
                BlockBroadcasterActor.apply(
                  new BlockBroadcast(
                    networkPeerManager,
                    historyRange,
                    isPoWChain = isPoWChain
                  ),
                  peerEventBus,
                  networkPeerManager,
                  blacklist,
                  syncConfig,
                  onSyncPeers = peers => syncPeers.set(Some(peers.toVector))
                )
              )
              .onFailure[Throwable](SupervisorStrategy.restart),
            "block-broadcaster"
          )

        // Spawns a fetcher and the importer that drives it, both death-watched under one new epoch. The only place
        // either is spawned: SyncProtocol.Start and every replacement come here. The same `branchResolution` goes to
        // every importer of the session, so the consensus layer's designated head it reads survives a replacement.
        def spawnPipeline(waitedBefore: Option[FiniteDuration]): Pipeline =
          val epoch = spawnEpoch.getAndIncrement()
          // B-1050: senders recovered on the verification pool as bodies arrive, well ahead of their import; released
          // when an invalidation discards the blocks
          def prewarmSenders(blocks: Seq[Block]): Unit =
            SignedTransaction.prewarmSenders(blocks.map(_.body), urgent = false)(using configBuilder.blockchainConfig)
          def releaseSenders(blocks: Seq[Block]): Unit =
            SignedTransaction.releaseSenders(blocks.map(_.body))(using configBuilder.blockchainConfig)
          // BlockFetcher spawns its children (HeadersFetcher, BodiesFetcher, StateNodeFetcher) in its constructor, so a
          // Pekko restart would re-run it and ghost the old ones. No supervision: any failure stops it, and the whole
          // pipeline is replaced (see `running`).
          val fetcher = ctx.spawn(
            BlockFetcher(
              peersClient,
              peerEventBus,
              ctx.self.narrow[ProgressProtocol],
              syncConfig,
              blockValidator,
              onFullHeaderBatch = () => lastFullHeaderBatch.set(System.nanoTime()),
              onBlocksReady = prewarmSenders,
              onBlocksDropped = releaseSenders
            ),
            s"block-fetcher-$epoch"
          )
          ctx.watchWith(fetcher, SyncProtocol.PipelineComponentStopped(epoch, "block-fetcher"))
          // No supervision either. A Pekko restart re-ran the importer's setup against a fetcher already past its own
          // start, waiting for a start that never came, and regular sync stopped for good (#1705). Any failure stops
          // it, and the whole pipeline is replaced. The importer starts the fetcher itself, as it starts.
          val importer = ctx.spawn(
            BlockImporter.apply(
              fetcher,
              consensus,
              blockchainReader,
              blockchainWriter,
              stateStorage,
              evmCodeStorage,
              branchResolution,
              syncConfig,
              ommersPool,
              broadcaster,
              pendingTransactionsManager,
              blockTopic,
              ctx.self,
              peerEventBus,
              networkPeerManager,
              blockchain,
              blacklist,
              configBuilder,
              Some(peersClient),
              reorgState,
              exhausts = exhausts,
              importLock = importLock,
              txPoolHead = txPoolHead,
              fence = fence
            ),
            s"block-importer-$epoch"
          )
          ctx.watchWith(importer, SyncProtocol.PipelineComponentStopped(epoch, "block-importer"))
          Pipeline(epoch, fetcher, importer, System.nanoTime(), waitedBefore)

        timers.startTimerWithFixedDelay(
          FetcherStatusKey,
          SyncProtocol.FetcherStatusTick,
          syncConfig.printStatusInterval
        )
        timers.startTimerWithFixedDelay(PrintStatusKey, SyncProtocol.PrintStatusTick, 60.seconds)

        // B-682: the hash of this node's head, read when the status asks whether the block announced on top is built on it
        val headHash: () => Option[BlockHash] = () => blockchainReader.getBestBlockHeader.map(_.hash)
        // B-931: after the merge blocks arrive through the Engine API too, which regular sync does not import: the head is
        // read from the store, and measured against the one the consensus layer names. Proof of work keeps its count
        val atHead: ProgressState => ProgressState =
          if isPoWChain then identity
          else
            progress =>
              progress.measuredBy(
                nodeHead = blockchainReader.getBestBlockNumber,
                numberOf = hash => blockchainReader.getBlockHeaderByHash(hash).map(_.number.value),
                onNodesChain = (number, hash) => blockchainReader.getBlockHeaderByNumber(number).exists(_.hash == hash)
              )
        val executed: BlockHeader => Boolean = executedHead(_, blockchainReader)
        new Logic(
          ctx,
          timers,
          supervisor,
          broadcaster,
          spawnPipeline,
          pipelineBackoff,
          onCaughtUp,
          peerAhead,
          headHash,
          atHead,
          executed,
          header =>
            MissingAncestorProbe.lowestToImport(header, blockchainReader).map { lowest =>
              // one import batch that ends at `lowest`: the importer takes a branch only whole, from its first block on
              // this node's chain up to one the named head descends from. Not below the pivot, where no block is held
              val floor = blockchainReader.getSnapSyncPivotBlock.getOrElse(BigInt(0)) + 1
              (lowest, (lowest - syncConfig.blocksBatchSize + 1).max(floor).min(lowest))
            }
        )
          .awaitingStart(
            ProgressState(startedFetching = false, initialBlock = 0, currentBlock = 0, bestKnownNetworkBlock = 0)
          )
      }
    }
  // scalastyle:on parameter.number

  /** RegularSync's states. It owns the fetch-and-import pipeline's lifecycle, the one place it is started and replaced:
    *   - `awaitingStart`: no pipeline until SyncProtocol.Start.
    *   - `running`: a pipeline runs. When its fetcher or its importer stops (a failure, or a child of the fetcher that
    *     stopped), the rest of it is stopped and a new one starts after a backoff.
    *   - `restarting`: waiting out that backoff.
    *
    * What a replacement keeps: the progress below, the session's exhaust count and `branchResolution`. What it does
    * not: the fetcher's queues (they may hold what stopped it; go-ethereum resets its queue every cycle too) and the
    * importer's state, deferred batches included, which the new fetcher serves again from the best block.
    */
  final private class Logic(
      ctx: ActorContext[Command],
      timers: TimerScheduler[Command],
      supervisor: TypedActorRef[SyncController.Command],
      broadcaster: TypedActorRef[BlockBroadcasterActor.BroadcasterMsg],
      spawnPipeline: Option[FiniteDuration] => Pipeline,
      backoff: PipelineBackoff,
      onCaughtUp: () => Unit,
      // B-655: whether a peer this node would sync from has more total difficulty than its head (see `peerAhead`)
      peerAhead: () => Boolean,
      // B-682: the hash of this node's head
      headHash: () => Option[BlockHash],
      // B-931: the progress measured now, by this node's head and the consensus layer's (after the merge only)
      atHead: ProgressState => ProgressState,
      // B-589: whether this node has executed the block of that header
      executed: BlockHeader => Boolean,
      // B-589: the lowest block to import to reach a head this node has not executed, and the block to fetch from
      unexecutedFrom: BlockHeader => Option[(BigInt, BigInt)]
  ):

    def awaitingStart(progress: ProgressState): Behavior[Command] =
      Behaviors.receiveMessage {
        case SyncProtocol.Start =>
          ctx.log.info("Starting regular sync")
          running(progress, spawnPipeline(None))
        case other => common(other, progress, None, awaitingStart)
      }

    private def running(progress: ProgressState, pipeline: Pipeline): Behavior[Command] =
      Behaviors.receiveMessage {
        case SyncProtocol.PipelineComponentStopped(epoch, component) if epoch == pipeline.epoch =>
          replace(progress, pipeline, component)
        case other => common(other, progress, Some(pipeline), running(_, pipeline))
      }

    private def restarting(progress: ProgressState, stopped: Pipeline, waiting: FiniteDuration): Behavior[Command] =
      Behaviors.receiveMessage {
        case SyncProtocol.RestartPipeline(epoch) if epoch == stopped.epoch =>
          ctx.log.info("Starting a new regular sync pipeline in place of pipeline {}", stopped.epoch)
          running(progress.copy(startedFetching = false), spawnPipeline(Some(waiting)))
        case other => common(other, progress, None, restarting(_, stopped, waiting))
      }

    private def replace(progress: ProgressState, pipeline: Pipeline, component: String): Behavior[Command] =
      val ranFor = (System.nanoTime() - pipeline.startedAtNanos).nanos
      val waiting = backoff.next(pipeline.waitedBefore, ranFor)
      RegularSyncMetrics.incrementPipelineRestarts(component)
      ctx.log.error(
        "Regular sync's {} stopped (pipeline {}, up {} s): stopping the rest of that pipeline, a new one starts from the " +
          "best block in {}",
        component,
        pipeline.epoch,
        ranFor.toSeconds,
        waiting
      )
      // Stopping a child already stopped does nothing; the fetcher's own children stop with it. An import the importer
      // has running is not stopped: it runs on, holding the import lock, which the next importer takes before it reads
      // the block it starts from.
      ctx.stop(pipeline.fetcher)
      ctx.stop(pipeline.importer)
      timers.startSingleTimer(RestartPipelineKey, SyncProtocol.RestartPipeline(pipeline.epoch), waiting)
      restarting(progress, pipeline, waiting)

    /** What every state handles alike. `pipeline`: the one running, if any. `next`: the state, with new progress. */
    private def common(
        command: Command,
        progress: ProgressState,
        pipeline: Option[Pipeline],
        next: ProgressState => Behavior[Command]
    ): Behavior[Command] =
      command match
        case SyncProtocol.Start =>
          ctx.log.debug("Regular sync already started")
          Behaviors.same

        case SyncProtocol.MinedBlock(block) =>
          ctx.log.info("Block mined [number = {}, hash = {}]", block.number, block.header.hashAsHexString)
          onCaughtUp()
          pipeline match
            case Some(p) => p.importer ! BlockImporter.MinedBlock(block)
            case None =>
              ctx.log.warn("Mined block {} not imported: regular sync's pipeline is not running", block.number)
          Behaviors.same

        case msg: SyncProtocol.GetStatus =>
          // B-682: the head is read only when it decides (one block below a top announced whole); B-655: the weights only
          // when they decide (behind the best block told, and not following the head)
          val now = atHead(progress)
          val head = if now.oneBehindAnnouncedTop then headHash() else None
          msg.replyTo ! now.toStatusWith(
            peerAhead = !now.behindAnnounced || now.followingTheHead(head) || peerAhead(),
            head = head
          )
          Behaviors.same

        case ProgressProtocol.StartedFetching =>
          next(progress.copy(startedFetching = true))

        case ProgressProtocol.StartingFrom(blockNumber) =>
          RegularSyncMetrics.setCurrentBlock(blockNumber)
          next(progress.copy(initialBlock = blockNumber, currentBlock = blockNumber))

        case ProgressProtocol.GotNewBlock(blockNumber, announcedParent) =>
          ctx.log.debug("Got information about new block [number = {}]", blockNumber)
          // B-682: the parents of the blocks announced whole at the top's number, gathered while the top stays there: two
          // blocks there on different parents are both kept, so a sibling is never hidden by the block on the head. A
          // hash announce or a range update at the same number adds nothing and forgets nothing: its peers name the
          // block sent whole, as a rule, and go-ethereum weighs no peer anew for a hash announce. A new top forgets them
          val topParents =
            if blockNumber == progress.bestKnownNetworkBlock then progress.topParents ++ announcedParent
            else announcedParent.toSet
          val newState = progress.copy(bestKnownNetworkBlock = blockNumber, topParents = topParents)
          RegularSyncMetrics.setBestKnownNetworkBlock(blockNumber)
          if newState.toStatus == Status.SyncDone then onCaughtUp()
          next(newState)

        case ProgressProtocol.ImportedBlock(blockNumber, internally) =>
          ctx.log.debug("Imported new block [number = {}, internally = {}]", blockNumber, internally)
          val newState = progress.copy(currentBlock = blockNumber)
          RegularSyncMetrics.setCurrentBlock(blockNumber)
          RegularSyncMetrics.incrementBlocksImported()
          if newState.toStatus == Status.SyncDone then onCaughtUp()
          if internally then pipeline.foreach(_.fetcher ! InternalLastBlockImport(blockNumber))
          else pipeline.foreach(_.fetcher ! BlockFetcher.AnnouncedBlockImported(blockNumber))
          next(newState)

        case msg: SyncProtocol.MissingCodeNeedsBulkRecovery =>
          ctx.log.warn(
            "Block {} needs contract code this node never stored; forwarding to SyncController for bulk bytecode recovery",
            msg.blockNumber
          )
          supervisor ! SyncController.WrappedSyncProtocol(msg)
          Behaviors.same

        case msg: SyncProtocol.RegularSyncStuck =>
          // Forward escape-valve signal to SyncController. BlockImporter detects this condition and emits the
          // message; we just relay it up so SyncController can re-trigger SNAP sync from a recent pivot.
          // 8k-F: SyncController is Behavior[Command]; its typed ref is injected as `supervisor` at spawn. Wrap
          // the raw SyncProtocol message in WrappedSyncProtocol so it is unwrapped by handleRegularSyncMsg
          // (the escape valve that re-runs SNAP sync from a recent pivot).
          ctx.log.warn(
            "Regular sync stuck on block {} (missing {}); forwarding to SyncController for SNAP re-sync",
            msg.blockNumber,
            msg.missingHash
          )
          supervisor ! SyncController.WrappedSyncProtocol(msg)
          Behaviors.same

        case SyncProtocol.NewCanonicalHead(hash, Some(header)) =>
          // PoS/post-merge only: CL advanced its canonical head via forkchoiceUpdated. Announce to all
          // already-connected eth peers so downloaders that handshaked before the FCU learn about our
          // advanced head (fixes Hive "fukuii as sync server" bug). On PoW chains (ETC/Mordor) this
          // message is never emitted — clPivotEnabled=false means BeaconHead is never published.
          // The CL names the same head every slot: it is announced once. The fetcher is told each time, once the
          // head is executed: it ignores a head at or below its last block, and one that comes while it has blocks queued.
          val head = BlockHash(hash)
          if !progress.announcedHead.contains(head) then
            broadcaster ! BlockBroadcasterActor.AnnounceCanonicalHead(header)
          val named = progress.copy(consensusHead = Some(head), announcedHead = Some(head))
          // B-589: a head this node has executed is one regular sync need not fetch. The Engine API stored it without
          // the fetcher, which would ask peers from where it stood
          if executed(header) then
            val number = header.number.value
            pipeline.foreach(_.fetcher ! BlockFetcher.CanonicalHeadImported(number, header.stateRoot))
            // no ImportedBlock comes for a block the fetcher no longer fetches, so it is counted here
            val newState = named.copy(currentBlock = named.currentBlock.max(number))
            if newState.toStatus == Status.SyncDone then onCaughtUp()
            next(newState)
          else
            unexecutedFrom(header).foreach { (lowest, from) =>
              pipeline.foreach(_.fetcher ! BlockFetcher.CanonicalHeadNotExecuted(lowest, from))
            }
            next(named)

        case SyncProtocol.NewCanonicalHead(hash, None) =>
          // Header was not yet in storage at FCU time. The next forkchoiceUpdated will retry with a
          // populated knownHeader once engine_newPayload has stored the block. This is the routine
          // FCU-races-ahead-of-newPayload case (CL moves its head before the EL has the payload), not
          // an error — log at info and skip; do NOT crash.
          ctx.log.info("NewCanonicalHead: canonical head header not yet in storage — skipping peer announcement")
          next(progress.copy(consensusHead = Some(BlockHash(hash))))

        case SyncProtocol.FetcherStatusTick =>
          pipeline.foreach(_.fetcher ! BlockFetcher.PrintStatus)
          Behaviors.same

        case SyncProtocol.PrintStatusTick =>
          val seen = atHead(progress)
          if seen.consensusHead.isDefined then
            RegularSyncMetrics.setCurrentBlock(seen.currentBlock)
            RegularSyncMetrics.setBestKnownNetworkBlock(seen.bestKnownNetworkBlock)
          val lag = seen.bestKnownNetworkBlock - seen.currentBlock
          val now = System.currentTimeMillis()
          val dtSecs =
            if seen.lastPrintTimeMs > 0 then (now - seen.lastPrintTimeMs) / 1000.0 else 0.0
          val deltaBlocks = seen.currentBlock - seen.lastPrintBlock
          val rate =
            if dtSecs > 0 && seen.lastPrintTimeMs > 0 then deltaBlocks.toDouble / dtSecs else 0.0
          val etaStr =
            if rate > 0.1 && lag > 0 then f"${lag.toDouble / rate / 3600}%.1fh"
            else if lag == 0 then "at head"
            else "unknown"
          ctx.log.info(
            "RegularSync: current={} best={} lag={} rate={}/s eta={}",
            seen.currentBlock,
            seen.bestKnownNetworkBlock,
            lag,
            f"$rate%.1f",
            etaStr
          )
          val wormBar =
            if seen.bestKnownNetworkBlock == 0 then WormToBrainBar.renderUnknown(WormToBrainBar.WormState.Active)
            else if seen.currentBlock >= seen.bestKnownNetworkBlock then
              WormToBrainBar.renderUnknown(WormToBrainBar.WormState.Complete)
            else
              val p = (seen.currentBlock - seen.initialBlock).toDouble /
                (seen.bestKnownNetworkBlock - seen.initialBlock).toDouble
              WormToBrainBar.renderKnown(p)
          ctx.log.info("{} — RegularSync", wormBar)
          next(progress.copy(lastPrintBlock = seen.currentBlock, lastPrintTimeMs = now))

        case SyncProtocol.PipelineComponentStopped(epoch, component) =>
          // From a pipeline already replaced: the part the replacement stopped, or a part that stopped with it.
          ctx.log.debug("Regular sync's {} of replaced pipeline {} stopped", component, epoch)
          Behaviors.same

        case SyncProtocol.RestartPipeline(epoch) =>
          ctx.log.debug("Stale restart of regular sync pipeline {} ignored", epoch)
          Behaviors.same

  case class ProgressState(
      startedFetching: Boolean,
      initialBlock: BigInt,
      currentBlock: BigInt,
      bestKnownNetworkBlock: BigInt,
      lastPrintBlock: BigInt = BigInt(0),
      lastPrintTimeMs: Long = 0L,
      // B-682: the parents of the blocks announced whole (NewBlock) at `bestKnownNetworkBlock`, empty when none was
      topParents: Set[BlockHash] = Set.empty,
      // B-931: the head the consensus layer named last (after the merge), empty before the first
      consensusHead: Option[BlockHash] = None,
      // the consensus layer's head last announced to peers
      announcedHead: Option[BlockHash] = None
  ):
    /** This progress with the two numbers that decide the status read now, on a chain that follows a consensus layer
      * (B-931). `currentBlock` counts what regular sync imports, and stands still while `engine_newPayload` brings the
      * blocks, so `eth_syncing` said "syncing" at the head for as long as the node ran. The node is at `nodeHead`, its
      * stored head, and its target is the head the consensus layer named: go-ethereum too measures a beacon sync by
      * that head, not by what peers announce (`eth/downloader/downloader.go` `syncToHead`: the height is the beacon
      * skeleton's head). An announce of the next block, which a peer may send before this node's consensus layer names
      * it, therefore does not make it syncing.
      *
      * @param nodeHead
      *   the number of this node's head
      * @param numberOf
      *   the number of a block this node holds the header of. A named head it does not hold is above its own by one
      *   block at least; before the consensus layer names any, the target is the best block peers announced
      * @param onNodesChain
      *   whether the block of that number on this node's chain is that one. A named head at or below this node's on
      *   another branch is one the node has not moved to: syncing, as for a head it does not hold
      */
    def measuredBy(
        nodeHead: BigInt,
        numberOf: BlockHash => Option[BigInt],
        onNodesChain: (BigInt, BlockHash) => Boolean
    ): ProgressState =
      val target = consensusHead match
        case Some(hash) =>
          numberOf(hash)
            .filter(number => number > nodeHead || onNodesChain(number, hash))
            .getOrElse(bestKnownNetworkBlock.max(nodeHead + 1))
        case None => bestKnownNetworkBlock
      // a head named below this node's (an ancestor: the head is kept) leaves nothing to sync
      copy(
        currentBlock = nodeHead,
        bestKnownNetworkBlock = if target == 0 then target else target.max(nodeHead),
        topParents = Set.empty
      )

    /** The status with a peer ahead taken as given and no head known: what decides whether the node has caught up
      * ([[Status.SyncDone]]), which no peer's weight changes.
      */
    def toStatus: SyncProtocol.Status = toStatusWith(peerAhead = true)

    /** Fetching has begun and the node is below the best block it was told of. */
    def behindAnnounced: Boolean =
      startedFetching && bestKnownNetworkBlock != 0 && currentBlock < bestKnownNetworkBlock

    /** Below the best block it was told of by no more than [[FollowingGap]], that block announced whole: whether it is
      * built on the head is then known, and asked (B-682).
      */
    def oneBehindAnnouncedTop: Boolean =
      behindAnnounced && bestKnownNetworkBlock - currentBlock <= BigInt(FollowingGap) && topParents.nonEmpty

    /** The node is following the head (B-682): one block below the best block it was told of, and every block announced
      * whole at that number is built on `head`, this node's head. A sibling of that block, on another parent, is a
      * branch the peers decide on (B-655), as core-geth weighs its peer at its parent; so is a top known by its number
      * alone (a hash announce, a range update), whose parent is not known.
      */
    def followingTheHead(head: Option[BlockHash]): Boolean =
      oneBehindAnnouncedTop && head.exists(h => topParents.forall(_ == h))

    /** The status. Below the best block it was told of, the node is syncing only while a peer it would sync from has
      * more total difficulty than its head (`peerAhead`, B-655): the best block told is any peer's claim
      * (NewBlockHashes, a BlockRangeUpdate, a header), never lowered, and one peer that claims a block it does not give
      * held the node at "syncing" for good, and with it `eth_getWork` and the built-in miner. core-geth's chain syncer
      * starts its downloader only toward the peer with the highest total difficulty, and only when that is above its
      * own (`eth/sync.go` `nextSyncOp`); with none above, nothing is downloaded and the miner mines. Such a node is
      * [[Status.NotSyncing]], not [[Status.SyncDone]]: it has not caught up with what it was told, and a later peer
      * that is ahead makes it syncing again.
      *
      * One block below it, that block announced whole and built on `head` ([[followingTheHead]], B-682), the node is
      * following the head, whatever the peers weigh: a block announced on top of the head (NewBlock) is told before it
      * is imported, and the peer that announced it is heavier by that block. It said "syncing" for the import of every
      * network block, so the built-in miner paused at each one, and `eth_syncing` flickered. core-geth's fetcher
      * imports an announced block with no download (`eth/fetcher`), and its handler weighs the announcing peer at the
      * block's parent, not the block (`eth/handler_eth.go` `handleBlockBroadcast`: `trueTD = td - block.Difficulty()`),
      * which is no heavier than a head that is that parent: `nextSyncOp` starts nothing. A block on another parent
      * leaves the peer heavier there, and core-geth downloads: here the peers decide, as further behind.
      * [[Status.NotSyncing]], not [[Status.SyncDone]]: the block is not imported yet, and caught up (`onCaughtUp`)
      * still means at the best block told.
      *
      * @param head
      *   this node's head hash, when it was read (only one block below a top announced whole)
      */
    def toStatusWith(peerAhead: Boolean, head: Option[BlockHash] = None): SyncProtocol.Status =
      if followingTheHead(head) then Status.NotSyncing
      else if behindAnnounced then
        if peerAhead then Status.Syncing(initialBlock, Progress(currentBlock, bestKnownNetworkBlock), None)
        else Status.NotSyncing
      else if startedFetching && bestKnownNetworkBlock != 0 then Status.SyncDone
      else Status.NotSyncing

  /** How far below the best block it was told of the node may still be following the head (B-682): the block announced
    * on top of its head, being imported. The same bound as `jsonrpc.SyncingProbe.FollowingGap`, which `eth_getWork` and
    * the PoW pending block apply to this status on their own, to any block one above; this status asks more, that the
    * block be built on the head ([[ProgressState.followingTheHead]]).
    */
  val FollowingGap: Int = 1

  /** This node's head, its number and its total difficulty, when the stored weight can be compared with a peer's: the
    * node's weights hold their invariant, or the head's follows from its parent's ([[HeadChainWeight.classify]], as the
    * network peer manager trusts it). None otherwise (a head SNAP stored with an estimate): no comparison is made.
    */
  def headWeight(reader: BlockchainReader): Option[(BigInt, ChainWeight)] =
    reader.getBestBlockHeader.flatMap { head =>
      val comparable = reader.hasChainWeightInvariant || (HeadChainWeight.classify(reader, head) match
        case _: HeadChainWeight.Status.Exact => true
        case _                               => false
      )
      if comparable then reader.getChainWeightByHash(head.hash).map(head.number.value -> _) else None
    }

  /** The value of the last full header batch before any (B-663). */
  val NeverDownloaded: Long = Long.MinValue

  /** How long after the last full batch of headers a download counts as under way (B-663). A batch is asked of one peer
    * at a time with a response timeout of seconds, so a download that delivers takes in one well within this; one that
    * has delivered nothing for this long is a download that failed, as core-geth's downloader ends a sync whose peer
    * does not deliver.
    */
  val DeliveryWindow: FiniteDuration = 60.seconds

  /** Whether a download is under way: a full batch of headers that follow the fetcher's queue came within
    * [[DeliveryWindow]] (B-663). Both times by `System.nanoTime`.
    */
  def downloading(lastFullBatchNanos: Long, nowNanos: Long): Boolean =
    lastFullBatchNanos != NeverDownloaded && nowNanos - lastFullBatchNanos < DeliveryWindow.toNanos

  /** Whether a peer regular sync would download from is ahead of this node's head (B-655): core-geth's chain syncer
    * downloads only toward a peer with more total difficulty than its own (`eth/sync.go` `nextSyncOp`). With no list of
    * the peers yet, or no head weight to compare, the answer is yes: the node says it is syncing, as it did before.
    *
    *   - An eth/68 peer: its total difficulty, from its status and the NewBlocks it sent, against the head's. A peer
    *     whose weight is not known (zero) is ahead when it claims a higher block.
    *   - An eth/69 peer (B-663): eth/69 carries no total difficulty, and the weight the peer manager keeps for it is an
    *     estimate from the block number it claims, which a false BlockRangeUpdate sets as it likes. Its weight counts
    *     only when this node stores the block it claims as its head (`storedWeight` of its head hash: a block this node
    *     has, so verified). Otherwise a higher block it claims counts only while a download is under way
    *     (`downloading`): core-geth's downloader ends a sync whose peer fails to deliver, and a claim no header comes
    *     for holds nothing. A download toward it that delivers keeps the node syncing.
    *
    * @param peers
    *   the peers regular sync would download from, None before the first list
    * @param head
    *   this node's head number and weight ([[headWeight]])
    * @param storedWeight
    *   the weight this node stores for a block hash, if it has the block
    * @param downloading
    *   a download is under way ([[downloading]])
    */
  def peerAhead(
      peers: Option[Iterable[PeerInfo]],
      head: Option[(BigInt, ChainWeight)],
      storedWeight: ByteString => Option[ChainWeight] = _ => None,
      downloading: Boolean = true
  ): Boolean =
    (peers, head) match
      case (Some(candidates), Some((headNumber, headWeight))) =>
        candidates.exists { info =>
          if Capability.isEth69Plus(info.remoteStatus.capability) then
            storedWeight(info.bestBlockHash) match
              case Some(verified) => verified > headWeight
              case None           => downloading && info.maxBlockNumber > headNumber
          else if info.chainWeight.totalDifficulty.value > 0 then info.chainWeight > headWeight
          else info.maxBlockNumber > headNumber
        }
      case _ => true
