package com.chipprbots.ethereum.blockchain.sync.snap.controller

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.HeadChainWeight
import com.chipprbots.ethereum.blockchain.sync.StoredBodyCheck
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.snap.ChainDownloader
import com.chipprbots.ethereum.blockchain.sync.snap.HeaderChainCheck
import com.chipprbots.ethereum.blockchain.sync.snap.PathToHashExporter
import com.chipprbots.ethereum.blockchain.sync.snap.PivotAnchor
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.SyncPhase.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTaskFileCleanup
import com.chipprbots.ethereum.db.storage.AncestorWindow
import com.chipprbots.ethereum.db.storage.PathHandoffSample
import com.chipprbots.ethereum.db.storage.RefCountTrust
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.db.storage.history.HistoryIntent
import com.chipprbots.ethereum.db.storage.history.PivotCutoff
import com.chipprbots.ethereum.db.storage.pathstate.SyncHandoff
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

private[snap] trait SnapFinalizationState:
  var chainDownloadComplete: Boolean
  var headerHold: Option[ByteString]
  var pathPublish: Option[(BigInt, ByteString)]
  var coordinatorGeneration: Long
  def healedCodeHashes: mutable.LinkedHashSet[ByteString]
  def chainDownloaderReplyAdapter: TypedActorRef[ChainDownloader.Done.type]

  /** Where the answer to this sync's history intent comes ([[SNAPSyncController.HistoryCutoffRecorded]]). */
  def historyIntentAdapter: TypedActorRef[HistoryIntent.Recorded]

  /** The configured terminal total difficulty (None on ETC, Mordor), for [[HeadChainWeight.posFromGenesisWeight]]. */
  def terminalTotalDifficulty: Option[BigInt]

  /** The check the header download applies to each header it stores (HeaderChainCheck.forChain). */
  def headerChainCheck: HeaderChainCheck

  /** The node's shared sync blacklist; the header download adds a peer whose header failed validation to it. */
  def sharedBlacklist: Blacklist

  /** How this sync ends on the unified state layout (spec 018 Track C, C5a part 5), where nothing is copied: the rows
    * it wrote are the state. `None` on the hash layout, where the state is published to the hash store or was written
    * there.
    */
  def handoff: Option[SyncHandoff]

/** Whether each recovery is complete at a hand-off, and what that was decided on. */
final private[snap] case class RecoveryFlags(
    bytecodeComplete: Boolean,
    storageComplete: Boolean,
    accountsExcluded: Boolean,
    codeExcluded: Boolean,
    codeScanOwed: Option[String]
)

private[snap] object SnapFinalization:

  /** The sources of a pivot's weight that are exact ([[HeadChainWeight.classify]]): the stored weight, and the parent's
    * plus the pivot's difficulty. Every other is an estimate.
    */
  val ExactWeights: Set[String] = Set("REAL_DB_TD", "DERIVED_FROM_PARENT")

  /** The log tag of the requirement that the sync after an escalation take its pivot on the refused branch (B-307). */
  val PivotOnBranchTag: String = PivotAnchor.PivotOnBranchTag

  def pivotRequirementDropped(why: String): String = PivotAnchor.requirementDroppedText(why)

  /** How many syncs may find another chain at the branch's height before the requirement is dropped. */
  val PivotOnBranchAttempts: Int = com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch.MaxAttempts

  /** How often the header download is started again for a window that does not fill, before the sync is given up. */
  val WindowHoldRestarts: Int = 3

  /** How many hold ticks a re-SNAP's history intent is sent again unanswered before the sync writes it itself (spec 018
    * C9 d1a): the wait for the acknowledgement is bounded, so a route that lost it never holds the hand-off for ever.
    */
  val IntentTicks: Int = 3

  /** While a live chain downloader leaves the intent unanswered, the ERROR that says so comes once in this many ticks.
    */
  val IntentErrorEveryTicks: Int = 30

  /** How the sync answers an intent it wrote itself, with no chain downloader alive. */
  val IntentWriter: String = "snap-sync"

private[snap] trait FinalizationApi:
  def completeSnapSync(): Behavior[Command]

private[snap] trait ChainDownloadStartApi:
  def startChainDownloader(): Unit

private[snap] trait ShutdownApi:
  def onStop(): Unit

/** SNAP finalization (spec 016 M4, research.md R6 "Finalization / header-hold / path-publish / backfill handoff"): the
  * completion entry (`completeSnapSync`, with the healed-code hold), the deferred-backfill header hold
  * (`enterHeaderHold`, `leaveHeaderHold`), the anchor and hand-off (`finalizeSnapSync`), the Path-scheme publish
  * (`startPathPublish`, `onPathPublishDone`), the ChainDownloader launch and release (`startChainDownloader`,
  * `launchChainDownloader`, `releaseDeferredBodiesAndReceipts`) and the terminal behaviours (`completedWithBackfill`,
  * `completed`). The core keeps the dispatch: the path-publish and header-hold guard arms of `syncing` and its
  * ChainDownloader arms call these members.
  */
