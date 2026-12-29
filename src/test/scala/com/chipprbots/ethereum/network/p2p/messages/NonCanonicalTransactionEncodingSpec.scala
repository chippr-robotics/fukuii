package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.*
import com.chipprbots.ethereum.network.p2p.EthereumMessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder.MalformedMessageError
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

/** A transaction decodes only from its canonical encoding, as go-ethereum's (and core-geth's) rlp package decodes it:
  *   - an integer with a leading zero byte, the single byte `00` included, is refused (ErrCanonInt);
  *   - an integer wider than its Go type is refused: `uint64` nonce and gas, and every `uint256.Int` field of a blob or
  *     set-code transaction. The `*big.Int` fields of legacy, EIP-2930 and EIP-1559 transactions have no width limit;
  *   - a byte below 0x80 written as a one-byte string is refused by the reader (ErrCanonSize);
  *   - bytes after the transaction, or after a typed transaction's payload, are refused (rlp.DecodeBytes,
  *     ErrMoreThanOneValue).
  *
  * Every message carrying one is refused.
  */
class NonCanonicalTransactionEncodingSpec extends AnyFlatSpec with Matchers:

  import ETHPackets.SignedTransactions.*

  private val Sig = ECDSASignature(BigInt(1), BigInt(2), BigInt(27))
  private val Recipient = Some(Address(ByteString(Array.fill[Byte](20)(0x33.toByte))))
  private val Hash32 = ByteString(0x01.toByte +: Array.fill[Byte](31)(0))

  private val legacy =
    SignedTransaction(LegacyTransaction(5, GasPrice(3), GasAmount(50000), Recipient, 7, ByteString.empty), Sig).toBytes
  private val type1 = SignedTransaction(
    TransactionWithAccessList(1, 5, GasPrice(3), GasAmount(50000), Recipient, 7, ByteString.empty, Nil),
    Sig
  ).toBytes
  private val type2 = SignedTransaction(
    TransactionWithDynamicFee(1, 5, 1, 2, GasAmount(50000), Recipient, 7, ByteString.empty, Nil),
    Sig
  ).toBytes
  private val type3 = SignedTransaction(
    BlobTransaction(
      1,
      5,
      1,
      2,
      GasAmount(50000),
      Recipient,
      7,
      ByteString.empty,
      Nil,
      1,
      List(BlobVersionedHash(Hash32))
    ),
    Sig
  ).toBytes
  private val type4 = SignedTransaction(
    SetCodeTransaction(
      1,
      5,
      1,
      2,
      GasAmount(50000),
      Recipient,
      7,
      ByteString.empty,
      Nil,
      List(SetCodeAuthorization(1, Address(ByteString(Array.fill[Byte](20)(0x22.toByte))), 0, 1, 1, 1))
    ),
    Sig
  ).toBytes

  /** (label, canonical bytes, index of each named field in the payload list) */
  private val kinds: List[(String, Array[Byte], Map[String, Int])] = List(
    ("legacy", legacy, Map("nonce" -> 0, "gasPrice" -> 1, "gasLimit" -> 2, "value" -> 4, "v" -> 6, "r" -> 7, "s" -> 8)),
    (
      "type 1",
      type1,
      Map("chainId" -> 0, "nonce" -> 1, "gasPrice" -> 2, "gasLimit" -> 3, "value" -> 5, "v" -> 8, "r" -> 9, "s" -> 10)
    ),
    (
      "type 2",
      type2,
      Map(
        "chainId" -> 0,
        "nonce" -> 1,
        "maxPriorityFeePerGas" -> 2,
        "maxFeePerGas" -> 3,
        "gasLimit" -> 4,
        "value" -> 6,
        "v" -> 9,
        "r" -> 10,
        "s" -> 11
      )
    ),
    (
      "type 3",
      type3,
      Map(
        "chainId" -> 0,
        "nonce" -> 1,
        "maxPriorityFeePerGas" -> 2,
        "maxFeePerGas" -> 3,
        "gasLimit" -> 4,
        "value" -> 6,
        "maxFeePerBlobGas" -> 9,
        "v" -> 11,
        "r" -> 12,
        "s" -> 13
      )
    ),
    (
      "type 4",
      type4,
      Map(
        "chainId" -> 0,
        "nonce" -> 1,
        "maxPriorityFeePerGas" -> 2,
        "maxFeePerGas" -> 3,
        "gasLimit" -> 4,
        "value" -> 6,
        "v" -> 10,
        "r" -> 11,
        "s" -> 12
      )
    )
  )

  private def isTyped(canonical: Array[Byte]): Boolean = (canonical.head & 0xff) < 0x80

  private def fields(canonical: Array[Byte]): RLPList =
    rawDecode(if isTyped(canonical) then canonical.tail else canonical).asInstanceOf[RLPList]

  /** `canonical` with payload item `index` replaced. */
  private def edit(canonical: Array[Byte], index: Int, item: RLPEncodeable): Array[Byte] =
    val body = rlp.encode(RLPList(fields(canonical).items.updated(index, item)*))
    if isTyped(canonical) then canonical.head +: body else body

  private def valueAt(canonical: Array[Byte], index: Int): Array[Byte] =
    fields(canonical).items(index).asInstanceOf[RLPValue].bytes

  /** 1 followed by n zero bytes: the first value that needs n + 1 bytes. */
  private def wide(n: Int): RLPValue = RLPValue(1.toByte +: Array.fill[Byte](n)(0))

  private def decode(bytes: Array[Byte]): SignedTransaction = bytes.toSignedTransaction

  private def refused(label: String, bytes: Array[Byte], text: String): Unit =
    withClue(s"$label: ") {
      val error = the[RLPException] thrownBy decode(bytes)
      error.getMessage should include(text)
    }

  "a transaction" should "decode from its canonical encoding and re-encode to the same bytes, for every type" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, canonical, _) <- kinds do
      withClue(s"$label: ") {
        val stx = decode(canonical)
        stx.toBytes.toSeq shouldBe canonical.toSeq
        stx.tx.nonce shouldBe 5
      }
  }

  it should "refuse every integer field written with a leading zero byte (ErrCanonInt)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for
      (label, canonical, named) <- kinds
      (field, index) <- named
    do
      val padded = RLPValue(0.toByte +: valueAt(canonical, index))
      refused(s"$label $field", edit(canonical, index, padded), s"transaction $field: non-canonical integer")
  }

  it should "refuse zero written as the single byte 00 instead of 80 (ErrCanonInt)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, canonical, named) <- kinds do
      refused(s"$label nonce", edit(canonical, named("nonce"), RLPValue(Array(0.toByte))), "transaction nonce")
      refused(s"$label value", edit(canonical, named("value"), RLPValue(Array(0.toByte))), "transaction value")
  }

  it should "refuse a nonce or gas limit wider than uint64 on every type" taggedAs (UnitTest, NetworkTest) in {
    for
      (label, canonical, named) <- kinds
      field <- List("nonce", "gasLimit")
    do refused(s"$label $field", edit(canonical, named(field), wide(8)), s"transaction $field: integer of 9 bytes")
  }

  it should "refuse a uint256 field wider than 32 bytes on blob and set-code transactions" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for
      (label, canonical, named) <- kinds.filter(k => k._1 == "type 3" || k._1 == "type 4")
      (field, index) <- named if field != "nonce" && field != "gasLimit"
    do refused(s"$label $field", edit(canonical, index, wide(32)), s"transaction $field: integer of 33 bytes")
  }

  it should "decode a big.Int field wider than 32 bytes on legacy, type 1 and type 2 transactions, as go-ethereum does" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, canonical, named) <- kinds.filter(k => Set("legacy", "type 1", "type 2")(k._1)) do
      withClue(s"$label: ") {
        decode(edit(canonical, named("value"), wide(32))).tx.value shouldBe BigInt(1) << 256
      }
  }

  it should "refuse a blob versioned hash that is not 32 bytes" taggedAs (UnitTest, NetworkTest) in {
    for hash <- List(Hash32.toArray.tail, Hash32.toArray :+ 0.toByte) do
      refused(s"${hash.length}-byte hash", edit(type3, 10, RLPList(RLPValue(hash))), "blob versioned hash")
  }

  // the payload of `canonical` with field `index` (a one-byte value below 0x80) written as a one-byte string
  private def longByte(canonical: Array[Byte], index: Int): Array[Byte] =
    val items = fields(canonical).items
    val value = items(index).asInstanceOf[RLPValue].bytes
    value.length shouldBe 1
    (value(0) & 0xff) should be < 0x80
    val payload = items.zipWithIndex.flatMap { case (item, i) =>
      if i == index then Array(0x81.toByte, value(0)).toSeq else rlp.encode(item).toSeq
    }.toArray
    val body = listHeader(payload.length) ++ payload
    if isTyped(canonical) then canonical.head +: body else body

  private def listHeader(length: Int): Array[Byte] =
    if length < 56 then Array((0xc0 + length).toByte)
    else
      val len = BigInt(length).toByteArray.dropWhile(_ == 0)
      (0xf7 + len.length).toByte +: len

  it should "refuse a byte below 0x80 written as a one-byte string (ErrCanonSize)" taggedAs (UnitTest, NetworkTest) in {
    for (label, canonical, named) <- kinds do
      val field = if isTyped(canonical) then "chainId" else "nonce"
      val bytes = longByte(canonical, named(field))
      withClue(s"$label $field: ") {
        (the[RLPException] thrownBy decode(bytes)).getMessage should include("non-canonical size")
      }
  }

  it should "refuse bytes after the transaction or after a typed payload (rlp.DecodeBytes)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, canonical, _) <- kinds do
      refused(label, canonical :+ 0x00.toByte, "more than one value")
      refused(s"$label, two copies", canonical ++ canonical, "more than one value")
  }

  "eth_sendRawTransaction's decoder" should "refuse the same encodings" taggedAs (UnitTest, NetworkTest) in {
    for (label, canonical, named) <- kinds do
      withClue(s"$label: ") {
        noException should be thrownBy canonical.toSignedTransactionWithSidecar
        an[RLPException] should be thrownBy (canonical :+ 0x00.toByte).toSignedTransactionWithSidecar
        an[RLPException] should be thrownBy
          edit(
            canonical,
            named("nonce"),
            RLPValue(0.toByte +: valueAt(canonical, named("nonce")))
          ).toSignedTransactionWithSidecar
      }
  }

  // ── messages: a transaction that does not decode refuses the whole message ──

  private val header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header

  /** Messages carrying `tx` as an item of their transaction list. The item is written verbatim, so a legacy item can
    * carry encodings the encoder would never write.
    */
  private def messages(tx: Array[Byte]): List[(String, Int, Array[Byte])] =
    val item: Array[Byte] = if isTyped(tx) then rlp.encode(RLPValue(tx)) else tx
    def list(payload: Array[Byte]): Array[Byte] = listHeader(payload.length) ++ payload
    val txList = list(item)
    List(
      ("Transactions", Codes.SignedTransactionsCode, txList),
      ("PooledTransactions", Codes.PooledTransactionsCode, list(Array(7.toByte) ++ txList)),
      ("BlockBodies", Codes.BlockBodiesCode, list(Array(7.toByte) ++ list(list(txList ++ Array(0xc0.toByte))))),
      (
        "NewBlock",
        Codes.NewBlockCode,
        list(list(rlp.encode(header.toRLPEncodable) ++ txList ++ Array(0xc0.toByte)) ++ Array(1.toByte))
      )
    )

  private val nonCanonical: List[(String, Array[Byte])] = List(
    "type 2 nonce 00 05" -> edit(type2, 1, RLPValue(Array(0.toByte, 5.toByte))),
    "type 2 chainId 81 01" -> longByte(type2, 0),
    "type 2 trailing byte" -> (type2 :+ 0.toByte),
    "legacy gasLimit 00 c3 50" -> edit(legacy, 2, RLPValue(0.toByte +: valueAt(legacy, 2))),
    "legacy nonce 81 05" -> longByte(legacy, 0)
  )

  for capability <- List(Capability.ETH68, Capability.ETH69) do
    s"the $capability message decoder" should "accept each message carrying a canonical transaction" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      val decoder = EthereumMessageDecoder.ethMessageDecoder(capability)
      for
        tx <- List(legacy, type2)
        (label, code, bytes) <- messages(tx)
        if capability == Capability.ETH68 || label != "NewBlock"
      do withClue(s"$label: ")(decoder.fromBytes(code, bytes).isRight shouldBe true)
    }

    it should "refuse each message carrying a non-canonical transaction as malformed" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      val decoder = EthereumMessageDecoder.ethMessageDecoder(capability)
      for
        (txLabel, tx) <- nonCanonical
        (label, code, bytes) <- messages(tx)
        if capability == Capability.ETH68 || label != "NewBlock"
      do
        withClue(s"$txLabel in $label: ") {
          decoder.fromBytes(code, bytes) match
            case Left(_: MalformedMessageError) => succeed
            case other                          => fail(s"expected MalformedMessageError, got $other")
        }
    }

  "an empty transaction input" should "be refused with an RLPException by toSignedTransaction (B-1155)" taggedAs (
    UnitTest,
    NetworkTest
  ) in (refused("empty", Array.emptyByteArray, "data is too short"))

  it should "be refused with an RLPException by toSignedTransactionWithSidecar (B-1155)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val error = the[RLPException] thrownBy Array.emptyByteArray.toSignedTransactionWithSidecar
    error.getMessage should include("data is too short")
  }

  "a one-byte transaction input" should "be refused by both decoders without indexing past its end (B-1155)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for byte <- List(0x01, 0x02, 0x03, 0x04, 0x06, 0x7f, 0x80, 0xc0) do
      val input = Array(byte.toByte)
      // a refusal of either decoder, and not an IndexOutOfBoundsException (itself a RuntimeException)
      for (name, decoded) <- List(
          "plain" -> (() => input.toSignedTransaction),
          "with sidecar" -> (() => input.toSignedTransactionWithSidecar)
        )
      do
        withClue(f"0x$byte%02x $name: ") {
          val error = the[RuntimeException] thrownBy decoded()
          error should not be an[IndexOutOfBoundsException]
        }
  }

  "the canonical encodings" should "be byte-for-byte what the encoder wrote before (golden)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    Hex.toHexString(legacy) shouldBe
      "df" + "05" + "03" + "82c350" + "94" + "33" * 20 + "07" + "80" + "1b" + "01" + "02"
    Hex.toHexString(type2) shouldBe
      "02" + "e2" + "01" + "05" + "01" + "02" + "82c350" + "94" + "33" * 20 + "07" + "80" + "c0" + "1b" + "01" + "02"
  }
