package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** `Address.hashCode` is computed once per instance; it must stay the value it always had (the bytes' hash), so that
  * hash-ordered iteration over sets and maps of addresses (and so anything derived from it) is unchanged.
  */
class AddressHashSpec extends AnyFlatSpec with Matchers:

  "Address.hashCode" should "equal the hash of its bytes, and agree with equals" taggedAs UnitTest in {
    val r = new java.util.Random(3)
    (1 to 500).foreach { _ =>
      val raw = new Array[Byte](20); r.nextBytes(raw)
      val a = Address(raw)
      val b = Address(ByteString(raw.clone()))
      a.hashCode shouldBe ByteString(raw).hashCode
      a shouldBe b
      a.hashCode shouldBe b.hashCode
    }
    Address(0x1234L).hashCode shouldBe Address(0x1234L).bytes.hashCode
  }

  "Address.equals" should "be value equality across ByteString representations" taggedAs UnitTest in {
    val raw = Array.tabulate[Byte](20)(i => (i + 1).toByte)
    val compact = Address(ByteString(raw))
    val sliced = Address(ByteString(Array.fill[Byte](7)(9) ++ raw).drop(7))
    val concatenated = Address(ByteString(raw.take(8)) ++ ByteString(raw.drop(8)))
    val padded = Address(ByteString(raw.drop(10)))
    sliced shouldBe compact
    concatenated shouldBe compact
    compact shouldBe sliced
    sliced.hashCode shouldBe compact.hashCode
    concatenated.hashCode shouldBe compact.hashCode
    padded shouldBe Address(ByteString(Array.fill[Byte](10)(0) ++ raw.drop(10)))
    (compact == padded) shouldBe false
    compact.equals("not an address") shouldBe false
  }

  it should "differ on any single-byte difference" taggedAs UnitTest in {
    val raw = Array.tabulate[Byte](20)(i => (i * 7).toByte)
    val base = Address(raw)
    (0 until 20).foreach { i =>
      val other = raw.clone()
      other(i) = (other(i) ^ 1).toByte
      (base == Address(other)) shouldBe false
    }
  }
