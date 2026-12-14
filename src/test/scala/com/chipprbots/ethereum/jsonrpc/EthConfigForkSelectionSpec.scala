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
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.utils.BlobParams
import com.chipprbots.ethereum.utils.BlobSchedule
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** End-to-end fork selection for EIP-7910 `eth_config` on a timestamp-gated (ETH-family) chain.
  *
  * The encoder shape is pinned separately by `EthConfigJsonShapeSpec`; this spec covers the part that picks WHICH fork
  * is current. The schedule is hive's rpc-compat fixture (shanghai 390 … bpo2 540) and the head sits at 540, so the
  * active fork is BPO2 and nothing follows it.
  *
  * The previous implementation walked the block-numbered ETC schedule regardless of network type, so on an ETH chain it
  * reported an ETC fork's activation block and fabricated `next`/`last` entries from a 1e18 sentinel.
  */
class EthConfigForkSelectionSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with OptionValues
    with MockFactory:

  implicit private val classicActorSystem: ActorSystem = system.toClassic

  "eth_config on an ETH-family chain" should "report the active timestamp fork, with no fork after it" in new TestSetup:
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value

    val current = response.current.value
    current.activationTime shouldBe Some(540L)
    current.activationBlock shouldBe None
    current.forkId should not be empty

    // BPO2 blob parameters (EIP-7892), in blobs: target 14, max 21.
    val blobs = current.blobSchedule.value
    blobs.target shouldBe BigInt(14)
    blobs.max shouldBe BigInt(21)
    blobs.baseFeeUpdateFraction shouldBe BigInt(11684671)

    current.precompiles.keySet should contain("KZG_POINT_EVALUATION")
    current.precompiles should have size 18
    current.systemContracts.keySet shouldBe Set(
      "BEACON_ROOTS_ADDRESS",
      "CONSOLIDATION_REQUEST_PREDEPLOY_ADDRESS",
      "DEPOSIT_CONTRACT_ADDRESS",
      "HISTORY_STORAGE_ADDRESS",
      "WITHDRAWAL_REQUEST_PREDEPLOY_ADDRESS"
    )

    // BPO2 is the final scheduled fork — EIP-7910 wants null, not a sentinel object.
    response.next shouldBe None
    response.last shouldBe None

  it should "report the next and last forks while the head is mid-schedule" in new TestSetup:
    override def headTime: Long = 430L // past cancun (420), before prague (450)

    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current.value.activationTime shouldBe Some(420L)
    response.next.value.activationTime shouldBe Some(450L)
    response.last.value.activationTime shouldBe Some(540L)

    // Cancun predates the BLS precompiles (Prague) and P256VERIFY (Osaka).
    response.current.value.precompiles should have size 10
    response.current.value.systemContracts.keySet shouldBe Set("BEACON_ROOTS_ADDRESS")

  it should "report the chain's own blob schedule, not mainnet's (#1637)" in new TestSetup:
    // Ephemery's BPO values (genesis.json config.blobSchedule) on the same fork schedule, head at BPO1.
    override def headTime: Long = 510L
    override def blobSchedule: BlobSchedule = BlobSchedule(
      cancun = Some(BlobParams.Cancun),
      prague = Some(BlobParams.Prague),
      bpo1 = Some(BlobParams(8, 12, BigInt(6676955))),
      bpo2 = Some(BlobParams(10, 15, BigInt(8346193)))
    )

    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current.value.blobSchedule.value shouldBe BlobScheduleConfig(BigInt(8), BigInt(12), BigInt(6676955))
    response.next.value.blobSchedule.value shouldBe BlobScheduleConfig(BigInt(10), BigInt(15), BigInt(8346193))
    response.last.value.blobSchedule.value shouldBe BlobScheduleConfig(BigInt(10), BigInt(15), BigInt(8346193))

  it should "report Osaka with the Prague entry it inherits" in new TestSetup:
    override def headTime: Long = 480L
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current.value.activationTime shouldBe Some(480L)
    response.current.value.blobSchedule.value shouldBe BlobScheduleConfig(BigInt(6), BigInt(9), BigInt(5007716))

  // B-703 (spec 032 slice 2): before the first timestamp fork go-ethereum's `Config` has no current fork
  // (`LatestFork` is Paris, `Timestamp(Paris)` is nil), and still names the scheduled ones. fukuii used to fall back to
  // the block-numbered schedule and answer London with Olympia's precompiles and EIP-2935 contract.
  it should "report current as null before Shanghai, with the scheduled forks as next and last" in (new TestSetup:
    override def headTime: Long = 300L // before shanghai (390)
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current shouldBe None
    response.next.value.activationTime shouldBe Some(390L)
    response.next.value.precompiles.keySet should not contain "KZG_POINT_EVALUATION"
    response.next.value.systemContracts shouldBe empty
    response.last.value.activationTime shouldBe Some(540L)
  )

  // A head timestamp of 0 is data (hive's genesis-at-0 chains, mainnet's genesis), and go-ethereum's `Config` reads
  // `CurrentHeader().Time` as it is. fukuii used to substitute wall-clock time for 0, which put every scheduled fork in
  // the past and answered the last one as current on a pre-Shanghai head.
  it should "read a head timestamp of 0 as-is: current null before Shanghai" in (new TestSetup:
    override def headTime: Long = 0L
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current shouldBe None
    response.next.value.activationTime shouldBe Some(390L)
    response.last.value.activationTime shouldBe Some(540L)
  )

  it should "read a head timestamp of 0 as-is with Shanghai at genesis: current is Shanghai" in (new TestSetup:
    override def headTime: Long = 0L
    override def forkTimestamps: ForkTimestamps =
      ForkTimestamps(shanghaiTimestamp = Some(0L), cancunTimestamp = Some(420L))
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current.value.activationTime shouldBe Some(0L)
    response.next.value.activationTime shouldBe Some(420L)
  )

  it should "report all three as null on a chain that schedules no timestamp fork" in new TestSetup:
    override def headTime: Long = 300L
    override def forkTimestamps: ForkTimestamps = ForkTimestamps()
    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response shouldBe ConfigResponse(None, None, None)

  // Spec 032 slice 7 (T071): a chain that sets `bogota-timestamp` (no shipped chain does) lists Bogotá as a fork of its
  // own, with Amsterdam's precompiles and the BPO2 blob entry it inherits (go-ethereum `BlobConfig(forks.Bogota)` has
  // no Bogota entry and walks down the BPO chain). Its system contracts are Amsterdam's plus EIP-8483's two PQ
  // registration predeploys (spec 033 T020), under the EIP's constant names, at the default (provisional) addresses.
  it should "list a scheduled Bogota after Amsterdam, with Amsterdam's contracts plus EIP-8483's, and BPO2's blobs" in new TestSetup:
    override def headTime: Long = 570L
    override def forkTimestamps: ForkTimestamps =
      super.forkTimestamps.copy(amsterdamTimestamp = Some(570L), bogotaTimestamp = Some(600L))

    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    val amsterdam = response.current.value
    val bogota = response.next.value
    amsterdam.activationTime shouldBe Some(570L)
    bogota.activationTime shouldBe Some(600L)
    response.last.value shouldBe bogota
    bogota.blobSchedule.value shouldBe BlobScheduleConfig(BigInt(14), BigInt(21), BigInt(11684671))
    bogota.precompiles shouldBe amsterdam.precompiles
    bogota.systemContracts shouldBe amsterdam.systemContracts ++ Map(
      "VALIDATOR_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS" -> Address("0x0000A087e18201ADFAb5f03b33Cb571F7E158344"),
      "BUILDER_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS" -> Address("0x00001d225e8c1148b8f9C412a514727f9808ee20")
    )
    bogota.systemContracts.keySet should contain("BUILDER_DEPOSIT_CONTRACT_ADDRESS")
    amsterdam.systemContracts.keySet should not contain "VALIDATOR_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS"
    amsterdam.systemContracts.keySet should not contain "BUILDER_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS"
    // The fork-id value is not compared here: this fixture's base config keeps unpassed block forks at head 0, where
    // the fold stops, so every entry carries one hash. ForkIdBogotaSpec pins Bogota's checksum.

  // The advertised PQ registration contracts are the ones execution calls: a chain conf's override reaches both.
  it should "advertise a chain's own EIP-8483 contract addresses at Bogota" in new TestSetup:
    override def headTime: Long = 600L
    override def forkTimestamps: ForkTimestamps =
      super.forkTimestamps.copy(amsterdamTimestamp = Some(570L), bogotaTimestamp = Some(600L))
    override def validatorPq: Option[Address] = Some(Address("0x00000000000000000000000000000000000a8483"))
    override def builderPq: Option[Address] = Some(Address("0x00000000000000000000000000000000000b8483"))

    val contracts: Map[String, Address] =
      ethService.config(ConfigRequest()).unsafeRunSync().toOption.value.current.value.systemContracts
    contracts("VALIDATOR_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS") shouldBe validatorPq.value
    contracts("BUILDER_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS") shouldBe builderPq.value

  it should "report Bogota as current once the head reaches it, with nothing after it" in new TestSetup:
    override def headTime: Long = 600L
    override def forkTimestamps: ForkTimestamps =
      super.forkTimestamps.copy(amsterdamTimestamp = Some(570L), bogotaTimestamp = Some(600L))

    val response: ConfigResponse = ethService.config(ConfigRequest()).unsafeRunSync().toOption.value
    response.current.value.activationTime shouldBe Some(600L)
    response.next shouldBe None
    response.last shouldBe None

  class TestSetup(implicit system: ActorSystem) extends EphemBlockchainTestSetup:
    def headTime: Long = 540L
    def blobSchedule: BlobSchedule = BlobSchedule.GethDefaults

    /** hive rpc-compat fixture schedule (tests/genesis.json). */
    def forkTimestamps: ForkTimestamps = ForkTimestamps(
      shanghaiTimestamp = Some(390L),
      cancunTimestamp = Some(420L),
      pragueTimestamp = Some(450L),
      osakaTimestamp = Some(480L),
      bpo1Timestamp = Some(510L),
      bpo2Timestamp = Some(540L)
    )

    /** EIP-8483 `*-pq-registration-request-predeploy-address`; `None` (not declared) takes the default. */
    def validatorPq: Option[Address] = None
    def builderPq: Option[Address] = None

    override lazy val blockchainConfig: BlockchainConfig = super.blockchainConfig.copy(
      networkType = NetworkType.ETH,
      forkTimestamps = forkTimestamps,
      blobSchedule = blobSchedule,
      validatorPqRegistrationAddress = validatorPq,
      builderPqRegistrationAddress = builderPq
    )

    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    val keyStore: KeyStore = mock[KeyStore]
    override lazy val stxLedger: StxLedger = mock[StxLedger]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    val syncingController: TestProbe = TestProbe()

    // Genesis doubles as the head: `config` only needs block 0 (for the fork-id genesis hash)
    // and the best block's timestamp.
    val genesis: Block = Block(
      Fixtures.Blocks.Genesis.header.copy(unixTimestamp = Timestamp(headTime)),
      Fixtures.Blocks.Genesis.body
    )
    blockchainWriter.save(genesis, Nil, ChainWeight.zero, saveAsBestBlock = true)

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
