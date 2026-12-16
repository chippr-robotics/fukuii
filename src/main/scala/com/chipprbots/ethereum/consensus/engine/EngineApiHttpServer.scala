package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.json4s.native.JsonMethods.*

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.tls.ListenerId
import com.chipprbots.ethereum.tls.TlsConfigError
import com.chipprbots.ethereum.tls.TlsServerContext
import com.chipprbots.ethereum.tls.TlsServerEngine
import com.chipprbots.ethereum.utils.Logger

/** Separate HTTP server for the Engine API on the authrpc port (default 8551). JWT-authenticated, accepts only engine_*
  * methods.
  *
  * Runs on a **dedicated `ActorSystem`** (see #1209). Pekko HTTP's server-side TCP acceptor, per-connection actor, and
  * request parser all run on the system's `default-dispatcher`. If we share the main node's ActorSystem with this
  * server, the same dispatcher hosts every peer-handshake actor (`PeerActor`, RLPx framing, ETH69_STATUS exchange,
  * blacklisting). On Sepolia / mainnet bootstrap with 16+ simultaneous peer handshakes, the default-dispatcher
  * mailboxes deepen and Lighthouse's `engine_forkchoiceUpdated` POSTs can't reach the handler within its ~8s client
  * timeout — it intermittently stalls for minutes at a time.
  *
  * Pekko HTTP has no `pekko.http.server.dispatcher` config key, so this is the canonical isolation pattern (mirrors
  * go-ethereum's `n.httpAuth` separate `httpServer` and reth's `with_tokio_runtime()` for the auth RPC).
  */
