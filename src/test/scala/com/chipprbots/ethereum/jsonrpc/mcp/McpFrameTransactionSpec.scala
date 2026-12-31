package com.chipprbots.ethereum.jsonrpc.mcp

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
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
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.EthSimulateService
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
      line should include(s"asks for set-delegate, to run the code of $shop and end the use of its key (EIP-7851)")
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
      s"asks for set-key, to make the key 0x${"ab" * 40} under the verifier ${FrameTransaction.LeanSphincsVerifier} (the " +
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
    secp._1 should include(s"asks for set-key, to make the key of address $sponsor under")
    secp._2 \ "operation" \ "keyAddress" shouldBe JString(sponsor.toString)
  }

  they should "name a vouch operation" taggedAs (UnitTest, RPCTest) in {
    val (line, entry, _) = toItself(ByteString(FrameDefaultCode.VouchSelector) ++ bytes(32, 0xaa) ++ bytes(32, 0xbb))
    line should include(
      s"asks for vouch, to give its vouch for the ecrecover input of hash 0x${"aa" * 32}, of value 0x${"bb" * 32} " +
        "(EIP-8565)"
    )
    sent(entry \ "operation") shouldBe JObject(
      "name" -> JString("vouch"),
      "inputHash" -> JString("0x" + "aa" * 32),
      "value" -> JString("0x" + "bb" * 32),
      "withdraws" -> JBool(false)
    )
    // any bit of the value makes it one that is given
    val least = bytes(32, 0xaa) ++ bytes(31, 0) ++ ByteString(1)
    toItself(ByteString(FrameDefaultCode.VouchSelector) ++ least)._1 should include("asks for vouch, to give its vouch")
  }

  they should "say of a vouch of value 0 that it withdraws" taggedAs (UnitTest, RPCTest) in {
    val (line, entry, notes) =
      toItself(ByteString(FrameDefaultCode.VouchSelector) ++ bytes(32, 0xaa) ++ bytes(32, 0))
    line should include(
      s"asks for vouch, to withdraw its vouch for the ecrecover input of hash 0x${"aa" * 32} (value 0, EIP-8565)"
    )
    entry \ "operation" \ "withdraws" shouldBe JBool(true)
    notes should include("A vouch lasts to the end of its transaction")
  }

  they should "say that the default code refuses to delegate to nobody or to itself" taggedAs (UnitTest, RPCTest) in {
    val whys = Seq(
      Address(0) -> "the zero address is no delegate",
      FrameDefaultCode.DefaultAccount -> "it is the default account, which only set-key gives an account"
    )
    for (to, why) <- whys do
      val tx =
        frames(verify, frame(Frame.ModeSender, data = ByteString(FrameDefaultCode.SetDelegateSelector) ++ to.bytes))
      val failed = shown(tx, Seq(done(Success), done(Failure)))
      failed.text should include(
        s"asks for set-delegate to $to, which the default code refuses with a revert, changing nothing: $why"
      )
      (failed.text should not).include("to run the code of")
      (failed.text should not).include("had other code")
      val operation = (failed.json \ "frames" \ "listed")(1) \ "operation"
      operation \ "refusedBecause" shouldBe JString(why)
      // the default code never succeeds with it
      shown(tx, Seq(done(Success), done(Success))).text should
        include(s"$why. The frame succeeded, so the sender had other code, and that ran")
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

  private def receiptOf(ok: Boolean): Receipt =
    LegacyReceipt(if ok then SuccessOutcome else FailureOutcome, 21000, BloomFilter(ByteString.empty), Nil)
  private def creating(n: Int, ok: Boolean = true): (SignedTransaction, Receipt) =
    val tx = LegacyTransaction(n, GasPrice(1), GasAmount(21000), None, 0, ByteString(1))
    SignedTransaction(tx, ECDSASignature(1, 1, 27)) -> receiptOf(ok)
  private def delegating(list: Int): (SignedTransaction, Receipt) =
    val to = SetCodeAuthorization(0, shop, 7, 0, 0, 0)
    SignedTransaction(
      SetCodeTransaction(
        11155111,
        0,
        1,
        1,
        GasAmount(21000),
        Some(shop),
        0,
        ByteString.empty,
        Nil,
        List.fill(list)(to)
      ),
      ECDSASignature(1, 1, 0)
    ) -> receiptOf(ok = true)
  private def framesOf(ended: Seq[Int], list: Frame*): (SignedTransaction, Receipt) =
    SignedTransaction(frames(list*), signature) -> FrameTxReceipt(40000, sender, ended.toVector.map(done(_)))
  private val setKey = frame(
    Frame.ModeSender,
    data = ByteString(FrameDefaultCode.SetKeySelector) ++ FrameTransaction.LeanSphincsVerifier.bytes ++ bytes(40, 0xab)
  )
  private def vouch(value: Int): Frame =
    frame(Frame.ModeSender, data = ByteString(FrameDefaultCode.VouchSelector) ++ bytes(32, 0xaa) ++ bytes(32, value))
  private val setDelegate =
    frame(Frame.ModeSender, data = ByteString(FrameDefaultCode.SetDelegateSelector) ++ shop.bytes)
  private val expiring =
    frame(Frame.ModeVerify, Some(FrameTransaction.ExpiryVerifier), data = ByteString(new Array[Byte](8)))

  it should "find by what a transaction asks for, as get_transaction shows it" taggedAs (UnitTest, RPCTest) in {
    val asked = Seq(
      creating(1),
      delegating(1),
      framesOf(Seq(Success, Success), verify, setDelegate),
      framesOf(Seq(Success, Success), verify, setKey),
      framesOf(Seq(Success, Success), verify, vouch(1)),
      framesOf(Seq(Success, Success, Success), expiring, verify, send())
    )
    // each beside one that is nearly it
    val near = Seq(
      plain(2, ok = true),
      delegating(0),
      framesOf(Seq(Success, Success), verify, setDelegate.copy(target = Some(shop))),
      framesOf(Seq(Success, Success), verify, setDelegate.copy(data = setDelegate.data ++ ByteString(0))),
      framesOf(Seq(Success, Success), verify, setDelegate.copy(mode = Frame.ModeVerify)),
      framesOf(Seq(Success, Success), verify, setKey.copy(target = Some(shop))),
      framesOf(Seq(Success, Success), verify, setKey.copy(data = setKey.data.take(21 + 31))),
      framesOf(Seq(Success, Success), verify, vouch(1).copy(mode = Frame.ModeDefault)),
      framesOf(Seq(Success, Success), verify, vouch(1).copy(data = vouch(1).data.take(64)))
    )
    val chain = new Chain(Seq(asked, near))
    val names = Seq("create_contract", "delegate", "set_delegate", "set_key", "vouch", "deadline")
    names shouldBe TxAction.values.toSeq.map(_.name)
    val shows =
      Seq(
        "Created Contract: 0x",
        "Authorizations: 1",
        "asks for set-delegate",
        "asks for set-key",
        "asks for vouch",
        "the expiry verifier"
      )
    names.zip(shows).zipWithIndex.foreach { case ((name, shows), i) =>
      val out = chain.find("action" -> JString(name), "from_block" -> JInt(1))
      withClue(name)(places(out) shouldBe List(JInt(1) -> JInt(i)))
      out.text should startWith(s"1 transaction(s) of action $name in blocks 1 to 2")
      out.text should include(s", asks for $name")
      val ofDefaultCode = Seq("set_delegate", "set_key", "vouch").contains(name)
      out.text.contains(", only where the sender had no code or was a keyed account\n") shouldBe ofDefaultCode
      out.text.contains("Where it had other code, that code ran instead") shouldBe ofDefaultCode
      // the name as the line of a frame has it finds the same
      places(chain.find("action" -> JString(name.replace('_', '-')), "from_block" -> JInt(1))) shouldBe places(out)
      out.text.contains("contracts that other contracts or frames made are not among them") shouldBe
        (name == "create_contract")
      (out.structured.get \ "transactions")(0) \ "actions" shouldBe JArray(List(JString(name)))
      (out.structured.get \ "notes").children should contain(
        JString("An action is what a transaction asks for: get_transaction says whether it took effect")
      )
      def shown(txs: Seq[(SignedTransaction, Receipt)]) = txs.map { (stx, _) =>
        val args = JObject("hash" -> JString(McpNodeReads.hex(stx.hash.value)))
        GetTransactionTool.execute(Some(args), chain.server()).unsafeRunSync().text
      }
      shown(asked).zipWithIndex.filter(_._1.contains(shows)).map(_._2) shouldBe Seq(i)
      (shown(near).mkString should not).include(shows)
    }
    val one = new Chain(Seq(near))
    names.foreach(name => places(one.find("action" -> JString(name))) shouldBe Nil)
  }

  it should "tell what a name leaves open: vouches given and withdrawn, and a delegate that is refused" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val refused = setDelegate.copy(data = ByteString(FrameDefaultCode.SetDelegateSelector) ++ Address(0).bytes)
    val chain = new Chain(
      Seq(
        Seq(
          framesOf(Seq(Success, Success, Success, Success), verify, vouch(1), vouch(2), vouch(0)),
          framesOf(Seq(Success, Failure), verify, refused),
          framesOf(Seq(Success, Success), verify, setDelegate)
        )
      )
    )
    val vouches = chain.find("action" -> JString("vouch"), "from_block" -> JInt(1))
    places(vouches) shouldBe List(JInt(1) -> JInt(0))
    val condition = "only where the sender had no code or was a keyed account"
    vouches.text should include(s", asks for vouch (to give one), vouch (to withdraw one), $condition")
    val row = (vouches.structured.get \ "transactions")(0)
    row \ "actions" shouldBe JArray(List(JString("vouch")))
    row \ "actionDetails" shouldBe JArray(List("vouch (to give one)", "vouch (to withdraw one)").map(JString(_)))
    val delegates = chain.find("action" -> JString("set_delegate"), "from_block" -> JInt(1))
    places(delegates).map(_._2) shouldBe List(JInt(2), JInt(1))
    delegates.text should include(
      s", asks for set_delegate (to ${Address(0)}, which the default code refuses), $condition"
    )
    delegates.text should include(s", asks for set_delegate, $condition")
  }

  it should "find no operation of before the fork that has them" taggedAs (UnitTest, RPCTest) in {
    val block = Seq(framesOf(Seq(Success, Success, Success, Success), verify, setDelegate, setKey, vouch(1)))
    val before = new Chain(Seq(block), McpTestConfigs.eth)
    val since = new Chain(Seq(block))
    for name <- Seq("set_delegate", "set_key", "vouch") do
      withClue(name) {
        places(before.find("action" -> JString(name), "from_block" -> JInt(1))) shouldBe Nil
        places(since.find("action" -> JString(name), "from_block" -> JInt(1))) should have size 1
      }
  }

  it should "find transactions with a failed frame, and say that failed ones may have done something" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(
      Seq(
        Seq(
          framed(ok = true),
          plain(1, ok = false),
          framesOf(Seq(Success, Success, Failure, Skipped), verify, send(), send(Frame.AtomicBatchFlag), send())
        )
      )
    )
    val part = chain.find("status" -> JString("frame_failed"), "from_block" -> JInt(1))
    places(part) shouldBe List(JInt(1) -> JInt(2))
    part.text should startWith("1 transaction(s) of status frame_failed in")
    part.text should include("type 6 (frames), failed (1 of 4 frames failed, 1 skipped),")
    val entry = (part.structured.get \ "transactions")(0)
    entry \ "framesFailed" shouldBe JInt(1)
    entry \ "framesSkipped" shouldBe JInt(1)
    val failed = chain.find("status" -> JString("failed"), "from_block" -> JInt(1))
    places(failed) shouldBe List(JInt(1) -> JInt(2), JInt(1) -> JInt(1))
    failed.text should include("A frame transaction counts as failed where one of its frames did not succeed")
    // of the others alone there is nothing to say
    val legacyOnes = chain.find("status" -> JString("failed"), "type" -> JInt(0), "from_block" -> JInt(1))
    (legacyOnes.text should not).include("A frame transaction")
  }

  it should "keep every filter in what it goes on with" taggedAs (UnitTest, RPCTest) in {
    // of each block one is asked for, and the others miss one filter each
    val wanted = framesOf(Seq(Success, Failure), verify, setDelegate)
    val missing = Seq(
      framesOf(Seq(Success, Success), verify, setDelegate),
      framesOf(Seq(Success, Failure), verify, send()),
      creating(1, ok = false)
    )
    val chain = new Chain(Seq.fill(7)(missing.head +: wanted +: missing.tail))
    val asked = Seq(
      "type" -> JString("frames"),
      "status" -> JString("frame_failed"),
      "action" -> JString("set_delegate"),
      "from_block" -> JInt(2),
      "to_block" -> JInt(6)
    )
    val whole = (6 to 2 by -1).toList.map(n => JInt(n) -> JInt(1))
    places(chain.find(asked*)) shouldBe whole
    val pages = followed(chain, chain.find((asked :+ ("limit" -> JInt(2)))*))
    pages.map(places(_).size) shouldBe List(2, 2, 1)
    pages.flatMap(places) shouldBe whole
    parse(compact(render(pages.head.structured.get \ "next"))) shouldBe JObject(
      "type" -> JString("frames"),
      "status" -> JString("frame_failed"),
      "action" -> JString("set_delegate"),
      "from_block" -> JString("2"),
      "to_block" -> JString("5"),
      "before_index" -> JInt(1),
      "limit" -> JInt(2)
    )
  }

  /** A frame transaction whose fee `payer` paid, unlike the others of its kind by `n`. */
  private def paidBy(payer: Address, n: Int = 0): (SignedTransaction, Receipt) =
    SignedTransaction(frames(verify, send()).copy(nonce = n), signature) ->
      FrameTxReceipt(40000, payer, Vector(done(Success), done(Success)))

  it should "name who paid a fee where that was not the sender" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(paidBy(sender), paidBy(sponsor, 1), plain(1, ok = true))))
    val out = chain.find("status" -> JString("success"), "from_block" -> JInt(1))
    out.text.linesIterator.filter(_.contains(s"ETH, paid by $sponsor")).map(_.trim.take(12)).toList shouldBe
      List("Block 1: 1 0")
    (out.text should not).include(s"paid by $sender")
    out.text should include("- Every other fee listed was paid by the transaction's sender")
    // newest first: the plain one, the sponsored one, the one its sender paid
    (out.structured.get \ "transactions").children.map(_ \ "feePayer") shouldBe
      List(JNothing, JString(sponsor.toString), JString(sender.toString))
    val own = chain.find("type" -> JInt(6), "from_block" -> JInt(1), "to_block" -> JInt(1), "before_index" -> JInt(1))
    own.text should include("- Every fee listed was paid by the transaction's sender")
    (chain.find("type" -> JInt(0), "from_block" -> JInt(1)).text should not).include("fee listed was paid")
    val block = GetBlockTool.execute(Some(JObject("transactions" -> JBool(true))), chain.server()).unsafeRunSync()
    block.text should include(s"ETH, paid by $sponsor")
    block.text should include("Every other fee listed was paid by the transaction's sender")
  }

  it should "find the fees another account paid, and say when there is none" taggedAs (UnitTest, RPCTest) in {
    val block = Seq(paidBy(sender), paidBy(sponsor, 1), plain(1, ok = true))
    val chain = new Chain(Seq.fill(5)(block))
    val asked = Seq("sponsored" -> JBool(true), "from_block" -> JInt(1), "to_block" -> JInt(4))
    val whole = (4 to 1 by -1).toList.map(n => JInt(n) -> JInt(1))
    val all = chain.find(asked*)
    places(all) shouldBe whole
    all.text should startWith("4 transaction(s) of a fee another account paid in blocks 1 to 4")
    (all.text should not).include("The whole range")
    val pages = followed(chain, chain.find((asked :+ ("limit" -> JInt(3)))*))
    pages.map(places(_).size) shouldBe List(3, 1)
    pages.flatMap(places) shouldBe whole
    pages.head.structured.get \ "next" \ "sponsored" shouldBe JBool(true)
    places(chain.find((asked :+ ("status" -> JString("failed")))*)) shouldBe Nil

    val none = new Chain(Seq.fill(3)(Seq(paidBy(sender), plain(1, ok = true))))
    val empty = none.find("sponsored" -> JBool(true), "from_block" -> JInt(1))
    empty.text should startWith("0 transaction(s) of a fee another account paid in blocks 1 to 3")
    val searched =
      "The whole range was searched, blocks 1 to 3, and no transaction matches"
    empty.structured.get \ "notes" shouldBe JArray(List(JString(searched)))
    empty.text should include(searched)
    empty.structured.get \ "complete" shouldBe JBool(true)
    val long = new Chain(Seq.fill(FindTransactionsTool.MaxBlocks + 5)(Nil))
    val stopped = long.find("sponsored" -> JBool(true), "from_block" -> JInt(1)).text
    stopped should include("Blocks 1 to 5 were not read")
    (stopped should not).include("The whole range")
  }

  it should "not call a fee the sender's, or none another's, without the receipt" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(paidBy(sponsor))))
    val header = chain.blockchainReader.getBlockHeaderByNumber(1).get
    chain.storagesInstance.storages.receiptStorage.remove(header.hash.value).commit()
    val listed = chain.find("type" -> JInt(6), "from_block" -> JInt(1)).text
    listed should include("but who paid for a frame transaction whose fee is unknown is not known")
    val asked = chain.find("sponsored" -> JBool(true), "from_block" -> JInt(1))
    asked.structured.get \ "complete" shouldBe JBool(false)
    asked.text should include("What became of transactions in 1 of the 1 blocks read is not known")
  }

  it should "hardly grow by the payers, in a page of 100" taggedAs (UnitTest, RPCTest) in {
    def page(payer: Address): McpAnswer =
      new Chain(Seq((0 until 110).map(paidBy(payer, _)))).find("type" -> JInt(6), "limit" -> JInt(100))
    def size(a: McpAnswer) = (a.text.length, compact(render(a.structured.get)).length, places(a).size)
    val (text, json, rows) = size(page(sender))
    val (sponsoredText, sponsoredJson, sponsoredRows) = size(page(sponsor))
    info(s"sender pays: $rows rows, text $text, json $json; sponsored: $sponsoredRows, $sponsoredText, $sponsoredJson")
    Seq(text, json, sponsoredText, sponsoredJson).max should be < McpAnswer.MaxChars
  }

  it should "count the contracts one block tried to create, failed ones too" taggedAs (UnitTest, RPCTest) in {
    val block = Seq(creating(1), plain(2, ok = true), creating(3, ok = false), creating(4), plain(5, ok = false))
    val chain = new Chain(Seq(Nil, block, Seq(creating(6))))
    val out = chain.find("action" -> JString("create_contract"), "from_block" -> JInt(2), "to_block" -> JInt(2))
    out.text should startWith("3 transaction(s) of action create_contract in blocks 2 to 2")
    (out.structured.get \ "transactions").children.map(_ \ "status") shouldBe
      List("success", "failed", "success").map(JString(_))
    out.structured.get \ "complete" shouldBe JBool(true)
  }

  it should "read no receipt for what the transaction alone rules out" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(plain(1, ok = false), framed(ok = false))))
    var read = 0
    val storages = chain.storagesInstance.storages
    val counting = new BlockchainReader(
      storages.blockHeadersStorage,
      storages.blockBodiesStorage,
      storages.blockNumberMappingStorage,
      storages.receiptStorage,
      storages.appStateStorage,
      storages.chainWeightStorage,
      storages.blockAccessListStorage
    ):
      override def getReceiptsByHash(hash: BlockHash): Option[Seq[Receipt]] =
        read += 1
        super.getReceiptsByHash(hash)
    def find(args: (String, JValue)*): Int =
      val all = ("from_block" -> JInt(1)) :: args.toList
      FindTransactionsTool
        .execute(Some(JObject(all)), chain.server().copy(blockchainReader = counting))
        .map(a => (a.structured.get \ "transactions").children.size)
        .unsafeRunSync()
    find("action" -> JString("set_delegate"), "status" -> JString("failed")) shouldBe 0
    find("action" -> JString("deadline"), "status" -> JString("frame_failed")) shouldBe 0
    read shouldBe 0
    find("status" -> JString("frame_failed")) shouldBe 1
    read shouldBe 1
    find("from" -> JString(shop.toString), "status" -> JString("failed")) shouldBe 0
    read shouldBe 1
    // the payer is read from the receipt the rest of the line is made of
    find("sponsored" -> JBool(true), "status" -> JString("failed")) shouldBe 0
    read shouldBe 2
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
    refused() should include("give type, status, action, from, sponsored=true or several")
    refused("type" -> JInt(5)) should include("6 (frames)")
    refused("status" -> JString("pending")) should include("success, failed or frame_failed")
    val actions = refused("action" -> JString("vote"))
    actions should startWith(
      "action must be one of create_contract (is itself a contract creation: contracts that other contracts or"
    )
    TxAction.values.foreach(a => actions should include(a.name))
    actions should include("give sponsored=true")
    for bad <- Seq("0x1234", "shop", "", "0x" + "g" * 40, "0x" + "1" * 42) do
      withClue(bad)(refused("from" -> JString(bad)) should include("(expected 20 bytes of hex)"))
    compact(render(FindTransactionsTool.inputSchema)) should include(TxAction.All)
    refused("type" -> JInt(1), "to_block" -> JInt(9)) should include("above the best block, 1")
  }

  private def keyed(): (AsymmetricCipherKeyPair, Address) =
    val pair = generateKeyPair(new SecureRandom)
    pair -> Address(pair)
  private val (aliceKey, alice) = keyed()
  private val (bobKey, _) = keyed()

  /** A transaction signed with `key`: a legacy one, or with its fee caps where `typed`. */
  private def signed(
      key: AsymmetricCipherKeyPair,
      n: Int,
      ok: Boolean = true,
      typed: Boolean = false,
      to: Option[Address] = Some(shop)
  ): (SignedTransaction, Receipt) =
    val tx =
      if typed then TransactionWithDynamicFee(11155111, n, 1, 1, GasAmount(21000), to, 0, ByteString.empty, Nil)
      else LegacyTransaction(n, GasPrice(1), GasAmount(21000), to, 0, ByteString.empty)
    SignedTransaction.sign(tx, key, Some(11155111)) -> receiptOf(ok)

  private def matches(answer: McpAnswer): (JValue, JValue) =
    val told = answer.structured.get \ "matches"
    (told \ "count", told \ "exact")

  it should "find what one address sent, and count it" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(
      Seq(
        Seq(signed(aliceKey, 0), signed(bobKey, 0), signed(aliceKey, 1, typed = true)),
        Seq(signed(bobKey, 1, typed = true)),
        Seq(signed(aliceKey, 2, ok = false), signed(aliceKey, 3, to = None), signed(bobKey, 2, to = None))
      )
    )
    def sentBy(from: String, more: (String, JValue)*): McpAnswer =
      chain.find(Seq("from" -> JString(from), "from_block" -> JInt(1)) ++ more*)
    val all = List(3 -> 1, 3 -> 0, 1 -> 2, 1 -> 0).map((n, i) => (JInt(n): JValue) -> (JInt(i): JValue))
    val lower = "0x" + alice.toUnprefixedString.toLowerCase
    for text <- Seq(lower, EthSimulateService.checksumAddress(alice), "0x" + alice.toUnprefixedString.toUpperCase) do
      withClue(text)(places(sentBy(text)) shouldBe all)
    val out = sentBy(lower)
    out.text should startWith(s"4 transaction(s) of sender $alice in blocks 1 to 3")
    out.text should include("\nMatches: 4 in the whole range, blocks 1 to 3\n")
    matches(out) shouldBe (JInt(4), JBool(true))
    (out.structured.get \ "transactions").children.map(_ \ "from").distinct shouldBe List(JString(alice.toString))
    // with the other filters
    places(sentBy(lower, "type" -> JInt(2))) shouldBe List(all(2))
    places(sentBy(lower, "status" -> JString("failed"))) shouldBe List(all(1))
    places(sentBy(lower, "action" -> JString("create_contract"))) shouldBe List(all(0))
    places(sentBy(lower, "action" -> JString("create_contract"), "status" -> JString("failed"))) shouldBe Nil
    // and one that sent nothing
    val none = sentBy(shop.toString)
    places(none) shouldBe Nil
    none.text should include("\nMatches: 0 in the whole range, blocks 1 to 3\n")
    none.text should include("The whole range was searched, blocks 1 to 3")
    matches(none) shouldBe (JInt(0), JBool(true))
  }

  it should "recover a sender by the chain's own id, on Ethereum Classic" taggedAs (UnitTest, RPCTest) in {
    val etc = McpTestConfigs.etc
    val tx = LegacyTransaction(0, GasPrice(1), GasAmount(21000), Some(shop), 0, ByteString.empty)
    val own = SignedTransaction.sign(tx, aliceKey, Some(etc.chainId.value)) -> receiptOf(ok = true)
    val unprotected = SignedTransaction.sign(tx.copy(nonce = 1), aliceKey, None) -> receiptOf(ok = false)
    val chain = new Chain(Seq(Seq(own, unprotected, signed(bobKey, 0, typed = true))), etc)
    val out = chain.find("from" -> JString(alice.toString), "from_block" -> JInt(1))
    places(out).map(_._2) shouldBe List(JInt(1), JInt(0))
    matches(out) shouldBe (JInt(2), JBool(true))
  }

  it should "take a frame transaction for its sender's, not its payer's" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(paidBy(sponsor), paidBy(sender, 1), signed(aliceKey, 0))))
    def sentBy(from: Address, more: (String, JValue)*): List[JValue] =
      places(chain.find(Seq("from" -> JString(from.toString), "from_block" -> JInt(1)) ++ more*)).map(_._2)
    sentBy(sender) shouldBe List(JInt(1), JInt(0))
    sentBy(sender, "sponsored" -> JBool(true)) shouldBe List(JInt(0))
    sentBy(sponsor) shouldBe Nil
  }

  it should "count every match, beyond those it lists, and keep the sender in what it goes on with" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain =
      new Chain(Seq.tabulate(5)(b => Seq(signed(bobKey, b), signed(aliceKey, 2 * b), signed(aliceKey, 2 * b + 1))))
    val asked = Seq("from" -> JString(alice.toString), "from_block" -> JInt(1), "limit" -> JInt(3))
    val pages = followed(chain, chain.find(asked*))
    pages.map(places(_).size) shouldBe List(3, 3, 3, 1)
    pages.flatMap(places) shouldBe (5 to 1 by -1).toList.flatMap(n => List(JInt(n) -> JInt(2), JInt(n) -> JInt(1)))
    pages.head.text should include("\nMatches: 10 in the whole range, blocks 1 to 5\n")
    // each that goes on counts from where it does
    pages.map(matches(_)._1) shouldBe List(10, 7, 4, 1).map(JInt(_))
    pages(1).text should include("\nMatches: 7 in the whole range, blocks 1 to 4 (of block 4 only below index 2)\n")
    pages.head.structured.get \ "next" \ "from" shouldBe JString(alice.toString)
    pages.head.structured.get \ "complete" shouldBe JBool(false)
    // the other filters count too, those a receipt tells among them
    for filter <- Seq("type" -> JInt(0), "status" -> JString("success")) do
      matches(chain.find(filter, "from_block" -> JInt(1), "limit" -> JInt(1)))._1 shouldBe JInt(15)
  }

  it should "call its count a lower bound where a part was not read or is missing" taggedAs (UnitTest, RPCTest) in {
    val long = new Chain(
      Seq.tabulate(FindTransactionsTool.MaxBlocks + 5)(n => if n % 500 == 2 then Seq(plain(n, true)) else Nil)
    )
    val cut = long.find("type" -> JInt(0), "from_block" -> JInt(1), "limit" -> JInt(1))
    cut.text should include("\nMatches: at least 2 in the part that was read, blocks 6 to 1005\n")
    matches(cut) shouldBe (JInt(2), JBool(false))
    // the next row, and the rest of the count, are two things to go on with
    cut.structured.get \ "next" \ "to_block" shouldBe JString("1003")
    cut.text should include("call again with to_block 5 and from_block 1 to count what matches there")

    val lacking = new Chain(Seq.tabulate(2)(n => Seq(plain(n, ok = true))))
    val header = lacking.blockchainReader.getBlockHeaderByNumber(1).get
    lacking.storagesInstance.storages.receiptStorage.remove(header.hash.value).commit()
    val out = lacking.find("status" -> JString("success"), "from_block" -> JInt(1))
    out.text should include("\nMatches: at least 1 in blocks 1 to 2, without what is not known in 1 block(s)\n")
    matches(out) shouldBe (JInt(1), JBool(false))
  }

  /** Takes the transactions of blocks `from` to `to` away, and says that the history begins behind them. */
  private def prune(chain: Chain, from: Int, to: Int): Unit =
    val storages = chain.storagesInstance.storages
    (from to to).foreach { n =>
      val hash = chain.blockchainReader.getBlockHeaderByNumber(n).get.hash.value
      storages.blockBodiesStorage.remove(hash).and(storages.receiptStorage.remove(hash)).commit()
    }
    storages.appStateStorage.putHistoryEarliest(BigInt(to + 1)).commit()
    val _ = storages.appStateStorage.historyRange.refresh()

  it should "not say it searched what this node does not hold" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.tabulate(6)(n => Seq(plain(n, ok = true))))
    prune(chain, 1, 4)
    val never = Seq("whole range", "no transaction matches")
    def ask(filter: (String, JValue), more: (String, JValue)*): McpAnswer =
      val out = chain.find(Seq(filter, "from_block" -> JInt(1)) ++ more*)
      never.foreach(words => (out.text should not).include(words))
      never.foreach(words => (compact(render(out.structured.get)) should not).include(words))
      (out.structured.get \ "complete", out.structured.get \ "matches" \ "exact") shouldBe (JBool(false), JBool(false))
      out.structured.get \ "matches" \ "blocksNotHeld" shouldBe JInt(4)
      out.structured.get \ "matches" \ "heldFromBlock" shouldBe JInt(5)
      out.text should include("This node holds the transactions and receipts of the blocks from 5 on")
      out
    val some = ask("type" -> JInt(0))
    some.text should include("\nMatches: at least 2 in blocks 1 to 6, without 4 block(s) this node does not hold\n")
    val none = ask("type" -> JInt(3))
    none.text should include("No match was found in the 2 of the 6 blocks read that this node holds")
    for more <- Seq(Nil, Seq("before_index" -> JInt(0)), Seq("before_index" -> JInt(1))) do
      val nothing = ask("type" -> JInt(0), (("to_block" -> JInt(4)) +: more)*)
      nothing.text should include("\nMatches: not known, this node holds none of the 4 blocks read\n")
      nothing.text should include("does not hold 4 of the 4 blocks read")
  }

  it should "not say it searched blocks whose receipts it lacks" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(Seq(plain(1, ok = true))))
    (1 to 3).foreach { n =>
      val hash = chain.blockchainReader.getBlockHeaderByNumber(n).get.hash.value
      chain.storagesInstance.storages.receiptStorage.remove(hash).commit()
    }
    val out = chain.find("status" -> JString("failed"), "from_block" -> JInt(1))
    (out.text should not).include("whole range")
    out.text should include("\nMatches: at least 0 in blocks 1 to 3, without what is not known in 3 block(s)\n")
    out.structured.get \ "matches" \ "blocksNotKnown" shouldBe JInt(3)
    matches(out) shouldBe (JInt(0), JBool(false))
    // what needs no receipt is known all the same
    matches(chain.find("type" -> JInt(0), "from_block" -> JInt(1))) shouldBe (JInt(3), JBool(true))
  }

  it should "say which part of the last block it searched" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(2)(Seq(plain(1, ok = true), creating(2))))
    def upTo(index: Int): McpAnswer =
      chain.find("type" -> JInt(1), "from_block" -> JInt(1), "to_block" -> JInt(2), "before_index" -> JInt(index))
    upTo(1).text should include("The whole range was searched, blocks 1 to 2 (of block 2 only below index 1), and no")
    upTo(0).text should include("The whole range was searched, blocks 1 to 2 (of block 2 none), and no")
    upTo(0).text should include("\nMatches: 0 in the whole range, blocks 1 to 2 (of block 2 none)\n")
  }

  it should "run a few searches at once, refuse one more, and be free again however one ends" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq(Seq(plain(1, ok = true))))
    val args = Some(JObject("type" -> JInt(0), "from_block" -> JInt(1)))
    val most = FindTransactionsTool.MaxSearches
    val test = for
      permits <- Semaphore[IO](most.toLong)
      go <- Deferred[IO, Unit]
      begun <- Semaphore[IO](0)
      // the clock is first read once a search has its permit
      held = FindTransactionsTool.find(args, chain.server(), begun.release *> go.get *> IO.monotonic, permits)
      now = FindTransactionsTool.find(args, chain.server(), IO.monotonic, permits)
      running <- held.start.replicateA(most)
      _ <- begun.acquireN(most.toLong)
      refused <- now.attempt
      wrong <- FindTransactionsTool.find(Some(JObject()), chain.server(), IO.monotonic, permits).attempt
      _ <- running.head.cancel
      afterCancel <- now.attempt
      _ <- go.complete(())
      _ <- running.tail.map(_.joinWithNever).foldLeft(IO.unit)((all, one) => all <* one)
      failed <- FindTransactionsTool
        .find(args, chain.server(), IO.raiseError(new IllegalStateException("no clock")), permits)
        .attempt
        .replicateA(most + 1)
      thrown <- FindTransactionsTool
        .find(args, chain.server(), IO(throw new IllegalStateException("no clock")), permits)
        .attempt
        .replicateA(most + 1)
      free <- permits.available
      after <- now.attempt
    yield
      val busy = refused.left.toOption.get.asInstanceOf[McpToolError]
      busy.code shouldBe McpErrorCode.Busy
      busy.retriable shouldBe true
      busy.getMessage should include(s"$most searches for transactions run already")
      busy.next should include("Make the same call again when one has ended, in 8 s at most")
      // a call that is wrong is told so, also then
      wrong.left.toOption.get shouldBe a[McpArgumentError]
      afterCancel.isRight shouldBe true
      (failed ++ thrown).foreach(_.left.toOption.get shouldBe an[IllegalStateException])
      free shouldBe most.toLong
      after.isRight shouldBe true
    test.timeout(30.seconds).unsafeRunSync()
  }

  it should "refuse filters that no transaction can meet together" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(Seq(creating(1))))
    def refused(args: (String, JValue)*): String = the[McpArgumentError].thrownBy(chain.find(args*)).getMessage
    refused("type" -> JString("legacy"), "status" -> JString("frame_failed")) shouldBe
      "no transaction can match: type 0 is of type 0 (legacy) only, and status frame_failed of type 6 (frames)"
    refused("type" -> JInt(2), "action" -> JString("deadline")) should include("action deadline of type 6 (frames)")
    refused("type" -> JInt(6), "action" -> JString("create_contract")) should
      include("action create_contract of type 0 (legacy), 1 (access_list), 2 (fee_cap)")
    refused("type" -> JInt(4), "sponsored" -> JBool(true)) should include("sponsored=true of type 6 (frames)")
    refused("action" -> JString("delegate"), "status" -> JString("frame_failed")) should include("no transaction can")
    // each action goes with its own types
    for
      (action, types) <- Seq(
        "create_contract" -> Seq(0, 1, 2),
        "delegate" -> Seq(4),
        "set_delegate" -> Seq(6),
        "set_key" -> Seq(6),
        "vouch" -> Seq(6)
      );
      t <- types
    do chain.find("action" -> JString(action), "type" -> JInt(t), "status" -> JString("failed"))
    refused("type" -> JInt(0), "before_index" -> JInt(1)) should include("give to_block too")
  }

  it should "stop within a block when its time is up, and go on there" taggedAs (UnitTest, RPCTest) in {
    val size = 2 * FindTransactionsTool.SendersAtOnce + 20
    val block = Seq.tabulate(size)(n => signed(if n % 10 == 0 then aliceKey else bobKey, n))
    val chain = new Chain(Seq(Nil, block))
    val asked = List("from" -> JString(alice.toString), "from_block" -> JInt(1))
    // 5 s from one look at the clock to the next: the start, before the block, and within it
    def slowly(args: List[(String, JValue)]): McpAnswer =
      var read = 0
      val clock = IO { read += 1; (read * 5).seconds }
      FindTransactionsTool.find(Some(JObject(args)), chain.server(), clock).unsafeRunSync()
    val first = slowly(asked)
    first.text should include("Blocks 1 to 1, and block 2 below index 70, were not read")
    first.text should include(
      "\nMatches: at least 5 in the part that was read, blocks 2 to 2 (of block 2 only from index 70 on)\n"
    )
    val told = first.structured.get \ "matches"
    (told \ "fromBlock", told \ "fromIndex") shouldBe (JInt(2), JInt(70))
    def pages(answer: McpAnswer): List[McpAnswer] = answer :: (answer.structured.get \ "next" match
      case JObject(next) => pages(slowly(next))
      case _             => Nil
    )
    val all = pages(first)
    all.size should be > 2
    all.flatMap(places) shouldBe places(chain.find(asked*))
    all.flatMap(places) should have size 12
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
