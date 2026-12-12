package com.chipprbots.ethereum.vm

import java.util.concurrent.Executors

import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.sha256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify

/** Conformance of the ML-DSA-65 precompile (0x13) against the published FIPS 204 vectors and the reference clients.
  *
  * Three independent checks, each over the corpus under `src/test/resources/elysium/` (provenance in its README):
  *   - the source label: for a vector signed with the empty context and well-formed lengths, Wycheproof's or NIST
  *     ACVP's own verdict;
  *   - the differential: for every vector, the answer of the precompile body shared by core-geth #708 and go-ethereum
  *     #36324 (cloudflare/circl), recorded with the SHA-256 of the exact input in `oracle-outcomes.json` and
  *     `edge-cases.json` by `scripts/elysium/mldsa65-oracle`;
  *   - EIP-8355's own assets, restricted to VERIFY_MLDSA65.
  *
  * The precompile's input is `pk[1952] || sig[3309] || msg` with the empty context, so a vector signed under a
  * non-empty context must be rejected here even when its source marks it valid.
  */
class Mldsa65ConformanceSpec extends AnyFunSuite with Matchers:
  import Mldsa65Conformance.*
  import Mldsa65Vectors.word

  test("the corpus has the expected size and the oracle covers every vector exactly once", UnitTest, VMTest) {
    wycheproof.size shouldBe 210
    acvpSigVer.size shouldBe 15
    acvpSigGen.size shouldBe 30
    eip8355.size shouldBe 20
    edges.size shouldBe 23
    oracle.size shouldBe corpus.size
    corpus.map(_.key).toSet shouldBe oracle.keySet
  }

  test("every corpus input is byte-identical to the input the reference oracle ran", UnitTest, VMTest) {
    corpus.foreach { c =>
      withClue(s"${c.key}: ")(Hex.toHexString(sha256(c.input).toArray) shouldBe oracle(c.key).inputSha256)
    }
  }

  test("every Wycheproof and NIST ACVP vector matches core-geth #708 / go-ethereum #36324", UnitTest, VMTest) {
    corpus.foreach { c =>
      withClue(s"${c.key} (${c.comment}): ")(Mldsa65Verify.exec(c.input) shouldBe Some(word(oracle(c.key).valid)))
    }
  }

  test("well-formed empty-context vectors match their source's own verdict", UnitTest, VMTest) {
    val labelled = corpus.filter(c => c.ctxEmpty && c.wellFormed)
    labelled.size shouldBe 199
    labelled.count(_.label) shouldBe 79
    labelled.foreach { c =>
      withClue(s"${c.key} (${c.comment}): ")(Mldsa65Verify.exec(c.input) shouldBe Some(word(c.label)))
    }
  }

  test("a signature valid under a non-empty context is rejected: the context is fixed to empty", UnitTest, VMTest) {
    val contextual = corpus.filter(c => !c.ctxEmpty && c.label && c.wellFormed)
    contextual.size shouldBe 33
    contextual.foreach { c =>
      withClue(s"${c.key}: ")(Mldsa65Verify.exec(c.input) shouldBe Some(word(false)))
    }
  }

  test("a vector whose key or signature has the wrong length cannot shift the wire fields", UnitTest, VMTest) {
    val malformed = wycheproof.filter(!_.wellFormed)
    malformed should not be empty
    malformed.foreach { c =>
      withClue(s"${c.key} (${c.comment}): ")(Mldsa65Verify.exec(c.input) shouldBe Some(word(false)))
    }
  }

  test("EIP-8355 VERIFY_MLDSA65 assets: every output matches", UnitTest, VMTest) {
    eip8355.foreach { v =>
      withClue(s"${v.name}: ")(Mldsa65Verify.exec(v.input) shouldBe Some(v.expected))
    }
  }

  test("EVM edge cases: empty message, word boundaries, one byte short and over, framing", UnitTest, VMTest) {
    edges.foreach { e =>
      withClue(s"${e.name}: ")(Mldsa65Verify.exec(e.input) shouldBe Some(word(e.valid)))
    }
    edges.count(_.valid) shouldBe 9
  }

  test(
    "every result is exactly 32 bytes, so a caller can tell an absent precompile from a rejection",
    UnitTest,
    VMTest
  ) {
    (corpus.map(_.input) ++ edges.map(_.input) ++ eip8355.map(_.input)).foreach { input =>
      Mldsa65Verify.exec(input).map(_.length) shouldBe Some(32)
    }
  }

  test("gas follows the provisional core-geth #708 schedule and depends only on input length", UnitTest, VMTest) {
    def gas(input: ByteString) = Mldsa65Verify.gas(input, EtcForks.Spiral, EthForks.BeforeByzantium)
    (eip8355.map(_.input) ++ edges.map(_.input)).foreach { input =>
      val words = (BigInt((input.length - HeaderLength).max(0)) + 31) / 32
      gas(input) shouldBe CoreGeth708Base + CoreGeth708PerWord * words
      gas(ByteString(new Array[Byte](input.length))) shouldBe gas(input)
    }
  }

  test("gas diverges from EIP-8355's schedule only in its two constants", UnitTest, VMTest) {
    // EIP-8355 (ethereum/EIPs master) and go-ethereum #36324 charge 9000 + 6 per word for VERIFY_MLDSA65. This pins
    // the known difference so a change to either side is a deliberate edit here, not a silent drift.
    // The asset file's short-input case is priced for VERIFY_MLDSA44 (6500), so only the ML-DSA-65 entries are compared.
    val mldsa65 = eip8355.filter(_.name.contains("mldsa_65"))
    mldsa65.size shouldBe 19
    mldsa65.foreach { v =>
      val words = (BigInt((v.input.length - HeaderLength).max(0)) + 31) / 32
      v.eipGas shouldBe Eip8355Base + Eip8355PerWord * words
      Mldsa65Verify.gas(v.input, EtcForks.Spiral, EthForks.BeforeByzantium) shouldBe
        CoreGeth708Base + CoreGeth708PerWord * words
    }
  }

  test("concurrent verification gives the same answers: no signer state is shared", UnitTest, VMTest) {
    val pool = Executors.newFixedThreadPool(8)
    given ExecutionContext = ExecutionContext.fromExecutorService(pool)
    try
      val work = (corpus ++ corpus).map(c => Future(c.key -> Mldsa65Verify.exec(c.input)))
      Await.result(Future.sequence(work), 2.minutes).foreach { case (key, out) =>
        withClue(s"$key: ")(out shouldBe Some(word(oracle(key).valid)))
      }
    finally pool.shutdown()
  }

