package com.chipprbots.ethereum.jsonrpc.server.http

import java.net.InetAddress
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.headers.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.concurrent.duration.FiniteDuration

import org.json4s.DefaultFormats
import org.json4s.Extraction
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JNothing
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JString
import org.json4s.native.JsonMethods
import org.json4s.native.JsonMethods.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.healthcheck.HealthcheckResult
import com.chipprbots.ethereum.jsonrpc.*
import com.chipprbots.ethereum.jsonrpc.server.controllers.ApisBase
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.RateLimitConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.Logger

/** Mockable stub controller for testing. This is needed because JsonRpcBaseController has self-type constraints that
  * make it unmockable directly with ScalaMock in Scala 3.
  *
  * Note: When this class is used with ScalaMock via `mock[MockableJsonRpcController]`, all method calls including
  * `config` are intercepted by the mock framework. The null value here is never actually accessed in practice.
  */
class MockableJsonRpcController extends JsonRpcBaseController with ApisBase with Logger:
  override def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]]] = Map.empty
  override def enabledApis: Seq[String] = Seq.empty
  override def available: List[String] = List.empty
  @SuppressWarnings(Array("scalafix:DisableSyntax.null"))
  override val config: JsonRpcConfig = null
  implicit override def executionContext: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global

// SCALA 3 MIGRATION: Fixed by having test class extend MockFactory, which satisfies inner trait self-type constraints
class JsonRpcHttpServerSpec
    extends AnyFlatSpec
    with Matchers
    with ScalatestRouteTest
    with org.scalamock.scalatest.MockFactory:

  import JsonRpcHttpServerSpec.*

  // Provide implicit MockFactory reference for TestSetup instances
  implicit val mockFactoryInstance: org.scalamock.scalatest.MockFactory = this

  it should "respond to healthcheck" taggedAs (UnitTest, RPCTest) in new TestSetup:
    (() => mockJsonRpcHealthChecker.healthCheck)
      .expects()
      .returning(IO.pure(HealthcheckResponse(List(HealthcheckResult.ok("peerCount", Some("2"))))))

    val getRequest: HttpRequest = HttpRequest(HttpMethods.GET, uri = "/healthcheck")

    getRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      parse(responseAs[String]) shouldEqual parse("""{
                                       |  "checks":[
                                       |    { "name": "peerCount", "status": "OK", "info": "2" }
                                       |  ]
                                       |}""".stripMargin)
    }

  it should "respond to healthcheck with an error if one healthcheck fails" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    (() => mockJsonRpcHealthChecker.healthCheck)
      .expects()
      .returning(
        IO.pure(
          HealthcheckResponse(
            List(
              HealthcheckResult.ok("otherCheck"),
              HealthcheckResult.error("peerCount", "peer count is 0")
            )
          )
        )
      )

    val getRequest: HttpRequest = HttpRequest(HttpMethods.GET, uri = "/healthcheck")

    getRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.InternalServerError
      parse(responseAs[String]) shouldEqual parse("""{
                                       |  "checks":[
                                       |    { "name": "otherCheck", "status": "OK" },
                                       |    { "name": "peerCount", "status": "ERROR", "info": "peer count is 0" }
                                       |  ]
                                       |}""".stripMargin)
    }

  it should "respond to buildinfo" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val buildInfoRequest: HttpRequest = HttpRequest(HttpMethods.GET, uri = "/buildinfo")

    buildInfoRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK

      val expected = Extraction.decompose(BuildInfo.toMap)(using DefaultFormats)
      val jsonResponse = JsonMethods.parse(responseAs[String])
      val diff = expected.diff(jsonResponse)

      diff.added shouldEqual JNothing
      diff.changed shouldEqual JNothing
      diff.deleted shouldEqual JNothing
    }

  it should "pass valid json request to controller" taggedAs (UnitTest, RPCTest) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "serve a request carrying X-Fukuii-Forwarded, single or batch, by the forwarded-hop controller (B-887)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val hop: MockableJsonRpcController = mock[MockableJsonRpcController]
    (() => mockJsonRpcController.asForwardedHop).expects().returning(hop).twice()
    hop.handleRequest.expects(*).returning(IO.pure(jsonRpcResponseSuccessful)).repeat(3)

    val forwarded: RawHeader = org.apache.pekko.http.scaladsl.model.headers.RawHeader("X-Fukuii-Forwarded", "1")
    HttpRequest(
      HttpMethods.POST,
      uri = "/",
      headers = List(forwarded),
      entity = HttpEntity(MediaTypes.`application/json`, jsonRequest)
    ) ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
    }
    HttpRequest(
      HttpMethods.POST,
      uri = "/",
      headers = List(forwarded),
      entity = HttpEntity(
        MediaTypes.`application/json`,
        ByteString("""[{"jsonrpc":"2.0", "method": "asd", "id": "1"}, {"jsonrpc":"2.0", "method": "asd", "id": "2"}]""")
      )
    ) ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
    }

  it should "pass valid batch json request to controller" taggedAs (UnitTest, RPCTest) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .twice()
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val jsonRequests: ByteString =
      ByteString("""[{"jsonrpc":"2.0", "method": "asd", "id": "1"}, {"jsonrpc":"2.0", "method": "asd", "id": "2"}]""")
    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequests))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status === StatusCodes.OK
      responseAs[String] shouldEqual """[{"jsonrpc":"2.0","result":"this is a response","id":1},{"jsonrpc":"2.0","result":"this is a response","id":1}]"""
    }

  private def post(body: String): HttpRequest =
    HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, ByteString(body)))

  it should "run a notification and answer it with nothing (B-1000)" taggedAs (UnitTest, RPCTest) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(where((r: JsonRpcRequest) => r.isNotification && r.method == "asd"))
      .returning(IO.pure(jsonRpcResponseSuccessful))

    post("""{"jsonrpc":"2.0","method":"asd","params":[]}""") ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      responseAs[String] shouldEqual ""
    }

  it should "answer a body json4s would read but that is not JSON with the -32700 parse error (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    for body <- List(
        "{",
        "[1,]",
        """[{"jsonrpc":"2.0","method":"asd","id":1},]""",
        """{"jsonrpc":"2.0","method":"asd","id":1,}"""
      )
    do
      post(body) ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
        withClue(body) {
          status shouldEqual StatusCodes.OK
          val answer = JsonRpcHttpServerSpec.parser(responseAs[String])
          answer.error shouldEqual Some(JsonRpcError.ParseError)
          answer.id shouldEqual JNull
        }
      }

  it should "answer an empty batch with one invalid request error, id null (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    post("[]") ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val answer = JsonRpcHttpServerSpec.parser(responseAs[String])
      answer.error shouldEqual Some(JsonRpcError.InvalidRequest)
      answer.id shouldEqual JNull
    }

  it should "leave a batch's notifications out of its answer, and answer a batch of notifications only with nothing (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .repeated(4)
      .returning(IO.pure(jsonRpcResponseSuccessful))

    post("""[{"jsonrpc":"2.0","method":"asd"},{"jsonrpc":"2.0","method":"asd","id":1},1]""") ~>
      Route.seal(mockJsonRpcHttpServer.route) ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual
          """[{"jsonrpc":"2.0","result":"this is a response","id":1},""" +
          """{"jsonrpc":"2.0","error":{"code":-32600,"message":"The JSON sent is not a valid Request object"},"id":null}]"""
      }
    post("""[{"jsonrpc":"2.0","method":"asd"},{"jsonrpc":"2.0","method":"asd"}]""") ~>
      Route.seal(mockJsonRpcHttpServer.route) ~> check {
        status shouldEqual StatusCodes.OK
        responseAs[String] shouldEqual ""
      }

  it should "answer a request that does not name version 2.0 as an invalid request, with its id (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    post("""{"jsonrpc":"1.0","method":"asd","id":4}""") ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val answer = JsonRpcHttpServerSpec.parser(responseAs[String])
      answer.jsonrpc shouldEqual "2.0"
      answer.error shouldEqual Some(JsonRpcError.InvalidRequest)
      answer.id shouldEqual JInt(4)
    }

  // Regression: a batch arriving as a STREAMED entity must be handled like a strict one.
  //
  // The POST route tries `entity(as[JsonRpcRequest])` and falls back to
  // `entity(as[Seq[JsonRpcRequest]])`. For a batch the first alternative must fail, so the
  // second has to re-read the entity. A streamed entity is a one-shot source: without
  // toStrictEntity the failed first unmarshal drains it, the fallback rejects too, and the
  // rejection handler answers a well-formed batch with
  //   400 {"jsonrpc":"2.0","error":{"code":-32700,...},"id":0}
  //
  // The batch test above cannot catch this — `HttpEntity(contentType, byteString)` builds a
  // STRICT entity, which is re-readable, so it passes either way. This one builds
  // HttpEntity.Default over a Source, which is what a real client's batch POST looks like
  // when the body does not arrive in a single buffered chunk.
  it should "pass a valid batch json request received as a streamed entity to the controller" taggedAs
    (UnitTest, RPCTest) in (new TestSetup:
      mockJsonRpcController.handleRequest
        .expects(*)
        .twice()
        .returning(IO.pure(jsonRpcResponseSuccessful))

      val jsonRequests: ByteString =
        ByteString("""[{"jsonrpc":"2.0", "method": "asd", "id": "1"}, {"jsonrpc":"2.0", "method": "asd", "id": "2"}]""")
      // A ONE-SHOT source. Source.single would not do: it re-emits its element on every
      // materialization, so the fallback alternative would succeed even without the fix and
      // the test would pass vacuously (measured — it did). A real network entity is backed by
      // the connection, which yields its bytes exactly once; a shared exhausted iterator is
      // the smallest faithful model of that.
      val oneShot: Iterator[ByteString] = Iterator.single(jsonRequests)
      val streamedEntity: RequestEntity = HttpEntity.Default(
        ContentTypes.`application/json`,
        jsonRequests.length.toLong,
        Source.fromIterator(() => oneShot)
      )
      val postRequest: HttpRequest = HttpRequest(HttpMethods.POST, uri = "/", entity = streamedEntity)

      postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
        withClue(s"streamed batch must not be answered with a parse error, got: ${responseAs[String]}: ") {
          status shouldEqual StatusCodes.OK
        }
        (responseAs[String] should not).include("-32700")
      }
    )

  it should "answer 200 with the parse error when a malformed request is received (B-025)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val jsonRequestInvalid: ByteString = ByteString("""{"jsonrpc":"2.0", "method": "this is not a valid json""")
    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequestInvalid))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      // id null, as JSON-RPC 2.0 section 5 has it for a request whose id cannot be read (B-1000)
      JsonRpcHttpServerSpec.parser(responseAs[String]).id shouldEqual JNull
    }

  // ---- a body over the entity limit: 413 `content length too large`, as go-ethereum (rpc/http.go) -----------------

  private val tooLargeLimit: Long = 64L
  private val oversizeBody: String =
    s"""{"jsonrpc":"2.0","id":1,"method":"web3_clientVersion","params":["${"a" * 200}"]}"""

  private def assertTooLarge(): Unit =
    status shouldEqual StatusCodes.ContentTooLarge
    responseAs[String] shouldEqual "content length too large"
    contentType.mediaType shouldEqual MediaTypes.`text/plain`

  it should "answer a body over the entity limit with 413 and `content length too large`, a known length or not" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import org.apache.pekko.http.scaladsl.server.Directives.withSizeLimit
    val limited: Route = Route.seal(withSizeLimit(tooLargeLimit)(mockJsonRpcHttpServer.route))
    val bytes: ByteString = ByteString(oversizeBody)
    // Content-Length known (a strict entity, or a Default one)
    HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, bytes)) ~> limited ~>
      check(assertTooLarge())
    HttpRequest(
      HttpMethods.POST,
      uri = "/",
      entity = HttpEntity.Default(
        ContentTypes.`application/json`,
        bytes.length.toLong,
        Source(bytes.grouped(50).toList)
      )
    ) ~> limited ~> check(assertTooLarge())
    // Transfer-Encoding: chunked, no length known
    HttpRequest(
      HttpMethods.POST,
      uri = "/",
      entity = HttpEntity.Chunked.fromData(ContentTypes.`application/json`, Source(bytes.grouped(50).toList))
    ) ~> limited ~> check(assertTooLarge())

  it should "answer 413 from a bound server, whether the body arrives with a Content-Length or chunked" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import scala.concurrent.Await
    import scala.concurrent.duration.*
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.settings.ServerSettings
    val settings: ServerSettings = ServerSettings(system).withParserSettings(
      ServerSettings(system).parserSettings.withMaxContentLength(tooLargeLimit)
    )
    val binding: Http.ServerBinding = Await.result(
      Http().newServerAt("127.0.0.1", 0).withSettings(settings).bind(Route.seal(mockJsonRpcHttpServer.route)),
      10.seconds
    )
    try
      val bytes: ByteString = ByteString(oversizeBody)
      val uri: String = s"http://127.0.0.1:${binding.localAddress.getPort}/"
      val entities: List[(String, RequestEntity)] = List(
        "content-length" -> HttpEntity.Default(
          ContentTypes.`application/json`,
          bytes.length.toLong,
          Source(bytes.grouped(50).toList)
        ),
        "chunked" -> HttpEntity.Chunked.fromData(ContentTypes.`application/json`, Source(bytes.grouped(50).toList))
      )
      entities.foreach { case (kind, entity) =>
        val answer: (StatusCode, String) = Await.result(
          Http().singleRequest(HttpRequest(HttpMethods.POST, uri, entity = entity)).flatMap { r =>
            org.apache.pekko.http.scaladsl.unmarshalling.Unmarshal(r.entity).to[String].map(r.status -> _)
          },
          10.seconds
        )
        withClue(s"$kind: ")(answer shouldEqual (StatusCodes.ContentTooLarge -> "content length too large"))
      }
    finally Await.result(binding.unbind(), 10.seconds)

  it should "still answer a malformed body inside the limit with 200 and -32700, id null, beside an oversize one" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import org.apache.pekko.http.scaladsl.server.Directives.withSizeLimit
    val limited: Route = Route.seal(withSizeLimit(tooLargeLimit)(mockJsonRpcHttpServer.route))
    post("""{"jsonrpc":"2.0", "method": "no""") ~> limited ~> check {
      status shouldEqual StatusCodes.OK
      val answer = JsonRpcHttpServerSpec.parser(responseAs[String])
      answer.error shouldEqual Some(JsonRpcError.ParseError)
      answer.id shouldEqual JNull
    }

  // ---- a batch's deadline (go-ethereum rpc/handler.go handleBatch) -------------------------------------------------

  it should "answer the call in flight and the calls not yet run -32002 when the batch deadline passes, keeping the rest" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import cats.effect.Deferred
    val runtime: cats.effect.unsafe.IORuntime = mockJsonRpcHttpServer.runtime
    val started: java.util.concurrent.ConcurrentLinkedQueue[String] = new java.util.concurrent.ConcurrentLinkedQueue()
    val deadline: Deferred[IO, Unit] = Deferred.unsafe[IO, Unit]
    val cancelled: Deferred[IO, Unit] = Deferred.unsafe[IO, Unit]
    mockJsonRpcController.handleRequest
      .expects(*)
      .anyNumberOfTimes()
      .onCall { (r: JsonRpcRequest) =>
        IO.delay(started.add(r.method)) *> {
          if r.method == "slow" then
            // the deadline is signalled once this call is running: it is the one in flight
            deadline.complete(()) *> IO.never[JsonRpcResponse].onCancel(cancelled.complete(()).void)
          else IO.pure(JsonRpcResponse("2.0", Some(JString(r.method)), None, r.id.getOrElse(JNull)))
        }
      }
    val server: FakeJsonRpcHttpServer = new FakeJsonRpcHttpServer(
      mockJsonRpcController,
      mockJsonRpcHealthChecker,
      serverConfig,
      serverConfig.corsAllowedOrigins
    ):
      override protected def batchDeadline: IO[Unit] = deadline.get
    val items: List[org.json4s.JValue] = parse("""[
      {"jsonrpc":"2.0","method":"fast","id":1},
      {"jsonrpc":"2.0","method":"fast"},
      {"jsonrpc":"2.0","method":"fast","id":"two"},
      {"jsonrpc":"2.0","method":"slow","id":3},
      {"jsonrpc":"2.0","method":"later"},
      7,
      {"jsonrpc":"2.0","method":"later","id":"last"}
    ]""").asInstanceOf[org.json4s.JArray].arr

    val answers: List[JsonRpcResponse] =
      server
        .answerBatch(mockJsonRpcController, items)
        .unsafeRunSync()(using runtime)
        .map(answer => JsonRpcHttpServerSpec.parser(answer.utf8String))
        .toList

    answers.map(_.id) shouldEqual List(JInt(1), JString("two"), JInt(3), JNull, JString("last"))
    answers.map(_.error.map(_.code)) shouldEqual List(None, None, Some(-32002), Some(-32600), Some(-32002))
    answers(0).result shouldEqual Some(JString("fast"))
    answers(2).error shouldEqual Some(JsonRpcError(-32002, "request timed out", None))
    answers(4).error shouldEqual Some(JsonRpcError(-32002, "request timed out", None))
    answers.foreach(_.jsonrpc shouldEqual "2.0")
    // the calls after the one in flight never started, and the one in flight was cancelled
    import scala.jdk.CollectionConverters.*
    started.asScala.toList shouldEqual List("fast", "fast", "fast", "slow")
    cancelled.get.unsafeRunSync()(using runtime) shouldEqual (())

  it should "cancel a log search and answer -32002 before the listener gives up (B-1338)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    import cats.effect.Deferred
    val runtime: cats.effect.unsafe.IORuntime = mockJsonRpcHttpServer.runtime
    val cancelled: Deferred[IO, Unit] = Deferred.unsafe[IO, Unit]
    mockJsonRpcController.handleRequest
      .expects(*)
      .once()
      .returning(IO.never[JsonRpcResponse].onCancel(cancelled.complete(()).void))
    val server: FakeJsonRpcHttpServer = new FakeJsonRpcHttpServer(
      mockJsonRpcController,
      mockJsonRpcHealthChecker,
      serverConfig,
      serverConfig.corsAllowedOrigins
    ):
      override protected def searchDeadline: Option[IO[Unit]] = Some(IO.unit)
    post("""{"jsonrpc":"2.0","method":"eth_getLogs","params":[{}],"id":1}""") ~> Route.seal(server.route) ~> check {
      status shouldEqual StatusCodes.OK
      JsonRpcHttpServerSpec.parser(responseAs[String]).error shouldEqual Some(JsonRpcError.RequestTimeout)
    }
    cancelled.get.unsafeRunSync()(using runtime) shouldEqual (())

  it should "answer a batch within its configured deadline over HTTP" taggedAs (UnitTest, RPCTest) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .once() // the second call is not even asked for once the deadline has passed
      .returning(IO.never[JsonRpcResponse])
    val shortConfig: JsonRpcHttpServerConfig = new JsonRpcHttpServerConfig:
      override val mode: String = "mockJsonRpc"
      override val enabled: Boolean = true
      override val interface: String = ""
      override val port: Int = 123
      override val corsAllowedOrigins = HttpOriginMatcher.*
      override val rateLimit: RateLimitConfig = rateLimitConfig
      override val batchTimeout: FiniteDuration = FiniteDuration(50, TimeUnit.MILLISECONDS)
    val server: FakeJsonRpcHttpServer =
      new FakeJsonRpcHttpServer(
        mockJsonRpcController,
        mockJsonRpcHealthChecker,
        shortConfig,
        shortConfig.corsAllowedOrigins
      )
    post("""[{"jsonrpc":"2.0","method":"a","id":1},{"jsonrpc":"2.0","method":"b","id":2}]""") ~>
      Route.seal(server.route) ~> check {
        status shouldEqual StatusCodes.OK
        val answers: List[JsonRpcResponse] = parse(responseAs[String])
          .asInstanceOf[org.json4s.JArray]
          .arr
          .map(a => JsonRpcHttpServerSpec.parser(compact(render(a))))
        answers.map(a => (a.id, a.error)) shouldEqual List(
          (JInt(1), Some(JsonRpcError.RequestTimeout)),
          (JInt(2), Some(JsonRpcError.RequestTimeout))
        )
      }

  it should "refuse a batch of more than 1,000 requests, running none, and answer one of 1,000" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .onCall { (r: JsonRpcRequest) =>
        IO.pure(JsonRpcResponse("2.0", Some(JString("ok")), None, r.id.getOrElse(JNull)))
      }
      .repeated(1000)
      .times()
    def batch(n: Int): String =
      (1 to n).map(i => s"""{"jsonrpc":"2.0","method":"a","id":$i}""").mkString("[", ",", "]")
    def answers(body: String): List[JsonRpcResponse] =
      parse(body).asInstanceOf[org.json4s.JArray].arr.map(a => JsonRpcHttpServerSpec.parser(compact(render(a))))

    post(batch(1001)) ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      answers(responseAs[String]).map(a => (a.id, a.error)) shouldEqual
        List((JInt(1), Some(JsonRpcError(-32600, "batch too large", None))))
    }
    post(batch(1000)) ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      contentType shouldEqual ContentTypes.`application/json`
      val all: List[JsonRpcResponse] = answers(responseAs[String])
      all.map(_.id) shouldEqual (1 to 1000).map(JInt(_)).toList
      all.flatMap(_.error) shouldBe empty
    }

  it should "read a batch's limits from the configuration, go-ethereum's by default" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import com.typesafe.config.ConfigFactory
    import com.chipprbots.ethereum.jsonrpc.server.JsonRpcBatch.Limits
    val shipped = ConfigFactory.load().getConfig("fukuii")
    JsonRpcHttpServerConfig(shipped).batchLimits shouldEqual Limits(1000, 25000000L)
    val changed = ConfigFactory
      .parseString("network.rpc.http { batch-request-limit = 5, batch-response-max-size = 0 }")
      .withFallback(shipped)
    JsonRpcHttpServerConfig(changed).batchLimits shouldEqual Limits(5, 0L)
  }

  private def nested(depth: Int): String = "[" * depth + "]" * depth

  it should "answer a body nested far deeper than any request with the -32700 parse error, never reaching the controller" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val deep: String = s"""{"jsonrpc":"2.0","id":1,"method":"admin_listBlockedIPs","params":${nested(20000)}}"""
    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, deep))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      responseAs[String] should include("-32700")
    }
    // a deep batch is refused the same way, and the server is still answering afterwards
    HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, nested(20000))) ~>
      Route.seal(mockJsonRpcHttpServer.route) ~> check {
        responseAs[String] should include("-32700")
      }

  it should "still read a request whose params are nested well below the bound" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(IO.pure(jsonRpcResponseSuccessful))
    val shallow: String = s"""{"jsonrpc":"2.0","id":1,"method":"eth_call","params":[{"a":{"b":${nested(100)}}}]}"""
    HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, shallow)) ~>
      Route.seal(mockJsonRpcHttpServer.route) ~> check {
        status shouldEqual StatusCodes.OK
        (responseAs[String] should not).include("-32700")
      }

  it should "return a CORS Error" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val postRequest: HttpRequest = HttpRequest(
      HttpMethods.POST,
      uri = "/",
      headers = Origin(HttpOrigin("http://non_accepted_origin.com")) :: Nil,
      entity = HttpEntity(MediaTypes.`application/json`, jsonRequest)
    )

    import mockJsonRpcHttpServerWithCors.myRejectionHandler
    postRequest ~> Route.seal(mockJsonRpcHttpServerWithCors.route) ~> check {
      status shouldEqual StatusCodes.Forbidden
    }

  it should "accept CORS Requests" taggedAs (UnitTest, RPCTest) in new TestSetup:

    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest = HttpRequest(
      HttpMethods.POST,
      uri = "/",
      headers = Origin(corsAllowedOrigin) :: Nil,
      entity = HttpEntity(MediaTypes.`application/json`, jsonRequest)
    )

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithCors.route) ~> check {
      status shouldEqual StatusCodes.OK
    }

  it should "accept json request with ip restriction and only one request" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "return too many requests error with ip-restriction enabled and two requests executed in a row" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }
    // Spec 029 FR-039: the refusal is counted for the dashboard, and is what it was. The first request, which
    // passed, was not counted.
    val refusedBefore = com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node.snapshot.rateLimited
    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.TooManyRequests
    }
    com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node.snapshot.rateLimited shouldBe refusedBefore + 1

  it should "return method not allowed error for batch request with ip-restriction enabled" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // When rate limiting is enabled, batch requests should be rejected without calling handleRequest
    val jsonRequests: ByteString =
      ByteString("""[{"jsonrpc":"2.0", "method": "asd", "id": "1"}, {"jsonrpc":"2.0", "method": "asd", "id": "2"}]""")
    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequests))

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status === StatusCodes.MethodNotAllowed
    }

  it should "accept json request after rejected request with ip-restriction enabled once time has passed" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .twice()
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }
    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.TooManyRequests
    }

    mockJsonRpcHttpServerWithRateLimit.mockedTime = 50000000L

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "accept json requests from different IPs with ip-restriction enabled" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .twice()
      .returning(IO.pure(jsonRpcResponseSuccessful))

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    val postRequest2: HttpRequest =
      HttpRequest(
        HttpMethods.POST,
        uri = "/",
        headers = List(`X-Forwarded-For`(RemoteAddress.apply(InetAddress.getByName("1.2.3.4")))),
        entity = HttpEntity(MediaTypes.`application/json`, jsonRequest)
      )

    postRequest ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }
    postRequest2 ~> Route.seal(mockJsonRpcHttpServerWithRateLimit.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.result shouldEqual Some(resultSuccessful)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "return status code OK when throw LogicError" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val jsonRpcError: JsonRpcError = JsonRpcError.LogicError("Faucet error: Connection not established")
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(
        IO.pure(
          JsonRpcResponse(
            jsonRpc,
            None,
            Some(JsonRpcError(code = jsonRpcError.code, message = jsonRpcError.message, data = None)),
            JInt(id)
          )
        )
      )

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.error shouldEqual Some(jsonRpcError)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "answer 200 with the error when an invalid request is received (B-025)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(
        IO.pure(
          JsonRpcResponse(
            jsonRpc,
            None,
            Some(
              JsonRpcError(
                code = JsonRpcError.InvalidRequest.code,
                message = JsonRpcError.InvalidRequest.message,
                data = None
              )
            ),
            JInt(id)
          )
        )
      )

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.error shouldEqual Some(JsonRpcError.InvalidRequest)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "answer 200 with the error on a parser failure (B-025)" taggedAs (UnitTest, RPCTest) in new TestSetup:
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(
        IO.pure(
          JsonRpcResponse(
            jsonRpc,
            None,
            Some(
              JsonRpcError(code = JsonRpcError.ParseError.code, message = JsonRpcError.ParseError.message, data = None)
            ),
            JInt(id)
          )
        )
      )

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = JsonRpcHttpServerSpec.parser(responseAs[String])
      jsonRpcResponse.error shouldEqual Some(JsonRpcError.ParseError)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  it should "answer 200 with the error when the request has invalid params (B-025)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val error: JsonRpcError = JsonRpcError.InvalidParams()
    mockJsonRpcController.handleRequest
      .expects(*)
      .returning(
        IO.pure(
          JsonRpcResponse(
            jsonRpc,
            None,
            Some(JsonRpcError(code = error.code, message = error.message, data = None)),
            JInt(id)
          )
        )
      )

    val postRequest: HttpRequest =
      HttpRequest(HttpMethods.POST, uri = "/", entity = HttpEntity(MediaTypes.`application/json`, jsonRequest))

    postRequest ~> Route.seal(mockJsonRpcHttpServer.route) ~> check {
      status shouldEqual StatusCodes.OK
      val jsonRpcResponse = parser(responseAs[String])
      jsonRpcResponse.error shouldEqual Some(error)
      jsonRpcResponse.jsonrpc shouldEqual jsonRpc
      jsonRpcResponse.id shouldEqual JInt(id)
    }

  // SCALA 3 MIGRATION: TestSetup takes implicit MockFactory parameter to properly capture mock context.
  // This follows the pattern used in JsonRpcControllerFixture for Scala 3 compatibility.
  // We use mockFactory.mock explicitly to avoid ambiguity with inherited mock method.
  class TestSetup(implicit mockFactory: org.scalamock.scalatest.MockFactory):

    val jsonRpc = "2.0"
    val id = 1
    val jsonRequest: ByteString = ByteString(s"""{"jsonrpc":"$jsonRpc", "method": "eth_blockNumber", "id": "$id"}""")
    val resultSuccessful: JString = JString("this is a response")
    val jsonRpcResponseSuccessful: JsonRpcResponse = JsonRpcResponse(jsonRpc, Some(resultSuccessful), None, JInt(id))

    val rateLimitConfig: RateLimitConfig = new RateLimitConfig:
      override val enabled: Boolean = false
      override val minRequestInterval: FiniteDuration = FiniteDuration.apply(20, TimeUnit.MILLISECONDS)
      override val latestTimestampCacheSize: Int = 1024

    val serverConfig: JsonRpcHttpServerConfig = new JsonRpcHttpServerConfig:
      override val mode: String = "mockJsonRpc"
      override val enabled: Boolean = true
      override val interface: String = ""
      override val port: Int = 123
      override val corsAllowedOrigins = HttpOriginMatcher.*
      override val rateLimit: RateLimitConfig = rateLimitConfig

    val rateLimitEnabledConfig: RateLimitConfig = new RateLimitConfig:
      override val enabled: Boolean = true
      override val minRequestInterval: FiniteDuration = FiniteDuration.apply(20, TimeUnit.MILLISECONDS)
      override val latestTimestampCacheSize: Int = 1024

    val serverConfigWithRateLimit: JsonRpcHttpServerConfig = new JsonRpcHttpServerConfig:
      override val mode: String = "mockJsonRpc"
      override val enabled: Boolean = true
      override val interface: String = ""
      override val port: Int = 123
      override val corsAllowedOrigins = HttpOriginMatcher.*
      override val rateLimit: RateLimitConfig = rateLimitEnabledConfig

    // Mock the MockableJsonRpcController which satisfies JsonRpcBaseController's self-type constraints
    val mockJsonRpcController: MockableJsonRpcController = mockFactory.mock[MockableJsonRpcController]
    val mockJsonRpcHealthChecker: JsonRpcHealthChecker = mockFactory.mock[JsonRpcHealthChecker]

    val mockJsonRpcHttpServer = new FakeJsonRpcHttpServer(
      jsonRpcController = mockJsonRpcController,
      jsonRpcHealthChecker = mockJsonRpcHealthChecker,
      config = serverConfig,
      cors = serverConfig.corsAllowedOrigins
    )

    val corsAllowedOrigin: HttpOrigin = HttpOrigin("http://localhost:3333")
    val mockJsonRpcHttpServerWithCors = new FakeJsonRpcHttpServer(
      jsonRpcController = mockJsonRpcController,
      jsonRpcHealthChecker = mockJsonRpcHealthChecker,
      config = serverConfig,
      cors = HttpOriginMatcher(corsAllowedOrigin)
    )

    val mockJsonRpcHttpServerWithRateLimit = new FakeJsonRpcHttpServer(
      jsonRpcController = mockJsonRpcController,
      jsonRpcHealthChecker = mockJsonRpcHealthChecker,
      config = serverConfigWithRateLimit,
      cors = serverConfigWithRateLimit.corsAllowedOrigins
    )

