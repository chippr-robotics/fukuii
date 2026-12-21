package com.chipprbots.ethereum.jsonrpc.server.http

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.AttributeKeys
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.ws.Message
import org.apache.pekko.http.scaladsl.model.ws.TextMessage
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.OverflowStrategy
import org.apache.pekko.stream.SharedKillSwitch
import org.apache.pekko.stream.UniqueKillSwitch
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Keep
import org.apache.pekko.stream.scaladsl.MergeHub
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigValueType
import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.json4s.native.Serialization

import com.chipprbots.ethereum.admin.RpcGate
import com.chipprbots.ethereum.jsonrpc.JsonRpcController
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.PoolJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.PoolService
import com.chipprbots.ethereum.jsonrpc.RoleMethodPolicy
import com.chipprbots.ethereum.jsonrpc.RpcCallStats
import com.chipprbots.ethereum.jsonrpc.RpcNamespaceDenials
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSyntax
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.stratum.events.OutboxError
import com.chipprbots.ethereum.stratum.events.Subscription
import com.chipprbots.ethereum.tls.ListenerId
import com.chipprbots.ethereum.tls.TlsConfigError
import com.chipprbots.ethereum.tls.TlsServerContext
import com.chipprbots.ethereum.tls.TlsServerEngine
import com.chipprbots.ethereum.utils.Logger

/** WebSocket JSON-RPC server.
  *
  * Besu reference: ethereum/api/.../websocket/WebSocketService.java — WS connection lifecycle
  * ethereum/api/.../websocket/WebSocketMessageHandler.java — message routing
  * ethereum/api/.../websocket/methods/EthSubscribe.java — eth_subscribe handler
  * ethereum/api/.../websocket/methods/EthUnsubscribe.java — eth_unsubscribe handler
  *
  * Besu uses Vert.x HTTP server + WebSocketHandler. We use Pekko HTTP's handleWebSocketMessages directive which maps
  * naturally to the same flow: incoming messages → route → outgoing messages.
  *
  * eth_subscribe / eth_unsubscribe are routed directly to SubscriptionManager. pool_subscribe / pool_unsubscribe (spec
  * 031 S7) stream the stratum event outbox, each subscription through a back-pressured stream of its own merged into
  * the connection's output: never through the shared queue, which drops its oldest message when full, so an event is
  * never dropped silently. All other JSON-RPC methods are forwarded to jsonRpcController.handleRequest().
  *
  * Browser connections are accepted only from allowed origins: the `Origin` header is checked against
  * `fukuii.network.rpc.ws.allowed-origins` before the upgrade (see [[WsOriginPolicy]]). The key is optional; when it is
  * absent or empty, pages served from this machine (`localhost`, `127.0.0.1`, `[::1]`, any port) are allowed. Set it to
  * a list of origins, or a comma-separated string, to allow other pages; `*` allows every origin. Clients that send no
  * `Origin` header (CLIs, libraries) are not affected.
  */
