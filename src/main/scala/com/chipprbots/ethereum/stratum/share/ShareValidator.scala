package com.chipprbots.ethereum.stratum.share

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashDataset
import com.chipprbots.ethereum.consensus.pow.EthashDatasetProvider
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.utils.ByteStringUtils

/** How a share's hashimoto was computed; `label` is the `stratum_verify_seconds` mode. */
enum VerificationMode(val label: String):
  /** From the epoch's light cache (`EthashCacheProvider`): about 3 ms per share, no DAG held. The default. */
  case Light extends VerificationMode("light")

  /** From the epoch's full DAG (`EthashDatasetProvider`), where it is ready; light otherwise. */
  case FullDag extends VerificationMode("full_dag")

object VerificationMode:
  /** `verification.mode`: `light`, or `full-dag` (`contracts/config.md`; `full` is accepted too). */
  def parse(name: String): Option[VerificationMode] = name.trim.toLowerCase match
    case "light"             => Some(Light)
    case "full-dag" | "full" => Some(FullDag)
    case _                   => None

/** A hashimoto of a job's seal hash and a nonce, and how it was computed. */
final case class Verified(proof: EthashProofOfWork, mode: VerificationMode)

/** What became of submitted work, and for a [[SubmitOutcome.Block]], the sealed header handed to import (spec 031 S7:
  * the `block.found` event's hash, nonce and mix hash; ES1 sends no mix digest, so only the validator knows it).
  */
final case class Judgement(outcome: SubmitOutcome, block: Option[BlockHeader] = None)

/** Where share outcomes and verification times go: the stratum metrics, or a test's own record. */
trait ShareRecorder:
  /** A submit judged `outcome`, on a job sent at share difficulty `credited`. */
  def share(outcome: SubmitOutcome, dialect: String, credited: BigInt): Unit

  /** One hashimoto took `nanos`. */
  def verified(mode: VerificationMode, nanos: Long): Unit

object ShareRecorder:
  val metrics: ShareRecorder = new ShareRecorder:
    def share(outcome: SubmitOutcome, dialect: String, credited: BigInt): Unit =
      StratumMetrics.share(outcome, dialect, credited)
    def verified(mode: VerificationMode, nanos: Long): Unit = StratumMetrics.verified(mode.label, nanos)

/** Verifies submitted stratum work (spec 031 S4, T047/T048; research R-04, R-05; forge's T045 analysis). No unverified
  * block reaches import.
  *
  * The checks, cheapest first:
  *   1. the job must still be taken, by the JobManager's registry ([[JobManager.Lookup]]); else stale (21);
  *   1. its `(job, nonce)` must be new: a nonce is marked on first sight, before it is verified, per job and across
  *      sessions (two sessions of one coinbase share its jobs); else duplicate (22). A job is keyed by its seal hash,
  *      not its id: a rebuild that changes nothing (a transaction announced and not included) issues a new id for the
  *      same header, and the same nonce on it is the same work. The marks are dropped once the job is stale by height
  *      (the JobManager's stale rule), and a job holds at most `maxSharesPerJob`. Only accepted work keeps its mark: an
  *      invalid or low-difficulty nonce is unmarked once judged, so junk sent under another's login cannot fill the set
  *      and have the real miner answered busy;
  *   1. a verification thread must be free or the queue below its bound; else busy (26), and the nonce is unmarked so
  *      the miner may send it again;
  *   1. on the verification threads (apart from import, sync and DAG generation, FR-017), the hashimoto of the job's
  *      own seal hash and the nonce, with the epoch and seed of the job's height (never the head's: a job issued before
  *      an epoch boundary is verified with its own epoch until it is stale);
  *   1. the recomputed mix digest must be the miner's, where the dialect sends one (EthProxy; EthereumStratum/1.0.0
  *      sends none); else invalid (23);
  *   1. the result must meet the share target the job was sent with, or the network target; else low difficulty (23). A
  *      floor (`min-share-difficulty`) above the network difficulty makes the share target the harder one, and a result
  *      between the two is still a block;
  *   1. a result above the network target is a share. One within it (`result ≤ ⌊2²⁵⁶ / d⌋`, [[Difficulty]]) seals the
  *      job's template with the nonce and the recomputed mix digest, and the sealed header must pass `sealCheck`, the
  *      header check `eth_submitWork` and import make; else invalid.
  *
  * '''One block per parent.''' The first verified block on a parent is handed to import (`SyncProtocol.MinedBlock`); a
  * later one on the same parent (an ASIC that finds two winning nonces on one job, or one job's twin) is a
  * [[SubmitOutcome.Sibling]], answered `true` and counted as a share. Safety valve: where the chain has not moved past
  * the parent `siblingRearm` after the first was handed over (import refused it), the next verified block on the parent
  * is handed over again. A block the chain already holds is a sibling too.
  *
  * Every accepted share (block, sibling, share) is credited the difficulty its job was sent with, never the difficulty
  * its result reached.
  *
  * @param pow
  *   the hashimoto of a job's seal hash and a nonce ([[ShareValidator.lightPow]] or [[ShareValidator.fullPow]])
  * @param sealCheck
  *   the import's header check of a sealed header
  * @param submitBlock
  *   hands a sealed block to import (`SyncProtocol.MinedBlock`)
  * @param isKnown
  *   whether the chain already holds a block
  * @param currentWorkNumber
  *   the number of the block work is made for now (the best block + 1): the stale rule's clock
  * @param verification
  *   the verification threads, from [[ShareValidator.verificationPool]]
  * @param nanoTime
  *   the clock of the sibling safety valve
  */
