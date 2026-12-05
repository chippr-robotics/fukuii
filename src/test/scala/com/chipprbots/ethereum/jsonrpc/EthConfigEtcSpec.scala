package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe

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

/** EIP-7910 `eth_config` on ETC (spec 032 T060): the block ladder to Spiral, then a row for Bastion and one for Olympia
  * Zero where the chain schedules them, each keyed on its own activation (`activationBlock` or `activationTime`), with
  * the precompiles the EVM runs there under their EIP-7910 names and no system contract.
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

  /** Bastion's: Spiral's, EIP-2537's seven and EIP-7951's P256VERIFY. No KZG on ETC. */
  private val BastionNames: Set[String] = SpiralNames ++ Set(
    "BLS12_G1ADD",
    "BLS12_G1MSM",
    "BLS12_G2ADD",
    "BLS12_G2MSM",
    "BLS12_PAIRING_CHECK",
    "BLS12_MAP_FP_TO_G1",
    "BLS12_MAP_FP2_TO_G2",
    "P256VERIFY"
  )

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

  "eth_config on ETC with Bastion and Olympia Zero by block" should "list one row at a shared block, Bastion's set" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(25_000_000), None))):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(19_250_000))
    val next = response.next.value
    next.activationBlock shouldBe Some(BigInt(25_000_000))
    next.activationTime shouldBe None
    next.precompiles.keySet shouldBe BastionNames
    next.systemContracts shouldBe empty
    response.last.value shouldBe next
  )

  it should "report the row as current once the head reaches it" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(25_000_000), None)),
    head = 25_000_000
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(25_000_000))
    response.next shouldBe None
    response.last shouldBe None
  )

  it should "list a row each at distinct blocks: Zero inherits Bastion's set where Bastion comes first" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(26_000_000), None))):
    val response: ConfigResponse = config()
    val bastion = response.next.value
    val zero = response.last.value
    bastion.activationBlock shouldBe Some(BigInt(25_000_000))
    zero.activationBlock shouldBe Some(BigInt(26_000_000))
    bastion.precompiles.keySet shouldBe BastionNames
    zero.precompiles.keySet shouldBe BastionNames
  )

  it should "give Olympia Zero alone Spiral's set: Zero adds no precompile" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(None, atBlock(25_000_000), None))
  ):
    val response: ConfigResponse = config()
    response.next.value.activationBlock shouldBe Some(BigInt(25_000_000))
    response.next.value.precompiles.keySet shouldBe SpiralNames
  )

  it should "list no row for Frames, which has no rules yet" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule = EtcForkSchedule(atBlock(25_000_000), atBlock(25_000_000), atBlock(27_000_000)))
  ):
    val response: ConfigResponse = config()
    response.next.value.activationBlock shouldBe Some(BigInt(25_000_000))
    response.last.value.activationBlock shouldBe Some(BigInt(25_000_000))
  )

  "eth_config on ETC with Bastion and Olympia Zero by timestamp" should "key the row on activationTime" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup(
    Etc.copy(etcForkSchedule =
      EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)), Some(ForkActivation.AtTimestamp(T)), None)
    ),
    headTime = T - 1
  ):
    val response: ConfigResponse = config()
    response.current.value.activationBlock shouldBe Some(BigInt(19_250_000))
    val next = response.next.value
    next.activationBlock shouldBe None
    next.activationTime shouldBe Some(T)
    next.precompiles.keySet shouldBe BastionNames
    response.last.value shouldBe next
  )

  it should "report it as current once the head's timestamp reaches it" taggedAs (UnitTest, RPCTest) in (new TestSetup(
    Etc.copy(etcForkSchedule =
      EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)), Some(ForkActivation.AtTimestamp(T)), None)
    ),
    headTime = T
  ):
    val response: ConfigResponse = config()
    response.current.value.activationTime shouldBe Some(T)
    response.next shouldBe None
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
