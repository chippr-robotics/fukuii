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

/** EIP-7702 authorization tuples decode with go-ethereum's field types (core/types/tx_setcode.go
  * `SetCodeAuthorization`): a list of exactly six items, `Address common.Address` (exactly 20 bytes), `ChainID`, `R`
  * and `S` as `uint256.Int`, `Nonce uint64` and `V uint8`. A tuple outside these bounds makes the whole transaction
  * undecodable (EIP-7702: "the transaction is also considered invalid when any field in an authorization tuple cannot
  * fit within the following bounds").
  */
class SetCodeAuthorizationWidthSpec extends AnyFlatSpec with Matchers:

  import ETHPackets.SignedTransactions.*

  private val Delegate = Address(ByteString(Array.fill[Byte](20)(0x22.toByte)))
  private val DelegateBytes = Delegate.bytes.toArray
  private val Sig = ECDSASignature(BigInt(1), BigInt(2), BigInt(27))

  private def int(i: Int): RLPValue = RLPValue(if i == 0 then Array.emptyByteArray else Array(i.toByte))

  /** [chainId=1, address, nonce=0, v=1, r=1, s=1], with any slot replaceable. */
  private def tuple(
      chainId: RLPEncodeable = int(1),
      address: RLPEncodeable = RLPValue(DelegateBytes),
      nonce: RLPEncodeable = int(0),
      v: RLPEncodeable = int(1),
      r: RLPEncodeable = int(1),
      s: RLPEncodeable = int(1)
  ): RLPList = RLPList(chainId, address, nonce, v, r, s)

  private def decodeAuth(enc: RLPEncodeable): SetCodeAuthorization = ETHPackets.setCodeAuthorizationCodec.decode(enc)

  private def rejects(label: String, enc: RLPEncodeable, subject: String): Unit =
    withClue(s"$label: ") {
      (the[RLPException] thrownBy decodeAuth(enc)).getMessage should include(subject)
    }

  // ── tuple shape ───────────────────────────────────────────────────────────

  "the authorization decoder" should "accept a tuple of exactly six items" taggedAs (UnitTest, NetworkTest) in {
    decodeAuth(tuple()) shouldBe SetCodeAuthorization(1, Delegate, 0, 1, 1, 1)
  }

  it should "reject a tuple of any other length and a string where the tuple belongs" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val six = tuple().items
    val rows: List[(String, RLPEncodeable)] = List(
      "empty list" -> RLPList(),
      "5 items" -> RLPList(six.init*),
      "7 items" -> RLPList((six :+ int(1))*),
      "a string" -> RLPValue(DelegateBytes)
    )
    for (label, enc) <- rows do rejects(label, enc, "authorization tuple")
  }

  // ── address ───────────────────────────────────────────────────────────────

  it should "accept an address of exactly 20 bytes, leading zeros included" taggedAs (UnitTest, NetworkTest) in {
    val leadingZero = Array.fill[Byte](19)(0) :+ 0x05.toByte
    decodeAuth(tuple(address = RLPValue(leadingZero))).address shouldBe Address(ByteString(leadingZero))
  }

  it should "reject an address of 0, 19 or 21 bytes and a list" taggedAs (UnitTest, NetworkTest) in {
    val rows: List[(String, RLPEncodeable)] = List(
      "0 bytes" -> tuple(address = RLPValue(Array.emptyByteArray)),
      "19 bytes" -> tuple(address = RLPValue(DelegateBytes.tail)),
      "21 bytes, 0x00 lead" -> tuple(address = RLPValue(0.toByte +: DelegateBytes)),
      "21 bytes, 0x01 lead" -> tuple(address = RLPValue(1.toByte +: DelegateBytes)),
      "a list" -> tuple(address = RLPList(RLPValue(DelegateBytes)))
    )
    for (label, enc) <- rows do rejects(label, enc, "authorization address")
  }

  // ── integers: chainId, r, s are uint256; nonce is uint64; yParity is uint8 ─────────────────────────────────────

  private val ff = 0xff.toByte
  private def ones(n: Int): RLPValue = RLPValue(Array.fill[Byte](n)(ff))

  /** 1 followed by n zero bytes: 2^(8n), the first value that needs n + 1 bytes. */
  private def pow(n: Int): RLPValue = RLPValue(1.toByte +: Array.fill[Byte](n)(0))

  /** (field, its widest accepted width in bytes, the tuple with that field replaced) */
  private val intFields: List[(String, Int, RLPEncodeable => RLPList)] = List(
    ("chainId", 32, x => tuple(chainId = x)),
    ("nonce", 8, x => tuple(nonce = x)),
    ("yParity", 1, x => tuple(v = x)),
    ("r", 32, x => tuple(r = x)),
    ("s", 32, x => tuple(s = x))
  )

  private def fieldOf(field: String, a: SetCodeAuthorization): BigInt = field match
    case "chainId" => a.chainId
    case "nonce"   => a.nonce
    case "yParity" => a.v
    case "r"       => a.r
    case "s"       => a.s

  it should "accept each integer at its widest value and zero as the empty string" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (field, max, set) <- intFields do
      withClue(s"$field: ") {
        fieldOf(field, decodeAuth(set(ones(max)))) shouldBe BigInt(2).pow(8 * max) - 1
        fieldOf(field, decodeAuth(set(RLPValue(Array.emptyByteArray)))) shouldBe 0
        fieldOf(field, decodeAuth(set(int(0x7f)))) shouldBe 0x7f
        fieldOf(field, decodeAuth(set(RLPValue(Array(0x80.toByte))))) shouldBe 0x80
      }
  }

  it should "reject each integer one byte wider than its type (nonce 2^64, yParity 2^8, chainId/r/s 2^256)" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (field, max, set) <- intFields do rejects(s"$field = 2^${8 * max}", set(pow(max)), s"authorization $field")
  }

  it should "reject a leading zero byte (go-ethereum ErrCanonInt), the single byte 0x00 included, and a list" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    for (field, max, set) <- intFields do
      rejects(s"$field = 00", set(RLPValue(Array(0.toByte))), s"authorization $field")
      rejects(s"$field = 00 01", set(RLPValue(Array(0.toByte, 1.toByte))), s"authorization $field")
      rejects(s"$field = 00 || ff * ${max - 1}", set(RLPValue(0.toByte +: Array.fill[Byte](max - 1)(ff))), field)
      rejects(s"$field as a list", set(RLPList(int(1))), s"authorization $field")
  }

  it should "reject the single byte 0x00 read off the wire, where 0x80 is zero" taggedAs (UnitTest, NetworkTest) in {
    val zeroByte = rawDecode(Array(0xc6.toByte, 0x01, 0x80.toByte, 0x00, 0x01, 0x01, 0x01)).asInstanceOf[RLPList]
    // the address slot is filled in so that only the nonce is at fault
    val withAddress = RLPList(zeroByte.items.updated(1, RLPValue(DelegateBytes))*)
    rejects("nonce = 00", withAddress, "authorization nonce")
    decodeAuth(RLPList(withAddress.items.updated(2, rawDecode(Array(0x80.toByte)))*)).nonce shouldBe 0
  }

  // go-ethereum also refuses a single byte below 0x80 written as a one-byte string (`81 05`, rlp ErrCanonSize). The RLP
  // reader returns the same value for `81 05` and `05`, so the tuple decoder cannot see it; that belongs to the RLP
  // reader's canonical-size rule.
  it should "reject a byte below 0x80 written as a one-byte string (ErrCanonSize)" taggedAs (UnitTest, NetworkTest) in {
    // the reader's output for `81 05` is the one for `05`: the evidence that the tuple decoder cannot tell them apart
    rawDecode(Array(0x81.toByte, 0x05)).asInstanceOf[RLPValue].bytes.toSeq shouldBe Seq(0x05.toByte)
    rawDecode(Array(0x05.toByte)).asInstanceOf[RLPValue].bytes.toSeq shouldBe Seq(0x05.toByte)
    pending
    rejects("nonce = 81 05", RLPList(tuple().items.updated(2, rawDecode(Array(0x81.toByte, 0x05)))*), "nonce")
  }

  // ── encoding is unchanged ─────────────────────────────────────────────────

  private val Recipient = Some(Address(ByteString(Array.fill[Byte](20)(0x33.toByte))))

  private def setCodeTx(auths: List[SetCodeAuthorization]): SetCodeTransaction =
    SetCodeTransaction(1, 0, 1, 2, GasAmount(50000), Recipient, 0, ByteString.empty, Nil, auths)

  private val Golden: String =
    "04" + "f83e" + "01" + "80" + "01" + "02" + "82c350" + "94" + "33" * 20 + "80" + "80" + "c0" +
      "db" + "da" + "01" + "94" + "22" * 20 + "80" + "01" + "01" + "01" + "1b" + "01" + "02"

  "a set-code transaction" should "encode to the same bytes as before, and decode and re-encode to them" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val stx = SignedTransaction(setCodeTx(List(SetCodeAuthorization(1, Delegate, 0, 1, 1, 1))), Sig)
    Hex.toHexString(stx.toBytes) shouldBe Golden
    val decoded = Hex.decode(Golden).toSignedTransaction
    decoded shouldBe stx
    Hex.toHexString(decoded.toBytes) shouldBe Golden
  }

  it should "round-trip a tuple holding every field at its widest value byte for byte" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val max256 = BigInt(2).pow(256) - 1
    val widest = SetCodeAuthorization(max256, Delegate, BigInt(2).pow(64) - 1, 0xff, max256, max256)
    val bytes = SignedTransaction(setCodeTx(List(widest, SetCodeAuthorization(0, Delegate, 0, 0, 0, 0))), Sig).toBytes
    val decoded = bytes.toSignedTransaction
    decoded.tx.asInstanceOf[SetCodeTransaction].authorizationList.head shouldBe widest
    decoded.toBytes.toSeq shouldBe bytes.toSeq
  }

  /** The canonical type-4 bytes with the first authorization tuple replaced. */
  private def withTuple(canonical: Array[Byte], t: RLPEncodeable): Array[Byte] =
    val body = rawDecode(canonical.tail).asInstanceOf[RLPList]
    canonical.head +: rlp.encode(RLPList(body.items.updated(9, RLPList(t))*))

  private val canonical = Hex.decode(Golden)

  /** (label, a tuple out of bounds, the subject its error names) */
  private val badTuples: List[(String, RLPEncodeable, String)] = List(
    ("19-byte address", tuple(address = RLPValue(DelegateBytes.tail)), "authorization address"),
    ("21-byte address", tuple(address = RLPValue(0.toByte +: DelegateBytes)), "authorization address"),
    ("9-byte nonce", tuple(nonce = pow(8)), "authorization nonce"),
    ("2-byte yParity", tuple(v = pow(1)), "authorization yParity"),
    ("33-byte chainId", tuple(chainId = pow(32)), "authorization chainId"),
    ("33-byte r", tuple(r = pow(32)), "authorization r"),
    ("33-byte s", tuple(s = pow(32)), "authorization s"),
    ("leading-zero nonce", tuple(nonce = RLPValue(Array(0.toByte, 1.toByte))), "authorization nonce"),
    ("5 items", RLPList(tuple().items.init*), "authorization tuple"),
    ("7 items", RLPList((tuple().items :+ int(1))*), "authorization tuple"),
    ("a string for the tuple", RLPValue(DelegateBytes), "authorization tuple")
  )

  it should "fail to decode, whole, when one authorization tuple is out of bounds" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    withTuple(canonical, tuple()).toSeq shouldBe canonical.toSeq
    for (label, bad, subject) <- badTuples do
      withClue(s"$label: ") {
        val bytes = withTuple(canonical, bad)
        (the[RLPException] thrownBy bytes.toSignedTransaction).getMessage should include(subject)
        (the[RLPException] thrownBy bytes.toSignedTransactionWithSidecar).getMessage should include(subject)
      }
  }

  // ── messages: a decode failure refuses the whole message ──────────────────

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

  for (capability, carriers) <- List(
      Capability.ETH68 -> Set("Transactions", "PooledTransactions", "BlockBodies", "NewBlock"),
      Capability.ETH69 -> Set("Transactions", "PooledTransactions", "BlockBodies")
    )
  do
    s"the $capability message decoder" should "accept the canonical set-code tx and refuse every bad tuple" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      val decoder = EthereumMessageDecoder.ethMessageDecoder(capability)
      for (label, code, bytes) <- messages(canonical) if carriers(label) do
        withClue(s"$label: ")(decoder.fromBytes(code, bytes).isRight shouldBe true)
      for
        (tupleLabel, bad, subject) <- badTuples
        (label, code, bytes) <- messages(withTuple(canonical, bad))
        if carriers(label)
      do
        withClue(s"$label, $tupleLabel: ") {
          decoder.fromBytes(code, bytes) match
            case Left(MalformedMessageError(msg, _)) => msg should include(subject)
            case other                               => fail(s"expected MalformedMessageError, got $other")
        }
    }