class JsonRpcWsServer(
    jsonRpcController: JsonRpcBaseController,
    subscriptionManager: ActorRef[SubscriptionManager.Command],
    config: JsonRpcWsServer.JsonRpcWsServerConfig,
    tlsContext: () => Either[TlsConfigError, Option[TlsServerContext]] = () => Right(None),
    tlsCallers: Option[RpcCallers] = None,
    // spec 031 S7: the `pool` namespace pool_subscribe streams from; the controller's own by default
    poolService: Option[PoolService] = None,
    // the events a live stream holds; the pool's `stratum.events.subscription-buffer` by default
    poolBuffer: Option[Int] = None,
    // spec 023 S5a: whether the node takes new requests and subscriptions, and the requests in flight a drain waits on
    rpcGate: RpcGate = RpcGate.Open
)(implicit system: ActorSystem)
    extends Logger:

  given mat: Materializer = Materializer(system)
  given ec: ExecutionContext = system.dispatcher
  given timeout: Timeout = Timeout(30.seconds)
  given scheduler: Scheduler = system.toTyped.scheduler
  given runtime: IORuntime = IORuntime.global
  given formats: Formats = DefaultFormats + JsonSerializers.RpcErrorJsonSerializer
  given serialization: Serialization.type = org.json4s.native.Serialization

  private val poolRpc: Option[PoolService] = poolService.orElse(jsonRpcController match
    case c: JsonRpcController => Some(c.pool)
    case _                    => None
  )

  private val buffer: Int =
    poolBuffer.orElse(poolRpc.map(_.subscriptionBuffer)).getOrElse(JsonRpcWsServer.PoolSubscriptionBuffer)

  private val originPolicy: WsOriginPolicy = WsOriginPolicy(config.allowedOrigins)

  /** Who is served by which controller (spec 030 FR-020, FR-026): resolved once, at the upgrade, and kept for every
    * message and subscription of the connection.
    */
  private val callers: RpcCallers = tlsCallers.getOrElse(RpcCallers.none(jsonRpcController))

  /** The upgrade is refused with 403 when the request carries an `Origin` header that is not on the allow-list; the
    * connection is not registered with the SubscriptionManager. A request with no `Origin` header is not from a browser
    * and goes through. See [[WsOriginPolicy]]. A request that is not a WebSocket upgrade is answered with 400 and
    * registers nothing: [[buildWsFlow]] registers the connection, so it runs only once the upgrade is in hand.
    */
  val route: Route =
    (pathEndOrSingleSlash | path("ws")) {
      extractRequest { request =>
        val origins = request.headers.filter(_.is("origin")).map(_.value)
        if originPolicy.permits(origins) then
          (extractWebSocketUpgrade & optionalAttribute(AttributeKeys.sslSession)) { (upgrade, session) =>
            val controller = callers.forSession(session.map(_.session)).controller
            complete(upgrade.handleMessages(buildWsFlow(controller)))
          }
        else
          log.warn(
            s"Rejected WebSocket connection: origin not allowed: ${origins.map(WsOriginPolicy.sanitize).mkString(", ")}"
          )
          complete(StatusCodes.Forbidden, "Origin not allowed")
      }
    }

  /** Where the dashboard's RPC view is told whether the server is bound or was stopped; the node's own, and a test's
    * own where a test does not want to touch it.
    */
  protected def callStats: RpcCallStats = RpcCallStats.Node

  /** How long `stop` gives the open connections before it closes them: WebSocket connections are never finished, so
    * every one open when `stop` is called is closed by this time.
    */
  protected def stopDeadline: FiniteDuration = ServerLifecycle.DefaultHardDeadline

  /** The binding, kept: what stops this server and starts it again (`stop`, `start`), and whether it is bound
    * (`isBound`, `boundAddress`). Spec 029 FR-052.
    */
  lazy val lifecycle: ServerLifecycle =
    new ServerLifecycle(RpcCallStats.Ws, () => bind(), callStats, stopDeadline, () => closeConnections())

  // Terminating the binding does not close an upgraded WebSocket connection (measured: it stays open, and counted, for
  // as long as the client keeps it), so each connection's flow runs through the switch of the run it was opened in, and
  // `stop` shuts that switch down. A run is one bind: `bind` makes the next run's switch, so a connection opened after a
  // start is never closed by the previous stop.
  @volatile private var connections: SharedKillSwitch = KillSwitches.shared("json-rpc-ws-connections")

  private def closeConnections(): Unit = connections.shutdown()

  private val openCount = new AtomicInteger(0)

  /** The WebSocket connections open now (upgraded, and not yet closed), for the preview of `rpc stop ws`. */
  def openConnections: Int = openCount.get()

  def run(): Unit =
    // The outcome is logged, and said to the RPC view, by the lifecycle.
    val _ = lifecycle.start()

  /** Whether the listener speaks TLS (WSS), from its `tls` block (spec 030 FR-014). */
  def isTls: Boolean = config.tlsEnabled

  private def bind(): Future[Http.ServerBinding] =
    // Read on every bind, so `rpc start ws` from the dashboard takes the material as it is now. A TLS context that
    // cannot be built is a failed bind, never a plaintext listener (FR-012).
    tlsContext() match
      case Left(error) => Future.failed(new IllegalStateException(error.message))
      case Right(tls) =>
        connections = KillSwitches.shared("json-rpc-ws-connections")
        val server = Http(system).newServerAt(config.interface, config.port)
        val bindingF = tls match
          case None         => server.bind(route)
          case Some(secure) =>
            // As on the HTTP listener: the TLS session on the upgrade request, which the connection keeps for its
            // life, and a refused handshake counted and logged with its address (FR-017, FR-026).
            val settings = TlsServerEngine.serverSettings(system)
            server
              .enableHttps(TlsServerEngine.connectionContext(secure))
              .withSettings(settings)
              .bindFlow(
                TlsServerEngine.observeHandshakes(ListenerId.RpcWs, TlsServerEngine.routeHandler(route, settings))
              )
        val scheme = if tls.isDefined then "WSS" else "WS"
        bindingF.foreach(b => log.info(s"JSON RPC $scheme server listening on ${b.localAddress}"))
        bindingF

  private def buildWsFlow(controller: JsonRpcBaseController): Flow[Message, Message, Any] =
    val connId = UUID.randomUUID().toString

    // Outbound queue: SubscriptionManager pushes JSON strings here
    val (queue, outboundSource) = Source
      .queue[String](256, OverflowStrategy.dropHead)
      .preMaterialize()

    // the pool_subscribe streams, back-pressured by the socket; the connection ends with the queue (eagerComplete)
    val (poolSink, poolSource) = MergeHub.source[String](16).preMaterialize()
    val pool = new PoolStreams(poolSink, queue)

    // Counted where the connection is registered, before the manager hears of it, and uncounted once it ends: see the
    // `watchTermination` below.
    openCount.incrementAndGet()
    subscriptionManager ! RegisterConnection(connId, queue)

    // Inbound sink: parse JSON-RPC, route, push response to queue
    val inboundSink: Sink[Message, Any] = Sink.foreach[Message] {
      case TextMessage.Strict(text) =>
        handleWsMessage(text, connId, queue, controller, pool)
      case TextMessage.Streamed(stream) =>
        stream.runFold("")(_ + _).foreach(text => handleWsMessage(text, connId, queue, controller, pool))
      case _ => ()
    }

    val outboundMessages =
      outboundSource.merge(poolSource, eagerComplete = true).map(pool.sent).map(TextMessage.Strict(_))

    // Shut down by `stop`: it completes the inbound side, which ends the coupled flow, which makes the server send the
    // close frame; `watchTermination` below then tells the manager.
    val killSwitch = connections
    Flow[Message]
      .via(killSwitch.flow[Message])
      .via(Flow.fromSinkAndSourceCoupled(inboundSink, outboundMessages))
      .watchTermination() { (mat, doneFuture) =>
        doneFuture.onComplete { _ =>
          // Before the message, so that whoever sees the connection closed sees it uncounted.
          openCount.decrementAndGet()
          subscriptionManager ! ConnectionClosed(connId)
          pool.closeAll()
        }
        mat
      }

  private def handleWsMessage(
      text: String,
      connId: String,
      queue: org.apache.pekko.stream.scaladsl.SourceQueueWithComplete[String],
      controller: JsonRpcBaseController,
      pool: PoolStreams
  ): Unit =
    def sendResponse(json: String): Unit = queue.offer(json)

    def errorResponse(id: JValue, code: Int, message: String): String =
      val resp = JObject(
        "jsonrpc" -> JString("2.0"),
        "id" -> id,
        "error" -> JObject("code" -> JInt(code), "message" -> JString(message))
      )
      compact(render(resp))

    def errorJson(id: JValue, error: JsonRpcError): String =
      compact(render(JObject("jsonrpc" -> JString("2.0"), "id" -> id, "error" -> JsonRpcWsServer.errorObject(error))))

    val parsed =
      if !JsonDepthGuard.withinDepth(text) || !JsonSyntax.isOneValue(text) then None
      else
        try Some(parse(text))
        catch case _: Exception => None
    parsed match
      case None =>
        sendResponse(errorResponse(JNull, -32700, "Parse error"))

      case Some(json) =>
        // One reading for every transport (B-1000): a notification is run and never answered, a 1.0 request or one
        // with no method is an invalid request. An array is answered as one invalid request: batches are not served
        // over WebSocket yet (B-1000 follow-up).
        JsonRpcRequest.fromJson(json) match
          case Left(answer) => answer.foreach(r => sendResponse(Serialization.write(r)))
          case Right(req)   => answerRequest(req)

    def answerRequest(req: JsonRpcRequest): Unit =
      val id = req.id.getOrElse(JNull)
      val method = req.method
      val params: Option[JValue] = req.params
      // every answer to this request goes through here: none for a notification
      def reply(json: String): Unit = if !req.isNotification then sendResponse(json)

      method match
        // A draining or stopping node takes no new request or subscription on a connection that is open (spec 023
        // T067); it answers like the HTTP listener, in the JSON-RPC error form since a frame has no status. A
        // connection ends with the node's stop. Unsubscribing stays allowed: it releases something.
        case m if m != "" && !m.endsWith("_unsubscribe") && !rpcGate.accepting =>
          reply(errorResponse(id, RpcGate.DrainingCode, RpcGate.DrainingMessage))

        // the subscriptions are answered here, not by the controller, so the role is asked here too (spec 023 S3), as
        // the controller asks it: after a denied namespace of a client identity, before a namespace not configured
        case "eth_subscribe" | "eth_unsubscribe" | "pool_subscribe" | "pool_unsubscribe"
            if !RoleMethodPolicy.servedBy(controller.role, method) &&
              !(controller.identityRule.isDefined && !controller.enabledApis.contains(
                RpcNamespaceDenials.namespaceOf(method)
              )) =>
          reply(errorJson(id, JsonRpcError.NotServedByRole(controller.role, method)))

        // eth_subscribe and eth_unsubscribe are in the `eth` namespace, as in go-ethereum: a WebSocket endpoint that
        // does not serve `eth` answers them like any other method it does not serve.
        case "eth_subscribe" | "eth_unsubscribe" if !controller.enabledApis.contains("eth") =>
          // answered here, before the controller, so the denial is counted here too (spec 030 FR-024)
          controller.identityRule.foreach(rule => RpcNamespaceDenials.record(rule, "eth", method, "ws"))
          reply(errorResponse(id, JsonRpcError.MethodNotFound.code, JsonRpcError.MethodNotFound.message))

        case "eth_subscribe" =>
          val subType = params.flatMap {
            case JArray(JString(t) :: _) => Some(t)
            case _                       => None
          }
          val subParams = params.flatMap {
            case JArray(_ :: p :: _) => Some(p)
            case _                   => None
          }
          subType match
            case None =>
              reply(errorResponse(id, -32602, "Invalid params: missing subscription type"))
            case Some(t) =>
              subscriptionManager
                .ask[SubscribeResponse](replyTo => Subscribe(connId, t, subParams, replyTo))
                .foreach {
                  case SubscribeResponse(Right(subId)) =>
                    val hex = "0x" + subId.toHexString
                    reply(
                      compact(
                        render(
                          JObject(
                            "jsonrpc" -> JString("2.0"),
                            "id" -> id,
                            "result" -> JString(hex)
                          )
                        )
                      )
                    )
                  case SubscribeResponse(Left(err)) =>
                    reply(errorResponse(id, -32602, err))
                }

        case "eth_unsubscribe" =>
          val subIdOpt = params.flatMap {
            case JArray(JString(s) :: _) =>
              val hex = s.stripPrefix("0x").stripPrefix("0X")
              try Some(java.lang.Long.parseLong(hex, 16))
              catch case _: Exception => None
            case _ => None
          }
          subIdOpt match
            case None =>
              reply(errorResponse(id, -32602, "Invalid params: missing subscription id"))
            case Some(subId) =>
              subscriptionManager.ask[UnsubscribeResponse](replyTo => Unsubscribe(connId, subId, replyTo)).foreach {
                case UnsubscribeResponse(found) =>
                  reply(
                    compact(
                      render(
                        JObject(
                          "jsonrpc" -> JString("2.0"),
                          "id" -> id,
                          "result" -> JBool(found)
                        )
                      )
                    )
                  )
              }

        case "pool_subscribe" | "pool_unsubscribe" if !controller.enabledApis.contains("pool") =>
          controller.identityRule.foreach(rule => RpcNamespaceDenials.record(rule, "pool", method, "ws"))
          reply(errorResponse(id, JsonRpcError.MethodNotFound.code, JsonRpcError.MethodNotFound.message))

        // A pool_subscribe that is a notification is not run: its answer is the first element of its stream, which a
        // notification must not get, and a stream whose id its client never learns could not be stopped.
        case "pool_subscribe" if req.isNotification => ()

        case "pool_subscribe" =>
          val outbox = poolRpc.fold[Either[JsonRpcError, com.chipprbots.ethereum.stratum.events.EventOutbox]](
            Left(PoolService.StratumDisabled)
          )(_.outbox)
          val from: Either[String, Option[Long]] = params match
            case Some(JArray(JString("events") :: Nil)) | Some(JArray(JString("events") :: JNull :: Nil)) =>
              Right(None)
            case Some(JArray(JString("events") :: (o: JObject) :: Nil)) =>
              o \ "fromSeq" match
                case JNothing | JNull => Right(None)
                case v =>
                  PoolJsonMethodsImplicits
                    .seqOf(v)
                    .map(Some(_))
                    .toRight("fromSeq: a decimal string within 0 and 9223372036854775807")
            case _ => Left("pool_subscribe takes [\"events\", { fromSeq? }]")
          (outbox, from) match
            case (_, Left(why))   => reply(errorResponse(id, -32602, s"Invalid params: $why"))
            case (Left(error), _) => reply(errorJson(id, error))
            case (Right(_), Right(_)) if pool.open >= JsonRpcWsServer.MaxPoolSubscriptions =>
              reply(
                errorResponse(
                  id,
                  JsonRpcWsServer.LimitExceededCode,
                  s"limit exceeded: at most ${JsonRpcWsServer.MaxPoolSubscriptions} pool subscriptions per connection"
                )
              )
            case (Right(o), Right(fromSeq)) =>
              fromSeq.filter(o.isGap(_)) match
                case Some(_) => reply(errorJson(id, PoolService.gap(o.oldestSeq)))
                case None =>
                  val subscription = o.subscribe(fromSeq, buffer)
                  val subId = pool.start(subscription)
                  // the id is the stream's first element: no notification goes out before it, and it is never
                  // dropped by the shared queue
                  pool.run(
                    subId,
                    compact(render(JObject("jsonrpc" -> JString("2.0"), "id" -> id, "result" -> JString(subId))))
                  )

        case "pool_unsubscribe" =>
          params match
            case Some(JArray(JString(subId) :: Nil)) =>
              reply(
                compact(render(JObject("jsonrpc" -> JString("2.0"), "id" -> id, "result" -> JBool(pool.stop(subId)))))
              )
            case _ => reply(errorResponse(id, -32602, "Invalid params: missing subscription id"))

        case _ =>
          // All other JSON-RPC methods: delegate to standard controller.
          // Counted in flight until answered, so that a drain waits for it; refused if the drain began since the check
          // above.
          if rpcGate.enter() then
            // deferred, so a request whose IO throws while it is built still reaches `exit` below
            IO.defer(controller.handleRequest(req))
              .unsafeToFuture()
              .andThen { case _ => rpcGate.exit() }
              .foreach(resp => reply(Serialization.write(resp)))
          else reply(errorResponse(id, RpcGate.DrainingCode, RpcGate.DrainingMessage))

  /** A connection's `pool_subscribe` streams (spec 031 S7). Each is a [[Subscription]] read into the connection's
    * output through `hub`, so the socket's back-pressure reaches the subscription's own bounded buffer: a reader too
    * slow for the events overflows it, and is then told `-32051 lagging` and disconnected (`contracts/events-v1.md`). A
    * gap, or the node stopping, ends that subscription only, with its error.
    */
  final private class PoolStreams(
      hub: Sink[String, org.apache.pekko.NotUsed],
      queue: org.apache.pekko.stream.scaladsl.SourceQueueWithComplete[String]
  ):
    private val streams = new java.util.concurrent.ConcurrentHashMap[String, (Subscription, Option[UniqueKillSwitch])]()
    private val ids = new java.util.concurrent.atomic.AtomicLong(0L)
    @volatile private var closed = false
    // the replay's store reads: off the stream's and the actors' threads
    private val blocking: ExecutionContext = system.dispatchers.lookup("pekko.actor.default-blocking-io-dispatcher")

    /** The streams this connection holds open. */
    def open: Int = streams.size

    def start(subscription: Subscription): String =
      val subId = "0x" + java.lang.Long.toHexString(ids.incrementAndGet())
      streams.put(subId, (subscription, None))
      if closed then stop(subId): Unit
      subId

    /** Streams `subId`'s events, after `reply` (the answer to the `pool_subscribe` that made it). */
    def run(subId: String, reply: String): Unit =
      Option(streams.get(subId)).foreach { (subscription, _) =>
        val switch = Source
          .single(reply)
          .concat(Source.unfoldAsync[Option[Subscription], String](Some(subscription)) {
            case None => Future.successful(None)
            case Some(s) =>
              s.next()(using blocking).map {
                case Right(event) => Some((Some(s), notification(subId, "result" -> parse(event.json))))
                // ended by pool_unsubscribe: the stream ends, with no error, after what it already sent
                case Left(_) if streams.remove(subId) == null => None
                case Left(error) =>
                  val note = notification(
                    subId,
                    "error" -> JsonRpcWsServer.errorObject(PoolService.errorOf(error, s.outboxHealthy))
                  )
                  // lagging: the connection closes once this, after every event before it, has gone out
                  if error.isInstanceOf[OutboxError.Lagging] then
                    com.chipprbots.ethereum.stratum.StratumMetrics.eventLagging()
                    closing.add(note): Unit
                  Some((None, note))
              }
          })
          .viaMat(KillSwitches.single)(Keep.right)
          .to(hub)
          .run()
        // gone already: ended by its own error (the stream sends it and ends), or the connection closed between
        // `start` and here (nothing can be sent: cut it)
        if streams.replace(subId, (subscription, Some(switch))) == null && closed then
          switch.shutdown()
          subscription.cancel()
      }

    /** `pool_unsubscribe`: the subscription is cancelled, and its stream ends in order, after the elements already in
      * it (its id among them, for a subscription stopped at once). Never the kill switch: it would drop them.
      */
    def stop(subId: String): Boolean =
      Option(streams.remove(subId)).exists { (subscription, _) =>
        subscription.cancel()
        true
      }

    /** The connection ended: nothing more can be sent, so every stream is cut at once. */
    def closeAll(): Unit =
      closed = true
      streams.keySet().asScala.toList.foreach { subId =>
        Option(streams.remove(subId)).foreach { (subscription, switch) =>
          switch.foreach(_.shutdown())
          subscription.cancel()
        }
      }

    // the lagging notifications, by identity: sent, they close the connection
    private val closing = java.util.Collections.synchronizedSet(
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[String, java.lang.Boolean]())
    )

    /** Every message the connection sends passes here: a lagging notification, once out, completes the queue, which
      * ends the output and so the connection (`-32051 lagging`: the reader is disconnected).
      */
    def sent(message: String): String =
      if !closing.isEmpty && closing.remove(message) then queue.complete()
      message

    private def notification(subId: String, field: (String, JValue)): String =
      compact(
        render(
          JObject(
            "jsonrpc" -> JString("2.0"),
            "method" -> JString("pool_subscription"),
            "params" -> JObject("subscription" -> JString(subId), field)
          )
        )
      )

