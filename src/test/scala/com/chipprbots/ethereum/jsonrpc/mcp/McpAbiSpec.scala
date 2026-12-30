package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** The contract ABI of the MCP tools (B-1260), against the worked examples of the Solidity ABI specification. */
class McpAbiSpec extends AnyFlatSpec with Matchers:

  private def words(ws: String*): String = ws.map(w => "0" * (64 - w.length) + w).mkString
  private def left(text: String): String = text.padTo(64, '0')
  private def bytes(hex: String): ByteString = ByteString(Hex.decode(hex))
  private def encoded(signature: String, args: JValue*): String =
    Hex.toHexString(McpAbi.encodeCall(McpAbi.signature(signature), args.toList).toArray)
  private def refused(body: => Any): String = the[McpArgumentError].thrownBy(body).getMessage
  private def ints(ns: Int*): JValue = JArray(ns.map(n => JInt(n)).toList)
  private def decoded(types: String, hex: String): Either[String, List[String]] =
    McpAbi.decode(McpAbi.signature(s"f($types)").inputs, bytes(hex)).map(_.map(_.text))

  "McpAbi" should "encode the specification's examples" taggedAs (UnitTest, RPCTest) in {
    encoded("baz(uint32,bool)", JInt(69), JBool(true)) shouldBe "cdcd77c0" + words("45", "1")
    encoded("bar(bytes3[2])", JArray(List(JString("0x616263"), JString("0x646566")))) shouldBe
      "fce353f6" + left("616263") + left("646566")
    encoded("sam(bytes,bool,uint)", JString("0x64617665"), JBool(true), JInt(1)).take(8) should not be "a5643bf2"
    encoded("sam(bytes,bool,uint[])", JString("0x64617665"), JBool(true), ints(1, 2, 3)) shouldBe
      "a5643bf2" + words("60", "1", "a0", "4") + left("64617665") + words("3", "1", "2", "3")
    encoded(
      "f(uint256,uint32[],bytes10,bytes)",
      JString("0x123"),
      ints(0x456, 0x789),
      JString("0x31323334353637383930"),
      JString("0x48656c6c6f2c20776f726c6421")
    ) shouldBe "8be65246" + words("123", "80") + left("31323334353637383930") + words("e0", "2", "456", "789", "d") +
      left("48656c6c6f2c20776f726c6421")
    encoded(
      "g(uint256[][],string[])",
      JArray(List(ints(1, 2), ints(3))),
      JArray(List(JString("one"), JString("two"), JString("three")))
    ) shouldBe "2289b18c" + words("40", "140", "2", "40", "a0", "2", "1", "2", "1", "3", "3", "60", "a0", "e0", "3") +
      left("6f6e65") + words("3") + left("74776f") + words("5") + left("7468726565")
  }

  it should "show no hidden character of a string" taggedAs (UnitTest, RPCTest) in {
    val data = encoded("f(string)", JString(HiddenText.In("token"))).drop(8)
    decoded("string", data).fold(fail(_), texts => HiddenText.noneIn(texts.mkString))
  }

  it should "decode what it encodes, tuples and negative numbers included" taggedAs (UnitTest, RPCTest) in {
    val types = "(address,int8)[],string,uint256[2],bytes4"
    val address = "0x" + "ab" * 20
    val data = encoded(
      s"f($types)",
      JArray(List(JArray(List(JString(address), JInt(-5))))),
      JString("héllo"),
      ints(7, 8),
      JString("0xdeadbeef")
    ).drop(8)
    decoded(types, data) shouldBe Right(List(s"[($address, -5)]", "\"héllo\"", "[7, 8]", "0xdeadbeef"))
  }

  it should "read a signature bare, with its outputs, or as Solidity declares it" taggedAs (UnitTest, RPCTest) in {
    for text <- Seq(
        "balanceOf(address)(uint256)",
        "balanceOf(address) returns (uint)",
        "function balanceOf(address owner) external view returns (uint256 balance);"
      )
    do
      withClue(text) {
        val s = McpAbi.signature(text)
        Hex.toHexString(s.selector.toArray) shouldBe "70a08231"
        s.outputs.map(_.map(_.kind.canonical)) shouldBe Some(List("uint256"))
      }
    McpAbi.signature("f()").outputs shouldBe None
    McpAbi.signature("f(tuple(uint a, (bool, string)[] b)[2] memory x)").canonical shouldBe
      "f((uint256,(bool,string)[])[2])"
    for bad <- Seq(
        "balanceOf",
        "f(",
        "f(uint7)",
        "f(uint264)",
        "f(bytes33)",
        "f(Token)",
        "f(uint[0])",
        "f(uint,)",
        "f() x"
      )
    do withClue(bad)(refused(McpAbi.signature(bad)) should not be empty)
    refused(McpAbi.signature("f(" + "(" * 20 + "uint" + ")" * 20 + ")")) should include("nest at most")
    refused(McpAbi.signature("f(uint[1000][1000][1000][1000])")) should include("words")
  }

  it should "refuse an argument that does not fit its type" taggedAs (UnitTest, RPCTest) in {
    refused(encoded("f(uint8)", JInt(256))) should include("does not fit uint8")
    refused(encoded("f(uint8)", JInt(-1))) should include("does not fit")
    refused(encoded("f(uint8)", JInt(BigInt(2).pow(100000)))) shouldBe "a number that long does not fit uint8"
    refused(encoded("f(int8)", JInt(128))) should include("does not fit")
    refused(encoded("f(uint256)", JDouble(1e18))) should include("give a large one as a string")
    refused(encoded("f(address)", JString("0x12"))) should include("20 bytes")
    refused(encoded("f(bytes4)", JString("0x12"))) should include("bytes4")
    refused(encoded("f(uint256[2])", ints(1))) should include("an array of 1")
    refused(encoded("f(uint256)")) should include("takes 1 argument(s), and args has 0")
  }

  it should "stop at data that claims more than it holds" taggedAs (UnitTest, RPCTest) in {
    decoded("uint256", "01") shouldBe Left("the data ends too early")
    decoded("string", words("20", "ffff")).left.toOption.get should include("past the end")
    decoded("string", "f" * 64).left.toOption.get should include("past the end")
    // each word is 0x20, a length of 32 and an offset to the next such word: 32^6 values in 3200 bytes
    val bomb = words(Seq.fill(100)("20")*)
    decoded("uint256[][][][][][]", bomb).left.toOption.get should include("more than 1000 values")
    // a value of no size costs nothing to claim: 2^31 of them exhausted the memory before one was read
    for free <- Seq("()[2147483647]", "()[]", "(uint256,())") do
      withClue(free)(refused(McpAbi.signature(s"f()($free)")) should include("unknown type"))
    decoded("uint256[1000][]", words("20", "3e8") + "0" * 64000).left.toOption.get should include(
      "more than 1000 values"
    )
    // one long string that each of 500 items points at is shown once
    val shared = words("20", "1f4") + words(Seq.fill(500)("3e80")*) + words("3e80") + "61" * 16000
    decoded("string[]", shared).toOption.get.mkString.length should be < 40000
  }

  /** `types` in the data of `args`, as an answer shows it. */
  private def shown(types: String, args: JValue*): McpAbi.Fitting =
    val f = McpAbi.signature(s"f($types)")
    McpAbi.fitting(McpAbi.decode(f.inputs, McpAbi.encodeCall(f, args.toList).drop(4)).toOption.get)

  it should "keep a contract's string within its quotes in the text, and exact in the JSON" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val said = "USDC\", 5, \"x\\"
    val fitting = shown("string,uint256", JString(said), JInt(7))
    fitting.text shouldBe "\n    \"USDC', 5, 'x\\\\\"\n    7"
    fitting.shown.map(_.value.json) shouldBe List(JString(said), JString("7"))
    fitting.whole shouldBe true
    shown("string[]", JArray(List(JString("a\", \"b"), JString("\u201cc\u200b")))).text shouldBe
      "\n    [\"a', 'b\", \"'c\"]"
  }

  it should "mark what is cut where it is cut, and how much, in both halves" taggedAs (UnitTest, RPCTest) in {
    val large = JString(((BigInt(1) << 256) - 1).toString)
    def many(n: Int) = JArray(List.fill(n)(large))
    def leftOut(n: Int) = JObject("leftOut" -> JInt(n))

    val array = shown("uint256[]", many(900))
    val kept = array.shown.head.value.json.children.size - 1
    array.whole shouldBe false
    array.left shouldBe 0
    array.shown.head.value.json.children.last shouldBe leftOut(900 - kept)
    array.text should endWith(s", ... ${900 - kept} more left out]")

    // the array within the tuple is cut, and the tuple's own components after it are counted
    val tuple =
      shown("(uint256[],bool,address),uint8", JArray(List(many(900), JBool(true), JString("0x" + "11" * 20))), JInt(1))
    val JArray(List(JArray(inner), rest)) = tuple.shown.head.value.json: @unchecked
    inner.last shouldBe leftOut(900 - (inner.size - 1))
    rest shouldBe leftOut(2)
    tuple.left shouldBe 1
    tuple.text should endWith("more left out], ... 2 more left out)\n    ... 1 more values left out")

    // a string cut is no whole answer either
    val long = shown("string", JString("a" * 20000))
    long.whole shouldBe false
    long.text should endWith("a\"... (20000 bytes)")
    shown("uint256[],bool", many(3), JBool(true)).whole shouldBe true
  }

  it should "decode an event only by a signature that fits the log" taggedAs (UnitTest, RPCTest) in {
    val event = McpAbi.signature("event Transfer(address indexed from, address indexed to, uint256 value)")
    Hex.toHexString(event.hash.toArray) shouldBe "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
    val (a, b) = ("11" * 20, "22" * 20)
    val topics = Seq(event.hash, bytes(words(a)), bytes(words(b)))
    McpAbi.decodeEvent(event, topics, bytes(words("5"))).map(_.map(_.text)) shouldBe Some(
      List(s"from = 0x$a", s"to = 0x$b", "value = 5")
    )
    McpAbi.decodeEvent(McpAbi.signature("Transfer(address,address,uint256)"), topics, bytes(words("5"))) shouldBe None
    McpAbi.decodeEvent(event, topics, ByteString.empty) shouldBe None
  }
