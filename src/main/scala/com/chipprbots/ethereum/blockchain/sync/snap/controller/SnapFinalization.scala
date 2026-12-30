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
import com.chipprbots.ethereum.blockchain.sync.snap.PivotAnchor
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.SyncPhase.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTaskFileCleanup
import com.chipprbots.ethereum.db.storage.AncestorWindow
import com.chipprbots.ethereum.db.storage.PathHandoffSample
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

  /** The hand-off's sample in flight: the pivot and the state root it reads. */
  var handoffSample: Option[(BigInt, ByteString)]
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
    * it wrote are the state. `None` only in unit fixtures that never reach the hand-off, which throws without it.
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

/** SNAP finalization (spec 016 M4, research.md R6 "Finalization / header-hold / backfill handoff"): the completion
  * entry (`completeSnapSync`, with the healed-code hold), the deferred-backfill header hold (`enterHeaderHold`,
  * `leaveHeaderHold`), the anchor and hand-off (`finalizeSnapSync`), the ChainDownloader launch and release
  * (`startChainDownloader`, `launchChainDownloader`, `releaseDeferredBodiesAndReceipts`) and the terminal behaviours
  * (`completedWithBackfill`, `completed`). The core keeps the dispatch: the hand-off sample and header-hold guard arms
  * of `syncing` and its ChainDownloader arms call these members.
  */
