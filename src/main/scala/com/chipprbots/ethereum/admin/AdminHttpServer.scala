package com.chipprbots.ethereum.admin

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.Cancellable
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.EntityStreamSizeException
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.ExceptionHandler
import org.apache.pekko.http.scaladsl.server.Route

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.utils.Logger

/** The admin listener (spec 023 contracts/admin-api.md): `GET /health` and `GET /ready`, the same on every role, `POST
  * /lifecycle/drain` and `POST /lifecycle/stop`, and on `ingest` `POST /lifecycle/fence` and `POST /lifecycle/unfence`
  * (S5b-4, B-824), which answer once the signal has completed.
  *
  * It never serves chain JSON-RPC (FR-009): a `POST /` with a JSON-RPC body is a `404` like every other path this class
  * does not know.
  *
  * @param snapshot
  *   the health body, read fresh on each request and on each tick of [[refreshEvery]]; it must not fail
  * @param lifecycle
  *   the process's lifecycle state and the signals that change it
  * @param stopProcess
  *   what `POST /lifecycle/stop` does once it has answered, on a thread of its own: given the drain bound, it waits for
  *   the requests in flight, runs the node's stop and exits the process. Injected so that a test never exits the JVM.
  *   Called at most once.
  * @param terminateSystemOnStop
  *   the server owns `actorSystem`: `stop` terminates it after the socket is closed, so a process that is stopping can
  *   still be observed until its last step
  * @param refreshEvery
  *   how often the snapshot is read with no request, for the gauges that follow it ([[FleetMetrics]])
  * @param maxAge
  *   how long one read answers every request: a burst of probes costs one read of the store and one ask of the sync
  *   controller, not one per request, and the head-advance check is fed at most this often
  */
