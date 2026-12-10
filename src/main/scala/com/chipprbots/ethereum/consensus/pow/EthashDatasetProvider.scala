package com.chipprbots.ethereum.consensus.pow

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor

import org.apache.pekko.util.ByteString

import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.pow.miners.EthashDagFile
import com.chipprbots.ethereum.consensus.pow.miners.MappedDag
import com.chipprbots.ethereum.utils.Logger

/** An epoch's full Ethash dataset (the DAG), memory-mapped: what `EthashUtils.hashimoto` needs for a header of that
  * epoch, through `dag.item`. `dagSize` is the DAG's size in bytes (`EthashUtils.dagSize(epoch)` for a full DAG).
  */
final case class EthashDataset(epoch: Long, seed: ByteString, dag: MappedDag, dagSize: Long)

/** The full DAGs of the current and the next epoch, shared by everything that hashes with a full DAG (spec 031 S1,
  * research R-04; the pool's full-DAG share verification from S4).
  *
  * Unlike the miner's `EthashDAGManager` (one epoch, its previous file deleted at once), this keeps two epochs around a
  * boundary, so a job issued just before the boundary is still verified with its own epoch's DAG just after it:
  *
  *   - far from a boundary, the current epoch and, if it is held, the one just before it;
  *   - within `lookahead` blocks of the next boundary, the current and the next epoch. Taking the next epoch on is the
  *     rotation: the previous epoch is released then, not at the boundary.
  *
  * The next epoch is the epoch of the first block after the boundary, from `EthashUtils.epoch`/`seed`, so the ECIP-1099
  * changeover is followed (the epoch number drops: ETC 389 -> 195, Mordor 83 -> 42). An epoch is keyed by its number
  * and its seed, as [[EthashCacheProvider]] keys a light cache.
  *
  * The DAGs are `EthashDagFile`s in `dagDir`, named `full-R23-<seed[0..8]>`. A file found there for an epoch is reused
  * when its size, magic and sampled items check out against the light cache; otherwise the epoch's DAG is generated
  * into it, off the caller's thread on `executor`. Only a file of an epoch this provider held and then released is
  * deleted, and never while another held epoch uses that path. A DAG released while it is generated is deleted when the
  * generation ends.
  *
  * [[onHead]] drives the rotation; [[lookup]] is non-blocking and serves only a DAG that is ready, so a caller falls
  * back to the light cache meanwhile. Both are safe from any thread.
  *
  * '''Shared directory.''' The miner's `EthashDAGManager` deletes its previous epoch's file in its own `ethash-dir`. If
  * the two share a directory, each may delete a file the other maps (the mapping stays valid on Linux; only the reuse
  * on a restart is lost). A user of this provider (S4) gives it its own directory or one owner for both.
  *
  * @param lookahead
  *   blocks before a boundary at which the next epoch's DAG is generated
  * @param executor
  *   where a DAG is generated (several minutes and one core for a modern epoch); never the import or sync pools
  * @param numItemsOf
  *   items in an epoch's DAG: `EthashUtils.dagSize(epoch) / 64`; tests give tiny DAGs
  * @param lightCache
  *   an epoch's light cache, from which the DAG is generated and a found file checked: by default the one the seal
  *   validator shares ([[EthashCacheProvider.shared]]), so a cache is not built twice
  */
