package com.chipprbots.ethereum.blockchain.sync.snap.controller

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.HeadChainWeight
import com.chipprbots.ethereum.blockchain.sync.PivotHeaderBootstrap
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader
import com.chipprbots.ethereum.blockchain.sync.snap.HeaderChainCheck
import com.chipprbots.ethereum.blockchain.sync.snap.PivotAnchor
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.SyncPhase.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.SyncProgress
import com.chipprbots.ethereum.consensus.engine.PoSBlockHeaderValidator
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

private[snap] trait PivotSelectionApi:
  def currentNetworkBestFromSnapPeers(): Option[BigInt]

/** B-307 (c2), B-310: the peers found on another chain than the branch the pivot is to be on. One for the actor: the
  * selection holds it, and the selection and the refresh feed it and read it.
  */
private[snap] trait OffBranchPeersApi:
  def offBranchPeers: PivotAnchor.OffBranchPeers

private[snap] trait SnapStartApi:
  def startSnapSync(): Behavior[Command]

private[snap] trait SyncingApi:
  def syncing(): Behavior[Command]

private[snap] trait BootstrappingApi:
  def bootstrapping(): Behavior[Command]

private[snap] trait PivotBestBlockApi:
  def updateBestBlockForPivot(header: BlockHeader, pivotBlockNumber: BigInt): Unit

private[snap] trait PivotSelectorState:
  var clPivotHint: Option[CLPivotHint]
  var clHintArrivedAtMs: Option[Long]
  var bootstrapRetryCount: Int
  def isPoSChain: Boolean

  /** The configured terminal total difficulty (None on ETC, Mordor), for [[HeadChainWeight.posFromGenesisWeight]]. */
  def terminalTotalDifficulty: Option[BigInt]
  def headerChainCheck: HeaderChainCheck
  def bigIntReverseOrdering: Ordering[BigInt]
  def BootstrapCheckKey: String
  def peerEventArms: PartialFunction[Command, Behavior[Command]]
  var minPivotHint: BigInt
  var pendingPivotRefresh: Option[(BigInt, String)]

/** SNAP pivot selection (spec 016 M8, research.md R6 "Pivot selection + refresh" (a)): the `bootstrapping` behaviour
  * (the pivot-header bootstrap's completion, failure and retry, with the freshness check against the SNAP peers' best
  * block and the post-merge header gate), the CL head hint buffer (`handleCLPivotHint`), the bootstrap retry backoff
  * and give-up (`bootstrapRetryDelay`, `checkBootstrapRetryTimeout`), the SNAP peers' best block
  * (`currentNetworkBestFromSnapPeers`) and the pivot's best-block and chain-weight record (`updateBestBlockForPivot`).
  * The core keeps `startSnapSync` (its accounts-complete recovery branch and coordinator spawns are not pivot
  * selection; CQ-SNAP-016-22) and the dispatch: the `Start` and `MinPivotBlock` arms of `idle`, the `CLPivotHint` arm
  * of `peerEventArms` and the `RetryBootstrapAtBlock` arm of `commonSyncingArms`.
  */
