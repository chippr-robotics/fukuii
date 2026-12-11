package com.chipprbots.ethereum.admin

import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role

/** Spec 023 T016: the admin routes, and the listener's bind and stop. */
class AdminHttpServerSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private val config = AdminConfig(enabled = true, "127.0.0.1", 0, allowInsecureBind = false, readyLagBlocks = 64)

  private def snapshot(ready: Boolean, role: Role = Role.Ingest): HealthSnapshot =
    HealthSnapshot(
      role = role,
      chainKey = "mordor",
      chainId = 63,
      head = Some(BlockRef(10, ByteString(Array.fill(32)(1.toByte)))),
      finalized = None,
      sourceLag = Some(0),
      ready = ready,
      fenced = false,
      lifecycle = LifecycleState.Running,
      exportLag = None,
      exportQueueDepth = None,
      exportBufferBytes = None,
      exportLastError = None,
      exportState = None,
      retentionWindow = None,
      fault = None,
      seedBlock = None,
      version = "fukuii/test",
      timestamp = 1L
    )

  private def server(s: HealthSnapshot, system: org.apache.pekko.actor.ActorSystem = system): AdminHttpServer =
    new AdminHttpServer(config, IO.pure(s))(using system)

  private val jsonUtf8 = "application/json; charset=UTF-8"
  private def get(path: String) = HttpRequest(HttpMethods.GET, uri = path)
  private def post(path: String, body: String) =
    HttpRequest(HttpMethods.POST, uri = path, entity = HttpEntity(ContentTypes.`application/json`, body))

  private def isNotFound(): Unit =
    status shouldBe StatusCodes.NotFound
    contentType.toString shouldBe jsonUtf8
    val error = parse(responseAs[String]) \ "error"
    (error \ "code") shouldBe JString("not_found")
    (error \ "message") shouldBe a[JString]

  "GET /health" should "answer 200 with the body, in JSON and UTF-8" taggedAs (UnitTest, RPCTest) in {
    val s = snapshot(ready = true)
    get("/health") ~> server(s).route ~> check {
      status shouldBe StatusCodes.OK
      contentType.toString shouldBe jsonUtf8
      responseAs[String] shouldBe HealthReporter.render(s)
    }
  }

  it should "answer 200 when the node is not ready" taggedAs (UnitTest, RPCTest) in {
    val s = snapshot(ready = false)
    get("/health") ~> server(s).route ~> check {
      status shouldBe StatusCodes.OK
      (parse(responseAs[String]) \ "ready") shouldBe JBool(false)
    }
  }

  "GET /ready" should "answer 200 {\"ready\":true} when ready" taggedAs (UnitTest, RPCTest) in {
    get("/ready") ~> server(snapshot(ready = true)).route ~> check {
      status shouldBe StatusCodes.OK
      contentType.toString shouldBe jsonUtf8
      responseAs[String] shouldBe """{"ready":true}"""
    }
  }

  it should "answer 503 with the full health body when not ready" taggedAs (UnitTest, RPCTest) in {
    val s = snapshot(ready = false)
    get("/ready") ~> server(s).route ~> check {
      status shouldBe StatusCodes.ServiceUnavailable
      contentType.toString shouldBe jsonUtf8
      responseAs[String] shouldBe HealthReporter.render(s)
    }
  }

  "everything else" should "answer 404 with the error envelope, including a JSON-RPC POST to /" taggedAs
    (UnitTest, RPCTest) in {
      val route = server(snapshot(ready = true)).route
      val rpc = """{"jsonrpc":"2.0","method":"eth_blockNumber","params":[],"id":1}"""
      post("/", rpc) ~> route ~> check(isNotFound())
      post("/lifecycle/drain", "{}") ~> route ~> check(isNotFound())
      post("/lifecycle/fence", "") ~> route ~> check(isNotFound())
      post("/lifecycle/unfence", "") ~> route ~> check(isNotFound())
      post("/lifecycle/stop", "") ~> route ~> check(isNotFound())
      get("/") ~> route ~> check(isNotFound())
      get("/metrics") ~> route ~> check(isNotFound())
      get("/graphql") ~> route ~> check(isNotFound())
      get("/nope") ~> route ~> check(isNotFound())
      post("/health", "{}") ~> route ~> check(isNotFound())
      HttpRequest(HttpMethods.PUT, uri = "/ready") ~> route ~> check(isNotFound())
    }

  "the snapshot" should "be read afresh by each request once it is older than maxAge" taggedAs (UnitTest, RPCTest) in {
    var reads = 0
    val counting =
      new AdminHttpServer(config, IO { reads += 1; snapshot(ready = true) }, maxAge = Duration.Zero)(using system)
    get("/health") ~> counting.route ~> check(status shouldBe StatusCodes.OK)
    get("/ready") ~> counting.route ~> check(status shouldBe StatusCodes.OK)
    reads shouldBe 2
  }

  it should "answer a burst of requests within maxAge from one read" taggedAs (UnitTest, RPCTest) in {
    var reads = 0
    val memo = new AdminHttpServer(config, IO { reads += 1; snapshot(ready = true) }, maxAge = 1.hour)(using system)
    (1 to 5).foreach(_ => get("/health") ~> memo.route ~> check(status shouldBe StatusCodes.OK))
    get("/ready") ~> memo.route ~> check(status shouldBe StatusCodes.OK)
    reads shouldBe 1
  }

  "run" should "bind the listener, answer over a socket, and stop" taggedAs (UnitTest, RPCTest) in {
    val s = server(snapshot(ready = true))
    val binding = Await.result(s.run(), 10.seconds)
    val port = binding.localAddress.getPort
    val response = Await.result(Http().singleRequest(get(s"http://127.0.0.1:$port/ready")), 10.seconds)
    response.status shouldBe StatusCodes.OK
    response.discardEntityBytes()
    // the header as it is on the wire; Pekko's client parses it to a type without the parameter
    val raw = java.net.http.HttpClient
      .newHttpClient()
      .send(
        java.net.http.HttpRequest.newBuilder(java.net.URI.create(s"http://127.0.0.1:$port/health")).build(),
        java.net.http.HttpResponse.BodyHandlers.ofString()
      )
    raw.headers().firstValue("content-type").orElse("") shouldBe jsonUtf8
    Await.result(s.stop(), 10.seconds) shouldBe (())
    // a stopped listener refuses the connection
    a[Exception] should be thrownBy Await.result(Http().singleRequest(get(s"http://127.0.0.1:$port/ready")), 10.seconds)
    // and stopping again, or a server never bound, is harmless
    Await.result(s.stop(), 10.seconds) shouldBe (())
    Await.result(server(snapshot(ready = true)).stop(), 10.seconds) shouldBe (())
  }

  it should "fail the bind when the port is taken" taggedAs (UnitTest, RPCTest) in {
    val first = server(snapshot(ready = true))
    val binding = Await.result(first.run(), 10.seconds)
    val taken = new AdminHttpServer(config.copy(port = binding.localAddress.getPort), IO.pure(snapshot(ready = true)))(
      using system
    )
    a[Exception] should be thrownBy Await.result(taken.run(), 10.seconds)
    Await.result(first.stop(), 10.seconds) shouldBe (())
  }