final class ShareValidator(
    lookup: JobId => Future[JobManager.LookupResult],
    pow: ShareValidator.Pow,
    sealCheck: BlockHeader => Either[String, Unit],
    submitBlock: Block => Unit,
    isKnown: BlockHash => Boolean,
    currentWorkNumber: () => BigInt,
    staleThreshold: Int,
    verification: ExecutorService,
    maxSharesPerJob: Int = ShareValidator.MaxSharesPerJob,
    siblingRearm: FiniteDuration = ShareValidator.SiblingRearm,
    nanoTime: () => Long = () => System.nanoTime(),
    recorder: ShareRecorder = ShareRecorder.metrics
)(using ExecutionContext):
  import ShareValidator.*

  require(maxSharesPerJob >= 1, s"maxSharesPerJob must be at least 1, was $maxSharesPerJob")

  private val log = LoggerFactory.getLogger(classOf[ShareValidator])

  // the nonces seen per live job, by its seal hash
  private val seen = new ConcurrentHashMap[ByteString, JobShares]()
  // the parents a block was handed to import for, with the block's number and when
  private val taken = new TrieMap[BlockHash, Claim]()
  // the current work number at the last prune
  private val prunedAt = new AtomicReference[BigInt](BigInt(-1))

  /** Judges `nonce` and `mixDigest` for `job`, sent at share difficulty `shareDifficulty`, from a session of `dialect`
    * (`ethproxy`, `es1`).
    */
  def submit(
      job: Job,
      nonce: ByteString,
      mixDigest: ByteString,
      shareDifficulty: BigInt,
      dialect: String = "ethproxy"
  ): Future[SubmitOutcome] = submitWork(job, nonce, Some(mixDigest), shareDifficulty, dialect)

  /** Judges `nonce` for `job` as [[submit]] does. `mixDigest` is the miner's, where its dialect sends one (EthProxy);
    * None where it sends none (EthereumStratum/1.0.0, spec 031 S5, research R-04): there is then no mix digest to
    * compare, and the recomputed one seals a block. Every other check is the same.
    */
  def submitWork(
      job: Job,
      nonce: ByteString,
      mixDigest: Option[ByteString],
      shareDifficulty: BigInt,
      dialect: String
  ): Future[SubmitOutcome] = submitJudged(job, nonce, mixDigest, shareDifficulty, dialect).map(_.outcome)

  /** [[submitWork]], with the sealed header of a block handed to import (S7: the `block.found` event). */
  def submitJudged(
      job: Job,
      nonce: ByteString,
      mixDigest: Option[ByteString],
      shareDifficulty: BigInt,
      dialect: String
  ): Future[Judgement] =
    lookup(job.id)
      .flatMap {
        case JobManager.Found(_) =>
          mark(job, nonce) match
            case Some(refused) => Future.successful(Judgement(refused))
            case None          => verify(job, nonce, mixDigest, shareDifficulty)
        case _ =>
          // its marks stay until the height prune: another live job id may share its seal hash
          Future.successful(Judgement(SubmitOutcome.Stale))
      }
      .map { judgement =>
        recorder.share(judgement.outcome, dialect, shareDifficulty)
        judgement
      }

  /** The jobs whose nonces are held, for tests. */
  private[share] def heldJobs: Int = seen.size

  private def verify(job: Job, nonce: ByteString, mixDigest: Option[ByteString], shareDifficulty: BigInt) =
    val promise = Promise[Judgement]()
    try
      verification.execute { () =>
        try
          val judgement = judge(job, nonce, mixDigest, shareDifficulty)
          val outcome = judgement.outcome
          // only work that was accepted keeps its mark: junk sent under another's login cannot fill the job's
          // bounded set and have the real miner answered busy (a repeat of junk is judged again, and counts toward
          // the session's invalid-share-limit)
          if outcome == SubmitOutcome.Invalid || outcome == SubmitOutcome.LowDifficulty then unmark(job, nonce)
          promise.success(judgement)
        catch
          case fault: Throwable =>
            // a check that failed (a cache that could not be built) did not judge the nonce: the miner may send it
            // again. The submit is always answered; only a VirtualMachineError goes on up the verification thread
            unmark(job, nonce)
            promise.tryFailure(fault)
            fault match
              case fatal: VirtualMachineError => throw fatal
              case _: InterruptedException    => Thread.currentThread.interrupt()
              case _                          => ()
        ()
      }
    catch
      case _: RejectedExecutionException =>
        unmark(job, nonce)
        promise.success(Judgement(SubmitOutcome.Busy))
    promise.future

  private def judge(
      job: Job,
      nonce: ByteString,
      mixDigest: Option[ByteString],
      shareDifficulty: BigInt
  ): Judgement =
    val started = System.nanoTime()
    val verified = pow(job, nonce)
    recorder.verified(verified.mode, System.nanoTime() - started)
    val result = Difficulty.resultOf(verified.proof.difficultyBoundary)
    // from the template's difficulty, not the job's 32-byte networkTarget: that is eth_getWork's, cropped to 0 at d = 1
    val networkTarget = Difficulty.target(job.template.block.header.difficulty.value)
    val shareTarget = Difficulty.target(shareDifficulty)
    // a dialect that sends no mix digest (ES1) has none to compare: the recomputed one seals the block below, and such a
    // block reaches import only through sealCheck, the import's own header check, which recomputes the mix again
    if mixDigest.exists(_ != verified.proof.mixHash) then Judgement(SubmitOutcome.Invalid)
    else if result > shareTarget.max(networkTarget) then Judgement(SubmitOutcome.LowDifficulty)
    else if result > networkTarget then Judgement(SubmitOutcome.Share)
    else
      val header = job.template.block.header.copy(nonce = nonce, mixHash = BlockHash(verified.proof.mixHash))
      sealCheck(header) match
        case Left(error) =>
          log.warn(
            "Stratum work for block {} (sealhash {}) meets the target and fails the header check: {}",
            header.number,
            ByteStringUtils.hash2string(job.sealHash),
            error
          )
          Judgement(SubmitOutcome.Invalid)
        case Right(()) =>
          val claimed = if isKnown(header.hash) then None else claim(job)
          if claimed.isEmpty then
            log.info(
              "Stratum block {} found for {} (sealhash {}): a sibling of the block already handed to import",
              header.number,
              job.coinbase,
              ByteStringUtils.hash2string(job.sealHash)
            )
            Judgement(SubmitOutcome.Sibling)
          else
            log.info(
              "Stratum block {} found for {} (sealhash {}): handed to import",
              header.number,
              job.coinbase,
              ByteStringUtils.hash2string(job.sealHash)
            )
            try submitBlock(job.template.block.copy(header = header))
            catch
              case fault: Throwable =>
                // not handed over: the parent is free again, so the next winning nonce is not taken for a sibling
                claimed.foreach(own => taken.remove(job.parentHash, own))
                throw fault
            // the event is the caller's, once this returns: nothing here may fail a block already handed over
            Judgement(SubmitOutcome.Block, Some(header))

  // the first verified block on a parent takes it; a later one only once the safety valve re-arms the parent: the
  // first was handed over `siblingRearm` ago, and the chain has not moved past the parent since
  private def claim(job: Job): Option[Claim] =
    prune()
    val now = nanoTime()
    val fresh = Claim(job.height, now)
    taken.putIfAbsent(job.parentHash, fresh) match
      case None => Some(fresh)
      case Some(first) =>
        val rearmed = now - first.atNanos >= siblingRearm.toNanos && currentWorkNumber() <= job.height
        if rearmed && taken.replace(job.parentHash, first, fresh) then
          log.warn(
            "Stratum block {} on parent {}: the chain has not moved {} after a block was handed to import; handing over another",
            job.height,
            ByteStringUtils.hash2string(job.parentHash.value),
            siblingRearm
          )
          Some(fresh)
        else None

  private def mark(job: Job, nonce: ByteString): Option[SubmitOutcome] =
    prune()
    val shares = seen.computeIfAbsent(job.sealHash, _ => new JobShares(job.height))
    if shares.nonces.contains(nonce) then Some(SubmitOutcome.Duplicate)
    // a job at its bound refuses more as busy: nothing about the nonce is judged, and nothing grows without bound
    else if shares.nonces.size >= maxSharesPerJob then Some(SubmitOutcome.Busy)
    else if !shares.nonces.add(nonce) then Some(SubmitOutcome.Duplicate)
    else None

  private def unmark(job: Job, nonce: ByteString): Unit =
    Option(seen.get(job.sealHash)).foreach(_.nonces.remove(nonce): Unit)

  // the stale rule of the JobManager and eth_submitWork: work on block n is stale once n + staleThreshold <= the
  // current work's number. Run once per current work number.
  private def prune(): Unit =
    val current = currentWorkNumber()
    if prunedAt.getAndSet(current) != current then
      def live(height: BigInt) = height >= current || height + staleThreshold > current
      seen.values.removeIf(shares => !live(shares.height)): Unit
      taken.filterInPlace((_, claim) => live(claim.number)): Unit

