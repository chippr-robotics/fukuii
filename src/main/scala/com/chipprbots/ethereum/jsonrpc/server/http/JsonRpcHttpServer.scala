package com.chipprbots.ethereum.jsonrpc.server.http

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.cors.javadsl.CorsRejection
import org.apache.pekko.http.cors.scaladsl.CorsDirectives.*
import org.apache.pekko.http.cors.scaladsl.model.HttpOriginMatcher
import org.apache.pekko.http.cors.scaladsl.settings.CorsSettings
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.server.*
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.settings.ServerSettings
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigValueType
import org.json4s.DefaultFormats
import org.json4s.Formats
import org.json4s.JArray
import org.json4s.JNull
import org.json4s.JValue
import org.json4s.native
import org.json4s.native.Serialization

import com.chipprbots.ethereum.admin.RpcGate
import com.chipprbots.ethereum.faucet.jsonrpc.FaucetJsonRpcController
import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.healthcheck.HealthcheckResult
import com.chipprbots.ethereum.jsonrpc.*
import com.chipprbots.ethereum.jsonrpc.LogScans
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLService
import com.chipprbots.ethereum.jsonrpc.mcp.McpProtocol
import com.chipprbots.ethereum.jsonrpc.mcp.McpStateless
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers
import com.chipprbots.ethereum.jsonrpc.server.JsonRpcBatch
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.tls.IdentityRules
import com.chipprbots.ethereum.tls.TlsConfigError
import com.chipprbots.ethereum.tls.TlsServerContext
import com.chipprbots.ethereum.transactions.TxForwarder
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.ConfigUtils
import com.chipprbots.ethereum.utils.Logger

