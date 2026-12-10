package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.prng.FixedSecureRandom
import org.bouncycastle.crypto.signers.MLDSASigner
import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify

class Mldsa65VerifySpec extends AnyFunSuite with Matchers:
  import Mldsa65Vectors.*

  test("the examples retain the two published Core-Geth NIST cases", UnitTest, VMTest) {
    publishedNist.size shouldBe 2
  }

  publishedNist.foreach { vector =>
    test(s"NIST/${vector.name}", UnitTest, VMTest) {
      Mldsa65Verify.exec(vector.input) shouldBe Some(word(vector.sourceValid))
    }
  }

  test("a generated empty-message signature verifies and appended bytes change the message", UnitTest, VMTest) {
    val generator = new MLDSAKeyPairGenerator()
    generator.init(
      new MLDSAKeyGenerationParameters(
        new FixedSecureRandom(Array.tabulate[Byte](32)(_.toByte)),
        MLDSAParameters.ml_dsa_65
      )
    )
    val pair = generator.generateKeyPair()
    val publicKey = pair.getPublic match
      case key: MLDSAPublicKeyParameters => ByteString(key.getEncoded)
      case _                             => fail("unexpected ML-DSA public key type")
    val signer = new MLDSASigner()
    signer.init(true, pair.getPrivate)
    val input = publicKey ++ ByteString(signer.generateSignature())
    Mldsa65Verify.exec(input) shouldBe Some(word(true))
    Mldsa65Verify.exec(input ++ ByteString(0)) shouldBe Some(word(false))
  }

  test("truncated and malformed inputs return a full zero word", UnitTest, VMTest) {
    Seq(0, 1, 1951, 1952, 5260, 5261).foreach { size =>
      Mldsa65Verify.exec(ByteString(new Array[Byte](size))) shouldBe Some(word(false))
    }
  }

  test("modified key, signature, message and component framing are rejected", UnitTest, VMTest) {
    val valid = publishedNist.find(_.sourceValid).get.input
    Seq(0, 1952, 5261).foreach { offset =>
      Mldsa65Verify.exec(ByteString(valid.toArray.updated(offset, (valid(offset) ^ 1).toByte))) shouldBe Some(
        word(false)
      )
    }
    Mldsa65Verify.exec(valid.take(1952) ++ ByteString(0) ++ valid.drop(1952)) shouldBe Some(word(false))
    Mldsa65Verify.exec(valid.take(5260) ++ valid.drop(5261)) shouldBe Some(word(false))
    Mldsa65Verify.exec(valid ++ ByteString(0)) shouldBe Some(word(false))
  }

private[vm] object Mldsa65Vectors:
  final case class VerifyCase(name: String, input: ByteString, sourceValid: Boolean)

  def word(valid: Boolean): ByteString =
    ByteString(new Array[Byte](31)) ++ ByteString(if valid then 1.toByte else 0.toByte)

  private def text(value: JValue, key: String): String = (value \ key) match
    case JString(s) => s
    case _          => throw new IllegalArgumentException(s"missing fixture string $key")

  val publishedNist: List[VerifyCase] =
    val source = Source.fromResource("elysium/mldsa65_nist_acvp.json")
    try
      (parse(source.mkString) \ "tests").children.map { value =>
        require(text(value, "context").isEmpty, "the precompile uses an empty context")
        val expected = (value \ "expected") match
          case JBool(b) => b
          case _        => throw new IllegalArgumentException("missing fixture expected result")
        val input = Seq("publicKey", "signature", "message").map(text(value, _)).mkString
        VerifyCase(text(value, "name"), ByteString(Hex.decode(input)), expected)
      }
    finally source.close()
