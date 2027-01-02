package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.SyncIO
import cats.effect.std.Semaphore

import scala.annotation.tailrec
import scala.collection.mutable

import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.FilterManager.LogFilter
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.ledger.BloomFilter
import com.chipprbots.ethereum.utils.Logger

/** The scans over blocks that `eth_getLogs` and log filters are answered by (B-1338). They run on the blocking pool and
  * not in [[FilterManager]], so that a wide one holds up no other filter call.
  *
  * How many run at once is bounded, in two lanes: a range of at most [[LogScans.NarrowRange]] blocks (a poll of a
  * filter, an application that follows the head) does not wait behind the wide ones. A scan asks between two blocks
  * whether it is still wanted: it stops when its caller is gone or its time is up.
  */
final private[jsonrpc] class LogScans(blockchainReader: BlockchainReader, maxWideScans: Int) extends Logger:
  import LogScans.*

  private val narrow = Semaphore.in[SyncIO, IO](NarrowScansAtOnce.toLong).unsafeRunSync()
  private val wide = Semaphore.in[SyncIO, IO](maxWideScans.max(1).toLong).unsafeRunSync()

  /** The logs of blocks `from` .. `to` that `filter` matches, then `pending`.
    *
    * @param maxLogs
    *   the most logs the answer may have, 0 for any number: a scan that passes it ends there
    * @param gone
    *   set when nobody waits for the answer any more
    * @param timeUp
    *   ends when the answer is due; it covers the wait for a lane and the scan
    * @param onTimeUp
    *   told once the scan has been told that its time is up; a test waits on it
    */
  def run(
      filter: LogFilter,
      from: BigInt,
      to: BigInt,
      pending: Seq[TxLog],
      maxLogs: Int,
      gone: AtomicBoolean,
      timeUp: IO[Unit],
      onTimeUp: () => Unit = () => ()
  ): IO[Either[JsonRpcError, Seq[TxLog]]] =
    val lane = if to - from < NarrowRange then narrow else wide
    IO(new AtomicBoolean(false))
      .flatMap { late =>
        val stop = () => gone.get || late.get
        val scanned = lane.permit.use(_ => IO.blocking(scan(filter, from, to, pending, maxLogs, stop)))
        // `late` is set before the race cancels the scan: a blocking one cannot be cancelled, and ends by itself
        IO.race(scanned, timeUp *> IO { late.set(true); onTimeUp() })
          .map(_.left.getOrElse(Left(JsonRpcError.RequestTimeout)))
      }
      .handleErrorWith { t =>
        IO(log.error(s"Log scan of blocks $from to $to failed", t)).as(Left(JsonRpcError.InternalError))
      }

  /** The range is read as it goes, one block by number after another, and not from one view of the chain: a
    * reorganisation during the scan shows the new branch for the heights not read yet. A block whose header, receipts
    * or body is missing is a hole and refuses the range: an answer is never cut short or skips a block.
    */
  private def scan(
      filter: LogFilter,
      from: BigInt,
      to: BigInt,
      pending: Seq[TxLog],
      maxLogs: Int,
      stop: () => Boolean
  ): Either[JsonRpcError, Seq[TxLog]] =
    val wanted = bloomBytes(filter)
    val found = Vector.newBuilder[TxLog]

    def over(count: Int): Boolean = maxLogs > 0 && count > maxLogs

    def notHeld(number: BigInt, what: String): Left[JsonRpcError, Nothing] =
      log.debug("Log range refused: block {} has no {} stored", number, what)
      Left(JsonRpcError.BlockBodyNotFound)

    @tailrec
    def recur(number: BigInt, count: Int): Either[JsonRpcError, Int] =
      if over(count) then Left(JsonRpcError.TooManyLogs(maxLogs))
      else if number > to then Right(count)
      else if stop() then Left(JsonRpcError.RequestTimeout)
      else
        blockchainReader.getBlockHeaderByNumber(number) match
          case Some(header) if wanted.isEmpty || BloomFilter.containsAnyOf(header.logsBloom.value, wanted) =>
            blockchainReader.getReceiptsByHash(header.hash) match
              case Some(receipts) =>
                blockchainReader.getBlockBodyByHash(header.hash) match
                  case Some(body) =>
                    val added = appendLogs(filter, Block(header, body), receipts, found)
                    recur(number + 1, count + added)
                  case None => notHeld(number, "body")
              case None => notHeld(number, "receipts")
          case Some(_) => recur(number + 1, count)
          case None    => notHeld(number, "header")

    recur(from, 0).flatMap { count =>
      if over(count + pending.size) then Left(JsonRpcError.TooManyLogs(maxLogs))
      else
        found ++= pending
        Right(found.result())
    }

object LogScans:
  /** The widest range that does not wait behind wide scans. */
  val NarrowRange: Int = 256

  /** How many such ranges are read at once. */
  val NarrowScansAtOnce: Int = 16

  private def bloomBytes(filter: LogFilter): Seq[ByteString] =
    filter.address.map(_.map(_.bytes)).getOrElse(Nil) ++ filter.topics.flatten

  private def topicsMatch(logTopics: Seq[ByteString], filterTopics: Seq[Seq[ByteString]]): Boolean =
    logTopics.size >= filterTopics.size &&
      filterTopics.zip(logTopics).forall { case (filter, log) => filter.isEmpty || filter.contains(log) }

  /** Appends to `out` the logs of `block` that `filter` matches, in their order, and says how many. */
  def appendLogs(
      filter: LogFilter,
      block: Block,
      receipts: Seq[Receipt],
      out: mutable.Builder[TxLog, ?]
  ): Int =
    val wanted = bloomBytes(filter)
    // indexed once: the body's list is read for every matching log
    lazy val transactions = block.body.transactionList.toVector
    var blockLogIndex = 0
    var added = 0
    receipts.iterator.zipWithIndex.foreach { case (receipt, txIndex) =>
      if wanted.isEmpty || BloomFilter.containsAnyOf(receipt.logsBloomFilter.value, wanted) then
        receipt.logs.iterator.zipWithIndex.foreach { case (log, localIdx) =>
          if filter.address.forall(_.contains(log.loggerAddress)) && topicsMatch(log.logTopics, filter.topics) then
            out += TxLog(
              logIndex = blockLogIndex + localIdx,
              transactionIndex = txIndex,
              transactionHash = transactions(txIndex).hash.value,
              blockHash = block.header.hash.value,
              blockNumber = block.header.number.value,
              address = log.loggerAddress,
              data = log.data,
              topics = log.logTopics,
              // uint64 bit pattern -> unsigned BigInt; see BlockResponse.scala for the sign-extension bug this avoids.
              blockTimestamp = Some(block.header.unixTimestamp.toUnsignedBigInt)
            )
            added += 1
        }
      blockLogIndex += receipt.logs.size
    }
    added