private[snap] trait SnapFinalization extends FinalizationApi with ChainDownloadStartApi:
  self: SnapFinalizationState & SnapSharedState & SnapControllerEnv & CoordinatorHandles & PhaseFlags &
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
  // Proof of work (B-1166): the pivot whose downloaded header the header download was asked to check against its peers'
  // chains and has not answered for yet, and the one whose check has ended and whose header may now be anchored to.
  private var targetCheckInFlight: Option[BigInt] = None
  private var targetChecked: Option[BigInt] = None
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
    * and the downloader's reports is dropped (as while the sample runs): state is already complete here, so the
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
      // A check of the header at the pivot goes with it, and is not asked for again: peers must not be able to hold the
      // sync here for ever.
      endTargetCheck()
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

  /** The hold's tick: finalisation again. */
  private[snap] def onHeaderHoldTick(pivot: BigInt): Behavior[Command] =
    finalizeSnapSync(pivot)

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
    * to 200 ms (#1654). Headers still go one range at a time (`ChainDownloader.dispatchRequests`), so the extra slots
    * re-send a pending range to another peer sooner; they do not fetch ranges in parallel. `finalizeSnapSync` lowers
    * the budget to `chain-backfill-concurrent-requests` when it hands off.
    */
  private def boostHeaderDownload(): Unit =
    chainDownloader.tell(ChainDownloader.BoostConcurrency(snapSyncConfig.chainDownloadBoostedConcurrentRequests))

  private[snap] def finalizeSnapSync(pivot: BigInt): Behavior[Command] =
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

          // The unified state layout (spec 018 C5a part 5): the rows the sync wrote are the state a block is executed on,
          // so they are sampled from the pivot's root where they lie, off this thread; the controller serves status and
          // progress meanwhile, and `HandoffSampleDone` re-enters here. Whether it has passed is asked of this pivot's
          // root.
          if !sampledFor.contains((pivot, pivotHeader.stateRoot.value)) then
            startHandoffSample(pivot, pivotHeader.stateRoot.value)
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

          // The unified state layout: the window below the pivot, and then one write.
          if !handOffOnPositions(pivot, pivotHeader) then break(Behaviors.same)

        case None =>
          // The unified state layout has no hand-off without the pivot's header: the state's anchor names the block,
          // and a best block with no anchor is a node with no state that says it is synced.
          ctx.log.error(
            s"[HANDOFF] the header of pivot $pivot is not stored: the sync cannot hand off. Escalating to " +
              "SyncController for a SNAP restart."
          )
          leaveHeaderHold()
          syncController ! SyncProtocol.HealingImpossible
          break(Behaviors.same)

      finishedHandOff(pivot)
    }

  // ---- the hand-off on the unified state layout (spec 018 C5a part 5) ----

  /** The sample of the rows from the pivot's root, on the blocking dispatcher. `handoffSample` marks it in flight and
    * `syncing` serves only status, progress and its outcome meanwhile: the state is complete, and nothing that could
    * arrive should change it under the sample.
    */
  private def startHandoffSample(pivot: BigInt, pivotRoot: ByteString): Unit =
    val ending = handoff.getOrElse(throw new IllegalStateException("SNAP was built with no hand-off"))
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
      handoffSample = Some((pivot, pivotRoot))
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
    handoffSample match
      case Some((pivot, root)) =>
        handoffSample = None
        sampledFor = Some((pivot, root))
        finalizeSnapSync(pivot)
      case None =>
        ctx.log.warn("[HANDOFF] HandoffSampleDone with no sample in flight: ignored")
        Behaviors.same

  /** The sample did not pass. When it is the sample's own verdict ([[PathHandoffSample.Stopped]]: the rows are not the
    * whole of the pivot's state) the parent restarts the sync, which heals from the root and finds what the sample met.
    * Anything else is a store that failed under the sample: healing again does not mend it, and it is thrown.
    */
  private[snap] def onHandoffSampleFailed(cause: Throwable): Behavior[Command] =
    val sampled = handoffSample
    handoffSample = None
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
    val ending = handoff.getOrElse(throw new IllegalStateException("SNAP was built with no hand-off"))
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
      pivotBlock.map(p => finalizeSnapSync(p)).getOrElse(Behaviors.same)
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
        pivotBlock.map(p => finalizeSnapSync(p)).getOrElse(Behaviors.same)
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
    if rewindInFlight.isDefined || targetCheckInFlight.isDefined then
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
      case PivotAnchor.Check.Diverged(validated, pinnedHash, _)
          if headerChainCheck.choosesByWeight && !pinnedHash.contains(validated.hash.value) &&
            !targetChecked.contains(pivot) =>
        checkTheTarget(pivot, validated, pinnedHash, holdKey, cursor)
        break(Behaviors.same)
      case PivotAnchor.Check.Diverged(validated, pinnedHash, persistedRoot) =>
        ctx.log.error(
          s"SNAP finalisation: the pivot at block $pivot (hash ${pinnedHash.map(_.toHex).getOrElse("not recorded")}, " +
            s"state root ${persistedRoot.map(_.toHex).getOrElse("not recorded")}) is not the validated header chain's " +
            s"(hash ${validated.hash.value.toHex}, state root ${validated.stateRoot.value.toHex}). Anchoring the pivot " +
            "to the validated header and escalating to SyncController for a SNAP restart."
        )
        leaveHeaderHold() // else the hold tick would re-run this and re-send HealingImpossible every 2 s
        targetChecked = None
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

  /** Proof of work: the downloaded header at the pivot is not the pinned one, and each came from one peer. Either may
    * be an uncle, which has a valid seal. Before the pivot is moved to the downloaded header, the header download is
    * asked to check that against its peers' chains ([[ChainDownloader.CheckTarget]]), and the hold waits for the
    * answer: it keeps the header or replaces it with a heavier chain's, and the anchor is then checked again.
    */
  private def checkTheTarget(
      pivot: BigInt,
      downloaded: BlockHeader,
      pinnedHash: Option[ByteString],
      holdKey: ByteString,
      cursor: BigInt
  ): Unit =
    ctx.log.warn(
      s"${HeaderChainCheck.LogTag} SNAP finalisation: the downloaded header at block $pivot " +
        s"(${downloaded.hash.value.toHex}) is not the pivot's (${pinnedHash.map(_.toHex).getOrElse("?")}). Checking " +
        "which of them the heaviest chain holds before the pivot is moved"
    )
    // The hold first: it starts the downloader if none runs, so the request reaches one.
    enterHeaderHold(pivot, holdKey, cursor)
    targetCheckInFlight = Some(pivot)
    val checkedAdapter =
      ctx.messageAdapter[ChainDownloader.TargetChecked](c => ChainDownloaderTargetChecked(c.decided))
    chainDownloader.tell(ChainDownloader.CheckTarget(checkedAdapter))

  private def endTargetCheck(): Unit =
    targetChecked = targetCheckInFlight.orElse(targetChecked)
    targetCheckInFlight = None

  /** The header download answered [[checkTheTarget]]: whatever it holds at the pivot now stands, and the hold's next
    * tick checks the anchor against it.
    */
  private[snap] def onHeaderTargetChecked(decided: Boolean): Behavior[Command] =
    targetCheckInFlight match
      case Some(_) =>
        endTargetCheck()
        if !decided then
          ctx.log.warn(
            s"${HeaderChainCheck.LogTag} SNAP finalisation: no peer showed which header the heaviest chain holds at " +
              "the pivot; going on with the downloaded one"
          )
      case None =>
        ctx.log.debug("SNAP finalisation: a check of the header at the pivot was answered with none in flight")
    Behaviors.same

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
          "No common header within the pinned pivot's stored ancestry: the peers are asked where the two part, and " +
            "without an answer the header chain is downloaded again from genesis"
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
                sharedBlacklist = Some(sharedBlacklist)
              ),
              s"chain-downloader-$coordinatorGeneration",
              DispatcherSelector.fromConfig("sync-dispatcher")
            )
          downloader ! ChainDownloader.Start(pivot)
          chainDownloader.attach(downloader)
          chainDownloadComplete = false
      }
  // end if chainDownloadEnabled
