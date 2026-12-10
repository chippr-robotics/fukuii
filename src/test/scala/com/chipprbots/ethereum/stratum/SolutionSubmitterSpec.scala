package com.chipprbots.ethereum.stratum

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S3 (T039, research R-05): stratum work reaches import only as a block that passed the import's header
  * check, once; work below the network target and within the share target is answered true and not submitted; a forged
  * mix digest, a low result and a stale job are refused; a full queue is busy.
  */
class SolutionSubmitterSpec extends AnyFlatSpec with Matchers with ScalaFutures with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(60, Seconds))
  private given ExecutionContext = ExecutionContext.global

  private val Two256 = BigInt(2).pow(256)

  private class Setup(
      lookup: JobId => JobManager.LookupResult = _ => JobManager.Found(sealedJob),
      pow: (Job, ByteString) => EthashProofOfWork = SolutionSubmitter.lightPow(Ecip1099),
      sealCheck: BlockHeader => Either[String, Unit] = _ => Right(()),
      known: Boolean = false,
      threads: Int = 1,
      queue: Int = 16
  ):
    val submitted: mutable.Buffer[Block] = mutable.Buffer.empty[Block]
    val checked: mutable.Buffer[BlockHeader] = mutable.Buffer.empty[BlockHeader]
    val pool: ExecutorService = SolutionSubmitter.verificationPool(threads, queue)
    val submitter = new SolutionSubmitter(
      id => Future.successful(lookup(id)),
      pow,
      header =>
        checked.synchronized(checked += header)
        sealCheck(header)
      ,
      block => submitted.synchronized(submitted += block),
      _ => known,
      () => SealedHeader.number.value + 1,
      staleThreshold = 7,
      pool
    )

  private def proof(result: BigInt, mix: ByteString = MixDigest): EthashProofOfWork =
    EthashProofOfWork(mix, ByteString(result.toByteArray.dropWhile(_ == 0).reverse.padTo(32, 0.toByte).reverse))

  "A real solution of the job's header" should "pass the header check and be handed to import once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup()
    val job = sealedJob
    val target = BigInt(1, job.networkTarget.toArray)
    s.submitter.submit(job, Nonce, MixDigest, target).futureValue shouldBe SubmitOutcome.Block
    s.submitted.map(_.header) shouldBe Seq(SealedHeader)
    s.checked shouldBe Seq(SealedHeader)
    // the same solution again: answered as a block, not handed to import again (B-639)
    s.submitter.submit(job, Nonce, MixDigest, target).futureValue shouldBe SubmitOutcome.Block
    s.submitted should have size 1
    s.pool.shutdown()
  }

  it should "be a block where the share target is harder than the network's (a min-share-difficulty floor)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup()
    val job = sealedJob
    val networkTarget = BigInt(1, job.networkTarget.toArray)
    // a floor far above the network difficulty: the real solution is above this share target, below the network's
    val shareTarget = networkTarget / 1000
    s.submitter.submit(job, Nonce, MixDigest, shareTarget).futureValue shouldBe SubmitOutcome.Block
    s.submitted.map(_.header) shouldBe Seq(SealedHeader)
    s.pool.shutdown()
  }

  it should "not be handed to import where the chain already holds the block" taggedAs UnitTest in {
    val s = new Setup(known = true)
    s.submitter.submit(sealedJob, Nonce, MixDigest, Two256 - 1).futureValue shouldBe SubmitOutcome.Block
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "A forged mix digest" should "be invalid, and never reach the header check" taggedAs (UnitTest, ConsensusTest) in {
    val s = new Setup()
    val forged = ByteString(Array.fill[Byte](32)(7))
    s.submitter.submit(sealedJob, Nonce, forged, Two256 - 1).futureValue shouldBe SubmitOutcome.Invalid
    s.checked shouldBe empty
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "A result above the network target" should "be a share within the share target, and low difficulty above it" taggedAs UnitTest in {
    val network = BigInt(1, sealedJob.networkTarget.toArray)
    val share = new Setup(pow = (_, _) => proof(network + 1))
    share.submitter.submit(sealedJob, Nonce, MixDigest, network * 2).futureValue shouldBe SubmitOutcome.Share
    share.checked shouldBe empty
    share.submitted shouldBe empty
    val low = new Setup(pow = (_, _) => proof(network * 3))
    low.submitter.submit(sealedJob, Nonce, MixDigest, network * 2).futureValue shouldBe SubmitOutcome.LowDifficulty
    low.submitted shouldBe empty
    Seq(share, low).foreach(_.pool.shutdown())
  }

  "A result within the network target that fails the header check" should "be invalid and not reach import" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup(pow = (_, _) => proof(BigInt(1)), sealCheck = _ => Left("HeaderPoWError"))
    s.submitter.submit(sealedJob, Nonce, MixDigest, Two256 - 1).futureValue shouldBe SubmitOutcome.Invalid
    s.checked should have size 1
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "Work for a job the registry let go" should "be stale, and not be hashed" taggedAs UnitTest in {
    val hashed = new AtomicInteger(0)
    Seq(JobManager.Stale, JobManager.Unknown).foreach { answer =>
      val s = new Setup(
        lookup = _ => answer,
        pow = (_, _) =>
          hashed.incrementAndGet()
          proof(BigInt(1))
      )
      s.submitter.submit(sealedJob, Nonce, MixDigest, Two256 - 1).futureValue shouldBe SubmitOutcome.Stale
      s.pool.shutdown()
    }
    hashed.get shouldBe 0
  }

  "Work past the verification queue" should "be busy" taggedAs UnitTest in {
    val gate = new CountDownLatch(1)
    val s = new Setup(
      pow = (_, _) =>
        gate.await()
        proof(BigInt(1))
      ,
      threads = 1,
      queue = 1
    )
    val target = Two256 - 1
    // one runs and holds the thread, one waits in the queue: the other three are refused at once
    val all = List.fill(5)(s.submitter.submit(sealedJob, Nonce, MixDigest, target))
    eventually(all.count(_.isCompleted) shouldBe 3)
    all.filter(_.isCompleted).map(_.futureValue) shouldBe List.fill(3)(SubmitOutcome.Busy)
    gate.countDown()
    all.map(_.futureValue).count(_ == SubmitOutcome.Block) shouldBe 2
    s.pool.shutdown()
  }

  "The fixture" should "seal a job for a coinbase other than the block's at a different seal hash" taggedAs UnitTest in {
    job(Address("0x00000000000000000000000000000000000c0ffe")).sealHash should not be sealedJob.sealHash
  }