class EngineApiHttpServer(
    controller: EngineApiController,
    jwtAuth: JwtAuthenticator,
    config: EngineApiHttpServer.Config,
    // Where each call is noted once it has ended, for the dashboard (spec 029 FR-040): the node's own.
    calls: EngineCallLog = EngineCallLog.Node,
    // Server TLS for the authrpc port (spec 030 FR-015): the transport only. JWT stays mandatory either way, and no
    // client certificate is ever asked for. Read at each start; a context that cannot be built fails the bind.
    tls: () => Either[TlsConfigError, Option[TlsServerContext]] = () => Right(None)
) extends Logger:

  // Dedicated ActorSystem isolated from the main node's peer-management dispatchers.
  // Loads `engine-api-system.conf` from the classpath which overrides only
  // `pekko.actor.default-dispatcher` and `pekko.http.server.*` — every other Pekko
  // setting (logging, mailboxes, etc.) is inherited from the main `application.conf`.
  private val systemConfig: TypesafeConfig =
    ConfigFactory.load("engine-api-system.conf").withFallback(ConfigFactory.load())
  implicit private val system: ActorSystem = ActorSystem("engine-api", systemConfig)
  implicit private val ec: ExecutionContext = system.dispatcher

  // Dedicated `IORuntime` for Engine API handlers (#1209 follow-up). The previous
  // `IORuntime.global` was shared across the entire JVM — every cats-effect IO
  // (sync coordinators, RegularSync, block import, MPT operations, etc.) competed
  // with Engine API handlers for the same compute pool. On Sepolia bootstrap with
  // 6+ peer handshakes/sec saturating the work-stealing pool's ~4 cores (cats-effect
  // default = `availableProcessors`), `engine_exchangeCapabilities` and
  // `engine_forkchoiceUpdated` requests queued behind sync work and lighthouse's
  // 8 s client timeout fired first — leaving the EL effectively offline.
  //
  // Hive's `ethereum/engine` Paris suite (65 tests) passes 100 % under controlled
  // load with the shared IORuntime, so the Engine API code path is correct; the
  // failure is purely resource contention. A dedicated runtime gives Engine API
  // handlers their own work-stealing pool, mirroring go-ethereum's `n.httpAuth`
  // separate goroutine pool and reth's `with_tokio_runtime()` auth-server isolation.
  //
  // 4 compute threads is sufficient — Lighthouse holds a single keep-alive
  // connection and pipelines at most a handful of in-flight requests. The blocking
  // pool stays default-sized because Engine API handlers don't perform blocking I/O
  // (everything is `IO.delay` over in-memory state or RocksDB which uses its own
  // thread pool).
  // cats-effect internal work-stealing pool API is not stable across minor versions;
  // a plain JDK work-stealing pool is equivalent for Engine API purposes (no native I/O).
  private val engineComputeService = java.util.concurrent.Executors.newWorkStealingPool(4)
  private val engineCompute: ExecutionContext = ExecutionContext.fromExecutorService(engineComputeService)
  private val (engineBlocking, shutdownBlocking) =
    IORuntime.createDefaultBlockingExecutionContext(threadPrefix = "engine-api-blocking")
  private val (engineScheduler, shutdownScheduler) =
    IORuntime.createDefaultScheduler(threadPrefix = "engine-api-scheduler")
  implicit private val ioRuntime: IORuntime = IORuntime(
    compute = engineCompute,
    blocking = engineBlocking,
    scheduler = engineScheduler,
    shutdown = () =>
      shutdownScheduler()
      shutdownBlocking()
      engineComputeService.shutdown()
    ,
    config = cats.effect.unsafe.IORuntimeConfig()
  )

  implicit private val formats: Formats = DefaultFormats

  @volatile private var bindingOpt: Option[Http.ServerBinding] = None

  // Each server binds once: a new listener is a new server (spec 023 S5b-3, the unfence).
  private val started = new AtomicBoolean(false)

  // The requests being answered, from the route's entry until their response has a value (B-826): a close awaits them,
  // so that no handler is cut off by the teardown of the pools it runs on.
  private val inFlightCount = new AtomicInteger(0)
  // Completed, and cleared, the next time nothing is in flight: what a close waits on. A completed one left here (its
  // last request answered as it was registered) is never handed out again: [[whenIdle]] replaces it.
  private[engine] val nextIdle = new AtomicReference[Promise[Unit]](null)
  private val tornDown = new AtomicBoolean(false)

  /** The requests being answered now. */
  def inFlight: Int = inFlightCount.get()

  /** The binding, while the listener is bound. */
  def binding: Option[Http.ServerBinding] = bindingOpt

  /** Whether its ActorSystem and IORuntime have been torn down: it serves nothing again. */
  def isStopped: Boolean = tornDown.get()

  // Counted in until its response has a value, on every path: a handler that throws, fatally or not, is counted out.
  private def counted(response: => Future[HttpResponse]): Future[HttpResponse] =
    inFlightCount.incrementAndGet()
    val answered =
      try response
      catch
        case NonFatal(e) => Future.failed(e)
        case fatal: Throwable =>
          countedOut()
          throw fatal
    answered.onComplete(_ => countedOut())(using ExecutionContext.parasitic)
    answered

  private def countedOut(): Unit =
    if inFlightCount.decrementAndGet() == 0 then Option(nextIdle.getAndSet(null)).foreach(_.trySuccess(()))

  /** A moment at which nothing is in flight: now, or when the last request in flight is answered. A waiter found
    * completed is stale (its last request was answered as it was registered) and is replaced, never handed out.
    */
  @scala.annotation.tailrec
  final private[engine] def whenIdle: Future[Unit] =
    if inFlightCount.get() == 0 then Future.unit
    else
      val current = nextIdle.get()
      if current != null && !current.isCompleted then current.future
      else
        val waiter = Promise[Unit]()
        if !nextIdle.compareAndSet(current, waiter) then whenIdle
        else
          // answered between the look and the registration: no decrement will complete it, so it is completed and
          // cleared here
          if inFlightCount.get() == 0 then
            waiter.trySuccess(())
            nextIdle.compareAndSet(waiter, null): Unit
          waiter.future

  val route: Route =
    (pathEndOrSingleSlash & post) {
      jwtAuth.authenticate { _ =>
        entity(as[String]) { body =>
          val startedNanos = System.nanoTime()
          val response = counted {
            if !JsonDepthGuard.withinDepth(body) then
              // refused before the recursive parser sees it; the JSON-RPC error of a body that is not parsed
              calls.observeUnreadable(startedNanos)
              Future.successful(
                HttpResponse(
                  StatusCodes.BadRequest,
                  entity = HttpEntity(
                    ContentTypes.`application/json`,
                    compact(render(responseToJson(JsonRpcResponse("2.0", None, Some(JsonRpcError.ParseError), JNull))))
                  )
                )
              )
            else
              try
                val json = parse(body)
                json match
                  case JArray(requests) =>
                    // Batch request
                    val responses = requests.map { reqJson =>
                      processRequest(reqJson)
                    }
                    Future.sequence(responses).map { resps =>
                      val jsonStr = compact(render(JArray(resps.map(responseToJson).toList)))
                      HttpResponse(entity = HttpEntity(ContentTypes.`application/json`, jsonStr))
                    }
                  case obj: JObject =>
                    // Single request
                    processRequest(obj).map { resp =>
                      val jsonStr = compact(render(responseToJson(resp)))
                      HttpResponse(entity = HttpEntity(ContentTypes.`application/json`, jsonStr))
                    }
                  case _ =>
                    calls.observeUnreadable(startedNanos)
                    Future.successful(
                      HttpResponse(
                        StatusCodes.BadRequest,
                        entity = HttpEntity(ContentTypes.`application/json`, """{"error":"Invalid JSON"}""")
                      )
                    )
              catch
                case e: Exception =>
                  log.error(s"Engine API parse error: ${e.getMessage}")
                  calls.observeUnreadable(startedNanos)
                  Future.successful(
                    HttpResponse(
                      StatusCodes.BadRequest,
                      entity = HttpEntity(ContentTypes.`application/json`, s"""{"error":"${e.getMessage}"}""")
                    )
                  )
          }
          complete(response)
        }
      }
    }

  private def processRequest(json: JValue): Future[JsonRpcResponse] =
    val startedNanos = System.nanoTime()
    val method = (json \ "method").extractOpt[String].getOrElse("unknown")
    try
      log.debug(s"Engine API request: method=$method")
      val request = JsonRpcRequest(
        jsonrpc = (json \ "jsonrpc").extractOpt[String].getOrElse("2.0"),
        method = (json \ "method").extract[String],
        params = (json \ "params") match
          case arr: JArray => Some(arr)
          case _           => None
        ,
        id = (json \ "id").extractOpt[JValue]
      )
      val answer = controller.handleRequest(request).unsafeToFuture().recover { case e: Exception =>
        log.error(s"Engine API handler error: ${e.getMessage}")
        JsonRpcResponse("2.0", None, Some(JsonRpcError.InternalError), request.id.getOrElse(JNull))
      }
      // Noted for the dashboard (spec 029 FR-040, FR-042) by a callback of its own beside the answer, not chained in
      // front of it: the future handed back is the one the handler made. The note runs on this server's dispatcher
      // once that future has a value, just before or just after the answer is rendered, and waits for nothing: it
      // is constant work of under a microsecond (`EngineCallLogBenchmark`). `observe` cannot throw.
      answer.onComplete(result => calls.observe(method, json, result, startedNanos))
      answer
    catch
      case e: Exception =>
        log.error(s"Engine API request decode error for method=$method: ${e.getMessage}", e)
        val failed = JsonRpcResponse("2.0", None, Some(JsonRpcError.InternalError), JNull)
        calls.observe(method, json, scala.util.Success(failed), startedNanos)
        Future.successful(failed)

  private def responseToJson(resp: JsonRpcResponse): JValue =
    val resultField: List[(String, JValue)] = resp.result.map(r => "result" -> r).toList
    val errorField: List[(String, JValue)] = resp.error.map { e =>
      "error" -> JObject(
        "code" -> JInt(e.code),
        "message" -> JString(e.message)
      )
    }.toList
    val fields: List[(String, JValue)] =
      ("jsonrpc" -> JString(resp.jsonrpc)) :: resultField ::: errorField ::: List("id" -> resp.id)
    JObject(fields)

  /** Binds the listener. Once only: a server whose listener was closed is not bound again, a new server is (spec 023
    * S5b-3, [[EngineApiListener]]).
    */
  def start(): Future[Http.ServerBinding] =
    if !started.compareAndSet(false, true) then
      Future.failed(new IllegalStateException("an Engine API server binds once: a new listener is a new server"))
    else if tornDown.get() then Future.failed(new IllegalStateException("the Engine API server was stopped"))
    else bindNow()

  private def bindNow(): Future[Http.ServerBinding] =
    val server = Http().newServerAt(config.interface, config.port)
    val bindFuture = tls() match
      case Left(error)         => Future.failed(new IllegalStateException(error.message))
      case Right(None)         => server.bind(route)
      case Right(Some(secure)) =>
        // As on the RPC listeners: a refused handshake is counted and logged with its address (FR-017).
        val settings = TlsServerEngine.serverSettings(system)
        server
          .enableHttps(TlsServerEngine.connectionContext(secure))
          .withSettings(settings)
          .bindFlow(
            TlsServerEngine.observeHandshakes(ListenerId.EngineApi, TlsServerEngine.routeHandler(route, settings))
          )
    // The binding is recorded before the future handed back completes, on the completing thread: a close or a bind
    // that follows it sees it. Whether it bound is noted for the dashboard's RPC view (spec 029 FR-039).
    bindFuture.transform { bound =>
      com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node
        .listening(com.chipprbots.ethereum.jsonrpc.RpcCallStats.Engine, bound.isSuccess)
      bound.foreach { binding =>
        everBound = true
        bindingOpt = Some(binding)
        log.info(
          s"Engine API server started on ${config.interface}:${config.port} " +
            s"(isolated ActorSystem '${system.name}', default-dispatcher='engine-api-dispatcher')"
        )
      }
      bound
    }(using ExecutionContext.parasitic)

  /** The graceful close (spec 023 S5b-3, B-826), for the fence, all within `deadline`:
    *   1. the listener takes no new connection (`unbind`);
    *   1. every handler in flight is awaited, and its answer given a moment to be written
    *      ([[EngineApiHttpServer.FlushGrace]]);
    *   1. the connections are closed (`ServerBinding.terminate`): a request that arrives meanwhile on a kept-alive one
    *      is answered first, by Pekko HTTP;
    *   1. every handler still running is awaited again, and the dedicated ActorSystem and IORuntime are terminated.
    *
    * In that order because Pekko HTTP's terminate fails at once a connection it finds idle, and an answer handed to it
    * and not yet written goes with it: the answers in flight at the close are written before it.
    *
    * A close that does not end in time fails with [[EngineApiHttpServer.CloseTimedOut]] and tears nothing down: the
    * handlers still running finish on their pools, and a close retried awaits them again. No new connection is taken
    * meanwhile; one kept alive may still be served, where the fence's gate answers every `engine_*` method -32021.
    */
  def close(deadline: FiniteDuration): IO[Unit] = closeWithin(deadline, tearDownOnFailure = false)

  /** As [[close]], for the shutdown and for a server that failed to bind: the pools are torn down however the close
    * ends, and a timeout is still raised, after the teardown, for the caller to report.
    */
  def closeForShutdown(deadline: FiniteDuration): IO[Unit] = closeWithin(deadline, tearDownOnFailure = true)

  private def closeWithin(deadline: FiniteDuration, tearDownOnFailure: Boolean): IO[Unit] =
    val closing =
      for
        began <- IO.monotonic
        left = (now: FiniteDuration) => (deadline - (now - began)).max(Duration.Zero)
        _ <- stopAccepting(deadline)
        _ <- IO.monotonic.flatMap(now => awaitIdle(left(now), deadline))
        _ <- flushWait(began, deadline)
        _ <- IO.monotonic.flatMap(now => unbind(left(now), deadline))
        _ <- IO.monotonic.flatMap(now => awaitIdle(left(now), deadline))
        _ <- tearDown
        ended <- IO.monotonic
        _ <- IO(log.info(s"Engine API server closed in ${(ended - began).toMillis} ms: no request in flight"))
      yield ()
    if tearDownOnFailure then closing.onError { case _ => tearDown.attempt.void }
    else closing

  // No new connection taken; those open are still served.
  private def stopAccepting(deadline: FiniteDuration): IO[Unit] =
    bindingOpt match
      case None => IO.unit
      case Some(binding) =>
        EngineApiHttpServer
          .awaitFuture(binding.unbind())
          .timeoutTo(deadline, IO.raiseError(new EngineApiHttpServer.CloseTimedOut(deadline, inFlight)))
          .void

  // The connections closed, a request on them answered or, past `left`, answered 503 by Pekko HTTP. A binding whose
  // terminate fails is kept, for a close retried to terminate it again.
  private def unbind(left: FiniteDuration, deadline: FiniteDuration): IO[Unit] =
    bindingOpt match
      case None => IO.unit
      case Some(binding) =>
        EngineApiHttpServer
          .awaitFuture(binding.terminate(left))
          .timeoutTo(
            left + EngineApiHttpServer.TerminateGrace,
            IO.raiseError(new EngineApiHttpServer.CloseTimedOut(deadline, inFlight))
          )
          .flatMap { _ =>
            IO {
              bindingOpt = None
              com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node
                .listening(com.chipprbots.ethereum.jsonrpc.RpcCallStats.Engine, false)
              log.info(s"Engine API listener ${config.interface}:${config.port} unbound; in flight: $inFlight")
            }
          }

  // A moment with no handler running, within `left`.
  private def awaitIdle(left: FiniteDuration, deadline: FiniteDuration): IO[Unit] =
    EngineApiHttpServer
      .awaitFuture(whenIdle)
      .timeoutTo(
        left,
        IO.defer {
          val running = inFlight
          IO(log.warn(s"Engine API server: $running request(s) still in flight $deadline after the close began")) >>
            IO.raiseError(new EngineApiHttpServer.CloseTimedOut(deadline, running))
        }
      )

  // The answers of the handlers just awaited are handed to their connections, not yet written: a listener that was bound
  // gives them a moment, within the close's deadline, before its connections are closed. Best effort, not a barrier: see
  // [[EngineApiHttpServer.FlushGrace]].
  @volatile private var everBound = false

  private def flushWait(began: FiniteDuration, deadline: FiniteDuration): IO[Unit] =
    if !everBound then IO.unit
    else
      IO.monotonic.flatMap { now =>
        IO.sleep(EngineApiHttpServer.FlushGrace.min((deadline - (now - began)).max(Duration.Zero)))
      }

  // Once: the ActorSystem first, then the IORuntime's pools, after the handlers on them have ended.
  private val tearDown: IO[Unit] =
    IO.defer {
      if !tornDown.compareAndSet(false, true) then IO.unit
      else
        EngineApiHttpServer
          .awaitFuture(system.terminate())
          .timeoutTo(
            EngineApiHttpServer.TeardownWait,
            IO.raiseError(
              new java.util.concurrent.TimeoutException(
                s"the Engine API ActorSystem did not terminate in ${EngineApiHttpServer.TeardownWait}"
              )
            )
          )
          .guarantee(IO(ioRuntime.shutdown()))
          .void
    }

  /** The shutdown's close, as a future: [[closeForShutdown]] within `deadline`. */
  def stop(deadline: FiniteDuration = EngineApiHttpServer.DefaultCloseDeadline): Future[Unit] =
    closeForShutdown(deadline).unsafeToFuture()(using IORuntime.global)

  /** [[closeForShutdown]] on the calling thread. A close that did not end in `timeout` throws
    * [[EngineApiHttpServer.CloseTimedOut]] once the pools are torn down: it is the caller's to report, never swallowed
    * (B-826).
    */
  def stopSync(timeout: FiniteDuration = EngineApiHttpServer.DefaultCloseDeadline): Unit =
    closeForShutdown(timeout).unsafeRunSync()(using IORuntime.global)

