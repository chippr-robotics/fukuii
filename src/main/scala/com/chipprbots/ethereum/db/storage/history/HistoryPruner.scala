package com.chipprbots.ethereum.db.storage.history

import java.util.concurrent.atomic.AtomicBoolean

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.Namespaces

/** The prune of stored history (spec 018 C9 d5): deletes the bodies (`b`), the receipts (`r`) and the transaction-index
  * rows (`l`) of the canonical blocks below the recorded cutoff, in bounded atomic batches, ascending from block 1.
  * Online (a divergence from go-ethereum, which prunes offline) because the read side is told first: from the intent
  * write on, every RPC and devp2p answer treats the cutoff as the bound, so a half-pruned range is never served as
  * held.
  *
  * '''The order, and why a kill at any step ends where an uninterrupted run ends:'''
  *   1. [[begin]], the intent: ONE synced write of `history.cutoff`, the raised backfill cursors (V-B5),
  *      `history.prune.cursor` (the first block to visit, at least 1) and `history.compaction.pending`. Before it
  *      nothing has changed; after it the cutoff is in force and nothing is deleted. A kill finds the cursor and
  *      resumes from it.
  *   1. [[step]], repeatedly, each ONE write batch, built and written under the lock of the canonical index
  *      ([[HistoryLock]]): the deletes of up to [[HistoryPruner.Limits]] blocks and the cursor past them. All or
  *      nothing, so a kill inside a batch leaves the store as the batch before it, and the cursor says exactly which
  *      blocks were visited. Nothing is deleted before [[acknowledged]]: the downloader that may still store below the
  *      old cutoff has told the owner it reads the new one.
  *   1. [[finish]], the end: ONE synced write that removes `history.prune.cursor` and records `history.earliest`
  *      (number and hash). A kill before it finds the cursor at the cutoff and writes it; after it, nothing is left to
  *      prune and the compaction resumes from its marker.
  *
  * Every delete is of a row of a block below the cutoff and nothing else: the batch never writes a body, a receipt or a
  * transaction-index row, and a block at or above the cutoff is never visited. Headers, the number index, chain weights
  * and block-access lists are never deleted; the genesis body is never deleted (the cursor starts at 1). A side-chain
  * block below the cutoff is not visited, the prune walks canonical numbers: its rows stay until a sweep.
  *
  * A transaction-index row is deleted only if its stored block hash is the block being pruned (B2 of round 2):
  * `storeBlockBody` writes rows for side blocks too, and a later canonical block takes the row over; the hash is
  * compared under the lock that rewrites the index, so a block that took the row over is not undone.
  *
  * Deletes only below `min(cutoff, head - 90,000)` (go-ethereum's `FullImmutabilityThreshold`): a cutoff nearer the
  * head is answered 4444 at once and pruned as the head moves on. That bound also keeps the ancestor window of ommer
  * validation (6 headers, 5 bodies below the head) and the pivot's own body out of reach.
  */
