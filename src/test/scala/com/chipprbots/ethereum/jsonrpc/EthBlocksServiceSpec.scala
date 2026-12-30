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
import com.chipprbots.ethereum.blockchain.sync.EveryStateReadable
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pruning.BasicPruning
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyReceipt
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NetworkType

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
    bestBlockIs(BlockHash(ByteString.empty), bestBlockNumber)

    val response: BestBlockNumberResponse =
      ethBlocksService.bestBlockNumber(BestBlockNumberRequest()).unsafeRunSync().toOption.get
    response.bestBlockNumber shouldEqual bestBlockNumber

  it should "answer eth_getBlockTransactionCountByHash with None when the requested block isn't in the blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe None

  it should "answer eth_getBlockTransactionCountByHash with the block has no tx when the requested block is in the blockchain and has no tx" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest.copy(body = BlockBody(Nil, Nil))).commit()
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe Some(0)

  it should "answer eth_getBlockTransactionCountByHash correctly when the requested block is in the blockchain and has some tx" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    val request: TxCountByBlockHashRequest = TxCountByBlockHashRequest(blockToRequestHash)
    val response: TxCountByBlockHashResponse =
      ethBlocksService.getBlockTransactionCountByHash(request).unsafeRunSync().toOption.get
    response.txsQuantity shouldBe Some(blockToRequest.body.transactionList.size)

  it should "answer eth_getBlockByHash with None when the requested block isn't in the blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val request: BlockByBlockHashRequest = BlockByBlockHashRequest(blockToRequestHash, fullTxs = true)
    val response: BlockByBlockHashResponse = ethBlocksService.getByBlockHash(request).unsafeRunSync().toOption.get
    response.blockResponse shouldBe None

  it should "answer eth_getBlockByHash with the block response correctly when it's chain weight is in blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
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

  it should "answer eth_getBlockByHash with the block response correctly when it's chain weight is not in blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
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

  /** Frame transactions (distinct nonces, so distinct hashes) and a receipt per case: the status each should read. */
  private def frameStatusCases: Seq[(SignedTransaction, FrameTxReceipt, Int)] =
    val frame = Frame(Frame.ModeSender, 0, None, 50_000, 0, 0, ByteString.empty)
    val cases: Seq[(Seq[Int], Int)] = Seq(
      (Seq(FrameReceipt.Success, FrameReceipt.Success), 1), // all success
      (Seq(FrameReceipt.Success, FrameReceipt.Failure), 0), // one failed frame
      (Seq(FrameReceipt.Success, FrameReceipt.Skipped), 0), // one skipped frame
      (Seq.empty, 1) // no frames: go-ethereum's FrameTxStatus finds no failure
    )
    cases.zipWithIndex.map { case ((statuses, expected), i) =>
      val tx = SignedTransaction(
        FrameTransaction(
          1,
          Vector.empty,
          BigInt(i),
          Address(0xaa),
          Vector.fill(statuses.size)(frame),
          1_000_000,
          3,
          Nil
        )
      )
      val receipt = FrameTxReceipt(
        BigInt(21_000 * (i + 1)),
        Address(0xee),
        statuses.map(FrameReceipt(_, 21_000, 0, Nil)).toVector
      )
      (tx, receipt, expected)
    }

  it should "answer eth_getBlockReceipts for frame transactions with status 1 only if every frame succeeded (B-877)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val cases = frameStatusCases
    val block: Block = Block(blockToRequest.header, BlockBody(cases.map(_._1), Nil))
    blockchainWriter.storeBlock(block).commit()
    blockchainWriter.storeReceipts(block.header.hash, cases.map(_._2)).commit()
    bestBlockIs(block.hash, block.number.value)

    val receipts: Seq[TransactionReceiptResponse] = ethBlocksService
      .getBlockReceipts(GetBlockReceiptsRequest(BlockParam.Latest))
      .unsafeRunSync()
      .toOption
      .get
      .receipts
      .get
    receipts.map(_.status) shouldBe cases.map(c => Some(BigInt(c._3)))
    // the frame statuses themselves are untouched
    receipts.map(_.frameReceipts.map(_.map(_.status.toInt))) shouldBe
      cases.map(c => Some(c._2.frames.map(_.status)))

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
    bestBlockIs(blockToRequest.hash, blockToRequest.header.number.value)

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
    bestBlockIs(blockToRequest.hash, blockToRequest.header.number.value)

    ethBlocksService
      .getHeaderByNumber(HeaderByNumberRequest(BlockParam.Pending))
      .unsafeRunSync() shouldEqual Right(HeaderByNumberResponse(None))
    // the methods that need the block itself have no block to count: geth's -32000 for the state it cannot give
    ethBlocksService
      .getBlockTransactionCountByNumber(GetBlockTransactionCountByNumberRequest(BlockParam.Pending))
      .unsafeRunSync() shouldEqual Left(ResolveBlock.PendingNotAvailable)
    // eth_feeHistory with no pending block ends at the head with one block fewer, as core-geth's `resolveBlockRange`
    // does (B-645): of two blocks asked for, the head; of one, none, which is oldest block 0 and nothing else
    ethBlocksService
      .feeHistory(FeeHistoryRequest(2, BlockParam.Pending, None))
      .unsafeRunSync()
      .map(_.oldestBlock) shouldEqual Right(blockToRequest.header.number.value)
    ethBlocksService
      .feeHistory(FeeHistoryRequest(1, BlockParam.Pending, None))
      .unsafeRunSync() shouldEqual Right(FeeHistoryResponse.Empty)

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

  it should "answer eth_getBlockByNumber with None when the requested block isn't in the blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val request: BlockByNumberRequest =
      BlockByNumberRequest(BlockParam.WithNumber(blockToRequestNumber), fullTxs = true)
    val response: BlockByNumberResponse = ethBlocksService.getBlockByNumber(request).unsafeRunSync().toOption.get
    response.blockResponse shouldBe None

  it should "answer eth_getBlockByNumber with the block response correctly when it's chain weight is in blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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

  it should "answer eth_getBlockByNumber with the block response correctly when it's chain weight is not in blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[GetBlockTransactionCountByNumberResponse] =
      ethBlocksService.getBlockTransactionCountByNumber(
        GetBlockTransactionCountByNumberRequest(BlockParam.WithNumber(blockToRequest.header.number.value))
      )

    response.unsafeRunSync() shouldEqual Right(
      GetBlockTransactionCountByNumberResponse(blockToRequest.body.transactionList.size)
    )

  it should "get transaction count by latest block number" taggedAs (UnitTest, RPCTest) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.header.number.value)

    val response: ServiceResponse[GetBlockTransactionCountByNumberResponse] =
      ethBlocksService.getBlockTransactionCountByNumber(GetBlockTransactionCountByNumberRequest(BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(
      GetBlockTransactionCountByNumberResponse(blockToRequest.body.transactionList.size)
    )

  it should "answer eth_getUncleByBlockHashAndIndex with None when the requested block isn't in the blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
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
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val uncleIndexToRequest = 0
    val request: UncleByBlockHashAndIndexRequest =
      UncleByBlockHashAndIndexRequest(blockToRequestHash, uncleIndexToRequest)
    val response: UncleByBlockHashAndIndexResponse =
      ethBlocksService.getUncleByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    response.uncleBlockResponse shouldBe None

  it should "answer eth_getUncleByBlockHashAndIndex with None when there's no uncle in the requested index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequestWithUncles).commit()
    bestBlockIs(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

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

  it should "answer eth_getUncleByBlockNumberAndIndex with None when the requested block isn't in the blockchain" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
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

  it should "answer eth_getUncleByBlockNumberAndIndex with None when there's no uncle in the requested index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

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
    bestBlockIs(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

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
    bestBlockIs(blockToRequestWithUncles.hash, blockToRequestWithUncles.number.value)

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
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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

  it should "eth_baseFee return 0 when the next block is before the fee market" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // The "test" network config used in this build schedules no Olympia Zero — EIP-1559 base fees haven't activated, so the honest answer is 0, not the
    // fabricated 1-gwei InitialBaseFee floor that BaseFeeCalculator.calcBaseFee alone would return.
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val response: ServiceResponse[BaseFeeResponse] = ethBlocksService.baseFee(BaseFeeRequest())
    response.unsafeRunSync() shouldEqual Right(BaseFeeResponse(BigInt(0)))

  it should "eth_baseFee delegate to BaseFeeCalculator.calcBaseFee once the fee market is active (ETH London)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val londonConfig: BlockchainConfig =
      Config.blockchains.blockchainConfig
        .copy(networkType = NetworkType.ETH)
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))

    val gatedEthBlocksService: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, blockchainConfig = londonConfig)

    val expected: BigInt = BaseFeeCalculator.calcBaseFee(blockToRequest.header, londonConfig)

    val response: ServiceResponse[BaseFeeResponse] = gatedEthBlocksService.baseFee(BaseFeeRequest())
    response.unsafeRunSync() shouldEqual Right(BaseFeeResponse(expected))

  it should "eth_capabilities report full retention for every resource under archive pruning" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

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

  // Spec 040: where the state store says what it serves, `oldestBlock` of state and stateproofs is that, and not a
  // figure derived from the pruning mode. Only those two resources move.
  it should "eth_capabilities report the block an archive's state history begins at, not 0" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
    val begins: BigInt = blockToRequest.number.value - 1

    val service: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, stateFloor = () => StateFloor.From(begins))
    val result: CapabilitiesResponse = service.capabilities(CapabilitiesRequest()).unsafeRunSync().toOption.value

    result.state shouldEqual CapabilitiesResource(disabled = false, oldestBlock = begins, deleteStrategy = None)
    result.stateproofs shouldEqual result.state
    val fullyRetained: CapabilitiesResource =
      CapabilitiesResource(disabled = false, oldestBlock = BigInt(0), deleteStrategy = None)
    Seq(result.tx, result.logs, result.receipts, result.blocks).foreach(_ shouldEqual fullyRetained)

  it should "eth_capabilities report under basic pruning the least that is kept, or less where the records end" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val history = 5
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
    val head: BigInt = blockToRequest.number.value

    def stateWith(reached: BigInt): CapabilitiesResource =
      new EthBlocksService(
        blockchain,
        blockchainReader,
        mining,
        blockQueue,
        pruningMode = BasicPruning(history),
        stateFloor = () => StateFloor.From(reached)
      ).capabilities(CapabilitiesRequest()).unsafeRunSync().toOption.value.state

    // the records end before the window does (after a sync): what they reach is reported, not head - history
    stateWith(head - 2) shouldEqual
      CapabilitiesResource(disabled = false, oldestBlock = head - 2, deleteStrategy = Some(BigInt(history)))
    // they lead further back than the window: the node commits to the window, and reports no more than it
    stateWith(head - 2 * history) shouldEqual
      CapabilitiesResource(disabled = false, oldestBlock = head - history, deleteStrategy = Some(BigInt(history)))

  // A best-block pointer that lags the state: nothing below the reported block is served, so it is reported as it is.
  it should "eth_capabilities report a state that begins above the head as it is" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
    val head: BigInt = blockToRequest.number.value

    val service: EthBlocksService =
      new EthBlocksService(
        blockchain,
        blockchainReader,
        mining,
        blockQueue,
        stateFloor = () => StateFloor.From(head + 7)
      )
    val result: CapabilitiesResponse = service.capabilities(CapabilitiesRequest()).unsafeRunSync().toOption.value
    result.state.oldestBlock shouldEqual head + 7

  // B-1217. The unified layout with no state held (before the first anchor, during a sync, after a clear) answers no
  // state query, and reported a window all the same: 0 on an archive, head - history otherwise.
  it should "eth_capabilities report state and stateproofs disabled when the state store holds no state" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    for mode <- Seq[com.chipprbots.ethereum.db.storage.pruning.PruningMode](
        com.chipprbots.ethereum.db.storage.pruning.ArchivePruning,
        BasicPruning(64)
      )
    do
      def answer(floor: StateFloor): CapabilitiesResponse =
        new EthBlocksService(
          blockchain,
          blockchainReader,
          mining,
          blockQueue,
          pruningMode = mode,
          stateFloor = () => floor
        )
          .capabilities(CapabilitiesRequest())
          .unsafeRunSync()
          .toOption
          .value
      val nothingHeld: CapabilitiesResponse = answer(StateFloor.NothingHeld)
      val unreported: CapabilitiesResponse = answer(StateFloor.Unreported)
      withClue(s"$mode: ") {
        nothingHeld.state shouldEqual CapabilitiesResource.Disabled
        nothingHeld.stateproofs shouldEqual CapabilitiesResource.Disabled
        unreported.state.disabled shouldBe false
        // the other four are served from the block store, whatever the state store holds
        nothingHeld.copy(state = unreported.state, stateproofs = unreported.stateproofs) shouldEqual unreported
      }

  it should "encode a disabled eth_capabilities resource as disabled and nothing else" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      import org.json4s.JsonAST.*
      import org.json4s.jvalue2monadic
      blockchainWriter.storeBlock(blockToRequest).commit()
      bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
      val answer: CapabilitiesResponse =
        new EthBlocksService(
          blockchain,
          blockchainReader,
          mining,
          blockQueue,
          stateFloor = () => StateFloor.NothingHeld
        )
          .capabilities(CapabilitiesRequest())
          .unsafeRunSync()
          .toOption
          .value
      val encoded: JValue = EthBlocksJsonMethodsImplicits.eth_capabilities.encodeJson(answer)
      (encoded \ "state") shouldEqual JObject("disabled" -> JBool(true))
      (encoded \ "stateproofs") shouldEqual JObject("disabled" -> JBool(true))
      (encoded \ "blocks" \ "disabled") shouldEqual JBool(false)
    )

  it should "read the state floor from the state store: unreported with none, nothing held on an empty one" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import com.chipprbots.ethereum.db.dataSource.EphemDataSource
    import com.chipprbots.ethereum.db.storage.AppStateStorage
    import com.chipprbots.ethereum.db.storage.PathNodeStorage
    import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
    StateFloor.of(None, headStateHeld = true) shouldBe StateFloor.Unreported
    val source = EphemDataSource()
    val empty = new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8)
    // the state store answers for itself: the head is not looked at
    StateFloor.of(Some(empty), headStateHeld = fail("the head was looked at")) shouldBe StateFloor.NothingHeld
  }

  // B-1222. The hash layout reports no floor, and was answered as holding everything its pruning mode keeps: also while
  // the state of its head is not in the store (a sync that has set the head and not finished the state), when no
  // state query is answered.
  it should "report nothing held on the hash layout while the head's state is not in the store" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup with EveryStateReadable:
    def floor: StateFloor = StateFloor.of(storagesInstance.storages.pathStateStorage, blockchainReader)
    storagesInstance.storages.pathStateStorage shouldBe None
    // the genesis of the fixture: its state is held
    floor shouldBe StateFloor.Unreported
    // a head whose state root no node of the store answers to
    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(BlockHash(blockToRequestHash), blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(BlockHash(blockToRequestHash), blockToRequestNumber)
    blockchainReader.getBestBlockHeader.map(_.hash.value) shouldBe Some(blockToRequestHash)
    floor shouldBe StateFloor.NothingHeld
    val answer: CapabilitiesResponse =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, stateFloor = () => floor)
        .capabilities(CapabilitiesRequest())
        .unsafeRunSync()
        .toOption
        .value
    answer.state shouldBe CapabilitiesResource.Disabled
    answer.stateproofs shouldBe CapabilitiesResource.Disabled
    answer.blocks.disabled shouldBe false
  )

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

  // B-645, core-geth `resolveBlockRange` and `FeeHistory` (eth/gasprice/feehistory.go): with "pending" as the newest
  // block the pending block and its receipts are the last block of the history, and the base fee that follows it is
  // worked out from its header
  it should "end eth_feeHistory at the pending block: its ratio, rewards, base fee and the next block's" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val london: BlockchainConfig =
      Config.blockchains.blockchainConfig
        .copy(networkType = NetworkType.ETH)
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    val head: BlockHeader = blockToRequest.header
    val baseFee: BigInt = BigInt(1_000_000_000)
    val gasPrice: BigInt = BigInt(3_000_000_000L)
    val pendingTx: SignedTransaction = SignedTransaction(
      tx = LegacyTransaction(0, GasPrice(gasPrice), GasAmount(30000), Some(Address(1)), 0, ByteString.empty),
      signature = ECDSASignature(0, 0, 27)
    )
    // built on the head, fuller than its target (half its gas limit): the base fee that follows it rises
    val pendingHeader: BlockHeader = head.copy(
      parentHash = head.hash,
      number = BlockNumber(head.number.value + 1),
      gasLimit = GasAmount(42000),
      gasUsed = GasAmount(30000),
      extraFields = BlockHeader.HeaderExtraFields.HefPostOlympia(baseFee)
    )
    val receipt: LegacyReceipt = LegacyReceipt.withHashOutcome(
      postTransactionStateHash = ByteString(),
      cumulativeGasUsed = 30000,
      logsBloomFilter = BloomFilter.Empty,
      logs = Nil
    )
    val built: PendingBlockAndState =
      PendingBlockAndState(PendingBlock(Block(pendingHeader, BlockBody(Seq(pendingTx), Nil)), Seq(receipt)), fakeWorld)
    val service: EthBlocksService = new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      blockchainConfig = london,
      pendingSource = FixedPendingSource(built)
    )

    val response: FeeHistoryResponse =
      service.feeHistory(FeeHistoryRequest(2, BlockParam.Pending, Some(Seq(50.0)))).unsafeRunSync().toOption.value
    val nextBaseFee: BigInt = BaseFeeCalculator.calcBaseFee(pendingHeader, london)
    nextBaseFee should be > baseFee
    response.oldestBlock shouldEqual head.number.value
    // the head has no base fee, the pending block its own, and one more for the block after it
    response.baseFeePerGas shouldEqual Seq(BigInt(0), baseFee, nextBaseFee)
    response.gasUsedRatio shouldEqual Seq(head.gasUsed.value.toDouble / head.gasLimit.value.toDouble, 30000.0 / 42000.0)
    // the head's receipts are not stored: its transactions are not weighed, and its row is zeros; the pending block's
    // one transaction pays its price less the base fee
    response.reward shouldEqual Some(Seq(Seq(BigInt(0)), Seq(gasPrice - baseFee)))
    // an ETH chain before Cancun answers the blob fields as zeros, as go-ethereum does (an ETC chain leaves them out, as
    // core-geth's `feeHistoryResult` has none: B-687, below)
    // one base fee per block plus the next block's, one ratio per block: zeros, not empty
    response.baseFeePerBlobGas shouldEqual Seq.fill(3)(BigInt(0))
    response.blobGasUsedRatio shouldEqual Seq.fill(2)(0.0)

    // without percentiles, the same blocks and no rewards
    val withoutRewards: FeeHistoryResponse =
      service.feeHistory(FeeHistoryRequest(2, BlockParam.Pending, None)).unsafeRunSync().toOption.value
    withoutRewards.reward shouldEqual None
    withoutRewards.baseFeePerGas shouldEqual response.baseFeePerGas
    withoutRewards.gasUsedRatio shouldEqual response.gasUsedRatio

    // "latest" is the history to the head: the pending block is not in it
    val toTheHead: FeeHistoryResponse =
      service.feeHistory(FeeHistoryRequest(1, BlockParam.Latest, None)).unsafeRunSync().toOption.value
    toTheHead.gasUsedRatio shouldEqual Seq(head.gasUsed.value.toDouble / head.gasLimit.value.toDouble)

  it should "not end eth_feeHistory at a pending block that is not built on the head" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // a block of the head's own height: not the block after the head, as a block built on a head since left is not
    override def pendingSource: PendingSource =
      FixedPendingSource(PendingBlockAndState(PendingBlock(blockToRequest, Nil), fakeWorld))
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    // as for no pending block at all: the head, with one block fewer
    val response: FeeHistoryResponse =
      ethBlocksService.feeHistory(FeeHistoryRequest(2, BlockParam.Pending, None)).unsafeRunSync().toOption.value
    response.oldestBlock shouldEqual blockToRequest.header.number.value
    response.gasUsedRatio.size shouldEqual 1

  // B-667, go-ethereum `processBlock`: the entry past the newest block is the base fee of the block after it, worked
  // out from the newest header when that block is not stored, which is the head's
  it should "end eth_feeHistory at latest with the fees of the block after the head, worked out (B-667)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // an ETH chain: the blob fields are go-ethereum's, and only an ETH chain answers them (B-687)
    val london: BlockchainConfig =
      Config.blockchains.blockchainConfig
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
        .copy(networkType = NetworkType.ETH)
    val baseFee: BigInt = BigInt(1_000_000_000)
    val excessBlobGas: BigInt = BigInt(20_000_000)
    // a post-Cancun head, fuller than its gas target, with blob gas used and a large excess
    val head: BlockHeader = blockToRequest.header.copy(
      gasLimit = GasAmount(42000),
      gasUsed = GasAmount(30000),
      extraFields = BlockHeader.HeaderExtraFields.HefPostCancun(
        baseFee = baseFee,
        withdrawalsRoot = ByteString(Array.fill[Byte](32)(1)),
        blobGasUsed = BigInt(786432),
        excessBlobGas = excessBlobGas,
        parentBeaconBlockRoot = ByteString(Array.fill[Byte](32)(2))
      )
    )
    blockchainWriter.storeBlock(Block(head, BlockBody.empty)).commit()
    bestBlockIs(head.hash, head.number.value)
    val service: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, blockchainConfig = london)

    val response: FeeHistoryResponse =
      service.feeHistory(FeeHistoryRequest(1, BlockParam.Latest, None)).unsafeRunSync().toOption.value
    val nextBaseFee: BigInt = BaseFeeCalculator.calcBaseFee(head, london)
    nextBaseFee should be > baseFee
    response.baseFeePerGas shouldEqual Seq(baseFee, nextBaseFee)

    // the excess the block after the head carries, priced at the head's time (go-ethereum `CalcExcessBlobGas`)
    val nextExcess: BigInt =
      BlobGasUtils.expectedExcessBlobGas(excessBlobGas, BigInt(786432), baseFee, head.unixTimestamp, london)
    val blobFee: BigInt = BlobGasUtils.getBlobGasPrice(excessBlobGas, head.unixTimestamp, london)
    val nextBlobFee: BigInt = BlobGasUtils.getBlobGasPrice(nextExcess, head.unixTimestamp, london)
    nextBlobFee should be > BigInt(0)
    response.baseFeePerBlobGas shouldEqual Seq(blobFee, nextBlobFee)

  it should "answer zeros for the block after the head before Olympia and before Cancun, as on ETC (B-667)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // the default config of the tests has no Olympia block, and the fixture head has neither a base fee nor blob fields
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    val response: FeeHistoryResponse =
      ethBlocksService.feeHistory(FeeHistoryRequest(1, BlockParam.Latest, None)).unsafeRunSync().toOption.value
    response.baseFeePerGas shouldEqual Seq(BigInt(0), BigInt(0))
    // and an ETC chain has no blob fields at all (core-geth's `feeHistoryResult`, B-687): empty, so left out
    response.baseFeePerBlobGas shouldBe empty
    response.blobGasUsedRatio shouldBe empty
    val etcKeys: Set[String] = EthBlocksJsonMethodsImplicits.eth_feeHistory.encodeJson(response) match
      case org.json4s.JsonAST.JObject(fields) => fields.map(_._1).toSet
      case _                                  => Set.empty
    etcKeys shouldEqual Set("oldestBlock", "baseFeePerGas", "gasUsedRatio")

    // an ETH chain answers go-ethereum's: zeros before Cancun, a ratio and a fee for each block, one fee more
    val ethService: EthBlocksService = new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      blockchainConfig = Config.blockchains.blockchainConfig.copy(networkType = NetworkType.ETH)
    )
    val ethResponse: FeeHistoryResponse =
      ethService.feeHistory(FeeHistoryRequest(1, BlockParam.Latest, None)).unsafeRunSync().toOption.value
    ethResponse.baseFeePerBlobGas shouldEqual Seq(BigInt(0), BigInt(0))
    ethResponse.blobGasUsedRatio shouldEqual Seq(0.0)

  // B-683, go-ethereum `FeeHistory` (`return common.Big0, nil, nil, nil, nil, nil, nil` for no block) and
  // `feeHistoryResult`: with no block to answer for the answer is oldest block 0 and a null `gasUsedRatio`, and nothing
  // else: not the newest block's number, and no empty lists
  it should "answer eth_feeHistory for no block with oldest block 0 and a null gasUsedRatio only (B-683)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    def onTheWire(request: FeeHistoryRequest): String =
      val response: FeeHistoryResponse = ethBlocksService.feeHistory(request).unsafeRunSync().toOption.value
      org.json4s.native.JsonMethods.compact(
        org.json4s.native.JsonMethods.render(EthBlocksJsonMethodsImplicits.eth_feeHistory.encodeJson(response))
      )

    val noBlock: String = """{"oldestBlock":"0x0","gasUsedRatio":null}"""
    // a block count of 0, with and without percentiles
    ethBlocksService
      .feeHistory(FeeHistoryRequest(0, BlockParam.Latest, None))
      .unsafeRunSync() shouldEqual Right(FeeHistoryResponse.Empty)
    onTheWire(FeeHistoryRequest(0, BlockParam.Latest, None)) shouldEqual noBlock
    onTheWire(FeeHistoryRequest(0, BlockParam.Latest, Some(Seq(25.0, 75.0)))) shouldEqual noBlock
    // "pending" with no pending block gives up its one block (core-geth `blocks--`, `blocks == 0`)
    onTheWire(FeeHistoryRequest(1, BlockParam.Pending, None)) shouldEqual noBlock
    onTheWire(FeeHistoryRequest(1, BlockParam.Pending, Some(Seq(50.0)))) shouldEqual noBlock

  // B-683, go-ethereum `Oracle.FeeHistory`: rewards are asked for when `len(rewardPercentiles) != 0`, and `reward` is
  // `omitempty`: an empty list of percentiles gives an answer without it, as no list at all does
  it should "leave reward out of eth_feeHistory for an empty list of percentiles (B-683)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    def feeHistoryFor(percentiles: Option[Seq[Double]]): FeeHistoryResponse =
      ethBlocksService
        .feeHistory(FeeHistoryRequest(1, BlockParam.Latest, percentiles))
        .unsafeRunSync()
        .toOption
        .value
    def keysOnTheWire(response: FeeHistoryResponse): Set[String] =
      EthBlocksJsonMethodsImplicits.eth_feeHistory.encodeJson(response) match
        case org.json4s.JsonAST.JObject(fields) => fields.map(_._1).toSet
        case _                                  => Set.empty

    val withoutPercentiles: FeeHistoryResponse = feeHistoryFor(None)
    withoutPercentiles.reward shouldEqual None
    feeHistoryFor(Some(Seq.empty)) shouldEqual withoutPercentiles
    // an ETC chain, which has no blob fields (core-geth's `feeHistoryResult`)
    val noReward: Set[String] = Set("oldestBlock", "baseFeePerGas", "gasUsedRatio")
    keysOnTheWire(withoutPercentiles) shouldEqual noReward
    keysOnTheWire(feeHistoryFor(Some(Seq.empty))) shouldEqual noReward

    // a non-empty list is what asks for them: a row per block, an entry per percentile (the head's receipts are not
    // stored here, so its transactions are not weighed and its row is zeros)
    val withPercentiles: FeeHistoryResponse = feeHistoryFor(Some(Seq(25.0, 75.0)))
    withPercentiles.reward shouldEqual Some(Seq(Seq(BigInt(0), BigInt(0))))
    keysOnTheWire(withPercentiles) shouldEqual (noReward + "reward")

  // B-684, go-ethereum `Oracle.FeeHistory` (eth/gasprice/feehistory.go; core-geth at 4720ac33 is the same, the query
  // limit is master's): the percentiles are checked after the block count and before the range, as plain errors, so
  // -32000, in Go's `%f` text (six decimals)
  it should "refuse eth_feeHistory percentiles out of range, unordered or too many, in go-ethereum's words" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)

    def feeHistoryOf(
        percentiles: Seq[Double],
        count: BigInt = 1,
        newest: BlockParam = BlockParam.Latest
    ): Either[JsonRpcError, FeeHistoryResponse] =
      ethBlocksService.feeHistory(FeeHistoryRequest(count, newest, Some(percentiles))).unsafeRunSync()
    def invalid(detail: String): Either[JsonRpcError, FeeHistoryResponse] =
      Left(JsonRpcError.LogicError(s"invalid reward percentile: $detail"))

    feeHistoryOf(Seq(-1.0)) shouldEqual invalid("-1.000000")
    feeHistoryOf(Seq(101.0)) shouldEqual invalid("101.000000")
    feeHistoryOf(Seq(50.0, 50.0)) shouldEqual invalid("#0:50.000000 >= #1:50.000000")
    feeHistoryOf(Seq(75.0, 25.0)) shouldEqual invalid("#0:75.000000 >= #1:25.000000")
    feeHistoryOf(Seq(0.5, 0.25)) shouldEqual invalid("#0:0.500000 >= #1:0.250000")
    // the first one found, element by element: the order of the second is wrong before the third is out of range
    feeHistoryOf(Seq(10.0, 5.0, 150.0)) shouldEqual invalid("#0:10.000000 >= #1:5.000000")
    // the value is printed to six places, as Go's %f does
    feeHistoryOf(Seq(100.0000004)) shouldEqual invalid("100.000000")
    feeHistoryOf(Seq(0.0078125, 0.0078125)) shouldEqual invalid("#0:0.007812 >= #1:0.007812")
    feeHistoryOf(Seq(Double.PositiveInfinity)) shouldEqual invalid("+Inf")
    // a plain Go error: the RPC layer's default code
    feeHistoryOf(Seq(101.0)).left.map(_.code) shouldEqual Left(-32000)

    // more than 100 percentiles, each in range and above the last: go-ethereum master's `maxQueryLimit`, so on an ETH
    // chain only. core-geth has no limit, so an ETC chain (the default of these tests) answers them
    val over: Seq[Double] = (0 to 100).map(_ * 0.99)
    over.size shouldEqual 101
    feeHistoryOf(over).isRight shouldBe true
    val ethService: EthBlocksService = new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      blockchainConfig = Config.blockchains.blockchainConfig.copy(networkType = NetworkType.ETH)
    )
    def onEth(percentiles: Seq[Double]): Either[JsonRpcError, FeeHistoryResponse] =
      ethService.feeHistory(FeeHistoryRequest(1, BlockParam.Latest, Some(percentiles))).unsafeRunSync()
    onEth(over) shouldEqual invalid("over the query limit 100")
    onEth(over.take(100)).isRight shouldBe true
    // the other checks are the same on both
    onEth(Seq(101.0)) shouldEqual invalid("101.000000")

    // the ends of the range, and a list of one, are valid
    feeHistoryOf(Seq(0.0, 100.0)).isRight shouldBe true
    feeHistoryOf(Seq(42.5)).isRight shouldBe true

    // the order of the checks: a block count of 0 answers before the percentiles are read, and they are read before
    // the range is
    feeHistoryOf(Seq(101.0), count = 0) shouldEqual Right(FeeHistoryResponse.Empty)
    feeHistoryOf(Seq(101.0), newest = BlockParam.WithNumber(blockToRequestNumber + 1)) shouldEqual invalid("101.000000")

    // a list that is empty is no request for rewards, and valid
    EthBlocksService.validatedPercentiles(Some(Seq.empty), queryLimited = true) shouldEqual Right(None)
    EthBlocksService.validatedPercentiles(None, queryLimited = false) shouldEqual Right(None)
    EthBlocksService.validatedPercentiles(Some(Seq(1.0, 2.0)), queryLimited = true) shouldEqual
      Right(Some(Seq(1.0, 2.0)))

  // B-686, go-ethereum `resolveBlockRange`: a block number above the head is `errRequestBeyondHead`, and a block that
  // a tag or a hash names and that is not there is an error: it was the head's history, answered as if it were the
  // block asked for (core-geth at 4720ac33 `HeaderByNumber`: "safe block not found", "finalized block not found")
  it should "refuse eth_feeHistory ending above the head or at a missing block, and not give the head's" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
    val head: BigInt = blockToRequestNumber

    def endingAt(newest: BlockParam, count: BigInt = 1): Either[JsonRpcError, FeeHistoryResponse] =
      ethBlocksService.feeHistory(FeeHistoryRequest(count, newest, None)).unsafeRunSync()

    endingAt(BlockParam.WithNumber(head + 1)) shouldEqual
      Left(JsonRpcError.LogicError(s"request beyond head block: requested ${head + 1}, head $head"))
    endingAt(BlockParam.WithNumber(head + 1000)) shouldEqual
      Left(JsonRpcError.LogicError(s"request beyond head block: requested ${head + 1000}, head $head"))
    // a plain Go error: the RPC layer's default code
    endingAt(BlockParam.WithNumber(head + 1)).left.map(_.code) shouldEqual Left(-32000)
    // the head itself is not beyond it
    endingAt(BlockParam.WithNumber(head)).map(_.oldestBlock) shouldEqual Right(head)
    endingAt(BlockParam.Latest).map(_.oldestBlock) shouldEqual Right(head)
    // a block count of 0 is answered before the range is looked at
    endingAt(BlockParam.WithNumber(head + 1), count = 0) shouldEqual Right(FeeHistoryResponse.Empty)
    // above MaxInt64 the RPC layer refuses the number itself, -32602
    endingAt(BlockParam.WithNumber(BigInt(Long.MaxValue) + 1)) shouldEqual
      Left(JsonRpcError.InvalidParams("invalid argument 1: block number larger than int64"))

    // tags and hashes that name no block are errors, as core-geth's `HeaderByNumber` and `HeaderByNumberOrHash` give
    endingAt(BlockParam.Safe) shouldEqual Left(JsonRpcError.LogicError("safe block not found"))
    endingAt(BlockParam.Finalized) shouldEqual Left(JsonRpcError.LogicError("finalized block not found"))
    val unknownHash: ByteString = ByteString(Array.fill[Byte](32)(7))
    endingAt(BlockParam.WithHash(unknownHash)) shouldEqual Left(ResolveBlock.HeaderForHashNotFound)
    // "pending" with no pending block is not an error: the history ends at the head, one block fewer (B-645)
    endingAt(BlockParam.Pending, count = 2).map(_.oldestBlock) shouldEqual Right(head)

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
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
