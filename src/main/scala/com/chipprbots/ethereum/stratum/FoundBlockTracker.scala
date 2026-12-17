package com.chipprbots.ethereum.stratum

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.parseOpt
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.BlockState
import com.chipprbots.ethereum.stratum.events.EventOutbox.FoundChange
import com.chipprbots.ethereum.stratum.events.OutboxError
import com.chipprbots.ethereum.stratum.events.PoolEventBody

/** A block the pool found (data-model § FoundBlock): `status` None while no checkpoint has judged it (`pending`).
  *
  * @param depth
  *   the depth of the last checkpoint that judged it
  * @param settled
  *   judged at `status-final-depth`: no longer followed, kept for `pool_foundBlocks`
  */
final case class FoundBlock(
    blockHash: ByteString,
    height: BigInt,
    sessionId: String,
    login: Address,
    worker: String,
    foundAt: Long,
    status: Option[BlockState],
    depth: Long,
    settled: Boolean
):
  /** `pool_foundBlocks`' `status`: `pending` until a checkpoint judged it. */
  def statusLabel: String = status.fold("pending")(_.label)

/** Follows the pool's found blocks until `status-final-depth` (spec 031 S7, research R-13).
  *
  * On each head, a block whose depth (head − its height) passed a checkpoint of {1, 7, 32, 64, 128} not yet judged (the
  * ones below `finalDepth`, and `finalDepth` itself) is judged:
  *   - canonical: the chain's hash at its height is its hash;
  *   - uncle: its hash is in the ommers of the canonical block at a height n+1 … n+7 (`includedIn` that block's hash);
  *   - otherwise orphaned.
  *
  * Each judgement is a `block.status`, so a status that changes is always told, at the next checkpoint; heads that jump
  * past several checkpoints are judged once, at the deepest. Judged at `finalDepth`, a block is settled: no longer
  * followed, kept (the last `maxKept`) for `pool_foundBlocks`.
  *
  * Every change is written to the outbox's `f` column family in the batch of the `block.*` event that makes it, so a
  * restart resumes from what consumers were told ([[com.chipprbots.ethereum.stratum.events.EventOutbox.foundAtOpen]]).
  */