trait JsonRpcHttpServer extends Json4sSupport with Logger:
  private val LogSearchMethods = Set("eth_getLogs", "eth_getFilterLogs", "eth_getFilterChanges")

  val jsonRpcController: JsonRpcBaseController
  val jsonRpcHealthChecker: JsonRpcHealthChecker
  val config: JsonRpcHttpServerConfig

  /** Optional GraphQL endpoint, mounted at `POST /graphql` when defined. */
  val graphQLService: Option[GraphQLService] = None

  /** Whether this listener takes new JSON-RPC and GraphQL requests, and the count of those in flight a drain waits on
    * (spec 023 S5a, T067). Open by default; the node's is its lifecycle controller. The legacy `/health`, `/readiness`,
    * `/healthcheck` and `/buildinfo` are not gated: an orchestrator watches a draining node through them.
    */
  def rpcGate: RpcGate = RpcGate.Open

  /** Who is served by which controller (spec 030 FR-020–FR-028). By default every request is served by
    * [[jsonRpcController]]; a listener that asks for client certificates resolves each caller from its TLS session.
    */
  def callers: RpcCallers = RpcCallers.none(jsonRpcController)

  /** The caller of this request, from the TLS session Pekko puts on it (`ssl-session-attribute`, research D-2). */
  private def caller: Directive1[RpcCaller] =
    optionalAttribute(AttributeKeys.sslSession).map(info => callers.forSession(info.map(_.session)))

  private val rpcDraining: HttpResponse =
    HttpResponse(
      status = StatusCodes.ServiceUnavailable,
      entity = HttpEntity(ContentTypes.`application/json`, RpcGate.DrainingBody)
    )

  private val graphQlDraining: HttpResponse =
    HttpResponse(
      status = StatusCodes.ServiceUnavailable,
      entity = HttpEntity(
        ContentTypes.`application/json`,
        s"""{"errors":[{"message":"${RpcGate.DrainingMessage}"}]}"""
      )
    )

  /** `inner` for a request the node takes: it is counted as in flight until its answer is complete, so a drain waits
    * for it. A request the node does not take (draining or stopping) is answered `refusal`, a 503, and counted nothing.
    */
  private def gated(refusal: HttpResponse)(inner: Route): Route = ctx =>
    if rpcGate.enter() then
      val result =
        try inner(ctx)
        catch
          case e: Throwable =>
            rpcGate.exit()
            throw e
      result.andThen { case _ => rpcGate.exit() }(using ctx.executionContext)
    else ctx.complete(refusal)

  private val graphQlDisabled: HttpResponse =
    HttpResponse(
      status = StatusCodes.NotFound,
      entity = HttpEntity(ContentTypes.`application/json`, """{"errors":[{"message":"graphql disabled"}]}""")
    )

  given runtime: IORuntime = IORuntime.global
  given serialization: Serialization.type = native.Serialization

  given formats: Formats = DefaultFormats + JsonSerializers.RpcErrorJsonSerializer

  def corsAllowedOrigins: HttpOriginMatcher

  val corsSettings: CorsSettings = (CorsSettings.defaultSettings: @annotation.nowarn("cat=deprecation"))
    .withAllowGenericHttpRequests(true)
    .withAllowedOrigins(corsAllowedOrigins)

  implicit def myRejectionHandler: RejectionHandler =
    RejectionHandler
      .newBuilder()
      .handle {
        // A body that is not JSON-RPC is answered with the -32700 error in a 200 response, as go-ethereum's HTTP server
        // answers every JSON-RPC error (rpc/http.go); the status says only whether HTTP itself failed (B-025).
        // A body over the entity limit is the one malformed body answered with an HTTP status: 413 and a plain-text
        // `content length too large`, as go-ethereum's HTTP server answers it (rpc/http.go validateRequest).
        case MalformedRequestContentRejection(_, cause) if isEntityTooLarge(cause) =>
          complete(
            HttpResponse(
              StatusCodes.ContentTooLarge,
              entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "content length too large")
            )
          )
        case _: MalformedRequestContentRejection =>
          // id null, as JSON-RPC 2.0 section 5 has it for a request whose id cannot be read; it was 0 (B-1000)
          complete((StatusCodes.OK, JsonRpcResponse("2.0", None, Some(JsonRpcError.ParseError), JNull)))
        case _: CorsRejection =>
          complete(StatusCodes.Forbidden)
      }
      .result()

  /** Whether `cause` is pekko-http refusing a body over `pekko.http.server.parsing.max-content-length` (or whatever
    * `withSizeLimit` set): an `EntityStreamSizeException`, directly or as the cause of what wrapped it.
    */
  private def isEntityTooLarge(cause: Throwable): Boolean =
    Iterator.iterate(cause)(_.getCause).takeWhile(_ != null).take(8).exists(_.isInstanceOf[EntityStreamSizeException])

  protected val rateLimit = new RateLimit(config.rateLimit)

  private val callerPolicy = new HttpCallerPolicy(config.allowedHosts, config.interface, config.corsAllowedOrigins)

  /** Every route, the health checks included, is behind [[HttpCallerPolicy]]. */
  private def checkedCaller(inner: Route): Route =
    extractRequest(request => callerPolicy.refusal(request).fold(inner)(complete(_)))

  /** GraphQL runs what it is posted, so it takes the one content type the JSON-RPC route takes. */
  private def jsonBody(inner: Route): Route =
    extractRequestEntity { entity =>
      // type and subtype alone, as the JSON-RPC route's unmarshaller reads them: parameters do not change the type
      val mediaType = entity.contentType.mediaType
      if mediaType.mainType == "application" && mediaType.subType == "json" then inner
      else complete(graphQlNotJson)
    }

  private val graphQlNotJson: HttpResponse =
    HttpResponse(
      status = StatusCodes.UnsupportedMediaType,
      entity = HttpEntity(
        ContentTypes.`application/json`,
        """{"errors":[{"message":"POST /graphql takes a body sent with Content-Type: application/json"}]}"""
      )
    )

  private val routes: Route = handleRejections(myRejectionHandler) {
    cors(corsSettings) {
      (path("health") & pathEndOrSingleSlash & get) {
        handleHealth()
      } ~ (path("readiness") & pathEndOrSingleSlash & get) {
        handleReadiness()
      } ~ (path("healthcheck") & pathEndOrSingleSlash & get) {
        handleHealthcheck()
      } ~ (path("buildinfo") & pathEndOrSingleSlash & get) {
        handleBuildInfo()
      } ~ path("graphql") {
        (post & caller) { who =>
          graphQLService match
            case Some(svc) if who.graphQl =>
              jsonBody {
                gated(graphQlDraining) {
                  extractStrictEntity(5.seconds) { entity =>
                    val body = entity.data.utf8String
                    handleGraphQL(svc, body)
                  }
                }
              }
            case Some(_) =>
              // A caller whose rule does not list graphql gets what a node without GraphQL answers (FR-028).
              who.label.foreach(l => RpcNamespaceDenials.record(l, IdentityRules.GraphQl, "POST /graphql", "http"))
              complete(graphQlDisabled)
            case None =>
              complete(graphQlDisabled)
        }
      } ~ (path("mcp") & pathEndOrSingleSlash & caller) { who =>
        mcpRoute(who)
      } ~ (pathEndOrSingleSlash & post & caller & optionalHeaderValueByName(TxForwarder.ForwardedHeader)) {
        (who, forwarded) =>
          // a request another process forwarded is not forwarded again (B-887)
          val controller = if forwarded.isDefined then who.controller.asForwardedHop else who.controller
          // The body is parsed once, as JSON, and routed by its shape: an array is a batch, anything else one request
          // (B-105). It used to be unmarshalled as a single request first and, for a batch, failed and was parsed again
          // as a list; that needed the entity buffered to be read twice (toStrictEntity), since a streamed entity is a
          // one-shot source and a batch then failed with -32700 depending on TCP timing (hive engine-withdrawals). One
          // read needs neither. A body that is not JSON, or not requests, is still the -32700 of myRejectionHandler.
          gated(rpcDraining) {
            entity(as[JValue]) {
              // JSON-RPC 2.0 section 6: an empty batch is one invalid request, answered with one error (B-1000)
              case JArray(Nil) =>
                complete((StatusCodes.OK, JsonRpcResponse("2.0", None, Some(JsonRpcError.InvalidRequest), JNull)))
              case JArray(_) if config.rateLimit.enabled =>
                complete(StatusCodes.MethodNotAllowed, JsonRpcError.MethodNotFound)
              case JArray(items) =>
                // each element is answered on its own, by the caller's controller (US3 scenario 3); an element that is
                // not a request is answered as one, and a notification not at all. A batch of notifications only is
                // answered with nothing, never an empty array (section 6).
                onSuccess(answerBatch(controller, items).unsafeToFuture()) {
                  case Vector()  => complete(noAnswer)
                  case responses => complete(HttpResponse(StatusCodes.OK, entity = JsonRpcBatch.entity(responses)))
                }
              case single =>
                JsonRpcRequest.fromJson(single) match
                  case Left(Some(refusal)) => complete((StatusCodes.OK, refusal))
                  case Left(None)          => complete(noAnswer)
                  case Right(statusReq) if statusReq.method == FaucetJsonRpcController.Status =>
                    handleRequest(controller, statusReq)
                  case Right(jsonReq) =>
                    rateLimit {
                      handleRequest(controller, jsonReq)
                    }
            }
          }
      }
    }
  }

  val route: Route = checkedCaller(routes)

  /** `/mcp`: the Model Context Protocol's Streamable HTTP transport (B-1258, docs/MCP.md), for the `mcp` namespace and
    * no other method. The node keeps no session and never speaks first, so each POST is answered with one JSON body and
    * GET (a stream of the server's own messages) and DELETE (the end of a session) are 405, as the transport allows. A
    * caller not served `mcp` gets a 404. The Origin check the transport asks for is this server's CORS check, which
    * answers 403.
    */
  private def mcpRoute(who: RpcCaller): Route =
    if !who.controller.enabledApis.contains(McpProtocol.Namespace) then
      who.label.foreach(l => RpcNamespaceDenials.record(l, McpProtocol.Namespace, "/mcp", "http"))
      complete(StatusCodes.NotFound)
    else
      extractMethod {
        case HttpMethods.POST =>
          gated(rpcDraining) {
            handleRejections(mcpRejections) {
              extractRequest { http =>
                def header(name: String) = http.headers.find(_.is(name.toLowerCase)).map(_.value.trim)
                entity(as[JValue])(mcpMessage(who.controller, _, header))
              }
            }
          }
        case _ =>
          complete(HttpResponse(StatusCodes.MethodNotAllowed, headers = List(headers.Allow(HttpMethods.POST))))
      }

  /** One message, or the batch the 2025-03-26 revision allows. A notification is taken with an empty 202 and runs
    * nothing: the node keeps no session it could change. A request without an id is no notification in MCP, and is
    * refused rather than run unseen. A message that is not a JSON-RPC request is a 400 with the error.
    *
    * A request of the stateless revision ([[McpStateless]]) is held to that revision's rules: its headers must say what
    * its body says, it is never in a batch, and a method the node does not have is a 404 with the error.
    */
  private def mcpMessage(controller: JsonRpcBaseController, message: JValue, header: String => Option[String]): Route =
    def accepted = HttpResponse(StatusCodes.Accepted)
    val version = header(McpProtocol.VersionHeader)
    message match
      case JArray(Nil) => complete(mcpRefusal(JsonRpcError.InvalidRequest, JNull))
      case JArray(_) if version.exists(!McpProtocol.SupportedVersions.contains(_)) =>
        complete(mcpRefusal(JsonRpcError.InvalidRequest, JNull))
      case JArray(_) if config.rateLimit.enabled =>
        complete(StatusCodes.MethodNotAllowed, JsonRpcError.MethodNotFound)
      case JArray(items) =>
        onSuccess(
          answerBatch(controller, items, r => McpProtocol.isMethod(r.method) && !r.isNotification).unsafeToFuture()
        ) {
          case Vector()  => complete(accepted)
          case responses => complete(HttpResponse(StatusCodes.OK, entity = JsonRpcBatch.entity(responses)))
        }
      case single =>
        JsonRpcRequest.fromMcpJson(single) match
          case Left(Some(refusal)) => complete((StatusCodes.BadRequest, refusal))
          case Left(None)          => complete(accepted)
          case Right(request) if request.isNotification =>
            if request.method.startsWith("notifications/") then complete(accepted)
            else complete(mcpRefusal(JsonRpcError.InvalidRequest, JNull))
          case Right(request) if McpStateless.applies(request, version) =>
            McpStateless.checkHeaders(request, header) match
              case Left(error) => complete(mcpRefusal(error, request.id.getOrElse(JNull)))
              case Right(_) if !McpStateless.serves(request) =>
                val notFound =
                  JsonRpcResponse("2.0", None, Some(JsonRpcError.MethodNotFound), request.id.getOrElse(JNull))
                complete((StatusCodes.NotFound, notFound))
              case Right(_) => rateLimit(handleRequest(controller, request))
          case Right(request) if !McpProtocol.isMethod(request.method) =>
            complete(
              (
                StatusCodes.OK,
                JsonRpcResponse("2.0", None, Some(JsonRpcError.MethodNotFound), request.id.getOrElse(JNull))
              )
            )
          case Right(request) => rateLimit(handleRequest(controller, request))

  private def mcpRefusal(error: JsonRpcError, id: JValue): (StatusCode, JsonRpcResponse) =
    (StatusCodes.BadRequest, JsonRpcResponse("2.0", None, Some(error), id))

  /** A body that is not JSON is a 400 here, where the Ethereum API answers it 200; one too large stays a 413. */
  private def mcpRejections: RejectionHandler =
    RejectionHandler
      .newBuilder()
      .handle {
        case MalformedRequestContentRejection(_, cause) if !isEntityTooLarge(cause) =>
          complete(mcpRefusal(JsonRpcError.ParseError, JNull))
      }
      .result()

  /** What a notification, or a batch of notifications only, is answered with: an empty 200, as go-ethereum's HTTP
    * server writes nothing for it (rpc/http.go).
    */
  private def noAnswer: HttpResponse = HttpResponse(StatusCodes.OK)

  /** Completes when a batch's time is up: `config.batchTimeout` after the batch started. A test replaces it with a
    * signal, so that it does not wait on the clock.
    */
  protected def batchDeadline: IO[Unit] = IO.sleep(config.batchTimeout)

  /** The answers to a batch's elements ([[JsonRpcBatch.answers]]), under `config.batchLimits` and
    * `config.batchTimeout`, by the caller's controller. A request that is not `served` here is not run, and its method
    * not found.
    */
  private[http] def answerBatch(
      controller: JsonRpcBaseController,
      items: List[JValue],
      served: JsonRpcRequest => Boolean = _ => true
  ): IO[Vector[ByteString]] =
    JsonRpcBatch.answers(items, config.batchLimits, batchDeadline, serialization.write(_)) { item =>
      JsonRpcRequest.fromJson(item) match
        case Left(refusal) => IO.pure(refusal)
        case Right(request) if !served(request) =>
          IO.pure(Option.unless(request.isNotification) {
            JsonRpcResponse("2.0", None, Some(JsonRpcError.MethodNotFound), request.id.getOrElse(JNull))
          })
        case Right(request) =>
          controller.handleRequest(request).map(answer => Option.unless(request.isNotification)(answer))
    }

  def handleRequest(request: JsonRpcRequest): StandardRoute = handleRequest(jsonRpcController, request)

  private def handleRequest(controller: JsonRpcBaseController, request: JsonRpcRequest): StandardRoute =
    if request.isNotification then complete(answerInTime(controller, request).map(_ => noAnswer).unsafeToFuture())
    else complete(handleResponse(answerInTime(controller, request)).unsafeToFuture())

  /** Ends when this listener is about to give up on a request (`pekko.http.server.request-timeout`, 20 s by default,
    * after which it answers 503 and nobody reads the answer). None where it never does. A test replaces it.
    */
  protected def searchDeadline: Option[IO[Unit]] =
    ServerSettings(actorSystem).timeouts.requestTimeout match
      case timeout: FiniteDuration => Some(IO.sleep(LogScans.deadlineWithin(timeout)))
      case _                       => None

  /** The controller's answer. A log search is cancelled, which ends its scan and leaves its filter where it was, and
    * answered -32002, before the listener gives up (B-1338). Other methods are not cut: some carry on by design.
    */
  private def answerInTime(controller: JsonRpcBaseController, request: JsonRpcRequest): IO[JsonRpcResponse] =
    val answered = controller.handleRequest(request)
    searchDeadline.filter(_ => LogSearchMethods.contains(request.method)).fold(answered) { deadline =>
      IO.race(answered, deadline)
        .map(_.left.getOrElse {
          JsonRpcResponse("2.0", None, Some(JsonRpcError.RequestTimeout), request.id.getOrElse(JNull))
        })
    }

  // Every JSON-RPC answer, error or not, is a 200: the error is in the body (go-ethereum rpc/http.go). Parse errors,
  // invalid requests and invalid params answered 400 here before (B-025).
  private def handleResponse(f: IO[JsonRpcResponse]): IO[(StatusCode, JsonRpcResponse)] =
    f.map(jsonRpcResponse => (StatusCodes.OK, jsonRpcResponse))

  /** The actor system the server binds in. */
  def actorSystem: ActorSystem

  /** Where the dashboard's RPC view is told whether the server is bound or was stopped; the node's own, and a test's
    * own where a test does not want to touch it.
    */
  protected def callStats: RpcCallStats = RpcCallStats.Node

  /** How long `stop` gives requests in flight before it closes every connection. */
  protected def stopDeadline: FiniteDuration = ServerLifecycle.DefaultHardDeadline

  /** One bind of [[route]] on `config.interface:config.port`. It makes the binding and nothing else: the bound or
    * stopped state is kept, and said to [[callStats]], by [[lifecycle]]. A server that cannot bind (a bad TLS context,
    * an address in use) answers with a failed future, not a throw. A route-only test double that is never bound keeps
    * this default, which says so.
    */
  protected def bind(): Future[Http.ServerBinding] =
    Future.failed(new UnsupportedOperationException("this server is not bound by a real bind"))

  /** The binding, kept: what stops this server and starts it again (`stop`, `start`), and whether it is bound
    * (`isBound`, `boundAddress`). Spec 029 FR-052.
    */
  lazy val lifecycle: ServerLifecycle =
    new ServerLifecycle(RpcCallStats.Http, () => bind(), callStats, stopDeadline)(using actorSystem.dispatcher)

  /** Whether the server speaks TLS (`mode = https`), for the dashboard's previews. */
  def isTls: Boolean = config.tlsEnabled

  /** Starts the server and returns the binding future: `lifecycle.start()` in the servers that bind.
    *
    * Returning the future rather than Unit is what lets a caller wait for the socket to be LISTENING rather than merely
    * for bind() to have been requested. StdNode does exactly that, so that "node started" means the JSON-RPC port
    * actually accepts connections. See StdNode.startJsonRpcHttpServer for why that matters to hive.
    */
  def run(): Future[Http.ServerBinding]

  private def handleHealth(): StandardRoute =
    // Simple liveness check - if server responds, it's alive
    val healthResponse = HealthcheckResponse(
      List(
        HealthcheckResult.ok("server", Some("running"))
      )
    )
    complete(
      HttpResponse(
        status = StatusCodes.OK,
        entity = HttpEntity(ContentTypes.`application/json`, serialization.writePretty(healthResponse))
      )
    )

  private def handleReadiness(): StandardRoute =
    val responseF = jsonRpcHealthChecker.readinessCheck()
    val httpResponseF =
      responseF.map {
        case response if response.isOK =>
          HttpResponse(
            status = StatusCodes.OK,
            entity = HttpEntity(ContentTypes.`application/json`, serialization.writePretty(response))
          )
        case response =>
          HttpResponse(
            status = StatusCodes.ServiceUnavailable,
            entity = HttpEntity(ContentTypes.`application/json`, serialization.writePretty(response))
          )
      }
    complete(httpResponseF.unsafeToFuture()(using runtime))

  private def handleHealthcheck(): StandardRoute =
    val responseF = jsonRpcHealthChecker.healthCheck
    val httpResponseF =
      responseF.map {
        case response if response.isOK =>
          HttpResponse(
            status = StatusCodes.OK,
            entity = HttpEntity(ContentTypes.`application/json`, serialization.writePretty(response))
          )
        case response =>
          HttpResponse(
            status = StatusCodes.InternalServerError,
            entity = HttpEntity(ContentTypes.`application/json`, serialization.writePretty(response))
          )
      }
    complete(httpResponseF.unsafeToFuture()(using runtime))

  private def handleGraphQL(svc: GraphQLService, body: String): StandardRoute =
    GraphQLService.parseJsonBody(body) match
      case Left(msg) =>
        val escaped = msg.replace("\\", "\\\\").replace("\"", "\\\"")
        val errJson = s"""{"errors":[{"message":"$escaped"}]}"""
        complete(HttpResponse(StatusCodes.BadRequest, entity = HttpEntity(ContentTypes.`application/json`, errJson)))
      case Right(req) =>
        val fut = svc
          .execute(req.query, req.variables, req.operationName)
          .map { case (statusCode, json) =>
            val httpStatus = statusCode match
              case 200 => StatusCodes.OK
              case 400 => StatusCodes.BadRequest
              case 500 => StatusCodes.InternalServerError
              case _   => StatusCodes.OK
            HttpResponse(httpStatus, entity = HttpEntity(ContentTypes.`application/json`, json.noSpaces))
          }
          .unsafeToFuture()
        complete(fut)

  private def handleBuildInfo(): StandardRoute =
    val buildInfo = Serialization.writePretty(BuildInfo.toMap)(using DefaultFormats)
    complete(
      HttpResponse(
        status = StatusCodes.OK,
        entity = HttpEntity(ContentTypes.`application/json`, buildInfo)
      )
    )

