package com.chipprbots.ethereum.blockchain.data

import org.apache.pekko.util.ByteString

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.ConfigValidator
import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.chainspec.GenesisHash
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderExtraFieldsError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderGasLimitError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.DifficultyAgnosticValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** wasp-devnet-0 (B-1023), the ETC community's devnet for the Wasp fork (ECIP-1132 with ECIP-1131), built from the
  * SHIPPED configuration of the wasp-devnet-0 branch.
  *
  * Ground truth, independent of this implementation:
  *   - genesis hash and fork ids (0x3e50e531 before Wasp, 0x259dae6b from it): the devnet's README in
  *     github.com/etc-clients/devnets at 01b8c64, which that repository's tools/check.py recomputes from genesis.json
  *   - scripts/wasp-devnet-0/genesis.json: a copy of the published wasp-devnet-0/metadata/genesis.json
  *   - state root: the empty trie, as the genesis has no account
  */
class WaspDevnet0ChainSpec extends AnyFlatSpec with Matchers:

  private val GenesisHash0x = "0x4ae796ad25dfc961be00469749ee356b1433acdde5d13e6b0befa019514663e8"
  private val GenesisStateRoot = "56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"
  private val GenesisTimestamp = 1797638400L // 2026-12-19 00:00:00 UTC
  private val WaspBlock = BigInt(100)
  private val ChainIdValue = BigInt(655271796)

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private lazy val entry: TypesafeConfig = shippedRoot.getConfig("fukuii.blockchains.wasp-devnet-0")

  private lazy val devnet: BlockchainConfig = BlockchainConfig.fromRawConfig(entry)

  private class Env extends EphemBlockchainTestSetup

  private def headerAt(n: BigInt, fields: BlockHeader.HeaderExtraFields, gasUsed: Long = 0): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(n),
      unixTimestamp = Timestamp(GenesisTimestamp + 13 * n.toLong),
      gasLimit = GasAmount(8_000_000),
      gasUsed = GasAmount(gasUsed),
      difficulty = Difficulty.Zero,
      extraData = ByteString("wasp-devnet-0".getBytes),
      extraFields = fields
    )

  "the shipped wasp-devnet-0 chain config" should "load as an ETC chain with its own chain and network id" taggedAs (
    UnitTest
  ) in {
    devnet.networkType shouldBe NetworkType.ETC
    devnet.chainId shouldBe ChainId(ChainIdValue)
    devnet.networkId shouldBe 655271796L
    devnet.terminalTotalDifficulty shouldBe None
    entry.getString("consensus") shouldBe "ethash-pow"
    entry.getBoolean("sync.do-snap-sync") shouldBe false
    devnet.bootstrapNodes should have size 4
    devnet.messConfig.enabled shouldBe false
    devnet.monetaryPolicyConfig.eraDuration shouldBe 5000000
  }

  it should "activate every ETC fork through Spiral at genesis, Wasp at block 100 and no Stinger" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = devnet.forkBlockNumbers
    Seq(
      f.frontierBlockNumber,
      f.homesteadBlockNumber,
      f.eip150BlockNumber,
      f.eip155BlockNumber,
      f.eip160BlockNumber,
      f.difficultyBombPauseBlockNumber,
      f.difficultyBombContinueBlockNumber,
      f.difficultyBombRemovalBlockNumber,
      f.atlantisBlockNumber,
      f.aghartaBlockNumber,
      f.phoenixBlockNumber,
      f.ecip1099BlockNumber,
      f.magnetoBlockNumber,
      f.mystiqueBlockNumber,
      f.spiralBlockNumber
    ).foreach(_ shouldBe BigInt(0))
    devnet.etcForkSchedule shouldBe EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(WaspBlock)), stinger = None)
  }

  it should "carry no Mordor or ETC mainnet fork height" taggedAs (UnitTest, ConsensusTest) in {
    val MordorAndMainnetHeights = Set[BigInt](
      301243, 999983, 2380000, 2520000, 3985893, 5520000, 9957000, 10400000, // Mordor
      1150000, 2500000, 3000000, 5000000, 5900000, 8772000, 9573000, 10500839, 11700000, 13189133, 14525000,
      19250000 // ETC mainnet
    )
    (devnet.forkBlockNumbers.all ++ devnet.etcForkSchedule.blockActivations).toSet
      .intersect(MordorAndMainnetHeights) shouldBe empty
  }

  "the launcher profile conf/wasp-devnet-0.conf" should "select the devnet and pass the start-up validation" taggedAs (
    UnitTest
  ) in {
    val fukuii = ConfigFactory.load("conf/wasp-devnet-0").getConfig("fukuii")
    fukuii.getString("blockchains.network") shouldBe "wasp-devnet-0"
    fukuii.getBoolean("network.discovery.discovery-enabled") shouldBe true
    fukuii.getBoolean("mining.mining-enabled") shouldBe false
    fukuii.getLong("mining.gas-limit-target") shouldBe 30000000L
    ConfigValidator.validate(fukuii, Some(NetworkType.ETC)) shouldBe empty
  }

  "GenesisHash" should "equal the genesis-hash the entry declares and the published one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    entry.getString("genesis-hash") shouldBe GenesisHash0x
    GenesisHash.of(devnet).map(GenesisHash.render) shouldBe Right(GenesisHash0x)
  }

  "GenesisDataLoader" should "build the published genesis block from the shipped genesis" taggedAs UnitTest in {
    val env = new Env
    new GenesisDataLoader(
      env.blockchainReader,
      env.blockchainWriter,
      env.storagesInstance.storages.evmCodeStorage,
      env.storagesInstance.storages.pathStateStorage.get,
      () => env.storagesInstance.storages.appStateStorage.getStateLayout()
    ).loadGenesisData()(using devnet)

    val header = env.blockchainReader.getBlockHeaderByNumber(0).getOrElse(fail("no genesis header was written"))
    header.stateRoot.value shouldBe ByteString(Hex.decode(GenesisStateRoot))
    header.unixTimestamp shouldBe Timestamp(GenesisTimestamp)
    header.difficulty shouldBe Difficulty(16777216)
    header.gasLimit shouldBe GasAmount(8_000_000)
    // Wasp is not active at genesis: the 15-field pre-fee-market header (ECIP-1131 rule 5)
    header.extraFields shouldBe HefEmpty
    header.hash.value shouldBe ByteString(Hex.decode(GenesisHash0x.drop(2)))
  }

  "the published genesis.json" should "describe the same genesis block and chain as fukuii's entry" taggedAs (
    UnitTest
  ) in {
    def read(path: String): JValue = parse(java.nio.file.Files.readString(java.nio.file.Paths.get(path)))
    def quantity(j: JValue): BigInt = BigInt(j.asInstanceOf[JString].s.stripPrefix("0x"), 16)
    val published = read("scripts/wasp-devnet-0/genesis.json")
    val fukuii = read("src/main/resources/conf/base/chains/wasp-devnet-0-genesis.json")
    Seq("difficulty", "gasLimit", "nonce", "timestamp").foreach { k =>
      withClue(s"$k: ")(quantity(published \ k) shouldBe quantity(fukuii \ k))
    }
    Seq("extraData", "coinbase", "alloc").foreach { k =>
      withClue(s"$k: ")((published \ k) shouldBe (fukuii \ k))
    }
    (published \ "mixhash") shouldBe (fukuii \ "mixHash")

    val config = published \ "config"
    (config \ "chainId") shouldBe JInt(devnet.chainId.value)
    (config \ "networkId") shouldBe JInt(devnet.networkId)
    (config \ "ecip1017EraRounds") shouldBe JInt(devnet.monetaryPolicyConfig.eraDuration)
    val f = devnet.forkBlockNumbers
    val forks = Map(
      "homesteadBlock" -> f.homesteadBlockNumber,
      "gasRepriceBlock" -> f.eip150BlockNumber,
      "dieHardBlock" -> f.eip160BlockNumber,
      "gothamBlock" -> f.difficultyBombContinueBlockNumber,
      "defuseDifficultyBombBlock" -> f.difficultyBombRemovalBlockNumber,
      "atlantisBlock" -> f.atlantisBlockNumber,
      "aghartaBlock" -> f.aghartaBlockNumber,
      "phoenixBlock" -> f.phoenixBlockNumber,
      "thanosBlock" -> f.ecip1099BlockNumber,
      "magnetoBlock" -> f.magnetoBlockNumber,
      "mystiqueBlock" -> f.mystiqueBlockNumber,
      "spiralBlock" -> f.spiralBlockNumber,
      "waspBlock" -> WaspBlock
    )
    // Every fork key of the published file is one of these, so a fork added there fails here.
    config.asInstanceOf[JObject].obj.collect { case (k, JInt(n)) if k.endsWith("Block") => k -> n }.toMap shouldBe forks
  }

  "ForkId for wasp-devnet-0" should "list Wasp's block as the only fork" taggedAs (UnitTest, NetworkTest) in {
    ForkId.gatherForks(devnet, GenesisTimestamp) shouldBe List(WaspBlock)
  }

  it should "advertise the genesis checksum with Wasp next, then Wasp's checksum with no next" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val genesisHash = ByteString(Hex.decode(GenesisHash0x.drop(2)))
    def at(n: BigInt) = ForkId.create(genesisHash, GenesisTimestamp, devnet)(n)
    at(0) shouldBe ForkId(0x3e50e531L, Some(WaspBlock))
    at(WaspBlock - 1) shouldBe ForkId(0x3e50e531L, Some(WaspBlock))
    at(WaspBlock) shouldBe ForkId(0x259dae6bL, None)
    at(WaspBlock + 100000) shouldBe ForkId(0x259dae6bL, None)
  }

  "Wasp on wasp-devnet-0" should "turn the fee market and its EVM set on at block 100, not before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def ts(n: BigInt) = Timestamp(GenesisTimestamp + 13 * n.toLong)
    devnet.isFeeMarketActive(WaspBlock - 1, ts(WaspBlock - 1)) shouldBe false
    devnet.isFeeMarketActive(WaspBlock, ts(WaspBlock)) shouldBe true
    devnet.isPinnedZeroBaseFee shouldBe true
    devnet.isEip7702Active(WaspBlock - 1, ts(WaspBlock - 1)) shouldBe false
    devnet.isEip7702Active(WaspBlock, ts(WaspBlock)) shouldBe true
    val before = EvmConfig.forBlock(WaspBlock - 1, ts(WaspBlock - 1), devnet)
    val after = EvmConfig.forBlock(WaspBlock, ts(WaspBlock), devnet)
    (before.eip1153Enabled, before.eip5656Enabled, before.eip6780Enabled) shouldBe ((false, false, false))
    (after.eip1153Enabled, after.eip5656Enabled, after.eip6780Enabled) shouldBe ((true, true, true))
    // EIP-3198 is deferred by ECIP-1132: BASEFEE stays invalid
    after.eip3198Enabled shouldBe false
  }

  it should "pin the base fee to 0 at the fork block and after, whatever the parent used" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = devnet
    val preFork = headerAt(WaspBlock - 1, HefEmpty, gasUsed = 6_000_000)
    BaseFeeCalculator.calcBaseFee(preFork, devnet) shouldBe 0
    val forkBlock = headerAt(WaspBlock, HefPostOlympia(0)).copy(parentHash = preFork.hash)
    DifficultyAgnosticValidator.validate(forkBlock, preFork) shouldBe Right(BlockHeaderValid)
    // ECIP-1131 rule 4 / test case 11: the gas limit is not doubled at the fork block
    DifficultyAgnosticValidator
      .validate(forkBlock.copy(gasLimit = GasAmount(16_000_000)), preFork)
      .left
      .toOption
      .get shouldBe
      HeaderGasLimitError
    // ECIP-1131 test case 5: no base fee field before the fork
    val preForkWithBaseFee = headerAt(WaspBlock - 1, HefPostOlympia(0))
    DifficultyAgnosticValidator
      .validate(preForkWithBaseFee, headerAt(WaspBlock - 2, HefEmpty))
      .left
      .toOption
      .get shouldBe a[HeaderExtraFieldsError]

    // After the fork: 0 above the multiplier-2 target (6 M of 8 M), at a full block and at an empty one
    Seq(0L, 6_000_000L, 8_000_000L).foreach { used =>
      val parent = headerAt(WaspBlock, HefPostOlympia(0), gasUsed = used)
      withClue(s"parent gasUsed $used: ")(BaseFeeCalculator.calcBaseFee(parent, devnet) shouldBe 0)
      val child = headerAt(WaspBlock + 1, HefPostOlympia(0)).copy(parentHash = parent.hash)
      DifficultyAgnosticValidator.validate(child, parent) shouldBe Right(BlockHeaderValid)
    }
  }