object ShareValidator:

  /** The hashimoto of a job's seal hash and a nonce. */
  type Pow = (Job, ByteString) => Verified

  /** The nonces held per job: at a 5 s share interval, a job's ~90 s of life (18 shares per session) and about 3,600
    * sessions on one coinbase.
    */
  val MaxSharesPerJob: Int = 1 << 16

  /** The sibling safety valve: about one ETC block time. */
  val SiblingRearm: FiniteDuration = 15.seconds

  final private class JobShares(val height: BigInt):
    val nonces: java.util.Set[ByteString] = ConcurrentHashMap.newKeySet[ByteString]()

  final private case class Claim(number: BigInt, atNanos: Long)

  /** The epoch and seed of the job's height (ECIP-1099 from `ecip1099BlockNumber`), never the head's. */
  def epochOf(job: Job, ecip1099BlockNumber: Long): (Long, ByteString) =
    val height = job.height.toLong
    (EthashUtils.epoch(height, ecip1099BlockNumber), EthashUtils.seed(height, ecip1099BlockNumber))

  /** The light-cache hashimoto, over `caches` (the process's shared light caches, spec 031 S1): the computation the
    * Ethash seal check makes, for the job's own epoch.
    */
  def lightPow(ecip1099BlockNumber: Long, caches: EthashCacheProvider = EthashCacheProvider.shared): Pow =
    (job, nonce) =>
      val (epoch, seed) = epochOf(job, ecip1099BlockNumber)
      val cache = caches.forEpoch(epoch, seed)
      Verified(
        EthashUtils.hashimotoLight(job.sealHash.toArray, nonce.toArray, cache.dagSize, cache.cache),
        VerificationMode.Light
      )

  /** The full-DAG hashimoto where the job's epoch's DAG is ready in `dataset` (looked up by the job's epoch and seed),
    * else `light`: no share is refused because a DAG is not held.
    */
  def fullPow(
      ecip1099BlockNumber: Long,
      dataset: (Long, ByteString) => Option[EthashDataset],
      light: Pow
  ): Pow =
    (job, nonce) =>
      val (epoch, seed) = epochOf(job, ecip1099BlockNumber)
      dataset(epoch, seed) match
        case Some(ds) =>
          Verified(
            EthashUtils.hashimoto(job.sealHash.toArray, nonce.toArray, ds.dagSize, ds.dag.item),
            VerificationMode.FullDag
          )
        case None => light(job, nonce)

  /** Moves `datasets` along as jobs of higher blocks come: the head is a job's height − 1. Only a higher job moves it,
    * so a share for an older job never rotates the DAGs back. The rotation (its locks and file deletes) runs on
    * `rotation`, never on the caller's thread (a verification thread): the caller only hands it over.
    */
  def headFollower(datasets: EthashDatasetProvider, ecip1099BlockNumber: Long, rotation: Executor): Job => Unit =
    val highest = new AtomicLong(-1L)
    job =>
      val head = (job.height - 1).toLong
      if highest.getAndAccumulate(head, math.max) < head then
        // the latest head when the task runs: a burst of heads is one rotation to the highest
        try rotation.execute(() => rotate(datasets, highest.get, ecip1099BlockNumber))
        catch case _: RejectedExecutionException => () // shut down: the server is stopping

  // a failed rotation is logged, not left to kill the rotation thread silently; the next head tries again
  private def rotate(datasets: EthashDatasetProvider, head: Long, ecip1099BlockNumber: Long): Unit =
    try datasets.onHead(head, ecip1099BlockNumber)
    catch case NonFatal(ex) => rotationLog.warn(s"DAG rotation to head $head failed", ex)

  private val rotationLog = LoggerFactory.getLogger(classOf[ShareValidator])

  /** The verification threads: `threads` daemon threads named `stratum-verify-<n>`, and at most `queue` checks waiting;
    * one more is refused, and answered busy. The owner shuts it down.
    */
  def verificationPool(threads: Int, queue: Int): ThreadPoolExecutor =
    val counter = new AtomicLong(0L)
    new ThreadPoolExecutor(
      threads,
      threads,
      0L,
      TimeUnit.MILLISECONDS,
      new LinkedBlockingQueue[Runnable](queue),
      (task: Runnable) =>
        val thread = new Thread(task, s"stratum-verify-${counter.incrementAndGet()}")
        thread.setDaemon(true)
        thread
    )

  /** The one daemon thread the full-DAG rotation (`EthashDatasetProvider.onHead`) runs on, `stratum-dag-rotate`: apart
    * from verification, so a share never waits on the provider's lock or a file delete. The owner shuts it down.
    */
  def dagRotationPool(): ExecutorService =
    Executors.newSingleThreadExecutor { (task: Runnable) =>
      val thread = new Thread(task, "stratum-dag-rotate")
      thread.setDaemon(true)
      thread
    }

  /** The one daemon thread the pool's full DAGs are generated on (`stratum-dag-gen`), apart from verification, import
    * and sync. The owner shuts it down.
    */
  def dagGenerationPool(): ExecutorService =
    Executors.newSingleThreadExecutor { (task: Runnable) =>
      val thread = new Thread(task, "stratum-dag-gen")
      thread.setDaemon(true)
      thread.setPriority(Thread.MIN_PRIORITY)
      thread
    }
