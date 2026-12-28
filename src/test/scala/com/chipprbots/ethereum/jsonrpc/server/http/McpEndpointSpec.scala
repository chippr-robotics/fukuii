package com.chipprbots.ethereum.jsonrpc.server.http

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.Http.ServerBinding
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.headers.HttpOrigin
import org.apache.pekko.http.scaladsl.model.headers.Origin
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest

import cats.effect.IO

import scala.concurrent.Future
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.jsonrpc.*
import com.chipprbots.ethereum.jsonrpc.server.controllers.ApisBase
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Logger

/** `/mcp`, the MCP Streamable HTTP transport, over a controller that answers each method with its name and params
  * (B-1258; MCP 2025-11-25, basic/transports).
  */
class McpEndpointSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private val ran = new AtomicInteger(0)

  private class Echo(apis: Seq[String]) extends JsonRpcBaseController with ApisBase with Logger:
    private val echo: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = { case r =>
      ran.incrementAndGet()
      val params = r.params.getOrElse(JNull)
      IO.pure(
        JsonRpcResponse("2.0", Some(JArray(List(JString(r.method), params))), None, r.id.getOrElse(JNull))
      )
    }
    override def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]]] =
      Map("mcp" -> echo, "eth" -> echo)
    override def enabledApis: Seq[String] = apis
    override def available: List[String] = List("mcp", "eth")
    override protected def callStats: RpcCallStats = new RpcCallStats
    @SuppressWarnings(Array("scalafix:DisableSyntax.null"))
    override val config: JsonRpcConfig = null
    implicit override def executionContext: scala.concurrent.ExecutionContext = system.dispatcher

  private class Config(origins: HttpOriginMatcher) extends JsonRpcHttpServerConfig:
    override val mode: String = "http"
    override val enabled: Boolean = true
    override val interface: String = "127.0.0.1"
    override val port: Int = 0
    override val corsAllowedOrigins: HttpOriginMatcher = origins
    override val rateLimit: RateLimitConfig = new RateLimitConfig:
      override val enabled: Boolean = false
      override val minRequestInterval: FiniteDuration = 1.second
      override val latestTimestampCacheSize: Int = 1

  private object Healthy extends JsonRpcHealthChecker:
    override def healthCheck: IO[HealthcheckResponse] = IO.pure(HealthcheckResponse(Nil))
    override def readinessCheck(): IO[HealthcheckResponse] = IO.pure(HealthcheckResponse(Nil))

  // class parameters, so that they are set before the trait's `route` reads them
  private class Server(
      val jsonRpcController: JsonRpcBaseController,
      val config: JsonRpcHttpServerConfig,
      val jsonRpcHealthChecker: JsonRpcHealthChecker,
      val actorSystem: ActorSystem
  ) extends JsonRpcHttpServer:
    override def corsAllowedOrigins: HttpOriginMatcher = config.corsAllowedOrigins
    override def run(): Future[ServerBinding] = bind()

  private def server(apis: Seq[String] = Seq("eth", "mcp"), origins: HttpOriginMatcher = HttpOriginMatcher.*): Route =
    Route.seal(new Server(new Echo(apis), new Config(origins), Healthy, system).route)

  private def post(body: String, headers: HttpHeader*): HttpRequest =
    HttpRequest(
      HttpMethods.POST,
      "/mcp",
      headers.toList,
      HttpEntity(ContentTypes.`application/json`, body)
    )

  private def errorCode: JValue = parse(responseAs[String]) \ "error" \ "code"

  "/mcp" should "answer a request sent with an object of params" taggedAs (UnitTest, RPCTest) in {
    post("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x"}}""") ~> server() ~> check {
      status shouldBe StatusCodes.OK
      contentType.mediaType shouldBe MediaTypes.`application/json`
      (parse(responseAs[String]) \ "result")(0) shouldBe JString("tools/call")
    }
  }

  it should "take a notification with an empty 202" taggedAs (UnitTest, RPCTest) in {
    for body <- List(
        """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
        """[{"jsonrpc":"2.0","method":"notifications/initialized"}]"""
      )
    do
      withClue(body)(post(body) ~> server() ~> check {
        status shouldBe StatusCodes.Accepted
        responseAs[String] shouldBe empty
      })
  }

  it should "run nothing for a message without an id, and refuse one that is no notification" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val call = """{"jsonrpc":"2.0","method":"tools/call","params":{"name":"x"}}"""
    val before = ran.get
    post(call) ~> server() ~> check {
      status shouldBe StatusCodes.BadRequest
      errorCode shouldBe JInt(-32600)
    }
    post(s"[$call]") ~> server() ~> check(status shouldBe StatusCodes.Accepted)
    post("""{"jsonrpc":"2.0","method":"notifications/any"}""") ~> server() ~> check(
      status shouldBe StatusCodes.Accepted
    )
    ran.get shouldBe before
  }

  it should "answer 413 to a body too large and 415 to one that is not sent as JSON" taggedAs (UnitTest, RPCTest) in {
    val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
    HttpRequest(HttpMethods.POST, "/mcp", entity = HttpEntity(ping)) ~> server() ~> check {
      status shouldBe StatusCodes.UnsupportedMediaType
    }
    val large = HttpEntity(ContentTypes.`application/json`, ping).withSizeLimit(10)
    HttpRequest(HttpMethods.POST, "/mcp", entity = large) ~> server() ~> check {
      status shouldBe StatusCodes.ContentTooLarge
    }
  }

  it should "answer 405 to GET and DELETE: it keeps no session and opens no stream" taggedAs (UnitTest, RPCTest) in {
    for method <- List(HttpMethods.GET, HttpMethods.DELETE) do
      HttpRequest(method, "/mcp") ~> server() ~> check(status shouldBe StatusCodes.MethodNotAllowed)
  }

  it should "be a 404 where the listener does not serve mcp" taggedAs (UnitTest, RPCTest) in {
    post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""") ~> server(Seq("eth")) ~> check {
      status shouldBe StatusCodes.NotFound
    }
  }

  it should "serve no method but MCP's, alone or in a batch" taggedAs (UnitTest, RPCTest) in {
    val eth = """{"jsonrpc":"2.0","id":1,"method":"eth_blockNumber","params":[]}"""
    post(eth) ~> server() ~> check(errorCode shouldBe JInt(-32601))
    post(s"""[$eth,{"jsonrpc":"2.0","id":2,"method":"ping"}]""") ~> server() ~> check {
      val answers = parse(responseAs[String])
      (answers(0) \ "error" \ "code") shouldBe JInt(-32601)
      (answers(1) \ "result")(0) shouldBe JString("ping")
    }
  }

  it should "refuse a body that is not JSON-RPC, and a protocol version it does not speak, with a 400" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
    for (body, code) <- List("{" -> -32700, "[]" -> -32600, """{"id":1,"method":"ping"}""" -> -32600) do
      withClue(body)(post(body) ~> server() ~> check {
        status shouldBe StatusCodes.BadRequest
        errorCode shouldBe JInt(code)
      })
    post(ping, RawHeader("MCP-Protocol-Version", "2026-07-28")) ~> server() ~> check {
      status shouldBe StatusCodes.BadRequest
      errorCode shouldBe JInt(-32600)
    }
    post(ping, RawHeader("MCP-Protocol-Version", "2025-06-18")) ~> server() ~> check(status shouldBe StatusCodes.OK)
  }

  it should "refuse a foreign Origin with a 403 (DNS rebinding)" taggedAs (UnitTest, RPCTest) in {
    val route = server(origins = HttpOriginMatcher(HttpOrigin("http://localhost:3000")))
    val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
    post(ping, Origin(HttpOrigin("http://evil.example"))) ~> route ~> check(status shouldBe StatusCodes.Forbidden)
    post(ping, Origin(HttpOrigin("http://localhost:3000"))) ~> route ~> check(status shouldBe StatusCodes.OK)
    post(ping) ~> route ~> check(status shouldBe StatusCodes.OK)
  }

  "The root endpoint" should "still answer MCP calls beside the Ethereum API" taggedAs (UnitTest, RPCTest) in {
    HttpRequest(
      HttpMethods.POST,
      "/",
      entity = HttpEntity(
        ContentTypes.`application/json`,
        """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
      )
    ) ~> server() ~> check((parse(responseAs[String]) \ "result")(0) shouldBe JString("tools/list"))
  }
