package com.chipprbots.ethereum.admin

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.Cancellable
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
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.utils.Logger

/** The admin listener (spec 023 contracts/admin-api.md): `GET /health` and `GET /ready`, the same on every role.
  *
  * It never serves chain JSON-RPC (FR-009): a `POST /` with a JSON-RPC body is a `404` like every other path this class
  * does not know. The lifecycle paths (`/lifecycle/...`) are not here yet; until they are they are `404` too.
  *
  * @param snapshot
  *   the health body, read fresh on each request and on each tick of [[refreshEvery]]; it must not fail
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
    terminateSystemOnStop: Boolean = false,
    refreshEvery: FiniteDuration = 5.seconds,
    maxAge: FiniteDuration = 1.second
)(using val actorSystem: ActorSystem)
    extends Logger:

  private given runtime: IORuntime = IORuntime.global
  private given ec: ExecutionContext = actorSystem.dispatcher

  private val binding = new AtomicReference[Option[Http.ServerBinding]](None)
  private val ticker = new AtomicReference[Option[Cancellable]](None)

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

  val route: Route =
    (get & path("health")) {
      health(s => json(StatusCodes.OK, HealthReporter.toJson(s)))
    } ~ (get & path("ready")) {
      health { s =>
        if s.ready then json(StatusCodes.OK, JObject("ready" -> JBool(true)))
        else json(StatusCodes.ServiceUnavailable, HealthReporter.toJson(s))
      }
    } ~ complete(error(StatusCodes.NotFound, "not_found", "this admin surface serves GET /health and GET /ready only"))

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

  /** The admin ActorSystem's own settings, over the node's: a small dispatcher and daemon threads (a start refused
    * after it was built must not keep the JVM up), and bounds on what an unauthenticated client can hold open.
    */
  val SystemConfig: Config = ConfigFactory.parseString(
    """pekko.daemonic = on
      |pekko.actor.default-dispatcher.fork-join-executor { parallelism-min = 2, parallelism-max = 2 }
      |pekko.http.server { max-connections = 64, request-timeout = 10 s, idle-timeout = 30 s }
      |""".stripMargin
  )

  /** What requests in flight are given on `stop`. */
  val StopDeadline: FiniteDuration = 2.seconds
