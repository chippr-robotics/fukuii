package com.chipprbots.ethereum.db.storage.history

import java.util.concurrent.atomic.AtomicReference

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.AppStateStorage

/** The part of the chain whose bodies and receipts this node holds (spec 018 C9, decision 6): every block from
  * `max(cutoff, lowestHeld)` to the head.
  *
  *   - `cutoff`: below it history is not kept by policy: the recorded `history.cutoff` ([[HistoryCutoff]]), 0 with none
  *     recorded.
  *   - `lowestHeld` (L): the lowest block from which every block to the head has its body and its receipts. L is read
  *     from what the node recorded, and '''absence of evidence means "not held"''': a SNAP hand-off at P or a
  *     checkpoint import at C holds nothing below P + 1 (C + 1) until the `history.earliest` marker says the history
  *     below is held ([[HistoryRange.lowestHeld]]). Only a datadir with neither, a genuine full sync, holds from the
  *     cutoff.
  *
  * Pure data: what it is read from is in [[HistoryRange.Evidence]], and [[HistoryRange.Live]] holds the current value.
  */
final case class HistoryRange(cutoff: BigInt, lowestHeld: BigInt):
  require(cutoff >= 0 && lowestHeld >= 0, s"a history range has no negative bound: cutoff=$cutoff, L=$lowestHeld")

  /** The lowest block whose body and receipts are answered: `max(cutoff, L)`. */
  def earliest: BigInt = cutoff.max(lowestHeld)

  /** The earliest block an eth/69+ `Status` and a `BlockRangeUpdate` carry: `min(latest, max(cutoff, L))` (decision 6;
    * go-ethereum `eth/handler.go`, `min(latest, cutoff)`). Never above `latest`: EIP-7642 and geth refuse a range whose
    * earliest is above its latest.
    */
  def advertisedEarliest(latest: BigInt): BigInt = latest.min(earliest).max(0)

  /** Whether the range `[from, to]` has a block above the cutoff that is not held (the gap `[cutoff, L)`, decision 7).
    * An empty range (`from > to`) reaches nothing.
    */
  def rangeReachesGap(from: BigInt, to: BigInt): Boolean =
    from <= to && from < lowestHeld && to >= cutoff

