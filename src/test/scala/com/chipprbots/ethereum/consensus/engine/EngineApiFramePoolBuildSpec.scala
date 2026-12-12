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
  * With `EEST_FIXTURES` set, the second test does the same for every Bogotá test whose one block holds one frame
  * transaction: the pool may refuse it only by its own policy (a prefix the public mempool does not recognise or caps,
  * or one this slice does not take yet), never as invalid; and every one it admits builds to the fixture's hash.
  * `EEST_FILTER` narrows the files.
  */
class EngineApiFramePoolBuildSpec extends AnyFlatSpec with Matchers:

  private def setting(name: String): Option[String] =
    sys.props.get(s"eest.${name.toLowerCase}").orElse(sys.env.get(s"EEST_$name")).filter(_.nonEmpty)

  "A frame transaction the pool admits" should "be selected and built into the fixture's block" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val source = Source.fromResource("eest-regression/bogota-frame-pool.json")
    val fixtures =
      try
        parse(source.mkString) match
          case JObject(tests) => tests
          case other          => fail(s"not a fixture file: ${other.getClass}")
      finally source.close()
    fixtures should have size 2
    fixtures.foreach { case (name, t) =>
      val outcome = EestBuilderReplay.rebuild(t, throughPool = true)
      withClue(s"$name: ")(outcome.divergences shouldBe empty)
      outcome.blocksRebuilt shouldBe 1
    }
  }

  /** The pool's refusals that are its policy (EIP-8141 "Mempool"), not a judgement that the transaction is invalid. */
  private val PolicyRefusals = Seq(
    "unrecognized frame validation prefix",
    "frame validation prefix exceeds gas limit",
    "frame transaction not supported by this pool yet"
  )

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
    def oneFrameTx(t: JValue): Boolean =
      t \ "blocks" match
        case JArray(List(b)) if (b \ "expectException").toOption.isEmpty =>
          Try(Hex.decode((b \ "rlp").values.toString.stripPrefix("0x")).toBlock).toOption.exists { block =>
            block.body.transactionList match
              case Seq(stx) => stx.tx.isInstanceOf[FrameTransaction]
              case _        => false
          }
        case _ => false

    final case class Result(test: String, outcome: EestBuilderReplay.Outcome)
    val results = new ConcurrentLinkedQueue[Result]()
    val counter = new java.util.concurrent.atomic.AtomicInteger()
    val pool = Executors.newFixedThreadPool(
      Runtime.getRuntime.availableProcessors,
      (r: Runnable) => new Thread(null, r, s"frame-pool-build-${counter.incrementAndGet()}", 64L * 1024 * 1024)
    )
    files.foreach { file =>
      pool.execute { () =>
        parse(Files.readString(file)) match
          case JObject(tests) =>
            tests.filter((_, t) => oneFrameTx(t)).foreach { case (name, t) =>
              val outcome =
                try EestBuilderReplay.rebuild(t, throughPool = true)
                catch case e: Throwable => EestBuilderReplay.Outcome(0, Seq(s"threw $e"))
              results.add(Result(name, outcome))
            }
          case _ => ()
      }
    }
    pool.shutdown()
    pool.awaitTermination(4, TimeUnit.HOURS) shouldBe true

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
    withClue(wrong.take(20).map(r => s"${r.test}: ${r.outcome.divergences.mkString("; ")}").mkString("\n")) {
      wrong shouldBe empty
    }
    built should not be empty
  }
