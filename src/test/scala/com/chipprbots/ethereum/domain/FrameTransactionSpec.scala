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

/** EIP-8141 type 0x06 against the EIP's own transaction hash vectors (EIP-8141 @ 2a8d5a46,
  * `src/test/resources/eip8141/eips-2a8d5a46/`, provenance in its SOURCE.md): decode, byte-exact re-encode, signature
  * hash (and the mixed vector's signing preimage), proof digests, witness hash and identifying hash, through the domain
  * codec and through the wire codec. Then the negative shapes: a decoder that accepts two encodings of one transaction
  * gives two hashes for it (watchword rule 3).
  */
class FrameTransactionSpec extends AnyFlatSpec with Matchers:

  private given BlockchainConfig = Config.blockchains.blockchainConfig

  private val vectors: List[JValue] =
    val src = Source.fromResource("eip8141/eips-2a8d5a46/tx-hash-vectors.json")
    try parse(src.mkString).children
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

  "the EIP-8141 hash vectors" should "be the five the pin carries" taggedAs (UnitTest, ConsensusTest) in {
    vectors.map(str(_, "name")) shouldBe List(
      "no-proofs",
      "empty-proof",
      "mixed",
      "replace-sighash-proof",
      "replace-explicit-proof"
    )
  }

  they should "decode, re-encode byte-exactly and give every hash" taggedAs (UnitTest, ConsensusTest) in {
    vectors.foreach { v =>
      val name = str(v, "name")
      withClue(name) {
        val raw = hex(str(v, "rawTransaction"))
        val tx = decodeRaw(raw)
        Hex.toHexString(FrameTransaction.encode(tx)) shouldBe Hex.toHexString(raw)
        FrameTransaction.signatureHash(tx) shouldBe ByteString(hex(str(v, "sigHash")))
        FrameTransaction.proofDigests(tx) shouldBe strs(v, "proofDigests").map(h => ByteString(hex(h)))
        FrameTransaction.witnessHash(tx) shouldBe ByteString(hex(str(v, "witnessHash")))
        FrameTransaction.transactionHash(tx) shouldBe ByteString(hex(str(v, "txHash")))
        FrameTransaction.staticViolation(tx, eip7906 = false) shouldBe None
      }
    }
  }

  they should "give the mixed vector's signing preimage" taggedAs (UnitTest, ConsensusTest) in {
    val mixed = vectors.find(str(_, "name") == "mixed").get
    val tx = decodeRaw(hex(str(mixed, "rawTransaction")))
    val preimage = hex(str(mixed \ "partial", "signingPreimage"))
    Hex.toHexString(FrameTransaction.signingPreimage(tx)) shouldBe Hex.toHexString(preimage)
    ByteString(kec256(preimage)) shouldBe ByteString(hex(str(mixed, "sigHash")))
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
        stx.hash.value shouldBe ByteString(hex(str(v, "txHash")))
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
    val proof =
      f.copy(mode = Frame.ModeProof, flags = 0, stateLimit = 0, value = 0, data = ByteString(new Array[Byte](64)))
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
      ByteString(Array.fill[Byte](32)(1) ++ Array.fill[Byte](32)(2) ++ new Array[Byte](65))
    )
    val withProof = base.copy(frames = proof +: base.frames)
    FrameTransaction.staticViolation(withProof, eip7906 = false) shouldBe None
    for flags <- Seq(0x1L, 0x2L, 0x4L, 0x8L) do
      withClue(flags)(
        FrameTransaction
          .staticViolation(withProof.copy(frames = proof.copy(flags = flags) +: base.frames), eip7906 = false)
          .get should include("invalid PROOF flags")
      )
    // The signature hash elides every proof to [claim, len(proof)]: replacing the proof keeps it.
    val other = proof.copy(data = proof.data.take(64) ++ ByteString(Array.fill[Byte](65)(9)))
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
