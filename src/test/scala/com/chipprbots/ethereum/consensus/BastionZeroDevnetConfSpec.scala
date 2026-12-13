package com.chipprbots.ethereum.consensus

import java.io.File

import scala.io.Source
import scala.util.Using

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.BlockchainsConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** Spec 032 T045, B-760: the ETC fork devnet conf (`src/test/resources/spec032/devnet`, named for spec 032's first
  * split) loads through the operator's path (`custom-chains-dir`) and schedules what its comment says: ETC Fork 1 at
  * block 10, ETC Fork 2 at block 20, both by block number. The conf is a test resource; no shipped chain carries the
  * keys (ChainConfigMatrixSpec).
  */
class BastionZeroDevnetConfSpec extends AnyFlatSpec with Matchers:

  private val Network = "gorgoroth-bastion-zero"
  private val DevnetDir: File = new File(getClass.getResource("/spec032/devnet").toURI)

  private lazy val devnet: BlockchainConfig =
    BlockchainsConfig(
      ConfigFactory
        .empty()
        .withValue("network", ConfigValueFactory.fromAnyRef(Network))
        .withValue("custom-chains-dir", ConfigValueFactory.fromAnyRef(DevnetDir.getAbsolutePath))
    ).blockchainConfig

  private def genesisData =
    val name = devnet.customGenesisFileOpt.getOrElse(fail("the devnet conf names no genesis file"))
    val json = Using.resource(Source.fromResource(name))(_.mkString)
    GenesisDataLoader.parseGenesisData(json).get

  "The ETC fork devnet conf" should "load through custom-chains-dir as an ETC chain with its own ids" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    devnet.networkType shouldBe NetworkType.ETC
    devnet.chainId.value shouldBe BigInt(2215)
    devnet.networkId shouldBe 2215
    devnet.forkBlockNumbers.spiralBlockNumber shouldBe BigInt(0)
    devnet.messConfig.reactivationBlock.forall(_ >= BigInt("1000000000000000000")) shouldBe true
  }

  it should "schedule ETC Fork 1 at block 10 and ETC Fork 2 at block 20" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    devnet.etcForkSchedule shouldBe EtcForkSchedule(
      fork1 = Some(ForkActivation.AtBlock(10)),
      fork2 = Some(ForkActivation.AtBlock(20))
    )
    devnet.isPinnedZeroBaseFee shouldBe true
  }

  it should "gate each fork at its block: Spiral to 9, Fork 1 from 10, Fork 2 from 20" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val ts = Timestamp(1_000L)
    val spiral = EvmConfig.forBlock(9, ts, devnet)
    val fork1 = EvmConfig.forBlock(10, ts, devnet)
    val fork2 = EvmConfig.forBlock(20, ts, devnet)
    spiral.eip6780Enabled shouldBe false
    spiral.eip7702Enabled shouldBe false
    fork1.eip6780Enabled shouldBe true
    fork1.eip7951Enabled shouldBe false // deferred by the Fork 1 Meta draft (B-924)
    fork1.eip7702Enabled shouldBe true
    spiral.opCodeList shouldBe EvmConfig.SpiralOpCodes
    fork1.opCodeList shouldBe EvmConfig.EtcFork1OpCodes
    // Fork 2's EVM overlay is empty until EIP-8141's ETC profile: the same config but for the fee schedule instance
    fork2.copy(feeSchedule = fork1.feeSchedule) shouldBe fork1
    fork2.feeSchedule.getClass shouldBe fork1.feeSchedule.getClass
    devnet.isFeeMarketActive(9, ts) shouldBe false
    devnet.isFeeMarketActive(10, ts) shouldBe true
    devnet.isEip7702Active(9, ts) shouldBe false
    devnet.isEip7702Active(10, ts) shouldBe true
    devnet.isEip7623Active(19, ts) shouldBe false
    devnet.isEip7623Active(20, ts) shouldBe true
    devnet.isEip7825Active(19, ts) shouldBe false
    devnet.isEip7825Active(20, ts) shouldBe true
  }

  it should "give a genesis header with no base fee (ETC Fork 1 is not active at block 0)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    GenesisDataLoader.genesisHeader(genesisData)(using devnet).extraFields shouldBe HefEmpty
  }

  it should "advertise ETC Fork 1 and Fork 2 in the fork id, as block forks 10 and 20" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val forks = ForkId.gatherForks(devnet, genesisTimestamp = 0L)
    (forks should contain).allOf(BigInt(10), BigInt(20))
    val genesisHash = GenesisDataLoader.genesisHeader(genesisData)(using devnet).hash.value
    val before = ForkId.create(genesisHash, 0L, devnet)(BigInt(9))
    before.next shouldBe Some(BigInt(10))
    ForkId.create(genesisHash, 0L, devnet)(BigInt(10)).next shouldBe Some(BigInt(20))
    ForkId.create(genesisHash, 0L, devnet)(BigInt(20)).next shouldBe None
  }
