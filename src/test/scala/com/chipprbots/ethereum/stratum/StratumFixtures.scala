package com.chipprbots.ethereum.stratum

import java.time.Instant

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId

/** Jobs for the stratum server specs (spec 031 S3), built on a block with a real Ethash seal: Block 3,125,369 of the
  * fixtures, whose nonce and mix digest are a valid solution of its header.
  */
object StratumFixtures:

  /** ECIP-1099 beyond the fixture block: its epoch is 30,000 blocks, as it was when it was mined. */
  val Ecip1099: Long = Long.MaxValue

  val SealedBlock: Block = Fixtures.Blocks.Block3125369.block
  val SealedHeader: BlockHeader = SealedBlock.header

  /** The real solution of the fixture header. */
  val Nonce: ByteString = SealedHeader.nonce
  val MixDigest: ByteString = SealedHeader.mixHash.value

  /** A job for `coinbase` on the fixture header, its seal cleared, numbered `counter` in head `generation`. */
  def job(
      coinbase: Address,
      generation: Long = 1L,
      counter: Long = 1L,
      clean: Boolean = true,
      headSeenNanos: Long = 0L,
      extra: Int = 0
  ): Job =
    val header = SealedHeader.copy(
      beneficiary = coinbase.bytes,
      nonce = ByteString(new Array[Byte](8)),
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      // a distinct seal hash for each `extra`
      extraData = if extra == 0 then SealedHeader.extraData else ByteString(s"job $extra")
    )
    Job.of(
      JobId(generation, counter),
      SealedHeader.parentHash,
      PendingBlock(SealedBlock.copy(header = header), Nil),
      Ecip1099,
      Instant.EPOCH,
      clean,
      headSeenNanos
    )

  /** The job of the fixture block itself, whose sealed solution is `Nonce` and `MixDigest`. */
  def sealedJob: Job = job(Address(SealedHeader.beneficiary))
