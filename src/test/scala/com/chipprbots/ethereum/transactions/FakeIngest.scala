package com.chipprbots.ethereum.transactions

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.http.scaladsl.model.HttpEntity
import org.apache.pekko.http.scaladsl.model.HttpResponse
import org.apache.pekko.http.scaladsl.model.StatusCode
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.http.scaladsl.server.Directives.*

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** An ingest's JSON-RPC listener for a forwarder under test: it records each body posted to it and answers what the
  * test set last ([[answer]]), or never ([[hang]]).
  */
final class FakeIngest private (
    binding: Http.ServerBinding,
    received: ConcurrentLinkedQueue[String],
    forwardedMarks: ConcurrentLinkedQueue[Option[String]],
    next: AtomicReference[Future[HttpResponse]]
):

  def uri: Uri = Uri(s"http://127.0.0.1:${binding.localAddress.getPort}")

  /** The bodies posted, the first first. */
  def bodies: List[String] = received.asScala.toList

  /** The `X-Fukuii-Forwarded` header of each request, the first first. */
  def forwardedHeaders: List[Option[String]] = forwardedMarks.asScala.toList

  /** Answer every later request with `body` and `status`. */
  def answer(body: String, status: StatusCode = StatusCodes.OK): Unit =
    next.set(
      Future.successful(HttpResponse(status, entity = HttpEntity(ContentTypes.`application/json`, body)))
    )

  /** Never answer a later request. */
  def hang(): Unit = next.set(Promise[HttpResponse]().future)

  def stop(): Unit =
    val _ = Await.result(binding.unbind(), 5.seconds)

object FakeIngest:

  def start()(using system: ActorSystem): FakeIngest =
    val received = new ConcurrentLinkedQueue[String]()
    val marks = new ConcurrentLinkedQueue[Option[String]]()
    val next = new AtomicReference[Future[HttpResponse]](
      Future.successful(HttpResponse(StatusCodes.InternalServerError))
    )
    val route = (post & optionalHeaderValueByName("X-Fukuii-Forwarded")) { mark =>
      entity(as[String]) { body =>
        marks.add(mark)
        received.add(body)
        complete(next.get())
      }
    }
    val binding = Await.result(Http().newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    new FakeIngest(binding, received, marks, next)
