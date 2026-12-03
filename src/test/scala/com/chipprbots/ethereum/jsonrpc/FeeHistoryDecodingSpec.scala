package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.testing.Tags.*

/** The reward percentiles of `eth_feeHistory`, argument 2, as the RPC layer of go-ethereum and core-geth decodes a Go
  * `[]float64` (`rpc/json.go` `parseArgumentArray`, at 4720ac33): `null` is no list, and an entry that is not a number
  * is `-32602 invalid argument 2: json: cannot unmarshal <kind> into Go value of type float64`. An entry that was not a
  * number used to be dropped from the list without a word (B-685).
  */
class FeeHistoryDecodingSpec extends AnyFlatSpec with Matchers:

  private def decode(params: JValue*): Either[JsonRpcError, FeeHistoryRequest] =
    EthBlocksJsonMethodsImplicits.eth_feeHistory.decodeJson(Some(JArray(params.toList)))

  private def percentilesOf(list: JValue*): Either[JsonRpcError, FeeHistoryRequest] =
    decode(JString("0x2"), JString("latest"), JArray(list.toList))

  private def cannotUnmarshal(kind: String, goType: String): Either[JsonRpcError, FeeHistoryRequest] =
    Left(JsonRpcError.InvalidParams(s"invalid argument 2: json: cannot unmarshal $kind into Go value of type $goType"))

  "the eth_feeHistory decoder" should "read every kind of JSON number as a percentile" taggedAs (UnitTest, RPCTest) in {
    val numbers = percentilesOf(JInt(25), JDouble(75.5), JLong(80L), JDecimal(BigDecimal("90.25")))
    numbers shouldBe Right(FeeHistoryRequest(2, BlockParam.Latest, Some(Seq(25.0, 75.5, 80.0, 90.25))))
  }

  it should "take no percentiles for a null third argument, and none for an empty list" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    decode(JString("0x2"), JString("latest"), JNull) shouldBe Right(FeeHistoryRequest(2, BlockParam.Latest, None))
    // an empty list is a list, which the service reads as no request for rewards
    percentilesOf() shouldBe Right(FeeHistoryRequest(2, BlockParam.Latest, Some(Seq.empty)))
  }

  // go-ethereum and core-geth `rpc/json.go` (`parsePositionalArguments`, `parseArgumentArray`): a Go function's
  // argument that is not a pointer is required, and `rewardPercentiles []float64` is not one
  private def missing(index: Int): Either[JsonRpcError, FeeHistoryRequest] =
    Left(JsonRpcError.InvalidParams(s"missing value for required argument $index"))

  it should "refuse two arguments with -32602 missing value for required argument 2" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    decode(JString("0x2"), JString("latest")) shouldBe missing(2)
    decode(JString("0x2"), JString("latest")).left.map(_.code) shouldBe Left(-32602)
    // fewer: the index is that of the first argument not given
    decode(JString("0x2")) shouldBe missing(1)
    decode() shouldBe missing(0)
    EthBlocksJsonMethodsImplicits.eth_feeHistory.decodeJson(None) shouldBe missing(0)
    // the arguments given are decoded first: a bad one is the error, not the missing one
    decode(JString("zz"), JString("latest")).left.map(_.message.contains("missing")) shouldBe Left(false)
    decode(JString("0x2"), JString("not a block")).left.map(_.message.contains("missing")) shouldBe Left(false)
  }

  it should "refuse a fourth argument with -32602 too many arguments" taggedAs (UnitTest, RPCTest) in {
    val tooMany: Either[JsonRpcError, FeeHistoryRequest] =
      Left(JsonRpcError.InvalidParams("too many arguments, want at most 3"))
    decode(JString("0x2"), JString("latest"), JArray(Nil), JInt(1)) shouldBe tooMany
    // after the three are decoded: a bad percentile is the error before it
    decode(JString("0x2"), JString("latest"), JArray(List(JString("x"))), JInt(1)) shouldBe
      cannotUnmarshal("string", "float64")
  }

  it should "refuse an entry that is not a number with -32602, not drop it" taggedAs (UnitTest, RPCTest) in {
    percentilesOf(JInt(25), JString("abc"), JInt(75)) shouldBe cannotUnmarshal("string", "float64")
    percentilesOf(JString("50")) shouldBe cannotUnmarshal("string", "float64")
    percentilesOf(JBool(true)) shouldBe cannotUnmarshal("bool", "float64")
    percentilesOf(JObject("p" -> JInt(50))) shouldBe cannotUnmarshal("object", "float64")
    percentilesOf(JArray(List(JInt(50)))) shouldBe cannotUnmarshal("array", "float64")
    // Go reads a null entry as 0; a percentile that is not given is no percentile, and is refused here
    percentilesOf(JInt(25), JNull) shouldBe cannotUnmarshal("null", "float64")
    percentilesOf(JString("abc")).left.map(_.code) shouldBe Left(-32602)
  }

  it should "refuse a third argument that is not a list with -32602" taggedAs (UnitTest, RPCTest) in {
    decode(JString("0x2"), JString("latest"), JString("50")) shouldBe cannotUnmarshal("string", "[]float64")
    decode(JString("0x2"), JString("latest"), JInt(50)) shouldBe cannotUnmarshal("number", "[]float64")
    decode(JString("0x2"), JString("latest"), JBool(false)) shouldBe cannotUnmarshal("bool", "[]float64")
    decode(JString("0x2"), JString("latest"), JObject("p" -> JInt(50))) shouldBe cannotUnmarshal("object", "[]float64")
  }

  it should "report an argument before it, not the percentiles, when both are wrong" taggedAs (UnitTest, RPCTest) in {
    val bad = decode(JString("zz"), JString("latest"), JArray(List(JString("x"))))
    bad.isLeft shouldBe true
    bad.left.map(_.message.contains("argument 2")) shouldBe Left(false)
  }