class AdminHttpServer(
    val config: AdminConfig,
    snapshot: IO[HealthSnapshot],
    val lifecycle: LifecycleController,
    stopProcess: FiniteDuration => Unit,
    terminateSystemOnStop: Boolean = false,
    refreshEvery: FiniteDuration = 5.seconds,
    maxAge: FiniteDuration = 1.second
)(using val actorSystem: ActorSystem)
    extends Logger:

  private given runtime: IORuntime = IORuntime.global
  private given ec: ExecutionContext = actorSystem.dispatcher

  private val binding = new AtomicReference[Option[Http.ServerBinding]](None)
  private val ticker = new AtomicReference[Option[Cancellable]](None)
  private val stopRequested = new AtomicBoolean(false)

  // the read in flight or last finished, with when it began (System.nanoTime)
  private val latest = new AtomicReference[Option[(Long, Future[HealthSnapshot])]](None)

  /** The snapshot: the last read if it began less than [[maxAge]] ago (finished or not), else a new one. Concurrent
    * callers that find the last one stale race on one compare-and-set, so only one of them reads.
    */
  private[admin] def read(): Future[HealthSnapshot] =
    val now = System.nanoTime()
    val current = latest.get()
    current match
      case Some((began, future)) if now - began < maxAge.toNanos => future
      case _ =>
        val promise = Promise[HealthSnapshot]()
        if latest.compareAndSet(current, Some((now, promise.future))) then
          promise.completeWith(snapshot.unsafeToFuture())
          promise.future
        else latest.get().fold(read())(_._2)

  private def json(status: StatusCode, body: JValue): HttpResponse =
    HttpResponse(status, entity = HttpEntity(AdminHttpServer.JsonUtf8, JsonMethods.compact(JsonMethods.render(body))))

  private def error(status: StatusCode, code: String, message: String): HttpResponse =
    json(status, JObject("error" -> JObject("code" -> JString(code), "message" -> JString(message))))

  private def health(onSnapshot: HealthSnapshot => HttpResponse): Route =
    onComplete(read()) {
      case Success(s) => complete(onSnapshot(s))
      case Failure(e) =>
        log.error("The admin health snapshot failed", e)
        complete(error(StatusCodes.InternalServerError, "internal_error", "the health snapshot could not be read"))
    }

  /** What a lifecycle signal answers once it took effect: `202` and a body read after it, not the one cached before. */
  private def accepted: Route = answered(StatusCodes.Accepted)

  /** A body read after the signal took effect, with `status`. */
  private def answered(status: StatusCode): Route =
    latest.set(None)
    health(s => json(status, HealthReporter.toJson(s)))

  /** A synchronous signal (`fence`, `unfence`): `200` and the health body once it has completed, or its error. */
  private def synchronous(signal: IO[Either[LifecycleError, LifecycleState]]): Route =
    onComplete(signal.unsafeToFuture()) {
      case Success(Right(_))     => answered(StatusCodes.OK)
      case Success(Left(failed)) =>
        // the state may have moved (a failed fence leaves it Fenced): the next health read is a new one
        latest.set(None)
        complete(refused(failed))
      case Failure(e) =>
        latest.set(None)
        log.error("A lifecycle signal failed", e)
        complete(error(StatusCodes.InternalServerError, "hook_failed", s"the signal failed: ${e.getMessage}"))
    }

  private def refused(failure: LifecycleError): HttpResponse = failure match
    case LifecycleError.InvalidTransition(from, signal) =>
      error(
        StatusCodes.Conflict,
        "invalid_transition",
        s"${signal.toString.toLowerCase} is not allowed while the node is ${from.key}"
      )
    case LifecycleError.NotSupportedByRole(role, signal) =>
      error(
        StatusCodes.BadRequest,
        "not_supported_by_role",
        s"${signal.toString.toLowerCase} is not supported by the ${role.key} role"
      )
    case LifecycleError.HookFailed(name, cause) =>
      log.error(s"The lifecycle step $name failed", cause)
      error(
        StatusCodes.InternalServerError,
        "hook_failed",
        s"the lifecycle step '$name' failed (${Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName)}); " +
          s"the node is ${lifecycle.state.key}, retry the signal"
      )
    case LifecycleError.Timeout =>
      error(
        StatusCodes.GatewayTimeout,
        "timeout",
        s"the signal did not complete within its bound; the node is ${lifecycle.state.key}, retry the signal"
      )
    case LifecycleError.Busy(reason) =>
      error(StatusCodes.Conflict, "busy", s"the fence cannot be taken now: $reason; nothing was changed, retry later")

  private val bodyErrors: ExceptionHandler = ExceptionHandler { case _: EntityStreamSizeException =>
    complete(
      error(
        StatusCodes.ContentTooLarge,
        "payload_too_large",
        s"the request body is larger than ${AdminHttpServer.MaxBodyBytes} bytes"
      )
    )
  }

  /** A lifecycle POST's body, bounded and read whole: empty, or a JSON object whose `timeoutSeconds`, if present, is
    * the drain bound for this signal. Other fields are ignored.
    */
  private def signalBody(inner: Option[FiniteDuration] => Route): Route =
    notFromABrowser {
      handleExceptions(bodyErrors) {
        withSizeLimit(AdminHttpServer.MaxBodyBytes) {
          extractStrictEntity(AdminHttpServer.BodyTimeout) { entity =>
            AdminHttpServer.parseSignalBody(entity.data.utf8String) match
              case Left(message) => complete(error(StatusCodes.BadRequest, "invalid_request", message))
              case Right(bound)  => inner(bound)
          }
        }
      }
    }

  /** A lifecycle signal is refused when a browser could have sent it: a web page open on the node's host can POST to
    * `127.0.0.1:8560` without a CORS preflight (a "simple" request), and DNS rebinding reaches it under another name. A
    * browser sends `Origin` on every POST, so a request that carries one is refused (`403 cross_origin`); a body that
    * is not empty must say `application/json` (`415 unsupported_media_type`), which a simple request cannot.
    */
  private def notFromABrowser(inner: Route): Route =
    optionalHeaderValueByName("Origin") {
      case Some(_) =>
        complete(error(StatusCodes.Forbidden, "cross_origin", "a lifecycle signal is not taken from a browser origin"))
      case None =>
        extractRequestEntity { entity =>
          val empty = entity.isKnownEmpty || entity.contentLengthOption.contains(0L)
          if empty || entity.contentType.mediaType == MediaTypes.`application/json` then inner
          else
            complete(
              error(
                StatusCodes.UnsupportedMediaType,
                "unsupported_media_type",
                "a lifecycle signal's body is application/json"
              )
            )
        }
    }

  private def startStop(drainBound: FiniteDuration): Unit =
    if stopRequested.compareAndSet(false, true) then
      val worker: Runnable = () =>
        try stopProcess(drainBound)
        catch case NonFatal(e) => log.error("The stop asked for through the admin API failed", e)
      // not a daemon: the stop is what the process is left doing
      val thread = new Thread(worker, "admin-stop")
      thread.setDaemon(false)
      thread.start()

  val route: Route =
    (get & path("health")) {
      health(s => json(StatusCodes.OK, HealthReporter.toJson(s)))
    } ~ (get & path("ready")) {
      health { s =>
        if s.ready then json(StatusCodes.OK, JObject("ready" -> JBool(true)))
        else json(StatusCodes.ServiceUnavailable, HealthReporter.toJson(s))
      }
    } ~ (post & path("lifecycle" / "drain")) {
      signalBody { bound =>
        lifecycle.startDrain(bound.getOrElse(config.drainTimeout)) match
          case Right(_)      => accepted
          case Left(failure) => complete(refused(failure))
      }
    } ~ (post & path("lifecycle" / "fence")) {
      signalBody { bound =>
        val timeout = bound.getOrElse(config.drainTimeout)
        withRequestTimeout(timeout + LifecycleController.StepMargin + AdminHttpServer.SignalAnswerMargin) {
          synchronous(lifecycle.fence(timeout))
        }
      }
    } ~ (post & path("lifecycle" / "unfence")) {
      signalBody { bound =>
        val timeout = bound.getOrElse(config.drainTimeout)
        // past the unfence's bound, its roll-back's (S5b-4 review)
        withRequestTimeout(
          timeout + LifecycleController.StepMargin + LifecycleController.RollbackBound +
            AdminHttpServer.SignalAnswerMargin
        ) {
          synchronous(lifecycle.unfence(timeout))
        }
      }
    } ~ (post & path("lifecycle" / "stop")) {
      signalBody { bound =>
        lifecycle.stop()
        startStop(bound.getOrElse(config.drainTimeout))
        accepted
      }
    } ~ complete(
      error(
        StatusCodes.NotFound,
        "not_found",
        "this admin surface serves GET /health, GET /ready and POST /lifecycle/{drain,fence,unfence,stop} only"
      )
    )

  /** Binds the listener. A failed bind is the caller's to refuse the start with. */
  def run(): Future[Http.ServerBinding] =
    val bound = Http(actorSystem).newServerAt(config.interface, config.port).bind(route)
    bound.foreach { b =>
      binding.set(Some(b))
      log.info(s"Admin server listening on ${b.localAddress}")
      ticker.set(
        Some(
          actorSystem.scheduler.scheduleWithFixedDelay(refreshEvery, refreshEvery)(() => read(): Unit)
        )
      )
    }
    bound

  /** Closes the listener (requests in flight finish within a short deadline), then the system it owns. Always
    * completes: a listener that was never bound, or a system already down, is a stopped server.
    */
  def stop(): Future[Unit] =
    ticker.getAndSet(None).foreach(_.cancel())
    val closed: Future[Unit] = binding.getAndSet(None) match
      case Some(b) =>
        try b.terminate(AdminHttpServer.StopDeadline).map(_ => ()).recover { case NonFatal(_) => () }
        catch case NonFatal(_) => Future.unit
      case None => Future.unit
    if terminateSystemOnStop then
      closed.flatMap(_ => actorSystem.terminate().map(_ => ()).recover { case NonFatal(_) => () })
    else closed

