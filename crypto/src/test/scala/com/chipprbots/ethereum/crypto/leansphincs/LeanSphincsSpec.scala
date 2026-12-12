package com.chipprbots.ethereum.crypto.leansphincs

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*
import com.chipprbots.ethereum.testing.Tags.*

/** leanSPHINCS against the known answers of ethereum/lean-sphincs at e03316d (the scheme EIP-8141 @ 2a8d5a46 names),
  * read from `crypto/src/test/resources/leansphincs/lean-sphincs-e03316d/` (provenance in its SOURCE.md):
  *
  *   - `spec-lean.txt`: the 6 verify vectors of `formal/Tests/Spec.lean`, and its 2 length cases;
  *   - `spec-lean-keygen.txt`: its key generation and randomizer parts, checked through the test-only signer, which
  *     then reproduces Spec.lean's standard signature byte for byte;
  *   - `evm-t-sol.txt`: the 35 `test_python_*` vectors of `evm/test/LeanSphincs.t.sol` (10 valid, 25 refused);
  *   - `fixtures-hegota-devnet-v0.1.0.txt`: the 45 distinct scheme inputs of the `LEANSPHINCS_VERIFIER` proof frames in
  *     `tests-hegota-devnet@v0.1.0`, which EELS filled with leanVM (py-lean-pq 0.23.0b3), not with Spec.lean.
  *
  * And the negative cases of watchword rule 2 on a signature of the standard vector: every length off by one, each
  * section of the signature tampered, a bit of every byte, another key, another message, a non-zero padding byte.
  */