final class HistoryPruner(
    stores: HistoryStores,
    lock: HistoryLock = HistoryLock.Unlocked,
    limits: HistoryPruner.Limits = HistoryPruner.Limits(),
    kill: HistoryKillPoints = HistoryKillPoints.None
):
  import HistoryPruner.*

  private val log = LoggerFactory.getLogger(getClass)
  private val acknowledgedFlag = new AtomicBoolean(false)
  private val stoppedFlag = new AtomicBoolean(false)

  private def appState = stores.appState

  /** The downloader that may store below the old cutoff has been told the new one, and has answered (or ended): the
    * steps may delete (V-B6). Cleared by every [[begin]]: a resume is acknowledged again.
    */
  def acknowledged(): Unit = acknowledgedFlag.set(true)

  /** No step starts after this returns; one that runs finishes its batch, which is atomic. */
  def stop(): Unit = stoppedFlag.set(true)

  /** The intent (decision 5 (a)), under the lock: checks that the canonical header at the cutoff (the anchor, for
    * `pivot`) exists and has the configured hash, then writes the intent in one synced write. A prune already begun (a
    * cursor on disk) is resumed, with the same check and no write.
    */
  def begin(): Begin =
    acknowledgedFlag.set(false)
    lock.held("the history prune's intent") {
      appState.getHistoryCutoff() match
        case None => Begin.Idle("no history cutoff is recorded")
        case Some(cutoff) =>
          appState.getHistoryPruneCursor() match
            case Some(cursor) =>
              checkHeader(cutoff).fold[Begin](Begin.Begun(resumed = true, cursor, cutoff))(Begin.Refused.apply)
            case None =>
              val from = appState.getHistoryPrunedTo().getOrElse(BigInt(1)).max(1)
              if from >= cutoff.number then Begin.Idle(s"history below ${cutoff.describe} is pruned already")
              else
                checkHeader(cutoff) match
                  case Some(refusal) => Begin.Refused(refusal)
                  case None =>
                    appState
                      .recordHistoryCutoff(cutoff)
                      .and(appState.putHistoryPruneCursor(from))
                      .and(appState.putHistoryCompactionPending(CompactionSlice.First))
                      .commitSync()
                    log.info(
                      "[HISTORY-PRUNE] intent recorded: prune blocks {} to {} (below {}); head is {}",
                      from,
                      cutoff.number - 1,
                      cutoff.describe,
                      appState.getBestBlockNumber()
                    )
                    kill.at(HistoryKillPoints.Point.AfterIntent)
                    Begin.Begun(resumed = false, from, cutoff)
    }

  private def checkHeader(cutoff: HistoryCutoff): Option[String] =
    val at = cutoff.checkAt
    stores.blockNumbers.get(at).flatMap(stores.headers.get) match
      case None =>
        Some(
          s"the canonical header at block $at, which ${cutoff.describe} names, is not stored: the prune does not start " +
            "before it can check the cutoff is on this chain"
        )
      case Some(header) if cutoff.contradictedBy(header) =>
        Some(
          s"the canonical block $at is ${header.hashAsHexString}, not the hash ${cutoff.describe} names: the prune " +
            "does not start"
        )
      case Some(_) => None

  /** One batch (decision 5 (b)), under the lock. */
  def step(): Step =
    if stoppedFlag.get() then Step.Stopped
    else if !acknowledgedFlag.get() then Step.NotAcknowledged
    else
      lock.held("a batch of the history prune") {
        if stoppedFlag.get() then Step.Stopped else stepLocked()
      }

  private def stepLocked(): Step =
    (appState.getHistoryCutoff(), appState.getHistoryPruneCursor()) match
      case (Some(cutoff), Some(cursor)) =>
        if cursor >= cutoff.number then Step.Reached
        else
          val head = appState.getBestBlockNumber()
          val ceiling = cutoff.number.min(head - ImmutabilityThreshold)
          if ceiling <= cursor then Step.Waiting(cursor, ceiling)
          else prune(cursor, ceiling)
      case _ => Step.Idle

  private def prune(from: BigInt, ceiling: BigInt): Step =
    val bodyKeys = Vector.newBuilder[IndexedSeq[Byte]]
    val receiptKeys = Vector.newBuilder[IndexedSeq[Byte]]
    val txKeys = Vector.newBuilder[IndexedSeq[Byte]]
    var blocks = 0
    var visited = 0
    var bytes = 0L
    var rows = 0
    var n = from
    while n < ceiling && visited < limits.maxVisited && blocks < limits.maxBlocks && bytes < limits.maxBytes &&
      rows < limits.maxRows
    do
      stores.blockNumbers.get(n).foreach { hash =>
        val key = hash.toIndexedSeq
        val body = stores.dataSource.get(Namespaces.BodyNamespace, key)
        val receipts = stores.dataSource.get(Namespaces.ReceiptsNamespace, key)
        if body.isDefined || receipts.isDefined then
          blocks += 1
          bytes += body.fold(0)(_.size).toLong + receipts.fold(0)(_.size).toLong
          body.foreach(_ => bodyKeys += key)
          receipts.foreach(_ => receiptKeys += key)
          body.foreach { raw =>
            stores.bodies.valueDeserializer(raw).transactionList.foreach { tx =>
              val txKey = tx.hash.value.toIndexedSeq
              // only the row this block owns: a side block's row may have been taken over by a canonical block
              if stores.txMapping.get(txKey).exists(_.blockHash == hash) then
                txKeys += txKey
                rows += 1
            }
          }
      }
      n += 1
      visited += 1
    val batch = DataSourceBatchUpdate(
      stores.dataSource,
      Array(
        DataSourceUpdate(Namespaces.BodyNamespace, bodyKeys.result(), Nil),
        DataSourceUpdate(Namespaces.ReceiptsNamespace, receiptKeys.result(), Nil),
        DataSourceUpdate(Namespaces.TransactionMappingNamespace, txKeys.result(), Nil)
      )
    ).and(appState.putHistoryPruneCursor(n))
    kill.at(HistoryKillPoints.Point.InsideBatch)
    batch.commit()
    kill.at(HistoryKillPoints.Point.AfterBatch)
    HistoryMetrics.pruned(blocks.toLong, bytes, rows.toLong, n)
    Step.Pruned(blocks, bytes, rows, cursor = n)

  /** The end (decision 5 (c)): when the cursor has reached the cutoff, one synced write removes the cursor and records
    * `history.earliest` with the cutoff's number and hash, the positive record that everything below is pruned.
    *
    * The marker is also what says, to [[HistoryRange.lowestHeld]], that the history from it is held. So it is written
    * only where it claims no more than is known: where a marker is recorded already (a prune never lowers it), or where
    * L is at or below the cutoff already (the pivot cutoff P + 1 is L itself). A prune that ends while the backfill has
    * yet to fill `[cutoff, L)` leaves the marker alone, and the backfill's own end write records it: what the marker
    * says is then true.
    */
  def finish(): Boolean =
    lock.held("the end of the history prune") {
      (appState.getHistoryCutoff(), appState.getHistoryPruneCursor()) match
        case (Some(cutoff), Some(cursor)) if cursor >= cutoff.number =>
          kill.at(HistoryKillPoints.Point.BeforeEndWrite)
          val marker = appState.getHistoryEarliest()
          val claimsNoMore =
            marker.isDefined || HistoryRange.lowestHeld(HistoryRange.evidence(appState)) <= cutoff.number
          val earliest: DataSourceBatchUpdate =
            if !claimsNoMore || marker.exists(_ > cutoff.number) then appState.emptyBatchUpdate
            else appState.putHistoryEarliest(cutoff.number, cutoff.hash)
          appState.removeHistoryPruneCursor().and(earliest).commitSync()
          appState.historyRange.refresh()
          log.info(
            "[HISTORY-PRUNE] pruned: no body, receipt or transaction-index row below {} is left; compaction follows",
            cutoff.describe
          )
          kill.at(HistoryKillPoints.Point.AfterEndWrite)
          true
        case _ => false
    }

