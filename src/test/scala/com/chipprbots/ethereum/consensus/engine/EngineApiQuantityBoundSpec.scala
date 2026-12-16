package com.chipprbots.ethereum.consensus.engine

import cats.effect.unsafe.implicits.global

import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.testing.Tags.*

/** A quantity past 256 bits is refused as invalid params before it is converted to a number, whose cost grows faster
  * than the length of the string.
  */
class EngineApiQuantityBoundSpec extends AnyFlatSpec with Matchers:

  private val controller =
    new EngineApiController(new EngineApiService(null, null, null, null, None)(using null, null) {})

  private def rangeRequest(start: String, count: String): JsonRpcRequest =
    JsonRpcRequest(
      "2.0",
      "engine_getPayloadBodiesByRangeV1",
      Some(JArray(List(JString(start), JString(count)))),
      Some(JInt(7))
    )

  "engine_getPayloadBodiesByRange" should "answer -32602 with the request id for a quantity of 600,000 digits, at once" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val started = System.nanoTime()
    val long = "0x" + "ab" * 300000
    for request <- Seq(rangeRequest(long, "0x1"), rangeRequest("0x1", long)) do
      val response = controller.handleRequest(request).unsafeRunSync()
      response.error.map(_.code) shouldBe Some(-32602)
      response.id shouldBe JInt(7)
    ((System.nanoTime() - started) / 1000000L) should be < 2000L
  }

  it should "still read a quantity of 64 digits" taggedAs (UnitTest, RPCTest) in {
    // 64 digits is 256 bits: past the bound check, so the answer is not the bound's -32602 message
    val widest = "0x" + "f" * 64
    val response = controller.handleRequest(rangeRequest("0x0", widest)).unsafeRunSync()
    response.error.map(_.message) should not be Some(
      com.chipprbots.ethereum.jsonrpc.serialization.HexQuantityGuard.Message
    )
  }