private[snap] trait PivotSelector
    extends PivotSelectionApi
    with OffBranchPeersApi
    with PivotBestBlockApi
    with BootstrappingApi:
  self: PivotSelectorState & SnapSharedState & SnapControllerEnv & CoordinatorHandles & PhaseFlags & PeerPoolApi &
    HandshakedPeersApi & BootstrapPeersApi & HealingApi & LifecycleApi & ShutdownApi & SnapStartApi & SyncingApi &
    AccountRangeStartApi & StagnationResetApi & PivotRefreshCommitApi =>

  private lazy val BootstrapRetryBaseDelay = 2.seconds
  private lazy val BootstrapRetryMaxDelay = 60.seconds
  private lazy val MaxBootstrapRetries = 10
  // Post-merge: the `engine-api-required = false` warning (the peers' best block is not used as the pivot) is logged once.
  private var peerPivotFallbackRefused: Boolean = false

  // B-307: the peers that follow another chain than the branch the pivot is to be on, for a while each.
  lazy val offBranchPeers: PivotAnchor.OffBranchPeers = PivotAnchor.OffBranchPeers.of(stateIngest)

  def bootstrapping(): Behavior[Command] =
    Behaviors
      .receiveMessage[Command] {
        // C1: inlined peer-list arm with bootstrap reactivity. It differs from the shared copy, so it stays inline
        // ahead of peerEventArms (P3), as does the bootstrap GetProgress arm below.
        case WrappedHandshakedPeers(peers) =>
          handleHandshakedPeersBootstrapReactivity(peers); Behaviors.same

        case BootstrapComplete(pivotHeaderOpt) =>
          ctx.log.info("=" * 80)
          ctx.log.info("✅ Bootstrap phase complete - transitioning to SNAP sync")
          ctx.log.info("=" * 80)

          // Get the bootstrap target that we synced to (this is the pivot we wanted)
          val bootstrapTarget = stateIngest.appState.getSnapSyncBootstrapTarget()
          val localBestBlock = stateIngest.appState.getBestBlockNumber()

          ctx.log.info(s"Bootstrap target: ${bootstrapTarget.getOrElse("none")}, Local best block: $localBestBlock")

          // Clear bootstrap target from storage now that we've read it
          stateIngest.appState.clearSnapSyncBootstrapTarget().commit()

          // Reset retry counter
          bootstrapRetryCount = 0

          // Helper: compute current best height from SNAP-capable peers (subject to bootstrapPivot floor).
          // Peers whose STATUS hasn't arrived yet have maxBlockNumber=0 — exclude them, otherwise
          // a fresh-startup race returns Some(0) and the caller commits to a genesis pivot before
          // any real peer height is known.
          def currentNetworkBestFromSnapPeers(bootstrapPivot: BigInt): Option[BigInt] =
            // Peers whose STATUS hasn't arrived yet have maxBlockNumber=0 — exclude them, otherwise a
            // fresh-startup race counts them as "network best=0" → pivot=-64 → genesis fallback.
            val snapPeersForPivot =
              peersToDownloadFrom.values.toList
                .filter(p => p.peerInfo.remoteStatus.supportsSnap && p.peerInfo.forkAccepted)
                .filter(_.peerInfo.maxBlockNumber > 0)
                .filter(p => bootstrapPivot == 0 || p.peerInfo.maxBlockNumber >= bootstrapPivot)
                // B-310: a peer on another chain than the branch has no height the branch's pivot can be judged by
                .filter(p => !offBranchPeers.holds(p.peer.id, System.currentTimeMillis()))

            snapPeersForPivot
              .sortBy(_.peerInfo.maxBlockNumber)(using bigIntReverseOrdering)
              .headOption
              .map(_.peerInfo.maxBlockNumber)

          def pivotTooStaleAgainstNetworkHead(pivot: BigInt): Boolean =
            val bootstrapPivot = stateIngest.appState.getBootstrapPivotBlock()
            currentNetworkBestFromSnapPeers(bootstrapPivot) match
              case Some(networkBest) if networkBest > 0 =>
                val delta = networkBest - pivot
                if delta > snapSyncConfig.maxPivotStalenessBlocks then
                  ctx.log.warn(
                    s"Bootstrapped pivot $pivot is now $delta blocks behind current network best $networkBest; " +
                      s"exceeds maxPivotStaleness=${snapSyncConfig.maxPivotStalenessBlocks}. Re-selecting a fresher pivot."
                  )
                  true
                else
                  ctx.log.info(
                    s"Bootstrapped pivot freshness: pivot=$pivot, networkBest=$networkBest, delta=$delta, " +
                      s"maxPivotStaleness=${snapSyncConfig.maxPivotStalenessBlocks}"
                  )
                  false
              case _ =>
                // If we can't see any suitable SNAP peers right now, don't block on freshness.
                false

          // bestSnapPeerTD removed: pivot TD is no longer seeded from peer wire TD (ETH68_BOOTSTRAP).
          // Using peer TD inflated every stored chain weight by (peerHead − pivot) × avgDifficulty.
          // Pivot now uses pivotBlockNumber as a neutral proxy; real TDs are built by block import.

          pivotHeaderOpt match
            case Some(header) =>
              val targetPivot = header.number.value

              // Post-merge, the header is the CL head or its ancestor (by-hash and ancestry bootstraps), chosen by the
              // consensus layer and not from the peers' advertised heights, so those heights do not judge it either.
              if !isPoSChain && pivotTooStaleAgainstNetworkHead(targetPivot) then
                // Don't commit a pivot that peers are unlikely to serve.
                startSnapSync()
              else
                // Pivot header gate. ETH/Sepolia: field count and the post-merge header-only rules. Other chains: the
                // header download's header-only rules (proof of work: the block-import validator's, Ethash seal
                // included). This gate checks the header alone; its place in the chain is checked against the validated
                // header download at finalisation (SnapFinalization, PivotAnchor).
                val pivotHeaderValid =
                  if isPoSChain then
                    given bc: BlockchainConfig =
                      com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig
                    BlockHeader.validateFieldCount(header, bc) match
                      case Left(msg) =>
                        ctx.log.error(
                          "SNAP bootstrap pivot header field-count mismatch — aborting commit, restarting sync: {}",
                          msg
                        )
                        false
                      case Right(_) =>
                        PoSBlockHeaderValidator.validateHeaderOnly(header) match
                          case Left(err) =>
                            ctx.log.error(
                              "SNAP bootstrap pivot header failed post-merge validation — aborting commit, restarting sync: {}",
                              err
                            )
                            false
                          case Right(_) => true
                  else
                    headerChainCheck.validateHeaderOnly(header) match
                      case Left(err) =>
                        ctx.log.error(
                          s"${HeaderChainCheck.LogTag} SNAP bootstrap pivot header ${header.idTag} failed header " +
                            s"validation — aborting commit, restarting sync: $err"
                        )
                        SNAPSyncMetrics.incrementHeaderRejected(
                          HeaderChainCheck.rejectionReason(err),
                          HeaderChainCheck.Phase.PivotGate
                        )
                        false
                      case Right(_) => true

                if !pivotHeaderValid then startSnapSync()
                else
                  pivotBlock = Some(targetPivot)
                  stateRoot = Some(header.stateRoot)
                  PivotAnchor.committed(stateIngest, targetPivot, header).commit()
                  updateBestBlockForPivot(header, targetPivot)

                  SNAPSyncMetrics.setPivotBlockNumber(targetPivot)

                  ctx.log.info("=" * 80)
                  ctx.log.info("🎯 SNAP Sync Ready (from bootstrap)")
                  ctx.log.info("=" * 80)
                  ctx.log.info(s"Local best block: $localBestBlock")
                  ctx.log.info(s"Using bootstrapped pivot block: $targetPivot")
                  ctx.log.info(s"State root: ${header.stateRoot.value.toHex.take(16)}...")
                  ctx.log.info("=" * 80)

                  if accountsComplete && storagePhaseComplete && bytecodePhaseComplete then
                    ctx.log.info("All data phases complete — skipping to state healing with fresh pivot")
                    currentPhase = StateHealing
                    startStateHealing()
                  else
                    ctx.log.info(
                      s"Beginning fast state sync with ${snapSyncConfig.accountConcurrency} concurrent workers"
                    )
                    currentPhase = AccountRangeSync
                    startAccountRangeSync(header.stateRoot)
                  syncing()

            case None if isPoSChain =>
              // Post-merge: no header by number. Choose the pivot again from the CL head.
              ctx.log.info("Bootstrap complete without a header; choosing the pivot again from the CL head")
              startSnapSync()

            case None =>
              // Backward-compat / fallback: use the stored bootstrap target and local header.
              bootstrapTarget match
                case Some(targetPivot) =>
                  if pivotTooStaleAgainstNetworkHead(targetPivot) then startSnapSync()
                  else
                    stateIngest.chainReader.getBlockHeaderByNumber(targetPivot) match
                      case Some(header) =>
                        pivotBlock = Some(targetPivot)
                        stateRoot = Some(header.stateRoot)
                        PivotAnchor.committed(stateIngest, targetPivot, header).commit()
                        updateBestBlockForPivot(header, targetPivot)

                        SNAPSyncMetrics.setPivotBlockNumber(targetPivot)

                        ctx.log.info("=" * 80)
                        ctx.log.info("🎯 SNAP Sync Ready (from bootstrap, local header)")
                        ctx.log.info("=" * 80)
                        ctx.log.info(s"Local best block: $localBestBlock")
                        ctx.log.info(s"Using bootstrapped pivot block: $targetPivot")
                        ctx.log.info(s"State root: ${header.stateRoot.value.toHex.take(16)}...")
                        ctx.log.info("=" * 80)

                        if accountsComplete && storagePhaseComplete && bytecodePhaseComplete then
                          ctx.log.info("All data phases complete — skipping to state healing with fresh pivot")
                          currentPhase = StateHealing
                          startStateHealing()
                        else
                          ctx.log.info(
                            s"Beginning fast state sync with ${snapSyncConfig.accountConcurrency} concurrent workers"
                          )
                          currentPhase = AccountRangeSync
                          startAccountRangeSync(header.stateRoot)
                        syncing()

                      case None =>
                        ctx.log.warn(s"Bootstrap complete but pivot header $targetPivot not available yet")
                        ctx.log.warn("Falling back to recalculating pivot from current network state")
                        startSnapSync()
                case None =>
                  ctx.log.info("No bootstrap target stored - calculating pivot from network state")
                  startSnapSync()

        case RetrySnapSyncStart =>
          ctx.log.info("🔄 Retrying SNAP sync start after bootstrap delay...")
          startSnapSync()

        case GetProgress(replyTo) =>
          // During bootstrap, report that we're preparing for SNAP sync
          val currentBlock = stateIngest.appState.getBestBlockNumber()
          val targetBlock = stateIngest.appState.getSnapSyncBootstrapTarget().getOrElse(BigInt(0))

          ctx.log.info(s"Bootstrap progress: $currentBlock / $targetBlock blocks")

          // Send a simple progress indicator - we're in bootstrap mode
          replyTo ! SyncProgress(
            phase = Idle,
            accountsSynced = 0,
            bytecodesDownloaded = 0,
            storageSlotsSynced = 0,
            nodesHealed = 0,
            elapsedSeconds = 0,
            phaseElapsedSeconds = 0,
            accountsPerSec = 0,
            bytecodesPerSec = 0,
            slotsPerSec = 0,
            nodesPerSec = 0,
            recentAccountsPerSec = 0,
            recentBytecodesPerSec = 0,
            recentSlotsPerSec = 0,
            recentNodesPerSec = 0,
            phaseProgress =
              if targetBlock == 0 then 0 else ((currentBlock.toDouble / targetBlock.toDouble) * 100).toInt,
            estimatedTotalAccounts = 0,
            estimatedTotalBytecodes = 0,
            estimatedTotalSlots = 0,
            startTime = System.currentTimeMillis(),
            phaseStartTime = System.currentTimeMillis()
          )
          Behaviors.same

        // WrappedPeerDisconnected, FlushPeerDisconnects, PollHandshakedPeers and CLPivotHint: peerEventArms (P3),
        // consulted only after the two bootstrap-specific arms (WrappedHandshakedPeers above, GetProgress here), so its
        // own copies of those two are never reached in this behaviour. CLPivotHint: CL pushed a
        // (potentially newer) head while we were bootstrapping the previous one.
        // Buffer it; we'll re-evaluate on the next `startSnapSync()` if the in-flight bootstrap
        // fails or the caller decides to re-pivot. We don't tear down a healthy in-flight
        // bootstrap mid-stream — the original head is almost always sufficient.
        case msg if peerEventArms.isDefinedAt(msg) =>
          peerEventArms(msg)

        case GetStatus(replyTo) =>
          // During bootstrap, we're syncing via regular sync
          val currentBlock = stateIngest.appState.getBestBlockNumber()
          val targetBlock = stateIngest.appState.getSnapSyncBootstrapTarget().getOrElse(BigInt(0))
          val startingBlock = stateIngest.appState.getSyncStartingBlock()
          replyTo ! SyncProtocol.Status.Syncing(
            startingBlockNumber = startingBlock,
            blocksProgress = SyncProtocol.Status.Progress(currentBlock, targetBlock),
            stateNodesProgress = None
          )
          Behaviors.same

        case PivotBootstrapFailed(reason, offBranch) =>
          ctx.log.warn(s"Pivot header bootstrap failed during initial startup: $reason")
          // B-307: the peers that follow another chain than the branch the pivot is to be on are left out of the next
          // choice of a target, which lowers it to a height the branch's peers have; for a bounded wait.
          offBranchPeers
            .missed(offBranch, System.currentTimeMillis())
            .foreach(why => ctx.log.error(PivotAnchor.requirementDroppedText(why)))
          // After a rejected header left no eligible peer, the next start chooses the target again from the peers that
          // remain: the persisted target came from the claims of peers that are now blacklisted, and resuming it would
          // ask for the same height.
          // And after every peer at the target's height was found on another chain than the branch (B-307; forge):
          // resumed, the same target would ask the same peers again, and the choice that leaves them out never run.
          if reason == PivotHeaderBootstrap.ExhaustedAfterRejection || reason == PivotHeaderBootstrap.NoPeerOnTheBranch
          then stateIngest.appState.clearSnapSyncBootstrapTarget().commit()
          bootstrapRetryCount += 1
          checkBootstrapRetryTimeout(s"bootstrap failed: $reason") match
            case Some(b) => b
            case None =>
              val delay = bootstrapRetryDelay
              ctx.log.info(s"Retrying SNAP sync start in $delay (attempt $bootstrapRetryCount)")
              timers.cancel(BootstrapCheckKey)
              timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)
              Behaviors.same

        // SNAP peer eviction runs during bootstrap to free slots for SNAP-capable peers
        case EvictNonSnapPeers =>
          evictNonSnapPeers()
          Behaviors.same

        case msg =>
          ctx.log.debug(s"Unhandled message in bootstrapping state: $msg")
          Behaviors.same
      }
      .receiveSignal { case (_, PostStop) =>
        onStop(); Behaviors.same
      }

  /** Buffer a CL-driven head hint and (optionally) react to the change.
    *
    * On post-merge chains: the hint's `headHash` becomes the SNAP pivot when `startSnapSync()` runs next. The hint's
    * `knownHeader`, when present, lets us skip the peer round-trip entirely. When absent, we route through
    * `StartRegularSyncBootstrapByHash` to fetch the header from a peer.
    *
    * On pre-merge chains (TTD = None): we still buffer for diagnostics but don't act — `startSnapSync()` ignores
    * `clPivotHint` when `!isPoSChain`.
    */
  private[snap] def handleCLPivotHint(hint: CLPivotHint): Unit =
    val isNew = !clPivotHint.exists(_.headHash == hint.headHash)
    clPivotHint = Some(hint)
    if isNew then clHintArrivedAtMs = Some(System.currentTimeMillis())
    if isNew then
      ctx.log.info(
        "[CL-PIVOT] Received CL-driven head {} (knownHeader={}, isPoSChain={})",
        com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(hint.headHash),
        hint.knownHeader.map(_.number).getOrElse("unknown"),
        isPoSChain
      )
    // Forward the CL head number to the network peer manager so it can run lagging-peer
    // eviction. Only valid when we know the actual block number (the by-hash bootstrap
    // variant skips this — `knownHeader` is None — and `NetworkPeerManagerActor` correctly
    // treats "never updated" as "pre-merge or unknown" → no-op).
    hint.knownHeader.foreach { header =>
      networkPeerManager ! com.chipprbots.ethereum.network.NetworkPeerManagerActor.UpdateClHeadCmd(header.number.value)
    }
    // Reactive starts: if we're already at idle and a hint arrives during operator-driven
    // startup, the `Start` handler will pick this up. We don't auto-start here because
    // SyncController's startSnapSync() drives the lifecycle.

  /** Calculate exponential backoff delay for bootstrap retries. Backoff: 2s → 4s → 8s → 16s → 32s → 60s cap.
    */
  private[snap] def bootstrapRetryDelay: FiniteDuration =
    val exponent = math.min(bootstrapRetryCount, 5)
    val delaySeconds = BootstrapRetryBaseDelay.toSeconds * math.pow(2, exponent).toLong
    math.min(delaySeconds, BootstrapRetryMaxDelay.toSeconds).seconds

  /** Check if bootstrap retry has exceeded the maximum count. If so, enter dormant mode and yield `Some(<dormant
    * behavior>)` for the caller to `break` on; otherwise `None` (caller continues / stays). The dormant wake-up
    * restarts SNAP on a fresh pivot once a snap-capable peer is connected.
    */
  private[snap] def checkBootstrapRetryTimeout(context: String): Option[Behavior[Command]] =
    if bootstrapRetryCount >= MaxBootstrapRetries then
      Some(enterDormantMode(s"no peers found after $bootstrapRetryCount bootstrap retries ($context)"))
    else
      if bootstrapRetryCount > 0 && bootstrapRetryCount % 5 == 0 then
        ctx.log.info(
          s"Bootstrap retry diagnostics ($context): " +
            s"attempt=$bootstrapRetryCount/$MaxBootstrapRetries, " +
            s"handshakedPeers=${handshakedPeers.size}, " +
            s"snapCapable=${handshakedPeers.values.count(_.peerInfo.remoteStatus.supportsSnap)}"
        )
      None

  /** The give-up of the wait for a peer to choose a pivot from (no SNAP peer with a height): into dormancy, as
    * [[checkBootstrapRetryTimeout]], unless there is nothing to sync from at all ([[nothingToSnapFrom]]). Then SNAP
    * hands the node to regular sync on the chain it holds (B-656): with no peer, or only peers no further on than this
    * node (a private chain, two fresh nodes of a private net), SNAP waited for good, its status said syncing, and the
    * node never mined nor gave `eth_getWork`; a block mined meanwhile had no importer. core-geth starts no download
    * then (`eth/sync.go` `nextSyncOp`: no peer with more total difficulty) and mines on its genesis. Regular sync with
    * no peer ahead says it is not syncing, so the built-in miner and `eth_getWork` run, and the blocks mined are
    * imported.
    */
  private[snap] def giveUpWaitingForPeers(context: String): Option[Behavior[Command]] =
    if bootstrapRetryCount >= MaxBootstrapRetries && nothingToSnapFrom() then Some(standDownToRegularSync(context))
    else checkBootstrapRetryTimeout(context)

  /** Whether SNAP has nothing to do on this node (B-656): a proof-of-work chain; SNAP holds nothing here (no pivot
    * committed or saved, accounts not complete, no header bootstrap target) and was not started to get past a stuck
    * regular sync (no pivot floor), for a branch (no branch requirement), or toward a bootstrap checkpoint, all of
    * which say the chain is further on than this node; the node holds its head block and the head's state, so regular
    * sync can build on it; and no handshaked peer is ahead of the head, by block or by total difficulty
    * ([[PivotSelector.noPeerAhead]]). Any peer ahead, snap-capable or not, keeps SNAP waiting as before.
    */
  private[snap] def nothingToSnapFrom(): Boolean =
    val appState = stateIngest.appState
    val reader = stateIngest.chainReader
    val snapHoldsNothing =
      pivotBlock.isEmpty && appState.getSnapSyncPivotBlock().isEmpty && !accountsComplete &&
        !appState.isSnapSyncAccountsComplete() && appState.getSnapSyncBootstrapTarget().isEmpty
    val chainNotKnownFurther =
      minPivotHint <= 0 && appState.getBootstrapPivotBlock() <= 0 &&
        scala.util.Try(appState.getPivotOnBranch()).toOption.flatten.isEmpty
    !isPoSChain && snapHoldsNothing && chainNotKnownFurther &&
    reader.getBestBlock.exists { head =>
      reader.holdsStateOf(head.header) &&
      PivotSelector.noPeerAhead(
        handshakedPeers.values.map(_.peerInfo),
        head.header.number.value,
        reader.getChainWeightByHash(head.header.hash)
      )
    }

  private def standDownToRegularSync(context: String): Behavior[Command] =
    val head = stateIngest.appState.getBestBlockNumber()
    ctx.log.warn(
      s"[SNAP] Nothing to sync from after $bootstrapRetryCount pivot attempts ($context): no peer is ahead of this " +
        s"node's head (block $head, ${handshakedPeers.size} peer(s) connected) and SNAP holds nothing here. Handing " +
        "over to regular sync on the chain this node holds: it mines and gives work, and it follows any peer that " +
        "comes with a heavier chain by importing blocks (B-656). For SNAP on a network whose peers are slow to come, " +
        "set a bootstrap checkpoint (sync.bootstrap-checkpoints)."
    )
    timers.cancel(BootstrapCheckKey)
    syncController ! Done
    bootstrapping()

  def currentNetworkBestFromSnapPeers(): Option[BigInt] =
    val bootstrapPivotBlock = stateIngest.appState.getBootstrapPivotBlock()
    // Peers whose STATUS hasn't arrived yet have maxBlockNumber=0 — exclude them, otherwise
    // a fresh-startup race returns Some(0) and the caller commits to a genesis pivot before
    // any real peer height is known.
    peersToDownloadFrom.values.toList
      // B-320 (forge): a peer on another fork is no measure of this chain's head, as its two siblings say
      .filter(p => p.peerInfo.remoteStatus.supportsSnap && p.peerInfo.forkAccepted)
      .filter(_.peerInfo.maxBlockNumber > 0)
      .filter(p => bootstrapPivotBlock == 0 || p.peerInfo.maxBlockNumber >= bootstrapPivotBlock)
      // B-310 (forge): a peer on another chain than the branch the pivot is to be on is no measure of the branch's
      // head, for a refresh's target, a resume's drift or a roll's window
      .filter(p => !offBranchPeers.holds(p.peer.id, System.currentTimeMillis()))
      .sortBy(_.peerInfo.maxBlockNumber)(using bigIntReverseOrdering)
      .headOption
      .map(_.peerInfo.maxBlockNumber)

  /** Update best block info and chain weight so ETH status handshake advertises the correct forkId.
    *
    * Without this, getBestBlockNumber() returns 0 (genesis) during SNAP sync, causing peers to reject us with
    * incompatible forkId (e.g. Frontier vs Spiral). This stores the pivot header, chain weight, and best block info so
    * that createStatusMsg() in EthNodeStatus68ExchangeState can build a valid status message referencing the pivot.
    */
  def updateBestBlockForPivot(
      header: BlockHeader,
      pivotBlockNumber: BigInt
  ): Unit =
    val pivotHash = header.hash
    // Priority:
    //   (0) A chain that was PoS from genesis (Platåberget): the genesis weight, exact at every height (#1654). The
    //       rest of this cascade would store the block-number proxy there.
    //   (1) Real cumulative TD already in DB (ChainDownloader has backfilled it) — never overwrite.
    //   (2) Peer-interpolated TD from a connected ETH68 peer — accurate to <0.0005% for typical gaps.
    //       The old ETH68_BOOTSTRAP approach stored the peer's tip TD directly, inflating every
    //       subsequent block by (peerHead − pivot) × avgDifficulty. Interpolation avoids that by
    //       scaling to the pivot height. A post-merge pivot takes the peer's TD unscaled (#1654).
    //   (3) Block-number proxy — last resort when no ETH68 peers are connected yet (very early startup).
    val reader = stateIngest.chainReader
    val (estimatedTotalDifficulty, tdSource) =
      HeadChainWeight
        .posFromGenesisWeight(terminalTotalDifficulty, reader)
        .map(w => (w.totalDifficulty.value, "GENESIS_WEIGHT"))
        .orElse(reader.getChainWeightByHash(pivotHash).map(cw => (cw.totalDifficulty.value, "REAL_PIVOT_TD")))
        .orElse(calibratePivotTD(header).map(td => (td, "PEER_INTERPOLATED_TD")))
        .getOrElse {
          val genesisTD: BigInt = stateIngest.chainReader
            .getChainWeightByHash(stateIngest.chainReader.genesisHeader.hash)
            .map(_.totalDifficulty.value)
            .getOrElse(stateIngest.chainReader.genesisHeader.difficulty.value)
          val proxy: BigInt =
            if pivotBlockNumber == BigInt(0) then header.difficulty.value else pivotBlockNumber.max(genesisTD)
          (proxy, "BLOCK_NUMBER_PROXY")
        }
    // #1434: one batch, so a crash cannot leave the best block on the previous pivot while the new pivot's header is
    // stored: startup routing compares SNAP's saved pivot with the best block. Under the head's lock (B-511): a
    // consensus client's fork choice may come while SNAP runs, and this writes the best block and an index entry; one
    // write, so the hold is short.
    com.chipprbots.ethereum.domain.CanonicalHeadLock.held(s"SNAP's best block for its pivot $pivotBlockNumber") {
      stateIngest.chainWriter
        .storeBlockHeader(header)
        .and(
          stateIngest.chainWriter
            .storeChainWeight(pivotHash, ChainWeight.totalDifficultyOnly(estimatedTotalDifficulty))
        )
        .and(
          stateIngest.appState
            .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(pivotHash.value, pivotBlockNumber))
        )
        .commit()
    }
    ctx.log.info(
      s"Updated best block for ETH status: block=$pivotBlockNumber, hash=${pivotHash.value.toHex.take(16)}..., " +
        s"estimatedTD=$estimatedTotalDifficulty (source=$tdSource)"
    )

  /** A `commonSyncingArms` arm lifted into a class member (spec 016 restructure, CQ-SNAP-016-18/19), body unchanged:
    * `RetryBootstrapAtBlock`, the backtracked pivot-header bootstrap retry armed by `PivotBootstrapFailed`.
    * `commonSyncingArms` delegates to it at the arm's original position, so the arm order is unchanged.
    */
  private[snap] lazy val retryBootstrapAtBlockArms: PartialFunction[Command, Behavior[Command]] = {
    case RetryBootstrapAtBlock(blockNumber) if isPoSChain =>
      // Post-merge: no pivot by number (the refresh failure arm no longer arms this there). Refresh from the CL head.
      ctx.log.info(
        s"Not retrying the pivot bootstrap at block $blockNumber: refreshing the pivot from the CL head instead"
      )
      ctx.self ! RetryPivotRefresh
      Behaviors.same
    case RetryBootstrapAtBlock(blockNumber) =>
      if currentPhase == AccountRangeSync || currentPhase == ByteCodeAndStorageSync || currentPhase == StateHealing
      then
        ctx.log.info(s"Retrying bootstrap at backtracked block $blockNumber...")
        stateIngest.chainReader.getBlockHeaderByNumber(blockNumber) match
          case Some(header) =>
            completePivotRefreshWithStateRoot(blockNumber, header, "backtracked pivot (local header)")
          case None =>
            chainDownloader.tell(ChainDownloader.Pause)
            pendingPivotRefresh = Some((blockNumber, "backtracked pivot"))
            syncController ! StartRegularSyncBootstrap(blockNumber)
            resetStagnationClocks(StagnationWatchdog.ResetReason.BootstrapRetryAtBlock)
      else ctx.log.info(s"Skipping backtracked bootstrap — phase=$currentPhase no longer needs it")
      Behaviors.same
  }

  /** `startSnapSync`, step 2 (spec 016 restructure, CQ-SNAP-016-22): resume an interrupted header bootstrap (and break
    * out with `bootstrapping()`), or clear a target that was already reached and fall through. Extracted verbatim.
    */
  private[snap] def resumeInterruptedBootstrap()(using scala.util.boundary.Label[Behavior[Command]]): Unit =
    import scala.util.boundary.break
    // Check if there's an interrupted bootstrap to resume
    stateIngest.appState.getSnapSyncBootstrapTarget() match
      case Some(bootstrapTarget) =>
        val bestBlockNumber = stateIngest.appState.getBestBlockNumber()

        // Header-only bootstrap may not advance bestBlockNumber; allow resume if pivot header exists.
        val hasPivotHeader = stateIngest.chainReader.getBlockHeaderByNumber(bootstrapTarget).isDefined

        // Post-merge, a target by number (written by an older build) is not resumed either: the pivot is taken from the
        // CL head below.
        if isPoSChain || bestBlockNumber >= bootstrapTarget || hasPivotHeader then
          // Bootstrap already complete - clear the target and proceed with SNAP sync
          if isPoSChain then
            ctx.log.info(
              s"Not resuming the pivot bootstrap to block $bootstrapTarget: the pivot comes from the CL head"
            )
          else ctx.log.info(s"Bootstrap target $bootstrapTarget already reached (current block: $bestBlockNumber)")
          stateIngest.appState.clearSnapSyncBootstrapTarget().commit()
          // Continue to normal SNAP sync logic below
        else
          // Resume interrupted bootstrap
          ctx.log.info(s"Resuming interrupted bootstrap: current block $bestBlockNumber / target $bootstrapTarget")
          syncController ! StartRegularSyncBootstrap(bootstrapTarget)
          break(bootstrapping())
      case None =>
      // No bootstrap in progress - continue with normal logic

  /** `startSnapSync`, step 3 (spec 016 restructure, CQ-SNAP-016-22): pivot selection. The CL-wait gate and the CL-hint
    * pivot on post-merge chains, then the network / local / genesis pivot, each ending in a `break` with the next
    * behaviour (account sync, a header bootstrap, a retry, regular sync or dormancy). Extracted verbatim; spec 016 M8c
    * moves it into `PivotSelector`.
    */
  private[snap] def selectPivotAndStart()(using scala.util.boundary.Label[Behavior[Command]]): Unit =
    import scala.util.boundary.break
    // CL-wait gate (post-merge chains only). When TTD is configured but no CL hint has arrived yet, wait for the consensus
    // layer's engine_forkchoiceUpdated: the pivot is taken from the CL's head hash only, never from a block number the
    // peers name. `engine-api-required = false` used to fall back to the peers' best block after `cl-wait-timeout`; that
    // fallback is not taken on these chains, and the setting is ignored with a warning once the timeout has passed. We
    // must NOT walk into TD-based selection here either: TD is frozen at TTD on post-merge chains. Closes #1207.
    if isPoSChain && clPivotHint.isEmpty then
      val firstAttemptMs =
        clHintArrivedAtMs.getOrElse {
          // Reuse the same timestamp pattern as the hint to keep the wait window stable
          // across retry calls. We initialise on the first wait attempt.
          val now = System.currentTimeMillis()
          if clHintArrivedAtMs.isEmpty then clHintArrivedAtMs = Some(now)
          now
        }
      val waitedMs = System.currentTimeMillis() - firstAttemptMs
      if !syncConfig.engineApiRequired && waitedMs >= syncConfig.clWaitTimeout.toMillis && !peerPivotFallbackRefused
      then
        peerPivotFallbackRefused = true
        ctx.log.warn(
          s"[CL-PIVOT] cl-wait-timeout elapsed (${syncConfig.clWaitTimeout}) with engine-api-required = false, which is " +
            "ignored on chains with a terminal total difficulty: the SNAP pivot is taken from the consensus layer's " +
            "head only. Still waiting for engine_forkchoiceUpdated."
        )
      if bootstrapRetryCount % 10 == 0 then
        ctx.log.info(
          s"[CL-PIVOT] Post-merge chain (TTD configured), waiting for engine_forkchoiceUpdated " +
            s"from CL (engineApiRequired=${syncConfig.engineApiRequired}, waited=${waitedMs / 1000}s)"
        )
      bootstrapRetryCount += 1
      val delay = 5.seconds
      timers.cancel(BootstrapCheckKey)
      timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)
      break(bootstrapping())

    // CL-driven pivot path (post-merge chains only). When the consensus layer has pushed a
    // forkchoiceUpdated, prefer its head over TD-based peer selection. TD on post-merge
    // chains is frozen at TerminalTotalDifficulty so peer-best-by-TD is unreliable. This
    // is geth's "BeaconSync" pattern, plumbed via SyncController's BeaconHead listener.
    // Closes #1207.
    if isPoSChain && clPivotHint.isDefined then
      val hint = clPivotHint.get
      // The header stored under the CL's head hash is that head (headers are stored by their hash), but its fields must
      // still have its fork's layout and pass the post-merge header rules before its state root is used.
      val knownHeaderGate = hint.knownHeader.map(headerChainCheck.validateHeaderOnly)
      hint.knownHeader match
        case Some(header) if knownHeaderGate.exists(_.isLeft) =>
          val err = knownHeaderGate.flatMap(_.left.toOption)
          ctx.log.error(
            s"${HeaderChainCheck.LogTag} SNAP pivot from the CL head ${header.idTag} failed the post-merge header " +
              s"checks (${err.getOrElse("?")}); not committing it, retrying in 5s"
          )
          SNAPSyncMetrics.incrementHeaderRejected(
            err.map(HeaderChainCheck.rejectionReason).getOrElse("?"),
            HeaderChainCheck.Phase.PivotGate
          )
          bootstrapRetryCount += 1
          timers.cancel(BootstrapCheckKey)
          timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, 5.seconds)
          break(bootstrapping())

        case Some(header) =>
          ctx.log.info("=" * 80)
          ctx.log.info("🛰  SNAP pivot from CL forkchoiceUpdated")
          ctx.log.info("=" * 80)
          ctx.log.info(
            s"CL head: ${header.number} (${com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(header.hash.value)})"
          )
          ctx.log.info(s"State root: ${header.stateRoot.value.toHex.take(16)}...")
          ctx.log.info(s"Beginning fast state sync with ${snapSyncConfig.accountConcurrency} concurrent workers")
          ctx.log.info("=" * 80)

          pivotBlock = Some(header.number.value)
          stateRoot = Some(header.stateRoot)
          PivotAnchor.committed(stateIngest, header.number.value, header).commit()
          updateBestBlockForPivot(header, header.number.value)

          SNAPSyncMetrics.setPivotBlockNumber(header.number.value)
          bootstrapRetryCount = 0

          currentPhase = AccountRangeSync
          startAccountRangeSync(header.stateRoot)
          break(syncing())

        case None =>
          // CL gave us a head hash but we don't have its header yet. Route through
          // SyncController to fetch by hash (PivotHeaderBootstrap by-hash mode). The
          // by-hash bootstrap reply re-enters via `BootstrapComplete(Some(header))`,
          // and `bootstrapping`'s pivot-staleness check will allow it through (the CL
          // head is by definition the freshest possible target).
          ctx.log.info(
            s"[CL-PIVOT] Head ${com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(hint.headHash)} known by hash only — requesting by-hash bootstrap"
          )
          syncController ! StartRegularSyncBootstrapByHash(hint.headHash)
          break(bootstrapping())

    // Get local and network state for pivot selection
    val localBestBlock = stateIngest.appState.getBestBlockNumber()

    // If bootstrap checkpoints are configured, we should not start SNAP from a peer that is behind
    // the highest trusted checkpoint. SNAP servers only guarantee serving very recent state; picking
    // an ancient pivot (e.g. millions of blocks behind the network head) will cause peers to emit
    // empty/no-proof AccountRange responses.
    val bootstrapPivotBlock = stateIngest.appState.getBootstrapPivotBlock()

    // Query SNAP-capable peers to find the highest block in the network.
    // SNAP must NOT start until we have a SNAP-capable peer that is at/above the bootstrap pivot
    // (when configured). Falling back to non-SNAP peers here would select an unreachable state root.
    // Peers whose STATUS hasn't arrived yet have maxBlockNumber=0 — exclude them, otherwise a
    // fresh-startup race counts them as "network best=0" → pivot=-64 → genesis fallback.
    val snapPeersForPivot =
      peersToDownloadFrom.values.toList
        .filter(p => p.peerInfo.remoteStatus.supportsSnap && p.peerInfo.forkAccepted)
        .filter(_.peerInfo.maxBlockNumber > 0)
        .filter(p => bootstrapPivotBlock == 0 || p.peerInfo.maxBlockNumber >= bootstrapPivotBlock)
        .filter(p => !offBranchPeers.holds(p.peer.id, System.currentTimeMillis()))

    val networkBestBlockOpt =
      snapPeersForPivot
        .sortBy(_.peerInfo.maxBlockNumber)(using bigIntReverseOrdering)
        .headOption
        .map(_.peerInfo.maxBlockNumber)

    // Diagnostics: show what heights we can actually see from connected peers.
    // If this list tops out near the Core-Geth "start height", it means we simply don't have any peer
    // advertising the real network head yet (or those peers are excluded/blacklisted/disconnected).
    val topPeerHeights =
      peersToDownloadFrom.values.toList
        .sortBy(_.peerInfo.maxBlockNumber)(using bigIntReverseOrdering)
        .take(5)
        .map(p => s"${p.peer.remoteAddress}=${p.peerInfo.maxBlockNumber}")
        .mkString(", ")
    ctx.log.info(
      s"SNAP pivot selection: bootstrapPivot=$bootstrapPivotBlock, visible peer heights (top 5) = [$topPeerHeights]"
    )

    // Core-geth approach: Calculate pivot from network height
    // pivot = networkHeight - pivotBlockOffset (e.g., 23M - 64 = ~23M)
    val (baseBlockForPivot, pivotSelectionSource) = networkBestBlockOpt match
      case Some(networkBestBlock) =>
        if networkBestBlock <= localBestBlock + snapSyncConfig.pivotBlockOffset then
          ctx.log.warn(
            s"Network best block ($networkBestBlock) is not significantly ahead of local ($localBestBlock)"
          )
          ctx.log.warn("This may indicate limited peer connectivity or already synced state")
        // Always use network block when available, regardless of gap size
        // This ensures we sync to the actual chain tip, not just our local view
        // Reset bootstrap retry state since we have peers
        bootstrapRetryCount = 0
        (networkBestBlock, NetworkPivot)
      case None =>
        // No peers available yet - fall back to local best block
        ctx.log.warn("No peers available for pivot selection, using local best block")
        ctx.log.warn("SNAP sync may select a suboptimal pivot - will retry if peers become available")
        (localBestBlock, LocalPivot)

    val rawPivot = baseBlockForPivot - snapSyncConfig.pivotBlockOffset
    val pivotBlockNumber = rawPivot.max(minPivotHint)
    // Only a real hint raises the pivot. With none (0) the max merely floors a negative raw pivot on a fresh datadir
    // that has no peer heights yet, which is not a stuck regular sync and needs no warning.
    if minPivotHint > 0 && pivotBlockNumber > rawPivot then
      ctx.log.warn(
        s"SNAP pivot raised from $rawPivot to $pivotBlockNumber to satisfy MinPivotBlock constraint " +
          s"(regular sync was stuck near that block)"
      )

    ctx.log.info(
      s"SNAP pivot selection: localBest=$localBestBlock, networkBest=${networkBestBlockOpt.getOrElse("none")}, " +
        s"base=$baseBlockForPivot (source=${pivotSelectionSource.name}), offset=${snapSyncConfig.pivotBlockOffset}, " +
        s"pivot=$pivotBlockNumber"
    )

    // Core-geth behavior: If chain height <= pivot offset, use genesis as pivot
    // This allows SNAP sync to start immediately from any height
    if baseBlockForPivot <= snapSyncConfig.pivotBlockOffset then
      // IMPORTANT: Only apply the "start from genesis" behavior when we actually know
      // the network height (i.e., we have peers). If we have no peers, the network height
      // is unknown and treating it as 0 will cause us to request SNAP data for the genesis
      // state root, which most peers won't serve.
      pivotSelectionSource match
        case CLDrivenPivot =>
          // Unreachable: CLDrivenPivot returns earlier in startSnapSync. Defensive no-op.
          ctx.log.warn("Unexpected CLDrivenPivot reaching TD-based pivot path; ignoring")
          break(bootstrapping())
        case LocalPivot =>
          bootstrapRetryCount += 1
          giveUpWaitingForPeers("no peers, network height unknown") match
            case Some(b) => break(b); case None =>
          val delay = bootstrapRetryDelay
          ctx.log.warn(
            s"No peers available yet; network height is unknown. Retrying in $delay (attempt $bootstrapRetryCount)"
          )

          timers.cancel(BootstrapCheckKey)
          timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)
          break(bootstrapping())

        case NetworkPivot =>
          // Guard: if ALL snap peers have maxBlockNumber=0, heights haven't been populated yet.
          // ETH/63-68 peers initialize to 0 and only update on BlockHeaders/NewBlockHashes.
          // ETH/69 peers may also show 0 if the remote peer is also initializing.
          // Treat this as "heights unknown" — retry rather than committing to genesis.
          // go-ethereum: findBestPeer() requires bestPeer.head > 0 before pivot selection.
          if snapPeersForPivot.forall(_.peerInfo.maxBlockNumber == 0) then
            bootstrapRetryCount += 1
            checkBootstrapRetryTimeout("snap peers present but all heights unknown") match
              case Some(b) => break(b); case None =>
            val delay = 2.seconds
            ctx.log.info(
              s"[SNAP] ${snapPeersForPivot.size} snap peer(s) connected but all heights unknown — " +
                s"waiting for ETH status exchange. Retrying in $delay (attempt $bootstrapRetryCount)."
            )
            timers.cancel(BootstrapCheckKey)
            timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)
            break(bootstrapping())
        // else: ETH/69 peers genuinely confirmed low network height — proceed to genesis sync

      ctx.log.info("=" * 80)
      ctx.log.info("🚀 SNAP Sync Starting from Genesis")
      ctx.log.info("=" * 80)
      ctx.log.info(s"Network height: $baseBlockForPivot blocks")
      ctx.log.info(s"Height below minimum threshold (${snapSyncConfig.pivotBlockOffset} blocks)")
      ctx.log.info(s"Using genesis (block 0) as pivot for early chain bootstrap")
      ctx.log.info("SNAP sync will effectively perform full sync for initial blocks")
      ctx.log.info("=" * 80)

      // Use genesis block as pivot (like core-geth does)
      stateIngest.chainReader.getBlockHeaderByNumber(0) match
        case Some(genesisHeader) =>
          pivotBlock = Some(BigInt(0))
          stateRoot = Some(genesisHeader.stateRoot)
          PivotAnchor.committed(stateIngest, 0, genesisHeader).commit()
          updateBestBlockForPivot(genesisHeader, BigInt(0))

          SNAPSyncMetrics.setPivotBlockNumber(0)

          // Reset bootstrap retry state
          bootstrapRetryCount = 0

          // Start account range sync with genesis state root
          currentPhase = AccountRangeSync
          startAccountRangeSync(genesisHeader.stateRoot)
          break(syncing())

        case None =>
          ctx.log.error("Genesis block header not available - cannot start SNAP sync")
          break(enterDormantMode("genesis block header not available"))

    // With network-based pivot and 64-block offset, pivotBlockNumber should always be > 0
    // The genesis special case (above) handles when baseBlockForPivot <= 64
    // This remaining code handles the normal case where we have a valid pivot > localBestBlock

    if pivotBlockNumber <= localBestBlock then
      // Sanity check: pivot must be ahead of local state
      ctx.log.warn("=" * 80)
      ctx.log.warn("⚠️  SNAP Sync Pivot Issue Detected")
      ctx.log.warn("=" * 80)
      ctx.log.warn(s"Calculated pivot ($pivotBlockNumber) is not ahead of local state ($localBestBlock)")
      ctx.log.warn(
        s"Pivot source: ${pivotSelectionSource.name}, base block: $baseBlockForPivot, offset: ${snapSyncConfig.pivotBlockOffset}"
      )

      // LocalPivot is only used when no peers are available (see match expression above)
      // This check determines whether to retry for peers or transition to regular sync
      pivotSelectionSource match
        case CLDrivenPivot =>
          // Unreachable: CLDrivenPivot returns earlier in startSnapSync. Defensive no-op.
          ctx.log.warn("Unexpected CLDrivenPivot in TD-based pivot-staleness check; ignoring")
          break(bootstrapping())
        case LocalPivot =>
          // No peers available - schedule retry with backoff
          bootstrapRetryCount += 1
          giveUpWaitingForPeers("no peers for pivot selection") match
            case Some(b) => break(b); case None =>
          val delay = bootstrapRetryDelay
          ctx.log.warn(s"No peers available for pivot selection. Retrying in $delay (attempt $bootstrapRetryCount)")

          timers.cancel(BootstrapCheckKey)
          timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)
          break(bootstrapping())

        case NetworkPivot =>
          // Pivot is at or behind local state - this means we're already synced or very close
          // Fall back to regular sync to catch up the remaining blocks
          ctx.log.warn("Pivot block is not ahead of local state - likely already synced")
          ctx.log.warn("Transitioning to regular sync for final block catch-up")
          syncController ! Done // Signal completion, which will transition to regular sync
          break(bootstrapping())
    else
      // Pivot is valid and ahead of local state

      // Even if we have a local header for this block number, fetch the pivot header from the network
      // to avoid starting SNAP from a stale/reorged or otherwise non-canonical header.
      // This is a header-only bootstrap.
      pivotSelectionSource match
        case CLDrivenPivot =>
          // Unreachable: CLDrivenPivot returns earlier in startSnapSync. Defensive no-op.
          ctx.log.warn("Unexpected CLDrivenPivot in TD pivot-bootstrap branch; ignoring")
          break(bootstrapping())
        case NetworkPivot =>
          ctx.log.info(s"Fetching pivot header from network for block $pivotBlockNumber before starting SNAP")
          stateIngest.appState.putSnapSyncBootstrapTarget(pivotBlockNumber).commit()
          syncController ! StartRegularSyncBootstrap(pivotBlockNumber)
          break(bootstrapping())
        case LocalPivot =>
        // Fall through to local-header availability checks below

      // Check if we have the pivot block header locally
      stateIngest.chainReader.getBlockHeaderByNumber(pivotBlockNumber) match
        case Some(header) =>
          // Pivot header is available - proceed with SNAP sync
          pivotBlock = Some(pivotBlockNumber)
          stateRoot = Some(header.stateRoot)
          PivotAnchor.committed(stateIngest, pivotBlockNumber, header).commit()
          updateBestBlockForPivot(header, pivotBlockNumber)

          // Update metrics - pivot block
          SNAPSyncMetrics.setPivotBlockNumber(pivotBlockNumber)

          // Reset bootstrap retry state
          bootstrapRetryCount = 0

          ctx.log.info(s"Local pivot header available for block $pivotBlockNumber, starting SNAP sync")

          // Start account range sync
          currentPhase = AccountRangeSync
          startAccountRangeSync(header.stateRoot)
          break(syncing())

        case None =>
          // Pivot block header not available locally
          // This happens when we select a pivot based on network best block
          // but haven't synced that far yet

          pivotSelectionSource match
            case CLDrivenPivot =>
              // Unreachable: CLDrivenPivot returns earlier in startSnapSync. Defensive no-op.
              ctx.log.warn("Unexpected CLDrivenPivot in pivot-header-fetch branch; ignoring")
              break(bootstrapping())
            case NetworkPivot =>
              // We selected a network-based pivot but don't have the header yet
              // Need to bootstrap/sync to get closer to the pivot
              val targetForBootstrap = pivotBlockNumber

              ctx.log.info("=" * 80)
              ctx.log.info("🔄 SNAP Sync Pivot Header Not Available")
              ctx.log.info("=" * 80)
              ctx.log.info(s"Selected pivot: $pivotBlockNumber (based on network best block)")
              ctx.log.info(s"Local best block: $localBestBlock")
              ctx.log.info(s"Gap: ${pivotBlockNumber - localBestBlock} blocks")
              ctx.log.info("Need to sync headers/blocks to reach pivot point")
              ctx.log.info(s"Continuing regular sync to block $targetForBootstrap")
              ctx.log.info("Will automatically transition to SNAP sync once pivot is reached")
              ctx.log.info("=" * 80)

              // Store the bootstrap target
              stateIngest.appState.putSnapSyncBootstrapTarget(targetForBootstrap).commit()

              // Request regular sync to continue to the pivot point
              syncController ! StartRegularSyncBootstrap(targetForBootstrap)
              break(bootstrapping())

            case LocalPivot =>
              // Local pivot selected but header still not available
              bootstrapRetryCount += 1
              checkBootstrapRetryTimeout("pivot header not available") match
                case Some(b) => break(b); case None =>
              val delay = bootstrapRetryDelay
              if bootstrapRetryCount == 1 then ctx.log.info("Waiting for pivot block header to become available...")
              ctx.log.info(
                s"   Pivot block $pivotBlockNumber not ready yet (attempt $bootstrapRetryCount), retrying in $delay"
              )

              // Schedule a retry and store the cancellable for proper cleanup
              timers.cancel(BootstrapCheckKey)
              timers.startSingleTimer(BootstrapCheckKey, RetrySnapSyncStart, delay)

              break(bootstrapping())

private[snap] object PivotSelector:

  /** Whether no peer is ahead of this node's head (B-656): none claims a higher block, and none whose total difficulty
    * is known (above zero) is heavier than the head. A head with no stored weight is judged by blocks alone.
    *
    * @param peers
    *   every handshaked peer, whatever its capabilities: a peer ahead that serves no snap is still a chain to follow
    */
  def noPeerAhead(peers: Iterable[PeerInfo], headNumber: BigInt, headWeight: Option[ChainWeight]): Boolean =
    peers.forall(info => !com.chipprbots.ethereum.blockchain.sync.PeerAhead.of(info, headNumber, headWeight))
