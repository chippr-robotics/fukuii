package com.chipprbots.ethereum.jsonrpc.conformance

import java.io.File

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*

import cats.effect.unsafe.IORuntime

import org.json4s.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.HashOutcome
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.IntermediateRootsRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.ledger.AfterTransactions
import com.chipprbots.ethereum.ledger.rootOnceSaved
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** B-609: the debug tracers against execution-apis' conformance vectors for `debug_traceCall`,
  * `debug_traceTransaction`, `debug_traceBlockByHash` and `debug_traceBlockByNumber` (execution-apis #855, #986, #1009,
  * #919 and #1040, merged 2026-11-30, `tests/<method>/<name>.io` copied verbatim to `src/test/resources/rpc-compat/`).
  *
  * The node is the execution-apis test chain ([[RpcCompatNode]]); each vector goes through `JsonRpcController` as
  * hive's rpc-compat simulator sends it, and is compared as hive compares it ([[RpcCompatVectors.mismatch]]: error
  * messages dropped when both sides are errors). A `speconly` vector is a schema check in hive, which fukuii does not
  * load, so it is held here to the fixture's own response as well (geth's), which hive does not do, less the text the
  * spec leaves to the client; a speconly vector that cannot be held to it is listed in `schemaOnly` with the reason.
  */
class DebugTraceConformanceSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit
  private given IORuntime = IORuntime.global

  private lazy val node = new RpcCompatNode
  private lazy val head = node.importChain()

  private val methods =
    Seq("debug_traceBlockByHash", "debug_traceBlockByNumber", "debug_traceCall", "debug_traceTransaction")

  private def vectorFiles(method: String): Seq[String] =
    val dir = new File(getClass.getClassLoader.getResource(RpcCompatNode.Resources + method).toURI)
    dir.list().filter(_.endsWith(".io")).sorted.toSeq.map(f => s"$method/${f.stripSuffix(".io")}")

  private def call(request: JValue): JValue =
    val req = JsonRpcRequest(
      (request \ "jsonrpc").values.toString,
      (request \ "method").values.toString,
      (request \ "params").toOption.collect { case a: JArray => a },
      (request \ "id").toOption
    )
    RpcCompatVectors.wire(node.controller.handleRequest(req).unsafeRunSync())

  /** The text a speconly vector leaves to the client: a callTracer or struct-logger `error` other than the one the spec
    * fixes ("execution reverted"), and a `revertReason` that decodes a Panic. Everything else is compared.
    */
  private def withoutClientText(v: JValue): JValue = v.transformField {
    case ("error", JString(text)) if text != "execution reverted" => ("error", JString("<client text>"))
    case ("revertReason", JString(text)) if text.toLowerCase.startsWith("panic") =>
      ("revertReason", JString("<client text>"))
  }

  private def show(v: JValue): String = if v == JNothing then "<absent>" else compact(render(v))

  /** The leaves at which the two differ, as `path: actual / expected`, at most `limit`. */
  private def leafDiffs(path: String, actual: JValue, expected: JValue, limit: Int = 12): List[String] =
    (actual, expected) match
      case (JObject(a), JObject(e)) =>
        val am = a.toMap
        val em = e.toMap
        (am.keySet ++ em.keySet).toList.sorted
          .flatMap { k =>
            leafDiffs(s"$path.$k", am.getOrElse(k, JNothing), em.getOrElse(k, JNothing), limit)
          }
          .take(limit)
      case (JArray(a), JArray(e)) =>
        val common = a.zip(e).zipWithIndex.flatMap { case ((x, y), i) => leafDiffs(s"$path[$i]", x, y, limit) }
        (common ++ Option.when(a.size != e.size)(s"$path: ${a.size} elements / ${e.size} expected")).take(limit)
      case _ if actual == expected => Nil
      case _                       => List(s"$path: ${show(actual)} / ${show(expected)}")

  private val dataGas =
    "the call/trace path leaves out the EIP-7623/7976 calldata floor in result.gas; block execution charges it (BlockPreparator 559-601). Tracked as B-613"

  /** `speconly` vectors whose response differs from the fixture's own, with why. hive checks the ones whose file
    * carries a validation script (a `diff` against the fixture, error texts aside) and only the schema of the rest;
    * these are the rest. Kept exact: a vector that now matches the fixture fails until it is removed.
    */
  private val schemaOnly: Map[String, String] = Map(
    "debug_traceCall/trace-call-omitted-block" -> dataGas,
    "debug_traceCall/trace-call-opcode-default" -> dataGas
  )

  for method <- methods; name <- vectorFiles(method) do
    it should s"answer $name as the execution-apis vector does" taggedAs (UnitTest, RPCTest, SlowTest) in {
      head
      val vector = RpcCompatVectors.read(RpcCompatNode.resource(name + ".io"))
      val answered = vector.exchanges.map { case (request, expected) => (call(request), expected) }
      // what hive checks
      val hive = answered.flatMap { case (actual, expected) => RpcCompatVectors.mismatch(vector, actual, expected) }
      withClue(s"$name (${vector.comment}) against hive:\n")(hive shouldBe empty)
      // a speconly vector is a schema check in hive; here it is held to the fixture's own response as well, less the
      // text the spec leaves to the client
      val mismatches = answered.flatMap { case (actual, expected) =>
        val (a, e) = RpcCompatVectors.redactErrorMessages(actual, expected)
        val (na, ne) = if vector.specOnly then (withoutClientText(a), withoutClientText(e)) else (a, e)
        leafDiffs("$", na, ne)
      }
      schemaOnly.get(name) match
        case Some(reason) =>
          withClue(s"$name now matches the fixture; remove it from schemaOnly ($reason)")(
            mismatches should not be empty
          )
        case None =>
          withClue(s"$name (${vector.comment}):\n  ${mismatches.mkString("\n  ")}\n")(mismatches shouldBe empty)
    }

  // B-1271: go-ethereum made this chain, from Frontier to Amsterdam, and the node imported it with its receipts and its
  // roots checked. A trace of any of its transactions ends as the receipt does.
  it should "trace every transaction of the chain to its receipt's gas and status" taggedAs (
    UnitTest,
    RPCTest,
    SlowTest
  ) in {
    head
    def ask(method: String, params: JValue*): JValue =
      call(
        JObject(
          "jsonrpc" -> JString("2.0"),
          "id" -> JInt(1),
          "method" -> JString(method),
          "params" -> JArray(params.toList)
        )
      ) \ "result"
    val callTracer = JObject("tracer" -> JString("callTracer"))
    var traced = 0
    RpcCompatNode.blocks.filter(_.body.transactionList.nonEmpty).foreach { block =>
      val number = JString("0x" + block.header.number.value.toString(16))
      withClue(s"block ${block.header.number.value}: ") {
        val receipts = ask("eth_getBlockReceipts", number).children
        val traces = ask("debug_traceBlockByNumber", number, callTracer).children.map(_ \ "result")
        traces.map(_ \ "gasUsed") shouldBe receipts.map(_ \ "gasUsed")
        receipts.map(_ \ "status").zip(traces).foreach {
          case (JNothing, _)   => () // before EIP-658
          case (status, trace) => (status == JString("0x0")) shouldBe ((trace \ "error") != JNothing)
        }
        traced += traces.size
      }
    }
    traced should be > 40
  }

  // The roots in these headers, and in the receipts before Byzantium, are go-ethereum's.
  "debug_intermediateRoots" should "end at the root of a go-ethereum header, once what follows the transactions is done" taggedAs (
    UnitTest,
    RPCTest,
    SlowTest
  ) in {
    head
    given BlockchainConfig = RpcCompatNode.chainConfig
    var atHeader, afterwards, atReceipts = 0
    RpcCompatNode.blocks.filter(_.body.transactionList.nonEmpty).foreach { block =>
      withClue(s"block ${block.header.number.value}: ") {
        val header = block.header
        val roots = node.debugTracingService
          .intermediateRoots(IntermediateRootsRequest(header.hash.value))
          .unsafeRunSync()
          .fold(e => fail(e.message), _.roots)
        roots should have size block.body.transactionList.size
        val receipts = node.blockchainReader.getReceiptsByHash(header.hash).get.map(_.postTransactionStateHash)
        val inReceipts = receipts.collect { case HashOutcome(root) => root }
        if inReceipts.nonEmpty then
          roots shouldBe inReceipts
          atReceipts += 1
        // proof of stake pays no reward, and the request queues are not written where nothing is queued
        if header.isPoS && block.body.withdrawals.forall(_.isEmpty) && roots.last == header.stateRoot.value then
          atHeader += 1
        else
          val stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(header, block.body.transactionList)
          val parent = node.blockchainReader.getBlockHeaderByHash(header.parentHash).get
          StateRead.scoped {
            val last = node.stxLedger.advanceWorldToTx(header, stxs, stxs.size, parent)
            last.rootOnceSaved shouldBe roots.last
            AfterTransactions(block, node.mining.blockPreparator, last).rootOnceSaved shouldBe header.stateRoot.value
          }
          afterwards += 1
      }
    }
    info(s"at the header $atHeader, once finished $afterwards, at the receipts $atReceipts")
    atHeader should be > 0
    afterwards should be > 0
  }