object JsonRpcWsServer:

  /** The events a `pool_subscribe` stream holds for a reader behind it before it is `-32051 lagging`. */
  val PoolSubscriptionBuffer: Int = 4096

  /** The `pool_subscribe` streams one connection may hold (`contracts/pool-rpc.md`); one more is -32005. */
  val MaxPoolSubscriptions: Int = 8
  val LimitExceededCode: Int = -32005

  /** A JSON-RPC error object, `data` where the error has one. */
  def errorObject(error: JsonRpcError): JValue =
    JObject(
      List("code" -> JInt(error.code), "message" -> JString(error.message)) ++ error.data.map("data" -> _).toList
    )

  trait JsonRpcWsServerConfig:
    val enabled: Boolean
    val interface: String
    val port: Int

    /** Origins that may open a WebSocket connection from a browser (`fukuii.network.rpc.ws.allowed-origins`). Empty
      * means the default of [[WsOriginPolicy.DefaultAllowedOrigins]]; `*` allows every origin.
      */
    val allowedOrigins: Seq[String] = Seq.empty

    /** `network.rpc.ws.tls.enabled` (spec 030); false where a configuration does not carry the block. */
    val tlsEnabled: Boolean = false

  object JsonRpcWsServerConfig:
    def apply(fukuiiConfig: com.typesafe.config.Config): JsonRpcWsServerConfig =
      val wsConfig = fukuiiConfig.getConfig("network.rpc.ws")
      new JsonRpcWsServerConfig:
        override val enabled: Boolean = wsConfig.getBoolean("enabled")
        override val interface: String = wsConfig.getString("interface")
        override val port: Int = wsConfig.getInt("port")
        override val allowedOrigins: Seq[String] = parseAllowedOrigins(wsConfig)
        override val tlsEnabled: Boolean = wsConfig.hasPath("tls.enabled") && wsConfig.getBoolean("tls.enabled")

    /** Reads the optional `allowed-origins` key of the `ws` block: a list of strings, or one comma-separated string.
      * Absent (or null) gives an empty list, which selects the default.
      */
    private[http] def parseAllowedOrigins(wsConfig: com.typesafe.config.Config): Seq[String] =
      val key = "allowed-origins"
      if !wsConfig.hasPath(key) then Seq.empty
      else
        wsConfig.getValue(key).valueType match
          case ConfigValueType.LIST => wsConfig.getStringList(key).asScala.toSeq
          case _                    => wsConfig.getString(key).split(',').toSeq
