package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostCancun
import com.chipprbots.ethereum.jsonrpc.TestService.*
import com.chipprbots.ethereum.jsonrpc.mcp.GetTransactionTool
import com.chipprbots.ethereum.jsonrpc.mcp.McpNotFound
import com.chipprbots.ethereum.jsonrpc.mcp.McpTestConfigs
import com.chipprbots.ethereum.jsonrpc.mcp.TransactionByHashResource
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testmode.TestModeComponentsProvider
import com.chipprbots.ethereum.testmode.TestModeNode
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.ByteStringUtils

/** B-507: the MCP transaction tool and resource and `test_getLogHash` follow a tx lookup only to a canonical block (as
  * `eth_getTransactionByHash` does, B-495).
  */
class CanonicalTxLookupReadersSpec extends AnyFlatSpec with Matchers:

  private class Setup extends EphemBlockchainTestSetup:
    val block: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    val txHash: ByteString = block.body.transactionList.head.hash.value
    val hashHex: String = ByteStringUtils.hash2string(txHash)
    val logEntry: TxLogEntry = TxLogEntry(Address(1), Seq(ByteString(1)), ByteString(2))
    val receipt: Receipt = LegacyReceipt(HashOutcome(ByteString("r")), 42, BloomFilter(ByteString.empty), Seq(logEntry))

    def storeCanonicalWithLookup(): Unit =
      blockchainWriter.storeBlock(block).commit()
      blockchainWriter.storeReceipts(block.header.hash, Seq(receipt)).commit()
      storagesInstance.storages.transactionMappingStorage
        .put(txHash, TransactionMappingStorage.TransactionLocation(block.header.hash.value, 0))
        .commit()

    /** A sibling at the same height takes the canonical number-to-hash entry; the lookup still names `block`. */
    def reorgAway(): Unit =
      val sibling = Block(block.header.copy(extraData = ByteString("sibling")), BlockBody(Nil, Nil))
      blockchainWriter.storeBlock(sibling).commit()
      blockchainReader.getBlockHeaderByNumber(block.header.number.value).map(_.hash) shouldBe Some(sibling.header.hash)

    lazy val mcp: McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = blockchainReader,
      blockchainConfig = blockchainConfig,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = null: Scheduler
    )

    lazy val testService = new TestService(
      null: BlockchainImpl,
      blockchainReader,
      null: BlockchainWriter,
      null: ActorRef[PendingTransactionsManager.Command],
      MiningConfigs.miningConfig,
      null: TestModeComponentsProvider,
      storagesInstance.storages.transactionMappingStorage,
      null: TestModeNode,
      null: Scheduler
    )(using IORuntime.global)

    def tool(): String =
      GetTransactionTool.execute(Some(JObjectHash(hashHex)), mcp).map(_.text).unsafeRunSync()(using IORuntime.global)
    def resource(): JValue = TransactionByHashResource.read(hashHex, mcp).unsafeRunSync()(using IORuntime.global)
    def logHash(): ByteString =
      testService.getLogHash(GetLogHashRequest(txHash)).unsafeRunSync()(using IORuntime.global).toOption.get.logHash

  private def JObjectHash(h: String) =
    org.json4s.JsonAST.JObject("hash" -> JString(h))

  private val emptyLogHash: ByteString = new Setup().testService
    .getLogHash(GetLogHashRequest(ByteString(1)))
    .unsafeRunSync()(using IORuntime.global)
    .toOption
    .get
    .logHash

  "get_transaction" should "find a transaction whose block is canonical" taggedAs (UnitTest, RPCTest) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    val out = s.tool()
    out should include("Transaction Found")
    out should include(ByteStringUtils.hash2string(s.block.header.hash.value))
    val tx = s.block.body.transactionList.head.tx
    // the receipt's 42 gas at the transaction's own price (B-1279)
    out should include("Type: 0 (legacy)")
    out should include("Gas Used: 42")
    out should include(s"Fee Paid: ${tx.gasPrice.value * 42} wei")
  }

  // B-1279: a block with a base fee of 10 wei and a blob base fee of 19 wei (e^(10,000,000 / 3,338,477) = 19.99, cut).
  // The amounts are worked out by hand from EIP-1559, EIP-4844 and EIP-8141, not with the node's own functions
  private class FeeSetup(tx: Transaction, gasUsed: Int) extends EphemBlockchainTestSetup:
    private val zero = ByteString(new Array[Byte](32))
    private val stx = tx match
      case _: FrameTransaction => SignedTransaction(tx, TxSignature.FrameProofs)
      case _ => SignedTransaction(tx, TxSignature.Ecdsa(ECDSASignature(BigInt(1), BigInt(1), BigInt(0))))
    private val receipt: Receipt =
      val legacy = LegacyReceipt(SuccessOutcome, gasUsed, BloomFilter(ByteString.empty), Nil)
      tx match
        case _: FrameTransaction =>
          FrameTxReceipt(gasUsed, Address(8), Vector(FrameReceipt(FrameReceipt.Success, gasUsed, 0, Nil)))
        case _: BlobTransaction => Type03Receipt(legacy)
        case _                  => Type02Receipt(legacy)
    private val block = Block(
      Fixtures.Blocks.Block3125369.header.copy(extraFields = HefPostCancun(10, zero, 0, 10000000, zero)),
      BlockBody(Seq(stx), Nil)
    )
    blockchainWriter.storeBlock(block).commit()
    blockchainWriter.storeReceipts(block.header.hash, Seq(receipt)).commit()
    storagesInstance.storages.transactionMappingStorage
      .put(stx.hash.value, TransactionMappingStorage.TransactionLocation(block.header.hash.value, 0))
      .commit()
    private val deps: McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = blockchainReader,
      blockchainConfig = McpTestConfigs.eth,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = null: Scheduler
    )
    val shown: String =
      GetTransactionTool
        .execute(Some(JObjectHash(ByteStringUtils.hash2string(stx.hash.value))), deps)
        .map(_.text)
        .unsafeRunSync()(using IORuntime.global)

  private val blobHash = BlobVersionedHash(ByteString(1.toByte +: new Array[Byte](31)))

  it should "show the fee an EIP-1559 transaction paid, by its tip or by its cap" taggedAs (UnitTest, RPCTest) in {
    def fee(maxFee: BigInt): String =
      new FeeSetup(
        TransactionWithDynamicFee(1, 0, 3, maxFee, GasAmount(50000), Some(Address(1)), 0, ByteString.empty, Nil),
        42000
      ).shown
    fee(maxFee = 100) should include("Fee Paid: 546000 wei") // 42,000 * (10 + 3)
    fee(maxFee = 12) should include("Fee Paid: 504000 wei") // 42,000 * 12
  }

  it should "add the blobs to the fee of a blob transaction" taggedAs (UnitTest, RPCTest) in {
    val tx = BlobTransaction(
      1,
      0,
      3,
      100,
      GasAmount(21000),
      Some(Address(1)),
      0,
      ByteString.empty,
      Nil,
      1000,
      List(blobHash, blobHash)
    )
    val out = new FeeSetup(tx, 21000).shown
    out should include("Blobs: 2, at 19 wei per blob gas")
    out should include("Fee Paid: 5253736 wei") // 21,000 * 13 + 2 * 131,072 * 19
  }

  it should "show the fee the payer of a frame transaction paid" taggedAs (UnitTest, RPCTest) in {
    // its gas limit: 12,000 + 475 for the frame + the frame's 5,000 = 17,475
    def fee(maxFee: BigInt, blobs: List[BlobVersionedHash] = Nil): String =
      val frame = Frame(Frame.ModeSender, 0, None, 5000, 0, 0, ByteString.empty)
      new FeeSetup(FrameTransaction(1, Vector.empty, 0, Address(7), Vector(frame), maxFee, 5, blobs), 15000).shown
    fee(maxFee = 1000000) should include("Fee Paid: 225000 wei") // 15,000 * (10 + 5)
    // 131,072 * 19 more for the blob
    fee(maxFee = 10000000, blobs = List(blobHash)) should include("Fee Paid: 2715368 wei")
    // 12 a gas over the gas limit: base 150,000, and of the full tip of 75,000 what the maximum leaves, 59,700
    val tight = fee(maxFee = 209700)
    tight should include("Fee Paid: 209700 wei")
    // the payer need not be the sender, and the maximum is one of the whole transaction
    (tight should include).regex(s"Fee Paid: .*, by ${Address(8)}")
    tight should include(s"From: ${Address(7)}")
    tight should include("Max Fee, whole transaction: 209700 wei")
  }

  it should "report not found when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    s.reorgAway()
    s.tool() should include("Transaction not found")
  }

  "fukuii://tx/{hash}" should "find a transaction whose block is canonical" taggedAs (UnitTest, RPCTest) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    val found = s.resource()
    (found \ "transactionIndex") shouldBe JInt(0)
    (found \ "feePaidWei") shouldBe JString((s.block.body.transactionList.head.tx.gasPrice.value * 42).toString)
  }

  it should "report not found when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    s.reorgAway()
    the[McpNotFound].thrownBy(s.resource()).getMessage shouldBe s"Transaction not found: 0x${s.hashHex}"
  }

  "test_getLogHash" should "hash the logs of a transaction whose block is canonical" taggedAs (UnitTest, RPCTest) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    s.logHash() should not be emptyLogHash
  }

  it should "answer the empty-log hash when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val s = new Setup
    s.storeCanonicalWithLookup()
    s.reorgAway()
    s.logHash() shouldBe emptyLogHash
  }
