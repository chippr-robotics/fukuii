package com.chipprbots.ethereum.stratum.share

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.JsonAST.JInt
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashDataset
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.consensus.pow.miners.EthashDagFile
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.Session
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S4 (T041; research R-05; forge's T045 analysis): stratum work is verified before it is a share or a block.
  *
  *   - Each outcome, with its code from `contracts/stratum.md`: accepted (true), stale (21), duplicate (22), low
  *     difficulty (23), a bad mix digest (23), busy (26).
  *   - The checks' order: stale and duplicate before any hashimoto; busy does not burn the nonce.
  *   - The ≤ boundary at the network target, with d = 1's target capped at 2²⁵⁶ − 1.
  *   - One block per parent: a second winning nonce on one parent is a sibling, answered true; the safety valve hands a
  *     block over again only where the chain has not moved.
  *   - A job issued before an epoch boundary and submitted after it is verified with its own epoch (Mordor's ECIP-1099
  *     activation, T006's golden headers), in light and in full-DAG mode, which agree.
  */
class ShareValidatorSpec extends AnyFlatSpec with Matchers with ScalaFutures with Eventually with BeforeAndAfterAll:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(120, Seconds))
  private given ExecutionContext = ExecutionContext.global

  // every pool a test makes, shut down at the end whatever the test did
  private val pools = java.util.concurrent.ConcurrentLinkedQueue[java.util.concurrent.ExecutorService]()
  override def afterAll(): Unit = pools.forEach(_.shutdownNow(): Unit)

  private val Two256 = BigInt(2).pow(256)
  private val Max256 = Two256 - 1

  private class Recorded extends ShareRecorder:
    val shares: mutable.Buffer[(SubmitOutcome, String, BigInt)] = mutable.Buffer.empty
    val modes: mutable.Buffer[VerificationMode] = mutable.Buffer.empty
    def share(outcome: SubmitOutcome, dialect: String, credited: BigInt): Unit =
      synchronized(shares += ((outcome, dialect, credited)))
    def verified(mode: VerificationMode, nanos: Long): Unit = synchronized(modes += mode)

  private class Setup(
      lookup: JobId => JobManager.LookupResult = _ => JobManager.Found(sealedJob),
      pow: ShareValidator.Pow = ShareValidator.lightPow(Ecip1099),
      sealCheck: BlockHeader => Either[String, Unit] = _ => Right(()),
      known: Boolean = false,
      threads: Int = 1,
      queue: Int = 16,
      maxSharesPerJob: Int = ShareValidator.MaxSharesPerJob
  ):
    val submitted: mutable.Buffer[Block] = mutable.Buffer.empty[Block]
    val checked: mutable.Buffer[BlockHeader] = mutable.Buffer.empty[BlockHeader]
    val clock = new AtomicLong(0L)
    // the work number: the fixture's block, so its job is current
    val workNumber = new AtomicLong(SealedHeader.number.value.toLong)
    val recorded = new Recorded
    val pool: ThreadPoolExecutor = ShareValidator.verificationPool(threads, queue)
    pools.add(pool)
    val validator = new ShareValidator(
      id => Future.successful(lookup(id)),
      pow,
      header =>
        checked.synchronized(checked += header)
        sealCheck(header)
      ,
      block => submitted.synchronized(submitted += block),
      _ => known,
      () => BigInt(workNumber.get),
      staleThreshold = 7,
      pool,
      maxSharesPerJob = maxSharesPerJob,
      siblingRearm = 15.seconds,
      nanoTime = () => clock.get,
      recorder = recorded
    )
    // a share difficulty of 1000 by default: a target of about 2^246, which the easiest results do not meet
    def submit(job: Job, nonce: ByteString = Nonce, mix: ByteString = MixDigest, d: BigInt = 1000): SubmitOutcome =
      validator.submit(job, nonce, mix, d).futureValue

  /** A hashimoto whose result is `result` and whose mix digest is `mix`, counting its calls in `calls`. */
  private def fixed(result: BigInt, mix: ByteString = MixDigest, calls: AtomicInteger = new AtomicInteger) =
    val bytes = result.toByteArray.dropWhile(_ == 0)
    val proof = EthashProofOfWork(mix, ByteString(new Array[Byte](32 - bytes.length) ++ bytes))
    val pow: ShareValidator.Pow = (_, _) =>
      calls.incrementAndGet()
      Verified(proof, VerificationMode.Light)
    pow

  private def nonce(n: Long): ByteString = ByteString(ByteBuffer.allocate(8).putLong(n).array())

  private def networkTarget(job: Job): BigInt = Two256 / job.template.block.header.difficulty.value

  // ── outcomes ───────────────────────────────────────────────────────────────

  "A real solution of the job's header" should "pass the header check and be handed to import" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup()
    s.submit(sealedJob, d = 1000) shouldBe SubmitOutcome.Block
    s.submitted.map(_.header) shouldBe Seq(SealedHeader)
    s.checked shouldBe Seq(SealedHeader)
    // counted as an accepted share too, credited the difficulty the job was sent with
    s.recorded.shares shouldBe Seq((SubmitOutcome.Block, "ethproxy", BigInt(1000)))
    s.recorded.modes shouldBe Seq(VerificationMode.Light)
    // the same (job, nonce) again: a duplicate, never hashed or handed to import again
    s.submit(sealedJob) shouldBe SubmitOutcome.Duplicate
    s.submitted should have size 1
    s.recorded.modes should have size 1
    s.pool.shutdown()
  }

  it should "be a block where the share target is harder than the network's (a min-share-difficulty floor)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup()
    // a floor far above the network difficulty: the real solution is above this share target, below the network's
    s.submit(sealedJob, d = SealedHeader.difficulty.value * 1000) shouldBe SubmitOutcome.Block
    s.submitted.map(_.header) shouldBe Seq(SealedHeader)
    s.pool.shutdown()
  }

  it should "be a sibling, not handed to import, where the chain already holds the block" taggedAs UnitTest in {
    val s = new Setup(known = true)
    s.submit(sealedJob) shouldBe SubmitOutcome.Sibling
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "A forged mix digest" should "be invalid, and never reach the header check" taggedAs (UnitTest, ConsensusTest) in {
    val s = new Setup()
    s.submit(sealedJob, mix = ByteString(Array.fill[Byte](32)(7))) shouldBe SubmitOutcome.Invalid
    s.checked shouldBe empty
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "A result above the network target" should "be a share within the share target, and low difficulty above it" taggedAs UnitTest in {
    val network = networkTarget(sealedJob)
    val shareDifficulty = SealedHeader.difficulty.value / 2 // a share target of about twice the network's
    val share = new Setup(pow = fixed(network + 1))
    share.submit(sealedJob, d = shareDifficulty) shouldBe SubmitOutcome.Share
    share.checked shouldBe empty
    share.submitted shouldBe empty
    share.recorded.shares shouldBe Seq((SubmitOutcome.Share, "ethproxy", shareDifficulty))
    val low = new Setup(pow = fixed(network * 3))
    low.submit(sealedJob, d = shareDifficulty) shouldBe SubmitOutcome.LowDifficulty
    low.submitted shouldBe empty
    Seq(share, low).foreach(_.pool.shutdown())
  }

  "The share target" should "split exactly at floor(2^256 / d): result == target is a share, target + 1 is low" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val d = BigInt(4000000000L)
    val at = new Setup(pow = fixed(Two256 / d))
    at.submit(sealedJob, d = d) shouldBe SubmitOutcome.Share
    val over = new Setup(pow = fixed(Two256 / d + 1))
    over.submit(sealedJob, d = d) shouldBe SubmitOutcome.LowDifficulty
    Seq(at, over).foreach(_.pool.shutdown())
  }

  "The network target" should "split exactly at floor(2^256 / difficulty): == target is a block, + 1 is not" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val network = networkTarget(sealedJob)
    val at = new Setup(pow = fixed(network))
    at.submit(sealedJob, d = 1) shouldBe SubmitOutcome.Block
    at.submitted should have size 1
    val over = new Setup(pow = fixed(network + 1))
    over.submit(sealedJob, d = 1) shouldBe SubmitOutcome.Share
    over.checked shouldBe empty
    over.submitted shouldBe empty
    Seq(at, over).foreach(_.pool.shutdown())
  }

  it should "be 2^256 - 1 at network difficulty 1, so every result is a block (the d = 1 crop fixed)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val easy = sealedJob.copy(
      template = PendingBlock(
        SealedBlock.copy(header =
          sealedJob.template.block.header.copy(difficulty = com.chipprbots.ethereum.domain.Difficulty(1))
        ),
        Nil
      )
    )
    // eth_getWork's 32-byte target crops 2^256 to 0 at d = 1; the validator does not read it
    com.chipprbots.ethereum.jsonrpc.EthMiningService.workTarget(1) shouldBe ByteString(new Array[Byte](32))
    val s = new Setup(pow = fixed(Max256), lookup = _ => JobManager.Found(easy))
    s.submit(easy, d = 1) shouldBe SubmitOutcome.Block
    s.pool.shutdown()
  }

  "A result within the network target that fails the header check" should "be invalid and not reach import" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup(pow = fixed(BigInt(1)), sealCheck = _ => Left("HeaderPoWError"))
    s.submit(sealedJob) shouldBe SubmitOutcome.Invalid
    s.checked should have size 1
    s.submitted shouldBe empty
    s.pool.shutdown()
  }

  "Work for a job the registry let go" should "be stale, and not be hashed" taggedAs UnitTest in {
    val calls = new AtomicInteger(0)
    var answer: JobManager.LookupResult = JobManager.Found(sealedJob)
    val s = new Setup(lookup = _ => answer, pow = fixed(BigInt(1) << 255, calls = calls))
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.LowDifficulty
    Seq(JobManager.Stale, JobManager.Unknown).foreach { a =>
      answer = a
      s.submit(sealedJob, nonce(2)) shouldBe SubmitOutcome.Stale
    }
    calls.get shouldBe 1
    s.recorded.shares.map(_._1) shouldBe Seq(SubmitOutcome.LowDifficulty, SubmitOutcome.Stale, SubmitOutcome.Stale)
    s.pool.shutdown()
  }

  // ── duplicates ─────────────────────────────────────────────────────────────

  "A (job, nonce) seen before" should "be a duplicate before any hashimoto, whatever its mix digest" taggedAs UnitTest in {
    val calls = new AtomicInteger(0)
    val s = new Setup(pow = fixed(Two256 / 4000000000L, calls = calls))
    s.submit(sealedJob, nonce(7), d = 4000000000L) shouldBe SubmitOutcome.Share
    s.submit(sealedJob, nonce(7), d = 4000000000L) shouldBe SubmitOutcome.Duplicate
    s.submit(sealedJob, nonce(7), ByteString(Array.fill[Byte](32)(1)), d = 4000000000L) shouldBe SubmitOutcome.Duplicate
    calls.get shouldBe 1
    // a new nonce on the job, and the same nonce on another job, are new
    s.submit(sealedJob, nonce(8), d = 4000000000L) shouldBe SubmitOutcome.Share
    val other = job(Address("0x00000000000000000000000000000000000c0ffe"), counter = 2L)
    s.submit(other, nonce(7), d = 4000000000L) shouldBe SubmitOutcome.Share
    calls.get shouldBe 3
    s.pool.shutdown()
  }

  it should "hold across job ids that share a seal hash (a rebuild that changed nothing)" taggedAs UnitTest in {
    val calls = new AtomicInteger(0)
    val s = new Setup(pow = fixed(networkTarget(sealedJob) + 1, calls = calls))
    val rebuilt = sealedJob.copy(id = JobId(1L, 2L))
    rebuilt.sealHash shouldBe sealedJob.sealHash
    s.submit(sealedJob, nonce(5)) shouldBe SubmitOutcome.Share
    s.submit(rebuilt, nonce(5)) shouldBe SubmitOutcome.Duplicate
    calls.get shouldBe 1
    s.pool.shutdown()
  }

  it should "be scoped per job at most maxSharesPerJob nonces: one more is busy" taggedAs UnitTest in {
    val s = new Setup(pow = fixed(networkTarget(sealedJob) + 1), maxSharesPerJob = 2)
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.Share
    s.submit(sealedJob, nonce(2)) shouldBe SubmitOutcome.Share
    s.submit(sealedJob, nonce(3)) shouldBe SubmitOutcome.Busy
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.Duplicate
    s.pool.shutdown()
  }

  "Junk under someone else's login" should "not fill the job's nonce set: invalid and low work is unmarked" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // forge's S4 review: a login with the victim's address sends junk until the shared per-job set is full
    val junk = new java.util.concurrent.atomic.AtomicBoolean(true)
    val share = fixed(networkTarget(sealedJob) + 1)
    val low = fixed(BigInt(1) << 255)
    val s = new Setup(pow = (j, n) => if junk.get then low(j, n) else share(j, n), maxSharesPerJob = 2)
    (1 to 10).foreach(i => s.submit(sealedJob, nonce(i.toLong)) shouldBe SubmitOutcome.LowDifficulty)
    (11 to 15).foreach(i =>
      s.submit(sealedJob, nonce(i.toLong), ByteString(Array.fill[Byte](32)(9))) shouldBe SubmitOutcome.Invalid
    )
    // a junk nonce sent again is judged again (and counts toward the session's invalid-share-limit), not a duplicate
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.LowDifficulty
    // the real miner's shares still fit
    junk.set(false)
    s.submit(sealedJob, nonce(100)) shouldBe SubmitOutcome.Share
    s.submit(sealedJob, nonce(101)) shouldBe SubmitOutcome.Share
    s.pool.shutdown()
  }

  "A session" should "hold at most maxSharesPerJob accepted or waiting shares on one job; a further submit is busy" taggedAs UnitTest in {
    val miner = Address("0x00000000000000000000000000000000000c0ffe")
    val session = new Session(
      Session.Settings(Set(Dialect.EthProxy), BigInt(1000), 4096, 5, invalidShareLimit = 100, maxSharesPerJob = 2),
      () => 0L
    )
    session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["${miner.toString}"]}""")
    val j = job(miner)
    session.onJob(j)
    def submit(outcome: SubmitOutcome): Vector[Session.Effect] =
      val hex = (b: ByteString) => "0x" + org.bouncycastle.util.encoders.Hex.toHexString(b.toArray)
      val effects =
        session.onLine(s"""{"id":2,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(
            MixDigest
          )}"]}""")
      if effects.exists(_.isInstanceOf[Session.Submit]) then session.onSubmitted(JInt(2), Right(outcome))
      effects
    def sent(effects: Vector[Session.Effect]) = effects.exists(_.isInstanceOf[Session.Submit])
    sent(submit(SubmitOutcome.Share)) shouldBe true
    // judged low: its mark is gone, so it does not count
    sent(submit(SubmitOutcome.LowDifficulty)) shouldBe true
    sent(submit(SubmitOutcome.Share)) shouldBe true
    val refused = submit(SubmitOutcome.Share)
    sent(refused) shouldBe false
    refused should contain(Session.Judged(SubmitOutcome.Busy))
    refused.collect { case Session.Reply(line) => (parse(line) \ "error" \ "code") } shouldBe Seq(JInt(26))
  }

  it should "let go of a job's marks when the job is evicted and when the login changes" taggedAs UnitTest in {
    val miner = Address("0x00000000000000000000000000000000000c0ffe")
    val other = Address("0x0000000000000000000000000000000000000bad")
    val session = new Session(
      Session.Settings(
        Set(Dialect.EthProxy),
        BigInt(1000),
        4096,
        5,
        recentJobs = 2,
        invalidShareLimit = 100,
        maxLoginChanges = 10,
        maxSharesPerJob = 1
      ),
      () => 0L
    )
    def login(address: Address): Unit =
      session.onLine(s"""{"id":1,"method":"eth_submitLogin","params":["${address.toString}"]}""")
    val hex = (b: ByteString) => "0x" + org.bouncycastle.util.encoders.Hex.toHexString(b.toArray)
    // a submit on `j`, accepted if it is sent on: whether it was sent on, not refused busy
    def sentOn(j: Job): Boolean =
      val effects = session.onLine(
        s"""{"id":2,"method":"eth_submitWork","params":["${hex(Nonce)}","${hex(j.sealHash)}","${hex(MixDigest)}"]}"""
      )
      val sent = effects.exists(_.isInstanceOf[Session.Submit])
      if sent then session.onSubmitted(JInt(2), Right(SubmitOutcome.Share))
      sent
    login(miner)
    val j = job(miner)
    session.onJob(j)
    sentOn(j) shouldBe true
    sentOn(j) shouldBe false // its one mark is used

    // evicted by two newer jobs, then sent again: its mark went with it
    session.onJob(job(miner, counter = 2L, extra = 2))
    session.onJob(job(miner, counter = 3L, extra = 3))
    session.onJob(j)
    sentOn(j) shouldBe true
    sentOn(j) shouldBe false

    // another coinbase and back: the marks are cleared with the jobs
    login(other)
    login(miner)
    session.onJob(j)
    sentOn(j) shouldBe true
  }

  "A submit to import that throws" should "free the parent, so the next winning nonce is a block, not a sibling" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val throwing = new java.util.concurrent.atomic.AtomicBoolean(true)
    val handed = mutable.Buffer.empty[Block]
    val pool = ShareValidator.verificationPool(1, 16)
    pools.add(pool)
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(sealedJob)),
      fixed(BigInt(1)),
      _ => Right(()),
      block =>
        if throwing.get then throw new IllegalStateException("sync controller gone")
        handed.synchronized(handed += block)
      ,
      _ => false,
      () => SealedHeader.number.value,
      staleThreshold = 7,
      pool,
      nanoTime = () => 0L,
      recorder = new Recorded
    )
    validator.submit(sealedJob, nonce(1), MixDigest, 1000).failed.futureValue shouldBe an[IllegalStateException]
    throwing.set(false)
    validator.submit(sealedJob, nonce(2), MixDigest, 1000).futureValue shouldBe SubmitOutcome.Block
    // the nonce whose hand-over failed was unmarked: it may be sent again
    validator.submit(sealedJob, nonce(1), MixDigest, 1000).futureValue shouldBe SubmitOutcome.Sibling
    handed.map(_.header.nonce) shouldBe Seq(nonce(2))
  }

  "A VirtualMachineError in a check" should "still answer the submit, unmark the nonce, and go on up its thread" taggedAs UnitTest in {
    val calls = new AtomicInteger(0)
    val s = new Setup(pow = (_, _) =>
      if calls.incrementAndGet() == 1 then throw new StackOverflowError("deep")
      Verified(EthProxyLow, VerificationMode.Light)
    )
    // a Promise boxes a fatal error: the submit fails with an ExecutionException whose cause is the error
    val failure = s.validator.submit(sealedJob, nonce(1), MixDigest, 1000).failed.futureValue
    failure shouldBe a[java.util.concurrent.ExecutionException]
    failure.getCause shouldBe a[StackOverflowError]
    // the pool replaced the dead worker; the nonce is judged when sent again
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.LowDifficulty
    s.pool.shutdown()
  }

  "The full-DAG head follower" should "rotate the DAGs on its own executor, never on the verifying thread" taggedAs UnitTest in {
    val dir = Files.createTempDirectory("share-validator-rotate")
    try
      val rotation = mutable.Queue.empty[Runnable]
      val generation = mutable.Queue.empty[Runnable]
      val datasets =
        new com.chipprbots.ethereum.consensus.pow.EthashDatasetProvider(dir, 0L, (r: Runnable) => generation.enqueue(r))
      val follow = ShareValidator.headFollower(datasets, Long.MaxValue, (r: Runnable) => rotation.enqueue(r))
      follow(sealedJob)
      datasets.heldEpochs shouldBe empty // nothing rotated on the caller's thread
      rotation should have size 1
      // an older job hands nothing over
      follow(sealedJob.copy(height = sealedJob.height - 10))
      rotation should have size 1
      rotation.dequeue().run()
      datasets.heldEpochs.map(_._1) shouldBe Vector(EthashUtils.epoch(sealedJob.height.toLong - 1, Long.MaxValue))
    finally Files.deleteIfExists(dir): Unit
  }

  it should "be let go once the job is stale by height" taggedAs UnitTest in {
    val s = new Setup(pow = fixed(BigInt(1) << 255))
    s.submit(sealedJob, nonce(1))
    s.validator.heldJobs shouldBe 1
    // seven blocks on: the job is stale by the stale rule, and its nonces are dropped at the next submit's prune
    s.workNumber.addAndGet(7)
    val newer = job(Address("0x00000000000000000000000000000000000c0ffe"), counter = 2L)
      .copy(height = SealedHeader.number.value + 7)
    s.submit(newer, nonce(1))
    s.validator.heldJobs shouldBe 1
    s.pool.shutdown()
  }

  "A nonce refused busy" should "not be burnt: it is judged when sent again" taggedAs UnitTest in {
    val gate = new CountDownLatch(1)
    val calls = new AtomicInteger(0)
    try runBusyTest(gate, calls)
    finally gate.countDown()
  }

  private def runBusyTest(gate: CountDownLatch, calls: AtomicInteger): Unit =
    val s = new Setup(
      pow = (_, _) =>
        calls.incrementAndGet()
        gate.await()
        Verified(EthProxyLow, VerificationMode.Light)
      ,
      threads = 1,
      queue = 1
    )
    // one holds the thread, one waits in the queue; the third is refused
    val running = s.validator.submit(sealedJob, nonce(1), MixDigest, 1000)
    eventually(calls.get shouldBe 1)
    val queued = s.validator.submit(sealedJob, nonce(2), MixDigest, 1000)
    eventually(s.pool.getQueue.size shouldBe 1)
    s.submit(sealedJob, nonce(3)) shouldBe SubmitOutcome.Busy
    gate.countDown()
    Seq(running, queued).map(_.futureValue) shouldBe Seq(SubmitOutcome.LowDifficulty, SubmitOutcome.LowDifficulty)
    // nonce 3 again: judged, not a duplicate
    s.submit(sealedJob, nonce(3)) shouldBe SubmitOutcome.LowDifficulty
    s.pool.shutdown()

  "A check that throws" should "fail the submit and leave the nonce unmarked" taggedAs UnitTest in {
    val fail = new java.util.concurrent.atomic.AtomicBoolean(true)
    val s = new Setup(pow = (_, _) =>
      if fail.get then throw new IllegalStateException("no cache")
      Verified(EthProxyLow, VerificationMode.Light)
    )
    s.validator.submit(sealedJob, nonce(1), MixDigest, 1000).failed.futureValue shouldBe an[IllegalStateException]
    fail.set(false)
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.LowDifficulty
    s.pool.shutdown()
  }

  // ── one block per parent ───────────────────────────────────────────────────

  "Two winning nonces on one parent" should "hand one block to import; the second is a sibling, answered true" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup(pow = fixed(BigInt(1)))
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.Block
    s.submit(sealedJob, nonce(2)) shouldBe SubmitOutcome.Sibling
    // another coinbase's job on the same parent too
    val other = job(Address("0x00000000000000000000000000000000000c0ffe"), counter = 2L)
    s.submit(other, nonce(3)) shouldBe SubmitOutcome.Sibling
    s.submitted should have size 1
    s.submitted.head.header.nonce shouldBe nonce(1)
    // accepted shares, not errors
    s.recorded.shares.map(_._1) shouldBe Seq(SubmitOutcome.Block, SubmitOutcome.Sibling, SubmitOutcome.Sibling)
    s.recorded.shares.forall(_._1.accepted) shouldBe true
    s.pool.shutdown()
  }

  "The sibling safety valve" should "hand another block over where the chain has not moved after siblingRearm" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val s = new Setup(pow = fixed(BigInt(1)))
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.Block
    s.clock.set(14.seconds.toNanos)
    s.submit(sealedJob, nonce(2)) shouldBe SubmitOutcome.Sibling
    // import refused the first: the head is where it was, 15 s on
    s.clock.set(15.seconds.toNanos)
    s.submit(sealedJob, nonce(3)) shouldBe SubmitOutcome.Block
    s.submit(sealedJob, nonce(4)) shouldBe SubmitOutcome.Sibling
    s.submitted.map(_.header.nonce) shouldBe Seq(nonce(1), nonce(3))
    s.pool.shutdown()
  }

  it should "not re-arm where the chain moved past the parent" taggedAs (UnitTest, ConsensusTest) in {
    val s = new Setup(pow = fixed(BigInt(1)))
    s.submit(sealedJob, nonce(1)) shouldBe SubmitOutcome.Block
    s.workNumber.incrementAndGet() // the block was imported: work is for the next height
    s.clock.set(60.seconds.toNanos)
    s.submit(sealedJob, nonce(2)) shouldBe SubmitOutcome.Sibling
    s.submitted should have size 1
    s.pool.shutdown()
  }

  // ── codes ──────────────────────────────────────────────────────────────────

  "Each outcome" should "be answered with its code from contracts/stratum.md" taggedAs UnitTest in {
    val session =
      new Session(Session.Settings(Set(Dialect.EthProxy), BigInt(1000), 4096, 5, invalidShareLimit = 100), () => 0L)
    def answer(outcome: SubmitOutcome) =
      val line = session.onSubmitted(JInt(1), Right(outcome)).collectFirst { case Session.Reply(l) => l }.get
      val json = parse(line)
      (json \ "error" \ "code") match
        case JInt(code) => code.toInt
        case _          => if (json \ "result") == org.json4s.JBool(true) then 0 else -999
    SubmitOutcome.values.map(o => o -> answer(o)).toMap shouldBe Map(
      SubmitOutcome.Block -> 0,
      SubmitOutcome.Sibling -> 0,
      SubmitOutcome.Share -> 0,
      SubmitOutcome.Stale -> 21,
      SubmitOutcome.Duplicate -> 22,
      SubmitOutcome.LowDifficulty -> 23,
      SubmitOutcome.Invalid -> 23,
      SubmitOutcome.Busy -> 26,
      SubmitOutcome.Malformed -> -1
    )
  }

  // ── epochs: the job's own, light and full-DAG ──────────────────────────────

  private val MordorEcip1099 = 2_520_000L

  // the sealed Mordor headers on either side of the ECIP-1099 activation (T006): epoch 83 (30k) and epoch 42 (60k)
  private lazy val boundaryHeaders: IndexedSeq[BlockHeader] =
    PowHeaderFixtures.acrossEcip1099.filter(h => Set(BigInt(2_519_999L), BigInt(2_520_000L)).contains(h.number.value))

  private def jobOf(header: BlockHeader): Job =
    val unsealed =
      header.copy(nonce = ByteString(new Array[Byte](8)), mixHash = BlockHash(ByteString(new Array[Byte](32))))
    Job.of(
      JobId(1L, header.number.value.toLong),
      header.parentHash,
      PendingBlock(Block(unsealed, BlockBody.empty), Nil),
      MordorEcip1099,
      Instant.EPOCH,
      clean = true
    )

  "A job issued before an epoch boundary" should "be verified with its own epoch after the boundary" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val caches = new EthashCacheProvider()
    boundaryHeaders.map(_.number.value) shouldBe Seq(BigInt(2_519_999L), BigInt(2_520_000L))
    boundaryHeaders.foreach { header =>
      val j = jobOf(header)
      val s = new Setup(lookup = _ => JobManager.Found(j), pow = ShareValidator.lightPow(MordorEcip1099, caches))
      // the head is past the boundary (ECIP-1099 active, epoch 42): the pre-boundary job is still live
      s.workNumber.set(2_520_001L)
      s.submit(j, header.nonce, header.mixHash.value) shouldBe SubmitOutcome.Block
      s.submitted.map(_.header) shouldBe Seq(header)
      s.pool.shutdown()
    }
    caches.heldEpochs.map(_._1).toSet shouldBe Set(83L, 42L)
  }

  it should "give the same proof in full-DAG mode as in light mode, on T006's golden headers" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val caches = new EthashCacheProvider()
    val light = ShareValidator.lightPow(MordorEcip1099, caches)
    val dir = Files.createTempDirectory("share-validator-dag")
    try
      boundaryHeaders.foreach { header =>
        val j = jobOf(header)
        val (epoch, seed) = ShareValidator.epochOf(j, MordorEcip1099)
        val dataset = sparseDataset(dir, j, epoch, seed, caches.forEpoch(epoch, seed).cache, header.nonce)
        val full = ShareValidator.fullPow(
          MordorEcip1099,
          (e, sd) => Option.when(e == epoch && sd == seed)(dataset),
          (_, _) => fail("full-DAG mode fell back to light")
        )
        val fromFull = full(j, header.nonce)
        val fromLight = light(j, header.nonce)
        fromFull.mode shouldBe VerificationMode.FullDag
        fromLight.mode shouldBe VerificationMode.Light
        fromFull.proof shouldBe fromLight.proof
        fromFull.proof.mixHash shouldBe header.mixHash.value
        // and through the validator: a block in full-DAG mode
        val s = new Setup(lookup = _ => JobManager.Found(j), pow = full)
        s.workNumber.set(2_520_001L)
        s.submit(j, header.nonce, header.mixHash.value) shouldBe SubmitOutcome.Block
        s.recorded.modes shouldBe Seq(VerificationMode.FullDag)
        s.pool.shutdown()
      }
      // a DAG not held: full-DAG mode verifies in light mode, never refuses
      val j = jobOf(boundaryHeaders.head)
      ShareValidator.fullPow(MordorEcip1099, (_, _) => None, light)(j, j.template.block.header.nonce).mode shouldBe
        VerificationMode.Light
    finally
      Files.list(dir).forEach(f => Files.deleteIfExists(f): Unit)
      Files.deleteIfExists(dir): Unit
  }

  /** The epoch's full DAG as a sparse DAG file of its real size: only the items hashimoto reads for `nonce` on `job`
    * are written (from the light cache), the rest are holes. Mapped by `EthashDagFile.open`, as the dataset provider
    * maps a DAG, so the full-DAG path reads real offsets across its 1 GiB segments.
    */
  private def sparseDataset(
      dir: Path,
      job: Job,
      epoch: Long,
      seed: ByteString,
      cache: Array[Int],
      nonce: ByteString
  ): EthashDataset =
    val dagSize = EthashUtils.dagSize(epoch)
    val numItems = (dagSize / EthashUtils.HASH_BYTES).toInt
    val read = mutable.Set.empty[Int]
    EthashUtils.hashimoto(
      job.sealHash.toArray,
      nonce.toArray,
      dagSize,
      i =>
        read += i
        EthashUtils.calcDatasetItem(cache, i)
    )
    val path = dir.resolve(EthashDagFile.fileName(seed))
    val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ)
    try
      channel.write(ByteBuffer.wrap(EthashDagFile.Magic.toArray), 0L)
      read.foreach { i =>
        val buf = ByteBuffer.allocate(EthashDagFile.ItemBytes).order(ByteOrder.LITTLE_ENDIAN)
        EthashUtils.calcDatasetItem(cache, i).foreach(buf.putInt)
        buf.flip()
        channel.write(buf, EthashDagFile.HeaderBytes.toLong + i.toLong * EthashDagFile.ItemBytes)
      }
      // the last byte, so the file has its full size: the rest is a hole
      val end = EthashDagFile.expectedFileSize(numItems)
      if channel.size() < end then channel.write(ByteBuffer.wrap(Array[Byte](0)), end - 1)
    finally channel.close()
    val dag = EthashDagFile.open(path, numItems).get
    EthashDataset(epoch, seed, dag, dag.sizeBytes)

  // a proof whose mix digest is the fixture's and whose result is the easiest: low difficulty at any share target
  private val EthProxyLow = EthashProofOfWork(MixDigest, ByteString(Array.fill[Byte](32)(-1)))
