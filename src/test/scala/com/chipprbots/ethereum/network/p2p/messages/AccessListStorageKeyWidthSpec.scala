package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.*
import com.chipprbots.ethereum.network.p2p.EthereumMessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder.MalformedMessageError
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

/** Access-list storage keys decode as exactly 32 bytes, as go-ethereum decodes them into `common.Hash` (rlp
  * decodeByteArray rejects a shorter or longer string) and Besu reads them with `readBytes32`. A transaction carrying a
  * key of any other width fails to decode, and so does every p2p message that carries it.
  */
class AccessListStorageKeyWidthSpec extends AnyFlatSpec with Matchers:

  import ETHPackets.SignedTransactions.*

  private val Target = Address(ByteString(Array.fill[Byte](20)(0x22.toByte)))
  private val Slot = BigInt(0x2a)
  private val Slot32: Array[Byte] = Array.fill[Byte](31)(0) :+ 0x2a.toByte
  private val Sig = ECDSASignature(BigInt(1), BigInt(2), BigInt(27))
  private val Al = List(AccessListItem(Target, List(StorageKey(Slot))))

  private def item(keyBytes: Array[Byte]): RLPList =
    RLPList(RLPValue(Target.bytes.toArray), RLPList(RLPValue(keyBytes)))

  private def decodeItem(enc: RLPEncodeable): AccessListItem = ETHPackets.accessListItemCodec.decode(enc)

  // ── codec rows ────────────────────────────────────────────────────────────

  "the access-list item decoder" should "accept a key of exactly 32 bytes, leading zeros included" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    decodeItem(item(Slot32)) shouldBe AccessListItem(Target, List(StorageKey(Slot)))
    val allOnes = Array.fill[Byte](32)(0xff.toByte)
    decodeItem(item(allOnes)).storageKeys shouldBe List(StorageKey(BigInt(1, allOnes)))
  }

  it should "reject every other width and a nested list" taggedAs (UnitTest, NetworkTest) in {
    val rows: List[(String, RLPEncodeable)] = List(
      "0 bytes" -> item(Array.emptyByteArray),
      "1 byte" -> item(Array(0x2a.toByte)),
      "31 bytes" -> item(Slot32.tail),
      "33 bytes, 0x00 lead" -> item(0.toByte +: Slot32),
      "33 bytes, 0x01 lead" -> item(1.toByte +: Slot32),
      "a list" -> RLPList(RLPValue(Target.bytes.toArray), RLPList(RLPList(RLPValue(Slot32))))
    )
    for (label, enc) <- rows do withClue(s"$label: ")(an[RLPException] should be thrownBy decodeItem(enc))
  }

  it should "accept an address of exactly 20 bytes and reject every other width and a list" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    def withAddress(addr: RLPEncodeable) = RLPList(addr, RLPList(RLPValue(Slot32)))
    decodeItem(withAddress(RLPValue(Target.bytes.toArray))).address shouldBe Target
    val addr = Target.bytes.toArray
    val rows: List[(String, RLPEncodeable)] = List(
      "0 bytes" -> withAddress(RLPValue(Array.emptyByteArray)),
      "19 bytes" -> withAddress(RLPValue(addr.tail)),
      "21 bytes, 0x00 lead" -> withAddress(RLPValue(0.toByte +: addr)),
      "21 bytes, 0x01 lead" -> withAddress(RLPValue(1.toByte +: addr)),
      "a list" -> withAddress(RLPList(RLPValue(addr)))
    )
    for (label, enc) <- rows do
      withClue(s"$label: ") {
        val e = the[RLPException] thrownBy decodeItem(enc)
        e.getMessage should include("access list address")
      }
  }

  it should "accept only a tuple of exactly an address and a list of keys" taggedAs (UnitTest, NetworkTest) in {
    val addr = RLPValue(Target.bytes.toArray)
    decodeItem(RLPList(addr, RLPList())) shouldBe AccessListItem(Target, Nil)
    val rows: List[(String, RLPEncodeable)] = List(
      "empty tuple" -> RLPList(),
      "1 item" -> RLPList(addr),
      "3 items" -> RLPList(addr, RLPList(RLPValue(Slot32)), RLPList()),
      "a string where the key list belongs" -> RLPList(addr, RLPValue(Slot32)),
      "a string where the tuple belongs" -> addr
    )
    for (label, enc) <- rows do
      withClue(s"$label: ") {
        (the[RLPException] thrownBy decodeItem(enc)).getMessage should include("access list tuple")
      }
  }

  it should "encode a valid key byte-identically to the 32-byte string it decodes from" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val wire = rlp.encode(item(Slot32))
    Hex.toHexString(rlp.encode(ETHPackets.accessListItemCodec.encode(decodeItem(rawDecode(wire))))) shouldBe
      Hex.toHexString(wire)
    Hex.toHexString(wire) shouldBe "f7" + "94" + "22" * 20 + "e1" + "a0" + "00" * 31 + "2a"
  }

  // ── transaction rows: every type that carries an access list ──────────────

  private val Recipient = Some(Address(ByteString(Array.fill[Byte](20)(0x33.toByte))))

  private val txs: List[(String, Transaction, Int)] = List(
    ("type 1", TransactionWithAccessList(61, 0, GasPrice(1), GasAmount(50000), Recipient, 0, ByteString.empty, Al), 7),
    ("type 2", TransactionWithDynamicFee(1, 0, 1, 2, GasAmount(50000), Recipient, 0, ByteString.empty, Al), 8),
    (
      "type 3",
      BlobTransaction(
        1,
        0,
        1,
        2,
        GasAmount(50000),
        Recipient,
        0,
        ByteString.empty,
        Al,
        1,
        List(BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))
      ),
      8
    ),
    (
      "type 4",
      SetCodeTransaction(
        1,
        0,
        1,
        2,
        GasAmount(50000),
        Recipient,
        0,
        ByteString.empty,
        Al,
        List(SetCodeAuthorization(1, Target, 0, 0, 1, 1))
      ),
      8
    )
  )

  /** The canonical typed-tx bytes with the first storage key's string replaced by `key`. The encoder always writes 32
    * bytes, so the other widths are built by editing the RLP.
    */
  private def withKey(canonical: Array[Byte], accessListIndex: Int, key: Array[Byte]): Array[Byte] =
    val body = rawDecode(canonical.tail).asInstanceOf[RLPList]
    val replaced = RLPList(body.items.updated(accessListIndex, RLPList(item(key)))*)
    canonical.head +: rlp.encode(replaced)

  "a typed transaction" should "decode with a 32-byte key and fail with a 33-byte one" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, tx, alIndex) <- txs do
      withClue(s"$label: ") {
        val canonical = SignedTransaction(tx, Sig).toBytes
        // the surgery helper reproduces the canonical bytes when given the canonical key
        withKey(canonical, alIndex, Slot32).toSeq shouldBe canonical.toSeq
        val decoded = canonical.toSignedTransaction
        Transaction.accessList(decoded.tx) shouldBe Al
        decoded.toBytes.toSeq shouldBe canonical.toSeq

        for key <- List(Slot32.tail, 0.toByte +: Slot32, 1.toByte +: Slot32) do
          withClue(s"${key.length}-byte key: ") {
            an[RLPException] should be thrownBy withKey(canonical, alIndex, key).toSignedTransaction
            an[RLPException] should be thrownBy withKey(canonical, alIndex, key).toSignedTransactionWithSidecar
          }
      }
  }

  it should "fail to decode when its access list holds an empty tuple" taggedAs (UnitTest, NetworkTest) in {
    for (label, tx, alIndex) <- txs do
      withClue(s"$label: ") {
        val canonical = SignedTransaction(tx, Sig).toBytes
        val body = rawDecode(canonical.tail).asInstanceOf[RLPList]
        val emptyTuple = canonical.head +: rlp.encode(RLPList(body.items.updated(alIndex, RLPList(RLPList()))*))
        an[RLPException] should be thrownBy emptyTuple.toSignedTransaction
      }
  }

  // ── `to` rows: go-ethereum's *common.Address `rlp:"nil"` (types 0-2) and common.Address (types 3-4) ─────────

  private def withTo(canonical: Array[Byte], typed: Boolean, toIndex: Int, to: Array[Byte]): Array[Byte] =
    val body = rawDecode(if typed then canonical.tail else canonical).asInstanceOf[RLPList]
    val encoded = rlp.encode(RLPList(body.items.updated(toIndex, RLPValue(to))*))
    if typed then canonical.head +: encoded else encoded

  "the to field" should "be exactly 20 bytes, and empty (a creation) only for types 0, 1 and 2" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val legacy = LegacyTransaction(0, GasPrice(1), GasAmount(50000), Recipient, 0, ByteString.empty)
    // (label, tx, typed, index of `to`, may the empty string create)
    val rows: List[(String, Transaction, Boolean, Int, Boolean)] =
      ("type 0", legacy, false, 3, true) :: txs.map { case (label, tx, _) =>
        val toIndex = if label == "type 1" then 4 else 5
        (label, tx, true, toIndex, label == "type 1" || label == "type 2")
      }
    val to20 = Recipient.get.bytes.toArray
    for (label, tx, typed, toIndex, creationAllowed) <- rows do
      withClue(s"$label: ") {
        val canonical = SignedTransaction(tx, Sig).toBytes
        withTo(canonical, typed, toIndex, to20).toSeq shouldBe canonical.toSeq
        canonical.toSignedTransaction.tx.receivingAddress shouldBe Recipient

        val empty = withTo(canonical, typed, toIndex, Array.emptyByteArray)
        if creationAllowed then empty.toSignedTransaction.tx.receivingAddress shouldBe None
        else
          withClue("empty: ") {
            (the[RLPException] thrownBy empty.toSignedTransaction).getMessage should include("transaction to")
          }

        for to <- List(to20.tail, 0.toByte +: to20, 1.toByte +: to20) do
          withClue(s"${to.length} bytes: ") {
            val e = the[RLPException] thrownBy withTo(canonical, typed, toIndex, to).toSignedTransaction
            e.getMessage should include("transaction to")
          }
      }
  }

  // ── message rows: a decode failure refuses the whole message ──────────────

  private val decoder = EthereumMessageDecoder.ethMessageDecoder(Capability.ETH68)
  private val type1Canonical = SignedTransaction(txs.head._2, Sig).toBytes
  private val type1Long = withKey(type1Canonical, 7, 1.toByte +: Slot32)
  private val header = Fixtures.Blocks.ValidBlock.header

  private def messages(tx: Array[Byte]): List[(String, Int, Array[Byte])] = List(
    ("Transactions", Codes.SignedTransactionsCode, rlp.encode(RLPList(RLPValue(tx)))),
    (
      "PooledTransactions",
      Codes.PooledTransactionsCode,
      rlp.encode(RLPList(RLPValue(Array(7.toByte)), RLPList(RLPValue(tx))))
    ),
    (
      "BlockBodies",
      Codes.BlockBodiesCode,
      rlp.encode(RLPList(RLPValue(Array(7.toByte)), RLPList(RLPList(RLPList(RLPValue(tx)), RLPList()))))
    ),
    (
      "NewBlock",
      Codes.NewBlockCode,
      rlp.encode(RLPList(RLPList(header.toRLPEncodable, RLPList(RLPValue(tx)), RLPList()), RLPValue(Array(1.toByte))))
    )
  )

  "the ETH/68 message decoder" should "accept each message carrying the canonical transaction" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (label, code, bytes) <- messages(type1Canonical) do
      withClue(s"$label: ")(decoder.fromBytes(code, bytes).isRight shouldBe true)
  }

  it should "refuse each message carrying the 33-byte key as malformed" taggedAs (UnitTest, NetworkTest) in {
    for (label, code, bytes) <- messages(type1Long) do
      withClue(s"$label: ") {
        decoder.fromBytes(code, bytes) match
          case Left(MalformedMessageError(msg, _)) => msg should include("access list storage key")
          case other                               => fail(s"expected MalformedMessageError, got $other")
      }
  }
