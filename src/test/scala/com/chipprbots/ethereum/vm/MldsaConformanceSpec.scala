package com.chipprbots.ethereum.vm

import java.util.concurrent.Executors

import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.io.Source
import scala.util.Random

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.sha256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa44Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa87Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.MldsaVerify

/** Conformance of the ML-DSA precompiles (0x12, 0x13, 0x14) against the published FIPS 204 vectors, EIP-8355 and the
  * reference implementation, for each of the three parameter sets.
  *
  * Three independent checks, each over the corpus under `src/test/resources/elysium/` (provenance in its README):
  *   - the source label: for a vector signed with the empty context and well-formed lengths, Wycheproof's or NIST
  *     ACVP's own verdict;
  *   - the differential: for every vector, the answer of go-ethereum #36324's precompile body (cloudflare/circl; core-
  *     geth #708 shares it for ML-DSA-65), recorded with the SHA-256 of the exact input in `oracle-outcomes-*.json` and
  *     `edge-cases-*.json` by `scripts/elysium/mldsa-oracle`;
  *   - EIP-8355's own assets: output and gas.
  *
  * The precompile's input is `pk || sig || msg` with the empty context, so a vector signed under a non-empty context
  * must be rejected here even when its source marks it valid.
  */
class MldsaConformanceSpec extends AnyFunSuite with Matchers:
  import MldsaConformance.*
  import Mldsa65Vectors.word

  List(
    // The counts pin the corpus: a vector lost in a regeneration fails here, not silently.
    Corpus("44", Mldsa44Verify, 1312, 2420, 6500, Counts(wycheproof = 180, labelled = 170, labelledValid = 77, 19)),
    Corpus("65", Mldsa65Verify, 1952, 3309, 9000, Counts(wycheproof = 210, labelled = 199, labelledValid = 79, 19)),
    Corpus("87", Mldsa87Verify, 2592, 4627, 13500, Counts(wycheproof = 241, labelled = 230, labelledValid = 71, 21))
  ).foreach(conformance)

  private def conformance(set: Corpus): Unit =
    import set.*

    def check(name: String)(body: => Any): Unit = test(s"ML-DSA-${set.name}: $name", UnitTest, VMTest)(body)

    def gas(input: ByteString): BigInt = precompile.gas(input, EtcForks.Spiral, EthForks.BeforeByzantium)

    def eip8355Gas(input: ByteString): BigInt =
      baseGas + 6 * ((BigInt((input.length - headerLength).max(0)) + 31) / 32)

    check("the corpus has the expected size and the oracle covers every vector exactly once") {
      wycheproof.size shouldBe counts.wycheproof
      acvpSigVer.size shouldBe 15
      acvpSigGen.size shouldBe 30
      eip8355.size shouldBe counts.eip8355 + 1 // the short-input entry, shared by the three sets
      edges.size shouldBe 23
      oracle.size shouldBe cases.size
      cases.map(_.key).toSet shouldBe oracle.keySet
    }

    check("every corpus input is byte-identical to the input the reference oracle ran") {
      cases.foreach { c =>
        withClue(s"${c.key}: ")(Hex.toHexString(sha256(c.input).toArray) shouldBe oracle(c.key).inputSha256)
      }
    }

    check("every Wycheproof and NIST ACVP vector matches the reference precompile") {
      cases.foreach { c =>
        withClue(s"${c.key} (${c.comment}): ")(precompile.exec(c.input) shouldBe Some(word(oracle(c.key).valid)))
      }
    }

    check("well-formed empty-context vectors match their source's own verdict") {
      val labelled = cases.filter(c => c.ctxEmpty && wellFormed(c))
      labelled.size shouldBe counts.labelled
      labelled.count(_.label) shouldBe counts.labelledValid
      labelled.foreach { c =>
        withClue(s"${c.key} (${c.comment}): ")(precompile.exec(c.input) shouldBe Some(word(c.label)))
      }
    }

    check("a signature valid under a non-empty context is rejected: the context is fixed to empty") {
      val contextual = cases.filter(c => !c.ctxEmpty && c.label && wellFormed(c))
      contextual.size shouldBe 33
      contextual.foreach(c => withClue(s"${c.key}: ")(precompile.exec(c.input) shouldBe Some(word(false))))
    }

    check("a vector whose key or signature has the wrong length cannot shift the wire fields") {
      val malformed = wycheproof.filterNot(wellFormed)
      malformed.size shouldBe 7
      malformed.foreach { c =>
        withClue(s"${c.key} (${c.comment}): ")(precompile.exec(c.input) shouldBe Some(word(false)))
      }
    }

    check("EIP-8355's assets: every output and every gas cost matches") {
      eip8355.foreach { v =>
        withClue(s"${v.name}: ")(precompile.exec(v.input) shouldBe Some(v.expected))
      }
      // The short-input entry is priced for VERIFY_MLDSA44 (6500), so the other two sets skip its gas.
      val priced = eip8355.filter(v => v.name.contains(s"mldsa_${set.name}_") || set.name == "44")
      priced.size shouldBe (if set.name == "44" then counts.eip8355 + 1 else counts.eip8355)
      priced.foreach(v => withClue(s"${v.name}: ")(gas(v.input) shouldBe v.eipGas))
    }

    check("EVM edge cases: empty message, word boundaries, one byte short and over, framing") {
      edges.foreach(e => withClue(s"${e.name}: ")(precompile.exec(e.input) shouldBe Some(word(e.valid))))
      edges.count(_.valid) shouldBe 9
    }

    check("gas is EIP-8355's base plus 6 per message word, and depends only on the input length") {
      (cases.map(_.input) ++ edges.map(_.input)).foreach { input =>
        gas(input) shouldBe eip8355Gas(input)
        gas(ByteString(new Array[Byte](input.length))) shouldBe gas(input)
      }
    }

    check("arbitrary bytes of any length answer a 32-byte zero word and never throw") {
      val random = new Random(8355)
      val lengths = Seq(0, 1, publicKeyLength, headerLength - 1) ++ Seq.fill(100)(headerLength + random.nextInt(100))
      lengths.foreach { length =>
        val input = new Array[Byte](length)
        random.nextBytes(input)
        withClue(s"$length bytes: ")(precompile.exec(ByteString(input)) shouldBe Some(word(false)))
      }
    }

    check("concurrent verification gives the same answers: no signer state is shared") {
      val pool = Executors.newFixedThreadPool(8)
      given ExecutionContext = ExecutionContext.fromExecutorService(pool)
      try
        val work = (cases ++ cases).map(c => Future(c.key -> precompile.exec(c.input)))
        Await.result(Future.sequence(work), 2.minutes).foreach { case (key, out) =>
          withClue(s"$key: ")(out shouldBe Some(word(oracle(key).valid)))
        }
      finally pool.shutdown()
    }

  test("a signature of one parameter set is rejected by the other two precompiles", UnitTest, VMTest) {
    val precompiles = List("44" -> Mldsa44Verify, "65" -> Mldsa65Verify, "87" -> Mldsa87Verify)
    for
      (name, own) <- precompiles
      valid = readEdges(name).filter(_.valid)
      (otherName, other) <- precompiles if otherName != name
      edge <- valid
    do
      own.exec(edge.input) shouldBe Some(word(true))
      withClue(s"ML-DSA-$name '${edge.name}' at ML-DSA-$otherName: ")(
        other.exec(edge.input) shouldBe Some(word(false))
      )
  }