object EngineApiHttpServer:

  /** How long a close waits when its caller names no bound: the shutdown step's own default. */
  val DefaultCloseDeadline: FiniteDuration = 10.seconds

  /** Beyond the close's deadline, how long Pekko HTTP's terminate is given to report the connections closed. */
  val TerminateGrace: FiniteDuration = 2.seconds

  /** How long a listener that was bound is given, once nothing is in flight, for its connections to write their last
    * answers before they are closed: at most what is left of the close's deadline.
    *
    * Best effort, not a barrier. Pekko HTTP's terminate fails at once a connection it finds idle, and an answer handed
    * to the connection and not yet written goes with it; nothing the route sees marks the write as done (a streamed
    * entity's end marks the bytes rendered, not written, and would change the answers' framing on the wire). Loopback
    * and LAN writes take microseconds; an answer still lost is one whose handler has completed, and its consensus
    * client asks again elsewhere.
    */
  val FlushGrace: FiniteDuration = 250.millis

  /** How long the dedicated ActorSystem is given to terminate once nothing is in flight. */
  val TeardownWait: FiniteDuration = 10.seconds

  /** Waits for `future` and can be given up: a wait made by `IO.fromFuture` cannot be cancelled (cats-effect 3), so a
    * timeout on it waits for the future all the same. The future itself runs on; only the wait ends.
    */
  def awaitFuture[A](future: => Future[A]): IO[A] =
    IO.defer {
      val f = future
      IO.async[A] { callback =>
        IO {
          f.onComplete(result => callback(result.toEither))(using ExecutionContext.parasitic)
          Some(IO.unit)
        }
      }
    }

  /** A close that did not end within its deadline: `inFlight` requests were still being answered. */
  final class CloseTimedOut(val deadline: FiniteDuration, val inFlight: Int)
      extends java.util.concurrent.TimeoutException(
        s"the Engine API server did not close within $deadline: $inFlight request(s) still in flight"
      )

  case class Config(
      enabled: Boolean = false,
      interface: String = "localhost",
      port: Int = 8551,
      jwtSecretPath: Option[String] = None
  )