object HistoryRange:

  private val log = LoggerFactory.getLogger(getClass)

  /** The range of a node that holds every block: cutoff 0 and L 0. */
  val Full: HistoryRange = HistoryRange(BigInt(0), BigInt(0))

  /** What L is read from, all of it in AppState. `snapPivot` and `snapDone` are a SNAP hand-off's record
    * (`SnapSyncPivotBlock`, `SnapSyncDone`); `snapDone` with no pivot is a checkpoint import's (it records done and no
    * pivot); `stateOrigin` is the block the unified layout's state began at; the two cursors are the backfill's
    * contiguous prefixes ("every block from 1 to N"); `earliestMarker` is `history.earliest`; `best` is the best block.
    */
  final case class Evidence(
      cutoff: BigInt,
      snapDone: Boolean,
      snapPivot: Option[BigInt],
      earliestMarker: Option[BigInt],
      bodyCursor: BigInt,
      receiptCursor: BigInt,
      stateOrigin: Option[BigInt],
      best: BigInt
  ):
    /** Receipts lag bodies, so a block is held below a pivot only where both cursors have passed it. */
    def backfilledTo: BigInt = bodyCursor.min(receiptCursor)

  /** The cutoff of a datadir that recorded none: nothing is cut off. */
  val NoCutoff: BigInt = BigInt(0)

  def evidence(appState: AppStateStorage): Evidence =
    Evidence(
      cutoff = appState.historyFloor,
      snapDone = appState.isSnapSyncDone(),
      snapPivot = appState.getSnapSyncPivotBlock(),
      earliestMarker = appState.getHistoryEarliest(),
      bodyCursor = appState.getBackfillBestBody(),
      receiptCursor = appState.getBackfillBestReceipt(),
      stateOrigin = appState.getStateOrigin().map(_.number),
      best = appState.getBestBlockNumber()
    )

  /** L, by decision 6 (beacon's Bc-B2: anchored on the recorded pivot or checkpoint, never on `BackfillTarget`, which a
    * node with the chain download disabled never writes):
    *
    *   - SNAP done with a pivot P recorded (a hand-off): the cutoff once `history.earliest` says the history below is
    *     held '''and''' both cursors still reach P; otherwise P + 1. The cursors guard the marker: every writer that
    *     lowers them below P (a reset of the download, a re-arm of the pivot's body, the clear of an escalation and the
    *     re-SNAP after it) does so because a block below P is no longer known to be held, and a marker left from before
    *     must not outlive that;
    *   - SNAP done and no pivot (a checkpoint import): the marker the import wrote (C + 1), or a completed backfill's;
    *     with none recorded (an import older than this rule), the unified layout's state origin + 1, else the best
    *     block + 1, the most that is known not to be claimed wrongly. [[Live.deriveAtStart]] records that once;
    *   - SNAP not done (a genuine full sync, ETC and Mordor from genesis, an old full-synced datadir; also a SNAP that
    *     has not handed off, whose head is still what it held before): the marker if one was recorded, else the cutoff.
    *     Today's answer, not a regression. A pivot left by a SNAP that never handed off is no anchor: a node that then
    *     synced from genesis holds every block.
    *
    * Never below the cutoff.
    */
  def lowestHeld(e: Evidence): BigInt =
    val l = (e.snapDone, e.snapPivot) match
      case (true, Some(pivot)) =>
        if e.earliestMarker.isDefined && e.backfilledTo >= pivot then e.cutoff else pivot + 1
      case (true, None) =>
        e.earliestMarker.orElse(e.stateOrigin.map(_ + 1)).getOrElse(e.best + 1)
      case (false, _) =>
        e.earliestMarker.getOrElse(e.cutoff)
    l.max(e.cutoff)

  def of(e: Evidence): HistoryRange = HistoryRange(e.cutoff, lowestHeld(e))

  /** The marker a backfill writes in the batch of its last cursor (decision 6; `ChainDownloader.checkCompletion`): the
    * history from the cutoff is held, once the backfill has reached the block under L. A backfill that stopped below it
    * (a target under the anchor) proves nothing below L and writes nothing.
    *
    * @param reached
    *   the block both cursors are written at in the same batch
    */
  def backfillCompleted(appState: AppStateStorage, reached: BigInt): DataSourceBatchUpdate =
    val e = evidence(appState)
    if reached + 1 >= lowestHeld(e) then appState.putHistoryEarliest(e.cutoff)
    else appState.emptyBatchUpdate

  /** The current range, held for the readers that must not read AppState on every send (herald H1: every eth/69+
    * `Status` and `BlockRangeUpdate` reads it at send time; the range methods of JSON-RPC read it per request).
    * Refreshed by the writers that change L: the start ([[deriveAtStart]]), the end of a backfill, a checkpoint import,
    * and the start of regular sync after a SNAP hand-off, and the end of a prune ([[HistoryPruner.finish]]). A refresh
    * never sends anything: a change of the earliest block alone triggers no message (go-ethereum's `shouldSend` looks
    * only at the latest block).
    *
    * One per [[AppStateStorage]], which is one per datadir, so every reader and writer of a node shares it.
    */
  final class Live(appState: AppStateStorage):
    private val ref = new AtomicReference[HistoryRange](of(evidence(appState)))

    def current: HistoryRange = ref.get()

    /** Reads the evidence again and holds the range it gives. Serialised, so a refresh that read older evidence cannot
      * land after one that read newer.
      */
    def refresh(): HistoryRange = synchronized {
      val next = of(evidence(appState))
      val previous = ref.getAndSet(next)
      if previous != next then
        log.info(
          "[HISTORY] range: earliest held block {} (cutoff={}, L={}; was {})",
          next.earliest,
          next.cutoff,
          next.lowestHeld,
          previous.earliest
        )
      next
    }

    /** At start, once (decision 6): records `history.earliest` where the evidence already proves it and no marker says
      * so (a datadir whose backfill ended before the marker existed: both cursors at or above the pivot), and for a
      * checkpoint import that recorded no block (the state origin + 1, or the best block + 1 with a WARN). Then
      * refreshes. Called after the stored-body repair, which may lower the body cursor.
      */
    def deriveAtStart(): HistoryRange = synchronized {
      val e = evidence(appState)
      val derived: Option[BigInt] = (e.snapDone, e.snapPivot) match
        case (true, Some(pivot)) if e.earliestMarker.isEmpty && e.backfilledTo >= pivot =>
          log.info(
            "[HISTORY] backfill below the SNAP pivot {} is complete (bodies to {}, receipts to {}): " +
              "history.earliest recorded at {}",
            pivot,
            e.bodyCursor,
            e.receiptCursor,
            e.cutoff
          )
          Some(e.cutoff)
        case (true, None) if e.earliestMarker.isEmpty =>
          e.stateOrigin match
            case Some(origin) =>
              log.info(
                "[HISTORY] checkpoint import with no recorded earliest block: the state began at {}, " +
                  "history.earliest recorded at {}",
                origin,
                origin + 1
              )
              Some(origin + 1)
            case None =>
              log.warn(
                "[HISTORY] checkpoint import with no recorded earliest block, on the hash layout: the block it imported " +
                  "is not known, so history.earliest is recorded at the best block + 1 ({}). Blocks below it are " +
                  "advertised as not held, and eth_getLogs, eth_getFilterLogs, trace_filter and GraphQL logs refuse " +
                  "ranges below it. A new checkpoint import records its own block.",
                e.best + 1
              )
              Some(e.best + 1)
        case _ => None
      derived.foreach(n => appState.putHistoryEarliest(n).commitSync())
      val range = of(evidence(appState))
      ref.set(range)
      log.info(
        "[HISTORY] range at start: earliest held block {} (cutoff={}, L={}, SNAP pivot={}, SNAP done={}, " +
          "backfilled to {}, marker={})",
        range.earliest,
        range.cutoff,
        range.lowestHeld,
        e.snapPivot.fold("none")(_.toString),
        e.snapDone,
        e.backfilledTo,
        appState.getHistoryEarliest().fold("none")(_.toString)
      )
      range
    }
