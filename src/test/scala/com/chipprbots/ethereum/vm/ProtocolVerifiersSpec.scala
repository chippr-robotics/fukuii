package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.ProtocolVerifiers.Verifier

/** EIP-8141's protocol verifiers (EIPs PR-12714 @ 75fa26cc, "Protocol Verifiers") on reference vectors:
  *   - secp256k1: EIP-155's worked example (signing hash, v = 37 so recovery id 0, r, s, and the sender of key
  *     0x4646...46);
  *   - P-256: go-ethereum's P256VERIFY vectors at 91bc0a9 (`src/test/resources/eip8141/geth-91bc0a9/`);
  *   - leanSPHINCS: EthLib's known answer at f0e41b61 (`src/test/resources/eip8141/ethlib-f0e41b61/`).
  * Each with its negative cases: wrong key, wrong message, high s, wrong length, a bad recovery id, and not enough gas.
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
    key ++ msg ++ ByteString(v.toByte) ++ word(rr) ++ word(ss)

  "the addresses and gas" should "be the EIP's" taggedAs (UnitTest, VMTest) in {
    Verifier.values.map(v => (v.address.toString, v.gasCost)).toList shouldBe List(
      ("0x00000000000000000000000000000000000081a1", BigInt(3000)),
      ("0x00000000000000000000000000000000000081a2", BigInt(6900)),
      ("0x00000000000000000000000000000000000081a3", BigInt(13200))
    )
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
  }

  private val p256Vectors: List[(String, String)] =
    val src = Source.fromResource("eip8141/geth-91bc0a9/p256Verify.json")
    try
      parse(src.mkString).children.collect { v =>
        (v \ "Input", v \ "Expected") match
          case (JString(i), JString(e)) => (i, e)
      }
    finally src.close()

  "P256_VERIFIER" should "hold for every valid go-ethereum P256VERIFY vector in low-s form, and never for high s" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val n = BigInt("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
    val valid = p256Vectors.filter(_._2.endsWith("1")).map(v => hex(v._1)).filter(_.length == 160)
    valid.size should be > 10
    valid.foreach { in =>
      val (msg, rr, ss, q) = (in.take(32), in.slice(32, 64), BigInt(1, in.slice(64, 96).toArray), in.slice(96, 160))
      val key = ByteString(new Array[Byte](12)) ++ ByteString(kec256(q.toArray).drop(12))
      val low = if ss > n / 2 then n - ss else ss
      withClue(Hex.toHexString(in.toArray)) {
        ProtocolVerifiers.claimHolds(Verifier.P256, key ++ msg ++ rr ++ word(low) ++ q, 6900) shouldBe true
        ProtocolVerifiers.p256(key ++ msg ++ rr ++ word(n - low) ++ q) shouldBe false // high s
        ProtocolVerifiers.p256(flip(key, 31) ++ msg ++ rr ++ word(low) ++ q) shouldBe false
      }
    }
    // Every vector P256VERIFY refuses stays refused, whatever the key.
    p256Vectors.filterNot(_._2.endsWith("1")).map(v => hex(v._1)).filter(_.length == 160).foreach { in =>
      val q = in.slice(96, 160)
      val key = ByteString(new Array[Byte](12)) ++ ByteString(kec256(q.toArray).drop(12))
      ProtocolVerifiers.p256(key ++ in.take(32) ++ in.slice(32, 96) ++ q) shouldBe false
    }
  }

  private def ethlib(name: String): Map[String, String] =
    val src = Source.fromResource(s"eip8141/ethlib-f0e41b61/$name.yaml")
    try
      src
        .getLines()
        .map(_.trim)
        .filter(_.contains(": "))
        .map { l =>
          val (k, v) = l.splitAt(l.indexOf(": "))
          k -> v.drop(2).stripPrefix("'").stripSuffix("'")
        }
        .toMap
    finally src.close()

  "LEANSPHINCS_VERIFIER" should "hold for EthLib's known answer and not for its wrong-message case" taggedAs (
    UnitTest,
    VMTest
  ) in {
    def input(c: Map[String, String]) = hex(c("public_key")) ++ hex(c("message")) ++ hex(c("signature"))
    val good = input(ethlib("verify_valid_known_answer"))
    good.length shouldBe 7804
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 13200) shouldBe true
    ProtocolVerifiers.claimHolds(Verifier.LeanSphincs, good, 13199) shouldBe false
    ProtocolVerifiers.leanSphincs(input(ethlib("verify_wrong_message"))) shouldBe false
    ProtocolVerifiers.leanSphincs(good.dropRight(1)) shouldBe false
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

  "P256_VERIFIER" should "accept s = N/2 and refuse s = N/2 + 1, r or s of zero and r at or above N" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val d = BigInt("c477f9f65c22cce20657faa5b2d1d8122336f851a508a1ed04e479c34985bf96", 16)
    val k = BigInt("7a1a7e52797fc8caaa435d2a4dace39158504bf204fbe19f14dbb427faee50ae", 16)
    val n = BigInt("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
    def in(z: ByteString, r: BigInt, s: BigInt, q: ByteString) = addressKey(q) ++ z ++ word(r) ++ word(s) ++ q
    val (z, r0, sHalf, q, _, _) = signWithS("secp256r1", d, k, n / 2)
    ProtocolVerifiers.claimHolds(Verifier.P256, in(z, r0, sHalf, q), 6900) shouldBe true
    // s = N/2 + 1: P256VERIFY itself accepts it (EIP-8141: "P256VERIFY itself accepts high-s signatures"); the
    // verifier's low-s bound refuses it.
    val (z1, r1, sOver, _, _, _) = signWithS("secp256r1", d, k, n / 2 + 1)
    PrecompiledContracts.P256Verify.exec(z1 ++ word(r1) ++ word(sOver) ++ q).exists(_.nonEmpty) shouldBe true
    ProtocolVerifiers.p256(in(z1, r1, sOver, q)) shouldBe false
    ProtocolVerifiers.p256(in(z, 0, sHalf, q)) shouldBe false // r = 0
    ProtocolVerifiers.p256(in(z, r0, 0, q)) shouldBe false // s = 0
    ProtocolVerifiers.p256(in(z, n, sHalf, q)) shouldBe false // r = N
    ProtocolVerifiers.p256(in(z, BigInt(2).pow(256) - 1, sHalf, q)) shouldBe false
  }
