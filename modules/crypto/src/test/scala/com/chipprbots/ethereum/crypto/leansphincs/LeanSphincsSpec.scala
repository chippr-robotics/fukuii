package com.chipprbots.ethereum.crypto.leansphincs

import java.nio.charset.StandardCharsets.US_ASCII

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*
import com.chipprbots.ethereum.testing.Tags.*

/** leanSPHINCS against the known answers of ethereum/lean-sphincs at 27c690a4 (the 160-bit scheme EIP-8141 with
  * ethereum/EIPs#12932 names for hegota-devnet-1), read from
  * `crypto/src/test/resources/leansphincs/lean-sphincs-27c690a4/` (provenance in its SOURCE.md):
  *
  *   - `spec-lean.txt`: the 6 verify vectors of `formal/Tests/Spec.lean`, and its 2 length cases;
  *   - `spec-lean-keygen.txt`: its key generation and randomizer parts, checked through the test-only signer, which
  *     then reproduces Spec.lean's standard signature byte for byte;
  *   - `evm-t-sol.txt`: the 37 `test_python_*` vectors of `evm/test/LeanSphincs.t.sol` (10 valid, 27 refused).
  *
  * leanVM bindings-v0.25.0 (py-lean-pq 0.25.0) gives the expected answer on every line (SOURCE.md). There is no fixture
  * release for this pin yet (`tests-hegota-devnet@v1.0.0` is not tagged).
  *
  * And the negative cases of watchword rule 2 on a signature of the standard vector: every length off by one, each
  * section of the signature tampered, a bit of every byte, another key, another message, a changed message tail.
  */
