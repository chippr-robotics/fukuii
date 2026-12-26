package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.scalamock.scalatest.MockFactory

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.BlockTimestampProvider
import com.chipprbots.ethereum.consensus.blocks.DefaultBlockTimestampProvider
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.blocks.*
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.nodebuilder.ApisBuilder
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.FilterConfig

/** Factory for creating JsonRpcControllerFixture instances with mocks. This is needed because in Scala 3, MockFactory
  * requires TestSuite self-type, which anonymous classes created by 'new' don't satisfy.
  */
object JsonRpcControllerFixture:
  def apply()(implicit
      system: ActorSystem,
      mockFactory: org.scalamock.scalatest.MockFactory,
      actorTestKit: ActorTestKit
  ): JsonRpcControllerFixture =
    new JsonRpcControllerFixture()(using system, mockFactory, actorTestKit)

class JsonRpcControllerFixture(implicit
    system: ActorSystem,
    mockFactory: org.scalamock.scalatest.MockFactory,
    actorTestKit: ActorTestKit
) extends EphemBlockchainTestSetup
    with JsonMethodsImplicits
    with ApisBuilder:

  // Import all mockFactory members to enable mock creation and expectations
  import mockFactory.*

  def config: JsonRpcConfig = JsonRpcConfig(Config.config, available)

  def rawTrnHex(xs: Seq[SignedTransaction], idx: Int): Option[JString] =
    xs.lift(idx)
      .map(encodeSignedTrx)

  def encodeSignedTrx(x: SignedTransaction): JString =
    encodeAsHex(RawTransactionCodec.asRawTransaction(x))

  val version = Config.clientVersion

  /** Hand-rolled stub for PoWBlockGenerator. ScalaMock 6.0.0's macro under Scala 3 can't generate mock$generateBlock$1
    * for the 5-params-plus-implicit signature inherited from BlockGenerator[X = Ommers]; swapping in a configurable
    * plain class makes the affected tests deterministic without pulling in Mockito.
    *
    * Tests that need to feed a particular `generateBlock` result call `blockGenerator.setGenerateBlockResult(...)` or
    * assign to `blockGenerator.generateBlockFn` directly.
    */
  class StubPoWBlockGenerator extends PoWBlockGenerator:
    @volatile var generateBlockFn: (
        Block,
        Seq[SignedTransaction],
        Address,
        Ommers,
        Option[InMemoryWorldStateProxy],
        BlockchainConfig
    ) => PendingBlockAndState =
      (_, _, _, _, _, _) =>
        throw new IllegalStateException(
          "StubPoWBlockGenerator.generateBlock called without setGenerateBlockResult"
        )

    @volatile var getPreparedFn: ByteString => Option[PendingBlock] = _ => None

    @volatile var prepared: List[PendingBlockAndState] = Nil

    def setGenerateBlockResult(result: => PendingBlockAndState): Unit =
      generateBlockFn = (_, _, _, _, _, _) => result

    override def emptyX: Ommers = Nil

    override def getPrepared(powHeaderHash: ByteString): Option[PendingBlock] =
      getPreparedFn(powHeaderHash)

    override def getPendingBlock: Option[PendingBlock] = prepared.headOption.map(_.pendingBlock)

    override def getPendingBlockAndState: Option[PendingBlockAndState] = prepared.headOption

    override def generateBlock(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        x: Ommers,
        initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy]
    )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
      val result =
        generateBlockFn(parent, transactions, beneficiary, x, initialWorldStateBeforeExecution, blockchainConfig)
      prepared = result :: prepared
      result

    override def blockTimestampProvider: BlockTimestampProvider = DefaultBlockTimestampProvider

    override def withBlockTimestampProvider(blockTimestampProvider: BlockTimestampProvider): PoWBlockGenerator = this

  val blockGenerator: StubPoWBlockGenerator = new StubPoWBlockGenerator

  val syncingController: TestProbe = TestProbe()

  override lazy val stxLedger: StxLedger = mock[StxLedger]
  override lazy val validators: ValidatorsExecutor =
    val v = mock[ValidatorsExecutor]
    (() => v.signedTransactionValidator)
      .expects()
      .returns(null)
      .anyNumberOfTimes()
    // eth_submitWork checks the seal first (B-621): the controller tests record the calls, so every seal passes
    (() => v.blockHeaderValidator)
      .expects()
      .returns(com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed.blockHeaderValidator)
      .anyNumberOfTimes()
    v

  override lazy val mining: TestMining = buildTestMining()
    .withValidators(validators)
    .withBlockGenerator(blockGenerator)

  val keyStore: KeyStore = mock[KeyStore]

  val pendingTransactionsManager: TestProbe = TestProbe()
  val ommersPool: TestProbe = TestProbe()
  val filterManager: org.apache.pekko.actor.typed.ActorRef[FilterManager.Command] =
    actorTestKit.spawn(Behaviors.ignore[FilterManager.Command])

  val ethashConfig = MiningConfigs.ethashConfig
  override lazy val miningConfig = MiningConfigs.miningConfig
  val fullMiningConfig = MiningConfigs.fullMiningConfig
  // Increased timeout for CI environments where actor-based tests may be slower
  val getTransactionFromPoolTimeout: FiniteDuration = 60.seconds

  val filterConfig: FilterConfig = new FilterConfig:
    override val filterTimeout: FiniteDuration = Timeouts.normalTimeout
    override val filterManagerQueryTimeout: FiniteDuration = Timeouts.normalTimeout

  val appStateStorage: AppStateStorage = mock[AppStateStorage]
  val web3Service = new Web3Service
  val netService: TestNetService = new TestNetService

  val ethInfoService = new EthInfoService(
    blockchain,
    blockchainReader,
    blockchainConfig,
    mining,
    stxLedger,
    keyStore,
    syncingController.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
    Capability.ETH63,
    Timeouts.shortTimeout,
    system.toTyped.scheduler
  )

  override lazy val coinbaseProvider = new CoinbaseProvider(mining.config.generic.coinbase)

  // the node's pending block source, built as the node's is (NodeBuilder.PendingSourceBuilder) over the probes (B-624)
  val pendingSource: PendingSource = mining.ifEthash[PendingSource](ethash =>
    new PoWPendingSource(
      blockchainReader,
      ethash,
      ommersPool.ref.toTyped[OmmersPool.Command],
      pendingTransactionsManager.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      getTransactionFromPoolTimeout,
      coinbaseProvider,
      system,
      blockchainConfig,
      cats.effect.unsafe.IORuntime.global
    )
  )(PendingSource.Unavailable)

  val ethMiningService = new EthMiningService(
    blockchainReader,
    mining,
    config,
    syncingController.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
    this,
    coinbaseProvider,
    pendingSource
  )

  val ethBlocksService = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue)

  val ethTxService = new EthTxService(
    blockchain,
    blockchainReader,
    mining,
    pendingTransactionsManager.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
    getTransactionFromPoolTimeout,
    storagesInstance.storages.transactionMappingStorage,
    system.toTyped.scheduler
  )

  val ethUserService = new EthUserService(
    blockchain,
    blockchainReader,
    mining,
    storagesInstance.storages.evmCodeStorage,
    this
  )

  val ethFilterService = new EthFilterService(
    filterManager,
    filterConfig,
    blockchainReader
  )(using system)
  val personalService: TestPersonalService = new TestPersonalService
  val debugService: DebugService = mock[DebugService]
  val qaService: QAService = mock[QAService]
  val fukuiiService: FukuiiService = mock[FukuiiService]
  implicit val scheduler: typed.Scheduler = system.toTyped.scheduler
  val mcpService: McpService = new McpService(
    TestProbe().ref.toTyped[PeerManagerActor.Command],
    TestProbe().ref,
    null,
    null,
    new java.util.concurrent.atomic.AtomicReference[com.chipprbots.ethereum.utils.NodeStatus](),
    null
  )(using scala.concurrent.ExecutionContext.global, summon)

  def jsonRpcController: JsonRpcController =
    JsonRpcController(
      web3Service,
      netService,
      ethInfoService,
      ethMiningService,
      ethBlocksService,
      ethTxService,
      ethUserService,
      ethFilterService,
      personalService,
      None,
      None, // testingService — execution-apis testing_* namespace, not exercised here
      debugService,
      qaService,
      fukuiiService,
      mcpService,
      ProofServiceDummy,
      null: EthSimulateService,
      null: AdminService,
      null: TxPoolService,
      null: DebugTracingService,
      null: TraceService,
      config,
      system
    )

  val blockHeader: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    logsBloom = BloomFilter.Empty,
    difficulty = Difficulty(10),
    number = BlockNumber(2),
    gasLimit = GasAmount.Zero,
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(0)
  )

  val blockWithTreasuryOptOut: Block =
    Block(
      Fixtures.Blocks.Block3125369.header,
      Fixtures.Blocks.Block3125369.body
    )

  val parentBlock: Block = Block(blockHeader.copy(number = BlockNumber(1)), BlockBody.empty)

  val r: ByteString = ByteString(Hex.decode("a3f20717a250c2b0b729b7e5becbff67fdaef7e0699da4de7ca5895b02a170a1"))
  val s: ByteString = ByteString(Hex.decode("2d887fd3b17bfdce3481f10bea41f45ba9f709d39ce8325427b57afcfc994cee"))
  val v: Byte = ByteString(Hex.decode("1b")).last
  val sig: ECDSASignature = ECDSASignature(r, s, v)

  def newJsonRpcRequest(method: String, params: List[JValue]): JsonRpcRequest =
    JsonRpcRequest("2.0", method, Some(JArray(params)), Some(JInt(1)))

  def newJsonRpcRequest(method: String): JsonRpcRequest =
    JsonRpcRequest("2.0", method, None, Some(JInt(1)))

  val fakeWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
    storagesInstance.storages.evmCodeStorage,
    StateStorage.getReadOnlyStorage(EphemDataSource()),
    (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
    blockchainConfig.accountStartNonce,
    ByteString.empty,
    noEmptyAccounts = false,
    ethCompatibleStorage = true
  )
