package com.chipprbots.ethereum.jsonrpc.server.controllers

import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

import cats.effect.IO

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigValueType
import org.json4s.DefaultFormats
import org.json4s.JNull
import org.json4s.native
import org.json4s.native.Serialization

import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.jsonrpc.JsonRpcControllerMetrics
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InternalError
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.MethodNotFound
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.jsonrpc.RoleMethodPolicy
import com.chipprbots.ethereum.jsonrpc.RpcCallStats
import com.chipprbots.ethereum.jsonrpc.RpcNamespaceDenials
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcHttpServer.JsonRpcHttpServerConfig
import com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer.JsonRpcWsServerConfig
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer.JsonRpcIpcServerConfig
import com.chipprbots.ethereum.transactions.TxForwarder
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.Role

trait ApisBase:
  def available: List[String]

trait JsonRpcBaseController:
  self: ApisBase & Logger =>

  import JsonRpcBaseController.*

  val config: JsonRpcConfig
  implicit def executionContext: ExecutionContext

  def apisHandleFns: Map[String, PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]]]

  def enabledApis: Seq[String]

  given formats: DefaultFormats.type = DefaultFormats

  given serialization: Serialization.type = native.Serialization

  /** The transport this controller serves, for the dashboard's per-transport totals (spec 029 FR-038): one of
    * `RpcCallStats.Transports`.
    */
  def transportName: String = RpcCallStats.OtherTransport

  /** The identity this controller serves (spec 030 FR-024): a rule's name, `anonymous` or `unmatched`, on a listener
    * that asks for client certificates. When set, a call to a namespace the caller is not granted is counted in
    * `rpc_namespace_denials_total`. `None` on every other controller, which counts nothing new.
    */
  def identityRule: Option[String] = None

  /** The process's role (spec 023 S3): a method it does not serve answers -32020 ([[RoleMethodPolicy]]) before the
    * configured namespaces are looked at. `ingest`, which serves everything, on every controller that does not say.
    */
  def role: Role = Role.Ingest

  /** Where a non-ingest role sends `eth_sendRawTransaction` (spec 023 S6, FR-010); `None` answers -32020. */
  def txForwarder: Option[TxForwarder] = None

  /** This controller serves a request another process forwarded ([[TxForwarder.ForwardedHeader]], B-887): a non-ingest
    * role does not forward it again.
    */
  def receivedForwarded: Boolean = false

  /** This controller, serving a request that carries [[TxForwarder.ForwardedHeader]]; itself where nothing forwards. */
  def asForwardedHop: JsonRpcBaseController = this

  /** Where this controller's calls are counted for the dashboard: the node's own. */
  protected def callStats: RpcCallStats = RpcCallStats.Node

  def handleRequest(request: JsonRpcRequest): IO[JsonRpcResponse] =
    val startTimeNanos = System.nanoTime()

    log.debug(s"received request ${request.inspect}")

    // For the dashboard (spec 029 FR-038, FR-042): every call is counted and timed once it has ended, a failed one
    // like any other. `observe` is the last statement of each branch below and cannot throw (`RpcCallStats.record`
    // is total), so the answer, the error and their order are what they were. A call whose IO is cancelled (a
    // client that went away, the IPC timeout) ends in none of the branches and is not counted.
    val missing = new AtomicBoolean(false)
    val observed = new AtomicBoolean(false)
    def observe(failed: Boolean): Unit =
      if observed.compareAndSet(false, true) then
        callStats.record(transportName, request.method, !missing.get, System.nanoTime() - startTimeNanos, failed)

    val notFoundFn: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] = { case _ =>
      JsonRpcControllerMetrics.NotFoundMethodsCounter.increment()
      missing.set(true)
      // A known namespace this caller is not granted is a denial; an unknown method is not (FR-024).
      identityRule.foreach { rule =>
        val namespace = RpcNamespaceDenials.namespaceOf(request.method)
        if apisHandleFns.contains(namespace) && !enabledApis.contains(namespace) then
          RpcNamespaceDenials.record(rule, namespace, request.method, transportName)
      }
      IO.pure(errorResponse(request, MethodNotFound))
    }

    // The handler of the namespace folded in last is tried first. A method the role does not serve is refused before
    // it: -32020 says why, where -32601 would say it does not exist (spec 023 contracts/role-matrix.md, precedence).
    // Not for a client identity denied the namespace (spec 030 FR-024): its denial is counted and answered as before,
    // and it learns nothing of the role.
    val deniedToIdentity =
      identityRule.isDefined && !enabledApis.contains(RpcNamespaceDenials.namespaceOf(request.method))
    // A transaction given to a non-ingest role goes to the chain's ingest, whose answer is the caller's (FR-010): with
    // the `eth` namespace configured here and an endpoint; with no endpoint it is not served (-32020).
    val served =
      enabledApis.foldLeft(notFoundFn)((fn, api) => apisHandleFns.getOrElse(api, PartialFunction.empty).orElse(fn))
    val handleFn: PartialFunction[JsonRpcRequest, IO[JsonRpcResponse]] =
      if deniedToIdentity then served
      else if RoleMethodPolicy.forwardedBy(role, request.method) then
        txForwarder match
          case _ if receivedForwarded => { case _ =>
            JsonRpcBaseController.warnForwardedHop(role)
            IO.pure(errorResponse(request, JsonRpcError.NotServedByRole(role, request.method)))
          }
          case Some(forwarder) if enabledApis.contains("eth") => { case req => forwarder.forward(req) }
          case Some(_)                                        => served
          case None => { case _ => IO.pure(errorResponse(request, JsonRpcError.NotServedByRole(role, request.method))) }
      else if !RoleMethodPolicy.servedBy(role, request.method) then { case _ =>
        IO.pure(errorResponse(request, JsonRpcError.NotServedByRole(role, request.method)))
      }
      else served

    handleFn(request)
      .flatTap {
        case JsonRpcResponse(_, _, Some(JsonRpcError(code, message, extraData)), _) =>
          IO {
            log.debug(
              s"JsonRpcError from request: ${request.toStringWithSensitiveInformation} - response code: $code and message: $message. " +
                s"${extraData.map(data => s"Extra info: ${data.values}")}"
            )
            JsonRpcControllerMetrics.MethodsErrorCounter.increment()
            observe(failed = true)
          }
        case JsonRpcResponse(_, _, None, _) =>
          IO {
            JsonRpcControllerMetrics.MethodsSuccessCounter.increment()

            val time = Duration.ofNanos(System.nanoTime() - startTimeNanos)
            JsonRpcControllerMetrics.recordMethodTime(request.method, time)
            observe(failed = false)
          }
      }
      .flatTap(response => IO(log.debug(s"sending response ${response.inspect}")))
      .handleErrorWith { (t: Throwable) =>
        IO {
          JsonRpcControllerMetrics.MethodsExceptionCounter.increment()
          log.error(s"Error serving request: ${request.toStringWithSensitiveInformation}", t)
          observe(failed = true)
        } *> IO.raiseError(t)
      }

  /** [[handle]] for a method that executes on a block's state and changes nothing but its answer (`eth_call`, a
    * simulation, a trace): when the state moves under it the whole request runs again, on a fresh state
    * ([[StateRead.request]], spec 018 Track C). Never for a method with an effect, which would have it twice.
    */
  def handleRead[Req, Res](
      fn: Req => IO[Either[JsonRpcError, Res]],
      rpcReq: JsonRpcRequest
  )(implicit dec: JsonMethodDecoder[Req], enc: JsonEncoder[Res]): IO[JsonRpcResponse] =
    handle[Req, Res](req => StateRead.request(fn(req)), rpcReq)

  def handle[Req, Res](
      fn: Req => IO[Either[JsonRpcError, Res]],
      rpcReq: JsonRpcRequest
  )(implicit dec: JsonMethodDecoder[Req], enc: JsonEncoder[Res]): IO[JsonRpcResponse] =
    // A decoder that throws on malformed params, rather than answering Left, must still produce a JSON-RPC answer: the
    // throw would otherwise leave this method before any IO exists, so the HTTP server answers a bare 500 and a
    // WebSocket request gets no answer at all (B-998). The params are the client's, so it is Invalid params.
    decodeParams(dec, rpcReq) match
      case Right(req) =>
        fn(req)
          .map {
            case Right(success) => successResponse(rpcReq, success)
            case Left(error)    => errorResponse(rpcReq, error)
          }
          .handleError {
            // A state that is not held, or that moved under the read once too often, where the method did not answer
            // it itself (spec 018 Track C): the error a client already gets for a state node that does not exist.
            case fault: StateFault => errorResponse(rpcReq, StateRead.unavailable(fault))
            case ex =>
              log.error("Failed to handle RPC request", ex)
              errorResponse(rpcReq, InternalError)
          }
      case Left(error) =>
        IO.pure(errorResponse(rpcReq, error))

  private def decodeParams[Req](dec: JsonMethodDecoder[Req], rpcReq: JsonRpcRequest): Either[JsonRpcError, Req] =
    try dec.decodeJson(rpcReq.params)
    catch
      case NonFatal(ex) =>
        log.debug(s"Params decoder for ${rpcReq.method} threw on malformed params", ex)
        Left(JsonRpcError.InvalidParams())

  // Every answer is version 2.0, whatever the request named: echoing it answered "jsonrpc": "1.0" to a 1.0 request,
  // which the transports now refuse as an invalid request before it gets here (B-1000).
  private def successResponse[T](req: JsonRpcRequest, result: T)(implicit enc: JsonEncoder[T]): JsonRpcResponse =
    JsonRpcResponse(JsonRpcRequest.Version, Some(enc.encodeJson(result)), None, req.id.getOrElse(JNull))

  def errorResponse[T](req: JsonRpcRequest, error: JsonRpcError): JsonRpcResponse =
    JsonRpcResponse(JsonRpcRequest.Version, None, Some(error), req.id.getOrElse(JNull))

