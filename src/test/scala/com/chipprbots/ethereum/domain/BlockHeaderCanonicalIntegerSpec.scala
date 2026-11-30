package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.Withdrawal.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

import BlockHeaderImplicits.*

/** A block header's integer fields decode as go-ethereum's (and core-geth's) `types.Header` fields do: no leading zero
  * byte (ErrCanonInt, the single byte `00` included), and `uint64` fields (gasLimit, gasUsed, timestamp, blobGasUsed,
  * excessBlobGas, slotNumber) at most 8 bytes. The `*big.Int` fields (difficulty, number, baseFee) have no width limit.
  * Withdrawals are `uint64` index, validator index and amount, and a 20-byte address.
  */
class BlockHeaderCanonicalIntegerSpec extends AnyFlatSpec with Matchers:

  private val base = Fixtures.Blocks.ValidBlock.header
  private val h32 = ByteString(Array.fill[Byte](32)(0x11.toByte))

  /** (label, header, index of each integer field, max bytes or None for big.Int) */
  private val headers: List[(String, BlockHeader, Map[String, (Int, Option[Int])])] =
    val baseFields = Map(
      "difficulty" -> (7, None),
      "number" -> (8, None),
      "gasLimit" -> (9, Some(8)),
      "gasUsed" -> (10, Some(8)),
      "timestamp" -> (11, Some(8))
    )
    List(
      ("pre-London (ETC)", base, baseFields),
      ("Olympia (ETC)", base.copy(extraFields = HefPostOlympia(BigInt(7))), baseFields + ("baseFee" -> (15, None))),
      (
        "Amsterdam",
        base.copy(extraFields = HefPostAmsterdam(BigInt(7), h32, BigInt(1), BigInt(2), h32, h32, h32, BigInt(3))),
        baseFields ++ Map(
          "baseFee" -> (15, None),
          "blobGasUsed" -> (17, Some(8)),
          "excessBlobGas" -> (18, Some(8)),
          "slotNumber" -> (22, Some(8))
        )
      )
    )

  private def items(header: BlockHeader): Vector[RLPEncodeable] =
    rawDecode(header.toBytes: Array[Byte]).asInstanceOf[RLPList].items.toVector

  private def edit(header: BlockHeader, index: Int, item: RLPEncodeable): Array[Byte] =
    rlp.encode(RLPList(items(header).updated(index, item)*))

  private def refused(label: String, bytes: Array[Byte], text: String): Unit =
    withClue(s"$label: ") {
      (the[RLPException] thrownBy bytes.toBlockHeader).getMessage should include(text)
    }

  "a block header" should "decode from its canonical encoding and re-encode to the same bytes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for (label, header, _) <- headers do
      withClue(s"$label: ") {
        val bytes: Array[Byte] = header.toBytes
        val decoded = bytes.toBlockHeader
        decoded shouldBe header
        (decoded.toBytes: Array[Byte]).toSeq shouldBe bytes.toSeq
      }
  }

  it should "refuse every integer field with a leading zero byte (ErrCanonInt)" taggedAs (UnitTest, ConsensusTest) in {
    for
      (label, header, fields) <- headers
      (field, (index, _)) <- fields
    do
      val value = items(header)(index).asInstanceOf[RLPValue].bytes
      refused(s"$label $field", edit(header, index, RLPValue(0.toByte +: value)), s"block header $field")
  }

  it should "refuse zero written as the single byte 00" taggedAs (UnitTest, ConsensusTest) in {
    for (label, header, fields) <- headers do
      refused(s"$label gasUsed", edit(header, fields("gasUsed")._1, RLPValue(Array(0.toByte))), "non-canonical integer")
  }

  it should "refuse a uint64 field wider than 8 bytes, and decode a big.Int field of any width" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val nine = RLPValue(1.toByte +: Array.fill[Byte](8)(0))
    val wide = RLPValue(1.toByte +: Array.fill[Byte](32)(0))
    for
      (label, header, fields) <- headers
      (field, (index, maxBytes)) <- fields
    do
      maxBytes match
        case Some(_) => refused(s"$label $field", edit(header, index, nine), "integer of 9 bytes")
        case None =>
          withClue(s"$label $field: ")(noException should be thrownBy edit(header, index, wide).toBlockHeader)
  }

  it should "refuse a byte below 0x80 written as a one-byte string (ErrCanonSize)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (_, header, fields) = headers.last
    val index = fields("slotNumber")._1
    val parts = items(header)
    parts(index).asInstanceOf[RLPValue].bytes.toSeq shouldBe Seq(3.toByte)
    val payload = parts.zipWithIndex.flatMap { case (item, i) =>
      if i == index then Seq(0x81.toByte, 3.toByte) else rlp.encode(item).toSeq
    }.toArray
    val len = BigInt(payload.length).toByteArray.dropWhile(_ == 0)
    val bytes = ((0xf7 + len.length).toByte +: len) ++ payload
    (the[RLPException] thrownBy bytes.toBlockHeader).getMessage should include("non-canonical size")
  }

  // ── withdrawals ───────────────────────────────────────────────────────────

  private val withdrawal = Withdrawal(BigInt(1), BigInt(2), Address(ByteString(Array.fill[Byte](20)(0x44.toByte))), 3)

  private def withdrawalWith(index: Int, item: RLPEncodeable): RLPList =
    val parts = withdrawal.toRLPEncodable.asInstanceOf[RLPList].items.toVector
    RLPList(parts.updated(index, item)*)

  "a withdrawal" should "decode from its canonical encoding" taggedAs (UnitTest, ConsensusTest) in {
    withdrawal.toRLPEncodable.toWithdrawal shouldBe withdrawal
  }

  it should "refuse a leading zero byte or more than 8 bytes in index, validator index and amount" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for (field, index) <- List("index" -> 0, "validatorIndex" -> 1, "amount" -> 3) do
      withClue(s"$field: ") {
        val value = withdrawal.toRLPEncodable.asInstanceOf[RLPList].items(index).asInstanceOf[RLPValue].bytes
        an[RLPException] should be thrownBy withdrawalWith(index, RLPValue(0.toByte +: value)).toWithdrawal
        an[RLPException] should be thrownBy withdrawalWith(
          index,
          RLPValue(1.toByte +: Array.fill[Byte](8)(0))
        ).toWithdrawal
      }
  }

  it should "refuse an address that is not 20 bytes" taggedAs (UnitTest, ConsensusTest) in {
    for n <- List(0, 19, 21) do
      withClue(s"$n bytes: ") {
        an[RLPException] should be thrownBy withdrawalWith(2, RLPValue(Array.fill[Byte](n)(0x44.toByte))).toWithdrawal
      }
  }
