package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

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
import org.scalatest.prop.TableFor1
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.Progress
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.GetUncleCountByBlockHashResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.GetUncleCountByBlockNumberResponse
import com.chipprbots.ethereum.jsonrpc.EthFilterService.*
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthUserService.*
import com.chipprbots.ethereum.jsonrpc.FilterManager.LogFilterLogs
import com.chipprbots.ethereum.jsonrpc.PersonalService.*
import com.chipprbots.ethereum.jsonrpc.ProofService.GetProofRequest
import com.chipprbots.ethereum.jsonrpc.ProofService.GetProofResponse
import com.chipprbots.ethereum.jsonrpc.ProofService.ProofAccount
import com.chipprbots.ethereum.jsonrpc.ProofService.StorageProofKey
import com.chipprbots.ethereum.jsonrpc.ProofService.StorageValueProof
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.OptionNoneToJNullSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.QuantitiesSerializer
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers.UnformattedDataJsonSerializer
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.ommers.OmmersPool.Ommers
import com.chipprbots.ethereum.testing.ActorsTesting.syncStatusAutoPilot
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager

// scalastyle:off magic.number
class JsonRpcControllerEthSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with JRCMatchers
    with ScalaCheckPropertyChecks
    with org.scalamock.scalatest.MockFactory
    with JsonRpcControllerTestSupport
    with ScalaFutures
    with Eventually:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit private val actorTestKitImpl: org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit = testKit

  implicit val formats: Formats = DefaultFormats.preservingEmptyValues + OptionNoneToJNullSerializer +
    QuantitiesSerializer + UnformattedDataJsonSerializer

  it should "eth_protocolVersion" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("eth_protocolVersion")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult("0x3f")

  it should "handle eth_chainId" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val request: JsonRpcRequest = newJsonRpcRequest("eth_chainId")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    response should haveStringResult("0x3d")

  it should "handle eth_blockNumber request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val bestBlockNumber = 10
    blockchainWriter.saveBestKnownBlocks(BlockHash(ByteString.empty), bestBlockNumber)

    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("eth_blockNumber")
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult(s"0xa")

  it should "eth_syncing" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    syncingController.setAutoPilot(
      syncStatusAutoPilot(SyncProtocol.Status.Syncing(999, Progress(200, 10000), Some(Progress(100, 144))))
    )

    val rpcRequest: JsonRpcRequest = JsonRpcRequest("2.0", "eth_syncing", None, Some(1))

    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveObjectResult(
      "startingBlock" -> "0x3e7",
      "currentBlock" -> "0xc8",
      "highestBlock" -> "0x2710",
      "knownStates" -> "0x90",
      "pulledStates" -> "0x64"
    )

  it should "handle eth_getBlockByHash request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val blockWeight: ChainWeight = ChainWeight.zero.increase(blockToRequest.header)

    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(blockToRequest.header.hash, blockWeight))
      .commit()

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockByHash",
      List(JString(s"0x${blockToRequest.header.hashAsHexString}"), JBool(false))
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedBlockResponse: JValue =
      Extraction.decompose(BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight)))

    response should haveResult(expectedBlockResponse)

  it should "handle eth_getBlockByHash request (block with treasuryOptOut)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest = blockWithTreasuryOptOut
    val blockWeight: ChainWeight = ChainWeight.zero.increase(blockToRequest.header)

    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(blockToRequest.header.hash, blockWeight))
      .commit()

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockByHash",
      List(JString(s"0x${blockToRequest.header.hashAsHexString}"), JBool(false))
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedBlockResponse: JValue =
      Extraction.decompose(BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight)))

    response should haveResult(expectedBlockResponse)

  it should "handle eth_getBlockByNumber request" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val blockWeight: ChainWeight = ChainWeight.zero.increase(blockToRequest.header)

    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(blockToRequest.header.hash, blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockByNumber",
      List(JString(s"0x${Hex.toHexString(blockToRequest.header.number.value.toByteArray)}"), JBool(false))
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedBlockResponse: JValue =
      Extraction.decompose(BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight)))

    response should haveResult(expectedBlockResponse)

  it should "handle eth_getBlockByNumber request (block with treasuryOptOut)" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val blockToRequest = blockWithTreasuryOptOut
    val blockWeight: ChainWeight = ChainWeight.zero.increase(blockToRequest.header)

    blockchainWriter
      .storeBlock(blockToRequest)
      .and(blockchainWriter.storeChainWeight(blockToRequest.header.hash, blockWeight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBlockByNumber",
      List(JString(s"0x${Hex.toHexString(blockToRequest.header.number.value.toByteArray)}"), JBool(false))
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedBlockResponse: JValue =
      Extraction.decompose(BlockResponse(blockToRequest, fullTxs = false, weight = Some(blockWeight)))

    response should haveResult(expectedBlockResponse)

  it should "handle eth_getUncleByBlockHashAndIndex request" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val uncle = Fixtures.Blocks.DaoForkBlock.header
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, BlockBody(Nil, Seq(uncle)))

    blockchainWriter.storeBlock(blockToRequest).commit()

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getUncleByBlockHashAndIndex",
      List(
        JString(s"0x${blockToRequest.header.hashAsHexString}"),
        JString(s"0x${Hex.toHexString(BigInt(0).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedUncleBlockResponse: JValue = Extraction
      .decompose(BlockResponse(uncle, None, pendingBlock = false))
      .removeField {
        case ("transactions", _) => true
        case _                   => false
      }

    response should haveResult(expectedUncleBlockResponse)

  it should "handle eth_getUncleByBlockNumberAndIndex request" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val uncle = Fixtures.Blocks.DaoForkBlock.header
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, BlockBody(Nil, Seq(uncle)))

    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getUncleByBlockNumberAndIndex",
      List(
        JString(s"0x${Hex.toHexString(blockToRequest.header.number.value.toByteArray)}"),
        JString(s"0x${Hex.toHexString(BigInt(0).toByteArray)}")
      )
    )
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    val expectedUncleBlockResponse: JValue = Extraction
      .decompose(BlockResponse(uncle, None, pendingBlock = false))
      .removeField {
        case ("transactions", _) => true
        case _                   => false
      }

    response should haveResult(expectedUncleBlockResponse)

  it should "eth_getWork" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Just record the fact that this is going to be called, we do not care about the returned value
    val seed: String = s"""0x${"00" * 32}"""
    val target = "0x1999999999999999999999999999999999999999999999999999999999999999"
    val headerPowHash: String = s"0x${Hex.toHexString(kec256(BlockHeader.getEncodedWithoutNonce(blockHeader)))}"

    blockchainWriter.save(parentBlock, Nil, ChainWeight.zero.increase(parentBlock.header), true)
    blockGenerator.setGenerateBlockResult(
      PendingBlockAndState(PendingBlock(Block(blockHeader, BlockBody(Nil, Nil)), Nil), fakeWorld)
    )

    // Set up AutoPilot to respond immediately when messages are received
    pendingTransactionsManager.setAutoPilot(
      com.chipprbots.ethereum.testing.ActorsTesting
        .ptmAutoPilot(PendingTransactionsManager.PendingTransactionsResponse(Nil))
    )

    ommersPool.setAutoPilot(
      new org.apache.pekko.testkit.TestActor.AutoPilot:
        def run(sender: org.apache.pekko.actor.ActorRef, msg: Any): org.apache.pekko.testkit.TestActor.AutoPilot =
          msg match
            case OmmersPool.GetOmmers(_, replyTo) => replyTo ! Ommers(Nil)
            case _                                => ()
          org.apache.pekko.testkit.TestActor.KeepRunning
    )

    val request: JsonRpcRequest = newJsonRpcRequest("eth_getWork")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    // eth_getWork returns [powhash, seed, target, blockNumber] — the trailing
    // block-number element matches geth's implementation (added recently so
    // mining pools can detect pivots).
    response should haveResult(
      JArray(
        List(
          JString(headerPowHash),
          JString(seed),
          JString(target),
          JString("0x2")
        )
      )
    )

  it should "eth_getWork when fail to get ommers and transactions" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    // Test that when actors timeout, the service handles it gracefully and returns empty lists
    val seed: String = s"""0x${"00" * 32}"""
    val target = "0x1999999999999999999999999999999999999999999999999999999999999999"
    val headerPowHash: String = s"0x${Hex.toHexString(kec256(BlockHeader.getEncodedWithoutNonce(blockHeader)))}"

    blockchainWriter.save(parentBlock, Nil, ChainWeight.zero.increase(parentBlock.header), true)
    blockGenerator.setGenerateBlockResult(
      PendingBlockAndState(PendingBlock(Block(blockHeader, BlockBody(Nil, Nil)), Nil), fakeWorld)
    )

    // Don't set up AutoPilot - let the actors timeout and verify error handling returns empty lists
    val request: JsonRpcRequest = newJsonRpcRequest("eth_getWork")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    // eth_getWork returns [powhash, seed, target, blockNumber] — the trailing
    // block-number element matches geth's implementation (added recently so
    // mining pools can detect pivots).
    response should haveResult(
      JArray(
        List(
          JString(headerPowHash),
          JString(seed),
          JString(target),
          JString("0x2")
        )
      )
    )

  it should "eth_submitWork" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Just record the fact that this is going to be called, we do not care about the returned value
    val nonce: String = s"0x0000000000000001"
    val mixHash: String = s"""0x${"01" * 32}"""
    val headerPowHash: String = "02" * 32

    // eth_submitWork checks the seal first (B-621); this test records the call, so the seal passes
    (() => validators.blockHeaderValidator)
      .expects()
      .returns(com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed.blockHeaderValidator)
      .anyNumberOfTimes()

    blockGenerator.getPreparedFn = hash =>
      if hash == ByteString(Hex.decode(headerPowHash)) then
        Some(PendingBlock(Block(blockHeader, BlockBody(Nil, Nil)), Nil))
      else None

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_submitWork",
      List(
        JString(nonce),
        JString(s"0x$headerPowHash"),
        JString(mixHash)
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveBooleanResult(true)

  it should "eth_submitHashrate" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Just record the fact that this is going to be called, we do not care about the returned value
    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_submitHashrate",
      List(
        JString(s"0x${"0" * 61}500"),
        JString(s"0x59daa26581d0acd1fce254fb7e85952f4c09d0915afd33d3886cd914bc7d283c")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveBooleanResult(true)

  it should "eth_hashrate" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Just record the fact that this is going to be called, we do not care about the returned value
    val request: JsonRpcRequest = newJsonRpcRequest("eth_hashrate")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x0")

  it should "eth_gasPrice" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    private val block: Block =
      Block(Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(42)), Fixtures.Blocks.Block3125369.body)
    blockchainWriter.storeBlock(block).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    val request: JsonRpcRequest = newJsonRpcRequest("eth_gasPrice")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x4a817c800")

  it should "eth_call" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthInfoService: EthInfoService = mock[EthInfoService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethInfoService = mockEthInfoService)

    mockEthInfoService.call.expects(*).returning(IO.pure(Right(CallResponse(ByteString("asd")))))

    val json: List[JValue] = List(
      JObject(
        "from" -> "0xabbb6bebfa05aa13e908eaa492bd7a8343760477",
        "to" -> "0xda714fe079751fa7a1ad80b76571ea6ec52a446c",
        "gas" -> "0x12",
        "gasPrice" -> "0x123",
        "value" -> "0x99",
        "data" -> "0xFF44"
      ),
      JString("latest")
    )
    val rpcRequest: JsonRpcRequest = newJsonRpcRequest("eth_call", json)
    val response: JsonRpcResponse = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

    response should haveStringResult("0x617364")

  // Spec 018 Track C, C2b: eth_call executes on a block's state and changes nothing, so when the state moves under it
  // the request is run again. eth_getCode reads once through a retry of its own; a fault that escapes it is answered.
  it should "run eth_call again when the state moved under it, and answer a state that is not held" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
    import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
    import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
    val mockEthInfoService: EthInfoService = mock[EthInfoService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethInfoService = mockEthInfoService)

    val block: BlockRef = BlockRef(ByteString(Array.fill[Byte](32)(7)), 9, ByteString(Array.fill[Byte](32)(1)))
    var runs = 0
    mockEthInfoService.call
      .expects(*)
      .returning(IO {
        runs += 1
        if runs < 3 then throw new StaleStateViewException(block, 2, 6, "the disk moved on")
        Right(CallResponse(ByteString("asd")))
      })

    val call: JsonRpcRequest = newJsonRpcRequest(
      "eth_call",
      List(JObject("to" -> "0xda714fe079751fa7a1ad80b76571ea6ec52a446c", "data" -> "0xFF44"), JString("latest"))
    )
    jsonRpcController.handleRequest(call).unsafeRunSync() should haveStringResult("0x617364")
    runs shouldBe 3

    mockEthInfoService.call
      .expects(*)
      .returning(IO.raiseError(new StateUnavailable("the state of block 9 is not held")))
    jsonRpcController.handleRequest(call).unsafeRunSync() should haveError(JsonRpcError.StateNotHeld)

  it should "eth_estimateGas" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthInfoService: EthInfoService = mock[EthInfoService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethInfoService = mockEthInfoService)

    mockEthInfoService.estimateGas
      .expects(*)
      .anyNumberOfTimes()
      .returning(IO.pure(Right(EstimateGasResponse(2310))))

    val callObj: JObject = JObject(
      "from" -> "0xabbb6bebfa05aa13e908eaa492bd7a8343760477",
      "to" -> "0xda714fe079751fa7a1ad80b76571ea6ec52a446c",
      "gas" -> "0x12",
      "gasPrice" -> "0x123",
      "value" -> "0x99",
      "data" -> "0xFF44"
    )
    val callObjWithoutData: JValue = callObj.replace(List("data"), "")

    val table: TableFor1[List[JValue]] = Table(
      "Requests",
      List(callObj, JString("latest")),
      List(callObj),
      List(callObjWithoutData)
    )

    forAll(table) { json =>
      val rpcRequest = newJsonRpcRequest("eth_estimateGas", json)
      val response = jsonRpcController.handleRequest(rpcRequest).unsafeRunSync()

      response should haveStringResult("0x906")
    }

  it should "eth_getCode" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    mockEthUserService.getCode
      .expects(*)
      .returning(IO.pure(Right(GetCodeResponse(ByteString(Hex.decode("FFAA22"))))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getCode",
      List(
        JString(s"0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D"),
        JString(s"latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0xffaa22")

  it should "eth_getUncleCountByBlockNumber" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // MIGRATION: Scala 3 scalamock macro drops Option[ForkChoiceManager] type arg — use concrete stub
    val mockEthBlocksService: EthBlocksService = new EthBlocksService(null, null, null, null):
      override def getUncleCountByBlockNumber(
          req: EthBlocksService.GetUncleCountByBlockNumberRequest
      ): ServiceResponse[GetUncleCountByBlockNumberResponse] =
        IO.pure(Right(GetUncleCountByBlockNumberResponse(2)))
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethBlocksService = mockEthBlocksService)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getUncleCountByBlockNumber",
      List(
        JString(s"0x12")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x2")

  it should "eth_getUncleCountByBlockHash " taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // MIGRATION: Scala 3 scalamock macro drops Option[ForkChoiceManager] type arg — use concrete stub
    val mockEthBlocksService: EthBlocksService = new EthBlocksService(null, null, null, null):
      override def getUncleCountByBlockHash(
          req: EthBlocksService.GetUncleCountByBlockHashRequest
      ): ServiceResponse[GetUncleCountByBlockHashResponse] =
        IO.pure(Right(GetUncleCountByBlockHashResponse(3)))
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethBlocksService = mockEthBlocksService)

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getUncleCountByBlockHash",
      List(
        JString(s"0x7dc64cb9d8a95763e288d71088fe3116e10dbff317c09f7a9bd5dd6974d27d20")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x3")

  it should "eth_coinbase " taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Just record the fact that this is going to be called, we do not care about the returned value
    val request: JsonRpcRequest = newJsonRpcRequest("eth_coinbase")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x000000000000000000000000000000000000002a")

  it should "eth_getBalance" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    mockEthUserService.getBalance
      .expects(*)
      .returning(IO.pure(Right(GetBalanceResponse(17))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBalance",
      List(
        JString(s"0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D"),
        JString(s"latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x11")

  it should "return error with custom error data in eth_getBalance" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    mockEthUserService.getBalance
      .expects(*)
      .returning(IO.pure(Left(JsonRpcError.NodeNotFound)))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getBalance",
      List(
        JString(s"0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D"),
        JString(s"latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveError(JsonRpcError.NodeNotFound)

  it should "eth_getStorageAt" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    mockEthUserService.getStorageAt
      .expects(*)
      .returning(IO.pure(Right(GetStorageAtResponse(ByteString("response")))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getStorageAt",
      List(
        JString(s"0x7B9Bc474667Db2fFE5b08d000F1Acc285B2Ae47D"),
        JString(s"0x01"),
        JString(s"latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // eth_getStorageAt's result is a 32-byte storage slot value; short values
    // are left-padded with zeros per the JSON-RPC DATA convention.
    val raw: Array[Byte] = ByteString("response").toArray[Byte]
    val padded: Array[Byte] = Array.fill[Byte](32 - raw.length)(0) ++ raw
    response should haveResult(JString("0x" + Hex.toHexString(padded)))

  it should "eth_getStorageValues" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    val addressStr = "0x7dcd17433742f4c0ca53122ab541d0ba67fc27df"
    val slotZero = "0x0000000000000000000000000000000000000000000000000000000000000000"
    val expectedDecodedRequest: GetStorageValuesRequest = GetStorageValuesRequest(
      Seq(StorageValuesEntry(addressStr, Address(addressStr), Seq(BigInt(0)))),
      BlockParam.Latest
    )

    mockEthUserService.getStorageValues
      .expects(expectedDecodedRequest)
      .returning(
        IO.pure(
          Right(GetStorageValuesResponse(Map(addressStr -> Seq(ByteString(Hex.decode("38"))))))
        )
      )

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getStorageValues",
      List(
        JObject(List(addressStr -> JArray(List(JString(slotZero))))),
        JString("latest")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveObjectResult(
      addressStr -> JArray(
        List(JString("0x0000000000000000000000000000000000000000000000000000000000000038"))
      )
    )

  it should "eth_getStorageValues with the block parameter omitted defaults to latest" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mockEthUserService: EthUserService = mock[EthUserService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethUserService = mockEthUserService)

    val addressStr = "0x7dcd17433742f4c0ca53122ab541d0ba67fc27df"
    val slotZero = "0x0000000000000000000000000000000000000000000000000000000000000000"
    val expectedDecodedRequest: GetStorageValuesRequest = GetStorageValuesRequest(
      Seq(StorageValuesEntry(addressStr, Address(addressStr), Seq(BigInt(0)))),
      BlockParam.Latest
    )

    mockEthUserService.getStorageValues
      .expects(expectedDecodedRequest)
      .returning(
        IO.pure(
          Right(GetStorageValuesResponse(Map(addressStr -> Seq(ByteString(Hex.decode("38"))))))
        )
      )

    // Only one params array element (the requests map) — no block parameter at all.
    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getStorageValues",
      List(JObject(List(addressStr -> JArray(List(JString(slotZero))))))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveObjectResult(
      addressStr -> JArray(
        List(JString("0x0000000000000000000000000000000000000000000000000000000000000038"))
      )
    )

  it should "eth_getStorageValues with an empty request map returns an invalid params error" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getStorageValues",
      List(JObject(Nil), JString("latest"))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveError(JsonRpcError.InvalidParams("empty request"))

  it should "eth_baseFee" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    // Test network config has no olympia-block-number set (defaults to Long.MaxValue) — EIP-1559 base
    // fees haven't activated on this chain, so the honest answer is 0x0, not a fabricated InitialBaseFee.
    val request: JsonRpcRequest = newJsonRpcRequest("eth_baseFee")

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x0")

  it should "eth_capabilities" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val request: JsonRpcRequest = newJsonRpcRequest("eth_capabilities")

    val bestBlock = blockchainReader.getBestBlock
    val expectedHeadNumber: String =
      "0x" + bestBlock.map(_.header.number.value).getOrElse(BigInt(0)).toString(16)
    val expectedHeadHash: String =
      "0x" + Hex.toHexString(
        bestBlock.map(_.header.hash.value).getOrElse(ByteString(new Array[Byte](32))).toArray[Byte]
      )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // Fixture's ethBlocksService uses ArchivePruning (the EthBlocksService default) — every resource is
    // fully retained, so no resource carries a deleteStrategy.
    response should haveObjectResult(
      "head" -> JObject("number" -> JString(expectedHeadNumber), "hash" -> JString(expectedHeadHash)),
      "state" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0")),
      "tx" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0")),
      "logs" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0")),
      "receipts" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0")),
      "blocks" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0")),
      "stateproofs" -> JObject("disabled" -> JBool(false), "oldestBlock" -> JString("0x0"))
    )

  it should "eth_sign" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:

    personalService.signFn = _ => IO.pure(Right(SignResponse(sig)))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_sign",
      List(
        JString(s"0x9b2055d370f73ec7d8a03e965129118dc8f5bf83"),
        JString(s"0xdeadbeaf")
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult(
      "0xa3f20717a250c2b0b729b7e5becbff67fdaef7e0699da4de7ca5895b02a170a12d887fd3b17bfdce3481f10bea41f45ba9f709d39ce8325427b57afcfc994cee1b"
    )

  it should "eth_newFilter" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.newFilter
      .expects(*)
      .returning(IO.pure(Right(NewFilterResponse(123))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_newFilter",
      List(
        JObject(
          "fromBlock" -> "0x0",
          "toBlock" -> "latest",
          "address" -> "0x2B5A350698C91E684EB08c10F7e462f761C0e681",
          "topics" -> JArray(List(JNull, "0x00000000000000000000000000000000000000000000000000000000000001c8"))
        )
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x7b")

  it should "eth_newBlockFilter" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.newBlockFilter
      .expects(*)
      .returning(IO.pure(Right(NewFilterResponse(999))))

    val request: JsonRpcRequest = JsonRpcRequest(
      "2.0",
      "eth_newBlockFilter",
      Some(JArray(List())),
      Some(JInt(1))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x3e7")

  it should "eth_newPendingTransactionFilter" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.newPendingTransactionFilter
      .expects(*)
      .returning(IO.pure(Right(NewFilterResponse(2))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_newPendingTransactionFilter",
      Nil
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveStringResult("0x2")

  it should "eth_uninstallFilter" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.uninstallFilter
      .expects(*)
      .returning(IO.pure(Right(UninstallFilterResponse(true))))

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_uninstallFilter",
      List(JString("0x1"))
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveBooleanResult(true)

  it should "eth_getFilterChanges" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.getFilterChanges
      .expects(*)
      .returning(
        IO.pure(
          Right(
            GetFilterChangesResponse(
              FilterManager.LogFilterChanges(
                Seq(
                  FilterManager.TxLog(
                    logIndex = 0,
                    transactionIndex = 0,
                    transactionHash = ByteString(Hex.decode("123ffa")),
                    blockHash = ByteString(Hex.decode("123eeaa22a")),
                    blockNumber = 99,
                    address = Address("0x123456"),
                    data = ByteString(Hex.decode("ff33")),
                    topics = Seq(ByteString(Hex.decode("33")), ByteString(Hex.decode("55")))
                  )
                )
              )
            )
          )
        )
      )

    val request: JsonRpcRequest =
      newJsonRpcRequest("eth_getFilterChanges", List(JString("0x1")))

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // `removed` is required by the eth_getLogs/eth_getFilterChanges JSON-RPC
    // spec (defaults to false for current-chain logs; true for reorged-out logs).
    response should haveResult(
      JArray(
        List(
          JObject(
            "logIndex" -> JString("0x0"),
            "transactionIndex" -> JString("0x0"),
            "transactionHash" -> JString("0x123ffa"),
            "blockHash" -> JString("0x123eeaa22a"),
            "blockNumber" -> JString("0x63"),
            "address" -> JString("0x0000000000000000000000000000000000123456"),
            "data" -> JString("0xff33"),
            "topics" -> JArray(List(JString("0x33"), JString("0x55"))),
            "removed" -> JBool(false)
          )
        )
      )
    )

  it should "decode and encode eth_getProof request and response" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val address = "0x7F0d15C7FAae65896648C8273B6d7E43f58Fa842"

    val request: JsonRpcRequest = JsonRpcRequest(
      jsonrpc = "2.0",
      method = "eth_getProof",
      params = Some(
        JArray(
          List(
            JString(address),
            JArray(List(JString("0x56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
            JString("latest")
          )
        )
      ),
      id = Some(JInt(1))
    )

    val expectedDecodedRequest: GetProofRequest = GetProofRequest(
      address = Address(address),
      storageKeys = List(
        StorageProofKey(
          BigInt("39309028074332508661983559455579427211983204215636056653337583610388178777121"),
          fixed32 = true
        )
      ),
      blockNumber = BlockParam.Latest
    )
    val expectedEncodedResponse: GetProofResponse = GetProofResponse(
      ProofAccount(
        address = Address(address),
        accountProof = Seq(ByteString(Hex.decode("1234"))),
        balance = BigInt(0x0),
        codeHash = ByteString(Hex.decode("123eeaa22a")),
        nonce = 0,
        storageHash = ByteString(Hex.decode("1a2b3c")),
        storageProof = Seq(
          StorageValueProof(
            key = StorageProofKey(42),
            value = BigInt(2000),
            proof = Seq(
              ByteString(Hex.decode("dead")),
              ByteString(Hex.decode("beef"))
            )
          )
        )
      )
    )

    // setup
    val mockEthProofService: EthProofService = mock[EthProofService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(proofService = mockEthProofService)
    mockEthProofService.getProof
      .expects(expectedDecodedRequest)
      .returning(IO.pure(Right(expectedEncodedResponse)))

    // when
    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()

    // then — EIP-1186 requires the account `address` in the proof response.
    response should haveObjectResult(
      "address" -> JString(address.toLowerCase),
      "accountProof" -> JArray(
        List(
          JString("0x1234")
        )
      ),
      "balance" -> JString("0x0"),
      "codeHash" -> JString("0x123eeaa22a"),
      "nonce" -> JString("0x0"),
      "storageHash" -> JString("0x1a2b3c"),
      "storageProof" -> JArray(
        List(
          JObject(
            "key" -> JString("0x2a"),
            "proof" -> JArray(
              List(
                JString("0xdead"),
                JString("0xbeef")
              )
            ),
            "value" -> JString("0x7d0")
          )
        )
      )
    )

  it should "return error with custom error data in eth_getProof" taggedAs (
    UnitTest,
    RPCTest
  ) in new JsonRpcControllerFixture:
    val mockEthProofService: EthProofService = mock[EthProofService]
    override val jsonRpcController: JsonRpcController = super.jsonRpcController.copy(proofService = mockEthProofService)

    mockEthProofService.getProof
      .expects(*)
      .returning(IO.pure(Left(JsonRpcError.NodeNotFound)))

    val request: JsonRpcRequest =
      newJsonRpcRequest(
        "eth_getProof",
        List(
          JString("0x7F0d15C7FAae65896648C8273B6d7E43f58Fa842"),
          JArray(List(JString("0x56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
          JString("latest")
        )
      )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveError(JsonRpcError.NodeNotFound)

  it should "eth_getFilterLogs" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.getFilterLogs
      .expects(*)
      .returning(
        IO.pure(
          Right(
            GetFilterLogsResponse(
              FilterManager.BlockFilterLogs(
                Seq(
                  ByteString(Hex.decode("1234")),
                  ByteString(Hex.decode("4567")),
                  ByteString(Hex.decode("7890"))
                )
              )
            )
          )
        )
      )

    val request: JsonRpcRequest =
      newJsonRpcRequest("eth_getFilterLogs", List(JString("0x1")))

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    response should haveResult(JArray(List(JString("0x1234"), JString("0x4567"), JString("0x7890"))))

  it should "eth_getLogs" taggedAs (UnitTest, RPCTest) in new JsonRpcControllerFixture:
    val mockEthFilterService: EthFilterService = mock[EthFilterService]
    override val jsonRpcController: JsonRpcController =
      super.jsonRpcController.copy(ethFilterService = mockEthFilterService)

    mockEthFilterService.getLogs
      .expects(*)
      .returning(
        IO.pure(
          Right(
            GetLogsResponse(
              LogFilterLogs(
                Seq(
                  FilterManager.TxLog(
                    logIndex = 0,
                    transactionIndex = 0,
                    transactionHash = ByteString(Hex.decode("123ffa")),
                    blockHash = ByteString(Hex.decode("123eeaa22a")),
                    blockNumber = 99,
                    address = Address("0x123456"),
                    data = ByteString(Hex.decode("ff33")),
                    topics = Seq(ByteString(Hex.decode("33")), ByteString(Hex.decode("55")))
                  )
                )
              )
            )
          )
        )
      )

    val request: JsonRpcRequest = newJsonRpcRequest(
      "eth_getLogs",
      List(
        JObject(
          "fromBlock" -> "0x0",
          "toBlock" -> "latest",
          "address" -> "0x2B5A350698C91E684EB08c10F7e462f761C0e681",
          "topics" -> JArray(List(JNull, "0x00000000000000000000000000000000000000000000000000000000000001c8"))
        )
      )
    )

    val response: JsonRpcResponse = jsonRpcController.handleRequest(request).unsafeRunSync()
    // `removed` is required by the eth_getLogs/eth_getFilterChanges JSON-RPC
    // spec (defaults to false for current-chain logs; true for reorged-out logs).
    response should haveResult(
      JArray(
        List(
          JObject(
            "logIndex" -> JString("0x0"),
            "transactionIndex" -> JString("0x0"),
            "transactionHash" -> JString("0x123ffa"),
            "blockHash" -> JString("0x123eeaa22a"),
            "blockNumber" -> JString("0x63"),
            "address" -> JString("0x0000000000000000000000000000000000123456"),
            "data" -> JString("0xff33"),
            "topics" -> JArray(List(JString("0x33"), JString("0x55"))),
            "removed" -> JBool(false)
          )
        )
      )
    )
