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
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.chainspec.GenesisHash
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.PrecompiledContracts

/** elysium-devnet-0 (B-803), the private Ethash devnet for Elysium, ETC's draft ML-DSA precompiles (EIP-8355), built
  * from the SHIPPED configuration of the elysium-devnet-0 branch.
  *
  * Ground truth, independent of this implementation:
  *   - genesis hash and state root: core-geth PR #708 at a7156e7 (`geth init
  *     scripts/elysium-devnet-0/core-geth-genesis.json`, then `eth.getBlock(0)`), 2026-12-29
  *   - fork ids: CRC32 (Python `zlib.crc32`) over that genesis hash, then over block 300 as a big-endian uint64
  *     (EIP-2124): 0x7ff5ad22 before Elysium, 0xed13aafa from it
  */
class ElysiumDevnet0ChainSpec extends AnyFlatSpec with Matchers:

  private val GenesisHash0x = "0x6fdb1571c64624b47778edb3e9c2906e60e87f9edf51620e035b04bbcbff3cc1"
  private val GenesisStateRoot = "b660ac393254ce9018bd0fe3b64b880d34b6d68edf9a0cf71e8ad5bd6d615b97"
  private val GenesisTimestamp = 1798502400L // 2026-12-29 00:00:00 UTC
  private val ElysiumBlock = BigInt(300)
  private val ChainIdValue = BigInt(618355)

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private lazy val entry: TypesafeConfig = shippedRoot.getConfig("fukuii.blockchains.elysium-devnet-0")

  private lazy val devnet: BlockchainConfig = BlockchainConfig.fromRawConfig(entry)

  private class Env extends EphemBlockchainTestSetup

  "the shipped elysium-devnet-0 chain config" should "load as an ETC chain with its own chain and network id" taggedAs (
    UnitTest
  ) in {
    devnet.networkType shouldBe NetworkType.ETC
    devnet.chainId shouldBe ChainId(ChainIdValue)
    devnet.networkId shouldBe 618355L
    devnet.terminalTotalDifficulty shouldBe None
    entry.getString("consensus") shouldBe "ethash-pow"
    entry.getBoolean("sync.do-snap-sync") shouldBe false
    devnet.bootstrapNodes shouldBe empty
    devnet.messConfig.enabled shouldBe false
    devnet.monetaryPolicyConfig.eraDuration shouldBe 10000
  }

  it should "activate every ETC fork through Spiral at genesis, Elysium at block 300 and no Wasp or Stinger" taggedAs (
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
    devnet.etcForkSchedule shouldBe EtcForkSchedule(elysium = Some(ForkActivation.AtBlock(ElysiumBlock)))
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

  "the launcher profile conf/elysium-devnet-0.conf" should "select the devnet and pass the start-up validation" taggedAs (
    UnitTest
  ) in {
    val fukuii = ConfigFactory.load("conf/elysium-devnet-0").getConfig("fukuii")
    fukuii.getString("blockchains.network") shouldBe "elysium-devnet-0"
    fukuii.getBoolean("network.discovery.discovery-enabled") shouldBe false
    fukuii.getBoolean("mining.mining-enabled") shouldBe false
    fukuii.getLong("mining.gas-limit-target") shouldBe 8000000L
    ConfigValidator.validate(fukuii, Some(NetworkType.ETC)) shouldBe empty
  }

  "GenesisHash" should "equal the genesis-hash the entry declares and core-geth's block 0" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    entry.getString("genesis-hash") shouldBe GenesisHash0x
    GenesisHash.of(devnet).map(GenesisHash.render) shouldBe Right(GenesisHash0x)
  }

  "GenesisDataLoader" should "build the core-geth genesis block from the shipped genesis" taggedAs UnitTest in {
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
    header.difficulty shouldBe Difficulty(131072)
    header.gasLimit shouldBe GasAmount(8_000_000)
    // No fee market on this chain: the 15-field header
    header.extraFields shouldBe HefEmpty
    header.hash.value shouldBe ByteString(Hex.decode(GenesisHash0x.drop(2)))
  }

  "the core-geth export" should "describe the same genesis block and chain ids as fukuii's genesis" taggedAs (
    UnitTest
  ) in {
    def read(path: String): JValue = parse(scala.io.Source.fromFile(path).mkString)
    val geth = read("scripts/elysium-devnet-0/core-geth-genesis.json")
    val fukuii = read("src/main/resources/conf/base/chains/elysium-devnet-0-genesis.json")
    Seq("difficulty", "extraData", "gasLimit", "nonce", "timestamp", "coinbase", "mixHash").foreach { k =>
      withClue(s"$k: ")((geth \ k) shouldBe (fukuii \ k))
    }
    def alloc(j: JValue): Map[String, String] =
      (j \ "alloc") match
        case JObject(fields) =>
          fields.map((a, v) => a.stripPrefix("0x").toLowerCase -> (v \ "balance").asInstanceOf[JString].s).toMap
        case other => fail(s"alloc is not an object: $other")
    alloc(geth) shouldBe alloc(fukuii)
    alloc(fukuii) should have size 4
    (geth \ "config" \ "chainId") shouldBe JInt(ChainIdValue)
    (geth \ "config" \ "networkId") shouldBe JInt(618355)
    (geth \ "config" \ "ecip1017EraRounds") shouldBe JInt(10000)
    (geth \ "config" \ "mldsaPrecompileBlock") shouldBe JInt(ElysiumBlock)
  }

  "ForkId for elysium-devnet-0" should "list Elysium's block as the only fork" taggedAs (UnitTest, NetworkTest) in {
    ForkId.gatherForks(devnet, GenesisTimestamp) shouldBe List(ElysiumBlock)
  }

  it should "advertise the genesis checksum with Elysium next, then Elysium's checksum with no next" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val genesisHash = ByteString(Hex.decode(GenesisHash0x.drop(2)))
    def at(n: BigInt) = ForkId.create(genesisHash, GenesisTimestamp, devnet)(n)
    at(0) shouldBe ForkId(0x7ff5ad22L, Some(ElysiumBlock))
    at(ElysiumBlock - 1) shouldBe ForkId(0x7ff5ad22L, Some(ElysiumBlock))
    at(ElysiumBlock) shouldBe ForkId(0xed13aafaL, None)
    at(ElysiumBlock + 100000) shouldBe ForkId(0xed13aafaL, None)
  }

  "Elysium on elysium-devnet-0" should "turn on the three ML-DSA precompiles at block 300, and nothing else" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def ts(n: BigInt) = Timestamp(GenesisTimestamp + 13 * n.toLong)
    def evm(n: BigInt) = EvmConfig.forBlock(n, ts(n), devnet)
    def precompiles(n: BigInt) = PrecompiledContracts.getContracts(evm(n), n)
    precompiles(ElysiumBlock - 1) shouldBe PrecompiledContracts.istanbulPhoenixContracts
    precompiles(ElysiumBlock) shouldBe
      (PrecompiledContracts.istanbulPhoenixContracts ++ PrecompiledContracts.mldsaContracts)
    // Nothing else in the EVM's rules moves. The fee schedule is a new instance each time, so it is compared by class.
    val (before, after) = (evm(ElysiumBlock - 1), evm(ElysiumBlock))
    after.copy(mldsaEnabled = false, feeSchedule = before.feeSchedule) shouldBe before
    after.feeSchedule.getClass shouldBe before.feeSchedule.getClass
    // Wasp is not scheduled: no fee market, no EIP-7702
    devnet.isFeeMarketActive(ElysiumBlock, ts(ElysiumBlock)) shouldBe false
    devnet.isEip7702Active(ElysiumBlock, ts(ElysiumBlock)) shouldBe false
  }