private[snap] trait SnapFinalization extends FinalizationApi with ChainDownloadStartApi:
  self: SnapFinalizationState & SnapSharedState & SnapControllerEnv & CoordinatorHandles & PhaseFlags & ResumeApi &
    TaskFileSweepApi & HealedCodeApi & PeerPoolApi & ShutdownApi & SnapStopApi =>

  private var lastHeaderHoldWarnMs: Long = 0L
  // Stall watchdog for the hold: highest header cursor seen and when it last advanced.
  private var holdLastCursor: BigInt = 0
  private var holdLastAdvanceMs: Long = 0L
  // The pivot whose anchor check last came out undecided, so the hold tick logs that once per pivot.
  private var anchorUndecidedLoggedFor: Option[BigInt] = None
  // A pivot the consensus layer chose (HeaderChainCheck.trustsPinnedPivot): a rewind of the header download sent and not
  // yet reported applied (ChainDownloader.Rewound): the fork point, whether to restart SNAP once it is applied (the
  // pinned pivot diverged a second time), and the pinned hash it was for. While set the hold does not check the anchor.
  private var rewindInFlight: Option[(BigInt, Boolean, Option[ByteString])] = None
  // The pinned pivot hashes a rewind was applied for (reported by the download), in this controller's life. A rewind
  // lost to a downloader restart is not counted.
  private var rewoundForPins: Set[ByteString] = Set.empty
  // The pivot whose Path-scheme publish completed (onPathPublishDone), so the hold tick re-enters finalisation past it.
  private var pathPublishedFor: Option[BigInt] = None
  // The unified state layout: the pivot and the state root the hand-off's sample passed for. By the root, and not by
  // the pivot's number alone: the write that hands off names a root, and it must be the one that was looked at.
  private var sampledFor: Option[(BigInt, ByteString)] = None
  // The unified state layout: the pivot the hand-off is held for until the window below it is stored, what was missing
  // when it was last looked at and when that last changed, and how often the header download was restarted for it.
  private var windowHeldFor: Option[ByteString] = None
  private var windowLastMissing: String = ""
  private var windowLastChangeMs: Long = 0L
  private var windowRestarts: Int = 0
  // spec 018 C9 d1a: a re-SNAP's raise of the history cutoff, sent through the intent and not yet on disk, and the hold
  // ticks it has waited. The hand-off waits for it (historySettled).
  private var cutoffIntent: Option[(HistoryCutoff, Int)] = None
  // Whether the header hold's tick is kept for history (an intent above, or the walk below), so that every way out of
  // it ends that hold
  private var historyHeld: Boolean = false
  // A decision of history that walks far, taken off this actor's thread: what it is taken on, while it is in flight
  private var historyWalk: Option[PivotCutoff.HandOff.Key] = None
  // What the hand-off writes of history, decided once per pivot (PivotCutoff.HandOff)
  private lazy val historyHandOff = new PivotCutoff.HandOff(stateIngest.appState, stateIngest.chainReader)

  def completed(): Behavior[Command] =
    Behaviors
      .receiveMessage[Command] {
        case GetStatus(replyTo) =>
          replyTo ! SyncProtocol.Status.SyncDone
          Behaviors.same

        case GetProgress(replyTo) =>
          replyTo ! progressMonitor.currentProgress
          Behaviors.same

        case _ =>
          ctx.log.debug("SNAP sync is complete, ignoring messages")
          Behaviors.same
      }
      .receiveSignal { case (_, PostStop) =>
        onStop(); Behaviors.same
      }

  /** State sync + healing + validation finished — anchor the pivot and hand off to regular sync immediately.
    *
    * Historical chain backfill (genesis → pivot) is decoupled: we do not block here waiting for it. Instead,
    * `finalizeSnapSync()` emits `SnapSyncFinalized(pivot)` to the parent (which starts RegularSync) and either:
    *   - emits `Done` immediately if backfill is disabled or already complete, or
    *   - keeps the controller alive in `completedWithBackfill` so it can forward `ChainDownloader.Progress` /
    *     `ChainDownloader.Done` to the parent without blocking forward sync.
    *
    * Closes #1162.
    */
  def completeSnapSync(): Behavior[Command] =
    // Diagnostic (Platåberget soak, 2026-09-27): the ONLY way to know, after the fact, which of the four
    // completeSnapSync() call sites fired and whether the in-memory pivot/root already matched the persisted
    // anchor at that moment — without this, the shipped logback.xml silenced every INFO/WARN line from this
    // actor's real runtime class (the controller's private impl class), leaving only the eventual A5 ERROR as evidence.
    ctx.log.info(
      "[SNAP-COMPLETE] phase={} pivot={} inMemoryRoot={} persistedRoot={}",
      currentPhase,
      pivotBlock.getOrElse("none"),
      stateRoot.map(_.value.toHex.take(16)).getOrElse("none"),
      stateIngest.appState.getSnapSyncStateRoot().map(_.toHex.take(16)).getOrElse("none")
    )
    // spec 022 D4, T037: no hold for bytecode here any more. A healing completion means every healed leaf's code is in
    // (the leaf waited on it); what reaches this point with code missing is a lazy hand-off, which claims no completeness:
    // `bytecodeRecoveryDone` stays unset below, and the importer fetches the code on demand meanwhile.
    pivotBlock.map(p => finalizeSnapSync(p)).getOrElse(Behaviors.same)

  /** Anchor the pivot, mark SNAP state done, and hand off to the parent. Always emits `SnapSyncFinalized(pivot)`. Emits
    * `Done` either immediately (no backfill in flight) or later from `completedWithBackfill` after
    * `ChainDownloader.Done` arrives. SNAP-only schedules are cancelled before the handoff so eviction tickers and
    * stagnation checks don't keep firing while regular sync owns the peer pool.
    */
  /** Hold finalisation for the forward header download. While held, every message except status/progress, the hold tick
    * and the downloader's reports is dropped (like the path-publish window): state is already complete here, so the
    * stagnation checks, pivot rolls, re-pegs and healing/bytecode timers that could otherwise fire (and cycle
    * `restartSnapSync`) have nothing to do and must not run. The downloader is an independent actor and keeps
    * dispatching headers; the tick re-runs finalisation, which re-reads the pivot and the cursor.
    */
  private def enterHeaderHold(pivot: BigInt, pivotHash: ByteString, cursor: BigInt): Unit =
    val now = System.currentTimeMillis()
    if headerHold.isEmpty then
      ctx.log.info(
        s"Holding SNAP finalisation at pivot $pivot until the header download reaches it (cursor=$cursor); " +
          "state sync is complete, bodies and receipts stay deferred"
      )
      timers.startTimerWithFixedDelay(
        SNAPSyncController.HeaderHoldTimerKey,
        HeaderHoldTick,
        SNAPSyncController.HeaderHoldTickInterval
      )
      if chainDownloader.isEmpty then startChainDownloader()
      chainDownloader.tell(ChainDownloader.UpdateTarget(pivot)) // no-op unless the pivot is above its target
      chainDownloader.tell(ChainDownloader.Resume) // no-op unless paused for a pivot bootstrap that no longer matters
      boostHeaderDownload()
      lastHeaderHoldWarnMs = now
      holdLastCursor = cursor
      holdLastAdvanceMs = now
    else if headerHold.exists(_ != pivotHash) then
      ctx.log.info(s"Header hold: pivot changed to $pivot (cursor=$cursor)")
      chainDownloader.tell(ChainDownloader.UpdateTarget(pivot))
    // ANY change counts as progress (a cursor briefly pulled back after a respawn is not a stall).
    if cursor != holdLastCursor then
      holdLastCursor = cursor
      holdLastAdvanceMs = now
    else if now - holdLastAdvanceMs >= snapSyncConfig.headerHoldStallTimeout.toMillis then
      // Never finalise without the headers: restart the downloader (same flags, target = pivot) and keep holding.
      ctx.log.error(
        s"SNAP finalisation hold: header cursor stuck at $cursor (pivot $pivot) for " +
          s"${(now - holdLastAdvanceMs) / 1000}s; restarting the chain downloader"
      )
      // A rewind sent to the stopped downloader may never be applied or reported: the next tick checks the anchor again.
      rewindInFlight = None
      chainDownloader.stop()
      startChainDownloader()
      boostHeaderDownload() // a respawned downloader starts at the SNAP-era budget
      holdLastAdvanceMs = now
    if now - lastHeaderHoldWarnMs >= SNAPSyncController.HeaderHoldWarnIntervalMs then
      lastHeaderHoldWarnMs = now
      // B-524: expected on a start from genesis (the state is ready before the headers reach the pivot): INFO, not WARN.
      ctx.log.info(
        s"SNAP finalisation held for the header download: cursor=$cursor pivot=$pivot gap=${pivot - cursor} " +
          s"lastKnownPeers=${peersToDownloadFrom.size} (peer events are not processed during the hold)"
      )
    headerHold = Some(pivotHash)

  /** The hold's tick: finalisation again. Past the Path-scheme publish only if it completed for this pivot: where the
    * hold comes first (a validated header chain), the publish has not run yet when the hold ends.
    */
  private[snap] def onHeaderHoldTick(pivot: BigInt): Behavior[Command] =
    finalizeSnapSync(pivot, pathPublished = pathPublishedFor.contains(pivot))

  private def leaveHeaderHold(): Unit =
    // every hold ends here, the hand-off's hold for the window below the pivot with it (the unified state layout), and
    // the hold for history: an intent still unanswered when the hand-off is given up is the next attempt's to send
    windowHeldFor = None
    windowRestarts = 0
    historyHeld = false
    cutoffIntent = None
    historyWalk = None
    if headerHold.isDefined then
      headerHold = None
      timers.cancel(SNAPSyncController.HeaderHoldTimerKey)
      ctx.log.info("Header download reached the pivot; finalising SNAP")

  /** The headers have reached the pivot, which every tick finds again from then on: the header hold ends, unless the
    * hand-off is held for the window below the pivot, whose tick it then is ([[holdForTheWindow]]).
    */
  private def headersReachedThePivot(): Unit =
    if windowHeldFor.isEmpty && !historyHeld then leaveHeaderHold()

  /** During the hold, state is complete and regular sync has not started, so every peer is free: the downloader gets
    * `chain-download-boosted-concurrent-requests` instead of the SNAP-era budget, and its dispatch tick drops from 2 s
    * to 200 ms (#1654). The slots fetch header ranges in parallel, up to `chain-download-header-window` of them
    * (`ChainDownloader.dispatchHeaderRanges`, B-522). `finalizeSnapSync` lowers the budget to
    * `chain-backfill-concurrent-requests` when it hands off.
    */
  private def boostHeaderDownload(): Unit =
    chainDownloader.tell(ChainDownloader.BoostConcurrency(snapSyncConfig.chainDownloadBoostedConcurrentRequests))

  private[snap] def finalizeSnapSync(pivot: BigInt, pathPublished: Boolean = false): Behavior[Command] =
    import scala.util.boundary, boundary.break
    boundary[Behavior[Command]] {
      // Look up the pivot header so we can store a complete "best block" anchor.
      // RegularSync's BranchResolution needs: header, body, number→hash mapping,
      // ChainWeight, and BestBlockInfo (hash + number) to accept blocks that chain
      // from the pivot.
      //
      // Where the header download validates the chain (proof of work), the pivot header is the downloaded chain's, taken
      // after the download reaches the pivot and checked against the persisted pivot (anchoredPivotHeader). The number
      // index is not consulted there: the pivot bootstrap writes it with headers nothing validated.
      val pivotHeaderOpt =
        if headerChainCheck.validatesChain then Some(anchoredPivotHeader(pivot))
        else
          if !headerChainCheck.trustsPinnedPivot then
            PivotAnchor
              .dropUnchecked(stateIngest)
              .foreach(why => ctx.log.error(SnapFinalization.pivotRequirementDropped(why)))
          stateIngest.chainReader.getBlockHeaderByNumber(pivot)
      pivotHeaderOpt match
        case Some(pivotHeader) =>
          // A5: Root match guard — snapStateRoot must equal pivotHeader.stateRoot before
          // marking sync done. Mirrors Besu SnapWorldDownloadState.saveWorldState() implicit
          // verification. If they diverge (BUG-008 class), restart SNAP rather than committing
          // a broken state. (A validated chain: anchoredPivotHeader has compared the state root and the pinned hash.)
          if !headerChainCheck.validatesChain then
            stateIngest.appState.getSnapSyncStateRoot().foreach { snapRoot =>
              if snapRoot != pivotHeader.stateRoot.value then
                ctx.log.error(
                  "SNAP finalization aborted: snapStateRoot={} != pivotHeader.stateRoot={}. " +
                    "State trie root mismatch — escalating to SyncController for SNAP restart.",
                  snapRoot.toHex,
                  pivotHeader.stateRoot.value.toHex
                )
                leaveHeaderHold() // else the hold tick would re-run this guard and re-send HealingImpossible every 2 s
                syncController ! SyncProtocol.HealingImpossible
                break(Behaviors.same)
            }

          // Path scheme only: SNAP/healing wrote the trie path-keyed, but block execution reads hash-keyed nodes.
          // Publish the completed trie to the hash-keyed store BEFORE anchoring/handing off, so the first imported
          // block can read the pivot state. The scan is long (the whole state), so it runs on a blocking-dispatcher
          // Future and this actor keeps serving status/progress queries (`syncing` serves them while `pathPublish` is set); it re-enters here with
          // `pathPublished = true` once PathPublishDone arrives. The Hash scheme (ETC off the unified layout) never enters this branch.
          // The unified state layout (spec 018 C5a part 5): nothing is published. The rows the sync wrote are the state a
          // block is executed on, so they are sampled from the pivot's root where they lie, off this thread; the
          // controller serves status and progress meanwhile, as during a publish, and `HandoffSampleDone` re-enters
          // here. Whether it has passed is asked of this pivot's root, whatever the caller says of a publish.
          if handoff.isDefined && !sampledFor.contains((pivot, pivotHeader.stateRoot.value)) then
            startHandoffSample(pivot, pivotHeader.stateRoot.value)
            break(Behaviors.same)

          if handoff.isEmpty && stateIngest.pathNodes.isDefined && !pathPublished then
            // #1555: never start the whole-state publish when the pivot root's node is stored nowhere: its verification
            // cannot pass, so escalate now instead of after 6-12 minutes of scanning. SyncController's restart then
            // heals at a newer pivot (PoS) rather than this one.
            if FinalizationPolicy.pathPivotRootAbsent(
                stateIngest.pathNodes.get,
                pivotHeader.stateRoot.value,
                getOrCreateMptStorage(pivot)
              )
            then
              ctx.log.error(
                "[PATH-PUBLISH] not publishing: pivot {} state root {} is not stored locally (Path scheme), so the " +
                  "publish could not verify it. Escalating to SyncController for SNAP restart.",
                pivot,
                pivotHeader.stateRoot.value.toHex
              )
              syncController ! SyncProtocol.HealingImpossible
              break(Behaviors.same)
            startPathPublish(pivot, pivotHeader.stateRoot.value)
            break(Behaviors.same)

          // Deferred backfill (switch on): hold until the forward header download has reached the pivot. That gives a
          // contiguous header chain through the pivot, so (a) BLOCKHASH(n) for the first 256 blocks above it, which
          // walks parentHash through stored headers (AncestorBlockHashes), is covered by construction, and (b) the
          // pivot's total difficulty below is the REAL accumulated one (REAL_DB_TD) instead of a peer interpolation
          // (calibratePivotTD scales a peer's TD by pivot/peerBlock over ETH68 peers only, falls back to the block
          // number with ETH69-only peers, and every block above the pivot inherits whatever is stored here).
          // The header cursor is written atomically with each stored header, so cursor >= pivot means contiguous.
          // (A validated chain: anchoredPivotHeader has already held for it.)
          if SNAPSyncController.chainBackfillDeferredToFinalization(snapSyncConfig) && !headerChainCheck.validatesChain
          then
            val cursor = stateIngest.appState.getBackfillBestHeader()
            if cursor < pivot then
              enterHeaderHold(pivot, pivotHeader.hash.value, cursor)
              break(Behaviors.same)
            else headersReachedThePivot()

          // spec 018 C9 d1a: a re-SNAP whose range from the history cutoff to this pivot is not held raises the cutoff
          // to P2 + 1 through the intent first, and hands off only once it is on disk
          if !historySettled(pivotHeader) then break(Behaviors.same)

          // The unified state layout: the window below the pivot, and then one write. Nothing after this line is the
          // hash layout's on that route.
          if handoff.isDefined then
            if !handOffOnPositions(pivot, pivotHeader) then break(Behaviors.same)
          else finishOnTheHashLayout(pivot, pivotHeader)

        case None if handoff.isDefined =>
          // The unified state layout has no hand-off without the pivot's header: the state's anchor names the block,
          // and a best block with no anchor is a node with no state that says it is synced. Not the fallback below.
          ctx.log.error(
            s"[HANDOFF] the header of pivot $pivot is not stored: the sync cannot hand off. Escalating to " +
              "SyncController for a SNAP restart."
          )
          leaveHeaderHold()
          syncController ! SyncProtocol.HealingImpossible
          break(Behaviors.same)

        case None =>
          // Fallback: shouldn't happen since PivotHeaderBootstrap stored the header
          ctx.log.warn(s"Pivot header for block $pivot not found in storage — setting best block number only")
          stateIngest.appState.putBestBlockNumber(pivot).commit()

      finishedHandOff(pivot)
    }

  /** The anchor and the flags of a sync that ends on the hash layout: the pivot's header, weight and best block, each
    * its own write, and then the flags in one synced commit.
    */
  private def finishOnTheHashLayout(pivot: BigInt, pivotHeader: BlockHeader): Unit =
    val pivotHash = pivotHeader.hash

    // Write the pivot header with its number→hash mapping (PivotHeaderBootstrap stored the header, but a pivot
    // refresh can have stored it by another path). The BODY is never invented here (CQ-020-07): this used to
    // write `BlockBody.empty`, which overwrote the body a newPayload had already stored for a CL-chosen pivot
    // (Ephemery 137,594 lost its 16 withdrawals) and, because ChainDownloader fetches only ABSENT bodies, was
    // never replaced. Keep a stored body that validates; derive it only when the header commits to an empty one;
    // otherwise leave it absent (the backfill target includes the pivot, so it is fetched and validated there).
    // A body-less best block is a state the readers already handle (getBestBlockHeader, #1201).
    stateIngest.chainWriter.storeBlockHeader(pivotHeader).commit()
    applyPivotBodyCheck(pivotHeader)

    // B-351: nothing of the index above the pivot is of the chain this node is on from here (on proof of work, where
    // the index below it is the validated download's). After a re-SNAP for a heavier chain below the fork recovery's
    // floor, the chain it left would otherwise still answer for those heights.
    if !headerChainCheck.trustsPinnedPivot then
      val cleared = PivotAnchor.clearIndexAbove(stateIngest, pivot)
      if cleared > pivot then
        ctx.log.warn(
          s"SNAP finalize: the index of blocks by number above pivot $pivot named blocks up to $cleared that are of no " +
            "chain this node is on; deleted"
        )

    // Store a ChainWeight so fork choice can weigh new blocks; every block above the pivot inherits it (#1654).
    // REAL_DB_TD only when the stored weight is exact (HeadChainWeight.classify): the parent's weight clears the
    // plausibility floor and the pivot's is the parent's plus its difficulty. The hold above guarantees that: the
    // downloader stores every header from genesis with its parent's weight plus its difficulty, in the same batch
    // as the cursor. Without the hold:
    //   - Derivable (the parent's weight is plausible, the pivot's is absent or not parent + difficulty): write the
    //     exact value. What was stored is PivotSelector's selection-time estimate.
    //   - NoExact (the parent has no plausible weight): an ESTIMATE, in this order: the selection-time estimate if
    //     it exceeds 1000x the genesis TD (which rejects a genesis or block-number proxy), a peer interpolation now,
    //     the block-number proxy. Before #1654 the first of these was logged as REAL_DB_TD.
    //   - NoExact on a chain that was PoS from genesis (Platåberget), even with the hold: the floor rejects every
    //     weight there, and at genesis difficulty 0 the 1000x check is `> 0`, so the cascade above replaced the
    //     header download's exact 0 with the pivot number. The genesis weight is exact at every height: it goes
    //     first (#1654).
    val (finalTD, tdSource) = pivotWeight(pivot, pivotHeader)
    ctx.log.info("SNAP finalize pivot TD: block={} td={} source={}", pivot, finalTD, tdSource)
    stateIngest.chainWriter
      .storeChainWeight(
        pivotHash,
        ChainWeight.totalDifficultyOnly(finalTD)
      )
      .commit()

    // Set best block info with BOTH hash and number (putBestBlockNumber only
    // sets the number, leaving getBestBlockInfo().hash empty). Under the head's lock (B-511): a consensus client's fork
    // choice may come as SNAP finishes; one write, so the hold is short.
    com.chipprbots.ethereum.domain.CanonicalHeadLock.held(s"SNAP's best block at its finalised pivot $pivot") {
      stateIngest.appState
        .putBestBlockInfo(
          com.chipprbots.ethereum.domain.appstate.BlockInfo(pivotHash.value, pivot)
        )
        .commit()
    }

    // D4: snapSyncDone written AFTER pivot header and best-block info are stored.
    // Pivot data is written first so a crash between writes leaves the node in a
    // recoverable state (D3 startup gate detects SnapSyncDone=true with unreachable
    // root and restarts SNAP). Mirrors Besu SnapSyncStatePersistenceManager ordering.
    //
    // All three completion flags (snapSyncDone + bytecodeRecoveryDone + storageRecoveryDone)
    // are written atomically in a single fsync-backed commit. A crash before this call
    // leaves all flags absent → startup retries SNAP. A crash after → all flags present
    // → startup proceeds directly to regular sync. There is no inconsistent half-written
    // state. commitSync() flushes the OS write buffer to disk before returning, eliminating
    // the ~5-30s dirty-writeback window that previously caused spurious SNAP-RECOVERY.
    //
    // `bytecodeRecoveryDone` is the claim "no account's bytecode is missing". Healing delivered accounts whose
    // bytecode may still be absent (a peer would not serve it within the wait): leave the flag unset so the
    // next start's recovery scan finds them. Previously it was set unconditionally, which is how a node came to
    // hold accounts with a codeHash and no code, forever.
    dropHealedCodeNowPresent()
    // spec 022 D5: what the excluded set still says at a lazy hand-off. Each flag claims only its own kind of entry,
    // and a set that cannot be read claims nothing.
    val appState = stateIngest.appState
    val (accountsExcluded, codeExcluded) = excludedAtHandOff()
    // Durability barrier (#1581). Under pruning.mode=inmemory the ingested (and Path-published) trie nodes live only
    // in the node cache, not in the WAL; flush them to the data source BEFORE the flags, so the flags' synced
    // commit (which syncs the WAL up to and including itself) cannot be recovered without the state it claims.
    // A no-op under archive and basic pruning, which write through. The WAL is on, so no memtable flush is needed.
    stateIngest.stateTries.forcePersist(StateStorage.SnapSyncFinalization)
    // spec 022 T043: a hand-off with no clean full walk of this root behind it, whichever route brought it here, takes
    // a marker stamped earlier. From here regular sync fetches what is missing on demand, one node at a time, each
    // present over children that may be absent. Before the flags: a crash in between only resumes SNAP unmarked.
    // spec 022 5d: a coordinator's clean decision on this root keeps it too, walk or no walk. It sets that record on
    // the clean route alone, so every hand-off still takes the marker here.
    if !stateRoot.exists(r => r.value == healingCleanWalkRoot.get() || r.value == healingDecidedRoot.get()) &&
      appState.isSnapHealInvariantPresent()
    then
      ctx.log.warn("[HEAL-INVARIANT] Handing off with no clean decision on this root: marker removed")
      appState.clearSnapHealInvariant().commitSync()
    // spec 022 T050a: a repair run, or a run that lost track, owes the recovery scan what no walk can vouch for, and
    // the flags say nothing of what it lost, so it withholds both: a failed task-file sweep is exactly the case where
    // unfinished accounts were never recorded, so an empty excluded set does not show them complete (forge W1). It
    // costs no second scan: the one pass looks at both.
    //
    // Read here, just before the batch that clears it, because `lostTrack` runs on other actors' threads and one
    // landing between this read and that batch is cleared unseen. That leaves a few instructions. It does not close
    // it: the key has no compare-and-clear. A key that cannot be read counts as owed.
    val completion = recoveryFlags(accountsExcluded, codeExcluded)
    // The set stays: it is the only record of those accounts, and only a cycle that starts from nothing wipes it.
    // Withheld is written, not left out: a datadir SNAP has been through before can hold `true` from that cycle.
    // The scan's debt moves to these flags here, in one write, so nothing charges a later cycle for it.
    val storageFlag =
      if completion.storageComplete then appState.storageRecoveryDone() else appState.clearStorageRecoveryDone()
    val codeFlag =
      if completion.bytecodeComplete then appState.bytecodeRecoveryDone() else appState.clearBytecodeRecoveryDone()
    // spec 018 C9 d1a: `pivot`'s history cutoff (P + 1, anchored on P), or a re-SNAP's new anchor, in this write
    val history = historyAtHandOff(pivot, pivotHeader)
    appState
      .snapSyncDone()
      .and(storageFlag)
      .and(codeFlag)
      .and(appState.clearSnapCodeScanOwed())
      // the sync took its pivot where it was held to (B-307, B-351): the next sync is bound by nothing, as at the
      // unified layout's hand-off
      .and(appState.removePivotOnBranch())
      .and(history)
      .commitSync()
    historyHandOff.written(history)

    warnOfWhatIsWithheld(completion)

    ctx.log.info(s"SNAP sync completed successfully at block $pivot (hash=${pivotHash.value.take(8).toHex})")

  // ---- the hand-off on the unified state layout (spec 018 C5a part 5) ----

  /** The sample of the rows from the pivot's root, on the blocking dispatcher. As for the publish, `pathPublish` marks
    * it in flight and `syncing` serves only status, progress and its outcome meanwhile: the state is complete, and
    * nothing that could arrive should change it under the sample.
    */
  private def startHandoffSample(pivot: BigInt, pivotRoot: ByteString): Unit =
    val ending = handoff.getOrElse(throw new IllegalStateException("startHandoffSample on the hash layout"))
    // a set that cannot be read is told as that, not only as accounts left out (beacon)
    val (accountsLeftOut, readFailed) = excludedRead() match
      case Right((accounts, _)) => (accounts, false)
      case Left(e) =>
        ctx.log.error("[HEAL-EXCLUDED] Could not read the excluded set at the hand-off: taken as accounts left out", e)
        (true, true)
    if accountsLeftOut then
      // The user's decision of 2026-11-17 (spec 018 C5a part 10): on this layout nothing fetches the storage of an
      // account the sync left out once it has handed off (the only fetch writes the hash-keyed store), so the first
      // block that reads one would be a fault, and the escalation a whole sync again. Healing goes on instead: the
      // sync restarts heal-only, and the excluded set it resumes from is durable (spec 022: complete means nothing
      // excluded).
      // the parent says it, and counts it since the last hand-off
      leaveHeaderHold()
      syncController ! SyncProtocol.HandoffHeldForExcluded(pivot, readFailed)
    else
      val blockingEc = ctx.system.dispatchers.lookup(org.apache.pekko.actor.typed.DispatcherSelector.blocking())
      ctx.log.info(
        s"[HANDOFF] sampling the state of pivot $pivot from its root where the sync wrote it: nothing is copied"
      )
      pathPublish = Some((pivot, pivotRoot))
      val work = scala.concurrent.Future {
        ending.sample(pivotRoot, accountsLeftOut = false)
      }(using blockingEc)
      ctx.pipeToSelf(work) {
        case scala.util.Success(result) => HandoffSampleDone(result)
        case scala.util.Failure(cause)  => HandoffSampleFailed(cause)
      }

  /** The sample passed: finalisation again, past it (called from `syncing`). */
  private[snap] def onHandoffSampleDone(result: PathHandoffSample.Result): Behavior[Command] =
    ctx.log.info(s"[HANDOFF] sample done: ${result.describe}")
    if result.storageHoles > 0 then
      ctx.log.warn(
        s"[HANDOFF] ${result.storageHoles} sampled lookups met a hole in the storage of an account this sync left " +
          "out: it is fetched when a block reads it"
      )
    pathPublish match
      case Some((pivot, root)) =>
        pathPublish = None
        sampledFor = Some((pivot, root))
        finalizeSnapSync(pivot, pathPublished = true)
      case None =>
        ctx.log.warn("[HANDOFF] HandoffSampleDone with no sample in flight: ignored")
        Behaviors.same

  /** The sample did not pass. When it is the sample's own verdict ([[PathHandoffSample.Stopped]]: the rows are not the
    * whole of the pivot's state) the parent restarts the sync, which heals from the root and finds what the sample met.
    * Anything else is a store that failed under the sample: healing again does not mend it, and it is thrown.
    */
  private[snap] def onHandoffSampleFailed(cause: Throwable): Behavior[Command] =
    val sampled = pathPublish
    pathPublish = None
    cause match
      case stopped: PathHandoffSample.Stopped =>
        ctx.log.error(
          s"[HANDOFF] the sample of the state stopped the hand-off (${stopped.reason.text}; ${stopped.counts.describe})" +
            ": escalating for a SNAP restart",
          stopped
        )
        // its own message, so that the parent counts the samples and does not restart for ever (B-304); with the pivot,
        // so that a root absent again at the same pivot (a frozen head, #1555) is not counted
        val pivot = sampled.map(_._1).orElse(pivotBlock).getOrElse(BigInt(0))
        syncController ! SyncProtocol.HandoffSampleStopped(stopped.reason, stopped.counts, pivot)
        Behaviors.same
      case other =>
        ctx.log.error("[HANDOFF] the sample of the state could not be made: the store failed under it", other)
        throw other

  /** The end of a sync on the unified state layout: the window below the pivot, then '''one synced write''' of the
    * pivot's header and weight, the best block, the recoveries' flags, the state's anchor and that the sync is done
    * ([[SyncHandoff.commit]]). False when it holds for the window: the hold's tick comes back here.
    *
    * No block is executed above the pivot until the headers of the 256 blocks below it are stored, and on a
    * proof-of-work chain the bodies of the pivot and the four below it, where they have ommers ([[AncestorWindow]]):
    * `BLOCKHASH` and the check of ommers read them, and a node that lacks them refuses a valid block.
    */
  private def handOffOnPositions(pivot: BigInt, pivotHeader: BlockHeader): Boolean =
    val ending = handoff.getOrElse(throw new IllegalStateException("handOffOnPositions on the hash layout"))
    val pivotHash = pivotHeader.hash
    // Blocks above the pivot may have ommers where the chain has no terminal total difficulty, and where it has one
    // that the pivot is still below (a difficulty that is not zero): their ommers are checked against bodies.
    val proofOfWork = terminalTotalDifficulty.isEmpty || pivotHeader.difficulty.value > 0
    // The pivot's own body is one of the window's: kept when it validates, derived when the header commits to an
    // empty one, never invented (CQ-020-07).
    applyPivotBodyCheck(pivotHeader)
    val missing = ending.windowMissing(pivotHeader, proofOfWork)
    if !missing.isEmpty then
      holdForTheWindow(pivot, pivotHash.value, missing)
      false
    else
      leaveHeaderHold()
      val (finalTD, tdSource) = pivotWeight(pivot, pivotHeader)
      ctx.log.info("SNAP finalize pivot TD: block={} td={} source={}", pivot, finalTD, tdSource)
      if proofOfWork && !SnapFinalization.ExactWeights.contains(tdSource) then
        // The heaviest chain is chosen by this number, for every block above the pivot. An estimate is never written
        // beside the state's anchor: the header download gives the exact weight, and without it the sync is not done.
        ctx.log.error(
          s"[HANDOFF] the weight of pivot $pivot is an estimate ($tdSource) on a chain whose fork choice is by " +
            "weight: the sync cannot hand off. Escalating to SyncController for a SNAP restart."
        )
        syncController ! SyncProtocol.HealingImpossible
        false
      else
        dropHealedCodeNowPresent()
        // B-074: the set was read before the sample and the window hold, and an entry may have come in since (a
        // healing task that gave up an account's storage). The hand-off is one synced commit with the flags, and
        // withholding them here would leave the node on a layout where nothing fetches that account's storage after the
        // hand-off. So the re-read holds as `startHandoffSample` does: the parent restarts healing, and nothing is
        // written. A set that cannot be read is held too, and told as that.
        val (excludedNow, readFailed) = excludedRead() match
          case Right((accounts, _)) => (accounts, false)
          case Left(e) =>
            ctx.log.error(
              "[HEAL-EXCLUDED] Could not read the excluded set at the hand-off: taken as accounts left out",
              e
            )
            (true, true)
        if excludedNow then
          ctx.log.warn(
            s"[HEAL-EXCLUDED] the excluded set has accounts at the commit of the hand-off at pivot $pivot (one came in " +
              "after the sample): holding the hand-off, healing restarts"
          )
          leaveHeaderHold()
          sampledFor = None
          syncController ! SyncProtocol.HandoffHeldForExcluded(pivot, readFailed)
          false
        else
          val (accountsExcluded, codeExcluded) = excludedAtHandOff()
          val completion = recoveryFlags(accountsExcluded, codeExcluded)
          // One synced write. What the sync wrote before it is in the same log, and is on the disk with it. A hand-off
          // with no clean decision on this root takes the heal's marker away in it (spec 022 T043).
          val history = historyAtHandOff(pivot, pivotHeader)
          val unmarked = ending.commit(
            pivotHeader,
            ChainWeight.totalDifficultyOnly(finalTD),
            storageRecoveryDone = completion.storageComplete,
            bytecodeRecoveryDone = completion.bytecodeComplete,
            cleanDecision =
              stateRoot.exists(r => r.value == healingCleanWalkRoot.get() || r.value == healingDecidedRoot.get()),
            history = Some(history)
          )
          historyHandOff.written(history)
          if unmarked then
            ctx.log.warn("[HEAL-INVARIANT] Handed off with no clean decision on this root: marker removed")
          warnOfWhatIsWithheld(completion)
          ctx.log.info(
            s"SNAP sync completed at block $pivot (hash=${pivotHash.value.take(8).toHex}) on the unified state layout: " +
              "the rows the sync wrote are the state, and nothing was copied"
          )
          true

  /** Holds the hand-off until the window below the pivot is stored: the header hold's tick runs finalisation again.
    *
    * The hold is this function's own (`windowHeldFor`): once the headers have reached the pivot every tick finds that
    * again ([[headersReachedThePivot]]), and a hold that leaned on the header hold alone would begin again each time.
    * The headers are the header download's to fetch, so it is pointed at the pivot; the bodies are asked of it by hash
    * on every tick, which it passes over when they are stored or on their way ([[ChainDownloader.FetchBodies]]).
    *
    * '''It does not hold for ever.''' When what is missing has not changed for the header hold's stall time, the
    * download is started again; the third time, the sync is given up to the parent, which restarts it.
    */
  private def holdForTheWindow(pivot: BigInt, pivotHash: ByteString, missing: AncestorWindow.Missing): Unit =
    val now = System.currentTimeMillis()
    val what = missing.describe
    if !windowHeldFor.contains(pivotHash) then
      ctx.log.info(
        s"Holding the hand-off at pivot $pivot: the node does not hold $what, which the first blocks above the " +
          "pivot read"
      )
      windowHeldFor = Some(pivotHash)
      windowLastMissing = what
      windowLastChangeMs = now
      windowRestarts = 0
      lastHeaderHoldWarnMs = now
      if chainDownloader.isEmpty then startChainDownloader()
      chainDownloader.tell(ChainDownloader.UpdateTarget(pivot))
      chainDownloader.tell(ChainDownloader.Resume)
    else if what != windowLastMissing then
      windowLastMissing = what
      windowLastChangeMs = now
    else if now - windowLastChangeMs >= snapSyncConfig.headerHoldStallTimeout.toMillis then
      windowRestarts += 1
      windowLastChangeMs = now
      if windowRestarts >= SnapFinalization.WindowHoldRestarts then
        ctx.log.error(
          s"[HANDOFF] the hand-off at pivot $pivot is held for $what, which has not changed through " +
            s"$windowRestarts restarts of the header download: escalating to SyncController for a SNAP restart"
        )
        leaveHeaderHold()
        syncController ! SyncProtocol.HealingImpossible
      else
        ctx.log.error(
          s"[HANDOFF] the hand-off at pivot $pivot is held for $what, unchanged for " +
            s"${snapSyncConfig.headerHoldStallTimeout.toSeconds}s: restarting the chain downloader"
        )
        chainDownloader.stop()
        startChainDownloader()
        chainDownloader.tell(ChainDownloader.UpdateTarget(pivot))
    else if now - lastHeaderHoldWarnMs >= SNAPSyncController.HeaderHoldWarnIntervalMs then
      lastHeaderHoldWarnMs = now
      ctx.log.warn(s"The hand-off at pivot $pivot is still held: the node does not hold $what")
    if windowHeldFor.isDefined then
      if missing.bodies.nonEmpty then
        chainDownloader.tell(ChainDownloader.FetchBodies(missing.bodies.map(_.hash.value)))
      // the tick that comes back here is the header hold's: it runs while `headerHold` is set
      if headerHold.isEmpty then
        timers.startTimerWithFixedDelay(
          SNAPSyncController.HeaderHoldTimerKey,
          HeaderHoldTick,
          SNAPSyncController.HeaderHoldTickInterval
        )
      headerHold = Some(pivotHash)

  // ---- `pivot`'s history cutoff at the hand-off (spec 018 C9 decision 1a) ----

  /** Whether the history cutoff the hand-off at this pivot depends on is settled. A raise
    * ([[PivotCutoff.AtHandOff.Raise]]: a re-SNAP whose range from the recorded cutoff to this pivot is not held, with
    * `pivot`) is written first, through the intent: sent to the parent, which routes it to this sync's chain downloader
    * (V-B6), and held for on the header hold's tick until it is on disk. So a kill between the intent and the hand-off
    * leaves a datadir that resumes: the cutoff raised, SNAP not done, and the next hand-off at this pivot finds nothing
    * more to write.
    *
    * '''The wait''': the acknowledgement ([[onHistoryCutoffRecorded]]) re-enters at once; every tick reads what is on
    * disk and sends the intent again. After [[SnapFinalization.IntentTicks]] unanswered ticks, at ERROR:
    *   - with this sync's chain downloader alive, it is sent to the downloader directly, and the hand-off keeps
    *     waiting. A write from here could land between that downloader's read of the floor and its store (V-B6);
    *   - with none alive (none recorded, or the one recorded has stopped), nothing stores meanwhile, and the sync
    *     writes it itself: a route that lost it is a fault to see, not a reason to hold the hand-off for ever.
    */
  private[snap] def historySettled(pivotHeader: BlockHeader): Boolean =
    historyHandOff.known(pivotHeader) match
      case None if historyHandOff.walksFar(pivotHeader) =>
        walkOffThisThread(pivotHeader)
        false
      case known => settledOn(pivotHeader, known.getOrElse(historyHandOff.decide(pivotHeader)))

  private def settledOn(pivotHeader: BlockHeader, decision: PivotCutoff.AtHandOff): Boolean =
    decision match
      case PivotCutoff.AtHandOff.Raise(cutoff) =>
        cutoffIntent match
          case Some((pending, ticks)) if pending == cutoff && ticks + 1 >= SnapFinalization.IntentTicks =>
            liveChainDownloader match
              case Some(downloader) =>
                // V-B6: a live downloader stores bodies and receipts in its own messages, reading the floor in each;
                // a write from here could land between its read and its store. So it is asked again, directly, and
                // the hand-off keeps waiting: it is never written over a downloader that is alive
                if (ticks + 1 - SnapFinalization.IntentTicks) % SnapFinalization.IntentErrorEveryTicks == 0 then
                  ctx.log.error(
                    s"[HISTORY] the intent to raise the history cutoff to ${cutoff.describe} was not answered in " +
                      s"${ticks + 1} hold ticks, and this sync's chain downloader is alive: sent to it again, and " +
                      "the hand-off waits for it"
                  )
                cutoffIntent = Some((cutoff, ticks + 1))
                downloader ! ChainDownloader.RecordHistoryCutoff(cutoff, historyIntentAdapter)
                holdForHistory(pivotHeader.hash.value)
                false
              case None =>
                // no downloader alive, so none stores meanwhile: the sync writes it itself, and the wait is bounded
                ctx.log.error(
                  s"[HISTORY] the intent to raise the history cutoff to ${cutoff.describe} was not answered in " +
                    s"$ticks hold ticks, and this sync has no chain downloader alive: the SNAP sync writes it " +
                    "itself before its hand-off"
                )
                // the hold for it stays until it is settled, so that the settled path below ends it (and its timer)
                historyHandOff.write(cutoff, SnapFinalization.IntentWriter).refusal match
                  case None    => historySettled(pivotHeader)
                  case Some(_) =>
                    // never lowered: what is recorded stands, and the hand-off records nothing more
                    releaseHistoryHold()
                    true
          case Some((pending, ticks)) if pending == cutoff =>
            cutoffIntent = Some((cutoff, ticks + 1))
            syncController ! SyncProtocol.RecordHistoryCutoff(cutoff, historyIntentAdapter)
            holdForHistory(pivotHeader.hash.value)
            false
          case _ =>
            ctx.log.info(
              s"[HISTORY] re-SNAP at pivot ${pivotHeader.number}: the history from the recorded cutoff " +
                s"${historyHandOff.recorded.fold("none")(_.describe)} to the pivot is not held, so " +
                s"the cutoff rises to ${cutoff.describe}, through the intent, before the hand-off"
            )
            cutoffIntent = Some((cutoff, 0))
            syncController ! SyncProtocol.RecordHistoryCutoff(cutoff, historyIntentAdapter)
            holdForHistory(pivotHeader.hash.value)
            false
      case _ =>
        releaseHistoryHold()
        true

  /** The decision at this pivot when it walks far ([[PivotCutoff.InlineWalkBlocks]]): walked on the blocking
    * dispatcher, once for what it is taken on, its result piped back ([[onHistoryHandOffDecided]]). The hand-off is
    * held meanwhile on the header hold's tick, which finds it in flight and waits; status and progress are served.
    */
  private def walkOffThisThread(pivotHeader: BlockHeader): Unit =
    val on = historyHandOff.key(pivotHeader)
    if !historyWalk.contains(on) then
      historyWalk = Some(on)
      ctx.log.info(
        s"[HISTORY] re-SNAP at pivot ${pivotHeader.number}: walking the held history down to the recorded cutoff " +
          s"${historyHandOff.recorded.fold("none")(_.describe)} off this actor's thread before the hand-off"
      )
      val work = historyHandOff.decision(pivotHeader)
      val blockingEc = ctx.system.dispatchers.lookup(org.apache.pekko.actor.typed.DispatcherSelector.blocking())
      ctx.pipeToSelf(scala.concurrent.Future(work())(using blockingEc)) {
        case scala.util.Success(decided) => HistoryHandOffDecided(decided)
        case scala.util.Failure(cause)   => HistoryHandOffWalkFailed(cause)
      }
    holdForHistory(pivotHeader.hash.value)

  /** The walk's decision: kept for what it was taken on, and finalisation again at once if the hand-off waits on it. */
  private[snap] def onHistoryHandOffDecided(decided: PivotCutoff.HandOff.Decided): Behavior[Command] =
    historyHandOff.settle(decided)
    if historyWalk.contains(decided.on) then
      historyWalk = None
      pivotBlock.map(p => finalizeSnapSync(p, pathPublished = pathPublishedFor.contains(p))).getOrElse(Behaviors.same)
    else Behaviors.same

  /** The walk could not be made: a store failed under it, which another walk does not mend. Thrown, as the sample's. */
  private[snap] def onHistoryHandOffWalkFailed(cause: Throwable): Behavior[Command] =
    historyWalk = None
    ctx.log.error(
      "[HISTORY] the walk of held history at the hand-off could not be made: the store failed under it",
      cause
    )
    throw cause

  /** The header hold's tick, for history the hand-off waits on (as [[holdForTheWindow]] keeps it for the window). */
  private def holdForHistory(pivotHash: ByteString): Unit =
    if headerHold.isEmpty then
      timers.startTimerWithFixedDelay(
        SNAPSyncController.HeaderHoldTimerKey,
        HeaderHoldTick,
        SNAPSyncController.HeaderHoldTickInterval
      )
    headerHold = Some(pivotHash)
    historyHeld = true

  /** History is settled: a hold kept for it ends here, its timer with it, unless the window below the pivot still holds
    * the hand-off (whose own end leaves it). Every settled path comes here: the intent acknowledged, written by the
    * sync itself, or refused as lower than what is recorded.
    */
  private def releaseHistoryHold(): Unit =
    cutoffIntent = None
    if historyHeld then
      historyHeld = false
      if windowHeldFor.isEmpty then leaveHeaderHold()

  /** The answer to this sync's intent: finalisation again at once if it is the one the hand-off waits on. */
  private[snap] def onHistoryCutoffRecorded(recorded: HistoryIntent.Recorded): Behavior[Command] =
    recorded.refusal.foreach(why => ctx.log.warn(s"[HISTORY] the history intent was not written: $why"))
    cutoffIntent match
      case Some((pending, _)) if pending == recorded.cutoff =>
        ctx.log.info(s"[HISTORY] history cutoff ${recorded.cutoff.describe} written by ${recorded.by}")
        pivotBlock.map(p => finalizeSnapSync(p, pathPublished = pathPublishedFor.contains(p))).getOrElse(Behaviors.same)
      case _ => Behaviors.same

  /** The hand-off's write of history at this pivot ([[PivotCutoff.handOffRecords]]): `pivot`'s first cutoff, or a
    * re-SNAP's new anchor; empty otherwise. Decided from what is on disk, so that it is the write's own.
    */
  private def historyAtHandOff(pivot: BigInt, pivotHeader: BlockHeader) =
    historyHandOff.decide(pivotHeader) match
      case PivotCutoff.AtHandOff.Record(cutoff) =>
        ctx.log.info(s"[HISTORY] the hand-off at pivot $pivot records the history cutoff ${cutoff.describe}")
      case _ => ()
    historyHandOff.records(pivotHeader)

  /** An intent SyncController routed to this sync ([[SNAPSyncController.RecordHistoryCutoff]]): to its chain
    * downloader, which writes it between its own stores; written here when it has none alive. Answered either way.
    */
  def routeHistoryIntent(cutoff: HistoryCutoff, replyTo: TypedActorRef[HistoryIntent.Recorded]): Unit =
    liveChainDownloader match
      case Some(downloader) => downloader ! ChainDownloader.RecordHistoryCutoff(cutoff, replyTo)
      case None             => replyTo ! historyHandOff.write(cutoff, SnapFinalization.IntentWriter)

  /** This sync's chain downloader while it is a live child of this actor: a recorded ref that has stopped (and was not
    * cleared by [[ChainDownloaderHandle.stop]]) answers nothing, and stores nothing either.
    */
  private def liveChainDownloader: Option[TypedActorRef[ChainDownloader.Command]] =
    chainDownloader.current.filter(ref => ctx.children.exists(_.path == ref.path))

  /** `behavior`, with an intent routed in every state of the sync (spec 018 C9 d5 (a), V-B6): bootstrapping, syncing
    * (held or not), dormant, completed with its backfill or not. No state may drop it: the sender waits for its answer.
    * Every other message passes through to the state's own behavior unchanged.
    */
  def withHistoryIntent(behavior: Behavior[Command]): Behavior[Command] =
    Behaviors.intercept(() =>
      new org.apache.pekko.actor.typed.BehaviorInterceptor[Command, Command]:
        override def aroundReceive(
            c: org.apache.pekko.actor.typed.TypedActorContext[Command],
            msg: Command,
            target: org.apache.pekko.actor.typed.BehaviorInterceptor.ReceiveTarget[Command]
        ): Behavior[Command] =
          msg match
            case RecordHistoryCutoff(cutoff, replyTo) =>
              routeHistoryIntent(cutoff, replyTo)
              Behaviors.same
            case other => target(c, other)
    )(behavior)

  /** The pivot's total difficulty and where it came from: every block above the pivot inherits it (#1654). */
  private def pivotWeight(pivot: BigInt, pivotHeader: BlockHeader): (BigInt, String) =
    val pivotHash = pivotHeader.hash
    val genesisBlockTD: BigInt = stateIngest.chainReader
      .getChainWeightByHash(stateIngest.chainReader.genesisHeader.hash)
      .map(_.totalDifficulty.value)
      .getOrElse(stateIngest.chainReader.genesisHeader.difficulty.value)
    val reader = stateIngest.chainReader
    HeadChainWeight.classify(reader, pivotHeader) match
      case HeadChainWeight.Status.Exact(stored) => (stored.totalDifficulty.value, "REAL_DB_TD")
      case HeadChainWeight.Status.Derivable(_, exact) =>
        (exact.totalDifficulty.value, "DERIVED_FROM_PARENT")
      case HeadChainWeight.Status.NoExact =>
        HeadChainWeight
          .posFromGenesisWeight(terminalTotalDifficulty, reader)
          .map(w => (w.totalDifficulty.value, "GENESIS_WEIGHT"))
          .orElse(
            reader
              .getChainWeightByHash(pivotHash)
              .map(_.totalDifficulty.value)
              .filter(_ > genesisBlockTD * BigInt(1000))
              .map(td => (td, "PIVOT_SELECTION_ESTIMATE"))
          )
          .orElse(calibratePivotTD(pivotHeader).map(td => (td, "PEER_INTERPOLATED_TD")))
          .getOrElse((pivot.max(genesisBlockTD), "BLOCK_NUMBER_PROXY"))

  /** What the excluded set still says at a hand-off (spec 022 D5): whether accounts, and whether code, were left out. A
    * set that cannot be read claims nothing: both.
    */
  private def excludedAtHandOff(): (Boolean, Boolean) =
    excludedRead() match
      case Right(read) => read
      case Left(e) =>
        ctx.log.error("[HEAL-EXCLUDED] Could not read the excluded set at finalisation: neither flag is set", e)
        (true, true)

  /** Whether the excluded set has accounts, and code; or why it could not be read. */
  private def excludedRead(): Either[Throwable, (Boolean, Boolean)] =
    val progress = stateIngest.snapProgress
    try Right((progress.hasExcludedAccounts, progress.hasExcludedCode))
    catch case scala.util.control.NonFatal(e) => Left(e)

  /** Read just before the batch that clears the owed scan: see the note on `codeScanOwed` below. */
  private def recoveryFlags(accountsExcluded: Boolean, codeExcluded: Boolean): RecoveryFlags =
    val appState = stateIngest.appState
    val codeScanOwed =
      try appState.getSnapCodeScanOwed()
      catch
        case scala.util.control.NonFatal(e) =>
          ctx.log.error("[HEAL-INVARIANT] Could not read whether a code scan is owed: taking it as owed", e)
          Some("the key could not be read")
    val bytecodeComplete =
      SNAPSyncController.bytecodeRecoveryComplete(healedCodeHashes.size, bytecodeForceCompleted) &&
        !codeExcluded && codeScanOwed.isEmpty
    val storageComplete = !accountsExcluded && codeScanOwed.isEmpty
    RecoveryFlags(
      bytecodeComplete,
      storageComplete,
      accountsExcluded,
      codeExcluded,
      codeScanOwed
    )

  private def warnOfWhatIsWithheld(completion: RecoveryFlags): Unit =
    import completion.*
    if !bytecodeComplete then
      ctx.log.warn(
        s"[HEAL-CODE] bytecode incomplete at finalisation (healed-account codeHashes missing: " +
          s"${healedCodeHashes.size}, bytecode phase force-completed: $bytecodeForceCompleted, " +
          s"code entries: $codeExcluded, scan owed: ${codeScanOwed.getOrElse("no")}) — " +
          "bytecodeRecoveryDone NOT set"
      )
    if !storageComplete then
      ctx.log.warn(
        s"[HEAL-EXCLUDED] storage not shown complete at finalisation (account entries: $accountsExcluded, " +
          s"scan owed: ${codeScanOwed.getOrElse("no")}) — storageRecoveryDone NOT set"
      )

  /** What follows the anchor on either layout: the sync's own actors are stopped, the parent is told, and the chain
    * backfill is released.
    */
  private def finishedHandOff(pivot: BigInt): Behavior[Command] =
    progressMonitor.complete()
    ctx.log.info(progressMonitor.completionSummary)
    currentPhase = Completed

    // Cancel SNAP-only schedules before handing off so eviction tickers / stagnation checks stop
    // affecting peers while regular sync runs. Stop state-sync child coordinators too — they don't
    // self-stop on completion and would otherwise retain completed task buffers and worker actors
    // for the full background-backfill window. The chain downloader child is intentionally NOT stopped.
    stopSnapOnlySchedules()
    stopStateSyncChildren()

    // SNAP is done and SnapSyncDone is durable (every route here committed it synced): no account resume can follow
    // and nothing re-reads the task files. Drop the checkpoint, then every contract task file and its AppState path
    // (B-523). The files go before the paths are cleared, and only a full success clears them; see
    // `discardFinishedTaskFiles`. A start that finds the flag with paths still set finishes the job.
    val appState = stateIngest.appState
    appState.removeSnapAccountResumeCheckpoint().commit()
    releaseHeldResumeCheckpoint()
    SnapTaskFileCleanup.discardFinishedTaskFiles(
      appState,
      snapSyncConfig.taskFileDir,
      (p, e) => ctx.log.warn(s"Could not delete $p: $e")
    )

    // Phase 1 of the handshake: tell the parent that pivot/state is anchored. Parent starts RegularSync.
    syncController ! SnapSyncFinalized(pivot)

    // Deferred backfill: bodies and receipts start only now that the state is complete (no-op unless the switch is on).
    releaseDeferredBodiesAndReceipts()

    val backfillStillRunning =
      snapSyncConfig.chainDownloadEnabled && chainDownloader.isDefined && !chainDownloadComplete

    if backfillStillRunning then
      ctx.log.info(
        s"SNAP state finalised at pivot=$pivot. Starting regular sync; chain backfill continues in background."
      )
      // Yield peer slots to regular sync — backfill keeps a small budget.
      chainDownloader.tell(ChainDownloader.YieldToRegularSync(snapSyncConfig.chainBackfillConcurrentRequests))
      completedWithBackfill()
    else
      // No backfill in flight — emit Done immediately. Parent poison-pills this actor.
      chainDownloader.stop()
      syncController ! Done
      completed()

  /** The pivot header for finalisation where the header download validates the chain (proof of work). Holds while the
    * download is below the pivot (the deferred backfill's hold), then compares the persisted pivot with the header the
    * download holds at the pivot's number ([[PivotAnchor.check]]):
    *   - anchored: that header, with the persisted state root (and the pinned hash, when one is pinned), is the pivot
    *     header;
    *   - diverged: the persisted pivot is not on the validated chain. The validated header is persisted as the pivot
    *     ([[PivotAnchor.reanchor]]) and SyncController restarts SNAP, which resumes on it and heals toward its root;
    *   - undecided (the download holds no recorded tip at or above the pivot): keep holding. The hold's stall restart
    *     re-runs the download, which re-validates headers stored without a recorded tip.
    *
    * Where the consensus layer chose the pivot (`headerChainCheck.trustsPinnedPivot`, post-merge chains) the pinned
    * hash is the authority, and the pivot is never moved to the downloaded chain's header:
    *   - no pin that can name this pivot: SyncController restarts SNAP, which chooses (and pins) a pivot again;
    *   - diverged: the downloaded headers above the fork point are discarded and downloaded again
    *     ([[rewindToPinnedChain]]); a second divergence of the same pinned pivot restarts SNAP once that is done.
    */
  private def anchoredPivotHeader(pivot: BigInt)(using scala.util.boundary.Label[Behavior[Command]]): BlockHeader =
    import scala.util.boundary.break
    val appState = stateIngest.appState
    val cursor = appState.getBackfillBestHeader()
    // Identifies this pivot for the hold (a changed pivot re-targets the download).
    val holdKey =
      appState.getSnapSyncPivotHash().orElse(appState.getSnapSyncStateRoot()).getOrElse(ByteString(pivot.toByteArray))
    if rewindInFlight.isDefined then
      enterHeaderHold(pivot, holdKey, cursor)
      break(Behaviors.same)
    if cursor < pivot then
      enterHeaderHold(pivot, holdKey, cursor)
      break(Behaviors.same)
    if headerChainCheck.trustsPinnedPivot && PivotAnchor.currentPin(stateIngest, pivot).isEmpty then
      ctx.log.error(
        s"${HeaderChainCheck.LogTag} SNAP finalisation: no pinned hash names the pivot at block $pivot, and on this " +
          "chain the pivot is the consensus layer's choice; escalating to SyncController for a SNAP restart"
      )
      leaveHeaderHold()
      syncController ! SyncProtocol.HealingImpossible
      break(Behaviors.same)
    // After an escalation for a branch, on a chain that chooses by weight: the pivot is to be on the branch (B-307).
    // Asked before the pivot is anchored to the download, which would pin a pivot of another chain.
    if !headerChainCheck.trustsPinnedPivot then
      PivotAnchor.branchCheck(stateIngest) match
        case PivotAnchor.BranchCheck.OffTheBranch(required, found, attempt) =>
          ctx.log.error(
            s"${SnapFinalization.PivotOnBranchTag} The chain the peers served is not the branch this node gave its " +
              s"state up for: at block ${required.number} the header download holds ${found.hash.value.toHex}, and " +
              s"the branch's block is ${required.hash.toHex}. Sync $attempt of ${SnapFinalization.PivotOnBranchAttempts} " +
              "that may end so: what this sync wrote is cleared, the header download goes back under the branch, and " +
              "the sync starts again."
          )
          leaveHeaderHold()
          syncController ! SyncProtocol.PivotOffTheBranch
          break(Behaviors.same)
        case PivotAnchor.BranchCheck.Dropped(why) =>
          ctx.log.error(SnapFinalization.pivotRequirementDropped(why))
        case PivotAnchor.BranchCheck.Undecided(required, reason) if pivot >= required.number =>
          // the pivot may be on the branch or off it, and the download does not say which yet: nothing is anchored
          if !anchorUndecidedLoggedFor.contains(pivot) then
            anchorUndecidedLoggedFor = Some(pivot)
            ctx.log.error(
              s"${SnapFinalization.PivotOnBranchTag} SNAP finalisation at pivot $pivot cannot tell whether the header " +
                s"download follows the branch whose first block is ${required.number} ($reason); holding until it can"
            )
          enterHeaderHold(pivot, holdKey, cursor)
          break(Behaviors.same)
        case PivotAnchor.BranchCheck.Undecided(required, _) =>
          // a pivot under the branch is of the blocks both chains have: the branch is imported from it, block by block
          ctx.log.warn(
            s"${SnapFinalization.PivotOnBranchTag} The pivot at block $pivot is below block ${required.number}, the " +
              "first block of the branch this node gave its state up for: it is on neither chain alone, and the sync " +
              "goes on."
          )
        case PivotAnchor.BranchCheck.NotRequired | _: PivotAnchor.BranchCheck.OnTheBranch => ()
    PivotAnchor.check(stateIngest, pivot) match
      case PivotAnchor.Check.Anchored(header) =>
        headersReachedThePivot()
        header
      case PivotAnchor.Check.Diverged(downloaded, pinnedHash, persistedRoot) if headerChainCheck.trustsPinnedPivot =>
        if pinnedHash.contains(downloaded.hash.value) then
          // The download reached the pinned pivot, but the persisted state root is not its: the state belongs to another
          // root (the A5 guard's case).
          ctx.log.error(
            s"SNAP finalisation aborted: the pivot at block $pivot (hash ${downloaded.hash.value.toHex}) has state root " +
              s"${downloaded.stateRoot.value.toHex}, the persisted one is " +
              s"${persistedRoot.map(_.toHex).getOrElse("not recorded")}. Escalating to SyncController for SNAP restart."
          )
          leaveHeaderHold()
          syncController ! SyncProtocol.HealingImpossible
        else rewindToPinnedChain(pivot, downloaded, pinnedHash, holdKey, cursor)
        break(Behaviors.same)
      case PivotAnchor.Check.Diverged(validated, pinnedHash, persistedRoot) =>
        ctx.log.error(
          s"SNAP finalisation: the pivot at block $pivot (hash ${pinnedHash.map(_.toHex).getOrElse("not recorded")}, " +
            s"state root ${persistedRoot.map(_.toHex).getOrElse("not recorded")}) is not the validated header chain's " +
            s"(hash ${validated.hash.value.toHex}, state root ${validated.stateRoot.value.toHex}). Anchoring the pivot " +
            "to the validated header and escalating to SyncController for a SNAP restart."
        )
        leaveHeaderHold() // else the hold tick would re-run this and re-send HealingImpossible every 2 s
        PivotAnchor.reanchor(stateIngest, validated)
        syncController ! SyncProtocol.HealingImpossible
        break(Behaviors.same)
      case PivotAnchor.Check.Undecided(reason) =>
        if !anchorUndecidedLoggedFor.contains(pivot) then
          anchorUndecidedLoggedFor = Some(pivot)
          ctx.log.error(
            s"SNAP finalisation at pivot $pivot cannot check the pivot against the validated header chain ($reason); " +
              "holding until the header download records it"
          )
        enterHeaderHold(pivot, holdKey, cursor)
        break(Behaviors.same)

  /** The downloaded chain does not reach the pinned pivot (a pivot the consensus layer chose).
    *   - Its headers above the fork point ([[PivotAnchor.forkPoint]]: the highest header it shares with the pinned
    *     pivot's stored ancestry; genesis when there is none within reach) are discarded and downloaded again
    *     ([[ChainDownloader.RewindTo]]), and the hold waits for the download to report it applied.
    *   - A second divergence of the same pinned pivot, after a rewind for it was applied, also restarts SNAP once its
    *     rewind is applied: the consensus layer may have moved off that pivot, and the restart chooses a pivot again.
    *   - The pinned header itself not stored: nothing to walk from, so the download is kept and SNAP restarts.
    */
  private def rewindToPinnedChain(
      pivot: BigInt,
      downloaded: BlockHeader,
      pinnedHash: Option[ByteString],
      holdKey: ByteString,
      cursor: BigInt
  )(using scala.util.boundary.Label[Behavior[Command]]): Unit =
    import scala.util.boundary.break
    val pinnedDesc = pinnedHash.map(_.toHex).getOrElse("?")
    val (rewindTo, how) = PivotAnchor.rewindTarget(stateIngest, pinnedHash, downloaded) match
      case PivotAnchor.Rewind.ToForkPoint(fork) =>
        (fork, s"Downloading the headers above ${fork.idTag}, where the two chains part, again")
      case PivotAnchor.Rewind.ToGenesis(genesis) =>
        (
          genesis,
          "No common header within the pinned pivot's stored ancestry: downloading the header chain again from genesis"
        )
      case PivotAnchor.Rewind.PinnedNotStored =>
        ctx.log.error(
          s"${HeaderChainCheck.LogTag} SNAP finalisation: the downloaded header at block $pivot " +
            s"(${downloaded.hash.value.toHex}) is not the pinned pivot $pinnedDesc, whose header is not stored; " +
            "escalating to SyncController for a SNAP restart"
        )
        SNAPSyncMetrics.incrementHeaderRejected(HeaderChainCheck.PinnedPivotReason, HeaderChainCheck.Phase.Finalisation)
        leaveHeaderHold()
        syncController ! SyncProtocol.HealingImpossible
        break(Behaviors.same)
    val escalate = pinnedHash.exists(rewoundForPins.contains)
    ctx.log.error(
      s"${HeaderChainCheck.LogTag} SNAP finalisation: the downloaded header at block $pivot " +
        s"(${downloaded.hash.value.toHex}) is not the pinned pivot $pinnedDesc. $how" +
        (if escalate then "; the same pivot diverged before, so SNAP restarts once that is done" else "")
    )
    SNAPSyncMetrics.incrementHeaderRejected(HeaderChainCheck.PinnedPivotReason, HeaderChainCheck.Phase.Finalisation)
    // The hold first: it starts the downloader if none runs, so the rewind reaches one.
    enterHeaderHold(pivot, holdKey, cursor)
    rewindInFlight = Some((rewindTo.number.value, escalate, pinnedHash))
    val rewoundAdapter =
      ctx.messageAdapter[ChainDownloader.Rewound](r => ChainDownloaderRewound(r.forkPoint))
    chainDownloader.tell(ChainDownloader.RewindTo(rewindTo, rewoundAdapter))

  /** The header download applied a rewind [[rewindToPinnedChain]] asked for: its pinned pivot now counts as rewound
    * for. The hold checks the anchor again on its next tick, or, after a second divergence of the same pinned pivot,
    * SyncController restarts SNAP.
    */
  private[snap] def onHeaderDownloadRewound(forkPoint: BigInt): Behavior[Command] =
    rewindInFlight match
      case Some((_, escalate, pinnedHash)) =>
        rewindInFlight = None
        rewoundForPins = rewoundForPins ++ pinnedHash
        if escalate then
          ctx.log.error(
            s"${HeaderChainCheck.LogTag} SNAP finalisation: the header download is back at block $forkPoint; the " +
              "pinned pivot diverged twice, escalating to SyncController for a SNAP restart"
          )
          leaveHeaderHold()
          syncController ! SyncProtocol.HealingImpossible
        else
          ctx.log.info(
            s"SNAP finalisation: the header download is back at block $forkPoint; holding until it reaches the pivot"
          )
      case None =>
        ctx.log.debug(s"SNAP finalisation: a header download rewind to block $forkPoint reported with none in flight")
    Behaviors.same

  /** CQ-020-07: settle the pivot's body without inventing one (see [[StoredBodyCheck]]). A body a newPayload stored is
    * kept when it validates; a body that contradicts the header is replaced by the derived empty one or removed, so the
    * backfill fetches the real one.
    */
  private def applyPivotBodyCheck(pivotHeader: BlockHeader): Unit =
    val pivotHash = pivotHeader.hash
    StoredBodyCheck.decide(pivotHeader, stateIngest.chainReader.getBlockBodyByHash(pivotHash)) match
      case StoredBodyCheck.Action.Keep =>
        ctx.log.info(
          "SNAP finalize: keeping the stored body of pivot {} (validates against its header)",
          pivotHeader.idTag
        )
      case StoredBodyCheck.Action.Write(body, replacing) =>
        replacing.foreach(reason =>
          ctx.log.warn(
            "SNAP finalize: stored body of pivot {} contradicts its header ({}); replacing",
            pivotHeader.idTag,
            reason
          )
        )
        stateIngest.chainWriter.storeCheckedBlockBody(pivotHeader, body).commit()
      case StoredBodyCheck.Action.LeaveAbsent =>
        ctx.log.info(
          "SNAP finalize: pivot {} body not stored yet; the chain backfill fetches and validates it",
          pivotHeader.idTag
        )
      case StoredBodyCheck.Action.Remove(reason) =>
        ctx.log.warn(
          "SNAP finalize: stored body of pivot {} contradicts its header ({}); removing it so the backfill refetches it",
          pivotHeader.idTag,
          reason
        )
        stateIngest.chainWriter.removeBlockBody(pivotHash).commit()

  /** #1692: before the publish writes anything to the hash store, take the "reference counts are exact" stamp away if
    * this hand-off is not clean. The test is the one `finalizeSnapSync` applies to the invariant marker: a clean
    * decision or walk on this root, and the marker standing. A lazy hand-off publishes over a path store that has
    * holes, and a node of a missing position that also sits at a live one is counted once for the two. One synced
    * write, so a node the publish wrote implies the stamp is gone. See [[RefCountTrust.withdrawAtPathPublish]].
    */
  private[snap] def withdrawRefCountStampForPublish(): Unit =
    val appState = stateIngest.appState
    val clean = stateRoot.exists(r => r.value == healingCleanWalkRoot.get() || r.value == healingDecidedRoot.get()) &&
      appState.hasSnapHealInvariant()
    if RefCountTrust.withdrawAtPathPublish(appState, clean) then
      ctx.log.warn(
        "[PATH-PUBLISH] Handing off with no clean decision on this root, or no marker: the publish counts a node that " +
          "stands over a hole once for each live position, so pruning keeps every trie node from here (#1692)"
      )

  /** Launch the Path-to-hash publish on the blocking dispatcher. The controller stays in its current behavior
    * (`syncing`): the `completeSnapSync()` call sites discard the Behavior this returns, so a behavior switch would be
    * silently lost. Instead `pathPublish` marks the publish in flight; `syncing` then serves only status/progress and
    * the PathPublish* messages until [[PathPublishDone]] re-enters [[finalizeSnapSync]].
    */
  private def startPathPublish(pivot: BigInt, pivotRoot: ByteString): Unit =
    val pns =
      stateIngest.pathNodes.getOrElse(throw new IllegalStateException("startPathPublish without PathNodeStorage"))
    withdrawRefCountStampForPublish()
    // Not the cached per-pivot store: the publish is a bulk load of every node of the state, and gets the store that
    // keeps no per-node undo rows for it. Its counts are the same.
    val target = stateIngest.stateTries.getBulkLoadStorage(pivot)
    // Capture everything the worker needs on the actor thread: ActorContext accessors are actor-thread-only.
    val self = ctx.self
    val blockingEc = ctx.system.dispatchers.lookup(org.apache.pekko.actor.typed.DispatcherSelector.blocking())
    ctx.log.info("[PATH-PUBLISH] publishing Path-scheme trie to hash-keyed storage for block execution (async)")
    pathPublish = Some((pivot, pivotRoot))
    val started = System.currentTimeMillis()
    var lastLogged = 0L
    // Spec 023 S5b-1: counted, so that a pause waits for the publish's writes to end (stopping SNAP does not stop it);
    // B-860: and marked, so that a fence asked meanwhile is refused `busy` rather than wait for it
    val work = stateIngest.writes.runUnpausable(com.chipprbots.ethereum.utils.UnpausableWork.PathPublish) {
      PathToHashExporter.publish(
        pns,
        target,
        (a, s) =>
          if a + s - lastLogged >= 1000000L then
            lastLogged = a + s
            self ! PathPublishProgress(a, s),
        stateRoot = Some(pivotRoot),
        codePresent = hash => stateIngest.bytecode.get(hash).isDefined
      )
    }(using blockingEc)
    ctx.pipeToSelf(work) {
      case scala.util.Success(r) => PathPublishDone(r, System.currentTimeMillis() - started)
      case scala.util.Failure(e) => PathPublishFailed(e)
    }

  /** Handle the outcome of the async publish (called from `syncing`). On success re-checks the pivot root is readable
    * (the check must hold before anchoring) and resumes [[finalizeSnapSync]]; on any failure escalates for a SNAP
    * restart, exactly like the A5 root-mismatch guard.
    */
  private[snap] def onPathPublishDone(result: PathToHashExporter.Result, millis: Long): Behavior[Command] =
    ctx.log.info(
      s"[PATH-PUBLISH] done: ${result.accountNodes} account + ${result.storageNodes} storage nodes in $millis ms " +
        s"(export ${result.exportMillis} ms, sample ${result.sampleMillis} ms); looked up " +
        s"${result.sampledAccountLeaves} sampled account leaves (${result.sampledAccountMisses} stale or with a node " +
        s"absent on the way); ${result.sampledStorageRoots} sampled storage roots present; looked up " +
        s"${result.sampledLargeTrieLeaves} leaves of the largest storage tries and ${result.sampledEmbedded} embedded leaves " +
        s"(${result.sampledStale} stale in the path store, ${result.sampledMissing} with a node absent on the way); " +
        s"${result.sampledCodeAbsent} of ${result.sampledCode} sampled code hashes absent"
    )
    val sampleMisses =
      result.sampledAccountMisses + result.sampledStale + result.sampledMissing + result.sampledCodeAbsent
    if sampleMisses > 0 then
      ctx.log.warn(
        s"[PATH-PUBLISH] The hand-off's sample missed $sampleMisses time(s), under the rate that fails a hand-off. A stale " +
          "path node is harmless, but a node absent on the way is a hole: import's on-demand path and the background audit " +
          "are what finds the rest of one"
      )
    pathPublish match
      case Some((pivot, pivotRoot)) =>
        pathPublish = None
        if scala.util.Try(getOrCreateMptStorage(pivot).get(pivotRoot.toArray)).isSuccess then
          pathPublishedFor = Some(pivot)
          finalizeSnapSync(pivot, pathPublished = true)
        else
          ctx.log.error(
            "[PATH-PUBLISH] pivot state root {} absent after publish — path-keyed root node does not match the " +
              "pivot header. Escalating to SyncController for SNAP restart.",
            pivotRoot.toHex
          )
          syncController ! SyncProtocol.HealingImpossible
          Behaviors.same
      case None =>
        ctx.log.warn("[PATH-PUBLISH] PathPublishDone with no publish in flight — ignored")
        Behaviors.same

  /** Receive after SNAP state is finalised but `ChainDownloader` is still backfilling history.
    *
    * Minimal surface — only what `ChainDownloader` and status RPCs need. SNAP-protocol responses, peer-list messages,
    * and stagnation checks are no longer relevant; everything else is silently dropped. The actor's sole remaining job
    * is to propagate `ChainDownloader.Done` to the parent so it can poison-pill us.
    */
  def completedWithBackfill(): Behavior[Command] =
    Behaviors
      .receiveMessage[Command] {
        case ChainDownloaderProgress(h, b, r, t) =>
          progressMonitor.updateChainProgress(h, b, r, t)
          Behaviors.same

        case ChainDownloaderDone =>
          ctx.log.info("Background chain backfill complete; SNAPSyncController shutting down.")
          chainDownloadComplete = true
          chainDownloader.stop()
          syncController ! Done
          completed()

        case GetStatus(replyTo) =>
          replyTo ! SyncProtocol.Status.SyncDone
          Behaviors.same

        case GetProgress(replyTo) =>
          replyTo ! progressMonitor.currentProgress
          Behaviors.same

        case _ =>
          // Stale SNAP messages, leaked tickers, and other noise are silently dropped.
          Behaviors.same
      }
      .receiveSignal { case (_, PostStop) =>
        onStop(); Behaviors.same
      }

  /** Start the chain downloader alongside SNAP state sync. With the backfill deferred it downloads headers only; bodies
    * and receipts are held until [[releaseDeferredBodiesAndReceipts]] runs at finalisation.
    */
  def startChainDownloader(): Unit =
    launchChainDownloader(pivotBlock.filter(_ > 0), snapSyncConfig.chainDownloadMaxConcurrentRequests)

  /** State is finalised: let a deferred downloader start fetching bodies and receipts. */
  private def releaseDeferredBodiesAndReceipts(): Unit =
    if SNAPSyncController.chainBackfillDeferredToFinalization(snapSyncConfig) then
      ctx.log.info("SNAP state finalised; releasing deferred body and receipt backfill")
      chainDownloader.tell(ChainDownloader.ReleaseBodiesAndReceipts)

  private def launchChainDownloader(pivotOpt: Option[BigInt], maxConcurrent: Int): Unit =
    if snapSyncConfig.chainDownloadEnabled then
      pivotOpt.foreach { pivot =>
        if chainDownloader.isEmpty then
          ctx.log.info("Starting parallel chain download from genesis to pivot block {}", pivot)
          coordinatorGeneration += 1
          val snapServerNodeIds = snapSyncConfig.snapServerPeers.flatMap { uri =>
            scala.util.Try(ByteString(org.bouncycastle.util.encoders.Hex.decode(uri.getUserInfo))).toOption
          }.toSet
          // ChainDownloader is Pekko Typed Behavior[Command] (Group S6 narrowed).
          // Sends (Pause/Resume/UpdateTarget/YieldToRegularSync/…) are now type-safe against ActorRef[Command].
          import org.apache.pekko.actor.typed.DispatcherSelector
          val downloader = ctx
            .spawn(
              childFactories.chainDownloader(
                blockchainReader = stateIngest.chainReader,
                blockchainWriter = stateIngest.chainWriter,
                appStateStorage = stateIngest.appState,
                networkPeerManager = networkPeerManager,
                peerEventBus = peerEventBus,
                syncConfig = syncConfig,
                replyTo = chainDownloaderReplyAdapter,
                maxConcurrentRequests = maxConcurrent,
                requestTimeout = snapSyncConfig.chainDownloadTimeout,
                snapServerPeerNodeIds = snapServerNodeIds,
                deferBodiesAndReceipts = SNAPSyncController.chainBackfillDeferredToFinalization(snapSyncConfig),
                emptyHeaderBackoff =
                  Option.when(SNAPSyncController.chainBackfillDeferredToFinalization(snapSyncConfig))(
                    SNAPSyncController.EmptyHeaderBackoff
                  ),
                headerChainCheck = headerChainCheck,
                sharedBlacklist = Some(sharedBlacklist),
                headerWindow = snapSyncConfig.chainDownloadHeaderWindow
              ),
              s"chain-downloader-$coordinatorGeneration",
              DispatcherSelector.fromConfig("sync-dispatcher")
            )
          downloader ! ChainDownloader.Start(pivot)
          chainDownloader.attach(downloader)
          chainDownloadComplete = false
      }
  // end if chainDownloadEnabled
