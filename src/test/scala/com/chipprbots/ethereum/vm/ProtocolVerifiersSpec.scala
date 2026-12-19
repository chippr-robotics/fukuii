package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.ProtocolVerifiers.Verifier

/** EIP-8141's protocol verifiers (EIP-8141 @ d2bd6d42, "Protocol Verifiers": the input is the resolved claim
  * `k||m||key||msg`, then the proof; EIPs PR-12931, B-1008) on reference vectors:
  *   - secp256k1: EIP-155's worked example (signing hash, v = 37 so recovery id 0, r, s, and the sender of key
  *     0x4646...46);
  *   - leanSPHINCS (lean-sphincs 27c690a4, EIP-8141 with ethereum/EIPs#12932): the leanSPHINCS frame of the EIP's mixed
  *     signature vector, and a leanVM-signed random corpus (py-lean-pq 0.25.0), both under
  *     `src/test/resources/eip8141/lean-sphincs-27c690a4/` (its SOURCE.md has the provenance and the commands).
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
      ("0x00000000000000000000000000000000000081a3", BigInt(23500))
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
    // EIP-8141 @ d2bd6d42: exactly 131 bytes led by 0x2020
    good.length shouldBe ProtocolVerifiers.Secp256k1InputSize
    ProtocolVerifiers.Secp256k1InputSize shouldBe 131
    ProtocolVerifiers.secp256k1(good.drop(2)) shouldBe false // the hegota-devnet-0 input, 129 bytes
    ProtocolVerifiers.secp256k1(ByteString(32, 33) ++ good.drop(2)) shouldBe false // other lengths, same size
    ProtocolVerifiers.secp256k1(ByteString(33, 32) ++ good.drop(2)) shouldBe false
    ProtocolVerifiers.secp256k1(ByteString(32, 40) ++ good.drop(2).dropRight(8)) shouldBe false
  }

  // ── LEANSPHINCS_VERIFIER (lean-sphincs 27c690a4, ethereum/EIPs#12932) ──

  private val vectors = "eip8141/lean-sphincs-27c690a4"

  private def resourceLines(name: String): Vector[String] =
    val src = Source.fromResource(s"$vectors/$name")
    try src.getLines().filterNot(l => l.isEmpty || l.startsWith("#")).toVector
    finally src.close()

  /** The two length bytes of a leanSPHINCS claim: a 40-byte key, a 40-byte message. */
  private val lengths40 = ByteString(40, 40)

  /** The leanSPHINCS frame of EIP-8141's mixed signature vector, as the verifier reads it: its resolved claim (the
    * 40-byte public key, the 40-byte wide signature hash in place of the 40 zero bytes the frame carries), then the
    * 6,772-byte signature.
    */
  private lazy val eipMixed: ByteString =
    resourceLines("eip-mixed-signatures.txt").map(_.split(' ')) match
      case Vector(Array("mixed-signatures", "1", input)) => hex(input)
      case other                                         => fail(s"bad eip-mixed-signatures.txt: ${other.size} lines")

  "LEANSPHINCS_VERIFIER" should "hold for EIP-8141's mixed signature vector, for 23,500 gas, checked first" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val good = eipMixed
    ProtocolVerifiers.LeanSphincsInputSize shouldBe 6854
    good.length shouldBe ProtocolVerifiers.LeanSphincsInputSize
    good.take(2) shouldBe lengths40
    // the resolved msg is the vector's wideSigHash
    good.slice(42, 82) shouldBe hex("bf3c8cc8003d0144cff5d40b99ad37b5246ffd5435d5149fa3a91cbb1c60a54aa41a5735bfa757e7")
    ProtocolVerifiers.leanSphincs(good) shouldBe true
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 23500) shouldBe true
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 23499) shouldBe false
  }

  it should "refuse lengths, the old layout, a hashed key, an unresolved or padded msg" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val good = eipMixed
    val (pk, msg, sig) = (good.slice(2, 42), good.slice(42, 82), good.drop(82))
    sig.length shouldBe 6772
    ProtocolVerifiers.leanSphincs(lengths40 ++ pk ++ msg ++ sig) shouldBe true
    ProtocolVerifiers.leanSphincs(good.dropRight(1)) shouldBe false // 6,853
    ProtocolVerifiers.leanSphincs(good ++ ByteString(0)) shouldBe false // 6,855
    ProtocolVerifiers.leanSphincs(flip(good, 0)) shouldBe false // key length 41
    ProtocolVerifiers.leanSphincs(flip(good, 1)) shouldBe false // msg length 41
    ProtocolVerifiers.leanSphincs(ByteString(32, 40) ++ ByteString(kec256(pk.toArray)) ++ msg ++ sig) shouldBe false
    ProtocolVerifiers.leanSphincs(ByteString(32, 40) ++ ByteString(kec256(pk.toArray)) ++ msg ++ pk ++ sig) shouldBe
      false // devnet-0: key = keccak256(pk), the pk in the proof
    ProtocolVerifiers.leanSphincs(ByteString(40, 32) ++ pk ++ msg.take(32) ++ sig) shouldBe false // a 32-byte msg
    // the msg the frame carries before substitution: 40 zero bytes are not the signature hash
    ProtocolVerifiers.leanSphincs(lengths40 ++ pk ++ ByteString(new Array[Byte](40)) ++ sig) shouldBe false
    // the 32-byte signature hash padded with zeros is another message: the verifier does not pad
    ProtocolVerifiers.leanSphincs(lengths40 ++ pk ++ msg.take(32) ++ ByteString(new Array[Byte](8)) ++ sig) shouldBe
      false
    ProtocolVerifiers.leanSphincs(lengths40 ++ msg ++ pk ++ sig) shouldBe false // key and msg swapped
    ProtocolVerifiers.leanSphincs(flip(good, 2)) shouldBe false // a byte of PK.seed
    ProtocolVerifiers.leanSphincs(flip(good, 41)) shouldBe false // a byte of PK.root
    ProtocolVerifiers.leanSphincs(flip(good, 42)) shouldBe false // the first msg byte
    ProtocolVerifiers.leanSphincs(flip(good, 81)) shouldBe false // the last msg byte
    ProtocolVerifiers.leanSphincs(flip(good, 82)) shouldBe false // the randomizer
    ProtocolVerifiers.leanSphincs(flip(good, 6853)) shouldBe false // the last byte
  }

  it should "be reached from a proof frame carrying 40 zero msg bytes, resolved to the 40-byte signature hash" taggedAs (
    UnitTest,
    VMTest
  ) in {
    // The mixed vector's leanSPHINCS frame as the transaction carries it (B-1008): `40 || 40 || pk || 40 zero bytes`,
    // then the signature; its resolved msg is the vector's wideSigHash, given here as the 40-byte signature hash.
    val good = eipMixed
    val wide = good.slice(42, 82)
    val data = good.take(42) ++ ByteString(new Array[Byte](40)) ++ good.drop(82)
    FrameTransaction.claimLength(data) shouldBe Some(82)
    val sender = Address(0x5e9d)
    val f = Frame(Frame.ModeProof, 0, Some(FrameTransaction.LeanSphincsVerifier), 23_600, 0, 0, data)
    FrameTransaction.proofInput(f, wide) shouldBe good
    ProtocolVerifiers.proofFrameClaim(f, sender, wide, 100) shouldBe Some(true)
    ProtocolVerifiers.proofFrameClaim(f.copy(executionLimit = 23_599), sender, wide, 100) shouldBe Some(false)
    // another signature hash, or the 32-byte one zero-padded, is another message
    ProtocolVerifiers.proofFrameClaim(f, sender, flip(wide, 39), 100) shouldBe Some(false)
    ProtocolVerifiers.proofFrameClaim(f, sender, wide.take(32) ++ ByteString(new Array[Byte](8)), 100) shouldBe
      Some(false)
    // the msg carried literally works too: the frame's data is then the verifier input itself
    ProtocolVerifiers.proofFrameClaim(f.copy(data = good), sender, ByteString(new Array[Byte](40)), 100) shouldBe
      Some(true)
  }

  /** `key i seed pk`, `msg i msg`, `sig i key msg signature`, `case label key msg sig offset/mask|- expected`. */
  private def leanVmCorpus: Vector[(String, ByteString, Boolean)] =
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
      val base = lengths40 ++ pks(r(2).toInt) ++ msgs(r(3).toInt) ++ sigs(r(4).toInt)
      val input = r(5).split('/') match
        case Array("-")       => base
        case Array(off, mask) => ByteString(base.toArray.updated(off.toInt, (base(off.toInt) ^ mask.toInt).toByte))
        case other            => fail(s"bad tweak ${other.mkString("/")}")
      (r(1), input, r(6) == "1")
    }

  it should "give leanVM's answer on random keys, signatures and single-byte changes" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val cases = leanVmCorpus
    if sys.env.get("LEANSPHINCS_LEANVM_CORPUS").forall(_.isEmpty) then
      cases should have size 152
      cases.count(_._3) shouldBe 8
    cases.map(_._1).distinct.sorted shouldBe (Seq(
      "length_byte",
      "msg_byte",
      "msg_tail",
      "other_message",
      "pk_root_byte",
      "pk_seed_byte",
      "sig_fors",
      "sig_randomizer",
      "valid",
      "wrong_key"
    ) ++ (0 until 3).flatMap(l => Seq("counter", "chain", "path").map(p => s"sig_l${l}_$p"))).sorted
    val disagreements = cases.zipWithIndex.collect {
      case ((label, input, leanVm), i) if ProtocolVerifiers.leanSphincs(input) != leanVm =>
        s"case $i $label: leanVM $leanVm"
    }
    info(s"${cases.size} cases, ${cases.count(_._3)} accepted by leanVM")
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