private[vm] object MldsaConformance:
  /** Sizes of one parameter set's corpus: Wycheproof's cases, the empty-context well-formed vectors whose own label is
    * checked, how many of those are valid, and EIP-8355's entries for the set.
    */
  final case class Counts(wycheproof: Int, labelled: Int, labelledValid: Int, eip8355: Int)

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

  final case class Outcome(inputSha256: String, valid: Boolean)
  final case class Edge(name: String, input: ByteString, valid: Boolean)
  final case class Eip8355Vector(name: String, input: ByteString, expected: ByteString, eipGas: BigInt)

  final case class Corpus(
      name: String,
      precompile: MldsaVerify,
      publicKeyLength: Int,
      signatureLength: Int,
      baseGas: BigInt,
      counts: Counts
  ):
    val headerLength: Int = publicKeyLength + signatureLength

    def wellFormed(c: Case): Boolean = c.pk.length == publicKeyLength && c.sig.length == signatureLength

    lazy val wycheproof: List[Case] =
      (json(s"wycheproof/mldsa_${name}_verify_test.json") \ "testGroups").children.flatMap { group =>
        val pk = hex(str(group, "publicKey"))
        (group \ "tests").children.map { t =>
          Case(
            "wycheproof",
            s"mldsa_${name}_verify_test tcId ${int(t, "tcId")}",
            str(t, "comment"),
            pk,
            hex(str(t, "sig")),
            hex(str(t, "msg")),
            str(t, "ctx").isEmpty,
            str(t, "result") == "valid"
          )
        }
      }

    private def acvp(mode: String, label: JValue => Boolean): List[Case] =
      (json(s"acvp/ML-DSA-$mode-FIPS204-$name-pure.json") \ "testGroups").children.flatMap { group =>
        (group \ "tests").children.map { t =>
          Case(
            s"acvp-$mode",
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

    lazy val acvpSigVer: List[Case] = acvp("sigVer", bool(_, "testPassed"))
    lazy val acvpSigGen: List[Case] = acvp("sigGen", _ => true)

    lazy val cases: List[Case] = wycheproof ++ acvpSigVer ++ acvpSigGen

    lazy val oracle: Map[String, Outcome] =
      val entries = json(s"oracle-outcomes-$name.json").children.map { o =>
        s"${str(o, "source")}/${str(o, "id")}" -> Outcome(str(o, "inputSha256"), bool(o, "valid"))
      }
      require(entries.map(_._1).distinct.size == entries.size, "duplicate oracle key")
      entries.toMap

    lazy val edges: List[Edge] = readEdges(name)

    lazy val eip8355: List[Eip8355Vector] =
      json(s"eip-8355/test-vectors-mldsa$name.json").children.map { v =>
        Eip8355Vector(str(v, "Name"), hex(str(v, "Input")), hex(str(v, "Expected")), int(v, "Gas"))
      }

  def readEdges(name: String): List[Edge] =
    json(s"edge-cases-$name.json").children.map(e => Edge(str(e, "name"), hex(str(e, "input")), bool(e, "valid")))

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
