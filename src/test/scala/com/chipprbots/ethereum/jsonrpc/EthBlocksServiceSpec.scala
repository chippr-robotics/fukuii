package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalactic.TypeCheckedTripleEquals
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.NormalPatience
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pruning.BasicPruning
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

class EthBlocksServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with OptionValues
    with MockFactory
    with NormalPatience
    with TypeCheckedTripleEquals:

  implicit val runtime: IORuntime = IORuntime.global

  "EthBlocksService" should "answer eth_blockNumber with the latest block number" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val bestBlockNumber = 10
    blockchainWriter.saveBestKnownBlocks(BlockHash(ByteString.empty), bestBlockNumber)

    val response: BestBlockNumberResponse =
      ethBlocksService.bestBlockNumber(BestBlockNumberRequest()).unsafeRunSync().toOption.get
    response.bestBlockNumber shouldEqual bestBlockNumber

  it should "answer eth_getBlockTransactionCountByHash with None when the requested block isn't taggedAs (UnitTest, RPCTest) in the blockchain" in new TestSetup:
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe None

  it should "answer eth_getBlockTransactionCountByHash with the block has no tx when the requested block is taggedAs (UnitTest, RPCTest) in the blockchain and has no tx" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest.copy(body = BlockBody(Nil, Nil))).commit()
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe Some(0)

  it should "answer eth_getBlockTransactionCountByHash correctly when the requested block is taggedAs (UnitTest, RPCTest) in the blockchain and has some tx" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe Some(blockToRequest.body.transactionList.size)

  it should "answer eth_getBlockByHash with None when the requested block isn't taggedAs (UnitTest, RPCTest) in the blockchain" in new TestSetup:
    val request: BlockByBlockHashRequest = BlockByBlockHashRequest(blockToRequestHash, fullTxs = true)
    val response: BlockByBlockHashResponse = ethBlocksService.getByBlockHash(request).unsafeRunSync().toOption.get
    response.blockResponse shouldBe None

  it should "answer eth_getBlockByHash with the block response correctly when it's chain weight is taggedAs (UnitTest, RPCTest) in blockchain" in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()

    val request: BlockByBlockHashRequest = BlockByBlockHashRequest(blockToRequestHash, fullTxs = true)
    val response: BlockByBlockHashResponse = ethBlocksService.getByBlockHash(request).unsafeRunSync().toOption.get

    val stxResponses: Seq[TransactionResponse] = blockToRequest.body.transactionList.zipWithIndex.map {
      case (stx, txIndex) =>
        TransactionResponse(stx, Some(blockToRequest.header), Some(txIndex))
    }

    response.blockResponse shouldBe Some(
      BlockResponse(blockToRequest, fullTxs = true, weight = Some(blockWeight))
    )
    response.blockResponse.get.totalDifficulty shouldBe Some(blockWeight.totalDifficulty.value)
    response.blockResponse.get.transactions.toOption shouldBe Some(stxResponses)

  it should "answer eth_getBlockByHash with the block response correctly when it's chain weight is not taggedAs (UnitTest, RPCTest) in blockchain" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val request: BlockByBlockHashRequest = BlockByBlockHashRequest(blockToRequestHash, fullTxs = true)
    val response: BlockByBlockHashResponse = ethBlocksService.getByBlockHash(request).unsafeRunSync().toOption.get

    val stxResponses: Seq[TransactionResponse] = blockToRequest.body.transactionList.zipWithIndex.map {
      case (stx, txIndex) =>
        TransactionResponse(stx, Some(blockToRequest.header), Some(txIndex))
    }

    response.blockResponse shouldBe Some(BlockResponse(blockToRequest, fullTxs = true))
    response.blockResponse.get.totalDifficulty shouldBe None
    response.blockResponse.get.transactions.toOption shouldBe Some(stxResponses)

  it should "answer eth_getBlockByHash with the block response correctly when the txs should be hashed" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()

    val request: BlockByBlockHashRequest = BlockByBlockHashRequest(blockToRequestHash, fullTxs = true)
    val response: BlockByBlockHashResponse =
      ethBlocksService.getByBlockHash(request.copy(fullTxs = false)).unsafeRunSync().toOption.get

    response.blockResponse shouldBe Some(
      BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight))
    )
    response.blockResponse.get.totalDifficulty shouldBe Some(blockWeight.totalDifficulty.value)
    response.blockResponse.get.transactions.left.toOption shouldBe Some(blockToRequest.body.transactionList.map(_.hash))

  it should "answer eth_getBlockByNumber with the correct block when the pending block is requested" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    override def pendingSource: PendingSource =
      FixedPendingSource(PendingBlockAndState(PendingBlock(blockToRequest, Nil), fakeWorld))

    val request: BlockByNumberRequest = BlockByNumberRequest(BlockParam.Pending, fullTxs = true)
    val response: BlockByNumberResponse = ethBlocksService.getBlockByNumber(request).unsafeRunSync().toOption.get

    response.blockResponse.isDefined should be(true)
    val blockResponse = response.blockResponse.get

    blockResponse.hash shouldBe None
    blockResponse.nonce shouldBe None
    blockResponse.miner shouldBe None
    blockResponse.number shouldBe blockToRequest.header.number.value

  // B-624, geth `BlockByNumber`: with no pending block "pending" is null, never the latest block (D-4 of spec 031
  // Phase 0: it was the head, one block behind what a pool mines on)
  it should "answer eth_getBlockByNumber with null when the pending block is requested and there is none, not the latest block" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.header.number.value)

    val request: BlockByNumberRequest = BlockByNumberRequest(BlockParam.Pending, fullTxs = true)
    ethBlocksService.getBlockByNumber(request).unsafeRunSync() shouldEqual Right(BlockByNumberResponse(None))
    // the latest block is there, and is what "latest" answers
    ethBlocksService
      .getBlockByNumber(BlockByNumberRequest(BlockParam.Latest, fullTxs = true))
      .unsafeRunSync()
      .toOption
      .get
      .blockResponse
      .get
      .hash
      .get shouldEqual blockToRequest.header.hash

  it should "answer eth_getHeaderByNumber with null, and the block-content methods with no block, for pending when there is none" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.header.number.value)

    ethBlocksService
      .getHeaderByNumber(HeaderByNumberRequest(BlockParam.Pending))
      .unsafeRunSync() shouldEqual Right(HeaderByNumberResponse(None))
    // the methods that need the block itself have no block to count: geth's -32000 for the state it cannot give
    ethBlocksService
      .getBlockTransactionCountByNumber(GetBlockTransactionCountByNumberRequest(BlockParam.Pending))
      .unsafeRunSync() shouldEqual Left(ResolveBlock.PendingNotAvailable)
    // eth_feeHistory ends at the head: "pending" is no block of its history
    ethBlocksService
      .feeHistory(FeeHistoryRequest(1, BlockParam.Pending, None))
      .unsafeRunSync()
      .map(_.oldestBlock) shouldEqual Right(blockToRequest.header.number.value)

  // B-651, core-geth `setAsPending`: the pending header is marshalled as the pending block is, its hash, nonce and miner
  // nulled and the rest kept; it is null only when there is no pending block at all
  it should "answer eth_getHeaderByNumber for pending with the pending header, its hash, nonce and miner null (B-651)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    override def pendingSource: PendingSource =
      FixedPendingSource(PendingBlockAndState(PendingBlock(blockToRequest, Nil), fakeWorld))

    val response: HeaderByNumberResponse =
      ethBlocksService.getHeaderByNumber(HeaderByNumberRequest(BlockParam.Pending)).unsafeRunSync().toOption.get
    val header: BaseBlockResponse = response.headerResponse.getOrElse(fail("no pending header"))
    header.hash shouldBe None
    header.nonce shouldBe None
    header.miner shouldBe None
    header.number shouldBe blockToRequest.header.number.value

    // as the JSON object: the three are null, not left out, and the rest is the header's, with no member of a body
    val json: org.json4s.JValue = EthBlocksJsonMethodsImplicits.eth_getHeaderByNumber.encodeJson(response)
    val encoded: Map[String, org.json4s.JValue] = json match
      case org.json4s.JsonAST.JObject(fields) => fields.toMap
      case other                              => fail(s"not an object: $other")
    encoded("hash") shouldBe org.json4s.JsonAST.JNull
    encoded("nonce") shouldBe org.json4s.JsonAST.JNull
    encoded("miner") shouldBe org.json4s.JsonAST.JNull
    encoded("number") shouldBe org.json4s.JsonAST.JString("0x" + blockToRequest.header.number.value.toString(16))
    encoded.keySet.intersect(Set("size", "transactions", "uncles", "withdrawals", "totalDifficulty")) shouldBe empty

  it should "answer eth_getBlockByNumber with None when the requested block isn't taggedAs (UnitTest, RPCTest) in the blockchain" in new TestSetup:
    val request: BlockByNumberRequest =
      BlockByNumberRequest(BlockParam.WithNumber(blockToRequestNumber), fullTxs = true)
    val response: BlockByNumberResponse = ethBlocksService.getBlockByNumber(request).unsafeRunSync().toOption.get
    response.blockResponse shouldBe None

  it should "answer eth_getBlockByNumber with the block response correctly when it's chain weight is taggedAs (UnitTest, RPCTest) in blockchain" in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: BlockByNumberRequest =
      BlockByNumberRequest(BlockParam.WithNumber(blockToRequestNumber), fullTxs = true)
    val response: BlockByNumberResponse = ethBlocksService.getBlockByNumber(request).unsafeRunSync().toOption.get

    val stxResponses: Seq[TransactionResponse] = blockToRequest.body.transactionList.zipWithIndex.map {
      case (stx, txIndex) =>
        TransactionResponse(stx, Some(blockToRequest.header), Some(txIndex))
    }

    response.blockResponse shouldBe Some(
      BlockResponse(blockToRequest, fullTxs = true, weight = Some(blockWeight))
    )
    response.blockResponse.get.totalDifficulty shouldBe Some(blockWeight.totalDifficulty.value)
    response.blockResponse.get.transactions.toOption shouldBe Some(stxResponses)

  it should "answer eth_getBlockByNumber with the block response correctly when it's chain weight is not taggedAs (UnitTest, RPCTest) in blockchain" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: BlockByNumberRequest =
      BlockByNumberRequest(BlockParam.WithNumber(blockToRequestNumber), fullTxs = true)
    val response: BlockByNumberResponse = ethBlocksService.getBlockByNumber(request).unsafeRunSync().toOption.get

    val stxResponses: Seq[TransactionResponse] = blockToRequest.body.transactionList.zipWithIndex.map {
      case (stx, txIndex) =>
        TransactionResponse(stx, Some(blockToRequest.header), Some(txIndex))
    }

    response.blockResponse shouldBe Some(BlockResponse(blockToRequest, fullTxs = true))
    response.blockResponse.get.totalDifficulty shouldBe None
    response.blockResponse.get.transactions.toOption shouldBe Some(stxResponses)

  it should "answer eth_getBlockByNumber with the block response correctly when the txs should be hashed" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: BlockByNumberRequest =
      BlockByNumberRequest(BlockParam.WithNumber(blockToRequestNumber), fullTxs = true)
    val response: BlockByNumberResponse =
      ethBlocksService.getBlockByNumber(request.copy(fullTxs = false)).unsafeRunSync().toOption.get

    response.blockResponse shouldBe Some(
      BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight))
    )
    response.blockResponse.get.totalDifficulty shouldBe Some(blockWeight.totalDifficulty.value)
    response.blockResponse.get.transactions.left.toOption shouldBe Some(blockToRequest.body.transactionList.map(_.hash))

  it should "get transaction count by block number" taggedAs (UnitTest, RPCTest) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[GetBlockTransactionCountByNumberResponse] =
      ethBlocksService.getBlockTransactionCountByNumber(
        GetBlockTransactionCountByNumberRequest(BlockParam.WithNumber(blockToRequest.header.number.value))
      )

    response.unsafeRunSync() shouldEqual Right(
      GetBlockTransactionCountByNumberResponse(blockToRequest.body.transactionList.size)
    )

  it should "get transaction count by latest block number" taggedAs (UnitTest, RPCTest) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.header.number.value)

    val response: ServiceResponse[GetBlockTransactionCountByNumberResponse] =
      ethBlocksService.getBlockTransactionCountByNumber(GetBlockTransactionCountByNumberRequest(BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(
      GetBlockTransactionCountByNumberResponse(blockToRequest.body.transactionList.size)
    )

  it should "answer eth_getUncleByBlockHashAndIndex with None when the requested block isn't taggedAs (UnitTest, RPCTest) in the blockchain" in new TestSetup:
    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response: UncleByBlockHashAndIndexResponse =
      ethBlocksService.getUncleByBlockHashAndIndex(request).unsafeRunSync().toOption.get
    response.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockHashAndIndex with None when there's no uncle" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response: UncleByBlockHashAndIndexResponse =
      ethBlocksService.getUncleByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockHashAndIndex with None when there's no uncle taggedAs (UnitTest, RPCTest) in the requested index" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequestWithUncles).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response1: UncleByBlockHashAndIndexResponse =
      ethBlocksService
        .getUncleByBlockHashAndIndex(request.copy(uncleIndex = 1))
        .unsafeRunSync()
        .toOption
        .get
    val response2: UncleByBlockHashAndIndexResponse =
      ethBlocksService
        .getUncleByBlockHashAndIndex(request.copy(uncleIndex = -1))
        .unsafeRunSync()
        .toOption
        .get

    response1.uncleBlockResponse shouldBe None
    response2.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockHashAndIndex correctly when the requested index has one but there's no chain weight for it" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequestWithUncles).commit()

    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response: UncleByBlockHashAndIndexResponse =
      ethBlocksService.getUncleByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe Some(BlockResponse(uncle, None, pendingBlock = false))
    response.uncleBlockResponse.get.totalDifficulty shouldBe None
    response.uncleBlockResponse.get.transactions shouldBe Left(Nil)
    response.uncleBlockResponse.get.uncles shouldBe Nil

  it should "anwer eth_getUncleByBlockHashAndIndex correctly when the requested index has one and there's chain weight for it" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequestWithUncles)
      .and(blockchainWriter.storeChainWeight(uncle.hash, uncleWeight))
      .commit()

    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response: UncleByBlockHashAndIndexResponse =
      ethBlocksService.getUncleByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe Some(BlockResponse(uncle, Some(uncleWeight), pendingBlock = false))
    response.uncleBlockResponse.get.totalDifficulty shouldBe Some(uncleWeight.totalDifficulty.value)
    response.uncleBlockResponse.get.transactions shouldBe Left(Nil)
    response.uncleBlockResponse.get.uncles shouldBe Nil

  it should "answer eth_getUncleByBlockNumberAndIndex with None when the requested block isn't taggedAs (UnitTest, RPCTest) in the blockchain" in new TestSetup:
    val uncleIndexToRequest = 0
    val request: UncleByBlockNumberAndIndexRequest =
      UncleByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequestNumber), uncleIndexToRequest)
    val response: UncleByBlockNumberAndIndexResponse =
      ethBlocksService.getUncleByBlockNumberAndIndex(request).unsafeRunSync().toOption.get
    response.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockNumberAndIndex with None when there's no uncle" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    blockchainWriter.storeBlock(blockToRequest).commit()

    val uncleIndexToRequest = 0
    val request: UncleByBlockNumberAndIndexRequest =
      UncleByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequestNumber), uncleIndexToRequest)
    val response: UncleByBlockNumberAndIndexResponse =
      ethBlocksService.getUncleByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockNumberAndIndex with None when there's no uncle taggedAs (UnitTest, RPCTest) in the requested index" in new TestSetup:

    blockchainWriter.storeBlock(blockToRequestWithUncles).commit()

    val uncleIndexToRequest = 0
    val request: UncleByBlockNumberAndIndexRequest =
      UncleByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequestNumber), uncleIndexToRequest)
    val response1: UncleByBlockNumberAndIndexResponse =
      ethBlocksService
        .getUncleByBlockNumberAndIndex(request.copy(uncleIndex = 1))
        .unsafeRunSync()
        .toOption
        .get
    val response2: UncleByBlockNumberAndIndexResponse =
      ethBlocksService
        .getUncleByBlockNumberAndIndex(request.copy(uncleIndex = -1))
        .unsafeRunSync()
        .toOption
        .get

    response1.uncleBlockResponse shouldBe None
    response2.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockNumberAndIndex correctly when the requested index has one but there's no chain weight for it" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequestWithUncles).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

    val uncleIndexToRequest = 0
    val request: UncleByBlockNumberAndIndexRequest =
      UncleByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequestNumber), uncleIndexToRequest)
    val response: UncleByBlockNumberAndIndexResponse =
      ethBlocksService.getUncleByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe Some(BlockResponse(uncle, None, pendingBlock = false))
    response.uncleBlockResponse.get.totalDifficulty shouldBe None
    response.uncleBlockResponse.get.transactions shouldBe Left(Nil)
    response.uncleBlockResponse.get.uncles shouldBe Nil

  it should "answer eth_getUncleByBlockNumberAndIndex correctly when the requested index has one and there's chain weight for it" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequestWithUncles)
      .and(blockchainWriter.storeChainWeight(uncle.hash, uncleWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

    val uncleIndexToRequest = 0
    val request: UncleByBlockNumberAndIndexRequest =
      UncleByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequestNumber), uncleIndexToRequest)
    val response: UncleByBlockNumberAndIndexResponse =
      ethBlocksService.getUncleByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe Some(BlockResponse(uncle, Some(uncleWeight), pendingBlock = false))
    response.uncleBlockResponse.get.totalDifficulty shouldBe Some(uncleWeight.totalDifficulty.value)
    response.uncleBlockResponse.get.transactions shouldBe Left(Nil)
    response.uncleBlockResponse.get.uncles shouldBe Nil

  it should "get uncle count by block number" taggedAs (UnitTest, RPCTest) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[GetUncleCountByBlockNumberResponse] =
      ethBlocksService.getUncleCountByBlockNumber(GetUncleCountByBlockNumberRequest(BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(
      GetUncleCountByBlockNumberResponse(blockToRequest.body.uncleNodesList.size)
    )

  it should "get uncle count by block hash" taggedAs (UnitTest, RPCTest) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val response: ServiceResponse[GetUncleCountByBlockHashResponse] =
      ethBlocksService.getUncleCountByBlockHash(GetUncleCountByBlockHashRequest(blockToRequest.header.hash.value))

    response.unsafeRunSync() shouldEqual Right(
      GetUncleCountByBlockHashResponse(blockToRequest.body.uncleNodesList.size)
    )

  it should "eth_baseFee return 0 when the next block is pre-Olympia" taggedAs (UnitTest, RPCTest) in new TestSetup:
    // The "test" network config used in this build has no olympia-block-number set (defaults to
    // Long.MaxValue) — EIP-1559 base fees haven't activated, so the honest answer is 0, not the
    // fabricated 1-gwei InitialBaseFee floor that BaseFeeCalculator.calcBaseFee alone would return.
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[BaseFeeResponse] = ethBlocksService.baseFee(BaseFeeRequest())
    response.unsafeRunSync() shouldEqual Right(BaseFeeResponse(BigInt(0)))

  it should "eth_baseFee delegate to BaseFeeCalculator.calcBaseFee once Olympia is activated" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val olympiaConfig: BlockchainConfig =
      Config.blockchains.blockchainConfig.withUpdatedForkBlocks(_.copy(olympiaBlockNumber = 0))

    val gatedEthBlocksService: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, blockchainConfig = olympiaConfig)

    val expected: BigInt = BaseFeeCalculator.calcBaseFee(blockToRequest.header, olympiaConfig)

    val response: ServiceResponse[BaseFeeResponse] = gatedEthBlocksService.baseFee(BaseFeeRequest())
    response.unsafeRunSync() shouldEqual Right(BaseFeeResponse(expected))

  it should "eth_capabilities report full retention for every resource under archive pruning" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[CapabilitiesResponse] = ethBlocksService.capabilities(CapabilitiesRequest())
    val result: CapabilitiesResponse = response.unsafeRunSync().toOption.value

    val fullyRetained: CapabilitiesResource =
      CapabilitiesResource(disabled = false, oldestBlock = BigInt(0), deleteStrategy = None)
    result.headNumber shouldEqual blockToRequest.number.value
    result.headHash shouldEqual blockToRequest.hash.value
    result.state shouldEqual fullyRetained
    result.stateproofs shouldEqual fullyRetained
    result.tx shouldEqual fullyRetained
    result.logs shouldEqual fullyRetained
    result.receipts shouldEqual fullyRetained
    result.blocks shouldEqual fullyRetained

  it should "eth_capabilities report a sliding window for state/stateproofs under basic pruning but full retention for tx/logs/receipts/blocks" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val history = 5
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val prunedEthBlocksService: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, pruningMode = BasicPruning(history))

    val response: ServiceResponse[CapabilitiesResponse] = prunedEthBlocksService.capabilities(CapabilitiesRequest())
    val result: CapabilitiesResponse = response.unsafeRunSync().toOption.value

    val expectedOldestBlock: BigInt = blockToRequest.number.value - history
    result.state shouldEqual CapabilitiesResource(
      disabled = false,
      oldestBlock = expectedOldestBlock,
      deleteStrategy = Some(BigInt(history))
    )
    result.stateproofs shouldEqual result.state

    val fullyRetained: CapabilitiesResource =
      CapabilitiesResource(disabled = false, oldestBlock = BigInt(0), deleteStrategy = None)
    result.tx shouldEqual fullyRetained
    result.logs shouldEqual fullyRetained
    result.receipts shouldEqual fullyRetained
    result.blocks shouldEqual fullyRetained

  it should "compute eth_feeHistory rewards as gas-weighted percentiles of effective tips" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // hive rpc-compat fee-history vector: one tx with a 1 wei tip, percentiles [95, 99]
    EthBlocksService.percentileRewards(Seq((BigInt(1), BigInt(21000))), BigInt(21000), Seq(95.0, 99.0)) shouldBe
      Seq(BigInt(1), BigInt(1))

    // tips are sorted ascending and picked by cumulative gas
    val txs = Seq((BigInt(5), BigInt(100)), (BigInt(1), BigInt(100)), (BigInt(3), BigInt(100)))
    EthBlocksService.percentileRewards(txs, BigInt(300), Seq(0.0, 50.0, 95.0, 100.0)) shouldBe
      Seq(BigInt(1), BigInt(3), BigInt(5), BigInt(5))

    // a large tx dominates the upper percentiles
    val skewed = Seq((BigInt(1), BigInt(10)), (BigInt(9), BigInt(990)))
    EthBlocksService.percentileRewards(skewed, BigInt(1000), Seq(1.0, 2.0)) shouldBe Seq(BigInt(1), BigInt(9))

    // an empty block yields zeros, one per percentile
    EthBlocksService.percentileRewards(Seq.empty, BigInt(0), Seq(25.0, 75.0)) shouldBe Seq(BigInt(0), BigInt(0))
  }

  class TestSetup() extends EphemBlockchainTestSetup:
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    val appStateStorage: AppStateStorage = mock[AppStateStorage]

    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    // no pending block, unless a test overrides it (B-624)
    def pendingSource: PendingSource = PendingSource.Unavailable

    lazy val ethBlocksService = new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      pendingSource = pendingSource
    )

    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val blockToRequestNumber = blockToRequest.header.number.value
    val blockToRequestHash = blockToRequest.header.hash.value
    val blockWeight: ChainWeight = ChainWeight.totalDifficultyOnly(blockToRequest.header.difficulty.value)

    val uncle = Fixtures.Blocks.DaoForkBlock.header
    val uncleWeight: ChainWeight = ChainWeight.totalDifficultyOnly(uncle.difficulty.value)
    val blockToRequestWithUncles: Block = blockToRequest.copy(body = BlockBody(Nil, Seq(uncle)))

    val fakeWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
