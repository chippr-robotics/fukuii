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
import com.chipprbots.ethereum.jsonrpc.mcp.McpStateless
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
    post(ping, RawHeader("MCP-Protocol-Version", "1999-01-01")) ~> server() ~> check {
      status shouldBe StatusCodes.BadRequest
    }
    post(ping, RawHeader("MCP-Protocol-Version", "2025-06-18")) ~> server() ~> check(status shouldBe StatusCodes.OK)
  }

  // --- the stateless revision, 2026-07-28 (B-1259) ---

  private def stateless(
      method: String,
      extra: String = "",
      version: String = "2026-07-28",
      capabilities: Boolean = true
  ): String =
    val caps = if capabilities then s""", "${McpStateless.CapabilitiesKey}": {}""" else ""
    s"""{"jsonrpc":"2.0","id":7,"method":"$method","params":{$extra"_meta":{"${McpStateless.VersionKey}":"$version"$caps}}}"""

  private def mirrored(method: String, name: Option[String] = None, version: String = "2026-07-28"): Seq[HttpHeader] =
    Seq(RawHeader("MCP-Protocol-Version", version), RawHeader("Mcp-Method", method)) ++
      name.map(RawHeader("Mcp-Name", _))

  private def refused(status: StatusCode, code: Int)(request: HttpRequest): Unit =
    val before = ran.get
    request ~> server() ~> check {
      withClue(responseAs[String]) {
        this.status shouldBe status
        errorCode shouldBe JInt(code)
        parse(responseAs[String]) \ "id" shouldBe JInt(7)
      }
    }
    ran.get shouldBe before

  it should "run a stateless request whose headers say what its body says" taggedAs (UnitTest, RPCTest) in {
    post(stateless("tools/list"), mirrored("tools/list")*) ~> server() ~> check(status shouldBe StatusCodes.OK)
    val call = stateless("tools/call", """"name":"get_block",""")
    val encoded = "=?base64?" + java.util.Base64.getEncoder.encodeToString("get_block".getBytes("UTF-8")) + "?="
    for name <- List("get_block", encoded) do
      withClue(name)(post(call, mirrored("tools/call", Some(name))*) ~> server() ~> check {
        status shouldBe StatusCodes.OK
      })
  }

  it should "hand a prompt its arguments, in both forms of request" taggedAs (UnitTest, RPCTest) in {
    val prompt = "mcp_diagnose_transaction"
    val params = s""""name":"$prompt","arguments":{"hash":"0x12"}"""
    val earlier = post(s"""{"jsonrpc":"2.0","id":7,"method":"prompts/get","params":{$params}}""")
    val now = post(stateless("prompts/get", s"$params,"), mirrored("prompts/get", Some(prompt))*)
    for request <- List(earlier, now) do
      request ~> server() ~> check {
        status shouldBe StatusCodes.OK
        val JArray(List(_, JArray(List(sent)))) = parse(responseAs[String]) \ "result": @unchecked
        sent \ "arguments" \ "hash" shouldBe JString("0x12")
      }
    refused(StatusCodes.BadRequest, -32020)(
      post(stateless("prompts/get", s"$params,"), mirrored("prompts/get", Some("mcp_peer_management"))*)
    )
  }

  it should "refuse a stateless request whose headers are missing or say something else" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val list = stateless("tools/list")
    val call = stateless("tools/call", """"name":"get_block",""")
    val read = stateless("resources/read", """"uri":"fukuii://node/status",""")
    for request <- List(
        post(list),
        post(list, RawHeader("MCP-Protocol-Version", "2025-11-25"), RawHeader("Mcp-Method", "tools/list")),
        post(list, RawHeader("MCP-Protocol-Version", "2026-07-28")),
        post(stateless("tools/list", version = "2025-11-25"), mirrored("tools/list")*),
        post(list, mirrored("TOOLS/LIST")*),
        post(call, mirrored("tools/call")*),
        post(call, mirrored("tools/call", Some("stratum_status"))*),
        post(call, mirrored("tools/call", Some("=?base64?!!?="))*),
        post(read, mirrored("resources/read", Some("fukuii://node/config"))*)
      )
    do withClue(request.headers)(refused(StatusCodes.BadRequest, -32020)(request))
  }

  it should "refuse a stateless request without its metadata, of an unknown revision, or for a method that is not there" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val bare = """{"jsonrpc":"2.0","id":7,"method":"server/discover","params":{}}"""
    refused(StatusCodes.BadRequest, -32602)(post(bare, mirrored("server/discover")*))
    refused(StatusCodes.BadRequest, -32602)(
      post(stateless("tools/list", capabilities = false), mirrored("tools/list")*)
    )
    post(stateless("tools/list", version = "2099-01-01"), mirrored("tools/list", version = "2099-01-01")*) ~>
      server() ~> check {
        status shouldBe StatusCodes.BadRequest
        errorCode shouldBe JInt(-32022)
        val data = parse(responseAs[String]) \ "error" \ "data"
        (data \ "supported")(0) shouldBe JString("2026-07-28")
        data \ "requested" shouldBe JString("2099-01-01")
      }
    for method <- List("initialize", "ping", "subscriptions/listen", "eth_blockNumber") do
      withClue(method)(refused(StatusCodes.NotFound, -32601)(post(stateless(method), mirrored(method)*)))
    post(s"[${stateless("tools/list")}]", mirrored("tools/list")*) ~> server() ~> check {
      status shouldBe StatusCodes.BadRequest
    }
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
