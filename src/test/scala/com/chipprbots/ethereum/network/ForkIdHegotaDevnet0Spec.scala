package com.chipprbots.ethereum.network

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.*
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.*

/** EIP-2124 / EIP-6122 fork id for hegota-devnet-0 (B-929, spec 033 T009), from the SHIPPED chain config.
  *
  * Ground truth:
  *   - the post-Bogotá checksum 0x055bc917 is what the live network reports (`eth_config` → `current.forkId`,
  *     2026-12-14; `next` is null)
  *   - both checksums were computed independently as CRC32 over the genesis hash, then the passed fork's timestamp as a
  *     big-endian uint64 (Python `zlib.crc32`), which reproduces the live value above
  *
  * Every fork through Amsterdam is at 0, before the genesis timestamp 1797247140, so the EIP-6122 "at or before
  * genesis" rule drops all seven and leaves Bogotá as the only checksum entry, as Amsterdam is on Platåberget.
  */
class ForkIdHegotaDevnet0Spec extends AnyWordSpec with Matchers:

  private val hegotaConf = blockchains.blockchains("hegota-devnet-0")

  private val GenesisTimestamp: Long = 1797247140L
  private val BogotaTimestamp: Long = 1797254880L

  private val hegotaGenesisHash =
    ByteString(Hex.decode("5007c225d6a8656c8d3e01ec3cfa9823490b8df1f5e3835999162d7bfc48a758"))

  /** Block number is irrelevant: the chain carries no block forks, which the first case below asserts. */
  private def create(ts: Long): ForkId =
    ForkId.create(hegotaGenesisHash, GenesisTimestamp, hegotaConf)(BigInt(0), ts)

  "ForkId for hegota-devnet-0" must {

    "carry no block forks, so the checksum chain reaches the timestamp forks" taggedAs (UnitTest, NetworkTest) in {
      ForkId.gatherBlockForks(hegotaConf) shouldBe empty
    }

    "drop the seven genesis-active timestamp forks and keep Bogota alone" taggedAs (UnitTest, NetworkTest) in {
      ForkId.gatherTimestampForks(hegotaConf, GenesisTimestamp) shouldBe List(BigInt(BogotaTimestamp))
    }

    "advertise the genesis checksum with Bogota next, before Bogota" taggedAs (UnitTest, NetworkTest) in {
      create(GenesisTimestamp) shouldBe ForkId(0x155f9ff5L, Some(BigInt(BogotaTimestamp)))
      create(BogotaTimestamp - 1) shouldBe ForkId(0x155f9ff5L, Some(BigInt(BogotaTimestamp)))
    }

    "accumulate Bogota into the checksum the live network advertises, with no next fork" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      create(BogotaTimestamp) shouldBe ForkId(0x055bc917L, None)
      create(2000000000L) shouldBe ForkId(0x055bc917L, None)
    }
  }
