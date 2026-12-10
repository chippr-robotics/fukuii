package com.chipprbots.ethereum.stratum

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.utils.ByteStringUtils

/** What became of submitted work. */
enum SubmitOutcome:
  /** It meets the network target and the import's seal check: the sealed block was handed to import (once). */
  case Block

  /** It meets the session's share target and not the network target: answered true, not counted until S4. */
  case Share

  /** Its job is no longer taken (or was never issued). */
  case Stale

  /** Its result is above the session's share target. */
  case LowDifficulty

  /** Its mix digest is not the one its nonce gives, or the sealed header fails the import's check. */
  case Invalid

  /** The checks waiting are at the queue's bound. */
  case Busy

/** Submitted stratum work, until S4's share validator (spec 031 T039, research R-05): no unverified block reaches
  * import.
  *
  *   1. The job must still be taken: the JobManager's registry is asked ([[JobManager.Lookup]]).
  *   1. On the verification threads, apart from import and sync (FR-017), the light-cache hashimoto of the job's seal
  *      hash and the nonce gives the mix digest and the result. A mix digest other than the miner's is invalid; a
  *      result above the share target is low difficulty; one above the network target is a share.
  *   1. A result within the network target seals the job's template with the nonce and the mix digest, and the sealed
  *      header must pass `sealCheck`, the header check `eth_submitWork` and block import make
  *      (`blockHeaderValidator.validateHeaderOnly`). Only then is the block handed to import, once per sealed hash and
  *      not where the chain already holds it, as `EthMiningService.workSubmitted` does (B-639).
  *
  * @param pow
  *   the light-cache hashimoto of a job's seal hash and a nonce
  * @param sealCheck
  *   the import's header check of a sealed header
  * @param submitBlock
  *   hands a sealed block to import (`SyncProtocol.MinedBlock`)
  * @param isKnown
  *   whether the chain already holds a block
  * @param currentWorkNumber
  *   the number of the block work is made for now (the best block + 1), for forgetting the solutions taken
  */
final class SolutionSubmitter(
    lookup: JobId => Future[JobManager.LookupResult],
    pow: (Job, ByteString) => EthashProofOfWork,
    sealCheck: BlockHeader => Either[String, Unit],
    submitBlock: Block => Unit,
    isKnown: BlockHash => Boolean,
    currentWorkNumber: () => BigInt,
    staleThreshold: Int,
    verification: ExecutorService
)(using ExecutionContext):

  private val log = LoggerFactory.getLogger(classOf[SolutionSubmitter])

  // the sealed blocks handed to import, with their numbers, so each is handed once; let go once stale
  private val taken = new TrieMap[BlockHash, BigInt]()

  /** Judges `nonce` and `mixDigest` for `job` at `shareTarget` (the target the job was sent with). */
  def submit(job: Job, nonce: ByteString, mixDigest: ByteString, shareTarget: BigInt): Future[SubmitOutcome] =
    lookup(job.id).flatMap {
      case JobManager.Found(_) => verify(job, nonce, mixDigest, shareTarget)
      case _                   => Future.successful(SubmitOutcome.Stale)
    }

  private def verify(job: Job, nonce: ByteString, mixDigest: ByteString, shareTarget: BigInt): Future[SubmitOutcome] =
    val promise = Promise[SubmitOutcome]()
    try
      verification.execute { () =>
        promise.complete(scala.util.Try(judge(job, nonce, mixDigest, shareTarget)))
        ()
      }
    catch case _: RejectedExecutionException => promise.success(SubmitOutcome.Busy)
    promise.future

  private def judge(job: Job, nonce: ByteString, mixDigest: ByteString, shareTarget: BigInt): SubmitOutcome =
    val proof = pow(job, nonce)
    val result = BigInt(1, proof.difficultyBoundary.toArray)
    val networkTarget = BigInt(1, job.networkTarget.toArray)
    if proof.mixHash != mixDigest then SubmitOutcome.Invalid
    else if result > shareTarget.max(networkTarget) then SubmitOutcome.LowDifficulty
    else if result > networkTarget then SubmitOutcome.Share
    else
      val header = job.template.block.header.copy(nonce = nonce, mixHash = BlockHash(mixDigest))
      sealCheck(header) match
        case Left(error) =>
          log.warn(
            "Stratum work for block {} (sealhash {}) meets the target and fails the header check: {}",
            header.number,
            ByteStringUtils.hash2string(job.sealHash),
            error
          )
          SubmitOutcome.Invalid
        case Right(()) =>
          val current = currentWorkNumber()
          taken.filterInPlace((_, number) => number + staleThreshold > current)
          if taken.putIfAbsent(header.hash, header.number.value).isEmpty && !isKnown(header.hash) then
            log.info(
              "Stratum block {} found for {} (sealhash {}): handed to import",
              header.number,
              job.coinbase,
              ByteStringUtils.hash2string(job.sealHash)
            )
            submitBlock(job.template.block.copy(header = header))
          SubmitOutcome.Block

object SolutionSubmitter:

  /** The light-cache hashimoto of a job's seal hash and a nonce, over the process's shared light caches (spec 031 S1):
    * the computation the Ethash seal check makes, for the job's own epoch (ECIP-1099 from `ecip1099BlockNumber`).
    */
  def lightPow(ecip1099BlockNumber: Long): (Job, ByteString) => EthashProofOfWork = (job, nonce) =>
    val cache = EthashCacheProvider.shared.forBlock(job.height.toLong, ecip1099BlockNumber)
    EthashUtils.hashimotoLight(job.sealHash.toArray, nonce.toArray, cache.dagSize, cache.cache)

  /** The verification threads: `threads` daemon threads and at most `queue` checks waiting; one more is refused, and
    * answered busy. The owner shuts it down.
    */
  def verificationPool(threads: Int, queue: Int): ExecutorService =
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
