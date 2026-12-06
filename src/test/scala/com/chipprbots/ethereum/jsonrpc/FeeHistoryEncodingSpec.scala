package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.testing.Tags.*

/** B-683: the JSON of `eth_feeHistory` is go-ethereum's `feeHistoryResult` (`internal/ethapi/api.go`), by its struct
  * tags: `oldestBlock` and `gasUsedRatio` always (`gasUsedRatio` as `null` for a nil slice), and `reward`,
  * `baseFeePerGas`, `baseFeePerBlobGas` and `blobGasUsedRatio` with `omitempty`, so left out when empty. Whether a
  * field is null, left out or an empty list is what a client tells a chain with no block from one with blocks by.
  */
class FeeHistoryEncodingSpec extends AnyFlatSpec with Matchers:

  private val AllButReward: Set[String] =
    Set("oldestBlock", "baseFeePerGas", "gasUsedRatio", "baseFeePerBlobGas", "blobGasUsedRatio")

  private def encode(response: FeeHistoryResponse): JValue =
    EthBlocksJsonMethodsImplicits.eth_feeHistory.encodeJson(response)

  private def fieldsOf(response: FeeHistoryResponse): Map[String, JValue] = encode(response) match
    case JObject(fs) =>
      withClue("a field written twice: ")(fs.map(_._1).distinct shouldBe fs.map(_._1))
      fs.toMap
    case other => fail(s"not an object: $other")

  private def hexes(values: String*): JValue = JArray(values.toList.map(JString.apply))
  private def ratios(values: Double*): JValue = JArray(values.toList.map(JDouble.apply))

  "the eth_feeHistory encoder" should "write no block as oldest block 0 and a null gasUsedRatio only" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    compact(render(encode(FeeHistoryResponse.Empty))) shouldBe """{"oldestBlock":"0x0","gasUsedRatio":null}"""
    val expected: Map[String, JValue] = Map("oldestBlock" -> JString("0x0"), "gasUsedRatio" -> JNull)
    fieldsOf(FeeHistoryResponse.Empty) shouldBe expected
  }

  it should "write blocks with every list but reward when no percentiles were asked for" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // two blocks: a ratio each, and the fees of each and of the block after them
    val response: FeeHistoryResponse = FeeHistoryResponse(
      oldestBlock = BigInt(10),
      baseFeePerGas = Seq(BigInt(1), BigInt(2), BigInt(3)),
      gasUsedRatio = Seq(0.5, 0.25),
      reward = None,
      baseFeePerBlobGas = Seq(BigInt(0), BigInt(0), BigInt(0)),
      blobGasUsedRatio = Seq(0.0, 0.0)
    )
    val expected: Map[String, JValue] = Map(
      "oldestBlock" -> JString("0xa"),
      "baseFeePerGas" -> hexes("0x1", "0x2", "0x3"),
      "gasUsedRatio" -> ratios(0.5, 0.25),
      "baseFeePerBlobGas" -> hexes("0x0", "0x0", "0x0"),
      "blobGasUsedRatio" -> ratios(0.0, 0.0)
    )
    fieldsOf(response) shouldBe expected
  }

  it should "write a row of rewards per block when percentiles were asked for" taggedAs (UnitTest, RPCTest) in {
    val response: FeeHistoryResponse = FeeHistoryResponse(
      oldestBlock = BigInt(10),
      baseFeePerGas = Seq(BigInt(1), BigInt(2), BigInt(3)),
      gasUsedRatio = Seq(0.5, 0.25),
      reward = Some(Seq(Seq(BigInt(1), BigInt(2)), Seq(BigInt(0), BigInt(0)))),
      baseFeePerBlobGas = Seq(BigInt(0), BigInt(0), BigInt(0)),
      blobGasUsedRatio = Seq(0.0, 0.0)
    )
    val fields: Map[String, JValue] = fieldsOf(response)
    fields.keySet shouldBe (AllButReward + "reward")
    fields("reward") shouldBe JArray(List(hexes("0x1", "0x2"), hexes("0x0", "0x0")))
  }

  it should "leave reward out when it has no row, as an omitempty field" taggedAs (UnitTest, RPCTest) in {
    val response: FeeHistoryResponse = FeeHistoryResponse(
      oldestBlock = BigInt(10),
      baseFeePerGas = Seq(BigInt(1), BigInt(2)),
      gasUsedRatio = Seq(0.5),
      reward = Some(Seq.empty),
      baseFeePerBlobGas = Seq(BigInt(0), BigInt(0)),
      blobGasUsedRatio = Seq(0.0)
    )
    fieldsOf(response).keySet shouldBe AllButReward
  }
