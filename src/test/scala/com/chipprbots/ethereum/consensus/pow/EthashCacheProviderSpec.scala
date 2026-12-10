package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S1 (T004): the shared Ethash light-cache provider that the seal validator and the pool share. */
class EthashCacheProviderSpec extends AnyFlatSpec with Matchers:

  private def seedOf(n: Int): ByteString = ByteString(Array.fill(32)(n.toByte))

  /** A builder that returns a tiny distinct cache and counts its calls. */
  private class CountingBuilder:
    val calls = new AtomicInteger(0)
    def build(epoch: Long, seed: ByteString): Array[Int] =
      calls.incrementAndGet()
      Array(epoch.toInt, seed.head.toInt)

  "EthashCacheProvider" should "return the cache EthashUtils.makeCache gives for the block's epoch and seed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val provider = new EthashCacheProvider()
    val ecip1099 = 2_520_000L
    val c = provider.forBlock(100L, ecip1099)
    c.epoch shouldBe 0L
    c.seed shouldBe EthashUtils.seed(100L, ecip1099)
    c.dagSize shouldBe EthashUtils.dagSize(0L)
    java.util.Arrays.equals(c.cache, EthashUtils.makeCache(0L, EthashUtils.seed(100L, ecip1099))) shouldBe true
  }

  it should "hold two epochs, and evict the oldest inserted when a third is asked for" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val b = new CountingBuilder
    val provider = new EthashCacheProvider(build = b.build)
    provider.forEpoch(0L, seedOf(0))
    provider.forEpoch(1L, seedOf(1))
    provider.forEpoch(0L, seedOf(0)) // a hit: no build, and no reordering (insertion order, as before)
    b.calls.get shouldBe 2
    provider.heldEpochs shouldBe List((1L, seedOf(1)), (0L, seedOf(0)))

    provider.forEpoch(2L, seedOf(2))
    b.calls.get shouldBe 3
    provider.heldEpochs shouldBe List((2L, seedOf(2)), (1L, seedOf(1)))

    provider.forEpoch(1L, seedOf(1)) // still held
    b.calls.get shouldBe 3
    provider.forEpoch(0L, seedOf(0)) // evicted: built again
    b.calls.get shouldBe 4
  }

  it should "build an epoch's cache once for concurrent first callers, and give each the same cache" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val callers = 8
    val gate = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val calls = new AtomicInteger(0)
    val provider = new EthashCacheProvider(build = (epoch, _) =>
      calls.incrementAndGet()
      entered.countDown()
      gate.await(30, TimeUnit.SECONDS) shouldBe true
      Array(epoch.toInt)
    )
    val pool = Executors.newFixedThreadPool(callers)
    try
      val ready = new CountDownLatch(callers)
      val results = (1 to callers).map { _ =>
        pool.submit { () =>
          ready.countDown()
          provider.forEpoch(7L, seedOf(7))
        }
      }
      ready.await(30, TimeUnit.SECONDS) shouldBe true
      entered.await(30, TimeUnit.SECONDS) shouldBe true // one build is running and holds the epoch's cell
      gate.countDown()
      val caches = results.map(_.get(30, TimeUnit.SECONDS))
      calls.get shouldBe 1
      caches.map(_.cache).distinct.size shouldBe 1 // the very same array: one build, shared
    finally pool.shutdownNow()
  }

  it should "build again after a build that failed, rather than keep the failure" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val calls = new AtomicInteger(0)
    val provider = new EthashCacheProvider(build = (epoch, _) =>
      if calls.incrementAndGet() == 1 then throw new IllegalStateException("first build fails")
      Array(epoch.toInt)
    )
    an[IllegalStateException] should be thrownBy provider.forEpoch(3L, seedOf(3))
    provider.forEpoch(3L, seedOf(3)).cache.toList shouldBe List(3)
    calls.get shouldBe 2
    provider.forEpoch(3L, seedOf(3))
    calls.get shouldBe 2
  }

  "EthashCacheProvider.shared" should "be the one instance the seal validator uses" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    (validators.EthashBlockHeaderValidator.cacheProvider should be).theSameInstanceAs(EthashCacheProvider.shared)
  }
