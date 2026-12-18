package com.chipprbots.ethereum.rlp

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.utils.Hex

/** The reader accepts only the canonical encoding of an item, as go-ethereum's rlp package (and core-geth's, which is
  * the same code) decodes it:
  *   - ErrCanonSize: a single byte below 0x80 written as a one-byte string (`81 05`), a string or list of fewer than 56
  *     bytes written in the long form (`b8 14 …`, `f8 14 …`), or a long-form length with a leading zero byte;
  *   - ErrValueTooLarge: an item that runs past the end of the input;
  *   - ErrElemTooLarge: an item that runs past the end of the list holding it;
  *   - ErrMoreThanOneValue: bytes after the item, for [[rawDecodeExact]] (rlp.DecodeBytes); [[rawDecode]] stays
  *     tolerant of them, as rlp.NewStream is for p2p messages, EIP-8 handshake bodies and discovery packets.
  *
  * Rows are from ethereum/tests RLPTests (commit 7693364be004b4a00f0efd8c1cba77becf2f87e0) and go-ethereum
  * rlp/decode_test.go.
  */
class RLPCanonicalDecodeSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private def bytes(hex: String): Array[Byte] = Hex.decode(hex)

  // ethereum/tests RLPTests/invalidRLPTest.json (all rows)
  private val EthereumTestsInvalid: Seq[(String, String)] = Seq(
    "int32Overflow" -> "bf0f000000000000021111",
    "int32Overflow2" -> "ff0f000000000000021111",
    "wrongSizeList" -> "f80180",
    "wrongSizeList2" -> "f80100",
    "incorrectLengthInArray" -> "b9002100dc2b275d0f74e8a53e6f4ec61b27f24278820be3f82ea2110e582081b0565df0",
    "randomRLP" -> "f861f83eb9002100dc2b275d0f74e8a53e6f4ec61b27f24278820be3f82ea2110e582081b0565df027b90015002d5ef8325ae4d034df55d4b58d0dfba64d61ddd17be00000b9001a00dae30907045a2f66fa36f2bb8aa9029cbb0b8a7b3b5c435ab331",
    "bytesShouldBeSingleByte00" -> "8100",
    "bytesShouldBeSingleByte01" -> "8101",
    "bytesShouldBeSingleByte7F" -> "817f",
    "leadingZerosInLongLengthArray1" -> "b90040000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f",
    "leadingZerosInLongLengthArray2" -> "b800",
    "leadingZerosInLongLengthList1" -> "fb00000040000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f",
    "leadingZerosInLongLengthList2" -> "f800",
    "nonOptimalLongLengthArray1" -> "b81000112233445566778899aabbccddeeff",
    "nonOptimalLongLengthArray2" -> "b801ff",
    "nonOptimalLongLengthList1" -> "f810000102030405060708090a0b0c0d0e0f",
    "nonOptimalLongLengthList2" -> "f803112233",
    "emptyEncoding" -> "",
    "lessThanShortLengthArray1" -> "81",
    "lessThanShortLengthArray2" -> "a0000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e",
    "lessThanShortLengthList1" -> "c5010203",
    "lessThanShortLengthList2" -> "e201020304050607",
    "lessThanLongLengthArray1" -> "ba010000aabbccddeeff",
    "lessThanLongLengthArray2" -> "b840ffeeddccbbaa99887766554433221100",
    "lessThanLongLengthList1" -> "f90180",
    "lessThanLongLengthList2" -> "ffffffffffffffffff0001020304050607"
  )

  // ethereum/tests RLPTests/rlptest.json (all rows, the encodings only)
  private val EthereumTestsValid: Seq[(String, String)] = Seq(
    "emptystring" -> "80",
    "bytestring00" -> "00",
    "bytestring01" -> "01",
    "bytestring7F" -> "7f",
    "shortstring" -> "83646f67",
    "shortstring2" -> "b74c6f72656d20697073756d20646f6c6f722073697420616d65742c20636f6e7365637465747572206164697069736963696e6720656c69",
    "longstring" -> "b8384c6f72656d20697073756d20646f6c6f722073697420616d65742c20636f6e7365637465747572206164697069736963696e6720656c6974",
    "longstring2" -> "b904004c6f72656d20697073756d20646f6c6f722073697420616d65742c20636f6e73656374657475722061646970697363696e6720656c69742e20437572616269747572206d6175726973206d61676e612c20737573636970697420736564207665686963756c61206e6f6e2c20696163756c697320666175636962757320746f72746f722e2050726f696e20737573636970697420756c74726963696573206d616c6573756164612e204475697320746f72746f7220656c69742c2064696374756d2071756973207472697374697175652065752c20756c7472696365732061742072697375732e204d6f72626920612065737420696d70657264696574206d6920756c6c616d636f7270657220616c6971756574207375736369706974206e6563206c6f72656d2e2041656e65616e2071756973206c656f206d6f6c6c69732c2076756c70757461746520656c6974207661726975732c20636f6e73657175617420656e696d2e204e756c6c6120756c74726963657320747572706973206a7573746f2c20657420706f73756572652075726e6120636f6e7365637465747572206e65632e2050726f696e206e6f6e20636f6e76616c6c6973206d657475732e20446f6e65632074656d706f7220697073756d20696e206d617572697320636f6e67756520736f6c6c696369747564696e2e20566573746962756c756d20616e746520697073756d207072696d697320696e206661756369627573206f726369206c756374757320657420756c74726963657320706f737565726520637562696c69612043757261653b2053757370656e646973736520636f6e76616c6c69732073656d2076656c206d617373612066617563696275732c2065676574206c6163696e6961206c616375732074656d706f722e204e756c6c61207175697320756c747269636965732070757275732e2050726f696e20617563746f722072686f6e637573206e69626820636f6e64696d656e74756d206d6f6c6c69732e20416c697175616d20636f6e73657175617420656e696d206174206d65747573206c75637475732c206120656c656966656e6420707572757320656765737461732e20437572616269747572206174206e696268206d657475732e204e616d20626962656e64756d2c206e6571756520617420617563746f72207472697374697175652c206c6f72656d206c696265726f20616c697175657420617263752c206e6f6e20696e74657264756d2074656c6c7573206c65637475732073697420616d65742065726f732e20437261732072686f6e6375732c206d65747573206163206f726e617265206375727375732c20646f6c6f72206a7573746f20756c747269636573206d657475732c20617420756c6c616d636f7270657220766f6c7574706174",
    "zero" -> "80",
    "smallint" -> "01",
    "smallint2" -> "10",
    "smallint3" -> "4f",
    "smallint4" -> "7f",
    "mediumint1" -> "8180",
    "mediumint2" -> "8203e8",
    "mediumint3" -> "830186a0",
    "mediumint4" -> "8f102030405060708090a0b0c0d0e0f2",
    "mediumint5" -> "9c0100020003000400050006000700080009000a000b000c000d000e01",
    "emptylist" -> "c0",
    "stringlist" -> "cc83646f6783676f6483636174",
    "multilist" -> "c6827a77c10401",
    "shortListMax1" -> "f784617364668471776572847a78637684617364668471776572847a78637684617364668471776572847a78637684617364668471776572",
    "longList1" -> "f840cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376",
    "longList2" -> "f90200cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376cf84617364668471776572847a786376",
    "listsoflists" -> "c4c2c0c0c0",
    "listsoflists2" -> "c7c0c1c0c3c0c1c0",
    "dictTest1" -> "ecca846b6579318476616c31ca846b6579328476616c32ca846b6579338476616c33ca846b6579348476616c34",
    "bigint" -> "a1010000000000000000000000000000000000000000000000000000000000000000"
  )

  "rawDecode" should "reject every ethereum/tests invalid RLP row with an RLPException" in {
    for (name, hex) <- EthereumTestsInvalid do
      withClue(s"$name ($hex): ") {
        an[RLPException] should be thrownBy rawDecode(bytes(hex))
        an[RLPException] should be thrownBy rawDecodeExact(bytes(hex))
      }
  }

  it should "decode every ethereum/tests valid RLP row and re-encode it to the same bytes" in {
    for (name, hex) <- EthereumTestsValid do
      withClue(s"$name: ") {
        Hex.toHexString(encode(rawDecode(bytes(hex)))) shouldBe hex
        Hex.toHexString(encode(rawDecodeExact(bytes(hex)))) shouldBe hex
      }
  }

  // go-ethereum rlp/decode_test.go: ErrCanonSize
  private val NonCanonicalSize = Seq(
    "8100", // a byte below 0x80 written as a one-byte string
    "8101",
    "8105",
    "8133",
    "817f",
    "b800", // a long-form string of fewer than 56 bytes
    "b90000", // a long-form length with a leading zero byte
    "b90055",
    "ba0002ffff",
    "f800", // a long-form list of fewer than 56 bytes
    "f90000",
    "f90055",
    "fa0002ffff",
    "b814" + "11" * 20, // a 20-byte string in the long form
    "b837" + "11" * 55, // 55 bytes is still short
    "f814" + "11" * 20, // a 20-byte list payload in the long form
    "f837" + "11" * 55,
    "b90038" + "11" * 56, // 56 bytes, with a two-byte length of length
    "f90038" + "11" * 56
  )

  it should "reject a non-canonical size (ErrCanonSize), at the top level and inside a list" in {
    for hex <- NonCanonicalSize do
      withClue(s"$hex: ") {
        an[RLPException] should be thrownBy rawDecode(bytes(hex))
        // the same item as the only element of a list
        val payload = bytes(hex)
        val nested = encodeListHeader(payload.length) ++ payload
        an[RLPException] should be thrownBy rawDecode(nested)
      }
  }

  // go-ethereum rlp/decode_test.go: ErrValueTooLarge, ErrElemTooLarge
  private val Overruns = Seq(
    "81", // a string with no content
    "83010203".dropRight(2), // a 3-byte string with 2 bytes
    "bfffffffffffffffffff", // a length beyond the input
    "b838" + "11" * 55, // one content byte short
    "c801", // a list beyond the input
    "c48301 02".replace(" ", ""), // a list whose last item is cut short by the end of the input
    "c8c9010101010101010101", // an item larger than its list
    "cd04040404ffffffffffffffffff0303",
    "c2830102", // an item that runs past the list it is in
    "c3c2830102", // ... inside a nested list
    "bc80000000" // a four-byte length with the top bit set
  )

  it should "reject an item that runs past its input or past its list (ErrValueTooLarge, ErrElemTooLarge)" in {
    for hex <- Overruns do
      withClue(s"$hex: ") {
        an[RLPException] should be thrownBy rawDecode(bytes(hex))
      }
  }

  it should "accept the canonical boundary encodings" in {
    val accepted = Seq(
      "00",
      "7f",
      "80",
      "8180", // 0x80 itself is a one-byte string
      "81ff",
      "b7" + "11" * 55, // 55 bytes: the longest short string
      "b838" + "11" * 56, // 56 bytes: the shortest long string
      "b90100" + "11" * 256,
      "c0",
      "f7" + "11" * 55,
      "f838" + "11" * 56,
      "f90100" + "11" * 256,
      "c3c28180"
    )
    for hex <- accepted do
      withClue(s"$hex: ") {
        Hex.toHexString(encode(rawDecodeExact(bytes(hex)))) shouldBe hex
      }
  }

  "rawDecodeExact" should "reject bytes after the item (ErrMoreThanOneValue), where rawDecode ignores them" in {
    for hex <- Seq("c000", "8000", "0101", "c0c0", "820102ff", "f838" + "11" * 56 + "00") do
      withClue(s"$hex: ") {
        noException should be thrownBy rawDecode(bytes(hex))
        an[RLPException] should be thrownBy rawDecodeExact(bytes(hex))
      }
  }

  it should "reject empty input" in {
    an[RLPException] should be thrownBy rawDecodeExact(Array.empty[Byte])
  }

  "nextElementIndex" should "apply the same size rules" in {
    an[RLPException] should be thrownBy nextElementIndex(bytes("8105"), 0)
    an[RLPException] should be thrownBy nextElementIndex(bytes("f814" + "11" * 20), 0)
    nextElementIndex(bytes("c3c28180" + "00"), 0) shouldBe 4
  }

  // Every byte string fukuii stores as RLP is written by `encode`, so the strict reader must read back whatever it writes.
  private val genValue: Gen[RLPValue] =
    Gen.oneOf(
      Gen.choose(0, 4).flatMap(n => Gen.listOfN(n, Gen.choose(0, 255)).map(l => RLPValue(l.map(_.toByte).toArray))),
      Gen.choose(50, 300).flatMap(n => Gen.listOfN(n, Gen.choose(0, 255)).map(l => RLPValue(l.map(_.toByte).toArray)))
    )

  private def genItem(depth: Int): Gen[RLPEncodeable] =
    if depth == 0 then genValue
    else
      Gen.frequency(
        3 -> genValue,
        1 -> Gen.choose(0, 6).flatMap(n => Gen.listOfN(n, genItem(depth - 1)).map(items => RLPList(items*)))
      )

  "encode" should "produce bytes the strict reader decodes back to the same bytes" in {
    forAll(genItem(4), minSuccessful(500)) { item =>
      val encoded = encode(item)
      encode(rawDecodeExact(encoded)).toSeq shouldBe encoded.toSeq
    }
  }

  private def encodeListHeader(length: Int): Array[Byte] =
    if length < 56 then Array((0xc0 + length).toByte)
    else
      val len = BigInt(length).toByteArray.dropWhile(_ == 0)
      (0xf7 + len.length).toByte +: len
