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

/** Spec 032 T045: the Bastion + Olympia Zero devnet conf (`src/test/resources/spec032/devnet`) loads through the
  * operator's path (`custom-chains-dir`) and schedules what its comment says: Bastion at block 10, Olympia Zero at
  * block 20, both by block number, nothing else past Spiral. The conf is a test resource; no shipped chain carries the
  * keys (EvmConfigPerEipFlagsSpec "Frames overlay still empty", ChainConfigMatrixSpec).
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

  "The Bastion + Olympia Zero devnet conf" should "load through custom-chains-dir as an ETC chain with its own ids" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    devnet.networkType shouldBe NetworkType.ETC
    devnet.chainId.value shouldBe BigInt(2215)
    devnet.networkId shouldBe 2215
    devnet.forkBlockNumbers.spiralBlockNumber shouldBe BigInt(0)
    devnet.forkBlockNumbers.olympiaBlockNumber shouldBe BigInt("1000000000000000000")
    devnet.messConfig.reactivationBlock.forall(_ >= BigInt("1000000000000000000")) shouldBe true
  }

  it should "schedule Bastion at block 10 and Olympia Zero at block 20, and no Frames" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    devnet.etcForkSchedule shouldBe EtcForkSchedule(
      bastion = Some(ForkActivation.AtBlock(10)),
      olympiaZero = Some(ForkActivation.AtBlock(20))
    )
    devnet.isPinnedZeroBaseFee shouldBe true
  }

  it should "gate each fork at its block: Spiral to 9, Bastion from 10, Olympia Zero's fee market from 20" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val ts = Timestamp(1_000L)
    val spiral = EvmConfig.forBlock(9, ts, devnet)
    val bastion = EvmConfig.forBlock(10, ts, devnet)
    val zero = EvmConfig.forBlock(20, ts, devnet)
    spiral.eip6780Enabled shouldBe false
    bastion.eip6780Enabled shouldBe true
    bastion.eip7951Enabled shouldBe true
    zero.eip6780Enabled shouldBe true
    spiral.opCodeList shouldBe EvmConfig.SpiralOpCodes
    bastion.opCodeList shouldBe EvmConfig.EtcBastionOpCodes
    zero.opCodeList shouldBe EvmConfig.EtcBastionZeroOpCodes
    devnet.isFeeMarketActive(19, ts) shouldBe false
    devnet.isFeeMarketActive(20, ts) shouldBe true
  }

  it should "give a genesis header with no base fee (Olympia Zero is not active at block 0)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    GenesisDataLoader.genesisHeader(genesisData)(using devnet).extraFields shouldBe HefEmpty
  }

  it should "advertise Bastion and Olympia Zero in the fork id, as block forks 10 and 20" taggedAs (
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
