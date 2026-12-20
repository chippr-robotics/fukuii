package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ByteBoundedLru

class DecodedNodeCacheKeySpec extends AnyFlatSpec with Matchers:

  private val raw: Array[Byte] = Array.tabulate[Byte](32)(i => (i * 3 + 1).toByte)

  "DecodedNodeCache.Key" should "be equal across ByteString representations" taggedAs UnitTest in {
    val compact = DecodedNodeCache.Key(1L, ByteString(raw))
    val sliced = DecodedNodeCache.Key(1L, ByteString(Array.fill[Byte](5)(7) ++ raw).drop(5))
    val concatenated = DecodedNodeCache.Key(1L, ByteString(raw.take(11)) ++ ByteString(raw.drop(11)))
    sliced shouldBe compact
    concatenated shouldBe compact
    sliced.hashCode shouldBe compact.hashCode
    concatenated.hashCode shouldBe compact.hashCode
  }

  it should "differ on owner or on any single-byte difference" taggedAs UnitTest in {
    val base = DecodedNodeCache.Key(1L, ByteString(raw))
    (base == DecodedNodeCache.Key(2L, ByteString(raw))) shouldBe false
    (0 until 32).foreach { i =>
      val other = raw.clone()
      other(i) = (other(i) ^ 1).toByte
      (base == DecodedNodeCache.Key(1L, ByteString(other))) shouldBe false
    }
    (base == "x") shouldBe false
  }

  "ByteBoundedLru with Key" should "get, replace, remove and evict by recency as before" taggedAs UnitTest in {
    val lru = new ByteBoundedLru[DecodedNodeCache.Key, String](30L, _ => 10L, strongValues = true)
    def k(b: Int) = DecodedNodeCache.Key(1L, ByteString(Array.fill[Byte](32)(b.toByte)))
    lru.put(k(1), "a"); lru.put(k(2), "b"); lru.put(k(3), "c")
    lru.getOrNull(k(1)) shouldBe "a" // k(1) is now most recent; k(2) is eldest
    lru.put(k(4), "d")
    lru.getOrNull(k(2)) shouldBe null
    lru.getOrNull(ByteString(Array.fill[Byte](32)(1)) match { case h => DecodedNodeCache.Key(1L, h.compact) }) shouldBe "a"
    lru.put(k(1), "a2")
    lru.entries shouldBe 3
    lru.getOrNull(k(1)) shouldBe "a2"
    lru.remove(k(3))
    lru.getOrNull(k(3)) shouldBe null
    lru.sizeBytes shouldBe 20L
  }
