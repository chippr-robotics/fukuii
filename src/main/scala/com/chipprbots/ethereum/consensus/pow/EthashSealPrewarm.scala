package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderPoWError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.VerificationPool

/** The Ethash seal check of one header against its epoch's light cache: `hashimotoLight`, then the mix hash and the
  * difficulty (Yellow Paper 4.3.4; core-geth `consensus/ethash/consensus.go` `verifySeal`). The one implementation: the
  * import thread runs it inline in [[validators.EthashBlockHeaderValidator]], and [[EthashSealPrewarm]] runs it on its
  * own threads ahead of the import.
  *
  * The caller has refused a difficulty of 0 or below (`HeaderDifficultyError`) before it gets here.
  */
object EthashSeal:

  def check(header: BlockHeader, cache: EthashLightCache): Either[BlockHeaderError, BlockHeaderValid] =
    val proofOfWork = EthashUtils.hashimotoLight(
      crypto.kec256(BlockHeader.getEncodedWithoutNonce(header)),
      header.nonce.toArray[Byte],
      cache.dagSize,
      cache.cache
    )
    val mixMatches = proofOfWork.mixHash == header.mixHash.value
    if mixMatches && EthashUtils.checkDifficulty(header.difficulty.value, proofOfWork)
    then Right(BlockHeaderValid)
    else Left(HeaderPoWError)

/** Ethash seals checked ahead of the import, in parallel (B-1049).
  *
  * '''Why.''' Regular sync validates each block on the one import thread, the seal last, before it executes it
  * (`BlockExecution.executeAndValidateEach`). The seal check is about 4 ms of CPU per header, more than half of what an
  * import costs on ETC at low heights, and nothing else ran beside it. core-geth checks the seals of a batch on
  * `runtime.GOMAXPROCS` workers before it inserts the chain (`consensus/ethash/consensus.go`, `VerifyHeaders`).
  *
  * '''What changes and what does not.''' Only where the arithmetic runs. When a batch is picked, [[prewarm]] makes one
  * cell per header and has a worker compute it. When the import thread reaches the seal of that header,
  * `EthashBlockHeaderValidator` [[take]]s the cell: a computed cell gives its result, a cell a worker is computing is
  * waited for, and a cell no worker has started is computed by the import thread itself. A header with no cell is
  * checked inline, as before. So every seal is checked, by [[EthashSeal.check]], exactly once, and the import thread
  * reaches it at the same point, after the header's other rules: which block fails, with which error, and what the
  * importer does about it are unchanged. A cell is the result of a pure function of the header and its epoch's cache,
  * keyed by the header's hash and the ECIP-1099 block, and holds the header, which [[take]] compares, so a cell is
  * never used for a header other than its own.
  *
  * '''The caches.''' A prewarm reads light caches with [[EthashCacheProvider.builtCache]] only: a header whose epoch's
  * cache is not built and held is not prewarmed, and the import thread checks it inline and builds that cache as it
  * always did. So the prewarm never builds a cache, never changes which epochs the provider holds (two), and cannot be
  * made to build one by a block number a peer claims (the import refuses such a header on its number before it reaches
  * the seal). At an epoch boundary the first batch of the new epoch is checked inline; the next is prewarmed.
  *
  * '''Bounds.''' At most `capacity` cells, the oldest dropped first: a dropped cell means an inline check. A cell whose
  * header is never imported (the batch failed before it) is dropped the same way.
  *
  * @param caches
  *   the light caches, the seal validator's ([[EthashCacheProvider.shared]] in [[EthashSealPrewarm.shared]])
  * @param executor
  *   where the cells are computed; tests run them on the calling thread or hold them
  * @param check
  *   [[EthashSeal.check]]; tests count its calls
  */