final class FoundBlockTracker(
    append: (PoolEventBody, Seq[FoundChange]) => Future[Either[OutboxError, Long]],
    chain: FoundBlockTracker.Chain,
    finalDepth: Int,
    restored: Seq[FoundBlock] = Nil,
    maxKept: Int = FoundBlockTracker.MaxKept
):
  import FoundBlockTracker.*

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[FoundBlockTracker])

  require(finalDepth >= 1, s"finalDepth must be at least 1, was $finalDepth")

  /** The depths at which a block is judged: the standard ones below `finalDepth`, then `finalDepth`. */
  val checkpoints: Vector[Long] = (Checkpoints.filter(_ < finalDepth) :+ finalDepth.toLong).distinct

  // by height, then hash: the order of `f`'s keys
  private val blocks = mutable.TreeMap.empty[(BigInt, ByteString), FoundBlock](using
    Ordering.Tuple2(using Ordering.BigInt, Ordering.by[ByteString, String](b => Hex.toHexString(b.toArray)))
  )
  restored.foreach(b => blocks.update(b.height -> b.blockHash, b))

  // Read without the lock (the gauge at each scrape, the TUI at each poll): written under it, by found and onHead, in a
  // finally, so they mirror `blocks` even when an append or a read of the chain throws.
  @volatile private var counts: Map[String, Int] = countFollowing()
  @volatile private var orphanings: (Long, Option[(BigInt, ByteString)]) = (0L, None)
  @volatile private var newestFound: Option[FoundBlock] = blocks.valuesIterator.maxByOption(_.foundAt)

  private def countFollowing(): Map[String, Int] =
    blocks.valuesIterator.filter(!_.settled).toVector.groupMapReduce(_.statusLabel)(_ => 1)(_ + _)

  /** A block handed to import: its `block.found` is committed (with its `f` record) before it is published. Idempotent
    * per block (height and hash): a block already held is not told again, and keeps its status; that call answers
    * `Right(0L)`, a seq no event has (seqs start at 1), and is logged at WARN (B-897).
    *
    * The block is held only once the outbox took its event: an append that throws holds nothing, and one whose commit
    * fails (`Left`) is let go again, so a retry of the same block is told, never taken for a repeat.
    */
  def found(event: PoolEventBody.BlockFound, foundAt: Long): Future[Either[OutboxError, Long]] = synchronized {
    val key = event.height -> event.blockHash
    if blocks.contains(key) then
      log.warn(
        s"block.found of block ${event.height} (${Hex.toHexString(event.blockHash.toArray)}) was told already: " +
          "not told again"
      )
      Future.successful(Right(0L))
    else
      val block =
        FoundBlock(event.blockHash, event.height, event.sessionId, event.login, event.worker, foundAt, None, 0L, false)
      try
        // the block counts toward maxKept, though it is held only once the append returns
        val committed = append(event, Seq(put(block)) ++ evictions(adding = 1))
        blocks.update(key, block)
        // the newest by foundAt, as at the start: a block handed in late does not displace a later one
        newestFound = (newestFound.toSeq :+ block).maxByOption(_.foundAt)
        committed.foreach {
          case Left(_)  => letGo(key, block)
          case Right(_) => ()
        }(using ExecutionContext.parasitic)
        committed
      finally counts = countFollowing()
  }

  // a found block whose commit failed: no longer held, where it is still the one held
  private def letGo(key: (BigInt, ByteString), block: FoundBlock): Unit = synchronized {
    if blocks.get(key).exists(_ eq block) then
      blocks.remove(key)
      counts = countFollowing()
      newestFound = blocks.valuesIterator.maxByOption(_.foundAt)
  }

  /** The chain's head is now `head`. */
  def onHead(head: BigInt): Unit = synchronized {
    try judgeAll(head)
    finally counts = countFollowing()
  }

  private def judgeAll(head: BigInt): Unit =
    blocks.values.filter(!_.settled).toVector.foreach { block =>
      val depth = head - block.height
      checkpoints.filter(c => c <= depth && c > block.depth).lastOption.foreach { checkpoint =>
        val (status, includedIn) = judge(block, head)
        val settled = checkpoint >= finalDepth
        val next = block.copy(status = Some(status), depth = checkpoint, settled = settled)
        blocks.update(next.height -> next.blockHash, next)
        if status == BlockState.Orphaned && !block.status.contains(BlockState.Orphaned) then
          orphanings = (orphanings._1 + 1, Some(block.height -> block.blockHash))
        append(
          PoolEventBody.BlockStatus(block.blockHash, block.height, status, depth.toLong, includedIn),
          Seq(put(next)) ++ evictions()
        ).foreach {
          // not committed: consumers are not told, and a restart judges the block again from its last f record
          case Left(error) =>
            log.error(
              s"The block.status of found block ${block.height} (${Hex.toHexString(block.blockHash.toArray)}) at " +
                s"depth $checkpoint was not committed: $error"
            )
          case Right(_) => ()
        }(using ExecutionContext.parasitic)
      }
    }

  /** `pool_foundBlocks`: from `fromHeight` up, at most `limit`, lowest first. */
  def snapshot(fromHeight: Option[BigInt], limit: Int): Seq[FoundBlock] = synchronized {
    blocks.valuesIterator.filter(b => fromHeight.forall(b.height >= _)).take(limit).toVector
  }

  /** The blocks not yet settled, by `pool_foundBlocks`' status: `stratum_found_block_status`. A volatile read: the lock
    * is not taken, so a scrape or the TUI's poll never waits on a judgement.
    */
  def followingByStatus: Map[String, Int] = counts

  /** How many judgements turned a block `orphaned` since the tracker opened, and the last block they turned (height,
    * hash): the TUI's orphan alert. A volatile read, as [[followingByStatus]].
    */
  def orphaned: (Long, Option[(BigInt, ByteString)]) = orphanings

  /** The block found last, as it was found (its status then): the Overview's stratum row. A volatile read. */
  def newest: Option[FoundBlock] = newestFound

  /** The blocks not yet settled: the found blocks still followed, not the blocks found in total (those settled at
    * `status-final-depth` are no longer counted; the total is `app_stratum_blocks_found_total`).
    */
  def following: Int = synchronized(blocks.valuesIterator.count(!_.settled))

  private def judge(block: FoundBlock, head: BigInt): (BlockState, Option[ByteString]) =
    if chain.canonicalHash(block.height).contains(block.blockHash) then (BlockState.Canonical, None)
    else
      val nephews = (BigInt(1) to UncleGenerations).iterator
        .map(block.height + _)
        .takeWhile(_ <= head)
        .flatMap(chain.canonicalHash)
      nephews.find(nephew => chain.ommersOf(nephew).contains(block.blockHash)) match
        case Some(nephew) => (BlockState.Uncle, Some(nephew))
        case None         => (BlockState.Orphaned, None)

  // the oldest settled blocks past maxKept: forgotten, and their f records removed in the same batch
  private def evictions(adding: Int = 0): Seq[FoundChange] =
    val over = blocks.size + adding - maxKept
    if over <= 0 then Nil
    else
      val gone = blocks.valuesIterator.filter(_.settled).take(over).toVector
      gone.foreach(b => blocks.remove(b.height -> b.blockHash))
      gone.map(b => FoundChange.Remove(key(b)))

