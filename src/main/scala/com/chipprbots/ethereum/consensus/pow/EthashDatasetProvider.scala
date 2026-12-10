package com.chipprbots.ethereum.consensus.pow

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*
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
  * '''Hysteresis (B-784).''' The next epoch, once taken on, is kept while the head is within `lookahead +
  * releaseMargin` blocks of the boundary, so a reorg that moves the head back and forth across the `lookahead` line
  * does not release a DAG being generated and take it on again.
  *
  * '''Retry backoff (B-784).''' A generation that fails is not taken on again at every head: the epoch waits
  * `retryBackoff`, doubled at each further failure up to [[EthashDatasetProvider.MaxBackoffDoublings]] doublings.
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
  * @param releaseMargin
  *   blocks past `lookahead` within which a next epoch already taken on is kept (B-784 hysteresis); by default
  *   `lookahead`
  * @param retryBackoff
  *   how long an epoch whose generation failed waits before it is generated again (B-784)
  * @param nanoTime
  *   the clock of the retry backoff
  * @param deleteFile
  *   deletes a released DAG file, `true` if it was there; tests block or fail it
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
    segmentShift: Int = EthashDagFile.DefaultSegmentShift,
    releaseMargin: Long = -1L,
    retryBackoff: FiniteDuration = EthashDatasetProvider.DefaultRetryBackoff,
    nanoTime: () => Long = () => System.nanoTime(),
    deleteFile: Path => Boolean = Files.deleteIfExists
) extends Logger:
  import EthashDatasetProvider.*

  require(lookahead >= 0, s"lookahead must be at least 0, was $lookahead")

  private val margin: Long = if releaseMargin < 0 then lookahead else releaseMargin

  // Guarded by `this`. `held`: wanted epochs, in the order they were taken on; `None` until the DAG is ready.
  private var held: Vector[(Key, Option[EthashDataset])] = Vector.empty
  private var generating: Set[Key] = Set.empty
  // epochs whose generation failed: the failures in a row, and when the next attempt may start
  private var failed: Map[Key, (Int, Long)] = Map.empty
  // DAG files being deleted, outside the lock: no generation of one is launched until its delete is done
  private var deleting: Set[Path] = Set.empty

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
    val previousIfHeld =
      if nearBoundary || start == 0 then Vector.empty else Vector(keyOf(start - 1, ecip1099ActivationBlock))
    // the next epoch, once taken on, stays while the head is within the release margin past lookahead (hysteresis)
    val nextIfHeld =
      if !nearBoundary && boundary - headNumber <= lookahead + margin then
        Vector(keyOf(boundary, ecip1099ActivationBlock))
      else Vector.empty
    val wanted = takeOn ++ previousIfHeld ++ nextIfHeld
    val now = nanoTime()
    val (toGenerate, toDelete) = synchronized {
      val (keep, release) = held.partition { case (k, _) => wanted.contains(k) }
      held = keep
      // a backoff matters only for an epoch generated now: one released, or kept only while held, loses it
      failed = failed.filter((k, _) => takeOn.contains(k))
      val deletes = release.flatMap { case (k, ready) => ready.flatMap(ds => claimDelete(k, ds.dag.path)) }
      val missing = takeOn.filterNot(k => held.exists(_._1 == k))
      held = held ++ missing.map(_ -> None)
      // every wanted epoch not ready and not generating, unless its last generation failed within its backoff or its
      // file is being deleted
      val notReady = takeOn.filter(k => held.exists((key, ready) => key == k && ready.isEmpty))
      val launch =
        notReady.filterNot(k => generating.contains(k) || backingOff(k, now) || deleting.contains(pathOf(k)))
      generating = generating ++ launch
      (launch, deletes)
    }
    // generations first: a launched epoch never uses a path claimed above, and a delete that fails cannot stop them;
    // every claimed path is deleted, and its claim let go, whatever a launch throws
    try launchAll(toGenerate)
    finally deleteAll(toDelete)

  /** Queues the generation of `keys`, already marked `generating`, on `executor`. */
  private def launchAll(keys: Vector[Key]): Unit =
    // every key was put in `generating` before this runs: a fatal error queueing one key must not abort the loop and
    // leave the later keys "generating" with no task, so the first fatal error is rethrown after the loop
    var fatalError: Option[VirtualMachineError] = None
    keys.foreach { k =>
      try executor.execute(() => generate(k))
      catch
        case ex: Throwable =>
          // a rejected task (an executor shut down or full) must not leave the epoch "generating" for ever; it waits its
          // backoff like a failed generation
          synchronized {
            generating -= k
            held = held.filterNot(_._1 == k)
            recordFailure(k)
          }
          log.error(s"DAG of epoch ${k.epoch} could not be queued for generation", ex)
          ex match
            case fatal: VirtualMachineError => if fatalError.isEmpty then fatalError = Some(fatal)
            case _                          => ()
    }
    fatalError.foreach(fatal => throw fatal)

  /** The DAG of the epoch of `blockNumber` if it is held and ready, else `None`. Never blocks. */
  def lookup(blockNumber: Long, ecip1099ActivationBlock: Long): Option[EthashDataset] =
    lookupKey(keyOf(blockNumber, ecip1099ActivationBlock))

  /** The DAG of `epoch` with `seed` if it is held and ready, else `None`: a job's own epoch, as a light cache is looked
    * up (B-784). Never blocks.
    */
  def lookup(epoch: Long, seed: ByteString): Option[EthashDataset] = lookupKey(Key(epoch, seed))

  private def lookupKey(key: Key): Option[EthashDataset] =
    synchronized(held.collectFirst { case (`key`, ready) => ready }.flatten)

  /** The held epochs, oldest first, with whether each DAG is ready. */
  def heldEpochs: Vector[(Long, Boolean)] = synchronized(held.map { case (k, ready) => (k.epoch, ready.isDefined) })

  private def generate(key: Key): Unit =
    val path = dagDir.resolve(EthashDagFile.fileName(key.seed))
    // every outcome, an Error included, reaches the completion below, so the epoch is never left "generating"
    val result =
      try Success(openOrGenerate(key, path, numItemsOf(key.epoch)))
      catch case ex: Throwable => Failure(ex)
    val toDelete = synchronized {
      generating -= key
      val index = held.indexWhere(_._1 == key)
      result match
        case Failure(_) => recordFailure(key)
        case Success(_) => failed -= key
      result match
        case Success(dag) if index >= 0 =>
          held = held.updated(index, key -> Some(EthashDataset(key.epoch, key.seed, dag, dag.sizeBytes)))
          log.info("DAG of epoch {} ready: {} ({} bytes)", key.epoch, path, dag.sizeBytes)
          None
        case Success(_) =>
          // released while it was generated
          claimDelete(key, path)
        case Failure(ex) =>
          // an onHead after the backoff takes the epoch on again
          if index >= 0 then held = held.patch(index, Nil, 1)
          log.error(s"DAG of epoch ${key.epoch} could not be made in $path; retrying after a backoff", ex)
          None
    }
    deleteAll(toDelete)
    result match
      case Failure(fatal: VirtualMachineError) => throw fatal
      case _                                   => ()

  // called holding `this`
  private def recordFailure(key: Key): Unit =
    val failures = failed.get(key).fold(1)(_._1 + 1)
    val wait = retryBackoff * (1L << (failures - 1).min(MaxBackoffDoublings))
    failed += key -> (failures, nanoTime() + wait.toNanos)

  // called holding `this`
  private def backingOff(key: Key, now: Long): Boolean = failed.get(key).exists((_, retryAt) => now - retryAt < 0)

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

  private def pathOf(key: Key): Path = dagDir.resolve(EthashDagFile.fileName(key.seed))

  /** Claims `path` for deletion unless a held epoch other than `key` uses it. Called holding `this`; the delete itself
    * ([[delete]]) runs after the lock is let go, and until it is done no generation of the path is launched, so a
    * delete never removes a file a new generation made.
    */
  private def claimDelete(key: Key, path: Path): Option[(Key, Path)] =
    val sharedPath = held.exists { case (k, _) => k != key && pathOf(k) == path }
    Option.when(!sharedPath && !deleting.contains(path)) {
      deleting += path
      key -> path
    }

  /** Runs every claimed delete, even after one throws (a fatal error), so no claim is left behind; the first throwable
    * goes on up after the last.
    */
  private def deleteAll(claimed: Iterable[(Key, Path)]): Unit =
    var first: Option[Throwable] = None
    claimed.foreach { c =>
      try delete(c)
      catch case ex: Throwable => if first.isEmpty then first = Some(ex)
    }
    first.foreach(ex => throw ex)

  /** Deletes a claimed file, outside the lock. A failed delete (Windows refuses to delete a mapped file) is logged and
    * left: it must not escape `onHead` or a generation task. The claim is let go whatever happens, a fatal error
    * included, so the path is never blocked for ever.
    *
    * An epoch taken on again while its file was deleted was not launched then (its path was claimed); it is launched
    * here, once the delete is done, rather than at the next head. After a fatal error it is not: it stays held and not
    * generating, so the next [[onHead]] launches it.
    */
  private def delete(claimed: (Key, Path)): Unit =
    val (key, path) = claimed
    try
      try if deleteFile(path) then log.info("Deleted the DAG file of epoch {}: {}", key.epoch, path)
      catch case NonFatal(ex) => log.warn(s"Could not delete the DAG file of epoch ${key.epoch}: $path", ex)
    finally synchronized(deleting -= path)
    val relaunch = synchronized {
      val now = nanoTime()
      val again = held.collect {
        case (k, None)
            if pathOf(k) == path && !generating.contains(k) && !backingOff(k, now) && !deleting.contains(path) =>
          k
      }
      generating = generating ++ again
      again
    }
    launchAll(relaunch)

object EthashDatasetProvider:

  /** The wait before a failed epoch is generated again, at its first failure. */
  val DefaultRetryBackoff: FiniteDuration = 1.minute

  /** The backoff doubles at each failure in a row, at most this many times (×32). */
  val MaxBackoffDoublings: Int = 5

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
