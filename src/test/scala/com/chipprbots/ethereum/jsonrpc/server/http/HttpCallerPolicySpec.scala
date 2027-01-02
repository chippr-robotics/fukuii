package com.chipprbots.ethereum.jsonrpc.server.http

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.headers.Host
import org.apache.pekko.http.scaladsl.model.headers.HttpOrigin
import org.apache.pekko.http.scaladsl.model.headers.Origin
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.headers.`Access-Control-Request-Method`
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest

import cats.effect.IO

import scala.concurrent.Await
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.jsonrpc.*
import com.chipprbots.ethereum.jsonrpc.server.controllers.ApisBase
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Logger

/** Who the HTTP listener answers: the Host header ([[HttpCallerPolicy]]), the Origin header and the content type, on
  * the route and, for what only Pekko's own parser decides, on a bound listener.
  */
class HttpCallerPolicySpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private val ran = new AtomicInteger(0)

  private object Controller extends JsonRpcBaseController with ApisBase with Logger:
    private val echo: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = { case r =>
      ran.incrementAndGet()
      IO.pure(JsonRpcResponse("2.0", Some(JBool(true)), None, r.id.getOrElse(JNull)))
    }
    override def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]]] =
      Map("eth" -> echo, "miner" -> echo, "mcp" -> echo)
    override def enabledApis: Seq[String] = Seq("eth", "miner", "mcp")
    override def available: List[String] = List("eth", "miner", "mcp")
    override protected def callStats: RpcCallStats = new RpcCallStats
    @SuppressWarnings(Array("scalafix:DisableSyntax.null"))
    override val config: JsonRpcConfig = null
    implicit override def executionContext: scala.concurrent.ExecutionContext = system.dispatcher

  private object Healthy extends JsonRpcHealthChecker:
    override def healthCheck: IO[HealthcheckResponse] = IO.pure(HealthcheckResponse(Nil))
    override def readinessCheck(): IO[HealthcheckResponse] = IO.pure(HealthcheckResponse(Nil))

  private class Config(names: Seq[String], origins: HttpOriginMatcher, bound: String) extends JsonRpcHttpServerConfig:
    override val mode: String = "http"
    override val enabled: Boolean = true
    override val interface: String = bound
    override val port: Int = 0
    override val corsAllowedOrigins: HttpOriginMatcher = origins
    override val allowedHosts: Seq[String] = names
    override val rateLimit: RateLimitConfig = new RateLimitConfig:
      override val enabled: Boolean = false
      override val minRequestInterval: FiniteDuration = 1.second
      override val latestTimestampCacheSize: Int = 1

  private def server(
      names: Seq[String] = Nil,
      origins: HttpOriginMatcher = HttpOriginMatcher(),
      bound: String = "localhost"
  ): InsecureJsonRpcHttpServer =
    new InsecureJsonRpcHttpServer(Controller, Healthy, new Config(names, origins, bound))

  private val Body = """{"jsonrpc":"2.0","method":"miner_start","params":[],"id":1}"""

  private def textPost(uri: String) =
    HttpRequest(HttpMethods.POST, uri, entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, Body))

  private def json(uri: String = "/") =
    HttpRequest(HttpMethods.POST, uri, entity = HttpEntity(ContentTypes.`application/json`, Body))

  private def host(name: String, port: Int = 8546) =
    Host(Uri.Host(name), port)

  private def statusOf(route: Route, request: HttpRequest): StatusCode =
    request ~> Route.seal(route) ~> check(status)

  // ---- Host ------------------------------------------------------------------------------------------------------

  "the HTTP listener with allowed-hosts set" should "serve loopback names, IP literals, the interface and listed names" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val route = server(Seq("fukuii", "RPC.Example.Com:443"), bound = "mynode").route
    val served = Seq(
      "localhost",
      "LOCALHOST",
      "localhost.",
      "dash.localhost",
      "127.0.0.1",
      "192.168.1.20",
      "[::1]",
      "[::FFFF:1]",
      "[fe80::1]",
      "mynode",
      "fukuii",
      "FUKUII",
      "rpc.example.com"
    )
    served.foreach { name =>
      withClue(s"$name: ")(statusOf(route, json().addHeader(host(name))) shouldBe StatusCodes.OK)
    }
  }

  it should "refuse any other name, on every route, naming the setting, and run nothing" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val route = server(Seq("fukuii")).route
    val before = ran.get
    val requests = Seq(
      json(),
      json("/mcp"),
      json("/graphql"),
      HttpRequest(HttpMethods.GET, "/health"),
      HttpRequest(HttpMethods.GET, "/readiness"),
      HttpRequest(HttpMethods.GET, "/healthcheck"),
      HttpRequest(HttpMethods.GET, "/buildinfo"),
      HttpRequest(HttpMethods.OPTIONS, "/")
    )
    requests.foreach { request =>
      request.addHeader(host("fukuii-primary")) ~> Route.seal(route) ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("fukuii.network.rpc.http.allowed-hosts")
        responseAs[String] should include("'fukuii-primary'")
      }
    }
    Seq("127.1", "localhost.example.com", "notlocalhost").foreach { name =>
      withClue(s"$name: ")(statusOf(route, json().addHeader(host(name))) shouldBe StatusCodes.Forbidden)
    }
    ran.get shouldBe before
  }

  it should "serve every name where the list is \"*\"" taggedAs (UnitTest, RPCTest) in {
    statusOf(server(Seq("*")).route, json().addHeader(host("anything.example"))) shouldBe StatusCodes.OK
  }

  "the HTTP listener with no allowed-hosts" should "serve another name, and log each once with the setting" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val route = server().route
    val (answers, events) =
      LogCapture.captureFrom(LogCapture.callingThread, classOf[HttpCallerPolicy].getName) {
        Seq("fukuii", "fukuii", "Fukuii", "other.example").map(n => statusOf(route, json().addHeader(host(n))))
      }
    answers.foreach(_ shouldBe StatusCodes.OK)
    val lines = events.map(_.getFormattedMessage)
    lines should have size 2
    lines.head should include("fukuii.network.rpc.http.allowed-hosts")
  }

  it should "name only the first 16, and say once that further names are not shown" taggedAs (UnitTest, RPCTest) in {
    val route = server().route
    val (_, events) =
      LogCapture.captureFrom(LogCapture.callingThread, classOf[HttpCallerPolicy].getName) {
        (1 to 20).map(i => statusOf(route, json().addHeader(host(s"name$i"))))
      }
    val lines = events.map(_.getFormattedMessage)
    lines should have size 17
    lines.count(_.contains("further names are not shown")) shouldBe 1
    lines.last should include("further names are not shown")
  }

  "allowed-hosts" should "be empty where a configuration does not carry it, and read as a list or one string" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val base = ConfigFactory.load().getConfig("fukuii")
    JsonRpcHttpServerConfig(base).allowedHosts shouldBe Nil
    JsonRpcHttpServerConfig(base.withoutPath("network.rpc.http.allowed-hosts")).allowedHosts shouldBe Nil
    def read(value: String) = JsonRpcHttpServerConfig(
      ConfigFactory.parseString(s"network.rpc.http.allowed-hosts = $value").withFallback(base)
    ).allowedHosts
    read("""["a", "b.example"]""") shouldBe Seq("a", "b.example")
    read("\"a, b.example\"") shouldBe Seq("a", "b.example")
    read("null") shouldBe Nil
    read("""["*", "rpc.example.com:443", "192.168.1.2", "[::1]:8546", "fe80::1"]""") should have size 5
  }

  it should "refuse the start on an entry that is not a host name, showing the right form" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val base = ConfigFactory.load().getConfig("fukuii")
    Seq(
      "https://rpc.example.com",
      "http://fukuii:8546",
      "rpc.example.com/",
      "a b",
      "*.example.com",
      "fukuii:http"
    ).foreach { entry =>
      val config = ConfigFactory.parseString(s"network.rpc.http.allowed-hosts = [\"$entry\"]").withFallback(base)
      val refused = intercept[IllegalArgumentException](JsonRpcHttpServerConfig(config).allowedHosts)
      refused.getMessage should include(s"'$entry' is not a host name")
      refused.getMessage should include("\"rpc.example.com\"")
    }
  }

  // ---- Origin ----------------------------------------------------------------------------------------------------

  private val Own = HttpOrigin("http://localhost:8546")

  "the Origin check" should "refuse a page's Origin by default, the one equal to the Host included" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val route = server().route
    val before = ran.get
    Seq(
      json().addHeader(host("localhost")).addHeader(Origin(Own)),
      json().addHeader(host("elsewhere.example")).addHeader(Origin(HttpOrigin("http://elsewhere.example:8546"))),
      json().addHeader(Origin(Seq.empty[HttpOrigin])),
      json().addHeader(RawHeader("Origin", "not an origin")),
      HttpRequest(HttpMethods.GET, "/health").addHeader(Origin(Own))
    ).foreach(request => statusOf(route, request) shouldBe StatusCodes.Forbidden)
    ran.get shouldBe before
  }

  it should "serve a configured Origin and its preflight, and no other" taggedAs (UnitTest, RPCTest) in {
    val route = server(origins = HttpOriginMatcher(Own)).route
    def preflight(origin: HttpOrigin) = HttpRequest(HttpMethods.OPTIONS, "/")
      .addHeader(Origin(origin))
      .addHeader(`Access-Control-Request-Method`(HttpMethods.POST))
    statusOf(route, json().addHeader(Origin(Own))) shouldBe StatusCodes.OK
    statusOf(route, preflight(Own)) shouldBe StatusCodes.OK
    val other = HttpOrigin("http://other.example")
    statusOf(route, json().addHeader(Origin(other))) shouldBe StatusCodes.Forbidden
    statusOf(route, preflight(other)) shouldBe StatusCodes.Forbidden
  }

  it should "leave \"*\" serving what it served" taggedAs (UnitTest, RPCTest) in {
    val route = server(origins = HttpOriginMatcher.*).route
    statusOf(route, json().addHeader(Origin(HttpOrigin("http://other.example")))) shouldBe StatusCodes.OK
    statusOf(route, json().addHeader(RawHeader("Origin", "not an origin"))) shouldBe StatusCodes.OK
  }

  it should "refuse two Origin headers, a listed one first included" taggedAs (UnitTest, RPCTest) in {
    val route = server(origins = HttpOriginMatcher(Own)).route
    val twice = json().withHeaders(Origin(Own), Origin(HttpOrigin("http://other.example")))
    statusOf(route, twice) shouldBe StatusCodes.Forbidden
  }

  // ---- content type ----------------------------------------------------------------------------------------------

  "the HTTP listener" should "run nothing posted as anything but application/json" taggedAs (UnitTest, RPCTest) in {
    val route = server().route
    val before = ran.get
    Seq("/", "/mcp").foreach { uri =>
      withClue(s"$uri: ")(statusOf(route, textPost(uri)) shouldBe StatusCodes.UnsupportedMediaType)
    }
    ran.get shouldBe before
  }

  // ---- a bound listener ------------------------------------------------------------------------------------------

  "a bound listener" should "hold the same rules for the headers as they arrive" taggedAs (UnitTest, RPCTest) in {
    val binding = Await.result(Http().newServerAt("127.0.0.1", 0).bind(server(Seq("fukuii")).route), 10.seconds)
    def send(lines: String*): Int = request("1.1", lines)
    def send10(lines: String*): Int = request("1.0", lines)
    def request(version: String, lines: Seq[String]): Int =
      val socket = new Socket()
      try
        socket.connect(new InetSocketAddress("127.0.0.1", binding.localAddress.getPort), 5000)
        socket.setSoTimeout(30000)
        val head = s"POST / HTTP/$version" +: lines :+ s"Content-Length: ${Body.length}" :+ "Connection: close"
        socket.getOutputStream.write((head ++ Seq("", Body)).mkString("\r\n").getBytes(StandardCharsets.UTF_8))
        new String(socket.getInputStream.readAllBytes(), StandardCharsets.UTF_8).split(' ')(1).toInt
      finally socket.close()
    val json = "Content-Type: application/json"
    val local = "Host: 127.0.0.1:8546"
    try
      send(local, json) shouldBe 200
      send("HOST: [::1]:8546", json) shouldBe 200
      send("Host: FUKUII:8546", "content-type: Application/JSON; charset=utf-8") shouldBe 200
      send("Host: elsewhere.example:8546", json) shouldBe 403
      // no Host, two of them, one that cannot be read: Pekko's parser refuses these itself
      send(json) shouldBe 400
      send(local, "Host: elsewhere.example", json) shouldBe 400
      send("Host: a b", json) shouldBe 400
      Seq("null", "", "junk", "file://", "app://.", "http://a.example:999999", "http://a.example").foreach { origin =>
        withClue(s"Origin: $origin: ")(send(local, json, s"Origin: $origin") shouldBe 403)
      }
      send(local, json, "Origin: http://a.example", "Origin: http://b.example") shouldBe 403
      // parameters do not change the type
      send(local, "Content-Type: application/json; foo=bar") shouldBe 200
      // HTTP/1.0 needs a Host header here too
      send10(json) shouldBe 400
      send(local) shouldBe 415
      send(local, "Content-Type: text/plain", json) shouldBe 400
    finally Await.result(binding.unbind(), 10.seconds): Unit
  }
