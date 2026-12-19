package com.chipprbots.ethereum.consensus.engine

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Block.toBlock
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 033 T007 slice P3: a frame transaction the pool admits reaches a built payload, byte for byte as the reference
  * builds it. Each fixture block's transactions go through the pool's local admission at the parent (the path of
  * eth_sendRawTransaction, `TxAdmission.validateLocal`) and the proposer's pool selection (`selectFromPool`), then the
  * payload builder ([[EngineApiService.buildBlockOnParent]]); the block must come out with execution-specs' hash
  * ([[EestBuilderReplay.rebuild]], `throughPool`).
  *
  * The vendored fixtures (`eest-regression/bogota-frame-pool.json`) are two tests-hegota-devnet@v0.1.0
  * `blockchain_tests` (EIP-8141 @ 2a8d5a46), each one block holding one self-relay frame transaction from a sender
  * without code, with a secp256k1 proof frame and the default code's `self_verify`:
  *   - `eip8141_frame_transactions/proof_frames/default_code_gas[exact]`: `self_verify` with exactly the 100 gas of its
  *     warm access to the sender;
  *   - `eip7851_code_controlled_delegation/setselfdelegate/the_delegate_is_cold_in_the_next_frame`: a SENDER frame runs
  *     the default code's set-delegate (EIP-7851), a second frame the new delegate.
  *
  * Since slice P5 the local admission simulates a prefix that runs code (a sender with code, a contract verifier) with
  * the node's `FramePrefixSimulator`, so those tests are admitted and built too, or refused by a trace rule.
  *
  * With `EEST_FIXTURES` set, the second test does the same for every Bogotá test whose one block holds one frame
  * transaction: the pool may refuse it only by its own policy (a prefix the public mempool does not recognise or caps,
  * or one this slice does not take yet), never as invalid; and every one it admits builds to the fixture's hash. On a
  * release it knows (`KnownCorpora`, by its `.meta/index.json` root hash) the counts must be the release's exactly, so
  * a broad over-refusal fails. A single-block fixture whose block does not decode fails the run when the block is
  * expected valid, and is reported when it is expected rejected. The other direction: every Bogotá test whose one
  * REJECTED block holds one frame transaction puts it to the pool, which must refuse it, or, if it admits it, the
  * lenient build (what engine_forkchoiceUpdated runs) must leave it out of a payload that imports
  * ([[EestBuilderReplay.throughPoolAndLenientBuild]]). `EEST_FILTER` narrows the files, and then no count is checked.
  */