final class EthashDatasetProvider(
    dagDir: Path,
    lookahead: Long,
    executor: Executor,
    numItemsOf: Long => Int = epoch => (EthashUtils.dagSize(epoch) / EthashUtils.HASH_BYTES).toInt,
    lightCache: (Long, ByteString) => Array[Int] = (epoch, seed) =>
      EthashCacheProvider.shared.forEpoch(epoch, seed).cache,
    segmentShift: Int = EthashDagFile.DefaultSegmentShift
) extends Logger:
  import EthashDatasetProvider.*

  require(lookahead >= 0, s"lookahead must be at least 0, was $lookahead")

  // Guarded by `this`. `held`: wanted epochs, in the order they were taken on; `None` until the DAG is ready.
  private var held: Vector[(Key, Option[EthashDataset])] = Vector.empty
  private var generating: Set[Key] = Set.empty

  /** Moves the held epochs to `headNumber`: takes the current epoch (and, near the boundary, the next) on, generating
    * what is missing in the background, and releases the rest.
    */
  def onHead(headNumber: Long, ecip1099ActivationBlock: Long): Unit =
    val current = keyOf(headNumber, ecip1099ActivationBlock)
    val boundary = nextBoundary(headNumber, ecip1099ActivationBlock)
    val nearBoundary = boundary - headNumber <= lookahead
    val takeOn =
      if nearBoundary then Vector(current, keyOf(boundary, ecip1099ActivationBlock)) else Vector(current)
    // far from the boundary the previous epoch is kept while it is held, never taken on again
    val start = epochStart(headNumber, ecip1099ActivationBlock)
    val keepIfHeld =
      if nearBoundary || start == 0 then Vector.empty else Vector(keyOf(start - 1, ecip1099ActivationBlock))
    val wanted = takeOn ++ keepIfHeld
    val toGenerate = synchronized {
      val (keep, release) = held.partition { case (k, _) => wanted.contains(k) }
      held = keep
      release.foreach { case (k, ready) => ready.foreach(ds => deleteUnlessHeld(k, ds.dag.path)) }
      val missing = takeOn.filterNot(k => held.exists(_._1 == k))
      held = held ++ missing.map(_ -> None)
      val launch = missing.filterNot(generating.contains)
      generating = generating ++ launch
      launch
    }
    toGenerate.foreach { k =>
      try executor.execute(() => generate(k))
      catch
        case ex: Throwable =>
          // a rejected task (an executor shut down or full) must not leave the epoch "generating" for ever
          synchronized {
            generating -= k
            held = held.filterNot(_._1 == k)
          }
          log.error(s"DAG of epoch ${k.epoch} could not be queued for generation", ex)
          ex match
            case fatal: VirtualMachineError => throw fatal
            case _                          => ()
    }

  /** The DAG of the epoch of `blockNumber` if it is held and ready, else `None`. Never blocks. */
  def lookup(blockNumber: Long, ecip1099ActivationBlock: Long): Option[EthashDataset] =
    val key = keyOf(blockNumber, ecip1099ActivationBlock)
    synchronized(held.collectFirst { case (`key`, ready) => ready }.flatten)

  /** The held epochs, oldest first, with whether each DAG is ready. */
  def heldEpochs: Vector[(Long, Boolean)] = synchronized(held.map { case (k, ready) => (k.epoch, ready.isDefined) })

  private def generate(key: Key): Unit =
    val path = dagDir.resolve(EthashDagFile.fileName(key.seed))
    // every outcome, an Error included, reaches the completion below, so the epoch is never left "generating"
    val result =
      try Success(openOrGenerate(key, path, numItemsOf(key.epoch)))
      catch case ex: Throwable => Failure(ex)
    synchronized {
      generating -= key
      val index = held.indexWhere(_._1 == key)
      result match
        case Success(dag) if index >= 0 =>
          held = held.updated(index, key -> Some(EthashDataset(key.epoch, key.seed, dag, dag.sizeBytes)))
          log.info("DAG of epoch {} ready: {} ({} bytes)", key.epoch, path, dag.sizeBytes)
        case Success(_) =>
          // released while it was generated
          deleteUnlessHeld(key, path)
        case Failure(ex) =>
          // the next onHead takes the epoch on again
          if index >= 0 then held = held.patch(index, Nil, 1)
          log.error(s"DAG of epoch ${key.epoch} could not be made in $path", ex)
    }
    result match
      case Failure(fatal: VirtualMachineError) => throw fatal
      case _                                   => ()

  /** The DAG file at `path` if it checks out against the light cache, else a new one generated into it. */
  private def openOrGenerate(key: Key, path: Path, numItems: Int): MappedDag =
    lazy val cache = lightCache(key.epoch, key.seed)
    val reused =
      if !Files.exists(path) then None
      else
        EthashDagFile.open(path, numItems, segmentShift) match
          case Failure(ex) =>
            log.warn("DAG file {} is unusable, regenerating it: {}", path, ex.getMessage)
            None
          case Success(dag) =>
            EthashDagFile.sampleMismatch(dag, cache, segmentShift) match
              case None =>
                log.info("Reusing DAG file {} for epoch {}", path, key.epoch)
                Some(dag)
              case Some(index) =>
                log.warn("DAG file {} disagrees with the light cache at item {}, regenerating it", path, index)
                None
    reused.getOrElse {
      log.info("Generating the DAG of epoch {} into {} ({} items)", key.epoch, path, numItems)
      EthashDagFile.generate(path, cache, numItems, _ => ())
      EthashDagFile.open(path, numItems, segmentShift).get
    }

  /** Deletes `path` unless a held epoch other than `key` uses it. Called holding `this`, so that no generation of the
    * same path can be taken on between the check and the delete. A failed delete (Windows refuses to delete a mapped
    * file) is logged and left: it must not escape `onHead` or a generation task.
    */
  private def deleteUnlessHeld(key: Key, path: Path): Unit =
    val sharedPath = held.exists { case (k, _) => k != key && dagDir.resolve(EthashDagFile.fileName(k.seed)) == path }
    if !sharedPath then
      try if Files.deleteIfExists(path) then log.info("Deleted the DAG file of epoch {}: {}", key.epoch, path)
      catch case NonFatal(ex) => log.warn(s"Could not delete the DAG file of epoch ${key.epoch}: $path", ex)

object EthashDatasetProvider:

  final private case class Key(epoch: Long, seed: ByteString)

  private def keyOf(blockNumber: Long, ecip1099ActivationBlock: Long): Key =
    Key(EthashUtils.epoch(blockNumber, ecip1099ActivationBlock), EthashUtils.seed(blockNumber, ecip1099ActivationBlock))

  private def epochLength(blockNumber: Long, ecip1099ActivationBlock: Long): Long =
    if blockNumber < ecip1099ActivationBlock then EthashUtils.EPOCH_LENGTH_BEFORE_ECIP_1099.toLong
    else EthashUtils.EPOCH_LENGTH_AFTER_ECIP_1099.toLong

  private def epochStart(blockNumber: Long, ecip1099ActivationBlock: Long): Long =
    val length = epochLength(blockNumber, ecip1099ActivationBlock)
    (blockNumber / length) * length

  /** The first block of the epoch after `blockNumber`'s: the next multiple of the epoch length, or the ECIP-1099
    * activation if that comes first.
    */
  private[pow] def nextBoundary(blockNumber: Long, ecip1099ActivationBlock: Long): Long =
    val next = epochStart(blockNumber, ecip1099ActivationBlock) + epochLength(blockNumber, ecip1099ActivationBlock)
    if blockNumber < ecip1099ActivationBlock then math.min(next, ecip1099ActivationBlock) else next
