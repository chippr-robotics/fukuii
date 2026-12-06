package com.chipprbots.ethereum.crypto.leansphincs

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*
import com.chipprbots.ethereum.testing.Tags.*

/** leanSPHINCS against the ethereum/EthLib known answers at commit f0e41b61 (EIP-8141 PR-12714 @ 75fa26cc's pin), read
  * verbatim from `crypto/src/test/resources/leansphincs/ethlib-f0e41b61/` (provenance in its SOURCE.md).
  *
  *   - 26 `verify` cases: 3 accepted, 19 rejected (one changed input each), 4 malformed lengths (EthLib `null`).
  *   - 2 `key_gen` and 3 `sign` cases, through the test-only reference signer: they check the hash, the address layout
  *     and the tree order the verifier shares with the signer, end to end.
  *   - Negative cases beyond the vectors (watchword rule 2): a valid signature over another message, under another key,
  *     one byte too long or short, and a flipped bit in every 16-byte field and every counter of a fresh signature.
  */
class LeanSphincsSpec extends AnyFlatSpec with Matchers:

  private val dir = "leansphincs/ethlib-f0e41b61"

  /** The YAML is EthLib's dumper output: `key: '0x…'` lines and `output: true|false|null|'0x…'`. */
  private def readCase(handler: String, name: String): Map[String, String] =
    val src = Source.fromResource(s"$dir/$handler/$name.yaml")
    try
      src
        .getLines()
        .map(_.trim)
        .filter(_.contains(": "))
        .map { line =>
          val (k, v) = line.splitAt(line.indexOf(": "))
          k -> v.drop(2).stripPrefix("'").stripSuffix("'")
        }
        .toMap
    finally src.close()

  private def bytes(hex: String): Array[Byte] = Hex.decode(hex.stripPrefix("0x"))

  private val verifyCases = Seq(
    "valid_known_answer" -> Some(true),
    "valid_zero_message" -> Some(true),
    "valid_zero_seed" -> Some(true),
    "zeroed_top_last_sibling" -> Some(false),
    "zeroed_fors_secret" -> Some(false),
    "wrong_message" -> Some(false),
    "tampered_randomizer" -> Some(false),
    "tampered_fors_secret" -> Some(false),
    "tampered_fors_path_node" -> Some(false),
    "tampered_bottom_counter" -> Some(false),
    "tampered_bottom_chain_value" -> Some(false),
    "tampered_bottom_sibling" -> Some(false),
    "tampered_middle_counter" -> Some(false),
    "tampered_middle_chain_value" -> Some(false),
    "tampered_middle_sibling" -> Some(false),
    "tampered_top_counter" -> Some(false),
    "tampered_top_chain_value" -> Some(false),
    "tampered_top_sibling" -> Some(false),
    "tampered_top_last_sibling" -> Some(false),
    "wrong_pk_seed" -> Some(false),
    "wrong_root" -> Some(false),
    "other_key" -> Some(false),
    "short_public_key" -> None,
    "short_message" -> None,
    "short_signature" -> None,
    "long_signature" -> None
  )

  "LeanSphincsParams" should "give the sizes EIP-8141 fixes (7740-byte signature, 32-byte key)" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    SignatureSize shouldBe 7740
    PublicKeySize shouldBe 32
    DigestBytes shouldBe 34
    LeanSphincs.TopOffset shouldBe 6552
  }

  "LeanSphincs.verify" should "match all 26 EthLib verify vectors" taggedAs (UnitTest, CryptoTest) in {
    verifyCases.foreach { case (name, expected) =>
      val c = readCase("verify", s"verify_$name")
      c("output") shouldBe expected.fold("null")(_.toString)
      val result = LeanSphincs.verify(bytes(c("public_key")), bytes(c("message")), bytes(c("signature")))
      withClue(name)(result.toOption shouldBe expected)
    }
  }

  "the reference signer" should "reproduce the EthLib key_gen known answers" taggedAs (UnitTest, CryptoTest) in {
    Seq("key_gen_known_answer", "key_gen_zero_seed").foreach { name =>
      val c = readCase("key_gen", name)
      Hex.toHexString(LeanSphincsReferenceSigner.keyGen(bytes(c("seed"))).publicKey) shouldBe c("output").drop(2)
    }
  }

  it should "reproduce the EthLib sign known answers, which verify" taggedAs (UnitTest, CryptoTest) in {
    val keys = Map(
      "sign_known_answer" -> "key_gen_known_answer",
      "sign_zero_message" -> "key_gen_known_answer",
      "sign_zero_seed" -> "key_gen_zero_seed"
    )
    keys.foreach { case (name, keyCase) =>
      val c = readCase("sign", name)
      val sig = LeanSphincsReferenceSigner.sign(bytes(c("seed")), bytes(c("message")))
      Hex.toHexString(sig) shouldBe c("output").drop(2)
      val pk = bytes(readCase("key_gen", keyCase)("output"))
      LeanSphincs.verify(pk, bytes(c("message")), sig) shouldBe Right(true)
    }
  }

  "negative vectors" should "reject wrong message, wrong key, wrong lengths and every tampered field" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val seed = Array.tabulate[Byte](32)(i => (i * 13 + 5).toByte)
    val msg = Array.tabulate[Byte](32)(i => (255 - i).toByte)
    val pk = LeanSphincsReferenceSigner.keyGen(seed).publicKey
    val sig = LeanSphincsReferenceSigner.sign(seed, msg)
    LeanSphincs.verify(pk, msg, sig) shouldBe Right(true)

    val otherMsg = msg.clone(); otherMsg(31) = (otherMsg(31) ^ 0x80).toByte
    LeanSphincs.verify(pk, otherMsg, sig) shouldBe Right(false)
    val otherPk = LeanSphincsReferenceSigner.keyGen(Array.fill[Byte](32)(7)).publicKey
    LeanSphincs.verify(otherPk, msg, sig) shouldBe Right(false)

    LeanSphincs.verify(pk, msg, sig :+ 0.toByte) shouldBe Left(LeanSphincsError.BadSignatureSize(7741))
    LeanSphincs.verify(pk, msg, sig.dropRight(1)) shouldBe Left(LeanSphincsError.BadSignatureSize(7739))
    LeanSphincs.verify(pk :+ 0.toByte, msg, sig) shouldBe Left(LeanSphincsError.BadPublicKeySize(33))
    LeanSphincs.verify(pk, msg.drop(1), sig) shouldBe Left(LeanSphincsError.BadMessageSize(31))

    // A flipped bit every 16 bytes across the whole signature, plus one in the last byte of each layer's 4-byte counter;
    // a strongly unforgeable scheme accepts none of them. Up to the bottom layer (offset 4240) the stride lands on the
    // first byte of each field. From there each layer's 4-byte counter shifts the fields off the stride, so it lands
    // part-way into each field (12 bytes into the bottom layer's, 8 into the middle's, 4 into the top's). The stride hits
    // the bottom counter at 4240; the middle and top counters are hit only by the explicit `+ 3` flips. Every 16-byte
    // field still takes exactly one flip.
    val fieldStarts = (0 until SignatureSize by N) ++
      Seq(LeanSphincs.BottomOffset, LeanSphincs.MiddleOffset, LeanSphincs.TopOffset).map(_ + 3)
    fieldStarts.foreach { at =>
      val tampered = sig.clone()
      tampered(at) = (tampered(at) ^ 1).toByte
      withClue(s"flip at $at")(LeanSphincs.verify(pk, msg, tampered) shouldBe Right(false))
    }
  }
