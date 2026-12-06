package com.chipprbots.ethereum.forkid

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.*
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.forkid.ForkId.*
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.utils.Config.*

class ForkIdSpec extends AnyWordSpec with Matchers:

  val config = blockchains

  "ForkId" must {
    // B-710: create(head) fixes the head timestamp at 0, the bug behind #1429 on a timestamp-fork chain.
    "refuse the one-argument create where a timestamp fork is scheduled" in {
      val sepolia = blockchains.blockchains("sepolia")
      val genesis = ByteString(Hex.decode("25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9"))
      an[IllegalArgumentException] should be thrownBy ForkId.create(genesis, 1633267481L, sepolia)(1735372)
      // the two-argument form is the one that carries the timestamp
      ForkId.create(genesis, 1633267481L, sepolia)(1735372, 1791294816L) shouldBe ForkId(0x6c1d9423L, None)
    }

    "keep the one-argument create for a block-only chain, where it equals the two-argument form at timestamp 0" in {
      val etc = blockchains.blockchains("etc")
      val genesis = ByteString(Hex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))
      ForkId.gatherTimestampForks(etc, 0L) shouldBe empty
      ForkId.create(genesis, 0L, etc)(20000000) shouldBe ForkId.create(genesis, 0L, etc)(20000000, 0L)
    }

    "gatherForks for all chain configurations without errors" in {
      config.blockchains.map { case (name, conf) => (name, gatherForks(conf, 0L)) }
    }
    "gatherForks for the etc chain correctly" in {
      val res = config.blockchains.map { case (name, conf) => (name, gatherForks(conf, 0L)) }
      res("etc") shouldBe List(
        1150000, 2500000, 3000000, 5000000, 5900000, 8772000, 9573000, 10500839, 11700000, 13189133, 14525000, 19250000
      )
    }

    "create correct ForkId for ETC mainnet blocks" in {
      val etcConf = config.blockchains("etc")
      val etcGenesisHash = ByteString(Hex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))
      def create(head: BigInt) = ForkId.create(etcGenesisHash, 0L, etcConf)(head)

      // At block 0, report genesis ForkId per EIP-2124 and Core-Geth reference implementation
      create(0) shouldBe ForkId(0xfc64ec04L, Some(1150000)) // Unsynced (genesis)
      create(1149999) shouldBe ForkId(0xfc64ec04L, Some(1150000)) // Last Frontier block
      create(1150000) shouldBe ForkId(0x97c2c34cL, Some(2500000)) // First Homestead block
      create(1919999) shouldBe ForkId(0x97c2c34cL, Some(2500000)) // Last Homestead block
      create(2500000) shouldBe ForkId(0xdb06803fL, Some(3000000))
      create(3000000 - 1) shouldBe ForkId(0xdb06803fL, Some(3000000))
      create(3000000) shouldBe ForkId(0xaff4bed4L, Some(5000000))
      create(5000000 - 1) shouldBe ForkId(0xaff4bed4L, Some(5000000))
      create(5000000) shouldBe ForkId(0xf79a63c0L, Some(5900000))
      create(5900000 - 1) shouldBe ForkId(0xf79a63c0L, Some(5900000))
      create(5900000) shouldBe ForkId(0x744899d6L, Some(8772000))
      create(8772000 - 1) shouldBe ForkId(0x744899d6L, Some(8772000))
      create(8772000) shouldBe ForkId(0x518b59c6L, Some(9573000))
      create(9573000 - 1) shouldBe ForkId(0x518b59c6L, Some(9573000))
      create(9573000) shouldBe ForkId(0x7ba22882L, Some(10500839))
      create(10500839 - 1) shouldBe ForkId(0x7ba22882L, Some(10500839))
      create(10500839) shouldBe ForkId(0x9007bfccL, Some(11700000))
      create(11700000 - 1) shouldBe ForkId(0x9007bfccL, Some(11700000))
      create(11700000) shouldBe ForkId(0xdb63a1caL, Some(13189133))
      create(13189133 - 1) shouldBe ForkId(0xdb63a1caL, Some(13189133))
      create(13189133) shouldBe ForkId(0x0f6bf187L, Some(14525000)) // First Magneto block
      create(14525000 - 1) shouldBe ForkId(0x0f6bf187L, Some(14525000))
      create(14525000) shouldBe ForkId(0x7fd1bb25L, Some(19250000)) // First Mystique block
      create(19250000 - 1) shouldBe ForkId(0x7fd1bb25L, Some(19250000))
      create(19250000) shouldBe ForkId(0xbe46d57cL, None) // First Spiral block, the last scheduled fork
    }

    "create correct ForkId for mordor blocks" in {
      val mordorConf = config.blockchains("mordor")
      val mordorGenesisHash = ByteString(Hex.decode("a68ebde7932eccb177d38d55dcc6461a019dd795a681e59b5a3e4f3a7259a3f1"))
      def create(head: BigInt) = ForkId.create(mordorGenesisHash, 0L, mordorConf)(head)

      // At block 0, report genesis ForkId per EIP-2124 and Core-Geth reference implementation
      create(0) shouldBe ForkId(0x175782aaL, Some(301243)) // Unsynced (genesis)
      create(301242) shouldBe ForkId(0x175782aaL, Some(301243))
      create(301243) shouldBe ForkId(0x604f6ee1L, Some(999983))
      create(999982) shouldBe ForkId(0x604f6ee1L, Some(999983))
      create(999983) shouldBe ForkId(0xf42f5539L, Some(2520000))
      create(2519999) shouldBe ForkId(0xf42f5539L, Some(2520000))
      create(2520000) shouldBe ForkId(0x66b5c286L, Some(3985893))
      create(3985893 - 1) shouldBe ForkId(0x66b5c286L, Some(3985893))
      create(3985893) shouldBe ForkId(0x92b323e0L, Some(5520000)) // First Magneto block
      create(5520000 - 1) shouldBe ForkId(0x92b323e0L, Some(5520000))
      create(5520000) shouldBe ForkId(0x8c9b1797L, Some(9957000)) // First Mystique block
      create(9957000 - 1) shouldBe ForkId(0x8c9b1797L, Some(9957000))
      // Spiral is the latest scheduled fork on Mordor, so next is None, as core-geth's 0 (spec 032 Q1: no placeholder).
      create(9957000) shouldBe ForkId(0x3a6b00d7L, None)
      create(20000000) shouldBe ForkId(0x3a6b00d7L, None)
    }

    "follow EIP-2124 specification for ForkId at all block heights" in {
      // Verify that ForkId calculation strictly follows EIP-2124 specification
      // and matches Core-Geth reference implementation behavior.
      // Core-Geth test case: {0, 0, ID{Hash: checksumToBytes(0xfc64ec04), Next: 1150000}}
      val etcConf = config.blockchains("etc")
      val etcGenesisHash = ByteString(Hex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))
      def create(head: BigInt) = ForkId.create(etcGenesisHash, 0L, etcConf)(head)

      // At block 0, report genesis ForkId (not latest fork)
      create(0) shouldBe ForkId(0xfc64ec04L, Some(1150000))

      // Verify that ForkId changes correctly when passing fork blocks
      create(1) shouldBe ForkId(0xfc64ec04L, Some(1150000))
      create(1149999) shouldBe ForkId(0xfc64ec04L, Some(1150000))
      create(1150000) shouldBe ForkId(0x97c2c34cL, Some(2500000))

      // Spiral is the latest scheduled fork: no next fork (spec 032 Q1)
      create(19250000) shouldBe ForkId(0xbe46d57cL, None)
      create(20000000) shouldBe ForkId(0xbe46d57cL, None)
    }

    // Here's a couple of tests to verify the proper RLP encoding (since FORK_HASH is a 4 byte binary but FORK_NEXT is an 8 byte quantity):
    "be correctly encoded via rlp" in {
      roundTrip(ForkId(0, None), "c6840000000080")
      roundTrip(ForkId(0xdeadbeefL, Some(0xbaddcafeL)), "ca84deadbeef84baddcafe")

      val maxUInt64 = (BigInt(0x7fffffffffffffffL) << 1) + 1
      maxUInt64.toByteArray shouldBe Array(0, -1, -1, -1, -1, -1, -1, -1, -1)
      val maxUInt32 = BigInt(0xffffffffL)
      maxUInt32.toByteArray shouldBe Array(0, -1, -1, -1, -1)

      roundTrip(ForkId(maxUInt32, Some(maxUInt64)), "ce84ffffffff88ffffffffffffffff")
    }
  }

  private def roundTrip(forkId: ForkId, hex: String) =
    encode(forkId.toRLPEncodable) shouldBe Hex.decode(hex)
    decode[ForkId](Hex.decode(hex)) shouldBe forkId