class LeanSphincsSpec extends AnyFlatSpec with Matchers:

  private val dir = "leansphincs/lean-sphincs-e03316d"

  final private case class Kat(label: String, expected: Boolean, pk: Array[Byte], msg: Array[Byte], sig: Array[Byte])

  private def lines(file: String): Seq[Array[String]] =
    val src = Source.fromResource(s"$dir/$file")
    try src.getLines().filter(_.nonEmpty).map(_.split(' ')).toVector
    finally src.close()

  private def flag(s: String): Boolean = s match
    case "1"   => true
    case "0"   => false
    case other => fail(s"bad flag $other")

  /** `label expected pk msg sig`. */
  private def vectors(file: String): Seq[Kat] =
    lines(file).map(r => Kat(r(0), flag(r(1)), Hex.decode(r(2)), Hex.decode(r(3)), Hex.decode(r(4))))

  private lazy val keygenParts: Map[String, Array[Byte]] =
    lines("spec-lean-keygen.txt").map(r => r(0) -> Hex.decode(r(1))).toMap

  private def hex(b: Array[Byte]): String = Hex.toHexString(b)

  private def check(vs: Seq[Kat]): Unit =
    val wrong = vs.flatMap(v =>
      val got = LeanSphincs.verify(v.pk, v.msg, v.sig)
      Option.when(got != Right(v.expected))(s"${v.label}: expected ${v.expected}, got $got")
    )
    wrong shouldBe empty

  private lazy val specLean = vectors("spec-lean.txt")
  private lazy val standard = specLean.find(_.label == "standard").get
  private lazy val high = specLean.find(_.label == "high_top_leaf").get

  "LeanSphincsParams" should "give the sizes of Spec.lean and EIP-8141 (5,646-byte signature, 36-byte key)" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    SignatureSize shouldBe 5646
    PublicKeySize shouldBe 36
    MessageLen shouldBe 36
    Frame.length shouldBe 42
    LeanSphincs.LayerOffsets shouldBe IndexedSeq(3186, 3928, 4670)
    LeanSphincs.adrs(1, 2, 3, 4, 5, 6).length shouldBe 22
  }

  "LeanSphincs.verify" should "match the 6 verify vectors of formal/Tests/Spec.lean" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    specLean.map(v => v.label -> v.expected) shouldBe Seq(
      "standard" -> true,
      "standard_reversed_message" -> false,
      "standard_last_bit_flipped" -> false,
      "high_top_leaf" -> true,
      "high_sum341_layer1" -> false,
      "root_bit" -> false
    )
    check(specLean)
  }

  it should "reject Spec.lean's truncated and extended high signature by length" taggedAs (UnitTest, CryptoTest) in {
    LeanSphincs.verify(high.pk, high.msg, high.sig.dropRight(1)) shouldBe Left(LeanSphincsError.BadSignatureSize(5645))
    LeanSphincs.verify(high.pk, high.msg, high.sig :+ 0.toByte) shouldBe Left(LeanSphincsError.BadSignatureSize(5647))
  }

  it should "find Spec.lean's index 0xffffe21 in the high signature's digest" taggedAs (UnitTest, CryptoTest) in {
    val (index, _) =
      LeanSphincs.digest(new LeanSphincs.Hasher, high.sig.take(N), high.pk.take(N), high.pk.drop(N), high.msg)
    index shouldBe 0xffffe21L
    LeanSphincs.positionLeaf(index, 2) shouldBe (1 << 18) - 1
    LeanSphincs.positionTree(index, 2) shouldBe 0L
  }

  it should "match the 35 vectors of evm/test/LeanSphincs.t.sol" taggedAs (UnitTest, CryptoTest) in {
    val vs = vectors("evm-t-sol.txt")
    vs should have size 35
    vs.count(_.expected) shouldBe 10
    check(vs)
  }

  it should "accept every input of a block tests-hegota-devnet@v0.1.0 accepts, and match the rest" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // label verdict expected pk msg sig source; `expected` is sphincs.py's answer, and an accepted block forces true.
    val rows = lines("fixtures-hegota-devnet-v0.1.0.txt")
    rows should have size 45
    val vs = rows.map { r =>
      if r(1) == "accepted-block" then r(2) shouldBe "1" else r(1) shouldBe "rejected-only"
      Kat(r(0), flag(r(2)), Hex.decode(r(3)), Hex.decode(r(4)), Hex.decode(r(5)))
    }
    rows.count(_(1) == "accepted-block") shouldBe 17
    vs.count(_.expected) shouldBe 18
    check(vs)
  }

  it should "make at most 812 Keccak-256 calls, exactly 812 on a valid signature" taggedAs (UnitTest, CryptoTest) in {
    // 1 digest + 16 x 11 FORS + 1 roots + per layer (1 digits + V (W - 1) - T = 200 chain steps + 1 key + h path).
    def calls(pk: Array[Byte], msg: Array[Byte], sig: Array[Byte]): (Boolean, Long) =
      val h = new LeanSphincs.Hasher
      (LeanSphincs.verifyWith(h, pk, msg, sig), h.calls)
    calls(standard.pk, standard.msg, standard.sig) shouldBe (true, 812L)
    calls(high.pk, high.msg, high.sig) shouldBe (true, 812L)
    (specLean ++ vectors("evm-t-sol.txt")).foreach(v => calls(v.pk, v.msg, v.sig)._2 should be <= 812L)
  }

  "the reference signer" should "reproduce Spec.lean's key generation parts and its standard signature" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val k = keygenParts
    val sk = LeanSphincsReferenceSigner.keygen(k("seed"))
    hex(sk.p) shouldBe hex(k("P"))
    hex(sk.prf) shouldBe hex(k("prf"))
    hex(sk.root) shouldBe hex(k("root"))
    hex(sk.kept(StandardProfileB)(0)) shouldBe hex(k("keptRoot"))
    hex(sk.surrogates.toArray.flatten) shouldBe hex(k("surrogates"))
    hex(sk.publicKey) shouldBe hex(k("publicKey"))
    hex(LeanSphincsReferenceSigner.wotsSecrets(sk.p, k("seed"), 2, 0, 0).head) shouldBe hex(k("wotsSecret_2_0_0_head"))
    hex(LeanSphincsReferenceSigner.wotsPk(sk.p, k("seed"), 2, 0, 0)) shouldBe hex(k("wotsPk_2_0_0"))
    hex(LeanSphincsReferenceSigner.wotsPk(sk.p, k("seed"), 2, 0, 1023)) shouldBe hex(k("wotsPk_2_0_1023"))
    // The randomizer: R0 from prf, then 53 attempts to R.
    hex(LeanSphincsReferenceSigner.randomizerBase(sk, k("message"))) shouldBe hex(k("R0"))
    hex(LeanSphincsReferenceSigner.randomizer(sk, k("message"))._1) shouldBe hex(k("R"))
    BigInt(1, k("R")) - BigInt(1, k("R0")) shouldBe 52
    val sig = LeanSphincsReferenceSigner.sign(sk, k("message"))
    hex(sig) shouldBe hex(standard.sig)
    hex(standard.pk) shouldBe hex(k("publicKey"))
    hex(standard.msg) shouldBe hex(k("message"))
  }

  // ── Negative vectors (watchword rule 2), on Spec.lean's standard signature ──

  private def flipped(sig: Array[Byte], at: Int, mask: Int = 1): Array[Byte] =
    val out = sig.clone()
    out(at) = (out(at) ^ mask).toByte
    out

  "negative vectors" should "reject every length off by one, and the 32-byte message of the old pin" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    import LeanSphincsError.*
    val Kat(_, _, pk, msg, sig) = standard
    LeanSphincs.verify(pk :+ 0.toByte, msg, sig) shouldBe Left(BadPublicKeySize(37))
    LeanSphincs.verify(pk.dropRight(1), msg, sig) shouldBe Left(BadPublicKeySize(35))
    LeanSphincs.verify(pk.take(32), msg, sig) shouldBe Left(BadPublicKeySize(32))
    LeanSphincs.verify(pk, msg :+ 0.toByte, sig) shouldBe Left(BadMessageSize(37))
    LeanSphincs.verify(pk, msg.dropRight(1), sig) shouldBe Left(BadMessageSize(35))
    LeanSphincs.verify(pk, msg.take(32), sig) shouldBe Left(BadMessageSize(32))
    LeanSphincs.verify(pk, msg, sig :+ 0.toByte) shouldBe Left(BadSignatureSize(5647))
    LeanSphincs.verify(pk, msg, sig.dropRight(1)) shouldBe Left(BadSignatureSize(5645))
    LeanSphincs.verify(pk, msg, Array.emptyByteArray) shouldBe Left(BadSignatureSize(0))
    LeanSphincs.verify(pk, msg, new Array[Byte](7740)) shouldBe Left(BadSignatureSize(7740))
  }

  it should "reject another key, another message and a non-zero padding byte" taggedAs (UnitTest, CryptoTest) in {
    val Kat(_, _, pk, msg, sig) = standard
    LeanSphincs.verify(pk, msg, sig) shouldBe Right(true)
    LeanSphincs.verify(high.pk, msg, sig) shouldBe Right(false)
    LeanSphincs.verify(flipped(pk, 0), msg, sig) shouldBe Right(false) // P
    LeanSphincs.verify(flipped(pk, N), msg, sig) shouldBe Right(false) // root
    LeanSphincs.verify(flipped(pk, 2 * N - 1, 0x80), msg, sig) shouldBe Right(false)
    LeanSphincs.verify(pk, flipped(msg, 0), sig) shouldBe Right(false)
    LeanSphincs.verify(pk, flipped(msg, 31), sig) shouldBe Right(false)
    // EIP-8141 pads its 32-byte msg with four zero bytes; any other padding is another message.
    (32 until 36).foreach(at => LeanSphincs.verify(pk, flipped(msg, at), sig) shouldBe Right(false))
    // A valid signature of the high key over the same message is not one for the standard key, and vice versa.
    LeanSphincs.verify(pk, msg, high.sig) shouldBe Right(false)
    LeanSphincs.verify(high.pk, high.msg, sig) shouldBe Right(false)
  }

  it should "reject each section of the signature tampered" taggedAs (UnitTest, CryptoTest) in {
    val Kat(_, _, pk, msg, sig) = standard
    val fors = LeanSphincs.ForsOffset
    val sections = Seq(
      "randomizer" -> 0,
      "fors tree 0 secret" -> fors,
      "fors tree 0 path, first" -> (fors + N),
      "fors tree 0 path, last" -> (fors + TreeOpeningSize - 1),
      "fors tree 15 secret" -> (fors + 15 * TreeOpeningSize),
      "fors tree 15 path, last" -> (fors + 16 * TreeOpeningSize - 1)
    ) ++ (0 until 3).flatMap { layer =>
      val at = LeanSphincs.LayerOffsets(layer)
      val pathAt = at + WotsSigSize
      Seq(
        s"layer $layer counter, high byte" -> at,
        s"layer $layer counter, low byte" -> (at + CounterLen - 1),
        s"layer $layer chain 0" -> (at + CounterLen),
        s"layer $layer chain 35" -> (at + CounterLen + 35 * N + N - 1),
        s"layer $layer path, first sibling" -> pathAt,
        s"layer $layer path, last sibling" -> (pathAt + LayerHeights(layer) * N - 1)
      )
    }
    sections.foreach { (name, at) =>
      withClue(name)(LeanSphincs.verify(pk, msg, flipped(sig, at)) shouldBe Right(false))
    }
    // The top layer's last siblings are the key's surrogates: flipping one is still a different root.
    LeanSphincs.verify(pk, msg, flipped(sig, SignatureSize - 8 * N)) shouldBe Right(false)
  }

  it should "reject a flipped bit in every byte of the signature" taggedAs (UnitTest, CryptoTest) in {
    val Kat(_, _, pk, msg, sig) = standard
    val accepted =
      (0 until SignatureSize).filter(at => LeanSphincs.verify(pk, msg, flipped(sig, at, 1 << (at % 8))) != Right(false))
    accepted shouldBe empty
  }
