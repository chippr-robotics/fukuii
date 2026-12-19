package com.chipprbots.ethereum.crypto.leansphincs

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*
import com.chipprbots.ethereum.testing.Tags.*

/** leanSPHINCS against the lean-sphincs reference on random inputs (watchword rule 5).
  *
  * `crypto/src/test/resources/leansphincs/lean-sphincs-27c690a4/differential.txt` holds what `evm/sphincs.py` at
  * [[LeanSphincsParams.SpecCommit]] (the Python port of Spec.lean) answered for verify cases drawn from a fixed seed: 8
  * reference signatures under 4 random standard-profile keys, each valid and tampered (two random byte flips, one in
  * each section of the signature, a byte of the message's first 32 and of its last 8, the key's other message, another
  * key, a byte of `P` and of the root), and 2 random strings. Its SOURCE.md records the exact command.
  *
  * The tampered inputs are not stored: a case names its base key, message and signature, and an optional
  * `offset/xormask` the generator applied before asking the reference. Rebuilding them here is one XOR, so the bytes
  * fukuii verifies are the bytes the reference verified.
  */
class LeanSphincsDifferentialSpec extends AnyFlatSpec with Matchers:

  private val resource = "leansphincs/lean-sphincs-27c690a4/differential.txt"

  final private case class Case(label: String, pk: String, msg: String, sig: String, accepted: Boolean)

  final private case class Corpus(
      keys: IndexedSeq[(Array[Byte], Array[Byte])],
      msgs: IndexedSeq[Array[Byte]],
      sigs: IndexedSeq[(Int, Int, Array[Byte])],
      garbage: IndexedSeq[Array[Byte]],
      cases: IndexedSeq[Case]
  )

  private lazy val corpus: Corpus =
    val src = Source.fromResource(resource)
    val lines =
      try src.getLines().filterNot(l => l.isEmpty || l.startsWith("#")).map(_.split(' ').toVector).toVector
      finally src.close()
    def rows(tag: String): IndexedSeq[IndexedSeq[String]] =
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
              case "1"   => true
              case "0"   => false
              case other => fail(s"bad answer $other")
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
    corpus.keys should have size 4
    corpus.msgs should have size 8
    corpus.sigs should have size 8
    corpus.garbage should have size 2
    corpus.cases should have size 8 * 22 + 2
    corpus.cases.count(_.accepted) shouldBe 8
    corpus.cases.filter(_.accepted).map(_.label).distinct shouldBe Vector("valid")
    corpus.keys.foreach { case (seed, pk) => (seed.length, pk.length) shouldBe (32, PublicKeySize) }
    corpus.msgs.foreach(_.length shouldBe MessageLen)
    corpus.sigs.foreach(_._3.length shouldBe SignatureSize)
    corpus.garbage.foreach(_.length shouldBe SignatureSize)
    // Every label the generator draws is present, so no class of tampering silently drops out on a regeneration.
    val sections = Seq("randomizer", "fors_secret", "fors_path", "fors_last_tree") ++
      (0 until 3).flatMap(l => Seq(s"l${l}_counter", s"l${l}_chain", s"l${l}_path"))
    corpus.cases.map(_.label).distinct.sorted shouldBe (Seq(
      "garbage",
      "msg_byte",
      "msg_tail",
      "other_message",
      "pk_root_byte",
      "pk_seed_byte",
      "sig_byte",
      "valid",
      "wrong_key"
    ) ++ sections.map("sig_" + _)).sorted
  }

  "LeanSphincs.verify" should "give the sphincs.py reference's answer on every random case" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val disagreements = corpus.cases.zipWithIndex.flatMap { case (c, i) =>
      val (pk, msg, sig) = inputs(c)
      val ours = LeanSphincs.verify(pk, msg, sig)
      Option.when(ours != Right(c.accepted))(
        s"case $i ${c.label} pk=${c.pk} msg=${c.msg} sig=${c.sig}: reference ${c.accepted}, fukuii $ours"
      )
    }
    disagreements shouldBe empty
  }

  "the reference signer" should "reproduce every sphincs.py public key and signature in the corpus" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // The test signer is pinned to the reference on random seeds and messages, not only on Spec.lean's vector.
    val keys = corpus.keys.map((seed, _) => LeanSphincsReferenceSigner.keygen(seed))
    keys.zip(corpus.keys).foreach { case (sk, (_, pk)) => Hex.toHexString(sk.publicKey) shouldBe Hex.toHexString(pk) }
    corpus.sigs.foreach { case (k, m, sig) =>
      Hex.toHexString(LeanSphincsReferenceSigner.sign(keys(k), corpus.msgs(m))) shouldBe Hex.toHexString(sig)
    }
  }
