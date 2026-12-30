package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthInfoService.CallRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.testing.Tags.*

/** The token activity of `get_transaction` (B-1288): what logs decode to, what does not, and what contracts may say of
  * themselves.
  */
class McpTokensSpec extends AnyFlatSpec with Matchers:
  import TokenEvent.*

  private val token = Address(0xaaaa)
  private val ann = Address(0x1111)
  private val bob = Address(0x2222)
  private val zero = Address(0)
  private def word(n: BigInt): ByteString = McpAbi.word(n)
  private def word(a: Address): ByteString = McpAbi.leftPad(a.bytes)
  private def words(ns: BigInt*): ByteString = ns.map(word).foldLeft(ByteString.empty)(_ ++ _)

  // the well-known topics, as every explorer lists them: not computed by the code under test
  private def hash(hex: String): ByteString = McpAbi.bytesOf("0x" + hex).get
  private val Transfer = hash("ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef")
  private val Approval = hash("8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925")
  private val ForAll = hash("17307eab39ab6107e8899845ad3d59bd9653f200f220920489ca2b5937696c31")
  private val Single = hash("c3d58168c5ae7397731d063d5bbf3d657854427343f4c083240f7aacaa2d0f62")
  private val Batch = hash("4a39dc06d4c0dbc64b70af90fd698a233a518aa5d07e595d983b8c0526c8f7fb")

  private def log(data: ByteString, topics: ByteString*): TxLogEntry = TxLogEntry(token, topics, data)
  private def one(l: TxLogEntry): Option[TokenEvent] = TokenActivity.of(Seq(l), 0).shown.headOption.map(_.event)
  private def batch(ids: Seq[BigInt], amounts: Seq[BigInt]): ByteString =
    words(64, 64 + 32 + ids.size * 32) ++ words(BigInt(ids.size) +: ids*) ++ words(BigInt(amounts.size) +: amounts*)

  "Token logs" should "decode by topic and topic count" taggedAs (UnitTest, RPCTest) in {
    val none = ByteString.empty
    one(log(words(5), Transfer, word(ann), word(bob))) shouldBe Some(Erc20Transfer(ann, bob, 5))
    one(log(none, Transfer, word(ann), word(bob), word(9))) shouldBe Some(Erc721Transfer(ann, bob, 9))
    one(log(words(5), Approval, word(ann), word(bob))) shouldBe Some(Erc20Approval(ann, bob, 5))
    one(log(none, Approval, word(ann), word(bob), word(9))) shouldBe Some(Erc721Approval(ann, bob, 9))
    one(log(words(1), ForAll, word(ann), word(bob))) shouldBe Some(ApprovalForAll(ann, bob, true))
    one(log(words(7, 8), Single, word(token), word(ann), word(bob))) shouldBe
      Some(Erc1155Transfer(token, ann, bob, batch = false, Vector(BigInt(7) -> BigInt(8)), 1))
    one(log(batch(Seq(1, 2), Seq(10, 20)), Batch, word(token), word(ann), word(bob))) shouldBe
      Some(
        Erc1155Transfer(token, ann, bob, true, Vector(BigInt(1) -> BigInt(10), BigInt(2) -> BigInt(20)), 2)
      )
  }

  it should "count what only looks like them, and never throw" taggedAs (UnitTest, RPCTest) in {
    val dirty = ByteString(Array.fill[Byte](32)(1))
    val huge = (BigInt(1) << 256) - 1
    val odd = Seq(
      log(ByteString.empty, Transfer),
      log(ByteString.empty, Transfer, word(ann), word(bob)), // no amount
      log(words(5, 6), Transfer, word(ann), word(bob)),
      log(words(5), Transfer, word(ann), word(bob), word(9)), // four topics and data
      log(words(5), Transfer, dirty, word(bob)), // not an address
      log(words(5), Transfer, ann.bytes, word(bob)), // a short topic
      log(words(2), ForAll, word(ann), word(bob)), // not a boolean
      log(words(7), Single, word(token), word(ann), word(bob)),
      log(ByteString.empty, Batch, word(token), word(ann), word(bob)),
      log(words(huge, huge), Batch, word(token), word(ann), word(bob)),
      log(words(64, 64, huge), Batch, word(token), word(ann), word(bob)), // a length past the end
      log(batch(Seq(1, 2), Seq(10)), Batch, word(token), word(ann), word(bob)) // unlike lengths
    )
    val other = Seq(log(words(5), word(1)), log(words(5)))
    val a = TokenActivity.of(odd ++ other, 0)
    (a.shown, a.count, a.undecoded, a.other) shouldBe (Vector.empty, 0, odd.size, other.size)
    TokenActivity.text(a, Map.empty) should include(s"undecoded: ${odd.size} log(s)")
  }

  it should "mark mints, burns and approvals without a limit" taggedAs (UnitTest, RPCTest) in {
    val max = (BigInt(1) << 256) - 1
    val logs = Seq(
      log(words(5), Transfer, word(zero), word(bob)),
      log(words(5), Transfer, word(ann), word(zero)),
      log(words(max), Approval, word(ann), word(bob)),
      log(words(TokenActivity.Unlimited), Approval, word(ann), word(bob)),
      log(words(TokenActivity.Unlimited - 1), Approval, word(ann), word(bob)),
      log(words(1), ForAll, word(ann), word(bob)),
      log(words(0), ForAll, word(ann), word(bob)),
      // an id that large is only an id
      log(ByteString.empty, Approval, word(ann), word(bob), word(max))
    )
    val a = TokenActivity.of(logs, 40)
    val lines = TokenActivity.text(a, Map.empty).linesIterator.map(_.trim).filter(_.startsWith("log ")).toVector
    lines(0) should (startWith(s"log 40: ERC-20 transfer of 5, token $token").and(endWith("(a mint)")))
    lines(1) should endWith("(a burn)")
    lines(2) should include(s"UNLIMITED ($max)")
    lines(3) should include("UNLIMITED")
    (lines(4) should not).include("UNLIMITED")
    lines(5) should include("approval FOR ALL")
    lines(6) should include("taken back")
    (lines(7) should not).include("UNLIMITED")
    val events = (TokenActivity.json(a, Map.empty) \ "events").children
    events.map(_ \ "unlimited") shouldBe
      List(JNothing, JNothing, JBool(true), JBool(true), JNothing, JNothing, JNothing, JNothing)
    events.head \ "mint" shouldBe JBool(true)
    events(5) \ "approved" shouldBe JBool(true)
    TokenActivity.text(a, Map.empty) should include("UNLIMITED")
    TokenActivity.notes(a, Map.empty).head should include("their claim, not proof that a balance moved")
  }

  it should "keep an answer to its lines, and say how many are left out" taggedAs (UnitTest, RPCTest) in {
    val many = TokenActivity.of(Seq.fill(70)(log(words(5), Transfer, word(ann), word(bob))), 0)
    many.shown.size shouldBe TokenActivity.MaxLines
    TokenActivity.notes(many, Map.empty).mkString("\n") should include("20 more token events are left out")
    TokenActivity.json(many, Map.empty) \ "eventCount" shouldBe JInt(70)

    val ids = (1 to 30).map(BigInt(_))
    val large = log(batch(ids, ids), Batch, word(token), word(ann), word(bob))
    val batches = TokenActivity.of(Seq.fill(6)(large), 0)
    val text = TokenActivity.text(batches, Map.empty)
    text should include("ERC-1155 batch of 30 ids, 20 of them left out")
    // 11 lines each: the fifth has room for 5 entries, the sixth for none of it
    val shown = text.linesIterator.map(_.trim).count(l => l.startsWith("log ") || l.startsWith("id "))
    shown shouldBe TokenActivity.MaxLines
    TokenActivity.notes(batches, Map.empty).mkString("\n") should include("1 more token events are left out")
    val whole = TokenActivity.of(Seq(log(batch(ids.take(2), ids.take(2)), Batch, word(token), word(ann), word(bob))), 0)
    TokenActivity.notes(batches, Map.empty).exists(_.startsWith("A batch has more ids than are shown")) shouldBe true
    TokenActivity.notes(whole, Map.empty).exists(_.startsWith("A batch has more")) shouldBe false
  }

  // ---- symbols and decimals ------------------------------------------------------------------------------------------

  private def abiString(bytes: ByteString): ByteString =
    words(32, bytes.size) ++ bytes ++ ByteString(new Array[Byte]((32 - bytes.size % 32) % 32))

  "A symbol" should "be read from a string or 32 bytes, short and clean" taggedAs (UnitTest, RPCTest) in {
    TokenReader.symbolOf(abiString(ByteString("USDC"))) shouldBe Some("USDC")
    TokenReader.symbolOf(ByteString("MKR") ++ ByteString(new Array[Byte](29))) shouldBe Some("MKR")
    val forged = TokenReader.symbolOf(abiString(ByteString(HiddenText.In("USD\" to you\n"))))
    HiddenText.noneIn(forged.getOrElse(""))
    (forged.getOrElse("") should not).include("\"")
    TokenReader.symbolOf(abiString(ByteString("A”“B„«»＂″「」"))) shouldBe Some("A''B" + "'" * 7)
    TokenReader.symbolOf(abiString(ByteString("x" * 5000))).map(_.length).getOrElse(0) should be <= 23
    for bad <- Seq(ByteString.empty, words(0), words(32, 99), words((BigInt(1) << 256) - 1, 1), words(64, 1, 1)) do
      withClue(bad)(TokenReader.symbolOf(bad) shouldBe None)
  }

  "Decimals" should "be a small whole number or nothing" taggedAs (UnitTest, RPCTest) in {
    TokenReader.decimalsOf(words(18)) shouldBe Some(18)
    TokenReader.decimalsOf(words(37)) shouldBe None
    TokenReader.decimalsOf((words((BigInt(1) << 256) - 1))) shouldBe None
    TokenReader.decimalsOf(ByteString.empty) shouldBe None
  }

  /** A node whose tokens answer `answer`, and the calls it was asked. */
  private class Tokens(answer: CallRequest => IO[Either[CallFailure, ByteString]]):
    var asked: Vector[CallRequest] = Vector.empty
    val reader = new TokenReader(r => IO(asked :+= r) *> answer(r), 200.millis)
    def read(tokens: Address*): Map[Address, TokenFacts] =
      reader.read(tokens.map(_ -> true).toVector, word(77)).unsafeRunSync()

  private def isSymbol(r: CallRequest): Boolean = r.tx.callData == McpAbi.signature("symbol()").selector
  private val usual: CallRequest => IO[Either[CallFailure, ByteString]] =
    r => IO.pure(Right(if isSymbol(r) then abiString(ByteString("TOK")) else words(6)))

  "The reader" should "ask a few tokens, at the block, from no account and with little gas" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Tokens(usual)
    val facts = node.read((1 to 9).map(Address(_))*)
    facts.keySet shouldBe (1 to TokenReader.MaxTokens).map(Address(_)).toSet
    facts(Address(1)) shouldBe TokenFacts(Some("TOK"), Some(6))
    node.asked.size shouldBe 2 * TokenReader.MaxTokens
    node.asked.map(_.block).toSet shouldBe Set(BlockParam.WithHash(word(77)))
    node.asked.map(_.tx.from).toSet shouldBe Set(Some(Address(0)))
    node.asked.map(_.tx.gas).toSet shouldBe Set(Some(TokenReader.CallGas))
    node.asked.filterNot(isSymbol).map(_.tx.callData).toSet shouldBe Set(McpAbi.signature("decimals()").selector)
  }

  it should "leave out what reverts, and stop where the state is not held" taggedAs (UnitTest, RPCTest) in {
    val reverts =
      new Tokens(r => if isSymbol(r) then IO.pure(Left(CallFailure.Reverted(ByteString("no")))) else usual(r))
    reverts.read(ann) shouldBe Map(ann -> TokenFacts(None, Some(6)))
    val pruned = new Tokens(_ => IO.pure(Left(CallFailure.NotRun(JsonRpcError.StateNotHeld))))
    pruned.read(ann, bob) shouldBe empty
    pruned.asked.size shouldBe 1
    new Tokens(_ => IO.raiseError(new RuntimeException("x"))).read(ann) shouldBe empty
  }

  it should "end at its deadline with what it has, and run once at a time" taggedAs (UnitTest, RPCTest) in {
    val slow = new Tokens(r => if r.tx.to.contains(bob) then IO.never else usual(r))
    slow.read(ann, bob).keySet shouldBe Set(ann)
    val test =
      for
        entered <- IO.deferred[Unit]
        node = new Tokens(_ => entered.complete(()) *> IO.never)
        first <- node.reader.read(Vector(ann -> true), word(1)).start
        _ <- entered.get
        second <- node.reader.read(Vector(bob -> true), word(1))
        _ <- first.joinWithNever
      yield (second, node.asked.size)
    test.unsafeRunSync() shouldBe (Map.empty, 1)
  }

  "Facts" should "stand beside the raw amount as the contract's claim" taggedAs (UnitTest, RPCTest) in {
    val a = TokenActivity.of(Seq(log(words(1500000), Transfer, word(ann), word(bob))), 0)
    val facts = Map(token -> TokenFacts(Some("USDC"), Some(6)))
    val text = TokenActivity.text(a, facts)
    text should include(s"ERC-20 transfer of 1500000 (1.5), token $token (claims to be \"USDC\")")
    TokenActivity.notes(a, facts).mkString("\n") should include("rests on the decimals its contract claims")
    TokenActivity.notes(a, Map.empty).mkString("\n") should include("decimals were not read")
    val json = TokenActivity.json(a, facts)
    (json \ "events").children.head \ "amount" shouldBe JString("1500000")
    (json \ "events").children.head \ "scaled" shouldBe JString("1.5")
    (json \ "claimedByTokens").children.head \ "claimedSymbol" shouldBe JString("USDC")
    a.asked shouldBe Vector(token -> true)
  }

  "A symbol" should "be marked as a claim on every line, whatever the token's standard" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val ids = Seq(BigInt(1), BigInt(2))
    val a = TokenActivity.of(
      Seq(
        log(words(5), Transfer, word(ann), word(bob)),
        log(ByteString.empty, Transfer, word(ann), word(bob), word(9)),
        log(ByteString.empty, Approval, word(ann), word(bob), word(9)),
        log(words(1), ForAll, word(ann), word(bob)),
        log(words(7, 8), Single, word(token), word(ann), word(bob)),
        log(batch(ids, ids), Batch, word(token), word(ann), word(bob))
      ),
      0
    )
    val facts = Map(token -> TokenFacts(Some("USDC"), None)) // and no decimals
    val lines = TokenActivity.text(a, facts).linesIterator.filter(_.trim.startsWith("log ")).toList
    lines.size shouldBe 6
    lines.foreach(_ should include("(claims to be \"USDC\")"))
    TokenActivity.notes(a, facts).exists(_.contains("any contract may take any name")) shouldBe true
    (TokenActivity.json(a, facts) \ "claimedByTokens").children.map(_ \ "claimedSymbol") shouldBe List(JString("USDC"))
  }
