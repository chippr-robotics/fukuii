package com.chipprbots.ethereum.network

import java.util.zip.CRC32

import org.apache.pekko.util.ByteString

import cats.effect.SyncIO

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.*
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.forkid.ForkIdValidationResult.*
import com.chipprbots.ethereum.forkid.ForkIdValidator
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteUtils.bigIntToBytes
import com.chipprbots.ethereum.utils.Config.*

/** Spec 032 slice 7 (T071): Bogotá, Hegotá's execution-layer fork, in the EIP-6122 fork id.
  *
  * go-ethereum gathers every `*Time` field of `ChainConfig`, `BogotaTime` included, and sorts them
  * (core/forkid/forkid.go `gatherForks`); its `CheckConfigForkOrder` puts Bogotá after Amsterdam and before BPO3
  * (params/config.go, master 91bc0a9). No public network schedules Bogotá yet, so the schedule here is synthetic:
  * hive's devp2p fixture chain (see [[ForkIdHiveAmsterdamSpec]]: genesis 1518c33d…52024c, forks 60/120/180/240/300/360)
  * with Bogotá added at 420.
  *
  * Each pinned checksum was computed outside fukuii (Python `zlib.crc32` over the genesis hash followed by each passed
  * fork as a big-endian uint64), and the same computation reproduces hive's Amsterdam value 0x5942bfc2. `checksum`
  * below repeats it with java.util.zip.CRC32, independently of ForkId's fold.
  */
