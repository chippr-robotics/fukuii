package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.ledger.BlockPreparator
import com.chipprbots.ethereum.ledger.ExecutedTransaction
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.FrameDefaultCode

/** Where a transaction's fee went, and the floor its calldata costs at least (B-1306). Each transaction is run as block
  * import runs it, and what the tool says is held against the balances that left.
  */
class McpTxFeesSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val preparator =
    new BlockPreparator(setup.vm, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private val shop = Address(0x5409)
  private val stopping = Address(0x5700)
  private val refunding = Address(0x4ef0)
  private val smart = Address(0x5a7a)
  private val paying = Address(0x9a7e4)
  private val absent = Address(0xab5e27)
  private val coinbase = Address(0xcafe)
  private val treasury = Address(0x74ea)
  private val rich = BigInt(10).pow(24)

  private val codes = Map(
    stopping -> "00",
    // stores 1 and then 0 in slot 0, which gives most of the first store back
    refunding -> "60016000556000600055",
    smart -> "60035f5faa", // APPROVE(0, 0, execution and payment)
    paying -> "60015f5faa" // APPROVE(0, 0, payment)
  )

  private def world: InMemoryWorldStateProxy =
    val empty = InMemoryWorldStateProxy(
      setup.storagesInstance.storages.evmCodeStorage,
      setup.scratchState,
      (_: BigInt) => None,
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = true,
      ethCompatibleStorage = true
    )
    val funded = empty.saveAccount(senderAddress, Account(UInt256(0), UInt256(rich)))
    codes.foldLeft(funded) { case (w, (address, hex)) =>
      val code = ByteString(Hex.decode(hex))
      w.saveAccount(address, Account(UInt256(1), UInt256(rich), codeHash = CodeHash(kec256(code))))
        .saveCode(address, code)
    }

  private val osaka = preAmsterdamConfig
  private val bogota =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val before: BlockHeader = preAmsterdamHeader(50, 500)
  private val after: BlockHeader = amsterdamHeader(50, 500)

  private val classic = McpTestConfigs.etc.copy(forkBlockNumbers =
    McpTestConfigs.etc.forkBlockNumbers.copy(
      homesteadBlockNumber = 0,
      eip150BlockNumber = 0,
      eip155BlockNumber = 0,
      eip160BlockNumber = 0,
      eip161BlockNumber = 0,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 0,
      phoenixBlockNumber = 0,
      magnetoBlockNumber = 0,
      mystiqueBlockNumber = 0
    )
  )
  private val work =
    Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(50), beneficiary = coinbase.bytes)

  /** The tool's answer for `stx`, mined alone in a block of `header` with `receipt`. */
  private def told(stx: SignedTransaction, receipt: Receipt, header: BlockHeader, config: BlockchainConfig): McpAnswer =
    object Store extends EphemBlockchainTestSetup:
      private val block = Block(header, BlockBody(Seq(stx), Nil))
      blockchainWriter.storeBlock(block).commit()
      blockchainWriter.storeReceipts(header.hash, Seq(receipt)).commit()
      storagesInstance.storages.transactionMappingStorage
        .put(stx.hash.value, TransactionLocation(header.hash.value, 0))
        .commit()
      storagesInstance.storages.appStateStorage
        .putBestBlockInfo(BlockInfo(header.hash.value, header.number.value))
        .commit()
      val deps: McpDependencies = McpDependencies(
        peerManager = null,
        syncController = null,
        blockchainReader = blockchainReader,
        blockchainConfig = config,
        nodeStatusHolder = new AtomicReference(null),
        transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
        scheduler = null
      )
    val answer = GetTransactionTool
      .execute(Some(JObject("hash" -> JString(McpNodeReads.hex(stx.hash.value)))), Store.deps)
      .unsafeRunSync()
    val labels = Set(
      "Effective Gas Price",
      "Max Priority Fee",
      "Max Fee, whole transaction",
      "wei per gas",
      "wei per blob gas",
      "bytes of data",
      "run in this order",
      "approved in frame",
      "ether transfer of",
      "no recipient of its own, each frame has a target"
    )
    // the lines of the frames are McpFrameTransactionSpec's to check
    val ofFrames = Seq("    [0-9]+ .*", "  What Stayed: .*", "  Failure: .*")
    val prose = answer.text.linesIterator.filterNot(line => ofFrames.exists(line.matches)).mkString("\n")
    AnswerProse.unexplained(prose, answer.structured.get, labels) shouldBe empty
    answer

  /** What `stx` left: the answer, and what its payer lost and the coinbase got beside what it sent. */
  final private case class Ran(answer: McpAnswer, lost: BigInt, coinbaseGot: BigInt):
    val json: JValue = answer.structured.get
    val text: String = answer.text
    def wei(field: String): BigInt = json \ "feeParts" \ field match
      case JString(n) => BigInt(n)
      case other      => fail(s"$field: $other")

    /** The parts are the ledger's own payments, and add up to the fee. */
    def balanced: Ran =
      val parts = json \ "feeParts" \ "blobFeeWei" match
        case JString(n) => wei("baseFeeWei") + wei("priorityFeeWei") + BigInt(n)
        case _          => wei("baseFeeWei") + wei("priorityFeeWei")
      json \ "feeWei" shouldBe JString(parts.toString)
      lost shouldBe parts
      coinbaseGot shouldBe wei("priorityFeeWei")
      this

  private def ran(
      stx: SignedTransaction,
      header: BlockHeader,
      config: BlockchainConfig,
      payer: Address = senderAddress,
      sent: BigInt = 0
  ): Ran =
    val start = world
    val (receipt, end) =
      ExecutedTransaction.run(preparator, stx, start, header)(using config).fold(e => fail(s"rejected: $e"), identity)
    Ran(
      told(stx, receipt, header, config),
      start.getBalance(payer).toBigInt - end.getBalance(payer).toBigInt - sent,
      end.getBalance(coinbase).toBigInt - start.getBalance(coinbase).toBigInt
    )

  private def signed(tx: Transaction, config: BlockchainConfig): SignedTransaction =
    SignedTransaction.sign(tx, senderKeyPair, Some(config.chainId.value))
  private def feeCap(to: Address, input: ByteString, tip: Int, config: BlockchainConfig): SignedTransaction =
    signed(
      TransactionWithDynamicFee(config.chainId.value, 0, tip, 100, GasAmount(200000), Some(to), 0, input, Nil),
      config
    )
  private def legacy(price: Int, config: BlockchainConfig): SignedTransaction =
    signed(LegacyTransaction(0, GasPrice(price), GasAmount(50000), Some(shop), 0, ByteString.empty), config)
  private def bytes(n: Int): ByteString = ByteString(Array.fill[Byte](n)(1))

  "get_transaction" should "split a fee into what was burnt and what the proposer got" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val out = ran(feeCap(shop, ByteString.empty, 2, osaka), before, osaka).balanced
    out.wei("baseFeePerGasWei") shouldBe 7
    (out.wei("baseFeeWei"), out.wei("priorityFeeWei"), out.wei("burntWei")) shouldBe ((147000, 42000, 147000))
    out.json \ "feeParts" \ "priorityFeeTo" shouldBe JString(coinbase.toString)
    out.json \ "feeParts" \ "blobFeeWei" shouldBe JNothing
    out.text should include("Base Fee: 147000 wei (0.000000000000147 ETH), at 7 wei per gas")
    out.text should include(s"Priority Fee: 42000 wei (0.000000000000042 ETH), to $coinbase")
    out.text should include("Burnt Fees: 147000 wei (0.000000000000147 ETH), the base fee\n")
  }

  it should "take what a plain gas price is above the base fee for the priority fee" taggedAs (UnitTest, RPCTest) in {
    val out = ran(legacy(10, osaka), before, osaka).balanced
    (out.wei("baseFeeWei"), out.wei("priorityFeeWei")) shouldBe ((147000, 63000))
  }

  it should "tell the fee for blobs apart, which is burnt too" taggedAs (UnitTest, RPCTest) in {
    val hashes =
      List(1, 2).map(n => BlobVersionedHash(ByteString(1.toByte) ++ ByteString(Array.fill[Byte](31)(n.toByte))))
    val tx =
      BlobTransaction(
        osaka.chainId.value,
        0,
        2,
        100,
        GasAmount(50000),
        Some(shop),
        0,
        ByteString.empty,
        Nil,
        10,
        hashes
      )
    val out = ran(signed(tx, osaka), before, osaka).balanced
    out.wei("blobFeeWei") shouldBe 262144
    out.wei("burntWei") shouldBe 147000 + 262144
    out.text should include("Blob Fee: 262144 wei (0.000000000000262144 ETH)\n")
    out.text should include("Burnt Fees: 409144 wei (0.000000000000409144 ETH), the base fee and the blob fee")
  }

  it should "split nothing where the block has no base fee" taggedAs (UnitTest, RPCTest) in {
    val out = ran(legacy(10, classic), work, classic)
    out.json \ "feeWei" shouldBe JString("210000")
    out.coinbaseGot shouldBe 210000
    out.json \ "feeParts" shouldBe JNothing
    out.json \ "calldataFloor" shouldBe JNothing
    for part <- Seq("Base Fee", "Priority Fee", "Burnt") do (out.text should not).include(part)
  }

  it should "never say that Ethereum Classic burnt a fee" taggedAs (UnitTest, RPCTest) in {
    val wasp = classic.copy(etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtBlock(1))))
    val stinger =
      wasp.copy(etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtBlock(1)), Some(ForkActivation.AtBlock(2))))
    val free = work.copy(extraFields = HefPostOlympia(0))
    for config <- Seq(wasp, stinger) do
      val out = ran(feeCap(shop, ByteString.empty, 2, config), free, config).balanced
      (out.wei("baseFeeWei"), out.wei("priorityFeeWei"), out.wei("burntWei")) shouldBe ((0, 42000, 0))
      out.text should include(
        "Burnt Fees: none, the base fee is held at 0, and this chain has no treasury to give one to"
      )
    // EIP-7623 comes with Stinger
    val heavy = feeCap(stopping, bytes(1000), 2, wasp)
    ran(heavy, free, wasp).json \ "gasUsed" shouldBe JInt(37000)
    val floored = ran(heavy, free, stinger).balanced
    floored.json \ "gasUsed" shouldBe JInt(61000)
    floored.json \ "calldataFloor" \ "gas" shouldBe JInt(61000)
    // a base fee above 0 is the treasury's
    val paying = work.copy(extraFields = HefPostOlympia(7))
    val kept = told(
      feeCap(shop, ByteString.empty, 2, wasp),
      LegacyReceipt(SuccessOutcome, 21000, BloomFilter(ByteString.empty), Nil),
      paying,
      wasp.copy(treasuryAddress = treasury)
    )
    kept.text should include(
      s"Burnt Fees: none, this chain gives the base fee to its treasury $treasury (ECIP-1111): 147000"
    )
    kept.structured.get \ "feeParts" \ "burntWei" shouldBe JString("0")
    kept.structured.get \ "feeParts" \ "toTreasuryWei" shouldBe JString("147000")
  }

  it should "say that the calldata's floor is what was paid" taggedAs (UnitTest, RPCTest) in {
    // 16 gas a byte to run with, and 40 at least before Amsterdam
    val out = ran(feeCap(stopping, bytes(1000), 2, osaka), before, osaka).balanced
    out.json \ "gasUsed" shouldBe JInt(61000)
    out.json \ "intrinsicGas" shouldBe JInt(37000)
    out.text should include(
      "Calldata Floor: the gas used is the 61000 the calldata costs at least (EIP-7623): the intrinsic gas of 37000 and " +
        "what ran came to no more after refunds\n"
    )
    val later = ran(feeCap(stopping, bytes(1000), 2, bogota), after, bogota).balanced
    later.text should include("the calldata costs at least (EIP-7976)")
    later.json \ "calldataFloor" \ "gas" shouldBe later.json \ "gasUsed"
    // nothing to say of what ran for more, or of a plain transfer
    val little = ran(feeCap(refunding, bytes(10), 2, osaka), before, osaka)
    (little.text should not).include("Floor")
    (ran(legacy(10, osaka), before, osaka).text should not).include("Floor")
  }

  it should "count refunds in, on either side of the floor" taggedAs (UnitTest, RPCTest) in {
    def spent(n: Int) = ran(feeCap(refunding, bytes(n), 2, osaka), before, osaka).balanced
    // 22,212 to run and a fifth of the whole back: 52,812 come to 42,250, which is less than the floor of 45,000
    val below = spent(600)
    below.json \ "gasUsed" shouldBe JInt(45000)
    below.text should include("the gas used is the 45000 the calldata costs at least (EIP-7623)")
    below.text should include("came to no more after refunds")
    // 44,812 come to 35,850, which is more than the floor of 25,000
    val above = spent(100)
    above.json \ "gasUsed" shouldBe JInt((21000 + 1600 + 22212) - (21000 + 1600 + 22212) / 5)
    above.json \ "calldataFloor" shouldBe JNothing
  }

  /** `frames` of an account without code, behind a frame that proves its key by a signature of the transaction. */
  private def proven(frames: Frame*): FrameTransaction =
    val claim = FrameTransaction.encodeClaim(FrameTransaction.addressKey(senderAddress), bytes(32).map(_ => 0.toByte))
    def tx(proof: ByteString) =
      val first = Frame(Frame.ModeProof, 0, Some(FrameTransaction.Secp256k1Verifier), 10000, 0, 0, claim ++ proof)
      framed(first +: frames*).copy(sender = senderAddress, nonce = 0)
    val sig =
      ECDSASignature.sign(FrameTransaction.signatureHash(tx(bytes(65))).toArray, senderKeyPair)
    tx(
      ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
        ByteString(UInt256(sig.s).bytes.toArray)
    )
  private def framed(frames: Frame*): FrameTransaction =
    FrameTransaction(bogota.chainId.value, Vector.empty, 1, smart, frames.toVector, BigInt(10).pow(15), 2, Nil)
  private val approve =
    Frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, 5000, 0, 0, ByteString.empty)
  private def send(to: Address, input: ByteString, state: BigInt = 0, value: BigInt = 0): Frame =
    Frame(Frame.ModeSender, 0, Some(to), 30000, state, value, input)

  it should "say what the frames used, and that their bytes cost more" taggedAs (UnitTest, RPCTest) in {
    val tx = framed(approve, send(stopping, bytes(2000)))
    val out = ran(SignedTransaction(tx), after, bogota, payer = smart).balanced
    val floor = FrameTransaction.calldataFloorGas(tx)
    // the entry of the sender's own warm account and 7 to approve, and that of a cold one
    val used = FrameTransaction.intrinsicGas(tx) + 107 + 3000
    used should be < floor
    out.json \ "gasUsed" shouldBe JInt(floor)
    out.json \ "calldataFloor" \ "usedBeforeRefunds" shouldBe JInt(used)
    out.text should include(
      s"Calldata Floor: the intrinsic gas and what the frames used are $used before refunds, less than the $floor its " +
        "frames' bytes cost at least (EIP-8141), which it paid instead\n"
    )
    (ran(SignedTransaction(framed(approve, send(stopping, bytes(8)))), after, bogota, payer = smart).text should not)
      .include("Floor")
  }

  it should "count the state gas of frames beside the floor" taggedAs (UnitTest, RPCTest) in {
    val tx = framed(approve, send(absent, bytes(2000), state = 200000, value = 1))
    val out = ran(SignedTransaction(tx), after, bogota, payer = smart, sent = 1).balanced
    out.json \ "gasUsed" shouldBe JInt(FrameTransaction.calldataFloorGas(tx) + 183600)
    out.text should include("which it paid instead, beside the state gas of 183600")
  }

  it should "take the fee of an account without code from it, and the floor by the price of a proof's bytes" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val tx = proven(approve.copy(stateLimit = 200000), send(stopping, bytes(2000)))
    val out = ran(SignedTransaction(tx), after, bogota).balanced
    val encoded = tx.frames.map(FrameTransaction.encodedFrameLength).sum
    out.json \ "calldataFloor" \ "gas" shouldBe JInt(12000 + 64 * (encoded - 65) + 48 * 65)
    out.json \ "gasUsed" shouldBe JInt(FrameTransaction.calldataFloorGas(tx))
    val listed = (out.json \ "frames" \ "listed").children
    val used = listed.map(_ \ "gasUsed").collect { case JInt(n) => n }
    used.head shouldBe 10000
    out.json \ "calldataFloor" \ "usedBeforeRefunds" shouldBe JInt(FrameTransaction.intrinsicGas(tx) + used.sum)
    out.text should include("what the frames used (a proof frame its whole gas limit) are")
    out.text should include(s"Payment: by $senderAddress (the sender)")
  }

  it should "take the fee from the account that approved to pay it, and not from the sender" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val tx = proven(
      approve.copy(flags = Frame.ApproveExecution, stateLimit = 200000),
      Frame(Frame.ModeVerify, Frame.ApprovePayment, Some(paying), 5000, 0, 0, ByteString.empty),
      send(stopping, bytes(8))
    )
    val out = ran(SignedTransaction(tx), after, bogota, payer = paying).balanced
    ran(SignedTransaction(tx), after, bogota).lost shouldBe 0
    out.json \ "feePayer" shouldBe JString(paying.toString)
    out.text should include(s"Payment: by $paying, approved in frame 2")
  }

  private def toItself(selector: Byte, data: ByteString): Frame =
    Frame(Frame.ModeSender, 0, None, 60000, 400000, 0, ByteString(selector) ++ data)

  it should "say what a refused set-delegate asked for, as the executor left it" taggedAs (UnitTest, RPCTest) in {
    def status(frame: Frame): (JValue, String) =
      val out = ran(SignedTransaction(proven(approve.copy(stateLimit = 200000), frame)), after, bogota).balanced
      (out.json \ "frames" \ "listed")(2) \ "status" -> out.text
    for to <- Seq(Address(0), FrameDefaultCode.DefaultAccount) do
      val (ended, text) = status(toItself(FrameDefaultCode.SetDelegateSelector, to.bytes))
      ended shouldBe JString("failed")
      text should include(s"asks for set-delegate to $to, which the default code refuses with a revert")
    val (ended, text) = status(toItself(FrameDefaultCode.SetDelegateSelector, stopping.bytes))
    ended shouldBe JString("success")
    text should include(s"asks for set-delegate, to run the code of $stopping and end the use of its key")
    for (value, words) <- Seq(1 -> "to give its vouch", 0 -> "to withdraw its vouch") do
      val data = bytes(32) ++ ByteString(new Array[Byte](31)) ++ ByteString(value.toByte)
      val (ended, text) = status(toItself(FrameDefaultCode.VouchSelector, data))
      ended shouldBe JString("success")
      text should include(s"asks for vouch, $words")
  }

  it should "say where the floor kept refunds of frames back" taggedAs (UnitTest, RPCTest) in {
    val tx = framed(approve, send(stopping, bytes(600)))
    val floor = FrameTransaction.calldataFloorGas(tx)
    val ran = floor - FrameTransaction.intrinsicGas(tx) + 500
    val receipt =
      FrameTxReceipt(floor, smart, Vector(FrameReceipt(1, 107, 0, Nil), FrameReceipt(1, ran - 107, 0, Nil)))
    val out = told(SignedTransaction(tx), receipt, after, bogota)
    out.text should include(
      s"are ${floor + 500} before refunds, and refunds cannot take that below the $floor its frames'"
    )
  }
