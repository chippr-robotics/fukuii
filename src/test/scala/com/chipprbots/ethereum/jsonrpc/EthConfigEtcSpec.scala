package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe

import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** EIP-7910 `eth_config` on ETC (spec 032 T060): the block ladder to Spiral, then a row for Wasp and one for ETC
  * Stinger where the chain schedules them, each keyed on its own activation (`activationBlock` or `activationTime`),
  * with the precompiles the EVM runs there under their EIP-7910 names and no system contract.
  *
  * Before slice 6 every shipped ETC chain answered the retired Olympia bundle as `next` and `last`, at its 10^18
  * placeholder, and named precompiles `ecrecover`, `bn256Add`, .... ETH's path is pinned by EthConfigForkSelectionSpec.
  */
// scalastyle:off magic.number
class EthConfigEtcSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with OptionValues
    with MockFactory:

  implicit private val classicActorSystem: ActorSystem = system.toClassic

  /** Spiral's set (Istanbul / Phoenix), as EIP-7910 names it. */
  private val SpiralNames: Set[String] =
    Set("ECREC", "SHA256", "RIPEMD160", "ID", "MODEXP", "BN254_ADD", "BN254_MUL", "BN254_PAIRING", "BLAKE2F")

  /** Wasp's: Spiral's. The Wasp Meta draft (ECIPs PR #592) defers EIP-2537 and EIP-7951 (B-924). No KZG on ETC.
    */
  private val WaspNames: Set[String] = SpiralNames

  private val Etc: BlockchainConfig = Config.blockchains.blockchains("etc")
  private val Mordor: BlockchainConfig = Config.blockchains.blockchains("mordor")
  private val T: Long = 1_900_000_000L

  private def atBlock(n: BigInt): Option[ForkActivation] = Some(ForkActivation.AtBlock(n))

  "eth_config on shipped ETC mainnet" should "report Spiral as current, with nothing after it" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc, head = 21_884_102):
    val response: ConfigResponse = config()
    val current = response.current.value
    current.activationBlock shouldBe Some(BigInt(19_250_000))
    current.activationTime shouldBe None
    current.chainId shouldBe BigInt(61)
    current.forkId shouldBe None
    current.blobSchedule shouldBe None
    current.precompiles.keySet shouldBe SpiralNames
    current.systemContracts shouldBe empty
    // The retired Olympia row sat at 10^18 here until slice 6.
    response.next shouldBe None
    response.last shouldBe None
  )

  it should "report the ladder's fork for a head before Spiral, and Spiral as next and last" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc, head = 15_000_000):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(14_525_000)) // Mystique
    response.next.value.activationBlock shouldBe Some(BigInt(19_250_000))
    response.last.value shouldBe response.next.value
  )

  "eth_config on shipped Mordor" should "report Spiral as current, with nothing after it" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Mordor, head = 15_000_000):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(9_957_000))
    response.current.value.chainId shouldBe BigInt(63)
    response.current.value.precompiles.keySet shouldBe SpiralNames
    response.next shouldBe None
    response.last shouldBe None
  )

  "eth_config on ETC with Wasp by block" should "list one row at its block, Wasp's set" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000)))):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(19_250_000))
    val next = response.next.value
    next.activationBlock shouldBe Some(BigInt(25_000_000))
    next.activationTime shouldBe None
    next.precompiles.keySet shouldBe WaspNames
    next.systemContracts shouldBe empty
    response.last.value shouldBe next
  )

  it should "report the row as current once the head reaches it" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000))),
    head = 25_000_000
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(25_000_000))
    response.next shouldBe None
    response.last shouldBe None
  )

  it should "list a row each for Wasp and Stinger at distinct blocks: Stinger keeps Wasp's set" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(26_000_000)))):
    val response: ConfigResponse = config()
    val wasp = response.next.value
    val stinger = response.last.value
    wasp.activationBlock shouldBe Some(BigInt(25_000_000))
    stinger.activationBlock shouldBe Some(BigInt(26_000_000))
    wasp.precompiles.keySet shouldBe WaspNames
    stinger.precompiles.keySet shouldBe WaspNames
  )

  it should "list one row where Wasp and Stinger share a block" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(25_000_000)))
  ):
    val response: ConfigResponse = config()
    response.next.value.activationBlock shouldBe Some(BigInt(25_000_000))
    response.last.value shouldBe response.next.value
  )

  "eth_config on ETC with Wasp by timestamp" should "key the row on activationTime" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)))),
    headTime = T - 1
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(19_250_000))
    val next = response.next.value
    next.activationBlock shouldBe None
    next.activationTime shouldBe Some(T)
    next.precompiles.keySet shouldBe WaspNames
    response.last.value shouldBe next
  )

  it should "report it as current once the head's timestamp reaches it" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)))),
    headTime = T
  ):
    val response: ConfigResponse = config()
    response.current.value.activationTime shouldBe Some(T)
    response.next shouldBe None
  )

  /** A private net's ladder (gorgoroth-bastion-zero's shape): every fork through Spiral at genesis. */
  private val AllAtGenesis: BlockchainConfig =
    val f = Etc.forkBlockNumbers
    Etc.copy(forkBlockNumbers =
      f.copy(
        homesteadBlockNumber = 0,
        eip150BlockNumber = 0,
        eip155BlockNumber = 0,
        eip160BlockNumber = 0,
        difficultyBombPauseBlockNumber = 0,
        difficultyBombContinueBlockNumber = 0,
        difficultyBombRemovalBlockNumber = 0,
        atlantisBlockNumber = 0,
        aghartaBlockNumber = 0,
        phoenixBlockNumber = 0,
        ecip1099BlockNumber = 0,
        magnetoBlockNumber = 0,
        mystiqueBlockNumber = 0,
        spiralBlockNumber = 0
      )
    )

  "eth_config on a private ETC net with Wasp at block 0" should "answer one genesis row with Wasp's set, and null next and last" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(AllAtGenesis.copy(etcForkSchedule = EtcForkSchedule(atBlock(0))), head = 5):
    val response: ConfigResponse = config()
    val current = response.current.value
    current.activationBlock shouldBe Some(BigInt(0))
    current.activationTime shouldBe None
    current.precompiles.keySet shouldBe WaspNames
    current.systemContracts shouldBe empty
    response.next shouldBe None
    response.last shouldBe None
  )

  "eth_config on ETC with Wasp by block and Stinger by timestamp" should "key each row on its own activation, Stinger's with Wasp's set" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), Some(ForkActivation.AtTimestamp(T)))),
    headTime = T - 1
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(19_250_000))
    val wasp = response.next.value
    wasp.activationBlock shouldBe Some(BigInt(25_000_000))
    wasp.activationTime shouldBe None
    wasp.precompiles.keySet shouldBe WaspNames
    val stinger = response.last.value
    stinger.activationBlock shouldBe None
    stinger.activationTime shouldBe Some(T)
    // Evaluated after every block fork, Wasp's included (EIP-6122 folds block forks first).
    stinger.precompiles.keySet shouldBe WaspNames
    val rendered: String = compact(render(EthJsonMethodsImplicits.eth_config.encodeJson(response)))
    rendered should include("\"activationBlock\":\"0x17d7840\"")
    rendered should include(s"\"activationTime\":$T")
  )

  "eth_config's JSON on shipped ETC mainnet" should "render next and last as null" taggedAs (UnitTest, RPCTest) in (
    new TestSetup(Etc):
      val rendered: String = compact(render(EthJsonMethodsImplicits.eth_config.encodeJson(config())))
      rendered should include("\"next\":null")
      rendered should include("\"last\":null")
      rendered should include("\"activationBlock\":\"0x125bb50\"") // Spiral, 19,250,000
      (rendered should not).include("de0b6b3a7640000") // the retired 10^18 placeholder
  )

  // elysium-devnet-0 (B-803, devnet branch only): the shipped entry, Elysium at block 300.
  private lazy val ElysiumDevnet0: BlockchainConfig = Config.blockchains.blockchains("elysium-devnet-0")

  private val ElysiumNames: Set[String] =
    SpiralNames ++ Set("VERIFY_MLDSA44", "VERIFY_MLDSA65", "VERIFY_MLDSA87")

  "eth_config on the elysium-devnet-0 devnet" should "report Elysium at block 300 as next before it" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(ElysiumDevnet0, head = 299):
    val response: ConfigResponse = config()
    response.current.value.chainId shouldBe BigInt(618355)
    val next = response.next.value
    next.activationBlock shouldBe Some(BigInt(300))
    response.current.value.precompiles.keySet shouldBe SpiralNames
    next.activationTime shouldBe None
    next.precompiles.keySet shouldBe ElysiumNames
    response.last.value shouldBe next
  )

  it should "report Elysium as current from block 300, with nothing after it" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(
    ElysiumDevnet0,
    head = 300
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(300))
    response.current.value.chainId shouldBe BigInt(618355)
    response.current.value.precompiles.keySet shouldBe ElysiumNames
    response.next shouldBe None
    response.last shouldBe None
  )

  class TestSetup(config0: BlockchainConfig, head: BigInt = 21_884_102, headTime: Long = 1_700_000_000L)(implicit
      system: ActorSystem
  ) extends EphemBlockchainTestSetup:
    override lazy val blockchainConfig: BlockchainConfig = config0

    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    val keyStore: KeyStore = mock[KeyStore]
    override lazy val stxLedger: StxLedger = mock[StxLedger]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    val syncingController: TestProbe = TestProbe()

    // The head: `config` reads the best block's number, and its timestamp where a row activates by time.
    blockchainWriter.save(
      Block(
        Fixtures.Blocks.Genesis.header.copy(number = BlockNumber(head), unixTimestamp = Timestamp(headTime)),
        Fixtures.Blocks.Genesis.body
      ),
      Nil,
      ChainWeight.zero,
      saveAsBestBlock = true
    )

    lazy val ethService = new EthInfoService(
      blockchain,
      blockchainReader,
      blockchainConfig,
      mining,
      stxLedger,
      keyStore,
      syncingController.ref.toTyped[SyncController.Command],
      Capability.ETH63,
      Timeouts.shortTimeout,
      system.toTyped.scheduler
    )

    def config(): ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
// scalastyle:on magic.number