class ForkIdBogotaSpec extends AnyWordSpec with Matchers:

  private val GenesisTimestamp: Long = 0L
  private val Bogota: Long = 420L

  private val fixtureGenesisHash =
    ByteString(Hex.decode("1518c33dab6ed4dbb2d0c48239ac2f00acc0e28dc43660bb745a0f127552024c"))

  /** hive's chain as fukuii.sh configures it (London = 0, which fukuii.sh passes as london-block-number and an older
    * fukuii.sh as the olympia-block-number alias, see ForkIdHiveAmsterdamSpec; set directly here), with Amsterdam at
    * 360 and Bogotá at 420.
    */
  private val fixtureConf: BlockchainConfig =
    val hive = blockchains.blockchains("hive")
    hive.copy(
      forkBlockNumbers = hive.forkBlockNumbers.copy(londonBlockNumber = 0),
      forkTimestamps = hive.forkTimestamps.copy(
        shanghaiTimestamp = Some(0L),
        cancunTimestamp = Some(60L),
        pragueTimestamp = Some(120L),
        osakaTimestamp = Some(180L),
        bpo1Timestamp = Some(240L),
        bpo2Timestamp = Some(300L),
        amsterdamTimestamp = Some(360L),
        bogotaTimestamp = Some(Bogota)
      )
    )

  private val throughAmsterdam: List[BigInt] = List(60, 120, 180, 240, 300, 360)

  private def checksum(forks: Seq[BigInt]): Long =
    val crc = new CRC32()
    crc.update(fixtureGenesisHash.toArray)
    forks.foreach(f => crc.update(bigIntToBytes(f, 8)))
    crc.getValue

  private def create(conf: BlockchainConfig, ts: Long): ForkId =
    ForkId.create(fixtureGenesisHash, GenesisTimestamp, conf)(BigInt(600), ts)

  "ForkId with a synthetic Bogotá timestamp" must {

    "gather Bogotá after Amsterdam" taggedAs (UnitTest, NetworkTest) in {
      ForkId.gatherBlockForks(fixtureConf) shouldBe empty
      ForkId.gatherTimestampForks(fixtureConf, GenesisTimestamp) shouldBe throughAmsterdam :+ BigInt(Bogota)
    }

    "announce Bogotá as next from Amsterdam, then accumulate it" taggedAs (UnitTest, NetworkTest) in {
      checksum(throughAmsterdam) shouldBe 0x5942bfc2L // hive's Amsterdam value: the computation is the right one
      checksum(throughAmsterdam :+ BigInt(Bogota)) shouldBe 0x34aff007L
      create(fixtureConf, 360) shouldBe ForkId(0x5942bfc2L, Some(BigInt(Bogota)))
      create(fixtureConf, Bogota - 1) shouldBe ForkId(0x5942bfc2L, Some(BigInt(Bogota)))
      create(fixtureConf, Bogota) shouldBe ForkId(0x34aff007L, None)
      create(fixtureConf, 6000) shouldBe ForkId(0x34aff007L, None)
    }

    "leave the Amsterdam fork id unchanged on a chain without Bogotá" taggedAs (UnitTest, NetworkTest) in {
      val noBogota = fixtureConf.copy(forkTimestamps = fixtureConf.forkTimestamps.copy(bogotaTimestamp = None))
      create(noBogota, 6000) shouldBe ForkId(0x5942bfc2L, None)
    }

    "fold Bogotá before a later BPO3, in go-ethereum's order" taggedAs (UnitTest, NetworkTest) in {
      val withBpo3 = fixtureConf.copy(forkTimestamps = fixtureConf.forkTimestamps.copy(bpo3Timestamp = Some(480L)))
      ForkId.gatherTimestampForks(withBpo3, GenesisTimestamp) shouldBe throughAmsterdam ++ List[BigInt](Bogota, 480)
      create(withBpo3, Bogota) shouldBe ForkId(0x34aff007L, Some(BigInt(480)))
      create(withBpo3, 480) shouldBe ForkId(0x0e6382edL, None)
      checksum(throughAmsterdam ++ List[BigInt](Bogota, 480)) shouldBe 0x0e6382edL
    }

    "hash Bogotá once when it shares Amsterdam's timestamp" taggedAs (UnitTest, NetworkTest) in {
      val sameTime = fixtureConf.copy(forkTimestamps = fixtureConf.forkTimestamps.copy(bogotaTimestamp = Some(360L)))
      ForkId.gatherTimestampForks(sameTime, GenesisTimestamp) shouldBe throughAmsterdam
      create(sameTime, 360) shouldBe ForkId(0x5942bfc2L, None)
    }

    "drop Bogotá at or before the genesis time, as every timestamp fork" taggedAs (UnitTest, NetworkTest) in {
      ForkId.gatherTimestampForks(fixtureConf, genesisTimestamp = Bogota) shouldBe Nil
    }

    // B-710. go-ethereum's forkid_test.go (master, checked 2026-12-06) has no Bogotá vector, and the bogota-devnet-2
    // genesis hash is not obtainable offline, so the closest oracle is Sepolia: its Amsterdam checksum 0x6c1d9423 is
    // go-ethereum's own vector (ForkIdSepoliaSpec), and the Python computation named above reproduces every Sepolia
    // vector from the genesis hash to it. Bogotá is then added at devnet-2's bogotaTime, 1793288040 (research.md
    // § 11); it is a synthetic schedule on Sepolia, not a published one.
    "fold Bogotá after Amsterdam on Sepolia's real chain" taggedAs (UnitTest, NetworkTest) in {
      val sepolia = blockchains.blockchains("sepolia")
      val sepoliaGenesis =
        ByteString(Hex.decode("25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9"))
      val sepoliaGenesisTs = 1633267481L
      val bogotaTs = 1793288040L
      val withBogota = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
      def at(ts: Long) = ForkId.create(sepoliaGenesis, sepoliaGenesisTs, withBogota)(1735372, ts)
      at(1791294816) shouldBe ForkId(0x6c1d9423L, Some(BigInt(bogotaTs))) // go-ethereum's Amsterdam hash, Bogotá next
      at(bogotaTs - 1) shouldBe ForkId(0x6c1d9423L, Some(BigInt(bogotaTs)))
      at(bogotaTs) shouldBe ForkId(0x7c3c0e6eL, None)
    }

    "advertise only Bogotá on a devnet whose every earlier fork is at genesis (bogota-devnet-2's shape)" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      // chain id 7076692741, genesis time 1793284200, bogotaTime 1793288040, everything through Amsterdam at 0. Forks at
      // or before the genesis time drop out (go-ethereum gatherForks), so the id is crc32(genesis hash), next = Bogotá.
      val devnetGenesisTs = 1793284200L
      val devnetBogota = 1793288040L
      val devnet = fixtureConf.copy(forkTimestamps =
        fixtureConf.forkTimestamps.copy(
          cancunTimestamp = Some(0L),
          pragueTimestamp = Some(0L),
          osakaTimestamp = Some(0L),
          bpo1Timestamp = None,
          bpo2Timestamp = None,
          amsterdamTimestamp = Some(0L),
          bogotaTimestamp = Some(devnetBogota)
        )
      )
      ForkId.gatherTimestampForks(devnet, devnetGenesisTs) shouldBe List(BigInt(devnetBogota))
      def at(ts: Long) = ForkId.create(fixtureGenesisHash, devnetGenesisTs, devnet)(0, ts)
      at(devnetGenesisTs) shouldBe ForkId(checksum(Nil), Some(BigInt(devnetBogota)))
      at(devnetBogota) shouldBe ForkId(checksum(List(BigInt(devnetBogota))), None)
    }

    "accept an up-to-date peer and refuse a stale one across Bogotá" taggedAs (UnitTest, NetworkTest) in {
      import ForkIdValidator.syncIoLogger
      def validate(ts: Long, remote: ForkId) =
        ForkIdValidator
          .validatePeer[SyncIO](fixtureGenesisHash, GenesisTimestamp, fixtureConf)(BigInt(600), ts, remote)
          .unsafeRunSync()
      validate(Bogota - 1, ForkId(0x5942bfc2L, Some(BigInt(Bogota)))) shouldBe Connect
      validate(Bogota - 1, ForkId(0x5942bfc2L, None)) shouldBe Connect // not past Bogotá yet: it may still upgrade
      validate(Bogota, ForkId(0x34aff007L, None)) shouldBe Connect
      validate(Bogota, ForkId(0x5942bfc2L, Some(BigInt(Bogota)))) shouldBe Connect // syncing towards Bogotá
      validate(Bogota, ForkId(0x5942bfc2L, None)) shouldBe ErrRemoteStale // a node without Bogotá
      // EIP-2124 rule 1a: same Amsterdam hash, but the remote announces a fork at 380, which our head (400) has passed
      validate(400, ForkId(0x5942bfc2L, Some(BigInt(380)))) shouldBe ErrLocalIncompatibleOrStale
      // rule 3: a hash over a Bogotá time we do not have (430) is in neither our past nor our future
      validate(Bogota, ForkId(checksum(throughAmsterdam :+ BigInt(430)), None)) shouldBe ErrLocalIncompatibleOrStale
      // rule 2, for contrast: a past local hash (BPO2's) whose `next` is not our Amsterdam is a stale remote
      validate(Bogota, ForkId(0x7f723d62L, Some(BigInt(370)))) shouldBe ErrRemoteStale
    }
  }
