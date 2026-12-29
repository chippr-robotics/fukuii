package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*

/** B-1246: the light cache of a header download's next epoch is built once, ahead, and changes neither which epochs the
  * provider holds nor what a seal check gets.
  */
class EthashCacheAheadSpec extends AnyFlatSpec with Matchers:

  private val mordorEcip1099 = 2_520_000L
  private val farTarget = BigInt(17_000_000)

  /** A provider of tiny caches that records its builds, with a download's [[EthashCacheAhead]] whose builds wait for
    * [[runBuilds]]. The first `failures` builds throw.
    */
  private class Fixture(failures: Int = 0, ecip1099: Long = mordorEcip1099):
    val builds: mutable.Buffer[(Long, ByteString)] = mutable.Buffer.empty
    val caches = new EthashCacheProvider(build = (epoch, seed) =>
      builds += (epoch -> seed)
      if builds.size <= failures then throw new IllegalStateException("no cache")
      Array(epoch.toInt)
    )
    val waiting: mutable.Queue[Runnable] = mutable.Queue.empty
    private val later: Executor = (r: Runnable) => waiting.enqueue(r): Unit
    val ahead = new EthashCacheAhead(caches, ecip1099, later)

    def key(block: Long): (Long, ByteString) = (EthashUtils.epoch(block, ecip1099), EthashUtils.seed(block, ecip1099))

    /** A seal of `block` is checked: its epoch's cache is asked for. */
    def sealOf(block: Long): EthashLightCache = caches.forBlock(block, ecip1099)

    def runBuilds(): Unit = while waiting.nonEmpty do waiting.dequeue().run()

  "EthashCacheAhead" should "ask for the next epoch's cache once per epoch, for the seal check to find" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    f.sealOf(1024)
    Seq(1024L, 2048L, 20_000L, 29_999L).foreach(f.ahead.headersStored(_, farTarget))
    f.waiting.size shouldBe 1
    f.runBuilds()
    f.builds.toList shouldBe List(f.key(0), f.key(30_000))

    f.sealOf(30_000).epoch shouldBe 1L
    f.builds.size shouldBe 2 // found, not built
    Seq(30_000L, 31_024L).foreach(f.ahead.headersStored(_, farTarget))
    f.waiting.size shouldBe 1
    f.runBuilds()
    f.builds.last shouldBe f.key(60_000)
    f.builds.size shouldBe 3
  }

  it should "not build beyond the target, and build once the target is past the boundary" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    f.sealOf(1024)
    f.ahead.headersStored(1024, BigInt(29_999))
    f.waiting shouldBe empty
    f.ahead.headersStored(2048, BigInt(30_000))
    f.waiting.size shouldBe 1
  }

  it should "follow the longer epochs and other seeds of ECIP-1099" taggedAs (UnitTest, ConsensusTest) in {
    def next(block: Long): Long = EthashCacheAhead.nextEpochStart(block, mordorEcip1099)
    next(0) shouldBe 30_000L
    next(29_999) shouldBe 30_000L
    next(30_000) shouldBe 60_000L
    next(2_519_999) shouldBe 2_520_000L
    next(2_520_000) shouldBe 2_580_000L
    next(2_579_999) shouldBe 2_580_000L
    EthashCacheAhead.nextEpochStart(100, Long.MaxValue) shouldBe 30_000L // no ECIP-1099

    val f = new Fixture
    f.sealOf(2_500_000) // epoch 83, of 30,000 blocks
    f.ahead.headersStored(2_500_000, farTarget)
    f.runBuilds()
    f.builds.last shouldBe f.key(2_520_000) // epoch 42, of 60,000
    f.builds.last._1 shouldBe 42L
    f.sealOf(2_520_001)
    f.sealOf(2_579_999)
    f.builds.size shouldBe 2
    f.ahead.headersStored(2_520_001, farTarget)
    f.runBuilds()
    f.builds.last shouldBe f.key(2_580_000)
    f.builds.last._1 shouldBe 43L
  }

  it should "hold and evict the same epochs as without it, another user's among them" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val head = 17_000_000L // what regular sync or the pool checks, while the download is far below
    def heldAfterEach(withAhead: Boolean): (List[List[(Long, ByteString)]], Int) =
      val f = new Fixture
      val held = List(1024L, 15_000L, 30_100L, 45_000L, 60_100L, 90_100L).map { block =>
        f.sealOf(block)
        if withAhead then
          f.ahead.headersStored(block, farTarget)
          f.runBuilds()
          f.caches.heldEpochs should contain(f.key(block)) // the current epoch, still
        f.sealOf(head)
        f.sealOf(block)
        f.caches.heldEpochs
      }
      (held, f.builds.size)
    val (without, buildsWithout) = heldAfterEach(withAhead = false)
    val (having, buildsWith) = heldAfterEach(withAhead = true)
    having shouldBe without
    buildsWith shouldBe buildsWithout + 1 // the epoch after the last, not come to yet
  }

  it should "leave a build that fails to the seal check, and say so once" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture
    f.sealOf(1024)
    val failing = new EthashCacheAhead(f.caches, mordorEcip1099, _ => throw new IllegalStateException("no thread"))
    val (_, events) = LogCapture.captureFrom(LogCapture.callingThread, classOf[EthashCacheAhead].getName) {
      Seq(1024L, 2048L).foreach(failing.headersStored(_, farTarget))
    }
    LogCapture.atInfoOrAbove(events).size shouldBe 1
    f.sealOf(30_000).cache.toList shouldBe List(1)

    val g = new Fixture(failures = 2)
    an[IllegalStateException] should be thrownBy g.sealOf(1024) // as without it: the caller meets the failure
    g.ahead.headersStored(1024, farTarget)
    val (_, said) =
      LogCapture.captureFrom(LogCapture.callingThread, classOf[EthashCacheAhead].getName)(g.runBuilds())
    LogCapture.atInfoOrAbove(said).size shouldBe 1
    g.sealOf(30_000).cache.toList shouldBe List(1) // built where it is needed
    g.builds.size shouldBe 3
  }

  it should "build nothing where no seal is checked" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture
    f.ahead.headersStored(1024, farTarget)
    f.waiting shouldBe empty
    f.sealOf(2048)
    f.ahead.headersStored(2048, farTarget)
    f.waiting.size shouldBe 1
  }

  it should "build a cache once when the seal check comes before the build has begun" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    f.sealOf(1024)
    f.ahead.headersStored(1024, farTarget)
    f.sealOf(30_000).epoch shouldBe 1L // built here
    f.runBuilds()
    f.builds.size shouldBe 2
  }

  it should "have the seal check share the build under way" taggedAs (UnitTest, ConsensusTest) in {
    val begun = new CountDownLatch(1)
    val finish = new CountDownLatch(1)
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val caches = new EthashCacheProvider(build = (epoch, _) =>
      if epoch == 1L then
        calls.incrementAndGet()
        begun.countDown()
        val _ = finish.await(30, TimeUnit.SECONDS)
      Array(epoch.toInt)
    )
    val threads = Executors.newSingleThreadExecutor()
    try
      caches.forBlock(1024, mordorEcip1099)
      new EthashCacheAhead(caches, mordorEcip1099, threads).headersStored(1024, farTarget)
      begun.await(30, TimeUnit.SECONDS) shouldBe true
      caches.heldEpochs.map(_._1) shouldBe List(0L) // set aside, not held
      val got = new AtomicReference[EthashLightCache]
      val sealCheck = new Thread(() => got.set(caches.forBlock(30_000, mordorEcip1099)))
      sealCheck.setDaemon(true)
      sealCheck.start()
      // The build goes on only when the seal check waits for it. One that built the cache itself would be in a timed
      // wait, for `finish`, and never in this state.
      val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
      while sealCheck.getState != Thread.State.WAITING && System.nanoTime() < limit do Thread.onSpinWait()
      sealCheck.getState shouldBe Thread.State.WAITING
      finish.countDown()
      sealCheck.join(30_000L)
      got.get.epoch shouldBe 1L
      calls.get shouldBe 1
    finally
      finish.countDown()
      val _ = threads.shutdownNow()
  }

  it should "build on a daemon thread, which does not hold up the process's exit" taggedAs UnitTest in {
    val done = new CountDownLatch(1)
    @volatile var daemon = false
    EthashCacheAhead.builder.execute { () =>
      daemon = Thread.currentThread.isDaemon
      done.countDown()
    }
    done.await(30, TimeUnit.SECONDS) shouldBe true
    daemon shouldBe true
  }
