package com.chipprbots.ethereum.domain

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

import scala.collection.mutable
import scala.util.control.NonFatal

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder

import com.chipprbots.ethereum.utils.BlockchainConfig

/** Transaction senders, recovered once each, ahead of the import where possible (B-1050).
  *
  * '''Two stores.''' `inFlight` holds one memoised cell per transaction handed to [[prewarm]] and not yet asked for:
  * the cell's lazy value is the recovery, computed by a pool worker, or by the first caller of [[sender]] if no worker
  * has started it. `recovered` holds the senders that were asked for (or recovered inline), as the sender cache did
  * before: a bounded LRU.
  *
  * '''No duplicate work, no race.''' [[sender]] looks in `inFlight` first. A cell found there is joined: its value if a
  * worker computed it, a wait if a worker is computing it, and a computation on the caller's thread if none started (the
  * worker then finds it computed). Only a transaction with no cell and no recovered sender is recovered inline, as
  * before. A worker computes a cell only while it is held. So a transaction's sender is computed at most once while its
  * cell is held. A cell leaves `inFlight` only when it is asked for (its sender then goes to `recovered`) or when it is
  * dropped past `capacity`, oldest first: one prewarmed for a block that was dropped and never imported is released that
  * way.
  *
  * '''Same result.''' A cell computes `recover`, the function the inline path calls, with the chain config it was
  * prewarmed under; both stores are keyed by the transaction's hash and the chain id (#1629), so a caller under another
  * chain id never sees it. An unrecoverable signature gives None either way: a None from a cell is handed to the caller
  * as it is, and is not stored in `recovered`, as before.
  *
  * @param urgent
  *   where cells for the batch being imported now are computed
  * @param ahead
  *   where cells for blocks still waiting in the fetcher are computed (after any urgent work)
  * @param capacity
  *   cells held at most: transactions prewarmed and not yet asked for, which the fetcher's ready queue bounds
  * @param recoveredCapacity
  *   senders kept after they were asked for
  * @param recover
  *   the recovery (`SignedTransaction.calculateSender`); tests count its calls
  */
final private[ethereum] class SenderRecoveries(
    urgent: Executor,
    ahead: Executor,
    capacity: Int,
    recoveredCapacity: Long,
    recover: (SignedTransaction, BlockchainConfig) => Option[Address],
    chunkSize: Int = SenderRecoveries.ChunkSize
):
  require(capacity >= 1, s"capacity must be at least 1, was $capacity")

  import SenderRecoveries.Key

  final private class Cell(tx: SignedTransaction, config: BlockchainConfig):
    // Scala 3 lazy vals are thread-safe: the first reader computes, a reader meanwhile waits.
    lazy val sender: Option[Address] = recover(tx, config)

  private val recovered: Cache[Key, Address] =
    CacheBuilder.newBuilder().maximumSize(recoveredCapacity).build()

  // Insertion order, the oldest dropped past `capacity`. Guarded by `this`: one short critical section per transaction.
  private val inFlight: java.util.LinkedHashMap[Key, Cell] =
    new java.util.LinkedHashMap[Key, Cell]() {
      override def removeEldestEntry(eldest: java.util.Map.Entry[Key, Cell]): Boolean = size() > capacity
    }

  /** Cells held: prewarmed and not yet asked for. */
  def held: Int = synchronized(inFlight.size())

  /** The sender of `tx`, recovered from its signature: joined from its cell if [[prewarm]] made one, else from the
    * senders already recovered, else recovered here.
    */
  def sender(tx: SignedTransaction)(implicit blockchainConfig: BlockchainConfig): Option[Address] =
    val key = Key(tx.hash, blockchainConfig.chainId.value)
    val cell = synchronized(if inFlight.isEmpty then null else inFlight.get(key))
    if cell != null then
      val result = cell.sender
      result.foreach(address => recovered.put(key, address))
      synchronized {
        if inFlight.get(key) eq cell then inFlight.remove(key)
      }
      result
    else
      Option(recovered.getIfPresent(key)).orElse {
        val result = recover(tx, blockchainConfig)
        result.foreach(address => recovered.put(key, address))
        result
      }

  /** Makes a cell for each transaction of `bodies` with an ECDSA signature whose sender is neither recovered nor in a
    * cell, and has the pool compute them, `chunkSize` to a task, on `urgent` or `ahead`. Returns at once, with how many
    * cells it made.
    */
  def prewarm(bodies: Seq[BlockBody], isUrgent: Boolean)(implicit blockchainConfig: BlockchainConfig): Int =
    val chainId = blockchainConfig.chainId.value
    val fresh = mutable.ArrayBuffer.empty[(Key, Cell)]
    bodies.foreach { body =>
      body.transactionList.foreach { tx =>
        if SenderRecoveries.isRecovered(tx) then
          val key = Key(tx.hash, chainId)
          if recovered.getIfPresent(key) == null then
            synchronized {
              if !inFlight.containsKey(key) then
                val cell = new Cell(tx, blockchainConfig)
                val _ = inFlight.put(key, cell)
                fresh += (key -> cell)
            }
      }
    }
    val executor = if isUrgent then urgent else ahead
    fresh.grouped(chunkSize).foreach { group =>
      val chunk = group.toVector
      try executor.execute(() => chunk.foreach(compute))
      catch case _: RejectedExecutionException => () // the cells stay: their callers compute them
    }
    fresh.size

  // A worker computes a cell only while it is held: one asked for meanwhile is its caller's, one dropped is no one's.
  private def compute(entry: (Key, Cell)): Unit =
    val (key, cell) = entry
    val stillHeld = synchronized(inFlight.get(key) eq cell)
    if stillHeld then
      try
        val _ = cell.sender
      catch case NonFatal(_) => () // not kept: its caller computes it again, and meets the same failure

object SenderRecoveries:

  /** Transactions per pool task: scheduling overhead against spreading a block over the cores. */
  final val ChunkSize: Int = 50

  final private case class Key(txHash: TxHash, chainId: BigInt)

  /** Whether `tx`'s sender is recovered from a signature: not an EIP-8141 frame transaction, whose sender is a field. */
  def isRecovered(tx: SignedTransaction): Boolean = tx.tx match
    case _: FrameTransaction => false
    case _                   => true