object JsonRpcHttpServer extends Logger:

  def apply(
      jsonRpcController: JsonRpcBaseController,
      jsonRpcHealthchecker: JsonRpcHealthChecker,
      config: JsonRpcHttpServerConfig,
      fTlsContext: () => Either[TlsConfigError, TlsServerContext],
      graphQLService: Option[GraphQLService] = None,
      tlsCallers: Option[RpcCallers] = None,
      rpcGate: RpcGate = RpcGate.Open
  )(implicit actorSystem: ActorSystem): Either[String, JsonRpcHttpServer] =
    config.mode match
      // `tls { enabled = true }` makes the server secure under either mode value; `mode = "https"` is the deprecated
      // form of the same (spec 030 FR-007), and the start-up check refuses the two together.
      case "http" | "https" if config.tlsEnabled =>
        Right(
          new SecureJsonRpcHttpServer(
            jsonRpcController,
            jsonRpcHealthchecker,
            config,
            fTlsContext,
            graphQLService,
            tlsCallers,
            rpcGate
          )(using actorSystem)
        )
      case "http" =>
        Right(
          new InsecureJsonRpcHttpServer(jsonRpcController, jsonRpcHealthchecker, config, graphQLService, rpcGate)(using
            actorSystem
          )
        )
      case _ => Left(s"Cannot start JSON RPC server: Invalid mode ${config.mode} selected")

  trait RateLimitConfig:
    val enabled: Boolean
    val minRequestInterval: FiniteDuration
    val latestTimestampCacheSize: Int

  object RateLimitConfig:
    def apply(rateLimitConfig: TypesafeConfig): RateLimitConfig =
      new RateLimitConfig:
        override val enabled: Boolean = rateLimitConfig.getBoolean("enabled")
        override val minRequestInterval: FiniteDuration =
          rateLimitConfig.getDuration("min-request-interval").toMillis.millis
        override val latestTimestampCacheSize: Int = rateLimitConfig.getInt("latest-timestamp-cache-size")

  trait JsonRpcHttpServerConfig:
    val mode: String
    val enabled: Boolean
    val interface: String
    val port: Int

    /** `network.rpc.http.tls.enabled` (spec 030); false where a configuration does not carry the block. */
    val tlsBlockEnabled: Boolean = false

    /** The listener speaks TLS: from its `tls` block, or from the deprecated `mode = "https"`. */
    def tlsEnabled: Boolean = tlsBlockEnabled || mode == "https"
    val corsAllowedOrigins: HttpOriginMatcher

    /** The host names served besides loopback names and IP addresses (`network.rpc.http.allowed-hosts`); empty serves
      * every name and logs the others ([[HttpCallerPolicy]]).
      */
    val allowedHosts: Seq[String] = Nil
    val rateLimit: RateLimitConfig

    /** The time a batch of requests may take before its unfinished calls are answered "request timed out"
      * (`network.rpc.http.batch-timeout`).
      */
    val batchTimeout: FiniteDuration = JsonRpcHttpServerConfig.DefaultBatchTimeout

    /** How many requests a batch may have and how large its answers may be together
      * (`network.rpc.http.batch-request-limit`, `batch-response-max-size`).
      */
    val batchLimits: JsonRpcBatch.Limits = JsonRpcBatch.Limits.Public

  object JsonRpcHttpServerConfig:
    /** Under pekko-http's default `request-timeout` of 20 s, after which the request is answered 503 whatever the route
      * is doing; go-ethereum's 29.9 s (WriteTimeout 30 s less 100 ms) would never fire here.
      */
    val DefaultBatchTimeout: FiniteDuration = 19.seconds

    def apply(fukuiiConfig: TypesafeConfig): JsonRpcHttpServerConfig =
      val rpcHttpConfig = fukuiiConfig.getConfig("network.rpc.http")

      new JsonRpcHttpServerConfig:
        override val mode: String = rpcHttpConfig.getString("mode")
        override val enabled: Boolean = rpcHttpConfig.getBoolean("enabled")
        override val interface: String = rpcHttpConfig.getString("interface")
        override val port: Int = rpcHttpConfig.getInt("port")
        override val tlsBlockEnabled: Boolean =
          rpcHttpConfig.hasPath("tls.enabled") && rpcHttpConfig.getBoolean("tls.enabled")

        override val corsAllowedOrigins: HttpOriginMatcher =
          ConfigUtils.parseCorsAllowedOrigins(rpcHttpConfig, "cors-allowed-origins")

        override val allowedHosts: Seq[String] = parseHosts(rpcHttpConfig, "allowed-hosts")

        override val rateLimit: RateLimitConfig = RateLimitConfig(rpcHttpConfig.getConfig("rate-limit"))

        override val batchTimeout: FiniteDuration =
          if rpcHttpConfig.hasPath("batch-timeout") then rpcHttpConfig.getDuration("batch-timeout").toMillis.millis
          else DefaultBatchTimeout

        override val batchLimits: JsonRpcBatch.Limits =
          val default = JsonRpcBatch.Limits.Public
          JsonRpcBatch.Limits(
            maxRequests =
              if rpcHttpConfig.hasPath("batch-request-limit") then rpcHttpConfig.getInt("batch-request-limit")
              else default.maxRequests,
            maxResponseBytes =
              if rpcHttpConfig.hasPath("batch-response-max-size") then rpcHttpConfig.getLong("batch-response-max-size")
              else default.maxResponseBytes
          )

    /** [[parseNames]], refusing the start on an entry that could never match a `Host` header. */
    private def parseHosts(config: TypesafeConfig, key: String): Seq[String] =
      val entries = parseNames(config, key)
      entries.find(!HttpCallerPolicy.isEntry(_)).foreach { entry =>
        throw new IllegalArgumentException(
          s"${HttpCallerPolicy.HostsKey}: '${WsOriginPolicy.sanitize(entry)}' is not a host name. Give the name alone, " +
            "without a scheme or a path, as in \"rpc.example.com\" or \"fukuii\", or \"*\" for every name."
        )
      }
      entries

    /** A list, or one comma-separated string; absent or null is empty. */
    private def parseNames(config: TypesafeConfig, key: String): Seq[String] =
      if !config.hasPath(key) then Nil
      else
        val names = config.getValue(key).valueType match
          case ConfigValueType.LIST => config.getStringList(key).asScala.toSeq
          case _                    => config.getString(key).split(',').toSeq
        names.map(_.trim).filter(_.nonEmpty)
