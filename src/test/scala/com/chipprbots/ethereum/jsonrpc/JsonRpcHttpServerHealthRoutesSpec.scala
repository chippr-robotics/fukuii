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

import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.healthcheck.HealthcheckResult
import com.chipprbots.ethereum.jsonrpc.server.http.FakeJsonRpcHttpServer
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.jsonrpc.server.http.MockableJsonRpcController
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BuildInfo

/** Spec 023 T075: the JSON-RPC server's own `/health`, `/readiness`, `/healthcheck` and `/buildinfo` keep their status
  * codes and bodies (hive and the compose files under ops probe them), so the admin listener of spec 023 is additive.
  */
class JsonRpcHttpServerHealthRoutesSpec extends AnyFlatSpec with Matchers with ScalatestRouteTest:

  private def server(health: JsonRpcHealthChecker): Route =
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
    Route.seal(new FakeJsonRpcHttpServer(new MockableJsonRpcController, health, config, HttpOriginMatcher.*).route)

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
