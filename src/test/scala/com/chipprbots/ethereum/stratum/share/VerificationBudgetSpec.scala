package com.chipprbots.ethereum.stratum.share

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch

import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S4 (T044, research R-04, FR-017): a flood of shares is bounded. With the verification threads busy and the
  * queue full, every further share is answered busy (26) at once and counted `stratum_shares_total{outcome="busy"}`;
  * nothing waits without bound. The hashimotos run only on the verification threads (`stratum-verify-<n>`), never on
  * the caller's, a Pekko dispatcher (import and sync) or the DAG generation thread.
  */
class VerificationBudgetSpec extends AnyFlatSpec with Matchers with ScalaFutures with Eventually with BeforeAndAfterAll:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(30, Seconds))
  private given ExecutionContext = ExecutionContext.global

  // every pool a test makes, shut down at the end whatever the test did
  private val pools = new java.util.concurrent.ConcurrentLinkedQueue[java.util.concurrent.ExecutorService]()
  override def afterAll(): Unit = pools.forEach(_.shutdownNow(): Unit)

  private def nonce(n: Long): ByteString = ByteString(ByteBuffer.allocate(8).putLong(n).array())

  "A flood past the verification queue" should "be answered busy at once, counted, and never queued" taggedAs UnitTest in {
    val threads = 2
    val queue = 4
    val gate = new CountDownLatch(1)
    // the gate is opened whatever happens, so no verification thread is left blocked
    try flood(threads, queue, gate)
    finally gate.countDown()
  }

  private def flood(threads: Int, queue: Int, gate: CountDownLatch): Unit =
    val hashedOn = ConcurrentHashMap.newKeySet[String]()
    val pool = ShareValidator.verificationPool(threads, queue)
    pools.add(pool)
    StratumMetrics.verifyQueue(() => pool.getQueue.size)
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(sealedJob)),
      (_, _) =>
        hashedOn.add(Thread.currentThread.getName)
        gate.await()
        Verified(EthashProofOfWork(MixDigest, ByteString(Array.fill[Byte](32)(-1))), VerificationMode.Light)
      ,
      _ => Right(()),
      _ => (),
      _ => false,
      () => SealedHeader.number.value,
      staleThreshold = 7,
      pool
    )
    val busyBefore = StratumMetrics.shareCount("busy", "ethproxy")
    // the first `threads` run and hold their threads, the next `queue` wait: submitted one by one so the order is known
    val held = (1 to threads + queue).map { i =>
      val f = validator.submit(sealedJob, nonce(i.toLong), MixDigest, 1000)
      eventually((pool.getActiveCount + pool.getQueue.size) shouldBe i)
      f
    }
    pool.getQueue.size shouldBe queue
    StratumMetrics.verifyQueueGauge.value() shouldBe queue.toDouble
    val flood = (1 to 50).map(i => validator.submit(sealedJob, nonce(1000L + i), MixDigest, 1000))
    // answered without a verification thread: none is free
    flood.map(_.futureValue) shouldBe Seq.fill(50)(SubmitOutcome.Busy)
    held.exists(_.isCompleted) shouldBe false
    StratumMetrics.shareCount("busy", "ethproxy") - busyBefore should be >= 50.0
    gate.countDown()
    held.map(_.futureValue) shouldBe Seq.fill(threads + queue)(SubmitOutcome.LowDifficulty)
    // a nonce refused busy is not burnt
    validator.submit(sealedJob, nonce(1001L), MixDigest, 1000).futureValue shouldBe SubmitOutcome.LowDifficulty

    // the hashimotos ran only on the verification threads
    hashedOn.asScala.foreach(_ should fullyMatch regex "stratum-verify-[0-9]+")
    hashedOn.asScala.size should be <= threads
    pool.shutdown()

  "The verification pool" should "be bounded, of daemon threads, apart from the DAG generation thread" taggedAs UnitTest in {
    val pool = ShareValidator.verificationPool(3, 7)
    pools.add(pool)
    pool.getMaximumPoolSize shouldBe 3
    pool.getQueue.remainingCapacity shouldBe 7
    val names = (1 to 3).map(_ => Future(Thread.currentThread)(using ExecutionContext.fromExecutor(pool)).futureValue)
    names.foreach { t =>
      t.isDaemon shouldBe true
      t.getName should startWith("stratum-verify-")
      (t.getName should not).include("dispatcher")
    }
    pool.shutdown()
    val dag = ShareValidator.dagGenerationPool()
    pools.add(dag)
    val dagThread = Future(Thread.currentThread)(using ExecutionContext.fromExecutor(dag)).futureValue
    dagThread.getName shouldBe "stratum-dag-gen"
    dagThread.isDaemon shouldBe true
    dag.shutdown()
  }