object AdminHttpServer:

  /** `application/json; charset=UTF-8`, written out: Pekko's own `application/json` has no charset parameter. */
  val JsonUtf8: ContentType.NonBinary =
    MediaType.customWithOpenCharset("application", "json").withCharset(HttpCharsets.`UTF-8`)

  /** The largest `timeoutSeconds` taken: an hour, far past any orchestrator's grace period. A constant, and defined
    * before [[SystemConfig]], which reads it: an object's vals are set in the order they are written, and one read
    * before its own line is 0 (S5b-4 review, conduit C1: the idle timeout came out at 120 s).
    */
  final val MaxTimeoutSeconds = 3600L

  /** What a synchronous signal's request is given past its own bound and the unfence's roll-back before Pekko answers
    * it for it.
    */
  val SignalAnswerMargin: FiniteDuration = 10.seconds

  /** The admin listener's idle timeout, in seconds: past the longest synchronous signal and its margins. */
  final val IdleTimeoutSeconds: 3720L = MaxTimeoutSeconds + 120L

  /** The admin ActorSystem's own settings, over the node's: a small dispatcher and daemon threads (a start refused
    * after it was built must not keep the JVM up), and bounds on what an unauthenticated client can hold open.
    *
    * The idle timeout is past the longest synchronous signal (`fence`, `unfence`: up to [[MaxTimeoutSeconds]] and their
    * margin), since a connection that waits for its answer moves no bytes and would be closed under it (S5b-4). The
    * request timeout stays short for every other path; `fence` and `unfence` set their own.
    *
    * Pekko has no idle timeout per request, so the raise is for every connection: up to `max-connections` (64) clients
    * that open a connection and send nothing hold it for an hour, and `/health` and `/ready` are refused while they do.
    * A trade-off taken on a listener that binds loopback by default (S5b-4 review, conduit W1); a second listener for
    * the synchronous signals is not worth it.
    */
  val SystemConfig: Config = ConfigFactory.parseString(
    s"""pekko.daemonic = on
      |pekko.actor.default-dispatcher.fork-join-executor { parallelism-min = 2, parallelism-max = 2 }
      |pekko.http.server { max-connections = 64, request-timeout = 10 s, idle-timeout = $IdleTimeoutSeconds s }
      |""".stripMargin
  )

  /** What requests in flight are given on `stop`. */
  val StopDeadline: FiniteDuration = 2.seconds

  /** The largest body a lifecycle signal reads; `{"timeoutSeconds": n}` is a few bytes. */
  val MaxBodyBytes: Long = 1024L

  /** How long a lifecycle signal waits for its (tiny) body to arrive. */
  val BodyTimeout: FiniteDuration = 2.seconds

  /** The drain bound in a signal's body: none for an empty body, or a JSON object with no `timeoutSeconds` (or a `null`
    * one); an integer from 1 to [[MaxTimeoutSeconds]] otherwise. Unknown fields are ignored; anything else is the
    * message of a `400 invalid_request`.
    */
  def parseSignalBody(body: String): Either[String, Option[FiniteDuration]] =
    if body.trim.isEmpty then Right(None)
    else if !JsonDepthGuard.withinDepth(body) then Left(JsonDepthGuard.Message)
    else
      JsonMethods.parseOpt(body) match
        case Some(JObject(fields)) =>
          fields.collectFirst { case ("timeoutSeconds", value) => value } match
            case None | Some(JNull) | Some(JNothing)                       => Right(None)
            case Some(JInt(n)) if n >= 1 && n <= BigInt(MaxTimeoutSeconds) => Right(Some(n.toLong.seconds))
            case Some(_) => Left(s"timeoutSeconds must be an integer from 1 to $MaxTimeoutSeconds")
        case Some(_) => Left("the body must be a JSON object, e.g. {\"timeoutSeconds\": 20}, or empty")
        case None    => Left("the body is not valid JSON")
