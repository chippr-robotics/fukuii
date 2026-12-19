package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** EIP-8141 frame transactions (type 0x06) in JSON-RPC (B-733): the transaction object (`eth_getTransactionByHash`, by
  * block and index, full blocks and pending all share one encoder) and the receipt (`eth_getTransactionReceipt`,
  * `eth_getBlockReceipts`).
  */
class FrameTxRpcJsonSpec extends AnyFlatSpec with Matchers:
  import EthTxJsonMethodsImplicits.given

  private given BlockchainConfig = Config.blockchains.blockchainConfig

  private val zero32 = ByteString(new Array[Byte](32))
  private val blobHash = BlobVersionedHash(ByteString(Array[Byte](1) ++ Array.fill[Byte](31)(7)))
  private val sender = Address(0xaa)
  private val target = Address(0xbb)

  private val frames = Vector(
    Frame(Frame.ModeVerify, 0x03, Some(target), 10_000, 0, 0, ByteString(1, 2)),
    Frame(Frame.ModeSender, 0, None, 50_000, 7, 5, ByteString.empty)
  )

  private def frameTx(blobs: List[BlobVersionedHash] = Nil) =
    FrameTransaction(1, Vector.empty, 9, sender, frames, 1_000_000, 3, blobs)

  private def header(blobExcess: Boolean) =
    if blobExcess then
      Fixtures.Blocks.ValidBlock.header
        .copy(extraFields = BlockHeader.HeaderExtraFields.HefPostCancun(10, zero32, 131072, 200_000_000, zero32))
    else Fixtures.Blocks.ValidBlock.header

  private def field(o: JValue, name: String): Option[JValue] = o match
    case JObject(fs) => fs.collectFirst { case (`name`, v) => v }
    case _           => None

  "the frame transaction object" should "render sender, nonce, fees and the frames, and no ECDSA fields" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val json = transactionResponseJsonEncoder.encodeJson(
      TransactionResponse(SignedTransaction(frameTx(List(blobHash))), Some(header(true)), Some(2))
    )
    field(json, "type") shouldBe Some(JString("0x6"))
    field(json, "sender") shouldBe None // PR-907: the sender is `from`
    field(json, "from") shouldBe Some(JString("0x" + "00" * 19 + "aa"))
    field(json, "from") shouldBe Some(JString("0x" + "00" * 19 + "aa"))
    field(json, "nonce") shouldBe Some(JString("0x9"))
    field(json, "chainId") shouldBe Some(JString("0x1"))
    field(json, "maxFee") shouldBe Some(JString("0xf4240"))
    field(json, "maxPriorityFeePerGas") shouldBe Some(JString("0x3"))
    field(json, "blobVersionedHashes") shouldBe Some(JArray(List(JString("0x01" + "07" * 31))))
    field(json, "nonceKeys") shouldBe Some(JArray(Nil))
    // go-ethereum's RPCTransaction: `maxFee` is the budget and there is no per-gas `maxFeePerGas`; no ECDSA fields
    for absent <- List("v", "r", "s", "yParity", "maxFeePerGas", "accessList") do
      withClue(absent)(field(json, absent) shouldBe None)
    field(json, "to") shouldBe Some(JNull)
    field(json, "value") shouldBe Some(JString("0x0"))
    field(json, "input") shouldBe Some(JString("0x"))

    val JArray(fs) = field(json, "frames").get: @unchecked
    fs.size shouldBe 2
    field(fs.head, "mode") shouldBe Some(JString("0x1"))
    field(fs.head, "flags") shouldBe Some(JString("0x3"))
    field(fs.head, "target") shouldBe Some(JString("0x" + "00" * 19 + "bb"))
    field(fs.head, "executionGas") shouldBe Some(JString("0x2710"))
    field(fs.head, "stateGas") shouldBe Some(JString("0x0"))
    field(fs.head, "data") shouldBe Some(JString("0x0102"))
    // a null target runs at the sender
    field(fs(1), "mode") shouldBe Some(JString("0x2"))
    field(fs(1), "target") shouldBe Some(JNull)
    field(fs(1), "stateGas") shouldBe Some(JString("0x7"))
    field(fs(1), "value") shouldBe Some(JString("0x5"))
    field(fs(1), "data") shouldBe Some(JString("0x"))
  }

  // execution-apis PR-909 "Transaction object": `gas` is the transaction gas limit (intrinsic plus every frame's limits,
  // or the calldata floor plus the state limits), the root `gas` of its callTracer trace.
  it should "carry the transaction gas limit as `gas`" taggedAs (UnitTest, RPCTest) in {
    val t = frameTx()
    val json = transactionResponseJsonEncoder.encodeJson(
      TransactionResponse(SignedTransaction(t), Some(header(false)), Some(0))
    )
    field(json, "gas") shouldBe Some(JString("0x" + FrameTransaction.maxGas(t).toString(16)))
  }

  it should "render a pending frame transaction the same way (no block fields)" taggedAs (UnitTest, RPCTest) in {
    val json = transactionResponseJsonEncoder.encodeJson(TransactionResponse(SignedTransaction(frameTx())))
    field(json, "blockHash") shouldBe Some(JNull)
    field(json, "frames").map { case JArray(l) => l.size; case _ => -1 } shouldBe Some(2)
    field(json, "v") shouldBe None
  }

  it should "render nonce keys as decoded (invalid, but readable) and leave non-frame transactions untouched" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val keyed = frameTx().copy(nonceKeys = Vector(BigInt(1), BigInt(2)), nonce = 4)
    val json = transactionResponseJsonEncoder.encodeJson(TransactionResponse(SignedTransaction(keyed)))
    field(json, "nonceKeys") shouldBe Some(JArray(List(JString("0x1"), JString("0x2"))))
    field(json, "nonce") shouldBe Some(JString("0x4"))

    val legacy = TransactionResponse(
      SignedTransaction(
        LegacyTransaction(0, GasPrice(7), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
        com.chipprbots.ethereum.crypto.ECDSASignature(BigInt(1), BigInt(1), BigInt(27))
      )
    )
    val lj = transactionResponseJsonEncoder.encodeJson(legacy)
    for absent <- List("frames", "sender", "maxFee", "nonceKeys") do withClue(absent)(field(lj, absent) shouldBe None)
  }

  it should "marshal a frame transaction as go-ethereum's Transaction.MarshalJSON does (eth_signTransaction, fill)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val json = SignTransactionResult.encodeTransaction(SignedTransaction(frameTx()), None)
    field(json, "type") shouldBe Some(JString("0x6"))
    field(json, "sender") shouldBe Some(JString("0x" + "00" * 19 + "aa"))
    field(json, "from") shouldBe None
    field(json, "maxFee") shouldBe Some(JString("0xf4240"))
    field(json, "maxFeePerGas") shouldBe Some(JNull)
    field(json, "maxPriorityFeePerGas") shouldBe Some(JString("0x3"))
    field(json, "nonceKeys") shouldBe None // omitempty: the reserved list is empty
    val JArray(fs) = field(json, "frames").get: @unchecked
    fs.size shouldBe 2
    field(fs.head, "mode") shouldBe Some(JString("0x1"))
    field(fs.head, "target") shouldBe Some(JString("0x" + "00" * 19 + "bb"))
    field(fs.head, "gasLimit") shouldBe Some(JString("0x2710"))
    field(fs.head, "stateGasLimit") shouldBe Some(JString("0x0"))
    field(fs(1), "target") shouldBe None // null target: key omitted
    field(fs(1), "stateGasLimit") shouldBe Some(JString("0x7"))
    field(fs(1), "value") shouldBe Some(JString("0x5"))
    field(fs(1), "data") shouldBe Some(JString("0x"))
  }

  private def receiptJson(tx: FrameTransaction, hdr: BlockHeader): JValue =
    val log0 = TxLogEntry(Address(0xcc), Seq(ByteString(1)), ByteString(9))
    val log1 = TxLogEntry(Address(0xdd), Nil, ByteString.empty)
    val receipt = FrameTxReceipt(
      cumulativeGasUsed = 90_000,
      payer = Address(0xee),
      frames = Vector(
        FrameReceipt(FrameReceipt.Success, 21_000, 0, Seq(log0)),
        FrameReceipt(FrameReceipt.Failure, 5_000, 3, Nil),
        FrameReceipt(FrameReceipt.Skipped, 0, 0, Seq(log1))
      )
    )
    receiptJsonOf(receipt, tx, hdr)

  private def receiptJsonOf(receipt: Receipt, tx: FrameTransaction, hdr: BlockHeader): JValue =
    transactionReceiptResponseJsonEncoder.encodeJson(
      TransactionReceiptResponse(receipt, SignedTransaction(tx), sender, 1, hdr, 90_000, 4)
    )

  "the frame transaction receipt" should "carry the payer and each frame's result, logs indexed block-wide" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val json = receiptJson(frameTx(), header(false))
    field(json, "type") shouldBe Some(JString("0x6"))
    field(json, "payer") shouldBe Some(JString("0x" + "00" * 19 + "ee"))
    field(json, "from") shouldBe Some(JString("0x" + "00" * 19 + "aa"))
    field(json, "status") shouldBe Some(JString("0x0")) // a failed and a skipped frame (B-877)
    field(json, "blobGasUsed") shouldBe None
    field(json, "blobGasPrice") shouldBe None

    val JArray(frs) = field(json, "frameReceipts").get: @unchecked
    frs.map(field(_, "status").get) shouldBe List(JString("0x1"), JString("0x0"), JString("0x2"))
    field(frs.head, "executionGasUsed") shouldBe Some(JString("0x5208"))
    field(frs(1), "executionGasUsed") shouldBe Some(JString("0x1388"))
    field(frs(1), "stateGasUsed") shouldBe Some(JString("0x3"))
    field(frs(1), "gasUsed") shouldBe Some(JString("0x138b")) // executionGasUsed + stateGasUsed (PR-907)
    val JArray(l0) = field(frs.head, "logs").get: @unchecked
    val JArray(l2) = field(frs(2), "logs").get: @unchecked
    field(l0.head, "logIndex") shouldBe Some(JString("0x4"))
    field(l2.head, "logIndex") shouldBe Some(JString("0x5"))
    val JArray(all) = field(json, "logs").get: @unchecked
    all.size shouldBe 2
  }

  it should "show blobGasUsed and blobGasPrice when the transaction carries blob hashes, as type 3 does" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val hdr = header(true)
    val json = receiptJson(frameTx(List(blobHash, blobHash)), hdr)
    field(json, "blobGasUsed") shouldBe Some(JString("0x40000")) // 2 * 131072
    val price = BlobGasUtils.getBlobGasPrice(hdr.excessBlobGas.get, hdr.unixTimestamp, summon[BlockchainConfig])
    field(json, "blobGasPrice") shouldBe Some(JString("0x" + price.toString(16)))
  }

  // PR-907 @ ee6168bf: a PROOF frame (mode 0x3) leads the frame list, carries `k || m || key || msg || proof` in `data`
  // (EIP-8141 @ e20631d9), and the transaction object has no `signatures`; its receipt has one entry per frame, the
  // proof frame's included.
  private val verifier = Address(0x81a1)
  private val claim =
    ByteString(0x20, 0x20) ++ ByteString(Array.fill[Byte](31)(0) ++ Array[Byte](0x11) ++ Array.fill[Byte](32)(0))
  private val proofBytes = ByteString(Array.fill[Byte](65)(5))
  private val proofFrame = Frame(Frame.ModeProof, 0, Some(verifier), 3_000, 0, 0, claim ++ proofBytes)
  private def proofTx = frameTx().copy(frames = proofFrame +: frames)

  "a frame transaction with a proof frame" should "render the proof frame first, with no signatures and nonceKeys []" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val json = transactionResponseJsonEncoder.encodeJson(
      TransactionResponse(SignedTransaction(proofTx), Some(header(false)), Some(0))
    )
    val JArray(fs) = field(json, "frames").get: @unchecked
    fs.size shouldBe 3
    field(fs.head, "mode") shouldBe Some(JString("0x3"))
    field(fs.head, "flags") shouldBe Some(JString("0x0"))
    field(fs.head, "target") shouldBe Some(JString("0x" + "00" * 18 + "81a1"))
    field(fs.head, "executionGas") shouldBe Some(JString("0xbb8"))
    field(fs.head, "stateGas") shouldBe Some(JString("0x0"))
    field(fs.head, "value") shouldBe Some(JString("0x0"))
    field(fs.head, "data") shouldBe Some(JString("0x2020" + "00" * 31 + "11" + "00" * 32 + "05" * 65))
    field(fs(1), "mode") shouldBe Some(JString("0x1"))
    // `nonceKeys` stays `[]`: PR-907 lets it be omitted, and EIP-8141 @ 2a8d5a46 only requires it empty
    field(json, "nonceKeys") shouldBe Some(JArray(Nil))
    for absent <- List("signatures", "v", "r", "s", "yParity") do withClue(absent)(field(json, absent) shouldBe None)
  }

  it should "give its receipt one entry per frame, the proof frame first and charged its whole limit" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val receipt = FrameTxReceipt(
      cumulativeGasUsed = 90_000,
      payer = Address(0xee),
      frames = Vector(
        FrameReceipt(FrameReceipt.Success, 3_000, 0, Nil),
        FrameReceipt(FrameReceipt.Success, 21_000, 0, Nil),
        FrameReceipt(FrameReceipt.Success, 7_000, 2, Nil)
      )
    )
    val json = receiptJsonOf(receipt, proofTx, header(false))
    field(json, "status") shouldBe Some(JString("0x1"))
    field(json, "signatures") shouldBe None
    val JArray(frs) = field(json, "frameReceipts").get: @unchecked
    frs.size shouldBe proofTx.frames.size
    field(frs.head, "status") shouldBe Some(JString("0x1"))
    field(frs.head, "executionGasUsed") shouldBe Some(JString("0xbb8"))
    field(frs.head, "stateGasUsed") shouldBe Some(JString("0x0"))
    field(frs.head, "gasUsed") shouldBe Some(JString("0xbb8"))
  }

  it should "leave payer and frameReceipts off every other receipt type" taggedAs (UnitTest, RPCTest) in {
    val legacyReceipt =
      LegacyReceipt.withHashOutcome(zero32, 21_000, BloomFilter(ByteString(new Array[Byte](256))), Nil)
    val json = receiptJsonOf(legacyReceipt, frameTx(), header(false))
    field(json, "payer") shouldBe None
    field(json, "frameReceipts") shouldBe None
  }
