package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncController.WrappedSyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.CoordinatorProtocol
import com.chipprbots.ethereum.consensus.pow.PoWMiningTestAccess
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.blocks.RestrictedPoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.difficulty.EthashDifficultyCalculator
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.getEncodedWithoutNonce
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByNumberResponse
import com.chipprbots.ethereum.jsonrpc.EthMiningService.*
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer.JsonRpcWsServerConfig
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer.JsonRpcIpcServerConfig
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.nodebuilder.ApisBuilder
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.FenceSignal

class EthMiningServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with Eventually
    with org.scalamock.scalatest.MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic

  // a post to a notify URL is made on another thread, and is seen when the endpoint has it
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(50, Millis))

  "MiningServiceSpec" should "return if node is mining base on getWork" taggedAs (UnitTest, RPCTest) in new TestSetup:

    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))

    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    // Start the getWork call asynchronously
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    // Handle the actor messages
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    // Wait for the result
    import scala.concurrent.Await
    Await.result(workFuture, 10.seconds)

    val response: ServiceResponse[GetMiningResponse] = ethMiningService.getMining(GetMiningRequest())

    response.unsafeRunSync() shouldEqual Right(GetMiningResponse(true))

  it should "return if node is mining base on submitWork" taggedAs (UnitTest, RPCTest) in new TestSetup:

    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))

    blockGenerator.getPrepared.expects(*).returning(Some(PendingBlock(block, Nil)))
    ethMiningService
      .submitWork(
        SubmitWorkRequest(ByteString("nonce"), ByteString(Hex.decode("01" * 32)), ByteString(Hex.decode("01" * 32)))
      )
      .unsafeRunSync()

    val response: ServiceResponse[GetMiningResponse] = ethMiningService.getMining(GetMiningRequest())

    response.unsafeRunSync() shouldEqual Right(GetMiningResponse(true))

  it should "return if node is mining base on submitHashRate" taggedAs (UnitTest, RPCTest) in new TestSetup:

    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
    ethMiningService.submitHashRate(SubmitHashRateRequest(42, ByteString("id")))

    val response: ServiceResponse[GetMiningResponse] = ethMiningService.getMining(GetMiningRequest())

    response.unsafeRunSync() shouldEqual Right(GetMiningResponse(true))

  it should "return if node is mining after time out" taggedAs (UnitTest, RPCTest) in new TestSetup:

    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    // Start the getWork call asynchronously
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    // Handle the actor messages
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    // Wait for the result
    import scala.concurrent.Await
    Await.result(workFuture, 10.seconds)

    // Wait for mining status to expire after timeout
    eventually {
      val response: ServiceResponse[GetMiningResponse] = ethMiningService.getMining(GetMiningRequest())
      response.unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
    }

  it should "return requested work" taggedAs (UnitTest, RPCTest) in new TestSetup:

    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, Nil, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    // Start the getWork call asynchronously
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    // Handle the actor messages
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))

    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    // Wait for the result
    import scala.concurrent.Await
    val response: Either[JsonRpcError, GetWorkResponse] = Await.result(workFuture, 10.seconds)

    response shouldEqual Right(GetWorkResponse(powHash, seedHash, target, block.header.number.value))

  // B-624 (core-geth: the block handed to Seal is the worker's pending block): one block is built for a head, and the
  // second eth_getWork and a reader of "pending" are given that block, not a block of their own. Before, every
  // eth_getWork built a block (a new timestamp, a new header hash), and "pending" was whatever was built last.
  it should "give the one block built for the head to a second eth_getWork and to a reader of pending" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // the generator is a mock that expects one build: a second would fail the test
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
      .once()
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    import scala.concurrent.Await
    val firstWork: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }
    val first: Either[JsonRpcError, GetWorkResponse] = Await.result(firstWork, 10.seconds)
    first shouldEqual Right(GetWorkResponse(powHash, seedHash, target, block.header.number.value))

    // the second asks nobody, and builds nothing: it is given the work of the first
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual first
    pendingTransactionsManager.expectNoMessage(200.millis)
    ommersPool.expectNoMessage(200.millis)

    // "pending" is that block: the number of the work, and the difficulty its target is made of
    val pending: BaseBlockResponse = ethBlocksService
      .getBlockByNumber(EthBlocksService.BlockByNumberRequest(BlockParam.Pending, fullTxs = false))
      .unsafeRunSync()
      .toOption
      .flatMap(_.blockResponse)
      .getOrElse(fail("no pending block"))
    pending.number shouldEqual block.header.number.value
    pending.difficulty shouldEqual block.header.difficulty.value
    EthMiningService.workTarget(pending.difficulty) shouldEqual target
    // as geth shows a pending block: with no hash, no nonce and no miner
    pending.hash shouldBe None

  it should "build another block, and give that work, once the head has moved" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val next: Block =
      block.copy(header = block.header.copy(number = BlockNumber(2), parentHash = block.header.hash))
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(block, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(next, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    import scala.concurrent.Await
    def work(parent: Block): Either[JsonRpcError, GetWorkResponse] =
      val asked = ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
      replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
      ommersPool.expectMsgPF() {
        case OmmersPool.GetOmmers(hash, replyTo) if hash == parent.hash.value => replyTo ! OmmersPool.Ommers(Nil)
      }
      Await.result(asked, 10.seconds)

    work(parentBlock).map(_.blockNumber) shouldEqual Right(BigInt(1))
    // the head moves to the block the work was for: the work built on its parent is no longer the pending block
    blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(block.header.difficulty.value), true)
    work(block).map(_.blockNumber) shouldEqual Right(BigInt(2))

  it should "generate and submit work when generating block for mining with restricted ethash generator" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, Nil, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))

    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))

    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    import scala.concurrent.Await
    val response: Either[JsonRpcError, GetWorkResponse] = Await.result(workFuture, 10.seconds)
    response shouldBe Symbol("right")

    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil)))

    val submitRequest: SubmitWorkRequest =
      SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))
    val response1: Either[JsonRpcError, SubmitWorkResponse] = ethMiningService.submitWork(submitRequest).unsafeRunSync()
    response1 shouldEqual Right(SubmitWorkResponse(true))

  it should "accept submitted correct PoW" taggedAs (UnitTest, RPCTest) in new TestSetup:

    val headerHash: ByteString = ByteString(Hex.decode("01" * 32))

    blockGenerator.getPrepared.expects(headerHash).returning(Some(PendingBlock(block, Nil)))

    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), headerHash, ByteString(Hex.decode("01" * 32)))

    val response: ServiceResponse[SubmitWorkResponse] = ethMiningService.submitWork(req)
    response.unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))

  // core-geth: remoteSealer.submitWork verifies the seal and answers false before the block is taken (B-621, spec 031
  // Phase 0 P0-4: a random nonce and mix answered true, and import rejected the block later without a word)
  it should "reject a submitted solution whose seal fails, and not forward the block" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      override def realSealCheck: Boolean = true

      blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil)))

      val req: SubmitWorkRequest =
        SubmitWorkRequest(ByteString(Hex.decode("f73f4401f2abdd21")), powHash, ByteString(Hex.decode("18" * 32)))

      ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(false))
      syncingController.expectNoMessage(300.millis)
    )

  // forge's review of B-652: a block built while the node had no etherbase pays the zero address, and no solution for it is
  // taken, however well it is sealed (the seal check passes in this setup, as in the others): nobody is to be paid for it,
  // and core-geth's works map holds only blocks its miner sealed for an etherbase
  it should "refuse a solution for a block that pays the zero address, and not forward it, and take one for a block that pays another (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val paidToNoOne: Block = block.copy(header = block.header.copy(beneficiary = ByteString(new Array[Byte](20))))
    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))

    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(paidToNoOne, Nil)))
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(false))
    syncingController.expectNoMessage(300.millis)

    // the same solution for the block that pays an address is taken, and forwarded
    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil)))
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
  )

  it should "give the work target as 32 bytes, as core-geth's BytesToHash does" taggedAs (UnitTest, RPCTest) in {
    EthMiningService.workTarget(BigInt(131072)) shouldEqual ByteString(Hex.decode("000080" + "00" * 29))
    EthMiningService.workTarget(BigInt(2)) shouldEqual ByteString(Hex.decode("80" + "00" * 31))
    EthMiningService.workTarget(BigInt(3)).length shouldBe 32
    // 2^256 / 1 has 33 bytes; BytesToHash crops from the left, leaving 32 zero bytes
    EthMiningService.workTarget(BigInt(1)) shouldEqual ByteString(Array.fill[Byte](32)(0))
    EthMiningService.workTarget(BigInt(2).pow(256)) shouldEqual ByteString(Hex.decode("00" * 31 + "01"))
  }

  it should "reject submitted correct PoW when header is no longer in cache" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    val headerHash: ByteString = ByteString(Hex.decode("01" * 32))

    blockGenerator.getPrepared.expects(headerHash).returning(None)

    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), headerHash, ByteString(Hex.decode("01" * 32)))

    val response: ServiceResponse[SubmitWorkResponse] = ethMiningService.submitWork(req)
    response.unsafeRunSync() shouldEqual Right(SubmitWorkResponse(false))

  it should "return correct coinbase" taggedAs (UnitTest, RPCTest) in new TestSetup:

    val response: ServiceResponse[GetCoinbaseResponse] = ethMiningService.getCoinbase(GetCoinbaseRequest())
    response.unsafeRunSync() shouldEqual Right(GetCoinbaseResponse(miningConfig.coinbase))

  it should "accept and report hashrate" taggedAs (UnitTest, RPCTest) in new TestSetup:

    val rate: BigInt = 42
    val id: ByteString = ByteString("id")

    ethMiningService.submitHashRate(SubmitHashRateRequest(12, id)).unsafeRunSync() shouldEqual Right(
      SubmitHashRateResponse(true)
    )
    ethMiningService.submitHashRate(SubmitHashRateRequest(rate, id)).unsafeRunSync() shouldEqual Right(
      SubmitHashRateResponse(true)
    )

    val response: ServiceResponse[GetHashRateResponse] = ethMiningService.getHashRate(GetHashRateRequest())
    response.unsafeRunSync() shouldEqual Right(GetHashRateResponse(rate))

  it should "tell an external miner from the built-in one's reports" taggedAs (UnitTest, RPCTest) in new TestSetup:

    ethMiningService.submitHashRate(SubmitHashRateRequest(12, BuiltInMinerId)).unsafeRunSync()
    ethMiningService.lastActive.get should not be empty
    ethMiningService.externalLastActive.get shouldBe None

    // work handed in, by a miner that never reports a hash rate; none of it is this node's
    val submitted: SubmitWorkRequest =
      SubmitWorkRequest(ByteString("nonce"), ByteString("unknown"), ByteString("mix"))
    (blockGenerator.getPrepared).expects(submitted.powHeaderHash).returning(None)
    ethMiningService.submitWork(submitted).unsafeRunSync()
    val seen: Option[java.util.Date] = ethMiningService.externalLastActive.get
    seen should not be empty

    // the built-in miner's next report does not hide it
    ethMiningService.submitHashRate(SubmitHashRateRequest(12, BuiltInMinerId)).unsafeRunSync()
    ethMiningService.externalLastActive.get shouldBe seen

  it should "combine hashrates from many miners and remove timed out rates" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    val rate: BigInt = 42
    val id1: ByteString = ByteString("id1")
    val id2: ByteString = ByteString("id2")

    ethMiningService.submitHashRate(SubmitHashRateRequest(rate, id1)).unsafeRunSync() shouldEqual Right(
      SubmitHashRateResponse(true)
    )

    // deliberate: the miner-active-timeout expiry mechanism is under test.
    // The sleep advances real time past half the timeout window so that id1 is on
    // its way to expiry while id2 (submitted after the sleep) is still fresh.
    // There is no actor message or state change to synchronize on here — wall-clock
    // advancement is the exact thing being tested.
    Thread.sleep(jsonRpcConfig.minerActiveTimeout.toMillis / 2)
    ethMiningService.submitHashRate(SubmitHashRateRequest(rate, id2)).unsafeRunSync() shouldEqual Right(
      SubmitHashRateResponse(true)
    )

    // Both hashrates should be active (combined)
    val response1: ServiceResponse[GetHashRateResponse] = ethMiningService.getHashRate(GetHashRateRequest())
    response1.unsafeRunSync() shouldEqual Right(GetHashRateResponse(rate * 2))

    // Wait until first hashrate expires while second is still valid
    // Total time from id1 submission will be > minerActiveTimeout
    eventually {
      val response: ServiceResponse[GetHashRateResponse] = ethMiningService.getHashRate(GetHashRateRequest())
      response.unsafeRunSync() shouldEqual Right(GetHashRateResponse(rate))
    }

  it should "start mining via RPC, telling the built-in miner" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val coordinator: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[PoWMiningCoordinator.CoordinatorProtocol] =
      testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]()
    PoWMiningTestAccess.attachCoordinator(mining, coordinator.ref)
    val response: ServiceResponse[StartMinerResponse] = ethMiningService.startMiner(StartMinerRequest())
    response.unsafeRunSync() shouldEqual Right(StartMinerResponse(true))
    coordinator.expectMessage(PoWMiningCoordinator.SetMiningMode(PoWMiningCoordinator.MiningMode.RecurrentMining))

  it should "stop mining via RPC, telling the built-in miner" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val coordinator: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[PoWMiningCoordinator.CoordinatorProtocol] =
      testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]()
    PoWMiningTestAccess.attachCoordinator(mining, coordinator.ref)
    val response: ServiceResponse[StopMinerResponse] = ethMiningService.stopMiner(StopMinerRequest())
    response.unsafeRunSync() shouldEqual Right(StopMinerResponse(true))
    coordinator.expectMessage(PoWMiningCoordinator.StopMining)

  // B-583: eth_mining read the JVM-wide `pow_miner_running` flag, so of two nodes in one JVM (tests), a miner running on
  // one showed as mining on both
  it should "answer eth_mining from this node's built-in miner, not another node's in the same JVM (B-583)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val runs = new TestSetup
    val idle = new TestSetup
    Seq(runs, idle).foreach { node =>
      PoWMiningTestAccess.attachCoordinator(
        node.mining,
        testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]().ref
      )
    }
    PoWMiningTestAccess.recordMinerRunning(runs.mining, true)
    try
      runs.ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(true))
      idle.ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
      PoWMiningTestAccess.recordMinerRunning(runs.mining, false)
      runs.ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
    finally PoWMiningTestAccess.recordMinerRunning(runs.mining, false) // leaves the JVM-wide gauge at 0
  }

  // B-688: core-geth's worker.start takes the clock for the template and commits at once; the pending source is told of the
  // start, and of an etherbase that may make the node push its work, and not of a start that was refused
  it should "tell the pending source that the miner was started, and that an etherbase was set (B-688)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val recording = new RecordingPendingSource(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    override lazy val pendingSource: PendingSource = recording

    // no built-in miner: the start is refused, and the source is told nothing
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync().isLeft shouldBe true
    recording.minerStartedCount.get shouldBe 0

    PoWMiningTestAccess.attachCoordinator(
      mining,
      testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]().ref
    )
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync() shouldEqual Right(StartMinerResponse(true))
    recording.minerStartedCount.get shouldBe 1
    // a stop tells it nothing
    ethMiningService.stopMiner(StopMinerRequest()).unsafeRunSync() shouldEqual Right(StopMinerResponse(true))
    recording.minerStartedCount.get shouldBe 1

    ethMiningService
      .setEtherbase(EthMiningService.SetEtherbaseRequest(testEtherbaseAddress))
      .unsafeRunSync() shouldEqual Right(EthMiningService.SetEtherbaseResponse(true))
    recording.etherbaseChangedCount.get shouldBe 1
    // the source was told after the etherbase was set: it reads the new one
    coinbaseProvider.ownBlocksEtherbase(miningEnabled = false) shouldBe Some(testEtherbaseAddress)
  )

  // spec 023 S5b-2 (forge): the solution is refused before the work is looked up (getPrepared, which the mock would
  // fail on), so no solution is recorded as taken, no `true` is answered and nothing is sent to import
  it should "refuse eth_submitWork while the node is fenced, before the work is looked up, and take it after the unfence (S5b-2)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))
    fence.raise() shouldBe true
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Left(JsonRpcError.IngestFenced)
    JsonRpcError.IngestFenced.code shouldBe -32021
    JsonRpcError.IngestFenced.message shouldBe "ingest is fenced"
    syncingController.expectNoMessage(300.millis)
    minedCount.get shouldBe 0

    // the same solution after the unfence is taken, once: it was not recorded as taken while fenced
    fence.lower() shouldBe true
    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil)))
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    minedCount.get shouldBe 1

  // B-1149 (forge F3): an archive that waits for its operator imports no block sealed on its chain
  it should "answer false to eth_submitWork while an archive is held, count and import nothing, and take the work after" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)
    held = true
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(false))
    syncingController.expectNoMessage(300.millis)
    minedCount.get shouldBe 0
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    pendingTransactionsManager.expectNoMessage(200.millis)
    // a miner's hashrate is counted as before
    ethMiningService.submitHashRate(SubmitHashRateRequest(12, ByteString("id"))).unsafeRunSync() shouldEqual
      Right(SubmitHashRateResponse(true))
    ethMiningService.hashRate should have size 1

    held = false
    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil)))
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    minedCount.get shouldBe 1

  it should "give no work while the node is fenced, and build none (S5b-2)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    coinbaseProvider.workEtherbase should not be empty // the refusal is the fence's, not the etherbase's
    fence.raise() shouldBe true
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    pendingTransactionsManager.expectNoMessage(300.millis)
    ommersPool.expectNoMessage(50.millis)

  it should "refuse miner_start while the node is fenced, telling the miner and the pending source nothing (S5b-2)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val recording = new RecordingPendingSource(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    override lazy val pendingSource: PendingSource = recording
    val coordinator: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[CoordinatorProtocol] =
      testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]()
    // what the fence records (MiningQuiesce): the last start or stop sent to the built-in miner
    def toldToMine: Boolean = mining.ifEthash(_.builtInMinerStarted)(fail("the test mining is not Ethash"))
    toldToMine shouldBe false // no built-in miner
    PoWMiningTestAccess.attachCoordinator(mining, coordinator.ref)
    toldToMine shouldBe false // a miner, never told to mine

    fence.raise() shouldBe true
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync() shouldEqual Left(JsonRpcError.IngestFenced)
    coordinator.expectNoMessage(200.millis)
    recording.minerStartedCount.get shouldBe 0
    toldToMine shouldBe false

    fence.lower() shouldBe true
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync() shouldEqual Right(StartMinerResponse(true))
    coordinator.expectMessageType[PoWMiningCoordinator.SetMiningMode]
    recording.minerStartedCount.get shouldBe 1
    toldToMine shouldBe true
    ethMiningService.stopMiner(StopMinerRequest()).unsafeRunSync() shouldEqual Right(StopMinerResponse(true))
    toldToMine shouldBe false
  )

  it should "refuse miner_start and miner_stop on a node that runs no built-in miner (B-279)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // Mining disabled: nothing was spawned. Before, both answered true having told nothing.
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync().left.map(_.code) shouldBe Left(-32000)
    ethMiningService.stopMiner(StopMinerRequest()).unsafeRunSync().left.map(_.code) shouldBe Left(-32000)

  it should "return detailed miner status" taggedAs (UnitTest, RPCTest) in new TestSetup:
    // Initially not mining
    val response1: ServiceResponse[GetMinerStatusResponse] = ethMiningService.getMinerStatus(GetMinerStatusRequest())
    val status1: Either[JsonRpcError, GetMinerStatusResponse] = response1.unsafeRunSync()
    status1 shouldBe Symbol("right")
    status1.toOption.get.isMining shouldBe false
    status1.toOption.get.coinbase shouldEqual miningConfig.coinbase
    status1.toOption.get.hashRate shouldEqual BigInt(0)

    // Submit a hashrate and check status
    ethMiningService.submitHashRate(SubmitHashRateRequest(100, ByteString("miner1"))).unsafeRunSync()
    val response2: ServiceResponse[GetMinerStatusResponse] = ethMiningService.getMinerStatus(GetMinerStatusRequest())
    val status2: Either[JsonRpcError, GetMinerStatusResponse] = response2.unsafeRunSync()
    status2 shouldBe Symbol("right")
    status2.toOption.get.isMining shouldBe true
    status2.toOption.get.hashRate shouldEqual BigInt(100)

  // core-geth alignment: GetWork returns 4-element array including block number (work[3])
  it should "return a 4-element GetWorkResponse including blockNumber" taggedAs (UnitTest, RPCTest) in new TestSetup:
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))

    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    import scala.concurrent.Await
    val result: Either[JsonRpcError, GetWorkResponse] = Await.result(workFuture, 10.seconds)

    result shouldBe Symbol("right")
    val workResponse = result.toOption.get
    workResponse.blockNumber shouldEqual block.header.number
    workResponse.powHeaderHash should not be empty
    workResponse.dagSeed should not be empty
    workResponse.target should not be empty

  // core-geth alignment: submitWork rejects shares older than staleThreshold blocks
  it should "reject submitWork when submission is beyond stale threshold" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(staleThreshold = 0)

      // Save both blocks so best = block.number (1)
      blockchainWriter.save(
        parentBlock,
        Nil,
        ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
        true
      )
      blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(block.header.difficulty.value), true)

      // getPrepared returns parentBlock (number=0); best=1; diff=1 > threshold=0 → stale
      blockGenerator.getPrepared.expects(*).returning(Some(PendingBlock(parentBlock, Nil)))

      val result: Either[JsonRpcError, SubmitWorkResponse] = ethMiningService
        .submitWork(
          SubmitWorkRequest(ByteString("nonce"), ByteString(Hex.decode("01" * 32)), ByteString(Hex.decode("01" * 32)))
        )
        .unsafeRunSync()

      result shouldEqual Right(SubmitWorkResponse(false))
    )

  // core-geth alignment: submitWork accepts shares within staleThreshold window
  it should "accept submitWork when submission is within stale threshold" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // Save parentBlock so best = 0; pending block is at number 1 (ahead of best — not stale)
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    blockGenerator.getPrepared.expects(*).returning(Some(PendingBlock(block, Nil)))

    val result: Either[JsonRpcError, SubmitWorkResponse] = ethMiningService
      .submitWork(
        SubmitWorkRequest(ByteString("nonce"), ByteString(Hex.decode("01" * 32)), ByteString(Hex.decode("01" * 32)))
      )
      .unsafeRunSync()

    result shouldEqual Right(SubmitWorkResponse(true))
    // ROOT-c: EthMiningService now wraps the MinedBlock send in SyncController.WrappedSyncProtocol so it survives the
    // SyncController Behavior[Command] boundary. The TestProbe therefore receives the wrapper, not the raw MinedBlock.
    val wrapped: WrappedSyncProtocol = syncingController.expectMsgType[SyncController.WrappedSyncProtocol]
    wrapped.msg shouldBe a[SyncProtocol.MinedBlock]

  // An Engine-API node's pending block is proof-of-stake: eth_getWork answers before anything is built, so no pool is
  // asked and no block executed (beacon review of B-624)
  it should "answer eth_getWork with no work, building nothing, where the pending block is not proof-of-work" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val pendingSource: PendingSource = PendingSource.Unavailable

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    pendingTransactionsManager.expectNoMessage(200.millis)
    ommersPool.expectNoMessage(50.millis)
  )

  // B-648, core-geth: a node with no etherbase refuses to mine ("Refusing to mine without etherbase") and has no work to
  // give. The shipped default coinbase is no one's, so it is no etherbase; no pool is asked and nothing is built.
  it should "give no work, asking no pool, while the node has no etherbase (B-648)" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      override lazy val coinbaseProvider = new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
      blockchainWriter.save(
        parentBlock,
        Nil,
        ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
        true
      )

      ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
        Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
      // asked again, as a pool does several times a second: the answer is the same, and the log is rate limited
      ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
        Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
      clock += EthMiningService.NoEtherbaseLogEvery.toNanos
      ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
        Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
      pendingTransactionsManager.expectNoMessage(200.millis)
      ommersPool.expectNoMessage(50.millis)
      // a pool that is refused is no miner at work
      ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
    )

  // B-739, core-geth: the zero address is no etherbase even when an operator configures it (`Ethereum.Etherbase` fails;
  // "Refusing to mine without etherbase"). Work for a block paying it could never be submitted: the generator keeps none.
  it should "give no work, asking no pool, for a configured zero-address coinbase (B-739)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider = new CoinbaseProvider(Address(0), initiallyChosen = true)
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    pendingTransactionsManager.expectNoMessage(200.millis)
    ommersPool.expectNoMessage(50.millis)
    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
  )

  it should "give work, with that etherbase, once miner_setEtherbase has set one (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider = new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, Nil, testEtherbaseAddress, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))

    ethMiningService
      .setEtherbase(EthMiningService.SetEtherbaseRequest(testEtherbaseAddress))
      .unsafeRunSync() shouldEqual
      Right(EthMiningService.SetEtherbaseResponse(true))
    import scala.concurrent.Await
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }
    Await.result(workFuture, 10.seconds) shouldEqual
      Right(GetWorkResponse(powHash, seedHash, target, block.header.number.value))
  )

  // The user's decision of 2026-12-02: only an etherbase an operator set (mining.coinbase, or miner_setEtherbase) counts,
  // whether or not the built-in miner runs. A node that mines to the shipped default coinbase has no etherbase, and gives
  // no work (before, the built-in miner's coinbase counted: ownBlocksEtherbase(miningEnabled = true) is the default).
  it should "give no work to a node that mines to the shipped default coinbase, which is no etherbase (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(miningEnabled = true)
    override lazy val coinbaseProvider = new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    blockchainWriter.save(
      parentBlock,
      Nil,
      ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
      true
    )

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    pendingTransactionsManager.expectNoMessage(200.millis)
    ommersPool.expectNoMessage(50.millis)
    // a pool that is refused is no miner at work
    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))
  )

  // forge's review of B-652: eth_getWork is given the source's `work`, not its pending block (`template`): a source that
  // keeps its last block for the readers of "pending" has no work to give while that is all it has
  it should "ask the pending source for work, not for its pending block, which may be one kept for the readers of pending (B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val kept: PendingBlockAndState = PendingBlockAndState(PendingBlock(block, Nil), fakeWorld)
    override lazy val pendingSource: PendingSource = new PendingSource:
      def peek(): Option[PendingBlock] = Some(kept.pendingBlock)
      def pending(): Option[PendingBlockAndState] = Some(kept)
      def template: IO[Either[String, PendingBlockAndState]] = IO.pure(Right(kept))
      override def work: IO[Either[String, PendingBlockAndState]] =
        IO.pure(Left("the block for the head and the etherbase is not built yet"))
      override def servesWork: Boolean = true

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    // the readers of "pending" are given the block the source keeps
    ethBlocksService
      .getBlockByNumber(EthBlocksService.BlockByNumberRequest(BlockParam.Pending, fullTxs = false))
      .unsafeRunSync()
      .toOption
      .flatMap(_.blockResponse)
      .map(_.number) shouldEqual Some(block.header.number.value)
  )

  // forge's review of B-652, at the RPC: a block built while the node had no etherbase, which a reader of "pending" built,
  // pays the zero address. After miner_setEtherbase the readers of "pending" are given it while the block of the etherbase
  // is built (as core-geth gives its previous snapshot), and a miner is given none of it, however long the build takes.
  it should "give a miner no work while the block for a new etherbase is built, and never the block built for the zero address (B-648, B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider = new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    // a reader of "pending" is given the last block after this, while the pools hold the build
    override def pendingSnapshotWait: FiniteDuration = 200.millis

    val noEtherbaseBlock: Block =
      block.copy(header =
        block.header.copy(beneficiary = EthMiningService.ZeroCoinbase, extraData = ByteString("no etherbase"))
      )
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, Address(0), *, *, *)
      .returning(PendingBlockAndState(PendingBlock(noEtherbaseBlock, Nil), fakeWorld))
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, testEtherbaseAddress, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    import scala.concurrent.Await
    def pendingRead: ServiceResponse[EthBlocksService.BlockByNumberResponse] =
      ethBlocksService.getBlockByNumber(EthBlocksService.BlockByNumberRequest(BlockParam.Pending, fullTxs = false))
    def extraDataOf(read: Either[JsonRpcError, BlockByNumberResponse]): Option[ByteString] =
      read.toOption.flatMap(_.blockResponse).map(_.extraData)

    // a reader of "pending" builds the first block, for the zero address: the node has no etherbase
    val firstRead: Future[Either[JsonRpcError, BlockByNumberResponse]] = pendingRead.unsafeToFuture()
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }
    extraDataOf(Await.result(firstRead, 10.seconds)) shouldEqual Some(ByteString("no etherbase"))

    // miner_setEtherbase, and a miner asks for work: the build for the etherbase begins, and the pools hold it
    ethMiningService
      .setEtherbase(EthMiningService.SetEtherbaseRequest(testEtherbaseAddress))
      .unsafeRunSync() shouldEqual Right(EthMiningService.SetEtherbaseResponse(true))
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
    val poolAsked: PendingTransactionsManager.GetPendingTransactionsReq =
      pendingTransactionsManager.expectMsgType[PendingTransactionsManager.GetPendingTransactionsReq]
    val ommersAsked: OmmersPool.GetOmmers = ommersPool.expectMsgType[OmmersPool.GetOmmers]

    // a reader of "pending" is given the last block once `pendingSnapshotWait` is over, and the miner is given none of it
    extraDataOf(pendingRead.unsafeRunSync()) shouldEqual Some(ByteString("no etherbase"))
    workFuture.isCompleted shouldBe false

    // the pools answer: the miner is given the work of the block of the etherbase, and the readers of "pending" that block
    poolAsked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
    ommersAsked.replyTo ! OmmersPool.Ommers(Nil)
    Await.result(workFuture, 10.seconds) shouldEqual
      Right(GetWorkResponse(powHash, seedHash, target, block.header.number.value))
    extraDataOf(pendingRead.unsafeRunSync()) shouldEqual Some(block.header.extraData)
  )

  // B-649, core-geth: `commitWork` returns early while the downloader syncs, so there is no work; OpenEthereum answers
  // no_work. The pending block is not built meanwhile either.
  it should "give no work, asking no pool, while the node is syncing, and work once it is not (B-649)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, *, *, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    nodeSyncing.set(true)
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    // a reader of "pending" does not build one either: there is none yet, and the pools are not asked
    ethBlocksService
      .getBlockByNumber(EthBlocksService.BlockByNumberRequest(BlockParam.Pending, fullTxs = false))
      .unsafeRunSync() shouldEqual Right(EthBlocksService.BlockByNumberResponse(None))
    pendingTransactionsManager.expectNoMessage(200.millis)
    ommersPool.expectNoMessage(50.millis)
    ethMiningService.getMining(GetMiningRequest()).unsafeRunSync() shouldEqual Right(GetMiningResponse(false))

    nodeSyncing.set(false)
    import scala.concurrent.Await
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }
    Await.result(workFuture, 10.seconds) shouldEqual
      Right(GetWorkResponse(powHash, seedHash, target, block.header.number.value))

  // B-638, B-652, core-geth's notifyWork: the notify URLs are told when new work is made, not when a miner reads it. The
  // first template here is built for a reader of "pending", with no miner asking for work, and is told; the miners that
  // read it after are given it, and the URLs are told again only for the template of the next head.
  it should "tell the notify URLs once for each new template, not when a miner reads the work (B-638)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(notifyUrls = Seq(endpoint.url))
        val next: Block =
          block.copy(header = block.header.copy(number = BlockNumber(2), parentHash = block.header.hash))
        (blockGenerator
          .generateBlock(
            _: Block,
            _: Seq[SignedTransaction],
            _: Address,
            _: Seq[BlockHeader],
            _: Option[InMemoryWorldStateProxy]
          )(using _: BlockchainConfig))
          .expects(parentBlock, *, *, *, *, *)
          .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
        (blockGenerator
          .generateBlock(
            _: Block,
            _: Seq[SignedTransaction],
            _: Address,
            _: Seq[BlockHeader],
            _: Option[InMemoryWorldStateProxy]
          )(using _: BlockchainConfig))
          .expects(block, *, *, *, *, *)
          .returning(PendingBlockAndState(PendingBlock(next, Nil), fakeWorld))
        blockchainWriter.save(
          parentBlock,
          Nil,
          ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
          true
        )

        import scala.concurrent.Await
        def answerPools(parent: Block): Unit =
          replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))
          ommersPool.expectMsgPF() {
            case OmmersPool.GetOmmers(hash, replyTo) if hash == parent.hash.value => replyTo ! OmmersPool.Ommers(Nil)
          }

        // the template is built for a reader of "pending"
        val pendingRead: Future[Either[JsonRpcError, BlockByNumberResponse]] = ethBlocksService
          .getBlockByNumber(EthBlocksService.BlockByNumberRequest(BlockParam.Pending, fullTxs = false))
          .unsafeToFuture()
        answerPools(parentBlock)
        Await.result(pendingRead, 10.seconds).toOption.flatMap(_.blockResponse).map(_.number) shouldEqual
          Some(BigInt(1))
        eventually(endpoint.posts shouldEqual 1)
        endpoint.bodies.head should endWith("\"0x1\"]")

        // a miner that reads the work is given that template, and it is not told again
        ethMiningService.getWork(GetWorkRequest()).unsafeRunSync().map(_.blockNumber) shouldEqual Right(BigInt(1))

        // the head moves: the next template is told, once
        blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(block.header.difficulty.value), true)
        val nextWork: Future[Either[JsonRpcError, GetWorkResponse]] =
          ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()
        answerPools(block)
        Await.result(nextWork, 10.seconds).map(_.blockNumber) shouldEqual Right(BigInt(2))
        ethMiningService.getWork(GetWorkRequest()).unsafeRunSync().map(_.blockNumber) shouldEqual Right(BigInt(2))
        eventually(endpoint.posts shouldEqual 2)
        endpoint.bodies(0) should endWith("\"0x1\"]")
        endpoint.bodies(1) should endWith("\"0x2\"]")
    finally endpoint.stop()
  }

  // core-geth sealer.go: a solution is taken while number + staleThreshold > currentBlock.number, the latest work being
  // on the head (head + 1). With threshold 1 and the head at 1, work for block 1 is too old and work for block 2 is not;
  // the former `best - number > threshold` took block 1 (forge, Phase 0 review).
  it should "take a solution on core-geth's stale boundary, and not one block below it" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(staleThreshold = 1)

      blockchainWriter.save(
        parentBlock,
        Nil,
        ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
        true
      )
      blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(block.header.difficulty.value), true)
      val onTheHead: Block = block.copy(header = block.header.copy(number = BlockNumber(2)))

      blockGenerator.getPrepared.expects(*).returning(Some(PendingBlock(block, Nil)))
      blockGenerator.getPrepared.expects(*).returning(Some(PendingBlock(onTheHead, Nil)))

      def submit(): Either[JsonRpcError, SubmitWorkResponse] =
        ethMiningService
          .submitWork(
            SubmitWorkRequest(ByteString("nonce"), ByteString(Hex.decode("01" * 32)), ByteString(Hex.decode("01" * 32)))
          )
          .unsafeRunSync()

      submit() shouldEqual Right(SubmitWorkResponse(false))
      syncingController.expectNoMessage(100.millis)
      submit() shouldEqual Right(SubmitWorkResponse(true))
      syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    )

  // B-639: core-geth's sealer answers true to a valid solution it is sent again (the works map still holds the block),
  // and the worker's resultLoop skips a result for a block it holds ("duplicate result caused by resubmitting"): the
  // block is imported once, and counted as mined once for a sealhash
  it should "answer true again for a solution sent again, and import it once and count it once (B-639)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil))).anyNumberOfTimes()
    val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))

    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    minedCount.get shouldBe 1

    // the pool sends it again, and again: answered true each time, and neither imported nor counted again
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectNoMessage(300.millis)
    minedCount.get shouldBe 1
  )

  it should "import each different solution for a sealhash, and count the block mined once for the sealhash (B-639)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil))).anyNumberOfTimes()
    val mix: ByteString = ByteString(Hex.decode("01" * 32))

    // two nonces, two blocks: core-geth's worker imports the second, as a block beside the first
    ethMiningService.submitWork(SubmitWorkRequest(ByteString("nonce a"), powHash, mix)).unsafeRunSync() shouldEqual
      Right(SubmitWorkResponse(true))
    ethMiningService.submitWork(SubmitWorkRequest(ByteString("nonce b"), powHash, mix)).unsafeRunSync() shouldEqual
      Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg shouldBe a[SyncProtocol.MinedBlock]
    minedCount.get shouldBe 1
  )

  it should "not import a solution for a block the chain already holds (B-639)" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      blockGenerator.getPrepared.expects(powHash).returning(Some(PendingBlock(block, Nil))).anyNumberOfTimes()
      val req: SubmitWorkRequest = SubmitWorkRequest(ByteString("nonce"), powHash, ByteString(Hex.decode("01" * 32)))
      // the block the solution seals is the one the chain holds: it came in by another way (the importer's, a peer's)
      val solved: BlockHeader = block.header.copy(nonce = req.nonce, mixHash = BlockHash(req.mixHash))
      blockchainWriter.save(
        parentBlock,
        Nil,
        ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value),
        true
      )
      blockchainWriter.save(
        block.copy(header = solved),
        Nil,
        ChainWeight.totalDifficultyOnly(solved.difficulty.value),
        true
      )

      // best is the block of the work, so the work for it is in the stale window: it is taken, and answered true
      ethMiningService.submitWork(req).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
      syncingController.expectNoMessage(300.millis)
    )

  // B-642, B-625, B-639: with the protocol's own header check, a solution that fails the seal answers false and takes
  // nothing from the work, the right one for the same sealhash is then taken, and sent again it is answered true and
  // is not imported again. The work is of difficulty 1, which every nonce meets, so that the one hash of the epoch's
  // light cache that makes the seal's mix hash is all it takes to produce a real seal.
  it should "take the valid solution for work after one that failed its seal, once, as the Ethash check has it (B-642, B-625, B-639)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override def realSealCheck: Boolean = true

    val easy: Block = block.copy(header = block.header.copy(difficulty = Difficulty(1)))
    val easyHash: ByteString = ByteString(kec256(getEncodedWithoutNonce(easy.header)))
    val nonce: ByteString = ByteString(Hex.decode("0000000000000007"))
    val ecip1099: Long = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    val mix: ByteString =
      EthashUtils
        .hashimotoLight(
          easyHash.toArray,
          nonce.toArray,
          EthashUtils.dagSize(0L),
          EthashUtils.makeCache(0L, EthashUtils.seed(1L, ecip1099))
        )
        .mixHash

    blockGenerator.getPrepared.expects(easyHash).returning(Some(PendingBlock(easy, Nil))).anyNumberOfTimes()
    val wrong: SubmitWorkRequest = SubmitWorkRequest(nonce, easyHash, ByteString(Hex.decode("18" * 32)))
    val right: SubmitWorkRequest = SubmitWorkRequest(nonce, easyHash, mix)

    // the right nonce with a wrong mix hash is no solution: false, nothing imported, nothing counted
    ethMiningService.submitWork(wrong).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(false))
    syncingController.expectNoMessage(200.millis)
    minedCount.get shouldBe 0

    // the work was not taken from the miner by it: the right solution is taken, and the sealed block is imported
    ethMiningService.submitWork(right).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectMsgType[SyncController.WrappedSyncProtocol].msg match
      case SyncProtocol.MinedBlock(minedBlock) =>
        minedBlock.header.nonce shouldBe nonce
        minedBlock.header.mixHash shouldBe BlockHash(mix)
        minedBlock.header.difficulty shouldBe Difficulty(1)
      case other => fail(s"not a mined block: $other")
    minedCount.get shouldBe 1

    // sent again: true, and the block is not imported or counted again
    ethMiningService.submitWork(right).unsafeRunSync() shouldEqual Right(SubmitWorkResponse(true))
    syncingController.expectNoMessage(300.millis)
    minedCount.get shouldBe 1
  )

  // B-627: the pending source builds its template again for new transactions while a miner works on it, and it learns of
  // the miner from the answer to eth_getWork
  it should "tell the pending source that a miner works on its template when it gives work, and not when it refuses (B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val made: PendingBlockAndState = PendingBlockAndState(PendingBlock(block, Nil), fakeWorld)
    val recording = new RecordingPendingSource(made)
    override lazy val pendingSource: PendingSource = recording

    // syncing: no work, and no miner at work
    nodeSyncing.set(true)
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    recording.toldActiveFor shouldBe None

    // not syncing: the work is given, and the source is told, for the time the service takes a miner as active
    nodeSyncing.set(false)
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync().isRight shouldBe true
    recording.toldActiveFor shouldBe Some(minerActiveTimeout)
  )

  it should "not tell the pending source of a miner when it has no etherbase to give work for (B-627, B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider = new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    val recording = new RecordingPendingSource(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
    override lazy val pendingSource: PendingSource = recording

    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldEqual
      Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
    recording.toldActiveFor shouldBe None
  )

  it should "set and get the etherbase address" taggedAs (UnitTest, RPCTest) in new TestSetup:
    // Get initial coinbase
    val response1: ServiceResponse[GetCoinbaseResponse] = ethMiningService.getCoinbase(GetCoinbaseRequest())
    response1.unsafeRunSync() shouldEqual Right(GetCoinbaseResponse(miningConfig.coinbase))

    // Set new etherbase
    val setResponse: ServiceResponse[EthMiningService.SetEtherbaseResponse] =
      ethMiningService.setEtherbase(EthMiningService.SetEtherbaseRequest(testEtherbaseAddress))
    setResponse.unsafeRunSync() shouldEqual Right(EthMiningService.SetEtherbaseResponse(true))

    // Verify new coinbase
    val response2: ServiceResponse[GetCoinbaseResponse] = ethMiningService.getCoinbase(GetCoinbaseRequest())
    response2.unsafeRunSync() shouldEqual Right(GetCoinbaseResponse(testEtherbaseAddress))

    // Verify miner status shows new coinbase
    val statusResponse: ServiceResponse[GetMinerStatusResponse] =
      ethMiningService.getMinerStatus(GetMinerStatusRequest())
    val status: Either[JsonRpcError, GetMinerStatusResponse] = statusResponse.unsafeRunSync()
    status shouldBe Symbol("right")
    status.toOption.get.coinbase shouldEqual testEtherbaseAddress

  it should "use updated etherbase in block generation" taggedAs (UnitTest, RPCTest) in new TestSetup:
    // Set new etherbase
    ethMiningService.setEtherbase(EthMiningService.SetEtherbaseRequest(testEtherbaseAddress)).unsafeRunSync()

    // Setup block generation with expectation that new etherbase is used
    (blockGenerator
      .generateBlock(
        _: Block,
        _: Seq[SignedTransaction],
        _: Address,
        _: Seq[BlockHeader],
        _: Option[InMemoryWorldStateProxy]
      )(using _: BlockchainConfig))
      .expects(parentBlock, Nil, testEtherbaseAddress, *, *, *)
      .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))

    blockchainWriter.save(parentBlock, Nil, ChainWeight.totalDifficultyOnly(parentBlock.header.difficulty.value), true)

    // Start the getWork call asynchronously
    val workFuture: Future[Either[JsonRpcError, GetWorkResponse]] =
      ethMiningService.getWork(GetWorkRequest()).unsafeToFuture()

    // Handle the actor messages
    replyPTM(PendingTransactionsManager.PendingTransactionsResponse(Nil))

    ommersPool.expectMsgPF() {
      case OmmersPool.GetOmmers(hash, replyTo) if hash == parentBlock.hash.value =>
        replyTo ! OmmersPool.Ommers(Nil)
    }

    // Wait for the result
    import scala.concurrent.Await
    val response: Either[JsonRpcError, GetWorkResponse] = Await.result(workFuture, 10.seconds)

    response shouldBe Symbol("right")

  // Spec 018 B-293: the miners read the head under its generation, so mining is taken on the unified layout. With no
  // head to build on, as on this empty datadir, getWork answers as on the hash layout.
  it should "start the miner, and give work as on the hash layout, on the unified state layout" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
    import com.chipprbots.ethereum.db.components.Storages
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new EphemDataSourceComponent with LocalPruningConfigBuilder with Storages.DefaultStorages:
        override protected def statePathLive: Boolean = true

    blockchainReader.holdsStateInPlace shouldBe true
    PoWMiningTestAccess.attachCoordinator(
      mining,
      testKit.createTestProbe[PoWMiningCoordinator.CoordinatorProtocol]().ref
    )
    ethMiningService.startMiner(StartMinerRequest()).unsafeRunSync() shouldEqual Right(StartMinerResponse(true))
    // no best block on an empty datadir: no block is generated, and the answer is the hash layout's
    ethMiningService.getWork(GetWorkRequest()).unsafeRunSync() shouldBe Left(JsonRpcError.InternalError)

  /** A pending source of one fixed block that records what it is told of the miners (B-627). */
  final private class RecordingPendingSource(made: PendingBlockAndState) extends PendingSource:
    @volatile var toldActiveFor: Option[FiniteDuration] = None
    def peek(): Option[PendingBlock] = Some(made.pendingBlock)
    def pending(): Option[PendingBlockAndState] = Some(made)
    def template: IO[Either[String, PendingBlockAndState]] = IO.pure(Right(made))
    override def servesWork: Boolean = true
    override def minerActive(activeFor: FiniteDuration): Unit = toldActiveFor = Some(activeFor)
    // how often it was told the built-in miner was started, and that an etherbase was set (B-688)
    val minerStartedCount = new java.util.concurrent.atomic.AtomicInteger(0)
    val etherbaseChangedCount = new java.util.concurrent.atomic.AtomicInteger(0)
    override def minerStarted(): Unit = minerStartedCount.incrementAndGet()
    override def etherbaseChanged(): Unit = etherbaseChangedCount.incrementAndGet()

  // NOTE TestSetup uses Ethash consensus; check `consensusConfig`.
  class TestSetup(implicit system: ActorSystem) extends EphemBlockchainTestSetup with ApisBuilder:
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    // eth_submitWork checks the seal (B-621): the plumbing tests submit made-up nonces, so their seals always pass.
    // The test of the check itself uses the protocol's own validators (`realSealCheck`).
    def realSealCheck: Boolean = false
    override lazy val mining: TestMining =
      val built = buildTestMining()
      (if realSealCheck then built else built.withValidators(MockValidatorsAlwaysSucceed))
        .withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    val syncingController: TestProbe = TestProbe()
    val pendingTransactionsManager: TestProbe = TestProbe()
    val ommersPool: TestProbe = TestProbe()

    val minerActiveTimeout: FiniteDuration = 2.seconds // Short timeout for tests
    val getTransactionFromPoolTimeout: FiniteDuration = 20.seconds

    // Test constants
    val testEtherbaseAddress: Address = Address("0x1234567890123456789012345678901234567890")

    lazy val minerKey: AsymmetricCipherKeyPair = crypto.keyPairFromPrvKey(
      ByteStringUtils.string2hash("00f7500a7178548b8a4488f78477660b548c9363e16b584c21e0208b3f1e0dc61f")
    )

    lazy val restrictedGenerator = new RestrictedPoWBlockGeneratorImpl(
      evmCodeStorage = storagesInstance.storages.evmCodeStorage,
      validators = MockValidatorsAlwaysSucceed,
      blockchainReader = blockchainReader,
      miningConfig = miningConfig,
      blockPreparator = mining.blockPreparator,
      EthashDifficultyCalculator,
      minerKey
    )

    // Override jsonRpcConfig to use shorter timeout for tests
    val baseJsonRpcConfig: JsonRpcConfig = JsonRpcConfig(Config.config, available)
    val jsonRpcConfig: JsonRpcConfig = new JsonRpcConfig:
      override def apis: Seq[String] = baseJsonRpcConfig.apis
      override def accountTransactionsMaxBlocks: Int = baseJsonRpcConfig.accountTransactionsMaxBlocks
      override def minerActiveTimeout: FiniteDuration = TestSetup.this.minerActiveTimeout
      override def httpServerConfig: JsonRpcHttpServerConfig = baseJsonRpcConfig.httpServerConfig
      override def wsServerConfig: JsonRpcWsServerConfig = baseJsonRpcConfig.wsServerConfig
      override def ipcServerConfig: JsonRpcIpcServerConfig = baseJsonRpcConfig.ipcServerConfig
      override def healthConfig: JsonRpcHealthConfig = baseJsonRpcConfig.healthConfig

    override lazy val coinbaseProvider = new CoinbaseProvider(miningConfig.coinbase)

    // whether the node is syncing, as the sync controller would say it (B-649): a test sets it
    val nodeSyncing = new java.util.concurrent.atomic.AtomicBoolean(false)
    lazy val syncingProbe: SyncingProbe = new SyncingProbe(
      cats.effect.IO(
        if held then SyncProtocol.Status.Stopped("this archive waits for its operator")
        else if nodeSyncing.get then SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(1, 100), None)
        else SyncProtocol.Status.NotSyncing
      ),
      cacheFor = 0.seconds
    )

    // how long a reader of "pending" waits for a rebuilt block before it is given the last one: a test that holds a
    // rebuild shortens it
    def pendingSnapshotWait: FiniteDuration = 5.seconds

    // the node's pending block source, built as NodeBuilder.PendingSourceBuilder builds it, over the probes (B-624); no
    // topic, so that a block is built when a reader asks, not when the head moves (PoWPendingSourceSpec has the topic)
    lazy val pendingSource: PendingSource = mining.ifEthash[PendingSource](ethash =>
      new PoWPendingSource(
        blockchainReader,
        ethash,
        ommersPool.ref.toTyped[OmmersPool.Command],
        pendingTransactionsManager.ref.toTyped[PendingTransactionsManager.Command],
        getTransactionFromPoolTimeout,
        coinbaseProvider,
        system,
        blockchainConfig,
        runtime,
        syncing = syncingProbe,
        snapshotWait = pendingSnapshotWait
      )
    )(PendingSource.Unavailable)

    // the clock of the log of a refusal for want of an etherbase
    @volatile var clock: Long = 0L

    // how many blocks the service counted as mined (B-639)
    val minedCount = new java.util.concurrent.atomic.AtomicInteger(0)

    // the node's fence (spec 023 S5b-2): a test raises it
    val fence: FenceSignal = new FenceSignal

    // whether the node is an archive that waits for its operator (B-1149)
    @volatile var held: Boolean = false

    lazy val ethMiningService = new EthMiningService(
      blockchainReader,
      mining,
      jsonRpcConfig,
      syncingController.ref,
      this,
      coinbaseProvider,
      pendingSource,
      syncingProbe,
      () => clock,
      () => (minedCount.incrementAndGet(): Unit),
      fence = fence,
      held = () => held
    )

    // a reader of the `pending` tag on the same source as eth_getWork: they are asked for the one block (B-624)
    lazy val ethBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, pendingSource = pendingSource)

    def replyPTM(response: PendingTransactionsManager.PendingTransactionsResponse): Unit =
      pendingTransactionsManager.expectMsgPF() { case req: PendingTransactionsManager.GetPendingTransactionsReq =>
        req.replyTo ! response
      }

    val difficulty = 131072
    val parentBlock: Block = Block(
      header = BlockHeader(
        parentHash = BlockHash(ByteString.empty),
        ommersHash = BlockHash(ByteString.empty),
        beneficiary = ByteString.empty,
        stateRoot = TrieRoot(ByteString(MerklePatriciaTrie.EmptyRootHash)),
        transactionsRoot = TrieRoot(ByteString.empty),
        receiptsRoot = TrieRoot(ByteString.empty),
        logsBloom = BloomFilter(ByteString.empty),
        difficulty = Difficulty(difficulty),
        number = BlockNumber(0),
        gasLimit = GasAmount(16733003),
        gasUsed = GasAmount.Zero,
        unixTimestamp = Timestamp(1494604900),
        extraData = ByteString.empty,
        mixHash = BlockHash(ByteString.empty),
        nonce = ByteString.empty
      ),
      body = BlockBody.empty
    )
    val block: Block = Block(
      header = BlockHeader(
        parentHash = parentBlock.header.hash,
        ommersHash =
          BlockHash(ByteString(Hex.decode("1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347"))),
        beneficiary = ByteString(Hex.decode("000000000000000000000000000000000000002a")),
        stateRoot =
          TrieRoot(ByteString(Hex.decode("2627314387b135a548040d3ca99dbf308265a3f9bd9246bee3e34d12ea9ff0dc"))),
        transactionsRoot =
          TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
        receiptsRoot =
          TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
        logsBloom = BloomFilter(ByteString(Hex.decode("00" * 256))),
        difficulty = Difficulty(difficulty),
        number = BlockNumber(1),
        gasLimit = GasAmount(16733003),
        gasUsed = GasAmount.Zero,
        unixTimestamp = Timestamp(1494604913),
        extraData = ByteString(Hex.decode("6d696e6564207769746820657463207363616c61")),
        mixHash = BlockHash(ByteString.empty),
        nonce = ByteString.empty
      ),
      body = BlockBody.empty
    )
    val seedHash: ByteString = ByteString(Hex.decode("00" * 32))
    val powHash: ByteString = ByteString(kec256(getEncodedWithoutNonce(block.header)))
    // 2^256 / 131072 = 2^239: 0x80 followed by 29 zero bytes, left-padded to 32 as core-geth's BytesToHash (B-623)
    val target: ByteString = ByteString(Hex.decode("000080" + "00" * 29))

    val fakeWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      StateStorage.getReadOnlyStorage(EphemDataSource()),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