object JsonRpcHttpServerSpec extends JsonMethodsImplicits:
  import org.json4s.*
  import org.json4s.native.JsonMethods.*

  private def parserJsonRpcError(jsonRpcError: JValue): JsonRpcError =
    val code = (jsonRpcError \ "code").extract[Int]
    val message = (jsonRpcError \ "message").extract[String]
    val data = (jsonRpcError \ "data").toOption.map(_.extract[JValue])
    JsonRpcError(code = code, message = message, data = data)

  def parser(jsonRpcResponse: String): JsonRpcResponse =
    val jsValue = parse(jsonRpcResponse)
    val jsonRpc = (jsValue \ "jsonrpc").extract[String]
    val result = (jsValue \ "result").toOption.map(_.extract[JValue])
    val error = (jsValue \ "error").toOption.map(parserJsonRpcError)
    val id = (jsValue \ "id").extract[JValue]
    JsonRpcResponse(jsonrpc = jsonRpc, result = result, error = error, id = id)

class FakeJsonRpcHttpServer(
    val jsonRpcController: JsonRpcBaseController,
    val jsonRpcHealthChecker: JsonRpcHealthChecker,
    val config: JsonRpcHttpServerConfig,
    val cors: HttpOriginMatcher,
    override val rpcGate: com.chipprbots.ethereum.admin.RpcGate = com.chipprbots.ethereum.admin.RpcGate.Open
)(implicit val actorSystem: ActorSystem)
    extends JsonRpcHttpServer
    with Logger:
  def run(): scala.concurrent.Future[org.apache.pekko.http.scaladsl.Http.ServerBinding] =
    scala.concurrent.Future.failed(new UnsupportedOperationException("test stub: route-only server is never bound"))
  override def corsAllowedOrigins: HttpOriginMatcher = cors

  var mockedTime: Long = 0L

  override protected val rateLimit: RateLimit = new RateLimit(config.rateLimit):
    override protected def getCurrentTimeNanos: Long = FakeJsonRpcHttpServer.this.mockedTime
