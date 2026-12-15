package com.chipprbots.ethereum.jsonrpc.graphql

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.unused
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import io.circe.ACursor
import io.circe.Json
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalamock.scalatest.MockFactory
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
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
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.SuccessOutcome
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthFilterService
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthTxService
import com.chipprbots.ethereum.jsonrpc.EthUserService
import com.chipprbots.ethereum.jsonrpc.FilterManager
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.PendingSource
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.ledger.TxResult
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.vm.OutOfGas
import com.chipprbots.ethereum.vm.RevertOccurs

class GraphQLServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with MockFactory:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(200, Millis))
  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit val ec: ExecutionContext = classicActorSystem.dispatcher

  "GraphQLService" should "answer { chainID } with the configured chain id as 0x-hex" in new GraphQLTestSetup:
    val (status, body) = service.execute("{ chainID }", None, None).unsafeRunSync()
    status shouldBe 200
    val chainHex: String = body.hcursor.downField("data").downField("chainID").as[String].toOption.get
    chainHex should startWith("0x")
    // Any valid non-negative hex is acceptable here — the fixture's chain id depends on the test chain.

  it should "answer { block { number hash } } for the latest block" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    val (status, body) = service.execute("{ block { number hash } }", None, None).unsafeRunSync()
    status shouldBe 200
    val data: ACursor = body.hcursor.downField("data").downField("block")
    data.downField("number").as[String].toOption.get shouldBe "0x" + block.header.number.value.toString(16)
    val gotHash: String = data.downField("hash").as[String].toOption.get
    gotHash shouldBe "0x" + block.header.hash.toArray.map("%02x".format(_)).mkString

  it should "serve the Amsterdam header fields blockAccessListHash and slotNumber, null before Amsterdam (#1629)" in new GraphQLTestSetup:
    val bal: ByteString = ByteString(Array.tabulate[Byte](32)(i => (i + 1).toByte))
    val amsterdamHeader: BlockHeader = block.header.copy(extraFields =
      BlockHeader.HeaderExtraFields.HefPostAmsterdam(
        baseFee = 7,
        withdrawalsRoot = ByteString(Array.fill[Byte](32)(1)),
        blobGasUsed = 0,
        excessBlobGas = 0,
        parentBeaconBlockRoot = ByteString(Array.fill[Byte](32)(2)),
        requestsHash = ByteString(Array.fill[Byte](32)(3)),
        blockAccessListHash = bal,
        slotNumber = 4660
      )
    )
    val amsterdam: Block = block.copy(header = amsterdamHeader)
    blockchainWriter
      .storeBlock(amsterdam)
      .and(blockchainWriter.storeChainWeight(amsterdam.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(amsterdam.hash, amsterdam.number.value)

    val (status, body) =
      service.execute("{ block { blockAccessListHash slotNumber } }", None, None).unsafeRunSync()
    status shouldBe 200
    val data: ACursor = body.hcursor.downField("data").downField("block")
    data.downField("blockAccessListHash").as[String].toOption.get shouldBe "0x" + bal.toArray
      .map("%02x".format(_))
      .mkString
    data.downField("slotNumber").as[String].toOption.get shouldBe "0x1234"

  it should "serve null blockAccessListHash and slotNumber for a pre-Amsterdam block (#1629)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    val (status, body) =
      service.execute("{ block { blockAccessListHash slotNumber } }", None, None).unsafeRunSync()
    status shouldBe 200
    val data: ACursor = body.hcursor.downField("data").downField("block")
    data.downField("blockAccessListHash").focus.get shouldBe Json.Null
    data.downField("slotNumber").focus.get shouldBe Json.Null

  it should "report a failed frame as geth does: status 0 with its output and gas, a revert reason included" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
    val query: String =
      """{ block { call(data: {from: "0xda714fe079751fa7a1ad80b76571ea6ec52a446c", """ +
        """to: "0xabbb6bebfa05aa13e908eaa492bd7a8343760477"}) { data status gasUsed } } }"""
    def callField(
        frame: Either[StxLedger.CallPreCheckError, TxResult],
        codeDepositShortfall: Boolean = false
    ): ACursor =
      stxLedger.simulateCall
        .expects(*, *, *, *, *)
        .returning(frame.map(StxLedger.CallOutcome(_, codeDepositShortfall)))
      val (status, body) = service.execute(query, None, None).unsafeRunSync()
      status shouldBe 200
      body.hcursor.downField("data").downField("block").downField("call")
    def field(c: ACursor, name: String): String = c.downField(name).as[String].toOption.get
    // the world of a call is taken from the block's own header, and handed to the call (spec 018 Track C)
    stxLedger.callWorld.expects(*, *).returning(null).anyNumberOfTimes()
    stxLedger.estimateCallGas.expects(*, *, *, *).returning(Right(BigInt(21000))).anyNumberOfTimes()

    // geth graphql Call: status 0 from result.Failed(), data result.ReturnData, gasUsed result.UsedGas
    val oog: ACursor = callField(Right(TxResult(world, 100000, Nil, ByteString.empty, Some(OutOfGas))))
    (field(oog, "status"), field(oog, "data"), field(oog, "gasUsed")) shouldBe (("0x0", "0x", "0x186a0"))
    // Error("nope")
    val reason: String = "08c379a0" + f"${0x20}%064x" + f"${4}%064x" + "6e6f7065" + "00" * 28
    val reverted: ACursor =
      callField(Right(TxResult(world, 23456, Nil, ByteString(Hex.decode(reason)), Some(RevertOccurs))))
    (field(reverted, "status"), field(reverted, "data"), field(reverted, "gasUsed")) shouldBe
      (("0x0", "0x" + reason, "0x5ba0"))
    // success: the frame's output, and the estimate of the same message as gasUsed
    val ok: ACursor = callField(Right(TxResult(world, 21000, Nil, ByteString(1, 2), None)))
    (field(ok, "status"), field(ok, "data"), field(ok, "gasUsed")) shouldBe (("0x1", "0x0102", "0x5208"))
    // a pre-Homestead creation short of its code deposit: go-ethereum's ErrCodeStoreOutOfGas makes result.Failed()
    // true, with the init code's output and the gas it used (#1727)
    val shortfall: ACursor =
      callField(Right(TxResult(world, 41000, Nil, ByteString(3, 4), None)), codeDepositShortfall = true)
    (field(shortfall, "status"), field(shortfall, "data"), field(shortfall, "gasUsed")) shouldBe
      (("0x0", "0x0304", "0xa028"))
    // a refusal before the frame ran is an error of the field, as geth returns the error of `DoCall` and no result
    // (B-670), and the field is null
    stxLedger.simulateCall
      .expects(*, *, *, *, *)
      .returning(Left(StxLedger.CallPreCheckError("intrinsic gas too low: have 1, want 21000")))
    val (refusedStatus, refusedBody) = service.execute(query, None, None).unsafeRunSync()
    withClue(refusedBody.toString) {
      refusedStatus shouldBe 400
      refusedBody.hcursor
        .downField("errors")
        .as[List[Json]]
        .toOption
        .get
        .head
        .hcursor
        .downField("message")
        .as[String]
        .toOption
        .get should include("intrinsic gas too low: have 1, want 21000")
      refusedBody.hcursor.downField("data").downField("block").downField("call").focus.get shouldBe Json.Null
    }

  it should "answer the frame's own gas for a successful call whose estimate cannot be made (B-670)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
    stxLedger.callWorld.expects(*, *).returning(null).anyNumberOfTimes()
    stxLedger.simulateCall
      .expects(*, *, *, *, *)
      .returning(Right(StxLedger.CallOutcome(TxResult(world, 23456, Nil, ByteString(1), None), false)))
    stxLedger.estimateCallGas
      .expects(*, *, *, *)
      .returning(Left(StxLedger.CallEstimateFailure.PreCheck("insufficient funds for transfer")))
    val query: String =
      """{ block { call(data: {from: "0xda714fe079751fa7a1ad80b76571ea6ec52a446c", """ +
        """to: "0xabbb6bebfa05aa13e908eaa492bd7a8343760477"}) { data status gasUsed } } }"""

    // geth has no estimate here: its `UsedGas` is the frame's, and the call ran, so it is no error and no gas of 0
    val (status, body) = service.execute(query, None, None).unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 200
      val call: ACursor = body.hcursor.downField("data").downField("block").downField("call")
      (
        call.downField("status").as[String].toOption.get,
        call.downField("data").as[String].toOption.get,
        call.downField("gasUsed").as[String].toOption.get
      ) shouldBe (("0x1", "0x01", "0x5ba0"))
    }

  it should "return null for an unknown transaction" in new GraphQLTestSetup:
    val unknown: String = "0x" + ("00" * 32)
    val query: String = s"""{ transaction(hash: \"$unknown\") { hash } }"""
    val (status, body) = service.execute(query, None, None).unsafeRunSync()
    status shouldBe 200
    body.hcursor.downField("data").downField("transaction").focus.get shouldBe Json.Null

  // B-670: where go-ethereum's resolver returns the error of the backend it asks, so does the field; a transaction it
  // does not have is still null (above), and `gasPrice`, `maxPriorityFeePerGas`, `chainID` and `syncing` were 0, 0, 0
  // and null for a service that failed
  it should "answer the error of a service that fails for gasPrice, maxPriorityFeePerGas, syncing, chainID and transaction (B-670)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager
    val failingTx: EthTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[PendingTransactionsManager.Command],
      1.second,
      transactionMappingStorage,
      system.scheduler
    ):
      override def getGetGasPrice(
          @unused req: EthTxService.GetGasPriceRequest
      ): ServiceResponse[EthTxService.GetGasPriceResponse] =
        IO.pure(Left(JsonRpcError.LogicError("gas price oracle failed")))
      override def getTransactionByHash(
          @unused req: EthTxService.GetTransactionByHashRequest
      ): ServiceResponse[EthTxService.GetTransactionByHashResponse] =
        IO.pure(Left(JsonRpcError.LogicError("transaction lookup failed")))
    val failingBlocks: EthBlocksService =
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, pendingSource = pendingSource):
        override def maxPriorityFeePerGas(
            @unused req: EthBlocksService.MaxPriorityFeePerGasRequest
        ): ServiceResponse[EthBlocksService.MaxPriorityFeePerGasResponse] =
          IO.pure(Left(JsonRpcError.LogicError("tip cap failed")))
    val failingInfo: EthInfoService = new EthInfoService(
      blockchain,
      blockchainReader,
      blockchainConfig,
      mining,
      stxLedger,
      keyStore,
      syncProbe.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
      Capability.ETH66,
      org.apache.pekko.util.Timeout(2.seconds),
      system.scheduler,
      pendingSource = pendingSource
    ):
      override def syncing(
          @unused req: EthInfoService.SyncingRequest
      ): ServiceResponse[EthInfoService.SyncingResponse] =
        IO.pure(Left(JsonRpcError.LogicError("the sync stopped: for the test")))
      override def chainId(
          @unused req: EthInfoService.ChainIdRequest
      ): ServiceResponse[EthInfoService.ChainIdResponse] =
        IO.pure(Left(JsonRpcError.LogicError("chain id failed")))
    val failing: GraphQLService = new GraphQLService(
      ctx.copy(ethTxService = failingTx, ethBlocksService = failingBlocks, ethInfoService = failingInfo),
      maxQueryDepth = maxDepth,
      executionTimeout = 10.seconds
    )

    val cases: List[(String, String)] = List(
      "gasPrice" -> "gas price oracle failed",
      "maxPriorityFeePerGas" -> "tip cap failed",
      "syncing { currentBlock }" -> "the sync stopped: for the test",
      "chainID" -> "chain id failed",
      s"""transaction(hash: "0x${"00" * 32}") { hash }""" -> "transaction lookup failed"
    )
    for (selection, message) <- cases do
      val (status, body) = failing.execute(s"{ $selection }", None, None).unsafeRunSync()
      withClue(s"$selection: $body") {
        status shouldBe 400
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors.head.hcursor.downField("message").as[String].toOption.get should include(message)
      }

  it should "answer a refused sendRawTransaction with the error of the pool, its words and its code (B-670)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager
    // a head over the empty state: the sender's nonce there is the start nonce, 0
    val emptyStateBlock: Block = block.copy(header =
      block.header.copy(stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)))
    )
    blockchainWriter
      .storeBlock(emptyStateBlock)
      .and(blockchainWriter.storeChainWeight(emptyStateBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(emptyStateBlock.hash, emptyStateBlock.number.value)
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    val stx: SignedTransaction = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(10), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
      key,
      None
    )
    val refusing: EthTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[PendingTransactionsManager.Command],
      1.second,
      transactionMappingStorage,
      system.scheduler
    ):
      override def sendRawTransaction(
          @unused req: EthTxService.SendRawTransactionRequest
      ): ServiceResponse[EthTxService.SendRawTransactionResponse] =
        IO.pure(Left(JsonRpcError.LogicError("replacement transaction underpriced")))
    val refused: GraphQLService =
      new GraphQLService(ctx.copy(ethTxService = refusing), maxQueryDepth = maxDepth, executionTimeout = 10.seconds)

    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
    val mutation: String = s"""mutation { sendRawTransaction(data: "0x${Hex.toHexString(stx.toBytes)}") }"""
    val (status, body) = refused.execute(mutation, None, None).unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 400
      val error: ACursor = body.hcursor.downField("errors").downArray
      error.downField("message").as[String].toOption.get should include("replacement transaction underpriced")
      // its own code, where it was -32602 "Invalid params" whatever the pool had refused
      error.downField("extensions").downField("errorCode").as[Int].toOption shouldBe Some(-32000)
    }

  // B-673, go-ethereum `Resolver.Blocks` (graphql.go:1348-1389): from `from` up to `to` (the head's number when left
  // out), ending at the first height that has no block ("Blocks after must be non-existent too, break"); a block in the
  // middle is not skipped, `from` is required, and a block that is held is not left out
  private def numbersOf(body: Json): List[String] =
    body.hcursor
      .downField("data")
      .downField("blocks")
      .as[List[Json]]
      .toOption
      .get
      .map(_.hcursor.downField("number").as[String].toOption.get)

  it should "end blocks at the first height that has no block, and skip none (B-673)" in new GraphQLTestSetup:
    def blockAt(n: Int): Block = Block(block.header.copy(number = BlockNumber(n)), BlockBody.empty)
    // heights 1, 2 and 4 are held, 3 is not, and the head is 4
    for n <- Seq(1, 2, 4) do blockchainWriter.storeBlock(blockAt(n)).commit()
    blockchainWriter.saveBestKnownBlocks(blockAt(4).hash, 4)

    for (query, expected) <- List(
        "{ blocks(from: 1) { number } }" -> List("0x1", "0x2"),
        "{ blocks(from: 1, to: 100) { number } }" -> List("0x1", "0x2"),
        "{ blocks(from: 2, to: 2) { number } }" -> List("0x2"),
        "{ blocks(from: 3) { number } }" -> Nil
      )
    do
      val (status, body) = service.execute(query, None, None).unsafeRunSync()
      withClue(s"$query: $body") {
        status shouldBe 200
        numbersOf(body) shouldBe expected
      }

  it should "answer an error for blocks without from, and for from above to (B-673)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    val (noFromStatus, noFromBody) = service.execute("{ blocks { number } }", None, None).unsafeRunSync()
    withClue(noFromBody.toString) {
      noFromStatus shouldBe 400
      noFromBody.hcursor
        .downField("errors")
        .downArray
        .downField("message")
        .as[String]
        .toOption
        .get should include("from block number must be specified")
    }
    // hive test 43 (byWrongRange)
    val (wrongStatus, _) = service.execute("{ blocks(from: 3, to: 1) { number } }", None, None).unsafeRunSync()
    wrongStatus shouldBe 400

  it should "answer an error, and not skip the block, for a height whose header is held and body is not (B-673)" in new GraphQLTestSetup:
    def blockAt(n: Int): Block = Block(block.header.copy(number = BlockNumber(n)), BlockBody.empty)
    for n <- Seq(1, 3) do blockchainWriter.storeBlock(blockAt(n)).commit()
    blockchainWriter.storeBlockHeader(blockAt(2).header).commit()
    blockchainWriter.saveBestKnownBlocks(blockAt(3).hash, 3)

    val (status, body) = service.execute("{ blocks(from: 1) { number } }", None, None).unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 400
      body.hcursor
        .downField("errors")
        .downArray
        .downField("message")
        .as[String]
        .toOption
        .get should include("block body not found")
    }

  it should "refuse a blocks range of more than the limit, and answer one of the limit (B-673)" in new GraphQLTestSetup:
    def blockAt(n: Int): Block = Block(block.header.copy(number = BlockNumber(n)), BlockBody.empty)
    val last: Int = GraphQLSchema.MaxBlocksPerRange + 6
    (1 to last).map(n => blockchainWriter.storeBlock(blockAt(n))).reduce(_.and(_)).commit()
    blockchainWriter.saveBestKnownBlocks(blockAt(last).hash, last)

    val atTheLimit: String = s"{ blocks(from: 1, to: ${GraphQLSchema.MaxBlocksPerRange}) { number } }"
    val (okStatus, okBody) = service.execute(atTheLimit, None, None).unsafeRunSync()
    okStatus shouldBe 200
    numbersOf(okBody).size shouldBe GraphQLSchema.MaxBlocksPerRange

    val (longStatus, longBody) = service.execute("{ blocks(from: 1) { number } }", None, None).unsafeRunSync()
    withClue(longBody.toString.take(300)) {
      longStatus shouldBe 400
      longBody.hcursor
        .downField("errors")
        .downArray
        .downField("message")
        .as[String]
        .toOption
        .get should include(s"exceed maximum block range ${GraphQLSchema.MaxBlocksPerRange}")
    }

  // B-674, go-ethereum `Transaction.getReceipt` (graphql.go:450-461) and the fields that read it: a transaction that
  // is not mined has no receipt (nil), one that is mined and whose receipts are not held is an error (`GetReceipts`
  // gives none and `receipts[t.index]` fails), and not a null that says it has no receipt
  it should "answer an error for the receipt fields of a mined transaction whose receipts are not held (B-674)" in new GraphQLTestSetup:
    // the block and its transactions are held; its receipts are not
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    block.body.transactionList should not be empty

    for selection <- List(
        "status",
        "gasUsed",
        "cumulativeGasUsed",
        "logs { index }",
        "rawReceipt",
        "createdContract { address }"
      )
    do
      val (status, body) =
        service.execute(s"{ block { transactions { $selection } } }", None, None).unsafeRunSync()
      withClue(s"$selection: ${body.toString.take(400)}") {
        status shouldBe 400
        body.hcursor
          .downField("errors")
          .downArray
          .downField("message")
          .as[String]
          .toOption
          .get should include(s"failed to get receipts for block #${block.header.number.value}")
      }

  it should "answer the receipt fields of a mined transaction whose receipts are held (B-674)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    // each transaction used 21000 gas
    val receipts: Seq[Receipt] = block.body.transactionList.indices.map { i =>
      LegacyReceipt(SuccessOutcome, BigInt(21000 * (i + 1)), BloomFilter.Empty, Nil)
    }
    blockchainWriter.storeReceipts(block.header.hash, receipts).commit()

    val (status, body) = service
      .execute("{ block { transactions { status gasUsed cumulativeGasUsed } } }", None, None)
      .unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 200
      val transactions: List[Json] =
        body.hcursor.downField("data").downField("block").downField("transactions").as[List[Json]].toOption.get
      transactions.size shouldBe block.body.transactionList.size
      transactions.map(_.hcursor.downField("status").as[String].toOption.get).distinct shouldBe List("0x1")
      transactions.map(_.hcursor.downField("gasUsed").as[String].toOption.get).distinct shouldBe List("0x5208")
      transactions.map(_.hcursor.downField("cumulativeGasUsed").as[String].toOption.get).head shouldBe "0x5208"
    }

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

  it should "answer the status of a frame transaction as 1 only if every frame succeeded (B-877)" in new GraphQLTestSetup:
    val cases = frameStatusCases
    val frameBlock: Block = block.copy(body = BlockBody(cases.map(_._1), Nil))
    blockchainWriter
      .storeBlock(frameBlock)
      .and(blockchainWriter.storeChainWeight(frameBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(frameBlock.hash, frameBlock.number.value)
    blockchainWriter.storeReceipts(frameBlock.header.hash, cases.map(_._2)).commit()

    val (status, body) = service.execute("{ block { transactions { status } } }", None, None).unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 200
      body.hcursor.downField("errors").focus shouldBe None
      val transactions: List[Json] =
        body.hcursor.downField("data").downField("block").downField("transactions").as[List[Json]].toOption.get
      transactions.map(_.hcursor.downField("status").as[String].toOption.get) shouldBe
        cases.map(c => s"0x${c._3}")
    }

  it should "answer null for the receipt fields of a transaction that is not mined, as go-ethereum (B-674)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
    // a head over the empty state: the sender's nonce is 0, and the pooled transaction at 0 is executable
    val emptyStateBlock: Block = block.copy(header =
      block.header.copy(stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)))
    )
    blockchainWriter
      .storeBlock(emptyStateBlock)
      .and(blockchainWriter.storeChainWeight(emptyStateBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(emptyStateBlock.hash, emptyStateBlock.number.value)
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    val stx: SignedTransaction = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(10), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
      key,
      None
    )
    val pool: Seq[PendingTransaction] =
      Seq(PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis))

    val result: Future[(Int, Json)] = service
      .execute(
        "{ pending { transactions { status gasUsed cumulativeGasUsed logs { index } rawReceipt } } }",
        None,
        None
      )
      .unsafeToFuture()
    pendingTxProbe.expectMsgPF() { case req: GetPendingTransactionsReq =>
      req.replyTo ! PendingTransactionsResponse(pool)
    }
    val (status, body) = result.futureValue
    withClue(body.toString) {
      status shouldBe 200
      body.hcursor.downField("errors").focus shouldBe None
      val tx: ACursor = body.hcursor.downField("data").downField("pending").downField("transactions").downArray
      List("status", "gasUsed", "cumulativeGasUsed", "logs").foreach { field =>
        withClue(field)(tx.downField(field).focus.get shouldBe Json.Null)
      }
      // go-ethereum's `RawReceipt` answers empty bytes for no receipt
      tx.downField("rawReceipt").as[String].toOption shouldBe Some("0x")
    }

  it should "reject a syntactically invalid query with HTTP 400" in new GraphQLTestSetup:
    val (status, body) = service.execute("{ not valid graphql", None, None).unsafeRunSync()
    status shouldBe 400
    val errs: List[Json] = body.hcursor.downField("errors").as[List[Json]].toOption.get
    errs should not be empty

  it should "reject queries exceeding the configured depth" in new GraphQLTestSetup(maxDepth = 3):
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    val deep =
      "{ block { parent { parent { parent { parent { number } } } } } }"
    val (status, _) = service.execute(deep, None, None).unsafeRunSync()
    status shouldBe 400

  // go-ethereum graphql.go Account.TransactionCount: under the pending block number, the pool nonce (GetPoolNonce) —
  // the state nonce advanced over the sender's consecutive pooled txs, a nonce-gapped one not counted.
  it should "answer { pending { account { transactionCount } } } with the pool's next nonce" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
    // a head over the empty state: the sender's state nonce is the start nonce, 0
    val emptyStateBlock: Block = block.copy(header =
      block.header.copy(stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)))
    )
    blockchainWriter
      .storeBlock(emptyStateBlock)
      .and(blockchainWriter.storeChainWeight(emptyStateBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(emptyStateBlock.hash, emptyStateBlock.number.value)
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    def pooled(nonce: Int): PendingTransaction =
      val stx = SignedTransaction.sign(
        LegacyTransaction(nonce, GasPrice(10), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
        key,
        None
      )
      PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis)

    val query: String = s"""{ pending { account(address: "${Address(key).toString}") { transactionCount } } }"""
    val result: Future[(Int, Json)] = service.execute(query, None, None).unsafeToFuture()
    pendingTxProbe.expectMsgPF() { case req: GetPendingTransactionsReq =>
      req.replyTo ! PendingTransactionsResponse(Seq(pooled(1), pooled(3), pooled(0)))
    }
    val (status, body) = result.futureValue
    status shouldBe 200
    body.hcursor
      .downField("data")
      .downField("pending")
      .downField("account")
      .downField("transactionCount")
      .as[String]
      .toOption shouldBe Some("0x2")

  // B-646, go-ethereum `Pending.Account`: the account is read from the state of the pending block
  // (`StateAndHeaderByNumber` under the pending block number), as eth_getBalance at "pending" reads it, and not from
  // the head's
  private val PendingAccountFields: String =
    s"""{ pending { account(address: "0x${"11" * 20}") { balance code storage(slot: "0x${"00" * 32}") } } }"""

  it should "answer { pending { account } } from the pending block's state, not the head's (B-646)" in new GraphQLTestSetup:
    // a head over the empty state: the account is not in it
    val emptyStateBlock: Block = block.copy(header =
      block.header.copy(stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)))
    )
    blockchainWriter
      .storeBlock(emptyStateBlock)
      .and(blockchainWriter.storeChainWeight(emptyStateBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(emptyStateBlock.hash, emptyStateBlock.number.value)

    // the pending block's own state, in which the account holds a balance and code
    val holder: Address = Address("0x" + "11" * 20)
    val deployed: ByteString = ByteString(1, 2, 3)
    val pendingWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getBackingMptStorage(-1),
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      ).saveAccount(holder, Account(nonce = UInt256(BigInt(7)), balance = UInt256(BigInt(1000))))
        .saveCode(holder, deployed)
    )
    val pendingHeader: BlockHeader = emptyStateBlock.header.copy(
      parentHash = emptyStateBlock.header.hash,
      number = BlockNumber(emptyStateBlock.number.value + 1),
      stateRoot = TrieRoot(pendingWorld.stateRootHash)
    )
    pendingNow = Some(PendingBlockAndState(PendingBlock(Block(pendingHeader, BlockBody.empty), Nil), pendingWorld))

    val (status, body) = service.execute(PendingAccountFields, None, None).unsafeRunSync()
    withClue(body.toString) {
      status shouldBe 200
      body.hcursor.downField("errors").focus shouldBe None
      val account: ACursor = body.hcursor.downField("data").downField("pending").downField("account")
      account.downField("balance").as[String].toOption.get shouldBe "0x3e8"
      account.downField("code").as[String].toOption.get shouldBe "0x010203"
      account.downField("storage").as[String].toOption.get shouldBe "0x" + "00" * 32
    }

    // the head's account of the same address is empty: what `block { account }` answers
    val (_, headBody) = service.execute(AccountFields, None, None).unsafeRunSync()
    val headAccount: ACursor = headBody.hcursor.downField("data").downField("block").downField("account")
    headAccount.downField("balance").as[String].toOption.get shouldBe "0x0"
    headAccount.downField("code").as[String].toOption.get shouldBe "0x"

  // B-659: the pending block's world reads through the view its build was made on, which the disk moves away from. A field
  // that finds it stale is an error of the field, "pending state is not available", and not a state that moved, which
  // would be asked for again on the same stale world; and the source is told to let the block go.
  it should "answer an error, and let the pending block go, for { pending { account } } when its state went stale (B-659)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    val staleWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      new StaleStorage,
      (_: BigInt) => None,
      UInt256.Zero,
      ByteString(Array.fill[Byte](32)(7)),
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
    val pendingHeader: BlockHeader = block.header.copy(
      parentHash = block.header.hash,
      number = BlockNumber(block.number.value + 1),
      stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(7)))
    )
    pendingNow = Some(PendingBlockAndState(PendingBlock(Block(pendingHeader, BlockBody.empty), Nil), staleWorld))

    val fields: List[String] = List("balance", "code", s"""storage(slot: "0x${"00" * 32}")""")
    for field <- fields do
      val query = s"""{ pending { account(address: "0x${"11" * 20}") { $field } } }"""
      val (status, body) = service.execute(query, None, None).unsafeRunSync()
      withClue(s"$field: $body") {
        status shouldBe 400
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors.head.hcursor.downField("message").as[String].toOption.get should include(
          "pending state is not available"
        )
      }
    // each field told the source which world it found stale
    discardedWorlds.size shouldBe fields.size
    (discardedWorlds.peek() should be).theSameInstanceAs(staleWorld)

  it should "answer an error, not the head's state, for { pending { account } } when there is no pending block (B-646)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    for field <- List("balance", "code", s"""storage(slot: "0x${"00" * 32}")""") do
      val query = s"""{ pending { account(address: "0x${"11" * 20}") { $field } } }"""
      val (status, body) = service.execute(query, None, None).unsafeRunSync()
      withClue(s"$field: $body") {
        // go-ethereum answers an error, which is a 400 here, and the value of no account
        status shouldBe 400
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors should not be empty
        errors.head.hcursor.downField("message").as[String].toOption.get should include(
          "pending state is not available"
        )
        body.hcursor.downField("data").downField("pending").focus.forall(_.isNull) shouldBe true
      }

  it should "answer an error for { pending { call } } when there is no pending block, and still estimateGas on the latest (B-646)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    stxLedger.callWorld.expects(*, *).returning(null).anyNumberOfTimes()
    stxLedger.estimateCallGas.expects(*, *, *, *).returning(Right(BigInt(21000))).anyNumberOfTimes()
    val data: String =
      """data: {from: "0xda714fe079751fa7a1ad80b76571ea6ec52a446c", to: "0xabbb6bebfa05aa13e908eaa492bd7a8343760477"}"""

    // go-ethereum `Pending.Call`: the call runs on the pending state, and with none it is an error, and no result
    val (callStatus, callBody) =
      service.execute(s"{ pending { call($data) { status } } }", None, None).unsafeRunSync()
    withClue(callBody.toString) {
      callStatus shouldBe 400
      callBody.hcursor
        .downField("errors")
        .as[List[Json]]
        .toOption
        .get
        .head
        .hcursor
        .downField("message")
        .as[String]
        .toOption
        .get should include("pending state is not available")
      callBody.hcursor.downField("data").downField("pending").downField("call").focus.forall(_.isNull) shouldBe true
    }

    // go-ethereum `Pending.EstimateGas` estimates on the latest block (`latestBlockNr`), so it answers: it was a
    // silent 0
    val (estimateStatus, estimateBody) =
      service.execute(s"{ pending { estimateGas($data) } }", None, None).unsafeRunSync()
    withClue(estimateBody.toString) {
      estimateStatus shouldBe 200
      estimateBody.hcursor.downField("data").downField("pending").downField("estimateGas").as[String] shouldBe
        Right("0x5208")
    }

  // B-689 (user decision; B-669 had given these fields go-ethereum's view): `Pending.transactionCount` and
  // `Pending.transactions` list the pool's transaction with the lowest nonce of each sender, in nonce order, and
  // neither reads the pending block. go-ethereum lists the pool's executable run of each sender instead, which leaves
  // out a nonce-gapped transaction, and fails hive's `35_graphql_pending` for that (see the next test).
  it should "answer { pending { transactionCount transactions } } with the lowest-nonce pool transaction of each sender (B-689)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
    val alice: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    val bob: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xb0b))
    def pooled(key: AsymmetricCipherKeyPair, nonce: Int): PendingTransaction =
      val stx = SignedTransaction.sign(
        LegacyTransaction(nonce, GasPrice(10), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
        key,
        None
      )
      PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis)
    // alice has 1, 3 and 0 pooled and bob only 5, whatever their nonces at the head: each is listed by its lowest, by
    // nonce
    val pool: Seq[PendingTransaction] = Seq(pooled(alice, 1), pooled(bob, 5), pooled(alice, 3), pooled(alice, 0))

    val result: Future[(Int, Json)] =
      service.execute("{ pending { transactionCount transactions { nonce } } }", None, None).unsafeToFuture()
    // each of the two fields asks the pool
    for _ <- 1 to 2 do
      pendingTxProbe.expectMsgPF() { case req: GetPendingTransactionsReq =>
        req.replyTo ! PendingTransactionsResponse(pool)
      }
    val (status, body) = result.futureValue
    withClue(body.toString) {
      status shouldBe 200
      val pending: ACursor = body.hcursor.downField("data").downField("pending")
      pending.downField("transactionCount").as[String].toOption shouldBe Some("0x2")
      val nonces: List[String] = pending
        .downField("transactions")
        .as[List[Json]]
        .toOption
        .get
        .map(_.hcursor.downField("nonce").as[String].toOption.get)
      nonces shouldBe List("0x0", "0x5")
    }

  // hive `ethereum/graphql` 35_graphql_pending (B-689): the sender's nonce at the head is 34 (0x22, what hive's
  // `32_eth_getTransactionCount` reads) and the one transaction in the pool, the one test 34 sends, has nonce 50
  // (0x32): a gap. The fixture counts it, `transactionCount` 0x1 and `transactions` [{ nonce 0x32, gas 0xfffff }].
  // go-ethereum answers 0x0 and [] for it (its pool keeps the transaction as "queued"), and fails the test; this node
  // answers the fixture's (user decision).
  it should "list a pooled transaction whose nonce is above the sender's nonce at the head, as hive's 35_graphql_pending expects (B-689)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa94f))
    val sender: Address = Address(key)
    // a head whose state holds the sender with nonce 34
    val headWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getBackingMptStorage(-1),
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      ).saveAccount(sender, Account(nonce = UInt256(BigInt(34)), balance = UInt256(BigInt(0x09184e72a000L))))
    )
    val headBlock: Block =
      block.copy(header = block.header.copy(stateRoot = TrieRoot(headWorld.stateRootHash)))
    blockchainWriter
      .storeBlock(headBlock)
      .and(blockchainWriter.storeChainWeight(headBlock.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(headBlock.hash, headBlock.number.value)
    val (nonceStatus, nonceBody) = service
      .execute(s"""{ block { account(address: "${sender.toString}") { transactionCount } } }""", None, None)
      .unsafeRunSync()
    withClue(nonceBody.toString) {
      nonceStatus shouldBe 200
      nonceBody.hcursor
        .downField("data")
        .downField("block")
        .downField("account")
        .downField("transactionCount")
        .as[String]
        .toOption shouldBe Some("0x22")
    }

    val stx: SignedTransaction = SignedTransaction.sign(
      LegacyTransaction(50, GasPrice(100_000_000_000L), GasAmount(0xfffff), None, 0, ByteString(1, 2, 3)),
      key,
      None
    )
    val pool: Seq[PendingTransaction] =
      Seq(PendingTransaction(SignedTransactionWithSender(stx, sender), System.currentTimeMillis))

    val result: Future[(Int, Json)] =
      service.execute("{ pending { transactionCount transactions { nonce gas } } }", None, None).unsafeToFuture()
    for _ <- 1 to 2 do
      pendingTxProbe.expectMsgPF() { case req: GetPendingTransactionsReq =>
        req.replyTo ! PendingTransactionsResponse(pool)
      }
    val (status, body) = result.futureValue
    withClue(body.toString) {
      status shouldBe 200
      val pending: ACursor = body.hcursor.downField("data").downField("pending")
      pending.downField("transactionCount").as[String].toOption shouldBe Some("0x1")
      val listed: List[(String, String)] = pending
        .downField("transactions")
        .as[List[Json]]
        .toOption
        .get
        .map(tx =>
          (tx.hcursor.downField("nonce").as[String].toOption.get, tx.hcursor.downField("gas").as[String].toOption.get)
        )
      listed shouldBe List(("0x32", "0xfffff"))
    }

  // B-668, go-ethereum `GetPoolTransactions` returns the error of the pool, and a field answers it as one: it was a
  // count of 0 and a null list
  it should "answer an error for { pending { transactionCount transactions } } when the pool answers an error, not a count (B-668)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager
    val failingTx: EthTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[PendingTransactionsManager.Command],
      1.second,
      transactionMappingStorage,
      system.scheduler
    ):
      override def ethPendingTransactions(
          @unused req: EthTxService.EthPendingTransactionsRequest
      ): ServiceResponse[EthTxService.EthPendingTransactionsResponse] =
        IO.pure(Left(JsonRpcError.LogicError("the pool did not answer: for the test")))
    val failing: GraphQLService = new GraphQLService(
      ctx.copy(ethTxService = failingTx),
      maxQueryDepth = maxDepth,
      executionTimeout = 10.seconds
    )

    for selection <- List("transactionCount", "transactions { nonce }") do
      val (status, body) = failing.execute(s"{ pending { $selection } }", None, None).unsafeRunSync()
      withClue(s"$selection: $body") {
        status shouldBe 400
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors should not be empty
        errors.head.hcursor.downField("message").as[String].toOption.get should include("the pool did not answer")
        // a non-null field nulls its parent; a nullable one (transactions) is null itself
        val pending = body.hcursor.downField("data").downField("pending")
        val field = selection.takeWhile(_ != ' ')
        (pending.focus.forall(_.isNull) || pending.downField(field).focus.forall(_.isNull)) shouldBe true
      }

  // B-668, go-ethereum `DoEstimateGas` returns its error, and a field answers it as one: it was a gas of 0
  it should "answer an error, not 0, for estimateGas of a message that is refused (B-668)" in new GraphQLTestSetup:
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    stxLedger.callWorld.expects(*, *).returning(null).anyNumberOfTimes()
    stxLedger.estimateCallGas
      .expects(*, *, *, *)
      .returning(Left(StxLedger.CallEstimateFailure.PreCheck("intrinsic gas too low")))
      .anyNumberOfTimes()
    val data: String =
      """data: {from: "0xda714fe079751fa7a1ad80b76571ea6ec52a446c", to: "0xabbb6bebfa05aa13e908eaa492bd7a8343760477"}"""

    for (name, query) <- List(
        "pending" -> s"{ pending { estimateGas($data) } }",
        "block" -> s"{ block { estimateGas($data) } }"
      )
    do
      val (status, body) = service.execute(query, None, None).unsafeRunSync()
      withClue(s"$name: $body") {
        status shouldBe 400
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors.head.hcursor.downField("message").as[String].toOption.get should include("intrinsic gas too low")
      }

  it should "serve an introspection query" in new GraphQLTestSetup:
    val introspection =
      """{ __schema { queryType { name } mutationType { name } types { name } } }"""
    val (status, body) = service.execute(introspection, None, None).unsafeRunSync()
    status shouldBe 200
    body.hcursor
      .downField("data")
      .downField("__schema")
      .downField("queryType")
      .downField("name")
      .as[String]
      .toOption
      .get shouldBe "Query"
    body.hcursor
      .downField("data")
      .downField("__schema")
      .downField("mutationType")
      .downField("name")
      .as[String]
      .toOption
      .get shouldBe "Mutation"

  private val AccountFields: String =
    s"""{ block { account(address: "0x${"11" * 20}") { balance transactionCount code storage(slot: "0x${"00" * 32}") } } }"""

  it should "answer the zero values of an account that is not in the state of the block (B-228)" in new GraphQLTestSetup:
    val emptyState: Block = block.copy(header =
      block.header.copy(stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)))
    )
    blockchainWriter
      .storeBlock(emptyState)
      .and(blockchainWriter.storeChainWeight(emptyState.header.hash, weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(emptyState.hash, emptyState.number.value)

    val (_, body) = service.execute(AccountFields, None, None).unsafeRunSync()
    body.hcursor.downField("errors").focus shouldBe None
    val account: ACursor = body.hcursor.downField("data").downField("block").downField("account")
    account.downField("balance").as[String].toOption.get shouldBe "0x0"
    account.downField("transactionCount").as[String].toOption.get shouldBe "0x0"
    account.downField("code").as[String].toOption.get shouldBe "0x"
    account.downField("storage").as[String].toOption.get shouldBe "0x" + "00" * 32

  it should "answer an error, and no zero values, when the state of the block has a missing trie node (B-228)" in new GraphQLTestSetup:
    // the fixture's state root is not in the store
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    for field <- List("balance", "transactionCount", "code", s"""storage(slot: "0x${"00" * 32}")""") do
      val query = s"""{ block { account(address: "0x${"11" * 20}") { $field } } }"""
      val (_, body) = service.execute(query, None, None).unsafeRunSync()
      withClue(s"$field: $body") {
        val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
        errors should not be empty
        errors.head.hcursor.downField("message").as[String].toOption.get should include("missing trie node")
        // no value of the field in the data: never a zero of an account that was not read
        val value = body.hcursor
          .downField("data")
          .downField("block")
          .downField("account")
          .downField(field.takeWhile(_ != '('))
          .focus
        (value.isEmpty || value.contains(Json.Null)) shouldBe true
      }

  it should "answer sendRawTransaction with an error when the head's state has a missing trie node, never read the start nonce (B-442)" in new GraphQLTestSetup:
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
    // the fixture's state root is not in the store
    blockchainWriter.storeBlock(block).and(blockchainWriter.storeChainWeight(block.header.hash, weight)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    // nonce 0: read as the start nonce, the nonce check would let it through to the pool
    val stx: SignedTransaction = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(10), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
      key,
      None
    )
    val mutation: String = s"""mutation { sendRawTransaction(data: "0x${Hex.toHexString(stx.toBytes)}") }"""

    val (_, body) = service.execute(mutation, None, None).unsafeRunSync()
    withClue(body.toString) {
      val errors = body.hcursor.downField("errors").as[List[Json]].toOption.get
      errors should not be empty
      errors.head.hcursor.downField("message").as[String].toOption.get should include("missing trie node")
      body.hcursor.downField("data").downField("sendRawTransaction").focus.forall(_.isNull) shouldBe true
    }

  /** A state storage whose view has gone stale: every read says so, as a view the disk has moved away from does
    * (B-659).
    */
  final private class StaleStorage extends MptStorage:
    private def stale: StaleStateViewException =
      new StaleStateViewException(
        BlockRef(ByteString(new Array[Byte](32)), BigInt(1), ByteString(new Array[Byte](32))),
        1L,
        9L,
        "a view of the test"
      )
    override def get(@unused nodeId: Array[Byte]): MptNode = throw stale
    override def updateNodesInStorage(
        @unused newRoot: Option[MptNode],
        @unused toRemove: Seq[MptNode]
    ): Option[MptNode] = throw stale
    override def persist(): Unit = ()

  // -------------------------------------------------------------------------
  abstract class GraphQLTestSetup(val maxDepth: Int = GraphQLSchema.MaxQueryDepth) extends EphemBlockchainTestSetup:

    // Mining — needed by resolveBlock(Pending) path. The tests here don't exercise the
    // Pending branch, so the mock's default return is sufficient.
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig

    val appStateStorage: AppStateStorage = mock[AppStateStorage]
    val transactionMappingStorage: TransactionMappingStorage =
      storagesInstance.storages.transactionMappingStorage
    override lazy val stxLedger: StxLedger = mock[StxLedger]
    val keyStore: KeyStore = mock[KeyStore]
    val syncProbe: TestProbe = TestProbe()
    val pendingTxProbe: TestProbe = TestProbe()
    val filterManager: org.apache.pekko.actor.typed.ActorRef[FilterManager.Command] =
      testKit.spawn(Behaviors.ignore[FilterManager.Command])

    // The node's pending block, as its source holds it (B-646): none until a test sets one. A var that the source reads
    // when asked, as the services and the context below are made before the body of a test runs.
    @volatile var pendingNow: Option[PendingBlockAndState] = None
    // the worlds the services told the source to let go: the state of the pending block went stale (B-659)
    val discardedWorlds = new java.util.concurrent.ConcurrentLinkedQueue[InMemoryWorldStateProxy]()
    val pendingSource: PendingSource = new PendingSource:
      def peek(): Option[PendingBlock] = pendingNow.map(_.pendingBlock)
      def pending(): Option[PendingBlockAndState] = pendingNow
      def template: IO[Either[String, PendingBlockAndState]] = IO.pure(pendingNow.toRight("no pending block"))
      override def discard(world: InMemoryWorldStateProxy): Unit =
        discardedWorlds.add(world)
        ()

    lazy val ethBlocksService = new EthBlocksService(
      blockchain,
      blockchainReader,
      mining,
      blockQueue,
      pendingSource = pendingSource
    )
    lazy val ethTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      1.second,
      transactionMappingStorage,
      system.scheduler
    )
    lazy val ethInfoService = new EthInfoService(
      blockchain,
      blockchainReader,
      blockchainConfig,
      mining,
      stxLedger,
      keyStore,
      syncProbe.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
      Capability.ETH66,
      org.apache.pekko.util.Timeout(2.seconds),
      system.scheduler,
      pendingSource = pendingSource
    )
    lazy val ethUserService = new EthUserService(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      this
    )
    lazy val ethFilterService = new EthFilterService(
      filterManager,
      new com.chipprbots.ethereum.utils.FilterConfig:
        override val filterTimeout: FiniteDuration = 10.seconds
        override val filterManagerQueryTimeout: FiniteDuration = 2.seconds
      ,
      blockchainReader
    )

    val ctx: GraphQLContext = GraphQLContext(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      blockchainConfig,
      ethBlocksService,
      ethTxService,
      ethInfoService,
      ethUserService,
      ethFilterService
    )
    val service = new GraphQLService(ctx, maxQueryDepth = maxDepth, executionTimeout = 10.seconds)

    val block: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(block.header.difficulty.value)
