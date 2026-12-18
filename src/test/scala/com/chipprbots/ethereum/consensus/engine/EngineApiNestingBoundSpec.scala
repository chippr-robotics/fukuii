package com.chipprbots.ethereum.consensus.engine

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.http.scaladsl.model.HttpEntity
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.headers.Authorization
import org.apache.pekko.http.scaladsl.model.headers.OAuth2BearerToken
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest

import cats.effect.IO

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*

/** The Engine API's HTTP route reads a body nested no deeper than `JsonDepthGuard.MaxDepth`: a deeper one is answered
  * with the -32700 parse error and a null id, on a route that keeps answering. The check follows the JWT check, so a
  * request without a valid token is refused as before.
  */
class EngineApiNestingBoundSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest with BeforeAndAfterAll:

  private val secretHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
  private val secret: Array[Byte] = secretHex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def b64(text: String): String = Base64.getUrlEncoder.withoutPadding.encodeToString(text.getBytes(UTF_8))

  private def token: String =
    val input = s"${b64("""{"alg":"HS256","typ":"JWT"}""")}.${b64(s"""{"iat":${Instant.now().getEpochSecond}}""")}"
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret, "HmacSHA256"))
    s"$input.${Base64.getUrlEncoder.withoutPadding.encodeToString(mac.doFinal(input.getBytes(UTF_8)))}"

  private val controller: EngineApiController =
    new EngineApiController(new EngineApiService(null, null, null, null, None)(using null, null) {}):
      override def handleRequest(request: JsonRpcRequest): IO[JsonRpcResponse] =
        IO.pure(JsonRpcResponse("2.0", Some(JString("ok")), None, request.id.getOrElse(JNull)))

  private val config =
    EngineApiHttpServer.Config(enabled = true, interface = "127.0.0.1", port = 0, jwtSecretPath = None)

  private val log = new EngineCallLog(() => 42_000L)
  private val server = new EngineApiHttpServer(controller, new JwtAuthenticator(secretHex, log), config, log)

  override def afterAll(): Unit =
    server.stopSync()
    super.afterAll()

  private def post(body: String, authorised: Boolean = true) =
    val request = Post("/", HttpEntity(ContentTypes.`application/json`, body))
    if authorised then request.addHeader(Authorization(OAuth2BearerToken(token))) else request

  private def nested(depth: Int): String = "[" * depth + "]" * depth

  "the Engine API route" should "answer a body nested far deeper than any request with -32700 and a null id" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val deep = s"""{"jsonrpc":"2.0","id":1,"method":"engine_exchangeCapabilities","params":${nested(20000)}}"""
    post(deep) ~> server.route ~> check {
      // in a 200, as go-ethereum's auth port answers a JSON-RPC error (B-974)
      status shouldBe StatusCodes.OK
      val json = parse(responseAs[String])
      json \ "error" \ "code" shouldBe JInt(-32700)
      json \ "id" shouldBe JNull
    }
    // the route is still answering
    post("""{"jsonrpc":"2.0","id":2,"method":"engine_exchangeCapabilities","params":[[]]}""") ~> server.route ~> check {
      status shouldBe StatusCodes.OK
      parse(responseAs[String]) \ "result" shouldBe JString("ok")
    }
  }

  it should "still read a body nested well below the bound, in a batch too" taggedAs (UnitTest, RPCTest) in {
    val shallow = s"""[{"jsonrpc":"2.0","id":3,"method":"engine_x","params":[{"a":${nested(50)}}]}]"""
    post(shallow) ~> server.route ~> check {
      status shouldBe StatusCodes.OK
      (parse(responseAs[String]) \ "id") should not be JNothing
    }
  }

  it should "answer a body that is not one JSON value -32700, id null, in a 200 (B-974)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    for body <- List(
        """{"jsonrpc":"2.0","id":1,"method":"engine_x"""",
        "{",
        """{"jsonrpc":"2.0","id":1,"method":"engine_x",}"""
      )
    do
      post(body) ~> server.route ~> check {
        withClue(body) {
          status shouldBe StatusCodes.OK
          val json = parse(responseAs[String])
          json \ "error" \ "code" shouldBe JInt(-32700)
          json \ "id" shouldBe JNull
        }
      }
  }

  it should "answer no notification, an empty batch with one error, and a 1.0 request -32600 with its id (B-974)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    post("""{"jsonrpc":"2.0","method":"engine_x","params":[]}""") ~> server.route ~> check {
      status shouldBe StatusCodes.OK
      responseAs[String] shouldBe ""
    }
    post("""[{"jsonrpc":"2.0","method":"engine_x"},{"jsonrpc":"2.0","id":7,"method":"engine_x"}]""") ~> server.route ~>
      check {
        val answers = parse(responseAs[String])
        answers.children.map(_ \ "id") shouldBe List(JInt(7))
      }
    post("[]") ~> server.route ~> check {
      val json = parse(responseAs[String])
      json \ "error" \ "code" shouldBe JInt(-32600)
      json \ "id" shouldBe JNull
    }
    post("""{"jsonrpc":"1.0","id":8,"method":"engine_x"}""") ~> server.route ~> check {
      val json = parse(responseAs[String])
      json \ "error" \ "code" shouldBe JInt(-32600)
      json \ "id" shouldBe JInt(8)
    }
  }

  it should "refuse a deep body without a token as it refuses any request without one" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    post(nested(20000), authorised = false) ~> server.route ~> check {
      status shouldBe StatusCodes.Unauthorized
    }
  }
