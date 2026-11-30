package com.chipprbots.ethereum.rlp

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.utils.Hex

/** Integer fields of consensus objects decode as go-ethereum's rlp package decodes `uint64`, `uint256.Int` and
  * `*big.Int` (rows from go-ethereum rlp/decode_test.go).
  */
class CanonicalIntSpec extends AnyFlatSpec with Matchers:

  import CanonicalInt.*

  private def item(hex: String): RLPEncodeable = rawDecodeExact(Hex.decode(hex))

  "CanonicalInt.decode" should "read the canonical encodings" in {
    decode(item("80"), "f", Uint64Bytes) shouldBe 0
    decode(item("01"), "f", Uint64Bytes) shouldBe 1
    decode(item("7f"), "f", Uint64Bytes) shouldBe 127
    decode(item("8180"), "f", Uint64Bytes) shouldBe 128
    decode(item("820505"), "f", Uint64Bytes) shouldBe 0x0505
    decode(item("88ffffffffffffffff"), "f", Uint64Bytes) shouldBe BigInt("18446744073709551615")
    decode(item("a0" + "ff" * 32), "f", Uint256Bytes) shouldBe (BigInt(1) << 256) - 1
    decode(item("a1" + "01" + "00" * 32), "f", Unbounded) shouldBe BigInt(1) << 256
  }

  it should "refuse a leading zero byte, the single byte 00 included (ErrCanonInt)" in {
    for hex <- Seq("00", "820002", "8200ff", "88" + "00" + "ff" * 7, "a1" + "00" + "ff" * 32) do
      withClue(s"$hex: ") {
        (the[RLPException] thrownBy decode(item(hex), "field", Unbounded)).getMessage should
          include("field: non-canonical integer")
      }
  }

  it should "refuse a value wider than the field (errUintOverflow, errUint256Large)" in {
    (the[RLPException] thrownBy decode(item("89000000000000000001"), "nonce", Uint64Bytes)).getMessage should include(
      "nonce: integer of 9 bytes is wider than 8 bytes"
    )
    (the[RLPException] thrownBy decode(item("a1" + "01" + "00" * 32), "value", Uint256Bytes)).getMessage should
      include("value: integer of 33 bytes is wider than 32 bytes")
  }

  it should "refuse a list (ErrExpectedString)" in {
    an[RLPException] should be thrownBy decode(item("c0"), "field", Unbounded)
  }
