package com.chipprbots.ethereum.crypto.leansphincs

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*
import com.chipprbots.ethereum.testing.Tags.*

/** leanSPHINCS against the EthLib reference on random inputs (B-740, watchword rule 5).
  *
  * `crypto/src/test/resources/leansphincs/differential-f0e41b61/corpus.txt` holds what EthLib's own Lean code at
  * [[LeanSphincsParams.EthLibCommit]] answered for 226 verify cases drawn from a fixed seed: 16 reference signatures
  * under 8 random keys, each valid and tampered (a flipped signature byte in every region, a flipped message byte, the
  * key's other message, another key, a flipped key byte), and 2 random strings. Its SOURCE.md records how the reference
  * was built and the exact command (`scripts/leansphincs-differential/gen_corpus.py`).
  *
  * The tampered inputs are not stored: a case names its base key, message and signature, and an optional
  * `offset/xormask` the generator applied before asking the reference. Rebuilding them here is one XOR, so the bytes
  * fukuii verifies are the bytes the reference verified.
  */
class LeanSphincsDifferentialSpec extends AnyFlatSpec with Matchers:

  private val resource = "leansphincs/differential-f0e41b61/corpus.txt"

  final private case class Case(label: String, pk: String, msg: String, sig: String, accepted: Boolean)

  final private case class Corpus(
      keys: Vector[(Array[Byte], Array[Byte])],
      msgs: Vector[Array[Byte]],
      sigs: Vector[(Int, Int, Array[Byte])],
      garbage: Vector[Array[Byte]],
      cases: Vector[Case]
  )

  private lazy val corpus: Corpus =
    val src = Source.fromResource(resource)
    val lines =
      try src.getLines().filterNot(l => l.isEmpty || l.startsWith("#")).map(_.split(' ').toVector).toVector
      finally src.close()
    def rows(tag: String): Vector[Vector[String]] =
      val rs = lines.filter(_.head == tag)
      rs.map(_(1).toInt) shouldBe rs.indices // dense, in order: a row's position is its index
      rs
    Corpus(
      keys = rows("key").map(r => (Hex.decode(r(2)), Hex.decode(r(3)))),
      msgs = rows("msg").map(r => Hex.decode(r(2))),
      sigs = rows("sig").map(r => (r(2).toInt, r(3).toInt, Hex.decode(r(4)))),
      garbage = rows("garbage").map(r => Hex.decode(r(2))),
      cases = lines
        .filter(_.head == "case")
        .map(r =>
          Case(
            r(1),
            r(2),
            r(3),
            r(4),
            r(5) match
              case "1" => true; case "0" => false
          )
        )
    )

  /** `i` or `i/offset/xormask` over a base list: a copy, with at most one byte changed. */
  private def derive(spec: String, base: Int => Array[Byte]): Array[Byte] =
    spec.split('/') match
      case Array(i) => base(i.toInt).clone()
      case Array(i, off, mask) =>
        val out = base(i.toInt).clone()
        out(off.toInt) = (out(off.toInt) ^ mask.toInt).toByte
        out
      case _ => fail(s"bad spec $spec")

  private def inputs(c: Case): (Array[Byte], Array[Byte], Array[Byte]) =
    val sig =
      if c.sig.startsWith("g") then corpus.garbage(c.sig.drop(1).toInt).clone()
      else derive(c.sig, s => corpus.sigs(s)._3)
    (derive(c.pk, k => corpus.keys(k)._2), derive(c.msg, corpus.msgs), sig)

  "the differential corpus" should "be the one SOURCE.md describes" taggedAs (UnitTest, CryptoTest) in {
    corpus.keys should have size 8
    corpus.msgs should have size 16
    corpus.sigs should have size 16
    corpus.garbage should have size 2
    corpus.cases should have size 226
    corpus.cases.count(_.accepted) shouldBe 16
    corpus.cases.filter(_.accepted).map(_.label).distinct shouldBe Vector("valid")
    corpus.keys.foreach { case (seed, pk) => (seed.length, pk.length) shouldBe (32, PublicKeySize) }
    corpus.sigs.foreach(_._3.length shouldBe SignatureSize)
    corpus.garbage.foreach(_.length shouldBe SignatureSize)
    // Every label the generator draws is present, so no class of tampering silently drops out on a regeneration.
    corpus.cases.map(_.label).distinct.sorted shouldBe Vector(
      "garbage",
      "msg_byte",
      "other_message",
      "pk_byte",
      "sig_bottom",
      "sig_byte",
      "sig_fors",
      "sig_middle",
      "sig_randomizer",
      "sig_top",
      "valid",
      "wrong_key"
    )
  }

  "LeanSphincs.verify" should "give the EthLib reference's answer on all 226 random cases" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val disagreements = corpus.cases.zipWithIndex.flatMap { case (c, i) =>
      val (pk, msg, sig) = inputs(c)
      val ours = LeanSphincs.verify(pk, msg, sig)
      Option.when(ours != Right(c.accepted))(
        s"case $i ${c.label} pk=${c.pk} msg=${c.msg} sig=${c.sig}: " +
          s"reference ${c.accepted}, fukuii $ours"
      )
    }
    disagreements shouldBe empty
  }

  "the reference signer" should "reproduce every EthLib public key and signature in the corpus" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // The test signer produces the fresh signatures LeanSphincsSpec tampers with; this pins it to the reference on
    // random seeds and messages, not only on the three known answers.
    corpus.keys.foreach { case (seed, pk) =>
      Hex.toHexString(LeanSphincsReferenceSigner.keyGen(seed).publicKey) shouldBe Hex.toHexString(pk)
    }
    corpus.sigs.foreach { case (k, m, sig) =>
      Hex.toHexString(LeanSphincsReferenceSigner.sign(corpus.keys(k)._1, corpus.msgs(m))) shouldBe
        Hex.toHexString(sig)
    }
  }
