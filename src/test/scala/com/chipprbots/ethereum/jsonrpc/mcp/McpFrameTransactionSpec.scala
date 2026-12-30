package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Frame transactions (EIP-8141), delegations at an account, and the search over blocks (B-1302). */
class McpFrameTransactionSpec extends AnyFlatSpec with Matchers:

  private val sender = Address(BigInt("55" * 20, 16))
  private val shop = Address(BigInt("66" * 20, 16))
  private val sponsor = Address(BigInt("77" * 20, 16))

  private val bogota = McpTestConfigs.eth.copy(forkTimestamps =
    McpTestConfigs.eth.forkTimestamps.copy(
      shanghaiTimestamp = Some(0),
      cancunTimestamp = Some(0),
      pragueTimestamp = Some(0),
      osakaTimestamp = Some(0),
      amsterdamTimestamp = Some(0),
      bogotaTimestamp = Some(0)
    )
  )

  private def frame(
      mode: Long,
      target: Option[Address] = None,
      flags: Long = 0,
      value: BigInt = 0,
      data: ByteString = ByteString.empty
  ): Frame = Frame(mode, flags, target, 5000, 700, value, data)

  private val verify = frame(Frame.ModeVerify, flags = Frame.ApproveExecutionAndPayment)
  private def send(flags: Long = 0): Frame =
    frame(Frame.ModeSender, Some(shop), flags, data = ByteString(1, 2, 3, 4, 5))

  private def frames(list: Frame*): FrameTransaction =
    FrameTransaction(11155111, Vector.empty, 3, sender, list.toVector, 1000000, 5, Nil)

  private val moved = TxLogEntry(shop, Seq(ByteString(new Array[Byte](32))), ByteString.empty)
  private def done(status: Int, logs: Int = 0): FrameReceipt =
    FrameReceipt(status, if status == FrameReceipt.Skipped then 0 else 900, 0, Seq.fill(logs)(moved))

  private def shown(
      tx: FrameTransaction,
      receipts: Seq[FrameReceipt],
      payer: Address = sender,
      reasons: Map[Int, String] = Map.empty,
      asked: Boolean = false
  ): McpFrames = McpFrames(tx, Some(FrameTxReceipt(50000, payer, receipts.toVector)), reasons, asked, deps())

  private def deps(rpc: McpRpc = McpRpc.Off): McpDependencies = McpDependencies(
    peerManager = null,
    syncController = null,
    blockchainReader = null,
    blockchainConfig = bogota,
    nodeStatusHolder = new AtomicReference(null),
    transactionMappingStorage = null,
    scheduler = null,
    rpc = rpc
  )

  import FrameReceipt.{Failure, Skipped, Success}

  "The frames" should "be told in order, with who approved the payment" taggedAs (UnitTest, RPCTest) in {
    val seen = shown(frames(verify, send()), Seq(done(Success), done(Success, logs = 2)))
    seen.text should include("Frames: 2, run in this order (2 succeeded)")
    seen.text should include(
      s"0 VERIFY to $sender (the sender itself): success, gas 900 of 5000, state gas 0 of 700, 0 bytes of data, 0 logs, " +
        "may approve execution and payment"
    )
    seen.text should include(
      s"1 SENDER to $shop: success, gas 900 of 5000, state gas 0 of 700, 5 bytes of data, " +
        "selector 0x01020304, 2 logs"
    )
    seen.text should include(s"Payment: by $sender (the sender), approved in frame 0")
    (seen.text should not).include("What Stayed")
    val json = seen.json \ "frames"
    json \ "count" shouldBe JInt(2)
    json \ "paymentApprovedInFrame" shouldBe JInt(0)
    json \ "undone" shouldBe JArray(Nil)
    (json \ "listed")(1) \ "logCount" shouldBe JInt(2)
  }

  they should "say what stayed where one failed" taggedAs (UnitTest, RPCTest) in {
    val seen = shown(
      frames(verify, send(), send()),
      Seq(done(Success), done(Failure), done(Success)),
      reasons = Map(1 -> "\"out of gas\"")
    )
    seen.text should include("(2 succeeded, 1 failed)")
    seen.text should include("0 logs, failed of: \"out of gas\"")
    seen.text should include(
      "What Stayed: nothing of frame 1; what the other 2 did, the fee and the sender's nonce stay"
    )
    seen.notes.mkString should include("not that nothing happened")
    val failed = (seen.json \ "frames" \ "listed")(1)
    failed \ "status" shouldBe JString("failed")
    failed \ "effectsStayed" shouldBe JBool(false)
    failed \ "reason" shouldBe JString("\"out of gas\"")
    shown(frames(verify, send()), Seq(done(Success), done(Failure))).text should include("why is not known")
  }

  they should "take back a whole batch, also what its receipts call a success" taggedAs (UnitTest, RPCTest) in {
    val tx = frames(verify, send(Frame.AtomicBatchFlag), send(Frame.AtomicBatchFlag), send(), send())
    McpFrames.batches(tx.frames) shouldBe Vector(Vector(0), Vector(1, 2, 3), Vector(4))
    val seen = shown(tx, Seq(done(Success), done(Success), done(Failure), done(Skipped), done(Success)))
    seen.text should include(s"1 SENDER to $shop: success, then undone with its batch")
    seen.text should include(s"3 SENDER to $shop: skipped")
    seen.text should include("What Stayed: nothing of frames 1, 2, 3; what the other 2 did")
    seen.json \ "frames" \ "undone" shouldBe JArray(List(JInt(1), JInt(2), JInt(3)))
  }

  they should "name the payer that is not the sender, and a deadline" taggedAs (UnitTest, RPCTest) in {
    val tx = frames(
      frame(Frame.ModeVerify, Some(FrameTransaction.ExpiryVerifier), data = ByteString(new Array[Byte](8))),
      frame(Frame.ModeVerify, flags = Frame.ApproveExecution),
      frame(Frame.ModeVerify, Some(sponsor), flags = Frame.ApprovePayment),
      send()
    )
    val seen = shown(tx, Seq.fill(4)(done(Success)), payer = sponsor)
    seen.text should include(s"Payment: by $sponsor, approved in frame 2")
    seen.text should include("the expiry verifier: the transaction has a deadline")
  }

  they should "name a set-delegate operation" taggedAs (UnitTest, RPCTest) in {
    val data = FrameTransaction.SetDelegateSelector ++ shop.bytes
    val seen = shown(frames(verify, frame(Frame.ModeSender, data = data)), Seq.fill(2)(done(Success)))
    seen.text should include(s"this delegates it to $shop and ends its key's use (EIP-7851)")
  }

  they should "be cut, but never without the one that failed" taggedAs (UnitTest, RPCTest) in {
    val tx = frames(verify +: Seq.fill(63)(send())*)
    val receipts = Seq.tabulate(64)(i => done(if i == 40 then Failure else Success))
    val cut = shown(tx, receipts)
    (cut.json \ "frames" \ "listed").children.size shouldBe 17
    cut.text should include(s"\n    40 SENDER to $shop: failed")
    cut.notes.head shouldBe "47 more frames are not listed: access_list=true shows all of them"
    val all = shown(tx, receipts, reasons = Map(40 -> "x" * 200), asked = true)
    (all.json \ "frames" \ "listed").children.size shouldBe 64
    McpAnswer.Entry(all.text, all.json).size should be < 30000
  }

  they should "say what is not known without a receipt" taggedAs (UnitTest, RPCTest) in {
    val seen = McpFrames(frames(verify, send()), None, Map.empty, asked = false, deps())
    seen.text should include("status unknown, gas limit 5000, state gas limit 700")
    (seen.text should not).include("Payment")
    seen.json \ "frames" \ "undone" shouldBe JNothing
  }

  /** A chain of `blocks`, from number 1 on, each of its transactions with its receipt. */
  private class Chain(blocks: Seq[Seq[(SignedTransaction, Receipt)]], config: BlockchainConfig = bogota)
      extends EphemBlockchainTestSetup:
    private val stored = blocks.zipWithIndex.map { (txs, i) =>
      val header = Fixtures.Blocks.ValidBlock.header.copy(
        number = BlockNumber(i + 1),
        unixTimestamp = Timestamp(System.currentTimeMillis() / 1000 - 100 + i)
      )
      val block = Block(header, BlockBody(txs.map(_._1), Nil))
      blockchainWriter.storeBlock(block).commit()
      blockchainWriter.storeReceipts(header.hash, txs.map(_._2)).commit()
      txs.zipWithIndex.foreach { case ((stx, _), n) =>
        storagesInstance.storages.transactionMappingStorage
          .put(stx.hash.value, TransactionLocation(header.hash.value, n))
          .commit()
      }
      header
    }
    storagesInstance.storages.appStateStorage
      .putBestBlockInfo(BlockInfo(stored.last.hash.value, stored.last.number.value))
      .commit()
    def server(rpc: McpRpc = McpRpc.Off): McpDependencies = deps(rpc).copy(
      blockchainReader = blockchainReader,
      blockchainConfig = config,
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage
    )
    def find(args: (String, JValue)*): McpAnswer =
      FindTransactionsTool.execute(Some(JObject(args.toList)), server()).unsafeRunSync()

  private val signature = ECDSASignature(1, 1, 0)
  private def plain(n: Int, ok: Boolean): (SignedTransaction, Receipt) =
    val tx = LegacyTransaction(n, GasPrice(1), GasAmount(21000), Some(shop), 0, ByteString.empty)
    val outcome = if ok then SuccessOutcome else FailureOutcome
    SignedTransaction(tx, ECDSASignature(1, 1, 27)) ->
      LegacyReceipt(outcome, 21000, BloomFilter(ByteString.empty), Nil)
  private def framed(ok: Boolean): (SignedTransaction, Receipt) =
    val last = done(if ok then Success else Failure)
    SignedTransaction(frames(verify, send()), signature) ->
      FrameTxReceipt(40000, sender, Vector(done(Success), last))

  "get_transaction" should "show a frame transaction as one" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(framed(ok = false))))
    val hash = McpNodeReads.hex(framed(ok = false)._1.hash.value)
    val why = TxFailure(TxFailure.Kind.Frames, "a frame failed", frames = Vector(1 -> "execution reverted: sold out"))
    object Told extends McpRpc:
      private val off = McpRpc.Off
      export off.{failureOf as _, *}
      def failureOf(txHash: ByteString): ServiceResponse[TxFailure] = IO.pure(Right(why))
    def ask(rpc: McpRpc): McpAnswer =
      GetTransactionTool.execute(Some(JObject("hash" -> JString(hash))), chain.server(rpc)).unsafeRunSync()
    val out = ask(Told)
    out.text should include("To: no recipient of its own, each frame has a target: see Frames")
    out.text should include("failed of: \"execution reverted: sold out\" (the contract's words")
    out.structured.get \ "frames" \ "undone" shouldBe JArray(List(JInt(1)))
    out.structured.get \ "status" shouldBe JString("failed")
    ask(McpRpc.Off).text should include("At least one of its frames did not succeed: see its frames")
    val listed = GetBlockTool
      .execute(Some(JObject("transactions" -> JBool(true))), chain.server())
      .unsafeRunSync()
    listed.text should include("runs 2 frames (1 VERIFY, 1 SENDER), type 6 (frames), failed")
  }

  "get_txpool" should "name a frame transaction" taggedAs (UnitTest, RPCTest) in {
    val pending = PendingTransaction(SignedTransactionWithSender(framed(ok = true)._1, sender), 0L)
    GetTxPoolTool.line(pending) should include("nonce 3, runs 2 frames (1 VERIFY, 1 SENDER), 0 wei")
  }

  "find_transactions" should "find by type and by status, newest first" taggedAs (UnitTest, RPCTest) in {
    val chain =
      new Chain(Seq(Seq(framed(ok = true)), Seq(plain(1, ok = false), framed(ok = false)), Seq(plain(2, ok = true))))
    val typed = chain.find("type" -> JString("frames"))
    typed.text should startWith("2 transaction(s) of type 6 in blocks 0 to 3, newest first")
    typed.text.indexOf("Block 2: 1 0x") should (be > 0).and(be < typed.text.indexOf("Block 1: 0 0x"))
    val failed = chain.find("status" -> JString("failed"), "from_block" -> JInt(1)).structured.get
    (failed \ "transactions").children.map(t => (t \ "blockNumber", t \ "index")) shouldBe
      List(JInt(2) -> JInt(1), JInt(2) -> JInt(0))
    failed \ "complete" shouldBe JBool(true)
    val both = chain.find("status" -> JString("failed"), "type" -> JString("6"), "from_block" -> JInt(1))
    (both.structured.get \ "transactions").children.size shouldBe 1
    both.structured.get \ "transactions" \ "frameCount" shouldBe JArray(List(JInt(2)))
  }

  it should "go on where it was cut" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq((0 until 3).map(plain(_, ok = true)), (3 until 5).map(plain(_, ok = true))))
    def page(args: (String, JValue)*): JValue =
      chain.find((args ++ Seq("type" -> JInt(0), "limit" -> JInt(2), "from_block" -> JInt(1)))*).structured.get
    def places(answer: JValue): List[(JValue, JValue)] =
      (answer \ "transactions").children.map(t => (t \ "blockNumber", t \ "index"))
    val first = page()
    places(first) shouldBe List(JInt(2) -> JInt(1), JInt(2) -> JInt(0))
    first \ "complete" shouldBe JBool(false)
    val JObject(next) = first \ "next": @unchecked
    val second = page(next*)
    places(second) shouldBe List(JInt(1) -> JInt(2), JInt(1) -> JInt(1))
    val JObject(after) = second \ "next": @unchecked
    val last = page(after*)
    places(last) shouldBe List(JInt(1) -> JInt(0))
    last \ "next" shouldBe JNothing
  }

  it should "read a bounded number of blocks, and say what it lacks" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(FindTransactionsTool.MaxBlocks + 5)(Nil))
    val out = chain.find("type" -> JString("blobs"), "from_block" -> JInt(1))
    out.structured.get \ "next" \ "to_block" shouldBe JString("5")
    out.text should include("Blocks 1 to 5 were not read")
    // the block 0 was never stored
    chain.find("type" -> JInt(3), "from_block" -> JInt(0), "to_block" -> JInt(4)).text should
      include("does not hold 1 of the 5 blocks read")
  }

  it should "say what to give" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Nil))
    def refused(args: (String, JValue)*): String = the[McpArgumentError].thrownBy(chain.find(args*)).getMessage
    refused() should include("give type, status or both")
    refused("type" -> JInt(5)) should include("6 (frames)")
    refused("status" -> JString("pending")) should include("success or failed")
    refused("type" -> JInt(1), "to_block" -> JInt(9)) should include("above the best block, 1")
  }

  /** One account, whose code is `code`, at the best block. */
  private def account(code: ByteString, held: Boolean = true): McpAnswer =
    object Setup extends EphemBlockchainTestSetup:
      private val world = InMemoryWorldStateProxy.persistStateAndWriteCode(
        InMemoryWorldStateProxy(
          storagesInstance.storages.evmCodeStorage,
          scratchState,
          (_: BigInt) => None,
          UInt256.Zero,
          ByteString(MerklePatriciaTrie.EmptyRootHash),
          noEmptyAccounts = true,
          ethCompatibleStorage = true
        ).saveAccount(sender, Account(UInt256(1), UInt256(5), codeHash = CodeHash(kec256(code)))).saveCode(sender, code)
      )
      private val block =
        Block(Fixtures.Blocks.ValidBlock.header.copy(stateRoot = TrieRoot(world.stateRootHash)), BlockBody.empty)
      holdState(block)
      storagesInstance.storages.appStateStorage
        .putBestBlockInfo(BlockInfo(block.header.hash.value, block.header.number.value))
        .commit()
      val reader: BlockchainReader = blockchainReader
    object Codes extends McpRpc:
      private val off = McpRpc.Off
      export off.{codeOf as _, *}
      def codeOf(hash: ByteString): Option[ByteString] = Option.when(held && hash == kec256(code))(code)
    GetAccountTool
      .execute(Some(JObject("address" -> JString(sender.toString))), deps(Codes).copy(blockchainReader = Setup.reader))
      .unsafeRunSync()

  "get_account" should "say to whom an account delegates, and whether its key counts" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val delegated = account(SetCodeTransaction.addressToDelegation(shop))
    delegated.text should include(s"Has Code: yes, a delegation (EIP-7702): it runs the code of $shop")
    delegated.text should include("keeps its key")
    val keyless = account(SetCodeTransaction.addressToEcdsaDisabledDelegation(shop))
    keyless.text should include(s"a delegation (EIP-7851): it runs the code of $shop, and its key is disabled")
    keyless.text should include("ecrecover does not give this address for the key's signatures (EIP-8151)")
    keyless.structured.get \ "delegation" \ "keyDisabled" shouldBe JBool(true)
    keyless.structured.get \ "hasCode" shouldBe JBool(true)
    val contract = account(ByteString(1, 2, 3))
    contract.text should include("Has Code: yes\n")
    contract.structured.get \ "delegation" shouldBe JNothing
    contract.structured.get \ "codeBytes" shouldBe JInt(3)
    account(ByteString(1, 2, 3), held = false).text should include("whether it is a delegation (EIP-7702) is not known")
  }

  "The fork schedule" should "say in words what Bogota does to keys" taggedAs (UnitTest, RPCTest) in {
    val told = McpForkSummaries.of("Bogota").get
    told should include("give up its secp256k1 key for the code it delegates to (EIP-7851)")
    told should include("unless the account vouches for the signature (EIP-8151)")
  }