object JsonRpcBaseController:

  private val forwardedHopWarned = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Said once a process: a misconfiguration (another follower's `tx-forward.endpoint` points here), not an event. */
  private def warnForwardedHop(role: Role): Unit =
    if forwardedHopWarned.compareAndSet(false, true) then
      org.slf4j.LoggerFactory
        .getLogger(classOf[JsonRpcBaseController])
        .warn(
          s"role ${role.key} received a forwarded eth_sendRawTransaction and refused it (-32020): another process's " +
            "fukuii.tx-forward.endpoint points here; point it at the chain's ingest. Said once."
        )

  trait JsonRpcConfig:
    /** The shared set, `network.rpc.apis`: the namespaces of every transport that has no key of its own, and of the
      * Engine API's eth_, net_ and web3_ pass-through.
      */
    def apis: Seq[String]

    /** The namespaces served over HTTP(S): `network.rpc.http.apis`, else the shared set. */
    def httpApis: Seq[String] = apis

    /** The namespaces served over WebSocket: `network.rpc.ws.apis`, else the shared set. */
    def wsApis: Seq[String] = apis

    /** The namespaces served over the IPC socket: `network.rpc.ipc.apis`, else the shared set. */
    def ipcApis: Seq[String] = apis

    def accountTransactionsMaxBlocks: Int
    def minerActiveTimeout: FiniteDuration
    def httpServerConfig: JsonRpcHttpServerConfig
    def wsServerConfig: JsonRpcWsServerConfig
    def ipcServerConfig: JsonRpcIpcServerConfig
    def healthConfig: JsonRpcHealthConfig

  object JsonRpcConfig:

    /** HTTP and WebSocket serve these namespaces until an operator sets `network.rpc.http.apis` / `network.rpc.ws.apis`
      * or `network.rpc.apis`: the standard chain namespaces and fukuii's own account-history method. `personal`,
      * `debug`, `admin` (which also carries the non-standard `net_` peer methods), `qa`, `txpool`, `trace`, `miner`,
      * `test`, `testing`, `mcp` and `pool` are opt-in, as in go-ethereum.
      */
    val DefaultHttpWsApis: Seq[String] = Seq("eth", "net", "web3", "fukuii")

    /** IPC serves every production namespace by default, as go-ethereum does: the socket is protected by file
      * permissions, not by the network. Left out: `qa` (qa_mineBlocks, a dev-network tool), `test` and `testing` (test
      * mode and test harness tools), `mcp` (an opt-in feature), `pool` (stratum's miners' addresses, spec 031), and
      * `rpc`, which is always on.
      */
    val DefaultIpcApis: Seq[String] =
      Seq("eth", "net", "web3", "fukuii", "personal", "debug", "admin", "miner", "txpool", "trace")

    def apply(fukuiiConfig: TypesafeConfig, availableApis: List[String]): JsonRpcConfig =
      import scala.concurrent.duration.*
      val rpcConfig = fukuiiConfig.getConfig("network.rpc")

      // A transport uses its own key if the operator set one, else `network.rpc.apis` if the operator set it, else the
      // transport's default. The shipped config sets none of the four keys, so "set" means "set by the operator".
      val shared = parseApis(rpcConfig, "apis", availableApis)
      def forTransport(key: String, default: Seq[String]): Seq[String] =
        parseApis(rpcConfig, key, availableApis)
          .orElse(shared)
          .getOrElse(default.filter(availableApis.contains))

      new JsonRpcConfig:
        override val apis: Seq[String] = shared.getOrElse(DefaultHttpWsApis.filter(availableApis.contains))
        override val httpApis: Seq[String] = forTransport("http.apis", DefaultHttpWsApis)
        override val wsApis: Seq[String] = forTransport("ws.apis", DefaultHttpWsApis)
        override val ipcApis: Seq[String] = forTransport("ipc.apis", DefaultIpcApis)

        override def accountTransactionsMaxBlocks: Int = rpcConfig.getInt("account-transactions-max-blocks")
        override def minerActiveTimeout: FiniteDuration = rpcConfig.getDuration("miner-active-timeout").toMillis.millis

        override val httpServerConfig: JsonRpcHttpServerConfig = JsonRpcHttpServerConfig(fukuiiConfig)
        override val wsServerConfig: JsonRpcWsServerConfig = JsonRpcWsServerConfig(fukuiiConfig)
        override val ipcServerConfig: JsonRpcIpcServerConfig = JsonRpcIpcServerConfig(fukuiiConfig)
        override val healthConfig: JsonRpcHealthConfig = JsonRpcHealthConfig(rpcConfig)

    /** Reads one `apis` key under `network.rpc`: a comma-separated string or a list, names trimmed and lower-cased.
      * `None` when the key is absent. An unknown namespace is a startup error that names the key, so a typo is not
      * silently dropped.
      */
    private[server] def parseApis(
        rpcConfig: TypesafeConfig,
        path: String,
        availableApis: List[String]
    ): Option[Seq[String]] =
      if !rpcConfig.hasPath(path) then None
      else
        val provided: Seq[String] = rpcConfig.getValue(path).valueType match
          case ConfigValueType.STRING => rpcConfig.getString(path).split(",").toSeq
          case _                      => rpcConfig.getStringList(path).asScala.toSeq
        val apis = provided.map(_.trim.toLowerCase).filter(_.nonEmpty).distinct
        val invalidApis = apis.diff(availableApis)
        require(
          invalidApis.isEmpty,
          s"Invalid RPC APIs specified in network.rpc.$path: ${invalidApis.mkString(",")}. " +
            s"Availables are ${availableApis.mkString(",")}"
        )
        Some(apis)