private[vm] object Mldsa65Conformance:
  val PublicKeyLength = 1952
  val SignatureLength = 3309
  val HeaderLength: Int = PublicKeyLength + SignatureLength

  val CoreGeth708Base: BigInt = 250000
  val CoreGeth708PerWord: BigInt = 12
  val Eip8355Base: BigInt = 9000
  val Eip8355PerWord: BigInt = 6

  final case class Case(
      source: String,
      id: String,
      comment: String,
      pk: ByteString,
      sig: ByteString,
      msg: ByteString,
      ctxEmpty: Boolean,
      label: Boolean
  ):
    def key: String = s"$source/$id"
    def input: ByteString = pk ++ sig ++ msg
    def wellFormed: Boolean = pk.length == PublicKeyLength && sig.length == SignatureLength

  final case class Outcome(inputSha256: String, valid: Boolean)
  final case class Edge(name: String, input: ByteString, valid: Boolean)
  final case class Eip8355Vector(name: String, input: ByteString, expected: ByteString, eipGas: BigInt)

  private def json(path: String): JValue =
    val source = Source.fromResource(s"elysium/$path")
    try parse(source.mkString)
    finally source.close()

  private def str(v: JValue, key: String): String = (v \ key) match
    case JString(s) => s
    case JNothing   => ""
    case other      => throw new IllegalArgumentException(s"$key: expected a string, found $other")

  private def bool(v: JValue, key: String): Boolean = (v \ key) match
    case JBool(b) => b
    case other    => throw new IllegalArgumentException(s"$key: expected a boolean, found $other")

  private def int(v: JValue, key: String): BigInt = (v \ key) match
    case JInt(n) => n
    case other   => throw new IllegalArgumentException(s"$key: expected an integer, found $other")

  private def hex(s: String): ByteString = ByteString(Hex.decode(s))

  lazy val wycheproof: List[Case] =
    (json("wycheproof/mldsa_65_verify_test.json") \ "testGroups").children.flatMap { group =>
      val pk = hex(str(group, "publicKey"))
      (group \ "tests").children.map { t =>
        Case(
          "wycheproof",
          s"mldsa_65_verify_test tcId ${int(t, "tcId")}",
          str(t, "comment"),
          pk,
          hex(str(t, "sig")),
          hex(str(t, "msg")),
          str(t, "ctx").isEmpty,
          str(t, "result") == "valid"
        )
      }
    }

  private def acvp(file: String, source: String, label: JValue => Boolean): List[Case] =
    (json(s"acvp/$file") \ "testGroups").children.flatMap { group =>
      (group \ "tests").children.map { t =>
        Case(
          source,
          s"tg ${int(group, "tgId")} tc ${int(t, "tcId")}",
          str(t, "reason"),
          hex(str(t, "pk")),
          hex(str(t, "signature")),
          hex(str(t, "message")),
          str(t, "context").isEmpty,
          label(t)
        )
      }
    }

  lazy val acvpSigVer: List[Case] =
    acvp("ML-DSA-sigVer-FIPS204-65-pure.json", "acvp-sigVer", bool(_, "testPassed"))
  lazy val acvpSigGen: List[Case] = acvp("ML-DSA-sigGen-FIPS204-65-pure.json", "acvp-sigGen", _ => true)

  lazy val corpus: List[Case] = wycheproof ++ acvpSigVer ++ acvpSigGen

  lazy val oracle: Map[String, Outcome] =
    val entries = json("oracle-outcomes.json").children.map { o =>
      s"${str(o, "source")}/${str(o, "id")}" -> Outcome(str(o, "inputSha256"), bool(o, "valid"))
    }
    require(entries.map(_._1).distinct.size == entries.size, "duplicate oracle key")
    entries.toMap

  lazy val edges: List[Edge] =
    json("edge-cases.json").children.map(e => Edge(str(e, "name"), hex(str(e, "input")), bool(e, "valid")))

  lazy val eip8355: List[Eip8355Vector] =
    json("eip-8355/test-vectors-mldsa65.json").children.map { v =>
      Eip8355Vector(str(v, "Name"), hex(str(v, "Input")), hex(str(v, "Expected")), int(v, "Gas"))
    }