class EngineApiFramePoolBuildSpec extends AnyFlatSpec with Matchers:

  private def setting(name: String): Option[String] =
    sys.props.get(s"eest.${name.toLowerCase}").orElse(sys.env.get(s"EEST_$name")).filter(_.nonEmpty)

  private def vendoredFixtures: List[(String, JValue)] =
    val source = Source.fromResource("eest-regression/bogota-frame-pool.json")
    try
      parse(source.mkString) match
        case JObject(tests) => tests
        case other          => fail(s"not a fixture file: ${other.getClass}")
    finally source.close()

  // The vendored fixtures are hegota-devnet-0's (EIP-8141 @ 2a8d5a46): their proof frames carry `key (32) || msg (32)`,
  // no claim at all under EIP-8141 @ d2bd6d42 (B-1008). Re-vendored from the hegota-devnet-1 fixtures, the test is on
  // again; until then the test below pins that the pool refuses them, as invalid, for their claim.
  "A frame transaction the pool admits" should "be selected and built into the fixture's block" taggedAs (
    UnitTest,
    ConsensusTest
  ) ignore {
    val fixtures = vendoredFixtures
    fixtures should have size 2
    fixtures.foreach { case (name, t) =>
      val outcome = EestBuilderReplay.rebuild(t, throughPool = true)
      withClue(s"$name: ")(outcome.divergences shouldBe empty)
      outcome.blocksRebuilt shouldBe 1
    }
  }

  "A hegota-devnet-0 frame transaction" should "be refused by the pool for its 64-byte claim at d2bd6d42" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fixtures = vendoredFixtures
    fixtures should have size 2
    fixtures.foreach { case (name, t) =>
      val outcome = EestBuilderReplay.rebuild(t, throughPool = true)
      withClue(s"$name: ") {
        outcome.divergences.headOption.getOrElse("") should include(
          "the pool refuses tx 0: invalid frame transaction: frame 0: claim key length 0 not in 32..64"
        )
      }
    }
  }

  /** The pool's refusals that are its policy (EIP-8141 "Mempool"), not a judgement that the transaction is invalid. */
  private val PolicyRefusals = Seq(
    "unrecognized frame validation prefix",
    "frame validation prefix exceeds gas limit",
    "frame transaction not supported by this pool yet",
    // slice P5: a simulated prefix that breaks a trace rule ("Validation Trace Rules", "Banned Opcodes")
    "frame validation trace violation"
  )

  /** Corpora this spec knows the counts of, by the `root_hash` of their `.meta/index.json` (the hash of every fixture
    * in the release): (tests with one frame transaction, admitted and built, refused by policy), with no `EEST_FILTER`.
    * A broad over-refusal by the pool moves a count, and the run fails.
    */
  private val KnownCorpora: Map[String, (String, Int, Int, Int)] = Map(
    // slice P3: 113 admitted, 9,414 refused; slice P5 (prefixes that run code simulated): 146, 9,381
    "0x861c49191a89286a4682242aab40c5ea95c17f741374d0195c3dd0d81375c6df" ->
      ("tests-hegota-devnet@v0.1.0", 9_527, 146, 9_381)
  )

  /** What the admitted count must at least be for a release this spec does not know (tests-hegota-devnet@v0.1.0's). */
  private val AdmittedFloor = 146

  /** The release under `root` (the `blockchain_tests` directory), by its `.meta/index.json` root hash. The index of a
    * release is hundreds of megabytes and `root_hash` is its first key, so only its head is read: parsing the whole
    * file would cost the run more heap than the corpus does.
    */
  private def corpusRootHash(root: Path): Option[String] =
    Seq(root.resolve(".meta/index.json"), root.getParent.resolve(".meta/index.json"))
      .find(Files.isRegularFile(_))
      .flatMap { index =>
        val head = Using.resource(Files.newInputStream(index))(in => new String(in.readNBytes(4096), "UTF-8"))
        RootHashField.findFirstMatchIn(head).map(_.group(1))
      }

  private val RootHashField = """"root_hash":\s*"(0x[0-9a-fA-F]+)"""".r

  /** A test of the corpus, by its one block: what this spec does with it. */
  private enum Kind:
    /** One block, accepted, with one frame transaction: admitted and built, or refused by policy. */
    case Valid

    /** One block, rejected (`expectException`), with one frame transaction: refused, or left out of a payload. */
    case Invalid

    /** One block whose RLP does not decode; `rejected` when the fixture expects the block to be rejected. */
    case Undecodable(rejected: Boolean, why: String)
    case Other

  private def kindOf(t: JValue): Kind =
    t \ "blocks" match
      case JArray(List(b)) =>
        val rejected = (b \ "expectException").toOption.isDefined
        Try(Hex.decode((b \ "rlp").values.toString.stripPrefix("0x")).toBlock) match
          case scala.util.Failure(e) => Kind.Undecodable(rejected, e.toString)
          case scala.util.Success(block) =>
            block.body.transactionList match
              case Seq(stx) if stx.tx.isInstanceOf[FrameTransaction] => if rejected then Kind.Invalid else Kind.Valid
              case _                                                 => Kind.Other
      case _ => Kind.Other

  it should "be admitted or refused by policy only, and built to the reference's hash, across the fixture corpus" taggedAs (
    EthereumTest,
    SlowTest,
    ConsensusTest
  ) in {
    val root = setting("FIXTURES").map(Paths.get(_)).getOrElse(cancel("no corpus configured: set EEST_FIXTURES"))
    val filter = setting("FILTER").map(_.r)
    val files: Seq[Path] = Using.resource(Files.walk(root)) { walk =>
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".json"))
        .filter(p => root.relativize(p).toString.contains("for_bogota/"))
        .filter(p => filter.forall(_.findFirstIn(root.relativize(p).toString).isDefined))
        .toSeq
        .sortBy(_.toString)
    }

    final case class Result(test: String, outcome: EestBuilderReplay.Outcome)
    final case class InvalidResult(test: String, outcome: EestBuilderReplay.InvalidTxOutcome)
    final case class Undecodable(test: String, rejected: Boolean, why: String)
    val results = new ConcurrentLinkedQueue[Result]()
    val invalidResults = new ConcurrentLinkedQueue[InvalidResult]()
    val undecodable = new ConcurrentLinkedQueue[Undecodable]()
    val counter = new java.util.concurrent.atomic.AtomicInteger()
    val pool = Executors.newFixedThreadPool(
      Runtime.getRuntime.availableProcessors,
      (r: Runnable) => new Thread(null, r, s"frame-pool-build-${counter.incrementAndGet()}", 64L * 1024 * 1024)
    )
    files.foreach { file =>
      pool.execute { () =>
        parse(Files.readString(file)) match
          case JObject(tests) =>
            tests.foreach { case (name, t) =>
              kindOf(t) match
                case Kind.Valid =>
                  val outcome =
                    try EestBuilderReplay.rebuild(t, throughPool = true)
                    catch case e: Throwable => EestBuilderReplay.Outcome(0, Seq(s"threw $e"))
                  results.add(Result(name, outcome))
                case Kind.Invalid =>
                  val outcome =
                    try EestBuilderReplay.throughPoolAndLenientBuild(t)
                    catch case e: Throwable => EestBuilderReplay.InvalidTxOutcome.Wrong(s"threw $e")
                  invalidResults.add(InvalidResult(name, outcome))
                case Kind.Undecodable(rejected, why) => undecodable.add(Undecodable(name, rejected, why))
                case Kind.Other                      => ()
            }
          case _ => ()
      }
    }
    pool.shutdown()
    pool.awaitTermination(4, TimeUnit.HOURS) shouldBe true

    // A fixture whose block does not decode is neither counted nor checked: one the fixture expects to be valid is a
    // decoder gap, and fails the run. One it expects rejected may be malformed on purpose, and is only reported.
    val notDecoded = undecodable.asScala.toSeq
    val (rejectedUndecodable, acceptedUndecodable) = notDecoded.partition(_.rejected)
    info(
      s"single-block fixtures whose block does not decode: ${acceptedUndecodable.size} expected valid, " +
        s"${rejectedUndecodable.size} expected rejected"
    )
    withClue(acceptedUndecodable.take(20).map(u => s"${u.test}: ${u.why}").mkString("\n")) {
      acceptedUndecodable shouldBe empty
    }

    val all = results.asScala.toSeq
    def refusedByPolicy(r: Result) =
      // A refused block is not built, so the replay also reports the head it did not reach; the refusal is the first.
      r.outcome.divergences match
        case Seq(d, rest*) =>
          d.contains("the pool refuses tx 0:") && PolicyRefusals.exists(d.contains) && rest.forall(
            _.startsWith("head ")
          )
        case _ => false
    val built = all.filter(_.outcome.divergences.isEmpty)
    val policy = all.filter(refusedByPolicy)
    val wrong = all.filterNot(r => r.outcome.divergences.isEmpty || refusedByPolicy(r))
    info(s"${all.size} tests with one frame tx: ${built.size} admitted and built, ${policy.size} refused by policy")
    PolicyRefusals.foreach { p =>
      info(s"  $p: ${policy.count(_.outcome.divergences.head.contains(p))}")
    }
    // The refusals a later slice may lift, or a trace rule (slice P5), are few: each is named, with its reason
    Seq("frame transaction not supported by this pool yet", "frame validation trace violation").foreach { p =>
      policy.filter(_.outcome.divergences.head.contains(p)).sortBy(_.test).take(20).foreach { r =>
        info(s"    ${r.test}: ${r.outcome.divergences.head.dropWhile(_ != ':').drop(2)}")
      }
    }
    withClue(wrong.take(20).map(r => s"${r.test}: ${r.outcome.divergences.mkString("; ")}").mkString("\n")) {
      wrong shouldBe empty
    }
    built should not be empty

    // The other direction: a frame transaction in a block execution-specs rejects.
    import EestBuilderReplay.InvalidTxOutcome
    val invalid = invalidResults.asScala.toSeq
    val refused = invalid.collect { case InvalidResult(_, InvalidTxOutcome.Refused(why)) => why }
    val notSelected = invalid.count(_.outcome == InvalidTxOutcome.NotSelected)
    val leftOut = invalid.count(_.outcome == InvalidTxOutcome.LeftOutByBuild)
    val invalidWrong = invalid.collect { case InvalidResult(test, InvalidTxOutcome.Wrong(why)) => s"$test: $why" }
    info(
      s"${invalid.size} rejected blocks with one frame tx: ${refused.size} refused by the pool, ${notSelected} " +
        s"admitted and not selected, ${leftOut} admitted and left out by the lenient build, ${invalidWrong.size} wrong"
    )
    // the refusal's text up to its first colon: the reason, without the transaction's numbers
    refused.groupBy(_.takeWhile(_ != ':')).toSeq.sortBy(-_._2.size).foreach { (reason, n) =>
      info(s"  refused: $reason: ${n.size}")
    }
    withClue(invalidWrong.take(20).mkString("\n")) {
      invalidWrong shouldBe empty
    }

    // A floor on what the pool admits, so a broad over-refusal fails rather than passing as policy.
    if filter.isDefined then info("EEST_FILTER is set: the corpus counts are not checked")
    else
      corpusRootHash(root).flatMap(KnownCorpora.get) match
        case Some((release, tests, admitted, byPolicy)) =>
          info(s"corpus: $release")
          (all.size, built.size, policy.size) shouldBe ((tests, admitted, byPolicy))
        case None =>
          info(s"corpus: not a release this spec knows; admitted must be at least $AdmittedFloor")
          built.size should be >= AdmittedFloor
  }