object HistoryPruner:

  /** go-ethereum's `FullImmutabilityThreshold`: the prune stays this far below the head. */
  val ImmutabilityThreshold: Int = 90000

  /** What bounds a batch, and so how long the lock is held for it (worst case: `maxVisited` reads of the number index,
    * `maxBlocks` of bodies and receipts, `maxRows` of the index, then one write): a batch ends at whichever is reached
    * first, after at least one block.
    */
  final case class Limits(
      maxBlocks: Int = 64,
      maxVisited: Int = 1024,
      maxBytes: Long = 8L * 1024 * 1024,
      maxRows: Int = 2048
  )

  enum Begin:
    /** Nothing to prune. */
    case Idle(why: String)

    /** The cutoff is not the chain's, or its header is not stored: the pruner stops (ERROR). */
    case Refused(why: String)

    /** The prune is on: `from` is the first block it visits. A resume is `resumed`. */
    case Begun(resumed: Boolean, from: BigInt, cutoff: HistoryCutoff)

  enum Step:
    case Idle

    /** The intent is not acknowledged yet: nothing was deleted. */
    case NotAcknowledged

    /** The pruner was stopped. */
    case Stopped

    /** The cursor is at the cutoff: [[HistoryPruner.finish]] is next. */
    case Reached

    /** The head is not 90,000 blocks past the cursor yet: nothing to delete until it moves on. */
    case Waiting(cursor: BigInt, ceiling: BigInt)

    /** One batch written. */
    case Pruned(blocks: Int, bytes: Long, txRows: Int, cursor: BigInt)
