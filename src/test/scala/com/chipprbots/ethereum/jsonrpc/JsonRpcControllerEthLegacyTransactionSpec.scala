package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.json4s.DefaultFormats
import org.json4s.Extraction
import org.json4s.Formats
import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.jvalue2monadic
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.GetBlockTransactionCountByNumberResponse
import com.chipprbots.ethereum.jsonrpc.EthTxService.*
import com.chipprbots.ethereum.jsonrpc.EthUserService.*
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.PersonalService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.OptionNoneToJNullSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.QuantitiesSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.UnformattedDataJsonSerializer
import com.chipprbots.ethereum.testing.Tags.*

// scalastyle:off magic.number
class JsonRpcControllerEthLegacyTransactionSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with JRCMatchers
    with org.scalamock.scalatest.MockFactory
    with JsonRpcControllerTestSupport
    with ScalaCheckPropertyChecks
    with ScalaFutures
    with Eventually:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit private val actorTestKitImpl: org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit = testKit

  implicit val formats: Formats = DefaultFormats.preservingEmptyValues + OptionNoneToJNullSerializer +
    QuantitiesSerializer + UnformattedDataJsonSerializer

  it should "handle eth_getTransactionByBlockHashAndIndex request" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionByBlockHashAndIndex",
      List(
        JString(s"0x${blockToRequest.header.hashAsHexString}"),
        JString(s"0x${Hex.toHexString(BigInt(txIndexToRequest).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedStx: SignedTransaction = blockToRequest.body.transactionList.apply(txIndexToRequest)
    val expectedTxResponse: JValue = Extraction.decompose(
      TransactionResponse(expectedStx, Some(blockToRequest.header), Some(txIndexToRequest))
    )

    response should haveResult(expectedTxResponse)

  it should "handle eth_getRawTransactionByBlockHashAndIndex request" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getRawTransactionByBlockHashAndIndex",
      List(
        JString(s"0x${blockToRequest.header.hashAsHexString}"),
        JString(s"0x${Hex.toHexString(BigInt(txIndexToRequest).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedTxResponse: Option[JString] = rawTrnHex(blockToRequest.body.transactionList, txIndexToRequest)

    response should haveResult(expectedTxResponse)

  it should "handle eth_getRawTransactionByHash request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthTxService: EthTxService = mock[EthTxService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(ethTxService = mockEthTxService)

    val txResponse: SignedTransaction = Fixtures.Blocks.Block3125369.body.transactionList.head
    mockEthTxService.getRawTransactionByHash
      .expects(*)
      .returning(IO.pure(Right(RawTransactionResponse(Some(txResponse)))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getRawTransactionByHash",
      List(
        JString("0xe9b2d3e8a2bc996a1c7742de825fdae2466ae783ce53484304efffe304ff232d")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveResult(encodeSignedTrx(txResponse))

  it should "answer 0x, not a response without a result, for a raw transaction that is not found (B-999)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mockEthTxService: EthTxService = mock[EthTxService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(ethTxService = mockEthTxService)

    mockEthTxService.getRawTransactionByHash
      .expects(*)
      .returning(IO.pure(Right(RawTransactionResponse(None))))
      .twice()

    for method <- List("eth_getRawTransactionByHash", "debug_getRawTransaction") do
      val request: JsonRpcRequest = newJsonRpcRequest(
        method,
        List(JString("0xe9b2d3e8a2bc996a1c7742de825fdae2466ae783ce53484304efffe304ff232d"))
      )
      val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
      withClue(method)(response should haveResult(JString("0x")))

  it should "eth_sendTransaction" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val params: List[JObject] = JObject(
      "from" -> Address(42).toString,
      "to" -> Address(123).toString,
      "value" -> "0x3e8"
    ) :: Nil

    val txHash: ByteString = ByteString(1, 2, 3, 4)

    personalService.sendTransactionFn = _ => IO.pure(Right(SendTransactionResponse(txHash)))

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("eth_sendTransaction", params)
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveResult(JString(s"0x${Hex.toHexString(txHash.toArray)}"))

  it should "eth_getTransactionByBlockNumberAndIndex by tag" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionByBlockNumberAndIndex",
      List(
        JString(s"latest"),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedStx: SignedTransaction = blockToRequest.body.transactionList(txIndex)
    val expectedTxResponse: JValue = Extraction.decompose(
      TransactionResponse(expectedStx, Some(blockToRequest.header), Some(txIndex))
    )

    response should haveResult(expectedTxResponse)

  it should "eth_getTransactionByBlockNumberAndIndex by hex number" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block =
      Block(
        Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(BigInt(0xc005))),
        Fixtures.Blocks.Block3125369.body
      )
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionByBlockNumberAndIndex",
      List(
        JString(s"0xC005"),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedStx: SignedTransaction = blockToRequest.body.transactionList(txIndex)
    val expectedTxResponse: JValue = Extraction.decompose(
      TransactionResponse(expectedStx, Some(blockToRequest.header), Some(txIndex))
    )

    response should haveResult(expectedTxResponse)

  it should "eth_getTransactionByBlockNumberAndIndex by number" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionByBlockNumberAndIndex",
      List(
        JInt(Fixtures.Blocks.Block3125369.header.number.value),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedStx: SignedTransaction = blockToRequest.body.transactionList(txIndex)
    val expectedTxResponse: JValue = Extraction.decompose(
      TransactionResponse(expectedStx, Some(blockToRequest.header), Some(txIndex))
    )

    response should haveResult(expectedTxResponse)

  it should "eth_getRawTransactionByBlockNumberAndIndex by tag" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    // given
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getRawTransactionByBlockNumberAndIndex",
      List(
        JString(s"latest"),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )

    // when
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    // then
    val expectedTxResponse: Option[JString] = rawTrnHex(blockToRequest.body.transactionList, txIndex)

    response should haveResult(expectedTxResponse)

  it should "eth_getRawTransactionByBlockNumberAndIndex by hex number" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    // given
    val blockToRequest: Block =
      Block(
        Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(BigInt(0xc005))),
        Fixtures.Blocks.Block3125369.body
      )
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getRawTransactionByBlockNumberAndIndex",
      List(
        JString(s"0xC005"),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )

    // when
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    // then
    val expectedTxResponse: Option[JString] = rawTrnHex(blockToRequest.body.transactionList, txIndex)

    response should haveResult(expectedTxResponse)

  it should "eth_getRawTransactionByBlockNumberAndIndex by number" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txIndex = 1

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getRawTransactionByBlockNumberAndIndex",
      List(
        JInt(Fixtures.Blocks.Block3125369.header.number.value),
        JString(s"0x${Hex.toHexString(BigInt(txIndex).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    val expectedTxResponse: Option[JString] = rawTrnHex(blockToRequest.body.transactionList, txIndex)

    response should haveResult(expectedTxResponse)

  it should "eth_getTransactionByHash" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthTxService: EthTxService = mock[EthTxService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(ethTxService = mockEthTxService)

    val txResponse: TransactionResponse = TransactionResponse(Fixtures.Blocks.Block3125369.body.transactionList.head)
    mockEthTxService.getTransactionByHash
      .expects(*)
      .returning(IO.pure(Right(GetTransactionByHashResponse(Some(txResponse)))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionByHash",
      List(
        JString("0xe9b2d3e8a2bc996a1c7742de825fdae2466ae783ce53484304efffe304ff232d")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveResult(Extraction.decompose(txResponse))

  it should "eth_getTransactionCount" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    mockEthUserService.getTransactionCount
      .expects(*)
      .returning(IO.pure(Right(GetTransactionCountResponse(123))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionCount",
      List(
        JString(s"0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D"),
        JString(s"latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x7b")

  // go-ethereum TransactionAPI.GetTransactionCount: "pending" is the pool nonce (GetPoolNonce), not a block's state.
  it should "eth_getTransactionCount under pending answer the pool's next nonce" taggedAs (UnitTest, RPCTest) in
    (new JsonRpcControllerFixture:
      val mockEthUserService: EthUserService = mock[EthUserService]
      val mockEthTxService: EthTxService = mock[EthTxService]
      override val jsonRpcController: JsonRpcController =
        super.jsonRpcController.copy(ethUserService = mockEthUserService, ethTxService = mockEthTxService)

      val address: Address = Address("0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D")
      (mockEthTxService.poolNonceAtHead).expects(address).returning(IO.pure(Right(BigInt(124))))

      val request: JsonRpcRequest = newJsonRpcRequest(
        "eth_getTransactionCount",
        List(JString(address.toString), JString("pending"))
      )

      val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
      response should haveStringResult("0x7c")
    )

  it should "eth_getBlockTransactionCountByNumber " taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // MIGRATION: Scala 3 scalamock macro drops Option[ForkChoiceManager] type arg — use concrete stub
    val mockEthBlocksService: EthBlocksService = new EthBlocksService(null, null, null, null):
      override def getBlockTransactionCountByNumber(
          req: EthBlocksService.GetBlockTransactionCountByNumberRequest
      ): ServiceResponse[GetBlockTransactionCountByNumberResponse] =
        IO.pure(Right(GetBlockTransactionCountByNumberResponse(17)))
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethBlocksService = mockEthBlocksService)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockTransactionCountByNumber",
      List(
        JString(s"0x123")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x11")

  it should "handle eth_getBlockTransactionCountByHash request" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockTransactionCountByHash",
      List(JString(s"0x${blockToRequest.header.hashAsHexString}"))
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    val expectedTxCount: JValue = Extraction.decompose(BigInt(blockToRequest.body.transactionList.size))
    response should haveResult(expectedTxCount)

  it should "eth_getTransactionReceipt post byzantium" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthTxService: EthTxService = mock[EthTxService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(ethTxService = mockEthTxService)

    val arbitraryValue = 42
    val arbitraryValue1 = 1

    val mockResponse: Right[Nothing, GetTransactionReceiptResponse] = Right(
      GetTransactionReceiptResponse(
        Some(
          TransactionReceiptResponse(
            transactionHash = ByteString(Hex.decode("23" * 32)),
            transactionIndex = 1,
            blockNumber = Fixtures.Blocks.Block3125369.header.number.value,
            blockHash = Fixtures.Blocks.Block3125369.header.hash.value,
            from = Address(arbitraryValue1),
            to = None,
            cumulativeGasUsed = arbitraryValue * 10,
            gasUsed = arbitraryValue,
            contractAddress = Some(Address(arbitraryValue)),
            logs = Seq(
              TxLog(
                logIndex = 0,
                transactionIndex = 1,
                transactionHash = ByteString(Hex.decode("23" * 32)),
                blockHash = Fixtures.Blocks.Block3125369.header.hash.value,
                blockNumber = Fixtures.Blocks.Block3125369.header.number.value,
                address = Address(arbitraryValue),
                data = ByteString(Hex.decode("43" * 32)),
                topics = Seq(ByteString(Hex.decode("44" * 32)), ByteString(Hex.decode("45" * 32)))
              )
            ),
            logsBloom = ByteString(Hex.decode("23" * 32)),
            root = None,
            status = Some(1)
          )
        )
      )
    )

    mockEthTxService.getTransactionReceipt.expects(*).returning(IO.pure(mockResponse))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionReceipt",
      List(JString(s"0xb903239f8543d04b5dc1ba6579132b143087c68db1b2168786408fcbce568238"))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // The receipt encoder now emits the full JSON-RPC shape: `to: null` is
    // serialised explicitly for contract-creation receipts, and each log carries
    // `removed` (false for current-chain logs). Both fields are required by the
    // `eth_getTransactionReceipt` JSON schema.
    response should haveResult(
      JObject(
        JField("transactionHash", JString("0x" + "23" * 32)),
        JField("transactionIndex", JString("0x1")),
        JField("blockNumber", JString("0x2fb079")),
        JField(
          "blockHash",
          JString("0x" + Hex.toHexString(Fixtures.Blocks.Block3125369.header.hash.value.toArray[Byte]))
        ),
        JField("from", JString("0x0000000000000000000000000000000000000001")),
        JField("to", JNull),
        JField("cumulativeGasUsed", JString("0x1a4")),
        JField("gasUsed", JString("0x2a")),
        JField("contractAddress", JString("0x000000000000000000000000000000000000002a")),
        JField(
          "logs",
          JArray(
            List(
              JObject(
                JField("logIndex", JString("0x0")),
                JField("transactionIndex", JString("0x1")),
                JField("transactionHash", JString("0x" + "23" * 32)),
                JField(
                  "blockHash",
                  JString("0x" + Hex.toHexString(Fixtures.Blocks.Block3125369.header.hash.value.toArray[Byte]))
                ),
                JField("blockNumber", JString("0x2fb079")),
                JField("address", JString("0x000000000000000000000000000000000000002a")),
                JField("data", JString("0x" + "43" * 32)),
                JField("topics", JArray(List(JString("0x" + "44" * 32), JString("0x" + "45" * 32)))),
                JField("removed", JBool(false))
              )
            )
          )
        ),
        JField("logsBloom", JString("0x" + "23" * 32)),
        JField("status", JString("0x1"))
      )
    )

  it should "eth_getTransactionReceipt pre byzantium" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthTxService: EthTxService = mock[EthTxService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(ethTxService = mockEthTxService)

    val arbitraryValue = 42
    val arbitraryValue1 = 1

    val mockResponse: Right[Nothing, GetTransactionReceiptResponse] = Right(
      GetTransactionReceiptResponse(
        Some(
          TransactionReceiptResponse(
            transactionHash = ByteString(Hex.decode("23" * 32)),
            transactionIndex = 1,
            blockNumber = Fixtures.Blocks.Block3125369.header.number.value,
            blockHash = Fixtures.Blocks.Block3125369.header.hash.value,
            from = Address(arbitraryValue1),
            to = None,
            cumulativeGasUsed = arbitraryValue * 10,
            gasUsed = arbitraryValue,
            contractAddress = Some(Address(arbitraryValue)),
            logs = Seq(
              TxLog(
                logIndex = 0,
                transactionIndex = 1,
                transactionHash = ByteString(Hex.decode("23" * 32)),
                blockHash = Fixtures.Blocks.Block3125369.header.hash.value,
                blockNumber = Fixtures.Blocks.Block3125369.header.number.value,
                address = Address(arbitraryValue),
                data = ByteString(Hex.decode("43" * 32)),
                topics = Seq(ByteString(Hex.decode("44" * 32)), ByteString(Hex.decode("45" * 32)))
              )
            ),
            logsBloom = ByteString(Hex.decode("23" * 32)),
            root = Some(ByteString(Hex.decode("23" * 32))),
            status = None
          )
        )
      )
    )

    mockEthTxService.getTransactionReceipt.expects(*).returning(IO.pure(mockResponse))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getTransactionReceipt",
      List(JString(s"0xb903239f8543d04b5dc1ba6579132b143087c68db1b2168786408fcbce568238"))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // Pre-byzantium receipts carry `root` instead of `status`; otherwise the
    // shape matches post-byzantium (explicit `to: null` for contract creation,
    // `removed` on every log).
    response should haveResult(
      JObject(
        JField("transactionHash", JString("0x" + "23" * 32)),
        JField("transactionIndex", JString("0x1")),
        JField("blockNumber", JString("0x2fb079")),
        JField(
          "blockHash",
          JString("0x" + Hex.toHexString(Fixtures.Blocks.Block3125369.header.hash.value.toArray[Byte]))
        ),
        JField("from", JString("0x0000000000000000000000000000000000000001")),
        JField("to", JNull),
        JField("cumulativeGasUsed", JString("0x1a4")),
        JField("gasUsed", JString("0x2a")),
        JField("contractAddress", JString("0x000000000000000000000000000000000000002a")),
        JField(
          "logs",
          JArray(
            List(
              JObject(
                JField("logIndex", JString("0x0")),
                JField("transactionIndex", JString("0x1")),
                JField("transactionHash", JString("0x" + "23" * 32)),
                JField(
                  "blockHash",
                  JString("0x" + Hex.toHexString(Fixtures.Blocks.Block3125369.header.hash.value.toArray[Byte]))
                ),
                JField("blockNumber", JString("0x2fb079")),
                JField("address", JString("0x000000000000000000000000000000000000002a")),
                JField("data", JString("0x" + "43" * 32)),
                JField("topics", JArray(List(JString("0x" + "44" * 32), JString("0x" + "45" * 32)))),
                JField("removed", JBool(false))
              )
            )
          )
        ),
        JField("logsBloom", JString("0x" + "23" * 32)),
        JField("root", JString("0x" + "23" * 32))
      )
    )

  // go-ethereum TransactionAPI.PendingTransactions: the pool's transactions sent from one of the node's own accounts,
  // as transaction objects. fukuii used to answer every pool transaction's hash.
  "eth_pendingTransactions" should "ask the pool for the keystore accounts' transactions and answer [] when none" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val own: Address = Address("0x00000000000000000000000000000000000000aa")
    personalService.listAccountsFn = _ => IO.pure(Right(ListAccountsResponse(List(own))))
    val mockEthTxService: EthTxService = mock[EthTxService]
    mockEthTxService.pendingTransactionsFrom
      .expects(Set(own))
      .returning(IO.pure(Right(OwnPendingTransactionsResponse(Nil))))
    val jRpcController: JsonRpcController = jsonRpcController.copy(ethTxService = mockEthTxService)

    val request: JsonRpcRequest = JsonRpcRequest("2.0", "eth_pendingTransactions", Some(JArray(Nil)), Some(JInt(1)))

    jRpcController.handleRequest(request).unsafeRunSync() should haveResult(JArray(Nil))

  it should "answer full pending transaction objects: no block fields, a fee-market tx's fee cap as gasPrice" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val key: AsymmetricCipherKeyPair = com.chipprbots.ethereum.crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    val own: Address = Address(key)
    val stx: SignedTransaction = SignedTransaction.sign(
      TransactionWithDynamicFee(
        blockchainConfig.chainId.value,
        5,
        BigInt(2),
        BigInt(30),
        GasAmount(21_000),
        Some(Address(1)),
        7,
        ByteString.empty,
        Nil
      ),
      key,
      Some(blockchainConfig.chainId.value)
    )
    personalService.listAccountsFn = _ => IO.pure(Right(ListAccountsResponse(List(own))))
    val mockEthTxService: EthTxService = mock[EthTxService]
    mockEthTxService.pendingTransactionsFrom
      .expects(Set(own))
      .returning(IO.pure(Right(OwnPendingTransactionsResponse(Seq(TransactionResponse(stx))))))
    val jRpcController: JsonRpcController = jsonRpcController.copy(ethTxService = mockEthTxService)

    val request: JsonRpcRequest = JsonRpcRequest("2.0", "eth_pendingTransactions", Some(JArray(Nil)), Some(JInt(1)))
    val response: JsonRpcResponse = jRpcController.handleRequest(request).unsafeRunSync()

    val JArray(List(txJson)) = response.result.get: @unchecked
    txJson \ "hash" shouldBe encodeAsHex(stx.hash.value)
    txJson \ "from" shouldBe encodeAsHex(own.bytes)
    txJson \ "type" shouldBe JString("0x2")
    txJson \ "nonce" shouldBe JString("0x5")
    txJson \ "gasPrice" shouldBe JString("0x1e") // the fee cap: a pending tx has paid nothing yet
    txJson \ "maxPriorityFeePerGas" shouldBe JString("0x2")
    txJson \ "blockHash" shouldBe JNull
    txJson \ "blockNumber" shouldBe JNull
    txJson \ "transactionIndex" shouldBe JNull

  it should "fail with the keystore's error rather than answer an empty list" taggedAs (UnitTest, RPCTest) in
    (new JsonRpcControllerFixture:
      personalService.listAccountsFn = _ => IO.pure(Left(JsonRpcError.LogicError("keystore unavailable")))
      val mockEthTxService: EthTxService = mock[EthTxService]
      (mockEthTxService.pendingTransactionsFrom).expects(*).never()
      val jRpcController: JsonRpcController = jsonRpcController.copy(ethTxService = mockEthTxService)

      val request: JsonRpcRequest = JsonRpcRequest("2.0", "eth_pendingTransactions", Some(JArray(Nil)), Some(JInt(1)))

      jRpcController.handleRequest(request).unsafeRunSync() should haveError(
        JsonRpcError.LogicError("keystore unavailable")
      )
    )
