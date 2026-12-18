package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.ProtocolVerifiers.Verifier

/** EIP-8141's protocol verifiers (EIP-8141 @ e20631d9, "Protocol Verifiers": the input is the resolved claim `k || m
  * || key || msg`, then the proof; EIPs PR-12931) on reference vectors:
  *   - secp256k1: EIP-155's worked example (signing hash, v = 37 so recovery id 0, r, s, and the sender of key
  *     0x4646...46);
  *   - leanSPHINCS (lean-sphincs e03316d): every `LEANSPHINCS_VERIFIER` input of the hegota-devnet v0.1.0 fixtures,
  *     with leanVM's verdict, and a leanVM-signed random corpus, both under
  *     `src/test/resources/eip8141/lean-sphincs-e03316d/` (its SOURCE.md has the provenance and the commands). Those
  *     inputs have the hegota-devnet-0 layout, `keccak256(pk) || msg || pk || signature`, and are rewritten to
  *     `0x2420 || pk || msg || signature` ([[relayout]]).
  * P256_VERIFIER (0x81a2) was removed at 2a8d5a46: the address is not a protocol verifier. Each with its negative
  * cases: wrong key, wrong message, high s, wrong length, a bad recovery id, and not enough gas.
  */
class ProtocolVerifiersSpec extends AnyFlatSpec with Matchers:

  private def hex(s: String): ByteString = ByteString(Hex.decode(s.stripPrefix("0x")))
  private def flip(b: ByteString, i: Int): ByteString = ByteString(b.toArray.updated(i, (b(i) ^ 1).toByte))
  private def word(b: BigInt): ByteString =
    val raw = b.toByteArray.dropWhile(_ == 0)
    ByteString(new Array[Byte](32 - raw.length) ++ raw)

  // EIP-155 "Example"
  private val sigHash = hex("daf5a779ae972f972197303d7b574746c7ef83eadac0f2791ad23db92e4c8e53")
  private val r = BigInt("18515461264373351373200002665853028612451056578545711640558177340181847433846")
  private val s = BigInt("46948507304638947509940763649030358759909902576025900602547168820602576006531")
  private val signer = ByteString(new Array[Byte](12)) ++ hex("9d8A62f656a8d1615C1294fd71e9CFb3E4855A4F")
  private def k1(key: ByteString, msg: ByteString, v: Int, rr: BigInt, ss: BigInt) =
    ByteString(32, 32) ++ key ++ msg ++ ByteString(v.toByte) ++ word(rr) ++ word(ss)

  "the addresses and gas" should "be the EIP's" taggedAs (UnitTest, VMTest) in {
    Verifier.values.map(v => (v.address.toString, v.gasCost)).toList shouldBe List(
      ("0x00000000000000000000000000000000000081a1", BigInt(3000)),
      ("0x00000000000000000000000000000000000081a3", BigInt(21200))
    )
    ProtocolVerifiers.isProtocolVerifier(com.chipprbots.ethereum.domain.Address(0x81a2)) shouldBe false
  }

  "SECP256K1_VERIFIER" should "hold for EIP-155's example and refuse every altered input" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val good = k1(signer, sigHash, 0, r, s)
    ProtocolVerifiers.claimHolds(Verifier.Secp256k1, good, 3000) shouldBe true
    ProtocolVerifiers.claimHolds(Verifier.Secp256k1, good, 2999) shouldBe false // gas
    ProtocolVerifiers.secp256k1(k1(signer, sigHash, 1, r, s)) shouldBe false // other recovery id
    ProtocolVerifiers.secp256k1(k1(signer, sigHash, 27, r, s)) shouldBe false // v must be 0 or 1
    ProtocolVerifiers.secp256k1(k1(flip(signer, 31), sigHash, 0, r, s)) shouldBe false // other key
    ProtocolVerifiers.secp256k1(k1(signer, flip(sigHash, 0), 0, r, s)) shouldBe false // other msg
    val n = BigInt("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)
    ProtocolVerifiers.secp256k1(k1(signer, sigHash, 1, r, n - s)) shouldBe false // the high-s twin
    ProtocolVerifiers.secp256k1(good ++ ByteString(0)) shouldBe false // length
    // EIP-8141 @ e20631d9: exactly 131 bytes led by 0x2020
    good.length shouldBe ProtocolVerifiers.Secp256k1InputSize
    ProtocolVerifiers.Secp256k1InputSize shouldBe 131
    ProtocolVerifiers.secp256k1(good.drop(2)) shouldBe false // the hegota-devnet-0 input, 129 bytes
    ProtocolVerifiers.secp256k1(ByteString(32, 33) ++ good.drop(2)) shouldBe false // other lengths, same size
    ProtocolVerifiers.secp256k1(ByteString(33, 32) ++ good.drop(2)) shouldBe false
    ProtocolVerifiers.secp256k1(ByteString(32, 40) ++ good.drop(2).dropRight(8)) shouldBe false
  }

  // ── LEANSPHINCS_VERIFIER (lean-sphincs e03316d) ──

  private val vectors = "eip8141/lean-sphincs-e03316d"

  private def resourceLines(name: String): Vector[String] =
    val src = Source.fromResource(s"$vectors/$name")
    try src.getLines().filterNot(l => l.isEmpty || l.startsWith("#")).toVector
    finally src.close()

  /** `label verdict expected length input source`: one whole verifier input of the fixtures. */
  final private case class FixtureInput(label: String, accepted: Boolean, expected: Boolean, input: ByteString)

  private lazy val fixtureInputs: Vector[FixtureInput] =
    resourceLines("fixtures-hegota-devnet-v0.1.0-inputs.txt").map(_.split(' ')).map { r =>
      val input = hex(r(4))
      input.length shouldBe r(3).toInt
      FixtureInput(r(0), r(1) == "accepted-block", r(2) == "1", input)
    }

  private def fixture(label: String): ByteString =
    fixtureInputs.find(_.label == s"protocol_verifier_claims.leansphincs-$label").map(_.input).getOrElse(fail(label))

  /** A hegota-devnet-0 `LEANSPHINCS_VERIFIER` input, `keccak256(pk) || msg || pk || signature` (5,746 bytes), in the
    * layout of EIP-8141 @ e20631d9, `k = 36 || m = 32 || pk || msg || signature` (5,716 bytes): the same public key,
    * message and signature, so the same verdict. `None` for an input that is not 5,746 bytes or whose key is not
    * `keccak256(pk)`: the two checks the new layout drops, so its verdict says nothing about the new verifier.
    */
  private def relayout(old: ByteString): Option[ByteString] =
    val pk = old.slice(64, 100)
    Option.when(old.length == 5746 && ByteString(kec256(pk.toArray)) == old.take(32))(
      ByteString(36, 32) ++ pk ++ old.slice(32, 64) ++ old.drop(100)
    )

  "LEANSPHINCS_VERIFIER" should "give leanVM's answer on every input of the hegota-devnet fixtures" taggedAs (
    UnitTest,
    VMTest
  ) in {
    fixtureInputs should have size 53
    fixtureInputs.count(_.accepted) shouldBe 17
    // A block the fixture accepts carries a claim that held: leanVM accepted it, and so must fukuii.
    fixtureInputs.filter(_.accepted).foreach(_.expected shouldBe true)
    val relaid = fixtureInputs.flatMap(c => relayout(c.input).map(c -> _))
    // every input of an accepted block, and every rejected one whose key and length were not the reason
    relaid.size should be > 40
    fixtureInputs.filter(_.accepted).foreach(c => relayout(c.input) shouldBe defined)
    val disagreements = relaid.filter((c, input) => ProtocolVerifiers.leanSphincs(input) != c.expected)
    disagreements.map((c, _) => s"${c.label}: leanVM ${c.expected}") shouldBe empty
    // the hegota-devnet-0 layout itself is refused, on length
    fixtureInputs.foreach(c => withClue(c.label)(ProtocolVerifiers.leanSphincs(c.input) shouldBe false))
    // The negatives EELS wrote for the verifier's own rules, each refused for its own reason.
    Seq(
      "short", // 5,745 bytes
      "long", // 5,747 bytes
      "signature_alone", // no public key: 5,710 bytes
      "other_key", // key != keccak256(pk)
      "other_key_low_byte",
      "other_key_top_byte",
      "address_as_key", // the signer's address, left-padded, as a secp256k1 key would be
      "public_key_start_as_key",
      "public_key_last", // proof = signature || pk
      "zeros_before_msg", // msg padded on the left, not the right
      "nonzero_padding", // a signature over msg || padding that is not zero
      "other_msg",
      "other_public_key"
    ).foreach(l =>
      withClue(l)(fixtureInputs.find(_.label.endsWith(s"leansphincs-$l")).map(_.expected) shouldBe Some(false))
    )
  }

  it should "charge 21,200 gas before verifying, and refuse every rearranged input" taggedAs (UnitTest, VMTest) in {
    val old = fixture("counter")
    val good = relayout(old).getOrElse(fail("counter"))
    good.length shouldBe ProtocolVerifiers.LeanSphincsInputSize
    ProtocolVerifiers.LeanSphincsInputSize shouldBe 5716
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 21200) shouldBe true
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 21199) shouldBe false
    val (pk, msg, sig) = (good.slice(2, 38), good.slice(38, 70), good.drop(70))
    good shouldBe ByteString(36, 32) ++ pk ++ msg ++ sig
    ProtocolVerifiers.leanSphincs(good.dropRight(1)) shouldBe false // 5,715
    ProtocolVerifiers.leanSphincs(good ++ ByteString(0)) shouldBe false // 5,717
    ProtocolVerifiers.leanSphincs(old) shouldBe false // the hegota-devnet-0 input
    // the length bytes must be 36 and 32
    ProtocolVerifiers.leanSphincs(ByteString(36, 33) ++ good.drop(2)) shouldBe false
    ProtocolVerifiers.leanSphincs(ByteString(35, 32) ++ good.drop(2)) shouldBe false
    // keccak256(pk) as a 32-byte key with pk in the proof (the hegota-devnet-0 claim) is not this verifier's input
    val keyHash = ByteString(kec256(pk.toArray))
    ProtocolVerifiers.leanSphincs(ByteString(32, 32) ++ keyHash ++ msg ++ pk ++ sig) shouldBe false
    ProtocolVerifiers.leanSphincs(ByteString(36, 32) ++ pk ++ msg ++ sig.drop(36) ++ sig.take(36)) shouldBe false
    val zerosFirst = ByteString(0, 0, 0, 0) ++ msg.dropRight(4) // msg padded on the left, not the right
    ProtocolVerifiers.leanSphincs(ByteString(36, 32) ++ pk ++ zerosFirst ++ sig) shouldBe false
    ProtocolVerifiers.leanSphincs(flip(good, 38)) shouldBe false // another message
    ProtocolVerifiers.leanSphincs(flip(good, 2)) shouldBe false // a byte of PK.seed
    ProtocolVerifiers.leanSphincs(flip(good, 37)) shouldBe false // a byte of PK.root
    ProtocolVerifiers.leanSphincs(flip(good, 70)) shouldBe false // the randomizer
    ProtocolVerifiers.leanSphincs(flip(good, 5715)) shouldBe false // the last byte
    // The verifier pads msg itself: a 36-byte msg (msg || 00000000) is a 5,720-byte input, refused.
    ProtocolVerifiers.leanSphincs(ByteString(36, 36) ++ pk ++ msg ++ ByteString(0, 0, 0, 0) ++ sig) shouldBe false
  }

  /** `key i seed pk`, `msg i msg`, `sig i key msg signature`, `case label key msg sig offset/mask|- expected`. */
  private def leanVmCorpus: Vector[(String, Option[ByteString], Boolean)] =
    val lines = sys.env.get("LEANSPHINCS_LEANVM_CORPUS").filter(_.nonEmpty) match
      case Some(path) =>
        val src = Source.fromFile(path)
        try src.getLines().filterNot(l => l.isEmpty || l.startsWith("#")).toVector
        finally src.close()
      case None => resourceLines("leanvm-verifier.txt")
    val rows = lines.map(_.split(' ').toVector)
    def table(tag: String) =
      val rs = rows.filter(_.head == tag)
      rs.map(_(1).toInt) shouldBe rs.indices
      rs
    val pks = table("key").map(r => hex(r(3)))
    val msgs = table("msg").map(r => hex(r(2)))
    val sigs = table("sig").map(r => hex(r(4)))
    rows.filter(_.head == "case").map { r =>
      val pk = pks(r(2).toInt)
      val base = ByteString(kec256(pk.toArray)) ++ msgs(r(3).toInt) ++ pk ++ sigs(r(4).toInt)
      val input = r(5).split('/') match
        case Array("-")       => base
        case Array(off, mask) => ByteString(base.toArray.updated(off.toInt, (base(off.toInt) ^ mask.toInt).toByte))
        case other            => fail(s"bad tweak ${other.mkString("/")}")
      (r(1), relayout(input), r(6) == "1")
    }

  it should "give leanVM's answer on random keys, signatures and single-byte changes" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val cases = leanVmCorpus
    if sys.env.get("LEANSPHINCS_LEANVM_CORPUS").forall(_.isEmpty) then
      cases should have size 144
      cases.count(_._3) shouldBe 8
    cases.map(_._1).distinct.sorted shouldBe (Seq(
      "key_byte",
      "msg_byte",
      "other_message",
      "pk_root_byte",
      "pk_seed_byte",
      "sig_fors",
      "sig_randomizer",
      "valid",
      "wrong_key"
    ) ++ (0 until 3).flatMap(l => Seq("counter", "chain", "path").map(p => s"sig_l${l}_$p"))).sorted
    // A case that changes a byte of keccak256(pk) has no counterpart in the e20631d9 layout (relayout gives None).
    cases.filter(_._3).foreach(c => withClue(c._1)(c._2 shouldBe defined))
    val disagreements = cases.zipWithIndex.collect {
      case ((label, Some(input), leanVm), i) if ProtocolVerifiers.leanSphincs(input) != leanVm =>
        s"case $i $label: leanVM $leanVm"
    }
    info(s"${cases.size} cases, ${cases.count(_._3)} accepted by leanVM, ${cases.count(_._2.isEmpty)} not relaid")
    disagreements shouldBe empty
  }

  // ── Boundary signatures (watchword rule 2): r or s of zero, r at or above N, s at N/2 and N/2 + 1 ──

  /** A signature (r, s) with a chosen `s`, valid under ECDSA's own equation: pick the private key `d` and the nonce
    * `k`, so `R = kG` and `r = R.x mod n`, then solve for the digest `z = s k - r d (mod n)`. Both sides of the low-s
    * bound are then real signatures, so only the verifier's bound can tell them apart.
    */
  private def signWithS(curveName: String, d: BigInt, k: BigInt, sTarget: BigInt) =
    val p = org.bouncycastle.crypto.ec.CustomNamedCurves.getByName(curveName)
    val n = BigInt(p.getN)
    val rPoint = p.getG.multiply(k.bigInteger).normalize()
    val r = BigInt(rPoint.getAffineXCoord.toBigInteger).mod(n)
    val z = (sTarget * k - r * d).mod(n)
    val q = p.getG.multiply(d.bigInteger).normalize()
    val qxy = ByteString(q.getEncoded(false).drop(1))
    val yOdd = rPoint.getAffineYCoord.toBigInteger.testBit(0)
    (word(z), r, sTarget, qxy, if yOdd then 1 else 0, n)

  private def addressKey(qxy: ByteString) = ByteString(new Array[Byte](12)) ++ ByteString(kec256(qxy.toArray).drop(12))

  "SECP256K1_VERIFIER" should "accept s = N/2 and refuse s = N/2 + 1, r or s of zero and r at or above N" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val d = BigInt("4646464646464646464646464646464646464646464646464646464646464646", 16)
    val k = BigInt("1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef", 16)
    val n = BigInt("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)
    val (z, r0, sHalf, q, v, _) = signWithS("secp256k1", d, k, n / 2)
    val key = addressKey(q)
    ProtocolVerifiers.claimHolds(Verifier.Secp256k1, k1(key, z, v, r0, sHalf), 3000) shouldBe true
    // s = N/2 + 1 over its own digest: a valid ECDSA signature that recovers the same key, refused by the bound alone
    val (z1, r1, sOver, _, v1, _) = signWithS("secp256k1", d, k, n / 2 + 1)
    com.chipprbots.ethereum.crypto
      .ECDSASignature(r1, sOver, BigInt(v1 + com.chipprbots.ethereum.crypto.ECDSASignature.negativePointSign))
      .publicKey(z1.toArray)
      .map(pub => addressKey(ByteString(pub))) shouldBe Some(key)
    ProtocolVerifiers.secp256k1(k1(key, z1, v1, r1, sOver)) shouldBe false
    ProtocolVerifiers.secp256k1(k1(key, z, v, 0, sHalf)) shouldBe false // r = 0
    ProtocolVerifiers.secp256k1(k1(key, z, v, r0, 0)) shouldBe false // s = 0
    ProtocolVerifiers.secp256k1(k1(key, z, v, n, sHalf)) shouldBe false // r = N
    ProtocolVerifiers.secp256k1(k1(key, z, v, BigInt(2).pow(256) - 1, sHalf)) shouldBe false
  }
