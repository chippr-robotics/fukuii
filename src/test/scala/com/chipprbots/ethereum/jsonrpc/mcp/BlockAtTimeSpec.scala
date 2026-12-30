package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.testing.Tags.*

/** `get_block` with `time` (B-1288): the block at a moment, on chains whole and with holes. */
class BlockAtTimeSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  private object Store extends EphemBlockchainTestSetup

  private val Start = 1700000000L

  private def header(n: BigInt, time: Long, parent: BlockHash, extra: String = ""): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(n),
      unixTimestamp = Timestamp(time),
      parentHash = parent,
      extraData = ByteString(extra)
    )

  private val noParent = BlockHash(ByteString(new Array[Byte](32)))

  /** Linked headers, from the genesis on, made at `times`. */
  private def chain(times: Seq[Long], extra: String = ""): Vector[BlockHeader] =
    times.zipWithIndex.foldLeft(Vector.empty[BlockHeader]) { case (made, (time, n)) =>
      made :+ header(n, time, made.lastOption.fold(noParent)(_.hash), extra)
    }

  private def rising(height: Int): Seq[Long] = (0 to height).map(n => Start + 13L * n)

  /** A node's headers by number: `best` its head, and every read of another counted. */
  private class Headers(best: => Option[BlockHeader], byNumber: BigInt => Option[BlockHeader])
      extends BlockchainReader(
        Store.storagesInstance.storages.blockHeadersStorage,
        Store.storagesInstance.storages.blockBodiesStorage,
        Store.storagesInstance.storages.blockNumberMappingStorage,
        Store.storagesInstance.storages.receiptStorage,
        Store.storagesInstance.storages.appStateStorage,
        Store.storagesInstance.storages.chainWeightStorage,
        Store.storagesInstance.storages.blockAccessListStorage
      ):
    val reads = new AtomicInteger(0)
    override def getBestBlockHeader: Option[BlockHeader] = best
    override def getBlockHeaderByNumber(number: BigInt): Option[BlockHeader] =
      reads.incrementAndGet()
      byNumber(number)

  /** `headers` without those `missing` names. */
  private def holding(headers: Vector[BlockHeader], missing: Int => Boolean = _ => false): Headers =
    new Headers(headers.lastOption, n => Option.unless(missing(n.toInt))(n.toInt).flatMap(headers.lift))

  private def ask(reader: BlockchainReader, args: (String, JValue)*): McpAnswer =
    val deps = McpDependencies(
      peerManager = testKit.spawn(Behaviors.empty),
      syncController = testKit.spawn(Behaviors.empty),
      blockchainReader = reader,
      blockchainConfig = McpTestConfigs.etc,
      nodeStatusHolder = new AtomicReference(),
      transactionMappingStorage = Store.storagesInstance.storages.transactionMappingStorage,
      scheduler = system.scheduler
    )
    McpToolRegistry.executeTool("get_block", Some(JObject(args.toList)), deps)(using Timeout(3.seconds)).unsafeRunSync()

  private def at(reader: BlockchainReader, time: Long): McpAnswer = ask(reader, "time" -> JInt(time))
  private def json(a: McpAnswer): JObject = a.structured.get
  private def notes(a: McpAnswer): List[String] = (json(a) \ "notes").children.map(_.values.toString)
  private def failure(reader: BlockchainReader, args: (String, JValue)*): McpToolError =
    the[McpToolError].thrownBy(ask(reader, args*))

  /** Neither half may have a hash, a number or a note the other lacks. */
  private def complete(a: McpAnswer): Unit =
    val structure = compact(render(json(a)))
    notes(a).foreach(n => a.text should include(s"\n- $n"))
    for hash <- "0x[0-9a-f]{64}".r.findAllIn(a.text) do structure should include(hash)
    val Array(_, structured) = structure.split("\"moment\":", 2): @unchecked
    for time <- """\d{4}-\d\d-\d\dT[\d:]+Z""".r.findAllIn(structured) do a.text should include(time)

  "get_block with a time" should {
    "answer the last block at or before it, and the one after" taggedAs (UnitTest, RPCTest) in {
      val headers = chain(rising(100))
      val reader = holding(headers)
      for n <- Seq(0, 1, 49, 50, 98, 99); after <- Seq(0, 1, 12) do
        val answer = at(reader, Start + 13L * n + after)
        withClue(s"$n + $after: ${answer.text}\n") {
          val found = json(answer)
          found \ "found" shouldBe JBool(true)
          found \ "number" shouldBe JInt(n)
          found \ "hash" shouldBe JString(McpNodeReads.hex(headers(n).hash.value))
          found \ "moment" \ "time" shouldBe JString(Instant.ofEpochSecond(Start + 13L * n + after).toString)
          found \ "moment" \ "secondsAfterBlock" shouldBe JInt(after)
          found \ "moment" \ "nextBlock" \ "number" shouldBe JInt(n + 1)
          found \ "moment" \ "nextBlock" \ "secondsAfterMoment" shouldBe JInt(13 - after)
          answer.text should startWith(s"Block #$n:\n  Asked For: ${Start + 13L * n + after} (")
          answer.text should include(s"), $after s after this block\n  Next Block: #${n + 1}, ")
          answer.text should include(s"${13 - after} s after that moment\n  Hash: ")
          complete(answer)
        }
    }

    "answer the best block from its time on, and say that a later one may be missing" taggedAs (UnitTest, RPCTest) in {
      val now = Instant.now().getEpochSecond
      val fresh = holding(chain(Seq(now - 200, now - 100)))
      val since = at(fresh, now - 50)
      json(since) \ "number" shouldBe JInt(1)
      json(since) \ "moment" \ "nextBlock" shouldBe JNothing
      since.text should include("Next Block: none here yet")
      notes(since).exists(_.startsWith("This is the newest block here: if the node is behind")) shouldBe true
      complete(since)
      val ahead = at(fresh, now + 86400)
      json(ahead) \ "number" shouldBe JInt(1)
      notes(ahead).exists(_.contains("still to come")) shouldBe true
      // a node that has not synced for long says so too
      notes(at(holding(chain(rising(3))), now)).exists(_.contains("lacks what came after")) shouldBe true
    }

    "say that the chain had not begun, and what a genesis of time 0 is" taggedAs (UnitTest, RPCTest) in {
      val early = at(holding(chain(rising(5))), Start - 1)
      json(early) \ "found" shouldBe JBool(false)
      json(early) \ "genesis" \ "number" shouldBe JInt(0)
      early.text should include("the chain had not begun")
      complete(early)
      // Ethereum Classic's own genesis
      val zero = at(holding(chain(0L +: rising(5))), Start - 1)
      json(zero) \ "number" shouldBe JInt(0)
      json(zero) \ "moment" \ "nextBlock" \ "number" shouldBe JInt(1)
      notes(zero).exists(_.contains("the chain began with block 1")) shouldBe true
    }

    "find a block on either side of missing headers, and name the hole for one in it" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      val headers = chain(rising(1000))
      def time(n: Int) = Start + 13L * n + 5
      val holes = Seq[(String, Int => Boolean, Int, Int)](
        ("all but the genesis", n => n > 0 && n < 900, 0, 900),
        ("a backfill under way", n => n > 300 && n < 900, 300, 900),
        ("one block", _ == 500, 499, 501)
      )
      for (name, missing, under, over) <- holes do
        withClue(s"$name: ") {
          for n <- 0 until 1000 if !missing(n) && !missing(n + 1) do
            json(at(holding(headers, missing), time(n))) \ "number" shouldBe JInt(n)
          for n <- under until over do
            val answer = at(holding(headers, missing), time(n))
            json(answer) \ "found" shouldBe JBool(false)
            json(answer) \ "heldBefore" \ "number" shouldBe JInt(under)
            json(answer) \ "heldAfter" \ "number" shouldBe JInt(over)
            notes(answer).exists(_.contains("mcp_sync_status")) shouldBe true
            complete(answer)
        }
      // the very time of the block under a hole is that block's
      val exact = at(holding(headers, n => n > 300 && n < 900), Start + 13L * 300)
      json(exact) \ "found" shouldBe JBool(true)
      json(exact) \ "number" shouldBe JInt(300)
      json(exact) \ "moment" \ "secondsAfterBlock" shouldBe JInt(0)
      json(exact) \ "moment" \ "nextBlock" shouldBe JNothing
      exact.text should include("Next Block: its header is not here")
      notes(exact).exists(_.contains("header of the next block")) shouldBe true
      notes(exact).exists(_.contains("newest block")) shouldBe false
      complete(exact)
      // more holes: a block between two of them is found, or the answer is true all the same
      def island(n: Int) = (n > 99 && n < 291) || (n > 300 && n < 501)
      for n <- 0 until 1000 do
        val answer = json(at(holding(headers, island), time(n)))
        def number(key: String) = (answer \ key \ "number").values.asInstanceOf[BigInt].toInt
        withClue(s"$n: ${compact(render(answer))} ") {
          if answer \ "found" == JBool(true) then
            answer \ "number" shouldBe JInt(n)
            island(n) shouldBe false
          else
            number("heldBefore") should be <= n
            number("heldAfter") should be > n
            island(number("heldBefore") + 1) shouldBe true
            island(number("heldAfter") - 1) shouldBe true
        }
      val two = holding(headers, n => (n > 100 && n < 200) || (n > 600 && n < 900))
      json(at(two, time(400))) \ "number" shouldBe JInt(400)
    }

    "read few headers of a long chain, with a hole too, and give up at a limit" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      val height = 25000000
      val target = 20123456
      def sparse(n: BigInt, parent: BlockHash = noParent) = header(n, Start + 13L * n.toLong, parent)
      // linked where the search ends: the rest need not be
      def made(n: BigInt) = if n == target + 1 then sparse(n, sparse(target).hash) else sparse(n)
      def reads(held: BigInt => Boolean): Int =
        val reader = new Headers(Some(made(height)), n => Option.when(held(n))(made(n)))
        json(at(reader, Start + 13L * target + 5)) \ "number" shouldBe JInt(target)
        reader.reads.get
      reads(_ => true) should be <= 30
      reads(n => n < 1000 || n > 18000000) should be <= 90
      // every other header is missing: two blocks around the moment are named, each beside a hole
      val odd = new Headers(Some(made(height)), n => Option.when(n == 0 || n % 2 == 1)(made(n)))
      val hole = json(at(odd, Start + 13L * target + 5))
      hole \ "found" shouldBe JBool(false)
      (hole \ "heldBefore" \ "number").values.asInstanceOf[BigInt] should be < BigInt(target)
      (hole \ "heldAfter" \ "number").values.asInstanceOf[BigInt] should be > BigInt(target)
      odd.reads.get should be <= 90
      // no more than allowed, over all the tries: no two blocks are linked here, so each ends in vain
      val unlinked = new Headers(Some(sparse(height)), n => Some(sparse(n)))
      val moment = Moment(Start + 13L * target + 5)
      the[McpToolError].thrownBy(BlockAtTime.find(unlinked, moment)).code shouldBe McpErrorCode.Busy
      unlinked.reads.set(0)
      val gaveUp = the[McpToolError].thrownBy(BlockAtTime.find(unlinked, moment, maxReads = 40))
      gaveUp.code shouldBe McpErrorCode.StateNotHeld
      unlinked.reads.get shouldBe 40
    }

    "never join two branches where the chain changes during the search" taggedAs (UnitTest, RPCTest) in {
      val old = chain(rising(100))
      // the same up to 40, then other blocks at other times
      val fork = (41 to 101).foldLeft(old.take(41)) { (made, n) =>
        made :+ header(n, Start + 13L * n + 6, made.last.hash, "fork")
      }
      for n <- Seq(39, 40, 41, 60, 98) do
        val time = Start + 13L * n + 8
        val quiet = holding(old)
        at(quiet, time)
        val held = fork.lastIndexWhere(_.unixTimestamp.toLong <= time)
        // at every read a search makes, its last one included
        for change <- 1 to quiet.reads.get do
          val looks = new AtomicInteger(0)
          val after = new AtomicInteger(0)
          def now = if looks.get >= change then fork else old
          val reader = new Headers(
            now.lastOption,
            i =>
              if looks.incrementAndGet() >= change then after.incrementAndGet(): Unit
              now.lift(i.toInt)
          )
          val found = json(at(reader, time))
          withClue(s"$change, $n: ${compact(render(found))} ") {
            // it took its best block from the old chain, as change is 1 at least, and then read the new one
            after.get should be >= 1
            // the last look is at the new chain, so its blocks are the answer
            found \ "hash" shouldBe JString(McpNodeReads.hex(fork(held).hash.value))
            found \ "moment" \ "nextBlock" \ "hash" shouldBe JString(McpNodeReads.hex(fork(held + 1).hash.value))
          }
      // one whose blocks are never linked: the caller hears that it may ask again
      val broken = old.updated(51, old(51).copy(parentHash = noParent))
      val refused = failure(holding(broken), "time" -> JInt(Start + 13L * 50 + 5))
      refused.code shouldBe McpErrorCode.Busy
      refused.retriable shouldBe true
      refused.next should include("check_chain_links")
    }

    "say NOT_SYNCED where there is no best block" taggedAs (UnitTest, RPCTest) in {
      failure(new Headers(None, _ => None), "time" -> JInt(Start)).code shouldBe McpErrorCode.NotSynced
    }

    "take a time as a client writes it, and refuse one that is not clear" taggedAs (UnitTest, RPCTest) in {
      val reader = holding(chain(rising(100)))
      // 1700000130 is block 10
      val same = Seq(
        "1700000130",
        "2023-11-14T22:15:30Z",
        "2023-11-14t22:15:30z",
        "2023-11-14 22:15:30Z",
        "2023-11-14T22:15:30.999Z",
        "2023-11-14T23:15:30+01:00",
        "2023-11-14T23:15:30+0100",
        "2023-11-14T23:15:30 +01",
        "2023-11-14T16:45:30-05:30"
      )
      for time <- same do
        withClue(time) {
          val found = json(ask(reader, "time" -> JString(time)))
          found \ "number" shouldBe JInt(10)
          found \ "moment" \ "time" shouldBe JString("2023-11-14T22:15:30Z")
        }
      json(ask(reader, "time" -> JString("2023-11-14T22:15Z"))) \ "moment" \ "secondsAfterBlock" shouldBe JInt(9)
      def refused(time: JValue): String =
        val error = failure(reader, "time" -> time)
        error.code shouldBe McpErrorCode.InvalidInput
        HiddenText.noneIn(error.getMessage)
        error.getMessage
      for time <- Seq("2023-11-14T22:15:30", "2023-11-14 22:15", "2023-11-14") do
        withClue(time)(refused(JString(time)) should (include("a zone").and(include("ask the user"))))
      refused(JInt(1700000130000L)) should include("milliseconds")
      for time <- Seq("yesterday", "-5", "2023-13-14T22:15:30Z", "2023-11-14T25:00:00Z", "14:00Z", HiddenText.In("x"))
      do withClue(time)(refused(JString(time)) should startWith("not a time: "))
      refused(JBool(true)) shouldBe "time must be a string"
    }

    "refuse a block beside it, and take a blank one as not given" taggedAs (UnitTest, RPCTest) in {
      val reader = holding(chain(rising(100)))
      val time = "time" -> JInt(Start + 13)
      failure(reader, time, "block" -> JString("latest")).getMessage shouldBe "give block or time, not both"
      json(ask(reader, time, "block" -> JString(""))) \ "number" shouldBe JInt(1)
      json(ask(reader, "time" -> JString(""), "block" -> JInt(5))) \ "number" shouldBe JInt(5)
      json(ask(reader, "block" -> JInt(5))) \ "moment" shouldBe JNothing
    }

    "go on with the same block where its transactions do not fit" taggedAs (UnitTest, RPCTest) in {
      val block = Fixtures.Blocks.ValidBlock.block
      Store.blockchainWriter.storeBlock(block).commit()
      val best = block.header
      block.body.transactionList.size should be > 1
      val answer = ask(
        new Headers(Some(best), _ => None),
        "time" -> JString(best.unixTimestamp.toLong.toString),
        "transactions" -> JBool(true),
        "limit" -> JInt(1)
      )
      notes(answer).exists(
        _.contains(s"call again with block=${McpNodeReads.hex(best.hash.value)} and offset=1")
      ) shouldBe true
    }
  }