class LeanSphincsSpec extends AnyFlatSpec with Matchers:

  private val dir = "leansphincs/lean-sphincs-27c690a4"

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

  "LeanSphincsParams" should "give the sizes of Spec.lean and EIP-8141 (6,772-byte signature, 40-byte key)" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    SignatureSize shouldBe 6772
    PublicKeySize shouldBe 40
    MessageLen shouldBe 40
    Height shouldBe 30
    Context.length shouldBe 18
    Frame.toSeq shouldBe (Seq[Byte](0, 0x12) ++ "leanSPHINCS:160-v1".getBytes(US_ASCII).toSeq)
    (ForsDigestBytes, UpperIndexBits, UpperIndexBytes) shouldBe (22, 25, 4)
    LeanSphincs.LayerOffsets shouldBe IndexedSeq(3760, 4664, 5568)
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
      "high_sum376_layer1" -> false,
      "root_bit" -> false
    )
    check(specLean)
  }

  it should "reject Spec.lean's truncated and extended high signature by length" taggedAs (UnitTest, CryptoTest) in {
    LeanSphincs.verify(high.pk, high.msg, high.sig.dropRight(1)) shouldBe Left(LeanSphincsError.BadSignatureSize(6771))
    LeanSphincs.verify(high.pk, high.msg, high.sig :+ 0.toByte) shouldBe Left(LeanSphincsError.BadSignatureSize(6773))
  }

  it should "find Spec.lean's index 0x3ffffcdf in the high signature's digest" taggedAs (UnitTest, CryptoTest) in {
    val (index, _) =
      LeanSphincs.digest(new LeanSphincs.Hasher, high.sig.take(N), high.pk.take(N), high.pk.drop(N), high.msg)
    index shouldBe 0x3ffffcdfL
    LeanSphincs.positionLeaf(index, 2) shouldBe (1 << 20) - 1
    LeanSphincs.positionTree(index, 2) shouldBe 0L
  }

  it should "match the 37 vectors of evm/test/LeanSphincs.t.sol" taggedAs (UnitTest, CryptoTest) in {
    val vs = vectors("evm-t-sol.txt")
    vs should have size 37
    vs.count(_.expected) shouldBe 10
    check(vs)
  }

  it should "make at most 900 Keccak-256 calls, exactly 900 on a valid signature" taggedAs (UnitTest, CryptoTest) in {
    // 1 digest + 17 x 11 FORS + 1 roots + per layer (1 digits + V (W - 1) - T = 225 chain steps + 1 key) + 30 path
    // nodes: 1 + 188 + 3 x 227 + 30 = 900 (EIP-8141 with ethereum/EIPs#12932: 920 Keccak-f[1600] permutations).
    def calls(pk: Array[Byte], msg: Array[Byte], sig: Array[Byte]): (Boolean, Long) =
      val h = new LeanSphincs.Hasher
      (LeanSphincs.verifyWith(h, pk, msg, sig), h.calls)
    calls(standard.pk, standard.msg, standard.sig) shouldBe (true, 900L)
    calls(high.pk, high.msg, high.sig) shouldBe (true, 900L)
    (specLean ++ vectors("evm-t-sol.txt")).foreach(v => calls(v.pk, v.msg, v.sig)._2 should be <= 900L)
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
    // The randomizer: R0 from prf, then 877 attempts to R (Spec.lean: toNat R = toNat R0 + 876).
    hex(LeanSphincsReferenceSigner.randomizerBase(sk, k("message"))) shouldBe hex(k("R0"))
    hex(LeanSphincsReferenceSigner.randomizer(sk, k("message"))._1) shouldBe hex(k("R"))
    BigInt(1, k("R")) - BigInt(1, k("R0")) shouldBe 876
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

  "negative vectors" should "reject every length off by one, and the 36-byte key and message of the old pin" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    import LeanSphincsError.*
    val Kat(_, _, pk, msg, sig) = standard
    LeanSphincs.verify(pk :+ 0.toByte, msg, sig) shouldBe Left(BadPublicKeySize(41))
    LeanSphincs.verify(pk.dropRight(1), msg, sig) shouldBe Left(BadPublicKeySize(39))
    LeanSphincs.verify(pk.take(36), msg, sig) shouldBe Left(BadPublicKeySize(36))
    LeanSphincs.verify(pk, msg :+ 0.toByte, sig) shouldBe Left(BadMessageSize(41))
    LeanSphincs.verify(pk, msg.dropRight(1), sig) shouldBe Left(BadMessageSize(39))
    LeanSphincs.verify(pk, msg.take(36), sig) shouldBe Left(BadMessageSize(36))
    LeanSphincs.verify(pk, msg.take(32), sig) shouldBe Left(BadMessageSize(32))
    LeanSphincs.verify(pk, msg, sig :+ 0.toByte) shouldBe Left(BadSignatureSize(6773))
    LeanSphincs.verify(pk, msg, sig.dropRight(1)) shouldBe Left(BadSignatureSize(6771))
    LeanSphincs.verify(pk, msg, sig.take(5646)) shouldBe Left(BadSignatureSize(5646))
    LeanSphincs.verify(pk, msg, Array.emptyByteArray) shouldBe Left(BadSignatureSize(0))
  }

  it should "reject another key, another message and a changed message tail" taggedAs (UnitTest, CryptoTest) in {
    val Kat(_, _, pk, msg, sig) = standard
    LeanSphincs.verify(pk, msg, sig) shouldBe Right(true)
    LeanSphincs.verify(high.pk, msg, sig) shouldBe Right(false)
    LeanSphincs.verify(flipped(pk, 0), msg, sig) shouldBe Right(false) // P
    LeanSphincs.verify(flipped(pk, N), msg, sig) shouldBe Right(false) // root
    LeanSphincs.verify(flipped(pk, 2 * N - 1, 0x80), msg, sig) shouldBe Right(false)
    LeanSphincs.verify(pk, flipped(msg, 0), sig) shouldBe Right(false)
    LeanSphincs.verify(pk, flipped(msg, 31), sig) shouldBe Right(false)
    // The last 8 bytes of the 40-byte message (what the wide signature hash adds to its 32-byte prefix) are signed.
    (32 until 40).foreach(at => LeanSphincs.verify(pk, flipped(msg, at), sig) shouldBe Right(false))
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
      "fors tree 16 secret" -> (fors + 16 * TreeOpeningSize),
      "fors tree 16 path, last" -> (fors + 17 * TreeOpeningSize - 1)
    ) ++ (0 until 3).flatMap { layer =>
      val at = LeanSphincs.LayerOffsets(layer)
      val pathAt = at + WotsSigSize
      Seq(
        s"layer $layer counter, high byte" -> at,
        s"layer $layer counter, low byte" -> (at + CounterLen - 1),
        s"layer $layer chain 0" -> (at + CounterLen),
        s"layer $layer chain 39" -> (at + CounterLen + 39 * N + N - 1),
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
