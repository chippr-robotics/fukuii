package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPException
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** EIP-8141 type 0x06 against execution-specs' transaction hash vectors at tests-hegota-devnet@v1.0.0
  * (`src/test/resources/eip8141/hegota-devnet-v1.0.0/`, provenance in its SOURCE.md): decode, byte-exact re-encode,
  * signing preimage, both signature hashes (SHAKE256 read to 40 bytes, and its 32-byte prefix) and resolved claims,
  * through the domain codec and through the wire codec. Then the negative shapes: a decoder that accepts two encodings
  * of one transaction gives two hashes for it (watchword rule 3). Then the claim encoding `k||m||key||msg`: its bounds,
  * its resolution, its pricing and its place in the signature hash.
  */
class FrameTransactionSpec extends AnyFlatSpec with Matchers:

  private given BlockchainConfig = Config.blockchains.blockchainConfig

  private val (vectors: List[JValue], invalidVectors: List[JValue]) =
    val src = Source.fromResource("eip8141/hegota-devnet-v1.0.0/tx-hash-vectors.json")
    try parse(src.mkString).children.partition(v => (v \ "validTransaction") != JBool(false))
    finally src.close()

  private def hex(s: String): Array[Byte] = Hex.decode(s.stripPrefix("0x"))
  private def str(v: JValue, k: String): String = (v \ k) match
    case JString(s) => s
    case other      => fail(s"$k is not a string: $other")
  private def strs(v: JValue, k: String): List[String] = (v \ k) match
    case JArray(items) => items.collect { case JString(s) => s }
    case other         => fail(s"$k is not an array: $other")

  private def decodeRaw(raw: Array[Byte]): FrameTransaction =
    raw.head shouldBe FrameTransaction.Type
    FrameTransaction.decode(rlp.rawDecodeExact(raw.tail))

  "the EIP-8141 hash vectors" should "be the eleven valid and two invalid ones the pin carries" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    vectors.map(str(_, "name")) shouldBe List(
      "no-proofs",
      "empty-proof",
      "mixed",
      "replace-sighash-proof",
      "replace-explicit-proof",
      "variable-sighash",
      "variable-32-40",
      "variable-40-32",
      "wide-40",
      "literal-40",
      "literal-41"
    )
    invalidVectors.map(str(_, "name")) shouldBe List("mixed-stripped", "elided-flag-set")
  }

  they should "refuse a transaction whose proof frame carries ELIDED_FLAG" taggedAs (UnitTest, ConsensusTest) in {
    invalidVectors.foreach { v =>
      withClue(str(v, "name")) {
        val tx = decodeRaw(hex(str(v, "rawTransaction")))
        FrameTransaction.staticViolation(tx, eip7906 = false).get should include("invalid PROOF flags")
      }
    }
  }

  they should "hash a frame that carries ELIDED_FLAG as it is, not elided again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def named(name: String) = (vectors ++ invalidVectors).find(str(_, "name") == name).get
    def tx(name: String) = decodeRaw(hex(str(named(name), "rawTransaction")))
    val stripped = named("mixed-stripped")
    Hex.toHexString(FrameTransaction.signingPreimage(tx("mixed-stripped"))) shouldBe
      str(stripped, "signingPreimage").stripPrefix("0x")
    FrameTransaction.signatureHash40(tx("mixed-stripped")) shouldBe ByteString(hex(str(stripped, "wideSigHash")))
    // `mixed` with the flag set on its first frame: another transaction, so another hash
    FrameTransaction.transactionHash(tx("elided-flag-set")) should not be FrameTransaction.transactionHash(tx("mixed"))
  }

  // v1.0.0 has no vectors for this hash, which B-1010 replaces. The witness hashes are EIP-8141 @ e20631d9's, whose
  // vectors have these same raw transactions.
  they should "give the identifying hash keccak(0x06 || rlp([sig_hash, witness_hash]))" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq(
      "mixed" -> "ef7e3d8196c47f96bce16b7384851b2f72df40e2ef39c1e3f778bc1e4e3dc9b2",
      "replace-explicit-proof" -> "baffc1e6f31bbe4c1f834a7777eaecaa1b8006fd6618056a95b7b9f2cab43773",
      "literal-41" -> "10ca3eff73ebec87d2394fc58560afeab86dac7a21f5e402ea0a55e5c8a6758f"
    ).foreach { (name, witness) =>
      withClue(name) {
        val v = vectors.find(str(_, "name") == name).get
        val raw = hex(str(v, "rawTransaction"))
        val expected = ByteString(kec256(hex("06f842a0" + str(v, "sigHash").stripPrefix("0x") + "a0" + witness)))
        FrameTransaction.witnessHash(decodeRaw(raw)) shouldBe ByteString(hex(witness))
        FrameTransaction.transactionHash(decodeRaw(raw)) shouldBe expected
        raw.toSignedTransaction.hash.value shouldBe expected
      }
    }
  }

  they should "decode, re-encode byte-exactly and hold valid claims" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    vectors.foreach { v =>
      val name = str(v, "name")
      withClue(name) {
        val raw = hex(str(v, "rawTransaction"))
        val tx = decodeRaw(raw)
        Hex.toHexString(FrameTransaction.encode(tx)) shouldBe Hex.toHexString(raw)
        kec256(raw).toSeq shouldBe hex(str(v, "payloadHash")).toSeq
        FrameTransaction.staticViolation(tx, eip7906 = false) shouldBe None
        // the 32-byte hash is the 40-byte hash's prefix
        str(v, "wideSigHash").take(2 + 64) shouldBe str(v, "sigHash")
      }
    }
  }

  they should "resolve each claim with the vector's 40-byte signature hash as the vector does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val withClaims = vectors.filter(v => (v \ "resolvedClaims") != JNothing)
    withClaims.map(str(_, "name")) shouldBe List("wide-40", "literal-40", "literal-41")
    withClaims.foreach { v =>
      withClue(str(v, "name")) {
        val tx = decodeRaw(hex(str(v, "rawTransaction")))
        val wide = ByteString(hex(str(v, "wideSigHash")))
        tx.frames.filter(_.isProof).map(f => FrameTransaction.resolveClaim(f.data, wide)) shouldBe
          strs(v, "resolvedClaims").map(h => Some(ByteString(hex(h))))
        // and with the 40-byte hash the transaction gives itself (SHAKE256, B-1009)
        val own = FrameTransaction.signatureHash40(tx)
        tx.frames.filter(_.isProof).map(f => FrameTransaction.resolveClaim(f.data, own)) shouldBe
          strs(v, "resolvedClaims").map(h => Some(ByteString(hex(h))))
      }
    }
  }

  they should "give every vector's signing preimage and signature hashes" taggedAs (UnitTest, ConsensusTest) in {
    vectors.foreach { v =>
      withClue(str(v, "name")) {
        val tx = decodeRaw(hex(str(v, "rawTransaction")))
        val preimage = hex(str(v, "signingPreimage"))
        Hex.toHexString(FrameTransaction.signingPreimage(tx)) shouldBe Hex.toHexString(preimage)
        FrameTransaction.signatureHash40(tx) shouldBe ByteString(hex(str(v, "wideSigHash")))
        FrameTransaction.signatureHash(tx) shouldBe ByteString(hex(str(v, "sigHash")))
        // "Its first 32 bytes are not keccak(preimage)."
        FrameTransaction.signatureHash(tx) should not be ByteString(kec256(preimage))
      }
    }
  }

  they should "round-trip through the wire codec as a SignedTransaction with the identifying hash" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    vectors.foreach { v =>
      val raw = hex(str(v, "rawTransaction"))
      val stx = raw.toSignedTransaction
      withClue(str(v, "name")) {
        stx.signature shouldBe TxSignature.FrameProofs
        stx.hash.value shouldBe FrameTransaction.transactionHash(stx.tx.asInstanceOf[FrameTransaction])
        Hex.toHexString(stx.toBytes) shouldBe Hex.toHexString(raw)
        SignedTransaction.getSender(stx).shouldBe(Some(stx.tx.asInstanceOf[FrameTransaction].sender))
      }
    }
  }

  // ── Negative shapes ──

  private val base: FrameTransaction = decodeRaw(hex(str(vectors.head, "rawTransaction")))

  private def mutatePayload(f: Vector[rlp.RLPEncodeable] => Vector[rlp.RLPEncodeable]): rlp.RLPEncodeable =
    RLPList(f(FrameTransaction.payload(base).items.toVector)*)

  "the type-0x06 decoder" should "refuse a non-canonical integer, a short address and a wrong arity" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // chain id with a leading zero byte
    an[RLPException] should be thrownBy FrameTransaction.decode(
      mutatePayload(_.updated(0, RLPValue(Array[Byte](0, 1))))
    )
    // nonce encoded as 0x00 rather than the empty string
    an[RLPException] should be thrownBy FrameTransaction.decode(mutatePayload(_.updated(2, RLPValue(Array[Byte](0)))))
    // a nonce key with a leading zero byte
    an[RLPException] should be thrownBy FrameTransaction.decode(
      mutatePayload(_.updated(1, RLPList(RLPValue(Array[Byte](0, 1)))))
    )
    // nonce_keys as a string rather than a list
    an[RLPException] should be thrownBy FrameTransaction.decode(
      mutatePayload(_.updated(1, RLPValue(Array.emptyByteArray)))
    )
    // a 19-byte sender
    an[RLPException] should be thrownBy FrameTransaction.decode(
      mutatePayload(_.updated(3, RLPValue(Array.fill[Byte](19)(0x11))))
    )
    // an extra trailing field, and a missing one
    an[RLPException] should be thrownBy FrameTransaction.decode(mutatePayload(_ :+ RLPValue(Array.emptyByteArray)))
    an[RLPException] should be thrownBy FrameTransaction.decode(mutatePayload(_.dropRight(1)))
  }

  it should "refuse the six-item payload of earlier devnets, which has no nonce_keys" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val withoutKeys = FrameTransaction.payload(base).items.patch(1, Nil, 1)
    withoutKeys.size shouldBe 6
    an[RLPException] should be thrownBy FrameTransaction.decode(RLPList(withoutKeys*))
  }

  "nonce_keys" should "be empty: a transaction with a key round-trips byte-exactly and is invalid" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    base.nonceKeys shouldBe empty
    val keyed = base.copy(nonceKeys = Vector(BigInt(1), BigInt(7)), nonce = 3)
    val raw = FrameTransaction.encode(keyed)
    rlp.rawDecodeExact(raw.tail).asInstanceOf[RLPList].items.size shouldBe 7
    decodeRaw(raw) shouldBe keyed
    FrameTransaction.signatureHash(keyed) should not be FrameTransaction.signatureHash(base.copy(nonce = 3))
    FrameTransaction.staticViolation(keyed, eip7906 = false) shouldBe Some("nonce keys must be empty")
    // A single zero key is still a key.
    FrameTransaction.staticViolation(base.copy(nonceKeys = Vector(BigInt(0))), eip7906 = false) shouldBe defined
  }

  "the nonce" should "be below 2^64 - 1" taggedAs (UnitTest, ConsensusTest) in {
    FrameTransaction.staticViolation(base.copy(nonce = BigInt(2).pow(64) - 2), eip7906 = false) shouldBe None
    FrameTransaction.staticViolation(base.copy(nonce = BigInt(2).pow(64) - 1), eip7906 = false) shouldBe defined
  }

  "the fee fields" should "each fit 128 bits, and the total gas 32 bits" taggedAs (UnitTest, ConsensusTest) in {
    def violation(t: FrameTransaction) = FrameTransaction.staticViolation(t, eip7906 = false)
    val limit = BigInt(2).pow(128)
    violation(base.copy(maxFee = limit - 1, maxPriorityFeePerGas = limit - 1)) shouldBe None
    violation(base.copy(maxFee = limit)) shouldBe Some("fee out of range")
    violation(base.copy(maxPriorityFeePerGas = limit)) shouldBe Some("fee out of range")
    val f = base.frames.last
    def withStateLimit(n: BigInt) = base.copy(frames = base.frames.init :+ f.copy(stateLimit = n))
    val room = FrameTransaction.TxMaxTotalGasLimit - FrameTransaction.maxGas(withStateLimit(0))
    // the limit is itself encoded, and priced: step down past the bytes a wider limit adds
    val largest = Iterator.iterate(room)(_ - 1).find(n => violation(withStateLimit(n)).isEmpty).get
    FrameTransaction.maxGas(withStateLimit(largest)) should be <= FrameTransaction.TxMaxTotalGasLimit
    violation(withStateLimit(largest + 1)).get should include("exceeds TX_MAX_TOTAL_GAS_LIMIT")
  }

  "the static constraints" should "refuse mode 4 unless EIP-7906 is on, and more than 64 frames" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val assertFrame = base.frames.last.copy(mode = Frame.ModeAssert)
    val withAssert = base.copy(frames = base.frames :+ assertFrame)
    FrameTransaction.staticViolation(withAssert, eip7906 = false) shouldBe defined
    FrameTransaction.staticViolation(withAssert, eip7906 = true) shouldBe None
    val tooMany = base.copy(frames = Vector.fill(FrameTransaction.MaxFrames + 1)(base.frames.last))
    FrameTransaction.staticViolation(tooMany, eip7906 = false) shouldBe defined
  }

  it should "refuse value outside a SENDER frame and a PROOF frame after a non-PROOF frame" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = base.frames.last
    val defaultWithValue = base.copy(frames = Vector(f.copy(mode = Frame.ModeDefault, value = 1)))
    FrameTransaction.staticViolation(defaultWithValue, eip7906 = false) shouldBe defined
    val proof = f.copy(
      mode = Frame.ModeProof,
      flags = 0,
      stateLimit = 0,
      value = 0,
      data = FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](32)(1)), ByteString(new Array[Byte](32)))
    )
    FrameTransaction.staticViolation(base.copy(frames = Vector(proof, f)), eip7906 = false) shouldBe None
    val lateProof = base.copy(frames = Vector(f.copy(mode = Frame.ModeDefault, value = 0), proof))
    FrameTransaction.staticViolation(lateProof, eip7906 = false) shouldBe defined
  }

  it should "refuse any flag on a PROOF frame: PROOF_COMMIT_FLAG (0x8) is gone at 2a8d5a46" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val proof = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.Secp256k1Verifier),
      3100,
      0,
      0,
      FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](32)(1)), ByteString(Array.fill[Byte](32)(2))) ++
        ByteString(new Array[Byte](65))
    )
    val withProof = base.copy(frames = proof +: base.frames)
    FrameTransaction.staticViolation(withProof, eip7906 = false) shouldBe None
    for flags <- Seq(0x1L, 0x2L, 0x4L, 0x8L) do
      withClue(flags)(
        FrameTransaction
          .staticViolation(withProof.copy(frames = proof.copy(flags = flags) +: base.frames), eip7906 = false)
          .get should include("invalid PROOF flags")
      )
    // The signature hash elides every proof to its length: replacing the proof keeps it.
    val other = proof.copy(data = proof.data.take(66) ++ ByteString(Array.fill[Byte](65)(9)))
    FrameTransaction.signatureHash(withProof.copy(frames = other +: base.frames)) shouldBe
      FrameTransaction.signatureHash(withProof)
  }

  "an expiry verifier frame" should "be valid only with no flags, no value, no state gas and 8 bytes of data, once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def ok(t: FrameTransaction) = FrameTransaction.staticViolation(t, eip7906 = false)
    val expiry = Frame(
      Frame.ModeVerify,
      0,
      Some(FrameTransaction.ExpiryVerifier),
      50000,
      0,
      0,
      ByteString(Hex.decode("000000006553f100"))
    )
    def withExpiry(fs: Frame*) = base.copy(frames = base.frames ++ fs)
    ok(base) shouldBe None
    ok(withExpiry(expiry)) shouldBe None
    // EIP-8141 "Expiry Verifier Frame": each rule on its own
    ok(withExpiry(expiry.copy(flags = Frame.ApprovePayment))).get should include("expiry verifier frame with flags")
    ok(withExpiry(expiry.copy(stateLimit = 1))).get should include("expiry verifier frame with state gas")
    ok(withExpiry(expiry.copy(data = expiry.data.take(7)))).get should include("data is 7 bytes")
    ok(withExpiry(expiry.copy(data = expiry.data ++ ByteString(0)))).get should include("data is 9 bytes")
    ok(withExpiry(expiry, expiry)).get shouldBe "more than one expiry verifier frame"
    // Value outside SENDER is refused by the general rule first; either way the transaction is invalid.
    ok(withExpiry(expiry.copy(value = 1))) shouldBe defined
    // Only a VERIFY frame is an expiry verifier frame: a DEFAULT frame to the address is an ordinary frame, and a
    // second one does not count against the limit of one.
    val asDefault = expiry.copy(mode = Frame.ModeDefault, data = ByteString(1, 2, 3))
    ok(withExpiry(expiry, asDefault)) shouldBe None
    FrameTransaction.isExpiryVerifierFrame(asDefault) shouldBe false
    // A null target resolves to the sender, never to EXPIRY_VERIFIER: the rule reads the frame's own target.
    FrameTransaction.isExpiryVerifierFrame(expiry.copy(target = None)) shouldBe false
  }

  "the type-0x06 codec" should "keep a mode or flags of 2^63 and above exact, so the invalid transaction re-encodes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val maxU64 = RLPValue(Array.fill[Byte](8)(0xff.toByte))
    val high = RLPValue(Array[Byte](0x80.toByte, 0, 0, 0, 0, 0, 0, 0))
    def withFirstFrame(mode: Option[RLPValue], flags: Option[RLPValue]): rlp.RLPEncodeable =
      mutatePayload { items =>
        val frames = items(4).asInstanceOf[RLPList].items.toVector
        val f0 = frames.head.asInstanceOf[RLPList].items.toVector
        val f0b = f0.updated(0, mode.getOrElse(f0(0))).updated(1, flags.getOrElse(f0(1)))
        items.updated(4, RLPList(frames.updated(0, RLPList(f0b*))*))
      }
    for (mode, flags) <- Seq((Some(maxU64), None), (None, Some(maxU64)), (Some(high), Some(high))) do
      val payload = withFirstFrame(mode, flags)
      val raw = FrameTransaction.Type +: rlp.encode(payload)
      val tx = FrameTransaction.decode(payload)
      // Byte-exact re-encode, so the hash reported for the (invalid) transaction is the hash of its bytes.
      FrameTransaction.encode(tx).toSeq shouldBe raw.toSeq
      FrameTransaction.decode(rlp.rawDecodeExact(FrameTransaction.encode(tx).tail)) shouldBe tx
      FrameTransaction.staticViolation(tx, eip7906 = false) shouldBe defined
    val tx = FrameTransaction.decode(withFirstFrame(Some(maxU64), None))
    Frame.unsigned(tx.frames.head.mode) shouldBe BigInt(2).pow(64) - 1
    FrameTransaction.staticViolation(tx, eip7906 = false).get should include(
      "unknown mode 18446744073709551615"
    )
  }

  // ── The claim `k || m || key || msg` (EIP-8141 @ e20631d9 "Proof Frames", EIPs PR-12931; B-1008) ──

  private def bytes(n: Int, b: Int = 0): ByteString = ByteString(Array.fill[Byte](n)(b.toByte))
  private def lengths(k: Int, m: Int): ByteString = ByteString(k.toByte, m.toByte)
  private val key32 = bytes(32, 1)

  "claim_length" should "accept key and msg lengths 32..64 and refuse 31 and 65" taggedAs (UnitTest, ConsensusTest) in {
    for k <- Seq(31, 32, 64, 65); m <- Seq(31, 32, 64, 65) do
      val data = lengths(k, m) ++ bytes(k, 1) ++ bytes(m) ++ bytes(5, 9)
      val inRange = k >= 32 && k <= 64 && m >= 32 && m <= 64
      withClue(s"k=$k m=$m")(FrameTransaction.claimLength(data) shouldBe Option.when(inRange)(2 + k + m))
    FrameTransaction.MinClaimLength shouldBe 66
    FrameTransaction.MaxClaimLength shouldBe 130
    FrameTransaction.claimLength(lengths(64, 64) ++ bytes(64, 1) ++ bytes(64)) shouldBe Some(130)
    // the lengths are unsigned bytes: 0xa0 is 160, not -96
    FrameTransaction.claimLength(lengths(0xa0, 32) ++ bytes(200, 1)) shouldBe None
  }

  it should "refuse an all-zero key of any length, data shorter than the claim, and fewer than two bytes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    FrameTransaction.claimLength(lengths(32, 32) ++ bytes(32) ++ bytes(32, 1)) shouldBe None
    FrameTransaction.claimLength(lengths(40, 32) ++ bytes(40) ++ bytes(32, 1)) shouldBe None
    // one nonzero byte anywhere in the key is enough, the last included
    FrameTransaction.claimLength(lengths(40, 32) ++ bytes(39) ++ bytes(1, 1) ++ bytes(32)) shouldBe Some(74)
    // the claim may be the whole data (an empty proof), and no shorter
    FrameTransaction.claimLength(lengths(32, 32) ++ key32 ++ bytes(32)) shouldBe Some(66)
    FrameTransaction.claimLength(lengths(32, 32) ++ key32 ++ bytes(31)) shouldBe None
    FrameTransaction.claimLength(ByteString(32)) shouldBe None
    FrameTransaction.claimLength(ByteString.empty) shouldBe None
    FrameTransaction.claimLengthOrError(lengths(31, 32) ++ bytes(80, 1)).left.toOption.get should include("31")
  }

  "a PROOF frame" should "be a static violation without a claim, and valid with any claim of the bounds" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def withProofData(data: ByteString) =
      base.copy(frames = Frame(Frame.ModeProof, 0, Some(Address(0xc0de)), 30000, 0, 0, data) +: base.frames)
    def static(data: ByteString) = FrameTransaction.staticViolation(withProofData(data), eip7906 = false)
    static(lengths(32, 32) ++ key32 ++ bytes(32)) shouldBe None
    static(lengths(64, 40) ++ bytes(64, 7) ++ bytes(40) ++ bytes(3000, 5)) shouldBe None
    static(lengths(31, 32) ++ bytes(31, 1) ++ bytes(32)).get should include("frame 0: claim key length 31")
    static(lengths(32, 65) ++ key32 ++ bytes(65)).get should include("frame 0: claim message length 65")
    static(lengths(32, 32) ++ bytes(64)).get should include("frame 0: claim key is zero")
    static(lengths(32, 32) ++ key32).get should include("frame 0: PROOF data of 34 bytes")
    // the hegota-devnet-0 claim, `key (32) || msg (32)`, of an address key: k = 0
    static(ByteString(new Array[Byte](12)) ++ bytes(20, 0x11) ++ bytes(32) ++ bytes(65)) shouldBe defined
  }

  "resolve_claim" should "substitute the signature hash for exactly 32 or 40 zero msg bytes, and nothing else" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val h40 = ByteString(Array.tabulate[Byte](40)(i => (0x80 + i).toByte))
    def resolve(m: ByteString, proof: ByteString = bytes(3, 9)) =
      FrameTransaction.resolveClaim(lengths(32, m.length) ++ key32 ++ m ++ proof, h40)
    resolve(bytes(32)) shouldBe Some(lengths(32, 32) ++ key32 ++ h40.take(32))
    resolve(bytes(40)) shouldBe Some(lengths(32, 40) ++ key32 ++ h40)
    for n <- Seq(33, 39, 41, 64) do withClue(n)(resolve(bytes(n)) shouldBe Some(lengths(32, n) ++ key32 ++ bytes(n)))
    resolve(bytes(31) ++ bytes(1, 1)) shouldBe Some(lengths(32, 32) ++ key32 ++ bytes(31) ++ bytes(1, 1))
    resolve(bytes(39) ++ bytes(1, 1)) shouldBe Some(lengths(32, 40) ++ key32 ++ bytes(39) ++ bytes(1, 1))
    // the resolved claim keeps the encoded length, so the proof follows it; a key of other length moves the msg
    resolve(bytes(32), proof = bytes(7, 3)).map(_.length) shouldBe Some(66)
    FrameTransaction.resolveClaim(lengths(40, 32) ++ bytes(40, 2) ++ bytes(32), h40) shouldBe
      Some(lengths(40, 32) ++ bytes(40, 2) ++ h40.take(32))
    FrameTransaction.resolveClaim(lengths(32, 32) ++ bytes(64), h40) shouldBe None
    val data = lengths(32, 32) ++ key32 ++ bytes(32) ++ bytes(5, 6)
    val f = Frame(Frame.ModeProof, 0, Some(Address(0xc0de)), 1, 0, 0, data)
    FrameTransaction.proofInput(f, h40) shouldBe lengths(32, 32) ++ key32 ++ h40.take(32) ++ bytes(5, 6)
  }

  "the signature hash" should "commit to the encoded claim, both lengths, and the proof's length only" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def withProof(data: ByteString) =
      base.copy(frames = Frame(Frame.ModeProof, 0, Some(Address(0xc0de)), 30000, 0, 0, data) +: base.frames)
    val claim = lengths(32, 32) ++ key32 ++ bytes(32)
    val tx = withProof(claim ++ bytes(65, 1))
    // another proof of the same length: same signature hash, another identifying hash
    val other = withProof(claim ++ bytes(65, 2))
    FrameTransaction.signatureHash40(other) shouldBe FrameTransaction.signatureHash40(tx)
    FrameTransaction.transactionHash(other) should not be FrameTransaction.transactionHash(tx)
    // a proof of another length, another claim, or the same bytes split as 40 || 32 rather than 32 || 40
    FrameTransaction.signatureHash(withProof(claim ++ bytes(66, 1))) should not be FrameTransaction.signatureHash(tx)
    FrameTransaction.signatureHash(withProof(lengths(32, 32) ++ key32 ++ bytes(32, 3) ++ bytes(65, 1))) should not be
      FrameTransaction.signatureHash(tx)
    val split = bytes(72, 4)
    FrameTransaction.signatureHash(withProof(lengths(32, 40) ++ split)) should not be
      FrameTransaction.signatureHash(withProof(lengths(40, 32) ++ split))
    // the preimage elides to claim || u32be(len(proof)): the claim as encoded (a zero msg, not the hash), then 65
    val elided = rlp.encode(RLPValue(claim.toArray ++ Array[Byte](0, 0, 0, 65)))
    FrameTransaction.signingPreimage(tx).toSeq.containsSlice(elided.toSeq) shouldBe true
    // and an invalid frame without a claim is still hashed, whole, without throwing
    val noClaim = withProof(ByteString(1))
    FrameTransaction.staticViolation(noClaim, eip7906 = false) shouldBe defined
    noException should be thrownBy FrameTransaction.transactionHash(noClaim)
    FrameTransaction.proofDigests(noClaim).head shouldBe ByteString(kec256(Array.emptyByteArray))
  }

  "a proof frame's data" should "be priced at the weighted rate for its claim and uniformly for its proof" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def proofFrame(data: ByteString) = Frame(Frame.ModeProof, 0, Some(Address(0xc0de)), 1, 0, 0, data)
    // claim: 2 + 32 nonzero bytes (34 * 4) and 32 zero bytes (32); proof: 65 bytes at 4, zero or not
    val data = lengths(32, 32) ++ key32 ++ bytes(32) ++ bytes(64) ++ bytes(1, 1)
    FrameTransaction.frameDataTokens(proofFrame(data)) shouldBe BigInt(34 * 4 + 32 + 65 * 4)
    // a 40-byte key moves the boundary: the claim is 2 + 40 + 32 = 74 bytes
    val wide = lengths(40, 32) ++ bytes(40, 1) ++ bytes(32) ++ bytes(10)
    FrameTransaction.frameDataTokens(proofFrame(wide)) shouldBe BigInt(42 * 4 + 32 + 10 * 4)
    // any other frame is weighted throughout
    FrameTransaction.frameDataTokens(proofFrame(data).copy(mode = Frame.ModeSender)) shouldBe
      FrameTransaction.tokensIn(data)
    // a frame with no claim (an invalid transaction) is priced as if all its data were the claim
    FrameTransaction.frameDataTokens(proofFrame(bytes(10))) shouldBe BigInt(10)
  }

  /** One frame's calldata floor, over a transaction that holds only that frame. */
  private def floorOf(f: Frame): BigInt =
    FrameTransaction.calldataFloorGas(decodeRaw(hex(str(vectors.head, "rawTransaction"))).copy(frames = Vector(f)))

  "the calldata floor" should "price a protocol verifier's proof bytes at 48 and every other byte at 64" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // rlp: mode, flags 1 each, target 21, limits [23600, 0] 5, value 1, data 3 + 6,854, list header 3 = 6,889 bytes, of
    // which the claim is 2 + 40 + 40 and the proof 6,772
    val sphincs = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.LeanSphincsVerifier),
      23600,
      0,
      0,
      lengths(40, 40) ++ bytes(40, 1) ++ bytes(40) ++ bytes(6772, 1)
    )
    FrameTransaction.encodedFrameLength(sphincs) shouldBe 6889
    floorOf(sphincs) shouldBe BigInt(344544) // 12,000 + 64 * 117 + 48 * 6,772
    // rlp: 1 + 1 + 21 + 5 + 1 + (2 + 131) + 2 = 164 bytes; proof 65
    val secp = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.Secp256k1Verifier),
      3000,
      0,
      0,
      lengths(32, 32) ++ bytes(32, 1) ++ bytes(32) ++ bytes(65, 1)
    )
    FrameTransaction.encodedFrameLength(secp) shouldBe 164
    floorOf(secp) shouldBe BigInt(21456) // 12,000 + 64 * 99 + 48 * 65
  }

  it should "stay at 64 for a contract verifier, a proof frame without a target and any other mode" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val secp = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.Secp256k1Verifier),
      3000,
      0,
      0,
      lengths(32, 32) ++ bytes(32, 1) ++ bytes(32) ++ bytes(65, 1)
    )
    floorOf(secp.copy(target = Some(Address(0xc0de)))) shouldBe BigInt(22496) // 12,000 + 64 * 164
    floorOf(secp.copy(target = None)) shouldBe BigInt(21216) // 12,000 + 64 * 144: a 1-byte target
    floorOf(secp.copy(mode = Frame.ModeSender)) shouldBe BigInt(22496)
  }
