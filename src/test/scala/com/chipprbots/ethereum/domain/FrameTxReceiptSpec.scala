package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ReceiptStorage
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.ReceiptBloomEnc
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.ReceiptBloomFreeEnc
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*

/** EIP-8141's receipt (EIPs PR-12714 @ 75fa26cc, "Receipt Encoding" and "Networking"). The EIP ships no receipt
  * vectors, so the expected bytes are derived by hand from its grammar, item by item, in the comments below: `0x06 ||
  * rlp([cumulative_gas_used, payer, [[status, [execution, state], logs], ...]])`.
  */
class FrameTxReceiptSpec extends AnyFlatSpec with Matchers:

  private val payer = Address(ByteString(Array.fill[Byte](20)(0x11)))
  private val log = TxLogEntry(payer, Seq(ByteString(Array.fill[Byte](32)(0x22))), ByteString(Array[Byte](0x33)))

  // frame 0: status 1, gas [100, 0], no logs; frame 1: skipped (status 2), gas [0, 0], no logs
  private val receipt = FrameTxReceipt(
    BigInt(0x5208),
    payer,
    Vector(FrameReceipt(FrameReceipt.Success, 100, 0, Nil), FrameReceipt(FrameReceipt.Skipped, 0, 0, Nil))
  )

  // 06                                       type
  // e5                                       list, 37 bytes
  //   82 5208                                cumulative_gas_used = 21000
  //   94 11 x 20                             payer
  //   cc                                     frame receipts, 12 bytes
  //     c5 01 c2 64 80 c0                    [1, [100, 0], []]
  //     c5 02 c2 80 80 c0                    [2, [0, 0], []]
  private val expected =
    "06e5825208" + "94" + "11" * 20 + "cc" + "c501c26480c0" + "c502c28080c0"

  "a frame transaction receipt" should "encode byte-exactly as the EIP's ReceiptPayload and decode back" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Hex.toHexString(receipt.toBytes) shouldBe expected
    Hex.decode(expected).toReceipt shouldBe receipt
  }

  it should "derive its logs, bloom and single status from the frames" taggedAs (UnitTest, ConsensusTest) in {
    // 2026-12-12: 1 only if every frame succeeded (go-ethereum hegota-devnet-0 FrameTxStatus; execution-apis PR-907)
    receipt.postTransactionStateHash shouldBe FailureOutcome // a skipped frame
    val ok = FrameTxReceipt(1, payer, Vector(FrameReceipt(1, 1, 0, Seq(log)), FrameReceipt(1, 1, 0, Seq(log, log))))
    ok.postTransactionStateHash shouldBe SuccessOutcome
    ok.logs shouldBe Seq(log, log, log)
    ok.logsBloomFilter shouldBe BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(Seq(log)))
    ok.toBytes.toReceipt shouldBe ok
  }

  it should "derive status 1 only if every frame succeeded, as go-ethereum's FrameTxStatus" taggedAs (UnitTest) in {
    def status(statuses: Int*): TransactionOutcome =
      FrameTxReceipt(1, payer, statuses.map(FrameReceipt(_, 1, 0, Nil)).toVector).postTransactionStateHash
    status(1, 1, 1) shouldBe SuccessOutcome
    status(1, 0, 1) shouldBe FailureOutcome // one failed frame
    status(1, 2) shouldBe FailureOutcome // one skipped frame
    status(0) shouldBe FailureOutcome
    status(7) shouldBe FailureOutcome // geth: anything but 1 is failed (the decoder refuses it, so it cannot be stored)
    status() shouldBe SuccessOutcome // geth: no frames, no failure
  }

  it should "travel on eth/68 as one byte string and on eth/69 as [tx-type, cumulative-gas, payer, frames]" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    ReceiptBloomEnc(receipt).toRLPEncodable match
      case RLPValue(bytes) => Hex.toHexString(bytes) shouldBe expected
      case other           => fail(s"eth/68 frame receipt is not one byte string: $other")
    val eth69 = ReceiptBloomFreeEnc(receipt).toRLPEncodable
    Hex.toHexString(rlp.encode(eth69)) shouldBe "e6" + "06" + "825208" + "94" + "11" * 20 + "cc" + "c501c26480c0" +
      "c502c28080c0"
    eth69.toEth69Receipt shouldBe receipt
  }

  it should "be refused with an unknown status, a short payer or a non-canonical integer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def payload(status: Array[Byte], payerBytes: Array[Byte], cumulative: Array[Byte]) =
      RLPList(
        RLPValue(cumulative),
        RLPValue(payerBytes),
        RLPList(
          RLPList(RLPValue(status), RLPList(RLPValue(Array.emptyByteArray), RLPValue(Array.emptyByteArray)), RLPList())
        )
      )
    val good = payload(Array[Byte](1), payer.toArray, Array[Byte](1))
    decodeFrameTxReceiptPayload(good).frames.head.status shouldBe 1
    an[Exception] should be thrownBy decodeFrameTxReceiptPayload(payload(Array[Byte](3), payer.toArray, Array[Byte](1)))
    an[Exception] should be thrownBy decodeFrameTxReceiptPayload(
      payload(Array[Byte](1), payer.toArray.drop(1), Array[Byte](1))
    )
    an[Exception] should be thrownBy decodeFrameTxReceiptPayload(
      payload(Array[Byte](1), payer.toArray, Array[Byte](0, 1))
    )
  }

  it should "round-trip through receipt storage beside the existing receipt types" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val storage = new ReceiptStorage(EphemDataSource())
    val legacy = LegacyReceipt(SuccessOutcome, 21000, BloomFilter.Empty, Nil)
    val hash = ByteString(Array.fill[Byte](32)(1))
    storage.put(hash, Seq(legacy, receipt, Type02Receipt(legacy))).commit()
    storage.get(hash) shouldBe Some(Seq(legacy, receipt, Type02Receipt(legacy)))
  }