object FoundBlockTracker:

  /** The depths of research R-13. */
  val Checkpoints: Vector[Long] = Vector(1L, 7L, 32L, 64L, 128L)

  /** An uncle is included at most this many blocks after its height. */
  val UncleGenerations: Int = 7

  /** The found blocks kept for `pool_foundBlocks`, followed or settled. */
  val MaxKept: Int = 1000

  /** What the tracker reads of the chain. */
  trait Chain:
    /** The canonical block's hash at `height`, if the node holds one. */
    def canonicalHash(height: BigInt): Option[ByteString]

    /** The hashes of the ommers the block `hash` includes. */
    def ommersOf(hash: ByteString): Seq[ByteString]

  /** The `f` key of a block: its height (8 bytes, big-endian), then its hash. */
  def key(block: FoundBlock): Array[Byte] =
    ByteBuffer.allocate(8 + block.blockHash.length).putLong(block.height.toLong).put(block.blockHash.toArray).array()

  def put(block: FoundBlock): FoundChange = FoundChange.Put(key(block), encode(block))

  def encode(block: FoundBlock): Array[Byte] =
    compact(
      render(
        JObject(
          "sessionId" -> JString(block.sessionId),
          "login" -> JString(block.login.toString),
          "worker" -> JString(block.worker),
          "foundAt" -> JLong(block.foundAt),
          "status" -> JString(block.statusLabel),
          "depth" -> JLong(block.depth),
          "settled" -> JBool(block.settled)
        )
      )
    ).getBytes(StandardCharsets.UTF_8)

  /** The block of an `f` record; None where it cannot be read (logged by the caller, never fatal). */
  def decode(key: Array[Byte], value: Array[Byte]): Option[FoundBlock] =
    for
      json <- parseOpt(new String(value, StandardCharsets.UTF_8))
      if key.length > 8
      height = BigInt(ByteBuffer.wrap(key, 0, 8).getLong)
      hash = ByteString(key.drop(8))
      sessionId <- (json \ "sessionId").extractOpt
      login <- (json \ "login") match
        case JString(s) => Try(Address(s)).toOption
        case _          => None
      worker <- (json \ "worker").extractOpt
      foundAt <- (json \ "foundAt") match
        // nosemgrep: fukuii.bigint-from-untrusted (a record this node wrote to its own store)
        case JInt(n)  => Some(n.toLong)
        case JLong(n) => Some(n)
        case _        => None
      status <- (json \ "status") match
        case JString("pending") => Some(None)
        case JString(s)         => BlockState.values.find(_.label == s).map(Some(_))
        case _                  => None
      depth <- (json \ "depth") match
        // nosemgrep: fukuii.bigint-from-untrusted (a record this node wrote to its own store)
        case JInt(n)  => Some(n.toLong)
        case JLong(n) => Some(n)
        case _        => None
      settled <- (json \ "settled") match
        case JBool(b) => Some(b)
        case _        => None
    yield FoundBlock(hash, height, sessionId, login, worker, foundAt, status, depth, settled)

  extension (v: JValue)
    private def extractOpt: Option[String] = v match
      case JString(s) => Some(s)
      case _          => None
