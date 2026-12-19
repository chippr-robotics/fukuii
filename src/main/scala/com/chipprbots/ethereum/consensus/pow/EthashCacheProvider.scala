package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

/** An epoch's Ethash light cache: what `EthashUtils.hashimotoLight` needs for a header of that epoch.
  *
  * @param cache
  *   `EthashUtils.makeCache(epoch, seed)`. Shared between threads: never write to it.
  * @param dagSize
  *   `EthashUtils.dagSize(epoch)`, the full dataset's size in bytes.
  */
final case class EthashLightCache(epoch: Long, seed: ByteString, cache: Array[Int], dagSize: Long)

/** The light caches of the most recent `maxEpochs` epochs asked for (spec 031 S1, research R-04).
  *
  * The seal validator (`EthashBlockHeaderValidator`) and, from spec 031 S4, the pool's share verification both read the
  * caches from here, so an epoch's cache (16–70 MiB, seconds to build) is built once per process.
  *
  * '''Key.''' An entry is keyed by its epoch number and its seed, like core-geth's `lru.get` keys on `epochLength +
  * epoch`. The epoch number alone is ambiguous across ECIP-1099: the number halves at the activation (ETC 389 -> 195,
  * Mordor 83 -> 42), so a pre-fork and a post-fork epoch can share a number while their seeds, and so their caches,
  * differ.
  *
  * '''Concurrency.''' A miss installs a cell for the epoch with one compare-and-set; the cell's cache is built on the
  * first read, outside the atomic update. Concurrent first callers therefore find the same cell and wait for its one
  * build; a caller whose compare-and-set loses the race drops its own cell before anything is built and reads again. A
  * build that throws leaves the cell empty, and the next reader builds again.
  *
  * '''Eviction.''' At most `maxEpochs` cells, the oldest inserted dropped first; a hit does not reorder (as the
  * validator's previous private cache did). A cell dropped while a caller still builds or reads it stays valid for that
  * caller.
  *
  * @param build
  *   `EthashUtils.makeCache`; tests inject a counting or failing builder.
  */
final class EthashCacheProvider(
    maxEpochs: Int = EthashCacheProvider.MaxEpochs,
    build: (Long, ByteString) => Array[Int] = EthashUtils.makeCache
):
  require(maxEpochs >= 1, s"maxEpochs must be at least 1, was $maxEpochs")

  final private class Cell(val epoch: Long, val seed: ByteString):
    // The built cache, once `value` has returned it: what `built` reads without waiting for, or starting, a build.
    @volatile private var done: EthashLightCache = null

    // Scala 3 lazy vals are thread-safe: one reader builds, the others wait; a build that throws is retried.
    lazy val value: EthashLightCache =
      val v = EthashLightCache(epoch, seed, build(epoch, seed), EthashUtils.dagSize(epoch))
      done = v
      v

    def built: Option[EthashLightCache] = Option(done)

  private val cells: AtomicReference[List[Cell]] = new AtomicReference(Nil)

  /** The light cache of the epoch of `blockNumber`, with the epoch length ECIP-1099 gives it. */
  def forBlock(blockNumber: Long, ecip1099ActivationBlock: Long): EthashLightCache =
    forEpoch(
      EthashUtils.epoch(blockNumber, ecip1099ActivationBlock),
      EthashUtils.seed(blockNumber, ecip1099ActivationBlock)
    )

  /** The light cache of `epoch` with `seed`, built now if it is not held. */
  def forEpoch(epoch: Long, seed: ByteString): EthashLightCache = cellFor(epoch, seed).value

  /** The light cache of `epoch` with `seed` if it is held and built, and None otherwise. Never builds, never waits for a
    * build, and never inserts or evicts: the seal prewarm (B-1049) reads caches through this, so that it cannot change
    * which epochs are held or start a build on a block number a peer claimed.
    */
  def builtCache(epoch: Long, seed: ByteString): Option[EthashLightCache] =
    cells.get().find(c => c.epoch == epoch && c.seed == seed).flatMap(_.built)

  /** The `(epoch, seed)` pairs held, newest first. */
  def heldEpochs: List[(Long, ByteString)] = cells.get().map(c => (c.epoch, c.seed))

  @tailrec
  private def cellFor(epoch: Long, seed: ByteString): Cell =
    val current = cells.get()
    current.find(c => c.epoch == epoch && c.seed == seed) match
      case Some(cell) => cell
      case None =>
        val fresh = new Cell(epoch, seed)
        // A cell whose build throws stays in the list, unbuilt, and keeps its slot until it is evicted; its next reader
        // builds again.
        if cells.compareAndSet(current, (fresh :: current).take(maxEpochs)) then fresh
        else cellFor(epoch, seed) // lost the race: `fresh` was never built; look again

object EthashCacheProvider:

  /** Epochs held: the current one and the one before or after it. */
  final val MaxEpochs: Int = 2

  /** The one provider of the process: the seal validator's (`EthashBlockHeaderValidator`, an object used by every
    * proof-of-work validation) and, through `NodeBuilder`, the pool's.
    */
  val shared: EthashCacheProvider = new EthashCacheProvider()
