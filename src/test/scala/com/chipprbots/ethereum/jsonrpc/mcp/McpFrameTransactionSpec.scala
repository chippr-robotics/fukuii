package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.parse
import org.json4s.native.JsonMethods.render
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
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Role
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.FrameDefaultCode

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

  private val rules = EvmConfig.forBlock(1, Timestamp(1), bogota)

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
  ): McpFrames = McpFrames(tx, Some(FrameTxReceipt(50000, payer, receipts.toVector)), reasons, asked, deps(), rules)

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

  /** `json` as a client gets it, without the fields that are not there. */
  private def sent(json: JValue): JValue = parse(compact(render(json)))

  /** A frame from the sender to itself, as the tools show it: its line, its entry and the notes. */
  private def toItself(data: ByteString, target: Option[Address] = None): (String, JValue, String) =
    val seen = shown(frames(verify, frame(Frame.ModeSender, target, data = data)), Seq.fill(2)(done(Success)))
    (
      seen.text.linesIterator.find(_.startsWith("    1 ")).get,
      (seen.json \ "frames" \ "listed")(1),
      seen.notes.mkString("\n")
    )
  private def bytes(size: Int, of: Int): ByteString = ByteString(Array.fill(size)(of.toByte))

  they should "name a set-delegate operation" taggedAs (UnitTest, RPCTest) in {
    val data = ByteString(FrameDefaultCode.SetDelegateSelector) ++ shop.bytes
    for target <- Seq(None, Some(sender)) do
      val (line, entry, notes) = toItself(data, target)
      line should include(s"set-delegate, which has it run the code of $shop and ends the use of its key (EIP-7851)")
      (line should not).include("selector")
      sent(entry \ "operation") shouldBe JObject(
        "name" -> JString("set-delegate"),
        "delegate" -> JString(shop.toString)
      )
      entry \ "selector" shouldBe JNothing
      notes should include("hold where the sender had no code or was a keyed account")
  }

  they should "name a set-key operation, with the verifier and the key" taggedAs (UnitTest, RPCTest) in {
    val selector = ByteString(FrameDefaultCode.SetKeySelector)
    val lean = bytes(40, 0xab)
    val (line, entry, _) = toItself(selector ++ FrameTransaction.LeanSphincsVerifier.bytes ++ lean)
    line should include(
      s"set-key, which makes the key 0x${"ab" * 40} under the verifier ${FrameTransaction.LeanSphincsVerifier} (the " +
        "leanSPHINCS verifier) its only key"
    )
    sent(entry \ "operation") shouldBe JObject(
      "name" -> JString("set-key"),
      "verifier" -> JString(FrameTransaction.LeanSphincsVerifier.toString),
      "verifierIs" -> JString("the leanSPHINCS verifier"),
      "key" -> JString("0x" + "ab" * 40)
    )
    val secp =
      toItself(selector ++ FrameTransaction.Secp256k1Verifier.bytes ++ FrameTransaction.addressKey(sponsor))
    secp._1 should include(s"makes the key of address $sponsor under")
    secp._2 \ "operation" \ "keyAddress" shouldBe JString(sponsor.toString)
  }

  they should "name a vouch operation" taggedAs (UnitTest, RPCTest) in {
    val (line, entry, _) = toItself(ByteString(FrameDefaultCode.VouchSelector) ++ bytes(32, 0xaa) ++ bytes(32, 0xbb))
    line should include(
      s"vouch, which sets its vouch for the ecrecover input of hash 0x${"aa" * 32} to 0x${"bb" * 32} (EIP-8565)"
    )
    sent(entry \ "operation") shouldBe JObject(
      "name" -> JString("vouch"),
      "inputHash" -> JString("0x" + "aa" * 32),
      "value" -> JString("0x" + "bb" * 32)
    )
  }

  they should "name no operation where there is none" taggedAs (UnitTest, RPCTest) in {
    val setDelegate = ByteString(FrameDefaultCode.SetDelegateSelector) ++ shop.bytes
    val wrong = Seq(
      setDelegate ++ ByteString(0),
      setDelegate.take(20),
      ByteString(FrameDefaultCode.SetKeySelector) ++ bytes(20 + 31, 1),
      ByteString(FrameDefaultCode.SetKeySelector) ++ bytes(20 + 65, 1),
      ByteString(FrameDefaultCode.VouchSelector) ++ bytes(63, 1),
      ByteString(3) ++ bytes(20, 1),
      ByteString.empty
    )
    for data <- wrong do
      val (_, entry, notes) = toItself(data)
      entry \ "operation" shouldBe JNothing
      (notes should not).include("Set-delegate")
    toItself(setDelegate, Some(shop))._2 \ "operation" shouldBe JNothing
    McpFrames.operation(frame(Frame.ModeVerify, data = setDelegate), sender, rules) shouldBe None
    // before the fork that has them
    McpFrames.operation(
      frame(Frame.ModeSender, data = setDelegate),
      sender,
      EvmConfig.forBlock(1, Timestamp(1), McpTestConfigs.eth)
    ) shouldBe None
  }

  private def proof(verifier: Address, key: ByteString, message: ByteString, size: Int): Frame =
    frame(Frame.ModeProof, Some(verifier), data = FrameTransaction.encodeClaim(key, message) ++ bytes(size, 7))

  they should "show what a proof frame proves" taggedAs (UnitTest, RPCTest) in {
    val tx = frames(
      proof(FrameTransaction.Secp256k1Verifier, FrameTransaction.addressKey(sender), bytes(32, 0), 65),
      proof(FrameTransaction.LeanSphincsVerifier, bytes(40, 0xcd), bytes(40, 0), 6772),
      proof(FrameTransaction.Secp256k1Verifier, FrameTransaction.addressKey(sponsor), bytes(32, 0xee), 65),
      verify
    )
    val seen = shown(tx, Seq.fill(4)(done(Success)))
    seen.text should include(s"proves that the key of address $sender signed this transaction, by a proof of 65 bytes")
    seen.text should include(s"proves that the key 0x${"cd" * 40} signed this transaction, by a proof of 6772 bytes")
    seen.text should include(s"proves that the key of address $sponsor signed the message 0x${"ee" * 32}, by a proof")
    val hash = McpNodeReads.hex(FrameTransaction.signatureHash40(tx))
    seen.text should include(s"Signature Hash: $hash")
    seen.json \ "frames" \ "signatureHash" shouldBe JString(hash)
    val listed = seen.json \ "frames" \ "listed"
    sent(listed(0) \ "claim") shouldBe JObject(
      "keyAddress" -> JString(sender.toString),
      "signsThisTransaction" -> JBool(true),
      "messageBytes" -> JInt(32),
      "proofBytes" -> JInt(65)
    )
    listed(1) \ "claim" \ "messageBytes" shouldBe JInt(40)
    listed(2) \ "claim" \ "signsThisTransaction" shouldBe JBool(false)
    listed(2) \ "claim" \ "message" shouldBe JString("0x" + "ee" * 32)
    listed(3) \ "claim" shouldBe JNothing
  }

  they should "fit an answer with their claims and operations, however many" taggedAs (UnitTest, RPCTest) in {
    val claimed = Seq.fill(32)(proof(shop, bytes(64, 0xcd), bytes(64, 0xee), 65))
    val setKeys = Seq.fill(31)(
      frame(Frame.ModeSender, data = ByteString(FrameDefaultCode.SetKeySelector) ++ shop.bytes ++ bytes(64, 0xab))
    )
    val seen = shown(frames((claimed :+ verify) ++ setKeys*), Seq.fill(64)(done(Success)), asked = true)
    McpAnswer.Entry(seen.text + seen.notes.mkString, seen.json).size should be < McpAnswer.MaxChars - 4000
    seen.text should include(s"the key 0x${"cd" * 8}... (64 bytes) signed the message 0x${"ee" * 8}... (64 bytes)")
    seen.notes.mkString should include("eth_getTransactionByHash gives them whole")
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
    val seen = McpFrames(frames(verify, send()), None, Map.empty, asked = false, deps(), rules)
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
    out.text should include("Failure: of its frames these failed: 1. Why is told at each (the contract's words: data")
    out.text should include("failed of: \"execution reverted: sold out\"")
    out.structured.get \ "frames" \ "undone" shouldBe JArray(List(JInt(1)))
    out.structured.get \ "status" shouldBe JString("failed")
    ask(McpRpc.Off).text should include("At least one of its frames did not succeed: see its frames")
    val listed = GetBlockTool
      .execute(Some(JObject("transactions" -> JBool(true))), chain.server())
      .unsafeRunSync()
    listed.text should include("runs 2 frames (1 VERIFY, 1 SENDER), type 6 (frames), failed")
  }

  it should "stay within an answer's size, however many frames failed" taggedAs (UnitTest, RPCTest) in {
    val target = Address(BigInt("ff" * 20, 16))
    val calls = Seq.fill(63)(
      frame(Frame.ModeSender, Some(target), Frame.AtomicBatchFlag, BigInt(10).pow(30), ByteString(new Array[Byte](99)))
        .copy(executionLimit = 1000000000, stateLimit = 1000000000)
    )
    val tx = SignedTransaction(frames(verify +: calls.init :+ send()*), signature)
    val receipt = FrameTxReceipt(40000, sender, done(Success) +: Vector.fill(63)(done(Failure)))
    val chain = new Chain(Seq(Seq(tx -> receipt)))
    val reasons = (1 to 63).toVector.map(i => i -> s"execution reverted: no. $i ${"\\ why " * 80}".take(400))
    object Told extends McpRpc:
      private val off = McpRpc.Off
      export off.{failureOf as _, *}
      def failureOf(txHash: ByteString): ServiceResponse[TxFailure] =
        IO.pure(Right(TxFailure(TxFailure.Kind.Frames, "a frame failed", frames = reasons)))
    def ask(asked: Boolean): McpAnswer =
      val args = JObject("hash" -> JString(McpNodeReads.hex(tx.hash.value)), "access_list" -> JBool(asked))
      GetTransactionTool.execute(Some(args), chain.server(Told)).unsafeRunSync()
    for (asked, listed) <- Seq(false -> 32, true -> 64) do
      val out = ask(asked)
      val json = out.structured.get
      out.text.length should be < McpAnswer.MaxChars
      compact(render(json)).length should be < McpAnswer.MaxChars
      (json \ "frames" \ "listed").children.size shouldBe listed
      for told <- Seq(out.text, compact(render(json))) do "reverted: no. 7 ".r.findAllIn(told).size shouldBe 1
    ask(asked = false).text should include(
      "32 more frames are not listed, of which 32 failed: access_list=true shows all of them"
    )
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

  private def places(answer: McpAnswer): List[(JValue, JValue)] =
    (answer.structured.get \ "transactions").children.map(t => (t \ "blockNumber", t \ "index"))

  /** The answer and all those after it, each asked for with nothing but the `next` of the one before. */
  private def followed(chain: Chain, first: McpAnswer): List[McpAnswer] =
    first :: (first.structured.get \ "next" match
      case JObject(next) => followed(chain, chain.find(next*))
      case _             => Nil
    )

  it should "go on where it was cut, over the whole range asked for" taggedAs (UnitTest, RPCTest) in {
    // more blocks than the default range, so that a page that forgot where the range begins would lose some
    val chain =
      new Chain((1 to 130).map(n => if n % 10 == 1 then (0 until 3).map(i => plain(3 * n + i, ok = i != 1)) else Nil))
    val asked = Seq("type" -> JInt(0), "status" -> JString("success"), "from_block" -> JInt(1))
    val whole = chain.find((asked :+ ("limit" -> JInt(100)))*)
    places(whole) should have size 26
    whole.structured.get \ "complete" shouldBe JBool(true)
    val pages = followed(chain, chain.find((asked :+ ("limit" -> JInt(5)))*))
    pages.map(places(_).size) shouldBe List(5, 5, 5, 5, 5, 1)
    pages.flatMap(places) shouldBe places(whole)
    pages.map(_.structured.get \ "complete") shouldBe List.fill(5)(JBool(false)) :+ JBool(true)
    pages.head.text should include("and from_block 1 for the next ones")
  }

  it should "go on where its time was up" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain((1 to 130).map(n => if n % 10 == 1 then Seq(plain(n, ok = true)) else Nil))
    val asked = List("type" -> JInt(0), "from_block" -> JInt(1))
    // each reading of the clock is 100 ms after the last: the first is the start, and 8 s are over at the 80th block
    def slowly(args: List[(String, JValue)]): McpAnswer =
      var read = 0
      val clock = IO { read += 1; (read * 100).millis }
      FindTransactionsTool.find(Some(JObject(args)), chain.server(), clock).unsafeRunSync()
    val first = slowly(asked)
    first.structured.get \ "fromBlock" shouldBe JInt(52)
    first.text should include("Blocks 1 to 51 were not read")
    val JObject(next) = first.structured.get \ "next": @unchecked
    val rest = slowly(next)
    rest.structured.get \ "complete" shouldBe JBool(true)
    places(first) ++ places(rest) shouldBe places(chain.find(asked*))
  }

  it should "take 'latest' for the head it read, though a block comes meanwhile" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(Seq(plain(1, ok = true))))
    val headers = (1 to 3).map(n => chain.blockchainReader.getBlockHeaderByNumber(n).get)
    var read = 1
    val moving = new BlockchainReader(
      chain.storagesInstance.storages.blockHeadersStorage,
      chain.storagesInstance.storages.blockBodiesStorage,
      chain.storagesInstance.storages.blockNumberMappingStorage,
      chain.storagesInstance.storages.receiptStorage,
      chain.storagesInstance.storages.appStateStorage,
      chain.storagesInstance.storages.chainWeightStorage,
      chain.storagesInstance.storages.blockAccessListStorage
    ):
      override def getBestBlockHeader: Option[BlockHeader] =
        read += 1; headers.lift(read - 1)
    val out = FindTransactionsTool
      .execute(
        Some(JObject("type" -> JInt(0), "to_block" -> JString("latest"), "from_block" -> JInt(1))),
        chain.server().copy(blockchainReader = moving)
      )
      .unsafeRunSync()
    out.structured.get \ "toBlock" shouldBe JInt(2)
    read shouldBe 2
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
  private def account(
      code: ByteString,
      held: Boolean = true,
      words: Seq[ByteString] = Nil,
      readable: Boolean = true
  ): McpAnswer =
    object Setup extends EphemBlockchainTestSetup:
      private val empty =
        InMemoryWorldStateProxy(
          storagesInstance.storages.evmCodeStorage,
          scratchState,
          (_: BigInt) => None,
          UInt256.Zero,
          ByteString(MerklePatriciaTrie.EmptyRootHash),
          noEmptyAccounts = true,
          ethCompatibleStorage = true
        ).saveAccount(sender, Account(UInt256(1), UInt256(5), codeHash = CodeHash(kec256(code)))).saveCode(sender, code)
      private val storage = words.zipWithIndex.foldLeft(empty.getStorage(sender)) { case (s, (word, i)) =>
        s.store(FrameDefaultCode.KeySlot.toBigInt + i, UInt256(word).toBigInt)
      }
      private val world = InMemoryWorldStateProxy.persistStateAndWriteCode(empty.saveStorage(sender, storage))
      private val block =
        Block(Fixtures.Blocks.ValidBlock.header.copy(stateRoot = TrieRoot(world.stateRootHash)), BlockBody.empty)
      holdState(block)
      storagesInstance.storages.appStateStorage
        .putBestBlockInfo(BlockInfo(block.header.hash.value, block.header.number.value))
        .commit()
      val reader: BlockchainReader = blockchainReader
      private val ledger = new StxLedger(blockchainReader, storagesInstance.storages.evmCodeStorage, null, this)
      val node: McpRpc.Node =
        new McpRpc.Node(Role.Ingest, null, null, null, null, null, null, ledger)(using null, 1.second)
    object Codes extends McpRpc:
      private val off = McpRpc.Off
      export off.{codeOf as _, storageAt as _, *}
      def storageAt(header: BlockHeader, address: Address, slots: Seq[BigInt]): Option[Seq[ByteString]] =
        if readable then Setup.node.storageAt(header, address, slots) else None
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
    contract.text should include("Has Code: yes\n  Code Size: 3 bytes\n")
    contract.structured.get \ "delegation" shouldBe JNothing
    contract.structured.get \ "codeBytes" shouldBe JInt(3)
    account(ByteString(1, 2, 3), held = false).text should include("whether it is a delegation (EIP-7702) is not known")
  }

  /** The words a set-key operation stores: `verifier || length || key`, padded right. */
  private def stored(verifier: Address, length: Int, key: ByteString): Seq[ByteString] =
    (verifier.bytes ++ ByteString(length.toByte) ++ key).grouped(32).map(w => w ++ bytes(32 - w.size, 0)).toSeq

  it should "show the verifier and the key of a keyed account, and no delegation" taggedAs (UnitTest, RPCTest) in {
    for size <- Seq(32, 40, 43, 44, 64) do
      val key = ByteString(Array.tabulate(size)(i => (i + 1).toByte))
      val out =
        account(FrameDefaultCode.KeyedIndicator, words = stored(FrameTransaction.LeanSphincsVerifier, size, key))
      out.text should include(
        s"Has Code: yes, a keyed account (EIP-8141): the key ${McpNodeReads.hex(key)}, checked by " +
          s"${FrameTransaction.LeanSphincsVerifier} (the leanSPHINCS verifier), acts for it"
      )
      out.structured.get \ "delegation" shouldBe JNothing
      out.structured.get \ "hasCode" shouldBe JBool(true)
      sent(out.structured.get \ "keyedAccount") shouldBe JObject(
        "keyUsable" -> JBool(true),
        "verifier" -> JString(FrameTransaction.LeanSphincsVerifier.toString),
        "verifierIs" -> JString("the leanSPHINCS verifier"),
        "key" -> JString(McpNodeReads.hex(key))
      )
    val secp = account(
      FrameDefaultCode.KeyedIndicator,
      words = stored(FrameTransaction.Secp256k1Verifier, 32, FrameTransaction.addressKey(sponsor))
    )
    secp.text should include(s"the key of address $sponsor, checked by")
    secp.structured.get \ "keyedAccount" \ "keyAddress" shouldBe JString(sponsor.toString)
    for half <- Seq(secp.text, compact(render(secp.structured.get))) do
      half should include("signs no authorization (EIP-7851)")
      half should include("ecrecover does not give this address")
  }

  it should "say where a keyed account has no key, or none that can be read now" taggedAs (UnitTest, RPCTest) in {
    for words <- Seq(Nil, stored(shop, 31, bytes(31, 1)), stored(shop, 65, bytes(65, 1))) do
      val none = account(FrameDefaultCode.KeyedIndicator, words = words)
      none.text should include("a keyed account (EIP-8141): what it has stored is no key")
      none.text should include("no frame transaction can act for it")
      sent(none.structured.get \ "keyedAccount") shouldBe JObject("keyUsable" -> JBool(false))
    val unread = account(FrameDefaultCode.KeyedIndicator, readable = false)
    unread.text should include("which key acts for it could not be read")
    sent(unread.structured.get \ "keyedAccount") shouldBe JObject()
    unread.structured.get \ "hasCode" shouldBe JBool(true)
  }

  it should "take a plain delegation to the default account for a delegation" taggedAs (UnitTest, RPCTest) in {
    val out = account(SetCodeTransaction.addressToDelegation(FrameDefaultCode.DefaultAccount))
    out.text should include("a delegation (EIP-7702)")
    out.structured.get \ "keyedAccount" shouldBe JNothing
  }

  "The fork schedule" should "say in words what Bogota does to keys" taggedAs (UnitTest, RPCTest) in {
    val told = McpForkSummaries.of("Bogota").get
    told should include("give up its secp256k1 key for the code it delegates to (EIP-7851)")
    told should include("or for another key")
    told should include("unless the account vouches for the signature (EIP-8151) with the new VOUCH opcode (EIP-8565)")
    told should include("SELFDESTRUCT sends the balance and deletes nothing (EIP-4758)")
  }
