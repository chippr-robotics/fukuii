package com.chipprbots.ethereum.db.storage.history

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation

/** The transaction-index window (spec 018 C9 d10, V-W8): `fukuii.history.transactions = W` keeps the transactions of
  * the most recent W blocks in the index `l` (go-ethereum's `--history.transactions`); 0, the default, is every held
  * block and deletes nothing. The index is one row per transaction, about 1.16 billion on Sepolia.
  *
  * A background un-indexer, driven in bounded batches like the prune and under the same lock ([[HistoryLock]], V-B7),
  * keeps a tail `history.txindex.tail`, the first block whose rows are in the index:
  *   - it deletes the rows of the blocks below `head + 1 - W`, each only if its stored block hash is the block being
  *     un-indexed (the compare-hash rule), and advances the tail in the same batch;
  *   - when W grows, or is set back to 0, it indexes again below its tail, downward, down to the new window or to the
  *     earliest block held, as go-ethereum does: otherwise "0 = every held block" would be false.
  * A lookup by hash below the window answers null once its row is gone, as go-ethereum's does. The backfill stores the
  * bodies below the window without their rows
  * ([[com.chipprbots.ethereum.domain.BlockchainWriter.storeBackfilledBlockBody]]).
  *
  * Every batch is atomic with its tail, so a kill resumes from the tail and ends where an uninterrupted run ends.
  */
final class TxIndexWindow(
    stores: HistoryStores,
    window: () => BigInt,
    lock: HistoryLock = HistoryLock.Unlocked,
    limits: TxIndexWindow.Limits = TxIndexWindow.Limits(),
    kill: HistoryKillPoints = HistoryKillPoints.None
):
  import TxIndexWindow.*

  private val log = LoggerFactory.getLogger(getClass)

  private def appState = stores.appState

  /** The first block whose rows the window keeps, with the head at `head`: `head + 1 - W`, at least 1. */
  def windowTail(head: BigInt, w: BigInt): BigInt = (head + 1 - w).max(1)

  /** One batch, if any is due. */
  def step(): Step =
    val w = window()
    // with no window and no tail nothing was ever un-indexed: the default does nothing, reads nothing
    if w == 0 && appState.getHistoryTxIndexTail().isEmpty then Step.Idle
    else
      lock.held("a batch of the transaction-index window") {
        val head = appState.getBestBlockNumber()
        val floor = appState.getHistoryCutoff().fold(BigInt(1))(_.number).max(1)
        val held = appState.historyRange.current.earliest.max(1)
        val tail = appState.getHistoryTxIndexTail()
        if w == 0 then reindex(tail.get, held, stopAtEarliest = true)
        else
          val want = windowTail(head, w)
          val from = tail.getOrElse(floor).max(floor)
          if want > from then unindex(from, want)
          else if tail.exists(_ > want.max(held)) then reindex(tail.get, want.max(held), stopAtEarliest = false)
          else Step.Idle
      }

  /** Deletes the rows of the canonical blocks `[from, want)`, a batch of them, and sets the tail past them. */
  private def unindex(from: BigInt, want: BigInt): Step =
    val txKeys = Vector.newBuilder[IndexedSeq[Byte]]
    var rows = 0
    var visited = 0
    var blocks = 0
    var n = from
    while n < want && visited < limits.maxVisited && blocks < limits.maxBlocks && rows < limits.maxRows do
      stores.blockNumbers.get(n).foreach { hash =>
        stores.bodies.get(hash).foreach { body =>
          blocks += 1
          body.transactionList.foreach { tx =>
            val key = tx.hash.value.toIndexedSeq
            if stores.txMapping.get(key).exists(_.blockHash == hash) then
              txKeys += key
              rows += 1
          }
        }
      }
      n += 1
      visited += 1
    val batch = DataSourceBatchUpdate(
      stores.dataSource,
      Array(DataSourceUpdate(Namespaces.TransactionMappingNamespace, txKeys.result(), Nil))
    ).and(appState.putHistoryTxIndexTail(n))
    kill.at(HistoryKillPoints.Point.InsideIndexBatch)
    batch.commit()
    kill.at(HistoryKillPoints.Point.AfterIndexBatch)
    HistoryMetrics.unindexed(rows.toLong, n)
    Step.Unindexed(rows, tail = n)

  /** Indexes again the canonical blocks below `tail`, downward, to `target`: the rows of the block take the transaction
    * hashes over (the canonical block owns its row). A block whose body is not held ends the descent: below it nothing
    * is held to index.
    */
  private def reindex(tail: BigInt, target: BigInt, stopAtEarliest: Boolean): Step =
    val puts = Vector.newBuilder[(IndexedSeq[Byte], IndexedSeq[Byte])]
    var rows = 0
    var blocks = 0
    var visited = 0
    var n = tail
    var reachedTarget = n <= target
    var noBody = false
    while !reachedTarget && !noBody && visited < limits.maxVisited && blocks < limits.maxBlocks && rows < limits.maxRows
    do
      val next = n - 1
      val body = stores.blockNumbers.get(next).flatMap(hash => stores.bodies.get(hash).map(hash -> _))
      body match
        case None => noBody = true
        case Some((hash, b)) =>
          blocks += 1
          b.transactionList.zipWithIndex.foreach { case (tx, index) =>
            puts += (tx.hash.value.toIndexedSeq -> stores.txMapping.valueSerializer(
              TransactionLocation(hash, index)
            ))
            rows += 1
          }
          n = next
          reachedTarget = n <= target
      visited += 1
    // done with the descent when the target is reached, or when nothing below is held; a window of 0 then has no tail
    val done = reachedTarget || noBody
    if blocks == 0 && !stopAtEarliest then Step.Idle
    else writeReindexed(puts.result(), n, rows, done, stopAtEarliest)

  private def writeReindexed(
      puts: Vector[(IndexedSeq[Byte], IndexedSeq[Byte])],
      n: BigInt,
      rows: Int,
      done: Boolean,
      stopAtEarliest: Boolean
  ): Step =
    val tailWrite =
      if done && stopAtEarliest then appState.removeHistoryTxIndexTail()
      else appState.putHistoryTxIndexTail(n)
    val batch = DataSourceBatchUpdate(
      stores.dataSource,
      Array(DataSourceUpdate(Namespaces.TransactionMappingNamespace, Nil, puts))
    ).and(tailWrite)
    kill.at(HistoryKillPoints.Point.InsideIndexBatch)
    batch.commit()
    kill.at(HistoryKillPoints.Point.AfterIndexBatch)
    HistoryMetrics.reindexed(rows.toLong, n)
    if done then log.info("[HISTORY-PRUNE] the transaction index is whole from block {} again", n)
    Step.Reindexed(rows, tail = n, done = done)

object TxIndexWindow:

  /** What bounds a batch (see [[HistoryPruner.Limits]]). */
  final case class Limits(maxBlocks: Int = 64, maxVisited: Int = 1024, maxRows: Int = 2048)

  enum Step:
    /** Nothing is due. */
    case Idle

    /** The rows of some blocks below the window were deleted; the tail is now `tail`. */
    case Unindexed(rows: Int, tail: BigInt)

    /** The rows of some blocks were written again below the tail; `done` when no more is to be indexed. */
    case Reindexed(rows: Int, tail: BigInt, done: Boolean)
