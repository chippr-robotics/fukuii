package com.chipprbots.ethereum.transactions

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.HttpsConnectionContext
import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.http.scaladsl.model.EntityStreamSizeException
import org.apache.pekko.http.scaladsl.model.HttpEntity
import org.apache.pekko.http.scaladsl.model.HttpMethods
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.settings.ConnectionPoolSettings
import org.apache.pekko.stream.BufferOverflowException
import org.apache.pekko.stream.StreamTcpException

import cats.effect.IO

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.utils.Logger

/** A bucket of `capacity` tokens refilled at `perSecond` a second, read on `nanoTime`, a monotonic clock (a test gives
  * its own). [[tryTake]] takes one token if there is one.
  */
final class TokenBucket(val capacity: Int, val perSecond: Int, nanoTime: () => Long):
  require(
    capacity >= 1 && perSecond >= 1,
    s"a token bucket needs capacity and rate of at least 1: $capacity, $perSecond"
  )

  private var tokens: Double = capacity.toDouble
  private var last: Long = nanoTime()

  def tryTake(): Boolean = synchronized {
    // a clock that reads behind `last` refills nothing, and `last` never moves back
    val now = math.max(last, nanoTime())
    tokens = math.min(capacity.toDouble, tokens + (now - last).toDouble * perSecond / 1e9)
    last = now
    if tokens >= 1.0 then
      tokens -= 1.0
      true
    else false
  }

/** Sends `eth_sendRawTransaction` to the chain's `ingest` for a `replica`, `archive` or `sim` process (spec 023 FR-010,
  * `contracts/role-matrix.md` §"Transaction handling"); `RoleMethodPolicy` is what keeps those roles from admitting a
  * transaction themselves.
  *
  * The caller's `params` go to the ingest as they came, and the ingest's `result` or `error` object (code, message and
  * data) comes back as it went, under the caller's own `id`: a decoding error, a pool refusal and the fenced ingest's
  * -32021 are the ingest's to say. An HTTP status other than 200 with a JSON-RPC answer in its body (the draining
  * ingest's 503) passes too. What the forwarder says itself:
  *   - -32022 when this process's bucket is empty; nothing is sent;
  *   - -32603 "transaction forwarding to the ingest failed: <reason>" when the ingest cannot be reached, does not
  *     answer within `timeout`, answers something that is not a JSON-RPC response, or more forwards are in flight than
  *     the connection pool holds. The transaction may have reached the ingest's pool; a client resends it, and the
  *     pool's duplicate rule answers the second copy. The reason names no host: the endpoint is the deployment's.
  *
  * A failure is logged at WARN when it starts or its reason changes, and the recovery at INFO; the repeats at DEBUG
  * (`app_txforward_requests_total{outcome="failed"}` counts them).
  *
  * @param httpsContext
  *   the TLS client of an `https` endpoint (`fukuii.tx-forward.tls-profile`); `None` for `http`
  */
