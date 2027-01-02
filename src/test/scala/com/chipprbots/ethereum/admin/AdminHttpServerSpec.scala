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

/** Spec 023 T016 and T069: the admin routes (fence and unfence since S5b-4, B-824), and the listener's bind and stop.
  */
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

  private def server(
      s: HealthSnapshot,
      system: org.apache.pekko.actor.ActorSystem = system,
      lifecycle: LifecycleController = new LifecycleController(Role.Ingest),
      stop: FiniteDuration => Unit = _ => ()
  ): AdminHttpServer =
    new AdminHttpServer(config, IO.pure(s), lifecycle, stop)(using system)

  private def idle: LifecycleController = new LifecycleController(Role.Ingest)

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

  it should "answer 200 and name what was waived with it" taggedAs (UnitTest, RPCTest) in {
    val s = snapshot(ready = true).copy(waived = List(NotReady(NotReady.ConsensusClientSilent, "none called")))
    get("/ready") ~> server(s).route ~> check {
      status shouldBe StatusCodes.OK
      responseAs[String] shouldBe
        """{"ready":true,"waived":[{"code":"consensus_client_silent","message":"none called"}]}"""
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
      get("/lifecycle/fence") ~> route ~> check(isNotFound())
      get("/lifecycle/unfence") ~> route ~> check(isNotFound())
      get("/lifecycle/drain") ~> route ~> check(isNotFound())
      get("/lifecycle/stop") ~> route ~> check(isNotFound())
      post("/lifecycle/nope", "") ~> route ~> check(isNotFound())
      get("/") ~> route ~> check(isNotFound())
      get("/metrics") ~> route ~> check(isNotFound())
      get("/graphql") ~> route ~> check(isNotFound())
      get("/nope") ~> route ~> check(isNotFound())
      post("/health", "{}") ~> route ~> check(isNotFound())
      HttpRequest(HttpMethods.PUT, uri = "/ready") ~> route ~> check(isNotFound())
    }

  "a lifecycle signal" should "refuse a body nested far deeper than any signal, and one nested past the bound" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val route = server(snapshot(ready = true)).route
    // 20000 levels is larger than the body limit: refused as too large, never parsed
    post("/lifecycle/drain", "[" * 20000 + "]" * 20000) ~> route ~> check(status shouldBe StatusCodes.ContentTooLarge)
    // 513 levels fit in the 1024-byte body limit but pass the nesting bound of 512
    post("/lifecycle/drain", "[" * 513 + "]" * 400 + "x") ~> route ~> check {
      status shouldBe StatusCodes.BadRequest
    }
    // a shallow body still parses
    post("/lifecycle/drain", """{"timeoutSeconds": 5, "x": [[1]]}""") ~> route ~> check {
      status should not be StatusCodes.BadRequest
    }
  }

  "the snapshot" should "be read afresh by each request once it is older than maxAge" taggedAs (UnitTest, RPCTest) in {
    var reads = 0
    val counting =
      new AdminHttpServer(config, IO { reads += 1; snapshot(ready = true) }, idle, _ => (), maxAge = Duration.Zero)(
        using system
      )
    get("/health") ~> counting.route ~> check(status shouldBe StatusCodes.OK)
    get("/ready") ~> counting.route ~> check(status shouldBe StatusCodes.OK)
    reads shouldBe 2
  }

  it should "answer a burst of requests within maxAge from one read" taggedAs (UnitTest, RPCTest) in {
    var reads = 0
    val memo =
      new AdminHttpServer(config, IO { reads += 1; snapshot(ready = true) }, idle, _ => (), maxAge = 1.hour)(using
        system
      )
    (1 to 5).foreach(_ => get("/health") ~> memo.route ~> check(status shouldBe StatusCodes.OK))
    get("/ready") ~> memo.route ~> check(status shouldBe StatusCodes.OK)
    reads shouldBe 1
  }

  // the health body as the controller's state would make it: what a probe sees after the signal
  private def following(lifecycle: LifecycleController): IO[HealthSnapshot] =
    IO {
      val state = lifecycle.state
      snapshot(ready = state == LifecycleState.Running).copy(lifecycle = state, fenced = state == LifecycleState.Fenced)
    }

  private def signalServer(
      lifecycle: LifecycleController,
      stop: FiniteDuration => Unit = _ => ()
  ): AdminHttpServer =
    // maxAge zero: every read is fresh, as the signal paths make theirs
    new AdminHttpServer(config, following(lifecycle), lifecycle, stop, maxAge = Duration.Zero)(using system)

  private def lifecycleOf(): JValue = parse(responseAs[String]) \ "lifecycle"

  "POST /lifecycle/drain" should "answer 202 with the health body in the draining state" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val lifecycle = idle
    val route = signalServer(lifecycle).route
    post("/lifecycle/drain", "") ~> route ~> check {
      status shouldBe StatusCodes.Accepted
      contentType.toString shouldBe jsonUtf8
      lifecycleOf() shouldBe JString("draining")
      (parse(responseAs[String]) \ "ready") shouldBe JBool(false)
    }
    lifecycle.state shouldBe LifecycleState.Draining
  }

  it should "answer 202 again from Draining, and run the drainable hooks once" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    val ran = new java.util.concurrent.atomic.AtomicInteger(0)
    val done = scala.concurrent.Promise[Unit]()
    lifecycle.registerDrainable(new Drainable:
      def name = "probe"
      def onDrain: IO[Unit] = IO { ran.incrementAndGet(); done.trySuccess(()): Unit }
    )
    val route = signalServer(lifecycle).route
    post("/lifecycle/drain", "{}") ~> route ~> check(status shouldBe StatusCodes.Accepted)
    post("/lifecycle/drain", "{}") ~> route ~> check {
      status shouldBe StatusCodes.Accepted
      lifecycleOf() shouldBe JString("draining")
    }
    Await.result(done.future, 10.seconds)
    ran.get() shouldBe 1
  }

  it should "answer 409 invalid_transition from Stopping" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    lifecycle.stop()
    post("/lifecycle/drain", "") ~> signalServer(lifecycle).route ~> check {
      status shouldBe StatusCodes.Conflict
      contentType.toString shouldBe jsonUtf8
      (parse(responseAs[String]) \ "error" \ "code") shouldBe JString("invalid_transition")
    }
  }

  it should "take timeoutSeconds, and ignore unknown fields" taggedAs (UnitTest, RPCTest) in {
    val route = signalServer(idle).route
    post("/lifecycle/drain", """{"timeoutSeconds": 20, "reason": "deploy", "nested": {"a": [1]}}""") ~> route ~> check(
      status shouldBe StatusCodes.Accepted
    )
    post("/lifecycle/drain", """{"timeoutSeconds": null}""") ~> route ~> check(status shouldBe StatusCodes.Accepted)
  }

  it should "answer 400 invalid_request for a body it cannot read" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    val route = signalServer(lifecycle).route
    val bad = Seq(
      "not json",
      "[1,2]",
      "42",
      """{"timeoutSeconds": "20"}""",
      """{"timeoutSeconds": 0}""",
      """{"timeoutSeconds": -5}""",
      """{"timeoutSeconds": 1.5}""",
      s"""{"timeoutSeconds": ${AdminHttpServer.MaxTimeoutSeconds + 1}}"""
    )
    bad.foreach { body =>
      post("/lifecycle/drain", body) ~> route ~> check {
        withClue(body)(status shouldBe StatusCodes.BadRequest)
        contentType.toString shouldBe jsonUtf8
        (parse(responseAs[String]) \ "error" \ "code") shouldBe JString("invalid_request")
      }
    }
    // a refused body signals nothing
    lifecycle.state shouldBe LifecycleState.Running
  }

  it should "refuse a body over the limit with 413" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    val big = """{"timeoutSeconds": 20, "pad": """" + ("x" * (AdminHttpServer.MaxBodyBytes.toInt + 1)) + """"}"""
    post("/lifecycle/drain", big) ~> signalServer(lifecycle).route ~> check {
      status shouldBe StatusCodes.ContentTooLarge
      contentType.toString shouldBe jsonUtf8
      (parse(responseAs[String]) \ "error" \ "code") shouldBe JString("payload_too_large")
    }
    lifecycle.state shouldBe LifecycleState.Running
  }

  it should "refuse a request a browser sent (Origin) with 403, and a non-JSON body with 415" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val lifecycle = idle
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val route = signalServer(lifecycle, stop = _ => calls.incrementAndGet(): Unit).route
    // what `fetch(..., {method: "POST", mode: "no-cors"})` from a page on the node's host looks like
    val fromPage = HttpRequest(
      HttpMethods.POST,
      uri = "/lifecycle/stop",
      headers = List(org.apache.pekko.http.scaladsl.model.headers.RawHeader("Origin", "https://example.org")),
      entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "")
    )
    fromPage ~> route ~> check {
      status shouldBe StatusCodes.Forbidden
      (parse(responseAs[String]) \ "error" \ "code") shouldBe JString("cross_origin")
    }
    post("/lifecycle/drain", "{}").withHeaders(
      org.apache.pekko.http.scaladsl.model.headers.RawHeader("Origin", "null")
    ) ~> route ~> check(
      status shouldBe StatusCodes.Forbidden
    )
    HttpRequest(
      HttpMethods.POST,
      uri = "/lifecycle/drain",
      entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, """{"timeoutSeconds": 5}""")
    ) ~> route ~> check {
      status shouldBe StatusCodes.UnsupportedMediaType
      (parse(responseAs[String]) \ "error" \ "code") shouldBe JString("unsupported_media_type")
    }
    // an empty body needs no content type (curl -X POST)
    HttpRequest(HttpMethods.POST, uri = "/lifecycle/drain") ~> route ~> check(status shouldBe StatusCodes.Accepted)
    lifecycle.state shouldBe LifecycleState.Draining
    calls.get() shouldBe 0
  }

  "POST /lifecycle/stop" should "answer 202 stopping and call the injected stop once, however often it is asked" taggedAs
    (UnitTest, RPCTest) in {
      val lifecycle = idle
      val calls = new java.util.concurrent.atomic.AtomicInteger(0)
      val bound = scala.concurrent.Promise[FiniteDuration]()
      val route = signalServer(
        lifecycle,
        stop = t =>
          calls.incrementAndGet()
          bound.trySuccess(t): Unit
      ).route
      post("/lifecycle/stop", """{"timeoutSeconds": 7}""") ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        contentType.toString shouldBe jsonUtf8
        lifecycleOf() shouldBe JString("stopping")
      }
      Await.result(bound.future, 10.seconds) shouldBe 7.seconds
      post("/lifecycle/stop", "") ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        lifecycleOf() shouldBe JString("stopping")
      }
      lifecycle.state shouldBe LifecycleState.Stopping
      calls.get() shouldBe 1
    }

  it should "use admin.drain-timeout when the body names none, and stop from Draining" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    lifecycle.beginDrain()
    val bound = scala.concurrent.Promise[FiniteDuration]()
    val route = signalServer(lifecycle, stop = t => bound.trySuccess(t): Unit).route
    post("/lifecycle/stop", "") ~> route ~> check(status shouldBe StatusCodes.Accepted)
    Await.result(bound.future, 10.seconds) shouldBe config.drainTimeout
  }

  it should "not stop on a malformed body" taggedAs (UnitTest, RPCTest) in {
    val lifecycle = idle
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val route = signalServer(lifecycle, stop = _ => calls.incrementAndGet(): Unit).route
    post("/lifecycle/stop", "{") ~> route ~> check(status shouldBe StatusCodes.BadRequest)
    lifecycle.state shouldBe LifecycleState.Running
    calls.get() shouldBe 0
  }

  // the node's fence steps, each doing nothing but what it is told: a failure, or the marker
  private class Steps extends FenceSteps:
    @volatile var failAt: Option[(String, Throwable)] = None
    @volatile var busyNow: Option[String] = None
    val marker = new java.util.concurrent.atomic.AtomicBoolean(false)
    private def step(name: String)(effect: => Unit = ()): IO[Unit] =
      failAt.collect { case (`name`, e) => e }.fold(IO(effect))(IO.raiseError)
    def busy: IO[Option[String]] = IO(busyNow)
    def raiseGates: IO[Unit] = step("gates")()
    def closeEngineApi(deadline: FiniteDuration): IO[Unit] = step("engine close")()
    def refuseRecoveries: IO[Unit] = step("refuse")()
    def pauseSync(deadline: FiniteDuration): IO[Unit] = step("pause")()
    def drainRecoveries(deadline: FiniteDuration): IO[Unit] = step("drain")()
    def insertBarrier(deadline: FiniteDuration): IO[Unit] = step("barrier")()
    def writeMarker: IO[Unit] = step("marker")(marker.set(true))
    def clearMarker: IO[Unit] = step("clear")(marker.set(false))
    def bindEngineApi: IO[Unit] = step("bind")()
    def liftGates: IO[Unit] = step("lift")()
    def reopenRecoveries: IO[Unit] = step("reopen")()
    def resumeSync(deadline: FiniteDuration): IO[Unit] = step("resume")()
    def restoreProduction: IO[Unit] = step("restore")()

  private def fenceable(role: Role = Role.Ingest): (LifecycleController, Steps) =
    val steps = new Steps
    (new LifecycleController(role, steps = () => steps), steps)

  private def errorCode(): JValue = parse(responseAs[String]) \ "error" \ "code"

  "POST /lifecycle/fence" should "answer 200 with the health body once fenced, and again from Fenced" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val (lifecycle, steps) = fenceable()
    val route = signalServer(lifecycle).route
    post("/lifecycle/fence", "") ~> route ~> check {
      status shouldBe StatusCodes.OK
      contentType.toString shouldBe jsonUtf8
      lifecycleOf() shouldBe JString("fenced")
      (parse(responseAs[String]) \ "fenced") shouldBe JBool(true)
      (parse(responseAs[String]) \ "ready") shouldBe JBool(false)
    }
    steps.marker.get() shouldBe true
    post("/lifecycle/fence", """{"timeoutSeconds": 5}""") ~> route ~> check(status shouldBe StatusCodes.OK)
  }

  it should "answer 400 not_supported_by_role off ingest" taggedAs (UnitTest, RPCTest) in {
    val (lifecycle, _) = fenceable(Role.Replica)
    post("/lifecycle/fence", "") ~> signalServer(lifecycle).route ~> check {
      status shouldBe StatusCodes.BadRequest
      errorCode() shouldBe JString("not_supported_by_role")
    }
    lifecycle.state shouldBe LifecycleState.Running
  }

  it should "answer 500 hook_failed or 504 timeout, and leave the node fenced with no marker" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val (failing, steps) = fenceable()
    steps.failAt = Some("engine close" -> new IllegalStateException("close broke"))
    val route = signalServer(failing).route
    post("/lifecycle/fence", "") ~> route ~> check {
      status shouldBe StatusCodes.InternalServerError
      errorCode() shouldBe JString("hook_failed")
    }
    failing.state shouldBe LifecycleState.Fenced
    steps.marker.get() shouldBe false
    // health says fenced, and not ready, after the failure
    get("/health") ~> route ~> check(lifecycleOf() shouldBe JString("fenced"))
    steps.failAt = Some("pause" -> new java.util.concurrent.TimeoutException("no Paused"))
    post("/lifecycle/fence", "") ~> route ~> check {
      status shouldBe StatusCodes.GatewayTimeout
      errorCode() shouldBe JString("timeout")
    }
    steps.marker.get() shouldBe false
    // the retry completes
    steps.failAt = None
    post("/lifecycle/fence", "") ~> route ~> check(status shouldBe StatusCodes.OK)
    steps.marker.get() shouldBe true
  }

  it should "answer 409 busy with the reason, and change nothing" taggedAs (UnitTest, RPCTest) in {
    val (lifecycle, steps) = fenceable()
    steps.busyNow = Some("a checkpoint import is running")
    post("/lifecycle/fence", "") ~> signalServer(lifecycle).route ~> check {
      status shouldBe StatusCodes.Conflict
      errorCode() shouldBe JString("busy")
      (parse(responseAs[String]) \ "error" \ "message").values.toString should include("checkpoint import")
    }
    lifecycle.state shouldBe LifecycleState.Running
  }

  it should "keep the browser and body guards of the other signals" taggedAs (UnitTest, RPCTest) in {
    val (lifecycle, _) = fenceable()
    val route = signalServer(lifecycle).route
    post("/lifecycle/fence", "{}").withHeaders(
      org.apache.pekko.http.scaladsl.model.headers.RawHeader("Origin", "https://example.org")
    ) ~> route ~> check(status shouldBe StatusCodes.Forbidden)
    post("/lifecycle/unfence", "not json") ~> route ~> check(status shouldBe StatusCodes.BadRequest)
    lifecycle.state shouldBe LifecycleState.Running
  }

  "POST /lifecycle/unfence" should "answer 200 running once unfenced, and 409 when not fenced" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val (lifecycle, steps) = fenceable()
    val route = signalServer(lifecycle).route
    post("/lifecycle/unfence", "") ~> route ~> check {
      status shouldBe StatusCodes.Conflict
      errorCode() shouldBe JString("invalid_transition")
    }
    post("/lifecycle/fence", "") ~> route ~> check(status shouldBe StatusCodes.OK)
    post("/lifecycle/unfence", "") ~> route ~> check {
      status shouldBe StatusCodes.OK
      lifecycleOf() shouldBe JString("running")
    }
    steps.marker.get() shouldBe false
    lifecycle.state shouldBe LifecycleState.Running
  }

  it should "answer 500 and stay fenced, with the marker written back, when the Engine API does not bind" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val (lifecycle, steps) = fenceable()
    val route = signalServer(lifecycle).route
    post("/lifecycle/fence", "") ~> route ~> check(status shouldBe StatusCodes.OK)
    steps.failAt = Some("bind" -> new IllegalStateException("port taken"))
    post("/lifecycle/unfence", "") ~> route ~> check {
      status shouldBe StatusCodes.InternalServerError
      errorCode() shouldBe JString("hook_failed")
    }
    lifecycle.state shouldBe LifecycleState.Fenced
    steps.marker.get() shouldBe true
  }

  "POST /lifecycle/drain of a fenced node" should "answer 202 and stay fenced" taggedAs (UnitTest, RPCTest) in {
    val (lifecycle, _) = fenceable()
    lifecycle.startFenced()
    post("/lifecycle/drain", "") ~> signalServer(lifecycle).route ~> check {
      status shouldBe StatusCodes.Accepted
      lifecycleOf() shouldBe JString("fenced")
    }
    lifecycle.state shouldBe LifecycleState.Fenced
    lifecycle.accepting shouldBe false
  }

  "the admin ActorSystem's settings" should "keep a connection open past the longest synchronous signal" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // conduit C1: SystemConfig read MaxTimeoutSeconds before it was set, and the idle timeout came out at 120 s
    val idle = AdminHttpServer.SystemConfig.getDuration("pekko.http.server.idle-timeout").getSeconds
    idle shouldBe AdminHttpServer.IdleTimeoutSeconds
    val longest = (AdminHttpServer.MaxTimeoutSeconds.seconds + LifecycleController.StepMargin +
      LifecycleController.RollbackBound + AdminHttpServer.SignalAnswerMargin).toSeconds
    idle should be > longest
  }

  // a bound listener on an ActorSystem built as the node builds the admin one, `idleOverride` replacing its idle
  // timeout; a fence that takes `fenceTakes`, asked over a socket: the answer's status, or the failure
  private def fenceOverASocket(idleOverride: Option[String], fenceTakes: FiniteDuration): scala.util.Try[Int] =
    val base = AdminHttpServer.SystemConfig.withFallback(com.typesafe.config.ConfigFactory.load())
    val settings = idleOverride.fold(base)(idle =>
      com.typesafe.config.ConfigFactory.parseString(s"pekko.http.server.idle-timeout = $idle").withFallback(base)
    )
    val adminSystem = org.apache.pekko.actor.ActorSystem("admin-idle-test", settings)
    try
      val steps = new Steps:
        override def pauseSync(deadline: FiniteDuration): IO[Unit] = IO.sleep(fenceTakes)
      val lifecycle = new LifecycleController(Role.Ingest, steps = () => steps)
      val s = new AdminHttpServer(config, IO.pure(snapshot(ready = true)), lifecycle, _ => ())(using adminSystem)
      val port = Await.result(s.run(), 10.seconds).localAddress.getPort
      try
        scala.util.Try(
          java.net.http.HttpClient
            .newHttpClient()
            .send(
              java.net.http.HttpRequest
                .newBuilder(java.net.URI.create(s"http://127.0.0.1:$port/lifecycle/fence"))
                .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                .build(),
              java.net.http.HttpResponse.BodyHandlers.ofString()
            )
            .statusCode()
        )
      finally Await.result(s.stop(), 10.seconds)
    finally Await.result(adminSystem.terminate(), 10.seconds): Unit

  "a synchronous signal over a socket" should "be answered when it takes longer than an idle period" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // the control: with a 1 s idle timeout, a fence that takes 2 s loses its connection before its answer
    fenceOverASocket(Some("1 s"), 2.seconds).isFailure shouldBe true
    // the listener's own settings keep it open, and the fence is answered
    fenceOverASocket(None, 2.seconds) shouldBe scala.util.Success(200)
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
    val taken = new AdminHttpServer(
      config.copy(port = binding.localAddress.getPort),
      IO.pure(snapshot(ready = true)),
      idle,
      _ => ()
    )(using system)
    a[Exception] should be thrownBy Await.result(taken.run(), 10.seconds)
    Await.result(first.stop(), 10.seconds) shouldBe (())
  }
