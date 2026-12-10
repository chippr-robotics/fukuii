package com.chipprbots.ethereum.stratum.job

import java.time.Instant

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.jsonrpc.EthMiningService

/** A job's identifier (spec 031 data-model § Job): the JobManager's head generation in the high 32 bits and a counter
  * within that generation in the low 32, so it is unique for the life of the node and says which head it was issued on.
  * Sent to miners as 8 bytes of hex.
  */
final case class JobId(value: Long):
  def generation: Long = value >>> 32
  def counter: Long = value & 0xffffffffL
  def hex: String = f"$value%016x"

object JobId:
  def apply(generation: Long, counter: Long): JobId = JobId((generation << 32) | (counter & 0xffffffffL))

/** A block template issued to miners for one head and one coinbase (spec 031 data-model § Job, research R-02, R-03).
  *
  * The work fields are those `eth_getWork` gives for the same header ([[EthMiningService.workPackage]], core-geth's
  * `makeWork`): the seal hash, the seed of the header's epoch (ECIP-1099's epoch length from its activation block), and
  * the target 2^256 / difficulty as 32 bytes. A job is never mutated.
  *
  * It holds the block and its receipts, not the state the build left: share verification needs the seal hash, and a
  * block found is handed to import, which executes it again. Holding the world of every live template would pin the
  * state layer each was built on (B-661).
  *
  * @param parentHash
  *   the head the template is built on
  * @param clean
  *   the first job for this coinbase on this head: a miner drops the work it has
  * @param headSeenNanos
  *   when the JobManager was told of the head the job is built on, by its `nanoTime`: the start of the head → notify
  *   latency (`stratum_job_latency_seconds`, SC-003)
  */
final case class Job(
    id: JobId,
    parentHash: BlockHash,
    height: BigInt,
    coinbase: Address,
    sealHash: ByteString,
    seedHash: ByteString,
    networkTarget: ByteString,
    template: PendingBlock,
    issuedAt: Instant,
    clean: Boolean,
    headSeenNanos: Long = 0L
)

object Job:

  /** The job for `template`, built on `parentHash`, with the work `eth_getWork` would give for its header. */
  def of(
      id: JobId,
      parentHash: BlockHash,
      template: PendingBlock,
      ecip1099BlockNumber: Long,
      issuedAt: Instant,
      clean: Boolean,
      headSeenNanos: Long = 0L
  ): Job =
    val header = template.block.header
    val work = EthMiningService.workPackage(header, ecip1099BlockNumber)
    Job(
      id = id,
      parentHash = parentHash,
      height = header.number.value,
      coinbase = Address(header.beneficiary),
      sealHash = work.powHeaderHash,
      seedHash = work.dagSeed,
      networkTarget = work.target,
      template = template,
      issuedAt = issuedAt,
      clean = clean,
      headSeenNanos = headSeenNanos
    )
