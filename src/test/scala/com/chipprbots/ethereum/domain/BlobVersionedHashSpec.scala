package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*

/** A blob versioned hash is exactly 32 bytes (go-ethereum `common.Hash`), whatever builds it: the transaction decoder,
  * JSON-RPC arguments, stored bodies or a test. The version byte is a validity rule, not a shape rule, so any version
  * constructs.
  */
// scalastyle:off magic.number
class BlobVersionedHashSpec extends AnyFlatSpec with Matchers:

  "BlobVersionedHash" should "construct from exactly 32 bytes, whatever the version byte" taggedAs UnitTest in {
    for version <- Seq(0x00, 0x01, 0x02, 0xff) do
      val bytes = ByteString(version.toByte +: Array.fill[Byte](31)(7))
      BlobVersionedHash(bytes).value shouldBe bytes
  }

  it should "refuse 0, 31 and 33 bytes" taggedAs UnitTest in {
    for n <- Seq(0, 31, 33) do
      val e = the[IllegalArgumentException] thrownBy BlobVersionedHash(ByteString(Array.fill[Byte](n)(1)))
      e.getMessage should include(s"got $n")
  }

  it should "refuse a 33-byte value through its RLP codec" taggedAs UnitTest in {
    val codec = summon[rlp.RLPCodec[BlobVersionedHash]]
    an[IllegalArgumentException] should be thrownBy codec.decode(RLPValue(Array.fill[Byte](33)(1)))
    codec.decode(RLPValue(Array.fill[Byte](32)(1))).value shouldBe ByteString(Array.fill[Byte](32)(1))
  }