final class TxForwarder(
    endpoint: Uri,
    timeout: FiniteDuration,
    httpsContext: Option[HttpsConnectionContext],
    bucket: TokenBucket
)(using system: ActorSystem)
    extends Logger:

  import TxForwarder.*

  private given ExecutionContext = system.dispatcher

  /** The endpoint as logged: no query or fragment (userinfo is refused by `TxForwardConfig`). */
  private val shown: String = endpoint.copy(rawQueryString = None, fragment = None).toString

  /** Every forward the bucket lets through may be in flight for up to `timeout`: the pool holds them all rather than
    * fail the overflow with a `BufferOverflowException`.
    */
  private val pool: ConnectionPoolSettings =
    val inFlight = bucket.capacity.toLong + bucket.perSecond.toLong * math.max(1L, timeout.toSeconds)
    ConnectionPoolSettings(system)
      .withMaxOpenRequests(openRequests(inFlight))
      .withMaxConnections(MaxConnections)

  /** The reason of the failure going on, if one is: what is said at WARN, and what makes a recovery said. */
  private val failing = new AtomicReference[Option[String]](None)

  def forward(request: JsonRpcRequest): IO[JsonRpcResponse] =
    if !bucket.tryTake() then
      IO {
        TxIngressMetrics.Capped.increment()
        answer(request, Left(JsonRpcError.ForwardRateCapExceeded(bucket.perSecond)))
      }
    else
      post(request).map { outcome =>
        outcome match
          case Right(_) => TxIngressMetrics.Answered.increment()
          case Left(_)  => TxIngressMetrics.Failed.increment()
        answer(request, outcome.fold(reason => Left(failed(reason)), identity))
      }

  /** The ingest's answer: `Right(Right(result))` or `Right(Left(its error))`; `Left(reason)` when there is none. */
  private def post(request: JsonRpcRequest): IO[Either[String, Either[JsonRpcError, JValue]]] =
    // The ingest's id is ours (1); the caller's is put back on the answer.
    val body = JsonMethods.compact(
      JsonMethods.render(
        JObject(
          List("jsonrpc" -> JString("2.0"), "method" -> JString(Method)) ++
            request.params.map("params" -> _) :+ ("id" -> JInt(1))
        )
      )
    )
    val http = HttpRequest(
      HttpMethods.POST,
      endpoint,
      headers = List(RawHeader(ForwardedHeader, "1")),
      entity = HttpEntity(ContentTypes.`application/json`, body)
    )
    val exchange =
      for
        // A forward given up (the timeout, a caller gone) still gets its answer: its entity is discarded, so the pooled
        // connection is free at once rather than after the entity subscription timeout.
        sent <- IO(httpsContext match
          case Some(context) => Http().singleRequest(http, context, pool)
          case None          => Http().singleRequest(http, settings = pool)
        )
        response <- IO.fromFuture(IO.pure(sent)).onCancel(IO(sent.foreach(_.discardEntityBytes())))
        strict <- IO
          .fromFuture(IO(response.entity.withSizeLimit(MaxAnswerBytes).toStrict(timeout)))
          .onCancel(IO(response.discardEntityBytes()).void)
      yield (response.status.intValue, strict.data.utf8String)
    exchange
      .timeout(timeout)
      .map((status, text) => parseAnswer(text).toRight(s"the ingest answered HTTP $status without a JSON-RPC response"))
      .handleError { cause =>
        Left(cause match
          case _: TimeoutException          => s"no answer within ${timeout.toMillis} ms"
          case _: StreamTcpException        => "the ingest could not be reached"
          case _: EntityStreamSizeException => s"the ingest's answer was larger than $MaxAnswerBytes bytes"
          case _: BufferOverflowException   => "more forwards are in flight than the connection pool holds"
          case other                        => s"the request failed (${other.getClass.getSimpleName})"
        )
      }
      .flatTap(outcome => IO(said(outcome.left.toOption)))

  /** Says a failure when it starts or changes, and its end; a repeat only at DEBUG. */
  private def said(reason: Option[String]): Unit =
    val before = failing.getAndSet(reason)
    (before, reason) match
      case (Some(_), None)                => log.info(s"forwarding $Method to $shown: the ingest answers again")
      case (b, Some(r)) if !b.contains(r) => log.warn(s"forwarding $Method to $shown: $r")
      case (_, Some(r))                   => log.debug(s"forwarding $Method to $shown: $r (again)")
      case (None, None)                   => ()

  private def answer(request: JsonRpcRequest, outcome: Either[JsonRpcError, JValue]): JsonRpcResponse =
    JsonRpcResponse(request.jsonrpc, outcome.toOption, outcome.left.toOption, request.id.getOrElse(JNull))

object TxForwarder:

  /** The header every forwarded request carries (B-887). A non-ingest role that receives it answers -32020 rather than
    * forward again: an endpoint that points at another follower fails at once instead of looping until the timeout.
    */
  val ForwardedHeader: String = "X-Fukuii-Forwarded"

  /** Connections to the ingest at most; requests beyond them queue in the pool. */
  val MaxConnections: Int = 16

  /** The pool's `max-open-requests` for `inFlight` forwards: the power of two at or above it (Pekko's rule), at most
    * 2^14.
    */
  private[transactions] def openRequests(inFlight: Long): Int =
    val n = math.min(math.max(inFlight, 1L), 1L << 14).toInt
    if n == 1 then 1 else Integer.highestOneBit(n - 1) * 2

  /** The one method forwarded (FR-010). */
  val Method: String = "eth_sendRawTransaction"

  /** An answer to `eth_sendRawTransaction` is a hash or an error; a larger body is not one. */
  val MaxAnswerBytes: Long = 64L * 1024

  /** -32603, the forwarder's own failure; `reason` names no host. */
  def failed(reason: String): JsonRpcError =
    JsonRpcError(-32603, s"transaction forwarding to the ingest failed: $reason", None)

  /** A JSON-RPC response's `error` object (code, message, data as they came) or its `result`, if `text` is one. */
  private[transactions] def parseAnswer(text: String): Option[Either[JsonRpcError, JValue]] =
    Option.when(JsonDepthGuard.withinDepth(text))(text).flatMap(JsonMethods.parseOpt(_)).flatMap {
      case answer: JObject =>
        (answer \ "error", answer \ "result") match
          case (JObject(fields), _) =>
            val map = fields.toMap
            (map.get("code"), map.get("message")) match
              case (Some(JInt(code)), Some(JString(message))) if code.isValidInt =>
                Some(Left(JsonRpcError(code.toInt, message, map.get("data").filter(_ != JNothing))))
              case _ => None
          case (_, JNothing) => None
          case (_, result)   => Some(Right(result))
      case _ => None
    }
