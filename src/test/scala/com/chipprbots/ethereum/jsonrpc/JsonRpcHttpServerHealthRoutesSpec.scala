package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.DefaultFormats
import org.json4s.Extraction
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.admin.LifecycleController
import com.chipprbots.ethereum.admin.RpcGate
import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.healthcheck.HealthcheckResult
import com.chipprbots.ethereum.jsonrpc.server.http.FakeJsonRpcHttpServer
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.jsonrpc.server.http.MockableJsonRpcController
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.Role

/** Spec 023 T075: the JSON-RPC server's own `/health`, `/readiness`, `/healthcheck` and `/buildinfo` keep their status
  * codes and bodies (hive and the compose files under ops probe them), so the admin listener of spec 023 is additive.
  */
class JsonRpcHttpServerHealthRoutesSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private def server(health: JsonRpcHealthChecker, gate: RpcGate = RpcGate.Open): Route =
    val rate = new RateLimitConfig:
      override val enabled: Boolean = false
      override val minRequestInterval: FiniteDuration = 20.millis
      override val latestTimestampCacheSize: Int = 1024
    val config = new JsonRpcHttpServerConfig:
      override val mode: String = "http"
      override val enabled: Boolean = true
      override val interface: String = "localhost"
      override val port: Int = 8546
      override val corsAllowedOrigins = HttpOriginMatcher.*
      override val rateLimit: RateLimitConfig = rate
    Route.seal(
      new FakeJsonRpcHttpServer(new MockableJsonRpcController, health, config, HttpOriginMatcher.*, gate).route
    )

  private def checker(response: IO[HealthcheckResponse]): JsonRpcHealthChecker = new JsonRpcHealthChecker:
    def healthCheck: IO[HealthcheckResponse] = response
    def readinessCheck(): IO[HealthcheckResponse] = response

  private val good = HealthcheckResponse(List(HealthcheckResult.ok("peerCount", Some("2"))))
  private val bad = HealthcheckResponse(
    List(HealthcheckResult.ok("storedBlock", Some("5")), HealthcheckResult.error("peerCount", "peer count is 0"))
  )
  private def get(path: String) = HttpRequest(HttpMethods.GET, uri = path)

  "GET /health" should "answer 200 with the liveness body, whatever the checker says" taggedAs (UnitTest, RPCTest) in {
    get("/health") ~> server(checker(IO.pure(bad))) ~> check {
      status shouldBe StatusCodes.OK
      parse(responseAs[String]) shouldBe parse("""{"checks":[{"name":"server","status":"OK","info":"running"}]}""")
    }
  }

  "GET /readiness" should "answer 200 with the checks when they all pass" taggedAs (UnitTest, RPCTest) in {
    get("/readiness") ~> server(checker(IO.pure(good))) ~> check {
      status shouldBe StatusCodes.OK
      parse(responseAs[String]) shouldBe parse("""{"checks":[{"name":"peerCount","status":"OK","info":"2"}]}""")
    }
  }

  it should "answer 503 with the checks when one fails" taggedAs (UnitTest, RPCTest) in {
    get("/readiness") ~> server(checker(IO.pure(bad))) ~> check {
      status shouldBe StatusCodes.ServiceUnavailable
      parse(responseAs[String]) shouldBe parse(
        """{"checks":[{"name":"storedBlock","status":"OK","info":"5"},{"name":"peerCount","status":"ERROR","info":"peer count is 0"}]}"""
      )
    }
  }

  "GET /healthcheck" should "answer 200 when all checks pass, 500 with the checks when one fails" taggedAs
    (UnitTest, RPCTest) in {
      get("/healthcheck") ~> server(checker(IO.pure(good))) ~> check {
        status shouldBe StatusCodes.OK
        parse(responseAs[String]) shouldBe parse("""{"checks":[{"name":"peerCount","status":"OK","info":"2"}]}""")
      }
      get("/healthcheck") ~> server(checker(IO.pure(bad))) ~> check {
        status shouldBe StatusCodes.InternalServerError
        parse(responseAs[String]) shouldBe parse(
          """{"checks":[{"name":"storedBlock","status":"OK","info":"5"},{"name":"peerCount","status":"ERROR","info":"peer count is 0"}]}"""
        )
      }
    }

  "GET /buildinfo" should "answer 200 with the build's facts" taggedAs (UnitTest, RPCTest) in {
    get("/buildinfo") ~> server(checker(IO.pure(good))) ~> check {
      status shouldBe StatusCodes.OK
      parse(responseAs[String]) shouldBe Extraction.decompose(BuildInfo.toMap)(using DefaultFormats)
    }
  }

  "the health routes" should "answer GET only" taggedAs (UnitTest, RPCTest) in {
    HttpRequest(HttpMethods.DELETE, uri = "/health") ~> server(checker(IO.pure(good))) ~> check {
      status should not be StatusCodes.OK
    }
  }

  // spec 023 S5a (T067): a draining or stopping node refuses JSON-RPC and answers its legacy health routes as before
  private val rpcCall = """{"jsonrpc":"2.0","method":"eth_blockNumber","params":[],"id":1}"""
  private def post(path: String, body: String) =
    HttpRequest(HttpMethods.POST, uri = path, entity = HttpEntity(ContentTypes.`application/json`, body))
  private val drainingBody = """{"jsonrpc":"2.0","error":{"code":-32000,"message":"node is draining"},"id":null}"""

  "a draining node" should "refuse a JSON-RPC POST with 503 and the draining error, and count nothing" taggedAs
    (UnitTest, RPCTest) in {
      val lifecycle = new LifecycleController(Role.Ingest)
      lifecycle.beginDrain()
      post("/", rpcCall) ~> server(checker(IO.pure(good)), lifecycle) ~> check {
        status shouldBe StatusCodes.ServiceUnavailable
        contentType.mediaType shouldBe MediaTypes.`application/json`
        responseAs[String] shouldBe drainingBody
      }
      lifecycle.inFlight shouldBe 0
    }

  it should "refuse a batch the same way" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = new LifecycleController(Role.Ingest)
    lifecycle.stop()
    val route = server(checker(IO.pure(good)), lifecycle)
    post("/", s"[$rpcCall]") ~> route ~> check {
      status shouldBe StatusCodes.ServiceUnavailable
      responseAs[String] shouldBe drainingBody
    }
  }

  it should "keep answering /health, /readiness, /healthcheck and /buildinfo" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = new LifecycleController(Role.Ingest)
    lifecycle.beginDrain()
    val route = server(checker(IO.pure(good)), lifecycle)
    List("/health", "/readiness", "/healthcheck", "/buildinfo").foreach { path =>
      get(path) ~> route ~> check(withClue(path)(status shouldBe StatusCodes.OK))
    }
  }

  "a node that takes work" should "serve a JSON-RPC POST and count it in flight only until it is answered" taggedAs
    (UnitTest, RPCTest) in {
      val lifecycle = new LifecycleController(Role.Ingest)
      post("/", rpcCall) ~> server(checker(IO.pure(good)), lifecycle) ~> check {
        status should not be StatusCodes.ServiceUnavailable
      }
      lifecycle.inFlight shouldBe 0
    }
