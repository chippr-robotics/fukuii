package com.chipprbots.ethereum.testmode

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit

import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthBlocksJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.JsonMethodsImplicits.encodeAsHex
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** B-719: test mode's eth_getBlockByNumber / eth_getBlockByHash, read the way retesteth reads them.
  *
  * retesteth's `EthGetBlockBy` (ethereum/retesteth develop `949f9b2`, `testStructures/types/RPC/EthGetBlockBy.cpp`)
  * requires the keys in [[RetestethRequired]], `totalDifficulty` among them, and each full transaction carries
  * `blockHash`, `blockNumber`, `from`, `hash` and `transactionIndex` (`SubElements/EthGetBlockByTransaction.cpp`), plus
  * the signed fields its `readTransaction` reads. Test mode runs an ETH-family chain (B-707), whose standard read path
  * omits `totalDifficulty`; the test-mode wrapper keeps it.
  */
class TestEthBlockServiceWrapperSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global

  private val RetestethRequired: Seq[String] = Seq(
    "logsBloom",
    "miner",
    "difficulty",
    "extraData",
    "gasUsed",
    "hash",
    "number",
    "parentHash",
    "receiptsRoot",
    "stateRoot",
    "timestamp",
    "transactionsRoot",
    "sha3Uncles",
    "size",
    "totalDifficulty",
    "uncles",
    "transactions"
  )

  private val TransactionRequired: Seq[String] = Seq(
    "blockHash",
    "blockNumber",
    "from",
    "hash",
    "transactionIndex",
    "nonce",
    "gasPrice",
    "gas",
    "to",
    "value",
    "input",
    "v",
    "r",
    "s"
  )

  "test mode's eth_getBlockByNumber" should "encode the block in retesteth's shape, totalDifficulty included" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val json: JValue = EthBlocksJsonMethodsImplicits.eth_getBlockByNumber.encodeJson(
      testModeService
        .getBlockByNumber(BlockByNumberRequest(BlockParam.WithNumber(blockNumber), fullTxs = true))
        .unsafeRunSync()
        .toOption
        .get
    )
    assertRetestethShape(json)
  )

  "test mode's eth_getBlockByHash" should "encode the block in retesteth's shape, totalDifficulty included" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val json: JValue = EthBlocksJsonMethodsImplicits.eth_getBlockByHash.encodeJson(
      testModeService
        .getByBlockHash(BlockByBlockHashRequest(block.header.hash.value, fullTxs = true))
        .unsafeRunSync()
        .toOption
        .get
    )
    assertRetestethShape(json)
  )

  it should "answer an unknown hash with an error, not null" taggedAs (UnitTest, RPCTest) in (new TestSetup:
    val unknown = Fixtures.Blocks.DaoForkBlock.header.hash.value
    testModeService
      .getByBlockHash(BlockByBlockHashRequest(unknown, fullTxs = true))
      .unsafeRunSync()
      .left
      .toOption
      .get shouldBe a[JsonRpcError]
  )

  it should "give a block with no stored chain weight a total difficulty, never null (retesteth reads a string)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val unweighted: Block = Block(Fixtures.Blocks.DaoForkBlock.header, Fixtures.Blocks.DaoForkBlock.body)
    blockchainWriter.storeBlock(unweighted).commit()
    val json: JValue = EthBlocksJsonMethodsImplicits.eth_getBlockByHash.encodeJson(
      testModeService
        .getByBlockHash(BlockByBlockHashRequest(unweighted.header.hash.value, fullTxs = false))
        .unsafeRunSync()
        .toOption
        .get
    )
    // No parent weight is stored either: its own difficulty.
    (json \ "totalDifficulty") shouldBe encodeAsHex(unweighted.header.difficulty.value)
  )

  "the standard ETH-family read path" should "still omit totalDifficulty (execution-apis)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    val standard = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue, blockchainConfig = ethConfig)
    val json: JValue = EthBlocksJsonMethodsImplicits.eth_getBlockByNumber.encodeJson(
      standard
        .getBlockByNumber(BlockByNumberRequest(BlockParam.WithNumber(blockNumber), fullTxs = true))
        .unsafeRunSync()
        .toOption
        .get
    )
    (json \ "totalDifficulty") shouldBe JNothing
    (json \ "hash") shouldBe encodeAsHex(block.header.hash.value)
  )

  class TestSetup extends EphemBlockchainTestSetup:
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(mock[PoWBlockGenerator])
    override lazy val miningConfig = MiningConfigs.miningConfig

    val ethConfig: BlockchainConfig = blockchainConfig.copy(networkType = NetworkType.ETH)

    val block: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val blockNumber: BigInt = block.header.number.value
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(BigInt("123456789"))

    blockchainWriter
      .storeBlock(block)
      .and(blockchainWriter.storeChainWeight(BlockHash(block.header.hash.value), weight))
      .commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, blockNumber)

    lazy val testModeService =
      new TestEthBlockServiceWrapper(blockchain, blockchainReader, mining, blockQueue, ethConfig)

    def assertRetestethShape(json: JValue): Unit =
      val keys = json match
        case JObject(fields) => fields.map(_._1).toSet
        case other           => fail(s"not a block object: $other")
      RetestethRequired.foreach(key => withClue(s"$key: ")(keys should contain(key)))
      (json \ "totalDifficulty") shouldBe JString("0x75bcd15") // 123456789
      (json \ "hash") shouldBe encodeAsHex(block.header.hash.value)
      val txs = json \ "transactions" match
        case JArray(items) => items
        case other         => fail(s"transactions is not an array: $other")
      txs should have size block.body.transactionList.size.toLong
      txs.foreach { tx =>
        val txKeys = tx match
          case JObject(fields) => fields.map(_._1).toSet
          case other           => fail(s"not a full transaction: $other")
        TransactionRequired.foreach(key => withClue(s"transaction $key: ")(txKeys should contain(key)))
        (tx \ "blockHash") shouldBe encodeAsHex(block.header.hash.value)
        (tx \ "from") should not be JNull
      }
