package com.chipprbots.ethereum.consensus.engine

import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JValue
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.testing.EngineTestChain
import com.chipprbots.ethereum.testing.Tags.*

/** The number of positional parameters of an Engine API call (B-1204).
  *
  * go-ethereum's RPC server refuses a call with more parameters than its method takes: -32602, "too many arguments,
  * want at most N", before the method runs. fukuii read the parameters it knew and ignored the rest, so a call built
  * for a later version of a method (one more parameter) was served as the earlier one.
  */
class EngineApiParameterCountSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  /** Each method the controller serves and the parameters execution-apis gives it. */
  private val methods: Seq[(String, Int)] = Seq(
    "engine_newPayloadV1" -> 1,
    "engine_newPayloadV2" -> 1,
    "engine_newPayloadV3" -> 3,
    "engine_newPayloadV4" -> 4,
    "engine_newPayloadV5" -> 4,
    "engine_forkchoiceUpdatedV1" -> 2,
    "engine_forkchoiceUpdatedV2" -> 2,
    "engine_forkchoiceUpdatedV3" -> 2,
    "engine_forkchoiceUpdatedV4" -> 3,
    "engine_getPayloadV1" -> 1,
    "engine_getPayloadV2" -> 1,
    "engine_getPayloadV3" -> 1,
    "engine_getPayloadV4" -> 1,
    "engine_getPayloadV5" -> 1,
    "engine_getPayloadV6" -> 1,
    "engine_exchangeCapabilities" -> 1,
    "engine_getClientVersionV1" -> 1,
    "engine_getBlobsV1" -> 1,
    "engine_getBlobsV2" -> 1,
    "engine_getPayloadBodiesByHashV1" -> 1,
    "engine_getPayloadBodiesByHashV2" -> 1,
    "engine_getPayloadBodiesByRangeV1" -> 2,
    "engine_getPayloadBodiesByRangeV2" -> 2
  )

  // the refusal comes before the method runs, so the service is never touched
  private val controller =
    new EngineApiController(
      new EngineApiService(null, null, null, null, None)(using null, null),
      None,
      EngineTestChain.config
    )

  private def call(method: String, count: Int) =
    val params: List[JValue] = List.fill(count)(JNull)
    controller.handleRequest(JsonRpcRequest("2.0", method, Some(JArray(params)), Some(JInt(9)))).unsafeRunSync()

  "An Engine API call" should {

    "be refused with -32602 when it carries one parameter more than its method takes" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      methods.foreach { case (method, most) =>
        val response = call(method, most + 1)
        withClue(s"$method with ${most + 1} parameters, error=${response.error}, result=${response.result}: ") {
          response.error.map(_.code) shouldBe Some(-32602)
          response.error.map(_.message) shouldBe Some(s"too many arguments, want at most $most")
          response.result shouldBe None
          response.id shouldBe JInt(9)
        }
      }
    }

    "not be refused for its count when it carries as many parameters as its method takes" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      // null parameters: each method refuses them for its own reason, which is not the count
      methods.foreach { case (method, most) =>
        val message = scala.util.Try(call(method, most)).toOption.flatMap(_.error).map(_.message).getOrElse("")
        withClue(s"$method with $most parameters: ")((message should not).include("too many arguments"))
      }
    }

    "list every engine method the controller serves" taggedAs (UnitTest, ConsensusTest) in {
      EngineApiController.MaxParams.keySet shouldBe methods.map(_._1).toSet
      EngineApiController.MaxParams shouldBe methods.toMap
    }
  }
