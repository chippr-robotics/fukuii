package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.json4s.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.FenceSignal

/** The Engine API while the node is fenced (spec 023 S5b-3, B-829): every `engine_*` method that reads or moves the
  * chain answers -32021 "ingest is fenced", never a payload status, and asks nothing of the service; the capability
  * exchange and the client version are still answered; with the fence down every answer is what it was. And the
  * payload-build state the unfence clears: every payload built is forgotten, and a getPayload for one answers that it
  * is unknown rather than waiting.
  */
// scalastyle:off magic.number
class EngineApiFenceSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private trait Setup extends EphemBlockchainTestSetup:

    implicit override def blockchainConfig: BlockchainConfig =
      initBlockchainConfig
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
        .withUpdatedForkBlocks(
          _.copy(
            londonBlockNumber = BigInt(1),
            olympiaGasLimitElasticity = Some(BaseFeeCalculator.ElasticityMultiplier)
          )
        )

    override lazy val vm: VMImpl = new VMImpl
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

    lazy val blockExec = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    lazy val engineApi = new EngineApiService(blockchainReader, blockchainWriter, blockExec, forkChoiceManager, None)(
      using
      blockchainConfig,
      typedScheduler
    )

    val fence = new FenceSignal
    lazy val controller = new EngineApiController(engineApi, None, blockchainConfig, fence)
    // the same service, with no fence: what the node answered before
    lazy val unfenced = new EngineApiController(engineApi, None, blockchainConfig)

    val genesisHeader: BlockHeader = BlockHeader(
      parentHash = BlockHash(ByteString(new Array[Byte](32))),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty.Zero,
      number = BlockNumber(0),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(1000),
      extraData = ByteString.empty,
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
    )

    blockchainWriter.storeBlock(Block(genesisHeader, BlockBody(Nil, Nil))).commit()
    blockchainWriter.storeReceipts(genesisHeader.hash, Nil).commit()
    blockchainWriter.storeChainWeight(genesisHeader.hash, ChainWeight.zero).commit()
    storagesInstance.storages.appStateStorage.putBestBlockNumber(0).commit()

    private val zero32 = "0x" + "00" * 32
    private def hex(bytes: ByteString): String = "0x" + com.chipprbots.ethereum.utils.Hex.toHexString(bytes.toArray)

    /** engine_forkchoiceUpdatedV1 on genesis, asking for a payload. */
    val forkChoiceWithAttributes: JsonRpcRequest = JsonRpcRequest(
      "2.0",
      "engine_forkchoiceUpdatedV1",
      Some(
        JArray(
          List(
            JObject(
              "headBlockHash" -> JString(hex(genesisHeader.hash.value)),
              "safeBlockHash" -> JString(zero32),
              "finalizedBlockHash" -> JString(zero32)
            ),
            JObject(
              "timestamp" -> JString(s"0x${(genesisHeader.unixTimestamp.toLong + 1).toHexString}"),
              "prevRandao" -> JString("0x" + "42" * 32),
              "suggestedFeeRecipient" -> JString("0x" + "00" * 20)
            )
          )
        )
      ),
      Some(JInt(1))
    )

    def call(on: EngineApiController, method: String, params: List[JValue] = Nil): JsonRpcResponse =
      on.handleRequest(JsonRpcRequest("2.0", method, Some(JArray(params)), Some(JInt(7)))).unsafeRunSync()

    def payloadIdOf(response: JsonRpcResponse): ByteString =
      response.result.map(_ \ "payloadId") match
        case Some(JString(id)) => ByteString(com.chipprbots.ethereum.utils.Hex.decode(id.drop(2)))
        case other             => fail(s"no payloadId in $response ($other)")

  "The Engine API controller, while the node is fenced" should {

    "refuse every engine_* method that reads or moves the chain with -32021, never a payload status" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      fence.raise() shouldBe true
      val methods: Seq[String] = Seq(
        "engine_newPayloadV1",
        "engine_newPayloadV3",
        "engine_newPayloadV4",
        "engine_forkchoiceUpdatedV1",
        "engine_forkchoiceUpdatedV3",
        "engine_getPayloadV1",
        "engine_getPayloadV4",
        "engine_getBlobsV1",
        "engine_getPayloadBodiesByHashV1",
        "engine_getPayloadBodiesByRangeV1"
      )
      methods.foreach { method =>
        val response = call(controller, method)
        withClue(s"$method: ") {
          response.result shouldBe None
          response.error shouldBe Some(JsonRpcError.IngestFenced)
          response.id shouldBe JInt(7)
        }
      }

    "ask nothing of the service: a fork choice with attributes moves nothing and builds no payload" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      fence.raise()
      val headBefore = forkChoiceManager.getRequestedHeadBlockHash
      val response: JsonRpcResponse = controller.handleRequest(forkChoiceWithAttributes).unsafeRunSync()
      response.error shouldBe Some(JsonRpcError.IngestFenced)
      engineApi.payloadsHeld shouldBe 0
      forkChoiceManager.getRequestedHeadBlockHash shouldBe headBefore

    "still answer the capability exchange and the client version" taggedAs (UnitTest, ConsensusTest) in new Setup:
      fence.raise()
      call(controller, "engine_getClientVersionV1").error shouldBe None
      call(controller, "engine_exchangeCapabilities", List(JArray(List(JString("engine_newPayloadV1"))))).error shouldBe
        None
      EngineApiController.refusedWhileFenced("eth_blockNumber") shouldBe false

    "answer as before once the fence is lowered" taggedAs (UnitTest, ConsensusTest) in new Setup:
      fence.raise()
      fence.lower() shouldBe true
      // a malformed request answers what the unfenced controller answers
      call(controller, "engine_getPayloadV1") shouldBe call(unfenced, "engine_getPayloadV1")
      call(controller, "engine_forkchoiceUpdatedV1") shouldBe call(unfenced, "engine_forkchoiceUpdatedV1")
      // and a fork choice with attributes builds a payload
      val built: JsonRpcResponse = controller.handleRequest(forkChoiceWithAttributes).unsafeRunSync()
      built.error shouldBe None
      payloadIdOf(built).size shouldBe 8
      engineApi.payloadsHeld shouldBe 1
  }

  // B-1149 (beacon B2): a consensus client that finds its execution client failing may send it no fork choice, and a
  // fork choice is what ends the wait
  "The engine port, while an archive waits for its operator," should {
    "answer eth_syncing with the sync of a node below its head, never with an error" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      var held: Option[com.chipprbots.ethereum.jsonrpc.EthInfoService.SyncingStatus] =
        Some(com.chipprbots.ethereum.jsonrpc.EthInfoService.SyncingStatus(39, 39, 41, 0, 0))
      val port = new EngineApiController(engineApi, None, blockchainConfig, syncingWhileHeld = () => held)
      val answer: JsonRpcResponse = call(port, "eth_syncing")
      answer.error shouldBe None
      answer.result shouldBe Some(
        JObject(
          "startingBlock" -> JString("0x27"),
          "currentBlock" -> JString("0x27"),
          "highestBlock" -> JString("0x29")
        )
      )
      // a hold that ends as it is asked about: one answer, of the one look at it
      val looks = new java.util.concurrent.atomic.AtomicInteger(0)
      val ending = new EngineApiController(
        engineApi,
        None,
        blockchainConfig,
        syncingWhileHeld = () => held.filter(_ => looks.getAndIncrement() == 0)
      )
      call(ending, "eth_syncing") shouldBe answer
      looks.get shouldBe 1
      held = None
      call(port, "eth_syncing") shouldBe call(unfenced, "eth_syncing")
  }

  "EngineApiService.clearPayloadBuildState" should {

    "forget every payload built, so a getPayload for one answers that it is unknown" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val id: ByteString = payloadIdOf(controller.handleRequest(forkChoiceWithAttributes).unsafeRunSync())
      engineApi.getPayload(id).unsafeRunSync().isRight shouldBe true
      // served once: its answer is remembered
      engineApi.resolvePayload(id).unsafeRunSync().isRight shouldBe true
      engineApi.clearPayloadBuildState() shouldBe 1
      engineApi.payloadsHeld shouldBe 0
      engineApi.getPayload(id).unsafeRunSync().isLeft shouldBe true
      engineApi.resolvePayload(id).unsafeRunSync().isLeft shouldBe true
      // that answer, for an id now unknown, is remembered as any served answer is, and forgotten with the rest
      engineApi.clearPayloadBuildState() shouldBe 1
      engineApi.clearPayloadBuildState() shouldBe 0
      // and a payload is built again for the same attributes
      payloadIdOf(controller.handleRequest(forkChoiceWithAttributes).unsafeRunSync()) shouldBe id
      engineApi.getPayload(id).unsafeRunSync().isRight shouldBe true
  }
