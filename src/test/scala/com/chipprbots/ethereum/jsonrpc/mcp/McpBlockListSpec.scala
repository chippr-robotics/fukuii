package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.kernel.Deferred
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** `get_block` with `from_block` or `to_block` (B-1311): a row a block, and the totals of the range. */
class McpBlockListSpec extends AnyFlatSpec with Matchers:

  private val Start = 1700000000L

  /** A block as the tests give it: its header's figures, how many transactions, and how long after its parent. */
  final private case class B(
      gas: Long = 0,
      txs: Int = 0,
      extra: HeaderExtraFields = HefEmpty,
      after: Long = 13,
      limit: Long = 1000000
  )

  private val transaction = SignedTransaction(
    LegacyTransaction(0, GasPrice(1), GasAmount(21000), Some(Address(1)), 0, ByteString.empty),
    ECDSASignature(1, 1, 0)
  )

  private def london(fee: BigInt): HeaderExtraFields = HefPostOlympia(fee)
  private def cancun(fee: BigInt, blobGas: BigInt): HeaderExtraFields =
    HefPostCancun(fee, ByteString(new Array[Byte](32)), blobGas, 0, ByteString(new Array[Byte](32)))

  /** The genesis, of time 0, and `blocks` from number 1 on, each the child of the one before. */
  private class Chain(blocks: Seq[B], config: BlockchainConfig = McpTestConfigs.etc) extends EphemBlockchainTestSetup:
    val headers: Vector[BlockHeader] = blocks.zipWithIndex
      .foldLeft(
        (Vector(Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(0), unixTimestamp = Timestamp(0))), Start)
      ) { case ((made, time), (b, i)) =>
        val next = Fixtures.Blocks.ValidBlock.header.copy(
          number = BlockNumber(i + 1),
          parentHash = made.last.hash,
          gasUsed = GasAmount(b.gas),
          gasLimit = GasAmount(b.limit),
          unixTimestamp = Timestamp(time + b.after),
          extraFields = b.extra
        )
        (made :+ next, time + b.after)
      }
      ._1
    headers.zip(B() +: blocks).foreach { (header, b) =>
      blockchainWriter.storeBlock(Block(header, BlockBody(Seq.fill(b.txs)(transaction), Nil))).commit()
    }
    best(headers.last)

    private val storages = storagesInstance.storages

    private def best(h: BlockHeader): Unit =
      storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(h.hash.value, h.number.value)).commit()

    /** `count` more blocks on the head. */
    def grow(count: Int): Unit =
      (1 to count).foldLeft(headers.last) { (parent, _) =>
        val next = parent.copy(number = BlockNumber(parent.number.value + 1), parentHash = parent.hash)
        blockchainWriter.storeBlock(Block(next, BlockBody(Nil, Nil))).commit()
        best(next)
        next
      }: Unit

    /** A reader that lacks the headers of the numbers `gone` names. */
    def reader(gone: BigInt => Boolean = _ => false): BlockchainReader = new BlockchainReader(
      storages.blockHeadersStorage,
      storages.blockBodiesStorage,
      storages.blockNumberMappingStorage,
      storages.receiptStorage,
      storages.appStateStorage,
      storages.chainWeightStorage,
      storages.blockAccessListStorage
    ):
      override def getBlockHeaderByNumber(number: BigInt): Option[BlockHeader] =
        if gone(number) then None else super.getBlockHeaderByNumber(number)

    def dropBodies(from: Int, to: Int): Unit =
      (from to to).foreach(n => storages.blockBodiesStorage.remove(headers(n).hash.value).commit())
      storages.appStateStorage.putHistoryEarliest(BigInt(to + 1)).commit()
      val _ = storages.appStateStorage.historyRange.refresh()

    def deps(from: BlockchainReader = reader()): McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = from,
      blockchainConfig = config,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storages.transactionMappingStorage,
      scheduler = null
    )

    def get(args: (String, JValue)*): McpAnswer = ask(deps(), args*)

  private def ask(deps: McpDependencies, args: (String, JValue)*): McpAnswer =
    McpToolRegistry.executeTool("get_block", Some(JObject(args.toList)), deps)(using Timeout(3.seconds)).unsafeRunSync()

  private def s(n: Long): JValue = JString(n.toString)
  private def range(from: Long, to: Long): List[(String, JValue)] = List("from_block" -> s(from), "to_block" -> s(to))

  private def json(a: McpAnswer): JValue = a.structured.get
  private def numbers(a: McpAnswer): List[BigInt] =
    (json(a) \ "blocks").children.map(r => (r \ "number").asInstanceOf[JInt].num)
  private def total(a: McpAnswer, figure: String, end: String): (JValue, JValue, List[BigInt]) =
    val e = json(a) \ "totals" \ figure \ end
    (e \ "value", e \ "blockCount", (e \ "blocks").children.map(_.asInstanceOf[JInt].num))

  /** Both halves have every row and note. */
  private def agrees(a: McpAnswer): McpAnswer =
    // the text's words for the head, a unit before the next figure, and a field the structure leaves out
    val labels = Set(
      "Seconds Since Parent",
      "s ago, hash",
      "wei in block",
      "wei in blocks",
      "wei, blob gas",
      "transactions unknown, gas",
      "the same in",
      "wei, the same in"
    )
    AnswerProse.unexplained(a.text, json(a), labels) shouldBe empty
    (json(a) \ "notes").children.foreach(n => a.text should include(s"\n- ${n.values}"))
    (json(a) \ "blocks").children.foreach { row =>
      // a field that is not there is None among the values
      val v = row.values.asInstanceOf[Map[String, Any]].filter(_._2 != None)
      val line = a.text.linesIterator.find(_.startsWith(s"  Block ${v("number")}: ")).get
      line should include(v("time").toString)
      line should include(s"gas ${v("gasUsed")} of ${v("gasLimit")}")
      line should include(v.get("transactions").fold("transactions unknown")(n => s"$n tx"))
      v.get("secondsSinceParent").foreach(g => line should include(s"(+$g s)"))
      v.get("percentFull").foreach(p => line should include(s"($p%)"))
      v.get("baseFeeWei").fold((line should not).include("base fee"))(f => line should include(s"base fee $f wei"))
      v.get("blobGasUsed").fold((line should not).include("blob"))(g => line should include(s"blob gas $g"))
    }
    a.text.linesIterator.count(_.startsWith("  Block ")) shouldBe (json(a) \ "blocks").children.size
    a.text.length should be <= McpAnswer.MaxChars
    compact(render(json(a))).length should be <= McpAnswer.MaxChars
    a

  "get_block over a range" should "give a row a block of Ethereum Classic before a base fee, newest first, and totals" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq(B(42000, 2), B(0, 0, after = 30), B(105000, 5, after = 2), B(21000, 1)))
    val out = agrees(chain.get(range(1, 4)*))
    numbers(out) shouldBe List(4, 3, 2, 1)
    out.text should startWith("Blocks 1 to 4, newest first (best block 4")
    val first = (json(out) \ "blocks").children.last
    first \ "transactions" shouldBe JInt(2)
    first \ "percentFull" shouldBe JString("4.2")
    first \ "baseFeeWei" shouldBe JNothing
    first \ "blobGasUsed" shouldBe JNothing
    // the genesis has the time 0, from which nothing is measured
    first \ "secondsSinceParent" shouldBe JNothing
    json(out) \ "totals" \ "transactions" shouldBe JInt(8)
    json(out) \ "totals" \ "emptyBlocks" shouldBe JInt(1)
    total(out, "gasUsed", "highest") shouldBe ((JInt(105000), JInt(1), List(3)))
    total(out, "gasUsed", "lowest") shouldBe ((JInt(0), JInt(1), List(2)))
    total(out, "transactionCount", "highest") shouldBe ((JInt(5), JInt(1), List(3)))
    total(out, "secondsSinceParent", "longest") shouldBe ((JInt(30), JInt(1), List(2)))
    total(out, "secondsSinceParent", "shortest") shouldBe ((JInt(2), JInt(1), List(3)))
    json(out) \ "totals" \ "baseFeeWei" shouldBe JNothing
    out.text should include("None of these blocks has a base fee")
    (out.text should not).include("Amsterdam")
    json(out) \ "complete" shouldBe JBool(true)
    json(out) \ "next" shouldBe JNothing
  }

  it should "show a base fee of 0, one that is there and none, and say how many blocks lack one" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq(B(), B(extra = london(0)), B(extra = london(9)), B(extra = london(7), limit = 0)))
    val out = agrees(chain.get(range(1, 4)*))
    (json(out) \ "blocks").children.map(_ \ "baseFeeWei") shouldBe
      List(JString("7"), JString("9"), JString("0"), JNothing)
    (json(out) \ "blocks").children.head \ "percentFull" shouldBe JNothing
    total(out, "baseFeeWei", "highest") shouldBe ((JString("9"), JInt(1), List(3)))
    total(out, "baseFeeWei", "lowest") shouldBe ((JString("0"), JInt(1), List(2)))
    out.text should include("1 of these blocks has no base fee, and is not")
  }

  it should "give blob gas of Ethereum, and say from Amsterdam on what its gas used is" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq(B(21000, 1, cancun(8, 131072)), B(0, 0, cancun(7, 0))), McpTestConfigs.eth)
    val out = agrees(chain.get(range(1, 2)*))
    (json(out) \ "blocks").children.map(_ \ "blobGasUsed") shouldBe List(JInt(0), JInt(131072))
    out.text should include("Gas used is the header's figure")
    (out.text should not).include("EIP-7778")
    val later =
      McpTestConfigs.eth.copy(forkTimestamps = McpTestConfigs.eth.forkTimestamps.copy(amsterdamTimestamp = Some(1)))
    agrees(new Chain(Seq(B(extra = cancun(7, 0))), later).get("to_block" -> s(1))).text should include("EIP-7778")
  }

  it should "name a few of the blocks that tie, and count them all" taggedAs (UnitTest, RPCTest) in {
    val out = agrees(new Chain(Seq.fill(12)(B()) :+ B(gas = 5)).get(range(1, 13)*))
    total(out, "gasUsed", "lowest") shouldBe ((JInt(0), JInt(12), List(12, 11, 10, 9, 8)))
    out.text should include("lowest 0 in blocks 12, 11, 10, 9, 8 and 7 more")
  }

  it should "say once what every block has the same" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(B(extra = london(7))))
    val same = agrees(chain.get(range(1, 3)*))
    total(same, "gasUsed", "all") shouldBe ((JInt(0), JInt(3), List(3, 2, 1)))
    json(same) \ "totals" \ "gasUsed" \ "highest" shouldBe JNothing
    same.text should include("Gas Used: 0, the same in 3 blocks")
    same.text should include("Base Fee: 7 wei, the same in 3 blocks")
    (same.text should not).include("highest")
    val one = agrees(chain.get(range(2, 2)*))
    total(one, "baseFeeWei", "all") shouldBe ((JString("7"), JInt(1), List(2)))
    one.text should include("Base Fee: 7 wei in block 2")
    (one.text should not).include("lowest")
  }

  it should "page without skipping or repeating, with the totals of all that was read" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.tabulate(11)(n => B(gas = (n + 1) * 100L)))
    var args: List[(String, JValue)] = range(2, 11) :+ ("limit" -> JInt(3))
    var seen = List.empty[BigInt]
    var pages = 0
    while args.nonEmpty do
      val out = agrees(chain.get(args*))
      // the last page reads block 2 alone, and tells its gas once
      total(out, "gasUsed", if json(out) \ "totals" \ "headers" == JInt(1) then "all" else "lowest")._3 shouldBe List(2)
      seen ++= numbers(out)
      pages += 1
      args = json(out) \ "next" match
        case JObject(fields) => fields
        case _               => Nil
    seen shouldBe (2 to 11).reverse.map(BigInt(_))
    pages shouldBe 4
    val first = chain.get(range(2, 11) :+ ("limit" -> JInt(3))*)
    json(first) \ "fromBlock" shouldBe JInt(9)
    json(first) \ "totals" \ "fromBlock" shouldBe JInt(2)
    total(first, "gasUsed", "highest")._3 shouldBe List(11)
  }

  it should "list the latest blocks by default, as many as limit" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(60)(B()))
    numbers(chain.get("to_block" -> JString("latest"))) shouldBe (11 to 60).reverse.map(BigInt(_))
    numbers(chain.get("to_block" -> JString("latest"), "limit" -> JInt(2))) shouldBe List(60, 59)
    numbers(chain.get("from_block" -> s(58))) shouldBe List(60, 59, 58)
    // one block without a range is get_block as it was
    chain.get("block" -> s(3)).text should startWith("Block #3:")
  }

  it should "claim nothing of blocks whose headers are not here, and name them" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.tabulate(9)(n => B(gas = n + 1L)))
    val out = agrees(ask(chain.deps(chain.reader(n => n == 2 || n == 3 || n == 7)), range(1, 9)*))
    numbers(out) shouldBe List(9, 8, 6, 5, 4, 1)
    json(out) \ "notHeld" \ "headers" \ "count" shouldBe JInt(3)
    out.text should include("says nothing of them: 7, 2 to 3")
    json(out) \ "totals" \ "headers" shouldBe JInt(6)
    // no time is measured over a hole
    (json(out) \ "blocks").children(1) \ "secondsSinceParent" shouldBe JNothing
    json(out) \ "complete" shouldBe JBool(false)
    val none = agrees(ask(chain.deps(chain.reader(_ < 9)), range(1, 5)*))
    numbers(none) shouldBe Nil
    none.text should include("Totals, blocks 1 to 5: none")
    json(none) \ "totals" \ "gasUsed" shouldBe JNothing
  }

  it should "keep the header's figures where a body is missing, and count no transactions of it" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq.tabulate(5)(n => B(gas = (n + 1) * 100L, txs = n + 1)))
    chain.dropBodies(1, 2)
    val out = agrees(chain.get(range(1, 5)*))
    (json(out) \ "blocks").children.map(_ \ "transactions") shouldBe
      List(JInt(5), JInt(4), JInt(3), JNothing, JNothing)
    json(out) \ "totals" \ "transactions" shouldBe JInt(12)
    json(out) \ "totals" \ "blocksWithBody" shouldBe JInt(3)
    total(out, "transactionCount", "lowest")._3 shouldBe List(3)
    total(out, "gasUsed", "lowest")._3 shouldBe List(1)
    json(out) \ "notHeld" \ "heldFromBlock" shouldBe JInt(3)
    out.text should include("not known or counted: 1 to 2")
    json(out) \ "complete" shouldBe JBool(false)
    val bare = agrees(chain.get(range(1, 2)*))
    bare.text should include("transactions unknown")
    json(bare) \ "totals" \ "transactions" shouldBe JNothing
    json(bare) \ "totals" \ "emptyBlocks" shouldBe JNothing
  }

  it should "stop at the most blocks, and at the time limit between blocks, and say where to go on" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chain = new Chain(Seq.fill(McpBlockList.MaxBlocks + 5)(B()))
    val long = agrees(chain.get(range(1, McpBlockList.MaxBlocks + 5) :+ ("limit" -> JInt(1))*))
    json(long) \ "totals" \ "fromBlock" shouldBe JInt(6)
    long.text should include("Blocks 1 to 5 were not read and are not in the totals")
    json(long) \ "next" \ "to_block" shouldBe JString((McpBlockList.MaxBlocks + 4).toString)

    var ticks = 0
    val clock = IO { ticks += 1; if ticks > 4 then 1.hour else Duration.Zero }
    val slow = agrees(
      McpBlockList
        .execute(Some(JObject(range(1, 20))), chain.deps(), 50, 200, clock)
        .unsafeRunSync()
    )
    numbers(slow) shouldBe List(20, 19, 18)
    json(slow) \ "next" \ "to_block" shouldBe JString("17")
    json(slow) \ "complete" shouldBe JBool(false)
    // the clock is past its limit at once: a block is read all the same
    var first = true
    val late = IO {
      if first then
        first = false; Duration.Zero
      else 1.hour
    }
    numbers(McpBlockList.execute(Some(JObject(range(1, 20))), chain.deps(), 50, 200, late).unsafeRunSync()) shouldBe
      List(20)
  }

  it should "be refused as BUSY where as many reads as may run already do" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(B()))
    val refused = Semaphore[IO](0)
      .flatMap(McpBlockList.execute(Some(JObject(range(1, 1))), chain.deps(), 50, 200, IO.monotonic, _))
      .attempt
      .unsafeRunSync()
    refused.left.toOption.get.asInstanceOf[McpToolError].code shouldBe McpErrorCode.Busy
  }

  it should "read every block once by either way on, the rows by next and the totals by unread" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val blocks = 2 * McpBlockList.MaxBlocks + 105
    val chain = new Chain(Seq.tabulate(blocks)(n => B(gas = n % 7, txs = n % 3)))
    def follow(field: String, limit: Int): List[McpAnswer] =
      List.unfold(Option(range(1, blocks) :+ ("limit" -> JInt(limit)))) {
        _.map { args =>
          val out = agrees(chain.get(args*))
          out -> (json(out) \ field match
            case JObject(fields) => Some(fields)
            case _               => None
          )
        }
      }
    def sum(answers: List[McpAnswer], figure: String): BigInt =
      answers.map(a => (json(a) \ "totals" \ figure).asInstanceOf[JInt].num).sum

    val rows = follow("next", 200).flatMap(numbers)
    rows shouldBe (1 to blocks).reverse.map(BigInt(_))

    val totals = follow("unread", 1)
    totals.size shouldBe 3
    sum(totals, "headers") shouldBe blocks
    sum(totals, "transactions") shouldBe (0 until blocks).map(_ % 3).sum
    sum(totals, "emptyBlocks") shouldBe (0 until blocks).count(_ % 3 == 0)
    totals.head.text should include(s"next (to_block ${blocks - 1}) continues the rows and unread (to_block 1105)")
    // where every block that was read has a line, the two are one call
    val whole = chain.get(range(1, McpBlockList.MaxBlocks) :+ ("limit" -> JInt(200))*)
    json(whole) \ "unread" shouldBe JNothing
    val clock = IO.ref(0).flatMap { ticks =>
      McpBlockList
        .execute(
          Some(JObject(range(1, 20))),
          chain.deps(),
          50,
          200,
          ticks.getAndUpdate(_ + 1).map(n => if n > 3 then 1.hour else Duration.Zero)
        )
    }
    val stopped = agrees(clock.unsafeRunSync())
    json(stopped) \ "unread" shouldBe json(stopped) \ "next"
    stopped.text should include("next and unread are the same call here")
  }

  it should "neither skip nor repeat a block where the head moves between two pages" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(10)(B()))
    val first = chain.get("to_block" -> JString("latest"), "from_block" -> s(3), "limit" -> JInt(3))
    chain.grow(5)
    val rest = (json(first) \ "next").asInstanceOf[JObject].obj
    numbers(first) shouldBe List(10, 9, 8)
    numbers(chain.get(rest.filterNot(_._1 == "limit") :+ ("limit" -> JInt(200))*)) shouldBe (3 to 7).reverse.map(
      BigInt(_)
    )
  }

  it should "refuse a from_block above the head" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(B()))
    the[McpArgumentError].thrownBy(chain.get("from_block" -> s(9))).getMessage should include(
      "from_block 9 is above to_block 3"
    )
  }

  it should "take the names block takes for its bounds" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(5)(B()), McpTestConfigs.eth)
    val named = McpNodeFacts(checkpoints = () => Checkpoints(Some(chain.headers(4)), Some(chain.headers(2))))
    val out = ask(chain.deps().copy(facts = named), "from_block" -> JString("finalized"), "to_block" -> JString("safe"))
    numbers(out) shouldBe List(4, 3, 2)
    numbers(chain.get("from_block" -> JString("earliest"), "to_block" -> s(1))) shouldBe List(1, 0)
    val work = the[McpToolError].thrownBy(new Chain(Seq(B())).get("to_block" -> JString("safe")))
    work.getMessage should include("the chain is proof of work")
  }

  it should "leave find_transactions BUSY while two lists run" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq(B()))
    val test = for
      permits <- Semaphore[IO](FindTransactionsTool.MaxSearches.toLong)
      go <- Deferred[IO, Unit]
      begun <- Semaphore[IO](0)
      // the clock is first read once a list has its permit
      list = McpBlockList.execute(
        Some(JObject(range(1, 1))),
        chain.deps(),
        50,
        200,
        begun.release *> go.get *> IO.monotonic,
        permits
      )
      running <- list.start.replicateA(FindTransactionsTool.MaxSearches)
      _ <- begun.acquireN(FindTransactionsTool.MaxSearches.toLong)
      refused <- FindTransactionsTool
        .find(Some(JObject("type" -> JInt(0))), chain.deps(), IO.monotonic, permits)
        .attempt
      _ <- go.complete(())
      _ <- running.foldLeft(IO.unit)((all, one) => all <* one.joinWithNever)
    yield refused.left.toOption.get.asInstanceOf[McpToolError].code shouldBe McpErrorCode.Busy
    test.timeout(30.seconds).unsafeRunSync()
  }

  it should "refuse bad input" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(B()))
    def why(args: (String, JValue)*): String = the[McpArgumentError].thrownBy(chain.get(args*)).getMessage
    why(range(3, 1)*) should include("from_block 3 is above to_block 1")
    why("to_block" -> s(4)) should include("above the best block, 3")
    why("from_block" -> JString("soon")) should include("not a block")
    why("to_block" -> s(2), "limit" -> JInt(0)) should include("1 to 200")
    why("to_block" -> s(2), "limit" -> JInt(201)) should include("1 to 200")
    why("to_block" -> s(2), "block" -> s(1)) should include("takes no block")
    why("to_block" -> s(2), "time" -> s(Start)) should include("takes no time")
    why("to_block" -> s(2), "offset" -> JInt(1)) should include("takes no offset")
    why("to_block" -> s(2), "transactions" -> JBool(true)) should include("takes no transactions=true")
    numbers(chain.get("to_block" -> s(2), "transactions" -> JBool(false))) shouldBe List(2, 1, 0)
  }

  it should "refuse a bound that is no string inside the IO" taggedAs (UnitTest, RPCTest) in {
    val io = GetBlockTool.execute(Some(JObject("to_block" -> JBool(true))), new Chain(Seq(B())).deps())
    io.attempt.unsafeRunSync().left.toOption.get shouldBe a[McpArgumentError]
  }

  it should "be BUSY where the chain changes under the read" taggedAs (UnitTest, RPCTest) in {
    val chain = new Chain(Seq.fill(3)(B()))
    val storages = chain.storagesInstance.storages
    val other = new BlockchainReader(
      storages.blockHeadersStorage,
      storages.blockBodiesStorage,
      storages.blockNumberMappingStorage,
      storages.receiptStorage,
      storages.appStateStorage,
      storages.chainWeightStorage,
      storages.blockAccessListStorage
    ):
      override def getBlockHeaderByNumber(number: BigInt): Option[BlockHeader] =
        val found = super.getBlockHeaderByNumber(number)
        if number == 2 then found.map(_.copy(extraData = ByteString("another"))) else found
    the[McpToolError].thrownBy(ask(chain.deps(other), range(1, 3)*)).code shouldBe McpErrorCode.Busy
  }

  it should "keep the longest answer within what a client takes" taggedAs (UnitTest, RPCTest) in {
    val huge = BigInt(2).pow(62)
    val chain = new Chain(
      Seq.tabulate(400)(n =>
        B(Long.MaxValue - n % 2, 3, cancun(huge + n % 2, huge), after = 1000000, limit = Long.MaxValue)
      ),
      McpTestConfigs.eth
    )
    (1 to 400 by 2).foreach(n => chain.dropBodies(n, n))
    val out = agrees(ask(chain.deps(chain.reader(n => n % 7 == 0)), range(1, 400) :+ ("limit" -> JInt(200))*))
    numbers(out).size should be > 100
    json(out) \ "next" \ "to_block" shouldBe JString((numbers(out).last - 1).toString)
  }
