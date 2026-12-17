package com.chipprbots.ethereum.consensus.engine

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import cats.effect.IO

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*

/** A bound Engine API server reads a request as large as a block at EIP-7934's size limit (B-984). Such a
  * `engine_newPayload` is about 16 MB of JSON, since hex doubles the 8 MiB of RLP; Pekko's 8m default answered it 413
  * Content Too Large, and every hive `eels/consume-sync` fixture failed so. The route testkit does not apply the
  * server's parsing limits, so this binds a real listener.
  */
class EngineApiBodyLimitSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val secretHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
  private val secret: Array[Byte] = secretHex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def b64(text: String): String = Base64.getUrlEncoder.withoutPadding.encodeToString(text.getBytes(UTF_8))

  private def token: String =
    val input = s"${b64("""{"alg":"HS256","typ":"JWT"}""")}.${b64(s"""{"iat":${Instant.now().getEpochSecond}}""")}"
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret, "HmacSHA256"))
    s"$input.${Base64.getUrlEncoder.withoutPadding.encodeToString(mac.doFinal(input.getBytes(UTF_8)))}"

  /** Answers with the length of the first parameter, so the test sees the whole body reached the handler. */
  private val controller: EngineApiController =
    new EngineApiController(new EngineApiService(null, null, null, null, None)(using null, null) {}):
      override def handleRequest(request: JsonRpcRequest): IO[JsonRpcResponse] =
        val length = request.params.flatMap(_.arr.headOption).collect { case JString(s) => s.length }.getOrElse(-1)
        IO.pure(JsonRpcResponse("2.0", Some(JInt(length)), None, request.id.getOrElse(JNull)))

  private val log = new EngineCallLog(enabled = false)
  private val server = new EngineApiHttpServer(
    controller,
    new JwtAuthenticator(secretHex, log),
    EngineApiHttpServer.Config(enabled = true, interface = "127.0.0.1", port = 0, jwtSecretPath = None),
    log
  )
  private lazy val port = Await.result(server.start(), 10.seconds).localAddress.getPort
  private val client = HttpClient.newHttpClient()

  override def afterAll(): Unit =
    server.stopSync()
    super.afterAll()

  private def post(hexChars: Int): HttpResponse[String] =
    val body = s"""{"jsonrpc":"2.0","id":1,"method":"engine_newPayloadV4","params":["0x${"ab" * (hexChars / 2)}"]}"""
    client
      .sendAsync(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:$port/"))
          .header("Authorization", s"Bearer $token")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
      .get(30, TimeUnit.SECONDS)

  "the Engine API server" should "read a 20 MB request, above Pekko's 8m default, whole" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val chars = 20 * 1024 * 1024
    val answer = post(chars)
    answer.statusCode() shouldBe 200
    parse(answer.body()) \ "result" shouldBe JInt(chars + 2)
  }

  it should "still answer a small request" taggedAs (UnitTest, RPCTest) in {
    val answer = post(64)
    answer.statusCode() shouldBe 200
    parse(answer.body()) \ "result" shouldBe JInt(66)
  }
