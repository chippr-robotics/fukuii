package com.chipprbots.ethereum.jsonrpc

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** [[JsonRpcRequest.fromJson]]: how every transport reads one request (B-1000). */
class JsonRpcRequestSpec extends AnyFlatSpec with Matchers:

  private def read(text: String) = JsonRpcRequest.fromJson(parse(text))

  private def refusal(error: JsonRpcError, id: JValue) =
    Left(Some(JsonRpcResponse("2.0", None, Some(error), id)))

  "JsonRpcRequest.fromJson" should "keep the params and the id of a request (spec 030 S11)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    read("""{"jsonrpc":"2.0","id":7,"method":"m","params":[["a","b"]]}""") shouldBe Right(
      JsonRpcRequest("2.0", "m", Some(JArray(List(JArray(List(JString("a"), JString("b")))))), Some(JInt(7)))
    )
    read("""{"jsonrpc":"2.0","id":"x","method":"m"}""") shouldBe Right(
      JsonRpcRequest("2.0", "m", None, Some(JString("x")))
    )
    read("""{"jsonrpc":"2.0","id":1,"method":"m","params":null}""") shouldBe Right(
      JsonRpcRequest("2.0", "m", None, Some(JInt(1)))
    )
  }

  it should "tell a notification, with no id member, from a call whose id is null" taggedAs (UnitTest, RPCTest) in {
    val notification = read("""{"jsonrpc":"2.0","method":"m","params":[]}""")
    notification.map(_.isNotification) shouldBe Right(true)
    val nullId = read("""{"jsonrpc":"2.0","id":null,"method":"m","params":[]}""")
    nullId.map(_.id) shouldBe Right(Some(JNull))
    nullId.map(_.isNotification) shouldBe Right(false)
  }

  it should "refuse a request that does not name version 2.0, with its id" taggedAs (UnitTest, RPCTest) in {
    read("""{"jsonrpc":"1.0","id":3,"method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(3))
    read("""{"id":3,"method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(3))
    read("""{"jsonrpc":2.0,"id":3,"method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(3))
    // with no id, it is not a notification, which must name 2.0: it is answered, with id null
    read("""{"jsonrpc":"1.0","method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
  }

  it should "refuse a request with no method, or a method that is not a string" taggedAs (UnitTest, RPCTest) in {
    read("""{"jsonrpc":"2.0","id":1}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(1))
    read("""{"jsonrpc":"2.0","id":1,"method":""}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(1))
    read("""{"jsonrpc":"2.0","id":1,"method":5}""") shouldBe refusal(JsonRpcError.InvalidRequest, JInt(1))
  }

  it should "refuse an object or an array as id, answering id null" taggedAs (UnitTest, RPCTest) in {
    read("""{"jsonrpc":"2.0","id":{"a":1},"method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
    read("""{"jsonrpc":"2.0","id":[1],"method":"m"}""") shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
  }

  it should "refuse a value that is not an object, answering id null" taggedAs (UnitTest, RPCTest) in {
    read("""[]""") shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
    read("""[{"jsonrpc":"2.0","id":1,"method":"m"}]""") shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
    JsonRpcRequest.fromJson(JInt(1)) shouldBe refusal(JsonRpcError.InvalidRequest, JNull)
  }

  it should "answer a call whose params are not an array -32602, and drop such a notification" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    read("""{"jsonrpc":"2.0","id":1,"method":"m","params":{"a":1}}""") shouldBe refusal(
      JsonRpcError.InvalidParams("non-array params"),
      JInt(1)
    )
    read("""{"jsonrpc":"2.0","method":"m","params":"x"}""") shouldBe Left(None)
  }

  // B-1258: MCP clients send params by name; the Ethereum methods keep go-ethereum's refusal above
  it should "take an MCP method's params object, and no other shape but an array" taggedAs (UnitTest, RPCTest) in {
    for method <- List("initialize", "ping", "tools/call", "resources/templates/list", "prompts/get") do
      withClue(method) {
        read(s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":{"a":1}}""") shouldBe Right(
          JsonRpcRequest("2.0", method, Some(JArray(List(JObject("a" -> JInt(1))))), Some(JInt(1)))
        )
      }
    read("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").map(_.isNotification) shouldBe Right(true)
    read("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":"x"}""") shouldBe refusal(
      JsonRpcError.InvalidParams("non-array params"),
      JInt(1)
    )
  }

  it should "read a member named twice as its last value, as go-ethereum does" taggedAs (UnitTest, RPCTest) in {
    read("""{"jsonrpc":"2.0","id":1,"id":2,"method":"a","method":"m","params":[1],"params":[2]}""") shouldBe Right(
      JsonRpcRequest("2.0", "m", Some(JArray(List(JInt(2)))), Some(JInt(2)))
    )
  }

  "JsonSyntax.isOneValue" should "refuse what json4s reads but is not JSON, as go-ethereum refuses it (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import com.chipprbots.ethereum.jsonrpc.serialization.JsonSyntax
    for text <- List("{", "[1,]", "[1,,2]", """{"a":1,}""", "NaN", "{'a':1}", """{"a":1} x""", "1 2", "", " ")
    do withClue(text)(JsonSyntax.isOneValue(text) shouldBe false)
    for text <- List("{}", "[]", "1", "null", """ {"jsonrpc":"2.0","id":1,"method":"m","params":[[1],{"a":"}"}]} """)
    do withClue(text)(JsonSyntax.isOneValue(text) shouldBe true)
  }