final class EthashSealPrewarm(
    caches: EthashCacheProvider,
    executor: Executor,
    capacity: Int = EthashSealPrewarm.DefaultCapacity,
    check: (BlockHeader, EthashLightCache) => Either[BlockHeaderError, BlockHeaderValid] = EthashSeal.check
):
  require(capacity >= 1, s"capacity must be at least 1, was $capacity")

  import EthashSealPrewarm.SealKey

  final private class Cell(val header: BlockHeader, cache: EthashLightCache):
    // Scala 3 lazy vals are thread-safe: the first reader computes, a reader meanwhile waits; a compute that throws
    // leaves it uncomputed, and the next reader computes again.
    lazy val result: Either[BlockHeaderError, BlockHeaderValid] = check(header, cache)

  // Insertion order, the oldest dropped past `capacity`. Guarded by `this`: a few operations per block, not per hash.
  // `capacity` read through a local: inside the LinkedHashMap subclass the name would also reach HashMap's own member.
  private val maxCells: Int = capacity
  private val cells: java.util.LinkedHashMap[SealKey, Cell] =
    new java.util.LinkedHashMap[SealKey, Cell]():
      override def removeEldestEntry(eldest: java.util.Map.Entry[SealKey, Cell]): Boolean = size() > maxCells

  /** Cells held: made by [[prewarm]] and not yet taken or dropped. */
  def held: Int = synchronized(cells.size())

  /** Makes a cell for each header of `headers` whose epoch's light cache is built and held, and hands it to a worker.
    * Returns immediately; returns how many cells it made. A header that already has a cell, or whose difficulty is 0 or
    * below, or whose number is not a non-negative Long, gets none (the import thread checks it inline, as before).
    */
  def prewarm(headers: Seq[BlockHeader])(implicit blockchainConfig: BlockchainConfig): Int =
    val ecip1099 = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    // The held epochs, read once. A header's seed is computed only for an epoch held, so the cost is bounded by the
    // epochs this node already checks, whatever number a header claims.
    val heldEpochs = caches.heldEpochs.map(_._1).toSet
    // Per (epoch, after ECIP-1099): the cache, if held and built. An epoch number alone is ambiguous across ECIP-1099.
    val cacheFor = mutable.Map.empty[(Long, Boolean), Option[EthashLightCache]]
    var made = 0
    headers.foreach { header =>
      val number = header.number.value
      if header.difficulty.value.signum > 0 && number.signum >= 0 && number.isValidLong then
        val n = number.toLong
        val epoch = EthashUtils.epoch(n, ecip1099)
        if heldEpochs.contains(epoch) then
          val variant = (epoch, n >= ecip1099)
          val cache = cacheFor.getOrElseUpdate(variant, caches.builtCache(epoch, EthashUtils.seed(n, ecip1099)))
          cache.foreach { c =>
            val key = SealKey(header.hash.value, ecip1099)
            val cell = new Cell(header, c)
            val added = synchronized(cells.putIfAbsent(key, cell) == null)
            if added then
              made += 1
              try executor.execute(() => compute(key, cell))
              catch case _: RejectedExecutionException => () // the cell stays: the import thread computes it
          }
    }
    made

  /** The seal result of `header`, if [[prewarm]] made a cell for it: computed by a worker, waited for if a worker is
    * computing it, or computed here if none has started. The cell is removed. None if there is no cell (the caller
    * checks inline).
    */
  def take(header: BlockHeader)(implicit
      blockchainConfig: BlockchainConfig
  ): Option[Either[BlockHeaderError, BlockHeaderValid]] =
    val key = SealKey(header.hash.value, blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong)
    val cell = synchronized(if cells.isEmpty then null else cells.remove(key))
    if cell == null || cell.header != header then None else Some(cell.result)

  /** Drops the cells of `headers`, headers that will not be imported (B-1092: the offline import's read-ahead, for the
    * blocks after one that failed, or present already). A worker that has not started a dropped cell computes nothing
    * for it; a header checked later with no cell is checked inline, as one never prewarmed.
    */
  def release(headers: Seq[BlockHeader])(implicit blockchainConfig: BlockchainConfig): Unit =
    val ecip1099 = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    val keys = headers.map(header => SealKey(header.hash.value, ecip1099))
    synchronized(if !cells.isEmpty then keys.foreach(key => cells.remove(key)))

  // A worker computes a cell only while it is held: one taken or dropped meanwhile is the import thread's, or no one's.
  private def compute(key: SealKey, cell: Cell): Unit =
    val stillHeld = synchronized(cells.get(key) eq cell)
    if stillHeld then
      try
        val _ = cell.result
      catch case NonFatal(_) => () // not kept: the import thread computes it again, and meets the same failure

object EthashSealPrewarm:

  /** Cells held at most: some batches of the fetcher's, and a few ommers each. */
  final val DefaultCapacity: Int = 4096

  final private case class SealKey(headerHash: ByteString, ecip1099Block: Long)

  /** The process's prewarm, on [[EthashCacheProvider.shared]], the seal validator's caches, computed on the
    * [[com.chipprbots.ethereum.utils.VerificationPool]] (cores - 1 threads, shared with sender recovery; the import
    * thread keeps its core).
    */
  lazy val shared: EthashSealPrewarm = new EthashSealPrewarm(EthashCacheProvider.shared, VerificationPool.urgent)
